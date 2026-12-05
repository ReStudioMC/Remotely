package redxax.oxy.remotely.servercontroller.bukkit;

import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;

final class SunscreenAddonInstall {
    static void install(JavaPlugin plugin, Plugin sunscreen, Path state) throws IOException {
        Path base = sunscreen == null ? state.resolveSibling("Sunscreen") : sunscreen.getDataFolder().toPath();
        if (sunscreen == null && !Files.isDirectory(base)) return;
        Path target = base.resolve("addons/remotely-presentation.jar");
        try (InputStream archive = plugin.getResource("remotely/sunscreen-addon.zip")) {
            if (!sync(target, state.resolve("sunscreen-addon.sha256"), archive == null ? null : archive.readAllBytes())) {
                plugin.getLogger().warning("A Different Sunscreen Addon Already Owns " + target);
            }
        }
    }

    static boolean sync(Path target, Path receipt, byte[] bytes) throws IOException {
        List<String> owned = Files.isRegularFile(receipt, LinkOption.NOFOLLOW_LINKS) ? Files.readAllLines(receipt) : List.of();
        String desired = bytes == null ? "" : hash(bytes);
        String current = null;
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS) || Files.size(target) >= 1024 * 1024) return false;
            current = hash(Files.readAllBytes(target));
            if (current.equals(desired)) {
                if (owned.size() > 1 && owned.contains(current)) record(receipt, List.of(current));
                return true;
            }
            if (!owned.contains(current)) return false;
        }
        if (bytes == null) {
            if (current != null) Files.delete(target);
            Files.deleteIfExists(receipt);
            return true;
        }
        Files.createDirectories(target.getParent());
        Files.createDirectories(receipt.getParent());
        Path staged = Files.createTempFile(target.getParent(), ".remotely-addon-", ".tmp");
        try {
            Files.write(staged, bytes);
            record(receipt, current == null ? List.of(desired) : List.of(current, desired));
            if (current == null) Files.move(staged, target);
            else {
                replace(staged, target);
                record(receipt, List.of(desired));
            }
        } finally {
            Files.deleteIfExists(staged);
        }
        return true;
    }

    private static void record(Path receipt, List<String> identities) throws IOException {
        Path staged = Files.createTempFile(receipt.getParent(), ".sunscreen-addon-", ".tmp");
        try {
            Files.write(staged, identities);
            replace(staged, receipt);
        } finally {
            Files.deleteIfExists(staged);
        }
    }

    private static void replace(Path staged, Path target) throws IOException {
        try {
            Files.move(staged, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException ignored) {
            Files.move(staged, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static String hash(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
    }
}
