package redxax.oxy.remotely.sunscreen;

import redxax.oxy.remotely.RemotelyClient;
import redxax.oxy.remotely.RemotelyComposition;
import redxax.oxy.remotely.settings.server.BundledServerSettingsRegistry;
import redxax.oxy.remotely.settings.server.PortableYamlServerSettingsMetadataParser;
import redxax.oxy.remotely.settings.server.ServerSettingsRegistryStorage;
import redxax.oxy.remotely.sunscreen.api.PlayerBridge;
import redxax.oxy.remotely.sunscreen.api.Presentation;
import redxax.oxy.remotely.sunscreen.api.SunscreenFrame;
import redxax.oxy.remotely.sunscreen.api.SunscreenFrame.MenuClose;
import redxax.oxy.remotely.sunscreen.api.TextureAtlas;
import redxax.oxy.remotely.ui.server.ServerDetailsScreen;
import redxax.oxy.remotely.util.TaskSchedulers;
import restudio.rebase.backend.DeveloperCapabilityProvider;
import restudio.rebase.backend.DeveloperCapabilityProviders;
import restudio.rebase.backend.FileExplorerProviders;
import restudio.rebase.backend.RemoteFileSystemProvider;
import restudio.rebase.backend.RemotePath;
import restudio.rebase.platform.jvm.JvmTaskScheduler;
import restudio.rebase.ui.screens.editor.FileEditorResolver;
import restudio.rebase.ui.screens.editor.FileEditorScreen;
import restudio.rebase.ui.screens.explorer.FileExplorerScreen;
import restudio.rebase.ui.worldmap.WorldMapScreen;
import restudio.rescreen.config.Config;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.Clock;
import restudio.rescreen.platform.input.ReMouseEvent;
import restudio.rescreen.render.FrameSchedule;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.text.EditableTarget;
import restudio.rescreen.util.HttpUtils;
import restudio.rescreen.util.ResourceManager;
import restudio.rescreen.util.UiTasks;

import java.time.Duration;
import java.util.List;
import java.util.Objects;

public final class SunscreenApplication implements Presentation {
    private static final int TEXT_CLICK_SLOP = 4;
    private static final int NATIVE_TEXT_CONTEXT = 24;
    private final ScreenManager screens = ScreenManager.getInstance();
    private final SunscreenAssets assets = new SunscreenAssets();
    private final SunscreenText text = new SunscreenText(assets);
    private final SunscreenCursor cursor = new SunscreenCursor();
    private final JvmTaskScheduler scheduler = new JvmTaskScheduler();
    private final PlayerBridge bridge;
    private final SunscreenRuntime input;
    private final int width;
    private final int height;
    private final long resources = ResourceManager.getInstance().beginPresentation();
    private PlayerTarget target;
    private SunscreenHost host;
    private RemotelyClient client;
    private SunscreenFrame previous;
    private record TextEntry(Screen screen, EditableTarget target, EditableTarget.State state) {}
    private record TextDraft(int start, int end, String value) {}
    private record TextPress(Screen screen, EditableTarget target, int x, int y) {}
    private record TextClick(TextEntry entry, long readyAt) {}
    private TextEntry entry;
    private TextDraft draft;
    private TextPress pressedText;
    private TextClick clickedText;
    private boolean closed;
    private long assetRevision = -1;
    private RemotePath lastNavigationFolder;
    private int navigationFolderKey;

    public SunscreenApplication(PlayerBridge bridge, int width, int height) {
        if (width <= 0 || height <= 0) throw new IllegalArgumentException("Invalid Presentation Size");
        this.width = width;
        this.height = height;
        this.bridge = bridge;
        input = new SunscreenRuntime(assets, text, bridge, width, height);
        synchronized (this) {
            try {
                initialize();
            } catch (RuntimeException | Error failure) {
                try { close(); }
                catch (RuntimeException | Error cleanup) { failure.addSuppressed(cleanup); }
                throw failure;
            }
        }
    }

