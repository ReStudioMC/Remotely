package redxax.oxy.remotely.web;

import org.teavm.jso.JSBody;
import restudio.rebase.ui.screens.collaboration.CollaborationScreen;
import redxax.oxy.remotely.ui.server.ResourcePoolScreen;
import redxax.oxy.remotely.web.platform.BrowserLaunchSession;
import redxax.oxy.remotely.web.platform.BrowserIntegrationCatalog;

public final class RemotelyBrowserMain {
    private static RemotelyBrowserComposition.Runtime runtime;
    private static boolean startupInFlight;
    private static boolean loopStarted;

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
                    if (!loopStarted) {
                        loopStarted = true;
                        startLoop();
                    }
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

    public static void renderFrame(double timestamp) {
        if (runtime != null) {
            runtime.screenClient().renderFrame(timestamp);
        }
    }

    public static int nextFrameDelay() {
        return runtime == null ? 100 : runtime.screenClient().nextFrameDelay();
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

    @JSBody(script = """
            let frame = 0;
            let timer = 0;
            let due = Infinity;
            function request(delay) {
                const target = performance.now() + Math.max(0, delay);
                if (frame || target >= due) return;
                if (timer) window.clearTimeout(timer);
                due = target;
                if (delay <= 0) {
                    due = Infinity;
                    frame = window.requestAnimationFrame(loop);
                } else {
                    timer = window.setTimeout(() => {
                        timer = 0;
                        due = Infinity;
                        frame = window.requestAnimationFrame(loop);
                    }, delay);
                }
            }
            function loop(timestamp) {
                frame = 0;
                const state = window.__reScreenBrowser.canvases['remotely-canvas'];
                if (!state) return;
                state.requestFrame = request;
                try {
                    javaMethods.get('redxax.oxy.remotely.web.RemotelyBrowserMain.renderFrame(D)V').invoke(timestamp);
                } finally {
                    request(javaMethods.get('redxax.oxy.remotely.web.RemotelyBrowserMain.nextFrameDelay()I').invoke());
                }
            }
            request(0);
            """)
    private static native void startLoop();
}
