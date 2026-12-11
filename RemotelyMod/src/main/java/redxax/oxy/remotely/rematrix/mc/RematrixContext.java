package redxax.oxy.remotely.rematrix.mc;

import redxax.restudio.Remodel.minecraft.MinecraftScene;

import com.mojang.authlib.GameProfile;
import com.mojang.blaze3d.platform.NativeImage;
//#if MC >= 1.21.4
import com.google.gson.Gson;
import com.mojang.serialization.JsonOps;
//#endif
import java.awt.image.BufferedImage;
import java.lang.reflect.Method;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Objects;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import net.minecraft.locale.Language;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.ChatFormatting;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.RemotePlayer;
import net.minecraft.client.player.AbstractClientPlayer;
//#if MC >= 1.21.9 || MC >= 26.1
import net.minecraft.core.ClientAsset;
//#endif
//#if MC >= 26.1
import net.minecraft.client.gui.GuiGraphicsExtractor;
//#endif
//#if MC >= 1.20.1 && MC < 26.1
//$$ import net.minecraft.client.gui.GuiGraphics;
//#endif
//#if MC >= 1.21.6 && MC < 26.1
//$$ import net.minecraft.client.gui.screens.Screen;
//$$ import net.minecraft.client.gui.screens.inventory.tooltip.ClientTooltipComponent;
//$$ import net.minecraft.client.gui.screens.inventory.tooltip.DefaultTooltipPositioner;
//#endif
//#if MC < 1.21.4
//$$ import net.minecraft.client.renderer.GameRenderer;
//#endif
//#if MC26_4 >= 6
//$$ import net.minecraft.client.gui.GuiPipeline;
//#elseif MC26_4 == 5
//$$ import net.minecraft.client.renderer.pipeline.RenderPipelines;
//#elseif MC >= 1.21.5 || MC >= 26.1
import net.minecraft.client.renderer.RenderPipelines;
//#endif
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
//#if MC >= 1.21.6
import net.minecraft.client.renderer.entity.state.EntityRenderState;
//#endif
//#if MC26_4 >= 3
//$$ import com.mojang.blaze3d.systems.RenderSystem;
//$$ import net.minecraft.client.renderer.texture.TextureResources;
//#else
import net.minecraft.client.renderer.texture.DynamicTexture;
//#endif
//#if MC26_4 >= 8
//$$ import net.minecraft.client.renderer.texture.ExternalTextureProvider;
//#endif
import net.minecraft.client.renderer.texture.TextureManager;
//#if MC >= 1.21.1
import net.minecraft.core.registries.BuiltInRegistries;
//#endif
//#if MC < 1.21.1
//$$ import net.minecraft.core.registries.BuiltInRegistries;
//#endif
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
//#if MC >= 1.21.9 || MC >= 26.1
import net.minecraft.network.chat.FontDescription;
import net.minecraft.network.chat.ComponentSerialization;
//#endif
//#if MC < 1.21.6 && MC < 26.1
//$$ import net.minecraft.client.renderer.RenderType;
//#endif
//#if MC < 1.21.6 && MC < 26.1
//$$ import com.mojang.blaze3d.vertex.PoseStack;
//#endif
//#if MC >= 1.21.11 || MC >= 26.1
import net.minecraft.resources.Identifier;
//#endif
//#if MC < 1.21.11 && MC < 26.1
//$$ import net.minecraft.resources.ResourceLocation;
//#endif
//#if MC >= 1.21.1
import net.minecraft.core.component.DataComponentType;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.item.component.CustomModelData;
import net.minecraft.world.item.component.ItemLore;
import net.minecraft.world.inventory.tooltip.TooltipComponent;
//#endif
//#if MC >= 1.21.1 && MC < 1.21.9
//$$ import net.minecraft.client.resources.PlayerSkin;
//#endif
import net.minecraft.world.entity.AgeableMob;
import net.minecraft.world.entity.Entity;
//#if MC >= 1.21.4 || MC >= 26.1
import net.minecraft.world.entity.EntitySpawnReason;
//#endif
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
//#if MC >= 1.21.9 || MC >= 26.1
import net.minecraft.world.entity.player.PlayerModelPart;
import net.minecraft.world.entity.player.PlayerModelType;
import net.minecraft.world.entity.player.PlayerSkin;
//#endif
//#if MC < 1.21.9
//$$ import net.minecraft.world.entity.player.PlayerModelPart;
//#endif
import net.minecraft.world.item.Item;
import net.minecraft.world.level.Level;
//#if MC < 1.21.1
//$$ import net.minecraft.nbt.CompoundTag;
//$$ import net.minecraft.nbt.ListTag;
//$$ import net.minecraft.nbt.StringTag;
//#endif
//#if MC < 1.20.1
//$$ import com.mojang.blaze3d.vertex.PoseStack;
//$$ import net.minecraft.client.gui.GuiComponent;
//#endif
import org.jetbrains.annotations.NotNull;
import org.joml.Matrix4f;
import org.joml.Matrix3f;
//#if MC >= 1.21.6 || MC >= 26.1
import org.joml.Matrix3x2fStack;
//#endif
import org.joml.Quaternionf;
import org.joml.Vector3f;
import redxax.oxy.remotely.rematrix.*;
import redxax.oxy.remotely.rematrix.ReContext;
import redxax.oxy.remotely.rematrix.ModelView;
import redxax.oxy.remotely.rematrix.mc.MinecraftModelBackend.Submission;
import redxax.restudio.Remodel.graphics.CaptureException;
//#if MC >= 1.21.6
import net.minecraft.client.renderer.entity.EntityRenderer;
import org.joml.Matrix3x2f;
import redxax.oxy.remotely.mixin.accessor.ModelGuiAccessor;
//#else
//$$ import redxax.oxy.remotely.mixin.accessor.ModelEntityAccessor;
//$$ import com.mojang.blaze3d.platform.Lighting;
//$$ import com.mojang.blaze3d.systems.RenderSystem;
//$$ import org.joml.Matrix3x2f;
//#if MC < 1.21.5
//$$ import redxax.oxy.remotely.mixin.accessor.ModelLightAccessor;
//#endif
//#endif
//#if MC >= 1.21.6
import net.minecraft.client.gui.navigation.ScreenRectangle;
//#endif
import restudio.rescreen.game.MinecraftGameAssets;
import restudio.rescreen.debug.DebugDrawStats;
import redxax.restudio.Remodel.minecraft.MinecraftGameItem;
import redxax.restudio.Remodel.minecraft.MinecraftGameEntity;
import redxax.restudio.Remodel.minecraft.MinecraftGameEntities;
import redxax.restudio.Remodel.minecraft.MinecraftGameItems;
import redxax.restudio.Remodel.minecraft.MinecraftRenderEntity;
import restudio.rescreen.game.tooltip.MinecraftTextComponent;
import restudio.rescreen.game.tooltip.MinecraftTextComponents;
import restudio.rescreen.game.tooltip.MinecraftTooltip;
import restudio.rescreen.game.tooltip.MinecraftTooltipLine;
import restudio.rescreen.ui.core.ScreenManager;
import redxax.restudio.Remodel.minecraft.MinecraftRenderItem;
import restudio.rescreen.platform.ClipRect;
import restudio.rescreen.platform.FadeMask;
import restudio.rescreen.text.StyledText;
import restudio.rescreen.render.TextRenderer;
import restudio.rescreen.util.ResourceManager;

public final class RematrixContext implements ReContext {
    private static final Map<BufferedImage, CachedTexture> TEXTURE_CACHE = Collections.synchronizedMap(new WeakHashMap<>());
    private static final Queue<Runnable> RETIRED_TEXTURES = new ConcurrentLinkedQueue<>();
    private static final int STYLED_TEXT_CACHE_LIMIT = 4_096;
    private static final Map<StyledTextKey, FormattedCharSequence> STYLED_TEXT_CACHE = new LinkedHashMap<>(256, 0.75f, true);
    private static final Consumer<BufferedImage> IMAGE_RELEASE_LISTENER = RematrixContext::releaseTexture;
    private static final Map<MinecraftRenderItem, ItemStack> ITEM_STACK_CACHE = Collections.synchronizedMap(new WeakHashMap<>());
    //#if MC >= 1.21.4
    private static final Gson MODEL_DATA_JSON = new Gson();
    //#endif
    private static final AtomicInteger PREVIEW_ENTITY_IDS = new AtomicInteger(-1);
    private static final int SELECTION_COLOR = 0xFF0000FF;
    private static final float PLAYER_HEAD_MOUSE_Y_OFFSET = 0.32f;
    private static final Map<EntityKey, Entity> ENTITY_CACHE = new LinkedHashMap<>(32, 0.75f, true);
    private static final Map<MinecraftRenderEntity, EntityKey> ENTITY_KEYS = new IdentityHashMap<>();
    private static final MinecraftPreviewParticles PREVIEW_PARTICLES = new MinecraftPreviewParticles(RematrixContext::releaseTexture);
    private static Object entityCacheLevel;
    private static Object textFont;
    private static Object textLanguage;
    private static Object textResources;
    private static long textRevision = Long.MIN_VALUE;
    private static final Map<RoundedKey, int[]> ROUNDED_CACHE = new LinkedHashMap<>(64, 0.75f, true);
    private static final Map<GradientKey, int[]> GRADIENT_CACHE = new LinkedHashMap<>(64, 0.75f, true);
    private static int roundedValues;
    private static long nextTextureId;

    static {
        ResourceManager.getInstance().addImageReleaseListener(IMAGE_RELEASE_LISTENER);
    }

    //#if MC >= 26.1
    private final GuiGraphicsExtractor graphics;
    //#endif
    //#if MC >= 1.20.1 && MC < 26.1
    //$$ private final GuiGraphics graphics;
    //#endif
    //#if MC < 1.20.1
    //$$ private final PoseStack graphics;
    //#endif
    private final float scissorScale;
    private final ReMatrixStack matrices;
    private final ReScissorStack scissors;
    private int nativeScissorDepth;
    private final ReTextureCache textures;
    private final ReTextBridge textBridge;
    private ModelStatus modelStatus = ModelStatus.READY;
    private static int nativeIdentity;
    private static final Map<ItemStack, NativeItem> NATIVE_ITEMS = new IdentityHashMap<>();
    private static final Map<Entity, NativeEntity> NATIVE_ENTITIES = new WeakHashMap<>();

    //#if MC >= 26.1
    public RematrixContext(@NotNull GuiGraphicsExtractor graphics) {
        this(graphics, 1.0f);
    }
    //#endif
    //#if MC >= 1.20.1 && MC < 26.1
    //$$ public RematrixContext(@NotNull GuiGraphics graphics) {
    //$$     this(graphics, 1.0f);
    //$$ }
    //#endif
    //#if MC < 1.20.1
    //$$ public RematrixMcContext(@NotNull PoseStack graphics) {
    //$$     this(graphics, 1.0f);
    //$$ }
    //#endif

    //#if MC >= 26.1
    public RematrixContext(@NotNull GuiGraphicsExtractor graphics, float scissorScale) {
        this.graphics = graphics;
        this.scissorScale = scissorScale > 0f ? scissorScale : 1f;
        this.matrices = new McMatrixStack(graphics.pose());
        this.scissors = new McScissorStack();
        this.textBridge = new McTextBridge();
        this.textures = new McTextureCache();
    }
    //#endif
    //#if MC >= 1.20.1 && MC < 26.1
    //$$ public RematrixContext(@NotNull GuiGraphics graphics, float scissorScale) {
    //$$     this.graphics = graphics;
    //$$     this.scissorScale = scissorScale > 0f ? scissorScale : 1f;
    //$$     this.matrices = new McMatrixStack(graphics.pose());
    //$$     this.scissors = new McScissorStack();
    //$$     this.textBridge = new McTextBridge();
    //$$     this.textures = new McTextureCache();
    //$$ }
    //#endif
    //#if MC < 1.20.1
    //$$ public RematrixMcContext(@NotNull PoseStack graphics, float scissorScale) {
    //$$     this.graphics = graphics;
    //$$     this.scissorScale = scissorScale > 0f ? scissorScale : 1f;
    //$$     this.matrices = new McMatrixStack(graphics);
    //$$     this.scissors = new McScissorStack();
    //$$     this.textBridge = new McTextBridge();
    //$$     this.textures = new McTextureCache();
    //$$ }
    //#endif

    public static void restoreAfter(Runnable action, Runnable cleanup) {
        Throwable failure = null;
        try {
            action.run();
        } catch (RuntimeException | Error thrown) {
            failure = thrown;
            throw thrown;
        } finally {
            if (failure == null) cleanup.run();
            else {
                try {
                    cleanup.run();
                } catch (RuntimeException | Error thrown) {
                    if (thrown != failure) failure.addSuppressed(thrown);
                }
            }
        }
    }

    @Override
    public ReMatrixStack matrices() {
        return matrices;
    }

    @Override
    public ReScissorStack scissors() {
        return scissors;
    }

    public ClipRect viewportBounds() {
        var window = Minecraft.getInstance().getWindow();
        double scale = window.getGuiScale() * scissorScale;
        return scale > 0 ? new ClipRect(0, 0, RematrixScale.viewportWidth(window) / scale, RematrixScale.viewportHeight(window) / scale) : null;
    }

    @Override
    public ReTextureCache textures() {
        return textures;
    }

    @Override
    public ReTextBridge text() {
        return textBridge;
    }

    @Override
    public Object graphics() {
        return graphics;
    }

    public boolean supportsFadeLayer() {
        //#if MC >= 1.20.1
        return true;
        //#else
        //$$ return false;
        //#endif
    }

    public void renderFaded(FadeMask mask, Runnable content) {
        //#if MC >= 1.21.6
        ScreenRectangle clip = guiClip();
        if (clip == null || clip.width() == 0 || clip.height() == 0) {
            content.run();
            return;
        }
        var state = ((ModelGuiAccessor) graphics).remotely$modelState();
        var fade = new MinecraftGuiFade(mask, new Matrix3x2f(graphics.pose()), clip);
        fade.submit(state, true);
        state.nextStratum();
        restoreAfter(content, () -> {
            state.nextStratum();
            fade.submit(state, false);
        });
        //#elseif MC >= 1.20.1
        //$$ var minecraft = Minecraft.getInstance();
        //$$ var target = minecraft.getMainRenderTarget();
        //$$ float scale = (float) minecraft.getWindow().getGuiScale();
        //$$ var pose = graphics.pose().last().pose();
        //$$ Matrix3x2f pixels = new Matrix3x2f().set(pose.m00() * scale, pose.m01() * scale, pose.m10() * scale,
        //$$     pose.m11() * scale, pose.m30() * scale, pose.m31() * scale);
        //$$ MinecraftLegacyFade.render(target, pixels, mask, graphics::flush, content);
        //#else
        //$$ content.run();
        //#endif
    }

    @Override public ModelStatus modelStatus() { return modelStatus; }

    @Override public void drawModel(ModelView view) { modelStatus = MinecraftModels.model(this, view).status(); }

    float modelScale() {
        return Math.max(0.25f, Math.min(8, (float) Minecraft.getInstance().getWindow().getGuiScale() * transformPoseScale()));
    }

    ClipRect modelClip() {
        var window = Minecraft.getInstance().getWindow();
        ClipRect clip = new ClipRect(0, 0, window.getGuiScaledWidth(), window.getGuiScaledHeight());
        ClipEntry entry = ((McScissorStack) scissors).clip;
        float[] scissor = entry == null ? null : entry.bounds;
        if (scissor != null) clip = clip.intersect(new ClipRect(scissor[0] * scissorScale, scissor[1] * scissorScale,
                (scissor[0] + scissor[2]) * scissorScale, (scissor[1] + scissor[3]) * scissorScale));
        //#if MC >= 1.21.6
        var pose = graphics.pose();
        return clip.inverseTransform(pose.m00(), pose.m01(), pose.m10(), pose.m11(), pose.m20(), pose.m21());
        //#else
        //$$ var pose = graphics.pose().last().pose();
        //$$ if (pose.m02() != 0 || pose.m12() != 0 || pose.m20() != 0 || pose.m21() != 0 || pose.m03() != 0 || pose.m13() != 0 || pose.m23() != 0 || pose.m33() != 1) return null;
        //$$ return clip.inverseTransform(pose.m00(), pose.m01(), pose.m10(), pose.m11(), pose.m30(), pose.m31());
        //#endif
    }

