package io.utililabs.jsm.extract;

import java.sql.JDBCType;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.xml.stream.*;
import io.utililabs.jsm.source.*;
import io.utililabs.jsm.sql.*;

/** Mapper structure, reference edges and text locations. Conditions are retained unevaluated. */
public final class MapperXml {
    private static final Set<String> UNITS = new HashSet<>(Arrays.asList("select","insert","update","delete","statement","procedure","sql"));
    private static final Set<String> MAPPERS = new HashSet<>(Arrays.asList("mapper", "sqlMap"));
    private static final Set<String> MYBATIS_STATEMENTS=new HashSet<>(Arrays.asList("select","insert","update","delete"));
    private static final Set<String> ORM_NAMESPACES=new HashSet<>(Arrays.asList(
            "http://java.sun.com/xml/ns/persistence/orm","http://xmlns.jcp.org/xml/ns/persistence/orm",
            "https://jakarta.ee/xml/ns/persistence/orm"));
    private static final Set<String> PERSISTENCE_NAMESPACES=new HashSet<>(Arrays.asList(
            "http://java.sun.com/xml/ns/persistence","http://xmlns.jcp.org/xml/ns/persistence",
            "https://jakarta.ee/xml/ns/persistence"));
    private static final Set<String> DIALECT_PROPERTIES=new HashSet<>(Arrays.asList(
            "hibernate.dialect","eclipselink.target-database","jakarta.persistence.database-product-name",
            "javax.persistence.database-product-name"));
    private final transient String source;
    private final boolean xml11;
    private final transient List<Node> elements = new ArrayList<>();
    private final transient List<Node> queries = new ArrayList<>();
    private boolean mapper;
    private Span doctype;
    private static final Pattern MYBATIS_DOCTYPE=Pattern.compile(
            "<!DOCTYPE\\s+(mapper|configuration)\\s+PUBLIC\\s+(['\"])([^'\"]+)\\2\\s+(['\"])([^'\"]+)\\4\\s*>");

    static final class Node {
        final String name;
        final String namespace,localName;
        final Map<String,String> attributes;
        private final Map<String,String> attributeNames;

        String sourceName(String key) {
            return attributeNames.getOrDefault(key,key);
        }
        final int start;
        final List<Node> children = new ArrayList<>();
        final List<XmlText> texts = new ArrayList<>();
        final List<Object> content = new ArrayList<>();
        final Node parent;
        int end;

        Node(String name, int start, XMLStreamReader reader,Node parent) {
            this.name = name;
            namespace=Objects.toString(reader.getNamespaceURI(),"");
            localName=reader.getLocalName();
            this.start = start;
            this.parent=parent;
            attributes = new TreeMap<>();
            Map<String,String> names=null;
            for (int i = 0; i < reader.getAttributeCount(); i++) {
                javax.xml.namespace.QName key=reader.getAttributeName(i);
                attributes.put(key.toString(),reader.getAttributeValue(i));
                if (!key.getPrefix().isEmpty()) {
                    if (names==null) names=new HashMap<>();
                    names.put(key.toString(),key.getPrefix()+":"+key.getLocalPart());
                }
            }
            attributeNames=names==null?Collections.emptyMap():names;
        }
        boolean legacy() {
            Node root=this;
            while (root.parent!=null) root=root.parent;
            return root.name.equals("sqlMap");
        }
    }

    /** Completed declarations can explain impact but never supply bindings or
     * fragments when the enclosing document did not pass XML validation. */
    static final class Incomplete extends XMLStreamException {
        private static final long serialVersionUID=1L;
        final transient List<UnitPlan> findings;
        Incomplete(List<UnitPlan> findings) {
            super("XML_STRUCTURE_OR_POLICY");
            this.findings=Collections.unmodifiableList(findings);
        }
    }

    public static String policyCode(XMLStreamException failure) {
        String code=failure==null?null:failure.getMessage();
        if ("XML_PLATFORM_FACTORY_REQUIRED".equals(code) || "XML_PLATFORM_POLICY_REQUIRED".equals(code))
            return code;
        if (failure instanceof Incomplete) {
            List<UnitPlan> findings=((Incomplete)failure).findings;
            if (!findings.isEmpty()) return findings.get(findings.size()-1).diagnostic;
        }
        return "XML_STRUCTURE_OR_POLICY";
    }

    static int policyOffset(XMLStreamException failure) {
        if (failure instanceof Incomplete) {
            List<UnitPlan> findings=((Incomplete)failure).findings;
            if (!findings.isEmpty()) return findings.get(findings.size()-1).offset;
        }
        return 0;
    }

    private int lexicalPosition;
    private Incomplete incomplete(String codeAtBoundary) {
        List<UnitPlan> found=new ArrayList<>();
        String owner="";
        for (Node node:queries) {
            String id=node.attributes.getOrDefault("id","");
            if (node.end<=node.start) {
                if (node.start<=lexicalPosition) owner=id;
                continue;
            }
            int count=node.name.equals("sql")?0:1;
            String code=id.trim().isEmpty()?"MAPPER_ID_CONFLICT":"MAPPER_INCOMPLETE_DOCUMENT";
            found.add(new UnitPlan(id,node.start,code,Collections.emptyList(),"","",count));
        }
        found.add(new UnitPlan(owner,lexicalPosition,codeAtBoundary,Collections.emptyList(),"","",-1));
        return new Incomplete(found);
    }

    private final transient Command annotationCommand;

    private final int xmlDepth;

    public MapperXml(String source) throws XMLStreamException {
        this(source,null,128,true);
    }

    MapperXml(String source,int maxDepth) throws XMLStreamException {
        this(source,null,maxDepth);
    }

    private MapperXml(String source,Command command,int maxDepth) throws XMLStreamException {
        this(source,command,maxDepth,false);
    }

    private MapperXml(String source,Command command,int maxDepth,boolean direct) throws XMLStreamException {
        this.annotationCommand=command;
        this.xmlDepth=Math.min(128,maxDepth);
        if (source==null) throw new XMLStreamException("MAPPER_SOURCE_REQUIRED");
        this.source = source;
        XMLInputFactory factory = XmlFactories.input();
        // The lexical scan rejects internal subsets before the parser reaches their declaration.
        XMLStreamReader reader = factory.createXMLStreamReader(SqlEngine.analysisReader(source));
        try {
            xml11="1.1".equals(reader.getVersion());
            read(reader);
        } catch (XmlText.InvalidEntity invalid) {
            // Keep the public constructor's invalid-argument contract. Inside a
            // session retain closed declarations and the owner of the bad '&'.
            if (direct) throw invalid;
            lexicalPosition=invalid.offset;
            throw incomplete(invalid.getMessage());
        } catch (XMLStreamException invalid) {
            if (invalid instanceof Incomplete) throw invalid;
            throw incomplete("XML_STRUCTURE_OR_POLICY");
        } finally { reader.close(); }
    }

    private void read(XMLStreamReader reader) throws XMLStreamException {
        Deque<Node> stack = new ArrayDeque<>();
        // A short prefix can expand into a long URI on every attribute.
        // Charge repeated qualifiers before QName.toString or indexing.
        long qualifiers=4L*1024*1024;
        int attributes=200000,textParts=200000,mapperPrefix=0;
        int pos = 0;
        while (pos < source.length()) {
            lexicalPosition=pos;
            SqlEngine.checkAnalysisCancellation();
            if (source.charAt(pos) != '<') {
                int end = source.indexOf('<', pos);
                if (end < 0) end = source.length();
                if (!stack.isEmpty() && --textParts<0) throw incomplete("XML_CONTENT_LIMIT");
                text(stack,pos,end,false);
                pos = end;
            } else if (source.startsWith("<!--",pos)) {
                pos = after("-->",pos+4);
            } else if (source.startsWith("<?",pos)) {
                pos = after("?>",pos+2);
            } else if (source.startsWith("<![CDATA[",pos)) {
                int end = after("]]>",pos+9);
                if (!stack.isEmpty() && --textParts<0) throw incomplete("XML_CONTENT_LIMIT");
                text(stack,pos+9,end-3,true);
                pos = end;
            } else {
                int end = tagEnd(pos+1);
                if (source.startsWith("<!DOCTYPE",pos)) {
                    doctype=new Span(pos,end);
                    pos = end;
                    continue;
                }
                boolean closing = source.startsWith("</", pos);
                int nameStart = pos + (closing ? 2 : 1);
                int nameEnd = nameStart;
                while (nameEnd < end && !markupSpace(source.charAt(nameEnd)) && source.charAt(nameEnd) != '/' && source.charAt(nameEnd) != '>') nameEnd++;
                String name = source.substring(nameStart,nameEnd);
                event(reader,closing ? XMLStreamConstants.END_ELEMENT : XMLStreamConstants.START_ELEMENT,name);
                if (closing) {
                    if (stack.isEmpty() || !stack.peek().name.equals(name)) throw new XMLStreamException("XML_TAG_MISMATCH");
                    stack.pop().end=end;
                } else {
                    if (stack.size()>=xmlDepth) throw incomplete("XML_PARSE_DEPTH_LIMIT");
                    if (elements.size()>=100000) throw incomplete("XML_ELEMENT_LIMIT");
                    // StAX does not expand XInclude. A later container might, so
                    // never treat its fallback or href as ordinary SQL input.
                    if ("http://www.w3.org/2001/XInclude".equals(reader.getNamespaceURI()) &&
                            ("include".equals(reader.getLocalName()) || "fallback".equals(reader.getLocalName())))
                        throw incomplete("XML_XINCLUDE_DISABLED");
                    attributes-=reader.getAttributeCount()+reader.getNamespaceCount();
                    if (attributes<0) throw incomplete("XML_CONTENT_LIMIT");
                    for (int i=0;i<reader.getAttributeCount();i++) {
                        if ((i&255)==0) SqlEngine.checkAnalysisCancellation();
                        String uri=reader.getAttributeNamespace(i);
                        if (uri!=null && (qualifiers-=uri.length())<0) throw incomplete("XML_QUALIFIER_LIMIT");
                    }
                    if (mapperPrefix!=0 && (stack.size()==1 || name.equals("include")) &&
                            (qualifiers-=mapperPrefix)<0) throw incomplete("XML_QUALIFIER_LIMIT");
                    Node node = new Node(name,pos,reader,stack.peek());
                    elements.add(node);
                    if (stack.isEmpty()) {
                        mapper = MAPPERS.contains(name);
                        if (mapper) mapperPrefix=node.attributes.getOrDefault("namespace","").length();
                    } else {
                        stack.peek().children.add(node);
                        stack.peek().content.add(node);
                        if (stack.size() == 1 && mapper && UNITS.contains(name)) queries.add(node);
                    }
                    if (source.charAt(end-2) == '/') {
                        event(reader, XMLStreamConstants.END_ELEMENT, name);
                        node.end=end;
                    }
                    else stack.push(node);
                }
                pos = end;
            }
        }
        lexicalPosition=source.length();
        while (reader.hasNext()) reader.next();
        if (!stack.isEmpty()) throw new XMLStreamException("XML_TAG_MISMATCH");
    }

    private boolean markupSpace(char c) {
        return Character.isWhitespace(c) || xml11 && XmlText.extendedBreak(c);
    }

    XmlText attributeText(Span span) {
        return new XmlText(source,span.start,span.end,false,true,xml11);
    }

    private void text(Deque<Node> stack, int start, int end, boolean cdata) {
        if (!stack.isEmpty()) {
            XmlText text=new XmlText(source,start,end,cdata,false,xml11);
            stack.peek().texts.add(text);
            stack.peek().content.add(text);
        }
    }

    /** Candidate positions in a non-mapper XML document, excluding XML comments and declarations. */
    public List<UnitPlan> embedded() throws XMLStreamException {
        requireSource();
        return embedded(null);
    }

    List<UnitPlan> embedded(DialectProfile profile) throws XMLStreamException {
        List<UnitPlan> result=new ArrayList<>();
        EmbeddedQueries.Budget budget=new EmbeddedQueries.Budget();
        for (Node node:elements) {
            SqlEngine.checkAnalysisCancellation();
            if (!node.attributes.isEmpty()) {
                int end=tagEnd(node.start+1);
                for (int i=node.start+1;i<end;i++) {
                    char marker=source.charAt(i);
                    if (marker!='"' && marker!='\'') continue;
                    int close=source.indexOf(marker,i+1);
                    if (close<0 || close>=end) throw new XMLStreamException("XML_ATTRIBUTE_BOUNDARY");
                    if (!addCandidates(result,new XmlText(source,i+1,close,false,true,xml11),profile,budget)) return result;
                    i=close;
                }
            }
            for (int i=0;i<node.texts.size();) {
                int start=i++;
                while (i<node.texts.size() && node.texts.get(i-1).adjacent(node.texts.get(i))) i++;
                if (i==start+1) {
                    if (!addCandidates(result,node.texts.get(start),profile,budget)) return result;
                } else {
                    StructuredScalar scalar=new StructuredScalar(node.texts.subList(start,i),false,0);
                    StructuredScalar.Coordinates positions=scalar.new Coordinates(source);
                    if (!addCandidates(result,scalar.value,positions::position,profile,budget)) return result;
                }
            }
        }
        return result;
    }

    private boolean addCandidates(List<UnitPlan> result,XmlText text,DialectProfile profile,EmbeddedQueries.Budget budget) {
        return addCandidates(result,text.value,text::diagnosticOffset,profile,budget);
    }

    private boolean addCandidates(List<UnitPlan> result,String value,java.util.function.IntUnaryOperator positions,
                                  DialectProfile profile,EmbeddedQueries.Budget budget) {
        for (UnitPlan candidate:EmbeddedQueries.candidates(value,profile,true)) {
            int position=positions.applyAsInt(candidate.offset);
            if (!budget.add(result,candidate,"xml-expression@"+position,position,candidate.diagnostic)) return false;
        }
        return true;
    }

    private int after(String marker,int start) throws XMLStreamException {
        int end = source.indexOf(marker,start);
        if (end<0) {
            if (marker.equals("]]>")) throw incomplete("XML_UNCLOSED_CDATA");
            if (marker.equals("-->")) throw incomplete("XML_UNCLOSED_COMMENT");
            throw incomplete("XML_UNCLOSED_INSTRUCTION");
        }
        return end + marker.length();
    }

    private int tagEnd(int pos) throws XMLStreamException {
        char quote = 0;
        int opening=pos;
        for (; pos < source.length(); pos++) {
            if ((pos&4095)==0) SqlEngine.checkAnalysisCancellation();
            char c = source.charAt(pos);
            if (quote != 0) {
                if (quote == c) quote = 0;
            } else if (c == '\'' || c == '"') { quote=c; opening=pos; }
            else if (c == '[') throw incomplete("XML_INTERNAL_SUBSET_DISABLED");
            else if (c == '>') return pos + 1;
        }
        if (quote!=0) {
            lexicalPosition=opening;
            throw incomplete("XML_UNCLOSED_ATTRIBUTE");
        }
        throw incomplete("XML_UNCLOSED_TAG");
    }

    private static void event(XMLStreamReader reader, int type, String name) throws XMLStreamException {
        while (reader.hasNext()) {
            int next = reader.next();
            if (next != XMLStreamConstants.START_ELEMENT && next != XMLStreamConstants.END_ELEMENT) continue;
            String qualified = reader.getPrefix() == null || reader.getPrefix().isEmpty()
                    ? reader.getLocalName() : reader.getPrefix() + ":" + reader.getLocalName();
            if (next == type && name.equals(qualified)) return;
            break;
        }
        throw new XMLStreamException("XML_SOURCE_MAP_MISMATCH");
    }

    private void requireSource() {
        if (source==null || elements==null || queries==null) throw new IllegalArgumentException("MAPPER_SOURCE_REQUIRED");
    }

    public boolean isMapper() { requireSource(); return mapper; }

    List<Node> customNodes() throws XMLStreamException {
        if (mapper || isPersistenceConfiguration() || isOrmMapping() || isProviderConfiguration() || doctype!=null)
            throw new XMLStreamException("XML_FORMAT_CONFLICT");
        return Collections.unmodifiableList(elements);
    }

    public boolean isProviderConfiguration() {
        requireSource();
        if (elements.isEmpty() || !elements.get(0).name.equals("configuration")) return false;
        return elements.get(0).children.stream().anyMatch(node->node.name.equals("databaseIdProvider"));
    }

    public boolean isMyBatisDtdDocument() {
        requireSource();
        return doctype!=null && !elements.isEmpty() &&
                (elements.get(0).name.equals("mapper") || elements.get(0).name.equals("configuration"));
    }

    public UnitPlan httpsDtd() throws XMLStreamException {
        if (!isMyBatisDtdDocument()) return UnitPlan.declaration("doctype",0,"");
        Matcher declaration=MYBATIS_DOCTYPE.matcher(doctype.in(source));
        if (!declaration.matches() || !declaration.group(1).equals(elements.get(0).name))
            return UnitPlan.declaration("doctype",doctype.start,"MYBATIS_DTD_IDENTITY_REQUIRED");
        boolean mapperDocument=declaration.group(1).equals("mapper");
        String publicId=mapperDocument?"-//mybatis.org//DTD Mapper 3.0//EN":"-//mybatis.org//DTD Config 3.0//EN";
        String resource=mapperDocument?"mybatis-3-mapper.dtd":"mybatis-3-config.dtd";
        String oldUri=declaration.group(5),newUri="https://mybatis.org/dtd/"+resource;
        if (!declaration.group(3).equals(publicId) || !oldUri.equals(newUri) && !oldUri.equals("http://mybatis.org/dtd/"+resource))
            return UnitPlan.declaration("doctype",doctype.start,"MYBATIS_DTD_IDENTITY_REQUIRED");
        if (oldUri.equals(newUri)) return UnitPlan.declaration("doctype",doctype.start,"");
        int at=doctype.start+declaration.start(5);
        Span range=new Span(at,doctype.start+declaration.end(5));
        String candidate=source.substring(0,range.start)+newUri+source.substring(range.end);
        MapperXml parsed=new MapperXml(candidate,xmlDepth);
        if (parsed.doctype==null) return UnitPlan.declaration("doctype",doctype.start,"MYBATIS_DTD_CONTRACT_CHANGED");
        Matcher revised=MYBATIS_DOCTYPE.matcher(parsed.doctype.in(candidate));
        if (!revised.matches() || !revised.group(3).equals(publicId) || !revised.group(5).equals(newUri) ||
                elements.size()!=parsed.elements.size() || queries.size()!=parsed.queries.size())
            return UnitPlan.declaration("doctype",doctype.start,"MYBATIS_DTD_CONTRACT_CHANGED");
        return new UnitPlan("doctype",at,"",Collections.singletonList(new TextEdit(range,oldUri,newUri,Rule.MAPPER_DTD.id)),"","",0);
    }

