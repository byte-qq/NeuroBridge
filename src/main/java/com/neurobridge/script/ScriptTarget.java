package com.neurobridge.script;

import com.neurobridge.api.ApiFailure;

/** Persist the interpreter and API contract, never a live engine or context. */
public record ScriptTarget(String engine, int contract) {
    public static final ScriptTarget JAVA = new ScriptTarget("java", 1);
    public static final ScriptTarget RHINO = new ScriptTarget("rhino", 1);
    public static final ScriptTarget GRAAL = new ScriptTarget("graaljs", 1);
    public static ScriptTarget selected() { return GRAAL; }

    public ScriptBackend requireBackend() {
        // Never replay a pinned legacy journal under different JS semantics.
        if (GRAAL.equals(this)) return ScriptBackend.DEFAULT;
        throw new ApiFailure("engine_unavailable", "Unavailable script engine or contract: " + engine + "/" + contract);
    }
}
