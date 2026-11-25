package redxax.oxy.remotely.network;

import restudio.rebase.backend.ServerBackend;
import restudio.rebase.backend.feature.ControllerUiAccess;
import restudio.rebase.backend.feature.ServerPortProbeFeature;
import restudio.rebase.backend.feature.ServerPortProbeFeature.Binding;
import restudio.rebase.backend.feature.ServerPortProbeFeature.Result;
import restudio.rebase.backend.feature.ServerPortProbeFeature.State;
import restudio.rebase.instance.Instance;
import restudio.rebase.instance.InstanceState;
import restudio.rebase.platform.jvm.JvmAsyncBridge;
import restudio.rescreen.platform.Async;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

final class NetworkPortChecks {
    private static final int MAX_ALLOCATION_ATTEMPTS = 16;

    record Endpoint(Instance instance, String hostScope, String label, Binding binding, boolean hub) {
        String conflict() {
            return "TCP Port " + binding.port() + " Is In Use For " + label
                    + (binding.address().isBlank() ? "" : " (" + binding.address() + ")");
        }

        PortReservation reservation() {
            return new PortReservation(hostScope, binding.port(), "host-listener", "listener:" + hostScope + ":" + binding.port(), label);
        }
    }

    private record Host(String scope, Object transport) {
    }

    private record Target(Endpoint endpoint, ServerPortProbeFeature feature, Instance.Binding owner, ServerBackend backend, Host host) {
        void requireCurrent() {
            if (!owner.current() || endpoint.instance().currentBackend() != backend
                    || !endpoint.hostScope().equals(NetworkHostScope.resolve(endpoint.instance()))) {
                throw new IllegalStateException("Server Host Changed While Checking Ports For " + endpoint.label());
            }
        }
    }

    private NetworkPortChecks() {
    }

    static List<Endpoint> endpoints(NetworkDefinition network, Map<String, Instance> instances) {
        NetworkMember proxy = network.proxyMember();
        List<Endpoint> endpoints = new ArrayList<>();
        for (NetworkMember member : network.members()) {
            Instance instance = instances.get(member.instanceId());
            if (instance == null || !member.isManaged() || providerManaged(instance)) continue;
            if (member.isProxy()) {
                NetworkEntryPoint entry = network.entryPoints().isEmpty() ? NetworkEntryPoint.primary(member.port()) : network.entryPoints().getFirst();
                endpoints.add(new Endpoint(instance, member.hostScope(), instance.getName(), new Binding(entry.port(), entry.bindAddress()), false));
                if (network.runtime().enabled()) {
                    endpoints.add(new Endpoint(instance, member.hostScope(), "ReSync Hub", new Binding(network.runtime().hubPort(),
                            NetworkDesiredStatePlanner.hubBind(network.runtime())), true));
                }
            } else {
                String address = NetworkDesiredStatePlanner.backendBind(proxy, member, instance.getServerProperties().getProperty("server-ip", ""));
                endpoints.add(new Endpoint(instance, member.hostScope(), instance.getName(), new Binding(member.port(), address), false));
            }
        }
        return List.copyOf(endpoints);
    }

    static Async<Void> requireAvailable(NetworkDefinition network, Map<String, Instance> instances, boolean skipActive) {
        return requireAvailable(endpoints(network, instances), skipActive);
    }

    static Async<Void> requireAvailable(List<Endpoint> endpoints, boolean skipActive) {
        return occupied(endpoints, skipActive).thenAccept(conflicts -> {
            if (!conflicts.isEmpty()) throw new IllegalStateException(conflicts.getFirst().conflict());
        });
    }

    static <T> Async<T> allocate(List<PortReservation> reservations, Function<List<PortReservation>, T> plan, Function<T, List<Endpoint>> endpoints) {
        return allocate(reservations, plan, endpoints, 1);
    }

    private static <T> Async<T> allocate(List<PortReservation> reservations, Function<List<PortReservation>, T> plan,
                                          Function<T, List<Endpoint>> endpoints, int attempt) {
        return Async.supply(() -> plan.apply(reservations)).thenCompose(candidate -> occupied(endpoints.apply(candidate), false).thenCompose(conflicts -> {
            if (conflicts.isEmpty()) return Async.completed(candidate);
            if (attempt == MAX_ALLOCATION_ATTEMPTS) return Async.failed(new IllegalStateException(conflicts.getFirst().conflict()));
            List<PortReservation> occupied = new ArrayList<>(reservations);
            conflicts.stream().map(Endpoint::reservation).forEach(occupied::add);
            return allocate(List.copyOf(occupied), plan, endpoints, attempt + 1);
        }));
    }

