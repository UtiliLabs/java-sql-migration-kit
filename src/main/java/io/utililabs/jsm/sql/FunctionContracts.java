package io.utililabs.jsm.sql;

import java.math.BigInteger;
import java.util.*;
import net.sf.jsqlparser.expression.*;

/** Native signatures and their evaluation contracts. Unresolved overloads cannot enter a patch. */
final class FunctionContracts {
    /** Signature of a resolved numeric invocation, retained even after constant folding. */
    static final class Invocation {
        final ExpressionReader.Operation operation;
        private final List<SqlType> inputs;
        private final SqlType output;
        private final TypedValue.Nullability nullable;

        Invocation(ExpressionReader.Operation operation,List<SqlType> inputs,SqlType output,
                   TypedValue.Nullability nullable) {
            this.operation=operation;
            this.inputs=Collections.unmodifiableList(new ArrayList<>(inputs));
            this.output=output;
            this.nullable=nullable;
        }

        void verifyOutput(Invocation other,int at) throws SqlProblem {
            if (other!=null && operation==other.operation && !SqlType.sameResultDomain(output,other.output))
                throw new SqlProblem("RESULT_CONTRACT_CHANGED",at,"TYPE",
                        operation+" "+SqlType.evidence(output)+" → "+SqlType.evidence(other.output));
        }

        boolean equivalent(Invocation other) {
            if (other==null || operation!=other.operation || nullable!=other.nullable ||
                    !SqlType.sameResultDomain(output,other.output) || inputs.size()!=other.inputs.size()) return false;
            for (int i=0;i<inputs.size();i++)
                if (!SqlType.sameResultDomain(inputs.get(i),other.inputs.get(i))) return false;
            return true;
        }

        String evidence() {
            return signature(operation,inputs.size(),inputs::get)+" -> "+SqlType.evidence(output)+" "+nullable;
        }
    }

    static String signature(ExpressionReader.Operation operation,int count,java.util.function.IntFunction<SqlType> input) {
        StringJoiner types=new StringJoiner(",",operation.name()+"(",")");
        for (int i=0;i<Math.min(16,count);i++) types.add(SqlType.evidence(input.apply(i)));
        if (count>16) types.add("... TOTAL "+count);
        return types.toString();
    }

    // Probes may run before a parser node has been validated. Only requireName
    // turns an absent node into a diagnostic at its original SQL offset.
    static List<String> nameParts(Function call) {
        return call==null?null:call.getMultipartName();
    }

    static boolean validName(List<String> parts) {
        if (parts==null) return false;
        try {
            int count=parts.size();
            if (count<=0 || count>SqlLexer.TOKEN_LIMIT) return false;
            Iterator<?> names=parts.iterator();
            if (names==null) return false;
            int seen=0;
            while (names.hasNext()) {
                if (seen++>=count) return false;
                Object part=names.next();
                if (!(part instanceof String) || ((String)part).trim().isEmpty()) return false;
            }
            return seen==count && parts.size()==count;
        } catch (ConcurrentModificationException | NoSuchElementException | IndexOutOfBoundsException | ClassCastException invalid) {
            return false;
        }
    }

    // Grammar keys never replace the physical spelling or the UDF lookup key.
    // Only explicit pg_catalog ownership establishes the built-in namespace.
    static String nativeKey(List<String> parts,Dialect db) {
        if (db==null || !validName(parts)) return "";
        if (db!=Dialect.POSTGRESQL) return parts.size()==1?Token.keyword(parts.get(0)):"";
        if (parts.size()!=2 || !"PG_CATALOG".equals(catalogPart(parts.get(0)))) return "";
        return catalogPart(parts.get(1));
    }

    private static String catalogPart(String part) {
        if (part.charAt(0)!='"') return Token.keyword(part);
        int end=part.length()-1;
        if (end<2 || part.charAt(end)!='"') return "";
        for (int i=1;i<end;i++) {
            char c=part.charAt(i);
            if (c!='_' && (c<'a' || c>'z') && (i==1 || c<'0' || c>'9')) return "";
        }
        return Token.keyword(part.substring(1,end));
    }

