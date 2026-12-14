package redxax.oxy.remotely.rematrix.mc;

import net.minecraft.client.Minecraft;
import redxax.oxy.remotely.rematrix.ModelView;
import redxax.oxy.remotely.rematrix.ReContext.ModelStatus;
import redxax.oxy.remotely.rematrix.mc.MinecraftModelBackend.Submission;
import redxax.restudio.Remodel.api.ModelDraw;
import redxax.restudio.Remodel.graphics.CaptureException;
import redxax.restudio.Remodel.graphics.CapturedGraphics;
import redxax.restudio.Remodel.graphics.GL11;
import redxax.restudio.Remodel.graphics.ModelImage;
import redxax.restudio.Remodel.graphics.ModelViewport;
import redxax.restudio.Remodel.graphics.RenderPending;
import redxax.restudio.Remodel.graphics.RenderPlatform;
import redxax.restudio.Remodel.minecraft.MinecraftAssetReference;
import redxax.restudio.Remodel.minecraft.MinecraftRenderAccess;
import redxax.restudio.Remodel.minecraft.MinecraftRenderEntity;
import redxax.restudio.Remodel.minecraft.MinecraftRenderItem;
import redxax.restudio.Remodel.minecraft.MinecraftRenderer;
import redxax.restudio.Remodel.minecraft.MinecraftScene;
import redxax.restudio.Remodel.minecraft.RenderAvailability;
import restudio.rescreen.game.MinecraftRenderScope;
import restudio.rescreen.platform.ClipRect;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.util.Identifier;
import restudio.rescreen.util.ResourceManager;

import java.nio.FloatBuffer;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.Set;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

public final class MinecraftModels {
    private static final int OWNER_LIMIT = 16;
    private static final int ADMISSION_LIMIT = 512;
    private static final int FRAME_LIMIT = 64;
    private static final CaptureException OWNER_CAPACITY = new CaptureException(CaptureException.Reason.CAPACITY, "Too Many Active Model Asset Scopes");
    private static final Map<MinecraftRenderScope, Owner> owners = new IdentityHashMap<>();
    private static final Map<Submission, Admission> submissions = new IdentityHashMap<>();
    private static final Set<Owner> retired = Collections.newSetFromMap(new IdentityHashMap<>());
    private static MinecraftModelBackend backend;
    private static Object resources;
    private static Object world;
    private static long generation;
    private static long worldGeneration;
    private static long nextRevision;
    private static boolean submitted;
    private static final ThreadLocal<Owner> active = new ThreadLocal<>();

    private MinecraftModels() {}

    public static <T extends ModelDraw> PreparedModel<T> prepare(Supplier<T> factory) { return new PreparedModel<>(factory); }

    public static final class PreparedModel<T extends ModelDraw> implements ModelDraw {
        private final Supplier<T> factory;
        private final Set<Owner> residents = Collections.newSetFromMap(new IdentityHashMap<>());
        private boolean closed;
        private PreparedModel(Supplier<T> factory) { this.factory = Objects.requireNonNull(factory); }
        @SuppressWarnings("unchecked")
        public T get() {
            if (closed) throw new IllegalStateException("Prepared Model Is Closed");
            Owner owner = active.get();
            if (owner == null || RenderPlatform.graphics() != owner.capture) throw new IllegalStateException("Prepared Model Is Only Available During Model Drawing");
            ModelDraw model = owner.models.get(this);
            if (model == null) {
                if (owner.models.size() >= ADMISSION_LIMIT) owner.forget(owner.models.keySet().iterator().next());
                if (!owner.preparing.add(this)) throw new IllegalStateException("Model Factory Is Recursive");
                try {
                    model = Objects.requireNonNull(factory.get());
                    owner.models.put(this, model);
                    residents.add(owner);
                } finally { owner.preparing.remove(this); }
            }
            return (T) model;
        }
        @Override public void render() { get().render(); }
        @Override public void close() {
            if (closed) return;
            closed = true;
            Throwable failure = null;
            for (Owner owner : List.copyOf(residents)) failure = release(failure, () -> owner.forget(this));
            residents.clear();
            throwFailure(failure);
        }
    }

