package redxax.oxy.remotely.servercontroller;

import restudio.rebase.restudio.ReStudioEnvironment;

import java.io.IOException;
import java.net.URI;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Locale;
import java.util.Properties;

public final class LinkSettings {
    private LinkSettings() {}

    public static URI apiOrigin(Path state) {
        String override = System.getenv("REMOTELY_SERVER_API");
        if (override != null && !override.isBlank()) {
            try {
                return URI.create(override.strip());
            } catch (IllegalArgumentException invalid) {
                throw new IllegalArgumentException("Invalid REMOTELY_SERVER_API URL");
            }
        }

        Path config = state.resolve("config.properties");
        Properties settings = new Properties();
        try {
            Files.createDirectories(state);
            try {
                Files.writeString(config, "environment=production\n", StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            } catch (FileAlreadyExistsException existing) {
                try (var reader = Files.newBufferedReader(config)) {
                    settings.load(reader);
                }
            }
        } catch (IOException | IllegalArgumentException failure) {
            throw new IllegalStateException("Could Not Read Or Create RemotelyLink Config At " + config, failure);
        }

        String environment = settings.getProperty("environment", "production").strip().toLowerCase(Locale.ROOT);
        return switch (environment) {
            case "production" -> URI.create(ReStudioEnvironment.PRODUCTION.middlewareUrl());
            case "staging" -> URI.create(ReStudioEnvironment.DEVELOPMENT.middlewareUrl());
            default -> throw new IllegalArgumentException("Set environment To production Or staging In " + config);
        };
    }
}
