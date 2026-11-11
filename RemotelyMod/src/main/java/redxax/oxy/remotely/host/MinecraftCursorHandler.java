package redxax.oxy.remotely.host;

import net.minecraft.client.Minecraft;
//#if MC >= 26.3
import org.lwjgl.sdl.SDLMouse;
//#else
//$$ import org.lwjgl.glfw.GLFW;
//#endif
import restudio.rescreen.platform.CursorHandler;
import restudio.rescreen.platform.input.ReMouseButton;

import java.util.EnumMap;
import java.util.Map;

public final class MinecraftCursorHandler implements CursorHandler {
    private final Minecraft minecraft;
    private final Map<NativeShape, Long> cursors = new EnumMap<>(NativeShape.class);
    private NativeShape shape = NativeShape.DEFAULT;

    public MinecraftCursorHandler(Minecraft minecraft) {
        this.minecraft = minecraft;
    }

    @Override
    public boolean windowActive() {
        //#if MC >= 26.3
        return windowHandle() != 0 && !minecraft.getWindow().isIconified() && minecraft.getWindow().isFocused();
        //#else
        //$$ long window = windowHandle();
        //$$ return window != 0
        //$$     && GLFW.glfwGetWindowAttrib(window, GLFW.GLFW_ICONIFIED) != GLFW.GLFW_TRUE
        //$$     && GLFW.glfwGetWindowAttrib(window, GLFW.GLFW_FOCUSED) != GLFW.GLFW_FALSE;
        //#endif
    }

    @Override
    public boolean pointerAvailable() {
        return windowActive() && !minecraft.mouseHandler.isMouseGrabbed();
    }

    @Override
    public boolean isButtonDown(ReMouseButton button) {
        //#if MC >= 26.3
        int mask = switch (button) {
            case LEFT -> SDLMouse.SDL_BUTTON_LMASK;
            case RIGHT -> SDLMouse.SDL_BUTTON_RMASK;
            case MIDDLE -> SDLMouse.SDL_BUTTON_MMASK;
            case BACK -> SDLMouse.SDL_BUTTON_X1MASK;
            case FORWARD -> SDLMouse.SDL_BUTTON_X2MASK;
            default -> 0;
        };
        return mask != 0 && (SDLMouse.SDL_GetMouseState(null, null) & mask) != 0;
        //#else
        //$$ int nativeButton = switch (button) {
        //$$     case LEFT -> GLFW.GLFW_MOUSE_BUTTON_LEFT;
        //$$     case RIGHT -> GLFW.GLFW_MOUSE_BUTTON_RIGHT;
        //$$     case MIDDLE -> GLFW.GLFW_MOUSE_BUTTON_MIDDLE;
        //$$     case BACK -> GLFW.GLFW_MOUSE_BUTTON_4;
        //$$     case FORWARD -> GLFW.GLFW_MOUSE_BUTTON_5;
        //$$     default -> -1;
        //$$ };
        //$$ return nativeButton >= 0 && GLFW.glfwGetMouseButton(windowHandle(), nativeButton) == GLFW.GLFW_PRESS;
        //#endif
    }

    @Override
    public void hideNativeCursor() {
        //#if MC >= 26.3
        if (windowHandle() != 0 && SDLMouse.SDL_CursorVisible()) {
            SDLMouse.SDL_HideCursor();
        }
        //#else
        //$$ long window = windowHandle();
        //$$ if (window != 0 && GLFW.glfwGetInputMode(window, GLFW.GLFW_CURSOR) != GLFW.GLFW_CURSOR_HIDDEN) {
        //$$     GLFW.glfwSetInputMode(window, GLFW.GLFW_CURSOR, GLFW.GLFW_CURSOR_HIDDEN);
        //$$ }
        //#endif
    }

    @Override
    public boolean isNativeCursorHidden() {
        //#if MC >= 26.3
        return windowHandle() != 0 && !SDLMouse.SDL_CursorVisible();
        //#else
        //$$ long window = windowHandle();
        //$$ return window != 0 && GLFW.glfwGetInputMode(window, GLFW.GLFW_CURSOR) == GLFW.GLFW_CURSOR_HIDDEN;
        //#endif
    }

