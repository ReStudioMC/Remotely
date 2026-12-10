package redxax.oxy.remotely.android;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import restudio.rebase.collaboration.CollaborationRecovery;
import restudio.rebase.util.CredentialsManager;
import restudio.rescreen.util.JsonTreeParser;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiFunction;

public final class AndroidCollaborationRecovery implements CollaborationRecovery, AutoCloseable {
    private static final String SERVICE = "restudio.collaboration.recovery.v1";
    private static final String NATIVE_OWNER = UUID.randomUUID().toString();
    private static final int MAX_BYTES = 1024 * 1024;
    private static final int MAX_ENTRIES = 1024;
    private static final int MAX_ACCOUNTS = 1024;
    private static final Set<String> KINDS = Set.of("HOST", "SESSION", "PARTICIPANT", "ACTION");
    private final BiFunction<String, String, String> accounts;
    private final Path ownerPath;
    private final String credential;
    private final FileChannel channel;
    private final FileLock lock;
    private final Object identity;
    private Snapshot resident;
    private RuntimeException failed;
    private boolean closed;

    private record Account(String authority, String subject) { }
    private record Snapshot(String stamp, Map<String, Entry> entries, Map<Account, String> accounts) {
        private Snapshot {
            entries = Collections.unmodifiableMap(new LinkedHashMap<>(entries));
            accounts = Collections.unmodifiableMap(new LinkedHashMap<>(accounts));
        }
    }