    static String nativeName(List<String> parts,Dialect db) {
        String key=nativeKey(parts,db);
        for (int i=0;i<key.length();i++) if (key.charAt(i)>127) return "";
        return db==Dialect.POSTGRESQL && !key.isEmpty()?"pg_catalog."+key:key;
    }

    // A signature cannot establish the connection state, XPath behaviour
    // or XML entity policy. Never include argument text in failure evidence.
    // PostgreSQL 16 §§9.15,9.27, MySQL 8 §§14.11,14.15, MariaDB 10.11
    // Information Functions and ExtractValue, Oracle 19c SYS_CONTEXT/XMLQuery,
    // SQL Server 2022 SESSION_CONTEXT.
    static void checkRuntimeContract(List<String> parts,Dialect db,int at) throws SqlProblem {
        checkGenerator(parts,db,at);
        int size=parts.size();
        if (size>2) return;
        String name=parts.get(size-1);
        String role=null;
        switch (db) {
            case POSTGRESQL:
                if (size==2 && !"PG_CATALOG".equals(catalogPart(parts.get(0)))) return;
                switch (catalogPart(name)) {
                    case "CURRENT_SETTING": role="SESSION_READ"; break;
                    case "SET_CONFIG": role="SESSION_WRITE"; break;
                    case "XPATH": case "XPATH_EXISTS": role="XML_PATH"; break;
                    case "XML_IS_WELL_FORMED": case "XML_IS_WELL_FORMED_DOCUMENT":
                    case "XML_IS_WELL_FORMED_CONTENT": role="XML_VALIDATION"; break;
                    default: return;
                }
                break;
            case MYSQL:
            case MARIADB:
                if (size!=1) return;
                switch (Token.keyword(name)) {
                    case "CONNECTION_ID": role="CONNECTION_IDENTITY"; break;
                    case "LAST_INSERT_ID": role="GENERATED_KEY_STATE"; break;
                    case "EXTRACTVALUE": role="XML_PATH"; break;
                    case "UPDATEXML": role="XML_REPLACEMENT"; break;
                    default: return;
                }
                break;
            case ORACLE:
                if (size==2 && !"SYS".equals(SchemaCatalog.identifier(parts.get(0),db))) return;
                switch (SchemaCatalog.identifier(name,db)) {
                    case "SYS_CONTEXT": role="SESSION_READ"; break;
                    case "XMLQUERY": case "XMLEXISTS": case "EXTRACTVALUE": role="XML_PATH"; break;
                    default: return;
                }
                break;
            case SQLSERVER:
                if (size==1 && Token.sameWord("SESSION_CONTEXT",name)) role="SESSION_READ";
                break;
            default: return;
        }
        if (role!=null) throw new SqlProblem(role.startsWith("XML_")?"XML_FUNCTION_CONTRACT_REQUIRED":
                "SESSION_FUNCTION_CONTRACT_REQUIRED",at,role,role+" → EVALUATION_SCOPE → RESULT_CONTRACT");
    }

