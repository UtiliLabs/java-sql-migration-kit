package io.utililabs.jsm.api;

import io.utililabs.jsm.extract.MapperSymbol;
import io.utililabs.jsm.extract.MapperXml;
import io.utililabs.jsm.source.SourceScope;
import io.utililabs.jsm.source.Span;
import io.utililabs.jsm.sql.BindContract;
import io.utililabs.jsm.sql.SqlEngine;
import io.utililabs.jsm.sql.SqlPlan;
import java.sql.JDBCType;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.*;
import java.util.function.Consumer;

/** Cross-file name resolution. A declaration match supplies location evidence only. */
final class ReferenceIndex {
    private static final class Site {
        final String file;
        final MapperSymbol symbol;
        final int[] at;
        Site(String file,MapperSymbol symbol,int line,int column) {
            this.file=file; this.symbol=symbol; at=new int[]{line,column};
        }
        List<String> unit() { return Arrays.asList(file,symbol.owner); }
        String declarationKey() {
            String key=symbol.lookupKey();
            return "blocks".equals(symbol.framework)?key+"\n"+file:key;
        }
    }
    private final List<Site> sites=new ArrayList<>();
    private final Map<String,List<Site>> definitions=new HashMap<>();
    // A short iBATIS Java call observes the raw statement ID when statement
    // namespaces are off. Never give that alias to MyBatis or XML includes.
    private final Map<String,List<Site>> legacyStatements=new HashMap<>();

    private List<Site> matches(Site site) {
        MapperSymbol symbol=site.symbol;
        if (symbol.kind==MapperSymbol.Kind.CALL && "ibatis".equals(symbol.framework) &&
                symbol.name.indexOf('.')<0)
            return legacyStatements.getOrDefault(symbol.name,Collections.emptyList());
        return definitions.getOrDefault(site.declarationKey(),Collections.emptyList());
    }

    private final Map<String,Site> resultOwners=new HashMap<>();
    private final Map<String,MapperSymbol> resultEntities=new HashMap<>();
    private final Map<String,List<MapperSymbol>> resultConstructors=new HashMap<>();
    private final Map<List<String>,Map<String,Site>> producers=new HashMap<>();
    private final Set<List<String>> ambiguousCalls=new HashSet<>();

    // Only a direct bound property can consume a whole scalar. Loop slots,
    // framework-reserved names and paths into objects are separate producers.
    private static boolean scalarSlot(String property) {
        return property!=null && !property.isEmpty() && !property.startsWith("_") &&
                property.indexOf('.')<0 && property.indexOf('[')<0;
    }

    private static <T> T inputFor(Map<String,T> inputs,String property) {
        T exact=inputs.get(property);
        return exact==null && scalarSlot(property)?inputs.get(MapperSymbol.SINGLE_SCALAR):exact;
    }

    private void registerInput(Site input) {
        List<String> unit=input.unit();
        if (ambiguousCalls.contains(unit)) return;
        Map<String,Site> properties=producers.computeIfAbsent(unit,k->new HashMap<>());
        if (properties.putIfAbsent(input.symbol.parameter,input)!=null) {
            ambiguousCalls.add(unit);
            producers.remove(unit);
        }
    }
    private final Map<String,Set<Integer>> inactive=new HashMap<>();
    // A provider alias patch owns all selected resources. Merge overlapping
    // sets even when the connecting file has no SQL entry of its own.
    private final Map<String,Set<String>> fileGroups=new HashMap<>();
    private static final int MAX_SITES=MapperSymbol.MAX_SITES;
    private static final int MAX_PARENT_LINKS=32;
    private static final MapperXml.Inputs NO_INPUT_EVIDENCE=(statement,property,expected)->false;
    private volatile boolean exceeded;
    // File ownership survives eviction of the much larger symbol graph.
    private final Set<String> participants=new HashSet<>();
    private boolean dependsOnIndex(String path) {
        return participants.contains(path) || fileGroups.containsKey(path);
    }

    // Unpublished work may be abandoned. Bound its memory separately so it
    // cannot consume another file's deterministic publication budget. Small
    // files never wait. A producer owns at most one permit and no index lock.
    private static final int SMALL_BATCH=512;
    private final java.util.concurrent.Semaphore largeBatches=new java.util.concurrent.Semaphore(2,true);
    final class Batch implements MapperSymbol.IndexedSink,AutoCloseable {
        private final List<MapperSymbol> pending=new ArrayList<>();
        private boolean discarded,permit;
        private long textUnits;

        @Override public void accept(MapperSymbol symbol) {
            if ((pending.size()&255)==0) SqlEngine.checkAnalysisCancellation();
            if (discarded) return;
            if (symbol==null) throw new IllegalStateException("REFERENCE_SYMBOL_INCOMPLETE");
            textUnits+=symbol.referenceTextUnits();
            if (!permit && !exceeded && (pending.size()>=SMALL_BATCH || textUnits>65536)) {
                try {
                    while (!exceeded && !permit) {
                        SqlEngine.checkAnalysisCancellation();
                        permit=largeBatches.tryAcquire(100,java.util.concurrent.TimeUnit.MILLISECONDS);
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new java.util.concurrent.CancellationException();
                }
            }
            if (exceeded || pending.size()==MAX_SITES || textUnits>MapperSymbol.MAX_TEXT_UNITS) {
                discarded=true;
                close();
                return;
            }
            pending.add(symbol);
        }

        void publish(String path,String text) {
            try {
                if (discarded) {
                    synchronized (ReferenceIndex.this) {
                        participants.add(path);
                        if (!exceeded) overflow();
                    }
                } else add(path,text,pending);
            } finally {
                close();
                discarded=false;
            }
        }

        @Override public void close() {
            pending.clear();
            textUnits=0;
            if (permit) {
                permit=false;
                largeBatches.release();
            }
        }
    }

    private int providerSites;
    private long publishedTextUnits;

    // Resource edges have source locations but no SQL symbol. Account for
    // them before deriving any provider routing or publishing mapper batches.
    synchronized boolean reserveProviderSites(String owner,int count) {
        participants.add(owner);
        if (exceeded) return false;
        if (count<0 || count>MAX_SITES-sites.size()-providerSites) {
            overflow();
            return false;
        }
        providerSites+=count;
        return true;
    }

    private synchronized void overflow() {
        exceeded=true;
        publishedTextUnits=0;
        sites.clear();
    }

    // Fragment ownership is statement-scoped. Only provider changes use
    // file-wide groups. A star also handles overlapping physical IDs.
    private final Map<List<String>,List<List<String>>> fragmentPeers=new LinkedHashMap<>();

    void groupFragments(Map<String,Set<String>> component) {
        List<String> anchor=null;
        for (Map.Entry<String,Set<String>> file:component.entrySet()) {
            participants.add(file.getKey());
            for (String id:file.getValue()) {
                checkpoint();
                List<String> key=Arrays.asList(file.getKey(),id);
                if (anchor==null) anchor=key;
                else connect(fragmentPeers,anchor,key);
            }
        }
    }

    private static void connect(Map<List<String>,List<List<String>>> peers,List<String> a,List<String> b) {
        peers.computeIfAbsent(a,k->new ArrayList<>()).add(b);
        peers.computeIfAbsent(b,k->new ArrayList<>()).add(a);
    }

    private final Set<List<String>> heldAllocations=new HashSet<>();

    void linkStatements(String path,String consumer,String source,Set<String> held) {
        List<String> read=Arrays.asList(path,consumer),write=Arrays.asList(path,source);
        connect(fragmentPeers,read,write);
        if (held.contains(consumer)) heldAllocations.add(read);
        if (held.contains(source)) heldAllocations.add(write);
    }

    Map<List<String>,List<List<String>>> fragmentPeers() { return Collections.unmodifiableMap(fragmentPeers); }

    void groupFiles(Collection<String> files) {
        Set<String> component=new HashSet<>();
        for (String file:files) {
            Set<String> other=fileGroups.get(file);
            if (other==component) continue;
            if (other==null) {
                component.add(file);
                fileGroups.put(file,component);
                continue;
            }
            if (other.size()>component.size()) {
                Set<String> swap=component;
                component=other;
                other=swap;
            }
            for (String member:other) {
                component.add(member);
                fileGroups.put(member,component);
            }
        }
    }

    // A coordinator failure invalidates every participant in the incomplete
    // graph. Standalone statements have no site, provider or mapper ownership.
    void protectIncomplete(List<MigrationResult.Entry> entries,Set<String> mapperPaths) {
        for (int i=0;i<entries.size();i++) {
            MigrationResult.Entry entry=entries.get(i);
            if (!mapperPaths.contains(entry.path) && !dependsOnIndex(entry.path)) continue;
            if ("READY_STATIC".equals(entry.status) || "UNCHANGED".equals(entry.status) ||
                    "REFERENCE_USAGE".equals(entry.status) || "NO_SQL".equals(entry.status))
                entries.set(i,entry.withoutEdits("REVIEW_REQUIRED"));
        }
    }

    Map<String,String> fileComponents() {
        if (fileGroups.isEmpty()) return Collections.emptyMap();
        Map<Set<String>,String> labels=new IdentityHashMap<>();
        Map<String,String> result=new HashMap<>();
        fileGroups.forEach((file,group)->result.put(file,labels.computeIfAbsent(group,Collections::min)));
        return Collections.unmodifiableMap(result);
    }

    private static final Comparator<Site> SITE_ORDER=Comparator.comparing((Site site)->site.file).thenComparingInt(site->site.symbol.offset)
                .thenComparing(site->site.symbol.kind).thenComparing(site->site.symbol.owner)
                .thenComparing(site->site.symbol.name).thenComparing(site->site.symbol.parameter)
                .thenComparing(site->site.symbol.flow).thenComparing(site->site.symbol.valueType);
    // Resolution runs on the coordinator after workers finish publishing.
    private int visits;
    private void checkpoint() {
        if ((visits++&255)==0) SqlEngine.checkAnalysisCancellation();
    }

