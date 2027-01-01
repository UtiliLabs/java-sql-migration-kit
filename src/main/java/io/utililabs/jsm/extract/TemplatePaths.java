package io.utililabs.jsm.extract;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import io.utililabs.jsm.source.*;
import io.utililabs.jsm.sql.*;

/** Bounded symbolic paths over mapper nodes. A leaf always points to original XML character data. */
final class TemplatePaths {
    static final class Unresolved extends Exception {
        private static final long serialVersionUID=1L;
        final int offset;
        private int consumer=-1;
        private MapperXml.Node origin;

        final String subject,flow;
        Unresolved(String code,int offset) { this(code,offset,"",""); }
        Unresolved(SqlProblem issue,int offset) { this(issue.getMessage(),offset,issue.subject,issue.flow); }
        Unresolved(String code,int offset,String subject,String flow) {
            super(code==null || code.isEmpty() || subject==null || flow==null?"MAPPER_INTERNAL_FAILURE":code);
            this.offset=offset;
            this.subject=subject==null?"":subject;
            this.flow=flow==null?"":flow;
        }
        Unresolved at(int position) {
            if (position==offset) return this;
            Unresolved mapped=new Unresolved(getMessage(),position,subject,flow);
            mapped.consumer=consumer;
            mapped.origin=origin;
            return mapped;
        }

        Unresolved included(MapperXml.Node fragment,int call) {
            if (origin==null) origin=fragment;
            consumer=call;
            return this;
        }

        UnitPlan diagnostic(MapperXml.Node query,MapperXml.Fragments fragments) {
            int at=consumer<0?offset:consumer;
            if (at<query.start || at>query.end) at=query.start;
            UnitPlan plan=new UnitPlan(query.attributes.getOrDefault("id",""),at,getMessage(),Collections.emptyList(),subject,flow);
            String location=origin==null?"":fragments.location(origin,offset);
            return location.isEmpty()?plan:plan.fragmentDiagnostic(location);
        }
    }
    static final class PathText {
        final String sql;
        final String rendered;
        final List<XmlText> parts;
        final int[] starts;
        final String document;
        private final TemplatePaths scope;
        String property(String name,int offset) throws Unresolved {
            if (name==null) throw new Unresolved("FRAMEWORK_BIND_CONTRACT_REQUIRED",offset);
            return scope==null?name:scope.property(name,offset);
        }
        // The leaf iteration records the physical expansion. A reference in
        // the inner body can still belong to the outer item or index.
        String bindingOwner(String name,String iteration,int offset) throws Unresolved {
            if (iteration.isEmpty() || scope==null || scope.outerProperty(name)) return property(name,offset);
            int start=0;
            while (start<iteration.length()) {
                int dot=iteration.indexOf('.',start),slash=iteration.indexOf('/',start);
                if (dot<=start || slash<=dot+1) throw new Unresolved("MYBATIS_FOREACH_BIND_REQUIRED",offset);
                Loop owner=scope.loopOwners.get(iteration.substring(start,dot));
                if (owner==null) throw new Unresolved("MYBATIS_FOREACH_BIND_REQUIRED",offset);
                if (owner.binds(name)) {
                    boolean item=owner.itemBinding(name);
                    String symbol=item?owner.item:owner.index;
                    return (item?"ITEM/":"INDEX/")+owner.collection+"/"+iteration.substring(0,slash+1)+name.substring(symbol.length());
                }
                start=slash+1;
            }
            if (scope.namedInput.test(name)) return property(name,offset);
            throw new Unresolved("MYBATIS_FOREACH_BIND_REQUIRED",offset);
        }
        boolean loopLocal(int offset,String name) throws Unresolved {
            int index=leaf(offset);
            if (index<0 || parts.get(index).iteration.isEmpty()) return false;
            if (scope==null || scope.legacy) return true;
            // Resolve against the physical path after expansion, when the loop
            // stack has been popped. The same spelling may be local in one arm.
            return !bindingOwner(name,parts.get(index).iteration,offset).equals(property(name,offset));
        }
        PathText(List<XmlText> parts,String document) {
            this(parts,document,false);
        }
        PathText(List<XmlText> parts,String document,boolean legacy) {
            this(parts,document,legacy,null,0,16,Collections.emptyMap(),0);
        }
        private final int consumer;
        private final Map<String,Integer> guards;
        private final int row;

        List<String> inputProperties(String name,int at) throws Unresolved {
            if (scope!=null) {
                List<String> paths=scope.fallbacks.get(name);
                if (paths!=null) return paths;
            }
            return Collections.singletonList(property(name,at));
        }

        BindContract guardedInput(String name,BindContract capacity) {
            if (capacity==null || guards.isEmpty() || scope==null) return capacity;
            String identity=scope.bindingIdentity.get(name);
            Integer guard=identity==null?null:guards.get(identity);
            if (guard==null) return capacity;
            // The included arm is bit zero. A negative position denotes != null.
            boolean first=row<0 || ((row>>>(guards.size()-Math.abs(guard)))&1)==0;
            return capacity.guardedReference(first==(guard>0));
        }

        private PathText(List<XmlText> parts,String document,boolean legacy,TemplatePaths scope,int consumer,int capacity,
                         Map<String,Integer> guards,int row) {
            this.guards=guards;
            this.row=row;
            this.consumer=consumer;
            this.scope=scope;
            this.parts=parts;
            this.document=document;
            StringBuilder text=new StringBuilder(capacity);
            starts=new int[parts.size()];
            for (int i=0;i<parts.size();i++) {
                if (scope!=null) scope.checkpoint();
                if (!legacy && i>0 && parts.get(i).appendStart) text.append(' ');
                starts[i]=text.length();
                text.append(parts.get(i).value);
            }
            rendered=text.toString();
            sql=legacy?rendered.replace('\r',' ').replace('\n',' ').replace('\t',' '):rendered;
        }
        void verifyNormalization(DialectProfile dialect) throws Unresolved {
            try { SqlLexer.verifyLegacyWhitespace(rendered,sql,dialect); }
            catch (SqlProblem issue) { throw new Unresolved(issue,issue.offset); }
        }
        // Empty appends can share an offset. Select the last start at or before the marker.
        int leaf(int offset) {
            int low=0,high=starts.length;
            while (low<high) {
                int mid=(low+high)>>>1;
                if (starts[mid]<=offset) low=mid+1;
                else high=mid;
            }
            int i=low-1;
            return i>=0 && offset-starts[i]<parts.get(i).value.length()?i:-1;
        }
        // MyBatis assembles ordinary text before parsing binds. foreach and
        // iBATIS process each append separately, including inner appends.
        int bindingLeaf(int start,int end,boolean legacy) {
            if (start<0 || end<=start || end>sql.length()) return -1;
            int first=leaf(start);
            if (first<0) return -1;
            XmlText owner=parts.get(first);
            if (end<=starts[first]+owner.value.length())
                return owner.document==null && legacy ? -1 : first;
            if (legacy) return -1;
            int last=leaf(end-1);
            if (last<=first) return -1;
            for (int i=first;i<=last;i++) {
                if (scope!=null) scope.checkpoint();
                if (!parts.get(i).iteration.isEmpty()) return -1;
            }
            return first;
        }
        boolean singleLeaf(int start,int end) {
            int i=leaf(start);
            return i>=0 && parts.get(i).document!=null && end<=starts[i]+parts.get(i).value.length();
        }
        void emitBinding(java.util.function.Consumer<MapperSymbol> symbols,int offset,boolean legacy,String id,
                         String property,String flow,io.utililabs.jsm.sql.TemporalFormat.YearBasis year,
                         MapperSymbol.ValueType type) {
            int i=leaf(offset);
            if (i<0) return;
            XmlText part=parts.get(i);
            if (part.document==null) return;
            int physical=part.diagnosticOffset(offset-starts[i]);
            MapperSymbol.BindingSite site=null;
            if (part.document!=document) {
                if (scope==null) return;
                site=scope.fragments.bindingSite(part.document,physical);
                if (site==null) return;
            }
            symbols.accept(MapperSymbol.binding(legacy?"ibatis":"mybatis",id,site==null?physical:consumer,
                    property,flow,year,type,site));
        }

        int original(int offset,int fallback) {
            int i=leaf(offset);
            if (i<0 || parts.get(i).document!=document) return fallback;
            int pos=offset-starts[i];
            return parts.get(i).diagnosticOffset(pos);
        }
        UnitPlan problem(MapperXml.Node query,int offset,String code,String subject,String flow,MapperXml.Fragments fragments) {
            String id=query.attributes.getOrDefault("id","");
            UnitPlan local=new UnitPlan(id,original(offset,query.start),code,Collections.emptyList(),subject,flow);
            int i=leaf(offset);
            if (i<0) return local;
            XmlText part=parts.get(i);
            if (part.document==null) return local;
            int at=part.diagnosticOffset(offset-starts[i]);
            if (part.document==document && at>=query.start && at<query.end) return local;
            String location=fragments.sourceLocation(part.document,at);
            if (location.isEmpty()) return local;
            return new UnitPlan(id,query.start,code,Collections.emptyList(),subject,flow)
                    .fragmentDiagnostic(location);
        }
        boolean loopBinding(int offset) {
            int i=leaf(offset);
            return i>=0 && !parts.get(i).iteration.isEmpty();
        }
        TextEdit originalEdit(TextEdit sqlEdit,String xml) throws Unresolved {
            return originalEdit(sqlEdit,xml,false);
        }