    public static final class ProviderConfiguration {
        public final int offset;
        public final List<String> resources;
        private final Map<String,Integer> resourceOffsets;

        public int resourceOffset(String resource) {
            return resourceOffsets.getOrDefault(resource,offset);
        }
        public final String diagnostic;
        private final Map<String,String> products;
        private final int lastPropertyStart,lastPropertyEnd;

        private ProviderConfiguration(int offset,Map<String,Integer> resources,Map<String,String> products,String diagnostic,
                                      int lastPropertyStart,int lastPropertyEnd) {
            this.offset=offset;
            this.resources=Collections.unmodifiableList(new ArrayList<>(resources.keySet()));
            this.resourceOffsets=Collections.unmodifiableMap(new LinkedHashMap<>(resources));
            this.products=Collections.unmodifiableMap(new LinkedHashMap<>(products)); this.diagnostic=diagnostic;
            this.lastPropertyStart=lastPropertyStart; this.lastPropertyEnd=lastPropertyEnd;
        }

        /** Empty means JDBC reports no match; multiple different matching values remain unresolved. */
        public Set<String> effectiveIds(String product) {
            if (product==null || product.isEmpty()) return Collections.emptySet();
            if (products.isEmpty()) return Collections.singleton(product);
            Set<String> ids=new LinkedHashSet<>();
            products.forEach((fragment,id)->{ if (product.contains(fragment)) ids.add(id); });
            return Collections.unmodifiableSet(ids);
        }
    }

    public ProviderConfiguration providerConfiguration() {
        requireSource();
        Node root=elements.get(0),provider=null;
        Map<String,Integer> resources=new LinkedHashMap<>();
        String diagnostic="";
        for (Node child:root.children) {
            if (child.name.equals("databaseIdProvider")) {
                if (provider!=null) diagnostic="DATABASE_ID_PROVIDER_CONFLICT";
                else provider=child;
            } else if (child.name.equals("mappers")) for (Node mapper:child.children) {
                String path=mapper.attributes.get("resource");
                if (!mapper.name.equals("mapper") || mapper.attributes.size()!=1 || !classpathResource(path,true) ||
                        resources.putIfAbsent(path,mapper.start)!=null)
                    diagnostic="DATABASE_ID_RESOURCE_REQUIRED";
            }
        }
        if (provider==null) return new ProviderConfiguration(root.start,resources,Collections.emptyMap(),"DATABASE_ID_PROVIDER_REQUIRED",0,0);
        String type=provider.attributes.get("type");
        if (provider.attributes.size()!=1 || !Arrays.asList("DB_VENDOR","VENDOR","org.apache.ibatis.mapping.VendorDatabaseIdProvider").contains(type))
            diagnostic="DATABASE_ID_PROVIDER_IMPLEMENTATION_REQUIRED";
        Map<String,String> products=new LinkedHashMap<>();
        int propertyStart=0,propertyEnd=0;
        for (Node property:provider.children) {
            String product=property.attributes.get("name"),id=property.attributes.get("value");
            if (!property.name.equals("property") || property.attributes.size()!=2 || !property.children.isEmpty() ||
                    !safeDatabaseId(product) || !safeDatabaseId(id) || products.putIfAbsent(product,id)!=null)
                diagnostic="DATABASE_ID_PROVIDER_MAPPING_REQUIRED";
            propertyStart=property.start;
            propertyEnd=property.end;
        }
        if (resources.isEmpty() && diagnostic.isEmpty()) diagnostic="DATABASE_ID_RESOURCE_REQUIRED";
        return new ProviderConfiguration(provider.start,resources,products,diagnostic,propertyStart,propertyEnd);
    }

    public UnitPlan preserveProviderAlias(ProviderConfiguration configuration,String sourceProduct,String targetProduct) throws XMLStreamException {
        requireSource();
        Set<String> origin=configuration.effectiveIds(sourceProduct);
        if (!configuration.diagnostic.isEmpty() || origin.size()!=1 || !safeDatabaseId(targetProduct) ||
                configuration.lastPropertyEnd<=configuration.lastPropertyStart || !configuration.effectiveIds(targetProduct).isEmpty())
            return UnitPlan.declaration("databaseIdProvider",configuration.offset,"DATABASE_ID_PROVIDER_SELECTION_REQUIRED");
        int start=configuration.lastPropertyStart;
        int indent=start;
        while (indent>0 && (source.charAt(indent-1)==' ' || source.charAt(indent-1)=='\t')) indent--;
        if (indent>0 && source.charAt(indent-1)=='\n') {
            indent--;
            if (indent>0 && source.charAt(indent-1)=='\r') indent--;
        } else if (indent>0 && source.charAt(indent-1)=='\r') indent--;
        String alias=origin.iterator().next();
        String property=source.substring(indent,start)+"<property name=\""+targetProduct+"\" value=\""+alias+"\"/>";
        int at=configuration.lastPropertyEnd;
        MapperXml target=new MapperXml(source.substring(0,at)+property+source.substring(at),xmlDepth);
        ProviderConfiguration candidate=target.providerConfiguration();
        if (!candidate.diagnostic.isEmpty() || !candidate.resources.equals(configuration.resources) ||
                !candidate.effectiveIds(sourceProduct).equals(origin) || !candidate.effectiveIds(targetProduct).equals(origin))
            return UnitPlan.declaration("databaseIdProvider",configuration.offset,"DATABASE_ID_PROVIDER_CONTRACT_CHANGED");
        TextEdit change=new TextEdit(new Span(at,at),"",property,Rule.MAPPER_PROVIDER.id);
        return new UnitPlan("databaseIdProvider",at,"",Collections.singletonList(change),"","",0);
    }

    // Validate before Path resolution can collapse an empty component or a
    // trailing separator. Walk components iteratively even for deeply nested names.
    private static boolean classpathResource(String path,boolean mybatis) {
        if (path==null || path.isEmpty() || path.length()>1024) return false;
        int start=0;
        for (int i=0;i<=path.length();) {
            if (i==path.length() || path.charAt(i)=='/') {
                if (i==start) return false;
                String part=path.substring(start,i);
                if (part.trim().isEmpty() || part.equals(".") || part.equals("..")) return false;
                start=++i;
                continue;
            }
            int cp=path.codePointAt(i);
            if (cp=='\\' || cp==':' || Character.isISOControl(cp)) return false;
            if (mybatis && !Character.isLetterOrDigit(cp) && Character.getType(cp)!=Character.LETTER_NUMBER &&
                    Character.getType(cp)!=Character.OTHER_NUMBER && "_. -".indexOf(cp)<0) return false;
            i+=Character.charCount(cp);
        }
        return true;
    }

    public Set<String> statementIds() {
        requireSource();
        Set<String> ids=new LinkedHashSet<>();
        if (elements.isEmpty() || !elements.get(0).name.equals("mapper")) return ids;
        String namespace=elements.get(0).attributes.getOrDefault("namespace","");
        for (Node query:queries) {
            String id=query.attributes.get("id");
            if (id!=null && !id.isEmpty() && MYBATIS_STATEMENTS.contains(query.name)) ids.add(namespace.isEmpty()?id:namespace+"."+id);
        }
        return ids;
    }

    boolean isOrmMapping() {
        return !elements.isEmpty() && elements.get(0).localName.equals("entity-mappings") &&
                ORM_NAMESPACES.contains(elements.get(0).namespace);
    }

    boolean isPersistenceConfiguration() {
        return !elements.isEmpty() && elements.get(0).localName.equals("persistence") &&
                PERSISTENCE_NAMESPACES.contains(elements.get(0).namespace);
    }

    List<UnitPlan> persistenceDeclarations(java.util.function.Consumer<MapperSymbol> symbols) {
        List<UnitPlan> results=new ArrayList<>();
        Node root=elements.get(0);
        for (Node unit:root.children) if (unit.namespace.equals(root.namespace) && unit.localName.equals("persistence-unit")) {
            String name=unit.attributes.getOrDefault("name",""),id="persistence@"+unit.start;
            boolean explicit=false,external=false;
            int exclusions=0;
            for (Node member:unit.children) if (unit.namespace.equals(member.namespace)) {
                if (member.localName.equals("exclude-unlisted-classes")) {
                    exclusions++;
                    String value=plainText(member);
                    explicit=value!=null && (value.isEmpty() || value.equals("true") || value.equals("1"));
                } else if (member.localName.equals("class") || member.localName.equals("mapping-file")) {
                    MapperSymbol.Kind kind=member.localName.equals("class")?MapperSymbol.Kind.JPA_ENTITY:MapperSymbol.Kind.JPA_MAPPING;
                    String location=plainText(member);
                    if (location==null || location.isEmpty() ||
                            kind==MapperSymbol.Kind.JPA_MAPPING && !classpathResource(location,false)) {
                        external=true;
                        results.add(UnitPlan.declaration("orm-member@"+member.start,member.start,"REFERENCE_JPA_UNIT_REQUIRED"));
                    } else symbols.accept(MapperSymbol.jpa(kind,"",id,member.start,name,location));
                } else if (member.localName.equals("jar-file")) external=true;
            }
            symbols.accept(MapperSymbol.jpa(MapperSymbol.Kind.JPA_UNIT,name,id,unit.start,name,explicit && exclusions==1 && !external?"explicit":""));
        }
        for (Node node:elements) {
            Node properties=node.parent,scope=properties==null?null:properties.parent;
            if (scope!=null && scope.parent==root && root.namespace.equals(scope.namespace) &&
                    root.namespace.equals(properties.namespace) && root.namespace.equals(node.namespace) &&
                    scope.localName.equals("persistence-unit") && properties.localName.equals("properties") &&
                    node.localName.equals("property") && DIALECT_PROPERTIES.contains(node.attributes.get("name")))
                results.add(UnitPlan.declaration("orm-dialect@"+node.start,node.start,"ORM_DIALECT_PROFILE_REQUIRED"));
        }
        return Collections.unmodifiableList(results);
    }

    private static Map<String,String> ormAccess(Node entity,String fallback) {
        Map<String,String> modes=new HashMap<>();
        if (entity.attributes.containsKey("access")) fallback=ormAccess(entity.attributes.get("access"));
        if (!fallback.isEmpty()) modes.put("",fallback);
        for (Node block:entity.children) {
            if (!block.namespace.equals(entity.namespace) || !block.localName.equals("attributes")) continue;
            for (Node member:block.children) {
                if (!member.namespace.equals(block.namespace)) continue;
                String name=member.attributes.get("name");
                if (name==null || name.trim().isEmpty()) return Collections.singletonMap("","UNRESOLVED");
                String mode=member.attributes.containsKey("access")?ormAccess(member.attributes.get("access")):fallback;
                if (!Arrays.asList("basic","id","version").contains(member.localName) ||
                        member.children.stream().anyMatch(n->Arrays.asList("convert","temporal","enumerated","lob")
                                .contains(n.localName))) mode="UNRESOLVED";
                if (modes.putIfAbsent(name,mode)!=null) modes.put(name,"UNRESOLVED");
            }
        }
        return Collections.unmodifiableMap(modes);
    }

    private static String ormAccess(String mode) {
        return "PROPERTY".equals(mode) || "FIELD".equals(mode)?mode:"UNRESOLVED";
    }

    private static String plainText(Node node) {
        if (!node.children.isEmpty()) return null;
        StringBuilder value=new StringBuilder();
        for (XmlText part:node.texts) {
            if ((long)value.length()+part.value.length()>1024) return null;
            value.append(part.value);
        }
        return value.toString().trim();
    }

    List<UnitPlan> ormQueries(DialectProfile from,DialectProfile to,SqlEngine engine,
                              java.util.function.Consumer<MapperSymbol> symbols) throws XMLStreamException {
        List<UnitPlan> results=new ArrayList<>();
        boolean metadataComplete=elements.stream().anyMatch(node->node.namespace.equals(elements.get(0).namespace) &&
                (node.localName.equals("xml-mapping-metadata-complete") || "true".equals(node.attributes.get("metadata-complete")) ||
                        "1".equals(node.attributes.get("metadata-complete"))));
        symbols.accept(MapperSymbol.jpa(MapperSymbol.Kind.JPA_ORM_DOCUMENT,"","",elements.get(0).start,null,
                metadataComplete?"metadata-complete":""));
        Node root=elements.get(0);
        String packages="",defaultAccess="";
        for (Node node:root.children) if (root.namespace.equals(node.namespace)) {
            if (node.localName.equals("package")) packages=Objects.toString(plainText(node),"");
            if (node.localName.equals("access"))
                defaultAccess=defaultAccess.isEmpty()?ormAccess(plainText(node)):"UNRESOLVED";
        }
        for (Node node:root.children) if (root.namespace.equals(node.namespace) &&
                Arrays.asList("entity","embeddable","mapped-superclass","converter").contains(node.localName)) {
            String type=node.attributes.getOrDefault("class","");
            if (!type.isEmpty() && !packages.isEmpty() && type.indexOf('.')<0) type=packages+"."+type;
            MapperSymbol member=MapperSymbol.jpa(MapperSymbol.Kind.JPA_ENTITY,"","",node.start,null,type);
            member.access=ormAccess(node,defaultAccess);
            symbols.accept(member);
        }
        String namespace=elements.get(0).namespace;
        Map<Node,MapperSymbol> namedDeclarations=new LinkedHashMap<>();
        Map<String,MapperSymbol> resultMappings=new HashMap<>();
        Set<String> duplicateMappings=new HashSet<>();
        Map<String,Integer> names=new HashMap<>();
        for (Node node:elements) {
            Node enclosing=node.parent;
            if (namespace.equals(node.namespace)) {
                if (node.attributes.containsKey("column-definition"))
                    results.add(UnitPlan.declaration("orm-column@"+node.start,node.start,"ORM_COLUMN_DEFINITION_REVIEW"));
                switch (node.localName) {
                    case "generated-value":
                        if ("UUID".equals(node.attributes.get("strategy"))) break;
                        results.add(UnitPlan.declaration("orm-generator@"+node.start,node.start,"ORM_KEY_GENERATOR_REVIEW"));
                        break;
                    case "sequence-generator": case "table-generator":
                        results.add(UnitPlan.declaration("orm-generator@"+node.start,node.start,"ORM_KEY_GENERATOR_REVIEW"));
                        break;
                    case "convert": case "converter":
                        results.add(UnitPlan.declaration("orm-type@"+node.start,node.start,"ORM_CUSTOM_TYPE_REVIEW"));
                        break;
                    case "hint":
                        results.add(UnitPlan.declaration("orm-hint@"+node.start,node.start,"ORM_HINT_CONTRACT_REQUIRED"));
                        break;
                    case "lock-mode":
                        if (!"NONE".equals(plainText(node)))
                            results.add(UnitPlan.declaration("orm-lock@"+node.start,node.start,"ORM_LOCK_CONTRACT_REQUIRED"));
                        break;
                    default: break;
                }
            }
            if (!namespace.equals(node.namespace) || enclosing==null ||
                    !(enclosing==elements.get(0) || enclosing.parent==elements.get(0) && namespace.equals(enclosing.namespace) &&
                            (enclosing.localName.equals("entity") || enclosing.localName.equals("mapped-superclass")))) continue;
            if (node.localName.equals("sql-result-set-mapping")) {
                String name=node.attributes.get("name");
                if (name!=null) {
                    MapperSymbol result=MapperSymbol.resultMap(name,node.start,null,ormResult(node,packages));
                    if (resultMappings.putIfAbsent(name,result)!=null) duplicateMappings.add(name);
                    symbols.accept(result);
                }
            }
            if (node.localName.equals("named-native-query") || node.localName.equals("named-query")) {
                String name=node.attributes.getOrDefault("name","");
                names.merge(name,1,Integer::sum);
                MapperSymbol symbol=MapperSymbol.jpa(MapperSymbol.Kind.JPA_QUERY,name,name,node.start,null,null);
                namedDeclarations.put(node,symbol);
                symbols.accept(symbol);
            }
        }
        for (Map.Entry<Node,MapperSymbol> entry:namedDeclarations.entrySet()) {
            Node declaration=entry.getKey();
            String id=declaration.attributes.getOrDefault("name","");
            if (id.isEmpty() || names.get(id)!=1) {
                results.add(new UnitPlan(id,declaration.start,"JPA_NAMED_QUERY_SCOPE_REQUIRED",Collections.emptyList()));
                continue;
            }
            List<Node> queries=new ArrayList<>();
            for (Node child:declaration.children) if (namespace.equals(child.namespace) && child.localName.equals("query")) queries.add(child);
            if (queries.size()!=1 || !queries.get(0).children.isEmpty() || queries.get(0).texts.isEmpty()) {
                results.add(new UnitPlan(id,declaration.start,"JPA_SQL_BODY_REQUIRED",Collections.emptyList()));
                continue;
            }
            Node query=queries.get(0);
            List<XmlText> parts=new ArrayList<>();
            for (XmlText text:query.texts) parts.add(text.slice(0,text.value.length(),false));
            TemplatePaths.PathText path=new TemplatePaths.PathText(parts,source);
            if (declaration.localName.equals("named-query")) {
                UnitPlan dependency=EmbeddedQueries.ormDependency(path.sql,id,at->path.original(at,query.start));
                if (dependency!=null) results.add(dependency);
                continue;
            }
            SqlPlan plan=engine.plan(path.sql,from,to);
            entry.getValue().nativeDeclaration(plan);
            List<TextEdit> edits=new ArrayList<>();
            String problem=plan.diagnostic;
            String mapping=declaration.attributes.get("result-set-mapping");
            String resultType=declaration.attributes.get("result-class");
            boolean invalid=problem.isEmpty() && resultType!=null && !scalarResult(resultType,plan);
            boolean inline=false;
            for (Node child:declaration.children) {
                if (!namespace.equals(child.namespace)) { invalid=true; break; }
                switch (child.localName) {
                    case "description": case "query": case "hint": break;
                    case "column-result": case "constructor-result": case "entity-result": inline=true; break;
                    default: invalid=true;
                }
            }
            if (problem.isEmpty() && inline) {
                invalid=invalid || resultType!=null || mapping!=null ||
                        !"https://jakarta.ee/xml/ns/persistence/orm".equals(namespace) ||
                        !"3.2".equals(elements.get(0).attributes.getOrDefault("version","3.2")) ||
                        !MapperSymbol.inlineResult(id,id,declaration.start,null,plan,ormResult(declaration,packages),symbols);
            } else if (problem.isEmpty() && !invalid && mapping!=null) {
                MapperSymbol use=MapperSymbol.resultUse(mapping,id,declaration.start,null,plan);
                MapperSymbol local=resultMappings.get(mapping);
                invalid=resultType!=null || mapping.isEmpty() || duplicateMappings.contains(mapping) ||
                        !use.acceptsResult(local,symbols instanceof MapperSymbol.IndexedSink);
                if (!invalid) symbols.accept(use);
            }
            if (problem.isEmpty() && invalid) {
                results.add(new UnitPlan(id,declaration.start,"JPA_RESULT_CONTRACT_REQUIRED",Collections.emptyList()));
                continue;
            }
            try {
                for (TextEdit edit:plan.edits) edits.add(path.originalEdit(edit,source));
            } catch (TemplatePaths.Unresolved crossed) {
                problem=crossed.getMessage();
                edits.clear();
            }
            results.add(new UnitPlan(id,path.original(plan.offset,query.start),problem,edits,plan.subject,plan.valueFlow).withFeatures(plan.features,plan.sqlShapes));
        }
        verifyStructure(results,Collections.emptyMap(),engine.limits.maxFileBytes);
        return Collections.unmodifiableList(results);
    }

