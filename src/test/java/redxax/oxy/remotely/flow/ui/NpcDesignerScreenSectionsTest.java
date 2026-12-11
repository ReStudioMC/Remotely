package redxax.oxy.remotely.flow.ui;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import redxax.oxy.remotely.flow.ui.studio.StudioScreen;
import restudio.rescreen.theme.ThemeManager;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NpcDesignerScreenSectionsTest {
    private ThemeManager.Snapshot theme;

    @BeforeEach
    void initializeTheme() {
        theme = ThemeManager.snapshot();
        ThemeManager.initBrowserDefaults();
    }

    @AfterEach
    void restoreTheme() {
        ThemeManager.restore(theme);
    }

    @Test
    void groupsNpcFieldsAndKeepsActionsCollapsed() {
        JsonObject resource = new JsonObject();
        resource.addProperty("entityType", "player");
        resource.addProperty("ai", true);
        TestNpcDesigner designer = new TestNpcDesigner(new StudioScreen(), resource);
        try {
            assertEquals(List.of("Appearance", "Behavior", "Links", "Interaction", "Lifecycle"), designer.sectionTitles());
            assertEquals(List.of("Appearance"), designer.initiallyOpenSections());
            assertEquals(List.of("links"), designer.sectionFields("Links"));
            assertEquals(List.of("hooks.interactAction", "hooks.rightClickAction", "hooks.leftClickAction"), designer.sectionFields("Interaction"));
            assertEquals(List.of("hooks.spawnAction", "hooks.deathAction", "hooks.despawnAction"), designer.sectionFields("Lifecycle"));
            assertTrue(designer.sectionFields("Behavior").contains("hooks.damageAction"));
            assertTrue(designer.fields().containsAll(List.of("displayName", "nametag", "entityType", "skin.username", "gravity", "invulnerable", "followPlayer", "followRange", "links",
                "hooks.spawnAction", "hooks.interactAction", "hooks.rightClickAction", "hooks.leftClickAction", "hooks.damageAction", "hooks.deathAction", "hooks.despawnAction")));
            assertFalse(designer.fields().stream().anyMatch(List.of("dialog", "tradeProfile", "lootTable")::contains));
            assertFalse(designer.fields().stream().anyMatch(field -> field.startsWith("spawnMode") || field.startsWith("location.")));
            designer.sanitizeLegacyResourceFields();
            assertFalse(resource.get("ai").getAsBoolean());
        } finally {
            designer.closed();
        }
    }

    @Test
    void selectingPlayerClearsAiAndHidesItsControl() {
        JsonObject resource = new JsonObject();
        resource.addProperty("entityType", "zombie");
        resource.addProperty("ai", true);
        TestNpcDesigner designer = new TestNpcDesigner(new StudioScreen(), resource);
        try {
            assertTrue(designer.fields().contains("ai"));
            designer.applyEntityTypeSelection("entityType", "player");
            assertFalse(resource.get("ai").getAsBoolean());
            assertFalse(designer.fields().contains("ai"));
            designer.applyEntityTypeSelection("entityType", "zombie");
            assertTrue(designer.fields().contains("ai"));
        } finally {
            designer.closed();
        }
    }

    private static final class TestNpcDesigner extends NpcDesignerScreen {
        private TestNpcDesigner(StudioScreen host, JsonObject resource) {
            super(host, "npc-sections", resource, "server", null);
        }

        private List<String> fields() {
            return editorFields();
        }

        private List<String> sectionTitles() {
            return editorSections(fields()).stream().map(ResourcePanelSection::title).toList();
        }

        private List<String> initiallyOpenSections() {
            return editorSections(fields()).stream().filter(ResourcePanelSection::initiallyOpen).map(ResourcePanelSection::title).toList();
        }

        private List<String> sectionFields(String title) {
            return editorSections(fields()).stream()
                .filter(section -> title.equals(section.title()))
                .findFirst()
                .map(ResourcePanelSection::fields)
                .orElse(List.of());
        }
    }
}
