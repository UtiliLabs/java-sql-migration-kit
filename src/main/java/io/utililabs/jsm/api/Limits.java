package io.utililabs.jsm.api;

import io.utililabs.jsm.internal.InputSnapshot.InvalidInput;

/** Immutable per-run resource bounds. Values are never taken from the OS encoding or processor defaults. */
public final class Limits {
    /** Worker, file count, byte size, discovery depth, parse depth, variant and time budgets. */
    public final int threads, maxFiles, maxFileBytes, maxDepth, maxParseDepth, maxVariants, statementTimeoutSeconds;
    private Limits(Builder b) {
        threads=positive(b.threads,256); maxFiles=positive(b.maxFiles,Integer.MAX_VALUE);
        maxFileBytes=positive(b.maxFileBytes,Integer.MAX_VALUE-8); maxDepth=positive(b.maxDepth,4096);
        maxParseDepth=positive(b.maxParseDepth,4096); maxVariants=positive(b.maxVariants,65536);
        statementTimeoutSeconds=positive(b.statementTimeoutSeconds,86400);
    }
    private static int positive(int n,int max) {
        if (n<1 || n>max) throw new InvalidInput("Resource limit outside supported range");
        return n;
    }
    /**
     * Start with the default per-run budgets.
     * @return a new builder
     */
    public static Builder builder() { return new Builder(); }
    /** Mutable per-request settings. Range checks run on build. */
    public static final class Builder {
        /** Start a fresh builder with the same defaults as the static factory. */
        public Builder() {}

        private int threads=4,maxFiles=100000,maxFileBytes=16777216,maxDepth=128,maxParseDepth=256,maxVariants=256,
                statementTimeoutSeconds=30;
        /**
         * Set the maximum number of workers.
         * @param n 1 to 256, default 4
         * @return this builder
         */
        public Builder threads(int n){threads=n;return this;}
        /**
         * Limit the input file count.
         * @param n positive count, default 100000
         * @return this builder
         */
        public Builder maxFiles(int n){maxFiles=n;return this;}
        /**
         * Bound a single input, including directly supplied UTF-8 SQL.
         * @param n 1 to 2147483639 bytes, default 16777216
         * @return this builder
         */
        public Builder maxFileBytes(int n){maxFileBytes=n;return this;}
        /**
         * Limit directory traversal under each root.
         * @param n 1 to 4096 levels, default 128
         * @return this builder
         */
        public Builder maxDepth(int n){maxDepth=n;return this;}
        /**
         * Limit nested syntax traversal.
         * @param n 1 to 4096 levels, default 256
         * @return this builder
         */
        public Builder maxParseDepth(int n){maxParseDepth=n;return this;}
        /**
         * Limit dynamic SQL alternatives.
         * @param n 1 to 65536 variants, default 256
         * @return this builder
         */
        public Builder maxVariants(int n){maxVariants=n;return this;}
        /**
         * Set the time budget for a single SQL statement.
         * @param n 1 to 86400 seconds, default 30
         * @return this builder
         */
        public Builder statementTimeoutSeconds(int n){statementTimeoutSeconds=n;return this;}
        /**
         * Validate every limit before starting a run.
         * @return immutable budgets
         * @throws IllegalArgumentException if a value is outside its supported range
         */
        public Limits build(){return new Limits(this);}
    }
}
