package redxax.oxy.remotely.servers;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.MessageDigestSpi;
import java.security.NoSuchAlgorithmException;
import java.security.Provider;
import java.security.Security;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

@Isolated
class QuickServerSyncManagerTest {
    @Test
    void hashesEachEqualSizeFileOnceAndAppliesCopiesAndRemovals(@TempDir Path root) throws Exception {
        Path source = Files.createDirectory(root.resolve("source"));
        Path target = Files.createDirectory(root.resolve("target"));
        Path sourceRegion = Files.createDirectory(source.resolve("region"));
        Path targetRegion = Files.createDirectory(target.resolve("region"));
        FileTime common = FileTime.from(Instant.ofEpochSecond(12_000));
        for (Path file : List.of(sourceRegion.resolve("changed.mca"), targetRegion.resolve("changed.mca"),
                sourceRegion.resolve("same.mca"), targetRegion.resolve("same.mca"))) {
            Files.writeString(file, file.equals(targetRegion.resolve("changed.mca")) ? "old!" : "data");
            Files.setLastModifiedTime(file, common);
        }
        Path stable = targetRegion.resolve("same.mca");
        FileTime stableTargetTime = FileTime.from(Instant.ofEpochSecond(12_000, 500_000_000));
        Files.setLastModifiedTime(stable, stableTargetTime);
        stableTargetTime = Files.getLastModifiedTime(stable);
        Path removed = Files.createDirectory(target.resolve("removed"));
        Files.writeString(removed.resolve("old.dat"), "obsolete");
        Files.writeString(source.resolve("level.dat"), "new world metadata");
        Files.writeString(source.resolve("session.lock"), "source-lock");
        Files.writeString(target.resolve("session.lock"), "target-lock");
        Path largeSource = sourceRegion.resolve("r.-1.0.mca");
        Path largeTarget = targetRegion.resolve(largeSource.getFileName());
        try (var from = new RandomAccessFile(largeSource.toFile(), "rw"); var to = new RandomAccessFile(largeTarget.toFile(), "rw")) {
            long size = 17L * 1024 * 1024;
            from.setLength(size);
            to.setLength(size);
            from.writeByte(7);
            to.writeByte(3);
        }
        Files.setLastModifiedTime(largeSource, common);
        Files.setLastModifiedTime(largeTarget, common);

        DigestCounter counter = new DigestCounter(MessageDigest.getInstance("SHA-256").getProvider());
        assertEquals(1, Security.insertProviderAt(counter, 1));
        try {
            QuickServerSyncManager.syncWorld(source, target);
        } finally {
            Security.removeProvider(counter.getName());
        }

        try (var copied = new RandomAccessFile(largeTarget.toFile(), "r")) {
            assertEquals(7, copied.readUnsignedByte());
        }
        assertEquals(6, counter.hashes);
        assertEquals("data", Files.readString(targetRegion.resolve("changed.mca")));
        assertEquals(stableTargetTime, Files.getLastModifiedTime(stable));
        assertEquals("new world metadata", Files.readString(target.resolve("level.dat")));
        assertFalse(Files.exists(removed));
        assertEquals("target-lock", Files.readString(target.resolve("session.lock")));
    }

    @Test
    void insufficientDiskSpaceRejectsBeforeCopiesAndDeletes(@TempDir Path root) throws Exception {
        assumeTrue(root.getFileSystem().supportedFileAttributeViews().contains("unix"));
        Path source = Files.createDirectory(root.resolve("source"));
        Path target = Files.createDirectory(root.resolve("target"));
        Path unchanged = Files.writeString(target.resolve("retired.dat"), "preserve before admission");
        Path replacement = Files.writeString(target.resolve("level.dat"), "old");
        Files.writeString(source.resolve("level.dat"), "new world metadata");
        Path oversized = source.resolve("oversized.dat");
        long required = Math.addExact(Files.getFileStore(target).getTotalSpace(), 1L);
        try (var sparse = new RandomAccessFile(oversized.toFile(), "rw")) {
            sparse.setLength(required);
        } catch (IOException unavailable) {
            assumeTrue(false, "Fixture filesystem cannot represent a sparse file bigger than its usable space");
        }

        IOException failure = assertThrows(IOException.class, () -> QuickServerSyncManager.syncWorld(source, target));
        assertTrue(failure.getMessage().startsWith("Not Enough Disk Space"), failure::getMessage);
        assertEquals("old", Files.readString(replacement));
        assertEquals("preserve before admission", Files.readString(unchanged));
        assertFalse(Files.exists(target.resolve(oversized.getFileName())));
    }

    private static final class DigestCounter extends Provider {
        private final Thread owner = Thread.currentThread();
        private int hashes;

        private DigestCounter(Provider delegate) {
            super("WorldSyncDigestCounter", "1", "Counts SHA-256 digests in the world sync test");
            putService(new Service(this, "MessageDigest", "SHA-256", MessageDigestSpi.class.getName(), List.of(), Map.of()) {
                @Override public Object newInstance(Object parameter) throws NoSuchAlgorithmException {
                    MessageDigest digest = MessageDigest.getInstance("SHA-256", delegate);
                    return new MessageDigestSpi() {
                        @Override protected void engineUpdate(byte input) { digest.update(input); }
                        @Override protected void engineUpdate(byte[] input, int offset, int len) { digest.update(input, offset, len); }
                        @Override protected byte[] engineDigest() {
                            if (Thread.currentThread() == owner) hashes++;
                            return digest.digest();
                        }
                        @Override protected void engineReset() { digest.reset(); }
                    };
                }
            });
        }
    }
}
