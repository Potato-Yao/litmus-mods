package dev.litmus.server.core.spi;

import java.util.Objects;

/**
 * Armour currently worn by a fake player.
 *
 * <p>Every slot is always present, using {@link FakePlayerItem#EMPTY} when nothing is
 * worn, so a consumer can address slots by name without checking lengths.</p>
 */
public record FakePlayerEquipment(FakePlayerItem head,
                                  FakePlayerItem chest,
                                  FakePlayerItem legs,
                                  FakePlayerItem feet) {
    public FakePlayerEquipment {
        Objects.requireNonNull(head, "head");
        Objects.requireNonNull(chest, "chest");
        Objects.requireNonNull(legs, "legs");
        Objects.requireNonNull(feet, "feet");
    }
}
