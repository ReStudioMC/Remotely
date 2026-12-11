package redxax.oxy.remotely.flow.ui;

import com.google.gson.JsonObject;
import redxax.oxy.remotely.flow.data.ReSyncResourceDragPayload;
import redxax.oxy.remotely.flow.ui.studio.StudioScreen;
import restudio.rescreen.util.Notification;
import restudio.resync.player.HistoryTypeDefinition;

import java.util.List;

public final class HistoryTypeDesignerScreen extends FocusedJsonResourceDesignerScreen {
    public HistoryTypeDesignerScreen(StudioScreen owner, String resourceId, JsonObject resource, String serverId, Object parent) {
        super(owner, ReSyncResourceDragPayload.HISTORY_TYPE_DEFINITION, resourceId, resource, serverId, parent);
    }

    @Override
    protected boolean hasResourceHistory() {
        return true;
    }

    @Override
    protected List<String> editorFields() {
        return List.of("displayName", "description");
    }

    @Override
    protected boolean editorUsesDisplayName() {
        return true;
    }

    @Override
    protected String fieldLabel(String field) {
        return "displayName".equals(field) ? "History Label" : super.fieldLabel(field);
    }

    @Override
    protected String jsonResourceDescription(String field, String label) {
        return switch (field) {
            case "displayName" -> "Name Shown In History And Flow Selectors. Changing The Name Keeps The Same History Type.";
            case "description" -> "Explain When Flows Should Record This Type Of Event.";
            default -> super.jsonResourceDescription(field, label);
        };
    }

    @Override
    protected boolean customCodeField(String field) {
        return "description".equals(field);
    }

    @Override
    protected int customCodeFieldHeight(String field) {
        return "description".equals(field) ? 82 : -1;
    }

    @Override
    protected boolean handleSpecialJsonTextWrite(String field, String value) {
        if (!"displayName".equals(field) && !"description".equals(field)) return false;
        resource.addProperty(field, value == null ? "" : value);
        return true;
    }

    @Override
    protected void save() {
        try {
            HistoryTypeDefinition.from(resource);
        } catch (IllegalArgumentException failure) {
            Notification.error("Check History Type", failure);
            return;
        }
        super.save();
    }
}
