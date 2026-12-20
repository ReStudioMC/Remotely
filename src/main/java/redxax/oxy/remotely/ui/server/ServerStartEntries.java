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
    private record Section(String tab, String terms) {
    }

    private static final List<Section> GLOBAL = List.of(
            new Section("Appearance", "ui scale animations font desktop wallpaper windows taskbar cursor borders shadows"),
            new Section("Theme", "colors accents background text dark light theme presets"),
            new Section("Sounds", "audio volume mute notification sound"),
            new Section("Servers", "server defaults automatic refresh terminal console polling scan for servers use custom reverse proxy host user terminal code suggestions precreate quick server keep running auto restart mirror mods hidden servers"),
            new Section("Storage", "paths folders storage location disk cache"),
            new Section("ReProxy", "domain address ports tunnel forwarding network"),
            new Section("Discord", "rich presence activity privacy rpc"),
            new Section("Pack Content", "resource packs plugins mods server content"),
            new Section("Java", "jvm java executable runtime installations arguments memory ram"),
            new Section("LSP", "language servers completion diagnostics editor"),
            new Section("Minecraft Assets", "minecraft assets textures metadata download cache"),
            new Section("File Explorer", "files hidden files sorting quick access clipboard transfers editor"),
            new Section("Backups", "backup restore retention archive compression"),
            new Section("Presets", "server presets templates defaults"),
            new Section("Account", "account sign in login sharing collaboration tokens privacy"),
            new Section("About", "version updates license information"),
            new Section("Resources", "resources marketplace providers downloads plugins mods modpacks catalogs"),
            new Section("Logs", "logs logging debug diagnostics"),
            new Section("Development", "developer testing debugging"));
    private static final List<Section> SERVER = List.of(
            new Section("General", "name version software loader location modpack updates resources memory cpu disk relaunched sync content"),
            new Section("Features", "keep running auto restart restart delay restart attempts auto start reproxy player data interval"),
            new Section("Java", "jvm java runtime memory ram xmx xms arguments garbage collector executable"),
            new Section("Discord", "discord presence privacy rpc"),
            new Section("Backups", "backup restore retention compression archive"),
            new Section("Schedules", "schedule timer cron backup restart tasks"),
            new Section("Player Actions", "player commands actions moderation kick ban whitelist operator"),
            new Section("Live Settings", "game rules gamerules difficulty weather time whitelist players resync"),
            new Section("Extra Files", "configuration config files yaml json properties settings"),
            new Section("Storage Breakdown", "storage disk usage space folder size"));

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
        for (Section section : GLOBAL) {
            entries.add(new StartEntry("settings:global:" + section.tab(), section.tab(), "Global Settings", StartEntry.Category.SETTINGS,
                    Identifier.icon("edit.png"), () -> open.accept(section.tab(), section.tab()), List.of(section.terms())));
        }
        for (Section section : GLOBAL) {
            String tab = section.tab();
            for (String label : GLOBAL_OPTIONS.getOrDefault(tab, List.of())) entries.add(new StartEntry("settings:global:" + tab + ":" + label, label, "Global Settings / " + tab,
                    StartEntry.Category.SETTINGS, Identifier.icon("edit.png"), () -> open.accept(tab, label), List.of(tab, label)));
        }
        if (regenAvailable) {
            String label = SettingsScreenFactory.SHOW_REGEN_BUTTONS;
            entries.add(new StartEntry("settings:global:Appearance:" + label, label, "Global Settings / Appearance",
                    StartEntry.Category.SETTINGS, Identifier.icon("edit.png"), () -> open.accept("Appearance", label), List.of("Appearance", "hide Regen")));
        }
        for (String tab : tabs) {
            entries.add(new StartEntry("settings:global:" + tab, tab, "Global Settings", StartEntry.Category.SETTINGS,
                    Identifier.icon("edit.png"), () -> open.accept(tab, tab), List.of(tab, "connections", "hosts", "panel", "ssh")));
        }
        return List.copyOf(entries);
    }

    static List<StartEntry> server(String key, String name, String backend, ServerSettingsFeature.Access access, boolean enabled, boolean proxy, boolean pluginController,
                                   List<String> tokens, ServerSettingsSnapshot settings, BiConsumer<String, String> open) {
        List<StartEntry> entries = new ArrayList<>();
        if (!enabled) return List.of();
        entries.add(new StartEntry(key + ":settings", name + " Settings", "Server Settings", StartEntry.Category.SETTINGS,
                Identifier.icon("edit.png"), () -> open.accept(null, null), List.of(name, "configuration", "options")));
        if (access == ServerSettingsFeature.Access.PROVIDER) {
            if (!pluginController) entries.add(section(open, key, name, new Section("Panel", "startup resources memory cpu disk name environment limits")));
            entries.add(section(open, key, name, new Section("Storage Breakdown", "storage disk usage space folder size")));
            return List.copyOf(entries);
        }
        for (Section section : SERVER) {
            if (pluginController && (section.tab().equals("Features") || section.tab().equals("Java"))) continue;
            entries.add(section(open, key, name, section));
        }
        if ("RESTUDIO".equalsIgnoreCase(backend)) {
            entries.add(section(open, key, name, new Section("Software Settings", "startup environment update install executable")));
            entries.add(section(open, key, name, new Section("Network", "ports addresses domain subdomain allocations")));
        }
        if (pluginController || "RESTUDIO".equalsIgnoreCase(backend)) entries.add(section(open, key, name, new Section("ReCollab", "sharing team users access permissions collaboration subusers")));
        if (proxy) entries.add(section(open, key, name, new Section("ReProxy", "domain ports addresses tunnel forwarding")));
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

    private static StartEntry section(BiConsumer<String, String> open, String key, String name, Section section) {
        return new StartEntry(key + ":settings:" + section.tab(), section.tab(), name + " Settings", StartEntry.Category.SETTINGS,
                Identifier.icon("edit.png"), () -> open.accept(section.tab(), section.tab()), List.of(name, section.terms()));
    }
}
