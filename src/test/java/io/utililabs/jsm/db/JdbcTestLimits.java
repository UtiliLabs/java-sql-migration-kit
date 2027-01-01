package io.utililabs.jsm.db;

/** Independent JDBC test bounds. Excluded from the product artifact. */
public final class JdbcTestLimits {
    public static final JdbcTestLimits DEFAULT=new JdbcTestLimits(30,100000,268435456);
    public final int timeoutSeconds,rows,bytes;

    public JdbcTestLimits(int timeoutSeconds,int rows,int bytes) {
        if (timeoutSeconds<1 || rows<1 || bytes<1) throw new IllegalArgumentException("Invalid JDBC test bounds");
        this.timeoutSeconds=timeoutSeconds;
        this.rows=rows;
        this.bytes=bytes;
    }
}
