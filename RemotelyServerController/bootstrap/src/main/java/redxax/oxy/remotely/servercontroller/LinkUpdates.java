package redxax.oxy.remotely.servercontroller;

import restudio.rebase.util.VerifiedDelta;
import restudio.rebase.util.VerifiedDelta.Identity;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Pattern;

import static redxax.oxy.remotely.servercontroller.LinkDownloads.requireRunning;

final class LinkUpdates {
    private static final String BUNDLE = "/remotely/link-runtime.jar";
    private static final String BUNDLE_HASH = "/remotely/link-runtime.sha256";
    private static final Duration PATCH_TIMEOUT = Duration.ofSeconds(8);
    private static final Duration JAR_TIMEOUT = Duration.ofSeconds(24);
    private static final long TEMP_AGE = Duration.ofDays(1).toMillis();
    private static final Pattern ARCHIVE = Pattern.compile("[a-f0-9]{64}\\.jar");
    private static final Pattern TEMPORARY = Pattern.compile("\\.stage-[0-9]+\\.tmp");
    private final Path state;
    private final Path cache;
    private final Path bundles;
    private final Path packages;
    private final LinkReleases.Source source;
    private final Consumer<String> diagnostics;
    private LinkReleases releases;
    private Candidate bundled;
    private Candidate offered;

    LinkUpdates(Path state, URI origin, Consumer<String> diagnostics) {
        this.state = state.toAbsolutePath().normalize();
        this.cache = this.state.resolve("runtime");
        this.bundles = cache.resolve("bundled");
        this.source = LinkReleases.Source.select(origin);
        this.packages = source == null ? null : cache.resolve(source.cache());
        this.diagnostics = Objects.requireNonNull(diagnostics);
    }

    List<Candidate> candidates(boolean autoUpdate) throws IOException {
        requireRunning();
        if (Files.notExists(state, LinkOption.NOFOLLOW_LINKS)) Files.createDirectories(state);
        checkDirectory(state, false);
        ensureCache(cache);
        releases = null;
        bundled = null;
        offered = null;
        IOException bundleFailure = null;
        try {
            ensureCache(bundles);
            bundled = bundled();
        } catch (IOException failure) {
            requireRunning();
            bundleFailure = failure;
            report("RemotelyLink Bundled Runtime Is Unavailable", failure);
        }

        Candidate last = null;
        if (source != null) {
            try {
                if (autoUpdate || !Files.notExists(packages, LinkOption.NOFOLLOW_LINKS)) {
                    ensureCache(packages);
                    releases = new LinkReleases(source);
                    LinkReleases.Release saved = receipt();
                    if (saved != null) last = cached(saved);
                    if (autoUpdate) {
                        try (var downloads = new LinkDownloads(source)) {
                            var latest = releases.latest(downloads, saved, last != null);
                            if (latest != null) offered = prepare(latest, last, downloads);
                        }
                    }
                }
            } catch (IOException | RuntimeException failure) {
                requireRunning();
                report("RemotelyLink Runtime Update Is Unavailable", failure);
            }
        }
        List<Candidate> candidates = new ArrayList<>(3);
        add(candidates, offered);
        add(candidates, last);
        add(candidates, bundled);
        requireRunning();
        if (candidates.isEmpty()) throw new IOException("No Verified RemotelyLink Runtime Is Available", bundleFailure);
        return List.copyOf(candidates);
    }

    void accepted(Candidate candidate) throws IOException {
        requireRunning();
        checkDirectory(state, false);
        checkDirectory(cache, true);
        if (releases != null) {
            checkDirectory(packages, true);
            LinkReleases.Release current = receipt();
            var selected = candidate.release;
            if (selected != null && (current == null || selected.version().compareTo(current.version()) > 0)) {
                save(selected);
                current = selected;
            }
            if (current != null || Files.notExists(packages.resolve("accepted.json"), LinkOption.NOFOLLOW_LINKS)) {
                Set<Path> keep = new HashSet<>();
                keep.add(candidate.path());
                if (current != null) keep.add(archive(packages, current.artifact().sha256()));
                if (offered != null) keep.add(offered.path());
                prune(packages, keep);
            }
        }
        if (bundled != null) {
            checkDirectory(bundles, true);
            prune(bundles, Set.of(bundled.path()));
        }
    }

