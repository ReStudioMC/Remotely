package redxax.oxy.remotely.worldgen.ui;

import redxax.oxy.remotely.flow.ui.studio.StudioPanel;
import redxax.oxy.remotely.flow.ui.studio.ReSyncStudioPanelState;
import redxax.oxy.remotely.worldgen.data.WorldGenStage;
import restudio.rescreen.theme.Accent;
import restudio.rescreen.theme.ThemeManager;
import restudio.rescreen.ui.rescreen.PanelContent.Category;
import restudio.rescreen.ui.rescreen.PanelContent.Entry;
import restudio.rescreen.ui.widgets.AnimatedButton;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

public final class WorldGenNavigationPanel {
    private final WorldGenEditorScreen screen;
    private final StudioPanel panel;
    private final Map<WorldGenStage, AnimatedButton> stages = new EnumMap<>(WorldGenStage.class);
    private final int[] nodeCounts = new int[WorldGenStage.values().length];
    private String projectId;
    private String generationMode;
    private WorldGenStage selectedStage;

    public WorldGenNavigationPanel(WorldGenEditorScreen screen) {
        this.screen = screen;
        panel = new StudioPanel(screen, "worldgen_navigation")
            .right()
            .show();
        panel.sidePanel()
            .minWidth(260)
            .maxWidth(380)
            .widthAtMinimum();
        panel.layout();
        AnimatedButton projects = action("Open Projects", "Browse World Generation Projects", screen::showProjectPopup,
            ThemeManager.getDefaultAccent(), "project");
        AnimatedButton settings = action("World Settings", "Configure The Terrain Preset, Content, And Version", screen::showSettingsPopup,
            ThemeManager.getDefaultAccent(), "settings");
        List<Entry> design = new ArrayList<>();
        for (WorldGenStage stage : WorldGenStage.values()) {
            AnimatedButton button = stageButton(stage);
            stages.put(stage, button);
            nodeCounts[stage.ordinal()] = -1;
            design.add(new Entry(button));
        }
        AnimatedButton preview = action("Preview World", "Generate A Temporary World From This Project", screen::showPreviewPopup,
            ThemeManager.getDefaultAccent(), "preview");
        AnimatedButton stop = action("Stop Preview", "Close The Temporary Preview World", screen::stopPreview,
            ThemeManager.getAccent("danger"), "stop-preview");
        panel.setContent(List.of(
            new Category("Project", List.of(new Entry(projects), new Entry(settings))),
            new Category("Design", design, true),
            new Category("Preview", List.of(new Entry(preview), new Entry(stop)))
        ));
        refresh();
    }

    public int layoutWidth() {
        return panel.sidePanel().layoutWidth(8);
    }

    StudioPanel panel() {
        return panel;
    }

    public void refresh() {
        String currentProject = screen.projectId();
        String currentMode = screen.generationMode();
        boolean modeChanged = !Objects.equals(generationMode, currentMode);
        if (!Objects.equals(projectId, currentProject)) {
            projectId = currentProject;
            screen.titleNavigation(panel, projectId);
        }
        generationMode = currentMode;
        WorldGenStage currentStage = screen.activeStage();
        for (Map.Entry<WorldGenStage, AnimatedButton> entry : stages.entrySet()) {
            WorldGenStage stage = entry.getKey();
            AnimatedButton button = entry.getValue();
            if (modeChanged) {
                button.setHint(screen.stageDescription(stage));
            }
            int count = screen.stageNodeCount(stage);
            if (nodeCounts[stage.ordinal()] != count) {
                nodeCounts[stage.ordinal()] = count;
                button.setText(stage.displayName() + " · " + count + (count == 1 ? " Node" : " Nodes"));
            }
            if (selectedStage != currentStage && (stage == selectedStage || stage == currentStage)) {
                button.setSelected(stage == currentStage);
            }
        }
        selectedStage = currentStage;
    }

    private AnimatedButton action(String label, String hint, Runnable action, Accent accent, String key) {
        AnimatedButton button = new AnimatedButton.Builder()
            .label(label)
            .size(panel.rowWidth(), 18)
            .centered(false)
            .hint(hint)
            .accentType(accent)
            .entranceAnimation(false)
            .onClick(action)
            .build();
        ReSyncStudioPanelState.identify(button, "worldgen-navigation:" + key);
        return button;
    }

    private AnimatedButton stageButton(WorldGenStage stage) {
        AnimatedButton button = new AnimatedButton.Builder()
            .label(stage.displayName())
            .size(panel.rowWidth(), 18)
            .centered(false)
            .accentType(ThemeManager.getDefaultAccent())
            .setSelectable(true)
            .entranceAnimation(false)
            .onClick(() -> screen.switchStage(stage))
            .build();
        ReSyncStudioPanelState.identify(button, "worldgen-stage:" + stage.name().toLowerCase(Locale.ROOT));
        return button;
    }
}
