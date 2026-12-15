package redxax.oxy.remotely.servercontroller;

import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Locale;
import java.util.Properties;

record LinkSettings(URI origin, boolean autoUpdate) {
    private static final String USAGE = "remotely settings environment staging|production|prod|auto Or remotely settings autoUpdate true|false";
    private static final String OVERRIDE = System.getenv("REMOTELY_SERVER_API");

    static LinkSettings load(Path state, String filename) throws IOException {
        return resolve(read(state.resolve("config.properties")), filename);
    }

    private static LinkSettings resolve(Properties settings, String filename) {
        URI api;
        if (overridden()) {
            try {
                api = URI.create(OVERRIDE.strip());
            } catch (IllegalArgumentException invalid) {
                throw new IllegalArgumentException("Invalid REMOTELY_SERVER_API URL");
            }
            if (!"https".equalsIgnoreCase(api.getScheme()) || api.getHost() == null || api.getRawUserInfo() != null
                    || api.getRawQuery() != null || api.getRawFragment() != null) throw new IllegalArgumentException("Invalid REMOTELY_SERVER_API URL");
        } else {
            var source = switch (environment(settings.getProperty("environment", "auto"))) {
                case "auto" -> filename.toLowerCase(Locale.ROOT).contains("test") ? LinkReleases.Source.STAGING : LinkReleases.Source.PRODUCTION;
                case "production" -> LinkReleases.Source.PRODUCTION;
                default -> LinkReleases.Source.STAGING;
            };
            api = source.origin();
        }
        return new LinkSettings(api.resolve("/"), autoUpdate(settings.getProperty("autoUpdate", "true")));
    }

    private static boolean overridden() {
        return OVERRIDE != null && !OVERRIDE.isBlank();
    }

    private static String environment(String value) {
        return switch (value.strip().toLowerCase(Locale.ROOT)) {
            case "auto" -> "auto";
            case "production", "prod" -> "production";
            case "staging" -> "staging";
            default -> throw new IllegalArgumentException("Invalid Environment");
        };
    }

    private static boolean autoUpdate(String value) {
        return switch (value.strip().toLowerCase(Locale.ROOT)) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalArgumentException("Invalid Auto Update Value");
        };
    }

    static String command(Path state, String filename, String[] parts, LinkSettings startup) throws IOException {
        Path config = state.resolve("config.properties");
        Properties settings = read(config);
        boolean edit = parts.length == 4;
        if (edit) {
            try {
                switch (parts[2].toLowerCase(Locale.ROOT)) {
                    case "environment" -> settings.setProperty("environment", environment(parts[3]));
                    case "autoupdate" -> settings.setProperty("autoUpdate", Boolean.toString(autoUpdate(parts[3])));
                    default -> { return USAGE; }
                }
            } catch (IllegalArgumentException invalid) {
                return invalid.getMessage() + ". Use " + USAGE;
            }
            save(config, settings);
        } else if (parts.length != 2) return USAGE;

        String selected = settings.getProperty("environment", "auto").strip().toLowerCase(Locale.ROOT);
        String updates = settings.getProperty("autoUpdate", "true").strip().toLowerCase(Locale.ROOT);
        String message = (edit ? "Saved " : "Configured ") + "environment=" + display(selected) + ", autoUpdate=" + display(updates) + ". ";
        LinkSettings next = null;
        try {
            next = resolve(settings, filename);
            if (overridden()) message += "REMOTELY_SERVER_API Overrides The Environment. ";
            else if (selected.equals("auto")) message += "Using The JAR Filename. ";
            message += (next.equals(startup) ? "Active " : "On Restart ") + next.describe() + ".";
        } catch (IllegalArgumentException invalid) {
            message += invalid.getMessage() + ".";
        }
        if (startup == null) message += " Startup Settings Unavailable.";
        else if (!startup.equals(next)) message += " Active " + startup.describe() + ".";
        if (edit && next != null && !next.equals(startup)) message += " Restart The Server To Apply.";
        return edit && next != null ? message : message + " Use " + USAGE;
    }

    private static String display(String value) {
        return value.matches("[a-z]{1,16}") ? value : "Invalid";
    }

    private String describe() {
        var source = LinkReleases.Source.select(origin);
        return (source == null ? "custom" : source.cache()) + ", autoUpdate=" + (source != null && autoUpdate);
    }

    private static Properties read(Path config) throws IOException {
        Path state = config.getParent();
        Files.createDirectories(state);
        if (!Files.isDirectory(state, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Invalid RemotelyLink State Directory");
        Properties settings = new Properties();
        try {
            Files.writeString(config, "environment=auto\nautoUpdate=true\n", StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            settings.setProperty("environment", "auto");
            settings.setProperty("autoUpdate", "true");
        } catch (FileAlreadyExistsException existing) {
            if (!Files.isRegularFile(config, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Invalid RemotelyLink Configuration");
            try (var reader = new InputStreamReader(Files.newInputStream(config, LinkOption.NOFOLLOW_LINKS), StandardCharsets.UTF_8)) {
                settings.load(reader);
            }
        }
        return settings;
    }

    private static void save(Path config, Properties settings) throws IOException {
        Path temporary = Files.createTempFile(config.getParent(), ".config-", ".tmp");
        try {
            try (var writer = Files.newBufferedWriter(temporary, StandardCharsets.UTF_8, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                settings.store(writer, null);
            }
            if (!Files.isRegularFile(config, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Invalid RemotelyLink Configuration");
            Files.move(temporary, config, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }
}