        private int editLeaf(TextEdit sqlEdit) throws Unresolved {
            int start=sqlEdit.range.start,end=sqlEdit.range.end;
            int i=leaf(start);
            if (start==end && start>0) {
                int previous=leaf(start-1);
                if (previous>=0 && previous!=i && parts.get(previous).document!=null) {
                    if (i>=0 && parts.get(i).document!=null)
                        throw new Unresolved("TEMPLATE_PATCH_CROSSES_NODE",start);
                    i=previous;
                }
            }
            if (i<0) throw new Unresolved("TEMPLATE_PATCH_CROSSES_NODE",start);
            return i;
        }

        String editDocument(TextEdit sqlEdit) throws Unresolved {
            return parts.get(editLeaf(sqlEdit)).document;
        }

        TextEdit originalEdit(TextEdit sqlEdit,String xml,boolean attribute) throws Unresolved {
            int start=sqlEdit.range.start,end=sqlEdit.range.end;
            int i=editLeaf(sqlEdit);
            XmlText part=parts.get(i);
            int a=start-starts[i],b=end-starts[i];
            if (b>part.value.length()) throw new Unresolved("TEMPLATE_PATCH_CROSSES_NODE",start);
            if (part.document==null) throw new Unresolved("TEMPLATE_GENERATED_TEXT_EDIT_REQUIRED",start);
            if (part.document!=xml) throw new Unresolved("SHARED_FRAGMENT_EDIT_REQUIRED",start);
            if (!sqlEdit.matchesSource(sql) || !sql.regionMatches(start,part.value,a,b-a))
                throw new Unresolved("IBATIS_TEXT_NORMALIZATION_REQUIRED",start);
            if (!part.boundary(a) || !part.boundary(b))
                throw new Unresolved("XML_SURROGATE_BOUNDARY",start);
            if (part.closesCdata(a,b,sqlEdit.replacement))
                throw new Unresolved("CDATA_BOUNDARY_CHANGED",start);
            Span raw=part.source(new Span(a,b));
            String before=raw.in(xml);
            if (!attribute && before.equals(sqlEdit.original))
                return sqlEdit.remap(raw,before,part.encode(sqlEdit.replacement));
            return UnitPlan.encodedEdit(sqlEdit,xml,raw,before,index->part.editStart(a+index),
                    index->part.editEnd(a+index),(index,begin,finish,text)->{
                        String encoded=part.encode(text);
                        return !attribute?encoded:encoded.replace("\"","&quot;").replace("'","&apos;")
                                .replace("\t","&#9;").replace("\n","&#10;").replace("\r","&#13;");
                    });
        }
    }

    private final int limit;
    private final long maxCharacters;
    private final int maxDepth;
    private int activeDepth;
    // A path can hold the UTF-16 builder, the rendered value, legacy
    // normalization and the trim comparison at the same time.
    private static final long CHARACTER_BUDGET=Runtime.getRuntime().maxMemory()/32L;
    private long renderedUnits,trimUnits,iterationUnits,joinedUnits;
    private final String namespace;
    private final MapperXml.Fragments fragments;
    private final java.util.function.Function<String,Integer> collectionBound;
    private final java.util.function.Predicate<String> namedInput;
    private final String databaseId;
    final Set<MapperXml.Node> includedVendorTests=new LinkedHashSet<>();
    private final boolean legacy;
    private final Set<MapperXml.Node> visiting=Collections.newSetFromMap(new IdentityHashMap<MapperXml.Node,Boolean>());
    private final Deque<Loop> loops=new ArrayDeque<>();
    private int loopOrdinal;
    private final Map<String,Loop> loopOwners=new HashMap<>();
    private Map<String,String> includeProperties=Collections.emptyMap();
    private static final Pattern STATIC_TOKEN=Pattern.compile("[A-Za-z_][A-Za-z_0-9]{0,127}|[0-9]{1,38}");

    static final class Loop {
        final String item,index,collection;
        Loop(String item,String index,String collection) {
            this.item=item; this.index=index; this.collection=collection;
        }
        boolean owns(String symbol) { return symbol!=null && (symbol.equals(item) || symbol.equals(index)); }
        boolean itemBinding(String name) {
            return item!=null && (name.equals(item) || name.startsWith(item+"."));
        }
        boolean binds(String name) {
            return itemBinding(name) || index!=null && (name.equals(index) || name.startsWith(index+"."));
        }
        static boolean valid(String name) {
            return MapperBindings.property(name) && name.indexOf('.')<0 && !name.startsWith("__frch_") &&
                    !name.equals("_parameter") && !name.equals("_databaseId") && !name.equals("null");
        }
    }
    private static final int MAX_CELLS=65536;
    private int cells;
    private int emptyPaths;
    private int steps;
    private int remainingVisits=MAX_CELLS;

    // A diamond of empty includes can visit exponentially many nodes while
    // producing a single path with zero cells. Charge work before descending.
    private void visit(int count,int at) throws Unresolved {
        checkpoint();
        if (count>remainingVisits) throw new Unresolved("TEMPLATE_EXPANSION_LIMIT",at);
        remainingVisits-=count;
    }

    private void reserve(long count,long empty,int at) throws Unresolved {
        if (count>MAX_CELLS-cells || empty>MAX_CELLS-emptyPaths)
            throw new Unresolved("TEMPLATE_VARIANT_LIMIT",at);
        cells+=(int)count;
        emptyPaths+=(int)empty;
    }

    private void addAlternative(List<List<XmlText>> paths,List<List<XmlText>> alternatives,int at)
            throws Unresolved {
        if (alternatives.size()>limit-paths.size()) throw new Unresolved("TEMPLATE_VARIANT_LIMIT",at);
        paths.addAll(alternatives);
    }

    private void checkpoint() {
        if ((steps++ & 127)==0 || Thread.currentThread().isInterrupted()) SqlEngine.checkAnalysisCancellation();
    }
    private final Map<String,String> aliases=new LinkedHashMap<>();
    // Two evaluations of the same property may call a getter twice. Only a
    // direct copy of an already materialized binding carries its identity.
    private final Map<String,String> bindingIdentity=new HashMap<>();
    // Ordered leaves of a null fallback over captured references, never OGNL code.
    private final Map<String,List<String>> fallbacks=new HashMap<>();
    private boolean dynamicContext;
    boolean staticContent() { return !dynamicContext; }
    private final Set<String> externalRoots=new HashSet<>();

    PathText render(List<List<XmlText>> paths,int row,String document,int at) throws Unresolved {
        List<XmlText> parts=paths.get(row);
        GuardedPaths guarded=paths instanceof GuardedPaths?(GuardedPaths)paths:null;
        Map<String,Integer> guards=guarded==null?Collections.emptyMap():
                guarded.facts==null?guarded.tests:guarded.facts.get(row);
        int length=pathLength(parts,legacy,maxCharacters-renderedUnits,at);
        renderedUnits+=length;
        return new PathText(parts,document,legacy,this,at,length,guards,guarded!=null && guarded.facts!=null?-1:row);
    }

    // The separator belongs to a framework append operation. A slice of a
    // property substitution does not introduce another space.
    private int pathLength(List<XmlText> parts,boolean legacyPath,long available,int at) throws Unresolved {
        long length=0;
        boolean first=true;
        for (XmlText part:parts) {
            checkpoint();
            length+=part.value.length();
            if (!first && !legacyPath && part.appendStart) length++;
            first=false;
            if (length>available || length>Integer.MAX_VALUE-8L)
                throw new Unresolved("TEMPLATE_VARIANT_LIMIT",at);
        }
        return (int)length;
    }

    private String concatenate(List<XmlText> parts,int at) throws Unresolved {
        int length=pathLength(parts,true,maxCharacters-joinedUnits,at);
        joinedUnits+=length;
        StringBuilder text=new StringBuilder(length);
        for (XmlText part:parts) {
            checkpoint();
            text.append(part.value);
        }
        return text.toString();
    }

    boolean scopedInput(String path) {
        return outerProperty(path) || loops.stream().anyMatch(loop->loop.binds(path)) ||
                !path.startsWith("__frch_") && !path.startsWith("_databaseId") && namedInput.test(path);
    }

    boolean outerProperty(String path) {
        return dynamicContext && path.startsWith("_parameter.") || boundAlias(path);
    }

    private boolean boundAlias(String path) {
        int dot=path.indexOf('.');
        return aliases.containsKey(dot<0?path:path.substring(0,dot));
    }

    private static final int MAX_ALIAS_PATH=512;
    private static String extendPath(String prefix,String path,int start,int at,String issue) throws Unresolved {
        if (path.length()-start>MAX_ALIAS_PATH-prefix.length()) throw new Unresolved(issue,at);
        return prefix+path.substring(start);
    }

    private String property(String path,int at) throws Unresolved {
        // DynamicContext owns this key. Its child path bypasses aliases and
        // foreach locals even when their names match the caller's property.
        if (dynamicContext && path.startsWith("_parameter.")) return path.substring("_parameter.".length());
        int dot=path.indexOf('.');
        String root=dot<0?path:path.substring(0,dot);
        if (dot>=0 && fallbacks.containsKey(root))
            throw new Unresolved("MYBATIS_OGNL_BIND_SCOPE_REQUIRED",at);
        String resolved=aliases.get(root);
        return resolved==null?path:dot<0?resolved:
                extendPath(resolved,path,dot,at,"MYBATIS_OGNL_BIND_SCOPE_REQUIRED");
    }