    record Result(ModelStatus status, Admission admission, RuntimeException failure) {
        boolean fallback() {
            return status == ModelStatus.UNSUPPORTED || status == ModelStatus.UNAVAILABLE
                    && failure instanceof CaptureException capture && capture.reason() == CaptureException.Reason.CAPACITY;
        }
    }
    private record Stamp(long owner, long world, long backend, long readiness, Object player, Object camera) {}
    private record Target(Object identity, int kind, int hash) {
        Target(Object identity, int kind) { this(identity, kind, 31 * kind + identity.hashCode()); }
        @Override public int hashCode() { return hash; }
    }
    private record EntityIdentity(String id, String name, String texture, Object skin, boolean slim, boolean baby, Map<String, Object> tag, long skinRevision, int hash) {
        EntityIdentity(MinecraftRenderEntity entity, long skinRevision) {
            this(entity.id(), entity.name(), entity.texture(), entity.skin(), entity.slim(), entity.baby(), entity.tag(), skinRevision,
                    Objects.hash(entity.id(), entity.name(), entity.texture(), entity.skin(), entity.slim(), entity.baby(), entity.tag(), skinRevision));
        }
        @Override public int hashCode() { return hash; }
    }
    private record ObjectIdentity(Object value) {
        @Override public int hashCode() { return System.identityHashCode(value); }
        @Override public boolean equals(Object other) { return other instanceof ObjectIdentity identity && identity.value == value; }
    }
    private record Failure(Stamp stamp, ModelStatus status, RuntimeException cause) {}
    private record Fallback(Stamp stamp, ModelStatus status, RuntimeException cause) {}
    private record Admission(Owner owner, Target target, Stamp stamp) {}
    private record Skin(String name, ModelImage image, MinecraftRenderEntity entity) {}

    static Result item(RematrixContext context, MinecraftRenderItem item, int x, int y, int z, float scale, float rotationX, float rotationY, boolean preview) {
        Owner owner = owner();
        if (owner == null) return new Result(ModelStatus.UNAVAILABLE, null, OWNER_CAPACITY);
        Admission admission = owner.itemAdmission(item, preview ? 2 : 1);
        int width = preview ? Math.max(48, (int) Math.ceil(48 * Math.max(1, scale))) : 32;
        int padding = (width - 16) / 2;
        return capture(context, admission, x - padding, y - padding, z, width, width, context.modelScale(), () -> {
            RenderAvailability availability = preview ? owner.renderer.items().availability(item, "fixed") : owner.renderer.availability(item);
            if (availability != RenderAvailability.READY) return availability;
            if (preview) owner.renderer.items().drawItemPreview(item, padding, padding, 0, scale, rotationX, rotationY);
            else owner.renderer.items().drawItem(item, padding, padding, 0);
            return RenderAvailability.READY;
        });
    }

    static Result scene(RematrixContext context, MinecraftScene scene, int x, int y, int width, int height) {
        Owner owner = owner();
        if (owner == null) return new Result(ModelStatus.UNAVAILABLE, null, OWNER_CAPACITY);
        Admission admission = owner.admission(new ObjectIdentity(scene), 5);
        return capture(context, admission, x, y, 0, width, height, context.modelScale(), () -> {
            owner.renderer.entities().drawScene(scene, 0, 0, width, height);
            return RenderAvailability.READY;
        }, context.modelClip());
    }

    static Result entity(RematrixContext context, MinecraftRenderEntity entity, int x, int y, int z, int size, float yaw, float pitch,
                         boolean paused, boolean mouse, float mouseX, float mouseY) {
        Owner owner = owner();
        if (owner == null) return new Result(ModelStatus.UNAVAILABLE, null, OWNER_CAPACITY);
        Admission admission = owner.admission(owner.entityIdentity(entity), 3);
        int padding = Math.max(size * 2, 160);
        int width = size + padding * 2;
        return capture(context, admission, x - padding, y - padding, z, width, width, context.modelScale(), () -> {
            MinecraftRenderEntity selected = owner.skin(entity);
            if (selected == null) return RenderAvailability.UNSUPPORTED;
            RenderAvailability availability = owner.renderer.availability(selected);
            if (availability != RenderAvailability.READY) return availability;
            if (mouse && selected.isPlayer()) owner.renderer.entities().drawPlayerRelativeMousePreview(selected, padding, padding, 0, size, mouseX, mouseY, paused);
            else if (mouse) owner.renderer.entities().drawEntityRelativeMousePreview(selected, padding, padding, 0, size, mouseX, mouseY, paused);
            else owner.renderer.entities().drawEntityPreview(selected, padding, padding, 0, size, yaw, pitch, paused);
            return RenderAvailability.READY;
        }, context.modelClip());
    }

