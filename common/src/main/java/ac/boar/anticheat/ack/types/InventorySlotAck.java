package ac.boar.anticheat.ack.types;

import org.cloudburstmc.protocol.bedrock.data.inventory.ItemData;

public record InventorySlotAck(int containerId, int slot, ItemData item, ItemData storageItem, long sendOrder) implements InventorySnapshotAck {
    @Override
    public ItemData itemAt(int slot) {
        return (slot == this.slot) ? this.item : null;
    }
}
