package io.utililabs.jsm.extract;

import io.utililabs.jsm.sql.TemporalFormat.YearBasis;
import java.sql.JDBCType;
import java.util.*;
import io.utililabs.jsm.sql.BindContract;
import io.utililabs.jsm.sql.SqlPlan;

/** Declaration or reference from a parsed container. Numeric bounds are transient analysis evidence. */
public final class MapperSymbol {
    public static final int MAX_SITES=131072;
    public static final long MAX_TEXT_UNITS=Math.min(32L<<20,Runtime.getRuntime().maxMemory()/16);
    private static final java.util.regex.Pattern SYMBOL_NAME=java.util.regex.Pattern.compile("[\\p{L}\\p{N}_.-]{1,512}");

    // Charge each occurrence, independent of interning and worker scheduling.
    // Keep this constant-time even when a binding has a large DTO graph.
    private final long textUnits;
    public long referenceTextUnits() {
        long units=textUnits;
        for (String base:directBases) units+=base.length();
        if (queryPrefixes!=null) for (String prefix:queryPrefixes) units+=prefix.length();
        return units;
    }

    private long measureText() {
        long total=(long)length(framework)+length(name)+length(owner)+length(parameter)+length(flow)+
                length(databaseId)+length(persistenceUnit)+length(jpaLocation)+length(javaSignature)+
                (bindingSite==null?0:length(bindingSite.path));
        if (nestedInput!=null) total+=nestedInput.referenceTextUnits();
        for (DtoProperty property:properties) {
            if (property==null) throw new IllegalStateException("REFERENCE_SYMBOL_INCOMPLETE");
            total+=(long)length(property.name)+length(property.setter)+length(property.dtoClass);
        }
        return total;
    }

    private static int length(String value) { return value==null?0:value.length(); }

    // One physical consumer may expand into many paths before its file batch
    // sees a single symbol. Never publish the prefix of a rejected vote.
    static final class Pending implements java.util.function.Consumer<MapperSymbol> {
        private final List<MapperSymbol> sites=new ArrayList<>();
        private boolean discarded,overflow;
        private long textUnits;
        @Override public void accept(MapperSymbol symbol) {
            if (discarded) return;
            if (sites.size()==MAX_SITES || (textUnits+=Objects.requireNonNull(symbol).referenceTextUnits())>MAX_TEXT_UNITS) {
                overflow=true;
                discard();
            } else sites.add(symbol);
        }
        java.util.function.Consumer<MapperSymbol> sink(java.util.function.Consumer<MapperSymbol> parent) {
            return parent instanceof IndexedSink?(IndexedSink)this::accept:this;
        }
        void discard() {
            sites.clear();
            discarded=true;
        }
        UnitPlan check(UnitPlan plan) {
            if (!overflow || plan.diagnostic.endsWith("INTERNAL_FAILURE") || "CANCELLED".equals(plan.diagnostic))
                return plan;
            return plan.revised(plan.offset,"REFERENCE_FLOW_LIMIT",Collections.emptyList(),plan.sqlUnits);
        }
        void publish(java.util.function.Consumer<MapperSymbol> parent) {
            if (!discarded) sites.forEach(parent);
            discard();
        }
    }

    public enum Kind { STATEMENT, FRAGMENT, CALL, INCLUDE, CALL_INPUT, BIND_USE, DTO_TYPE, RECORD_TYPE, DTO_ARGUMENT,
        MAPPER_PARENT, MAPPER_METHOD, MAPPER_HELPER, MAPPER_INVOCATION, MAPPER_ARGUMENT, READ_ONLY_MAP,
        JPA_UNIT, JPA_ENTITY, JPA_MAPPING, JPA_MANAGED_TYPE, JPA_ORM_DOCUMENT, JPA_QUERY, JPA_CALL, JPA_RESULT_MAP, JPA_RESULT_USE }
    // Java invocation conversions are independent of the supported JDBC domains.
    public static final class InvocationType {
        private InvocationType() {}
        private static final List<String> PRIMITIVES=Arrays.asList("byte","short","int","long","float","double","char","boolean");
        private static final List<String> WRAPPERS=Arrays.asList("BYTE","SHORT","INTEGER","LONG",
                "java.lang.Float","java.lang.Double","java.lang.Character","java.lang.Boolean");

        static String box(String type) {
            int index=PRIMITIVES.indexOf(type);
            return index<0?type:WRAPPERS.get(index);
        }

        static boolean primitiveOrWrapper(String type) {
            return PRIMITIVES.contains(type) || WRAPPERS.contains(type);
        }

        private static boolean widens(int from,int to) {
            if (from<0 || to<0) return false;
            if (from==to) return true;
            // char widens to int and its successors. boolean has no numeric conversion.
            return to<=5 && (from==6?to>=2:from<to);
        }

        static String conditional(String left,String right) {
            int a=WRAPPERS.indexOf(box(left)),b=WRAPPERS.indexOf(box(right));
            if (a<0 || b<0) return null;
            if (a==b) return PRIMITIVES.get(a);
            if (a==7 || b==7) return null;
            if (a==5 || b==5) return "double";
            if (a==4 || b==4) return "float";
            if (a==6 || b==6) {
                if (a==3 || b==3) return "long";
                // An int constant can narrow to char. Leave that case to value analysis.
                return a==2 || b==2?null:"int";
            }
            return null;
        }

        public static boolean strict(String from,String to) {
            if (from.equals(to)) return true;
            int primitive=PRIMITIVES.indexOf(from),target=PRIMITIVES.indexOf(to);
            if (primitive>=0 || target>=0) return widens(primitive,target);
            if ("java.lang.Object".equals(to) || ValueType.JAVA_NULL.name().equals(from)) return true;
            if ("java.lang.Number".equals(to)) {
                int wrapper=WRAPPERS.indexOf(from);
                return wrapper>=0 && wrapper<=5 || "DECIMAL".equals(from);
            }
            return "java.lang.CharSequence".equals(to) && "STRING".equals(from);
        }

        public static boolean loose(String from,String to) {
            int primitive=PRIMITIVES.indexOf(from);
            return primitive>=0?strict(WRAPPERS.get(primitive),to):widens(WRAPPERS.indexOf(from),PRIMITIVES.indexOf(to));
        }
    }

