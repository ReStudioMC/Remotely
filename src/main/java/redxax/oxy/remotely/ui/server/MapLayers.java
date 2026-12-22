package redxax.oxy.remotely.ui.server;

import restudio.rebase.ui.worldmap.WorldMapFeatures;
import restudio.rescreen.ui.core.Widget;
import restudio.rescreen.ui.widgets.ContextMenuWidget;
import restudio.rescreen.util.IconCatalog;
import restudio.rescreen.util.Identifier;
import restudio.rescreen.ui.widgets.MenuPage;

import java.util.function.IntConsumer;

final class MapLayers {
    static void show(Widget anchor, WorldMapFeatures features) {
        show(anchor, features, false);
    }

    static void show(Widget anchor, WorldMapFeatures features, boolean following) {
        if (anchor.paintOwner() == null) return;
        var owner = anchor.paintOwner();
        ContextMenuWidget[] menu = new ContextMenuWidget[1];
        var actions = new ContextMenuWidget.Builder(owner)
                .onClose(() -> owner.remove(menu[0]))
                .addToggle("X-Ray", Identifier.icon(IconCatalog.Icon.XRAY), features.xray, value -> features.xray = value)
                .addToggle("X-Ray Outlines", features.xrayOutlines, value -> features.xrayOutlines = value)
                .addToggle("Realistic Lighting", features.realisticLighting, value -> features.realisticLighting = value)
                .addToggle("Live Block Updates", features.liveBlocks, value -> features.liveBlocks = value)
                .addToggle("Players", features.players, value -> features.players = value)
                .addToggle("Entities", features.entities, value -> features.entities = value)
                .addToggle("Furniture", features.objects, value -> features.objects = value)
                .addToggle("Particles", features.particles, value -> features.particles = value)
                .addToggle("Sounds", features.sounds, value -> features.sounds = value);
        if (following) actions.addToggle("Auto Slice", features.autoSlice, value -> features.autoSlice = value);
        menu[0] = actions
                .addSubmenu("Player Updates", page -> rates(page, features.movementTicks, value -> features.movementTicks = value), "How Often To Receive Player Movement")
                .addSubmenu("Entity Updates", page -> rates(page, features.entityTicks, value -> features.entityTicks = value), "How Often To Sample Nearby Entities")
                .build();
        owner.addDrawableChild(menu[0]);
        menu[0].show(anchor.getX(), anchor.getY() + anchor.getHeight());
    }

    private static void rates(MenuPage page, int current, IntConsumer changed) {
        for (int ticks : new int[]{1, 2, 4, 10, 20}) {
            String label = ticks == 1 ? "Every Tick" : "Every " + ticks + " Ticks";
            Runnable select = () -> changed.accept(ticks);
            if (ticks == current) page.addIconItem(label, "checkmark.png", select, "Current Rate");
            else page.addItem(label, select, "Request Updates " + label);
        }
    }
}
