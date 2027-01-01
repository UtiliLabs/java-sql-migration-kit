package io.utililabs.jsm.extract;

import io.utililabs.jsm.source.*;
import io.utililabs.jsm.sql.*;
import java.sql.JDBCType;
import java.util.*;

/** Maps JDBC SQL positions back through mapper parameter markers to template positions. */
final class MapperBindings {
    // Framework tokenization runs before the server sees literals or comments.
    static int firstMarker(String text,boolean legacy) {
        int bind=text.indexOf(legacy?"#":"#{"),substitution=text.indexOf(legacy?"$":"${");
        return bind<0?substitution:substitution<0?bind:Math.min(bind,substitution);
    }

    static void verifyUnbound(SqlPlan plan,boolean legacy) throws TemplatePaths.Unresolved {
        verifyUnbound(plan.candidate,plan.edits,legacy);
    }

    static void verifyUnbound(String candidate,List<TextEdit> edits,boolean legacy) throws TemplatePaths.Unresolved {
        if (edits.isEmpty()) return;
        int position=firstMarker(candidate,legacy);
        if (position>=0) throw new TemplatePaths.Unresolved("BIND_CONTRACT_CHANGED",
                TextEdit.originalOffset(position,edits));
    }

    final String template,sql;
    final List<JDBCType> types=new ArrayList<>();
    private final List<String> markers=new ArrayList<>();
    private final List<Integer> positions=new ArrayList<>(),ends=new ArrayList<>();
    private final int leading;
    private final boolean legacy,callable;
    private final List<String> modes=new ArrayList<>();
    private final Map<Integer,Integer> outputScales=new HashMap<>();
    private final Map<Integer,BindContract> capacities=new HashMap<>();
    enum NativeStyle {
        HIBERNATE("JPA_PARAMETER_PROFILE_REQUIRED"), SPRING("SPRING_PARAMETER_CONTRACT_REQUIRED");
        final String issue;
        NativeStyle(String issue) { this.issue=issue; }

        // Check framework-sensitive characters directly in the original
        // span. A long literal or comment never needs a second String.
        boolean marker(String text,Token token) throws TemplatePaths.Unresolved {
            int start=token.span.start,end=token.span.end;
            boolean spring=this==SPRING;
            if (spring && text.charAt(start)=='?') throw new TemplatePaths.Unresolved(issue,start);
            if (token.kind==Token.Kind.QUESTION || token.kind==Token.Kind.BIND) return true;
            if (end-start==2 && text.startsWith("::",start)) return false;
            for (int i=start;i<end;i++) {
                if ((i&8191)==0) SqlEngine.checkAnalysisCancellation();
                char c=text.charAt(i);
                if (c=='?' || c==':' || spring && c=='&')
                    throw new TemplatePaths.Unresolved(issue,i);
            }
            return false;
        }

        private static final java.util.regex.Pattern EXPLICIT=
                java.util.regex.Pattern.compile("(:[a-zA-Z_][a-zA-Z_0-9]*|[?][1-9][0-9]{0,4})");
    }
    private final NativeStyle nativeStyle;
    private final Map<String,Integer> logical=new LinkedHashMap<>();
    private final List<Integer> occurrences=new ArrayList<>();
    private final int[] firstOffset;
    private int argumentProblem=-1,argumentSlot;

    void beginArguments() {
        argumentProblem=-1;
        argumentSlot=0;
    }

    String argumentFlow(int[] caller) {
        String kind=nativeStyle==NativeStyle.SPRING?"SPRING_JDBC":"JPA_NATIVE";
        String slot=argumentSlot==0?"":" → ARGUMENT["+argumentSlot+"]";
        return kind+"("+caller[0]+","+caller[1]+")"+slot+" → SQL_BIND";
    }

    MapperBindings(String template,DialectProfile dialect) throws TemplatePaths.Unresolved {
        this(template,dialect,false);
    }

    MapperBindings(String template,DialectProfile dialect,boolean legacy) throws TemplatePaths.Unresolved {
        this(template,dialect,legacy,null);
    }

    MapperBindings(String template,DialectProfile dialect,boolean legacy,NativeStyle nativeStyle) throws TemplatePaths.Unresolved {
        this(template,dialect,legacy,nativeStyle,false);
    }

    MapperBindings(String template,DialectProfile dialect,boolean legacy,boolean callable) throws TemplatePaths.Unresolved {
        this(template,dialect,legacy,null,callable);
    }

    private final List<String> declared;

    private MapperBindings(String template,DialectProfile dialect,boolean legacy,NativeStyle nativeStyle,boolean callable)
            throws TemplatePaths.Unresolved {
        this(template,dialect,legacy,nativeStyle,callable,null);
    }

    MapperBindings(String template,DialectProfile dialect,boolean legacy,boolean callable,List<String> declared)
            throws TemplatePaths.Unresolved {
        this(template,dialect,legacy,null,callable,declared);
    }