    private void initialize() {
        Config.setDesktopModeOverride(false);
        Config.globalScaleFactor = Config.targetScaleFactor = 1;
        screens.installRuntime(input);
        screens.setGuiScale(1, false);
        screens.updateDimensions(width, height);
        UiTasks.setUiThreadChecker(() -> Thread.holdsLock(this));
        UiTasks.setDelayedExecutor((delay, task) -> scheduler.schedule(() -> screens.execute(task), Duration.ofMillis(delay)));
        UiTasks.setBackgroundExecutor(scheduler::execute);
        Async.installExecutor(scheduler::execute, ignored -> Thread.currentThread().interrupt());
        TaskSchedulers.configure(scheduler);
        target = new PlayerTarget(bridge);
        host = new SunscreenHost(bridge, target, text);
        assets.models();
        DeveloperCapabilityProviders.install(new DeveloperCapabilityProviders.Adapter() {
            @Override public DeveloperCapabilityProvider resolve(Object context) { return target.guest().capabilities().developer(context); }
            @Override public DeveloperCapabilityProvider local() { return DeveloperCapabilityProvider.unavailable(); }
            @Override public RemoteFileSystemProvider filesystem(Object context) { return context == target.guest().view() ? target.guest().files() : null; }
        });
        FileExplorerProviders.installScheduler(this, scheduler);
        FileExplorerProviders.installEditorResolver(this, new FileEditorResolver());
        RemotelyComposition composition = RemotelyComposition.builder(host)
                .environment(RemotelyComposition.Environment.SUNSCREEN)
                .platformName("Sunscreen")
                .configManager(new PlayerConfig())
                .scheduler(scheduler)
                .clock(Clock.system())
                .storageBreakdownStore(input.hostActions().persistentStore("storage"), 1_500_000)
                .serverSettingsRegistryStorage(registry -> {
                    BundledServerSettingsRegistry.loadInto(registry, new PortableYamlServerSettingsMetadataParser());
                    return ServerSettingsRegistryStorage.unavailable();
                })
                .serverUiCapabilityProvider(target.guest().capabilities())
                .flowManagerFactory((owner, api) -> null)
                .rootScreenFactory(target::root)
                .build();
        client = new RemotelyClient(composition);
        client.initialize();
    }

    @Override public TextureAtlas assets() { return assets; }

    @Override public synchronized boolean active() {
        return !closed && screens.getCurrentScreen() != null && bridge.active();
    }

    @Override public synchronized SunscreenFrame frame() {
        if (!active()) throw new IllegalStateException("Player Presentation Has Closed");
        screens.processTasks();
        if (screens.getCurrentScreen() == null) return new SunscreenFrame(width, height, List.of());
        long revision = bridge.assetRevision();
        if (revision != assetRevision) {
            assetRevision = revision;
            screens.getCurrentScreen().invalidateScene();
            FrameSchedule.request();
        }
        if (previous != null && FrameSchedule.nextFrameDelayMillis() != 0) return previous;
        FrameSchedule.begin();
        SunscreenDrawContext context = new SunscreenDrawContext(width, height, assets, text);
        try {
            Screen screen = screens.getCurrentScreen();
            if (screen instanceof ServerDetailsScreen details) {
                context.menuNavigation(MenuClose.TERMINAL, 0, MenuClose.WORLD, 0, details.header().getButtonByImagePath("close.png"),
                        target.hasSingleFileRoot() ? details.header().getButtonByImagePath("explorer.png") : null);
            } else if (screen instanceof FileExplorerScreen explorer) {
                int view = target.filesView(explorer);
                if (view != 0) context.menuNavigation(view, folderKey(view, explorer), MenuClose.TERMINAL, 0, explorer.header().getButtonByImagePath("close.png"), null);
            } else if (screen instanceof FileEditorScreen editor) {
                FileExplorerScreen destination = editor.closeDestinationPreview();
                int view = destination == null ? 0 : target.filesView(destination);
                if (view != 0) context.menuNavigation(MenuClose.EDITOR, 0, view, folderKey(view, destination), editor.header().getButtonByImagePath("close.png"), null);
            } else if (screen instanceof WorldMapScreen map && map.closeDestinationPreview() instanceof ServerDetailsScreen) {
                context.menuNavigation(MenuClose.WORLD_MAP, 0, MenuClose.TERMINAL, 0, map.backButton(), null);
            }
            Config.tickTime();
            screens.render(context, input.x, input.y, Config.deltaTime, ScreenManager.RenderMode.SCREEN, false);
            context.cursor(cursor.paint(context));
            previous = context.finish();
            if (screen instanceof ServerDetailsScreen) target.preflightFiles();
            return previous;
        } finally {
            context.close();
            FrameSchedule.end();
        }
    }

    private int folderKey(int view, FileExplorerScreen explorer) {
        if (view != MenuClose.FOLDER) return 0;
        RemotePath path = explorer.collaborationView().path();
        if (!Objects.equals(lastNavigationFolder, path)) {
            lastNavigationFolder = path;
            navigationFolderKey++;
        }
        return navigationFolderKey;
    }

