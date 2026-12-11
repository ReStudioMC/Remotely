package redxax.oxy.remotely.ui.server;

import redxax.oxy.remotely.config.RemotelyConfigStore;
import redxax.oxy.remotely.discord.DiscordRpcSettingsController;
import redxax.oxy.remotely.ui.settings.controllers.ServerBackupSettingsController;
import redxax.oxy.remotely.ui.settings.controllers.ServerCollaborationSettingsController;
import redxax.oxy.remotely.ui.settings.controllers.ServerContentSyncSettingsController;
import redxax.oxy.remotely.ui.settings.controllers.ServerExtraSettingsController;
import redxax.oxy.remotely.ui.settings.controllers.ServerFeatureSettingsController;
import redxax.oxy.remotely.ui.settings.controllers.ServerGameRulesSettingsController;
import redxax.oxy.remotely.ui.settings.controllers.ServerGeneralSettingsController;
import redxax.oxy.remotely.ui.settings.controllers.ServerJvmSettingsController;
import redxax.oxy.remotely.ui.settings.controllers.ServerLiveSettingsController;
import redxax.oxy.remotely.ui.settings.controllers.ServerLiveSettingsProvider;
import redxax.oxy.remotely.ui.settings.controllers.ServerNetworkSettingsController;
import redxax.oxy.remotely.ui.settings.controllers.ServerPlanSettingsController;
import redxax.oxy.remotely.ui.settings.controllers.ServerScheduleSettingsController;
import redxax.oxy.remotely.ui.settings.controllers.ServerSubuserSettingsController;
import redxax.oxy.remotely.ui.settings.controllers.ServerStartupSettingsController;
import redxax.oxy.remotely.ui.settings.controllers.ServerStartupSettingsProvider;
import redxax.oxy.remotely.ui.settings.controllers.SubuserSettingsProvider;
import redxax.oxy.remotely.ui.settings.controllers.PlayerActionsSettingsController;
import redxax.oxy.remotely.ui.settings.data.ServerSettingsDataController;
import restudio.rebase.settings.controllers.ModpackSettingsController;
import restudio.rebase.settings.controllers.ModpackSettingsProvider;
import restudio.rebase.settings.controllers.VersionSettingsController;
import restudio.rebase.restudio.api.models.ServerModels;
import restudio.rebase.resource.ResourcePoolModels;
import restudio.rebase.resource.ServerImportModels;
import restudio.rebase.util.ReStudioJavaRuntimeResolver;
import restudio.rescreen.config.Config;
import restudio.rescreen.theme.ThemeManager;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.rescreen.ReScreen;
import restudio.rescreen.ui.settings.Setting;
import restudio.rescreen.ui.widgets.DoubleSliderWidget;
import restudio.rescreen.ui.widgets.IconButton;
import restudio.rescreen.ui.widgets.MountableButtonWidget;
import restudio.rescreen.ui.widgets.PopupWidget;
import restudio.rescreen.ui.widgets.TextInputWidget;
import restudio.rescreen.ui.widgets.ScrollSelectorWidget;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

public final class ServerConfigurationUiComposition {
    private static final BigInteger MIB_PER_GIB = BigInteger.valueOf(1024);
    private static final List<PoolAllocationEditor.Resource> CREATION_RESOURCES = List.of(
            PoolAllocationEditor.Resource.RAM, PoolAllocationEditor.Resource.CPU, PoolAllocationEditor.Resource.DISK);

    private ServerConfigurationUiComposition() {
    }

