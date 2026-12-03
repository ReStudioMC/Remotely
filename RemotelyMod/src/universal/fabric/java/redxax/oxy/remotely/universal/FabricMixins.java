package redxax.oxy.remotely.universal;

import net.fabricmc.api.EnvType;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.Version;
import net.fabricmc.loader.api.VersionParsingException;

public final class FabricMixins extends VariantMixins {
    @Override Variant variant() {
        return current();
    }

    @Override boolean client() {
        return FabricLoader.getInstance().getEnvironmentType() == EnvType.CLIENT;
    }

    static Variant current() {
        return Selection.VARIANT;
    }

    private static Variant select() {
        FabricLoader loader = FabricLoader.getInstance();
        String minecraft = loader.getModContainer("minecraft").orElseThrow().getMetadata().getVersion().getFriendlyString();
        Variant variant = Variant.select("fabric", minecraft);
        String minimum = variant.fabricLoader();
        try {
            Version actual = loader.getModContainer("fabricloader").orElseThrow().getMetadata().getVersion();
            if (actual.compareTo(Version.parse(minimum)) < 0) throw new IllegalStateException("Remotely requires Fabric Loader " + minimum + " or newer on Minecraft " + minecraft);
        } catch (VersionParsingException error) {
            throw new IllegalStateException("Invalid Fabric Loader requirement", error);
        }
        return variant;
    }

    private static final class Selection {
        private static final Variant VARIANT = select();
    }
}
