package redxax.oxy.remotely.servercontroller;

import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;

public final class LinkVariants {
    private static final String PACKAGE = "redxax.oxy.remotely.servercontroller.";
    private static final Properties INDEX = load();

    private LinkVariants() {
    }

    public static String implementation(String loader, String minecraft, String name) {
        return INDEX == null ? PACKAGE + name : PACKAGE + "variant." + required(loader + "." + minecraft) + "." + name;
    }

    public static List<String> mixins(String loader, String minecraft) {
        String selection = required(loader + "." + minecraft);
        return Arrays.stream(required(selection + ".mixins").split(","))
                .map(name -> selection + "." + name)
                .toList();
    }

    public static String loaderVersion(String loader, String minecraft) {
        return required(loader + "." + minecraft + ".loaderVersion");
    }

    private static String required(String key) {
        if (INDEX == null) throw new IllegalStateException("RemotelyLink Version Index Is Missing");
        String value = INDEX.getProperty(key);
        if (value == null || value.isBlank()) throw new IllegalStateException("RemotelyLink Version Entry Is Missing For " + key);
        return value;
    }

    private static Properties load() {
        try (InputStream input = LinkVariants.class.getResourceAsStream("/remotely-link-variants.properties")) {
            if (input == null) return null;
            Properties index = new Properties();
            index.load(input);
            return index;
        } catch (IOException error) {
            throw new IllegalStateException("Could Not Read The RemotelyLink Version Index", error);
        }
    }
}
