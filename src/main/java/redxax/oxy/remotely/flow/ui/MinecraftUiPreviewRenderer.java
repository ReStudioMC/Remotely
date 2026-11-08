package redxax.oxy.remotely.flow.ui;

import redxax.restudio.Remodel.minecraft.MinecraftAssetReference;
import restudio.rescreen.game.MinecraftGameAssets;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.render.PaintFragment;
import restudio.rescreen.text.rich.RichText;
import restudio.rescreen.util.Identifier;

public final class MinecraftUiPreviewRenderer {
    static final int TEXT_LINE_HEIGHT = 9;
    static final int BUTTON_HEIGHT = 20;

    private MinecraftUiPreviewRenderer() {
    }

    static void clearImageSlices() {
    }

    static void drawButton(IDrawContext context, MinecraftGameAssets gameAssets, int x, int y, int width, int height, String label, boolean hovered) {
        String sprite = hovered ? "widget/button_highlighted" : "widget/button";
        drawSprite(context, gameAssets, sprite, x, y, width, height);
        context.enableScissor(x + 4, y, x + width - 4, y + height);
        drawCenteredRichText(context, label, x, y + (height - TEXT_LINE_HEIGHT) / 2 + 1, width, 0xFFFFFFFF, true);
        context.disableScissor();
    }

    static void drawTextField(IDrawContext context, MinecraftGameAssets gameAssets, int x, int y, int width, int height, String value) {
        drawSprite(context, gameAssets, "widget/text_field", x, y, width, height);
        if (value != null && !value.isBlank()) {
            context.enableScissor(x + 4, y + 2, x + width - 4, y + height - 2);
            context.drawRichText(value, x + 4, y + Math.max(2, (height - TEXT_LINE_HEIGHT) / 2 + 1), 0xFFFFFFFF, true);
            context.disableScissor();
        }
    }

    static void drawCheckbox(IDrawContext context, MinecraftGameAssets gameAssets, int x, int y, int size, boolean checked) {
        String sprite = checked ? "widget/checkbox_selected" : "widget/checkbox";
        drawSprite(context, gameAssets, sprite, x, y, size, size);
    }

    static void drawSlider(IDrawContext context, MinecraftGameAssets gameAssets, int x, int y, int width, int height, float percent, String label, boolean hovered) {
        drawSprite(context, gameAssets, hovered ? "widget/slider_highlighted" : "widget/slider", x, y, width, height);
        int knobWidth = 8;
        int knobX = x + Math.round((width - knobWidth) * Math.clamp(percent, 0f, 1f));
        drawSprite(context, gameAssets, hovered ? "widget/slider_handle_highlighted" : "widget/slider_handle", knobX, y, knobWidth, height);
        context.enableScissor(x + 4, y, x + width - 4, y + height);
        drawCenteredRichText(context, label, x, y + (height - TEXT_LINE_HEIGHT) / 2 + 1, width, 0xFFFFFFFF, true);
        context.disableScissor();
    }

    private static void drawLiveAssetRegion(IDrawContext context, MinecraftGameAssets gameAssets, MinecraftAssetReference reference, int x, int y, int width, int height, int u, int v, int regionWidth, int regionHeight, int textureWidth, int textureHeight) {
        if (width <= 0 || height <= 0 || regionWidth <= 0 || regionHeight <= 0) {
            return;
        }
        if (gameAssets == null) {
            return;
        }
        Object nativeIdentifier = gameAssets.getNativeIdentifier(reference);
        if (nativeIdentifier != null && context.drawNativeTexture(nativeIdentifier, x, y, width, height, u, v, regionWidth, regionHeight, textureWidth, textureHeight)) {
            return;
        }
        Identifier imageId = gameAssets.getImageId(reference);
        if (imageId != null && u == 0 && v == 0 && regionWidth == textureWidth && regionHeight == textureHeight) {
            context.drawPixelArt(imageId, x, y, width, height);
            return;
        }
        Identifier regionId = gameAssets.getImageRegionId(reference, u, v, regionWidth, regionHeight);
        if (regionId == null) {
            return;
        }
        context.drawPixelArt(regionId, x, y, width, height);
    }

    static void drawSprite(IDrawContext context, MinecraftGameAssets gameAssets, String sprite, int x, int y, int width, int height) {
        if (gameAssets == null) return;
        MinecraftAssetReference reference = gameAssets.asset("minecraft", "textures/gui/sprites/" + sprite + ".png");
        MinecraftGameAssets.ImageDimensions dimensions = gameAssets.getImageDimensions(reference);
        int sourceWidth = dimensions != null ? dimensions.width() : width;
        int sourceHeight = dimensions != null ? dimensions.height() : height;
        drawAssetRegion(context, gameAssets, reference, x, y, width, height, 0, 0, sourceWidth, sourceHeight, sourceWidth, sourceHeight);
    }

