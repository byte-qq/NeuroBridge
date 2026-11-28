package com.neurobridge.api;

import java.util.Locale;

/**
 * Block registry id normalisation.
 *
 * <p>Deliberately free of any Minecraft class so it can be unit tested without a
 * client: registry ids are always lowercase and always namespaced, while script
 * and AI input may be neither.
 */
public final class BlockIds {

    private BlockIds() {}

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
