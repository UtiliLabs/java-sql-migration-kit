package io.utililabs.jsm.extract;

import io.utililabs.jsm.sql.*;
import java.util.*;
import javax.xml.stream.XMLStreamException;

/** Selects a container reader after discovery. Every reader returns file-relative units to the same patch verifier. */
public final class FileExtractors {
    private final DialectProfile from, to;
    private final SqlEngine engine;
    private final ScriptPlanner planner;
    private final boolean myBatisDtdHttps;
    final String profileDiagnostic;

    public FileExtractors(DialectProfile from, DialectProfile to, SqlEngine engine, ScriptPlanner planner) {
        this(from,to,engine,planner,false);
    }

    public FileExtractors(DialectProfile from,DialectProfile to,SqlEngine engine,ScriptPlanner planner,boolean myBatisDtdHttps) {
        this(from,to,engine,planner,myBatisDtdHttps,"");
    }

    /** An unavailable schema still supplies a dialect for locating independent blocks. */
    public FileExtractors(DialectProfile from,DialectProfile to,SqlEngine engine,ScriptPlanner planner,
                          boolean myBatisDtdHttps,String profileDiagnostic) {
        if (from==null || to==null || engine==null || planner==null || profileDiagnostic==null)
            throw new IllegalArgumentException("SQL_ENGINE_CONFIGURATION_REQUIRED");
        this.profileDiagnostic=profileDiagnostic;
        this.from = from;
        this.to = to;
        this.engine = engine;
        this.planner = planner;
        this.myBatisDtdHttps=myBatisDtdHttps;
    }

    public FileExtractors withParameterStyle(ParameterStyle style) {
        SqlEngine scoped=engine.withParameterStyle(style);
        return new FileExtractors(from,to,scoped,planner.withEngine(scoped),myBatisDtdHttps,profileDiagnostic);
    }

    DialectProfile origin() { return from; }
    public ScriptPlanner scripts() { return planner; }

    /** Classify decoded content only when the user has not supplied an extraction rule. */
    public String detect(String extension,String source,boolean xml) {
        if (source==null) throw new IllegalArgumentException("SOURCE_TEXT_REQUIRED");
        SqlEngine.checkAnalysisCancellation();
        if (extension==null) extension="";
        if (xml) {
            int at=0;
            while (at<source.length() && Character.isWhitespace(source.charAt(at))) {
                if ((++at&4095)==0) SqlEngine.checkAnalysisCancellation();
            }
            if (at<source.length() && source.charAt(at)=='<') return "xml";
        }
        // A declaration header is stronger than a suffix. Never search for a
        // class declaration inside a scalar, SQL literal or annotation value.
        if (EmbeddedQueries.javaSource(source)) return "java";
        if (configuration(extension) || "jpql".equals(extension) || "hql".equals(extension)) return extension;
        // A line of dashes can be a SQL comment in a standalone script.
        boolean scriptFile="sql".equals(extension) || "java".equals(extension) || "xml".equals(extension);
        if (scriptFile && ScriptLayout.looksLikeScript(source,from.dialect)) return "sql";
        String container=EmbeddedQueries.structuredKind(source);
        if (!container.isEmpty()) return container;
        // A Unicode escape at the start of a key also looks like a client
        // command. Only a complete series of encoded assignments wins here.
        if (!xml && !"sql".equals(extension) && !"java".equals(extension) &&
                PropertyLine.encodedAssignments(source)) return "properties";
        if (!scriptFile && ScriptLayout.looksLikeScript(source,from.dialect)) return "sql";
        if ("java".equals(extension)) return "java";
        return "blocks".equals(extension)?"":extension;
    }

    private static boolean configuration(String kind) {
        return "json".equals(kind) || "yaml".equals(kind) || "yml".equals(kind) || "properties".equals(kind);
    }

    public List<UnitPlan> blocks(String source,String start,String end,String include,Set<String> fragments,
                                 Map<String,String> lineComments,java.util.function.Consumer<MapperSymbol> symbols) {
        return blocks(source,start,end,include,fragments,lineComments,symbols,null);
    }

    public List<UnitPlan> blocks(String source,String start,String end,String include,Set<String> fragments,
                                 Map<String,String> lineComments,java.util.function.Consumer<MapperSymbol> symbols,
                                 java.util.function.Function<String,FileExtractors> profiles) {
        return QueryBlocks.planReferences(source,start,end,include,fragments,lineComments,from,to,planner,engine.limits,symbols,profiles);
    }

