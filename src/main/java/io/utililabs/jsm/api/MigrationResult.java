package io.utililabs.jsm.api;

import io.utililabs.jsm.internal.InputSnapshot;
import java.util.*;
import io.utililabs.jsm.sql.SqlPlan.NativeCheck;
import io.utililabs.jsm.sql.SqlPlan.Feature;
import io.utililabs.jsm.sql.DialectProfile;
import io.utililabs.jsm.sql.Rule;
import io.utililabs.jsm.source.TextEdit;
import io.utililabs.jsm.source.FileInput;
import io.utililabs.jsm.source.Span;
import io.utililabs.jsm.source.SourceDocument;
import io.utililabs.jsm.source.SourceScope;
import io.utililabs.jsm.sql.TemporalFormat.YearBasis;
import io.utililabs.jsm.extract.MapperSymbol.ValueType;
import java.nio.charset.StandardCharsets;

/** Immutable analysis outcome with separate plan, diagnostic, dependency and coverage views. */
public final class MigrationResult {
    /** A call or inclusion edge with its resolution evidence. */
    public static final class Reference {
        /** Caller identity, edge kind, referenced location and resolution state. */
        public final String path,queryId,kind,targetPath,targetId,status;
        /** Caller coordinates and number of matching declarations. */
        public final int line,column,candidates;
        /** Binding evidence associated with this reference. */
        public final List<ParameterFlow> parameterFlows;
        Reference(String path,String id,String kind,int[] at,int candidates,String targetPath,String targetId,List<ParameterFlow> flows) {
            this.path=path; queryId=id; this.kind=kind; line=at[0]; column=at[1];
            this.candidates=candidates; this.targetPath=targetPath; this.targetId=targetId;
            parameterFlows=InputSnapshot.freeze(flows);
            status=candidates>1?"AMBIGUOUS":targetPath.isEmpty()?"UNRESOLVED":"DECLARATION_MATCH";
        }
    }
    /** Trace from a producing expression to its binding site. */
    public static final class ParameterFlow {
        /** Source coordinates of the producer and the binding call. */
        public final int producerLine,producerColumn,bindLine,bindColumn;
        /** Physical marker location, which may differ from the consuming mapper. */
        public final String bindPath;
        /** Evaluation steps recorded for the parameter. */
        public final String steps;
        /** Observed and expected year patterns and types, plus any review reason. */
        public final String producerYear,expectedYear,producerType,expectedType,reviewCode;
        ParameterFlow(int[] producer,String bindPath,int[] bind,String steps,YearBasis actual,YearBasis expected,ValueType supplied,ValueType required) {
            this.bindPath=bindPath;
            producerLine=producer[0]; producerColumn=producer[1]; bindLine=bind[0]; bindColumn=bind[1];
            this.steps=steps;
            producerYear=actual.name();
            expectedYear=expected.name();
            producerType=supplied.name(); expectedType=required.name();
            reviewCode=supplied.conflicts(required)?"BIND_HANDLER_TYPE_CONFLICT":
                    actual!=YearBasis.UNKNOWN && expected!=YearBasis.UNKNOWN && actual!=expected?"FORMAT_YEAR_BASIS_REVIEW":"";
        }
    }
    /** A minimal edit described by original coordinates and hashes. */
    public static final class Change {
        /** Half-open range in UTF-16 code units. */
        public final int start, end;
        /** Half-open range in bytes of the original encoded input. */
        public final int byteStart, byteEnd;
        /** Start and end positions for editor display. */
        public final int startLine, startColumn, endLine, endColumn;
        /** Applied rule identifier and content hashes on each side of the change. */
        public final String rule, beforeHash, afterHash;
        /** Source and target contract evidence associated with the rule. */
        public final String sourceContract,targetContract;
        Change(TextEdit edit,Span bytes) { this(edit,bytes,null); }
        Change(TextEdit edit,Span bytes,SourceDocument document) {
            start=edit.range.start; end=edit.range.end; rule=edit.rule;
            sourceContract=edit.sourceContract; targetContract=edit.targetContract;
            byteStart=bytes.start; byteEnd=bytes.end;
            int[] first=document==null?null:document.location(start);
            int[] last=document==null?null:start==end?first:document.location(end);
            startLine=first==null?0:first[0];
            startColumn=first==null?0:first[1];
            endLine=last==null?0:last[0];
            endColumn=last==null?0:last[1];
            beforeHash=FileInput.hash(edit.original.getBytes(StandardCharsets.UTF_8));
            afterHash=FileInput.hash(edit.replacement.getBytes(StandardCharsets.UTF_8));
        }

        boolean matchesCoordinates(SourceDocument document,Span bytes) {
            if (bytes.start!=byteStart || bytes.end!=byteEnd) return false;
            int[] first=document.location(start),last=start==end?first:document.location(end);
            return startLine==first[0] && startColumn==first[1] && endLine==last[0] && endColumn==last[1];
        }

        boolean matches(TextEdit edit) {
            return edit!=null && edit.range!=null && start==edit.range.start && end==edit.range.end &&
                    Objects.equals(rule,edit.rule) && Objects.equals(sourceContract,edit.sourceContract) &&
                    Objects.equals(targetContract,edit.targetContract) && edit.original!=null && edit.replacement!=null &&
                    FileInput.hash(edit.original.getBytes(StandardCharsets.UTF_8)).equals(beforeHash) &&
                    FileInput.hash(edit.replacement.getBytes(StandardCharsets.UTF_8)).equals(afterHash);
        }
    }
    /** Planned outcome for an input unit. */
    public static final class Entry {
        /** Source identity, query ID and plan status. */
        public final String path, queryId, status;
        /** Number of planned edits. */
        public final int changes;
        /** Input digest used to detect stale plans. */
        public final String sha256;
        /** Edit locations and contract evidence in the source. */
        public final List<Change> ranges;
        final transient List<TextEdit> verifiedEdits;
        final transient String sharedGroup;
        final transient boolean sharedDefinition;
        // Live inventory is outside the persisted patch contract.
        /** SQL unit count, mapper and Java path counts, and original source position. */
        public final transient int sqlUnits,mapperPaths,javaPaths,sourceOffset;
        final transient int mapperRoots;
        final transient int sourceLine,sourceColumn;
        final transient boolean referenceInput,scriptUnit;
        final transient Set<Feature> features;
        final transient Set<String> sqlShapes;
        final transient Set<String> rules;
        static Set<String> ruleIds(List<TextEdit> edits) {
            if (edits.isEmpty()) return Collections.emptySet();
            String first=edits.get(0).rule;
            Set<String> ids=null;
            for (TextEdit edit:edits) {
                if (ids==null) {
                    if (Objects.equals(first,edit.rule)) continue;
                    ids=new LinkedHashSet<>();
                    ids.add(first);
                }
                ids.add(edit.rule);
            }
            if (ids==null) return Collections.singleton(first);
            return Collections.unmodifiableSet(ids);
        }
        /**
         * Count execution paths beyond the first path of each migration statement.
         * @return additional Java and mapper paths without duplicate branch roots
         */
        public int extraPaths() {
            if (migrationSqlUnits()==0) return 0;
            // Each selectKey owns a first path. A nested mapper also owns
            // a first path already represented by its enclosing Java branch.
            return Math.max(0,mapperPaths-Math.max(sqlUnits,mapperRoots))+Math.max(0,javaPaths-1);
        }

        int migrationSqlUnits() {
            return sqlUnits>0 && !sharedDefinition && !outsideMigration()?sqlUnits:0;
        }
        boolean outsideMigration() {
            return referenceInput || status.equals("REFERENCE_ONLY") || status.equals("REFERENCE_USAGE") ||
                    status.equals("ALREADY_TARGET");
        }
        boolean failed() { return status.equals("FAILED") || status.equals("INVALID_INPUT"); }

