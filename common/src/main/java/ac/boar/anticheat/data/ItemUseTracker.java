package ac.boar.anticheat.data;

import ac.boar.anticheat.Boar;
import ac.boar.anticheat.ack.Acknowledgment;
import ac.boar.anticheat.ack.types.InventorySnapshotAck;
import ac.boar.anticheat.ack.types.PlayerMetadataAck;
import ac.boar.anticheat.compensated.CompensatedInventory;
import ac.boar.anticheat.data.enchantment.Enchantment;
import ac.boar.anticheat.data.inventory.BoarItemStack;
import ac.boar.anticheat.data.inventory.ItemCache;
import ac.boar.anticheat.player.BoarPlayer;
import ac.boar.anticheat.util.StringUtil;
import ac.boar.mappings.item.Item;
import ac.boar.mappings.item.Items;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.Setter;
import org.cloudburstmc.nbt.NbtMap;
import org.cloudburstmc.protocol.bedrock.data.GameType;
import org.cloudburstmc.protocol.bedrock.data.entity.EntityFlag;
import org.cloudburstmc.protocol.bedrock.data.inventory.ItemData;

import java.util.Map;
import java.util.Set;

@RequiredArgsConstructor
@Getter
@Setter
public class ItemUseTracker {
    private static final long UNSET_TICK = -1L;
    private static final long NO_PREDICTED_CHARGE_END = Long.MAX_VALUE;

    private final BoarPlayer player;

    private ItemData usedItem = ItemData.AIR;
    private Item item;
    private DirtyUsing dirtyUsing = DirtyUsing.NONE;
    private boolean hasZeroHealth;
    private boolean useFromTransaction;
    private int useDuration;

    // Tick the current use started, or -1 if not using. Used to spot the "done eating" click.
    private long useStartTick = UNSET_TICK;
   
    private long useStartInputCount;
    private boolean wasUsing;

    // The client says whether it started another use in the `PlayerAuthInputPacket` following the consume click.
    private long pendingConsumeClickTick = UNSET_TICK;

    // Inventory updates the client reported seeing during this use.
    private InventorySnapshotAck pendingUsedStack;
    private ItemCache supersededHeldItem;
    private Acknowledgment pendingCrossbowUnload;

    // Accepted input count at the click if the held crossbow still needs server confirmation.
    private long unconfirmedCrossbowStartInputCount = UNSET_TICK;

    // The predicted last charging tick is `BoarPlayer#acceptedInputCount` at the click + the crossbow's charge duration.
    private long crossbowChargeEndInputCount = NO_PREDICTED_CHARGE_END;

    // Keep the ack for this use so a delayed ack from an earlier use can't confirm it.
    private PlayerMetadataAck pendingUseConfirmation;
    private ServerUseStart serverUseStart = ServerUseStart.ALLOW_REPEATED_FLAG;
    private boolean serverConfirmed;
    private long lastReleaseTransactionTick = UNSET_TICK;

    private enum ServerUseStart {
        ALLOW_REPEATED_FLAG,
        AWAITING_PREVIOUS_START,
        AWAITING_NEW_START,
        OBSERVED,
    }

    public enum DirtyUsing {
        METADATA,
        INVENTORY_TRANSACTION,
        NONE,
    }

    public boolean isUsingSpear() {
        if (this.item == null) {
            return false;
        }
        return this.item.is(Items.WOODEN_SPEAR) || this.item.is(Items.STONE_SPEAR) || this.item.is(Items.COPPER_SPEAR)
                || this.item.is(Items.IRON_SPEAR) || this.item.is(Items.GOLDEN_SPEAR) || this.item.is(Items.DIAMOND_SPEAR) || this.item.is(Items.NETHERITE_SPEAR);
    }

    public void preTick() {
        final boolean using = this.player.getFlagTracker().has(EntityFlag.USING_ITEM);
        if (using && !this.wasUsing) {
            this.useStartTick = this.player.tick;
            this.useStartInputCount = this.player.acceptedInputCount;
        } else if (!using) {
            this.useStartTick = UNSET_TICK;
        }
        this.wasUsing = using;

        if (!using) {
            return;
        }

        if (this.item != null && this.item.is(Items.TRIDENT)) {
            this.player.sinceTridentUse++;
        }
    }