    private MapperBindings(String template,DialectProfile dialect,boolean legacy,NativeStyle nativeStyle,boolean callable,
                           List<String> declared)
            throws TemplatePaths.Unresolved {
        this.declared=declared;
        this.callable=callable;
        this.nativeStyle=nativeStyle;
        this.template=template;
        this.legacy=legacy;
        int lo=0,hi=template.length();
        while (lo<hi && template.charAt(lo)<=' ') {
            if ((lo&8191)==0) SqlEngine.checkAnalysisCancellation();
            lo++;
        }
        while (hi>lo && template.charAt(hi-1)<=' ') {
            if ((hi&8191)==0) SqlEngine.checkAnalysisCancellation();
            hi--;
        }
        leading=lo;
        StringBuilder jdbc=new StringBuilder();
        int pos=lo;
        // Locate markers in framework text before SQL tokenization. A SQL identifier
        // may absorb the first character of a marker, hiding it from token-local searches.
        String open=legacy?"#":"#{";
        int nextBind=nativeStyle==null?template.indexOf(open,lo):-1;
        if (nativeStyle==null) {
            int substitution=template.indexOf(legacy?"$":"${",lo);
            if (substitution>=0) throw unresolved(substitution);
        }
        try {
            char style=0;
            SqlLexer.Templates mode=nativeStyle!=null?SqlLexer.Templates.NONE:legacy?SqlLexer.Templates.IBATIS:SqlLexer.Templates.MYBATIS;
            // External parameterMap entries describe physical JDBC slots.
            // Native ORM names still belong to the provider's earlier pass.
            SqlLexer lexer=declared==null?new SqlLexer(template,dialect,mode):
                    SqlLexer.preparedTemplate(template,dialect,mode);
            while (lexer.hasNextToken()) {
                Token token=lexer.nextToken();
                // Template text is already retained. Slice only a marker, not
                // every literal, comment and identifier in a mapper statement.
                if (nativeStyle==null && declared==null && (nextBind<0 || nextBind>=token.span.end)) continue;
                if (declared!=null && nextBind<0 && token.kind!=Token.Kind.BIND && token.kind!=Token.Kind.QUESTION) continue;
                if (nativeStyle!=null && !nativeStyle.marker(template,token)) continue;
                String raw=token.span.in(template);
                if (nativeStyle!=null) {
                    boolean anonymous=token.kind==Token.Kind.QUESTION;
                    char current=anonymous?'_':raw.charAt(0);
                    if (style!=0 && style!=current || !anonymous && !NativeStyle.EXPLICIT.matcher(raw).matches())
                        throw new TemplatePaths.Unresolved(nativeStyle.issue,token.span.start);
                    style=current;
                    String slot=anonymous?"?"+(markers.size()+1):raw;
                    int index=current==':'?logical.size()+1:Integer.parseInt(slot.substring(1));
                    logical.putIfAbsent(slot,index);
                    occurrences.add(logical.get(slot));
                    jdbc.append(template,pos,token.span.start);
                    positions.add(jdbc.length());
                    jdbc.append('?');
                    ends.add(token.span.end);
                    markers.add(raw);
                    pos=token.span.end;
                    continue;
                }
                if (declared!=null) {
                    // External parameterMap binds physical JDBC slots. Keep the
                    // one-character span independent of the declaration text.
                    if (nextBind>=0 || token.kind==Token.Kind.BIND) throw new TemplatePaths.Unresolved("MAPPER_PARAMETER_MAP_REQUIRED",token.span.start);
                    if (token.kind!=Token.Kind.QUESTION) continue;
                    if (markers.size()>=declared.size()) throw new TemplatePaths.Unresolved("MAPPER_PARAMETER_MAP_REQUIRED",token.span.start);
                    JDBCType type=setter(options(declared.get(markers.size())),legacy,callable?modes:null,outputScales);
                    if (type==null) throw new TemplatePaths.Unresolved("MAPPER_PARAMETER_MAP_REQUIRED",token.span.start);
                    positions.add(token.span.start-lo);
                    ends.add(token.span.end);
                    markers.add(raw);
                    types.add(type);
                    continue;
                }
                if (token.kind!=Token.Kind.BIND || nextBind!=token.span.start || !raw.startsWith(open) ||
                        token.span.start>0 && template.charAt(token.span.start-1)=='\\') throw unresolved(nextBind);
                nextBind=template.indexOf(open,token.span.end);
                String body=body(raw);
                if (body.indexOf('{')>=0 || body.indexOf('\\')>=0) throw unresolved(token.span.start);
                String[] args=options(body);
                Map<String,String> fields=fields(args,legacy);
                if (!validOptions(fields,legacy,callable))
                    throw new TemplatePaths.Unresolved("BIND_OPTIONS_CONFLICT",token.span.start);
                String property=name(body);
                if (!(legacy?legacyProperty(property):property(property))) throw unresolved(token.span.start);
                if (property.equals("_databaseId") || property.startsWith("_databaseId."))
                    throw new TemplatePaths.Unresolved("DATABASE_ID_BIND_VALUE_REQUIRED",token.span.start);
                jdbc.append(template,pos,token.span.start);
                positions.add(jdbc.length());
                jdbc.append('?');
                ends.add(token.span.end);
                markers.add(raw);
                JDBCType type=validatedSetter(fields,legacy,callable?modes:null,outputScales);
                if (callable && type==null) throw unresolved(token.span.start);
                types.add(type);
                pos=token.span.end;
            }
        } catch (SqlProblem invalid) { throw new TemplatePaths.Unresolved(invalid,invalid.offset); }
        if (nextBind>=0) throw unresolved(nextBind);
        if (declared!=null && markers.size()!=declared.size())
            throw new TemplatePaths.Unresolved("MAPPER_PARAMETER_MAP_REQUIRED",hi);
        // Ordinals can occur out of order and repeat, but their logical
        // indices must be dense before indexing a positional argument list.
        firstOffset=nativeStyle==null?null:new int[logical.size()];
        if (nativeStyle!=null) {
            Arrays.fill(firstOffset,-1);
            for (int i=0;i<occurrences.size();i++) {
                int slot=occurrences.get(i)-1;
                if (slot<0 || slot>=firstOffset.length)
                    throw new TemplatePaths.Unresolved(nativeStyle.issue,markerOffset(i));
                if (firstOffset[slot]<0) firstOffset[slot]=markerOffset(i);
            }
        }
        sql=jdbc.append(template,pos,hi).toString();
        if (callable) verifyOutputs(Collections.emptySet(),Collections.emptySet());
    }