    // iBATIS 2 XmlParserState.applyNamespace never prefixes a dotted ID.
    // MyBatis uses this rule for references, not for declaration names.
    static String qualifiedId(String namespace,String id,boolean allowQualified) {
        return id==null || namespace.isEmpty() || allowQualified && id.indexOf('.')>=0?id:namespace+"."+id;
    }

    public void symbols(java.util.function.Consumer<MapperSymbol> sink) {
        requireSource();
        String namespace=elements.get(0).attributes.getOrDefault("namespace","");
        String framework=elements.get(0).name.equals("mapper")?"mybatis":"ibatis";
        for (Node query:queries) {
            String id=query.attributes.getOrDefault("id","");
            String name=qualifiedId(namespace,id,query.legacy());
            String databaseId=query.attributes.get("databaseId");
            sink.accept(new MapperSymbol(query.name.equals("sql")?MapperSymbol.Kind.FRAGMENT:MapperSymbol.Kind.STATEMENT,
                    framework,name,id,query.start).inDeclaration(query.start,databaseId));
            Deque<Node> children=new ArrayDeque<>(query.children);
            while (!children.isEmpty()) {
                Node child=children.removeFirst();
                if (child.name.equals("include")) {
                    String ref=child.attributes.getOrDefault("refid","");
                    if (!ref.isEmpty()) ref=qualifiedId(namespace,ref,true);
                    sink.accept(new MapperSymbol(MapperSymbol.Kind.INCLUDE,framework,ref,id,child.start)
                            .inDeclaration(query.start,databaseId));
                }
                children.addAll(child.children);
            }
        }
    }

    /** The annotation language driver receives a trimmed script, with no
     * mapper-level include or selectKey preprocessing. Only the body belongs
     * to the SQL source. Keep the temporary statement identity local. */
    static final class Command {
        final String name;
        final boolean affectData;
        final Set<String> receivers;

        Command(String name,boolean affectData,Set<String> receivers) {
            this.name=name;
            this.affectData=affectData;
            this.receivers=receivers;
        }

        void verify(SqlPlan plan) throws TemplatePaths.Unresolved {
            boolean mutation=plan.features.contains(SqlPlan.Feature.DML);
            if (!mutation && !plan.features.contains(SqlPlan.Feature.QUERY)) return;
            boolean rows=plan.resultColumnCount()>0;
            if (!mutation && !name.equalsIgnoreCase("select") ||
                    mutation && (rows!=name.equalsIgnoreCase("select") || rows && !affectData))
                throw new TemplatePaths.Unresolved("MAPPER_DML_EXECUTION_CONTRACT_REQUIRED",0);
            if (mutation && !rows) return;
            for (String type:receivers) {
                if ("void".equals(type) && !mutation) continue;
                // MyBatis selectOne uses a boxed handler. MapperMethod raises on
                // null for a primitive result, unlike a direct primitive JDBC read.
                String getter=mappedGetter(type,false);
                boolean primitive=MapperSymbol.primitiveResult(type);
                if (!mutation && primitive && plan.verifiesBoxedScalar(getter)) continue;
                if (getter==null || plan.resultColumnCount()!=1 || !plan.verifiesResultRead(1,null,getter,!primitive))
                    throw new TemplatePaths.Unresolved("MAPPER_RESULT_CONTRACT_REQUIRED",0);
            }
        }
    }

    static UnitPlan annotationScript(String script,Command command,DialectProfile from,DialectProfile to,SqlEngine engine,
                                     String owner,java.util.function.IntUnaryOperator location,
                                     java.util.function.Consumer<MapperSymbol> symbols) {
        int begin="<script>".length(),end=script.length()-"</script>".length();
        UnitPlan unknown=new UnitPlan("script",0,"ANNOTATION_TEMPLATE_PATH_REQUIRED",Collections.emptyList());
        if (command==null || !Arrays.asList("Select","Insert","Update","Delete").contains(command.name) ||
                !script.startsWith("<script>") || !script.endsWith("</script>") || end<begin) return unknown;
        int delta=0;
        try {
            MapperXml document=new MapperXml(script,engine.limits.maxParseDepth);
            List<Node> nodes=document.customNodes();
            if (nodes.isEmpty() || !nodes.get(0).name.equals("script")) return unknown;
            for (int i=1;i<nodes.size();i++) {
                Node node=nodes.get(i);
                switch (node.name) {
                    case "if": case "choose": case "when": case "otherwise": case "trim":
                    case "where": case "set": case "foreach": case "bind": break;
                    default: return unknown.revised(node.start,unknown.diagnostic,Collections.emptyList(),1);
                }
            }
            String tag=command.name.toLowerCase(Locale.ROOT);
            String prefix="<mapper namespace='annotation'><"+tag+" id='statement'"+
                    (command.affectData?" affectData='true'":"")+">";
            delta=prefix.length()-begin;
            MapperXml mapper=new MapperXml(prefix+script.substring(begin,end)+"</"+tag+"></mapper>",command,engine.limits.maxParseDepth+1);
            List<MapperSymbol> uses=new ArrayList<>();
            List<UnitPlan> plans=mapper.plan(from,to,engine,fact->{
                if (fact.kind==MapperSymbol.Kind.BIND_USE) uses.add(fact);
            });
            if (plans.size()!=1) return unknown;
            UnitPlan result=plans.get(0);
            int offset=Math.max(0,Math.min(end,result.offset-delta));
            List<TextEdit> edits=new ArrayList<>();
            if (result.diagnostic.isEmpty()) for (TextEdit edit:result.edits) {
                if (edit.range.start<begin+delta || edit.range.end>end+delta) return unknown;
                Span local=new Span(edit.range.start-delta,edit.range.end-delta);
                TextEdit mapped=edit.remap(local,edit.original,edit.replacement);
                if (!mapped.matchesSource(script)) return unknown;
                edits.add(mapped);
            }
            // Validate the entire origin map before publishing any bind to the caller.
            for (int i=0;i<uses.size();i++) {
                MapperSymbol use=uses.get(i);
                int at=use.offset-delta;
                if (at<begin || at>=end) return unknown;
                int physical=location.applyAsInt(at);
                if (physical<0) return unknown.revised(at,unknown.diagnostic,Collections.emptyList(),1);
                uses.set(i,new MapperSymbol(use.kind,use.framework,"",owner,physical,use.parameter,
                        use.flow,use.year,use.valueType));
            }
            uses.forEach(symbols);
            return result.revised(offset,result.diagnostic,edits,result.sqlUnits);
        } catch (XMLStreamException malformed) {
            int at=policyOffset(malformed);
            if (delta!=0) at=Math.max(0,Math.min(end,at-delta));
            return unknown.revised(at,policyCode(malformed),Collections.emptyList(),1);
        }
    }

    public List<UnitPlan> plan(Dialect from, Dialect to) throws XMLStreamException {
        return plan(new DialectProfile(from,null),new DialectProfile(to,null),new SqlEngine());
    }

    public List<UnitPlan> plan(DialectProfile from, DialectProfile to, SqlEngine engine) throws XMLStreamException {
        return plan(from,to,engine,ignored->{});
    }
    /** The index stores parsed nodes. A duplicate or database-specific fragment cannot supply a body. */
    public static final class Fragments {
        private final transient Map<String,Node> definitions=new HashMap<>();
        private final transient Set<String> ambiguous=new HashSet<>();
        private final transient Map<String,Set<Node>> readers=new HashMap<>();
        // The two mapper runtimes never resolve each other's include IDs.
        // An unreadable document, unlike a parsed dynamic include, has no
        // established runtime and must protect both families.
        private boolean incomplete;
        private final Set<Boolean> dynamicFamilies=new HashSet<>();
        public void incompleteIndex() { incomplete=true; }
        private boolean uncertain(boolean legacy) { return incomplete || dynamicFamilies.contains(legacy); }

        // Session-only workspace. Standalone mapper planning and read-only
        // documents never acquire permission to propose cross-file edits.
        private final transient Map<String,MapperXml> writable=new IdentityHashMap<>();
        private final transient Map<Node,MapperXml> files=new IdentityHashMap<>();
        private final transient Map<MapperXml,NavigableMap<Integer,Node>> spans=new IdentityHashMap<>();
        private final transient Map<MapperXml,PendingMapper> pending=new LinkedHashMap<>();
        // Keep one canonical edit bundle per declaration. Reader identities
        // are still needed to prove coverage and propagate a failed decision.
        private static final class FragmentChange {
            final Set<Node> callers=new LinkedHashSet<>();
            private List<TextEdit> edits;
            private boolean conflict;

            private void compare(List<TextEdit> candidate) {
                if (conflict) return;
                if (edits==null) edits=candidate;
                if (!UnitPlan.sameEdits(edits,candidate)) conflict=true;
            }

            void add(Node reader,List<TextEdit> candidate) {
                callers.add(reader);
                compare(candidate);
            }

            FragmentChange combine(FragmentChange other) {
                callers.addAll(other.callers);
                conflict|=other.conflict;
                compare(other.edits);
                return this;
            }
        }
        private final transient Map<Node,FragmentChange> votes=new LinkedHashMap<>();
        private final transient Set<Node> overLimit=Collections.newSetFromMap(new IdentityHashMap<Node,Boolean>());
        private transient int remainingSites=MapperSymbol.MAX_SITES;
        private final transient Map<Node,Map<Node,Map<String,String>>> routes=new IdentityHashMap<>();
        private final transient Map<Node,Node> overrides=new IdentityHashMap<>();
        private final transient Map<MapperXml,MapperXml> previews=new IdentityHashMap<>();

        // A path identifies one parsed document, while an edit refers to its
        // source by identity. Validate both directions before granting writes.
        private final transient Map<String,MapperXml> owners=new HashMap<>();

        private void own(String path,MapperXml mapper) {
            String existing=documents.get(mapper.source);
            MapperXml previous=owners.get(path);
            if (existing!=null && !existing.equals(path) || previous!=null && previous!=mapper) {
                incompleteIndex();
                throw new IllegalArgumentException("SOURCE_FILE_IDENTITY_CONFLICT");
            }
            documents.put(mapper.source,path);
            owners.put(path,mapper);
        }

        public void writable(String path,MapperXml mapper) {
            if (path==null || path.isEmpty() || mapper==null) throw new IllegalArgumentException("MAPPER_SOURCE_REQUIRED");
            if (!mapper.isMapper()) return;
            own(path,mapper);
            if (writable.putIfAbsent(mapper.source,mapper)!=null) return;
            for (Node query:mapper.queries) files.put(query,mapper);
        }

        // The same iBATIS statement may reach one declaration through both
        // the namespace-qualified ID and a global alias. Count it only once.
        private static final int MAX_COMPONENT_EDGES=65_536;
        private static final int MAX_TRAVERSAL_EDGES=1_048_576;

        // Charge both lookup paths before allocating a union. Overlapping
        // iBATIS aliases still cost work even when they lead to the same reader.
        private static final class Traversal {
            private int total=MAX_TRAVERSAL_EDGES, remaining;
            void begin() { remaining=Math.min(total,MAX_COMPONENT_EDGES); }
            boolean reserve(int direct,int aliases) {
                if (direct>remaining || aliases>remaining-direct) return false;
                int count=direct+aliases;
                remaining-=count;
                total-=count;
                return true;
            }
        }

        private Set<Node> consumersOf(Node definition,String key,Traversal traversal) {
            Set<Node> direct=readers.getOrDefault(key,Collections.emptySet());
            Set<Node> aliases=definition.legacy()?
                    readers.getOrDefault(global(definition.attributes.get("id")),Collections.emptySet()):
                    Collections.emptySet();
            if (!traversal.reserve(direct.size(),aliases.size())) return null;
            if (aliases.isEmpty()) return direct;
            if (direct.isEmpty()) return aliases;
            Set<Node> all=new HashSet<>(direct);
            int visited=0;
            for (Node alias:aliases) {
                if ((visited++&255)==0) SqlEngine.checkAnalysisCancellation();
                all.add(alias);
            }
            return all;
        }

        private boolean linkable(String caller,String owner) {
            MapperXml reader=writable.get(caller),definition=writable.get(owner);
            if (reader==null || definition==null) return false;
            boolean legacy=reader.elements.get(0).legacy();
            return !uncertain(legacy) && definition.elements.get(0).legacy()==legacy;
        }

        private Node owner(String document,Span edit) {
            MapperXml mapper=writable.get(document);
            if (mapper==null) return null;
            NavigableMap<Integer,Node> fragments=spans.computeIfAbsent(mapper,file->{
                NavigableMap<Integer,Node> index=new TreeMap<>();
                for (Node unit:file.queries) if ("sql".equals(unit.name)) index.put(unit.start,unit);
                return index;
            });
            Map.Entry<Integer,Node> entry=fragments.floorEntry(edit.start);
            return entry==null || edit.end>entry.getValue().end?null:entry.getValue();
        }

        private boolean reserve(Node owner,int callers,int edits) {
            if (overLimit.contains(owner)) return false;
            int cost=votes.containsKey(owner)?0:edits;
            if (callers>remainingSites || cost>remainingSites-callers) {
                overLimit.add(owner);
                return false;
            }
            remainingSites-=callers+cost;
            return true;
        }

        private void propose(Node owner,Node reader,List<TextEdit> edits,Map<Node,Map<String,String>> attributes) {
            if (!reserve(owner,1,edits.size())) {
                overLimit.add(reader);
                return;
            }
            votes.computeIfAbsent(owner,ignored->new FragmentChange()).add(reader,edits);
            if (attributes!=null) routes.putIfAbsent(owner,attributes);
        }

        private void propose(Node owner,FragmentChange local) {
            if (!reserve(owner,local.callers.size(),local.edits.size())) {
                overLimit.addAll(local.callers);
                return;
            }
            votes.merge(owner,local,FragmentChange::combine);
        }

        private transient Set<MapperXml> participants;
        private boolean participates(MapperXml file) {
            if (writable.size()<2 || writable.get(file.source)!=file || uncertain(file.elements.get(0).legacy())) return false;
            if (participants==null) {
                participants=Collections.newSetFromMap(new IdentityHashMap<MapperXml,Boolean>());
                readers.forEach((id,uses)->{
                    MapperXml owner=files.get(definitions.get(id));
                    if (owner==null) return;
                    for (Node node:uses) {
                        MapperXml reader=files.get(node);
                        if (reader!=null && reader!=owner) {
                            participants.add(owner);
                            participants.add(reader);
                        }
                    }
                });
            }
            return participants.contains(file);
        }

        public void abandon(MapperXml mapper) { pending.remove(mapper); }

        public boolean staged(MapperXml mapper) { return pending.containsKey(mapper); }

        private PendingMapper planOf(Node node) { return pending.get(files.get(node)); }

        public void finish(java.util.function.Consumer<Collection<String>> group) {
            finishUnits(component->group.accept(component.keySet()));
        }

