package redxax.oxy.remotely.sunscreen;

import com.google.gson.JsonObject;
import redxax.restudio.Remodel.graphics.ModelImage;
import redxax.restudio.Remodel.minecraft.MinecraftFont;
import restudio.rescreen.util.JsonTreeParser;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

final class SunscreenFonts implements MinecraftFont.Source {
    private final Map<String, ModelImage> textures = new HashMap<>();

    @Override public long revision() { return 1; }

    @Override public JsonObject json(String path) {
        try {
            byte[] data = read(path);
            return data == null ? null : JsonTreeParser.parse(new String(data, StandardCharsets.UTF_8)).getAsJsonObject();
        } catch (IOException failure) {
            throw new UncheckedIOException(path, failure);
        }
    }

    @Override public ModelImage texture(String id) { return textures.computeIfAbsent(id, SunscreenFonts::loadTexture); }

    private static ModelImage loadTexture(String id) {
        String[] parts = id.split(":", 2);
        String path = (parts.length == 1 ? "minecraft" : parts[0]) + "/textures/" + parts[parts.length - 1];
        try (InputStream input = open(path)) {
            if (input == null) return null;
            BufferedImage image = ImageIO.read(input);
            if (image == null) throw new IOException("Font Texture Has No Pixels");
            int width = image.getWidth(), height = image.getHeight();
            ModelImage result = new ModelImage(width, height, ModelImage.TYPE_INT_ARGB);
            int[] pixels = image.getRGB(0, 0, width, height, null, 0, width);
            result.setRGB(0, 0, width, height, pixels, 0, width);
            return result;
        } catch (IOException failure) {
            throw new UncheckedIOException(path, failure);
        }
    }

    private static InputStream open(String path) {
        if (path.contains("..") || path.startsWith("/") || path.contains("\\")) return null;
        return SunscreenFonts.class.getResourceAsStream("/assets/" + path);
    }

    @Override public byte[] read(String path) throws IOException {
        try (InputStream input = open(path)) { return input == null ? null : input.readAllBytes(); }
    }
}
