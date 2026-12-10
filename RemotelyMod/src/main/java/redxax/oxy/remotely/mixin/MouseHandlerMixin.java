package redxax.oxy.remotely.mixin;

import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.Minecraft;
import net.minecraft.client.MouseHandler;
//#if MC >= 26.1
import net.minecraft.client.input.MouseButtonInfo;
//#endif
//#if MC >= 1.21.10 && MC < 26.1
//$$ import net.minecraft.client.input.MouseButtonInfo;
//#endif
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import redxax.oxy.remotely.host.MinecraftMouseInput;
import redxax.oxy.remotely.rematrix.mc.RematrixScale;
import redxax.oxy.remotely.rematrix.mc.RematrixScreen;
import redxax.oxy.remotely.util.InitializationManager;
import restudio.rescreen.platform.input.ReInputEventFactory;
import restudio.rescreen.platform.input.ReMouseEvent;
import restudio.rescreen.ui.core.ScreenManager;

@Mixin(value = MouseHandler.class)
public class MouseHandlerMixin {

    @Shadow
    private double xpos;

    @Shadow
    private double ypos;

    @Unique
    private int remotely$pinnedActiveButton = -1;

    @Unique
    private double remotely$lastMouseX;

    @Unique
    private double remotely$lastMouseY;

    @Unique
    private boolean remotely$hasLastMouse;

    //#if MC >= 26.1
    @Inject(method = "onButton", at = @At("HEAD"), cancellable = true)
    private void buttonPinnedInGame(long window, MouseButtonInfo buttonInfo, int action, CallbackInfo ci) {
        if (remotely$handlePinnedButton(buttonInfo.button(), action)) {
            ci.cancel();
        }
    }

    @Inject(method = "onScroll", at = @At("HEAD"), cancellable = true)
    private void scrollPinnedInGame(long window, double horizontalAmount, double verticalAmount, CallbackInfo ci) {
        if (remotely$handlePinnedScroll(horizontalAmount, verticalAmount)) {
            ci.cancel();
        }
    }

    @Inject(method = "onMove", at = @At("HEAD"), cancellable = true)
    //#if MC >= 26.3
    private void dragPinnedInGame(long window, double x, double y, double deltaX, double deltaY, CallbackInfo ci) {
        if (remotely$handlePinnedDrag(x, y, deltaX, deltaY)) {
    //#else
    //$$ private void dragPinnedInGame(long window, double x, double y, CallbackInfo ci) {
    //$$     if (remotely$handlePinnedDrag(x, y)) {
    //#endif
            ci.cancel();
        }
    }
    //#elseif MC >= 1.21.10
    //$$ @Inject(method = "onButton", at = @At("HEAD"), cancellable = true)
    //$$ private void buttonPinnedInGame(long window, MouseButtonInfo buttonInfo, int action, CallbackInfo ci) {
    //$$     if (remotely$handlePinnedButton(buttonInfo.button(), action)) {
    //$$         ci.cancel();
    //$$     }
    //$$ }
    //$$
    //$$ @Inject(method = "onScroll", at = @At("HEAD"), cancellable = true)
    //$$ private void scrollPinnedInGame(long window, double horizontalAmount, double verticalAmount, CallbackInfo ci) {
    //$$     if (remotely$handlePinnedScroll(horizontalAmount, verticalAmount)) {
    //$$         ci.cancel();
    //$$     }
    //$$ }
    //$$
    //$$ @Inject(method = "onMove", at = @At("HEAD"), cancellable = true)
    //$$ private void dragPinnedInGame(long window, double x, double y, CallbackInfo ci) {
    //$$     if (remotely$handlePinnedDrag(x, y)) {
    //$$         ci.cancel();
    //$$     }
    //$$ }
    //#else
    //$$ @Inject(method = "onPress", at = @At("HEAD"), cancellable = true)
    //$$ private void buttonPinnedInGame(long window, int button, int action, int modifiers, CallbackInfo ci) {
    //$$     if (remotely$handlePinnedButton(button, action)) {
    //$$         ci.cancel();
    //$$     }
    //$$ }
    //$$
    //$$ @Inject(method = "onScroll", at = @At("HEAD"), cancellable = true)
    //$$ private void scrollPinnedInGame(long window, double horizontalAmount, double verticalAmount, CallbackInfo ci) {
    //$$     if (remotely$handlePinnedScroll(horizontalAmount, verticalAmount)) {
    //$$         ci.cancel();
    //$$     }
    //$$ }
    //$$
    //$$ @Inject(method = "onMove", at = @At("HEAD"), cancellable = true)
    //$$ private void dragPinnedInGame(long window, double x, double y, CallbackInfo ci) {
    //$$     if (remotely$handlePinnedDrag(x, y)) {
    //$$         ci.cancel();
    //$$     }
    //$$ }
    //#endif