    // A captured alias is stable across reads. A getter or an arbitrary
    // property path need not be. Accept only a null-preserving identity.
    private String bindingSource(String name,String value,int at) throws Unresolved {
        if (value==null || value.length()>MAX_ALIAS_PATH) return value;
        int question=value.indexOf('?');
        if (question<0) return value;
        int colon=value.indexOf(':',question+1);
        if (colon<0) return value;
        AliasTest guard=new AliasTest(value.substring(0,question),bindingIdentity,Collections.emptyMap());
        if (guard.identity==null || guard.mask!=1 && guard.mask!=2) return value;
        String yes=value.substring(question+1,colon).trim(),no=value.substring(colon+1).trim();
        String copy=guard.mask==1?no:yes;
        if (!guard.identity.equals(bindingIdentity.get(copy))) return value;
        String alternative=guard.mask==1?yes:no;
        if ("null".equals(alternative) || guard.identity.equals(bindingIdentity.get(alternative))) return copy;
        if (!bindingIdentity.containsKey(alternative)) return value;
        // A capture is evaluated once. Re-reading arbitrary getters in the
        // two arms would not establish a null coalescing operation.
        List<String> sources=new ArrayList<>();
        for (String operand:Arrays.asList(copy,alternative))
            sources.addAll(fallbacks.getOrDefault(operand,Collections.singletonList(aliases.get(operand))));
        if (sources.size()>16) throw new Unresolved("MYBATIS_OGNL_BIND_SCOPE_REQUIRED",at);
        fallbacks.put(name,Collections.unmodifiableList(sources));
        return name;
    }

    private void bind(MapperXml.Node node) throws Unresolved {
        String name=attribute(node,"name");
        if (!Loop.valid(name) || node.attributes.size()!=2 || !node.content.isEmpty() ||
                aliases.size()>=128 || aliases.containsKey(name) || externalRoots.contains(name))
            throw new Unresolved("MYBATIS_OGNL_BIND_SCOPE_REQUIRED",node.start);
        String value=bindingSource(name,attribute(node,"value"),node.start);
        if (!MapperBindings.property(value) || value.length()>MAX_ALIAS_PATH)
            throw new Unresolved("MYBATIS_OGNL_BIND_SCOPE_REQUIRED",node.start);
        List<String> choice=fallbacks.get(value);
        if (choice!=null) {
            fallbacks.put(name,choice);
            bindingIdentity.put(name,bindingIdentity.getOrDefault(value,name));
            aliases.put(name,name);
            return;
        }
        String resolved=property(value,node.start);
        int dot=resolved.indexOf('.');
        String root=dot<0?resolved:resolved.substring(0,dot);
        if (resolved.length()>MAX_ALIAS_PATH || root.equals(name) || !Loop.valid(root) ||
                Arrays.asList("null","true","false","this","class").contains(root.toLowerCase(Locale.ROOT)))
            throw new Unresolved("MYBATIS_OGNL_BIND_SCOPE_REQUIRED",node.start);
        externalRoots.add(root);
        bindingIdentity.put(name,bindingIdentity.getOrDefault(value,name));
        aliases.put(name,resolved);
    }
    TemplatePaths(String namespace,MapperXml.Fragments fragments,int limit,long maxCharacters,int maxDepth,
                  java.util.function.Function<String,Integer> collectionBound,String databaseId,boolean legacy,
                  java.util.function.Predicate<String> namedInput) {
        this.namedInput=namedInput;
        this.namespace=namespace;
        this.fragments=fragments;
        this.limit=limit;
        this.maxCharacters=Math.min(maxCharacters,CHARACTER_BUDGET);
        this.maxDepth=Math.min(128,maxDepth);
        this.collectionBound=collectionBound;
        this.databaseId=databaseId;
        this.legacy=legacy;
    }

    List<List<XmlText>> expand(MapperXml.Node node) throws Unresolved {
        // Static text and transcluded fragments share a statement's context.
        // Close the declaration window at a consumer or an unresolved branch.
        declarationsOpen=!legacy;
        if (!legacy) return expand(node,namespace);
        // iBATIS passes one parameter object to every tag handler in a statement.
        // Only fork when a handler actually inspects that object's presence.
        parameterTested=false;
        expansions.clear();
        List<List<XmlText>> paths=expand(node,namespace);
        if (!parameterTested) return paths;
        parameterPresent=false;
        expansions.clear();
        try {
            addAlternative(paths,expand(node,namespace),node.start);
            return paths;
        } finally {
            parameterPresent=true;
            expansions.clear();
        }
    }

    private boolean declarationsOpen;
    private boolean parameterPresent=true,parameterTested;

    private List<List<XmlText>> expand(MapperXml.Node node,String currentNamespace) throws Unresolved {
        // Includes can nest many individually valid XML trees in one execution path.
        if (activeDepth>=maxDepth) throw new Unresolved("TEMPLATE_DEPTH_LIMIT",node.start);
        activeDepth++;
        try {
            return expandContents(node,currentNamespace);
        } finally {
            activeDepth--;
        }
    }

    // A bit represents acceptance when the captured binding is NULL (1)
    // or present (2). Property reads and distinct captures are not correlated.
    private final Map<MapperXml.Node,AliasTest> aliasTests=new IdentityHashMap<>();

    private AliasTest aliasTest(MapperXml.Node node) {
        // repeat() rejects every item/index that would shadow a capture.
        // A captured root remains stable inside loops; item and property reads do not.
        if (node==null || bindingIdentity.isEmpty() || !includeProperties.isEmpty()) return null;
        String text=node.attributes.get("test");
        if (text==null || text.length()>512 || !text.contains("null")) return null;
        AliasTest cached=aliasTests.get(node);
        if (cached!=null) return cached;
        AliasTest test=new AliasTest(text,bindingIdentity,Collections.emptyMap());
        if (test.mask>=0 && test.identity!=null) {
            if (aliasTests.size()<1024) aliasTests.put(node,test);
        } else {
            // Mixed captures may reduce to a constant or a single decision
            // inside this arm. Never cache that reduction across include sites.
            if (activeTests.isEmpty()) return null;
            test=new AliasTest(text,bindingIdentity,activeTests);
            if (test.mask<0) return null;
        }
        return test;
    }

    // An enclosing arm fixes the result of a captured read. Resolve
    // such tests before expansion so impossible paths use no variant budget.
    private final Map<String,Character> activeTests=new HashMap<>();

    private List<List<XmlText>> expandArm(MapperXml.Node arm,String currentNamespace,String guard)
            throws Unresolved {
        if (guard==null) return expand(arm,currentNamespace);
        String key=guard.substring(1);
        Character previous=activeTests.put(key,guard.charAt(0));
        try {
            return expand(arm,currentNamespace);
        } finally {
            if (previous==null) activeTests.remove(key);
            else activeTests.put(key,previous);
        }
    }

    private String nullTest(MapperXml.Node node) {
        AliasTest test=aliasTest(node);
        return test==null || test.mask==0 || test.mask==3?null:(test.mask==1?"=":"!")+test.identity;
    }

    // A fragment can export its binary decisions when every item was transparent.
    // The rows themselves carry the proof through cached includes and trim wrappers.
    private static final class GuardedPaths extends ArrayList<List<XmlText>> {
        private static final long serialVersionUID=1L;
        final Map<String,Integer> tests;
        // A short-circuit choice need not decide every binding. For these
        // rows only, store the observed signs explicitly (+ NULL, - present).
        final List<Map<String,Integer>> facts;
        GuardedPaths(List<List<XmlText>> paths,Map<String,Integer> tests) {
            super(paths);
            this.tests=tests;
            facts=null;
        }
        GuardedPaths(List<List<XmlText>> paths,List<Map<String,Integer>> facts) {
            super(paths);
            tests=Collections.emptyMap();
            this.facts=facts;
        }
    }

    private List<Map<String,Integer>> explicitRows(int size,Map<String,Integer> tests,int at) throws Unresolved {
        if (tests.isEmpty()) return Collections.nCopies(size,Collections.emptyMap());
        reserve((long)size*tests.size(),0,at);
        List<Map<String,Integer>> rows=new ArrayList<>(size);
        for (int row=0;row<size;row++) {
            checkpoint();
            Map<String,Integer> facts=new HashMap<>();
            for (Map.Entry<String,Integer> test:tests.entrySet()) {
                int guard=test.getValue();
                boolean first=((row>>>(tests.size()-Math.abs(guard)))&1)==0;
                facts.put(test.getKey(),first==(guard>0)?1:-1);
            }
            rows.add(facts);
        }
        return rows;
    }

    // Each independent binary choice appends a low bit to the product row index.
    // Reuse that bit for a stable DynamicContext binding. A getter or arbitrary
    // OGNL expression could change between reads and must never share this proof.
    private final class AliasTests {
        final Map<String,Integer> decisions=new LinkedHashMap<>();
        boolean transparent=true;
        List<Map<String,Integer>> facts;

        void invalidate() {
            transparent=false;
            decisions.clear();
            facts=null;
        }

        boolean append(Object child,List<List<XmlText>> paths,List<List<XmlText>> choices,int at) throws Unresolved {
            if (child instanceof XmlText) {
                if (((XmlText)child).value.contains("${")) invalidate();
                return false;
            }
            if (choices instanceof GuardedPaths) {
                GuardedPaths right=(GuardedPaths)choices;
                if (right.facts==null && right.tests.isEmpty()) return false;
                if (facts!=null || right.facts!=null) {
                    mergeRows(paths,right,at);
                    return true;
                }
                return correlate(paths,choices,right.tests,at);
            }
            invalidate();
            return false;
        }

