package redxax.oxy.remotely.collaboration;

import restudio.rebase.collaboration.CapabilityCollaborationExecution;
import restudio.rebase.collaboration.ServerCollaborationHost;
import restudio.rebase.collaboration.CollaborationWire;
import restudio.rebase.collaboration.jvm.CollaborationNativeFiles;

import com.google.gson.JsonObject;
import redxax.oxy.remotely.ui.server.DesktopServerUiCapabilities;
import redxax.oxy.remotely.ui.server.ServerIconProvider;
import restudio.rebase.backend.ServerExecutionRequests.Appearance;
import restudio.rebase.backend.CapabilityDescriptor;
import restudio.rebase.backend.ExecutionProvider;
import restudio.rebase.backend.ExecutionAdmission;
import restudio.rebase.backend.FileSystemProvider;
import restudio.rebase.backend.RemoteFileSystemProvider;
import restudio.rebase.backend.ServerBackend;
import restudio.rebase.backend.RootedFileSystem;
import restudio.rebase.backend.impl.LocalBackend;
import restudio.rebase.instance.Instance;
import restudio.rebase.instance.InstanceState;
import restudio.rebase.localcontrol.LocalServerControllerClient;
import restudio.rebase.platform.jvm.JvmAsyncBridge;
import restudio.rebase.platform.jvm.JvmRemoteFileSystemProvider;
import restudio.rebase.restudio.ReStudio;
import restudio.rebase.ui.widgets.TerminalWidget;
import restudio.rebase.util.Executors;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.Clock;
import restudio.rescreen.platform.TaskScheduler;
import restudio.rescreen.util.JsonTreeParser;
import restudio.resync.contract.canonical.CanonicalDigests;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Files;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

public final class DesktopCollaborationExecution extends CapabilityCollaborationExecution {
    @Override protected boolean diagnosticsEnabled() { return ReStudio.getInstance().isUseStagingApi(); }

    private final ServerBackend backend;
    private final Instance target;
    private final boolean hostedControls;
    private ServerIconProvider icons = ServerIconProvider.logical();
    private IconStamp appearanceStamp;
    private Appearance appearance;
    private long iconRetryAt;
    private record IconStamp(String software, String loader, String version, Path path, Object key, long size, FileTime modified) { }

    public DesktopCollaborationExecution(DesktopServerUiCapabilities capabilities, Instance target, ServerBackend backend,
                                         Console console, Guard guard, Clock clock, TaskScheduler scheduler) {
        this(capabilities, target, backend, provider(backend), nativeFiles(backend, target.getPath()), console, guard, clock, scheduler);
    }

    public DesktopCollaborationExecution(DesktopServerUiCapabilities capabilities, Instance target, ServerBackend backend,
                                         RemoteFileSystemProvider files, FileAccess access, Console console,
                                         Guard guard, Clock clock, TaskScheduler scheduler) {
        super(CollaborationServerSources.from(capabilities, target), files, access, console, guard, clock, scheduler);
        this.backend = Objects.requireNonNull(backend);
        this.target = Objects.requireNonNull(target);
        hostedControls = false;
    }

    public DesktopCollaborationExecution(DesktopServerUiCapabilities capabilities, Instance target, ServerBackend backend,
                                         RemoteFileSystemProvider files, FileAccess access, ControlAccess controls, Console console,
                                         Guard guard, Clock clock, TaskScheduler scheduler) {
        super(CollaborationServerSources.from(capabilities, target), files, access, controls, console, guard, clock, scheduler);
        this.backend = Objects.requireNonNull(backend);
        this.target = Objects.requireNonNull(target);
        hostedControls = true;
    }

    public void icons(ServerIconProvider icons) { this.icons = Objects.requireNonNull(icons); }

