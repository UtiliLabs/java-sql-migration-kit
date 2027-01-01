package io.utililabs.jsm.sql;

import io.utililabs.jsm.internal.InputSnapshot.InvalidInput;

import io.utililabs.jsm.internal.InputSnapshot;
import java.util.*;
import java.time.DayOfWeek;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** A baseline is a catalog entry. An omitted server version carries no version evidence. */
public final class DialectProfile {
    public enum TextWidth { UNCONFIRMED, UTF8_CODE_POINTS, UTF8_BYTES }
    private static final Pattern VERSION=Pattern.compile("([0-9]{1,4})(?:\\.([0-9]{1,2})(?:\\.([0-9]{1,2}))?)?(c)?");
    public final Dialect dialect;
    public final String version;
    public final Integer recursionLimit;
    public final boolean statementClockConfirmed;
    public final TextWidth textWidth;
    public final DayOfWeek gregorianWeekStart;
    /** Confirmed ordinary single-quoted string rules for the whole input scope. */
    public enum Backslash { UNKNOWN, LITERAL, ESCAPE }
    public final Backslash backslash;
    enum DoubleQuote { UNKNOWN, IDENTIFIER, STRING }
    final DoubleQuote doubleQuote;
    private final transient SqlModes modes;
    private static final Set<String> SESSION_KEYS=Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "timezone","locale","charset","collation","date-format","number-format","null-mode","escape-mode",
            "arithmetic-mode","error-mode","compatibility-mode","quoted-identifier","group-concat-max-len","lower-case-table-names")));
    /** Declared constraints only. Raw format strings are excluded from serialized reports. */
    public final transient Map<String,String> session;
    public final String sessionHash;

    private final int lower, upper;
    private final transient String contextId;

    static void requireProfiles(DialectProfile from,DialectProfile to) {
        if (from==null || to==null) throw new InvalidInput("DIALECT_PROFILE_REQUIRED");
    }

    /** Stable identifier of the effective grammar and session, excluding raw settings. */
    public String contextId() { return contextId; }

    boolean foldsTableNames() {
        String mode=session.get("lower-case-table-names");
        return "1".equals(mode) || "2".equals(mode);
    }

    // Destination collision checks are conservative. They never grant
    // lookup of a differently spelled source object or infer text ordering.
    boolean foldTargetOwners() {
        if (foldsTableNames()) return true;
        String collation=session.get("collation");
        return dialect==Dialect.SQLSERVER && collation!=null &&
                Token.keyword(collation).contains("_CI_");
    }

    boolean sameParsingContext(DialectProfile other) {
        return this==other || other!=null && dialect==other.dialect && Objects.equals(version,other.version) &&
                Objects.equals(recursionLimit,other.recursionLimit) && statementClockConfirmed==other.statementClockConfirmed &&
                textWidth==other.textWidth && gregorianWeekStart==other.gregorianWeekStart && backslash==other.backslash &&
                doubleQuote==other.doubleQuote && session.equals(other.session);
    }

    public DialectProfile(Dialect dialect,String version) {
        this(dialect,version,null);
    }
    public DialectProfile(Dialect dialect,String version,Integer recursionLimit) {
        this(dialect,version,recursionLimit,false);
    }
    public DialectProfile(Dialect dialect,String version,Integer recursionLimit,boolean statementClockConfirmed) {
        this(dialect,version,recursionLimit,statementClockConfirmed,TextWidth.UNCONFIRMED);
    }
    public DialectProfile(Dialect dialect,String version,Integer recursionLimit,boolean statementClockConfirmed,TextWidth textWidth) {
        this(dialect,version,recursionLimit,statementClockConfirmed,textWidth,null);
    }

    public DialectProfile(Dialect dialect,String version,Integer recursionLimit,boolean statementClockConfirmed,TextWidth textWidth,
                          DayOfWeek gregorianWeekStart) {
        this(dialect,version,recursionLimit,statementClockConfirmed,textWidth,gregorianWeekStart,Backslash.UNKNOWN);
    }

    public DialectProfile(Dialect dialect,String version,Integer recursionLimit,boolean statementClockConfirmed,TextWidth textWidth,
                          DayOfWeek gregorianWeekStart,Backslash backslash) {
        this(dialect,version,recursionLimit,statementClockConfirmed,textWidth,gregorianWeekStart,backslash,Collections.emptyMap());
    }

    public DialectProfile(Dialect dialect,String version,Integer recursionLimit,boolean statementClockConfirmed,TextWidth textWidth,
                          DayOfWeek gregorianWeekStart,Backslash backslash,Map<String,String> session) {
        if (dialect==null) throw new InvalidInput("DB dialect required");
        if (session==null) throw new InvalidInput("Invalid session profile");
        SortedMap<String,String> facts=new TreeMap<>();
        Map<String,String> validated=InputSnapshot.map(session,String.class,String.class,SESSION_KEYS.size(),
                "Invalid session attribute or value","Invalid session profile");
        for (Map.Entry<String,String> entry:validated.entrySet()) {
            String key=entry.getKey(),value=entry.getValue();
            boolean sqlMode=dialect.has(Dialect.Feature.SQL_MODE) && "compatibility-mode".equals(key);
            if (!SESSION_KEYS.contains(key) || value.length()>(sqlMode?4096:256) ||
                    (value.trim().isEmpty() && !(sqlMode && value.isEmpty())) ||
                    !InputSnapshot.validSetting(value))
                throw new InvalidInput("Invalid session attribute or value");
            boolean nullMode=dialect==Dialect.SQLSERVER && "null-mode".equals(key);
            if ((nullMode || "quoted-identifier".equals(key)) && (dialect!=Dialect.SQLSERVER ||
                    !Arrays.asList("ON","OFF").contains(Token.keyword(value))))
                throw new InvalidInput(nullMode?"ANSI_NULLS_PROFILE_INVALID":"QUOTED_IDENTIFIER_PROFILE_INVALID");
            if ("lower-case-table-names".equals(key) &&
                    (dialect!=Dialect.MYSQL && dialect!=Dialect.MARIADB || !value.matches("[012]")))
                throw new InvalidInput("LOWER_CASE_TABLE_NAMES_PROFILE_INVALID");
            if ("group-concat-max-len".equals(key) &&
                    (dialect!=Dialect.MYSQL && dialect!=Dialect.MARIADB || !value.matches("[1-9][0-9]{0,18}") ||
                     new java.math.BigInteger(value).compareTo(java.math.BigInteger.valueOf(4))<0))
                throw new InvalidInput("GROUP_CONCAT_LIMIT_INVALID");
            facts.put(key,nullMode || "quoted-identifier".equals(key)?Token.keyword(value):value);
        }
        this.session=Collections.unmodifiableSortedMap(facts);
        this.sessionHash=facts.isEmpty()?null:io.utililabs.jsm.source.ContentHash.hash(
                new com.google.gson.Gson().toJson(facts).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        this.dialect=dialect;
        if (backslash==null || backslash!=Backslash.UNKNOWN &&
                !dialect.has(Dialect.Feature.BACKSLASH_MODE) && !dialect.has(Dialect.Feature.ESCAPE_STRING))
            throw new InvalidInput("STRING_ESCAPE_PROFILE_CONFLICT");
        if (recursionLimit!=null && (!dialect.has(Dialect.Feature.SESSION_RECURSION_LIMIT) || recursionLimit<1))
            throw new InvalidInput("Invalid DB recursion limit");
        this.recursionLimit=recursionLimit;
        this.statementClockConfirmed=statementClockConfirmed;
        if (textWidth==null || textWidth==TextWidth.UTF8_BYTES && !dialect.has(Dialect.Feature.BYTE_CHARACTER_WIDTH) ||
                textWidth==TextWidth.UTF8_CODE_POINTS && dialect==Dialect.SQLSERVER)
            throw new InvalidInput("Character length unit is invalid for this database profile");
        this.textWidth=textWidth;
        if (gregorianWeekStart!=null && !dialect.has(Dialect.Feature.TERRITORY_WEEKDAY))
            throw new InvalidInput("Gregorian session week start applies to Oracle and Tibero");
        this.gregorianWeekStart=gregorianWeekStart;
        String release=version==null?"unspecified":version.toLowerCase(Locale.ROOT);
        this.version=dialect==Dialect.ORACLE?oracleRelease(release):release;
        if (this.version.equals("unspecified")) {
            lower=-1;
            upper=-1;
            oracleNameBytes=30;
        } else {
            Matcher m=VERSION.matcher(this.version);
            if (!m.matches() || (m.group(4)!=null && dialect!=Dialect.ORACLE)) throw new InvalidInput("DB_VERSION_INVALID");
            int major=Integer.parseInt(m.group(1));
            if (dialect==Dialect.SQLSERVER) major=serverMajor(major);
            int minor=m.group(2)==null?0:Integer.parseInt(m.group(2));
            int patch=m.group(3)==null?0:Integer.parseInt(m.group(3));
            lower=major*10000+minor*100+patch;
            if (dialect==Dialect.SQLSERVER && major>=14 && "OFF".equals(facts.get("null-mode")))
                throw new InvalidInput("ANSI_NULLS_PROFILE_CONFLICT");
            upper=lower+(m.group(2)==null?9999:m.group(3)==null?99:0);
            oracleNameBytes=dialect==Dialect.ORACLE?oracleNameBytes():30;
        }
        String declaration=facts.get("compatibility-mode");
        modes=new SqlModes(dialect,declaration,declaration!=null && dialect.has(Dialect.Feature.SQL_MODE) && baselineFamily());
        Backslash declared=declaredBackslash(dialect,facts);
        if (declared!=Backslash.UNKNOWN && backslash!=Backslash.UNKNOWN && declared!=backslash)
            throw new InvalidInput("STRING_ESCAPE_PROFILE_CONFLICT");
        this.backslash=declared==Backslash.UNKNOWN?backslash:declared;
        String quoted=facts.get("quoted-identifier");
        this.doubleQuote=dialect==Dialect.SQLSERVER?
                (quoted==null?DoubleQuote.UNKNOWN:"ON".equals(quoted)?DoubleQuote.IDENTIFIER:DoubleQuote.STRING):
                !dialect.has(Dialect.Feature.SQL_MODE) || modes.identifier?DoubleQuote.IDENTIFIER:
                modes.complete?DoubleQuote.STRING:DoubleQuote.UNKNOWN;
        String context=String.join("\n",dialect.id(),this.version,Objects.toString(recursionLimit,""),
                Boolean.toString(statementClockConfirmed),textWidth.name(),Objects.toString(gregorianWeekStart,""),
                this.backslash.name(),doubleQuote.name(),Objects.toString(sessionHash,""));
        contextId=io.utililabs.jsm.source.ContentHash.hash(context.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    void requireRecursion(int rows,int at) throws SqlProblem {
        if (dialect.has(Dialect.Feature.SESSION_RECURSION_LIMIT) && (recursionLimit==null || rows>recursionLimit) ||
                dialect==Dialect.SQLSERVER && rows>100)
            throw new SqlProblem("RECURSION_SERVER_LIMIT_REQUIRED",at);
    }

    // A product label establishes only its documented major/minor range.
    // It does not imply a patch, a character set or a COMPATIBLE setting.
    private static String oracleRelease(String release) {
        switch (release) {
            case "11gr2": return "11.2";
            case "12cr1": return "12.1";
            case "12cr2": return "12.2";
            case "23ai": return "23";
            default: return release;
        }
    }

    private static int serverMajor(int release) {
        switch (release) {
            case 2012: return 11;
            case 2014: return 12;
            case 2016: return 13;
            case 2017: return 14;
            case 2019: return 15;
            case 2022: return 16;
            case 2025: return 17;
            case 2008: return 10;
            default:
                if (release>=100) throw new InvalidInput("Unknown SQL Server year");
                return release;
        }
    }

    // PostgreSQL 16 runtime-config-compatible, MySQL 8.0 SQL modes and
    // MariaDB string literals. Explicit PostgreSQL E strings stay lexical.
    private Backslash declaredBackslash(Dialect db,Map<String,String> facts) {
        if (db==Dialect.POSTGRESQL) {
            String standard=facts.get("escape-mode");
            if (standard==null) return Backslash.UNKNOWN;
            return pgEscape(standard);
        }
        if (!db.has(Dialect.Feature.SQL_MODE)) return Backslash.UNKNOWN;
        return modes.literal?Backslash.LITERAL:modes.complete?Backslash.ESCAPE:Backslash.UNKNOWN;
    }

    private static Backslash pgEscape(String standard) {
        switch (Token.keyword(standard.trim())) {
            case "ON": case "TRUE": case "1": return Backslash.LITERAL;
            case "OFF": case "FALSE": case "0": return Backslash.ESCAPE;
            default: return Backslash.UNKNOWN;
        }
    }

    // Snapshot evidence constrains the explicitly selected profile. It never
    // fills a missing setting or changes the profile of a neighbouring file.
    static boolean validSessionValue(String value) {
        return value!=null && value.length()<=4096 && InputSnapshot.validSetting(value);
    }

    boolean matchesSessionEvidence(String key,String observed) {
        if (!validSessionValue(observed)) return false;
        String required=session.get(key);
        if (dialect.has(Dialect.Feature.SQL_MODE) && key.equals("compatibility-mode")) {
            Set<String> actual=modeList(observed);
            if (actual==null || required!=null && !actual.equals(modeList(required))) return false;
            return backslash==Backslash.UNKNOWN ||
                    (backslash==Backslash.LITERAL)==actual.contains("NO_BACKSLASH_ESCAPES");
        }
        if (dialect==Dialect.POSTGRESQL && key.equals("escape-mode")) {
            Backslash observedEscape=pgEscape(observed);
            return observedEscape!=Backslash.UNKNOWN && observedEscape==backslash &&
                    (required==null || pgEscape(required)==observedEscape);
        }
        if (dialect==Dialect.SQLSERVER && (key.equals("null-mode") || key.equals("quoted-identifier"))) {
            String flag=Token.keyword(observed);
            if (!flag.equals("ON") && !flag.equals("OFF")) return false;
            if (key.equals("null-mode") && atLeast(14,0,0) && flag.equals("OFF")) return false;
            return required==null || required.equals(flag);
        }
        return required!=null && required.equals(observed);
    }

    private static final Pattern MODE_FLAG=Pattern.compile("[a-zA-Z0-9_]+");

    private Set<String> modeList(String declaration) {
        if (declaration.isEmpty()) return Collections.emptySet();
        Set<String> flags=new HashSet<>();
        for (String part:declaration.split(",",-1)) {
            String flag=part.trim();
            if (!MODE_FLAG.matcher(flag).matches() || !flags.add(Token.keyword(flag))) return null;
        }
        // Servers can report the combination name together with its implied
        // flags. Keep the name: ANSI also constrains outer aggregate references.
        // An unknown release must match the literal set, without expansion.
        if (baselineFamily()) SqlModes.expand(dialect,flags);
        return flags;
    }

    // Decode the declared session once. An unknown flag prevents negative
    // inference, but does not cancel an explicitly enabled lexical feature.
    private static final class SqlModes {
        final boolean complete,literal,identifier,emptyNull,pipes,signedDifference,ignoreSpace;
        static void expand(Dialect db,Set<String> flags) {
            if (flags.contains("ANSI")) {
                Collections.addAll(flags,"REAL_AS_FLOAT","PIPES_AS_CONCAT","ANSI_QUOTES","IGNORE_SPACE");
                if (db==Dialect.MYSQL) flags.add("ONLY_FULL_GROUP_BY");
            }
            if (flags.contains("TRADITIONAL")) {
                Collections.addAll(flags,"STRICT_TRANS_TABLES","STRICT_ALL_TABLES","NO_ZERO_IN_DATE",
                        "NO_ZERO_DATE","ERROR_FOR_DIVISION_BY_ZERO","NO_ENGINE_SUBSTITUTION");
                if (db==Dialect.MARIADB) flags.add("NO_AUTO_CREATE_USER");
            }
        }

        SqlModes(Dialect db,String declaration,boolean baseline) {
            boolean known=declaration!=null && db.has(Dialect.Feature.SQL_MODE);
            Set<String> flags=new HashSet<>();
            // An explicitly empty set is complete. Even when other flags
            // are unknown, retain independently declared positive evidence.
            if (known && !declaration.isEmpty()) for (String token:declaration.split(",",-1)) {
                String mode=Token.keyword(token.trim());
                if (!flags.add(mode) || !knownMode(db,mode) || !baseline && "TRADITIONAL".equals(mode)) known=false;
            }
            expand(db,flags);
            signedDifference=flags.contains("NO_UNSIGNED_SUBTRACTION");
            ignoreSpace=flags.contains("IGNORE_SPACE");
            complete=known;
            literal=flags.contains("NO_BACKSLASH_ESCAPES");
            identifier=flags.contains("ANSI_QUOTES");
            emptyNull=db==Dialect.MARIADB && flags.contains("EMPTY_STRING_IS_NULL");
            pipes=flags.contains("PIPES_AS_CONCAT");
        }
    }

    boolean ignoresFunctionSpace() {
        return reservesFunctionNames() && modes.complete && baselineFamily();
    }
    boolean reservesFunctionNames() { return dialect.has(Dialect.Feature.FUNCTION_SPACING) && modes.ignoreSpace; }

    enum IntegerDifference { SIGNED, UNSIGNED, UNCONFIRMED }
    IntegerDifference unsignedSubtraction() {
        if (!dialect.has(Dialect.Feature.SQL_MODE) || !baselineFamily()) return IntegerDifference.UNCONFIRMED;
        if (modes.signedDifference) return IntegerDifference.SIGNED;
        return modes.complete?IntegerDifference.UNSIGNED:IntegerDifference.UNCONFIRMED;
    }

    boolean pipesConcatenate() {
        return !dialect.has(Dialect.Feature.PIPES_MODE) || baselineFamily() && modes.complete && modes.pipes;
    }

    private static boolean knownMode(Dialect db,String mode) {
        switch (mode) {
            case "NO_UNSIGNED_SUBTRACTION":
            case "ANSI": case "TRADITIONAL": case "REAL_AS_FLOAT": case "PIPES_AS_CONCAT": case "IGNORE_SPACE":
            case "STRICT_TRANS_TABLES": case "STRICT_ALL_TABLES": case "NO_ENGINE_SUBSTITUTION":
            case "ERROR_FOR_DIVISION_BY_ZERO": case "NO_ZERO_IN_DATE": case "NO_ZERO_DATE":
            case "ONLY_FULL_GROUP_BY": case "NO_BACKSLASH_ESCAPES": case "ANSI_QUOTES": return true;
            case "EMPTY_STRING_IS_NULL": case "NO_AUTO_CREATE_USER": return db==Dialect.MARIADB;
            default: return false;
        }
    }

    enum EmptyInput { DISTINCT, SQL_NULL, UNKNOWN }

    // MariaDB SQL_MODE affects parsed literals and prepared parameters. It does
    // not establish that existing column data contains no empty strings.
    static EmptyInput defaultEmptyInput(Dialect dialect) {
        if (dialect.has(Dialect.Feature.EMPTY_IS_NULL)) return EmptyInput.SQL_NULL;
        return dialect==Dialect.MARIADB?EmptyInput.UNKNOWN:EmptyInput.DISTINCT;
    }

    EmptyInput emptyInput() {
        if (dialect!=Dialect.MARIADB) return defaultEmptyInput(dialect);
        if (!baselineFamily()) return EmptyInput.UNKNOWN;
        return modes.emptyNull?EmptyInput.SQL_NULL:modes.complete?EmptyInput.DISTINCT:EmptyInput.UNKNOWN;
    }

    /** SQL Server 14 and newer fix ANSI_NULLS to ON. */
    boolean standardNullComparison() {
        return dialect!=Dialect.SQLSERVER || atLeast(14,0,0) || "ON".equals(session.get("null-mode"));
    }

    enum GroupOrder { UNSPECIFIED, ASCENDING_KEYS, CONDITIONAL }

    GroupOrder groupOrder() {
        switch (dialect) {
            case MARIADB: return GroupOrder.ASCENDING_KEYS;
            case MYSQL: return atLeast(8,0,0)?GroupOrder.UNSPECIFIED:GroupOrder.CONDITIONAL;
            default: return GroupOrder.UNSPECIFIED;
        }
    }

    boolean supportsOrderSuppression() {
        return dialect==Dialect.MARIADB || dialect==Dialect.MYSQL && atLeast(5,7,0);
    }

    // Parse each catalog baseline with the same release aliases and bounds
    // as a user profile. Never compare a display label to a numeric release.
    private static final class Baselines {
        static final Map<Dialect,DialectProfile> profiles;
        static {
            Map<Dialect,DialectProfile> ranges=new EnumMap<>(Dialect.class);
            for (Dialect db:Dialect.values()) ranges.put(db,new DialectProfile(db,db.baseline));
            profiles=Collections.unmodifiableMap(ranges);
        }
    }

    boolean baselineFamily() {
        if (lower<0) return false;
        DialectProfile base=Baselines.profiles.get(dialect);
        return lower>=base.lower && upper<=base.upper;
    }
    // A partial version denotes a range. A baseline-only rule outside that
    // range provides no support evidence for earlier or later releases.
    boolean overlapsBaseline() {
        if (lower<0) return true;
        DialectProfile base=Baselines.profiles.get(dialect);
        return lower<=base.upper && upper>=base.lower;
    }

    public Map<String,String> productionSupport() {
        Map<String,String> support=new LinkedHashMap<>();
        for (DialectGrammar.Production production:DialectGrammar.Production.values())
            support.put(production.name(),production.support(this).name());
        return Collections.unmodifiableMap(support);
    }

    // COMPATIBLE is an independent database setting. The installed
    // release alone cannot authorize extended Oracle object names.
    private static final Pattern COMPATIBLE=Pattern.compile("([1-9][0-9]{0,3})(?:\\.([0-9]{1,2})(?:\\.[0-9]{1,2}){0,3})?");
    final int oracleNameBytes;
    private int oracleNameBytes() {
        if (!atLeast(12,2,0)) return 30;
        Matcher mode=COMPATIBLE.matcher(session.getOrDefault("compatibility-mode",""));
        if (!mode.matches()) return 30;
        int compatibility=Integer.parseInt(mode.group(1))*10000+
                (mode.group(2)==null?0:Integer.parseInt(mode.group(2))*100);
        return compatibility>=120200 && compatibility<=lower?128:30;
    }

    boolean beforeVersion(int encoded) {
        return upper>=0 && upper<encoded;
    }

    boolean atLeast(int major,int minor,int patch) {
        return lower>=major*10000+minor*100+patch;
    }

    // Only the server release at the start of the display string supplies a patch.
    // Driver, distribution and compatibility versions in a suffix are unrelated.
    private static final Pattern SERVER_RELEASE=Pattern.compile(
            "^([0-9]{1,4})(?:\\.([0-9]{1,4})(?:\\.([0-9]{1,9}))?)?(?=$|[. +_-])");

    // Only a leading product declaration is authoritative. A connector or
    // compatibility label in the suffix is not another server identity.
    private static final Pattern DISPLAY_PRODUCT=Pattern.compile(
            "^(Microsoft SQL Server|SQL Server|Oracle Database|Oracle|PostgreSQL|MySQL|MariaDB|Tibero)(?:\\s+|$)",
            Pattern.CASE_INSENSITIVE);
    // Only the server banner's build slot supplies numeric evidence.
    // Do not scan the rest of the line for driver, OS or KB versions.
    private static final Pattern SQL_SERVER_BUILD=Pattern.compile(
            "^([0-9]{4})(?:[ \\t]+R2)?(?:[ \\t]+\\([^()\\r\\n]{1,96}\\)){0,3}[ \\t]+-[ \\t]+(?=[0-9]+\\.[0-9]+\\.)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern MARIA_RELEASE=Pattern.compile(
            "^(?:5\\.5\\.5-)?[0-9]+(?:\\.[0-9]+){1,3}-MariaDB(?:$|[-+ ._])",Pattern.CASE_INSENSITIVE);
    private static final Pattern ORACLE_RELEASE=Pattern.compile(
            "^(?:([0-9]{1,2})(?:ai|[cgi])(?:R([12]))? +)?(?:(?:Enterprise|Standard|Express|Free) Edition(?: 2)? +)?Release +(?=[0-9])",
            Pattern.CASE_INSENSITIVE);

    private static Dialect productDialect(String product) {
        switch (product.toLowerCase(Locale.ROOT)) {
            case "oracle": case "oracle database": return Dialect.ORACLE;
            case "microsoft sql server": case "sql server": return Dialect.SQLSERVER;
            case "postgresql": return Dialect.POSTGRESQL;
            case "mysql": return Dialect.MYSQL;
            case "mariadb": return Dialect.MARIADB;
            case "tibero": return Dialect.TIBERO;
            default: return null;
        }
    }

    /** Compare collected server evidence. Legacy snapshots may only have the driver's display string. */
    public String environmentIssue(String product,String display,Integer major,Integer minor) {
        return environmentIssue(product,display,major,minor,null);
    }

    String environmentIssue(String product,String display,Integer major,Integer minor,String observedNullMode) {
        String name=product==null?"":product.trim().toLowerCase(Locale.ROOT);
        String release=display==null?"":display.trim();
        if (name.isEmpty()) return "JDBC_PRODUCT_UNCONFIRMED";
        Dialect declared=productDialect(name);
        Matcher prefix=DISPLAY_PRODUCT.matcher(release);
        Dialect displayed=null;
        if (prefix.find()) {
            displayed=productDialect(prefix.group(1));
            release=release.substring(prefix.end()).trim();
        }
        boolean maria=MARIA_RELEASE.matcher(release).find();
        if (declared==Dialect.MYSQL && (maria || displayed==Dialect.MARIADB)) declared=Dialect.MARIADB;
        if (declared!=dialect || displayed!=null && displayed!=dialect || maria && dialect!=Dialect.MARIADB)
            return "JDBC_PRODUCT_MISMATCH";
        if (major!=null && major<0 || minor!=null && minor<0) return "JDBC_PROFILE_MISMATCH";
        if (dialect==Dialect.MARIADB && release.startsWith("5.5.5-")) release=release.substring(6);
        if (dialect==Dialect.ORACLE && displayed==Dialect.ORACLE) {
            Matcher heading=ORACLE_RELEASE.matcher(release);
            if (heading.find()) {
                if (heading.group(1)!=null) {
                    int advertised=Integer.parseInt(heading.group(1));
                    if (major!=null && major!=advertised) return "JDBC_PROFILE_MISMATCH";
                    major=advertised;
                    if (heading.group(2)!=null) {
                        int family=Integer.parseInt(heading.group(2));
                        if (minor!=null && minor!=family) return "JDBC_PROFILE_MISMATCH";
                        minor=family;
                    }
                }
                release=release.substring(heading.end());
            }
        }
        if (dialect==Dialect.SQLSERVER && displayed==dialect) {
            Matcher banner=SQL_SERVER_BUILD.matcher(release);
            if (banner.find()) {
                int family;
                try { family=serverMajor(Integer.parseInt(banner.group(1))); }
                catch (InvalidInput unknown) { return "JDBC_VERSION_UNCONFIRMED"; }
                if (major!=null && major!=family) return "JDBC_PROFILE_MISMATCH";
                major=family;
                release=release.substring(banner.end());
                if (!SERVER_RELEASE.matcher(release).find()) return "JDBC_VERSION_UNCONFIRMED";
            }
        }
        Matcher server=SERVER_RELEASE.matcher(release);
        Integer patch=null;
        if (server.find()) {
            int parsed=Integer.parseInt(server.group(1));
            Integer second=server.group(2)==null?null:Integer.valueOf(server.group(2));
            if (dialect==Dialect.SQLSERVER && displayed==dialect && parsed>=100 && second==null) {
                try { parsed=serverMajor(parsed); }
                catch (IllegalArgumentException invalid) { return "JDBC_VERSION_UNCONFIRMED"; }
            }
            if (major!=null && major!=parsed || minor!=null && second!=null && !minor.equals(second))
                return "JDBC_PROFILE_MISMATCH";
            major=parsed;
            if (minor==null) minor=second;
            if (server.group(3)!=null) patch=Integer.valueOf(server.group(3));
        }
        if (dialect==Dialect.SQLSERVER && major!=null && major>=100) return "JDBC_PROFILE_MISMATCH";
        if (dialect==Dialect.SQLSERVER && major!=null && major>=14 &&
                ("OFF".equals(session.get("null-mode")) ||
                        observedNullMode!=null && !Token.sameWord(observedNullMode,"ON")))
            return "JDBC_SESSION_ATTRIBUTE_MISMATCH";
        if (lower<0) return "";
        if (major==null) return "JDBC_VERSION_UNCONFIRMED";
        int expected=lower/10000;
        if (major!=expected) return "JDBC_PROFILE_MISMATCH";
        if (upper-lower<9999) {
            if (minor==null) return "JDBC_VERSION_UNCONFIRMED";
            if (minor!=(lower/100)%100) return "JDBC_PROFILE_MISMATCH";
        }
        if (upper==lower) {
            if (patch==null) return "JDBC_PATCH_VERSION_UNCONFIRMED";
            if (patch!=lower%100) return "JDBC_PROFILE_MISMATCH";
        }
        return "";
    }

    enum Execution { ACTIVE, INACTIVE, UNKNOWN }

    private boolean mysql84Comments() {
        return dialect==Dialect.MYSQL && lower>=80400 && upper<80500;
    }

    // In MySQL 8.4 a sixth digit belongs to the gate only before whitespace.
    // Never consume a leading digit of the executable body as part of its guard.
    int commentPrefix(String text) {
        int start=text.startsWith("/*M!")?4:3;
        if (!mysql84Comments()) return commentPrefix(text,start,text.length());
        int end=commentPrefix(text,start,Math.min(start+6,text.length()));
        if (end==start+6 && (end==text.length() || " \t\n\r\f\u000b".indexOf(text.charAt(end))<0)) return start+5;
        return end;
    }

    private static int commentPrefix(String text,int end,int limit) {
        while (end<limit && text.charAt(end)>='0' && text.charAt(end)<='9') {
            if ((end&8191)==0) SqlEngine.checkAnalysisCancellation();
            end++;
        }
        return end;
    }

    int executableBodyStart(String raw,int at) throws SqlProblem {
        int prefix=commentPrefix(raw);
        // MySQL 8.0 and 8.4 accept the closing delimiter immediately
        // after the five-digit guard. No SQL character is consumed.
        if (dialect==Dialect.MYSQL && (baselineFamily() || mysql84Comments()) &&
                prefix==raw.length()-2 && prefix==8 && raw.startsWith("/*!")) return prefix;
        if (prefix>=raw.length()-2 || raw.charAt(prefix)>' ')
            throw new SqlProblem("EXECUTABLE_COMMENT_BOUNDARY_REQUIRED",at);
        return prefix;
    }

    boolean blockHintsPossible() {
        return dialect.has(Dialect.Feature.BLOCK_HINT) &&
                !(dialect==Dialect.MARIADB && beforeVersion(120000));
    }

    private static final int MYSQL_GATE_FIRST=50700,MYSQL_GATE_LAST=99999;

    Map<String,String> commentEvidence() {
        Map<String,String> result=new java.util.LinkedHashMap<>();
        result.put("lineEnd",dialect.has(Dialect.Feature.LF_LINE_COMMENT)?"LF":"CR_OR_LF");
        result.put("dash",dialect.has(Dialect.Feature.DASH_REQUIRES_SPACE)?"SEPARATOR_REQUIRED":"UNCONDITIONAL");
        result.put("hash",Boolean.toString(dialect.hashComments()));
        result.put("nested",Boolean.toString(dialect.nestedComments()));
        result.put("lineHints",Boolean.toString(dialect.has(Dialect.Feature.LINE_HINT)));
        result.put("blockHintsPossible",Boolean.toString(blockHintsPossible()));
        if (dialect.has(Dialect.Feature.VERSION_COMMENT)) {
            result.put("serverGate",baselineFamily() || mysql84Comments()?lower+".."+upper:"UNKNOWN");
            if (mysql84Comments()) result.put("guardDigits","5_OR_6_BEFORE_WHITESPACE");
            result.put("mariaPrefix",Boolean.toString(dialect.has(Dialect.Feature.MARIA_COMMENT)));
            if (dialect==Dialect.MARIADB)
                result.put("ignoredMysqlGates",MYSQL_GATE_FIRST+".."+MYSQL_GATE_LAST);
        }
        return Collections.unmodifiableMap(result);
    }

    Execution comment(String text) {
        boolean maria=text.startsWith("/*M!");
        if (!(maria || text.startsWith("/*!"))) return Execution.INACTIVE;
        if (!dialect.has(Dialect.Feature.VERSION_COMMENT) || maria && !dialect.has(Dialect.Feature.MARIA_COMMENT)) return Execution.INACTIVE;
        int start=maria?4:3;
        boolean mysql84=mysql84Comments();
        int end=mysql84?commentPrefix(text):commentPrefix(text,start,Math.min(text.length(),start+7));
        if (end==start) return Execution.ACTIVE;
        if (mysql84 && end-start<5) return Execution.INACTIVE;
        if (end-start!=5 && !((dialect==Dialect.MARIADB || mysql84) && end-start==6)) return Execution.UNKNOWN;
        if (!mysql84 && !baselineFamily()) return Execution.UNKNOWN;
        int gate=Integer.parseInt(text.substring(start,end));
        if (dialect==Dialect.MARIADB && !maria && gate>=MYSQL_GATE_FIRST && gate<=MYSQL_GATE_LAST) return Execution.INACTIVE;
        if (lower>=gate) return Execution.ACTIVE;
        if (upper<gate) return Execution.INACTIVE;
        return Execution.UNKNOWN;
    }
}
