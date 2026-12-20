package redxax.oxy.remotely.packcontent;

import org.junit.jupiter.api.Test;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import redxax.restudio.Remodel.graphics.ModelImage;
import redxax.restudio.Remodel.minecraft.MinecraftFont;
import restudio.rescreen.text.rich.RichText;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class NexoGlyphCatalogTest {
    @Test
    void glyphTagsUsePackMetricsAndPreserveNegativeSpacing() {
        ModelImage sheet = new ModelImage(4, 8, ModelImage.TYPE_INT_ARGB);
        sheet.setRGB(2, 0, 0xFFFFFFFF);
        MinecraftFont font = new MinecraftFont(new MinecraftFont.Source() {
            @Override public long revision() { return 1; }
            @Override public JsonObject json(String path) {
                String json = path.equals("nexo/font/shift.json")
                    ? "{\"providers\":[{\"type\":\"minecraft:space\",\"advances\":{\"\\ue001\":-8}}]}"
                    : "{\"providers\":[{\"type\":\"bitmap\",\"file\":\"test:panel.png\",\"height\":8,\"ascent\":7,\"chars\":[\"\\ua410\"]}]}";
                return JsonParser.parseString(json).getAsJsonObject();
            }
            @Override public ModelImage texture(String id) { return sheet; }
            @Override public byte[] read(String path) { return null; }
        });
        try {
            GlyphDefinition glyph = NexoGlyphCatalog.definition("panel", "glyphs/ui.yml", new GlyphAssetRef("test:panel", false, null), Map.of("char", "\ua410"));
            NexoPackText resolver = new NexoPackText(Map.of("panel", glyph), "test:ui");
            String resolved = resolver.resolve("<shift:-8><glyph:panel>", font);
            float advance = 0;
            for (RichText.Glyph part : RichText.parse(resolved).glyphs()) advance += font.glyph(part.style().font(), part.text().codePointAt(0)).advance();

            assertEquals(-4f, advance);
            assertEquals(0f, font.glyph("test:ui", 0xA410).top());
            assertEquals(8f, font.glyph("test:ui", 0xA410).height());
            assertEquals(0xFFFFFFFF, RichText.parse(resolved).glyphs().getLast().style().color());
        } finally { font.close(); }
    }

    @Test
    void materializesReferenceMetadataAndOneBasedIndex() {
        GlyphAssetRef asset = new GlyphAssetRef("custom:faces", false, "pack/assets/custom/textures/faces.png");
        GlyphDefinition target = NexoGlyphCatalog.definition("faces", "glyphs/faces.yml", asset,
                Map.of("rows", 2, "columns", 2, "height", 16));
        GlyphDefinition reference = NexoGlyphCatalog.definition("third", "glyphs/faces.yml", null,
                Map.of("reference", "faces", "index", 3));
        NexoGlyphCatalog catalog = new NexoGlyphCatalog();
        catalog.put(target);
        catalog.put(reference);

        GlyphDefinition resolved = catalog.materialized("third");

        assertEquals(asset, resolved.assetRef());
        assertEquals(2, resolved.index());
        assertEquals(2, resolved.rows());
        assertEquals(2, resolved.columns());
    }

    @Test
    void rejectsReferenceCycles() {
        NexoGlyphCatalog catalog = new NexoGlyphCatalog();
        catalog.put(NexoGlyphCatalog.definition("one", "glyphs/test.yml", null, Map.of("reference", "two")));
        catalog.put(NexoGlyphCatalog.definition("two", "glyphs/test.yml", null, Map.of("reference", "one")));

        assertNull(catalog.materialized("one"));
    }

    @Test
    void infersRawCharacterAtlasGridByCodePoint() {
        String supplementary = new String(Character.toChars(0xF0001));
        GlyphDefinition glyph = NexoGlyphCatalog.definition("faces", "glyphs/faces.yml", null,
                Map.of("unicode", List.of("ꐓ" + supplementary, "ꐔꐕ")));

        assertEquals(new NexoGlyphCatalog.Grid(2, 2), NexoGlyphCatalog.grid(glyph, 3));
    }

    @Test
    void rawCharacterIndexFollowsCatalogMutation() {
        NexoGlyphCatalog catalog = new NexoGlyphCatalog();
        GlyphDefinition first = NexoGlyphCatalog.definition("first", "glyphs/test.yml", null, Map.of("unicode", "ꐓ"));
        GlyphDefinition second = NexoGlyphCatalog.definition("second", "glyphs/test.yml", null, Map.of("unicode", "ꐔ"));

        catalog.put(first);
        assertEquals("first", catalog.parse("ꐓ").getFirst().glyphId());
        catalog.replace(Map.of("second", second));
        assertEquals(List.of(), catalog.parse("ꐓ"));
        assertEquals("second", catalog.parse("ꐔ").getFirst().glyphId());
        catalog.clear();
        assertEquals(List.of(), catalog.parse("ꐔ"));
    }

    @Test
    void admittedGlyphMetadataCannotMutateTheRawIndex() {
        Map<String, Object> raw = new HashMap<>();
        raw.put("unicode", "ꐓ");
        NexoGlyphCatalog catalog = new NexoGlyphCatalog();
        catalog.put(NexoGlyphCatalog.definition("first", "glyphs/test.yml", null, raw));

        raw.put("unicode", "ꐔ");

        assertEquals("first", catalog.parse("ꐓ").getFirst().glyphId());
        assertEquals(List.of(), catalog.parse("ꐔ"));
        assertThrows(UnsupportedOperationException.class, () -> catalog.get("first").raw().put("unicode", "ꐔ"));
    }
}
