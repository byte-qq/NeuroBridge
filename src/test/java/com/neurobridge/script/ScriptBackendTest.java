package com.neurobridge.script;

import java.util.concurrent.CancellationException;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ScriptBackendTest {
    // The full bindings initialize Minecraft and are tested by the Forge probe.
    private final ScriptBackend backend = ScriptBackend.DEFAULT;

    @Test void validationDoesNotExecute() {
        backend.validate("ok", "throw Error('must not run')");
        assertThrows(IllegalArgumentException.class, () -> backend.validate("bad", "if ("));
    }

    @Test void cancelledRunCannotCancelReplacement() throws Throwable {
        try (var old = backend.session(true, () -> {});
             var next = backend.session(true, () -> {})) {
            old.cancel();
            old.cancel();
            assertThrows(CancellationException.class, () -> old.evaluate("42"));
            assertEquals("42", next.evaluate("21 * 2"));
        }
    }

    @Test void exposesOnlyExpectedBindingsAndIsolatesGlobals() throws Throwable {
        backend.initialize();
        try (var local = backend.session(false, () -> {})) {
            assertEquals("function", local.evaluate("var leaked = 1; typeof Java.type"));
        }
        try (var restricted = backend.session(true, () -> {})) {
            assertEquals("true", restricted.evaluate("""
                typeof leaked === 'undefined' && typeof Java === 'undefined' &&
                typeof Packages === 'undefined' && typeof mc.waitTick === 'function'
                """));
        }
    }

    @Test void observerInterruptsGuestLoop() {
        var count = new java.util.concurrent.atomic.AtomicInteger();
        try (var session = backend.session(true, () -> {
            if (count.incrementAndGet() > 1) throw new CancellationException();
        })) {
            assertThrows(CancellationException.class, () -> session.evaluate("mc.time()"));
        }
    }
}
