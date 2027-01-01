package io.utililabs.jsm.sql;

import java.util.*;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import net.sf.jsqlparser.statement.create.table.ColDataType;

/** Declared type evidence. Unknown precision/length is represented explicitly and never treated as zero. */
final class SqlType {
    enum Family { SIGNED_INTEGER, UNSIGNED_INTEGER, EXACT_DECIMAL, APPROXIMATE, LOGICAL, CHARACTER, BINARY, DATE, TIME, TIMESTAMP, UNKNOWN }
    enum Zone {
        NONE, WITH_ZONE, LOCAL_ZONE, OFFSET, ORACLE_ZONE, ORACLE_LOCAL, TIBERO_ZONE, TIBERO_LOCAL, UNKNOWN
    }
    static final SqlType UNRESOLVED_COLUMN=new SqlType("",Family.UNKNOWN,null,null,null,null,null,Zone.UNKNOWN,false);
    final String nativeName;
    final Family family;
    final IntegerType integer;
    final Integer precision, scale, length, fractionDigits;
    final Zone zone;
    final boolean fixedWidth,implicitFraction;
    // Result-only evidence. Never relax a column, argument or storage domain.
    final boolean singleByteResult;
    final DialectProfile.TextWidth textWidth;

    private SqlType(String name,Family family,IntegerType integer,Integer precision,Integer scale,Integer length,
                    Integer fractionDigits,Zone zone,boolean fixedWidth) {
        this(name,family,integer,precision,scale,length,fractionDigits,zone,fixedWidth,DialectProfile.TextWidth.UNCONFIRMED);
    }

    private SqlType(String name,Family family,IntegerType integer,Integer precision,Integer scale,Integer length,
                    Integer fractionDigits,Zone zone,boolean fixedWidth,DialectProfile.TextWidth textWidth) {
        this(name,family,integer,precision,scale,length,fractionDigits,zone,fixedWidth,textWidth,false);
    }

    private SqlType(String name,Family family,IntegerType integer,Integer precision,Integer scale,Integer length,
                    Integer fractionDigits,Zone zone,boolean fixedWidth,DialectProfile.TextWidth textWidth,boolean implicitFraction) {
        this(name,family,integer,precision,scale,length,fractionDigits,zone,fixedWidth,textWidth,implicitFraction,false);
    }

    private SqlType(String name,Family family,IntegerType integer,Integer precision,Integer scale,Integer length,
                    Integer fractionDigits,Zone zone,boolean fixedWidth,DialectProfile.TextWidth textWidth,
                    boolean implicitFraction,boolean singleByteResult) {
        this.singleByteResult=singleByteResult;
        this.implicitFraction=implicitFraction;
        this.nativeName=name; this.family=family; this.integer=integer; this.precision=precision; this.scale=scale;
        this.length=length; this.fractionDigits=fractionDigits; this.zone=zone; this.fixedWidth=fixedWidth;
        this.textWidth=textWidth;
    }

    static SqlType declared(ColDataType ast,Dialect db) {
        return declared(ast,db,false);
    }

    static SqlType declaredColumn(ColDataType ast,Dialect db) {
        return declared(ast,db,true);
    }

    private static SqlType declared(ColDataType ast,Dialect db,boolean column) {
        if (ast==null || ast.getDataType()==null)
            return new SqlType("",Family.UNKNOWN,null,null,null,null,null,Zone.UNKNOWN,false);
        String name=Token.keyword(ast.getDataType());
        List<String> args=ast.getArgumentsStringList();
        Integer first=integerArgument(args,0),second=integerArgument(args,1);
        if (!column && (args==null || args.isEmpty())) {
            SqlType logical=logicalResult(db);
            if (logical!=null && logical.nativeName.equals(name)) return logical;
        }
        SqlType type=declared(name,first,second,db);
        if (!column && (args==null || args.isEmpty()) && type.temporal()) {
            Integer digits=db.implicitFraction(name);
            // PostgreSQL leaves the typmod open. Its civil values still have microsecond resolution.
            if (db==Dialect.POSTGRESQL && ("TIME".equals(name) || "TIMESTAMP".equals(name))) digits=6;
            if (digits!=null) return new SqlType(name,type.family,null,null,null,null,digits,type.zone,false,type.textWidth,true);
        }
        if (args!=null && !args.isEmpty() && (first==null || args.size()>2 ||
                args.size()==2 && (second==null || type.family!=Family.EXACT_DECIMAL)))
            return new SqlType(name,Family.UNKNOWN,null,null,null,null,null,Zone.UNKNOWN,false);
        if (column && args!=null && args.size()==1 && first!=null && variableBytes(name,first,db))
            return new SqlType(name,Family.BINARY,null,null,null,first,null,Zone.NONE,false);
        if (type.family==Family.EXACT_DECIMAL && args!=null && args.size()==1 && first!=null)
            return decimal(type.nativeName,type.precision,0);
        return type;
    }