    void add(String path,String text,List<MapperSymbol> symbols) {
        int count=symbols.size();
        if (count==0) return;
        synchronized (this) {
            participants.add(path);
            if (exceeded) return;
            if (count>MAX_SITES) {
                overflow();
                return;
            }
        }
        // Validate and locate a complete batch before it consumes committed
        // capacity. A failed coordinate check must not evict another file.
        List<MapperSymbol> ordered=new ArrayList<>(symbols);
        // Validate the sort and lookup keys at the producer boundary.
        // An incomplete symbol must never poison another file's resolution.
        long textUnits=0;
        int validated=0;
        for (MapperSymbol symbol:ordered) {
            if ((++validated&255)==0) SqlEngine.checkAnalysisCancellation();
            if (symbol==null || symbol.kind==null || symbol.framework==null || symbol.owner==null ||
                    symbol.name==null || symbol.parameter==null || symbol.flow==null || symbol.valueType==null)
                throw new IllegalStateException("REFERENCE_SYMBOL_INCOMPLETE");
            if (!Span.scalarRange(text,symbol.offset,symbol.offset))
                throw new IllegalArgumentException("REFERENCE_SYMBOL_OFFSET_INVALID");
            textUnits+=symbol.referenceTextUnits();
        }
        if (textUnits>MapperSymbol.MAX_TEXT_UNITS) {
            overflow();
            return;
        }
        ordered.sort(Comparator.comparingInt(s->s.offset));
        Span.Cursor cursor=new Span.Cursor(text);
        List<Site> batch=new ArrayList<>(count);
        for (MapperSymbol symbol:ordered) {
            if ((batch.size()&255)==0) SqlEngine.checkAnalysisCancellation();
            int[] at=cursor.at(symbol.offset);
            batch.add(new Site(path,symbol,at[0],at[1]));
        }
        synchronized (this) {
            if (exceeded) return;
            if (batch.size()>MAX_SITES-sites.size()-providerSites ||
                    textUnits>MapperSymbol.MAX_TEXT_UNITS-publishedTextUnits) overflow();
            else {
                publishedTextUnits+=textUnits;
                sites.addAll(batch);
            }
        }
    }

    /** A known Java null has no JDBC type until a mapper supplies its explicit handler. */
    private static final class CallerCapacity {
        private static final CallerCapacity JAVA_NULL=new CallerCapacity(null);
        private final BindContract typed;

        private CallerCapacity(BindContract typed) { this.typed=typed; }

        static CallerCapacity read(Site site) {
            if (site==null) return null;
            if (site.symbol.valueType==MapperSymbol.ValueType.JAVA_NULL) return JAVA_NULL;
            return site.symbol.capacity==null?null:new CallerCapacity(site.symbol.capacity);
        }

        BindContract forHandler(JDBCType expected) {
            if (this==JAVA_NULL) return BindContract.sqlNull(expected);
            if (expected==JDBCType.NVARCHAR) return typed.nationalCharacterInput();
            return typed.jdbc==expected?typed:typed.decimalHandler(expected);
        }

        // A single unnamed proxy argument can satisfy a direct property,
        // never a nested path. Once a named caller appears the common set
        // may only shrink, including when a later caller lacks evidence.
        static void intersect(Map<String,CallerCapacity> common,Map<String,Site> inputs) {
            if (common.isEmpty()) return;
            if (inputs==null || inputs.isEmpty()) {
                common.clear();
                return;
            }
            CallerCapacity scalar=common.get(MapperSymbol.SINGLE_SCALAR);
            if (scalar!=null && !inputs.containsKey(MapperSymbol.SINGLE_SCALAR)) {
                common.clear();
                inputs.forEach((name,site)->{
                    if (!scalarSlot(name)) return;
                    CallerCapacity value=scalar.merge(site);
                    if (value!=null) common.put(name,value);
                });
            } else {
                common.replaceAll((property,prior)->prior.merge(inputFor(inputs,property)));
                common.values().removeIf(Objects::isNull);
            }
        }

        CallerCapacity merge(Site site) {
            CallerCapacity other=read(site);
            if (other==null || this==JAVA_NULL && other==JAVA_NULL) return other;
            JDBCType type=this==JAVA_NULL?other.typed.jdbc:typed.jdbc;
            if (other!=JAVA_NULL && other.typed.jdbc==JDBCType.NVARCHAR) type=JDBCType.NVARCHAR;
            BindContract left=forHandler(type),right=other.forHandler(type);
            BindContract merged=left==null?null:left.combinedCapacity(right);
            return merged==null?null:new CallerCapacity(merged);
        }
    }