    private static void add(List<Candidate> candidates, Candidate candidate) {
        if (candidate != null && candidates.stream().noneMatch(entry -> entry.identity.equals(candidate.identity))) {
            candidates.add(candidate);
        }
    }

    private LinkReleases.Release receipt() throws IOException {
        Path receipt = packages.resolve("accepted.json");
        if (Files.notExists(receipt, LinkOption.NOFOLLOW_LINKS)) return null;
        try {
            if (!Files.isRegularFile(receipt, LinkOption.NOFOLLOW_LINKS)) throw new IOException("RemotelyLink Runtime Receipt Is Unsafe");
            try (InputStream input = Files.newInputStream(receipt, LinkOption.NOFOLLOW_LINKS)) {
                byte[] bytes = input.readNBytes(LinkReleases.RECEIPT_LIMIT + 1);
                if (bytes.length > LinkReleases.RECEIPT_LIMIT) throw new IOException("RemotelyLink Runtime Receipt Is Too Large");
                return releases.receipt(bytes);
            }
        } catch (IOException failure) {
            requireRunning();
            report("RemotelyLink Runtime Receipt Could Not Be Verified", failure);
            return null;
        }
    }

    private void save(LinkReleases.Release release) throws IOException {
        Path staged = stage(packages);
        try {
            Files.write(staged, release.receipt(), StandardOpenOption.TRUNCATE_EXISTING, LinkOption.NOFOLLOW_LINKS);
            publish(staged, packages.resolve("accepted.json"));
        } finally {
            discard(staged);
        }
    }

    private Candidate cached(LinkReleases.Release release) throws IOException {
        Identity artifact = release.artifact();
        if (bundled != null && bundled.identity.equals(artifact)) return new Candidate(bundled.path(), artifact, release);
        Path path = archive(packages, artifact.sha256());
        return verified(path, artifact.sha256(), artifact.bytes()) == null ? null : new Candidate(path, artifact, release);
    }

    private Candidate bundled() throws IOException {
        String hash = LinkReleases.hash(new String(LinkReleases.resourceBytes(BUNDLE_HASH, 128), StandardCharsets.US_ASCII).strip());
        Path path = archive(bundles, hash);
        Identity existing = verified(path, hash, 0);
        if (existing != null) return new Candidate(path, existing, null);
        Path staged = stage(bundles);
        try (InputStream input = LinkReleases.resource(BUNDLE)) {
            var digest = LinkReleases.digest();
            long total = 0;
            try (var output = Files.newOutputStream(staged, StandardOpenOption.TRUNCATE_EXISTING, LinkOption.NOFOLLOW_LINKS)) {
                byte[] buffer = new byte[65536];
                for (int count; (count = input.read(buffer)) != -1; ) {
                    requireRunning();
                    total += count;
                    if (total > LinkReleases.JAR_LIMIT) throw new IOException("RemotelyLink Bundled Runtime Is Too Large");
                    output.write(buffer, 0, count);
                    digest.update(buffer, 0, count);
                }
            }
            if (total == 0 || !hash.equals(HexFormat.of().formatHex(digest.digest()))) {
                throw new IOException("RemotelyLink Bundled Runtime Identity Changed");
            }
            publish(staged, path);
            return new Candidate(path, new Identity(hash, total), null);
        } finally {
            discard(staged);
        }
    }

    private Candidate prepare(LinkReleases.Release release, Candidate last, LinkDownloads downloads) throws IOException {
        if (last != null && last.identity.equals(release.artifact())) return new Candidate(last.path(), last.identity, release);
        Candidate cached = cached(release);
        if (cached != null) return cached;

        Identity artifact = release.artifact();
        Path path = archive(packages, artifact.sha256());
        Path staged = stage(packages);
        try {
            if (!applyPatch(release, last, downloads, staged)) {
                downloads.file(source.artifact(artifact, "controller.jar"), staged, artifact.bytes(), JAR_TIMEOUT);
                if (verified(staged, artifact.sha256(), artifact.bytes()) == null) {
                    throw new IOException("RemotelyLink Downloaded Runtime Identity Changed");
                }
            }
            publish(staged, path);
            return new Candidate(path, artifact, release);
        } finally {
            discard(staged);
        }
    }

