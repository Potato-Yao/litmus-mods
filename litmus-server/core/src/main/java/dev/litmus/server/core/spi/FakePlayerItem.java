package dev.litmus.server.core.spi;

import java.util.Objects;

/**
 * One inventory item, expressed without any Minecraft types.
 *
 * <p>An empty slot is represented by {@link #EMPTY}, whose {@link #itemId()} is the
 * empty string. Fixed-layout slots always carry an entry, empty or not, so positions
 * never shift between snapshots.</p>
 *
 * @param itemId    fully qualified item id, e.g. {@code minecraft:diamond_sword}
 * @param count     stack size
 * @param damage    damage already taken
 * @param maxDamage damage the item can take before breaking; {@code 0} means the item
 *                  is not damageable. Remaining durability is
 *                  {@code maxDamage - damage}.
 */
public record FakePlayerItem(String itemId, int count, int damage, int maxDamage) {
    /** Placeholder for an empty slot. */
    public static final FakePlayerItem EMPTY = new FakePlayerItem("", 0, 0, 0);

    public FakePlayerItem {
        Objects.requireNonNull(itemId, "itemId");
        if (count < 0) {
            throw new IllegalArgumentException("count must not be negative: " + count);
        }
        if (damage < 0) {
            throw new IllegalArgumentException("damage must not be negative: " + damage);
        }
        if (maxDamage < 0) {
            throw new IllegalArgumentException("maxDamage must not be negative: " + maxDamage);
        }
    }

    public boolean isEmpty() {
        return itemId.isEmpty();
    }
}
