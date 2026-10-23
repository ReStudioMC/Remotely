package redxax.oxy.remotely.web.platform;

import restudio.rebase.collaboration.CollaborationService;
import redxax.oxy.remotely.data.flow.ReSyncIdentityProvider;
import redxax.oxy.remotely.data.flow.ReSyncStorage;
import redxax.oxy.remotely.util.BrowserSafeState;
import redxax.oxy.remotely.util.NameUuid;

import java.util.Map;

public final class BrowserReSyncIdentityProvider implements ReSyncIdentityProvider {
    private final Map<ScopeKey, Scope> scopes = BrowserSafeState.map();
    public BrowserReSyncIdentityProvider(BrowserLaunchSession.Metadata metadata) {
    }

    @Override
    public String clientId(String serverId) {
        return scope(serverId).clientId();
    }

    public ReSyncStorage publicationStorage(String serverId) {
        return scope(serverId).storage();
    }

    private Scope scope(String serverId) {
        String account = account();
        String server = serverId == null || serverId.isBlank() ? "default" : serverId.trim();
        return scopes.computeIfAbsent(new ScopeKey(account, server), ignored -> {
            String key = NameUuid.from(account + ':' + server).toString();
            ReSyncStorage storage = BrowserReSyncStorage.persistent("remotely.catalog-publication." + key,
                () -> account.equals(account()));
            return new Scope(storage, "remotely-web-" + key);
        });
    }

    private String account() {
        BrowserLaunchSession.Metadata current = metadata();
        if (current.subjectId().isBlank()) throw new SecurityException("Original Browser Account Is Required");
        return BrowserLaunchSession.recoveryAccount(BrowserLaunchSession.authorityKey(), current.subjectId())
            + (current.demo() ? ':' + current.grantId() : "");
    }

    private record Scope(ReSyncStorage storage, String clientId) { }
    private record ScopeKey(String account, String server) { }

    @Override
    public CollaborationService.Identity collaborationIdentity(String fallbackClientId) {
        BrowserLaunchSession.Metadata identity = metadata();
        String subject = identity.subjectId();
        if (subject == null || subject.isBlank()) subject = fallbackClientId;
        if (subject == null || subject.isBlank()) subject = "remotely-web";
        subject = sanitize(subject);
        String displayName = firstNonBlank(identity.displayName(), identity.username(), identity.sessionLabel(), "Browser Collaborator");
        return new CollaborationService.Identity(subject, displayName, identity.avatarUrl(), "restudio-web");
    }

    private BrowserLaunchSession.Metadata metadata() {
        return BrowserLaunchSession.metadata();
    }

    private String sanitize(String value) {
        String result = value.length() > 128 ? value.substring(0, 128) : value;
        return result.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    private String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) return value;
        }
        return "";
    }
}