    private boolean applyPatch(LinkReleases.Release release, Candidate last, LinkDownloads downloads, Path output) throws IOException {
        LinkReleases.Patch patch = release.patch();
        if (patch == null) return false;
        Candidate base = last != null && last.identity.equals(patch.base()) ? last : bundled;
        if (base == null || !base.identity.equals(patch.base())) return false;
        Path staged = stage(packages);
        try {
            downloads.file(source.artifact(patch.artifact(), "controller.jar.delta"), staged, patch.artifact().bytes(), PATCH_TIMEOUT);
            LinkReleases.DELTA.apply(base.path(), staged, output, patch.base(), patch.artifact(), release.artifact());
            return true;
        } catch (IOException failure) {
            requireRunning();
            report("RemotelyLink Runtime Delta Could Not Be Applied", failure);
            return false;
        } finally {
            discard(staged);
        }
    }

    private Identity verified(Path path, String hash, long expectedBytes) throws IOException {
        try {
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return null;
            long bytes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).size();
            if (bytes < 1 || bytes > LinkReleases.JAR_LIMIT || expectedBytes != 0 && bytes != expectedBytes
                    || !VerifiedDelta.fingerprint(path, bytes).equals(hash)) return null;
            return new Identity(hash, bytes);
        } catch (IOException failure) {
            requireRunning();
            report("RemotelyLink Runtime Archive Could Not Be Verified", failure);
            return null;
        }
    }

    private static Path archive(Path directory, String hash) {
        return directory.resolve(hash + ".jar");
    }

    private static Path stage(Path directory) throws IOException {
        requireRunning();
        checkDirectory(directory, true);
        return Files.createTempFile(directory, ".stage-", ".tmp");
    }

    private static void publish(Path staged, Path target) throws IOException {
        requireRunning();
        checkDirectory(target.getParent(), true);
        try (var file = FileChannel.open(staged, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
            file.force(true);
        }
        Files.move(staged, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    private static void ensureCache(Path directory) throws IOException {
        try {
            if (posix(directory)) Files.createDirectory(directory, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            else Files.createDirectory(directory);
        } catch (FileAlreadyExistsException existing) {
            checkDirectory(directory, true);
        }
    }

    private static boolean posix(Path path) {
        return path.getFileSystem().supportedFileAttributeViews().contains("posix");
    }

    private static void checkDirectory(Path path, boolean privateCache) throws IOException {
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) throw new IOException("RemotelyLink Runtime Directory Is Unsafe " + path);
        if (privateCache && posix(path)) {
            Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS);
            if (permissions.contains(PosixFilePermission.GROUP_WRITE) || permissions.contains(PosixFilePermission.OTHERS_WRITE)) {
                throw new IOException("RemotelyLink Runtime Directory Allows External Writes " + path);
            }
        }
    }

    private void prune(Path directory, Set<Path> keep) {
        long stale = System.currentTimeMillis() - TEMP_AGE;
        try (var files = Files.newDirectoryStream(directory)) {
            for (Path file : files) {
                requireRunning();
                if (keep.contains(file)) continue;
                String name = file.getFileName().toString();
                boolean archive = ARCHIVE.matcher(name).matches();
                boolean expired = TEMPORARY.matcher(name).matches() && Files.getLastModifiedTime(file, LinkOption.NOFOLLOW_LINKS).toMillis() < stale;
                if ((archive || expired) && !Files.isDirectory(file, LinkOption.NOFOLLOW_LINKS)) discard(file);
            }
        } catch (IOException failure) {
            if (!Thread.currentThread().isInterrupted()) report("RemotelyLink Runtime Cache Could Not Be Pruned", failure);
        }
    }

    private void discard(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException failure) {
            report("RemotelyLink Runtime Cache File Could Not Be Removed", failure);
        }
    }

    private void report(String message, Exception failure) {
        diagnostics.accept(message + " (" + failure.getMessage() + ")");
    }

    static final class Candidate {
        private final Path path;
        private final Identity identity;
        private final LinkReleases.Release release;

        private Candidate(Path path, Identity identity, LinkReleases.Release release) {
            this.path = path;
            this.identity = identity;
            this.release = release;
        }

        Path path() { return path; }
        String version() { return release == null ? "bundled" : release.version().name(); }
        String sha256() { return identity.sha256(); }
    }
}
