package com.neurobridge.api;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class SnapshotPayloadTest {
    private static final class CountingSource implements SnapshotPayload.AgentStatusSource {
        final JsonObject rawPos;
        final double hpVal;
        final int hungerVal;
        final String biomeVal;
        final long dayTimeVal;
        final int lightVal;
        final List<SnapshotPayload.HostileEntry> enemies;
        final SnapshotPayload.InventorySummary invVal;

        int posCalls, hpCalls, hungerCalls, biomeCalls, timeCalls, lightCalls, hostileScanCalls, hostileCountCalls, invCalls;

        CountingSource(JsonObject rawPos, double hpVal, int hungerVal, String biomeVal, long dayTimeVal,
                       int lightVal, List<SnapshotPayload.HostileEntry> enemies, SnapshotPayload.InventorySummary invVal) {
            this.rawPos = rawPos;
            this.hpVal = hpVal;
            this.hungerVal = hungerVal;
            this.biomeVal = biomeVal;
            this.dayTimeVal = dayTimeVal;
            this.lightVal = lightVal;
            this.enemies = enemies;
            this.invVal = invVal;
        }

        @Override public JsonObject pos() { posCalls++; return rawPos; }
        @Override public double hp() { hpCalls++; return hpVal; }
        @Override public int hunger() { hungerCalls++; return hungerVal; }
        @Override public String biome() { biomeCalls++; return biomeVal; }
        @Override public long dayTime() { timeCalls++; return dayTimeVal; }
        @Override public int lightLevel() { lightCalls++; return lightVal; }
        @Override public SnapshotPayload.HostileSummary hostiles(int limit) {
            hostileScanCalls++;
            return new SnapshotPayload.HostileSummary(enemies.subList(0, Math.min(limit, enemies.size())), enemies.size());
        }
        @Override public int hostileCount() {
            hostileCountCalls++;
            return enemies.size();
        }
        @Override public SnapshotPayload.InventorySummary inventory() { invCalls++; return invVal; }
    }
    @Test void agentStatusOnlyIncludesPollingFields() {
        JsonObject snapshot = JsonParser.parseString("""
                {"pos":{"x":1.025,"y":64,"z":0},"hp":20,"hunger":20,"lightLevel":15,"phase":"day",
                 "biome":"minecraft:plains","timeOfDay":0,"blocks":[],"passive":[],"hostile":[],
                 "inventory":[{"id":"minecraft:bread","count":16},{"id":"minecraft:stick","count":4}]}
                """).getAsJsonObject();
        JsonObject guard = new JsonObject();
        guard.addProperty("state", "idle");

        JsonObject out = SnapshotPayload.agent(snapshot, guard);
        assertEquals("minecraft:plains",out.get("biome").getAsString());
        assertEquals(2, out.getAsJsonObject("inventory").get("types").getAsInt());
        assertEquals(20, out.getAsJsonObject("inventory").get("count").getAsInt());
        assertEquals("idle", out.getAsJsonObject("combat").get("state").getAsString());
        assertFalse(out.has("hostile"));
        assertFalse(out.has("blocks"));
        assertFalse(out.has("passive"));
    }

    @Test void groupsPassiveMobsAndCapsNearestHostiles() {
        JsonObject snapshot = JsonParser.parseString("""
                {"pos":{"x":-12.278,"y":63,"z":4.004},"hp":19.375,
                 "passive":[{"id":"minecraft:chicken","distance":2.52},{"id":"farm:chicken","distance":3.91},
                            {"id":"minecraft:chicken","distance":1.24}],
                 "hostile":[{"id":"minecraft:zombie","distance":1.123},{"id":"minecraft:skeleton","distance":2},
                            {"id":"minecraft:zombie","distance":3},{"id":"minecraft:zombie","distance":4},
                            {"id":"minecraft:zombie","distance":5},{"id":"minecraft:zombie","distance":6}],
                 "blocks":[],"inventory":[{"id":"minecraft:bread","count":5},{"id":"food:bread","count":6}]}
                """).getAsJsonObject();

        JsonObject out = SnapshotPayload.world(snapshot);
        assertEquals(5, out.getAsJsonArray("hostile").size());
        assertEquals(1, out.get("more").getAsInt());
        assertEquals(1.1, out.getAsJsonArray("hostile").get(0).getAsJsonObject().get("distance").getAsDouble());
        assertEquals(2, out.getAsJsonArray("passive").size());
        JsonObject chicken = out.getAsJsonArray("passive").get(0).getAsJsonObject();
        assertEquals("chicken", chicken.get("id").getAsString());
        assertEquals(2, chicken.get("count").getAsInt());
        assertEquals(1.2, chicken.get("nearest").getAsDouble());
        assertFalse(out.has("blocks"));
        assertEquals(-12.3, out.getAsJsonObject("pos").get("x").getAsDouble());
        assertEquals(19.4, out.get("hp").getAsDouble());
        assertEquals("bread", out.getAsJsonArray("inventory").get(0).getAsJsonObject().get("id").getAsString());
        assertEquals("food:bread", out.getAsJsonArray("inventory").get(1).getAsJsonObject().get("id").getAsString());
    }

    @Test void rawLightLayersStayOutOfTheMcpSnapshot() {
        JsonObject snapshot = JsonParser.parseString("""
                {"pos":{"x":0,"y":64,"z":0},"hp":20,"lightLevel":4,
                 "skyLight":15,"blockLight":0,"skyDarkening":11,
                 "blocks":[],"passive":[],"hostile":[],"inventory":[]}
                """).getAsJsonObject();

        JsonObject out = SnapshotPayload.world(snapshot);
        assertEquals(4, out.get("lightLevel").getAsInt());
        assertFalse(out.has("skyLight"));
        assertFalse(out.has("blockLight"));
        assertFalse(out.has("skyDarkening"));
    }

    @Test void playerStateRoundsPositionAndHealth() {
        JsonObject raw = JsonParser.parseString("""
                {"pos":{"x":-4.567,"y":64.12,"z":12.849},"hp":17.34,"hunger":19,
                 "selectedSlot":2,"mainHand":{"id":"minecraft:stone_pickaxe","count":1,"durabilityLeft":99},
                 "offhand":null,"freeSlots":28,"screen":"none",
                 "control":{"navigation":"idle","script":"idle","procedure":"idle","combat":{"mode":"auto","state":"idle"}}}
                """).getAsJsonObject();
        JsonObject out = SnapshotPayload.playerState(raw);
        assertEquals(-4.6, out.getAsJsonObject("pos").get("x").getAsDouble());
        assertEquals(17.3, out.get("hp").getAsDouble());
        assertEquals(2, out.get("selectedSlot").getAsInt());
        assertEquals(28, out.get("freeSlots").getAsInt());
        assertTrue(out.get("offhand").isJsonNull());
    }

    @Test void narrowAgentStatusSkipsUnusedSuppliersAndMatchesProjectedFullSnapshot() {
        JsonObject fullFixture = JsonParser.parseString("""
                {"pos":{"x":1.025,"y":64.0,"z":-3.44},"hp":18.24,"hunger":19,"lightLevel":7,
                 "biome":"minecraft:plains","timeOfDay":13000,"phase":"night","blocks":[],"passive":[],
                 "hostile":[{"id":"minecraft:zombie","distance":2.14},{"id":"minecraft:skeleton","distance":4.56},
                            {"id":"custom:wraith","distance":6.0},{"id":"minecraft:creeper","distance":9.2},
                            {"id":"minecraft:spider","distance":11.1}],
                 "inventory":[{"id":"minecraft:bread","count":16},{"id":"minecraft:stick","count":4}]}
                """).getAsJsonObject();
        JsonObject guard = JsonParser.parseString("{\"mode\":\"auto\",\"state\":\"idle\"}").getAsJsonObject();
        JsonObject chat = JsonParser.parseString("{\"newCount\":1}").getAsJsonObject();

        var fullEnemies = List.of(
                new SnapshotPayload.HostileEntry("minecraft:zombie", 2.14),
                new SnapshotPayload.HostileEntry("minecraft:skeleton", 4.56),
                new SnapshotPayload.HostileEntry("custom:wraith", 6.0),
                new SnapshotPayload.HostileEntry("minecraft:creeper", 9.2),
                new SnapshotPayload.HostileEntry("minecraft:spider", 11.1));
        var rawPos = JsonParser.parseString("{\"x\":1.025,\"y\":64.0,\"z\":-3.44}").getAsJsonObject();

        // 1. pos,hp skips entities, inventory, biome, time, light, combat, chat.
        var narrowSource = new CountingSource(rawPos, 18.24, 19, "minecraft:plains", 13000L, 7,
                fullEnemies, new SnapshotPayload.InventorySummary(2, 20));
        AtomicInteger combatCalls = new AtomicInteger();
        AtomicInteger chatCalls = new AtomicInteger();
        JsonObject narrow = SnapshotPayload.agent(Set.of("pos", "hp"), narrowSource,
                () -> { combatCalls.incrementAndGet(); return guard; },
                () -> { chatCalls.incrementAndGet(); return chat; });
        assertEquals(1, narrowSource.posCalls);
        assertEquals(1, narrowSource.hpCalls);
        assertEquals(0, narrowSource.hungerCalls);
        assertEquals(0, narrowSource.biomeCalls);
        assertEquals(0, narrowSource.timeCalls);
        assertEquals(0, narrowSource.lightCalls);
        assertEquals(0, narrowSource.hostileScanCalls);
        assertEquals(0, narrowSource.hostileCountCalls);
        assertEquals(0, narrowSource.invCalls);
        assertEquals(0, combatCalls.get());
        assertEquals(0, chatCalls.get());

        // 2. more without hostile counts without sorting/building nearest hostiles.
        var moreOnlySource = new CountingSource(rawPos, 18.24, 19, "minecraft:plains", 13000L, 7,
                fullEnemies, new SnapshotPayload.InventorySummary(2, 20));
        JsonObject moreOnly = SnapshotPayload.agent(Set.of("more"), moreOnlySource, () -> guard, () -> chat);
        assertEquals(0, moreOnlySource.hostileScanCalls);
        assertEquals(1, moreOnlySource.hostileCountCalls);
        assertEquals(2, moreOnly.get("more").getAsInt());
        assertFalse(moreOnly.has("hostile"));

        // 3. hostile,more scans entities once and omits sorting/counting twice.
        var bothHostileSource = new CountingSource(rawPos, 18.24, 19, "minecraft:plains", 13000L, 7,
                fullEnemies, new SnapshotPayload.InventorySummary(2, 20));
        JsonObject bothHostile = SnapshotPayload.agent(Set.of("hostile", "more"), bothHostileSource, () -> guard, () -> chat);
        assertEquals(1, bothHostileSource.hostileScanCalls);
        assertEquals(0, bothHostileSource.hostileCountCalls);
        assertEquals(3, bothHostile.getAsJsonArray("hostile").size());
        assertEquals(2, bothHostile.get("more").getAsInt());

        // 4. Equivalence across subsets and boundary cases (missing biome, <=3 hostiles).
        JsonObject projectedFull = SnapshotPayload.agent(fullFixture.deepCopy(), guard.deepCopy());
        projectedFull.add("chat", chat.deepCopy());
        Set<String> allFields = Set.of("pos", "hp", "hunger", "biome", "timeOfDay", "phase",
                "lightLevel", "hostile", "more", "inventory", "combat", "chat");
        for (Set<String> subset : List.of(
                allFields,
                Set.of("pos", "hp"),
                Set.of("timeOfDay"),
                Set.of("phase"),
                Set.of("hostile"),
                Set.of("more"),
                Set.of("hostile", "more"),
                Set.of("inventory", "combat", "chat"))) {
            var src = new CountingSource(rawPos.deepCopy(), 18.24, 19, "minecraft:plains", 13000L, 7,
                    fullEnemies, new SnapshotPayload.InventorySummary(2, 20));
            JsonObject selective = SnapshotPayload.agent(subset, src, () -> guard.deepCopy(), () -> chat.deepCopy());
            JsonObject expected = new JsonObject();
            for (String k : subset) {
                if (projectedFull.has(k)) expected.add(k, projectedFull.get(k));
            }
            assertEquals(expected, selective, "Mismatch for subset " + subset);
        }

        // Empty hostiles & unloaded biome stay omitted in both paths.
        JsonObject emptyFixture = JsonParser.parseString("""
                {"pos":{"x":0.0,"y":64.0,"z":0.0},"hp":20.0,"hunger":20,"lightLevel":15,
                 "timeOfDay":23999,"phase":"sunrise","blocks":[],"passive":[],"hostile":[],"inventory":[]}
                """).getAsJsonObject();
        JsonObject emptyFull = SnapshotPayload.agent(emptyFixture, guard.deepCopy());
        var emptySource = new CountingSource(JsonParser.parseString("{\"x\":0.0,\"y\":64.0,\"z\":0.0}").getAsJsonObject(),
                20.0, 20, null, -1L, 15, List.of(), new SnapshotPayload.InventorySummary(0, 0));
        assertEquals(emptyFull, SnapshotPayload.agent(SnapshotPayload.AGENT_WORLD_FIELDS, emptySource, () -> guard.deepCopy(), null));
    }

    @Test void allSubsetsOfTwelveStatusFieldsMatchFullFixtureReference() {
        Set<String> allFieldSet = new LinkedHashSet<>(SnapshotPayload.AGENT_WORLD_FIELDS);
        allFieldSet.add("chat");
        List<String> orderedFields = new ArrayList<>(allFieldSet);
        Collections.sort(orderedFields);
        assertEquals(12, orderedFields.size(), "Expected the 12 supported status fields");
        int expectedSubsets = 1 << orderedFields.size();
        assertEquals(4096, expectedSubsets);

        JsonObject guard = JsonParser.parseString("{\"mode\":\"auto\",\"state\":\"idle\"}").getAsJsonObject();
        JsonObject chat = JsonParser.parseString("{\"newCount\":1}").getAsJsonObject();

        // Fixture 1: biome present, 5 hostiles (4+), mixed minecraft: and custom: IDs, rounding checks.
        JsonObject fixtureFive = JsonParser.parseString("""
                {"pos":{"x":1.025,"y":64.0,"z":-3.44},"hp":18.24,"hunger":19,"lightLevel":7,
                 "biome":"minecraft:plains","timeOfDay":13000,"phase":"night","blocks":[],"passive":[],
                 "hostile":[{"id":"minecraft:zombie","distance":2.14},{"id":"minecraft:skeleton","distance":4.56},
                            {"id":"custom:wraith","distance":6.0},{"id":"minecraft:creeper","distance":9.2},
                            {"id":"minecraft:spider","distance":11.1}],
                 "inventory":[{"id":"minecraft:bread","count":16},{"id":"minecraft:stick","count":4}]}
                """).getAsJsonObject();
        List<SnapshotPayload.HostileEntry> enemiesFive = List.of(
                new SnapshotPayload.HostileEntry("minecraft:zombie", 2.14),
                new SnapshotPayload.HostileEntry("minecraft:skeleton", 4.56),
                new SnapshotPayload.HostileEntry("custom:wraith", 6.0),
                new SnapshotPayload.HostileEntry("minecraft:creeper", 9.2),
                new SnapshotPayload.HostileEntry("minecraft:spider", 11.1));
        int totalChecked = 0;
        totalChecked += assertAllSubsetsMatchReference(orderedFields, fixtureFive,
                JsonParser.parseString("{\"x\":1.025,\"y\":64.0,\"z\":-3.44}").getAsJsonObject(),
                18.24, 19, "minecraft:plains", 13000L, 7, enemiesFive,
                new SnapshotPayload.InventorySummary(2, 20), guard, chat, "biome+5-hostiles");

        // Fixture 2: missing biome, 0 hostiles, dayTime = -1 wraps to 23999 / sunrise.
        JsonObject fixtureZero = JsonParser.parseString("""
                {"pos":{"x":0.0,"y":64.0,"z":0.0},"hp":20.0,"hunger":20,"lightLevel":15,
                 "timeOfDay":23999,"phase":"sunrise","blocks":[],"passive":[],"hostile":[],"inventory":[]}
                """).getAsJsonObject();
        totalChecked += assertAllSubsetsMatchReference(orderedFields, fixtureZero,
                JsonParser.parseString("{\"x\":0.0,\"y\":64.0,\"z\":0.0}").getAsJsonObject(),
                20.0, 20, null, -1L, 15, List.of(),
                new SnapshotPayload.InventorySummary(0, 0), guard, chat, "no-biome+0-hostiles");

        // Fixture 3: biome present, exactly 3 hostiles (more must be absent, ordering preserved).
        JsonObject fixtureThree = JsonParser.parseString("""
                {"pos":{"x":-4.567,"y":70.0,"z":12.849},"hp":17.34,"hunger":12,"lightLevel":3,
                 "biome":"minecraft:forest","timeOfDay":6000,"phase":"day","blocks":[],"passive":[],
                 "hostile":[{"id":"custom:stalker","distance":1.24},{"id":"minecraft:zombie","distance":3.76},
                            {"id":"minecraft:spider","distance":7.05}],
                 "inventory":[{"id":"minecraft:torch","count":32}]}
                """).getAsJsonObject();
        List<SnapshotPayload.HostileEntry> enemiesThree = List.of(
                new SnapshotPayload.HostileEntry("custom:stalker", 1.24),
                new SnapshotPayload.HostileEntry("minecraft:zombie", 3.76),
                new SnapshotPayload.HostileEntry("minecraft:spider", 7.05));
        totalChecked += assertAllSubsetsMatchReference(orderedFields, fixtureThree,
                JsonParser.parseString("{\"x\":-4.567,\"y\":70.0,\"z\":12.849}").getAsJsonObject(),
                17.34, 12, "minecraft:forest", 6000L, 3, enemiesThree,
                new SnapshotPayload.InventorySummary(1, 32), guard, chat, "biome+3-hostiles");

        // Fixture 4: missing biome, 4 hostiles (more == 1), null chat supplier stays omitted rather than JsonNull.
        JsonObject fixtureFour = JsonParser.parseString("""
                {"pos":{"x":9.05,"y":62.0,"z":-1.15},"hp":11.5,"hunger":8,"lightLevel":0,
                 "timeOfDay":18000,"phase":"night","blocks":[],"passive":[],
                 "hostile":[{"id":"minecraft:creeper","distance":2.04},{"id":"custom:shade","distance":3.55},
                            {"id":"minecraft:skeleton","distance":5.0},{"id":"minecraft:zombie","distance":8.8}],
                 "inventory":[{"id":"minecraft:arrow","count":64}]}
                """).getAsJsonObject();
        List<SnapshotPayload.HostileEntry> enemiesFour = List.of(
                new SnapshotPayload.HostileEntry("minecraft:creeper", 2.04),
                new SnapshotPayload.HostileEntry("custom:shade", 3.55),
                new SnapshotPayload.HostileEntry("minecraft:skeleton", 5.0),
                new SnapshotPayload.HostileEntry("minecraft:zombie", 8.8));
        totalChecked += assertAllSubsetsMatchReference(orderedFields, fixtureFour,
                JsonParser.parseString("{\"x\":9.05,\"y\":62.0,\"z\":-1.15}").getAsJsonObject(),
                11.5, 8, null, 18000L, 0, enemiesFour,
                new SnapshotPayload.InventorySummary(1, 64), guard, null, "no-biome+4-hostiles+null-chat");

        assertEquals(4 * expectedSubsets, totalChecked);

        // Omitted fields (null) selects AGENT_WORLD_FIELDS only (excludes chat even if supplier exists).
        JsonObject expectedOmitted = SnapshotPayload.agent(fixtureFive.deepCopy(), guard.deepCopy());
        var omittedSource = new CountingSource(
                JsonParser.parseString("{\"x\":1.025,\"y\":64.0,\"z\":-3.44}").getAsJsonObject(),
                18.24, 19, "minecraft:plains", 13000L, 7, enemiesFive,
                new SnapshotPayload.InventorySummary(2, 20));
        AtomicInteger omittedChatCalls = new AtomicInteger();
        JsonObject actualOmitted = SnapshotPayload.agent(null, omittedSource, () -> guard.deepCopy(),
                () -> { omittedChatCalls.incrementAndGet(); return chat.deepCopy(); });
        assertEquals(expectedOmitted, actualOmitted);
        assertFalse(actualOmitted.has("chat"));
        assertEquals(0, omittedChatCalls.get());
    }

    private static int assertAllSubsetsMatchReference(
            List<String> orderedFields,
            JsonObject fullFixture,
            JsonObject rawPos,
            double hp,
            int hunger,
            String biome,
            long dayTime,
            int light,
            List<SnapshotPayload.HostileEntry> enemies,
            SnapshotPayload.InventorySummary inv,
            JsonObject guard,
            JsonObject chat,
            String label) {
        JsonObject reference = SnapshotPayload.agent(fullFixture.deepCopy(), guard.deepCopy());
        if (chat != null) reference.add("chat", chat.deepCopy());

        // Sanity checks on reference boundaries (missing vs present, <=3 omits more, 4+ adds more, hostile ordering).
        assertEquals(biome != null, reference.has("biome"), label + ": biome presence");
        assertEquals(enemies.size() > SnapshotPayload.AGENT_HOSTILE_LIMIT, reference.has("more"), label + ": more presence");
        assertEquals(!enemies.isEmpty(), reference.has("hostile"), label + ": hostile presence");
        if (enemies.size() > SnapshotPayload.AGENT_HOSTILE_LIMIT) {
            assertEquals(enemies.size() - SnapshotPayload.AGENT_HOSTILE_LIMIT, reference.get("more").getAsInt(), label + ": more value");
        }
        if (!enemies.isEmpty()) {
            var arr = reference.getAsJsonArray("hostile");
            int expectedLen = Math.min(SnapshotPayload.AGENT_HOSTILE_LIMIT, enemies.size());
            assertEquals(expectedLen, arr.size(), label + ": hostile cap");
            for (int i = 0; i < expectedLen; i++) {
                String rawId = enemies.get(i).id();
                String expectedId = rawId.startsWith("minecraft:") ? rawId.substring("minecraft:".length()) : rawId;
                assertEquals(expectedId, arr.get(i).getAsJsonObject().get("id").getAsString(), label + ": hostile order/id @" + i);
                assertEquals(StatusNumbers.oneDecimal(enemies.get(i).distance()).doubleValue(),
                        arr.get(i).getAsJsonObject().get("distance").getAsDouble(), label + ": hostile distance @" + i);
            }
        }

        int total = 1 << orderedFields.size();
        for (int mask = 0; mask < total; mask++) {
            Set<String> subset = new LinkedHashSet<>();
            for (int bit = 0; bit < orderedFields.size(); bit++) {
                if ((mask & (1 << bit)) != 0) subset.add(orderedFields.get(bit));
            }
            var src = new CountingSource(rawPos.deepCopy(), hp, hunger, biome, dayTime, light, enemies, inv);
            AtomicInteger combatCalls = new AtomicInteger();
            AtomicInteger chatCalls = new AtomicInteger();
            JsonObject actual = SnapshotPayload.agent(
                    subset,
                    src,
                    () -> { combatCalls.incrementAndGet(); return guard.deepCopy(); },
                    chat == null ? null : () -> { chatCalls.incrementAndGet(); return chat.deepCopy(); });

            JsonObject expected = new JsonObject();
            for (String key : subset) {
                if (reference.has(key)) expected.add(key, reference.get(key));
            }
            assertEquals(expected, actual, label + " mismatch for mask=" + mask + " subset=" + subset);
            for (String key : orderedFields) {
                assertFalse(actual.has(key) && actual.get(key).isJsonNull(),
                        label + ": unexpected JsonNull for " + key + " in subset=" + subset);
                assertEquals(expected.has(key), actual.has(key),
                        label + ": presence mismatch for " + key + " in subset=" + subset);
            }

            if (subset.isEmpty()) {
                assertEquals(0, src.posCalls + src.hpCalls + src.hungerCalls + src.biomeCalls
                        + src.timeCalls + src.lightCalls + src.hostileScanCalls + src.hostileCountCalls
                        + src.invCalls + combatCalls.get() + chatCalls.get(),
                        label + ": empty subset must call no suppliers");
            }
            if (subset.equals(Set.of("pos", "hp"))) {
                assertEquals(1, src.posCalls);
                assertEquals(1, src.hpCalls);
                assertEquals(0, src.hungerCalls + src.biomeCalls + src.timeCalls + src.lightCalls
                        + src.hostileScanCalls + src.hostileCountCalls + src.invCalls
                        + combatCalls.get() + chatCalls.get());
            }
            if (subset.contains("timeOfDay") && subset.contains("phase")) {
                assertEquals(1, src.timeCalls, label + ": dayTime must be read once");
            }
            if (subset.contains("hostile") && subset.contains("more")) {
                assertEquals(1, src.hostileScanCalls, label + ": hostile+more must scan once");
                assertEquals(0, src.hostileCountCalls, label + ": hostile+more must not recount");
            } else if (subset.contains("more")) {
                assertEquals(0, src.hostileScanCalls, label + ": more-only must not sort/build nearest");
                assertEquals(1, src.hostileCountCalls, label + ": more-only must count once");
            }
        }
        return total;
    }
}