        Entry withoutEdits(String state) {
            // Ownership and dependency decisions can withdraw edits, but
            // never downgrade a worker failure or invalid input.
            if (failed()) state=status;
            if (changes==0 && state.equals(status)) return this;
            return new Entry(path,queryId,state,Collections.emptyList(),Collections.emptyList(),sha256,false,
                    sharedGroup,sharedDefinition,sqlUnits,mapperPaths,javaPaths,referenceInput,features,rules,sourceOffset,sqlShapes,null,new int[]{sourceLine,sourceColumn},scriptUnit,mapperRoots);
        }
        Entry(String path,String id,String status,String hash) {
            this(path,id,status,Collections.emptyList(),Collections.emptyList(),hash);
        }
        Entry(String path,String id,String status,List<TextEdit> edits,List<Span> bytes,String hash) {
            this(path,id,status,edits,bytes,hash,false);
        }
        Entry(String path,String id,String status,List<TextEdit> edits,List<Span> bytes,String hash,boolean retainPayload) {
            this(path,id,status,edits,bytes,hash,retainPayload,"",false);
        }
        Entry(String path,String id,String status,List<TextEdit> edits,List<Span> bytes,String hash,boolean retainPayload,
              String sharedGroup,boolean sharedDefinition) {
            this(path,id,status,edits,bytes,hash,retainPayload,sharedGroup,sharedDefinition,
                    sharedDefinition || id.isEmpty()?0:1,0,0,false,Collections.emptySet(),ruleIds(edits));
        }
        Entry(String path,String id,String status,List<TextEdit> edits,List<Span> bytes,String hash,boolean retainPayload,
              String sharedGroup,boolean sharedDefinition,int sqlUnits,int mapperPaths,int javaPaths,boolean referenceInput,
              Set<Feature> features,Set<String> rules) {
            this(path,id,status,edits,bytes,hash,retainPayload,sharedGroup,sharedDefinition,sqlUnits,mapperPaths,
                    javaPaths,referenceInput,features,rules,-1,Collections.emptySet(),null);
        }
        Entry(String path,String id,String status,List<TextEdit> edits,List<Span> bytes,String hash,boolean retainPayload,
              String sharedGroup,boolean sharedDefinition,int sqlUnits,int mapperPaths,int javaPaths,boolean referenceInput,
              Set<Feature> features,Set<String> rules,int offset,Set<String> shapes,SourceDocument document) {
            this(path,id,status,edits,bytes,hash,retainPayload,sharedGroup,sharedDefinition,sqlUnits,mapperPaths,
                    javaPaths,referenceInput,features,rules,offset,shapes,document,
                    document==null || offset<0?null:document.location(offset),false,0);
        }
        Entry(String path,String id,String status,List<TextEdit> edits,List<Span> bytes,String hash,boolean retainPayload,
              String sharedGroup,boolean sharedDefinition,int sqlUnits,int mapperPaths,int javaPaths,boolean referenceInput,
              Set<Feature> features,Set<String> rules,int offset,Set<String> shapes,SourceDocument document,int[] location,boolean scriptUnit,int mapperRoots) {
            this.mapperRoots=mapperRoots;
            this.scriptUnit=scriptUnit;
            sourceLine=location==null?0:location[0];
            sourceColumn=location==null?0:location[1];
            sqlShapes=shapes;
            sourceOffset=offset;
            this.features=features;
            this.rules=rules;
            this.javaPaths=javaPaths;
            this.sqlUnits=sqlUnits;
            this.mapperPaths=mapperPaths;
            this.referenceInput=referenceInput;
            this.sharedGroup=sharedGroup;
            this.sharedDefinition=sharedDefinition;
            this.path=path; this.queryId=id; this.status=status; this.changes=edits.size(); this.sha256=hash;
            verifiedEdits=retainPayload?InputSnapshot.freeze(edits):Collections.emptyList();
            if (changes==0) ranges=Collections.emptyList();
            else if (changes==1) ranges=Collections.singletonList(new Change(edits.get(0),bytes.get(0),document));
            else {
                List<Change> items=new ArrayList<>(changes);
                for (int i=0;i<changes;i++) items.add(new Change(edits.get(i),bytes.get(i),document));
                ranges=Collections.unmodifiableList(items);
            }
        }
    }
    private static final class CoverageCounts {
        long items,definitions,references,ready,unchanged,review,failed,mapperPaths,javaPaths,extraPaths,independentReady;
        static long independent(Assessment item) {
            return item.sharedDefinition || item.reference || item.dependencyBlocked ||
                    !"READY_STATIC".equals(item.status)?0:Math.max(0,item.sqlUnits);
        }
        int unresolved;
        long identified() { return ready+unchanged+review+failed; }

        void include(boolean shared,boolean reference,int units,String status,int mapper,int java,int additional) {
            items++;
            if (shared) { definitions++; return; }
            if (units<0) { unresolved++; return; }
            if (reference) { references+=units; return; }
            if (units==0) return;
            mapperPaths+=mapper;
            javaPaths+=java;
            extraPaths+=additional;
            switch (status) {
                case "READY_STATIC": ready+=units; break;
                case "UNCHANGED": unchanged+=units; break;
                case "FAILED": case "INVALID_INPUT": failed+=units; break;
                default: review+=units;
            }
        }
    }

    /** Statement-weighted static coverage. References and template paths never inflate the denominator. */
    public static final class SqlCoverage {
        /** Statement outcomes, references and execution path counts. */
        public final long identified,ready,unchanged,review,failed,references,mapperPaths,javaPaths,extraPaths;
        /** Excluded files and units lacking a resolved outcome. */
        public final int excludedFiles,unresolvedUnits;
        /** Whether the coverage denominator is complete. */
        public final boolean complete;
        /** Conversion and static verification percentages for the identified scope. */
        public final double conversionPercent,staticVerificationPercent;

        SqlCoverage(List<Entry> entries,MigrationProgress progress) {
            CoverageCounts counts=new CoverageCounts();
            int excluded=0;
            for (Entry item:entries) {
                if (item.status.equals("EXCLUDED_BINARY")) { excluded++; continue; }
                counts.include(item.sharedDefinition,item.outsideMigration(),item.sqlUnits,item.status,item.mapperPaths,item.javaPaths,item.extraPaths());
            }
            identified=counts.identified();
            references=counts.references;
            mapperPaths=counts.mapperPaths;
            javaPaths=counts.javaPaths;
            extraPaths=counts.extraPaths;
            ready=counts.ready;
            unchanged=counts.unchanged;
            review=counts.review;
            failed=counts.failed;
            excludedFiles=excluded;
            unresolvedUnits=counts.unresolved;
            complete=unresolvedUnits==0 && progress!=null && progress.totalSql>=0 && identified+references==progress.totalSql;
            conversionPercent=complete && identified>0?100.0*ready/identified:-1;
            staticVerificationPercent=complete && identified>0?100.0*(ready+unchanged)/identified:-1;
        }
    }
    /** Coverage measured separately from file progress. */
    public final SqlCoverage sqlCoverage;
    private final List<Entry> plan;
    private final List<Diagnostic> diagnostics;
    private final transient String sql;
    /** Digest of effective configuration used in replay. */
    public final String configurationHash;
    private final transient DialectProfile fromProfile,toProfile;
    private final transient Limits limits;
    private final transient boolean analysis;
    private final transient String outputDirectory;
    final transient String runId=UUID.randomUUID().toString();

    /** Replay and diagnostic fields shared by CLI reports and API plan serialization.
     * The document excludes SQL text, credentials, request callbacks and patch payloads.
     * @param plan true for a stored conversion plan, false for an analysis report
     * @return a new read-only document for this run
     * @throws IllegalStateException for a plan requested from analysis or direct SQL
     */
    public Map<String,Object> reportFields(boolean plan) {
        if (plan && (analysis || getSources().isEmpty())) throw new IllegalStateException("FILE_CONVERSION_PLAN_REQUIRED");
        Map<String,Object> fields=new LinkedHashMap<>();
        fields.put("version",PlanVerifier.version());
        fields.put("schemaVersion",schemaVersion());
        fields.put("from",fromProfile.dialect.id());
        fields.put("to",toProfile.dialect.id());
        fields.put("fromVersion",fromProfile.version);
        fields.put("toVersion",toProfile.version);
        if (fromProfile.recursionLimit!=null) fields.put("fromRecursionLimit",fromProfile.recursionLimit);
        if (toProfile.recursionLimit!=null) fields.put("toRecursionLimit",toProfile.recursionLimit);
        fields.put("configurationHash",configurationHash);
        fields.put("runId",runId);
        if (outputDirectory!=null) fields.put("output",outputDirectory);
        fields.put("ruleVersion",ruleVersion());
        fields.put("limits",limits);
        fields.put("verification","NOT_REQUESTED");
        fields.put("application","NOT_APPLIED");
        fields.put("entries",getPlan());
        List<Map<String,Object>> rules=getRuleEvidence();
        if (!rules.isEmpty()) fields.put("rules",rules);
        fields.put("diagnostics",getDiagnostics());
        fields.put("diagnosticGroups",diagnosticGroups());
        if (plan) {
            fields.put("sqlCoverage",sqlCoverage);
            fields.put("statementFeatures",statementFeatures());
        }
        fields.put("nativeChecks",getNativeChecks());
        fields.put("remediations",getRemediations());
        if (!getSources().isEmpty()) {
            fields.put("fileTypes",getFileTypes());
            if (!fileModules.isEmpty()) fields.put("fileModules",fileModules);
            if (!sourceProfiles.isEmpty()) fields.put("sourceProfiles",sourceProfiles);
            if (!statementSourceProfiles.isEmpty()) fields.put("statementSourceProfiles",statementSourceProfiles);
            fields.put("references",getReferences());
            fields.put("roots",getRoots());
            if (hasMultipleRoots()) {
                fields.put("sources",getSources());
                fields.put("referenceRoots",getReferenceRoots());
            } else if (plan) fields.put("source",getSources().get(0));
        }
        if (plan) fields.put("kind","jsm-plan");
        return Collections.unmodifiableMap(fields);
    }

    Map<String,List<Integer>> diagnosticGroups() {
        Map<String,List<Integer>> groups=new TreeMap<>();
        for (int i=0;i<diagnostics.size();i++)
            groups.computeIfAbsent(diagnostics.get(i).group,k->new ArrayList<>()).add(i);
        groups.replaceAll((key,indices)->Collections.unmodifiableList(indices));
        return Collections.unmodifiableMap(groups);
    }

    // Keep the statement boundary even if the aggregate rule catalog happens
    // to contain the same set of features after a change in another statement.
    List<Set<Feature>> statementFeatures() {
        return new AbstractList<Set<Feature>>() {
            @Override public Set<Feature> get(int index) { return plan.get(index).features; }
            @Override public int size() { return plan.size(); }
        };
    }

    /** Stream a replayable UTF-8 plan without reopening the inputs or executing SQL.
     * @param output caller-owned destination, flushed but never closed
     * @throws java.io.IOException on output failure. Discard any partial document.
     * @throws IllegalStateException if this is not a file conversion
     */
    public void writePlan(java.io.OutputStream output) throws java.io.IOException {
        MigrationRequest.required(output,"PLAN_OUTPUT_REQUIRED");
        PlanVerifier.writeReplay(reportFields(true),output);
    }