    public AndroidCollaborationRecovery(Path directory, BiFunction<String, String, String> accounts) throws IOException {
        this.accounts = Objects.requireNonNull(accounts, "Recovery Account Resolver Is Required");
        Path requested = Objects.requireNonNull(directory, "Recovery Directory Is Required").toAbsolutePath().normalize();
        Files.createDirectories(requested);
        if (Files.isSymbolicLink(requested)) throw new IOException("Collaboration Recovery Directory Must Be Private");
        Path root = requested.toRealPath();
        try { Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("rwx------")); }
        catch (UnsupportedOperationException unsupported) { throw new IOException("Private Collaboration Recovery Storage Is Required", unsupported); }
        credential = credential(root);
        ownerPath = root.resolve("native-owner.lock");
        channel = FileChannel.open(ownerPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
        try {
            Files.setPosixFilePermissions(ownerPath, PosixFilePermissions.fromString("rw-------"));
            FileLock acquired;
            try { acquired = channel.tryLock(); }
            catch (OverlappingFileLockException occupied) { throw new IOException("Collaboration Recovery Is Owned By Another Native Client", occupied); }
            if (acquired == null) throw new IOException("Collaboration Recovery Is Owned By Another Native Client");
            lock = acquired;
            identity = identity();
            resident = decode(CredentialsManager.getPasswordFresh(SERVICE, credential));
            requireOwner();
        } catch (IOException | RuntimeException failure) {
            try { channel.close(); }
            catch (IOException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    @Override
    public synchronized List<Entry> entries() {
        requireOwner();
        return List.copyOf(resident.entries().values());
    }

    @Override
    public synchronized Entry refresh(String id) {
        requireOwner();
        entryId(id);
        return resident.entries().get(id);
    }

    @Override
    public synchronized void write(Entry entry) {
        requireOwner();
        validate(Objects.requireNonNull(entry, "Collaboration Recovery Entry Is Required"));
        Entry previous = resident.entries().get(entry.id());
        if (previous != null && (!previous.account().equals(entry.account()) || !previous.subject().equals(entry.subject())
                || !previous.kind().equals(entry.kind()))) throw new SecurityException("Original Collaboration Recovery Identity Is Required");
        if (!NATIVE_OWNER.equals(entry.nativeOwner()) && (previous == null || !previous.nativeOwner().equals(entry.nativeOwner()))) {
            throw new SecurityException("Original Native Recovery Owner Is Required");
        }
        if (entry.equals(previous)) return;
        Map<String, Entry> entries = new LinkedHashMap<>(resident.entries());
        entries.put(entry.id(), entry);
        if (entries.size() > MAX_ENTRIES) throw new IllegalStateException("Collaboration Recovery Storage Is Full");
        commit(entries, resident.accounts());
    }

    @Override
    public synchronized void remove(String id) {
        requireOwner();
        entryId(id);
        if (!resident.entries().containsKey(id)) return;
        Map<String, Entry> entries = new LinkedHashMap<>(resident.entries());
        entries.remove(id);
        commit(entries, resident.accounts());
    }

    @Override public String nativeOwner() { return NATIVE_OWNER; }

    @Override
    public synchronized String account(String authority, String subject) {
        requireOwner();
        if (authority == null || authority.isBlank() || subject == null || subject.isBlank()) return "";
        identity(authority, "Authority", 32768);
        identity(subject, "Subject", 4096);
        Account key = new Account(authority, subject);
        String saved = resident.accounts().get(key);
        if (saved != null) return saved;
        String scope = accounts.apply(authority, subject);
        identity(scope, "Account", 32768);
        Map<Account, String> mappings = new LinkedHashMap<>(resident.accounts());
        mappings.put(key, scope);
        if (mappings.size() > MAX_ACCOUNTS) throw new IllegalStateException("Collaboration Recovery Account Storage Is Full");
        commit(resident.entries(), mappings);
        return scope;
    }

    private void commit(Map<String, Entry> entries, Map<Account, String> mappings) {
        String encoded = encode(entries, mappings);
        bounded(encoded);
        if (encoded.equals(resident.stamp())) return;
        try {
            requireOwner();
            String before = CredentialsManager.getPasswordFresh(SERVICE, credential);
            if (!Objects.equals(resident.stamp(), before)) throw new IllegalStateException("Collaboration Recovery Snapshot Changed");
            CredentialsManager.setPassword(SERVICE, credential, encoded);
            String committed = CredentialsManager.getPasswordFresh(SERVICE, credential);
            if (!encoded.equals(committed)) throw new IllegalStateException("Collaboration Recovery Storage Was Not Committed");
            requireOwner();
            resident = new Snapshot(committed, entries, mappings);
        } catch (RuntimeException failure) {
            failed = new IllegalStateException("Collaboration Recovery Storage Requires Reopening", failure);
            throw failed;
        }
    }

    private void requireOwner() {
        if (closed) throw new IllegalStateException("Collaboration Recovery Storage Is Closed");
        if (failed != null) throw failed;
        try {
            if (!channel.isOpen() || !lock.isValid() || !identity.equals(identity())) throw new IOException("Collaboration Recovery Owner Changed");
        } catch (IOException failure) {
            failed = new IllegalStateException("Collaboration Recovery Storage Is Unavailable", failure);
            throw failed;
        }
    }

    private Object identity() throws IOException {
        BasicFileAttributes attributes = Files.readAttributes(ownerPath, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isRegularFile() || attributes.isSymbolicLink()) throw new IOException("Collaboration Recovery Owner Is Invalid");
        return attributes.fileKey() == null ? attributes.creationTime() : attributes.fileKey();
    }

    private static Snapshot decode(String encoded) {
        if (encoded == null) return new Snapshot(null, Map.of(), Map.of());
        bounded(encoded);
        JsonObject document = object(JsonTreeParser.parseStrict(encoded), "Document");
        JsonElement version = document.get("version");
        if (version == null || !version.isJsonPrimitive() || !version.getAsJsonPrimitive().isNumber()
                || !version.getAsString().equals("1")) throw new IllegalArgumentException("Collaboration Recovery Version Is Unsupported");
        JsonArray records = array(document.get("entries"), "Entries");
        JsonArray scopes = array(document.get("accounts"), "Accounts");
        if (records.size() > MAX_ENTRIES || scopes.size() > MAX_ACCOUNTS) throw new IllegalArgumentException("Collaboration Recovery Storage Is Full");
        Map<String, Entry> entries = new LinkedHashMap<>();
        for (JsonElement record : records) {
            Entry entry = decodeEntry(object(record, "Entry"));
            validate(entry);
            if (entries.putIfAbsent(entry.id(), entry) != null) throw new IllegalArgumentException("Collaboration Recovery Entry Is Duplicated");
        }
        Map<Account, String> mappings = new LinkedHashMap<>();
        for (JsonElement scope : scopes) {
            JsonObject item = object(scope, "Account");
            String authority = required(item, "authority");
            String subject = required(item, "subject");
            String account = required(item, "account");
            identity(authority, "Authority", 32768);
            identity(subject, "Subject", 4096);
            identity(account, "Account", 32768);
            if (mappings.putIfAbsent(new Account(authority, subject), account) != null) throw new IllegalArgumentException("Collaboration Recovery Account Is Duplicated");
        }
        return new Snapshot(encoded, entries, mappings);
    }

    private static Entry decodeEntry(JsonObject value) {
        JsonElement settled = value.get("nativeSettled");
        if (settled == null || !settled.isJsonPrimitive() || !settled.getAsJsonPrimitive().isBoolean()) throw new IllegalArgumentException("Collaboration Recovery Native State Is Invalid");
        JsonElement withdrawal = value.get("withdrawApproval");
        if (withdrawal != null && (!withdrawal.isJsonPrimitive() || !withdrawal.getAsJsonPrimitive().isBoolean())) throw new IllegalArgumentException("Collaboration Recovery Approval State Is Invalid");
        Action action = null;
        if (value.has("action") && !value.get("action").isJsonNull()) {
            JsonObject item = object(value.get("action"), "Action");
            action = new Action(required(item, "identity"), required(item, "request"), required(item, "state"), optional(item, "result"));
        }
        return new Entry(required(value, "id"), required(value, "account"), required(value, "subject"), required(value, "kind"),
                required(value, "serverId"), optional(value, "requestId"), optional(value, "sessionId"), optional(value, "participantId"),
                optional(value, "generation"), optional(value, "revision"), optional(value, "channelId"), optional(value, "proof"),
                required(value, "nativeOwner"), settled.getAsBoolean(), action, withdrawal != null && withdrawal.getAsBoolean());
    }

    private static String encode(Map<String, Entry> entries, Map<Account, String> mappings) {
        JsonObject document = new JsonObject();
        document.addProperty("version", 1);
        JsonArray records = new JsonArray();
        entries.values().forEach(entry -> records.add(encode(entry)));
        document.add("entries", records);
        JsonArray scopes = new JsonArray();
        mappings.forEach((key, account) -> {
            JsonObject value = new JsonObject();
            value.addProperty("authority", key.authority());
            value.addProperty("subject", key.subject());
            value.addProperty("account", account);
            scopes.add(value);
        });
        document.add("accounts", scopes);
        return JsonTreeParser.write(document);
    }

    private static JsonObject encode(Entry entry) {
        JsonObject value = new JsonObject();
        value.addProperty("id", entry.id());
        value.addProperty("account", entry.account());
        value.addProperty("subject", entry.subject());
        value.addProperty("kind", entry.kind());
        value.addProperty("serverId", entry.serverId());
        value.addProperty("requestId", entry.requestId());
        value.addProperty("sessionId", entry.sessionId());
        value.addProperty("participantId", entry.participantId());
        value.addProperty("generation", entry.generation());
        value.addProperty("revision", entry.revision());
        value.addProperty("channelId", entry.channelId());
        value.addProperty("proof", entry.proof());
        value.addProperty("nativeOwner", entry.nativeOwner());
        value.addProperty("nativeSettled", entry.nativeSettled());
        if (entry.withdrawApproval()) value.addProperty("withdrawApproval", true);
        if (entry.action() != null) {
            JsonObject action = new JsonObject();
            action.addProperty("identity", entry.action().identity());
            action.addProperty("request", entry.action().request());
            action.addProperty("state", entry.action().state());
            action.addProperty("result", entry.action().result());
            value.add("action", action);
        }
        return value;
    }

    private static void validate(Entry entry) {
        entryId(entry.id());
        identity(entry.account(), "Account", 32768);
        identity(entry.subject(), "Subject", 4096);
        identity(entry.serverId(), "Server", 4096);
        if (entry.kind() == null || !KINDS.contains(entry.kind())) throw new IllegalArgumentException("Collaboration Recovery Kind Is Invalid");
        identity(entry.nativeOwner(), "Native Owner", 36);
        if (!UUID.fromString(entry.nativeOwner()).toString().equals(entry.nativeOwner())) throw new IllegalArgumentException("Collaboration Recovery Native Owner Is Invalid");
        text(entry.requestId(), "Request", 4096);
        text(entry.sessionId(), "Session", 4096);
        text(entry.participantId(), "Participant", 4096);
        text(entry.generation(), "Generation", 4096);
        text(entry.revision(), "Revision", 4096);
        text(entry.channelId(), "Channel", 4096);
        text(entry.proof(), "Proof", 65536);
        if (entry.action() != null) {
            identity(entry.action().identity(), "Action Identity", 32768);
            identity(entry.action().state(), "Action State", 256);
            if (entry.action().request() == null || entry.action().request().isBlank()) throw new IllegalArgumentException("Collaboration Recovery Action Request Is Required");
            text(entry.action().request(), "Action Request", 524288);
            text(entry.action().result(), "Action Result", 524288);
        }
    }

    private static void entryId(String id) {
        if (id == null || id.startsWith(".") || !id.matches("[A-Za-z0-9._-]{1,160}")) throw new IllegalArgumentException("Collaboration Recovery Identity Is Invalid");
    }

    private static void identity(String value, String field, int maximum) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Collaboration Recovery " + field + " Is Required");
        text(value, field, maximum);
        for (int index = 0; index < value.length(); index++) {
            if (Character.isISOControl(value.charAt(index))) throw new IllegalArgumentException("Collaboration Recovery " + field + " Is Invalid");
        }
    }

    private static void text(String value, String field, int maximum) {
        if (value != null && (value.length() > maximum || value.getBytes(StandardCharsets.UTF_8).length > maximum)) {
            throw new IllegalArgumentException("Collaboration Recovery " + field + " Is Too Large");
        }
    }

    private static String required(JsonObject value, String field) {
        String text = optional(value, field);
        if (text == null || text.isBlank()) throw new IllegalArgumentException("Collaboration Recovery Field Is Required: " + field);
        return text;
    }

    private static String optional(JsonObject value, String field) {
        JsonElement item = value.get(field);
        if (item == null || item.isJsonNull()) return null;
        if (!item.isJsonPrimitive() || !item.getAsJsonPrimitive().isString()) throw new IllegalArgumentException("Collaboration Recovery Field Is Invalid: " + field);
        return item.getAsString();
    }

    private static JsonObject object(JsonElement value, String field) {
        if (value == null || !value.isJsonObject()) throw new IllegalArgumentException("Collaboration Recovery " + field + " Is Invalid");
        return value.getAsJsonObject();
    }

    private static JsonArray array(JsonElement value, String field) {
        if (value == null || !value.isJsonArray()) throw new IllegalArgumentException("Collaboration Recovery " + field + " Is Invalid");
        return value.getAsJsonArray();
    }

    private static void bounded(String encoded) {
        text(encoded, "Document", MAX_BYTES);
        int depth = 0;
        boolean quoted = false, escaped = false;
        for (int index = 0; index < encoded.length(); index++) {
            char character = encoded.charAt(index);
            if (quoted) {
                if (escaped) escaped = false;
                else if (character == '\\') escaped = true;
                else if (character == '"') quoted = false;
            } else if (character == '"') quoted = true;
            else if (character == '{' || character == '[') {
                if (++depth > 16) throw new IllegalArgumentException("Collaboration Recovery Document Is Too Deep");
            } else if (character == '}' || character == ']') depth--;
        }
    }

    private static String credential(Path directory) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(directory.toString().getBytes(StandardCharsets.UTF_8));
            StringBuilder key = new StringBuilder(64);
            for (byte value : digest) key.append(Character.forDigit(value >>> 4 & 15, 16)).append(Character.forDigit(value & 15, 16));
            return key.toString();
        } catch (NoSuchAlgorithmException failure) { throw new IllegalStateException("SHA-256 Is Required For Recovery Storage", failure); }
    }

    @Override
    public synchronized void close() {
        if (closed && !channel.isOpen() && !lock.isValid()) return;
        closed = true;
        resident = null;
        IOException failure = null;
        try { if (lock.isValid()) lock.release(); }
        catch (IOException problem) { failure = problem; }
        try { if (channel.isOpen()) channel.close(); }
        catch (IOException problem) {
            if (failure == null) failure = problem;
            else failure.addSuppressed(problem);
        }
        if (failure != null) throw new IllegalStateException("Collaboration Recovery Owner Could Not Be Released", failure);
    }
}
