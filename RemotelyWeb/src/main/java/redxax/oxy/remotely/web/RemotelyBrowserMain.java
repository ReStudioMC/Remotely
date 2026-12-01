package redxax.oxy.remotely.web;

import org.teavm.jso.JSBody;
import restudio.rebase.ui.screens.collaboration.CollaborationScreen;
import redxax.oxy.remotely.ui.server.ResourcePoolScreen;
import redxax.oxy.remotely.web.platform.BrowserLaunchSession;
import redxax.oxy.remotely.web.platform.BrowserIntegrationCatalog;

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
        BrowserLaunchSession.launch(new BrowserLaunchSession.Callback() {
            @Override
            public void ready(BrowserLaunchSession.Metadata metadata) {
                BrowserIntegrationCatalog.initialize().whenComplete((ignored, failure) -> {
                    if (failure != null) {
                        startupInFlight = false;
                        fail(failure.getMessage());
                    } else start(metadata);
                });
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
            RemotelyBrowserComposition.startAsync("remotely-canvas", metadata).whenComplete((started, failure) -> {
                try {
                    if (failure != null) {
                        startupInFlight = false;
                        fail(failure.getMessage());
                        return;
                    }
                    runtime = started;
                    if (resourcesView() && !metadata.demo()) {
                        runtime.host().setScreen(new ResourcePoolScreen(runtime.root(), runtime.client()));
                    }
                    String invitation = invitationCode();
                    if (!metadata.demo() && !invitation.isBlank()) runtime.host().setScreen(new CollaborationScreen(runtime.root()).invitation(invitation));
                    startupInFlight = false;
                    runtime.screenClient().startFrames();
                } catch (Throwable error) {
                    startupInFlight = false;
                    fail(error.getMessage());
                }
            });
        } catch (Throwable error) {
            startupInFlight = false;
            fail(error.getMessage());
        }
    }

    public static void fail(String message) {
        setStatus(message == null ? "Remotely web launch failed" : message);
    }

    @JSBody(script = "const hash = new URLSearchParams(window.location.hash.slice(1)); return hash.get('invite') || '';")
    private static native String invitationCode();

    @JSBody(script = "return new URL(window.location.href).searchParams.get('view') === 'resources';")
    private static native boolean resourcesView();

    @JSBody(params = {"message"}, script = "const value = String(message || 'Remotely Web Could Not Start').slice(0, 240); if (typeof window.__remotelySetStatus === 'function') { window.__remotelySetStatus(value); } else { document.title = 'Remotely'; }")
    private static native void setStatus(String message);
}