    /**
     * Identify the rule set used for plan comparisons.
     * @return rule set version
     */
    public static String ruleVersion() {
        String version=Jsm.class.getPackage().getImplementationVersion();
        return (version==null?"development":version)+"/"+io.utililabs.jsm.sql.Rule.catalogVersion();
    }
    final transient SourceScope scope;
    /** Progress snapshot associated with the result. */
    public final MigrationProgress progress;
    private final List<Reference> references;
    final transient Map<String,java.nio.file.attribute.BasicFileAttributes> observedIdentity;
    final transient Map<java.nio.file.Path,WriteSet.Directory> directories;
    final transient MigrationRequest preparedFor;
    final transient boolean payloadLimitExceeded;
    final transient Map<java.nio.file.Path,String> schemaHashes;
    final transient Map<java.nio.file.Path,WriteSet.SchemaIdentity> schemaIdentities;
    private final transient java.time.Instant schemaDeadline;

    static boolean expired(java.time.Instant deadline) {
        return deadline==null || !java.time.Instant.MAX.equals(deadline) && !java.time.Instant.now().isBefore(deadline);
    }

    void requireCurrentSchema() throws java.io.IOException {
        if (expired(schemaDeadline)) throw new java.io.IOException("SCHEMA_SNAPSHOT_EXPIRED");
    }
    private final transient Map<String,io.utililabs.jsm.sql.DialectProfile> effectiveProfiles;
    private final Map<String,String> sourceProfiles;
    private final Map<String,Map<String,String>> statementSourceProfiles;
    private final Map<String,String> fileModules;
    /**
     * Explicit module membership keyed by the same physical plan paths as fileTypes.
     * @return module identities grouped by source file
     */
    public Map<String,String> getFileModules() { return fileModules; }
    /**
     * Inspect calls and shared SQL dependencies.
     * @return resolved and unresolved reference evidence
     */
    public List<Reference> getReferences() { return references; }

    /**
     * Cross-boundary edges only. Keys are the same immutable instances returned by getReferences().
     * @return impact classifications for resolved references
     */
    public Map<Reference,String> getReferenceImpacts() {
        if (references.isEmpty() || scope.references.isEmpty()) return Collections.emptyMap();
        Set<String> readOnly=new HashSet<>();
        for (SourceScope.Root root:scope.roots) if (root.reference) readOnly.add(root.id);
        Map<List<String>,List<List<String>>> callers=new HashMap<>(),includes=new HashMap<>();
        for (Reference link:references) if (link.candidates==1 && !link.targetPath.isEmpty()) {
            List<String> from=Arrays.asList(link.path,link.queryId);
            List<String> to=Arrays.asList(link.targetPath,link.targetId);
            callers.computeIfAbsent(to,k->new ArrayList<>()).add(from);
            if ("INCLUDE".equals(link.kind)) includes.computeIfAbsent(from,k->new ArrayList<>()).add(to);
        }
        Set<List<String>> affected=new HashSet<>();
        for (Entry entry:plan) if ("READY_STATIC".equals(entry.status) && entry.changes>0)
            affected.add(Arrays.asList(entry.path,entry.queryId));
        reachable(affected,callers);
        // Include dependencies of impacted statements can cross several work
        // files. Their other callers do not inherit the original change.
        Set<List<String>> used=new HashSet<>(affected);
        reachable(used,includes);
        Map<Reference,String> result=new LinkedHashMap<>();
        for (Reference link:references) {
            if (link.candidates!=1 || link.targetPath.isEmpty()) continue;
            boolean caller=readOnly.contains(scope.rootId(link.path)),target=readOnly.contains(scope.rootId(link.targetPath));
            if (caller==target) continue;
            if (caller) result.put(link,affected.contains(Arrays.asList(link.targetPath,link.targetId))?
                    "REFERENCE_CALLER_AFFECTED":"REFERENCE_CALLER");
            else result.put(link,used.contains(Arrays.asList(link.path,link.queryId))?
                    "REFERENCE_TARGET_USED_BY_CHANGE":"REFERENCE_TARGET");
        }
        return Collections.unmodifiableMap(result);
    }

    private static void reachable(Set<List<String>> seen,Map<List<String>,List<List<String>>> edges) {
        Deque<List<String>> pending=new ArrayDeque<>(seen);
        while (!pending.isEmpty()) {
            for (List<String> next:edges.getOrDefault(pending.removeFirst(),Collections.emptyList()))
                if (seen.add(next)) pending.addLast(next);
        }
    }

    private final String source,destination;
    private final transient String defaultContext,targetContext;
    private final transient Map<String,Map<String,String>> statementContexts=new HashMap<>();
    private static final String UNRESOLVED_PROFILE="UNRESOLVED";
    private final Map<String,String> fileTypes;
    /**
     * Inspect container detection.
     * @return detected type by input identity
     */
    public Map<String,String> getFileTypes() { return fileTypes; }
    /**
     * Inspect the resolved file defaults.
     * @return source profiles keyed by file
     */
    public Map<String,String> getSourceProfiles() { return sourceProfiles; }
    /**
     * Inspect statement-specific overrides.
     * @return statement profiles grouped by file
     */
    public Map<String,Map<String,String>> getStatementSourceProfiles() { return statementSourceProfiles; }
    io.utililabs.jsm.sql.DialectProfile sourceProfile(String path,io.utililabs.jsm.sql.DialectProfile fallback) {
        return effectiveProfiles.getOrDefault(path,fallback);
    }
    /**
     * Look up the work and reference locations.
     * @return root identity to location mapping
     */
    public Map<String,String> getRoots() { return scope.locations(); }
    /**
     * Inspect the selected work scope.
     * @return work locations
     */
    public List<String> getSources() { return scope.sources; }
    /**
     * Inspect the read-only scope.
     * @return reference locations
     */
    public List<String> getReferenceRoots() { return scope.references; }
    /**
     * Check whether output paths need root disambiguation.
     * @return true for a multi-root scope
     */
    public boolean hasMultipleRoots() { return scope.multiple; }
    int schemaVersion() { return hasMultipleRoots()?2:1; }
    private final transient Map<String,List<Map<String,Object>>> ruleDirections;

    /**
     * Catalog entries for planned edits, in catalog order. A direction is not execution evidence.
     * @return rule metadata for the analyzed plans
     */
    public List<Map<String,Object>> getRuleEvidence() {
        List<Map<String,Object>> evidence=new ArrayList<>();
        for (Rule rule:Rule.values()) {
            List<Map<String,Object>> edges=ruleDirections.get(rule.id);
            if (edges==null) continue;
            Map<String,Object> description=new LinkedHashMap<>(rule.explainEvidence());
            description.put("plannedDirections",edges);
            evidence.add(Collections.unmodifiableMap(description));
        }
        return Collections.unmodifiableList(evidence);
    }

    private final transient List<NativeCheck> nativeChecks;
    /**
     * Join to assessments by source context, target context and feature.
     * @return dialect-specific checks and their outcomes
     */
    public List<NativeCheck> getNativeChecks() { return nativeChecks; }

    private static final class RuleUse {
        final DialectProfile origin;
        final Set<Feature> features=EnumSet.noneOf(Feature.class);
        RuleUse(DialectProfile origin) { this.origin=origin; }
    }

    private Map<String,List<Map<String,Object>>> collectDirections(DialectProfile from,DialectProfile to,
            Map<String,Map<String,DialectProfile>> statements,List<NativeCheck> observed) {
        Map<String,RuleUse> contexts=new TreeMap<>();
        Map<String,Map<String,RuleUse>> edges=new TreeMap<>();
        for (Entry item:plan) {
            if (item.ranges.isEmpty() && item.features.isEmpty() || unresolvedProfile(item.path,item.queryId)) continue;
            DialectProfile origin=statements.getOrDefault(item.path,Collections.emptyMap())
                    .getOrDefault(item.queryId,sourceProfile(item.path,from));
            String label=origin.contextId();
            if (!item.features.isEmpty())
                contexts.computeIfAbsent(label,key->new RuleUse(origin)).features.addAll(item.features);
            for (Change change:item.ranges) {
                RuleUse use=edges.computeIfAbsent(change.rule,key->new TreeMap<>())
                        .computeIfAbsent(label,key->new RuleUse(origin));
                use.features.addAll(item.features);
            }
        }
        for (RuleUse use:contexts.values())
            for (Feature feature:use.features) feature.nativeCheck(use.origin,to).ifPresent(observed::add);
        Map<String,List<Map<String,Object>>> result=new TreeMap<>();
        for (Rule rule:Rule.values()) {
            Map<String,RuleUse> sources=edges.get(rule.id);
            if (sources==null) continue;
            List<Map<String,Object>> checks=new ArrayList<>();
            for (RuleUse use:sources.values()) checks.add(rule.directionEvidence(use.origin,to,use.features));
            result.put(rule.id,Collections.unmodifiableList(checks));
        }
        return Collections.unmodifiableMap(result);
    }

    private final transient Map<String,String> fileComponents;
    private final transient Map<List<String>,List<List<String>>> fragmentPeers;

