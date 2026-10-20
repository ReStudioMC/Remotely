package redxax.oxy.remotely.adapters;

import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;
//#if MC >= 1.21.9 || MC >= 26.1
import net.minecraft.network.chat.FontDescription;
//#endif
import net.minecraft.network.chat.Style;
//#if MC >= 1.21.11 || MC >= 26.1
import net.minecraft.resources.Identifier;
//#endif
//#if MC < 1.21.11 && MC < 26.1
//$$ import net.minecraft.resources.ResourceLocation;
//#endif
import restudio.rescreen.debug.RenderProfiler;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.platform.ITextRenderer;
import restudio.rescreen.render.TextRenderer;
import restudio.rescreen.text.rich.RichText;
import restudio.rescreen.text.rich.RichSprites;
import restudio.rescreen.text.rich.RichCapabilities;

import java.util.LinkedHashMap;
import java.util.Map;

public class MinecraftTextRendererAdapter implements ITextRenderer {
    private static final int WIDTH_CACHE_LIMIT = 4_096;
    private final Map<WidthKey, Integer> widthCache = new LinkedHashMap<>(256, 0.75f, true);
    private long widthRevision = -1;
    private Object widthFont;
    private final Map<GlyphKey, FormattedCharSequence> glyphCache = new LinkedHashMap<>(256, 0.75f, true);

    public MinecraftTextRendererAdapter() {}

    @Override
    public void draw(IDrawContext ctx, String text, int x, int y, int color, boolean shadow) {
        if (ctx == null || !(RenderProfiler.unwrap(ctx) instanceof MinecraftDrawContextAdapter mcCtx)) return;
        mcCtx.drawText(text, x, y, color, shadow);
    }

    @Override
    public void drawStyled(IDrawContext ctx, Object text, int x, int y, int color, boolean shadow) {
        if (ctx == null || !(RenderProfiler.unwrap(ctx) instanceof MinecraftDrawContextAdapter mcCtx)) return;
        mcCtx.drawStyledText(text, x, y, color, shadow);
    }

    @Override
    public void drawRichText(String text, int x, int y, int color, boolean shadow) {
        drawRichText(null, text, x, y, color, shadow);
    }

    public void drawRichText(IDrawContext ctx, String text, int x, int y, int color, boolean shadow) {
        if (ctx != null) RichText.cached(text).draw(ctx, x, y, color, shadow, RichSprites.NONE);
    }

    @Override
    public RichCapabilities richCapabilities() {
        return RichCapabilities.STANDARD;
    }

    @Override
    public void drawGlyph(IDrawContext context, RichText.Glyph glyph, int x, int y, int color, boolean shadow, Object font) {
        context.drawStyledText(sequence(glyph, font), x, y, color, shadow);
    }

    @Override
    public int getGlyphWidth(RichText.Glyph glyph, Object font) {
        return Minecraft.getInstance().font.width(sequence(glyph, font));
    }

    private FormattedCharSequence sequence(RichText.Glyph glyph, Object font) {
        GlyphKey key = new GlyphKey(glyph.text(), Boolean.TRUE.equals(glyph.style().bold()), Boolean.TRUE.equals(glyph.style().italic()),
                Boolean.TRUE.equals(glyph.style().underlined()), Boolean.TRUE.equals(glyph.style().strikethrough()), Boolean.TRUE.equals(glyph.style().obfuscated()), font);
        FormattedCharSequence cached = glyphCache.get(key);
        if (cached != null) return cached;
        Style style = Style.EMPTY.withBold(key.bold()).withItalic(key.italic()).withUnderlined(key.underlined())
                .withStrikethrough(key.strikethrough()).withObfuscated(key.obfuscated());
        //#if MC >= 1.21.11 || MC >= 26.1
        if (font instanceof Identifier id) {
        //#endif
        //#if MC < 1.21.11 && MC < 26.1
        //$$ if (font instanceof ResourceLocation id) {
        //#endif
            style = style.withFont(
                //#if MC >= 1.21.9 || MC >= 26.1
                new FontDescription.Resource(id)
                //#else
                //$$ id
                //#endif
            );
        }
        Style preparedStyle = style;
        int[] codes = key.text().codePoints().toArray();
        FormattedCharSequence prepared = sink -> {
            int offset = 0;
            for (int code : codes) {
                if (!sink.accept(offset, preparedStyle, code)) return false;
                offset += Character.charCount(code);
            }
            return true;
        };
        glyphCache.put(key, prepared);
        if (glyphCache.size() > WIDTH_CACHE_LIMIT) glyphCache.remove(glyphCache.keySet().iterator().next());
        return prepared;
    }

    private record GlyphKey(String text, boolean bold, boolean italic, boolean underlined, boolean strikethrough, boolean obfuscated, Object font) {
    }

    @Override
    public void draw(String s, int i, int i1, int i2, boolean b) {
        draw(null, s, i, i1, i2, b);
    }

    @Override
    public int getWidth(String text) {
        return cachedWidth(text, null);
    }

    @Override
    public int getWidth(String s, TextRenderer.FontStyle fontStyle) {
        return getWidth(s);
    }

    @Override
    public int getWidth(String text, Object font) {
        return cachedWidth(text, font);
    }

    private int cachedWidth(String text, Object font) {
        if (text == null || text.isEmpty()) return 0;
        long revision = TextRenderer.metricsRevision();
        Object currentFont = Minecraft.getInstance().font;
        if (revision != widthRevision || currentFont != widthFont) {
            widthCache.clear();
            widthRevision = revision;
            widthFont = currentFont;
        }
        WidthKey key = new WidthKey(text, font);
        Integer cached = widthCache.get(key);
        if (cached != null) return cached;
        int width = nativeWidth(text, font);
        widthCache.put(key, width);
        if (widthCache.size() > WIDTH_CACHE_LIMIT) widthCache.remove(widthCache.keySet().iterator().next());
        return width;
    }

    private int nativeWidth(String text, Object font) {
        //#if MC >= 1.21.11 || MC >= 26.1
        if (font instanceof Identifier rl) {
        //#endif
        //#if MC < 1.21.11 && MC < 26.1
        //$$ if (font instanceof ResourceLocation rl) {
        //#endif
            Component component = Component.literal(text).setStyle(Style.EMPTY.withFont(
                //#if MC >= 1.21.9 || MC >= 26.1
                new FontDescription.Resource(rl)
                //#else
                //$$ rl
                //#endif
            ));
            return Minecraft.getInstance().font.width(component);
        }
        return Minecraft.getInstance().font.width(text);
    }

    @Override
    public String trimToWidth(String text, int maxWidth) {
        int textWidth = getWidth(text);
        if (textWidth <= maxWidth) {
            return text;
        }
        StringBuilder trimmed = new StringBuilder();
        for (char c : text.toCharArray()) {
            trimmed.append(c);
            if (getWidth(trimmed.toString()) > maxWidth) {
                trimmed.deleteCharAt(trimmed.length() - 1);
                break;
            }
        }
        return trimmed.toString();
    }

    private record WidthKey(String text, Object font) {
    }
}