    public static ServerScreenHost.ConfigurationUi create(Screen owner, ServerScreenHost.ConfigurationState state,
                                                           ServerSettingsDataController data, Map<String, String> remoteVariables,
                                                           List<String> extraFiles,
                                                           Runnable reload, BooleanSupplier allow, String defaultLocation,
                                                           ServerConfigurationUiPlatform platform) {
        Object original = platform == null ? null : platform.originalTarget();
        Object instance = platform == null ? null : platform.target();
        if (instance == null || !(owner instanceof ReScreen screen)) {
            return new ServerScreenHost.ConfigurationUi(Map.of(), () -> {}, "Server Configuration", () -> "", () -> "", () -> null, () -> defaultLocation);
        }
        Map<String, Supplier<List<Setting>>> settings = new LinkedHashMap<>();
        List<Runnable> cleanup = new ArrayList<>();
        TextInputWidget instanceLocationField = null;
        if (!state.editMode() && !state.restudioCreation() && !state.resourcePoolCreation() && state.remoteHost() == null) {
            instanceLocationField = new TextInputWidget.Builder()
                    .text(defaultLocation == null ? "" : defaultLocation)
                    .placeholder("Instances Path")
                    .size(0, 20)
                    .build();
        }
        TextInputWidget locationField = instanceLocationField;
        Supplier<ResourcePoolModels.DraftOptions> options = owner instanceof ServerConfigurationScreen creation && state.resourcePoolCreation()
                ? creation::poolOptions : state::poolOptions;
        List<ProfileChoice> profileChoices = new ArrayList<>(state.resourcePoolCreation() ? choices(options.get()) : List.of());
        ScrollSelectorWidget profile = state.resourcePoolCreation() ? new ScrollSelectorWidget.Builder()
                .options(profileChoices.stream().map(ProfileChoice::label).toList())
                .selectedIndex(profileIndex(profileChoices, remoteVariables.get("VERSION"))).size(200, 20).build() : null;
        if (profile != null) profile.setActive(!profileChoices.isEmpty());
        PoolCreationPreview preview;
        if (!state.resourcePoolCreation()) preview = null;
        else if (state.poolPreview() != null) preview = state.poolPreview();
        else if (owner instanceof ServerConfigurationScreen) preview = new PoolCreationPreview(state.poolView(), state.poolOptions());
        else preview = new PoolCreationPreview(state.poolView(), state.poolOptions(), state.poolShares());
        VersionSettingsController version = new VersionSettingsController(platform.versionTarget(), platform.versionCatalog());
        if (state.editMode() && !state.restudioBackend()) {
            version.preserveExistingSelection();
            if (owner instanceof ServerConfigurationScreen configuration) version.onSelectionEdited(configuration::markSoftwareSelectionEdited);
        }
        ServerImportModels.Runtime importRuntime = owner instanceof ServerConfigurationScreen creation ? creation.importRuntime() : null;
        if (state.restudioBackend() || state.restudioCreation()) {
            version.bindToRemoteVariables(remoteVariables);
        }
        version.allowServerSoftwareChangeWhen(ignored -> allow == null || allow.getAsBoolean());
        version.onServerSoftwareChanged(ignored -> reload.run());
        ServerGeneralSettingsController general = new ServerGeneralSettingsController(platform.generalSettingsProvider(),
                state.editMode() || state.resourcePoolCreation());
        ModpackSettingsProvider modpackProvider = platform.modpackProvider();
        ModpackSettingsController modpack = modpackProvider == null ? null
                : new ModpackSettingsController(platform.modpackTarget(), platform.managedModpackTarget(), modpackProvider);
        var modpackCapability = platform.modpackCapability();
        List<Setting> unavailableModpack = modpack != null && modpackCapability.available() ? List.of()
                : List.of(new Setting.Builder("Modpack").addRow("", new MountableButtonWidget.Builder("Modpack Management Unavailable")
                .description(modpackCapability.reason().isBlank() ? "This Server Does Not Expose Modpack Management" : modpackCapability.reason()).build()).build());
        boolean linkedModpack = platform.modpackTarget().linkedModpack();
        if (modpack != null) cleanup.add(modpack::cleanup);
        ServerContentSyncSettingsController contentSync = state.editMode() && !state.restudioCreation() && !state.resourcePoolCreation()
                ? new ServerContentSyncSettingsController(
                        screen instanceof ServerConfigurationScreen configuration ? configuration::settingsOwner : () -> screen,
                        platform.contentSyncProvider())
                : null;
        if (contentSync != null) cleanup.add(contentSync::cleanup);
        ServerPlanSettingsController plan = state.restudioCreation() && !state.resourcePoolCreation()
                ? new ServerPlanSettingsController(platform.planSettingsProvider()) : null;
        TextInputWidget subdomain = state.resourcePoolCreation() && owner instanceof ServerConfigurationScreen
                ? new TextInputWidget.Builder().placeholder("Optional Subdomain").size(230, 20).build() : null;
        List<Setting> addressSettings = new ArrayList<>();
        if (subdomain != null) {
            Setting.Builder address = new Setting.Builder("Subdomain");
            address.addRow("Subdomain", subdomain);
            address.addRow("", new MountableButtonWidget.Builder("Server Address")
                    .description("Choose A ReStudio Subdomain Or Leave It Empty To Use The Server Address").build());
            addressSettings.add(address.build());
        }
        if (plan != null) plan.selectPlanByName(state.preselectedPlanName());
        Supplier<List<Setting>> poolSettings = state.resourcePoolCreation()
                ? state.poolPreview() == null ? poolSettings(screen, preview, cleanup) : sharedPoolSettings(preview, cleanup) : () -> List.of();
        if (state.poolPreview() != null) settings.put("Resources", poolSettings);
        List<Setting> storageSettings = new ArrayList<>();
        if (locationField != null) {
            Setting.Builder storage = new Setting.Builder("Storage");
            storage.addRow("Location", locationField);
            storageSettings.add(storage.build());
        }
        List<Setting> poolVersions = new ArrayList<>();
        settings.put("General", () -> {
            List<Setting> result = new ArrayList<>();
            if (plan != null) result.addAll(plan.getSettings());
            result.addAll(general.getSettings());
            if (owner instanceof ServerConfigurationScreen creation && state.resourcePoolCreation()) result.addAll(creation.poolLoadingSettings());
            result.addAll(addressSettings);
            if (state.resourcePoolCreation()) {
                if (!linkedModpack && importRuntime == null) version.bindToRemoteVariables(remoteVariables);
                if (poolVersions.isEmpty()) {
                    poolVersions.addAll(linkedModpack || importRuntime != null ? List.of(new Setting.Builder("Game Version").build()) : version.getSettings());
                    Setting versionSetting = poolVersions.getFirst();
                    if (linkedModpack) versionSetting.addRow("", new MountableButtonWidget.Builder("Minecraft Version")
                            .description("Set By The Linked Modpack").build());
                    if (importRuntime != null) versionSetting.addRow("", new MountableButtonWidget.Builder("Paper " + importRuntime.version() + " Build " + importRuntime.build())
                            .description("Reactor Installs The Same Paper Build As The Source Server").build());
                    versionSetting.addRow("", new MountableButtonWidget.Builder("Server Image")
                            .description("Choose The Java Runtime For This Server")
                            .addWidget(profile).build());
                }
                result.addAll(poolVersions);
                if (state.poolPreview() == null) result.addAll(poolSettings.get());
            } else if (!linkedModpack && platform.managesLauncher()) {
                if (state.restudioBackend() || state.restudioCreation()) version.bindToRemoteVariables(remoteVariables);
                result.addAll(version.getSettings());
            }
            result.addAll(storageSettings);
            if (state.editMode()) {
                if (platform.managesLauncher()) result.addAll(unavailableModpack.isEmpty() ? modpack.getSettings() : unavailableModpack);
                if (contentSync != null) result.addAll(contentSync.getSettings());
            }
            return result;
        });
        if (platform.managesLauncher()) {
            settings.put("Features", new ServerFeatureSettingsController(platform.featureSettingsProvider(),
                    !state.restudioCreation() && !state.resourcePoolCreation())::getSettings);
        }
        if ((state.editMode() && state.restudioBackend()) || state.resourcePoolCreation()) {
            settings.put("Software Settings", new ServerStartupSettingsController(ServerStartupSettingsProvider.map(remoteVariables,
                    linkedModpack ? Set.of("AUTOMATIC_UPDATING") : Set.of()))::getSettings);
        }
        if (Config.configManager instanceof RemotelyConfigStore config) {
            settings.put("Discord", new DiscordRpcSettingsController(
                    platform.discordSettings(), config, platform.discordCapability())::getSettings);
        }
        ServerJvmSettingsController java = new ServerJvmSettingsController(platform.jvmSettingsProvider());
        if (state.restudioBackend() || state.restudioCreation()) java.bindToRemoteVariables(remoteVariables);
        if (!state.resourcePoolCreation() && platform.managesLauncher()) settings.put("Java", java::getSettings);
        if (state.editMode()) {
            ServerBackupSettingsController backup = new ServerBackupSettingsController(screen, platform.backupProvider());
            if (screen instanceof ServerConfigurationScreen configuration) backup.settingsOwner(configuration::settingsOwner);
            settings.put("Backups", backup::getSettings);
            cleanup.add(backup::cleanup);
            ServerScheduleSettingsController schedules = new ServerScheduleSettingsController(screen, platform.scheduleProvider());
            settings.put("Schedules", schedules::getSettings);
            cleanup.add(schedules::cleanup);
        }
        if (state.editMode() && platform.managesLauncher()) {
            ServerNetworkSettingsController network = new ServerNetworkSettingsController(screen, platform.portProvider());
            settings.put("Network", network::getSettings);
            cleanup.add(network::cleanup);
        }
        if (state.editMode()) {
            Supplier<Screen> settingsOwner = screen instanceof ServerConfigurationScreen configuration ? configuration::settingsOwner : () -> screen;
            SubuserSettingsProvider subuserProvider = platform.subuserProvider();
            if (subuserProvider == null) subuserProvider = SubuserSettingsProvider.unavailable("Subuser Feature Is Unavailable");
            SubuserSettingsProvider residentSubusers = subuserProvider;
            if (state.restudioBackend()) {
                ServerSubuserSettingsController subusers = new ServerSubuserSettingsController(screen, residentSubusers, settingsOwner);
                settings.put("ReCollab", subusers::getSettings);
                cleanup.add(subusers::cleanup);
            } else {
                ServerCollaborationSettingsController collaboration = new ServerCollaborationSettingsController(settingsOwner,
                        platform.collaborationSettingsProvider(), () -> {});
                ServerSubuserSettingsController subusers = new ServerSubuserSettingsController(screen, residentSubusers, settingsOwner,
                        () -> collaboration.resourceId().isBlank() ? residentSubusers.collaborationResourceId() : collaboration.resourceId());
                settings.put("ReCollab", () -> {
                    List<Setting> result = new ArrayList<>();
                    result.addAll(collaboration.getSettings());
                    if (!collaboration.available() || !collaboration.resourceId().isBlank() || residentSubusers.available()) {
                        result.addAll(subusers.getSettings());
                    }
                    return result;
                });
                cleanup.add(subusers::cleanup);
                cleanup.add(collaboration::cleanup);
            }
        }
        if (state.editMode()) {
            PlayerActionsSettingsController actions = new PlayerActionsSettingsController(platform.playerActionsFileProvider());
            settings.put("Player Actions", actions::getSettings);
            cleanup.add(actions::cleanup);
            var liveProvider = platform.liveSettingsProvider();
            if (liveProvider != null) {
                ServerGameRulesSettingsController rules = new ServerGameRulesSettingsController(liveProvider.scope(ServerLiveSettingsProvider.Capability.GAME_RULES));
                ServerLiveSettingsController live = new ServerLiveSettingsController(liveProvider.scope(ServerLiveSettingsProvider.Capability.LIVE_SETTINGS));
                settings.put("Live Settings", () -> {
                    List<Setting> result = new ArrayList<>(rules.getSettings());
                    result.addAll(live.getSettings());
                    return result;
                });
                cleanup.add(rules::cleanup);
                cleanup.add(live::cleanup);
            }
        }
        if (state.editMode() && !state.restudioCreation()) {
            ServerExtraSettingsController extra = new ServerExtraSettingsController(extraFiles, data.documentPaths(), platform.documentAccess());
            Supplier<ServerSettingsDataController> currentData = owner instanceof ServerConfigurationScreen configuration
                    ? configuration::settingsData : () -> data;
            settings.put("Extra Files", () -> {
                ServerSettingsDataController loaded = currentData.get();
                List<String> availableFiles = new ArrayList<>(extraFiles == null ? List.of() : extraFiles);
                availableFiles.addAll(loaded.availableDocumentPaths());
                extra.updateFiles(availableFiles, loaded.documentPaths());
                return extra.getSettings();
            });
        }
        String title = state.editMode() ? "Edit " + platform.name()
                : state.resourcePoolCreation() ? "Create Server"
                : state.restudioCreation() ? "Order New Server" : "Create New Server";
        Runnable dispose = () -> cleanup.forEach(Runnable::run);
        return new ServerScreenHost.ConfigurationUi(settings, dispose, title,
                () -> plan == null ? "" : plan.getSelectedPlanName(),
                () -> subdomain == null ? plan == null ? "" : plan.getSubdomain() : subdomain.getText().strip().toLowerCase(Locale.ROOT),
                () -> plan == null ? null : plan.getCustomPlanRequest(),
                () -> locationField == null ? defaultLocation : locationField.getText().trim(),
                () -> {
                    if (profileChoices.isEmpty()) return new ServerScreenHost.PoolResources("", "", "", "", "", "", "", "");
                    ProfileChoice selected = profileChoices.get(Math.clamp(profile.getSelectedIndex(), 0, profileChoices.size() - 1));
                    return new ServerScreenHost.PoolResources(selected.gameId(), selected.profileId(),
                            preview.reserved(PoolAllocationEditor.Resource.RAM).toString(),
                            preview.reserved(PoolAllocationEditor.Resource.CPU).toString(),
                            preview.value(PoolAllocationEditor.Resource.RAM).toString(),
                            preview.value(PoolAllocationEditor.Resource.CPU).toString(),
                            preview.value(PoolAllocationEditor.Resource.DISK).toString(),
                            "0");
                }, () -> {
                    java.refreshProjection();
                    if (state.restudioBackend() || state.restudioCreation()) version.refreshRemoteVariables(remoteVariables);
                    if (profile == null) return;
                    ResourcePoolModels.DraftOptions available = options.get();
                    List<ProfileChoice> next = choices(available);
                    if (!profileChoices.equals(next)) {
                        ProfileChoice previous = profileChoices.isEmpty() ? null
                                : profileChoices.get(Math.clamp(profile.getSelectedIndex(), 0, profileChoices.size() - 1));
                        profileChoices.clear();
                        profileChoices.addAll(next);
                        profile.setOptions(profileChoices.stream().map(ProfileChoice::label).toList());
                        int selected = previous == null ? -1 : profileChoices.indexOf(previous);
                        profile.setSelectedIndex(selected >= 0 ? selected : profileIndex(profileChoices, remoteVariables.get("VERSION")));
                    }
                    profile.setActive(!profileChoices.isEmpty());
                    preview.acceptOptions(available);
                });
    }

