package redxax.oxy.remotely.web;

import org.teavm.jso.JSBody;
import redxax.oxy.remotely.ui.server.ResourcePoolScreen;
import redxax.oxy.remotely.web.platform.BrowserIntegrationCatalog;
import redxax.oxy.remotely.web.platform.BrowserLaunchSession;
import restudio.rebase.ui.screens.collaboration.CollaborationScreen;
import restudio.rescreen.platform.browser.BrowserTextRenderer;

public final class RemotelyBrowserMain {
    private static RemotelyBrowserComposition.Runtime runtime;
    private static boolean startupInFlight;

    private RemotelyBrowserMain() {
    }

    public static void main(String[] args) {
        if (runtime != null || startupInFlight) {
            return;
        }
        startupInFlight = true;
        BrowserTextRenderer.prepareFonts();
        BrowserLaunchSession.launch(new BrowserLaunchSession.Callback() {
            @Override
            public void ready(BrowserLaunchSession.Metadata metadata) {
                mark("remotely-session-ready");
                start(metadata);
            }

            @Override
            public void failed(String message) {
                startupInFlight = false;
                fail(message);
            }
        });
    }

    private static void start(BrowserLaunchSession.Metadata metadata) {
        if (runtime != null) {
            return;
        }
        try {
            BrowserIntegrationCatalog.initialize();
            runtime = RemotelyBrowserComposition.start("remotely-canvas", metadata);
            if (resourcesView() && !metadata.demo()) {
                runtime.host().setScreen(new ResourcePoolScreen(runtime.root(), runtime.client()));
            }
            String invitation = invitationCode();
            if (!metadata.demo() && !invitation.isBlank()) runtime.host().setScreen(new CollaborationScreen(runtime.root()).invitation(invitation));
            startupInFlight = false;
            mark("remotely-runtime-ready");
            runtime.screenClient().startFrames(RemotelyBrowserMain::firstFrame);
        } catch (Throwable error) {
            startupInFlight = false;
            fail(error.getMessage());
        }
    }

    public static void fail(String message) {
        setStatus(message == null ? "Remotely web launch failed" : message);
    }

    @JSBody(params = {"name"}, script = "performance.mark(name);")
    static native void mark(String name);

    @JSBody(script = """
            const status = document.getElementById("remotely-status");
            if (status && status.dataset.failed !== "true") status.hidden = true;
            performance.mark("remotely-first-frame");
            """)
    private static native void firstFrame();

    @JSBody(script = "const hash = new URLSearchParams(window.location.hash.slice(1)); return hash.get('invite') || '';")
    private static native String invitationCode();

    @JSBody(script = "return new URL(window.location.href).searchParams.get('view') === 'resources';")
    private static native boolean resourcesView();

    @JSBody(params = {"message"}, script = "const value = String(message || 'Remotely Web Could Not Start').slice(0, 240); if (typeof window.__remotelySetStatus === 'function') { window.__remotelySetStatus(value); } else { document.title = 'Remotely'; }")
    private static native void setStatus(String message);
}