        /** Publish each verified component with the IDs of its actual readers and owners. */
        public void finishUnits(java.util.function.Consumer<Map<String,Set<String>>> group) {
            for (Node node:overLimit) {
                PendingMapper file=planOf(node);
                if (file!=null) file.reject(node,"REFERENCE_FLOW_LIMIT");
            }
            Map<Node,List<Node>> links=new IdentityHashMap<>();
            Map<Node,List<TextEdit>> approved=new LinkedHashMap<>();
            Traversal traversal=new Traversal();
            for (Map.Entry<Node,FragmentChange> item:votes.entrySet()) {
                SqlEngine.checkAnalysisCancellation();
                Node owner=item.getKey();
                PendingMapper definition=planOf(owner);
                FragmentChange change=item.getValue();
                Set<Node> consumers=Collections.newSetFromMap(new IdentityHashMap<Node,Boolean>());
                Set<Node> visited=Collections.newSetFromMap(new IdentityHashMap<Node,Boolean>());
                Deque<Node> work=new ArrayDeque<>();
                work.add(owner);
                boolean safe=definition!=null && !uncertain(owner.legacy()) && !change.conflict;
                boolean limited=false;
                traversal.begin();
                while (safe && !work.isEmpty()) {
                    SqlEngine.checkAnalysisCancellation();
                    Node node=work.removeFirst();
                    if (!visited.add(node)) continue;
                    PendingMapper file=planOf(node);
                    if (file==null || !definition.compatible(owner,file,node)) { safe=false; break; }
                    if (!"sql".equals(node.name)) {
                        consumers.add(node);
                        continue;
                    }
                    String ns=node.parent.attributes.getOrDefault("namespace","");
                    String id=node.attributes.get("id");
                    String key=key(node.legacy(),qualifiedId(ns,id,node.legacy()));
                    Set<Node> uses=consumersOf(node,key,traversal);
                    if (uses==null) { limited=true; safe=false; break; }
                    if (definitions.get(key)!=node || uses.isEmpty() ||
                            !file.unit(node).availableFragment()) { safe=false; break; }
                    work.addAll(uses);
                }
                safe=safe && consumers.equals(change.callers);
                if (safe) {
                    for (Node node:visited) if (node!=owner) {
                    SqlEngine.checkAnalysisCancellation();
                        links.computeIfAbsent(owner,k->new ArrayList<>()).add(node);
                        links.computeIfAbsent(node,k->new ArrayList<>()).add(owner);
                    }
                    definition.routed.putAll(routes.getOrDefault(owner,Collections.emptyMap()));
                    approved.put(owner,change.edits);
                } else {
                    String reason=limited?"REFERENCE_FLOW_LIMIT":"SHARED_FRAGMENT_REFERENCES_REQUIRED";
                    if (definition!=null) definition.reject(owner,reason);
                    for (Node reader:change.callers) {
                    SqlEngine.checkAnalysisCancellation();
                        PendingMapper file=planOf(reader);
                        if (file!=null) file.reject(reader,reason);
                    }
                }
            }
            // Parse complete owner previews first. A caller may precede its
            // owner in discovery order or consume several distinct documents.
            for (PendingMapper file:pending.values()) file.connectLocal(links);
            protect(links);
            approved.forEach((owner,edits)->{
                PendingMapper file=planOf(owner);
                if (file.unit(owner).diagnostic.isEmpty()) file.accept(owner,edits);
            });
            for (PendingMapper file:pending.values()) file.prepare(this);
            for (PendingMapper file:pending.values()) file.verify();
            protect(links);
            // Only verified components require a common write transaction.
            // A rejected proposal must not couple unrelated units in its files.
            Set<Node> grouped=Collections.newSetFromMap(new IdentityHashMap<Node,Boolean>());
            for (Node owner:approved.keySet()) {
                PendingMapper definition=planOf(owner);
                if (!definition.unit(owner).diagnostic.isEmpty() || !grouped.add(owner)) continue;
                Map<String,Set<String>> component=new TreeMap<>();
                Deque<Node> work=new ArrayDeque<>();
                work.add(owner);
                while (!work.isEmpty()) {
                    SqlEngine.checkAnalysisCancellation();
                    Node current=work.removeFirst();
                    PendingMapper member=planOf(current);
                    component.computeIfAbsent(member.path,k->new TreeSet<>()).add(member.unit(current).id);
                    for (Node next:links.getOrDefault(current,Collections.emptyList()))
                        if (grouped.add(next)) work.add(next);
                }
                try { group.accept(component); }
                catch (java.util.concurrent.CancellationException cancelled) { throw cancelled; }
                catch (RuntimeException defect) {
                    definition.units.set(definition.indexes.get(owner),internalFailure(owner,defect));
                    work.add(owner);
                    protect(links,work);
                }
            }
        }

        // A failed consumer invalidates all edits sharing its rendered SQL,
        // including local fragments coupled to a second external owner.
        private void protect(Map<Node,List<Node>> links) {
            Deque<Node> failures=new ArrayDeque<>();
            for (Node node:links.keySet()) if (!planOf(node).unit(node).diagnostic.isEmpty()) failures.add(node);
            protect(links,failures);
        }
        private void protect(Map<Node,List<Node>> links,Deque<Node> failures) {
            while (!failures.isEmpty()) {
                SqlEngine.checkAnalysisCancellation();
                for (Node next:links.getOrDefault(failures.removeFirst(),Collections.emptyList())) {
                    SqlEngine.checkAnalysisCancellation();
                    PendingMapper file=planOf(next);
                    if (!file.unit(next).diagnostic.isEmpty()) continue;
                    file.reject(next);
                    failures.add(next);
                }
            }
        }

        private final transient Fragments original;
        private final transient Map<Node,Node> replacements;
        public Fragments() { original=null; replacements=Collections.emptyMap(); }
        private Fragments(Fragments original,Map<Node,Node> replacements) {
            this.original=original;
            this.replacements=replacements;
        }
        private static String key(boolean legacy,String id) { return (legacy?"ibatis/":"mybatis/")+id; }
        private static String global(String id) { return "ibatis-global/"+id; }
        private final transient Map<String,String> documents=new IdentityHashMap<>();
        private final transient Map<Node,String> fragmentSources=new IdentityHashMap<>();

        private final transient Map<String,java.util.function.IntFunction<int[]>> locations=new IdentityHashMap<>();

        MapperSymbol.BindingSite bindingSite(String document,int offset) {
            String path;
            java.util.function.IntFunction<int[]> index;
            synchronized (this) {
                path=documents.get(document);
                if (path==null || !Span.scalarRange(document,offset,offset)) return null;
                index=locations.computeIfAbsent(document,Span::locations);
            }
            // Scanning one large document must not lock out unrelated files.
            return new MapperSymbol.BindingSite(path,index.apply(offset));
        }

        String location(Node fragment,int offset) {
            String source=fragmentSources.get(fragment);
            if (source==null || offset<fragment.start || offset>fragment.end) return "";
            return sourceLocation(source,offset);
        }

        String sourceLocation(String source,int offset) {
            MapperSymbol.BindingSite site=bindingSite(source,offset);
            return site==null?"":site.path+":"+site.line+":"+site.column;
        }
        public void add(MapperXml mapper) { add("",mapper); }
        public void add(String path,MapperXml mapper) {
            if (path==null || mapper==null) throw new IllegalArgumentException("MAPPER_SOURCE_REQUIRED");
            mapper.requireSource();
            if (!path.isEmpty() && mapper.isMapper()) own(path,mapper);
            Node root=mapper.elements.get(0);
            if (!MAPPERS.contains(root.name)) return;
            boolean legacy=root.legacy();
            String namespace=root.attributes.getOrDefault("namespace","");
            for (Node mapping:root.children) if ("resultMap".equals(mapping.name) || "parameterMap".equals(mapping.name)) {
                String category="resultMap".equals(mapping.name)?"result/":"parameter/";
                String id=mapping.attributes.get("id");
                if (id==null || id.isEmpty() || !legacy && id.indexOf('.')>=0) continue;
                register(category+key(legacy,qualifiedId(namespace,id,legacy)),mapping);
                if (legacy) register(category+global(id),mapping);
            }
            for (Node child:mapper.elements) if (child.name.equals("include")) {
                String id=child.attributes.get("refid");
                if (id==null || id.isEmpty() || id.contains("$")) { dynamicFamilies.add(legacy); continue; }
                Node owner=child;
                while (owner.parent!=null && owner.parent!=root) owner=owner.parent;
                String reference=key(legacy,qualifiedId(namespace,id,true));
                readers.computeIfAbsent(reference,k->new HashSet<>()).add(owner);
                if (legacy) readers.computeIfAbsent(global(id),k->new HashSet<>()).add(owner);
            }
            for (Node node:mapper.queries) {
                String id=node.attributes.get("id");
                if (!node.name.equals("sql") || id==null || id.isEmpty() || !legacy && id.indexOf('.')>=0) continue;
                if (!path.isEmpty()) fragmentSources.put(node,mapper.source);
                register(key(legacy,qualifiedId(namespace,id,legacy)),node);
                if (legacy) register(global(id),node);
            }
        }

        private void register(String key,Node node) {
            if (ambiguous.contains(key)) return;
            if (node.attributes.containsKey("databaseId") || definitions.putIfAbsent(key,node)!=null) {
                ambiguous.add(key);
                definitions.remove(key);
            }
        }

        Node resolve(String id,String namespace,boolean legacy) {
            return resolve(id,namespace,legacy,"");
        }

        private Node resolve(String id,String namespace,boolean legacy,String category) {
            if (original!=null) {
                Node definition=original.resolve(id,namespace,legacy,category);
                return replacements.getOrDefault(definition,original.overrides.getOrDefault(definition,definition));
            }
            String relative=qualifiedId(namespace,id,true);
            if (!legacy) return definitions.get(category+key(false,relative));
            String exact=category+key(true,id),scoped=category+key(true,relative),global=category+global(id);
            if (ambiguous.contains(exact) || ambiguous.contains(scoped) || ambiguous.contains(global)) return null;
            Node named=definitions.getOrDefault(exact,definitions.get(scoped)),plain=definitions.get(global);
            return named!=null && (plain==named || plain==null && id.indexOf('.')>=0)?named:null;
        }
    }
    public int elementCount() { requireSource(); return elements.size(); }
    public interface Inputs {
        default boolean hasNamedInput(String statement,String property) { return false; }
        default Set<Map<String,String>> outputAliases(String statement) { return Collections.emptySet(); }
        default boolean readOnlyOutput(String statement) { return false; }
        default boolean readOnlyOutput(String statement,String property) { return readOnlyOutput(statement); }
        default boolean outputTypeConflict(String statement,String property,JDBCType jdbc) { return false; }
        default boolean generatedKeyConflict(String statement,String property,SqlPlan plan) { return false; }
        default BindContract inputCapacity(boolean legacy,String statement,String property,JDBCType handler) {
            if (BindContract.fixedPoint(handler)) {
                BindContract capacity=legacy?legacyDecimalCapacity(statement,property):decimalCapacity(statement,property);
                return capacity==null?null:capacity.decimalHandler(handler);
            }
            if (legacy || handler!=JDBCType.VARCHAR && handler!=JDBCType.NVARCHAR) return null;
            BindContract text=characterCapacity(statement,property);
            return text==null || handler==JDBCType.VARCHAR?text:text.nationalCharacterInput();
        }
        default BindContract decimalCapacity(String statement,String property) { return null; }
        default BindContract characterCapacity(String statement,String property) { return null; }
        default BindContract legacyDecimalCapacity(String statement,String property) { return null; }
        boolean conflicts(String statement,String property,MapperSymbol.ValueType expected);
        default boolean legacyConflicts(String statement,String property,MapperSymbol.ValueType expected) { return false; }
        default Integer collectionBound(String statement,String collection) { return null; }
        default Integer legacyCollectionBound(String statement,String collection) { return null; }
        default DatabaseIds databaseIds(String statement) { return null; }
        default boolean selectsDatabaseId(String statement,String databaseId) { return true; }
    }
    public static final class DatabaseIds {
        public final String source,target;
        public DatabaseIds(String source,String target) {
            if (!safeDatabaseId(source) || !safeDatabaseId(target))
                throw new IllegalArgumentException("Invalid mapper databaseId");
            this.source=source; this.target=target;
        }
        @Override public boolean equals(Object other) {
            if (!(other instanceof DatabaseIds)) return false;
            DatabaseIds ids=(DatabaseIds)other;
            return source.equals(ids.source) && target.equals(ids.target);
        }
        @Override public int hashCode() { return Objects.hash(source,target); }
    }

    private static boolean safeDatabaseId(String id) {
        return id!=null && id.matches("[A-Za-z0-9_. -]{1,128}") && !id.trim().isEmpty();
    }
    List<UnitPlan> plan(DialectProfile from,DialectProfile to,SqlEngine engine,java.util.function.Consumer<MapperSymbol> symbols) throws XMLStreamException {
        Fragments fragments=new Fragments();
        fragments.add(this);
        return plan(from,to,engine,symbols,fragments);
    }
    public List<UnitPlan> plan(DialectProfile from,DialectProfile to,SqlEngine engine,java.util.function.Consumer<MapperSymbol> symbols,
                               Fragments catalog) throws XMLStreamException {
        return plan(from,to,engine,symbols,catalog,(statement,property,expected)->false);
    }
    public List<UnitPlan> plan(DialectProfile from,DialectProfile to,SqlEngine engine,java.util.function.Consumer<MapperSymbol> symbols,
                               Fragments catalog,Inputs inputs) throws XMLStreamException {
        return plan(from,to,engine,symbols,catalog,inputs,(namespace,id)->null);
    }

    public static final class StatementOrigin {
        final DialectProfile dialect;
        final SqlEngine engine;
        final String diagnostic;
        public StatementOrigin(DialectProfile dialect,SqlEngine engine,String diagnostic) {
            this.dialect=dialect; this.engine=engine; this.diagnostic=Objects.requireNonNull(diagnostic);
        }
    }

    public String mapperNamespace() { requireSource(); return elements.get(0).attributes.getOrDefault("namespace",""); }

    public boolean definesStatement(String id) {
        requireSource();
        return queries.stream().anyMatch(node->!node.name.equals("sql") && (id==null || id.equals(node.attributes.get("id"))));
    }

    public List<UnitPlan> plan(DialectProfile from,DialectProfile to,SqlEngine engine,java.util.function.Consumer<MapperSymbol> symbols,
                               Fragments catalog,Inputs inputs,java.util.function.BiFunction<String,String,StatementOrigin> origins)
            throws XMLStreamException {
        requireSource();
        List<UnitPlan> result = new ArrayList<>();
        Map<Node,List<String>> expectedSql=new IdentityHashMap<>();
        Map<Node,StatementOrigin> scoped=new IdentityHashMap<>();
        StatementOrigin defaultOrigin=new StatementOrigin(from,engine,"");
        Map<Node,List<String>> expectedKeys=new IdentityHashMap<>();
        Map<Node,Map<String,String>> routed=new IdentityHashMap<>();
        Set<String> ids = new HashSet<>();
        Set<String> duplicates = new HashSet<>();
        for (Node query : queries) if (!ids.add(query.attributes.get("id"))) duplicates.add(query.attributes.get("id"));
        Set<String> conflictingVariants=new HashSet<>();
        Map<String,Map<String,Node>> variants=statementVariants(conflictingVariants);
        String namespace=elements.get(0).attributes.getOrDefault("namespace","");
        for (Node query : queries) {
            SqlEngine.checkAnalysisCancellation();
            String review = null;
            String id=query.attributes.get("id"),databaseId=query.attributes.get("databaseId");
            if (id==null || id.trim().isEmpty()) {
                result.add(reviewUnit(query,"","MAPPER_ID_CONFLICT"));
                continue;
            }
            MapperSymbol.Pending localSymbols=new MapperSymbol.Pending();
            Node keyQuery=null;
            try {
                StatementOrigin origin=origins.apply(namespace,id);
                scoped.put(query,origin==null?defaultOrigin:origin);
                String key=qualifiedId(namespace,id,query.legacy());
                DatabaseIds route=!MYBATIS_STATEMENTS.contains(query.name) || !elements.get(0).name.equals("mapper")?
                        null:inputs.databaseIds(key);
                boolean vendorStatement=route!=null;
                if (!vendorStatement && duplicates.contains(id)) review = "MAPPER_ID_CONFLICT";
                else if (vendorStatement) {
                    Map<String,Node> choices=variants.get(id);
                    Node active=choices.getOrDefault(route.source,choices.get(null));
                    Node existingTarget=choices.get(route.target);
                    if (conflictingVariants.contains(id) || existingTarget!=null && existingTarget!=active)
                        review="DATABASE_ID_BRANCH_CONFLICT";
                    else if (active==null && inputs.selectsDatabaseId(key,databaseId))
                        review="DATABASE_ID_SELECTION_REQUIRED";
                    else if (active!=query || !inputs.selectsDatabaseId(key,databaseId)) {
                        result.add(UnitPlan.inactiveVendor(id,query.start));
                        continue;
                    }
                } else if (databaseId!=null && (route==null || !route.source.equals(databaseId) ||
                        query.name.equals("sql") || !elements.get(0).name.equals("mapper"))) review = "DATABASE_ID_SELECTION_REQUIRED";
                if (review==null && origin!=null) {
                    if (!origin.diagnostic.isEmpty()) review=origin.diagnostic;
                    else if (origin.dialect==null || origin.engine==null) review="SOURCE_PROFILE_CONFLICT";
                }
                if (review==null && (query.attributes.containsKey("lang") ||
                        !callable(query) && !"PREPARED".equals(query.attributes.getOrDefault("statementType","PREPARED")) ||
                        callable(query) && (query.attributes.containsKey("keyProperty") || query.attributes.containsKey("useGeneratedKeys"))))
                    review="MAPPER_EXECUTION_PROFILE_REQUIRED";
                else if (review==null && query.name.equals("sql")) {
                    String fragment=Fragments.key(query.legacy(),key);
                    if (catalog.definitions.get(fragment)==query && catalog.readers.containsKey(fragment)) {
                        result.add(UnitPlan.fragment(id,query.start));
                        continue;
                    }
                    review="SHARED_FRAGMENT_REFERENCES_REQUIRED";
                }
                if (review != null) {
                    result.add(reviewUnit(query,id,review));
                    continue;
                }
                if (origin!=null && origin.dialect.dialect==to.dialect) {
                    result.add(countSelectedKey(UnitPlan.alreadyTarget(id,query.start),selectKey(query,route,false)));
                    continue;
                }
                DialectProfile queryFrom=origin==null?from:origin.dialect;
                SqlEngine queryEngine=origin==null?engine:origin.engine;
                List<String> paths=new ArrayList<>();
                keyQuery=selectKey(query,route,false);
                boolean driverKeys=!"false".equalsIgnoreCase(query.attributes.getOrDefault("useGeneratedKeys","false"));
                // A data-changing select consumes returned rows. Its key settings
                // conflict with that execution mode before any driver is involved.
                if (!query.legacy() && "select".equals(query.name) &&
                        "true".equalsIgnoreCase(query.attributes.get("affectData")) && requestsKeyOutput(query))
                    throw new TemplatePaths.Unresolved("MAPPER_DML_EXECUTION_CONTRACT_REQUIRED",query.start);
                if (driverKeys && inputs.readOnlyOutput(key,query.attributes.get("keyProperty")))
                    throw new TemplatePaths.Unresolved("MAPPER_OUTPUT_READ_ONLY",keyQuery==null?query.start:keyQuery.start);
                boolean verifyDriver=keyQuery==null && driverKeys;
                if (verifyDriver && (!"true".equalsIgnoreCase(query.attributes.get("useGeneratedKeys")) ||
                        !"insert".equals(query.name) || query.legacy() || !MapperBindings.property(query.attributes.get("keyProperty")) ||
                        !queryEngine.hasDriverKeyRequest(query.attributes.get("keyColumn"))))
                    throw new TemplatePaths.Unresolved("GENERATED_KEY_DRIVER_CONTRACT_REQUIRED",query.start);
                PathEdits patches=new PathEdits(catalog);
                Map<String,BindContract> generated=keyQuery==null?Collections.emptyMap():new HashMap<>();
                List<String> keyPaths=keyQuery==null?null:planKey(query,keyQuery,queryFrom,to,queryEngine,patches,
                        generated,template(query,namespace,catalog,queryEngine,inputs,false),namespace,inputs,localSymbols);
                UnitPlan unit=planQuery(query,namespace,catalog,queryFrom,to,queryEngine,localSymbols,paths,inputs,generated,verifyDriver,patches);
                unit=localSymbols.check(unit);
                if (unit.diagnostic.isEmpty() && keyPaths!=null) expectedKeys.put(query,keyPaths);
                unit=countSelectedKey(unit,keyQuery);
                if (keyPaths!=null && unit.mapperPaths>0)
                    unit=unit.withPaths(unit.mapperPaths+keyPaths.size());
                if (unit.diagnostic.isEmpty() && route!=null && !route.source.equals(route.target)) {
                    Map<Node,Map<String,String>> verifiedAttributes=new IdentityHashMap<>();
                    List<TextEdit> edits=databaseEdits(query,keyQuery,route,verifiedAttributes,patches);
                    edits.addAll(unit.edits);
                    edits.sort(TextEdit.ORDER);
                    routed.putAll(verifiedAttributes);
                    unit=unit.revised(unit.offset,unit.diagnostic,edits,unit.sqlUnits);
                }
                if (unit.diagnostic.endsWith("INTERNAL_FAILURE")) {
                    result.add(unit);
                    continue;
                }
                if (unit.diagnostic.isEmpty())
                    patches.foreign.forEach((owner,edits)->{
                        edits.sort(TextEdit.ORDER);
                        catalog.propose(owner,query,edits,patches.foreignRoutes.get(owner));
                    });
                if (unit.diagnostic.isEmpty() && (keyPaths!=null || !unit.edits.isEmpty() || !patches.foreign.isEmpty() ||
                        route!=null && !route.source.equals(route.target)))
                    expectedSql.put(query,paths);
                result.add(unit);
            } catch (TemplatePaths.Unresolved issue) {
                if ("CANCELLED".equals(issue.getMessage())) throw new java.util.concurrent.CancellationException();
                expectedKeys.remove(query);
                UnitPlan failed=localSymbols.check(issue.diagnostic(query,catalog));
                if ("SELECT_KEY_SELECTION_REQUIRED".equals(issue.getMessage()))
                    failed=failed.revised(failed.offset,failed.diagnostic,Collections.emptyList(),-1);
                result.add(countSelectedKey(failed,keyQuery));
            } catch (RuntimeException defect) {
                expectedKeys.remove(query);
                result.add(internalFailure(query,defect));
                continue;
            }
            localSymbols.publish(symbols);
        }
        SharedEdits shared=new SharedEdits(result,catalog,scoped,namespace);
        shared.reconcile(routed);
        if (catalog.participates(this)) {
            catalog.pending.put(this,new PendingMapper(result,shared,routed,engine.limits.maxFileBytes,
                    ()->verifyContainer(result,expectedSql,expectedKeys,namespace,catalog,engine,inputs,routed,to,scoped)));
        } else {
            verifyContainer(result,expectedSql,expectedKeys,namespace,catalog,engine,inputs,routed,to,scoped);
            shared.protectFailures();
        }
        return Collections.unmodifiableList(result);
    }

