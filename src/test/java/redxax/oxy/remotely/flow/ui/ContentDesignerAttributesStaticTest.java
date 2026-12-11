package redxax.oxy.remotely.flow.ui;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ContentDesignerAttributesStaticTest {
    private static final Path SOURCE = Path.of("src/main/java/redxax/oxy/remotely/flow/ui/ContentDesignerScreen.java");

    @Test
    void contentUsesTheSharedComponentEditor() throws IOException {
        String source = Files.readString(SOURCE);

        assertTrue(source.contains("openItemComponentEditor(new ItemComponentEditorPanel.Model"));
        assertTrue(source.contains("applyComponentEdits(previous, next)"));
        assertTrue(source.contains("new PanelContent.Category(\"Item Behavior\""));
        assertFalse(source.contains("attributeDesignerPanel"));
    }

    @Test
    void obsoleteComponentsAreOnlyMigrationInputs() throws IOException {
        String source = Files.readString(SOURCE);
        int start = source.indexOf("private Map<String, Object> normalizeAttributeComponents(");
        int end = source.indexOf("private Object normalizeAttributeComponentValue(", start);
        assertTrue(start >= 0);
        assertTrue(end > start);
        String normalization = source.substring(start, end);

        assertTrue(normalization.contains("minecraft:hide_tooltip"));
        assertTrue(normalization.contains("minecraft:hide_additional_tooltip"));
        assertTrue(normalization.contains("minecraft:fire_resistant"));
        assertTrue(normalization.contains("minecraft:tooltip_display"));
        assertTrue(normalization.contains("minecraft:damage_resistant"));
        assertFalse(source.substring(0, start).contains("minecraft:hide_additional_tooltip"));
        assertFalse(source.substring(end).contains("minecraft:hide_additional_tooltip"));
    }
}