    public List<UnitPlan> plan(String kind, String source, String extension, List<String> keys,
                               String start,String end,java.util.function.Consumer<MapperSymbol> symbols) throws XMLStreamException {
        return plan(kind,source,extension,keys,start,end,symbols,null);
    }
    public List<UnitPlan> plan(String kind,String source,String extension,List<String> keys,String start,String end,
                               java.util.function.Consumer<MapperSymbol> symbols,java.util.function.Consumer<MapperXml> defer) throws XMLStreamException {
        if (source==null) throw new IllegalArgumentException("SOURCE_TEXT_REQUIRED");
        if (kind==null || symbols==null) throw new IllegalArgumentException("SOURCE_FORMAT_REQUIRED");
        SqlEngine.checkAnalysisCancellation();
        if (configuration(kind) || "xml".equals(kind))
            keys=io.utililabs.jsm.internal.InputSnapshot.list(keys,String.class,"SOURCE_FORMAT_REQUIRED");
        switch (kind) {
            case "jpql": case "hql":
                UnitPlan dependency=EmbeddedQueries.ormDependency(source,kind,offset->offset);
                return dependency==null?Collections.emptyList():Collections.singletonList(dependency);
            case "blocks": return QueryBlocks.plan(source, start, end, from, to, planner);
            case "yaml": case "yml": case "json": case "properties":
                List<UnitPlan> structured=StructuredQueries.plan(source, kind, keys, engine.limits.maxParseDepth, from, to, planner);
                if (keys.isEmpty() && structured.size()==1) {
                    UnitPlan failure=structured.get(0);
                    switch (failure.diagnostic) {
                        case "STRUCTURED_SYNTAX":
                        case "STRUCTURED_SQL_CONTAINER_AMBIGUOUS":
                            return unresolvedHost(source,failure);
                        case "STRUCTURED_DUPLICATE_KEY":
                            // Successive SQL statements can look like repeated
                            // assignment keys. Keep both the host error and the
                            // actual statement locations, without edit rights.
                            if (ScriptLayout.looksLikeScript(source,from.dialect))
                                return unresolvedHost(source,failure);
                            break;
                        default: break;
                    }
                }
                return structured;
            case "java":
                // Java syntax can also be an unquoted configuration scalar.
                // A conflicting host must not contribute callable symbols or edits.
                if (configuration(extension))
                    return unresolvedHost(source,new UnitPlan("java-source",0,"JAVA_CONFIGURATION_AMBIGUOUS",
                            Collections.emptyList(),"","",-1));
                JdbcSource java;
                try { java = new JdbcSource(source,engine.limits.maxParseDepth); }
                catch (JdbcSource.SourceProblem ex) {
                    UnitPlan failure=new UnitPlan("java-source",ex.offset,ex.getMessage(),Collections.emptyList(),"","",-1);
                    return "JAVA_PARSE_INCOMPLETE".equals(ex.getMessage())?unresolvedHost(source,failure):
                            Collections.singletonList(failure);
                }
                return java.plan(from, to, engine,symbols);
            case "xml":
                if (!keys.isEmpty()) return StructuredQueries.plan(source,kind,keys,engine.limits.maxParseDepth,from,to,planner);
                MapperXml xml;
                try { xml=new MapperXml(source,engine.limits.maxParseDepth); }
                catch (MapperXml.Incomplete incomplete) { return incomplete.findings; }
                if (xml.isOrmMapping()) return xml.ormQueries(from,to,engine,symbols);
                if (xml.isPersistenceConfiguration()) return xml.persistenceDeclarations(symbols);
                if (xml.isMapper()) {
                    xml.symbols(symbols);
                    if (defer!=null) { defer.accept(xml); return Collections.emptyList(); }
                }
                if (defer!=null && (xml.isProviderConfiguration() || myBatisDtdHttps && xml.isMyBatisDtdDocument())) {
                    defer.accept(xml); return Collections.emptyList();
                }
                return xml.isMapper() ? xml.plan(from,to,engine,symbols) : xml.embedded(from);
            default: return EmbeddedQueries.candidates(source,from,false);
        }
    }

    // The host failure remains authoritative. Lexical candidates carry only
    // coordinates and must not grant edit rights or a complete SQL count.
    private List<UnitPlan> unresolvedHost(String source,UnitPlan failure) {
        List<UnitPlan> candidates=EmbeddedQueries.candidates(source,from,false);
        if (candidates.isEmpty()) return Collections.singletonList(failure);
        List<UnitPlan> findings=new ArrayList<>(1+candidates.size());
        findings.add(failure);
        findings.addAll(candidates);
        return findings;
    }

}