        private void mergeRows(List<List<XmlText>> paths,GuardedPaths right,int at) throws Unresolved {
            if (facts==null && decisions.isEmpty() && paths.size()==1) {
                List<List<XmlText>> product=combine(paths,right,at);
                facts=right.facts;
                if (paths!=product) {
                    paths.clear();
                    paths.addAll(product);
                }
                return;
            }
            List<Map<String,Integer>> leftRows=facts!=null?facts:explicitRows(paths.size(),decisions,at);
            List<Map<String,Integer>> rightRows=right.facts!=null?right.facts:explicitRows(right.size(),right.tests,at);
            List<List<XmlText>> output=new ArrayList<>();
            List<Map<String,Integer>> merged=new ArrayList<>();
            for (int i=0;i<paths.size();i++) {
                Map<String,Integer> left=leftRows.get(i);
                next: for (int j=0;j<right.size();j++) {
                    Map<String,Integer> suffix=rightRows.get(j);
                    visit(1+suffix.size(),at);
                    for (Map.Entry<String,Integer> test:suffix.entrySet()) {
                        Integer fixed=left.get(test.getKey());
                        if (fixed!=null && !fixed.equals(test.getValue())) continue next;
                    }
                    if (output.size()>=limit) throw new Unresolved("TEMPLATE_VARIANT_LIMIT",at);
                    int size=paths.get(i).size()+right.get(j).size();
                    reserve(size+left.size()+suffix.size(),size==0?1:0,at);
                    List<XmlText> row=new ArrayList<>(size);
                    row.addAll(paths.get(i));
                    row.addAll(right.get(j));
                    output.add(row);
                    Map<String,Integer> assignments=new HashMap<>(left);
                    assignments.putAll(suffix);
                    merged.add(assignments);
                }
            }
            paths.clear();
            paths.addAll(output);
            decisions.clear();
            facts=merged;
        }

        // Map compatible product indices directly to suffix rows. New tests
        // contribute bits, repeated ones only select a row (possibly inverted).
        private boolean correlate(List<List<XmlText>> paths,List<List<XmlText>> choices,
                                  Map<String,Integer> suffixTests,int at) throws Unresolved {
            int before=decisions.size(),index=0,invert=0;
            int[] positions=new int[suffixTests.size()];
            for (Map.Entry<String,Integer> test:suffixTests.entrySet()) {
                boolean equal=test.getValue()>0;
                int next=decisions.size()+1;
                Integer previous=decisions.putIfAbsent(test.getKey(),equal?next:-next);
                positions[index++]=previous==null?next:Math.abs(previous);
                invert=(invert<<1) | (previous!=null && equal!=(previous>0)?1:0);
            }
            int added=decisions.size()-before;
            if (added==suffixTests.size()) return false;
            long count=(long)paths.size()<<added;
            if (count>limit || count>MAX_CELLS) throw new Unresolved("TEMPLATE_VARIANT_LIMIT",at);
            List<List<XmlText>> output=added==0?paths:new ArrayList<>((int)count);
            for (int row=0;row<count;row++) {
                checkpoint();
                int key=0;
                for (int position:positions) key=(key<<1) | ((row>>>(decisions.size()-position))&1);
                List<XmlText> suffix=choices.get(key^invert),prefix=paths.get(row>>>added);
                if (added==0) {
                    reserve(suffix.size(),0,at);
                    prefix.addAll(suffix);
                } else {
                    int size=prefix.size()+suffix.size();
                    reserve(size,size==0?1:0,at);
                    List<XmlText> combined=new ArrayList<>(size);
                    combined.addAll(prefix);
                    combined.addAll(suffix);
                    output.add(combined);
                }
            }
            if (added!=0) {
                paths.clear();
                paths.addAll(output);
            }
            return true;
        }
    }

    private boolean captureRows(List<Map<String,Integer>> rows,List<List<XmlText>> branch,
                                List<String> rejected,String guard,long entering,int at) throws Unresolved {
        if (entering!=opaqueReads || (branch.size()!=1 && !(branch instanceof GuardedPaths))) return false;
        GuardedPaths nested=branch instanceof GuardedPaths?(GuardedPaths)branch:null;
        List<Map<String,Integer>> inner=nested==null?Collections.singletonList(Collections.emptyMap()):
                nested.facts!=null?nested.facts:explicitRows(branch.size(),nested.tests,at);
        for (int i=0;i<branch.size();i++) {
            if (!safeArm(entering,branch.get(i))) return false;
            reserve(rejected.size()+(guard==null?0:1)+inner.get(i).size(),0,at);
            Map<String,Integer> row=new HashMap<>(inner.get(i));
            for (String key:rejected) row.put(key,activeTests.get(key)=='='?1:-1);
            if (guard!=null) row.put(guard.substring(1),guard.charAt(0)=='='?1:-1);
            rows.add(row);
        }
        return true;
    }

    // A choose executes exactly one arm. Snapshot only when the first
    // unresolved decision is reached while declarations are still legal.
    // The alias table is bounded by the same statement limit as bind().
    private final class Captures {
        final Map<String,String> paths=new LinkedHashMap<>(aliases);
        final Map<String,String> identities=new HashMap<>(bindingIdentity);
        final Set<String> roots=new HashSet<>(externalRoots);
        final Map<String,List<String>> choices=new HashMap<>(fallbacks);

        boolean current() {
            return paths.equals(aliases) && identities.equals(bindingIdentity) && roots.equals(externalRoots) &&
                    choices.equals(fallbacks);
        }

        void restore() {
            if (current()) return;
            aliases.clear();
            aliases.putAll(paths);
            bindingIdentity.clear();
            bindingIdentity.putAll(identities);
            fallbacks.clear();
            fallbacks.putAll(choices);
            externalRoots.clear();
            externalRoots.addAll(roots);
            // A cached fragment can have the same number of declarations
            // but a different path or guard identity in the next arm.
            aliasTests.clear();
            expansions.clear();
        }
    }

    private List<List<XmlText>> choose(MapperXml.Node node,String currentNamespace) throws Unresolved {
        List<String> rejected=new ArrayList<>();
        try {
            List<List<XmlText>> variants=new ArrayList<>();
            boolean otherwise=false,selected=false;
            Captures entry=null,joined=null;
            boolean openOnEveryArm=declarationsOpen;
            List<Map<String,Integer>> rows=new ArrayList<>();
            boolean transparent=true;
            for (MapperXml.Node arm:node.children) {
                visit(1,arm.start);
                if (otherwise) throw new Unresolved("TEMPLATE_CHOOSE_ORDER",arm.start);
                if (!arm.name.equals("when") && !arm.name.equals("otherwise"))
                    throw new Unresolved("TEMPLATE_PATH_PROOF_REQUIRED",arm.start);
                else if (arm.name.equals("otherwise")) otherwise=true;
                if (selected) continue;
                Boolean decision=otherwise?Boolean.TRUE:condition(arm);
                if (Boolean.FALSE.equals(decision)) continue;
                if (decision==null && declarationsOpen && entry==null) entry=new Captures();
                String guard=decision==null?nullTest(arm):null;
                if (decision==null && guard==null) {
                    transparent=false;
                    for (String key:rejected) activeTests.remove(key);
                    rejected.clear();
                }
                long entering=opaqueReads;
                List<List<XmlText>> branch=expandArm(arm,currentNamespace,guard);
                openOnEveryArm&=declarationsOpen;
                if (entry!=null) {
                    if (joined==null) joined=entry.current()?entry:new Captures();
                    else if (!joined.current()) throw new Unresolved("MYBATIS_OGNL_BIND_SCOPE_REQUIRED",arm.start);
                    entry.restore();
                    declarationsOpen=true;
                }
                transparent=transparent && captureRows(rows,branch,rejected,guard,entering,arm.start);
                addAlternative(variants,branch,node.start);
                selected=Boolean.TRUE.equals(decision);
                if (!selected && guard!=null) {
                    String key=guard.substring(1);
                    // Only an undecided capture can reach this point.
                    if (activeTests.putIfAbsent(key,guard.charAt(0)=='='?'!':'=')==null) rejected.add(key);
                }
            }
            if (joined!=null) {
                // Without an exhaustive choice, the untouched entry state is
                // also reachable. A branch-only declaration cannot escape.
                if (!selected && !joined.current())
                    throw new Unresolved("MYBATIS_OGNL_BIND_SCOPE_REQUIRED",node.start);
                joined.restore();
                // A declaration-only choice can be followed by another bind.
                // Any rendered marker in any arm closes the shared scope.
                declarationsOpen=openOnEveryArm;
            }
            if (!selected) {
                List<List<XmlText>> fallback=Collections.singletonList(Collections.emptyList());
                addAlternative(variants,fallback,node.start);
                transparent=transparent && captureRows(rows,fallback,rejected,null,opaqueReads,node.start);
            }
            if (!transparent) return variants;
            if (variants.size()==1 && rows.get(0).isEmpty())
                return new GuardedPaths(variants,Collections.emptyMap());
            if (rows.size()==2 && rows.get(0).size()==1 && rows.get(1).size()==1) {
                String key=rows.get(0).keySet().iterator().next();
                if (Integer.valueOf(-rows.get(0).get(key)).equals(rows.get(1).get(key)))
                    return new GuardedPaths(variants,rows.get(0));
            }
            return new GuardedPaths(variants,rows);
        } finally {
            for (String key:rejected) activeTests.remove(key);
        }
    }

