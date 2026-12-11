package redxax.oxy.remotely.flow.ui;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import redxax.oxy.remotely.flow.ui.studio.StudioPanel;
import redxax.oxy.remotely.flow.ui.studio.StudioScreen;
import restudio.rescreen.theme.ThemeManager;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class RecipeDesignerScreenMountTest {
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
    void mountsEmptyRecipeBindingsWithNoDraftMode() {
        TestStudio host = new TestStudio();
        host.resize(900, 420);
        TestRecipeDesigner designer = new TestRecipeDesigner(host);
        try {
            assertEquals("None", designer.bindingMode());
            StudioPanel panel = new StudioPanel(host, "recipe-mount-test");
            assertDoesNotThrow(() -> designer.configurePanel(panel));
            assertFalse(panel.widgets().isEmpty());
        } finally {
            designer.closed();
        }
    }

    @Test
    void catalogRefreshKeepsTheSelectedRecipesPanel() {
        TestStudio host = new TestStudio();
        host.resize(900, 420);
        StudioPanel panel = new StudioPanel(host, "recipe-switch-test");
        TestRecipeDesigner first = new TestRecipeDesigner(host, "first");
        TestRecipeDesigner second = new TestRecipeDesigner(host, "second");
        try {
            first.configurePanel(panel);
            first.deselected();
            panel.clear();
            second.configurePanel(panel);
            List<?> selectedWidgets = panel.widgets();

            first.onStudioCatalogRefreshed();

            assertFalse(selectedWidgets.isEmpty());
            assertEquals(selectedWidgets, panel.widgets());
        } finally {
            first.closed();
            second.closed();
        }
    }

    private static final class TestRecipeDesigner extends RecipeDesignerScreen {
        private TestRecipeDesigner(StudioScreen host) {
            this(host, "recipe");
        }

        private TestRecipeDesigner(StudioScreen host, String id) {
            super(host, id, new JsonObject(), "server", null);
        }

        private String bindingMode() {
            return recipeBindingMode("conditionBinding", "", "conditions.predicate", "");
        }
    }

    private static final class TestStudio extends StudioScreen {
    }
}
