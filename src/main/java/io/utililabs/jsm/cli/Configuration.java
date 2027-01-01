package io.utililabs.jsm.cli;

import io.utililabs.jsm.internal.InputSnapshot.InvalidInput;
import java.io.*;
import java.nio.file.*;
import java.nio.charset.*;
import java.util.*;
import org.yaml.snakeyaml.*;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.nodes.*;
import io.utililabs.jsm.source.FileInput;
import io.utililabs.jsm.api.SourceFormat;
import io.utililabs.jsm.api.SourceProfile;
import io.utililabs.jsm.sql.DialectProfile;
import io.utililabs.jsm.sql.Dialect;
import io.utililabs.jsm.api.MigrationRequest;
import io.utililabs.jsm.api.Limits;
import io.utililabs.jsm.extract.MapperXml;
import io.utililabs.jsm.sql.ParameterStyle;
import io.utililabs.jsm.sql.DialectProfile.TextWidth;
import java.sql.JDBCType;

/** Shared offline YAML entry point for command-line and embedded callers. */
public final class Configuration {
    private Configuration() {}
    private static final int MAX_CODE_POINTS=1048576;

    /** Load a fresh request builder. Subsequent builder calls override YAML defaults.
     * No report is created and configuration cannot authorize a write.
     * @param file local UTF-8 YAML file
     * @return an independent mutable builder
     * @throws IOException if the local file cannot be read or decoded
     * @throws IllegalArgumentException if the path or settings are invalid
     */
    public static MigrationRequest.Builder requestBuilder(Path file) throws IOException {
        if (file==null) throw new InvalidInput("CONFIGURATION_PATH_REQUIRED");
        Configuration settings=load(file);
        MigrationRequest.Builder request=settings.defaults();
        if (settings.sources!=null) request.sources(settings.sources);
        if (settings.referenceRoots!=null) request.referenceRoots(settings.referenceRoots);
        if (settings.directory!=null) request.outputDirectory(settings.directory);
        settings.configure(request,null,null,null,null,null);
        return request;
    }

    MigrationRequest.Builder defaults() {
        return MigrationRequest.builder().from(from).to(to).fromVersion(fromVersion).toVersion(toVersion)
                .recursionLimits(fromRecursionLimit,toRecursionLimit).sourceSchema(sourceSchema)
                .targetSchema(targetSchema).limits(limits.build());
    }

    // Reject aliases before object construction, including scalar aliases
    // excluded from SnakeYAML's collection-alias budget. No second parse.
    private static final class SettingsConstructor extends SafeConstructor {
        private final org.yaml.snakeyaml.resolver.Resolver resolver=new org.yaml.snakeyaml.resolver.Resolver();
        SettingsConstructor(LoaderOptions options) { super(options); }

