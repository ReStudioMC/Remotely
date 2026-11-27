package redxax.oxy.remotely.packcontent;

import org.w3c.dom.NamedNodeMap;
import org.w3c.dom.Node;
import restudio.rescreen.util.ResourceManager;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.metadata.IIOMetadata;
import javax.imageio.stream.ImageInputStream;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

final class DesktopGlyphFrameLoader {
    private final PackContentContext context;

    DesktopGlyphFrameLoader(PackContentContext context) {
        this.context = context;
    }

    List<GlyphPreviewFrame> load(GlyphAssetRef asset, int rows, int columns, Integer requestedIndex) throws Exception {
        return register(decode(asset, rows, columns, requestedIndex));
    }

    List<Frame> decode(GlyphAssetRef asset, int rows, int columns, Integer requestedIndex) throws Exception {
        return decode(asset, rows, columns, requestedIndex, null);
    }

    List<Frame> decode(GlyphAssetRef asset, int rows, int columns, Integer requestedIndex, PackContentAssetCache.FreshAsset fresh) throws Exception {
        if (asset == null || asset.resolvedPath() == null) return List.of();
        Path path = Path.of(asset.resolvedPath());
        if (fresh != null) return fresh.read(context, path, local -> decodeLocal(local, asset.gif(), rows, columns, requestedIndex));
        return decodeLocal(PackContentAssetCache.get().localPath(context, path), asset.gif(), rows, columns, requestedIndex);
    }

    List<Frame> decodeLocal(Path local, boolean gif, int rows, int columns, Integer requestedIndex) throws Exception {
        if (local == null || !Files.exists(local)) return List.of();
        if (gif) return readGifFrames(local);
        BufferedImage image = ImageIO.read(local.toFile());
        if (image == null) return List.of();
        if (rows > 1 || columns > 1) {
            int total = Math.max(1, rows * columns);
            int index = Math.clamp(requestedIndex == null ? 0 : requestedIndex, 0, total - 1);
            int cellWidth = Math.max(1, image.getWidth() / Math.max(1, columns));
            int cellHeight = Math.max(1, image.getHeight() / Math.max(1, rows));
            int x = index % Math.max(1, columns);
            int y = index / Math.max(1, columns);
            int width = Math.min(cellWidth, image.getWidth() - x * cellWidth);
            int height = Math.min(cellHeight, image.getHeight() - y * cellHeight);
            return frameList(image.getSubimage(x * cellWidth, y * cellHeight, width, height), 100);
        }
        return frameList(image, 100);
    }

    static List<GlyphPreviewFrame> register(List<Frame> decoded) {
        if (decoded.isEmpty()) return List.of();
        List<GlyphPreviewFrame> frames = new ArrayList<>(decoded.size());
        try {
            for (Frame frame : decoded) frames.add(DesktopGlyphPreviewFrame.of(frame.image(), frame.delayMs()));
            return List.copyOf(frames);
        } catch (RuntimeException | Error failure) {
            release(frames);
            throw failure;
        }
    }

    static void release(List<GlyphPreviewFrame> frames) {
        ResourceManager assets = ResourceManager.getInstance();
        for (GlyphPreviewFrame frame : frames) assets.releaseImage(frame.image());
    }

    private List<Frame> readGifFrames(Path path) throws IOException {
        try (ImageInputStream stream = ImageIO.createImageInputStream(path.toFile())) {
            Iterator<ImageReader> readers = ImageIO.getImageReadersByFormatName("gif");
            if (!readers.hasNext()) return frameList(ImageIO.read(path.toFile()), 100);
            ImageReader reader = readers.next();
            try {
                reader.setInput(stream);
                int count = reader.getNumImages(true);
                List<Frame> frames = new ArrayList<>(count);
                for (int index = 0; index < count; index++) {
                    BufferedImage frame = reader.read(index);
                    if (frame != null) frames.add(new Frame(frame, gifDelay(reader.getImageMetadata(index))));
                }
                return frames;
            } finally {
                reader.dispose();
            }
        }
    }

    private List<Frame> frameList(BufferedImage image, int delayMs) {
        return image == null ? List.of() : List.of(new Frame(image, delayMs));
    }

    private int gifDelay(IIOMetadata metadata) {
        if (metadata == null) return 100;
        try {
            Node root = metadata.getAsTree("javax_imageio_gif_image_1.0");
            Node graphics = findNode(root, "GraphicControlExtension");
            if (graphics == null) return 100;
            NamedNodeMap attributes = graphics.getAttributes();
            Node delay = attributes == null ? null : attributes.getNamedItem("delayTime");
            return delay == null ? 100 : Math.max(20, Integer.parseInt(delay.getNodeValue()) * 10);
        } catch (Exception ignored) {
            return 100;
        }
    }

    private Node findNode(Node node, String name) {
        if (node == null) return null;
        if (name.equals(node.getNodeName())) return node;
        for (Node child = node.getFirstChild(); child != null; child = child.getNextSibling()) {
            Node found = findNode(child, name);
            if (found != null) return found;
        }
        return null;
    }

    record Frame(BufferedImage image, int delayMs) {
    }
}