    private static Supplier<List<Setting>> poolSettings(ReScreen screen, PoolCreationPreview preview,
                                                        List<Runnable> cleanup) {
        ServerConfigurationScreen creation = screen instanceof ServerConfigurationScreen owner ? owner : null;
        ResourcePoolScreen resources = creation == null ? null : creation.poolResources();
        PoolAllocationEditor editor = resources == null ? null : resources.poolEditor(preview.view().pool().id());
        ResourceAllocationBarWidget ramBar = new ResourceAllocationBarWidget(preview, editor, PoolAllocationEditor.Resource.RAM,
                id -> creation == null ? id : creation.poolServerName(id));
        ResourceAllocationBarWidget cpuBar = new ResourceAllocationBarWidget(preview, editor, PoolAllocationEditor.Resource.CPU,
                id -> creation == null ? id : creation.poolServerName(id));
        ResourceAllocationBarWidget diskBar = new ResourceAllocationBarWidget(preview, editor, PoolAllocationEditor.Resource.DISK,
                id -> creation == null ? id : creation.poolServerName(id));
        List<ResourceAllocationBarWidget> bars = List.of(ramBar, cpuBar, diskBar);
        boolean[] poolAvailable = {true};
        BooleanSupplier editable = () -> poolAvailable[0] && (creation == null || !creation.poolCreationInFlight())
                && (resources == null || !resources.applyingChanges());
        List<CreationControl> controls = CREATION_RESOURCES.stream().map(resource -> creationSlider(preview, resource, editor, editable)).toList();
        IconButton submit = new IconButton.Builder().size(120, 20).label("Create Server").imagePath("checkmark.png")
                .accentType(ThemeManager.getAccent("nice")).autoWidthOnTextChange(true)
                .onClick(creation == null ? null : creation::submitPoolCreation).build();
        submit.setVisible(creation != null);
        MountableButtonWidget newServer = new MountableButtonWidget.Builder("New Server Resources").addWidget(submit).build();
        newServer.setCursorHoverReactive(false);
        MountableButtonWidget existingEditor = editor == null ? null : new MountableButtonWidget.Builder("Server Changes").build();
        Setting capacity = new Setting.Builder("Pool Capacity").build();
        Setting.Builder allocation = new Setting.Builder("New Server Resources");
        allocation.addRow(new PopupWidget.PopupRow.Builder("", newServer).minHeight(30).build());
        controls.forEach(control -> allocation.addRow("", control.row()));
        Setting serverResources = allocation.build();
        boolean[] refreshing = {false};
        Runnable refresh = () -> {
            if (refreshing[0] || !poolAvailable[0]) return;
            refreshing[0] = true;
            try {
                if (editor != null) {
                    boolean planning = editor.hasChanges() || resources.applyingChanges() || creation != null && creation.poolCreationInFlight();
                    for (PoolAllocationEditor.Resource resource : CREATION_RESOURCES) {
                        preview.limit(resource, editor.previewAvailable(resource));
                        preview.planLimit(resource, planning ? editor.availableAfterChanges(resource) : null);
                    }
                    editor.hold(preview.allocated(PoolAllocationEditor.Resource.RAM),
                            preview.allocated(PoolAllocationEditor.Resource.CPU), preview.allocated(PoolAllocationEditor.Resource.DISK));
                    updateExistingServerRow(existingEditor, resources, editor);
                }
                bars.forEach(ResourceAllocationBarWidget::refresh);
                controls.forEach(control -> control.refresh().run());
                updateCapacityStatus(newServer, submit, preview, creation, resources, editor, !editable.getAsBoolean());
            } finally {
                refreshing[0] = false;
            }
        };
        cleanup.add(preview.watch(refresh));
        if (editor != null) {
            for (ResourceAllocationBarWidget bar : bars) {
                bar.editable(editable);
                bar.onServerEdit((left, right) -> {
                    resources.refreshBars(preview.view().pool().id());
                    resources.updateChangeActions();
                });
            }
            cleanup.add(resources.watchPool(preview.view().pool().id(), view -> {
                if (view == null) {
                    poolAvailable[0] = false;
                    submit.setActive(false);
                    newServer.setName("Resource Pool Is Unavailable");
                    newServer.setDescription("Refresh Pool Capacity Or Reopen Server Creation");
                } else if (!poolAvailable[0] || !preview.view().equals(view)) {
                    poolAvailable[0] = true;
                    editor.accept(view);
                    preview.accept(view);
                    bars.forEach(bar -> bar.setAllocations(view.allocations()));
                    refresh.run();
                }
            }));
            cleanup.add(resources.watchChanges(refresh));
            cleanup.add(() -> editor.hold(BigInteger.ZERO, BigInteger.ZERO, BigInteger.ZERO));
            capacity.addTitleAction("Refresh", resources::refreshPool, "Refresh Pool Capacity", PopupWidget.TitleActionRole.SECONDARY);
            capacity.addTitleAction("Discard", () -> {
                if (resources.hasChanges(preview.view().pool().id())) resources.discardChanges(preview.view().pool().id());
            }, "Discard All Resource Previews", PopupWidget.TitleActionRole.SECONDARY);
        }
        for (ResourceAllocationBarWidget bar : bars) {
            bar.setDetailedLabels(true);
            bar.setHeight(18);
            capacity.addRow(new PopupWidget.PopupRow.Builder("", bar).minHeight(18).build());
        }
        if (existingEditor != null) capacity.addRow(new PopupWidget.PopupRow.Builder("", existingEditor).minHeight(24).build());
        capacity.fitContentHeight();
        serverResources.setChanges(new Setting.Changes() {
            @Override
            public String validate() {
                if (!poolAvailable[0]) return "Resource Pool Is Unavailable";
                return CREATION_RESOURCES.stream().filter(resource -> !preview.canPlan(resource))
                        .map(resource -> "Free " + capacityText(preview.installerMinimum(resource).subtract(preview.planningAvailable(resource)), resource)
                                + " More " + resourceTitle(resource) + " To Create The Server").findFirst()
                        .orElseGet(() -> controls.stream().map(control -> control.failure().get()).filter(value -> !value.isBlank()).findFirst().orElse(""));
            }
        });
        List<Setting> poolSettings = List.of(serverResources, capacity);
        return () -> poolSettings;
    }

