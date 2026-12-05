package redxax.oxy.remotely.servercontroller.sunscreen;

import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import me.combimagnetron.crayon.paper.PaperPackBridge;
import me.combimagnetron.shaded.packetevents.api.PacketEvents;
import me.combimagnetron.shaded.packetevents.api.event.PacketListenerAbstract;
import me.combimagnetron.shaded.packetevents.api.event.PacketListenerPriority;
import me.combimagnetron.shaded.packetevents.api.event.PacketReceiveEvent;
import me.combimagnetron.shaded.packetevents.api.event.PacketSendEvent;
import me.combimagnetron.shaded.packetevents.api.event.UserDisconnectEvent;
import me.combimagnetron.shaded.packetevents.api.protocol.packettype.PacketType;
import me.combimagnetron.shaded.packetevents.api.protocol.player.User;
import me.combimagnetron.shaded.packetevents.api.wrapper.play.client.WrapperPlayClientResourcePackStatus;
import me.combimagnetron.shaded.packetevents.api.wrapper.play.server.WrapperPlayServerResourcePackRemove;
import me.combimagnetron.shaded.packetevents.api.wrapper.play.server.WrapperPlayServerResourcePackSend;
import me.combimagnetron.sunscreen.compat.shader.PackEncoders;
import me.combimagnetron.sunscreen.compat.vanilla.StandalonePack;
import me.combimagnetron.sunscreen.pack.PackHost;
import net.kyori.adventure.resource.ResourcePackInfo;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerResourcePackStatusEvent;
import org.bukkit.event.player.PlayerResourcePackStatusEvent.Status;
import org.bukkit.plugin.java.JavaPlugin;

import java.net.URI;
import java.time.Duration;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;

final class CompanionPack extends PacketListenerAbstract implements Listener, AutoCloseable {
    private final JavaPlugin plugin;
    private final PackRelease release;
    private final Map<User, Stack> stacks = new ConcurrentHashMap<>();
    private volatile boolean closed;

    private CompanionPack(JavaPlugin plugin, URI origin) {
        super(PacketListenerPriority.MONITOR);
        this.plugin = plugin;
        release = new PackRelease(plugin, origin);
    }

    static CompanionPack attach(JavaPlugin plugin, URI origin) {
        CompanionPack packs = new CompanionPack(plugin, origin);
        PacketEvents.getAPI().getEventManager().registerListener(packs);
        try {
            plugin.getServer().getPluginManager().registerEvents(packs, plugin);
        } catch (RuntimeException | LinkageError failure) {
            packs.close();
            throw failure;
        }
        return packs;
    }

    void open(Player player, Runnable ready, Runnable unavailable) {
        if (closed) {
            unavailable.run();
            return;
        }
        User user = PacketEvents.getAPI().getPlayerManager().getUser(player);
        if (user == null) {
            player.sendMessage("Sunscreen Is Still Connecting Your Player");
            unavailable.run();
            return;
        }
        Stack stack = stacks.computeIfAbsent(user, ignored -> new Stack());
        if (stack.ready()) {
            ready.run();
            return;
        }
        stack.open = new Open(ready, unavailable);
        if (stack.waiting != null) return;
        stack.player = player;
        stack.resetFailure();
        ResourcePackInfo base = StandalonePack.hosted();
        if (base != null && !stack.offered(base.id())) {
            player.addResourcePack(base.id(), base.uri().toASCIIString(), HexFormat.of().parseHex(base.hash()), "Sunscreen Resource Pack", true);
        }
        CompletableFuture<URI> address = release.address();
        long deadline = System.nanoTime() + Duration.ofMinutes(2).toNanos();
        player.sendMessage("Loading The Remotely Menu Resources");
        stack.waiting = player.getScheduler().runAtFixedRate(plugin, task -> {
            if (closed || stacks.get(user) != stack || !player.isOnline()) {
                task.cancel();
                stack.finish(false);
                return;
            }
            String failure = stack.failure();
            try {
                if (failure == null && !stack.sent && address.isDone() && (address.isCompletedExceptionally() || stack.hasBase())) {
                    URI url = address.join();
                    stack.sent = true;
                    player.addResourcePack(release.id, url.toASCIIString(), release.sha1, "Remotely Menu Resources", false);
                }
            } catch (RuntimeException error) {
                plugin.getLogger().log(Level.WARNING, "The Remotely Resource Pack Is Unavailable", error);
                failure = "The Remotely Resource Pack Is Unavailable. Check The Server Log";
            }
            if (failure == null && System.nanoTime() - deadline >= 0) failure = stack.hasBase()
                    ? "The Remotely Resource Pack Did Not Finish Loading" : "The Sunscreen Resource Pack Did Not Finish Loading";
            if (failure == null && !stack.ready()) return;
            task.cancel();
            if (failure != null) {
                if (!stack.loaded(release.id)) stack.sent = false;
                player.sendMessage(failure);
            }
            stack.finish(failure == null);
        }, () -> {
            stacks.remove(user, stack);
            stack.finish(false);
        }, 1, 1);
        if (stack.waiting == null) stack.finish(false);
    }

    boolean ready(Player player) {
        if (closed) return false;
        User user = PacketEvents.getAPI().getPlayerManager().getUser(player);
        Stack stack = user == null ? null : stacks.get(user);
        return stack != null && stack.ready();
    }