    //#if MC >= 1.21.6
    private ScreenRectangle guiClip() {
        ClipEntry entry = ((McScissorStack) scissors).clip;
        if (entry == null) return null;
        float[] scissor = entry.bounds;
        int left = (int) Math.floor(alignedScissorEdge(scissor[0] * scissorScale));
        int top = (int) Math.floor(alignedScissorEdge(scissor[1] * scissorScale));
        int right = (int) Math.ceil(alignedScissorEdge((scissor[0] + scissor[2]) * scissorScale));
        int bottom = (int) Math.ceil(alignedScissorEdge((scissor[1] + scissor[3]) * scissorScale));
        return new ScreenRectangle(left, top, Math.max(0, right - left), Math.max(0, bottom - top));
    }
    //#endif

    void submitModel(MinecraftModelBackend backend, Submission submission, int x, int y, int z, int width, int height) {
        //#if MC >= 1.21.6
        RemodelRenderState state = new RemodelRenderState(backend, submission, new Matrix3x2f(graphics.pose()), guiClip(), x, y, width, height);
        //#if MC >= 26.1
        ((ModelGuiAccessor) graphics).remotely$modelState().addPicturesInPictureState(state);
        //#else
        //$$ ((ModelGuiAccessor) graphics).remotely$modelState().submitPicturesInPictureState(state);
        //#endif
        //#else
        //$$ restoreAfter(() -> {
        //$$     graphics.flush();
        //$$     try (MinecraftModelBackend.Lease lease = backend.draw(submission)) {
        //$$         restoreAfter(() -> lease.blit(this, x, y, z), graphics::flush);
        //$$     }
        //$$ }, () -> MinecraftModels.consumed(submission));
        //#endif
    }

    @Override public void drawItem(Object item, int x, int y, int z) {
        drawItemModel(item, x, y, z, 1, 0, 0, false);
    }

    @Override public void drawMinecraftScene(MinecraftScene scene, int x, int y, int width, int height) {
        modelStatus = MinecraftModels.scene(this, scene, x, y, width, height).status();
    }

    @Override public void drawItemPreview(Object item, int x, int y, int z, float scale, float rotationX, float rotationY, boolean paused) {
        drawItemModel(item, x, y, z, scale, rotationX, rotationY, true);
    }

    private void drawItemModel(Object item, int x, int y, int z, float scale, float rotationX, float rotationY, boolean preview) {
        if (item == null || scale <= 0) { modelStatus = ModelStatus.READY; return; }
        MinecraftRenderItem value = adaptRenderItem(item);
        MinecraftModels.Result result;
        if (item instanceof ItemStack stack) result = MinecraftModels.nativeTarget(nativeItem(stack), preview ? 6 : 5);
        else if (value != null) result = MinecraftModels.item(this, value, x, y, z, scale, rotationX, rotationY, preview);
        else { modelStatus = ModelStatus.UNAVAILABLE; return; }
        modelStatus = result.status();
        if (!result.fallback()) return;
        if (!MinecraftModels.nativeAssetsAllowed() || !nativeItemPose(scale, rotationX, rotationY, preview)) {
            modelStatus = ModelStatus.UNAVAILABLE;
            return;
        }
        modelStatus = MinecraftModels.fallback(result, () -> {
            ItemStack stack = item instanceof ItemStack nativeStack ? nativeStack : ITEM_STACK_CACHE.computeIfAbsent(value, this::createItemStack);
            if (stack == null || stack.isEmpty()) return false;
            ItemStack snapshot = stack.copy();
            matrices.push();
            restoreAfter(() -> {
                if (preview) {
                    matrices.translate(x + 8, y + 8, z);
                    matrices.scale(scale, scale, scale);
                    //#if MC < 1.21.6
                    //$$ matrices.rotate(rotationX, 1, 0, 0);
                    //$$ matrices.rotate(rotationY, 0, 1, 0);
                    //#endif
                    renderItemWithScissor(snapshot, -8, -8, 0);
                } else renderItemWithScissor(snapshot, x, y, z);
            }, matrices::pop);
            return true;
        });
    }

    private boolean nativeItemPose(float scale, float rotationX, float rotationY, boolean preview) {
        if (!Float.isFinite(scale) || !Float.isFinite(rotationX) || !Float.isFinite(rotationY)) return false;
        //#if MC >= 1.21.6
        if (preview && (rotationX % 360 != 0 || rotationY % 360 != 0)) return false;
        //#endif
        return true;
    }

    @Override public void drawEntity(Object entity, int x, int y, int z, int size) {
        drawEntityPreview(entity, x, y, z, size, 30, 0, false);
    }

    @Override public void drawPlayer(Object player, int x, int y, int z, int size) {
        drawPlayerPreview(player, x, y, z, size, 30, 0, false);
    }

    @Override public void drawEntityPreview(Object entity, int x, int y, int z, int size, float yaw, float pitch, boolean paused) {
        drawEntityModel(entity, x, y, z, size, yaw, pitch, paused, false, false, 0, 0);
    }

    @Override public void drawPlayerPreview(Object player, int x, int y, int z, int size, float yaw, float pitch, boolean paused) {
        drawEntityModel(player, x, y, z, size, yaw, pitch, paused, true, false, 0, 0);
    }

    @Override public void drawEntityMousePreview(Object entity, int x, int y, int z, int size, int mouseX, int mouseY, boolean paused) {
        drawEntityRelativeMousePreview(entity, x, y, z, size, mouseX - (x + size / 2f), mouseY - (y + size / 2f), paused);
    }

    @Override public void drawPlayerMousePreview(Object player, int x, int y, int z, int size, int mouseX, int mouseY, boolean paused) {
        drawPlayerRelativeMousePreview(player, x, y, z, size, mouseX - (x + size / 2f), mouseY - (y + size / 2f), paused);
    }

    @Override public void drawEntityRelativeMousePreview(Object entity, int x, int y, int z, int size, float mouseX, float mouseY, boolean paused) {
        drawEntityModel(entity, x, y, z, size, 0, 0, paused, false, true, mouseX, mouseY);
    }

    @Override public void drawPlayerRelativeMousePreview(Object player, int x, int y, int z, int size, float mouseX, float mouseY, boolean paused) {
        drawEntityModel(player, x, y, z, size, 0, 0, paused, true, true, mouseX, mouseY);
    }

    private void drawEntityModel(Object value, int x, int y, int z, int size, float yaw, float pitch, boolean paused, boolean player, boolean mouse, float mouseX, float mouseY) {
        if (size <= 0 || value == null) { modelStatus = ModelStatus.READY; return; }
        MinecraftRenderEntity entity;
        try { entity = player ? adaptRenderPlayer(value) : adaptRenderEntity(value); }
        catch (CaptureException failure) {
            if (failure.reason() != CaptureException.Reason.CAPACITY) throw failure;
            modelStatus = ModelStatus.UNAVAILABLE;
            return;
        }
        MinecraftModels.Result result;
        if (value instanceof Entity nativeEntity) result = MinecraftModels.nativeTarget(nativeEntity(nativeEntity), 7);
        else if (entity != null) result = MinecraftModels.entity(this, entity, x, y, z, size, yaw, pitch, paused, mouse, mouseX, mouseY);
        else { modelStatus = ModelStatus.UNAVAILABLE; return; }
        modelStatus = result.status();
        if (!result.fallback()) return;
        if (!MinecraftModels.nativeAssetsAllowed() || !nativeEntityTransform() || !Float.isFinite(yaw) || !Float.isFinite(pitch)
                || mouse && (!Float.isFinite(mouseX) || !Float.isFinite(mouseY))
                || !(value instanceof Entity) && !nativeEntityData(entity)) {
            modelStatus = ModelStatus.UNAVAILABLE;
            return;
        }
        modelStatus = MinecraftModels.fallback(result, () -> {
            //#if MC < 1.21.5
            //$$ try (MinecraftModelState state = new MinecraftModelState()) {
            //#endif
            Entity target = value instanceof Entity nativeEntity ? nativeEntity : createEntity(entity);
            if (target == null || target.level() != Minecraft.getInstance().level || Minecraft.getInstance().player == null) return false;
            EntityRenderDispatcher dispatcher = entityRenderDispatcher();
            if (dispatcher == null || dispatcher.camera == null) return false;
            float nativeYaw = mouse ? (float) Math.atan(-mouseX / 40f) * 20f : yaw;
            float nativePitch = mouse ? (float) Math.atan(-(mouseY + (player ? playerPreviewHeadMouseYOffset(size) : 0)) / 40f) * 20f : pitch;
            return renderEntityDirect(target, x, y, z, size, nativeYaw, nativePitch, null, null);
            //#if MC < 1.21.5
            //$$ }
            //#endif
        });
    }

    private boolean nativeEntityTransform() {
        //#if MC >= 1.21.6
        var pose = graphics.pose();
        return pose.m01() == 0 && pose.m10() == 0 && Float.isFinite(pose.m00()) && pose.m00() > 0 && pose.m00() == pose.m11()
                && Float.isFinite(pose.m20()) && Float.isFinite(pose.m21());
        //#else
        //$$ return true;
        //#endif
    }

    private boolean nativeEntityData(MinecraftRenderEntity entity) {
        if (entity == null || entity.animation() != null || entity.particles() != null && entity.particles().count() > 0) return false;
        if (!entity.isPlayer() && (entity.texture() != null || entity.skin() != null)) return false;
        for (String field : new String[]{"model", "modelPath", "bbmodel"}) if (entity.tag().get(field) != null) return false;
        return true;
    }

    private static NativeItem nativeItem(ItemStack stack) {
        NativeItem cached = NATIVE_ITEMS.get(stack);
        if (cached != null && ItemStack.matches(cached.snapshot(), stack)) return cached;
        if (NATIVE_ITEMS.size() >= 256) NATIVE_ITEMS.clear();
        NativeItem result = new NativeItem(stack.copy(), ++nativeIdentity);
        NATIVE_ITEMS.put(stack, result);
        return result;
    }

    private static NativeEntity nativeEntity(Entity entity) {
        Object skin = null;
        if (entity instanceof AbstractClientPlayer player) {
            //#if MC >= 1.21.1
            skin = player.getSkin();
            //#else
            //$$ skin = player.getSkinTextureLocation();
            //#endif
        }
        NativeEntity old = NATIVE_ENTITIES.get(entity);
        boolean current = old != null && old.uuid().equals(entity.getUUID()) && old.type() == entity.getType() && Objects.equals(old.skin(), skin);
        if (current && entity instanceof LivingEntity living) {
            EquipmentSlot[] slots = EquipmentSlot.values();
            current = old.equipment().size() == slots.length;
            for (int i = 0; current && i < slots.length; i++) current = ItemStack.matches(old.equipment().get(i).snapshot(), living.getItemBySlot(slots[i]));
        }
        if (current) return old;
        List<NativeItem> equipment = new ArrayList<>();
        if (entity instanceof LivingEntity living) for (EquipmentSlot slot : EquipmentSlot.values()) equipment.add(new NativeItem(living.getItemBySlot(slot).copy(), ++nativeIdentity));
        NativeEntity result = new NativeEntity(entity.getUUID(), entity.getType(), List.copyOf(equipment), skin, ++nativeIdentity);
        NATIVE_ENTITIES.put(entity, result);
        return result;
    }

    private record NativeItem(ItemStack snapshot, int identity) {
        @Override public int hashCode() { return identity; }
        @Override public boolean equals(Object other) { return other instanceof NativeItem item && item.identity == identity; }
    }
    private record NativeEntity(UUID uuid, EntityType<?> type, List<NativeItem> equipment, Object skin, int identity) {
        @Override public int hashCode() { return identity; }
        @Override public boolean equals(Object other) { return other instanceof NativeEntity entity && entity.identity == identity; }
    }

    @Override
    public void drawMinecraftItemTooltip(Object item, MinecraftTooltip fallback, int mouseX, int mouseY, int screenWidth, int screenHeight) {
        ItemStack stack = null;
        if (item instanceof ItemStack itemStack) {
            stack = itemStack;
        } else {
            MinecraftRenderItem renderItem = adaptRenderItem(item);
            if (renderItem != null) {
                stack = ITEM_STACK_CACHE.get(renderItem);
                if (stack == null) {
                    stack = createItemStack(renderItem);
                    if (stack != null && !stack.isEmpty()) {
                        ITEM_STACK_CACHE.put(renderItem, stack);
                    }
                }
            }
        }
        if (stack != null && !stack.isEmpty()) {
            ItemStack tooltipStack = stack;
            drawTooltipOnTop(() -> {
                //#if MC >= 26.1
                graphics.setTooltipForNextFrame(Minecraft.getInstance().font, tooltipStack,
                    Math.round(mouseX * scissorScale), Math.round(mouseY * scissorScale));
                //#endif
                //#if MC >= 1.21.11 && MC < 26.1
                //$$ Identifier tooltipStyle = tooltipStack.get(DataComponents.TOOLTIP_STYLE);
                //$$ graphics.renderTooltip(Minecraft.getInstance().font, createClientTooltipComponents(Screen.getTooltipFromItem(Minecraft.getInstance(), tooltipStack), tooltipStack.getTooltipImage()), Math.round(mouseX * scissorScale), Math.round(mouseY * scissorScale), DefaultTooltipPositioner.INSTANCE, tooltipStyle);
                //#endif
                //#if MC >= 1.21.6 && MC < 1.21.11
                //$$ ResourceLocation tooltipStyle = tooltipStack.get(DataComponents.TOOLTIP_STYLE);
                //$$ graphics.renderTooltip(Minecraft.getInstance().font, createClientTooltipComponents(Screen.getTooltipFromItem(Minecraft.getInstance(), tooltipStack), tooltipStack.getTooltipImage()), Math.round(mouseX * scissorScale), Math.round(mouseY * scissorScale), DefaultTooltipPositioner.INSTANCE, tooltipStyle);
                //#endif
                //#if MC >= 1.20.1 && MC < 1.21.6
                //$$ graphics.renderTooltip(Minecraft.getInstance().font, tooltipStack, Math.round(mouseX * scissorScale), Math.round(mouseY * scissorScale));
                //#endif
                //#if MC < 1.20.1
                //$$ graphics.renderTooltip(Minecraft.getInstance().font, tooltipStack, Math.round(mouseX * scissorScale), Math.round(mouseY * scissorScale));
                //#endif
            });
            return;
        }
        drawMinecraftTooltip(fallback, mouseX, mouseY, screenWidth, screenHeight);
    }

    @Override
    public void drawMinecraftTooltip(MinecraftTooltip tooltip, int mouseX, int mouseY, int screenWidth, int screenHeight) {
        if (tooltip == null || tooltip.isEmpty()) {
            return;
        }
        List<Component> lines = new ArrayList<>();
        for (MinecraftTooltipLine line : tooltip.lines()) {
            lines.add(toNativeComponent(line.component()));
        }
        if (lines.isEmpty()) {
            return;
        }
        drawTooltipOnTop(() -> {
            //#if MC >= 26.1
            graphics.setComponentTooltipForNextFrame(Minecraft.getInstance().font, lines,
                Math.round(mouseX * scissorScale), Math.round(mouseY * scissorScale));
            //#endif
            //#if MC >= 1.21.11 && MC < 26.1
            //$$ graphics.renderTooltip(Minecraft.getInstance().font, createClientTooltipComponents(lines, Optional.empty()), Math.round(mouseX * scissorScale), Math.round(mouseY * scissorScale), DefaultTooltipPositioner.INSTANCE, (Identifier) null);
            //#endif
            //#if MC >= 1.21.6 && MC < 1.21.11
            //$$ graphics.renderTooltip(Minecraft.getInstance().font, createClientTooltipComponents(lines, Optional.empty()), Math.round(mouseX * scissorScale), Math.round(mouseY * scissorScale), DefaultTooltipPositioner.INSTANCE, (ResourceLocation) null);
            //#endif
            //#if MC >= 1.20.1 && MC < 1.21.6
            //$$ graphics.renderComponentTooltip(Minecraft.getInstance().font, lines, Math.round(mouseX * scissorScale), Math.round(mouseY * scissorScale));
            //#endif
            //#if MC < 1.20.1
            //$$ graphics.renderComponentTooltip(Minecraft.getInstance().font, lines, Math.round(mouseX * scissorScale), Math.round(mouseY * scissorScale));
            //#endif
        });
    }

