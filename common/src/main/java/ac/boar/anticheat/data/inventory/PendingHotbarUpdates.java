package ac.boar.anticheat.data.inventory;

import ac.boar.anticheat.ack.Acknowledgment;
import ac.boar.anticheat.ack.types.InventoryContentAck;
import ac.boar.anticheat.ack.types.InventorySlotAck;
import ac.boar.anticheat.ack.types.InventorySnapshotAck;
import ac.boar.anticheat.ack.types.ItemStackResponseAck;
import org.cloudburstmc.protocol.bedrock.data.inventory.ContainerId;
import org.cloudburstmc.protocol.bedrock.packet.InventoryContentPacket;
import org.cloudburstmc.protocol.bedrock.packet.InventorySlotPacket;
import org.cloudburstmc.protocol.bedrock.packet.ItemStackResponsePacket;

import java.util.ArrayList;
import java.util.Arrays;

public final class PendingHotbarUpdates {
    private static final int HOTBAR_SIZE = 9;

    // Track the latest S->C `InventorySlotPacket`/`InventoryContentPacket` that updated each hotbar slot.
    // The client can report using that item stack in an `InventoryTransactionPacket` before Boar receives the batch's `NetworkStackLatencyPacket` response.
    private final InventorySnapshotAck[] pendingBySlot = new InventorySnapshotAck[HOTBAR_SIZE];

    // `InventorySlotPacket` and `InventoryContentPacket` can replace the stack in the selected hotbar slot.
    // `ItemStackResponsePacket` can update the item stack's count/network ID/clear the slot.
    // -> These are all updates that can be sent between successive C->S `PlayerAuthInputPacket`s, so use a shared counter to preserve their relative order
    private long nextSendOrder;

    private static boolean isHotbarSlot(final int slot) {
        return (slot >= 0) && (slot < HOTBAR_SIZE);
    }

    public InventorySnapshotAck latest(final int slot) {
        return this.pendingBySlot[slot];
    }

    private long takeNextSendOrder() {
        return this.nextSendOrder++;
    }

    public InventorySlotAck record(final InventorySlotPacket packet) {
        final var ack = new InventorySlotAck(
            packet.getContainerId(),
            packet.getSlot(),
            packet.getItem(),
            packet.getStorageItem(),
            this.takeNextSendOrder());

        if ((ack.containerId() == ContainerId.INVENTORY) && isHotbarSlot(ack.slot())) {
            this.pendingBySlot[ack.slot()] = ack;
        }

        return ack;
    }

    public InventoryContentAck record(final InventoryContentPacket packet) {
        final var ack = new InventoryContentAck(
            packet.getContainerId(),
            packet.getContents(),
            packet.getStorageItem(),
            this.takeNextSendOrder());

        if (ack.containerId() == ContainerId.INVENTORY) {
            Arrays.fill(this.pendingBySlot, 0, Math.min(ack.contents().size(), HOTBAR_SIZE), ack);
        }

        return ack;
    }

    public ItemStackResponseAck record(final ItemStackResponsePacket packet) {
        return new ItemStackResponseAck(new ArrayList<>(packet.getEntries()), this.takeNextSendOrder());
    }

    public void acknowledge(final Acknowledgment update) {
        // Only clear slots that still point to this update, since a newer update may contain the same item stack
        for (int slot = 0; slot < this.pendingBySlot.length; slot++) {
            if (this.pendingBySlot[slot] == update) {
                this.pendingBySlot[slot] = null;
            }
        }
    }
}
