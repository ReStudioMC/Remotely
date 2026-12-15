package redxax.oxy.remotely.servercontroller.sunscreen;

import redxax.oxy.remotely.servercontroller.PlayerControllerSession;
import redxax.oxy.remotely.sunscreen.api.PlayerBridge;

import java.net.URI;
import java.util.List;
import java.util.Objects;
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
        var granted = session.access();
        List<Scope> scopes = granted.scopes().stream().map(scope -> new Scope(scope.root(), scope.recursive(), scope.actions())).toList();
        access = new Access(serverName, granted.player(), granted.server(), granted.generation(), granted.session(), granted.revision(),
                granted.issuer(), granted.epoch(), granted.leaseExpiresAt(), granted.expiresAt(), granted.permissions(), scopes, granted.actions(),
                granted.sourceId(), granted.ownerId());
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
        return session.request(action, path, arguments);
    }
    @Override public CompletableFuture<String> world(String operation, String arguments) {
        return session.world(operation, arguments);
    }
    @Override public AutoCloseable observeConsole(Consumer<String> output, Consumer<Throwable> failed) {
        return session.observeConsole(output, failed);
    }
}