    public enum ValueType {
        UNKNOWN(null), JAVA_NULL(null), STRING(JDBCType.VARCHAR), SHORT(JDBCType.SMALLINT),
        INTEGER(JDBCType.INTEGER), LONG(JDBCType.BIGINT), BYTE(JDBCType.TINYINT), BYTE_ARRAY(JDBCType.VARBINARY),
        DECIMAL(JDBCType.DECIMAL), LOCAL_DATE(JDBCType.DATE), LOCAL_TIME(JDBCType.TIME), LOCAL_DATE_TIME(JDBCType.TIMESTAMP);
        private final JDBCType jdbc;
        ValueType(JDBCType jdbc) { this.jdbc=jdbc; }
        public boolean conflicts(ValueType expected) {
            return this!=UNKNOWN && this!=JAVA_NULL && expected!=UNKNOWN && this!=expected;
        }
        private static final Map<JDBCType,ValueType> SETTERS=new EnumMap<>(JDBCType.class);
        static {
            for (ValueType value:values()) if (value.jdbc!=null) SETTERS.put(value.jdbc,value);
            SETTERS.put(JDBCType.NUMERIC,DECIMAL);
            SETTERS.put(JDBCType.NVARCHAR,STRING);
        }
        BindContract typedNull() {
            return jdbc==null?null:BindContract.sqlNull(jdbc);
        }
        static ValueType setter(JDBCType jdbc) {
            return SETTERS.getOrDefault(jdbc,UNKNOWN);
        }
    }
    public final Kind kind;
    public final String framework, name, owner;
    public final int offset;
    public final String parameter,flow;
    public final YearBasis year;
    public final ValueType valueType;
    public final transient BindContract capacity;
    public final int declarationOffset;
    public final String databaseId;
    public final String persistenceUnit,jpaLocation;
    private final int ordinal,arity;
    private final List<DtoProperty> properties;

    static final class Transfer {
        static final Transfer COPY=new Transfer(false,Collections.emptyList(),null);
        final boolean guarded;
        final List<Step> steps;
        final BindContract fallback;
        Transfer(boolean guarded,List<Step> steps,BindContract fallback) {
            this.fallback=fallback;
            this.guarded=guarded;
            this.steps=Collections.unmodifiableList(new ArrayList<>(steps));
        }
        static final class Step {
            final String operation;
            final int first;
            final Long end;
            final BindContract literal;
            Step(String operation,int first,Long end) {
                this.operation=operation; this.first=first; this.end=end; literal=null;
            }
            Step(String operation,BindContract literal) {
                this.operation=operation; this.literal=literal; first=0; end=null;
            }
            BindContract apply(BindContract value,boolean guarded) {
                if (literal!=null)
                    return value.affixedCapacity(literal,operation.equals("PREFIX"),!operation.equals("CONCAT"),guarded);
                if (operation.equals("TRIM")) return value.trimmedCapacity(guarded);
                if (operation.equals("SUBSTRING")) return value.substringCapacity(first,end,guarded);
                return operation.equals("REPEAT")?value.repeatedCapacity(first,guarded):null;
            }
        }
    }

    static final class DtoProperty {
        final Transfer transfer,reader;
        final String dtoClass;
        final String name;
        final int ordinal;
        final ValueType type;
        final boolean requiresProducerType;
        final String setter;
        final java.sql.JDBCType primitive;
        DtoProperty named(String alias) {
            return new DtoProperty(alias,ordinal,type,requiresProducerType,setter,primitive,transfer,dtoClass,reader);
        }

        DtoProperty(String name,int ordinal,ValueType type,boolean requiresProducerType,String setter,java.sql.JDBCType primitive) {
            this(name,ordinal,type,requiresProducerType,setter,primitive,Transfer.COPY);
        }
        DtoProperty(String name,int ordinal,ValueType type,boolean requiresProducerType,String setter,
                    java.sql.JDBCType primitive,Transfer transfer) {
            this(name,ordinal,type,requiresProducerType,setter,primitive,transfer,"");
        }
        DtoProperty(String name,int ordinal,ValueType type,boolean requiresProducerType,String setter,
                    java.sql.JDBCType primitive,Transfer transfer,String dtoClass) {
            this(name,ordinal,type,requiresProducerType,setter,primitive,transfer,dtoClass,Transfer.COPY);
        }
        DtoProperty(String name,int ordinal,ValueType type,boolean requiresProducerType,String setter,
                    java.sql.JDBCType primitive,Transfer transfer,String dtoClass,Transfer reader) {
            this.reader=reader;
            this.dtoClass=dtoClass;
            this.transfer=transfer;
            this.primitive=primitive;
            this.setter=setter;
            this.name=name; this.ordinal=ordinal; this.type=type; this.requiresProducerType=requiresProducerType;
        }
    }
    static final class Input {
        final String description;
        final YearBasis year;
        final ValueType type;
        final BindContract capacity;
        Input(String description,YearBasis year,ValueType type) { this(description,year,type,null); }
        Input(String description,YearBasis year,ValueType type,BindContract capacity) {
            this.description=description; this.year=year; this.type=type; this.capacity=capacity;
        }
        Input(String description,YearBasis year) { this(description,year,ValueType.STRING); }
        Input(String description,ValueType type) { this(description,YearBasis.UNKNOWN,type); }
        Input(String description) { this(description,ValueType.STRING); }
    }
    MapperSymbol(Kind kind,String framework,String name,String owner,int offset) {
        this(kind,framework,name,owner,offset,"","",YearBasis.UNKNOWN);
    }
    MapperSymbol(Kind kind,String framework,String name,String owner,int offset,String parameter,String flow,YearBasis year) {
        this(kind,framework,name,owner,offset,parameter,flow,year,ValueType.UNKNOWN);
    }
    MapperSymbol(Kind kind,String framework,String name,String owner,int offset,String parameter,String flow,YearBasis year,ValueType type) {
        this(kind,framework,name,owner,offset,parameter,flow,year,type,-1,null);
    }
    private MapperSymbol(Kind kind,String framework,String name,String owner,int offset,String parameter,String flow,YearBasis year,
                         ValueType type,int declarationOffset,String databaseId) {
        this(kind,framework,name,owner,offset,parameter,flow,year,type,declarationOffset,databaseId,-1,-1,Collections.emptyList());
    }
    private MapperSymbol(Kind kind,String framework,String name,String owner,int offset,String parameter,String flow,YearBasis year,
                         ValueType type,int declarationOffset,String databaseId,int ordinal,int arity,List<DtoProperty> properties) {
        this(kind,framework,name,owner,offset,parameter,flow,year,type,declarationOffset,databaseId,ordinal,arity,properties,null,null,null);
    }
    private MapperSymbol(Kind kind,String framework,String name,String owner,int offset,String parameter,String flow,YearBasis year,
                         ValueType type,int declarationOffset,String databaseId,int ordinal,int arity,List<DtoProperty> properties,
                         String persistenceUnit,String jpaLocation,BindContract capacity) {
        this(kind,framework,name,owner,offset,parameter,flow,year,type,declarationOffset,databaseId,ordinal,arity,
                properties,persistenceUnit,jpaLocation,capacity,"");
    }

