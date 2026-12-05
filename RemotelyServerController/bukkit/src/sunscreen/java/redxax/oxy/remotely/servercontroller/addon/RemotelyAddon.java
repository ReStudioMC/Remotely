package redxax.oxy.remotely.servercontroller.addon;

import me.combimagnetron.sunscreen.neo.addon.Addon;
import me.combimagnetron.sunscreen.neo.addon.AddonContext;
import me.combimagnetron.sunscreen.neo.addon.annotation.Depend;
import me.combimagnetron.sunscreen.neo.addon.annotation.SunscreenAddon;
import me.combimagnetron.sunscreen.neo.addon.definition.BlockDefinition;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.ServicePriority;
import redxax.oxy.remotely.servercontroller.bukkit.BukkitOwnerMenu;
import redxax.oxy.remotely.servercontroller.sunscreen.SunscreenMenu;

@SunscreenAddon(id = "remotely", name = "RemotelyLink", description = "Open Remotely For The Current Player", authors = "RedxAx")
@Depend("RemotelyLink")
public final class RemotelyAddon implements Addon {
    @Override
    public void enable(AddonContext context) {
        Plugin sunscreen = context.plugin();
        var services = sunscreen.getServer().getServicesManager();
        BukkitOwnerMenu.Factory factory = new SunscreenMenu.Factory();
        context.block(BlockDefinition.action(context.identifier("open")).name("Open Remotely").execute(call -> {
            var user = call.user();
            if (user == null && call.menu() != null) user = call.menu().user();
            if (user == null || !(user.platformSpecificPlayer() instanceof Player player)) return;
            player.getScheduler().run(sunscreen, ignored -> player.performCommand("remotelylink:remotely open"), null);
        }));
        services.register(BukkitOwnerMenu.Factory.class, factory, sunscreen, ServicePriority.Normal);
        context.disable(() -> services.unregister(BukkitOwnerMenu.Factory.class, factory));
    }
}
