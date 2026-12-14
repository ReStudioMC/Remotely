package redxax.oxy.remotely.agent.ui;

import redxax.oxy.remotely.host.ApplicationHostRegistry;
import redxax.oxy.remotely.host.LocalFiles;
import restudio.rebase.agent.AgentThread;
import restudio.rebase.agent.AgentUpdate;
import restudio.rebase.backend.FileExplorerProviders;
import restudio.rebase.backend.RemotePath;
import restudio.rebase.ui.screens.explorer.FileExplorerScreen;
import restudio.rescreen.platform.Async;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.util.Notification;

import java.net.URI;
import java.util.Locale;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

record AgentLocalFile(String path, int line, boolean folder) {
    private static final Pattern LINE = Pattern.compile("(?:#L(\\d+)(?:C\\d+)?(?:-L?\\d+(?:C\\d+)?)?|:(\\d+)(?::\\d+)?)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern DRIVE = Pattern.compile("^[a-zA-Z]:/");
    private static final Pattern CONTROL = Pattern.compile("[\\p{Cntrl}\\u202a-\\u202e\\u2066-\\u2069]");

    static String workspace(AgentThread thread) {
        if (thread == null) return "";
        AgentThread.Transcript history = thread.transcript();
        if (history != null) {
            for (AgentUpdate update : history.updates().reversed()) {
                if (!update.type().equals("tool_call") || !(update.payload().input() instanceof AgentUpdate.ObjectValue input)
                        || input.fields().containsKey("server") || input.fields().containsKey("tool")
                        || !input.fields().containsKey("command") || !(input.fields().get("cwd") instanceof AgentUpdate.ScalarValue cwd)
                        || !cwd.type().equals("string")) continue;
                String value = cwd.value().replace('\\', '/');
                if (local(value) && RemotePath.of(value).isAbsolute()) return value;
            }
        }
        return thread.snapshot().profile().launch().directory();
    }

    static AgentLocalFile resolve(String value, String workspace) {
        if (value == null || value.isBlank() || value.length() > 8192) return null;
        String path = value.strip().replace('\\', '/');
        if (path.startsWith("<") && path.endsWith(">")) path = path.substring(1, path.length() - 1);
        if (path.startsWith("#") || path.startsWith("?") || path.startsWith("//")) return null;
        if (path.startsWith("/") && DRIVE.matcher(path.substring(1)).find()) path = path.substring(1);
        int line = 0;
        var anchor = LINE.matcher(path);
        if (anchor.find()) {
            try { line = Integer.parseInt(anchor.group(1) == null ? anchor.group(2) : anchor.group(1)); }
            catch (NumberFormatException invalid) { return null; }
            path = path.substring(0, anchor.start());
        }
        try {
            if (path.regionMatches(true, 0, "file:", 0, 5)) {
                if (DRIVE.matcher(path.substring(5)).find()) path = "file:/" + path.substring(5);
                URI uri = URI.create(path.replace(" ", "%20"));
                if (uri.getRawAuthority() != null || uri.getRawQuery() != null || uri.getRawFragment() != null || uri.getPath() == null) return null;
                path = uri.getPath();
            } else if (path.indexOf(':', DRIVE.matcher(path).find() ? 2 : 0) >= 0) return null;
            else if (path.contains("%")) {
                path = URI.create("file:/_" + path.replace(" ", "%20").replace("#", "%23").replace("?", "%3F")).getPath().substring(2);
            }
        } catch (IllegalArgumentException invalid) { return null; }
        path = path.replace('\\', '/');
        if (path.startsWith("/") && DRIVE.matcher(path.substring(1)).find()) path = path.substring(1);
        if (!local(path)) return null;
        RemotePath target = RemotePath.of(path);
        if (!target.isAbsolute()) {
            String base = workspace == null ? "" : workspace.replace('\\', '/');
            if (!local(base)) return null;
            RemotePath root = RemotePath.of(base);
            if (!root.isAbsolute()) return null;
            target = root.resolve(target);
            if (!target.startsWith(root)) return null;
        }
        return new AgentLocalFile(target.value(), line, target.isRoot() || path.endsWith("/") || path.equals("."));
    }

    private static boolean local(String path) {
        return !path.isBlank() && !path.startsWith("//") && !CONTROL.matcher(path).find()
                && path.indexOf(':', DRIVE.matcher(path).find() ? 2 : 0) < 0;
    }

    String name() {
        int start = path.lastIndexOf('/') + 1;
        return start == path.length() ? path : path.substring(start);
    }

    String icon() { return folder ? "folder.png" : image() ? "image.png" : "file.png"; }
    String mime() { return folder ? "" : mime(path); }
    boolean image() { return !mime().isEmpty(); }

    static String mime(String path) {
        if (path == null) return "";
        int dot = path.lastIndexOf('.');
        if (dot < 0) return "";
        return switch (path.substring(dot + 1).toLowerCase(Locale.ROOT)) {
            case "png" -> "image/png";
            case "jpg", "jpeg" -> "image/jpeg";
            case "gif" -> "image/gif";
            case "bmp" -> "image/bmp";
            case "webp" -> "image/webp";
            case "avif" -> "image/avif";
            case "ico" -> "image/x-icon";
            default -> "";
        };
    }

    Async<byte[]> bytes() {
        return ApplicationHostRegistry.current() instanceof LocalFiles files ? files.readImage(path)
                : Async.failed(new UnsupportedOperationException("Local Images Are Unavailable On This Device"));
    }

    void open(Screen screen, boolean reveal, BooleanSupplier current) {
        if (!current.getAsBoolean()) return;
        if (!(ApplicationHostRegistry.current() instanceof LocalFiles files)) {
            new Notification("File Unavailable", "This Device Cannot Open Local Paths", Notification.Type.INFO);
            return;
        }
        Async<Boolean> operation = reveal ? files.reveal(path).thenApply(ignored -> false) : files.isDirectory(path);
        ScreenManager screens = ScreenManager.getInstance();
        operation.whenComplete((directory, failure) -> screens.execute(() -> {
            if (!current.getAsBoolean() || ApplicationHostRegistry.current() != files) return;
            if (failure != null) {
                Notification.error(reveal ? "Could Not Reveal File" : "Could Not Open File", path, failure);
                return;
            }
            if (reveal) return;
            RemotePath target = RemotePath.of(path);
            if (directory) screens.setScreen(new FileExplorerScreen(screen, null, target, null, false, FileExplorerProviders.local()));
            else {
                var provider = FileExplorerProviders.local();
                var result = line > 0 ? FileExplorerProviders.openEditor(screen, null, provider, target.parent(), target, null, line)
                        : FileExplorerProviders.openEditor(screen, null, provider, target.parent(), target, null);
                if (!result.opened()) new Notification("File Unavailable", "This File Cannot Be Opened In The Editor", Notification.Type.INFO);
            }
        }));
    }
}
