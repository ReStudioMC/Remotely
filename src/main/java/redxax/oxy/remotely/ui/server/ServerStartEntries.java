package redxax.oxy.remotely.ui.server;

import redxax.oxy.remotely.config.SettingsScreenFactory;
import restudio.rebase.backend.feature.ServerSettingsFeature;
import redxax.oxy.remotely.settings.server.ServerSettingsPack;
import redxax.oxy.remotely.settings.server.ServerSettingsDocument;
import redxax.oxy.remotely.settings.server.ServerSettingsField;
import redxax.oxy.remotely.settings.server.ServerSettingsSnapshot;
import restudio.rebase.settings.controllers.AppearanceSettingsController;
import restudio.rescreen.ui.desktop.StartEntry;
import restudio.rescreen.util.Identifier;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;

final class ServerStartEntries {
    private static final Map<String, List<String>> GLOBAL_OPTIONS = Map.ofEntries(
            Map.entry("Appearance", List.of("Text Shadow", AppearanceSettingsController.UNIFIED_ENTRIES, "Desktop Mode", "Cover Minecraft Panorama", "Enable Wallpaper", "Wallpaper Source", "Custom Image Path", "Random Panoramas", "Panorama Version", "Panorama Speed", "Panorama Blur", "Enable Animations", "Scroll Speed", "Console Scroll Speed", "Movement Speed", "Scale Speed", "Scale Factor", "Expand Speed", "Enable Custom Mouse", "Mouse Size", "Tail Size", "Tail Follow Speed")),
            Map.entry("Theme", List.of("Current Theme", "Control Style", "Theme Actions", "Preview", "Default Accent")),
            Map.entry("Sounds", List.of("Sound Effects", "Master Volume", "Pitch Variation")),
            Map.entry("Servers", List.of("Scan For Servers", "Use Custom Reverse Proxy", "Reverse Proxy Host", "Reverse Proxy User", "Terminal Code Suggestions", "Precreate Quick Server", "Keep Running", "Auto Restart", "Mirror Mods")),
            Map.entry("Storage", List.of("Instances Path", "Migrate Existing Instances")),
            Map.entry("Discord", List.of("Enabled", "Idle Timeout Minutes", "Details Override", "State Override")),
            Map.entry("Pack Content", List.of("Glyph Previews")),
            Map.entry("LSP", List.of("Enable LSP", "Managed Support", "Ask Before Download", "Prompt When Needed", "Show Status Details", "Show Problem Summary")),
            Map.entry("Minecraft Assets", List.of("Enable Minecraft Assets", "Managed Assets", "Auto Download", "Ask Before Download", "Version Target")),
            Map.entry("File Explorer", List.of("Use Custom File Explorer", "Default Sort", "Remember Last Sort", "Sort Per Tab", "Open On Double Click")),
            Map.entry("Resources", List.of("Preferred Provider", "Auto Identification", "Provider Fallback", "Remember Last Provider", "Default Sort", "Remember Last Sort", "Index Scope")),
            Map.entry("Development", List.of("Developer Mode", "Enable Debug Tools", "Obfuscate Sensitive Info")));

    private static final Map<String, List<String>> SERVER_OPTIONS = Map.ofEntries(
            Map.entry("General", List.of("Server Name", "Op Me", "Whitelist")),
            Map.entry("Features", List.of("Keep Running", "Auto Restart", "Restart Delay", "Restart Attempts", "Auto Start ReProxy", "Player Data Interval")),
            Map.entry("Java", List.of("Remote Java Runtime", "Manual Remote Java Path", "Java Runtime", "Memory (MB)", "Additional JVM Arguments")));

    private ServerStartEntries() {
    }

