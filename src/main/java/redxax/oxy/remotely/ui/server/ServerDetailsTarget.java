package redxax.oxy.remotely.ui.server;

import restudio.rebase.backend.feature.ControllerUiAccess;
import restudio.rebase.ui.widgets.TerminalWidget;
import restudio.rebase.controller.ControllerCatalogue;
import restudio.rebase.controller.ControllerReady;

import java.util.function.BiConsumer;
import java.util.Map;
import java.util.WeakHashMap;

public interface ServerDetailsTarget {
    Object value();
    String id();
    String name();
    default String agentTargetId() { return id(); }

    default ControllerUiAccess controllerAccess() { return null; }
    default ControllerUiAccess recoveryAccess() { return controllerAccess(); }
    default ServerUiCapabilityProvider.Availability recoveryEffects() { return ServerUiCapabilityProvider.Availability.supported(); }

    default ServerUiCapabilityProvider.Availability recoveryAvailability() {
        ControllerUiAccess access = recoveryAccess();
        if (access == null) return ServerUiCapabilityProvider.Availability.missing("Recovery Is Unavailable On This Server");
        try {
            ControllerCatalogue catalogue = access.catalogue();
            if (catalogue == null) return ServerUiCapabilityProvider.Availability.loading("Loading Recovery Requests");
            if (!access.binding().equals(catalogue.binding())) return ServerUiCapabilityProvider.Availability.failed("Server Access Changed. Refresh Recovery");
            return RecoveryInventory.availability(access, catalogue);
        } catch (RuntimeException failure) {
            return ServerUiCapabilityProvider.Availability.failed(failure.getMessage() == null ? "Recovery Requests Could Not Be Loaded. Refresh To Retry" : failure.getMessage());
        }
    }
    final class RecoveryInventory {
        private static final Map<ControllerUiAccess, Entry> ENTRIES = new WeakHashMap<>();
        private record Entry(ControllerCatalogue catalogue, ServerUiCapabilityProvider.Availability availability) { }

        private static synchronized ServerUiCapabilityProvider.Availability availability(ControllerUiAccess access, ControllerCatalogue catalogue) {
            Entry resident = ENTRIES.get(access);
            if (resident != null && resident.catalogue().binding().equals(catalogue.binding())
                && resident.catalogue().stamp().equals(catalogue.stamp())) return resident.availability();
            ControllerCatalogue.Entry entry = catalogue.operations().stream().filter(value -> value.feature().equals("controller")
                && value.path().equals("jobs/activity")).findFirst().orElse(null);
            ServerUiCapabilityProvider.Availability availability = entry == null
                ? ServerUiCapabilityProvider.Availability.missing("Unfinished Requests Are Unavailable On This Server")
                : entry.ready() == ControllerReady.READY ? ServerUiCapabilityProvider.Availability.supported()
                : entry.ready() == ControllerReady.STARTING ? ServerUiCapabilityProvider.Availability.loading("Loading Recovery Requests")
                : ServerUiCapabilityProvider.Availability.missing("Recovery Requests Are Unavailable. Refresh To Check Again");
            ENTRIES.put(access, new Entry(catalogue, availability));
            return availability;
        }
    }

    default String path() { return ""; }
    default String backendType() { return ""; }
    default ServerScreenHost.ServerState state() { return ServerScreenHost.ServerState.UNKNOWN; }
    default boolean server() { return false; }
    default boolean local() { return backendType().isBlank() || "LOCAL".equalsIgnoreCase(backendType()); }
    default boolean quickServer() { return "true".equalsIgnoreCase(setting("quickServer.enabled", "false")); }
    default String version() { return ""; }
    default int port() { return 0; }
    default String setting(String key, String fallback) { return fallback; }
    default void setState(ServerScreenHost.ServerState state) { }
    default Object nativeState(ServerScreenHost.ServerState state) { return state; }
    default void addLogListener(BiConsumer<Integer, String> listener) { }
    default void removeLogListener(BiConsumer<Integer, String> listener) { }
    default void attachTerminal(TerminalWidget terminal) { }
    default void detachTerminal() { }

    static ServerDetailsTarget unavailable(Object value) {
        return new ServerDetailsTarget() {
            @Override public Object value() { return value; }
            @Override public String id() { return ""; }
            @Override public String name() { return ""; }
        };
    }
}
