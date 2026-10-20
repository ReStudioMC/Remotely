package redxax.oxy.remotely.agent;

import restudio.rescreen.platform.ClipboardHandler;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

public final class AgentPrompt {
    private final String text;
    private final List<Attachment> attachments;
    private final boolean blank;
    public static final int MAX_ATTACHMENTS = 4;
    public static final int MAX_BYTES = 600 * 1024;
    public static final AgentPrompt EMPTY = new AgentPrompt("", List.of());

    public AgentPrompt(String text, List<Attachment> attachments) {
        text = text == null ? "" : text;
        attachments = List.copyOf(attachments);
        if (text.length() > 131072) throw new IllegalArgumentException("Message Is Too Long");
        if (attachments.size() > MAX_ATTACHMENTS) throw new IllegalArgumentException("Attach Up To Four Files");
        if (attachments.stream().mapToLong(Attachment::size).sum() > MAX_BYTES) throw new IllegalArgumentException("Attach Up To 600 KiB Of Files");
        this.text = text;
        this.attachments = attachments;
        blank = text.isBlank() && attachments.isEmpty();
    }

    public String text() { return text; }
    public List<Attachment> attachments() { return attachments; }
    @Override public boolean equals(Object value) {
        return this == value || value instanceof AgentPrompt other && text.equals(other.text) && attachments.equals(other.attachments);
    }
    @Override public int hashCode() { return Objects.hash(text, attachments); }

    public static AgentPrompt text(String text) { return new AgentPrompt(text, List.of()); }
    public AgentPrompt withText(String value) { return text.equals(value) ? this : new AgentPrompt(value, attachments); }
    public boolean isBlank() { return blank; }
    public int size() { return attachments.stream().mapToInt(Attachment::size).sum(); }
    public String displayText() {
        if (attachments.isEmpty()) return text;
        String names = String.join("\n", attachments.stream().map(file -> "Attached: " + file.name()).toList());
        return text.isBlank() ? names : text + "\n" + names;
    }

    public record Attachment(String name, String mimeType, String data, int size) {
        public Attachment {
            name = Objects.requireNonNull(name).replaceAll("[\\p{Cntrl}]", " ").strip();
            mimeType = Objects.requireNonNull(mimeType).strip().toLowerCase(Locale.ROOT);
            data = Objects.requireNonNull(data);
            if (name.isEmpty() || name.length() > 255 || !mimeType.matches("[a-z0-9!#$&^_.+-]+/[a-z0-9!#$&^_.+-]+")) throw new IllegalArgumentException("File Name Or Type Is Invalid");
            if (size <= 0 || size > MAX_BYTES || data.length() != ((long) size + 2) / 3 * 4) throw new IllegalArgumentException("Choose A File With Content Within 600 KiB");
            int padding = (3 - size % 3) % 3;
            int content = data.length() - padding;
            for (int index = 0; index < data.length(); index++) {
                char symbol = data.charAt(index);
                boolean valid = index >= content ? symbol == '=' : symbol >= 'A' && symbol <= 'Z' || symbol >= 'a' && symbol <= 'z' || symbol >= '0' && symbol <= '9' || symbol == '+' || symbol == '/';
                if (!valid) throw new IllegalArgumentException("File Content Is Invalid");
            }
        }

        public static Attachment from(ClipboardHandler.BinaryFile file) {
            byte[] bytes = file.bytes();
            String type = file.contentType().split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
            if (bytes.length >= 8 && bytes[0] == (byte) 0x89 && bytes[1] == 'P' && bytes[2] == 'N' && bytes[3] == 'G') type = "image/png";
            else if (bytes.length >= 3 && bytes[0] == (byte) 0xff && bytes[1] == (byte) 0xd8 && bytes[2] == (byte) 0xff) type = "image/jpeg";
            else if (bytes.length >= 6 && new String(bytes, 0, 6, StandardCharsets.US_ASCII).startsWith("GIF8")) type = "image/gif";
            else if (bytes.length >= 12 && new String(bytes, 0, 4, StandardCharsets.US_ASCII).equals("RIFF") && new String(bytes, 8, 4, StandardCharsets.US_ASCII).equals("WEBP")) type = "image/webp";
            return new Attachment(file.name(), type, Base64.getEncoder().encodeToString(bytes), bytes.length);
        }

        public boolean image() { return mimeType.startsWith("image/"); }
    }
}
