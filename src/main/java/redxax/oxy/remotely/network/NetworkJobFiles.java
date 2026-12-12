package redxax.oxy.remotely.network;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import restudio.rebase.platform.jvm.NativeFileAttributes;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Predicate;

final class NetworkJobFiles<T> {
    private record Stamp(Object key, FileTime created, FileTime modified, FileTime changed, long size) {}
    private record Entry<T>(Stamp stamp, T job) {}
    private record Read<T>(Path path, Entry<T> entry, NetworkPersistenceException failure) {}

    private final Path directory;
    private final String kind;
    private final Function<Path, T> reader;
    private final Map<Path, Entry<T>> cache = new HashMap<>();

    NetworkJobFiles(Path applicationDirectory, String folder, String kind, Function<Path, T> reader) {
        if (applicationDirectory == null) throw new IllegalArgumentException("Application directory is required");
        this.directory = applicationDirectory.resolve("networks").resolve(folder).toAbsolutePath().normalize();
        this.kind = kind;
        this.reader = reader;
    }

    Path directory() {
        return directory;
    }

    static JsonObject readJson(Path path) throws IOException {
        try (Reader reader = new BufferedReader(new InputStreamReader(Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS), StandardCharsets.UTF_8.newDecoder()))) {
            return JsonParser.parseReader(reader).getAsJsonObject();
        }
    }

    List<T> loadMatching(Predicate<T> include) {
        ensureDirectory();
        List<Path> paths;
        try (var files = Files.list(directory)) {
            paths = files.filter(path -> path.getFileName().toString().endsWith(".json"))
                    .sorted(Comparator.comparing(path -> path.getFileName().toString())).toList();
        } catch (IOException | UncheckedIOException exception) {
            throw new NetworkPersistenceException("Failed to list " + kind + "s in " + directory, exception);
        }
        cache.keySet().retainAll(new HashSet<>(paths));
        Map<Path, Stamp> changes = new LinkedHashMap<>();
        for (Path path : paths) {
            Stamp stamp = changed(path);
            if (stamp != null) changes.put(path, stamp);
        }
        NetworkPersistenceException failure = null;
        for (Read<T> read : NetworkJobRepository.readDirectory(List.copyOf(changes.keySet()), path -> read(path, changes.get(path)))) {
            if (read.failure() != null) {
                if (failure == null) failure = read.failure();
                else failure.addSuppressed(read.failure());
            } else if (read.entry() != null) {
                cache.put(read.path(), read.entry());
            }
        }
        if (failure != null) throw failure;
        return paths.stream().map(cache::get).filter(Objects::nonNull).map(Entry::job).filter(include).toList();
    }

    Optional<T> load(Path file) {
        Path path = directory.resolve(file).normalize();
        if (!directory.equals(path.getParent()) || !path.getFileName().toString().endsWith(".json")) {
            throw new NetworkPersistenceException("Invalid " + kind + " path " + file);
        }
        Stamp stamp = changed(path);
        if (stamp != null) {
            Read<T> read = read(path, stamp);
            if (read.failure() != null) throw read.failure();
            if (read.entry() != null) cache.put(path, read.entry());
        }
        return Optional.ofNullable(cache.get(path)).map(Entry::job);
    }

    private Stamp changed(Path path) {
        Stamp current = stamp(path);
        Entry<T> previous = cache.get(path);
        if (previous != null && previous.stamp().key() != null && previous.stamp().equals(current)) return null;
        cache.remove(path);
        return current;
    }

    private Read<T> read(Path path, Stamp before) {
        for (int attempt = 0; attempt < 3; attempt++) {
            T job = null;
            NetworkPersistenceException failure = null;
            try {
                job = reader.apply(path);
            } catch (NetworkPersistenceException exception) {
                failure = exception;
            }
            Stamp after = stamp(path);
            if (after == null) return new Read<>(path, null, null);
            if (before.equals(after)) return new Read<>(path, failure == null ? new Entry<>(after, job) : null, failure);
            before = after;
        }
        throw new NetworkPersistenceException("File changed while reading " + kind + " " + path);
    }

    private Stamp stamp(Path path) {
        try {
            if (path.getFileSystem().supportedFileAttributeViews().contains("unix")) {
                Map<String, Object> values = Files.readAttributes(path, "unix:fileKey,creationTime,lastModifiedTime,ctime,size,isRegularFile", LinkOption.NOFOLLOW_LINKS);
                if (!Boolean.TRUE.equals(values.get("isRegularFile"))) throw new IOException("Expected a regular file");
                return new Stamp(values.get("fileKey"), (FileTime) values.get("creationTime"), (FileTime) values.get("lastModifiedTime"),
                        (FileTime) values.get("ctime"), (Long) values.get("size"));
            }
            BasicFileAttributes values = NativeFileAttributes.read(path);
            if (!values.isRegularFile()) throw new IOException("Expected a regular file");
            return new Stamp(values.fileKey(), values.creationTime(), values.lastModifiedTime(), NativeFileAttributes.changed(values), values.size());
        } catch (NoSuchFileException absent) {
            return null;
        } catch (IOException exception) {
            throw new NetworkPersistenceException("Failed to inspect " + kind + " " + path, exception);
        }
    }

    void save(String jobId, String json) {
        ensureDirectory();
        Path target = directory.resolve(UUID.fromString(jobId) + ".json");
        Path temporary = null;
        try {
            temporary = Files.createTempFile(directory, jobId + ".", ".tmp");
            Files.writeString(temporary, json + System.lineSeparator(), StandardCharsets.UTF_8);
            try {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException exception) {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
            }
            cache.remove(target);
        } catch (IOException exception) {
            throw new NetworkPersistenceException("Failed to save " + kind + " " + jobId, exception);
        } finally {
            if (temporary != null) {
                try {
                    Files.deleteIfExists(temporary);
                } catch (IOException ignored) {
                }
            }
        }
    }

    private void ensureDirectory() {
        try {
            Files.createDirectories(directory);
        } catch (IOException exception) {
            throw new NetworkPersistenceException("Failed to create " + kind + " directory " + directory, exception);
        }
    }
}
