package redxax.oxy.remotely.hosted;

import restudio.rebase.resource.ResourceType;
import restudio.rebase.resource.marketplace.ResourceMarketplaceProviderAdapter;
import restudio.rebase.settings.controllers.ModpackSettingsProvider;
import restudio.rebase.settings.controllers.ModpackSettingsTarget;
import restudio.rebase.ui.screens.resources.ResourceBrowserScreen;
import restudio.rescreen.platform.Async;
import restudio.rescreen.ui.core.Screen;

import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Function;

public final class HostedModpackSettings implements ModpackSettingsProvider {
    private final ResourceMarketplaceProviderAdapter marketplace;
    private final Function<ModpackSettingsTarget, HostedResources> contexts;
    private final Consumer<Screen> navigate;
    private final Consumer<Runnable> execute;

    public HostedModpackSettings(ResourceMarketplaceProviderAdapter marketplace, Function<ModpackSettingsTarget, HostedResources> contexts,
                                 Consumer<Screen> navigate, Consumer<Runnable> execute) {
        this.marketplace = Objects.requireNonNull(marketplace);
        this.contexts = Objects.requireNonNull(contexts);
        this.navigate = Objects.requireNonNull(navigate);
        this.execute = Objects.requireNonNull(execute);
    }

    @Override public Async<Resource> resource(String provider, String projectId) {
        if (provider == null || provider.isBlank() || projectId == null || projectId.isBlank()) return Async.completed(null);
        return marketplace.details(provider, projectId).thenApply(details -> details == null || details.card() == null
                ? null : new Resource(provider, marketplace.online(details.card())));
    }

    @Override public Profile localProfile(ModpackSettingsTarget target) { return null; }

    @Override public void openOverview(Screen parent, ModpackSettingsTarget target, Resource resource, boolean replaceable, Runnable changed) {
        if (resource == null || resource.value() == null) return;
        HostedResources context = contexts.apply(target);
        Object operation = context.captureOperation();
        marketplace.details(resource.provider(), resource.value().id).thenAccept(details -> execute.accept(() -> {
            if (details == null || details.card() == null || !context.isOperationCurrent(operation, parent)) return;
            context.openResource(parent, marketplace, details.card(), ResourceType.MODPACK, true,
                    null, true, replaceable, changed);
        }));
    }

    @Override public void openBrowser(Screen parent, ModpackSettingsTarget target, Runnable changed) {
        navigate.accept(ResourceBrowserScreen.forModpackReplacement(parent, marketplace, contexts.apply(target), changed));
    }

    @Override public Async<Void> unlock(ModpackSettingsTarget target) {
        String provider = target.modpackProvider();
        return provider == null || provider.isBlank() ? Async.failed(new IllegalStateException("Linked Modpack Provider Is Unavailable"))
                : contexts.apply(target).unlockModpack(provider);
    }

    @Override public void invalidate(ModpackSettingsTarget target) { }
}
