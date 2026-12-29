package com.neurobridge.mcp;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.graalvm.polyglot.Context;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static com.neurobridge.mcp.SmeltCheckpoint.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SmeltProcedureTest {
    @TempDir Path tempDir;

    private static Run run() {
        return new Run(1, UUID.randomUUID(), UUID.randomUUID(), "minecraft:overworld",
                new Parameters(new Point(0, 64, 0), new Point(1, 64, 0), new Point(2, 64, 0), 16),
                Stage.WITHDRAW, 0, 0, 0, 0, null);
    }

    private static JsonObject evalFurnace(Stage stage, String canInteractJs, String interactBlockJs) {
        String script = SmeltProcedure.furnaceScript("minecraft:overworld", new Point(1, 64, 0), stage, 16);
        String harness = """
                var _open = false, _clicks = 0, _furnaceCalls = 0, _closed = 0, _denyBucket = null, _action = null;
                var mc = {
                  world: { getDimension: function() { return 'minecraft:overworld'; } },
                  gui: {
                    isOpen: function() { return _open; },
                    close: function() { _open = false; _closed++; return {ok:true}; }
                  },
                  player: {
                    canInteract: function() { return %s; },
                    interactBlock: function(x, y, z, deny) {
                      _clicks++;
                      _denyBucket = deny;
                      var res = %s;
                      if (res.ok) _open = true;
                      return res;
                    }
                  },
                  inv: {
                    furnaceLoad: function(inp, cnt, fuel, fcnt) {
                      _furnaceCalls++;
                      _action = 'load:' + inp + ':' + cnt + ':' + fuel + ':' + fcnt;
                      return {ok:true};
                    },
                    furnaceTake: function() {
                      _furnaceCalls++;
                      _action = 'take';
                      return {ok:true};
                    }
                  },
                  waitTick: function() {}
                };
                var _out = JSON.parse(%s);
                JSON.stringify({out:_out, clicks:_clicks, furnaceCalls:_furnaceCalls, closed:_closed, denyBucket:_denyBucket === true, action:_action});
                """.formatted(canInteractJs, interactBlockJs, script);
        try (Context ctx = Context.newBuilder("js").build()) {
            return JsonParser.parseString(ctx.eval("js", harness).asString()).getAsJsonObject();
        }
    }

    @Test
    void requiresMatchingDeltasBeforeAdvancing() {
        var before = new Evidence(0, 0, 16, 0, 0, 0);
        var run = run().withIntent(before);
        assertEquals(0, confirmedDelta(run, before, new Evidence(12, 0, 16, 0, 0, 0)));
        assertEquals(12, confirmedDelta(run, before, new Evidence(12, 0, 4, 0, 0, 0)));
        run = run.confirm(12);
        assertEquals(Stage.WITHDRAW, run.stage());
        assertEquals(4, run.remaining());
        assertNull(run.pending());
        assertEquals(Stage.LOAD, run.confirm(4).stage());
    }

    @Test
    void reconcilesLoadingEvenWhenTheFurnaceHasStartedWorking() {
        var run = run().confirm(16);
        var before = new Evidence(16, 0, 0, 0, 0, 0);
        var after = new Evidence(0, 0, 0, 15, 1, 0);
        assertEquals(16, confirmedDelta(run, before, after));
        assertEquals(Stage.COLLECT, run.confirm(16).stage());
    }

    @Test
    void reconcilesUnchangedTransferWithoutAdvancing() {
        var before = new Evidence(0, 0, 16, 0, 0, 0);
        var run = run();
        assertEquals(run, run.withIntent(before).reconcile(before));
    }

    @Test
    void reconcilesPartialTransferOnlyWhenBothSidesAgree() {
        var run = run().withIntent(new Evidence(0, 0, 16, 0, 0, 0));
        assertSame(run, run.reconcile(new Evidence(3, 0, 16, 0, 0, 0)));
        var reconciled = run.reconcile(new Evidence(3, 0, 13, 0, 0, 0));
        assertEquals(3, reconciled.withdrawn());
        assertEquals(Stage.WITHDRAW, reconciled.stage());
        assertNull(reconciled.pending());
        assertSame(reconciled, reconciled.reconcile(new Evidence(3, 0, 13, 0, 0, 0)));
    }

    @Test
    void furnaceScriptGuardsHandBeforeAndDuringInteractBlockForBothStages() {
        for (Stage stage : List.of(Stage.LOAD, Stage.COLLECT)) {
            // Preserve canInteract failure without clicking.
            JsonObject reachFail = evalFurnace(stage, "{ok:false,reason:'out_of_reach',hand:{mainUnsafe:false}}", "{ok:true}");
            assertFalse(reachFail.getAsJsonObject("out").get("attempted").getAsBoolean());
            assertEquals("out_of_reach", reachFail.getAsJsonObject("out").get("reason").getAsString());
            assertEquals(0, reachFail.get("clicks").getAsInt());
            assertEquals(0, reachFail.get("furnaceCalls").getAsInt());

            // Missing, malformed, or unsafe hand signal blocks before interactBlock.
            for (String signal : List.of(
                    "{ok:true}",
                    "{ok:true,hand:{}}",
                    "{ok:true,hand:{mainUnsafe:'false'}}",
                    "{ok:true,hand:{mainUnsafe:true}}"
            )) {
                JsonObject refused = evalFurnace(stage, signal, "{ok:true}");
                assertFalse(refused.getAsJsonObject("out").get("attempted").getAsBoolean(), stage + " " + signal);
                assertEquals("unsafe_hand", refused.getAsJsonObject("out").get("reason").getAsString(), stage + " " + signal);
                assertEquals(0, refused.get("clicks").getAsInt(), stage + " " + signal);
                assertEquals(0, refused.get("furnaceCalls").getAsInt(), stage + " " + signal);
            }

            // Safe precheck followed by Java click-tick refusal propagates unsafe_hand with attempted:false.
            JsonObject race = evalFurnace(stage, "{ok:true,hand:{mainUnsafe:false}}", "{ok:false,reason:'unsafe_hand'}");
            assertFalse(race.getAsJsonObject("out").get("attempted").getAsBoolean());
            assertEquals("unsafe_hand", race.getAsJsonObject("out").get("reason").getAsString());
            assertEquals(1, race.get("clicks").getAsInt());
            assertTrue(race.get("denyBucket").getAsBoolean());
            assertEquals(0, race.get("furnaceCalls").getAsInt());

            // Refusal clears pending intent and leaves stage/progress untouched.
            Run active = stage == Stage.LOAD ? run().confirm(16) : run().confirm(16).confirm(16);
            Run withIntent = active.withIntent(new Evidence(16, 0, 0, 0, 0, 0));
            Path file = tempDir.resolve(stage.name().toLowerCase() + ".json");
            SmeltProcedure.Result blocked = SmeltProcedure.rejectUnattempted(file, withIntent, race.getAsJsonObject("out"));
            assertEquals("blocked", blocked.event());
            assertEquals("unsafe_hand", blocked.detail());
            assertEquals(stage, blocked.stage());
            assertNull(blocked.pending());
            assertEquals(active.loaded(), blocked.loaded());
            assertEquals(active.collected(), blocked.collected());
            assertNull(SmeltProcedure.STORE.read(file).pending());

            // Normal safe opening passes denyBucket=true and performs the stage action.
            JsonObject ok = evalFurnace(stage, "{ok:true,hand:{mainUnsafe:false}}", "{ok:true}");
            assertTrue(ok.getAsJsonObject("out").get("attempted").getAsBoolean());
            assertFalse(ok.getAsJsonObject("out").get("rejected").getAsBoolean());
            assertEquals(1, ok.get("clicks").getAsInt());
            assertTrue(ok.get("denyBucket").getAsBoolean());
            assertEquals(1, ok.get("furnaceCalls").getAsInt());
            assertEquals(1, ok.get("closed").getAsInt());
            assertEquals(stage == Stage.LOAD ? "load:minecraft:raw_iron:16:minecraft:coal:2" : "take",
                    ok.get("action").getAsString());
        }
    }
}
