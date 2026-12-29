package com.neurobridge.api;

import java.util.Locale;
import java.util.List;
import java.util.Arrays;

/**
 * Block registry id normalisation.
 *
 * <p>Deliberately free of any Minecraft class so it can be unit tested without a
 * client: registry ids are always lowercase and always namespaced, while script
 * and AI input may be neither.
 */
public final class BlockIds {

    private BlockIds() {}

    static List<String> parse(List<String> values) {
        return values.stream().flatMap(value -> Arrays.stream(value.split(",")))
                .map(String::trim).filter(value -> !value.isEmpty()).map(BlockIds::normalize).distinct().toList();
    }

    /**
     * Turns user supplied shorthand into a registry id.
     *
     * @param id raw id, e.g. {@code stone}, {@code STONE}, {@code create:zinc_ore}
     * @return lowercased id with the {@code minecraft:} namespace when none was given
     */
    public static String normalize(String id) {
        String normalized = id.trim().toLowerCase(Locale.ROOT);
        return normalized.contains(":") ? normalized : ("minecraft:" + normalized);
    }
}