    @Override
    public void showNativeCursor() {
        //#if MC >= 26.3
        if (windowHandle() != 0 && !SDLMouse.SDL_CursorVisible()) {
            SDLMouse.SDL_ShowCursor();
        }
        //#else
        //$$ long window = windowHandle();
        //$$ if (window != 0 && GLFW.glfwGetInputMode(window, GLFW.GLFW_CURSOR) == GLFW.GLFW_CURSOR_HIDDEN) {
        //$$     GLFW.glfwSetInputMode(window, GLFW.GLFW_CURSOR, GLFW.GLFW_CURSOR_NORMAL);
        //$$ }
        //#endif
    }

    @Override
    public void setNativeShape(NativeShape value) {
        NativeShape next = value != null ? value : NativeShape.DEFAULT;
        if (shape == next || windowHandle() == 0) return;
        long cursor = next == NativeShape.DEFAULT ? 0L : cursors.computeIfAbsent(next, this::createCursor);
        //#if MC >= 26.3
        SDLMouse.SDL_SetCursor(cursor != 0L ? cursor : SDLMouse.SDL_GetDefaultCursor());
        //#else
        //$$ GLFW.glfwSetCursor(windowHandle(), cursor);
        //#endif
        shape = next;
    }

    private long createCursor(NativeShape shape) {
        //#if MC >= 26.3
        int nativeShape = switch (shape) {
            case RESIZE_HORIZONTAL, SCROLL_HORIZONTAL -> SDLMouse.SDL_SYSTEM_CURSOR_EW_RESIZE;
            case RESIZE_VERTICAL, SCROLL_VERTICAL -> SDLMouse.SDL_SYSTEM_CURSOR_NS_RESIZE;
            case RESIZE_CORNER_ASCENDING -> SDLMouse.SDL_SYSTEM_CURSOR_NESW_RESIZE;
            case RESIZE_CORNER_DESCENDING -> SDLMouse.SDL_SYSTEM_CURSOR_NWSE_RESIZE;
            case SCROLL_ALL -> SDLMouse.SDL_SYSTEM_CURSOR_MOVE;
            case SCROLL_UP -> SDLMouse.SDL_SYSTEM_CURSOR_N_RESIZE;
            case SCROLL_DOWN -> SDLMouse.SDL_SYSTEM_CURSOR_S_RESIZE;
            case SCROLL_LEFT -> SDLMouse.SDL_SYSTEM_CURSOR_W_RESIZE;
            case SCROLL_RIGHT -> SDLMouse.SDL_SYSTEM_CURSOR_E_RESIZE;
            case SCROLL_UP_LEFT -> SDLMouse.SDL_SYSTEM_CURSOR_NW_RESIZE;
            case SCROLL_UP_RIGHT -> SDLMouse.SDL_SYSTEM_CURSOR_NE_RESIZE;
            case SCROLL_DOWN_LEFT -> SDLMouse.SDL_SYSTEM_CURSOR_SW_RESIZE;
            case SCROLL_DOWN_RIGHT -> SDLMouse.SDL_SYSTEM_CURSOR_SE_RESIZE;
            default -> SDLMouse.SDL_SYSTEM_CURSOR_DEFAULT;
        };
        return SDLMouse.SDL_CreateSystemCursor(nativeShape);
        //#else
        //$$ int nativeShape = switch (shape) {
        //$$     case RESIZE_HORIZONTAL, SCROLL_HORIZONTAL, SCROLL_LEFT, SCROLL_RIGHT -> GLFW.GLFW_HRESIZE_CURSOR;
        //$$     case RESIZE_VERTICAL, SCROLL_VERTICAL, SCROLL_UP, SCROLL_DOWN -> GLFW.GLFW_VRESIZE_CURSOR;
        //$$     default -> GLFW.GLFW_CROSSHAIR_CURSOR;
        //$$ };
        //$$ return GLFW.glfwCreateStandardCursor(nativeShape);
        //#endif
    }

    private long windowHandle() {
        //#if NEOFORGE && MC < 1.21.10
        //$$ return minecraft.getWindow().getWindow();
        //#elseif MC >= 1.21.6 || MC >= 26.1
        return minecraft.getWindow().handle();
        //#else
        //$$ return minecraft.getWindow().getWindow();
        //#endif
    }
}