    public final String javaSignature;
    public final MapperSymbol nestedInput;
    private MapperSymbol(Kind kind,String framework,String name,String owner,int offset,String parameter,String flow,YearBasis year,
                         ValueType type,int declarationOffset,String databaseId,int ordinal,int arity,List<DtoProperty> properties,
                         String persistenceUnit,String jpaLocation,BindContract capacity,String signature) {
        this(kind,framework,name,owner,offset,parameter,flow,year,type,declarationOffset,databaseId,ordinal,arity,
                properties,persistenceUnit,jpaLocation,capacity,signature,null);
    }
    private MapperSymbol(Kind kind,String framework,String name,String owner,int offset,String parameter,String flow,YearBasis year,
                         ValueType type,int declarationOffset,String databaseId,int ordinal,int arity,List<DtoProperty> properties,
                         String persistenceUnit,String jpaLocation,BindContract capacity,String signature,MapperSymbol nestedInput) {
        this(kind,framework,name,owner,offset,parameter,flow,year,type,declarationOffset,databaseId,ordinal,arity,
                properties,persistenceUnit,jpaLocation,capacity,signature,nestedInput,null);
    }

    public static final class BindingSite {
        public final String path;
        public final int line,column;
        BindingSite(String path,int[] location) {
            this.path=path;
            line=location[0];
            column=location[1];
        }
    }
    public final transient BindingSite bindingSite;

    static MapperSymbol binding(String framework,String owner,int offset,String parameter,String flow,YearBasis year,
                                ValueType type,BindingSite site) {
        return new MapperSymbol(Kind.BIND_USE,framework,"",owner,offset,parameter,flow,year,type,-1,null,
                -1,-1,Collections.emptyList(),null,null,null,"",null,site);
    }

    private MapperSymbol(Kind kind,String framework,String name,String owner,int offset,String parameter,String flow,YearBasis year,
                         ValueType type,int declarationOffset,String databaseId,int ordinal,int arity,List<DtoProperty> properties,
                         String persistenceUnit,String jpaLocation,BindContract capacity,String signature,MapperSymbol nestedInput,
                         BindingSite site) {
        this.bindingSite=site;
        this.nestedInput=nestedInput;
        this.javaSignature=signature;
        this.capacity=capacity;
        this.parameter=parameter; this.flow=flow;
        this.year=year;
        this.valueType=type;
        this.kind=kind; this.framework=framework;
        this.name=name!=null && SYMBOL_NAME.matcher(name).matches()?name:"";
        this.owner=owner; this.offset=offset;
        this.declarationOffset=declarationOffset; this.databaseId=databaseId;
        this.ordinal=ordinal; this.arity=arity; this.properties=properties;
        this.persistenceUnit=persistenceUnit; this.jpaLocation=jpaLocation;
        this.textUnits=measureText();
    }

    static MapperSymbol jpa(Kind kind,String name,String owner,int offset,String unit,String location) {
        return new MapperSymbol(kind,"jpa",name,owner,offset,"","",YearBasis.UNKNOWN,ValueType.UNKNOWN,-1,null,
                -1,-1,Collections.emptyList(),unit,location,null);
    }

    // Only the execution shape crosses the file index. Never retain call
    // values, SQL text or the planner graph in a persistence-unit symbol.
    private transient int nativeSlots=-1;
    private transient Boolean nativeRows;
    private transient boolean conflictingExecution,conflictingPositions;

    private transient java.util.function.BiPredicate<String,Boolean> scalarCheck;
    private transient String requestedGetter;
    private transient boolean unresolvedReceiver;
    private transient boolean observesNull;

    void nativeReceiver(String type) {
        requestedGetter=MapperXml.scalarGetter(type);
        unresolvedReceiver=requestedGetter==null;
        observesNull=type!=null && !primitiveResult(type);
    }

    void nativeDeclaration(SqlPlan plan) {
        if (plan.diagnostic.isEmpty()) {
            nativeRows=plan.resultColumnCount()>0;
            nativeSlots=plan.parameterCount;
            scalarCheck=plan.scalarCheck();
        }
    }

    void nativeExecution(int slots,boolean rows,boolean conflict) {
        if (nativeRows!=null) {
            conflictingExecution|=nativeRows!=rows;
            conflictingPositions|=nativeSlots>=0 && slots>=0 && nativeSlots!=slots;
        }
        if (slots>=0) nativeSlots=slots;
        nativeRows=rows;
        conflictingExecution|=conflict;
    }

    private transient int requiredSlots;
    private transient boolean unknownSlot;
    void requirePositions(int highest,boolean unknown,boolean gap) {
        requiredSlots=Math.max(requiredSlots,highest);
        unknownSlot|=unknown;
        conflictingPositions|=gap;
    }

    MapperSymbol alternativeQuery(String queryName) {
        MapperSymbol call=jpa(Kind.JPA_CALL,queryName,owner,offset,persistenceUnit,null);
        call.nativeSlots=nativeSlots;
        call.nativeRows=nativeRows;
        call.conflictingExecution=conflictingExecution;
        call.conflictingPositions=conflictingPositions;
        call.requiredSlots=requiredSlots;
        call.unknownSlot=unknownSlot;
        call.requestedGetter=requestedGetter;
        call.unresolvedReceiver=unresolvedReceiver;
        call.observesNull=observesNull;
        return call;
    }