    // The generator state belongs to the session or call site, not the argument
    // type signature. A routine mapping cannot certify the sequence of draws.
    // PostgreSQL 16 §9.3 Random Functions, Oracle 19c PL/SQL Packages DBMS_RANDOM,
    // MySQL 8.0 Mathematical Functions RAND, MariaDB 10.11 Numeric Functions RAND,
    // SQL Server 2022 Transact-SQL RAND (Remarks) and NEWID (Examples).
    static void checkGenerator(List<String> parts,Dialect db,int at) throws SqlProblem {
        if (!validName(parts)) throw new SqlProblem("AST_EXPRESSION_INCOMPLETE",at);
        int n=parts.size();
        String name=parts.get(n-1);
        String effect=null;
        // UUID families are classified by result representation, independently
        // of the random-state API. PostgreSQL 16 §9.14, MySQL 8 §14.23,
        // MariaDB UUID/UUID_SHORT and Oracle 19c SYS_GUID.
        switch (db) {
            case MYSQL:
            case MARIADB:
                if (n!=1) return;
                if (Token.sameWord("RAND",name)) effect="RANDOM_DRAW";
                else if (Token.sameWord("UUID",name)) effect="UUID_TEXT";
                else if (Token.sameWord("UUID_SHORT",name)) effect="UUID_INTEGER";
                break;
            case SQLSERVER:
                if (n!=1) return;
                if (Token.sameWord("RAND",name)) effect="RANDOM_DRAW";
                else if (Token.sameWord("NEWID",name)) effect="UNIQUEIDENTIFIER";
                break;
            case POSTGRESQL:
                if (n>2 || n==2 && !"pg_catalog".equals(SchemaCatalog.identifier(parts.get(0),db))) return;
                if (!Token.sameWord("random",name) && !Token.sameWord("setseed",name) &&
                        !Token.sameWord("gen_random_uuid",name) && !name.startsWith("\"")) return;
                switch (SchemaCatalog.identifier(name,db)) {
                    case "random": effect="RANDOM_DRAW"; break;
                    case "setseed": effect="RANDOM_SEED"; break;
                    case "gen_random_uuid": effect="UUID_NATIVE"; break;
                    default: return;
                }
                break;
            case ORACLE:
                if ((n==1 || n==2 && "SYS".equals(SchemaCatalog.identifier(parts.get(0),db))) &&
                        "SYS_GUID".equals(SchemaCatalog.identifier(name,db))) {
                    effect="GUID_RAW";
                    break;
                }
                if (n<2 || n>3 || n==3 && !"SYS".equals(SchemaCatalog.identifier(parts.get(0),db))) return;
                if (!"DBMS_RANDOM".equals(SchemaCatalog.identifier(parts.get(n-2),db))) return;
                switch (SchemaCatalog.identifier(name,db)) {
                    case "NORMAL": case "RANDOM": case "STRING": case "VALUE": effect="RANDOM_DRAW"; break;
                    case "SEED": effect="RANDOM_SEED"; break;
                    default: return;
                }
                break;
            default: return;
        }
        if (effect!=null) throw generatorProblem(at,effect);
    }

    // Oracle allows no-argument package calls without parentheses. Only
    // consider the normalized name after exhausting visible column bindings.
    static void checkBareGenerator(List<String> qualifier,String name,int at) throws SqlProblem {
        int n=qualifier.size();
        if ((n==1 || n==2 && "SYS".equals(qualifier.get(0))) && "DBMS_RANDOM".equals(qualifier.get(n-1)) &&
                ("NORMAL".equals(name) || "RANDOM".equals(name) || "VALUE".equals(name)))
            throw generatorProblem(at,"RANDOM_DRAW");
    }

    private static SqlProblem generatorProblem(int at,String effect) {
        return new SqlProblem("RANDOM_STATE_CONTRACT_REQUIRED",at,effect,
                    effect+" → EVALUATION_COUNT → RESULT_CONTRACT");
    }

    // Recognition probes can run before full call validation. Validate the
    // erased list element at the point of use, before the JVM inserts a cast.
    /** Freeze bounded signatures before arity-dependent indexing, iteration or slicing. */
    static List<Expression> arguments(Function call,int min,int max,int at,String form) throws SqlProblem {
        if (call==null) throw new SqlProblem("AST_EXPRESSION_INCOMPLETE",at);
        List<?> inputs=call.getParameters();
        if (inputs==null && min==0) return Collections.emptyList();
        if (inputs==null) throw new SqlProblem(form,at);
        List<Expression> snapshot=new ArrayList<>();
        SqlSyntax.visitParts(inputs,call,at,item->{
            if (snapshot.size()>=max) throw new SqlProblem(form,at);
            snapshot.add(SqlSyntax.astPart(item,Expression.class,at));
        });
        if (snapshot.size()<min) throw new SqlProblem(form,at);
        return snapshot;
    }

