package redxax.oxy.remotely.host.agents;

import java.io.IOException;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.LinkOption;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

public final class DesktopAgentInstallMain {
    private DesktopAgentInstallMain() { }

    public static void main(String[] arguments) throws Exception {
        if (arguments.length < 3 || arguments.length > 96) throw new IOException("Agent Installer Arguments Are Invalid");
        Path directory = Path.of(arguments[0]);
        if (!directory.isAbsolute() || !Files.isDirectory(directory) || Files.isSymbolicLink(directory)) throw new IOException("Agent Installer Directory Is Invalid");
        Path command = Path.of(arguments[1]);
        if (!command.isAbsolute() || !Files.isRegularFile(command)) throw new IOException("Agent Installer Executable Is Invalid");
        ProcessBuilder builder = new ProcessBuilder(Arrays.asList(arguments).subList(1, arguments.length));
        builder.directory(directory.toFile());
        Map<String, String> environment = builder.environment();
        environment.clear();
        for (String name : List.of("PATH", "SystemRoot", "WINDIR", "COMSPEC", "PATHEXT", "LANG", "LC_ALL")) {
            String value = System.getenv(name);
            if (value != null && value.length() <= 32768) environment.put(name, value);
        }
        Path home = directory.resolve("installer-home");
        Path cache = directory.resolve("installer-cache");
        Path temporary = directory.resolve("installer-tmp");
        Files.createDirectories(home);
        Files.createDirectories(cache);
        Files.createDirectories(temporary);
        environment.put("HOME", home.toString());
        environment.put("USERPROFILE", home.toString());
        environment.put("APPDATA", home.toString());
        environment.put("LOCALAPPDATA", home.toString());
        environment.put("XDG_CONFIG_HOME", home.toString());
        environment.put("XDG_CACHE_HOME", cache.toString());
        environment.put("UV_CACHE_DIR", cache.toString());
        environment.put("UV_PYTHON_DOWNLOADS", "never");
        environment.put("UV_NO_CONFIG", "1");
        environment.put("TMPDIR", temporary.toString());
        environment.put("TMP", temporary.toString());
        environment.put("TEMP", temporary.toString());
        environment.put("CI", "1");
        builder.redirectInput(ProcessBuilder.Redirect.PIPE);
        builder.redirectErrorStream(true);
        Process process = builder.start();
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
        }));
        process.getOutputStream().close();
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        try (InputStream output = process.getInputStream()) {
            byte[] bytes = new byte[8192];
            int count;
            while ((count = output.read(bytes)) != -1) {
                int retained = Math.min(count, 65536 - captured.size());
                if (retained > 0) captured.write(bytes, 0, retained);
            }
        }
        int exit = process.waitFor();
        Files.write(directory.resolve("installer-output"), captured.toByteArray(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
        if (exit == 0) Files.writeString(directory.resolve("installer-ok"), "Complete", StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
        System.exit(exit);
    }
}