    private void verifyOutputs(Set<String> generated,Set<Map<String,String>> aliases) throws TemplatePaths.Unresolved {
        // Terminate each property with a dot so "result" conflicts with "result.id"
        // but never with "resultCode". Check both insertion orders.
        NavigableSet<String> destinations=new TreeSet<>();
        for (String key:generated) registerOutput(destinations,key,leading);
        for (int i=0;i<modes.size();i++) {
            if ("IN".equals(modes.get(i))) continue;
            registerOutput(destinations,name(bindingBody(i)),original(positions.get(i)));
        }
        verifyAliases(aliases,destinations,leading);
    }

    static void verifyAliases(Set<Map<String,String>> callers,NavigableSet<String> destinations,int at)
            throws TemplatePaths.Unresolved {
        if (destinations.size()<2 || callers.isEmpty()) return;
        if ((long)callers.size()*destinations.size()>65536) throw new TemplatePaths.Unresolved("TOKEN_LIMIT",at);
        for (Map<String,String> aliases:callers) {
            if (aliases.isEmpty()) continue;
            NavigableSet<String> resolved=new TreeSet<>();
            for (String path:destinations)
                registerOutput(resolved,outputPath(aliases,path.substring(0,path.length()-1)),at);
        }
    }

    private static String outputPath(Map<String,String> aliases,String property) {
        int split=property.indexOf('.');
        if (split<0) return property;
        String root=aliases.get(property.substring(0,split));
        return root==null?property:root+property.substring(split);
    }

    // Each caller has its own ParamMap. A BEFORE key may replace a caller's
    // original value only when every route reads the same physical output.
    static Map<String,String> generatedSources(Set<Map<String,String>> callers,Set<String> keys,int at)
            throws TemplatePaths.Unresolved {
        if (callers.isEmpty() || keys.isEmpty()) return Collections.emptyMap();
        Map<String,String> sources=new HashMap<>();
        Map<String,Integer> occurrences=new HashMap<>();
        int remaining=65536;
        for (Map<String,String> aliases:callers) {
            SqlEngine.checkAnalysisCancellation();
            Map<String,List<String>> names=new HashMap<>();
            for (Map.Entry<String,String> alias:aliases.entrySet())
                names.computeIfAbsent(alias.getValue(),ignored->new ArrayList<>()).add(alias.getKey());
            for (String key:keys) {
                if (--remaining<0) throw new TemplatePaths.Unresolved("TOKEN_LIMIT",at);
                String canonical=outputPath(aliases,key);
                int split=canonical.indexOf('.');
                if (split<0) continue;
                String root=canonical.substring(0,split),tail=canonical.substring(split);
                List<String> alternatives=names.get(root);
                if (alternatives==null) continue;
                for (int i=-1;i<alternatives.size();i++) {
                    if (--remaining<0) throw new TemplatePaths.Unresolved("TOKEN_LIMIT",at);
                    String path=i<0?canonical:alternatives.get(i)+tail;
                    if (keys.contains(path)) continue;
                    sources.merge(path,key,(a,b)->a.equals(b)?a:"");
                    occurrences.merge(path,1,Integer::sum);
                }
            }
        }
        sources.replaceAll((path,key)->occurrences.get(path)==callers.size()?key:"");
        return sources;
    }

    static void registerOutput(NavigableSet<String> destinations,String property,int at) throws TemplatePaths.Unresolved {
        String path=property+".";
        String prior=destinations.floor(path),next=destinations.ceiling(path);
        if (prior!=null && path.startsWith(prior) || next!=null && next.startsWith(path))
            throw new TemplatePaths.Unresolved("MAPPER_OUTPUT_PATH_CONFLICT",at);
        destinations.add(path);
    }
    boolean hasParameters() { return !markers.isEmpty(); }
    int slot(String name) { return logical.getOrDefault(name,-1); }

    private String bindingBody(int index) {
        return declared==null?body(markers.get(index)):declared.get(index);
    }
    private int markerOffset(int index) { return ends.get(index)-markers.get(index).length(); }

    int argumentOffset() {
        return argumentProblem>=0?argumentProblem:markers.isEmpty()?leading:markerOffset(0);
    }

    // A logical name or ordinal can be repeated and need not appear in
    // declaration order. Point to its first physical token in the source.
    boolean validArgument(int slot,BindContract value) {
        if (slot<1 || slot>logical.size()) return false;
        if (value!=null) return true;
        argumentIssue(slot);
        return false;
    }

    void argumentIssue(int slot) {
        if (firstOffset!=null && slot>=1 && slot<=firstOffset.length) {
            argumentProblem=firstOffset[slot-1];
            argumentSlot=slot;
        }
    }

    // Validate before compacting a sparse map. Later slots must not slide
    // into an unassigned position at any execution site.
    List<BindContract> orderedArguments(Map<Integer,BindContract> arguments) {
        beginArguments();
        // One logical slot can occur many times. Do not compact sparse maps or
        // depend on their iteration order when building an execution snapshot.
        if (arguments==null || nativeStyle==null) return null;
        List<BindContract> ordered=new ArrayList<>(Collections.nCopies(logical.size(),null));
        for (int slot:logical.values()) {
            Object input=arguments.get(slot);
            if (!(input instanceof BindContract)) {
                argumentIssue(slot);
                return null;
            }
            ordered.set(slot-1,(BindContract)input);
        }
        return arguments.size()==ordered.size()?ordered:null;
    }