    private static void updateCapacityStatus(MountableButtonWidget row, IconButton submit, PoolCreationPreview preview,
                                             ServerConfigurationScreen creation, ResourcePoolScreen resources,
                                             PoolAllocationEditor editor, boolean busy) {
        List<ResourcePoolModels.Allocation> donors = creation == null ? List.of() : creation.poolRamReleaseDonors();
        if (!donors.isEmpty()) {
            ResourcePoolModels.Allocation donor = donors.getFirst();
            String name = resources.poolServerName(donor.serverId());
            row.setName(donors.size() == 1 ? "Waiting For RAM From " + name : "Waiting For RAM From " + donors.size() + " Servers");
            row.setDescription("The New Server Starts Automatically Once RAM Is Free");
            submit.setMessage("Stop " + name);
            submit.setIcon("stop.png");
            submit.setOnClick(() -> resources.stopForRamRelease(donor, creation.poolCreationSettings()));
            submit.setActive(true);
            return;
        }
        List<PoolAllocationEditor.Resource> missing = CREATION_RESOURCES.stream().filter(resource -> !preview.canAllocate(resource)
                || preview.plannedReservation(resource).compareTo(preview.available(resource)) > 0).toList();
        boolean hasPreviews = editor != null && editor.hasChanges();
        boolean pending = busy || editor != null && editor.hasPending();
        boolean ready = creation != null && creation.canSubmitPoolCreation();
        submit.setIcon("checkmark.png");
        submit.setOnClick(creation == null ? null : creation::submitPoolCreation);
        submit.setMessage(pending ? "Creating Server" : hasPreviews ? "Apply And Create Server" : "Create Server");
        submit.setActive(ready && !pending && preview.planPossible() && (!hasPreviews || resources.canApplyChanges(preview.view().pool().id())));
        if (missing.isEmpty() && !hasPreviews && !pending) {
            row.setName("Capacity Ready");
            row.setDescription("");
            return;
        }

        List<String> toRelease = new ArrayList<>();
        List<String> moreNeeded = new ArrayList<>();
        boolean ramMayNeedRestart = false;
        for (PoolAllocationEditor.Resource resource : missing) {
            BigInteger available = preview.available(resource);
            BigInteger projected = editor == null ? available : editor.availableAfterChanges(resource);
            if (projected.compareTo(available) > 0) {
                toRelease.add(capacityText(projected, resource) + " " + resourceTitle(resource));
                ramMayNeedRestart |= resource == PoolAllocationEditor.Resource.RAM;
            }
            BigInteger shortfall = preview.installerMinimum(resource).subtract(projected);
            if (editor != null) shortfall = shortfall.add(editor.deficitAfterChanges(resource));
            if (shortfall.signum() > 0) moreNeeded.add(capacityText(shortfall, resource) + " " + resourceTitle(resource));
        }
        String forecast = toRelease.isEmpty() ? "" : "Projected Free  " + String.join(" • ", toRelease)
                + (ramMayNeedRestart ? "  •  RAM May Stay Reserved Until The Server Stops" : "");
        String shortfall = moreNeeded.isEmpty() ? "" : "Still Needed  " + String.join(" • ", moreNeeded);
        List<String> restart = missing.contains(PoolAllocationEditor.Resource.RAM) && resources != null
                ? preview.view().allocations().stream().filter(ResourcePoolScreen::ramReleaseNeedsStop)
                .map(allocation -> resources.poolServerName(allocation.serverId())).toList() : List.of();
        if (!restart.isEmpty()) {
            row.setName(restart.size() == 1 ? "Stop Or Restart " + restart.getFirst() : "Stop Or Restart Servers To Release RAM");
            row.setDescription(restart.size() == 1 ? "RAM Becomes Free After The Server Stops"
                    : String.join(" • ", restart) + " Must Stop Before Their RAM Becomes Free");
        } else if (pending || !hasPreviews && !toRelease.isEmpty()) {
            row.setName(pending ? "Creating Server" : "Waiting For Capacity To Be Released");
            row.setDescription(forecast.isEmpty() ? "Pool Capacity Updates As Changes Take Effect" : forecast);
        } else if (hasPreviews) {
            row.setName(preview.planPossible() ? "Ready To Apply And Create" : "More Capacity Still Needed");
            if (forecast.isEmpty()) row.setDescription(shortfall.isEmpty() ? "Server Changes Are Applied Before Creation" : shortfall);
            else row.setDescription(shortfall.isEmpty() ? forecast : forecast + "  •  " + shortfall);
        } else {
            row.setName("Free Up Pool Capacity To Create This Server");
            row.setDescription("Reduce An Existing Server’s Allocation In Pool Capacity To Free Space For The New Server");
        }
    }

