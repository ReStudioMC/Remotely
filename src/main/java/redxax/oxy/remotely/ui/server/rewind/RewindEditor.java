package redxax.oxy.remotely.ui.server.rewind;

import redxax.oxy.remotely.RemotelyClient;
import redxax.oxy.remotely.ui.server.ServerConfigurationTarget;
import redxax.oxy.remotely.ui.server.ServerRewindScreen;
import redxax.oxy.remotely.ui.server.ServerScreenHost;
import restudio.rebase.backend.FileSpace;
import restudio.rebase.backend.RemotePath;
import restudio.rebase.backend.feature.RewindFeature;
import restudio.rebase.rewind.RewindFeatures;
import restudio.rebase.ui.screens.editor.FileEditorScreen;
import restudio.rebase.ui.screens.editor.FileEditorScreen.FileTarget;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.rescreen.TabsManager;
import restudio.rescreen.ui.widgets.SquareButtonWidget;

import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

public final class RewindEditor implements AutoCloseable {
    private final RemotelyClient client;
    private final AutoCloseable registration;
    private final Set<Binding> bindings = new HashSet<>();
    private boolean closed;

    public RewindEditor(RemotelyClient client) {
        this.client = Objects.requireNonNull(client, "client");
        registration = FileEditorScreen.registerExtension(this::mount);
    }

    private FileEditorScreen.Extension mount(FileEditorScreen editor) {
        if (closed || client != RemotelyClient.INSTANCE) return null;
        ServerScreenHost host = client.getHost().serverScreenHost(client);
        ServerConfigurationTarget target = host.configurationTarget(editor.getInstanceContext());
        RewindFeature feature = RewindFeatures.forTarget(target.raw(), target.id());
        if (!feature.capability().available()) return null;
        ServerScreenHost.StorageFiles files = host.storageFiles(target.raw());
        FileSpace space = FileSpace.from(files.provider());
        if (space == null) return null;
        Binding binding = new Binding(editor, host, target, feature, files.root(), space);
        bindings.add(binding);
        return binding;
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        try { registration.close(); }
        catch (Exception failure) { throw new IllegalStateException("File History Could Not Close", failure); }
        finally { for (Binding binding : List.copyOf(bindings)) binding.close(); }
    }

    private final class Binding implements FileEditorScreen.Extension {
        private final FileEditorScreen editor;
        private final ServerScreenHost host;
        private final ServerConfigurationTarget target;
        private final RewindFeature feature;
        private final String serverId;
        private final String backendType;
        private final RemotePath root;
        private final FileSpace space;
        private final String session;
        private final String account;
        private final Object api;
        private final SquareButtonWidget button;
        private FileTarget file;
        private String path;
        private boolean disposed;

        private Binding(FileEditorScreen editor, ServerScreenHost host, ServerConfigurationTarget target,
                        RewindFeature feature, RemotePath root, FileSpace space) {
            this.editor = editor;
            this.host = host;
            this.target = target;
            this.feature = feature;
            serverId = target.id();
            backendType = target.backendType();
            this.root = root;
            this.space = space;
            session = host.authenticationSession();
            account = host.hostedNetworkAccount();
            api = client.getApiClient();
            button = new SquareButtonWidget.Builder().imagePath("Rewind.png").hint("File History")
                    .onClick(() -> open(editor.activeFile())).build();
            button.setVisible(false);
            editor.header().tools(button);
        }

        private boolean active() {
            return !closed && !disposed && client == RemotelyClient.INSTANCE && feature.capability().available()
                    && Objects.equals(serverId, target.id()) && Objects.equals(backendType, target.backendType())
                    && Objects.equals(session, host.authenticationSession()) && Objects.equals(account, host.hostedNetworkAccount()) && api == client.getApiClient();
        }

        private String relative(FileTarget value) {
            if (value == null || value.provider() == null || value.path() == null || !active()
                    || !space.equals(FileSpace.from(value.provider())) || !value.path().startsWith(root)) return null;
            String relative = root.relativize(value.path()).asString();
            if (relative.equals(".") || relative.getBytes(StandardCharsets.UTF_8).length > 256 || relative.split("/").length > 12
                    || relative.chars().anyMatch(character -> Character.isISOControl(character) || "\\:*?[]{}!".indexOf(character) >= 0)) return null;
            for (String component : relative.split("/")) if (component.isEmpty() || component.equals(".") || component.equals("..")) return null;
            return relative;
        }

        @Override
        public void tick() {
            FileTarget next = editor.activeFile();
            if (!Objects.equals(file, next)) {
                file = next;
                path = relative(next);
            }
            boolean visible = active() && path != null;
            editor.header().setButtonVisible(button, visible);
            button.setActive(visible);
        }

        @Override
        public void fileMenu(FileTarget value, TabsManager.TabMenu menu) {
            if (relative(value) != null) menu.action("File History", "Rewind.png", () -> open(value), "");
        }

        private void open(FileTarget value) {
            String selected = relative(value);
            if (selected == null || !ScreenManager.getInstance().isScreenActive(editor)) return;
            if (!editor.isNavigationEnabled()) editor.enableNavigation();
            ServerRewindScreen history = new ServerRewindScreen(editor, client, target.id(), feature);
            history.openFileHistory(selected);
            ScreenManager.getInstance().navigate(editor, history);
        }

        @Override
        public void close() {
            if (disposed) return;
            disposed = true;
            editor.header().remove(button);
            button.setActive(false);
            bindings.remove(this);
        }
    }
}