    MigrationResult(List<Entry> plan,List<Diagnostic> diagnostics,String sql,String configurationHash,SourceScope scope,
                    Map<String,String> fileTypes,MigrationProgress progress,List<Reference> references,Map<String,String> fileComponents,
                    Map<List<String>,List<List<String>>> fragmentPeers,
                    Map<String,java.nio.file.attribute.BasicFileAttributes> observedIdentity,Map<java.nio.file.Path,WriteSet.Directory> directories,MigrationRequest preparedFor,boolean payloadLimitExceeded,
                    Map<java.nio.file.Path,String> schemaHashes,Map<java.nio.file.Path,WriteSet.SchemaIdentity> schemaIdentities,
                    java.time.Instant schemaDeadline,Map<String,io.utililabs.jsm.sql.DialectProfile> profiles,
                    Map<String,Map<String,io.utililabs.jsm.sql.DialectProfile>> statementProfiles,Map<String,String> modules,
                    DialectProfile from,DialectProfile to,Limits limits,boolean analysis,java.nio.file.Path output) {
        outputDirectory=output==null?null:output.toString();
        this.fromProfile=from;
        this.toProfile=to;
        this.limits=limits;
        this.analysis=analysis;
        defaultContext=from.contextId();
        targetContext=to.contextId();
        this.source=from.dialect.id()+"@"+from.version;
        this.destination=to.dialect.id()+"@"+to.version;
        this.fileComponents=fileComponents;
        this.fragmentPeers=fragmentPeers;
        this.references=Collections.unmodifiableList(new ArrayList<>(references));
        this.progress=progress;
        this.observedIdentity=Collections.unmodifiableMap(new HashMap<>(observedIdentity));
        this.directories=Collections.unmodifiableMap(new LinkedHashMap<>(directories));
        this.preparedFor=preparedFor;
        this.payloadLimitExceeded=payloadLimitExceeded;
        this.schemaDeadline=schemaDeadline;
        this.schemaHashes=Collections.unmodifiableMap(new LinkedHashMap<>(schemaHashes));
        this.schemaIdentities=Collections.unmodifiableMap(new LinkedHashMap<>(schemaIdentities));
        effectiveProfiles=Collections.unmodifiableMap(new TreeMap<>(profiles));
        sourceProfiles=profileNames(profiles);
        fileModules=Collections.unmodifiableMap(new TreeMap<>(modules));
        Map<String,Map<String,String>> statements=new TreeMap<>();
        statementProfiles.forEach((path,byId)->{
            statements.put(path,profileNames(byId));
            String fallback=sourceProfile(path,from).contextId();
            byId.forEach((id,profile)->{
                if (!fallback.equals(profile.contextId()))
                    statementContexts.computeIfAbsent(path,k->new HashMap<>()).put(id,profile.contextId());
            });
        });
        // A tied selector cannot inherit the file/default dialect in an
        // assessment or in the native operation evidence for this SQL.
        for (Diagnostic problem:diagnostics) if ("SOURCE_PROFILE_CONFLICT".equals(problem.code))
            statementContexts.computeIfAbsent(problem.path,k->new HashMap<>()).put(problem.queryId,UNRESOLVED_PROFILE);
        statementSourceProfiles=Collections.unmodifiableMap(statements);
        this.scope=scope;
        this.fileTypes=Collections.unmodifiableMap(new TreeMap<>(fileTypes));
        this.plan=Collections.unmodifiableList(new ArrayList<>(plan));
        List<NativeCheck> checks=new ArrayList<>();
        ruleDirections=collectDirections(from,to,statementProfiles,checks);
        nativeChecks=Collections.unmodifiableList(checks);
        sqlCoverage=new SqlCoverage(this.plan,progress);
        this.diagnostics=Collections.unmodifiableList(new ArrayList<>(diagnostics));
        this.sql=sql;
        this.configurationHash=configurationHash;
    }
    private static Map<String,String> profileNames(Map<String,io.utililabs.jsm.sql.DialectProfile> profiles) {
        Map<String,String> names=new TreeMap<>();
        profiles.forEach((key,profile)->names.put(key,profile.dialect.id()+"@"+profile.version));
        return Collections.unmodifiableMap(names);
    }
    // One assessment pass has a single target profile. Reuse only immutable
    // projections and bound the number of distinct feature/reason combinations.
    /** Static observations for external plan comparison, never measured costs. */
    public enum ExecutionPlanCheck {
        /** Predicate and index access. */
        PREDICATE_ACCESS,
        /** Check access through expressions on source columns, including join keys. */
        COLUMN_EXPRESSION_ACCESS,
        /** Join order and algorithm. */
        JOIN_STRATEGY,
        /** Sort order and paging. */
        SORT_AND_PAGE,
        /** Grouping and window frames. */
        GROUP_AND_WINDOW,
        /** Materialized intermediate results. */
        MATERIALIZATION,
        /** Derived table needed to retain row selection before IN or NOT IN. */
        MEMBERSHIP_PAGE_WRAPPER,
        /** Partition selection. */
        PARTITION_ACCESS,
        /** Sampling behavior. */
        SAMPLING,
        /** Optimizer hint scope. */
        HINT_SCOPE,
        /** Remote access cost. */
        REMOTE_ACCESS,
        /** Writes and locking. */
        WRITE_AND_LOCK
    }

    private static final class Advice {
        private final Map<Set<Feature>,Set<ExecutionPlanCheck>> planChecks=new HashMap<>();

        Set<ExecutionPlanCheck> planChecks(Set<Feature> features) {
            Set<ExecutionPlanCheck> cached=planChecks.get(features);
            if (cached!=null) return cached;
            Set<ExecutionPlanCheck> checks=EnumSet.noneOf(ExecutionPlanCheck.class);
            for (Feature feature:features) switch (feature) {
                case FILTER: checks.add(ExecutionPlanCheck.PREDICATE_ACCESS); break;
                case COLUMN_EXPRESSION_PREDICATE: checks.add(ExecutionPlanCheck.COLUMN_EXPRESSION_ACCESS); break;
                case JOIN: checks.add(ExecutionPlanCheck.JOIN_STRATEGY); break;
                case ORDER: case PAGE: checks.add(ExecutionPlanCheck.SORT_AND_PAGE); break;
                case GROUP: case AGGREGATE: case DISTINCT: case WINDOW:
                    checks.add(ExecutionPlanCheck.GROUP_AND_WINDOW); break;
                case SET: case NESTED_QUERY_BLOCKS: case RECURSION: case TEMPORARY_RELATION:
                    checks.add(ExecutionPlanCheck.MATERIALIZATION); break;
                case MEMBERSHIP_PAGE_WRAPPER: checks.add(ExecutionPlanCheck.MEMBERSHIP_PAGE_WRAPPER); break;
                case PARTITION_SELECTION: checks.add(ExecutionPlanCheck.PARTITION_ACCESS); break;
                case RELATION_SAMPLING: checks.add(ExecutionPlanCheck.SAMPLING); break;
                case HINT: checks.add(ExecutionPlanCheck.HINT_SCOPE); break;
                case REMOTE_RELATION: checks.add(ExecutionPlanCheck.REMOTE_ACCESS); break;
                case DML: case LOCK: case QUERY_OUTPUT_STORAGE:
                    checks.add(ExecutionPlanCheck.WRITE_AND_LOCK); break;
                default: break;
            }
            Set<ExecutionPlanCheck> result=checks.isEmpty()?Collections.emptySet():Collections.unmodifiableSet(checks);
            if (planChecks.size()<1024) planChecks.put(features,result);
            return result;
        }

        private final DialectProfile target;
        private final Map<Set<Feature>,List<String>> candidates=new HashMap<>();
        private final Map<List<?>,List<String>> guidance=new HashMap<>();
        private final Map<String,Map<Feature,String>> sourceConditions=new HashMap<>();

        Advice(DialectProfile target,List<NativeCheck> checks) {
            this.target=target;
            for (NativeCheck check:checks) {
                if ("ALLOWED".equals(check.sourceSupport)) continue;
                String condition=check.sourceCondition.isEmpty()?"":(" "+check.sourceCondition);
                String action="UNKNOWN".equals(check.sourceSupport)?
                        "실제 서버의 세부 버전과 연결 호환 모드를 확인하세요.":
                        "원본 방언과 버전, 실행 전에 프레임워크에서 변경되는 구문을 확인하세요.";
                sourceConditions.computeIfAbsent(check.sourceContext,k->new EnumMap<>(Feature.class))
                        .put(check.feature,check.production+" · 원본 조건"+condition+" · "+action);
            }
        }

        List<String> candidates(Set<Feature> features) {
            List<String> result=candidates.get(features);
            if (result==null) {
                result=io.utililabs.jsm.sql.Dialect.candidates(features);
                if (candidates.size()<1024) candidates.put(features,result);
            }
            return result;
        }

        List<String> guidance(Set<String> codes,Set<String> sharedAdvice,Set<Feature> features,List<String> sources,
                              String sourceContext) {
            // Two statements can have identical reason codes and features
            // but different source profile overrides in the same run.
            Map<Feature,String> conditions=sourceConditions.getOrDefault(sourceContext,Collections.emptyMap());
            List<?> key=Arrays.asList(codes,features,conditions.isEmpty()?"":sourceContext);
            List<String> result=guidance.get(key);
            if (result==null) {
                result=Assessment.guidance(sharedAdvice==null?Assessment.reasonSteps(codes):sharedAdvice,
                        features,target,sources,conditions);
                if (guidance.size()<1024) guidance.put(key,result);
            }
            return result;
        }
    }

