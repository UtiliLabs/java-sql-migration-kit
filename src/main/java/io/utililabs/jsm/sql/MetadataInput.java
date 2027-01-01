package io.utililabs.jsm.sql;

import com.google.gson.*;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.DatabaseMetaData;
import java.sql.Types;
import java.util.*;
import java.time.LocalDate;
import java.time.DateTimeException;

/** Structural evidence from a JSM snapshot. A view or an unknown generated column is never treated as a plain table read. */
final class MetadataInput {
    static final class Routine {
        static final class Parameter {
            final SqlType type;
            final int mode, nullable, jdbcType;
            Parameter(SqlType type,int mode,int nullable,int jdbcType) {
                this.type=type; this.mode=mode; this.nullable=nullable; this.jdbcType=jdbcType;
            }

            // Called only after owner, arity and overload resolution. This
            // is a capacity check, never a rule for choosing an overload.
            boolean acceptsInput(SqlType actual,Dialect dialect,boolean scalarFunction) {
                if (type==null || actual==null) return false;
                if (type.sameDomain(actual)) return true;
                // Preserve the expression's precision. A wider civil IN slot
                // can store it exactly. Return, OUT and overload contracts still
                // compare the two declared signatures without this relaxation.
                if (type.temporal()) return actual.fractionDigits!=null && actual.fractionDigits>=0 &&
                        type.admitsCivilCast(actual) && supports(dialect);
                if (!type.coversExact(actual,dialect)) return false;
                if (!scalarFunction) return true;
                // A scalar call cannot borrow a different numeric family or
                // change signedness through an implicit conversion.
                if (type.integer!=null || actual.integer!=null)
                    return type.integer!=null && actual.integer!=null &&
                            !type.integer.unsigned && !actual.integer.unsigned;
                return type.family==SqlType.Family.EXACT_DECIMAL && actual.family==type.family;
            }

            boolean supports(Dialect dialect) {
                if (type==null) return false;
                if (type.family==SqlType.Family.CHARACTER) return type.verifiedVarchar() && jdbcType==Types.VARCHAR;
                if (type.family==SqlType.Family.TIME) return jdbcType==Types.TIME && type.storesClockTime(dialect) &&
                        (dialect!=Dialect.POSTGRESQL || type.fractionDigits==6);
                // PostgreSQL column typmods are not function signature evidence.
                if (type.temporal()) return type.matchesCivilJdbc(jdbcType,dialect) &&
                        (dialect!=Dialect.POSTGRESQL || type.family!=SqlType.Family.TIMESTAMP || type.fractionDigits==6);
                return type.knownNumericDomain(dialect) && type.matchesNumericJdbc(jdbcType) &&
                        (dialect!=Dialect.POSTGRESQL || type.integer!=null);
            }
        }
        final List<String> name;
        final String overload;
        final SortedMap<Integer,Parameter> arguments=new TreeMap<>();
        final int resultKind;
        Parameter returns;
        boolean conflictingResult,conflictingParameters;

        boolean scalarResult() {
            return resultKind==DatabaseMetaData.functionNoTable && returns!=null && !conflictingResult;
        }

        boolean orderedParameters() {
            return !conflictingParameters && (declaredArity==null || declaredArity==arguments.size()) &&
                    (arguments.isEmpty() || arguments.firstKey()==1 && arguments.lastKey()==arguments.size());
        }
        String approvedContract;
        boolean strictNullInput;
        boolean nativeCall;
        boolean fixedArity;
        private Integer declaredArity;

        void declaration(JsonObject row,String issue) {
            if (row.has("fixedArity")) {
                JsonElement value=row.get("fixedArity");
                if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean())
                    throw new IllegalArgumentException(issue);
                fixedArity=value.getAsBoolean();
            }
            readArity(row,issue);
        }

        void readArity(JsonObject row,String issue) {
            if (!row.has("arity")) return;
            Integer count=optionalNumber(row,"arity");
            if (count==null || count<0 || declaredArity!=null && !declaredArity.equals(count))
                throw new IllegalArgumentException(issue);
            declaredArity=count;
        }
        List<String> trailingDefaults=Collections.emptyList();
        private List<TypedValue.Nullability> defaultStates=Collections.emptyList();

        void defaultStates(JsonArray states) {
            String problem=nativeCall?"PROCEDURE_CALL_CONTRACT_REQUIRED":"FUNCTION_DEFAULT_CONTRACT_REQUIRED";
            if (states.size()==0 || states.size()!=trailingDefaults.size())
                throw new IllegalArgumentException(problem);
            List<TypedValue.Nullability> parsed=new ArrayList<>(states.size());
            for (JsonElement state:states) {
                if (!state.isJsonPrimitive() || !state.getAsJsonPrimitive().isString())
                    throw new IllegalArgumentException(problem);
                switch (state.getAsString()) {
                    case "NOT_NULL": parsed.add(TypedValue.Nullability.NOT_NULL); break;
                    case "NULL_ONLY": parsed.add(TypedValue.Nullability.NULL_ONLY); break;
                    default: throw new IllegalArgumentException(problem);
                }
            }
            defaultStates=Collections.unmodifiableList(parsed);
        }

        TypedValue.Nullability defaultState(int index) {
            int offset=index-(arguments.size()-trailingDefaults.size());
            if (offset<0 || offset>=trailingDefaults.size()) return TypedValue.Nullability.UNKNOWN;
            // A legacy approval certifies a non-null constant for each ID.
            return defaultStates.isEmpty()?TypedValue.Nullability.NOT_NULL:defaultStates.get(offset);
        }

        // Ordinals are one-based, zero means the contracts agree. Report only
        // the position, never the underlying constants or project-specific IDs.
        int defaultMismatch(Routine other,int supplied) {
            if (!acceptsArity(supplied) || !other.acceptsArity(supplied) || arguments.size()!=other.arguments.size())
                return Math.max(1,supplied+1);
            int left=trailingDefaults.size()-arguments.size(),right=other.trailingDefaults.size()-arguments.size();
            for (int i=supplied;i<arguments.size();i++) {
                if (!trailingDefaults.get(left+i).equals(other.trailingDefaults.get(right+i)) ||
                        defaultState(i)!=other.defaultState(i) ||
                        !Objects.equals(numericDefaults.get(i+1),other.numericDefaults.get(i+1))) return i+1;
            }
            return 0;
        }

        int numericMismatch(Routine other) {
            if (numericArguments.equals(other.numericArguments)) return 0;
            int count=Math.max(arguments.size(),other.arguments.size());
            for (int i=1;i<=count;i++)
                if (!Objects.equals(numericArguments.get(i),other.numericArguments.get(i))) return i;
            return count+1;
        }

        boolean acceptsArity(int supplied) {
            return supplied>=arguments.size()-trailingDefaults.size() && supplied<=arguments.size();
        }

        void defaults(JsonArray approvals,DialectProfile profile) {
            boolean supported=(nativeCall?DialectGrammar.Production.PROCEDURE_DEFAULTS:
                    DialectGrammar.Production.FUNCTION_DEFAULTS).accepts(profile);
            if (fixedArity || approvals.size()==0 || approvals.size()>arguments.size() || !supported)
                throw new IllegalArgumentException(nativeCall?"PROCEDURE_CALL_CONTRACT_REQUIRED":"FUNCTION_DEFAULT_PROFILE_REQUIRED");
            List<String> ids=new ArrayList<>();
            for (JsonElement value:approvals) {
                ids.add(approvalId(value,nativeCall?"PROCEDURE_CALL_CONTRACT_REQUIRED":"FUNCTION_DEFAULT_CONTRACT_REQUIRED"));
            }
            trailingDefaults=Collections.unmodifiableList(ids);
        }
        boolean packageConflict;
        boolean preservesText;
        CivilRange civilRange;
        TemporalValue.TimeBounds times;

        boolean hasCivilInput(Dialect dialect) {
            for (Parameter input:arguments.values())
                if (input!=null && input.mode==DatabaseMetaData.functionColumnIn && input.supports(dialect) &&
                        input.type.temporal() && input.type.family!=SqlType.Family.TIME) return true;
            return false;
        }

        boolean temporalEvidence(SqlType type) {
            return type.family==SqlType.Family.TIME?times!=null && times.fits(type):civilRange!=null;
        }
        boolean acceptsTemporal(TypedValue input) {
            if (input.nullability()==TypedValue.Nullability.NULL_ONLY) return true;
            return input.type().family==SqlType.Family.TIME?times!=null && times.contains(input):
                    civilRange!=null && civilRange.contains(input.civilRange());
        }
        boolean sameTemporalEvidence(Routine other) {
            return Objects.equals(times,other.times) && Objects.equals(civilRange,other.civilRange);
        }
        void readTimeRange(JsonObject approval,Dialect dialect) {
            if (!approval.has("timeRange")) return;
            times=clockRange(approval.get("timeRange"));
            boolean used=false;
            List<Parameter> parameters=new ArrayList<>(arguments.values());
            if (returns!=null) parameters.add(returns);
            for (Parameter p:parameters) {
                if (p.type==null || p.type.family!=SqlType.Family.TIME) continue;
                if (!p.supports(dialect) || !times.fits(p.type)) throw new IllegalArgumentException("CLOCK_TIME_RANGE_INVALID");
                used=true;
            }
            if (!used) throw new IllegalArgumentException("CLOCK_TIME_RANGE_INVALID");
        }
        NumericRange numericResult;
        Map<Integer,NumericRange> numericArguments=Collections.emptyMap();
        private transient Map<Integer,BigDecimal> numericDefaults=Collections.emptyMap();

        boolean acceptsNumeric(int ordinal,TypedValue input) {
            NumericRange required=numericArguments.get(ordinal);
            return required==null || input!=null && required.covers(input);
        }

