package redxax.oxy.remotely.host;

import com.sun.jna.Native;
import com.sun.jna.Library;
import com.sun.jna.Platform;
import com.sun.jna.Pointer;
import com.sun.jna.WString;
import com.sun.jna.platform.win32.Advapi32;
import com.sun.jna.platform.win32.Advapi32Util;
import com.sun.jna.platform.win32.Kernel32;
import com.sun.jna.platform.win32.KnownFolders;
import com.sun.jna.platform.win32.Shell32Util;
import com.sun.jna.platform.win32.WinBase;
import com.sun.jna.platform.win32.WinDef.DWORD;
import com.sun.jna.platform.win32.WinNT;
import com.sun.jna.ptr.IntByReference;
import com.sun.jna.ptr.PointerByReference;
import com.sun.jna.ptr.ShortByReference;
import com.sun.jna.win32.StdCallLibrary;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;
import java.util.HexFormat;
import java.util.UUID;

public final class DesktopAgentSocketSecurity {
    private static final int OWNER = 1;
    private static final int DACL = 4;
    private static final int PROTECTED_DACL = 0x80000000;
    private static final int FILE_OBJECT = 1;
    private static final int FILE_ALL_ACCESS = 0x001f01ff;
    private static final int GENERIC_ALL = 0x10000000;
    private static final int PARENT_MUTATION = 0x000d0040;
    private static final Set<String> PRIVILEGED = Set.of("S-1-5-18", "S-1-5-32-544", "S-1-5-80-956008885-3418522649-1831038044-1853292631-2271478464");

    private DesktopAgentSocketSecurity() { }

    public static Path storageRoot(Path applicationRoot) {
        return Platform.isWindows() ? WindowsStorage.ROOT : applicationRoot.toAbsolutePath().normalize();
    }

    private static final class WindowsStorage {
        private static final Path ROOT = locate();

        private static Path locate() {
            try {
                String user = UUID.nameUUIDFromBytes(Windows.currentSid().getBytes(StandardCharsets.UTF_8)).toString().replace("-", "");
                return Path.of(Shell32Util.getKnownFolderPath(KnownFolders.FOLDERID_ProgramData)).toAbsolutePath().normalize()
                        .resolve("ReStudio-Agents-" + user.substring(0, 24));
            } catch (IOException | RuntimeException failure) {
                throw new IllegalStateException("Protected Agent Storage Is Unavailable", failure);
            }
        }
    }

