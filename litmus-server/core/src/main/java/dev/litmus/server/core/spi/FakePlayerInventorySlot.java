package dev.litmus.server.core.spi;

import java.util.Objects;

/**
 * A non-empty item together with the inventory slot it occupies.
 *
 * <p>Only used for the compacted part of the inventory; the off hand and hotbar are
 * fixed-position lists of {@link FakePlayerItem} instead.</p>
 *
 * @param slot inventory slot index: 0-8 hotbar, 9-35 main inventory
 * @param item the item in that slot, never {@link FakePlayerItem#EMPTY}
 */
public record FakePlayerInventorySlot(int slot, FakePlayerItem item) {
    /** Number of hotbar slots. */
    public static final int HOTBAR_SLOTS = 9;
    /** Number of main-inventory slots. */
    public static final int MAIN_INVENTORY_SLOTS = 27;
    /** Highest occupied inventory slot index. */
    public static final int MAX_SLOT = HOTBAR_SLOTS + MAIN_INVENTORY_SLOTS - 1;

    public FakePlayerInventorySlot {
        if (slot < 0 || slot > MAX_SLOT) {
            throw new IllegalArgumentException("slot out of range 0-" + MAX_SLOT + ": " + slot);
        }
        Objects.requireNonNull(item, "item");
        if (item.isEmpty()) {
            throw new IllegalArgumentException("compacted slots must hold a non-empty item");
        }
    }
}
