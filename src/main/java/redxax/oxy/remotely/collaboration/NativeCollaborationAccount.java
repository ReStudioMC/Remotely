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
    private static final Current SIGNED_OUT = new Current("", "");
    private ReStudio studio;
    private ReStudioCommunityProvider provider;
    private String instance = "";
    private ReStudio.Authority committed;
    private ReStudioEnvironment environment;
    private String subject;
    private Current resident = SIGNED_OUT;

    public record Current(String authority, String subject) { }

    public String subject() {
        return current().subject();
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
    public String get() {
        return current().authority();
    }

    public synchronized Current current() {
        ReStudio current = ReStudio.getInstance();
        ReStudioCommunityProvider community = ReStudioCommunityProviders.current();
        if (studio != current || provider != community) {
            studio = current;
            provider = community;
            instance = UUID.randomUUID().toString();
            forget();
        }
        if (current == null) return forget();
        ReStudio.Authority authority = current.authority();
        if (authority == null || !current.isAuthenticated() || !community.isAuthenticated()) return forget();
        ReStudioEnvironment target = current.getEnvironment();
        String nextSubject = community.userId();
        if (target == null || nextSubject == null || nextSubject.isBlank() || !nextSubject.equals(authority.userId())) return forget();
        if (authority == committed && target == environment && nextSubject.equals(subject)) return resident;
        committed = authority;
        environment = target;
        subject = nextSubject;
        resident = new Current(instance + ":" + target.name() + ":" + authority.sessionId() + ":" + authority.userId(), authority.userId());
        return resident;
    }

    private Current forget() {
        committed = null;
        environment = null;
        subject = null;
        resident = SIGNED_OUT;
        return resident;
    }
}