    MapperXml.Inputs resolveInputs(Map<String,Map<String,Integer>> bounds,Map<String,MapperXml.DatabaseIds> routes) {
        SqlEngine.checkAnalysisCancellation();
        if (exceeded) return NO_INPUT_EVIDENCE;
        // Worker completion order must not decide caller capacity merges or overload selection.
        sites.sort(SITE_ORDER);
        Map<String,Map<String,EnumSet<MapperSymbol.ValueType>>> byStatement=new HashMap<>();
        Map<String,Map<String,CallerCapacity>> capacities=new HashMap<>();
        Map<String,JavaInputs> inputDeclarations=new HashMap<>();
        Map<String,String> mapperParents=new HashMap<>();
        Map<String,Site> declarations=new HashMap<>();
        Set<String> duplicateTypes=new HashSet<>();
        Set<List<String>> immutableMaps=new HashSet<>();
        Set<String> readOnlyOutputs=new HashSet<>();
        Set<String> scalarDeclarations=new HashSet<>();
        for (Site site:sites) {
            checkpoint();
            MapperSymbol s=site.symbol;
            if (s.dtoDeclaration() && !s.name.isEmpty()) {
                Site previous=declarations.putIfAbsent(s.name,site);
                if (previous!=null && (!previous.file.equals(site.file) || previous.symbol.offset!=s.offset))
                    duplicateTypes.add(s.name);
            }
            if (s.declaration() && !s.name.isEmpty()) definitions.computeIfAbsent(site.declarationKey(),k->new ArrayList<>()).add(site);
            if (s.kind==MapperSymbol.Kind.STATEMENT && "ibatis".equals(s.framework) &&
                    !s.owner.isEmpty() && s.owner.indexOf('.')<0)
                legacyStatements.computeIfAbsent(s.owner,k->new ArrayList<>()).add(site);
            if (s.kind==MapperSymbol.Kind.CALL_INPUT) registerInput(site);
            if (s.kind==MapperSymbol.Kind.READ_ONLY_MAP && s.name.isEmpty()) immutableMaps.add(site.unit());
            if (s.kind==MapperSymbol.Kind.MAPPER_PARENT && !s.name.isEmpty() &&
                    mapperParents.putIfAbsent(s.name,s.owner)!=null) duplicateTypes.add(s.name);
        }
        // Validate a complete, bounded parent chain once per interface, including
        // the segment above a local override. Missing or cyclic roots are not proof.
        Set<String> branching=new HashSet<>();
        Set<String> mapperTypes=new HashSet<>(mapperParents.keySet());
        for (String child:mapperParents.keySet()) {
            checkpoint();
            String current=child;
            for (int depth=0;!current.isEmpty();depth++) {
                if (depth>MAX_PARENT_LINKS || duplicateTypes.contains(current) || !mapperParents.containsKey(current)) {
                    duplicateTypes.add(child);
                    break;
                }
                Site descriptor=declarations.get(current);
                if (descriptor!=null && descriptor.symbol.directBases().size()>1) branching.add(child);
                current=mapperParents.get(current);
            }
        }
        mapperParents.values().removeIf(String::isEmpty);
        Set<String> mapperDeclarations=new HashSet<>();
        declarations.keySet().removeAll(duplicateTypes);
        NominalTypes nominalTypes=new NominalTypes(declarations);
        Set<String> recordTypes=new HashSet<>();
        declarations.forEach((name,site)->{
            if (site.symbol.kind==MapperSymbol.Kind.RECORD_TYPE) recordTypes.add(name);
        });
        Map<List<String>,Set<String>> records=new HashMap<>();
        Map<String,Set<String>> statementRecords=new HashMap<>();
        Map<String,Map<String,String>> nestedFields=new HashMap<>();
        Map<String,Map<String,Set<String>>> parameterTypes=new HashMap<>();
        Map<String,Set<Map<String,String>>> aliases=new HashMap<>();
        // A mapper interface is a caller contract even when no invocation source was supplied.
        for (Site site:sites) {
            checkpoint();
            MapperSymbol method=site.symbol;
            if (method.kind==MapperSymbol.Kind.READ_ONLY_MAP && !method.name.isEmpty())
                records.computeIfAbsent(site.unit(),ignored->new HashSet<>()).add(method.name);
            if (method.inputDeclaration() && !method.name.isEmpty())
                inputDeclarations.computeIfAbsent(method.inputKey(),k->new JavaInputs(nominalTypes)).add(site);
            if (method.kind==MapperSymbol.Kind.CALL && "mybatis".equals(method.framework)) {
                aliases.computeIfAbsent(method.name,key->new HashSet<>()).add(Collections.emptyMap());
                continue;
            }
            if (method.dtoDeclaration() && declarations.containsKey(method.name))
                method.nestedTypes((property,type)->nestedFields.computeIfAbsent(method.name,k->new HashMap<>())
                        .merge(property,type,(a,b)->a.equals(b)?a:""));
            if (method.kind!=MapperSymbol.Kind.MAPPER_METHOD || duplicateTypes.contains(method.declaringType())) continue;
            mapperDeclarations.add(method.name);
            if (method.singleScalar()) scalarDeclarations.add(method.name);
            method.nestedTypes((property,type)->parameterTypes.computeIfAbsent(method.name,k->new HashMap<>())
                    .computeIfAbsent(property,k->new HashSet<>()).add(type));
            aliases.computeIfAbsent(method.name,key->new HashSet<>()).add(method.outputAliases());
            Set<String> roots=method.declaredRecordRoots(recordTypes);
            if (!roots.isEmpty()) statementRecords.computeIfAbsent(MapperSymbol.statementKey("mybatis",method.name),
                    ignored->new HashSet<>()).addAll(roots);
        }
        resultOwners.clear();
        resultEntities.clear();
        resultConstructors.clear();
        for (Site site:sites) {
            checkpoint();
            if (site.symbol.kind!=MapperSymbol.Kind.JPA_RESULT_MAP && !site.symbol.inlineResult()) continue;
            for (String type:site.symbol.entityTargets()) {
                checkpoint();
                Site declaration=declarations.get(type);
                if (declaration!=null) {
                    resultOwners.putIfAbsent(type,declaration);
                    resultEntities.putIfAbsent(type,declaration.symbol);
                }
            }
            site.symbol.resultTargets((type,key)->{
                if (duplicateTypes.contains(type) || resultConstructors.containsKey(key)) return;
                JavaInputs inputs=inputDeclarations.get(key);
                if (inputs==null || inputs.ambiguous || inputs.first==null) return;
                resultOwners.putIfAbsent(type,inputs.first);
                resultConstructors.put(key,inputs.overloads==null?Collections.singletonList(inputs.first.symbol):
                        new ArrayList<>(inputs.overloads.values()));
            });
        }
        mapperTypes.removeAll(duplicateTypes);
        linkJavaInputs(inputDeclarations,duplicateTypes,mapperParents,records,aliases,nominalTypes,branching,mapperTypes);
        // Even invalid parent chains above were needed to protect affected SQL.
        // They must not supply output properties to declaration-only lookups.
        mapperParents.keySet().removeAll(duplicateTypes);
        // Publish closed parent sets once, before parallel mapper reads. The
        // mutable dispatch cache belongs only to the single indexing pass.
        Map<String,Set<String>> outputParents=new HashMap<>();
        for (String child:branching) {
            checkpoint();
            Set<String> bases=nominalTypes.ancestors(child);
            outputParents.put(child,bases!=null && mapperTypes.contains(child) && mapperTypes.containsAll(bases)?
                    bases:Collections.emptySet());
        }
        if (exceeded) {
            // A partially expanded DTO or inherited mapper is not evidence
            // for other callers, output aliases, or a databaseId selection.
            overflow();
            definitions.clear();
            legacyStatements.clear();
            producers.clear();
            ambiguousCalls.clear();
            resultOwners.clear();
            resultEntities.clear();
            resultConstructors.clear();
            return NO_INPUT_EVIDENCE;
        }
        Set<String> unresolvedCalls=new HashSet<>();
        DynamicTargets dynamic=new DynamicTargets();
        for (Site site:sites) {
            checkpoint();
            if (site.symbol.kind==MapperSymbol.Kind.MAPPER_INVOCATION) unresolvedCalls.add(site.symbol.lookupKey());
            else if (site.symbol.kind==MapperSymbol.Kind.CALL && site.symbol.name.isEmpty()) dynamic.record(site.symbol);
        }
        Map<String,Site> routed=new HashMap<>();
        routes.forEach((statement,ids)->{
            checkpoint();
            String key=MapperSymbol.statementKey("mybatis",statement);
            List<Site> candidates=definitions.getOrDefault(key,Collections.emptyList());
            Site selected=chooseDatabaseId(candidates,ids);
            if (selected!=null) {
                routed.put(statement,selected);
                definitions.put(key,Collections.singletonList(selected));
                for (Site candidate:candidates) if (candidate!=selected)
                    inactive.computeIfAbsent(candidate.file,ignored->new HashSet<>()).add(candidate.symbol.declarationOffset);
            }
        });
        for (Site site:sites) {
            checkpoint();
            MapperSymbol s=site.symbol;
            if (s.kind!=MapperSymbol.Kind.CALL || s.name.isEmpty()) continue;
            List<Site> targets=matches(site);
            if (targets.size()!=1) continue;
            MapperSymbol target=targets.get(0).symbol;
            String resolvedKey=target.lookupKey();
            // A dynamic call has no complete argument contract. Do not
            // lend the capacities of known callers to any reachable ID.
            if (dynamic.contains(target)) unresolvedCalls.add(resolvedKey);
            Map<String,Site> inputs=producers.get(Arrays.asList(site.file,s.owner));
            if (immutableMaps.contains(site.unit()) || inputs!=null && inputs.containsKey(MapperSymbol.SINGLE_SCALAR))
                readOnlyOutputs.add(resolvedKey);
            Set<String> roots=records.get(site.unit());
            if (roots!=null) statementRecords.computeIfAbsent(resolvedKey,ignored->new HashSet<>()).addAll(roots);
            if (!unresolvedCalls.contains(resolvedKey)) {
                Map<String,CallerCapacity> common=capacities.get(resolvedKey);
                if (common==null) {
                    Map<String,CallerCapacity> initial=new HashMap<>();
                    if (inputs!=null) inputs.forEach((property,input)->{
                        CallerCapacity value=CallerCapacity.read(input);
                        if (value!=null) initial.put(property,value);
                    });
                    capacities.put(resolvedKey,initial);
                } else CallerCapacity.intersect(common,inputs);
            }
            if (inputs==null) continue;
            Map<String,EnumSet<MapperSymbol.ValueType>> actual=byStatement.computeIfAbsent(resolvedKey,k->new HashMap<>());
            inputs.forEach((property,input)->actual.computeIfAbsent(property,k->EnumSet.noneOf(MapperSymbol.ValueType.class)).add(input.symbol.valueType));
        }
        return new MapperXml.Inputs() {
            private String declaredStatement(String statement) {
                if (statement==null || mapperDeclarations.contains(statement)) return statement;
                int dot=statement.lastIndexOf('.');
                if (dot<=0) return statement;
                String owner=statement.substring(0,dot),method=statement.substring(dot);
                Set<String> branches=outputParents.get(owner);
                if (branches!=null) {
                    if (branches.isEmpty()) return null;
                    String found=null;
                    for (String base:branches) {
                        String candidate=base+method;
                        if (!mapperDeclarations.contains(candidate)) continue;
                        // A generated-key or OUT destination must not borrow
                        // another parent's parameter names or mutable fields.
                        if (found!=null) return null;
                        found=candidate;
                    }
                    return found==null?statement:found;
                }
                for (int depth=0;depth<MAX_PARENT_LINKS;depth++) {
                    owner=mapperParents.get(owner);
                    if (owner==null) break;
                    String inherited=owner+method;
                    if (mapperDeclarations.contains(inherited)) return inherited;
                }
                return statement;
            }

            @Override public Set<Map<String,String>> outputAliases(String statement) {
                Set<Map<String,String>> names=aliases.get(statement);
                String declared=declaredStatement(statement);
                if (!Objects.equals(declared,statement)) {
                    // A direct SqlSession call has no proxy aliases. Keep that
                    // alternative alongside the inherited mapper declaration.
                    Set<Map<String,String>> inherited=aliases.get(declared);
                    if (names==null) names=inherited;
                    else if (inherited!=null && !names.containsAll(inherited)) {
                        names=new HashSet<>(names);
                        names.addAll(inherited);
                    }
                }
                if (names==null || names.size()==1 && names.contains(Collections.emptyMap())) return Collections.emptySet();
                return Collections.unmodifiableSet(names);
            }
            @Override public boolean readOnlyOutput(String statement) {
                String declared=declaredStatement(statement);
                return declared==null || readOnlyOutputs.contains(MapperSymbol.statementKey("mybatis",statement)) ||
                        scalarDeclarations.contains(declared);
            }
            @Override public boolean readOnlyOutput(String statement,String property) {
                if (readOnlyOutput(statement)) return true;
                if (property==null) return false;
                Set<String> roots=statementRecords.get(MapperSymbol.statementKey("mybatis",statement));
                int split=property.lastIndexOf('.');
                String path=split<0?"":property.substring(0,split);
                if (roots!=null && roots.contains(path)) return true;
                String declared=declaredStatement(statement);
                if (!Objects.equals(statement,declared)) {
                    roots=statementRecords.get(MapperSymbol.statementKey("mybatis",declared));
                    if (roots!=null && roots.contains(path)) return true;
                }
                return receiverConflict(declared,property,null,null);
            }

            @Override public boolean outputTypeConflict(String statement,String property,JDBCType jdbc) {
                return receiverConflict(declaredStatement(statement),property,jdbc,null);
            }

            private boolean receiverConflict(String declared,String property,JDBCType jdbc,SqlPlan generated) {
                if (declared==null || property==null || property.length()>512) return true;
                int split=property.lastIndexOf('.');
                if (split<0 && jdbc==null && generated==null) return false;
                Map<String,Set<String>> parameters=parameterTypes.get(declared);
                if (parameters==null) return false;
                // Walk only the requested destination. A recursive DTO graph
                // cannot expand a path beyond the supplied property components.
                String[] parts=split<0?new String[0]:property.substring(0,split).split("[.]",-1);
                String field=property.substring(split+1);
                for (int start=0;start<=Math.min(1,parts.length);start++) {
                    Set<String> types=parameters.get(start==0?"":parts[0]);
                    if (types==null) continue;
                    for (String type:types) {
                        String owner=type;
                        for (int i=start;i<parts.length && owner!=null;i++)
                            owner=nestedFields.getOrDefault(owner,Collections.emptyMap()).get(parts[i]);
                        if (owner==null) continue;
                        if (recordTypes.contains(owner)) return true;
                        Site destination=declarations.get(owner);
                        if (destination!=null && (jdbc!=null || generated!=null) &&
                                destination.symbol.outputMismatch(field,jdbc,generated)) return true;
                    }
                }
                return false;
            }
            @Override public boolean generatedKeyConflict(String statement,String property,io.utililabs.jsm.sql.SqlPlan plan) {
                if (receiverConflict(declaredStatement(statement),property,null,plan)) return true;
                Map<String,EnumSet<MapperSymbol.ValueType>> properties=byStatement.get(MapperSymbol.statementKey("mybatis",statement));
                if (properties==null || !properties.containsKey(property)) return false;
                for (MapperSymbol.ValueType type:properties.get(property)) {
                    String getter;
                    switch (type) {
                        case BYTE: getter="getByte"; break;
                        case SHORT: getter="getShort"; break;
                        case INTEGER: getter="getInt"; break;
                        case LONG: getter="getLong"; break;
                        case DECIMAL: getter="getBigDecimal"; break;
                        case JAVA_NULL: continue;
                        default: return true;
                    }
                    if (!plan.verifiesKeyRead(null,getter)) return true;
                }
                return false;
            }
            private BindContract capacity(String framework,String statement,String property,JDBCType expected) {
                CallerCapacity value=inputFor(capacities.getOrDefault(MapperSymbol.statementKey(framework,statement),
                        Collections.emptyMap()),property);
                return value==null?null:value.forHandler(expected);
            }
            @Override public boolean hasNamedInput(String statement,String property) {
                // Only the intersection of all resolved calls can establish a
                // statement parameter. A scalar fallback is not a named root.
                String key=MapperSymbol.statementKey("mybatis",statement);
                return !exceeded && definitions.getOrDefault(key,Collections.emptyList()).size()==1 &&
                        !byStatement.getOrDefault(key,Collections.emptyMap()).containsKey(MapperSymbol.SINGLE_SCALAR) &&
                        !MapperSymbol.SINGLE_SCALAR.equals(property) &&
                        capacities.getOrDefault(key,Collections.emptyMap()).containsKey(property);
            }
            @Override public BindContract inputCapacity(boolean legacy,String statement,String property,JDBCType handler) {
                if (handler==null) return null;
                return capacity(legacy?"ibatis":"mybatis",statement,property,handler);
            }
            @Override public BindContract characterCapacity(String statement,String property) {
                return capacity("mybatis",statement,property,java.sql.JDBCType.VARCHAR);
            }
            @Override public BindContract decimalCapacity(String statement,String property) {
                return capacity("mybatis",statement,property,java.sql.JDBCType.DECIMAL);
            }
            @Override public BindContract legacyDecimalCapacity(String statement,String property) {
                return capacity("ibatis",statement,property,java.sql.JDBCType.DECIMAL);
            }
            @Override public boolean conflicts(String statement,String property,MapperSymbol.ValueType expected) {
                return conflict("mybatis",statement,property,expected);
            }
            @Override public boolean legacyConflicts(String statement,String property,MapperSymbol.ValueType expected) {
                return conflict("ibatis",statement,property,expected);
            }
            private boolean conflict(String framework,String statement,String property,MapperSymbol.ValueType expected) {
                Map<String,EnumSet<MapperSymbol.ValueType>> actual=byStatement.get(MapperSymbol.statementKey(framework,statement));
                if (actual==null) return false;
                Set<MapperSymbol.ValueType> named=actual.get(property);
                Set<MapperSymbol.ValueType> scalar=scalarSlot(property)?actual.get(MapperSymbol.SINGLE_SCALAR):null;
                return named!=null && named.stream().anyMatch(type->type.conflicts(expected)) ||
                        scalar!=null && scalar.stream().anyMatch(type->type.conflicts(expected));
            }
            @Override public Integer collectionBound(String statement,String collection) {
                return bound("mybatis","ibatis",statement,collection);
            }
            @Override public Integer legacyCollectionBound(String statement,String collection) {
                return bound("ibatis","mybatis",statement,collection);
            }
            @Override public MapperXml.DatabaseIds databaseIds(String statement) {
                return routed.containsKey(statement)?routes.get(statement):null;
            }
            @Override public boolean selectsDatabaseId(String statement,String databaseId) {
                Site selected=routed.get(statement);
                return selected!=null && Objects.equals(selected.symbol.databaseId,databaseId);
            }
            private Integer bound(String framework,String other,String statement,String collection) {
                if (exceeded || definitions.getOrDefault(MapperSymbol.statementKey(framework,statement),Collections.emptyList()).size()!=1 ||
                        definitions.containsKey(MapperSymbol.statementKey(other,statement))) return null;
                return bounds.getOrDefault(statement,Collections.emptyMap()).get(collection);
            }
        };
    }

