package redxax.oxy.remotely.ui.widgets.management;

import redxax.oxy.remotely.RemotelyClient;
import redxax.oxy.remotely.data.player.management.PlayerManagementSnapshot;
import redxax.oxy.remotely.data.player.model.UnifiedPlayer;
import redxax.oxy.remotely.data.player.management.PlayerSection;
import redxax.oxy.remotely.data.player.management.PlayerSectionState;
import restudio.rebase.minecraft.player.PlayerData;
import restudio.rescreen.game.MinecraftGameAssets;
import restudio.rescreen.text.rich.GameAssetSprites;
import restudio.rescreen.text.rich.RichSprite;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.settings.Setting;
import restudio.rescreen.ui.widgets.IconButton;
import restudio.rescreen.ui.widgets.MountableButtonWidget;
import restudio.rescreen.ui.widgets.PopupWidget;
import restudio.rescreen.ui.widgets.ResourceBarWidget;
import restudio.rescreen.ui.widgets.TitledRowWidget;
import restudio.rescreen.util.Identifier;

import java.math.BigInteger;
import java.util.List;
import java.util.Locale;

public final class PlayerDetails {
    private final Setting setting = new Setting.Builder("Player Data").build();
    private final ResourceBarWidget health = bar("Health", Identifier.icon("heart.png"));
    private final ResourceBarWidget food = minecraft("Food", "item/bread.png");
    private final ResourceBarWidget experience = minecraft("XP", "item/experience_bottle.png");
    private final IconButton mode = field();
    private final IconButton world = field();
    private final IconButton coordinates = field();
    private final MountableButtonWidget location = new MountableButtonWidget.Builder("Position").addWidget(coordinates).headerPadding(3).build();
    private final IconButton source = new IconButton.Builder().label("Loading Player Data").size(400, 18).enableHoverColors(false).animateElevation(false).build();
    private String position = "";

    public PlayerDetails() {
        health.setAmountFormatter(amount -> number(amount.doubleValue() / 1000) + " Health");
        food.setAmountFormatter(amount -> number(amount.doubleValue() / 1000) + " Food");
        experience.setAmountFormatter(amount -> Math.round(amount.doubleValue() / 10) + "%");
        TitledRowWidget vitals = new TitledRowWidget.Builder().gap(5).fieldSpacing(5).minFieldWidth(96)
                .addField("", health).addField("", food).addField("", experience).size(400, 18).build();
        setting.addRow(new PopupWidget.PopupRow.Builder("", vitals).minHeight(18).build());
        MountableButtonWidget gameMode = new MountableButtonWidget.Builder("Game Mode").addWidget(mode).headerPadding(3).build();
        MountableButtonWidget dimension = new MountableButtonWidget.Builder("World").addWidget(world).headerPadding(3).build();
        gameMode.setHeight(18);
        dimension.setHeight(18);
        TitledRowWidget place = new TitledRowWidget.Builder().gap(5).fieldSpacing(5).minFieldWidth(118)
                .addField("", gameMode).addField("", dimension).size(400, 18).build();
        setting.addRow(new PopupWidget.PopupRow.Builder("", place).minHeight(18).build());
        coordinates.setIcon(Identifier.icon("copy.png"));
        coordinates.setOnClick(() -> ScreenManager.getInstance().getClipboardHandler().setClipboard(position));
        location.setHeight(18);
        location.setOnClick(() -> { if (!position.isEmpty()) ScreenManager.getInstance().getClipboardHandler().setClipboard(position); });
        setting.addRow(new PopupWidget.PopupRow.Builder("", location).minHeight(18).build());
        setting.addRow(new PopupWidget.PopupRow.Builder("", source).id("source").minHeight(18).build());
        source.setActive(false);
        setting.setRowVisibility("source", false);
        setting.rowGap(4);
    }

    public Setting widget() { return setting; }