        boolean acceptsDefaultRange(int ordinal) {
            NumericRange required=numericArguments.get(ordinal);
            if (required==null || defaultState(ordinal-1)==TypedValue.Nullability.NULL_ONLY) return true;
            BigDecimal value=numericDefaults.get(ordinal);
            return value!=null && required.coversRange(NumericRange.point(value));
        }
        Routine(List<String> name,String overload,int resultKind) { this.name=name; this.overload=overload; this.resultKind=resultKind; }
    }

    private static TemporalValue.TimeBounds clockRange(JsonElement value) {
        String issue="CLOCK_TIME_RANGE_INVALID";
        if (value==null || !value.isJsonObject() || value.getAsJsonObject().size()!=2)
            throw new IllegalArgumentException(issue);
        JsonObject bounds=value.getAsJsonObject();
        String low=string(bounds,"min"),high=string(bounds,"max");
        String format="[0-9]{2}:[0-9]{2}:[0-9]{2}(?:[.][0-9]{1,9})?";
        if (!low.matches(format) || !high.matches(format)) throw new IllegalArgumentException(issue);
        try {
            TemporalValue.TimeBounds result=TemporalValue.TimeBounds.closed(
                    java.time.LocalTime.parse(low),java.time.LocalTime.parse(high));
            if (result==null) throw new IllegalArgumentException(issue);
            return result;
        } catch (DateTimeException invalid) { throw new IllegalArgumentException(issue); }
    }

    static final class CivilRange {
        final LocalDate min,max;
        private CivilRange(LocalDate min,LocalDate max) { this.min=min; this.max=max; }

        static CivilRange read(JsonElement value) {
            JsonObject bounds=object(value);
            if (bounds.size()!=2 || !bounds.has("min") || !bounds.has("max"))
                throw new IllegalArgumentException("CIVIL_ROUTINE_RANGE_INVALID");
            try {
                LocalDate min=LocalDate.parse(string(bounds,"min")),max=LocalDate.parse(string(bounds,"max"));
                if (min.getYear()<1583 || max.getYear()>9998 || max.isBefore(min))
                    throw new IllegalArgumentException("CIVIL_ROUTINE_RANGE_INVALID");
                return new CivilRange(min,max);
            } catch (DateTimeException invalid) { throw new IllegalArgumentException("CIVIL_ROUTINE_RANGE_INVALID"); }
        }

        long cardinalityBound(SqlType type) {
            if (type==null || type.zone!=SqlType.Zone.NONE) return RowBounds.UNKNOWN;
            long days=max.toEpochDay()-min.toEpochDay()+1;
            if (days<=0) return RowBounds.UNKNOWN;
            if (type.family==SqlType.Family.DATE) return days;
            if (type.family!=SqlType.Family.TIMESTAMP || type.fractionDigits==null ||
                    type.fractionDigits<0 || type.fractionDigits>9) return RowBounds.UNKNOWN;
            long ticks=86400L;
            for (int i=0;i<type.fractionDigits;i++) ticks*=10;
            return days>Long.MAX_VALUE/ticks?RowBounds.UNKNOWN:days*ticks;
        }

        boolean contains(LocalDate value) { return !value.isBefore(min) && !value.isAfter(max); }
        boolean contains(CivilRange other) { return other!=null && contains(other.min) && contains(other.max); }
        static CivilRange point(LocalDate date) { return new CivilRange(date,date); }
        static CivilRange alternatives(Iterable<? extends TypedValue> values) {
            CivilRange range=null;
            for (TypedValue value:values) {
                if (value==null) return null;
                if (value.nullability()==TypedValue.Nullability.NULL_ONLY) continue;
                CivilRange next=value.civilRange();
                if (next==null) return null;
                range=range==null?next:range.union(next);
            }
            return range;
        }
        CivilRange intersection(CivilRange other) {
            if (max.isBefore(other.min) || other.max.isBefore(min)) return null;
            return new CivilRange(min.isAfter(other.min)?min:other.min,max.isBefore(other.max)?max:other.max);
        }
        // A strict timestamp bound may still admit other instants on the boundary day.
        CivilRange constrained(Condition.Op op,CivilRange bound,boolean wholeDays) {
            if (bound==null) return null;
            LocalDate lower=min,upper=max;
            switch (op) {
                case EQ: case IN_QUERY: return intersection(bound);
                case GT: case GE:
                    if (op==Condition.Op.GT && wholeDays && !bound.min.isBefore(max)) return null;
                    lower=op==Condition.Op.GT && wholeDays?bound.min.plusDays(1):bound.min;
                    break;
                case LT: case LE:
                    if (op==Condition.Op.LT && wholeDays && !bound.max.isAfter(min)) return null;
                    upper=op==Condition.Op.LT && wholeDays?bound.max.minusDays(1):bound.max;
                    break;
                case NE:
                    if (!wholeDays || !bound.min.equals(bound.max)) return this;
                    if (min.equals(max) && min.equals(bound.min)) return null;
                    if (min.equals(bound.min)) lower=min.plusDays(1);
                    if (max.equals(bound.max)) upper=max.minusDays(1);
                    break;
                default: return null;
            }
            return lower.isAfter(upper)?null:intersection(new CivilRange(lower,upper));
        }
        CivilRange excluding(java.util.Set<LocalDate> days) {
            LocalDate lower=min,upper=max;
            while (days.contains(lower)) {
                if (lower.equals(upper)) return null;
                lower=lower.plusDays(1);
            }
            while (days.contains(upper)) upper=upper.minusDays(1);
            return new CivilRange(lower,upper);
        }
        CivilRange union(CivilRange other) {
            return new CivilRange(min.isBefore(other.min)?min:other.min,max.isAfter(other.max)?max:other.max);
        }
        @Override public boolean equals(Object other) {
            return other instanceof CivilRange && min.equals(((CivilRange)other).min) && max.equals(((CivilRange)other).max);
        }
        @Override public int hashCode() { return Objects.hash(min,max); }
    }

    private static Set<SchemaCatalog.Gap> collectionGaps(JsonObject snapshot) {
        if (!snapshot.has("incomplete")) return Collections.emptySet();
        Set<SchemaCatalog.Gap> gaps=EnumSet.noneOf(SchemaCatalog.Gap.class);
        for (JsonElement item:rows(snapshot,"incomplete")) {
            if (!item.isJsonPrimitive() || !item.getAsJsonPrimitive().isString())
                throw new IllegalArgumentException("SCHEMA_INPUT_INVALID");
            switch (item.getAsString()) {
                case "PRIMARY_KEY_METADATA_UNAVAILABLE": case "PRIMARY_KEY_COLLECTION_FAILED":
                    gaps.add(SchemaCatalog.Gap.PRIMARY_KEY); break;
                case "UNIQUE_INDEX_METADATA_UNAVAILABLE": case "UNIQUE_INDEX_COLLECTION_FAILED":
                    gaps.add(SchemaCatalog.Gap.UNIQUE_INDEX); break;
                case "FOREIGN_KEY_METADATA_UNAVAILABLE": case "FOREIGN_KEY_COLLECTION_FAILED":
                    gaps.add(SchemaCatalog.Gap.IMPORTED_KEYS); break;
                case "EXPORTED_KEY_METADATA_UNAVAILABLE": case "EXPORTED_KEY_COLLECTION_FAILED":
                    gaps.add(SchemaCatalog.Gap.EXPORTED_KEYS); break;
                case "FUNCTION_METADATA_UNAVAILABLE": case "FUNCTION_SIGNATURES_UNAVAILABLE":
                    gaps.add(SchemaCatalog.Gap.FUNCTION); break;
                case "PROCEDURE_METADATA_UNAVAILABLE": case "PROCEDURE_SIGNATURES_UNAVAILABLE":
                    gaps.add(SchemaCatalog.Gap.PROCEDURE); break;
                default: break;
            }
        }
        return gaps;
    }

    private static java.time.Instant checkCollection(JsonObject snapshot,JsonObject env) {
        boolean hashed=snapshot.has("collectedSha256");
        if (hashed && !MetadataDigest.collected(snapshot).equals(string(snapshot,"collectedSha256")))
            throw new IllegalArgumentException("SCHEMA_SNAPSHOT_HASH_MISMATCH");
        if (!hashed && !env.has("collectedAt") && !snapshot.has("validUntil")) return java.time.Instant.MAX;
        try {
            java.time.Instant collected=java.time.Instant.parse(string(env,"collectedAt"));
            java.time.Instant now=java.time.Instant.now();
            if (collected.isAfter(now)) throw new IllegalArgumentException("SCHEMA_SNAPSHOT_FUTURE");
            if (snapshot.has("validUntil")) {
                java.time.Instant until=java.time.Instant.parse(string(snapshot,"validUntil"));
                if (!until.isAfter(collected)) throw new IllegalArgumentException("SCHEMA_SNAPSHOT_TIME_INVALID");
                if (!now.isBefore(until)) throw new IllegalArgumentException("SCHEMA_SNAPSHOT_EXPIRED");
                return until;
            }
            return java.time.Instant.MAX;
        } catch (DateTimeException invalid) { throw new IllegalArgumentException("SCHEMA_SNAPSHOT_TIME_INVALID"); }
    }

    static SchemaCatalog load(String text,DialectProfile profile,io.utililabs.jsm.api.Limits limits) {
        if (profile==null || text==null) throw new IllegalArgumentException("SCHEMA_INPUT_INVALID");
        try {
            JsonObject snapshot=StrictJson.object(text);
            JsonElement version=snapshot.get("schemaVersion");
            if (version==null || !version.isJsonPrimitive() || !version.getAsJsonPrimitive().isNumber() ||
                    !"1".equals(version.getAsString()))
                throw new IllegalArgumentException("Invalid metadata snapshot");
            JsonObject env=object(snapshot.get("environment"));
            java.time.Instant validUntil=checkCollection(snapshot,env);
            if (!profile.dialect.id().equals(string(env,"dialect"))) throw new IllegalArgumentException("Metadata dialect differs");
            for (Map.Entry<String,JsonElement> entry:env.entrySet()) {
                String key=entry.getKey();
                boolean sessionField=key.startsWith("session.");
                if (!sessionField && !key.equals("product") && !key.equals("version")) continue;
                JsonElement value=entry.getValue();
                if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString() ||
                        sessionField && (key.length()==8 || !DialectProfile.validSessionValue(value.getAsString())))
                    throw new IllegalArgumentException(sessionField?"SCHEMA_JDBC_SESSION_ATTRIBUTE_MISMATCH":
                            key.equals("product")?"SCHEMA_JDBC_PRODUCT_UNCONFIRMED":"SCHEMA_JDBC_VERSION_UNCONFIRMED");
            }
            String product=string(env,"product");
            String observedNullMode=null;
            if (profile.dialect==Dialect.SQLSERVER && env.has("session.null-mode")) {
                JsonElement mode=env.get("session.null-mode");
                if (!profile.matchesSessionEvidence("null-mode",mode.getAsString()))
                    throw new IllegalArgumentException("SCHEMA_JDBC_SESSION_ATTRIBUTE_MISMATCH");
                observedNullMode=mode.getAsString();
            }
            String issue=profile.environmentIssue(product,string(env,"version"),optionalNumber(env,"major"),
                    optionalNumber(env,"minor"),observedNullMode);
            if (!issue.isEmpty()) throw new IllegalArgumentException("SCHEMA_"+issue);
            // The collected environment is a flat, digest-covered map. Absent facts
            // neither supply defaults nor override explicit per-source settings.
            Set<String> evidenceKeys=new LinkedHashSet<>(profile.session.keySet());
            if (profile.backslash!=DialectProfile.Backslash.UNKNOWN)
                evidenceKeys.add(profile.dialect==Dialect.POSTGRESQL?"escape-mode":"compatibility-mode");
            if (profile.dialect==Dialect.SQLSERVER) evidenceKeys.remove("null-mode");
            for (String key:evidenceKeys) {
                JsonElement observed=env.get("session."+key);
                if (observed==null) continue;
                if (!profile.matchesSessionEvidence(key,observed.getAsString()))
                    throw new IllegalArgumentException("SCHEMA_JDBC_SESSION_ATTRIBUTE_MISMATCH");
            }
            Map<List<String>,Map<String,SchemaCatalog.Field>> fields=new LinkedHashMap<>();
            Map<List<String>,String> catalogs=new HashMap<>();
            Set<List<String>> observedWriteEffects=new HashSet<>();
            Map<List<String>,String> identities=new HashMap<>();
            Map<List<String>,Map<String,String>> observedDefaults=new HashMap<>();
            Map<List<String>,NavigableMap<Integer,String>> positions=new HashMap<>();
            Set<List<String>> incompleteOrder=new HashSet<>();
            Map<List<String>,String> unresolvedRelations=new LinkedHashMap<>();
            Map<List<String>,List<String>> readTargets=new LinkedHashMap<>();
            for (JsonElement element:rows(snapshot,"tables")) {
                JsonObject t=object(element);
                String reason=relationIssue(string(t,"TABLE_TYPE"));
                List<String> name=tableName(t,profile.dialect);
                IdentifierRules.requirePath(name,profile,0);
                if (t.has("readTarget")) {
                    JsonObject reference=object(t.get("readTarget"));
                    List<String> target=tableName(reference,profile.dialect);
                    IdentifierRules.requirePath(target,profile,0);
                    if (!"SYNONYM".equals(string(t,"TABLE_TYPE")) || name.size()!=2 || target.size()!=2 ||
                            !Arrays.asList(Dialect.ORACLE,Dialect.SQLSERVER,Dialect.TIBERO).contains(profile.dialect) ||
                            "PUBLIC".equalsIgnoreCase(name.get(0)) || !name.get(0).equals(target.get(0)) ||
                            !string(t,"TABLE_CAT").equals(string(reference,"TABLE_CAT")) ||
                            !"LOCAL_EQUIVALENT_SELECT".equals(string(reference,"access")) ||
                            !Arrays.asList("TABLE_CAT","TABLE_SCHEM","TABLE_NAME","access").containsAll(reference.keySet()) ||
                            target.get(1).contains("@") || name.get(1).contains("@") || name.get(0).contains("@") ||
                            name.get(1).equalsIgnoreCase(target.get(1)))
                        throw new IllegalArgumentException("SYNONYM_TARGET_CONTRACT_REQUIRED");
                    readTargets.put(name,target);
                    catalogs.put(name,string(t,"TABLE_CAT"));
                }
                if (unresolvedRelations.containsKey(name) || reason!=null && fields.containsKey(name))
                    throw new IllegalArgumentException("SCHEMA_RELATION_KIND_CONFLICT");
                if (reason!=null) {
                    unresolvedRelations.put(name,reason);
                    continue;
                }
                if (fields.put(name,new LinkedHashMap<>())!=null) throw new IllegalArgumentException("Ambiguous metadata relation");
                catalogs.put(name,string(t,"TABLE_CAT"));
            }
            for (JsonElement element:rows(snapshot,"columns")) {
                JsonObject row=object(element);
                List<String> tableName=tableName(row,profile.dialect);
                Map<String,SchemaCatalog.Field> table=fields.get(tableName);
                if (table==null) continue;
                // Non-catalog dialects use schema + table as the lookup key.
                // Never attach a different database's columns to that key.
                if (!Objects.equals(catalogs.get(tableName),string(row,"TABLE_CAT")))
                    throw new IllegalArgumentException("SCHEMA_COLUMN_CATALOG_CONFLICT");
                String name=string(row,"COLUMN_NAME");
                if (name.isEmpty()) throw new IllegalArgumentException("SCHEMA_IDENTIFIER_REQUIRED");
                IdentifierRules.requireLength(name,profile.dialect,profile,IdentifierRules.Position.NAME,0);
                SqlType parsed=SqlType.snapshotType(string(row,"TYPE_NAME"),optionalNumber(row,"COLUMN_SIZE"),
                        optionalNumber(row,"DECIMAL_DIGITS"),profile);
                int nullable=number(row,"NULLABLE",-1),jdbc=number(row,"DATA_TYPE",Types.OTHER);
                boolean notNull=nullable==DatabaseMetaData.columnNoNulls;
                boolean plain="NO".equals(Token.keyword(string(row,"IS_GENERATEDCOLUMN"))) &&
                        (notNull || nullable==DatabaseMetaData.columnNullable);
                String auto=string(row,"IS_AUTOINCREMENT"),defaultSql=string(row,"COLUMN_DEF");
                Boolean defaultFlag=flag(row,"HAS_COLUMN_DEFAULT","SCHEMA_DEFAULT_EVIDENCE_CONFLICT");
                if (Boolean.FALSE.equals(defaultFlag) && !defaultSql.isEmpty())
                    throw new IllegalArgumentException("SCHEMA_DEFAULT_EVIDENCE_CONFLICT");
                boolean hasDefault=!defaultSql.isEmpty() || Boolean.TRUE.equals(defaultFlag);
                if ("YES".equals(Token.keyword(auto)) && (hasDefault || !notNull || identities.putIfAbsent(tableName,name)!=null))
                    observedWriteEffects.add(tableName);
                if (!plain || hasDefault && !"NO".equals(Token.keyword(auto)))
                    observedWriteEffects.add(tableName);
                if (hasDefault) observedDefaults.computeIfAbsent(tableName,key->new HashMap<>()).put(name,defaultSql);
                if (parsed.family==SqlType.Family.EXACT_DECIMAL)
                    plain &= parsed.matchesNumericJdbc(jdbc) && parsed.knownNumericDomain(profile.dialect)
                            && number(row,"NUM_PREC_RADIX",-1)==10;
                if (parsed.integer!=null) plain &= parsed.matchesNumericJdbc(jdbc);
                if (parsed.family==SqlType.Family.LOGICAL)
                    plain &= jdbc==Types.BIT || profile.dialect==Dialect.POSTGRESQL && jdbc==Types.BOOLEAN;
                if (parsed.binaryFloat())
                    plain &= parsed.matchesNumericJdbc(jdbc) && parsed.precision.equals(optionalNumber(row,"COLUMN_SIZE"))
                            && number(row,"NUM_PREC_RADIX",-1)==2;
                if (parsed.family==SqlType.Family.TIME) plain &= jdbc==Types.TIME && parsed.storesClockTime(profile.dialect);
                if (parsed.binaryCapacity())
                    plain &= jdbc==Types.VARBINARY || profile.dialect==Dialect.ORACLE && jdbc==Types.BINARY;
                JsonElement domain=row.get("characterDomain");
                boolean printable=new JsonPrimitive("PRINTABLE_ASCII_KEY").equals(domain);
                boolean nonempty=printable || new JsonPrimitive("NONEMPTY_PRESERVE_SPACES").equals(domain);
                boolean distinctEmpty=new JsonPrimitive("EMPTY_DISTINCT_PRESERVE_SPACES").equals(domain);
                if (distinctEmpty && profile.dialect.has(Dialect.Feature.EMPTY_IS_NULL))
                    throw new IllegalArgumentException("CHARACTER_EMPTY_NULL_CONFLICT");
                if (domain!=null) {
                    if (!(nonempty || distinctEmpty) || parsed.family!=SqlType.Family.CHARACTER || jdbc!=Types.VARCHAR ||
                            parsed.length==null || parsed.length<=0 || !(parsed.nativeName.equals("VARCHAR") ||
                            profile.dialect.has(Dialect.Feature.VARCHAR2_TYPE) && parsed.nativeName.equals("VARCHAR2")))
                        throw new IllegalArgumentException("SCHEMA_CHARACTER_DOMAIN_CONFLICT");
                    parsed=SqlType.character(parsed.length,false,profile.textWidth);
                }
                SchemaCatalog.Field field=new SchemaCatalog.Field(name,parsed,notNull,plain);
                if (printable && !parsed.verifiedVarchar()) throw new IllegalArgumentException("CHARACTER_KEY_TYPE_REQUIRED");
                if (nonempty && parsed.verifiedVarchar()) field=printable?field.printableText():field.nonemptyText();
                if (row.has("COLLATION_NAME")) {
                    String nameOfCollation=string(row,"COLLATION_NAME");
                    if (nameOfCollation.isEmpty() || parsed.family!=SqlType.Family.CHARACTER)
                        throw new IllegalArgumentException("SCHEMA_COLLATION_CONFLICT");
                    // Metadata stores the identifier, not the quoted SQL token.
                    String binary=FunctionContracts.patternCollation(profile);
                    boolean matches=profile.dialect==Dialect.POSTGRESQL?"C".equals(nameOfCollation):
                            binary!=null && Token.sameWord(binary,nameOfCollation);
                    if (printable && matches) field=field.binaryKey();
                }
                if (row.has("timeRange")) {
                    TemporalValue.TimeBounds times=clockRange(row.get("timeRange"));
                    if (row.has("civilRange") || jdbc!=Types.TIME || !parsed.storesClockTime(profile.dialect) || !times.fits(parsed))
                        throw new IllegalArgumentException("CLOCK_TIME_RANGE_INVALID");
                    field=field.clockRange(times);
                }
                if (row.has("civilRange")) {
                    if (!parsed.temporal() || parsed.family==SqlType.Family.TIME)
                        throw new IllegalArgumentException("SCHEMA_CIVIL_DOMAIN_CONFLICT");
                    CivilRange bounds=CivilRange.read(row.get("civilRange"));
                    // Incompatible zone/precision leaves this temporal field unproved.
                    // Independent fields remain available to the rest of the file.
                    if (parsed.matchesCivilJdbc(jdbc,profile.dialect)) field=field.civil(bounds);
                }
                if (table.put(name,field)!=null)
                    throw new IllegalArgumentException("Ambiguous metadata column");
                int position=number(row,"ORDINAL_POSITION",0);
                if (position<1 || positions.computeIfAbsent(tableName,key->new TreeMap<>()).put(position,name)!=null)
                    incompleteOrder.add(tableName);
            }
            SchemaCatalog.confirmColumnDomains(string(snapshot,"columnDomainDdl"),profile,fields,limits);
            Map<List<String>,Set<String>> children=new HashMap<>(),parents=new HashMap<>();
            Map<List<String>,Map<String,ReferenceKey>> constraints=new HashMap<>();
            UnresolvedOwners imported=new UnresolvedOwners(),exported=new UnresolvedOwners();
            if (snapshot.has("foreignKeys")) for (JsonElement element:rows(snapshot,"foreignKeys")) {
                JsonObject link=object(element);
                reference(link,"FK",profile.dialect,catalogs,fields,children,imported);
                reference(link,"PK",profile.dialect,catalogs,fields,parents,exported);
                List<String> child=tableName(link,profile.dialect,"FKTABLE");
                if (fields.containsKey(child))
                    constraints.computeIfAbsent(child,k->new LinkedHashMap<>())
                            .computeIfAbsent(string(link,"FK_NAME"),ReferenceKey::new).add(link);
            }
            constraints.values().forEach(keys->keys.values().forEach(ReferenceKey::validate));
            KeyEvidence keys=keyEvidence(snapshot,catalogs,fields,profile.dialect);
            Map<List<String>,SchemaCatalog.WriteContract> writeContracts=new LinkedHashMap<>();
            if (snapshot.has("writeContracts")) for (JsonElement element:rows(snapshot,"writeContracts")) {
                JsonObject approval=object(element);
                List<String> table=tableName(approval,profile.dialect);
                String id=approvalId(approval.get("contractId"),"Invalid or conflicting table write contract");
                String returns=string(approval,"returnedRows"),
                        updated=string(approval,"updatedRows");
                if (!Objects.equals(catalogs.get(table),string(approval,"TABLE_CAT")) || observedWriteEffects.contains(table) ||
                        !returns.isEmpty() && !returns.equals("SUCCESSFUL_STATEMENT") ||
                        !updated.isEmpty() && !updated.equals("MATCHED") && !updated.equals("NOT_CONSUMED") ||
                        writeContracts.putIfAbsent(table,new SchemaCatalog.WriteContract(id,!returns.isEmpty(),
                                upsertKey(approval,fields.get(table)),updated,childKeys(constraints.get(table)),
                                parents.getOrDefault(table,Collections.emptySet()),
                                identity(approval,identities.get(table),fields.get(table)),keys.unconfirmed.contains(table),
                                imported.matches(table,catalogs.get(table)),exported.matches(table,catalogs.get(table))))!=null)
                    throw new IllegalArgumentException("Invalid or conflicting table write contract");
                confirmDefaults(approval,observedDefaults.getOrDefault(table,Collections.emptyMap()),fields.get(table),profile.dialect);
            }
            Map<List<String>,Map<String,IndexDefinition.Evidence>> indexes=indexEvidence(snapshot,catalogs,profile.dialect);
            Map<List<String>,SchemaCatalog.Relation> relations=new LinkedHashMap<>();
            fields.forEach((name,data)->{
                NavigableMap<Integer,String> order=positions.get(name);
                boolean complete=!incompleteOrder.contains(name) && order!=null && order.size()==data.size() &&
                        order.firstKey()==1 && order.lastKey()==data.size();
                Map<String,SchemaCatalog.Field> shape=data;
                if (complete) {
                    Map<String,SchemaCatalog.Field> ordered=new LinkedHashMap<>();
                    for (String field:order.values()) ordered.put(field,data.get(field));
                    shape=ordered;
                }
                relations.put(name,new SchemaCatalog.Relation(name,shape,complete,keys.primary.getOrDefault(name,Collections.emptySet()),
                        indexes.getOrDefault(name,Collections.emptyMap()),keys.unique.getOrDefault(name,Collections.emptyList())));
            });
            Map<List<String>,Routine> byOverload=new LinkedHashMap<>();
            for (JsonElement element:rows(snapshot,"routines")) {
                JsonObject row=object(element);
                List<String> key=routineKey(row);
                Routine routine=new Routine(routineName(row,"FUNCTION",profile.dialect),string(row,"SPECIFIC_NAME"),
                        number(row,"FUNCTION_TYPE",DatabaseMetaData.functionResultUnknown));
                routine.declaration(row,"FUNCTION_PARAMETER_CONTRACT_REQUIRED");
                if (byOverload.put(key,routine)!=null)
                    throw new IllegalArgumentException("Ambiguous routine metadata");
            }
            for (JsonElement element:rows(snapshot,"arguments")) {
                JsonObject row=object(element);
                Routine routine=byOverload.get(routineKey(row));
                if (routine==null) continue;
                int mode=number(row,"COLUMN_TYPE",-1);
                if (mode==DatabaseMetaData.functionColumnResult) {
                    routine.conflictingResult=true;
                    continue;
                }
                SqlType type=routineType(row,profile);
                Routine.Parameter parameter=new Routine.Parameter(type,mode,number(row,"NULLABLE",DatabaseMetaData.functionNullableUnknown),
                        number(row,"DATA_TYPE",Types.OTHER));
                if (mode==DatabaseMetaData.functionReturn) {
                    if (routine.returns!=null || number(row,"ORDINAL_POSITION",0)!=0) routine.conflictingResult=true;
                    if (routine.returns==null) routine.returns=parameter;
                } else {
                    int ordinal=number(row,"ORDINAL_POSITION",-1);
                    // A duplicate invalidates the signature in both directions.
                    // Never overwrite the original row or admit it as an overload.
                    if (routine.arguments.putIfAbsent(ordinal,parameter)!=null) routine.conflictingParameters=true;
                }
            }
            Set<List<String>> procedures=new HashSet<>();
            if (snapshot.has("procedures")) for (JsonElement element:rows(snapshot,"procedures"))
                procedures.add(routineName(object(element),"PROCEDURE",profile.dialect));
            Set<String> contracts=new HashSet<>();
            if (snapshot.has("routineContracts")) for (JsonElement element:rows(snapshot,"routineContracts")) {
                JsonObject approval=object(element);
                Routine routine=byOverload.get(routineKey(approval));
                String id=approvalId(approval.get("contractId"),"Invalid or conflicting routine contract approval");
                String evaluation=string(approval,"evaluation");
                boolean strict="PURE_TOTAL_STRICT".equals(evaluation);
                if (routine==null || routine.approvedContract!=null ||
                        !contracts.add(id) || !strict && !"PURE_TOTAL_CALLED_ON_NULL".equals(evaluation))
                    throw new IllegalArgumentException("Invalid or conflicting routine contract approval");
                routine.readArity(approval,"FUNCTION_PARAMETER_CONTRACT_REQUIRED");
                routine.approvedContract=id;
                routine.strictNullInput=strict;
                if (approval.has("trailingDefaultContracts"))
                    routine.defaults(rows(approval,"trailingDefaultContracts"),profile);
                if (approval.has("trailingDefaultNullability"))
                    routine.defaultStates(rows(approval,"trailingDefaultNullability"));
                routine.preservesText=new JsonPrimitive("NONEMPTY_PRESERVE_SPACES").equals(approval.get("characterDomain"));
                if (routine.name.size()==3 || approval.has("packageName")) {
                    // Keep malformed ownership evidence local to this routine.
                    // In particular, a JSON boolean cannot own a package named "true".
                    JsonElement owner=approval.get("packageName");
                    routine.packageConflict=routine.name.size()!=3 || !identifierToken(owner) ||
                            owner.getAsString().isEmpty() || !owner.getAsString().equals(routine.name.get(1));
                }
                if (approval.has("civilRange")) routine.civilRange=CivilRange.read(approval.get("civilRange"));
                routine.readTimeRange(approval,profile.dialect);
                numericArguments(routine,approval,profile.dialect,false);
                if (approval.has("numericResult")) {
                    if (routine.returns==null || routine.returns.type==null ||
                            routine.civilRange!=null && !routine.hasCivilInput(profile.dialect) ||
                            !routine.returns.type.knownNumericDomain(profile.dialect))
                        throw new IllegalArgumentException("FUNCTION_NUMERIC_RANGE_INVALID");
                    routine.numericResult=numericEvidence(approval.get("numericResult"),routine.returns.type,"FUNCTION_NUMERIC_RANGE_INVALID");
                }
            }
            Map<List<String>,SequenceDefinition> sequences=SchemaCatalog.sequenceEvidence(
                    string(snapshot,"sequenceDdl"),profile,limits,relations.keySet());
            Map<List<String>,SchemaCatalog.DropContract> drops=new LinkedHashMap<>();
            Set<String> dropIds=new HashSet<>();
            if (snapshot.has("dropContracts")) for (JsonElement entry:rows(snapshot,"dropContracts")) {
                JsonObject approval=object(entry);
                String id=approvalId(approval.get("contractId"),"SCHEMA_DROP_CONTRACT_REQUIRED");
                String scope=string(approval,"scope");
                if (!dropIds.add(id) ||
                        !"STANDALONE_NO_RECOVERY".equals(string(approval,"execution")))
                    throw new IllegalArgumentException("SCHEMA_DROP_CONTRACT_REQUIRED");
                boolean conditional=approval.has("ifAbsent");
                if (conditional && !"NO_EFFECT_NOTICE_UNOBSERVED".equals(string(approval,"ifAbsent")))
                    throw new IllegalArgumentException("SCHEMA_DROP_CONTRACT_REQUIRED");
                String group=approval.has("independentGroup")?
                        approvalId(approval.get("independentGroup"),"SCHEMA_DROP_CONTRACT_REQUIRED"):"";
                SchemaCatalog.DropContract contract=new SchemaCatalog.DropContract(id,conditional,group);
                if ("ISOLATED_SEQUENCE".equals(scope)) {
                    List<String> sequence=name(approval,"SEQUENCE");
                    if (approval.has("TABLE_NAME") || sequence.size()!=2 || !sequences.containsKey(sequence) ||
                            drops.putIfAbsent(sequence,contract)!=null)
                        throw new IllegalArgumentException("SCHEMA_DROP_CONTRACT_REQUIRED");
                    continue;
                }
                List<String> table=tableName(approval,profile.dialect);
                SchemaCatalog.Relation relation=relations.get(table);
                if (table.size()!=2 || !Objects.equals(catalogs.get(table),string(approval,"TABLE_CAT")) ||
                        relation==null || !relation.orderedFields || relation.fields.isEmpty() ||
                        !snapshot.has("foreignKeys") || children.containsKey(table) || parents.containsKey(table) ||
                        imported.matches(table,catalogs.get(table)) || exported.matches(table,catalogs.get(table)) ||
                        observedWriteEffects.contains(table) || identities.containsKey(table) || observedDefaults.containsKey(table) ||
                        !"ISOLATED_PERMANENT_TABLE".equals(scope) || approval.has("SEQUENCE_NAME") ||
                        drops.putIfAbsent(table,contract)!=null)
                    throw new IllegalArgumentException("SCHEMA_DROP_CONTRACT_REQUIRED");
            }
            for (Map.Entry<List<String>,List<String>> entry:readTargets.entrySet()) {
                SchemaCatalog.Relation base=relations.get(entry.getValue());
                if (base==null || base.fields.isEmpty() || !base.orderedFields ||
                        !Objects.equals(catalogs.get(entry.getKey()),catalogs.get(entry.getValue())))
                    throw new IllegalArgumentException("SYNONYM_TARGET_CONTRACT_REQUIRED");
            }
            return new SchemaCatalog(relations,new ArrayList<>(byOverload.values()),procedures,writeContracts,sequences,product,
                    searchPath(snapshot,profile.dialect),validUntil,procedureContracts(snapshot,profile,contracts),drops,
                    unresolvedRelations,readTargets,profile,collectionGaps(snapshot));
        } catch (SqlProblem ex) {
            throw new IllegalArgumentException(ex.getMessage());
        } catch (java.util.concurrent.CancellationException cancelled) {
            throw new IllegalArgumentException("CANCELLED");
        } catch (IllegalStateException ex) {
            throw new IllegalArgumentException("Invalid metadata snapshot");
        }
    }

    private enum DefaultKind {
        NUMERIC, TEXT, TEMPORAL, BINARY;
        final String property=name().toLowerCase(Locale.ROOT)+"Defaults";
        final String issue="SCHEMA_"+name()+"_DEFAULT_EVIDENCE_REQUIRED";
    }

    private static void confirmDefaults(JsonObject approval,Map<String,String> observed,Map<String,SchemaCatalog.Field> fields,
                                        Dialect dialect) {
        Set<String> covered=new HashSet<>();
        for (DefaultKind kind:DefaultKind.values()) {
            if (!approval.has(kind.property)) continue;
            JsonObject values=object(approval.get(kind.property));
            for (Map.Entry<String,JsonElement> entry:values.entrySet()) {
                String name=entry.getKey();
                if (!covered.add(name) || !observed.containsKey(name)) throw new IllegalArgumentException(kind.issue);
                SchemaCatalog.Field field=fields.get(name);
                String sql=observed.get(name);
                TypedValue value=kind==DefaultKind.NUMERIC?numericDefault(field,entry.getValue(),sql,dialect):
                        literalDefault(field,entry.getValue(),sql,dialect,kind);
                fields.put(name,field.withDefault(value));
            }
        }
        for (String name:observed.keySet()) if (!covered.contains(name)) {
            SchemaCatalog.Field field=fields.get(name);
            DefaultKind kind=field==null || field.type==null?DefaultKind.NUMERIC:
                    field.type.verifiedVarchar()?DefaultKind.TEXT:field.type.temporal()?DefaultKind.TEMPORAL:
                    field.type.binaryCapacity()?DefaultKind.BINARY:DefaultKind.NUMERIC;
            throw new IllegalArgumentException(kind.issue);
        }
    }

    private static TypedValue numericDefault(SchemaCatalog.Field field,JsonElement value,String sql,Dialect dialect) {
        final String issue="SCHEMA_NUMERIC_DEFAULT_EVIDENCE_REQUIRED";
        if (field==null || !field.plain || field.type==null || !field.type.knownNumericDomain(dialect) || value==null)
            throw new IllegalArgumentException(issue);
        if (value.isJsonNull()) {
            if (field.nullability!=TypedValue.Nullability.NULLABLE || !"NULL".equals(Token.keyword(defaultAtom(sql))))
                throw new IllegalArgumentException(issue);
            return Scalar.sqlNull(field.type);
        }
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) throw new IllegalArgumentException(issue);
        BigDecimal number=defaultNumber(value.getAsString());
        if (!sql.isEmpty() && number.compareTo(defaultNumber(sql))!=0) throw new IllegalArgumentException(issue);
        BigDecimal exact;
        try { exact=field.type.exactNumber(number); }
        catch (ArithmeticException invalid) { throw new IllegalArgumentException("SCHEMA_NUMERIC_DEFAULT_RANGE_REQUIRED"); }
        if (exact==null) throw new IllegalArgumentException("SCHEMA_NUMERIC_DEFAULT_RANGE_REQUIRED");
        return Scalar.literal(exact,field.type);
    }

    private static TypedValue literalDefault(SchemaCatalog.Field field,JsonElement approved,String sql,Dialect dialect,DefaultKind kind) {
        String issue=kind.issue;
        if (field==null || !field.writableDomain(dialect) || sql.length()>8320 ||
                !(kind==DefaultKind.TEMPORAL?field.type.temporal():
                        kind==DefaultKind.BINARY?field.type.binaryCapacity():field.type.verifiedVarchar()))
            throw new IllegalArgumentException(issue);
        String atom=sql.trim();
        for (int depth=0;depth<32 && atom.startsWith("(") && atom.endsWith(")");depth++)
            atom=atom.substring(1,atom.length()-1).trim();
        if (approved.isJsonNull()) {
            if (field.nullability!=TypedValue.Nullability.NULLABLE || !"NULL".equals(Token.keyword(atom)))
                throw new IllegalArgumentException(issue);
            return Scalar.sqlNull(field.type);
        }
        if (!approved.isJsonPrimitive() || !approved.getAsJsonPrimitive().isString()) throw new IllegalArgumentException(issue);
        String value=approved.getAsString();
        if (kind==DefaultKind.BINARY) {
            try { return Mutation.assign(field,BinaryValue.storedLiteral(dialect,atom,value),dialect,0); }
            catch (SqlProblem invalid) { throw new IllegalArgumentException(issue); }
        }
        if (kind==DefaultKind.TEMPORAL) {
            if (value.length()>32) throw new IllegalArgumentException(issue);
            try { return Mutation.assign(field,TemporalValue.storedLiteral(field.type,dialect,atom,value),dialect,0); }
            catch (SqlProblem invalid) { throw new IllegalArgumentException(issue); }
        }
        if (value.length()>4096 || value.indexOf('\\')>=0 || !value.chars().allMatch(c->c>=32 && c<=126) ||
                !atom.equals("'"+value.replace("'","''")+"'")) throw new IllegalArgumentException(issue);
        try { return Mutation.assign(field,TextValue.storedLiteral(value,field.type),dialect,0); }
        catch (SqlProblem invalid) { throw new IllegalArgumentException("SCHEMA_TEXT_DEFAULT_RANGE_REQUIRED"); }
    }

    private static void numericArguments(Routine routine,JsonObject approval,Dialect dialect,boolean procedure) {
        String issue=procedure?"PROCEDURE_NUMERIC_ARGUMENT_INVALID":"FUNCTION_NUMERIC_ARGUMENT_INVALID";
        if (!approval.has("numericArguments")) {
            if (approval.has("numericArgumentDefaults")) throw new IllegalArgumentException(issue);
            return;
        }
        JsonElement supplied=approval.get("numericArguments");
        if (!supplied.isJsonObject() || supplied.getAsJsonObject().size()==0 ||
                supplied.getAsJsonObject().size()>routine.arguments.size()) throw new IllegalArgumentException(issue);
        Map<Integer,NumericRange> ranges=new TreeMap<>();
        for (Map.Entry<String,JsonElement> entry:supplied.getAsJsonObject().entrySet()) {
            if (!entry.getKey().matches("[1-9][0-9]{0,8}")) throw new IllegalArgumentException(issue);
            int ordinal=Integer.parseInt(entry.getKey());
            Routine.Parameter parameter=routine.arguments.get(ordinal);
            if (parameter==null || !parameter.supports(dialect) || !parameter.type.knownNumericDomain(dialect))
                throw new IllegalArgumentException(issue);
            boolean input=procedure?parameter.mode==DatabaseMetaData.procedureColumnIn ||
                    parameter.mode==DatabaseMetaData.procedureColumnInOut:parameter.mode==DatabaseMetaData.functionColumnIn;
            if (!input) throw new IllegalArgumentException(issue);
            ranges.put(ordinal,numericEvidence(entry.getValue(),parameter.type,issue));
        }
        routine.numericArguments=Collections.unmodifiableMap(ranges);
        if (!approval.has("numericArgumentDefaults")) return;
        JsonElement defaults=approval.get("numericArgumentDefaults");
        if (!defaults.isJsonObject() || defaults.getAsJsonObject().size()==0 ||
                defaults.getAsJsonObject().size()>routine.trailingDefaults.size()) throw new IllegalArgumentException(issue);
        Map<Integer,BigDecimal> constants=new TreeMap<>();
        for (Map.Entry<String,JsonElement> entry:defaults.getAsJsonObject().entrySet()) {
            if (!entry.getKey().matches("[1-9][0-9]{0,8}")) throw new IllegalArgumentException(issue);
            int ordinal=Integer.parseInt(entry.getKey());
            NumericRange range=ranges.get(ordinal);
            if (range==null || routine.defaultState(ordinal-1)!=TypedValue.Nullability.NOT_NULL)
                throw new IllegalArgumentException(issue);
            BigDecimal constant=resultNumber(entry.getValue(),routine.arguments.get(ordinal).type,issue);
            if (!range.coversRange(NumericRange.point(constant))) throw new IllegalArgumentException(issue);
            constants.put(ordinal,constant);
        }
        routine.numericDefaults=Collections.unmodifiableMap(constants);
    }

    private static NumericRange numericEvidence(JsonElement evidence,SqlType type,String issue) {
        if (evidence.isJsonArray()) {
            JsonArray values=evidence.getAsJsonArray();
            if (values.size()==0 || values.size()>64) throw new IllegalArgumentException(issue);
            NumericRange.Outcomes outcomes=new NumericRange.Outcomes();
            for (JsonElement value:values) outcomes.add(NumericRange.point(resultNumber(value,type,issue)));
            return outcomes.domain(type);
        }
        if (!evidence.isJsonObject() || evidence.getAsJsonObject().size()!=2)
            throw new IllegalArgumentException(issue);
        JsonObject interval=evidence.getAsJsonObject();
        BigDecimal low=resultNumber(interval.get("min"),type,issue),high=resultNumber(interval.get("max"),type,issue);
        if (low.compareTo(high)>0) throw new IllegalArgumentException(issue);
        if (low.compareTo(high)==0) return NumericRange.point(low);
        NumericRange intervalRange=new NumericRange(low,high,type.scale);
        long count=intervalRange.cardinalityBound();
        return count>0 && count<=64?intervalRange.discrete(type):intervalRange;
    }

    private static BigDecimal resultNumber(JsonElement value,SqlType type,String issue) {
        if (value==null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber())
            throw new IllegalArgumentException(issue);
        String raw=value.getAsString();
        if (raw.length()>1024 || !raw.matches("-?[0-9]+(?:\\.[0-9]+)?")) throw new IllegalArgumentException(issue);
        BigDecimal number=new BigDecimal(raw);
        if (number.scale()>type.scale) throw new IllegalArgumentException(issue);
        BigDecimal exact=type.exactNumber(number);
        if (exact==null) throw new IllegalArgumentException(issue);
        return exact;
    }

    private static String defaultAtom(String sql) {
        String value=sql.trim();
        if (value.length()>96) throw new IllegalArgumentException("SCHEMA_NUMERIC_DEFAULT_EVIDENCE_REQUIRED");
        while (value.startsWith("(") && value.endsWith(")")) value=value.substring(1,value.length()-1).trim();
        return value;
    }

    private static BigDecimal defaultNumber(String sql) {
        String value=defaultAtom(sql);
        boolean negative=value.startsWith("-");
        if (negative || value.startsWith("+")) value=value.substring(1).trim();
        BigDecimal number=SqlType.defaultMagnitude(value);
        if (number==null) throw new IllegalArgumentException("SCHEMA_NUMERIC_DEFAULT_EVIDENCE_REQUIRED");
        return negative?number.negate():number;
    }

    // Missing owner on either side cannot prove a relation identity. Keep the
    // ambiguity scoped to a local name and compatible catalogs. No cross product
    // of unresolved constraints and same-named tables is materialized.
    private static final class UnresolvedOwners {
        private final Map<String,Set<String>> ownerless=new HashMap<>();
        private final Set<List<String>> shortNames=new HashSet<>();

        void observe(List<String> table,String catalog,Map<List<String>,String> catalogs) {
            String local=table.get(table.size()-1);
            if (table.size()==1) ownerless.computeIfAbsent(local,k->new HashSet<>()).add(catalog);
            else {
                List<String> shortName=Collections.singletonList(local);
                String known=catalogs.get(shortName);
                if (known!=null && (known.isEmpty() || catalog.isEmpty() || known.equals(catalog)))
                    shortNames.add(shortName);
            }
        }

        boolean matches(List<String> table,String catalog) {
            if (table.size()==1) return shortNames.contains(table);
            Set<String> possible=ownerless.get(table.get(1));
            return possible!=null && (catalog==null || catalog.isEmpty() || possible.contains("") || possible.contains(catalog));
        }
    }

    private static final class KeyEvidence {
        final Set<List<String>> unconfirmed=new HashSet<>();
        final Map<List<String>,Set<String>> primary=new HashMap<>();
        final Map<List<String>,List<Set<String>>> unique=new HashMap<>();
    }

    // A composite key must describe one physical index across all rows.
    private static final class KeyParts {
        final NavigableMap<Integer,String> positions=new TreeMap<>();
        final List<String> declared;
        private String qualifier;
        private int kind;

        KeyParts(List<String> declared) { this.declared=declared; }

        void add(JsonObject row,int order,String column,int type,int width,String issue) {
            if (order<1 || order>width || declared!=null &&
                    (order>declared.size() || !column.equals(declared.get(order-1))))
                throw new IllegalArgumentException(issue);
            if (type!=0) {
                String catalog=string(row,"INDEX_QUALIFIER");
                if (kind!=0 && (kind!=type || !catalog.equals(qualifier))) throw new IllegalArgumentException(issue);
                kind=type;
                qualifier=catalog;
            }
            if (positions.putIfAbsent(order,column)!=null) throw new IllegalArgumentException(issue);
        }

        Set<String> finish(String issue) {
            Set<String> columns=new LinkedHashSet<>(positions.values());
            if (positions.isEmpty() || positions.lastKey()!=positions.size() || columns.size()!=positions.size() ||
                    declared!=null && declared.size()!=positions.size()) throw new IllegalArgumentException(issue);
            return columns;
        }
    }

    private static KeyEvidence keyEvidence(JsonObject snapshot,Map<List<String>,String> catalogs,
                    Map<List<String>,Map<String,SchemaCatalog.Field>> fields,Dialect dialect) {
        KeyEvidence evidence=new KeyEvidence();
        UnresolvedOwners unresolved=new UnresolvedOwners();
        Map<List<String>,Map<String,KeyParts>> approved=new HashMap<>();
        Map<List<String>,String> primaryNames=new HashMap<>();
        boolean hasIndexes=false;
        if (snapshot.has("keyContracts")) for (JsonElement element:rows(snapshot,"keyContracts")) {
            JsonObject approval=object(element);
            List<String> table=tableName(approval,dialect);
            boolean index=approval.has("INDEX_NAME");
            String name=string(approval,index?"INDEX_NAME":"PK_NAME");
            String issue=index?"SCHEMA_UNIQUE_KEY_CONTRACT_REQUIRED":"SCHEMA_PRIMARY_KEY_CONTRACT_REQUIRED";
            if (!Objects.equals(catalogs.get(table),string(approval,"TABLE_CAT")) || !fields.containsKey(table) ||
                    !"STATEMENT_UNIQUE".equals(string(approval,"evaluation")) ||
                    index && (name.trim().isEmpty() || approval.has("PK_NAME")) ||
                    !index && primaryNames.putIfAbsent(table,name)!=null)
                throw new IllegalArgumentException(issue);
            hasIndexes|=index;
            List<String> columns=null;
            if (index || approval.has("columns")) {
                JsonElement list=approval.get("columns");
                if (list==null || !list.isJsonArray() || list.getAsJsonArray().size()==0 ||
                        list.getAsJsonArray().size()>fields.get(table).size()) throw new IllegalArgumentException(issue);
                columns=new ArrayList<>();
                for (JsonElement column:list.getAsJsonArray()) {
                    if (!column.isJsonPrimitive() || !column.getAsJsonPrimitive().isString() ||
                            !fields.get(table).containsKey(column.getAsString())) throw new IllegalArgumentException(issue);
                    columns.add(column.getAsString());
                }
            }
            if (approved.computeIfAbsent(table,k->new HashMap<>()).putIfAbsent(index?name:"",new KeyParts(columns))!=null)
                throw new IllegalArgumentException(issue);
        }
        for (boolean index:new boolean[]{false,true}) {
            String issue=index?"SCHEMA_UNIQUE_KEY_CONTRACT_REQUIRED":"SCHEMA_PRIMARY_KEY_CONTRACT_REQUIRED";
            String section=index?"uniqueIndexes":"primaryKeys";
            if (!snapshot.has(section)) {
                if (index?hasIndexes:!primaryNames.isEmpty()) throw new IllegalArgumentException(issue);
                continue;
            }
            for (JsonElement element:rows(snapshot,section)) {
                JsonObject row=object(element);
                List<String> table=tableName(row,dialect);
                String name=index?string(row,"INDEX_NAME"):"";
                // JDBC table statistics have no key. An unnamed index must
                // never fall through to the primary key's empty lookup slot.
                if (index && name.isEmpty() && number(row,"TYPE",-1)==0 && string(row,"COLUMN_NAME").isEmpty()) continue;
                KeyParts key=index && name.isEmpty()?null:approved.getOrDefault(table,Collections.emptyMap()).get(name);
                if (key==null) {
                    if (!index || !Boolean.TRUE.equals(flag(row,"NON_UNIQUE",issue))) {
                        evidence.unconfirmed.add(table);
                        unresolved.observe(table,string(row,"TABLE_CAT"),catalogs);
                    }
                    continue;
                }
                String column=string(row,"COLUMN_NAME");
                SchemaCatalog.Field field=fields.get(table).get(column);
                int order=number(row,index?"ORDINAL_POSITION":"KEY_SEQ",0);
                int kind=index?number(row,"TYPE",0):0;
                if (field==null || !field.plain || !index && !field.notNull || order<1 ||
                        !catalogs.get(table).equals(string(row,"TABLE_CAT")) ||
                        !index && !primaryNames.get(table).equals(string(row,"PK_NAME")) ||
                        index && (kind<1 || kind>3 || !Boolean.FALSE.equals(flag(row,"NON_UNIQUE",issue)) ||
                                !Boolean.FALSE.equals(flag(row,"HAS_FILTER",issue)) || !string(row,"FILTER_CONDITION").isEmpty()))
                    throw new IllegalArgumentException(issue);
                key.add(row,order,column,kind,fields.get(table).size(),issue);
                if (index && (!field.notNull || row.has("NULL_POLICY"))) {
                    Dialect.UniqueNulls policy=dialect.uniqueNulls(key.declared.size(),true);
                    if (policy==Dialect.UniqueNulls.UNKNOWN || !policy.name().equals(string(row,"NULL_POLICY")))
                        throw new IllegalArgumentException(issue);
                }
            }
        }
        catalogs.forEach((table,catalog)->{
            if (unresolved.matches(table,catalog)) evidence.unconfirmed.add(table);
        });
        approved.forEach((table,keys)->keys.forEach((name,key)->{
            Set<String> columns=key.finish(name.isEmpty()?"SCHEMA_PRIMARY_KEY_CONTRACT_REQUIRED":"SCHEMA_UNIQUE_KEY_CONTRACT_REQUIRED");
            if (name.isEmpty()) evidence.primary.put(table,columns);
            else evidence.unique.computeIfAbsent(table,k->new ArrayList<>()).add(columns);
        }));
        return evidence;
    }

    private static Map<List<String>,Map<String,IndexDefinition.Evidence>> indexEvidence(
            JsonObject snapshot,Map<List<String>,String> catalogs,Dialect dialect) {
        Map<List<String>,Map<String,IndexDefinition.Evidence>> contracts=new LinkedHashMap<>();
        if (!snapshot.has("indexContracts")) return contracts;
        for (JsonElement element:rows(snapshot,"indexContracts")) {
            JsonObject approval=object(element);
            List<String> table=tableName(approval,dialect);
            Map<String,IndexDefinition.Evidence> indexes=new LinkedHashMap<>();
            JsonObject unique=approval.has("uniqueKeys")?object(approval.get("uniqueKeys")):new JsonObject();
            JsonObject filters=approval.has("notNullFilters")?object(approval.get("notNullFilters")):new JsonObject();
            for (JsonElement item:rows(approval,"availableNames")) {
                if (!item.isJsonPrimitive() || !item.getAsJsonPrimitive().isString())
                    throw new IllegalArgumentException("DDL_INDEX_NAME_EVIDENCE_REQUIRED");
                String index=item.getAsString();
                if (index.isEmpty() || index.getBytes(StandardCharsets.UTF_8).length>63 ||
                        index.chars().anyMatch(Character::isISOControl) || indexes.containsKey(index))
                    throw new IllegalArgumentException("DDL_INDEX_NAME_EVIDENCE_REQUIRED");
                List<String> key=new ArrayList<>();
                if (unique.has(index)) {
                    for (JsonElement part:rows(unique,index)) {
                        if (!part.isJsonPrimitive() || !part.getAsJsonPrimitive().isString() ||
                                part.getAsString().isEmpty() || key.size()>=8 || key.contains(part.getAsString()))
                            throw new IllegalArgumentException("DDL_INDEX_UNIQUE_EVIDENCE_REQUIRED");
                        key.add(part.getAsString());
                    }
                    if (key.isEmpty()) throw new IllegalArgumentException("DDL_INDEX_UNIQUE_EVIDENCE_REQUIRED");
                }
                String filter=null;
                if (filters.has(index)) {
                    JsonElement field=filters.get(index);
                    if (!field.isJsonPrimitive() || !field.getAsJsonPrimitive().isString() || field.getAsString().isEmpty())
                        throw new IllegalArgumentException("DDL_INDEX_FILTER_EVIDENCE_REQUIRED");
                    filter=field.getAsString();
                }
                indexes.put(index,new IndexDefinition.Evidence(key,filter));
            }
            if (!indexes.keySet().containsAll(unique.keySet()) || !indexes.keySet().containsAll(filters.keySet()) ||
                    table.size()!=2 || !Objects.equals(catalogs.get(table),string(approval,"TABLE_CAT")) ||
                    !"OFFLINE_BTREE".equals(string(approval,"evaluation")) || indexes.isEmpty() ||
                    contracts.putIfAbsent(table,indexes)!=null)
                throw new IllegalArgumentException("DDL_INDEX_ENVIRONMENT_REQUIRED");
        }
        return contracts;
    }

    private static List<String> upsertKey(JsonObject approval,Map<String,SchemaCatalog.Field> fields) {
        if (!approval.has("upsert")) return Collections.emptyList();
        JsonObject evidence=object(approval.get("upsert"));
        if (!"SERIAL_WRITES".equals(string(evidence,"concurrency")) ||
                !"ROW_COUNT_UNUSED".equals(string(evidence,"result")))
            throw new IllegalArgumentException("DML_UPSERT_OBSERVATION_REQUIRED");
        Set<String> key=new LinkedHashSet<>();
        for (JsonElement value:rows(evidence,"soleUniqueKey")) {
            if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString())
                throw new IllegalArgumentException("DML_UPSERT_KEY_REQUIRED");
            String name=value.getAsString();
            SchemaCatalog.Field column=fields.get(name);
            if (column==null || !name.matches("[A-Za-z_][A-Za-z_0-9]*") || !column.notNull || !column.plain || !key.add(name))
                throw new IllegalArgumentException("DML_UPSERT_KEY_REQUIRED");
        }
        if (key.isEmpty()) throw new IllegalArgumentException("DML_UPSERT_KEY_REQUIRED");
        return new ArrayList<>(key);
    }

    private static SchemaCatalog.WriteContract.Identity identity(JsonObject approval,String observed,
                                                                  Map<String,SchemaCatalog.Field> fields) {
        String evaluation=string(approval,"evaluation");
        if (observed==null && "PLAIN_ROWS".equals(evaluation) && !approval.has("identity")) return null;
        SchemaCatalog.Field field=observed==null || fields==null?null:fields.get(observed);
        if (!"IDENTITY_ROWS".equals(evaluation) || field==null || !field.plain || !field.notNull ||
                field.type.integer==null || approval.has("upsertKey"))
            throw new IllegalArgumentException("Invalid identity write contract");
        JsonObject declaration=object(approval.get("identity"));
        String allocation=string(declaration,"allocation");
        boolean ordered="SUCCESSFUL_VALUES_IN_ORDER".equals(allocation);
        if (!observed.equals(string(declaration,"column")) ||
                !ordered && !"SUCCESSFUL_SINGLE_ROW".equals(allocation))
            throw new IllegalArgumentException("Identity allocation evidence required");
        long next=identityNumber(declaration,"next"),increment=identityNumber(declaration,"increment");
        NumericRange domain=field.type.integer.range();
        if (increment==0 || domain.min.compareTo(java.math.BigDecimal.valueOf(next))>0 ||
                domain.max.compareTo(java.math.BigDecimal.valueOf(next))<0)
            throw new IllegalArgumentException("Identity value outside declared domain");
        String request="",label="",jdbc="";
        if (declaration.has("generatedKeys")) {
            JsonObject keys=object(declaration.get("generatedKeys"));
            request=string(keys,"request");
            label=string(keys,"label");
            jdbc=string(keys,"jdbcType");
            if (!("RETURN_GENERATED_KEYS".equals(request) || "COLUMN_NAME".equals(request)) ||
                    label.trim().isEmpty() || !jdbc.equals(field.type.integer.jdbcType().name()) ||
                    !"SINGLE_NON_NULL_IDENTITY".equals(string(keys,"result")))
                throw new IllegalArgumentException("Invalid generated key result contract");
        }
        return new SchemaCatalog.WriteContract.Identity(observed,next,increment,request,label,jdbc,ordered);
    }

    private static long identityNumber(JsonObject declaration,String name) {
        String value=string(declaration,name);
        if (!value.matches("-?[0-9]{1,19}")) throw new IllegalArgumentException("Invalid identity number");
        try { return Long.parseLong(value); }
        catch (NumberFormatException overflow) { throw new IllegalArgumentException("Invalid identity number"); }
    }

    private static JsonObject object(JsonElement value) {
        if (SqlSyntax.cancellationRequested()) throw new IllegalArgumentException("CANCELLED");
        if (value==null || !value.isJsonObject()) throw new IllegalArgumentException("Expected metadata object");
        return value.getAsJsonObject();
    }
    private static JsonArray rows(JsonObject object,String field) {
        JsonElement value=object.get(field);
        if (value==null || !value.isJsonArray()) throw new IllegalArgumentException("Expected metadata rows");
        return value.getAsJsonArray();
    }

    private static List<String> procedureKey(JsonObject row) {
        return Arrays.asList(string(row,"PROCEDURE_CAT"),string(row,"PROCEDURE_SCHEM"),
                string(row,"PROCEDURE_NAME"),string(row,"SPECIFIC_NAME"));
    }

    private static SqlType routineType(JsonObject row,DialectProfile profile) {
        SqlType type=SqlType.snapshotType(string(row,"TYPE_NAME"),optionalNumber(row,"PRECISION"),optionalNumber(row,"SCALE"),profile);
        if (type.family==SqlType.Family.CHARACTER && type.length!=null && type.length>0 &&
                (type.nativeName.equals("VARCHAR") || profile.dialect.has(Dialect.Feature.VARCHAR2_TYPE) && type.nativeName.equals("VARCHAR2")))
            return SqlType.character(type.length,false,profile.textWidth);
        return type;
    }

    private static List<Routine> procedureContracts(JsonObject snapshot,DialectProfile profile,Set<String> contracts) {
        if (!snapshot.has("procedureContracts")) return Collections.emptyList();
        Dialect dialect=profile.dialect;
        Map<List<String>,Routine> declared=new HashMap<>();
        Map<List<String>,Integer> declaredCounts=new HashMap<>();
        Set<List<String>> duplicates=new HashSet<>();
        for (JsonElement element:rows(snapshot,"procedures")) {
            JsonObject row=object(element);
            List<String> name=routineName(row,"PROCEDURE",dialect);
            declaredCounts.merge(name,1,Integer::sum);
            Routine routine=new Routine(name,string(row,"SPECIFIC_NAME"),number(row,"PROCEDURE_TYPE",-1));
            routine.declaration(row,"PROCEDURE_CALL_CONTRACT_REQUIRED");
            if (declared.putIfAbsent(procedureKey(row),routine)!=null) duplicates.add(name);
        }
        Map<Routine,Integer> arities=new IdentityHashMap<>();
        Map<Routine,JsonObject> approvals=new IdentityHashMap<>();
        Map<List<String>,Set<Integer>> approvedCounts=new HashMap<>();
        List<Routine> approved=new ArrayList<>();
        String issue="PROCEDURE_CALL_CONTRACT_REQUIRED";
        for (JsonElement element:rows(snapshot,"procedureContracts")) {
            JsonObject row=object(element);
            Routine signature=declared.get(procedureKey(row));
            String id=approvalId(row.get("contractId"),issue);
            int arity=number(row,"arity",-1);
            String evaluation=string(row,"evaluation");
            if (signature==null || signature.overload.isEmpty() || signature.name.size()<2 || duplicates.contains(signature.name) ||
                    declaredCounts.get(signature.name)>1 && !signature.fixedArity ||
                    signature.resultKind!=DatabaseMetaData.procedureNoResult || MappedFunction.systemOwner(signature.name.get(0)) ||
                    arity<0 || arity>1024 || !("JDBC_CALL".equals(evaluation) || "NATIVE_CALL".equals(evaluation)) ||
                    !contracts.add(id) ||
                    arities.putIfAbsent(signature,arity)!=null ||
                    !approvedCounts.computeIfAbsent(signature.name,k->new HashSet<>()).add(arity))
                throw new IllegalArgumentException(issue);
            signature.readArity(row,issue);
            signature.approvedContract=id;
            signature.nativeCall="NATIVE_CALL".equals(evaluation);
            signature.preservesText=new JsonPrimitive("NONEMPTY_PRESERVE_SPACES").equals(row.get("characterDomain"));
            if (row.has("civilRange")) signature.civilRange=CivilRange.read(row.get("civilRange"));
            if (row.has("trailingDefaultNullability") && !row.has("trailingDefaultContracts"))
                throw new IllegalArgumentException(issue);
            if (row.has("trailingDefaultContracts")) {
                if (!signature.nativeCall || signature.fixedArity || declaredCounts.get(signature.name)!=1)
                    throw new IllegalArgumentException(issue);
            } else signature.fixedArity=true;
            approvals.put(signature,row);
            approved.add(signature);
        }
        // Partial approval cannot rule out an unlisted default or variadic overload.
        for (Map.Entry<List<String>,Set<Integer>> group:approvedCounts.entrySet())
            if (group.getValue().size()!=declaredCounts.get(group.getKey())) throw new IllegalArgumentException(issue);
        for (JsonElement element:rows(snapshot,"procedureArguments")) {
            JsonObject row=object(element);
            Routine signature=declared.get(procedureKey(row));
            if (signature==null || signature.approvedContract==null) continue;
            int ordinal=number(row,"ORDINAL_POSITION",-1),mode=number(row,"COLUMN_TYPE",-1);
            SqlType type=routineType(row,profile);
            Routine.Parameter parameter=new Routine.Parameter(type,mode,number(row,"NULLABLE",-1),number(row,"DATA_TYPE",Types.OTHER));
            if (ordinal<1 || ordinal>arities.get(signature) ||
                    mode!=DatabaseMetaData.procedureColumnIn && mode!=DatabaseMetaData.procedureColumnOut &&
                            mode!=DatabaseMetaData.procedureColumnInOut ||
                    parameter.nullable!=DatabaseMetaData.procedureNoNulls && parameter.nullable!=DatabaseMetaData.procedureNullable ||
                    !parameter.supports(dialect) ||
                    type.integer==null && !(type.family==SqlType.Family.EXACT_DECIMAL &&
                            (parameter.jdbcType==Types.DECIMAL || parameter.jdbcType==Types.NUMERIC) ||
                            (mode==DatabaseMetaData.procedureColumnIn || !signature.nativeCall) &&
                                    (type.temporal() && (type.family==SqlType.Family.TIME || signature.civilRange!=null) ||
                                            signature.preservesText && type.verifiedVarchar())) ||
                    signature.arguments.putIfAbsent(ordinal,parameter)!=null) throw new IllegalArgumentException(issue);
        }
        for (Routine routine:approved) {
            if (!routine.orderedParameters() || routine.arguments.size()!=arities.get(routine)) throw new IllegalArgumentException(issue);
            JsonObject approval=approvals.get(routine);
            if (approval.has("trailingDefaultContracts")) {
                routine.defaults(rows(approval,"trailingDefaultContracts"),profile);
                if (approval.has("trailingDefaultNullability"))
                    routine.defaultStates(rows(approval,"trailingDefaultNullability"));
                for (Map.Entry<Integer,Routine.Parameter> entry:routine.arguments.entrySet()) {
                    Routine.Parameter parameter=entry.getValue();
                    if (parameter.mode!=DatabaseMetaData.procedureColumnIn ||
                            parameter.nullable==DatabaseMetaData.procedureNoNulls &&
                            routine.defaultState(entry.getKey()-1)==TypedValue.Nullability.NULL_ONLY)
                        throw new IllegalArgumentException(issue);
                }
            }
            routine.readTimeRange(approval,dialect);
            for (Routine.Parameter parameter:routine.arguments.values())
                if (parameter.type.family==SqlType.Family.TIME && routine.times==null)
                    throw new IllegalArgumentException("CLOCK_TIME_RANGE_INVALID");
            numericArguments(routine,approval,dialect,true);
        }
        return approved;
    }

    private static List<String> routineKey(JsonObject row) {
        return Arrays.asList(string(row,"FUNCTION_CAT"),string(row,"FUNCTION_SCHEM"),string(row,"FUNCTION_NAME"),string(row,"SPECIFIC_NAME"));
    }

    private static List<String> routineName(JsonObject row,String prefix,Dialect dialect) {
        List<String> name=name(row,prefix);
        String container=string(row,prefix+"_CAT");
        if (container.isEmpty()) return name;
        if (dialect.has(Dialect.Feature.CATALOG_AS_SCHEMA) && name.size()==1) return Arrays.asList(container,name.get(0));
        if (dialect.has(Dialect.Feature.PACKAGES) && name.size()==2) return Arrays.asList(name.get(0),container,name.get(1));
        return name;
    }
    private static String relationIssue(String type) {
        switch (type) {
            case "TABLE": case "BASE TABLE": return null;
            case "SYNONYM": case "ALIAS": return "SYNONYM_TARGET_CONTRACT_REQUIRED";
            case "LOCAL TEMPORARY": case "GLOBAL TEMPORARY": case "TEMPORARY":
            case "TEMPORARY TABLE": return "TEMPORARY_RELATION_SCOPE_REQUIRED";
            case "FOREIGN TABLE": case "REMOTE TABLE": return "REMOTE_RELATION_CONTRACT_REQUIRED";
            case "VIEW": case "MATERIALIZED VIEW": return "SCHEMA_VIEW_DEFINITION_REQUIRED";
            default: return "RELATION_CONTRACT_REQUIRED";
        }
    }

    private static Map<String,List<String>> searchPath(JsonObject snapshot,Dialect dialect) {
        if (!snapshot.has("relationSearchPath")) return Collections.emptyMap();
        JsonObject context=object(snapshot.get("relationSearchPath"));
        if (!new JsonPrimitive(true).equals(context.get("complete")) || !context.has("schemas") ||
                !context.get("schemas").isJsonArray()) throw new IllegalArgumentException("SCHEMA_SEARCH_PATH_REQUIRED");
        Map<String,Integer> ranks=new LinkedHashMap<>();
        for (JsonElement entry:context.getAsJsonArray("schemas")) {
            if (!entry.isJsonPrimitive() || !entry.getAsJsonPrimitive().isString())
                throw new IllegalArgumentException("SCHEMA_SEARCH_PATH_REQUIRED");
            String name=entry.getAsString();
            if (name.trim().isEmpty() || name.chars().anyMatch(Character::isISOControl) ||
                    ranks.putIfAbsent(name,ranks.size())!=null) throw new IllegalArgumentException("SCHEMA_SEARCH_PATH_REQUIRED");
        }
        if (ranks.isEmpty()) throw new IllegalArgumentException("SCHEMA_SEARCH_PATH_REQUIRED");
        boolean caseUncertain=dialect.has(Dialect.Feature.COLUMN_CASE_REVIEW) || dialect==Dialect.SQLSERVER;
        Map<String,String> owners=new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        Map<String,String> spellings=new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        if (caseUncertain) for (String owner:ranks.keySet())
            if (owners.put(owner,owner)!=null) throw new IllegalArgumentException("SCHEMA_SEARCH_PATH_CONFLICT");
        Map<String,List<String>> first=new LinkedHashMap<>();
        Set<List<String>> seen=new HashSet<>();
        Set<String> catalogs=new HashSet<>();
        for (JsonElement element:rows(snapshot,"tables")) {
            JsonObject row=object(element);
            List<String> name=tableName(row,dialect);
            if (name.size()!=2) throw new IllegalArgumentException("SCHEMA_SEARCH_PATH_REQUIRED");
            // A schema-qualified reference bypasses the default search order,
            // but it still resolves in the same database. Do not allow an
            // off-path row from another catalog to supply its shape or keys.
            if (!dialect.has(Dialect.Feature.CATALOG_AS_SCHEMA)) {
                catalogs.add(string(row,"TABLE_CAT"));
                if (catalogs.size()>1) throw new IllegalArgumentException("SCHEMA_SEARCH_PATH_CONFLICT");
            }
            Integer rank=ranks.get(name.get(0));
            if (caseUncertain && rank==null && owners.containsKey(name.get(0)))
                throw new IllegalArgumentException("SCHEMA_SEARCH_PATH_CONFLICT");
            if (rank==null) continue;
            if (caseUncertain) {
                String spelling=spellings.putIfAbsent(name.get(1),name.get(1));
                if (spelling!=null && !spelling.equals(name.get(1)))
                    throw new IllegalArgumentException("SCHEMA_SEARCH_PATH_CONFLICT");
            }
            if (!seen.add(name)) throw new IllegalArgumentException("SCHEMA_SEARCH_PATH_CONFLICT");
            // Views and other non-table objects must also shadow a later table with the same name.
            List<String> prior=first.get(name.get(1));
            if (prior==null || rank<ranks.get(prior.get(0))) first.put(name.get(1),name);
        }
        return first;
    }

    private static List<String> tableName(JsonObject row,Dialect dialect) {
        return tableName(row,dialect,"TABLE");
    }
    // Imported and exported JDBC rows can repeat the same component. Only
    // identical observations at a given ordinal belong to the same key.
    private static final class ReferenceKey {
        final boolean anonymous;
        final Set<String> columns=new LinkedHashSet<>();
        final Map<Integer,List<String>> positions=new HashMap<>();
        final Set<String> targets=new HashSet<>();
        List<String> contract;
        int last;
        boolean simple;
        ReferenceKey(String name) { anonymous=name.trim().isEmpty(); }
        private static String action(JsonObject row,String name) {
            Integer code=optionalNumber(row,name);
            // Missing observations must not imply an explicit NO ACTION.
            return code==null?"":Definition.ForeignKey.Action.fromJdbc(code).name();
        }
        private static String timing(JsonObject row) {
            Integer code=optionalNumber(row,"DEFERRABILITY");
            if (code==null) return "";
            switch (code) {
                case java.sql.DatabaseMetaData.importedKeyInitiallyDeferred:
                case java.sql.DatabaseMetaData.importedKeyInitiallyImmediate:
                case java.sql.DatabaseMetaData.importedKeyNotDeferrable: return code.toString();
                default: throw new IllegalArgumentException("SCHEMA_FOREIGN_KEY_CONTRACT_REQUIRED");
            }
        }
        void add(JsonObject row) {
            String child=string(row,"FKCOLUMN_NAME"),parent=string(row,"PKCOLUMN_NAME");
            columns.add(child);
            String update=action(row,"UPDATE_RULE"),delete=action(row,"DELETE_RULE"),evaluation=timing(row);
            String match=string(row,"nullMatch");
            if (row.has("nullMatch") && (anonymous || !match.equals("SIMPLE") && !match.equals("FULL")))
                throw new IllegalArgumentException("SCHEMA_FOREIGN_KEY_CONTRACT_REQUIRED");
            if (anonymous) return;
            simple=match.equals("SIMPLE");
            targets.add(parent);
            int position=number(row,"KEY_SEQ",0);
            List<String> values=Arrays.asList(string(row,"PKTABLE_CAT"),string(row,"PKTABLE_SCHEM"),
                    string(row,"PKTABLE_NAME"),string(row,"PK_NAME"),update,delete,evaluation,match);
            List<String> pair=Arrays.asList(child,parent);
            List<String> prior=positions.putIfAbsent(position,pair);
            if (position<1 || parent.isEmpty() || values.get(2).isEmpty() ||
                    prior!=null && !prior.equals(pair) || contract!=null && !contract.equals(values))
                throw new IllegalArgumentException("SCHEMA_FOREIGN_KEY_CONTRACT_REQUIRED");
            contract=values;
            last=Math.max(last,position);
        }
        void validate() {
            if (!anonymous && (positions.size()!=last || columns.size()!=last || targets.size()!=last))
                throw new IllegalArgumentException("SCHEMA_FOREIGN_KEY_CONTRACT_REQUIRED");
        }
    }

    private static List<SchemaCatalog.WriteContract.ChildKey> childKeys(Map<String,ReferenceKey> constraints) {
        if (constraints==null) return Collections.emptyList();
        List<SchemaCatalog.WriteContract.ChildKey> groups=new ArrayList<>();
        for (ReferenceKey key:constraints.values())
            groups.add(new SchemaCatalog.WriteContract.ChildKey(key.columns,key.simple));
        return groups;
    }

    private static void reference(JsonObject row,String side,Dialect dialect,Map<List<String>,String> catalogs,
                                  Map<List<String>,Map<String,SchemaCatalog.Field>> fields,Map<List<String>,Set<String>> links,
                                  UnresolvedOwners unresolved) {
        List<String> table=tableName(row,dialect,side+"TABLE");
        if (!fields.containsKey(table)) {
            unresolved.observe(table,string(row,side+"TABLE_CAT"),catalogs);
            return;
        }
        String column=string(row,side+"COLUMN_NAME");
        if (!Objects.equals(catalogs.get(table),string(row,side+"TABLE_CAT")) ||
                !fields.get(table).containsKey(column) || number(row,"KEY_SEQ",0)<1)
            throw new IllegalArgumentException("SCHEMA_FOREIGN_KEY_CONTRACT_REQUIRED");
        links.computeIfAbsent(table,k->new LinkedHashSet<>()).add(column);
    }
    private static List<String> tableName(JsonObject row,Dialect dialect,String prefix) {
        List<String> name=name(row,prefix);
        String catalog=string(row,prefix+"_CAT");
        if (dialect.has(Dialect.Feature.CATALOG_AS_SCHEMA) && name.size()==1 && !catalog.isEmpty())
            return Collections.unmodifiableList(Arrays.asList(catalog,name.get(0)));
        return name;
    }
    private static List<String> name(JsonObject row,String prefix) {
        List<String> name=new ArrayList<>();
        String schema=string(row,prefix+"_SCHEM");
        if (!schema.isEmpty()) name.add(schema);
        String local=string(row,prefix+"_NAME");
        if (local.isEmpty()) throw new IllegalArgumentException("Missing metadata identifier");
        name.add(local);
        return Collections.unmodifiableList(name);
    }
    // Unlike JDBC export fields, approval keys have no legacy numeric
    // representation. Never let a JSON boolean select a textual contract.
    private static String approvalId(JsonElement value,String issue) {
        if (value==null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString())
            throw new IllegalArgumentException(issue);
        String id=value.getAsString();
        if (!id.matches("[A-Za-z_][A-Za-z0-9_.-]{0,63}")) throw new IllegalArgumentException(issue);
        return id;
    }

    private static boolean identifierToken(JsonElement value) {
        return value!=null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString() &&
                value.getAsString().indexOf(0)<0;
    }

    private static String string(JsonObject row,String key) {
        JsonElement value=row.get(key);
        if (value==null || value.isJsonNull()) return "";
        if ((key.endsWith("_CAT") || key.endsWith("_SCHEM") || key.endsWith("_NAME") ||
                "column".equals(key) || "label".equals(key) || "INDEX_QUALIFIER".equals(key)) &&
                !identifierToken(value)) throw new IllegalArgumentException("SCHEMA_IDENTIFIER_REQUIRED");
        if (!value.isJsonPrimitive()) throw new IllegalArgumentException("Expected scalar metadata field");
        return value.getAsString();
    }
    // Earlier JDBC exports used textual flags. Only an absent field can
    // fall back to legacy evidence. Explicit null and malformed flags cannot.
    private static Boolean flag(JsonObject row,String key,String issue) {
        JsonElement value=row.get(key);
        if (value==null) return null;
        if (value.isJsonPrimitive()) {
            JsonPrimitive token=value.getAsJsonPrimitive();
            if (token.isBoolean()) return token.getAsBoolean();
            if (token.isString()) {
                String flag=Token.keyword(token.getAsString());
                if ("TRUE".equals(flag)) return Boolean.TRUE;
                if ("FALSE".equals(flag)) return Boolean.FALSE;
            }
        }
        throw new IllegalArgumentException(issue);
    }

    private static Integer optionalNumber(JsonObject row,String key) {
        String value=string(row,key);
        if (value.isEmpty()) return null;
        // Validate before parsing to keep oversized or non-ASCII values out
        // of exception messages. Negative JDBC type codes remain valid.
        int start=value.charAt(0)=='-' || value.charAt(0)=='+'?1:0;
        if (value.length()==start) throw new IllegalArgumentException("SCHEMA_INTEGER_FIELD_INVALID");
        long result=0;
        for (int i=start;i<value.length();i++) {
            if ((i&4095)==4095) SqlEngine.checkAnalysisCancellation();
            int digit=value.charAt(i)-'0';
            if (digit<0 || digit>9) throw new IllegalArgumentException("SCHEMA_INTEGER_FIELD_INVALID");
            result=result*10+digit;
            if (result>2147483648L) throw new IllegalArgumentException("SCHEMA_INTEGER_FIELD_INVALID");
        }
        if (value.charAt(0)=='-') result=-result;
        if (result<Integer.MIN_VALUE || result>Integer.MAX_VALUE)
            throw new IllegalArgumentException("SCHEMA_INTEGER_FIELD_INVALID");
        return (int)result;
    }
    private static int number(JsonObject row,String key,int fallback) {
        Integer value=optionalNumber(row,key);
        return value==null?fallback:value;
    }
}