    List<BindContract> expand(List<BindContract> arguments) throws TemplatePaths.Unresolved {
        if (nativeStyle==null) throw unresolved(leading);
        if (arguments==null || arguments.size()!=logical.size())
            throw new TemplatePaths.Unresolved(nativeStyle.issue,argumentOffset());
        // Snapshot each assignment once, even for a repeated logical marker.
        Object[] logicalValues=arguments.toArray();
        List<BindContract> physical=new ArrayList<>(occurrences.size());
        for (int i=0;i<occurrences.size();i++) {
            int index=occurrences.get(i)-1;
            if (index<0 || index>=logicalValues.length || !(logicalValues[index] instanceof BindContract))
                throw new TemplatePaths.Unresolved(nativeStyle.issue,markerOffset(i));
            physical.add((BindContract)logicalValues[index]);
        }
        return physical;
    }

    private static TemplatePaths.Unresolved unresolved(int at) { return new TemplatePaths.Unresolved("FRAMEWORK_BIND_CONTRACT_REQUIRED",at); }
    static boolean property(String name) { return ParameterStyle.propertyPath(name); }
    private static boolean legacyProperty(String name) {
        if (property(name)) return true;
        if (name==null || name.length()>512) return false;
        int start=0;
        for (int depth=0;depth<32;depth++) {
            int end=name.indexOf("[]",start);
            if (end<0) return property(name.substring(start));
            if (!property(name.substring(start,end))) return false;
            start=end+2;
            if (start==name.length()) return true;
            if (name.charAt(start++)!='.') return false;
        }
        return start<name.length() && property(name.substring(start));
    }
    private String body(String raw) { return raw.substring(legacy?1:2,raw.length()-1); }
    String name(String body) {
        int end=body.indexOf(',');
        if (legacy && end<0) end=body.indexOf(':');
        String name=end<0?body:body.substring(0,end);
        return legacy?name:name.trim();
    }
    // The framework rewrites markers in each text node before SQL lexing.
    static void requireLoopScope(String text,TemplatePaths scope,int at) throws TemplatePaths.Unresolved {
        if (text.contains("${") || text.contains("\\#{")) throw unresolved(at);
        for (int pos=0;(pos=text.indexOf("#{",pos))>=0;) {
            int end=text.indexOf('}',pos+2);
            if (end<0 || !scopedMarker(text.substring(pos,end+1),scope))
                throw new TemplatePaths.Unresolved("MYBATIS_FOREACH_BIND_REQUIRED",at);
            pos=end+1;
        }
    }
    private static boolean scopedMarker(String body,TemplatePaths scope) {
        String raw=body.trim();
        if (!raw.startsWith("#{") || !raw.endsWith("}") || raw.length()<4) return false;
        String marker=raw.substring(2,raw.length()-1);
        if (marker.indexOf('{')>=0 || marker.indexOf('}')>=0 || marker.indexOf('\\')>=0) return false;
        String[] args=options(marker);
        String name=args[0].trim();
        return property(name) && scope.scopedInput(name) &&
                setter(args,false)!=null;
    }
    /** A marker belongs to one XML text node, while item use and the
     * parameter budget belong to the entire iteration body. */
    static final class LegacyIteration {
        private final String root;
        private int count;
        private boolean readsItem;
        LegacyIteration(String property) { root=property+"[]"; }
        String childPrefix() { return root+"."; }
        boolean owns(String key) {
            return root.equals(key) || key!=null && key.startsWith(childPrefix()) &&
                    key.length()<=512 && property(key.substring(root.length()+1));
        }
        void nestedItem() { readsItem=true; }
        boolean readsItem() { return readsItem; }
        boolean accept(String body,boolean postParse) {
            if (body.indexOf('$')>=0) return false;
            for (int start=body.indexOf('#');start>=0;) {
                int end=body.indexOf('#',start+1);
                if (end<=start+1 || ++count>256) return false;
                String[] args=options(body.substring(start+1,end));
                String key=args[0];
                if (!legacyProperty(key) || setter(args,true)==null) return false;
                int last=key.lastIndexOf("[]");
                if (last>=0) {
                    if (!postParse) return false;
                    String indexed=key.substring(0,last+2);
                    if (!root.equals(indexed) && !root.startsWith(indexed+".")) return false;
                    readsItem|=root.equals(indexed);
                }
                start=body.indexOf('#',end+1);
            }
            return true;
        }
    }
    /** Resolve only the exact handler shipped by the corresponding framework. */
    static String handlerType(String jdbc,String handler,boolean legacy) {
        if (jdbc==null || handler==null) return null;
        String receiver=jdbcReceiver(jdbc,legacy);
        if (receiver==null) return null;
        String type=jdbc.equals("NVARCHAR")?"NString":receiver.equals("byte[]")?"ByteArray":receiver.substring(receiver.lastIndexOf('.')+1);
        String owner=legacy?"com.ibatis.sqlmap.engine.type.":"org.apache.ibatis.type.";
        return handler.equals(owner+type+"TypeHandler")?receiver:null;
    }

    // Result-side conversions do not authorize the reverse mapping for inputs.
    static String resultHandlerType(String jdbc,String handler,boolean legacy) {
        if (jdbc==null || handler==null) return null;
        String owner=legacy?"com.ibatis.sqlmap.engine.type.":"org.apache.ibatis.type.";
        if ("TIMESTAMP".equals(jdbc) && handler.equals(owner+"DateTypeHandler")) return "java.util.Date";
        if (!legacy && ("DECIMAL".equals(jdbc) || "NUMERIC".equals(jdbc)) &&
                handler.equals(owner+"BigIntegerTypeHandler")) return "java.math.BigInteger";
        if (Arrays.asList("TINYINT","SMALLINT","INTEGER","BIGINT","NUMERIC","DECIMAL").contains(jdbc)) {
            if (handler.equals(owner+"BooleanTypeHandler")) return "java.lang.Boolean";
            if (handler.equals(owner+"FloatTypeHandler")) return "java.lang.Float";
            if (handler.equals(owner+"DoubleTypeHandler")) return "java.lang.Double";
        }
        return handlerType(jdbc,handler,legacy);
    }

