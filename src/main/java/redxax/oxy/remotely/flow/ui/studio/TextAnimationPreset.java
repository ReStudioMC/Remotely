package redxax.oxy.remotely.flow.ui.studio;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.util.List;

public enum TextAnimationPreset {
    TYPEWRITER("Typewriter", "typing", 80, "<aqua>Typed Out One Letter At A Time...</aqua>"),
    RAINBOW("Rainbow", "rainbow", 100, "<bold>RAINBOW TEXT</bold>"),
    SCROLL("Scroll", "scroll", 150, "<green>Daily Rewards</green>   <yellow>NEWS</yellow>   <aqua>Welcome To The Server</aqua>   "),
    COLOR_WAVE("Color Wave", "wave", 150, "<bold>ANIMATED TEXT</bold>");

    private final String label;
    private final String mode;
    private final int frameMillis;
    private final String text;

    TextAnimationPreset(String label, String mode, int frameMillis, String text) {
        this.label = label;
        this.mode = mode;
        this.frameMillis = frameMillis;
        this.text = text;
    }

    public String label() { return label; }

    public JsonObject template(String content) {
        JsonObject value = new JsonObject();
        value.addProperty("enabled", true);
        value.addProperty("kind", "animation");
        value.addProperty("mode", mode);
        value.addProperty("frameMillis", frameMillis);
        value.addProperty("text", content == null || content.isBlank() ? text : content);
        if (this == SCROLL) value.addProperty("width", 24);
        if (this == COLOR_WAVE) {
            JsonArray colors = new JsonArray();
            for (String color : List.of("#55FFFF", "#5555FF", "#AA55FF", "#FF55FF", "#FF5555", "#FFAA00", "#FFFF55")) colors.add(color);
            value.add("colors", colors);
        }
        return value;
    }
}