    static Result model(RematrixContext context, ModelView view) {
        Owner owner = owner();
        if (owner == null) return new Result(ModelStatus.UNAVAILABLE, null, OWNER_CAPACITY);
        ModelViewport viewport = view.viewport();
        Admission admission = owner.admission(new ObjectIdentity(view.model()), 4);
        float scale = viewport.scale();
        int width = Math.max(1, Math.round(viewport.width() / scale));
        int height = Math.max(1, Math.round(viewport.height() / scale));
        return capture(context, admission, view.x(), view.y(), view.z(), width, height, scale, () -> {
            view.model().render();
            return RenderAvailability.READY;
        });
    }

    private static Result capture(RematrixContext context, Admission admission, int x, int y, int z, int width, int height, float scale,
                                  Supplier<RenderAvailability> render) {
        return capture(context, admission, x, y, z, width, height, scale, render, null);
    }

    private static Result capture(RematrixContext context, Admission admission, int x, int y, int z, int width, int height, float scale,
                                  Supplier<RenderAvailability> render, ClipRect clip) {
        int left = clip == null ? 0 : (int) Math.max(0, Math.min(width, Math.floor(clip.left() - x)));
        int top = clip == null ? 0 : (int) Math.max(0, Math.min(height, Math.floor(clip.top() - y)));
        int right = clip == null ? width : (int) Math.max(0, Math.min(width, Math.ceil(clip.right() - x)));
        int bottom = clip == null ? height : (int) Math.max(0, Math.min(height, Math.ceil(clip.bottom() - y)));
        int croppedWidth = right - left, croppedHeight = bottom - top;
        if (croppedWidth <= 0 || croppedHeight <= 0) return new Result(ModelStatus.READY, admission, null);
        Owner owner = admission.owner();
        Failure blocked = owner.failures.get(admission.target());
        if (blocked != null && blocked.stamp().equals(admission.stamp())) return new Result(blocked.status(), admission, blocked.cause());
        Submission submission = null;
        Owner previous = active.get();
        try (RenderPlatform.Binding ignored = RenderPlatform.bind(owner.capture, owner.assets)) {
            active.set(owner);
            owner.capture.begin(new ModelViewport(Math.max(1, Math.round(croppedWidth * scale)), Math.max(1, Math.round(croppedHeight * scale)), scale, owner.revision, generation));
            projection(width, height);
            GL11.glViewport(-Math.round(left * scale), -Math.round((height - bottom) * scale), Math.max(1, Math.round(width * scale)), Math.max(1, Math.round(height * scale)));
            RenderAvailability availability = render.get();
            if (availability != RenderAvailability.READY) {
                owner.capture.abort();
                ModelStatus status = availability == RenderAvailability.PENDING ? ModelStatus.PENDING : ModelStatus.UNSUPPORTED;
                return new Result(status, admission, null);
            }
            submission = backend.prepare(owner.capture.finish());
            submissions.put(submission, admission);
            submitted = true;
            context.submitModel(backend, submission, x + left, y + top, z, croppedWidth, croppedHeight);
            return new Result(ModelStatus.READY, admission, null);
        } catch (RenderPending pending) {
            cleanup(pending, submission, owner.capture);
            return new Result(ModelStatus.PENDING, admission, null);
        } catch (CaptureException failure) {
            cleanup(failure, submission, owner.capture);
            if (failure.reason() == CaptureException.Reason.CAPACITY) return new Result(ModelStatus.UNAVAILABLE, admission, failure);
            if (failure.reason() != CaptureException.Reason.UNSUPPORTED) {
                owner.failure(admission.target(), new Failure(admission.stamp(), ModelStatus.BACKEND_DEFECT, failure));
                throw failure;
            }
            owner.failure(admission.target(), new Failure(admission.stamp(), ModelStatus.UNSUPPORTED, failure));
            return new Result(ModelStatus.UNSUPPORTED, admission, failure);
        } catch (RuntimeException failure) {
            cleanup(failure, submission, owner.capture);
            owner.failure(admission.target(), new Failure(admission.stamp(), ModelStatus.BACKEND_DEFECT, failure));
            throw failure;
        } catch (Error failure) {
            cleanup(failure, submission, owner.capture);
            throw failure;
        } finally {
            if (previous == null) active.remove();
            else active.set(previous);
        }
    }

