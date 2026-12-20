import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.Handle;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

class VariantCheck {
    private static final String UNIVERSAL = "redxax/oxy/remotely/universal/";
    private static final String CALLBACK = "observeStartup(Ljava/lang/Runnable;Ljava/lang/Runnable;)V";
    private final Map<String, Api> types = new HashMap<>();

    private static final class Api extends ClassVisitor {
        private final Map<String, Integer> members = new HashMap<>();
        private final List<String> parents = new ArrayList<>();

        Api(ClassReader reader) {
            super(Opcodes.ASM9);
            if (reader.getSuperName() != null) parents.add(reader.getSuperName());
            parents.addAll(List.of(reader.getInterfaces()));
            reader.accept(this, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        }

        @Override public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
            members.put(name + descriptor, access);
            return null;
        }

        @Override public FieldVisitor visitField(int access, String name, String descriptor, String signature, Object value) {
            members.put(name + descriptor, access);
            return null;
        }
    }

    private static ClassReader read(ZipFile jar, ZipEntry entry) throws IOException {
        try (InputStream input = jar.getInputStream(entry)) {
            return new ClassReader(input);
        }
    }

    private void index(ZipFile jar) throws IOException {
        for (ZipEntry entry : jar.stream().filter(e -> e.getName().endsWith(".class")).toList()) {
            ClassReader reader = read(jar, entry);
            if (reader.readUnsignedShort(6) > Opcodes.V21) throw new IllegalStateException("Requires newer Java at " + entry.getName());
            if (types.putIfAbsent(reader.getClassName(), new Api(reader)) != null) throw new IllegalStateException("Duplicate " + entry.getName());
        }
    }

    private Integer resolve(String owner, String member) throws IOException {
        Api api = types.get(owner);
        if (api == null && owner.startsWith("java/")) {
            try (InputStream input = ClassLoader.getPlatformClassLoader().getResourceAsStream(owner + ".class")) {
                if (input != null) {
                    api = new Api(new ClassReader(input));
                    types.put(owner, api);
                }
            }
        }
        if (api == null) return null;
        Integer access = api.members.get(member);
        if (access != null || member.startsWith("<init>")) return access;
        for (String parent : api.parents) {
            Integer inherited = resolve(parent, member);
            if (inherited != null) return inherited;
        }
        return null;
    }

    private static boolean shared(String name) {
        return !name.startsWith(UNIVERSAL) && (name.startsWith("redxax/") || name.startsWith("restudio/"));
    }

    private void check(ClassReader reader, boolean application) {
        String caller = reader.getClassName();
        boolean inspectCalls = !application;
        char[] chars = new char[reader.getMaxStringLength()];
        for (int index = 1; index < reader.getItemCount(); index++) {
            int offset = reader.getItem(index);
            if (offset > 0 && reader.readByte(offset - 1) == 7) {
                String type = reader.readUTF8(offset, chars);
                if (application) {
                    if (type.startsWith(UNIVERSAL) || type.startsWith("redxax/oxy/remotely/shell/") || type.startsWith("net/minecraft/")
                            || type.startsWith("net/fabricmc/") || type.startsWith("net/neoforged/")) {
                        throw new IllegalStateException(caller + " imports an undeclared Minecraft type " + type);
                    }
                    if (!type.startsWith("restudio/distribution/")) continue;
                    inspectCalls = true;
                }
                if (shared(type) && !types.containsKey(type)) throw new IllegalStateException(caller + " needs " + type);
            }
        }
        if (!inspectCalls) return;
        MethodVisitor calls = new MethodVisitor(Opcodes.ASM9) {
            private void require(String owner, String name, String descriptor, boolean isStatic) {
                if (application ? !owner.startsWith("restudio/distribution/") : !shared(owner)) return;
                String member = name + descriptor;
                try {
                    Integer access = resolve(owner, member);
                    if (access == null || (access & (Opcodes.ACC_PUBLIC | Opcodes.ACC_PROTECTED)) == 0
                            || ((access & Opcodes.ACC_STATIC) != 0) != isStatic) {
                        throw new IllegalStateException(caller + " needs " + (isStatic ? "static " : "instance ") + owner + "." + member);
                    }
                } catch (IOException error) {
                    throw new UncheckedIOException(error);
                }
            }

            @Override public void visitMethodInsn(int opcode, String owner, String name, String descriptor, boolean isInterface) {
                require(owner, name, descriptor, opcode == Opcodes.INVOKESTATIC);
            }

            @Override public void visitFieldInsn(int opcode, String owner, String name, String descriptor) {
                require(owner, name, descriptor, opcode == Opcodes.GETSTATIC || opcode == Opcodes.PUTSTATIC);
            }

            @Override public void visitLdcInsn(Object value) {
                if (value instanceof Handle handle) {
                    int tag = handle.getTag();
                    require(handle.getOwner(), handle.getName(), handle.getDesc(),
                            tag == Opcodes.H_INVOKESTATIC || tag == Opcodes.H_GETSTATIC || tag == Opcodes.H_PUTSTATIC);
                }
            }

            @Override public void visitInvokeDynamicInsn(String name, String descriptor, Handle bootstrap, Object... arguments) {
                visitLdcInsn(bootstrap);
                for (Object argument : arguments) visitLdcInsn(argument);
            }
        };
        reader.accept(new ClassVisitor(Opcodes.ASM9) {
            @Override public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                return calls;
            }
        }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
    }

    public static void main(String[] args) throws IOException {
        VariantCheck checker = new VariantCheck();
        try (ZipFile adapter = new ZipFile(args[0]); ZipFile runtime = new ZipFile(args[1]); ZipFile bootstrap = new ZipFile(args[2])) {
            checker.index(runtime);
            checker.index(bootstrap);
            for (ZipEntry entry : runtime.stream().filter(e -> e.getName().endsWith(".class")).toList()) {
                checker.check(read(runtime, entry), true);
            }
            Properties targets = new Properties();
            try (InputStream input = adapter.getInputStream(adapter.getEntry("remotely-variants.properties"))) {
                targets.load(input);
            }
            int count = 0;
            for (String target : targets.stringPropertyNames()) {
                if (!target.startsWith("fabric.") && !target.startsWith("neoforge.")) continue;
                String prefix = UNIVERSAL + "variant/" + targets.getProperty(target) + "/";
                ZipEntry manager = adapter.getEntry(prefix + "util/InitializationManager.class");
                if (manager == null || adapter.getEntry(prefix + "Entrypoint.class") == null ||
                        (new Api(read(adapter, manager)).members.getOrDefault(CALLBACK, 0) & (Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC)) != (Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC)) {
                    throw new IllegalStateException("Missing startup contract for " + target);
                }
                count++;
            }
            if (count == 0) throw new IllegalStateException("Missing Minecraft targets");
            for (ZipEntry entry : adapter.stream().filter(e -> e.getName().startsWith(UNIVERSAL) && e.getName().endsWith(".class")).toList()) checker.check(read(adapter, entry), false);
            System.out.println("Checked runtime linkage for " + count + " Minecraft targets");
        }
    }
}