    public void postTick() {
        if (!this.player.getFlagTracker().has(EntityFlag.USING_ITEM)) {
            if (this.usedItem != ItemData.AIR || this.item != null) {
                this.release();
            }

            return;
        }

        // A C->S `InventoryTransactionPacket` + `InventoryTransactionType.ITEM_USE` + `ItemUseAction.USE` can start item use while Boar's cache has an empty selected slot.
        // Wait for ack of S->C `InventorySlotPacket` or `InventoryContentPacket` showing empty selected slot before ending use on that basis.
        // An acked S->C `ItemStackResponsePacket` also confirms an empty slot if an `ItemStackResponseStatus.OK` entry reports a count of 0 for that slot.
        final ItemCache heldItem = this.player.compensatedInventory.inventoryContainer.getHeldItemCache();
        if (!heldItem.isEmpty() && (heldItem != this.supersededHeldItem)) {
            this.reconcileHeldItem(heldItem);
        }
    }

    public void onHeldItemAcknowledged(final ItemCache heldItem, final long sendOrder) {
        if ((this.pendingUsedStack != null) && (sendOrder < this.pendingUsedStack.sendOrder())) {
            // The click already matched a newer slot update, so `postTick` must skip this exact cache entry until its replaced.
            this.supersededHeldItem = heldItem;
            return;
        }

        this.supersededHeldItem = null;
        this.reconcileHeldItem(heldItem);
    }

    private void reconcileHeldItem(final ItemCache heldItem) {
        if (this.item == null) {
            return;
        }

        if (heldItem.isEmpty()) {
            this.release();
            return;
        }

        final ItemData data = heldItem.getData();
        if (!sameItemType(data, this.usedItem) || ((this.pendingCrossbowUnload == null)
            && this.item.is(Items.CROSSBOW)
            && hasChargedProjectile(data))) {
            this.release();
        } else if ((this.unconfirmedCrossbowStartInputCount != UNSET_TICK) && !matchesReportedStack(data, this.usedItem)) {
            // Discard the original charge start so a later `InventorySlotPacket` or `InventoryContentPacket` can't supply the replacement crossbow's charge duration for that use.
            this.unconfirmedCrossbowStartInputCount = UNSET_TICK;
        }
    }

    public void release() {
        this.pendingUsedStack = null;
        this.supersededHeldItem = null;
        this.pendingCrossbowUnload = null;
        this.unconfirmedCrossbowStartInputCount = UNSET_TICK;
        this.crossbowChargeEndInputCount = NO_PREDICTED_CHARGE_END;
        this.pendingConsumeClickTick = UNSET_TICK;
        this.useStartTick = UNSET_TICK;
        this.wasUsing = false;
        this.resetUseConfirmation(ServerUseStart.ALLOW_REPEATED_FLAG);

        this.useFromTransaction = false;
        this.player.lastItemUseStateChangeTick = this.player.tick;
        this.usedItem = ItemData.AIR;
        this.item = null;
        this.player.sinceTridentUse = 0;
        this.player.getFlagTracker().set(EntityFlag.USING_ITEM, false);
    }

    public boolean canUseItems() {
        return !this.player.dead && !this.hasZeroHealth;
    }

    public void onHealthUpdate(final float health) {
        final boolean zeroHealth = health <= 0;
        if (zeroHealth && !this.hasZeroHealth) {
            this.releaseAndClearDirtyState();
        }
        this.hasZeroHealth = zeroHealth;
    }

    public void resetForRespawn() {
        this.hasZeroHealth = false;
        this.releaseAndClearDirtyState();
    }

    public void releaseFromTransaction() {
        if (this.useFromTransaction) {
            this.lastReleaseTransactionTick = this.player.tick;
        }
        this.releaseAndClearDirtyState();
    }

    public void releaseAndClearDirtyState() {
        this.release();
        this.dirtyUsing = DirtyUsing.NONE;
    }

    public void use(final ItemData usedItem, Item item, boolean skip) {
        if (!canBeUsed(usedItem, item) && !skip) {
            return;
        }

        this.useFromTransaction = !skip || this.dirtyUsing == DirtyUsing.INVENTORY_TRANSACTION;
        this.player.lastItemUseStateChangeTick = this.player.tick;
        this.usedItem = usedItem;
        this.item = item;
        this.dirtyUsing = DirtyUsing.INVENTORY_TRANSACTION;

        player.sinceTridentUse = 0;
    }

    public boolean startFromTransaction(final ItemData usedItem, final Item item, final ItemData reportedItem) {
        if (!this.startUse(usedItem, item, reportedItem, this.latestHeldSlotUpdate())) {
            return false;
        }
        this.resetUseConfirmation(ServerUseStart.ALLOW_REPEATED_FLAG);
        return true;
    }

