package redxax.oxy.remotely.web.platform;

import org.teavm.jso.JSBody;
import redxax.oxy.remotely.collaboration.CollaborationComposition;
import redxax.oxy.remotely.ui.server.ServerDetailsScreen;
import redxax.oxy.remotely.ui.server.ServerManagerScreen;
import restudio.rebase.restudio.reporting.TesterReports;
import restudio.rescreen.ui.core.DiagnosticReports;

import java.net.URI;

public final class BrowserTesterReports {
    private BrowserTesterReports() { }

    public static DiagnosticReports create(BrowserHttpTransport http, BrowserTaskScheduler scheduler) {
        String origin = BrowserLaunchSession.backendOrigin();
        if (origin == null || origin.isBlank()) return null;
        String host = URI.create(origin).getHost();
        if (!"restudiomc.net".equals(host) && !"dev.restudiomc.net".equals(host) && !"localhost".equals(host)
                && !"127.0.0.1".equals(host) && !"[::1]".equals(host)) return null;
        TesterReports.Client client = new TesterReports.Client("Remotely", BrowserDiagnosticsClient.buildId(), "Browser", "Unknown", "Browser");
        return new TesterReports(http, () -> origin + "/api", BrowserTesterReports::randomId,
                BrowserTesterReports::installationId, client, scheduler).action(screen -> {
            if (screen instanceof ServerManagerScreen manager) {
                var serverHost = manager.diagnosticHost();
                if (serverHost != null) return TesterReports.Target.unavailable(serverHost.panel() ? "hosted" : "ssh", serverHost.id());
            }
            if (screen instanceof ServerDetailsScreen details) {
                Object target = details.collaborationTarget();
                if (target != null && !CollaborationComposition.isGuest(target)) {
                    var server = BrowserServerScreenHost.asServerView(target);
                    boolean ssh = server != null && BrowserRemoteHosts.SERVER_TYPE.equals(server.backendType);
                    return TesterReports.Target.unavailable(ssh ? "ssh" : "hosted", server == null ? null : server.identifier);
                }
            }
            return TesterReports.Target.unavailable("none");
        });
    }

    @JSBody(script = "return window.crypto.randomUUID();")
    private static native String randomId();

    @JSBody(script = """
            const key = 'restudio.tester-report-id';
            const value = window.localStorage.getItem(key);
            if (value && /^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/.test(value)) return value;
            const id = window.crypto.randomUUID();
            window.localStorage.setItem(key, id);
            return id;
            """)
    private static native String installationId();
}
