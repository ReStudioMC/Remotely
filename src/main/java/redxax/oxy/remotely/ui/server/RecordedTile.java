package redxax.oxy.remotely.ui.server;

import com.google.gson.JsonObject;
import redxax.oxy.remotely.flow.data.FlowJson;
import redxax.restudio.Remodel.math.Matrix4f;
import redxax.restudio.Remodel.minecraft.MinecraftItemRenderer;
import redxax.restudio.Remodel.minecraft.MinecraftRenderItem;
import redxax.restudio.Remodel.minecraft.MinecraftScene;
import redxax.restudio.Remodel.minecraft.MinecraftScene.Node;
import restudio.resync.protocol.RetraceSection.Tile;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

record RecordedTile(String detail, String block, List<Node> nodes, boolean missing) {
    static RecordedTile prepare(Tile tile, String state, String id, int x, int y, int z) {
        JsonObject data = FlowJson.parse(tile.state()).getAsJsonObject();
        int start = state.indexOf('[');
        String material = start < 0 ? state : state.substring(0, start);
        String properties = start < 0 ? "" : state.substring(start + 1, state.length() - 1);
        String facing = property(properties, "facing");
        boolean wall = material.contains("_wall_");
        String rotation = property(properties, "rotation");
        float angle = switch (facing) {
            case "east" -> 90;
            case "north" -> 180;
            case "west" -> -90;
            default -> rotation.isEmpty() ? 0 : -22.5f * Integer.parseInt(rotation);
        };
        Matrix4f pose = new Matrix4f().translate(.5f, 0, .5f).rotateY((float) Math.toRadians(angle));
        return switch (tile.kind()) {
            case "chest", "furnace" -> {
                boolean chest = "chest".equals(tile.kind());
                String key = chest ? "open" : "lit";
                boolean value = data.get(key).getAsBoolean();
                String detail = chest ? value ? "Open Chest" : "Closed Chest" : value ? "Lit Furnace" : "Unlit Furnace";
                String old = property(properties, key);
                String updated = old.isEmpty() ? (properties.isEmpty() ? "" : properties + ",") + key + "=" + value
                    : properties.replace(key + "=" + old, key + "=" + value);
                yield new RecordedTile(detail, material + "[" + updated + "]", List.of(), false);
            }
            case "sign" -> sign(material, data, pose, wall, id, x, y, z);
            case "banner" -> {
                String base = data.get("base").getAsString();
                StringBuilder details = new StringBuilder("Banner • ").append(base);
                var layers = new ArrayList<Map<String, String>>();
                boolean missing = false;
                for (var pattern : data.getAsJsonArray("patterns")) {
                    var item = pattern.getAsJsonObject();
                    String color = item.get("color").getAsString(), type = item.get("type").getAsString();
                    details.append(" • ").append(color).append(" ").append(type);
                    if (layers.size() < 20 && MinecraftItemRenderer.bannerPattern(type)) layers.add(Map.of("color", color, "pattern", type));
                    else missing = true;
                }
                Map<String, Object> tag = Map.of("components", Map.of("minecraft:banner_patterns", List.copyOf(layers)));
                var banner = new MinecraftRenderItem("minecraft:" + base + "_banner", 1, null, List.of(), null, tag, Map.of());
                pose.translate(0, wall ? -.3f : .52f, wall ? -.38f : 0);
                yield new RecordedTile(details.toString(), null, List.of(item(banner, pose, id, x, y, z)), missing);
            }
            case "skull" -> {
                String hash = data.get("texture").getAsString();
                pose.translate(0, wall ? .5f : .25f, wall ? -.25f : 0);
                if (!hash.isEmpty()) {
                    var unavailable = new Node(id, new MinecraftScene.Box(.5f, .5f, .5f, 0xffffaa55),
                        pose.translate(0, -.25f, 0), "fixed", false, 0, x, y, z);
                    yield new RecordedTile("Skin Not Archived • " + hash, null, List.of(unavailable), true);
                }
                var head = MinecraftRenderItem.of(material.replace("_wall_", "_"), 1);
                yield new RecordedTile(head.id(), null, List.of(item(head, pose, id, x, y, z)), false);
            }
            default -> throw new IllegalArgumentException("Invalid Recorded Block");
        };
    }

    private static String property(String properties, String key) {
        for (String part : properties.split(",")) if (part.startsWith(key + "=")) return part.substring(key.length() + 1);
        return "";
    }

    private static Node item(MinecraftRenderItem item, Matrix4f pose, String id, int x, int y, int z) {
        return new Node(id, new MinecraftScene.Item(item, "none", false), pose, "fixed", false, 0, x, y, z);
    }

    private static RecordedTile sign(String material, JsonObject data, Matrix4f pose, boolean wall, String id, int x, int y, int z) {
        boolean hanging = material.endsWith("_hanging_sign");
        String wood = material.replace("_wall", "").replace("_hanging", "").replace("_sign", "_planks");
        var planks = new MinecraftScene.Block(wood, 0);
        var nodes = new ArrayList<Node>();
        float center = hanging ? .375f : wall ? .57f : .75f;
        float width = hanging ? .875f : 1;
        if (!wall && !hanging) nodes.add(new Node(id, planks, new Matrix4f(pose).translate(-.05f, 0, -.05f).scale(.1f, .50f, .1f), "fixed", false, 0, x, y, z));
        pose.translate(0, center - .25f, wall && !hanging ? -.4375f : 0);
        nodes.add(new Node(id, planks, new Matrix4f(pose).translate(-width / 2, 0, -.0625f).scale(width, .5f, .125f), "fixed", false, 0, x, y, z));
        StringBuilder details = new StringBuilder("Sign");
        for (String face : List.of("front", "back")) {
            var side = data.getAsJsonObject(face);
            String dye = side.get("color").getAsString();
            boolean glowing = side.get("glowing").getAsBoolean();
            details.append(" • ").append(face).append(" ").append(dye);
            if (glowing) details.append(" Glowing");
            var lines = new ArrayList<String>(4);
            for (var line : side.getAsJsonArray("lines")) {
                String text = line.getAsString().replace('\n', ' ').replace('\r', ' ').strip();
                lines.add(text);
                if (!text.isEmpty()) details.append(" • ").append(text);
            }
            if (lines.size() != 4) throw new IllegalArgumentException("Invalid Recorded Sign");
            String text = String.join("\n", lines);
            if (text.isBlank()) continue;
            var span = new MinecraftScene.Span(text, null, 0xff000000 | MinecraftItemRenderer.dyeColor(dye), false, false, false, false, false);
            var content = new MinecraftScene.Text(List.of(span), hanging ? 82 : 94, "center", 0, glowing, false, false);
            var transform = new Matrix4f(pose);
            if ("back".equals(face)) transform.rotateY((float) Math.PI);
            transform.translate(0, .05f, .064f).scale(.4f);
            nodes.add(new Node(id, content, transform, "fixed", false, 0, x, y, z));
        }
        return new RecordedTile(details.toString(), null, List.copyOf(nodes), false);
    }
}