    static Async<List<Endpoint>> occupied(List<Endpoint> endpoints, boolean skipActive) {
        Map<Instance, List<Target>> byServer = new LinkedHashMap<>();
        for (Endpoint endpoint : endpoints) {
            Instance instance = endpoint.instance();
            ServerBackend backend = instance.getBackend();
            ServerPortProbeFeature feature = backend == null ? null : backend.getFeature(ServerPortProbeFeature.class).orElse(null);
            if (feature == null) continue;
            Instance.Binding owner = instance.catalogBinding();
            if (owner == null || owner.backend() != backend) {
                return Async.failed(new IllegalStateException("Server Host Changed While Checking Ports For " + endpoint.label()));
            }
            Object transport = backend.getFeature(ControllerUiAccess.class).<Object>map(ControllerUiAccess::transport).orElse(feature);
            byServer.computeIfAbsent(instance, ignored -> new ArrayList<>()).add(new Target(endpoint, feature, owner, backend,
                    new Host(endpoint.hostScope(), transport)));
        }
        List<Async<List<Target>>> eligible = byServer.values().stream().map(targets -> eligible(targets, skipActive)).toList();
        return Async.allOf(eligible.toArray(Async[]::new)).thenCompose(ignored -> {
            Map<Host, List<Target>> byHost = new LinkedHashMap<>();
            eligible.stream().flatMap(result -> result.join().stream()).forEach(target ->
                    byHost.computeIfAbsent(target.host(), unused -> new ArrayList<>()).add(target));
            List<Async<List<Endpoint>>> probes = new ArrayList<>();
            for (List<Target> targets : byHost.values()) {
                for (int start = 0; start < targets.size(); start += ServerPortProbeFeature.MAX_BATCH) {
                    probes.add(probe(targets.subList(start, Math.min(targets.size(), start + ServerPortProbeFeature.MAX_BATCH))));
                }
            }
            return Async.allOf(probes.toArray(Async[]::new)).thenApply(unused -> probes.stream().flatMap(result -> result.join().stream()).toList());
        });
    }

    private static Async<List<Target>> eligible(List<Target> targets, boolean skipActive) {
        Target target = targets.getFirst();
        target.requireCurrent();
        if (!skipActive || target.backend().getExecution() == null) return Async.completed(targets);
        return JvmAsyncBridge.fromFuture(target.backend().getExecution().getStatus()).thenApply(status -> {
            target.requireCurrent();
            if (status == null) throw new IllegalStateException("Server Status Could Not Be Checked For " + target.endpoint().label());
            InstanceState state = status.state();
            return status.ready() || state == InstanceState.RUNNING || state == InstanceState.STARTING || state == InstanceState.STOPPING
                    || state == InstanceState.SAVING
                    ? List.of() : targets;
        });
    }

    private static Async<List<Endpoint>> probe(List<Target> targets) {
        targets.forEach(Target::requireCurrent);
        List<Binding> requested = targets.stream().map(target -> target.endpoint().binding()).distinct().toList();
        return Async.supply(() -> targets.getFirst().feature().probe(requested)).thenCompose(result -> result).handle((results, failure) -> {
            targets.forEach(Target::requireCurrent);
            if (failure != null) {
                for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
                    if (cause instanceof UnsupportedOperationException) return List.of();
                }
                throw new IllegalStateException("Host Port Check Failed For " + targets.getFirst().endpoint().label(), failure);
            }
            Map<Binding, State> states = new LinkedHashMap<>();
            if (results != null) for (Result result : results) {
                if (result == null || result.state() == null || states.putIfAbsent(result.binding(), result.state()) != null) {
                    throw new IllegalStateException("Host Returned An Invalid Port Check");
                }
            }
            if (states.size() != requested.size() || !states.keySet().containsAll(requested)) {
                throw new IllegalStateException("Host Returned An Incomplete Port Check");
            }
            List<Endpoint> conflicts = new ArrayList<>();
            for (Target target : targets) {
                Endpoint endpoint = target.endpoint();
                State state = states.get(endpoint.binding());
                if (state == State.IN_USE) conflicts.add(endpoint);
                else if (state != State.AVAILABLE) {
                    throw new IllegalStateException("Could Not Check TCP Port " + endpoint.binding().port() + " For " + endpoint.label());
                }
            }
            return List.copyOf(conflicts);
        });
    }

    private static boolean providerManaged(Instance instance) {
        var config = instance.getBackendConfig();
        return config != null && config.type != null && !config.type.isBlank() && !"LOCAL".equalsIgnoreCase(config.type) && !"SSH".equalsIgnoreCase(config.type);
    }
}
