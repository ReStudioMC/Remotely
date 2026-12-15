package redxax.oxy.remotely.servercontroller;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

public interface PlayerControllerSession extends AutoCloseable {
    List<String> RESOURCE_READ = List.of("controller.workspace", "content.catalog", "content.inventory", "content.icon", "content.groups");
    List<String> RESOURCE_INSTALL = List.of("content.install", "controller.receipt");

    record Scope(String root, boolean recursive, List<String> actions) {
        public Scope { actions = List.copyOf(actions); }
    }

    record Access(String player, String server, String generation, String session, String revision,
                  String issuer, String epoch, Instant leaseExpiresAt, Instant expiresAt, Set<String> permissions,
                  List<Scope> scopes, Set<String> actions, String sourceId, String ownerId) {
        public Access {
            permissions = Set.copyOf(permissions);
            scopes = List.copyOf(scopes);
            actions = Set.copyOf(actions);
        }
    }

    Access access();
    boolean active();
    CompletableFuture<String> request(String action, String path, String arguments);
    CompletableFuture<String> world(String operation, String arguments);
    AutoCloseable observeConsole(Consumer<String> output, Consumer<Throwable> failure);
    @Override void close();
}