    private static void updateExistingServerRow(MountableButtonWidget row, ResourcePoolScreen resources, PoolAllocationEditor editor) {
        List<PoolAllocationEditor.Change> changes = editor.changes();
        if (changes.isEmpty()) {
            row.setName("Existing Servers");
            row.setDescription("Drag A Server’s Divider To Change Its Allocation");
            return;
        }
        ResourcePoolModels.Allocation selected = editor.selected();
        String serverId = selected != null && editor.changed(selected.serverId()) ? selected.serverId() : changes.getFirst().serverId();
        ResourcePoolModels.Allocation allocation = editor.allocation(serverId);
        String name = resources.poolServerName(serverId);
        row.setName((resources.applyingChanges() ? "Applying Changes For " : "Preview For ") + name
                + (changes.size() > 1 ? " • " + changes.size() + " Servers Edited" : ""));
        List<String> values = new ArrayList<>();
        for (PoolAllocationEditor.Resource resource : CREATION_RESOURCES) {
            BigInteger before = editor.originalValue(serverId, resource);
            BigInteger after = editor.allocation(allocation, resource);
            if (!before.equals(after)) values.add(resourceTitle(resource) + " " + capacityText(before, resource)
                    + " → " + capacityText(after, resource));
        }
        row.setDescription(String.join(" • ", values));
    }

