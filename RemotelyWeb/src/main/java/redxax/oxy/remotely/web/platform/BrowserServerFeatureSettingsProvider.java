package redxax.oxy.remotely.web.platform;

import redxax.oxy.remotely.hosted.HostedSettingsProviders;

public final class BrowserServerFeatureSettingsProvider extends HostedSettingsProviders.Features {
    public BrowserServerFeatureSettingsProvider(BrowserServerConfigurationTarget target) {
        super((key, fallback) -> {
            String value = target.property(key);
            return value == null ? fallback : value;
        }, target::property);
    }
}