    private static void projection(float width, float height) {
        GL11.glMatrixMode(GL11.GL_PROJECTION);
        GL11.glLoadIdentity();
        GL11.glMultMatrixf(FloatBuffer.wrap(new float[]{2 / width, 0, 0, 0, 0, -2 / height, 0, 0, 0, 0, -0.001f, 0, -1, 1, 0, 1}));
        GL11.glMatrixMode(GL11.GL_MODELVIEW);
        GL11.glLoadIdentity();
    }

    static ModelStatus fallback(Result result, Supplier<Boolean> draw) {
        if (!result.fallback()) return result.status();
        Admission admission = result.admission();
        Owner owner = admission == null ? null : admission.owner();
        Fallback previous = owner == null ? null : owner.fallbacks.get(admission.target());
        if (previous != null && previous.stamp().equals(admission.stamp())) return previous.status();
        try {
            return draw.get() ? ModelStatus.READY : ModelStatus.UNAVAILABLE;
        } catch (RenderPending pending) {
            return ModelStatus.PENDING;
        } catch (CaptureException failure) {
            if (failure.reason() == CaptureException.Reason.CAPACITY) return ModelStatus.UNAVAILABLE;
            ModelStatus status = failure.reason() == CaptureException.Reason.UNSUPPORTED ? ModelStatus.UNAVAILABLE : ModelStatus.BACKEND_DEFECT;
            if (owner != null) owner.fallback(admission.target(), new Fallback(admission.stamp(), status, failure));
            if (status == ModelStatus.UNAVAILABLE) return status;
            throw failure;
        } catch (RuntimeException failure) {
            if (owner != null) owner.fallback(admission.target(), new Fallback(admission.stamp(), ModelStatus.BACKEND_DEFECT, failure));
            throw failure;
        }
    }

    public static boolean failed(Submission submission, RuntimeException failure) {
        Admission admission = submissions.get(submission);
        if (admission == null || admission.owner().closed || !admission.stamp().equals(admission.owner().stamp())) return false;
        if (failure instanceof RenderPending) return false;
        if (failure instanceof CaptureException capture && capture.reason() == CaptureException.Reason.CAPACITY) return false;
        boolean unsupported = failure instanceof CaptureException capture && capture.reason() == CaptureException.Reason.UNSUPPORTED;
        admission.owner().failure(admission.target(), new Failure(admission.stamp(), unsupported ? ModelStatus.UNSUPPORTED : ModelStatus.BACKEND_DEFECT, failure));
        return unsupported;
    }

    static MinecraftRenderAccess access() {
        Owner owner = owner();
        if (owner == null) throw new CaptureException(CaptureException.Reason.CAPACITY, OWNER_CAPACITY.getMessage());
        return owner.assets;
    }