    private List<List<XmlText>> expandContents(MapperXml.Node node,String currentNamespace) throws Unresolved {
        List<List<XmlText>> paths=new ArrayList<>();
        paths.add(new ArrayList<>());
        AliasTests tests=legacy || aliases.isEmpty()?null:new AliasTests();
        for (Object child:node.content) {
            visit(1,child instanceof MapperXml.Node?((MapperXml.Node)child).start:node.start);
            List<List<XmlText>> choices;
            if (child instanceof XmlText) {
                XmlText leaf=(XmlText)child;
                if (!activeTests.isEmpty() && leaf.value.contains("${")) opaqueReads++;
                // XMLSqlSource parses the direct text of an included sql
                // fragment with postParseRequired=false. An iterate ancestor
                // cannot supply indices there. Nested dynamic tags restore
                // post-parsing through their actual parent SqlTag.
                if (!legacyLoops.isEmpty() && !leaf.blank() && !legacyLoops.peek().accept(leaf.value,
                        !"sql".equals(node.name)))
                    throw new Unresolved("IBATIS_ITERATE_BIND_REQUIRED",node.start);
                List<XmlText> rendered=includeText(leaf,node.start);
                if (declarationsOpen && MapperBindings.firstMarker(leaf.value,false)>=0) declarationsOpen=false;
                if (!loops.isEmpty()) {
                    if (rendered.size()==1) MapperBindings.requireLoopScope(rendered.get(0).value,this,node.start);
                    else {
                        MapperBindings.requireLoopScope(concatenate(rendered,node.start),this,node.start);
                    }
                }
                choices=Collections.singletonList(rendered);
            } else {
                MapperXml.Node element=(MapperXml.Node)child;
                if (declarationsOpen && element.name.equals("bind")) {
                    dynamicContext=true;
                    bind(element);
                    if (tests==null) tests=new AliasTests();
                    tests.invalidate();
                    continue;
                }
                // A uniquely selected arm executes in this same DynamicContext.
                // An undecided arm must never publish a declaration to its siblings.
                if (!element.name.equals("include") && !element.name.equals("if") && !element.name.equals("choose"))
                    declarationsOpen=false;
                int previous=aliases.size();
                choices=branch(element,currentNamespace);
                if (aliases.size()!=previous) {
                    if (tests==null) tests=new AliasTests();
                    tests.invalidate();
                }
            }
            if (tests==null || !tests.append(child,paths,choices,node.start))
                paths=combine(paths,choices,node.start);
        }
        // Top-level declarations consume no choice bits. Proofs surviving the
        // final opaque node stay local to this statement and cannot escape
        // through a fragment unless its entire expansion was transparent.
        // A proven static fragment contributes zero bits. Preserve that
        // evidence through includes and trim, so it does not reset a prior
        // binding decision. Never infer transparency from row count alone.
        if (tests!=null && (activeDepth==1 || tests.transparent) &&
                (tests.facts!=null || ((!tests.decisions.isEmpty() || activeDepth>1 && tests.transparent) &&
                tests.decisions.size()<=16 && paths.size()==(1<<tests.decisions.size()))) &&
                includeProperties.isEmpty() &&
                (activeDepth==1 || "foreach".equals(node.name) || "sql".equals(node.name) || "trim".equals(node.name) || "if".equals(node.name) ||
                        "where".equals(node.name) || "set".equals(node.name)))
            return tests.facts!=null?new GuardedPaths(paths,tests.facts):new GuardedPaths(paths,tests.decisions);
        return paths;
    }

    private List<List<XmlText>> combine(List<List<XmlText>> paths,List<List<XmlText>> choices,int at) throws Unresolved {
        long size=(long)paths.size()*choices.size();
        if (size>limit) throw new Unresolved("TEMPLATE_VARIANT_LIMIT",at);
        // Only the left rows are owned by this expansion. Append a deterministic
        // suffix once per path instead of copying every preceding fragment again.
        if (choices.size()==1) {
            List<XmlText> suffix=choices.get(0);
            if (suffix.isEmpty()) return paths;
            reserve(size*suffix.size(),0,at);
            for (List<XmlText> path:paths) {
                checkpoint();
                path.addAll(suffix);
            }
            return paths;
        }
        // Reserve the complete product before allocating any rows. Empty choices
        // still cost a row even when they contribute no source fragments.
        long references=0,emptyLeft=0,emptyRight=0;
        for (List<XmlText> path:paths) {
            references+=(long)path.size()*choices.size();
            if (path.isEmpty()) emptyLeft++;
        }
        for (List<XmlText> choice:choices) {
            references+=(long)choice.size()*paths.size();
            if (choice.isEmpty()) emptyRight++;
        }
        reserve(references,emptyLeft*emptyRight,at);
        List<List<XmlText>> product=new ArrayList<>((int)size);
        for (List<XmlText> path:paths) for (List<XmlText> choice:choices) {
            checkpoint();
            List<XmlText> next=new ArrayList<>(path.size()+choice.size());
            next.addAll(path);
            next.addAll(choice);
            product.add(next);
        }
        return product;
    }

    private static GuardedPaths guardedPair(List<List<XmlText>> paths,String guard) {
        return new GuardedPaths(paths,Collections.singletonMap(guard.substring(1),guard.charAt(0)=='='?1:-1));
    }

    // An include may consist entirely of tests already fixed by the outer
    // capture. Track actual unsafe evaluations, not the syntactic tag depth.
    // Guarded expansion bypasses the fragment cache, including nested includes.
    private long opaqueReads;

    private boolean safeArm(long before,List<XmlText> parts) {
        if (before!=opaqueReads) return false;
        for (XmlText part:parts) if (part.value.contains("${")) return false;
        return true;
    }

    private List<List<XmlText>> branch(MapperXml.Node node,String currentNamespace) throws Unresolved {
        if (!node.name.equals("include") && !node.name.equals("selectKey")) dynamicContext=true;
        if (legacy && node.name.equals("selectKey")) {
            if (node.parent==null || !node.parent.name.equals("insert") ||
                    node.parent.parent==null || !node.parent.parent.name.equals("sqlMap"))
                throw new Unresolved("SELECT_KEY_SCOPE_REQUIRED",node.start);
            return Collections.singletonList(Collections.emptyList());
        }
        if (legacy) return legacyBranch(node,currentNamespace);
        switch (node.name) {
            case "selectKey":
                if (node.parent!=null && (node.parent.name.equals("insert") || node.parent.name.equals("update")) &&
                        node.parent.parent!=null && node.parent.parent.name.equals("mapper"))
                    return Collections.singletonList(Collections.emptyList());
                throw new Unresolved("SELECT_KEY_SCOPE_REQUIRED",node.start);
            case "where": case "set": case "trim":
                List<List<XmlText>> contents=expand(node,currentNamespace);
                for (int i=0;i<contents.size();i++) contents.set(i,trim(node,contents.get(i)));
                return contents;
            case "bind":
                throw new Unresolved("MYBATIS_OGNL_BIND_SCOPE_REQUIRED",node.start);
            case "foreach":
                opaqueReads++;
                return repeat(node,currentNamespace);
            case "if":
                Boolean included=condition(node);
                if (Boolean.FALSE.equals(included))
                    return new GuardedPaths(Collections.singletonList(Collections.emptyList()),Collections.emptyMap());
                if (included==null) declarationsOpen=false;
                String tested=included==null?nullTest(node):null;
                long before=opaqueReads;
                List<List<XmlText>> optional=expandArm(node,currentNamespace,tested);
                if (included!=null) return optional;
                boolean export=tested!=null && optional.size()==1 && safeArm(before,optional.get(0));
                if (tested!=null && optional.size()>1 && optional instanceof GuardedPaths) {
                    List<Map<String,Integer>> rows=new ArrayList<>();
                    if (captureRows(rows,optional,Collections.emptyList(),tested,before,node.start)) {
                        List<List<XmlText>> arms=new ArrayList<>(optional);
                        addAlternative(arms,Collections.singletonList(Collections.emptyList()),node.start);
                        rows.add(Collections.singletonMap(tested.substring(1),tested.charAt(0)=='='?-1:1));
                        return new GuardedPaths(arms,rows);
                    }
                }
                if (optional instanceof GuardedPaths) optional=new ArrayList<>(optional);
                addAlternative(optional,Collections.singletonList(Collections.emptyList()),node.start);
                return export?guardedPair(optional,tested):optional;
            case "choose":
                return choose(node,currentNamespace);
            case "include":
                return include(node,currentNamespace);
            default:
                throw new Unresolved("TEMPLATE_PATH_PROOF_REQUIRED",node.start);
        }
    }

    /** Substitute only values from the enclosing include, never runtime OGNL.
     * Splitting one text node here must not introduce MyBatis append spaces. */
    private List<XmlText> includeText(XmlText leaf,int at) throws Unresolved {
        if (includeProperties.isEmpty() || !leaf.value.contains("${")) return Collections.singletonList(leaf);
        List<XmlText> parts=new ArrayList<>();
        int previous=0;
        long length=leaf.value.length();
        for (int i=0;(i=leaf.value.indexOf("${",i))>=0;) {
            checkpoint();
            int close=leaf.value.indexOf('}',i+2);
            if (close<0 || close-i>130 || i>0 && leaf.value.charAt(i-1)=='\\')
                throw new Unresolved("FRAGMENT_PROPERTY_REQUIRED",at);
            String value=includeProperties.get(leaf.value.substring(i+2,close));
            if (value==null) throw new Unresolved("FRAGMENT_PROPERTY_REQUIRED",at);
            length+=value.length()-(close+1-i);
            if (length>maxCharacters || parts.size()+cells>MAX_CELLS-4) throw new Unresolved("TEMPLATE_VARIANT_LIMIT",at);
            if (i>previous) parts.add(leaf.slice(previous,i,previous==0 && leaf.appendStart));
            parts.add(XmlText.generated(value,i==0 && leaf.appendStart));
            previous=i=close+1;
        }
        if (previous<leaf.value.length()) parts.add(leaf.slice(previous,leaf.value.length(),false));
        return parts;
    }