    public static void drawAssetRegion(IDrawContext context, MinecraftGameAssets gameAssets, MinecraftAssetReference reference, int x, int y, int width, int height, int u, int v, int regionWidth, int regionHeight, int textureWidth, int textureHeight) {
        if (gameAssets != null && width > 0 && height > 0 && textureWidth > 0 && textureHeight > 0) {
            Identifier image = gameAssets.getImageId(reference);
            if (image != null) {
                MinecraftGameAssets.ImageDimensions dimensions = gameAssets.getImageDimensions(reference);
                float scaleX = dimensions == null ? 1f : (float) dimensions.width() / textureWidth;
                float scaleY = dimensions == null ? 1f : (float) dimensions.height() / textureHeight;
                context.drawImageRegion(image, x, y, width, height, u * scaleX, v * scaleY, regionWidth * scaleX, regionHeight * scaleY, true, 1f);
                return;
            }
            if (gameAssets.pending(reference)) {
                context.drawGameTexture(gameAssets, reference, x, y, width, height, u, v, regionWidth, regionHeight, textureWidth, textureHeight, null);
                return;
            }
        }
        if (!PaintFragment.isRecording(context)) {
            drawLiveAssetRegion(context, gameAssets, reference, x, y, width, height, u, v, regionWidth, regionHeight, textureWidth, textureHeight);
            return;
        }
        if (width <= 0 || height <= 0 || regionWidth <= 0 || regionHeight <= 0) return;
        if (gameAssets == null) return;
        Object nativeIdentifier = gameAssets.getNativeIdentifier(reference);
        if (nativeIdentifier == null) {
            drawAssetImage(context, gameAssets, reference, x, y, width, height, u, v, regionWidth, regionHeight, textureWidth, textureHeight);
            return;
        }
        Identifier image = imageRegion(gameAssets, reference, u, v, regionWidth, regionHeight, textureWidth, textureHeight);
        if (image != null) {
            PaintFragment.NativeDraw.Texture texture = new PaintFragment.NativeDraw.Texture(nativeIdentifier, x, y, width, height, u, v,
                regionWidth, regionHeight, textureWidth, textureHeight);
            PaintFragment.drawNative(context, new PaintFragment.NativeDraw.ImageTexture(texture, image));
            return;
        }
        PaintFragment alternative = new PaintFragment();
        alternative.prepare(context, 1, 0, 0, width, height,
            paint -> drawAssetImage(paint, gameAssets, reference, x, y, width, height, u, v, regionWidth, regionHeight, textureWidth, textureHeight));
        PaintFragment.drawNative(context, new PaintFragment.NativeDraw.Texture(nativeIdentifier, x, y, width, height, u, v,
            regionWidth, regionHeight, textureWidth, textureHeight, alternative));
    }

    private static void drawAssetImage(IDrawContext context, MinecraftGameAssets gameAssets, MinecraftAssetReference reference, int x, int y, int width, int height, int u, int v, int regionWidth, int regionHeight, int textureWidth, int textureHeight) {
        Identifier image = imageRegion(gameAssets, reference, u, v, regionWidth, regionHeight, textureWidth, textureHeight);
        if (image != null) context.drawPixelArt(image, x, y, width, height);
    }

    private static Identifier imageRegion(MinecraftGameAssets assets, MinecraftAssetReference reference, int u, int v, int width, int height, int textureWidth, int textureHeight) {
        if (u == 0 && v == 0 && width == textureWidth && height == textureHeight) {
            Identifier image = assets.getImageId(reference);
            if (image != null) return image;
        }
        return assets.getImageRegionId(reference, u, v, width, height);
    }

    public static boolean drawImage(IDrawContext context, Identifier id, int x, int y, int width, int height) {
        if (id == null) {
            return false;
        }
        context.drawPixelArt(id, x, y, width, height);
        return true;
    }


    static void drawCenteredRichText(IDrawContext context, String text, int x, int y, int width, int color, boolean shadow) {
        context.drawRichText(text, x + (width - richTextWidth(text)) / 2, y, color, shadow);
    }

    static int richTextWidth(String text) {
        return RichText.cached(text).width();
    }

    static String plainPreviewText(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        StringBuilder plain = new StringBuilder();
        boolean inTag = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (inTag) {
                if (c == '>') {
                    inTag = false;
                }
                continue;
            }
            if (c == '<') {
                inTag = true;
                continue;
            }
            if ((c == '&' || c == '§') && i + 1 < text.length() && isLegacyFormatCode(text.charAt(i + 1))) {
                i++;
                continue;
            }
            plain.append(c);
        }
        return plain.toString();
    }

    private static boolean isLegacyFormatCode(char value) {
        char code = Character.toLowerCase(value);
        return code >= '0' && code <= '9' || code >= 'a' && code <= 'f' || code >= 'k' && code <= 'o' || code == 'r' || code == 'x';
    }
}
