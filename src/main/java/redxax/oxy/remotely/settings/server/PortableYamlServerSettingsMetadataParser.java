package redxax.oxy.remotely.settings.server;

public final class PortableYamlServerSettingsMetadataParser extends YamlServerSettingsMetadataParser {
    public PortableYamlServerSettingsMetadataParser() {
        super(PortableYaml::parse);
    }
}