    public void update(PlayerManagementSnapshot snapshot) {
        PlayerData data = snapshot == null ? null : snapshot.playerData();
        double maximum = data == null ? 20 : data.maximumHealth();
        String absorption = data != null && data.absorption() > 0 ? " + " + number(data.absorption()) : "";
        progress(health, data == null ? -1 : data.health(), maximum, data == null || data.health() < 0 ? "Unknown" : number(data.health()) + " / " + number(maximum) + absorption,
                "love", absorption.isEmpty() ? "Health" : "Health · " + number(data.absorption()) + " Absorption");
        progress(food, data == null ? -1 : data.food(), 20, data == null || data.food() < 0 ? "Unknown" : data.food() + " / 20", "copper", "Food");
        progress(experience, data == null ? -1 : data.experienceProgress(), 1, data == null || data.experienceLevel() < 0 ? "Unknown" : "Level " + data.experienceLevel(), "nice",
                data == null ? "Experience Unavailable" : data.totalExperience() + " Total XP · " + Math.round(data.experienceProgress() * 100) + "% To Next Level");
        field(mode, data == null ? "Unknown" : label(data.gameMode()) + (data.flying() ? " · Flying" : ""));
        position = data == null || data.location() == null ? "" : Math.round(data.location().x()) + " " + Math.round(data.location().y()) + " " + Math.round(data.location().z());
        field(world, data == null || data.location() == null ? "Unknown" : label(data.location().dimension()));
        field(coordinates, position.isEmpty() ? "Unknown" : position);
        coordinates.setHint(position.isEmpty() ? "Position Unavailable" : "Copy Position");
        coordinates.setActive(!position.isEmpty());
        location.setHint(position.isEmpty() ? "Position Unavailable" : "Copy Position");
        PlayerSectionState<?> state = snapshot == null ? null : snapshot.section(PlayerSection.OVERVIEW);
        source.setMessage(state == null ? "Loading Player Data" : switch (state.status()) {
            case READY, EMPTY -> state.source() != null && state.source().toLowerCase(Locale.ROOT).contains("resync") ? "Live Player Data" : "Saved Player Data";
            case LOADING -> "Refreshing Player Data";
            case STALE -> "Saved Player Data · Out Of Date";
            case FAILED -> "Could Not Refresh Player Data";
            case UNSUPPORTED -> "Player Data Unavailable";
        });
        source.setHint(state == null || state.message() == null ? "" : state.message());
        boolean ready = state != null && (state.status() == PlayerSectionState.Status.READY || state.status() == PlayerSectionState.Status.EMPTY);
        setting.setTitleBadge(ready ? data == null ? "No Data" : source.getMessage().startsWith("Live") ? "Live" : "Saved" : "");
        setting.setRowVisibility("source", !ready);
    }

    private static IconButton field() {
        return new IconButton.Builder().label("Unknown").size(80, 14).autoWidthOnTextChange(true).transparent(true)
                .enableHoverColors(false).animateElevation(false).build();
    }

    private static void field(IconButton widget, String text) {
        widget.setLabelParts(List.of(new IconButton.LabelPart(text, true)));
    }

    private static void progress(ResourceBarWidget bar, double amount, double total, String text, String accent, String hint) {
        bar.setCaption(text);
        long capacity = Math.max(1, Math.round(total * 1000));
        long value = amount < 0 ? 0 : Math.round(Math.clamp(amount, 0, total) * 1000);
        bar.setSegments(amount < 0 ? List.of() : List.of(new ResourceBarWidget.Segment("value", text, BigInteger.valueOf(value), ResourceBarWidget.Style.namedAccent(accent), "", false, false, hint)), BigInteger.valueOf(capacity));
    }

    private static ResourceBarWidget bar(String title, Identifier icon) {
        ResourceBarWidget bar = new ResourceBarWidget(title, icon, "", title);
        bar.setSize(160, 18);
        bar.setCaption("Unknown");
        return bar;
    }

    private static ResourceBarWidget minecraft(String title, String path) {
        ResourceBarWidget bar = bar(title, Identifier.image("minecraft", "textures/" + path));
        bar.setRichIcon(() -> GameAssetSprites.of(RemotelyClient.INSTANCE != null && RemotelyClient.INSTANCE.getHost() != null
                ? RemotelyClient.INSTANCE.getHost().getGameAssets() : MinecraftGameAssets.EMPTY), new RichSprite("items", "minecraft:" + path));
        return bar;
    }

    public static String name(UnifiedPlayer player) {
        String name = player.getName();
        return name == null || name.isBlank() ? player.getUuid().toString() : name;
    }

    public static String duration(long milliseconds) {
        long seconds = Math.max(0, milliseconds / 1000);
        if (seconds >= 86400) return seconds / 86400 + "d " + seconds / 3600 % 24 + "h";
        if (seconds >= 3600) return seconds / 3600 + "h " + seconds / 60 % 60 + "m";
        return seconds / 60 + "m " + seconds % 60 + "s";
    }

    private static String number(double value) { return value == Math.rint(value) ? Long.toString(Math.round(value)) : String.format(Locale.ROOT, "%.1f", value); }

    public static String label(String value) {
        if (value == null || value.isBlank()) return "Unknown";
        String text = value.replace("minecraft:", "").replace("minecraft.", "").replace(".", " · ").replace("/", " · ").replace('_', ' ').toLowerCase(Locale.ROOT);
        StringBuilder label = new StringBuilder();
        boolean upper = true;
        for (char character : text.toCharArray()) { label.append(upper ? Character.toUpperCase(character) : character); upper = character == ' '; }
        return label.toString();
    }
}
