package redxax.oxy.remotely.ssh;

import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import restudio.rebase.controller.ControllerCatalogue;
import restudio.rebase.settings.ControllerSettingsModels.CatalogPage;
import restudio.rebase.settings.ControllerSettingsModels.CatalogRequest;
import restudio.rebase.settings.ControllerSettingsModels.Change;
import restudio.rebase.settings.ControllerSettingsModels.Read;
import restudio.rebase.settings.ControllerSettingsWire;
import restudio.rescreen.platform.Async;

import java.util.function.Supplier;

public final class SshHostSettings {
    private static final String SETTINGS = "controller.settings.";

    private SshHostSettings() { }

    public static boolean supports(ControllerCatalogue catalogue, String action) {
        return switch (action) {
            case "settings.read" -> SshHostServers.operation(catalogue, SETTINGS + "read") != null;
            case "settings.write" -> supports(catalogue, "settings.read") && SshHostServers.operation(catalogue, SETTINGS + "save") != null;
            default -> false;
        };
    }

    public static Async<JsonObject> request(SshHostRepairs.Target target, boolean writable,
                                            String action, JsonObject arguments, Supplier<Async<SshHostRepairs.Target>> refreshed) {
        if ("settings.save".equals(action)) {
            if (!writable) return Async.failed(new SecurityException("Changing Controller Settings Is Unavailable"));
            String revision = arguments.get("expectedRevision") instanceof JsonPrimitive value && value.isString() ? value.getAsString() : "";
            Change change = ControllerSettingsWire.change(arguments, revision);
            return target.settle("settings", "settings.save", SETTINGS + "save", change, Change.class)
                    .thenAccept(SshHostRepairs::requireSuccess).thenCompose(ignored -> refreshed.get())
                    .thenCompose(SshHostRepairs.Target::settings).thenApply(ControllerSettingsWire::snapshot);
        }
        if (!"settings.read".equals(action)) return Async.failed(new IllegalArgumentException("Unknown Controller Settings Action"));
        if (arguments.has("catalog")) {
            return target.read().read(SETTINGS + "catalog", ControllerSettingsWire.catalog(arguments), CatalogRequest.class, CatalogPage.class)
                    .thenApply(ControllerSettingsWire::catalog);
        }
        if (arguments.has("refreshJava")) {
            return target.settle("settings", "settings.java.refresh", SETTINGS + "refresh-java", new Read(""), Read.class)
                    .thenAccept(SshHostRepairs::requireSuccess).thenCompose(ignored -> target.settings()).thenApply(ControllerSettingsWire::snapshot);
        }
        return target.settings().thenApply(ControllerSettingsWire::snapshot);
    }
}
