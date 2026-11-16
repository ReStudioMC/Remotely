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
    public static final int MAX_FILE_BYTES = 20 * 1024 * 1024;
    public static final int MAX_BYTES = 32 * 1024 * 1024;
    private static final long MAX_IMAGE_PIXELS = 32_000_000L;
    private static final int MAX_IMAGE_EDGE = 16384;
    public static final AgentPrompt EMPTY = new AgentPrompt("", List.of());

    public AgentPrompt(String text, List<Attachment> attachments) {
        text = text == null ? "" : text;
        attachments = List.copyOf(attachments);
        if (text.length() > 131072) throw new IllegalArgumentException("Message Is Too Long");
        if (attachments.size() > MAX_ATTACHMENTS) throw new IllegalArgumentException("Attach Up To Four Files");
        if (attachments.stream().mapToLong(Attachment::size).sum() > MAX_BYTES) throw new IllegalArgumentException("Attach Up To 32 MiB Of Files In One Message");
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
            if (size <= 0 || size > MAX_FILE_BYTES || data.length() != ((long) size + 2) / 3 * 4) throw new IllegalArgumentException("Choose A File With Content Within 20 MiB");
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
            if (bytes.length == 0 || bytes.length > MAX_FILE_BYTES) throw new IllegalArgumentException("Choose A File With Content Within 20 MiB");
            String type = file.contentType().split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
            if (bytes.length >= 8 && bytes[0] == (byte) 0x89 && bytes[1] == 'P' && bytes[2] == 'N' && bytes[3] == 'G') type = "image/png";
            else if (bytes.length >= 3 && bytes[0] == (byte) 0xff && bytes[1] == (byte) 0xd8 && bytes[2] == (byte) 0xff) type = "image/jpeg";
            else if (bytes.length >= 6 && new String(bytes, 0, 6, StandardCharsets.US_ASCII).startsWith("GIF8")) type = "image/gif";
            else if (bytes.length >= 12 && new String(bytes, 0, 4, StandardCharsets.US_ASCII).equals("RIFF") && new String(bytes, 8, 4, StandardCharsets.US_ASCII).equals("WEBP")) type = "image/webp";
            validateImage(bytes, type);
            return new Attachment(file.name(), type, Base64.getEncoder().encodeToString(bytes), bytes.length);
        }

        private static void validateImage(byte[] bytes, String type) {
            long width;
            long height;
            if (type.equals("image/png")) {
                if (bytes.length < 24 || !new String(bytes, 12, 4, StandardCharsets.US_ASCII).equals("IHDR")) throw invalidImage();
                width = unsigned(bytes, 16, 4, false);
                height = unsigned(bytes, 20, 4, false);
            } else if (type.equals("image/gif")) {
                if (bytes.length < 10) throw invalidImage();
                width = unsigned(bytes, 6, 2, true);
                height = unsigned(bytes, 8, 2, true);
            } else if (type.equals("image/jpeg")) {
                int offset = 2;
                width = 0;
                height = 0;
                while (offset < bytes.length) {
                    if ((bytes[offset++] & 255) != 255) throw invalidImage();
                    while (offset < bytes.length && (bytes[offset] & 255) == 255) offset++;
                    if (offset >= bytes.length) throw invalidImage();
                    int marker = bytes[offset++] & 255;
                    if (marker == 0xd9 || marker == 0xda) break;
                    if (marker == 1 || marker >= 0xd0 && marker <= 0xd8) continue;
                    if (offset + 2 > bytes.length) throw invalidImage();
                    int length = (int) unsigned(bytes, offset, 2, false);
                    if (length < 2 || length > bytes.length - offset) throw invalidImage();
                    if (marker >= 0xc0 && marker <= 0xcf && marker != 0xc4 && marker != 0xc8 && marker != 0xcc) {
                        if (length < 8) throw invalidImage();
                        height = unsigned(bytes, offset + 3, 2, false);
                        width = unsigned(bytes, offset + 5, 2, false);
                        break;
                    }
                    offset += length;
                }
            } else if (type.equals("image/webp")) {
                if (bytes.length < 25) throw invalidImage();
                String format = new String(bytes, 12, 4, StandardCharsets.US_ASCII);
                if (format.equals("VP8X")) {
                    if (bytes.length < 30) throw invalidImage();
                    width = unsigned(bytes, 24, 3, true) + 1;
                    height = unsigned(bytes, 27, 3, true) + 1;
                } else if (format.equals("VP8L") && (bytes[20] & 255) == 0x2f) {
                    long bits = unsigned(bytes, 21, 4, true);
                    width = (bits & 0x3fff) + 1;
                    height = ((bits >>> 14) & 0x3fff) + 1;
                } else if (format.equals("VP8 ") && bytes.length >= 30 && (bytes[23] & 255) == 0x9d && bytes[24] == 1 && bytes[25] == 0x2a) {
                    width = unsigned(bytes, 26, 2, true) & 0x3fff;
                    height = unsigned(bytes, 28, 2, true) & 0x3fff;
                } else throw invalidImage();
            } else return;
            if (width <= 0 || height <= 0) throw invalidImage();
            if (width > MAX_IMAGE_EDGE || height > MAX_IMAGE_EDGE || width * height > MAX_IMAGE_PIXELS) {
                throw new IllegalArgumentException("Choose An Image Within 32 Million Pixels And 16,384 Pixels Per Side");
            }
        }

        private static long unsigned(byte[] bytes, int offset, int count, boolean littleEndian) {
            long value = 0;
            for (int index = 0; index < count; index++) value = value << 8 | bytes[offset + (littleEndian ? count - index - 1 : index)] & 255L;
            return value;
        }

        private static IllegalArgumentException invalidImage() { return new IllegalArgumentException("Image Header Is Invalid Or Unsupported"); }

        public boolean image() { return mimeType.startsWith("image/"); }
    }
}
