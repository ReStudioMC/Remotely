package redxax.oxy.remotely.servercontroller.sunscreen;

import me.combimagnetron.shaded.packetevents.api.event.PacketSendEvent;
import me.combimagnetron.shaded.packetevents.api.protocol.color.Color;
import me.combimagnetron.shaded.packetevents.api.protocol.component.ComponentTypes;
import me.combimagnetron.shaded.packetevents.api.protocol.component.builtin.item.ItemCustomModelData;
import me.combimagnetron.shaded.packetevents.api.protocol.component.builtin.item.ItemModel;
import me.combimagnetron.shaded.packetevents.api.protocol.component.builtin.item.ItemTooltipDisplay;
import me.combimagnetron.shaded.packetevents.api.protocol.item.ItemStack;
import me.combimagnetron.shaded.packetevents.api.protocol.item.type.ItemTypes;
import me.combimagnetron.shaded.packetevents.api.protocol.packettype.PacketType;
import me.combimagnetron.shaded.packetevents.api.resources.ResourceLocation;
import me.combimagnetron.shaded.packetevents.api.wrapper.play.server.WrapperPlayServerSetPlayerInventory;
import me.combimagnetron.shaded.packetevents.api.wrapper.play.server.WrapperPlayServerSetSlot;
import me.combimagnetron.shaded.packetevents.api.wrapper.play.server.WrapperPlayServerWindowItems;
import me.combimagnetron.sunscreen.user.SunscreenUser;
import net.kyori.adventure.text.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.IntStream;

final class MenuHotbar {
    private static final ItemModel INPUT = new ItemModel(new ResourceLocation("remotely", "runtime/input"));
    private static final List<ItemStack> SLOTS = IntStream.range(0, 9).mapToObj(slot -> ItemStack.builder().type(ItemTypes.PAPER)
            .component(ComponentTypes.ITEM_MODEL, INPUT)
            .component(ComponentTypes.CUSTOM_MODEL_DATA_LISTS, new ItemCustomModelData(List.of(), List.of(), List.of(), List.of(new Color(245, 200 + slot, 90))))
            .component(ComponentTypes.ITEM_NAME, Component.empty())
            .component(ComponentTypes.TOOLTIP_DISPLAY, new ItemTooltipDisplay(true, Set.of())).build()).toList();

    static void show(SunscreenUser<?> user) {
        for (int slot = 0; slot < SLOTS.size(); slot++) user.connection().send(new WrapperPlayServerSetPlayerInventory(slot, SLOTS.get(slot)));
    }

    static void keep(PacketSendEvent event) {
        var type = event.getPacketType();
        if (type == PacketType.Play.Server.SET_SLOT) {
            var packet = new WrapperPlayServerSetSlot(event);
            int slot = packet.getSlot() - 36;
            if (packet.getWindowId() != 0 || slot < 0 || slot >= SLOTS.size()) return;
            packet.setItem(SLOTS.get(slot));
        } else if (type == PacketType.Play.Server.SET_PLAYER_INVENTORY) {
            var packet = new WrapperPlayServerSetPlayerInventory(event);
            int slot = packet.getSlot();
            if (slot < 0 || slot >= SLOTS.size()) return;
            packet.setStack(SLOTS.get(slot));
        } else {
            var packet = new WrapperPlayServerWindowItems(event);
            if (packet.getWindowId() != 0 || packet.getItems().size() < 45) return;
            List<ItemStack> items = new ArrayList<>(packet.getItems());
            for (int slot = 0; slot < SLOTS.size(); slot++) items.set(36 + slot, SLOTS.get(slot));
            packet.setItems(items);
        }
        event.markForReEncode(true);
    }
}