    public String nativeConflict(MapperSymbol declaration) {
        if (declaration==null) return "JPA_RESULT_CONTRACT_REQUIRED";
        if (declaration.nativeRows==null) return "";
        if (unresolvedReceiver) return "JPA_RESULT_CONTRACT_REQUIRED";
        if (requestedGetter!=null && (declaration.scalarCheck==null ||
                !declaration.scalarCheck.test(requestedGetter,observesNull)))
            return "JPA_RESULT_CONTRACT_REQUIRED";
        if (nativeRows==null) return "";
        if (conflictingExecution || !nativeRows.equals(declaration.nativeRows))
            return "REFERENCE_JPA_EXECUTION_CONFLICT";
        if (conflictingPositions || declaration.nativeSlots>=0 && (requiredSlots>declaration.nativeSlots ||
                nativeSlots>=0 && nativeSlots!=declaration.nativeSlots || unknownSlot && declaration.nativeSlots==0))
            return "REFERENCE_JPA_PARAMETER_CONFLICT";
        return unknownSlot?"JPA_PARAMETER_PROFILE_REQUIRED":"";
    }

    // Only a proved, literal left edge may restrict a dynamic lookup.
    private transient Set<String> queryPrefixes;
    void lookupPrefixes(Set<String> prefixes) {
        queryPrefixes=Collections.unmodifiableSet(new LinkedHashSet<>(prefixes));
    }
    public Set<String> queryPrefixes() {
        return queryPrefixes==null || queryPrefixes.isEmpty()?Collections.singleton(""):queryPrefixes;
    }
    public String queryPrefix() {
        return queryPrefixes!=null && queryPrefixes.size()==1?queryPrefixes.iterator().next():"";
    }

    public interface IndexedSink extends java.util.function.Consumer<MapperSymbol> {}

    private transient java.util.function.BiPredicate<String,String> resultCheck,primitiveCheck;

    // JPA class names and MyBatis aliases have distinct primitive conventions.
    static boolean primitiveResult(String type) {
        return "int".equals(type) || "long".equals(type) || "short".equals(type) || "byte".equals(type) ||
                "boolean".equals(type) || "float".equals(type) || "double".equals(type);
    }

    static boolean addResult(java.util.Map<String,String> fields,String label,String type) {
        if (label==null || label.trim().isEmpty() || type==null ||
                !type.isEmpty() && MapperXml.resultGetter(type)==null) return false;
        String previous=fields.get(label);
        if (previous==null && fields.size()>=4096) return false;
        // Label-only consumers never erase the getter or NULL requirement of
        // another receiver of the same column, regardless of declaration order.
        if (previous==null || previous.isEmpty()) fields.put(label,type);
        else if (!type.isEmpty()) {
            String getter=MapperXml.resultGetter(previous);
            if (getter==null || !getter.equals(MapperXml.resultGetter(type))) return false;
            if (primitiveResult(type)) fields.put(label,type);
        }
        return true;
    }
    static final class ResultFields {
        final Map<String,String> columns=new LinkedHashMap<>();
        final List<ResultConstructor> constructors=new ArrayList<>();
        final Map<String,Map<String,String>> entities=new LinkedHashMap<>();
        private int assignments;
        boolean entity(String owner,String property,String label) {
            return ++assignments<=4096 && owner!=null && !owner.trim().isEmpty() &&
                    property!=null && !property.trim().isEmpty() && addResult(columns,label,"") &&
                    entities.computeIfAbsent(owner,key->new LinkedHashMap<>()).putIfAbsent(property,label)==null;
        }
    }

    static final class ResultConstructor {
        final String target;
        final List<String> labels,types;
        ResultConstructor(String target,List<String> labels,List<String> types) {
            this.target=target;
            this.labels=labels;
            this.types=types;
        }
        String key() { return dtoKey(target,labels.size()); }
        private static String receiver(String token) {
            // Nominal signatures retain their fully qualified Java name.
            // Never interpret an unqualified DTO as a framework type alias.
            if (token.startsWith("@")) {
                String type=token.substring(1);
                return type.indexOf('.')>0 && MapperXml.scalarGetter(type)!=null?type:"";
            }
            switch (token) {
                case "BYTE_ARRAY": return "byte[]";
                case "LOCAL_DATE": return "java.time.LocalDate";
                case "LOCAL_TIME": return "java.time.LocalTime";
                case "LOCAL_DATE_TIME": return "java.time.LocalDateTime";
                default: return token;
            }
        }
        boolean resolve(List<MapperSymbol> declarations,Map<String,String> fields) {
            if (declarations==null || declarations.isEmpty() || declarations.size()>32) return false;
            String[] selected=null;
            for (MapperSymbol declaration:declarations) {
                if (declaration.arity<0) return false;
                if (declaration.arity!=labels.size()) continue;
                if (declaration.javaSignature==null || declaration.javaSignature.isEmpty()) return false;
                String[] parameters=declaration.javaSignature.split(",",-1);
                if (parameters.length!=labels.size()) return false;
                boolean matches=true;
                for (int i=0;i<parameters.length;i++) {
                    parameters[i]=receiver(parameters[i]);
                    String getter=MapperXml.resultGetter(parameters[i]);
                    if (getter==null) return false;
                    if (!types.get(i).isEmpty() && !getter.equals(MapperXml.resultGetter(types.get(i)))) matches=false;
                }
                if (!matches) continue;
                if (selected!=null) return false;
                selected=parameters;
            }
            if (selected==null) return false;
            for (int i=0;i<labels.size();i++)
                if (!addResult(fields,labels.get(i),selected[i])) return false;
            return true;
        }
    }

