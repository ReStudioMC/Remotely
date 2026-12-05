package redxax.oxy.remotely.servercontroller.sunscreen;

import me.combimagnetron.shaded.packetevents.api.util.Vector3d;
import me.combimagnetron.shaded.packetevents.api.wrapper.PacketWrapper;
import me.combimagnetron.sunscreen.neo.ActiveMenu;
import me.combimagnetron.sunscreen.protocol.carrier.SignalCarrier;
import me.combimagnetron.sunscreen.user.SunscreenUser;

final class MenuPointer implements AutoCloseable {
    private final SunscreenUser<?> user;
    private final SignalCarrier horizontal;
    private final SignalCarrier vertical;
    private final SignalCarrier editor;
    private boolean editing;
    private int width;
    private int height;

    MenuPointer(ActiveMenu menu) {
        user = menu.user();
        var viewport = user.screenInfo().viewport().currentView();
        width = viewport.x();
        height = viewport.y();
        horizontal = SignalCarrier.carrier("outline/descriptor", 0xf40000 | width);
        vertical = SignalCarrier.carrier("outline/descriptor", 0xf30000 | height);
        editor = SignalCarrier.carrier("outline/descriptor", 0xf20000);
        var eye = user.eyeLocation();
        var anchor = new Vector3d(eye.x(), eye.y(), eye.z());
        try {
            horizontal.spawn(anchor).forEach(this::send);
            vertical.spawn(anchor).forEach(this::send);
            editor.spawn(anchor).forEach(this::send);
        } catch (RuntimeException | LinkageError failure) {
            close();
            throw failure;
        }
    }

    void update(boolean editing) {
        if (this.editing != editing) {
            this.editing = editing;
            send(editor.color(editing ? 0xf20001 : 0xf20000));
        }
        var viewport = user.screenInfo().viewport().currentView();
        if (width != viewport.x()) {
            width = viewport.x();
            send(horizontal.color(0xf40000 | width));
        }
        if (height != viewport.y()) {
            height = viewport.y();
            send(vertical.color(0xf30000 | height));
        }
    }

    private void send(Object packet) {
        user.connection().send((PacketWrapper<?>) packet);
    }

    @Override public void close() {
        send(horizontal.remove());
        send(vertical.remove());
        send(editor.remove());
    }
}