    public static Path privateDirectory(Path directory) throws IOException {
        if (directory == null || !directory.isAbsolute()) throw new IOException("Private Directory Must Use An Absolute Path");
        Path normalized = directory.normalize();
        Path parent = normalized.getParent();
        if (parent == null) throw new IOException("A Filesystem Root Cannot Be A Private Directory");
        if (!Files.exists(parent, LinkOption.NOFOLLOW_LINKS)) privateDirectory(parent);
        if (Platform.isWindows()) return Windows.exactDirectory(normalized);
        if (!Files.getFileStore(parent).supportsFileAttributeView("posix")) throw new IOException("Private Directory Requires Enforced POSIX Permissions");
        posixAncestors(parent);
        if (!Files.exists(normalized, LinkOption.NOFOLLOW_LINKS)) {
            try { Files.createDirectory(normalized, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))); }
            catch (FileAlreadyExistsException raced) { }
        }
        if (!Files.isDirectory(normalized, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(normalized)
                || !Files.getPosixFilePermissions(normalized, LinkOption.NOFOLLOW_LINKS).equals(PosixFilePermissions.fromString("rwx------"))
                || ((Number) Files.getAttribute(normalized, "unix:uid", LinkOption.NOFOLLOW_LINKS)).intValue() != Posix.INSTANCE.geteuid()) {
            throw new IOException("Private Directory Must Be Owned By The Current User With Mode 0700");
        }
        return normalized;
    }

    static Path create(Path parent) throws IOException {
        if (!parent.isAbsolute()) throw new IOException("Private Relay Directory Must Be Absolute");
        if (Platform.isWindows()) return Windows.create(privateDirectory(parent.toAbsolutePath().normalize()));
        String name = "acp-" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
        int limit = Platform.isMac() ? 103 : 107;
        Path directory = parent.resolve(name);
        if (directory.resolve("mcp.sock").toString().getBytes(StandardCharsets.UTF_8).length > limit) {
            Path temporary = Path.of("/tmp").toRealPath();
            parent = temporary.resolve("restudio-agents-" + Integer.toUnsignedString(Posix.INSTANCE.geteuid()));
            privateDirectory(parent);
            directory = parent.resolve(name);
        }
        if (directory.resolve("mcp.sock").toString().getBytes(StandardCharsets.UTF_8).length > limit) {
            throw new IOException("Private Local IPC Directory Path Is Too Long");
        }
        Files.createDirectories(parent);
        if (!Files.getFileStore(parent).supportsFileAttributeView("posix")) throw new IOException("Private Local IPC Requires Enforced File Permissions");
        return privateDirectory(directory);
    }

    static void protect(Path directory, Path socket) throws IOException {
        if (Platform.isWindows()) Windows.protect(directory, socket);
        else Files.setPosixFilePermissions(socket, PosixFilePermissions.fromString("rw-------"));
    }

    static Object verify(Path socket) throws IOException {
        Path parent = socket.getParent();
        if (!socket.isAbsolute() || parent == null || Files.isSymbolicLink(parent)) throw new IOException("Private Relay Path Is Invalid");
        if (Platform.isWindows()) return Windows.verify(parent, socket);
        else {
            posixAncestors(parent);
            if (!Files.getPosixFilePermissions(parent, LinkOption.NOFOLLOW_LINKS).equals(PosixFilePermissions.fromString("rwx------"))
                    || !Files.getPosixFilePermissions(socket, LinkOption.NOFOLLOW_LINKS).equals(PosixFilePermissions.fromString("rw-------"))
                    || !Files.getOwner(parent, LinkOption.NOFOLLOW_LINKS).equals(Files.getOwner(socket, LinkOption.NOFOLLOW_LINKS))) {
                throw new IOException("Private Relay File Permissions Changed");
            }
        }
        BasicFileAttributes attributes = Files.readAttributes(socket, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (attributes.fileKey() == null) throw new IOException("Private Relay Socket Identity Is Unavailable");
        return attributes.fileKey();
    }

    private static void posixAncestors(Path directory) throws IOException {
        int user = Posix.INSTANCE.geteuid();
        for (Path current = directory; current != null; current = current.getParent()) {
            if (!Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(current)) throw new IOException("Private Directory Cannot Use Symbolic Link Parents");
            int owner = ((Number) Files.getAttribute(current, "unix:uid", LinkOption.NOFOLLOW_LINKS)).intValue();
            int mode = ((Number) Files.getAttribute(current, "unix:mode", LinkOption.NOFOLLOW_LINKS)).intValue();
            if (owner != user && owner != 0 || (mode & 0022) != 0 && !((mode & 01000) != 0 && owner == 0)) {
                throw new IOException("Other Users Can Replace A Private Directory Parent");
            }
        }
    }

    private static final class Windows {
        private static Path create(Path parent) throws IOException {
            if (parent.toString().length() > 64) throw new IOException("Private Windows IPC Directory Path Is Too Long");
            for (int attempt = 0; attempt < 8; attempt++) {
                Path directory = parent.resolve("acp-" + UUID.randomUUID().toString().replace("-", "").substring(0, 20));
                if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) return exactDirectory(directory);
            }
            throw new IOException("Could Not Allocate A Private Windows IPC Directory");
        }

        private static Path exactDirectory(Path directory) throws IOException {
            Path parent = directory.getParent();
            if (!Files.getFileStore(parent).supportsFileAttributeView("acl")) throw new IOException("Private Windows Directory Requires A Filesystem With ACL Enforcement");
            String sid = currentSid();
            ancestors(parent, sid);
            if (Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
                int attributes = Kernel.INSTANCE.GetFileAttributesW(new WString(directory.toString()));
                if (attributes == -1 || (attributes & 0x400) != 0 || !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Private Windows Directory Cannot Use A Reparse Point");
                exact(directory, sid, true);
                return directory;
            }
            PointerByReference descriptor = new PointerByReference();
            if (!Security.INSTANCE.ConvertStringSecurityDescriptorToSecurityDescriptorW(new WString("O:" + sid + "D:P(A;OICI;FA;;;" + sid + ")"), 1, descriptor, null)) {
                throw new IOException("Could Not Prepare Private Windows Directory Security");
            }
            boolean created = false;
            try {
                WinBase.SECURITY_ATTRIBUTES attributes = new WinBase.SECURITY_ATTRIBUTES();
                attributes.lpSecurityDescriptor = descriptor.getValue();
                attributes.bInheritHandle = false;
                attributes.write();
                if (!Kernel.INSTANCE.CreateDirectoryW(new WString(directory.toString()), attributes)) {
                    throw new IOException("Could Not Atomically Create A Protected Private Windows Directory");
                }
                created = true;
                exact(directory, sid, true);
                return directory;
            } catch (Throwable failure) {
                if (created) Files.deleteIfExists(directory);
                throw failure;
            } finally { Kernel32.INSTANCE.LocalFree(descriptor.getValue()); }
        }

        private static void protect(Path directory, Path socket) throws IOException {
            String sid = currentSid();
            try (Descriptor security = read(directory)) {
                exact(security, sid, true);
                WinNT.HANDLE handle = open(socket, 0x000e0000);
                try {
                    int result = Advapi32.INSTANCE.SetSecurityInfo(handle, FILE_OBJECT, OWNER | DACL | PROTECTED_DACL,
                            security.owner, null, security.acl, null);
                    if (result != 0) throw new IOException("Could Not Protect The Private Windows IPC Socket");
                } finally { Kernel32.INSTANCE.CloseHandle(handle); }
            }
            verify(directory, socket);
        }

        private record SocketIdentity(long volume, String file, long created) { }

        private static SocketIdentity verify(Path directory, Path socket) throws IOException {
            String sid = currentSid();
            ancestors(directory.getParent(), sid);
            exact(directory, sid, true);
            exact(socket, sid, true);
            WinNT.HANDLE handle = open(socket, 0x00020080);
            try {
                WinBase.FILE_ID_INFO identity = new WinBase.FILE_ID_INFO();
                WinBase.FILE_BASIC_INFO basic = new WinBase.FILE_BASIC_INFO();
                if (!Kernel32.INSTANCE.GetFileInformationByHandleEx(handle, 18, identity.getPointer(), new DWORD(identity.size()))
                        || !Kernel32.INSTANCE.GetFileInformationByHandleEx(handle, 0, basic.getPointer(), new DWORD(basic.size()))) {
                    throw new IOException("Could Not Read The Private Windows Socket Identity");
                }
                identity.read();
                basic.read();
                String file = HexFormat.of().formatHex(identity.FileId.getPointer().getByteArray(0, 16));
                long created = basic.CreationTime.getValue();
                if (identity.VolumeSerialNumber == 0 || file.equals("00000000000000000000000000000000") || created <= 0) {
                    throw new IOException("Private Windows Socket Identity Is Unavailable");
                }
                return new SocketIdentity(identity.VolumeSerialNumber, file, created);
            } finally { Kernel32.INSTANCE.CloseHandle(handle); }
        }

        private static String currentSid() throws IOException {
            WinNT.HANDLEByReference token = new WinNT.HANDLEByReference();
            if (!Advapi32.INSTANCE.OpenProcessToken(Kernel32.INSTANCE.GetCurrentProcess(), WinNT.TOKEN_QUERY, token)) {
                throw new IOException("Could Not Identify The Windows IPC User");
            }
            try { return Advapi32Util.getTokenAccount(token.getValue()).sidString; }
            finally { Kernel32.INSTANCE.CloseHandle(token.getValue()); }
        }

        private static void ancestors(Path directory, String sid) throws IOException {
            for (Path current = directory; current != null; current = current.getParent()) {
                int attributes = Kernel.INSTANCE.GetFileAttributesW(new WString(current.toString()));
                if (attributes == -1 || (attributes & 0x400) != 0) throw new IOException("Private Windows IPC Cannot Use Reparse Directories");
                try (Descriptor security = read(current)) {
                    String owner = sid(security.owner);
                    if (!sid.equals(owner) && !PRIVILEGED.contains(owner)) throw new IOException("Private Windows IPC Parent Has An Untrusted Owner");
                    int count = count(security.acl);
                    int offset = 8;
                    for (int index = 0; index < count; index++) {
                        Pointer ace = security.acl.share(offset);
                        int size = ace.getShort(2) & 0xffff;
                        if (size < 12 || offset + size > (security.acl.getShort(2) & 0xffff)) throw new IOException("Windows IPC Parent ACL Is Invalid");
                        int type = ace.getByte(0) & 0xff;
                        int flags = ace.getByte(1) & 0xff;
                        if (type != 0 && type != 1) throw new IOException("Windows IPC Parent ACL Uses Unsupported Entries");
                        if (type == 0 && (flags & 8) == 0 && (ace.getInt(4) & (PARENT_MUTATION | GENERIC_ALL | 0x40000000)) != 0) {
                            String principal = sid(ace.share(8));
                            if (!sid.equals(principal) && !PRIVILEGED.contains(principal)) throw new IOException("Other Users Can Replace The Windows IPC Parent");
                        }
                        offset += size;
                    }
                }
            }
        }

        private static void exact(Path path, String sid, boolean protectedAcl) throws IOException {
            try (Descriptor security = read(path)) { exact(security, sid, protectedAcl); }
        }

        private static void exact(Descriptor security, String sid, boolean protectedAcl) throws IOException {
            if (!sid.equals(sid(security.owner)) || count(security.acl) != 1) throw new IOException("Windows IPC Must Be Owned By The Current User Only");
            ShortByReference control = new ShortByReference();
            if (!Security.INSTANCE.GetSecurityDescriptorControl(security.memory, control, new IntByReference())
                    || protectedAcl && (control.getValue() & 0x1000) == 0) throw new IOException("Windows IPC ACL Inheritance Is Not Protected");
            Pointer ace = security.acl.share(8);
            int size = ace.getShort(2) & 0xffff;
            if (size < 12 || 8 + size > (security.acl.getShort(2) & 0xffff) || ace.getByte(0) != 0 || (ace.getByte(1) & 8) != 0
                    || !sid.equals(sid(ace.share(8))) || (ace.getInt(4) & FILE_ALL_ACCESS) != FILE_ALL_ACCESS) {
                throw new IOException("Windows IPC ACL Does Not Grant Exclusive Current User Access");
            }
        }

        private static int count(Pointer acl) throws IOException {
            if (acl == null || (acl.getShort(2) & 0xffff) < 8) throw new IOException("Windows IPC Requires A Nonempty DACL");
            int count = acl.getShort(4) & 0xffff;
            if (count < 1 || count > 1024) throw new IOException("Windows IPC ACL Exceeds Its Bounds");
            return count;
        }

        private static String sid(Pointer sid) throws IOException {
            if (sid == null) throw new IOException("Windows IPC Security Has No Owner");
            return Advapi32Util.convertSidToStringSid(new WinNT.PSID(sid));
        }

        private static Descriptor read(Path path) throws IOException {
            PointerByReference owner = new PointerByReference();
            PointerByReference acl = new PointerByReference();
            PointerByReference memory = new PointerByReference();
            WinNT.HANDLE handle = open(path, 0x00020000);
            try {
                int result = Advapi32.INSTANCE.GetSecurityInfo(handle, FILE_OBJECT, OWNER | DACL, owner, null, acl, null, memory);
                if (result != 0 || memory.getValue() == null) throw new IOException("Could Not Verify Windows IPC Security");
                return new Descriptor(memory.getValue(), owner.getValue(), acl.getValue());
            } finally { Kernel32.INSTANCE.CloseHandle(handle); }
        }

        private static WinNT.HANDLE open(Path path, int access) throws IOException {
            WinNT.HANDLE handle = Kernel32.INSTANCE.CreateFile(path.toString(), access, 7, null, 3, 0x02200000, null);
            if (handle == null || WinBase.INVALID_HANDLE_VALUE.equals(handle)) throw new IOException("Could Not Open Private Windows IPC Security Without Following Reparse Points");
            return handle;
        }

        private record Descriptor(Pointer memory, Pointer owner, Pointer acl) implements AutoCloseable {
            @Override public void close() { Kernel32.INSTANCE.LocalFree(memory); }
        }
    }

    private interface Posix extends Library {
        Posix INSTANCE = Native.load(Platform.C_LIBRARY_NAME, Posix.class);
        int geteuid();
    }

    private interface Security extends StdCallLibrary {
        Security INSTANCE = Native.load("Advapi32", Security.class);
        boolean ConvertStringSecurityDescriptorToSecurityDescriptorW(WString text, int revision, PointerByReference descriptor, IntByReference size);
        boolean GetSecurityDescriptorControl(Pointer descriptor, ShortByReference control, IntByReference revision);
    }

    private interface Kernel extends StdCallLibrary {
        Kernel INSTANCE = Native.load("Kernel32", Kernel.class);
        boolean CreateDirectoryW(WString path, WinBase.SECURITY_ATTRIBUTES attributes);
        int GetFileAttributesW(WString path);
    }
}