    /** A read-only assessment never grants write authority or contains a SQL payload. */
    public static final class Assessment {
        /** Location, dialects, status and ownership identifiers. */
        public final String path,queryId,source,target,status,dependencyGroup,root,module;
        /** Source and target profile evidence. */
        public final String sourceContext,targetContext;
        /** Shared fragment, read-only reference and dependency protection indicators. */
        public final boolean sharedDefinition,reference,dependencyBlocked;
        /** Review priority, affected units, original position and path counts. */
        public final int priority,sqlUnits,sourceOffset,mapperPaths,javaPaths,extraPaths;
        /** Distinct related diagnostics, including this statement's own evidence. */
        public final transient Set<String> dependencyReasons;
        /** Observed SQL features. */
        public final Set<Feature> features;
        /** Applicable rules, reason codes and SQL shape classifications. */
        public final Set<String> rules,reasons,sqlShapes;
        /** Plan checks applicable to this statement. */
        public final Set<ExecutionPlanCheck> executionPlanChecks;
        /** Source declarations considered during resolution. */
        public final List<String> sourceCandidates;
        /** Actions for resolving outstanding evidence. */
        public final List<String> guidance;
        /** Estimated review difficulty. */
        public final Difficulty difficulty;
        private Assessment(Entry entry,String from,String to,Impact impact,String ownerRoot,String module,
                           String sourceContext,String targetContext,Advice advice) {
            this.sourceContext=sourceContext;
            this.targetContext=targetContext;
            path=entry.path; queryId=entry.queryId; status=entry.status;
            source=from; target=to; sqlUnits=entry.sqlUnits; sourceOffset=entry.sourceOffset;
            mapperPaths=entry.mapperPaths; javaPaths=entry.javaPaths; extraPaths=entry.extraPaths();
            root=ownerRoot;
            this.module=module==null?ownerRoot:module;
            sharedDefinition=entry.sharedDefinition;
            reference=entry.outsideMigration();
            features=entry.features; rules=entry.rules; sqlShapes=entry.sqlShapes;
            reasons=impact.codes==null?Collections.emptySet():Collections.unmodifiableSet(impact.codes);
            Impact root=impact.root();
            dependencyGroup=root.size==1?"":"G"+root.first;
            dependencyReasons=root.related==null?Collections.emptySet():root.related;
            dependencyBlocked=root.blocked;
            if (entry.failed()) difficulty=Difficulty.BLOCKED;
            else if (status.equals("INACTIVE_VENDOR")) difficulty=Difficulty.REFERENCE;
            else if (root.relatedIssue!=null) difficulty=root.relatedIssue;
            else if (impact.issue!=null) difficulty=impact.issue;
            else if (dependencyBlocked || status.equals("REVIEW_REQUIRED") || entry.sqlUnits<0) difficulty=Difficulty.MANUAL;
            else if (entry.outsideMigration()) difficulty=Difficulty.REFERENCE;
            else if (status.equals("READY_STATIC")) difficulty=Difficulty.AUTOMATIC;
            else difficulty=Difficulty.UNCHANGED;
            priority=difficulty.priority;
            executionPlanChecks=advice.planChecks(features);
            sourceCandidates=advice.candidates(features);
            guidance=priority<=Difficulty.MANUAL.priority?
                    advice.guidance(root.related==null?reasons:root.related,root.advice,features,sourceCandidates,sourceContext):Collections.emptyList();
        }

        private static Set<String> reasonSteps(Set<String> reasons) {
            Set<String> steps=new LinkedHashSet<>();
            for (String code:reasons) {
                if (code.startsWith("FLOAT_") || code.startsWith("BOUNDED_NUMBER_") || code.startsWith("LOGICAL_"))
                    steps.add("원본 DDL과 JDBC에서 확인한 입력 범위와 수신 타입을 대조하세요. 중간 CAST의 값 손실은 외부 CAST로 복구할 수 없습니다.");
                if (code.startsWith("ENCODING_") || code.startsWith("XML_ENCODING_"))
                    steps.add("저장 도구와 빌드 설정에서 파일별 문자셋을 확인하세요. source.encodings에 지정하고 원본 바이트로 다시 분석하세요.");
                if (code.startsWith("PATCH_") || code.equals("SCRIPT_BOUNDARIES_CHANGED"))
                    steps.add("변경 구간의 원문과 파일 해시, 문장 구분자를 확인하세요. 원본 변경 후에는 기존 계획을 적용하지 말고 새로 생성하세요.");
                if (code.startsWith("SQL_PARSE") || code.startsWith("UNCLOSED") || code.startsWith("UNBALANCED"))
                    steps.add("같은 버전의 원본 DB 구문과 클라이언트 전처리 후 문장을 구분하세요. 인용·주석과 문장 경계를 확인한 뒤 재분석하세요.");
                if (code.contains("VERSION") || code.contains("PROFILE") || code.contains("GRAMMAR"))
                    steps.add("실제 원본·대상 서버 버전을 --from-version과 --to-version에 각각 지정하세요. dialects에서 구문별 조건을 대조하세요.");
                if (code.contains("BIND") || code.contains("PARAMETER") || code.contains("HANDLER"))
                    steps.add("호출부의 인자 순서와 타입, TypeHandler 및 JDBC NULL 전달 방식을 확인하고 실행 분기마다 바인딩을 대조하세요.");
                if (code.contains("MAPPER") || code.contains("FRAGMENT") || code.contains("DYNAMIC"))
                    steps.add("호출 소스와 공통 조각을 같은 분석 범위에 포함하고 include 경로와 분기별 최종 SQL을 대조하세요.");
                if (code.contains("SCHEMA") || code.contains("COLUMN") || code.contains("TYPE") || code.contains("ROUTINE"))
                    steps.add("DB 관리자가 내보낸 양쪽 DDL에서 타입, 제약, 함수 서명을 확인하고 로컬 스키마 근거를 제공하세요.");
                if (code.contains("SESSION") || code.contains("MODE") || code.contains("COLLATION") || code.contains("TIMEZONE"))
                    steps.add("애플리케이션의 연결 초기화 설정에서 실제 세션 값을 확인하고 원본과 대상의 프로필에 각각 선언하세요.");
            }
            return steps;
        }

        private static List<String> guidance(Set<String> reasons,Set<Feature> features,
                                             DialectProfile target,List<String> candidates,
                                             Map<Feature,String> sourceConditions) {
            Set<String> steps=new LinkedHashSet<>(reasons);
            if (candidates.isEmpty())
                steps.add("원본 후보를 좁힐 수 없습니다. 연결 설정과 SQL 생성 도구에서 실제 원본 DB를 확인하세요.");
            else
                steps.add("인용·주석·연산자와 원본 구문에 따른 후보입니다. 실제 원본 DB와 세션 설정을 확인한 뒤 원본 방언을 지정하세요.");
            for (Feature feature:features) {
                String original=sourceConditions.get(feature);
                if (original!=null) steps.add(original);
                String condition=feature.nativeCondition(target);
                if (!condition.isEmpty()) steps.add(condition);
            }
            if (features.contains(Feature.TEMPORAL_FORMAT) || features.contains(Feature.NUMERIC_FORMAT))
                steps.add("명시적 포맷을 검토하고 선행 0, 소수 자릿수, 후행 공백과 세션 언어를 대조하세요. 날짜·숫자 객체는 반환 타입을 유지하세요.");
            if (features.contains(Feature.WINDOW))
                steps.add("윈도 함수 대안은 PARTITION BY 키, 동순위 처리, ROWS와 RANGE의 경계 및 NULL 정렬을 대조하세요.");
            if (features.contains(Feature.FULL_OUTER_JOIN))
                steps.add("좌측 외부 조인과 우측 미일치 행을 UNION ALL로 합치는 대안은 중복과 NULL 키의 일치 조건을 확인하세요.");
            if (features.contains(Feature.JSON))
                steps.add("경로 존재 검사와 값 추출을 구분하고 누락 키, JSON null, SQL NULL 및 변환 오류를 각각 대조하세요.");
            if (features.contains(Feature.MERGE))
                steps.add("갱신·삽입 분리 시 중복 키 오류와 동시 실행, 트리거, 영향 행 수가 달라질 수 있습니다. 원자성을 먼저 확인하세요.");
            if (features.contains(Feature.ACTIVE_COMMENT) || features.contains(Feature.UNRESOLVED_CONDITIONAL_COMMENT))
                steps.add("실행형 주석의 서버 버전 조건을 확인하고 활성 SQL과 비활성 본문을 구분해 대조하세요.");
            if (features.contains(Feature.CLOCK))
                steps.add("시각 함수의 평가 단위(트랜잭션·문장·호출), 시간대와 반환 소수 초 자릿수를 대조하세요.");
            if (features.contains(Feature.SESSION_CLOCK))
                steps.add("원본과 대상 연결의 세션 시간대 및 시각 재정의 설정을 확인하세요.");
            if (features.contains(Feature.IDENTITY_ALLOCATION))
                steps.add("같은 테이블의 앞선 INSERT를 포함해 발급할 키의 누적 범위와 JDBC 수신 타입을 확인하세요.");
            if (features.contains(Feature.DDL_IMPLICIT_COMMIT))
                steps.add("DDL에서 커밋되는 작업과 이후 새로 시작하는 트랜잭션의 범위를 확인하세요.");
            if (features.contains(Feature.SEQUENCE))
                steps.add("양쪽 시퀀스 DDL의 증가 폭·범위·순환과 문장별 값 발급 횟수를 대조하세요.");
            if (features.contains(Feature.SEQUENCE_CURRENT))
                steps.add("동일 세션에서 이 시퀀스의 값 발급이 현재값 조회에 선행하는지 확인하세요.");
            if (features.contains(Feature.SESSION_FUNCTION))
                steps.add("같은 연결에서 상태를 쓰고 읽는 호출 순서를 확인한 뒤 의존 SQL을 함께 재분석하세요.");
            if (features.contains(Feature.XML_FUNCTION))
                steps.add("외부 엔티티 접근을 차단하고 경로별 결과 개수·문자 인코딩·오류 정책을 비교하세요.");
            if (features.contains(Feature.RANDOM_STATE))
                steps.add("난수 생성기의 시드·호출 횟수·상태 공유 범위를 확인하고 통제된 입력으로 별도 검증하세요.");
            if (features.contains(Feature.PAGE))
                steps.add("페이징 대안은 고유 정렬 키를 확인한 뒤 대상 버전의 OFFSET/FETCH 또는 ROW_NUMBER 경계와 비교하세요.");
            if (features.contains(Feature.CAST))
                steps.add("명시적 CAST 대안의 반환 타입, 정밀도, NULL 및 범위 초과 오류를 원본과 대조하세요.");
            if (features.contains(Feature.ROUTINE))
                steps.add("대상 함수의 인자 순서와 반환 계약이 일치하는 경우 함수 매핑을 등록한 뒤 다시 분석하세요.");
            return Collections.unmodifiableList(new ArrayList<>(steps));
        }
    }
    /** Review effort classification for migration assessments. */
    public enum Difficulty {
        /** Blocked by a failed contract. */
        BLOCKED(1),
        /** Needs more evidence. */
        INFORMATION_REQUIRED(2),
        /** Requires manual review. */
        MANUAL(3),
        /** Eligible for conversion. */
        AUTOMATIC(4),
        /** No changes required. */
        UNCHANGED(5),
        /** Read-only reference. */
        REFERENCE(6);
        final int priority;
        Difficulty(int priority) { this.priority=priority; }
    }