    // Include properties are lexical. Resolve attributes without modifying a shared node.
    private String attribute(MapperXml.Node node,String name) throws Unresolved {
        String raw=node.attributes.get(name);
        if (raw==null || !raw.contains("${")) return raw;
        if (includeProperties.isEmpty()) throw new Unresolved("FRAGMENT_PROPERTY_REQUIRED",node.start);
        return concatenate(includeText(XmlText.generated(raw,false),node.start),node.start);
    }

    private Map<String,String> properties(MapperXml.Node node) throws Unresolved {
        if (node.children.isEmpty()) return includeProperties;
        visit(includeProperties.size(),node.start);
        Map<String,String> scoped=new LinkedHashMap<>(includeProperties);
        Set<String> declared=new HashSet<>();
        for (MapperXml.Node property:node.children) {
            visit(1,property.start);
            String key=property.attributes.get("name"),value=property.attributes.get("value");
            // Every sibling is evaluated in the caller's context. Only a
            // completed single static token may enter the callee's scope.
            if (value!=null && value.contains("${")) {
                if (value.length()>maxCharacters) throw new Unresolved("TEMPLATE_VARIANT_LIMIT",property.start);
                value=attribute(property,"value");
            }
            if (!property.name.equals("property") || property.attributes.size()!=2 || !property.content.isEmpty() ||
                    !MapperBindings.property(key) || key.length()>128 || !declared.add(key) ||
                    value==null || !STATIC_TOKEN.matcher(value).matches())
                throw new Unresolved("FRAGMENT_PROPERTY_REQUIRED",property.start);
            scoped.put(key,value);
            if (scoped.size()>128) throw new Unresolved("TEMPLATE_VARIANT_LIMIT",property.start);
        }
        return scoped;
    }

    // Per statement only. combine() reads these rows as right operands and
    // copies their references, preserving the original owner and XML offsets.
    private final Map<MapperXml.Node,Expansion> expansions=new IdentityHashMap<>();

    private final class Expansion {
        final int depth=activeDepth,aliasesAtEntry=aliases.size(),loopsAtEntry=loopOrdinal;
        final boolean open=declarationsOpen;
        final long trimmed=trimUnits,joined=joinedUnits,opaqueAtEntry=opaqueReads;
        boolean opaque;
        int visits=remainingVisits,references=cells,empty=emptyPaths;
        boolean openAfter,dynamicAfter;
        List<List<XmlText>> rows;

        void remember(MapperXml.Node fragment,List<List<XmlText>> result) {
            if (loopsAtEntry!=loopOrdinal || trimmed!=trimUnits || joined!=joinedUnits || aliasesAtEntry!=aliases.size()) return;
            visits-=remainingVisits;
            references=cells-references;
            empty=emptyPaths-empty;
            opaque=opaqueAtEntry!=opaqueReads;
            openAfter=declarationsOpen;
            dynamicAfter=dynamicContext;
            rows=result;
            expansions.put(fragment,this);
        }

        boolean reusable() {
            return depth==activeDepth && open==declarationsOpen && aliasesAtEntry==aliases.size();
        }

        List<List<XmlText>> replay(int at) throws Unresolved {
            // Logical fan-out limits still apply, even to empty include diamonds.
            visit(visits,at);
            reserve(references,empty,at);
            if (opaque) opaqueReads++;
            declarationsOpen=openAfter;
            dynamicContext|=dynamicAfter;
            return rows;
        }
    }

    private List<List<XmlText>> include(MapperXml.Node node,String currentNamespace) throws Unresolved {
        String id=node.attributes.get("refid");
        if (id==null || legacy && !node.children.isEmpty() || id.contains("$"))
            throw new Unresolved("FRAGMENT_REFERENCE_REQUIRED",node.start);
        MapperXml.Node fragment=fragments.resolve(id,currentNamespace,legacy);
        if (fragment==null) throw new Unresolved("FRAGMENT_REFERENCE_REQUIRED",node.start);
        String namespace=fragment.parent.attributes.getOrDefault("namespace","");
        if (!visiting.add(fragment)) throw new Unresolved("FRAGMENT_REFERENCE_CYCLE",node.start);
        Map<String,String> outer=includeProperties;
        try {
            includeProperties=properties(node);
            if (!includeProperties.isEmpty()) opaqueReads++;
            try {
                if (legacyParent!=null || !loops.isEmpty() || !includeProperties.isEmpty() || !activeTests.isEmpty())
                    return expand(fragment,namespace);
                Expansion cached=expansions.get(fragment);
                if (cached!=null && cached.reusable()) return cached.replay(fragment.start);
                Expansion snapshot=new Expansion();
                List<List<XmlText>> result=expand(fragment,namespace);
                snapshot.remember(fragment,result);
                return result;
            } catch (Unresolved issue) {
                throw issue.included(fragment,node.start);
            }
        } finally {
            includeProperties=outer;
            visiting.remove(fragment);
        }
    }

    private static final Set<String> LEGACY_UNARY=new HashSet<>(Arrays.asList("isNull","isNotNull","isEmpty","isNotEmpty",
            "isPropertyAvailable","isNotPropertyAvailable","isParameterPresent","isNotParameterPresent"));
    private static final Set<String> LEGACY_BINARY=new HashSet<>(Arrays.asList("isEqual","isNotEqual","isGreaterThan",
            "isGreaterEqual","isLessThan","isLessEqual"));

    private List<List<XmlText>> legacyBranch(MapperXml.Node node,String currentNamespace) throws Unresolved {
        if (node.name.equals("include")) return include(node,currentNamespace);
        if (!legacyLoops.isEmpty()) {
            if (!node.attributes.getOrDefault("prepend","").isEmpty() ||
                    node.name.endsWith("PropertyAvailable"))
                throw new Unresolved("IBATIS_ITERATE_SHAPE_REQUIRED",node.start);
            return legacyConditional(node,currentNamespace);
        }
        // Includes are transparent to the runtime tag parent.
        if (legacyParent!=null && ("dynamic".equals(node.name) ||
                !"dynamic".equals(legacyParent.name) && !node.attributes.getOrDefault("prepend","").isEmpty()))
            throw new Unresolved("IBATIS_TEMPLATE_PATH_REQUIRED",node.start);
        if (node.name.equals("dynamic")) return legacyDynamic(node,currentNamespace);
        return legacyConditional(node,currentNamespace);
    }

    private List<List<XmlText>> legacyConditional(MapperXml.Node node,String currentNamespace) throws Unresolved {
        if (node.name.equals("iterate")) return legacyIterations(node,currentNamespace);
        if (!LEGACY_UNARY.contains(node.name) && !LEGACY_BINARY.contains(node.name))
            throw new Unresolved("IBATIS_TEMPLATE_PATH_REQUIRED",node.start);
        boolean binary=LEGACY_BINARY.contains(node.name),parameter=node.name.endsWith("ParameterPresent");
        legacyAttributes(node,binary?new String[]{"property","compareValue","compareProperty"}:
                parameter?new String[0]:new String[]{"property"});
        String compared=node.attributes.get("compareProperty");
        // ConditionalTagHandler resolves property through IterateContext.
        // compareProperty is read directly from the root parameter.
        String property=node.attributes.get("property");
        boolean indexed=!legacyLoops.isEmpty() && legacyLoops.peek().owns(property);
        if (!parameter && !indexed && !MapperBindings.property(property) || binary &&
                (node.attributes.containsKey("compareValue")== (compared!=null) || compared!=null && !MapperBindings.property(compared)))
            throw new Unresolved("IBATIS_CONDITION_CONTRACT_REQUIRED",node.start);
        if (parameter) {
            parameterTested=true;
            if (parameterPresent!=node.name.equals("isParameterPresent"))
                return Collections.singletonList(Collections.emptyList());
            if (node.children.isEmpty() && legacyLoops.isEmpty()) return Collections.singletonList(legacyWrap(node,node.texts));
        }
        if (node.children.isEmpty() && legacyLoops.isEmpty()) return Arrays.asList(legacyWrap(node,node.texts),Collections.emptyList());
        // A skipped outer condition emits no SQL and consumes no inner binds.
        // Keep the inner path order and let the enclosing dynamic tag remove
        // only its own first active prepend.
        List<List<XmlText>> variants=legacyBody(node,currentNamespace);
        List<List<XmlText>> paths=new ArrayList<>();
        boolean empty=false;
        for (List<XmlText> body:variants) {
            if (body.stream().allMatch(XmlText::blank)) {
                if (empty) continue;
                empty=true;
            }
            reserve(body.size()+3L,0,node.start);
            paths.add(legacyWrap(node,body));
        }
        if (!parameter && !empty) addAlternative(paths,Collections.singletonList(Collections.emptyList()),node.start);
        return paths;
    }

    private final Deque<MapperBindings.LegacyIteration> legacyLoops=new ArrayDeque<>();

