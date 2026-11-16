package redxax.oxy.remotely.flow.ui;

import restudio.resync.flow.identity.ServerResourceLocator;

import java.util.Map;

public final class ResourceIcons {
    private static final Map<String, String> ICONS = Map.ofEntries(
        Map.entry("automation_definition_workspace", "resources.png"), Map.entry("flow", "flow.png"), Map.entry("function", "json.png"),
        Map.entry("command", "terminal.png"), Map.entry("custom_content", "content.png"), Map.entry("gui", "fullPanel.png"),
        Map.entry("scoreboard", "panel.png"), Map.entry("tab", "topPanel.png"), Map.entry("chat", "chat.png"),
        Map.entry("component_builder", "item.png"), Map.entry("motd_profile", "hi.png"), Map.entry("message_rule", "edit.png"),
        Map.entry("recipe_definition", "crafting.png"), Map.entry("text_template", "text.png"), Map.entry("advancement_tree", "advancement.png"),
        Map.entry("dialog", "VanillaButton.png"), Map.entry("trade_profile", "trade.png"), Map.entry("npc_definition", "steve.png"),
        Map.entry("nametag_definition", "text.png"), Map.entry("history_type_definition", "history.png"), Map.entry("loot_table", "flow.png"),
        Map.entry("worldgen", "map.png"), Map.entry("world", "earth.png"), Map.entry("variable_definition", "snippets.png"),
        Map.entry("timer_definition", "history.png"), Map.entry("schedule_definition", "calendar.png"));

    private ResourceIcons() {
    }

    public static String forType(String type) {
        return ICONS.getOrDefault(type, "flow.png");
    }

    public static String forResource(ServerResourceLocator resource, String fallback) {
        if (resource == null || !"restudio.resync".equals(resource.owner().value())) return fallback;
        return ICONS.getOrDefault(resource.resourceType().value(), fallback);
    }
}
