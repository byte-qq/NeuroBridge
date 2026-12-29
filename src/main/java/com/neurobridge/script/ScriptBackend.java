package com.neurobridge.script;

/** One session per run. Only cancel may be called off the script worker. */
public interface ScriptBackend {
    GraalBackend DEFAULT = new GraalBackend();

    void initialize() throws Exception;
    void validate(String name, String code);
    Session session(boolean restricted, Runnable checkBudget);

    interface Session extends AutoCloseable {
        String evaluate(String code) throws Throwable;
        /** Must not block the caller or touch a different session. */
        void cancel();
        @Override void close();
    }
}