    private boolean startUse(final ItemData usedItem, final Item item, final ItemData reportedItem, final InventorySnapshotAck update) {
        this.pendingConsumeClickTick = UNSET_TICK;
        if (!this.canUseItems() || !canBeUsed(usedItem, item)) {
            return false;
        }

        if (this.isBlockedByFullHunger(usedItem)) {
            return false;
        }

        final InventorySnapshotAck matchedUpdate = this.matchingStackUpdate(update, reportedItem);
        long unconfirmedChargeStart = UNSET_TICK;
        long chargeEndInputCount = NO_PREDICTED_CHARGE_END;
        if (item.is(Items.CROSSBOW)) {
            final ItemData crossbow = this.resolveCrossbowForUse(reportedItem, update, matchedUpdate);
            if (hasChargedProjectile(crossbow)) {
                return false;
            }

            if (crossbow.isNull()) {
                unconfirmedChargeStart = this.player.acceptedInputCount;
            } else {
                chargeEndInputCount = predictCrossbowChargeEnd(crossbow, this.player.acceptedInputCount);
            }
        }

        this.pendingUsedStack = matchedUpdate;
        this.unconfirmedCrossbowStartInputCount = unconfirmedChargeStart;
        this.crossbowChargeEndInputCount = chargeEndInputCount;
        this.useStartTick = UNSET_TICK;
        this.wasUsing = false;
        this.use(usedItem, item, false);
        this.dirtyUsing = DirtyUsing.NONE;
        this.player.getFlagTracker().set(EntityFlag.USING_ITEM, true);
        return true;
    }

    private InventorySnapshotAck latestHeldSlotUpdate() {
        final var inventory = this.player.compensatedInventory;
        return inventory.pendingHotbarUpdates.latest(inventory.heldItemSlot);
    }

    private InventorySnapshotAck matchingStackUpdate(final InventorySnapshotAck update, final ItemData reportedItem) {
        if (update == null) {
            return null;
        }
        final ItemData sentItem = update.itemAt(this.player.compensatedInventory.heldItemSlot);
        return matchesReportedStack(sentItem, reportedItem) ? update : null;
    }

    private static boolean matchesReportedStack(final ItemData sentItem, final ItemData reportedItem) {
        if (isEmptyStack(sentItem) || isEmptyStack(reportedItem)) {
            return false;
        }

        // MCBE: `Player::normalTick` refreshes the in-use stack when only its count changes regardless of gamemode.
        return sameStackDataIgnoringCount(sentItem, reportedItem) && matchesReportedNetworkId(sentItem, reportedItem);
    }

    private static boolean isEmptyStack(final ItemData stack) {
        return (stack == null) || stack.isNull();
    }

    private static boolean sameItemType(final ItemData lhs, final ItemData rhs) {
        return lhs.equals(rhs, false, false, false);
    }

    private static boolean sameStackDataIgnoringCount(final ItemData lhs, final ItemData rhs) {
        return lhs.equals(rhs, false, true, true);
    }

    private static boolean matchesReportedNetworkId(final ItemData sentItem, final ItemData reportedItem) {
        return !reportedItem.isUsingNetId() || (sentItem.isUsingNetId() && (sentItem.getNetId() == reportedItem.getNetId()));
    }

    public void onInventoryUpdateAcknowledged(final InventorySnapshotAck update) {
        this.resolveUnconfirmedCrossbowCharge(update);

        if (this.pendingUsedStack == update) {
            this.pendingUsedStack = null;
        }
        if (this.pendingCrossbowUnload == update) {
            this.pendingCrossbowUnload = null;
        }

        this.player.compensatedInventory.pendingHotbarUpdates.acknowledge(update);
    }

    private void resolveUnconfirmedCrossbowCharge(final InventorySnapshotAck update) {
        if (this.unconfirmedCrossbowStartInputCount == UNSET_TICK) {
            return;
        }

        final ItemData serverItem = update.itemAt(this.player.compensatedInventory.heldItemSlot);
        if (serverItem == null) {
            return;
        }

        // Only the first full update for the held slot can corroborate the stack from the click.
        if (matchesReportedStack(serverItem, this.usedItem) && !hasChargedProjectile(serverItem)) {
            this.crossbowChargeEndInputCount = predictCrossbowChargeEnd(serverItem, this.unconfirmedCrossbowStartInputCount);
        }
        this.unconfirmedCrossbowStartInputCount = UNSET_TICK;
    }