    private static Supplier<List<Setting>> sharedPoolSettings(PoolCreationPreview preview, List<Runnable> cleanup) {
        List<CreationControl> controls = new ArrayList<>();
        Map<PoolAllocationEditor.Resource, BigInteger> initial = new EnumMap<>(PoolAllocationEditor.Resource.class);
        Setting.Builder resources = new Setting.Builder("Server Resources");
        for (PoolAllocationEditor.Resource resource : List.of(PoolAllocationEditor.Resource.RAM, PoolAllocationEditor.Resource.CPU, PoolAllocationEditor.Resource.DISK)) {
            initial.put(resource, preview.value(resource));
            CreationControl control = creationSlider(preview, resource, null, () -> true);
            controls.add(control);
            resources.addRow("", control.row());
        }
        Setting setting = resources.build();
        setting.setChanges(new Setting.Changes() {
            @Override
            public String validate() {
                String failure = controls.stream().map(control -> control.failure().get()).filter(value -> !value.isBlank()).findFirst().orElse("");
                return !failure.isBlank() ? failure : preview.possible() ? "" : "This Server Needs More Available Capacity During Setup";
            }

            @Override
            public boolean hasPending() {
                return initial.entrySet().stream().anyMatch(entry -> !entry.getValue().equals(preview.value(entry.getKey())))
                        || controls.stream().anyMatch(control -> !control.failure().get().isBlank());
            }
        });
        List<Setting> resident = List.of(setting);
        cleanup.add(preview.watch(() -> controls.forEach(control -> control.refresh().run())));
        return () -> resident;
    }

