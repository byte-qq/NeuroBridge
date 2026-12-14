package com.neurobridge.script;

import com.neurobridge.api.ApiFailure;
import java.util.Map;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(20)
class GraalBackendTest {
    private static final GraalBackend backend = new GraalBackend(Map.of(
            "mc.player.getPos", args -> Map.of("x",3,"y",5,"z",7),
            "mc.inv.hasItem", args -> { throw new ApiFailure("no_world","Нет мира"); },
            "mc.log", args -> args[0],
            "mc.inv.getItemInSlot", args -> null,
            "mc.inv.getAllItems", args -> args,
            "mc.world.getNearbyEntities", args -> {
                var obj = new com.google.gson.JsonObject();
                obj.addProperty("distance", 0.45f);
                obj.add("optional", com.google.gson.JsonNull.INSTANCE);
                return java.util.List.of(obj);
            },
            "mc.inv.getItemInHand", args -> args.length == 0 ? "missing" :
                    args[0] == ScriptUndefined.VALUE ? "undefined" : args[0] == null ? "null" : "value"
    ), 10000);

    @BeforeAll static void start() { backend.initialize(); }
    @Test void warmupSharesEngineButNeverRunsGameActions() throws Throwable {
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        try (var test = new GraalBackend(Map.of("mc.log", args -> calls.incrementAndGet()), 10000)) {
            var first = test.warmUpAsync();
            var second = test.warmUpAsync();
            assertEquals(first.toCompletableFuture().get(15, TimeUnit.SECONDS),
                    second.toCompletableFuture().get(15, TimeUnit.SECONDS));
            assertEquals(0, calls.get());
            try (var run = test.session(true, () -> {})) {
                assertEquals("1", run.evaluate("mc.log('ready')"));
            }
        }
    }
    @AfterAll static void finish() { backend.close(); }

    private static String eval(String code) throws Throwable {
        try (var s = backend.session(true, () -> {})) { return s.evaluate(code); }
    }

    @Test void validateOnlyAndIsolateTrustedLocalMode() throws Throwable {
        backend.validate("ok", "throw Error('must not execute')");
        assertThrows(IllegalArgumentException.class, () -> backend.validate("bad", "if ("));
        try (var local = backend.session(false, () -> {})) {
            assertEquals("42", local.evaluate("Java.type('java.lang.Integer').parseInt('42')"));
        }
        assertEquals("undefined", eval("typeof Java"));
    }

    @Test void isolatedRealmsAndSafeGlobals() throws Throwable {
        assertEquals("42",eval("var leaked=42; leaked"));
        assertEquals("true", eval("""
                [typeof leaked,typeof Java,typeof Packages,typeof load,typeof read,typeof quit,
                 typeof Polyglot,typeof require,typeof process,typeof mc.log.getClass,
                 typeof exit,typeof print,typeof Graal,typeof loadWithNewGlobal,typeof readbuffer]
                 .every(t=>t==='undefined') && mc===game && mc===minecraft && br===baritone
                """));
    }

    @Test void guestDataAndFailures() throws Throwable {
        assertEquals("3,5,7",eval("Object.values(mc.player.getPos()).sort().join(',')"));
        assertEquals("false:no_world:Нет мира",eval("""
                const r=mc.inv.hasItem("x"); [r.ok,r.reason,r.detail].join(':')
                """));
        assertEquals("a 42 undefined null",eval("mc.log('a',42,undefined,null)"));
        assertEquals("",eval("null"));
        assertEquals("",eval("undefined"));
        assertEquals("[object Object]",eval("({a:1})"));
    }

    @Test void snapshotsPreserveTypesAndOrder() throws Throwable {
        assertEquals("missing,undefined,null,true", eval("""
                const f = mc.inv.getItemInHand;
                [f(),f(undefined),f(null),mc.inv.getItemInSlot(-1)===null].join(',')
                """));
        assertEquals("[{\"b\":[null,true,{},[]],\"a\":\"ёж\"}]", eval("""
                JSON.stringify(mc.inv.getAllItems({b:[null,true,{},[]],a:'ёж'}))
                """));
    }

    @Test void preserveFloatThresholdAndExplicitNull() throws Throwable {
        assertEquals("true", eval("""
                const boat = mc.world.getNearbyEntities()[0];
                boat.distance === 0.44999998807907104 && boat.distance < 0.45 && boat.optional === null
                """));
    }

