package redxax.oxy.remotely.universal;

import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import restudio.distribution.MinecraftRuntime;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

final class Variant {
    private static final Properties INDEX = load();
    private final String name;

    private Variant(String name) {
        this.name = name;
    }

    static Variant select(String loader, String minecraft) {
        String target = loader + "." + minecraft;
        String name = INDEX.getProperty(target);
        if (name == null) throw new IllegalStateException("Remotely does not support " + loader + " on Minecraft " + minecraft);
        System.setProperty("restudio.minecraft.target", loader + "-" + minecraft);
        return new Variant(name);
    }

    <T> T create(String type, Class<T> contract, Class<?>[] parameters, Object... arguments) {
        try {
            String name = "redxax.oxy.remotely.universal.variant." + this.name + "." + type;
            return Class.forName(name).asSubclass(contract).getConstructor(parameters).newInstance(arguments);
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("Could not start Remotely " + name + " " + type, error);
        }
    }

    void observeStartup() {
        try {
            Class<?> manager = Class.forName("redxax.oxy.remotely.universal.variant." + name + ".util.InitializationManager");
            manager.getMethod("observeStartup", Runnable.class, Runnable.class)
                    .invoke(null, (Runnable) MinecraftRuntime::ready, (Runnable) MinecraftRuntime::failed);
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("Could not observe Remotely startup for " + name, error);
        }
    }

    String fabricLoader() {
        return INDEX.getProperty(name + ".fabricLoader");
    }

    List<String> mixins() {
        List<String> mixins = new ArrayList<>(List.of(INDEX.getProperty(name + ".client").split(",")));
        mixins.addAll(create("mixin.ModelMixinPlugin", IMixinConfigPlugin.class, new Class<?>[0]).getMixins());
        return mixins.stream().map(mixin -> name + "." + mixin).toList();
    }

    private static Properties load() {
        try (InputStream input = Variant.class.getResourceAsStream("/remotely-variants.properties")) {
            if (input == null) throw new IllegalStateException("Missing Remotely version index");
            Properties index = new Properties();
            index.load(input);
            return index;
        } catch (IOException error) {
            throw new IllegalStateException("Could not read Remotely version index", error);
        }
    }
}
