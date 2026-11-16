package redxax.oxy.remotely.host;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.ServerSocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DesktopAgentSocketSecurityTest {
    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void longUnicodeParentUsesPrivateBindableSocketDirectory(@TempDir Path temporary) throws Exception {
        Path parent = temporary.resolve("é".repeat(100)).resolve("agents").resolve("ipc");
        Path directory = DesktopAgentSocketSecurity.create(parent);
        Path socket = directory.resolve("mcp.sock");
        try {
            assertTrue(socket.toString().getBytes(StandardCharsets.UTF_8).length <= 103);
            assertEquals(PosixFilePermissions.fromString("rwx------"), Files.getPosixFilePermissions(directory));
            assertEquals(PosixFilePermissions.fromString("rwx------"), Files.getPosixFilePermissions(directory.getParent()));
            try (ServerSocketChannel listener = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
                listener.bind(UnixDomainSocketAddress.of(socket));
                DesktopAgentSocketSecurity.protect(directory, socket);
                assertNotNull(DesktopAgentSocketSecurity.verify(socket));
            }
            Path existing = directory.getParent().resolve("old-" + UUID.randomUUID().toString().substring(0, 8));
            Files.createDirectory(existing, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwxr-xr-x")));
            Path retained = null;
            try {
                Files.setPosixFilePermissions(existing, PosixFilePermissions.fromString("rwxr-xr-x"));
                retained = DesktopAgentSocketSecurity.create(existing);
                assertEquals(existing, retained.getParent());
                assertEquals(PosixFilePermissions.fromString("rwxr-xr-x"), Files.getPosixFilePermissions(existing));
                assertEquals(PosixFilePermissions.fromString("rwx------"), Files.getPosixFilePermissions(retained));
            } finally {
                if (retained != null) Files.deleteIfExists(retained);
                Files.deleteIfExists(existing);
            }
        } finally {
            Files.deleteIfExists(socket);
            Files.deleteIfExists(directory);
        }
    }
}
