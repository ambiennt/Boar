package ac.boar.anticheat.ack.types;

import org.cloudburstmc.protocol.bedrock.data.inventory.ItemData;

import java.util.List;

public record InventoryContentAck(int containerId, List<ItemData> contents, ItemData storageItem, long sendOrder) implements InventorySnapshotAck {
    @Override
    public ItemData itemAt(int slot) {
        return ((slot >= 0) && (slot < this.contents.size())) ? this.contents.get(slot) : null;
    }
}