    static boolean nativeAssetsAllowed() {
        var screen = ScreenManager.getInstance().getRenderingScreen();
        MinecraftRenderScope scope = screen == null ? null : screen.minecraftRenderScope();
        return scope == null || !scope.active();
    }
    static long imageRevision(MinecraftRenderEntity entity) {
        return entity.skin() instanceof Identifier id ? ResourceManager.getInstance().imageRevision(id) : 0;
    }
    static BufferedImage skinImage(MinecraftRenderEntity entity) {
        Owner owner = owner();
        if (owner == null) throw new CaptureException(CaptureException.Reason.CAPACITY, OWNER_CAPACITY.getMessage());
        MinecraftRenderEntity selected = owner.skin(entity);
        if (selected == null) return null;
        if (selected.skin() != null) return owner.assets.nativeImage(selected.skin());
        if (selected.texture() == null) return null;
        try {
            var texture = MinecraftAssetReference.of(selected.texture());
            String path = texture.path();
            if (!path.startsWith("textures/")) path = "textures/" + path;
            if (!path.endsWith(".png")) path += ".png";
            byte[] bytes = owner.assets.readAsset(texture.namespace() + '/' + path);
            ModelImage image = owner.assets.decode(bytes);
            if (image == null) return null;
            return owner.assets.nativeImage(owner.assets.register(image));
        } catch (IOException unavailable) { return null; }
    }

    static Result nativeTarget(Object identity, int kind) {
        Owner owner = owner();
        if (owner == null) return new Result(ModelStatus.UNAVAILABLE, null, OWNER_CAPACITY);
        return new Result(ModelStatus.UNSUPPORTED, owner.admission(identity, kind), null);
    }

    private static Owner owner() {
        Minecraft minecraft = Minecraft.getInstance();
        if (backend == null) {
            backend = new MinecraftModelBackend();
            backend.invalidate(generation);
            resources = minecraft.getResourceManager();
        } else if (resources != minecraft.getResourceManager()) resourcesReloaded();
        if (world != minecraft.level) { world = minecraft.level; worldGeneration++; }
        var screen = ScreenManager.getInstance().getRenderingScreen();
        MinecraftRenderScope scope = screen == null ? null : screen.minecraftRenderScope();
        if (scope != null && !scope.active()) scope = null;
        Owner owner = owners.get(scope);
        if (owner == null) {
            if (owners.size() >= OWNER_LIMIT) {
                Iterator<Owner> iterator = owners.values().iterator();
                while (iterator.hasNext()) {
                    Owner candidate = iterator.next();
                    if (submissions.values().stream().anyMatch(admission -> admission.owner() == candidate)) continue;
                    iterator.remove(); candidate.close(); break;
                }
                if (owners.size() >= OWNER_LIMIT) return null;
            }
            owner = new Owner(scope);
            owners.put(scope, owner);
        }
        if (!owner.current()) {
            Owner previous = owner;
            owner = new Owner(scope);
            owners.put(scope, owner);
            retire(previous);
        }
        return owner;
    }

    private static void retire(Owner owner) {
        if (active.get() == owner || submissions.values().stream().anyMatch(admission -> admission.owner() == owner)) retired.add(owner);
        else owner.close();
    }

    static Throwable release(Throwable primary, Runnable action) {
        try { action.run(); }
        catch (RuntimeException | Error failure) {
            if (primary == null) return failure;
            if (primary != failure) primary.addSuppressed(failure);
        }
        return primary;
    }

    static void throwFailure(Throwable failure) {
        if (failure instanceof RuntimeException runtime) throw runtime;
        if (failure instanceof Error error) throw error;
    }

    private static void cleanup(Throwable primary, Submission submission, CapturedGraphics capture) {
        int suppressed = primary.getSuppressed().length;
        if (submission != null) release(primary, submission::close);
        release(primary, capture::abort);
        if (primary.getSuppressed().length != suppressed) throwFailure(primary);
    }

    static void consumed(Submission submission) {
        try { submission.close(); }
        finally { submissions.remove(submission); }
    }

    public static void endGuiFrame() {
        //#if MC >= 1.21.6
        Throwable failure = release(null, MinecraftModels::endFrame);
        failure = release(failure, RematrixContext::endTextureFrame);
        throwFailure(failure);
        //#else
        //$$ RematrixContext.endTextureFrame();
        //#endif
    }