    @Override public synchronized void move(int x, int y) {
        if (!active()) return;
        int previousX = input.x;
        int previousY = input.y;
        input.x = Math.clamp(x, 0, width - 1);
        input.y = Math.clamp(y, 0, height - 1);
        if (previousX == input.x && previousY == input.y) return;
        if (pressedText != null && (Math.abs(input.x - pressedText.x()) > TEXT_CLICK_SLOP
                || Math.abs(input.y - pressedText.y()) > TEXT_CLICK_SLOP)) pressedText = null;
        FrameSchedule.request();
        int dx = input.x - previousX;
        int dy = input.y - previousY;
        Screen screen = screens.getCurrentScreen();
        screens.mouseMoved(screens.inputMouseEvent(this, screen, ReMouseEvent.Action.MOVED, input.x, input.y, -1, dx, dy));
        for (int held : input.buttons) {
            screens.mouseDragged(screens.inputMouseEvent(this, screen, ReMouseEvent.Action.DRAGGED, input.x, input.y, held, dx, dy));
        }
    }

    @Override public synchronized void button(int x, int y, int button, boolean pressed) {
        if (!active()) return;
        move(x, y);
        Screen screen = screens.getCurrentScreen();
        if (pressed && input.buttons.add(button)) {
            clickedText = null;
            EditableTarget editable = button == 0 && input.mods == 0 ? screens.editableTargetAt(input.x, input.y) : null;
            pressedText = editable == null ? null : new TextPress(screen, editable, input.x, input.y);
            screens.mouseClicked(screens.inputMouseEvent(this, screen, ReMouseEvent.Action.PRESSED, input.x, input.y, button, 0, 0));
        } else if (!pressed && input.buttons.remove(button)) {
            screens.mouseReleased(screens.inputMouseEvent(this, screen, ReMouseEvent.Action.RELEASED, input.x, input.y, button, 0, 0));
            if (button == 0) requestClickedText();
        }
    }

    private void requestClickedText() {
        TextPress clicked = pressedText;
        pressedText = null;
        if (clicked == null || input.mods != 0 || clicked.screen() != screens.getCurrentScreen()) return;
        EditableTarget target = clicked.target();
        if (target != screens.focusedEditableTarget() || target != screens.editableTargetAt(input.x, input.y) || !target.opensTextEntryOnClick()) return;
        EditableTarget.State state = target.editableState();
        if (state.readOnly() || state.selectionStart() != state.selectionEnd() && (input.x != clicked.x() || input.y != clicked.y())) return;
        long ready = System.nanoTime() + target.textEntryClickDelayMillis() * 1_000_000L;
        clickedText = new TextClick(new TextEntry(clicked.screen(), target, state), ready);
    }

    @Override public synchronized void scroll(int x, int y, double amount) {
        if (!active() || !Double.isFinite(amount)) return;
        pressedText = null;
        clickedText = null;
        move(x, y);
        screens.mouseScrolled(screens.inputScrollEvent(this, screens.getCurrentScreen(), input.x, input.y, 0, amount).boundedWheel());
    }

    @Override public synchronized void key(int key, int modifiers, boolean pressed) {
        if (!active()) return;
        input.mods = modifiers;
        Screen screen = screens.getCurrentScreen();
        if (pressed) {
            pressedText = null;
            clickedText = null;
            boolean repeat = !input.keys.add(key);
            screens.keyPressed(screens.inputKeyPressedEvent(this, screen, key, 0, modifiers, repeat));
        } else {
            input.keys.remove(key);
            screens.keyReleased(screens.inputKeyReleasedEvent(this, screen, key, 0, modifiers));
        }
    }

    @Override public synchronized boolean editing() {
        EditableTarget focus = active() ? screens.focusedEditableTarget() : null;
        return focus != null && !focus.editableState().readOnly();
    }

    @Override public synchronized boolean beginRequestedText() {
        TextClick requested = clickedText;
        if (requested == null || System.nanoTime() - requested.readyAt() < 0) return false;
        clickedText = null;
        if (!active()) return false;
        TextEntry picked = requested.entry();
        EditableTarget focus = screens.focusedEditableTarget();
        if (focus != picked.target() || !matches(picked, focus, focus.editableState())) return false;
        openText(picked);
        return true;
    }

    @Override public synchronized boolean beginText() {
        clickedText = null;
        pressedText = null;
        entry = null;
        draft = null;
        EditableTarget focus = active() ? screens.focusedEditableTarget() : null;
        if (focus == null) return false;
        EditableTarget.State state = focus.editableState();
        if (state.readOnly()) return false;
        openText(new TextEntry(screens.getCurrentScreen(), focus, state));
        return true;
    }