    // Group resolved consumers and definitions for review only. The directional
    // protection graph remains the authority for blocking and partial writes.
    private static final class Impact {
        Impact parent=this;
        int size=1,first;
        Difficulty issue,relatedIssue;
        boolean blocked;
        Set<String> codes,related,advice;
        void collect() {
            Impact group=root();
            if (blocked || codes!=null) group.blocked=true;
            if (group.size==1) return;
            // A failed producer can have only a file-level diagnostic or
            // no diagnostic of its own. Never dilute its state to a review.
            if (issue!=null && (group.relatedIssue==null || issue.priority<group.relatedIssue.priority))
                group.relatedIssue=issue;
            if (codes==null) return;
            if (group.related==null) group.related=new TreeSet<>();
            group.related.addAll(codes);
        }
        Impact(int first) { this.first=first; }
        Impact root() {
            Impact node=this;
            while (node!=node.parent) {
                node.parent=node.parent.parent;
                node=node.parent;
            }
            return node;
        }
        void join(Impact peer) {
            Impact a=root(),b=peer.root();
            if (a==b) return;
            if (a.size<b.size) { Impact tmp=a; a=b; b=tmp; }
            b.parent=a;
            a.size+=b.size;
            a.first=Math.min(a.first,b.first);
        }
        void inherit(Impact file) {
            if (file==null || file==this) return;
            if (file.issue!=null && (issue==null || file.issue.priority<issue.priority)) issue=file.issue;
            if (file.codes==null) return;
            if (codes==null) codes=file.codes;
            else codes.addAll(file.codes);
        }
        void add(Diagnostic diagnostic) {
            if (codes==null) codes=new TreeSet<>();
            codes.add(diagnostic.code);
            Difficulty severity=severity(diagnostic);
            if (issue==null || severity.priority<issue.priority) issue=severity;
        }
    }

    private static Impact impact(Map<List<String>,Impact> graph,String path,String id) {
        return graph.computeIfAbsent(Arrays.asList(path,id),key->new Impact(graph.size()+1));
    }

    private static Difficulty severity(Diagnostic diagnostic) {
        Difficulty severity;
        switch (diagnostic.category) {
            case "EVIDENCE_REQUIRED": severity=Difficulty.INFORMATION_REQUIRED; break;
            case "ENGINE_COVERAGE": case "SYNTAX_DIAGNOSTIC": severity=Difficulty.MANUAL; break;
            default: severity=Difficulty.BLOCKED;
        }
        if (diagnostic.code.endsWith("_BLOCKED") || diagnostic.code.endsWith("_INTERNAL_FAILURE"))
            severity=Difficulty.BLOCKED;
        return severity;
    }

    private String contextFor(String path,String id) {
        String override=statementContexts.getOrDefault(path,Collections.emptyMap()).get(id);
        if (override!=null) return override;
        DialectProfile file=effectiveProfiles.get(path);
        return file==null?defaultContext:file.contextId();
    }

    private boolean unresolvedProfile(String path,String id) {
        return UNRESOLVED_PROFILE.equals(statementContexts.getOrDefault(path,Collections.emptyMap()).get(id));
    }

    private String profileFor(String path,String id) {
        if (unresolvedProfile(path,id)) return UNRESOLVED_PROFILE;
        return statementSourceProfiles.getOrDefault(path,Collections.emptyMap())
                .getOrDefault(id,sourceProfiles.getOrDefault(path,source));
    }

    /** Indices address getDiagnostics() in original order. Dependency IDs join to getAssessments(). */
    public static final class Remediation {
        /** Shared cause, dialects, category, action and reanalysis guidance. */
        public final String group,source,target,category,action,reanalysis;
        /** Profile evidence for this remediation group. */
        public final String sourceContext,targetContext;
        /** Impact classification for this cause. */
        public final Difficulty risk;
        /** Review ordering priority. */
        public final int priority;
        /** Indices into the run diagnostics. */
        public final List<Integer> diagnosticIndices;
        /** Affected editor locations. */
        public final List<String> editorLocations;
        /** Dependent groups requiring coordinated reanalysis. */
        public final Set<String> dependencyGroups;
        private final transient String owner;
        private Remediation(String owner,List<Diagnostic> issues,String from,String to,List<Integer> indices,Set<String> dependencies,
                            String sourceContext,String targetContext,Difficulty urgency) {
            this.sourceContext=sourceContext;
            this.targetContext=targetContext;
            this.owner=owner;
            Diagnostic d=issues.get(indices.get(0));
            editorLocations=Collections.unmodifiableList(new AbstractList<String>() {
                @Override public String get(int i) { return issues.get(indices.get(i)).editorLocation(); }
                @Override public int size() { return indices.size(); }
            });
            group=d.group; source=from; target=to; category=d.category; action=d.action;
            risk=urgency; priority=risk.priority;
            diagnosticIndices=Collections.unmodifiableList(indices);
            dependencyGroups=Collections.unmodifiableSet(dependencies);
            reanalysis="ENGINE_COVERAGE".equals(category) || "INTERNAL_DEFECT".equals(category)
                    ?"원문을 보존하고 진단 코드와 위치를 전달하세요. 규칙·엔진 수정 후 같은 범위를 다시 분석하세요."
                    :d.code.startsWith("FUNCTION_") || d.code.startsWith("ROUTINE_") || d.code.startsWith("PROCEDURE_")
                    ?"양쪽 함수·프로시저의 소유자, 인자 순서와 반환 계약을 확인하고 --schema-source 및 --schema-target에 최신 로컬 정의를 지정하세요. 동일한 작업·참조 범위로 convert --dry-run을 실행해 호출자와 공통 선언을 다시 확인하세요."
                    :"원인을 보완한 뒤 동일 입력과 참조 경로로 convert --dry-run을 다시 실행하고 영향 SQL과 의존 그룹을 대조하세요.";
        }
    }

    private static final class RemediationImpact {
        final Set<String> groups=new TreeSet<>();
        Difficulty urgency=Difficulty.REFERENCE;
        int lastGroup=-1;

        void include(Assessment item) {
            if (!item.dependencyGroup.isEmpty()) groups.add(item.dependencyGroup);
            if (item.priority<urgency.priority) urgency=item.difficulty;
        }
    }

    private transient List<Remediation> remediations;
    /**
     * Group actionable causes across affected statements.
     * @return remediation groups with their affected scope
     */
    public synchronized List<Remediation> getRemediations() {
        if (remediations!=null) return remediations;
        if (diagnostics.isEmpty()) return Collections.emptyList();
        // Build reverse links only for diagnostics that will be rendered.
        Map<String,Map<String,RemediationImpact>> dependencies=new HashMap<>();
        for (Diagnostic issue:diagnostics)
            dependencies.computeIfAbsent(issue.path,k->new HashMap<>())
                    .computeIfAbsent(issue.queryId,k->new RemediationImpact());
        for (Assessment item:getAssessments()) {
            Map<String,RemediationImpact> file=dependencies.get(item.path);
            if (file==null) continue;
            RemediationImpact direct=file.get(item.queryId),all=file.get("");
            if (direct!=null) direct.include(item);
            if (all!=null && direct!=all) all.include(item);
        }
        Map<List<String>,List<Integer>> groups=new LinkedHashMap<>();
        for (int i=0;i<diagnostics.size();i++) {
            Diagnostic d=diagnostics.get(i);
            List<String> key=Arrays.asList(d.group,profileFor(d.path,d.queryId),contextFor(d.path,d.queryId),d.code,d.category,d.action);
            groups.computeIfAbsent(key,k->new ArrayList<>()).add(i);
        }
        List<Remediation> result=new ArrayList<>();
        groups.forEach((key,indices)->{
            Set<String> affected=new TreeSet<>();
            int groupIndex=result.size();
            Difficulty urgency=Difficulty.REFERENCE;
            for (int index:indices) {
                Diagnostic d=diagnostics.get(index);
                Difficulty direct=severity(d);
                if (direct.priority<urgency.priority) urgency=direct;
                RemediationImpact impact=dependencies.get(d.path).get(d.queryId);
                if (impact.lastGroup==groupIndex) continue;
                impact.lastGroup=groupIndex;
                if (impact.urgency.priority<urgency.priority) urgency=impact.urgency;
                affected.addAll(impact.groups);
            }
            result.add(new Remediation(runId,diagnostics,key.get(1),destination,indices,affected,key.get(2),targetContext,urgency));
        });
        result.sort(Comparator.comparingInt((Remediation r)->r.priority)
                .thenComparing(r->r.group).thenComparing(r->r.source).thenComparing(r->r.sourceContext));
        remediations=Collections.unmodifiableList(result);
        return remediations;
    }

