package redxax.oxy.remotely.ui.server;

import org.junit.jupiter.api.Test;
import redxax.oxy.remotely.data.flow.player.PlayerDossier;
import redxax.oxy.remotely.data.flow.player.PlayerFacetState;
import redxax.oxy.remotely.data.flow.world.WorldRegistryEntry;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class PlayerMapPreviewTest {
    @Test
    void usesTheTrackedWorldInsteadOfTheSavedDimensionLabel() {
        Map<String, WorldRegistryEntry> worlds = Map.of("world", new WorldRegistryEntry());
        PlayerFacetState location = new PlayerFacetState("worldLocation", "minecraft", 1L, null, Map.of("world", "world"));
        PlayerDossier dossier = new PlayerDossier("player", "Player", true, 0, 0, 0, null, List.of(), List.of(), Map.of("worldLocation", location));

        assertEquals("world", PlayerMapPreview.liveWorld("overworld", dossier, worlds::containsKey));
        assertEquals("", PlayerMapPreview.liveWorld("overworld", null, worlds::containsKey));
        assertEquals("world", PlayerMapPreview.liveWorld("world", null, worlds::containsKey));
    }
}
