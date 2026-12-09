package redxax.oxy.remotely.servercontroller;

import restudio.rebase.content.ContentModels;
import restudio.rebase.backend.impl.LocalHostFileSystem;
import restudio.rebase.backup.ControllerBackupTransfers;
import restudio.rebase.cache.ResourceCache;
import restudio.rebase.content.jvm.JdkContentNetwork;
import restudio.rebase.localcontrol.ControllerContentHost;
import restudio.rebase.localcontrol.ControllerTrash;
import restudio.rebase.platform.jvm.JvmHttpClients;
import restudio.rebase.platform.jvm.JvmHttpTransport;
import restudio.rebase.process.ManagedControllerAssembly;
import restudio.rebase.process.ManagedControllerEffects;
import restudio.rebase.process.ManagedControllerJobs;
import restudio.rebase.resource.ResourceType;
import restudio.rebase.resource.ResourceUpdateEnvironment;
import restudio.rebase.resource.provider.ContentProviders;
import restudio.rebase.resource.provider.ResourceProviderTransport;
import restudio.rebase.resource.provider.jvm.CurseForgeCredentials;
import restudio.rescreen.platform.Clock;
import restudio.rescreen.platform.TaskScheduler;
import restudio.rebase.content.ContentService;
import restudio.rebase.content.jvm.ContentHost;
import restudio.rebase.content.jvm.ManagedContent;
import restudio.rebase.controller.ControllerCall;
import restudio.rebase.controller.ControllerWorkspaceKind;
import restudio.rebase.process.ManagedControllerAuthority;
import restudio.rebase.process.ManagedControllerFeature;

import java.io.IOException;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Properties;
import java.util.concurrent.Executor;
import java.util.function.Supplier;
import java.util.function.Consumer;
import java.util.List;
import java.util.Set;

final class PluginManagedContent extends PluginFeature {
    private static final Set<String> ROUTES = Set.of("catalog", "inventory", "directory", "icon", "install", "update", "enable", "remove",
            "install-world", "identify", "check-update", "check-updates", "dependency-version", "install-dependency", "repair-dependencies",
            "groups", "save-groups", "update-all", "outcome", "files-index");
    private final List<Route<?, ?>> routes;
    private final ControllerTrash trash;
    private final Consumer<String> diagnostics;

    PluginManagedContent(Context context, ServerFiles files, ContentHost host, ManagedControllerAssembly.Host owner,
                         LocalHostFileSystem.ControllerOwner nativeFiles, Consumer<String> diagnostics) throws Exception {
        super(create(context, files, new ManagedContent.Factory(host)));
        this.diagnostics = diagnostics;
        trash = new ControllerTrash(owner, nativeFiles, context, false);
        List<Route<?, ?>> selected = new ArrayList<>();
        select(ROUTES).forEach(route -> selected.add(guardLifecycle(route)));
        selected.addAll(trash.routes());
        routes = List.copyOf(selected);
    }

    @Override public List<Route<?, ?>> routes() { return routes; }
    @Override public void start() throws Exception {
        super.start();
        try { trash.start(); }
        catch (IOException failure) { diagnostics.accept("RemotelyLink Trash Is Unavailable. " + failure.getMessage()); }
    }
    @Override public void drain(Instant deadline) throws Exception {
        try { trash.drain(deadline); }
        finally { super.drain(deadline); }
    }
    @Override public void close() {
        try { trash.close(); }
        finally { super.close(); }
    }

    private static ManagedControllerFeature create(Context context, ServerFiles files, ManagedControllerFeature.Factory factory) throws Exception {
        if (context.workspace().kind() != ControllerWorkspaceKind.INSTANCE || !ContentService.FEATURE.equals(factory.id())) {
            throw new IOException("Content Requires The Registered Minecraft Server Workspace");
        }
        requireRoot(context, files, context.root());
        return factory.create(context);
    }

    static ContentHost host(LocalHostFileSystem.ControllerOwner nativeFiles, ServerFiles files, Path root, Path state,
                            ManagedControllerAssembly.Host owner, ControllerBackupTransfers transfers, Supplier<PluginBackups> backups,
                            Clock clock, TaskScheduler scheduler, Executor worker) {
        var http = new JvmHttpTransport(JvmHttpClients.shared(HttpClient.Redirect.NORMAL, Duration.ofSeconds(15)), 64 * 1024 * 1024);
        var providers = new ContentProviders(new ResourceProviderTransport(http, scheduler), clock, CurseForgeCredentials.bundled(), null, false).list();
        var network = new JdkContentNetwork(http, http, worker);
        var cache = new ResourceCache(state.resolve("content-cache"), state, network, worker);
        return new ControllerContentHost(owner, nativeFiles, network, () -> cache, providers, new ControllerContentHost.Embedded() {
            @Override public boolean visible(Path path) { return files.resourcePathVisible(root, path); }
            @Override public Properties serverProperties() throws IOException { return files.contentProperties(root); }
            @Override public ControllerBackupTransfers transfers() { return transfers; }
            @Override public ResourceUpdateEnvironment.Backups backups(ManagedControllerAuthority authority, ManagedControllerJobs.Context job,
                                                                      ManagedControllerEffects.Permit mutation) {
                PluginBackups backup = backups.get();
                return backup == null ? null : backup.contentBackups(authority, job, mutation);
            }
            @Override public boolean recoverBackup(ManagedControllerAuthority authority, ManagedControllerJobs.Context job,
                                                   ManagedControllerEffects.Permit mutation) throws IOException {
                PluginBackups backup = backups.get();
                return backup != null && backup.recoverContent(authority, job, mutation);
            }
        });
    }

    private static <Q, R> Route<Q, R> guardLifecycle(Route<Q, R> route) {
        if (!Set.of("install", "update", "update-all", "install-world").contains(route.path())) return route;
        return new RouteGuard<>(route) {
            @Override public R handle(ControllerCall<Q> call, ManagedControllerAuthority authority) throws Exception {
                switch (call.input()) {
                    case ContentModels.WorldInstall world when world.replace() -> throw new IOException("Replacing A World Requires Access To The Server While Minecraft Is Stopped");
                    case ContentModels.Install install when install.selection().type() == ResourceType.MODPACK -> throw new IOException("Use The Hosting Panel To Install A Server Modpack");
                    case ContentModels.Update update when update.selection().type() == ResourceType.MODPACK -> throw new IOException("Use The Hosting Panel To Update The Server Modpack");
                    case ContentModels.UpdateAll bulk when bulk.updates().stream().anyMatch(update -> update.selection().type() == ResourceType.MODPACK) ->
                            throw new IOException("Use The Hosting Panel To Update The Server Modpack");
                    default -> { }
                }
                return route.handle(call, authority);
            }
        };
    }
}