    /** Only complete, acyclic source hierarchies can exclude a more specific overload. */
    private static final class NominalTypes {
        private final Map<String,Site> declarations;
        private final Map<String,Set<String>> resolved=new HashMap<>();

        NominalTypes(Map<String,Site> declarations) { this.declarations=declarations; }

        Set<String> ancestors(String name) {
            if (!declarations.containsKey(name)) return null;
            if (resolved.containsKey(name)) return resolved.get(name);
            Set<String> bases=new HashSet<>();
            boolean complete=collect(name,new HashSet<>(),bases);
            resolved.put(name,complete?bases:null);
            return complete?bases:null;
        }

        private boolean collect(String name,Set<String> path,Set<String> bases) {
            Site declaration=declarations.get(name);
            if (declaration==null || !path.add(name) || path.size()>MAX_PARENT_LINKS) return false;
            for (String parent:declaration.symbol.directBases()) {
                if (path.contains(parent)) return false;
                if (bases.add(parent) && (bases.size()>MAX_PARENT_LINKS || !collect(parent,path,bases))) return false;
            }
            path.remove(name);
            return true;
        }

        // Missing parents and cycles invalidate dispatch, but their known
        // identifiers still delimit which mapper statements can be affected.
        Set<String> reachableParents(String name) {
            Set<String> closure=ancestors(name);
            if (closure!=null) return closure;
            Set<String> found=new LinkedHashSet<>();
            Deque<String> pending=new ArrayDeque<>();
            pending.add(name);
            while (!pending.isEmpty()) {
                Site current=declarations.get(pending.removeFirst());
                if (current==null) continue;
                for (String base:current.symbol.directBases()) {
                    if (base.isEmpty() || base.equals(name) || !found.add(base)) continue;
                    if (found.size()>MAX_PARENT_LINKS) return null;
                    pending.addLast(base);
                }
            }
            return found;
        }

        boolean widens(String from,String to) {
            if (!from.startsWith("@") || !to.startsWith("@")) return false;
            Set<String> bases=ancestors(from.substring(1));
            return bases!=null && bases.contains(to.substring(1));
        }
    }

    /** One name and arity. Never pick a winner by declaration order or observed runtime values. */
    private static final class JavaInputs {
        private static final int MAX_OVERLOADS=64;
        private final NominalTypes nominalTypes;
        private boolean unresolvedType;

        JavaInputs(NominalTypes nominalTypes) { this.nominalTypes=nominalTypes; }

        private boolean knownSignature(String signature) {
            if (signature.indexOf('@')<0) return true;
            for (String type:signature.split(",",-1))
                if (type.startsWith("@") && nominalTypes.ancestors(type.substring(1))==null) return false;
            return true;
        }

        private Site first;
        private Map<String,MapperSymbol> overloads;
        private boolean ambiguous;

        void add(Site site) {
            unresolvedType|=!knownSignature(site.symbol.javaSignature);
            if (first==null) { first=site; return; }
            if (ambiguous) return;
            if (!first.file.equals(site.file) || first.symbol.javaSignature.isEmpty() ||
                    site.symbol.javaSignature.isEmpty()) { ambiguous=true; return; }
            if (overloads==null) {
                overloads=new HashMap<>();
                overloads.put(first.symbol.javaSignature,first.symbol);
            }
            ambiguous=overloads.size()>=MAX_OVERLOADS || overloads.putIfAbsent(site.symbol.javaSignature,site.symbol)!=null;
        }

        // Child declarations override a matching signature; different parent
        // signatures still take part in Java overload selection.
        void inherit(JavaInputs level) {
            unresolvedType|=level.unresolvedType;
            if (ambiguous || level.ambiguous) {
                ambiguous=true;
                return;
            }
            if (first==null) {
                first=level.first;
                if (level.overloads!=null) overloads=new HashMap<>(level.overloads);
                return;
            }
            if (first.symbol.javaSignature.isEmpty() || level.first.symbol.javaSignature.isEmpty()) {
                if (!first.symbol.exactSignature(level.first.symbol)) ambiguous=true;
                return;
            }
            if (overloads==null) {
                overloads=new HashMap<>();
                overloads.put(first.symbol.javaSignature,first.symbol);
            }
            if (level.overloads==null) overloads.putIfAbsent(level.first.symbol.javaSignature,level.first.symbol);
            else level.overloads.forEach(overloads::putIfAbsent);
            if (overloads.size()>MAX_OVERLOADS) ambiguous=true;
        }

        // JLS 15.12.2: any strictly applicable method excludes all loose
        // invocations. Widening followed by boxing is not a Java conversion.
        private int phase(String[] actual,String[] formal) {
            if (actual.length!=formal.length) return -1;
            int phase=0;
            for (int i=0;i<actual.length;i++) {
                if (MapperSymbol.InvocationType.strict(actual[i],formal[i]) ||
                        nominalTypes.widens(actual[i],formal[i])) continue;
                if (MapperSymbol.InvocationType.loose(actual[i],formal[i])) phase=1;
                else return -1;
            }
            return phase;
        }

        MapperSymbol select(MapperSymbol source) {
            if (ambiguous || first==null) return null;
            String signature=source.javaSignature;
            if (overloads==null) {
                String formal=first.symbol.javaSignature;
                if (formal.isEmpty() || signature.isEmpty() || formal.equals(signature)) return first.symbol;
                return phase(signature.split(",",-1),formal.split(",",-1))<0?null:first.symbol;
            }
            if (unresolvedType || !knownSignature(signature)) return null;
            MapperSymbol exact=overloads.get(signature);
            if (exact!=null || signature.isEmpty()) return exact;
            String[] actual=signature.split(",",-1);
            String[] best=null;
            int selectedPhase=2;
            List<String[]> applicable=new ArrayList<>();
            for (String key:overloads.keySet()) {
                String[] formal=key.split(",",-1);
                int cost=phase(actual,formal);
                if (cost<0 || cost>selectedPhase) continue;
                if (cost<selectedPhase) {
                    applicable.clear();
                    best=null;
                    selectedPhase=cost;
                }
                applicable.add(formal);
                if (best==null || phase(formal,best)==0) best=formal;
            }
            // Compare whole declarations. A common subtype encountered last
            // can dominate two incomparable candidates seen earlier.
            if (best==null) return null;
            for (String[] other:applicable) if (other!=best && phase(best,other)!=0) return null;
            return overloads.get(String.join(",",best));
        }
    }

    private static final class MapperTarget {
        final MapperSymbol method;
        final String route;
        MapperTarget(MapperSymbol method,String route) { this.method=method; this.route=route; }
    }

    private MapperTarget branchTarget(MapperSymbol source,Map<String,JavaInputs> types,
                                      NominalTypes hierarchy,Set<String> mapperTypes) {
        String child=source.declaringType();
        Set<String> ancestors=hierarchy.ancestors(child);
        MapperTarget unresolved=new MapperTarget(null,null);
        if (ancestors==null || !mapperTypes.containsAll(ancestors)) return unresolved;
        // A diamond contributes the common declaration once. Independent
        // parents with equal signatures may give parameters different names.
        List<String> owners=new ArrayList<>();
        owners.add(child);
        owners.addAll(ancestors);
        owners.sort(Comparator.comparingInt((String name)->hierarchy.ancestors(name).size()).reversed());
        JavaInputs visible=new JavaInputs(hierarchy);
        Map<String,String> origins=new HashMap<>();
        for (String owner:owners) {
            JavaInputs level=types.get(source.onMapper(owner).inputKey());
            if (level==null) continue;
            if (level.ambiguous || level.first==null) return unresolved;
            Collection<String> signatures=level.overloads==null?
                    Collections.singleton(level.first.symbol.javaSignature):level.overloads.keySet();
            for (String signature:signatures) {
                String prior=origins.putIfAbsent(signature,owner);
                if (prior!=null && !hierarchy.ancestors(prior).contains(owner)) return unresolved;
            }
            visible.inherit(level);
            if (visible.ambiguous) return unresolved;
        }
        MapperSymbol selected=visible.first==null?null:visible.select(source);
        if (selected==null) return unresolved;
        String declaring=selected.declaringType();
        String route=null;
        for (String owner:owners) {
            if (!owner.equals(declaring) && !hierarchy.ancestors(owner).contains(declaring)) continue;
            if (!definitions.containsKey(source.onMapper(owner).lookupKey())) continue;
            if (route==null) route=owner;
            else if (!hierarchy.ancestors(route).contains(owner)) return unresolved;
        }
        return new MapperTarget(selected,route==null?child:route);
    }