    static List<Expression> arguments(Function call,int at) throws SqlProblem {
        return arguments(call,0,SqlLexer.TOKEN_LIMIT,at,"AST_EXPRESSION_INCOMPLETE");
    }

    static Expression argument(Function call,int index,int at) throws SqlProblem {
        Expression child=SqlSyntax.astAt(call==null?null:call.getParameters(),index,Expression.class,at);
        if (child==call) throw new SqlProblem("AST_EXPRESSION_INCOMPLETE",at);
        return child;
    }

    static List<String> requireName(Function call,int at) throws SqlProblem {
        List<String> parts=nameParts(call);
        if (!validName(parts)) throw new SqlProblem("AST_EXPRESSION_INCOMPLETE",at);
        requireArguments(call,call.getParameters(),at);
        requireArguments(call,call.getNamedParameters(),at);
        return parts;
    }

    // No argument list is valid for a zero-arity function. A missing element
    // in a present list is a broken AST, distinct from an explicit SQL NULL.
    private static void requireArguments(Function owner,List<?> arguments,int at) throws SqlProblem {
        if (arguments!=null) SqlSyntax.astParts(arguments,Expression.class,owner,at,null);
    }

    static boolean simple(Function call,String name) {
        List<String> parts=nameParts(call);
        return validName(parts) && parts.size()==1 && Token.sameWord(name,parts.get(0));
    }

    static boolean firstNonNull(Function call,Dialect db) {
        List<String> names=nameParts(call);
        return validName(names) && names.size()==1 && acceptsNullFallback(names.get(0),db);
    }

    static boolean acceptsNullFallback(String name,Dialect db) {
        if (name==null || db==null) return false;
        switch (Token.keyword(name)) {
            case "COALESCE": return true;
            case "NVL": return db.has(Dialect.Feature.NVL);
            case "IFNULL": return db.has(Dialect.Feature.IFNULL);
            case "ISNULL": return db==Dialect.SQLSERVER;
            default: return false;
        }
    }

    static boolean sameNativeSpelling(String raw,String expected) {
        if (Token.sameWord(raw,expected)) return true;
        if (raw==null || expected==null || !Token.matches(expected,0,"pg_catalog.")) return false;
        int dot=raw.indexOf('.');
        return dot>0 && dot<raw.length()-1 && dot==raw.lastIndexOf('.') &&
                "PG_CATALOG".equals(catalogPart(raw.substring(0,dot))) &&
                Token.sameWord(catalogPart(raw.substring(dot+1)),expected.substring(11));
    }

    /** After resolution, transfer only the local built-in spelling. Source
     * delimiters could turn it into a user identifier on another server. */
    static String localSpelling(String resolved) {
        String local=resolved.substring(resolved.lastIndexOf('.')+1);
        return local.startsWith("\"") && !catalogPart(local).isEmpty()
                ?local.substring(1,local.length()-1):local;
    }

    /** Style only the unquoted built-in name. Keep system schema spelling canonical. */
    static String builtinCase(String original,String replacement) {
        String word=localSpelling(original);
        if (word.isEmpty()) return replacement;
        if (word.equals(word.toLowerCase(Locale.ROOT))) return replacement.toLowerCase(Locale.ROOT);
        if (word.length()<2 || !Character.isUpperCase(word.charAt(0)) ||
                !word.substring(1).equals(word.substring(1).toLowerCase(Locale.ROOT))) return replacement;
        int start=replacement.lastIndexOf('.')+1;
        if (start>=replacement.length()) return replacement;
        return replacement.substring(0,start)+Character.toUpperCase(replacement.charAt(start))+
                replacement.substring(start+1).toLowerCase(Locale.ROOT);
    }

    static String nullFallbackName(String current,Dialect db) {
        if (acceptsNullFallback(current,db)) return current;
        return builtinCase(current,"COALESCE");
    }
    static boolean substring(Dialect db,String name) {
        return Token.sameWord(substringName(db),name) || db.has(Dialect.Feature.SUBSTRING_ALIAS) && Token.sameWord("SUBSTRING",name);
    }