    @Override
    public void onPacketSend(PacketSendEvent event) {
        if (closed || event.isCancelled()) return;
        var type = event.getPacketType();
        if (type == PacketType.Play.Server.RESOURCE_PACK_SEND || type == PacketType.Configuration.Server.RESOURCE_PACK_SEND) {
            var packet = new WrapperPlayServerResourcePackSend(event);
            if (packet.getPackId() != null) stacks.computeIfAbsent(event.getUser(), ignored -> new Stack()).offer(packet.getPackId(), packet.getHash());
        } else if (type == PacketType.Play.Server.RESOURCE_PACK_REMOVE || type == PacketType.Configuration.Server.RESOURCE_PACK_REMOVE) {
            Stack stack = stacks.get(event.getUser());
            if (stack != null) stack.remove(new WrapperPlayServerResourcePackRemove(event).getPackId());
        }
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (closed || event.isCancelled() || event.getPacketType() != PacketType.Configuration.Client.RESOURCE_PACK_STATUS) return;
        Stack stack = stacks.get(event.getUser());
        if (stack != null) {
            var packet = new WrapperPlayClientResourcePackStatus(event);
            stack.status(packet.getPackId(), Status.valueOf(packet.getResult().name()));
        }
    }

    @EventHandler
    public void onStatus(PlayerResourcePackStatusEvent event) {
        User user = PacketEvents.getAPI().getPlayerManager().getUser(event.getPlayer());
        if (!closed && user != null) stacks.computeIfAbsent(user, ignored -> new Stack()).status(event.getID(), event.getStatus());
    }

    @Override
    public void onUserDisconnect(UserDisconnectEvent event) {
        stacks.remove(event.getUser());
    }

    @Override
    public void close() {
        closed = true;
        HandlerList.unregisterAll(this);
        PacketEvents.getAPI().getEventManager().unregisterListener(this);
        for (Stack stack : stacks.values()) {
            if (stack.waiting != null) stack.waiting.cancel();
            if (stack.player != null && stack.player.isOnline()) stack.player.removeResourcePack(release.id);
        }
        stacks.clear();
    }

    private record Offer(String hash, Status status) { }
    private record Open(Runnable ready, Runnable unavailable) { }

    private final class Stack {
        private final Map<UUID, Offer> offers = new HashMap<>();
        private UUID base;
        private String error;
        private boolean confirmed;
        private volatile boolean sent;
        private volatile ScheduledTask waiting;
        private volatile Player player;
        private Open open;

        private void finish(boolean ready) {
            waiting = null;
            Open pending = open;
            open = null;
            if (pending != null) (ready ? pending.ready() : pending.unavailable()).run();
        }

        synchronized boolean loaded(UUID id) {
            Offer offer = offers.get(id);
            return offer != null && offer.status() == Status.SUCCESSFULLY_LOADED;
        }

        synchronized boolean ready() {
            if (confirmed && base == null && PackEncoders.registry().active(player.getUniqueId()) == null) confirmed = false;
            if (!confirmed) confirmed = loaded(release.id) && hasBase() && player != null && PackEncoders.registry().active(player.getUniqueId()) != null;
            return confirmed;
        }

        synchronized boolean hasBase() {
            if (base != null) return true;
            for (var entry : offers.entrySet()) {
                Offer offer = entry.getValue();
                if (offer.status() == Status.SUCCESSFULLY_LOADED && !release.id.equals(entry.getKey()) && (knownBase(entry.getKey())
                        || !offer.hash().isEmpty() && PackEncoders.registry().known(offer.hash()) != null)) {
                    base = entry.getKey();
                    return true;
                }
            }
            return player != null && !StandalonePack.shared() && StandalonePack.hosted() == null && PackEncoders.registry().active(player.getUniqueId()) != null;
        }

        private boolean knownBase(UUID id) {
            return PaperPackBridge.PACK_ID.equals(id) || PackHost.PACK_ID.equals(id);
        }

        synchronized boolean offered(UUID id) { return offers.containsKey(id); }
        synchronized String failure() { return error; }
        synchronized void resetFailure() { error = null; }

        synchronized void offer(UUID id, String hash) {
            offers.put(id, new Offer(hash == null ? "" : hash, null));
            if (id.equals(base) || knownBase(id) || !id.equals(release.id) && hash != null && PackEncoders.registry().known(hash) != null) {
                base = null;
                offers.remove(release.id);
                sent = false;
            }
            confirmed = false;
        }

        synchronized void remove(UUID id) {
            if (id == null) offers.clear();
            else offers.remove(id);
            if (id == null || id.equals(base)) base = null;
            if (id == null || release.id.equals(id)) sent = false;
            confirmed = false;
        }

        synchronized void status(UUID id, Status status) {
            if (id == null || !offered(id) && !knownBase(id) && !(release.id.equals(id) && sent)) return;
            if (status == Status.SUCCESSFULLY_LOADED || status == Status.ACCEPTED || status == Status.DOWNLOADED) {
                Offer previous = offers.get(id);
                offers.put(id, new Offer(previous == null ? "" : previous.hash(), status));
                if (id.equals(base) && status != Status.SUCCESSFULLY_LOADED) base = null;
                confirmed = false;
                return;
            }
            if (release.id.equals(id)) error = switch (status) {
                case DECLINED -> "Accept The Remotely Resource Pack To Open The Menu";
                case FAILED_RELOAD -> "Minecraft Could Not Apply The Remotely Resource Pack";
                default -> "Minecraft Could Not Load The Remotely Resource Pack";
            };
            else if (id.equals(base) || knownBase(id)) error = "Minecraft Could Not Load The Sunscreen Resource Pack";
            remove(id);
        }
    }
}