    private static TemplatePaths template(Node query,String namespace,Fragments fragments,SqlEngine engine,Inputs inputs,
                                             boolean target)
            throws TemplatePaths.Unresolved {
        String id=query.attributes.get("id");
        String statement=qualifiedId(namespace,id,query.legacy());
        boolean legacy=query.legacy();
        DatabaseIds databaseIds=legacy?null:inputs.databaseIds(statement);
        String selection=databaseIds==null?null:target?databaseIds.target:databaseIds.source;
        return new TemplatePaths(namespace,fragments,engine.limits.maxVariants,engine.limits.maxFileBytes,engine.limits.maxParseDepth,
                collection->legacy?inputs.legacyCollectionBound(statement,collection):inputs.collectionBound(statement,collection),
                selection,legacy,property->!legacy && inputs.hasNamedInput(statement,property));
    }

    private static List<String> declaredInputs(Node query,String namespace,Fragments fragments,TemplatePaths template)
            throws TemplatePaths.Unresolved {
        String reference=query.attributes.get("parameterMap");
        if (reference==null) return null;
        String issue="MAPPER_PARAMETER_MAP_REQUIRED";
        Node mapping=fragments.resolve(reference,namespace,query.legacy(),"parameter/");
        // Dynamic statements can replace the declared parameter map at runtime.
        if (mapping==null || !template.staticContent() || mapping.children.isEmpty() ||
                mapping.children.size()>4096 || reference.contains("$"))
            throw new TemplatePaths.Unresolved(issue,query.start);
        boolean legacy=query.legacy();
        String type=mapping.attributes.get(legacy?"class":"type");
        String parameter=query.attributes.get(legacy?"parameterClass":"parameterType");
        if (type==null || type.isEmpty() || type.contains("$") || parameter!=null && !parameter.equals(type) ||
                mapping.attributes.size()!=2) throw new TemplatePaths.Unresolved(issue,query.start);
        boolean procedure=callable(query);
        List<String> declared=new ArrayList<>(mapping.children.size());
        for (Node entry:mapping.children) {
            String property=entry.attributes.get("property");
            String mode=entry.attributes.getOrDefault("mode","IN");
            boolean scale=entry.attributes.containsKey("numericScale");
            // Reuse the inline handler contract. Only static MyBatis calls
            // can supply output modes and a decimal scale via parameterMap.
            if (!"parameter".equals(entry.name) || !entry.children.isEmpty() || !MapperBindings.property(property) ||
                    (!procedure || legacy) && (!"IN".equals(mode) || scale) ||
                    entry.attributes.size()!=4+(entry.attributes.containsKey("mode")?1:0)+(scale?1:0))
                throw new TemplatePaths.Unresolved(issue,query.start);
            StringBuilder contract=new StringBuilder(property);
            for (String key:Arrays.asList("javaType","jdbcType","typeHandler","mode","numericScale")) {
                String value=entry.attributes.get(key);
                if (value==null && (key.equals("mode") || key.equals("numericScale"))) continue;
                if (value==null || value.isEmpty() || value.length()>512 || value.indexOf(',')>=0 ||
                        value.indexOf('$')>=0 || value.indexOf('=')>=0 || !value.equals(value.trim()))
                    throw new TemplatePaths.Unresolved(issue,query.start);
                String option=legacy && key.equals("typeHandler")?"handler":key;
                contract.append(',').append(option).append('=').append(value);
            }
            declared.add(contract.toString());
        }
        return declared;
    }

    private static boolean requestsKeyOutput(Node query) {
        return query.attributes.containsKey("keyProperty") || query.attributes.containsKey("keyColumn") ||
                "true".equalsIgnoreCase(query.attributes.get("useGeneratedKeys"));
    }

    private static boolean callable(Node query) {
        return query.legacy()?query.name.equals("procedure"):
                !query.name.equals("sql") && "CALLABLE".equals(query.attributes.get("statementType"));
    }

    private UnitPlan planQuery(Node query,String namespace,Fragments fragments,DialectProfile from,
                              DialectProfile to,SqlEngine engine,java.util.function.Consumer<MapperSymbol> symbols,
                              List<String> rendered,Inputs inputs,Map<String,BindContract> generatedKeys,
                              boolean verifyDriver,PathEdits patches) throws TemplatePaths.Unresolved {
        TemplatePaths template=template(query,namespace,fragments,engine,inputs,false);
        Set<SqlPlan.Feature> features=patches.features;
        Set<String> shapes=patches.shapes;
        List<List<XmlText>> variants=template.expand(query);
        patches.includedVendorTests.addAll(template.includedVendorTests);
        if (variants.isEmpty()) throw new TemplatePaths.Unresolved("TEMPLATE_PATH_PROOF_REQUIRED",query.start);
        boolean legacy=query.legacy();
        String ownerId=query.attributes.get("id");
        String statement=qualifiedId(namespace,ownerId,legacy);
        Map<String,String> sources=legacy || generatedKeys.isEmpty()?Collections.emptyMap():
                MapperBindings.generatedSources(inputs.outputAliases(statement),generatedKeys.keySet(),query.start);
        List<String> declared=declaredInputs(query,namespace,fragments,template);
        if (legacy && query.attributes.values().stream().anyMatch(value->value.contains("$")))
            throw new TemplatePaths.Unresolved("IBATIS_BIND_CONTRACT_REQUIRED",query.start);
        SqlEngine statementEngine=legacy?engine.reserveHashMarker():engine;
        long candidateUnits=0;
        UnitPlan blocked=null;
        for (int row=0;row<variants.size();row++) {
            SqlEngine.checkAnalysisCancellation();
            TemplatePaths.PathText path;
            try {
                path=template.render(variants,row,source,query.start);
                if (path.sql.trim().isEmpty()) throw new TemplatePaths.Unresolved("EMPTY_TEMPLATE_STATEMENT",query.start);
            } catch (TemplatePaths.Unresolved invalid) {
                blocked=UnitPlan.primaryFailure(blocked,invalid.diagnostic(query,fragments));
                if ("TEMPLATE_VARIANT_LIMIT".equals(invalid.getMessage()) ||
                        invalid.getMessage().endsWith("INTERNAL_FAILURE")) break;
                continue;
            }
            String sql=path.sql;
            List<TextEdit> edits;
            MapperBindings bindings=null;
            try {
                if (legacy) path.verifyNormalization(from);
                if (declared!=null || callable(query) || MapperBindings.firstMarker(sql,legacy)>=0) {
                    bindings=new MapperBindings(sql,from,legacy,callable(query),declared);
                }
                SqlPlan plan=bindings==null?statementEngine.planPrepared(sql,from,to,Collections.emptyList()):
                        bindings.planPath(path,namespace,ownerId,inputs,symbols,generatedKeys,sources,statementEngine,from,to);
                patches.observe(plan);
                if (!plan.diagnostic.isEmpty()) {
                    int at=bindings==null?plan.offset:bindings.original(plan.offset);
                    String code=plan.diagnostic;
                    if (bindings!=null) {
                        if (bindings.types.contains(null) && plan.valueFlow.isEmpty() && code.equals("BIND_TYPE_AND_NULLABILITY_REQUIRED"))
                            code="FRAMEWORK_BIND_CONTRACT_REQUIRED";
                    }
                    UnitPlan issue=path.problem(query,at,code,plan.subject,plan.valueFlow,fragments);
                    blocked=UnitPlan.primaryFailure(blocked,issue);
                    if (code.endsWith("INTERNAL_FAILURE")) break;
                    continue;
                }
                if (!legacy && !callable(query) &&
                        (annotationCommand!=null || plan.features.contains(SqlPlan.Feature.DML))) {
                    Command command=annotationCommand!=null?annotationCommand:new Command(query.name,
                            "true".equalsIgnoreCase(query.attributes.get("affectData")),Collections.emptySet());
                    command.verify(plan);
                    if (plan.features.contains(SqlPlan.Feature.DML) && plan.resultColumnCount()>0 && requestsKeyOutput(query))
                        throw new TemplatePaths.Unresolved("MAPPER_DML_EXECUTION_CONTRACT_REQUIRED",0);
                }
                verifyResultMapping(query,namespace,fragments,plan);
                if (verifyDriver) {
                    if (!plan.verifiesGeneratedKey(query.attributes.get("keyColumn")) ||
                            inputs.generatedKeyConflict(statement,query.attributes.get("keyProperty"),plan))
                        throw new TemplatePaths.Unresolved("GENERATED_KEY_DRIVER_CONTRACT_REQUIRED",0);
                }
                if (bindings==null) MapperBindings.verifyUnbound(plan,legacy);
                edits=bindings==null?plan.edits:bindings.verify(plan,to,engine.limits.maxFileBytes);
            } catch (TemplatePaths.Unresolved failure) {
                if ("CANCELLED".equals(failure.getMessage())) throw failure;
                UnitPlan issue=path.problem(query,failure.offset,failure.getMessage(),failure.subject,failure.flow,fragments);
                blocked=UnitPlan.primaryFailure(blocked,issue);
                if (failure.getMessage().endsWith("INTERNAL_FAILURE")) break;
                continue;
            }
            // Continue collecting independent evidence. Once a variant fails
            // there is no complete vote for this statement's shared patches.
            if (blocked!=null) continue;
            TextEdit.Preview candidate=new TextEdit.Preview(path.sql,engine.limits.maxFileBytes);
            try {
                patches.merge(path,edits,candidate);
            } catch (TemplatePaths.Unresolved issue) {
                if ("CANCELLED".equals(issue.getMessage())) throw issue;
                blocked=path.problem(query,issue.offset,issue.getMessage(),"","",fragments);
                if (issue.getMessage().endsWith("INTERNAL_FAILURE")) break;
                continue;
            }
            candidateUnits+=candidate.length();
            if (candidateUnits>engine.limits.maxFileBytes)
                throw new TemplatePaths.Unresolved("TEMPLATE_VARIANT_LIMIT",query.start);
            if (candidate.oversized()) throw new TemplatePaths.Unresolved("PATCH_SIZE_LIMIT",query.start);
            rendered.add(renderContract(candidate.finish(),path,bindings));
        }
        if (blocked!=null) return blocked.withFeatures(features,shapes).withPaths(variants.size());
        List<TextEdit> edits;
        try { edits=patches.finish(); }
        catch (TemplatePaths.Unresolved issue) {
            if ("CANCELLED".equals(issue.getMessage())) throw issue;
            return issue.diagnostic(query,fragments).withFeatures(features,shapes).withPaths(variants.size());
        }
        return new UnitPlan(query.attributes.getOrDefault("id",""),query.start,"",edits).withFeatures(features,shapes).withPaths(variants.size());
    }

    /** One patch per local fragment. A missing vote, external reader or failed render protects the connected group. */
    private interface ContainerCheck { void run() throws XMLStreamException; }

    private final class PendingMapper {
        final String path;
        final Map<Node,Integer> indexes=new IdentityHashMap<>();
        final List<UnitPlan> units;
        final SharedEdits shared;
        final Map<Node,Map<String,String>> routed;
        final int limit;
        final ContainerCheck check;
        boolean failed;
        PendingMapper(List<UnitPlan> units,SharedEdits shared,Map<Node,Map<String,String>> routed,
                      int limit,ContainerCheck check) {
            this.units=units;
            this.shared=shared;
            this.routed=routed;
            this.limit=limit;
            this.check=check;
            path=shared.catalog.documents.get(source);
            for (int i=0;i<queries.size();i++) indexes.put(queries.get(i),i);
        }
        UnitPlan unit(Node node) { return units.get(indexes.get(node)); }
        boolean compatible(Node owner,PendingMapper file,Node reader) {
            StatementOrigin a=shared.scoped.get(owner),b=file.shared.scoped.get(reader);
            return file.path!=null && file.unit(reader).diagnostic.isEmpty() && a!=null && b!=null &&
                    a.diagnostic.isEmpty() && b.diagnostic.isEmpty() && a.engine!=null && a.engine==b.engine &&
                    a.dialect!=null && b.dialect!=null && a.dialect.contextId().equals(b.dialect.contextId());
        }
        void accept(Node owner,List<TextEdit> edits) {
            UnitPlan old=unit(owner);
            units.set(indexes.get(owner),new UnitPlan(old.id,old.offset,"",edits,"","",0)
                    .coupled("fragment-"+owner.start));
        }
        void connectLocal(Map<Node,List<Node>> links) {
            for (int i=shared.linked.nextSetBit(0);i>=0;i=shared.linked.nextSetBit(i+1)) {
                SqlEngine.checkAnalysisCancellation();
                int root=shared.root(i);
                if (i==root) continue;
                Node a=queries.get(root),b=queries.get(i);
                links.computeIfAbsent(a,k->new ArrayList<>()).add(b);
                links.computeIfAbsent(b,k->new ArrayList<>()).add(a);
            }
        }
        void reject(Node node) { reject(node,"SHARED_FRAGMENT_REFERENCES_REQUIRED"); }
        void reject(Node node,String diagnostic) {
            UnitPlan old=unit(node);
            if (old.diagnostic.isEmpty()) units.set(indexes.get(node),old.revised(old.offset,
                    diagnostic,Collections.emptyList(),old.sqlUnits));
        }
        void prepare(Fragments catalog) {
            SqlEngine.checkAnalysisCancellation();
            try {
                routed.keySet().removeIf(attribute->{
                    Node root=attribute;
                    while (root.parent!=null && root.parent.parent!=null) root=root.parent;
                    return indexes.containsKey(root) && !unit(root).diagnostic.isEmpty();
                });
                MapperXml target=verifyStructure(units,routed,limit);
                if (target==null) target=MapperXml.this;
                catalog.previews.put(MapperXml.this,target);
                for (int i=0;i<queries.size();i++) if (queries.get(i).name.equals("sql"))
                    catalog.overrides.put(queries.get(i),target.queries.get(i));
            } catch (XMLStreamException malformed) { fail(policyCode(malformed),null); }
            catch (java.util.concurrent.CancellationException cancelled) { throw cancelled; }
            catch (RuntimeException defect) { fail("",defect); }
        }
        void verify() {
            SqlEngine.checkAnalysisCancellation();
            if (failed) return;
            try {
                check.run();
                shared.protectFailures();
            } catch (XMLStreamException malformed) { fail(policyCode(malformed),null); }
            catch (java.util.concurrent.CancellationException cancelled) { throw cancelled; }
            catch (RuntimeException defect) { fail("",defect); }
        }
        private void fail(String code,RuntimeException defect) {
            failed=true;
            for (int i=0;i<units.size();i++) {
                UnitPlan unit=units.get(i);
                if (!unit.diagnostic.endsWith("INTERNAL_FAILURE"))
                    units.set(i,defect==null?unit.revised(unit.offset,code,Collections.emptyList(),unit.sqlUnits):
                            internalFailure(queries.get(i),defect));
            }
        }
    }