    static boolean maskInteger(String name,Dialect db,int index) {
        return index>0 && (substring(db,name) || index==1 &&
                (Token.sameWord(name,characterName(db,TextValue.Op.LPAD)) ||
                 Token.sameWord(name,characterName(db,TextValue.Op.RPAD)) ||
                 Token.sameWord(name,joinName(db,TextValue.Op.REPEAT))));
    }

    static boolean maskTransform(String name,Dialect dialect) {
        return substring(dialect,name) || TextTrim.directional(dialect,name)!=null ||
                Token.sameWord(name,replaceName(dialect)) ||
                Token.sameWord(name,characterName(dialect,TextValue.Op.LOWER)) ||
                Token.sameWord(name,characterName(dialect,TextValue.Op.UPPER)) ||
                Token.sameWord(name,characterName(dialect,TextValue.Op.LPAD)) ||
                Token.sameWord(name,characterName(dialect,TextValue.Op.RPAD)) ||
                Token.sameWord(name,joinName(dialect,TextValue.Op.CONCATENATE)) ||
                Token.sameWord(name,joinName(dialect,TextValue.Op.CONCAT_WS)) ||
                Token.sameWord(name,joinName(dialect,TextValue.Op.REPEAT));
    }

    static Rule characterRule(TextValue.Op operation) {
        switch (operation) {
            case SUBSTRING: return Rule.STRING_SLICE;
            case REPLACE: return Rule.STRING_REPLACE;
            case LPAD: case RPAD: return Rule.STRING_PAD;
            case LOWER: case UPPER: return Rule.STRING_CASE;
            case NUMERIC_DISPLAY: return Rule.NUMERIC_DISPLAY;
            default: return null;
        }
    }

    static String characterSpelling(Dialect db,TextValue.Op operation) {
        switch (operation) {
            case SUBSTRING: return substringName(db);
            case REPLACE: return replaceName(db);
            case LPAD: case RPAD: case LOWER: case UPPER: return characterName(db,operation);
            case NUMERIC_DISPLAY: return numericDisplayName(db);
            default: return null;
        }
    }

    static boolean characterRewrite(Dialect from,Dialect to,TextValue.Op operation) {
        String source=characterSpelling(from,operation),target=characterSpelling(to,operation);
        if (source==null || target==null) return false;
        if (operation!=TextValue.Op.SUBSTRING) return !Token.sameWord(source,target);
        // Check every accepted spelling, including an alias the source does
        // not emit. Position semantics can require a patch without a rename.
        return !substring(to,source) || from.has(Dialect.Feature.SUBSTRING_ALIAS) && !substring(to,"SUBSTRING") ||
                from.has(Dialect.Feature.ZERO_SLICE_FIRST) && !to.has(Dialect.Feature.ZERO_SLICE_FIRST) ||
                from.has(Dialect.Feature.END_RELATIVE_SLICE) && !to.has(Dialect.Feature.END_RELATIVE_SLICE);
    }

    static boolean rewriteSlicePosition(String raw,Dialect target) {
        if (raw.startsWith("-") && !raw.matches("-0+")) return !target.has(Dialect.Feature.END_RELATIVE_SLICE);
        return raw.matches("-?0+") && !target.has(Dialect.Feature.ZERO_SLICE_FIRST);
    }

    static String substringName(Dialect db) {
        switch (db) {
            case POSTGRESQL: return "pg_catalog.substr";
            case SQLSERVER: return "SUBSTRING";
            default: return "SUBSTR";
        }
    }

    static String replaceName(Dialect dialect) {
        return dialect==Dialect.POSTGRESQL?"pg_catalog.replace":"REPLACE";
    }

    static String joinName(Dialect db,TextValue.Op operation) {
        switch (operation) {
            case CONCATENATE: return db==Dialect.POSTGRESQL?"pg_catalog.concat":"CONCAT";
            case CONCAT_WS:
                switch (db) {
                    case POSTGRESQL: return "pg_catalog.concat_ws";
                    case MYSQL: case MARIADB: case SQLSERVER: return "CONCAT_WS";
                    default: return null;
                }
            case REPEAT:
                switch (db) {
                    case POSTGRESQL: return "pg_catalog.repeat";
                    case MYSQL: case MARIADB: return "REPEAT";
                    case SQLSERVER: return "REPLICATE";
                    default: return null;
                }
            default: return null;
        }
    }

