package redxax.oxy.remotely.universal;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.api.ModInitializer;

public final class FabricEntrypoint implements ModInitializer, ClientModInitializer {
    @Override public void onInitialize() {
        FabricMixins.current().create("Entrypoint", ModInitializer.class, new Class<?>[0]).onInitialize();
    }

    @Override public void onInitializeClient() {
        FabricMixins.current().observeStartup();
        FabricMixins.current().create("Entrypoint", ClientModInitializer.class, new Class<?>[0]).onInitializeClient();
    }
}