    // TYPE_NAME can carry dimensions as well as the JDBC precision/scale
    // fields. This grammar applies only to one metadata value, never SQL.
    private static final java.util.regex.Pattern DIMENSIONS=java.util.regex.Pattern.compile(
            "(TIME|TIMETZ|TIMESTAMP|TIMESTAMPTZ|DATETIME2?|DATETIMEOFFSET|NUMBER|NUMERIC|DECIMAL)[ \\t]*\\([ \\t]*([0-9]{1,4})"+
            "(?:[ \\t]*,[ \\t]*([0-9]{1,4}))?[ \\t]*\\)(?:[ \\t]+(WITH LOCAL TIME ZONE|WITH TIME ZONE|WITHOUT TIME ZONE))?");

    private static final java.util.regex.Pattern CAPACITY=java.util.regex.Pattern.compile(
            "(VARCHAR2?|NCHAR|NVARCHAR2?|CHAR|VARBINARY|RAW)[ \\t]*\\([ \\t]*([0-9]{1,8})(?:[ \\t]+(BYTE|CHAR))?[ \\t]*\\)");

    static SqlType snapshotType(String nativeType,Integer size,Integer fraction,DialectProfile profile) {
        Dialect db=profile.dialect;
        if (nativeType!=null && nativeType.length()<=128 && nativeType.indexOf('(')>=0) {
            java.util.regex.Matcher capacity=CAPACITY.matcher(Token.keyword(nativeType.trim()));
            if (capacity.matches()) {
                String name=capacity.group(1),unit=capacity.group(3);
                int length=Integer.parseInt(capacity.group(2));
                // National widths are not VARCHAR capacities. In particular
                // SQL Server n is a count of byte pairs, not Unicode scalars.
                boolean national=name.equals("NCHAR") || name.equals("NVARCHAR") || name.equals("NVARCHAR2");
                if (unit==null && (national || name.equals("CHAR"))) {
                    if (size!=null && size!=length || fraction!=null && fraction!=0)
                        throw new IllegalArgumentException("SCHEMA_TYPE_DIMENSION_CONFLICT");
                    requireCharacterWidth(name,length,fraction,db,true);
                    return metadata(name,length,null,db);
                }
                boolean bytes=variableBytes(name,length,db);
                boolean text=name.equals("VARCHAR") || name.equals("VARCHAR2") && db.has(Dialect.Feature.VARCHAR2_TYPE);
                if (length>0 && (bytes || text) && (unit==null || text && db==Dialect.ORACLE)) {
                    if (size!=null && size!=length || fraction!=null && fraction!=0)
                        throw new IllegalArgumentException("SCHEMA_TYPE_DIMENSION_CONFLICT");
                    // A length unit does not by itself establish the character encoding.
                    if (unit!=null && profile.textWidth!=DialectProfile.TextWidth.UNCONFIRMED &&
                            unit.equals("BYTE")!=(profile.textWidth==DialectProfile.TextWidth.UTF8_BYTES))
                        throw new IllegalArgumentException("SCHEMA_CHARACTER_DOMAIN_CONFLICT");
                    return metadata(name,length,null,db);
                }
            }
        }
        if (nativeType!=null && nativeType.length()<=128)
            requireCharacterWidth(Token.keyword(nativeType.trim()),size,fraction,db,false);
        return metadata(nativeType,size,fraction,db);
    }

    private static void requireCharacterWidth(String name,Integer length,Integer fraction,Dialect db,boolean bounded) {
        boolean national="NCHAR".equals(name) || "NVARCHAR".equals(name) || "NVARCHAR2".equals(name);
        if (!national && !"CHAR".equals(name)) return;
        if (fraction!=null && fraction!=0) throw new IllegalArgumentException("SCHEMA_TYPE_DIMENSION_CONFLICT");
        if (length!=null && length<=0) throw new IllegalArgumentException("SCHEMA_CHARACTER_DOMAIN_CONFLICT");
        if (national && db==Dialect.SQLSERVER) {
            // An unqualified snapshot can describe NVARCHAR(MAX) via its JDBC capacity.
            boolean large=!bounded && "NVARCHAR".equals(name) && Integer.valueOf(Integer.MAX_VALUE/2).equals(length);
            if ("NVARCHAR2".equals(name) || length!=null && length>4000 && !large)
                throw new IllegalArgumentException("SCHEMA_CHARACTER_DOMAIN_CONFLICT");
        }
    }