    static boolean trimSpace(DialectProfile profile) {
        return DialectGrammar.Production.SPACE_TRIM.accepts(profile);
    }

    static String numericDisplayName(Dialect db) {
        switch (db) {
            case ORACLE: case TIBERO: return "TO_CHAR";
            case POSTGRESQL: return "pg_catalog.to_char";
            default: return null;
        }
    }

    static boolean spacePadding(DialectProfile profile) {
        switch (profile.dialect) {
            case POSTGRESQL: case ORACLE: return true;
            case MARIADB: return profile.atLeast(10,11,0);
            default: return false;
        }
    }

    static String characterName(Dialect db,TextValue.Op op) {
        if (db==Dialect.SQLSERVER && (op==TextValue.Op.LPAD || op==TextValue.Op.RPAD)) return null;
        return db==Dialect.POSTGRESQL?"pg_catalog."+op.name().toLowerCase(Locale.ROOT):op.name();
    }

    static String binaryCollation(Dialect db) {
        switch (db) {
            case POSTGRESQL: return "\"C\"";
            case SQLSERVER: return "Latin1_General_100_BIN2";
            default: return null;
        }
    }

    static boolean utf8PatternDialect(Dialect db) {
        return db==Dialect.MYSQL || db==Dialect.MARIADB;
    }

    static String patternCollation(DialectProfile profile) {
        if (!utf8PatternDialect(profile.dialect)) return binaryCollation(profile.dialect);
        return profile.textWidth==DialectProfile.TextWidth.UTF8_CODE_POINTS &&
                Token.sameWord("utf8mb4",profile.session.get("charset"))?"utf8mb4_bin":null;
    }

    static boolean isBinaryCollation(String spelling,Dialect db) {
        String collation=binaryCollation(db);
        return collation!=null && (db==Dialect.POSTGRESQL?collation.equals(spelling):Token.sameWord(collation,spelling));
    }

    static NumericRounding.Operation rounding(Function call,Dialect db) {
        List<String> name=nameParts(call);
        switch (nativeKey(name,db)) {
            case "FLOOR": return NumericRounding.Operation.FLOOR;
            case "CEIL": return db.has(Dialect.Feature.ROUND_MODE_ARGUMENT)?null:NumericRounding.Operation.CEIL;
            case "CEILING": return db.has(Dialect.Feature.ROUND_MODE_ARGUMENT) || db.has(Dialect.Feature.CEILING_ALIAS) || db.has(Dialect.Feature.CATALOG_ROUNDING)?
                    NumericRounding.Operation.CEIL:null;
            case "ROUND": return NumericRounding.Operation.ROUND;
            case "TRUNC": return !db.has(Dialect.Feature.ROUND_MODE_ARGUMENT) && !db.has(Dialect.Feature.TRUNCATE_SCALE)?NumericRounding.Operation.TRUNC:null;
            case "TRUNCATE": return db.has(Dialect.Feature.TRUNCATE_SCALE)?NumericRounding.Operation.TRUNC:null;
            default: return null;
        }
    }

    static String roundingName(NumericRounding.Operation operation,Dialect db) {
        switch (operation) {
            case CEIL: return db.has(Dialect.Feature.ROUND_MODE_ARGUMENT)?"CEILING":db.has(Dialect.Feature.CATALOG_ROUNDING)?"pg_catalog.ceil":"CEIL";
            case TRUNC: return db.has(Dialect.Feature.ROUND_MODE_ARGUMENT)?"ROUND":db.has(Dialect.Feature.TRUNCATE_SCALE)?"TRUNCATE":
                    db.has(Dialect.Feature.CATALOG_ROUNDING)?"pg_catalog.trunc":"TRUNC";
            default: return db.has(Dialect.Feature.CATALOG_ROUNDING)?"pg_catalog."+operation.name().toLowerCase(Locale.ROOT):operation.name();
        }
    }

