package redxax.oxy.remotely.universal;

import net.neoforged.fml.loading.LoadingModList;

public final class NeoForgeMixins extends VariantMixins {
    @Override Variant variant() {
        return current();
    }

    @SuppressWarnings("removal")
    static Variant current() {
        String minecraft = LoadingModList.get().getMods().stream()
            .filter(mod -> mod.getModId().equals("minecraft"))
            .findFirst().orElseThrow().getVersion().toString();
        return Variant.select("neoforge", minecraft);
    }
}
