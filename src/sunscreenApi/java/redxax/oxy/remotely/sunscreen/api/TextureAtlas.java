package redxax.oxy.remotely.sunscreen.api;

import java.util.function.Consumer;

public interface TextureAtlas {
    record Upload(long revision, int x, int y, int width, int height, int[] rgba) {
        public Upload { rgba = rgba.clone(); }
        @Override public int[] rgba() { return rgba.clone(); }
    }

    long revision();
    void changesSince(long revision, Consumer<Upload> consumer);
}