    static boolean power(Function call,Dialect db) {
        return "POWER".equals(nativeKey(nameParts(call),db));
    }

    static boolean remainder(Function call,Dialect db) {
        return db!=Dialect.SQLSERVER && "MOD".equals(nativeKey(nameParts(call),db));
    }
    static AggregateValue.Operation aggregate(Function call,Dialect dialect) {
        return aggregate(nameParts(call),dialect);
    }

    static AggregateValue.Operation aggregate(List<String> names,Dialect dialect) {
        switch (nativeKey(names,dialect)) {
            case "MIN": return AggregateValue.Operation.MIN;
            case "MAX": return AggregateValue.Operation.MAX;
            case "SUM": return AggregateValue.Operation.SUM;
            case "AVG": return AggregateValue.Operation.AVG;
            case "COUNT": return AggregateValue.Operation.COUNT;
            case "COUNT_BIG": return dialect==Dialect.SQLSERVER?AggregateValue.Operation.COUNT:null;
            default: return null;
        }
    }

    static SqlType aggregateResult(AggregateValue.Operation operation,Dialect dialect,String name,TypedValue input,int offset) throws SqlProblem {
        if (operation==AggregateValue.Operation.COUNT) {
            if (dialect==Dialect.ORACLE || dialect==Dialect.TIBERO) throw new SqlProblem("AGGREGATE_COUNT_DOMAIN_REQUIRED",offset);
            if (dialect==Dialect.SQLSERVER && Token.sameWord(name,"COUNT"))
                throw new SqlProblem("AGGREGATE_COUNT_OVERFLOW_PROFILE_REQUIRED",offset);
            return SqlType.signed(IntegerType.BIGINT);
        }
        // MIN and MAX select one input. Never extend this rule to floating
        // arithmetic or to columns without finite, exact input evidence.
        if ((operation==AggregateValue.Operation.MIN || operation==AggregateValue.Operation.MAX) &&
                input!=null && input.provenCastResult() && input.type().binaryFloat() &&
                SqlType.binaryFloatProfile(dialect)) return input.type();
        if (input==null || input.type()==null || input.type().integer==null)
            throw new SqlProblem("AGGREGATE_INPUT_DOMAIN_REQUIRED",offset);
        return input.type();
    }
    enum FormatUse { PARSE_DATETIME, RENDER, RENDER_DATE, RENDER_CLR }
    private static final Map<Dialect,Map<String,FormatUse>> formats=new EnumMap<>(Dialect.class);
    static {
        register(Dialect.ORACLE,FormatUse.PARSE_DATETIME,"TO_DATE","TO_TIMESTAMP");
        register(Dialect.POSTGRESQL,FormatUse.PARSE_DATETIME,"TO_DATE","TO_TIMESTAMP");
        register(Dialect.TIBERO,FormatUse.PARSE_DATETIME,"TO_DATE","TO_TIMESTAMP");
        register(Dialect.MYSQL,FormatUse.PARSE_DATETIME,"STR_TO_DATE");
        register(Dialect.MARIADB,FormatUse.PARSE_DATETIME,"STR_TO_DATE");
        register(Dialect.ORACLE,FormatUse.RENDER,"TO_CHAR");
        register(Dialect.POSTGRESQL,FormatUse.RENDER,"TO_CHAR");
        register(Dialect.TIBERO,FormatUse.RENDER,"TO_CHAR");
        register(Dialect.MYSQL,FormatUse.RENDER_DATE,"DATE_FORMAT");
        register(Dialect.MARIADB,FormatUse.RENDER_DATE,"DATE_FORMAT");
        register(Dialect.SQLSERVER,FormatUse.RENDER_CLR,"FORMAT");
    }

    private static void register(Dialect db,FormatUse use,String... names) {
        Map<String,FormatUse> entries=formats.computeIfAbsent(db,ignored->new HashMap<>());
        for (String name:names) entries.put(name,use);
    }