    //#if MC >= 1.21.6 && MC < 26.1
    //$$ private List<ClientTooltipComponent> createClientTooltipComponents(List<Component> lines, Optional<TooltipComponent> image) {
    //$$     List<ClientTooltipComponent> components = new ArrayList<>(lines.size() + (image.isPresent() ? 1 : 0));
    //$$     for (Component line : lines) {
    //$$         components.add(ClientTooltipComponent.create(line.getVisualOrderText()));
    //$$     }
    //$$     image.ifPresent(tooltipComponent -> components.add(Math.min(1, components.size()), ClientTooltipComponent.create(tooltipComponent)));
    //$$     return components;
    //$$ }
    //#endif

    private final Map<MinecraftTextComponent, Component> tooltipText = new IdentityHashMap<>();

    private Component toNativeComponent(MinecraftTextComponent component) {
        if (component == null) {
            return Component.empty();
        }
        Component cached = tooltipText.get(component);
        if (cached != null) return cached;
        MutableComponent nativeComponent;
        if (component.sprite() != null && component.sprite().id() != null) {
            nativeComponent = Component.literal(component.sprite().id());
            //#if MC >= 1.21.9 || MC >= 26.1
            if (component.raw().containsKey("object")) {
                Component decoded = ComponentSerialization.CODEC.parse(JsonOps.INSTANCE, MODEL_DATA_JSON.toJsonTree(component.raw())).result().orElse(null);
                if (decoded != null) nativeComponent = decoded.copy();
            }
            //#endif
        } else if (component.translate() != null && !component.translate().isBlank()) {
            nativeComponent = Component.translatable(component.translate(), component.with().stream().map(this::toNativeComponent).toArray());
        } else {
            String text = component.text();
            if (text == null) {
                text = component.fallback();
            }
            nativeComponent = Component.literal(text != null ? text : "");
        }
        nativeComponent.setStyle(toNativeStyle(component));
        for (MinecraftTextComponent extra : component.extra()) {
            nativeComponent.append(toNativeComponent(extra));
        }
        if (tooltipText.size() >= 256) tooltipText.clear();
        tooltipText.put(component, nativeComponent);
        return nativeComponent;
    }

    private Style toNativeStyle(MinecraftTextComponent component) {
        Style style = Style.EMPTY;
        //#if MC >= 1.21.9 || MC >= 26.1
        if (component.raw().get("shadow_color") instanceof Number color) style = style.withShadowColor(color.intValue());
        //#endif
        if (component.color() != null) {
            style = style.withColor(component.color() & 0xFFFFFF);
        }
        if (component.bold() != null) {
            style = style.withBold(component.bold());
        }
        if (component.italic() != null) {
            style = style.withItalic(component.italic());
        }
        if (component.underlined() != null) {
            style = style.withUnderlined(component.underlined());
        }
        if (component.strikethrough() != null) {
            style = style.withStrikethrough(component.strikethrough());
        }
        if (component.obfuscated() != null) {
            style = style.withObfuscated(component.obfuscated());
        }
        if (component.font() != null && !component.font().isBlank()) {
            String font = component.font();
            String namespace = "minecraft";
            String path = font;
            if (font.contains(":")) {
                String[] parts = font.split(":", 2);
                namespace = parts[0];
                path = parts.length > 1 ? parts[1] : "";
            }
            //#if MC >= 1.21.11 || MC >= 26.1
            Identifier id = Identifier.fromNamespaceAndPath(namespace, path);
            //#endif
            //#if MC >= 1.21.1 && MC < 1.21.11
            //$$ ResourceLocation id = ResourceLocation.fromNamespaceAndPath(namespace, path);
            //#endif
            //#if MC < 1.21.1
            //$$ ResourceLocation id = new ResourceLocation(namespace, path);
            //#endif
            //#if MC >= 1.21.9 || MC >= 26.1
            style = style.withFont(new FontDescription.Resource(id));
            //#endif
            //#if MC < 1.21.9 && MC < 26.1
            //$$ style = style.withFont(id);
            //#endif
        }
        return style;
    }

    private MinecraftRenderItem adaptRenderItem(Object item) {
        if (item instanceof MinecraftRenderItem renderItem) {
            return renderItem;
        }
        if (item instanceof MinecraftGameItem gameItem) {
            return gameItem.asRenderItem();
        }
        if (item instanceof String id) {
            return MinecraftRenderItem.of(id, 1);
        }
        if (item instanceof Map<?, ?> map) {
            return MinecraftGameItems.fromMap(map);
        }
        return null;
    }

    private MinecraftRenderEntity adaptRenderPlayer(Object player) {
        if (player instanceof MinecraftRenderEntity renderEntity) {
            return renderEntity.isPlayer() ? renderEntity : new MinecraftRenderEntity("minecraft:player", renderEntity.name(), renderEntity.texture(), renderEntity.skin(), renderEntity.slim(), renderEntity.baby(), renderEntity.tag(), renderEntity.animation(), renderEntity.particles());
        }
        if (player instanceof MinecraftGameEntity gameEntity) {
            MinecraftRenderEntity renderEntity = gameEntity.asRenderEntity();
            return renderEntity.isPlayer() ? renderEntity : new MinecraftRenderEntity("minecraft:player", renderEntity.name(), renderEntity.texture(), renderEntity.skin(), renderEntity.slim(), renderEntity.baby(), renderEntity.tag(), renderEntity.animation(), renderEntity.particles());
        }
        if (player instanceof String name) {
            return MinecraftGameEntities.player(name);
        }
        if (player instanceof Map<?, ?> map) {
            return MinecraftGameEntities.playerFromMap(map, MinecraftModels.access());
        }
        return null;
    }

    private MinecraftRenderEntity adaptRenderEntity(Object entity) {
        if (entity instanceof MinecraftRenderEntity renderEntity) {
            return renderEntity;
        }
        if (entity instanceof MinecraftGameEntity gameEntity) {
            return gameEntity.asRenderEntity();
        }
        if (entity instanceof String id) {
            return MinecraftRenderEntity.of(id);
        }
        if (entity instanceof Map<?, ?> map) {
            return MinecraftGameEntities.fromMap(map, MinecraftModels.access());
        }
        return null;
    }

    private Entity createEntity(MinecraftRenderEntity renderEntity) {
        Minecraft minecraft = Minecraft.getInstance();
        Level level = currentEntityLevel(minecraft);
        if (entityCacheLevel != level) {
            ENTITY_CACHE.clear();
            ENTITY_KEYS.clear();
            entityCacheLevel = level;
        }
        EntityKey key = entityKey(renderEntity);
        if (renderEntity.isPlayer()) {
            return createPlayerEntity(renderEntity, key);
        }
        if (level == null || renderEntity.id() == null) {
            return null;
        }
        Entity cached = ENTITY_CACHE.get(key);
        if (cached != null) {
            prepareSyntheticPreviewEntity(cached);
            return cached;
        }
        String namespace = "minecraft";
        String path = renderEntity.id();
        if (path.contains(":")) {
            String[] parts = path.split(":", 2);
            namespace = parts[0];
            path = parts.length > 1 ? parts[1] : "";
        }
        if (!isValidMinecraftNamespace(namespace) || !isValidMinecraftPath(path)) {
            return null;
        }
        //#if MC >= 1.21.11 || MC >= 26.1
        Identifier id = Identifier.fromNamespaceAndPath(namespace, path);
        //#endif
        //#if MC >= 1.21.1 && MC < 1.21.11
        //$$ ResourceLocation id = ResourceLocation.fromNamespaceAndPath(namespace, path);
        //#endif
        //#if MC < 1.21.1
        //$$ ResourceLocation id = new ResourceLocation(namespace, path);
        //#endif
        Optional<EntityType<?>> optionalType = BuiltInRegistries.ENTITY_TYPE.getOptional(id);
        if (optionalType.isEmpty()) {
            return null;
        }
        EntityType<?> type = optionalType.get();
        //#if MC >= 1.21.4 || MC >= 26.1
        Entity entity = type.create(level, EntitySpawnReason.COMMAND);
        //#endif
        //#if MC < 1.21.4 && MC < 26.1
        //$$ Entity entity = type.create(level);
        //#endif
        if (entity != null) {
            assignPreviewEntityId(entity);
            if (!applyRenderEntityData(entity, renderEntity)) return null;
            prepareSyntheticPreviewEntity(entity);
            retainEntity(key, entity);
            return entity;
        }
        return null;
    }

    private EntityKey entityKey(MinecraftRenderEntity entity) {
        EntityKey key = ENTITY_KEYS.get(entity);
        long skinRevision = MinecraftModels.imageRevision(entity);
        if (key == null || key.skinRevision() != skinRevision) {
            key = new EntityKey(entity, skinRevision);
            if (ENTITY_KEYS.size() >= 256) ENTITY_KEYS.clear();
            ENTITY_KEYS.put(entity, key);
        }
        return key;
    }

    private void retainEntity(EntityKey key, Entity entity) {
        ENTITY_CACHE.put(key, entity);
        if (ENTITY_CACHE.size() > 64) {
            var iterator = ENTITY_CACHE.keySet().iterator();
            iterator.next();
            iterator.remove();
        }
    }

    private Level currentEntityLevel(Minecraft minecraft) {
        return minecraft.level;
    }