    private final class SharedEdits {
        final List<UnitPlan> units;
        final Fragments catalog;
        final Map<Node,StatementOrigin> scoped;
        final String namespace;
        // Only connected components matter for rollback and grouping. A shared
        // dependency reached through many includes must not retain every edge.
        final int[] parents;
        final BitSet linked=new BitSet();
        final BitSet rejected=new BitSet();
        private int visits;
        private final Fragments.Traversal traversal=new Fragments.Traversal();
        private final BitSet limited=new BitSet();

        private void checkpoint() {
            if ((visits++&255)==0) SqlEngine.checkAnalysisCancellation();
        }

        private int root(int index) {
            int root=index;
            while (parents[root]>=0) root=parents[root];
            while (index!=root) {
                int next=parents[index];
                parents[index]=root;
                index=next;
            }
            return root;
        }

        private void connect(int left,int right) {
            linked.set(left);
            linked.set(right);
            int a=root(left),b=root(right);
            if (a==b) return;
            if (parents[a]>parents[b]) { int swap=a; a=b; b=swap; }
            parents[a]+=parents[b];
            parents[b]=a;
        }

        SharedEdits(List<UnitPlan> units,Fragments catalog,Map<Node,StatementOrigin> scoped,String namespace) {
            this.units=units;
            parents=new int[units.size()];
            Arrays.fill(parents,-1);
            this.catalog=catalog;
            this.scoped=scoped;
            this.namespace=namespace;
        }

        // The session reuses an engine only for the same schema and
        // object mappings. A selector alone is neither proof nor conflict.
        private boolean sharesOrigin(int owner,Node reader) {
            StatementOrigin a=scoped.get(queries.get(owner)),b=scoped.get(reader);
            return a!=null && b!=null && a.diagnostic.isEmpty() && b.diagnostic.isEmpty() &&
                    a.engine!=null && a.engine==b.engine && a.dialect!=null && b.dialect!=null &&
                    a.dialect.contextId().equals(b.dialect.contextId());
        }

        /** A fragment may be reached via other fragments. Only executable statements
         * vote on the patch. Every intermediate owner shares its failure boundary. */
        private Set<Node> consumers(int owner,Map<Node,Integer> indexes) {
            Set<Node> consumers=new HashSet<>();
            Set<Integer> seen=new HashSet<>();
            Deque<Integer> pending=new ArrayDeque<>();
            seen.add(owner);
            pending.add(owner);
            traversal.begin();
            while (!pending.isEmpty()) {
                int index=pending.removeFirst();
                checkpoint();
                Node definition=queries.get(index);
                String local=definition.attributes.get("id");
                String id=qualifiedId(namespace,local,definition.legacy());
                String key=Fragments.key(definition.legacy(),id);
                if (catalog.definitions.get(key)!=definition || !sharesOrigin(owner,definition) ||
                        !units.get(index).diagnostic.isEmpty()) rejected.set(owner);
                Set<Node> readers=catalog.consumersOf(definition,key,traversal);
                if (readers==null) {
                    rejected.set(owner);
                    limited.set(owner);
                    return consumers;
                }
                if (readers.isEmpty()) rejected.set(owner);
                for (Node reader:readers) {
                    checkpoint();
                    Integer parent=indexes.get(reader);
                    if (parent==null || !reader.name.equals("sql")) {
                        consumers.add(reader);
                        continue;
                    }
                    connect(index,parent);
                    if (seen.add(parent)) pending.add(parent);
                }
            }
            return consumers;
        }

        void reconcile(Map<Node,Map<String,String>> routed) {
            Map<Integer,Fragments.FragmentChange> proposals=new LinkedHashMap<>();
            NavigableMap<Integer,Integer> owners=new TreeMap<>();
            Map<Node,Integer> indexes=new IdentityHashMap<>();
            for (int i=0;i<queries.size();i++) {
                checkpoint();
                Node query=queries.get(i);
                indexes.put(query,i);
                if (query.name.equals("sql")) owners.put(query.start,i);
            }
            if (owners.isEmpty()) return;
            for (int i=0;i<queries.size();i++) {
                checkpoint();
                Node query=queries.get(i);
                UnitPlan unit=units.get(i);
                if (unit.edits.isEmpty()) continue;
                List<TextEdit> local=new ArrayList<>();
                Map<Integer,List<TextEdit>> shared=new LinkedHashMap<>();
                for (TextEdit edit:unit.edits) {
                    if (edit.range.start>=query.start && edit.range.end<=query.end) { local.add(edit); continue; }
                    Map.Entry<Integer,Integer> entry=owners.floorEntry(edit.range.start);
                    if (entry==null || edit.range.end>queries.get(entry.getValue()).end) {
                        rejected.set(i);
                        continue;
                    }
                    int owner=entry.getValue();
                    connect(i,owner);
                    shared.computeIfAbsent(owner,k->new ArrayList<>()).add(edit);
                }
                shared.forEach((owner,edits)->proposals.computeIfAbsent(owner,k->new Fragments.FragmentChange())
                        .add(query,edits));
                if (local.size()!=unit.edits.size())
                    units.set(i,unit.revised(unit.offset,"",local,unit.sqlUnits));
            }
            for (Map.Entry<Integer,Fragments.FragmentChange> group:proposals.entrySet()) {
                Fragments.FragmentChange change=group.getValue();
                int owner=group.getKey();
                UnitPlan fragment=units.get(owner);
                Set<Node> readers=consumers(owner,indexes);
                if (!rejected.get(owner) && catalog.writable.get(source)==MapperXml.this &&
                        readers.stream().anyMatch(reader->catalog.files.containsKey(reader) && !indexes.containsKey(reader))) {
                    catalog.propose(queries.get(owner),change);
                    continue;
                }
                boolean safe=fragment.availableFragment() && !catalog.uncertain(queries.get(owner).legacy()) && !rejected.get(owner) && !change.conflict;
                for (Node consumer:change.callers) {
                    checkpoint();
                    if (!readers.remove(consumer) || !sharesOrigin(owner,consumer)) safe=false;
                }
                for (Node reader:readers) {
                    checkpoint();
                    Integer index=indexes.get(reader);
                    if (index==null || reader.name.equals("sql") || units.get(index).inactiveVendor || units.get(index).alreadyTarget) continue;
                    connect(index,owner);
                }
                if (!readers.isEmpty() || !safe) rejected.set(owner);
                else units.set(owner,new UnitPlan(fragment.id,fragment.offset,"",change.edits,"","",0));
            }
            // A rejected shared proposal never enters the XML preview.
            // Keep the original attributes in the verification contract too.
            if (!rejected.isEmpty()) routed.keySet().removeIf(node->{
                Node owner=node;
                while (owner.parent!=null && owner.parent.parent!=null) owner=owner.parent;
                Integer index=indexes.get(owner);
                return index!=null && owner.name.equals("sql") && rejected.get(index);
            });
        }

        void protectFailures() {
            linked.or(rejected);
            if (linked.isEmpty()) return;
            BitSet failed=new BitSet(),exhausted=new BitSet();
            for (int i=limited.nextSetBit(0);i>=0;i=limited.nextSetBit(i+1)) exhausted.set(root(i));
            for (int i=linked.nextSetBit(0);i>=0;i=linked.nextSetBit(i+1)) {
                checkpoint();
                if (rejected.get(i) || !units.get(i).diagnostic.isEmpty()) failed.set(root(i));
            }
            // Iterate in source order so the group ID is independent of union order.
            Map<Integer,String> groups=new HashMap<>();
            for (int i=linked.nextSetBit(0);i>=0;i=linked.nextSetBit(i+1)) {
                checkpoint();
                int component=root(i);
                UnitPlan unit=units.get(i);
                if (failed.get(component)) {
                    if (unit.diagnostic.isEmpty() || unit.diagnostic.equals("TEMPLATE_RENDER_CHANGED"))
                        units.set(i,unit.revised(unit.offset,exhausted.get(component)?
                                "REFERENCE_FLOW_LIMIT":"SHARED_FRAGMENT_REFERENCES_REQUIRED",
                                Collections.emptyList(),unit.sqlUnits));
                } else {
                    String group=groups.get(component);
                    if (group==null) {
                        group=Integer.toString(queries.get(i).start);
                        groups.put(component,group);
                    }
                    units.set(i,unit.coupled(group));
                }
            }
        }
    }

    // The selected key and the DML share a decision, but the inventory
    // contains two SQL statements even if either one fails validation.
    private static UnitPlan countSelectedKey(UnitPlan owner,Node key) {
        return key==null || owner.sqlUnits<0?owner:
                owner.revised(owner.offset,owner.diagnostic,owner.edits,owner.sqlUnits+1);
    }

    private static UnitPlan reviewUnit(Node query,String id,String reason) {
        if (query.name.equals("sql"))
            return UnitPlan.fragment(id,query.start).revised(query.start,reason,Collections.emptyList(),0);
        // Selection did not run. Counting the DML alone would publish a
        // complete denominator while the number of executable keys is unknown.
        boolean unknown=query.children.stream().anyMatch(child->child.name.equals("selectKey"));
        return new UnitPlan(id,query.start,reason,Collections.emptyList(),"","",unknown?-1:1);
    }

    private static UnitPlan internalFailure(Node query,RuntimeException defect) {
        if (defect instanceof java.util.concurrent.CancellationException) throw defect;
        return new UnitPlan(query.attributes.getOrDefault("id",""),query.start,"MAPPER_INTERNAL_FAILURE",
                Collections.emptyList(),SqlPlan.defectSignature(defect),"",-1);
    }

    private static String renderContract(String sql,TemplatePaths.PathText path,MapperBindings bindings)
            throws TemplatePaths.Unresolved {
        return bindings==null?hash(sql):hash(sql)+bindings.scopeHash(path);
    }

