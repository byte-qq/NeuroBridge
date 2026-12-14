package com.neurobridge.script;

/** Per-call budgets shared by the two argument readers. */
public final class ScriptLimits {
    private ScriptLimits() {}

    public static final int ARGUMENTS = 64;
    public static final int DEPTH = 16;
    // 2048 block rows plus 2048 keepClear rows require over 18k nodes.
    public static final int NODES = 24576;
    public static final int CHARACTERS = 262144;
}