    private List<List<XmlText>> legacyIterations(MapperXml.Node node,String currentNamespace) throws Unresolved {
        int depth=legacyLoops.size();
        String parent=depth==0?"":legacyLoops.peek().childPrefix();
        checkpoint();
        if (activeDepth>=maxDepth) throw new Unresolved("TEMPLATE_DEPTH_LIMIT",node.start);
        // IterateContext.getEndProperty in 2.3.4.726 splits at the first
        // indexed parent. A second ancestor leaves a partially indexed suffix.
        if (depth>1) throw new Unresolved("IBATIS_ITERATE_BIND_REQUIRED",node.start);
        legacyAttributes(node,"property","conjunction");
        String property=node.attributes.get("property"),open=node.attributes.get("open"),close=node.attributes.get("close");
        // IterateTagHandler emits no implicit parentheses or separator.
        // Keep spacing verbatim and let each expanded SQL path prove its syntax.
        String conjunction=node.attributes.getOrDefault("conjunction","");
        String local=property!=null && property.startsWith(parent)?property.substring(parent.length()):null;
        boolean wrapped=open!=null && close!=null && open.trim().endsWith("(") && close.trim().equals(")");
        if (!MapperBindings.property(local) || !wrapped && (open!=null || close!=null) ||
                !(conjunction.trim().isEmpty() || ",".equals(conjunction.trim()) ||
                        "OR".equalsIgnoreCase(conjunction.trim()) || "AND".equalsIgnoreCase(conjunction.trim())))
            throw new Unresolved("IBATIS_ITERATE_SHAPE_REQUIRED",node.start);
        int maximum=bound(node,property.replace("[]",""));
        // Keep the active collection while expanding included fragments.
        // Their leaves must bind in this use site, never a cached sibling loop.
        MapperBindings.LegacyIteration iteration=new MapperBindings.LegacyIteration(property);
        List<List<XmlText>> bodies;
        legacyLoops.push(iteration);
        try {
            bodies=legacyBody(node,currentNamespace);
        } finally {
            legacyLoops.pop();
        }
        if (!iteration.readsItem()) throw new Unresolved("IBATIS_ITERATE_BIND_REQUIRED",node.start);
        if (!legacyLoops.isEmpty()) legacyLoops.peek().nestedItem();
        return iterations(node,maximum,bodies,open,close,conjunction);
    }

    private static void legacyAttributes(MapperXml.Node node,String... arguments) throws Unresolved {
        Set<String> allowed=new HashSet<>(Arrays.asList("prepend","open","close"));
        Collections.addAll(allowed,arguments);
        for (Map.Entry<String,String> attribute:node.attributes.entrySet()) {
            if (!allowed.contains(attribute.getKey()) || attribute.getValue().indexOf('$')>=0 ||
                    attribute.getValue().indexOf('#')>=0 || attribute.getValue().chars().anyMatch(c->c=='\r' || c=='\n' || c=='\t'))
                throw new Unresolved("IBATIS_TEMPLATE_ATTRIBUTE_REQUIRED",node.start);
        }
    }

    private MapperXml.Node legacyParent;
    private Set<XmlText> prepends;

    private List<List<XmlText>> legacyBody(MapperXml.Node node,String currentNamespace) throws Unresolved {
        MapperXml.Node outer=legacyParent;
        legacyParent=node;
        try {
            return expand(node,currentNamespace);
        } finally {
            legacyParent=outer;
        }
    }

    private List<List<XmlText>> legacyDynamic(MapperXml.Node node,String currentNamespace) throws Unresolved {
        legacyAttributes(node);
        boolean suppress=!node.attributes.getOrDefault("prepend","").isEmpty();
        Set<XmlText> markers=Collections.newSetFromMap(new IdentityHashMap<>());
        List<List<XmlText>> paths;
        prepends=markers;
        try {
            paths=legacyBody(node,currentNamespace);
        } finally {
            prepends=null;
        }
        List<List<XmlText>> result=new ArrayList<>(paths.size());
        for (List<XmlText> path:paths) {
            if (suppress) for (int i=0;i<path.size();i++) if (markers.contains(path.get(i))) {
                // A shared include may supply this same path to another
                // parent. Suppression belongs to this dynamic node alone.
                path=new ArrayList<>(path);
                path.remove(i);
                break;
            }
            result.add(legacyWrap(node,path));
        }
        return result;
    }

    private List<XmlText> legacyWrap(MapperXml.Node node,List<XmlText> body) {
        if (body.stream().allMatch(part->part.blank())) return body;
        List<XmlText> result=new ArrayList<>();
        legacyAffix(result,node,"prepend");
        legacyAffix(result,node,"open");
        result.addAll(body);
        legacyAffix(result,node,"close");
        return result;
    }

    private void legacyAffix(List<XmlText> result,MapperXml.Node node,String key) {
        String value=node.attributes.getOrDefault(key,"");
        if (value.isEmpty()) return;
        XmlText affix=XmlText.generated(value,false);
        if (prepends!=null && "prepend".equals(key)) prepends.add(affix);
        result.add(affix);
    }

    private List<List<XmlText>> repeat(MapperXml.Node node,String currentNamespace) throws Unresolved {
        String property=attribute(node,"collection"),item=attribute(node,"item");
        String open=attribute(node,"open"),close=attribute(node,"close"),separator=attribute(node,"separator");
        if (separator==null) separator="";
        String nullable=attribute(node,"nullable");
        String index=attribute(node,"index");
        if (!MapperBindings.property(property) || item!=null && !Loop.valid(item) || index!=null && !Loop.valid(index) ||
                open!=null && (open.contains("#{") || open.contains("${")) ||
                close!=null && (close.contains("#{") || close.contains("${")) ||
                !Arrays.asList("",",","OR","AND").contains(separator.trim().toUpperCase(Locale.ROOT)) ||
                nullable!=null && !nullable.equals("true") && !nullable.equals("false"))
            throw new Unresolved("MYBATIS_FOREACH_SHAPE_REQUIRED",node.start);
        if (item!=null && item.equals(index) || aliases.containsKey(item) || aliases.containsKey(index) || loops.size()>=32 ||
                loops.stream().anyMatch(loop->loop.owns(item) || loop.owns(index)))
            throw new Unresolved("MYBATIS_FOREACH_BIND_REQUIRED",node.start);
        String key=collectionPath(property,node.start);
        int bound=bound(node,key);
        Loop owner=new Loop(item,index,key);
        loops.push(owner);
        List<List<XmlText>> bodies;
        try { bodies=expand(node,currentNamespace); }
        finally { loops.pop(); }
        loopOwners.put(Integer.toString(loopOrdinal),owner);
        return iterations(node,bound,bodies,open,close,separator);
    }

    private String collectionPath(String name,int at) throws Unresolved {
        if (fallbacks.containsKey(name)) throw new Unresolved("MYBATIS_FOREACH_BOUND_REQUIRED",at);
        if (loops.isEmpty() || outerProperty(name)) return property(name,at);
        // A nested loop may read any enclosing item. Never borrow a bound
        // from an unrelated input, an index or the enclosing collection itself.
        for (Loop owner:loops) {
            if (owner.item!=null && name.startsWith(owner.item+"."))
                return extendPath(owner.collection,name,owner.item.length(),at,"MYBATIS_FOREACH_BIND_REQUIRED");
        }
        throw new Unresolved("MYBATIS_FOREACH_BIND_REQUIRED",at);
    }

    private int bound(MapperXml.Node node,String property) throws Unresolved {
        Integer bound=collectionBound.apply(property);
        if (bound==null || bound<0) throw new Unresolved(legacy?"IBATIS_ITERATE_BOUND_REQUIRED":"MYBATIS_FOREACH_BOUND_REQUIRED",node.start);
        if (bound+1L>limit || bound+1L>MAX_CELLS) throw new Unresolved("TEMPLATE_VARIANT_LIMIT",node.start);
        return bound;
    }

    private List<List<XmlText>> iterations(MapperXml.Node node,int bound,List<List<XmlText>> bodies,
                                           String open,String close,String separator) throws Unresolved {
        List<List<XmlText>> paths=new ArrayList<>();
        paths.add(Collections.emptyList());
        int loop=loopOrdinal++;
        XmlText closer=close==null?null:XmlText.generated(close,true);
        XmlText first=XmlText.generated("",true), repeating=XmlText.generated(separator,true);
        List<List<XmlText>> prefixes=Collections.singletonList(legacy || open==null?Collections.emptyList():
                Collections.singletonList(XmlText.generated(open,true)));
        for (int count=1;count<=bound;count++) {
            // Transparent captured decisions are statement-local. After the
            // first iteration a prefix can only continue with its own decision
            // row. Any item-dependent or opaque condition keeps the full product.
            boolean stable=count>1 && bodies instanceof GuardedPaths;
            long combinations=stable?prefixes.size():(long)prefixes.size()*bodies.size();
            if (combinations>limit-paths.size() || combinations>MAX_CELLS)
                throw new Unresolved("TEMPLATE_VARIANT_LIMIT",node.start);
            List<List<XmlText>> next=new ArrayList<>((int)combinations);
            for (int row=0;row<combinations;row++) {
                List<XmlText> prefix=prefixes.get(stable?row:row/bodies.size());
                List<XmlText> body=bodies.get(stable?row:row%bodies.size());
                checkpoint();
                int size=prefix.size()+body.size()+(legacy?4:2);
                reserve(size,0,node.start);
                List<XmlText> path=new ArrayList<>(size);
                path.addAll(prefix);
                boolean emitted=false;
                if (legacy && body.stream().anyMatch(part->!part.blank())) {
                    // iBATIS inserts affixes before the entire fragment, including
                    // leading whitespace. Empty nested lists consume an index only.
                    if (!prefix.contains(first)) {
                        legacyAffix(path,node,"prepend");
                        path.add(first);
                        if (open!=null) path.add(XmlText.generated(open,false));
                    } else path.add(repeating);
                    emitted=true;
                }
                for (XmlText part:body) {
                    if (!legacy && !emitted && !part.blank()) {
                        path.add(prefix.contains(first)?repeating:first);
                        emitted=true;
                    }
                    path.add(part.inIteration(loop,count-1));
                }
                boolean closePath=closer!=null && (!legacy || emitted || prefix.contains(first));
                if (closePath) path.add(closer);
                next.add(closePath?path.subList(0,path.size()-1):path);
                iterationUnits+=pathLength(path,legacy,maxCharacters-iterationUnits,node.start);
                paths.add(path);
            }
            prefixes=next;
        }
        return paths;
    }