    private transient AffectedIndex affectedIndex;
    private static final class AffectedIndex {
        private final Map<String,Map<String,List<Integer>>> files=new HashMap<>();
        private final Map<String,List<Integer>> groups=new HashMap<>();
        AffectedIndex(List<Assessment> items) {
            for (int i=0;i<items.size();i++) {
                Assessment item=items.get(i);
                files.computeIfAbsent(item.path,k->new HashMap<>())
                        .computeIfAbsent(item.queryId,k->new ArrayList<>()).add(i);
                if (!item.dependencyGroup.isEmpty())
                    groups.computeIfAbsent(item.dependencyGroup,k->new ArrayList<>()).add(i);
            }
        }
    }

    /**
     * Direct SQL and dependent declarations or callers, once each in assessment order.
     * The index is built on demand and never expands the dependency graph into report rows.
     * @param remediation a group returned by this result
     * @return immutable selection; file-only errors may have no associated SQL
     * @throws IllegalArgumentException if the group is absent or belongs to another analysis
     */
    public List<Assessment> getAffectedAssessments(Remediation remediation) {
        if (remediation==null || !runId.equals(remediation.owner))
            throw new IllegalArgumentException("REMEDIATION_RESULT_REQUIRED");
        List<Assessment> items=getAssessments();
        AffectedIndex index;
        synchronized (this) {
            if (affectedIndex==null) affectedIndex=new AffectedIndex(items);
            index=affectedIndex;
        }
        Set<Integer> selected=new TreeSet<>();
        Set<String> entireFiles=new HashSet<>();
        for (int id:remediation.diagnosticIndices) {
            Diagnostic d=diagnostics.get(id);
            if (entireFiles.contains(d.path)) continue;
            Map<String,List<Integer>> file=index.files.get(d.path);
            if (file==null) continue;
            if (d.queryId.isEmpty()) {
                entireFiles.add(d.path);
                file.values().forEach(selected::addAll);
            } else selected.addAll(file.getOrDefault(d.queryId,Collections.emptyList()));
        }
        for (String group:remediation.dependencyGroups)
            selected.addAll(index.groups.getOrDefault(group,Collections.emptyList()));
        List<Assessment> result=new ArrayList<>(selected.size());
        for (int row:selected) result.add(items.get(row));
        return Collections.unmodifiableList(result);
    }

    private transient Map<String,Set<String>> dependencyReasons;

    /**
     * One immutable code set per affected group, keyed by Assessment.dependencyGroup.
     * @return causes of dependency protection
     */
    public synchronized Map<String,Set<String>> getDependencyReasons() {
        getAssessments();
        return dependencyReasons;
    }

    private transient List<Assessment> assessments;
    private transient long independentReady;

    /**
     * Count planned statements outside blocked dependencies. This does not grant write authority.
     * @return identified SQL units eligible for dependency-independent planning
     */
    public synchronized long getIndependentReadySql() {
        getAssessments();
        return independentReady;
    }

    /**
     * Deterministic priority order. The immutable view is shared by all report formats.
     * @return ordered assessments
     */
    public synchronized List<Assessment> getAssessments() {
        if (assessments==null) assessments=assess();
        return assessments;
    }

    /** Available aggregation dimensions for assessment summaries. */
    public enum Dimension {
        /** Input root. */
        ROOT,
        /** Source file. */
        FILE,
        /** Source and destination dialect pair. */
        DIRECTION,
        /** Review effort. */
        DIFFICULTY,
        /** Plan outcome. */
        STATUS,
        /** Dependency group. */
        GROUP,
        /** Observed language feature. */
        FEATURE,
        /** Applied rule. */
        RULE,
        /** Diagnostic cause. */
        REASON,
        /** SQL shape. */
        SQL_SHAPE,
        /** Application module. */
        MODULE
    }

    /** Counts are per distinct item within a bucket. Multi-valued dimensions overlap. */
    public static final class Total {
        /** Dimension used for this total. */
        public final Dimension dimension;
        /** Value of the selected dimension. */
        public final String key;
        /** Counts of items, statements, definitions, references and unresolved items. */
        public final long items,sqlUnits,definitions,references,unresolved;
        /** Statement outcome totals and path counts. */
        public final long ready,unchanged,review,failed,mapperPaths,javaPaths,extraPaths;
        /** Planned SQL units outside blocked dependency groups, before publication checks. */
        public final long independentReady;
        private Total(Dimension dimension,String key,CoverageCounts counts) {
            independentReady=counts.independentReady;
            this.dimension=dimension; this.key=key;
            items=counts.items; sqlUnits=counts.identified(); definitions=counts.definitions;
            references=counts.references; unresolved=counts.unresolved;
            ready=counts.ready; unchanged=counts.unchanged; review=counts.review; failed=counts.failed;
            mapperPaths=counts.mapperPaths; javaPaths=counts.javaPaths; extraPaths=counts.extraPaths;
        }
    }

    /**
     * Select and order the assessments relevant to a caller.
     * @param filter predicate evaluated once per assessment
     * @param order ordering applied to the matching assessments
     * @return an immutable ordered selection
     * @throws IllegalArgumentException if the predicate or ordering is missing
     */
    public List<Assessment> selectAssessments(java.util.function.Predicate<? super Assessment> filter,
                                              Comparator<? super Assessment> order) {
        MigrationRequest.required(filter,"ASSESSMENT_FILTER_REQUIRED");
        MigrationRequest.required(order,"ASSESSMENT_ORDER_REQUIRED");
        List<Assessment> selected=new ArrayList<>();
        for (Assessment item:getAssessments()) if (filter.test(item)) selected.add(item);
        selected.sort(order);
        return Collections.unmodifiableList(selected);
    }

    /**
     * Summarize selected assessments in the requested dimensions.
     * @param selection assessments to aggregate in one traversal
     * @param dimensions dimensions in display order, ignoring duplicates
     * @return immutable totals in the requested order, sorted by key per dimension
     * @throws IllegalArgumentException for missing inputs or invalid elements
     */
    public static List<Total> summarize(Collection<Assessment> selection,Dimension... dimensions) {
        MigrationRequest.required(selection,"ASSESSMENT_SELECTION_REQUIRED");
        MigrationRequest.required(dimensions,"ASSESSMENT_DIMENSION_REQUIRED");
        Set<Dimension> requested=new LinkedHashSet<>();
        for (Dimension dimension:dimensions)
            requested.add(MigrationRequest.required(dimension,"ASSESSMENT_DIMENSION_REQUIRED"));
        Map<Dimension,Map<String,CoverageCounts>> summaries=new EnumMap<>(Dimension.class);
        for (Dimension dimension:requested) summaries.put(dimension,new TreeMap<>());
        InputSnapshot.visit(selection,Integer.MAX_VALUE,"ASSESSMENT_SELECTION_REQUIRED",value->{
            if (!(value instanceof Assessment)) throw new IllegalArgumentException("ASSESSMENT_REQUIRED");
            Assessment item=(Assessment)value;
            for (Dimension dimension:requested) {
                Map<String,CoverageCounts> buckets=summaries.get(dimension);
                switch (dimension) {
                    case ROOT: count(buckets,item.root,item); break;
                    case MODULE: count(buckets,item.module,item); break;
                    case FILE: count(buckets,item.path,item); break;
                    case DIRECTION: count(buckets,item.source+" -> "+item.target,item); break;
                    case DIFFICULTY: count(buckets,item.difficulty.name(),item); break;
                    case STATUS: count(buckets,item.status,item); break;
                    case GROUP: if (!item.dependencyGroup.isEmpty()) count(buckets,item.dependencyGroup,item); break;
                    case SQL_SHAPE: for (String shape:item.sqlShapes) count(buckets,shape,item); break;
                    case FEATURE: for (Feature feature:item.features) count(buckets,feature.name(),item); break;
                    case RULE: for (String rule:item.rules) count(buckets,rule,item); break;
                    case REASON: for (String reason:item.reasons) count(buckets,reason,item); break;
                }
            }
        });
        List<Total> result=new ArrayList<>();
        for (Dimension dimension:requested)
            summaries.get(dimension).forEach((key,counts)->result.add(new Total(dimension,key,counts)));
        return Collections.unmodifiableList(result);
    }

    private static void count(Map<String,CoverageCounts> buckets,String key,Assessment item) {
        CoverageCounts counts=buckets.computeIfAbsent(key,k->new CoverageCounts());
        counts.independentReady+=CoverageCounts.independent(item);
        counts.include(item.sharedDefinition,item.reference,
                item.sqlUnits,item.status,item.mapperPaths,item.javaPaths,item.extraPaths);
    }

    private transient List<Total> totals;
    /**
     * Aggregate assessment outcomes by the standard dimensions.
     * @return cached, read-only coverage totals
     */
    public synchronized List<Total> getAssessmentTotals() {
        if (totals==null) totals=summarize(getAssessments(),Dimension.values());
        return totals;
    }

