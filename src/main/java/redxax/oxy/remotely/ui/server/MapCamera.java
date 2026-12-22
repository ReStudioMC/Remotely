package redxax.oxy.remotely.ui.server;

import redxax.oxy.remotely.ui.widgets.management.PlayerManagerController;
import redxax.oxy.remotely.ui.widgets.management.PlayerWorldView;
import restudio.rebase.minecraft.MinecraftPlayerLocation;
import restudio.rebase.ui.worldmap.WorldMapViewport;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.render.FrameSchedule;
import restudio.rescreen.theme.ThemeManager;
import restudio.rescreen.ui.widgets.IconButton;

import java.util.List;
import java.util.function.Supplier;

final class MapCamera {
    private final Supplier<WorldMapViewport> viewport;
    private final boolean compact;
    private final IconButton perspective;
    private final IconButton sound, control;
    final List<IconButton> buttons;

    MapCamera(Supplier<WorldMapViewport> viewport, boolean compact) {
        this.viewport = viewport;
        this.compact = compact;
        perspective = button("person.png", "First Person", "Switch To First Person", () -> {
            if (view() != null) view().togglePerspective();
            FrameSchedule.request();
        });
        perspective.setOnRightClick(event -> {
            var view = view();
            if (view != null) view.viewOptions(event);
        });
        sound = button("audio.png", "Sound", "Play World Sounds", () -> {
            if (!active()) return;
            var features = viewport.get().features();
            features.sounds = !features.sounds;
            FrameSchedule.request();
        });
        control = button("brain.png", "Control", "Control Player", () -> {
            var view = view();
            if (view != null) view.controlPlayer();
        });
        buttons = List.of(control, perspective, sound, button("goback.png", "Map", "Return To Map", this::stop));
    }

    private IconButton button(String icon, String label, String hint, Runnable clicked) {
        return new IconButton.Builder().imagePath(icon).label(compact ? "" : label).autoWidthOnTextChange(!compact)
                .size(18, 18).hint(hint).onClick(clicked).build();
    }

    private PlayerWorldView view() {
        var current = viewport.get();
        return current != null && current.camera() instanceof PlayerWorldView view ? view : null;
    }

    boolean active() { return view() != null; }

    void open(MinecraftPlayerLocation target, PlayerManagerController controller, Screen owner) {
        var current = viewport.get();
        if (current == null || !target.online() || controller == null || !WorldHistoryNavigation.playerAccess(controller.getInstance())) return;
        var camera = new PlayerWorldView(target, controller, owner, current.features());
        camera.toolbar(control, sound);
        current.camera(camera);
        update();
    }

    void stop() {
        var current = viewport.get();
        if (current != null) current.camera(null);
    }

    void update() {
        var view = view();
        if (view == null) return;
        boolean eyes = view.firstPerson();
        boolean controlling = view.controlling();
        String reason = view.controlReason();
        control.setActive(controlling || reason.isEmpty());
        boolean touch = ScreenManager.getInstance().inputState().touchControls();
        if (controlling) control.setHint(touch ? "Release Control" : "Release Control (Esc)");
        else control.setHint(!reason.isEmpty() ? reason : touch
                ? "Control Player\nDrag Left Side To Move  ·  Drag Right Side To Look"
                : "Control Player In First Person\nWASD To Move  ·  E For Inventory  ·  Esc To Release");
        control.setAccent(controlling ? ThemeManager.getAccent("danger") : ThemeManager.getDefaultAccent());
        boolean audible = view.soundsSupported();
        boolean sounds = audible && viewport.get().features().sounds;
        sound.setActive(audible);
        view.sounds(sounds);
        perspective.setActive(!controlling && view.firstPersonSupported());
        perspective.setHint((eyes ? "Switch To Third Person" : "Switch To First Person") + "\nRight Click For View Options");
        sound.setHint(!audible ? "World Sounds Unavailable" : sounds ? "Mute World Sounds" : "Play World Sounds");
        sound.setAccent(sounds ? ThemeManager.getAccent("calm") : ThemeManager.getDefaultAccent());
        if (!compact) {
            control.setMessage(controlling ? "Release" : "Control");
            perspective.setMessage(eyes ? "Third Person" : "First Person");
            sound.setMessage(sounds ? "Mute" : "Sound");
        }
    }
}