    private transient ResultFields resultFields;
    // Shared by overloads. Retain only scalar names, never the Java AST.
    static final class EntityReceivers {
        static final EntityReceivers NONE=new EntityReceivers(Collections.emptyMap(),Collections.emptyMap(),false);
        final Map<String,String> fields,properties;
        final boolean defaultProperties;
        EntityReceivers(Map<String,String> fields,Map<String,String> properties,boolean defaultProperties) {
            this.fields=fields;
            this.properties=properties;
            this.defaultProperties=defaultProperties;
        }
        Map<String,String> select(String access) {
            switch (access) {
                case "": return defaultProperties?properties:fields;
                case "PROPERTY": return properties;
                case "FIELD": return fields;
                default: return Collections.emptyMap();
            }
        }
    }
    transient EntityReceivers entityFields=EntityReceivers.NONE;
    // Dispatch evidence only. Inherited members are not constructor value evidence.
    transient List<String> directBases=Collections.emptyList();
    public List<String> directBases() { return directBases; }

    // Compare a known writable Java receiver, not a value previously stored
    // there. Missing receiver evidence must never supply an input contract.
    public boolean outputMismatch(String field,JDBCType jdbc,SqlPlan generated) {
        String type=entityFields.properties.getOrDefault(field,entityFields.fields.get(field));
        if (type==null) return false;
        String getter=MapperXml.scalarGetter(type);
        if (generated!=null) return !generated.verifiesKeyRead(null,getter);
        if (jdbc==null) return false;
        String expected=MapperBindings.jdbcReceiver(jdbc.name(),false);
        return expected!=null && !Objects.equals(getter,MapperXml.scalarGetter(expected));
    }
    // Empty key is the class default. Individual attributes may override it.
    transient Map<String,String> access=Collections.emptyMap();
    public Map<String,String> entityAccess() { return access; }

    public int resultColumnCount() {
        return resultFields==null?0:resultFields.columns.size();
    }

    public int resultComparisonCost() {
        return resultFields==null?0:Math.max(resultFields.assignments,resultColumnCount());
    }

    public void mergeReceiverAccess(Map<String,Map<String,String>> selected,Map<String,Map<String,String>> declared) {
        if (resultFields==null) return;
        resultFields.entities.forEach((type,assignments)->{
            Map<String,String> target=selected.computeIfAbsent(type,key->new HashMap<>());
            Map<String,String> policy=declared.getOrDefault(type,Collections.emptyMap());
            String fallback=policy.getOrDefault("","");
            for (String property:assignments.keySet())
                target.merge(property,policy.getOrDefault(property,fallback),(a,b)->a.equals(b)?a:"UNRESOLVED");
        });
    }

    public Set<String> entityTargets() {
        return resultFields==null?Collections.emptySet():Collections.unmodifiableSet(resultFields.entities.keySet());
    }

    static MapperSymbol resultMap(String name,int at,String location,ResultFields fields) {
        MapperSymbol symbol=jpa(Kind.JPA_RESULT_MAP,name,"result-map@"+at,at,null,location);
        symbol.resultFields=fields;
        return symbol;
    }

    static MapperSymbol resultUse(String name,String owner,int at,String location,SqlPlan result) {
        MapperSymbol symbol=jpa(Kind.JPA_RESULT_USE,name,owner,at,null,location);
        symbol.resultCheck=result.resultCheck();
        symbol.primitiveCheck=result.resultCheck(false);
        return symbol;
    }

    // An inline mapping is scoped to this declaration. It never participates
    // in persistence-unit lookup by result-set mapping name.
    static boolean inlineResult(String name,String owner,int at,String location,SqlPlan result,
                                ResultFields fields,java.util.function.Consumer<MapperSymbol> symbols) {
        if (fields==null || name==null || name.isEmpty()) return false;
        MapperSymbol use=resultUse(name,owner,at,location,result);
        use.resultFields=fields;
        if (!use.acceptsResult(use,symbols instanceof IndexedSink)) return false;
        symbols.accept(use);
        return true;
    }

    public boolean inlineResult() {
        return kind==Kind.JPA_RESULT_USE && resultFields!=null;
    }

    public void resultTargets(java.util.function.BiConsumer<String,String> visitor) {
        if (resultFields!=null)
            for (ResultConstructor constructor:resultFields.constructors)
                visitor.accept(constructor.target,constructor.key());
    }

    public boolean acceptsResult(MapperSymbol declaration) {
        return acceptsResult(declaration,false);
    }

    // Only an indexed session can complete a missing mapping or an external
    // constructor. A local label check alone cannot certify its arguments.
    boolean acceptsResult(MapperSymbol declaration,boolean indexed) {
        if (declaration==null) return indexed;
        ResultFields fields=declaration.resultFields;
        return fields!=null && (indexed || fields.constructors.isEmpty() && fields.entities.isEmpty()) && acceptsColumns(fields.columns);
    }

    // Resolve overloaded receivers once per declaration in the current index.
    // A fresh use must still prove its own SQL labels, types and nullability.
    public Map<String,String> resultColumns(Map<String,List<MapperSymbol>> declarations,
                                            Map<String,MapperSymbol> entities) {
        return resultColumns(declarations,entities,Collections.emptyMap());
    }

    public Map<String,String> resultColumns(Map<String,List<MapperSymbol>> declarations,
            Map<String,MapperSymbol> entities,Map<String,Map<String,String>> access) {
        if (resultFields==null || resultFields.columns.isEmpty()) return Collections.emptyMap();
        Map<String,String> fields=resultFields.columns;
        if (!resultFields.constructors.isEmpty() || !resultFields.entities.isEmpty()) {
            fields=new LinkedHashMap<>(fields);
            for (Map.Entry<String,Map<String,String>> entity:resultFields.entities.entrySet()) {
                MapperSymbol owner=entities.get(entity.getKey());
                if (owner==null) return Collections.emptyMap();
                Map<String,String> modes=access.getOrDefault(entity.getKey(),Collections.emptyMap());
                for (Map.Entry<String,String> assignment:entity.getValue().entrySet()) {
                    String property=assignment.getKey();
                    String mode=modes.getOrDefault(property,modes.getOrDefault("",""));
                    String receiver=owner.entityFields.select(mode).get(property);
                    if (receiver==null || !addResult(fields,assignment.getValue(),receiver)) return Collections.emptyMap();
                }
            }
            for (ResultConstructor target:resultFields.constructors)
                if (!target.resolve(declarations.get(target.key()),fields)) return Collections.emptyMap();
        }
        return Collections.unmodifiableMap(fields);
    }