    static SqlType metadata(String nativeType,Integer size,Integer fraction,Dialect db) {
        if (nativeType==null || nativeType.length()>128)
            return new SqlType("",Family.UNKNOWN,null,null,null,null,null,Zone.UNKNOWN,false);
        String name=Token.keyword(nativeType.trim());
        SqlType logical=logicalResult(db);
        if (logical!=null && (logical.nativeName.equals(name) || db==Dialect.POSTGRESQL && "BOOL".equals(name)))
            return logical;
        if (name.indexOf('(')>=0) {
            java.util.regex.Matcher descriptor=DIMENSIONS.matcher(name);
            if (descriptor.matches()) {
                String base=descriptor.group(1),second=descriptor.group(3),zone=descriptor.group(4);
                int first=Integer.parseInt(descriptor.group(2));
                if (declared(base,null,null,db).family==Family.EXACT_DECIMAL && zone==null) {
                    int digits=second==null?0:Integer.parseInt(second);
                    if (size!=null && size!=first || fraction!=null && fraction!=digits)
                        throw new IllegalArgumentException("SCHEMA_TYPE_DIMENSION_CONFLICT");
                    return declared(base,first,digits,db);
                }
                // COLUMN_SIZE is a display width for timestamps, never the
                // fractional-second precision. SQL Server TIMESTAMP is binary.
                if (second==null && first<=db.civilTimestampPrecision() &&
                        temporalDescriptor(base,zone,db)) {
                    if (fraction!=null && fraction!=first)
                        throw new IllegalArgumentException("SCHEMA_TYPE_DIMENSION_CONFLICT");
                    name=zone==null?base:base+" "+zone;
                    fraction=first;
                }
            }
        }
        if (db==Dialect.POSTGRESQL && name.equals("TIME WITHOUT TIME ZONE")) name="TIME";
        if (size!=null && variableBytes(name,size,db))
            return new SqlType(name,Family.BINARY,null,null,null,size,null,Zone.NONE,false);
        SqlType base=declared(name,null,null,db);
        // A DATE never has fractional seconds, including dialects whose DATE
        // contains time of day. Contradictory metadata cannot prove a zero scale.
        if (name.equals("DATE") && fraction!=null && fraction!=0)
            return new SqlType(name,base.family,null,null,null,null,null,base.zone,false);
        if (base.family==Family.EXACT_DECIMAL) return declared(name,size,fraction,db);
        if (base.family==Family.CHARACTER) return declared(name,size,null,db);
        if ((base.family==Family.TIME || base.family==Family.TIMESTAMP) && fraction!=null && fraction>=0 && fraction<=9)
            return declared(name,fraction,null,db);
        return base;
    }

    private static boolean temporalDescriptor(String base,String zone,Dialect db) {
        switch (db) {
            case SQLSERVER:
                return zone==null && ("TIME".equals(base) || "DATETIME2".equals(base) || "DATETIMEOFFSET".equals(base));
            case MYSQL: case MARIADB:
                return zone==null && ("TIME".equals(base) || "DATETIME".equals(base) || "TIMESTAMP".equals(base));
            case POSTGRESQL:
                if ("TIMESTAMPTZ".equals(base) || "TIMETZ".equals(base)) return zone==null;
                return ("TIMESTAMP".equals(base) || "TIME".equals(base)) && !"WITH LOCAL TIME ZONE".equals(zone);
            case ORACLE: case TIBERO:
                return "TIMESTAMP".equals(base) && !"WITHOUT TIME ZONE".equals(zone);
            default: return false;
        }
    }

    // Fraction digits alone cannot establish how an offset survives storage.
    private static Zone temporalZone(String name,Dialect db) {
        switch (name) {
            case "DATETIMEOFFSET": return db==Dialect.SQLSERVER?Zone.OFFSET:Zone.UNKNOWN;
            case "TIME WITH TIME ZONE": case "TIMETZ":
                return db==Dialect.POSTGRESQL?Zone.OFFSET:Zone.UNKNOWN;
            case "TIMESTAMPTZ": return db==Dialect.POSTGRESQL?Zone.WITH_ZONE:Zone.UNKNOWN;
            case "TIMESTAMP WITH TIME ZONE":
                switch (db) {
                    case POSTGRESQL: return Zone.WITH_ZONE;
                    case ORACLE: return Zone.ORACLE_ZONE;
                    case TIBERO: return Zone.TIBERO_ZONE;
                    default: return Zone.UNKNOWN;
                }
            case "TIMESTAMP WITH LOCAL TIME ZONE":
                if (db==Dialect.ORACLE) return Zone.ORACLE_LOCAL;
                return db==Dialect.TIBERO?Zone.TIBERO_LOCAL:Zone.UNKNOWN;
            case "TIMESTAMP": return db.has(Dialect.Feature.LOCAL_TIMESTAMP)?Zone.LOCAL_ZONE:Zone.NONE;
            default: return Zone.NONE;
        }
    }

    // A bounded intermediate is interchangeable with its decimal envelope
    // only when the consumer explicitly casts again and the input is exact.
    enum BoundedNumber {
        MONEY(19,4,"-922337203685477.5808","922337203685477.5807"),
        SMALLMONEY(10,4,"-214748.3648","214748.3647"),
        BIT(1,0,"0","1");

        final SqlType envelope;
        final BigDecimal min,max;
        BoundedNumber(int digits,int scale,String low,String high) {
            envelope=decimal("DECIMAL",digits,scale);
            min=new BigDecimal(low);
            max=new BigDecimal(high);
        }
        boolean contains(Scalar input,Dialect dialect) {
            if (input.nullability()==TypedValue.Nullability.NULL_ONLY) return true;
            NumericRange range=input.exactInputRange(dialect);
            // Endpoints alone cannot prove that all BIT inputs are 0 or 1.
            return range!=null && range.min.compareTo(min)>=0 && range.max.compareTo(max)<=0 &&
                    range.exactAtScale(envelope.scale);
        }
        static BoundedNumber identify(String name,Dialect db) {
            if (db!=Dialect.SQLSERVER || name==null) return null;
            switch (Token.keyword(name)) {
                case "MONEY": return MONEY;
                case "SMALLMONEY": return SMALLMONEY;
                case "BIT": return BIT;
                default: return null;
            }
        }
    }

