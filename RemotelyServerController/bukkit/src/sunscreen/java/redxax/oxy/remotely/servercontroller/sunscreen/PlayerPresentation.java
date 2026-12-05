package redxax.oxy.remotely.servercontroller.sunscreen;

import redxax.oxy.remotely.sunscreen.api.PlayerBridge;
import redxax.oxy.remotely.sunscreen.api.Presentation;
import redxax.oxy.remotely.sunscreen.api.SunscreenFrame;
import redxax.oxy.remotely.sunscreen.api.TextureAtlas;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

final class PlayerPresentation implements AutoCloseable {
    private final ExecutorService worker = Executors.newSingleThreadExecutor(Thread.ofVirtual().name("Remotely Player UI").factory());
    private CompletableFuture<Frame> next;
    private Presentation app;
    private volatile boolean closed;

    record Frame(Presentation app, SunscreenFrame scene, TextureAtlas atlas) { }

    PlayerPresentation(PresentationLoader loader, PlayerBridge target) {
        next = CompletableFuture.supplyAsync(() -> {
            if (closed) return null;
            app = loader.open(target, MenuInput.WIDTH, MenuInput.HEIGHT);
            app.move(MenuInput.WIDTH / 2, MenuInput.HEIGHT / 2);
            return render();
        }, worker);
    }

    boolean ready() { return next.isDone(); }

    Frame take() { return next.join(); }

    void request(MenuInput input, ReScreenTransport transport) {
        next = CompletableFuture.supplyAsync(() -> {
            if (closed) return null;
            input.drain();
            Frame frame = render();
            if (frame == null) return null;
            transport.submit(frame.scene(), frame.atlas(), input.wheelEvents(), input.wheelSlot(), input.buttonSerial());
            transport.tick(input.presentationTicks());
            return frame;
        }, worker);
    }

    private Frame render() {
        if (closed || !app.active()) return null;
        return new Frame(app, app.frame(), app.assets());
    }

    @Override
    public void close() {
        closed = true;
        worker.execute(() -> { if (app != null) app.close(); });
        worker.shutdown();
    }
}
