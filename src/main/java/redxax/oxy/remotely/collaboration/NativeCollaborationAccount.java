package redxax.oxy.remotely.collaboration;

import com.google.gson.JsonArray;
import restudio.rebase.restudio.ReStudio;
import restudio.rebase.restudio.ReStudioEnvironment;
import restudio.rebase.restudio.community.ReStudioCommunityProvider;
import restudio.rebase.restudio.community.ReStudioCommunityProviders;
import restudio.rescreen.util.JsonTreeParser;

import java.util.UUID;
import java.util.function.Supplier;

public final class NativeCollaborationAccount implements Supplier<String> {
    private ReStudio studio;
    private ReStudioCommunityProvider provider;
    private String instance = "";
    private String environment = "";
    private UUID sessionId;
    private String session = "";
    private String user = "";
    private String authority = "";

    public synchronized String subject() {
        return get().isBlank() ? "" : user;
    }

    public String recoveryAccount(String original, String subject) {
        String[] parts = original.split(":", 4);
        if (parts.length != 4 || !parts[3].equals(subject)) throw new SecurityException("Original Collaboration Account Is Required");
        ReStudioEnvironment target = ReStudioEnvironment.valueOf(parts[1]);
        JsonArray scope = new JsonArray();
        scope.add("collaboration-account-v1");
        scope.add(target.middlewareUrl());
        scope.add(subject);
        scope.add("native-account");
        scope.add(target.scope());
        return JsonTreeParser.write(scope);
    }

    @Override
    public synchronized String get() {
        ReStudio current = ReStudio.getInstance();
        ReStudioCommunityProvider community = ReStudioCommunityProviders.current();
        if (studio != current || provider != community) {
            studio = current;
            provider = community;
            instance = UUID.randomUUID().toString();
            authority = "";
        }
        if (current == null || !current.isAuthenticated() || !community.isAuthenticated()) {
            authority = "";
            return authority;
        }
        ReStudioEnvironment target = current.getEnvironment();
        UUID nextSession = current.getSessionId();
        String nextUser = current.getUserId();
        String subject = community.userId();
        if (target == null || nextSession == null || nextUser == null || subject == null || subject.isBlank() || !nextUser.equals(subject)) {
            authority = "";
            return authority;
        }
        String nextEnvironment = target.name();
        boolean sessionChanged = !nextSession.equals(sessionId);
        if (sessionChanged) {
            sessionId = nextSession;
            session = nextSession.toString();
        }
        if (authority.isBlank() || !environment.equals(nextEnvironment) || sessionChanged || !user.equals(nextUser)) {
            environment = nextEnvironment;
            user = nextUser;
            authority = instance + ":" + environment + ":" + session + ":" + user;
        }
        return authority;
    }
}
