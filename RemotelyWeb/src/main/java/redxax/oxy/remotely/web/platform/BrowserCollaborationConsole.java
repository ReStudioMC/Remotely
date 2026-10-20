package redxax.oxy.remotely.web.platform;

import restudio.rebase.collaboration.CapabilityCollaborationExecution.Console;

import java.util.Objects;
import java.util.function.Consumer;

public final class BrowserCollaborationConsole implements Console {
    private final BrowserRemotelyServerApi api;
    private final String serverId;

    public BrowserCollaborationConsole(BrowserRemotelyServerApi api, String serverId) {
        this.api = Objects.requireNonNull(api);
        this.serverId = Objects.requireNonNull(serverId);
        if (serverId.isBlank()) throw new IllegalArgumentException("Server Identity Is Required");
    }

    @Override
    public AutoCloseable subscribe(Consumer<String> output, Consumer<Throwable> failure) {
        Objects.requireNonNull(output);
        Objects.requireNonNull(failure);
        boolean[] closed = { false };
        BrowserConsoleTransport observer = new BrowserConsoleTransport(listener -> api.openTerminal(serverId, listener), () -> { });
        observer.start(text -> { if (!closed[0]) output.accept(text); }, reason -> {
            if (!closed[0]) failure.accept(new IllegalStateException(reason));
        });
        return () -> {
            if (closed[0]) return;
            closed[0] = true;
            observer.close();
        };
    }
}
