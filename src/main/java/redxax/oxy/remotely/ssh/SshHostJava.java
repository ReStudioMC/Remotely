package redxax.oxy.remotely.ssh;

import restudio.rebase.controller.ControllerOperation;
import restudio.rebase.health.ServerHealth;
import restudio.rebase.java.ControllerJava;
import restudio.rebase.settings.ControllerSettingsModels.Environment;
import restudio.rebase.settings.ControllerSettingsModels.Snapshot;
import restudio.rescreen.platform.Async;

public final class SshHostJava {
    public static final String CHECK = "minecraft:java-runtime";
    public static final String INSTALL = "controller.java.install";

    private SshHostJava() { }

    public static Async<ServerHealth> health(SshHostRepairs.Target target, ServerHealth health) {
        if (!ServerHealth.MINECRAFT_JAVA.equals(health.gameId()) || health.launchChecks().stream().anyMatch(check -> CHECK.equals(check.id()))) {
            return Async.completed(health);
        }
        return target.settings().thenApply(snapshot -> {
            Environment environment = snapshot.environment();
            if (!missing(environment)) return health;
            return health.withCheck(new ServerHealth.LaunchCheck(CHECK, "Java " + environment.minimumJava(), ServerHealth.CheckState.FAILED));
        }).exceptionallyCompose(failure -> {
            if (!target.current().getAsBoolean() || failure instanceof Async.Cancellation || failure instanceof SecurityException) {
                return Async.failed(failure);
            }
            return Async.completed(health.withCheck(new ServerHealth.LaunchCheck(CHECK, "Java", ServerHealth.CheckState.UNAVAILABLE)));
        });
    }

    public static Async<Snapshot> ensure(SshHostRepairs.Target target, Snapshot snapshot) {
        if (!target.current().getAsBoolean()) return Async.failed(new Async.Cancellation());
        Environment environment = snapshot.environment();
        if (!missing(environment)) return Async.completed(snapshot);
        int required = environment.minimumJava();
        return target.settle("java", "install", INSTALL, new ControllerJava.Install(required), ControllerJava.Install.class).thenCompose(receipt -> {
            if (receipt.state() != ControllerOperation.State.SUCCEEDED) {
                String detail = receipt.detail();
                return Async.failed(new IllegalStateException(detail == null || detail.isBlank() ? "Java Installation Did Not Complete" : detail));
            }
            return target.settings().thenApply(updated -> {
                if (missing(updated.environment())) throw new IllegalStateException("The Required Java Runtime Is Still Unavailable");
                return updated;
            });
        });
    }

    private static boolean missing(Environment environment) {
        int minimum = environment.minimumJava();
        int maximum = environment.maximumJava();
        return minimum > 0 && (maximum == 0 || maximum >= minimum) && environment.runtimes().stream().noneMatch(runtime ->
                runtime.major() >= minimum && (maximum == 0 || runtime.major() <= maximum));
    }
}
