package redxax.oxy.remotely.servercontroller.sunscreen;

import me.combimagnetron.shaded.packetevents.api.PacketEvents;
import me.combimagnetron.shaded.packetevents.api.event.PacketListenerAbstract;
import me.combimagnetron.shaded.packetevents.api.event.PacketListenerPriority;
import me.combimagnetron.shaded.packetevents.api.event.PacketReceiveEvent;
import me.combimagnetron.shaded.packetevents.api.event.PacketSendEvent;
import me.combimagnetron.shaded.packetevents.api.protocol.packettype.PacketType;
import me.combimagnetron.shaded.packetevents.api.protocol.player.InteractionHand;
import me.combimagnetron.shaded.packetevents.api.wrapper.play.client.WrapperPlayClientAnimation;
import me.combimagnetron.shaded.packetevents.api.wrapper.play.client.WrapperPlayClientAttack;
import me.combimagnetron.shaded.packetevents.api.wrapper.play.client.WrapperPlayClientPlayerBlockPlacement;
import me.combimagnetron.shaded.packetevents.api.wrapper.play.client.WrapperPlayClientInteractEntity;
import me.combimagnetron.shaded.packetevents.api.wrapper.play.client.WrapperPlayClientPlayerDigging;
import me.combimagnetron.shaded.packetevents.api.wrapper.play.client.WrapperPlayClientPlayerFlying;
import me.combimagnetron.shaded.packetevents.api.wrapper.play.client.WrapperPlayClientUseItem;

import java.util.UUID;
import java.util.function.Function;

final class MenuPackets extends PacketListenerAbstract implements AutoCloseable {
    private final Function<UUID, MenuInput> inputs;

    MenuPackets(Function<UUID, MenuInput> inputs) {
        super(PacketListenerPriority.LOWEST);
        this.inputs = inputs;
        PacketEvents.getAPI().getEventManager().registerListener(this);
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        UUID id = event.getUser().getUUID();
        if (id == null) return;
        MenuInput input = inputs.apply(id);
        if (input == null) return;
        var type = event.getPacketType();
        if (type == PacketType.Play.Client.CLIENT_TICK_END) {
            input.tickEnd();
        } else if (type == PacketType.Play.Client.PLAYER_ROTATION || type == PacketType.Play.Client.PLAYER_POSITION_AND_ROTATION) {
            var position = new WrapperPlayClientPlayerFlying(event).getLocation();
            input.rotate(position.getYaw(), position.getPitch());
        } else if (type == PacketType.Play.Client.PUNCH) {
            input.swing();
        } else if (type == PacketType.Play.Client.ANIMATION) {
            if (new WrapperPlayClientAnimation(event).getHand() == InteractionHand.MAIN_HAND) input.swing();
        } else if (type == PacketType.Play.Client.ATTACK) {
            if (new WrapperPlayClientAttack(event).getEntityId() == event.getUser().getEntityId()) input.swing();
        } else if (type == PacketType.Play.Client.INTERACT_ENTITY) {
            var interaction = new WrapperPlayClientInteractEntity(event);
            if (interaction.getEntityId() == event.getUser().getEntityId()
                    && interaction.getAction() == WrapperPlayClientInteractEntity.InteractAction.ATTACK) input.swing();
        } else if (type == PacketType.Play.Client.USE_ITEM) {
            var use = new WrapperPlayClientUseItem(event);
            if (use.getHand() == InteractionHand.MAIN_HAND) {
                input.rotate(use.getYaw(), use.getPitch());
                input.use();
            }
        } else if (type == PacketType.Play.Client.PLAYER_BLOCK_PLACEMENT) {
            if (new WrapperPlayClientPlayerBlockPlacement(event).getHand() == InteractionHand.MAIN_HAND) input.use();
        } else if (type == PacketType.Play.Client.PICK_ITEM_FROM_BLOCK || type == PacketType.Play.Client.PICK_ITEM_FROM_ENTITY) {
            input.pick();
            event.setCancelled(true);
        } else if (type == PacketType.Play.Client.PLAYER_DIGGING) {
            var digging = new WrapperPlayClientPlayerDigging(event);
            switch (digging.getAction()) {
                case START_DIGGING -> { input.primary(true, digging.getBlockPosition()); return; }
                case CANCELLED_DIGGING -> { input.primary(false, digging.getBlockPosition()); return; }
                case FINISHED_DIGGING -> { input.primary(false, null); return; }
                case DROP_ITEM, DROP_ITEM_STACK -> input.erase();
                case SWAP_ITEM_WITH_OFFHAND -> input.edit();
                default -> { return; }
            }
            event.setCancelled(true);
        }
    }

    @Override
    public void onPacketSend(PacketSendEvent event) {
        var type = event.getPacketType();
        if (type != PacketType.Play.Server.SET_PLAYER_INVENTORY && type != PacketType.Play.Server.SET_SLOT && type != PacketType.Play.Server.WINDOW_ITEMS) return;
        UUID id = event.getUser().getUUID();
        if (id != null && inputs.apply(id) != null) MenuHotbar.keep(event);
    }

    @Override
    public void close() {
        PacketEvents.getAPI().getEventManager().unregisterListener(this);
    }
}