    static boolean primitiveBytes(String name,boolean legacy) {
        return "[B".equals(name) || !legacy && "_byte[]".equalsIgnoreCase(name);
    }

    // Only a result has already passed through JDBC getBytes. A boxed input
    // can contain null elements and must not borrow this result-side proof.
    static String binaryResultGetter(String name,String handler,boolean legacy) {
        boolean primitive=primitiveBytes(name,legacy);
        boolean boxed=!legacy && ("byte[]".equalsIgnoreCase(name) || "[Ljava.lang.Byte;".equals(name));
        if (handler==null) return primitive || boxed?"getBytes":null;
        if (!legacy && "org.apache.ibatis.type.ByteObjectArrayTypeHandler".equals(handler))
            return name.isEmpty() || boxed?"getBytes":null;
        return "byte[]".equals(handlerType("VARBINARY",handler,legacy)) && (name.isEmpty() || primitive)?"getBytes":null;
    }

    static String jdbcReceiver(String jdbc,boolean legacy) {
        String type;
        switch (jdbc) {
            case "TINYINT": type="Byte"; break;
            case "SMALLINT": type="Short"; break;
            case "INTEGER": type="Integer"; break;
            case "BIGINT": type="Long"; break;
            case "DATE": case "TIME": case "TIMESTAMP":
                if (legacy) return null;
                type=jdbc.equals("DATE")?"LocalDate":jdbc.equals("TIME")?"LocalTime":"LocalDateTime";
                break;
            case "VARBINARY": return "byte[]";
            case "NVARCHAR": return legacy?null:"java.lang.String";
            case "VARCHAR": type="String"; break;
            case "NUMERIC": case "DECIMAL": type="BigDecimal"; break;
            default: return null;
        }
        return type.equals("BigDecimal")?"java.math.BigDecimal":
                type.startsWith("Local")?"java.time."+type:"java.lang."+type;
    }

    // A property plus five supported fields. Retain one overflow slot so even
    // a malformed comma run cannot allocate an array proportional to its length.
    private static String[] options(String marker) { return marker.split(",",7); }

    private static JDBCType setter(String[] args,boolean legacy) {
        return setter(args,legacy,null,null);
    }

    private static JDBCType setter(String[] args,boolean legacy,List<String> modes,Map<Integer,Integer> outputScales) {
        Map<String,String> options=fields(args,legacy);
        return validOptions(options,legacy,modes!=null)?validatedSetter(options,legacy,modes,outputScales):null;
    }

    // Keep malformed options distinct from a well-formed marker whose type
    // must be resolved by the application or the framework.
    private static Map<String,String> fields(String[] args,boolean legacy) {
        if (args.length>6) return null;
        if (args.length==1) return Collections.emptyMap();
        Map<String,String> options=new HashMap<>();
        String handlerOption=legacy?"handler":"typeHandler";
        for (int i=1;i<args.length;i++) {
            int at=args[i].indexOf('=');
            if (at<1) return null;
            String key=args[i].substring(0,at),value=args[i].substring(at+1);
            if (!legacy) { key=key.trim(); value=value.trim(); }
            if (value.trim().isEmpty() || value.indexOf('=')>=0 ||
                    !Arrays.asList("jdbcType","mode",handlerOption,"javaType","numericScale").contains(key) ||
                    options.put(key,value)!=null) return null;
        }
        return options;
    }