    // Logical casts and snapshot columns require the dialect's native type.
    // BIT in a different dialect can be a bit string instead.
    private static final SqlType PG_BOOLEAN=new SqlType("BOOLEAN",Family.LOGICAL,null,null,null,null,null,Zone.NONE,false);
    private static final SqlType SERVER_BIT=new SqlType("BIT",Family.LOGICAL,null,null,null,null,null,Zone.NONE,false);

    static SqlType logicalResult(Dialect db) {
        return db==Dialect.POSTGRESQL?PG_BOOLEAN:db==Dialect.SQLSERVER?SERVER_BIT:null;
    }

    static boolean binaryFloatProfile(Dialect db) {
        return db==Dialect.POSTGRESQL || db==Dialect.SQLSERVER;
    }

    // SQL FLOAT(p) specifies a minimum significand width, not decimal
    // precision. Keep the native spelling separate from the physical domain.
    private static int significand(String name,Integer first,Dialect db) {
        if (!binaryFloatProfile(db)) return 0;
        if ("FLOAT".equals(name)) {
            if (first==null) return 53;
            return first<1 || first>53?0:first<=24?24:53;
        }
        if (first!=null) return 0;
        if ("REAL".equals(name) || db==Dialect.POSTGRESQL && "FLOAT4".equals(name)) return 24;
        if ("DOUBLE PRECISION".equals(name) || db==Dialect.POSTGRESQL && "FLOAT8".equals(name)) return 53;
        return 0;
    }

    boolean binaryFloat() { return family==Family.APPROXIMATE && precision!=null; }

    String floatCast(Dialect target) {
        if (!binaryFloat() || !binaryFloatProfile(target)) return null;
        if (target==Dialect.SQLSERVER && ("FLOAT4".equals(nativeName) || "FLOAT8".equals(nativeName)))
            return precision==24?"REAL":"FLOAT";
        return nativeName;
    }

    private static SqlType declared(String name,Integer first,Integer second,Dialect db) {
        int bits=second==null?significand(name,first,db):0;
        if (bits!=0) return new SqlType(name,Family.APPROXIMATE,null,bits,null,null,null,Zone.NONE,false);
        IntegerType integer=IntegerType.column(db,name);
        if (integer!=null) return signed(integer);
        switch (name) {
            case "NUMBER": case "NUMERIC": case "DECIMAL":
                if (db.decimalCast(name) || db.has(Dialect.Feature.NUMERIC_ALIAS) && name.equals("NUMERIC"))
                    return decimal(name, first, second);
                return new SqlType(name,Family.UNKNOWN,null,null,null,null,null,Zone.UNKNOWN,false);
            case "CHAR": case "NCHAR": case "VARCHAR": case "VARCHAR2": case "NVARCHAR": case "NVARCHAR2": case "TEXT":
            case "CLOB": case "NCLOB": case "NTEXT":
                return new SqlType(name,Family.CHARACTER,null,null,null,first,null,Zone.NONE,name.equals("CHAR")||name.equals("NCHAR"));
            case "DATE":
                return new SqlType(name,db.has(Dialect.Feature.DATE_WITH_TIME)?Family.TIMESTAMP:Family.DATE,null,null,null,null,0,Zone.NONE,false);
            case "TIME": case "TIMESTAMP": case "DATETIME": case "DATETIME2":
            case "TIMESTAMP WITH TIME ZONE": case "TIMESTAMP WITH LOCAL TIME ZONE":
            case "TIME WITH TIME ZONE": case "TIMETZ":
            case "TIMESTAMP WITHOUT TIME ZONE": case "TIMESTAMPTZ": case "DATETIMEOFFSET":
                if (name.equals("TIMESTAMP") && db==Dialect.SQLSERVER)
                    return new SqlType(name,Family.BINARY,null,null,null,8,null,Zone.NONE,true);
                Zone zone=temporalZone(name,db);
                if (zone==Zone.UNKNOWN) return UNRESOLVED_COLUMN;
                boolean clock=name.equals("TIME") || name.equals("TIMETZ") || name.equals("TIME WITH TIME ZONE");
                if (zone!=Zone.NONE && first!=null && (first<0 || first>db.civilTimestampPrecision())) first=null;
                return new SqlType(name,clock?Family.TIME:Family.TIMESTAMP,null,null,null,null,first,zone,false);
            default:
                return new SqlType(name,Family.UNKNOWN,null,null,null,null,null,Zone.UNKNOWN,false);
        }
    }

    static SqlType signed(IntegerType type) {
        return type==null?null:new SqlType(type.name(),type.unsigned?Family.UNSIGNED_INTEGER:Family.SIGNED_INTEGER,type,null,0,null,null,Zone.NONE,false);
    }