    private MapperTarget inheritedTarget(MapperSymbol source,Map<String,JavaInputs> types,Map<String,String> parents,
                                          NominalTypes nominalTypes) {
        JavaInputs visible=new JavaInputs(nominalTypes);
        String route=null;
        Map<String,String> endpoints=new HashMap<>();
        MapperSymbol current=source;
        for (int depth=0;;depth++) {
            checkpoint();
            if (depth>MAX_PARENT_LINKS) return new MapperTarget(null,route);
            String owner=current.declaringType();
            if (route==null && definitions.containsKey(current.lookupKey())) route=owner;
            JavaInputs level=types.get(current.inputKey());
            if (level!=null) {
                visible.inherit(level);
                endpoints.put(owner,route==null?source.declaringType():route);
            }
            String parent=parents.get(owner);
            if (parent==null) break;
            current=source.onMapper(parent);
            if (current.name.isEmpty() || !parent.equals(current.declaringType())) return new MapperTarget(null,route);
        }
        MapperSymbol method=visible.first==null?null:visible.select(source);
        return new MapperTarget(method,method==null?route:endpoints.get(method.declaringType()));
    }

    private void linkJavaInputs(Map<String,JavaInputs> types,Set<String> duplicateTypes,Map<String,String> parents,
                                Map<List<String>,Set<String>> records,Map<String,Set<Map<String,String>>> aliases,
                                NominalTypes nominalTypes,Set<String> branching,Set<String> mapperTypes) {
        Map<List<String>,MapperTarget> inherited=new HashMap<>();
        int resolved=0;
        long derivedUnits=0;
        // Replace the ordered index only after every call has been resolved.
        // Removing helpers from the middle of an ArrayList shifts all later sites.
        List<Site> linked=new ArrayList<>(sites.size());
        for (Site site:sites) {
            checkpoint();
            int position=linked.size();
            linked.add(site);
            MapperSymbol source=site.symbol;
            if (source.kind!=MapperSymbol.Kind.DTO_ARGUMENT && source.kind!=MapperSymbol.Kind.MAPPER_ARGUMENT &&
                    source.kind!=MapperSymbol.Kind.MAPPER_INVOCATION) continue;
            if (duplicateTypes.contains(source.declaringType())) {
                // An invalid hierarchy cannot supply arguments. Still protect the
                // nearest SQL definition, including any otherwise valid callers.
                if (source.kind==MapperSymbol.Kind.MAPPER_INVOCATION && !definitions.containsKey(source.lookupKey())) {
                    String base=parents.get(source.declaringType());
                    for (int depth=0;base!=null && depth<MAX_PARENT_LINKS;depth++) {
                        MapperSymbol inheritedCall=source.onMapper(base);
                        if (definitions.containsKey(inheritedCall.lookupKey())) {
                            linked.set(position,new Site(site.file,inheritedCall,site.at[0],site.at[1]));
                            break;
                        }
                        base=parents.get(base);
                    }
                }
                continue;
            }
            String statement=source.name;
            MapperSymbol declaration;
            if (source.kind!=MapperSymbol.Kind.DTO_ARGUMENT && branching.contains(source.declaringType())) {
                List<String> key=Arrays.asList(source.inputKey(),source.javaSignature);
                MapperTarget match=inherited.get(key);
                if (match==null) {
                    match=branchTarget(source,types,nominalTypes,mapperTypes);
                    inherited.put(key,match);
                }
                declaration=match.method;
                if (declaration==null) {
                    if (source.kind!=MapperSymbol.Kind.MAPPER_INVOCATION) continue;
                    // An unresolved call invalidates every reachable SQL vote,
                    // even if a separate caller supplied a complete capacity.
                    Set<String> ancestors=nominalTypes.reachableParents(source.declaringType());
                    if (ancestors==null) { exceeded=true; return; }
                    for (String base:ancestors) {
                        MapperSymbol alternate=source.onMapper(base);
                        if (!definitions.containsKey(alternate.lookupKey())) continue;
                        derivedUnits+=alternate.referenceTextUnits();
                        if (++resolved>MAX_SITES || derivedUnits>MapperSymbol.MAX_TEXT_UNITS) { exceeded=true; return; }
                        linked.add(new Site(site.file,alternate,site.at[0],site.at[1]));
                    }
                    continue;
                }
                statement=source.onMapper(match.route).name;
                source=source.onMapper(declaration.declaringType());
            } else if (source.kind!=MapperSymbol.Kind.DTO_ARGUMENT && parents.containsKey(source.declaringType())) {
                List<String> key=Arrays.asList(source.inputKey(),source.javaSignature);
                MapperTarget match=inherited.get(key);
                if (match==null) {
                    match=inheritedTarget(source,types,parents,nominalTypes);
                    inherited.put(key,match);
                }
                declaration=match.method;
                if (declaration==null) {
                    if (source.kind==MapperSymbol.Kind.MAPPER_INVOCATION && match.route!=null)
                        linked.set(position,new Site(site.file,source.onMapper(match.route),site.at[0],site.at[1]));
                    continue;
                }
                statement=source.onMapper(match.route).name;
                source=source.onMapper(declaration.declaringType());
            } else {
                JavaInputs candidates=types.get(source.inputKey());
                if (candidates==null) continue;
                declaration=candidates.select(source);
                if (declaration==null) continue;
            }
            if (source.kind==MapperSymbol.Kind.MAPPER_INVOCATION) {
                if (source.invokesJavaHelper(declaration)) { linked.remove(position); continue; }
                MapperSymbol call=source.resolveInvocation(declaration,statement);
                if (call!=null) {
                    linked.set(position,new Site(site.file,call,site.at[0],site.at[1]));
                    if (statement.equals(declaration.name)) continue;
                    aliases.computeIfAbsent(statement,key->new HashSet<>()).add(declaration.outputAliases());
                }
                continue;
            }
            Set<String> roots=new HashSet<>();
            List<MapperSymbol> bindings=resolveInputs(source,declaration,types,duplicateTypes,roots,0);
            if (!roots.isEmpty()) records.computeIfAbsent(site.unit(),ignored->new HashSet<>()).addAll(roots);
            for (MapperSymbol binding:bindings) {
                derivedUnits+=binding.referenceTextUnits();
                if (++resolved>MAX_SITES || derivedUnits>MapperSymbol.MAX_TEXT_UNITS) { exceeded=true; return; }
                registerInput(new Site(site.file,binding,site.at[0],site.at[1]));
            }
        }
        sites.clear();
        sites.addAll(linked);
    }

    private static List<MapperSymbol> resolveInputs(MapperSymbol source,MapperSymbol declaration,
            Map<String,JavaInputs> types,Set<String> duplicates,Set<String> roots,int depth) {
        if (declaration.kind==MapperSymbol.Kind.RECORD_TYPE) roots.add("");
        MapperSymbol child=source.nestedInput;
        if (child==null) return source.resolveInputs(declaration);
        if (depth>MapperSymbol.NESTED_DEPTH || duplicates.contains(child.declaringType())) return Collections.emptyList();
        JavaInputs candidates=types.get(child.inputKey());
        MapperSymbol dto=candidates==null?null:candidates.select(child);
        if (dto==null) return Collections.emptyList();
        Set<String> nested=new HashSet<>();
        List<MapperSymbol> values=resolveInputs(child,dto,types,duplicates,nested,depth+1);
        return source.nest(declaration,values,nested,roots);
    }

    private static Site chooseDatabaseId(List<Site> candidates,MapperXml.DatabaseIds ids) {
        Map<String,Site> byDatabase=new HashMap<>();
        for (Site site:candidates)
            if (site.symbol.declarationOffset<0 || byDatabase.putIfAbsent(site.symbol.databaseId,site)!=null) return null;
        Site fallback=byDatabase.get(null);
        // MyBatis resolves the vendor pass before the generic pass within each resource.
        if (fallback!=null && candidates.stream().anyMatch(site->!site.file.equals(fallback.file))) return null;
        Site source=byDatabase.getOrDefault(ids.source,fallback);
        Site target=byDatabase.get(ids.target);
        return target==null || target==source?source:null;
    }

    private boolean inactive(Site site) {
        return site.symbol.declarationOffset>=0 &&
                inactive.getOrDefault(site.file,Collections.emptySet()).contains(site.symbol.declarationOffset);
    }

    // Disjoint prefixes allow one ordered lookup per statement, even
    // when many dynamic calls share the same mapper namespace.
    private static void addPrefix(NavigableSet<String> prefixes,String prefix) {
        String enclosing=prefixes.floor(prefix);
        if (enclosing!=null && prefix.startsWith(enclosing)) return;
        for (Iterator<String> it=prefixes.tailSet(prefix,true).iterator();it.hasNext();) {
            if (!it.next().startsWith(prefix)) break;
            it.remove();
        }
        prefixes.add(prefix);
    }

    private static final class DynamicTargets {
        private final Map<String,NavigableSet<String>> families=new HashMap<>();

        void record(MapperSymbol call) {
            NavigableSet<String> prefixes=families.computeIfAbsent(call.framework,ignored->new TreeSet<>());
            for (String prefix:call.queryPrefixes()) addPrefix(prefixes,prefix);
        }

        boolean contains(MapperSymbol statement) {
            NavigableSet<String> prefixes=families.get(statement.framework);
            return reachable(prefixes,statement.name) ||
                    "ibatis".equals(statement.framework) && reachable(prefixes,statement.owner);
        }
    }

    private static boolean reachable(NavigableSet<String> prefixes,String name) {
        if (prefixes==null) return false;
        String prefix=prefixes.floor(name);
        return prefix!=null && name.startsWith(prefix);
    }

