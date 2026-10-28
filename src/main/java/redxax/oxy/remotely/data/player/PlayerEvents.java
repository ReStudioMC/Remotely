package redxax.oxy.remotely.data.player;

import redxax.oxy.remotely.data.flow.player.PlayerEventRecord;
import restudio.rebase.backend.player.PlayerHistory;

import java.util.List;
import java.util.Locale;
import java.util.Map;

public final class PlayerEvents {
    public static String type(PlayerEventRecord event) {
        String category = event.getCategory() == null ? "" : event.getCategory().strip().toUpperCase(Locale.ROOT);
        String type = event.getType() == null ? "" : event.getType().strip().toUpperCase(Locale.ROOT);
        if (category.equals("CUSTOM") && event.getData().get("historyTypeId") instanceof String id && !id.isBlank()) return "history_type_definition:" + id;
        if (category.equals("CHAT") && type.equals("MESSAGE")) return "CHAT";
        if (category.equals("COMMAND") && type.equals("EXECUTE")) return "COMMAND";
        if (category.equals("STATE") && type.equals("JOIN")) return "JOIN";
        if (category.equals("STATE") && type.equals("QUIT")) return "LEAVE";
        if (category.isBlank() || category.equals(type)) return type.isBlank() ? "EVENT" : type;
        return type.isBlank() ? category : category + "_" + type;
    }

    public static String title(PlayerEventRecord event) {
        return type(event).startsWith("history_type_definition:") && event.getData().get("historyTypeName") instanceof String value ? value : "";
    }

    public static String detail(PlayerEventRecord event) {
        String type = type(event);
        Map<String, Object> data = event.getData();
        if (type.equals("COMMAND")) {
            String command = data.get("command") instanceof String value ? value : "";
            String arguments = data.get("args") instanceof String value ? value : "";
            return PlayerHistory.commandDetail(command + (arguments.isBlank() ? "" : " " + arguments), true);
        }
        if (type.equals("CHAT") && !data.containsKey("message")) {
            Object length = data.get("length");
            return "Chat Text Was Not Captured" + (length == null ? "" : " · " + length + " Characters");
        }
        for (String key : List.of("message", "details", "reason")) {
            Object value = data.get(key);
            if (value != null) return String.valueOf(value);
        }
        return data.entrySet().stream().filter(entry -> entry.getValue() != null).limit(4)
                .map(entry -> entry.getKey().replace('_', ' ') + ": " + entry.getValue()).reduce((left, right) -> left + " · " + right).orElse("Tracked Player Event");
    }

    private PlayerEvents() {}
}
