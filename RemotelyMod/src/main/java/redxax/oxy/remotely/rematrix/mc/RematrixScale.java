package redxax.oxy.remotely.rematrix.mc;

import com.mojang.blaze3d.platform.Window;
import net.minecraft.client.Minecraft;
//#if MC >= 1.21.6
import net.minecraft.client.MouseHandler;
//#endif
import restudio.rescreen.config.Config;
import restudio.rescreen.ui.core.ScreenManager;

public final class RematrixScale {
    private static boolean initialized;

    private RematrixScale() {
    }

    public static void updateViewport(ScreenManager manager, Window window) {
        manager.updateDimensions(viewportWidth(window), viewportHeight(window));
    }

    static int viewportWidth(Window window) {
        return Math.min(window.getWidth(), (int) (window.getGuiScaledWidth() * window.getGuiScale()));
    }

    static int viewportHeight(Window window) {
        return Math.min(window.getHeight(), (int) (window.getGuiScaledHeight() * window.getGuiScale()));
    }

    public static double pointerX(Window window, double x) {
        //#if MC >= 1.21.6
        return MouseHandler.getScaledXPos(window, x) * window.getGuiScale();
        //#else
        //$$ return x;
        //#endif
    }

    public static double pointerY(Window window, double y) {
        //#if MC >= 1.21.6
        return MouseHandler.getScaledYPos(window, y) * window.getGuiScale();
        //#else
        //$$ return y;
        //#endif
    }

    //#if MC >= 1.21.6
    public static double pointerX(Minecraft minecraft) {
        Window window = minecraft.getWindow();
        return minecraft.mouseHandler.getScaledXPos(window) * window.getGuiScale();
    }

    public static double pointerY(Minecraft minecraft) {
        Window window = minecraft.getWindow();
        return minecraft.mouseHandler.getScaledYPos(window) * window.getGuiScale();
    }
    //#endif

    public static void ensureConfigured(Minecraft minecraft) {
        if (initialized) {
            return;
        }
        float scale = Config.configManager != null
            ? Config.configManager.getGuiScale()
            : (float) minecraft.getWindow().getGuiScale();
        ScreenManager.getInstance().setGuiScale(scale);
        Config.animScaleFactor = scale;
        Config.targetScaleFactor = scale;
        initialized = Config.configManager != null;
    }

    public static double managerInputScale(Minecraft minecraft) {
        ensureConfigured(minecraft);
        return minecraft.getWindow().getGuiScale();
    }

    public static double renderInputScale(Minecraft minecraft) {
        ensureConfigured(minecraft);
        double mcScale = minecraft.getWindow().getGuiScale();
        float reScale = ScreenManager.getInstance().getGuiScale();
        if (reScale == 0) {
            return 1.0;
        }
        return mcScale / reScale;
    }
}
