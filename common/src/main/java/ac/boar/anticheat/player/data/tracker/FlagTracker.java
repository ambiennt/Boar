package ac.boar.anticheat.player.data.tracker;

import ac.boar.anticheat.Boar;
import ac.boar.anticheat.data.ItemUseTracker;
import ac.boar.anticheat.player.BoarPlayer;
import lombok.Getter;
import org.cloudburstmc.protocol.bedrock.data.entity.EntityFlag;
import org.cloudburstmc.protocol.bedrock.data.inventory.ItemData;

import java.util.EnumSet;
import java.util.Set;

public final class FlagTracker {
    private final Set<EntityFlag> flags = EnumSet.noneOf(EntityFlag.class);
    @Getter
    private boolean flying, wasFlying;
    public void flying(boolean flying) {
        this.flying = this.wasFlying = flying;
    }
    public void setFlying(boolean flying) {
        // Keep it until the end of the tick. The server can send abilities twice in a row (CubeTap does on a gamemode
        // change), and the second one must not wipe the "was flying" from the first.
        this.wasFlying |= this.flying;
        this.flying = flying;
    }

    public void tickFlying() {
        this.wasFlying = this.flying;
    }

    public void clear() {
        this.flags.clear();
    }

    public void set(final BoarPlayer player, final Set<EntityFlag> flags, final long sentTick) {
        this.set(player, flags, sentTick, true);
    }

    public void set(final BoarPlayer player, final Set<EntityFlag> flags, final long sentTick, boolean server) {
        boolean swimming = this.has(EntityFlag.SWIMMING);
        boolean sprinting = this.has(EntityFlag.SPRINTING);
        boolean wasUsingFlag = this.has(EntityFlag.USING_ITEM);

        this.clear();
        this.flags.addAll(flags);

        // Don't use the server state for swimming since it'll cause desync and we want to handle it on PlayerAuthInput
        if (server) {
            this.set(EntityFlag.SWIMMING, swimming);

            // The server's sprint wins for this tick, like on the client. Remember if it stopped a sprint the client started itself: the client will turn it back on silently (see processInputData).
            if (sprinting && !this.has(EntityFlag.SPRINTING) && player.clientSprintIntent) {
                player.serverClearedSprint = true;
                player.serverClearedSprintTick = player.tick;
                Boar.debug(player.getSession().name() + ": [sprint-debug] tick=" + player.tick + " server metadata stopped the client's sprint, expecting a silent re-sprint", ac.boar.anticheat.Boar.DebugMessage.INFO);
            } else if (this.has(EntityFlag.SPRINTING)) {
                player.serverClearedSprint = false;
            }
        }

//        System.out.println("Metadata using: " + flags.contains(EntityFlag.USING_ITEM));
        final ItemUseTracker itemUse = player.getItemUseTracker();
        boolean oldUsingItem = (itemUse.getUsedItem() != ItemData.AIR) || wasUsingFlag;

        // The server can clear `EntityFlag.USING_ITEM` for one use and set it again for the next.
        // If Boar already saw the new start, acking the earlier stop shouldnt interrupt the use the client just started.
        final boolean supersededStop = server && !this.has(EntityFlag.USING_ITEM) && itemUse.hasPendingUseConfirmation();

        if (itemUse.isUseFromTransaction() && ((player.lastItemUseStateChangeTick >= sentTick) || supersededStop)) {
            this.set(EntityFlag.USING_ITEM, wasUsingFlag);
            return;
        }

        // Don't update this directly, if player actually start using item they will let us know next tick. If the player has already start using, then nothing changed.
        if (this.has(EntityFlag.USING_ITEM)) {
//            System.out.println("Wait for next tick: " + oldUsingItem);
            this.set(EntityFlag.USING_ITEM, oldUsingItem);
            // An acknowledgment sent before the client released this use must not trigger a second release.
            if (!oldUsingItem && itemUse.canUseItems() && (sentTick >= itemUse.getLastReleaseTransactionTick())) {
                itemUse.setDirtyUsing(ItemUseTracker.DirtyUsing.METADATA);
//                System.out.println("Dirty using metadata!");
            }
        } else if (itemUse.getDirtyUsing() == ItemUseTracker.DirtyUsing.INVENTORY_TRANSACTION) {
            this.set(EntityFlag.USING_ITEM, oldUsingItem);
        } else {
            // If the player send an inventory transaction packet then receive metadata update set using item to false right before next tick, then the
            // START_USING_ITEM should be ignored (bedrock is weird).
            itemUse.setDirtyUsing(ItemUseTracker.DirtyUsing.NONE);
        }
    }

    public void set(final EntityFlag flag, boolean value) {
        if (value) {
            this.flags.add(flag);
        } else {
            this.flags.remove(flag);
        }
    }

    public boolean has(final EntityFlag flag) {
        return flags.contains(flag);
    }

    public EnumSet<EntityFlag> cloneFlags() {
        final EnumSet<EntityFlag> flags = EnumSet.noneOf(EntityFlag.class);
        flags.addAll(this.flags);

        return flags;
    }

    public void restoreFlags(final Set<EntityFlag> flags) {
        this.flags.clear();
        this.flags.addAll(flags);
    }
}
