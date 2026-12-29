package dev.emortal.tnt.core.format;

import java.util.Arrays;

/**
 * The tag names and types of a compound in the order they were written. Compounds of the same kind share one, so only
 * their values are stored each time.
 */
public record NbtShape(byte[] types, String[] names) {
    @Override
    public boolean equals(Object other) {
        return other instanceof NbtShape(byte[] otherTypes, String[] otherNames)
                && Arrays.equals(types, otherTypes) && Arrays.equals(names, otherNames);
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(types) * 31 + Arrays.hashCode(names);
    }
}
