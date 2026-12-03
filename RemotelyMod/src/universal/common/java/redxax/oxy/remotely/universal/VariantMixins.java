package redxax.oxy.remotely.universal;

import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.MixinEnvironment;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

import java.util.List;
import java.util.Set;

abstract class VariantMixins implements IMixinConfigPlugin {
    abstract Variant variant();

    boolean client() {
        return MixinEnvironment.getCurrentEnvironment().getSide() == MixinEnvironment.Side.CLIENT;
    }

    @Override public final List<String> getMixins() {
        return client() ? variant().mixins() : List.of();
    }

    @Override public final void onLoad(String mixinPackage) { }
    @Override public final String getRefMapperConfig() { return null; }
    @Override public final boolean shouldApplyMixin(String targetClassName, String mixinClassName) { return true; }
    @Override public final void acceptTargets(Set<String> mine, Set<String> others) { }
    @Override public final void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo info) { }
    @Override public final void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo info) { }
}