    // MyBatis 3.5.19 JdbcType differs from java.sql.JDBCType. Keep the
    // framework vocabulary independent of the installed runtime JDK.
    private static final Set<String> MYBATIS_TYPES=Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "ARRAY","BIT","TINYINT","SMALLINT","INTEGER","BIGINT","FLOAT","REAL","DOUBLE","NUMERIC",
            "DECIMAL","CHAR","VARCHAR","LONGVARCHAR","DATE","TIME","TIMESTAMP","BINARY","VARBINARY",
            "LONGVARBINARY","NULL","OTHER","BLOB","CLOB","BOOLEAN","CURSOR","UNDEFINED","NVARCHAR",
            "NCHAR","NCLOB","STRUCT","JAVA_OBJECT","DISTINCT","REF","DATALINK","ROWID","LONGNVARCHAR",
            "SQLXML","DATETIMEOFFSET","TIME_WITH_TIMEZONE","TIMESTAMP_WITH_TIMEZONE")));

    private static boolean validOptions(Map<String,String> options,boolean legacy,boolean callable) {
        if (options==null) return false;
        String mode=options.getOrDefault("mode","IN");
        boolean input=mode.equals("IN");
        if (!input && (!callable || legacy || !mode.equals("OUT") && !mode.equals("INOUT"))) return false;
        String jdbc=options.get("jdbcType"),scale=options.get("numericScale");
        if (!legacy && jdbc!=null && !MYBATIS_TYPES.contains(jdbc)) return false;
        return scale==null || !input && ("DECIMAL".equals(jdbc) || "NUMERIC".equals(jdbc)) &&
                scale.matches("[0-9]{1,4}");
    }

    private static JDBCType validatedSetter(Map<String,String> options,boolean legacy,List<String> modes,Map<Integer,Integer> outputScales) {
        String handlerOption=legacy?"handler":"typeHandler";
        String mode=options.getOrDefault("mode","IN");
        String jdbc=options.get("jdbcType"),java=options.get("javaType"),handler=options.get(handlerOption);
        if (jdbc==null || handler==null) return null;
        String scale=options.get("numericScale");
        if ((legacy || jdbc.equals("DATE") || jdbc.equals("TIME") || jdbc.equals("TIMESTAMP") ||
                jdbc.equals("VARCHAR") || jdbc.equals("NVARCHAR") || !mode.equals("IN") && (jdbc.equals("NUMERIC") || jdbc.equals("DECIMAL"))) &&
                java==null) return null;
        String javaType=handlerType(jdbc,handler,legacy);
        if (javaType==null) return null;
        if (jdbc.equals("VARBINARY")) {
            // MyBatis byte[] is boxed Byte[]. Both handlers below require primitive byte[].
            if (!mode.equals("IN") || !primitiveBytes(java,legacy)) return null;
        } else if (java!=null && !java.equals(javaType)) return null;
        if (modes!=null) {
            modes.add(mode);
            if (scale!=null) outputScales.put(modes.size(),Integer.parseInt(scale));
        }
        return JDBCType.valueOf(jdbc);
    }
    // Join SQL evidence by JDBC occurrence, before converting to a physical
    // source position. Includes and iterations can share that position.
    SqlPlan planPath(TemplatePaths.PathText path,String namespace,String id,MapperXml.Inputs inputs,
                     java.util.function.Consumer<MapperSymbol> symbols,Map<String,BindContract> keys,
                     Map<String,String> sources,SqlEngine engine,DialectProfile from,DialectProfile to)
            throws TemplatePaths.Unresolved {
        List<MapperSymbol> pending=new ArrayList<>();
        List<Integer> slots=new ArrayList<>();
        SqlPlan result=null;
        try {
            checkInputs(path,namespace,id,inputs,(slot,symbol)->{
                slots.add(slot);
                pending.add(symbol);
            },keys,sources);
            result=plan(engine,from,to);
            return result;
        } finally {
            int match=result==null || result.valueFlow.isEmpty() || result.diagnostic.isEmpty()?
                    -1:Collections.binarySearch(positions,result.offset);
            for (int i=0;i<pending.size();i++) {
                MapperSymbol use=pending.get(i);
                // A cast at the consumer does not identify a missing
                // handler. Only propagate a proven format role for an
                // untyped marker, keeping its value type UNKNOWN.
                if (slots.get(i)==match && result!=null && (use.valueType!=MapperSymbol.ValueType.UNKNOWN ||
                        result.inputYear!=TemporalFormat.YearBasis.UNKNOWN))
                    use=MapperSymbol.binding(use.framework,use.owner,use.offset,use.parameter,
                            (use.valueType==MapperSymbol.ValueType.UNKNOWN && use.flow.endsWith("_UNRESOLVED")?
                                    use.flow.substring(0,use.flow.length()-"_UNRESOLVED".length()):use.flow)+
                                    " → "+result.valueFlow,result.inputYear,use.valueType,use.bindingSite);
                symbols.accept(use);
            }
        }
    }

    void reportUses(String id,java.util.function.IntUnaryOperator location,java.util.function.Consumer<MapperSymbol> symbols) {
        for (int i=0;i<markers.size();i++) {
            MapperSymbol.ValueType required=MapperSymbol.ValueType.setter(types.get(i));
            if ((i&255)==0) SqlEngine.checkAnalysisCancellation();
            emitUse(symbols,id,location.applyAsInt(markerOffset(i)),name(bindingBody(i)),required,types.get(i));
        }
    }

    private void emitUse(java.util.function.Consumer<MapperSymbol> symbols,String id,int raw,String property,
                         MapperSymbol.ValueType required,JDBCType jdbc) {
        if (raw>=0) symbols.accept(new MapperSymbol(MapperSymbol.Kind.BIND_USE,legacy?"ibatis":"mybatis","",id,raw,property,
                handlerStep(jdbc),TemporalFormat.YearBasis.UNKNOWN,required));
    }
    private String handlerStep(JDBCType jdbc) {
        if (jdbc==null) return legacy?"IBATIS_BIND_UNRESOLVED":"MYBATIS_BIND_UNRESOLVED";
        return (legacy?"IBATIS_TYPE_HANDLER":"MYBATIS_TYPE_HANDLER")+" → JDBC_"+jdbc;
    }
    void checkInputs(TemplatePaths.PathText path,String namespace,String id,MapperXml.Inputs inputs,
                     java.util.function.BiConsumer<Integer,MapperSymbol> symbols,Map<String,BindContract> generatedKeys,
                     Map<String,String> sources) throws TemplatePaths.Unresolved {
        capacities.clear();
        int conflict=-1;
        String statement=MapperXml.qualifiedId(namespace,id,legacy);
        if (callable) {
            Set<Map<String,String>> aliases=legacy?Collections.emptySet():inputs.outputAliases(statement);
            if (!generatedKeys.isEmpty() || !aliases.isEmpty()) verifyOutputs(generatedKeys.keySet(),aliases);
        }
        for (int i=0;i<markers.size();i++) {
            int at=markerOffset(i);
            if ((i&255)==0) SqlEngine.checkAnalysisCancellation();
            if (path.bindingLeaf(at,ends.get(i),legacy)<0) throw unresolved(at);
            String rawName=name(bindingBody(i));
            boolean local=path.loopLocal(at,rawName) && (!legacy || rawName.contains("[]"));
            String property=path.property(rawName,at);
            List<String> properties=path.inputProperties(rawName,at);
            if (properties.size()>1 && (!generatedKeys.isEmpty() || callable && !modes.get(i).equals("IN")))
                throw new TemplatePaths.Unresolved("MAPPER_OUTPUT_PATH_CONFLICT",at);
            if (!generatedKeys.isEmpty() && !local) {
                String destination=sources.getOrDefault(property,property);
                if (destination.isEmpty()) throw new TemplatePaths.Unresolved("MAPPER_OUTPUT_PATH_CONFLICT",at);
                BindContract generated=generatedKeys.get(destination);
                if (generated!=null) {
                    if (generated.jdbc!=types.get(i))
                        throw new TemplatePaths.Unresolved("SELECT_KEY_RETURN_CONTRACT_REQUIRED",at);
                    capacities.put(i,generated);
                    continue;
                }
            }
            MapperSymbol.ValueType required=MapperSymbol.ValueType.setter(types.get(i));
            if (callable && !modes.get(i).equals("IN") && (path.loopBinding(at) ||
                    !rawName.equals(property) || !path.singleLeaf(at,ends.get(i))))
                throw new TemplatePaths.Unresolved("MAPPER_OUTPUT_PATH_CONFLICT",at);
            if (callable && !modes.get(i).equals("IN") && inputs.readOnlyOutput(statement,property))
                throw new TemplatePaths.Unresolved("MAPPER_OUTPUT_READ_ONLY",at);
            if (callable && !modes.get(i).equals("IN") && inputs.outputTypeConflict(statement,property,types.get(i)))
                throw new TemplatePaths.Unresolved("MAPPER_OUTPUT_TYPE_CONFLICT",at);
            if (local) {
                // A validated boxed integer handler binds the entire signed
                // Java domain or SQL NULL. Never borrow a collection owner's
                // narrower scalar facts for an individual loop element.
                JDBCType element=types.get(i);
                if (element==JDBCType.INTEGER || element==JDBCType.SMALLINT || element==JDBCType.BIGINT) {
                    BindContract values=BindContract.integer(element,null).union(BindContract.sqlNull(element));
                    if (values!=null) capacities.put(i,values);
                }
                continue;
            }
            if (callable && modes.get(i).equals("OUT")) continue;
            if (legacy && property.contains("[]")) throw unresolved(at);
            JDBCType handler=types.get(i);
            BindContract capacity=null;
            boolean complete=true;
            for (int j=0;j<properties.size();j++) {
                String source=properties.get(j);
                final int slot=i;
                path.emitBinding(symbol->symbols.accept(slot,symbol),at,legacy,id,source,handlerStep(handler),TemporalFormat.YearBasis.UNKNOWN,required);
                if (required==MapperSymbol.ValueType.UNKNOWN) continue;
                if (conflict<0 && (legacy?inputs.legacyConflicts(statement,source,required):
                        inputs.conflicts(statement,source,required))) conflict=at;
                if (!complete) continue;
                BindContract next=inputs.inputCapacity(legacy,statement,source,handler);
                if (next==null || next.jdbc!=handler) {
                    complete=false;
                    continue;
                }
                boolean last=j+1==properties.size();
                if (!last && next.onlyNull()) continue;
                BindContract selected=last?next:next.guardedReference(false);
                if (selected==null) {
                    complete=false;
                    continue;
                }
                capacity=capacity==null?selected:capacity.union(selected);
                if (capacity==null) complete=false;
                if (!next.allowsNull()) break;
            }
            if (complete && capacity!=null) {
                capacity=path.guardedInput(rawName,capacity);
                if (capacity!=null) capacities.put(i,capacity);
            }
        }
        if (conflict>=0) throw new TemplatePaths.Unresolved("BIND_HANDLER_TYPE_CONFLICT",conflict);
    }
    // Both pinned ByteTypeHandler implementations call setByte. This is a
    // Java signed-byte bound, independent of a server's TINYINT storage type.
    private static final BindContract BYTE_HANDLER=BindContract.integer(JDBCType.TINYINT,null)
            .union(BindContract.sqlNull(JDBCType.TINYINT));

    private BindContract input(int index) {
        BindContract known=capacities.get(index);
        if (known!=null) return known;
        JDBCType type=types.get(index);
        return nativeStyle==null && type==JDBCType.TINYINT?BYTE_HANDLER:BindContract.typed(type);
    }

    List<BindContract> inputContracts() {
        List<BindContract> inputs=new ArrayList<>(types.size());
        for (int i=0;i<types.size();i++) inputs.add(input(i));
        return inputs;
    }

    SqlPlan plan(SqlEngine engine,DialectProfile from,DialectProfile to) throws TemplatePaths.Unresolved {
        if (!callable) {
            if (types.contains(null)) {
                // Unknown handlers must never authorize a rewrite. Let the
                // unbound reader identify the consuming expression for review.
                SqlPlan evidence=engine.plan(sql,from,to);
                if (!evidence.diagnostic.isEmpty() && !evidence.valueFlow.isEmpty() &&
                        Collections.binarySearch(positions,evidence.offset)>=0) return evidence;
                if (evidence.diagnostic.endsWith("INTERNAL_FAILURE")) return evidence;
            }
            return engine.planBindings(sql,from,to,inputContracts(),false);
        }
        List<BindContract> inputs=new ArrayList<>(types.size());
        List<JDBCType> outputs=new ArrayList<>(types.size());
        for (int i=0;i<types.size();i++) {
            String mode=modes.get(i);
            inputs.add(mode.equals("OUT")?null:input(i));
            outputs.add(mode.equals("IN")?null:types.get(i));
        }
        try { return engine.planCall(sql,from,to,inputs,outputs,outputScales); }
        catch (SqlProblem issue) { throw new TemplatePaths.Unresolved(issue,original(issue.offset)); }
    }

    int original(int jdbc) {
        int i=Collections.binarySearch(positions,jdbc);
        if (i>=0) return markerOffset(i);
        int previous=-i-2;
        return previous<0?leading+jdbc:ends.get(previous)+(jdbc-positions.get(previous)-1);
    }
    // iBATIS binds the indexed path, while an outer property uses only
    // the matching prefix of the current iteration stack.
    private static String indexedProperty(String property,String iteration,int at) throws TemplatePaths.Unresolved {
        int bracket=property.indexOf("[]");
        if (bracket<0) return property;
        StringBuilder indexed=new StringBuilder();
        int pos=0,frame=0;
        while (bracket>=0) {
            int dot=iteration.indexOf('.',frame),slash=iteration.indexOf('/',frame);
            if (dot<frame || slash<=dot+1) throw new TemplatePaths.Unresolved("IBATIS_ITERATE_BIND_REQUIRED",at);
            indexed.append(property,pos,bracket+1).append(iteration,dot+1,slash).append(']');
            frame=slash+1;
            pos=bracket+2;
            bracket=property.indexOf("[]",pos);
        }
        return indexed.append(property,pos,property.length()).toString();
    }

    // Statement and variant identify the enclosing path. Compare each physical bind in order
    // even when repeated properties render to identical SQL and JDBC marker text.
    String scopeHash(TemplatePaths.PathText path) throws TemplatePaths.Unresolved {
        return FileInput.<TemplatePaths.Unresolved>hashUtf8Checked(trace->writeScope(path,trace));
    }

    private void writeScope(TemplatePaths.PathText path,java.io.Writer trace)
            throws TemplatePaths.Unresolved,java.io.IOException {
        for (int i=0;i<markers.size();i++) {
            if ((i&255)==0) SqlEngine.checkAnalysisCancellation();
            int start=markerOffset(i);
            int leaf=path.bindingLeaf(start,ends.get(i),legacy);
            if (leaf<0) throw unresolved(start);
            XmlText part=path.parts.get(leaf);
            String raw=name(bindingBody(i));
            String resolved=legacy?indexedProperty(raw,part.iteration,start):path.bindingOwner(raw,part.iteration,start);
            if (declared!=null) trace.append(declared.get(i)).append(';');
            if (!legacy) {
                List<String> sources=path.inputProperties(raw,start);
                if (sources.size()>1) {
                    trace.append("COALESCE/").append(Integer.toString(sources.size())).append(':');
                    for (String source:sources)
                        trace.append(Integer.toString(source.length())).append(':').append(source);
                }
            }
            trace.append(Integer.toString(i+1)).append(':').append(raw).append(':').append(resolved).append(':')
                    .append(part.iteration).append(':').append(String.valueOf(types.get(i))).append(':')
                    .append(callable?modes.get(i):"IN").append(':').append(String.valueOf(outputScales.get(i+1))).append(';');
        }
    }
    List<TextEdit> verify(SqlPlan plan,DialectProfile target,int limit) throws TemplatePaths.Unresolved {
        int missing=types.indexOf(null);
        if (missing>=0) throw unresolved(markerOffset(missing));
        TextEdit.Preview revised=new TextEdit.Preview(template,limit);
        List<TextEdit> edits=new ArrayList<>();
        for (TextEdit edit:plan.edits) {
            if (!edit.matchesSource(sql)) throw unresolved(leading);
            Span range=new Span(original(edit.range.start),original(edit.range.end));
            TextEdit mapped=edit.remap(range,edit.original,edit.replacement);
            if (!revised.append(mapped)) throw unresolved(range.start);
            edits.add(mapped);
        }
        if (revised.oversized()) throw new TemplatePaths.Unresolved("PATCH_SIZE_LIMIT",leading);
        MapperBindings after;
        try {
            after=new MapperBindings(revised.finish(),target,legacy,nativeStyle,callable,declared);
        } catch (TemplatePaths.Unresolved issue) {
            throw issue.at(TextEdit.originalOffset(issue.offset,edits));
        }
        // Match physical template spans even when repeated names collapse to the same JDBC slot.
        int next=0,delta=0;
        for (int i=0;i<ends.size();i++) {
            if ((i&255)==0) SqlEngine.checkAnalysisCancellation();
            int start=markerOffset(i);
            while (next<edits.size() && edits.get(next).range.end<=start) {
                TextEdit change=edits.get(next++);
                delta+=change.replacement.length()-change.original.length();
            }
            if (i>=after.markers.size() || !markers.get(i).equals(after.markers.get(i)) ||
                    (nativeStyle==null?!Objects.equals(types.get(i),after.types.get(i)):
                            !occurrences.get(i).equals(after.occurrences.get(i))) ||
                    callable && (!modes.get(i).equals(after.modes.get(i)) ||
                            !Objects.equals(outputScales.get(i+1),after.outputScales.get(i+1))) ||
                    ends.get(i)+delta!=after.ends.get(i) ||
                    next<edits.size() && edits.get(next).range.start<ends.get(i)) throw unresolved(start);
        }
        if (after.markers.size()>markers.size())
            throw unresolved(TextEdit.originalOffset(after.markerOffset(markers.size()),edits));
        if (!logical.equals(after.logical)) throw unresolved(argumentOffset());
        if (!plan.candidate.equals(after.sql)) {
            int mismatch=0,limitAt=Math.min(plan.candidate.length(),after.sql.length());
            while (mismatch<limitAt && plan.candidate.charAt(mismatch)==after.sql.charAt(mismatch)) {
                if ((mismatch&8191)==0) SqlEngine.checkAnalysisCancellation();
                mismatch++;
            }
            throw unresolved(TextEdit.originalOffset(after.original(mismatch),edits));
        }
        return edits;
    }
}