    List<MigrationResult.Reference> resolve(List<MigrationResult.Entry> entries,Consumer<Diagnostic> diagnostics,
                                           Map<String,String> sourceContracts,Map<List<String>,String> statementContracts,
                                           SourceScope scope) {
        SqlEngine.checkAnalysisCancellation();
        if (exceeded) {
            diagnostics.accept(new Diagnostic("REFERENCE_INDEX_LIMIT","<scope>","","",0));
            protectIncomplete(entries,Collections.emptySet());
            return new ArrayList<>();
        }
        Map<List<String>,List<Site>> bindings=new HashMap<>();
        Set<List<String>> blocked=new TreeSet<>(Comparator.<List<String>,String>comparing(k->k.get(0)).thenComparing(k->k.get(1)));
        Set<String> failedFiles=new HashSet<>(),callers=new HashSet<>();
        for (MigrationResult.Entry entry:entries) {
            checkpoint();
            if (entry.status.equals("FAILED") || entry.status.equals("REVIEW_REQUIRED") || entry.status.equals("INVALID_INPUT")) {
                blocked.add(Arrays.asList(entry.path,entry.queryId));
                if (entry.queryId.isEmpty()) failedFiles.add(entry.path);
            }
        }
        List<MigrationResult.Reference> links=new ArrayList<>();
        Map<List<String>,List<Site>> dependents=new HashMap<>();
        sites.sort(SITE_ORDER);
        resolveJpa(scope,diagnostics,blocked,callers,links,dependents);
        for (Site site:sites) {
            checkpoint();
            if (inactive(site)) continue;
            MapperSymbol s=site.symbol;
            List<String> owner=site.unit();
            if (failedFiles.contains(site.file)) blocked.add(owner);
            if (s.kind==MapperSymbol.Kind.BIND_USE)
                bindings.computeIfAbsent(owner,k->new ArrayList<>()).add(site);
        }
        DynamicTargets dynamicCalls=new DynamicTargets();
        Map<Site,Long> costs=new LinkedHashMap<>();
        for (Site call:sites) {
            checkpoint();
            if (call.symbol.kind!=MapperSymbol.Kind.CALL || inactive(call)) continue;
            if (call.symbol.name.isEmpty()) {
                dynamicCalls.record(call.symbol);
                continue;
            }
            List<Site> candidates=matches(call);
            if (candidates.size()!=1) continue;
            Site target=candidates.get(0);
            int width=bindings.getOrDefault(target.unit(),Collections.emptyList()).size();
            if (width>0) costs.merge(target,(long)width,Long::sum);
        }
        Set<Site> limited=limitedTargets(costs);
        Set<Site> reported=new HashSet<>();
        Set<String> unresolvedMethods=new HashSet<>();
        Set<List<String>> unresolvedCallSites=new HashSet<>();
        Map<List<String>,int[]> propagated=new LinkedHashMap<>();
        for (Site site:sites) {
            checkpoint();
            if (inactive(site)) continue;
            MapperSymbol s=site.symbol;
            if (s.input() || s.internalInput() || s.jpaReference()) continue;
            if (s.kind==MapperSymbol.Kind.MAPPER_INVOCATION) {
                List<String> caller=site.unit();
                if (unresolvedCallSites.add(caller))
                    diagnostics.accept(new Diagnostic("REFERENCE_MAPPER_METHOD_REQUIRED",site.file,s.owner,site.at,"",""));
                blocked.add(caller);
                if (unresolvedMethods.add(s.lookupKey())) {
                    for (Site target:definitions.getOrDefault(s.lookupKey(),Collections.emptyList())) {
                        checkpoint();
                        if (inactive(target)) continue;
                        List<String> unit=target.unit();
                        if (blocked.add(unit)) propagated.put(unit,target.at);
                    }
                }
                continue;
            }
            List<Site> matches=matches(site);
            if (s.declaration()) {
                if (s.kind==MapperSymbol.Kind.STATEMENT && dynamicCalls.contains(s) &&
                        blocked.add(site.unit()))
                    diagnostics.accept(new Diagnostic("REFERENCE_DYNAMIC_ID_REQUIRED",site.file,s.owner,site.at,"",""));
                if (matches.size()==1) continue;
            } else {
                callers.add(site.file);
                Site target=matches.size()==1?matches.get(0):null;
                if (matches.size()>1 && s.kind==MapperSymbol.Kind.CALL && "ibatis".equals(s.framework) &&
                        unresolvedMethods.add(s.lookupKey()))
                    for (Site candidate:matches) {
                        checkpoint();
                        if (blocked.add(candidate.unit()))
                            diagnostics.accept(new Diagnostic("REFERENCE_DECLARATION_CONFLICT",candidate.file,
                                    candidate.symbol.owner,candidate.at,"",""));
                    }
                List<MigrationResult.ParameterFlow> flows=new ArrayList<>();
                if (s.kind==MapperSymbol.Kind.INCLUDE && target!=null &&
                        !statementContracts.getOrDefault(site.unit(),sourceContracts.getOrDefault(site.file,""))
                                .equals(statementContracts.getOrDefault(target.unit(),sourceContracts.getOrDefault(target.file,"")))) {
                    blocked.add(site.unit());
                    blocked.add(target.unit());
                    diagnostics.accept(new Diagnostic("REFERENCE_SOURCE_PROFILE_CONFLICT",site.file,s.owner,site.at,"",""));
                }
                if (s.kind==MapperSymbol.Kind.CALL && target!=null) {
                    if (ambiguousCalls.contains(site.unit())) {
                        blocked.add(site.unit());
                        blocked.add(target.unit());
                        diagnostics.accept(new Diagnostic("REFERENCE_INPUT_CONFLICT",site.file,s.owner,site.at,"",""));
                    }
                    Map<String,Site> supplied=producers.getOrDefault(Arrays.asList(site.file,s.owner),Collections.emptyMap());
                    for (Site bind:bindings.getOrDefault(Arrays.asList(target.file,target.symbol.owner),Collections.emptyList())) {
                        if (limited.contains(target)) {
                            blocked.add(site.unit());
                            blocked.add(target.unit());
                            if (reported.add(target)) diagnostics.accept(new Diagnostic("REFERENCE_FLOW_LIMIT",
                                    target.file,target.symbol.owner,bind.at,"",""));
                            break;
                        }
                        checkpoint();
                        Site origin=inputFor(supplied,bind.symbol.parameter);
                        if (origin!=null) {
                            MapperSymbol.BindingSite physical=bind.symbol.bindingSite;
                            MigrationResult.ParameterFlow flow=new MigrationResult.ParameterFlow(origin.at,
                                    physical==null?bind.file:physical.path,
                                    physical==null?bind.at:new int[]{physical.line,physical.column},
                                    origin.symbol.flow+" → "+bind.symbol.flow,origin.symbol.year,bind.symbol.year,
                                    origin.symbol.valueType,bind.symbol.valueType);
                            flows.add(flow);
                            if (!flow.reviewCode.isEmpty()) {
                                blocked.add(site.unit());
                                blocked.add(target.unit());
                                diagnostics.accept(new Diagnostic(flow.reviewCode,site.file,s.owner,origin.at,"",flow.steps));
                            }
                        }
                    }
                }
                links.add(new MigrationResult.Reference(site.file,s.owner,s.kind.name(),site.at,matches.size(),
                        target==null?"":target.file,target==null?"":target.symbol.owner,flows));
                if (target!=null) {
                    dependents.computeIfAbsent(target.unit(),k->new ArrayList<>()).add(site);
                    if (s.kind==MapperSymbol.Kind.INCLUDE) dependents.computeIfAbsent(site.unit(),k->new ArrayList<>()).add(target);
                    continue;
                }
            }
            blocked.add(site.unit());
            diagnostics.accept(new Diagnostic(matches.size()>1?"REFERENCE_DECLARATION_CONFLICT":"REFERENCE_DECLARATION_REQUIRED",
                    site.file,s.owner,site.at,"",""));
        }
        Map<String,Set<List<String>>> groupUnits=new HashMap<>();
        for (Site site:sites) {
            checkpoint();
            if (fileGroups.containsKey(site.file) && !inactive(site))
                groupUnits.computeIfAbsent(site.file,k->new LinkedHashSet<>()).add(site.unit());
        }
        Map<List<String>,List<String>> representatives=new HashMap<>();
        Map<List<String>,List<List<String>>> peers=new HashMap<>();
        fragmentPeers.forEach((unit,adjacent)->peers.put(unit,new ArrayList<>(adjacent)));
        Set<List<String>> missing=new HashSet<>(fragmentPeers.keySet());
        for (MigrationResult.Entry entry:entries) {
            checkpoint();
            List<String> unit=Arrays.asList(entry.path,entry.queryId);
            if (!missing.isEmpty()) missing.remove(unit);
            if (failedFiles.contains(entry.path)) blocked.add(unit);
            if (fileGroups.containsKey(entry.path))
                groupUnits.computeIfAbsent(entry.path,k->new LinkedHashSet<>()).add(unit);
            if (entry.sharedGroup.isEmpty()) continue;
            // A star connects all owners of a shared edit in linear space, including overlapping groups.
            List<String> first=representatives.putIfAbsent(Arrays.asList(entry.path,entry.sharedGroup),unit);
            if (first!=null && !first.equals(unit)) connect(peers,first,unit);
        }
        // A failed container may have emitted only a file-level diagnostic.
        // Never approve the other side of an unpublished shared edit.
        for (List<String> absent:missing) {
            blocked.add(absent);
            propagated.put(absent,null);
        }
        // A locally verified edit withheld with its script is already protected.
        // Preserve its dependency diagnostic when a real producer or consumer fails.
        Set<List<String>> withheld=new HashSet<>(heldAllocations);
        Deque<List<String>> pending=new ArrayDeque<>(blocked);
        Set<Set<String>> expanded=Collections.newSetFromMap(new IdentityHashMap<>());
        while (!pending.isEmpty()) {
            checkpoint();
            List<String> failed=pending.removeFirst();
            for (List<String> unit:peers.getOrDefault(failed,Collections.emptyList())) {
                checkpoint();
                if (!blocked.add(unit) && (withheld.contains(failed) || !withheld.remove(unit))) continue;
                propagated.put(unit,null);
                pending.addLast(unit);
            }
            for (Site next:dependents.getOrDefault(failed,Collections.emptyList())) {
                checkpoint();
                if (!blocked.add(next.unit())) continue;
                propagated.put(next.unit(),next.at);
                pending.addLast(next.unit());
            }
            Set<String> group=fileGroups.get(failed.get(0));
            if (group!=null && expanded.add(group)) {
                for (String file:new TreeSet<>(group)) {
                    checkpoint();
                    for (List<String> unit:groupUnits.getOrDefault(file,Collections.emptySet())) {
                        checkpoint();
                        if (!blocked.add(unit)) continue;
                        propagated.put(unit,null);
                        pending.addLast(unit);
                    }
                }
            }
        }
        Map<List<String>,String> causes=new HashMap<>();
        Set<String> affectedFiles=new HashSet<>();
        for (List<String> unit:blocked) affectedFiles.add(unit.get(0));
        for (int i=0;i<entries.size();i++) {
            MigrationResult.Entry old=entries.get(i);
            checkpoint();
            List<String> unit=Arrays.asList(old.path,old.queryId);
            if (propagated.containsKey(unit)) {
                if (old.features.contains(SqlPlan.Feature.IDENTITY_ALLOCATION))
                    causes.put(unit,"IDENTITY_ALLOCATION");
                else if (old.features.contains(SqlPlan.Feature.SEQUENCE))
                    causes.put(unit,"SEQUENCE_SESSION");
                else if (old.features.contains(SqlPlan.Feature.TRANSACTION))
                    causes.put(unit,"TRANSACTION_SCOPE");
            }
            if (old.sourceLine>0 && propagated.containsKey(unit) && propagated.get(unit)==null)
                propagated.put(unit,new int[]{old.sourceLine,old.sourceColumn});
            boolean affected=failedFiles.contains(old.path) || blocked.contains(unit) ||
                    old.queryId.isEmpty() && affectedFiles.contains(old.path);
            if (affected)
                entries.set(i,old.withoutEdits("REVIEW_REQUIRED"));
            else if (old.status.equals("NO_SQL") && callers.contains(old.path))
                entries.set(i,old.withoutEdits("REFERENCE_USAGE"));
        }
        // A declaration can have a physical site even when its statement was never published.
        if (propagated.containsValue(null)) {
            for (Site site:sites) {
                checkpoint();
                List<String> unit=site.unit();
                if (propagated.containsKey(unit) && !inactive(site)) propagated.putIfAbsent(unit,site.at);
            }
        }
        propagated.forEach((unit,at)->{
            checkpoint();
            diagnostics.accept(new Diagnostic("REFERENCE_DEPENDENCY_BLOCKED",unit.get(0),unit.get(1),
                    at==null?new int[2]:at,causes.getOrDefault(unit,""),""));
        });
        return links;
    }

