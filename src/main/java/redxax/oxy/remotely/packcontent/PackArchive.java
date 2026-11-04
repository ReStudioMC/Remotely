package redxax.oxy.remotely.packcontent;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.zip.CRC32;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

final class PackArchive {
    static final int MAX_BYTES = 64 * 1024 * 1024;
    private final byte[] bytes;
    private final Map<String, Entry> entries;
    private record Entry(int offset, int compressed, int size, int method, long crc) {}

    private PackArchive(byte[] bytes, Map<String, Entry> entries) { this.bytes = bytes; this.entries = Map.copyOf(entries); }

    int size() { return bytes.length; }

    static PackArchive read(byte[] bytes) throws IOException {
        if (bytes.length < 22 || bytes.length > MAX_BYTES) throw new IOException("Pack Archive Is Too Large Or Invalid");
        int end = -1;
        for (int cursor = bytes.length - 22; cursor >= Math.max(0, bytes.length - 65557); cursor--) {
            if (integer(bytes, cursor) == 0x06054b50L && cursor + 22 + word(bytes, cursor + 20) == bytes.length) { end = cursor; break; }
        }
        if (end < 0 || word(bytes, end + 4) != 0 || word(bytes, end + 6) != 0) throw new IOException("Pack Archive Is Invalid");
        int count = word(bytes, end + 10);
        long start = integer(bytes, end + 16), size = integer(bytes, end + 12);
        if (count == 65535 || start + size > end || start > bytes.length) throw new IOException("Pack Archive Directory Is Invalid");
        int cursor = (int) start;
        Map<String, Entry> entries = new LinkedHashMap<>();
        for (int index = 0; index < count; index++) {
            require(bytes, cursor, 46);
            if (integer(bytes, cursor) != 0x02014b50L) throw new IOException("Pack Archive Directory Is Invalid");
            int flags = word(bytes, cursor + 8), method = word(bytes, cursor + 10);
            long compressed = integer(bytes, cursor + 20), expanded = integer(bytes, cursor + 24), local = integer(bytes, cursor + 42);
            int nameLength = word(bytes, cursor + 28), extra = word(bytes, cursor + 30), comment = word(bytes, cursor + 32);
            require(bytes, cursor + 46, nameLength + extra + comment);
            String path = new String(bytes, cursor + 46, nameLength, StandardCharsets.UTF_8);
            if (path.startsWith("assets/") && (path.endsWith(".png") || path.endsWith(".json") || path.endsWith(".mcmeta") || path.endsWith(".zip"))) {
                String key = path.substring(7);
                if ((flags & 1) != 0 || method != 0 && method != 8 || compressed > MAX_BYTES || expanded > 16 * 1024 * 1024 || local > Integer.MAX_VALUE
                    || !key.matches("[a-z0-9_.-]+/[a-z0-9_./-]+") || key.contains("..")) throw new IOException("Pack Archive Entry Is Invalid");
                if (key.endsWith(".png") || key.endsWith(".json") || key.endsWith(".mcmeta") || key.endsWith(".zip")) {
                    require(bytes, (int) local, 30);
                    if (integer(bytes, (int) local) != 0x04034b50L || word(bytes, (int) local + 6) != flags || word(bytes, (int) local + 8) != method) throw new IOException("Pack Archive Entry Is Invalid");
                    int localName = word(bytes, (int) local + 26);
                    require(bytes, (int) local + 30, localName);
                    if (!path.equals(new String(bytes, (int) local + 30, localName, StandardCharsets.UTF_8))) throw new IOException("Pack Archive Entry Name Is Invalid");
                    long offset = local + 30 + word(bytes, (int) local + 26) + word(bytes, (int) local + 28);
                    if (offset + compressed > start || offset > Integer.MAX_VALUE || entries.size() >= 8192) throw new IOException("Pack Archive Entry Is Too Large");
                    Entry entry = new Entry((int) offset, (int) compressed, (int) expanded, method, integer(bytes, cursor + 16));
                    if (entries.putIfAbsent(key, entry) != null) throw new IOException("Pack Archive Contains Duplicate Assets");
                }
            }
            cursor += 46 + nameLength + extra + comment;
        }
        if (cursor != start + size) throw new IOException("Pack Archive Directory Is Invalid");
        return new PackArchive(bytes, entries);
    }

    boolean contains(String path) { return entries.containsKey(path); }
    Set<String> paths() { return entries.keySet(); }

    byte[] asset(String path) throws IOException {
        Entry entry = entries.get(path);
        if (entry == null) return null;
        byte[] result;
        if (entry.method == 0) {
            if (entry.compressed != entry.size) throw new IOException("Pack Asset Size Is Invalid");
            result = Arrays.copyOfRange(bytes, entry.offset, entry.offset + entry.size);
        } else {
            result = new byte[entry.size];
            Inflater inflater = new Inflater(true);
            try {
                inflater.setInput(bytes, entry.offset, entry.compressed);
                int offset = 0;
                while (!inflater.finished() && offset < result.length) {
                    int read = inflater.inflate(result, offset, result.length - offset);
                    if (read <= 0) break;
                    offset += read;
                }
                if (offset != result.length || !inflater.finished() || inflater.getRemaining() != 0) throw new IOException("Pack Asset Size Is Invalid");
            } catch (DataFormatException failure) { throw new IOException("Pack Asset Compression Is Invalid", failure); }
            finally { inflater.end(); }
        }
        CRC32 checksum = new CRC32();
        checksum.update(result);
        if (checksum.getValue() != entry.crc) throw new IOException("Pack Asset Checksum Is Invalid");
        return result;
    }

    private static void require(byte[] bytes, int offset, int size) throws IOException {
        if (offset < 0 || size < 0 || offset > bytes.length - size) throw new IOException("Pack Archive Is Truncated");
    }
    private static int word(byte[] bytes, int offset) { return (bytes[offset] & 255) | (bytes[offset + 1] & 255) << 8; }
    private static long integer(byte[] bytes, int offset) {
        return (bytes[offset] & 255L) | (bytes[offset + 1] & 255L) << 8 | (bytes[offset + 2] & 255L) << 16 | (bytes[offset + 3] & 255L) << 24;
    }
}