    @Override public Async<Appearance> appearance() {
        return background(() -> {
            String software = Objects.requireNonNullElse(target.getServerSoftwareType(), "");
            String loader = target.getModLoader() == null ? "" : target.getModLoader().name();
            String version = Objects.requireNonNullElse(target.getMinecraftVersion(), "");
            long now = System.currentTimeMillis();
            boolean loadRemote = now >= iconRetryAt;
            if (loadRemote) iconRetryAt = now + 30000;
            Object resolved = icons.resolveIconPath(target, loadRemote, null).orElse(null);
            Path path = resolved instanceof Path value && Files.isRegularFile(value) ? value : null;
            BasicFileAttributes attributes = path == null ? null : Files.readAttributes(path, BasicFileAttributes.class);
            IconStamp stamp = new IconStamp(software, loader, version, path, attributes == null ? null : attributes.fileKey(),
                    attributes == null ? 0 : attributes.size(), attributes == null ? null : attributes.lastModifiedTime());
            if (stamp.equals(appearanceStamp)) return appearance;
            String icon = "";
            if (attributes != null && attributes.size() <= 262144) {
                byte[] bytes;
                try (var input = Files.newInputStream(path)) { bytes = input.readNBytes(262145); }
                BasicFileAttributes after = Files.readAttributes(path, BasicFileAttributes.class);
                if (bytes.length > 262144 || attributes.size() != after.size() || !attributes.lastModifiedTime().equals(after.lastModifiedTime())
                        || !Objects.equals(attributes.fileKey(), after.fileKey())) throw new IOException("Server Icon Changed While Reading");
                if (bytes.length >= 24 && ByteBuffer.wrap(bytes, 0, 8).getLong() == 0x89504e470d0a1a0aL
                        && ByteBuffer.wrap(bytes, 12, 4).getInt() == 0x49484452) {
                    int width = ByteBuffer.wrap(bytes, 16, 4).getInt();
                    int height = ByteBuffer.wrap(bytes, 20, 4).getInt();
                    if (width > 0 && width <= 512 && height > 0 && height <= 512) icon = "data:image/png;base64," + Base64.getEncoder().encodeToString(bytes);
                }
            }
            String revision = CanonicalDigests.hex(CanonicalDigests.sha256((software + '\u0000' + loader + '\u0000' + version + '\u0000' + icon).getBytes(StandardCharsets.UTF_8)));
            appearance = new Appearance(revision, software, loader, icon, version);
            appearanceStamp = stamp;
            return appearance;
        });
    }

    private static RemoteFileSystemProvider provider(ServerBackend backend) {
        FileSystemProvider files = Objects.requireNonNull(backend.getFileSystem(), "Server Files Are Unavailable");
        RemoteFileSystemProvider logical = files.logical();
        return logical == null ? JvmRemoteFileSystemProvider.from(files) : logical;
    }

    public static FileAccess nativeFiles(ServerBackend backend, String root) {
        FileSystemProvider files = Objects.requireNonNull(backend.getFileSystem(), "Server Files Are Unavailable");
        String type = files.getMetadata("type");
        if ("LOCAL".equalsIgnoreCase(type)) {
            RootedFileSystem rooted = files.rooted();
            return rooted == null ? FileAccess.unavailable("Guarded Local File Access Is Unavailable") : localFiles(rooted, Path.of(root));
        }
        if ("SSH".equalsIgnoreCase(type)) {
            return FileAccess.unavailable("Shared SSH Files Require The Server Controller");
        }
        return FileAccess.unavailable("Canonical File Access Is Unavailable For This Backend");
    }

    public static FileAccess localFiles(RootedFileSystem files, Path root) {
        return CollaborationNativeFiles.local(files, root);
    }

    @Override
    public Async<Void> prepare() {
        ExecutionProvider execution = backend.getExecution();
        if (execution == null) return Async.failed(new UnsupportedOperationException("Server Execution Is Unavailable"));
        return execution.prepare();
    }

