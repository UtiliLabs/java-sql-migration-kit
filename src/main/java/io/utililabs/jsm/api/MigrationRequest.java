package io.utililabs.jsm.api;

import io.utililabs.jsm.internal.InputSnapshot.InvalidInput;

import io.utililabs.jsm.internal.InputSnapshot;
import io.utililabs.jsm.sql.Dialect;
import io.utililabs.jsm.sql.DialectProfile;
import io.utililabs.jsm.sql.ObjectMappings;
import io.utililabs.jsm.extract.MapperXml;
import io.utililabs.jsm.source.RelativeGlob;
import java.nio.charset.Charset;
import java.nio.file.Path;
import java.util.*;

/**
 * Immutable input for a single analysis, conversion or verification scope.
 * Supply either direct SQL or file inputs. Collections are copied on entry.
 * Builders are not thread-safe. Callbacks belong to the caller and must be safe
 * for concurrent use when shared between sessions.
 */
public final class MigrationRequest {
    final transient List<Path> sources,referenceRoots;
    final transient Path sourceSchema, targetSchema;
    final transient Path outputDirectory;
    final transient String sql;
    final DialectProfile from, to;
    final String fromJdbcProduct,toJdbcProduct;
    final transient ObjectMappings objectMappings;
    final boolean scriptTransactions;
    final boolean myBatisDtdHttps;
    final transient Charset encoding;
    final transient Map<RelativeGlob, Charset> fileEncodings;
    final Set<String> extensions;
    final boolean restrictExtensions;
    final transient List<RelativeGlob> include, exclude;
    final transient List<SourceFormat> formats;
    final transient Map<SourceProfile,ObjectMappings> sourceProfiles;
    final transient Map<String,Map<String,Integer>> mapperCollectionBounds;
    final transient Map<String,MapperXml.DatabaseIds> mapperDatabaseIds;
    final Limits limits;
    final transient java.util.function.BooleanSupplier cancelled;
    final transient java.util.function.IntConsumer progress;
    final transient ProgressListener progressListener;

    // Propagate through worker and transaction cleanup before translating at
    // the API boundary. Never expose callback messages or retain their causes.
    static final class SignalFailure extends RuntimeException {
        private static final long serialVersionUID=1L;
        SignalFailure() {
            // Never call user exception accessors while unwinding a signal.
            super("CANCELLATION_SIGNAL_FAILED",null,true,false);
        }
    }

    static <T> T required(T value,String code) {
        if (value==null) throw new InvalidInput(code);
        return value;
    }

    private MigrationRequest(Builder b) {
        if (b.sources.isEmpty() == (b.sql == null) || b.sql!=null && !b.referenceRoots.isEmpty())
            throw new InvalidInput("Choose file paths or direct SQL");
        sources=Collections.unmodifiableList(new ArrayList<>(b.sources));
        referenceRoots=Collections.unmodifiableList(new ArrayList<>(b.referenceRoots));
        sourceSchema=b.sourceSchema;
        targetSchema=b.targetSchema;
        outputDirectory=b.outputDirectory;
        sql = b.sql;
        from=b.fromProfile();
        to=b.toProfile();
        objectMappings=ObjectMappings.of(from.dialect,to.dialect,b.schemaMappings,b.tableMappings,b.columnMappings)
                .validatedFor(from,to);
        fromJdbcProduct=b.fromJdbcProduct;
        toJdbcProduct=b.toJdbcProduct;
        scriptTransactions=b.scriptTransactions;
        myBatisDtdHttps=b.myBatisDtdHttps;
        encoding = b.encoding;
        fileEncodings = Collections.unmodifiableMap(new LinkedHashMap<>(b.fileEncodings));
        extensions = Collections.unmodifiableSet(new TreeSet<>(b.extensions));
        restrictExtensions=b.restrictExtensions;
        include=globs(b.include); exclude=globs(b.exclude);
        formats=Collections.unmodifiableList(new ArrayList<>(b.formats));
        if (b.sourceProfiles.size()>128 || sql!=null && !b.sourceProfiles.isEmpty())
            throw new InvalidInput("SOURCE_PROFILE_SCOPE_REQUIRED");
        Map<SourceProfile,ObjectMappings> profiles=new LinkedHashMap<>();
        for (SourceProfile profile:b.sourceProfiles)
            profiles.put(profile,profile.mappings(from,to,objectMappings));
        sourceProfiles=Collections.unmodifiableMap(profiles);
        Map<String,Map<String,Integer>> bounds=new TreeMap<>();
        b.mapperCollectionBounds.forEach((name,collections)->bounds.put(name,Collections.unmodifiableMap(new TreeMap<>(collections))));
        mapperCollectionBounds=Collections.unmodifiableMap(bounds);
        mapperDatabaseIds=Collections.unmodifiableMap(new TreeMap<>(b.mapperDatabaseIds));
        limits=b.limits;
        java.util.function.BooleanSupplier signal=b.cancelled;
        cancelled=()->{
            try { return signal.getAsBoolean(); }
            catch (java.util.concurrent.CancellationException stop) { return true; }
            catch (RuntimeException failure) { throw new SignalFailure(); }
        };
        progress=b.progress;
        progressListener=b.progressListener;
    }