    @Test void fullBuildArgumentBudget() throws Throwable {
        assertEquals("2048,2048", eval("""
                const blocks=[], clear=[];
                for (let i=0; i<2048; i++) {
                    blocks.push([i%64,0,Math.floor(i/64),'minecraft:stone']);
                    clear.push([i%64,1,Math.floor(i/64)]);
                }
                const data=mc.inv.getAllItems([0,64,0],blocks,clear);
                [data[1].length,data[2].length].join(',')
                """));
    }

    @Test void exactArgumentLimits() throws Throwable {
        assertEquals("64",eval("mc.inv.getAllItems(...Array(64).fill(1)).length"));
        assertEquals("24575",eval("mc.inv.getAllItems(Array(24575).fill(1))[0].length"));
        assertEquals("262144",eval("mc.inv.getAllItems('x'.repeat(262144))[0].length"));
        assertEquals("1",eval("mc.inv.getAllItems(" + "[".repeat(16) + "0" + "]".repeat(16) + ").length"));
        for (String value : new String[]{"...Array(65).fill(1)", "Array(24576).fill(1)",
                "'x'.repeat(262144),'y'", "[".repeat(17) + "0" + "]".repeat(17)}) {
            assertThrows(RuntimeException.class, () -> eval("mc.inv.getAllItems(" + value + ")"), value);
        }
    }

    @Test void rejectOversizedOrUnsupportedInputsBeforeDispatch() throws Throwable {
        for (String value : new String[]{"Array(24577)", "'x'.repeat(262145)", "function(){}",
                "NaN", "Infinity", "(()=>{let a={};a.self=a;return a})()"}) {
            assertThrows(RuntimeException.class, () -> eval("mc.inv.getAllItems(" + value + ")"), value);
        }
    }

    @Test void cancelBeforeEnterDoesNotPoisonNextRun() throws Throwable {
        try (var s = backend.session(true, () -> {})) {
            s.cancel();
            s.cancel();
            assertThrows(CancellationException.class, () -> s.evaluate("while(true){}"));
        }
        assertEquals("42",eval("6*7"));
    }

    @Test void twoCancellationsWakeBlockingHostCall() throws Exception {
        var entered = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        try (var runtime = new GraalBackend(Map.of("mc.waitTick", args -> {
            entered.countDown();
            try { Thread.sleep(8000); }
            catch (InterruptedException stopped) { interrupted.countDown(); }
            return null;
        }), 10000)) {
            var session = runtime.session(true, () -> {});
            var pool = Executors.newFixedThreadPool(3);
            try {
                var result = pool.submit(() -> {
                    try (session) { session.evaluate("mc.waitTick(); while(true){}"); }
                    catch (CancellationException expected) { return true; }
                    catch (Throwable failure) { throw new AssertionError(failure); }
                    return false;
                });
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                var a = pool.submit(session::cancel);
                var b = pool.submit(session::cancel);
                a.get(2, TimeUnit.SECONDS);
                b.get(2, TimeUnit.SECONDS);
                assertTrue(interrupted.await(2, TimeUnit.SECONDS));
                assertTrue(result.get(2, TimeUnit.SECONDS));
            } finally {
                session.cancel();
                pool.shutdownNow();
            }
        }
    }

    @Test void runawayGuestIsStopped() throws Throwable {
        try (var shortLimit = new GraalBackend(Map.of("mc.inv.getAllItems", a -> true,
                "mc.time", a -> System.currentTimeMillis()), 200)) {
            shortLimit.initialize();
            try (var s = shortLimit.session(true, () -> {})) {
                var ex = assertThrows(CancellationException.class, () -> s.evaluate("while(true){}"));
                assertTrue(ex.getMessage().contains("time slice"));
            }
            try (var s = shortLimit.session(true, () -> {})) {
                assertThrows(CancellationException.class,
                        () -> s.evaluate("mc.inv.getAllItems({get x(){while(true){}}})"));
            }
            for (String code : new String[]{"while(true){mc.time()}", "({toString(){while(true){}}})"}) {
                try (var s = shortLimit.session(true, () -> {})) {
                    var error = assertThrows(CancellationException.class, () -> s.evaluate(code));
                    assertTrue(error.getMessage().contains("time slice"));
                }
            }
            try (var s = shortLimit.session(true, () -> {})) {
                assertEquals("ok",s.evaluate("'ok'"));
            }
        }
    }
}
