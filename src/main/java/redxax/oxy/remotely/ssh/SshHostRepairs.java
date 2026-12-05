package redxax.oxy.remotely.ssh;

import redxax.oxy.remotely.network.NetworkStartPreparation;
import restudio.rebase.content.ContentFileModels;
import restudio.rebase.content.ContentService;
import restudio.rebase.controller.ControllerBinding;
import restudio.rebase.controller.ControllerCatalogue;
import restudio.rebase.controller.ControllerOperation;
import restudio.rebase.controller.ControllerRequest;
import restudio.rebase.controller.ControllerWorkspace;
import restudio.rebase.settings.ControllerSettingsModels;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.TaskScheduler;

import java.util.List;
import java.util.Arrays;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

public final class SshHostRepairs {
    private static final String SETTINGS_READ = "controller.settings.read";
    private static final String SETTINGS_SAVE = "controller.settings.save";
    private static final String CONTENT = "controller." + ContentService.FEATURE + ".";
    private static final String FILE_QUERY = CONTENT + "files-query";
    private static final String FILE_CHANGE = CONTENT + "files-change";
    private static final String FILE_RESULT = CONTENT + "files-result";
    private static final String SETTINGS_FEATURE = "settings";
    private static final List<String> EULA = List.of("eula.txt");

    private SshHostRepairs() { }

    @FunctionalInterface
    public interface Submit {
        <Q> Async<ControllerOperation> submit(String operation, ControllerRequest request, Q input, Class<Q> type);
    }

    public record Target(ControllerBinding binding, SshHostServers.Read read, Submit submit,
                         BiFunction<String, ControllerRequest, Async<ControllerOperation>> receipt,
                         TaskScheduler scheduler, BooleanSupplier current) {
        public Async<ControllerSettingsModels.Snapshot> settings() {
            if (!current.getAsBoolean()) return Async.failed(new Async.Cancellation());
            return read.read(SETTINGS_READ, new ControllerSettingsModels.Read(""), ControllerSettingsModels.Read.class,
                    ControllerSettingsModels.Snapshot.class).thenApply(value -> {
                if (!current.getAsBoolean() || !binding.equals(value.binding())) throw new Async.Cancellation();
                return value;
            });
        }

        public <Q> Async<ControllerOperation> settle(String feature, String kind, String operation, Q input, Class<Q> type) {
            return settle(feature, kind, operation, input, type, request -> receipt.apply(feature, request));
        }

        <Q> Async<ControllerOperation> settle(String feature, String kind, String operation, Q input, Class<Q> type,
                                              Function<ControllerRequest, Async<ControllerOperation>> observe) {
            if (!current.getAsBoolean()) return Async.failed(new Async.Cancellation());
            ControllerRequest request = new ControllerRequest(binding.scope().requestNamespace(), UUID.randomUUID().toString());
            return SshHostCreation.settle(binding.scope(), feature, request, kind, submit.submit(operation, request, input, type),
                    () -> observe.apply(request), current, scheduler, null);
        }
    }

    public static boolean supported(ControllerCatalogue catalogue, String repair, boolean settingsReceipts) {
        return switch (repair) {
            case "eula" -> admits(catalogue, FILE_QUERY, FILE_CHANGE, FILE_RESULT);
            case "start-script", "server-jar" -> settingsReceipts && admits(catalogue, SETTINGS_READ, SETTINGS_SAVE);
            case "java-runtime" -> admits(catalogue, SETTINGS_READ, "controller.java.install", "controller.java.result");
            default -> false;
        };
    }

    private static boolean admits(ControllerCatalogue catalogue, String... operations) {
        for (String operation : operations) if (SshHostServers.operation(catalogue, operation) == null) return false;
        return true;
    }

    public static boolean changesBinding(String repair) { return "start-script".equals(repair) || "server-jar".equals(repair); }

    public static ControllerWorkspace repairWorkspace(ControllerBinding original, ControllerWorkspace[] current) {
        List<ControllerWorkspace> matching = Arrays.stream(current).filter(SshHostServers::visible)
                .filter(row -> original.sameOwner(row.binding())).toList();
        if (matching.size() != 1) throw new SecurityException("The Repaired Controller Server Changed");
        return matching.getFirst();
    }

    public static Async<Void> repair(Target target, String repair, boolean javaSupported) {
        return switch (repair) {
            case "eula" -> acceptEula(target);
            case "start-script", "server-jar" -> repairStartup(target, "server-jar".equals(repair), javaSupported);
            case "java-runtime" -> target.settings().thenCompose(snapshot -> SshHostJava.ensure(target, snapshot)).thenApply(ignored -> null);
            default -> Async.failed(new IllegalArgumentException("Unknown Server Repair"));
        };
    }

    private static Async<Void> acceptEula(Target target) {
        return file(target, ContentFileModels.QueryKind.STAT, 0).thenCompose(view -> view.selected().exists()
                ? file(target, ContentFileModels.QueryKind.TEXT, ContentFileModels.INLINE_TEXT_BYTES) : Async.completed(view)).thenCompose(observed -> {
            String accepted = NetworkStartPreparation.acceptMinecraftEula(observed.text());
            if (accepted.equals(observed.text())) return Async.completed(null);
            boolean exists = observed.selected().exists();
            var change = new ContentFileModels.Change(ContentFileModels.Kind.CONDITIONAL, observed.selection(), EULA,
                    null, accepted, exists, exists ? observed.text() : null);
            return target.settle(ContentService.FEATURE, "files-conditional", FILE_CHANGE, change, ContentFileModels.Change.class,
                    request -> target.read().read(FILE_RESULT, new ContentFileModels.ResultRequest(request),
                            ContentFileModels.ResultRequest.class, ContentFileModels.Result.class).thenApply(ContentFileModels.Result::operation))
                    .thenAccept(SshHostRepairs::requireSuccess);
        });
    }

    private static Async<ContentFileModels.View> file(Target target, ContentFileModels.QueryKind kind, int bytes) {
        if (!target.current().getAsBoolean()) return Async.failed(new Async.Cancellation());
        var input = new ContentFileModels.Query(kind, EULA, bytes, false);
        return target.read().read(FILE_QUERY, input, ContentFileModels.Query.class, ContentFileModels.View.class).thenApply(view -> {
            if (!target.current().getAsBoolean()) throw new Async.Cancellation();
            if (!EULA.getFirst().equals(view.selected().path()) || view.truncated()
                    || view.selected().exists() && !view.selected().regular()) throw new IllegalStateException("The Minecraft EULA File Changed");
            return view;
        });
    }

    private static Async<Void> repairStartup(Target target, boolean reinstall, boolean javaSupported) {
        return target.settings().thenCompose(snapshot -> javaSupported ? SshHostJava.ensure(target, snapshot) : Async.completed(snapshot)).thenCompose(snapshot -> {
            var input = new ControllerSettingsModels.Change(snapshot.revision(), snapshot.values(), snapshot.values(), true, reinstall);
            return target.settle(SETTINGS_FEATURE, "settings.save", SETTINGS_SAVE, input, ControllerSettingsModels.Change.class);
        }).thenAccept(SshHostRepairs::requireSuccess);
    }

    public static void requireSuccess(ControllerOperation receipt) {
        if (receipt.state() != ControllerOperation.State.SUCCEEDED) throw new IllegalStateException(receipt.detail().isBlank()
                ? "Controller Operation " + receipt.state().name() : receipt.detail());
    }
}
