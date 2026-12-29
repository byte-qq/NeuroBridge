package com.neurobridge.mcp;

import com.google.gson.JsonSyntaxException;
import com.neurobridge.api.ApiFailure;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class ProcedureStoreTest {
    @TempDir Path tempDir;

    private static final UUID RUN_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID PLAYER_ID = UUID.fromString("22222222-2222-2222-2222-222222222222");

    private static CollectCheckpoint.Run sampleCollect() {
        return new CollectCheckpoint.Run(
                1,
                RUN_ID,
                PLAYER_ID,
                "minecraft:overworld",
                List.of(new CollectCheckpoint.Step("minecraft:stone", 8, new CollectCheckpoint.Point(1, 64, 2))),
                List.of(3),
                new CollectCheckpoint.Evidence(5, 17, 4));
    }

    private static SmeltCheckpoint.Run sampleSmelt() {
        return new SmeltCheckpoint.Run(
                1,
                RUN_ID,
                PLAYER_ID,
                "minecraft:overworld",
                new SmeltCheckpoint.Parameters(
                        new SmeltCheckpoint.Point(0, 64, 0),
                        new SmeltCheckpoint.Point(1, 64, 0),
                        new SmeltCheckpoint.Point(2, 64, 0),
                        16),
                SmeltCheckpoint.Stage.LOAD,
                16, 4, 0, 0,
                new SmeltCheckpoint.Evidence(12, 0, 0, 3, 1, 0));
    }

    @Test
    void collectRoundTripsAndReadsPreChangeJson() throws Exception {
        Path file = tempDir.resolve(RUN_ID + ".json");
        String preChangeJson = "{"
                + "\"version\":1,"
                + "\"id\":\"" + RUN_ID + "\","
                + "\"player\":\"" + PLAYER_ID + "\","
                + "\"dimension\":\"minecraft:overworld\","
                + "\"steps\":[{\"item\":\"minecraft:stone\",\"count\":8,\"source\":{\"x\":1,\"y\":64,\"z\":2}}],"
                + "\"collected\":[3],"
                + "\"pending\":{\"player\":5,\"source\":17,\"limit\":4}"
                + "}";
        Files.writeString(file, preChangeJson);

        CollectCheckpoint.Run loaded = CollectProcedure.STORE.require(file);
        assertEquals(sampleCollect(), loaded);

        CollectCheckpoint.Run reconciled = CollectCheckpoint.reconcile(
                loaded, new CollectCheckpoint.Evidence(7, 15, 0), false);
        assertEquals(List.of(5), reconciled.collected());
        assertNull(reconciled.pending());

        CollectProcedure.STORE.write(file, reconciled);
        assertEquals(reconciled, CollectProcedure.STORE.require(file));
    }

    @Test
    void smeltRoundTripsAndReadsPreChangeJson() throws Exception {
        Path file = tempDir.resolve(RUN_ID + ".json");
        String preChangeJson = "{"
                + "\"version\":1,"
                + "\"id\":\"" + RUN_ID + "\","
                + "\"player\":\"" + PLAYER_ID + "\","
                + "\"dimension\":\"minecraft:overworld\","
                + "\"parameters\":{"
                + "\"source\":{\"x\":0,\"y\":64,\"z\":0},"
                + "\"furnace\":{\"x\":1,\"y\":64,\"z\":0},"
                + "\"destination\":{\"x\":2,\"y\":64,\"z\":0},"
                + "\"count\":16},"
                + "\"stage\":\"LOAD\","
                + "\"withdrawn\":16,\"loaded\":4,\"collected\":0,\"deposited\":0,"
                + "\"pending\":{\"raw\":12,\"ingots\":0,\"source\":0,\"furnaceInput\":3,\"furnaceOutput\":1,\"output\":0}"
                + "}";
        Files.writeString(file, preChangeJson);

        SmeltCheckpoint.Run loaded = SmeltProcedure.STORE.require(file);
        assertEquals(sampleSmelt(), loaded);

        SmeltCheckpoint.Run reconciled = loaded.reconcile(
                new SmeltCheckpoint.Evidence(8, 0, 0, 6, 2, 0));
        assertEquals(8, reconciled.loaded());
        assertEquals(SmeltCheckpoint.Stage.LOAD, reconciled.stage());
        assertNull(reconciled.pending());

        SmeltProcedure.STORE.write(file, reconciled);
        assertEquals(reconciled, SmeltProcedure.STORE.require(file));
    }

    @Test
    void missingFilesPreserveDistinctNotFoundMessages() {
        Path missing = tempDir.resolve("missing.json");
        assertNull(CollectProcedure.STORE.read(missing));
        assertNull(SmeltProcedure.STORE.read(missing));

        ApiFailure collect = assertThrows(ApiFailure.class, () -> CollectProcedure.STORE.require(missing));
        assertEquals("run_not_found", collect.reason());
        assertEquals("No collection with this ID in the current world", collect.getMessage());

        ApiFailure smelt = assertThrows(ApiFailure.class, () -> SmeltProcedure.STORE.require(missing));
        assertEquals("run_not_found", smelt.reason());
        assertEquals("No procedure with this ID in the current world", smelt.getMessage());
    }

    @Test
    void jsonNullEmptyAndUnsupportedVersionsFailWithoutOverwriting() throws Exception {
        for (String payload : new String[]{"null", "", "   ", "{}", "{\"version\":0}", "{\"version\":2}"}) {
            Path collectFile = tempDir.resolve("collect-bad.json");
            Path smeltFile = tempDir.resolve("smelt-bad.json");
            Files.writeString(collectFile, payload);
            Files.writeString(smeltFile, payload);

            ApiFailure collect = assertThrows(ApiFailure.class, () -> CollectProcedure.STORE.read(collectFile), payload);
            assertEquals("unsupported_procedure_version", collect.reason());
            assertEquals("Unsupported saved procedure version", collect.getMessage());
            assertEquals(payload, Files.readString(collectFile));

            ApiFailure smelt = assertThrows(ApiFailure.class, () -> SmeltProcedure.STORE.read(smeltFile), payload);
            assertEquals("unsupported_procedure_version", smelt.reason());
            assertEquals("Unsupported saved procedure version", smelt.getMessage());
            assertEquals(payload, Files.readString(smeltFile));
        }
    }

    @Test
    void versionOnlyJsonRetainsCurrentNullFieldBehaviorWithoutOverwriting() throws Exception {
        String payload = "{\"version\":1}";
        Path collectFile = tempDir.resolve("collect-min.json");
        Path smeltFile = tempDir.resolve("smelt-min.json");
        Files.writeString(collectFile, payload);
        Files.writeString(smeltFile, payload);

        CollectCheckpoint.Run collect = CollectProcedure.STORE.require(collectFile);
        assertEquals(1, collect.version());
        assertNull(collect.id());
        assertNull(collect.player());
        assertNull(collect.dimension());
        assertNull(collect.steps());
        assertNull(collect.collected());
        assertNull(collect.pending());
        assertEquals(payload, Files.readString(collectFile));

        SmeltCheckpoint.Run smelt = SmeltProcedure.STORE.require(smeltFile);
        assertEquals(1, smelt.version());
        assertNull(smelt.id());
        assertNull(smelt.player());
        assertNull(smelt.dimension());
        assertNull(smelt.parameters());
        assertNull(smelt.stage());
        assertEquals(0, smelt.withdrawn());
        assertEquals(0, smelt.loaded());
        assertEquals(0, smelt.collected());
        assertEquals(0, smelt.deposited());
        assertNull(smelt.pending());
        assertEquals(payload, Files.readString(smeltFile));
    }

    @Test
    void malformedJsonPropagatesWithoutRetryResetOrOverwrite() throws Exception {
        for (String corrupt : new String[]{"{truncated", "[]", "\"text\""}) {
            int[] reads = {0};
            int[] writes = {0};
            List<IOException> reported = new ArrayList<>();
            ProcedureStore<CollectCheckpoint.Run> fake = new ProcedureStore<>(
                    CollectCheckpoint.Run.class, 1, CollectCheckpoint.Run::version, "missing",
                    p -> { reads[0]++; return corrupt; },
                    (p, json) -> writes[0]++,
                    (name, cause) -> reported.add(cause));
            Path file = tempDir.resolve("corrupt.json");
            Files.writeString(file, corrupt);

            assertThrows(JsonSyntaxException.class, () -> fake.read(file), corrupt);
            assertEquals(1, reads[0]);
            assertEquals(0, writes[0]);
            assertTrue(reported.isEmpty());

            assertThrows(JsonSyntaxException.class, () -> CollectProcedure.STORE.read(file), corrupt);
            assertEquals(corrupt, Files.readString(file));
            assertThrows(JsonSyntaxException.class, () -> SmeltProcedure.STORE.read(file), corrupt);
            assertEquals(corrupt, Files.readString(file));
        }
    }

    @Test
    void mapsReadAndWriteIoExceptionsToMemoryIoError() throws Exception {
        Path file = tempDir.resolve("io-target.json");
        IOException readBoom = new IOException("disk read boom");
        IOException writeBoom = new IOException("disk write boom");
        int[] reads = {0};
        int[] writes = {0};
        List<String> reportedNames = new ArrayList<>();
        List<IOException> reportedCauses = new ArrayList<>();
        ProcedureStore<SmeltCheckpoint.Run> failing = new ProcedureStore<>(
                SmeltCheckpoint.Run.class, 1, SmeltCheckpoint.Run::version, "missing",
                p -> { reads[0]++; throw readBoom; },
                (p, json) -> { writes[0]++; throw writeBoom; },
                (name, cause) -> { reportedNames.add(name); reportedCauses.add(cause); });

        ApiFailure readError = assertThrows(ApiFailure.class, () -> failing.read(file));
        assertEquals("memory_io_error", readError.reason());
        assertEquals("Could not access io-target.json. See the game log.", readError.getMessage());
        assertEquals(1, reads[0]);
        assertEquals(0, writes[0]);
        assertEquals(List.of("io-target.json"), reportedNames);
        assertSame(readBoom, reportedCauses.get(0));

        ApiFailure writeError = assertThrows(ApiFailure.class, () -> failing.write(file, sampleSmelt()));
        assertEquals("memory_io_error", writeError.reason());
        assertEquals("Could not access io-target.json. See the game log.", writeError.getMessage());
        assertEquals(1, writes[0]);
        assertEquals(List.of("io-target.json", "io-target.json"), reportedNames);
        assertSame(writeBoom, reportedCauses.get(1));

        Path directory = Files.createDirectory(tempDir.resolve("dir-as-file.json"));
        List<String> realNames = new ArrayList<>();
        List<IOException> realCauses = new ArrayList<>();
        ProcedureStore<CollectCheckpoint.Run> realCollect = new ProcedureStore<>(
                CollectCheckpoint.Run.class, 1, CollectCheckpoint.Run::version,
                "No collection with this ID in the current world",
                WorldMemoryFiles::read, WorldMemoryFiles::write,
                (name, cause) -> { realNames.add(name); realCauses.add(cause); });
        ProcedureStore<SmeltCheckpoint.Run> realSmelt = new ProcedureStore<>(
                SmeltCheckpoint.Run.class, 1, SmeltCheckpoint.Run::version,
                "No procedure with this ID in the current world",
                WorldMemoryFiles::read, WorldMemoryFiles::write,
                (name, cause) -> { realNames.add(name); realCauses.add(cause); });

        ApiFailure realReadError = assertThrows(ApiFailure.class, () -> realCollect.read(directory));
        assertEquals("memory_io_error", realReadError.reason());
        assertEquals("Could not access dir-as-file.json. See the game log.", realReadError.getMessage());

        ApiFailure realWriteError = assertThrows(ApiFailure.class, () -> realSmelt.write(directory, sampleSmelt()));
        assertEquals("memory_io_error", realWriteError.reason());
        assertEquals("Could not access dir-as-file.json. See the game log.", realWriteError.getMessage());
        assertEquals(List.of("dir-as-file.json", "dir-as-file.json"), realNames);
        assertEquals(2, realCauses.size());
        try (Stream<Path> entries = Files.list(tempDir)) {
            assertFalse(entries.anyMatch(p -> p.getFileName().toString().endsWith(".tmp")));
        }
    }
}