    static SqlType binary(int length) {
        return new SqlType("BINARY",Family.BINARY,null,null,null,length,null,Zone.NONE,false);
    }

    static SqlType decimal(String name,Integer precision,Integer scale) {
        return new SqlType(name,Family.EXACT_DECIMAL,null,precision,scale,null,null,Zone.NONE,false);
    }
    private static final SqlType TEXT_EXPRESSION=new SqlType("CHARACTER",Family.CHARACTER,null,null,null,null,null,Zone.UNKNOWN,false);
    private static final SqlType NATIONAL_INPUT=new SqlType("NVARCHAR",Family.CHARACTER,null,null,null,null,null,Zone.UNKNOWN,false);
    static SqlType text() { return TEXT_EXPRESSION; }
    static SqlType inputDomain(BindContract binding) {
        if (binding==null) return null;
        if (binding.jdbc==java.sql.JDBCType.NVARCHAR) return NATIONAL_INPUT;
        return binding.jdbc==java.sql.JDBCType.VARCHAR?TEXT_EXPRESSION:binding.domain;
    }

    // A generic expression marker has no declared width. Only operator evidence
    // can establish its value. Never let it stand in for a declared VARCHAR.
    static boolean sameResultDomain(SqlType left,SqlType right) {
        if (left==null || left==UNRESOLVED_COLUMN || left==TEXT_EXPRESSION) return left==right;
        return left.sameDomain(right);
    }

    static SqlType character(int length,boolean fixed,DialectProfile.TextWidth width) {
        return new SqlType(fixed?"CHAR":"VARCHAR",Family.CHARACTER,null,null,null,length,null,Zone.NONE,fixed,width);
    }

    static SqlType singleByteVarchar(int length,DialectProfile.TextWidth width) {
        return new SqlType("VARCHAR",Family.CHARACTER,null,null,null,length,null,Zone.NONE,false,width,false,true);
    }

    static String characterCastName(Dialect db) {
        switch (db) {
            case MYSQL: case MARIADB: return "CHAR";
            case ORACLE: return "VARCHAR2";
            case TIBERO: case POSTGRESQL: case SQLSERVER: return "VARCHAR";
            default: throw new IllegalArgumentException("Unknown CAST profile");
        }
    }

    static boolean variableCharacterCast(Dialect db,String spelling) {
        if (spelling==null) return false;
        String name=Token.keyword(spelling);
        return characterCastName(db).equals(name) || db==Dialect.TIBERO && "VARCHAR2".equals(name);
    }

    static boolean fixedCharacterCast(Dialect db,String spelling) {
        if (spelling==null || db.has(Dialect.Feature.VARIABLE_CHAR_CAST)) return false;
        String name=Token.keyword(spelling);
        return "CHAR".equals(name) || db==Dialect.POSTGRESQL &&
                ("CHARACTER".equals(name) || "BPCHAR".equals(name));
    }

    boolean sameDomain(SqlType other) {
        if (family==Family.LOGICAL) return other!=null && other.family==Family.LOGICAL;
        if (binaryFloat()) return other!=null && other.binaryFloat() && precision.equals(other.precision);
        if (temporal()) return sameTemporalDomain(other);
        if (family==Family.CHARACTER) return sameCharacterDomain(other);
        if (binaryCapacity()) return other!=null && other.binaryCapacity() && length.equals(other.length);
        if (family==Family.BINARY) return decodedBinary() && other!=null && other.decodedBinary() && length.equals(other.length);
        return sameNumericDomain(other);
    }

    private static boolean variableBytes(String name,int bytes,Dialect db) {
        if (bytes<=0) return false;
        switch (db) {
            case ORACLE: return name.equals("RAW") && bytes<=2000;
            case SQLSERVER: return name.equals("VARBINARY") && bytes<=8000;
            case MYSQL: case MARIADB: return name.equals("VARBINARY") && bytes<=65535;
            default: return false;
        }
    }

    boolean unpaddedBytes(DialectProfile profile) {
        return binaryCapacity() && "VARBINARY".equals(nativeName) &&
                DialectGrammar.Production.UNPADDED_VARBINARY.accepts(profile) &&
                variableBytes(nativeName,length,profile.dialect);
    }

    boolean binaryCapacity() {
        return family==Family.BINARY && !fixedWidth && length!=null && length>0 &&
                ("RAW".equals(nativeName) || "VARBINARY".equals(nativeName));
    }

    // Only an exact decoded byte result has this internal type. SQL Server TIMESTAMP
    // and storage columns with a maximum capacity do not establish a byte count.
    boolean decodedBinary() {
        return family==Family.BINARY && !fixedWidth && "BINARY".equals(nativeName) && length!=null && length>0;
    }

    // A closed CHAR expression that fills its declared capacity in ASCII
    // has no padding or byte-versus-character ambiguity.
    boolean fullWidthLiteral(String value) {
        return family==Family.CHARACTER && fixedWidth && "CHAR".equals(nativeName) &&
                length!=null && value!=null && value.length()==length && TypedValue.printableKey(value);
    }

