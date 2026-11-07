package redxax.oxy.remotely.flow.ui;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import redxax.oxy.remotely.test.TestDrawContext;
import restudio.rebase.ui.widgets.MinecraftViewportWidget;
import restudio.rescreen.platform.input.ReKey;
import restudio.rescreen.platform.input.ReKeyEvent;
import restudio.rescreen.platform.input.ReKeyLocation;
import restudio.rescreen.platform.input.ReModifierState;
import restudio.rescreen.theme.ThemeManager;
import restudio.rescreen.ui.core.Widget;
import restudio.resync.hologram.HologramDefinition;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FocusedJsonResourceDesignerScreenTest {
    @Test
    void resourceLinesHandleMinecraftTextAndUnicodeLineBreaks() {
        String value = "First\r\nSecond\nThird\u2028Fourth\r";

        assertArrayEquals(new String[]{"First", "Second", "Third", "Fourth", ""},
            FocusedJsonResourceDesignerScreen.splitResourceLines(value));
        assertEquals(5, FocusedJsonResourceDesignerScreen.resourceLineCount(value));
        assertEquals("First", FocusedJsonResourceDesignerScreen.firstResourceLine(value));
        assertArrayEquals(new String[]{""}, FocusedJsonResourceDesignerScreen.splitResourceLines(null));
    }

    @Test
    void hologramPlaybackAdvancesWithoutPublishingUnchangedControls() throws Exception {
        ThemeManager.initBrowserDefaults();
        HologramDesignerScreen designer = new HologramDesignerScreen(null, "shared", HologramDefinition.defaults("shared"), "", null);
        try {
            designer.resize(800, 600);
            designer.init();
            TestDrawContext context = new TestDrawContext();
            designer.render(context, 0, 0, 0);
            Widget timeline = designer.collaborationContainers().get("hologram:timeline");
            timeline.setFocused(true);
            assertTrue(timeline.keyPressed(new ReKeyEvent(designer, timeline, System.nanoTime(), ReModifierState.none(),
                ReKeyEvent.Action.PRESSED, ReKey.SPACE, 0, 0, ReKeyLocation.STANDARD, false)));
            designer.render(context, 0, 0, 0);
            JsonObject shared = designer.collaborationParticipantState().deepCopy();
            assertTrue(shared.get("playing").getAsBoolean());
            MinecraftViewportWidget viewport = (MinecraftViewportWidget) designer.collaborationContainers().get("hologram:viewport");
            double tick = viewport.scene().time();

            Thread.sleep(70);
            designer.render(context, 0, 0, 0);

            assertTrue(viewport.scene().time() > tick);
            assertEquals(shared, designer.collaborationParticipantState());
        } finally {
            designer.removed();
        }
    }
}