    private static String hash(String text) {
        return FileInput.hash(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private void verifyContainer(List<UnitPlan> findings,Map<Node,List<String>> expectedSql,Map<Node,List<String>> expectedKeys,
                                 String namespace,Fragments catalog,
                                 SqlEngine engine,Inputs inputs,Map<Node,Map<String,String>> routed,DialectProfile dialect,
                                 Map<Node,StatementOrigin> scoped) throws XMLStreamException {
        if (expectedSql.isEmpty() && expectedKeys.isEmpty()) return;
        MapperXml target=catalog.previews.get(this);
        if (target==null) target=verifyStructure(findings,routed,engine.limits.maxFileBytes);
        if (target==null) target=this;
        Map<Node,Node> replacements=new IdentityHashMap<>();
        for (int i=0;i<queries.size();i++) if (queries.get(i).name.equals("sql"))
            replacements.put(queries.get(i),target.queries.get(i));
        for (int i=0;i<elements.size();i++) if ("parameterMap".equals(elements.get(i).name))
            replacements.put(elements.get(i),target.elements.get(i));
        Fragments verifiedFragments=new Fragments(catalog,replacements);
        Set<String> duplicateVariants=new HashSet<>();
        Map<String,Map<String,Node>> targetVariants=target.statementVariants(duplicateVariants);
        for (int i=0;i<queries.size();i++) {
            Node original=queries.get(i);
            if (!findings.get(i).diagnostic.isEmpty()) continue;
            List<String> expected=expectedSql.get(original);
            List<String> expectedKey=expectedKeys.get(original);
            if (expected==null) {
                if (expectedKey!=null) findings.set(i,findings.get(i).revised(original.start,
                        "SELECT_KEY_RENDER_CHANGED",Collections.emptyList(),findings.get(i).sqlUnits));
                continue;
            }
            SqlEngine.checkAnalysisCancellation();
            String problem="";
            try {
                // Local definitions must come from the independently parsed candidate.
                Node selected=target.queries.get(i);
                String id=original.attributes.get("id");
                boolean legacy=selected.legacy();
                DatabaseIds ids=legacy?null:inputs.databaseIds(namespace.isEmpty()?id:namespace+"."+id);
                if (ids!=null) {
                    Map<String,Node> choices=targetVariants.get(id);
                    if (choices==null || duplicateVariants.contains(id) ||
                            choices.getOrDefault(ids.target,choices.get(null))!=selected)
                        throw new TemplatePaths.Unresolved("DATABASE_ID_TARGET_SELECTION_CHANGED",original.start);
                }
                StatementOrigin origin=scoped.get(original);
                if (origin==null || origin.engine==null || !origin.diagnostic.isEmpty())
                    throw new TemplatePaths.Unresolved("SOURCE_PROFILE_CONFLICT",original.start);
                TemplatePaths template=template(selected,namespace,verifiedFragments,origin.engine,inputs,true);
                List<List<XmlText>> paths=template.expand(selected);
                if (!sameRender(template,paths,expected,target.source,selected,dialect,legacy,callable(selected),
                        declaredInputs(selected,namespace,verifiedFragments,template)))
                    throw new TemplatePaths.Unresolved("TEMPLATE_RENDER_CHANGED",selected.start);
                Node key=selectKey(selected,ids,true);
                if ((expectedKey==null)!=(key==null)) problem="SELECT_KEY_RENDER_CHANGED";
                else if (key!=null) {
                    TemplatePaths keyTemplate=template(selected,namespace,verifiedFragments,origin.engine,inputs,true);
                    List<List<XmlText>> keyVariants=keyTemplate.expand(key);
                    Node sourceKey=selectKey(original,ids,false);
                    if (sourceKey==null || original.children.indexOf(sourceKey)!=selected.children.indexOf(key) ||
                            keyBefore(original,sourceKey)!=keyBefore(selected,key) ||
                            !sameRender(keyTemplate,keyVariants,expectedKey,target.source,key,dialect,legacy,false,null))
                        problem="SELECT_KEY_RENDER_CHANGED";
                }
            } catch (TemplatePaths.Unresolved issue) {
                if ("CANCELLED".equals(issue.getMessage())) throw new java.util.concurrent.CancellationException();
                problem=issue.getMessage();
            } catch (RuntimeException defect) {
                findings.set(i,internalFailure(original,defect));
                continue;
            }
            if (!problem.isEmpty()) findings.set(i,findings.get(i).revised(original.start,problem,Collections.emptyList(),findings.get(i).sqlUnits));
        }
    }

    private static boolean sameRender(TemplatePaths template,List<List<XmlText>> paths,List<String> expected,
                                      String source,Node node,DialectProfile dialect,boolean legacy,boolean callable,
                                      List<String> declared)
            throws TemplatePaths.Unresolved {
        if (paths.size()!=expected.size()) return false;
        for (int i=0;i<paths.size();i++) {
            SqlEngine.checkAnalysisCancellation();
            TemplatePaths.PathText actual=template.render(paths,i,source,node.start);
            if (legacy) actual.verifyNormalization(dialect);
            MapperBindings slots=declared!=null || callable || MapperBindings.firstMarker(actual.sql,legacy)>=0?
                    new MapperBindings(actual.sql,dialect,legacy,callable,declared):null;
            if (!expected.get(i).equals(renderContract(actual.sql,actual,slots))) return false;
        }
        return true;
    }

    private static Node selectKey(Node query,DatabaseIds ids,boolean target) throws TemplatePaths.Unresolved {
        // MyBatis registers the vendor key first and uses the default only if no key was registered.
        Map<String,Node> choices=null;
        for (Node child:query.children) if (child.name.equals("selectKey")) {
            if (choices==null) choices=new HashMap<>();
            String vendor=child.attributes.get("databaseId");
            if (vendor!=null && (ids==null || !safeDatabaseId(vendor)) || choices.putIfAbsent(vendor,child)!=null)
                throw new TemplatePaths.Unresolved("SELECT_KEY_SELECTION_REQUIRED",child.start);
        }
        if (choices==null) return null;
        String vendor=ids==null?null:target?ids.target:ids.source;
        Node result=choices.getOrDefault(vendor,choices.get(null));
        if (!target && ids!=null && !ids.source.equals(ids.target) && choices.containsKey(ids.target))
            throw new TemplatePaths.Unresolved("DATABASE_ID_BRANCH_CONFLICT",choices.get(ids.target).start);
        if (result==null || query.legacy() && (!query.name.equals("insert") ||
                result.children.stream().anyMatch(child->!child.name.equals("include")) ||
                !Arrays.asList("type","resultClass","keyProperty").containsAll(result.attributes.keySet())))
            throw new TemplatePaths.Unresolved("SELECT_KEY_SELECTION_REQUIRED",result==null?query.start:result.start);
        return result;
    }

    // A result-class is a Java type, not a case-insensitive MyBatis alias.
    // Composite mappings require their own explicit column/constructor proof.
    static String scalarGetter(String type) {
        if (MapperSymbol.primitiveResult(type) || "byte[]".equals(type) || "[B".equals(type))
            return resultGetter(type);
        return JAVA_GETTERS.get(type);
    }

    static boolean scalarResult(String type,SqlPlan plan) {
        return scalarResult(type,plan,true);
    }

    static boolean scalarResult(String type,SqlPlan plan,boolean boxed) {
        if (type==null || type.isEmpty()) return false;
        String method=scalarGetter(type);
        return method!=null && plan.diagnostic.isEmpty() && plan.resultColumnCount()==1 &&
                plan.verifiesResultRead(1,null,method,boxed && !MapperSymbol.primitiveResult(type));
    }

    private static MapperSymbol.ResultFields ormResult(Node mapping,String packages) {
        MapperSymbol.ResultFields result=new MapperSymbol.ResultFields();
        Map<String,String> fields=result.columns;
        if (mapping==null || mapping.children.isEmpty()) return null;
        Deque<Node> pending=new ArrayDeque<>();
        for (Node child:mapping.children) {
            if (mapping.localName.equals("named-native-query") &&
                    (child.localName.equals("query") || child.localName.equals("hint") || child.localName.equals("description"))) continue;
            pending.add(child);
        }
        int checked=0;
        while (!pending.isEmpty()) {
            Node node=pending.pop();
            if (!mapping.namespace.equals(node.namespace)) return null;
            String label,type="";
            switch (node.localName) {
                case "entity-result": case "constructor-result":
                    boolean constructor=node.localName.equals("constructor-result");
                    if (node.parent!=mapping || node.children.isEmpty() ||
                            node.attributes.getOrDefault(constructor?"target-class":"entity-class","").trim().isEmpty())
                        return null;
                    pending.addAll(node.children);
                    if (constructor) {
                        String target=node.attributes.get("target-class");
                        if (!packages.isEmpty() && target.indexOf('.')<0) target=packages+"."+target;
                        List<String> labels=new ArrayList<>(),types=new ArrayList<>();
                        for (Node child:node.children) {
                            if (!child.localName.equals("column") && !child.localName.equals("column-result")) return null;
                            labels.add(child.attributes.get("name"));
                            types.add(child.attributes.getOrDefault("class",""));
                        }
                        result.constructors.add(new MapperSymbol.ResultConstructor(target,labels,types));
                        continue;
                    }
                    label=node.attributes.get("discriminator-column");
                    if (label==null || label.isEmpty()) continue;
                    break;
                case "field-result":
                    if (node.parent==null || !node.parent.localName.equals("entity-result") ||
                            node.attributes.getOrDefault("name","").trim().isEmpty() || !node.children.isEmpty()) return null;
                    String entity=node.parent.attributes.get("entity-class");
                    if (entity==null) return null;
                    if (!packages.isEmpty() && entity.indexOf('.')<0) entity=packages+"."+entity;
                    if (++checked>4096 || !result.entity(entity,node.attributes.get("name"),node.attributes.get("column")))
                        return null;
                    continue;
                case "column": case "column-result":
                    if (node.parent==null || node.parent!=mapping && !node.parent.localName.equals("constructor-result") ||
                            !node.children.isEmpty()) return null;
                    label=node.attributes.get("name");
                    type=node.attributes.getOrDefault("class","");
                    if (node.attributes.containsKey("class") && scalarGetter(type)==null) return null;
                    break;
                default: return null;
            }
            if (++checked>4096 || !MapperSymbol.addResult(fields,label,type)) return null;
        }
        return checked>0?result:null;
    }

    private static final Map<String,String> JAVA_GETTERS;
    static {
        Map<String,String> getters=new LinkedHashMap<>();
        getters.put("java.lang.Byte","getByte");
        getters.put("java.lang.Short","getShort");
        getters.put("java.lang.Integer","getInt");
        getters.put("java.lang.Long","getLong");
        getters.put("java.lang.String","getString");
        getters.put("java.lang.Boolean","getBoolean");
        getters.put("java.lang.Float","getFloat");
        getters.put("java.lang.Double","getDouble");
        getters.put("java.math.BigDecimal","getBigDecimal");
        getters.put("java.time.LocalDate","getObject(java.time.LocalDate)");
        getters.put("java.time.LocalTime","getObject(java.time.LocalTime)");
        getters.put("java.time.LocalDateTime","getObject(java.time.LocalDateTime)");
        getters.put("java.sql.Date","getDate");
        getters.put("java.sql.Time","getTime");
        getters.put("java.sql.Timestamp","getTimestamp");
        JAVA_GETTERS=Collections.unmodifiableMap(getters);
    }

    static String resultGetter(String javaType) {
        if (javaType==null || javaType.isEmpty()) return null;
        if ("[B".equals(javaType)) return "getBytes";
        if (javaType.indexOf('.')>=0) return JAVA_GETTERS.get(javaType);
        switch (javaType.toLowerCase(Locale.ROOT)) {
            case "byte": case "_byte": return "getByte";
            case "short": case "_short": return "getShort";
            case "int": case "_int": case "_integer": case "integer": return "getInt";
            case "long": case "_long": return "getLong";
            case "boolean": case "_boolean": return "getBoolean";
            case "float": case "_float": return "getFloat";
            case "double": case "_double": return "getDouble";
            case "string": return "getString";
            case "decimal": case "bigdecimal": return "getBigDecimal";
            case "sql_date": return "getDate";
            case "byte[]": case "_byte[]": return "getBytes";
            default: return null;
        }
    }

    // XML aliases are case-insensitive. Fully qualified Java types are not.
    // Conversions performed by a framework handler are not plain JDBC reads.
    static String mapperResultGetter(String type,boolean legacy) {
        if (type==null || type.isEmpty()) return null;
        if ("date".equalsIgnoreCase(type) || "java.util.Date".equals(type)) return "getTimestamp(java.util.Date)";
        if (!legacy && ("biginteger".equalsIgnoreCase(type) || "java.math.BigInteger".equals(type)))
            return "getBigDecimal(java.math.BigInteger)";
        return resultGetter(type);
    }

    private static String mappedGetter(String type,boolean legacy) throws TemplatePaths.Unresolved {
        if (type==null || type.isEmpty()) return null;
        String method=mapperResultGetter(type,legacy);
        if (legacy && method!=null && method.startsWith("getObject(java.time."))
            throw new TemplatePaths.Unresolved("MAPPER_RESULT_CONTRACT_REQUIRED",0);
        if (method==null && (type.equalsIgnoreCase("java.math.BigInteger") || type.equalsIgnoreCase("java.util.Date") ||
                type.equalsIgnoreCase("biginteger") || JAVA_GETTERS.keySet().stream().anyMatch(type::equalsIgnoreCase)))
            throw new TemplatePaths.Unresolved("MAPPER_RESULT_CONTRACT_REQUIRED",0);
        return method;
    }

    private static void verifyResultMapping(Node query,String namespace,Fragments fragments,SqlPlan plan)
            throws TemplatePaths.Unresolved {
        if (!"select".equals(query.name)) return;
        String issue="MAPPER_RESULT_CONTRACT_REQUIRED";
        String reference=query.attributes.get("resultMap");
        String type=query.attributes.get(query.legacy()?"resultClass":"resultType");
        if (reference==null) {
            String method=mappedGetter(type,query.legacy());
            if ("getBytes".equals(method) || "[Ljava.lang.Byte;".equals(type)) {
                method=MapperBindings.binaryResultGetter(type,null,query.legacy());
                if (method==null) throw new TemplatePaths.Unresolved(issue,0);
            }
            if (method!=null && (plan.resultColumnCount()!=1 ||
                    !plan.verifiesResultRead(1,null,method,!type.startsWith("_"))))
                throw new TemplatePaths.Unresolved(issue,0);
            return;
        }
        if (type!=null) throw new TemplatePaths.Unresolved(issue,0);
        verifyResultTree(query,reference,namespace,fragments,plan,"",issue,
                Collections.newSetFromMap(new IdentityHashMap<Node,Boolean>()),new int[]{4096});
    }

    private static void verifyResultTree(Node owner,String reference,String namespace,Fragments fragments,
                                         SqlPlan plan,String prefix,String issue,Set<Node> active,int[] budget)
            throws TemplatePaths.Unresolved {
        if (active.size()>=64 || prefix.length()>1024 || --budget[0]<0)
            throw new TemplatePaths.Unresolved(issue,0);
        Node current=reference==null?owner:fragments.resolve(reference,namespace,owner.legacy(),"result/");
        if (current==null || !active.add(current)) throw new TemplatePaths.Unresolved(issue,0);
        if (reference!=null && current.parent!=null)
            namespace=current.parent.attributes.getOrDefault("namespace","");
        String base=current.attributes.get("extends");
        if (base!=null) verifyResultTree(current,base,namespace,fragments,plan,prefix,issue,active,budget);
        for (Node mapping:current.children) {
            if (--budget[0]<0) throw new TemplatePaths.Unresolved(issue,0);
            switch (mapping.name) {
                case "constructor":
                    for (Node arg:mapping.children) {
                        if (--budget[0]<0 || !("arg".equals(arg.name) || "idArg".equals(arg.name)))
                            throw new TemplatePaths.Unresolved(issue,0);
                        if (arg.attributes.containsKey("resultMap"))
                            verifyNestedResult(arg,namespace,fragments,plan,prefix,issue,active,budget);
                        else verifyResultField(arg,plan,prefix,issue);
                    }
                    break;
                case "association": case "collection": case "case":
                    verifyNestedResult(mapping,namespace,fragments,plan,prefix,issue,active,budget);
                    break;
                case "discriminator":
                    verifyResultField(mapping,plan,prefix,issue);
                    verifyResultTree(mapping,null,namespace,fragments,plan,prefix,issue,active,budget);
                    break;
                default: verifyResultField(mapping,plan,prefix,issue);
            }
        }
        active.remove(current);
    }

    private static void verifyNestedResult(Node mapping,String namespace,Fragments fragments,SqlPlan plan,
                                           String prefix,String issue,Set<Node> active,int[] budget)
            throws TemplatePaths.Unresolved {
        String nested=mapping.attributes.get("resultMap");
        if (mapping.attributes.containsKey("select") || mapping.attributes.containsKey("resultSet") ||
                mapping.attributes.containsKey("foreignColumn") || nested==null && mapping.children.isEmpty())
            throw new TemplatePaths.Unresolved(issue,0);
        String suffix=mapping.attributes.getOrDefault("columnPrefix","");
        if (suffix.length()>1024-prefix.length()) throw new TemplatePaths.Unresolved(issue,0);
        String effective=prefix+suffix;
        String gate=mapping.attributes.get("notNullColumn");
        if (gate!=null) {
            if (mapping.legacy() || gate.trim().isEmpty()) throw new TemplatePaths.Unresolved(issue,0);
            // MyBatis 3.5.19 treats a lone label literally and tokenizes comma lists.
            StringTokenizer labels=new StringTokenizer(gate,gate.indexOf(',')<0?"":"{}, ");
            if (!labels.hasMoreTokens()) throw new TemplatePaths.Unresolved(issue,0);
            while (labels.hasMoreTokens()) {
                if (--budget[0]<0 || !plan.verifiesResultRead(0,effective+labels.nextToken(),null,true))
                    throw new TemplatePaths.Unresolved(issue,0);
            }
        }
        verifyResultTree(mapping,nested,namespace,fragments,plan,effective,issue,active,budget);
    }

    private static void verifyResultField(Node mapping,SqlPlan plan,String prefix,String issue) throws TemplatePaths.Unresolved {
        String label=mapping.attributes.get("column");
        String position=mapping.attributes.get("columnIndex");
        if (mapping.attributes.containsKey("select") || label==null && position==null ||
                !Arrays.asList("id","result","arg","idArg","discriminator").contains(mapping.name))
            throw new TemplatePaths.Unresolved(issue,0);
        String type=mapping.attributes.getOrDefault("javaType","");
        String method=mappedGetter(type,mapping.legacy());
        String handler=mapping.attributes.get("typeHandler");
        String jdbc=mapping.attributes.get("jdbcType");
        if ("getBytes".equals(method) || "[Ljava.lang.Byte;".equals(type) ||
                handler!=null && ("VARBINARY".equals(jdbc) || "BINARY".equals(jdbc))) {
            if (handler!=null && !"VARBINARY".equals(jdbc) && !"BINARY".equals(jdbc))
                throw new TemplatePaths.Unresolved(issue,0);
            method=MapperBindings.binaryResultGetter(type,handler,mapping.legacy());
            if (method==null) throw new TemplatePaths.Unresolved(issue,0);
        } else if (handler!=null) {
            String resolved=MapperBindings.resultHandlerType(jdbc,handler,mapping.legacy());
            String actual=mappedGetter(resolved,mapping.legacy());
            if (actual==null || !type.isEmpty() && !actual.equals(method))
                throw new TemplatePaths.Unresolved(issue,0);
            method="NVARCHAR".equals(mapping.attributes.get("jdbcType"))?"getNString":actual;
        }
        if (!type.isEmpty() && method==null || position!=null && !position.matches("[1-9][0-9]{0,8}"))
            throw new TemplatePaths.Unresolved(issue,0);
        int index=position==null?0:Integer.parseInt(position);
        if (!plan.verifiesResultRead(index,label==null?null:prefix+label,method,!type.startsWith("_"),
                mapping.attributes.get("jdbcType")))
            throw new TemplatePaths.Unresolved(issue,0);
    }

    private static JDBCType keyType(Node key) throws TemplatePaths.Unresolved {
        boolean legacy=key.legacy();
        String type=key.attributes.getOrDefault(legacy?"resultClass":"resultType","");
        if (legacy && type.indexOf('.')<0 && !Arrays.asList("int","integer","long","decimal").contains(type.toLowerCase(Locale.ROOT)))
            throw new TemplatePaths.Unresolved("SELECT_KEY_RETURN_CONTRACT_REQUIRED",key.start);
        String getter=resultGetter(type);
        switch (getter==null?"":getter) {
            case "getInt": return JDBCType.INTEGER;
            case "getLong": return JDBCType.BIGINT;
            case "getBigDecimal": return JDBCType.DECIMAL;
            default: throw new TemplatePaths.Unresolved("SELECT_KEY_RETURN_CONTRACT_REQUIRED",key.start);
        }
    }

    /** A statement and its selected key query vote together on every shared source span. */
    private final class PathEdits {
        final Set<SqlPlan.Feature> features=EnumSet.noneOf(SqlPlan.Feature.class);
        final Set<String> shapes=new LinkedHashSet<>();

        void observe(SqlPlan path) {
            features.addAll(path.features);
            shapes.addAll(path.sqlShapes);
        }

        final Set<Node> includedVendorTests=new LinkedHashSet<>();
        private final Fragments catalog;
        private final Map<String,Long> bases=new IdentityHashMap<>();
        private final Map<Long,Node> owners=new HashMap<>();
        private final Map<Node,Map<Node,Map<String,String>>> foreignRoutes=new IdentityHashMap<>();
        private final Map<Node,List<TextEdit>> foreign=new LinkedHashMap<>();
        private final NavigableMap<Long,List<TextEdit>> merged=new TreeMap<>();
        private final List<List<XmlText>> variants=new ArrayList<>();
        private final List<Map<Long,Integer>> expected=new ArrayList<>();

        PathEdits(Fragments catalog) {
            this.catalog=catalog;
            bases.put(source,0L);
        }

        // A physical include may occur in different blocks of a UNION.
        // Block numbers are local to a render. Keep the profile, output
        // ordinal, type, nullability and all other evidence in the vote.
        private final Pattern outputSite=Pattern.compile("^(\\S+) BLOCK [1-9][0-9]* (?=COLUMN[S]? )");

        private String sharedSite(String contract) {
            return contract==null?null:outputSite.matcher(contract).replaceFirst("$1 SHARED ");
        }

        private List<TextEdit> sharedVotes(List<TextEdit> edits) {
            List<TextEdit> votes=new ArrayList<>(edits.size());
            for (TextEdit edit:edits) {
                String before=sharedSite(edit.sourceContract),after=sharedSite(edit.targetContract);
                votes.add(Objects.equals(before,edit.sourceContract) || Objects.equals(after,edit.targetContract)?
                        edit:edit.withEvidence(before,after));
            }
            return votes;
        }

        // Keep offsets in the rendered SQL until the caller attaches the owner document.
        void merge(TemplatePaths.PathText path,List<TextEdit> edits,TextEdit.Preview preview)
                throws TemplatePaths.Unresolved {
            Map<Long,Integer> locations=new HashMap<>();
            for (int i=0;i<edits.size();) {
                int start=edits.get(i).range.start;
                Map<Long,List<TextEdit>> atSource=new LinkedHashMap<>();
                do {
                    TextEdit edit=edits.get(i++);
                    String document=path.editDocument(edit);
                    if (document!=null && document!=source && !catalog.linkable(source,document))
                        throw new TemplatePaths.Unresolved("SHARED_FRAGMENT_EDIT_REQUIRED",start);
                    TextEdit raw=path.originalEdit(edit,document);
                    // Document identity is local to this physical consumer.
                    // Equal XML strings are not interchangeable owners.
                    long address=bases.computeIfAbsent(document,ignored->(long)bases.size()<<32)+raw.range.start;
                    if (document!=source) {
                        Node owner=catalog.owner(document,raw.range);
                        if (owner==null) throw new TemplatePaths.Unresolved("SHARED_FRAGMENT_EDIT_REQUIRED",start);
                        owners.put(address,owner);
                    }
                    atSource.computeIfAbsent(address,ignored->new ArrayList<>()).add(raw);
                    if (!preview.append(edit))
                        throw new TemplatePaths.Unresolved("TEMPLATE_EDIT_CONFLICT",start);
                } while (i<edits.size() && edits.get(i).range.start==start);
                for (Map.Entry<Long,List<TextEdit>> bundle:atSource.entrySet()) {
                    List<TextEdit> previous=merged.putIfAbsent(bundle.getKey(),bundle.getValue());
                    if (previous!=null && !UnitPlan.sameEdits(previous,bundle.getValue())) {
                        List<TextEdit> votes=sharedVotes(previous);
                        if (!UnitPlan.sameEdits(votes,sharedVotes(bundle.getValue())))
                            throw new TemplatePaths.Unresolved("TEMPLATE_EDIT_CONFLICT",start);
                        merged.put(bundle.getKey(),votes);
                    }
                    // Count a bundle once per rendered occurrence, even if an
                    // insertion and a replacement share its physical start.
                    locations.merge(bundle.getKey(),1,Integer::sum);
                }
            }
            variants.add(path.parts);
            expected.add(locations);
        }

        List<TextEdit> finish() throws TemplatePaths.Unresolved {
            if (merged.isEmpty()) return Collections.emptyList();
            for (int i=0;i<variants.size();i++) {
                Map<Long,Integer> votes=expected.get(i);
                for (XmlText part:variants.get(i)) {
                    Long base=bases.get(part.document);
                    if (base==null || part.value.isEmpty()) continue;
                    SqlEngine.checkAnalysisCancellation();
                    Span range=part.source(new Span(0,part.value.length()));
                    for (Map.Entry<Long,List<TextEdit>> bundle:merged.subMap(base+range.start,true,base+range.end,true).entrySet()) {
                        long address=bundle.getKey();
                        int at=(int)address;
                        if (at==range.end && bundle.getValue().get(0).range.end!=at) continue;
                        Integer count=votes.get(address);
                        if (count==null)
                            throw new TemplatePaths.Unresolved("TEMPLATE_EDIT_CONFLICT",base==0?at:0);
                        if (count==1) votes.remove(address);
                        else votes.put(address,count-1);
                    }
                }
                if (!votes.isEmpty()) throw new TemplatePaths.Unresolved("TEMPLATE_EDIT_CONFLICT",0);
            }
            List<TextEdit> edits=new ArrayList<>();
            for (Map.Entry<Long,List<TextEdit>> group:merged.entrySet()) {
                Node owner=owners.get(group.getKey());
                if (owner==null) edits.addAll(group.getValue());
                else foreign.computeIfAbsent(owner,ignored->new ArrayList<>()).addAll(group.getValue());
            }
            return edits;
        }
    }

    // iBATIS 2.3.4 SqlStatementParser checks direct text/CDATA siblings.
    // An include before the key is not itself a text node.
    private static boolean keyBefore(Node owner,Node key) throws TemplatePaths.Unresolved {
        if (owner.legacy()) {
            String type=key.attributes.get("type");
            if ("pre".equals(type)) return true;
            if ("post".equals(type)) return false;
            if (type==null) for (Object part:owner.content) {
                if (part==key) return true;
                if (!(part instanceof XmlText)) continue;
                String value=((XmlText)part).value;
                for (int i=0;i<value.length();i++) {
                    if ((i&4095)==0) SqlEngine.checkAnalysisCancellation();
                    if (value.charAt(i)>' ') return false;
                }
            }
        } else if ("PREPARED".equals(key.attributes.getOrDefault("statementType","PREPARED"))) {
            String order=key.attributes.getOrDefault("order","AFTER");
            if ("BEFORE".equals(order)) return true;
            if ("AFTER".equals(order)) return false;
        }
        throw new TemplatePaths.Unresolved("SELECT_KEY_EXECUTION_CONTRACT_REQUIRED",key.start);
    }

    private List<String> planKey(Node owner,Node key,DialectProfile from,DialectProfile to,
                                 SqlEngine engine,PathEdits patches,Map<String,BindContract> generated,
                                 TemplatePaths template,String namespace,Inputs inputs,
                                 java.util.function.Consumer<MapperSymbol> symbols) throws TemplatePaths.Unresolved {
        boolean before=keyBefore(owner,key);
        String names=key.attributes.getOrDefault("keyProperty","");
        if (owner.legacy() && names.indexOf(',')>=0)
            throw new TemplatePaths.Unresolved("SELECT_KEY_RETURN_CONTRACT_REQUIRED",key.start);
        NavigableSet<String> assigned=new TreeSet<>();
        List<String> outputs=new ArrayList<>();
        int start=0;
        while (true) {
            if ((outputs.size()&255)==0) SqlEngine.checkAnalysisCancellation();
            if (outputs.size()>=SqlEngine.MAX_KEY_COLUMNS)
                throw new TemplatePaths.Unresolved("TOKEN_LIMIT",key.start);
            int comma=names.indexOf(',',start);
            String property=names.substring(start,comma<0?names.length():comma);
            if (!MapperBindings.property(property) || (comma>=0 || start>0) && property.indexOf('.')>=0 &&
                    !key.attributes.containsKey("keyColumn"))
                throw new TemplatePaths.Unresolved("SELECT_KEY_EXECUTION_CONTRACT_REQUIRED",key.start);
            String ownerId=owner.attributes.get("id");
            if (!owner.legacy() && inputs.readOnlyOutput(namespace.isEmpty()?ownerId:namespace+"."+ownerId,property))
                throw new TemplatePaths.Unresolved("MAPPER_OUTPUT_READ_ONLY",key.start);
            MapperBindings.registerOutput(assigned,property,key.start);
            outputs.add(property);
            if (comma<0) break;
            start=comma+1;
        }
        String statement=owner.attributes.get("id");
        statement=qualifiedId(namespace,statement,owner.legacy());
        if (!owner.legacy()) MapperBindings.verifyAliases(inputs.outputAliases(statement),assigned,key.start);
        String[] properties=outputs.toArray(new String[outputs.size()]);
        List<List<XmlText>> variants=template.expand(key);
        patches.includedVendorTests.addAll(template.includedVendorTests);
        if (variants.isEmpty()) throw new TemplatePaths.Unresolved("SELECT_KEY_SELECTION_REQUIRED",key.start);
        List<String> rendered=new ArrayList<>();
        long candidateUnits=0;
        for (int row=0;row<variants.size();row++) {
            SqlEngine.checkAnalysisCancellation();
            TemplatePaths.PathText sql=template.render(variants,row,source,key.start);
            MapperBindings bindings=null;
            List<TextEdit> changes;
            try {
                if (owner.legacy()) sql.verifyNormalization(from);
                if (MapperBindings.firstMarker(sql.sql,owner.legacy())>=0) {
                    bindings=new MapperBindings(sql.sql,from,owner.legacy(),false);
                    bindings.checkInputs(sql,namespace,owner.attributes.get("id"),inputs,(slot,symbol)->symbols.accept(symbol),Collections.emptyMap(),Collections.emptyMap());
                }
            } catch (TemplatePaths.Unresolved issue) {
                throw issue.at(sql.original(issue.offset,key.start));
            }
            SqlPlan planned=planKeyPath(key,from,to,engine,properties,sql,bindings);
            patches.observe(planned);
            try {
                if (bindings==null) {
                    MapperBindings.verifyUnbound(planned,owner.legacy());
                    changes=planned.edits;
                } else changes=bindings.verify(planned,to,engine.limits.maxFileBytes);
            } catch (TemplatePaths.Unresolved issue) {
                throw issue.at(sql.original(issue.offset,key.start));
            }
            if (planned.generatedKeys.size()!=properties.length)
                throw new TemplatePaths.Unresolved("SELECT_KEY_RETURN_CONTRACT_REQUIRED",key.start);
            for (int i=0;i<properties.length;i++) {
                BindContract branch=planned.generatedKeys.get(i);
                if (!owner.legacy() && inputs.outputTypeConflict(statement,properties[i],branch.jdbc))
                    throw new TemplatePaths.Unresolved("MAPPER_OUTPUT_TYPE_CONFLICT",key.start);
                if (!before) continue;
                BindContract prior=generated.get(properties[i]);
                BindContract combined=prior==null?branch:prior.union(branch);
                if (combined==null) throw new TemplatePaths.Unresolved("SELECT_KEY_RETURN_CONTRACT_REQUIRED",key.start);
                generated.put(properties[i],combined);
            }
            TextEdit.Preview candidate=new TextEdit.Preview(sql.sql,engine.limits.maxFileBytes);
            try {
                patches.merge(sql,changes,candidate);
            } catch (TemplatePaths.Unresolved issue) {
                throw issue.at(sql.original(issue.offset,key.start));
            }
            candidateUnits+=candidate.length();
            if (candidateUnits>engine.limits.maxFileBytes)
                throw new TemplatePaths.Unresolved("TEMPLATE_VARIANT_LIMIT",key.start);
            if (candidate.oversized()) throw new TemplatePaths.Unresolved("PATCH_SIZE_LIMIT",key.start);
            rendered.add(renderContract(candidate.finish(),sql,bindings));
        }
        return rendered;
    }

    private SqlPlan planKeyPath(Node key,DialectProfile from,DialectProfile to,SqlEngine engine,
                                String[] properties,TemplatePaths.PathText sql,MapperBindings bindings)
            throws TemplatePaths.Unresolved {
        String label=key.attributes.get("keyColumn");
        JDBCType keyJdbc=null;
        List<String> columns;
        if (properties.length==1) {
            keyJdbc=keyType(key);
            columns=Collections.singletonList(label);
        } else {
            String type=key.attributes.getOrDefault("resultType","");
            String[] labels=label==null?properties:label.split(",",properties.length+1);
            if (labels.length!=properties.length || !("map".equalsIgnoreCase(type) || "hashmap".equalsIgnoreCase(type) ||
                    "java.util.Map".equals(type) || "java.util.HashMap".equals(type)))
                throw new TemplatePaths.Unresolved("SELECT_KEY_RETURN_CONTRACT_REQUIRED",key.start);
            for (String name:labels) if (!MapperBindings.property(name) || name.indexOf('.')>=0)
                throw new TemplatePaths.Unresolved("SELECT_KEY_RETURN_CONTRACT_REQUIRED",key.start);
            columns=Arrays.asList(labels);
        }
        SqlPlan planned=bindings!=null?engine.planBoundSelectKey(bindings.sql,from,to,bindings.inputContracts(),keyJdbc,columns):
                keyJdbc==null?engine.planSelectKey(sql.sql,from,to,columns):engine.planSelectKey(sql.sql,from,to,keyJdbc,label);
        if (!planned.diagnostic.isEmpty()) {
            int offset=bindings==null?planned.offset:bindings.original(planned.offset);
            throw new TemplatePaths.Unresolved(planned.diagnostic,sql.original(offset,key.start),planned.subject,planned.valueFlow);
        }
        return planned;
    }

    private Map<String,Map<String,Node>> statementVariants(Set<String> duplicates) {
        Map<String,Map<String,Node>> statements=new HashMap<>();
        for (Node query:queries) if (MYBATIS_STATEMENTS.contains(query.name)) {
            String id=query.attributes.get("id");
            Map<String,Node> variants=statements.computeIfAbsent(id,ignored->new HashMap<>());
            if (variants.putIfAbsent(query.attributes.get("databaseId"),query)!=null) duplicates.add(id);
        }
        return statements;
    }

    private MapperXml verifyStructure(List<UnitPlan> findings,Map<Node,Map<String,String>> routed,int limit) throws XMLStreamException {
        TextEdit.Preview revised=new TextEdit.Preview(source,limit);
        for (UnitPlan item : findings) {
            for (TextEdit edit : item.edits) {
                if (!revised.append(edit)) throw new XMLStreamException(
                        edit.matchesSource(source)?"MAPPER_OVERLAP":"MAPPER_PATCH_RANGE_CHANGED");
            }
        }
        if (revised.isEmpty()) return null;
        if (revised.oversized()) throw new XMLStreamException("PATCH_SIZE_LIMIT");
        MapperXml target=new MapperXml(revised.finish(),xmlDepth);
        if (elements.size() != target.elements.size()) throw new XMLStreamException("MAPPER_STRUCTURE_CHANGED");
        UnitPlan.Coverage coverage=UnitPlan.Coverage.of(source,target.source,findings);
        // Walk mixed content in physical order. Counting text and element
        // children separately cannot distinguish text moved past a dynamic tag.
        Deque<Object> left=new ArrayDeque<>(),right=new ArrayDeque<>();
        left.push(elements.get(0));
        right.push(target.elements.get(0));
        int visited=0;
        while (!left.isEmpty()) {
            if ((visited++&255)==0) SqlEngine.checkAnalysisCancellation();
            Object before=left.pop(),after=right.pop();
            if (before instanceof XmlText && after instanceof XmlText) {
                XmlText a=(XmlText)before,b=(XmlText)after;
                if (a.cdata!=b.cdata || !coverage.match(a.diagnosticOffset(0),a.diagnosticOffset(a.value.length()),
                        b.diagnosticOffset(0),b.diagnosticOffset(b.value.length())))
                    throw new XMLStreamException("MAPPER_STRUCTURE_CHANGED");
                continue;
            }
            if (!(before instanceof Node) || !(after instanceof Node)) throw new XMLStreamException("MAPPER_STRUCTURE_CHANGED");
            Node a=(Node)before,b=(Node)after;
            Map<String,String> attributes=a.attributes;
            Map<String,String> route=routed.get(a);
            if (route!=null) {
                attributes=new TreeMap<>(attributes);
                attributes.putAll(route);
                for (String key:route.keySet()) {
                    Span from=attribute(a,key),to=target.attribute(b,key);
                    if (from==null || to==null || !coverage.match(from.start,from.end,to.start,to.end))
                        throw new XMLStreamException("MAPPER_STRUCTURE_CHANGED");
                }
            }
            if (!a.name.equals(b.name) || !a.namespace.equals(b.namespace) || !attributes.equals(b.attributes) ||
                    a.content.size()!=b.content.size()) throw new XMLStreamException("MAPPER_STRUCTURE_CHANGED");
            for (int i=a.content.size()-1;i>=0;i--) {
                left.push(a.content.get(i));
                right.push(b.content.get(i));
            }
        }
        if (!coverage.complete()) throw new XMLStreamException("MAPPER_STRUCTURE_CHANGED");
        return target;
    }

    private void routeAttribute(Node query,DatabaseIds route,Map<Node,Map<String,String>> expected,List<TextEdit> edits)
            throws XMLStreamException,TemplatePaths.Unresolved {
        if (query.attributes.containsKey("databaseId")) {
            Span attribute=attribute(query,"databaseId");
            if (attribute==null || !attribute.in(source).equals(route.source))
                throw new TemplatePaths.Unresolved("DATABASE_ID_ATTRIBUTE_REQUIRED",query.start);
            edits.add(new TextEdit(attribute,route.source,route.target,Rule.MAPPER_DATABASE_ID.id));
            expected.put(query,Collections.singletonMap("databaseId",route.target));
        }
    }

    private List<TextEdit> databaseEdits(Node query,Node key,DatabaseIds route,Map<Node,Map<String,String>> expected,
                                         PathEdits patches)
            throws XMLStreamException,TemplatePaths.Unresolved {
        Set<Node> includedTests=patches.includedVendorTests;
        List<TextEdit> edits=new ArrayList<>();
        routeAttribute(query,route,expected,edits);
        if (key!=null) routeAttribute(key,route,expected,edits);
        Deque<Node> children=new ArrayDeque<>(query.children);
        children.addAll(includedTests);
        while (!children.isEmpty()) {
            Node node=children.removeFirst();
            if (node.name.equals("selectKey") && node!=key) continue;
            boolean included=includedTests.contains(node);
            if (!included) children.addAll(node.children);
            if (!node.name.equals("if") && !node.name.equals("when")) continue;
            String test=node.attributes.get("test");
            if (test==null || !test.contains("_databaseId")) continue;
            TemplatePaths.DatabaseTest condition=TemplatePaths.DatabaseTest.parse(test,node.start,route.source);
            MapperXml document=this;
            Node external=null;
            if (included) {
                // A fixed test against a third vendor needs no source coordinates.
                boolean relevant=false;
                for (Span literal:condition.literals) {
                    String value=literal.in(test);
                    if (value.equals(route.target) || value.equals(route.source)) { relevant=true; break; }
                }
                if (!relevant) continue;
                // Never interpret another document's offsets against this XML.
                Node fragment=node;
                while (fragment.parent!=null && fragment.parent.parent!=null) fragment=fragment.parent;
                if (fragment.parent!=elements.get(0)) {
                    document=patches.catalog.files.get(fragment);
                    if (document==null || !patches.catalog.linkable(source,document.source))
                        throw new TemplatePaths.Unresolved("SHARED_FRAGMENT_REFERENCES_REQUIRED",node.start)
                                .included(fragment,query.start);
                    external=fragment;
                }
            }
            Span span=document.attribute(node,"test");
            if (span==null) throw new TemplatePaths.Unresolved("DATABASE_ID_ATTRIBUTE_REQUIRED",node.start);
            XmlText property=document.attributeText(span);
            if (!test.equals(property.value)) throw new TemplatePaths.Unresolved("DATABASE_ID_ATTRIBUTE_REQUIRED",node.start);
            StringBuilder updated=new StringBuilder();
            int cursor=0;
            for (Span literal:condition.literals) {
                String value=literal.in(test);
                if (value.equals(route.target)) throw new TemplatePaths.Unresolved("DATABASE_ID_BRANCH_CONFLICT",node.start);
                if (!value.equals(route.source)) continue;
                if (test.charAt(literal.start-1)=='\'' && route.target.length()==1)
                    throw new TemplatePaths.Unresolved("DATABASE_ID_TEST_CONTRACT_REQUIRED",node.start);
                Span raw=property.source(literal);
                if (!route.source.equals(raw.in(document.source))) throw new TemplatePaths.Unresolved("DATABASE_ID_ATTRIBUTE_REQUIRED",node.start);
                List<TextEdit> destination=external==null?edits:
                        patches.foreign.computeIfAbsent(external,ignored->new ArrayList<>());
                destination.add(new TextEdit(raw,route.source,route.target,Rule.MAPPER_DATABASE_ID.id));
                updated.append(test,cursor,literal.start).append(route.target);
                cursor=literal.end;
            }
            if (cursor==0) continue;
            String expression=updated.append(test,cursor,test.length()).toString();
            if (condition.selected!=TemplatePaths.DatabaseTest.parse(expression,node.start,route.target).selected)
                throw new TemplatePaths.Unresolved("DATABASE_ID_BRANCH_CONFLICT",node.start);
            Map<Node,Map<String,String>> attributes=external==null?expected:
                    patches.foreignRoutes.computeIfAbsent(external,ignored->new IdentityHashMap<>());
            attributes.put(node,Collections.singletonMap("test",expression));
        }
        return edits;
    }

    Span attribute(Node node,String wanted) throws XMLStreamException {
        return attributeRanges(node,wanted).get(wanted);
    }

    // Multiple selectors on the same element share one physical tag scan.
    Map<String,Span> attributeRanges(Node node,String wanted) throws XMLStreamException {
        Map<String,Span> ranges=new HashMap<>();
        int end=tagEnd(node.start+1),offset=node.start+1+node.name.length();
        while (offset<end) {
            while (offset<end && markupSpace(source.charAt(offset))) offset++;
            if (offset==end || source.charAt(offset)=='/' || source.charAt(offset)=='>') break;
            int start=offset;
            while (offset<end && !markupSpace(source.charAt(offset)) && source.charAt(offset)!='=') offset++;
            String name=source.substring(start,offset);
            while (offset<end && markupSpace(source.charAt(offset))) offset++;
            if (offset==end || source.charAt(offset++)!='=') throw new XMLStreamException("XML_ATTRIBUTE_BOUNDARY");
            while (offset<end && markupSpace(source.charAt(offset))) offset++;
            if (offset==end) throw new XMLStreamException("XML_ATTRIBUTE_BOUNDARY");
            char quote=source.charAt(offset++);
            if (quote!='\'' && quote!='"') throw new XMLStreamException("XML_ATTRIBUTE_BOUNDARY");
            int close=source.indexOf(quote,offset);
            if (close<0 || close>=end) throw new XMLStreamException("XML_ATTRIBUTE_BOUNDARY");
            if (name.equals(wanted)) return Collections.singletonMap(name,new Span(offset,close));
            if (wanted==null) ranges.put(name,new Span(offset,close));
            offset=close+1;
        }
        return ranges;
    }
}
