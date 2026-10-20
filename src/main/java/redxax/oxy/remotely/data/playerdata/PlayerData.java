package redxax.oxy.remotely.data.playerdata;

import java.util.Collections;
import java.util.List;
import java.util.Map;

public record PlayerData(double health, int food, float saturation, int experienceLevel, float experienceProgress,
                         int totalExperience, PlayerLocation location, String gameMode, boolean flying,
                         boolean fallFlying, List<PlayerItem> inventory, List<PlayerItem> armor,
                         List<PlayerItem> offhand, PlayerEnderChest enderChest, List<PlayerEffect> effects,
                         List<PlayerAttributeValue> attributes, Map<String, Object> statistics,
                         List<PlayerStatistic> flattenedStatistics, long lastModified, boolean onlineOnly, int selectedSlot) {

    public PlayerData {
        if (selectedSlot < 0 || selectedSlot > 8) selectedSlot = -1;
    }

    public PlayerData(double health, int food, float saturation, int experienceLevel, float experienceProgress,
                      int totalExperience, PlayerLocation location, String gameMode, boolean flying,
                      boolean fallFlying, List<PlayerItem> inventory, List<PlayerItem> armor,
                      List<PlayerItem> offhand, PlayerEnderChest enderChest, List<PlayerEffect> effects,
                      List<PlayerAttributeValue> attributes, Map<String, Object> statistics,
                      List<PlayerStatistic> flattenedStatistics, long lastModified, boolean onlineOnly) {
        this(health, food, saturation, experienceLevel, experienceProgress, totalExperience, location, gameMode, flying, fallFlying,
                inventory, armor, offhand, enderChest, effects, attributes, statistics, flattenedStatistics, lastModified, onlineOnly, -1);
    }

    public PlayerItem mainHand() {
        if (selectedSlot < 0 || inventory == null) return null;
        for (PlayerItem item : inventory) {
            if (item != null && item.slot() == selectedSlot && item.count() > 0 && item.id() != null && !item.id().isBlank() && !"minecraft:air".equals(item.id())) return item;
        }
        return null;
    }

    public static PlayerData empty() {
        return new PlayerData(-1, -1, -1f, -1, -1f, -1, null, null, false, false,
                Collections.emptyList(), Collections.emptyList(), Collections.emptyList(), PlayerEnderChest.empty(),
                Collections.emptyList(), Collections.emptyList(), Collections.emptyMap(), Collections.emptyList(), 0L, false);
    }
}
