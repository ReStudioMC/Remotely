package redxax.oxy.remotely.host;

import restudio.rescreen.game.MinecraftGameAssets;

public final class ApplicationHostRegistry {
    private static volatile ApplicationHost current;
    private static long epoch;

    private ApplicationHostRegistry() {
    }

    public static synchronized void install(ApplicationHost host) {
        current = host;
        epoch++;
    }

    public static synchronized Cleared clearIfCurrent(ApplicationHost owner) {
        if (owner == null || current != owner) return null;
        install(null);
        return new Cleared(epoch);
    }

    public static final class Cleared {
        private final long epoch;
        private boolean consumed;

        private Cleared(long epoch) {
            this.epoch = epoch;
        }

        public boolean restore(ApplicationHost previous) {
            synchronized (ApplicationHostRegistry.class) {
                if (consumed) return false;
                consumed = true;
                if (ApplicationHostRegistry.epoch != epoch || current != null) return false;
                install(previous);
                return true;
            }
        }
    }

    public static ApplicationHost current() {
        return current;
    }

    public static MinecraftGameAssets gameAssets() {
        ApplicationHost host = current;
        if (host == null) {
            return MinecraftGameAssets.EMPTY;
        }
        MinecraftGameAssets assets = host.getGameAssets();
        return assets == null ? MinecraftGameAssets.EMPTY : assets;
    }
}