    private void openText(TextEntry started) {
        entry = started;
        EditableTarget.State state = started.state();
        int start = Math.min(state.selectionStart(), state.selectionEnd());
        int end = Math.max(state.selectionStart(), state.selectionEnd());
        if (state.retained() && start == end && state.kind() != EditableTarget.Kind.PASSWORD) {
            while (start > 0 && end - start < NATIVE_TEXT_CONTEXT) {
                int character = state.value().codePointBefore(start);
                if (character < 32 || character == 127 || character == '§' || end - start + Character.charCount(character) > NATIVE_TEXT_CONTEXT) break;
                start -= Character.charCount(character);
            }
        }
        draft = state.retained() ? new TextDraft(start, end,
                state.selectionStart() == state.selectionEnd() ? state.value().substring(start, end) : "") : null;
    }

    @Override public synchronized String textSeed() {
        return draft == null ? "" : draft.value();
    }

    @Override public synchronized void updateText(String value) {
        TextEntry started = entry;
        TextDraft prior = draft;
        if (!active() || started == null || prior == null || value == null || value.equals(prior.value())) return;
        EditableTarget focus = screens.focusedEditableTarget();
        if (focus != started.target()) return;
        EditableTarget.State state = focus.editableState();
        if (!matches(started, focus, state)) return;

        String old = state.value();
        int prefix = 0;
        int suffix = 0;
        if (state.selectionStart() == state.selectionEnd()) {
            int shared = Math.min(prior.end() - prior.start(), value.length());
            while (prefix < shared && old.charAt(prior.start() + prefix) == value.charAt(prefix)) prefix++;
            if (prefix > 0 && Character.isHighSurrogate(value.charAt(prefix - 1))) prefix--;
            while (suffix < shared - prefix && old.charAt(prior.end() - suffix - 1) == value.charAt(value.length() - suffix - 1)) suffix++;
            if (suffix > 0 && Character.isLowSurrogate(value.charAt(value.length() - suffix))) suffix--;
        }
        int cursor = prior.start() + value.length() - suffix;
        focus.replaceEditableRange(prior.start() + prefix, prior.end() - suffix, value.substring(prefix, value.length() - suffix), cursor, cursor);
        EditableTarget.State updated = focus.editableState();
        int end = prior.end() + updated.value().length() - old.length();
        if (end < prior.start() || end > updated.value().length()) return;
        entry = new TextEntry(started.screen(), focus, updated);
        draft = new TextDraft(prior.start(), end, value);
        FrameSchedule.request();
    }

    private boolean matches(TextEntry prior, EditableTarget focus, EditableTarget.State state) {
        return !state.readOnly() && prior.screen() == screens.getCurrentScreen() && prior.target() == focus
                && prior.state().selectionStart() == state.selectionStart() && prior.state().selectionEnd() == state.selectionEnd()
                && prior.state().value().equals(state.value());
    }

    @Override public synchronized void text(String value) {
        TextEntry started = entry;
        if (draft != null) {
            updateText(value);
            entry = null;
            draft = null;
            return;
        }
        entry = null;
        if (!active() || value == null || value.isEmpty()) return;
        EditableTarget focus = screens.focusedEditableTarget();
        if (focus == null) return;
        EditableTarget.State state = focus.editableState();
        if (state.readOnly() || started != null && !matches(started, focus, state)) return;
        int start = Math.min(state.selectionStart(), state.selectionEnd());
        int end = Math.max(state.selectionStart(), state.selectionEnd());
        int cursor = start + value.length();
        focus.replaceEditablePaste(start, end, value, cursor, cursor);
        FrameSchedule.request();
    }

    @Override public synchronized void close() {
        if (closed) return;
        closed = true;
        entry = null;
        draft = null;
        pressedText = null;
        clickedText = null;
        try {
            if (host != null) host.closing();
            screens.setPresentationActive(false);
            screens.setScreen(null);
        } finally {
            try {
                if (target != null) target.close();
            } finally {
                try {
                    Async.installExecutor(Runnable::run, ignored -> Thread.currentThread().interrupt());
                    if (client != null) {
                        if (client.getSessionManager() != null) client.getSessionManager().shutdownAll();
                        host.release(client);
                    }
                } finally {
                    ResourceManager.getInstance().endPresentation(resources);
                    try {
                        assets.images().clearCaches();
                        assets.closeModels();
                    } finally {
                        try { text.close(); }
                        finally {
                            scheduler.close();
                            HttpUtils.closeImageWorkers();
                            previous = null;
                        }
                    }
                }
            }
        }
    }
}
