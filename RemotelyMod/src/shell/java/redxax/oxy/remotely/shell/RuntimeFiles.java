package redxax.oxy.remotely.shell;

import restudio.distribution.Distribution;
import restudio.distribution.MinecraftRuntime;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Properties;

final class RuntimeFiles {
    static Path application(Path game) {
        try (InputStream input = resource("restudio/distribution.properties")) {
            Properties release = new Properties();
            release.load(input);
            long size = Long.parseLong(release.getProperty("size"));
            return MinecraftRuntime.select(game, size, () -> resource("remotely/application.jar"));
        } catch (IOException error) {
            throw new UncheckedIOException("Could not select the Remotely application", error);
        }
    }

    static Path adapter(Path game) {
        String digest = Distribution.identity().hostContract();
        try {
            Path directory = Files.createDirectories(game.resolve(".remotely").resolve(digest));
            Path target = directory.resolve("remotely.jar");
            if (Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS) && matches(target, digest)) return target;
            Path pending = Files.createTempFile(directory, "adapter", ".tmp");
            try (InputStream input = resource("remotely/adapter.jar")) {
                Files.copy(input, pending, StandardCopyOption.REPLACE_EXISTING);
                if (!matches(pending, digest)) throw new IOException("Invalid bundled Remotely adapter");
                Files.move(pending, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(pending);
            }
            return target;
        } catch (IOException error) {
            throw new UncheckedIOException("Could not load the Remotely adapter", error);
        }
    }

    private static InputStream resource(String name) throws IOException {
        InputStream input = RuntimeFiles.class.getResourceAsStream("/META-INF/" + name);
        if (input == null) throw new IOException("Missing Remotely " + name);
        return input;
    }

    private static boolean matches(Path path, String expected) throws IOException {
        try (DigestInputStream input = new DigestInputStream(Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS), MessageDigest.getInstance("SHA-256"))) {
            input.transferTo(OutputStream.nullOutputStream());
            return HexFormat.of().formatHex(input.getMessageDigest().digest()).equals(expected);
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }
}