    public boolean acceptsColumns(Map<String,String> fields) {
        if (resultCheck==null || primitiveCheck==null || fields==null || fields.isEmpty()) return false;
        for (Map.Entry<String,String> field:fields.entrySet()) {
            String type=field.getValue();
            String getter=MapperXml.resultGetter(type);
            if (field.getKey()==null || type==null || !type.isEmpty() && getter==null) return false;
            if (!(primitiveResult(type)?primitiveCheck:resultCheck).test(field.getKey(),getter))
                return false;
        }
        return true;
    }

    public boolean jpaReference() {
        return kind==Kind.JPA_UNIT || kind==Kind.JPA_ENTITY || kind==Kind.JPA_MAPPING ||
                kind==Kind.JPA_MANAGED_TYPE || kind==Kind.JPA_ORM_DOCUMENT || kind==Kind.JPA_QUERY || kind==Kind.JPA_CALL ||
                kind==Kind.JPA_RESULT_MAP || kind==Kind.JPA_RESULT_USE;
    }

    static MapperSymbol dtoType(String type,int offset,String signature,int arity,List<DtoProperty> properties) {
        return dtoType(type,offset,signature,arity,properties,Kind.DTO_TYPE);
    }

    static MapperSymbol recordType(String type,int offset,String signature,int arity,List<DtoProperty> properties) {
        return dtoType(type,offset,signature,arity,properties,Kind.RECORD_TYPE);
    }

    private static MapperSymbol dtoType(String type,int offset,String signature,int arity,List<DtoProperty> properties,Kind kind) {
        return new MapperSymbol(kind,kind==Kind.RECORD_TYPE?"mybatis":"java",type,"",offset,"","",YearBasis.UNKNOWN,ValueType.UNKNOWN,-1,null,-1,arity,
                Collections.unmodifiableList(new ArrayList<>(properties)),null,null,null,signature);
    }

    static MapperSymbol callInput(String framework,String owner,int offset,String key,String flow,Input value) {
        return new MapperSymbol(Kind.CALL_INPUT,framework,"",owner,offset,key,flow,value.year,value.type,
                -1,null,-1,-1,Collections.emptyList(),null,null,value.capacity);
    }

    static MapperSymbol dtoArgument(String framework,String type,String owner,int offset,int ordinal,String signature,int arity,Input producer) {
        return new MapperSymbol(Kind.DTO_ARGUMENT,framework,type,owner,offset,"",producer.description,producer.year,
                producer.type,-1,null,ordinal,arity,Collections.emptyList(),null,null,producer.capacity,signature);
    }

    // Internal producer key outside the property-path grammar. Never emitted
    // as SQL, an XML parameter name, or a report field.
    public static final String SINGLE_SCALAR="@scalar";
    public static final int NESTED_DEPTH=8;

    static MapperSymbol nestedArgument(String framework,String type,String owner,int ordinal,String signature,int arity,MapperSymbol child) {
        return new MapperSymbol(Kind.DTO_ARGUMENT,framework,type,owner,child.offset,"","",YearBasis.UNKNOWN,
                ValueType.UNKNOWN,-1,null,ordinal,arity,Collections.emptyList(),null,null,null,signature,child);
    }

    static MapperSymbol dtoSetter(String framework,String type,String owner,int offset,String setter,Input producer) {
        return new MapperSymbol(Kind.DTO_ARGUMENT,framework,type,owner,offset,setter,producer.description,producer.year,
                producer.type,-1,null,-1,0,Collections.emptyList(),null,null,producer.capacity);
    }

    static MapperSymbol mapperParent(String child,String parent,int offset) {
        return new MapperSymbol(Kind.MAPPER_PARENT,"mybatis",child,parent,offset);
    }

    public boolean exactSignature(MapperSymbol method) {
        return arity==method.arity && (arity==0 || !javaSignature.isEmpty() && javaSignature.equals(method.javaSignature));
    }

    public MapperSymbol onMapper(String type) {
        int split=name.lastIndexOf('.');
        if (split<0 || kind!=Kind.MAPPER_INVOCATION && kind!=Kind.MAPPER_ARGUMENT) return this;
        return new MapperSymbol(kind,framework,type+name.substring(split),owner,offset,parameter,flow,year,
                valueType,-1,null,ordinal,arity,properties,null,null,capacity,javaSignature,nestedInput);
    }

    static MapperSymbol mapperMethod(String name,int offset,String signature,int arity,List<DtoProperty> properties) {
        return new MapperSymbol(Kind.MAPPER_METHOD,"mybatis",name,"",offset,"","",YearBasis.UNKNOWN,ValueType.UNKNOWN,-1,null,-1,arity,
                Collections.unmodifiableList(new ArrayList<>(properties)),null,null,null,signature);
    }

    static MapperSymbol mapperHelper(String name,int offset,String signature,int arity) {
        return new MapperSymbol(Kind.MAPPER_HELPER,"mybatis",name,"",offset,"","",YearBasis.UNKNOWN,ValueType.UNKNOWN,-1,null,-1,
                arity,Collections.emptyList(),null,null,null,signature);
    }

    static MapperSymbol mapperInvocation(String name,String owner,int offset,String signature,int arity) {
        return new MapperSymbol(Kind.MAPPER_INVOCATION,"mybatis",name,owner,offset,"","",YearBasis.UNKNOWN,ValueType.UNKNOWN,-1,null,-1,
                arity,Collections.emptyList(),null,null,null,signature);
    }

    static MapperSymbol mapperArgument(String name,String owner,int offset,int ordinal,String signature,int arity,Input producer) {
        return new MapperSymbol(Kind.MAPPER_ARGUMENT,"mybatis",name,owner,offset,"",producer.description,producer.year,
                producer.type,-1,null,ordinal,arity,Collections.emptyList(),null,null,producer.capacity,signature);
    }

    static MapperSymbol mapperDtoArgument(String name,String owner,int ordinal,String signature,int arity,MapperSymbol child) {
        return new MapperSymbol(Kind.MAPPER_ARGUMENT,"mybatis",name,owner,child.offset,"","",YearBasis.UNKNOWN,
                ValueType.UNKNOWN,-1,null,ordinal,arity,Collections.emptyList(),null,null,null,signature,child);
    }

