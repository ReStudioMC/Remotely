package redxax.oxy.remotely.collaboration;

import restudio.rebase.platform.jvm.NativeFileAttributes;
import restudio.rebase.collaboration.CollaborationRecovery;
import restudio.rebase.process.ManagedControllerJournal;
import restudio.rebase.util.DurableFiles;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.PosixFileAttributeView;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.UnaryOperator;
import java.util.concurrent.TimeUnit;

public final class DesktopCollaborationRecovery implements CollaborationRecovery {
    private static final String NATIVE_OWNER = UUID.randomUUID().toString();
    private static final Map<Path, Stores> STORES = new HashMap<>();
    private final Stores store;
    private final BiFunction<String, String, String> accounts;
    private record Account(String authority, String subject) {}
    private final Map<Account, String> scopes = new LinkedHashMap<>();

    public DesktopCollaborationRecovery(Path directory, BiFunction<String, String, String> accounts) throws IOException {
        this.accounts = Objects.requireNonNull(accounts);
        Path path = Objects.requireNonNull(directory).toAbsolutePath().normalize();
        synchronized (STORES) {
            Stores existing = STORES.get(path);
            if (existing == null) {
                existing = new Stores(path);
                STORES.put(path, existing);
            }
            store = existing;
            store.primary.requireOwner();
        }
    }

    @Override
    public List<Entry> entries() {
        synchronized (store) {
            try {
                store.discover();
                List<Entry> result = new ArrayList<>();
                for (Map.Entry<String, Store> entry : store.entries.entrySet()) {
                    entry.getValue().requireOwner();
                    entry.getValue().journal.read(entry.getKey()).ifPresent(result::add);
                }
                return List.copyOf(result);
            } catch (IOException failure) { throw unavailable(failure); }
        }
    }

    @Override
    public Entry refresh(String id) {
        synchronized (store) {
            try {
                Store owner = store.entries.get(id);
                if (owner == null) return null;
                owner.requireOwner();
                return owner.journal.read(id).orElse(null);
            } catch (IOException failure) { throw unavailable(failure); }
        }
    }

    @Override
    public void write(Entry entry) {
        synchronized (store) {
            try {
                Store owner = store.entries.getOrDefault(entry.id(), store.primary);
                owner.requireOwner();
                owner.journal.write(entry.id(), entry);
                store.entries.put(entry.id(), owner);
            } catch (IOException failure) { throw unavailable(failure); }
        }
    }

    @Override
    public void remove(String id) {
        synchronized (store) {
            try {
                Store owner = store.entries.get(id);
                if (owner == null) return;
                owner.requireOwner();
                owner.journal.remove(id);
                store.entries.remove(id);
                if (owner != store.primary && !store.entries.containsValue(owner)) {
                    store.owners.values().removeIf(value -> value == owner);
                    owner.channel.close();
                }
            } catch (IOException failure) { throw unavailable(failure); }
        }
    }

    @Override
    public String nativeOwner() { return NATIVE_OWNER; }

    @Override
    public synchronized String account(String authority, String subject) {
        if (authority == null || authority.isBlank() || subject == null || subject.isBlank()) return "";
        Account key = new Account(authority, subject);
        String scope = scopes.get(key);
        if (scope != null) return scope;
        scope = Objects.requireNonNull(accounts.apply(authority, subject), "Original Recovery Account Is Required");
        if (scope.isBlank()) throw new IllegalStateException("Original Recovery Account Is Required");
        if (scopes.size() == 256) scopes.remove(scopes.keySet().iterator().next());
        scopes.put(key, scope);
        return scope;
    }

    private static IllegalStateException unavailable(IOException failure) {
        return new IllegalStateException("Collaboration Recovery Storage Is Unavailable", failure);
    }

    private static final class Stores {
        private final Path root;
        private final Map<Path, Store> owners = new LinkedHashMap<>();
        private final Map<String, Store> entries = new LinkedHashMap<>();
        private final Store primary;
        private long nextScan;

