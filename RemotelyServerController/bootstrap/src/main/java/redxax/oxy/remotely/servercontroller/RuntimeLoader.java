package redxax.oxy.remotely.servercontroller;

import java.io.IOException;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.function.Consumer;

final class RuntimeLoader extends URLClassLoader {
    private LinkService service;

    RuntimeLoader(Path jar) throws IOException {
        super("RemotelyLink Runtime", new URL[]{jar.toUri().toURL()}, ClassLoader.getPlatformClassLoader());
    }

    LinkService create(MinecraftHost host, URI origin, Consumer<String> diagnostics) throws ReflectiveOperationException {
        service = loadClass(LinkService.class.getPackageName() + ".LinkRuntime").asSubclass(LinkService.class)
                .getConstructor(MinecraftHost.class, URI.class, Consumer.class).newInstance(host, origin, diagnostics);
        return service;
    }

    @Override public void close() throws IOException {
        try {
            if (service != null) service.shutdown().join();
        } finally {
            super.close();
        }
    }

    @Override protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
        if (shared(name, LinkService.class) || shared(name, MinecraftHost.class) || shared(name, PlayerControllerSession.class)
                || name.startsWith("com.google.gson.") || name.startsWith("com.sun.jna.")
                || name.startsWith("org.slf4j.") || name.startsWith("org.apache.logging.log4j.")) {
            return LinkService.class.getClassLoader().loadClass(name);
        }
        return super.loadClass(name, resolve);
    }

    private static boolean shared(String name, Class<?> type) {
        String owner = type.getName();
        return name.startsWith(owner) && (name.length() == owner.length() || name.charAt(owner.length()) == '$');
    }
}