    boolean verifiedVarchar() {
        return family==Family.CHARACTER && nativeName.equals("VARCHAR") && !fixedWidth &&
                length!=null && length>0 && textWidth!=DialectProfile.TextWidth.UNCONFIRMED;
    }

    /** Upper bound in the requested unit. A byte capacity also bounds the code point count. */
    long characterLimit(boolean bytes,boolean ascii) {
        if (!verifiedVarchar()) throw new IllegalStateException("TEXT_LENGTH_UNIT_CHARSET_REQUIRED");
        return bytes && !ascii && textWidth==DialectProfile.TextWidth.UTF8_CODE_POINTS?4L*length:length;
    }

    /** Printable ASCII keys exclude empty strings and trailing spaces. At length k
     * there are 94 * 95^(k-1) strings, hence 95^capacity - 1 in total. */
    long printableKeyCount() {
        if (!verifiedVarchar()) return RowBounds.UNKNOWN;
        long power=1;
        for (int i=0;i<length;i++) {
            if (power>Long.MAX_VALUE/95) return RowBounds.UNKNOWN;
            power*=95;
        }
        return power-1;
    }

    boolean admitsCharacterValue(TypedValue input) {
        if (!verifiedVarchar() || input==null || input.type()==null || !input.type().verifiedVarchar() ||
                textWidth!=input.type().textWidth) return false;
        return input.nullability()==TypedValue.Nullability.NULL_ONLY || TextBounds.fits(input,this);
    }

    boolean admitsCharacterCast(SqlType input) {
        return verifiedVarchar() && input!=null && input.verifiedVarchar() &&
                textWidth==input.textWidth && length>=input.length;
    }

    boolean sameCharacterDomain(SqlType other) {
        return other!=null && family==Family.CHARACTER && other.family==Family.CHARACTER &&
                nativeName.equals(other.nativeName) && length!=null && length>0 && length.equals(other.length) &&
                fixedWidth==other.fixedWidth && textWidth==other.textWidth;
    }

    // Never report vendor-defined names, expressions, parameter names or values.
    static String evidence(SqlType type) {
        if (type==null) return "UNRESOLVED";
        if (type.integer!=null) return type.integer.name();
        String family=type.family.name();
        if (type.binaryFloat()) return family+"(SIGNIFICAND_BITS="+type.precision+")";
        if (type.temporal()) return family+"("+dimension(type.fractionDigits)+","+type.zone+")";
        if (type.family==Family.CHARACTER)
            return type.nativeName+"("+dimension(type.length)+","+type.textWidth+")";
        if (type.binaryCapacity()) return family+"(MAX_BYTES="+dimension(type.length)+")";
        if (type.family==Family.BINARY) return family+"("+dimension(type.length)+")";
        if (type.family==Family.EXACT_DECIMAL)
            return family+"("+dimension(type.precision)+","+dimension(type.scale)+")";
        return family;
    }
    private static String dimension(Integer value) { return value==null?"?":value.toString(); }

    boolean needsFiniteEvidence(Dialect db) {
        return db==Dialect.POSTGRESQL && family==Family.EXACT_DECIMAL;
    }

    boolean knownNumericDomain(Dialect db) {
        return db!=null && (integer!=null || family==Family.EXACT_DECIMAL && precision!=null && scale!=null && db.exactDecimal(precision,scale));
    }

    // A bare SQL NULL contributes no declared domain. A missing type on
    // any other expression is unresolved evidence, even in a dead branch.
    static SqlType branchDomain(List<? extends TypedValue> values,Dialect dialect,SqlType output) {
        if (output==null || dialect==null || values==null) return null;
        if (output.knownNumericDomain(dialect)) return exactEnvelope(values,dialect);
        SqlType domain=null;
        for (TypedValue value:values) {
            if (value==null) return null;
            if (Scalar.bareNull(value)) continue;
            SqlType input=value.type();
            if (input==null) return null;
            if (output.temporal()) {
                if (!output.admitsCivilCast(input) ||
                        domain!=null && !domain.nativeName.equals(input.nativeName)) return null;
                // The widest declared branch is an envelope, not a guarantee
                // that evaluation retained every digit. commonFraction checks
                // the intermediate precision independently for each operand.
                if (domain==null || input.fractionDigits>domain.fractionDigits) domain=input;
            } else if (output.family==Family.CHARACTER && input.family==Family.CHARACTER) {
                if (domain==null) domain=input;
                else if (!domain.sameCharacterDomain(input)) {
                    if (!output.verifiedVarchar() || !domain.verifiedVarchar() || !input.verifiedVarchar() ||
                            domain.textWidth!=input.textWidth) return null;
                    if (input.length>domain.length) domain=input;
                }
            } else return null;
        }
        return domain;
    }