    public static void endFrame() {
        Throwable failure = null;
        if (backend != null && (submitted || !submissions.isEmpty())) failure = release(failure, backend::endFrame);
        for (Submission submission : List.copyOf(submissions.keySet())) failure = release(failure, submission::close);
        submissions.clear(); submitted = false;
        List<Owner> finished = List.copyOf(retired);
        retired.clear();
        for (Owner owner : finished) failure = release(failure, owner::close);
        Iterator<Map.Entry<MinecraftRenderScope, Owner>> iterator = owners.entrySet().iterator();
        while (iterator.hasNext()) {
            var entry = iterator.next();
            Owner owner = entry.getValue();
            if (entry.getKey() != null && !entry.getKey().active()) {
                iterator.remove();
                failure = release(failure, owner::close);
            } else {
                failure = release(failure, () -> owner.renderer.entities().pruneTerrain());
            }
        }
        throwFailure(failure);
    }

    private static Throwable closeOwners(Throwable failure) {
        Set<Owner> closing = Collections.newSetFromMap(new IdentityHashMap<>());
        closing.addAll(owners.values()); closing.addAll(retired);
        owners.clear(); retired.clear();
        for (Owner owner : closing) failure = release(failure, owner::close);
        return failure;
    }

    public static void resourcesReloaded() {
        Throwable failure = release(null, MinecraftModels::endFrame);
        failure = closeOwners(failure);
        generation++;
        if (backend != null) failure = release(failure, () -> backend.resourceReload(generation));
        resources = Minecraft.getInstance().getResourceManager();
        failure = release(failure, RematrixContext::resourcesReloaded);
        throwFailure(failure);
    }

    public static void close() {
        Throwable failure = release(null, MinecraftModels::endFrame);
        failure = closeOwners(failure);
        MinecraftModelBackend closing = backend;
        backend = null; resources = null; world = null;
        generation++; worldGeneration++;
        if (closing != null) failure = release(failure, closing::close);
        failure = release(failure, RematrixContext::resourcesReloaded);
        failure = release(failure, RematrixContext::endTextureFrame);
        throwFailure(failure);
    }

    private static final class Owner implements AutoCloseable {
        private final MinecraftRenderScope scope;
        private final CapturedGraphics capture = new CapturedGraphics(new CapturedGraphics.Limits(16384, 4096, 1048576, 65536, FRAME_LIMIT, 268435456L));
        private final Map<Target, Failure> failures = new LinkedHashMap<>(64, 0.75f, true);
        private final Map<Target, Fallback> fallbacks = new LinkedHashMap<>(64, 0.75f, true);
        private final Map<MinecraftRenderEntity, EntityIdentity> identities = new IdentityHashMap<>();
        private final Map<MinecraftRenderEntity, Skin> skins = new IdentityHashMap<>();
        private final Map<MinecraftRenderItem, Target[]> itemIdentities = new IdentityHashMap<>();
        private final Map<PreparedModel<?>, ModelDraw> models = new LinkedHashMap<>(64, 0.75f, true);
        private final Set<PreparedModel<?>> preparing = Collections.newSetFromMap(new IdentityHashMap<>());
        private final MinecraftModelAssets assets;
        private final MinecraftRenderer renderer;
        private final long assetRevision;
        private final long revision;
        private boolean closed;

