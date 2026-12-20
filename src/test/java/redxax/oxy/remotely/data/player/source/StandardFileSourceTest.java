package redxax.oxy.remotely.data.player.source;

import org.junit.jupiter.api.Test;
import redxax.oxy.remotely.data.player.PlayerService;
import redxax.oxy.remotely.util.TaskSchedulers;
import restudio.rebase.api.RebaseAPI;
import restudio.rebase.instance.Instance;
import restudio.rescreen.platform.TaskScheduler;
import restudio.rescreen.ui.core.ScreenManager;

import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

class StandardFileSourceTest {
    @Test
    void readsPresentPlayerFilesFromOneDirectoryListing() {
        AtomicInteger listings = new AtomicInteger();
        AtomicInteger reads = new AtomicInteger();
        RebaseAPI api = (RebaseAPI) Proxy.newProxyInstance(RebaseAPI.class.getClassLoader(), new Class<?>[]{RebaseAPI.class},
                (proxy, method, arguments) -> switch (method.getName()) {
                    case "listDirectory" -> {
                        listings.incrementAndGet();
                        yield CompletableFuture.completedFuture(List.of(
                                new RebaseAPI.FileEntry(Path.of("/server/ops.json"), false, "", "", "ops.json"),
                                new RebaseAPI.FileEntry(Path.of("/server/usercache.json"), false, "", "", "usercache.json"),
                                new RebaseAPI.FileEntry(Path.of("/server/whitelist.json"), true, "", "", "whitelist.json")));
                    }
                    case "readFile" -> {
                        reads.incrementAndGet();
                        yield CompletableFuture.completedFuture("[]");
                    }
                    default -> throw new AssertionError("Unexpected API call: " + method.getName());
                });
        StandardFileSource source = new StandardFileSource(new Instance("Server", "1.21", "/server"), api);
        source.init(new PlayerService());
        TaskScheduler previous = TaskSchedulers.current();
        TaskSchedulers.configure(TaskScheduler.direct());
        try {
            source.enable();
            drain();
            source.refresh();
            drain();
            source.disable();
            source.refresh();
            drain();

            assertEquals(2, listings.get());
            assertEquals(4, reads.get());
        } finally {
            TaskSchedulers.configure(previous);
        }
    }

    private static void drain() {
        for (int i = 0; i < 4; i++) ScreenManager.getInstance().processTasks();
    }
}
