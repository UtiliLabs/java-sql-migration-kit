package io.utililabs.jsm.extract;

import io.utililabs.jsm.source.DecodedOffsets;

import com.github.javaparser.*;
import com.github.javaparser.ast.*;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import java.sql.JDBCType;
import java.time.DateTimeException;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Period;
import java.time.LocalDate;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.Month;
import java.time.OffsetDateTime;
import java.time.OffsetTime;
import java.time.ZoneOffset;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.time.temporal.ChronoField;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAccessor;
import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.*;
import io.utililabs.jsm.source.*;
import io.utililabs.jsm.sql.*;

/** Extract SQL only from calls with a resolved JDBC receiver. The application is never compiled or loaded. */
public final class JdbcSource {
    private static <T extends Node> Optional<T> ancestor(Node node,Class<T> type) {
        while (node!=null) {
            node=node.getParentNode().orElse(null);
            if (type.isInstance(node)) return Optional.of(type.cast(node));
        }
        return Optional.empty();
    }

    static final class SourceProblem extends IllegalArgumentException {
        private static final long serialVersionUID=1L;
        final int offset;
        SourceProblem(String code,int offset) {
            super(code);
            this.offset=offset;
        }
    }

    private final transient String java;
    private transient java.util.function.IntFunction<int[]> callLocations;

    private UnitPlan bindingProblem(String id,int offset,String code,MapperBindings markers,MethodCallExpr call) {
        if (callLocations==null) callLocations=Span.indexedLocations(java);
        int name=translatedOffset(call.getName().getBegin().orElse(null));
        int[] caller=callLocations.apply(name<0?start(call):sourceView.original(name));
        return new UnitPlan(id,offset,code,Collections.emptyList(),"",markers.argumentFlow(caller));
    }
    private final transient SourceView sourceView;

    /** JLS 3.3 translation precedes comments, literals and line numbering. */
    private static final class SourceView {
        final String text;
        private final DecodedOffsets positions;

        SourceView(String raw) {
            if (raw.indexOf("\\u")<0) {
                text=raw;
                positions=null;
                return;
            }
            StringBuilder translated=new StringBuilder(raw.length());
            positions=new DecodedOffsets(0);
            int slashes=0,checkpoint=0;
            boolean escaped=false;
            for (int i=0;i<raw.length();) {
                if (i>=checkpoint) {
                    SqlEngine.checkAnalysisCancellation();
                    checkpoint=i+4096;
                }
                int start=i;
                char c=raw.charAt(i++);
                boolean eligible=escaped || (slashes&1)==0;
                escaped=c=='\\' && eligible && i<raw.length() && raw.charAt(i)=='u';
                if (escaped) {
                    do {
                        if ((++i&4095)==0) SqlEngine.checkAnalysisCancellation();
                    } while (i<raw.length() && raw.charAt(i)=='u');
                    if (i>raw.length()-4) throw new SourceProblem("JAVA_UNICODE_TRANSLATION_REQUIRED",start);
                    int value=0;
                    for (int n=0;n<4;n++) {
                        char digit=raw.charAt(i++);
                        int hex=Character.digit(digit,16);
                        if (digit>127 || hex<0) throw new SourceProblem("JAVA_UNICODE_TRANSLATION_REQUIRED",start);
                        value=value*16+hex;
                    }
                    c=(char)value;
                }
                slashes=c=='\\'?slashes+1:0;
                translated.append(c);
                if (escaped) positions.end(translated.length(),i);
            }
            text=translated.toString();
        }

        int original(int offset) {
            if (offset<0 || offset>text.length()) throw new IllegalArgumentException("JAVA_SOURCE_COORDINATES_REQUIRED");
            return positions==null?offset:positions.start(offset);
        }
    }
    private final transient CompilationUnit unit;
    private final int maxParseDepth;
    private Expression scalarLimit;
    private final transient int[] lines;
    private final transient Map<String,String> importedTypes=new HashMap<>();
    private final transient Set<String> shadowedTypes=new HashSet<>();
    private final transient Set<String> localTypeNames=new HashSet<>();
    private final transient Map<String,List<TypeDeclaration<?>>> declaredTypes=new LinkedHashMap<>();
    private final transient Map<MethodDeclaration,MethodScope> scopes=new IdentityHashMap<>();

    /** Lexical uses are indexed once per method. Ambiguous definitions never supply parameter evidence. */
    private final class MethodScope {
        final Map<String,List<VariableDeclarator>> variables=new HashMap<>();
        final Map<String,List<NameExpr>> uses=new HashMap<>();
        final Map<VariableDeclarator,SpringWrites> springWrites=new IdentityHashMap<>();
        final Map<String,List<Parameter>> parameters=new HashMap<>();
        final Set<String> usesOtherThanReceiver=new HashSet<>();
        final Map<String,List<NameExpr>> writes=new HashMap<>();
        final Set<String> scannedCounters=new HashSet<>();
        final Set<String> aliasSources=new LinkedHashSet<>();
        final Map<Expression,Integer> counterSlots=new IdentityHashMap<>();
        final Map<NameExpr,List<Expression>> reachingValues=new IdentityHashMap<>();
        final Map<BlockStmt,List<IfStmt>> exitsByBlock=new IdentityHashMap<>();
        final Map<NameExpr,Boolean> guardFacts=new IdentityHashMap<>();
        MethodScope(MethodDeclaration method) {
            method.walk(node->{
                if (node instanceof IfStmt) {
                    IfStmt branch=(IfStmt)node;
                    Node parent=branch.getParentNode().orElse(null);
                    if (parent instanceof BlockStmt && exits(branch.getThenStmt())!=exits(branch.getElseStmt().orElse(null)))
                        exitsByBlock.computeIfAbsent((BlockStmt)parent,k->new ArrayList<>()).add(branch);
                } else if (node instanceof VariableDeclarator) {
                    VariableDeclarator variable=(VariableDeclarator)node;
                    variables.computeIfAbsent(variable.getNameAsString(),k->new ArrayList<>()).add(variable);
                    Expression initial=variable.getInitializer().orElse(null);
                    if (initial instanceof NameExpr) aliasSources.add(initial.asNameExpr().getNameAsString());
                } else if (node instanceof NameExpr) {
                    NameExpr use=(NameExpr)node;
                    uses.computeIfAbsent(use.getNameAsString(),k->new ArrayList<>()).add(use);
                    Expression operand=outerGroup(use);
                    Node operation=operand.getParentNode().orElse(null);
                    if (operation instanceof AssignExpr && ((AssignExpr)operation).getTarget()==operand ||
                            operation instanceof UnaryExpr && ((UnaryExpr)operation).getOperator().asString().length()==2)
                        writes.computeIfAbsent(use.getNameAsString(),k->new ArrayList<>()).add(use);
                    if (!(operation instanceof MethodCallExpr) || ((MethodCallExpr)operation).getScope().orElse(null)!=operand)
                        usesOtherThanReceiver.add(use.getNameAsString());
                } else if (node instanceof Parameter) {
                    Parameter parameter=(Parameter)node;
                    parameters.computeIfAbsent(parameter.getNameAsString(),k->new ArrayList<>()).add(parameter);
                }
            });
            for (List<IfStmt> branches:exitsByBlock.values()) branches.sort(Comparator.comparingInt(JdbcSource.this::start));
            for (List<NameExpr> assignments:writes.values()) assignments.sort(Comparator.comparingInt(JdbcSource.this::start));
            for (List<NameExpr> references:uses.values()) references.sort(Comparator.comparingInt(JdbcSource.this::start));
        }
    }

    // JavaParser may turn a provider exception into a syntax problem.
    // Preserve the original signal even when a partial AST is returned.
    private static final class ParserInput extends java.io.FilterReader implements Provider {
        private RuntimeException interruptedRead;

        ParserInput(String source) { super(SqlEngine.analysisReader(source)); }

        @Override public int read(char[] buffer,int offset,int length) throws java.io.IOException {
            if (interruptedRead!=null) throw interruptedRead;
            try { return super.read(buffer,offset,length); }
            catch (RuntimeException failure) {
                interruptedRead=failure;
                throw failure;
            }
        }
    }

    public JdbcSource(String source) {
        this(source,io.utililabs.jsm.api.Limits.builder().build().maxParseDepth);
    }

    JdbcSource(String source,int maxParseDepth) {
        this.maxParseDepth=maxParseDepth;
        if (source==null) throw new IllegalArgumentException("JAVA_PARSE_INCOMPLETE");
        java=source;
        sourceView=new SourceView(source);
        String translated=sourceView.text;
        int[] offsets=new int[128];
        int count=1;
        for (int i=0;i<translated.length();i++) {
            if ((i&4095)==0) SqlEngine.checkAnalysisCancellation();
            if (translated.charAt(i)=='\r') {
                if (i+1<translated.length() && translated.charAt(i+1)=='\n') i++;
            } else if (translated.charAt(i)!='\n') continue;
            if (count==offsets.length) offsets=Arrays.copyOf(offsets,count*2);
            offsets[count++]=i+1;
        }
        lines=Arrays.copyOf(offsets,count);
        JavaParser parser=new JavaParser(new ParserConfiguration().setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_21)
                .setPreprocessUnicodeEscapes(false).setAttributeComments(false).setTabSize(1));
        ParseResult<CompilationUnit> parsed;
        try (ParserInput input=new ParserInput(translated)) {
            parsed=parser.parse(ParseStart.COMPILATION_UNIT,input);
            if (input.interruptedRead!=null) throw input.interruptedRead;
            SqlEngine.checkAnalysisCancellation();
        } catch (java.io.IOException failure) {
            throw new java.io.UncheckedIOException(failure);
        } catch (StackOverflowError exhausted) {
            // The external parser descends before it exposes the AST. Discard its entire state.
            throw new IllegalArgumentException("JAVA_PARSE_DEPTH_LIMIT",exhausted);
        }
        if (!parsed.isSuccessful() || !parsed.getResult().isPresent()) {
            for (Problem problem:parsed.getProblems()) {
                Position pos=problem.getLocation().flatMap(location->location.getBegin().getRange())
                        .map(range->range.begin).orElse(null);
                int point=translatedOffset(pos);
                if (point>=0) throw new SourceProblem("JAVA_PARSE_INCOMPLETE",sourceView.original(point));
            }
            throw new SourceProblem("JAVA_PARSE_INCOMPLETE",0);
        }
        unit=parsed.getResult().get();
        indexTypes();
        for (ImportDeclaration imp:unit.getImports()) if (!imp.isAsterisk()) {
            String name=imp.getName().getIdentifier(),type=imp.getNameAsString();
            if (imp.isStatic()) {
                shadowedTypes.add(name);
                continue;
            }
            String previous=importedTypes.put(name,type);
            if (previous!=null && !previous.equals(type)) shadowedTypes.add(name);
        }

    }

    /** Check depth while indexing types, before recursive AST operations or SQL extraction. */
    private void indexTypes() {
        Deque<Iterator<Node>> levels=new ArrayDeque<>();
        levels.push(unit.getChildNodes().iterator());
        int visited=0;
        while (!levels.isEmpty()) {
            if ((visited++ & 1023)==0) SqlEngine.checkAnalysisCancellation();
            Iterator<Node> level=levels.peek();
            if (!level.hasNext()) {
                levels.pop();
                continue;
            }
            Node node=level.next();
            if (levels.size()>maxParseDepth) {
                int at=translatedOffset(node.getBegin().orElse(null));
                throw new SourceProblem("JAVA_PARSE_DEPTH_LIMIT",at<0?0:sourceView.original(at));
            }
            if (node instanceof TypeDeclaration<?>) {
                TypeDeclaration<?> type=(TypeDeclaration<?>)node;
                shadowedTypes.add(type.getNameAsString());
                String name=JavaDto.qualifiedName(type);
                if (name.isEmpty()) localTypeNames.add(type.getNameAsString());
                else declaredTypes.computeIfAbsent(name,ignored->new ArrayList<>()).add(type);
            } else if (node instanceof VariableDeclarator && node.getParentNode().orElse(null) instanceof FieldDeclaration) {
                Node owner=node.getParentNode().flatMap(Node::getParentNode).orElse(null);
                if (owner instanceof TypeDeclaration<?>) {
                    VariableDeclarator field=(VariableDeclarator)node;
                    Map<String,VariableDeclarator> fields=nameFields.computeIfAbsent((TypeDeclaration<?>)owner,
                            ignored->new LinkedHashMap<>());
                    String key=field.getNameAsString();
                    fields.put(key,fields.containsKey(key)?null:field);
                }
            } else if (node instanceof com.github.javaparser.ast.type.TypeParameter) {
                shadowedTypes.add(((com.github.javaparser.ast.type.TypeParameter)node).getNameAsString());
            }
            if (!node.getChildNodes().isEmpty()) levels.push(node.getChildNodes().iterator());
        }
    }

    public List<UnitPlan> plan(DialectProfile from,DialectProfile to,SqlEngine engine) {
        return plan(from,to,engine,ignored->{});
    }
    List<UnitPlan> plan(DialectProfile from,DialectProfile to,SqlEngine engine,java.util.function.Consumer<MapperSymbol> symbols) {
        if (unit==null || java==null || sourceView==null) throw new IllegalArgumentException("JAVA_SOURCE_REQUIRED");
        List<UnitPlan> calls=new ArrayList<>();
        Set<Node> consumed=Collections.newSetFromMap(new IdentityHashMap<Node,Boolean>());
        Map<VariableDeclarator,SharedLiteral> shared=new IdentityHashMap<>();
        Map<Expression,VariableDeclarator> constants=new IdentityHashMap<>();
        List<MethodCallExpr> methodCalls=unit.findAll(MethodCallExpr.class);
        Map<VariableDeclarator,Integer> references=privateConstants(constants,methodCalls);
        Set<MethodDeclaration> aliasIndex=Collections.newSetFromMap(new IdentityHashMap<>());
        Map<TextEdit,String> decoded=new IdentityHashMap<>();
        declaredTypes.forEach((name,types)->types.forEach(type->{
            MapperSymbol.EntityReceivers receivers=entityFields(type);
            List<String> bases=directBases(type);
            JavaDto.describe(type,name,start(type),this::dtoValueType,this::implicitDtoJavaLang,this::signature,
                    this::parameterSignature,this::sourceType,symbol->{
                        symbol.entityFields=receivers;
                        symbol.directBases=bases;
                        symbols.accept(symbol);
                    });
            mapperMethodSymbols(type,name,symbols);
            if (type.getAnnotations().stream().anyMatch(annotation->{
                String simple=annotation.getName().getIdentifier(),qualified=resolvedType(annotation.getNameAsString());
                return persistenceType(qualified,simple) && Arrays.asList("Entity","Embeddable","MappedSuperclass","Converter").contains(simple);
            })) symbols.accept(MapperSymbol.jpa(MapperSymbol.Kind.JPA_MANAGED_TYPE,name,"",start(type),null,name));
        }));
        List<AnnotationExpr> annotations=unit.findAll(AnnotationExpr.class);
        Map<Integer,List<AnnotationExpr>> providers=new LinkedHashMap<>();
        Map<Integer,MethodDeclaration> providerMethods=new HashMap<>();
        boolean hasProviders=annotations.stream().anyMatch(site->site.getName().getIdentifier().endsWith("Provider"));
        Set<String> invokedNames=new HashSet<>();
        Map<String,Set<String>> reflected=new HashMap<>();
        Map<String,MapperSymbol> mappings=new HashMap<>();
        Set<String> duplicates=new HashSet<>();
        for (AnnotationExpr declaration:annotations) {
            if (!"SqlResultSetMapping".equals(declaration.getName().getIdentifier()) ||
                    !persistenceType(resolvedType(declaration.getNameAsString()),"SqlResultSetMapping")) continue;
            String name=annotationText(declaration,"name");
            if (name!=null) {
                MapperSymbol mapping=MapperSymbol.resultMap(name,start(declaration),annotationOwner(declaration),resultFields(declaration));
                symbols.accept(mapping);
                if (mappings.putIfAbsent(name,mapping)!=null) duplicates.add(name);
            }
        }
        nativeResults.clear();
        namedDeclarations.clear();
        for (MethodCallExpr call:methodCalls) {
            String method=call.getNameAsString();
            if (hasProviders) {
                invokedNames.add(method);
                indexMemberLookup(call,method,reflected,false);
            }
            if (mapperProxyCall(call,symbols)) continue;
            if (generatedOrm(call,calls)) continue;
            boolean prepare=method.equals("prepareStatement") || method.equals("prepareCall");
            boolean execute=method.equals("execute") || method.equals("executeQuery") || method.equals("executeUpdate") ||
                    method.equals("executeLargeUpdate") || method.equals("addBatch");
            if (call.getArguments().isEmpty()) continue;
            // Statement.addBatch accepts SQL text. Numeric builder arguments
            // are neither SQL expressions nor evidence of a JDBC receiver.
            if (method.equals("addBatch") && (call.getArguments().size()!=1 ||
                    innerGroup(call.getArgument(0)) instanceof IntegerLiteralExpr)) continue;
            boolean namedLookup=method.equals("createNamedQuery");
            boolean objectQuery=method.equals("createQuery");
            boolean hibernateQuery=method.equals("createSelectionQuery") || method.equals("createMutationQuery");
            String queryType=namedLookup || objectQuery || hibernateQuery?ormReceiverType(call):"";
            if ((namedLookup || objectQuery) && entityManager(queryType) ||
                    (namedLookup || objectQuery || hibernateQuery) && queryType.equals("org.hibernate.Session")) {
                Expression query=call.getArgument(0);
                if (query.isNameExpr()) query=localInitializer(query.asNameExpr()).orElse(query);
                consumed.addAll(sqlStrings(query));
                if (namedLookup) {
                    int offset=start(call);
                    Iterator<String> names=queryNames(call.getArgument(0)).iterator();
                    MapperSymbol invocation=MapperSymbol.jpa(MapperSymbol.Kind.JPA_CALL,names.next(),method+"@"+offset,offset,
                            persistenceUnit(call),null);
                    if (call.getArguments().size()>1)
                        invocation.nativeReceiver(call.getArguments().size()==2?
                                resultClassName(ormOrigin(call.getArgument(1),true)):null);
                    if (invocation.name.isEmpty()) invocation.lookupPrefixes(queryPrefixes(query));
                    namedExecution(call,invocation);
                    symbols.accept(invocation);
                    while (names.hasNext()) symbols.accept(invocation.alternativeQuery(names.next()));
                } else {
                    UnitPlan dependency=ormDependency(query,"orm-query@"+start(call),engine);
                    if (dependency!=null) calls.add(dependency);
                }
                continue;
            }
            MapperCall signature=MapperCall.METHODS.get(method);
            if (signature!=null) {
                String framework=signature.framework(receiverType(call));
                if (!framework.isEmpty()) {
                    Expression id=call.getArgument(0);
                    if (id.isNameExpr()) id=localInitializer(id.asNameExpr()).orElse(id);
                    int pos=start(call);
                    Set<String> targets=queryNames(call.getArgument(0));
                    String owner=method+"@"+pos;
                    for (String target:targets) {
                        MapperSymbol lookup=new MapperSymbol(MapperSymbol.Kind.CALL,framework,target,owner,pos);
                        if (target.isEmpty()) lookup.lookupPrefixes(queryPrefixes(id));
                        symbols.accept(lookup);
                    }
                    if (!targets.contains("") && signature.hasParameter(call.getArguments().size()))
                        mapperInputs(call,framework,owner,symbols);
                    if (id.isStringLiteralExpr()) consumed.add(id);
                    continue;
                }
            }
            boolean nativeQuery=method.equals("createNativeQuery");
            boolean spring=SPRING_OPERATIONS.contains(method);
            if (!(prepare || execute || nativeQuery || spring)) continue;
            String type=nativeQuery?ormReceiverType(call):receiverType(call);
            boolean namedSpring=namedSpring(type);
            boolean springJdbc=type.equals("org.springframework.jdbc.core.JdbcTemplate") ||
                    type.equals("org.springframework.jdbc.core.JdbcOperations") ||
                    namedSpring;
            if (spring && !springJdbc) continue;
            Expression argument=innerGroup(call.getArgument(0));
            consumed.addAll(sqlStrings(argument));
            int pos=start(call);
            String id=method+"@"+pos;
            boolean resolved=(prepare && type.equals("java.sql.Connection")) || (execute && type.equals("java.sql.Statement")) ||
                    (execute || spring) && springJdbc ||
                    nativeQuery && (entityManager(type) || type.equals("org.hibernate.Session"));
            if (!resolved) {
                calls.add(new UnitPlan(id,pos,"JAVA_RECEIVER_TYPE_REQUIRED",Collections.emptyList()));
                continue;
            }
            boolean hibernate=nativeQuery && type.equals("org.hibernate.Session");
            if (nativeQuery && call.getArguments().size()>1) {
                Expression argumentType=call.getArgument(1);
                String mapping=argumentType.isClassExpr()?null:stableString(argumentType);
                nativeResults.put(call,new NativeResult(call,mappings.get(mapping),duplicates.contains(mapping)));
            }
            boolean callable=method.equals("prepareCall");
            ConsumerKind consumer=callable?ConsumerKind.CALLABLE:namedSpring?ConsumerKind.SPRING_NAMED:hibernate?ConsumerKind.HIBERNATE:nativeQuery?ConsumerKind.JPA:prepare || springJdbc?ConsumerKind.PREPARED:ConsumerKind.STATEMENT;
            scalarLimit=null;
            List<BindContract> bindings=method.equals("prepareStatement")?setterTypes(call):
                    nativeQuery && !hibernate?jpaParameterTypes(call,null):
                    springJdbc && !namedSpring?positionalSpring(call):Collections.emptyList();
            // Discard limits from speculative type probes when another probe
            // proved the complete binding. Keep failures local to this consumer.
            int limitAt=bindings==null && scalarLimit!=null?start(scalarLimit):-1;
            if (argument.isNameExpr() || constants.containsKey(argument)) {
                MethodDeclaration enclosing=ancestor(call,MethodDeclaration.class).orElse(null);
                if (enclosing!=null && aliasIndex.add(enclosing)) localConstants(enclosing,constants,references);
                VariableDeclarator field=constants.get(argument);
                SharedLiteral group=field==null?sharedLiteral(argument.asNameExpr(),shared):
                        sharedDefinition(field,references.get(field),shared);
                if (group!=null) {
                    consumed.addAll(group.leaves);
                    group.nativeCalls.add(call);
                    if (limitAt>=0) group.limitAt=limitAt;
                    group.accept(id,pos,bindings,consumer);
                    continue;
                }
                if (argument.isNameExpr()) argument=localInitializer(argument.asNameExpr()).orElse(argument);
            }
            if (limitAt>=0) {
                calls.add(new UnitPlan(id,limitAt,"JAVA_VALUE_FLOW_LIMIT",Collections.emptyList()));
                continue;
            }
            List<LiteralStringValueExpr> leaves=new ArrayList<>();
            if (!strings(argument,leaves)) {
                calls.add(conditionalSql(id,pos,argument,bindings,consumer,from,to,engine,symbols,decoded,consumed,
                        Collections.singletonList(call),false));
                continue;
            }
            consumed.addAll(leaves);
            calls.add(planLiterals(id,pos,leaves,bindings,consumer,from,to,engine,symbols,decoded,
                    Collections.singletonList(call)));
        }
        for (AnnotationExpr annotation:annotations) {
            String simple=annotation.getName().getIdentifier();
            String qualified=resolvedType(annotation.getNameAsString());
            if (springQuery(qualified)) {
                UnitPlan planned=springQuery(annotation,qualified,from,to,engine,symbols,consumed,decoded);
                if (planned!=null) calls.add(planned);
                continue;
            }
            ormDeclaration(annotation,qualified,calls,consumed);
            if (qualified.equals("org.apache.ibatis.annotations."+simple) &&
                    Arrays.asList("SelectProvider","InsertProvider","UpdateProvider","DeleteProvider").contains(simple)) {
                MethodDeclaration target=providerMethod(annotation);
                if (target==null) calls.add(providerProblem(annotation,"JAVA_PROVIDER_METHOD_REQUIRED"));
                else {
                    int offset=start(target);
                    providerMethods.put(offset,target);
                    providers.computeIfAbsent(offset,ignored->new ArrayList<>()).add(annotation);
                }
                continue;
            }
            boolean mybatis=Arrays.asList("Select","Insert","Update","Delete").contains(simple) &&
                    qualified.equals("org.apache.ibatis.annotations."+simple);
            boolean jpa=(qualified.equals("javax.persistence."+simple) || qualified.equals("jakarta.persistence."+simple) ||
                    qualified.equals("org.hibernate.annotations."+simple)) &&
                    (simple.equals("NamedQuery") || simple.equals("NamedNativeQuery"));
            if (!mybatis && !jpa) continue;
            Expression arg=annotationArgument(annotation,mybatis?"value":"query");
            if (arg==null) continue;
            consumed.addAll(sqlStrings(arg));
            List<LiteralStringValueExpr> leaves=new ArrayList<>();
            int pos=start(annotation);
            String id=(mybatis?"mybatis-":"jpa-")+simple+"@"+pos;
            String named=jpa?annotationText(annotation,"name"):null;
            if (jpa && named!=null && !named.isEmpty()) {
                TypeDeclaration<?> type=ancestor(annotation,TypeDeclaration.class).orElse(null);
                if (type!=null && type.getParentNode().orElse(null) instanceof CompilationUnit) {
                    String owner=JavaDto.qualifiedName(type);
                    MapperSymbol declaration=MapperSymbol.jpa(MapperSymbol.Kind.JPA_QUERY,named,
                            id,pos,null,owner);
                    if (simple.equals("NamedNativeQuery")) namedDeclarations.put(annotation,declaration);
                    symbols.accept(declaration);
                }
            }
            if (jpa && simple.equals("NamedQuery")) {
                UnitPlan dependency=ormDependency(arg,id,engine);
                if (dependency!=null) calls.add(dependency);
                continue;
            }
            Expression databaseId=mybatis?annotationArgument(annotation,"databaseId"):null;
            boolean vendorAnnotation=databaseId!=null && (!databaseId.isStringLiteralExpr() || !databaseId.asStringLiteralExpr().asString().isEmpty());
            if (mybatis) {
                MethodDeclaration method=ancestor(annotation,MethodDeclaration.class).orElse(null);
                Node parent=method==null?null:method.getParentNode().orElse(null);
                if (parent instanceof ClassOrInterfaceDeclaration && ((ClassOrInterfaceDeclaration)parent).isInterface() &&
                        parent.getParentNode().orElse(null) instanceof CompilationUnit) {
                    String namespace=JavaDto.qualifiedName((ClassOrInterfaceDeclaration)parent);
                    symbols.accept(new MapperSymbol(MapperSymbol.Kind.STATEMENT,"mybatis",namespace+"."+method.getNameAsString(),id,pos)
                            .inDeclaration(pos,null));
                }
            }
            if (jpa && (named==null || named.isEmpty()))
                calls.add(new UnitPlan(id,pos,"JPA_NAMED_QUERY_SCOPE_REQUIRED",Collections.emptyList()));
            else if (mybatis && !defaultMapperProfile(annotation))
                calls.add(new UnitPlan(id,pos,"MAPPER_EXECUTION_PROFILE_REQUIRED",Collections.emptyList()));
            else if (vendorAnnotation)
                calls.add(new UnitPlan(id,pos,"DATABASE_ID_ANNOTATION_REQUIRED",Collections.emptyList()));
            else if (mybatis && arg.isArrayInitializerExpr()) {
                BitSet separators=new BitSet();
                boolean valid=true;
                for (Expression item:arg.asArrayInitializerExpr().getValues()) {
                    if (!leaves.isEmpty()) separators.set(leaves.size());
                    if (!strings(item,leaves)) { valid=false; break; }
                }
                if (!valid || leaves.isEmpty())
                    calls.add(new UnitPlan(id,pos,"ANNOTATION_TEMPLATE_PATH_REQUIRED",Collections.emptyList()));
                else calls.add(mapperAnnotation(annotation,id,pos,leaves,separators,from,to,engine,symbols,decoded));
            }
            else if (strings(arg,leaves)) {
                if (jpa) {
                    String mapping=annotationText(annotation,"resultSetMapping");
                    MapperSymbol definition=mappings.get(mapping);
                    nativeResults.put(annotation,new NativeResult(annotation,definition,duplicates.contains(mapping)));
                }
                calls.add(jpa?planLiterals(id,pos,leaves,Collections.emptyList(),ConsumerKind.JPA,from,to,engine,symbols,decoded):
                        mapperAnnotation(annotation,id,pos,leaves,null,from,to,engine,symbols,decoded));
            }
            else calls.add(new UnitPlan(id,pos,"ANNOTATION_TEMPLATE_PATH_REQUIRED",Collections.emptyList()));
        }
        if (!providers.isEmpty()) {
            for (MethodReferenceExpr reference:unit.findAll(MethodReferenceExpr.class)) invokedNames.add(reference.getIdentifier());
            for (Map.Entry<Integer,List<AnnotationExpr>> entry:providers.entrySet()) {
                SqlEngine.checkAnalysisCancellation();
                providerPlans(providerMethods.get(entry.getKey()),entry.getValue(),invokedNames,reflected,
                        from,to,engine,symbols,consumed,decoded,calls);
            }
        }
        repositoryMethods(calls);
        EmbeddedQueries.Budget budget=new EmbeddedQueries.Budget();
        Set<Expression> inspected=Collections.newSetFromMap(new IdentityHashMap<>());
        for (LiteralStringValueExpr literal:sqlStrings(unit)) {
            if (budget.exhausted()) break;
            SqlEngine.checkAnalysisCancellation();
            if (consumed.contains(literal)) continue;
            Expression root=literal;
            while (true) {
                Node parent=root.getParentNode().orElse(null);
                if (!(parent instanceof EnclosedExpr) && !(parent instanceof BinaryExpr &&
                        ((BinaryExpr)parent).getOperator()==BinaryExpr.Operator.PLUS)) break;
                root=(Expression)parent;
            }
            if (root!=literal && inspected.add(root)) {
                List<LiteralStringValueExpr> leaves=new ArrayList<>();
                if (strings(root,leaves) && leaves.size()>1 && Collections.disjoint(consumed,leaves)) {
                    // A split keyword and a quoted SQL string can both cross Java
                    // literals. Discover the complete value once, never patch it
                    // without a proven SQL consumer.
                    consumed.addAll(leaves);
                    inferCandidates(leaves,from,calls,budget);
                    continue;
                }
            }
            inferCandidates(Collections.singletonList(literal),from,calls,budget);
        }
        List<SharedLiteral> groups=new ArrayList<>(shared.values());
        groups.sort(Comparator.comparingInt(group->group.at));
        for (SharedLiteral group:groups) {
            SqlEngine.checkAnalysisCancellation();
            group.plan(calls,from,to,engine,symbols,decoded);
        }
        calls.sort(Comparator.comparingInt(item->item.offset));
        validate(calls,decoded,engine.limits.maxFileBytes);
        return Collections.unmodifiableList(calls);
    }

    private static UnitPlan literalProblem(String id,int pos,RuntimeException defect) {
        if (defect instanceof java.util.concurrent.CancellationException) throw defect;
        SqlEngine.checkAnalysisCancellation();
        String code=defect.getClass()==IllegalArgumentException.class?defect.getMessage():null;
        if ("JAVA_LITERAL_COORDINATES".equals(code) ||
                "JAVA_LITERAL_ESCAPE".equals(code) || "JAVA_SOURCE_COORDINATES_REQUIRED".equals(code))
            return new UnitPlan(id,pos,code,Collections.emptyList());
        return new UnitPlan(id,pos,"JAVA_SQL_INTERNAL_FAILURE",Collections.emptyList(),
                SqlPlan.defectSignature(defect),"");
    }

    private void inferCandidates(List<LiteralStringValueExpr> leaves,DialectProfile profile,
                                 List<UnitPlan> calls,EmbeddedQueries.Budget budget) {
        int pos=start(leaves.get(0));
        try {
            readCandidates(leaves,profile,calls,budget,pos);
        } catch (RuntimeException defect) {
            calls.add(literalProblem("java-expression@"+pos,pos,defect));
        }
    }

    private void readCandidates(List<LiteralStringValueExpr> leaves,DialectProfile profile,
                                List<UnitPlan> calls,EmbeddedQueries.Budget budget,int fallback) {
        SqlEngine.checkAnalysisCancellation();
        String value;
        if (leaves.size()==1) value=stringValue(leaves.get(0));
        else {
            StringBuilder joined=new StringBuilder();
            for (LiteralStringValueExpr leaf:leaves) joined.append(stringValue(leaf));
            value=joined.toString();
        }
        List<UnitPlan> inferred=EmbeddedQueries.candidates(value,profile,true);
        if (inferred.isEmpty()) return;
        List<Literal> parts=literalCoordinates(leaves);
        for (UnitPlan candidate:inferred) {
            int pos=javaOffset(parts,candidate.offset,fallback);
            if (!budget.add(calls,candidate,"java-expression@"+pos,pos,"JAVA_SQL_CONSUMER_REQUIRED")) break;
        }
    }

    private static boolean entityManager(String type) {
        return persistenceType(type,"EntityManager");
    }

    private static boolean persistenceType(String type,String simple) {
        return type.equals("javax.persistence."+simple) || type.equals("jakarta.persistence."+simple);
    }

    private Expression managerFactory(Expression receiver) {
        if (!(receiver instanceof MethodCallExpr)) return null;
        MethodCallExpr creation=receiver.asMethodCallExpr();
        if (!"createEntityManager".equals(creation.getNameAsString()) || creation.getArguments().size()>2) return null;
        Expression factory=ormOrigin(creation.getScope().orElse(null));
        return factory!=null && persistenceType(referenceType(factory,factory),"EntityManagerFactory")?factory:null;
    }

    private String ormReceiverType(MethodCallExpr call) {
        Expression receiver=ormOrigin(call.getScope().orElse(null));
        if (receiver==null) return "";
        if (receiver.isObjectCreationExpr()) {
            ObjectCreationExpr creation=receiver.asObjectCreationExpr();
            String name=resolvedType(creation.getType().getNameWithScope());
            if (creation.getAnonymousClassBody().isPresent()) return "";
            return QueryWrite.JPA_UPDATE.factory.equals(name) || QueryWrite.UPDATE.factory.equals(name)?name:"";
        }
        Expression factory=managerFactory(receiver);
        if (factory==null) return referenceType(receiver,receiver);
        String type=referenceType(factory,factory);
        return type.substring(0,type.lastIndexOf('.')+1)+"EntityManager";
    }

    private String persistenceUnit(MethodCallExpr call) {
        Expression receiver=ormOrigin(call.getScope().orElse(null));
        Expression factory=managerFactory(receiver);
        if (factory!=null) receiver=factory;
        Node declaration=receiver==null?null:referenceDeclaration(receiver,receiver);
        if (!(declaration instanceof VariableDeclarator)) return null;
        Node parent=declaration.getParentNode().orElse(null);
        if (!(parent instanceof FieldDeclaration)) return null;
        String type=referenceType(receiver,receiver);
        if (!persistenceType(type,factory==null?"EntityManager":"EntityManagerFactory")) return null;
        String expected=type.substring(0,type.lastIndexOf('.')+1)+(factory==null?"PersistenceContext":"PersistenceUnit");
        for (AnnotationExpr annotation:((FieldDeclaration)parent).getAnnotations())
            if (expected.equals(resolvedType(annotation.getNameAsString()))) {
                Expression name=annotationArgument(annotation,"unitName");
                return name==null?"":constantName(name);
            }
        return null;
    }

    // QueryDSL 5.1 SQL/JPA receiver families. Fetchable alone also covers
    // in-memory collection queries and cannot establish a database consumer.
    private static final Set<String> QUERY_READERS=new HashSet<>(Arrays.asList(
            "com.querydsl.jpa.impl.JPAQuery","com.querydsl.jpa.impl.AbstractJPAQuery","com.querydsl.jpa.JPQLQuery",
            "com.querydsl.jpa.sql.JPASQLQuery","com.querydsl.jpa.sql.AbstractJPASQLQuery",
            "com.querydsl.sql.SQLQuery","com.querydsl.sql.AbstractSQLQuery","com.querydsl.sql.ProjectableSQLQuery"));
    private static final Set<String> QUERY_STEPS=new HashSet<>(Arrays.asList(
            "select","selectDistinct","from","where","groupBy","having","orderBy","distinct","limit","offset",
            "restrict","join","innerJoin","leftJoin","rightJoin","fullJoin","on","fetchJoin","fetchAll",
            "setHint","setLockMode","setFlushMode","set","clone"));
    private static final Set<String> QUERY_STARTS=new HashSet<>(Arrays.asList(
            "select","selectDistinct","selectFrom","selectOne","selectZero","from","query"));

    private enum QueryWrite {
        JPA_DELETE("jpa.impl.JPADeleteClause","delete","where"),
        JPA_UPDATE("jpa.impl.JPAUpdateClause","update","where","set","setNull"),
        DELETE("sql.dml.SQLDeleteClause","delete","where","addBatch","limit","addFlag"),
        UPDATE("sql.dml.SQLUpdateClause","update","where","set","setNull","addBatch","limit","populate","addFlag"),
        INSERT("sql.dml.SQLInsertClause","insert","columns","values","select","set","setNull","addBatch","populate","addFlag"),
        MERGE("sql.dml.SQLMergeClause","merge","keys","columns","values","select","set","setNull","addBatch","populate","addFlag");

        final String type,factory,start;
        final Set<String> steps;
        QueryWrite(String type,String start,String... steps) {
            this.type="com.querydsl."+type;
            factory=type.startsWith("sql.")?"com.querydsl.sql.SQLQueryFactory":"com.querydsl.jpa.impl.JPAQueryFactory";
            this.start=start;
            this.steps=new HashSet<>(Arrays.asList(steps));
        }
    }

    // Follow only inferred locals with a single, earlier definition and no writes.
    // Resolve the receiver declaration without treating the alias as an editable SQL expression.
    private Expression ormOrigin(Expression expression) {
        return ormOrigin(expression,false);
    }

    private Expression ormOrigin(Expression expression,boolean resultType) {
        Expression current=innerGroup(expression);
        for (int depth=0;current instanceof NameExpr && depth<maxParseDepth;depth++) {
            Node declaration=referenceDeclaration(current,current);
            if (!(declaration instanceof VariableDeclarator)) break;
            VariableDeclarator local=(VariableDeclarator)declaration;
            if (!local.getInitializer().isPresent()) break;
            if (!local.getType().isVarType()) {
                if (!resultType || !local.getType().isClassOrInterfaceType() ||
                        !"java.lang.Class".equals(receiverType(local.getType().asClassOrInterfaceType().getNameWithScope())))
                    break;
            }
            MethodDeclaration method=ancestor(current,MethodDeclaration.class).orElse(null);
            if (method==null || ancestor(local,MethodDeclaration.class).orElse(null)!=method ||
                    ancestor(local,BlockStmt.class).orElse(null)!=ancestor(current,BlockStmt.class).orElse(null) ||
                    start(local)>=start(current) || scopes.computeIfAbsent(method,MethodScope::new)
                            .writes.containsKey(local.getNameAsString())) break;
            Expression source=innerGroup(local.getInitializer().get());
            if (start(source)>=start(current)) break;
            current=source;
        }
        return current;
    }

    // Only walk the receiver spine. Intersect possible clause types as each
    // step is visited, so a method on an unrelated builder cannot own a DML.
    private static boolean queryStepArity(MethodCallExpr call,boolean factory) {
        int count=call.getArguments().size();
        switch (call.getNameAsString()) {
            case "query": case "selectOne": case "selectZero":
            case "addBatch": case "fetchJoin": case "fetchAll": case "distinct":
                return count==0;
            case "delete": case "insert": case "update": case "merge":
            case "selectFrom": case "limit": case "offset": case "restrict":
            case "setNull": case "setFlushMode": case "setLockMode":
                return count==1;
            case "setHint": case "set": return count==2;
            case "from": return !factory || count>0;
            case "innerJoin": case "leftJoin": case "rightJoin": case "fullJoin": case "join":
            case "populate": return count==1 || count==2;
            default: return true;
        }
    }

    private boolean queryDslTerminal(MethodCallExpr terminal) {
        String operation=terminal.getNameAsString();
        boolean write=operation.startsWith("execute");
        int arguments=terminal.getArguments().size();
        if (write) {
            if (operation.equals("execute")?arguments!=0:
                    operation.equals("executeWithKey")?arguments!=1:arguments>1) return false;
        } else if (arguments!=0) return false;
        Expression scope=terminal.getScope().orElse(null);
        EnumSet<QueryWrite> possible=!write?null:operation.equals("execute")?
                EnumSet.allOf(QueryWrite.class):EnumSet.of(QueryWrite.INSERT,QueryWrite.MERGE);
        for (int depth=0;scope!=null && depth<maxParseDepth;depth++) {
            scope=ormOrigin(scope);
            if (!(scope instanceof MethodCallExpr)) {
                String type=scope instanceof ObjectCreationExpr?
                        resolvedType(scope.asObjectCreationExpr().getType().getNameWithScope()):referenceType(scope,scope);
                if (write) {
                    for (QueryWrite clause:possible) if (clause.type.equals(type)) return true;
                    return false;
                }
                return QUERY_READERS.contains(type);
            }
            MethodCallExpr step=scope.asMethodCallExpr();
            String name=step.getNameAsString();
            String type=ormReceiverType(step);
            boolean factory=type.equals("com.querydsl.jpa.impl.JPAQueryFactory") ||
                    type.equals("com.querydsl.sql.SQLQueryFactory");
            if (!queryStepArity(step,factory)) return false;
            if (factory) {
                if (!write) return QUERY_STARTS.contains(name);
                for (QueryWrite clause:possible)
                    if (clause.factory.equals(type) && clause.start.equals(name)) return true;
                return false;
            }
            if (write) {
                possible.removeIf(clause->!clause.steps.contains(name));
                if (possible.isEmpty()) return false;
            } else if (!QUERY_STEPS.contains(name)) return false;
            scope=step.getScope().orElse(null);
        }
        return false;
    }

    private String criteriaBuilderType(MethodCallExpr call) {
        Expression receiver=ormOrigin(call.getScope().orElse(null));
        if (!(receiver instanceof MethodCallExpr)) {
            String type=referenceType(receiver,call);
            return persistenceType(type,"criteria.CriteriaBuilder")?type:"";
        }
        MethodCallExpr builder=receiver.asMethodCallExpr();
        if (!builder.getNameAsString().equals("getCriteriaBuilder") || !builder.getArguments().isEmpty()) return "";
        String owner=ormReceiverType(builder);
        if (!entityManager(owner) && !persistenceType(owner,"EntityManagerFactory")) return "";
        return owner.substring(0,owner.lastIndexOf('.')+1)+"criteria.CriteriaBuilder";
    }

    private enum CriteriaKind {
        QUERY("CriteriaQuery"), UPDATE("CriteriaUpdate"), DELETE("CriteriaDelete");
        final String type;
        CriteriaKind(String type) { this.type=type; }
    }

    // Follow only receiver-preserving steps. A Root from from(), a subquery,
    // or an unrelated method argument is not the query supplied to the manager.
    private boolean criteriaArgument(MethodCallExpr terminal) {
        String manager=ormReceiverType(terminal);
        if (!entityManager(manager) || terminal.getArguments().size()!=1) return false;
        String prefix=manager.substring(0,manager.lastIndexOf('.')+1)+"criteria.";
        Expression current=terminal.getArgument(0);
        CriteriaKind required=null;
        for (int depth=0;depth<maxParseDepth;depth++) {
            current=ormOrigin(current);
            if (!(current instanceof MethodCallExpr)) {
                String type=referenceType(current,current);
                for (CriteriaKind kind:CriteriaKind.values())
                    if ((required==null || required==kind) && type.equals(prefix+kind.type)) return true;
                return false;
            }
            MethodCallExpr step=current.asMethodCallExpr();
            int arguments=step.getArguments().size();
            CriteriaKind origin;
            switch (step.getNameAsString()) {
                case "where": break;
                case "set":
                    if (arguments!=2 || required==CriteriaKind.QUERY) return false;
                    required=CriteriaKind.UPDATE;
                    break;
                case "select": case "distinct":
                    if (arguments!=1 || required==CriteriaKind.UPDATE) return false;
                    required=CriteriaKind.QUERY;
                    break;
                case "multiselect": case "groupBy": case "having": case "orderBy":
                    if (required==CriteriaKind.UPDATE) return false;
                    required=CriteriaKind.QUERY;
                    break;
                case "createQuery": case "createTupleQuery":
                    if (arguments>1 || arguments!=0 && step.getNameAsString().equals("createTupleQuery")) return false;
                    return required!=CriteriaKind.UPDATE && criteriaBuilderType(step).equals(prefix+"CriteriaBuilder");
                case "createCriteriaUpdate": case "createCriteriaDelete":
                    origin=step.getNameAsString().equals("createCriteriaUpdate")?CriteriaKind.UPDATE:CriteriaKind.DELETE;
                    return arguments==1 && (required==null || required==origin) &&
                            criteriaBuilderType(step).equals(prefix+"CriteriaBuilder");
                default: return false;
            }
            current=step.getScope().orElse(null);
            if (current==null) return false;
        }
        return false;
    }

    private String jpaQueryFamily(MethodCallExpr call) {
        for (int depth=0;depth<maxParseDepth;depth++) {
            String type=ormReceiverType(call);
            if (persistenceType(type,"Query") || persistenceType(type,"TypedQuery") ||
                    persistenceType(type,"StoredProcedureQuery")) return type.substring(0,type.lastIndexOf('.')+1);
            Expression receiver=ormOrigin(call.getScope().orElse(null));
            if (!(receiver instanceof MethodCallExpr)) return "";
            call=receiver.asMethodCallExpr();
            switch (call.getNameAsString()) {
                case "createQuery": case "createNativeQuery": case "createNamedQuery":
                case "createStoredProcedureQuery": case "createNamedStoredProcedureQuery":
                    String manager=ormReceiverType(call);
                    return entityManager(manager)?manager.substring(0,manager.lastIndexOf('.')+1):"";
                case "setParameter": case "setHint": case "setLockMode": case "setFirstResult":
                case "setMaxResults": case "setFlushMode": break;
                default: return "";
            }
        }
        return "";
    }

    private boolean generatedOrm(MethodCallExpr call,List<UnitPlan> calls) {
        String method=call.getNameAsString(),reason;
        switch (method) {
            case "function":
                if (criteriaBuilderType(call).isEmpty()) return false;
                reason="ORM_FUNCTION_CONTRACT_REQUIRED";
                break;
            case "createQuery":
                if (!criteriaArgument(call)) return false;
                reason="ORM_CRITERIA_SQL_REQUIRED";
                break;
            case "fetch": case "fetchOne": case "fetchFirst": case "fetchResults": case "fetchCount":
            case "iterate": case "stream": case "execute": case "executeWithKey": case "executeWithKeys":
                if (!queryDslTerminal(call)) return false;
                reason="ORM_QUERYDSL_SQL_REQUIRED";
                break;
            case "setHint": case "setLockMode":
                String family=jpaQueryFamily(call);
                if (family.isEmpty()) return false;
                if (method.equals("setHint")) {
                    if (call.getArguments().size()!=2) return false;
                    calls.add(UnitPlan.declaration("orm-hint@"+start(call),start(call),"ORM_HINT_CONTRACT_REQUIRED"));
                    return true;
                }
                if (call.getArguments().size()!=1) return false;
                Expression lock=innerGroup(call.getArgument(0));
                if (lock.isFieldAccessExpr() && lock.asFieldAccessExpr().getNameAsString().equals("NONE") &&
                        (family+"LockModeType").equals(staticType(lock.asFieldAccessExpr().getScope()))) return false;
                calls.add(UnitPlan.declaration("orm-lock@"+start(call),start(call),"ORM_LOCK_CONTRACT_REQUIRED"));
                return true;
            default: return false;
        }
        int offset=start(call);
        calls.add(new UnitPlan("orm-"+method+"@"+offset,offset,reason,Collections.emptyList(),"","",-1));
        return true;
    }

    private static final Map<String,List<String>> ORM_FRAGMENTS=ormFragments();

    private static Map<String,List<String>> ormFragments() {
        Map<String,List<String>> fields=new HashMap<>();
        for (String name:Arrays.asList("Formula","JoinFormula","DiscriminatorFormula","SQLRestriction",
                "SQLJoinTableRestriction","Subselect"))
            fields.put(name,Collections.singletonList("value"));
        for (String name:Arrays.asList("SQLInsert","SQLUpdate","SQLDelete","SQLDeleteAll","SQLSelect"))
            fields.put(name,Collections.singletonList("sql"));
        for (String name:Arrays.asList("Where","WhereJoinTable"))
            fields.put(name,Collections.singletonList("clause"));
        fields.put("ColumnTransformer",Arrays.asList("read","write"));
        fields.put("Filter",Collections.singletonList("condition"));
        fields.put("FilterJoinTable",Collections.singletonList("condition"));
        fields.put("FilterDef",Collections.singletonList("defaultCondition"));
        return Collections.unmodifiableMap(fields);
    }

    private void ormDeclaration(AnnotationExpr annotation,String type,List<UnitPlan> calls,Set<Node> consumed) {
        String simple=annotation.getName().getIdentifier(),reason;
        if (type.equals("org.hibernate.annotations."+simple) && ORM_FRAGMENTS.containsKey(simple)) {
            for (String field:ORM_FRAGMENTS.get(simple)) {
                Expression expression=annotationArgument(annotation,field);
                if (expression==null) continue;
                consumed.addAll(sqlStrings(expression));
                if (expression.isStringLiteralExpr() && expression.asStringLiteralExpr().asString().isEmpty()) continue;
                int offset=start(expression);
                String code=simple.equals("ColumnTransformer")?"ORM_COLUMN_TRANSFORM_REQUIRED":
                        field.equals("sql")?"ORM_CUSTOM_STATEMENT_REQUIRED":"ORM_NATIVE_FRAGMENT_REQUIRED";
                calls.add(UnitPlan.declaration("orm-"+simple+"-"+field+"@"+offset,offset,code));
            }
            return;
        }
        Expression column=annotationArgument(annotation,"columnDefinition");
        if (persistenceType(type,simple) && column!=null &&
                Arrays.asList("Column","JoinColumn","MapKeyColumn","PrimaryKeyJoinColumn","DiscriminatorColumn").contains(simple)) {
            if (column.isStringLiteralExpr() && column.asStringLiteralExpr().asString().isEmpty()) return;
            consumed.addAll(sqlStrings(column));
            reason="ORM_COLUMN_DEFINITION_REVIEW";
        } else if (persistenceType(type,"SequenceGenerator") || persistenceType(type,"TableGenerator")) {
            reason="ORM_KEY_GENERATOR_REVIEW";
        } else if (persistenceType(type,"GeneratedValue")) {
            Expression strategy=annotationArgument(annotation,"strategy");
            if (strategy!=null && strategy.isFieldAccessExpr() && strategy.asFieldAccessExpr().getNameAsString().equals("UUID")) return;
            reason="ORM_KEY_GENERATOR_REVIEW";
        } else if (persistenceType(type,"QueryHint")) {
            reason="ORM_HINT_CONTRACT_REQUIRED";
        } else if (type.equals("org.springframework.data.jpa.repository.Lock")) {
            reason="ORM_LOCK_CONTRACT_REQUIRED";
        } else if (persistenceType(type,"Convert") || persistenceType(type,"Converter") || type.equals("org.hibernate.annotations.Type") ||
                type.equals("org.hibernate.annotations.JdbcTypeCode")) {
            reason="ORM_CUSTOM_TYPE_REVIEW";
        } else return;
        int offset=start(column==null?annotation:column);
        calls.add(UnitPlan.declaration("orm-"+simple+"@"+offset,offset,reason));
    }

    private void repositoryMethods(List<UnitPlan> calls) {
        // Traverse each inheritance edge once, in declaration order. Ambiguous
        // names and cycles without a resolved JPA ancestor supply no evidence.
        Map<String,List<String>> children=new HashMap<>();
        Map<String,ClassOrInterfaceDeclaration> interfaces=new LinkedHashMap<>();
        declaredTypes.forEach((name,types)->{
            if (types.size()!=1 || !(types.get(0) instanceof ClassOrInterfaceDeclaration)) return;
            ClassOrInterfaceDeclaration declaration=(ClassOrInterfaceDeclaration)types.get(0);
            if (!declaration.isInterface()) return;
            interfaces.put(name,declaration);
            declaration.getExtendedTypes().forEach(parent->{
                String base=sourceType(parent,parent.getNameWithScope());
                if (!base.isEmpty()) children.computeIfAbsent(base,key->new ArrayList<>()).add(name);
            });
        });
        Set<String> repositories=new HashSet<>();
        Deque<String> queue=new ArrayDeque<>();
        queue.add("org.springframework.data.jpa.repository.JpaRepository");
        while (!queue.isEmpty()) {
            for (String child:children.getOrDefault(queue.removeFirst(),Collections.emptyList()))
                if (repositories.add(child)) queue.addLast(child);
        }
        for (Map.Entry<String,ClassOrInterfaceDeclaration> entry:interfaces.entrySet()) {
            if (!repositories.contains(entry.getKey())) continue;
            ClassOrInterfaceDeclaration repository=entry.getValue();
            for (MethodDeclaration method:repository.getMethods()) {
                String name=method.getNameAsString();
                int by=name.indexOf("By");
                if (by<3 || by+2>=name.length() || method.getBody().isPresent() ||
                        Arrays.asList("find","read","get","query","search","stream","count","exists","delete","remove").stream().noneMatch(name::startsWith) ||
                        method.getAnnotations().stream().anyMatch(annotation->springQuery(resolvedType(annotation.getNameAsString())))) continue;
                int offset=start(method);
                calls.add(new UnitPlan("orm-repository@"+offset,offset,"ORM_REPOSITORY_SQL_REQUIRED",Collections.emptyList(),"","",-1));
            }
        }
    }

    private static boolean springQuery(String type) {
        return type.equals("org.springframework.data.jpa.repository.Query") ||
                type.equals("org.springframework.data.jpa.repository.NativeQuery");
    }

    private List<Literal> literalCoordinates(List<LiteralStringValueExpr> leaves) {
        List<Literal> parts=new ArrayList<>(leaves.size());
        int base=0;
        for (LiteralStringValueExpr leaf:leaves) {
            Literal part=new Literal(leaf,base);
            parts.add(part);
            base+=part.value.length();
        }
        return parts;
    }

    private UnitPlan ormDependency(Expression expression,String id,SqlEngine engine) {
        if (expression==null) return null;
        List<List<LiteralStringValueExpr>> variants=new ArrayList<>();
        int pos=start(expression);
        UnitPlan issue=literalVariants(id,pos,Collections.singletonList(expression),Collections.emptyMap(),
                engine,null,variants);
        if (issue!=null) {
            if (issue.diagnostic.equals("JAVA_SQL_VARIANT_LIMIT")) return UnitPlan.declaration(id,pos,issue.diagnostic);
            // A Criteria object has no literal SQL. Keep the existing
            // Criteria classification independent of query-string discovery.
            if (sqlStrings(expression).isEmpty()) return null;
            return UnitPlan.declaration(id,pos,"ORM_QUERY_EXPRESSION_REQUIRED");
        }
        for (List<LiteralStringValueExpr> leaves:variants) {
            StringBuilder query=new StringBuilder();
            for (LiteralStringValueExpr leaf:leaves) query.append(stringValue(leaf));
            UnitPlan dependency=EmbeddedQueries.ormDependency(query.toString(),id,
                    offset->javaOffset(literalCoordinates(leaves),offset,pos));
            if (dependency!=null) return dependency.withJavaPaths(variants.size());
        }
        return null;
    }

    private UnitPlan springQuery(AnnotationExpr annotation,String type,DialectProfile from,DialectProfile to,SqlEngine engine,
                                 java.util.function.Consumer<MapperSymbol> symbols,Set<Node> consumed,Map<TextEdit,String> decoded) {
        Expression main=annotationArgument(annotation,"value"),count=annotationArgument(annotation,"countQuery");
        if (main!=null) consumed.addAll(sqlStrings(main));
        if (count!=null) consumed.addAll(sqlStrings(count));
        Expression nativeQuery=annotationArgument(annotation,"nativeQuery");
        if (!type.endsWith(".NativeQuery") && (nativeQuery==null ||
                nativeQuery.isBooleanLiteralExpr() && !nativeQuery.asBooleanLiteralExpr().getValue())) {
            String owner="orm-repository@"+start(annotation);
            UnitPlan dependency=ormDependency(main,owner,engine);
            return dependency==null?ormDependency(count,owner+"/count",engine):dependency;
        }
        int position=start(annotation);
        String id="jpa-repository@"+position;
        if (main==null || nativeQuery!=null && !nativeQuery.isBooleanLiteralExpr())
            return new UnitPlan(id,position,"ORM_REPOSITORY_SQL_REQUIRED",Collections.emptyList(),"","",-1);
        if (count!=null && count.isStringLiteralExpr() && count.asStringLiteralExpr().asString().isEmpty()) count=null;
        MethodDeclaration method=ancestor(annotation,MethodDeclaration.class).orElse(null);
        if (count==null && method!=null && declaredClass(method.getType()).equals("org.springframework.data.domain.Page"))
            return new UnitPlan(id,position,"ORM_REPOSITORY_COUNT_REQUIRED",Collections.emptyList(),"","",-1);
        List<TextEdit> edits=new ArrayList<>();
        int units=count==null?1:2;
        for (Expression query:count==null?Collections.singletonList(main):Arrays.asList(main,count)) {
            List<LiteralStringValueExpr> leaves=new ArrayList<>();
            if (!strings(query,leaves))
                return new UnitPlan(id,start(query),"ANNOTATION_TEMPLATE_PATH_REQUIRED",Collections.emptyList(),"","",units);
            UnitPlan part=planLiterals(id,position,leaves,Collections.emptyList(),ConsumerKind.JPA,from,to,engine,symbols,decoded);
            if (!part.diagnostic.isEmpty())
                return new UnitPlan(id,part.offset,part.diagnostic,Collections.emptyList(),part.subject,part.valueFlow,units);
            edits.addAll(part.edits);
        }
        return new UnitPlan(id,position,"",edits,"","",units);
    }
    private String annotationText(AnnotationExpr declaration,String key) {
        return constantName(annotationArgument(declaration,key));
    }

    // A field can supply a lookup key without granting permission to edit
    // its initializer. SQL literal ownership is checked independently.
    private final transient Map<TypeDeclaration<?>,Map<String,VariableDeclarator>> nameFields=new IdentityHashMap<>();

    private Map<String,VariableDeclarator> fieldsOf(TypeDeclaration<?> owner) {
        return nameFields.getOrDefault(owner,Collections.emptyMap());
    }

    private String constantName(Expression value) {
        if (value==null) return null;
        if (value.isStringLiteralExpr()) return value.asStringLiteralExpr().asString();
        return new ScalarFlow<String>() {
            @Override String evaluate(Expression expression,int depth) {
                if (expression.isStringLiteralExpr()) {
                    String literal=expression.asStringLiteralExpr().asString();
                    return literal.length()<=1024?literal:null;
                }
                if (expression.isEnclosedExpr()) return read(expression.asEnclosedExpr().getInner(),depth);
                if (expression.isBinaryExpr() && expression.asBinaryExpr().getOperator()==BinaryExpr.Operator.PLUS) {
                    String left=read(expression.asBinaryExpr().getLeft(),depth);
                    if (left==null) return null;
                    String right=read(expression.asBinaryExpr().getRight(),depth);
                    return right==null || left.length()+right.length()>1024?null:left+right;
                }
                VariableDeclarator field;
                if (expression.isFieldAccessExpr() && expression.asFieldAccessExpr().getScope().isNameExpr()) {
                    FieldAccessExpr access=expression.asFieldAccessExpr();
                    NameExpr qualifier=access.getScope().asNameExpr();
                    String key=qualifier.getNameAsString();
                    TypeDeclaration<?> enclosing=ancestor(expression,TypeDeclaration.class).orElse(null);
                    if (enclosing==null || fieldsOf(enclosing).containsKey(key))
                        return null;
                    MethodDeclaration method=ancestor(expression,MethodDeclaration.class).orElse(null);
                    if (method!=null) {
                        MethodScope scope=scopes.computeIfAbsent(method,MethodScope::new);
                        if (scope.parameters.containsKey(key) || scope.variables.containsKey(key)) return null;
                    }
                    List<TypeDeclaration<?>> owners=declaredTypes.get(sourceType(expression,key));
                    if (owners==null || owners.size()!=1) return null;
                    field=fieldsOf(owners.get(0)).get(access.getNameAsString());
                } else if (expression.isNameExpr()) {
                    Node declaration=referenceDeclaration(expression,expression);
                    if (declaration instanceof VariableDeclarator) field=(VariableDeclarator)declaration;
                    else if (ancestor(expression,FieldDeclaration.class).isPresent() &&
                            !ancestor(expression,MethodDeclaration.class).isPresent()) {
                        TypeDeclaration<?> owner=ancestor(expression,TypeDeclaration.class).orElse(null);
                        if (owner==null) return null;
                        field=fieldsOf(owner).get(expression.asNameExpr().getNameAsString());
                    } else return null;
                } else return null;
                if (field==null || !stringDeclaration(field)) return null;
                Node parent=field.getParentNode().orElse(null);
                if (!(parent instanceof FieldDeclaration)) return null;
                FieldDeclaration declaration=(FieldDeclaration)parent;
                if (declaration.isPrivate() && declaration.getParentNode().orElse(null)!=
                        ancestor(expression,TypeDeclaration.class).orElse(null)) return null;
                if (!(declaration.isStatic() && declaration.isFinal()) &&
                        !declaration.getParentNode().filter(n->n instanceof ClassOrInterfaceDeclaration &&
                                ((ClassOrInterfaceDeclaration)n).isInterface()).isPresent()) return null;
                return read(field.getInitializer().orElse(null),depth);
            }
        }.read(value,0);
    }

    private final transient Map<AnnotationExpr,MapperSymbol> namedDeclarations=new IdentityHashMap<>();
    private final transient Map<Node,NativeResult> nativeResults=new IdentityHashMap<>();

    private static String annotationOwner(Node annotation) {
        TypeDeclaration<?> type=ancestor(annotation,TypeDeclaration.class).orElse(null);
        return type==null?null:JavaDto.qualifiedName(type);
    }

    private MapperSymbol.ResultFields resultFields(AnnotationExpr mapping) {
        MapperSymbol.ResultFields result=new MapperSymbol.ResultFields();
        Map<String,String> fields=result.columns;
        for (AnnotationExpr part:mapping.findAll(AnnotationExpr.class)) {
            String name=part.getName().getIdentifier();
            if (name.equals("ConstructorResult")) {
                if (!persistenceType(resolvedType(part.getNameAsString()),name) || !constructorResult(part,result))
                    return null;
                continue;
            }
            if (name.equals("EntityResult")) {
                Expression entity=annotationArgument(part,"entityClass");
                if (!persistenceType(resolvedType(part.getNameAsString()),name) || entity==null || !entity.isClassExpr())
                    return null;
                if (!entityResults(part,entity,result)) return null;
                if (annotationArgument(part,"discriminatorColumn")==null) continue;
                String discriminator=annotationText(part,"discriminatorColumn");
                if (discriminator==null || fields.size()>=4096) return null;
                if (!discriminator.isEmpty() && !MapperSymbol.addResult(fields,discriminator,"")) return null;
                continue;
            }
            if (!name.equals("ColumnResult")) continue;
            if (!persistenceType(resolvedType(part.getNameAsString()),name)) return null;
            String label=annotationText(part,"name");
            Expression javaType=annotationArgument(part,"type");
            if (javaType!=null && !javaType.isClassExpr()) return null;
            String type=javaType==null?"":resultClassName(javaType);
            if (!MapperSymbol.addResult(fields,label,type)) return null;
        }
        return result;
    }

    private static boolean customReceiver(AnnotationExpr annotation) {
        switch (annotation.getName().getIdentifier()) {
            case "Transient": case "Convert": case "Converts": case "Enumerated": case "Temporal":
            case "Type": case "ColumnTransformer": case "Formula": case "JdbcType": case "JdbcTypeCode":
                return true;
            default: return false;
        }
    }

    private static boolean identityAnnotation(AnnotationExpr annotation) {
        String name=annotation.getName().getIdentifier();
        return name.equals("Id") || name.equals("EmbeddedId");
    }

    private final Map<TypeDeclaration<?>,MapperSymbol.EntityReceivers> receiversByType=new IdentityHashMap<>();

    private MapperSymbol.EntityReceivers entityFields(TypeDeclaration<?> owner) {
        return receiversByType.computeIfAbsent(owner,this::inspectReceivers);
    }

    private MapperSymbol.EntityReceivers inspectReceivers(TypeDeclaration<?> owner) {
        Map<String,VariableDeclarator> declared=fieldsOf(owner);
        if (declared.isEmpty() || declared.size()>4096) return MapperSymbol.EntityReceivers.NONE;
        Boolean propertyAccess=null;
        for (AnnotationExpr annotation:owner.getAnnotations()) {
            if (!annotation.getName().getIdentifier().equals("Access")) continue;
            Expression mode=annotationArgument(annotation,"value");
            if (propertyAccess!=null || !persistenceType(resolvedType(annotation.getNameAsString()),"Access") ||
                    mode==null || !mode.isFieldAccessExpr()) return MapperSymbol.EntityReceivers.NONE;
            FieldAccessExpr constant=mode.asFieldAccessExpr();
            String type=constant.getScope().toString();
            if (!persistenceType(resolvedType(type),"AccessType")) return MapperSymbol.EntityReceivers.NONE;
            if ("PROPERTY".equals(constant.getNameAsString())) propertyAccess=true;
            else if ("FIELD".equals(constant.getNameAsString())) propertyAccess=false;
            else return MapperSymbol.EntityReceivers.NONE;
        }
        List<MethodDeclaration> methods=owner.getMethods();
        boolean getterId=false,fieldId=false;
        for (MethodDeclaration method:methods) for (AnnotationExpr annotation:method.getAnnotations()) {
            if (annotation.getName().getIdentifier().equals("Access")) return MapperSymbol.EntityReceivers.NONE;
            if (identityAnnotation(annotation)) getterId=true;
        }
        for (FieldDeclaration field:owner.getFields()) for (AnnotationExpr annotation:field.getAnnotations()) {
            if (annotation.getName().getIdentifier().equals("Access")) return MapperSymbol.EntityReceivers.NONE;
            if (identityAnnotation(annotation)) fieldId=true;
        }
        if (propertyAccess==null && fieldId && getterId) return MapperSymbol.EntityReceivers.NONE;
        Map<String,VariableDeclarator> properties=JavaDto.resultProperties(methods,declared,
                method->method.getAnnotations().stream().anyMatch(JdbcSource::customReceiver));
        return new MapperSymbol.EntityReceivers(receiverTypes(declared),receiverTypes(properties),
                propertyAccess==null?getterId:propertyAccess);
    }

    private Map<String,String> receiverTypes(Map<String,VariableDeclarator> receivers) {
        Map<String,String> fields=new HashMap<>();
        receivers.forEach((name,variable)->{
            if (variable==null) return;
            Node parent=variable.getParentNode().orElse(null);
            if (!(parent instanceof FieldDeclaration)) return;
            FieldDeclaration field=(FieldDeclaration)parent;
            if (field.isStatic() || field.isTransient() || field.isFinal() ||
                    field.getAnnotations().stream().anyMatch(JdbcSource::customReceiver)) return;
            String spelling=variable.getType().asString();
            String type=variable.getType().isPrimitiveType()?spelling:receiverType(spelling);
            if (!type.isEmpty() && MapperXml.scalarGetter(type)!=null) fields.put(name,type);
        });
        return Collections.unmodifiableMap(fields);
    }

    private boolean entityResults(AnnotationExpr declaration,Expression target,MapperSymbol.ResultFields result) {
        Expression members=annotationArgument(declaration,"fields");
        if (members==null) return true;
        List<Expression> values=members.isArrayInitializerExpr()?members.asArrayInitializerExpr().getValues():
                Collections.singletonList(members);
        if (values.size()>4096) return false;
        String owner=sourceType(declaration,target.asClassExpr().getType().asString());
        if (owner.isEmpty()) return false;
        List<TypeDeclaration<?>> candidates=declaredTypes.get(owner);
        if (candidates!=null && candidates.size()!=1) return false;
        Map<String,String> local=candidates==null?null:entityFields(candidates.get(0)).select("");
        Set<String> assigned=new HashSet<>();
        for (Expression member:values) {
            if (!member.isAnnotationExpr()) return false;
            AnnotationExpr field=member.asAnnotationExpr();
            if (!persistenceType(resolvedType(field.getNameAsString()),"FieldResult")) return false;
            String property=annotationText(field,"name");
            if (property==null || property.trim().isEmpty() || !assigned.add(property)) return false;
            String label=annotationText(field,"column");
            if (local==null) {
                if (!result.entity(owner,property,label)) return false;
            } else if (!MapperSymbol.addResult(result.columns,label,local.get(property))) return false;
        }
        return true;
    }

    private boolean constructorResult(AnnotationExpr declaration,MapperSymbol.ResultFields result) {
        Map<String,String> fields=result.columns;
        Expression target=annotationArgument(declaration,"targetClass");
        Expression columns=annotationArgument(declaration,"columns");
        if (target==null || !target.isClassExpr() || columns==null) return false;
        List<Expression> values=columns.isArrayInitializerExpr()?columns.asArrayInitializerExpr().getValues():
                Collections.singletonList(columns);
        if (values.isEmpty() || values.size()>4096) return false;
        List<String> labels=new ArrayList<>(),types=new ArrayList<>();
        for (Expression expression:values) {
            if (!expression.isAnnotationExpr()) return false;
            AnnotationExpr column=expression.asAnnotationExpr();
            if (!persistenceType(resolvedType(column.getNameAsString()),"ColumnResult")) return false;
            String label=annotationText(column,"name");
            Expression javaType=annotationArgument(column,"type");
            String type=javaType==null?"":resultClassName(javaType);
            if (!MapperSymbol.addResult(fields,label,type)) return false;
            labels.add(label);
            types.add(type);
        }
        String owner=sourceType(declaration,target.asClassExpr().getType().asString());
        if (owner.isEmpty()) return false;
        List<TypeDeclaration<?>> candidates=declaredTypes.get(owner);
        if (candidates==null) {
            result.constructors.add(new MapperSymbol.ResultConstructor(owner,labels,types));
            return true;
        }
        if (candidates.size()!=1) return false;
        List<String> parameters=resultSignature(candidates.get(0),types);
        if (parameters==null) return false;
        for (int i=0;i<labels.size();i++)
            if (!MapperSymbol.addResult(fields,labels.get(i),parameters.get(i))) return false;
        return true;
    }

    private List<String> resultSignature(TypeDeclaration<?> dto,List<String> types) {
        List<ConstructorDeclaration> constructors=dto.getConstructors();
        if (constructors.size()>32) return null;
        // The explicit canonical constructor describes the same record
        // signature as its components, not a second overload.
        Set<List<String>> matches=new HashSet<>();
        if (dto instanceof RecordDeclaration)
            matchResultParameters(((RecordDeclaration)dto).getParameters(),types,matches);
        for (ConstructorDeclaration constructor:constructors) {
            if (constructor.getParameters().stream().anyMatch(Parameter::isVarArgs)) return null;
            matchResultParameters(constructor.getParameters(),types,matches);
        }
        return matches.size()==1?matches.iterator().next():null;
    }

    private void matchResultParameters(List<Parameter> parameters,List<String> types,Set<List<String>> matches) {
        if (parameters.size()!=types.size() || matches.size()>1) return;
        List<String> signature=new ArrayList<>();
        for (int i=0;i<parameters.size();i++) {
            Parameter parameter=parameters.get(i);
            if (parameter.isVarArgs()) return;
            String spelling=parameter.getType().asString();
            String type=parameter.getType().isPrimitiveType()?spelling:receiverType(spelling);
            String getter=MapperXml.resultGetter(type);
            if (getter==null || !types.get(i).isEmpty() && !getter.equals(MapperXml.resultGetter(types.get(i))))
                return;
            signature.add(type);
        }
        matches.add(signature);
    }

    private String resultClassName(Expression type) {
        if (!type.isClassExpr()) return null;
        String name=type.asClassExpr().getType().asString();
        if (type.asClassExpr().getType().isPrimitiveType()) return name;
        String resolved=receiverType(name);
        if (resolved.isEmpty() || MapperXml.resultGetter(name)!=null && MapperXml.resultGetter(resolved)==null)
            return null;
        return resolved;
    }

    private final class NativeResult {
        private final Node declaration;
        private final MapperSymbol mapping;
        private final boolean duplicate;
        NativeResult(Node declaration,MapperSymbol mapping,boolean duplicate) {
            this.declaration=declaration;
            this.mapping=mapping;
            this.duplicate=duplicate;
        }

        boolean accepts(SqlPlan result,String owner,java.util.function.Consumer<MapperSymbol> symbols) {
            Expression type;
            String name;
            if (declaration instanceof MethodCallExpr) {
                MethodCallExpr call=(MethodCallExpr)declaration;
                if (call.getArguments().size()!=2) return false;
                Expression arg=call.getArgument(1);
                Expression origin=ormOrigin(arg,true);
                type=origin.isClassExpr()?origin:null;
                name=type==null?stableString(arg):null;
            } else {
                AnnotationExpr annotation=(AnnotationExpr)declaration;
                Expression callable=annotationArgument(annotation,"callable");
                if (callable!=null && (!callable.isBooleanLiteralExpr() || callable.asBooleanLiteralExpr().getValue()))
                    return false;
                type=annotationArgument(annotation,"resultClass");
                boolean inline=false;
                for (String key:Arrays.asList("columns","entities","classes")) {
                    Expression member=annotationArgument(annotation,key);
                    if (member==null) continue;
                    if (member.isArrayInitializerExpr() && member.asArrayInitializerExpr().getValues().isEmpty()) continue;
                    String expected=key.equals("columns")?"ColumnResult":key.equals("entities")?"EntityResult":"ConstructorResult";
                    List<Expression> items=member.isArrayInitializerExpr()?member.asArrayInitializerExpr().getValues():
                            Collections.singletonList(member);
                    for (Expression item:items)
                        if (!item.isAnnotationExpr() || !("jakarta.persistence."+expected).equals(
                                resolvedType(item.asAnnotationExpr().getNameAsString()))) return false;
                    inline=true;
                }
                if (inline) return type==null && annotationArgument(annotation,"resultSetMapping")==null &&
                        "jakarta.persistence.NamedNativeQuery".equals(resolvedType(annotation.getNameAsString())) &&
                        MapperSymbol.inlineResult(annotationText(annotation,"name"),owner,start(annotation),
                                annotationOwner(annotation),result,resultFields(annotation),symbols);
                if (annotationArgument(annotation,"resultSetMapping")==null && type==null) return true;
                if (annotationArgument(annotation,"resultSetMapping")!=null && type!=null) return false;
                name=annotationText(annotation,"resultSetMapping");
            }
            if (type!=null) {
                String resolved=resultClassName(type);
                return resolved!=null && MapperXml.scalarResult(resolved,result);
            }
            if (name==null || name.isEmpty() || duplicate) return false;
            MapperSymbol use=MapperSymbol.resultUse(name,owner,start(declaration),annotationOwner(declaration),result);
            if (!use.acceptsResult(mapping,symbols instanceof MapperSymbol.IndexedSink)) return false;
            symbols.accept(use);
            return true;
        }
    }

    private static Expression annotationArgument(AnnotationExpr annotation,String key) {
        if (key.equals("value") && annotation.isSingleMemberAnnotationExpr()) return annotation.asSingleMemberAnnotationExpr().getMemberValue();
        if (annotation.isNormalAnnotationExpr())
            for (MemberValuePair pair:annotation.asNormalAnnotationExpr().getPairs())
                if (pair.getNameAsString().equals(key)) return pair.getValue();
        return null;
    }

    // A provider may be called by several methods. Validate every receiver
    // against each rendered SQL path before accepting a shared literal.
    private MapperXml.Command mapperCommand(List<AnnotationExpr> sites) {
        String name=sites.get(0).getName().getIdentifier();
        if (name.endsWith("Provider")) name=name.substring(0,name.length()-"Provider".length());
        boolean affectData=true;
        Set<String> receivers=new LinkedHashSet<>();
        for (AnnotationExpr site:sites) {
            Expression flag=annotationArgument(site,"affectData");
            affectData&=flag!=null && flag.isBooleanLiteralExpr() && flag.asBooleanLiteralExpr().getValue();
            MethodDeclaration method=ancestor(site,MethodDeclaration.class).orElse(null);
            if (method==null || !name.equals("Select")) continue;
            com.github.javaparser.ast.type.Type type=method.getType();
            if (type.isClassOrInterfaceType()) {
                com.github.javaparser.ast.type.ClassOrInterfaceType wrapper=type.asClassOrInterfaceType();
                if (wrapper.getTypeArguments().isPresent() && wrapper.getTypeArguments().get().size()==1 &&
                        Arrays.asList("java.util.List","java.util.Collection","java.util.Set","java.util.Optional",
                                "org.apache.ibatis.cursor.Cursor").contains(sourceType(method,wrapper.getNameWithScope())))
                    type=wrapper.getTypeArguments().get().get(0);
            }
            String spelling=type.asString();
            if (type.isVoidType() || type.isPrimitiveType() || spelling.equals("byte[]")) receivers.add(spelling);
            else if (!localTypeNames.contains(spelling)) {
                String resolved=receiverType(spelling);
                if (MapperXml.mapperResultGetter(resolved,false)!=null) receivers.add(resolved);
            }
        }
        return new MapperXml.Command(name,affectData,receivers);
    }

    private UnitPlan mapperAnnotation(AnnotationExpr annotation,String id,int pos,List<LiteralStringValueExpr> leaves,
                                      BitSet separators,DialectProfile from,DialectProfile to,SqlEngine engine,
                                      java.util.function.Consumer<MapperSymbol> symbols,Map<TextEdit,String> decoded) {
        List<MapperSymbol> uses=new ArrayList<>();
        UnitPlan plan=planLiterals(id,pos,leaves,Collections.emptyList(),ConsumerKind.MAPPER,from,to,
                engine,uses::add,decoded,Collections.emptyList(),separators,false,mapperCommand(Collections.singletonList(annotation)));
        uses.forEach(symbols);
        return checkMapperInput(annotation,plan,uses);
    }

    // Check explicit mapper aliases at their physical Java use. Nested
    // properties and application callers also need the project-wide index.
    private UnitPlan checkMapperInput(AnnotationExpr site,UnitPlan plan,List<MapperSymbol> uses) {
        if (!plan.diagnostic.isEmpty() || uses.isEmpty()) return plan;
        MethodDeclaration method=ancestor(site,MethodDeclaration.class).orElse(null);
        if (method==null || method.getParameters().isEmpty()) return plan;
        List<MapperSymbol.DtoProperty> inputs=mapperParameters(method);
        boolean named=true;
        for (Parameter argument:method.getParameters()) {
            if (argument.getAnnotations().isEmpty() || declaredParamName(argument)==null) {
                named=false;
                break;
            }
        }
        Map<String,MapperSymbol.DtoProperty> byName=new HashMap<>();
        for (MapperSymbol.DtoProperty input:inputs) byName.put(input.name,input);
        for (MapperSymbol use:uses) {
            if (use.kind!=MapperSymbol.Kind.BIND_USE) continue;
            MapperSymbol.DtoProperty slot=byName.getOrDefault(use.parameter,byName.get(MapperSymbol.SINGLE_SCALAR));
            if (slot==null && named && use.parameter!=null && MapperBindings.property(use.parameter) &&
                    use.parameter.indexOf('.')<0 && !use.parameter.startsWith("_"))
                return new UnitPlan(plan.id,use.offset,"MAPPER_ARGUMENT_NAME_REQUIRED",Collections.emptyList(),
                        "NAMED_PARAMETER","JAVA_PARAMETER → MAPPER_BIND")
                        .withPathCounts(plan).withFeatures(plan.features,plan.sqlShapes);
            if (slot!=null && slot.type.conflicts(use.valueType)) {
                Parameter parameter=method.getParameter(slot.ordinal);
                return new UnitPlan(plan.id,start(parameter),"BIND_HANDLER_TYPE_CONFLICT",Collections.emptyList(),
                        slot.type.name()+"_TO_"+use.valueType.name(),
                        "JAVA_PARAMETER("+(slot.ordinal+1)+") "+slot.type.name()+" \u2192 TYPE_HANDLER "+use.valueType.name())
                        .withPathCounts(plan).withFeatures(plan.features,plan.sqlShapes);
            }
        }
        return plan;
    }

    private UnitPlan providerProblem(AnnotationExpr site,String reason) {
        int at=start(site);
        return new UnitPlan("mybatis-"+site.getName().getIdentifier()+"@"+at,at,reason,Collections.emptyList(),"","",-1);
    }

    // Never load the provider or evaluate Java. Require a unique literal-returning
    // method and a fully resolved owner in this compilation unit.
    private MethodDeclaration providerMethod(AnnotationExpr site) {
        Expression type=annotationArgument(site,"type"),value=annotationArgument(site,"value");
        if (type==null) type=value;
        if (type==null || !type.isClassExpr() || value!=null && !value.equals(type)) return null;
        String owner=sourceType(site,type.asClassExpr().getType().asString());
        List<TypeDeclaration<?>> definitions=declaredTypes.get(owner);
        if (definitions==null || definitions.size()!=1 || !(definitions.get(0) instanceof ClassOrInterfaceDeclaration)) return null;
        ClassOrInterfaceDeclaration declaration=(ClassOrInterfaceDeclaration)definitions.get(0);
        if (!declaration.getExtendedTypes().isEmpty() || !declaration.getImplementedTypes().isEmpty()) return null;
        Node parent=declaration;
        while (parent instanceof TypeDeclaration) {
            Node outer=parent.getParentNode().orElse(null);
            if (!((TypeDeclaration<?>)parent).isPublic() && !(outer instanceof ClassOrInterfaceDeclaration &&
                    ((ClassOrInterfaceDeclaration)outer).isInterface())) return null;
            parent=outer;
        }
        Expression name=annotationArgument(site,"method");
        if (name!=null && !name.isStringLiteralExpr()) return null;
        String method=name==null?"":name.asStringLiteralExpr().asString();
        List<MethodDeclaration> choices=declaration.getMethodsByName(method.isEmpty()?"provideSql":method);
        if (choices.size()!=1) return null;
        MethodDeclaration target=choices.get(0);
        if (!target.isStatic() || !target.isPublic() && !declaration.isInterface() ||
                !target.getBody().isPresent() ||
                dtoValueType(target.getTypeAsString())!=MapperSymbol.ValueType.STRING) return null;
        // Resolve ownership before checking caller signatures. An invalid
        // caller still consumes this method's physical source.
        return target;
    }

    // ProviderSqlSource resolves a parameter map by the provider's own
    // ParamNameResolver names. Declaration order need not match the mapper.
    private boolean providerArguments(MethodDeclaration mapper,MethodDeclaration provider) {
        int count=mapper.getParameters().size();
        if (count!=provider.getParameters().size() || count>32 ||
                !provider.getTypeParameters().isEmpty() || !mapper.getTypeParameters().isEmpty()) return false;
        Map<String,Parameter> arguments=new HashMap<>();
        for (Parameter argument:mapper.getParameters()) {
            String key=providerParameter(argument,count);
            if (key==null || arguments.put(key,argument)!=null) return false;
        }
        for (Parameter input:provider.getParameters()) {
            String key=providerParameter(input,count);
            Parameter argument=key==null?null:arguments.remove(key);
            if (argument==null || !input.getType().equals(argument.getType()) ||
                    !input.getType().isPrimitiveType() && dtoValueType(input.getTypeAsString())==MapperSymbol.ValueType.UNKNOWN)
                return false;
        }
        return arguments.isEmpty();
    }

    private String providerParameter(Parameter parameter,int count) {
        if (parameter.isVarArgs()) return null;
        if (parameter.getAnnotations().isEmpty()) return count==1?"":null;
        if (parameter.getAnnotations().size()!=1) return null;
        String name=declaredParamName(parameter);
        return name!=null && MapperBindings.property(name) && name.indexOf('.')<0?name:null;
    }

    // Index only visible reflection targets. An unknown member name on a known
    // class can expose any of its providers, without loading application code.
    private void indexMemberLookup(MethodCallExpr call,String method,Map<String,Set<String>> reflected,boolean field) {
        Expression receiver;
        Expression name;
        if (field) {
            if ("getDeclaredField".equals(method) || "getDeclaredFields".equals(method)) {
                receiver=call.getScope().orElse(null);
                name=call.getArguments().isEmpty()?null:call.getArgument(0);
            } else if (("findStaticGetter".equals(method) || "findStaticVarHandle".equals(method)) &&
                    call.getArguments().size()==3) {
                receiver=call.getArgument(0);
                name=call.getArgument(1);
            } else return;
        } else switch (method) {
            case "getMethod": case "getDeclaredMethod":
                if (call.getArguments().isEmpty()) return;
                receiver=call.getScope().orElse(null);
                name=call.getArgument(0);
                break;
            case "getMethods": case "getDeclaredMethods":
                receiver=call.getScope().orElse(null);
                name=null;
                break;
            case "findStatic":
                if (call.getArguments().size()!=3) return;
                receiver=call.getArgument(0);
                name=call.getArgument(1);
                break;
            default: return;
        }
        if (receiver==null) return;
        if (receiver.isNameExpr()) receiver=localInitializer(receiver.asNameExpr()).orElse(receiver);
        while (receiver.isEnclosedExpr()) receiver=receiver.asEnclosedExpr().getInner();
        String owner="*";
        if (receiver.isClassExpr()) {
            owner=sourceType(receiver,receiver.asClassExpr().getType().asString());
            if (!owner.isEmpty() && !declaredTypes.containsKey(owner)) return;
            if (owner.isEmpty()) owner="*";
        }
        String member=name==null?null:stableString(name);
        reflected.computeIfAbsent(owner,key->new HashSet<>()).add(member==null?"*":member);
    }

    private static boolean reflectedMember(Map<String,Set<String>> reflected,String type,String name) {
        Set<String> methods=reflected.get(type);
        Set<String> unknown=reflected.get("*");
        return methods!=null && (methods.contains("*") || methods.contains(name)) ||
                unknown!=null && (unknown.contains("*") || unknown.contains(name));
    }

    private void providerPlans(MethodDeclaration target,List<AnnotationExpr> sites,Set<String> invokedNames,
                               Map<String,Set<String>> reflected,
                               DialectProfile from,DialectProfile to,SqlEngine engine,
                               java.util.function.Consumer<MapperSymbol> symbols,Set<Node> consumed,
                               Map<TextEdit,String> decoded,List<UnitPlan> calls) {
        List<LiteralStringValueExpr> leaves=new ArrayList<>();
        String problem="";
        List<Expression> returns=new ArrayList<>();
        Map<NameExpr,Expression> locals=new IdentityHashMap<>();
        TypeDeclaration<?> owner=ancestor(target,TypeDeclaration.class).orElse(null);
        String failure=providerReturns(target,returns,locals,leaves);
        if (!failure.isEmpty()) problem=failure;
        else if (owner==null || reflectedMember(reflected,JavaDto.qualifiedName(owner),target.getNameAsString()))
            problem="JAVA_PROVIDER_REFLECTION_REQUIRED";
        else if (invokedNames.contains(target.getNameAsString())) problem="JAVA_SHARED_USAGE_REQUIRED";
        String command=sites.get(0).getName().getIdentifier();
        for (AnnotationExpr site:sites) {
            Expression vendor=annotationArgument(site,"databaseId");
            if (!defaultMapperProfile(site) || !command.equals(site.getName().getIdentifier()))
                problem="MAPPER_EXECUTION_PROFILE_REQUIRED";
            if (vendor!=null && (!vendor.isStringLiteralExpr() || !vendor.asStringLiteralExpr().asString().isEmpty()))
                problem="DATABASE_ID_ANNOTATION_REQUIRED";
        }
        if (!problem.isEmpty()) {
            for (AnnotationExpr site:sites) calls.add(providerProblem(site,problem));
            return;
        }
        consumed.addAll(leaves);
        String group="provider-"+start(target);
        List<MapperSymbol> uses=new ArrayList<>();
        MapperXml.Command operation=mapperCommand(sites);
        UnitPlan first=conditionalSql(group,start(target),returns,locals,Collections.emptyList(),ConsumerKind.PROVIDER,
                from,to,engine,uses::add,decoded,consumed,Collections.emptyList(),false,operation);
        // A provider has one physical edit but a separate binding contract
        // for each caller. Never publish a partial cross-product of symbols.
        if (!uses.isEmpty() && sites.size()>65536/uses.size()) {
            for (AnnotationExpr site:sites) calls.add(providerProblem(site,"JAVA_SQL_VARIANT_LIMIT").coupled(group));
            return;
        }
        Map<AnnotationExpr,UnitPlan> failures=new IdentityHashMap<>();
        UnitPlan blocked=null;
        if (first.diagnostic.isEmpty()) for (AnnotationExpr site:sites) {
            SqlEngine.checkAnalysisCancellation();
            MethodDeclaration mapper=ancestor(site,MethodDeclaration.class).orElse(null);
            UnitPlan checked=!target.getParameters().isEmpty() && (mapper==null || !providerArguments(mapper,target))?
                    providerProblem(site,"JAVA_PROVIDER_METHOD_REQUIRED"):checkMapperInput(site,first,uses);
            if (checked!=first) {
                failures.put(site,checked);
                blocked=UnitPlan.primaryFailure(blocked,checked);
            }
        }
        boolean primary=true;
        for (AnnotationExpr site:sites) {
            int at=start(site);
            String id="mybatis-"+command+"@"+at;
            MethodDeclaration method=ancestor(site,MethodDeclaration.class).orElse(null);
            Node parent=method==null?null:method.getParentNode().orElse(null);
            if (parent instanceof ClassOrInterfaceDeclaration && ((ClassOrInterfaceDeclaration)parent).isInterface()) {
                String namespace=JavaDto.qualifiedName((ClassOrInterfaceDeclaration)parent);
                if (!namespace.isEmpty()) symbols.accept(new MapperSymbol(MapperSymbol.Kind.STATEMENT,"mybatis",
                        namespace+"."+method.getNameAsString(),id,at).inDeclaration(at,null));
            }
            for (MapperSymbol use:uses) symbols.accept(new MapperSymbol(use.kind,use.framework,use.name,id,
                    use.offset,use.parameter,use.flow,use.year,use.valueType));
            UnitPlan own=failures.get(site);
            UnitPlan result=own!=null?own:blocked!=null?blocked:first;
            boolean dependent=blocked!=null && own==null;
            UnitPlan plan=new UnitPlan(id,dependent?at:result.offset,result.diagnostic,primary?result.edits:Collections.emptyList(),
                    dependent?"SHARED_PROVIDER":result.subject,dependent?"SHARED_PROVIDER \u2192 "+result.valueFlow:result.valueFlow,first.sqlUnits).withFeatures(first.features,first.sqlShapes).withPathCounts(first);
            calls.add(sites.size()==1?plan:plan.coupled(group));
            primary=false;
        }
    }

    // Return sites are alternatives. Never concatenate their SQL or execute a guard.
    private String providerReturns(MethodDeclaration target,List<Expression> returns,Map<NameExpr,Expression> locals,
                                   List<LiteralStringValueExpr> leaves) {
        Set<Expression> definitions=Collections.newSetFromMap(new IdentityHashMap<>());
        ProviderExit exit=providerExit(target.getBody().get(),returns,definitions,0,new int[]{512});
        if (exit==ProviderExit.LIMIT) return "JAVA_SQL_VARIANT_LIMIT";
        if (exit!=ProviderExit.TERMINATES || returns.isEmpty()) return "JAVA_PROVIDER_RUNTIME_REQUIRED";
        if (definitions.isEmpty()) {
            for (Expression returned:returns)
                if (!strings(returned,leaves,true)) return "JAVA_PROVIDER_RUNTIME_REQUIRED";
            return "";
        }
        MethodScope scope=scopes.computeIfAbsent(target,MethodScope::new);
        Set<Expression> used=Collections.newSetFromMap(new IdentityHashMap<>());
        Set<String> names=new HashSet<>();
        int[] budget={65536};
        for (Expression returned:returns) {
            // Different return sites may share a declaration. Repeated expansion
            // inside one expression needs a different source ownership proof.
            Set<Expression> visited=Collections.newSetFromMap(new IdentityHashMap<>());
            if (!strings(returned,leaves,true,use->{
                if (--budget[0]<0) return null;
                String name=use.getNameAsString();
                List<VariableDeclarator> variables=scope.variables.getOrDefault(name,Collections.emptyList());
                if (variables.size()!=1 || scope.parameters.containsKey(name) || scope.writes.containsKey(name)) return null;
                VariableDeclarator variable=variables.get(0);
                Expression value=variable.getInitializer().orElse(null);
                if (!definitions.contains(value) || !visited.add(value) || start(variable)>=start(use)) return null;
                BlockStmt block=ancestor(variable,BlockStmt.class).orElse(null);
                if (block==null || !block.isAncestorOf(use)) return null;
                used.add(value);
                names.add(name);
                locals.put(use,value);
                return value;
            })) return budget[0]<0?"JAVA_SQL_VARIANT_LIMIT":"JAVA_PROVIDER_RUNTIME_REQUIRED";
            if (leaves.size()>65536) return "JAVA_SQL_VARIANT_LIMIT";
        }
        if (used.size()!=definitions.size()) return "JAVA_PROVIDER_RUNTIME_REQUIRED";
        for (String name:names) for (NameExpr use:scope.uses.getOrDefault(name,Collections.emptyList()))
            if (!locals.containsKey(use)) return "JAVA_SHARED_USAGE_REQUIRED";
        return "";
    }

    private enum ProviderExit { TERMINATES, FALLS_THROUGH, DYNAMIC, LIMIT }

    private ProviderExit providerStatements(List<Statement> body,List<Expression> returns,Set<Expression> definitions,
                                            int depth,int[] budget) {
        ProviderExit exit=ProviderExit.FALLS_THROUGH;
        for (Statement child:body) {
            if (exit==ProviderExit.TERMINATES) return ProviderExit.DYNAMIC;
            exit=providerExit(child,returns,definitions,depth+1,budget);
            if (exit==ProviderExit.DYNAMIC || exit==ProviderExit.LIMIT) return exit;
        }
        return exit;
    }

    private ProviderExit providerExit(Statement statement,List<Expression> returns,Set<Expression> definitions,
                                      int depth,int[] budget) {
        if (depth>48 || --budget[0]<0) return ProviderExit.LIMIT;
        if (statement.isThrowStmt()) return ProviderExit.TERMINATES;
        if (statement instanceof BlockStmt)
            return providerStatements(statement.asBlockStmt().getStatements(),returns,definitions,depth,budget);
        if (statement instanceof IfStmt) {
            IfStmt branch=statement.asIfStmt();
            ProviderExit yes=providerExit(branch.getThenStmt(),returns,definitions,depth+1,budget);
            if (yes==ProviderExit.DYNAMIC || yes==ProviderExit.LIMIT) return yes;
            if (!branch.getElseStmt().isPresent()) return ProviderExit.FALLS_THROUGH;
            ProviderExit no=providerExit(branch.getElseStmt().get(),returns,definitions,depth+1,budget);
            if (no==ProviderExit.DYNAMIC || no==ProviderExit.LIMIT) return no;
            return yes==ProviderExit.TERMINATES && no==ProviderExit.TERMINATES?ProviderExit.TERMINATES:ProviderExit.FALLS_THROUGH;
        }
        if (statement instanceof SwitchStmt) {
            List<SwitchEntry> entries=statement.asSwitchStmt().getEntries();
            if (entries.isEmpty()) return ProviderExit.FALLS_THROUGH;
            boolean fallback=false,reachesTail=false;
            boolean classic=entries.get(0).getType()==SwitchEntry.Type.STATEMENT_GROUP;
            for (int i=0;i<entries.size();i++) {
                if (--budget[0]<0) return ProviderExit.LIMIT;
                SwitchEntry entry=entries.get(i);
                if (classic!=(entry.getType()==SwitchEntry.Type.STATEMENT_GROUP)) return ProviderExit.DYNAMIC;
                if (entry.getLabels().isEmpty() || entry.isDefault()) {
                    if (fallback) return ProviderExit.DYNAMIC;
                    fallback=true;
                }
                List<Statement> body=entry.getStatements();
                if (classic && body.isEmpty() && i+1<entries.size()) continue;
                int end=body.size();
                boolean jumps=classic && end>0 && body.get(end-1).isBreakStmt() &&
                        !body.get(end-1).asBreakStmt().getLabel().isPresent();
                if (jumps) end--;
                ProviderExit arm=providerStatements(body.subList(0,end),returns,definitions,depth,budget);
                if (arm==ProviderExit.DYNAMIC || arm==ProviderExit.LIMIT) return arm;
                if (arm==ProviderExit.FALLS_THROUGH) {
                    if (classic && !jumps && i+1<entries.size()) return ProviderExit.DYNAMIC;
                    reachesTail=true;
                } else if (jumps) return ProviderExit.DYNAMIC;
            }
            return fallback && !reachesTail?ProviderExit.TERMINATES:ProviderExit.FALLS_THROUGH;
        }
        if (statement instanceof ReturnStmt) {
            Expression result=statement.asReturnStmt().getExpression().orElse(null);
            if (result==null) return ProviderExit.DYNAMIC;
            Expression value=innerGroup(result);
            if (value.isSwitchExpr()) {
                List<SwitchEntry> entries=value.asSwitchExpr().getEntries();
                if (entries.size()>budget[0]) return ProviderExit.LIMIT;
                budget[0]-=entries.size();
                List<Expression> arms=switchValues(entries);
                if (arms.isEmpty()) return ProviderExit.DYNAMIC;
                returns.addAll(arms);
            } else returns.add(result);
            return ProviderExit.TERMINATES;
        }
        if (statement instanceof ExpressionStmt) {
            Expression expr=statement.asExpressionStmt().getExpression();
            if (!expr.isVariableDeclarationExpr()) return ProviderExit.DYNAMIC;
            for (VariableDeclarator variable:expr.asVariableDeclarationExpr().getVariables()) {
                if (!variable.getInitializer().isPresent()) return ProviderExit.DYNAMIC;
                if ("boolean".equals(variable.getTypeAsString()) && stableGuard(variable.getInitializer().get())!=null)
                    continue;
                if (!variable.getType().isVarType() && dtoValueType(variable.getTypeAsString())!=MapperSymbol.ValueType.STRING)
                    return ProviderExit.DYNAMIC;
                definitions.add(variable.getInitializer().get());
            }
            return ProviderExit.FALLS_THROUGH;
        }
        return ProviderExit.DYNAMIC;
    }

    private boolean defaultMapperProfile(AnnotationExpr annotation) {
        MethodDeclaration method=ancestor(annotation,MethodDeclaration.class).orElse(null);
        if (method==null) return false;
        for (AnnotationExpr option:method.getAnnotations()) {
            String type=resolvedType(option.getNameAsString());
            if (type.equals("org.apache.ibatis.annotations.Lang")) return false;
            if (type.equals("org.apache.ibatis.annotations.Options")) {
                Expression statement=annotationArgument(option,"statementType");
                if (statement!=null && !(statement instanceof FieldAccessExpr &&
                        statement.asFieldAccessExpr().getNameAsString().equals("PREPARED") &&
                        resolvedType(statement.asFieldAccessExpr().getScope().toString()).equals("org.apache.ibatis.mapping.StatementType")))
                    return false;
            }
        }
        return true;
    }

    private enum ConsumerKind { STATEMENT, PREPARED, MAPPER, PROVIDER, JPA, HIBERNATE, SPRING_NAMED, CALLABLE }

    private UnitPlan planLiterals(String id,int pos,List<LiteralStringValueExpr> leaves,List<BindContract> bindings,ConsumerKind consumer,
                                  DialectProfile from,DialectProfile to,SqlEngine engine,java.util.function.Consumer<MapperSymbol> symbols,
                                  Map<TextEdit,String> decoded) {
        return planLiterals(id,pos,leaves,bindings,consumer,from,to,engine,symbols,decoded,Collections.emptyList());
    }

    private UnitPlan planLiterals(String id,int pos,List<LiteralStringValueExpr> leaves,List<BindContract> bindings,ConsumerKind consumer,
                                  DialectProfile from,DialectProfile to,SqlEngine engine,java.util.function.Consumer<MapperSymbol> symbols,
                                  Map<TextEdit,String> decoded,List<MethodCallExpr> nativeCalls) {
        return planLiterals(id,pos,leaves,bindings,consumer,from,to,engine,symbols,decoded,nativeCalls,null,false);
    }

    private UnitPlan planLiterals(String id,int pos,List<LiteralStringValueExpr> leaves,List<BindContract> bindings,ConsumerKind consumer,
                                  DialectProfile from,DialectProfile to,SqlEngine engine,java.util.function.Consumer<MapperSymbol> symbols,
                                  Map<TextEdit,String> decoded,List<MethodCallExpr> nativeCalls,BitSet separators,boolean checkMarkers) {
        return planLiterals(id,pos,leaves,bindings,consumer,from,to,engine,symbols,decoded,nativeCalls,separators,checkMarkers,null);
    }

    private UnitPlan planLiterals(String id,int pos,List<LiteralStringValueExpr> leaves,List<BindContract> bindings,ConsumerKind consumer,
                                  DialectProfile from,DialectProfile to,SqlEngine engine,java.util.function.Consumer<MapperSymbol> symbols,
                                  Map<TextEdit,String> decoded,List<MethodCallExpr> nativeCalls,BitSet separators,boolean checkMarkers,
                                  MapperXml.Command mapperCommand) {
        // A complete literal group has its own source boundary. Stage symbols
        // until decoding and planning succeed so a defect cannot leak a partial
        // caller into the cross-file reference index.
        MapperSymbol.Pending staged=new MapperSymbol.Pending();
        java.util.function.Consumer<MapperSymbol> sink=staged.sink(symbols);
        UnitPlan planned;
        try {
            planned=readLiterals(id,pos,leaves,bindings,consumer,from,to,engine,sink,decoded,
                    nativeCalls,separators,checkMarkers,mapperCommand);
        } catch (java.util.concurrent.CancellationException cancelled) {
            throw cancelled;
        } catch (RuntimeException defect) {
            return literalProblem(id,pos,defect);
        }
        planned=staged.check(planned);
        if (!planned.diagnostic.endsWith("INTERNAL_FAILURE")) staged.publish(symbols);
        return planned;
    }

    private UnitPlan readLiterals(String id,int pos,List<LiteralStringValueExpr> leaves,List<BindContract> bindings,ConsumerKind consumer,
                                  DialectProfile from,DialectProfile to,SqlEngine engine,java.util.function.Consumer<MapperSymbol> symbols,
                                  Map<TextEdit,String> decoded,List<MethodCallExpr> nativeCalls,BitSet separators,boolean checkMarkers,
                                  MapperXml.Command mapperCommand) {
            SqlEngine.checkAnalysisCancellation();
            boolean mapper=consumer==ConsumerKind.MAPPER || consumer==ConsumerKind.PROVIDER,jpa=consumer==ConsumerKind.JPA;
            List<Literal> parts=new ArrayList<>();
            StringBuilder joined=new StringBuilder();
            for (LiteralStringValueExpr leaf:leaves) {
                if (separators!=null && separators.get(parts.size())) joined.append(' ');
                Literal part=new Literal(leaf,joined.length());
                if (part.value.length()>engine.limits.maxFileBytes-joined.length())
                    return new UnitPlan(id,start(leaf),"PATCH_SIZE_LIMIT",Collections.emptyList());
                parts.add(part);
                joined.append(part.value);
            }
            // MapperAnnotationBuilder joins array elements with spaces and trims the complete script.
            int begin=0,end=joined.length();
            if (consumer==ConsumerKind.MAPPER) {
                while (begin<end && joined.charAt(begin)<=' ') begin++;
                while (end>begin && joined.charAt(end-1)<=' ') end--;
            }
            final int shift=begin;
            String sql=joined.substring(begin,end);
            if (mapper && sql.startsWith("<script>")) {
                UnitPlan script=MapperXml.annotationScript(sql,mapperCommand,from,to,engine,
                        id,offset->javaOffset(parts,shift+offset,-1),symbols);
                int at=javaOffset(parts,shift+script.offset,pos);
                return mapLiteralEdits(id,pos,parts,shift,sql,true,engine,decoded,script,at);
            }
            MapperBindings markers=null;
            SqlPlan result;
            List<TextEdit> sqlEdits;
            try {
                if (checkMarkers) {
                    int marker=SqlLexer.firstJdbcMarker(sql,from);
                    if (marker>=0) return new UnitPlan(id,javaOffset(parts,shift+marker,pos),
                            "JAVA_SHARED_BIND_CONFLICT",Collections.emptyList());
                }
                if (jpa) {
                    int marker=SqlLexer.firstExplicitBind(sql,from);
                    if (marker>=0) return new UnitPlan(id,javaOffset(parts,shift+marker,pos),
                            "JPA_PARAMETER_PROFILE_REQUIRED",Collections.emptyList());
                }
                if (mapper && MapperBindings.firstMarker(sql,false)>=0)
                    markers=new MapperBindings(sql,from);
                if (consumer==ConsumerKind.CALLABLE) {
                    result=callablePlan(sql,nativeCalls,from,to,engine);
                } else if (consumer==ConsumerKind.HIBERNATE || consumer==ConsumerKind.SPRING_NAMED) {
                    boolean spring=consumer==ConsumerKind.SPRING_NAMED;
                    MapperBindings.NativeStyle style=spring?MapperBindings.NativeStyle.SPRING:MapperBindings.NativeStyle.HIBERNATE;
                    markers=new MapperBindings(sql,from,false,style);
                    List<BindContract> common=null;
                    for (MethodCallExpr nativeCall:nativeCalls) {
                        scalarLimit=null;
                        markers.beginArguments();
                        List<BindContract> arguments=spring?springArguments(nativeCall,markers):jpaParameterTypes(nativeCall,markers);
                        if (arguments==null && scalarLimit!=null)
                            return new UnitPlan(id,start(scalarLimit),"JAVA_VALUE_FLOW_LIMIT",Collections.emptyList());
                        if (arguments==null) return bindingProblem(id,javaOffset(parts,shift+markers.argumentOffset(),pos),
                                style.issue,markers,nativeCall);
                        common=mergeBindings(common,arguments,markers);
                        if (common==null) return bindingProblem(id,javaOffset(parts,shift+markers.argumentOffset(),pos),
                                "JAVA_SHARED_BIND_CONFLICT",markers,nativeCall);
                    }
                    if (common==null) throw new TemplatePaths.Unresolved(style.issue,markers.argumentOffset());
                    // Merge once per logical argument. Expand repeated names and ordinals only
                    // after all execution sites agree on the contract.
                    // Spring rows require a JDBC type or SqlParameterValue at every write.
                    // Hibernate setParameter still needs an independent SQL type context.
                    result=engine.planBindings(markers.sql,from,to,markers.expand(common),!spring);
                } else if (markers!=null) {
                    markers.reportUses(id,offset->javaOffset(parts,shift+offset,-1),symbols);
                    result=markers.plan(engine,from,to);
                }
                else if (consumer==ConsumerKind.STATEMENT) result=engine.plan(sql,from,to);
                else result=engine.planBindings(sql,from,to,bindings,jpa);
                if ((checkMarkers || jpa) && result.diagnostic.isEmpty() &&
                        (from!=to || !result.edits.isEmpty())) {
                    try {
                        int marker=checkMarkers?SqlLexer.firstJdbcMarker(result.candidate,to):-1;
                        boolean shared=marker>=0;
                        if (!shared && jpa) marker=SqlLexer.firstExplicitBind(result.candidate,to);
                        if (marker>=0) throw new TemplatePaths.Unresolved(
                                shared?"JAVA_SHARED_BIND_CONFLICT":"JPA_PARAMETER_PROFILE_REQUIRED",
                                TextEdit.originalOffset(marker,result.edits));
                    } catch (SqlProblem problem) {
                        throw new TemplatePaths.Unresolved(problem,TextEdit.originalOffset(problem.offset,result.edits));
                    }
                }
                boolean mutation=result.features.contains(SqlPlan.Feature.DML);
                if (result.diagnostic.isEmpty() && consumer!=ConsumerKind.CALLABLE &&
                        (mutation || result.features.contains(SqlPlan.Feature.QUERY))) {
                    for (MethodCallExpr request:nativeCalls) {
                        if (mutation && !result.acceptsIdentityExecutions(executionCounts.getOrDefault(request,1)))
                            throw new TemplatePaths.Unresolved("DML_IDENTITY_RANGE_REQUIRED",0);
                        ExecutionMode mode=consumer==ConsumerKind.STATEMENT && "addBatch".equals(request.getNameAsString())
                                ?ExecutionMode.UPDATE:executionModes.getOrDefault(request,executionMode(request.getNameAsString()));
                        boolean returnsRows=!mutation || result.resultColumnCount()>0;
                        if (mode==ExecutionMode.CONFLICT || mode==ExecutionMode.UPDATE && returnsRows ||
                                mode==ExecutionMode.ROWS && !returnsRows)
                            throw new TemplatePaths.Unresolved(mutation?"JAVA_DML_EXECUTION_CONTRACT_REQUIRED":
                                    "JAVA_QUERY_EXECUTION_CONTRACT_REQUIRED",0);
                    }
                }
                if (result.diagnostic.isEmpty() && (consumer==ConsumerKind.JPA || consumer==ConsumerKind.HIBERNATE)) {
                    for (MethodCallExpr request:nativeCalls) {
                        NativeResult mapping=nativeResults.get(request);
                        if (mapping!=null && !mapping.accepts(result,id,symbols))
                            throw new TemplatePaths.Unresolved("JPA_RESULT_CONTRACT_REQUIRED",0);
                    }
                }
                if (result.diagnostic.isEmpty() && consumer==ConsumerKind.JPA && !leaves.isEmpty()) {
                    AnnotationExpr annotation=ancestor(leaves.get(0),AnnotationExpr.class).orElse(null);
                    MapperSymbol declaration=namedDeclarations.get(annotation);
                    if (declaration!=null) declaration.nativeDeclaration(result);
                    NativeResult mapping=nativeResults.get(annotation);
                    if (mapping!=null && !mapping.accepts(result,id,symbols))
                        throw new TemplatePaths.Unresolved("JPA_RESULT_CONTRACT_REQUIRED",0);
                }
                if (result.diagnostic.isEmpty() && (consumer==ConsumerKind.PREPARED || consumer==ConsumerKind.STATEMENT ||
                        consumer==ConsumerKind.SPRING_NAMED))
                    for (MethodCallExpr request:nativeCalls) {
                        if (SPRING_OPERATIONS.contains(request.getNameAsString())) {
                            if (!verifiedSpringResult(request,result))
                                throw new TemplatePaths.Unresolved("JDBC_RESULT_READ_CONTRACT_REQUIRED",0);
                            continue;
                        }
                        if (request.getArguments().size()==2 && !request.getNameAsString().equals("addBatch") && (!verifiedKeyRequest(request.getArgument(1),result) ||
                                !verifiedKeyReads(request,result)))
                            throw new TemplatePaths.Unresolved("GENERATED_KEY_DRIVER_CONTRACT_REQUIRED",0);
                        if (!verifiedQueryReads(request,result))
                            throw new TemplatePaths.Unresolved("JDBC_RESULT_READ_CONTRACT_REQUIRED",0);
                    }
                if (mapperCommand!=null && result.diagnostic.isEmpty()) mapperCommand.verify(result);
                if (mapper && markers==null) MapperBindings.verifyUnbound(result,false);
                sqlEdits=markers==null || !result.diagnostic.isEmpty()?result.edits:markers.verify(result,to,engine.limits.maxFileBytes);
            } catch (TemplatePaths.Unresolved issue) {
                if (consumer==ConsumerKind.CALLABLE && scalarLimit!=null && "JAVA_VALUE_FLOW_LIMIT".equals(issue.getMessage()))
                    return new UnitPlan(id,start(scalarLimit),issue.getMessage(),Collections.emptyList());
                return new UnitPlan(id,javaOffset(parts,shift+issue.offset,pos),issue.getMessage(),Collections.emptyList(),issue.subject,issue.flow);
            } catch (SqlProblem issue) {
                return new UnitPlan(id,javaOffset(parts,shift+issue.offset,pos),issue.getMessage(),Collections.emptyList(),issue.subject,issue.flow);
            }
            int reported=javaOffset(parts,shift+(markers==null?result.offset:markers.original(result.offset)),pos);
            UnitPlan plan=new UnitPlan(id,reported,result.diagnostic,sqlEdits,result.subject,result.valueFlow).withFeatures(result.features,result.sqlShapes);
            return mapLiteralEdits(id,pos,parts,shift,sql,mapper,engine,decoded,plan,reported);
    }

    private UnitPlan mapLiteralEdits(String id,int pos,List<Literal> parts,int shift,String sql,boolean mapper,
                                    SqlEngine engine,Map<TextEdit,String> decoded,UnitPlan result,int reported) {
            List<TextEdit> edits=new ArrayList<>();
            String diagnostic=result.diagnostic;
            TextEdit.Preview script=mapper?new TextEdit.Preview(sql,engine.limits.maxFileBytes):null;
            int owner=0;
            for (TextEdit edit:result.edits) {
                if (script!=null && !script.append(edit))
                    return new UnitPlan(id,pos,"ANNOTATION_TEMPLATE_PATH_REQUIRED",Collections.emptyList());
                int left=shift+edit.range.start,right=shift+edit.range.end;
                while (owner<parts.size() && !parts.get(owner).contains(left,right)) owner++;
                Literal inside=owner<parts.size()?parts.get(owner):null;
                if (inside==null) {
                    reported=javaOffset(parts,left,pos);
                    diagnostic="JAVA_PATCH_CROSSES_LITERAL";
                    edits.clear();
                    break;
                }
                Span range=new Span(inside.offset(left),left==right?inside.offset(left):inside.endOffset(right));
                String raw=range.in(java);
                if ((raw.indexOf('\n')>=0 || raw.indexOf('\r')>=0) &&
                        (edit.original.indexOf('\n')>=0 || edit.original.indexOf('\r')>=0 ||
                         edit.original.codePointCount(0,edit.original.length())!=
                                 edit.replacement.codePointCount(0,edit.replacement.length()) ||
                         edit.replacement.codePoints().anyMatch(Character::isWhitespace))) {
                    reported=range.start;
                    diagnostic="JAVA_PATCH_CROSSES_LITERAL";
                    edits.clear();
                    break;
                }
                if (right-left!=edit.original.length() || !inside.value.startsWith(edit.original,left-inside.base)) {
                    reported=range.start;
                    diagnostic="JAVA_LITERAL_COORDINATES";
                    edits.clear();
                    break;
                }
                TextEdit encoded=inside.encode(edit,left,range,raw);
                if (encoded==null) {
                    reported=range.start;
                    diagnostic="JAVA_PATCH_CROSSES_LITERAL";
                    edits.clear();
                    break;
                }
                decoded.put(encoded,edit.replacement);
                edits.add(encoded);
            }
            if (script!=null && diagnostic.isEmpty() && !script.isEmpty()) {
                if (script.oversized()) return new UnitPlan(id,pos,"PATCH_SIZE_LIMIT",Collections.emptyList());
                String target=script.finish();
                if (sql.equals(sql.trim()) && !target.equals(target.trim()) || target.startsWith("<script>")!=sql.startsWith("<script>"))
                    return new UnitPlan(id,pos,"ANNOTATION_TEMPLATE_PATH_REQUIRED",Collections.emptyList());
            }
            // Local definitions need not be declared in concatenation order.
            if (edits.size()>1) edits.sort(TextEdit.ORDER);
            return new UnitPlan(id,reported,diagnostic,edits,result.subject,result.valueFlow,result.sqlUnits)
                    .withFeatures(result.features,result.sqlShapes).withPathCounts(result);
    }

    private int javaOffset(List<Literal> parts,int offset,int fallback) {
        // A synthetic annotation separator belongs to neither literal. Select the
        // rightmost equal base so empty fragments cannot hide the next character.
        int low=0,high=parts.size();
        while (low<high) {
            int mid=(low+high)>>>1;
            if (parts.get(mid).base<=offset) low=mid+1;
            else high=mid;
        }
        if (low==0) return fallback;
        Literal part=parts.get(low-1);
        int end=part.base+part.value.length();
        return offset<end || offset==end && low==parts.size()?part.offset(offset):fallback;
    }

    // Only direct SQL consumers contribute a vote. Any assignment, escape or unknown receiver leaves a missing vote.
    private boolean verifiedKeyRequest(Expression argument,SqlPlan result) {
        if (argument.isFieldAccessExpr()) {
            FieldAccessExpr option=argument.asFieldAccessExpr();
            String owner=resolvedType(option.getScope().toString());
            if (!"java.sql.Statement".equals(owner) && !"java.sql.PreparedStatement".equals(owner)) return false;
            String name=option.getNameAsString();
            return "NO_GENERATED_KEYS".equals(name) ||
                    "RETURN_GENERATED_KEYS".equals(name) && result.verifiesGeneratedKey(null);
        }
        if (!argument.isArrayCreationExpr()) return false;
        ArrayCreationExpr names=argument.asArrayCreationExpr();
        if (names.getLevels().size()!=1 || !names.getInitializer().isPresent() ||
                !Arrays.asList("String","java.lang.String").contains(names.getElementType().asString())) return false;
        List<Expression> columns=names.getInitializer().get().getValues();
        return columns.size()==1 && columns.get(0).isStringLiteralExpr() &&
                result.verifiesGeneratedKey(columns.get(0).asStringLiteralExpr().asString());
    }

    private final class SharedLiteral {
        final List<LiteralStringValueExpr> leaves;
        final Expression choice;
        final int uses,at;
        final List<UnitPlan> consumers=new ArrayList<>();
        final List<MethodCallExpr> nativeCalls=new ArrayList<>();
        List<BindContract> types;
        ConsumerKind kind;
        boolean conflict,mixedJdbc;
        int limitAt=-1;
        SharedLiteral(List<LiteralStringValueExpr> leaves,Expression choice,int uses,int at) {
            this.leaves=leaves;
            this.choice=choice;
            this.uses=uses;
            this.at=at;
        }
        void accept(String id,int offset,List<BindContract> bindings,ConsumerKind consumer) {
            if (bindings==null) conflict=true;
            else if (types==null) { types=bindings; kind=consumer; }
            else if ((kind==ConsumerKind.JPA)!=(consumer==ConsumerKind.JPA) ||
                    (kind==ConsumerKind.HIBERNATE)!=(consumer==ConsumerKind.HIBERNATE) ||
                    (kind==ConsumerKind.SPRING_NAMED)!=(consumer==ConsumerKind.SPRING_NAMED) ||
                    (kind==ConsumerKind.CALLABLE)!=(consumer==ConsumerKind.CALLABLE)) conflict=true;
            else {
                List<BindContract> merged=mergeBindings(types,bindings);
                if (merged==null) conflict=true;
                else types=merged;
                if (kind!=consumer) mixedJdbc=true;
            }
            consumers.add(new UnitPlan(id,offset,"",Collections.emptyList()));
        }
        void plan(List<UnitPlan> output,DialectProfile from,DialectProfile to,SqlEngine engine,
                  java.util.function.Consumer<MapperSymbol> symbols,Map<TextEdit,String> decoded) {
            String key="java-local@"+at;
            boolean checkMarkers=mixedJdbc;
            UnitPlan result=null;
            String problem=limitAt>=0?"JAVA_VALUE_FLOW_LIMIT":conflict?"JAVA_SHARED_BIND_CONFLICT":
                    uses!=consumers.size()?"JAVA_SHARED_USAGE_REQUIRED":"";
            if (problem.isEmpty()) {
                result=choice==null?planLiterals(key,at,leaves,types,kind,from,to,engine,symbols,decoded,nativeCalls,null,checkMarkers):
                        conditionalSql(key,at,choice,types,kind,from,to,engine,symbols,decoded,null,nativeCalls,checkMarkers);
                problem=result.diagnostic;
            }
            boolean shared=problem.isEmpty() && !result.edits.isEmpty();
            if (shared) output.add(new UnitPlan(key,at,"",result.edits,"","",0).coupled(key));
            for (UnitPlan consumer:consumers) {
                UnitPlan item=problem.isEmpty()?consumer:new UnitPlan(consumer.id,limitAt>=0?limitAt:result==null?consumer.offset:result.offset,
                        problem,Collections.emptyList(),result==null?"":result.subject,result==null?"":result.valueFlow);
                if (result!=null) item=item.withFeatures(result.features,result.sqlShapes)
                        .withPathCounts(result);
                output.add(shared?item.coupled(key):item);
            }
        }
    }

    // Only a private constant has a closed lexical consumer set. Count every
    // reference in the owning type, including non-SQL uses and nested classes.
    private Map<VariableDeclarator,Integer> privateConstants(Map<Expression,VariableDeclarator> consumers,List<MethodCallExpr> calls) {
        Map<VariableDeclarator,Integer> totals=new IdentityHashMap<>();
        Map<TypeDeclaration<?>,Map<String,VariableDeclarator>> candidates=new IdentityHashMap<>();
        Map<String,Set<String>> reflected=new HashMap<>();
        for (List<TypeDeclaration<?>> types:declaredTypes.values()) {
            if (types.size()!=1) continue;
            TypeDeclaration<?> type=types.get(0);
            if (!type.isClassOrInterfaceDeclaration() || type.asClassOrInterfaceDeclaration().isInterface() ||
                    !(type.getParentNode().orElse(null) instanceof CompilationUnit)) continue;
            for (VariableDeclarator variable:fieldsOf(type).values()) {
                if (variable==null || !variable.getInitializer().isPresent()) continue;
                Node parent=variable.getParentNode().orElse(null);
                if (!(parent instanceof FieldDeclaration)) continue;
                FieldDeclaration field=(FieldDeclaration)parent;
                if (!field.isPrivate() || !field.isStatic() || !field.isFinal() || !field.getAnnotations().isEmpty() ||
                        !stringDeclaration(variable)) continue;
                candidates.computeIfAbsent(type,k->new HashMap<>()).put(variable.getNameAsString(),variable);
            }
        }
        if (candidates.isEmpty()) return totals;
        for (MethodCallExpr call:calls) indexMemberLookup(call,call.getNameAsString(),reflected,true);
        for (Map.Entry<TypeDeclaration<?>,Map<String,VariableDeclarator>> entry:candidates.entrySet()) {
            TypeDeclaration<?> owner=entry.getKey();
            String className=JavaDto.qualifiedName(owner);
            entry.getValue().keySet().removeIf(name->reflectedMember(reflected,className,name));
            if (entry.getValue().isEmpty()) continue;
            owner.walk(node->{
                if (!(node instanceof NameExpr || node instanceof FieldAccessExpr)) return;
                Expression use=(Expression)node;
                String name=use.isNameExpr()?use.asNameExpr().getNameAsString():use.asFieldAccessExpr().getNameAsString();
                VariableDeclarator field=entry.getValue().get(name);
                if (field==null) return;
                totals.merge(field,1,Integer::sum);
                Node parent=valueOwner(use);
                if (!(parent instanceof MethodCallExpr || parent instanceof VariableDeclarator)) return;
                MethodDeclaration method=ancestor(use,MethodDeclaration.class).orElse(null);
                if (method==null || method.getParentNode().orElse(null)!=owner) return;
                for (Node current=parent;current!=method;current=current.getParentNode().orElse(null)) {
                    if (current==null || current instanceof ObjectCreationExpr || current instanceof TypeDeclaration) return;
                }
                MethodScope scope=scopes.computeIfAbsent(method,MethodScope::new);
                String qualifier=owner.getNameAsString();
                if (use.isFieldAccessExpr()) {
                    Expression receiver=use.asFieldAccessExpr().getScope();
                    if (!receiver.isNameExpr() || !qualifier.equals(receiver.asNameExpr().getNameAsString()) ||
                            fieldsOf(owner).containsKey(qualifier) || localTypeNames.contains(qualifier)) return;
                } else qualifier=name;
                if (scope.variables.containsKey(qualifier) || scope.parameters.containsKey(qualifier)) return;
                int additional=constantConsumers(field,use,method,scope,consumers);
                if (additional>0) totals.merge(field,additional,Integer::sum);
            });
        }
        return totals;
    }

    private void localConstants(MethodDeclaration method,Map<Expression,VariableDeclarator> consumers,
                                Map<VariableDeclarator,Integer> totals) {
        MethodScope scope=scopes.computeIfAbsent(method,MethodScope::new);
        for (String name:scope.aliasSources) {
            List<VariableDeclarator> definitions=scope.variables.getOrDefault(name,Collections.emptyList());
            if (definitions.size()!=1 || scope.parameters.containsKey(name)) continue;
            VariableDeclarator definition=definitions.get(0);
            Node declaration=definition.getParentNode().orElse(null);
            Expression initial=innerGroup(definition.getInitializer().orElse(null));
            if (!(declaration instanceof VariableDeclarationExpr) || !((VariableDeclarationExpr)declaration).isFinal() ||
                    initial==null || initial.isNameExpr() || initial.isFieldAccessExpr() ||
                    !definition.getType().isVarType() && !stringDeclaration(definition) ||
                    ancestor(definition,MethodDeclaration.class).orElse(null)!=method) continue;
            List<NameExpr> reads=scope.uses.getOrDefault(name,Collections.emptyList());
            int count=reads.size();
            for (NameExpr use:reads) {
                if (!visibleAliasUse(definition,use,method)) continue;
                count+=constantConsumers(definition,use,method,scope,consumers);
            }
            totals.put(definition,count);
        }
    }

    private boolean visibleAliasUse(VariableDeclarator alias,NameExpr use,MethodDeclaration method) {
        if (!visibleLocal(alias,use,method)) return false;
        for (Node outer=use;outer!=method;outer=outer.getParentNode().orElse(null))
            if (outer==null || outer instanceof TypeDeclaration || outer instanceof ObjectCreationExpr ||
                    outer instanceof LambdaExpr || outer instanceof MethodDeclaration) return false;
        return true;
    }

    // A final local alias transfers its single initializer reference to
    // every actual use. Non-query and unresolved uses keep their vote, so
    // the shared source cannot be edited by a subset of its consumers.
    private int constantConsumers(VariableDeclarator field,Expression first,MethodDeclaration method,
                                  MethodScope scope,Map<Expression,VariableDeclarator> consumers) {
        Deque<Expression> pending=new ArrayDeque<>();
        pending.add(first);
        Set<VariableDeclarator> expanded=null;
        int extra=0,visited=0;
        while (!pending.isEmpty()) {
            if ((++visited&255)==0) SqlEngine.checkAnalysisCancellation();
            Expression use=pending.removeFirst();
            Node parent=valueOwner(use);
            if (parent instanceof MethodCallExpr) {
                MethodCallExpr call=(MethodCallExpr)parent;
                if (!call.getArguments().isEmpty() && innerGroup(call.getArgument(0))==use) consumers.put(use,field);
                continue;
            }
            if (!(parent instanceof VariableDeclarator)) continue;
            VariableDeclarator alias=(VariableDeclarator)parent;
            Node declaration=alias.getParentNode().orElse(null);
            if (!(declaration instanceof VariableDeclarationExpr) || !((VariableDeclarationExpr)declaration).isFinal() ||
                    innerGroup(alias.getInitializer().orElse(null))!=use || !alias.getType().isVarType() && !stringDeclaration(alias))
                continue;
            String name=alias.getNameAsString();
            List<NameExpr> reads=scope.uses.getOrDefault(name,Collections.emptyList());
            if (reads.isEmpty() || scope.parameters.containsKey(name) ||
                    scope.variables.getOrDefault(name,Collections.emptyList()).size()!=1) continue;
            if (expanded==null) expanded=Collections.newSetFromMap(new IdentityHashMap<>());
            if (!expanded.add(alias)) continue;
            extra+=reads.size()-1;
            for (NameExpr read:reads) if (visibleAliasUse(alias,read,method)) pending.addLast(read);
        }
        return extra;
    }

    private boolean stringDeclaration(VariableDeclarator definition) {
        String type=definition.getTypeAsString();
        return resolvedType(type).equals("java.lang.String") ||
                type.equals("String") && implicitDtoJavaLang(type) && !shadowedTypes.contains(type);
    }

    private SharedLiteral sharedLiteral(NameExpr use,Map<VariableDeclarator,SharedLiteral> shared) {
        MethodDeclaration method=ancestor(use,MethodDeclaration.class).orElse(null);
        BlockStmt block=ancestor(use,BlockStmt.class).orElse(null);
        if (method==null || block==null) return null;
        MethodScope scope=scopes.computeIfAbsent(method,MethodScope::new);
        String name=use.getNameAsString();
        List<NameExpr> uses=scope.uses.getOrDefault(name,Collections.emptyList());
        List<VariableDeclarator> variables=scope.variables.getOrDefault(name,Collections.emptyList());
        if (uses.size()<2 || variables.size()!=1 || scope.parameters.containsKey(name)) return null;
        VariableDeclarator definition=variables.get(0);
        if (!stringDeclaration(definition)) return null;
        Statement statement=ancestor(definition,Statement.class).orElse(null);
        if (!(statement instanceof ExpressionStmt) || statement.getParentNode().orElse(null)!=block ||
                start(definition)>=start(use) || !definition.getInitializer().isPresent()) return null;
        return sharedDefinition(definition,uses.size(),shared);
    }

    private SharedLiteral sharedDefinition(VariableDeclarator definition,int useCount,Map<VariableDeclarator,SharedLiteral> shared) {
        if (shared.containsKey(definition)) return shared.get(definition);
        List<LiteralStringValueExpr> leaves=new ArrayList<>();
        Expression initializer=definition.getInitializer().get();
        Expression choice=null;
        if (!strings(initializer,leaves)) {
            leaves.clear();
            if (!strings(initializer,leaves,true)) return null;
            choice=initializer;
        }
        SharedLiteral group=new SharedLiteral(leaves,choice,useCount,start(definition));
        shared.put(definition,group);
        return group;
    }

    private Optional<Expression> localInitializer(NameExpr use) {
        return localInitializer(use,false);
    }

    private Optional<Expression> localInitializer(NameExpr use,boolean reusableReceiver) {
        Optional<MethodDeclaration> enclosing=ancestor(use,MethodDeclaration.class);
        Optional<BlockStmt> scope=ancestor(use,BlockStmt.class);
        if (!enclosing.isPresent() || !scope.isPresent()) return Optional.empty();
        String name=use.getNameAsString();
        MethodDeclaration method=enclosing.get();
        MethodScope index=scopes.computeIfAbsent(method,MethodScope::new);
        List<VariableDeclarator> definitions=index.variables.getOrDefault(name,Collections.emptyList());
        if (definitions.size()!=1 || (reusableReceiver?index.usesOtherThanReceiver.contains(name):
                index.uses.getOrDefault(name,Collections.emptyList()).size()!=1))
            return Optional.empty();
        VariableDeclarator definition=definitions.get(0);
        Statement statement=ancestor(definition,Statement.class).orElse(null);
        if (!(statement instanceof ExpressionStmt) || statement.getParentNode().orElse(null)!=scope.get() ||
                start(definition)>=start(use)) return Optional.empty();
        return definition.getInitializer();
    }

    // SqlSession 3.5.19 and SqlMapExecutor 2.3.4.726. Position two is a
    // parameter only for the listed arities. Map keys, handlers and page
    // bounds are never bind evidence. Unknown overloads still retain the ID.
    private enum MapperCall {
        selectOne("mybatis",2), selectList("mybatis",2,3), selectCursor("mybatis",2,3),
        selectMap("mybatis",3,4), select("mybatis",3,4),
        queryForObject("ibatis",2,3), queryForList("ibatis",2,4), queryForMap("ibatis",3,4),
        queryForPaginatedList("ibatis",3), queryWithRowHandler("ibatis",3),
        insert("",2), update("",2), delete("",2);

        static final Map<String,MapperCall> METHODS=new HashMap<>();
        static { for (MapperCall method:values()) METHODS.put(method.name(),method); }
        private final String family;
        private final int arities;
        MapperCall(String family,int... counts) {
            this.family=family;
            int mask=0;
            for (int count:counts) mask|=1<<count;
            this.arities=mask;
        }
        boolean hasParameter(int count) {
            return count>=2 && count<Integer.SIZE && (arities & (1<<count))!=0;
        }
        String framework(String receiver) {
            if ("org.apache.ibatis.session.SqlSession".equals(receiver))
                return "ibatis".equals(family)?"":"mybatis";
            if ("com.ibatis.sqlmap.client.SqlMapClient".equals(receiver) ||
                    "com.ibatis.sqlmap.client.SqlMapSession".equals(receiver) ||
                    "com.ibatis.sqlmap.client.SqlMapExecutor".equals(receiver))
                return "mybatis".equals(family)?"":"ibatis";
            return "";
        }
    }

    private void mapperInputs(MethodCallExpr call,String framework,String owner,java.util.function.Consumer<MapperSymbol> sink) {
        Expression input=initializerOf(call.getArgument(1));
        if (!(input instanceof ObjectCreationExpr)) {
            if (input instanceof MethodCallExpr) immutableMap(input.asMethodCallExpr(),framework,owner,sink);
            else localInputs(call,framework,owner,sink);
            return;
        }
        constructorInputs(input.asObjectCreationExpr(),framework,owner,sink);
    }

    private void constructorInputs(ObjectCreationExpr created,String framework,String owner,java.util.function.Consumer<MapperSymbol> sink) {
        constructorInputs(created,framework,owner,sink,0);
    }

    private void constructorInputs(ObjectCreationExpr created,String framework,String owner,
                                   java.util.function.Consumer<MapperSymbol> sink,int depth) {
        int arity=created.getArguments().size();
        if (arity<1 || arity>32 || created.getAnonymousClassBody().isPresent() || created.getScope().isPresent()) return;
        String type=dtoType(created);
        if (type.isEmpty()) return;
        String signature=signature(created);
        for (int i=0;i<arity;i++) {
            Expression written=created.getArgument(i),origin=initializerOf(written);
            // Follow syntax children only. A reused local can be mutated between
            // construction and capture and is not an independent constructor edge.
            if (written.isObjectCreationExpr() && depth<MapperSymbol.NESTED_DEPTH &&
                    dtoValueType(written.asObjectCreationExpr().getTypeAsString())==MapperSymbol.ValueType.UNKNOWN) {
                int ordinal=i;
                constructorInputs(written.asObjectCreationExpr(),framework,owner,child->sink.accept(
                        MapperSymbol.nestedArgument(framework,type,owner,ordinal,signature,arity,child)),depth+1);
                continue;
            }
            MapperSymbol.Input evidence=producer(written,origin,true);
            if (evidence==null) evidence=new MapperSymbol.Input("JAVA_DECLARED_TYPE",MapperSymbol.ValueType.UNKNOWN);
            else if (origin!=written) evidence=new MapperSymbol.Input(evidence.description+" → LOCAL",evidence.year,evidence.type,evidence.capacity);
            sink.accept(MapperSymbol.dtoArgument(framework,type,owner,start(origin),i,signature,arity,evidence));
        }
    }

    private String dtoType(ObjectCreationExpr created) {
        return sourceType(created,created.getType().getNameWithScope());
    }

    private String sourceType(Node place,String spelling) {
        int dot=spelling.indexOf('.');
        String first=dot<0?spelling:spelling.substring(0,dot);
        if (localTypeNames.contains(first)) return "";
        for (Node parent=place.getParentNode().orElse(null);parent!=null;parent=parent.getParentNode().orElse(null)) {
            if (!(parent instanceof TypeDeclaration)) continue;
            String owner=JavaDto.qualifiedName((TypeDeclaration<?>)parent);
            if (!owner.isEmpty() && declaredTypes.containsKey(owner+"."+spelling)) return owner+"."+spelling;
        }
        String imported=importedTypes.get(first);
        if (imported!=null) return shadowedTypes.contains(first)?"":imported+(dot<0?"":spelling.substring(dot));
        String local=JavaDto.inPackage(unit,spelling);
        if (dot<0 || declaredTypes.containsKey(local)) return local;
        return resolvedType(spelling);
    }

    private List<String> directBases(TypeDeclaration<?> declaration) {
        List<com.github.javaparser.ast.type.ClassOrInterfaceType> edges=new ArrayList<>();
        if (declaration instanceof ClassOrInterfaceDeclaration) {
            ClassOrInterfaceDeclaration owner=(ClassOrInterfaceDeclaration)declaration;
            edges.addAll(owner.getExtendedTypes());
            edges.addAll(owner.getImplementedTypes());
        } else if (declaration instanceof RecordDeclaration) {
            edges.addAll(((RecordDeclaration)declaration).getImplementedTypes());
        } else return Collections.singletonList("");
        if (edges.isEmpty()) return Collections.emptyList();
        if (edges.size()>32) return Collections.singletonList("");
        List<String> bases=new ArrayList<>();
        for (com.github.javaparser.ast.type.ClassOrInterfaceType edge:edges) {
            if (edge.getTypeArguments().isPresent()) return Collections.singletonList("");
            String spelling=edge.getNameWithScope();
            if ("java.lang.Object".equals(spelling) ||
                    "Object".equals(spelling) && "java.lang.Object".equals(receiverType(spelling))) continue;
            bases.add(sourceType(declaration,spelling));
        }
        return Collections.unmodifiableList(bases);
    }

    private void mapperMethodSymbols(TypeDeclaration<?> declaration,String name,java.util.function.Consumer<MapperSymbol> symbols) {
        if (!(declaration instanceof ClassOrInterfaceDeclaration) ||
                !(declaration.getParentNode().orElse(null) instanceof CompilationUnit)) return;
        ClassOrInterfaceDeclaration owner=(ClassOrInterfaceDeclaration)declaration;
        if (!owner.isInterface() || !owner.getTypeParameters().isEmpty()) return;
        Set<String> variadic=new HashSet<>();
        for (MethodDeclaration method:owner.getMethods())
            if (method.getParameters().stream().anyMatch(Parameter::isVarArgs)) variadic.add(method.getNameAsString());
        if (owner.getExtendedTypes().size()>1) {
            if (!variadic.isEmpty() || owner.getExtendedTypes().size()>32 ||
                    owner.getExtendedTypes().stream().anyMatch(base->base.getTypeArguments().isPresent())) return;
            // The DTO index already owns the complete list of direct parents.
            // Never reduce a fork to its first interface.
            symbols.accept(MapperSymbol.mapperParent(name,"",start(owner)));
        } else if (!owner.getExtendedTypes().isEmpty()) {
            com.github.javaparser.ast.type.ClassOrInterfaceType base=owner.getExtendedTypes().get(0);
            if (base.getTypeArguments().isPresent() || !variadic.isEmpty()) return;
            String parent=sourceType(owner,base.getNameWithScope());
            if (parent.isEmpty()) return;
            symbols.accept(MapperSymbol.mapperParent(name,parent,start(owner)));
        } else symbols.accept(MapperSymbol.mapperParent(name,"",start(owner)));
        for (MethodDeclaration method:owner.getMethods()) {
            if (method.isStatic() || method.isPrivate() || variadic.contains(method.getNameAsString())) continue;
            String statement=name+"."+method.getNameAsString();
            int count=method.getParameters().size(),at=start(method);
            if (method.isDefault() || method.getAnnotations().stream().anyMatch(a->
                    resolvedType(a.getNameAsString()).equals("org.apache.ibatis.annotations.Flush")))
                symbols.accept(MapperSymbol.mapperHelper(statement,at,signature(method),count));
            else if (!method.getBody().isPresent())
                symbols.accept(MapperSymbol.mapperMethod(statement,at,signature(method),count,mapperParameters(method)));
        }
    }

    private String declaredParamName(Parameter parameter) {
        String property=null;
        for (AnnotationExpr annotation:parameter.getAnnotations()) {
            if (!resolvedType(annotation.getNameAsString()).equals("org.apache.ibatis.annotations.Param")) continue;
            Expression value=annotationArgument(annotation,"value");
            if (property!=null || value==null || !value.isStringLiteralExpr()) return "";
            property=value.asStringLiteralExpr().asString();
        }
        return property;
    }

    private List<MapperSymbol.DtoProperty> mapperParameters(MethodDeclaration method) {
        int count=method.getParameters().size();
        if (count>32 || !method.getTypeParameters().isEmpty()) return Collections.emptyList();
        Map<String,MapperSymbol.DtoProperty> properties=new LinkedHashMap<>();
        Set<String> special=new HashSet<>();
        Set<String> implicitNames=new HashSet<>();
        for (int i=0;i<count;i++) {
            Parameter parameter=method.getParameter(i);
            if (parameter.isVarArgs()) return Collections.emptyList();
            if (parameter.getType().isClassOrInterfaceType()) {
                String resolved=resolvedType(parameter.getType().asClassOrInterfaceType().getNameWithScope());
                if (resolved.equals("org.apache.ibatis.session.RowBounds") ||
                        resolved.equals("org.apache.ibatis.session.ResultHandler")) {
                    if (!special.add(resolved)) return Collections.emptyList();
                    continue;
                }
            }
            String type=parameter.getTypeAsString();
            MapperSymbol.ValueType valueType=dtoValueType(type);
            String dtoClass="";
            // An opaque primitive still occupies its MyBatis ordinal. Keep
            // neighbouring parameter names and aliases without inferring its JDBC type.
            if (valueType==MapperSymbol.ValueType.UNKNOWN && !parameter.getType().isPrimitiveType()) {
                if (!parameter.getType().isClassOrInterfaceType() ||
                        parameter.getType().asClassOrInterfaceType().getTypeArguments().isPresent()) return Collections.emptyList();
                dtoClass=sourceType(parameter,type);
                if (dtoClass.isEmpty()) return Collections.emptyList();
            }
            String property=declaredParamName(parameter);
            if (property==null && parameter.getAnnotations().isEmpty()) {
                // A compiler may omit parameter names. Never bind by a source
                // spelling that disappears without -parameters.
                implicitNames.add(parameter.getNameAsString());
                implicitNames.add("arg"+i);
                implicitNames.add(Integer.toString(properties.size()));
                property="@"+i;
            } else if (!MapperBindings.property(property) || property.indexOf('.')>=0) return Collections.emptyList();
            if (properties.containsKey(property)) return Collections.emptyList();
            properties.put(property,new MapperSymbol.DtoProperty(property,i,valueType,implicitDtoJavaLang(type),"",
                    signedJavaType(type),MapperSymbol.Transfer.COPY,dtoClass));
        }
        List<MapperSymbol.DtoProperty> aliases=new ArrayList<>();
        if (properties.size()==1 && !implicitNames.isEmpty()) {
            MapperSymbol.DtoProperty only=properties.values().iterator().next();
            aliases.add(only.named(only.dtoClass.isEmpty()?MapperSymbol.SINGLE_SCALAR:""));
            return aliases;
        }
        // Number bound arguments only. A colliding actual name can suppress
        // a generic alias even when it belongs to a different argument.
        int position=0;
        for (MapperSymbol.DtoProperty property:properties.values()) {
            if (!property.name.startsWith("@")) {
                if (implicitNames.contains(property.name)) return Collections.emptyList();
                aliases.add(property);
            }
            String generic="param"+(++position);
            if (!properties.containsKey(generic) && !implicitNames.contains(generic)) aliases.add(property.named(generic));
        }
        return aliases;
    }

    // Overload identity uses compile-time types, before boxing or producer evaluation.
    private String signature(CallableDeclaration<?> method) {
        if (!method.getTypeParameters().isEmpty() || method.getParameters().size()>32) return "";
        return parameterSignature(method.getParameters());
    }

    private String parameterSignature(List<Parameter> parameters) {
        StringJoiner types=new StringJoiner(",");
        for (Parameter parameter:parameters) {
            String type=signatureType(parameter,parameter.getType());
            if (type.isEmpty()) return "";
            types.add(type);
        }
        return types.toString();
    }

    private String signature(com.github.javaparser.ast.nodeTypes.NodeWithArguments<?> call) {
        if (call.getArguments().size()>32) return "";
        StringJoiner types=new StringJoiner(",");
        for (Expression argument:call.getArguments()) {
            String type=argumentType(argument);
            if (type.isEmpty()) return "";
            types.add(type);
        }
        return types.toString();
    }

    private String signatureType(Node place,com.github.javaparser.ast.type.Type declared) {
        String spelling=declared.asString();
        if (declared.isPrimitiveType()) return declared.asPrimitiveType().getType().asString();
        MapperSymbol.ValueType type=dtoValueType(spelling);
        if (type!=MapperSymbol.ValueType.UNKNOWN)
            return signedJavaType(spelling)!=null?spelling:type.name();
        // These supertypes describe dispatch only. They do not establish
        // the concrete JDBC value type passed by a particular invocation.
        String receiver=receiverType(spelling);
        if (MapperSymbol.InvocationType.primitiveOrWrapper(receiver) || "java.lang.Number".equals(receiver) || "java.lang.Object".equals(receiver) ||
                "java.lang.CharSequence".equals(receiver)) return receiver;
        // Keep nominal identity separate from JDBC value evidence. A DTO is
        // not a scalar, and guessing an import would select the wrong overload.
        if (!declared.isClassOrInterfaceType() || spelling.indexOf('<')>=0 || spelling.indexOf('@')>=0)
            return "";
        String name=sourceType(place,spelling);
        if (name.isEmpty()) return "";
        // Unqualified package siblings are candidates only. ReferenceIndex
        // requires a unique declaration across all input roots before dispatch.
        return "@"+name;
    }

    private String argumentType(Expression argument) {
        String type=new ArgumentTypeFlow().read(argument,0);
        return type==null?"":type;
    }

    // Overload selection uses the compile-time type. A later assignment to
    // a var local changes its value, never its inferred declaration type.
    private final class ArgumentTypeFlow extends ScalarFlow<String> {
        @Override String evaluate(Expression input,int depth) {
            Expression argument=innerGroup(input);
            if (argument.isSwitchExpr()) return agreedArms(argument,depth);
            if (argument.isConditionalExpr()) {
                ConditionalExpr branch=argument.asConditionalExpr();
                String a=read(branch.getThenExpr(),depth),b=read(branch.getElseExpr(),depth);
                if (a==null || b==null || a.isEmpty() || b.isEmpty()) return null;
                if (a.equals(b)) return a;
                if (MapperSymbol.ValueType.JAVA_NULL.name().equals(a)) return boxed(b);
                if (MapperSymbol.ValueType.JAVA_NULL.name().equals(b)) return boxed(a);
                String scalar=MapperSymbol.InvocationType.conditional(a,b);
                if (scalar!=null) return scalar;
                JDBCType promoted=conditionalIntegral(branch,unboxedIntegral(a),unboxedIntegral(b));
                if (promoted==null) return null;
                switch (promoted) {
                    case TINYINT: return "byte";
                    case SMALLINT: return "short";
                    case INTEGER: return "int";
                    case BIGINT: return "long";
                    default: return null;
                }
            }
            if (argument.isMethodCallExpr()) {
                MethodCallExpr call=argument.asMethodCallExpr();
                if (call.getScope().isPresent() && !call.getTypeArguments().isPresent() && byteProducer(call)) {
                    // Overload routing uses the declared receiver, independently of
                    // whether every possible byte length can later be proved.
                    Expression scope=call.getScope().get();
                    int count=call.getArguments().size();
                    String bytes=MapperSymbol.ValueType.BYTE_ARRAY.name();
                    switch (call.getNameAsString()) {
                        case "clone": return count==0 && bytes.equals(read(scope,depth))?bytes:null;
                        case "getBytes": return count<=1 && "STRING".equals(read(scope,depth))?bytes:null;
                        default:
                            int arity=call.getNameAsString().equals("copyOfRange")?3:2;
                            return count==arity && "java.util.Arrays".equals(staticType(scope)) &&
                                    bytes.equals(read(call.getArgument(0),depth))?bytes:null;
                    }
                }
                if (call.getScope().isPresent() && call.getNameAsString().equals("valueOf") &&
                        call.getArguments().size()==1 && !call.getTypeArguments().isPresent()) {
                    String owner=javaLangOwner(call.getScope().get());
                    switch (owner) {
                        case "java.lang.Boolean": case "java.lang.Character": case "java.lang.Float": case "java.lang.Double":
                            return owner;
                        case "java.lang.String": case "java.lang.Byte": case "java.lang.Short":
                        case "java.lang.Integer": case "java.lang.Long": case "java.math.BigDecimal":
                            return dtoValueType(owner).name();
                        default: break;
                    }
                }
            }
            if (argument.isNameExpr() || argument.isFieldAccessExpr()) {
                Node declaration=referenceDeclaration(argument,argument);
                if (declaration instanceof VariableDeclarator) {
                    VariableDeclarator local=(VariableDeclarator)declaration;
                    if (!local.getType().isVarType()) return signatureType(local,local.getType());
                    String inferred=read(local.getInitializer().orElse(null),depth);
                    return MapperSymbol.ValueType.JAVA_NULL.name().equals(inferred)?null:inferred;
                }
                if (declaration instanceof Parameter && !((Parameter)declaration).isVarArgs())
                    return signatureType(declaration,((Parameter)declaration).getType());
            }
            return directArgumentType(argument);
        }

        private String boxed(String type) {
            return MapperSymbol.InvocationType.box(type);
        }
    }

    private String directArgumentType(Expression argument) {
        if (argument.isBooleanLiteralExpr()) return "boolean";
        if (argument.isCharLiteralExpr()) return "char";
        if (argument.isDoubleLiteralExpr()) {
            String value=argument.asDoubleLiteralExpr().getValue();
            return value.endsWith("f") || value.endsWith("F")?"float":"double";
        }
        if (argument.isNullLiteralExpr()) return MapperSymbol.ValueType.JAVA_NULL.name();
        if (argument.isStringLiteralExpr() || argument.isTextBlockLiteralExpr()) return "STRING";
        if (argument.isArrayCreationExpr()) {
            ArrayCreationExpr array=argument.asArrayCreationExpr();
            return array.getLevels().size()==1 && "byte".equals(array.getElementType().asString())?
                    MapperSymbol.ValueType.BYTE_ARRAY.name():"";
        }
        if (argument.isIntegerLiteralExpr()) return "int";
        if (argument.isLongLiteralExpr()) return "long";
        if (argument.isUnaryExpr() || argument.isBinaryExpr()) {
            Integral value=integral(argument,0);
            if (value!=null) return value.type==JDBCType.BIGINT?"long":"int";
        }
        if (argument.isCastExpr()) return signatureType(argument,argument.asCastExpr().getType());
        if (argument.isMethodCallExpr() || argument.isFieldAccessExpr()) {
            BindContract civil=civilArgument(argument);
            if (civil!=null) return MapperSymbol.ValueType.setter(civil.jdbc).name();
        }
        if (argument.isObjectCreationExpr()) return signatureType(argument,argument.asObjectCreationExpr().getType());
        return "";
    }

    private boolean mapperProxyCall(MethodCallExpr call,java.util.function.Consumer<MapperSymbol> symbols) {
        Expression scope=call.getScope().orElse(null);
        if (scope==null) return false;
        Expression source=scope.isNameExpr()?localInitializer(scope.asNameExpr(),true).orElse(scope):scope;
        if (!source.isMethodCallExpr()) return false;
        MethodCallExpr creator=source.asMethodCallExpr();
        if (!creator.getNameAsString().equals("getMapper") || creator.getArguments().size()!=1 || !creator.getArgument(0).isClassExpr() ||
                !receiverType(creator).equals("org.apache.ibatis.session.SqlSession")) return false;
        com.github.javaparser.ast.type.Type mapperType=creator.getArgument(0).asClassExpr().getType();
        if (!mapperType.isClassOrInterfaceType()) return false;
        String type=sourceType(creator,mapperType.asClassOrInterfaceType().getNameWithScope());
        if (type.isEmpty()) return false;
        String method=call.getNameAsString();
        if (Arrays.asList("toString","equals","hashCode","getClass","wait","notify","notifyAll").contains(method)) return true;
        int at=start(call),arity=call.getArguments().size();
        String statement=type+"."+method,owner=method+"@"+at;
        String signature=signature(call);
        symbols.accept(MapperSymbol.mapperInvocation(statement,owner,at,signature,arity));
        if (arity<=32) for (int i=0;i<arity;i++) {
            Expression origin=initializerOf(call.getArgument(i));
            if (origin.isObjectCreationExpr() && dtoValueType(origin.asObjectCreationExpr().getTypeAsString())==MapperSymbol.ValueType.UNKNOWN) {
                int ordinal=i;
                constructorInputs(origin.asObjectCreationExpr(),"mybatis",owner,child->
                        symbols.accept(MapperSymbol.mapperDtoArgument(statement,owner,ordinal,signature,arity,child)));
                continue;
            }
            MapperSymbol.Input value=producer(call.getArgument(i),origin);
            if (value==null) value=new MapperSymbol.Input("JAVA_DECLARED_TYPE",MapperSymbol.ValueType.UNKNOWN);
            symbols.accept(MapperSymbol.mapperArgument(statement,owner,start(origin),i,signature,arity,value));
        }
        return true;
    }

    private String receiverType(String spelling) {
        if (spelling.indexOf('.')>=0) return resolvedType(spelling);
        if (spelling.equals("byte[]")) return spelling;
        return shadowedTypes.contains(spelling)?"":importedTypes.getOrDefault(spelling,"java.lang."+spelling);
    }

    private MapperSymbol.ValueType dtoValueType(String spelling) {
        switch (spelling) {
            case "byte": return MapperSymbol.ValueType.BYTE;
            case "short": return MapperSymbol.ValueType.SHORT;
            case "int": return MapperSymbol.ValueType.INTEGER;
            case "long": return MapperSymbol.ValueType.LONG;
            default: break;
        }
        switch (receiverType(spelling)) {
            case "java.lang.Byte": return MapperSymbol.ValueType.BYTE;
            case "java.math.BigDecimal": return MapperSymbol.ValueType.DECIMAL;
            case "java.lang.Short": return MapperSymbol.ValueType.SHORT;
            case "java.lang.Integer": return MapperSymbol.ValueType.INTEGER;
            case "java.lang.Long": return MapperSymbol.ValueType.LONG;
            case "java.lang.String": return MapperSymbol.ValueType.STRING;
            case "byte[]": return MapperSymbol.ValueType.BYTE_ARRAY;
            case "java.time.LocalDate": return MapperSymbol.ValueType.LOCAL_DATE;
            case "java.time.LocalTime": return MapperSymbol.ValueType.LOCAL_TIME;
            case "java.time.LocalDateTime": return MapperSymbol.ValueType.LOCAL_DATE_TIME;
            default: return MapperSymbol.ValueType.UNKNOWN;
        }
    }

    private boolean implicitDtoJavaLang(String spelling) {
        return spelling.indexOf('.')<0 && !spelling.endsWith("[]") && !importedTypes.containsKey(spelling) && signedJavaType(spelling)==null;
    }

    private enum Factory { SINGLETON, PAIRS, ENTRIES, EMPTY, VIEW, COPY }

    private Factory mapFactory(MethodCallExpr factory) {
        if (!factory.getScope().isPresent()) return null;
        String type=staticType(factory.getScope().get()),method=factory.getNameAsString();
        int count=factory.getArguments().size();
        if ("java.util.Collections".equals(type)) {
            if (method.equals("singletonMap") && count==2) return Factory.SINGLETON;
            if (method.equals("emptyMap") && count==0) return Factory.EMPTY;
            if (method.equals("unmodifiableMap") && count==1) return Factory.VIEW;
        } else if ("java.util.Map".equals(type)) {
            if (method.equals("copyOf") && count==1) return Factory.COPY;
            if (method.equals("of") && count<=20 && count%2==0) return Factory.PAIRS;
            if (method.equals("ofEntries") && count<=32) return Factory.ENTRIES;
        }
        return null;
    }

    private void immutableMap(MethodCallExpr factory,String framework,String owner,java.util.function.Consumer<MapperSymbol> sink) {
        Factory kind=mapFactory(factory);
        if (kind==null) return;
        sink.accept(new MapperSymbol(MapperSymbol.Kind.READ_ONLY_MAP,framework,"",owner,start(factory)));
        List<MapperSymbol> inputs=new ArrayList<>();
        if (collectMap(factory,kind,framework,owner,"",0,new int[]{256},inputs)) inputs.forEach(sink);
    }

    // Only peel wrappers with a known factory as their direct or stable local
    // source. A read-only view of an arbitrary mutable map supplies no values.
    private MapInputs mapEntries(MethodCallExpr factory,Factory kind,int[] remaining) {
        boolean copied=false;
        for (int level=0;kind==Factory.VIEW || kind==Factory.COPY;level++) {
            if (level>=16 || --remaining[0]<0) return null;
            copied|=kind==Factory.COPY;
            Expression source=initializerOf(factory.getArgument(0));
            if (!source.isMethodCallExpr()) return null;
            factory=source.asMethodCallExpr();
            kind=mapFactory(factory);
            if (kind==null) return null;
        }
        boolean singleton=kind==Factory.SINGLETON && !copied;
        boolean entries=kind==Factory.ENTRIES;
        int count=factory.getArguments().size();
        if ((remaining[0]-=count)<0) return null;
        Map<String,Expression> fields=new LinkedHashMap<>();
        for (int i=0;i<count;) {
            Expression key=factory.getArgument(i++),value;
            if (entries) {
                if (!key.isMethodCallExpr()) return null;
                MethodCallExpr pair=key.asMethodCallExpr();
                if (!pair.getNameAsString().equals("entry") || pair.getArguments().size()!=2 ||
                        !pair.getScope().isPresent() || !staticType(pair.getScope().get()).equals("java.util.Map")) return null;
                key=pair.getArgument(0);
                value=pair.getArgument(1);
            } else value=factory.getArgument(i++);
            String property=stableString(key);
            if (property==null || !singleton && value.isNullLiteralExpr() ||
                    fields.put(property,value)!=null) return null;
        }
        return new MapInputs(fields,singleton);
    }

    private static final class MapInputs {
        final Map<String,Expression> fields;
        final boolean permitsNull;
        MapInputs(Map<String,Expression> fields,boolean permitsNull) {
            this.fields=fields;
            this.permitsNull=permitsNull;
        }
    }

    private boolean collectMap(MethodCallExpr factory,Factory kind,String framework,String owner,String prefix,int depth,
                               int[] remaining,List<MapperSymbol> inputs) {
        if (depth>=16) return false;
        MapInputs map=mapEntries(factory,kind,remaining);
        if (map==null) return false;
        for (Map.Entry<String,Expression> field:map.fields.entrySet()) {
            String key=field.getKey();
            // A single key containing dots is never evidence for nested property access.
            if (key.indexOf('.')>=0 || !MapperBindings.property(key)) continue;
            String path=prefix+key;
            if (path.length()>512) return false;
            Expression child=field.getValue();
            Expression source=initializerOf(child);
            if (source.isMethodCallExpr()) {
                MethodCallExpr nested=source.asMethodCallExpr();
                Factory nestedKind=mapFactory(nested);
                if (nestedKind!=null) {
                    inputs.add(new MapperSymbol(MapperSymbol.Kind.READ_ONLY_MAP,framework,path,owner,start(nested)));
                    if (!collectMap(nested,nestedKind,framework,owner,path+".",depth+1,remaining,inputs)) return false;
                    continue;
                }
            }
            MapperSymbol symbol=mapInput(framework,owner,path,child,"MAP_FACTORY");
            if (symbol==null) continue;
            // Map.of and Map.entry reject null before the framework sees any property.
            if (!map.permitsNull && (symbol.valueType==MapperSymbol.ValueType.JAVA_NULL ||
                    symbol.capacity!=null && symbol.capacity.allowsNull())) return false;
            inputs.add(symbol);
        }
        return true;
    }

    private MapperSymbol mapInput(String framework,String owner,String key,Expression value,String operation) {
        Expression origin=initializerOf(value);
        MapperSymbol.Input flow=producer(value,origin);
        return flow==null?null:MapperSymbol.callInput(framework,owner,start(origin),key,
                flow.description+(origin==value?"":" → LOCAL")+" → "+operation,flow);
    }

    /** Follow a newly allocated object to one consumer. Unproved mutations invalidate reaching definitions. */
    private void localInputs(MethodCallExpr call,String framework,String owner,java.util.function.Consumer<MapperSymbol> sink) {
        Expression argument=call.getArgument(1);
        if (!argument.isNameExpr()) return;
        BlockStmt block=ancestor(call,BlockStmt.class).orElse(null);
        MethodDeclaration method=ancestor(call,MethodDeclaration.class).orElse(null);
        if (block==null || method==null) return;
        MethodScope index=scopes.computeIfAbsent(method,MethodScope::new);
        String variable=argument.asNameExpr().getNameAsString();
        List<VariableDeclarator> declarations=index.variables.getOrDefault(variable,Collections.emptyList());
        if (declarations.size()!=1) return;
        VariableDeclarator declaration=declarations.get(0);
        Statement declared=ancestor(declaration,Statement.class).orElse(null);
        Expression initializer=declaration.getInitializer().orElse(null);
        if (initializer instanceof MethodCallExpr && !index.parameters.containsKey(variable) && !index.writes.containsKey(variable) &&
                scalarOrigins(argument.asNameExpr(),declaration,index).size()==1) {
            immutableMap(initializer.asMethodCallExpr(),framework,owner,sink);
            return;
        }
        if (!(declared instanceof ExpressionStmt) || declared.getParentNode().orElse(null)!=block ||
                !(initializer instanceof ObjectCreationExpr) || start(declaration)>=start(call)) return;
        ObjectCreationExpr map=initializer.asObjectCreationExpr();
        if (map.getAnonymousClassBody().isPresent() || map.getScope().isPresent() || !map.getArguments().isEmpty() ||
                index.parameters.containsKey(variable)) return;
        boolean mutableMap=mutableParameterMap(map);
        String bean=mutableMap?"":dtoType(map);
        if (!mutableMap && (bean.isEmpty() || !declaration.getType().isVarType() &&
                !bean.equals(sourceType(declaration,declaration.getTypeAsString())))) return;
        Map<String,MapperSymbol> reaching=new LinkedHashMap<>();
        Map<String,Expression> entries=new LinkedHashMap<>();
        List<NameExpr> uses=index.uses.getOrDefault(variable,Collections.emptyList());
        int end=start(call);
        for (NameExpr use:uses) {
            if (start(use)>=end) break;
            Node parent=use.getParentNode().orElse(null);
            if (!(parent instanceof MethodCallExpr)) return;
            MethodCallExpr put=(MethodCallExpr)parent;
            Node stmt=put.getParentNode().orElse(null);
            if (!(stmt instanceof ExpressionStmt) || stmt.getParentNode().orElse(null)!=block ||
                    put.getScope().orElse(null)!=use || start(use)<=start(declaration)) return;
            if (!mutableMap) {
                String setter=put.getNameAsString();
                if (!setter.startsWith("set") || put.getArguments().size()!=1 || reaching.size()>=64) return;
                Expression value=put.getArgument(0),origin=initializerOf(value);
                MapperSymbol.Input evidence=producer(value,origin,true);
                if (evidence==null) reaching.remove(setter);
                else reaching.put(setter,MapperSymbol.dtoSetter(framework,bean,owner,start(origin),setter,evidence));
                continue;
            }
            if (!put.getNameAsString().equals("put") || put.getArguments().size()!=2) return;
            String key=stableString(put.getArgument(0));
            if (key==null) { entries.clear(); continue; }
            if (key.indexOf('.')<0) entries.put(key,put.getArgument(1));
        }
        reaching.values().forEach(sink);
        // Resolve only the final write for each key. An immutable child
        // restricts writes to its own properties, not to its mutable parent.
        int[] remaining={256};
        for (Map.Entry<String,Expression> entry:entries.entrySet()) {
            String key=entry.getKey();
            Expression value=entry.getValue(),origin=initializerOf(value);
            if (origin instanceof MethodCallExpr && MapperBindings.property(key)) {
                MethodCallExpr factory=origin.asMethodCallExpr();
                Factory kind=mapFactory(factory);
                if (kind!=null) {
                    sink.accept(new MapperSymbol(MapperSymbol.Kind.READ_ONLY_MAP,framework,key,owner,start(factory)));
                    List<MapperSymbol> fields=new ArrayList<>();
                    if (collectMap(factory,kind,framework,owner,key+".",1,remaining,fields)) fields.forEach(sink);
                    continue;
                }
            }
            MapperSymbol field=mapInput(framework,owner,key,value,"MAP_PUT");
            if (field!=null) sink.accept(field);
        }
    }

    // A scalar may be read many times. Its defining statement must dominate the consumer.
    private List<Expression> scalarOrigins(NameExpr use,VariableDeclarator local,MethodScope scope) {
        List<VariableDeclarator> declarations=scope.variables.get(use.getNameAsString());
        if (declarations==null || declarations.size()!=1 || declarations.get(0)!=local) return Collections.emptyList();
        List<Expression> known=scope.reachingValues.get(use);
        if (known!=null) return known;
        List<Expression> found=reachingDefinitions(use,local,scope);
        List<Expression> result=found.isEmpty()?Collections.emptyList():Collections.unmodifiableList(found);
        // Cache only syntax evidence. Type handlers, parameter slots and call
        // sites derive their own contracts from these immutable definitions.
        if (scope.reachingValues.size()<4096) scope.reachingValues.put(use,result);
        return result;
    }

    private List<Expression> reachingDefinitions(NameExpr use,VariableDeclarator local,MethodScope scope) {
        Statement declaration=ancestor(local,Statement.class).orElse(null);
        BlockStmt block=ancestor(use,BlockStmt.class).orElse(null);
        if (block==null || !(declaration instanceof ExpressionStmt) || start(local)>=start(use))
            return Collections.emptyList();
        List<NameExpr> writes=scope.writes.getOrDefault(use.getNameAsString(),Collections.emptyList());
        Node ownerBlock=declaration.getParentNode().orElse(null);
        if (!(ownerBlock instanceof BlockStmt) || writes.size()>256) return Collections.emptyList();
        if (writes.isEmpty()) {
            if (!local.getInitializer().isPresent()) return Collections.emptyList();
            if (ownerBlock!=block && !before(declaration,use)) return Collections.emptyList();
            Node enclosing=block;
            for (int depth=0;depth<64 && enclosing!=null;depth++) {
                if (enclosing==ownerBlock) return Collections.singletonList(local.getInitializer().get());
                if (enclosing instanceof LambdaExpr || enclosing instanceof BodyDeclaration ||
                        enclosing instanceof ObjectCreationExpr) break;
                enclosing=enclosing.getParentNode().orElse(null);
            }
            return Collections.emptyList();
        }
        List<Expression> values=new ArrayList<>();
        local.getInitializer().ifPresent(values::add);
        // Lift a nested read only through synchronous, single-entry branches.
        // Any write inside the enclosing branch is rejected by the ordering
        // checks below. Never lift across a loop, callback, try or finally.
        Statement owner=ancestor(use,Statement.class).orElse(null);
        if (!(owner instanceof ExpressionStmt || owner instanceof ReturnStmt)) return Collections.emptyList();
        for (int depth=0;owner.getParentNode().orElse(null)!=ownerBlock;depth++) {
            Node parent=owner.getParentNode().orElse(null);
            if (parent instanceof SwitchEntry) parent=parent.getParentNode().orElse(null);
            if (depth>=64 || !(parent instanceof IfStmt || parent instanceof BlockStmt || parent instanceof SwitchStmt))
                return Collections.emptyList();
            owner=(Statement)parent;
        }
        block=(BlockStmt)ownerBlock;
        if (!before(declaration,owner)) return Collections.emptyList();
        for (int i=0;i<writes.size();i++) {
            NameExpr write=writes.get(i);
            if (before(owner,write)) break;
            Node parent=write.getParentNode().orElse(null);
            if (!(parent instanceof AssignExpr)) return Collections.emptyList();
            AssignExpr assignment=(AssignExpr)parent;
            Node statement=assignment.getParentNode().orElse(null);
            if (assignment.getOperator()!=AssignExpr.Operator.ASSIGN || !(statement instanceof ExpressionStmt) ||
                    !before(declaration,statement)) return Collections.emptyList();
            if (statement==owner && (assignment.getValue()==use || assignment.getValue().isAncestorOf(use))) continue;
            if (statement.getParentNode().orElse(null)==block && before(statement,owner)) {
                // A call that overwrites an existing reference also needs its exceptional assignment paths.
                if (!values.isEmpty() && assignment.getValue().findFirst(MethodCallExpr.class).isPresent())
                    return Collections.emptyList();
                values.clear();
                values.add(assignment.getValue());
                continue;
            }
            Statement root=assignmentRoot(statement,block);
            if (root==null || !before(root,owner)) return Collections.emptyList();
            AssignmentBranches branches=new AssignmentBranches(writes,i);
            if (!branches.collect(root,0) || branches.next<=i ||
                    branches.next<writes.size() && root.isAncestorOf(writes.get(branches.next)))
                return Collections.emptyList();
            if (branches.inherits) {
                if (values.isEmpty()) return Collections.emptyList();
            } else values.clear();
            if (values.size()+branches.origins.size()>32) return Collections.emptyList();
            values.addAll(branches.origins);
            i=branches.next-1;
        }
        return values;
    }

    private static Statement assignmentRoot(Node statement,BlockStmt block) {
        if (block==null) return null;
        Node root=statement;
        for (int level=0;level<64 && root.getParentNode().orElse(null)!=block;level++) {
            root=root.getParentNode().orElse(null);
            if (!(root instanceof IfStmt || root instanceof BlockStmt || root instanceof SwitchEntry ||
                    root instanceof SwitchStmt || root instanceof CatchClause || root instanceof TryStmt)) return null;
        }
        return root.getParentNode().orElse(null)==block &&
                (root instanceof IfStmt || root instanceof SwitchStmt || root instanceof TryStmt)?(Statement)root:null;
    }

    /** Enumerate only definitions reaching the continuation. Each assignment
     * must consume the exact indexed target, including in nested else-if arms. */
    private static final class AssignmentBranches {
        final List<NameExpr> writes;
        final List<Expression> origins=new ArrayList<>();
        int next,remaining=256;
        boolean inherits;

        AssignmentBranches(List<NameExpr> writes,int next) {
            this.writes=writes;
            this.next=next;
        }

        boolean collect(Statement statement,int depth) {
            if (depth>=32 || --remaining<0) return false;
            if (statement==null || statement.isEmptyStmt()) {
                inherits=true;
                return true;
            }
            if (statement.isBlockStmt()) {
                List<Statement> body=statement.asBlockStmt().getStatements();
                return body.size()<=1 && collect(body.isEmpty()?null:body.get(0),depth+1);
            }
            if (statement.isIfStmt()) {
                IfStmt branch=statement.asIfStmt();
                return collect(branch.getThenStmt(),depth+1) && collect(branch.getElseStmt().orElse(null),depth+1);
            }
            if (statement.isTryStmt()) {
                TryStmt guarded=statement.asTryStmt();
                // A single assignment publishes only after its RHS completes.
                // A handler that does not assign inherits the incoming value.
                // Resource close and finally can act after publication and
                // require a different join than these mutually exclusive exits.
                if (!guarded.getResources().isEmpty() || guarded.getFinallyBlock().isPresent() ||
                        guarded.getCatchClauses().isEmpty() || !collect(guarded.getTryBlock(),depth+1)) return false;
                for (CatchClause handler:guarded.getCatchClauses())
                    if (!collect(handler.getBody(),depth+1)) return false;
                return true;
            }
            if (statement.isSwitchStmt()) return alternatives(statement.asSwitchStmt(),depth+1);
            if (statement.isReturnStmt() || statement.isThrowStmt()) return true;
            if (!statement.isExpressionStmt() || next>=writes.size() || origins.size()>=32) return false;
            Expression expression=statement.asExpressionStmt().getExpression();
            if (!expression.isAssignExpr()) return false;
            AssignExpr assignment=expression.asAssignExpr();
            if (assignment.getOperator()!=AssignExpr.Operator.ASSIGN || assignment.getTarget()!=writes.get(next))
                return false;
            next++;
            origins.add(assignment.getValue());
            return true;
        }

        private boolean alternatives(SwitchStmt choice,int depth) {
            List<SwitchEntry> entries=choice.getEntries();
            if (entries.isEmpty() || entries.size()>remaining) return false;
            boolean fallback=false;
            boolean classic=entries.get(0).getType()==SwitchEntry.Type.STATEMENT_GROUP;
            for (int i=0;i<entries.size();i++) {
                SwitchEntry entry=entries.get(i);
                if (--remaining<0 || classic!=(entry.getType()==SwitchEntry.Type.STATEMENT_GROUP)) return false;
                if (entry.isDefault() || entry.getLabels().isEmpty()) {
                    if (fallback) return false;
                    fallback=true;
                }
                List<Statement> body=entry.getStatements();
                if (classic && body.size()==1 && body.get(0).isBlockStmt())
                    body=body.get(0).asBlockStmt().getStatements();
                int size=body.size();
                if (classic && entry.getStatements().isEmpty() && i+1<entries.size()) continue; // shared labels
                if (classic && size>0) {
                    Statement last=body.get(size-1);
                    if (last.isBreakStmt() && !last.asBreakStmt().getLabel().isPresent()) size--;
                    else if (i+1<entries.size() && !last.isReturnStmt() && !last.isThrowStmt())
                        return false; // executable fall-through is not a separate branch
                }
                if (size>1 || !collect(size==0?null:body.get(0),depth)) return false;
            }
            if (!fallback) inherits=true;
            return true;
        }
    }

    private static boolean before(Node statement,Node use) {
        return statement.getEnd().isPresent() && use.getBegin().isPresent() &&
                statement.getEnd().get().isBefore(use.getBegin().get());
    }

    private Expression initializerOf(Expression expr) {
        return expr.isNameExpr()?localInitializer(expr.asNameExpr()).orElse(expr):expr;
    }

    private MapperSymbol.Input producer(Expression written,Expression expr) {
        return producer(written,expr,false);
    }

    private final class NullFlow extends ScalarFlow<MapperSymbol.ValueType> {
        @Override MapperSymbol.ValueType evaluate(Expression value,int depth) {
            if (value.isNullLiteralExpr()) return MapperSymbol.ValueType.JAVA_NULL;
            if (value.isEnclosedExpr()) return read(value.asEnclosedExpr().getInner(),depth);
            if (value.isNameExpr()) {
                NameExpr use=value.asNameExpr();
                MethodDeclaration method=ancestor(use,MethodDeclaration.class).orElse(null);
                if (method==null) return null;
                MethodScope scope=scopes.computeIfAbsent(method,MethodScope::new);
                String name=use.getNameAsString();
                List<VariableDeclarator> locals=scope.variables.getOrDefault(name,Collections.emptyList());
                if (locals.size()!=1 || scope.parameters.containsKey(name)) return null;
                VariableDeclarator local=locals.get(0);
                if (local.getType().isPrimitiveType()) return null;
                MapperSymbol.ValueType declared=dtoValueType(local.getTypeAsString());
                if (declared==MapperSymbol.ValueType.UNKNOWN && !local.getType().isVarType()) return null;
                List<Expression> origins=scalarOrigins(use,local,scope);
                if (origins.isEmpty()) return null;
                MapperSymbol.ValueType common=declared;
                for (Expression origin:origins) {
                    MapperSymbol.ValueType type=read(origin,depth);
                    if (type==null) return null;
                    if (type==MapperSymbol.ValueType.JAVA_NULL) continue;
                    if (common!=MapperSymbol.ValueType.UNKNOWN && common!=type) return null;
                    common=type;
                }
                return common==MapperSymbol.ValueType.UNKNOWN?null:common;
            }
            if (value.isCastExpr()) {
                CastExpr cast=value.asCastExpr();
                if (cast.getType().isPrimitiveType() || read(cast.getExpression(),depth)==null) return null;
                MapperSymbol.ValueType declared=dtoValueType(cast.getTypeAsString());
                return declared==MapperSymbol.ValueType.UNKNOWN?null:declared;
            }
            if (value.isSwitchExpr()) return agreedArms(value,depth);
            if (!value.isConditionalExpr()) return null;
            ConditionalExpr choice=value.asConditionalExpr();
            MapperSymbol.ValueType a=read(choice.getThenExpr(),depth),b=read(choice.getElseExpr(),depth);
            if (a==null || b==null) return null;
            if (a==MapperSymbol.ValueType.JAVA_NULL) return b;
            return b==MapperSymbol.ValueType.JAVA_NULL || a==b?a:null;
        }
    }

    private MapperSymbol.Input producer(Expression written,Expression expr,boolean dto) {
        // Only a declared reference type can specialize a null-only path.
        // In particular the order of the binary/date/time probes is irrelevant.
        if (written.isNullLiteralExpr() || choiceValue(written) || written.isEnclosedExpr() || written.isCastExpr() ||
                written.isNameExpr() && (expr==written || expr.isNullLiteralExpr() || choiceValue(expr) ||
                        expr.isEnclosedExpr() || expr.isCastExpr() || expr.isNameExpr())) {
            MapperSymbol.ValueType type=new NullFlow().read(written,0);
            if (type!=null) return new MapperSymbol.Input("JAVA_NULL",
                    io.utililabs.jsm.sql.TemporalFormat.YearBasis.UNKNOWN,type,type.typedNull());
        }
        if (expr.isArrayCreationExpr() || expr.isArrayInitializerExpr() || choiceValue(expr) ||
                expr.isNameExpr() || expr.isEnclosedExpr() || expr.isCastExpr() || written.isNameExpr() ||
                expr.isMethodCallExpr() && byteProducer(expr.asMethodCallExpr())) {
            BindContract binary=new ByteArrayFlow().read(written,0);
            if (binary!=null && (!binary.equals(BindContract.sqlNull(JDBCType.VARBINARY)) ||
                    MapperSymbol.ValueType.BYTE_ARRAY.name().equals(argumentType(written))))
                return new MapperSymbol.Input("JAVA_BYTE_ARRAY",io.utililabs.jsm.sql.TemporalFormat.YearBasis.UNKNOWN,
                        MapperSymbol.ValueType.BYTE_ARRAY,binary);
        }
        ProducerFlow flow=new ProducerFlow();
        MapperSymbol.Input number=flow.number(written,expr,0);
        if (number!=null) return number;
        if (written.isNameExpr() || choiceValue(written) || written.isEnclosedExpr() || written.isCastExpr()) {
            String declared=argumentType(written);
            JDBCType boxed=unboxedIntegral(declared);
            if (boxed!=null && signedJavaType(declared)==null) {
                BindContract reference=integralReference(written,boxed);
                return reference==null?null:new MapperSymbol.Input("JAVA_BOXED_INTEGER",
                        io.utililabs.jsm.sql.TemporalFormat.YearBasis.UNKNOWN,MapperSymbol.ValueType.setter(boxed),reference);
            }
        }
        BindContract decimal=decimalArgument(written,DecimalUse.MAPPER_CAPACITY);
        if (decimal!=null) return new MapperSymbol.Input("JAVA_BIG_DECIMAL",io.utililabs.jsm.sql.TemporalFormat.YearBasis.UNKNOWN,
                MapperSymbol.ValueType.DECIMAL,decimal);
        if (expr.isMethodCallExpr() || expr.isFieldAccessExpr() || choiceValue(expr) || expr.isEnclosedExpr() || expr.isNameExpr() ||
                expr.isCastExpr() || written.isNameExpr() || written.isCastExpr()) {
            BindContract civil=civilArgument(written);
            if (civil!=null) return new MapperSymbol.Input("JAVA_CIVIL_TIME",
                    io.utililabs.jsm.sql.TemporalFormat.YearBasis.UNKNOWN,MapperSymbol.ValueType.setter(civil.jdbc),civil);
        }
        MapperSymbol.Input evidence=flow.read(written,0);
        if (evidence!=null && evidence.type!=MapperSymbol.ValueType.STRING &&
                evidence.type!=MapperSymbol.ValueType.JAVA_NULL) return evidence;
        BindContract text=characterArgument(written,0,dto);
        if (text==null) return evidence;
        if (evidence==null) evidence=new MapperSymbol.Input("JAVA_STRING_EXPRESSION");
        return new MapperSymbol.Input(evidence.description,evidence.year,evidence.type,text.characterCapacity());
    }

    // The overload signature and the mapper input must describe the same AST
    // occurrence. Never share the origin of an identically spelled argument.
    private final transient Map<Expression,BindContract> civilArguments=new IdentityHashMap<>();
    private BindContract civilArgument(Expression expression) {
        if (civilArguments.containsKey(expression)) return civilArguments.get(expression);
        CivilFlow dates=new CivilFlow(JDBCType.DATE);
        BindContract civil=dates.read(expression,0);
        if (civil==null) civil=dates.flow(JDBCType.TIMESTAMP).read(expression,0);
        if (civil==null) civil=dates.flow(JDBCType.TIME).read(expression,0);
        if (civilArguments.size()<4096) civilArguments.put(expression,civil);
        return civil;
    }

    /** Propagate redacted field evidence through immutable values, never the caller's text. */
    private final class ProducerFlow extends ScalarFlow<MapperSymbol.Input> {
        private final CharacterFlow patterns=new CharacterFlow();
        private final IntegralFlow numbers=new IntegralFlow();

        MapperSymbol.Input number(Expression written,Expression origin,int depth) {
            Integral actual=numbers.read(written,depth);
            if (actual==null || numbers.mayThrow) return null;
            String step=origin.isIntegerLiteralExpr()?"JAVA_INTEGER_LITERAL":origin.isLongLiteralExpr()?"JAVA_LONG_LITERAL":
                    origin.isConditionalExpr()?"JAVA_CONDITIONAL":"JAVA_INTEGRAL";
            return new MapperSymbol.Input(step,io.utililabs.jsm.sql.TemporalFormat.YearBasis.UNKNOWN,
                    MapperSymbol.ValueType.setter(actual.type),actual.bind(actual.type));
        }

        @Override MapperSymbol.Input evaluate(Expression expr,int depth) {
            if (expr.isStringLiteralExpr()) return new MapperSymbol.Input("JAVA_STRING_LITERAL");
            if (expr.isNullLiteralExpr()) return new MapperSymbol.Input("JAVA_NULL",MapperSymbol.ValueType.JAVA_NULL);
            if (depth>1) {
                MapperSymbol.Input numeric=number(expr,expr,depth);
                if (numeric!=null) return numeric;
            }
            if (expr.isEnclosedExpr()) return read(expr.asEnclosedExpr().getInner(),depth);
            if (choiceValue(expr) || expr.isNameExpr()) {
                List<Expression> origins=expr.isNameExpr()?origins(expr.asNameExpr(),false):allArms(expr);
                if (origins.isEmpty()) return null;
                MapperSymbol.Input common=null;
                for (Expression origin:origins) {
                    MapperSymbol.Input next=read(origin,depth);
                    common=common==null?next:join(common,next);
                    if (common==null) return null;
                }
                return common;
            }
            if (!expr.isMethodCallExpr()) return null;
            MethodCallExpr format=expr.asMethodCallExpr();
            if (format.getScope().isPresent() && format.getArguments().isEmpty() &&
                    format.getNameAsString().equals("trim")) {
                MapperSymbol.Input origin=read(format.getScope().get(),depth);
                if (origin==null || origin.type!=MapperSymbol.ValueType.STRING) return null;
                return new MapperSymbol.Input(origin.description+" → JAVA_TRIM",origin.year);
            }
            if (!format.getNameAsString().equals("format") || format.getArguments().size()!=1 || !format.getScope().isPresent())
                return null;
            Expression receiver=format.getScope().get();
            switch (referenceType(receiver,format)) {
                case "java.time.LocalDate": case "java.time.LocalDateTime": case "java.time.LocalTime":
                case "java.time.OffsetDateTime": case "java.time.OffsetTime": case "java.time.ZonedDateTime":
                    return formatter(format.getArgument(0),depth,true);
                default: return formatter(receiver,depth,false);
            }
        }

        private MapperSymbol.Input formatter(Expression expr,int depth,boolean modernOnly) {
            if (expr==null || depth>24 || --remaining<0) return null;
            if ((remaining&63)==0) SqlEngine.checkAnalysisCancellation();
            if (expr.isEnclosedExpr()) return formatter(expr.asEnclosedExpr().getInner(),depth+1,modernOnly);
            if (choiceValue(expr)) {
                MapperSymbol.Input common=null;
                for (Expression arm:allArms(expr)) {
                    MapperSymbol.Input next=formatter(arm,depth+1,modernOnly);
                    if (next==null) return null;
                    common=common==null?next:join(common,next);
                    if (common==null) return null;
                }
                return common;
            }
            if (expr.isNameExpr()) {
                List<Expression> definitions=origins(expr.asNameExpr(),true);
                if (definitions.isEmpty()) {
                    if (modernOnly) return null;
                    Expression initial=initializerOf(expr);
                    return initial.isObjectCreationExpr()?formatter(initial,depth+1,false):null;
                }
                MapperSymbol.Input common=null;
                for (Expression definition:definitions) {
                    MapperSymbol.Input next=formatter(definition,depth+1,true);
                    common=common==null?next:join(common,next);
                    if (common==null) return null;
                }
                return common;
            }
            if (expr.isFieldAccessExpr()) {
                FieldAccessExpr constant=expr.asFieldAccessExpr();
                return "java.time.format.DateTimeFormatter".equals(staticType(constant.getScope()))?
                        JavaTemporalPattern.standard(constant.getNameAsString()):null;
            }
            if (!modernOnly && expr.isObjectCreationExpr()) {
                ObjectCreationExpr created=expr.asObjectCreationExpr();
                int count=created.getArguments().size();
                if (created.getAnonymousClassBody().isPresent() || count<1 || count>2) return null;
                String type=resolvedType(created.getType().getNameWithScope());
                if (type.equals("java.text.DecimalFormat") && created.getArgument(0).isStringLiteralExpr())
                    return new MapperSymbol.Input("DECIMAL_FORMAT");
                if (type.equals("java.text.SimpleDateFormat")) return fields(created.getArgument(0),false);
            }
            if (expr.isMethodCallExpr()) {
                MethodCallExpr factory=expr.asMethodCallExpr();
                if (!factory.getScope().isPresent()) return null;
                Expression owner=factory.getScope().get();
                int count=factory.getArguments().size();
                if (factory.getNameAsString().equals("ofPattern") && (count==1 || count==2) &&
                        staticType(owner).equals("java.time.format.DateTimeFormatter"))
                    return fields(factory.getArgument(0),true);
                if (count==1 && (factory.getNameAsString().equals("withLocale") ||
                        factory.getNameAsString().equals("withZone") || factory.getNameAsString().equals("withResolverStyle")))
                    return formatter(owner,depth+1,true);
            }
            return null;
        }

        private List<Expression> origins(NameExpr use,boolean formatter) {
            MethodDeclaration method=ancestor(use,MethodDeclaration.class).orElse(null);
            if (method==null) return Collections.emptyList();
            MethodScope scope=scopes.computeIfAbsent(method,MethodScope::new);
            String name=use.getNameAsString();
            List<VariableDeclarator> locals=scope.variables.getOrDefault(name,Collections.emptyList());
            if (locals.size()!=1 || scope.parameters.containsKey(name)) return Collections.emptyList();
            VariableDeclarator local=locals.get(0);
            String type=local.getTypeAsString();
            if (!local.getType().isVarType()) {
                if (formatter) {
                    if (!"java.time.format.DateTimeFormatter".equals(resolvedType(type))) return Collections.emptyList();
                } else {
                    MapperSymbol.ValueType declared=dtoValueType(type);
                    if (declared==MapperSymbol.ValueType.UNKNOWN || declared==MapperSymbol.ValueType.DECIMAL)
                        return Collections.emptyList();
                }
            }
            return scalarOrigins(use,local,scope);
        }

        private MapperSymbol.Input fields(Expression argument,boolean modern) {
            Set<String> alternatives=patterns.read(argument,0);
            if (alternatives==null || alternatives.contains(null)) return null;
            MapperSymbol.Input result=null;
            for (String pattern:alternatives) {
                MapperSymbol.Input next=JavaTemporalPattern.fields(pattern,modern);
                result=result==null?next:join(result,next);
                if (result==null) return null;
            }
            return result;
        }

        private MapperSymbol.Input join(MapperSymbol.Input a,MapperSymbol.Input b) {
            if (a==null || b==null) return null;
            io.utililabs.jsm.sql.TemporalFormat.YearBasis year=a.type==MapperSymbol.ValueType.JAVA_NULL?b.year:
                    b.type==MapperSymbol.ValueType.JAVA_NULL || a.year==b.year?a.year:
                            io.utililabs.jsm.sql.TemporalFormat.YearBasis.MIXED;
            // Join numeric evidence before comparing descriptions. Two literal sites can have different ranges.
            if (a.capacity!=null || b.capacity!=null) {
                BindContract typed=a.capacity!=null?a.capacity:b.capacity;
                BindContract left=a.type==MapperSymbol.ValueType.JAVA_NULL?BindContract.sqlNull(typed.jdbc):a.capacity;
                BindContract right=b.type==MapperSymbol.ValueType.JAVA_NULL?BindContract.sqlNull(typed.jdbc):b.capacity;
                BindContract merged=left==null?null:left.combinedCapacity(right);
                return merged==null?null:new MapperSymbol.Input("JAVA_CONDITIONAL",year,
                        MapperSymbol.ValueType.setter(merged.jdbc),merged);
            }
            if (a.type!=b.type) {
                MapperSymbol.Input nonNull=a.type==MapperSymbol.ValueType.JAVA_NULL?b:
                        b.type==MapperSymbol.ValueType.JAVA_NULL?a:null;
                if (nonNull==null || nonNull.type!=MapperSymbol.ValueType.STRING) return null;
                return new MapperSymbol.Input("JAVA_NULLABLE("+nonNull.description+")",year);
            }
            if (a.description.equals(b.description) && a.year==b.year) return a;
            String description="JAVA_CONDITIONAL("+a.description+" | "+b.description+")";
            if (description.length()>1024) description="JAVA_CONDITIONAL";
            return new MapperSymbol.Input(description,year,a.type);
        }
    }

    private void validate(List<UnitPlan> calls,Map<TextEdit,String> decoded,int limit) {
        List<TextEdit> edits=new ArrayList<>();
        for (UnitPlan call:calls) edits.addAll(call.edits);
        if (edits.isEmpty()) return;
        edits.sort(TextEdit.ORDER);
        TextEdit.Preview output=new TextEdit.Preview(java,limit);
        for (TextEdit edit:edits) {
            if (!output.append(edit)) throw new IllegalArgumentException("JAVA_LITERAL_CONFLICT");
        }
        if (output.oversized()) throw new IllegalArgumentException("PATCH_SIZE_LIMIT");
        JdbcSource target=new JdbcSource(output.finish(),maxParseDepth);
        List<LiteralStringValueExpr> originals=sqlStrings(unit);
        List<LiteralStringValueExpr> candidates=sqlStrings(target.unit);
        if (originals.size()!=candidates.size()) throw new IllegalArgumentException("JAVA_STRUCTURE_CHANGED");
        originals.sort(Comparator.comparingInt(this::start));
        candidates.sort(Comparator.comparingInt(target::start));
        UnitPlan.Coverage coverage=new UnitPlan.Coverage(java,target.java,edits.iterator());
        int next=0;
        for (int i=0;i<originals.size();i++) {
            LiteralStringValueExpr original=originals.get(i),candidate=candidates.get(i);
            if (original.getClass()!=candidate.getClass()) throw new IllegalArgumentException("JAVA_STRUCTURE_CHANGED");
            if (next>=edits.size()) continue;
            int end=literalEnd(original);
            if (edits.get(next).range.start>=end) continue;
            if (!coverage.match(start(original),end,target.start(candidate),target.literalEnd(candidate)))
                throw new IllegalArgumentException("JAVA_LITERAL_CONFLICT");
            Literal literal=new Literal(original,0);
            StringBuilder expected=new StringBuilder();
            int previous=0;
            while (next<edits.size() && edits.get(next).range.start<=literal.offset(literal.value.length())) {
                TextEdit change=edits.get(next++);
                int left=literal.offsets.index(change.range.start,literal.value.length(),true);
                int right=change.range.start==change.range.end?left:literal.offsets.index(change.range.end,literal.value.length(),false);
                if (left<previous || right<left || !decoded.containsKey(change))
                    throw new IllegalArgumentException("JAVA_LITERAL_CONFLICT");
                expected.append(literal.value,previous,left).append(decoded.get(change));
                previous=right;
            }
            expected.append(literal.value,previous,literal.value.length());
            if (!stringValue(candidate).contentEquals(expected)) throw new IllegalArgumentException("JAVA_LITERAL_VALUE_CHANGED");
            // Restore only verified leaves in the disposable target tree before comparing the entire AST.
            candidate.setValue(original.getValue());
        }
        if (next!=edits.size() || !coverage.complete() || !unit.equals(target.unit)) throw new IllegalArgumentException("JAVA_STRUCTURE_CHANGED");
    }

    // A Java condition is never evaluated by the migrator. Both arms must be safe,
    // including every use of a literal shared by a prefix or suffix.
    private UnitPlan conditionalSql(String id,int pos,Expression expression,List<BindContract> types,ConsumerKind kind,
                                    DialectProfile from,DialectProfile to,SqlEngine engine,
                                    java.util.function.Consumer<MapperSymbol> symbols,Map<TextEdit,String> decoded,
                                    Set<Node> consumed,List<MethodCallExpr> requests,boolean checkMarkers) {
        return conditionalSql(id,pos,Collections.singletonList(expression),Collections.emptyMap(),types,kind,
                from,to,engine,symbols,decoded,consumed,requests,checkMarkers,null);
    }

    private UnitPlan conditionalSql(String id,int pos,List<Expression> returns,Map<NameExpr,Expression> locals,
                                    List<BindContract> types,ConsumerKind kind,
                                    DialectProfile from,DialectProfile to,SqlEngine engine,
                                    java.util.function.Consumer<MapperSymbol> symbols,Map<TextEdit,String> decoded,
                                    Set<Node> consumed,List<MethodCallExpr> requests,boolean checkMarkers,MapperXml.Command mapperCommand) {
        try {
            return readAlternatives(id,pos,returns,locals,types,kind,from,to,engine,symbols,decoded,
                    consumed,requests,checkMarkers,mapperCommand);
        } catch (RuntimeException defect) {
            return literalProblem(id,pos,defect);
        }
    }

    private UnitPlan literalVariants(String id,int pos,List<Expression> returns,Map<NameExpr,Expression> locals,
                                     SqlEngine engine,Set<Node> consumed,List<List<LiteralStringValueExpr>> variants) {
        Deque<LiteralPath> work=new ArrayDeque<>();
        Map<ConditionalExpr,BooleanGuard> guards=new IdentityHashMap<>();
        if (returns.isEmpty()) return new UnitPlan(id,pos,"JAVA_DYNAMIC_EXPRESSION_REQUIRED",Collections.emptyList());
        if (returns.size()>engine.limits.maxVariants)
            return new UnitPlan(id,pos,"JAVA_SQL_VARIANT_LIMIT",Collections.emptyList());
        for (Expression returned:returns) {
            if (returned==null) return new UnitPlan(id,pos,"JAVA_DYNAMIC_EXPRESSION_REQUIRED",Collections.emptyList());
            LiteralPath root=new LiteralPath();
            root.pending.push(returned);
            work.addLast(root);
        }
        long cells=0,characters=0;
        while (!work.isEmpty()) {
            LiteralPath path=work.pop();
            while (!path.pending.isEmpty()) {
                if ((cells&255)==0) SqlEngine.checkAnalysisCancellation();
                if (++cells>65536) return new UnitPlan(id,pos,"JAVA_SQL_VARIANT_LIMIT",Collections.emptyList());
                Expression next=path.pending.pop();
                if (next.isStringLiteralExpr() || next.isTextBlockLiteralExpr()) {
                    LiteralStringValueExpr literal=(LiteralStringValueExpr)next;
                    path.parts.add(literal);
                    path.length+=literal.getValue().length();
                    if (consumed!=null) consumed.add(literal);
                } else if (next.isNameExpr() && locals.containsKey(next.asNameExpr())) {
                    Expression bound=locals.get(next.asNameExpr());
                    if (bound==null) return new UnitPlan(id,pos,"JAVA_DYNAMIC_EXPRESSION_REQUIRED",Collections.emptyList());
                    path.pending.push(bound);
                } else if (next.isEnclosedExpr()) path.pending.push(next.asEnclosedExpr().getInner());
                else if (next.isBinaryExpr() && next.asBinaryExpr().getOperator()==BinaryExpr.Operator.PLUS) {
                    path.pending.push(next.asBinaryExpr().getRight());
                    path.pending.push(next.asBinaryExpr().getLeft());
                } else if (next.isSwitchExpr()) {
                    List<SwitchEntry> entries=next.asSwitchExpr().getEntries();
                    cells+=entries.size()*(path.parts.size()+path.pending.size()+path.facts.size()+1L);
                    if (cells>65536) return new UnitPlan(id,pos,"JAVA_SQL_VARIANT_LIMIT",Collections.emptyList());
                    List<Expression> arms=switchValues(entries);
                    if (arms.isEmpty()) return new UnitPlan(id,pos,"JAVA_DYNAMIC_EXPRESSION_REQUIRED",Collections.emptyList());
                    if ((long)variants.size()+work.size()+arms.size()>engine.limits.maxVariants)
                        return new UnitPlan(id,pos,"JAVA_SQL_VARIANT_LIMIT",Collections.emptyList());
                    for (int i=arms.size()-1;i>0;i--) {
                        LiteralPath other=path.fork();
                        other.pending.push(arms.get(i));
                        work.push(other);
                    }
                    path.pending.push(arms.get(0));
                } else if (next.isConditionalExpr()) {
                    ConditionalExpr branch=next.asConditionalExpr();
                    if (!guards.containsKey(branch)) guards.put(branch,stableGuard(branch.getCondition()));
                    BooleanGuard guard=guards.get(branch);
                    if (guard!=null) {
                        Boolean previous=guard.evaluate(path.facts);
                        if (previous!=null) {
                            path.pending.push(previous?branch.getThenExpr():branch.getElseExpr());
                            continue;
                        }
                    }
                    cells+=path.parts.size()+path.pending.size()+path.facts.size()+1L;
                    if (cells>65536 || variants.size()+work.size()+2>engine.limits.maxVariants)
                        return new UnitPlan(id,pos,"JAVA_SQL_VARIANT_LIMIT",Collections.emptyList());
                    LiteralPath other=path.fork();
                    if (guard!=null) {
                        guard.assume(path.facts,true);
                        guard.assume(other.facts,false);
                    }
                    other.pending.push(branch.getElseExpr());
                    work.push(other);
                    path.pending.push(branch.getThenExpr());
                } else return new UnitPlan(id,pos,"JAVA_DYNAMIC_EXPRESSION_REQUIRED",Collections.emptyList());
            }
            characters+=path.length;
            if (characters>engine.limits.maxFileBytes)
                return new UnitPlan(id,pos,"JAVA_SQL_VARIANT_LIMIT",Collections.emptyList());
            variants.add(path.parts);
        }
        return null;
    }

    private UnitPlan readAlternatives(String id,int pos,List<Expression> returns,Map<NameExpr,Expression> locals,
                                    List<BindContract> types,ConsumerKind kind,
                                    DialectProfile from,DialectProfile to,SqlEngine engine,
                                    java.util.function.Consumer<MapperSymbol> symbols,Map<TextEdit,String> decoded,
                                    Set<Node> consumed,List<MethodCallExpr> requests,boolean checkMarkers,MapperXml.Command mapperCommand) {
        List<List<LiteralStringValueExpr>> variants=new ArrayList<>();
        UnitPlan issue=literalVariants(id,pos,returns,locals,engine,consumed,variants);
        if (issue!=null) return issue;
        if (variants.size()==1 && mapperCommand!=null)
            return planLiterals(id,pos,variants.get(0),types,kind,from,to,engine,symbols,decoded,requests,
                    null,checkMarkers,mapperCommand);
        Map<LiteralStringValueExpr,List<TextEdit>> votes=new IdentityHashMap<>();
        List<TextEdit> accepted=new ArrayList<>();
        MapperSymbol.Pending local=new MapperSymbol.Pending();
        Set<SqlPlan.Feature> features=EnumSet.noneOf(SqlPlan.Feature.class);
        Set<String> shapes=new LinkedHashSet<>();
        int paths=0,mapperRoots=0,leaves=0;
        UnitPlan problem=null;
        java.util.function.Consumer<MapperSymbol> sink=local.sink(symbols);
        Map<TextEdit,String> branchEdits=new IdentityHashMap<>(),approved=new IdentityHashMap<>();
        for (List<LiteralStringValueExpr> variant:variants) {
            SqlEngine.checkAnalysisCancellation();
            branchEdits.clear();
            UnitPlan candidate=planLiterals(id,pos,variant,types,kind,from,to,engine,sink,branchEdits,requests,null,checkMarkers,mapperCommand);
            candidate=local.check(candidate);
            features.addAll(candidate.features);
            shapes.addAll(candidate.sqlShapes);
            // All alternatives share one physical consumer. Keep inspecting
            // independent branches, but never publish edits from a partial vote.
            boolean fatal=candidate.diagnostic.endsWith("INTERNAL_FAILURE") || "CANCELLED".equals(candidate.diagnostic);
            // A plain Java branch contributes one leaf. A script contributes
            // its expanded paths instead of a Java leaf plus its mapper paths.
            int branchLeaves=Math.max(1,candidate.mapperPaths);
            if (branchLeaves>engine.limits.maxVariants-leaves) {
                if (!fatal) candidate=new UnitPlan(id,pos,"TEMPLATE_VARIANT_LIMIT",Collections.emptyList());
                return candidate.revised(candidate.offset,candidate.diagnostic,Collections.emptyList(),candidate.sqlUnits)
                        .withFeatures(features,shapes).withPathCounts(variants.size(),paths,mapperRoots);
            }
            leaves+=branchLeaves;
            if (candidate.mapperPaths>0) mapperRoots++;
            paths+=candidate.mapperPaths;
            if (!candidate.diagnostic.isEmpty()) {
                problem=UnitPlan.primaryFailure(problem,candidate);
                if (fatal) break;
            }
            if (problem!=null) {
                local.discard();
                continue;
            }
            // SQL concatenation order may differ from the source order of local declarations.
            if (!locals.isEmpty()) variant.sort(Comparator.comparingInt(this::start));
            int index=0;
            for (LiteralStringValueExpr literal:variant) {
                int begin=start(literal),end=literalEnd(literal);
                int first=index;
                while (index<candidate.edits.size() && candidate.edits.get(index).range.start<end) index++;
                List<TextEdit> edits=candidate.edits.subList(first,index);
                List<TextEdit> prior=votes.putIfAbsent(literal,edits);
                if (prior==null) {
                    accepted.addAll(edits);
                    for (TextEdit edit:edits) {
                        String raw=branchEdits.get(edit);
                        if (raw==null) return new UnitPlan(id,begin,"JAVA_PATCH_MAPPING_INTERNAL_FAILURE",Collections.emptyList())
                                .withFeatures(features,shapes).withPathCounts(variants.size(),paths,mapperRoots);
                        approved.put(edit,raw);
                    }
                } else if (!UnitPlan.sameEdits(prior,edits)) {
                    problem=new UnitPlan(id,begin,"JAVA_SQL_VARIANT_CONFLICT",Collections.emptyList());
                    break;
                }
            }
            if (problem==null && index!=candidate.edits.size())
                problem=new UnitPlan(id,pos,"JAVA_PATCH_CROSSES_LITERAL",Collections.emptyList());
        }
        if (problem!=null) {
            return problem.revised(problem.offset,problem.diagnostic,Collections.emptyList(),problem.sqlUnits)
                    .withFeatures(features,shapes).withPathCounts(variants.size(),paths,mapperRoots);
        }
        decoded.putAll(approved);
        local.publish(symbols);
        accepted.sort(TextEdit.ORDER);
        return new UnitPlan(id,pos,"",accepted).withFeatures(features,shapes).withPathCounts(variants.size(),paths,mapperRoots);
    }

    // Only one fact per declaration: truth for primitive boolean, nullness
    // for references. Fields, calls and mutable slots are evaluated afresh.
    private static final class BooleanGuard {
        final Node declaration;
        final boolean positive;
        final Boolean known;
        final BooleanGuard left,right;
        final boolean and;

        BooleanGuard(Node declaration,boolean positive,Boolean known) {
            this(declaration,positive,known,null,null,false);
        }

        BooleanGuard(Node declaration,boolean positive,Boolean known,BooleanGuard left,BooleanGuard right,boolean and) {
            this.known=known;
            this.declaration=declaration;
            this.positive=positive;
            this.left=left;
            this.right=right;
            this.and=and;
        }

        BooleanGuard polarity(boolean retain) {
            return retain?this:new BooleanGuard(declaration,!positive,known,left,right,and);
        }

        Boolean evaluate(Map<Node,Boolean> facts) {
            if (left==null) {
                Boolean value=facts.getOrDefault(declaration,known);
                return value==null?null:value==positive;
            }
            Boolean a=left.evaluate(facts);
            if (a!=null && a!=and) return positive!=and;
            Boolean b=right.evaluate(facts);
            if (b!=null && b!=and) return positive!=and;
            return a==null || b==null?null:positive==and;
        }

        // True AND and false OR constrain both operands. In the opposite
        // direction a single known operand may force the remaining one.
        void assume(Map<Node,Boolean> facts,boolean outcome) {
            boolean value=positive==outcome;
            if (left==null) {
                if (known==null) facts.put(declaration,value);
            } else if (value==and) {
                left.assume(facts,value);
                right.assume(facts,value);
            } else if (Boolean.valueOf(and).equals(left.evaluate(facts))) {
                right.assume(facts,value);
            } else if (Boolean.valueOf(and).equals(right.evaluate(facts))) {
                left.assume(facts,value);
            }
        }
    }

    // Normalize only boolean identities and resolved JDK null checks. The
    // same predicate controls SQL path expansion, scalar facts and bind guards.
    private static final class GuardTest {
        final Expression operand;
        final boolean positive,nullTest;
        GuardTest(Expression operand,boolean positive,boolean nullTest) {
            this.operand=operand;
            this.positive=positive;
            this.nullTest=nullTest;
        }
    }

    private GuardTest guardTest(Expression expression,boolean positive) {
        Expression test=innerGroup(expression);
        for (int depth=0;test!=null && depth<24;depth++) {
            if (test.isUnaryExpr() && test.asUnaryExpr().getOperator()==UnaryExpr.Operator.LOGICAL_COMPLEMENT) {
                positive=!positive;
                test=innerGroup(test.asUnaryExpr().getExpression());
                continue;
            }
            if (test.isMethodCallExpr()) {
                MethodCallExpr call=test.asMethodCallExpr();
                String name=call.getNameAsString();
                if (("isNull".equals(name) || "nonNull".equals(name)) && call.getArguments().size()==1 &&
                        call.getScope().isPresent() && "java.util.Objects".equals(staticType(call.getScope().get())))
                    return new GuardTest(innerGroup(call.getArgument(0)),positive=="isNull".equals(name),true);
                return null;
            }
            if (!test.isBinaryExpr()) return new GuardTest(test,positive,false);
            BinaryExpr comparison=test.asBinaryExpr();
            if (comparison.getOperator()==BinaryExpr.Operator.NOT_EQUALS) positive=!positive;
            else if (comparison.getOperator()!=BinaryExpr.Operator.EQUALS) return new GuardTest(test,positive,false);
            Expression left=innerGroup(comparison.getLeft()),right=innerGroup(comparison.getRight());
            if (left==null || right==null) return null;
            if (left.isNullLiteralExpr()) return new GuardTest(right,positive,true);
            if (right.isNullLiteralExpr()) return new GuardTest(left,positive,true);
            if (left.isBooleanLiteralExpr()) {
                positive=positive==left.asBooleanLiteralExpr().getValue();
                test=right;
            } else if (right.isBooleanLiteralExpr()) {
                positive=positive==right.asBooleanLiteralExpr().getValue();
                test=left;
            } else return null;
        }
        return null;
    }

    // Follow only snapshots of immutable slots. A later write to either end
    // invalidates the equivalence even when the alias itself is final.
    private GuardTest guardAlias(GuardTest guard) {
        return guardAlias(guard,null);
    }

    private GuardTest guardAlias(GuardTest guard,Node target) {
        if (guard==null || guard.operand==null) return null;
        if (!guard.operand.isNameExpr()) return guard;
        MethodDeclaration owner=ancestor(guard.operand,MethodDeclaration.class).orElse(null);
        if (owner==null) return guard;
        for (int depth=0;depth<16;depth++) {
            // Each copy has its own declaration. Retain facts about the
            // requested copy before following another stable initializer.
            if (target!=null && guard.operand.isNameExpr() &&
                    referenceDeclaration(guard.operand,guard.operand)==target) break;
            Node slot=stableSlot(guard,owner);
            if (!(slot instanceof VariableDeclarator)) break;
            Expression init=((VariableDeclarator)slot).getInitializer().orElse(null);
            if (init==null || start(init)>=start(guard.operand)) break;
            // A direct reference copy preserves nullness. Never propagate
            // through a method result, a cast, or boolean unboxing.
            GuardTest next=guard.nullTest?new GuardTest(innerGroup(init),guard.positive,true):
                    guardTest(init,guard.positive);
            if (next==null || next.operand==null || next.nullTest && !next.operand.isNameExpr()) break;
            if (!next.nullTest && next.operand.isBooleanLiteralExpr()) return next;
            if (stableSlot(next,owner)==null) break;
            guard=next;
        }
        return guard;
    }

    private Node stableSlot(GuardTest guard,MethodDeclaration owner) {
        Expression test=guard.operand;
        if (!test.isNameExpr() || owner==null) return null;
        Node declaration=referenceDeclaration(test,test);
        if (!(declaration instanceof Parameter) && !(declaration instanceof VariableDeclarator)) return null;
        if (declaration instanceof VariableDeclarator && !(declaration.getParentNode().orElse(null) instanceof VariableDeclarationExpr))
            return null;
        if (ancestor(declaration,MethodDeclaration.class).orElse(null)!=owner ||
                scopes.computeIfAbsent(owner,MethodScope::new).writes.containsKey(test.asNameExpr().getNameAsString()))
            return null;
        com.github.javaparser.ast.type.Type type=declaration instanceof Parameter?
                ((Parameter)declaration).getType():((VariableDeclarator)declaration).getType();
        if (guard.nullTest? !type.isReferenceType(): !type.isPrimitiveType() || !"boolean".equals(type.asString())) return null;
        return declaration;
    }

    private BooleanGuard stableGuard(Expression expression) {
        return stableGuard(expression,0,new int[]{64});
    }

    // Reduce a short-circuit condition only over immutable slots. A surviving
    // predicate retains its declaration so later choices share its polarity.
    private BooleanGuard stableGuard(Expression expression,int depth,int[] budget) {
        if (depth>24 || --budget[0]<0) return null;
        GuardTest original=guardTest(expression,true);
        GuardTest guard=guardAlias(original);
        if (guard==null || guard.operand==null) return null;
        Expression test=guard.operand;
        if (test.isBinaryExpr() && !guard.nullTest) {
            BinaryExpr binary=test.asBinaryExpr();
            boolean and=binary.getOperator()==BinaryExpr.Operator.AND;
            if (!and && binary.getOperator()!=BinaryExpr.Operator.OR) return null;
            BooleanGuard left=stableGuard(binary.getLeft(),depth+1,budget);
            if (left==null) return null;
            if (left.known!=null && (left.known==left.positive)!=and)
                return new BooleanGuard(test,guard.positive,!and);
            BooleanGuard right=stableGuard(binary.getRight(),depth+1,budget);
            if (right==null) return null;
            BooleanGuard remaining;
            if (left.known!=null) remaining=right;
            else if (right.known!=null) {
                if ((right.known==right.positive)!=and) return new BooleanGuard(test,guard.positive,!and);
                remaining=left;
            } else {
                if (left.declaration!=right.declaration)
                    return new BooleanGuard(test,guard.positive,null,left,right,and);
                if (left.positive!=right.positive) return new BooleanGuard(test,guard.positive,!and);
                remaining=left;
            }
            return remaining.polarity(guard.positive);
        }
        if (test.isBooleanLiteralExpr() && !guard.nullTest)
            return new BooleanGuard(test,guard.positive,test.asBooleanLiteralExpr().getValue());
        MethodDeclaration owner=ancestor(test,MethodDeclaration.class).orElse(null);
        Node declaration=stableSlot(guard,owner);
        if (declaration==null) return null;
        // Dominance belongs to the use, not the earlier snapshot.
        return new BooleanGuard(declaration,guard.positive,
                dominatingGuard(scopes.get(owner),original.operand.asNameExpr(),declaration,owner,!guard.nullTest));
    }

    // Only value evaluation may discard an unreachable arm. Static overload
    // resolution still sees both expressions, including numeric promotion.
    private Expression selectedArm(ConditionalExpr choice) {
        BooleanGuard guard=stableGuard(choice.getCondition());
        if (guard==null || guard.known==null) return null;
        return guard.known==guard.positive?choice.getThenExpr():choice.getElseExpr();
    }

    private static boolean choiceValue(Expression value) {
        return value.isConditionalExpr() || value.isSwitchExpr();
    }

    private static List<Expression> allArms(Expression value) {
        if (value.isSwitchExpr()) return switchValues(value.asSwitchExpr().getEntries());
        ConditionalExpr choice=value.asConditionalExpr();
        return Arrays.asList(choice.getThenExpr(),choice.getElseExpr());
    }

    private List<Expression> valueArms(Expression value) {
        if (value.isSwitchExpr()) return allArms(value);
        ConditionalExpr choice=value.asConditionalExpr();
        Expression selected=selectedArm(choice);
        return selected==null?Arrays.asList(choice.getThenExpr(),choice.getElseExpr()):Collections.singletonList(selected);
    }

    // Enumerate values, never selector text. Accept only closed exits so an
    // unmodelled statement cannot turn a partial literal into a complete SQL.
    // The same arm enumeration feeds JDBC bindings, SQL literals and providers.
    // Labels sharing one yield are one result path. A throw has no result.
    private static List<Expression> switchValues(List<SwitchEntry> entries) {
        boolean fallback=false;
        List<Expression> values=new ArrayList<>();
        if (entries.isEmpty() || entries.size()>65536) return Collections.emptyList();
        boolean classic=entries.get(0).getType()==SwitchEntry.Type.STATEMENT_GROUP;
        for (int i=0;i<entries.size();i++) {
            SwitchEntry entry=entries.get(i);
            if (classic!=(entry.getType()==SwitchEntry.Type.STATEMENT_GROUP)) return Collections.emptyList();
            if (entry.isDefault() || entry.getLabels().isEmpty()) {
                if (fallback) return Collections.emptyList();
                fallback=true;
            }
            if (classic && entry.getStatements().isEmpty() && i+1<entries.size()) continue;
            if (entry.getStatements().size()!=1) return Collections.emptyList();
            Statement arm=entry.getStatements().get(0);
            if (entry.getType()==SwitchEntry.Type.EXPRESSION && arm.isExpressionStmt()) {
                values.add(arm.asExpressionStmt().getExpression());
                continue;
            }
            if (arm.isBlockStmt() && arm.asBlockStmt().getStatements().size()==1)
                arm=arm.asBlockStmt().getStatement(0);
            if (arm.isThrowStmt()) continue;
            if (!arm.isYieldStmt()) return Collections.emptyList();
            values.add(arm.asYieldStmt().getExpression());
        }
        return fallback?values:Collections.emptyList();
    }

    private static final class LiteralPath {
        LiteralPath fork() {
            LiteralPath other=new LiteralPath();
            other.pending.addAll(pending);
            other.parts.addAll(parts);
            other.length=length;
            other.facts.putAll(facts);
            return other;
        }
        final Map<Node,Boolean> facts=new IdentityHashMap<>();
        final Deque<Expression> pending=new ArrayDeque<>();
        final List<LiteralStringValueExpr> parts=new ArrayList<>();
        long length;
    }

    private static boolean strings(Expression expression,List<LiteralStringValueExpr> leaves) {
        return strings(expression,leaves,false);
    }

    private static boolean strings(Expression expression,List<LiteralStringValueExpr> leaves,boolean choices) {
        return strings(expression,leaves,choices,null);
    }

    private static boolean strings(Expression expression,List<LiteralStringValueExpr> leaves,boolean choices,
                                   java.util.function.Function<NameExpr,Expression> resolve) {
        Deque<Expression> pending=new ArrayDeque<>();
        pending.push(expression);
        while (!pending.isEmpty()) {
            Expression next=pending.pop();
            if (next.isStringLiteralExpr() || next.isTextBlockLiteralExpr()) leaves.add((LiteralStringValueExpr)next);
            else if (resolve!=null && next.isNameExpr()) {
                Expression definition=resolve.apply(next.asNameExpr());
                if (definition==null) return false;
                pending.push(definition);
            }
            else if (choices && next.isSwitchExpr()) {
                List<SwitchEntry> entries=next.asSwitchExpr().getEntries();
                if (entries.size()>65536-pending.size()) return false;
                List<Expression> arms=switchValues(entries);
                if (arms.isEmpty()) return false;
                for (int i=arms.size()-1;i>=0;i--) pending.push(arms.get(i));
            } else if (choices && next.isConditionalExpr()) {
                pending.push(next.asConditionalExpr().getElseExpr());
                pending.push(next.asConditionalExpr().getThenExpr());
            } else if (next.isEnclosedExpr()) pending.push(next.asEnclosedExpr().getInner());
            else if (next.isBinaryExpr() && next.asBinaryExpr().getOperator()==BinaryExpr.Operator.PLUS) {
                BinaryExpr sum=next.asBinaryExpr();
                pending.push(sum.getRight());
                pending.push(sum.getLeft());
            } else return false;
        }
        return true;
    }

    // Parentheses do not introduce an assignment, receiver or conversion.
    // Preserve the exact AST object when checking ownership of each call.
    private static Expression outerGroup(Expression expression) {
        Node parent=expression.getParentNode().orElse(null);
        while (parent instanceof EnclosedExpr && ((EnclosedExpr)parent).getInner()==expression) {
            expression=(EnclosedExpr)parent;
            parent=expression.getParentNode().orElse(null);
        }
        return expression;
    }

    private static Expression innerGroup(Expression expression) {
        while (expression instanceof EnclosedExpr) expression=((EnclosedExpr)expression).getInner();
        return expression;
    }

    private static Node valueOwner(Expression expression) {
        return outerGroup(expression).getParentNode().orElse(null);
    }

    private static MethodCallExpr chain(MethodCallExpr call,List<MethodCallExpr> uses) {
        for (;;) {
            Expression value=outerGroup(call);
            Node parent=value.getParentNode().orElse(null);
            if (!(parent instanceof MethodCallExpr) || ((MethodCallExpr)parent).getScope().orElse(null)!=value) return call;
            call=(MethodCallExpr)parent;
            if (uses!=null) uses.add(call);
        }
    }

    private boolean outputGetter(MethodCallExpr use,JDBCType jdbc) {
        int count=use.getArguments().size();
        if (count<1 || count>2) return false;
        if (jdbc==null) return false;
        String method=use.getNameAsString();
        if (count==2) {
            String type=requestedResultType(use);
            return type!=null && type.equals(MapperBindings.jdbcReceiver(jdbc.name(),false)) && boxedReceiver(use,type);
        }
        switch (jdbc) {
            case TINYINT: return method.equals("getByte");
            case VARBINARY: return method.equals("getBytes");
            case INTEGER: return method.equals("getInt");
            case SMALLINT: return method.equals("getShort");
            case BIGINT: return method.equals("getLong");
            case VARCHAR: return method.equals("getString");
            case NVARCHAR: return method.equals("getNString");
            case NUMERIC: case DECIMAL: return method.equals("getBigDecimal");
            default: return false;
        }
    }

    // Fold every execute boundary, including multiple executions of one
    // CallableStatement, into the same contract used for shared SQL literals.
    private static final class ProcedureExecutions {
        List<BindContract> input;
        List<JDBCType> output;
        final Map<Integer,Integer> outputScales=new HashMap<>();

        final String sql;
        final DialectProfile profile;
        int completed;

        ProcedureExecutions(String sql,DialectProfile profile) {
            this.sql=sql;
            this.profile=profile;
        }

        TemplatePaths.Unresolved conflict(int index,String reason) throws SqlProblem {
            return conflict(index,reason,completed+1);
        }

        TemplatePaths.Unresolved conflict(int index,String reason,int execution) throws SqlProblem {
            int offset=SqlLexer.jdbcMarker(sql,profile,index);
            return new TemplatePaths.Unresolved(reason.equals("OUTPUT_SCALE")?
                    "PROCEDURE_OUTPUT_SCALE_REQUIRED":"PROCEDURE_CALL_CONTRACT_REQUIRED",Math.max(0,offset),reason,
                    "JDBC_EXECUTION("+execution+") \u2192 PROCEDURE_ARGUMENT("+index+")");
        }

        void record(int count,Map<Integer,BindContract> setters,Map<Integer,JDBCType> registrations,
                    Map<Integer,Integer> scales) throws TemplatePaths.Unresolved,SqlProblem {
            boolean first=input==null;
            if (first) {
                outputScales.putAll(scales);
                input=new ArrayList<>(count);
                output=new ArrayList<>(count);
            } else if (input.size()!=count) throw conflict(Math.min(count,input.size())+1,"MARKER");
            for (int i=1;i<=count;i++) {
                BindContract value=setters.get(i);
                JDBCType type=registrations.get(i);
                if (value==null && type==null) throw conflict(i,"MARKER");
                if (first) { input.add(value); output.add(type); continue; }
                BindContract prior=input.get(i-1);
                if ((prior==null)!=(value==null) || (output.get(i-1)==null)!=(type==null)) throw conflict(i,"MODE");
                if (output.get(i-1)!=type) throw conflict(i,"OUTPUT_TYPE");
                if (!Objects.equals(outputScales.get(i),scales.get(i))) throw conflict(i,"OUTPUT_SCALE");
                if (prior!=null) {
                    if (prior.jdbc!=value.jdbc) throw conflict(i,"INPUT_TYPE");
                    BindContract merged=BindContract.fixedPoint(prior.jdbc) || prior.jdbc==JDBCType.VARCHAR?
                            prior.combinedCapacity(value):prior.union(value);
                    if (merged==null) throw conflict(i,"INPUT_CONTRACT");
                    input.set(i-1,merged);
                }
            }
            completed++;
        }
    }

    private SqlPlan callablePlan(String sql,List<MethodCallExpr> callers,DialectProfile from,DialectProfile to,
                                 SqlEngine engine) throws SqlProblem,TemplatePaths.Unresolved {
        String issue="PROCEDURE_CALL_CONTRACT_REQUIRED";
        ProcedureExecutions executions=new ProcedureExecutions(sql,from);
        for (MethodCallExpr call:callers) {
            List<MethodCallExpr> uses=localCalls(call,false,null,null);
            if (uses==null) throw new TemplatePaths.Unresolved(issue,0);
            Map<Integer,BindContract> setters=new HashMap<>();
            Map<Integer,JDBCType> registrations=new HashMap<>();
            Map<Integer,Integer> scales=new HashMap<>();
            boolean executed=false;
            MethodCallExpr lastOutput=null;
            ReadPaths paths=new ReadPaths(null);
            int count=0;
            for (MethodCallExpr use:uses) {
                String method=use.getNameAsString();
                boolean reset=method.equals("clearParameters") && use.getArguments().isEmpty();
                if (reset || executed && (method.startsWith("set") || method.equals("registerOutParameter"))) {
                    // Require fresh evidence for every slot. In particular, a
                    // previous INOUT result is not the next execution's input.
                    setters.clear();
                    registrations.clear();
                    scales.clear();
                    count=0;
                    executed=false;
                    lastOutput=null;
                    if (reset) continue;
                }
                if (method.equals("execute") && use.getArguments().isEmpty() && !executed) {
                    executions.record(count,setters,registrations,scales);
                    executed=true;
                    continue;
                }
                if (executed) {
                    if (method.equals("close") && use==uses.get(uses.size()-1) && use.getArguments().isEmpty()) break;
                    if (method.equals("wasNull")) {
                        if (lastOutput==null) throw new TemplatePaths.Unresolved(issue,0);
                        if (!paths.observesNull(lastOutput,use))
                            throw executions.conflict(resolvedIndex(lastOutput.getArgument(0)),"OUTPUT_NULL",executions.completed);
                        continue;
                    }
                    if (use.getArguments().isEmpty()) throw new TemplatePaths.Unresolved(issue,0);
                    int slot=resolvedIndex(use.getArgument(0));
                    if (slot<1 || slot>1024) throw new TemplatePaths.Unresolved(issue,0);
                    if (!outputGetter(use,registrations.get(slot)))
                        throw executions.conflict(slot,"OUTPUT_TYPE",executions.completed);
                    lastOutput=use;
                    continue;
                }
                boolean scaled=method.equals("registerOutParameter") && use.getArguments().size()==3;
                int index=scaled?resolvedIndex(use.getArgument(0)):parameterIndex(use);
                if (index<1 || index>1024) throw new TemplatePaths.Unresolved(issue,0);
                count=Math.max(count,index);
                if (method.equals("registerOutParameter")) {
                    JDBCType type=declaredJdbcType(use.getArgument(1),true);
                    if (type==null || registrations.putIfAbsent(index,type)!=null) throw executions.conflict(index,"OUTPUT_TYPE");
                    if (scaled) {
                        Integer scale=nonNegativeInt(use.getArgument(2));
                        if (!BindContract.fixedPoint(type) || scale==null)
                            throw executions.conflict(index,"OUTPUT_SCALE");
                        scales.put(index,scale);
                    }
                } else {
                    scalarLimit=null;
                    BindContract value=method.equals("setBigDecimal")?
                            decimalArgument(use.getArgument(1),DecimalUse.PROCEDURE_CAPACITY):setterContract(use,false);
                    if (value==null && scalarLimit!=null) throw new TemplatePaths.Unresolved("JAVA_VALUE_FLOW_LIMIT",0);
                    if (value==null) throw executions.conflict(index,"INPUT_TYPE");
                    setters.put(index,value);
                }
            }
            if (!executed) throw new TemplatePaths.Unresolved(issue,0);
        }
        if (executions.input==null) throw new TemplatePaths.Unresolved(issue,0);
        return engine.planCall(sql,from,to,executions.input,executions.output,executions.outputScales);
    }

    private enum ExecutionMode { UNSPECIFIED, ROWS, UPDATE, CONFLICT }
    private final transient Map<MethodCallExpr,Integer> executionCounts=new IdentityHashMap<>();
    private final transient Map<MethodCallExpr,ExecutionMode> executionModes=new IdentityHashMap<>();

    private static ExecutionMode executionMode(String method) {
        switch (method) {
            case "executeQuery": case "query": case "queryForObject": case "queryForList":
            case "queryForMap": case "queryForRowSet": case "getResultList": case "getSingleResult":
            case "getSingleResultOrNull": case "getResultStream": return ExecutionMode.ROWS;
            case "executeUpdate": case "executeLargeUpdate": case "executeBatch": case "executeLargeBatch":
            case "batchUpdate": case "update": return ExecutionMode.UPDATE;
            default: return ExecutionMode.UNSPECIFIED;
        }
    }

    private static ExecutionMode combineExecution(ExecutionMode left,ExecutionMode right) {
        if (left==ExecutionMode.UNSPECIFIED) return right;
        return right==ExecutionMode.UNSPECIFIED || left==right?left:ExecutionMode.CONFLICT;
    }

    private void recordExecution(MethodCallExpr creation,ExecutionMode mode) {
        if (mode!=ExecutionMode.UNSPECIFIED) executionModes.merge(creation,mode,JdbcSource::combineExecution);
    }

    private final transient Map<MethodCallExpr,List<MethodCallExpr>> resultSets=new IdentityHashMap<>();
    private final transient Map<MethodCallExpr,Integer> cursorEnds=new IdentityHashMap<>();

    private static boolean rowCursor(MethodCallExpr call) {
        String method=call.getNameAsString();
        return "executeQuery".equals(method) || "getResultSet".equals(method);
    }

    // Model the caller's statement lifetime from source positions only. Re-executing
    // or closing the same statement invalidates its previous result cursor.
    private void indexCursors(MethodCallExpr prepare,List<MethodCallExpr> uses,Map<MethodCallExpr,SetterPath> branches) {
        int end=Integer.MAX_VALUE;
        for (int i=uses.size()-1;i>=0;i--) {
            MethodCallExpr use=uses.get(i);
            if (rowCursor(use)) {
                resultSets.computeIfAbsent(prepare,k->new ArrayList<>()).add(use);
                if (end<Integer.MAX_VALUE) cursorEnds.put(use,end);
            }
            String name=use.getNameAsString();
            SetterPath branch=branches.get(use);
            if (branch!=null?branch.invalidatesCursor:
                    terminal(use,false) || "close".equals(name) || "executeBatch".equals(name) ||
                    "executeLargeBatch".equals(name)) end=start(use);
        }
    }

    // Consecutive reads on one ResultSet or CallableStatement can follow different paths.
    // Index each result block once, using statement identity (not AST equality).
    private final class ReadPaths {
        private final LambdaExpr nullableMapper;
        ReadPaths(LambdaExpr nullableMapper) { this.nullableMapper=nullableMapper; }
        private final Map<Statement,Integer> segments=new IdentityHashMap<>();
        private final Map<Statement,Statement> previous=new IdentityHashMap<>();

        boolean observesNull(MethodCallExpr read,MethodCallExpr signal) {
            Node consumer=nullSignalConsumer(signal,true);
            // A conditional or short-circuited read can leave wasNull()
            // reporting an earlier column even within the same statement block.
            Node variable=valueOwner(read);
            if (consumer==null || !(variable instanceof VariableDeclarator) ||
                    ((VariableDeclarator)variable).getInitializer().orElse(null)!=outerGroup(read)) return false;
            Node declaration=variable.getParentNode().orElse(null);
            if (!(declaration instanceof VariableDeclarationExpr) ||
                    !(declaration.getParentNode().orElse(null) instanceof ExpressionStmt)) return false;
            Statement getter=ancestor(read,Statement.class).orElse(null);
            Statement check=ancestor(signal,Statement.class).orElse(null);
            if (getter==null || check==null) return false;
            Node owner=getter.getParentNode().orElse(null);
            if (!(owner instanceof BlockStmt) || check.getParentNode().orElse(null)!=owner) return false;
            if (!segments.containsKey(getter)) {
                int segment=0;
                Statement prior=null;
                for (Statement statement:((BlockStmt)owner).getStatements()) {
                    segments.put(statement,segment);
                    previous.put(statement,prior);
                    prior=statement;
                    if (!statement.isExpressionStmt() && !statement.isEmptyStmt()) segment++;
                }
            }
            Expression value=consumer instanceof VariableDeclarator?((VariableDeclarator)consumer).getInitializer().orElse(null):
                    consumer instanceof ReturnStmt?((ReturnStmt)consumer).getExpression().orElse(null):null;
            if (innerGroup(value) instanceof ConditionalExpr) {
                // A null-restoring ternary must return the value of this exact
                // getter. A later assignment or a second getter cannot qualify.
                ConditionalExpr choice=innerGroup(value).asConditionalExpr();
                if (((VariableDeclarationExpr)declaration).getVariables().size()!=1) return false;
                Expression kept=innerGroup(choice.getThenExpr());
                if (kept.isNullLiteralExpr()) kept=innerGroup(choice.getElseExpr());
                if (!kept.isNameExpr() || !kept.asNameExpr().getNameAsString().equals(
                        ((VariableDeclarator)variable).getNameAsString())) return false;
                return previous.get(check)==getter && (!(consumer instanceof VariableDeclarator) ||
                        preservesLocalNull((VariableDeclarator)consumer,nullableMapper));
            }
            Integer path=segments.get(getter);
            return path!=null && path.equals(segments.get(check));
        }
    }

    private boolean verifiedQueryReads(MethodCallExpr request,SqlPlan plan) {
        List<MethodCallExpr> executions="executeQuery".equals(request.getNameAsString())?
                Collections.singletonList(request):resultSets.get(request);
        if (executions==null) return true;
        for (MethodCallExpr execution:executions) {
            Node owner=valueOwner(execution);
            if (owner instanceof MethodCallExpr) {
                MethodCallExpr next=(MethodCallExpr)owner;
                // A direct receiver is still before the first row. Reuse the
                // same label lookup and cursor rules as a named local result.
                if (innerGroup(next.getScope().orElse(null))==execution &&
                        !verifiedReads(Collections.singletonList(next),plan,false,null)) return false;
            }
            if (!(owner instanceof VariableDeclarator || owner instanceof AssignExpr)) continue;
            List<MethodCallExpr> reads=localCalls(execution,false,null,null);
            if (reads==null) return false;
            Integer end=cursorEnds.get(execution);
            if (end!=null) for (MethodCallExpr read:reads)
                if (start(read)>=end && !"close".equals(read.getNameAsString())) return false;
            if (!verifiedReads(reads,plan,false,null)) return false;
        }
        return true;
    }

    private boolean verifiedSpringResult(MethodCallExpr call,SqlPlan plan) {
        String method=call.getNameAsString();
        boolean list=method.equals("queryForList");
        if (!list && !method.equals("query") && !method.equals("queryForObject")) return true;
        int count=call.getArguments().size();
        if (count<2) return list;
        Expression first=call.getArgument(1);
        Expression consumer=singleUseSource(first);
        if (!(consumer instanceof ClassExpr) && !(consumer instanceof LambdaExpr))
            consumer=singleUseSource(call.getArgument(count-1));
        if (consumer instanceof ClassExpr) {
            String type=resultClassName(consumer);
            if (type==null || method.equals("query")) return false;
            boolean boxed=list || valueOwner(call) instanceof ExpressionStmt || boxedReceiver(call,type);
            return MapperXml.scalarResult(type,plan,boxed);
        }
        if (list) return true;
        if (!(consumer instanceof LambdaExpr)) return false;
        LambdaExpr mapper=consumer.asLambdaExpr();
        if (mapper.getParameters().size()!=2) return false;
        String cursor=mapper.getParameter(0).getNameAsString();
        List<MethodCallExpr> reads=new ArrayList<>();
        for (NameExpr use:mapper.getBody().findAll(NameExpr.class)) {
            if (!cursor.equals(use.getNameAsString())) continue;
            Node parent=valueOwner(use);
            if (!(parent instanceof MethodCallExpr) || innerGroup(((MethodCallExpr)parent).getScope().orElse(null))!=use ||
                    ancestor(use,LambdaExpr.class).orElse(null)!=mapper) return false;
            MethodCallExpr read=(MethodCallExpr)parent;
            if (inlineColumnLookup(read)) continue;
            reads.add(read);
        }
        reads.sort(Comparator.comparingInt(this::start));
        // query collects mapped objects. queryForObject can unbox the
        // returned value at its call site, even when the mapper is correct.
        boolean acceptsNull=method.equals("query") || nullableResultTarget(call);
        if (!acceptsNull && reads.stream().anyMatch(read->"wasNull".equals(read.getNameAsString()))) return false;
        return !reads.isEmpty() && verifiedReads(reads,plan,true,acceptsNull?mapper:null);
    }

    private boolean nullableResultTarget(MethodCallExpr call) {
        Node target=valueOwner(call);
        if (target instanceof ExpressionStmt) return true;
        if (target instanceof VariableDeclarator) {
            VariableDeclarator local=(VariableDeclarator)target;
            return !local.getType().isPrimitiveType() && preservesLocalNull(local,null);
        }
        if (!(target instanceof ReturnStmt)) return false;
        for (Node n=target;n!=null;n=n.getParentNode().orElse(null)) {
            if (n instanceof LambdaExpr || n instanceof TypeDeclaration<?>) return false;
            if (n instanceof MethodDeclaration) return !((MethodDeclaration)n).getType().isPrimitiveType();
        }
        return false;
    }

    private boolean verifiedReads(List<MethodCallExpr> reads,SqlPlan plan,boolean rowMapper,LambdaExpr nullableMapper) {
        ReadPaths paths=new ReadPaths(nullableMapper);
        Map<Expression,String> lookups=new IdentityHashMap<>();
        boolean positioned=rowMapper,hasValue=false;
        for (int i=0;i<reads.size();i++) {
            MethodCallExpr use=reads.get(i);
            String method=use.getNameAsString();
            if (use.getArguments().isEmpty()) {
                if (!rowMapper && "close".equals(method) && i+1==reads.size()) break;
                if (!rowMapper && "next".equals(method)) { positioned=true; hasValue=false; continue; }
                if ("wasNull".equals(method) && hasValue) continue;
                return false;
            }
            int arity=use.getArguments().size();
            if ("findColumn".equals(method)) {
                if (arity!=1) return false;
                String name=stableString(use.getArgument(0));
                if (name==null || !plan.verifiesResultRead(0,name,null,false)) return false;
                lookups.put(use,name);
                continue;
            }
            if (!positioned || arity!=1 && (arity!=2 || !"getObject".equals(method))) return false;
            Expression selector=innerGroup(use.getArgument(0));
            if (selector==null) return false;
            String label=stableString(selector);
            if (selector.isMethodCallExpr() && inlineColumnLookup(selector.asMethodCallExpr(),use))
                label=stableString(selector.asMethodCallExpr().getArgument(0));
            if (label==null && !lookups.isEmpty()) label=resultLabel(selector,lookups);
            int ordinal=label==null?resolvedIndex(selector):0;
            if (label==null && ordinal<1) return false;
            // An ignored wasNull() return cannot distinguish a SQL NULL from zero.
            // A constructor has already consumed the primitive before a later
            // wasNull() can run. Only a typed boxed read carries a null into it.
            boolean observesNull=!(valueOwner(use) instanceof ObjectCreationExpr) &&
                    i+1<reads.size() && paths.observesNull(use,reads.get(i+1));
            if (arity==2) {
                String type=requestedResultType(use);
                if (type==null || !plan.verifiesResultRead(ordinal,label,MapperXml.resultGetter(type),boxedReceiver(use,type,nullableMapper)))
                    return false;
            } else if (!plan.verifiesResultRead(ordinal,label,method,observesNull)) return false;
            hasValue=true;
        }
        return !rowMapper || hasValue;
    }

    private static boolean inlineColumnLookup(MethodCallExpr lookup) {
        Node owner=valueOwner(lookup);
        return owner instanceof MethodCallExpr && inlineColumnLookup(lookup,(MethodCallExpr)owner);
    }

    private static boolean inlineColumnLookup(MethodCallExpr lookup,MethodCallExpr read) {
        if (!lookup.getNameAsString().equals("findColumn") || lookup.getArguments().size()!=1 ||
                !read.getNameAsString().startsWith("get") || read.getArguments().isEmpty() ||
                innerGroup(read.getArgument(0))!=lookup) return false;
        Expression receiver=innerGroup(lookup.getScope().orElse(null));
        return receiver instanceof NameExpr && receiver.equals(innerGroup(read.getScope().orElse(null)));
    }

    // Only an index obtained from this exact ResultSet may stand for a label.
    // Reaching definitions must agree even if the index was copied locally.
    private String resultLabel(Expression selector,Map<Expression,String> lookups) {
        if (selector.isMethodCallExpr()) return lookups.get(selector);
        MethodDeclaration method=ancestor(selector,MethodDeclaration.class).orElse(null);
        if (method==null) return null;
        MethodScope scope=scopes.computeIfAbsent(method,MethodScope::new);
        Deque<Expression> pending=new ArrayDeque<>();
        pending.push(selector);
        String label=null;
        int budget=128;
        while (!pending.isEmpty()) {
            if (--budget<0) return null;
            Expression next=pending.pop();
            if (next.isEnclosedExpr()) pending.push(next.asEnclosedExpr().getInner());
            else if (next.isNameExpr()) {
                String name=next.asNameExpr().getNameAsString();
                List<VariableDeclarator> locals=scope.variables.getOrDefault(name,Collections.emptyList());
                if (locals.size()!=1 || scope.parameters.containsKey(name)) return null;
                VariableDeclarator local=locals.get(0);
                if (!local.getType().isVarType() && !"int".equals(local.getTypeAsString())) return null;
                List<Expression> origins=scalarOrigins(next.asNameExpr(),local,scope);
                if (origins.isEmpty() || origins.size()>budget) return null;
                pending.addAll(origins);
            } else {
                String origin=lookups.get(next);
                if (origin==null || label!=null && !label.equals(origin)) return null;
                label=origin;
            }
        }
        return label;
    }

    private static boolean exitsOnMissingRow(MethodCallExpr next,BlockStmt block) {
        Node condition=next;
        boolean negated=false;
        Node parent=condition.getParentNode().orElse(null);
        while (parent instanceof EnclosedExpr || parent instanceof UnaryExpr &&
                ((UnaryExpr)parent).getOperator()==UnaryExpr.Operator.LOGICAL_COMPLEMENT) {
            if (parent instanceof UnaryExpr) negated=!negated;
            condition=parent;
            parent=condition.getParentNode().orElse(null);
        }
        if (!negated || !(parent instanceof IfStmt) || parent.getParentNode().orElse(null)!=block) return false;
        IfStmt guard=(IfStmt)parent;
        if (guard.getCondition()!=condition || guard.getElseStmt().isPresent()) return false;
        Statement exit=guard.getThenStmt();
        if (exit.isBlockStmt()) {
            BlockStmt body=exit.asBlockStmt();
            if (body.getStatements().size()!=1) return false;
            exit=body.getStatement(0);
        }
        return exit.isReturnStmt() || exit.isThrowStmt();
    }

    private static Node nullSignalConsumer(MethodCallExpr call,boolean restore) {
        if (!"wasNull".equals(call.getNameAsString()) || !call.getArguments().isEmpty()) return null;
        Node value=call;
        boolean negate=false;
        Node parent=value.getParentNode().orElse(null);
        while (parent instanceof EnclosedExpr || parent instanceof UnaryExpr &&
                ((UnaryExpr)parent).getOperator()==UnaryExpr.Operator.LOGICAL_COMPLEMENT) {
            if (parent instanceof UnaryExpr) negate=!negate;
            value=parent;
            parent=parent.getParentNode().orElse(null);
        }
        if (restore && parent instanceof ConditionalExpr) {
            ConditionalExpr choice=(ConditionalExpr)parent;
            if (choice.getCondition()!=value || !innerGroup(negate?choice.getElseExpr():choice.getThenExpr()).isNullLiteralExpr() ||
                    !innerGroup(negate?choice.getThenExpr():choice.getElseExpr()).isNameExpr()) return null;
            value=outerGroup(choice);
            parent=value.getParentNode().orElse(null);
            if (parent instanceof VariableDeclarator && !((VariableDeclarator)parent).getType().isPrimitiveType()) return parent;
            if (!(parent instanceof ReturnStmt)) return null;
            for (Node context=parent;context!=null;context=context.getParentNode().orElse(null)) {
                if (context instanceof MethodDeclaration)
                    return ((MethodDeclaration)context).getType().isPrimitiveType()?null:parent;
                if (context instanceof LambdaExpr) return parent;
            }
            return null;
        }
        if (parent instanceof IfStmt && ((IfStmt)parent).getCondition()==value) return parent;
        if (parent instanceof VariableDeclarator && ((VariableDeclarator)parent).getInitializer().orElse(null)==value) return parent;
        return parent instanceof ReturnStmt?parent:null;
    }

    // A nullable JDBC result may pass through several boxed locals before
    // Java unboxes it. Follow declaration identities, never names alone.
    private boolean preservesLocalNull(VariableDeclarator origin,LambdaExpr nullableMapper) {
        MethodDeclaration method=ancestor(origin,MethodDeclaration.class).orElse(null);
        if (method==null) return false;
        MethodScope scope=scopes.computeIfAbsent(method,MethodScope::new);
        Set<VariableDeclarator> seen=Collections.newSetFromMap(new IdentityHashMap<>());
        Deque<VariableDeclarator> pending=new ArrayDeque<>();
        pending.push(origin);
        int visited=0;
        while (!pending.isEmpty()) {
            VariableDeclarator slot=pending.pop();
            if (!seen.add(slot)) continue;
            String name=slot.getNameAsString();
            for (NameExpr use:scope.uses.getOrDefault(name,Collections.emptyList())) {
                if ((visited++&255)==0) SqlEngine.checkAnalysisCancellation();
                if (start(use)<=start(slot)) continue;
                Node receiver=valueOwner(use);
                if (receiver instanceof AssignExpr && innerGroup(((AssignExpr)receiver).getTarget())==use &&
                        ((AssignExpr)receiver).getOperator()==AssignExpr.Operator.ASSIGN) continue;
                if (receiver instanceof BinaryExpr) {
                    BinaryExpr expression=(BinaryExpr)receiver;
                    if ((expression.getOperator()==BinaryExpr.Operator.EQUALS ||
                            expression.getOperator()==BinaryExpr.Operator.NOT_EQUALS) &&
                            (innerGroup(expression.getLeft()).isNullLiteralExpr() ||
                             innerGroup(expression.getRight()).isNullLiteralExpr())) continue;
                }
                Node declaration=referenceDeclaration(use,use);
                if (declaration==null) return false;
                if (declaration!=slot || Boolean.FALSE.equals(nullGuard(use))) continue;
                // Reference casts and null-valued arms may still feed a primitive
                // destination. Numeric conditional promotion unboxes earlier.
                Expression source=outerGroup(use);
                while (receiver instanceof CastExpr || receiver instanceof ConditionalExpr) {
                    if (receiver instanceof CastExpr) {
                        if (((CastExpr)receiver).getType().isPrimitiveType()) return false;
                    } else {
                        ConditionalExpr choice=(ConditionalExpr)receiver;
                        if (choice.getCondition()==source) return false;
                        Expression other=innerGroup(choice.getThenExpr()==source?choice.getElseExpr():choice.getThenExpr());
                        if (other==null || !other.isNullLiteralExpr()) return false;
                    }
                    source=outerGroup((Expression)receiver);
                    receiver=source.getParentNode().orElse(null);
                }
                if (receiver instanceof VariableDeclarator) {
                    VariableDeclarator alias=(VariableDeclarator)receiver;
                    if (alias.getType().isPrimitiveType()) return false;
                    pending.push(alias);
                } else if (receiver instanceof AssignExpr) {
                    AssignExpr assignment=(AssignExpr)receiver;
                    Node target=referenceDeclaration(assignment.getTarget(),assignment);
                    if (assignment.getOperator()!=AssignExpr.Operator.ASSIGN || !(target instanceof VariableDeclarator) ||
                            ((VariableDeclarator)target).getType().isPrimitiveType() ||
                            !(outerGroup(assignment).getParentNode().orElse(null) instanceof ExpressionStmt)) return false;
                    pending.push((VariableDeclarator)target);
                } else if (receiver instanceof ReturnStmt) {
                    Node owner=receiver;
                    while (owner!=method && owner!=nullableMapper) {
                        if (owner==null || owner instanceof LambdaExpr || owner instanceof TypeDeclaration<?>) return false;
                        owner=owner.getParentNode().orElse(null);
                    }
                    if (owner==null || owner==method && method.getType().isPrimitiveType()) return false;
                } else if (receiver instanceof BinaryExpr) {
                    BinaryExpr binary=(BinaryExpr)receiver;
                    Expression other=innerGroup(binary.getLeft()==source?binary.getRight():binary.getLeft());
                    if (other==null) return false;
                    if (binary.getOperator()==BinaryExpr.Operator.PLUS && other.isStringLiteralExpr()) continue;
                    if (binary.getOperator()!=BinaryExpr.Operator.EQUALS &&
                            binary.getOperator()!=BinaryExpr.Operator.NOT_EQUALS) return false;
                    if (other.isNullLiteralExpr()) continue;
                    Node operand=referenceDeclaration(other,use);
                    if (operand instanceof VariableDeclarator && !((VariableDeclarator)operand).getType().isPrimitiveType() &&
                            !((VariableDeclarator)operand).getType().isVarType()) continue;
                    if (operand instanceof Parameter && !((Parameter)operand).getType().isPrimitiveType()) continue;
                    return false;
                } else if (receiver instanceof UnaryExpr || receiver instanceof IfStmt ||
                        receiver instanceof SwitchStmt || receiver instanceof WhileStmt || receiver instanceof DoStmt ||
                        receiver instanceof ForStmt || receiver instanceof ArrayAccessExpr ||
                        receiver instanceof MethodCallExpr && ((MethodCallExpr)receiver).getScope().orElse(null)==source)
                    return false;
            }
        }
        return true;
    }

    private boolean boxedReceiver(MethodCallExpr call,String type) {
        return boxedReceiver(call,type,null);
    }

    private boolean boxedReceiver(MethodCallExpr call,String type,LambdaExpr nullableMapper) {
        Node parent=valueOwner(call);
        if (nullableMapper!=null && (parent==nullableMapper || parent instanceof ReturnStmt &&
                ancestor(parent,LambdaExpr.class).orElse(null)==nullableMapper)) return true;
        if (parent instanceof ObjectCreationExpr)
            return verifiedResultConstructors.contains((ObjectCreationExpr)parent);
        String receiver;
        if (parent instanceof VariableDeclarator) {
            VariableDeclarator variable=(VariableDeclarator)parent;
            if (!preservesLocalNull(variable,nullableMapper)) return false;
            if (variable.getType().isVarType()) return true;
            receiver=variable.getType().asString();
        } else if (parent instanceof ReturnStmt) {
            Node owner=parent;
            while (!(owner instanceof MethodDeclaration)) {
                owner=owner.getParentNode().orElse(null);
                if (owner==null || owner instanceof LambdaExpr || owner instanceof TypeDeclaration<?>) return false;
            }
            receiver=((MethodDeclaration)owner).getType().asString();
        } else return false;
        String resolved=receiverType(receiver);
        if (type.equals(resolved) || "java.lang.Object".equals(resolved)) return true;
        return "java.lang.Number".equals(resolved) && ("java.lang.Float".equals(type) || "java.lang.Double".equals(type) ||
                "java.lang.Byte".equals(type) || "java.lang.Short".equals(type) ||
                "java.lang.Integer".equals(type) || "java.lang.Long".equals(type) || "java.math.BigDecimal".equals(type));
    }

    private final transient Set<ObjectCreationExpr> verifiedResultConstructors=Collections.newSetFromMap(new IdentityHashMap<>());

    /** Match each JDBC getter to its own constructor position. Do not infer
     * boxing from another overload or a same-named class outside this file. */
    private boolean resultConstructor(ObjectCreationExpr creation,Expression receiver) {
        if (verifiedResultConstructors.contains(creation)) return true;
        if (creation.getAnonymousClassBody().isPresent() || creation.getScope().isPresent() ||
                creation.getArguments().isEmpty() || creation.getArguments().size()>256) return false;
        List<TypeDeclaration<?>> candidates=declaredTypes.get(dtoType(creation));
        if (candidates==null || candidates.size()!=1) return false;
        List<String> types=new ArrayList<>();
        for (Expression argument:creation.getArguments()) {
            Expression raw=innerGroup(argument);
            if (!(raw instanceof MethodCallExpr)) return false;
            MethodCallExpr getter=raw.asMethodCallExpr();
            if (!receiver.equals(innerGroup(getter.getScope().orElse(null)))) return false;
            String type;
            if (getter.getArguments().size()==1) {
                type=directGetterType(getter.getNameAsString());
                if (type==null) return false;
            } else {
                type=requestedResultType(getter);
                if (type==null) return false;
            }
            types.add(type);
        }
        if (!types.equals(resultSignature(candidates.get(0),types))) return false;
        verifiedResultConstructors.add(creation);
        return true;
    }

    // Primitive reads still require a non-null value at the selected column.
    // Boxing after getInt, for example, cannot recover a lost SQL NULL.
    private static String directGetterType(String method) {
        switch (method) {
            case "getBoolean": return "boolean";
            case "getFloat": return "float";
            case "getDouble": return "double";
            case "getByte": return "byte";
            case "getShort": return "short";
            case "getInt": return "int";
            case "getLong": return "long";
            case "getString": case "getNString": return "java.lang.String";
            case "getBytes": return "byte[]";
            case "getBigDecimal": return "java.math.BigDecimal";
            case "getDate": return "java.sql.Date";
            case "getTime": return "java.sql.Time";
            case "getTimestamp": return "java.sql.Timestamp";
            default: return null;
        }
    }

    private String requestedResultType(MethodCallExpr call) {
        if (!"getObject".equals(call.getNameAsString()) || call.getArguments().size()!=2) return null;
        String type=resultClassName(call.getArgument(1));
        return type!=null && typedResultGetter(type)!=null?type:null;
    }

    private static String typedResultGetter(String type) {
        switch (type) {
            case "java.time.LocalDate": case "java.time.LocalDateTime": case "java.time.LocalTime":
            case "java.lang.Byte": case "java.lang.Short": case "java.lang.Integer": case "java.lang.Long":
            case "java.lang.Float": case "java.lang.Double":
            case "java.lang.Boolean": case "java.math.BigDecimal": case "java.lang.String": case "byte[]":
            case "java.sql.Timestamp": case "java.sql.Date": case "java.sql.Time":
                return MapperXml.resultGetter(type);
            default: return null;
        }
    }

    private final transient Map<MethodCallExpr,List<MethodCallExpr>> keyReads=new IdentityHashMap<>();

    private boolean verifiedKeyReads(MethodCallExpr request,SqlPlan result) {
        List<MethodCallExpr> reads=keyReads.get(request);
        if (reads==null) return true;
        if (request.getArgument(1).isFieldAccessExpr() &&
                "NO_GENERATED_KEYS".equals(request.getArgument(1).asFieldAccessExpr().getNameAsString())) return false;
        boolean positioned=false,read=false;
        for (int i=0;i<reads.size();i++) {
            MethodCallExpr use=reads.get(i);
            String method=use.getNameAsString();
            if (method.equals("next") && !positioned && use.getArguments().isEmpty()) {
                positioned=true;
                continue;
            }
            if (method.equals("close") && i==reads.size()-1 && use.getArguments().isEmpty()) break;
            if (method.equals("wasNull") && read && use.getArguments().isEmpty()) continue;
            if (!positioned || use.getArguments().isEmpty()) return false;
            Expression selector=use.getArgument(0);
            String label=stableString(selector);
            if (label==null && resolvedIndex(selector)!=1) return false;
            if (use.getArguments().size()!=1) {
                String type=requestedResultType(use);
                if (type==null || !result.verifiesKeyRead(label,MapperXml.resultGetter(type))) return false;
            } else if (!result.verifiesKeyRead(label,method)) return false;
            read=true;
        }
        return read;
    }

    private List<BindContract> setterTypes(MethodCallExpr prepare) {
        Map<MethodCallExpr,SetterPath> branches=new IdentityHashMap<>();
        List<MethodCallExpr> uses=localCalls(prepare,false,null,branches);
        if (uses==null) {
            Node owner=valueOwner(prepare);
            if (owner instanceof VariableDeclarator || owner instanceof AssignExpr) return null;
            if (!(owner instanceof MethodCallExpr)) return Collections.emptyList();
            MethodCallExpr direct=(MethodCallExpr)owner;
            if (innerGroup(direct.getScope().orElse(null))!=prepare) return Collections.emptyList();
            // No local variable is required for prepareStatement(sql).executeQuery().
            // Reuse the ordinary execution snapshot and ResultSet consumer checks.
            if (!terminal(direct,false)) return null;
            uses=Collections.singletonList(direct);
        }
        for (int i=0;i<uses.size();i++) {
            MethodCallExpr use=uses.get(i);
            if (!use.getNameAsString().equals("getGeneratedKeys")) continue;
            if (prepare.getArguments().size()!=2 || i==0 || !use.getArguments().isEmpty() ||
                    !Arrays.asList("executeUpdate","executeLargeUpdate","execute").contains(uses.get(i-1).getNameAsString()) ||
                    i+2<uses.size() || i+1<uses.size() && !"close".equals(uses.get(i+1).getNameAsString())) return null;
            List<MethodCallExpr> reads=localCalls(use,false,null,null);
            if (reads==null || reads.isEmpty()) return null;
            keyReads.put(prepare,reads);
            uses.remove(i);
            break;
        }
        indexCursors(prepare,uses,branches);
        return executionBindings(prepare,uses,false,null,branches);
    }

    private static final String SPRING_PARAMETERS="org.springframework.jdbc.core.namedparam.MapSqlParameterSource";

    private static final Set<String> SPRING_OPERATIONS=new HashSet<>(Arrays.asList(
            "query","queryForObject","queryForList","queryForMap","queryForRowSet","update","batchUpdate"));

    private static boolean namedSpring(String type) {
        return type.equals("org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate") ||
                type.equals("org.springframework.jdbc.core.namedparam.NamedParameterJdbcOperations");
    }

    // Cache only source positions. A different SQL statement can assign a
    // different slot number to the same named value.
    // Only an unconditional reset dominates the consumer. Branch-local clears
    // stay in SetterPath so both outgoing bindings must still agree.
    private static boolean clearsMap(Statement statement,String name) {
        if (!statement.isExpressionStmt()) return false;
        Expression expression=statement.asExpressionStmt().getExpression();
        if (!expression.isMethodCallExpr()) return false;
        MethodCallExpr call=expression.asMethodCallExpr();
        Expression owner=call.getScope().orElse(null);
        return owner instanceof NameExpr && owner.asNameExpr().getNameAsString().equals(name) &&
                call.getNameAsString().equals("clear") && call.getArguments().isEmpty();
    }

    private static final class SpringWrites {
        final List<Statement> statements=new ArrayList<>();
        final NavigableMap<Integer,Integer> resets=new TreeMap<>();
    }

    private SpringWrites springWrites(MethodScope scope,VariableDeclarator variable,Node block,NameExpr batchRow) {
        if (batchRow==null && scope.springWrites.containsKey(variable)) return scope.springWrites.get(variable);
        SpringWrites history=new SpringWrites();
        List<Statement> writes=history.statements;
        if (batchRow==null) scope.springWrites.put(variable,null);
        Set<Statement> visited=Collections.newSetFromMap(new IdentityHashMap<Statement,Boolean>());
        for (NameExpr use:scope.uses.getOrDefault(variable.getNameAsString(),Collections.emptyList())) {
            Node parent=use.getParentNode().orElse(null);
            // Every direct occurrence of the same variable in this one
            // non-escaping array observes its state at batch execution.
            if (batchRow!=null && parent instanceof ArrayInitializerExpr &&
                    parent==batchRow.getParentNode().orElse(null) && start(use)>start(variable) &&
                    ancestor(use,BlockStmt.class).orElse(null)==block &&
                    referenceDeclaration(use,use)==variable) continue;
            if (!(parent instanceof MethodCallExpr) || start(use)<=start(variable)) return null;
            MethodCallExpr method=(MethodCallExpr)parent;
            if (method.getScope().orElse(null)!=use) {
                if (method.getArguments().size()<2 || method.getArgument(1)!=use ||
                        !SPRING_OPERATIONS.contains(method.getNameAsString()) ||
                        !namedSpring(receiverType(method)) || ancestor(method,BlockStmt.class).orElse(null)!=block)
                    return null;
                for (Node owner=method;owner!=block;owner=owner.getParentNode().orElse(null))
                    if (owner==null || owner instanceof LambdaExpr || owner instanceof ForStmt ||
                            owner instanceof ForEachStmt || owner instanceof WhileStmt || owner instanceof DoStmt) return null;
                continue;
            }
            Node statement=chain(method,null).getParentNode().orElse(null);
            if (!(statement instanceof ExpressionStmt)) return null;
            Statement top=setterStatement((ExpressionStmt)statement,block);
            if (top==null) return null;
            if (visited.add(top)) writes.add(top);
        }
        writes.sort(Comparator.comparingInt(this::start));
        for (int i=0;i<writes.size();i++) {
            Statement write=writes.get(i);
            if (clearsMap(write,variable.getNameAsString())) history.resets.put(start(write),i+1);
        }
        if (batchRow==null) scope.springWrites.put(variable,history);
        return history;
    }

    private boolean mutableParameterMap(Expression expression) {
        if (!(expression instanceof ObjectCreationExpr)) return false;
        ObjectCreationExpr map=expression.asObjectCreationExpr();
        if (map.getScope().isPresent() || map.getAnonymousClassBody().isPresent()) return false;
        String type=resolvedType(map.getType().getNameWithScope());
        return "java.util.HashMap".equals(type) || "java.util.LinkedHashMap".equals(type);
    }

    private boolean springMap(Expression source,MapperBindings markers,java.util.function.BiConsumer<Integer,BindContract> write) {
        source=singleUseSource(source);
        if (!(source instanceof MethodCallExpr)) return false;
        MethodCallExpr factory=source.asMethodCallExpr();
        Factory kind=mapFactory(factory);
        if (kind==null) return false;
        MapInputs map=mapEntries(factory,kind,new int[]{256});
        if (map==null) return false;
        for (Map.Entry<String,Expression> field:map.fields.entrySet()) {
            int slot=markers.slot(":"+field.getKey());
            BindContract value=springValue(field.getValue());
            if (!markers.validArgument(slot,value)) return false;
            write.accept(slot,value);
        }
        return true;
    }

    // Preserve the initializer's evaluation site. Uses beyond the consumer
    // include escapes, mutations through array slots and aliases.
    private VariableDeclarator singleUseLocal(NameExpr use) {
        return singleUseLocal(use,false);
    }

    private VariableDeclarator singleUseLocal(NameExpr use,boolean batchElement) {
        Node declaration=referenceDeclaration(use,use);
        MethodDeclaration method=ancestor(use,MethodDeclaration.class).orElse(null);
        if (!(declaration instanceof VariableDeclarator) || method==null) return null;
        VariableDeclarator local=(VariableDeclarator)declaration;
        MethodScope scope=scopes.computeIfAbsent(method,MethodScope::new);
        List<NameExpr> uses=scope.uses.getOrDefault(local.getNameAsString(),Collections.emptyList());
        if (!local.getInitializer().isPresent() || uses.isEmpty()) return null;
        if (uses.size()!=1 || uses.get(0)!=use) {
            Node batch=use.getParentNode().orElse(null);
            if (!batchElement || uses.size()>256 ||
                    !(batch instanceof ArrayInitializerExpr || batch instanceof MethodCallExpr)) return null;
            for (NameExpr item:uses)
                if (item.getParentNode().orElse(null)!=batch || referenceDeclaration(item,item)!=local ||
                        batch instanceof MethodCallExpr && ((MethodCallExpr)batch).getScope().orElse(null)==item)
                    return null;
        }
        List<Expression> origins=scalarOrigins(use,local,scope);
        return origins.size()==1 && origins.get(0)==local.getInitializer().get()?local:null;
    }

    private Expression singleUseSource(Expression value) {
        if (!(value instanceof NameExpr)) return value;
        VariableDeclarator variable=singleUseLocal(value.asNameExpr());
        return variable==null?null:variable.getInitializer().orElse(null);
    }

    private BindContract springValue(Expression value) {
        value=singleUseSource(value);
        if (!(value instanceof ObjectCreationExpr)) return null;
        ObjectCreationExpr wrapper=value.asObjectCreationExpr();
        int count=wrapper.getArguments().size();
        if (wrapper.getAnonymousClassBody().isPresent() || wrapper.getScope().isPresent() || count!=2 && count!=3 ||
                !"org.springframework.jdbc.core.SqlParameterValue".equals(sourceType(wrapper,wrapper.getType().getNameWithScope())))
            return null;
        if (count==2) return springTyped(wrapper.getArgument(1),wrapper.getArgument(0));
        // Distinguish (type, scale, value) from (type, typeName, value).
        // A declared scale does not prove the Java value was rounded to it.
        Integer scale=nonNegativeInt(wrapper.getArgument(1));
        if (scale==null || scale>38) return null;
        return springTyped(wrapper.getArgument(2),wrapper.getArgument(0),scale);
    }

    private BindContract springTyped(Expression value,Expression declaration) {
        return springTyped(value,declaration,null);
    }

    private BindContract springTyped(Expression value,Expression declaration,Integer scale) {
        JDBCType type=declaredJdbcType(declaration,false);
        if (type==null || scale!=null && !BindContract.fixedPoint(type)) return null;
        return typedObject(value,type,scale);
    }

    // An explicit JDBC type supplies the handler for a Java null. An
    // untyped setObject, or a primitive setter that unboxes the same value,
    // must not inherit that evidence.
    private BindContract typedObject(Expression value,JDBCType type,Integer scale) {
        if (value.isNullLiteralExpr()) return BindContract.sqlNull(type);
        if (type==JDBCType.VARCHAR || type==JDBCType.NVARCHAR) return characterSetter(value,type);
        if (type==JDBCType.TIME || type==JDBCType.DATE || type==JDBCType.TIMESTAMP)
            return new CivilFlow(type).read(value,0);
        if (type==JDBCType.VARBINARY) return new ByteArrayFlow().read(value,0);
        if (BindContract.fixedPoint(type)) {
            BindContract number=decimalArgument(value,DecimalUse.TYPED_SETTER,scale);
            return number==null?null:number.decimalHandler(type);
        }
        if (Integral.domain(type)==null) return null;
        Integral argument=integral(value,0);
        if (argument!=null) return argument.type==type?argument.bind(type):null;
        return integralReference(value,type);
    }

    // A mapper receives the boxed reference, just like a typed setObject.
    // Never propagate nullable evidence to a primitive setter or arithmetic operand.
    private BindContract integralReference(Expression value,JDBCType type) {
        return new ContractFlow(type,MapperBindings.jdbcReceiver(type.name(),false)) {
            private final IntegralFlow numbers=new IntegralFlow();
            @Override BindContract evaluate(Expression expr,int depth) {
                if (expr.isConditionalExpr()) {
                    ConditionalExpr choice=expr.asConditionalExpr();
                    // Equal wrapper types retain reference semantics. A mixed
                    // primitive/reference pair may unbox before reaching JDBC.
                    Expression yes=innerGroup(choice.getThenExpr()),no=innerGroup(choice.getElseExpr());
                    if (!yes.isNullLiteralExpr() && !no.isNullLiteralExpr()) {
                        String wrapper=MapperSymbol.ValueType.setter(declared).name();
                        if (!wrapper.equals(argumentType(yes)) || !wrapper.equals(argumentType(no)))
                            return input(expr,depth);
                    }
                }
                return super.evaluate(expr,depth);
            }
            @Override BindContract input(Expression expr,int depth) {
                Integral number=numbers.read(expr,depth);
                return number==null || numbers.mayThrow || numbers.limited() || number.type!=declared?
                        null:number.bind(declared);
            }
        }.read(value,0);
    }

    private List<BindContract> positionalSpring(MethodCallExpr call) {
        int size=call.getArguments().size();
        if (size==1) return Collections.emptyList();
        String method=call.getNameAsString();
        if (method.equals("batchUpdate")) {
            if (size>3) return null;
            Expression rows=singleUseSource(call.getArgument(1));
            if (!(rows instanceof MethodCallExpr)) return null;
            MethodCallExpr list=rows.asMethodCallExpr();
            if (!list.getScope().isPresent() || list.getArguments().isEmpty() || list.getArguments().size()>256)
                return null;
            String factory=staticType(list.getScope().get())+"."+list.getNameAsString();
            if (!factory.equals("java.util.List.of") && !factory.equals("java.util.Arrays.asList") &&
                    !factory.equals("java.util.Collections.singletonList")) return null;
            boolean singleton=factory.endsWith(".singletonList");
            if (singleton && list.getArguments().size()!=1) return null;
            List<Expression> batch=list.getArguments();
            boolean matrix=false;
            if (!singleton && batch.size()==1) {
                // Object[][] supplies the factory's varargs array. A lone
                // Object[] is not a row without an explicit element type.
                SpringArray rowsArray=springArray(batch.get(0),2);
                if (rowsArray!=null) {
                    batch=rowsArray.valuesOf("java.lang.Object");
                    if (batch==null || batch.isEmpty() || batch.size()>256) return null;
                    matrix=true;
                } else if (!list.getTypeArguments().isPresent()) return null;
            }
            List<Expression> types=size==3?arrayValues(call.getArgument(2),"int"):null;
            if (size==3 && types==null) return null;
            List<BindContract> merged=null;
            for (Expression row:batchInputs(batch)) {
                if (row==null) return null;
                List<Expression> values=matrix && row.isArrayInitializerExpr()?
                        row.asArrayInitializerExpr().getValues():arrayValues(row,"java.lang.Object",true);
                merged=mergeBindings(merged,positionalRow(values,types));
                if (merged==null) return null;
            }
            executionCounts.put(call,batch.size());
            return merged;
        }
        if (!method.equals("update") && !method.equals("queryForList") && !method.equals("queryForMap") &&
                !method.equals("queryForRowSet") && !method.equals("queryForObject") && !method.equals("query"))
            return null;
        Expression first=call.getArgument(1);
        boolean needsConsumer=method.equals("query") || method.equals("queryForObject");
        SpringArray array=springArray(first);
        if (array!=null) {
            int end=size;
            if (needsConsumer || method.equals("queryForList") && call.getArgument(size-1).isClassExpr()) end--;
            if (end<2 || end>3) return null;
            List<Expression> types=end==3?arrayValues(call.getArgument(2),"int"):null;
            if (end==3 && types==null) return null;
            return positionalRow(array.valuesOf("java.lang.Object"),types);
        }
        int start=needsConsumer || method.equals("queryForList") && first.isClassExpr()?2:1;
        if (size==start+1) {
            SpringArray arguments=springArray(call.getArgument(start));
            if (arguments!=null) return positionalRow(arguments.valuesOf("java.lang.Object"),null);
        }
        return positionalRow(call.getArguments().subList(start,size),null);
    }

    private static final class SpringArray {
        final String component;
        final List<Expression> values;
        SpringArray(String component,List<Expression> values) {
            this.component=component;
            this.values=values;
        }
        List<Expression> valuesOf(String expected) {
            return expected.equals(component)?values:null;
        }
    }

    private String arrayComponent(Node place,String type) {
        if ("int".equals(type)) return type;
        if ("Object".equals(type) && !localTypeNames.contains(type)) return receiverType(type);
        return sourceType(place,type);
    }

    private List<Expression> arrayValues(Expression expression,String component) {
        return arrayValues(expression,component,false);
    }

    private List<Expression> arrayValues(Expression expression,String component,boolean batchElement) {
        SpringArray array=springArray(expression,1,batchElement);
        return array==null?null:array.valuesOf(component);
    }

    private SpringArray springArray(Expression argument) {
        return springArray(argument,1);
    }

    private SpringArray springArray(Expression argument,int dimensions) {
        return springArray(argument,dimensions,false);
    }

    private SpringArray springArray(Expression argument,int dimensions,boolean batchElement) {
        if (argument==null) return null;
        String component=null;
        if (argument.isNameExpr()) {
            VariableDeclarator local=singleUseLocal(argument.asNameExpr(),batchElement);
            if (local==null) return null;
            if (local.getType().isArrayType()) {
                com.github.javaparser.ast.type.Type type=local.getType();
                for (int i=0;i<dimensions;i++) {
                    if (!type.isArrayType()) return null;
                    type=type.asArrayType().getComponentType();
                }
                if (type.isArrayType()) return null;
                component=arrayComponent(local,type.asString());
            }
            else if (!local.getType().isVarType()) return null;
            argument=local.getInitializer().orElse(null);
        }
        if (argument==null) return null;
        if (argument.isArrayCreationExpr()) {
            ArrayCreationExpr array=argument.asArrayCreationExpr();
            if (array.getLevels().size()!=dimensions || array.getLevels().stream().anyMatch(level->level.getDimension().isPresent()) ||
                    !array.getInitializer().isPresent()) return null;
            component=arrayComponent(array,array.getElementType().asString());
            argument=array.getInitializer().get();
        }
        if (!argument.isArrayInitializerExpr()) return null;
        return new SpringArray(component,argument.asArrayInitializerExpr().getValues());
    }

    private List<BindContract> positionalRow(List<Expression> values,List<Expression> types) {
        if (values==null || values.size()>1024 || types!=null && types.size()!=values.size()) return null;
        List<BindContract> row=new ArrayList<>(values.size());
        for (int i=0;i<values.size();i++) {
            BindContract slot=types==null?springValue(values.get(i)):springTyped(values.get(i),types.get(i));
            if (slot==null) return null;
            row.add(slot);
        }
        return row;
    }

    // A row array can contain the same reference more than once. Its
    // declaration is shared only within this call. Row count stays physical.
    private List<Expression> batchInputs(List<Expression> rows) {
        Set<Node> seen=Collections.newSetFromMap(new IdentityHashMap<Node,Boolean>());
        List<Expression> inputs=new ArrayList<>(rows.size());
        for (Expression row:rows) {
            SqlEngine.checkAnalysisCancellation();
            Node declaration=row!=null && row.isNameExpr()?referenceDeclaration(row,row):null;
            if (!(declaration instanceof VariableDeclarator) || seen.add(declaration)) inputs.add(row);
        }
        return inputs;
    }

    private List<BindContract> springArguments(MethodCallExpr call,MapperBindings markers) {
        if (!markers.hasParameters()) return Collections.emptyList();
        if (call.getArguments().size()<2) return null;
        Expression argument=call.getArgument(1);
        if (!call.getNameAsString().equals("batchUpdate")) return springRow(call,argument,markers);
        if (call.getArguments().size()!=2) return null;
        SpringArray batch=springArray(argument);
        if (batch==null) return null;
        String component=batch.component;
        boolean maps="java.util.Map".equals(component);
        if (!maps && !SPRING_PARAMETERS.equals(component) &&
                !"org.springframework.jdbc.core.namedparam.SqlParameterSource".equals(component)) return null;
        List<Expression> rows=batch.values;
        if (rows.isEmpty() || rows.size()>256) return null;
        List<BindContract> joined=null;
        for (Expression row:batchInputs(rows)) {
            if (row==null) return null;
            List<BindContract> values;
            if (maps && !row.isNameExpr() && !mutableParameterMap(row)) {
                SortedMap<Integer,BindContract> slots=new TreeMap<>();
                if (!springMap(row,markers,slots::put)) return null;
                values=markers.orderedArguments(slots);
            } else {
                if (row.isMethodCallExpr() && !springMutation(row.asMethodCallExpr())) return null;
                values=springRow(call,row,markers);
            }
            joined=mergeBindings(joined,values,markers);
            if (joined==null) return null;
        }
        // Identical rows share a proof, never an execution.
        executionCounts.put(call,rows.size());
        return joined;
    }

    private boolean appliedHistory(SetterPath history,SortedMap<Integer,BindContract> slots,
                                   MapperBindings markers,Expression argument) {
        ExecutionRows rows=new ExecutionRows(markers);
        int[] remaining={SetterPath.MAX_WORK};
        if (history.apply(slots,rows,remaining)) return rows.ready();
        if (remaining[0]<0 && scalarLimit==null) scalarLimit=argument;
        return false;
    }

    private List<BindContract> springRow(MethodCallExpr call,Expression argument,MapperBindings markers) {
        SetterPath history=new SetterPath();
        Expression source=argument;
        boolean reset=false;
        if (argument.isNameExpr()) {
            Node declaration=referenceDeclaration(argument,call);
            if (!(declaration instanceof VariableDeclarator)) return null;
            VariableDeclarator variable=(VariableDeclarator)declaration;
            MethodDeclaration method=ancestor(variable,MethodDeclaration.class).orElse(null);
            Statement declared=ancestor(variable,Statement.class).orElse(null);
            if (method==null || !(declared instanceof ExpressionStmt) ||
                    !(declared.getParentNode().orElse(null) instanceof BlockStmt)) return null;
            Node block=declared.getParentNode().get();
            if (ancestor(call,BlockStmt.class).orElse(null)!=block) return null;
            MethodScope scope=scopes.computeIfAbsent(method,MethodScope::new);
            NameExpr batchRow=argument.getParentNode().orElse(null) instanceof ArrayInitializerExpr
                    ?argument.asNameExpr():null;
            source=variable.getInitializer().orElse(null);
            boolean map=mutableParameterMap(source);
            SpringWrites indexed=springWrites(scope,variable,block,batchRow);
            if (indexed==null) return null;
            List<Statement> writes=indexed.statements;
            int at=start(call);
            Map.Entry<Integer,Integer> last=map?indexed.resets.lowerEntry(at):null;
            int first=last==null?0:last.getValue();
            reset=first>0;
            for (int i=first;i<writes.size();i++) {
                Statement top=writes.get(i);
                if (start(top)>=at) break;
                if ((i&255)==0) SqlEngine.checkAnalysisCancellation();
                SetterPath path=setterArm(top,variable.getNameAsString(),ConsumerKind.SPRING_NAMED,markers,0,map);
                if (path==null) return null;
                history.steps.addAll(path.steps);
            }
        }
        SortedMap<Integer,BindContract> slots=new TreeMap<>();
        if (mutableParameterMap(source)) {
            ObjectCreationExpr map=source.asObjectCreationExpr();
            if (!reset && !map.getArguments().isEmpty() && (map.getArguments().size()!=1 ||
                    !springMap(map.getArgument(0),markers,slots::put))) return null;
            if (!appliedHistory(history,slots,markers,argument)) return null;
            return markers.orderedArguments(slots);
        }
        if (source instanceof MethodCallExpr && !springMutation(source.asMethodCallExpr()))
            return history.steps.isEmpty() && springMap(source,markers,slots::put)?markers.orderedArguments(slots):null;
        Deque<MethodCallExpr> fluent=new ArrayDeque<>();
        while (source instanceof MethodCallExpr) {
            MethodCallExpr setter=source.asMethodCallExpr();
            fluent.push(setter);
            source=setter.getScope().orElse(null);
        }
        if (!(source instanceof ObjectCreationExpr)) return null;
        ObjectCreationExpr creator=source.asObjectCreationExpr();
        if (creator.getAnonymousClassBody().isPresent() ||
                !SPRING_PARAMETERS.equals(sourceType(creator,creator.getType().getNameWithScope()))) return null;
        switch (creator.getArguments().size()) {
            case 0: break;
            case 1:
                if (!springMap(creator.getArgument(0),markers,slots::put)) return null;
                break;
            case 2:
                int index=namedSlot(creator.getArgument(0),markers);
                BindContract initial=springValue(creator.getArgument(1));
                if (!markers.validArgument(index,initial)) return null;
                slots.put(index,initial);
                break;
            default: return null;
        }
        for (MethodCallExpr setter:fluent)
            if (!springAssignment(setter,markers,slots::put)) return null;
        if (!appliedHistory(history,slots,markers,argument)) return null;
        return markers.orderedArguments(slots);
    }

    private static boolean springMutation(MethodCallExpr setter) {
        String method=setter.getNameAsString();
        return method.equals("addValue") || method.equals("addValues");
    }

    private boolean springAssignment(MethodCallExpr setter,MapperBindings markers,
                                     java.util.function.BiConsumer<Integer,BindContract> write) {
        if (!springMutation(setter)) return false;
        int size=setter.getArguments().size();
        if (setter.getNameAsString().equals("addValues"))
            return size==1 && springMap(setter.getArgument(0),markers,write);
        if (size<2 || size>3) return false;
        int slot=namedSlot(setter.getArgument(0),markers);
        BindContract value=bindArgument(setter);
        if (!markers.validArgument(slot,value)) return false;
        write.accept(slot,value);
        return true;
    }

    private int namedSlot(Expression key,MapperBindings markers) {
        String name=stableString(key);
        return name==null || name.isEmpty()?-1:markers.slot(":"+name);
    }

    private Set<String> queryPrefixes(Expression expression) {
        // Keep disjoint namespaces separate. A single unknown left edge
        // invalidates the entire restriction, including earlier alternatives.
        Set<String> prefixes=new TreeSet<>();
        Deque<Expression> pending=new ArrayDeque<>();
        pending.push(expression);
        int remaining=128;
        while (!pending.isEmpty()) {
            if (--remaining<0) return Collections.singleton("");
            Expression node=pending.pop();
            if (node.isEnclosedExpr()) {
                pending.push(node.asEnclosedExpr().getInner());
                continue;
            }
            if (node.isBinaryExpr() && node.asBinaryExpr().getOperator()==BinaryExpr.Operator.PLUS) {
                pending.push(node.asBinaryExpr().getLeft());
                continue;
            }
            String literal=constantName(node);
            if (literal!=null) {
                if (literal.isEmpty() || literal.length()>1024) return Collections.singleton("");
                prefixes.add(literal);
                if (prefixes.size()>32) return Collections.singleton("");
                continue;
            }
            List<Expression> arms=Collections.emptyList();
            if (choiceValue(node)) arms=allArms(node);
            else if (node.isNameExpr()) {
                NameExpr use=node.asNameExpr();
                MethodDeclaration method=ancestor(use,MethodDeclaration.class).orElse(null);
                if (method==null) return Collections.singleton("");
                MethodScope scope=scopes.computeIfAbsent(method,MethodScope::new);
                String name=use.getNameAsString();
                List<VariableDeclarator> locals=scope.variables.getOrDefault(name,Collections.emptyList());
                if (locals.size()==1 && !scope.parameters.containsKey(name) && stringDeclaration(locals.get(0)))
                    arms=scalarOrigins(use,locals.get(0),scope);
            }
            if (arms.isEmpty() || arms.size()>remaining-pending.size()) return Collections.singleton("");
            pending.addAll(arms);
        }
        return prefixes;
    }

    private Set<String> queryNames(Expression expression) {
        String name=constantName(expression);
        if (name!=null) return Collections.singleton(name);
        Set<String> names=new CharacterFlow().read(expression,0);
        if (names==null || names.isEmpty() || names.size()>32 || names.stream().anyMatch(
                value->value==null || value.isEmpty() || value.length()>1024)) return Collections.singleton("");
        return new TreeSet<>(names);
    }

    private String stableString(Expression key) {
        String constant=constantName(key);
        if (constant!=null) return constant;
        Set<String> values=new CharacterFlow().read(key,0);
        return values!=null && values.size()==1?values.iterator().next():null;
    }

    private static boolean jpaTerminal(MethodCallExpr call) {
        if (!call.getArguments().isEmpty()) return false;
        switch (call.getNameAsString()) {
            case "getResultList": case "getSingleResult": case "getSingleResultOrNull":
            case "getResultStream": case "executeUpdate": return true;
            default: return false;
        }
    }

    private List<MethodCallExpr> jpaUses(MethodCallExpr creation,MapperBindings markers,
                                         Map<MethodCallExpr,SetterPath> branches) {
        List<MethodCallExpr> uses=new ArrayList<>();
        MethodCallExpr tail=chain(creation,uses);
        // A terminal call changes the receiver to a result, stream or count.
        // Its downstream operations must not be interpreted as query setters.
        for (int i=0;i<uses.size();i++) if (jpaTerminal(uses.get(i)))
            return uses.subList(0,i+1);
        if (valueOwner(tail) instanceof VariableDeclarator) {
            List<MethodCallExpr> local=localCalls(tail,true,markers,branches);
            if (local==null) return null;
            uses.addAll(local);
        }
        return uses;
    }

    private List<BindContract> jpaParameterTypes(MethodCallExpr creation,MapperBindings markers) {
        Map<MethodCallExpr,SetterPath> branches=new IdentityHashMap<>();
        List<MethodCallExpr> uses=jpaUses(creation,markers,branches);
        return uses==null?null:executionBindings(creation,uses,true,markers,branches);
    }

    private void namedExecution(MethodCallExpr creation,MapperSymbol invocation) {
        Map<MethodCallExpr,SetterPath> branches=new IdentityHashMap<>();
        List<MethodCallExpr> uses=jpaUses(creation,null,branches);
        if (uses==null) return;
        if (!branches.isEmpty()) {
            List<BindContract> arguments=executionBindings(creation,uses,true,null,branches);
            ExecutionMode mode=executionModes.get(creation);
            if (mode!=null) invocation.nativeExecution(arguments==null?-1:arguments.size(),
                    mode==ExecutionMode.ROWS,mode==ExecutionMode.CONFLICT);
            return;
        }
        // An unresolved Java value can still have a proved positional slot.
        // Retain only the physical shape, never invent a JDBC type or value.
        Set<Integer> positions=new HashSet<>();
        int highest=0;
        boolean uncertain=false,unknownSlot=false;
        for (MethodCallExpr use:uses) {
            if (jpaTerminal(use)) {
                invocation.nativeExecution(uncertain?-1:highest,
                        executionMode(use.getNameAsString())==ExecutionMode.ROWS,false);
                invocation.requirePositions(highest,unknownSlot,!uncertain && positions.size()!=highest);
            } else if ("setParameter".equals(use.getNameAsString())) {
                int count=use.getArguments().size();
                int slot=count==2 || count==3?resolvedIndex(use.getArgument(0)):-1;
                if (slot<=0) { uncertain=true; unknownSlot=true; }
                else {
                    positions.add(slot);
                    highest=Math.max(highest,slot);
                }
            } else uncertain=true;
        }
    }

    private static List<BindContract> mergeBindings(List<BindContract> prior,List<BindContract> next) {
        return mergeBindings(prior,next,null);
    }

    private static List<BindContract> mergeBindings(List<BindContract> prior,List<BindContract> next,MapperBindings markers) {
        if (next==null) return null;
        if (prior==null) {
            for (BindContract value:next) if (value==null) return null;
            return next;
        }
        if (prior.size()!=next.size()) return null;
        List<BindContract> merged=null;
        for (int i=0;i<prior.size();i++) {
            BindContract combined=prior.get(i).union(next.get(i));
            if (combined==null) {
                if (markers!=null) markers.argumentIssue(i+1);
                return null;
            }
            if (combined!=prior.get(i)) {
                if (merged==null) merged=new ArrayList<>(prior);
                merged.set(i,combined);
            }
        }
        return merged==null?prior:merged;
    }

    /** Pending rows and executed rows have different lifetimes. Branches
     * share immutable snapshots until a setter or an execution changes them. */
    private static final class ExecutionRows {
        List<BindContract> pending,executed;
        // Only immutable row snapshots are reused. A union of earlier rows
        // may have a different identity from the last row it already covers.
        private List<BindContract> lastPending,lastExecuted;
        // Track maxima of committed rows and committed plus pending rows
        // independently. Mutually exclusive branch counts must not be added.
        int executions,withPending;
        boolean conflict,batchRequested;
        ExecutionMode mode=ExecutionMode.UNSPECIFIED;
        int largestSlot;
        final MapperBindings markers;

        ExecutionRows(MapperBindings markers) { this.markers=markers; }

        // A branch may leave a slot unset or with incompatible types. It is
        // only consumed by execution/addBatch, never by clear or a later setter.
        final SortedSet<Integer> unresolved=new TreeSet<>();

        boolean ready() {
            if (unresolved.isEmpty()) return true;
            if (markers!=null) markers.argumentIssue(unresolved.first());
            return false;
        }

        void joinSlots(SortedMap<Integer,BindContract> current,SortedMap<Integer,BindContract> alternate) {
            for (Integer slot:current.keySet()) if (!alternate.containsKey(slot)) unresolved.add(slot);
            for (Map.Entry<Integer,BindContract> entry:alternate.entrySet()) {
                int slot=entry.getKey();
                BindContract before=current.get(slot);
                if (before==entry.getValue()) continue;
                BindContract merged=before==null?null:before.union(entry.getValue());
                if (merged==null) unresolved.add(slot);
                else current.put(slot,merged);
            }
            for (Integer slot:unresolved) current.remove(slot);
        }

        ExecutionRows fork() {
            ExecutionRows other=new ExecutionRows(markers);
            other.largestSlot=largestSlot;
            other.executions=executions;
            other.withPending=withPending;
            other.unresolved.addAll(unresolved);
            other.pending=pending;
            other.executed=executed;
            other.conflict=conflict;
            other.batchRequested=batchRequested;
            other.mode=mode;
            return other;
        }

        boolean join(ExecutionRows other) {
            lastPending=lastExecuted=null;
            largestSlot=Math.max(largestSlot,other.largestSlot);
            unresolved.addAll(other.unresolved);
            conflict|=other.conflict;
            batchRequested|=other.batchRequested;
            mode=combineExecution(mode,other.mode);
            if (pending==null) pending=other.pending;
            else if (other.pending!=null && pending!=other.pending) {
                List<BindContract> joined=mergeBindings(pending,other.pending);
                if (joined==null) conflict=true;
                else pending=joined;
            }
            executions=Math.max(executions,other.executions);
            withPending=Math.max(withPending,other.withPending);
            return other.executed==null || executed==other.executed || mergeExecuted(other.executed);
        }

        boolean record(List<BindContract> row) {
            if (withPending==Integer.MAX_VALUE || !mergeExecuted(row)) return false;
            executions++;
            withPending++;
            return true;
        }

        private boolean mergeExecuted(List<BindContract> row) {
            if (row!=null && (row==executed || row==lastExecuted)) return true;
            executed=mergeBindings(executed,row,markers);
            lastExecuted=executed==null?null:row;
            return executed!=null;
        }

        boolean batch(String method,List<BindContract> row) {
            switch (method) {
                case "clearBatch":
                    withPending=executions;
                    pending=lastPending=null;
                    conflict=false;
                    return true;
                case "executeBatch": case "executeLargeBatch":
                    batchRequested=true;
                    mode=combineExecution(mode,ExecutionMode.UPDATE);
                    // A flush after clearBatch has no row. Never sample the
                    // live setters or use the flush as proof of execution.
                    if (conflict) return false;
                    if (pending==null) return true;
                    if (!mergeExecuted(pending)) return false;
                    executions=withPending;
                    pending=lastPending=null;
                    return true;
                case "addBatch":
                    if (row==null || withPending==Integer.MAX_VALUE) return false;
                    withPending++;
                    if (pending==row || lastPending==row) return true;
                    lastPending=row;
                    List<BindContract> combined=mergeBindings(pending,row);
                    if (combined==null) conflict=true;
                    else pending=combined;
                    return true;
                default: return false;
            }
        }
    }

    private static List<BindContract> physicalRow(SortedMap<Integer,BindContract> current) {
        return current.isEmpty() || current.lastKey()==current.size()?new ArrayList<>(current.values()):null;
    }

    private static boolean terminal(MethodCallExpr call,boolean jpa) {
        if (jpa) return jpaTerminal(call);
        if (!call.getArguments().isEmpty()) return false;
        switch (call.getNameAsString()) {
            case "execute": case "executeQuery": case "executeUpdate": case "executeLargeUpdate": return true;
            default: return false;
        }
    }

    /** Bindings are sampled at execution or addBatch, never at the last lexical setter. */
    private List<BindContract> executionBindings(MethodCallExpr creation,List<MethodCallExpr> uses,boolean jpa,MapperBindings markers,
                                                Map<MethodCallExpr,SetterPath> branches) {
        SortedMap<Integer,BindContract> current=new TreeMap<>();
        ExecutionRows rows=new ExecutionRows(markers);
        List<BindContract> snapshot=null;
        int[] remaining={SetterPath.MAX_WORK};
        for (int i=0;i<uses.size();i++) {
            if ((i&255)==0) SqlEngine.checkAnalysisCancellation();
            MethodCallExpr use=uses.get(i);
            SetterPath joined=branches.get(use);
            if (joined!=null) {
                if (!joined.apply(current,rows,remaining)) {
                    if (remaining[0]<0 && scalarLimit==null) scalarLimit=use;
                    return null;
                }
                recordExecution(creation,rows.mode);
                snapshot=null;
                continue;
            }
            String method=use.getNameAsString();
            if (!use.getArguments().isEmpty()) {
                int index=bindingIndex(use,markers);
                if (index<1 || use.getParentNode().orElse(null) instanceof ReturnStmt) return null;
                BindContract value=setterContract(use,jpa);
                if (value==null) {
                    if (markers!=null) markers.argumentIssue(index);
                    return null;
                }
                rows.largestSlot=Math.max(rows.largestSlot,index);
                rows.unresolved.remove(index);
                if (!value.equals(current.put(index,value))) snapshot=null;
                continue;
            }
            if (!jpa && method.equals("close") && i==uses.size()-1) break;
            if (!jpa && method.equals("clearParameters")) {
                current.clear();
                rows.unresolved.clear();
                snapshot=null;
                continue;
            }
            // A result accessor consumes the immediately preceding execute()
            // snapshot. It neither executes again nor samples another binding row.
            if (!jpa && ("getResultSet".equals(method) || "getUpdateCount".equals(method) ||
                    "getLargeUpdateCount".equals(method))) {
                if (i==0 || branches.containsKey(uses.get(i-1)) ||
                        !"execute".equals(uses.get(i-1).getNameAsString()) ||
                        !uses.get(i-1).getArguments().isEmpty()) return null;
                recordExecution(creation,rowCursor(use)?ExecutionMode.ROWS:ExecutionMode.UPDATE);
                continue;
            }
            boolean add=!jpa && method.equals("addBatch");
            boolean execute=terminal(use,jpa);
            recordExecution(creation,executionMode(method));
            if (execute || add) {
                if (!rows.ready()) return null;
                if (snapshot==null) {
                    // A single setter may invalidate a wide row. Bound the
                    // cumulative copying cost just as on conditional paths.
                    if ((remaining[0]-=current.size())<0) {
                        if (scalarLimit==null) scalarLimit=use;
                        return null;
                    }
                    snapshot=markers==null?physicalRow(current):markers.orderedArguments(current);
                }
                if (snapshot==null) return null;
            }
            if (execute) {
                if (!rows.record(snapshot)) return null;
            } else if (jpa || !rows.batch(method,snapshot)) return null;
        }
        if (rows.pending!=null || rows.executed==null &&
                (rows.batchRequested || !current.isEmpty() || !rows.ready())) return null;
        // JDBC validates parameter positions when the setter is called.
        // Even a discarded value must fit the executed row, whose arity is
        // independently checked against physical SQL markers by the planner.
        if (!jpa && rows.largestSlot>(rows.executed==null?0:rows.executed.size())) return null;
        if (rows.executions>1) executionCounts.put(creation,rows.executions);
        return rows.executed==null?Collections.emptyList():rows.executed;
    }

    private BindContract setterContract(MethodCallExpr call,boolean jpa) {
        String method=call.getNameAsString();
        if (jpa!=method.equals("setParameter") || method.equals("addValue")) return null;
        return bindArgument(call);
    }

    private BindContract bindArgument(MethodCallExpr call) {
        int arity=call.getArguments().size();
        String method=call.getNameAsString();
        if (arity<2 || arity>4 || arity>2 && !method.equals("setObject") &&
                !(arity==3 && method.equals("addValue"))) return null;
        Expression value=call.getArgument(1);
        JDBCType type;
        switch (method) {
            case "setByte": type=JDBCType.TINYINT; break;
            case "setShort": type=JDBCType.SMALLINT; break;
            case "setInt": type=JDBCType.INTEGER; break;
            case "setLong": type=JDBCType.BIGINT; break;
            case "setBytes": return arity==2?new ByteArrayFlow().read(value,0):null;
            case "setString": return characterSetter(value,JDBCType.VARCHAR);
            case "setNString": return characterSetter(value,JDBCType.NVARCHAR);
            case "setNull":
                JDBCType nullType=declaredJdbcType(value,false);
                return nullType==null?null:BindContract.sqlNull(nullType);
            case "setBigDecimal": return decimalArgument(value,DecimalUse.TYPED_SETTER);
            case "addValue": return arity==2?springValue(value):springTyped(value,call.getArgument(2));
            case "setParameter": case "setObject":
                if (arity>=3) {
                    JDBCType declared=declaredJdbcType(call.getArgument(2),true);
                    if (declared==null || arity==4 && !BindContract.fixedPoint(declared)) return null;
                    // Three-argument setObject specifies scale zero. Preserve
                    // the supplied value without driver-dependent rescaling.
                    Integer scale=arity==3?Integer.valueOf(0):nonNegativeInt(call.getArgument(3));
                    return scale==null?null:typedObject(value,declared,scale);
                }
                Integral argument=integral(value,0);
                if (argument!=null) return argument.bind(argument.type);
                BindContract decimal=decimalArgument(value,DecimalUse.OBJECT_SETTER);
                return decimal==null && !value.isNullLiteralExpr()?characterArgument(value,0):decimal;
            default: return null;
        }
        if (value.isNullLiteralExpr()) return null;
        IntegralFlow flow=new IntegralFlow();
        Integral argument=flow.read(value,0);
        if (flow.mayThrow || flow.limited()) return null;
        return argument==null?BindContract.integer(type,null):argument.bind(type);
    }

    // Only adjacent reads of one resolved local/parameter are correlated.
    // Equal ranges, identical calls and matching text of composite operands
    // do not imply that the two evaluations see the same branch.
    private boolean sameRead(Expression a,Expression b) {
        Expression left=innerGroup(a),right=innerGroup(b);
        if (left==null || right==null || !left.isNameExpr() || !right.isNameExpr() ||
                !left.asNameExpr().getNameAsString().equals(right.asNameExpr().getNameAsString())) return false;
        Node slot=referenceDeclaration(left,left);
        if (!(slot instanceof Parameter) && !(slot instanceof VariableDeclarator &&
                slot.getParentNode().orElse(null) instanceof VariableDeclarationExpr)) return false;
        return slot==referenceDeclaration(right,right);
    }

    private static final class Integral {
        final JDBCType type;
        final long low,high;
        private static final long[] INTERVAL=new long[0];
        final long[] points;
        final boolean overflow;
        Integral(JDBCType type,long low,long high) {
            this(type,low,high,low==high?new long[]{low}:INTERVAL);
        }
        private Integral(JDBCType type,long low,long high,long[] points) {
            this(type,low,high,points,false);
        }
        private Integral(JDBCType type,long low,long high,long[] points,boolean overflow) {
            this.type=type; this.low=low; this.high=high; this.points=points; this.overflow=overflow;
        }
        private static Integral discrete(JDBCType type,long[] values,boolean overflow) {
            Arrays.sort(values);
            int count=0;
            for (long n:values) if (count==0 || n!=values[count-1]) values[count++]=n;
            return new Integral(type,values[0],values[count-1],count>64?INTERVAL:Arrays.copyOf(values,count),overflow);
        }
        Integral join(Integral other,JDBCType target) {
            return unionWithin(other,target,Math.min(low,other.low),Math.max(high,other.high));
        }

        // A branch merge and min/max both select an operand. Clip each
        // operand before combining, so an interval cannot fill a gap in a
        // sparse sibling. Never iterate across an unbounded long domain.
        private Integral unionWithin(Integral other,JDBCType target,long lower,long upper) {
            boolean wrapped=overflow || other.overflow;
            if (lower==upper) return new Integral(target,lower,upper,new long[]{lower},wrapped);
            if (coversInterval(lower,upper) || other.coversInterval(lower,upper))
                return new Integral(target,lower,upper,INTERVAL,wrapped);
            long[] left=within(lower,upper),right=other.within(lower,upper);
            if (left==null || right==null) return new Integral(target,lower,upper,INTERVAL,wrapped);
            long[] values=Arrays.copyOf(left,left.length+right.length);
            System.arraycopy(right,0,values,left.length,right.length);
            return discrete(target,values,wrapped);
        }

        private boolean coversInterval(long lower,long upper) {
            return points.length==0 && low<=lower && high>=upper;
        }

        private long[] within(long lower,long upper) {
            long first=Math.max(low,lower),last=Math.min(high,upper);
            if (first>last) return INTERVAL;
            if (points.length!=0) {
                if (first==low && last==high) return points;
                int start=0,end=points.length;
                while (start<end && points[start]<first) start++;
                while (start<end && points[end-1]>last) end--;
                return Arrays.copyOfRange(points,start,end);
            }
            if (Long.compareUnsigned(last-first,63)>0) return null;
            long[] result=new long[(int)(last-first)+1];
            for (int i=0;i<result.length;i++) result[i]=first+i;
            return result;
        }
        static Integral domain(JDBCType type) {
            if (type==null) return null;
            switch (type) {
                case TINYINT: return new Integral(type,Byte.MIN_VALUE,Byte.MAX_VALUE);
                case SMALLINT: return new Integral(type,Short.MIN_VALUE,Short.MAX_VALUE);
                case INTEGER: return new Integral(type,Integer.MIN_VALUE,Integer.MAX_VALUE);
                case BIGINT: return new Integral(type,Long.MIN_VALUE,Long.MAX_VALUE);
                default: return null;
            }
        }
        // Formatter uses the boxed argument width for negative octal and hex values.
        Number boxed(long point) {
            switch (type) {
                case TINYINT: return Byte.valueOf((byte)point);
                case SMALLINT: return Short.valueOf((short)point);
                case INTEGER: return Integer.valueOf((int)point);
                case BIGINT: return Long.valueOf(point);
                default: throw new IllegalStateException("JAVA_INTEGRAL_TYPE_REQUIRED");
            }
        }
        Integral as(JDBCType target) {
            Integral full=domain(target);
            if (full==null) return null;
            boolean keepOverflow=overflow && full.high>=domain(type).high;
            if (low>=full.low && high<=full.high) return new Integral(target,low,high,points,keepOverflow);
            if (points.length==0) return full;
            long[] values=points.clone();
            for (int i=0;i<values.length;i++) {
                long n=values[i];
                values[i]=target==JDBCType.TINYINT?(byte)n:target==JDBCType.SMALLINT?(short)n:(int)n;
            }
            return discrete(target,values,keepOverflow);
        }
        BindContract bind(JDBCType target) {
            Integral source=domain(type),destination=domain(target);
            if (source==null || destination==null || source.high>destination.high) return null;
            if (overflow) return BindContract.integer(target,null);
            if (points.length<2) return BindContract.integerRange(target,low,high);
            return BindContract.integerChoices(target,points);
        }
        Integral extrema(Integral right,boolean min) {
            JDBCType result=type==JDBCType.BIGINT || right.type==JDBCType.BIGINT?JDBCType.BIGINT:JDBCType.INTEGER;
            long lower=min?Math.min(low,right.low):Math.max(low,right.low);
            long upper=min?Math.min(high,right.high):Math.max(high,right.high);
            return unionWithin(right,result,lower,upper);
        }

        Integral absolute() {
            JDBCType result=type==JDBCType.BIGINT?type:JDBCType.INTEGER;
            if (points.length>0) {
                long[] values=points.clone();
                for (int i=0;i<values.length;i++)
                    values[i]=result==JDBCType.BIGINT?Math.abs(values[i]):Math.abs((int)values[i]);
                return discrete(result,values,overflow);
            }
            if (low==domain(result).low) return domain(result);
            return new Integral(result,low>=0?low:high<0?-high:0,Math.max(-low,high),INTERVAL,overflow);
        }

        Integral arithmetic(BinaryExpr.Operator operator,Integral right) {
            return arithmetic(operator,right,false);
        }

        boolean contains(long value) {
            return points.length==0?low<=value && value<=high:Arrays.binarySearch(points,value)>=0;
        }

        // Java division truncates toward zero. A floor/ceiling adjustment is
        // needed only for nonzero remainder and the corresponding quotient sign.
        private static long divide(long a,long b,int rounding,boolean remainder) {
            long r=a%b;
            boolean adjust=r!=0 && ((a^b)<0?rounding<0:rounding>0);
            if (remainder) return adjust?(rounding<0?r+b:r-b):r;
            return a/b+(adjust?rounding:0);
        }

        Integral arithmetic(BinaryExpr.Operator operator,Integral right,boolean checked) {
            return arithmetic(operator,right,checked,0,false);
        }

        Integral arithmetic(BinaryExpr.Operator operator,Integral right,boolean checked,int rounding,boolean shared) {
            shared&=type==right.type && low==right.low && high==right.high && Arrays.equals(points,right.points);
            boolean shift=operator==BinaryExpr.Operator.LEFT_SHIFT || operator==BinaryExpr.Operator.SIGNED_RIGHT_SHIFT ||
                    operator==BinaryExpr.Operator.UNSIGNED_RIGHT_SHIFT;
            // Shift distance uses only the low 5/6 bits and never widens the left operand.
            JDBCType result=type==JDBCType.BIGINT || !shift && right.type==JDBCType.BIGINT?JDBCType.BIGINT:JDBCType.INTEGER;
            boolean division=operator==BinaryExpr.Operator.DIVIDE || operator==BinaryExpr.Operator.REMAINDER;
            if (division && (right.contains(0) || checked && contains(domain(result).low) && right.contains(-1)))
                return null;
            // floorMod(long,int) and ceilMod(long,int) return int.
            if (operator==BinaryExpr.Operator.REMAINDER && rounding!=0 && right.type!=JDBCType.BIGINT)
                result=JDBCType.INTEGER;
            if (shared && !overflow && !right.overflow) {
                if (operator==BinaryExpr.Operator.MINUS || operator==BinaryExpr.Operator.XOR ||
                        operator==BinaryExpr.Operator.REMAINDER) return new Integral(result,0,0);
                if (operator==BinaryExpr.Operator.DIVIDE) return new Integral(result,1,1);
                if (operator==BinaryExpr.Operator.BINARY_AND || operator==BinaryExpr.Operator.BINARY_OR)
                    return as(result);
            }
            int count=points.length*right.points.length;
            if (count>0) {
                // At most 64 alternatives per operand. Bound retained memory by
                // distinct outcomes and still inspect every pair for overflow.
                Set<Long> distinct=new TreeSet<>();
                long minimum=Long.MAX_VALUE,maximum=Long.MIN_VALUE;
                boolean wrapped=overflow || right.overflow;
                for (long a:points) for (long b:right.points) {
                    if (shared && a!=b) continue;
                    long n;
                    switch (operator) {
                        case BINARY_AND: n=a&b; break;
                        case BINARY_OR: n=a|b; break;
                        case XOR: n=a^b; break;
                        case LEFT_SHIFT: n=result==JDBCType.BIGINT?a<<b:(int)a<<b; break;
                        case SIGNED_RIGHT_SHIFT: n=result==JDBCType.BIGINT?a>>b:(int)a>>b; break;
                        case UNSIGNED_RIGHT_SHIFT: n=result==JDBCType.BIGINT?a>>>b:(int)a>>>b; break;
                        case PLUS: n=a+b; wrapped|=((a^n)&(b^n))<0; break;
                        case MINUS: n=a-b; wrapped|=((a^b)&(a^n))<0; break;
                        case MULTIPLY: n=a*b; wrapped|=b!=0 && (n/b!=a || b==-1 && a==Long.MIN_VALUE); break;
                        case DIVIDE: n=divide(a,b,rounding,false); wrapped|=a==Long.MIN_VALUE && b==-1; break;
                        case REMAINDER: n=divide(a,b,rounding,true); break;
                        default: return null;
                    }
                    // Java primitive arithmetic wraps before the setter can widen it.
                    wrapped|=result==JDBCType.INTEGER && n!=(int)n;
                    long value=result==JDBCType.INTEGER?(int)n:n;
                    minimum=Math.min(minimum,value);
                    maximum=Math.max(maximum,value);
                    if (distinct.size()<=64) distinct.add(value);
                }
                long[] values=INTERVAL;
                if (distinct.size()<=64) {
                    values=new long[distinct.size()];
                    int index=0;
                    for (long value:distinct) values[index++]=value;
                }
                return new Integral(result,minimum,maximum,values,wrapped);
            }
            if (overflow || right.overflow) return domain(result);
            if (operator==BinaryExpr.Operator.BINARY_AND || operator==BinaryExpr.Operator.BINARY_OR ||
                    operator==BinaryExpr.Operator.XOR) {
                BitInterval operation=operator==BinaryExpr.Operator.BINARY_AND?BitInterval.AND:
                        operator==BinaryExpr.Operator.BINARY_OR?BitInterval.OR:BitInterval.XOR;
                long[] bounds=operation.signed(low,high,right.low,right.high);
                return new Integral(result,bounds[0],bounds[1]);
            }
            if (shift && right.points.length==1 && operator!=BinaryExpr.Operator.LEFT_SHIFT) {
                long distance=right.low & (result==JDBCType.BIGINT?63:31);
                if (distance==0) return new Integral(result,low,high,points);
                if (operator==BinaryExpr.Operator.SIGNED_RIGHT_SHIFT || low>=0)
                    return new Integral(result,low>>distance,high>>distance);
                long maximum=result==JDBCType.BIGINT?-1L>>>distance:-1>>>distance;
                return new Integral(result,0,maximum);
            }
            if (operator==BinaryExpr.Operator.REMAINDER) {
                // The sign follows the dividend. Avoid abs(MIN_VALUE) when bounding |divisor|-1.
                long magnitude=Math.max(right.low<0?-(right.low+1):0,right.high>0?right.high-1:0);
                if (rounding!=0) {
                    long negative=right.low<0?right.low+1:0;
                    long positive=right.high>0?right.high-1:0;
                    return rounding<0?new Integral(result,negative,positive):new Integral(result,-positive,-negative);
                }
                return new Integral(result,Math.max(-magnitude,Math.min(0,low)),Math.min(magnitude,Math.max(0,high)));
            }
            long min=Long.MAX_VALUE,max=Long.MIN_VALUE;
            long[] divisors=operator==BinaryExpr.Operator.DIVIDE && right.points.length>0?
                    right.points:new long[]{right.low,right.high};
            try {
                for (long a:new long[]{low,high}) for (long b:divisors) {
                    long n;
                    switch (operator) {
                        case PLUS: n=Math.addExact(a,b); break;
                        case MINUS: n=Math.subtractExact(a,b); break;
                        case MULTIPLY: n=Math.multiplyExact(a,b); break;
                        case DIVIDE:
                            if (a==domain(result).low && b==-1) return domain(result);
                            n=divide(a,b,rounding,false);
                            break;
                        default: return null;
                    }
                    min=Math.min(min,n);
                    max=Math.max(max,n);
                }
                if (checked && result==JDBCType.INTEGER && (min<Integer.MIN_VALUE || max>Integer.MAX_VALUE))
                    return null;
                return new Integral(result,min,max).as(result);
            } catch (ArithmeticException wrap) { return checked?null:domain(result); }
        }
    }

    private String javaLangOwner(Expression owner) {
        String type=staticType(owner);
        if (!type.isEmpty() && owner.isNameExpr()) {
            String simple=owner.asNameExpr().getNameAsString();
            if (implicitDtoJavaLang(simple) && !shadowedTypes.contains(simple) &&
                    !declaredTypes.containsKey(type) && type.equals(JavaDto.inPackage(unit,simple)))
                return "java.lang."+simple;
        }
        return type;
    }

    private String staticType(Expression scopeExpression) {
        Deque<String> parts=new ArrayDeque<>();
        Expression root=scopeExpression;
        while (root.isFieldAccessExpr()) {
            FieldAccessExpr field=root.asFieldAccessExpr();
            parts.addFirst(field.getNameAsString());
            root=field.getScope();
        }
        if (!root.isNameExpr()) return "";
        String first=root.asNameExpr().getNameAsString();
        if (shadowedTypes.contains(first)) return "";
        parts.addFirst(first);
        String owner=String.join(".",parts);
        MethodDeclaration method=ancestor(scopeExpression,MethodDeclaration.class).orElse(null);
        if (method==null) return "";
        MethodScope scope=scopes.computeIfAbsent(method,MethodScope::new);
        if (scope.variables.containsKey(first) || scope.parameters.containsKey(first)) return "";
        for (Node node=method.getParentNode().orElse(null);node!=null;node=node.getParentNode().orElse(null)) {
            if (!(node instanceof TypeDeclaration)) continue;
            if (fieldsOf((TypeDeclaration<?>)node).containsKey(first)) return "";
        }
        return sourceType(scopeExpression,owner);
    }

    private List<Expression> typedOrigins(NameExpr use,String expected) {
        MethodDeclaration method=ancestor(use,MethodDeclaration.class).orElse(null);
        if (method==null) return Collections.emptyList();
        MethodScope scope=scopes.computeIfAbsent(method,MethodScope::new);
        String key=use.getNameAsString();
        List<VariableDeclarator> locals=scope.variables.getOrDefault(key,Collections.emptyList());
        if (locals.size()!=1 || scope.parameters.containsKey(key)) return Collections.emptyList();
        VariableDeclarator local=locals.get(0);
        if (expected==null) return Collections.emptyList();
        if (!local.getType().isVarType()) {
            String spelling=local.getTypeAsString();
            String actual=local.getType().isArrayType() || local.getType().isPrimitiveType()?spelling:
                    expected.startsWith("java.lang.")?receiverType(spelling):sourceType(local,spelling);
            if (!expected.equals(actual)) return Collections.emptyList();
        }
        return scalarOrigins(use,local,scope);
    }

    private abstract class ContractFlow extends ScalarFlow<BindContract> {
        final JDBCType declared;
        final String expected;
        ContractFlow(JDBCType declared,String expected) {
            this.declared=declared;
            this.expected=expected;
        }
        abstract BindContract input(Expression value,int depth);

        @Override BindContract evaluate(Expression value,int depth) {
            if (value.isNullLiteralExpr()) return BindContract.sqlNull(declared);
            if (value.isCastExpr()) {
                CastExpr cast=value.asCastExpr();
                if (!expected.equals(receiverType(cast.getTypeAsString()))) return null;
                return read(cast.getExpression(),depth);
            }
            if (value.isEnclosedExpr()) return read(value.asEnclosedExpr().getInner(),depth);
            if (choiceValue(value) || value.isNameExpr()) {
                BindContract result=null;
                List<Expression> paths=value.isNameExpr()?typedOrigins(value.asNameExpr(),expected):valueArms(value);
                for (Expression origin:paths) {
                    BindContract branch=read(origin,depth);
                    if (branch==null) return null;
                    result=result==null?branch:result.union(branch);
                    if (result==null) return null;
                }
                if (result==null || !result.allowsNull() || !value.isNameExpr()) return result;
                Boolean isNull=nullGuard(value.asNameExpr());
                return isNull==null?result:result.guardedReference(isNull);
            }
            return input(value,depth);
        }
    }

    private static boolean byteProducer(MethodCallExpr call) {
        switch (call.getNameAsString()) {
            case "getBytes": case "clone": case "copyOf": case "copyOfRange": return true;
            default: return false;
        }
    }

    // Reassignment can change array size. Element writes cannot. Follow reaching
    // definitions without retaining, interpreting or logging individual bytes.
    private final class ByteArrayFlow extends ContractFlow {
        private final IntegralFlow lengths;
        ByteArrayFlow() { this(new IntegralFlow()); }
        ByteArrayFlow(IntegralFlow lengths) {
            super(JDBCType.VARBINARY,"byte[]");
            this.lengths=lengths;
            lengths.arrays=this;
        }
        private BindContract encodedBytes(MethodCallExpr call,int depth) {
            if (!call.getScope().isPresent() || call.getArguments().size()!=1) return null;
            Expression encoding=call.getArgument(0);
            if (!encoding.isFieldAccessExpr()) return null;
            FieldAccessExpr field=encoding.asFieldAccessExpr();
            if (!"java.nio.charset.StandardCharsets".equals(staticType(field.getScope()))) return null;
            String charset=field.getNameAsString();
            boolean wide=charset.equals("UTF_16BE") || charset.equals("UTF_16LE");
            if (!wide && !charset.equals("UTF_8") && !charset.equals("US_ASCII") && !charset.equals("ISO_8859_1"))
                return null;
            if (lengths.characters==null) lengths.characters=new CharacterFlow(false,lengths);
            CharacterFlow strings=lengths.characters;
            Expression receiver=call.getScope().get();
            Set<String> alternatives=strings.read(receiver,depth);
            BindContract text=alternatives==null?strings.capacities.get(receiver):strings.textContract(alternatives);
            if (text==null) return null;
            if (charset.equals("UTF_8")) return text.utf8BinaryInput();
            if (wide) {
                // Neither explicit byte order emits a BOM. Supplementary
                // characters occupy two UTF-16 code units.
                OptionalInt low=text.javaLengthBound(false),high=text.javaLengthBound(true);
                if (!low.isPresent() || !high.isPresent() || high.getAsInt()>Integer.MAX_VALUE/2) return null;
                return BindContract.binaryBytes(low.getAsInt()*2,high.getAsInt()*2);
            }
            if (alternatives==null || alternatives.isEmpty()) return null;
            int min=Integer.MAX_VALUE,max=0,last=charset.equals("US_ASCII")?127:255;
            for (String candidate:alternatives) {
                if (candidate==null || candidate.chars().anyMatch(c->c>last)) return null;
                min=Math.min(min,candidate.length());
                max=Math.max(max,candidate.length());
            }
            return BindContract.binaryBytes(min,max);
        }

        private Integral index(Expression value,int depth) {
            Integral result=lengths.read(value,depth);
            return lengths.mayThrow || result==null || result.overflow || result.type==JDBCType.BIGINT ||
                    result.low<0 || result.high>Integer.MAX_VALUE?null:result;
        }

        // Arrays.copyOfRange checks the lower endpoint against the source
        // length but permits an upper endpoint beyond it (zero padding).
        // The payload is never materialized, even for very large lengths.
        private BindContract copiedBytes(MethodCallExpr call,int depth) {
            boolean range=call.getNameAsString().equals("copyOfRange");
            if (!call.getScope().isPresent() || call.getArguments().size()!=(range?3:2) ||
                    !"java.util.Arrays".equals(staticType(call.getScope().get()))) return null;
            Expression input=call.getArgument(0);
            BindContract source=read(input,depth);
            if (source==null || !source.binaryLengthBound(false).isPresent()) return null;
            Expression end=call.getArgument(range?2:1);
            Integral stop=index(end,depth);
            if (stop==null) return null;
            if (!range) return BindContract.binaryBytes((int)stop.low,(int)stop.high);
            Expression start=call.getArgument(1);
            Integral first=index(start,depth);
            if (first==null) return null;
            boolean atEnd=start.isFieldAccessExpr() && "length".equals(start.asFieldAccessExpr().getNameAsString()) &&
                    sameRead(input,start.asFieldAccessExpr().getScope());
            if (!atEnd && first.high>source.binaryLengthBound(false).getAsInt()) return null;
            if (sameRead(start,end) || atEnd && end.isFieldAccessExpr() &&
                    "length".equals(end.asFieldAccessExpr().getNameAsString()) &&
                    sameRead(input,end.asFieldAccessExpr().getScope())) return BindContract.binaryBytes(0,0);
            if (first.high>stop.low) return null;
            return BindContract.binaryBytes((int)(stop.low-first.high),(int)(stop.high-first.low));
        }

        @Override BindContract input(Expression value,int depth) {
            if (value.isArrayInitializerExpr()) {
                int count=value.asArrayInitializerExpr().getValues().size();
                return BindContract.binaryBytes(count,count);
            }
            if (value.isMethodCallExpr()) {
                MethodCallExpr call=value.asMethodCallExpr();
                if ("getBytes".equals(call.getNameAsString())) return encodedBytes(call,depth);
                if ("copyOf".equals(call.getNameAsString()) || "copyOfRange".equals(call.getNameAsString()))
                    return copiedBytes(call,depth);
                if (!"clone".equals(call.getNameAsString()) || !call.getArguments().isEmpty() ||
                        !call.getScope().isPresent()) return null;
                BindContract source=read(call.getScope().get(),depth);
                return source==null || source.allowsNull()?null:source;
            }
            if (!value.isArrayCreationExpr()) return null;
            ArrayCreationExpr array=value.asArrayCreationExpr();
            if (array.getLevels().size()!=1 || !"byte".equals(array.getElementType().asString())) return null;
            Expression size=array.getLevels().get(0).getDimension().orElse(null);
            if (size==null) return read(array.getInitializer().orElse(null),depth);
            if (array.getInitializer().isPresent()) return null;
            Integral length=index(size,depth);
            return length==null?null:BindContract.binaryBytes((int)length.low,(int)length.high);
        }
    }

    private final class CivilFlow extends ContractFlow {
        private final CharacterFlow characters;

        private final IntegralFlow components;
        private int combinations=64;

        // Only mandatory paths consume this budget. Optional refinements
        // may still keep a proven interval when points are unavailable.
        private boolean fits(long count) {
            if (count>combinations) {
                remaining=-1;
                return false;
            }
            return true;
        }

        private boolean reserve(long count) {
            if (!fits(count)) return false;
            combinations-=(int)count;
            return true;
        }

        private final EnumMap<JDBCType,CivilFlow> family;

        CivilFlow(JDBCType declared) { this(declared,new EnumMap<>(JDBCType.class),new CharacterFlow()); }

        private CivilFlow(JDBCType declared,EnumMap<JDBCType,CivilFlow> family,CharacterFlow characters) {
            super(declared,declared==JDBCType.DATE?"java.time.LocalDate":declared==JDBCType.TIME?"java.time.LocalTime":"java.time.LocalDateTime");
            this.characters=characters;
            this.components=characters.integers;
            this.family=family;
            family.put(declared,this);
        }

        CivilFlow flow(JDBCType type) {
            CivilFlow found=family.get(type);
            return found==null?new CivilFlow(type,family,characters):found;
        }

        // An interval is safe for storage bounds but can invent invalid days
        // between Java branches. Preserve the actual receiver points through
        // transformations and aggregate only after checking every result.
        private BindContract transform(MethodCallExpr call,Expression receiver,BindContract base,int depth,
                                       java.util.function.UnaryOperator<BindContract> operation) {
            if (base==null || base.allowsNull()) return null;
            Set<TemporalAccessor> inputs=points.read(receiver,depth);
            if (inputs==null || inputs.isEmpty()) return operation.apply(base);
            // The caller already charged one path per argument combination.
            int extra=inputs.size()-1;
            if (!reserve(extra)) return null;
            BindContract result=null;
            for (TemporalAccessor input:inputs) {
                BindContract exact;
                if (input instanceof LocalDate) exact=BindContract.civilDate((LocalDate)input);
                else if (input instanceof LocalTime) exact=BindContract.civilTime((LocalTime)input);
                else if (input instanceof LocalDateTime) exact=BindContract.civilTimestamp((LocalDateTime)input);
                else return null;
                BindContract output=operation.apply(exact);
                if (output==null) return null;
                TemporalAccessor value=output.exactCivil().orElse(null);
                if (value==null) return null;
                remember(call,value);
                if (declared!=JDBCType.TIMESTAMP) {
                    Map<TemporalAccessor,TemporalAccessor> changes=pointChanges.computeIfAbsent(call,key->new HashMap<>());
                    // Several argument alternatives may transform the same input
                    // differently. Never assign one outcome to both boolean arms.
                    if (changes.containsKey(input) && !value.equals(changes.get(input))) changes.put(input,null);
                    else changes.put(input,value);
                }
                result=result==null?output:result.union(output);
                if (result==null) return null;
            }
            return result;
        }

        // Evaluate only resolved JDK factories. Period applies calendar
        // months before days, while Duration applies seconds before nanos.
        private BindContract amount(MethodCallExpr call,Expression receiver,Expression argument,boolean subtract,int depth) {
            Expression source=singleUseSource(argument);
            if (!(source instanceof MethodCallExpr)) return null;
            MethodCallExpr factory=source.asMethodCallExpr();
            int count=factory.getArguments().size();
            if (!factory.getScope().isPresent() || count<1 || count>3) return null;
            String owner=staticType(factory.getScope().get());
            boolean period="java.time.Period".equals(owner);
            if (period?declared==JDBCType.TIME:!"java.time.Duration".equals(owner) || declared==JDBCType.DATE)
                return null;
            String method=factory.getNameAsString();
            if (period?count!=("of".equals(method)?3:1):count!=1 && !(count==2 && "ofSeconds".equals(method)))
                return null;
            BindContract base=read(receiver,depth);
            if (base==null) return null;
            long[][] choices=new long[count][];
            int paths=componentPaths(factory,depth,choices,!period,false);
            if (paths==0) return null;
            BindContract result=null;
            long[] fields=new long[3];
            for (int path=0;path<paths;path++) {
                int index=path;
                for (int i=0;i<count;i++) {
                    fields[i]=choices[i][index%choices[i].length];
                    index/=choices[i].length;
                }
                try {
                    BindContract branch=transform(call,receiver,base,depth,value->period?
                            calendarAmount(value,method,fields,subtract):clockAmount(value,method,fields,subtract));
                    if (branch==null) return null;
                    result=result==null?branch:result.union(branch);
                    if (result==null) return null;
                } catch (ArithmeticException | DateTimeException invalidAmount) {
                    return null;
                }
            }
            return result;
        }

        private BindContract calendarAmount(BindContract base,String method,long[] fields,boolean subtract) {
            Period delta;
            int value=(int)fields[0];
            switch (method) {
                case "of": delta=Period.of(value,(int)fields[1],(int)fields[2]); break;
                case "ofYears": delta=Period.ofYears(value); break;
                case "ofMonths": delta=Period.ofMonths(value); break;
                case "ofWeeks": delta=Period.ofWeeks(value); break;
                case "ofDays": delta=Period.ofDays(value); break;
                default: return null;
            }
            long months=delta.toTotalMonths(),days=delta.getDays();
            BindContract changed=base.shiftCivil(ChronoUnit.MONTHS,subtract?-months:months);
            return changed==null?null:changed.shiftCivil(ChronoUnit.DAYS,subtract?-days:days);
        }

        private BindContract clockAmount(BindContract base,String method,long[] fields,boolean subtract) {
            Duration delta;
            switch (method) {
                case "ofDays": delta=Duration.ofDays(fields[0]); break;
                case "ofHours": delta=Duration.ofHours(fields[0]); break;
                case "ofMinutes": delta=Duration.ofMinutes(fields[0]); break;
                case "ofSeconds": delta=Duration.ofSeconds(fields[0],fields[1]); break;
                case "ofMillis": delta=Duration.ofMillis(fields[0]); break;
                case "ofNanos": delta=Duration.ofNanos(fields[0]); break;
                default: return null;
            }
            long seconds=delta.getSeconds(),nanos=delta.getNano();
            BindContract changed=base.shiftCivil(ChronoUnit.SECONDS,subtract?Math.negateExact(seconds):seconds);
            return changed==null?null:changed.shiftCivil(ChronoUnit.NANOS,subtract?-nanos:nanos);
        }

        private BindContract adjust(MethodCallExpr call,Expression receiver,Expression argument,int depth) {
            BindContract base=read(receiver,depth);
            if (base==null || base.allowsNull()) return null;
            Expression adjuster=singleUseSource(argument);
            if (adjuster instanceof MethodCallExpr) {
                MethodCallExpr factory=adjuster.asMethodCallExpr();
                if (factory.getScope().isPresent() &&
                        "java.time.temporal.TemporalAdjusters".equals(staticType(factory.getScope().get()))) {
                    if (!reserve(1)) return null;
                    String method=factory.getNameAsString();
                    if (factory.getArguments().isEmpty())
                        return transform(call,receiver,base,depth,value->value.calendarBoundary(method));
                    if (factory.getArguments().size()!=1) return null;
                    Expression day=singleUseSource(innerGroup(factory.getArgument(0)));
                    if (!(day instanceof FieldAccessExpr)) return null;
                    FieldAccessExpr field=day.asFieldAccessExpr();
                    if (!"java.time.DayOfWeek".equals(staticType(field.getScope()))) return null;
                    DayOfWeek weekday;
                    try { weekday=DayOfWeek.valueOf(field.getNameAsString()); }
                    catch (IllegalArgumentException invalid) { return null; }
                    return transform(call,receiver,base,depth,value->value.calendarBoundary(method,weekday));
                }
            }
            if (declared==JDBCType.TIMESTAMP) {
                BindContract date=flow(JDBCType.DATE).read(argument,depth);
                if (date!=null) return BindContract.atTime(date,base.civilPart(JDBCType.TIME));
                BindContract time=flow(JDBCType.TIME).read(argument,depth);
                if (time!=null) return BindContract.atTime(base.civilPart(JDBCType.DATE),time);
            }
            return forwarded(call,argument,read(argument,depth),depth);
        }

        private BindContract combine(MethodCallExpr call,Expression receiver,int depth) {
            int count=call.getArguments().size();
            String method=call.getNameAsString();
            if (declared==JDBCType.DATE && (method.equals("atDay") && count==1 ||
                    method.equals("atEndOfMonth") && count==0)) return monthDay(call,receiver,depth);
            if (count==1 && method.equals("with")) return adjust(call,receiver,call.getArgument(0),depth);
            if (count==1 && (method.equals("plus") || method.equals("minus")))
                return amount(call,receiver,call.getArgument(0),method.equals("minus"),depth);
            if (count==1 && method.equals("truncatedTo") && call.getArgument(0).isFieldAccessExpr()) {
                FieldAccessExpr field=call.getArgument(0).asFieldAccessExpr();
                if (!"java.time.temporal.ChronoUnit".equals(staticType(field.getScope()))) return null;
                ChronoUnit unit;
                try { unit=ChronoUnit.valueOf(field.getNameAsString()); }
                catch (IllegalArgumentException unknown) { return null; }
                BindContract source=read(receiver,depth);
                if (!reserve(1)) return null;
                return transform(call,receiver,source,depth,value->value.truncatedCivil(unit));
            }
            if (count==1 && (method.startsWith("plus") || method.startsWith("minus") || method.startsWith("with")) ||
                    count==2 && (method.equals("plus") || method.equals("minus") || method.equals("with"))) {
                boolean subtract=method.startsWith("minus");
                int valueIndex=0;
                ChronoUnit unit=null;
                ChronoField field=null;
                if (count==2 && method.equals("with")) {
                    if (!call.getArgument(0).isFieldAccessExpr()) return null;
                    FieldAccessExpr key=call.getArgument(0).asFieldAccessExpr();
                    if (!"java.time.temporal.ChronoField".equals(staticType(key.getScope()))) return null;
                    try { field=ChronoField.valueOf(key.getNameAsString()); }
                    catch (IllegalArgumentException unknown) { return null; }
                    valueIndex=1;
                } else if (count==2) {
                    if (!call.getArgument(1).isFieldAccessExpr()) return null;
                    FieldAccessExpr amountUnit=call.getArgument(1).asFieldAccessExpr();
                    if (!"java.time.temporal.ChronoUnit".equals(staticType(amountUnit.getScope()))) return null;
                    try { unit=ChronoUnit.valueOf(amountUnit.getNameAsString()); }
                    catch (IllegalArgumentException unknown) { return null; }
                } else if (method.startsWith("with")) {
                    switch (method) {
                        case "withYear": field=ChronoField.YEAR; break;
                        case "withMonth": field=ChronoField.MONTH_OF_YEAR; break;
                        case "withDayOfMonth": field=ChronoField.DAY_OF_MONTH; break;
                        case "withDayOfYear": field=ChronoField.DAY_OF_YEAR; break;
                        case "withHour": field=ChronoField.HOUR_OF_DAY; break;
                        case "withMinute": field=ChronoField.MINUTE_OF_HOUR; break;
                        case "withSecond": field=ChronoField.SECOND_OF_MINUTE; break;
                        case "withNano": field=ChronoField.NANO_OF_SECOND; break;
                        default: return null;
                    }
                } else switch (method.substring(subtract?5:4)) {
                    case "Years": unit=ChronoUnit.YEARS; break;
                    case "Months": unit=ChronoUnit.MONTHS; break;
                    case "Weeks": unit=ChronoUnit.WEEKS; break;
                    case "Days": unit=ChronoUnit.DAYS; break;
                    case "Hours": unit=ChronoUnit.HOURS; break;
                    case "Minutes": unit=ChronoUnit.MINUTES; break;
                    case "Seconds": unit=ChronoUnit.SECONDS; break;
                    case "Nanos": unit=ChronoUnit.NANOS; break;
                    default: return null;
                }
                BindContract source=read(receiver,depth);
                if (source==null) return null;
                Integral offsets=components.read(call.getArgument(valueIndex),depth);
                if (offsets==null || components.mayThrow || offsets.overflow ||
                        offsets.points.length==0 || !reserve(offsets.points.length)) return null;
                ChronoUnit shiftUnit=unit;
                ChronoField assignedField=field;
                BindContract combined=null;
                for (long offset:offsets.points) {
                    if (subtract && offset==Long.MIN_VALUE) return null;
                    BindContract branch=transform(call,receiver,source,depth,value->assignedField==null?
                            value.shiftCivil(shiftUnit,subtract?-offset:offset):value.withCivilField(assignedField,offset));
                    if (branch==null) return null;
                    combined=combined==null?branch:combined.union(branch);
                    if (combined==null) return null;
                }
                return combined;
            }
            if (declared!=JDBCType.TIMESTAMP) {
                if (count!=0 || !method.equals(declared==JDBCType.DATE?"toLocalDate":"toLocalTime")) return null;
                BindContract local=component(call,receiver,depth);
                return local==null?offsetProjection(call,receiver,depth):local;
            }
            if (method.equals("toLocalDateTime") && count==0) return offsetProjection(call,receiver,depth);
            if (method.equals("atDate") && count==1) return timestamp(call,call.getArgument(0),receiver,depth);
            if (method.equals("atStartOfDay") && count==0) return timestamp(call,receiver,null,depth);
            if (!method.equals("atTime") || count==0 || count>4) return null;
            return timestamp(call,receiver,count==1?call.getArgument(0):null,depth);
        }

        // Project only where application code explicitly discards the offset.
        // Each instant stays paired with its own offset until that boundary.
        private BindContract offsetProjection(MethodCallExpr call,Expression input,int depth) {
            Set<OffsetDateTime> stamps=offsets.read(input,depth);
            if (stamps!=null || declared!=JDBCType.TIME) return projectOffsets(call,stamps);
            return projectOffsets(call,clocks.read(input,depth));
        }

        private BindContract projectOffsets(MethodCallExpr call,Set<? extends TemporalAccessor> values) {
            if (values==null || values.isEmpty() || !reserve(values.size())) return null;
            BindContract result=null;
            for (TemporalAccessor value:values) {
                BindContract next;
                if (declared==JDBCType.TIME) next=BindContract.civilTime(LocalTime.from(value));
                else if (!(value instanceof OffsetDateTime)) return null;
                else if (declared==JDBCType.DATE) next=BindContract.civilDate(LocalDate.from(value));
                else next=BindContract.civilTimestamp(LocalDateTime.from(value));
                TemporalAccessor point=next.exactCivil().orElse(null);
                if (point==null) return null;
                remember(call,point);
                result=result==null?next:result.union(next);
                if (result==null) return null;
            }
            return result;
        }

        private ZoneOffset fixedOffset(Expression input,int depth) {
            Expression source=singleUseSource(innerGroup(input));
            if (source instanceof FieldAccessExpr) {
                FieldAccessExpr field=source.asFieldAccessExpr();
                return "UTC".equals(field.getNameAsString()) &&
                        "java.time.ZoneOffset".equals(staticType(field.getScope()))?ZoneOffset.UTC:null;
            }
            if (!(source instanceof MethodCallExpr)) return null;
            MethodCallExpr call=source.asMethodCallExpr();
            if (!call.getScope().isPresent() || !"java.time.ZoneOffset".equals(staticType(call.getScope().get()))) return null;
            int count=call.getArguments().size();
            String method=call.getNameAsString();
            if (count==1 && "of".equals(method)) {
                Set<String> codes=characters.read(call.getArgument(0),depth);
                if (codes==null || codes.size()!=1) return null;
                String code=codes.iterator().next();
                return code==null || code.length()>9?null:ZoneOffset.of(code);
            }
            boolean total="ofTotalSeconds".equals(method);
            if (!(count==1 && (total || "ofHours".equals(method)) || count==2 && "ofHoursMinutes".equals(method) ||
                    count==3 && "ofHoursMinutesSeconds".equals(method))) return null;
            int[] parts=new int[3];
            for (int i=0;i<count;i++) {
                Integral number=components.read(call.getArgument(i),depth);
                if (number==null || number.overflow || components.mayThrow || number.points.length!=1 ||
                        number.type==JDBCType.BIGINT) return null;
                parts[i]=Math.toIntExact(number.points[0]);
            }
            return total?ZoneOffset.ofTotalSeconds(parts[0]):ZoneOffset.ofHoursMinutesSeconds(parts[0],parts[1],parts[2]);
        }

        private abstract class TemporalAlternatives<T> extends ScalarFlow<Set<T>> {
            private final String type;
            TemporalAlternatives(String type) { this.type=type; }

            @Override final Set<T> evaluate(Expression source,int depth) {
                if (source.isEnclosedExpr()) return read(source.asEnclosedExpr().getInner(),depth);
                if (!source.isNameExpr() && !choiceValue(source)) {
                    try { return points(source,depth); }
                    catch (DateTimeException | ArithmeticException invalid) { return null; }
                }
                List<Expression> arms=source.isNameExpr()?typedOrigins(source.asNameExpr(),type):valueArms(source);
                Set<T> results=new LinkedHashSet<>();
                for (Expression arm:arms) {
                    Set<T> branch=read(arm,depth);
                    if (branch==null || branch.isEmpty()) return null;
                    results.addAll(branch);
                    if (results.size()>64) return null;
                }
                return results.isEmpty()?null:results;
            }

            abstract Set<T> points(Expression source,int depth);
        }

        private Set<OffsetDateTime> atOffset(Expression instant,ZoneOffset zone,int depth) {
            if (zone==null) return null;
            Set<Instant> origins=instants.read(instant,depth);
            if (origins==null || origins.isEmpty() || !reserve(origins.size())) return null;
            Set<OffsetDateTime> projected=new LinkedHashSet<>();
            for (Instant point:origins) projected.add(point.atOffset(zone));
            return projected;
        }

        private final ScalarFlow<Set<Instant>> instants=new TemporalAlternatives<Instant>("java.time.Instant") {
            @Override Set<Instant> points(Expression source,int depth) {
                if (source.isFieldAccessExpr()) {
                    FieldAccessExpr field=source.asFieldAccessExpr();
                    return "EPOCH".equals(field.getNameAsString()) && "java.time.Instant".equals(staticType(field.getScope()))?
                            Collections.singleton(Instant.EPOCH):null;
                }
                if (!source.isMethodCallExpr()) return null;
                MethodCallExpr call=source.asMethodCallExpr();
                Expression receiver=call.getScope().orElse(null);
                if (receiver==null) return null;
                String method=call.getNameAsString();
                int count=call.getArguments().size();
                Set<Instant> results=new LinkedHashSet<>();
                if (!"java.time.Instant".equals(staticType(receiver))) {
                    if (!"toInstant".equals(method) || count>1) return null;
                    Set<OffsetDateTime> base=count==0?offsets.read(receiver,depth):
                            localOffsets(receiver,fixedOffset(call.getArgument(0),depth),depth);
                    if (base==null || base.isEmpty() || !reserve(base.size())) return null;
                    for (OffsetDateTime value:base) results.add(value.toInstant());
                } else if ("parse".equals(method) && count==1) {
                    Set<String> texts=characters.read(call.getArgument(0),depth);
                    if (texts==null || texts.isEmpty() || !reserve(texts.size())) return null;
                    for (String text:texts) {
                        if (text==null || text.length()>64) return null;
                        results.add(Instant.parse(text));
                    }
                } else {
                    boolean millis="ofEpochMilli".equals(method);
                    if (millis?count!=1:!"ofEpochSecond".equals(method) || count<1 || count>2) return null;
                    long[][] choices=new long[count][];
                    int paths=componentPaths(call,depth,choices,true,false);
                    if (paths==0 || paths>64) return null;
                    for (int path=0;path<paths;path++) {
                        long epoch=choices[0][path%choices[0].length];
                        long nanos=count==1?0:choices[1][path/choices[0].length];
                        results.add(millis?Instant.ofEpochMilli(epoch):Instant.ofEpochSecond(epoch,nanos));
                    }
                }
                return results;
            }
        };

        private Set<OffsetDateTime> localOffsets(Expression local,ZoneOffset zone,int depth) {
            if (zone==null) return null;
            Set<TemporalAccessor> values=flow(JDBCType.TIMESTAMP).points.read(local,depth);
            if (values==null || values.isEmpty() || !reserve(values.size())) return null;
            Set<OffsetDateTime> results=new LinkedHashSet<>();
            for (TemporalAccessor point:values) {
                if (!(point instanceof LocalDateTime)) return null;
                results.add(((LocalDateTime)point).atOffset(zone));
            }
            return results;
        }

        private abstract class FixedOffsetFlow<T> extends TemporalAlternatives<T> {
            private final String factoryName;
            FixedOffsetFlow(String name) { super(name); factoryName=name; }
            abstract T parse(String text);
            abstract T adjust(T value,ZoneOffset offset,boolean instant);
            abstract Set<T> attach(Expression base,ZoneOffset offset,int depth,boolean factory);
            abstract Set<T> project(Expression base,ZoneOffset offset,int depth);

            @Override final Set<T> points(Expression source,int depth) {
                Set<T> results=new LinkedHashSet<>();
                if (!source.isMethodCallExpr()) return null;
                MethodCallExpr call=source.asMethodCallExpr();
                Expression receiver=call.getScope().orElse(null);
                if (receiver==null) return null;
                boolean factory=factoryName.equals(staticType(receiver));
                String method=call.getNameAsString();
                int count=call.getArguments().size();
                if (factory && "parse".equals(method) && count==1) {
                    Set<String> texts=characters.read(call.getArgument(0),depth);
                    if (texts==null || texts.isEmpty() || !reserve(texts.size())) return null;
                    for (String text:texts) {
                        if (text==null || text.length()>64) return null;
                        results.add(parse(text));
                    }
                } else if (factory && "ofInstant".equals(method) && count==2) {
                    return project(call.getArgument(0),fixedOffset(call.getArgument(1),depth),depth);
                } else if (factory && "of".equals(method) && count==2 ||
                        !factory && "atOffset".equals(method) && count==1) {
                    ZoneOffset zone=fixedOffset(call.getArgument(count-1),depth);
                    Expression base=factory?call.getArgument(0):receiver;
                    return attach(base,zone,depth,factory);
                } else if (!factory && count==1 && ("withOffsetSameInstant".equals(method) || "withOffsetSameLocal".equals(method))) {
                    ZoneOffset zone=fixedOffset(call.getArgument(0),depth);
                    if (zone==null) return null;
                    Set<T> base=read(receiver,depth);
                    if (base==null || base.isEmpty() || !reserve(base.size())) return null;
                    for (T value:base) results.add(adjust(value,zone,"withOffsetSameInstant".equals(method)));
                } else return null;
                return results;
            }
        }

        private final ScalarFlow<Set<OffsetDateTime>> offsets=new FixedOffsetFlow<OffsetDateTime>("java.time.OffsetDateTime") {
            @Override OffsetDateTime parse(String text) { return OffsetDateTime.parse(text); }
            @Override OffsetDateTime adjust(OffsetDateTime value,ZoneOffset zone,boolean instant) {
                return instant?value.withOffsetSameInstant(zone):value.withOffsetSameLocal(zone);
            }
            @Override Set<OffsetDateTime> attach(Expression base,ZoneOffset zone,int depth,boolean factory) {
                Set<OffsetDateTime> local=localOffsets(base,zone,depth);
                return local!=null || factory?local:atOffset(base,zone,depth);
            }
            @Override Set<OffsetDateTime> project(Expression base,ZoneOffset zone,int depth) {
                return atOffset(base,zone,depth);
            }
        };

        private final ScalarFlow<Set<OffsetTime>> clocks=new FixedOffsetFlow<OffsetTime>("java.time.OffsetTime") {
            @Override OffsetTime parse(String text) { return OffsetTime.parse(text); }
            @Override OffsetTime adjust(OffsetTime value,ZoneOffset zone,boolean instant) {
                return instant?value.withOffsetSameInstant(zone):value.withOffsetSameLocal(zone);
            }
            @Override Set<OffsetTime> attach(Expression base,ZoneOffset zone,int depth,boolean factory) {
                if (zone==null) return null;
                Set<TemporalAccessor> times=flow(JDBCType.TIME).points.read(base,depth);
                if (times==null || times.isEmpty() || !reserve(times.size())) return null;
                Set<OffsetTime> results=new LinkedHashSet<>();
                for (TemporalAccessor time:times) {
                    if (!(time instanceof LocalTime)) return null;
                    results.add(((LocalTime)time).atOffset(zone));
                }
                return results;
            }
            @Override Set<OffsetTime> project(Expression base,ZoneOffset zone,int depth) {
                if (zone==null) return null;
                Set<Instant> moments=instants.read(base,depth);
                if (moments==null || moments.isEmpty() || !reserve(moments.size())) return null;
                Set<OffsetTime> results=new LinkedHashSet<>();
                for (Instant moment:moments) results.add(OffsetTime.ofInstant(moment,zone));
                return results;
            }
        };

        private BindContract forwarded(MethodCallExpr call,Expression input,BindContract value,int depth) {
            if (value==null || value.allowsNull()) return null;
            if (!value.exactCivil().isPresent()) {
                Set<TemporalAccessor> values=points.read(input,depth);
                if (values!=null && !values.isEmpty()) produced.put(call,values);
            }
            return value;
        }

        private BindContract component(MethodCallExpr call,Expression input,int depth) {
            CivilFlow stamps=flow(JDBCType.TIMESTAMP);
            BindContract stamp=stamps.read(input,depth);
            BindContract part=stamp==null?null:stamp.civilPart(declared);
            if (part==null || part.exactCivil().isPresent()) return part;
            Set<TemporalAccessor> inputs=stamps.points.read(input,depth);
            if (inputs==null || inputs.size()>combinations) return part;
            combinations-=inputs.size();
            for (TemporalAccessor item:inputs) {
                if (!(item instanceof LocalDateTime)) return null;
                LocalDateTime value=(LocalDateTime)item;
                remember(call,declared==JDBCType.DATE?value.toLocalDate():value.toLocalTime());
            }
            return part;
        }

        private final Map<Expression,Map<TemporalAccessor,TemporalAccessor>> pointChanges=new IdentityHashMap<>();

        private final class CivilChoice {
            final ConditionalExpr expression;
            final Deque<Map<TemporalAccessor,TemporalAccessor>> steps;
            CivilChoice(ConditionalExpr expression,Deque<Map<TemporalAccessor,TemporalAccessor>> steps) {
                this.expression=expression;
                this.steps=steps;
            }
            TemporalAccessor resolve(boolean yes,int depth) {
                BindContract contract=read(yes?expression.getThenExpr():expression.getElseExpr(),depth+1);
                TemporalAccessor result=contract==null?null:contract.exactCivil().orElse(null);
                for (Map<TemporalAccessor,TemporalAccessor> step:steps) {
                    if (result==null) return null;
                    result=step.get(result);
                }
                return result;
            }
        }

        // Walk only unique local definitions and already evaluated operations.
        // Reapply their finite point mappings in source order without executing Java.
        private CivilChoice choice(Expression input) {
            Expression value=innerGroup(input);
            Deque<Map<TemporalAccessor,TemporalAccessor>> steps=new ArrayDeque<>();
            for (int i=0;i<64 && value!=null;i++) {
                if (value.isConditionalExpr()) return new CivilChoice(value.asConditionalExpr(),steps);
                if (value.isNameExpr()) {
                    List<Expression> origins=typedOrigins(value.asNameExpr(),expected);
                    if (origins.size()!=1) return null;
                    value=innerGroup(origins.get(0));
                } else if (value.isMethodCallExpr()) {
                    Map<TemporalAccessor,TemporalAccessor> changes=pointChanges.get(value);
                    if (changes==null) return null;
                    steps.push(changes);
                    value=innerGroup(value.asMethodCallExpr().getScope().orElse(null));
                } else return null;
            }
            return null;
        }

        // Only pair branches controlled by the same immutable boolean declaration.
        // Unknown correlation keeps the original interval without manufacturing points.
        private void correlate(MethodCallExpr call,CivilChoice day,CivilChoice time,int depth) {
            if (day==null || time==null) return;
            BooleanGuard a=stableGuard(day.expression.getCondition()),b=stableGuard(time.expression.getCondition());
            if (a==null || b==null || a.declaration!=b.declaration || a.known!=null || b.known!=null) return;
            boolean reverse=a.positive!=b.positive;
            combinations-=2;
            LocalDateTime[] pair=new LocalDateTime[2];
            for (int i=0;i<2;i++) {
                TemporalAccessor d=day.resolve(i==0,depth),t=time.resolve((i==0)!=reverse,depth);
                if (!(d instanceof LocalDate) || !(t instanceof LocalTime)) return;
                pair[i]=((LocalDate)d).atTime((LocalTime)t);
            }
            for (LocalDateTime point:pair) remember(call,point);
        }

        private BindContract timestamp(MethodCallExpr call,Expression day,Expression clock,int depth) {
            CivilFlow dates=flow(JDBCType.DATE),times=flow(JDBCType.TIME);
            BindContract date=dates.read(day,depth);
            if (date==null || date.allowsNull()) return null;
            BindContract time=clock!=null?times.read(clock,depth):call.getArguments().isEmpty()?
                    BindContract.civilTime(LocalTime.MIDNIGHT):times.fromComponents(call,depth);
            BindContract result=BindContract.atTime(date,time);
            if (result==null || result.exactCivil().isPresent()) return result;
            TemporalAccessor fixedDate=date.exactCivil().orElse(null),fixedTime=time.exactCivil().orElse(null);
            if (fixedDate==null && fixedTime==null) {
                if (clock!=null && combinations>=2) correlate(call,dates.choice(day),times.choice(clock),depth);
                return result;
            }
            Set<TemporalAccessor> varying=fixedDate==null?dates.points.read(day,depth):
                    clock==null?times.produced.get(call):times.points.read(clock,depth);
            if (varying==null || varying.size()>combinations) return result;
            combinations-=varying.size();
            for (TemporalAccessor point:varying) {
                TemporalAccessor d=fixedDate==null?point:fixedDate,t=fixedTime==null?point:fixedTime;
                if (!(d instanceof LocalDate) || !(t instanceof LocalTime)) return null;
                remember(call,((LocalDate)d).atTime((LocalTime)t));
            }
            return result;
        }

        @Override BindContract input(Expression value,int depth) {
            if (declared==JDBCType.TIME && value.isFieldAccessExpr()) {
                FieldAccessExpr field=value.asFieldAccessExpr();
                if (!expected.equals(staticType(field.getScope()))) return null;
                switch (field.getNameAsString()) {
                    case "MIN": case "MIDNIGHT": return BindContract.civilTime(LocalTime.MIDNIGHT);
                    case "MAX": return BindContract.civilTime(LocalTime.MAX);
                    case "NOON": return BindContract.civilTime(LocalTime.NOON);
                    default: return null;
                }
            }
            if (!value.isMethodCallExpr()) return null;
            MethodCallExpr call=value.asMethodCallExpr();
            if (!call.getScope().isPresent()) return null;
            Expression receiver=call.getScope().get();
            if (!expected.equals(staticType(receiver))) return combine(call,receiver,depth);
            if (declared==JDBCType.TIMESTAMP && "ofInstant".equals(call.getNameAsString()) && call.getArguments().size()==2) {
                try {
                    ZoneOffset zone=fixedOffset(call.getArgument(1),depth);
                    return projectOffsets(call,atOffset(call.getArgument(0),zone,depth));
                } catch (DateTimeException | ArithmeticException invalid) { return null; }
            }
            if (call.getNameAsString().equals("from") && call.getArguments().size()==1) {
                Expression input=call.getArgument(0);
                BindContract same=read(input,depth);
                if (same!=null) return forwarded(call,input,same,depth);
                if (declared==JDBCType.TIMESTAMP) return null;
                return component(call,input,depth);
            }
            if (declared==JDBCType.DATE && (call.getNameAsString().equals("ofEpochDay") ||
                    call.getNameAsString().equals("ofYearDay")) ||
                    declared==JDBCType.TIME && (call.getNameAsString().equals("ofNanoOfDay") ||
                    call.getNameAsString().equals("ofSecondOfDay"))) return fromComponents(call,depth);
            if (call.getNameAsString().equals("of")) {
                if (declared==JDBCType.TIMESTAMP && call.getArguments().size()==2)
                    return timestamp(call,call.getArgument(0),call.getArgument(1),depth);
                return fromComponents(call,depth);
            }
            if (!call.getNameAsString().equals("parse") || call.getArguments().isEmpty() ||
                    call.getArguments().size()>2) return null;
            Set<String> inputs=characters.read(call.getArgument(0),depth);
            if (inputs==null || inputs.isEmpty()) return null;
            List<DateTimeFormatter> formats=call.getArguments().size()==1?
                    Collections.singletonList(isoFormat()):formatters.read(call.getArgument(1),depth);
            if (formats==null || formats.isEmpty() || !reserve(1L*formats.size()*inputs.size())) return null;
            BindContract result=null;
            for (String literal:inputs) {
                if (literal==null || literal.length()>64) return null;
                for (DateTimeFormatter format:formats) {
                    try {
                        BindContract branch;
                        TemporalAccessor parsed;
                        if (declared==JDBCType.DATE) {
                            LocalDate date=LocalDate.parse(literal,format);
                            parsed=date;
                            branch=BindContract.civilDate(date);
                        } else if (declared==JDBCType.TIME) {
                            LocalTime time=LocalTime.parse(literal,format);
                            parsed=time;
                            branch=BindContract.civilTime(time);
                        } else {
                            LocalDateTime timestamp=LocalDateTime.parse(literal,format);
                            parsed=timestamp;
                            branch=BindContract.civilTimestamp(timestamp);
                        }
                        // A SMART formatter may silently change an invalid day or 24:00.
                        // Never carry that normalized value as exact source evidence.
                        if (format!=isoFormat() && !literal.equals(format.format(parsed))) return null;
                        if (formats.size()>1 || inputs.size()>1) remember(call,parsed);
                        result=result==null?branch:result.union(branch);
                        if (result==null) return null;
                    } catch (DateTimeException | IllegalArgumentException invalid) {
                        return null;
                    }
                }
            }
            return result;
        }

        // Only finite, evaluated factory outcomes may be formatted. The
        // interval used by SQL casts includes dates that Java never produced.
        private final Map<Expression,Set<TemporalAccessor>> produced=new IdentityHashMap<>();

        private void remember(Expression expression,TemporalAccessor value) {
            produced.computeIfAbsent(expression,key->new LinkedHashSet<>()).add(value);
        }

        private final ScalarFlow<Set<TemporalAccessor>> points=new ScalarFlow<Set<TemporalAccessor>>() {
            @Override Set<TemporalAccessor> evaluate(Expression source,int depth) {
                BindContract contract=CivilFlow.this.read(source,depth);
                if (contract==null || contract.allowsNull()) return null;
                TemporalAccessor exact=contract.exactCivil().orElse(null);
                if (exact!=null) return Collections.singleton(exact);
                if (produced.containsKey(source)) return produced.get(source);
                if (source.isEnclosedExpr()) return read(source.asEnclosedExpr().getInner(),depth);
                if (source.isCastExpr()) return read(source.asCastExpr().getExpression(),depth);
                List<Expression> branches;
                if (source.isNameExpr()) branches=typedOrigins(source.asNameExpr(),expected);
                else if (choiceValue(source)) branches=valueArms(source);
                else return null;
                Set<TemporalAccessor> values=new LinkedHashSet<>();
                for (Expression branch:branches) {
                    Set<TemporalAccessor> alternatives=read(branch,depth);
                    if (alternatives==null || alternatives.isEmpty()) return null;
                    values.addAll(alternatives);
                    if (values.size()>64) return null;
                }
                return values;
            }
        };

        private DateTimeFormatter isoFormat() {
            return declared==JDBCType.DATE?DateTimeFormatter.ISO_LOCAL_DATE:
                    declared==JDBCType.TIME?DateTimeFormatter.ISO_LOCAL_TIME:DateTimeFormatter.ISO_LOCAL_DATE_TIME;
        }

        private final ScalarFlow<List<DateTimeFormatter>> formatters=new ScalarFlow<List<DateTimeFormatter>>() {
            @Override List<DateTimeFormatter> evaluate(Expression source,int depth) {
                String owner="java.time.format.DateTimeFormatter";
                if (source.isEnclosedExpr()) return read(source.asEnclosedExpr().getInner(),depth);
                if (source.isNameExpr() || choiceValue(source)) {
                    List<Expression> origins=source.isNameExpr()?typedOrigins(source.asNameExpr(),owner):
                            valueArms(source);
                    List<DateTimeFormatter> merged=new ArrayList<>();
                    for (Expression origin:origins) {
                        List<DateTimeFormatter> path=read(origin,depth);
                        if (path==null || path.isEmpty() || !fits((long)path.size()+merged.size())) return null;
                        merged.addAll(path);
                    }
                    return merged;
                }
                if (source instanceof FieldAccessExpr) {
                    FieldAccessExpr field=source.asFieldAccessExpr();
                    if (!owner.equals(staticType(field.getScope()))) return Collections.emptyList();
                    String name=field.getNameAsString();
                    if (declared==JDBCType.DATE) {
                        switch (name) {
                            case "BASIC_ISO_DATE": return Collections.singletonList(DateTimeFormatter.BASIC_ISO_DATE);
                            case "ISO_WEEK_DATE": return Collections.singletonList(DateTimeFormatter.ISO_WEEK_DATE);
                            case "ISO_ORDINAL_DATE": return Collections.singletonList(DateTimeFormatter.ISO_ORDINAL_DATE);
                            default: break;
                        }
                    }
                    String iso=declared==JDBCType.DATE?"ISO_LOCAL_DATE":
                            declared==JDBCType.TIME?"ISO_LOCAL_TIME":"ISO_LOCAL_DATE_TIME";
                    return name.equals(iso)?Collections.singletonList(isoFormat()):Collections.emptyList();
                }
                if (!(source instanceof MethodCallExpr)) return Collections.emptyList();
                MethodCallExpr factory=source.asMethodCallExpr();
                if (!factory.getScope().isPresent()) return null;
                Expression receiver=factory.getScope().get();
                int count=factory.getArguments().size();
                if (factory.getNameAsString().equals("withResolverStyle") && count==1 &&
                        factory.getArgument(0).isFieldAccessExpr()) {
                    FieldAccessExpr style=factory.getArgument(0).asFieldAccessExpr();
                    if (!"java.time.format.ResolverStyle".equals(staticType(style.getScope()))) return null;
                    ResolverStyle mode;
                    switch (style.getNameAsString()) {
                        case "STRICT": mode=ResolverStyle.STRICT; break;
                        case "SMART": mode=ResolverStyle.SMART; break;
                        default: return null;
                    }
                    List<DateTimeFormatter> inherited=read(receiver,depth);
                    if (inherited==null) return null;
                    List<DateTimeFormatter> modified=new ArrayList<>(inherited.size());
                    for (DateTimeFormatter format:inherited) modified.add(format.withResolverStyle(mode));
                    return modified;
                }
                if (!owner.equals(staticType(receiver)) || !factory.getNameAsString().equals("ofPattern") ||
                        count<1 || count>2) return null;
                if (count==2) {
                    if (!factory.getArgument(1).isFieldAccessExpr()) return null;
                    FieldAccessExpr locale=factory.getArgument(1).asFieldAccessExpr();
                    if (!"java.util.Locale".equals(staticType(locale.getScope())) ||
                            !"ROOT".equals(locale.getNameAsString())) return null;
                }
                Set<String> patterns=characters.read(factory.getArgument(0),depth);
                if (patterns==null || !fits(patterns.size())) return Collections.emptyList();
                List<DateTimeFormatter> result=new ArrayList<>();
                for (String pattern:patterns) {
                    if (!JavaTemporalPattern.numericCivil(pattern)) return Collections.emptyList();
                    try { result.add(DateTimeFormatter.ofPattern(pattern,Locale.ROOT)); }
                    catch (IllegalArgumentException invalid) { return Collections.emptyList(); }
                }
                return result;
            }
        };

        // Keep actual months until a day has been selected. A month interval
        // would invent invalid leap days between two valid Java branches.
        private final ScalarFlow<Set<YearMonth>> months=new ScalarFlow<Set<YearMonth>>() {
            @Override Set<YearMonth> evaluate(Expression source,int depth) {
                String owner="java.time.YearMonth";
                if (source.isEnclosedExpr()) return read(source.asEnclosedExpr().getInner(),depth);
                Set<YearMonth> result=new LinkedHashSet<>();
                if (source.isNameExpr() || choiceValue(source)) {
                    List<Expression> origins=source.isNameExpr()?typedOrigins(source.asNameExpr(),owner):
                            valueArms(source);
                    for (Expression origin:origins) {
                        Set<YearMonth> values=read(origin,depth);
                        if (values==null || values.isEmpty()) return null;
                        result.addAll(values);
                        if (result.size()>64) return null;
                    }
                    return result.isEmpty()?null:result;
                }
                if (!source.isMethodCallExpr()) return null;
                MethodCallExpr call=source.asMethodCallExpr();
                Expression scope=call.getScope().orElse(null);
                if (scope==null) return null;
                String method=call.getNameAsString();
                int count=call.getArguments().size();
                try {
                    if (owner.equals(staticType(scope))) {
                        if (method.equals("of") && count==2) {
                            long[][] parts=new long[2][];
                            if (componentPaths(call,depth,parts,false,true)==0) return null;
                            for (long year:parts[0]) for (long month:parts[1])
                                result.add(YearMonth.of((int)year,(int)month));
                        } else if (method.equals("from") && count==1) {
                            Expression input=call.getArgument(0);
                            Set<TemporalAccessor> values=points.read(input,depth);
                            if (values==null) values=flow(JDBCType.TIMESTAMP).points.read(input,depth);
                            if (values==null || !reserve(values.size())) return null;
                            for (TemporalAccessor value:values) result.add(YearMonth.from(value));
                        } else if (method.equals("parse") && (count==1 || count==2)) {
                            Set<String> inputs=characters.read(call.getArgument(0),depth);
                            if (inputs==null || inputs.isEmpty()) return null;
                            if (count==1) {
                                if (!reserve(inputs.size())) return null;
                                for (String input:inputs) {
                                    if (input==null || input.length()>64) return null;
                                    result.add(YearMonth.parse(input));
                                }
                            } else {
                                List<DateTimeFormatter> masks=formatters.read(call.getArgument(1),depth);
                                if (masks==null || masks.isEmpty() || !reserve(1L*inputs.size()*masks.size())) return null;
                                for (String input:inputs) for (DateTimeFormatter mask:masks) {
                                    if (input==null || input.length()>64) return null;
                                    YearMonth month=YearMonth.parse(input,mask);
                                    if (!input.equals(month.format(mask))) return null;
                                    result.add(month);
                                }
                            }
                        } else return null;
                    } else {
                        if (count!=1 || !(method.equals("plusYears") || method.equals("minusYears") ||
                                method.equals("plusMonths") || method.equals("minusMonths"))) return null;
                        Set<YearMonth> base=read(scope,depth);
                        Integral amounts=components.read(call.getArgument(0),depth);
                        if (base==null || base.isEmpty() || amounts==null || amounts.overflow || components.mayThrow ||
                                amounts.points.length==0 || !reserve(1L*base.size()*amounts.points.length)) return null;
                        for (YearMonth month:base) for (long offset:amounts.points) {
                            long delta=method.startsWith("minus")?Math.negateExact(offset):offset;
                            result.add(method.endsWith("Years")?month.plusYears(delta):month.plusMonths(delta));
                        }
                    }
                } catch (DateTimeException | ArithmeticException invalid) { return null; }
                return result.isEmpty()?null:result;
            }
        };

        private BindContract monthDay(MethodCallExpr call,Expression receiver,int depth) {
            Set<YearMonth> values=months.read(receiver,depth);
            if (values==null || values.isEmpty()) return null;
            boolean last=call.getArguments().isEmpty();
            Integral days=last?null:components.read(call.getArgument(0),depth);
            if (!last && (days==null || days.type==JDBCType.BIGINT || components.mayThrow || days.overflow ||
                    days.points.length==0 || days.low<1 || days.high>31)) return null;
            long[] choices=last?new long[]{0}:days.points;
            if (!reserve(1L*choices.length*values.size())) return null;
            BindContract result=null;
            for (YearMonth month:values) for (long day:choices) {
                if (!last && !month.isValidDay((int)day)) return null;
                LocalDate date=last?month.atEndOfMonth():month.atDay((int)day);
                BindContract branch;
                try { branch=BindContract.civilDate(date); }
                catch (IllegalArgumentException outsideCivilRange) { return null; }
                remember(call,date);
                result=result==null?branch:result.union(branch);
                if (result==null) return null;
            }
            return result;
        }

        private int componentPaths(MethodCallExpr call,int depth,long[][] choices,boolean longInput,boolean allowMonth) {
            int size=1;
            for (int i=0;i<choices.length;i++) {
                Expression argument=call.getArgument(i);
                if (i==1 && allowMonth && argument.isFieldAccessExpr() &&
                        "java.time.Month".equals(staticType(argument.asFieldAccessExpr().getScope()))) {
                    try { choices[i]=new long[]{Month.valueOf(argument.asFieldAccessExpr().getNameAsString()).getValue()}; }
                    catch (IllegalArgumentException unknown) { return 0; }
                    continue;
                }
                Integral part=components.read(argument,depth);
                if (part==null || components.mayThrow || part.overflow || part.points.length==0 ||
                        !longInput && (part.type==JDBCType.BIGINT || part.low<Integer.MIN_VALUE || part.high>Integer.MAX_VALUE)) return 0;
                if (!fits((long)part.points.length*size)) {
                    if (scalarLimit==null) scalarLimit=argument;
                    return 0;
                }
                choices[i]=part.points;
                size*=part.points.length;
            }
            combinations-=size;
            return size;
        }

        // An interval is not a set of valid calendar components. Only enumerate proved
        // integer alternatives, with a shared limit across all paths to this binding.
        private BindContract fromComponents(MethodCallExpr call,int depth) {
            int count=call.getArguments().size();
            boolean timeOnly=declared==JDBCType.TIME;
            String factory=call.getNameAsString();
            boolean yearDay=factory.equals("ofYearDay");
            boolean longInput=factory.equals("ofEpochDay") || factory.equals("ofNanoOfDay") || factory.equals("ofSecondOfDay");
            if (longInput?count!=1:yearDay?count!=2:declared==JDBCType.DATE?count!=3:
                    timeOnly?count<2 || count>4:count<5 || count>7) return null;
            long[][] choices=new long[count][];
            int size=componentPaths(call,depth,choices,longInput,!timeOnly && !yearDay);
            if (size==0) return null;
            int[] fields=new int[7];
            BindContract result=null;
            for (int path=0;path<size;path++) {
                try {
                    BindContract branch;
                    if (longInput) {
                        long amount=choices[0][path];
                        if (declared==JDBCType.DATE) branch=BindContract.civilDate(LocalDate.ofEpochDay(amount));
                        else branch=BindContract.civilTime(factory.equals("ofNanoOfDay")?
                                LocalTime.ofNanoOfDay(amount):LocalTime.ofSecondOfDay(amount));
                    } else {
                        int index=path;
                        for (int i=0;i<count;i++) {
                            long[] points=choices[i];
                            fields[timeOnly?i+3:i]=(int)points[index%points.length];
                            index/=points.length;
                        }
                        if (timeOnly) branch=BindContract.civilTime(LocalTime.of(fields[3],fields[4],fields[5],fields[6]));
                        else {
                            LocalDate day=yearDay?LocalDate.ofYearDay(fields[0],fields[1]):LocalDate.of(fields[0],fields[1],fields[2]);
                            branch=declared==JDBCType.DATE?BindContract.civilDate(day):
                                    BindContract.civilTimestamp(day.atTime(fields[3],fields[4],fields[5],fields[6]));
                        }
                    }
                    if (size>1) {
                        TemporalAccessor point=branch.exactCivil().orElse(null);
                        if (point==null) return null;
                        remember(call,point);
                    }
                    result=result==null?branch:result.union(branch);
                    if (result==null) return null;
                } catch (DateTimeException | IllegalArgumentException invalid) {
                    return null;
                }
            }
            return result;
        }
    }

    private JDBCType declaredJdbcType(Expression value,boolean allowSqlType) {
        JDBCType code=new JdbcTypeFlow(false).read(value,0);
        return code!=null || !allowSqlType?code:new JdbcTypeFlow(true).read(value,0);
    }

    // Keep the int and SQLType overloads distinct through every reaching definition.
    private final class JdbcTypeFlow extends ScalarFlow<JDBCType> {
        private final boolean sqlType;

        JdbcTypeFlow(boolean sqlType) { this.sqlType=sqlType; }

        @Override JDBCType evaluate(Expression value,int depth) {
            if (value.isEnclosedExpr()) return read(value.asEnclosedExpr().getInner(),depth);
            if (choiceValue(value)) return agreedArms(value,depth);
            if (value.isNameExpr()) {
                NameExpr use=value.asNameExpr();
                List<Expression> origins=typedOrigins(use,sqlType?"java.sql.JDBCType":"int");
                if (sqlType && origins.isEmpty()) origins=typedOrigins(use,"java.sql.SQLType");
                JDBCType agreed=null;
                for (Expression origin:origins) {
                    JDBCType next=read(origin,depth);
                    if (next==null || agreed!=null && agreed!=next) return null;
                    agreed=next;
                }
                return agreed;
            }
            if (!value.isFieldAccessExpr()) return null;
            FieldAccessExpr field=value.asFieldAccessExpr();
            String owner=sqlType?"java.sql.JDBCType":"java.sql.Types";
            return owner.equals(staticType(field.getScope()))?jdbcConstant(field):null;
        }
    }

    private static JDBCType jdbcConstant(FieldAccessExpr field) {
        switch (field.getNameAsString()) {
            case "DATE": return JDBCType.DATE;
            case "TIME": return JDBCType.TIME;
            case "TIMESTAMP": return JDBCType.TIMESTAMP;
            case "SMALLINT": return JDBCType.SMALLINT;
            case "INTEGER": return JDBCType.INTEGER;
            case "BIGINT": return JDBCType.BIGINT;
            case "NUMERIC": return JDBCType.NUMERIC;
            case "DECIMAL": return JDBCType.DECIMAL;
            case "VARCHAR": return JDBCType.VARCHAR;
            case "NVARCHAR": return JDBCType.NVARCHAR;
            case "VARBINARY": return JDBCType.VARBINARY;
            default: return null;
        }
    }

    private BindContract characterSetter(Expression value,JDBCType jdbc) {
        if (value.isNullLiteralExpr()) return BindContract.sqlNull(jdbc);
        BindContract input=characterArgument(value,0);
        return input==null || jdbc==JDBCType.VARCHAR?input:input.nationalCharacterInput();
    }

    private BindContract characterArgument(Expression value,int depth) {
        return characterArgument(value,depth,false);
    }

    private BindContract characterArgument(Expression value,int depth,boolean dto) {
        CharacterFlow flow=new CharacterFlow(dto);
        Set<String> alternatives=flow.read(value,depth);
        if (flow.limited()) return null;
        return alternatives==null?flow.capacities.get(value):flow.textContract(alternatives);
    }

    // Refine a use, never the cached set at its definition. Only an immutable
    // local with a single reaching declaration can inherit an enclosing test.
    private <T> Set<T> guardedValues(NameExpr use,Set<T> values) {
        if (values==null || !values.contains(null)) return values;
        Boolean isNull=nullGuard(use);
        if (isNull==null) return values;
        if (isNull) return Collections.singleton(null);
        Set<T> present=new LinkedHashSet<>(values);
        present.remove(null);
        return present.isEmpty()?null:present;
    }

    private Boolean nullGuard(NameExpr use) {
        MethodDeclaration method=ancestor(use,MethodDeclaration.class).orElse(null);
        if (method==null) return null;
        MethodScope scope=scopes.computeIfAbsent(method,MethodScope::new);
        if (scope.guardFacts.containsKey(use)) return scope.guardFacts.get(use);
        Node slot=referenceDeclaration(use,use);
        if (!(slot instanceof VariableDeclarator) && !(slot instanceof Parameter)) return null;
        Boolean result=dominatingGuard(scope,use,slot,method,false);
        scope.guardFacts.put(use,result);
        return result;
    }

    private Boolean dominatingGuard(MethodScope scope,NameExpr use,Node slot,MethodDeclaration method,boolean truth) {
        int declaration=start(slot);
        // A write kills older facts. A guard after a completed branch can
        // constrain its joined value. Never lift a guard past a possible
        // write in the same branch, loop or deferred callback.
        String slotName=slot instanceof Parameter?((Parameter)slot).getNameAsString():((VariableDeclarator)slot).getNameAsString();
        List<NameExpr> writes=scope.writes.getOrDefault(slotName,Collections.emptyList());
        if (writes.size()>128) return null;
        for (NameExpr write:writes) {
            Expression operand=outerGroup(write);
            Node assignment=operand.getParentNode().orElse(null);
            Node statement=assignment==null?null:assignment.getParentNode().orElse(null);
            if (!(assignment instanceof AssignExpr) || !(statement instanceof ExpressionStmt)) return null;
            BlockStmt body=method.getBody().orElse(null);
            Node root=statement.getParentNode().orElse(null)==body?statement:assignmentRoot(statement,body);
            if (root==null) return null;
            if (before(root,use)) declaration=Math.max(declaration,start(statement));
            else if (!before(use,root)) return null;
        }
        int[] budget={128};
        Node child=use;
        for (int depth=0;depth<64;depth++) {
            Node parent=child.getParentNode().orElse(null);
            if (parent==null || parent==method || parent instanceof LambdaExpr ||
                    parent instanceof BodyDeclaration || anonymousCreation(parent)) break;
            Expression test=null;
            boolean positive=false;
            if (parent instanceof ConditionalExpr) {
                ConditionalExpr choice=(ConditionalExpr)parent;
                if (child!=choice.getCondition()) {
                    test=choice.getCondition();
                    positive=child==choice.getThenExpr();
                }
            } else if (parent instanceof IfStmt) {
                IfStmt branch=(IfStmt)parent;
                if (child!=branch.getCondition()) {
                    test=branch.getCondition();
                    positive=child==branch.getThenStmt();
                }
            }
            if (parent instanceof BinaryExpr) {
                BinaryExpr binary=(BinaryExpr)parent;
                if (child==binary.getRight() && (binary.getOperator()==BinaryExpr.Operator.AND ||
                        binary.getOperator()==BinaryExpr.Operator.OR)) {
                    test=binary.getLeft();
                    positive=binary.getOperator()==BinaryExpr.Operator.AND;
                }
            } else if (parent instanceof BlockStmt && child instanceof Statement) {
                // Only a direct sibling with an unconditional exit dominates this use.
                // In particular, a return inside try/finally or a nested conditional
                // cannot be assumed to remove a reaching definition.
                List<IfStmt> exits=scope.exitsByBlock.getOrDefault(parent,Collections.emptyList());
                int low=0,high=exits.size();
                while (low<high) {
                    int mid=(low+high)>>>1;
                    if (start(exits.get(mid))<start(child)) low=mid+1;
                    else high=mid;
                }
                for (int i=low-1;i>=0 && --budget[0]>=0;i--) {
                    IfStmt branch=exits.get(i);
                    if (start(branch)<=declaration) break;
                    Boolean proved=guardFact(branch.getCondition(),!exits(branch.getThenStmt()),slot,truth,budget,0);
                    if (proved!=null) return proved;
                }
            }
            child=parent;
            if (test!=null && start(test)>declaration) {
                Boolean proved=guardFact(test,positive,slot,truth,budget,0);
                if (proved!=null) return proved;
            }
        }
        return null;
    }

    private static boolean exits(Statement statement) {
        if (statement==null) return false;
        if (statement.isBlockStmt()) {
            BlockStmt block=statement.asBlockStmt();
            if (block.getStatements().isEmpty()) return false;
            statement=block.getStatement(block.getStatements().size()-1);
        }
        return statement.isReturnStmt() || statement.isThrowStmt();
    }

    private Boolean guardFact(Expression test,boolean positive,Node slot,boolean truth,int[] budget,int depth) {
        if (depth>24 || --budget[0]<0) return null;
        GuardTest guard=guardAlias(guardTest(test,positive),slot);
        if (guard==null) return null;
        test=guard.operand;
        positive=guard.positive;
        if (test.isNameExpr()) return truth!=guard.nullTest && referenceDeclaration(test,test)==slot?positive:null;
        if (guard.nullTest || !test.isBinaryExpr()) return null;
        BinaryExpr comparison=test.asBinaryExpr();
        BinaryExpr.Operator operator=comparison.getOperator();
        if (operator==BinaryExpr.Operator.AND || operator==BinaryExpr.Operator.OR) {
            Boolean left=guardFact(comparison.getLeft(),positive,slot,truth,budget,depth+1);
            Boolean right=guardFact(comparison.getRight(),positive,slot,truth,budget,depth+1);
            // A true conjunction or false disjunction proves both operands.
            // Otherwise every alternative must imply the same fact.
            if (positive==(operator==BinaryExpr.Operator.AND)) {
                if (left==null) return right;
                if (right==null) return left;
            }
            return Objects.equals(left,right)?left:null;
        }
        return null;
    }

    /** Bounded scalar evaluation. No application code is loaded. */
    private abstract class ScalarFlow<T> {
        int remaining=512;
        private final Map<Expression,T> resolved=new IdentityHashMap<>();

        private boolean limited;

        final boolean limited() { return limited || remaining<0; }

        final T read(Expression expr,int depth) {
            if (expr==null || limited()) return null;
            if (resolved.containsKey(expr)) return resolved.get(expr);
            if (depth>24 || --remaining<0) {
                if (scalarLimit==null) scalarLimit=expr;
                limited=true;
                return null;
            }
            if ((remaining&63)==0) SqlEngine.checkAnalysisCancellation();
            // Reserve the expression before descending. Exhausting the budget
            // also invalidates enclosing computations that allow unknown inputs.
            resolved.put(expr,null);
            T result=evaluate(expr,depth+1);
            if (limited()) {
                if (scalarLimit==null) scalarLimit=expr;
                return null;
            }
            resolved.put(expr,result);
            return result;
        }

        final T agreedArms(Expression expression,int depth) {
            T agreed=null;
            for (Expression arm:allArms(expression)) {
                T value=read(arm,depth);
                if (value==null || agreed!=null && !agreed.equals(value)) return null;
                agreed=value;
            }
            return agreed;
        }

        abstract T evaluate(Expression expr,int depth);
    }

    private final class CharacterFlow extends ScalarFlow<Set<String>> {
        private final EnumMap<JDBCType,CivilFlow> civil=new EnumMap<>(JDBCType.class);
        private int formatBudget=64;

        private CivilFlow civilSource(Expression value,int depth) {
            for (JDBCType type:Arrays.asList(JDBCType.DATE,JDBCType.TIME,JDBCType.TIMESTAMP)) {
                CivilFlow flow=civil.get(type);
                if (flow==null) flow=new CivilFlow(type,civil,this);
                if (flow.read(value,depth)!=null) return flow;
            }
            return null;
        }

        private Set<String> formattedCivil(Expression value,Expression formatter,int depth) {
            CivilFlow flow=civilSource(value,depth);
            if (flow==null) return null;
            Set<TemporalAccessor> values=flow.points.read(value,depth);
            if (values==null || values.isEmpty()) return null;
            List<DateTimeFormatter> formats=flow.formatters.read(formatter,depth);
            if (formats==null || formats.isEmpty() || formats.size()>formatBudget/values.size()) return null;
            formatBudget-=formats.size()*values.size();
            Set<String> results=new LinkedHashSet<>();
            for (DateTimeFormatter format:formats) for (TemporalAccessor point:values) {
                try { results.add(format.format(point)); }
                catch (DateTimeException invalidFields) { return null; }
            }
            return results;
        }

        private final boolean dto;

        private final IntegralFlow integers;
        CharacterFlow() { this(false); }
        CharacterFlow(boolean dto) { this(dto,new IntegralFlow()); }
        CharacterFlow(boolean dto,IntegralFlow integers) {
            this.dto=dto;
            this.integers=integers;
            integers.characters=this;
        }

        private Integral integral(Expression expr,int depth) {
            Integral value=integers.read(expr,depth);
            return integers.mayThrow?null:value;
        }

        private BindContract textContract(Set<String> alternatives) {
            BindContract result=null;
            for (String text:alternatives) {
                BindContract branch;
                try { branch=dto?BindContract.dtoCharacterCapacity(text):BindContract.varchar(text); }
                catch (IllegalArgumentException invalid) { return null; }
                if (branch==null) return null;
                result=result==null?branch:dto?result.combinedCapacity(branch):result.union(branch);
                if (result==null) return null;
            }
            return result;
        }

        // Only the binding consumer may use a capacity. Formatters, parsers
        // and replacement patterns still require every exact alternative.
        private final Map<Expression,BindContract> capacities=new IdentityHashMap<>();

        private Set<String> alternatives(Expression owner,List<Expression> origins,int depth) {
            Set<String> exact=new LinkedHashSet<>();
            BindContract bounds=null;
            for (Expression origin:origins) {
                Set<String> values=read(origin,depth);
                if (bounds==null && values!=null) {
                    exact.addAll(values);
                    if (exact.size()<=32) continue;
                    bounds=textContract(exact);
                } else {
                    BindContract next=values==null?capacities.get(origin):textContract(values);
                    if (next==null) return null;
                    if (bounds==null && !exact.isEmpty()) {
                        bounds=textContract(exact);
                        if (bounds==null) return null;
                    }
                    bounds=bounds==null?next:bounds.combinedCapacity(next);
                }
                if (bounds==null) return null;
            }
            if (bounds==null) return exact.isEmpty()?null:exact;
            capacities.put(owner,bounds.characterCapacity());
            return null;
        }

        private DecimalFlow numbers;
        private DecimalFlow decimals() {
            if (numbers==null) numbers=new DecimalFlow(this);
            return numbers;
        }

        @Override Set<String> evaluate(Expression expr,int depth) {
            if (expr.isEnclosedExpr()) return alternatives(expr,Collections.singletonList(expr.asEnclosedExpr().getInner()),depth);
            if (expr.isNullLiteralExpr()) return Collections.singleton(null);
            if (expr.isStringLiteralExpr()) {
                String text=expr.asStringLiteralExpr().asString();
                return text.length()>512?null:Collections.singleton(text);
            }
            if (expr.isNameExpr()) {
                NameExpr name=expr.asNameExpr();
                MethodDeclaration method=ancestor(name,MethodDeclaration.class).orElse(null);
                if (method==null) return null;
                MethodScope scope=scopes.computeIfAbsent(method,MethodScope::new);
                String key=name.getNameAsString();
                List<VariableDeclarator> declarations=scope.variables.getOrDefault(key,Collections.emptyList());
                if (declarations.size()!=1 || scope.parameters.containsKey(key)) return null;
                VariableDeclarator local=declarations.get(0);
                if (dtoValueType(local.getTypeAsString())!=MapperSymbol.ValueType.STRING && !local.getType().isVarType())
                    return null;
                Set<String> exact=alternatives(expr,scalarOrigins(name,local,scope),depth);
                if (exact!=null) return guardedValues(name,exact);
                BindContract evidence=capacities.get(expr);
                if (evidence!=null && evidence.allowsNull()) {
                    Boolean isNull=nullGuard(name);
                    if (isNull!=null) {
                        BindContract narrowed=evidence.guardedReference(isNull);
                        if (narrowed==null) capacities.remove(expr);
                        else capacities.put(expr,narrowed);
                    }
                }
                return null;
            }
            if (choiceValue(expr)) return alternatives(expr,valueArms(expr),depth);
            if (expr.isBinaryExpr() && expr.asBinaryExpr().getOperator()==BinaryExpr.Operator.PLUS) {
                BinaryExpr plus=expr.asBinaryExpr();
                Set<String> left=read(plus.getLeft(),depth),right=read(plus.getRight(),depth);
                // Convert only the numeric operand of a string concatenation. An inner
                // arithmetic subtree must finish Java promotion and addition first.
                boolean boundedLeft=capacities.containsKey(plus.getLeft()),boundedRight=capacities.containsKey(plus.getRight());
                if (left==null && !boundedLeft && (right!=null || boundedRight) && !plus.getRight().isNullLiteralExpr())
                    left=integralText(plus.getLeft(),depth,false);
                else if (right==null && !boundedRight && (left!=null || boundedLeft) && !plus.getLeft().isNullLiteralExpr())
                    right=integralText(plus.getRight(),depth,false);
                return concatenate(expr,plus.getLeft(),left,plus.getRight(),right,true);
            }
            if (!expr.isMethodCallExpr()) return null;
            MethodCallExpr call=expr.asMethodCallExpr();
            if (!call.getScope().isPresent()) return null;
            int arity=call.getArguments().size();
            String method=call.getNameAsString();
            if (arity==1 && method.equals("format")) {
                Expression receiver=call.getScope().get(),argument=call.getArgument(0);
                Set<String> text=formattedCivil(receiver,argument,depth);
                return text!=null?text:formattedCivil(argument,receiver,depth);
            }
            if (arity==1 && (method.equals("valueOf") || method.equals("toString")) ||
                    arity>=2 && (method.equals("format") || method.equals("join"))) {
                Expression owner=call.getScope().get();
                String type=javaLangOwner(owner);
                if (type.isEmpty() && method.equals("toString") && arity==1) {
                    Set<BigDecimal> integers=decimals().unscaled(owner,depth);
                    if (integers==null || integers.contains(null)) return null;
                    long[] radices=indices(call.getArgument(0),depth);
                    if (radices==null || (long)integers.size()*radices.length>remaining) return null;
                    TextOutcomes rendered=new TextOutcomes();
                    for (BigDecimal value:integers) for (long radix:radices) {
                        // Require an explicit valid radix rather than guessing a caller's intent.
                        if (radix<Character.MIN_RADIX || radix>Character.MAX_RADIX || --remaining<0 ||
                                !rendered.add(value.unscaledValue().toString((int)radix))) return null;
                    }
                    return rendered.finish(expr);
                }
                if (type.isEmpty()) return null;
                if (method.equals("format") && type.equals("java.lang.String")) return format(call,depth);
                if (method.equals("join") && type.equals("java.lang.String")) return joinArguments(call,depth);
                if (method.equals("valueOf") && type.equals("java.lang.String")) {
                    Expression arg=call.getArgument(0);
                    // A bare null can resolve to the char[] overload, which throws.
                    if (arg.isNullLiteralExpr()) return null;
                    Set<String> values=read(arg,depth);
                    if (values!=null && (arg.isNameExpr() || values.size()!=1 || !values.contains(null)))
                        return join(Collections.singleton(""),values,true);
                    BindContract bound=capacities.get(arg);
                    if (bound!=null) {
                        BindContract result=BindContract.varchar("").concatenatedCapacity(bound,true);
                        if (result!=null) capacities.put(call,result);
                        return null;
                    }
                    Set<String> integral=integralText(arg,depth,false);
                    if (integral!=null) return integral;
                    Set<BigDecimal> numeric=decimals().numericObject(arg,depth);
                    if (numeric==null) return null;
                    TextOutcomes strings=new TextOutcomes();
                    for (BigDecimal value:numeric) if (!strings.add(String.valueOf(value))) return null;
                    return strings.finish(expr);
                }
                if (method.equals("toString") && (type.equals("java.lang.Integer") || type.equals("java.lang.Long")))
                    return integralText(call.getArgument(0),depth,type.equals("java.lang.Integer"));
            }
            if (arity==0 && (method.equals("toPlainString") || method.equals("toEngineeringString") ||
                    method.equals("toString"))) {
                Expression scope=call.getScope().get();
                Set<BigDecimal> values=method.equals("toString")?decimals().numericObject(scope,depth):decimals().read(scope,depth);
                if (values==null || values.contains(null)) return null;
                TextOutcomes rendered=new TextOutcomes();
                for (BigDecimal n:values) {
                    if (!rendered.add(method.equals("toPlainString")?n.toPlainString():
                            method.equals("toEngineeringString")?n.toEngineeringString():n.toString())) return null;
                }
                return rendered.finish(expr);
            }
            Set<String> receiver=read(call.getScope().get(),depth);
            if (method.equals("concat") && arity==1 && (receiver!=null || capacities.containsKey(call.getScope().get())))
                return concatenate(expr,call.getScope().get(),receiver,call.getArgument(0),read(call.getArgument(0),depth),false);
            if (receiver==null) {
                BindContract bound=capacities.get(call.getScope().get());
                if (bound!=null) {
                    BindContract projected=project(call,bound,depth);
                    if (projected!=null) capacities.put(expr,projected);
                }
                return null;
            }
            if (receiver.contains(null)) return null;
            TextOutcomes result=new TextOutcomes();
            if (method.equals("replace") && arity==2) {
                Set<String> targets=read(call.getArgument(0),depth),replacements=read(call.getArgument(1),depth);
                if (targets==null || replacements==null || targets.contains(null) || replacements.contains(null)) return null;
                for (String text:receiver) for (String target:targets) for (String replacement:replacements) {
                    if (--remaining<0) return null;
                    if (!replacementFits(text,target,replacement) || !result.add(text.replace(target,replacement))) return null;
                }
            } else if (method.equals("repeat") && arity==1) {
                long[] counts=indices(call.getArgument(0),depth);
                if (counts==null) return null;
                for (String text:receiver) for (long count:counts) {
                    if (--remaining<0 || count>512 || count*text.length()>512) return null;
                    StringBuilder repeated=new StringBuilder();
                    for (int i=0;i<count;i++) repeated.append(text);
                    if (!result.add(repeated.toString())) return null;
                }
            } else if (method.equals("trim") && arity==0) {
                for (String text:receiver) if (!result.add(text.trim())) return null;
            } else if (method.equals("substring") && (arity==1 || arity==2)) {
                long[] starts=indices(call.getArgument(0),depth),ends=arity==2?indices(call.getArgument(1),depth):new long[]{0};
                if (starts==null || ends==null) return null;
                for (String text:receiver) for (long start:starts) for (long end:ends) {
                    long limit=arity==1?text.length():end;
                    if (--remaining<0 || !Span.scalarRange(text,start,limit)) return null;
                    if (!result.add(text.substring((int)start,(int)limit))) return null;
                }
            } else return null;
            return result.finish(expr);
        }

        private boolean replacementFits(String text,String target,String replacement) {
            int extra=replacement.length()-target.length();
            if (extra<=0) return true;
            if (target.isEmpty()) return text.length()+(text.length()+1L)*extra<=512;
            int size=text.length();
            for (int pos=text.indexOf(target);pos>=0;pos=text.indexOf(target,pos+target.length())) {
                size+=extra;
                if (size>512) return false;
            }
            return true;
        }

        // Publish only after every reachable value and index has been checked.
        private final class TextOutcomes {
            private final Set<String> exact=new LinkedHashSet<>();
            private BindContract bounds;

            boolean add(String value) {
                if (bounds==null) {
                    exact.add(value);
                    if (exact.size()<=32) return true;
                    bounds=textContract(exact);
                    exact.clear();
                } else {
                    bounds=bounds.combinedCapacity(textContract(Collections.singleton(value)));
                }
                return bounds!=null;
            }

            Set<String> finish(Expression owner) {
                if (bounds==null) return exact;
                capacities.put(owner,bounds);
                return null;
            }
        }

        private BindContract project(MethodCallExpr call,BindContract input,int depth) {
            String method=call.getNameAsString();
            int arity=call.getArguments().size();
            if (method.equals("trim") && arity==0) return input.trimmedCapacity();
            boolean repeat=method.equals("repeat");
            if (repeat?arity!=1:!method.equals("substring") || arity<1 || arity>2) return null;
            long[] starts=indices(call.getArgument(0),depth),ends=arity==2?indices(call.getArgument(1),depth):new long[]{0};
            if (starts==null || ends==null) return null;
            BindContract result=null;
            for (long start:starts) for (long end:ends) {
                if (--remaining<0) return null;
                BindContract branch=repeat?input.repeatedCapacity(start):input.substringCapacity(start,arity==2?end:null);
                if (branch==null) return null;
                result=result==null?branch:result.combinedCapacity(branch);
                if (result==null) return null;
            }
            return result;
        }

        // Only fixed, locale-independent conversion specifications reach Formatter.
        private Set<String> format(MethodCallExpr call,int depth) {
            try { return formatArguments(call,depth); }
            catch (IllegalFormatException invalidFormat) { return null; }
        }

        private Set<String> formatArguments(MethodCallExpr call,int depth) {
            if (call.getArguments().size()<2 || call.getArguments().size()>130) return null;
            if (!call.getArgument(0).isFieldAccessExpr()) return null;
            FieldAccessExpr locale=call.getArgument(0).asFieldAccessExpr();
            if (!"java.util.Locale".equals(staticType(locale.getScope())) ||
                    !("ROOT".equals(locale.getNameAsString()) || "US".equals(locale.getNameAsString()))) return null;
            Expression pattern=innerGroup(call.getArgument(1));
            String constant=constantName(pattern);
            Set<String> masks=constant==null?read(pattern,depth):Collections.singleton(constant);
            if (masks==null || masks.isEmpty() || masks.size()>32) return null;
            Set<String> outputs=new LinkedHashSet<>();
            for (String mask:masks) {
                if (mask==null || mask.length()>512 || --remaining<0) return null;
                Set<String> values=renderMask(call,depth,mask);
                if (values==null) return null;
                outputs.addAll(values);
                if (outputs.size()>32) return null;
            }
            return outputs;
        }

        // Formatter evaluates the argument array once. Keep the selected value
        // for each physical slot until all of its conversions have been read.
        private Set<String> renderMask(MethodCallExpr call,int depth,String mask) {
            Map<Integer,List<Object>> arguments=new LinkedHashMap<>();
            List<String> pieces=new ArrayList<>();
            List<Integer> slots=new ArrayList<>();
            int ordinary=2,previous=-1;
            BitSet used=new BitSet();
            for (int i=0;i<mask.length();) {
                int next=mask.indexOf('%',i);
                if (next<0) next=mask.length();
                if (next>i) { pieces.add(mask.substring(i,next)); slots.add(-1); }
                if (next==mask.length()) break;
                if (next+1==mask.length()) return null;
                i=next+1;
                if (mask.charAt(i)=='%') {
                    pieces.add("%"); slots.add(-1);
                    i++;
                    continue;
                }
                // Explicit positions do not advance the ordinary argument cursor.
                int indexEnd=i;
                while (indexEnd<mask.length() && mask.charAt(indexEnd)>='0' && mask.charAt(indexEnd)<='9') indexEnd++;
                int argument=-1;
                if (indexEnd>i && indexEnd<mask.length() && mask.charAt(indexEnd)=='$') {
                    if (indexEnd-i>5) return null;
                    int position=0;
                    while (i<indexEnd) position=position*10+mask.charAt(i++)-'0';
                    if (position==0) return null;
                    argument=position+1;
                    i++;
                }
                int flags=i;
                while (i<mask.length() && "-#+ 0,(<".indexOf(mask.charAt(i))>=0) i++;
                if (i-flags>8) return null;
                String options=mask.substring(flags,i);
                if (options.indexOf('<')>=0) {
                    if (argument>=0 || previous<2 || options.indexOf('<')!=options.lastIndexOf('<')) return null;
                    argument=previous;
                    options=options.replace("<","");
                }
                if (argument<0) argument=ordinary++;
                if (argument>=call.getArguments().size()) return null;
                Expression value=call.getArgument(argument);
                previous=argument;
                used.set(argument);
                int start=i;
                while (i<mask.length() && mask.charAt(i)>='0' && mask.charAt(i)<='9') i++;
                if (i>=mask.length() || i-start>2) return null;
                boolean precision=mask.charAt(i)=='.';
                if (precision) {
                    int digits=++i;
                    while (i<mask.length() && mask.charAt(i)>='0' && mask.charAt(i)<='9') i++;
                    if (i==digits || i-digits>2 || i==mask.length()) return null;
                }
                char conversion=mask.charAt(i++);
                String spec="%"+options+mask.substring(start,i);
                boolean integer="doxX".indexOf(conversion)>=0 && !precision;
                boolean decimal="feEgG".indexOf(conversion)>=0;
                if (!integer && !decimal && conversion!='s') return null;
                List<Object> candidates=arguments.get(argument);
                if (candidates==null) {
                    candidates=new ArrayList<>();
                    if (integer) {
                        Integral numbers=integral(value,depth);
                        if (numbers==null || numbers.overflow) return null;
                        for (long number:numbers.points) candidates.add(numbers.boxed(number));
                    } else if (decimal) {
                        Set<BigDecimal> values=decimals().read(value,depth);
                        if (values==null || values.contains(null)) return null;
                        candidates.addAll(values);
                    } else {
                        if (value.isNullLiteralExpr()) return null;
                        Set<String> values=read(value,depth);
                        if (values==null) return null;
                        candidates.addAll(values);
                    }
                    if (candidates.isEmpty() || candidates.size()>32) return null;
                    arguments.put(argument,candidates);
                }
                pieces.add(spec);
                slots.add(argument);
            }
            if (used.cardinality()!=call.getArguments().size()-2) return null;

            int[] stride=new int[call.getArguments().size()];
            int combinations=1;
            for (Map.Entry<Integer,List<Object>> entry:arguments.entrySet()) {
                int slot=entry.getKey();
                // Identical local reads with no intervening evaluation can
                // share a choice. Equal ranges alone never establish identity.
                if (slot>2 && arguments.containsKey(slot-1) &&
                        sameRead(call.getArgument(slot-1),call.getArgument(slot)) &&
                        entry.getValue().equals(arguments.get(slot-1))) continue;
                stride[slot]=combinations;
                if (combinations>remaining/entry.getValue().size()) return null;
                combinations*=entry.getValue().size();
            }
            for (int slot=3;slot<stride.length;slot++) if (stride[slot]==0) stride[slot]=stride[slot-1];
            Set<String> results=new LinkedHashSet<>();
            for (int choice=0;choice<combinations;choice++) {
                StringBuilder text=new StringBuilder();
                for (int i=0;i<pieces.size();i++) {
                    int slot=slots.get(i);
                    if (slot<0) text.append(pieces.get(i));
                    else {
                        if (--remaining<0) return null;
                        List<Object> candidates=arguments.get(slot);
                        Object selected=candidates.get((choice/stride[slot])%candidates.size());
                        text.append(String.format(Locale.ROOT,pieces.get(i),selected));
                    }
                    if (text.length()>512) return null;
                }
                results.add(text.toString());
                if (results.size()>32) return null;
            }
            return results;
        }

        private Set<String> integralText(Expression expr,int depth,boolean intOnly) {
            Integral values=integral(expr,depth);
            if (values==null || values.overflow || intOnly && values.type==JDBCType.BIGINT ||
                    values.points.length==0 || values.points.length>32) return null;
            Set<String> result=new LinkedHashSet<>();
            for (long value:values.points) {
                if (--remaining<0) return null;
                result.add(Long.toString(value));
            }
            return result;
        }

        private long[] indices(Expression expr,int depth) {
            Integral positions=integral(expr,depth);
            return positions==null || positions.type==JDBCType.BIGINT || positions.overflow ||
                    positions.low<0 || positions.points.length==0?null:positions.points;
        }

        private Set<String> joinArguments(MethodCallExpr call,int depth) {
            Expression separator=call.getArgument(0);
            Set<String> separators=read(separator,depth);
            BindContract delimiter=capacities.get(separator);
            if (separators==null?delimiter==null || delimiter.allowsNull():separators.contains(null)) return null;
            Set<String> exact=Collections.singleton("");
            BindContract bounds=null;
            for (int i=1;i<call.getArguments().size();i++) {
                Expression arg=call.getArgument(i);
                // A lone untyped null is ambiguous between the array and Iterable overloads.
                if (i==1 && call.getArguments().size()==2 && arg.isNullLiteralExpr()) return null;
                Set<String> part=read(arg,depth);
                if (exact!=null) {
                    Set<String> prefix=i==1?exact:join(exact,separators,false);
                    Set<String> joined=join(prefix,part,true);
                    if (joined!=null) { exact=joined; continue; }
                    // Convert the complete preceding domain, never a partial product.
                    bounds=textContract(exact);
                    exact=null;
                }
                if (bounds==null) return null;
                if (i>1) {
                    if (delimiter==null) delimiter=textContract(separators);
                    bounds=bounds.concatenatedCapacity(delimiter,false);
                }
                BindContract next=part==null?capacities.get(arg):textContract(part);
                if (bounds==null || next==null) return null;
                bounds=bounds.concatenatedCapacity(next,true);
                if (bounds==null) return null;
            }
            if (bounds!=null) capacities.put(call,bounds);
            return exact;
        }

        private Set<String> concatenate(Expression owner,Expression left,Set<String> a,
                                        Expression right,Set<String> b,boolean plus) {
            if (a!=null && b!=null && (long)a.size()*b.size()<=remaining) {
                Set<String> exact=join(a,b,plus);
                if (exact!=null) return exact;
            }
            // Bound both complete domains, including products beyond the exact limit.
            BindContract x=a==null?capacities.get(left):textContract(a);
            BindContract y=b==null?capacities.get(right):textContract(b);
            BindContract combined=x==null?null:x.concatenatedCapacity(y,plus);
            if (combined!=null) capacities.put(owner,combined);
            return null;
        }

        private Set<String> join(Set<String> a,Set<String> b,boolean plus) {
            if (a==null || b==null || !plus && (a.contains(null) || b.contains(null))) return null;
            Set<String> result=new LinkedHashSet<>();
            for (String left:a) for (String right:b) {
                if (--remaining<0) return null;
                String text=String.valueOf(left)+right;
                if (text.length()>512) return null;
                result.add(text);
                if (result.size()>32) return null;
            }
            return result;
        }
    }

    private enum DecimalUse { TYPED_SETTER, OBJECT_SETTER, MAPPER_CAPACITY, PROCEDURE_CAPACITY }

    private Integer nonNegativeInt(Expression argument) {
        Integral scale=integral(argument,0);
        if (scale==null || scale.type==JDBCType.BIGINT || scale.overflow ||
                scale.low!=scale.high || scale.low<0 || scale.high>Integer.MAX_VALUE) return null;
        return (int)scale.low;
    }

    private BindContract decimalArgument(Expression value,DecimalUse use) {
        return decimalArgument(value,use,null);
    }

    private BindContract decimalArgument(Expression value,DecimalUse use,Integer requiredScale) {
        Set<BigDecimal> values=new CharacterFlow().decimals().read(value,0);
        if (values==null || values.contains(null) && (use==DecimalUse.OBJECT_SETTER ||
                use==DecimalUse.MAPPER_CAPACITY && values.size()==1)) return null;
        BindContract result=null;
        for (BigDecimal number:values) {
            // Wider intermediate Java calculations are valid only when the
            // actual setter value fits the common JDBC decimal model unchanged.
            if (number!=null && (number.scale()<0 || number.scale()>38 || number.precision()>38 ||
                    requiredScale!=null && number.scale()!=requiredScale)) return null;
            BindContract next=number==null?BindContract.sqlNull(JDBCType.DECIMAL):BindContract.decimal(number);
            // Fixed input declarations constrain capacity without changing the actual setter scale.
            if (use==DecimalUse.MAPPER_CAPACITY || use==DecimalUse.PROCEDURE_CAPACITY)
                result=result==null?next.decimalCapacity():result.combinedDecimalCapacity(next);
            else result=result==null?next:result.union(next);
            if (result==null) return null;
        }
        return result;
    }

    // Both constructor families follow the same reaching definitions, while
    // keeping separate caches for BigDecimal and unscaled BigInteger values.
    private abstract class DecimalOrigins extends ScalarFlow<Set<BigDecimal>> {
        private final String expectedType;
        DecimalOrigins(String expectedType) { this.expectedType=expectedType; }
        @Override Set<BigDecimal> evaluate(Expression value,int depth) {
            // A missing proof is a null set. A Java null is one possible value in a known set.
            if (value.isNullLiteralExpr()) return Collections.singleton(null);
            if (value.isEnclosedExpr()) return read(value.asEnclosedExpr().getInner(),depth);
            if (value.isNameExpr()) {
                Set<BigDecimal> result=new LinkedHashSet<>();
                for (Expression origin:typedOrigins(value.asNameExpr(),expectedType)) {
                    Set<BigDecimal> next=read(origin,depth);
                    if (next==null) return null;
                    result.addAll(next);
                    if (result.size()>64) return null;
                }
                return result.isEmpty()?null:guardedValues(value.asNameExpr(),result);
            }
            if (choiceValue(value)) {
                Set<BigDecimal> result=new LinkedHashSet<>();
                for (Expression arm:valueArms(value)) {
                    Set<BigDecimal> branch=read(arm,depth);
                    if (branch==null || branch.isEmpty()) return null;
                    result.addAll(branch);
                    if (result.size()>64) return null;
                }
                return result.isEmpty()?null:result;
            }
            return concrete(value,depth);
        }
        abstract Set<BigDecimal> concrete(Expression value,int depth);
    }

    private final class DecimalFlow extends DecimalOrigins {
        private final CharacterFlow characters;
        DecimalFlow(CharacterFlow characters) { super("java.math.BigDecimal"); this.characters=characters; }
        private int operations=512;
        private boolean add(Set<BigDecimal> values,BigDecimal number) {
            if (--operations<0 || Math.abs((long)number.scale())>128 || number.precision()>128) return false;
            values.add(number);
            return values.size()<=64;
        }

        // Both receiver types implement exact narrowing and base-ten rendering.
        // BigInteger is represented here only by a scale-zero coefficient.
        private Set<BigDecimal> numericObject(Expression receiver,int depth) {
            Set<BigDecimal> decimal=read(receiver,depth);
            return decimal!=null?decimal:unscaled(receiver,depth);
        }

        private DecimalOrigins unscaled;
        private Set<BigDecimal> unscaled(Expression value,int depth) {
            if (unscaled==null) unscaled=new DecimalOrigins("java.math.BigInteger") {
                @Override Set<BigDecimal> concrete(Expression input,int level) {
                    return integerSource(input,level);
                }
            };
            return unscaled.read(value,depth);
        }

        private Set<BigDecimal> integerSource(Expression input,int depth) {
            if (input.isFieldAccessExpr()) {
                FieldAccessExpr field=input.asFieldAccessExpr();
                if (!"java.math.BigInteger".equals(staticType(field.getScope()))) return null;
                switch (field.getNameAsString()) {
                    case "ZERO": return Collections.singleton(BigDecimal.ZERO);
                    case "ONE": return Collections.singleton(BigDecimal.ONE);
                    case "TEN": return Collections.singleton(BigDecimal.TEN);
                    default: return null;
                }
            }
            Set<BigDecimal> result=new LinkedHashSet<>();
            if (input.isMethodCallExpr()) {
                MethodCallExpr call=input.asMethodCallExpr();
                Expression receiver=call.getScope().orElse(null);
                if (receiver==null) return null;
                if (call.getNameAsString().equals("valueOf") && call.getArguments().size()==1 &&
                        "java.math.BigInteger".equals(staticType(receiver)))
                    return scaled(call.getArgument(0),new long[]{0},depth);
                String method=call.getNameAsString();
                if (!method.equals("unscaledValue") && !method.equals("toBigInteger") && !method.equals("toBigIntegerExact"))
                    return calculate(call,depth,true);
                if (!call.getArguments().isEmpty()) return null;
                Set<BigDecimal> values=read(receiver,depth);
                if (values==null) return null;
                for (BigDecimal number:values) {
                    if (number==null) return null;
                    try {
                        java.math.BigInteger integer=method.equals("unscaledValue")?number.unscaledValue():
                                method.equals("toBigInteger")?number.toBigInteger():number.toBigIntegerExact();
                        if (!add(result,new BigDecimal(integer))) return null;
                    } catch (ArithmeticException fractional) { return null; }
                }
                return result;
            }
            if (!input.isObjectCreationExpr()) return null;
            ObjectCreationExpr creation=input.asObjectCreationExpr();
            if (creation.getScope().isPresent() || creation.getAnonymousClassBody().isPresent() ||
                    creation.getArguments().isEmpty() || creation.getArguments().size()>2 ||
                    !"java.math.BigInteger".equals(sourceType(creation,creation.getType().getNameWithScope()))) return null;
            long[] radices={10};
            if (creation.getArguments().size()==2) {
                Integral radix=characters.integral(creation.getArgument(1),depth);
                if (radix==null || radix.type==JDBCType.BIGINT || radix.overflow || radix.points.length==0 ||
                        radix.low<Character.MIN_RADIX || radix.high>Character.MAX_RADIX) return null;
                radices=radix.points;
            }
            Set<String> texts=characters.read(creation.getArgument(0),depth);
            if (texts==null || (long)texts.size()*radices.length>operations) return null;
            for (String text:texts) for (long radix:radices) {
                if (text==null || text.length()>144) return null;
                try {
                    if (!add(result,new BigDecimal(new java.math.BigInteger(text,(int)radix)))) return null;
                } catch (NumberFormatException invalid) { return null; }
            }
            return result;
        }

        @Override Set<BigDecimal> concrete(Expression value,int depth) {
            if (value.isFieldAccessExpr()) {
                FieldAccessExpr field=value.asFieldAccessExpr();
                if (!"java.math.BigDecimal".equals(staticType(field.getScope()))) return null;
                switch (field.getNameAsString()) {
                    case "ZERO": return Collections.singleton(BigDecimal.ZERO);
                    case "ONE": return Collections.singleton(BigDecimal.ONE);
                    case "TEN": return Collections.singleton(BigDecimal.TEN);
                    default: return null;
                }
            }
            if (value.isMethodCallExpr()) return calculate(value.asMethodCallExpr(),depth,false);
            if (!value.isObjectCreationExpr()) return null;
            ObjectCreationExpr creation=value.asObjectCreationExpr();
            int count=creation.getArguments().size();
            MathContext context=count>1 && count<=3?contexts.read(creation.getArgument(count-1),depth):null;
            Set<BigDecimal> values=construct(creation,context==null?count:count-1,depth);
            if (values==null || context==null) return values;
            Set<BigDecimal> rounded=new LinkedHashSet<>();
            try {
                for (BigDecimal number:values) if (!add(rounded,number.round(context))) return null;
            } catch (ArithmeticException invalid) { return null; }
            return rounded;
        }

        private Set<BigDecimal> construct(ObjectCreationExpr creation,int count,int depth) {
            if (creation.getScope().isPresent() || creation.getAnonymousClassBody().isPresent() ||
                    creation.getArguments().isEmpty() || count>2 ||
                    !"java.math.BigDecimal".equals(sourceType(creation,creation.getType().getNameWithScope()))) return null;
            Expression argument=creation.getArgument(0);
            Set<BigDecimal> coefficients=unscaled(argument,depth);
            if (coefficients!=null || count==2) {
                if (coefficients==null || coefficients.isEmpty() || coefficients.contains(null)) return null;
                if (count==1) return coefficients;
                Integral digits=characters.integral(creation.getArgument(1),depth);
                if (digits==null || digits.overflow || digits.type==JDBCType.BIGINT || digits.points.length==0 ||
                        digits.low< -128 || digits.high>128 || (long)coefficients.size()*digits.points.length>operations)
                    return null;
                Set<BigDecimal> constructed=new LinkedHashSet<>();
                for (BigDecimal coefficient:coefficients) for (long scale:digits.points)
                    if (!add(constructed,new BigDecimal(coefficient.unscaledValue(),(int)scale))) return null;
                return constructed;
            }
            Set<BigDecimal> integers=scaled(argument,new long[]{0},depth);
            if (integers!=null) return integers;
            Set<String> texts=characters.read(argument,depth);
            if (texts==null) return null;
            Set<BigDecimal> result=new LinkedHashSet<>();
            for (String text:texts) {
                if (text==null || text.length()>144) return null;
                try {
                    if (!add(result,new BigDecimal(text))) return null;
                } catch (NumberFormatException invalid) {
                    return null;
                }
            }
            return result;
        }

        private Set<BigDecimal> scaled(Expression input,long[] scales,int depth) {
            Integral values=characters.integral(input,depth);
            if (values==null || values.points.length==0 || values.overflow) return null;
            Set<BigDecimal> result=new LinkedHashSet<>();
            if ((long)values.points.length*scales.length>operations) return null;
            for (long n:values.points) for (long scale:scales)
                if (!add(result,BigDecimal.valueOf(n,(int)scale))) return null;
            return result;
        }

        // A proof may cross aliases and control flow only when every
        // reaching definition supplies the same arithmetic policy.
        private abstract class DecimalPolicy<T> extends ScalarFlow<T> {
            private final String type;
            DecimalPolicy(String type) { this.type=type; }
            @Override T evaluate(Expression expr,int depth) {
                if (expr.isEnclosedExpr()) return read(expr.asEnclosedExpr().getInner(),depth);
                if (choiceValue(expr)) return agreedArms(expr,depth);
                if (!expr.isNameExpr()) return constant(expr,depth);
                T found=null;
                for (Expression origin:typedOrigins(expr.asNameExpr(),type)) {
                    T next=read(origin,depth);
                    if (next==null || found!=null && !found.equals(next)) return null;
                    found=next;
                }
                return found;
            }
            abstract T constant(Expression expr,int depth);
        }

        private final DecimalPolicy<RoundingMode> modes=new DecimalPolicy<RoundingMode>("java.math.RoundingMode") {
            @Override RoundingMode constant(Expression expression,int depth) {
                if (!expression.isFieldAccessExpr()) return null;
                FieldAccessExpr field=expression.asFieldAccessExpr();
                if (!"java.math.RoundingMode".equals(staticType(field.getScope()))) return null;
                for (RoundingMode choice:RoundingMode.values())
                    if (choice.name().equals(field.getNameAsString())) return choice;
                return null;
            }
        };

        private final DecimalPolicy<MathContext> contexts=new DecimalPolicy<MathContext>("java.math.MathContext") {
            @Override MathContext constant(Expression expr,int depth) {
                if (expr.isFieldAccessExpr()) {
                    FieldAccessExpr field=expr.asFieldAccessExpr();
                    if (!"java.math.MathContext".equals(staticType(field.getScope()))) return null;
                    switch (field.getNameAsString()) {
                        case "UNLIMITED": return MathContext.UNLIMITED;
                        case "DECIMAL32": return MathContext.DECIMAL32;
                        case "DECIMAL64": return MathContext.DECIMAL64;
                        case "DECIMAL128": return MathContext.DECIMAL128;
                        default: return null;
                    }
                }
                if (!expr.isObjectCreationExpr()) return null;
                ObjectCreationExpr init=expr.asObjectCreationExpr();
                int size=init.getArguments().size();
                if (size<1 || size>2 || init.getScope().isPresent() || init.getAnonymousClassBody().isPresent() ||
                        !"java.math.MathContext".equals(sourceType(init,init.getType().getNameWithScope()))) return null;
                Integral digits=characters.integral(init.getArgument(0),depth);
                RoundingMode mode=size==1?RoundingMode.HALF_UP:modes.read(init.getArgument(1),depth);
                if (mode==null || digits==null || digits.type==JDBCType.BIGINT || digits.overflow ||
                        digits.low!=digits.high || digits.low<0 || digits.high>128) return null;
                return new MathContext((int)digits.low,mode);
            }
        };

        // Integer coefficients stay at scale zero. The same branch/product
        // budget and alias correlation apply before and after decimal construction.
        private Set<BigDecimal> calculate(MethodCallExpr call,int depth,boolean integer) {
            if (!call.getScope().isPresent()) return null;
            Expression receiver=call.getScope().get();
            String method=call.getNameAsString();
            int count=call.getArguments().size();
            long[] scales={0};
            boolean scaling=method.equals("setScale"),division=method.equals("divide");
            boolean power=method.equals("pow");
            boolean moving=method.equals("movePointLeft") || method.equals("movePointRight") ||
                    method.equals("scaleByPowerOfTen");
            boolean unary=method.equals("abs") || method.equals("negate") || method.equals("plus") ||
                    method.equals("round") || method.equals("stripTrailingZeros");
            if (integer) {
                switch (method) {
                    case "abs": case "negate": case "min": case "max": case "add": case "subtract":
                    case "multiply": case "divide": case "remainder": case "pow": break;
                    default: return null;
                }
                if (count!=(unary?0:1)) return null;
            }
            MathContext context=null;
            switch (method) {
                case "round": case "abs": case "negate": case "plus":
                case "add": case "subtract": case "multiply": case "divide":
                case "divideToIntegralValue": case "remainder": case "pow":
                    if (count==(unary?1:2)) context=contexts.read(call.getArgument(count-1),depth);
                    break;
                default: break;
            }
            if (context!=null) count--;
            else if (method.equals("round")) return null;
            else context=MathContext.UNLIMITED;
            RoundingMode rounding=null;
            if (scaling && count==2 || division && (count==2 || count==3)) {
                rounding=modes.read(call.getArgument(count-1),depth);
                if (rounding==null) return null;
            }
            if (scaling && (count==1 || count==2) || (moving || power) && count==1 ||
                    method.equals("valueOf") && count==2 || division && count==3) {
                Integral digits=characters.integral(call.getArgument(scaling || moving || power?0:1),depth);
                if (digits==null || digits.overflow || digits.type==JDBCType.BIGINT || digits.points.length==0 ||
                        digits.low<(power?0:-128) || digits.high>128) return null;
                scales=digits.points;
            }
            if (method.equals("valueOf"))
                return (count==1 || count==2) && "java.math.BigDecimal".equals(staticType(receiver))?
                        scaled(call.getArgument(0),scales,depth):null;
            if (rounding==null && count!=(unary?0:1)) return null;
            Set<BigDecimal> left=integer?unscaled(receiver,depth):read(receiver,depth);
            if (left==null) return null;
            Set<BigDecimal> right=unary || scaling || moving || power?Collections.singleton(BigDecimal.ZERO):
                    integer?unscaled(call.getArgument(0),depth):read(call.getArgument(0),depth);
            if (right==null) return null;
            boolean shared=count==1 && !moving && !scaling && !power &&
                    sameRead(receiver,call.getArgument(0)) && left.equals(right);
            if ((long)left.size()*(shared?1:right.size())*scales.length>operations) return null;
            Set<BigDecimal> result=new LinkedHashSet<>();
            try {
                for (BigDecimal a:left) for (BigDecimal b:shared?Collections.singleton(a):right) for (long digits:scales) {
                    int scale=(int)digits;
                    if (a==null || b==null) return null;
                    BigDecimal number;
                    switch (method) {
                        case "pow":
                            if ((long)a.scale()*scale>128 || (long)a.scale()*scale< -128 ||
                                    (long)(a.precision()-1)*scale>=128) return null;
                            number=a.pow(scale,context);
                            break;
                        case "round": case "plus": number=a.plus(context); break;
                        case "abs": number=a.abs(context); break;
                        case "negate": number=a.negate(context); break;
                        case "stripTrailingZeros": number=a.stripTrailingZeros(); break;
                        case "setScale": number=a.setScale(scale,rounding==null?RoundingMode.UNNECESSARY:rounding); break;
                        case "movePointLeft": number=a.movePointLeft(scale); break;
                        case "movePointRight": number=a.movePointRight(scale); break;
                        case "scaleByPowerOfTen": number=a.scaleByPowerOfTen(scale); break;
                        case "min": number=a.min(b); break;
                        case "max": number=a.max(b); break;
                        case "add": number=a.add(b,context); break;
                        case "subtract": number=a.subtract(b,context); break;
                        case "multiply": number=a.multiply(b,context); break;
                        case "divide":
                            number=integer?a.divideToIntegralValue(b):
                                    rounding==null?a.divide(b,context):count==2?a.divide(b,rounding):a.divide(b,scale,rounding);
                            break;
                        case "divideToIntegralValue": number=a.divideToIntegralValue(b,context); break;
                        case "remainder": number=a.remainder(b,context); break;
                        default: return null;
                    }
                    if (!add(result,number)) return null;
                }
            } catch (ArithmeticException unrepresentable) { return null; }
            return result;
        }
    }

    // Unsuffixed decimal tokens must fit int, with one additional magnitude
    // allowed directly under unary minus. Non-decimal tokens encode bits.
    static Long integerLiteral(Expression expression) {
        boolean negative=false;
        if (expression.isUnaryExpr()) {
            UnaryExpr unary=expression.asUnaryExpr();
            if (unary.getOperator()!=UnaryExpr.Operator.MINUS && unary.getOperator()!=UnaryExpr.Operator.PLUS) return null;
            negative=unary.getOperator()==UnaryExpr.Operator.MINUS;
            expression=unary.getExpression();
        }
        boolean wide=expression.isLongLiteralExpr();
        if (!wide && !expression.isIntegerLiteralExpr()) return null;
        String raw=wide?expression.asLongLiteralExpr().getValue():expression.asIntegerLiteralExpr().getValue();
        if (raw==null || raw.isEmpty()) return null;
        int end=raw.length();
        if (wide && (raw.endsWith("l") || raw.endsWith("L"))) end--;
        if (end==0 || raw.charAt(end-1)=='_') return null;
        int base=10,start=0;
        if (end>1 && raw.charAt(0)=='0') {
            char prefix=raw.charAt(1);
            if (prefix=='x' || prefix=='X') { base=16; start=2; }
            else if (prefix=='b' || prefix=='B') { base=2; start=2; }
            else base=8;
        }
        if (start==end || raw.charAt(start)=='_') return null;
        long limit=base==10?(wide?Long.MAX_VALUE:Integer.MAX_VALUE)+(negative?1L:0L):(wide?-1L:0xffffffffL);
        long cutoff=Long.divideUnsigned(limit,base);
        int last=(int)Long.remainderUnsigned(limit,base);
        long value=0;
        for (int i=start;i<end;i++) {
            if ((i&4095)==4095) SqlEngine.checkAnalysisCancellation();
            char ch=raw.charAt(i);
            if (ch=='_') continue;
            int digit=ch<128?Character.digit(ch,base):-1;
            if (digit<0 || value>cutoff || value<0 || value==cutoff && digit>last) return null;
            value=value*base+digit;
        }
        if (negative) value=-value;
        return wide?value:(int)value;
    }

    private List<MethodCallExpr> localCalls(MethodCallExpr prepare,boolean jpa,MapperBindings markers,
                                             Map<MethodCallExpr,SetterPath> branches) {
        Node owner=valueOwner(prepare);
        NameExpr assignment=null;
        String name;
        if (owner instanceof VariableDeclarator) name=((VariableDeclarator)owner).getNameAsString();
        else if (!jpa && owner instanceof AssignExpr) {
            AssignExpr write=(AssignExpr)owner;
            Expression target=innerGroup(write.getTarget());
            if (write.getOperator()!=AssignExpr.Operator.ASSIGN || target==null || !target.isNameExpr() ||
                    innerGroup(write.getValue())!=prepare || !(valueOwner(write) instanceof ExpressionStmt)) return null;
            assignment=target.asNameExpr();
            name=assignment.getNameAsString();
        } else return null;
        MethodDeclaration method=ancestor(prepare,MethodDeclaration.class).orElse(null);
        if (method==null) return null;
        MethodScope scope=scopes.computeIfAbsent(method,MethodScope::new);
        List<VariableDeclarator> declarations=scope.variables.getOrDefault(name,Collections.emptyList());
        if (declarations.size()!=1 || scope.parameters.containsKey(name)) return null;
        VariableDeclarator declaration=declarations.get(0);
        Statement declared=ancestor(declaration,Statement.class).orElse(null);
        BlockStmt block;
        if (declared instanceof ExpressionStmt && declared.getParentNode().orElse(null) instanceof BlockStmt)
            block=(BlockStmt)declared.getParentNode().get();
        else if (!jpa && declared instanceof TryStmt &&
                ((TryStmt)declared).getResources().contains(declaration.getParentNode().orElse(null)))
            block=((TryStmt)declared).getTryBlock();
        else return null;
        if (assignment!=null) {
            // A detached definition must dominate all reads in this block.
            // Never merge a prior live handle, a field or another branch.
            List<NameExpr> writes=scope.writes.getOrDefault(name,Collections.emptyList());
            Statement definition=ancestor(assignment,Statement.class).orElse(null);
            Expression initial=innerGroup(declaration.getInitializer().orElse(null));
            if (writes.size()!=1 || writes.get(0)!=assignment || initial!=null && !initial.isNullLiteralExpr() ||
                    definition==null || definition.getParentNode().orElse(null)!=block ||
                    !before(declared,definition)) return null;
        } else if (owner!=declaration) return null;
        if (jpa && !declaration.getType().isVarType()) {
            String type=resolvedType(declaration.getTypeAsString().split("<",2)[0]);
            if (!type.equals("jakarta.persistence.Query") && !type.equals("javax.persistence.Query") &&
                    !type.equals("org.hibernate.query.NativeQuery") && !type.equals("org.hibernate.query.Query")) return null;
        }
        List<MethodCallExpr> uses=new ArrayList<>();
        Set<IfStmt> handled=Collections.newSetFromMap(new IdentityHashMap<IfStmt,Boolean>());
        boolean keys="getGeneratedKeys".equals(prepare.getNameAsString()) || rowCursor(prepare);
        boolean procedure="prepareCall".equals(prepare.getNameAsString());
        BlockStmt onRow=null;
        for (NameExpr ref:scope.uses.getOrDefault(name,Collections.emptyList())) {
            if (ref==assignment) continue;
            Node parent=valueOwner(ref);
            if (!(parent instanceof MethodCallExpr)) return null;
            MethodCallExpr use=(MethodCallExpr)parent;
            if (innerGroup(use.getScope().orElse(null))!=ref || start(use)<=start(prepare)) return null;
            if (keys && rowCursor(prepare) && inlineColumnLookup(use)) continue;
            List<MethodCallExpr> linked=jpa?new ArrayList<>():Collections.emptyList();
            MethodCallExpr tail=jpa?chain(use,linked):use;
            if (branches!=null && tail.getParentNode().orElse(null) instanceof ExpressionStmt) {
                Statement container=setterStatement((ExpressionStmt)tail.getParentNode().get(),block);
                if (container==null) return null;
                if (container instanceof IfStmt) {
                    IfStmt choice=(IfStmt)container;
                    if (handled.add(choice)) {
                        SetterPath path=setterArm(choice,name,jpa?ConsumerKind.JPA:ConsumerKind.PREPARED,markers,0,false);
                        if (path==null) return null;
                        branches.put(use,path);
                        uses.add(use);
                    }
                    continue;
                }
            }
            uses.add(use);
            if (jpa && !jpaTerminal(use)) for (MethodCallExpr step:linked) {
                uses.add(step);
                if (jpaTerminal(step)) break;
            }
            Node statement=valueOwner(tail);
            // The result consumer pass independently proves unique assignment
            // and dominance. Here establish the execution's statement boundary.
            if (!jpa && !keys && !procedure && rowCursor(tail) && statement instanceof AssignExpr) {
                AssignExpr write=(AssignExpr)statement;
                if (write.getOperator()!=AssignExpr.Operator.ASSIGN || innerGroup(write.getValue())!=tail ||
                        !(innerGroup(write.getTarget()) instanceof NameExpr)) return null;
                statement=valueOwner(write);
            }
            if (!jpa && !keys && !procedure && rowCursor(tail) && statement instanceof MethodCallExpr) {
                MethodCallExpr access=(MethodCallExpr)statement;
                if (innerGroup(access.getScope().orElse(null))!=tail) return null;
                statement=valueOwner(access);
                if (statement instanceof VariableDeclarator &&
                        ((VariableDeclarator)statement).getInitializer().orElse(null)==outerGroup(access))
                    statement=ancestor(statement,Statement.class).orElse(null);
            }
            if ((procedure || keys && onRow!=null) && "wasNull".equals(tail.getNameAsString())) {
                Node consumer=nullSignalConsumer(tail,procedure || rowCursor(prepare));
                if (consumer instanceof IfStmt && consumer.getParentNode().orElse(null)==(procedure?block:onRow)) continue;
                if (consumer instanceof VariableDeclarator || consumer instanceof ReturnStmt) statement=consumer;
            }
            if (keys && onRow==null && "next".equals(tail.getNameAsString()) &&
                    tail.getArguments().isEmpty() && exitsOnMissingRow(tail,block)) {
                onRow=block;
                continue;
            }
            if (keys && statement instanceof WhileStmt && "next".equals(tail.getNameAsString()) &&
                    rowCursor(prepare)) {
                WhileStmt loop=(WhileStmt)statement;
                if (innerGroup(loop.getCondition())!=tail || loop.getParentNode().orElse(null)!=block ||
                        !loop.getBody().isBlockStmt() || onRow!=null) return null;
                onRow=loop.getBody().asBlockStmt();
                continue;
            }
            if (keys && statement instanceof IfStmt && "next".equals(tail.getNameAsString())) {
                IfStmt guard=(IfStmt)statement;
                if (innerGroup(guard.getCondition())!=tail || guard.getParentNode().orElse(null)!=block ||
                        !guard.getThenStmt().isBlockStmt() || onRow!=null) return null;
                onRow=guard.getThenStmt().asBlockStmt();
                continue;
            }
            if (statement instanceof ObjectCreationExpr && (procedure || rowCursor(prepare))) {
                ObjectCreationExpr creation=(ObjectCreationExpr)statement;
                if (!resultConstructor(creation,ref)) return null;
                statement=valueOwner(creation);
                if (statement instanceof VariableDeclarator && ((VariableDeclarator)statement).getInitializer().orElse(null)==outerGroup(creation))
                    statement=ancestor(statement,Statement.class).orElse(null);
                else if (!(statement instanceof ReturnStmt)) return null;
            }
            if (statement instanceof VariableDeclarator && (tail.getArguments().isEmpty() || keys ||
                    procedure && tail.getNameAsString().startsWith("get")) &&
                    (((VariableDeclarator)statement).getInitializer().orElse(null)==outerGroup(tail) ||
                            (keys || procedure) && nullSignalConsumer(tail,procedure || rowCursor(prepare))==statement))
                statement=ancestor(statement,Statement.class).orElse(null);
            if (!keys && statement instanceof TryStmt && ("getGeneratedKeys".equals(tail.getNameAsString()) ||
                    rowCursor(tail)) &&
                    statement.getParentNode().orElse(null)==block) continue;
            BlockStmt expected=onRow!=null && !"close".equals(tail.getNameAsString())?onRow:block;
            if (!(statement instanceof ExpressionStmt || statement instanceof ReturnStmt) ||
                    statement.getParentNode().orElse(null)!=expected) return null;
        }
        return uses;
    }

    private int bindingIndex(MethodCallExpr use,MapperBindings markers) {
        if (markers==null) return parameterIndex(use);
        if (use.getArguments().size()!=2) return -1;
        Expression key=use.getArgument(0);
        int index=key.isStringLiteralExpr()?-1:resolvedIndex(key);
        return index>0?markers.slot("?"+index):namedSlot(key,markers);
    }

    // Each join starts with the actual incoming slots. A reset on one arm
    // cannot erase or retain values on the other. No product of branch paths.
    private static final class SetterPath {
        private static final class Step {
            final Map<Integer,BindContract> writes=new HashMap<>();
            final SetterPath left,right;
            final String action;
            Step(SetterPath left,SetterPath right) { this(left,right,null); }
            Step(SetterPath left,SetterPath right,String action) {
                this.left=left;
                this.right=right;
                this.action=action;
            }
        }

        final List<Step> steps=new ArrayList<>();
        boolean invalidatesCursor;

        void write(int index,BindContract value) {
            if (steps.isEmpty()) steps.add(new Step(null,null));
            steps.get(steps.size()-1).writes.put(index,value);
        }

        static final int MAX_WORK=65536;

        private boolean apply(SortedMap<Integer,BindContract> current,ExecutionRows rows,int[] remaining) {
            for (Step step:steps) {
                if ((remaining[0]-=1+step.writes.size())<0) return false;
                if (step.action!=null) {
                    if ((remaining[0]-=current.size()+rows.unresolved.size())<0) return false;
                    if (step.action.equals("clearParameters")) {
                        current.clear();
                        rows.unresolved.clear();
                    } else if (step.action.equals("clearBatch") || step.action.equals("executeBatch") ||
                            step.action.equals("executeLargeBatch")) {
                        if (!rows.batch(step.action,null)) return false;
                    } else {
                        // Snapshot the live logical slots before the arms join.
                        // A later reassignment must not change an earlier execution.
                        if (!rows.ready()) return false;
                        List<BindContract> values=rows.markers==null?physicalRow(current):rows.markers.orderedArguments(current);
                        if (values==null) return false;
                        if (step.action.equals("addBatch")) {
                            if (!rows.batch(step.action,values)) return false;
                        } else {
                            if (!rows.record(values)) return false;
                            rows.mode=combineExecution(rows.mode,executionMode(step.action));
                        }
                    }
                }
                if (step.left!=null) {
                    if ((remaining[0]-=current.size()+rows.unresolved.size())<0) return false;
                    SortedMap<Integer,BindContract> alternate=new TreeMap<>(current);
                    ExecutionRows other=rows.fork();
                    if (!step.left.apply(current,rows,remaining) || !step.right.apply(alternate,other,remaining) ||
                            !rows.join(other)) return false;
                    if ((remaining[0]-=alternate.size()+rows.unresolved.size())<0) return false;
                    rows.joinSlots(current,alternate);
                }
                for (Integer slot:step.writes.keySet()) {
                    rows.largestSlot=Math.max(rows.largestSlot,slot);
                    rows.unresolved.remove(slot);
                }
                current.putAll(step.writes);
            }
            return true;
        }
    }

    private static Statement setterStatement(ExpressionStmt leaf,Node block) {
        Statement current=leaf;
        while (current.getParentNode().orElse(null)!=block) {
            Node parent=current.getParentNode().orElse(null);
            if (!(parent instanceof IfStmt || parent instanceof BlockStmt)) return null;
            current=(Statement)parent;
        }
        return current;
    }

    private SetterPath setterArm(Statement arm,String receiver,ConsumerKind kind,MapperBindings markers,int depth,boolean map) {
        boolean spring=kind==ConsumerKind.SPRING_NAMED,jpa=kind==ConsumerKind.JPA;
        if (depth>32) return null;
        List<Statement> statements=arm.isBlockStmt()?arm.asBlockStmt().getStatements():Collections.singletonList(arm);
        SetterPath path=new SetterPath();
        for (Statement statement:statements) {
            if (statement.isIfStmt()) {
                IfStmt choice=statement.asIfStmt();
                SetterPath left=setterArm(choice.getThenStmt(),receiver,kind,markers,depth+1,map);
                if (left==null) return null;
                SetterPath right=choice.getElseStmt().isPresent()?
                        setterArm(choice.getElseStmt().get(),receiver,kind,markers,depth+1,map):new SetterPath();
                if (right==null) return null;
                path.invalidatesCursor|=left.invalidatesCursor || right.invalidatesCursor;
                path.steps.add(new SetterPath.Step(left,right));
                continue;
            }
            if (!statement.isExpressionStmt()) return null;
            Expression expression=statement.asExpressionStmt().getExpression();
            if (!expression.isMethodCallExpr()) return null;
            Deque<MethodCallExpr> sequence=new ArrayDeque<>();
            Expression owner=expression;
            do {
                MethodCallExpr step=owner.asMethodCallExpr();
                sequence.push(step);
                owner=step.getScope().orElse(null);
            } while ((jpa || spring) && owner!=null && owner.isMethodCallExpr());
            if (owner==null || !owner.isNameExpr() || !receiver.equals(owner.asNameExpr().getNameAsString())) return null;
            for (MethodCallExpr setter:sequence) {
                if (!spring && !map && terminal(setter,jpa)) {
                    if (setter!=expression) return null;
                    path.invalidatesCursor=true;
                    path.steps.add(new SetterPath.Step(null,null,setter.getNameAsString()));
                    continue;
                }
                if (!jpa && !spring && setter.getArguments().isEmpty() &&
                        Arrays.asList("clearParameters","clearBatch","addBatch","executeBatch","executeLargeBatch")
                                .contains(setter.getNameAsString())) {
                    path.invalidatesCursor|=setter.getNameAsString().startsWith("execute");
                    path.steps.add(new SetterPath.Step(null,null,setter.getNameAsString()));
                    continue;
                }
                if (map) {
                    // Map.put returns the previous value, never the receiver.
                    if (sequence.size()!=1) return null;
                    String method=setter.getNameAsString();
                    int arity=setter.getArguments().size();
                    if (method.equals("clear") && arity==0) {
                        path.steps.add(new SetterPath.Step(null,null,"clearParameters"));
                    } else if (method.equals("putAll") && arity==1) {
                        if (!springMap(setter.getArgument(0),markers,path::write)) return null;
                    } else if (method.equals("put") && arity==2) {
                        int slot=namedSlot(setter.getArgument(0),markers);
                        BindContract value=springValue(setter.getArgument(1));
                        if (!markers.validArgument(slot,value)) return null;
                        path.write(slot,value);
                    } else return null;
                    continue;
                }
                if (spring) {
                    if (!springAssignment(setter,markers,path::write)) return null;
                    continue;
                }
                int index=bindingIndex(setter,markers);
                if (index<1) return null;
                BindContract value=setterContract(setter,jpa);
                if (value==null) {
                    if (markers!=null) markers.argumentIssue(index);
                    return null;
                }
                path.write(index,value);
            }
        }
        return path;
    }

    private Integral integral(Expression expression,int depth) {
        IntegralFlow flow=new IntegralFlow();
        Integral value=flow.read(expression,depth);
        return flow.mayThrow?null:value;
    }

    private final class IntegralFlow extends ScalarFlow<Integral> {
        boolean mayThrow;
        private ByteArrayFlow arrays;
        private CharacterFlow characters;

        // Both directions of the decimal/integer conversion share the same
        // expression cache, including in-progress nodes and traversal limits.
        private Integral civilField(Expression receiver,ChronoField field,int depth) {
            if (characters==null) characters=new CharacterFlow(false,this);
            CivilFlow origin=characters.civilSource(receiver,depth);
            if (origin==null || field==ChronoField.EPOCH_DAY && origin.declared!=JDBCType.DATE ||
                    (field==ChronoField.NANO_OF_DAY || field==ChronoField.SECOND_OF_DAY) && origin.declared!=JDBCType.TIME)
                return null;
            Set<TemporalAccessor> points=origin.points.read(receiver,depth);
            if (points==null || points.isEmpty() || points.size()>64) return null;
            long[] values=new long[points.size()];
            int index=0;
            for (TemporalAccessor point:points) {
                if (!point.isSupported(field)) return null;
                values[index++]=point.getLong(field);
            }
            JDBCType type=field==ChronoField.EPOCH_DAY || field==ChronoField.NANO_OF_DAY?
                    JDBCType.BIGINT:JDBCType.INTEGER;
            return Integral.discrete(type,values,false);
        }

        private Integral stringLength(Expression receiver,int depth,boolean codePoints) {
            if (characters==null) characters=new CharacterFlow(false,this);
            Set<String> exact=characters.read(receiver,depth);
            if (exact!=null && !exact.isEmpty()) {
                long[] values=new long[exact.size()];
                int i=0;
                for (String item:exact) {
                    if (item==null) { mayThrow=true; return null; }
                    values[i++]=codePoints?item.codePointCount(0,item.length()):item.length();
                }
                return Integral.discrete(JDBCType.INTEGER,values,false);
            }
            BindContract input=characters.capacities.get(receiver);
            if (input==null || input.allowsNull()) { mayThrow=true; return null; }
            OptionalInt low=codePoints?input.codePointBound(false):input.javaLengthBound(false);
            OptionalInt high=codePoints?input.codePointBound(true):input.javaLengthBound(true);
            if (!low.isPresent() || !high.isPresent()) { mayThrow=true; return null; }
            return new Integral(JDBCType.INTEGER,low.getAsInt(),high.getAsInt());
        }

        private Integral exactDecimal(Expression receiver,JDBCType type,int depth) {
            if (characters==null) characters=new CharacterFlow(false,this);
            Set<BigDecimal> values=characters.decimals().numericObject(receiver,depth);
            if (values==null || values.isEmpty()) { mayThrow=true; return null; }
            long[] points=new long[values.size()];
            int i=0;
            try {
                for (BigDecimal value:values) {
                    if (value==null) { mayThrow=true; return null; }
                    switch (type) {
                        case TINYINT: points[i++]=value.byteValueExact(); break;
                        case SMALLINT: points[i++]=value.shortValueExact(); break;
                        case INTEGER: points[i++]=value.intValueExact(); break;
                        case BIGINT: points[i++]=value.longValueExact(); break;
                        default: throw new IllegalArgumentException("INTEGRAL_TYPE_REQUIRED");
                    }
                }
            } catch (ArithmeticException loss) {
                mayThrow=true;
                return null;
            }
            return Integral.discrete(type,points,false);
        }

        private Integral division(Integral left,Integral right,boolean remainder,boolean checked,int rounding,boolean shared) {
            if (right==null || right.overflow || right.contains(0) || checked && (left==null || left.overflow)) {
                mayThrow=true;
                return null;
            }
            if (left==null) return null;
            Integral result=left.arithmetic(remainder?BinaryExpr.Operator.REMAINDER:BinaryExpr.Operator.DIVIDE,
                    right,checked,rounding,shared);
            if (checked && (result==null || result.overflow)) {
                mayThrow=true;
                return null;
            }
            return result;
        }

        private Integral checked(MethodCallExpr call,int depth) {
            String method=call.getNameAsString();
            BinaryExpr.Operator operation;
            boolean unary=false;
            switch (method) {
                case "incrementExact": unary=true; operation=BinaryExpr.Operator.PLUS; break;
                case "decrementExact": case "negateExact": unary=true; operation=BinaryExpr.Operator.MINUS; break;
                case "toIntExact": unary=true; operation=null; break;
                case "addExact": operation=BinaryExpr.Operator.PLUS; break;
                case "subtractExact": operation=BinaryExpr.Operator.MINUS; break;
                case "multiplyExact": operation=BinaryExpr.Operator.MULTIPLY; break;
                default: return null;
            }
            if (call.getArguments().size()!=(unary?1:2)) return null;
            Integral a=read(call.getArgument(0),depth);
            Integral b=unary?new Integral(JDBCType.INTEGER,1,1):read(call.getArgument(1),depth);
            if (a==null || b==null || a.overflow || b.overflow) {
                mayThrow=true;
                return null;
            }
            if (operation==null) {
                if (a.low>=Integer.MIN_VALUE && a.high<=Integer.MAX_VALUE) return a.as(JDBCType.INTEGER);
                mayThrow=true;
                return null;
            }
            if (method.equals("negateExact")) {
                b=a;
                a=new Integral(JDBCType.INTEGER,0,0);
            }
            Integral result=a.arithmetic(operation,b,true,0,
                    !unary && sameRead(call.getArgument(0),call.getArgument(1)));
            if (result==null || result.overflow) {
                mayThrow=true;
                return null;
            }
            return result;
        }

        // Evaluate only standard signed conversions, on closed alternatives.
        // An invalid branch must not fall back to the setter's full range.
        private Integral parsedInteger(MethodCallExpr call,JDBCType type,int depth) {
            int count=call.getArguments().size();
            if (count!=1 && count!=2) return null;
            Expression argument=call.getArgument(0);
            Integral domain=Integral.domain(type);
            if (count==1 && call.getNameAsString().equals("valueOf")) {
                Integral number=read(argument,depth);
                if (number!=null) {
                    if (Integral.domain(number.type).high>domain.high) return null;
                    return number.as(type);
                }
            }
            int radix=10;
            if (count==2) {
                Integral base=read(call.getArgument(1),depth);
                if (base==null || base.type==JDBCType.BIGINT || base.overflow || base.low!=base.high ||
                        base.low<Character.MIN_RADIX || base.high>Character.MAX_RADIX) return null;
                radix=(int)base.low;
            }
            if (characters==null) characters=new CharacterFlow(false,this);
            Set<String> texts=characters.read(argument,depth);
            if (texts==null || texts.isEmpty() || texts.size()>64) return null;
            long[] values=new long[texts.size()];
            int index=0;
            for (String text:texts) {
                if (text==null || text.isEmpty() || text.length()>128) return null;
                long value;
                try { value=Long.parseLong(text,radix); }
                catch (NumberFormatException invalid) { return null; }
                if (value<domain.low || value>domain.high) return null;
                values[index++]=value;
            }
            return Integral.discrete(type,values,false);
        }

        private JDBCType boxed(String spelling) {
            switch (receiverType(spelling)) {
                case "java.lang.Byte": return JDBCType.TINYINT;
                case "java.lang.Short": return JDBCType.SMALLINT;
                case "java.lang.Integer": return JDBCType.INTEGER;
                case "java.lang.Long": return JDBCType.BIGINT;
                default: return null;
            }
        }

        @Override Integral evaluate(Expression expression,int depth) {
            // Primitive consumers unbox before JDBC is reached. A typed
            // setObject may still handle null through its reference flow.
            if (expression.isNullLiteralExpr()) {
                mayThrow=true;
                return null;
            }
            if (expression.isFieldAccessExpr() && "length".equals(expression.asFieldAccessExpr().getNameAsString())) {
                if (arrays==null) arrays=new ByteArrayFlow(this);
                BindContract bytes=arrays.read(expression.asFieldAccessExpr().getScope(),depth);
                if (bytes==null || !bytes.binaryLengthBound(false).isPresent()) { mayThrow=true; return null; }
                return new Integral(JDBCType.INTEGER,bytes.binaryLengthBound(false).getAsInt(),bytes.binaryLengthBound(true).getAsInt());
            }
            if (expression.isMethodCallExpr()) {
                MethodCallExpr call=expression.asMethodCallExpr();
                if (!call.getScope().isPresent()) return null;
                String method=call.getNameAsString();
                if (call.getArguments().isEmpty()) {
                    Expression receiver=call.getScope().get();
                    switch (method) {
                        case "length": return stringLength(receiver,depth,false);
                        case "getYear": return civilField(receiver,ChronoField.YEAR,depth);
                        case "getMonthValue": return civilField(receiver,ChronoField.MONTH_OF_YEAR,depth);
                        case "getDayOfMonth": return civilField(receiver,ChronoField.DAY_OF_MONTH,depth);
                        case "getDayOfYear": return civilField(receiver,ChronoField.DAY_OF_YEAR,depth);
                        case "getHour": return civilField(receiver,ChronoField.HOUR_OF_DAY,depth);
                        case "getMinute": return civilField(receiver,ChronoField.MINUTE_OF_HOUR,depth);
                        case "getSecond": return civilField(receiver,ChronoField.SECOND_OF_MINUTE,depth);
                        case "getNano": return civilField(receiver,ChronoField.NANO_OF_SECOND,depth);
                        case "toEpochDay": return civilField(receiver,ChronoField.EPOCH_DAY,depth);
                        case "toNanoOfDay": return civilField(receiver,ChronoField.NANO_OF_DAY,depth);
                        case "toSecondOfDay": return civilField(receiver,ChronoField.SECOND_OF_DAY,depth);
                        case "byteValueExact": return exactDecimal(receiver,JDBCType.TINYINT,depth);
                        case "shortValueExact": return exactDecimal(receiver,JDBCType.SMALLINT,depth);
                        case "intValueExact": return exactDecimal(receiver,JDBCType.INTEGER,depth);
                        case "longValueExact": return exactDecimal(receiver,JDBCType.BIGINT,depth);
                        default: break;
                    }
                }
                if (method.equals("codePointCount") && call.getArguments().size()==2 &&
                        call.getArgument(0).isIntegerLiteralExpr() && "0".equals(call.getArgument(0).asIntegerLiteralExpr().getValue()) &&
                        call.getArgument(1).isMethodCallExpr()) {
                    MethodCallExpr end=call.getArgument(1).asMethodCallExpr();
                    Expression receiver=call.getScope().get();
                    if ("length".equals(end.getNameAsString()) && end.getArguments().isEmpty() &&
                            end.getScope().isPresent() && sameRead(receiver,end.getScope().get()))
                        return stringLength(receiver,depth,true);
                    mayThrow=true;
                    return null;
                }
                boolean absolute=method.equals("abs");
                String owner=javaLangOwner(call.getScope().get());
                JDBCType wrapper=boxed(owner);
                if (wrapper!=null && ("valueOf".equals(method) ||
                        method.equals(wrapper==JDBCType.BIGINT?"parseLong":wrapper==JDBCType.INTEGER?"parseInt":
                                wrapper==JDBCType.SMALLINT?"parseShort":"parseByte"))) {
                    Integral parsed=parsedInteger(call,wrapper,depth);
                    if (parsed==null) mayThrow=true;
                    return parsed;
                }
                if (!owner.equals("java.lang.Math") && !owner.equals("java.lang.StrictMath")) return null;
                if (method.equals("absExact") && call.getArguments().size()==1) {
                    Integral value=read(call.getArgument(0),depth);
                    if (value==null || value.overflow || value.contains(value.type==JDBCType.BIGINT?Long.MIN_VALUE:Integer.MIN_VALUE)) {
                        mayThrow=true;
                        return null;
                    }
                    return value.absolute();
                }
                if (call.getArguments().size()==2) {
                    switch (method) {
                        case "floorDiv": case "floorDivExact": case "floorMod":
                        case "ceilDiv": case "ceilDivExact": case "ceilMod": case "divideExact":
                            int direction=method.startsWith("floor")?-1:method.startsWith("ceil")?1:0;
                            return division(read(call.getArgument(0),depth),read(call.getArgument(1),depth),
                                    method.endsWith("Mod"),method.endsWith("Exact"),direction,
                                    sameRead(call.getArgument(0),call.getArgument(1)));
                        default: break;
                    }
                }
                if (method.endsWith("Exact")) return checked(call,depth);
                if ((!absolute && !method.equals("min") && !method.equals("max")) ||
                        call.getArguments().size()!=(absolute?1:2)) return null;
                Integral first=read(call.getArgument(0),depth);
                if (first==null) return null;
                if (absolute) return first.absolute();
                Integral second=read(call.getArgument(1),depth);
                return second==null?null:first.extrema(second,method.equals("min"));
            }
            if (expression.isEnclosedExpr()) return read(expression.asEnclosedExpr().getInner(),depth);
            if (expression.isCastExpr()) {
                CastExpr cast=expression.asCastExpr();
                JDBCType target=signedJavaType(cast.getTypeAsString());
                boolean wrapper=target==null;
                if (wrapper) target=boxed(cast.getTypeAsString());
                if (target==null) return null;
                Integral inner=read(cast.getExpression(),depth);
                if (wrapper && (inner==null || inner.type!=target)) { mayThrow=true; return null; }
                return inner==null?Integral.domain(target):inner.as(target);
            }
            if (expression.isSwitchExpr()) {
                // Do not infer a common primitive promotion from pairwise
                // conditional rules. Require the same type at every exit.
                Integral joined=null;
                for (Expression arm:allArms(expression)) {
                    Integral next=read(arm,depth);
                    if (next==null || joined!=null && joined.type!=next.type) return null;
                    joined=joined==null?next:joined.join(next,joined.type);
                    if (joined==null) return null;
                }
                return joined;
            }
            if (expression.isConditionalExpr()) {
                ConditionalExpr choice=expression.asConditionalExpr();
                Integral a=read(choice.getThenExpr(),depth),b=read(choice.getElseExpr(),depth);
                if (a==null || b==null) return null;
                JDBCType promoted=conditionalIntegral(choice,a.type,b.type);
                if (promoted==null) return null;
                Expression selected=selectedArm(choice);
                if (selected==null) return a.join(b,promoted);
                return (selected==choice.getThenExpr()?a:b).as(promoted);
            }
            if (expression.isBinaryExpr()) {
                BinaryExpr binary=expression.asBinaryExpr();
                Integral left=read(binary.getLeft(),depth);
                Integral right=read(binary.getRight(),depth);
                boolean shared=sameRead(binary.getLeft(),binary.getRight());
                if (binary.getOperator()==BinaryExpr.Operator.DIVIDE || binary.getOperator()==BinaryExpr.Operator.REMAINDER)
                    return division(left,right,binary.getOperator()==BinaryExpr.Operator.REMAINDER,false,0,shared);
                return left==null || right==null?null:left.arithmetic(binary.getOperator(),right,false,0,shared);
            }
            Long literal=integerLiteral(expression);
            if (literal!=null) {
                Expression operand=expression.isUnaryExpr()?expression.asUnaryExpr().getExpression():expression;
                JDBCType type=operand.isLongLiteralExpr()?JDBCType.BIGINT:JDBCType.INTEGER;
                return new Integral(type,literal,literal);
            }
            if (expression.isUnaryExpr()) {
                UnaryExpr unary=expression.asUnaryExpr();
                Integral input=read(unary.getExpression(),depth);
                if (input==null) return null;
                JDBCType type=input.type==JDBCType.BIGINT?JDBCType.BIGINT:JDBCType.INTEGER;
                switch (unary.getOperator()) {
                    case PLUS: return input.as(type);
                    case MINUS: return new Integral(type,0,0).arithmetic(BinaryExpr.Operator.MINUS,input);
                    case BITWISE_COMPLEMENT:
                        long[] points=input.points.clone();
                        for (int i=0;i<points.length;i++) points[i]=~points[i];
                        return points.length==0?new Integral(type,~input.high,~input.low,points,input.overflow):
                                Integral.discrete(type,points,input.overflow);
                    default: return null;
                }
            }
            if (expression.isIntegerLiteralExpr() || expression.isLongLiteralExpr()) {
                mayThrow=true;
                return null;
            }
            if (!expression.isNameExpr()) return null;
            String name=expression.asNameExpr().getNameAsString();
            MethodDeclaration method=ancestor(expression,MethodDeclaration.class).orElse(null);
            if (method==null) return null;
            MethodScope scope=scopes.computeIfAbsent(method,MethodScope::new);
            List<Parameter> parameters=scope.parameters.getOrDefault(name,Collections.emptyList());
            List<VariableDeclarator> locals=scope.variables.getOrDefault(name,Collections.emptyList());
            if (locals.isEmpty() && parameters.size()==1 && method.getParameters().contains(parameters.get(0))) {
                String type=parameters.get(0).getTypeAsString();
                JDBCType wrapper=boxed(type);
                if (wrapper!=null) {
                    if (Boolean.FALSE.equals(nullGuard(expression.asNameExpr()))) return Integral.domain(wrapper);
                    mayThrow=true;
                    return null;
                }
                return Integral.domain(signedJavaType(type));
            }
            if (parameters.isEmpty() && locals.size()==1) {
                VariableDeclarator local=locals.get(0);
                Statement declaration=ancestor(local,Statement.class).orElse(null);
                if (declaration instanceof ExpressionStmt && start(local)<start(expression)) {
                    JDBCType type=signedJavaType(local.getTypeAsString());
                    if (local.getType().isVarType()) {
                        Integral initial=read(local.getInitializer().orElse(null),depth);
                        if (initial==null) return null;
                        type=initial.type;
                    }
                    boolean wrapper=type==null;
                    if (wrapper) type=boxed(local.getTypeAsString());
                    if (type==null) return null;
                    if (wrapper) {
                        Boolean guarded=nullGuard(expression.asNameExpr());
                        if (Boolean.FALSE.equals(guarded)) return Integral.domain(type);
                        if (Boolean.TRUE.equals(guarded)) { mayThrow=true; return null; }
                    }
                    Integral result=null;
                    for (Expression origin:scalarOrigins(expression.asNameExpr(),local,scope)) {
                        Integral initial=read(origin,depth);
                        if (wrapper && (initial==null || initial.type!=type)) { mayThrow=true; return null; }
                        if (initial==null) return Integral.domain(type);
                        Integral next=initial.as(type);
                        result=result==null?next:result.join(next,type);
                    }
                    if (wrapper && result==null) { mayThrow=true; return null; }
                    return result==null?Integral.domain(type):result;
                }
            }
            return null;
        }
    }

    private static JDBCType unboxedIntegral(String type) {
        switch (type) {
            case "BYTE": return JDBCType.TINYINT;
            case "SHORT": return JDBCType.SMALLINT;
            case "INTEGER": return JDBCType.INTEGER;
            case "LONG": return JDBCType.BIGINT;
            default: return signedJavaType(type);
        }
    }

    // JLS 15.25.2. A reaching value alone does not prove a compile-time
    // constant. Both overload selection and range analysis use this rule.
    static JDBCType conditionalIntegral(ConditionalExpr choice,JDBCType a,JDBCType b) {
        if (a==null || b==null) return null;
        if (a==b) return a;
        if (a==JDBCType.BIGINT || b==JDBCType.BIGINT) return JDBCType.BIGINT;
        if (a!=JDBCType.INTEGER && b!=JDBCType.INTEGER) return JDBCType.SMALLINT;
        boolean first=a==JDBCType.INTEGER;
        Long literal=integerLiteral(innerGroup(first?choice.getThenExpr():choice.getElseExpr()));
        if (literal==null) return null;
        JDBCType narrow=first?b:a;
        Integral bounds=Integral.domain(narrow);
        return bounds!=null && literal>=bounds.low && literal<=bounds.high?narrow:JDBCType.INTEGER;
    }

    static JDBCType signedJavaType(String type) {
        switch (type) {
            case "byte": return JDBCType.TINYINT;
            case "short": return JDBCType.SMALLINT;
            case "int": return JDBCType.INTEGER;
            case "long": return JDBCType.BIGINT;
            default: return null;
        }
    }

    private int parameterIndex(MethodCallExpr use) {
        int arity=use.getArguments().size();
        if (arity!=2 && !((arity==3 || arity==4) && use.getNameAsString().equals("setObject"))) return -1;
        return resolvedIndex(use.getArgument(0));
    }
    // Record the value at each argument evaluation, not the final counter.
    // A conditional or deferred write breaks the sequence until an explicit reset.
    private void indexCounter(MethodScope scope,String name) {
        List<VariableDeclarator> locals=scope.variables.getOrDefault(name,Collections.emptyList());
        if (locals.size()!=1 || scope.parameters.containsKey(name)) return;
        VariableDeclarator local=locals.get(0);
        Statement declaration=ancestor(local,Statement.class).orElse(null);
        if (!local.getTypeAsString().equals("int") || !(declaration instanceof ExpressionStmt) ||
                !(declaration.getParentNode().orElse(null) instanceof BlockStmt)) return;
        Node block=declaration.getParentNode().get();
        List<NameExpr> writes=scope.writes.getOrDefault(name,Collections.emptyList());
        if (writes.isEmpty() || writes.size()>1024 ||
                writes.stream().noneMatch(w->w.getParentNode().orElse(null) instanceof UnaryExpr)) return;
        Set<NameExpr> changes=Collections.newSetFromMap(new IdentityHashMap<NameExpr,Boolean>());
        changes.addAll(writes);
        Integer current=local.getInitializer().isPresent()?nonNegativeInt(local.getInitializer().get()):null;
        for (NameExpr use:scope.uses.getOrDefault(name,Collections.emptyList())) {
            if (!before(declaration,use)) continue;
            Statement statement=ancestor(use,Statement.class).orElse(null);
            boolean direct=statement instanceof ExpressionStmt && statement.getParentNode().orElse(null)==block;
            Node parent=use.getParentNode().orElse(null);
            if (!changes.contains(use)) {
                if (direct && current!=null && parent instanceof MethodCallExpr &&
                        ((ExpressionStmt)statement).getExpression()==parent && !((MethodCallExpr)parent).getArguments().isEmpty() &&
                        ((MethodCallExpr)parent).getArgument(0)==use)
                    scope.counterSlots.put(use,current);
                continue;
            }
            if (!direct) { current=null; continue; }
            Expression action=((ExpressionStmt)statement).getExpression();
            if (parent==action && action.isAssignExpr() && action.asAssignExpr().getOperator()==AssignExpr.Operator.ASSIGN) {
                current=nonNegativeInt(action.asAssignExpr().getValue());
                continue;
            }
            if (current==null || !(parent instanceof UnaryExpr) || parent!=action &&
                    (!action.isMethodCallExpr() || action.asMethodCallExpr().getArguments().isEmpty() ||
                            action.asMethodCallExpr().getArgument(0)!=parent)) {
                current=null;
                continue;
            }
            UnaryExpr step=(UnaryExpr)parent;
            int delta=step.getOperator()==UnaryExpr.Operator.POSTFIX_INCREMENT ||
                    step.getOperator()==UnaryExpr.Operator.PREFIX_INCREMENT?1:-1;
            long next=(long)current+delta;
            if (next<0 || next>Integer.MAX_VALUE) { current=null; continue; }
            scope.counterSlots.put(step,step.getOperator().isPostfix()?current:(int)next);
            current=(int)next;
        }
    }

    private int resolvedIndex(Expression expression) {
        Expression operand=expression.isUnaryExpr()?expression.asUnaryExpr().getExpression():expression;
        if (operand.isNameExpr()) {
            MethodDeclaration method=ancestor(expression,MethodDeclaration.class).orElse(null);
            if (method!=null) {
                MethodScope scope=scopes.computeIfAbsent(method,MethodScope::new);
                String name=operand.asNameExpr().getNameAsString();
                if (scope.scannedCounters.add(name)) indexCounter(scope,name);
                Integer slot=scope.counterSlots.get(expression);
                if (slot!=null) return slot>=1 && slot<=99999?slot:-1;
            }
        }
        if (expression.isIntegerLiteralExpr()) {
            Long slot=integerLiteral(expression);
            return slot!=null && slot>=1 && slot<=99999?slot.intValue():-1;
        }
        Integral value=integral(expression,0);
        if (value==null || value.type==JDBCType.BIGINT || value.overflow ||
                value.low!=value.high || value.low<1 || value.high>99999) return -1;
        return (int)value.low;
    }


    private String receiverType(MethodCallExpr call) {
        return referenceType(call.getScope().orElse(null),call);
    }

    private String referenceType(Expression reference,Node use) {
        Node declaration=referenceDeclaration(reference,use);
        if (declaration instanceof Parameter) return declaredClass(((Parameter)declaration).getType());
        if (declaration instanceof VariableDeclarator) return declaredClass(((VariableDeclarator)declaration).getType());
        return "";
    }

    // Arguments of new T(...) are evaluated in the enclosing lexical scope.
    // Crossing the body of an anonymous subclass requires separate resolution.
    private static boolean anonymousCreation(Node node) {
        return node instanceof ObjectCreationExpr && ((ObjectCreationExpr)node).getAnonymousClassBody().isPresent();
    }

    private Node referenceDeclaration(Expression reference,Node use) {
        reference=innerGroup(reference);
        if (reference==null) return null;
        boolean explicitThis=reference instanceof FieldAccessExpr && ((FieldAccessExpr)reference).getScope() instanceof ThisExpr &&
                !((ThisExpr)((FieldAccessExpr)reference).getScope()).getTypeName().isPresent();
        if (!reference.isNameExpr() && !explicitThis) return null;
        String variable=explicitThis?reference.asFieldAccessExpr().getNameAsString():reference.asNameExpr().getNameAsString();
        MethodDeclaration method=ancestor(use,MethodDeclaration.class).orElse(null);
        if (method==null) return null;
        for (Node n=use;n!=method;n=n.getParentNode().orElse(null))
            if (n==null || n instanceof TypeDeclaration || anonymousCreation(n)) return null;
        MethodScope scope=scopes.computeIfAbsent(method,MethodScope::new);
        if (!explicitThis) {
            List<Parameter> candidates=scope.parameters.getOrDefault(variable,Collections.emptyList());
            List<VariableDeclarator> locals=scope.variables.getOrDefault(variable,Collections.emptyList());
            if (!candidates.isEmpty()) return candidates.size()==1 && locals.isEmpty() && method.getParameters().contains(candidates.get(0))?
                    candidates.get(0):null;
            if (!locals.isEmpty()) return locals.size()==1 && visibleLocal(locals.get(0),use,method)?
                    locals.get(0):null;
        }
        Node owner=method.getParentNode().orElse(null);
        if (!(owner instanceof TypeDeclaration)) return null;
        VariableDeclarator found=fieldsOf((TypeDeclaration<?>)owner).get(variable);
        if (found==null) return null;
        Node member=found.getParentNode().orElse(null);
        return member instanceof FieldDeclaration && (!method.isStatic() || ((FieldDeclaration)member).isStatic() ||
                owner instanceof ClassOrInterfaceDeclaration && ((ClassOrInterfaceDeclaration)owner).isInterface())?found:null;
    }

    private boolean visibleLocal(VariableDeclarator declaration,Node use,MethodDeclaration method) {
        Statement statement=ancestor(declaration,Statement.class).orElse(null);
        if (!(statement instanceof ExpressionStmt) || start(declaration)>=start(use)) return false;
        Node block=statement.getParentNode().orElse(null);
        if (!(block instanceof BlockStmt)) return false;
        for (Node node=use;node!=method && node!=null;node=node.getParentNode().orElse(null)) if (node==block) return true;
        return false;
    }

    private String declaredClass(com.github.javaparser.ast.type.Type type) {
        return type.isClassOrInterfaceType()?resolvedType(type.asClassOrInterfaceType().getNameWithScope()):"";
    }

    private String resolvedType(String type) {
        int dot=type.indexOf('.');
        if (dot<0) return shadowedTypes.contains(type)?"":importedTypes.getOrDefault(type,"");
        // A source type or type parameter can shadow even a package prefix.
        // Do not interpret a nested business type as a JDBC or ORM API.
        String first=type.substring(0,dot);
        if (shadowedTypes.contains(first)) return "";
        String owner=importedTypes.get(first);
        return owner==null?type:owner+type.substring(dot);
    }

    private int start(Node node) { return sourceView.original(translatedStart(node)); }

    private int literalEnd(LiteralStringValueExpr node) {
        String token=node.getTokenRange().orElseThrow(()->new IllegalArgumentException("JAVA_LITERAL_COORDINATES")).toString();
        return sourceView.original(translatedStart(node)+token.length());
    }

    private int translatedStart(Node node) {
        int point=translatedOffset(node.getBegin().orElse(null));
        if (point<0) throw new IllegalArgumentException("JAVA_SOURCE_COORDINATES_REQUIRED");
        return point;
    }

    private int translatedOffset(Position p) {
        if (p==null || p.line<1 || p.line>lines.length || p.column<1) return -1;
        long index=(long)lines[p.line-1]+p.column-1;
        return index>sourceView.text.length() || p.line<lines.length && index>=lines[p.line]?-1:(int)index;
    }
    // JavaParser also models numeric and character literals as LiteralStringValueExpr.
    // Only Java strings and text blocks have SQL string coordinates.
    private static List<LiteralStringValueExpr> sqlStrings(Node tree) {
        return tree.findAll(LiteralStringValueExpr.class,
                n->n instanceof StringLiteralExpr || n instanceof TextBlockLiteralExpr);
    }

    private static String stringValue(LiteralStringValueExpr node) {
        if (node instanceof TextBlockLiteralExpr) return ((TextBlockLiteralExpr)node).asString();
        if (node instanceof StringLiteralExpr) return ((StringLiteralExpr)node).asString();
        throw new IllegalArgumentException("JAVA_LITERAL_COORDINATES");
    }

    // JLS 3.10.6: normalize line endings and remove incidental whitespace before
    // processing escapes. Each surviving UTF-16 unit retains its physical position.
    private static String stripBlock(String raw,DecodedOffsets positions) {
        int limit=raw.length()-3,first=3;
        while (first<limit && blockSpace(raw.charAt(first))) first++;
        if (first>=limit || raw.charAt(first)!='\r' && raw.charAt(first)!='\n')
            throw new IllegalArgumentException("JAVA_LITERAL_COORDINATES");
        first=nextLine(raw,first,limit);
        int indent=Integer.MAX_VALUE;
        for (int line=first;;) {
            int pos=line;
            while (pos<limit && blockSpace(raw.charAt(pos))) pos++;
            if (pos==limit || raw.charAt(pos)!='\r' && raw.charAt(pos)!='\n')
                indent=Math.min(indent,pos-line);
            while (pos<limit && raw.charAt(pos)!='\r' && raw.charAt(pos)!='\n') pos++;
            if (pos==limit) break;
            line=nextLine(raw,pos,limit);
        }
        StringBuilder text=new StringBuilder();
        for (int line=first;;) {
            int end=line;
            while (end<limit && raw.charAt(end)!='\r' && raw.charAt(end)!='\n') end++;
            int trimmed=end;
            while (trimmed>line && Character.isWhitespace(raw.charAt(trimmed-1))) trimmed--;
            int content=Math.min(trimmed,line+Math.min(indent,end-line));
            positions.start(text.length(),content);
            text.append(raw,content,trimmed);
            if (end==limit) return text.toString();
            positions.start(text.length(),end);
            text.append('\n');
            line=nextLine(raw,end,limit);
            positions.end(text.length(),line);
        }
    }

    private static int nextLine(String raw,int at,int limit) {
        return raw.charAt(at)=='\r' && at+1<limit && raw.charAt(at+1)=='\n'?at+2:at+1;
    }

    private static boolean blockSpace(char c) { return c==' ' || c=='\t' || c=='\f'; }

    private final class Literal {
        final int base;
        final String value;
        final DecodedOffsets offsets;
        Literal(LiteralStringValueExpr node,int base) {
            this.base=base;
            String token=node.getTokenRange().orElseThrow(()->new IllegalArgumentException("JAVA_LITERAL_COORDINATES")).toString();
            int begin=translatedStart(node);
            if (!sourceView.text.startsWith(token,begin) || token.length()<2 || token.charAt(0)!='"')
                throw new IllegalArgumentException("JAVA_LITERAL_COORDINATES");
            value=stringValue(node);
            boolean block=node instanceof TextBlockLiteralExpr;
            DecodedOffsets positions=block?new DecodedOffsets(0):null;
            if (block) token=stripBlock(token,positions);
            offsets=new DecodedOffsets(sourceView.original(begin+(block?positions.start(0):1)));
            int decoded=0;
            int i=block?0:1,limit=block?token.length():token.length()-1;
            int nextCheckpoint=4096;
            while (i<limit) {
                if (i>=nextCheckpoint) {
                    SqlEngine.checkAnalysisCancellation();
                    nextCheckpoint=i+4096;
                }
                if (block && token.charAt(i)=='\\' && i+1<limit && token.charAt(i+1)=='\n') {
                    i+=2;
                    continue;
                }
                if (decoded>=value.length()) throw new IllegalArgumentException("JAVA_LITERAL_ESCAPE");
                offsets.start(decoded,sourceView.original(begin+(block?positions.start(i):i)));
                char c=token.charAt(i++);
                if (c=='\\') {
                    if (i>=limit) throw new IllegalArgumentException("JAVA_LITERAL_ESCAPE");
                    char escape=token.charAt(i++);
                    int index="btnfr\"'\\s".indexOf(escape);
                    if (index>=0) c="\b\t\n\f\r\"'\\ ".charAt(index);
                    else if (escape>='0' && escape<='7') {
                        int n=escape-'0', remaining=escape<='3'?2:1;
                        while (remaining-->0 && i<limit && token.charAt(i)>='0' && token.charAt(i)<='7')
                            n=n*8+token.charAt(i++)-'0';
                        c=(char)n;
                    } else throw new IllegalArgumentException("JAVA_LITERAL_ESCAPE");
                }
                if (value.charAt(decoded++)!=c) throw new IllegalArgumentException("JAVA_LITERAL_ESCAPE");
                offsets.end(decoded,sourceView.original(begin+(block?positions.end(i):i)));
            }
            offsets.start(decoded,sourceView.original(begin+(block?positions.start(i):i)));
            if (decoded!=value.length()) throw new IllegalArgumentException("JAVA_LITERAL_ESCAPE");
        }
        boolean contains(int start,int end) { return start>=base && end<=base+value.length(); }
        int offset(int sqlOffset) { return offsets.start(sqlOffset-base); }
        int endOffset(int sqlOffset) { return offsets.end(sqlOffset-base); }
        TextEdit encode(TextEdit edit,int left,Span range,String raw) {
            if (raw.equals(edit.original)) return edit.remap(range,raw,escaped(edit.replacement));
            // Only untouched gaps may contain physical breaks. The encoder
            // must never consume a newline as part of a replacement.
            boolean[] crossed={false};
            TextEdit encoded=UnitPlan.encodedLines(edit,java,range,raw,i->offset(left+i),i->endOffset(left+i),
                    (index,begin,end,text)->{
                        for (int i=begin;i<end;i++) if (java.charAt(i)=='\n' || java.charAt(i)=='\r') {
                            crossed[0]=true;
                            break;
                        }
                        return escaped(text);
                    });
            return crossed[0]?null:encoded;
        }
    }

    private static String escaped(String value) {
        return value.replace("\\","\\\\").replace("\"","\\\"").replace("\r","\\r").replace("\n","\\n")
                .replace("\t","\\t").replace("\b","\\b").replace("\f","\\f");
    }
}
