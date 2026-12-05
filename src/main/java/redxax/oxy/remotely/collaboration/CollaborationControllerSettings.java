package redxax.oxy.remotely.collaboration;

import com.google.gson.JsonObject;
import restudio.rebase.controller.ControllerOperation;
import restudio.rebase.controller.ControllerRequest;
import restudio.rebase.settings.ControllerSettingsWire;
import restudio.rebase.settings.ControllerSettingsModels;
import restudio.rescreen.platform.Async;

import java.util.Objects;
import java.util.UUID;

final class CollaborationControllerSettings {
    private final CollaborationGuestTarget guest;
    CollaborationControllerSettings(CollaborationGuestTarget guest) { this.guest = Objects.requireNonNull(guest); }

    Async<Void> rename(String name) {
        String selected = name == null ? "" : name.trim();
        if (selected.isEmpty() || selected.length() > 128) return Async.failed(new IllegalArgumentException("Server Name Is Invalid"));
        return guest.controller().ready().thenCompose(ignored -> guest.settings().snapshot()).thenCompose(snapshot -> {
            var before = snapshot.values();
            if (selected.equals(before.name())) {
                guest.applySettings(snapshot);
                return Async.completed(null);
            }
            var after = new ControllerSettingsModels.Values(selected, before.version(), before.software(), before.build(), before.loader(),
                    before.loaderVersion(), before.settings());
            return save(new ControllerSettingsModels.Change(snapshot.revision(), before, after, false, false)).thenApply(ignored -> null);
        });
    }

    Async<JsonObject> request(String action, JsonObject arguments) {
        return guest.controller().ready().thenCompose(ignored -> {
            if (action.equals("settings.save")) {
                if (!arguments.has("expectedRevision")) throw new IllegalArgumentException("Reload The Configuration Before Saving");
                return save(ControllerSettingsWire.change(arguments, arguments.get("expectedRevision").getAsString()));
            }
            if (!action.equals("settings.read")) throw new UnsupportedOperationException("Shared Settings Action Is Unavailable");
            if (arguments.has("catalog")) return guest.settings().catalog(ControllerSettingsWire.catalog(arguments)).thenApply(ControllerSettingsWire::catalog);
            if (arguments.has("refreshJava")) {
                if (!arguments.get("refreshJava").isJsonPrimitive() || !arguments.get("refreshJava").getAsJsonPrimitive().isBoolean()
                        || !arguments.get("refreshJava").getAsBoolean()) throw new IllegalArgumentException("Runtime Refresh Is Invalid");
                return guest.settings().refreshJava(UUID.randomUUID().toString()).thenCompose(this::committed);
            }
            if (arguments.size() != 0) throw new IllegalArgumentException("Shared Settings Request Is Invalid");
            return guest.settings().snapshot().thenApply(this::snapshot);
        });
    }

    private Async<JsonObject> save(ControllerSettingsModels.Change change) {
        return guest.settings().save(UUID.randomUUID().toString(), change).thenCompose(this::committed);
    }

    private Async<JsonObject> committed(ControllerOperation operation) {
        ControllerRequest request = new ControllerRequest(operation.scope().requestNamespace(), operation.id());
        return guest.operations().await(operation.scope(), operation, request, ignored -> {}).thenCompose(value -> {
            if (value.state() != ControllerOperation.State.SUCCEEDED) return Async.failed(new IllegalStateException(value.detail()));
            guest.invalidateController();
            return guest.controller().ready().thenCompose(ignored -> guest.settings().snapshot()).thenApply(this::snapshot);
        });
    }

    private JsonObject snapshot(ControllerSettingsModels.Snapshot value) {
        guest.applySettings(value);
        return ControllerSettingsWire.snapshot(value);
    }
}
