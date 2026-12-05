package redxax.oxy.remotely.sunscreen.api;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

public interface PlayerBridge {
    record Scope(String root, boolean recursive, List<String> actions) {
        public Scope { actions = List.copyOf(actions); }
    }

    record Access(String name, String player, String server, String generation, String session, String revision,
                  String issuer, String epoch, Instant leaseExpiresAt, Instant expiresAt, Set<String> permissions,
                  List<Scope> scopes, Set<String> actions, String sourceId, String ownerId) {
        public Access {
            permissions = Set.copyOf(permissions);
            scopes = List.copyOf(scopes);
            actions = Set.copyOf(actions);
        }

        public Access(String name, String player, String server, String generation, String session, String revision,
                      String issuer, String epoch, Instant leaseExpiresAt, Instant expiresAt, Set<String> permissions,
                      List<Scope> scopes, Set<String> actions) {
            this(name, player, server, generation, session, revision, issuer, epoch, leaseExpiresAt, expiresAt, permissions, scopes, actions, server, issuer);
        }
    }

    String gameVersion();
    default String serverVersion() { return gameVersion(); }
    default String serverLoader() { return "bukkit"; }
    long assetRevision();
    byte[] asset(String path);
    List<String> assets(String prefix, String suffix);
    Access access();
    boolean active();
    default boolean openBrowser(String url) { return false; }
    CompletableFuture<String> request(String action, String path, String arguments);
    CompletableFuture<String> world(String operation, String arguments);
    AutoCloseable observeConsole(Consumer<String> output, Consumer<Throwable> failed);
}