        Object read(Node root) {
            if (root==null) return null;
            if (!(root instanceof MappingNode)) throw new InvalidInput("YAML_MAPPING_REQUIRED");
            Node migration=null;
            Set<Node> seen=Collections.newSetFromMap(new IdentityHashMap<Node,Boolean>());
            Deque<Node> pending=new ArrayDeque<>();
            pending.push(root);
            while (!pending.isEmpty()) {
                if ((seen.size()&255)==0) io.utililabs.jsm.sql.SqlEngine.checkAnalysisCancellation();
                Node node=pending.pop();
                if (!seen.add(node)) throw new InvalidInput("YAML_ALIAS_NOT_ALLOWED");
                if (node instanceof MappingNode && Tag.MAP.equals(node.getTag())) {
                    Set<String> names=new HashSet<>();
                    for (NodeTuple pair:((MappingNode)node).getValue()) {
                        if (!(pair.getKeyNode() instanceof ScalarNode) || !Tag.STR.equals(pair.getKeyNode().getTag()))
                            throw new InvalidInput("YAML_STRING_KEY_REQUIRED");
                        String key=((ScalarNode)pair.getKeyNode()).getValue();
                        if (!names.add(key)) throw new InvalidInput("YAML_DUPLICATE_KEY");
                        Node value=pair.getValueNode();
                        if (node==root && "migration".equals(key)) migration=value;
                        if (Tag.NULL.equals(value.getTag()) && !(node==migration &&
                                ("schema-source".equals(key) || "schema-target".equals(key))))
                            throw new InvalidInput("YAML_NULL_NOT_ALLOWED");
                        pending.push(pair.getKeyNode());
                        pending.push(pair.getValueNode());
                    }
                } else if (node instanceof SequenceNode && Tag.SEQ.equals(node.getTag())) {
                    for (Node item:((SequenceNode)node).getValue()) {
                        if (Tag.NULL.equals(item.getTag())) throw new InvalidInput("YAML_NULL_NOT_ALLOWED");
                        pending.push(item);
                    }
                } else if (!(node instanceof ScalarNode) || !(Tag.STR.equals(node.getTag()) ||
                        Tag.BOOL.equals(node.getTag()) || Tag.INT.equals(node.getTag()) || Tag.NULL.equals(node.getTag())))
                    throw new InvalidInput("YAML_VALUE_TYPE_INVALID");
                else if (!Tag.STR.equals(node.getTag())) {
                    String value=((ScalarNode)node).getValue();
                    if (Tag.INT.equals(node.getTag()) && value.length()>32)
                        throw new InvalidInput("YAML_INTEGER_OUT_OF_RANGE");
                    if (!node.getTag().equals(resolver.resolve(NodeId.scalar,value,true)))
                        throw new InvalidInput("YAML_VALUE_TYPE_INVALID");
                }
            }
            return constructDocument(root);
        }
    }