    private static List<ProfileChoice> choices(ResourcePoolModels.DraftOptions options) {
        List<ProfileChoice> result = new ArrayList<>();
        for (ResourcePoolModels.GameOption game : options.games()) {
            if (!"minecraft:java".equals(game.id())) continue;
            for (ResourcePoolModels.ProfileOption profile : game.profiles()) {
                result.add(new ProfileChoice(game.id(), profile.id(), profile.label()));
            }
        }
        return List.copyOf(result);
    }

    private static int profileIndex(List<ProfileChoice> choices, String minecraftVersion) {
        String image = ReStudioJavaRuntimeResolver.resolveJavaDockerImage(minecraftVersion);
        if (image == null) return 0;
        String profile = switch (image) {
            case ReStudioJavaRuntimeResolver.JAVA_8_IMAGE -> "java8";
            case ReStudioJavaRuntimeResolver.JAVA_16_IMAGE -> "java16";
            case ReStudioJavaRuntimeResolver.JAVA_17_IMAGE -> "java17";
            case ReStudioJavaRuntimeResolver.JAVA_21_IMAGE -> "java21";
            case ReStudioJavaRuntimeResolver.JAVA_25_IMAGE -> "java25";
            default -> "";
        };
        for (int index = 0; index < choices.size(); index++) {
            if (profile.equalsIgnoreCase(choices.get(index).profileId().replace("_", ""))) return index;
        }
        return 0;
    }