    public static Console console(TerminalWidget terminal, TaskScheduler ui) {
        if (terminal == null) return Console.unavailable();
        Objects.requireNonNull(ui);
        return (output, failure) -> {
            boolean[] closed = {false};
            TerminalWidget.OutputListener[] reference = new TerminalWidget.OutputListener[1];
            TerminalWidget.OutputListener listener = line -> {
                synchronized (closed) {
                    if (closed[0]) return;
                }
                try {
                    output.accept(line + "\r\n");
                } catch (Throwable error) {
                    synchronized (closed) { closed[0] = true; }
                    ui.execute(() -> terminal.removeOutputListener(reference[0]));
                    failure.accept(error);
                }
            };
            reference[0] = listener;
            ui.execute(() -> {
                synchronized (closed) {
                    if (!closed[0]) terminal.addOutputListener(listener);
                }
            });
            return () -> {
                synchronized (closed) { closed[0] = true; }
                ui.execute(() -> terminal.removeOutputListener(listener));
            };
        };
    }

    public static Console console(Instance instance) {
        Objects.requireNonNull(instance);
        if (instance.currentBackend() instanceof LocalBackend) return managedConsole(instance);
        return (output, failure) -> {
            boolean[] closed = {false};
            List<BiConsumer<Integer, String>> reference = new ArrayList<>(1);
            BiConsumer<Integer, String> listener = (number, line) -> {
                synchronized (closed) {
                    if (closed[0]) return;
                }
                try {
                    output.accept(line + "\r\n");
                } catch (Throwable error) {
                    synchronized (closed) { closed[0] = true; }
                    instance.removeLogListener(reference.getFirst());
                    try {
                        failure.accept(error);
                    } catch (RuntimeException ignored) {
                    }
                }
            };
            reference.add(listener);
            instance.addLogListener(listener);
            return () -> {
                synchronized (closed) { closed[0] = true; }
                instance.removeLogListener(listener);
            };
        };
    }

    private static Console managedConsole(Instance instance) {
        return (output, failure) -> {
            AtomicBoolean closed = new AtomicBoolean();
            Future<?> reader = Executors.STREAMS.submit(() -> {
                long sequence = 0;
                String epoch = null;
                long generation = 0;
                long replayEnd = -1;
                StringBuilder history = new StringBuilder();
                try {
                    while (!closed.get() && !Thread.currentThread().isInterrupted()) {
                        var batch = LocalServerControllerClient.output(instance, sequence, 1000);
                        if (closed.get()) return;
                        if (!batch.status().controllerAvailable()) throw new IOException("Host Process Controller Is Unavailable");
                        if (epoch != null && (!epoch.equals(batch.status().epoch()) || history != null && generation != batch.status().generation())) {
                            sequence = 0;
                            epoch = batch.status().epoch();
                            generation = batch.status().generation();
                            replayEnd = -1;
                            history = new StringBuilder();
                            continue;
                        }
                        epoch = batch.status().epoch();
                        generation = batch.status().generation();
                        if (history != null && replayEnd < 0) replayEnd = batch.status().nextOutputSequence() - 1;
                        for (var event : batch.events()) {
                            if (closed.get()) return;
                            if (event.sequence() <= sequence) continue;
                            if (history != null && event.sequence() > replayEnd) {
                                if (!history.isEmpty()) emit(output, history.toString(), closed);
                                history = null;
                            }
                            if (event.generation() == batch.status().generation()) {
                                if (history == null) emit(output, event.text(), closed);
                                else {
                                    history.append(event.text());
                                    if (history.length() > 8192) history.delete(0, history.length() - 8192);
                                    if (!history.isEmpty() && Character.isLowSurrogate(history.charAt(0))) history.deleteCharAt(0);
                                }
                            }
                            sequence = event.sequence();
                        }
                        if (history != null && (!batch.hasMore() || sequence >= replayEnd)) {
                            if (!history.isEmpty()) emit(output, history.toString(), closed);
                            history = null;
                        }
                        if (batch.events().isEmpty() && !batch.status().state().isAlive()) Thread.sleep(1000);
                    }
                } catch (Throwable problem) {
                    if (!closed.get()) failure.accept(new UnsupportedOperationException("Host Console Connection Failed", problem));
                }
            });
            return () -> {
                closed.set(true);
                reader.cancel(true);
            };
        };
    }

