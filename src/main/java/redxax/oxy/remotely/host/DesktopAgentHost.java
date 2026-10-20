package redxax.oxy.remotely.host;

import redxax.oxy.remotely.agent.transport.AgentMcpEndpoint;
import redxax.oxy.remotely.agent.transport.AgentTransport;
import restudio.rebase.process.ContainedProcess;
import restudio.rescreen.platform.Async;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

public final class DesktopAgentHost implements AgentTransport.Host {
    public record Command(List<String> argv, Path directory, Map<String, String> environment) {
        public Command {
            argv = List.copyOf(argv);
            environment = Map.copyOf(environment);
            Objects.requireNonNull(directory, "directory");
            if (environment.size() > 64 || environment.entrySet().stream().anyMatch(entry -> entry.getKey().isBlank()
                    || entry.getKey().length() > 256 || entry.getKey().indexOf('=') >= 0 || entry.getKey().indexOf('\0') >= 0
                    || entry.getValue().length() > 8192 || entry.getValue().indexOf('\0') >= 0)) {
                throw new IllegalArgumentException("Agent Environment Exceeds Its Limits");
            }
            if (argv.isEmpty() || argv.size() > 64 || argv.stream().anyMatch(value -> value == null || value.indexOf('\0') >= 0 || value.length() > 8192)) {
                throw new IllegalArgumentException("Agent Command Is Invalid");
            }
            Path executable = Path.of(argv.getFirst());
            if (!executable.isAbsolute() || !Files.isRegularFile(executable) || !Files.isExecutable(executable)) {
                throw new IllegalArgumentException("Select An Absolute ACP Executable Path");
            }
            if (!directory.isAbsolute() || !Files.isDirectory(directory)) throw new IllegalArgumentException("Select An Agent Working Directory");
        }
    }

    private final Command command;
    private final Path relayDirectory;
    private final Path javaExecutable;
    private final String relayClasspath;
    private final AtomicInteger opening = new AtomicInteger();

    public DesktopAgentHost(Command command, Path relayDirectory, Path javaExecutable, String relayClasspath) {
        if (!ContainedProcess.support().available()) throw new IllegalStateException(ContainedProcess.support().detail());
        this.command = Objects.requireNonNull(command, "command");
        this.relayDirectory = Objects.requireNonNull(relayDirectory, "relayDirectory");
        this.javaExecutable = Objects.requireNonNull(javaExecutable, "javaExecutable");
        Objects.requireNonNull(relayClasspath, "relayClasspath");
        List<String> entries = new ArrayList<>();
        if (!relayClasspath.isBlank()) {
            for (String entry : relayClasspath.split(File.pathSeparator, -1)) entries.add(Path.of(entry.isEmpty() ? "." : entry).toAbsolutePath().normalize().toString());
        }
        this.relayClasspath = String.join(File.pathSeparator, entries);
    }

    @Override
    public boolean terminalAuthentication() { return ContainedProcess.support().available(); }

    @Override
    public Async<AgentTransport.Login> login(AgentTransport.TerminalAuth method, BooleanSupplier current) {
        return Async.failed(new IllegalStateException("Captured Agent Login Admission Is Required"));
    }

    @Override
    public Async<AgentTransport.Login> login(AgentTransport.TerminalAuth method, AgentTransport.Admission admission) {
        if (admission == null || !admission.current()) return Async.failed(new AgentTransport.Stale());
        Async<AgentTransport.Login> result = Async.pending();
        AtomicBoolean cancelled = new AtomicBoolean();
        result.onCancel(() -> cancelled.set(true));
        AgentTransport.Admission start = new AgentTransport.Admission(admission.authority(),
                () -> !cancelled.get() && admission.identity().getAsBoolean());
        try {
            Thread.startVirtualThread(() -> {
                DesktopAgentLogin login = null;
                try {
                    if (!start.current()) throw new AgentTransport.Stale();
                    List<String> argv = new ArrayList<>(command.argv());
                    argv.addAll(method.arguments());
                    Map<String, String> environment = new LinkedHashMap<>(command.environment());
                    environment.putAll(method.environment());
                    Command invocation = new Command(argv, command.directory(), environment);
                    login = new DesktopAgentLogin(invocation, start);
                    if (!start.current()) {
                        login.close();
                        result.fail(new AgentTransport.Stale());
                    } else if (!result.complete(login)) login.close();
                } catch (Throwable failure) {
                    if (login != null) login.close();
                    result.fail(failure instanceof AgentTransport.Stale ? failure
                            : new IllegalStateException("Could Not Open The Contained Agent Login Terminal"));
                }
            });
        } catch (Throwable failure) { result.fail(new IllegalStateException("Could Not Schedule The Agent Login Terminal")); }
        return result;
    }

    @Override
    public Async<AgentTransport.Duplex> open() {
        return Async.failed(new IllegalStateException("Captured Agent Start Admission Is Required"));
    }

    @Override
    public Async<AgentTransport.Duplex> open(AgentTransport.Admission admission) {
        if (admission == null || !admission.current()) return Async.failed(new AgentTransport.Stale());
        Async<AgentTransport.Duplex> result = Async.pending();
        AtomicBoolean cancelled = new AtomicBoolean();
        result.onCancel(() -> cancelled.set(true));
        AgentTransport.Admission start = new AgentTransport.Admission(admission.authority(),
                () -> !cancelled.get() && admission.identity().getAsBoolean());
        if (opening.incrementAndGet() > 1) {
            opening.decrementAndGet();
            return Async.failed(new IllegalStateException("Agent Process Is Already Opening"));
        }
        try {
            Thread.startVirtualThread(() -> {
                ContainedProcess process = null;
                try {
                    start.admit();
                    process = ContainedProcess.start(command.argv(), command.directory(), command.environment());
                    DesktopAgentDuplex duplex = new DesktopAgentDuplex(process);
                    if (!start.current()) {
                        duplex.close();
                        result.fail(new AgentTransport.Stale());
                    } else if (!result.complete(duplex)) duplex.close();
                } catch (Throwable failure) {
                    try { if (process != null) process.close(); }
                    finally {
                        result.fail(failure instanceof AgentTransport.Stale ? failure
                                : new IllegalStateException("Could Not Start The Configured ACP Executable With Process Containment"));
                    }
                } finally { opening.decrementAndGet(); }
            });
        } catch (Throwable failure) {
            opening.decrementAndGet();
            result.fail(new IllegalStateException("Could Not Schedule The Configured ACP Executable"));
        }
        return result;
    }

    @Override
    public Async<AgentTransport.Relay> relay(AgentMcpEndpoint endpoint) {
        Async<AgentTransport.Relay> result = Async.pending();
        Thread.startVirtualThread(() -> {
            try { result.complete(new DesktopAgentRelay(endpoint, relayDirectory, javaExecutable, relayClasspath)); }
            catch (Throwable failure) { result.fail(new IllegalStateException("Stdio Relay Requires Java Unix Sockets And Verified Private Filesystem Permissions. This Host Could Not Establish Them")); }
        });
        return result;
    }
}
