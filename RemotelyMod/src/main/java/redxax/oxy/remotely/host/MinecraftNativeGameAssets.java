package redxax.oxy.remotely.host;

import net.minecraft.SharedConstants;
import net.minecraft.client.Minecraft;
import net.minecraft.server.packs.PackResources;
import net.minecraft.server.packs.PackType;
//#if MC >= 1.21.11
import net.minecraft.resources.Identifier;
//#else
//$$ import net.minecraft.resources.ResourceLocation;
//#endif
import redxax.oxy.remotely.rematrix.mc.MinecraftModels;
import redxax.restudio.Remodel.minecraft.MinecraftAssetReference;
import restudio.rescreen.game.AbstractMinecraftGameAssets;
import restudio.rescreen.game.MinecraftGameAssets;
import restudio.rescreen.game.MinecraftSpriteLoader;
import restudio.rescreen.platform.Async;
import restudio.rescreen.render.TextRenderer;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicLong;

public final class MinecraftNativeGameAssets extends AbstractMinecraftGameAssets {
    private static final AtomicLong RESOURCE_REVISION = new AtomicLong();
    private static final int BYTE_LIMIT = 16 * 1024 * 1024;
    private final Minecraft minecraft = Minecraft.getInstance();
    private final boolean vanilla;

    public MinecraftNativeGameAssets() { this(false); }
    private MinecraftNativeGameAssets(boolean vanilla) { this.vanilla = vanilla; }
    public static MinecraftGameAssets vanilla() { return new MinecraftNativeGameAssets(true); }

    @Override public String getMinecraftVersion() {
        return gameVersion();
    }

    public static String gameVersion() {
        //#if MC >= 26.1
        return SharedConstants.getCurrentVersion().id();
        //#elseif MC >= 1.21.6
        //$$ return SharedConstants.getCurrentVersion().name();
        //#else
        //$$ return SharedConstants.getCurrentVersion().getName();
        //#endif
    }

    public static void resourcesReloaded() {
        RESOURCE_REVISION.incrementAndGet();
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft.isSameThread()) MinecraftModels.resourcesReloaded();
        else minecraft.execute(MinecraftModels::resourcesReloaded);
        fontsChanged();
    }

    public static void fontsChanged() {
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft.isSameThread()) TextRenderer.invalidateMetrics();
        else minecraft.execute(TextRenderer::invalidateMetrics);
    }

    @Override public boolean supportsSprites() { return !vanilla; }

    @Override public Async<SpriteImage> loadSprite(MinecraftAssetReference asset, long expectedRevision) {
        if (vanilla) return Async.completed(null);
        Async<SpriteImage> result = Async.pending();
        try {
            minecraft.execute(() -> {
                try {
                if (result.isDone()) return;
                if (!valid(asset) || RESOURCE_REVISION.get() != expectedRevision) { result.complete(null); return; }
                var resources = minecraft.getResourceManager();
                var identifier = identifier(asset);
                Async<SpriteImage> loading = MinecraftSpriteLoader.load(expectedRevision, () -> {
                    try (InputStream stream = resources.open(identifier)) { return read(stream); }
                }, identifier, () -> RESOURCE_REVISION.get() == expectedRevision && minecraft.getResourceManager() == resources, minecraft::execute);
                result.onCancel(loading::cancel);
                loading.whenComplete((image, failure) -> {
                    if (failure != null) result.fail(failure);
                    else if (!result.complete(image) && image != null) image.close();
                });
                } catch (RuntimeException failure) { result.fail(failure); }
            });
        } catch (RuntimeException failure) { result.fail(failure); }
        return result;
    }

    @Override protected long getRevision() { return vanilla ? 0 : RESOURCE_REVISION.get(); }

    @Override public boolean supportsWorkerReads() { return vanilla; }

    @Override public byte[] readWorkerBytes(MinecraftAssetReference asset) throws IOException {
        if (!vanilla) throw new UnsupportedOperationException("Worker Asset Reads Are Unavailable");
        return loadBytes(asset);
    }

    @Override protected byte[] loadBytes(MinecraftAssetReference asset) throws IOException {
        if (!valid(asset)) return null;
        if (vanilla) {
            var resource = vanillaResources().getResource(PackType.CLIENT_RESOURCES, identifier(asset));
            if (resource == null) return null;
            try (InputStream stream = resource.get()) { return read(stream); }
        }
        var resource = minecraft.getResourceManager().getResource(identifier(asset));
        if (resource.isEmpty()) return null;
        try (InputStream stream = resource.get().open()) { return read(stream); }
    }

    @Override public List<MinecraftAssetReference> listAssets(String namespace, String prefix, String suffix) {
        String selectedNamespace = namespace == null || namespace.isBlank() ? "minecraft" : namespace;
        String selectedPrefix = prefix == null ? "" : prefix;
        String selectedSuffix = suffix == null ? "" : suffix;
        String lookup = selectedPrefix.endsWith("/") ? selectedPrefix.substring(0, selectedPrefix.length() - 1) : selectedPrefix;
        if (vanilla) {
            List<MinecraftAssetReference> result = new ArrayList<>();
            vanillaResources().listResources(PackType.CLIENT_RESOURCES, selectedNamespace, lookup, (id, resource) -> {
                if (id.getPath().startsWith(selectedPrefix) && id.getPath().endsWith(selectedSuffix)) result.add(MinecraftAssetReference.of(id.getNamespace(), id.getPath()));
            });
            return result.stream().sorted((first, second) -> first.namespacedPath().compareToIgnoreCase(second.namespacedPath())).toList();
        }
        return minecraft.getResourceManager().listResources(lookup, id -> id.getNamespace().equals(selectedNamespace)
                && id.getPath().startsWith(selectedPrefix) && id.getPath().endsWith(selectedSuffix)).keySet().stream()
                .map(id -> MinecraftAssetReference.of(id.getNamespace(), id.getPath()))
                .sorted((first, second) -> first.namespacedPath().compareToIgnoreCase(second.namespacedPath())).toList();
    }

    @Override public Object getNativeIdentifier(MinecraftAssetReference asset) { return !valid(asset) ? null : vanilla ? getImageId(asset) : identifier(asset); }

    private static boolean valid(MinecraftAssetReference asset) {
        return asset != null && valid(asset.namespace(), false) && valid(asset.path(), true);
    }

    private static boolean valid(String value, boolean path) {
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            if (character >= 'a' && character <= 'z' || character >= '0' && character <= '9'
                    || character == '_' || character == '.' || character == '-' || path && character == '/') continue;
            return false;
        }
        return true;
    }

    private PackResources vanillaResources() {
        //#if MC >= 26.3
        return minecraft.getVanillaPackResources().fullResources();
        //#else
        //$$ return minecraft.getVanillaPackResources();
        //#endif
    }

    //#if MC >= 1.21.11
    private static Identifier identifier(MinecraftAssetReference asset) { return Identifier.fromNamespaceAndPath(asset.namespace(), asset.path()); }
    //#elseif MC >= 1.21.1
    //$$ private static ResourceLocation identifier(MinecraftAssetReference asset) { return ResourceLocation.fromNamespaceAndPath(asset.namespace(), asset.path()); }
    //#else
    //$$ private static ResourceLocation identifier(MinecraftAssetReference asset) { return new ResourceLocation(asset.namespace(), asset.path()); }
    //#endif

    private static byte[] read(InputStream stream) throws IOException {
        byte[] bytes = stream.readNBytes(BYTE_LIMIT + 1);
        if (bytes.length > BYTE_LIMIT) throw new IOException("Minecraft Asset Is Too Large");
        return bytes;
    }
}