    static FormatUse formatUse(Function call,Dialect db) {
        List<String> name=nameParts(call);
        if (db==null || !validName(name) || call.getParameters()==null || call.getParameters().size()!=2) return null;
        // Unqualified format names still participate in diagnostics and overload analysis.
        String key=name.size()==1?Token.keyword(name.get(0)):nativeKey(name,db);
        return formats.get(db).get(key);
    }

    static boolean temporalArgument(Expression value,SqlType type) {
        return type!=null && type.temporal() || value instanceof DateTimeLiteralExpression ||
                value instanceof TimestampValue || value instanceof DateValue;
    }

    static boolean isAbsolute(Function call,Dialect db) {
        List<String> names=nameParts(call);
        return (db==Dialect.SQLSERVER || db==Dialect.POSTGRESQL) && "ABS".equals(nativeKey(names,db));
    }

    static IntegerType absoluteType(Dialect db, IntegerType argument, int pos) throws SqlProblem {
        if (db == Dialect.POSTGRESQL) return argument;
        if (db == Dialect.SQLSERVER) return argument==IntegerType.SMALLINT || argument==IntegerType.UNSIGNED_TINYINT?IntegerType.INTEGER:argument;
        throw new SqlProblem("FUNCTION_OVERLOAD_EVIDENCE_REQUIRED", pos);
    }

    static BigInteger absoluteValue(BigInteger value, IntegerType result, int pos) throws SqlProblem {
        BigInteger absolute = value == null ? null : value.abs();
        if (!result.contains(absolute)) throw new SqlProblem("FUNCTION_OVERFLOW_CONTRACT", pos);
        return absolute;
    }

    static SqlProblem unresolved(Function call, SqlType argument, Dialect from, Dialect to, int offset) throws SqlProblem {
        List<String> parts=requireName(call,offset);
        checkRuntimeContract(parts,from,offset);
        FormatUse use=formatUse(call,from);
        if (use!=null) {
            Expression pattern=argument(call,1,offset);
            if (!(pattern instanceof StringValue)) return new SqlProblem("FORMAT_RUNTIME_MASK_DOMAIN_REQUIRED",offset);
            if (use==FormatUse.PARSE_DATETIME) return new SqlProblem("FORMAT_INPUT_CALENDAR_AND_ERROR_REQUIRED",offset);
            if (use==FormatUse.RENDER_CLR) return new SqlProblem("FORMAT_RETURN_SESSION_REQUIRED",offset);
            String mask=LiteralQuotes.parsed((StringValue)pattern,offset);
            // TO_CHAR also accepts numeric values. The overload must be proved before adopting a date model.
            Expression value=argument(call,0,offset);
            boolean temporal = use==FormatUse.RENDER_DATE || temporalArgument(value,argument);
            if (!temporal) {
                if (argument!=null && (argument.family==SqlType.Family.EXACT_DECIMAL || argument.family==SqlType.Family.SIGNED_INTEGER))
                    return new SqlProblem(NumericFormat.parse(mask,offset).reviewReason(),offset);
                return new SqlProblem("FORMAT_INPUT_TYPE_REQUIRED", offset);
            }
            TemporalFormat format = TemporalFormat.parse(mask, from, offset);
            if (format.requiresWeekdaySession()) return new SqlProblem("FORMAT_WEEKDAY_SESSION_REQUIRED",offset);
            if (from == Dialect.TIBERO) return new SqlProblem("FUNCTION_OVERLOAD_EVIDENCE_REQUIRED", offset);
            return new SqlProblem(format.directlyRepresentable(to) ? "FORMAT_RETURN_SESSION_REQUIRED"
                    : "FORMAT_EXACT_RENDERING_REQUIRED", offset);
        }
        if (parts.size()>1) return new SqlProblem("QUALIFIED_FUNCTION_MAPPING_REQUIRED",offset);
        return new SqlProblem("FUNCTION_SIGNATURE_OR_RULE_REQUIRED", offset);
    }
}