    private LivingEntity createPlayerEntity(MinecraftRenderEntity renderEntity, EntityKey key) {
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft.level == null || isCurrentPlayerRequest(renderEntity)) return null;
        Entity cached = ENTITY_CACHE.get(key);
        if (cached instanceof LivingEntity livingEntity) {
            prepareSyntheticPreviewEntity(livingEntity);
            return livingEntity;
        }
        String name = renderEntity.name() != null && !renderEntity.name().isBlank() ? renderEntity.name() : "Player";
        String skinUsername = previewPlayerSkinUsername(renderEntity);
        String profileName = skinUsername != null && !skinUsername.isBlank() ? skinUsername : name;
        UUID uuid = previewPlayerUuid(renderEntity, profileName);
        if (uuid == null) return null;
        //#if MC >= 1.21.1 || MC >= 26.1
        PlayerSkin skin = previewPlayerSkin(renderEntity);
        if (skin == null) return null;
        RemotePlayer player = new PreviewRemotePlayer(minecraft.level, new GameProfile(uuid, profileName), skin);
        //#endif
        //#if MC < 1.21.1 && MC < 26.1
        //$$ BufferedImage skin = previewPlayerSkinImage(renderEntity);
        //$$ if (skin == null) return null;
        //$$ ReTextureHandle texture = textures.getTexture(skin);
        //$$ if (!(texture.getId() instanceof ResourceLocation location)) return null;
        //$$ RemotePlayer player = new PreviewRemotePlayer(minecraft.level, new GameProfile(uuid, profileName), location, renderEntity.slim());
        //#endif
        assignPreviewEntityId(player);
        if (!applyRenderEntityData(player, renderEntity)) return null;
        prepareSyntheticPreviewEntity(player);
        retainEntity(key, player);
        return player;
    }

    private UUID previewPlayerUuid(MinecraftRenderEntity entity, String name) {
        for (String key : new String[]{"uuid", "UUID", "playerUuid"}) {
            Object value = entity.tag().get(key);
            if (value instanceof UUID uuid) return uuid;
            if (value != null) try { return UUID.fromString(value.toString()); }
            catch (IllegalArgumentException invalid) { return null; }
        }
        return UUID.nameUUIDFromBytes(("OfflinePlayer:" + name).getBytes(StandardCharsets.UTF_8));
    }

    //#if MC >= 1.21.1 || MC >= 26.1
    private PlayerSkin previewPlayerSkin(MinecraftRenderEntity renderEntity) {
        BufferedImage image = previewPlayerSkinImage(renderEntity);
        if (image == null) {
            return null;
        }
        ReTextureHandle handle = textures.getTexture(image);
        //#if MC >= 1.21.11 || MC >= 26.1
        if (!(handle.getId() instanceof Identifier id)) {
            return null;
        }
        ClientAsset.Texture texture = new ClientAsset.Texture() {
            @Override
            public Identifier id() {
                return id;
            }

            @Override
            public Identifier texturePath() {
                return id;
            }
        };
        //#endif
        //#if MC >= 1.21.9 && MC < 1.21.11
        //$$ if (!(handle.getId() instanceof ResourceLocation id)) {
        //$$     return null;
        //$$ }
        //$$ ClientAsset.Texture texture = new ClientAsset.Texture() {
        //$$     @Override
        //$$     public ResourceLocation id() {
        //$$         return id;
        //$$     }
        //$$
        //$$     @Override
        //$$     public ResourceLocation texturePath() {
        //$$         return id;
        //$$     }
        //$$ };
        //#endif
        //#if MC >= 1.21.9 || MC >= 26.1
        PlayerModelType modelType = renderEntity.slim() ? PlayerModelType.SLIM : PlayerModelType.WIDE;
        return new PlayerSkin(texture, null, null, modelType, false);
        //#endif
        //#if MC >= 1.21.1 && MC < 1.21.9
        //$$ if (!(handle.getId() instanceof ResourceLocation id)) {
        //$$     return null;
        //$$ }
        //$$ PlayerSkin.Model modelType = renderEntity.slim() ? PlayerSkin.Model.SLIM : PlayerSkin.Model.WIDE;
        //$$ return new PlayerSkin(id, "", null, null, modelType, false);
        //#endif
    }
    //#endif

    private BufferedImage previewPlayerSkinImage(MinecraftRenderEntity entity) {
        return MinecraftModels.skinImage(entity);
    }

    private String previewPlayerSkinUsername(MinecraftRenderEntity renderEntity) {
        Map<String, Object> tag = renderEntity.tag();
        if (tag != null && !tag.isEmpty()) {
            Object skin = tag.get("skin");
            if (skin instanceof Map<?, ?> skinMap) {
                String username = stringValue(skinMap.get("username"));
                if (username != null && !username.isBlank()) {
                    return username;
                }
            }
            String username = stringValue(tag.get("skin.username"));
            if (username == null || username.isBlank()) {
                username = stringValue(tag.get("skinUsername"));
            }
            if (username != null && !username.isBlank()) {
                return username;
            }
        }
        return renderEntity.name();
    }

    private boolean isCurrentPlayerRequest(MinecraftRenderEntity renderEntity) {
        return renderEntity.name() == null
            && renderEntity.texture() == null
            && renderEntity.skin() == null
            && !renderEntity.slim()
            && !renderEntity.baby()
            && renderEntity.tag().isEmpty();
    }

    private boolean applyRenderEntityData(Entity entity, MinecraftRenderEntity renderEntity) {
        String name = renderEntity.name();
        Map<String, Object> tag = renderEntity.tag();
        if (entity instanceof LivingEntity livingEntity && !applyEquipment(livingEntity, tag)) return false;
        if ((name == null || name.isBlank()) && tag != null) {
            name = stringValue(tag.get("CustomName"));
            if (name == null) {
                name = stringValue(tag.get("customName"));
            }
        }
        if (name != null && !name.isBlank()) {
            entity.setCustomName(Component.literal(name));
        }
        if (entity instanceof LivingEntity livingEntity) {
            boolean baby = renderEntity.baby();
            if (!baby && tag != null) {
                baby = booleanValue(tag.get("IsBaby"), booleanValue(tag.get("baby"), false));
            }
            applyBabyFlag(livingEntity, baby);
        }
        return true;
    }

    private void prepareSyntheticPreviewEntity(Entity entity) {
        entity.setPos(0.0d, 0.0d, 0.0d);
        entity.xo = entity.getX();
        entity.yo = entity.getY();
        entity.zo = entity.getZ();
        entity.xOld = entity.getX();
        entity.yOld = entity.getY();
        entity.zOld = entity.getZ();
        entity.tickCount = 0;
    }

    private void assignPreviewEntityId(Entity entity) {
        //#if MC >= 26.2
        entity.setId(PREVIEW_ENTITY_IDS.getAndDecrement());
        //#endif
    }

    private boolean applyEquipment(LivingEntity entity, Map<String, Object> tag) {
        Object equipment = tag != null ? tag.get("equipment") : null;
        Map<?, ?> equipmentMap = equipment instanceof Map<?, ?> map ? mergedEquipmentMap(tag, map) : tag != null ? tag : Map.of();
        Map<EquipmentSlot, ItemStack> prepared = new EnumMap<>(EquipmentSlot.class);
        if (!prepareEquipmentSlot(prepared, equipmentMap, EquipmentSlot.MAINHAND, "mainHand", "main_hand", "mainhand", "hand")
                || !prepareEquipmentSlot(prepared, equipmentMap, EquipmentSlot.OFFHAND, "offHand", "off_hand", "offhand")
                || !prepareEquipmentSlot(prepared, equipmentMap, EquipmentSlot.HEAD, "helmet", "head")
                || !prepareEquipmentSlot(prepared, equipmentMap, EquipmentSlot.CHEST, "chestplate", "chest")
                || !prepareEquipmentSlot(prepared, equipmentMap, EquipmentSlot.LEGS, "leggings", "legs")
                || !prepareEquipmentSlot(prepared, equipmentMap, EquipmentSlot.FEET, "boots", "feet")) return false;
        prepared.forEach(entity::setItemSlot);
        return true;
    }

    private Map<String, Object> mergedEquipmentMap(Map<String, Object> tag, Map<?, ?> equipment) {
        LinkedHashMap<String, Object> merged = new LinkedHashMap<>();
        copyEquipmentSlot(merged, "mainHand", equipment, tag, "mainHand", "main_hand", "mainhand", "hand");
        copyEquipmentSlot(merged, "offHand", equipment, tag, "offHand", "off_hand", "offhand");
        copyEquipmentSlot(merged, "helmet", equipment, tag, "helmet", "head");
        copyEquipmentSlot(merged, "chestplate", equipment, tag, "chestplate", "chest");
        copyEquipmentSlot(merged, "leggings", equipment, tag, "leggings", "legs");
        copyEquipmentSlot(merged, "boots", equipment, tag, "boots", "feet");
        return merged;
    }

    private void copyEquipmentSlot(Map<String, Object> target, String key, Map<?, ?> primary, Map<?, ?> secondary, String... aliases) {
        Object value = firstEquipmentValue(primary, aliases);
        if (value == null) {
            value = firstEquipmentValue(secondary, aliases);
        }
        if (value != null) {
            target.put(key, value);
        }
    }

    private boolean prepareEquipmentSlot(Map<EquipmentSlot, ItemStack> prepared, Map<?, ?> equipment, EquipmentSlot slot, String... keys) {
        Object value = firstEquipmentValue(equipment, keys);
        if (value == null || value instanceof Map<?, ?> map && map.isEmpty()) {
            prepared.put(slot, ItemStack.EMPTY);
            return true;
        }
        if (value instanceof ItemStack stack) {
            prepared.put(slot, stack.copy());
            return true;
        }
        MinecraftGameItem item = adaptRenderItem(value);
        if (item == null && value instanceof Map<?, ?> map) {
            Object id = map.get("id");
            if (id == null) id = map.get("material");
            if (id == null) id = map.get("type");
            String normalizedId = MinecraftGameItems.normalizeId(stringValue(id));
            if (normalizedId != null && normalizedId.endsWith(":air")) {
                prepared.put(slot, ItemStack.EMPTY);
                return true;
            }
        }
        if (item == null) return false;
        if (item.isEmpty()) {
            prepared.put(slot, ItemStack.EMPTY);
            return true;
        }
        ItemStack stack = createItemStack(item);
        if (stack == null || stack.isEmpty()) return false;
        prepared.put(slot, stack);
        return true;
    }

    private Object firstEquipmentValue(Map<?, ?> equipment, String... keys) {
        for (String key : keys) {
            Object value = equipment.get(key);
            if (value instanceof String string && string.isBlank()) {
                continue;
            }
            if (value != null) {
                return value;
            }
        }
        return null;
    }

    private void applyBabyFlag(LivingEntity entity, boolean baby) {
        if (entity instanceof AgeableMob ageableMob) {
            ageableMob.setBaby(baby);
            return;
        }
        invokeBooleanEntityMethod(entity, "setBaby", baby);
    }

    private void invokeBooleanEntityMethod(Entity entity, String name, boolean value) {
        Class<?> current = entity.getClass();
        while (current != null) {
            for (Method method : current.getDeclaredMethods()) {
                Class<?>[] types = method.getParameterTypes();
                if (method.getName().equals(name) && types.length == 1 && types[0] == boolean.class) {
                    try {
                        method.setAccessible(true);
                        method.invoke(entity, value);
                    } catch (Exception ignored) {
                    }
                    return;
                }
            }
            current = current.getSuperclass();
        }
    }

    private String stringValue(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof String string) {
            return string;
        }
        return String.valueOf(value);
    }

    private boolean booleanValue(Object value, boolean fallback) {
        if (value instanceof Boolean bool) {
            return bool;
        }
        if (value instanceof String string) {
            if ("true".equalsIgnoreCase(string)) {
                return true;
            }
            if ("false".equalsIgnoreCase(string)) {
                return false;
            }
        }
        return fallback;
    }

    private boolean renderEntityDirect(Entity entity, int x, int y, int z, int size, float yaw, float pitch, Integer mouseX, Integer mouseY) {
        matrices.push();
        try {
            matrices.translate(0.0f, 0.0f, z);
            //#if MC >= 1.21.6
            int screenX = Math.round(transformPoseX(x, y));
            int screenY = Math.round(transformPoseY(x, y));
            int screenSize = Math.max(1, Math.round(size * transformPoseScale()));
            //#else
            //$$ int screenX = x, screenY = y, screenSize = size;
            //#endif
            Float screenMouseX = mouseX != null && mouseY != null ? transformPoseX(mouseX, mouseY) : null;
            Float screenMouseY = mouseX != null && mouseY != null ? transformPoseY(mouseX, mouseY) : null;
            float oldYRot = entity.getYRot();
            float oldXRot = entity.getXRot();
            float oldYRotO = entity.yRotO;
            float oldXRotO = entity.xRotO;
            if (entity instanceof LivingEntity livingEntity) {
                float oldBodyRot = livingEntity.yBodyRot;
                float oldHeadRot = livingEntity.yHeadRot;
                float oldBodyRotO = livingEntity.yBodyRotO;
                float oldHeadRotO = livingEntity.yHeadRotO;
                try {
                    applyPreviewRotations(entity, livingEntity, yaw, pitch);
                    syncEntityOldRot(entity);
                    return renderEntityPose(entity, livingEntity, screenX, screenY, screenSize, yaw, pitch, screenMouseX, screenMouseY);
                } finally {
                    entity.setYRot(oldYRot);
                    entity.setXRot(oldXRot);
                    restoreEntityOldRot(entity, oldYRotO, oldXRotO);
                    livingEntity.yBodyRot = oldBodyRot;
                    livingEntity.yHeadRot = oldHeadRot;
                    livingEntity.yBodyRotO = oldBodyRotO;
                    livingEntity.yHeadRotO = oldHeadRotO;
                }
            }
            entity.setYRot(180.0f + yaw * 2.0f);
            entity.setXRot(-pitch);
            syncEntityOldRot(entity);
            try {
                return renderEntityPose(entity, null, screenX, screenY, screenSize, yaw, pitch, screenMouseX, screenMouseY);
            } finally {
                entity.setYRot(oldYRot);
                entity.setXRot(oldXRot);
                restoreEntityOldRot(entity, oldYRotO, oldXRotO);
            }
        } finally {
            matrices.pop();
        }
    }

    private void syncEntityOldRot(Entity entity) {
        entity.yRotO = entity.getYRot();
        entity.xRotO = entity.getXRot();
    }

    private void restoreEntityOldRot(Entity entity, float yRotO, float xRotO) {
        entity.yRotO = yRotO;
        entity.xRotO = xRotO;
    }

    private void applyPreviewRotations(Entity entity, LivingEntity livingEntity, float yaw, float pitch) {
        entity.setYRot(180.0f + yaw * 2.0f);
        entity.setXRot(-pitch);
        livingEntity.yBodyRot = 180.0f + yaw;
        livingEntity.yHeadRot = entity.getYRot();
        livingEntity.yBodyRotO = livingEntity.yBodyRot;
        livingEntity.yHeadRotO = livingEntity.yHeadRot;
    }

    private boolean renderEntityPose(Entity entity, LivingEntity living, int x, int y, int size, float yaw, float pitch, Float mouseX, Float mouseY) {
        EntityRenderDispatcher dispatcher = entityRenderDispatcher();
        if (dispatcher == null || dispatcher.getRenderer(entity) == null) return false;
        float scale = Math.max(1, size / 2f);
        Vector3f translation = new Vector3f(0, entity.getBbHeight() / 2f, 0);
        Quaternionf rotation = previewBodyRotation(yaw, pitch);
        Quaternionf camera = previewHeadRotation(pitch);
        //#if MC >= 1.21.6
        EntityRenderState state = freshEntityState(entity);
        if (state == null) return false;
        int padding = Math.max(96, size * 2);
        int x0 = x - padding, y0 = y - padding, x1 = x + size + padding, y1 = y + size + padding;
        //#if MC >= 26.1
        graphics.entity(state, scale, translation, rotation, camera, x0, y0, x1, y1);
        //#else
        //$$ graphics.submitEntityRenderState(state, scale, translation, rotation, camera, x0, y0, x1, y1);
        //#endif
        return true;
        //#else
        //$$ Quaternionf currentCamera = dispatcher.cameraOrientation();
        //$$ if (currentCamera == null) return false;
        //$$ Quaternionf oldCamera = new Quaternionf(currentCamera);
        //$$ boolean oldShadow = ((ModelEntityAccessor) dispatcher).remotely$modelShadow();
        //#if MC >= 1.21.5
        //$$ Vector3f[] lights = RenderSystem.getShaderLights();
        //#else
        //$$ Vector3f[] lights = ModelLightAccessor.remotely$modelLights();
        //#endif
        //$$ if (lights == null || lights.length != 2 || lights[0] == null || lights[1] == null) return false;
        //$$ Vector3f light0 = new Vector3f(lights[0]), light1 = new Vector3f(lights[1]);
        //$$ graphics.flush();
        //$$ graphics.pose().pushPose();
        //$$ try {
        //$$     graphics.pose().translate(x + size / 2f, y + size / 2f, 50);
        //$$     graphics.pose().scale(scale, scale, -scale);
        //$$     graphics.pose().translate(translation.x(), translation.y(), translation.z());
        //$$     graphics.pose().mulPose(rotation);
        //$$     Lighting.setupForEntityInInventory();
        //$$     dispatcher.overrideCameraOrientation(new Quaternionf(camera).conjugate().rotateY((float) Math.PI));
        //$$     dispatcher.setRenderShadow(false);
        //#if MC >= 1.21.4
        //$$     graphics.drawSpecial(buffers -> dispatcher.render(entity, 0, 0, 0, 1f, graphics.pose(), buffers, 15728880));
        //#else
        //$$     RenderSystem.runAsFancy(() -> dispatcher.render(entity, 0, 0, 0, 0, 1f, graphics.pose(), graphics.bufferSource(), 15728880));
        //#endif
        //$$     graphics.flush();
        //$$     return true;
        //$$ } finally {
        //$$     try { graphics.flush(); }
        //$$     finally {
        //$$         dispatcher.overrideCameraOrientation(oldCamera);
        //$$         dispatcher.setRenderShadow(oldShadow);
        //$$         RenderSystem.setShaderLights(light0, light1);
        //$$         graphics.pose().popPose();
        //$$     }
        //$$ }
        //#endif
    }

    private float transformPoseX(float x, float y) {
        //#if MC >= 1.21.6 || MC >= 26.1
        return graphics.pose().m00() * x + graphics.pose().m10() * y + graphics.pose().m20();
        //#endif
        //#if MC < 1.21.6 && MC < 26.1
        //$$ Matrix4f pose = graphics.pose().last().pose();
        //$$ return pose.m00() * x + pose.m10() * y + pose.m30();
        //#endif
    }

    private float transformPoseY(float x, float y) {
        //#if MC >= 1.21.6 || MC >= 26.1
        return graphics.pose().m01() * x + graphics.pose().m11() * y + graphics.pose().m21();
        //#endif
        //#if MC < 1.21.6 && MC < 26.1
        //$$ Matrix4f pose = graphics.pose().last().pose();
        //$$ return pose.m01() * x + pose.m11() * y + pose.m31();
        //#endif
    }

    private float transformPoseScale() {
        //#if MC >= 1.21.6 || MC >= 26.1
        float scaleX = (float) Math.sqrt(graphics.pose().m00() * graphics.pose().m00() + graphics.pose().m01() * graphics.pose().m01());
        float scaleY = (float) Math.sqrt(graphics.pose().m10() * graphics.pose().m10() + graphics.pose().m11() * graphics.pose().m11());
        //#endif
        //#if MC < 1.21.6 && MC < 26.1
        //$$ Matrix4f pose = graphics.pose().last().pose();
        //$$ float scaleX = (float) Math.sqrt(pose.m00() * pose.m00() + pose.m01() * pose.m01());
        //$$ float scaleY = (float) Math.sqrt(pose.m10() * pose.m10() + pose.m11() * pose.m11());
        //#endif
        float scale = Math.max(scaleX, scaleY);
        return scale > 0.0f ? scale : 1.0f;
    }

    private EntityRenderDispatcher entityRenderDispatcher() {
        return Minecraft.getInstance().getEntityRenderDispatcher();
    }

    //#if MC >= 1.21.6
    private <T extends Entity> EntityRenderState freshEntityState(T entity) {
        EntityRenderer<? super T, ?> renderer = entityRenderDispatcher().getRenderer(entity);
        if (renderer == null) return null;
        return freshEntityState(renderer, entity);
    }

    private static <T extends Entity, S extends EntityRenderState> S freshEntityState(EntityRenderer<T, S> renderer, T entity) {
        //#if MC >= 1.21.9
        S state = renderer.createRenderState(entity, 1f);
        //#else
        //$$ S state = renderer.createRenderState();
        //$$ renderer.extractRenderState(entity, state, 1f);
        //#endif
        //#if MC < 1.21.11
        //$$ state.hitboxesRenderState = null;
        //#endif
        //#if MC >= 1.21.10
        state.lightCoords = 15728880;
        //#endif
        return state;
    }
    //#endif

    private float playerPreviewHeadMouseYOffset(int size) { return size * PLAYER_HEAD_MOUSE_Y_OFFSET; }
    private Quaternionf previewBodyRotation(float yaw, float pitch) {
        return new Quaternionf().rotateZ((float) Math.PI).rotateX((float) Math.toRadians(pitch)).rotateY((float) Math.toRadians(yaw * 2));
    }
    private Quaternionf previewHeadRotation(float pitch) { return new Quaternionf().rotateX((float) Math.toRadians(pitch)); }

    private void renderItemWithScissor(ItemStack stack, int x, int y, int z) {
        renderItemDirect(stack, x, y, z);
    }

    private void renderItemDirect(ItemStack stack, int x, int y, int z) {
        //#if MC >= 26.1
        graphics.item(stack, x, y, z);
        //#endif
        //#if MC >= 1.21.6 && MC < 26.1
        //$$ graphics.renderItem(stack, x, y, 0);
        //#endif
        //#if MC >= 1.20.1 && MC < 1.21.6
        //$$ try (ItemRenderState state = new ItemRenderState()) {
        //$$     graphics.flush();
        //$$     graphics.renderItem(stack, x, y, 0, 0);
        //$$ }
        //#endif
    }

    //#if MC < 1.21.6
    //$$ private final class ItemRenderState implements AutoCloseable {
    //$$     private final PoseStack.Pose pose = graphics.pose().last();
    //$$     private final Vector3f light0;
    //$$     private final Vector3f light1;
    //$$
    //$$     private ItemRenderState() {
    //#if MC >= 1.21.5
    //$$         Vector3f[] lights = RenderSystem.getShaderLights();
    //#else
    //$$         Vector3f[] lights = ModelLightAccessor.remotely$modelLights();
    //#endif
    //$$         if (lights == null || lights.length != 2 || lights[0] == null || lights[1] == null) {
    //$$             throw new CaptureException(CaptureException.Reason.UNSUPPORTED, "Native Item Lighting Cannot Be Restored");
    //$$         }
    //$$         light0 = new Vector3f(lights[0]);
    //$$         light1 = new Vector3f(lights[1]);
    //$$     }
    //$$
    //$$     @Override public void close() {
    //$$         Throwable failure = MinecraftModels.release(null, graphics::flush);
    //$$         failure = MinecraftModels.release(failure, () -> {
    //$$             while (graphics.pose().last() != pose) graphics.pose().popPose();
    //$$         });
    //$$         failure = MinecraftModels.release(failure, () -> RenderSystem.setShaderLights(light0, light1));
    //$$         MinecraftModels.throwFailure(failure);
    //$$     }
    //$$ }
    //#endif

    private ItemStack createItemStack(MinecraftGameItem item) {
        if (item == null || item.id() == null || item.id().isBlank()) return ItemStack.EMPTY;
        String id = item.id();
        //#if MC >= 1.21.11 || MC >= 26.1
        Identifier rl = Identifier.fromNamespaceAndPath("minecraft", "air");
        //#endif
        //#if MC >= 1.21.1 && MC < 1.21.11
        //$$ ResourceLocation rl = ResourceLocation.fromNamespaceAndPath("minecraft", "air");
        //#endif
        //#if MC < 1.21.1
        //$$ ResourceLocation rl = new ResourceLocation("minecraft", "air");
        //#endif
        String namespace = "minecraft";
        String path = id;
        if (id.contains(":")) {
            String[] parts = id.split(":", 2);
            if (parts.length > 0 && !parts[0].isBlank()) {
                namespace = parts[0];
            }
            path = parts.length > 1 ? parts[1] : "";
        }
        if (!isValidMinecraftNamespace(namespace) || !isValidMinecraftPath(path)) {
            return ItemStack.EMPTY;
        }
        //#if MC >= 1.21.11 || MC >= 26.1
        rl = Identifier.fromNamespaceAndPath(namespace, path);
        ItemStack stack = BuiltInRegistries.ITEM.getOptional(rl).map(this::createItemStackSafely).orElse(ItemStack.EMPTY);
        //#endif
        //#if MC >= 1.21.1 && MC < 1.21.11
        //$$ rl = ResourceLocation.fromNamespaceAndPath(namespace, path);
        //$$ ItemStack stack = BuiltInRegistries.ITEM.getOptional(rl).map(this::createItemStackSafely).orElse(ItemStack.EMPTY);
        //#endif
        //#if MC < 1.21.1
        //$$ rl = new ResourceLocation(namespace, path);
        //$$ ItemStack stack = BuiltInRegistries.ITEM.getOptional(rl).map(this::createItemStackSafely).orElse(ItemStack.EMPTY);
        //#endif
        if (stack == null || stack.isEmpty()) {
            return ItemStack.EMPTY;
        }
        int count = item.count();
        if (count > 0) {
            stack.setCount(Math.min(count, stack.getMaxStackSize()));
        }
        String name = item.name();
        if (name != null && !name.isBlank()) {
            //#if MC >= 1.21.1
            stack.set(DataComponents.CUSTOM_NAME, toNativeItemName(MinecraftTextComponents.fromValue(name)));
            //#endif
            //#if MC < 1.21.1
            //$$ stack.setHoverName(toNativeItemName(MinecraftTextComponents.fromValue(name)));
            //#endif
        }
        applyItemModelComponent(stack, item);
        if (!applyCustomModelData(stack, item)) return ItemStack.EMPTY;
        applyItemVisualComponents(stack, item);
        List<String> lore = item.lore();
        if (lore != null && !lore.isEmpty()) {
            //#if MC >= 1.21.1
            List<Component> components = new ArrayList<>(lore.size());
            List<Component> styledComponents = new ArrayList<>(lore.size());
            for (String line : lore) {
                if (line != null && !line.isBlank()) {
                    MinecraftTextComponent component = MinecraftTextComponents.fromValue(line);
                    components.add(toNativeComponent(component));
                    styledComponents.add(toNativeLore(component));
                }
            }
            if (!components.isEmpty()) {
                stack.set(DataComponents.LORE, new ItemLore(components, styledComponents));
            }
            //#endif
            //#if MC < 1.21.1
            //$$ ListTag list = new ListTag();
            //$$ for (String line : lore) {
            //$$     if (line != null && !line.isBlank()) {
            //$$         list.add(StringTag.valueOf(Component.Serializer.toJson(toNativeLore(MinecraftTextComponents.fromValue(line)))));
            //$$     }
            //$$ }
            //$$ if (!list.isEmpty()) {
            //$$     CompoundTag tag = stack.getOrCreateTag();
            //$$     CompoundTag display = tag.contains("display") ? tag.getCompound("display") : new CompoundTag();
            //$$     display.put("Lore", list);
            //$$     tag.put("display", display);
            //$$ }
            //#endif
        }
        return stack;
    }

    private void applyItemVisualComponents(ItemStack stack, MinecraftGameItem item) {
        //#if MC >= 1.21.1
        Integer color = dyedItemColor(item);
        if (color != null) {
            Object dyedColor = createDyedItemColor(color);
            if (dyedColor != null) {
                setDataComponent(stack, DataComponents.DYED_COLOR, dyedColor);
            }
        }
        ArmorTrimTag trim = armorTrim(item);
        if (trim != null) {
            Object nativeTrim = createArmorTrim(trim);
            if (nativeTrim != null) {
                setDataComponent(stack, DataComponents.TRIM, nativeTrim);
            }
        }
        //#endif
    }

    //#if MC >= 1.21.1
    @SuppressWarnings({"rawtypes", "unchecked"})
    private void setDataComponent(ItemStack stack, DataComponentType type, Object value) {
        stack.set(type, value);
    }
    //#endif

    private Object createDyedItemColor(int color) {
        try {
            Class<?> type = Class.forName("net.minecraft.world.item.component.DyedItemColor");
            try {
                return type.getConstructor(int.class).newInstance(color & 0xFFFFFF);
            } catch (NoSuchMethodException ignored) {
                return type.getConstructor(int.class, boolean.class).newInstance(color & 0xFFFFFF, true);
            }
        } catch (ReflectiveOperationException ignored) {
            return null;
        }
    }

    private Object createArmorTrim(ArmorTrimTag trim) {
        try {
            String armorTrimClassName = className("net.minecraft.world.item.equipment.trim.ArmorTrim", "net.minecraft.world.item.armortrim.ArmorTrim");
            if (armorTrimClassName == null) {
                return null;
            }
            Object material = trimRegistryHolder("TRIM_MATERIAL", trim.material());
            Object pattern = trimRegistryHolder("TRIM_PATTERN", trim.pattern());
            if (material == null || pattern == null) {
                return null;
            }
            Class<?> holderType = Class.forName("net.minecraft.core.Holder");
            return Class.forName(armorTrimClassName).getConstructor(holderType, holderType).newInstance(material, pattern);
        } catch (ReflectiveOperationException ignored) {
            return null;
        }
    }

    private Object trimRegistryHolder(String registryFieldName, String id) {
        try {
            Level level = currentEntityLevel(Minecraft.getInstance());
            if (level == null) {
                return null;
            }
            Object location = resourceLocation(id);
            if (location == null) {
                return null;
            }
            Object registryKey = Class.forName("net.minecraft.core.registries.Registries").getField(registryFieldName).get(null);
            Class<?> resourceKeyType = Class.forName("net.minecraft.resources.ResourceKey");
            Object entryKey = resourceKeyType.getMethod("create", resourceKeyType, location.getClass()).invoke(null, registryKey, location);
            Object registry = trimRegistry(level.registryAccess(), resourceKeyType, registryKey);
            if (registry == null) {
                return null;
            }
            Object holder = registry.getClass().getMethod("get", resourceKeyType).invoke(registry, entryKey);
            if (holder instanceof Optional<?> optionalHolder && optionalHolder.isPresent()) {
                return optionalHolder.get();
            }
        } catch (ReflectiveOperationException ignored) {
            return null;
        }
        return null;
    }

    private Object trimRegistry(Object registryAccess, Class<?> resourceKeyType, Object registryKey) {
        try {
            Method lookup = registryAccess.getClass().getMethod("lookup", resourceKeyType);
            Object value = lookup.invoke(registryAccess, registryKey);
            if (value instanceof Optional<?> optional) {
                return optional.orElse(null);
            }
            if (value != null) {
                return value;
            }
        } catch (ReflectiveOperationException ignored) {
        }
        try {
            Method registries = registryAccess.getClass().getMethod("registries", resourceKeyType);
            Object value = registries.invoke(registryAccess, registryKey);
            if (value instanceof Optional<?> optional) {
                return optional.orElse(null);
            }
            if (value != null) {
                return value;
            }
        } catch (ReflectiveOperationException ignored) {
        }
        try {
            Method lookupOrThrow = registryAccess.getClass().getMethod("lookupOrThrow", resourceKeyType);
            return lookupOrThrow.invoke(registryAccess, registryKey);
        } catch (ReflectiveOperationException ignored) {
            return null;
        }
    }

    private String className(String... names) {
        for (String name : names) {
            try {
                Class.forName(name);
                return name;
            } catch (ClassNotFoundException ignored) {
            }
        }
        return null;
    }

    private void applyItemModelComponent(ItemStack stack, MinecraftGameItem item) {
        Map<String, Object> components = components(item);
        if (components.isEmpty()) {
            return;
        }
        String model = stringValue(firstComponentValue(components, "minecraft:item_model", "item_model"));
        if (model == null || model.isBlank()) {
            return;
        }
        //#if MC >= 1.21.11 || MC >= 26.1
        Identifier modelId = resourceLocation(model);
        //#endif
        //#if MC >= 1.21.4 && MC < 1.21.11
        //$$ ResourceLocation modelId = resourceLocation(model);
        //#endif
        //#if MC >= 1.21.4 || MC >= 26.1
        if (modelId != null) {
            stack.set(DataComponents.ITEM_MODEL, modelId);
        }
        //#endif
    }

    private boolean applyCustomModelData(ItemStack stack, MinecraftGameItem item) {
        Object value = firstComponentValue(components(item), "minecraft:custom_model_data", "custom_model_data");
        if (value == null && item.tag() != null) value = firstComponentValue(item.tag(), "CustomModelData", "custom_model_data");
        if (value == null) value = item.modelData();
        if (value == null) return true;
        //#if MC >= 1.21.4
        CustomModelData modelData;
        if (value instanceof Number number) {
            float model = number.floatValue();
            if (!Float.isFinite(model)) return false;
            modelData = new CustomModelData(List.of(model), List.of(), List.of(), List.of());
        } else if (value instanceof Map<?, ?> map) {
            for (Object key : map.keySet()) if (!Set.of("floats", "flags", "strings", "colors").contains(key)) return false;
            if (map.get("colors") instanceof List<?> colors) {
                for (Object color : colors) {
                    if (color instanceof Number number && (!Double.isFinite(number.doubleValue()) || number.doubleValue() != number.intValue())) return false;
                }
            }
            try {
                modelData = CustomModelData.CODEC.parse(JsonOps.INSTANCE, MODEL_DATA_JSON.toJsonTree(map)).result().orElse(null);
            } catch (IllegalArgumentException failure) {
                return false;
            }
            if (modelData == null) return false;
            for (Float model : modelData.floats()) if (!Float.isFinite(model)) return false;
        } else return false;
        stack.set(DataComponents.CUSTOM_MODEL_DATA, modelData);
        //#else
        //$$ Integer modelData = value instanceof Number number && Double.isFinite(number.doubleValue())
        //$$         && number.doubleValue() == number.intValue() ? number.intValue() : null;
        //$$ if (modelData == null) return false;
        //#if MC >= 1.21.1
        //$$ stack.set(DataComponents.CUSTOM_MODEL_DATA, new CustomModelData(modelData));
        //#else
        //$$ stack.getOrCreateTag().putInt("CustomModelData", modelData);
        //#endif
        //#endif
        return true;
    }

    private Integer dyedItemColor(MinecraftGameItem item) {
        if (item == null || item.tag() == null || item.tag().isEmpty()) {
            return null;
        }
        Map<String, Object> tag = item.tag();
        Integer color = colorValue(firstComponentValue(tag, "minecraft:dyed_color", "dyed_color", "minecraft:color", "color"));
        if (color != null) {
            return color;
        }
        Map<String, Object> display = mapValue(tag.get("display"));
        color = colorValue(firstComponentValue(display, "color", "Color"));
        if (color != null) {
            return color;
        }
        Map<String, Object> components = components(item);
        color = colorValue(firstComponentValue(components, "minecraft:dyed_color", "dyed_color", "minecraft:color", "color"));
        return color;
    }

    private ArmorTrimTag armorTrim(MinecraftGameItem item) {
        if (item == null || item.tag() == null || item.tag().isEmpty()) {
            return null;
        }
        Map<String, Object> trim = firstMap(item.tag(), "minecraft:trim", "trim", "Trim");
        if (trim.isEmpty()) {
            trim = firstMap(components(item), "minecraft:trim", "trim");
        }
        String material = stringObject(firstComponentValue(trim, "material", "minecraft:material"));
        String pattern = stringObject(firstComponentValue(trim, "pattern", "minecraft:pattern"));
        if (material == null || pattern == null) {
            return null;
        }
        return new ArmorTrimTag(material, pattern);
    }

    private Object firstComponentValue(Map<String, Object> components, String... keys) {
        for (String key : keys) {
            Object value = components.get(key);
            if (value != null) {
                return value;
            }
        }
        return null;
    }

    private Map<String, Object> firstMap(Map<String, Object> map, String... keys) {
        for (String key : keys) {
            Map<String, Object> value = mapValue(map.get(key));
            if (!value.isEmpty()) {
                return value;
            }
        }
        return Map.of();
    }

    private Map<String, Object> components(MinecraftGameItem item) {
        if (item == null || item.tag() == null || item.tag().isEmpty()) {
            return Map.of();
        }
        return mapValue(item.tag().get("components"));
    }

    private Integer colorValue(Object value) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (value instanceof String string) {
            String cleaned = string.trim();
            if (cleaned.startsWith("#")) {
                try {
                    return Integer.parseUnsignedInt(cleaned.substring(1), 16);
                } catch (NumberFormatException ignored) {
                    return null;
                }
            }
            if (cleaned.startsWith("0x") || cleaned.startsWith("0X")) {
                try {
                    return Integer.parseUnsignedInt(cleaned.substring(2), 16);
                } catch (NumberFormatException ignored) {
                    return null;
                }
            }
            try {
                return Integer.parseInt(cleaned);
            } catch (NumberFormatException ignored) {
                try {
                    return Integer.parseUnsignedInt(cleaned, 16);
                } catch (NumberFormatException ignoredAgain) {
                    return null;
                }
            }
        }
        if (value instanceof Map<?, ?> map) {
            Object nested = map.get("rgb");
            if (nested == null) {
                nested = map.get("color");
            }
            if (nested == null) {
                nested = map.get("value");
            }
            return colorValue(nested);
        }
        return null;
    }

    private Map<String, Object> mapValue(Object value) {
        if (!(value instanceof Map<?, ?> map) || map.isEmpty()) {
            return Map.of();
        }
        LinkedHashMap<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (entry.getKey() != null && entry.getValue() != null) {
                out.put(String.valueOf(entry.getKey()), entry.getValue());
            }
        }
        return out.isEmpty() ? Map.of() : Map.copyOf(out);
    }

    private Integer integerObject(Object value) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (value instanceof String string) {
            try {
                return Integer.parseInt(string.trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        if (value instanceof Map<?, ?> map) {
            Object nested = map.get("value");
            if (nested == null) {
                nested = map.get("model");
            }
            if (nested == null) {
                nested = map.get("data");
            }
            if (nested == null) {
                nested = map.get("float");
            }
            if (nested == null) {
                nested = map.get("number");
            }
            if (nested == null) {
                nested = map.get("floats");
            }
            if (nested == null) {
                nested = map.get("values");
            }
            return integerObject(nested);
        }
        if (value instanceof List<?> list) {
            return list.isEmpty() ? null : integerObject(list.get(0));
        }
        return null;
    }

    private String stringObject(Object value) {
        if (value instanceof String string && !string.isBlank()) {
            return string.trim();
        }
        if (value instanceof Map<?, ?> map) {
            Object nested = map.get("id");
            if (nested == null) {
                nested = map.get("name");
            }
            if (nested == null) {
                nested = map.get("value");
            }
            return stringObject(nested);
        }
        return null;
    }

    //#if MC >= 1.21.11 || MC >= 26.1
    private static Identifier resourceLocation(String value) {
    //#endif
    //#if MC >= 1.21.1 && MC < 1.21.11
    //$$ private static ResourceLocation resourceLocation(String value) {
    //#endif
    //#if MC < 1.21.1
    //$$ private static ResourceLocation resourceLocation(String value) {
    //#endif
        if (value == null || value.isBlank()) {
            return null;
        }
        String namespace = "minecraft";
        String path = value.trim();
        if (path.contains(":")) {
            String[] parts = path.split(":", 2);
            namespace = parts.length > 0 && !parts[0].isBlank() ? parts[0] : namespace;
            path = parts.length > 1 ? parts[1] : "";
        }
        if (!isValidMinecraftNamespace(namespace) || !isValidMinecraftPath(path)) {
            return null;
        }
        //#if MC >= 1.21.11 || MC >= 26.1
        return Identifier.fromNamespaceAndPath(namespace, path);
        //#endif
        //#if MC >= 1.21.1 && MC < 1.21.11
        //$$ return ResourceLocation.fromNamespaceAndPath(namespace, path);
        //#endif
        //#if MC < 1.21.1
        //$$ return new ResourceLocation(namespace, path);
        //#endif
    }

    private static boolean isValidMinecraftNamespace(String namespace) {
        if (namespace == null || namespace.isBlank()) {
            return false;
        }
        for (int i = 0; i < namespace.length(); i++) {
            char c = namespace.charAt(i);
            if (!(c >= 'a' && c <= 'z') && !(c >= '0' && c <= '9') && c != '_' && c != '-' && c != '.') {
                return false;
            }
        }
        return true;
    }

    private static boolean isValidMinecraftPath(String path) {
        if (path == null || path.isBlank()) {
            return false;
        }
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            if (!(c >= 'a' && c <= 'z') && !(c >= '0' && c <= '9') && c != '_' && c != '-' && c != '.' && c != '/') {
                return false;
            }
        }
        return true;
    }

    private ItemStack createItemStackSafely(Item item) {
        try {
            return new ItemStack(item);
        } catch (RuntimeException ignored) {
            return ItemStack.EMPTY;
        }
    }



    private Component toNativeItemName(MinecraftTextComponent component) {
        return toNativeComponent(component).copy().withStyle(style -> style.withItalic(false));
    }

    private Component toNativeLore(MinecraftTextComponent component) {
        MutableComponent nativeComponent = toNativeComponent(component).copy();
        if (!hasExplicitColor(component)) {
            nativeComponent.withStyle(ChatFormatting.DARK_GRAY);
        }
        if (!hasExplicitItalic(component)) {
            nativeComponent.withStyle(style -> style.withItalic(true));
        }
        return nativeComponent;
    }

    private boolean hasExplicitColor(MinecraftTextComponent component) {
        if (component == null) {
            return false;
        }
        if (component.color() != null) {
            return true;
        }
        for (MinecraftTextComponent extra : component.extra()) {
            if (hasExplicitColor(extra)) {
                return true;
            }
        }
        return false;
    }

    private boolean hasExplicitItalic(MinecraftTextComponent component) {
        if (component == null) {
            return false;
        }
        if (component.italic() != null) {
            return true;
        }
        for (MinecraftTextComponent extra : component.extra()) {
            if (hasExplicitItalic(extra)) {
                return true;
            }
        }
        return false;
    }

    //#if MC >= 26.1
    public GuiGraphicsExtractor getGraphics() {
        return graphics;
    }
    //#endif
    //#if MC >= 1.20.1 && MC < 26.1
    //$$ public GuiGraphics getGraphics() {
    //$$     return graphics;
    //$$ }
    //#endif
    //#if MC < 1.20.1
    //$$ public PoseStack getGraphics() {
    //$$     return graphics;
    //$$ }
    //#endif

    public static synchronized void prepareFrame() {
        Minecraft minecraft = Minecraft.getInstance();
        Object font = minecraft.font;
        Object language = Language.getInstance();
        Object resources = minecraft.getResourceManager();
        if (textFont != font || textLanguage != language || textResources != resources) {
            textFont = font;
            textLanguage = language;
            textResources = resources;
            TextRenderer.invalidateMetrics();
        }
        long revision = TextRenderer.metricsRevision();
        if (textRevision != revision) {
            STYLED_TEXT_CACHE.clear();
            textRevision = revision;
        }
    }

    public void drawText(String text, int x, int y, int color, boolean shadow) {
        if (text == null || text.isEmpty()) return;
        drawTextSequence(prepareText(text, null), x, y, color, shadow);
    }

    public void drawTextSequence(FormattedCharSequence text, int x, int y, int color, boolean shadow) {
        //#if MC < 1.21.6 && MC < 26.1
        //$$ if (((color >>> 24) & 0xFF) <= 4) return;
        //#endif
        //#if MC >= 26.1
        graphics.text(Minecraft.getInstance().font, text, x, y, color, shadow);
        //#endif
        //#if MC >= 1.20.1 && MC < 26.1
        //$$ graphics.drawString(Minecraft.getInstance().font, text, x, y, color, shadow);
        //#endif
        //#if MC < 1.20.1
        //$$ if (shadow) Minecraft.getInstance().font.drawShadow(graphics, text, x, y, color);
        //$$ else Minecraft.getInstance().font.draw(graphics, text, x, y, color);
        //#endif
    }

    public void drawStyledText(Object text, int x, int y, int color, boolean shadow) {
        if (text instanceof StyledText styledText) {
            //#if MC < 1.21.6 && MC < 26.1
            //$$ if (((styledText.color >>> 24) & 0xFF) <= 4) return;
            //#endif
            //#if MC >= 1.21.6 || MC >= 26.1
            if (((styledText.color >>> 24) & 0xFF) == 0) return;
            //#endif
            drawTextSequence(prepareText(styledText.text, styledText.font), x, y, styledText.color, shadow);
            return;
        }
        if (text instanceof Component component) {
            //#if MC < 1.21.6 && MC < 26.1
            //$$ if (((color >>> 24) & 0xFF) <= 4) {
            //$$     return;
            //$$ }
            //#endif
            //#if MC >= 26.1
            graphics.text(Minecraft.getInstance().font, component, x, y, color, shadow);
            //#endif
            //#if MC >= 1.20.1 && MC < 26.1
            //$$ {
            //$$     if (shadow) {
            //$$         graphics.drawString(Minecraft.getInstance().font, component, x, y, color, true);
            //$$         return;
            //$$     }
            //$$     graphics.drawString(Minecraft.getInstance().font, component, x, y, color, false);
            //$$ }
            //#endif
            //#if MC < 1.20.1
            //$$ if (shadow) {
            //$$     Minecraft.getInstance().font.drawShadow(graphics, component, x, y, color);
            //$$     return;
            //$$ }
            //$$ Minecraft.getInstance().font.draw(graphics, component, x, y, color);
            //#endif
            return;
        }
        drawText(String.valueOf(text), x, y, color, shadow);
    }

    public static Object font(String value) { return resourceLocation(value); }

    public static synchronized FormattedCharSequence prepareText(String text, Object font) {
        prepareFrame();
        StyledTextKey key = new StyledTextKey(text, font);
        FormattedCharSequence cached = STYLED_TEXT_CACHE.get(key);
        if (cached != null) return cached;
        MutableComponent component = Component.literal(text);
        //#if MC >= 1.21.11 || MC >= 26.1
        if (font instanceof Identifier id) {
        //#endif
        //#if MC < 1.21.11 && MC < 26.1
        //$$ if (font instanceof ResourceLocation id) {
        //#endif
            //#if MC >= 1.21.9 || MC >= 26.1
            component.setStyle(Style.EMPTY.withFont(new FontDescription.Resource(id)));
            //#endif
            //#if MC < 1.21.9 && MC < 26.1
            //$$ component.setStyle(Style.EMPTY.withFont(id));
            //#endif
        }
        FormattedCharSequence sequence = component.getVisualOrderText();
        STYLED_TEXT_CACHE.put(key, sequence);
        if (STYLED_TEXT_CACHE.size() > STYLED_TEXT_CACHE_LIMIT) {
            StyledTextKey oldest = STYLED_TEXT_CACHE.keySet().iterator().next();
            STYLED_TEXT_CACHE.remove(oldest);
        }
        return sequence;
    }

    private record StyledTextKey(String text, Object font) {
    }

    public void fill(int x1, int y1, int x2, int y2, int argb) {
        DebugDrawStats.recordFill();
        //#if MC >= 1.20.1
        graphics.fill(x1, y1, x2, y2, argb);
        //#endif
        //#if MC < 1.20.1
        //$$ GuiComponent.fill(graphics, x1, y1, x2, y2, argb);
        //#endif
    }

    public void fillRoundedRectWithBorders(int x, int y, int width, int height, float roundness, int bgColor, int borderColor, int outerBorderColor) {
        float outerBorderWidth = 1f;
        float innerBorderWidth = 1f;
        fillRoundedRect(x - outerBorderWidth, y - outerBorderWidth, width + 2 * outerBorderWidth, height + 2 * outerBorderWidth, roundness + outerBorderWidth, outerBorderColor);
        fillRoundedRect(x, y, width, height, roundness, borderColor);
        fillRoundedRect(x + innerBorderWidth, y + innerBorderWidth, width - 2 * innerBorderWidth, height - 2 * innerBorderWidth, Math.max(0, roundness - innerBorderWidth), bgColor);
    }

    public void fillRoundedRect(float x, float y, float width, float height, float radius, int color) {
        float r = Math.min(radius, Math.min(width, height) / 2.0f);
        if (r <= 0) {
            fill((int) x, (int) y, (int) (x + width), (int) (y + height), color);
            return;
        }
        if ((color >>> 24) == 0 || !Float.isFinite(r)) return;
        int left = (int) Math.floor(x);
        int top = (int) Math.floor(y);
        RoundedKey key = new RoundedKey((int) Math.ceil(x + width) - left, (int) Math.ceil(y + height) - top,
            (int) Math.ceil(x + r) - left, (int) Math.floor(x + width - r) - left,
            (int) Math.ceil(y + r) - top, (int) Math.floor(y + height - r) - top, r);
        int[] geometry = ROUNDED_CACHE.get(key);
        if (geometry == null) {
            geometry = roundedGeometry(key);
            if (geometry.length <= 16_384) {
                while (!ROUNDED_CACHE.isEmpty() && (ROUNDED_CACHE.size() >= 256 || roundedValues + geometry.length > 65_536)) {
                    RoundedKey oldest = ROUNDED_CACHE.keySet().iterator().next();
                    roundedValues -= ROUNDED_CACHE.remove(oldest).length;
                }
                ROUNDED_CACHE.put(key, geometry);
                roundedValues += geometry.length;
            }
        }
        for (int i = 0; i < geometry.length; i += 4) {
            fill(left + geometry[i], top + geometry[i + 1], left + geometry[i + 2], top + geometry[i + 3], color);
        }
    }

    private static int[] roundedGeometry(RoundedKey key) {
        List<Integer> spans = new ArrayList<>();
        if (key.innerLeft() < key.innerRight()) {
            rectangle(spans, key.innerLeft(), 0, key.innerRight(), key.height());
        }
        if (key.innerTop() < key.innerBottom()) {
            rectangle(spans, 0, key.innerTop(), key.innerLeft(), key.innerBottom());
            rectangle(spans, key.innerRight(), key.innerTop(), key.width(), key.innerBottom());
        }
        int ri = (int) Math.ceil(key.radius());
        float rSq = key.radius() * key.radius();
        for (int dy = 0; dy < ri; dy++) {
            float fy = key.radius() - dy - 0.5f;
            int ix = (int) Math.ceil((float) Math.sqrt(Math.max(0f, rSq - fy * fy)));
            int bottom = key.height() - dy - 1;
            if (dy < key.height()) {
                rectangle(spans, key.innerLeft() - ix, dy, key.innerLeft(), dy + 1);
                rectangle(spans, key.innerRight(), dy, key.innerRight() + ix, dy + 1);
            }
            if (bottom >= 0 && bottom < key.height()) {
                rectangle(spans, key.innerLeft() - ix, bottom, key.innerLeft(), bottom + 1);
                rectangle(spans, key.innerRight(), bottom, key.innerRight() + ix, bottom + 1);
            }
        }
        return spans.stream().mapToInt(Integer::intValue).toArray();
    }

    private static void rectangle(List<Integer> spans, int left, int top, int right, int bottom) {
        spans.add(left);
        spans.add(top);
        spans.add(right);
        spans.add(bottom);
    }

    private record RoundedKey(int width, int height, int innerLeft, int innerRight, int innerTop, int innerBottom, float radius) {
    }

    private record GradientKey(int length, int color1, int color2) {
    }

    public void fillGradient(int x1, int y1, int x2, int y2, int color1, int color2, boolean horizontal) {
        int length = horizontal ? x2 - x1 : y2 - y1;
        if (length <= 0) return;
        if (!horizontal && length > 32) {
            //#if MC >= 1.20.1
            graphics.fillGradient(x1, y1, x2, y2, color1, color2);
            //#endif
            //#if MC < 1.20.1
            //$$ GuiComponent.fillGradient(graphics, x1, y1, x2, y2, color1, color2);
            //#endif
            return;
        }
        GradientKey key = new GradientKey(length, color1, color2);
        int[] strips = GRADIENT_CACHE.get(key);
        if (strips == null) {
            strips = gradientGeometry(length, color1, color2);
            GRADIENT_CACHE.put(key, strips);
            if (GRADIENT_CACHE.size() > 256) GRADIENT_CACHE.remove(GRADIENT_CACHE.keySet().iterator().next());
        }
        for (int i = 0; i < strips.length; i += 3) {
            if (horizontal) fill(x1 + strips[i], y1, x1 + strips[i + 1], y2, strips[i + 2]);
            else fill(x1, y1 + strips[i], x2, y1 + strips[i + 1], strips[i + 2]);
        }
    }

    private static int[] gradientGeometry(int length, int color1, int color2) {
        float a1 = (float) (color1 >> 24 & 255);
        float r1 = (float) (color1 >> 16 & 255);
        float g1 = (float) (color1 >> 8 & 255);
        float b1 = (float) (color1 & 255);
        float a2 = (float) (color2 >> 24 & 255);
        float r2 = (float) (color2 >> 16 & 255);
        float g2 = (float) (color2 >> 8 & 255);
        float b2 = (float) (color2 & 255);
        int stripCount = Math.min(length, 32);
        int[] strips = new int[stripCount * 3];
        for (int strip = 0; strip < stripCount; strip++) {
            int stripStart = strip * length / stripCount;
            int stripEnd = (strip + 1) * length / stripCount;
            float center = (stripStart + stripEnd - 1) * 0.5f;
            float t = length == 1 ? 0.0f : center / (length - 1);
            int a = (int) (a1 * (1 - t) + a2 * t);
            int r = (int) (r1 * (1 - t) + r2 * t);
            int g = (int) (g1 * (1 - t) + g2 * t);
            int b = (int) (b1 * (1 - t) + b2 * t);
            strips[strip * 3] = stripStart;
            strips[strip * 3 + 1] = stripEnd;
            strips[strip * 3 + 2] = (a << 24) | (r << 16) | (g << 8) | b;
        }
        return strips;
    }

    public void drawBufferedImage(BufferedImage image, float x, float y, float width, float height) {
        if (image == null) return;
        ReTextureHandle handle = textures.getTexture(image);
        if (handle == null) return;
        int dw = Math.max(1, (int) Math.ceil(width <= 0 ? handle.getWidth() : width));
        int dh = Math.max(1, (int) Math.ceil(height <= 0 ? handle.getHeight() : height));
        //#if MC26_4 >= 6
        //$$ graphics.blit(GuiPipeline.TEXTURED, (Identifier) handle.getId(), Math.round(x), Math.round(y), 0f, 0f, dw, dh, handle.getWidth(), handle.getHeight(), handle.getWidth(), handle.getHeight());
        //#elseif MC >= 1.21.11 || MC >= 26.1
        graphics.blit(RenderPipelines.GUI_TEXTURED, (Identifier) handle.getId(), (int) Math.round(x), (int) Math.round(y), 0f, 0f, dw, dh, handle.getWidth(), handle.getHeight(), handle.getWidth(), handle.getHeight());
        //#endif
        //#if MC >= 1.21.9 && MC < 1.21.11
        //$$ graphics.blit(RenderPipelines.GUI_TEXTURED, (ResourceLocation) handle.getId(), (int) Math.round(x), (int) Math.round(y), 0f, 0f, dw, dh, handle.getWidth(), handle.getHeight(), handle.getWidth(), handle.getHeight());
        //#endif
        //#if MC >= 1.21.6 && MC < 1.21.9
        //$$ graphics.blit(RenderPipelines.GUI_TEXTURED, (ResourceLocation) handle.getId(), (int) Math.round(x), (int) Math.round(y), 0f, 0f, dw, dh, handle.getWidth(), handle.getHeight(), handle.getWidth(), handle.getHeight());
        //#endif
        //#if MC >= 1.21.5 && MC < 1.21.6
        //$$ graphics.blit(RenderType::guiTextured, (ResourceLocation) handle.getId(), (int) Math.round(x), (int) Math.round(y), 0f, 0f, dw, dh, handle.getWidth(), handle.getHeight(), handle.getWidth(), handle.getHeight());
        //#endif
        //#if MC >= 1.21.4 && MC < 1.21.5
        //$$ graphics.blit(RenderType::guiTextured, (ResourceLocation) handle.getId(), (int) Math.round(x), (int) Math.round(y), 0f, 0f, dw, dh, handle.getWidth(), handle.getHeight(), handle.getWidth(), handle.getHeight());
        //#endif
        //#if MC >= 1.20.1 && MC < 1.21.4
        //$$ graphics.blit((ResourceLocation) handle.getId(), (int) Math.round(x), (int) Math.round(y), dw, dh, 0f, 0f, handle.getWidth(), handle.getHeight(), handle.getWidth(), handle.getHeight());
        //#endif
        //#if MC < 1.20.1
        //$$ RenderSystem.enableBlend();
        //$$ RenderSystem.defaultBlendFunc();
        //$$ RenderSystem.setShader(GameRenderer::getPositionTexShader);
        //$$ RenderSystem.setShaderTexture(0, (ResourceLocation) handle.getId());
        //$$ Matrix4f matrix = graphics.pose().last().pose();
        //$$ Tesselator tesselator = Tesselator.getInstance();
        //$$ BufferBuilder builder = tesselator.getBuilder();
        //$$ builder.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_TEX);
        //$$ float minU = 0.0f;
        //$$ float minV = 0.0f;
        //$$ float maxU = 1.0f;
        //$$ float maxV = 1.0f;
        //$$ builder.vertex(matrix, x, y + dh, 0).uv(minU, maxV).endVertex();
        //$$ builder.vertex(matrix, x + dw, y + dh, 0).uv(maxU, maxV).endVertex();
        //$$ builder.vertex(matrix, x + dw, y, 0).uv(maxU, minV).endVertex();
        //$$ builder.vertex(matrix, x, y, 0).uv(minU, minV).endVertex();
        //$$ tesselator.end();
        //$$ RenderSystem.disableBlend();
        //#endif
    }

    public boolean drawNativeTexture(Object texture, float x, float y, float width, float height, float u, float v, float regionWidth, float regionHeight, float textureWidth, float textureHeight) {
        return drawNativeTexture(texture, x, y, width, height, u, v, regionWidth, regionHeight, textureWidth, textureHeight, 0xFFFFFFFF);
    }

    public boolean drawNativeTexture(Object texture, float x, float y, float width, float height, float u, float v, float regionWidth, float regionHeight, float textureWidth, float textureHeight, int color) {
        if (texture == null) return false;
        int dw = Math.max(1, (int) Math.ceil(width));
        int dh = Math.max(1, (int) Math.ceil(height));
        int rw = Math.max(1, (int) Math.ceil(regionWidth));
        int rh = Math.max(1, (int) Math.ceil(regionHeight));
        int tw = Math.max(1, (int) Math.ceil(textureWidth));
        int th = Math.max(1, (int) Math.ceil(textureHeight));
        //#if MC >= 1.21.11 || MC >= 26.1
        if (texture instanceof Identifier id) {
            //#if MC >= 26.2 && MC < 26.3
            if (id.getPath().startsWith("textures/gui/container/")) {
                return false;
            }
            //#endif
            //#if MC26_4 >= 6
            //$$ graphics.blit(GuiPipeline.TEXTURED, id, Math.round(x), Math.round(y), u, v, dw, dh, rw, rh, tw, th, color);
            //#else
            graphics.blit(RenderPipelines.GUI_TEXTURED, id, (int) Math.round(x), (int) Math.round(y), u, v, dw, dh, rw, rh, tw, th, color);
            //#endif
            return true;
        }
        //#endif
        //#if MC >= 1.21.9 && MC < 1.21.11
        //$$ if (texture instanceof ResourceLocation id) {
        //$$     graphics.blit(RenderPipelines.GUI_TEXTURED, id, (int) Math.round(x), (int) Math.round(y), u, v, dw, dh, rw, rh, tw, th, color);
        //$$     return true;
        //$$ }
        //#endif
        //#if MC >= 1.21.6 && MC < 1.21.9
        //$$ if (texture instanceof ResourceLocation id) {
        //$$     graphics.blit(RenderPipelines.GUI_TEXTURED, id, (int) Math.round(x), (int) Math.round(y), u, v, dw, dh, rw, rh, tw, th, color);
        //$$     return true;
        //$$ }
        //#endif
        //#if MC >= 1.21.5 && MC < 1.21.6
        //$$ if (texture instanceof ResourceLocation id) {
        //$$     graphics.blit(RenderType::guiTextured, id, (int) Math.round(x), (int) Math.round(y), u, v, dw, dh, rw, rh, tw, th, color);
        //$$     return true;
        //$$ }
        //#endif
        //#if MC >= 1.21.4 && MC < 1.21.5
        //$$ if (texture instanceof ResourceLocation id) {
        //$$     graphics.blit(RenderType::guiTextured, id, (int) Math.round(x), (int) Math.round(y), u, v, dw, dh, rw, rh, tw, th, color);
        //$$     return true;
        //$$ }
        //#endif
        //#if MC >= 1.20.1 && MC < 1.21.4
        //$$ if (texture instanceof ResourceLocation id) {
        //$$     float[] previous = RenderSystem.getShaderColor().clone();
        //$$     RenderSystem.setShaderColor((color >> 16 & 255) / 255f, (color >> 8 & 255) / 255f, (color & 255) / 255f, (color >>> 24) / 255f);
        //$$     try {
        //$$         graphics.blit(id, (int) Math.round(x), (int) Math.round(y), dw, dh, u, v, rw, rh, tw, th);
        //$$     } finally {
        //$$         RenderSystem.setShaderColor(previous[0], previous[1], previous[2], previous[3]);
        //$$     }
        //$$     return true;
        //$$ }
        //#endif
        return false;
    }

    public void drawInvertedRect(float x1, float y1, float x2, float y2) {
        if (x1 == x2 || y1 == y2) return;
        float minX = Math.min(x1, x2);
        float minY = Math.min(y1, y2);
        float maxX = Math.max(x1, x2);
        float maxY = Math.max(y1, y2);
        //#if MC >= 1.21.11 || MC >= 26.1
        graphics.textHighlight((int) Math.floor(minX), (int) Math.floor(minY), (int) Math.ceil(maxX), (int) Math.ceil(maxY), true);
        //#endif
        //#if MC >= 1.21.8 && MC < 1.21.11
        //$$ graphics.textHighlight((int) Math.floor(minX), (int) Math.floor(minY), (int) Math.ceil(maxX), (int) Math.ceil(maxY));
        //#endif
        //#if MC >= 1.21.6 && MC < 1.21.8
        //$$ graphics.fill(RenderPipelines.GUI_TEXT_HIGHLIGHT, (int) Math.floor(minX), (int) Math.floor(minY), (int) Math.ceil(maxX), (int) Math.ceil(maxY), SELECTION_COLOR);
        //#endif
        //#if MC < 1.21.6 && MC < 26.1
        //$$ graphics.fill(RenderType.guiTextHighlight(), (int) Math.floor(minX), (int) Math.floor(minY), (int) Math.ceil(maxX), (int) Math.ceil(maxY), SELECTION_COLOR);
        //#endif
        //#if MC < 1.20.1
        //$$ float alpha = ((SELECTION_COLOR >> 24) & 0xFF) / 255.0f;
        //$$ float red = 0.0f;
        //$$ float green = 0.0f;
        //$$ float blue = (SELECTION_COLOR & 0xFF) / 255.0f;
        //$$ RenderSystem.enableColorLogicOp();
        //$$ RenderSystem.logicOp(GL11.GL_OR_REVERSE);
        //$$ RenderSystem.disableBlend();
        //$$ RenderSystem.setShaderColor(red, green, blue, alpha);
        //$$ RenderSystem.setShader(GameRenderer::getPositionColorShader);
        //$$ Matrix4f matrix = graphics.pose().last().pose();
        //$$ Tesselator tesselator = Tesselator.getInstance();
        //$$ BufferBuilder builder = tesselator.getBuilder();
        //$$ builder.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_COLOR);
        //$$ builder.vertex(matrix, minX, minY, 0).color(red, green, blue, alpha).endVertex();
        //$$ builder.vertex(matrix, maxX, minY, 0).color(red, green, blue, alpha).endVertex();
        //$$ builder.vertex(matrix, maxX, maxY, 0).color(red, green, blue, alpha).endVertex();
        //$$ builder.vertex(matrix, minX, maxY, 0).color(red, green, blue, alpha).endVertex();
        //$$ tesselator.end();
        //$$ RenderSystem.disableColorLogicOp();
        //$$ RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);
        //#endif
    }

    private static final class McMatrixStack implements ReMatrixStack {
        private int depth;
        //#if MC >= 1.21.6 || MC >= 26.1
        private final Matrix3x2fStack pose;
        private final PoseFrames frames;

        private McMatrixStack(Matrix3x2fStack pose) {
            this.pose = pose;
            this.frames = new PoseFrames(pose);
        }
        //#endif

        //#if MC < 1.21.6 && MC < 26.1
        //$$ private final PoseStack pose;
        //$$
        //$$ private McMatrixStack(PoseStack pose) {
        //$$     this.pose = pose;
        //$$ }
        //#endif

        @Override
        public void push() {
            //#if MC >= 1.21.6 || MC >= 26.1
            frames.push();
            //#endif
            //#if MC < 1.21.6 && MC < 26.1
            //$$ pose.pushPose();
            //#endif
            depth++;
        }

        @Override
        public void pop() {
            //#if MC >= 1.21.6 || MC >= 26.1
            frames.pop();
            //#endif
            //#if MC < 1.21.6 && MC < 26.1
            //$$ pose.popPose();
            //#endif
            depth--;
        }

        @Override
        public void translate(float x, float y, float z) {
            //#if MC >= 1.21.6 || MC >= 26.1
            pose.translate(x, y);
            //#endif
            //#if MC < 1.21.6 && MC < 26.1
            //$$ pose.translate(x, y, z);
            //#endif
        }

        @Override
        public void scale(float x, float y, float z) {
            //#if MC >= 1.21.6 || MC >= 26.1
            pose.scale(x, y);
            //#endif
            //#if MC < 1.21.6 && MC < 26.1
            //$$ pose.scale(x, y, z);
            //#endif
        }

        @Override
        public void rotate(float angle, float x, float y, float z) {
            //#if MC >= 1.21.6 || MC >= 26.1
            pose.rotate((float) Math.toRadians(angle));
            //#endif
            //#if MC < 1.21.6 && MC < 26.1
            //$$ pose.mulPose(new Quaternionf().fromAxisAngleDeg(x, y, z, angle));
            //#endif
        }

        @Override
        public void multiply(float angle) {
            //#if MC >= 1.21.6 || MC >= 26.1
            pose.rotate((float) Math.toRadians(angle));
            //#endif
            //#if MC < 1.21.6 && MC < 26.1
            //$$ pose.mulPose(new Quaternionf().fromAxisAngleDeg(0f, 0f, 1f, angle));
            //#endif
        }
    }

    private static final class ClipEntry {
        final float[] bounds;
        final ClipEntry parent;
        final int depth;
        private ReScissorStack.ScissorBox box;

        ClipEntry(float[] bounds, ClipEntry parent) {
            this.bounds = bounds;
            this.parent = parent;
            this.depth = parent == null ? 1 : parent.depth + 1;
        }

        ReScissorStack.ScissorBox box() {
            if (box == null) box = new ReScissorStack.ScissorBox((int) bounds[0], (int) bounds[1], (int) bounds[2], (int) bounds[3]);
            return box;
        }
    }

    private record ClipState(ClipEntry clip) { }

    private final class McScissorStack implements ReScissorStack {
        private ClipEntry clip;
        private final Deque<ClipState> stateStack = new ArrayDeque<>();
        private final Deque<ClipEntry> restoreStack = new ArrayDeque<>();

        @Override
        public void pushState() {
            stateStack.push(new ClipState(clip));
        }

        @Override
        public void popState() {
            if (stateStack.isEmpty()) return;
            restore(stateStack.pop().clip());
        }

        private void restore(ClipEntry saved) {
            if (clip == saved) return;
            ClipEntry current = clip;
            ClipEntry target = saved;
            restoreStack.clear();
            while (current != target) {
                if (current != null && (target == null || current.depth >= target.depth)) current = current.parent;
                else {
                    restoreStack.push(target);
                    target = target.parent;
                }
            }
            try {
                while (clip != current) disable();
                while (!restoreStack.isEmpty()) {
                    ClipEntry entry = restoreStack.pop();
                    clip = entry;
                    if (applyScissor(entry.bounds)) nativeScissorDepth++;
                }
            } finally {
                restoreStack.clear();
            }
        }

        @Override
        public void clear() {
            while (nativeScissorDepth > 0) {
                disableNativeScissor();
                nativeScissorDepth--;
            }
            clip = null;
        }

        @Override
        public void enable(float x1, float y1, float x2, float y2) {
            float reqX = x1;
            float reqY = y1;
            float reqW = x2 - x1;
            float reqH = y2 - y1;

            if (clip != null) {
                float[] parent = clip.bounds;
                float parentX = parent[0];
                float parentY = parent[1];
                float parentW = parent[2];
                float parentH = parent[3];

                float intersectX1 = Math.max(reqX, parentX);
                float intersectY1 = Math.max(reqY, parentY);
                float intersectX2 = Math.min(reqX + reqW, parentX + parentW);
                float intersectY2 = Math.min(reqY + reqH, parentY + parentH);

                reqX = intersectX1;
                reqY = intersectY1;
                reqW = Math.max(0, intersectX2 - intersectX1);
                reqH = Math.max(0, intersectY2 - intersectY1);
            }

            float[] entry = new float[]{reqX, reqY, reqW, reqH};
            clip = new ClipEntry(entry, clip);
            if (applyScissor(entry)) {
                nativeScissorDepth++;
            }
        }

        @Override
        public void disable() {
            if (clip == null) return;
            clip = clip.parent;
            if (nativeScissorDepth > 0) {
                disableNativeScissor();
                nativeScissorDepth--;
            }
        }

        @Override
        public boolean contains(int x, int y) {
            if (clip == null) return true;
            float[] entry = clip.bounds;
            return x >= entry[0] && x < entry[0] + entry[2] && y >= entry[1] && y < entry[1] + entry[3];
        }

        @Override
        public ScissorBox getCurrent() {
            return clip == null ? null : clip.box();
        }

    }

    private record EntityKey(String id, String name, String texture, Object skin, boolean slim, boolean baby, Map<String, Object> tag, long skinRevision, int stamp) {
        private EntityKey(MinecraftRenderEntity entity, long skinRevision) {
            this(entity.id(), entity.name(), entity.texture(), entity.skin(), entity.slim(), entity.baby(), entity.tag(), skinRevision,
                    Objects.hash(entity.id(), entity.name(), entity.texture(), entity.skin(), entity.slim(), entity.baby(), entity.tag(), skinRevision));
        }

        @Override public int hashCode() { return stamp; }
    }

    private record ArmorTrimTag(String material, String pattern) {
    }

    //#if MC >= 1.21.1 || MC >= 26.1
    private static final class PreviewRemotePlayer extends RemotePlayer {
        private final PlayerSkin skin;

        private PreviewRemotePlayer(ClientLevel level, GameProfile profile, PlayerSkin skin) {
            super(level, profile);
            this.skin = skin;
        }

        @Override
        public PlayerSkin getSkin() {
            return skin;
        }

        @Override
        public boolean isModelPartShown(PlayerModelPart part) {
            return true;
        }
    }
    //#endif

    //#if MC < 1.21.1
    //$$ private static final class PreviewRemotePlayer extends RemotePlayer {
    //$$     private final ResourceLocation texture;
    //$$     private final boolean slim;
    //$$     private PreviewRemotePlayer(ClientLevel level, GameProfile profile, ResourceLocation texture, boolean slim) {
    //$$         super(level, profile);
    //$$         this.texture = texture;
    //$$         this.slim = slim;
    //$$     }
    //$$     @Override public ResourceLocation getSkinTextureLocation() { return texture; }
    //$$     @Override public String getModelName() { return slim ? "slim" : "default"; }
    //$$     @Override public boolean isModelPartShown(PlayerModelPart part) { return true; }
    //$$ }
    //#endif

    private record CachedTexture(ReTextureHandle handle, NativeImage image, Runnable upload, Runnable release, long revision) {
    }

    static void resourcesReloaded() {
        ENTITY_CACHE.clear(); ENTITY_KEYS.clear(); ITEM_STACK_CACHE.clear();
        NATIVE_ITEMS.clear(); NATIVE_ENTITIES.clear();
        entityCacheLevel = null;
        Throwable failure = MinecraftModels.release(null, PREVIEW_PARTICLES::close);
        retireTextures();
        MinecraftModels.throwFailure(failure);
    }

    private static void retireTextures() {
        synchronized (TEXTURE_CACHE) {
            for (CachedTexture texture : TEXTURE_CACHE.values()) RETIRED_TEXTURES.add(texture.release());
            TEXTURE_CACHE.clear();
        }
    }

    private static void releaseTexture(BufferedImage image) {
        synchronized (TEXTURE_CACHE) {
            CachedTexture cached = TEXTURE_CACHE.remove(image);
            if (cached != null) RETIRED_TEXTURES.add(cached.release());
        }
    }

    static void endTextureFrame() {
        Throwable failure = null;
        Runnable release;
        while ((release = RETIRED_TEXTURES.poll()) != null) failure = MinecraftModels.release(failure, release);
        MinecraftModels.throwFailure(failure);
    }

    private final class McTextureCache implements ReTextureCache {
        private int[] imagePixels = new int[0];

        @Override
        public ReTextureHandle getTexture(BufferedImage image) {
            long revision = ResourceManager.getInstance().imageRevision(image);
            CachedTexture existing = TEXTURE_CACHE.get(image);
            if (existing != null && existing.revision() == revision) return existing.handle();
            synchronized (TEXTURE_CACHE) {
                CachedTexture again = TEXTURE_CACHE.get(image);
                if (again != null && again.revision() == revision) return again.handle();
                if (again != null && again.image().getWidth() == image.getWidth() && again.image().getHeight() == image.getHeight()) {
                    writeNativeImage(image, again.image());
                    again.upload().run();
                    CachedTexture updated = new CachedTexture(again.handle(), again.image(), again.upload(), again.release(), revision);
                    TEXTURE_CACHE.put(image, updated);
                    return updated.handle();
                }
                int width = image.getWidth();
                int height = image.getHeight();
                NativeImage nativeImage = new NativeImage(width, height, true);
                writeNativeImage(image, nativeImage);
                TextureManager textureManager = Minecraft.getInstance().getTextureManager();
                String path = "img_" + ++nextTextureId;
                //#if MC >= 1.21.11 || MC >= 26.1
                Identifier id = Identifier.fromNamespaceAndPath("rematrix", path);
                //#endif
                //#if MC < 1.21.11 && MC >= 1.21.1
                //$$ ResourceLocation id = ResourceLocation.fromNamespaceAndPath("rematrix", path);
                //#endif
                //#if MC < 1.21.1
                //$$ ResourceLocation id = new ResourceLocation("rematrix", path);
                //#endif
                ReTextureHandle handle = new ReTextureHandle(id, width, height);
                //#if MC26_4 >= 3
                //$$ TextureResources texture;
                //$$ try {
                //$$     texture = TextureResources.from2dImage(() -> "rematrix", nativeImage);
                //$$ } catch (RuntimeException | Error failure) {
                //$$     MinecraftModels.release(failure, nativeImage::close);
                //$$     throw failure;
                //$$ }
                //$$ try {
                //#if MC26_4 >= 8
                //$$     textureManager.registerProvider(id, new ExternalTextureProvider(texture));
                //#else
                //$$     textureManager.register(id, texture);
                //#endif
                //$$ } catch (RuntimeException | Error failure) {
                //$$     MinecraftModels.release(failure, texture::close);
                //$$     MinecraftModels.release(failure, nativeImage::close);
                //$$     throw failure;
                //$$ }
                //$$ Runnable upload = () -> nativeImage.writeToGpuTexture(RenderSystem.getDevice().createCommandEncoder(), texture.texture());
                //#if MC26_4 >= 8
                //$$ Runnable release = () -> restoreAfter(() -> textureManager.release(id), () -> restoreAfter(texture::close, nativeImage::close));
                //#else
                //$$ Runnable release = () -> restoreAfter(() -> textureManager.release(id), nativeImage::close);
                //#endif
                //#else
                //#if MC >= 1.21.5 || MC >= 26.1
                DynamicTexture texture = new DynamicTexture(() -> "rematrix", nativeImage);
                //#else
                //$$ DynamicTexture texture = new DynamicTexture(nativeImage);
                //#endif
                textureManager.register(id, texture);
                Runnable upload = texture::upload;
                Runnable release = () -> textureManager.release(id);
                //#endif
                TEXTURE_CACHE.put(image, new CachedTexture(handle, nativeImage, upload, release, revision));
                if (again != null) RETIRED_TEXTURES.add(again.release());
                return handle;
            }
        }

        private void writeNativeImage(BufferedImage source, NativeImage destination) {
            int width = source.getWidth();
            int height = source.getHeight();
            int pixelCount = width * height;
            if (imagePixels.length < pixelCount) imagePixels = new int[pixelCount];
            source.getRGB(0, 0, width, height, imagePixels, 0, width);
            for (int y = 0; y < height; y++) {
                for (int x = 0; x < width; x++) {
                    int argb = imagePixels[y * width + x];
                    int abgr = (argb & 0xFF00FF00) | ((argb & 0x00FF0000) >> 16) | ((argb & 0x000000FF) << 16);
                    //#if MC >= 1.21.5 || MC >= 26.1
                    destination.setPixelABGR(x, y, abgr);
                    //#endif
                    //#if MC >= 1.21.4 && MC < 1.21.5
                    //$$ destination.setPixel(x, y, argb);
                    //#endif
                    //#if MC < 1.21.4
                    //$$ destination.setPixelRGBA(x, y, abgr);
                    //#endif
                }
            }
        }

        @Override
        public void clear() {
            retireTextures();
        }
    }

    private final class McTextBridge implements ReTextBridge {
        @Override
        public int getWidth(String text) {
            return Minecraft.getInstance().font.width(text);
        }

        @Override
        public int getWidth(String text, Object font) {
            //#if MC >= 1.21.11 || MC >= 26.1
            if (font instanceof Identifier rl) {
            //#endif
            //#if MC < 1.21.11 && MC < 26.1
            //$$ if (font instanceof ResourceLocation rl) {
            //#endif
                MutableComponent component = Component.literal(text);
                //#if MC >= 1.21.9 || MC >= 26.1
                component.setStyle(Style.EMPTY.withFont(new FontDescription.Resource(rl)));
                //#endif
                //#if MC < 1.21.9 && MC < 26.1
                //$$ component.setStyle(Style.EMPTY.withFont(rl));
                //#endif
                return Minecraft.getInstance().font.width(component);
            }
            return getWidth(text);
        }

        @Override
        public String trimToWidth(String text, int maxWidth) {
            int textWidth = getWidth(text);
            if (textWidth <= maxWidth) {
                return text;
            }
            StringBuilder trimmed = new StringBuilder();
            for (char c : text.toCharArray()) {
                trimmed.append(c);
                if (getWidth(trimmed.toString()) > maxWidth) {
                    trimmed.deleteCharAt(trimmed.length() - 1);
                    break;
                }
            }
            return trimmed.toString();
        }
    }

    @Override
    public void drawCursorOverlay(Runnable draw) {
        //#if MC >= 1.21.6 || MC >= 26.1
        Matrix3x2f saved = new Matrix3x2f(graphics.pose());
        //#endif
        //#if MC < 1.21.6 && MC < 26.1
        //$$ Matrix4f saved = new Matrix4f(graphics.pose().last().pose());
        //$$ Matrix3f savedNormal = new Matrix3f(graphics.pose().last().normal());
        //#endif
        ClipEntry captured = ((McScissorStack) scissors).clip;
        Runnable overlay = () -> {
            McMatrixStack matrixStack = (McMatrixStack) matrices;
            McScissorStack scissorStack = (McScissorStack) scissors;
            int matrixDepth = matrixStack.depth;
            int scissorDepth = scissorStack.stateStack.size();
            matrices.push();
            scissors.pushState();
            restoreAfter(() -> {
                //#if MC >= 1.21.6 || MC >= 26.1
                graphics.pose().set(saved);
                //#endif
                //#if MC < 1.21.6 && MC < 26.1
                //$$ graphics.pose().last().pose().set(saved);
                //$$ graphics.pose().last().normal().set(savedNormal);
                //#endif
                scissorStack.restore(captured);
                beginLayer();
                draw.run();
            }, () -> restoreAfter(() -> {
                while (scissorStack.stateStack.size() > scissorDepth) scissors.popState();
            }, () -> {
                if (matrixStack.depth < matrixDepth) throw new IllegalStateException("Cursor Pose Stack Was Lost");
                while (matrixStack.depth > matrixDepth) matrices.pop();
            }));
        };
        if (!ScreenManager.getInstance().deferCursorOverlay(overlay)) overlay.run();
    }

    private void drawTooltipOnTop(Runnable draw) {
        beginLayer();
        draw.run();
    }

    private void disableNativeScissor() {
        //#if MC >= 1.20.1
        graphics.disableScissor();
        //#endif
    }

    public boolean beginLayer() {
        //#if MC >= 1.21.6 || MC >= 26.1
        graphics.nextStratum();
        return true;
        //#elseif MC >= 1.20.1 && MC < 1.21.5
        //$$ graphics.flush();
        //$$ MinecraftLegacyState.beginLayer();
        //$$ return true;
        //#elseif MC >= 1.21.5
        //$$ graphics.flush();
        //$$ var depth = Minecraft.getInstance().getMainRenderTarget().getDepthTexture();
        //$$ if (depth != null) RenderSystem.getDevice().createCommandEncoder().clearDepthTexture(depth, 1);
        //$$ return true;
        //#else
        //$$ return false;
        //#endif
    }

    public void advanceRenderLayer() {
        if (!beginLayer()) matrices.translate(0, 0, 1000.0f);
    }

    private boolean applyScissor(float[] scissor) {
        //#if MC >= 1.20.1
        double x1 = alignedScissorEdge(scissor[0] * (double) scissorScale);
        double y1 = alignedScissorEdge(scissor[1] * (double) scissorScale);
        double x2 = alignedScissorEdge((scissor[0] + scissor[2]) * (double) scissorScale);
        double y2 = alignedScissorEdge((scissor[1] + scissor[3]) * (double) scissorScale);
        int ix = (int) Math.floor(x1);
        int iy = (int) Math.floor(y1);
        int iw = Math.max(0, (int) Math.ceil(x2) - ix);
        int ih = Math.max(0, (int) Math.ceil(y2) - iy);
        //#if MC >= 1.21.6 || MC >= 26.1
        var pose = graphics.pose();
        matrices.push();
        restoreAfter(() -> {
            pose.identity();
            graphics.enableScissor(ix, iy, ix + iw, iy + ih);
        }, matrices::pop);
        //#endif
        //#if MC < 1.21.6 && MC < 26.1
        //$$ var pose = graphics.pose();
        //$$ pose.pushPose();
        //$$ restoreAfter(() -> {
        //$$     pose.last().pose().identity();
        //$$     graphics.enableScissor(ix, iy, ix + iw, iy + ih);
        //$$ }, pose::popPose);
        //#endif
        return true;
        //#endif
        //#if MC < 1.20.1
        //$$ return false;
        //#endif
    }

    private static double alignedScissorEdge(double value) {
        double whole = Math.rint(value);
        return Math.abs(value - whole) <= Math.ulp((float) value) * 2d ? whole : value;
    }

    //#if MC < 1.20.1
    //$$ private void applyScissor(int x, int y, int width, int height) {
    //$$     int windowHeight = Minecraft.getInstance().getWindow().getHeight();
    //$$     int scaledX = (int) (x * scissorScale);
    //$$     int scaledY = (int) (y * scissorScale);
    //$$     int scaledWidth = (int) (width * scissorScale);
    //$$     int scaledHeight = (int) (height * scissorScale);
    //$$     RenderSystem.enableScissor(scaledX, windowHeight - (scaledY + scaledHeight), scaledWidth, scaledHeight);
    //$$ }
    //#endif
}
