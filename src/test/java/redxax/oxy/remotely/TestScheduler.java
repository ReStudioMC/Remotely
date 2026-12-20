package redxax.oxy.remotely;

import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import redxax.oxy.remotely.util.TaskSchedulers;
import restudio.rebase.platform.jvm.JvmTaskScheduler;
import restudio.rescreen.platform.TaskScheduler;

public final class TestScheduler implements BeforeEachCallback, AfterEachCallback {
    private TaskScheduler previous;
    private JvmTaskScheduler scheduler;

    @Override
    public void beforeEach(ExtensionContext context) {
        previous = TaskSchedulers.current();
        scheduler = new JvmTaskScheduler();
        TaskSchedulers.configure(scheduler);
    }

    @Override
    public void afterEach(ExtensionContext context) {
        TaskSchedulers.configure(previous);
        scheduler.close();
    }
}