    // Exact envelope before an outer cast. A narrow final value cannot prove that
    // implicit evaluation did not round a different branch first.
    static SqlType exactEnvelope(List<? extends TypedValue> values,Dialect dialect) {
        if (values==null || dialect==null) return null;
        SqlType envelope=null;
        for (TypedValue value:values) {
            if (value==null) return null;
            SqlType type=value.type();
            if (Scalar.bareNull(value)) continue;
            if (type==null || !type.knownNumericDomain(dialect)) return null;
            if (envelope==null) { envelope=type; continue; }
            if (envelope.sameNumericDomain(type)) continue;
            if (envelope.family==Family.UNSIGNED_INTEGER || type.family==Family.UNSIGNED_INTEGER) {
                // SQL Server TINYINT promotes losslessly to each wider signed integer.
                // A mixed signed/unsigned MySQL family comparison can reinterpret negatives.
                if (dialect!=Dialect.SQLSERVER || envelope.integer!=null && envelope.integer.unsigned &&
                        envelope.integer!=IntegerType.UNSIGNED_TINYINT || type.integer!=null && type.integer.unsigned &&
                        type.integer!=IntegerType.UNSIGNED_TINYINT) return null;
            }
            if (envelope.integer!=null && type.integer!=null) {
                if (type.integer.covers(envelope.integer)) envelope=type;
                else if (!envelope.integer.covers(type.integer)) return null;
                continue;
            }
            int fraction=Math.max(envelope.scale,type.scale);
            int digits=Math.max(envelope.wholeDigits(),type.wholeDigits())+fraction;
            if (!dialect.exactDecimal(digits,fraction)) return null;
            envelope=decimal("DECIMAL",digits,fraction);
        }
        return envelope;
    }

    static boolean exactComparison(List<? extends TypedValue> values,Dialect from,Dialect to) {
        if (values==null || values.size()<2 || from==null || to==null) return false;
        for (TypedValue value:values)
            if (value==null || value.type()==null || value instanceof Scalar && ((Scalar)value).rawBind)
                return false;
        return exactEnvelope(values,from)!=null && (from==to || exactEnvelope(values,to)!=null);
    }

    private int wholeDigits() { return integer==null?precision-scale:integer.decimalDigits(); }

    boolean exactNumericDomain() {
        return integer!=null || family==Family.EXACT_DECIMAL && precision!=null && precision>0 &&
                scale!=null && scale>=0 && scale<=precision;
    }

    boolean sameNumericDomain(SqlType other) {
        return other!=null && exactNumericDomain() &&
                family==other.family && integer==other.integer &&
                Objects.equals(precision,other.precision) && Objects.equals(scale,other.scale);
    }
    /** Parse the unsigned decimal payload only. The input adapter owns signs,
     * delimiters and trivia. No exponents, separators or implicit rounding. */
    static BigDecimal defaultMagnitude(String raw) {
        int n=raw.length();
        if (n==0 || n>96) return null;
        boolean dot=false;
        for (int i=0;i<n;i++) {
            char c=raw.charAt(i);
            if (c=='.' && !dot && i+1<n) dot=true;
            else if (c<'0' || c>'9') return null;
        }
        return new BigDecimal(raw);
    }

    // The range describes reachable inputs. The declared output owns the
    // observable scale even when every branch reaches the same point.
    BigDecimal knownResult(NumericRange range,TypedValue.Nullability state) {
        if (state!=TypedValue.Nullability.NOT_NULL || range==null || range.exact()==null) return null;
        if (binaryFloat()) return range.exactInBinary(precision==24)?range.min:null;
        if (scale==null) return null;
        BigDecimal point=range.min;
        // A singleton input is not evidence of an exact result if the output
        // would require rounding. Keep exactNumber strict for explicit casts.
        if (point.scale()>scale && point.signum()!=0 && point.stripTrailingZeros().scale()>scale) return null;
        return exactNumber(point);
    }

    BigDecimal exactNumber(BigDecimal value) {
        if (value==null || scale==null || integer==null && precision==null) return null;
        // A short scientific literal may carry an enormous exponent. Reject
        // impossible expansion before BigDecimal constructs a power of ten.
        if (value.signum()==0) return BigDecimal.ZERO.setScale(scale);
        long digits=(long)value.precision()+scale-value.scale();
        if (digits<=0) throw new ArithmeticException("Rounding necessary");
        if (scale>=value.scale() && digits>(integer==null?precision:20)) return null;
        BigDecimal adjusted=value.setScale(scale,RoundingMode.UNNECESSARY);
        boolean fits=integer==null?adjusted.precision()<=precision:integer.accepts(adjusted);
        return fits?adjusted:null;
    }

    // Type instances belong to the parsed schema/query. Avoid an unbounded
    // global cache keyed by dimensions supplied by a project.
    private transient volatile NumericRange declaredDecimal;

    NumericRange decimalRange() {
        NumericRange range=declaredDecimal;
        if (range==null) {
            BigDecimal maximum=decimalMaximum();
            range=new NumericRange(maximum.negate(),maximum,scale);
            declaredDecimal=range;
        }
        return range;
    }

    BigDecimal decimalMaximum() {
        return new BigDecimal(BigInteger.TEN.pow(precision).subtract(BigInteger.ONE),scale);
    }