    static List<StartEntry> global(boolean enabled, boolean regenAvailable, List<String> tabs, BiConsumer<String, String> open) {
        if (!enabled) return List.of();
        List<StartEntry> entries = new ArrayList<>();
        entries.add(new StartEntry("settings:global", "Global Settings", "Customize Remotely", StartEntry.Category.SETTINGS,
                Identifier.icon("settings.png"), () -> open.accept(null, null), List.of("preferences", "options", "configuration")));
        for (SettingsScreenFactory.Category category : SettingsScreenFactory.GLOBAL_CATEGORIES) {
            String tab = category.tab();
            if ("Connections".equals(tab) && !tabs.contains(tab)) continue;
            entries.add(new StartEntry("settings:global:" + tab, SettingsScreenFactory.globalLabel(tab), "Global Settings / " + category.group(), StartEntry.Category.SETTINGS,
                    Identifier.icon("edit.png"), () -> open.accept(tab, tab), List.of(tab, category.group(), category.terms())));
        }
        for (SettingsScreenFactory.Category category : SettingsScreenFactory.GLOBAL_CATEGORIES) {
            String tab = category.tab();
            if ("Connections".equals(tab) && !tabs.contains(tab)) continue;
            for (String label : GLOBAL_OPTIONS.getOrDefault(tab, List.of())) entries.add(new StartEntry("settings:global:" + tab + ":" + label, label, "Global Settings / " + tab,
                    StartEntry.Category.SETTINGS, Identifier.icon("edit.png"), () -> open.accept(tab, label), List.of(tab, label)));
        }
        if (regenAvailable) {
            String label = SettingsScreenFactory.SHOW_REGEN_BUTTONS;
            entries.add(new StartEntry("settings:global:Appearance:" + label, label, "Global Settings / Appearance",
                    StartEntry.Category.SETTINGS, Identifier.icon("edit.png"), () -> open.accept("Appearance", label), List.of("Appearance", "hide Regen")));
        }
        for (String tab : tabs) {
            if ("Connections".equals(tab)) continue;
            entries.add(new StartEntry("settings:global:" + tab, tab, "Global Settings", StartEntry.Category.SETTINGS,
                    Identifier.icon("edit.png"), () -> open.accept(tab, tab), List.of(tab, "connections", "hosts", "panel", "ssh")));
        }
        return List.copyOf(entries);
    }

    static List<StartEntry> server(String key, String name, String backend, ServerSettingsFeature.Access access, boolean enabled, boolean proxy, boolean pluginController, boolean rewind,
                                   List<String> tokens, ServerSettingsSnapshot settings, BiConsumer<String, String> open) {
        List<StartEntry> entries = new ArrayList<>();
        if (!enabled) return List.of();
        entries.add(new StartEntry(key + ":settings", name + " Settings", "Server Settings", StartEntry.Category.SETTINGS,
                Identifier.icon("edit.png"), () -> open.accept(null, null), List.of(name, "configuration", "options")));
        boolean hosted = "RESTUDIO".equalsIgnoreCase(backend);
        boolean provider = access == ServerSettingsFeature.Access.PROVIDER;
        for (ServerConfigurationScreen.Category category : ServerConfigurationScreen.SERVER_CATEGORIES) {
            String tab = category.tab();
            boolean available = switch (tab) {
                case "Resources" -> false;
                case "Panel" -> provider && !pluginController;
                case "Storage Breakdown" -> true;
                case "Rewind" -> rewind;
                case "ReProxy" -> !provider && proxy;
                case "Software Settings" -> !provider && hosted;
                case "Network" -> !provider && (!pluginController || hosted);
                case "Features", "Java" -> !provider && !pluginController;
                default -> !provider;
            };
            if (available) entries.add(section(open, key, name, category));
        }
        if (provider) return List.copyOf(entries);
        SERVER_OPTIONS.forEach((tab, labels) -> {
            if (pluginController && (tab.equals("Features") || tab.equals("Java"))) return;
            for (String label : labels) {
                boolean local = "LOCAL".equalsIgnoreCase(backend);
                if (!proxy && label.equals("Auto Start ReProxy")) continue;
                if (tab.equals("Java") && ((label.contains("Remote") && local) || (label.equals("Java Runtime") && !local))) continue;
                entries.add(new StartEntry(key + ":option:" + tab + ":" + label, label, name + " / " + tab, StartEntry.Category.SETTINGS,
                        Identifier.icon("edit.png"), () -> open.accept(tab, label), List.of(tab, label)));
            }
        });
        for (ServerSettingsPack pack : settings.packs()) {
            if (!pack.appliesTo(tokens)) continue;
            for (ServerSettingsDocument document : pack.documents()) {
                for (ServerSettingsField field : document.fields()) {
                    entries.add(new StartEntry(key + ":field:" + pack.id() + ":" + document.relativePath() + ":" + field.id(), field.name(),
                            name + " / " + field.tab(), StartEntry.Category.SETTINGS, Identifier.icon("edit.png"),
                            () -> open.accept(field.tab(), field.name()),
                            List.of(name, field.key(), field.group(), field.description(), document.relativePath())));
                }
            }
        }
        return List.copyOf(entries);
    }

    private static StartEntry section(BiConsumer<String, String> open, String key, String name, ServerConfigurationScreen.Category section) {
        return new StartEntry(key + ":settings:" + section.tab(), section.tab(), name + " / " + section.group(), StartEntry.Category.SETTINGS,
                Identifier.icon("edit.png"), () -> open.accept(section.tab(), section.tab()), List.of(name, section.group(), section.terms()));
    }
}
