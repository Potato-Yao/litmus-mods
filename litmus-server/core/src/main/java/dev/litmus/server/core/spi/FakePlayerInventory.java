package dev.litmus.server.core.spi;

import java.util.List;
import java.util.Objects;

/**
 * Inventory snapshot with a fixed, fast-to-read prefix.
 *
 * <p>Layout, in wire order: the off hand, the nine hotbar slots, then the compacted
 * remainder of the main inventory. The first two sections are never compacted — an
 * empty slot is still present as {@link FakePlayerItem#EMPTY} — so a consumer that only
 * cares about the first row can read a stable prefix and stop, and slot positions never
 * shift between snapshots.</p>
 *
 * <p>The main-hand item is not a separate entry: it is the selected hotbar slot, so it
 * appears in {@link #hotbar()}.</p>
 *
 * @param offHand the item held in the left hand
 * @param hotbar  exactly {@value #HOTBAR_SIZE} entries in slot order, empty slots included
 * @param others  non-empty items of slots 9-35 only, in server order
 */
public record FakePlayerInventory(FakePlayerItem offHand,
                                  List<FakePlayerItem> hotbar,
                                  List<FakePlayerInventorySlot> others) {
    /** Number of hotbar slots; the fixed prefix after the off hand. */
    public static final int HOTBAR_SIZE = 9;

    public FakePlayerInventory {
        Objects.requireNonNull(offHand, "offHand");
        hotbar = List.copyOf(Objects.requireNonNull(hotbar, "hotbar"));
        if (hotbar.size() != HOTBAR_SIZE) {
            throw new IllegalArgumentException("hotbar must contain exactly " + HOTBAR_SIZE
                    + " slots including empty ones, got " + hotbar.size());
        }
        others = List.copyOf(Objects.requireNonNull(others, "others"));
    }
}
