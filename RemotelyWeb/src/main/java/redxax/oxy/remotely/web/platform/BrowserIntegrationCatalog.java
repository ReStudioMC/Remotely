package redxax.oxy.remotely.web.platform;

import redxax.oxy.remotely.servers.reproxy.ReProxyIntegrations;
import org.teavm.jso.JSBody;
import restudio.rescreen.platform.KeyValueStore;
import restudio.rescreen.platform.browser.BrowserKeyValueStore;

public final class BrowserIntegrationCatalog {
    private BrowserIntegrationCatalog() {
    }

    public static void initialize() {
        KeyValueStore storage = BrowserKeyValueStore.local("remotely.reproxy");
        String custom = storage.read("integrations.json");
        if (custom != null) {
            try {
                ReProxyIntegrations.load(custom);
                return;
            } catch (RuntimeException failure) {
                warn(failure.getMessage());
            }
        }
        ReProxyIntegrations.load(bundled());
    }

    @JSBody(script = "return document.getElementById('remotely-integrations').textContent;")
    private static native String bundled();

    @JSBody(params = {"message"}, script = "console.warn('Custom Plugin Integrations Could Not Load. Using Bundled Defaults; The Custom Data Was Preserved', message);")
    private static native void warn(String message);
}