        private Stores(Path root) throws IOException {
            this.root = root;
            try {
                DurableFiles.directories(root, path -> ManagedControllerJournal.privatePath(path, true));
                discover();
                Store empty = null;
                for (Store owner : owners.values()) if (owner.journal.ids().isEmpty()) { empty = owner; break; }
                if (empty == null) {
                    Path clients = root.resolve("clients");
                    Files.createDirectories(clients);
                    ManagedControllerJournal.privatePath(clients, true);
                    for (int attempt = 0; empty == null && attempt < 4; attempt++) {
                        Path directory = clients.resolve(UUID.randomUUID().toString());
                        Files.createDirectory(directory);
                        ManagedControllerJournal.privatePath(directory, true);
                        try {
                            empty = new Store(directory);
                            retain(directory, empty);
                        } catch (Busy occupied) { }
                    }
                    if (empty == null) throw new IOException("Collaboration Recovery Client Admission Is Busy");
                }
                primary = empty;
            } catch (IOException | RuntimeException failure) {
                for (Store owner : owners.values()) {
                    try { owner.channel.close(); }
                    catch (IOException cleanup) { failure.addSuppressed(cleanup); }
                }
                throw failure;
            }
        }

        private void discover() throws IOException {
            long now = System.nanoTime();
            if (nextScan != 0 && now - nextScan < 0) return;
            ManagedControllerJournal.privatePath(root, true);
            claim(root);
            Path clients = root.resolve("clients");
            if (Files.exists(clients, LinkOption.NOFOLLOW_LINKS)) {
                ManagedControllerJournal.privatePath(clients, true);
                try (var directories = Files.list(clients)) {
                    List<Path> candidates = directories.limit(257).toList();
                    if (candidates.size() > 256) throw new IOException("Collaboration Recovery Has Too Many Client Owners");
                    for (Path path : candidates) {
                        if (!path.getFileName().toString().matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")) throw new IOException("Collaboration Recovery Client Is Invalid");
                        claim(path);
                    }
                }
            }
            nextScan = now + TimeUnit.SECONDS.toNanos(15);
        }

        private void claim(Path path) throws IOException {
            if (owners.containsKey(path)) return;
            ManagedControllerJournal.privatePath(path, true);
            Store owner = null;
            try {
                owner = new Store(path);
                if (owner.journal.ids().isEmpty() && (primary != null || owners.values().stream().anyMatch(value -> !entries.containsValue(value)))) owner.channel.close();
                else retain(path, owner);
            } catch (Busy occupied) {
            } catch (IOException | RuntimeException failure) {
                if (owner != null && !owners.containsValue(owner)) {
                    try { owner.channel.close(); }
                    catch (IOException cleanup) { failure.addSuppressed(cleanup); }
                }
                throw failure;
            }
        }

        private void retain(Path path, Store owner) throws IOException {
            try {
                List<String> ids = owner.journal.ids();
                for (String id : ids) if (entries.containsKey(id)) throw new IOException("Collaboration Recovery Entry Has Multiple Owners");
                owners.put(path, owner);
                for (String id : ids) entries.put(id, owner);
            } catch (IOException | RuntimeException failure) {
                try { owner.channel.close(); }
                catch (IOException cleanup) { failure.addSuppressed(cleanup); }
                throw failure;
            }
        }
    }

    private static final class Busy extends IOException {
        private Busy() { super("Collaboration Recovery Is Owned By Another Process"); }
    }

    private static final class Store {
        private final ManagedControllerJournal<Entry> journal;
        private final Path ownerPath;
        private final FileChannel channel;
        private final FileLock lock;
        private final Object identity;

        private Store(Path directory) throws IOException {
            ownerPath = directory.resolve("native-owner.lock");
            channel = FileChannel.open(ownerPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
            try {
                if (Files.getFileStore(directory).supportsFileAttributeView("posix")) {
                    Files.getFileAttributeView(ownerPath, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS)
                            .setPermissions(PosixFilePermissions.fromString("rw-------"));
                }
                FileLock acquired;
                try { acquired = channel.tryLock(); }
                catch (OverlappingFileLockException occupied) { throw new Busy(); }
                if (acquired == null) throw new Busy();
                lock = acquired;
                identity = identity();
                journal = new ManagedControllerJournal<>(directory, Entry.class, UnaryOperator.identity());
            } catch (IOException | RuntimeException failure) {
                try { channel.close(); }
                catch (IOException cleanup) { failure.addSuppressed(cleanup); }
                throw failure;
            }
        }

        private Object identity() throws IOException {
            BasicFileAttributes attributes = NativeFileAttributes.read(ownerPath);
            if (!attributes.isRegularFile() || attributes.isSymbolicLink()) throw new IOException("Collaboration Recovery Owner Is Invalid");
            return attributes.fileKey() == null ? attributes.creationTime() : attributes.fileKey();
        }

        private void requireOwner() throws IOException {
            if (!channel.isOpen() || !lock.isValid() || !identity.equals(identity())) {
                throw new IOException("Collaboration Recovery Owner Changed");
            }
        }
    }
}