    /** Check a declared type, a proved range or an exact value without coercing unknowns to NULL. */
    boolean admitsExact(TypedValue input,Dialect dialect) {
        if (input==null || !knownNumericDomain(dialect)) return false;
        if (input.nullability()==TypedValue.Nullability.NULL_ONLY)
            return input.type()==null || input.type().knownNumericDomain(dialect);
        BigDecimal exact=input.knownNumber();
        if (exact!=null) {
            try { return exactNumber(exact)!=null; }
            catch (ArithmeticException loss) { return false; }
        }
        return coversExact(input.type(),dialect) || input.fitsNumericRange(this);
    }

    boolean coversExact(SqlType input,Dialect dialect) {
        if (input==null || !knownNumericDomain(dialect) || !input.knownNumericDomain(dialect)) return false;
        if (integer!=null) {
            if (input.integer!=null) return integer.covers(input.integer);
            if (integer.unsigned) return false;
            if (input.scale!=0 || input.precision>=integer.decimalDigits()) return false;
            return true;
        }
        if (input.integer!=null) return precision-scale>=input.integer.decimalDigits();
        return scale>=input.scale && precision-scale>=input.precision-input.scale;
    }
    boolean matchesNumericJdbc(int jdbc) {
        if (binaryFloat()) return jdbc==(precision==24?java.sql.Types.REAL:java.sql.Types.DOUBLE);
        if (family==Family.EXACT_DECIMAL) return jdbc==java.sql.Types.DECIMAL || jdbc==java.sql.Types.NUMERIC;
        return integer!=null && integer.jdbcType().getVendorTypeNumber()==jdbc;
    }

    boolean temporal() { return family==Family.DATE || family==Family.TIME || family==Family.TIMESTAMP; }

    // Only the clock-time subset is portable to duration-capable TIME columns.
    // This is a write capability, never evidence about previously stored values.
    boolean storesClockTime(Dialect dialect) {
        return family==Family.TIME && zone==Zone.NONE && "TIME".equals(nativeName) &&
                dialect!=Dialect.ORACLE && fractionDigits!=null && fractionDigits>=0 &&
                fractionDigits<=dialect.civilTimestampPrecision();
    }

    boolean matchesCivilJdbc(int jdbc,Dialect dialect) {
        if (zone!=SqlType.Zone.NONE || fractionDigits==null || fractionDigits<0) return false;
        if (family==SqlType.Family.DATE)
            return jdbc==java.sql.Types.DATE && nativeName.equals("DATE") && fractionDigits==0;
        if (family!=SqlType.Family.TIMESTAMP || jdbc!=java.sql.Types.TIMESTAMP) return false;
        switch (dialect) {
            case POSTGRESQL: return fractionDigits<=6 && (nativeName.equals("TIMESTAMP") ||
                    nativeName.equals("TIMESTAMP WITHOUT TIME ZONE"));
            case SQLSERVER: return nativeName.equals("DATETIME2") && fractionDigits<=7;
            case MYSQL: case MARIADB: return nativeName.equals("DATETIME") && fractionDigits<=6;
            case ORACLE: case TIBERO: return nativeName.equals("TIMESTAMP") && fractionDigits<=9;
            default: return false;
        }
    }

    /** Explicit result casts can add zero fractional places. Stored and returned domains still compare exactly. */
    boolean knownFraction() {
        return temporal() && fractionDigits!=null && fractionDigits>=0 && fractionDigits<=9;
    }

    boolean admitsCivilCast(SqlType input) {
        if (input==null || !temporal() || family!=input.family || zone!=Zone.NONE || input.zone!=Zone.NONE ||
                !knownFraction() || !input.knownFraction()) return false;
        if (nativeName.equals("DATE") || input.nativeName.equals("DATE"))
            return nativeName.equals(input.nativeName) && sameTemporalDomain(input);
        return fractionDigits>=input.fractionDigits;
    }

    boolean sameTemporalDomain(SqlType other) {
        return other!=null && temporal() && family==other.family && zone==other.zone &&
                fractionDigits!=null && fractionDigits.equals(other.fractionDigits);
    }
    static Integer floatModifier(ColDataType ast) {
        return ast==null?null:integerArgument(ast.getArgumentsStringList(),0);
    }

    // Match a type modifier without normalizing its original token spelling.
    static boolean modifier(Token token,String sql,Integer expected) {
        if (expected==null || token==null || token.kind!=Token.Kind.NUMBER) return false;
        return expected.equals(unsignedDigits(sql,token.span.start,token.span.end,5));
    }

    // Widths, ordinals and scale are bounded metadata, not arbitrary
    // precision literals. Nine digits fit an int without wraparound.
    static Integer unsignedDigits(String text,int start,int end,int limit) {
        if (text==null || start<0 || end>text.length() || end<=start ||
                end-start>limit || end-start>9) return null;
        int value=0;
        for (int i=start;i<end;i++) {
            int digit=text.charAt(i)-'0';
            if (digit<0 || digit>9) return null;
            value=value*10+digit;
        }
        return value;
    }

    private static Integer integerArgument(List<String> args,int n) {
        if (args==null || args.size()<=n) return null;
        Object value=args.get(n);
        if (!(value instanceof String)) return null;
        String argument=(String)value;
        return unsignedDigits(argument,0,argument.length(),5);
    }
}
