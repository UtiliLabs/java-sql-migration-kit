package io.utililabs.jsm.sql;

import java.math.BigInteger;

/** Storage ranges are distinct from CAST grammar and from JDBC exposure. */
enum IntegerType {
    SMALLINT(16), INTEGER(32), BIGINT(64),
    TINYINT(8), MEDIUMINT(24),
    UNSIGNED_TINYINT(8,true), UNSIGNED_SMALLINT(16,true), UNSIGNED_MEDIUMINT(24,true),
    UNSIGNED_INTEGER(32,true), UNSIGNED_BIGINT(64,true);

    final boolean unsigned;
    private final BigInteger min,max;
    private final NumericRange bounds;

    IntegerType(int bits) { this(bits,false); }

    IntegerType(int bits,boolean unsigned) {
        this.unsigned=unsigned;
        min=unsigned?BigInteger.ZERO:BigInteger.ONE.shiftLeft(bits-1).negate();
        max=BigInteger.ONE.shiftLeft(unsigned?bits:bits-1).subtract(BigInteger.ONE);
        bounds=new NumericRange(new java.math.BigDecimal(min),new java.math.BigDecimal(max),0);
    }

    boolean contains(BigInteger value) {
        return value == null || value.compareTo(min) >= 0 && value.compareTo(max) <= 0;
    }

    java.sql.JDBCType jdbcType() {
        switch (this) {
            case TINYINT: case UNSIGNED_TINYINT: return java.sql.JDBCType.TINYINT;
            case SMALLINT: case UNSIGNED_SMALLINT: return java.sql.JDBCType.SMALLINT;
            case MEDIUMINT: case UNSIGNED_MEDIUMINT: case INTEGER: case UNSIGNED_INTEGER:
                return java.sql.JDBCType.INTEGER;
            case BIGINT: case UNSIGNED_BIGINT: return java.sql.JDBCType.BIGINT;
            default: throw new IllegalStateException("INTEGER_JDBC_TYPE_REQUIRED");
        }
    }

    // Summarize the non-null values before discarding sensitive bounds and
    // alternatives. A fractional interval cannot justify an integer getter.
    static IntegerType signedReceiver(NumericRange range) {
        // Compare bounded decimals before attempting integral conversion. An
        // exponent alone must never allocate a correspondingly large integer.
        if (range==null || range.min.compareTo(range.max)>0 || !BIGINT.encloses(range) ||
                !range.exactAtScale(0) || !integral(range.min) || !integral(range.max)) return null;
        if (TINYINT.encloses(range)) return TINYINT;
        if (SMALLINT.encloses(range)) return SMALLINT;
        return INTEGER.encloses(range)?INTEGER:BIGINT;
    }

    boolean encloses(NumericRange range) {
        return range.min.compareTo(bounds.min)>=0 && range.max.compareTo(bounds.max)<=0;
    }

    boolean accepts(java.math.BigDecimal value) {
        return value!=null && value.compareTo(bounds.min)>=0 && value.compareTo(bounds.max)<=0 && integral(value);
    }

    static boolean integral(java.math.BigDecimal value) {
        return value.scale()<=0 || value.stripTrailingZeros().scale()<=0;
    }

    boolean quotientOperand() { return this==INTEGER || this==BIGINT; }

    boolean covers(IntegerType other) {
        return other!=null && contains(other.min) && contains(other.max);
    }
    NumericRange range() { return bounds; }
    int decimalDigits() { return max.toString().length(); }

    private static IntegerType standard(String word) {
        if ("SMALLINT".equals(word)) return SMALLINT;
        if ("INT".equals(word) || "INTEGER".equals(word)) return INTEGER;
        if ("BIGINT".equals(word)) return BIGINT;
        return null;
    }

    static IntegerType resolve(Dialect db,String spelling) {
        if (spelling==null) return null;
        spelling=Token.keyword(spelling);
        if (db.has(Dialect.Feature.SIGNED_CAST))
            return "SIGNED".equals(spelling)?BIGINT:"UNSIGNED".equals(spelling)?UNSIGNED_BIGINT:null;
        if (db==Dialect.SQLSERVER && "TINYINT".equals(spelling)) return UNSIGNED_TINYINT;
        return db==Dialect.POSTGRESQL || db==Dialect.SQLSERVER?standard(spelling):null;
    }

    static IntegerType column(Dialect db,String nativeType) {
        if (nativeType==null || db.has(Dialect.Feature.NUMBER_INTEGER)) return null;
        nativeType=Token.keyword(nativeType);
        if (db==Dialect.POSTGRESQL) {
            if (nativeType.equals("INT2")) return SMALLINT;
            if (nativeType.equals("INT4")) return INTEGER;
            if (nativeType.equals("INT8")) return BIGINT;
        }
        if (db==Dialect.SQLSERVER && nativeType.equals("TINYINT")) return UNSIGNED_TINYINT;
        if (!db.has(Dialect.Feature.SIGNED_CAST)) return standard(nativeType);
        String name=nativeType;
        boolean positive=name.endsWith(" UNSIGNED");
        if (positive) name=name.substring(0,name.length()-9);
        switch (name) {
            case "TINYINT": return positive?UNSIGNED_TINYINT:TINYINT;
            case "SMALLINT": return positive?UNSIGNED_SMALLINT:SMALLINT;
            case "MEDIUMINT": return positive?UNSIGNED_MEDIUMINT:MEDIUMINT;
            case "INT": case "INTEGER": return positive?UNSIGNED_INTEGER:INTEGER;
            case "BIGINT": return positive?UNSIGNED_BIGINT:BIGINT;
            default: return null;
        }
    }

    String columnSpelling(Dialect db) {
        if (db==Dialect.SQLSERVER && this==UNSIGNED_TINYINT) return "TINYINT";
        String word=unsigned?name().substring("UNSIGNED_".length())+" UNSIGNED":name();
        return column(db,word)==this?word:null;
    }

    String spelling(Dialect db) {
        if (db.has(Dialect.Feature.SIGNED_CAST))
            return this==BIGINT?"SIGNED":this==UNSIGNED_BIGINT?"UNSIGNED":null;
        if (db==Dialect.SQLSERVER && this==UNSIGNED_TINYINT) return "TINYINT";
        return resolve(db,name())==this?name():null;
    }
}