    private static void emit(Consumer<String> output, String text, AtomicBoolean closed) {
        for (int offset = 0; offset < text.length() && !closed.get();) {
            int end = Math.min(text.length(), offset + 8192);
            if (end < text.length() && Character.isHighSurrogate(text.charAt(end - 1))) end--;
            output.accept(text.substring(offset, end));
            offset = end;
        }
    }

    @Override
    protected CapabilityDescriptor availability(String action) {
        if (hostedControls) return super.availability(action);
        if (!action.startsWith("server.") && !"terminal.sendCommand".equals(action)) return super.availability(action);
        ExecutionProvider execution = backend == null ? null : backend.getExecution();
        if (execution == null) return CapabilityDescriptor.unavailable(action, "Server Execution Is Unavailable");
        if (!"server.state".equals(action) && !execution.supportsExecutionFence()) {
            return CapabilityDescriptor.unavailable(action, "Guarded Server Execution Is Unavailable");
        }
        CapabilityDescriptor available = execution.capability("execution");
        if (available != null && !available.available()) return new CapabilityDescriptor(action, false, available.detail());
        return CapabilityDescriptor.supported(action);
    }

    @Override
    protected Async<Void> revokeControls(ExecutionAdmission.Stamp stamp) {
        if (hostedControls) return super.revokeControls(stamp);
        ExecutionProvider execution = backend.getExecution();
        if (execution == null) return Async.failed(new UnsupportedOperationException("Server Execution Is Unavailable"));
        return execution.revoke(stamp);
    }

    @Override
    protected Async<Void> command(String command, Runnable fence) {
        if (hostedControls) return super.command(command, fence);
        return background(() -> {
            fence.run();
            return backend.getExecution().sendCommand(command, fence);
        }).thenCompose(JvmAsyncBridge::fromFuture);
    }

    @Override
    protected Async<JsonObject> state(Runnable fence) {
        return background(() -> {
            fence.run();
            return backend.getExecution().getStatus();
        }).thenCompose(JvmAsyncBridge::fromFuture).thenApply(status -> {
            JsonObject result = new JsonObject();
            result.addProperty("state", status.state().name().toLowerCase(Locale.ROOT));
            result.addProperty("installing", status.state() == InstanceState.INSTALLING);
            return result;
        });
    }

    @Override
    protected Async<Void> power(String signal, Runnable fence) {
        if (hostedControls) return super.power(signal, fence);
        if ("restart".equals(signal)) {
            return background(() -> {
                fence.run();
                return backend.getExecution().stopServer(fence);
            }).thenCompose(JvmAsyncBridge::fromFuture).thenCompose(ignored -> background(() -> {
                fence.run();
                return backend.getExecution().startServer(fence);
            }).thenCompose(JvmAsyncBridge::fromFuture)).thenApply(ignored -> null);
        }
        return background(() -> {
            fence.run();
            return switch (signal) {
                case "start" -> backend.getExecution().startServer(fence).thenApply(ignored -> (Void) null);
                case "stop" -> backend.getExecution().stopServer(fence);
                case "kill" -> backend.getExecution().killServer(fence);
                default -> throw new UnsupportedOperationException("Server Lifecycle Action Is Unavailable");
            };
        }).thenCompose(JvmAsyncBridge::fromFuture);
    }

    private static <T> Async<T> background(Callable<T> operation) {
        Async<T> result = Async.pending();
        try {
            Future<?> task = Executors.get().submit(() -> {
                if (result.isDone()) return;
                try {
                    result.complete(operation.call());
                } catch (Throwable failure) {
                    result.fail(failure);
                }
            });
            result.onCancel(() -> task.cancel(true));
        } catch (Throwable failure) {
            result.fail(failure);
        }
        return result;
    }

}
