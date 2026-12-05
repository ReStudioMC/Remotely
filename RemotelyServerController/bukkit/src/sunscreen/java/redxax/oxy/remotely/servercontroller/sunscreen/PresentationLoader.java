package redxax.oxy.remotely.servercontroller.sunscreen;

import redxax.oxy.remotely.sunscreen.api.PlayerBridge;
import redxax.oxy.remotely.sunscreen.api.Presentation;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

public final class PresentationLoader implements AutoCloseable {
    private static final String APPLICATION = "redxax.oxy.remotely.sunscreen.SunscreenApplication";
    private static final String SHARED = "redxax.oxy.remotely.sunscreen.api.";
    private static final ClassLoader API = new ClassLoader(ClassLoader.getPlatformClassLoader()) {
        @Override
        protected Class<?> findClass(String name) throws ClassNotFoundException {
            if (name.startsWith(SHARED)) return Presentation.class.getClassLoader().loadClass(name);
            throw new ClassNotFoundException(name);
        }
    };
    private final Path payload;
    private final URL location;
    private final Set<Session> sessions = ConcurrentHashMap.newKeySet();
    private boolean closed;

    public PresentationLoader(Path cacheDirectory) throws IOException {
        Files.createDirectories(cacheDirectory);
        try (InputStream source = PresentationLoader.class.getResourceAsStream("/remotely/sunscreen-app.zip")) {
            if (source == null) throw new IOException("Missing embedded Remotely presentation");
            payload = Files.createTempFile(cacheDirectory, "presentation-", ".jar");
            try {
                Files.copy(source, payload, StandardCopyOption.REPLACE_EXISTING);
                location = payload.toUri().toURL();
            } catch (IOException failure) {
                Files.deleteIfExists(payload);
                throw failure;
            }
        }
    }

    public Presentation open(PlayerBridge target, int width, int height) {
        Session session = new Session();
        synchronized (session) {
            synchronized (this) {
                if (closed) throw new IllegalStateException("Remotely presentation loader closed");
                session.loader = new URLClassLoader("Remotely Player", new URL[] {location}, API);
                sessions.add(session);
            }
            return session.open(target, width, height);
        }
    }

    @Override
    public void close() {
        List<Session> remaining;
        synchronized (this) {
            if (closed) return;
            closed = true;
            remaining = List.copyOf(sessions);
        }
        Throwable failure = null;
        for (Session session : remaining) {
            try {
                session.close();
            } catch (RuntimeException | Error cause) {
                if (failure == null) failure = cause;
                else failure.addSuppressed(cause);
            }
        }
        try {
            Files.deleteIfExists(payload);
        } catch (IOException cause) {
            if (failure == null) failure = new UncheckedIOException(cause);
            else failure.addSuppressed(cause);
        }
        if (failure instanceof RuntimeException exception) throw exception;
        if (failure instanceof Error error) throw error;
    }

    private final class Session implements InvocationHandler {
        private URLClassLoader loader;
        private Presentation app;

        private Presentation open(PlayerBridge target, int width, int height) {
            Thread thread = Thread.currentThread();
            ClassLoader previous = thread.getContextClassLoader();
            try {
                thread.setContextClassLoader(loader);
                Class<? extends Presentation> type = loader.loadClass(APPLICATION).asSubclass(Presentation.class);
                app = type.getConstructor(PlayerBridge.class, int.class, int.class).newInstance(target, width, height);
                return (Presentation) Proxy.newProxyInstance(Presentation.class.getClassLoader(), new Class<?>[] {Presentation.class}, this);
            } catch (ReflectiveOperationException | RuntimeException | Error failure) {
                try {
                    close();
                } catch (RuntimeException | Error suppressed) {
                    failure.addSuppressed(suppressed);
                }
                if (failure instanceof InvocationTargetException invocation) throw new IllegalStateException("Remotely presentation failed to open", invocation.getCause());
                if (failure instanceof ReflectiveOperationException) throw new IllegalStateException("Invalid Remotely presentation", failure);
                if (failure instanceof Error error) throw error;
                throw (RuntimeException) failure;
            } finally {
                thread.setContextClassLoader(previous);
            }
        }

        @Override
        public synchronized Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            if (method.getDeclaringClass() == Object.class) {
                return switch (method.getName()) {
                    case "equals" -> proxy == args[0];
                    case "hashCode" -> System.identityHashCode(proxy);
                    default -> "Remotely Player Presentation";
                };
            }
            if (method.getName().equals("close")) {
                close();
                return null;
            }
            if (app == null) {
                if (method.getName().equals("active")) return false;
                throw new IllegalStateException("Remotely player presentation closed");
            }
            Thread thread = Thread.currentThread();
            ClassLoader previous = thread.getContextClassLoader();
            try {
                thread.setContextClassLoader(loader);
                return method.invoke(app, args);
            } catch (InvocationTargetException failure) {
                throw failure.getCause();
            } finally {
                thread.setContextClassLoader(previous);
            }
        }

        private synchronized void close() {
            if (loader == null) return;
            URLClassLoader current = loader;
            Presentation instance = app;
            loader = null;
            app = null;
            Thread thread = Thread.currentThread();
            ClassLoader previous = thread.getContextClassLoader();
            try (current) {
                thread.setContextClassLoader(current);
                if (instance != null) instance.close();
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            } finally {
                thread.setContextClassLoader(previous);
                sessions.remove(this);
            }
        }
    }
}
