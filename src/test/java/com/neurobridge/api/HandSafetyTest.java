package com.neurobridge.api;

import org.junit.jupiter.api.Test;

import java.util.List;

import static com.neurobridge.api.HandSafety.Entry;
import static com.neurobridge.api.HandSafety.Kind;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Pure fixture tests for HandSafety policy. Live modded/vanilla Item hierarchy checks require Forge. */
class HandSafetyTest {
    private static Entry entry(Kind kind, String id) {
        return new Entry(kind, id);
    }

    @Test
    void separatesModdedBucketFromHarmlessBucketSuffixByKindNotId() {
        Entry moddedVessel = entry(Kind.FLUID_BUCKET, "somemod:crimson_vessel");
        Entry decorBucket = entry(Kind.OTHER, "somemod:decorative_bucket");
        Entry empty = entry(Kind.EMPTY, "minecraft:air");

        assertTrue(HandSafety.isHazard(moddedVessel.kind()));
        assertFalse(HandSafety.isHazard(decorBucket.kind()));

        // Harmless non-bucket with _bucket suffix is allowed without switching.
        var decorRoute = HandSafety.decideRoute(decorBucket, empty, List.of(decorBucket));
        assertTrue(decorRoute.allowed());
        assertEquals(-1, decorRoute.selectSlot());
        assertTrue(HandSafety.decideContainer(decorBucket, empty, List.of(decorBucket), true).allowed());

        // Modded BucketItem with unrelated ID is blocked if no replacement is permitted.
        var vesselRoute = HandSafety.decideRoute(moddedVessel, empty, List.of(moddedVessel, decorBucket));
        assertFalse(vesselRoute.allowed());
        assertEquals("unsafe_hand", vesselRoute.reason());
        var vesselContainer = HandSafety.decideContainer(moddedVessel, empty, List.of(moddedVessel, decorBucket), true);
        assertFalse(vesselContainer.allowed());
        assertEquals("unsafe_hand", vesselContainer.reason());
    }

    @Test
    void treatsMilkAndPowderSnowAsHazardsAndNeverAsSafeReplacements() {
        Entry milk = entry(Kind.MILK_BUCKET, "minecraft:milk_bucket");
        Entry snow = entry(Kind.SOLID_BUCKET, "minecraft:powder_snow_bucket");
        Entry empty = entry(Kind.EMPTY, "minecraft:air");
        Entry pick = entry(Kind.OTHER, "minecraft:iron_pickaxe");

        assertTrue(HandSafety.isHazard(milk.kind()));
        assertTrue(HandSafety.isHazard(snow.kind()));
        assertFalse(HandSafety.isSafeRouteReplacement(milk));
        assertFalse(HandSafety.isSafeRouteReplacement(snow));
        assertFalse(HandSafety.isSafeContainerReplacement(milk));
        assertFalse(HandSafety.isSafeContainerReplacement(snow));

        assertEquals("unsafe_offhand", HandSafety.decideRoute(pick, milk, List.of(pick)).reason());
        assertEquals("unsafe_offhand", HandSafety.decideRoute(pick, snow, List.of(pick)).reason());
        assertEquals("unsafe_hand", HandSafety.decideRoute(milk, empty, List.of(milk, snow)).reason());
        assertEquals("unsafe_hand", HandSafety.decideContainer(snow, empty, List.of(snow, milk), true).reason());

        var swapped = HandSafety.decideRoute(milk, empty, List.of(milk, snow, pick));
        assertTrue(swapped.allowed());
        assertEquals(2, swapped.selectSlot());
    }

    @Test
    void preservesRouteWhitelistVsContainerEmptySlotAndRejectsArbitraryOtherItems() {
        Entry bucket = entry(Kind.FLUID_BUCKET, "minecraft:water_bucket");
        Entry empty = entry(Kind.EMPTY, "minecraft:air");
        Entry dirt = entry(Kind.OTHER, "minecraft:dirt");
        Entry flint = entry(Kind.OTHER, "minecraft:flint_and_steel");
        Entry stick = entry(Kind.OTHER, "minecraft:stick");

        // Route never selects empty slots or arbitrary non-whitelisted items.
        assertEquals("unsafe_hand", HandSafety.decideRoute(bucket, empty, List.of(bucket, empty, dirt, flint)).reason());
        var routePick = HandSafety.decideRoute(bucket, empty, List.of(bucket, empty, dirt, stick));
        assertTrue(routePick.allowed());
        assertEquals(3, routePick.selectSlot());

        // Container allows empty slots or whitelisted safe items, never arbitrary non-BucketItem.
        assertEquals("unsafe_hand", HandSafety.decideContainer(bucket, empty, List.of(bucket, dirt, flint), true).reason());
        var containerEmpty = HandSafety.decideContainer(bucket, empty, List.of(bucket, dirt, empty, stick), true);
        assertTrue(containerEmpty.allowed());
        assertEquals(2, containerEmpty.selectSlot());
        var containerSafe = HandSafety.decideContainer(bucket, empty, List.of(bucket, dirt, flint, stick), true);
        assertTrue(containerSafe.allowed());
        assertEquals(3, containerSafe.selectSlot());
    }

    @Test
    void enforcesOffhandRestrictionsSeparatelyForRouteAndContainer() {
        Entry stick = entry(Kind.OTHER, "minecraft:stick");
        Entry bucket = entry(Kind.FLUID_BUCKET, "somemod:lava_jar");

        var routeOffhand = HandSafety.decideRoute(stick, bucket, List.of(stick));
        assertFalse(routeOffhand.allowed());
        assertEquals("unsafe_offhand", routeOffhand.reason());

        var containerApproachOffhand = HandSafety.decideContainer(stick, bucket, List.of(stick), true);
        assertFalse(containerApproachOffhand.allowed());
        assertEquals("unsafe_hand", containerApproachOffhand.reason());

        // openAndSyncChest checks offhand when main hand needs switching.
        var containerOpenBoth = HandSafety.decideContainer(bucket, bucket, List.of(stick), false);
        assertFalse(containerOpenBoth.allowed());
        assertEquals("unsafe_hand", containerOpenBoth.reason());

        var containerOpenMainOnly = HandSafety.decideContainer(stick, bucket, List.of(stick), false);
        assertTrue(containerOpenMainOnly.allowed());
        assertEquals(-1, containerOpenMainOnly.selectSlot());
    }

    @Test
    void enforcesAtomicStationDenyFlagForInteractBlock() {
        assertEquals(Boolean.FALSE, HandSafety.parseDenyBucket(new Object[]{1, 2, 3}));
        assertEquals(Boolean.TRUE, HandSafety.parseDenyBucket(new Object[]{1, 2, 3, true}));
        assertEquals(Boolean.FALSE, HandSafety.parseDenyBucket(new Object[]{1, 2, 3, false}));
        assertEquals(null, HandSafety.parseDenyBucket(new Object[]{1, 2, 3, "true"}));
        assertEquals(null, HandSafety.parseDenyBucket(new Object[]{1, 2, 3, true, false}));

        for (Kind hazard : List.of(Kind.FLUID_BUCKET, Kind.SOLID_BUCKET, Kind.MILK_BUCKET)) {
            assertEquals("unsafe_hand", HandSafety.checkStationHand(hazard, true), hazard.name());
            assertEquals(null, HandSafety.checkStationHand(hazard, false), hazard.name());
        }
        assertEquals(null, HandSafety.checkStationHand(Kind.OTHER, true));
        assertEquals(null, HandSafety.checkStationHand(Kind.EMPTY, true));
    }
}
