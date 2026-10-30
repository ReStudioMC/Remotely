package redxax.oxy.remotely.flow.ui;

import org.junit.jupiter.api.Test;
import redxax.oxy.remotely.flow.data.FlowGraph;
import redxax.oxy.remotely.flow.ui.studio.StudioViewportState;
import restudio.rescreen.theme.ThemeManager;
import restudio.rescreen.ui.core.Screen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GraphEditorViewportLifecycleStaticTest {
    @Test
    void aReplacementEditorRetainsTheDocumentCameraAndANewDocumentStartsUnfitted() {
        ThemeManager.initBrowserDefaults();
        StudioViewportState.DocumentId identity = new StudioViewportState.DocumentId("server", "custom_content", "item");
        StudioViewportState viewport = new StudioViewportState();
        GraphEditorScreen first = new GraphEditorScreen(new FlowGraph(), "server", new Screen());
        GraphEditorScreen replacement = new GraphEditorScreen(new FlowGraph(), "server", new Screen());
        try {
            first.bindStudioViewport(identity, viewport);
            assertFalse(viewport.initialFitComplete());
            first.setZoomLevel(2F / 3F);
            first.setPan(40F, -25F);
            first.retainStudioViewport();
            first.removed();

            replacement.bindStudioViewport(identity, viewport);
            replacement.retainStudioViewport();
            assertEquals(identity, viewport.document());
            assertTrue(viewport.initialFitComplete());
            assertEquals(2F / 3F, viewport.targetZoomLevel);
            assertEquals(40F, viewport.targetPanX);
            assertEquals(-25F, viewport.targetPanY);

            StudioViewportState reopened = new StudioViewportState();
            replacement.bindStudioViewport(identity, reopened);
            assertFalse(reopened.initialFitComplete());
        } finally {
            first.removed();
            replacement.removed();
        }
    }
}
