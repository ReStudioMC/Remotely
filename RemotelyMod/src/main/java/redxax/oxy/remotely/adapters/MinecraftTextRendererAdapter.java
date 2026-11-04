package redxax.oxy.remotely.adapters;

import com.ibm.icu.text.Bidi;
import net.minecraft.client.Minecraft;
import net.minecraft.locale.Language;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.util.FormattedCharSink;
import net.minecraft.util.StringDecomposer;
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
import redxax.oxy.remotely.rematrix.mc.RematrixContext;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.platform.ITextRenderer;
import restudio.rescreen.render.TextRenderer;
import restudio.rescreen.text.TextAdvances;
import restudio.rescreen.text.rich.RichText;
import restudio.rescreen.text.rich.RichCapabilities;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

public class MinecraftTextRendererAdapter implements ITextRenderer {
    private static final int WIDTH_CACHE_LIMIT = 4_096;
    private final Map<WidthKey, Integer> widthCache = new LinkedHashMap<>(256, 0.75f, true);
    private long widthRevision = -1;
    private Object widthFont;
    private final Map<String, Object> fonts = new LinkedHashMap<>();
    private final Map<GlyphKey, PreparedGlyph> glyphCache = new LinkedHashMap<>(256, 0.75f, true);

    public MinecraftTextRendererAdapter() {}

    @Override
    public Object resolveFont(String font) {
        if (fonts.size() >= 512 && !fonts.containsKey(font)) fonts.clear();
        return fonts.computeIfAbsent(font, RematrixContext::font);
    }

    @Override
    public void draw(IDrawContext ctx, String text, int x, int y, int color, boolean shadow) {
        if (ctx != null) ctx.drawText(text, x, y, color, shadow);
    }

    @Override
    public void drawStyled(IDrawContext ctx, Object text, int x, int y, int color, boolean shadow) {
        if (ctx != null) ctx.drawStyledText(text, x, y, color, shadow);
    }

    @Override
    public void drawRichText(String text, int x, int y, int color, boolean shadow) {
        drawRichText(null, text, x, y, color, shadow);
    }

    public void drawRichText(IDrawContext ctx, String text, int x, int y, int color, boolean shadow) {
        if (ctx != null) RichText.cached(text).draw(ctx, x, y, color, shadow);
    }

    @Override
    public RichCapabilities richCapabilities() {
        return RichCapabilities.STANDARD;
    }

    @Override
    public void drawGlyph(IDrawContext context, RichText.Glyph glyph, int x, int y, int color, boolean shadow, Object font) {
        context.drawStyledText(glyph(glyph, font).sequence(), x, y, color, shadow);
    }

    @Override
    public int getGlyphWidth(RichText.Glyph glyph, Object font) {
        return (int) Math.ceil(glyph(glyph, font).advance());
    }

    @Override
    public float getGlyphAdvance(RichText.Glyph glyph, Object font) {
        return glyph(glyph, font).advance();
    }

    private PreparedGlyph glyph(RichText.Glyph glyph, Object font) {
        refreshMetrics();
        if (font == null && glyph.style().font() != null) font = resolveFont(glyph.style().font());
        GlyphKey key = new GlyphKey(glyph.text(), Boolean.TRUE.equals(glyph.style().bold()), Boolean.TRUE.equals(glyph.style().italic()),
                Boolean.TRUE.equals(glyph.style().underlined()), Boolean.TRUE.equals(glyph.style().strikethrough()), Boolean.TRUE.equals(glyph.style().obfuscated()), font);
        PreparedGlyph cached = glyphCache.get(key);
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
        PreparedGlyph result = new PreparedGlyph(prepared, Minecraft.getInstance().font.getSplitter().stringWidth(prepared));
        glyphCache.put(key, result);
        if (glyphCache.size() > WIDTH_CACHE_LIMIT) glyphCache.remove(glyphCache.keySet().iterator().next());
        return result;
    }

    private record PreparedGlyph(FormattedCharSequence sequence, float advance) {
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

    @Override
    public TextAdvances prepareAdvances(String text, Object font) {
        if (text == null || text.isEmpty()) return TextAdvances.of(new int[]{0});
        refreshMetrics();
        FormattedCharSequence sequence = RematrixContext.prepareText(text, font);
        int[] offsets = new int[text.length()];
        int[] codes = new int[text.length()];
        int[] count = {0};
        StringBuilder plain = new StringBuilder(text.length());
        StringDecomposer.iterateFormatted(text, Style.EMPTY, (offset, style, codepoint) -> {
            offsets[count[0]] = offset;
            codes[count[0]++] = codepoint;
            plain.appendCodePoint(codepoint);
            return true;
        });
        Bidi bidi = new Bidi(plain.toString(), Language.getInstance().isDefaultRightToLeft() ? 127 : 126);
        if (!bidi.isLeftToRight()) return TextAdvances.unmapped(text.length(), Minecraft.getInstance().font.width(sequence));
        int[] advances = new int[text.length() + 1];
        int[] cursor = {0};
        int[] raw = {0};
        float[] width = {0};
        var splitter = Minecraft.getInstance().font.getSplitter();
        AdvanceGlyph glyph = new AdvanceGlyph();
        boolean unchanged = sequence.accept((index, style, codepoint) -> {
            int position = cursor[0];
            if (position >= count[0] || codes[position] != codepoint) return false;
            int end = offsets[position] + Character.charCount(codepoint);
            Arrays.fill(advances, raw[0], end, (int) Math.ceil(width[0]));
            glyph.style = style;
            glyph.codepoint = codepoint;
            width[0] += splitter.stringWidth(glyph);
            advances[end] = (int) Math.ceil(width[0]);
            raw[0] = end;
            cursor[0]++;
            return true;
        });
        if (!unchanged || cursor[0] != count[0]) return TextAdvances.unmapped(text.length(), Minecraft.getInstance().font.width(sequence));
        Arrays.fill(advances, raw[0], advances.length, (int) Math.ceil(width[0]));
        return TextAdvances.of(advances);
    }

    private static final class AdvanceGlyph implements FormattedCharSequence {
        private Style style;
        private int codepoint;

        @Override
        public boolean accept(FormattedCharSink sink) {
            return sink.accept(0, style, codepoint);
        }
    }

    private int cachedWidth(String text, Object font) {
        if (text == null || text.isEmpty()) return 0;
        refreshMetrics();
        WidthKey key = new WidthKey(text, font);
        Integer cached = widthCache.get(key);
        if (cached != null) return cached;
        int width = nativeWidth(text, font);
        widthCache.put(key, width);
        if (widthCache.size() > WIDTH_CACHE_LIMIT) widthCache.remove(widthCache.keySet().iterator().next());
        return width;
    }

    private void refreshMetrics() {
        RematrixContext.prepareFrame();
        long revision = TextRenderer.metricsRevision();
        Object font = Minecraft.getInstance().font;
        if (revision != widthRevision || font != widthFont) {
            widthCache.clear();
            glyphCache.clear();
            widthRevision = revision;
            widthFont = font;
        }
    }

    private int nativeWidth(String text, Object font) {
        return Minecraft.getInstance().font.width(RematrixContext.prepareText(text, font));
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
