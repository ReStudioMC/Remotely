package redxax.oxy.remotely.flow.ui;

public interface MinecraftPreviewBackground {
    enum Kind { ADVANCEMENTS, CONTAINER, DIALOG, HUD }

    Kind minecraftPreviewBackground();
}