    // Reserve the whole call × receiver product for a declaration or none
    // of it. One large fan-out must not starve unrelated small queries.
    private Set<Site> limitedTargets(Map<Site,Long> costs) {
        long remaining=131072;
        if (costs.values().stream().mapToLong(Long::longValue).sum()<=remaining)
            return Collections.emptySet();
        List<Map.Entry<Site,Long>> ranked=new ArrayList<>(costs.entrySet());
        ranked.sort(Map.Entry.<Site,Long>comparingByValue().thenComparing(Map.Entry::getKey,SITE_ORDER));
        Set<Site> limited=new HashSet<>();
        for (Map.Entry<Site,Long> entry:ranked) {
            checkpoint();
            if (entry.getValue()>remaining) limited.add(entry.getKey());
            else remaining-=entry.getValue();
        }
        return limited;
    }

    private void resolveJpa(SourceScope scope,Consumer<Diagnostic> diagnostics,Set<List<String>> blocked,Set<String> callers,
                            List<MigrationResult.Reference> links,Map<List<String>,List<Site>> dependents) {
        Map<String,List<Site>> units=new LinkedHashMap<>(),managed=new HashMap<>(),named=new HashMap<>(),byClass=new HashMap<>();
        Map<List<String>,List<Site>> members=new HashMap<>();
        Map<String,List<Site>> byResource=new HashMap<>();
        Map<String,Site> xmlDocuments=new HashMap<>();
        Map<List<String>,List<Site>> localMappings=new HashMap<>();
        List<Site> resultUses=new ArrayList<>();
        List<Site> calls=new ArrayList<>();
        for (Site site:sites) {
            checkpoint();
            MapperSymbol symbol=site.symbol;
            switch (symbol.kind) {
                case JPA_UNIT:
                    if (!symbol.name.isEmpty()) units.computeIfAbsent(symbol.name,key->new ArrayList<>()).add(site);
                    break;
                case JPA_MANAGED_TYPE: managed.computeIfAbsent(symbol.name,key->new ArrayList<>()).add(site); break;
                case JPA_ENTITY: case JPA_MAPPING:
                    members.computeIfAbsent(site.unit(),key->new ArrayList<>()).add(site); break;
                case JPA_ORM_DOCUMENT:
                    Path document=scope==null?null:scope.resolveInput(site.file);
                    if (document!=null) xmlDocuments.put(document.toString(),site);
                    break;
                case JPA_QUERY: case JPA_RESULT_MAP: case JPA_RESULT_USE:
                    if (symbol.kind==MapperSymbol.Kind.JPA_RESULT_USE) resultUses.add(site);
                    if (symbol.name.isEmpty()) break;
                    if (symbol.kind==MapperSymbol.Kind.JPA_QUERY)
                        named.computeIfAbsent(symbol.name,key->new ArrayList<>()).add(site);
                    if (symbol.kind==MapperSymbol.Kind.JPA_RESULT_MAP)
                        localMappings.computeIfAbsent(Arrays.asList(site.file,symbol.name),key->new ArrayList<>()).add(site);
                    if (symbol.jpaLocation!=null) byClass.computeIfAbsent(symbol.jpaLocation,key->new ArrayList<>()).add(site);
                    else {
                        Path resource=scope==null?null:scope.resolveInput(site.file);
                        if (resource!=null) byResource.computeIfAbsent(resource.toString(),key->new ArrayList<>()).add(site);
                    }
                    break;
                case JPA_CALL: calls.add(site); break;
                default: break;
            }
        }
        Map<Site,JpaUnit> resolved=new LinkedHashMap<>();
        JpaBudget budget=new JpaBudget();
        for (List<Site> sameName:units.values()) if (sameName.size()==1) {
            checkpoint();
            Site declaration=sameName.get(0);
            JpaUnit resolvedUnit=readJpaUnit(declaration,scope,members,managed,byClass,byResource,xmlDocuments,budget);
            if (budget.exhausted) {
                // Ownership is incomplete. Protect all JPA endpoints, including
                // earlier units whose mappings could have another owner.
                for (Site site:sites) {
                    checkpoint();
                    if (site.symbol.jpaReference()) blocked.add(site.unit());
                }
                diagnostics.accept(new Diagnostic("REFERENCE_INDEX_LIMIT",declaration.file,declaration.symbol.owner,
                        declaration.at,"",""));
                return;
            }
            resolved.put(declaration,resolvedUnit);
            if (resolvedUnit.explicit) for (List<Site> duplicates:resolvedUnit.byName.values()) if (duplicates.size()>1)
                for (Site duplicate:duplicates) if (blocked.add(duplicate.unit()))
                    diagnostics.accept(new Diagnostic("REFERENCE_JPA_QUERY_CONFLICT",duplicate.file,duplicate.symbol.owner,
                            duplicate.at,"",""));
        }
        Map<Site,List<JpaUnit>> owners=new IdentityHashMap<>();
        for (JpaUnit unit:resolved.values()) for (Site declaration:unit.declarations)
            if (declaration.symbol.kind==MapperSymbol.Kind.JPA_RESULT_USE)
                owners.computeIfAbsent(declaration,key->new ArrayList<>()).add(unit);
        Map<Site,Map<String,String>> resultColumns=new IdentityHashMap<>();
        Map<Site,Long> costs=new LinkedHashMap<>();
        Map<Site,Site> targets=new IdentityHashMap<>();
        for (Site use:resultUses) {
            checkpoint();
            List<JpaUnit> contexts=owners.getOrDefault(use,Collections.emptyList());
            List<Site> candidates=Collections.emptyList();
            if (use.symbol.inlineResult()) {
                if (units.isEmpty() || contexts.size()==1 && contexts.get(0).explicit)
                    candidates=Collections.singletonList(use);
            } else if (contexts.size()==1 && contexts.get(0).explicit)
                candidates=contexts.get(0).results.getOrDefault(use.symbol.name,Collections.emptyList());
            else if (units.isEmpty())
                candidates=localMappings.getOrDefault(Arrays.asList(use.file,use.symbol.name),Collections.emptyList());
            Site target=candidates.size()==1?candidates.get(0):null;
            if (target!=null) {
                // Reserve all comparisons before expanding receiver signatures.
                costs.merge(target,(long)Math.max(1,target.symbol.resultComparisonCost()),Long::sum);
                targets.put(use,target);
            }
            links.add(new MigrationResult.Reference(use.file,use.symbol.owner,"JPA_RESULT_MAPPING",use.at,
                    candidates.size(),target==null?"":target.file,target==null?"":target.symbol.owner,Collections.emptyList()));
        }
        Set<Site> limited=limitedTargets(costs);
        // Reuse the receiver analysis only when every using persistence unit
        // selects the same access policy for that class.
        Map<String,JpaUnit> localAccess=new HashMap<>();
        if (units.isEmpty()) for (List<Site> declarations:members.values()) for (Site member:declarations) {
            checkpoint();
            if (member.symbol.kind==MapperSymbol.Kind.JPA_ENTITY && member.symbol.owner.isEmpty())
                localAccess.computeIfAbsent(member.file,k->new JpaUnit()).addEntity(member.symbol);
        }
        Map<Site,Map<String,Map<String,String>>> receiverAccess=new IdentityHashMap<>();
        targets.forEach((use,mapping)->{
            checkpoint();
            if (limited.contains(mapping) || mapping.symbol.entityTargets().isEmpty()) return;
            List<JpaUnit> contexts=owners.getOrDefault(use,Collections.emptyList());
            JpaUnit context=contexts.size()==1?contexts.get(0):localAccess.get(mapping.file);
            if (context==null) return;
            mapping.symbol.mergeReceiverAccess(receiverAccess.computeIfAbsent(mapping,key->new HashMap<>()),context.access);
        });
        // Emit one edge per mapping and receiving class. A failed Java file
        // protects the mapping and its consumers even during partial apply.
        for (Site mapping:costs.keySet()) {
            checkpoint();
            if (limited.contains(mapping)) continue;
            Map<String,String> columns=mapping.symbol.resultColumns(resultConstructors,resultEntities,
                    receiverAccess.getOrDefault(mapping,Collections.emptyMap()));
            resultColumns.put(mapping,columns);
            if (columns.isEmpty()) continue;
            Set<String> receivers=new TreeSet<>(mapping.symbol.entityTargets());
            mapping.symbol.resultTargets((type,key)->receivers.add(type));
            if (!budget.admit(receivers.size(),0)) {
                blocked.add(mapping.unit());
                diagnostics.accept(new Diagnostic("REFERENCE_FLOW_LIMIT",mapping.file,mapping.symbol.owner,mapping.at,"",""));
                continue;
            }
            for (String type:receivers) {
                checkpoint();
                Site owner=resultOwners.get(type);
                if (owner==null) {
                    blocked.add(mapping.unit());
                    diagnostics.accept(new Diagnostic("JPA_RESULT_CONTRACT_REQUIRED",mapping.file,mapping.symbol.owner,mapping.at,"",""));
                    break;
                }
                dependents.computeIfAbsent(owner.unit(),key->new ArrayList<>()).add(mapping);
                links.add(new MigrationResult.Reference(mapping.file,mapping.symbol.owner,"JPA_RESULT_RECEIVER",
                        mapping.at,1,owner.file,owner.symbol.name,Collections.emptyList()));
            }
        }
        for (Site use:resultUses) {
            checkpoint();
            List<JpaUnit> contexts=owners.getOrDefault(use,Collections.emptyList());
            Site target=targets.get(use);
            boolean overLimit=target!=null && limited.contains(target);
            boolean matches=target!=null && !overLimit && use.symbol.acceptsColumns(resultColumns.get(target));
            if (matches) {
                if (target!=use) dependents.computeIfAbsent(target.unit(),key->new ArrayList<>()).add(use);
            } else {
                blocked.add(use.unit());
                String issue=overLimit?"REFERENCE_FLOW_LIMIT":contexts.size()>1 || !units.isEmpty() && (contexts.isEmpty() || !contexts.get(0).explicit)?
                        "REFERENCE_JPA_UNIT_REQUIRED":"JPA_RESULT_CONTRACT_REQUIRED";
                diagnostics.accept(new Diagnostic(issue,use.file,use.symbol.owner,use.at,"",""));
            }
        }
        Set<List<Site>> protectedCandidates=Collections.newSetFromMap(new IdentityHashMap<>());
        Map<Map<String,List<Site>>,NavigableSet<String>> dynamicQueries=new IdentityHashMap<>();
        for (Site call:calls) {
            checkpoint();
            callers.add(call.file);
            String unit=call.symbol.persistenceUnit;
            if ("".equals(unit) && units.size()==1) unit=units.keySet().iterator().next();
            List<Site> matches=units.getOrDefault(unit,Collections.emptyList());
            JpaUnit resolvedUnit=matches.size()==1?resolved.get(matches.get(0)):null;
            if (call.symbol.name.isEmpty()) {
                // Unknown is not an empty lookup key. Protect every declaration
                // reachable through this receiver, once per persistence unit.
                Map<String,List<Site>> possible=resolvedUnit!=null && resolvedUnit.explicit?resolvedUnit.byName:named;
                NavigableSet<String> prefixes=dynamicQueries.computeIfAbsent(possible,key->new TreeSet<>());
                for (String prefix:call.symbol.queryPrefixes()) addPrefix(prefixes,prefix);
                diagnostics.accept(new Diagnostic("JPA_NAMED_QUERY_SCOPE_REQUIRED",call.file,call.symbol.owner,call.at,"",""));
                blocked.add(call.unit());
                links.add(new MigrationResult.Reference(call.file,call.symbol.owner,"JPA_NAMED_QUERY",call.at,
                        0,"","",Collections.emptyList()));
                continue;
            }
            List<Site> candidates=resolvedUnit==null?Collections.emptyList():
                    resolvedUnit.byName.getOrDefault(call.symbol.name,Collections.emptyList());
            Site target=resolvedUnit!=null && resolvedUnit.explicit && candidates.size()==1?candidates.get(0):null;
            links.add(new MigrationResult.Reference(call.file,call.symbol.owner,"JPA_NAMED_QUERY",call.at,
                    candidates.size(),target==null?"":target.file,target==null?"":target.symbol.owner,Collections.emptyList()));
            if (target!=null) {
                dependents.computeIfAbsent(target.unit(),key->new ArrayList<>()).add(call);
                String conflict=call.symbol.nativeConflict(target.symbol);
                if (!conflict.isEmpty()) {
                    diagnostics.accept(new Diagnostic(conflict,call.file,call.symbol.owner,call.at,"",""));
                    blocked.add(call.unit());
                    blocked.add(target.unit());
                }
            } else {
                String issue=matches.size()>1 || candidates.size()>1?"REFERENCE_JPA_QUERY_CONFLICT":
                        resolvedUnit==null || !resolvedUnit.explicit?"REFERENCE_JPA_UNIT_REQUIRED":"REFERENCE_DECLARATION_REQUIRED";
                diagnostics.accept(new Diagnostic(issue,call.file,call.symbol.owner,call.at,"",""));
                blocked.add(call.unit());
                List<Site> affected=resolvedUnit!=null && resolvedUnit.explicit?candidates:
                        named.getOrDefault(call.symbol.name,Collections.emptyList());
                if (protectedCandidates.add(affected))
                    for (Site candidate:affected) blocked.add(candidate.unit());
            }
        }
        dynamicQueries.forEach((namespace,prefixes)->{
            for (Map.Entry<String,List<Site>> entry:namespace.entrySet()) {
                checkpoint();
                if (reachable(prefixes,entry.getKey()))
                    for (Site candidate:entry.getValue()) blocked.add(candidate.unit());
            }
        });
    }

