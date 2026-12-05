package redxax.oxy.remotely.servercontroller;

import restudio.rebase.backend.player.PlayerActionResult;
import restudio.rebase.backend.player.PlayerCommand;
import restudio.rebase.backend.player.PlayerCustomActions;
import restudio.rebase.backend.player.PlayerHistory;
import restudio.rebase.backend.player.PlayerPolicies;
import restudio.rebase.backend.player.PlayerSnapshot;
import restudio.rebase.controller.ControllerAction;
import restudio.rebase.controller.ControllerCall;
import restudio.rebase.controller.ControllerDescriptor;
import restudio.rebase.minecraft.PlayerRead;
import restudio.rebase.platform.jvm.JvmAsyncBridge;
import restudio.rebase.process.ManagedControllerAuthority;
import restudio.rebase.process.ManagedControllerFeature.Public;
import restudio.rebase.process.ManagedControllerFeature.Route;
import restudio.rebase.process.ManagedControllerPlayersAdapter;

import java.io.IOException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

final class PluginPlayerAccess implements ManagedControllerPlayersAdapter.Core {
    private final MinecraftExecution minecraft;

    PluginPlayerAccess(MinecraftExecution minecraft) { this.minecraft = minecraft; }

    @Override public void require(ControllerCall<?> call, ManagedControllerAuthority authority) throws IOException {
        minecraft.current();
        authority.check();
    }

    @Override public PlayerSnapshot snapshot() throws Exception {
        return JvmAsyncBridge.toFuture(minecraft.players(null)).get(5, TimeUnit.SECONDS);
    }

    @Override public boolean current(PlayerSnapshot.Stamp expected) { return minecraft.latestPlayers().stamp().equals(expected); }
    @Override public AutoCloseable observeRoster(Consumer<PlayerSnapshot> listener) { return minecraft.observePlayerRoster(listener); }
    @Override public PlayerPolicies.Addresses addresses(ManagedControllerAuthority authority) throws IOException { throw new IOException("Player IP History Is Unavailable"); }
    @Override public PlayerHistory history(PlayerHistory.Query query, ManagedControllerAuthority authority) throws IOException {
        authority.check();
        return minecraft.history(query);
    }

    @Override public CompletableFuture<PlayerRead.Result> read(PlayerRead.Request request, ManagedControllerAuthority authority) {
        return JvmAsyncBridge.toFuture(minecraft.read(request, authority));
    }

    @Override public ManagedControllerPlayersAdapter.Effect console(ControllerCall<?> original, PlayerCommand command, Runnable finalFence,
                                                                 ManagedControllerAuthority authority) {
        var result = JvmAsyncBridge.toFuture(minecraft.playerAction(command, original.input() instanceof PlayerCustomActions.Execute, finalFence, authority));
        return new ManagedControllerPlayersAdapter.Effect() {
            @Override public CompletableFuture<PlayerActionResult> result() { return result; }
            @Override public CompletableFuture<Void> settled() { return result.handle((value, error) -> null); }
            @Override public void cancel(Instant deadline) { }
        };
    }

    static <Q, R> Route<Q, R> limit(Route<Q, R> route, boolean savedDetails) {
        if (!route.path().equals("action") && (savedDetails || !route.path().equals("details"))) return route;
        @SuppressWarnings("unchecked") Public<Q, R> original = (Public<Q, R>) route.exposure();
        var selection = (ControllerAction.Select) original.descriptor().action();
        Map<String, ControllerAction> choices = new LinkedHashMap<>();
        if (route.path().equals("details")) choices.put("LIVE", selection.cases().get("LIVE"));
        else for (PlayerCommand.Action action : PlayerCommand.liveActions()) choices.put(action.name(), selection.cases().get(action.name()));
        var descriptor = new ControllerDescriptor(original.descriptor().capability(), original.descriptor().disclosure(),
                new ControllerAction.Select(selection.fieldPath(), choices));
        var exposed = new Public<>(descriptor, original.input(), original.output(), original.task());
        return new PluginFeature.RouteGuard<>(route) {
            @Override public Public<Q, R> exposure() { return exposed; }
            @Override public R handle(ControllerCall<Q> call, ManagedControllerAuthority authority) throws Exception { return route.handle(call, authority); }
        };
    }
}