    // MCBE: `CrossbowItem::use` starts a timed charge when unloaded and fires immediately when loaded.
    private ItemData resolveCrossbowForUse(final ItemData reportedItem, final InventorySnapshotAck latestUpdate, final InventorySnapshotAck matchedUpdate) {
        final var inventory = this.player.compensatedInventory;
        final int slot = inventory.heldItemSlot;
        final ItemData heldItem = inventory.inventoryContainer.getHeldItemData();
        final ItemData sentItem = (latestUpdate == null) ? null : latestUpdate.itemAt(slot);

        if (heldItem.isNull() && (matchedUpdate != null)) {
            return sentItem;
        }

        if (!isUpdateForHeldCrossbow(heldItem, sentItem)) {
            return heldItem;
        }

        // After the client uses a loaded crossbow, Geyser can send a slot update showing it unloaded while Boar's last acked slot still shows it loaded.
        // If the next client use also reports an unloaded crossbow, use the pending slot update to recognize the reload.
        final boolean sentCharged = hasChargedProjectile(sentItem);
        if (sentCharged != hasChargedProjectile(reportedItem)) {
            return heldItem;
        }

        if (!sentCharged) {
            this.pendingCrossbowUnload = latestUpdate;

            // If both `heldItem` and `sentItem` show an unloaded crossbow with the same quick charge level, either stack gives the same charge duration.
            // If the levels differ, fall back to the acknowledged level unless the stack in the client's use transaction matches `sentItem` since that's evidence the client saw the update.
            if ((matchedUpdate == null) && !hasChargedProjectile(heldItem)) {
                return heldItem;
            }
        }
        return sentItem;
    }

    private static boolean isUpdateForHeldCrossbow(final ItemData heldItem, final ItemData sentItem) {
        return !isEmptyStack(sentItem)
                && sameItemType(heldItem, sentItem)
                && (heldItem.getNetId() == sentItem.getNetId());
    }

    private static long predictCrossbowChargeEnd(final ItemData crossbow, final long startInputCount) {
        final int duration = getCrossbowChargeDuration(crossbow);
        return (duration >= 0) ? (startInputCount + duration) : NO_PREDICTED_CHARGE_END;
    }

    // MCBE: xref: `CrossbowItem::getMaxUseDuration`
    private static int getCrossbowChargeDuration(final ItemData crossbow) {
        final int quickCharge = CompensatedInventory.getEnchantments(crossbow).getOrDefault(Enchantment.QUICK_CHARGE, 0);
        return 25 - (5 * Math.max(0, quickCharge));
    }

    private static boolean hasChargedProjectile(final ItemData item) {
        final NbtMap tag = item.getTag();
        return (tag != null) && (tag.getCompound("chargedItem").getByte("Count") > 0);
    }

    public void onServerUseFlagSent(final PlayerMetadataAck ack, final boolean wasUsing) {
        if (!this.useFromTransaction) {
            return;
        }

        if (!ack.flags().contains(EntityFlag.USING_ITEM)) {
            // The server can retract the new start before the client reports whether it continued eating.
            if ((this.pendingConsumeClickTick != UNSET_TICK) && (this.serverUseStart == ServerUseStart.OBSERVED)) {
                this.resetUseConfirmation(ServerUseStart.AWAITING_NEW_START);
            }
            return;
        }

        if (this.serverUseStart == ServerUseStart.AWAITING_PREVIOUS_START) {
            // When the client reported finishing the previous item, Boar hadn't yet seen the server set `SetEntityDataPacket` + `EntityFlag.USING_ITEM` for it.
            // That packet can still describe the previous use, so wait for the flag to go from clear to set before confirming the next use.
            this.serverUseStart = ServerUseStart.AWAITING_NEW_START;
            return;
        }

        if (this.serverUseStart == ServerUseStart.OBSERVED) {
            return;
        }

        // Before processing the slot switch, the server may send another `SetEntityDataPacket` + `EntityFlag.USING_ITEM` still set for the previous item.
        // The first stop-to-start transition tells us the new use even if a repeat arrived first.
        if (!wasUsing) {
            this.serverUseStart = ServerUseStart.OBSERVED;
            this.pendingUseConfirmation = ack;
        } else if ((this.serverUseStart == ServerUseStart.ALLOW_REPEATED_FLAG) && !this.serverConfirmed && !this.hasPendingUseConfirmation()) {
            this.pendingUseConfirmation = ack;
        }
    }

    public boolean hasPendingUseConfirmation() {
        return this.pendingUseConfirmation != null;
    }