    private Boolean condition(MapperXml.Node node) throws Unresolved {
        String test=attribute(node,"test");
        if (test==null || test.trim().isEmpty()) throw new Unresolved("TEMPLATE_TEST_REQUIRED",node.start);
        if (!test.contains("_databaseId")) {
            AliasTest bound=aliasTest(node);
            if (bound==null) {
                opaqueReads++;
                return null;
            }
            if (bound.mask==0) return Boolean.FALSE;
            if (bound.mask==3) return Boolean.TRUE;
            Character known=activeTests.get(bound.identity);
            return known==null?null:(bound.mask==1)==(known=='=');
        }
        if (!test.equals(node.attributes.get("test")))
            throw new Unresolved("DATABASE_ID_ATTRIBUTE_REQUIRED",node.start);
        if (databaseId==null) throw new Unresolved("DATABASE_ID_SELECTION_REQUIRED",node.start);
        boolean selected=DatabaseTest.parse(test,node.start,databaseId).selected;
        if (!visiting.isEmpty()) includedVendorTests.add(node);
        return selected;
    }

    /** Parse both sides even when one decides the result. Vendor literals
     * still need source coordinates and unsupported binding reads need review. */
    private abstract static class ComparisonTest {
        final String text;
        int cursor;
        private int terms;

        ComparisonTest(String text) { this.text=text; }

        final int parseMask() {
            int mask=or(0);
            space();
            return cursor==text.length()?mask:-1;
        }

        final void space() {
            while (cursor<text.length() && " \t\r\n".indexOf(text.charAt(cursor))>=0) cursor++;
        }
        final boolean take(String token) {
            space();
            if (!text.startsWith(token,cursor)) return false;
            int end=cursor+token.length();
            if (Character.isJavaIdentifierStart(token.charAt(0)) && end<text.length() &&
                    Character.isJavaIdentifierPart(text.charAt(end))) return false;
            cursor=end;
            return true;
        }
        private int or(int depth) {
            int mask=and(depth);
            while (mask>=0 && (take("or") || take("||"))) {
                int right=and(depth);
                if (right<0) return -1;
                mask|=right;
            }
            return mask;
        }
        private int and(int depth) {
            int mask=term(depth);
            while (mask>=0 && (take("and") || take("&&"))) {
                int right=term(depth);
                if (right<0) return -1;
                mask&=right;
            }
            return mask;
        }
        private int term(int depth) {
            if (depth>=32 || terms>=128) return -1;
            boolean negate=take("!") || take("not");
            if (take("(")) {
                int value=or(depth+1);
                if (value<0 || !take(")")) return -1;
                return negate?value^3:value;
            }
            terms++;
            return comparison(negate);
        }
        final int operator() {
            if (take("==") || take("eq")) return 1;
            if (take("!=") || take("neq")) return 2;
            return -1;
        }
        abstract int comparison(boolean negate);
    }

    private static final class AliasTest extends ComparisonTest {
        private static final Pattern NAME=Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
        private final Map<String,String> bindings;
        private String identity;
        final int mask;

        private final Map<String,Character> known;

        AliasTest(String text,Map<String,String> bindings,Map<String,Character> known) {
            super(text);
            this.bindings=bindings;
            this.known=known;
            mask=parseMask();
        }
        private String name() {
            space();
            Matcher match=NAME.matcher(text).region(cursor,text.length());
            if (!match.lookingAt()) return null;
            cursor=match.end();
            return match.group();
        }
        @Override int comparison(boolean negate) {
            if (negate) return -1;
            String left=name();
            int polarity=operator();
            if (left==null || polarity<0) return -1;
            String right=name();
            if (right==null || "null".equals(left)=="null".equals(right)) return -1;
            String key=bindings.get("null".equals(left)?right:left);
            if (key==null) return -1;
            Character fixed=known.get(key);
            if (fixed!=null) return (polarity==1)==(fixed=='=')?3:0;
            if (identity!=null && !identity.equals(key)) return -1;
            identity=key;
            return polarity;
        }
    }

    static final class DatabaseTest extends ComparisonTest {
        private static final Pattern LITERAL=Pattern.compile("(['\"])([A-Za-z0-9_. -]{1,128})\\1");
        final List<Span> literals=new ArrayList<>();
        private final String vendor;
        final boolean selected;

        private DatabaseTest(String text,int at,String vendor) throws Unresolved {
            super(text);
            this.vendor=vendor;
            int result=parseMask();
            if (result<0) throw new Unresolved("DATABASE_ID_TEST_CONTRACT_REQUIRED",at);
            selected=result==3;
        }

        static DatabaseTest parse(String text,int at,String vendor) throws Unresolved {
            return new DatabaseTest(text,at,vendor);
        }
        @Override int comparison(boolean negate) {
            boolean left=take("_databaseId");
            boolean nullLiteral=!left && take("null");
            String literal=left || nullLiteral?null:literal();
            if (!left && !nullLiteral && literal==null) return -1;
            // Only a method call may take an unparenthesized unary NOT.
            // !value == other would negate the operand, not the comparison.
            boolean method=take(".");
            if (negate && !method || method && (nullLiteral || !take("equals") || !take("("))) return -1;
            int polarity=method?1:operator();
            if (polarity<0) return -1;
            if (left) {
                nullLiteral=take("null");
                if (!nullLiteral) literal=literal();
            } else if (!take("_databaseId")) return -1;
            if (!nullLiteral && literal==null || method && !take(")")) return -1;
            boolean equal=!nullLiteral && vendor.equals(literal);
            boolean selected=polarity==1?equal:!equal;
            return selected!=negate?3:0;
        }
        private String literal() {
            space();
            Matcher match=LITERAL.matcher(text).region(cursor,text.length());
            if (!match.lookingAt() || "'".equals(match.group(1)) && match.group(2).length()==1) return null;
            literals.add(new Span(match.start(2),match.end(2)));
            cursor=match.end();
            return match.group(2);
        }
    }

    /** A filtered MyBatis context concatenates child appends, then appends its trimmed buffer once to its parent. */
    private List<XmlText> trim(MapperXml.Node node,List<XmlText> input) throws Unresolved {
        String prefix=attribute(node,"prefix"),suffix=attribute(node,"suffix");
        String prefixes=attribute(node,"prefixOverrides"),suffixes=attribute(node,"suffixOverrides");
        if (node.name.equals("where")) {
            prefix="WHERE"; suffix=null; prefixes="AND |OR |AND\n|OR\n|AND\r|OR\r|AND\t|OR\t"; suffixes="";
        } else if (node.name.equals("set")) { prefix="SET"; suffix=null; prefixes=","; suffixes=","; }
        if (Arrays.asList(prefix,suffix,prefixes,suffixes).stream().anyMatch(v->v!=null && (v.contains("${") || v.contains("#{"))))
            throw new Unresolved("TEMPLATE_PROPERTY_CONTEXT_REQUIRED",node.start);
        int length=pathLength(input,true,maxCharacters-trimUnits,node.start);
        trimUnits+=length;
        StringBuilder text=new StringBuilder(length);
        for (XmlText part:input) {
            checkpoint();
            text.append(part.value);
        }
        int lo=0,hi=text.length();
        while (lo<hi && text.charAt(lo)<=' ') {
            if ((++lo&4095)==0) SqlEngine.checkAnalysisCancellation();
        }
        while (hi>lo && text.charAt(hi-1)<=' ') {
            if ((--hi&4095)==0) SqlEngine.checkAnalysisCancellation();
        }
        if (lo==hi) return Collections.singletonList(XmlText.generated("",true));
        String upper=text.substring(lo,hi).toUpperCase(Locale.ENGLISH);
        lo+=override(upper,prefixes,true);
        hi-=override(upper,suffixes,false);
        if (lo>hi || lo<text.length() && Character.isLowSurrogate(text.charAt(lo)) ||
                hi>0 && Character.isHighSurrogate(text.charAt(hi-1)))
            throw new Unresolved("TEMPLATE_TRIM_OVERLAP",node.start);
        trimUnits+=(prefix==null?0L:prefix.length()+1L)+(suffix==null?0L:suffix.length()+1L);
        if (trimUnits>maxCharacters) throw new Unresolved("TEMPLATE_VARIANT_LIMIT",node.start);
        List<XmlText> result=new ArrayList<>();
        if (prefix!=null) result.add(XmlText.generated(prefix+" ",true));
        int at=0;
        for (XmlText part:input) {
            int a=Math.max(lo-at,0),b=Math.min(hi-at,part.value.length());
            if (a<b) result.add(part.slice(a,b,result.isEmpty()));
            at+=part.value.length();
        }
        if (suffix!=null) result.add(XmlText.generated(" "+suffix,result.isEmpty()));
        if (result.isEmpty()) result.add(XmlText.generated("",true));
        return result;
    }
    private static int override(String upper,String options,boolean prefix) {
        if (options==null || options.isEmpty()) return 0;
        StringTokenizer values=new StringTokenizer(options,"|");
        int tokens=0;
        while (values.hasMoreTokens()) {
            if ((tokens++&127)==0) SqlEngine.checkAnalysisCancellation();
            String item=values.nextToken().toUpperCase(Locale.ENGLISH);
            if (prefix?upper.startsWith(item):upper.endsWith(item) || upper.endsWith(item.trim())) return item.trim().length();
        }
        return 0;
    }
}
