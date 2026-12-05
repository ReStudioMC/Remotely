package redxax.oxy.remotely.ssh;

import restudio.rebase.content.ContentModels;
import restudio.rebase.content.ContentService;
import restudio.rebase.controller.ControllerBinding;
import restudio.rebase.controller.ControllerOperation;
import restudio.rebase.controller.ControllerOperations;
import restudio.rebase.controller.ControllerRejected;
import restudio.rebase.controller.ControllerRequest;
import restudio.rebase.controller.ControllerScope;
import restudio.rebase.controller.ControllerWorkspace;
import restudio.rebase.restudio.api.models.ServerModels.ClientServerView;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.TaskScheduler;

import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

public final class SshHostCreation {
    public static final String CREATE = "direct-server-create";
    public static final String INSTALL_PACK = "direct-install-pack";

    private SshHostCreation() { }

    public record Published(ControllerWorkspace workspace, ClientServerView server) { }

    public record Profile(ControllerBinding binding, Function<ControllerRequest, Async<ControllerOperation>> receipt,
                          Function<ControllerRequest, Async<ContentModels.Outcome>> outcome,
                          Function<ControllerBinding, Published> published, BooleanSupplier current) { }

    public static Async<ClientServerView> create(Profile profile, String kind, Function<ControllerRequest, Async<ControllerOperation>> submit,
                                                Supplier<Async<Profile>> refresh, TaskScheduler scheduler, Consumer<ControllerOperation> progress) {
        if (!profile.current().getAsBoolean()) return Async.failed(new Async.Cancellation());
        ControllerRequest request = new ControllerRequest(profile.binding().scope().requestNamespace(), UUID.randomUUID().toString());
        Supplier<Async<Profile>> original = () -> refresh.get().thenApply(replacement -> {
            if (!profile.binding().equals(replacement.binding())) throw changed();
            return replacement;
        });
        return settleCreation(profile, request, kind, submit.apply(request), original, scheduler, progress, 3)
                .thenCompose(receipt -> {
                    if (receipt.state() != ControllerOperation.State.SUCCEEDED) {
                        String detail = receipt.detail();
                        return Async.failed(new IllegalStateException(detail == null || detail.isBlank() ? "Controller Server Setup " + receipt.state().name() : detail));
                    }
                    return original.get().thenCompose(replacement -> replacement.outcome().apply(request).thenApply(outcome -> {
                        if (!replacement.current().getAsBoolean() || outcome == null || outcome.result() == null) throw changed();
                        ControllerOperation recorded = checkReceipt(replacement.binding().scope(), request, ContentService.FEATURE, kind, outcome.operation());
                        ControllerBinding created = outcome.result().binding();
                        if (recorded.state() != ControllerOperation.State.SUCCEEDED || created == null
                                || !created.profileId().equals(replacement.binding().scope().workspaceId())) throw changed();
                        Published published = replacement.published().apply(created);
                        if (published == null || !SshHostServers.visible(published.workspace()) || !created.equals(published.workspace().binding())) throw changed();
                        return published.server();
                    }));
                });
    }

    private static Async<ControllerOperation> settleCreation(Profile profile, ControllerRequest request, String kind, Async<ControllerOperation> submit,
                                                              Supplier<Async<Profile>> original, TaskScheduler scheduler, Consumer<ControllerOperation> progress,
                                                              int attemptsRemaining) {
        return settle(profile.binding().scope(), ContentService.FEATURE, request, kind, submit, () -> profile.receipt().apply(request),
                profile.current(), scheduler, progress).exceptionallyCompose(failure -> {
            if (!(failure instanceof ControllerOperations.Uncertain) || attemptsRemaining <= 1) return Async.failed(failure);
            return original.get().thenCompose(replacement -> settleCreation(replacement, request, kind, Async.completed(null),
                    original, scheduler, progress, attemptsRemaining - 1));
        });
    }

    public static Async<ControllerOperation> settle(ControllerScope scope, String feature, ControllerRequest request, String kind,
                                                     Async<ControllerOperation> submit, Supplier<Async<ControllerOperation>> receipt,
                                                     BooleanSupplier current, TaskScheduler scheduler, Consumer<ControllerOperation> progress) {
        return submit.handle((accepted, failure) -> {
            if (failure instanceof Async.Cancellation || failure instanceof ControllerRejected || failure instanceof IllegalArgumentException) {
                return Async.<ControllerOperation>failed(failure);
            }
            return ControllerOperations.observeReceipt(scope, feature, request,
                    accepted == null ? null : checkReceipt(scope, request, feature, kind, accepted), scheduler, System::currentTimeMillis,
                    () -> receipt.get().thenApply(value -> checkReceipt(scope, request, feature, kind, value)), current, progress);
        }).thenCompose(result -> result);
    }

    public static ControllerOperation checkReceipt(ControllerScope scope, ControllerRequest request, String feature, String kind, ControllerOperation receipt) {
        if (receipt == null || !request.id().equals(receipt.id()) || !scope.equals(receipt.scope())
                || !feature.equals(receipt.feature()) || !kind.equals(receipt.kind())) throw changed();
        return receipt;
    }

    private static SecurityException changed() { return new SecurityException("The Controller Server Setup Identity Changed"); }
}