    public boolean dtoDeclaration() { return kind==Kind.DTO_TYPE || kind==Kind.RECORD_TYPE; }
    public boolean inputDeclaration() { return dtoDeclaration() || kind==Kind.MAPPER_METHOD || kind==Kind.MAPPER_HELPER; }
    public boolean internalInput() {
        return inputDeclaration() || kind==Kind.MAPPER_PARENT || kind==Kind.DTO_ARGUMENT || kind==Kind.MAPPER_ARGUMENT || kind==Kind.READ_ONLY_MAP;
    }
    private static String dtoKey(String type,int arity) { return "dto/"+type+"/"+arity; }
    public String inputKey() {
        return dtoDeclaration() || kind==Kind.DTO_ARGUMENT?dtoKey(name,arity):"mybatis/method/"+name+"/"+arity;
    }
    public String declaringType() {
        int end=name.lastIndexOf('.');
        return dtoDeclaration() || kind==Kind.DTO_ARGUMENT || end<0?name:name.substring(0,end);
    }

    public MapperSymbol resolveInvocation(MapperSymbol method) { return resolveInvocation(method,name); }

    public MapperSymbol resolveInvocation(MapperSymbol method,String statement) {
        return kind==Kind.MAPPER_INVOCATION && matches(method,Kind.MAPPER_METHOD)?
                new MapperSymbol(Kind.CALL,framework,statement,owner,offset):null;
    }

    public boolean singleScalar() {
        return kind==Kind.MAPPER_METHOD && properties.size()==1 && SINGLE_SCALAR.equals(properties.get(0).name);
    }

    public boolean invokesJavaHelper(MapperSymbol method) { return kind==Kind.MAPPER_INVOCATION && matches(method,Kind.MAPPER_HELPER); }

    // Constructor and mapper slots are positional. JavaBean setters all
    // use ordinal -1 and need the exact method name. Preserve every alias
    // and the declaration order within each slot.
    private transient volatile PropertyIndex propertyIndex;
    private static final class PropertyIndex {
        final Map<Integer,List<DtoProperty>> arguments=new HashMap<>();
        final Map<String,List<DtoProperty>> setters=new HashMap<>();
        final Map<String,String> aliases;

        PropertyIndex(List<DtoProperty> properties,boolean mapper) {
            for (DtoProperty property:properties) {
                if (property.ordinal<0)
                    setters.computeIfAbsent(property.setter,k->new ArrayList<>()).add(property);
                else arguments.computeIfAbsent(property.ordinal,k->new ArrayList<>()).add(property);
            }
            aliases=mapper?buildAliases(properties):Collections.emptyMap();
        }
    }

    private PropertyIndex index() {
        PropertyIndex found=propertyIndex;
        if (found==null) propertyIndex=found=new PropertyIndex(properties,kind==Kind.MAPPER_METHOD);
        return found;
    }

    private List<DtoProperty> slot(int position,String setter) {
        if (properties.size()<=8) return properties;
        return position<0?index().setters.getOrDefault(setter,Collections.emptyList()):
                index().arguments.getOrDefault(position,Collections.emptyList());
    }

    /** Names of the same DTO parameter share nested write destinations, not map slots. */
    public Map<String,String> outputAliases() {
        if (kind!=Kind.MAPPER_METHOD || properties.isEmpty()) return Collections.emptyMap();
        return index().aliases;
    }

    private static Map<String,String> buildAliases(List<DtoProperty> properties) {
        Map<Integer,String> primary=new HashMap<>();
        Map<String,String> aliases=new HashMap<>();
        for (DtoProperty property:properties) {
            if (property.dtoClass.isEmpty() || property.name.isEmpty()) continue;
            String first=primary.putIfAbsent(property.ordinal,property.name);
            if (first!=null) aliases.put(property.name,first);
        }
        return Collections.unmodifiableMap(aliases);
    }

    public void nestedTypes(java.util.function.BiConsumer<String,String> sink) {
        if (kind!=Kind.MAPPER_METHOD && !dtoDeclaration()) return;
        for (DtoProperty property:properties)
            if (!property.dtoClass.isEmpty()) sink.accept(property.name,property.dtoClass);
    }

    public Set<String> declaredRecordRoots(Set<String> records) {
        if (kind!=Kind.MAPPER_METHOD || records.isEmpty()) return Collections.emptySet();
        Set<String> roots=new HashSet<>();
        for (DtoProperty property:properties)
            if (!property.dtoClass.isEmpty() && records.contains(property.dtoClass)) roots.add(property.name);
        return roots;
    }

    public Set<String> recordRoots(MapperSymbol method,MapperSymbol dto) {
        if (dto.kind!=Kind.RECORD_TYPE) return Collections.emptySet();
        if (kind==Kind.DTO_ARGUMENT) return Collections.singleton("");
        Set<String> roots=new HashSet<>();
        nest(method,Collections.emptyList(),Collections.singleton(""),roots);
        return roots;
    }

    public List<MapperSymbol> resolveNestedInputs(MapperSymbol method,MapperSymbol dto) {
        if (nestedInput==null) return Collections.emptyList();
        return nest(method,nestedInput.resolveInputs(dto),Collections.emptySet(),new HashSet<>());
    }

    public List<MapperSymbol> nest(MapperSymbol declaration,List<MapperSymbol> values,
                                    Set<String> childRecords,Set<String> records) {
        boolean dto=kind==Kind.DTO_ARGUMENT;
        if (nestedInput==null || nestedInput.name.isEmpty() ||
                !matches(declaration,dto?Kind.DTO_TYPE:Kind.MAPPER_METHOD) ||
                dto && !"java".equals(declaration.framework) && !framework.equals(declaration.framework))
            return Collections.emptyList();
        // Multiple JavaBean getters for one constructor edge cannot establish
        // a unique property path. Mapper aliases are explicit and bounded.
        List<DtoProperty> candidates=declaration.slot(ordinal,parameter);
        if (dto) {
            boolean found=false;
            for (DtoProperty root:candidates) if (root.ordinal==ordinal) {
                if (found) return Collections.emptyList();
                found=true;
            }
        }
        List<MapperSymbol> inputs=new ArrayList<>();
        for (DtoProperty root:candidates) {
            if (root.ordinal!=ordinal || !nestedInput.name.equals(root.dtoClass)) continue;
            for (String nested:childRecords) {
                String record=joinPath(root.name,nested);
                if (record.isEmpty() || MapperBindings.property(record)) records.add(record);
            }
            for (MapperSymbol value:values) {
                String path=joinPath(root.name,value.parameter);
                if (MapperBindings.property(path)) inputs.add(new MapperSymbol(Kind.CALL_INPUT,framework,"",owner,offset,path,
                        value.flow+(dto?" → DTO_CONSTRUCTOR → GETTER":" → MYBATIS_PARAM"),value.year,value.valueType,-1,null,-1,-1,
                        Collections.emptyList(),null,null,value.capacity));
            }
        }
        return inputs;
    }