    public void onServerUsingAcked(final PlayerMetadataAck ack) {
        if (this.pendingUseConfirmation == ack) {
            this.pendingUseConfirmation = null;
            this.serverConfirmed = true;
        }
    }

    public boolean isSlowdownConfirmed() {
        return this.serverConfirmed;
    }

    private void resetUseConfirmation(final ServerUseStart serverUseStart) {
        this.pendingUseConfirmation = null;
        this.serverUseStart = serverUseStart;
        this.serverConfirmed = false;
    }

    // Weird quirk with Geyser:
    // The MCBE will try to eat food on peaceful even with full hunger.
    // Geyser's `JavaChangeDifficultyTranslator#translate` translates MCJE's peaceful to easy, so the client never sees peaceful.
    private boolean isBlockedByFullHunger(final ItemData usedItem) {
        final String identifier = identifier(usedItem);
        return identifier != null && CONSUMABLE_IDENTIFIERS.contains(identifier) && !identifier.equals("shield") && !ALWAYS_EDIBLE.contains(identifier) && this.player.hunger >= 20 && this.player.gameType != GameType.CREATIVE;
    }

    public boolean canBeUsed(final ItemData usedItem, Item item) {
        // This way we can support custom item use duration too, also wrap this since I don't trust myself enough.
        try {
            final NbtMap map = usedItem.getDefinition().getComponentData();
            if (map != null) {
                NbtMap components = map.getCompound("components");
                if (components == null) {
                    return true;
                }

                if (components.containsKey("minecraft:use_duration")) {
                    return true;
                }

                if (components.getCompound("minecraft:use_modifiers").containsKey("use_duration")) {
                    return true;
                }

                if (components.getCompound("item_properties").containsKey("use_duration")) {
                    return true;
                }
            }
        } catch (Exception e) {
            Boar.getInstance().getPlatform().logger().error(player.getSession().name() + ": failed to read use_duration components", e);
        }

        // some items may not always carry a readable use_duration component?
        if (isKnownConsumable(usedItem)) {
            return true;
        }

        return item.is(Items.BOW) || item.is(Items.CROSSBOW) ||
                item.is(Items.TRIDENT) || item.is(Items.ENDER_EYE) ||
                item.is(Items.SPYGLASS) || item.is(Items.OMINOUS_BOTTLE) || item.is(Items.POTION);
    }

    private static final Map<String, Integer> CONSUME_TICKS = Map.of(
            "dried_kelp", 16,
            "honey_bottle", 40
    );
    private static final int DEFAULT_CONSUME_TICKS = 32;

    public boolean isFinishedConsuming(final ItemData heldItem) {
        return this.matchesUsedItemType(heldItem) && this.isPastConsumeDuration();
    }

    private boolean matchesUsedItemType(final ItemData item) {
        return (item != null) && sameItemType(item, this.usedItem);
    }

    private ItemData heldItemOrPending(final InventorySnapshotAck updateAtClick) {
        final var inventory = this.player.compensatedInventory;
        final ItemCache heldItem = inventory.inventoryContainer.getHeldItemCache();
        if ((updateAtClick != null) && (heldItem.isEmpty() || (heldItem == this.supersededHeldItem))) {
            final ItemData pendingItem = updateAtClick.itemAt(inventory.heldItemSlot);
            if (pendingItem != null) {
                return pendingItem;
            }
        }
        return heldItem.getData();
    }

    public boolean tryMarkConsumeClick(final ItemData reportedItem) {
        if (!this.isPastConsumeDuration()) {
            return false;
        }

        final InventorySnapshotAck updateAtClick = this.matchingStackUpdate(this.latestHeldSlotUpdate(), reportedItem);
        if (!this.matchesUsedItemType(this.heldItemOrPending(updateAtClick))) {
            return false;
        }

        if (this.pendingConsumeClickTick == UNSET_TICK) {
            // Holding interact can start the next item in the stack while server still reports the first as in use.
            // Either start can arrive before the next `PlayerAuthInputPacket`, so remember whether Boar has already seen the first.
            final boolean serverSawPreviousUse = this.serverConfirmed || this.hasPendingUseConfirmation();
            this.resetUseConfirmation(serverSawPreviousUse ? ServerUseStart.AWAITING_NEW_START : ServerUseStart.AWAITING_PREVIOUS_START);
        }

        //Save the slot update that matched the consume transaction because a later update can put another stack of the same item in the selected slot.
        this.pendingConsumeClickTick = this.player.tick;
        this.pendingUsedStack = updateAtClick;
        if (updateAtClick == null) {
            this.supersededHeldItem = null;
        }
        return true;
    }