    private static CreationControl creationSlider(PoolCreationPreview preview, PoolAllocationEditor.Resource resource,
                                                  PoolAllocationEditor editor, BooleanSupplier editable) {
        String title = resourceTitle(resource);
        boolean cpu = resource == PoolAllocationEditor.Resource.CPU;
        DoubleSliderWidget slider = new DoubleSliderWidget.Builder().size(230, 20).standardDrag(true).textEditing(false)
                .value(preview.fraction(resource)).label(capacityText(preview.value(resource), resource))
                .fineStep(precision(preview, resource))
                .hint("Drag To Change " + title + " • Shift Drag For " + (cpu ? "1%" : "1 MiB") + " Steps").build();
        TextInputWidget input = new TextInputWidget.Builder().text(preview.value(resource).toString())
                .numericOnly(true).size(72, 20).hint("Enter " + title + " In " + (cpu ? "Percent" : "MiB")).build();
        MountableButtonWidget row = new MountableButtonWidget.Builder(title).addWidget(slider).addWidget(input).build();
        row.onLayoutChanged.add(widget -> {
            int space = Math.clamp(widget.getWidth() - input.getWidth() - 112, 40, 230);
            if (slider.getWidth() != space) slider.setWidth(space);
        });
        boolean[] editing = {false};
        Runnable update = () -> {
            BigInteger value = preview.value(resource);
            BigInteger requested = preview.requested(resource);
            BigInteger available = preview.available(resource);
            slider.setLabel(capacityText(value, resource));
            slider.setValue(preview.fraction(resource));
            double step = precision(preview, resource);
            slider.setFineStep(step);
            if (!input.isFocused() && !editing[0]) input.setText(value.toString());
            boolean canEdit = editable.getAsBoolean();
            slider.setActive(canEdit && step > 0);
            input.setActive(canEdit && preview.editLimit(resource).compareTo(PoolCreationPreview.minimum(resource)) >= 0);
            if (!preview.canAllocate(resource)) {
                BigInteger projected = preview.planningAvailable(resource);
                BigInteger deficit = editor == null ? BigInteger.ZERO : editor.deficitAfterChanges(resource);
                String release = projected.compareTo(available) > 0 ? capacityText(projected, resource) + " Projected Free • " : "";
                if (deficit.signum() > 0) release = capacityText(deficit, resource)
                        + (editor.hasChanges() ? " Projected Over Limit • " : " Over Pool Limit • ");
                row.setDescription(capacityText(available, resource) + " Free Now • " + release
                        + capacityText(preview.installerMinimum(resource), resource) + " Required");
            } else if (preview.plannedReservation(resource).compareTo(available) > 0) {
                row.setDescription(capacityText(available, resource) + " Free Now • " + capacityText(preview.planningAvailable(resource), resource)
                        + " Projected Free");
            } else if (requested.compareTo(preview.planningAvailable(resource)) > 0) {
                row.setDescription(capacityText(available, resource) + " Available • " + capacityText(requested, resource) + " Requested");
            } else {
                String setup = preview.reserved(resource).compareTo(value) > 0
                        ? " • " + capacityText(preview.reserved(resource), resource) + " During Setup" : "";
                row.setDescription(capacityText(preview.free(resource), resource) + " Free After Creation" + setup);
            }
        };
        slider.onChange = () -> {
            if (!editable.getAsBoolean()) return;
            preview.propose(resource, slider.getValue());
            input.setFocused(false);
            update.run();
        };
        Supplier<String> failure = () -> {
            try {
                BigInteger value = new BigInteger(input.getText().trim());
                return value.compareTo(PoolCreationPreview.minimum(resource)) < 0 || value.compareTo(preview.planningAvailable(resource)) > 0
                        ? "Set " + title + " Within Available Capacity" : "";
            } catch (NumberFormatException invalid) {
                return "Enter A Whole " + title + " Value";
            }
        };
        input.onChange = () -> {
            if (!editable.getAsBoolean()) return;
            editing[0] = true;
            try {
                if (!preview.set(resource, new BigInteger(input.getText().trim()))) {
                    row.setDescription("Enter A Value Within Available Capacity");
                    return;
                }
                update.run();
            } catch (NumberFormatException invalid) {
                row.setDescription("Enter A Whole MiB Or CPU Percent Value");
            } finally {
                editing[0] = false;
            }
        };
        input.onEnter = () -> {
            String error = failure.get();
            if (!error.isBlank()) {
                row.setDescription(error);
                return;
            }
            input.onChange.run();
            input.setFocused(false);
            update.run();
        };
        update.run();
        return new CreationControl(row, update, failure);
    }

    private static String resourceTitle(PoolAllocationEditor.Resource resource) {
        return switch (resource) {
            case RAM -> "RAM";
            case CPU -> "CPU";
            case DISK -> "Disk";
            case BACKUP -> "Backup Storage";
        };
    }

    private static double precision(PoolCreationPreview preview, PoolAllocationEditor.Resource resource) {
        BigInteger span = preview.editLimit(resource).subtract(PoolCreationPreview.minimum(resource));
        return span.signum() <= 0 ? 0 : 1.0 / span.doubleValue();
    }

    private static String capacityText(BigInteger value, PoolAllocationEditor.Resource resource) {
        if (resource == PoolAllocationEditor.Resource.CPU) return value + "%";
        if (value.signum() > 0 && value.mod(MIB_PER_GIB).signum() == 0) return value.divide(MIB_PER_GIB) + " GiB";
        return value + " MiB";
    }

    private record CreationControl(MountableButtonWidget row, Runnable refresh, Supplier<String> failure) {
    }

    private record ProfileChoice(String gameId, String profileId, String label) {
    }
}