    private static List<RelativeGlob> globs(Collection<String> masks) {
        List<RelativeGlob> compiled=new ArrayList<>();
        for (String mask:masks) compiled.add(new RelativeGlob(mask));
        return Collections.unmodifiableList(compiled);
    }

    String exclusion(io.utililabs.jsm.source.SourceScope.Root root,String path,Path file) {
        if (root.excluded(file,path,exclude)) return "EXCLUDED_FILE";
        if (!include.isEmpty() && include.stream().noneMatch(glob->glob.matches(path))) return "OUTSIDE_INCLUDE";
        if (restrictExtensions && !extensions.contains(extension(file))) return "EXTENSION_FILTER";
        return null;
    }
    static String extension(Path path) {
        if (path.getFileName()==null) return "";
        String name=path.getFileName().toString();
        int dot=name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot+1).toLowerCase(Locale.ROOT);
    }

    static boolean isSchemaSnapshot(Path path) {
        return path!=null && path.getFileName()!=null &&
                path.getFileName().toString().toLowerCase(java.util.Locale.ROOT).endsWith(".json");
    }

    /**
     * Inspect the resource budget for this request.
     * @return immutable execution limits
     */
    public Limits getLimits() { return limits; }

    static <T> List<T> checkedCopy(Collection<?> values,Class<T> type,String code) {
        return InputSnapshot.list(values,type,code);
    }

    static Map<String,String> checkedStrings(Map<?,?> attributes,String code) {
        return InputSnapshot.map(attributes,String.class,String.class,Integer.MAX_VALUE,code);
    }

    /**
     * Start a new migration request.
     * @return a mutable builder for one request
     */
    public static Builder builder() { return new Builder(); }

    Charset encodingFor(String relative) {
        Charset selected = encoding;
        boolean matched = false;
        for (Map.Entry<RelativeGlob, Charset> rule : fileEncodings.entrySet()) {
            if (!rule.getKey().matches(relative)) continue;
            if (matched && !Objects.equals(selected, rule.getValue()))
                throw new InvalidInput("ENCODING_RULE_CONFLICT");
            selected = rule.getValue();
            matched = true;
        }
        return selected;
    }

    /** Mutable settings for an individual request. Build before sharing the resulting request. */
    public static final class Builder {
        /** Start a fresh builder with the same defaults as the static factory. */
        public Builder() {}

        private transient List<Path> sources=Collections.emptyList(),referenceRoots=Collections.emptyList();
        private transient Path sourceSchema, targetSchema;
        private transient Path outputDirectory;
        private transient String sql;
        private String from, to, fromVersion, toVersion;
        private String fromJdbcProduct="",toJdbcProduct="";
        private Integer fromRecursionLimit,toRecursionLimit;
        private boolean fromStatementClock,toStatementClock;
        private DialectProfile.TextWidth fromTextWidth=DialectProfile.TextWidth.UNCONFIRMED;
        private DialectProfile.TextWidth toTextWidth=DialectProfile.TextWidth.UNCONFIRMED;
        private java.time.DayOfWeek fromWeekStart,toWeekStart;
        private transient Map<String,String> fromSession=Collections.emptyMap(),toSession=Collections.emptyMap();
        private DialectProfile.Backslash fromBackslash=DialectProfile.Backslash.UNKNOWN,toBackslash=DialectProfile.Backslash.UNKNOWN;
        private boolean scriptTransactions;
        private boolean myBatisDtdHttps;
        private transient final Map<String,String> schemaMappings=new LinkedHashMap<>(),tableMappings=new LinkedHashMap<>(),
                columnMappings=new LinkedHashMap<>();
        private transient Charset encoding;
        private transient final Map<RelativeGlob, Charset> fileEncodings = new LinkedHashMap<>();
        private transient List<String> include=Collections.emptyList(), exclude=Collections.emptyList();
        private transient final List<SourceFormat> formats=new ArrayList<>();
        private transient final List<SourceProfile> sourceProfiles=new ArrayList<>();
        private transient final Map<String,Map<String,Integer>> mapperCollectionBounds=new TreeMap<>();
        private transient final Map<String,MapperXml.DatabaseIds> mapperDatabaseIds=new TreeMap<>();
        private boolean restrictExtensions;
        private Limits limits=Limits.builder().build();
        private transient java.util.function.BooleanSupplier cancelled=()->false;
        private transient java.util.function.IntConsumer progress;
        private transient ProgressListener progressListener;
        private final Set<String> extensions = new TreeSet<>(Arrays.asList("sql","qry","query","xml","java","properties","yml","yaml","json","jpql","hql"));
        private DialectProfile fromProfile() {
            return new DialectProfile(Dialect.parse(from),fromVersion,fromRecursionLimit,fromStatementClock,fromTextWidth,fromWeekStart,fromBackslash,fromSession);
        }
        private DialectProfile toProfile() {
            return new DialectProfile(Dialect.parse(to),toVersion,toRecursionLimit,toStatementClock,toTextWidth,toWeekStart,toBackslash,toSession);
        }
        /**
         * Effective non-sensitive settings, also available before selecting input or dialects.
         * @return effective settings suitable for reporting
         */
        public Map<String,Object> redactedSettings() {
            Map<String,Object> result=new LinkedHashMap<>();
            profileSettings(result,"from",from==null?null:fromProfile());
            profileSettings(result,"to",to==null?null:toProfile());
            result.put("sourceCount",sources.size());
            result.put("referenceCount",referenceRoots.size());
            result.put("sourceSchemaConfigured",sourceSchema!=null);
            result.put("targetSchemaConfigured",targetSchema!=null);
            result.put("encoding",encoding==null?"auto":encoding.name());
            result.put("encodingRules",fileEncodings.size());
            result.put("restrictExtensions",restrictExtensions);
            result.put("extensionCount",extensions.size());
            result.put("includeCount",include.size());
            result.put("excludeCount",exclude.size());
            result.put("customFormats",formats.size());
            result.put("sourceProfiles",sourceProfiles.size());
            result.put("objectMappings",schemaMappings.size()+tableMappings.size()+columnMappings.size());
            result.put("collectionBounds",mapperCollectionBounds.size());
            result.put("databaseIdRules",mapperDatabaseIds.size());
            result.put("scriptTransactions",scriptTransactions);
            result.put("myBatisDtdHttps",myBatisDtdHttps);
            result.put("threads",limits.threads);
            result.put("maxFiles",limits.maxFiles);
            result.put("maxFileBytes",limits.maxFileBytes);
            result.put("maxDepth",limits.maxDepth);
            result.put("maxParseDepth",limits.maxParseDepth);
            result.put("maxVariants",limits.maxVariants);
            result.put("statementTimeoutSeconds",limits.statementTimeoutSeconds);
            return Collections.unmodifiableMap(result);
        }
        private static void profileSettings(Map<String,Object> out,String key,DialectProfile profile) {
            out.put(key,profile==null?"unset":profile.dialect.id());
            if (profile==null) return;
            out.put(key+"Version",profile.version);
            out.put(key+"SessionCount",profile.session.size());
            out.put(key+"StatementClock",profile.statementClockConfirmed);
            out.put(key+"TextWidth",profile.textWidth);
            out.put(key+"Backslash",profile.backslash);
            if (profile.recursionLimit!=null) out.put(key+"RecursionLimit",profile.recursionLimit);
            if (profile.gregorianWeekStart!=null) out.put(key+"WeekStart",profile.gregorianWeekStart);
        }

        /**
         * Replace the entire work scope with one path.
         * @param path file or recursive directory, or null to clear the selection
         * @return this builder
         */
        public Builder source(Path path) { sources=path==null?Collections.emptyList():Collections.singletonList(path); return this; }
        /**
         * Replace the work scope without expanding individual files to their parents.
         * @param paths files and directories in selection order
         * @return this builder
         */
        public Builder sources(Collection<Path> paths) { sources=checkedCopy(paths,Path.class,"SOURCE_PATH_REQUIRED"); return this; }
        /**
         * Replace the read-only reference scope.
         * @param paths files or recursive directories used for analysis only
         * @return this builder
         */
        public Builder referenceRoots(Collection<Path> paths) { referenceRoots=checkedCopy(paths,Path.class,"REFERENCE_PATH_REQUIRED"); return this; }
        /**
         * Supply offline source type and relation evidence.
         * @param ddl source DDL or JSON metadata snapshot
         * @return this builder
         */
        public Builder sourceSchema(Path ddl) { sourceSchema=ddl; return this; }
        /**
         * Supply offline target type and relation evidence.
         * @param ddl target DDL or JSON metadata snapshot
         * @return this builder
         */
        public Builder targetSchema(Path ddl) { targetSchema=ddl; return this; }
        /**
         * The run output location is outside source discovery, including on replay.
         * @param directory reserved output location
         * @return this builder
         */
        public Builder outputDirectory(Path directory) { outputDirectory=directory==null?null:directory.toAbsolutePath().normalize(); return this; }
        /**
         * Analyze direct SQL instead of file inputs.
         * @param text statement text, measured as UTF-8
         * @return this builder
         */
        public Builder sql(String text) { sql = text; return this; }
        /**
         * Select the default source dialect.
         * @param id dialect ID from {@link JsmSession#dialects()}
         * @return this builder
         */
        public Builder from(String id) { from=id; return this; }
        /**
         * Select the target dialect.
         * @param id dialect ID from {@link JsmSession#dialects()}
         * @return this builder
         */
        public Builder to(String id) { to=id; return this; }
        /**
         * Specify the source server release.
         * @param version version interpreted by the source dialect
         * @return this builder
         */
        public Builder fromVersion(String version) { fromVersion=version; return this; }
        /**
         * Specify the target server release.
         * @param version version interpreted by the target dialect
         * @return this builder
         */
        public Builder toVersion(String version) { toVersion=version; return this; }
        /**
         * Confirm individual statement submission and an unmodified server statement clock.
         * @param source source statement clock confirmation
         * @param target target statement clock confirmation
         * @return this builder
         */
        public Builder statementClocks(boolean source,boolean target) {
            fromStatementClock=source; toStatementClock=target; return this;
        }
        /**
         * Confirm UTF-8 round trips and native length units for unqualified character casts.
         * @param source source text width semantics
         * @param target target text width semantics
         * @return this builder
         */
        public Builder textWidths(DialectProfile.TextWidth source,DialectProfile.TextWidth target) {
            if (source==null || target==null) throw new InvalidInput("TEXT_WIDTH_REQUIRED");
            fromTextWidth=source; toTextWidth=target; return this;
        }
        /**
         * Confirm the Gregorian calendar and the weekday numbered one in an Oracle or Tibero session.
         * @param source source first weekday
         * @param target target first weekday
         * @return this builder
         */
        public Builder gregorianWeekStarts(java.time.DayOfWeek source,java.time.DayOfWeek target) {
            fromWeekStart=source; toWeekStart=target; return this;
        }
        /**
         * Copy both profiles before replacing either side of a reusable builder.
         * @param source source session attributes
         * @param target target session attributes
         * @return this builder
         */
        public Builder sessionProfiles(Map<String,String> source,Map<String,String> target) {
            Map<String,String> before=sessionSnapshot(source),after=sessionSnapshot(target);
            fromSession=before;
            toSession=after;
            return this;
        }
        private static Map<String,String> sessionSnapshot(Map<?,?> attributes) {
            if (attributes==null) throw new InvalidInput("SESSION_PROFILE_REQUIRED");
            return checkedStrings(attributes,"Invalid session attribute or value");
        }
        /**
         * Confirmed interpretation in ordinary single-quoted strings, independently for each session.
         * @param source source backslash interpretation
         * @param target target backslash interpretation
         * @return this builder
         */
        public Builder stringBackslashes(DialectProfile.Backslash source,DialectProfile.Backslash target) {
            fromBackslash=source; toBackslash=target; return this;
        }
        /**
         * Confirm that SQL scripts run outside any application-managed or existing transaction.
         * @param ownsTransaction true when the caller controls transaction boundaries
         * @return this builder
         */
        public Builder scriptTransactions(boolean ownsTransaction) { scriptTransactions=ownsTransaction; return this; }
        /**
         * Use the HTTPS address of the same standard MyBatis 3 DTD.
         * @param enabled whether to permit the DTD URL edit
         * @return this builder
         */
        public Builder myBatisDtdHttps(boolean enabled) { myBatisDtdHttps=enabled; return this; }
        /**
         * Native SQL identifier spellings. Table and column paths are schema-qualified.
         * @param source source schema identifier
         * @param target target schema identifier
         * @return this builder
         */
        public Builder schemaMapping(String source,String target) { addMapping(schemaMappings,source,target); return this; }
        /**
         * Add a table mapping for schema resolution.
         * @param source source table name
         * @param target target table name
         * @return this builder
         */
        public Builder tableMapping(String source,String target) { addMapping(tableMappings,source,target); return this; }
        /**
         * Add a column mapping for schema resolution.
         * @param source source column identifier
         * @param target target column identifier
         * @return this builder
         */
        public Builder columnMapping(String source,String target) { addMapping(columnMappings,source,target); return this; }
        private static void addMapping(Map<String,String> mappings,String source,String target) {
            if (source==null || target==null || mappings.putIfAbsent(source,target)!=null)
                throw new InvalidInput("OBJECT_MAPPING_COLLISION");
        }
        /**
         * Optional verified MySQL or MariaDB session limits on recursive CTE iterations.
         * @param source source recursion limit
         * @param target target recursion limit
         * @return this builder
         */
        public Builder recursionLimits(Integer source,Integer target) {
            fromRecursionLimit=source; toRecursionLimit=target; return this;
        }
        /**
         * Set the default input encoding.
         * @param charset charset used when no file override applies
         * @return this builder
         */
        public Builder encoding(Charset charset) { encoding=charset; return this; }
        /**
         * Root-relative override. A null charset selects BOM/declaration detection and strict UTF-8 fallback.
         * @param glob root-relative file pattern
         * @param charset encoding for matching files
         * @return this builder
         */
        public Builder encoding(String glob, Charset charset) {
            fileEncodings.put(new RelativeGlob(glob), charset);
            return this;
        }
        /**
         * Replace the inclusion patterns.
         * @param masks root-relative glob patterns
         * @return this builder
         */
        public Builder include(Collection<String> masks) { include=checkedCopy(masks,String.class,"INCLUDE_PATTERN_REQUIRED"); return this; }
        /**
         * Replace the exclusion patterns.
         * @param masks root-relative glob patterns
         * @return this builder
         */
        public Builder exclude(Collection<String> masks) { exclude=checkedCopy(masks,String.class,"EXCLUDE_PATTERN_REQUIRED"); return this; }
        /**
         * Register a file extraction rule.
         * @param format validated container and parameter settings
         * @return this builder
         */
        public Builder format(SourceFormat format) { formats.add(required(format,"SOURCE_FORMAT_REQUIRED")); return this; }
        /**
         * Register a scoped source dialect and schema.
         * @param profile profile selected by root, file or mapper
         * @return this builder
         */
        public Builder sourceProfile(SourceProfile profile) { sourceProfiles.add(required(profile,"SOURCE_PROFILE_REQUIRED")); return this; }
        /**
         * Records an upper bound already enforced by callers of the named MyBatis statement.
         * @param statement qualified mapper ID
         * @param collection collection property path
         * @param maxItems maximum number of items per expansion
         * @return this builder
         */
        public Builder mapperCollectionBound(String statement,String collection,int maxItems) {
            if (statement==null || statement.trim().isEmpty() || statement.length()>512 ||
                    !InputSnapshot.validSetting(statement) ||
                    collection==null || collection.length()>256 ||
                    !io.utililabs.jsm.sql.ParameterStyle.propertyPath(collection) || maxItems<0)
                throw new InvalidInput("Invalid mapper collection bound");
            Integer previous=mapperCollectionBounds.computeIfAbsent(statement,key->new TreeMap<>()).putIfAbsent(collection,maxItems);
            if (previous!=null && previous!=maxItems) throw new InvalidInput("Conflicting mapper collection bound");
            return this;
        }
        /**
         * Confirm the JDBC product names that the application's DB_VENDOR provider receives.
         * @param source source JDBC product name
         * @param target target JDBC product name
         * @return this builder
         */
        public Builder jdbcProductNames(String source,String target) {
            String before=jdbcProduct(source),after=jdbcProduct(target);
            fromJdbcProduct=before;
            toJdbcProduct=after;
            return this;
        }

        private static String jdbcProduct(String name) {
            if (name==null) return "";
            if (!name.matches("[\\p{L}\\p{N}][\\p{L}\\p{N} ._()/-]{0,127}") || !name.equals(name.trim()))
                throw new InvalidInput("DATABASE_ID_PRODUCT_NAME_REQUIRED");
            return name;
        }

        /**
         * Records the actual source and target databaseId selection for one qualified MyBatis statement.
         * @param statement qualified mapper ID
         * @param source original database ID
         * @param target destination database ID
         * @return this builder
         */
        public Builder mapperDatabaseIds(String statement,String source,String target) {
            if (statement==null || statement.length()>512 || statement.lastIndexOf('.')<1 ||
                    statement.endsWith(".") || !statement.equals(statement.trim()) ||
                    !InputSnapshot.validSetting(statement))
                throw new InvalidInput("Expected a qualified MyBatis statement ID");
            MapperXml.DatabaseIds ids=new MapperXml.DatabaseIds(source,target);
            MapperXml.DatabaseIds previous=mapperDatabaseIds.putIfAbsent(statement,ids);
            if (previous!=null && !previous.equals(ids)) throw new InvalidInput("Conflicting mapper databaseIds");
            return this;
        }
        /**
         * Override the per-run resource budget.
         * @param value validated limits
         * @return this builder
         */
        public Builder limits(Limits value) { limits=required(value,"LIMITS_REQUIRED"); return this; }
        /**
         * Register a thread-safe cancellation probe. Return true or throw
         * {@link java.util.concurrent.CancellationException} to stop.
         * @param signal non-blocking probe, callable from different workers
         * @return this builder
         * @throws IllegalArgumentException if the probe is null
         */
        public Builder cancelled(java.util.function.BooleanSupplier signal) { cancelled=required(signal,"CANCELLATION_SIGNAL_REQUIRED"); return this; }
        /**
         * Receives the number of completed input files. Callbacks for one request are serialized.
         * @param listener completed file counter
         * @return this builder
         */
        public Builder progress(java.util.function.IntConsumer listener) { progress=required(listener,"PROGRESS_LISTENER_REQUIRED"); return this; }
        /**
         * Observe actual phase, counts, diagnostic codes, elapsed time and available ETA.
         * @param listener serialized progress receiver
         * @return this builder
         */
        public Builder progressListener(ProgressListener listener) { progressListener=required(listener,"PROGRESS_LISTENER_REQUIRED"); return this; }
        /**
         * Replace the recognized file extensions.
         * @param values nonempty collection of extension names without dots
         * @return this builder
         */
        public Builder extensions(Collection<String> values) { return extensions(values,true); }
        /**
         * Extend the recognized file extensions.
         * @param values additional extension names without dots
         * @return this builder
         */
        public Builder addExtensions(Collection<String> values) { return extensions(values,false); }
        private Builder extensions(Collection<String> values,boolean replace) {
            List<String> copy=checkedCopy(values,String.class,"FILE_EXTENSION_REQUIRED");
            if (replace && copy.isEmpty()) throw new InvalidInput("FILE_EXTENSION_REQUIRED");
            for (String value : copy)
                if (!value.matches("[A-Za-z0-9_-]+")) throw new InvalidInput("FILE_EXTENSION_REQUIRED");
            if (replace) {
                restrictExtensions=true;
                extensions.clear();
            }
            for (String value:copy) extensions.add(value.toLowerCase(Locale.ROOT));
            return this;
        }
        /**
         * Resolve settings and validate the input scope.
         * @return an immutable migration request
         * @throws IllegalArgumentException for inconsistent scope, dialect or resource settings
         */
        public MigrationRequest build() { return new MigrationRequest(this); }
    }
}
