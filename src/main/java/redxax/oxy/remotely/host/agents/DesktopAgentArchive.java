package redxax.oxy.remotely.host.agents;

import com.google.gson.JsonObject;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipArchiveInputStream;
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream;
import restudio.rebase.agent.catalog.AgentDirectory.Distribution;
import restudio.rebase.agent.catalog.AgentDirectory.DistributionKind;
import restudio.rebase.agent.catalog.AgentDirectory.InstallProgress;
import restudio.rebase.agent.catalog.AgentDirectory.InstallReview;
import restudio.rebase.agent.catalog.registry.AcpRegistry;
import restudio.rebase.platform.jvm.JvmHttpClients;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.HashSet;
import java.util.Arrays;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongConsumer;

final class DesktopAgentArchive {
    static final String CLAUDE_REINSTALL = "Reinstall Claude From The Agent Registry To Repair Its Executable";
    private static final Set<String> CLAUDE_ADAPTER = Set.of("claude-agent-acp", "./claude-agent-acp");
    private static final String CLAUDE_RELEASES = "https://github.com/agentclientprotocol/claude-agent-acp/releases/download/";
    private static final long MAX_DOWNLOAD = 256L * 1024 * 1024;
    private static final long MAX_EXPANDED = 1024L * 1024 * 1024;
    private static final int MAX_ENTRIES = 20000;
    private static final Duration ARCHIVE_LIMIT = Duration.ofMinutes(15);
    private static final Duration DOWNLOAD_LIMIT = Duration.ofMinutes(10);
    private static final Duration STALL_LIMIT = Duration.ofSeconds(30);
    private record Deadline(long expires, String stage) {}
    private static final Set<String> REDIRECT_HOSTS = Set.of("github.com", "release-assets.githubusercontent.com", "objects.githubusercontent.com");
    private static final Set<String> ORIGINS = Set.of("github.com", "dl.google.com", "downloads.cursor.com", "downloads.poolside.ai", "sfc-repo.snowflakecomputing.com", "static.devin.ai");

    private DesktopAgentArchive() { }

    static boolean supportedOrigin(String url) {
        try {
            URI uri = URI.create(url);
            return "https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null && ORIGINS.contains(uri.getHost().toLowerCase(Locale.ROOT))
                    && uri.getUserInfo() == null && uri.getFragment() == null && (uri.getPort() == -1 || uri.getPort() == 443);
        } catch (RuntimeException failure) { return false; }
    }

    static boolean bundledClaude(Distribution distribution) {
        return distribution.kind() == DistributionKind.ARCHIVE && distribution.platform().startsWith("darwin-")
                && CLAUDE_ADAPTER.contains(distribution.executable()) && !distribution.sha256().isBlank()
                && distribution.archiveUrl().startsWith(CLAUDE_RELEASES) && distribution.archiveUrl().endsWith(".zip");
    }

    static boolean needsClaudeReinstall(Path root, JsonObject receipt) {
        String platform = DesktopAgentFiles.platform();
        if (!platform.startsWith("darwin-") || !receipt.has("sourceProvider") || !AcpRegistry.ID.equals(receipt.get("sourceProvider").getAsString())
                || !receipt.has("sourceCandidate") || !"claude-acp".equals(receipt.get("sourceCandidate").getAsString())
                || !receipt.has("distributionId") || !("binary-" + platform).equals(receipt.get("distributionId").getAsString())) return false;
        Path helper = root.resolve("claude");
        return Files.isRegularFile(helper, LinkOption.NOFOLLOW_LINKS) && !Files.isExecutable(helper);
    }

    static Path install(Distribution distribution, Path stage, BooleanSupplier cancelled) throws Exception { return install(distribution, stage, cancelled, ignored -> { }); }

    static Path install(Distribution distribution, Path stage, BooleanSupplier cancelled, Consumer<InstallProgress> progress) throws Exception {
        return install(distribution, false, stage, cancelled, progress).content();
    }

    record Captured(Path content, String sha256) { }