        Owner(MinecraftRenderScope scope) {
            this.scope = scope;
            assets = new MinecraftModelAssets(scope);
            assetRevision = assets.getRevision();
            revision = ++nextRevision;
            try (RenderPlatform.Binding ignored = RenderPlatform.bind(capture, assets)) {
                renderer = new MinecraftRenderer(assets, assets::resolve, assets);
            }
        }
        Stamp stamp() {
            Minecraft minecraft = Minecraft.getInstance();
            var dispatcher = minecraft.getEntityRenderDispatcher();
            return new Stamp(revision, worldGeneration, generation, backend.readinessStamp(), minecraft.player, dispatcher == null ? null : dispatcher.camera);
        }
        Admission admission(Object target, int kind) { return new Admission(this, new Target(target, kind), stamp()); }
        Admission itemAdmission(MinecraftRenderItem item, int kind) {
            Target[] targets = itemIdentities.get(item);
            if (targets == null) {
                if (itemIdentities.size() >= ADMISSION_LIMIT) itemIdentities.clear();
                targets = new Target[]{new Target(item, 1), new Target(item, 2)};
                itemIdentities.put(item, targets);
            }
            return new Admission(this, targets[kind - 1], stamp());
        }
        boolean current() { return assetRevision == assets.getRevision() && assets.imagesCurrent(); }
        void failure(Target target, Failure failure) {
            failures.put(target, failure);
            if (failures.size() > ADMISSION_LIMIT) failures.remove(failures.keySet().iterator().next());
        }
        void fallback(Target target, Fallback failure) {
            fallbacks.put(target, failure);
            if (fallbacks.size() > ADMISSION_LIMIT) fallbacks.remove(fallbacks.keySet().iterator().next());
        }
        EntityIdentity entityIdentity(MinecraftRenderEntity entity) {
            EntityIdentity cached = identities.get(entity);
            long skinRevision = entity.skin() instanceof Identifier id ? ResourceManager.getInstance().imageRevision(id) : 0;
            if (cached != null && cached.skinRevision() == skinRevision) return cached;
            EntityIdentity identity = new EntityIdentity(entity, skinRevision);
            if (identities.size() >= ADMISSION_LIMIT) identities.clear();
            identities.put(entity, identity);
            return identity;
        }
        MinecraftRenderEntity skin(MinecraftRenderEntity entity) {
            if (!entity.isPlayer() || entity.skin() != null || entity.texture() != null) return entity;
            Skin resident = skins.get(entity);
            if (resident == null) {
                String name = null;
                boolean custom = text(entity.tag().get("model")) != null || text(entity.tag().get("modelPath")) != null || text(entity.tag().get("bbmodel")) != null;
                if (!custom) {
                    if (entity.tag().get("skin") instanceof Map<?, ?> skin) name = text(skin.get("username"));
                    if (name == null) name = text(entity.tag().get("skin.username"));
                    if (name == null) name = text(entity.tag().get("skinUsername"));
                    if (name == null) name = text(entity.name());
                }
                resident = new Skin(name, null, name == null ? entity : null);
                if (skins.size() >= ADMISSION_LIMIT) skins.clear();
                skins.put(entity, resident);
            }
            if (resident.name() == null) return resident.entity();
            ModelImage image = assets.skin(resident.name());
            if (image == null) return null;
            if (resident.image() != image) {
                MinecraftRenderEntity selected = new MinecraftRenderEntity(entity.id(), entity.name(), entity.texture(), assets.register(image), entity.slim(), entity.baby(), entity.tag(), entity.animation(), entity.particles());
                resident = new Skin(resident.name(), image, selected);
                skins.put(entity, resident);
            }
            return resident.entity();
        }
        private static String text(Object value) { return value instanceof String string && !string.isBlank() ? string.trim() : null; }
        void forget(PreparedModel<?> handle) {
            ModelDraw model = models.remove(handle);
            handle.residents.remove(this);
            if (model == null) return;
            try (RenderPlatform.Binding ignored = RenderPlatform.bind(capture, assets)) { model.close(); }
        }
        void closeModels() {
            Throwable failure = null;
            for (PreparedModel<?> handle : List.copyOf(models.keySet())) failure = release(failure, () -> forget(handle));
            preparing.clear();
            throwFailure(failure);
        }
        Throwable disposeRenderers(Throwable failure) {
            try (RenderPlatform.Binding ignored = RenderPlatform.bind(capture, assets)) {
                failure = release(failure, this::closeModels);
                if (renderer != null) failure = release(failure, renderer::close);
            } catch (RuntimeException | Error bindingFailure) {
                if (failure == null) failure = bindingFailure;
                else if (failure != bindingFailure) failure.addSuppressed(bindingFailure);
            }
            return failure;
        }
        void clear() {
            failures.clear(); fallbacks.clear(); identities.clear(); skins.clear(); itemIdentities.clear();
        }
        @Override public void close() {
            if (closed) return;
            closed = true;
            Throwable failure = disposeRenderers(null);
            failure = release(failure, assets::close);
            failure = release(failure, capture::close);
            clear();
            throwFailure(failure);
        }
    }
}
