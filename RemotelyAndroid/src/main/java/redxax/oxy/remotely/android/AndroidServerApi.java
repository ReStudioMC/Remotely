package redxax.oxy.remotely.android;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import redxax.oxy.remotely.ReStudioServerApi;
import redxax.oxy.remotely.collaboration.NativeCollaborationAccount;
import restudio.rebase.backend.player.PlayerActionResult;
import restudio.rebase.backend.player.PlayerCommand;
import restudio.rebase.backend.player.PlayerHistory;
import restudio.rebase.backend.player.PlayerSnapshot;
import restudio.rebase.minecraft.PlayerRead;
import restudio.rebase.restudio.ReStudio;
import restudio.rebase.restudio.api.models.ServerModels;
import restudio.rescreen.platform.Async;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

public class AndroidServerApi extends ReStudioServerApi {
    private static final Gson JSON = new Gson();
    private final ReStudio studio;
    private final NativeCollaborationAccount account;
    private final AndroidHostedAccess hosted;
    private final Map<String, ObservationNamespace> observations = new HashMap<>();
    private String authority = "";

    public AndroidServerApi(ReStudio studio, NativeCollaborationAccount account, AndroidHostedAccess hosted) {
        super(studio.getApi());
        this.studio = studio;
        this.account = account;
        this.hosted = hosted;
    }

    @Override public Async<ServerCapabilities> getServerCapabilities(String serverId) { return hosted.capabilities(serverId); }

    @Override
    public synchronized Optional<ObservationNamespace> observationNamespace(String target) {
        String current = account.get();
        if (!current.equals(authority)) { observations.clear(); authority = current; }
        if (current.isBlank() || target == null || target.isBlank()) return Optional.empty();
        ObservationNamespace value = observations.computeIfAbsent(target, id -> new ObservationNamespace(
                List.of("remotely.android", studio.getApi().getBaseUrl(), current), id));
        return Optional.of(value);
    }

    @Override public Async<DuplicateServerResult> duplicateServer(String serverId, String name, String idempotencyKey) {
        JsonObject body = new JsonObject();
        body.addProperty("name", name == null ? "" : name);
        body.addProperty("idempotencyKey", idempotencyKey == null ? "" : idempotencyKey);
        return hosted.request("POST", "/servers/" + path(serverId) + "/duplicate", body).thenApply(value -> JSON.fromJson(value, DuplicateServerResult.class));
    }
    @Override public Async<DuplicateServerResult> duplicateStatus(String serverId, String intentId) {
        return hosted.request("GET", "/servers/" + path(serverId) + "/duplicates/" + path(intentId), null).thenApply(value -> JSON.fromJson(value, DuplicateServerResult.class));
    }
    @Override public Async<ServerModels.ClientServerView> duplicateServer(String serverId) {
        return duplicateServer(serverId, "Server Copy", UUID.randomUUID().toString()).thenApply(result -> {
            ServerModels.ClientServerView server = new ServerModels.ClientServerView();
            server.identifier = result == null ? "" : result.targetServerId();
            server.name = "Server Copy";
            return server;
        });
    }

    private static String path(String id) {
        if (id == null || id.isBlank()) throw new IllegalArgumentException("Server Identifier Is Required");
        return URLEncoder.encode(id, StandardCharsets.UTF_8).replace("+", "%20");
    }

    @Override public Async<PlayerRead.Result> readPlayer(String serverId, PlayerRead.Request request) { return studio.getApi().async().readPlayerData(serverId, request); }
    @Override
    public Async<PlayerList> getPlayers(String serverId) {
        return studio.getApi().async().getServerPlayers(serverId).thenApply(value -> new PlayerList(value.supported(), value.players().stream()
                .map(player -> new Player(null, player.name(), player.online(), false, 0, "")).toList()));
    }

    @Override
    public Async<Void> executePlayerAction(String serverId, PlayerAction action) {
        if (action == null) return Async.failed(new IllegalArgumentException("Player Action Is Required"));
        return studio.getApi().async().executeServerPlayerAction(serverId, action.action(), action.playerName(), action.argument(), action.flag());
    }
    @Override public Async<PlayerSnapshot> getPlayerSnapshot(String serverId) { return studio.getApi().async().getPlayerSnapshot(serverId); }
    @Override public Async<PlayerHistory> getPlayerHistory(String serverId, PlayerHistory.Query query) { return studio.getApi().async().getPlayerHistory(serverId, query); }
    @Override public Async<PlayerActionResult> executePlayerCommand(String serverId, PlayerCommand command) { return studio.getApi().async().executePlayerCommand(serverId, command); }
}
