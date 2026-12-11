package ac.boar.anticheat.ack.types;

import org.cloudburstmc.protocol.bedrock.data.inventory.ItemData;

public interface InventorySnapshotAck extends InventoryUpdateAck {
    ItemData itemAt(int slot);
}