    private static String joinPath(String root,String child) {
        return root.isEmpty()?child:child.isEmpty()?root:root+"."+child;
    }

    public List<MapperSymbol> resolveInputs(MapperSymbol declaration) {
        boolean dto=kind==Kind.DTO_ARGUMENT;
        if (!(dto && matches(declaration,Kind.DTO_TYPE) || kind==Kind.MAPPER_ARGUMENT && matches(declaration,Kind.MAPPER_METHOD)))
            return Collections.emptyList();
        if (dto && !"java".equals(declaration.framework) && !framework.equals(declaration.framework))
            return Collections.emptyList();
        List<MapperSymbol> inputs=new ArrayList<>();
        for (DtoProperty property:declaration.slot(ordinal,parameter)) if (property.dtoClass.isEmpty() && property.name.indexOf('.')<0 && property.ordinal==ordinal &&
                property.setter.equals(parameter) && (dto || property.type!=ValueType.UNKNOWN) &&
                (!property.requiresProducerType || valueType==property.type || valueType==ValueType.JAVA_NULL)) {
            ValueType actual=valueType==ValueType.JAVA_NULL || property.type==ValueType.UNKNOWN?valueType:property.type;
            BindContract bound=capacity;
            StringBuilder transform=new StringBuilder();
            YearBasis outputYear=year;
            // A guarded write does not protect a subsequent unguarded getter.
            boolean proven=true;
            for (int phase=0;phase<2 && proven;phase++) {
                Transfer transfer=phase==0?property.transfer:property.reader;
                if (phase==1 && dto) transform.append(arity==0?" → DTO_SETTER → GETTER":" → DTO_CONSTRUCTOR → GETTER");
                if (transfer==Transfer.COPY) continue;
                boolean guarded=transfer.guarded;
                // Test the incoming reference before transforming the live arm.
                // A literal supplied for null never passes through the other arm.
                boolean missing=actual==ValueType.JAVA_NULL || bound!=null && bound.onlyNull();
                if (guarded && missing) {
                    if (transfer.fallback!=null) {
                        bound=transfer.fallback;
                        actual=ValueType.STRING;
                        outputYear=YearBasis.UNKNOWN;
                        transform.append(" → NULL_DEFAULT");
                    } else transform.append(" → NULL_PRESERVED");
                    continue;
                }
                if (actual==ValueType.JAVA_NULL && property.type==ValueType.STRING) {
                    actual=ValueType.STRING;
                    bound=actual.typedNull();
                }
                if (actual!=ValueType.STRING) { proven=false; break; }
                boolean substitute=transfer.fallback!=null && bound!=null && bound.allowsNull();
                if (transfer.fallback!=null && bound==null) { proven=false; break; }
                if (substitute) {
                    bound=bound.guardedReference(false);
                    if (bound==null) { proven=false; break; }
                }
                for (Transfer.Step step:transfer.steps) {
                    if (bound!=null) {
                        bound=step.apply(bound,guarded && !substitute);
                        if (bound==null) { proven=false; break; }
                    } else if (!guarded || !step.operation.equals("TRIM")) { proven=false; break; }
                    if (!step.operation.equals("TRIM")) outputYear=YearBasis.UNKNOWN;
                    transform.append(guarded?" → NULL_SAFE_":" → ").append(step.operation);
                }
                if (proven && substitute) {
                    bound=bound.combinedCapacity(transfer.fallback);
                    if (bound==null) { proven=false; break; }
                    outputYear=YearBasis.UNKNOWN;
                    transform.append(" → NULL_DEFAULT");
                }
            }
            if (!proven) continue;
            if (property.primitive!=null) {
                if (actual==ValueType.JAVA_NULL) continue;
                if (bound!=null) bound=bound.primitiveCapacity(property.primitive);
            } else if (actual==ValueType.JAVA_NULL && !property.requiresProducerType && property.type.jdbc!=null) {
                // A literal null passed through a resolved getter or mapper
                // parameter has a declared type. An untyped map entry does not.
                actual=property.type;
                bound=actual.typedNull();
                transform.append(" → DECLARED_NULL");
            } else if (bound!=null && ValueType.setter(bound.jdbc)!=actual) bound=null;
            inputs.add(new MapperSymbol(Kind.CALL_INPUT,framework,"",owner,offset,property.name,
                    flow+transform+(dto?"":" → MYBATIS_PARAM"),outputYear,actual,
                    -1,null,-1,-1,Collections.emptyList(),null,null,bound));
        }
        return inputs;
    }

    private boolean matches(MapperSymbol declared,Kind expected) {
        return declared!=null && (expected==Kind.DTO_TYPE?declared.dtoDeclaration():declared.kind==expected) &&
                arity==declared.arity && name.equals(declared.name);
    }
    MapperSymbol inDeclaration(int start,String databaseId) {
        return new MapperSymbol(kind,framework,name,owner,offset,parameter,flow,year,valueType,start,databaseId);
    }
    public boolean declaration() { return kind==Kind.STATEMENT || kind==Kind.FRAGMENT; }
    public boolean input() { return kind==Kind.CALL_INPUT || kind==Kind.BIND_USE; }
    public String lookupKey() {
        boolean fragment=kind==Kind.INCLUDE || kind==Kind.FRAGMENT;
        return fragment?framework+"/fragment/"+name:statementKey(framework,name);
    }
    public static String statementKey(String framework,String name) { return framework+"/statement/"+name; }
}
