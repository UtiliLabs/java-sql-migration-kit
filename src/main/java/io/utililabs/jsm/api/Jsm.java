package io.utililabs.jsm.api;

/** Entry point for offline SQL migration. */
public final class Jsm {
    private Jsm() {}
    /**
     * Creates an independent session. Use try-with-resources to close it.
     * @return a new session with no shared project state
     */
    public static JsmSession open() { return new JsmSession(); }
}
