package com.neurobridge.script;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ScriptPreviewTest {
    @Test
    void emptyAndNullBecomeEmptyString() {
        assertEquals("", ScriptPreview.of(null));
        assertEquals("", ScriptPreview.of(""));
        assertEquals("", ScriptPreview.of("  \n\t "));
    }

    @Test
    void collapsesWhitespaceSoOneLineFitsThePayload() {
        assertEquals("mc.world.findBlocks(\"iron_ore\");",
                ScriptPreview.of("  mc.world.findBlocks(\"iron_ore\");\n"));
        assertEquals("a b c", ScriptPreview.of("a\n\n\tb   c"));
    }

    @Test
    void shortScriptIsKeptVerbatim() {
        String code = "mc.player.forward(2)";
        assertEquals(code, ScriptPreview.of(code));
    }

    @Test
    void longScriptIsCutToTheBudget() {
        String code = "x".repeat(500);
        String preview = ScriptPreview.of(code);
        assertEquals(ScriptPreview.MAX_CHARS + 1, preview.length());
        assertTrue(preview.endsWith("…"));
    }

    @Test
    void surrogatePairsAreNotSplit() {
        String code = "a".repeat(119) + "😀" + "b";
        assertEquals("a".repeat(119) + "…", ScriptPreview.of(code));
    }

    @Test
    void wholeSurrogatePairSurvivesWhenItFits() {
        String code = "a".repeat(118) + "😀" + "b";
        String preview = ScriptPreview.of(code);
        assertTrue(preview.contains("😀"));
    }

    @Test
    void aLongResultIsCutToTheResultBudget() {
        String result = "y".repeat(2_000);
        String preview = ScriptPreview.of(result, ScriptPreview.RESULT_MAX_CHARS);
        assertEquals(ScriptPreview.RESULT_MAX_CHARS + 1, preview.length());
        assertTrue(preview.endsWith("\u2026"));
    }
}