    public void resolvePendingConsumeClick(final boolean startedUsingItem) {
        if (this.pendingConsumeClickTick < 0) {
            return;
        }

        // The client sends a `InventoryTransactionPacket`+`InventoryTransactionType.ITEM_USE` + `ItemUseAction.USE` after finishing the current item when continuing to hold interact.
        // MCBE: `Player::startUsingItem` -> `LocalPlayer::sendInput` forwards `START_USING_ITEM` for the next `PlayerAuthInputPacket`.
        final boolean startedNextItem = startedUsingItem && (this.player.tick == (this.pendingConsumeClickTick + 1));
        if (startedNextItem && this.startNextConsumable()) {
            return;
        }

        // Stop the slowdown since the client restarts it itself if it keeps using
        this.releaseAndClearDirtyState();
    }

    private boolean startNextConsumable() {
        // The next use starts with the current stack, it could have different metadata (like count) since the first use.
        final ItemData heldItem = this.heldItemOrPending(this.pendingUsedStack);
        if (heldItem.isNull() || !this.matchesUsedItemType(heldItem)) {
            return false;
        }

        final BoarItemStack stack = BoarItemStack.of(this.player.getSession(), heldItem);
        return this.startUse(heldItem, stack.item(), heldItem, this.pendingUsedStack);
    }

    public boolean hasReachedUseDuration() {
        // MCBE: `Player::normalTick` calls `Player::completeUsingItem` when the use duration expires.
        // The first movement input after the last charging tick can regain full speed before the charged stack is acked.
        return (this.player.acceptedInputCount > this.crossbowChargeEndInputCount) || this.isPastConsumeDuration();
    }

    public long getElapsedUseTicks() {
        if (this.useStartTick == UNSET_TICK) {
            return 0;
        }

        // The first accepted movement input on which the item is in use counts as tick 1.
        return (this.player.acceptedInputCount - this.useStartInputCount) + 1;
    }

    public boolean isPastConsumeDuration() {
        if ((this.item == null) || !this.player.getFlagTracker().has(EntityFlag.USING_ITEM)) {
            return false;
        }

        final String identifier = identifier(this.usedItem);
        final boolean consumable = identifier != null && !identifier.equals("shield") && (CONSUMABLE_IDENTIFIERS.contains(identifier) || this.item.is(Items.POTION) || this.item.is(Items.OMINOUS_BOTTLE));
        if (!consumable) {
            return false;
        }

        final int duration = CONSUME_TICKS.getOrDefault(identifier, DEFAULT_CONSUME_TICKS);
        return this.getElapsedUseTicks() >= duration;
    }

    private static String identifier(final ItemData item) {
        try {
            final String identifier = item.getDefinition().getIdentifier();
            return identifier == null ? null : StringUtil.sanitizePrefix(identifier);
        } catch (Exception e) {
            return null;
        }
    }

    // Can be eaten/drunk even with full hunger.
    private static final Set<String> ALWAYS_EDIBLE = Set.of(
            "golden_apple", "enchanted_golden_apple", "chorus_fruit", "honey_bottle", "suspicious_stew", "milk_bucket"
    );

    private static final java.util.Set<String> CONSUMABLE_IDENTIFIERS = java.util.Set.of(
            "milk_bucket", "honey_bottle", "suspicious_stew", "mushroom_stew", "rabbit_stew", "beetroot_soup",
            "apple", "golden_apple", "enchanted_golden_apple", "melon_slice", "sweet_berries", "glow_berries",
            "chorus_fruit", "dried_kelp", "cookie", "bread", "carrot", "golden_carrot", "potato", "baked_potato",
            "poisonous_potato", "beetroot", "pumpkin_pie", "spider_eye", "rotten_flesh", "pufferfish",
            "tropical_fish", "cod", "cooked_cod", "salmon", "cooked_salmon", "beef", "cooked_beef", "porkchop",
            "cooked_porkchop", "chicken", "cooked_chicken", "mutton", "cooked_mutton", "rabbit", "cooked_rabbit",
            "shield"
    );

    private boolean isKnownConsumable(final ItemData usedItem) {
        try {
            final String identifier = usedItem.getDefinition().getIdentifier();
            if (identifier == null) {
                return false;
            }
            return CONSUMABLE_IDENTIFIERS.contains(StringUtil.sanitizePrefix(identifier));
        } catch (Exception e) {
            return false;
        }
    }
}