    // Apply and assessment must agree on transitive ownership, including a
    // reference that bridges two otherwise independent shared edit groups.
    private Map<List<String>,Impact> impactGraph(Runnable checkpoint) {
        Map<List<String>,Impact> graph=new HashMap<>(),owners=new HashMap<>();
        Map<String,Impact> files=new HashMap<>();
        for (Entry entry:plan) {
            checkpoint.run();
            Impact item=impact(graph,entry.path,entry.queryId);
            boolean failed=entry.failed();
            if (failed || entry.status.equals("REVIEW_REQUIRED")) {
                item.blocked=true;
                if (failed) item.issue=Difficulty.BLOCKED;
                if (entry.queryId.isEmpty()) files.put(entry.path,item);
            }
            if (!entry.sharedGroup.isEmpty()) {
                Impact first=owners.putIfAbsent(Arrays.asList(entry.path,entry.sharedGroup),item);
                if (first!=null) item.join(first);
            }
        }
        for (Reference ref:references) {
            checkpoint.run();
            if (ref.status.equals("DECLARATION_MATCH"))
                impact(graph,ref.path,ref.queryId).join(impact(graph,ref.targetPath,ref.targetId));
        }
        for (Diagnostic diagnostic:diagnostics) {
            checkpoint.run();
            Impact owner=impact(graph,diagnostic.path,diagnostic.queryId);
            owner.add(diagnostic);
            if ("FILE".equals(diagnostic.verificationScope)) files.put(diagnostic.path,owner);
        }
        fragmentPeers.forEach((unit,adjacent)->{
            Impact owner=impact(graph,unit.get(0),unit.get(1));
            for (List<String> peer:adjacent) {
                checkpoint.run();
                owner.join(impact(graph,peer.get(0),peer.get(1)));
            }
        });
        if (!fileComponents.isEmpty()) {
            Map<String,Impact> anchors=new HashMap<>();
            graph.forEach((unit,item)->{
                checkpoint.run();
                String component=fileComponents.get(unit.get(0));
                if (component!=null) {
                    Impact first=anchors.putIfAbsent(component,item);
                    if (first!=null) item.join(first);
                }
            });
        }
        // File errors must reach every member before publishing any group.
        // Keep direct reasons distinct from those of referenced declarations.
        for (Map.Entry<List<String>,Impact> node:graph.entrySet()) {
            checkpoint.run();
            Impact item=node.getValue();
            Impact file=files.get(node.getKey().get(0));
            if (file!=null) {
                item.blocked=true;
                item.inherit(file);
            }
            item.collect();
        }
        return graph;
    }

    private transient Set<Entry> protectedEntries;

    Set<Entry> blockedChanges(java.util.function.BooleanSupplier cancelled)
            throws java.io.InterruptedIOException {
        // A cancellation listener may request a report from another thread.
        // Keep application code outside the result monitor and publish only
        // a complete, immutable closure shared with assessment generation.
        WriteSet.requireActive(cancelled);
        synchronized (this) {
            if (protectedEntries!=null) return protectedEntries;
        }
        Runnable checkpoint=new Runnable() {
            private int visited;
            @Override public void run() {
                if ((visited++ & 255)==0 && (Thread.currentThread().isInterrupted() || cancelled.getAsBoolean()))
                    throw new java.util.concurrent.CancellationException();
            }
        };
        Set<Entry> complete;
        try {
            complete=blockedChanges(impactGraph(checkpoint),checkpoint);
        } catch (java.util.concurrent.CancellationException stopped) {
            throw new java.io.InterruptedIOException("CANCELLED");
        }
        WriteSet.requireActive(cancelled);
        synchronized (this) {
            if (protectedEntries==null) protectedEntries=complete;
            return protectedEntries;
        }
    }

    private Set<Entry> blockedChanges(Map<List<String>,Impact> graph,Runnable checkpoint) {
        // Reuse the same transitive verdict for write selection, previews
        // and consumers whose only change belongs to another file.
        Set<Entry> protectedChanges=Collections.newSetFromMap(new IdentityHashMap<Entry,Boolean>());
        for (Entry entry:plan) {
            checkpoint.run();
            if ((entry.changes>0 || entry.status.equals("READY_STATIC") && !entry.sharedGroup.isEmpty()) &&
                    impact(graph,entry.path,entry.queryId).root().blocked)
                protectedChanges.add(entry);
        }
        return Collections.unmodifiableSet(protectedChanges);
    }

    private List<Assessment> assess() {
        Map<List<String>,Impact> graph=impactGraph(()->{});
        if (preparedFor!=null && protectedEntries==null && exitCode()!=0) protectedEntries=blockedChanges(graph,()->{});
        Map<String,Set<String>> byGroup=new TreeMap<>();
        for (Impact item:graph.values()) if (item.related!=null) {
            item.related=Collections.unmodifiableSet(item.related);
            item.advice=Assessment.reasonSteps(item.related);
            byGroup.put("G"+item.first,item.related);
        }
        dependencyReasons=Collections.unmodifiableMap(byGroup);
        Advice advice=new Advice(toProfile,nativeChecks);
        List<Assessment> items=new ArrayList<>();
        long independent=0;
        for (Entry entry:plan) {
            if (entry.status.equals("NO_SQL") || entry.status.equals("EXCLUDED_BINARY")) continue;
            String profile=profileFor(entry.path,entry.queryId);
            Impact owner=impact(graph,entry.path,entry.queryId);
            items.add(new Assessment(entry,profile,destination,owner,scope.rootId(entry.path),fileModules.get(entry.path),
                    contextFor(entry.path,entry.queryId),targetContext,advice));
            independent+=CoverageCounts.independent(items.get(items.size()-1));
        }
        items.sort(Comparator.comparingInt((Assessment item)->item.priority)
                .thenComparing(item->item.path).thenComparing(item->item.queryId));
        independentReady=independent;
        return Collections.unmodifiableList(items);
    }

    /**
     * Explicit sensitive output for a live prepareApply result. Stage the
     * output privately and discard it on failure, including a late input change.
     * @param destination caller-owned preview writer
     * @throws java.io.IOException if writing fails
     */
    public void writePreview(java.io.Writer destination) throws java.io.IOException {
        MigrationRequest.required(destination,"PREVIEW_OUTPUT_REQUIRED");
        if (preparedFor==null) throw new IllegalStateException("PREVIEW_REQUIRES_PREPARED_PLAN");
        WriteSet set=WriteSet.collect(preparedFor,this,true);
        if (set.files.isEmpty()) return;
        WriteSet.SchemaGuard schemas=WriteSet.requireCurrentInputs(preparedFor,this);
        for (WriteSet.FilePatch file:set.files) {
            WriteSet.requireActive(preparedFor.cancelled);
            byte[] bytes=WriteSet.unchanged(file.path,preparedFor.limits.maxFileBytes,file.originalIdentity,preparedFor.cancelled);
            io.utililabs.jsm.source.SourceDocument document=file.document(bytes,preparedFor,this);
            file.verifiedPatch(document,preparedFor.cancelled);
            PreviewDiff.write(destination,file.key,document.text,file.edits,preparedFor.cancelled);
        }
        // A callback or caller-owned writer can invalidate an earlier
        // dependency. Recheck without invoking application code again.
        WriteSet.requireActive(preparedFor.cancelled);
        WriteSet.requirePublicationInputs(preparedFor,this,Collections.emptySet());
        schemas.requireCurrent();
    }

    /**
     * Optional off-line corroboration. No imported fact grants permission to change a file.
     * @param report JAA report text
     * @param anchors source linkage evidence
     * @return validated impact and matching status
     */
    public JaaImpact assessJaa(String report,List<JaaImpact.Anchor> anchors) {
        return JaaImpact.read(runId,plan,report,anchors);
    }

    /**
     * Inspect the report data without rendering it.
     * @return shared, read-only report sections for CLI and API output
     */
    public Map<String,Object> assessmentFields() {
        Map<String,Object> fields=new LinkedHashMap<>();
        fields.put("assessments",getAssessments());
        fields.put("independentReady",getIndependentReadySql());
        if (!getDependencyReasons().isEmpty()) fields.put("dependencyReasons",getDependencyReasons());
        fields.put("assessmentTotals",getAssessmentTotals());
        fields.put("progress",progress);
        fields.put("sqlCoverage",sqlCoverage);
        return Collections.unmodifiableMap(fields);
    }

    /**
     * Write an offline assessment report, optionally including corroborated JAA links.
     * @param output caller-owned UTF-8 destination
     * @param impact result of this analysis's assessJaa call, or null
     * @throws java.io.IOException if output fails
     * @throws IllegalArgumentException for a missing destination or foreign evidence
     */
    public void writeReport(java.io.OutputStream output,JaaImpact impact) throws java.io.IOException {
        MigrationRequest.required(output,"REPORT_OUTPUT_REQUIRED");
        if (impact!=null) impact.requireOwner(this);
        Map<String,Object> fields=new LinkedHashMap<>(reportFields(false));
        fields.putAll(assessmentFields());
        fields.put("exitCode",exitCode());
        if (impact!=null) fields.put("jaaImpact",impact);
        PlanVerifier.writeDocument(fields,output);
    }

    /**
     * Inspect the plan without applying writes.
     * @return ordered statement entries
     */
    public List<Entry> getPlan() { return plan; }
    /**
     * Review input, analysis and verification problems.
     * @return ordered run diagnostics
     */
    public List<Diagnostic> getDiagnostics() { return diagnostics; }
    /**
     * Candidate for direct SQL input, including the original text when blocked.
     * @return direct SQL candidate when available
     */
    public String getSql() { return sql; }
    /**
     * Obtain the CLI-compatible outcome including partial failures.
     * @return process exit code
     */
    public int exitCode() {
        int code=0;
        for (Diagnostic problem:diagnostics)
            if ("PROGRESS_DELIVERY".equals(problem.stage) || "INTERNAL_DEFECT".equals(problem.category)) return 5;
        for (Entry entry:plan) {
            if (entry.status.equals("FAILED")) return 5;
            if (entry.status.equals("REVIEW_REQUIRED")) code=3;
            if (entry.status.equals("INVALID_INPUT")) code=Math.max(code,2);
        }
        return code==0 && !diagnostics.isEmpty()?3:code;
    }
}