    String from, to, fromVersion, toVersion, encoding;
    Path directory;
    String fromJdbcProduct,toJdbcProduct;
    Integer fromRecursionLimit,toRecursionLimit;
    boolean fromStatementClock,toStatementClock;
    TextWidth fromTextWidth=TextWidth.UNCONFIRMED,toTextWidth=TextWidth.UNCONFIRMED;
    java.time.DayOfWeek fromWeekStart,toWeekStart;
    Map<String,String> fromSession=Collections.emptyMap(),toSession=Collections.emptyMap();
    DialectProfile.Backslash fromBackslash=DialectProfile.Backslash.UNKNOWN,toBackslash=DialectProfile.Backslash.UNKNOWN;
    boolean scriptTransactions;
    boolean myBatisDtdHttps;
    List<Path> sources, referenceRoots;
    List<String> extensions, addExtensions;
    Set<String> formats=new LinkedHashSet<>(Arrays.asList("html","xlsx","json"));
    Path sourceSchema, targetSchema;
    List<String> include,exclude;
    final List<SourceFormat> sourceFormats=new ArrayList<>();
    final List<SourceProfile> sourceProfiles=new ArrayList<>();
    final Map<String,Map<String,Integer>> mapperCollectionBounds=new TreeMap<>();
    final Map<String,MapperXml.DatabaseIds> mapperDatabaseIds=new TreeMap<>();
    private final Map<String,String> schemaMappings=new LinkedHashMap<>(),tableMappings=new LinkedHashMap<>(),
            columnMappings=new LinkedHashMap<>();
    final List<Map.Entry<String,Charset>> fileEncodings=new ArrayList<>();
    final Limits.Builder limits=Limits.builder();
    static final String OFFLINE_ONLY="JSM은 오프라인 전용입니다. DB 접속·실행 옵션을 제거하고 convert의 --schema-source와 --schema-target에 로컬 DDL 또는 스키마 JSON을 지정하세요. 저장한 계획은 verify -p로 검증하세요.";
    private static final Set<String> DATABASE_KEYS=Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "jdbc","connection","url","driver","driver-class","driver-jar","user","username","password",
            "user-env","password-env","execute","execute-sql","db-timeout-seconds","max-db-rows","max-db-bytes",
            "iterations","warmup")));

    static boolean removedDatabaseKey(String key) {
        if (key.startsWith("source-") || key.startsWith("target-")) key=key.substring(7);
        if (key.startsWith("jdbc-")) key=key.substring(5);
        return DATABASE_KEYS.contains(key);
    }

    static final String SAMPLE = "source:\n  path: .\n  encoding: UTF-8\nmigration:\n  from: oracle\n  to: postgresql\napply:\n  enabled: false\n  backup: true\nreport:\n  include-sql-text: false\n";

    private static Path localPath(String value) {
        return FileInput.requireLocal(parsedPath(value));
    }

    private static Path parsedPath(String value) {
        try { return Paths.get(value); }
        catch (java.nio.file.InvalidPathException invalid) {
            throw new InvalidInput("INVALID_LOCAL_PATH");
        }
    }

    static Configuration load(Path file) throws IOException {
        return load(file,false);
    }

    static Configuration load(Path file,boolean explicitApply) throws IOException {
        Configuration result = new Configuration();
        if (file == null) return result;
        LoaderOptions limits = new LoaderOptions();
        limits.setAllowDuplicateKeys(false);
        limits.setMaxAliasesForCollections(0);
        limits.setNestingDepthLimit(32);
        limits.setCodePointLimit(MAX_CODE_POINTS);
        Object document;
        try {
            String text=StandardCharsets.UTF_8.newDecoder().decode(
                    java.nio.ByteBuffer.wrap(FileInput.readLocal(file,4*MAX_CODE_POINTS+3))).toString();
            int start=text.startsWith("\uFEFF")?1:0;
            if (text.codePointCount(start,text.length())>MAX_CODE_POINTS)
                throw new InvalidInput("YAML_SIZE_LIMIT");
            SettingsConstructor constructor=new SettingsConstructor(limits);
            DumperOptions options=new DumperOptions();
            Yaml yaml=new Yaml(constructor,new org.yaml.snakeyaml.representer.Representer(options),options,limits);
            try (Reader reader=io.utililabs.jsm.sql.SqlEngine.analysisReader(text)) {
                document=constructor.read(yaml.compose(reader));
            }
        } catch (java.util.concurrent.CancellationException | java.nio.channels.ClosedByInterruptException stopped) {
            throw new InterruptedIOException("CANCELLED");
        } catch (org.yaml.snakeyaml.error.YAMLException | NumberFormatException bad) { throw new InvalidInput("Invalid YAML configuration"); }
        Map<?,?> root = section(document,"source","migration","apply","report","verify","limits");
        if (root.containsKey("verify")) throw new InvalidInput(OFFLINE_ONLY);
        Object configuredLimits=root.get("limits");
        Map<?,?> bounds=section(configuredLimits,"threads","max-files","max-file-bytes","max-depth","max-parse-depth",
                "max-variants","statement-timeout-seconds");
        for (Map.Entry<?,?> entry:bounds.entrySet()) {
            if (!(entry.getValue() instanceof Integer)) throw new InvalidInput("Resource limits must be integers");
            int n=(Integer)entry.getValue();
            switch ((String)entry.getKey()) {
                case "threads": result.limits.threads(n); break;
                case "max-files": result.limits.maxFiles(n); break;
                case "max-file-bytes": result.limits.maxFileBytes(n); break;
                case "max-depth": result.limits.maxDepth(n); break;
                case "max-parse-depth": result.limits.maxParseDepth(n); break;
                case "max-variants": result.limits.maxVariants(n); break;
                case "statement-timeout-seconds": result.limits.statementTimeoutSeconds(n); break;
                default: throw new InvalidInput("Unknown resource limit");
            }
        }
        result.limits.build();
        Map<?,?> source = section(root.get("source"),"path","reference-roots","encoding","encodings","extensions","add-extensions","include","exclude","formats",
                "mapper-collection-bounds","mapper-database-ids","parameter-styles","mybatis-dtd","profiles");
        String dtd=string(source,"mybatis-dtd");
        if (dtd!=null && !"https".equals(dtd)) throw new InvalidInput("Expected https for source.mybatis-dtd");
        result.myBatisDtdHttps=dtd!=null;
        if (source.containsKey("mapper-collection-bounds")) result.readMapperBounds(source.get("mapper-collection-bounds"));
        if (source.containsKey("mapper-database-ids")) result.readMapperDatabaseIds(source.get("mapper-database-ids"));
        if (source.containsKey("profiles")) result.readSourceProfiles(source.get("profiles"));
        if (source.containsKey("path")) result.sources=paths(source.get("path"),false);
        if (source.containsKey("reference-roots")) result.referenceRoots=paths(source.get("reference-roots"),true);
        result.encoding = string(source,"encoding");
        if (source.containsKey("encodings")) {
            if (!(source.get("encodings") instanceof List)) throw new InvalidInput("source.encodings에는 glob과 encoding 목록을 지정하세요.");
            for (Object entry:(List<?>)source.get("encodings")) {
                Map<?,?> rule=section(entry,"glob","encoding");
                String glob=string(rule,"glob"), charset=string(rule,"encoding");
                if (glob==null || charset==null) throw new InvalidInput("source.encodings에는 glob과 encoding이 모두 필요합니다.");
                result.fileEncodings.add(new AbstractMap.SimpleImmutableEntry<>(glob,charset(charset)));
            }
        }
        result.extensions = strings(source,"extensions");
        result.addExtensions = strings(source,"add-extensions");
        result.include=strings(source,"include");
        result.exclude=strings(source,"exclude");
        Map<String,ParameterStyle> parameterStyles=parameterStyles(source.get("parameter-styles"));
        if (source.containsKey("formats")) {
            if (!(source.get("formats") instanceof List)) throw new InvalidInput("Expected a formats list");
            for (Object entry:(List<?>)source.get("formats")) {
                Map<?,?> format=section(entry,"format","glob","start-delimiter","end-delimiter","key-paths","parameter-style",
                        "include-delimiter","fragment-ids","line-comments");
                String glob=string(format,"glob"), kind=string(format,"format");
                SourceFormat definition;
                if ("sql".equals(kind)) definition=SourceFormat.sql(glob);
                else if ("json".equals(kind) || "yaml".equals(kind) || "properties".equals(kind) || "xml".equals(kind))
                    definition=SourceFormat.values(glob,kind,strings(format,"key-paths"));
                else if ("blocks".equals(kind) && string(format,"start-delimiter")!=null && string(format,"end-delimiter")!=null)
                    definition=SourceFormat.blocks(glob,string(format,"start-delimiter"),string(format,"end-delimiter"));
                else throw new InvalidInput("Unknown or incomplete source format");
                if (format.containsKey("include-delimiter") || format.containsKey("fragment-ids"))
                    definition=definition.withFragments(string(format,"include-delimiter"),strings(format,"fragment-ids"));
                if (format.containsKey("line-comments")) {
                    Map<String,String> comments=new LinkedHashMap<>();
                    mapping(format,"line-comments",comments);
                    definition=definition.withLineComments(comments);
                }
                String style=string(format,"parameter-style");
                if (style!=null) {
                    ParameterStyle parameters=parameterStyles.get(style);
                    if (parameters==null) throw new InvalidInput("CUSTOM_PARAMETER_STYLE_REQUIRED");
                    definition=definition.withParameterStyle(parameters);
                }
                result.sourceFormats.add(definition);
            }
        }
        Map<?,?> migration=section(root.get("migration"),"from","to","from-version","to-version","schema-source","schema-target",
                "from-recursion-limit","to-recursion-limit","preserve-result-contract","preserve-comments","preserve-format",
                "preserve-parameter-contract","preserve-identifier-case","java-sql-only-edits",
                "schema-mapping","table-mapping","column-mapping","from-statement-clock","to-statement-clock","transaction-scope",
                "from-text-width","to-text-width","from-gregorian-week-start","to-gregorian-week-start",
                "from-string-backslash","to-string-backslash","from-session","to-session","from-jdbc-product","to-jdbc-product");
        result.from=string(migration,"from");
        result.to=string(migration,"to");
        result.fromVersion=string(migration,"from-version");
        result.toVersion=string(migration,"to-version");
        result.fromJdbcProduct=string(migration,"from-jdbc-product");
        result.toJdbcProduct=string(migration,"to-jdbc-product");
        result.fromRecursionLimit=positive(migration,"from-recursion-limit");
        result.toRecursionLimit=positive(migration,"to-recursion-limit");
        result.fromStatementClock=confirmedClock(migration,"from-statement-clock");
        result.toStatementClock=confirmedClock(migration,"to-statement-clock");
        result.fromTextWidth=textWidth(migration,"from-text-width");
        result.toTextWidth=textWidth(migration,"to-text-width");
        result.fromWeekStart=weekStart(migration,"from-gregorian-week-start");
        result.toWeekStart=weekStart(migration,"to-gregorian-week-start");
        result.fromSession=session(migration,"from-session");
        result.toSession=session(migration,"to-session");
        result.fromBackslash=backslash(migration,"from-string-backslash");
        result.toBackslash=backslash(migration,"to-string-backslash");
        String transactionScope=string(migration,"transaction-scope");
        if (transactionScope!=null && !"script".equals(transactionScope))
            throw new InvalidInput("Expected script for transaction-scope");
        result.scriptTransactions=transactionScope!=null;
        if (migration.get("schema-source")!=null) result.sourceSchema=localPath(string(migration,"schema-source"));
        if (migration.get("schema-target")!=null) result.targetSchema=localPath(string(migration,"schema-target"));
        mapping(migration,"schema-mapping",result.schemaMappings);
        mapping(migration,"table-mapping",result.tableMappings);
        mapping(migration,"column-mapping",result.columnMappings);
        for (String key:Arrays.asList("preserve-result-contract","preserve-comments","preserve-format","preserve-parameter-contract",
                "preserve-identifier-case","java-sql-only-edits")) {
            if (migration.containsKey(key) && !Boolean.TRUE.equals(migration.get(key)))
                throw new InvalidInput("Preservation must be enabled");
        }
        Map<?,?> apply=section(root.get("apply"),"enabled","backup","allow-partial","allow-dirty");
        for (Object key:apply.keySet()) {
            if ("enabled".equals(key) && Boolean.TRUE.equals(apply.get(key))) {
                if (!explicitApply) throw new InvalidInput("apply.enabled를 false로 두거나 명시적 적용 명령을 사용하세요.");
            } else if (!Boolean.valueOf(key.equals("backup")).equals(apply.get(key)))
                throw new InvalidInput("백업은 필수입니다. 부분 적용과 기존 변경 허용은 적용 명령에서만 지정하세요.");
        }
        Map<?,?> report=section(root.get("report"),"directory","include-sql-text","formats");
        String directory=string(report,"directory");
        if (directory!=null) result.directory=localPath(directory);
        List<String> requested=strings(report,"formats");
        if (requested!=null) {
            if (requested.isEmpty() || !Arrays.asList("html","xlsx","json","csv").containsAll(requested))
                throw new InvalidInput("Report formats: html, xlsx, json, csv");
            result.formats=new LinkedHashSet<>(requested);
        }
        if (report.containsKey("include-sql-text") && !Boolean.FALSE.equals(report.get("include-sql-text")))
            throw new InvalidInput("Use explicit SQL text output option");
        return result;
    }

    /** The same inputs must produce the same request during discovery, replay and configuration checks. */
    void configure(MigrationRequest.Builder builder,String encoding,List<String> extensions,List<String> additional,
                   List<String> include,List<String> exclude) {
        this.encodings(builder,encoding!=null ? encoding : this.encoding);
        this.mapperInputs(builder);
        this.objectNames(builder);
        builder.statementClocks(this.fromStatementClock,this.toStatementClock);
        builder.textWidths(this.fromTextWidth,this.toTextWidth);
        builder.gregorianWeekStarts(this.fromWeekStart,this.toWeekStart);
        builder.sessionProfiles(this.fromSession,this.toSession);
        builder.jdbcProductNames(this.fromJdbcProduct,this.toJdbcProduct);
        builder.stringBackslashes(this.fromBackslash,this.toBackslash);
        builder.scriptTransactions(this.scriptTransactions);
        // Apply operations in layer order, exactly like requestBuilder(file)
        // followed by explicit Java builder calls. A replace clears prior adds.
        if (this.extensions!=null) builder.extensions(this.extensions);
        if (this.addExtensions!=null) builder.addExtensions(this.addExtensions);
        if (extensions!=null) builder.extensions(extensions);
        if (additional!=null) builder.addExtensions(additional);
        if (include!=null || this.include!=null) builder.include(include!=null?include:this.include);
        if (exclude!=null || this.exclude!=null) builder.exclude(exclude!=null?exclude:this.exclude);
        for (SourceFormat definition:this.sourceFormats) builder.format(definition);
        this.sourceProfiles.forEach(builder::sourceProfile);
    }

    void encodings(MigrationRequest.Builder builder,String global) {
        builder.encoding(charset(global));
        for (Map.Entry<String,Charset> entry:fileEncodings) builder.encoding(entry.getKey(),entry.getValue());
    }

    private void readSourceProfiles(Object profiles) {
        if (!(profiles instanceof List) || ((List<?>)profiles).size()>128)
            throw new InvalidInput("Expected source.profiles list");
        for (Object item:(List<?>)profiles) {
            Map<?,?> rule=section(item,"glob","root","from","from-version","schema","namespace","query-id",
                    "from-recursion-limit","from-statement-clock","from-text-width","from-gregorian-week-start","from-string-backslash","from-session",
                    "schema-mapping","table-mapping","column-mapping");
            String from=string(rule,"from"),glob=string(rule,"glob"),root=string(rule,"root"),schema=string(rule,"schema");
            String namespace=string(rule,"namespace"),queryId=string(rule,"query-id");
            if (from==null || glob==null)
                throw new InvalidInput("SOURCE_PROFILE_SELECTOR_REQUIRED");
            DialectProfile dialect=new DialectProfile(Dialect.parse(from),string(rule,"from-version"),positive(rule,"from-recursion-limit"),
                    confirmedClock(rule,"from-statement-clock"),textWidth(rule,"from-text-width"),weekStart(rule,"from-gregorian-week-start"),
                    backslash(rule,"from-string-backslash"),session(rule,"from-session"));
            SourceProfile profile=SourceProfile.files(glob,dialect);
            if (root!=null) profile=profile.inRoot(localPath(root));
            if (schema!=null) profile=profile.withSchema(localPath(schema));
            if (namespace!=null || queryId!=null) profile=profile.mapper(namespace,queryId);
            if (rule.containsKey("schema-mapping") || rule.containsKey("table-mapping") || rule.containsKey("column-mapping")) {
                Map<String,String> schemas=new LinkedHashMap<>(),tables=new LinkedHashMap<>(),columns=new LinkedHashMap<>();
                mapping(rule,"schema-mapping",schemas);
                mapping(rule,"table-mapping",tables);
                mapping(rule,"column-mapping",columns);
                profile=profile.withObjectMappings(schemas,tables,columns);
            }
            sourceProfiles.add(profile);
        }
    }

    void mapperInputs(MigrationRequest.Builder builder) {
        builder.myBatisDtdHttps(myBatisDtdHttps);
        mapperCollectionBounds.forEach((statement,collections)->collections.forEach((name,max)->
                builder.mapperCollectionBound(statement,name,max)));
        mapperDatabaseIds.forEach((statement,ids)->builder.mapperDatabaseIds(statement,ids.source,ids.target));
    }

    void objectNames(MigrationRequest.Builder builder) {
        schemaMappings.forEach(builder::schemaMapping);
        tableMappings.forEach(builder::tableMapping);
        columnMappings.forEach(builder::columnMapping);
    }

    private static boolean confirmedClock(Map<?,?> section,String key) {
        String value=string(section,key);
        if (value==null) return false;
        if (!"server".equals(value)) throw new InvalidInput("Expected server for "+key);
        return true;
    }

    private static TextWidth textWidth(Map<?,?> section,String key) {
        String value=string(section,key);
        if (value==null) return TextWidth.UNCONFIRMED;
        switch (value) {
            case "utf8-code-points": return TextWidth.UTF8_CODE_POINTS;
            case "utf8-bytes": return TextWidth.UTF8_BYTES;
            default: throw new InvalidInput("Expected utf8-code-points or utf8-bytes for "+key);
        }
    }

    private static DialectProfile.Backslash backslash(Map<?,?> section,String key) {
        String value=string(section,key);
        if (value==null) return DialectProfile.Backslash.UNKNOWN;
        try { return DialectProfile.Backslash.valueOf(value.toUpperCase(Locale.ROOT)); }
        catch (IllegalArgumentException invalid) { throw new InvalidInput("Expected unknown, literal or escape for "+key); }
    }

    private static java.time.DayOfWeek weekStart(Map<?,?> section,String key) {
        String value=string(section,key);
        if (value==null) return null;
        try { return java.time.DayOfWeek.valueOf(value.toUpperCase(Locale.ROOT)); }
        catch (IllegalArgumentException invalid) { throw new InvalidInput("Expected Monday through Sunday for "+key); }
    }

    private static Map<String,ParameterStyle> parameterStyles(Object rules) {
        if (rules==null) return Collections.emptyMap();
        if (!(rules instanceof Map)) throw new InvalidInput("Expected source parameter-styles mapping");
        Map<String,ParameterStyle> styles=new LinkedHashMap<>();
        for (Map.Entry<?,?> rule:((Map<?,?>)rules).entrySet()) {
            if (!(rule.getKey() instanceof String) || !((String)rule.getKey()).matches("[A-Za-z_][A-Za-z0-9_-]{0,63}"))
                throw new InvalidInput("CUSTOM_PARAMETER_STYLE_REQUIRED");
            Map<?,?> specification=section(rule.getValue(),"prefix","suffix","kind","escape","types");
            Map<String,String> declared=new LinkedHashMap<>();
            mapping(specification,"types",declared);
            Map<String,JDBCType> types=new LinkedHashMap<>();
            for (Map.Entry<String,String> slot:declared.entrySet()) {
                String spelling=slot.getValue();
                if (spelling.length()>64 || !spelling.matches("[A-Za-z_]+"))
                    throw new InvalidInput("CUSTOM_PARAMETER_TYPE_REQUIRED");
                try {
                    types.put(slot.getKey(),JDBCType.valueOf(spelling.toUpperCase(Locale.ROOT)));
                } catch (IllegalArgumentException unknownType) {
                    // Enum.valueOf includes the untrusted configuration value in its message.
                    throw new InvalidInput("CUSTOM_PARAMETER_TYPE_REQUIRED");
                }
            }
            styles.put((String)rule.getKey(),new ParameterStyle(string(specification,"prefix"),string(specification,"suffix"),
                    string(specification,"kind"),string(specification,"escape"),types));
        }
        return styles;
    }

    private static Map<String,String> session(Map<?,?> section,String key) {
        Map<String,String> settings=new TreeMap<>();
        mapping(section,key,settings);
        return settings;
    }

    private static void mapping(Map<?,?> section,String key,Map<String,String> target) {
        if (!section.containsKey(key)) return;
        Object value=section.get(key);
        if (!(value instanceof Map)) throw new InvalidInput("Expected object mapping in "+key);
        for (Map.Entry<?,?> item:((Map<?,?>)value).entrySet()) {
            if (!(item.getKey() instanceof String) || !(item.getValue() instanceof String))
                throw new InvalidInput("Expected source and target identifiers in "+key);
            target.put((String)item.getKey(),(String)item.getValue());
        }
    }

    private void readMapperDatabaseIds(Object value) {
        if (!(value instanceof Map)) throw new InvalidInput("Expected mapper-database-ids mapping");
        for (Map.Entry<?,?> statement:((Map<?,?>)value).entrySet()) {
            if (!(statement.getKey() instanceof String)) throw new InvalidInput("Expected a qualified MyBatis statement ID");
            Map<?,?> pair=section(statement.getValue(),"from","to");
            mapperDatabaseIds.put((String)statement.getKey(),new MapperXml.DatabaseIds(string(pair,"from"),string(pair,"to")));
        }
    }

    private void readMapperBounds(Object value) {
        if (!(value instanceof Map)) throw new InvalidInput("Expected mapper-collection-bounds mapping");
        for (Map.Entry<?,?> statement:((Map<?,?>)value).entrySet()) {
            if (!(statement.getKey() instanceof String) || !(statement.getValue() instanceof Map))
                throw new InvalidInput("Expected mapper statement and collections");
            Map<String,Integer> bounds=new TreeMap<>();
            for (Map.Entry<?,?> item:((Map<?,?>)statement.getValue()).entrySet()) {
                if (!(item.getKey() instanceof String) || !(item.getValue() instanceof Integer) || (Integer)item.getValue()<0)
                    throw new InvalidInput("Expected collection name and nonnegative bound");
                bounds.put((String)item.getKey(),(Integer)item.getValue());
            }
            mapperCollectionBounds.put((String)statement.getKey(),bounds);
        }
    }

    private static Charset charset(String name) {
        if (name==null || name.equalsIgnoreCase("auto")) return null;
        try { return io.utililabs.jsm.source.SourceDocument.encoding(name); }
        catch (IllegalArgumentException ex) {
            throw new InvalidInput("INPUT_CHARSET_INVALID");
        }
    }

    private static Map<?,?> section(Object value,String... keys) {
        if (value==null) return Collections.emptyMap();
        if (!(value instanceof Map)) throw new InvalidInput("Expected a YAML mapping");
        Map<?,?> map=(Map<?,?>)value;
        List<String> allowed=Arrays.asList(keys);
        if (!allowed.containsAll(map.keySet())) {
            for (Object key:map.keySet()) if (key instanceof String && !allowed.contains(key) &&
                    removedDatabaseKey((String)key)) throw new InvalidInput(OFFLINE_ONLY);
            throw new InvalidInput("Unknown or unimplemented YAML key");
        }
        return map;
    }
    private static String string(Map<?,?> section,String key) {
        if (!section.containsKey(key)) return null;
        Object v=section.get(key);
        if (!(v instanceof String) || ((String)v).trim().isEmpty()) throw new InvalidInput("Expected a nonempty string");
        return (String)v;
    }

    private static Integer positive(Map<?,?> section,String key) {
        if (!section.containsKey(key)) return null;
        Object value=section.get(key);
        if (!(value instanceof Integer) || (Integer)value<1) throw new InvalidInput(key+"에는 양의 정수를 지정하세요.");
        return (Integer)value;
    }
    static List<Path> paths(Object input,boolean allowEmpty) {
        List<?> items=input instanceof List?(List<?>)input:Collections.singletonList(input);
        if (!allowEmpty && items.isEmpty()) throw new InvalidInput("작업 경로를 하나 이상 지정하세요.");
        List<Path> result=new ArrayList<>();
        for (Object item:items) {
            if (!(item instanceof String) || ((String)item).trim().isEmpty())
                throw new InvalidInput("각 경로에 비어 있지 않은 문자열을 지정하세요.");
            // SourceScope rejects non-local roots individually before any
            // filesystem access. Do not discard independent local work here.
            result.add(parsedPath((String)item));
        }
        return result;
    }
    private static List<String> strings(Map<?,?> section,String key) {
        if (!section.containsKey(key)) return null;
        Object v=section.get(key);
        if (!(v instanceof List)) throw new InvalidInput("Expected an extension list");
        List<String> values=new ArrayList<>();
        for (Object item:(List<?>)v) {
            if (!(item instanceof String)) throw new InvalidInput("Expected an extension");
            values.add((String)item);
        }
        return values;
    }
}