    @Unique
    private boolean remotely$handlePinnedButton(int button, int action) {
        if (!remotely$routesPinnedPointer()) return false;
        Minecraft minecraft = Minecraft.getInstance();
        RematrixScale.ensureConfigured(minecraft);
        var window = minecraft.getWindow();
        double x = RematrixScale.pointerX(window, xpos);
        double y = RematrixScale.pointerY(window, ypos);
        remotely$rememberMouse(xpos, ypos);
        ScreenManager manager = ScreenManager.getInstance();
        if (action == InputConstants.PRESS) {
            if (manager.mouseClickedPinnedInGame(ReInputEventFactory.mouseEvent(this, manager.getDesktopWindowsOverlay(), ReMouseEvent.Action.PRESSED, x, y, MinecraftMouseInput.button(button), manager.inputState().modifiers(), 0, 0))) {
                remotely$pinnedActiveButton = button;
                return true;
            }
            return false;
        }
        if (action == InputConstants.RELEASE) {
            boolean handled = manager.mouseReleasedPinnedInGame(ReInputEventFactory.mouseEvent(this, manager.getDesktopWindowsOverlay(), ReMouseEvent.Action.RELEASED, x, y, MinecraftMouseInput.button(button), manager.inputState().modifiers(), 0, 0));
            if (button == remotely$pinnedActiveButton) {
                remotely$pinnedActiveButton = -1;
            }
            return handled;
        }
        return false;
    }

    @Unique
    private boolean remotely$handlePinnedScroll(double horizontalAmount, double verticalAmount) {
        if (!remotely$routesPinnedPointer()) return false;
        Minecraft minecraft = Minecraft.getInstance();
        RematrixScale.ensureConfigured(minecraft);
        var window = minecraft.getWindow();
        double x = RematrixScale.pointerX(window, xpos);
        double y = RematrixScale.pointerY(window, ypos);
        ScreenManager manager = ScreenManager.getInstance();
        return manager.mouseScrolledPinnedInGame(ReInputEventFactory.scrollEvent(this, manager.getDesktopWindowsOverlay(), x, y, horizontalAmount, verticalAmount, manager.inputState().modifiers()));
    }

    @Unique
    private boolean remotely$handlePinnedDrag(double x, double y) {
        double dx = remotely$hasLastMouse ? x - remotely$lastMouseX : 0.0;
        double dy = remotely$hasLastMouse ? y - remotely$lastMouseY : 0.0;
        return remotely$handlePinnedDrag(x, y, dx, dy);
    }

    @Unique
    private boolean remotely$handlePinnedDrag(double x, double y, double dx, double dy) {
        if (!remotely$routesPinnedPointer()) return false;
        remotely$rememberMouse(x, y);
        if (remotely$pinnedActiveButton < 0) return false;
        Minecraft minecraft = Minecraft.getInstance();
        RematrixScale.ensureConfigured(minecraft);
        var window = minecraft.getWindow();
        double pointerX = RematrixScale.pointerX(window, x);
        double pointerY = RematrixScale.pointerY(window, y);
        double deltaX = pointerX - RematrixScale.pointerX(window, x - dx);
        double deltaY = pointerY - RematrixScale.pointerY(window, y - dy);
        ScreenManager manager = ScreenManager.getInstance();
        boolean handled = manager.mouseDraggedPinnedInGame(ReInputEventFactory.mouseEvent(this, manager.getDesktopWindowsOverlay(), ReMouseEvent.Action.DRAGGED, pointerX, pointerY, MinecraftMouseInput.button(remotely$pinnedActiveButton), manager.inputState().modifiers(), deltaX, deltaY));
        if (handled) {
            xpos = x;
            ypos = y;
        }
        return handled;
    }

    @Unique
    private boolean remotely$routesPinnedPointer() {
        if (!InitializationManager.isReady()) return false;
        Minecraft minecraft = Minecraft.getInstance();
        //#if MC >= 26.2
        if (!(minecraft.gui.screen() instanceof RematrixScreen)) return true;
        //#else
        //$$ if (!(minecraft.screen instanceof RematrixScreen)) return true;
        //#endif
        remotely$pinnedActiveButton = -1;
        remotely$hasLastMouse = false;
        return false;
    }

    @Unique
    private void remotely$rememberMouse(double x, double y) {
        remotely$lastMouseX = x;
        remotely$lastMouseY = y;
        remotely$hasLastMouse = true;
    }
}
