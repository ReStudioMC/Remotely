package redxax.oxy.remotely.servercontroller.sunscreen;

import me.combimagnetron.passport.util.math.Vec2f;
import me.combimagnetron.passport.util.math.Vec2i;
import me.combimagnetron.shaded.packetevents.api.util.Vector3d;
import me.combimagnetron.sunscreen.neo.input.InputHandler;
import me.combimagnetron.sunscreen.neo.render.ScreenInfo;
import me.combimagnetron.sunscreen.user.SunscreenUser;
import redxax.oxy.remotely.servercontroller.bukkit.BukkitOwnerMenu;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.List;

final class ClientMenuApi {
    private static final MethodHandle INLINE_TEXT = inlineText();

    static void require(ClassLoader loader) {
        try {
            var lookup = MethodHandles.publicLookup();
            Class<?> menu = loader.loadClass("me.combimagnetron.sunscreen.neo.ClientActiveMenu");
            lookup.findStatic(menu, "menu", MethodType.methodType(menu, SunscreenUser.class, Runnable.class));
            lookup.findVirtual(menu, "effect", MethodType.methodType(menu, String.class));
            lookup.findVirtual(menu, "open", MethodType.methodType(void.class));
            Class<?> cursor = loader.loadClass("me.combimagnetron.sunscreen.neo.cursor.CursorType");
            lookup.findVirtual(cursor, "position", MethodType.methodType(Vec2i.class, float.class, float.class, ScreenInfo.class, Vec2f.class));
            Class<?> signal = loader.loadClass("me.combimagnetron.sunscreen.protocol.carrier.SignalCarrier");
            lookup.findStatic(signal, "carrier", MethodType.methodType(signal, String.class, int.class));
            lookup.findVirtual(signal, "spawn", MethodType.methodType(List.class, Vector3d.class));
            lookup.findVirtual(signal, "color", MethodType.methodType(Object.class, int.class));
            lookup.findVirtual(signal, "remove", MethodType.methodType(Object.class));
        } catch (ReflectiveOperationException | LinkageError incompatible) {
            throw new BukkitOwnerMenu.Incompatible("Install Sunscreen d78acfe Or Later With Its Matching Base Pack, Then Restart The Server. Remotely Requires Named Menu Effects And Signal Carriers.", incompatible);
        }
    }

    static void editText(InputHandler handler, String value) {
        if (INLINE_TEXT == null) {
            handler.editText(value);
            return;
        }
        try {
            INLINE_TEXT.invokeExact(handler, value, true);
        } catch (RuntimeException | Error failure) {
            throw failure;
        } catch (Throwable failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static MethodHandle inlineText() {
        try {
            return MethodHandles.publicLookup().findVirtual(InputHandler.class, "editText", MethodType.methodType(void.class, String.class, boolean.class));
        } catch (NoSuchMethodException unavailable) {
            return null;
        } catch (IllegalAccessException failure) {
            throw new IllegalStateException(failure);
        }
    }
}
