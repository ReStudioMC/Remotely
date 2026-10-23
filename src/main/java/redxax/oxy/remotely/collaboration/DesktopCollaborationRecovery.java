package redxax.oxy.remotely.collaboration;

import restudio.rebase.platform.jvm.NativeFileAttributes;
import restudio.rebase.collaboration.CollaborationRecovery;
import restudio.rebase.process.ManagedControllerJournal;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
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

public final class DesktopCollaborationRecovery implements CollaborationRecovery {
    private static final String NATIVE_OWNER = UUID.randomUUID().toString();
    private static final Map<Path, Store> STORES = new HashMap<>();
    private final Store store;
    private final BiFunction<String, String, String> accounts;
    private record Account(String authority, String subject) {}
    private final Map<Account, String> scopes = new LinkedHashMap<>();

    public DesktopCollaborationRecovery(Path directory, BiFunction<String, String, String> accounts) throws IOException {
        this.accounts = Objects.requireNonNull(accounts);
        Path path = Objects.requireNonNull(directory).toAbsolutePath().normalize();
        synchronized (STORES) {
            Store existing = STORES.get(path);
            if (existing == null) {
                existing = new Store(path);
                STORES.put(path, existing);
            }
            store = existing;
            store.requireOwner();
        }
    }

    @Override
    public List<Entry> entries() {
        synchronized (store) {
            try {
                store.requireOwner();
                List<Entry> result = new ArrayList<>();
                for (String id : store.journal.ids()) store.journal.read(id).ifPresent(result::add);
                return List.copyOf(result);
            } catch (IOException failure) { throw unavailable(failure); }
        }
    }

    @Override
    public Entry refresh(String id) {
        synchronized (store) {
            try {
                store.requireOwner();
                return store.journal.read(id).orElse(null);
            } catch (IOException failure) { throw unavailable(failure); }
        }
    }

    @Override
    public void write(Entry entry) {
        synchronized (store) {
            try {
                store.requireOwner();
                store.journal.write(entry.id(), entry);
            } catch (IOException failure) { throw unavailable(failure); }
        }
    }

    @Override
    public void remove(String id) {
        synchronized (store) {
            try {
                store.requireOwner();
                store.journal.remove(id);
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

    private static final class Store {
        private final ManagedControllerJournal<Entry> journal;
        private final Path ownerPath;
        private final FileChannel channel;
        private final FileLock lock;
        private final Object identity;

        private Store(Path directory) throws IOException {
            journal = new ManagedControllerJournal<>(directory, Entry.class, UnaryOperator.identity());
            ownerPath = directory.resolve("native-owner.lock");
            channel = FileChannel.open(ownerPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
            try {
                if (Files.getFileStore(directory).supportsFileAttributeView("posix")) {
                    Files.getFileAttributeView(ownerPath, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS)
                            .setPermissions(PosixFilePermissions.fromString("rw-------"));
                }
                lock = channel.tryLock();
                if (lock == null) throw new IOException("Collaboration Recovery Is Owned By Another Process");
                identity = identity();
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