    static Captured install(InstallReview review, Path stage, BooleanSupplier cancelled, Consumer<InstallProgress> progress) throws Exception {
        return install(review.distribution(), review.unreviewedApproved(), stage, cancelled, progress);
    }

    private static Captured install(Distribution distribution, boolean unreviewedApproved, Path stage, BooleanSupplier cancelled, Consumer<InstallProgress> progress) throws Exception {
        Deadline deadline = new Deadline(System.nanoTime() + ARCHIVE_LIMIT.toNanos(), "Agent Archive Setup");
        check(cancelled, deadline);
        if (distribution.sha256().isBlank() && !unreviewedApproved) throw new IOException("Confirm This Unreviewed Download Before Installing");
        if (!supportedOrigin(distribution.archiveUrl())) throw new IOException("This Archive Origin Has No Managed Download Adapter. Open The Original Source To Review Its Setup");
        URI uri = URI.create(distribution.archiveUrl());
        Path archive = stage.resolve("download");
        download(uri, archive, cancelled, deadline, progress);
        progress.accept(InstallProgress.stage("Verifying Download"));
        String digest = DesktopAgentFiles.fileDigest(archive, cancelled);
        if (!distribution.sha256().isBlank() && !digest.equalsIgnoreCase(distribution.sha256())) throw new IOException("Agent Download Does Not Match The Published SHA-256");
        Path content = stage.resolve("content");
        check(cancelled, deadline);
        DesktopAgentFiles.privateDirectory(content);
        String path = uri.getPath().toLowerCase(Locale.ROOT);
        Deadline extraction = new Deadline(deadline.expires(), "Agent Archive Extraction");
        progress.accept(InstallProgress.stage("Extracting Archive"));
        if (path.endsWith(".zip")) unzip(archive, content, cancelled, extraction);
        else if (path.endsWith(".tar.gz") || path.endsWith(".tgz") || path.endsWith(".tar.bz2") || path.endsWith(".tbz2")) untar(archive, content, path, cancelled, extraction);
        else {
            if (path.endsWith(".dmg") || path.endsWith(".pkg") || path.endsWith(".deb") || path.endsWith(".rpm") || path.endsWith(".msi") || path.endsWith(".appimage")) {
                throw new IOException("This Installer Format Requires The Provider's Own Setup Flow");
            }
            Path target = DesktopAgentFiles.confined(content, distribution.executable());
            check(cancelled, deadline);
            Files.createDirectories(target.getParent());
            check(cancelled, deadline);
            try (InputStream input = Files.newInputStream(archive); OutputStream output = Files.newOutputStream(target, StandardOpenOption.CREATE_NEW)) {
                transfer(input, output, MAX_DOWNLOAD, cancelled, extraction);
            }
        }
        Path executable = DesktopAgentFiles.confined(content, distribution.executable());
        check(cancelled, deadline);
        if (!Files.isRegularFile(executable)) throw new IOException("Reviewed Agent Executable Is Missing From The Archive");
        if (!DesktopAgentFiles.windows() && !executable.toFile().setExecutable(true, true)) throw new IOException("Agent Executable Permission Could Not Be Set");
        if (bundledClaude(distribution)) {
            Path helper = content.resolve("claude");
            if (!Files.isRegularFile(helper, LinkOption.NOFOLLOW_LINKS)) throw new IOException("The Bundled Claude Executable Is Missing From The Archive");
            executable(helper, 0700);
        }
        Files.delete(archive);
        return new Captured(content, digest);
    }

