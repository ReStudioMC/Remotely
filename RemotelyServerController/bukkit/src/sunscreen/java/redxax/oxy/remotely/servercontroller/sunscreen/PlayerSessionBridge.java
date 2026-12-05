package redxax.oxy.remotely.servercontroller.sunscreen;

import redxax.oxy.remotely.servercontroller.PlayerControllerSession;
import redxax.oxy.remotely.sunscreen.api.PlayerBridge;
import restudio.rebase.platform.jvm.JvmAsyncBridge;
import restudio.rescreen.platform.Async;
import restudio.rescreen.util.JsonTreeParser;

import com.google.gson.JsonElement;
import java.net.URI;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Predicate;

public final class PlayerSessionBridge implements PlayerBridge {
    private final PlayerControllerSession session;
    private final Access access;
    private final VanillaAssets vanilla;
    private final String serverVersion;
    private final String serverLoader;
    private final Predicate<String> browser;

    public PlayerSessionBridge(PlayerControllerSession session, String serverName, VanillaAssets vanilla) {
        this(session, serverName, VanillaAssets.VERSION, "bukkit", vanilla, ignored -> false);
    }

    public PlayerSessionBridge(PlayerControllerSession session, String serverName, String serverVersion, String serverLoader, VanillaAssets vanilla, Predicate<String> browser) {
        this.session = Objects.requireNonNull(session);
        this.serverVersion = Objects.requireNonNull(serverVersion);
        this.serverLoader = Objects.requireNonNull(serverLoader);
        this.vanilla = Objects.requireNonNull(vanilla);
        this.browser = Objects.requireNonNull(browser);
        var grant = session.grant();
        var stamp = grant.stamp();
        var association = session.binding().association();
        Set<String> actions = new HashSet<>();
        List<Scope> scopes = grant.scopes().stream().map(scope -> {
            scope.actions().stream().filter(session::available).forEach(actions::add);
            return new Scope(scope.root(), scope.recursive(), List.copyOf(scope.actions()));
        }).toList();
        access = new Access(serverName, stamp.principal().id(), stamp.target().id(), stamp.target().generation(), stamp.sessionId(), stamp.revision(),
                stamp.issuer().id(), stamp.issuer().epoch(), grant.leaseExpiresAt(), grant.expiresAt(), grant.permissions(), scopes, actions,
                association.sourceId(), association.ownerId());
    }

    @Override public String gameVersion() { return VanillaAssets.VERSION; }
    @Override public String serverVersion() { return serverVersion; }
    @Override public String serverLoader() { return serverLoader; }
    @Override public long assetRevision() { return vanilla.revision(); }
    @Override public byte[] asset(String path) { return vanilla.read(path); }
    @Override public List<String> assets(String prefix, String suffix) { return vanilla.list(prefix, suffix); }
    @Override public Access access() { return access; }
    @Override public boolean active() { return session.active(); }
    @Override public boolean openBrowser(String url) {
        if (!active() || url == null || url.length() > 2048) return false;
        URI address;
        try { address = URI.create(url); }
        catch (IllegalArgumentException invalid) { return false; }
        String scheme = address.getScheme();
        return ("https".equalsIgnoreCase(scheme) || "http".equalsIgnoreCase(scheme)) && address.getHost() != null
                && address.getRawUserInfo() == null && address.getPort() <= 65535 && browser.test(address.toASCIIString());
    }
    @Override public CompletableFuture<String> request(String action, String path, String arguments) {
        return forward(session.invoke(action, path, JsonTreeParser.parseStrict(arguments).getAsJsonObject()));
    }
    @Override public CompletableFuture<String> world(String operation, String arguments) {
        return forward(session.invokeController(operation, JsonTreeParser.parseStrict(arguments)));
    }
    @Override public AutoCloseable observeConsole(Consumer<String> output, Consumer<Throwable> failed) {
        return session.observeConsole(output, failed);
    }

    private static CompletableFuture<String> forward(Async<? extends JsonElement> operation) {
        return JvmAsyncBridge.toFuture(operation.thenApply(JsonTreeParser::write));
    }
}