    private static final class JpaUnit {
        final Set<Site> declarations=new LinkedHashSet<>();
        final Map<String,List<Site>> byName=new HashMap<>(),results=new HashMap<>();
        static final Map<String,String> CONFLICT=Collections.singletonMap("","UNRESOLVED");
        final Map<String,Map<String,String>> access=new HashMap<>();
        boolean explicit;

        void addEntity(MapperSymbol member) {
            String type=member.jpaLocation;
            if (access.putIfAbsent(type,member.entityAccess())!=null) access.put(type,CONFLICT);
        }
    }

    // Count traversed edges before expanding them. A shared ORM document
    // can contribute many managed classes even when no named query exists.
    private static final class JpaBudget {
        private int visits=MAX_SITES, declarations=MAX_SITES;
        private boolean exhausted;
        boolean admit(int members,int queries) {
            if (members>visits || queries>declarations) {
                exhausted=true;
                return false;
            }
            visits-=members;
            declarations-=queries;
            return true;
        }
    }

    private JpaUnit readJpaUnit(Site unit,SourceScope scope,Map<List<String>,List<Site>> members,
                                       Map<String,List<Site>> managed,Map<String,List<Site>> byClass,
                                       Map<String,List<Site>> byResource,Map<String,Site> xmlDocuments,JpaBudget budget) {
        JpaUnit result=new JpaUnit();
        Path descriptor=scope==null?null:scope.resolveInput(unit.file);
        Path metadata=descriptor==null?null:descriptor.getParent();
        if (metadata==null || metadata.getParent()==null || !descriptor.getFileName().toString().equals("persistence.xml") ||
                !metadata.getFileName().toString().equals("META-INF")) return result;
        result.explicit="explicit".equals(unit.symbol.jpaLocation);
        // Classpath names are case-sensitive even on case-insensitive hosts.
        Set<String> mappings=new LinkedHashSet<>();
        Set<String> entities=new LinkedHashSet<>();
        String implicit=metadata.resolve("orm.xml").toString();
        if (xmlDocuments.containsKey(implicit)) mappings.add(implicit);
        for (Site member:members.getOrDefault(unit.unit(),Collections.emptyList())) {
            checkpoint();
            if (member.symbol.kind==MapperSymbol.Kind.JPA_ENTITY) entities.add(member.symbol.jpaLocation);
            else {
                String resource=jpaResource(metadata.getParent(),member.symbol.jpaLocation);
                if (resource==null || !xmlDocuments.containsKey(resource)) result.explicit=false;
                else mappings.add(resource);
            }
        }
        for (String resource:mappings) {
            checkpoint();
            Site document=xmlDocuments.get(resource);
            if ("metadata-complete".equals(document.symbol.jpaLocation)) result.explicit=false;
            List<Site> declarations=byResource.getOrDefault(resource,Collections.emptyList());
            List<Site> mapped=members.getOrDefault(document.unit(),Collections.emptyList());
            if (!budget.admit(mapped.size(),declarations.size())) return result;
            result.declarations.addAll(declarations);
            for (Site member:mapped) {
                checkpoint();
                if (member.symbol.kind==MapperSymbol.Kind.JPA_ENTITY) {
                    String type=member.symbol.jpaLocation;
                    entities.add(type);
                    result.addEntity(member.symbol);
                }
            }
        }
        for (String name:entities) {
            checkpoint();
            if (managed.getOrDefault(name,Collections.emptyList()).size()!=1) result.explicit=false;
            List<Site> declarations=byClass.getOrDefault(name,Collections.emptyList());
            if (!budget.admit(0,declarations.size())) return result;
            result.declarations.addAll(declarations);
        }
        for (Site declaration:result.declarations) {
            checkpoint();
            if (declaration.symbol.kind==MapperSymbol.Kind.JPA_RESULT_USE) continue;
            Map<String,List<Site>> index=declaration.symbol.kind==MapperSymbol.Kind.JPA_RESULT_MAP?result.results:result.byName;
            index.computeIfAbsent(declaration.symbol.name,key->new ArrayList<>()).add(declaration);
        }
        return result;
    }

    private static String jpaResource(Path root,String relative) {
        if (relative==null || relative.isEmpty() || relative.startsWith("/") || relative.indexOf('\\')>=0 ||
                relative.indexOf(':')>=0 || relative.chars().anyMatch(Character::isISOControl)) return null;
        try {
            Path path=root.resolve(relative);
            return path.equals(path.normalize()) && path.startsWith(root)?path.toString():null;
        } catch (InvalidPathException invalid) { return null; }
    }

}