    private static void download(URI source, Path target, BooleanSupplier cancelled, Deadline overall, Consumer<InstallProgress> progress) throws Exception {
        URI current = source;
        long now = System.nanoTime();
        Deadline deadline = new Deadline(now + Math.min(DOWNLOAD_LIMIT.toNanos(), overall.expires() - now), "Agent Download");
        HttpClient client = JvmHttpClients.shared(HttpClient.Redirect.NEVER, true, null, Duration.ofSeconds(20));
        for (int redirects = 0; redirects <= 3; redirects++) {
            check(cancelled, deadline);
            validateUrl(current);
            check(cancelled, deadline);
            Duration timeout = Duration.ofNanos(Math.max(1, Math.min(Duration.ofSeconds(90).toNanos(), deadline.expires() - System.nanoTime())));
            HttpRequest request = HttpRequest.newBuilder(current).timeout(timeout).header("Accept", "application/octet-stream").GET().build();
            HttpResponse<InputStream> response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
            var timer = Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().factory());
            AtomicLong advanced = new AtomicLong(System.nanoTime());
            AtomicReference<String> stopped = new AtomicReference<>();
            try (InputStream body = response.body()) {
                if (!current.equals(response.uri())) throw new IOException("Agent Download Target Does Not Match The Reviewed Request");
                timer.scheduleAtFixedRate(() -> {
                    long sampled = System.nanoTime();
                    String reason = cancelled.getAsBoolean() ? "Agent Download Was Cancelled"
                            : sampled - deadline.expires() >= 0 ? "Agent Download Exceeded Its Time Limit"
                            : sampled - advanced.get() >= STALL_LIMIT.toNanos() ? "Agent Download Stalled For 30 Seconds" : null;
                    if (reason != null) {
                        stopped.compareAndSet(null, reason);
                        try { body.close(); } catch (IOException ignored) { }
                    }
                }, 0, 100, TimeUnit.MILLISECONDS);
                if (response.statusCode() >= 300 && response.statusCode() <= 399) {
                    URI next = current.resolve(response.headers().firstValue("location").orElseThrow(() -> new IOException("Agent Download Redirect Has No Destination")));
                    if (!current.getHost().equalsIgnoreCase(next.getHost()) && !(REDIRECT_HOSTS.contains(current.getHost()) && REDIRECT_HOSTS.contains(next.getHost()))) {
                        throw new IOException("Agent Download Redirect Changed Provider Host. Review The Original Source");
                    }
                    current = next;
                    continue;
                }
                if (response.statusCode() != 200) throw new IOException("Agent Download Returned HTTP " + response.statusCode());
                long expected = response.headers().firstValueAsLong("Content-Length").orElse(0);
                if (expected > MAX_DOWNLOAD) throw new IOException("Agent Download Exceeds 256 MiB");
                int total = (int) Math.max(0, expected);
                progress.accept(new InstallProgress("Downloading Archive", 0, total));
                long[] notified = { System.nanoTime() };
                long received;
                try (OutputStream output = Files.newOutputStream(target, StandardOpenOption.CREATE_NEW)) {
                    received = transfer(body, output, MAX_DOWNLOAD, cancelled, deadline, bytes -> {
                        long sampled = System.nanoTime();
                        advanced.set(sampled);
                        if (sampled - notified[0] >= TimeUnit.MILLISECONDS.toNanos(100) || total > 0 && bytes >= total) {
                            if (total == 0 || bytes <= total) progress.accept(new InstallProgress("Downloading Archive", (int) bytes, total));
                            notified[0] = sampled;
                        }
                    });
                }
                check(cancelled, deadline);
                if (stopped.get() != null) throw new IOException(stopped.get());
                if (total > 0 && received != total) throw new IOException("Agent Download Size Does Not Match Its Declared Length");
                progress.accept(new InstallProgress("Downloading Archive", (int) received, total));
                return;
            } catch (IOException failure) {
                if (stopped.get() != null) throw new IOException(stopped.get());
                throw failure;
            } finally { timer.shutdownNow(); }
        }
        throw new IOException("Agent Download Exceeded Its Redirect Limit");
    }

    private static void validateUrl(URI uri) throws Exception {
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getUserInfo() != null || uri.getFragment() != null
                || uri.getPort() != -1 && uri.getPort() != 443 || uri.getHost().equalsIgnoreCase("localhost")) {
            throw new IOException("Agent Download Requires A Public HTTPS URL Without Credentials");
        }
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        if (!ORIGINS.contains(host) && !REDIRECT_HOSTS.contains(host)) throw new IOException("Agent Download Host Has No Managed Adapter");
        for (InetAddress address : InetAddress.getAllByName(uri.getHost())) {
            byte[] bytes = address.getAddress();
            if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress() || address.isSiteLocalAddress() || address.isMulticastAddress()) {
                throw new IOException("Agent Download Cannot Target A Private Network Address");
            }
            if (bytes.length == 16 && (bytes[0] & 0xfe) == 0xfc || bytes.length == 4 && (bytes[0] & 0xff) == 100 && (bytes[1] & 0xc0) == 64) {
                throw new IOException("Agent Download Cannot Target A Private Or Shared Network Address");
            }
            if (bytes.length == 4) {
                int first = bytes[0] & 0xff;
                int second = bytes[1] & 0xff;
                int third = bytes[2] & 0xff;
                if (first == 0 || first >= 224 || first == 192 && second == 0 && (third == 0 || third == 2)
                        || first == 192 && second == 88 && third == 99 || first == 198 && (second == 18 || second == 19)
                        || first == 198 && second == 51 && third == 100 || first == 203 && second == 0 && third == 113) {
                    throw new IOException("Agent Download Cannot Target A Reserved Network Address");
                }
            } else if ((bytes[0] & 0xe0) != 0x20 || (bytes[0] & 0xff) == 0x20 && (bytes[1] & 0xff) == 0x02
                    || (bytes[0] & 0xff) == 0x20 && (bytes[1] & 0xff) == 0x01 && ((bytes[2] & 0xff) < 2 || (bytes[2] & 0xff) == 0x0d && (bytes[3] & 0xff) == 0xb8)
                    || (bytes[0] & 0xff) == 0x3f && (bytes[1] & 0xff) == 0xff && (bytes[2] & 0xf0) == 0) {
                throw new IOException("Agent Download Requires A Global Unicast Network Address");
            }
        }
    }

    private static void unzip(Path archive, Path root, BooleanSupplier cancelled, Deadline deadline) throws IOException {
        Set<Path> seen = new HashSet<>();
        long expanded = 0;
        try (ZipArchiveInputStream input = new ZipArchiveInputStream(new BufferedInputStream(Files.newInputStream(archive)))) {
            ZipArchiveEntry entry;
            while ((entry = input.getNextEntry()) != null) {
                check(cancelled, deadline);
                if (seen.size() >= MAX_ENTRIES || entry.isUnixSymlink() || !input.canReadEntryData(entry)) throw new IOException("Agent Archive Contains Unsupported Entries");
                if (entry.getName().equals("./") && entry.isDirectory()) continue;
                int type = entry.getUnixMode() & 0170000;
                if (type != 0 && type != 0100000 && type != 0040000) throw new IOException("Agent Archive Contains A Device Or Unsupported Entry");
                Path path = DesktopAgentFiles.confined(root, entry.getName());
                if (!seen.add(path)) throw new IOException("Agent Archive Contains Duplicate Paths");
                if (entry.isDirectory()) { Files.createDirectories(path); continue; }
                Files.createDirectories(path.getParent());
                try (OutputStream output = Files.newOutputStream(path, StandardOpenOption.CREATE_NEW)) {
                    expanded += transfer(input, output, Math.min(DesktopAgentFiles.MAX_FILE, MAX_EXPANDED - expanded), cancelled, deadline);
                }
                executable(path, entry.getUnixMode());
            }
        }
    }

    private static void untar(Path archive, Path root, String name, BooleanSupplier cancelled, Deadline deadline) throws IOException {
        Set<Path> seen = new HashSet<>();
        long expanded = 0;
        try (InputStream raw = new BufferedInputStream(Files.newInputStream(archive));
             InputStream decoded = name.endsWith(".bz2") || name.endsWith(".tbz2") ? new BZip2CompressorInputStream(raw) : new GzipCompressorInputStream(raw);
             TarArchiveInputStream input = new TarArchiveInputStream(new TarGate(decoded, cancelled, deadline))) {
            TarArchiveEntry entry;
            while ((entry = input.getNextEntry()) != null) {
                check(cancelled, deadline);
                if (entry.getName().equals("./") && entry.isDirectory()) continue;
                if (seen.size() >= MAX_ENTRIES || !entry.isFile() && !entry.isDirectory() || !input.canReadEntryData(entry) || entry.isSparse()) {
                    throw new IOException("Agent Archive Contains Links, Devices Or Unsupported Entries");
                }
                Path path = DesktopAgentFiles.confined(root, entry.getName());
                if (!seen.add(path)) throw new IOException("Agent Archive Contains Duplicate Paths");
                if (entry.isDirectory()) { Files.createDirectories(path); continue; }
                if (entry.getSize() < 0 || entry.getSize() > DesktopAgentFiles.MAX_FILE || entry.getSize() > MAX_EXPANDED - expanded) throw new IOException("Agent Archive Exceeds Its Expanded Size Limit");
                Files.createDirectories(path.getParent());
                try (OutputStream output = Files.newOutputStream(path, StandardOpenOption.CREATE_NEW)) {
                    expanded += transfer(input, output, Math.min(DesktopAgentFiles.MAX_FILE, MAX_EXPANDED - expanded), cancelled, deadline);
                }
                executable(path, entry.getMode());
            }
        }
    }

    private static void executable(Path path, int mode) throws IOException {
        if (!DesktopAgentFiles.windows() && (mode & 0111) != 0 && !path.toFile().setExecutable(true, true)) throw new IOException("Agent Archive Permissions Could Not Be Set");
    }

    private static final class TarGate extends InputStream {
        private static final int RECORD = 512;
        private static final int MAX_PAX = 65536;
        private static final int MAX_METADATA = 1024 * 1024;
        private static final int MAX_CHAIN = 8;
        private static final long MAX_STREAM = MAX_EXPANDED + MAX_METADATA + (long) MAX_ENTRIES * RECORD * 2;
        private static final Set<String> PAX_KEYS = Set.of("path", "linkpath", "size", "mtime", "atime", "ctime", "uid", "gid", "uname", "gname", "charset", "hdrcharset", "comment");
        private final InputStream source;
        private final BooleanSupplier cancelled;
        private final Deadline deadline;
        private final Set<String> keys = new HashSet<>();
        private byte[] pending = new byte[0];
        private int offset;
        private long remaining;
        private long consumed;
        private long localSize = -1;
        private int headers;
        private int metadata;
        private int chain;
        private boolean ended;

        private TarGate(InputStream source, BooleanSupplier cancelled, Deadline deadline) {
            this.source = source;
            this.cancelled = cancelled;
            this.deadline = deadline;
        }

        @Override public int read() throws IOException {
            byte[] value = new byte[1];
            return read(value, 0, 1) == -1 ? -1 : value[0] & 0xff;
        }

        @Override public int read(byte[] bytes, int start, int length) throws IOException {
            Objects.checkFromIndexSize(start, length, bytes.length);
            check(cancelled, deadline);
            if (length == 0) return 0;
            if (offset < pending.length) {
                int count = Math.min(length, pending.length - offset);
                System.arraycopy(pending, offset, bytes, start, count);
                offset += count;
                return count;
            }
            if (remaining != 0) {
                int count = take(bytes, start, (int) Math.min(Math.min(length, 32768), remaining));
                if (count == -1) throw new IOException("Agent TAR Payload Is Truncated");
                remaining -= count;
                return count;
            }
            if (ended || !header()) return -1;
            return read(bytes, start, length);
        }

        @Override public long skip(long count) throws IOException {
            byte[] bytes = new byte[8192];
            long total = 0;
            while (total < count) {
                check(cancelled, deadline);
                int read = read(bytes, 0, (int) Math.min(bytes.length, count - total));
                if (read == -1) break;
                total += read;
            }
            return total;
        }

        @Override public void close() throws IOException { source.close(); }

        private int take(byte[] bytes, int start, int length) throws IOException {
            check(cancelled, deadline);
            int count = source.read(bytes, start, Math.min(length, 32768));
            check(cancelled, deadline);
            if (count > 0 && (consumed += count) > MAX_STREAM) throw new IOException("Agent TAR Exceeds Its Decompressed Byte Limit");
            return count;
        }

        private boolean fill(byte[] bytes, int start, int length, boolean allowEnd) throws IOException {
            int total = 0;
            while (total < length) {
                int count = take(bytes, start + total, length - total);
                if (count == -1) {
                    if (allowEnd && total == 0) return false;
                    throw new IOException("Agent TAR Header Or Metadata Is Truncated");
                }
                if (count == 0) throw new IOException("Agent TAR Read Made No Progress");
                total += count;
            }
            return true;
        }

        private boolean header() throws IOException {
            byte[] record = new byte[RECORD];
            if (!fill(record, 0, record.length, true)) {
                if (chain != 0) throw new IOException("Agent TAR Metadata Has No Following Entry");
                ended = true;
                return false;
            }
            boolean zero = true;
            for (byte value : record) if (value != 0) { zero = false; break; }
            if (zero) {
                if (chain != 0) throw new IOException("Agent TAR Metadata Has No Following Entry");
                pending = record;
                offset = 0;
                ended = true;
                return true;
            }
            if (++headers > MAX_ENTRIES) throw new IOException("Agent TAR Exceeds Its Physical Header Limit");
            long checksum = 0;
            for (int index = 0; index < record.length; index++) checksum += index >= 148 && index < 156 ? 32 : record[index] & 0xff;
            if (octal(record, 148, 8) != checksum) throw new IOException("Agent TAR Header Checksum Is Invalid");
            long size = octal(record, 124, 12);
            int type = record[156] & 0xff;
            boolean extension = type == 'L' || type == 'K' || type == 'x' || type == 'X' || type == 'g';
            if (extension) {
                int limit = type == 'L' || type == 'K' ? 4097 : MAX_PAX;
                if (size > limit || ++chain > MAX_CHAIN || size > MAX_METADATA - metadata) throw new IOException("Agent TAR Metadata Exceeds Its Size Or Nesting Limit");
                metadata += (int) size;
                int padded = (int) ((size + RECORD - 1) / RECORD * RECORD);
                byte[] payload = new byte[padded];
                fill(payload, 0, payload.length, false);
                if (type == 'L' || type == 'K') {
                    int end = (int) size;
                    while (end > 0 && (payload[end - 1] == 0 || payload[end - 1] == '\n')) end--;
                    if (end > 4096) throw new IOException("Agent TAR Extended Name Exceeds Its Limit");
                    utf8(payload, 0, end);
                } else pax(payload, (int) size, type == 'g');
                pending = Arrays.copyOf(record, RECORD + padded);
                System.arraycopy(payload, 0, pending, RECORD, padded);
            } else {
                if (type != 0 && type != '0' && type != '5') throw new IOException("Agent TAR Contains Links, Sparse Data Or Unsupported Entries");
                if (size > DesktopAgentFiles.MAX_FILE || type == '5' && size != 0 || localSize != -1 && localSize != size) {
                    throw new IOException("Agent TAR Size Or PAX Framing Is Unsupported");
                }
                localSize = -1;
                chain = 0;
                remaining = (size + RECORD - 1) / RECORD * RECORD;
                pending = record;
            }
            offset = 0;
            return true;
        }

        private void pax(byte[] payload, int size, boolean global) throws IOException {
            int start = 0;
            int records = 0;
            while (start < size) {
                check(cancelled, deadline);
                if (++records > 128) throw new IOException("Agent TAR PAX Record Count Exceeds Its Limit");
                int space = start;
                long length = 0;
                while (space < size && payload[space] != ' ') {
                    int digit = payload[space++] - '0';
                    if (digit < 0 || digit > 9 || length > (size - start - digit) / 10L) throw new IOException("Agent TAR PAX Record Length Is Invalid");
                    length = length * 10 + digit;
                }
                if (space == start || space == size || length <= space - start + 2 || length > size - start) throw new IOException("Agent TAR PAX Record Is Truncated");
                int end = start + (int) length;
                if (payload[end - 1] != '\n') throw new IOException("Agent TAR PAX Record Is Unterminated");
                int equal = space + 1;
                while (equal < end - 1 && payload[equal] != '=') equal++;
                if (equal == space + 1 || equal == end - 1 || equal - space - 1 > 128 || end - equal - 2 > 4096) throw new IOException("Agent TAR PAX Key Or Value Exceeds Its Limit");
                String key = utf8(payload, space + 1, equal - space - 1);
                String value = utf8(payload, equal + 1, end - equal - 2);
                if (!PAX_KEYS.contains(key) || keys.add(key) && keys.size() > 128) throw new IOException("Agent TAR PAX Metadata Uses Unsupported Keys");
                if (Set.of("mtime", "atime", "ctime").contains(key) && !value.isEmpty() && !value.matches("-?[0-9]{1,20}(?:\\.[0-9]{1,9})?")) {
                    throw new IOException("Agent TAR PAX Time Requires A Bounded Decimal Value");
                }
                if (Set.of("uid", "gid").contains(key) && !value.isEmpty() && !value.matches("[0-9]{1,20}")) throw new IOException("Agent TAR PAX Identity Value Exceeds Its Limit");
                if (key.equals("size")) {
                    if (global || value.isEmpty() || value.length() > 12) throw new IOException("Agent TAR Global Or Empty PAX Size Is Unsupported");
                    long parsed = 0;
                    for (int index = 0; index < value.length(); index++) {
                        int digit = value.charAt(index) - '0';
                        if (digit < 0 || digit > 9 || parsed > (DesktopAgentFiles.MAX_FILE - digit) / 10) throw new IOException("Agent TAR PAX Size Exceeds Its Limit");
                        parsed = parsed * 10 + digit;
                    }
                    if (localSize != -1 && localSize != parsed) throw new IOException("Agent TAR PAX Sizes Conflict");
                    localSize = parsed;
                }
                start = end;
            }
        }

        private static long octal(byte[] bytes, int start, int length) throws IOException {
            long value = 0;
            boolean ended = false;
            boolean digit = false;
            for (int index = start; index < start + length; index++) {
                int character = bytes[index] & 0xff;
                if (character == 0 || character == ' ') { if (digit || character == 0) ended = true; continue; }
                if (ended || character < '0' || character > '7' || value > (Long.MAX_VALUE - 7) / 8) throw new IOException("Agent TAR Requires Bounded Octal Header Sizes");
                digit = true;
                value = value * 8 + character - '0';
            }
            return value;
        }

        private static String utf8(byte[] bytes, int start, int length) throws IOException {
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes, start, length)).toString();
        }
    }

    private static long transfer(InputStream input, OutputStream output, long maximum, BooleanSupplier cancelled, Deadline deadline) throws IOException { return transfer(input, output, maximum, cancelled, deadline, null); }

    private static long transfer(InputStream input, OutputStream output, long maximum, BooleanSupplier cancelled, Deadline deadline, LongConsumer advanced) throws IOException {
        byte[] buffer = new byte[32768];
        long total = 0;
        int count;
        while ((count = input.read(buffer)) != -1) {
            check(cancelled, deadline);
            if ((total += count) > maximum) throw new IOException("Agent Download Or Archive Exceeds Its Size Limit");
            output.write(buffer, 0, count);
            if (advanced != null) advanced.accept(total);
        }
        return total;
    }

    private static void check(BooleanSupplier cancelled, Deadline deadline) throws IOException {
        if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) throw new IOException("Agent Installation Was Cancelled");
        if (System.nanoTime() - deadline.expires() >= 0) throw new IOException(deadline.stage() + " Timed Out");
    }
}
