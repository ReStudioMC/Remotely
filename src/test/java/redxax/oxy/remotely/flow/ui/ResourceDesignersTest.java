package redxax.oxy.remotely.flow.ui;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import redxax.oxy.remotely.data.flow.ReSyncResourceType;
import redxax.oxy.remotely.flow.ui.studio.ReSyncStudioView;
import redxax.oxy.remotely.flow.ui.studio.StudioScreen;
import restudio.rescreen.theme.ThemeManager;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

class ResourceDesignersTest {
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
    void recipeAndTradeMaterialRoundTripsKeepTheirSavedMeaning() {
        JsonObject recipe = JsonParser.parseString("""
            {"type":"shaped","shape":["X X"],"keys":{"X":"STONE"},"output":{"material":"STONE_BRICKS"}}
            """).getAsJsonObject();
        JsonObject recipeRestored = JsonParser.parseString("""
            {"type":"shaped","shape":["A B","   ","   "],"keys":{"A":{"material":"minecraft:stone","amount":1},"B":"STONE"},
             "output":{"material":"minecraft:stone_bricks","amount":1}}
            """).getAsJsonObject();
        assertEquals(RecipeDesignerScreen.recipeContent(recipe), RecipeDesignerScreen.recipeContent(recipeRestored));
        recipeRestored.getAsJsonObject("keys").getAsJsonObject("A").addProperty("amount", 2);
        assertNotEquals(RecipeDesignerScreen.recipeContent(recipe), RecipeDesignerScreen.recipeContent(recipeRestored));

        JsonObject trade = JsonParser.parseString("""
            {"offers":[{"cost":"EMERALD","result":"content:RareBook"}]}
            """).getAsJsonObject();
        JsonObject tradeRestored = JsonParser.parseString("""
            {"offers":[{"cost":"minecraft:emerald","costAmount":1,"result":"content:RareBook"}]}
            """).getAsJsonObject();
        assertEquals(TradeDesignerScreen.tradeContent(trade), TradeDesignerScreen.tradeContent(tradeRestored));
        tradeRestored.getAsJsonArray("offers").get(0).getAsJsonObject().addProperty("result", "content:OtherBook");
        assertNotEquals(TradeDesignerScreen.tradeContent(trade), TradeDesignerScreen.tradeContent(tradeRestored));
    }

    @Test
    void opensBuiltInDesignersWithTheirControlsWithoutPresentationMetadata() {
        Map<ReSyncResourceType, Class<? extends FocusedJsonResourceDesignerScreen>> screens = Map.of(
            ReSyncResourceType.MOTD_PROFILE, MotdDesignerScreen.class,
            ReSyncResourceType.MESSAGE_RULE, MessageRuleDesignerScreen.class,
            ReSyncResourceType.TEXT_TEMPLATE, TextTemplateDesignerScreen.class,
            ReSyncResourceType.RECIPE_DEFINITION, RecipeDesignerScreen.class,
            ReSyncResourceType.LOOT_TABLE, LootTableDesignerScreen.class,
            ReSyncResourceType.NPC_DEFINITION, NpcDesignerScreen.class,
            ReSyncResourceType.CHAT, ChatDesignerScreen.class,
            ReSyncResourceType.TRADE_PROFILE, TradeDesignerScreen.class);
        TestStudio studio = new TestStudio();
        screens.forEach((type, expected) -> {
            JsonObject resource = new JsonObject();
            resource.addProperty("id", "test");
            FocusedJsonResourceDesignerScreen full = ResourceDesigners.create(null, type.typeId(), "test", resource.deepCopy(), "server", null);
            FocusedJsonResourceDesignerScreen embedded = (FocusedJsonResourceDesignerScreen) studio.designer(type, resource.deepCopy());
            try {
                assertEquals(expected, full.getClass(), type.typeId());
                assertEquals(expected, embedded.getClass(), type.typeId());
                assertFalse(full.editorFields().isEmpty(), type.typeId());
                assertFalse(full.editorFields().contains("managedResourceDocument"), type.typeId());
                assertEquals(full.editorFields(), embedded.editorFields(), type.typeId());
            } finally {
                full.closed();
                embedded.closed();
            }
        });
    }

    private static final class TestStudio extends StudioScreen {
        private ReSyncStudioView designer(ReSyncResourceType type, JsonObject resource) {
            return focusedResourceView(type.typeId(), "test", resource);
        }
    }
}
