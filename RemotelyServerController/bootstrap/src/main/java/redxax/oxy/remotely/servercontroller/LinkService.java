package redxax.oxy.remotely.servercontroller;

import redxax.oxy.remotely.servercontroller.PlayerControllerSession.Scope;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;

public interface LinkService {
    CompletableFuture<Void> start();
    CompletableFuture<Void> shutdown();
    CompletableFuture<String> pair();
    String name();
    PlayerControllerSession openPlayer(UUID player, BooleanSupplier connected, List<Scope> scopes);
}
