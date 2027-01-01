package io.utililabs.jsm.extract;

import io.utililabs.jsm.internal.InputSnapshot.InvalidInput;

import io.utililabs.jsm.source.Span;
import io.utililabs.jsm.source.TextEdit;
import io.utililabs.jsm.sql.*;
import java.util.*;

/** The declared container owns marker lines. Every SQL span is validated before extraction completes. */
public final class QueryBlocks {
    public static List<UnitPlan> plan(String source,String open,String close,DialectProfile from,DialectProfile to,
                                      ScriptPlanner planner) {
        if (planner==null || from==null || to==null) throw new InvalidInput("SQL_INPUT_REQUIRED");
        List<Block> original=new ArrayList<>();
        Boundary incomplete=null;
        try { scan(source,open,close,from,planner,original); }
        catch (Boundary uncertain) {
            if (uncertain.exhausted()) return protectedUnits(new ArrayList<>(),uncertain,uncertain.offset);
            incomplete=uncertain;
        }
        List<UnitPlan> units=new ArrayList<>();
        int[] boundaries=new int[original.size()+1];
        int number=0;
        BitSet independent=new BitSet();
        boolean unresolved=false;
        for (Block block:original) {
            SqlEngine.checkAnalysisCancellation();
            Standalone result=standalone(source,block,from,to,planner,false);
            units.addAll(result.units);
            boundaries[++number]=units.size();
            if (result.isolated) independent.set(number-1);
            unresolved|=result.unresolved;
        }
        if (incomplete!=null) return protectedUnits(units,incomplete,incomplete.offset);
        TextEdit.Preview candidate=planner.preview(source);
        for (int i=0;i<original.size();i++) {
            Span span=original.get(i).sql;
            for (int j=boundaries[i];j<boundaries[i+1];j++) {
                UnitPlan unit=units.get(j);
                if (unresolved && !independent.get(i) && !unit.edits.isEmpty()) {
                    units.set(j,unit.revised(unit.offset,"BLOCK_DEPENDENCY_REQUIRED",Collections.emptyList(),unit.sqlUnits));
                    continue;
                }
                for (TextEdit edit:unit.edits) {
                    if (edit.range.start<span.start || edit.range.end>span.end || !candidate.append(edit))
                        return UnitPlan.rejectEdits(units,"PATCH_CONFLICT");
                }
            }
        }
        if (!candidate.isEmpty()) {
            if (candidate.oversized()) return UnitPlan.rejectEdits(units,"PATCH_SIZE_LIMIT");
            SqlEngine.checkAnalysisCancellation();
            List<Block> target;
            try {
                target=read(candidate.finish(),open,close,to,planner);
            } catch (IllegalArgumentException ex) {
                if (ex.getMessage()==null || !ex.getMessage().startsWith("BLOCK_")) throw ex;
                return UnitPlan.rejectEdits(units,ex.getMessage());
            }
            if (target.size()!=original.size()) return UnitPlan.rejectEdits(units,"BLOCK_MARKER_CONFLICT");
            UnitPlan.Coverage coverage=UnitPlan.Coverage.of(source,candidate.finish(),units);
            for (int i=0;i<target.size();i++) {
                if (!target.get(i).id.equals(original.get(i).id)) return UnitPlan.rejectEdits(units,"BLOCK_ID_CONFLICT");
                Span before=original.get(i).sql,after=target.get(i).sql;
                if (!coverage.match(before.start,before.end,after.start,after.end))
                    return UnitPlan.rejectEdits(units,"BLOCK_MARKER_CONFLICT");
            }
            if (!coverage.complete()) return UnitPlan.rejectEdits(units,"BLOCK_MARKER_CONFLICT");
        }
        return units;
    }
    static final class Standalone {
        final List<UnitPlan> units=new ArrayList<>();
        boolean isolated,unresolved;
        String expected;
    }

    // Publish all outcomes for one block only after mapping every statement.
    static Standalone standalone(String source,Block block,DialectProfile from,DialectProfile to,
                                 ScriptPlanner planner,boolean replay) {
        Standalone result=new Standalone();
        int count=-1;
        try {
            String sql=block.sql.in(source);
            ScriptPlanner.Analysis analysis=planner.inspect(sql,from,to);
            count=analysis.statementCount();
            result.isolated=analysis.independentRead();
            result.unresolved=!analysis.aggregate.diagnostic.isEmpty();
            List<TextEdit> local=result.isolated?analysis.verifiedEdits:analysis.aggregate.edits;
            TextEdit.Preview partial=replay && result.unresolved && !local.isEmpty()?planner.preview(sql):null;
            List<TextEdit> edits=new ArrayList<>(local.size());
            for (TextEdit edit:local) {
                if (partial!=null && !partial.append(edit)) throw new Boundary("PATCH_CONFLICT",block.sql.start);
                Span range=new Span(block.sql.start+edit.range.start,block.sql.start+edit.range.end);
                edits.add(edit.remap(range,edit.original,edit.replacement));
            }
            if (partial!=null && partial.oversized()) throw new Boundary("PATCH_SIZE_LIMIT",block.sql.start);
            if (!result.unresolved) result.expected=analysis.aggregate.candidate;
            else if (partial!=null) result.expected=partial.finish();
            UnitPlan.addScript(result.units,block.id,analysis,edits,offset->block.sql.start+offset);
            return result;
        } catch (RuntimeException failure) {
            Standalone failed=new Standalone();
            failed.units.add(blockFailure(block,failure,count));
            failed.unresolved=true;
            return failed;
        }
    }

    static UnitPlan blockFailure(Block block,RuntimeException failure,int count) {
        if (failure instanceof java.util.concurrent.CancellationException) throw failure;
        if (failure instanceof Boundary)
            return new UnitPlan(block.id,((Boundary)failure).offset,failure.getMessage(),Collections.emptyList(),"","",count);
        return new UnitPlan(block.id,block.sql.start,"BLOCK_INTERNAL_FAILURE",Collections.emptyList(),
                SqlPlan.defectSignature(failure),"",count);
    }

    public static final class Block {
        public final String id;
        public final Span sql;
        final FileExtractors origin;
        Block(String id,Span sql,FileExtractors origin) {
            this.id=id; this.sql=sql; this.origin=origin;
        }
    }
    public static List<Block> read(String source,String open,String close,Dialect db) {
        return read(source,open,close,new DialectProfile(db,null),null);
    }
    private static final java.util.regex.Pattern ID=java.util.regex.Pattern.compile("[\\p{L}\\p{N}_.-]{1,128}");

    public static boolean referenceDirective(String marker,DialectProfile profile) {
        int field=marker==null?-1:marker.indexOf("{id}");
        if (field<2 || profile==null) return false;
        String prefix=marker.substring(0,field);
        return prefix.matches("[A-Za-z][A-Za-z0-9_]{0,63}[ \\t]+") &&
                !ScriptLayout.reservedHead(prefix.trim(),profile);
    }

    public static void validateReferences(String open,String close,String include,List<String> ids) {
        validateMarkers(open,close);
        validateMarkers(include,close);
        if (!open.contains("{id}") || include.indexOf("{id}")<=0 || ids==null || ids.isEmpty() || ids.size()>1024)
            throw new InvalidInput("BLOCK_REFERENCE_FORMAT_REQUIRED");
        String prefix=include.substring(0,include.indexOf("{id}"));
        String start=open.substring(0,open.indexOf("{id}"));
        if (prefix.startsWith(start) || start.startsWith(prefix) || close.startsWith(prefix))
            throw new InvalidInput("BLOCK_MARKER_CONFLICT");
        Set<String> unique=new HashSet<>();
        for (String id:ids) if (id==null || !ID.matcher(id).matches() || !unique.add(id))
            throw new InvalidInput("BLOCK_ID_INVALID");
    }

    public static void validateComments(String open,String close,String include,Map<String,String> comments,ParameterStyle style) {
        for (Map.Entry<String,String> entry:comments.entrySet()) {
            String key=entry.getKey(),prefix=entry.getValue();
            // A standalone, explicitly named container directive. Never admit
            // bare operators, SQL comment introducers or variable prefixes.
            if (key==null || !"*".equals(key) && !ID.matcher(key).matches() ||
                    prefix==null || !prefix.matches("(?:/{2}|%%|!!)[A-Za-z_][A-Za-z_0-9-]{0,47}"))
                throw new InvalidInput("BLOCK_COMMENT_FORMAT_REQUIRED");
            for (String marker:Arrays.asList(open,close,include)) if (marker!=null) {
                String literal=marker.split("\\{id\\}",-1)[0];
                if (literal.startsWith(prefix) || prefix.startsWith(literal))
                    throw new InvalidInput("BLOCK_MARKER_CONFLICT");
            }
            if (style!=null) style.requireDistinctMarker(prefix);
        }
    }

    // A lost boundary invalidates the file patch, not the evidence already
    // obtained for complete statements. Never expose a candidate offset.
    private static List<UnitPlan> protectedUnits(List<UnitPlan> units,Boundary failure,int offset) {
        UnitPlan.rejectEdits(units,"BLOCK_DEPENDENCY_REQUIRED");
        units.add(new UnitPlan(failure.queryId,offset,failure.getMessage(),Collections.emptyList(),"","",-1));
        return units;
    }

    private static final class View {
        final List<Block> blocks=new ArrayList<>();
        final List<Span> comments=new ArrayList<>();
        final String sql;
        final Boundary incomplete;
        View(String text,String open,String close,String include,Map<String,String> rules,
             DialectProfile profile,ScriptPlanner planner,java.util.function.Function<String,FileExtractors> profiles) {
            Boundary failure=null;
            try { scan(text,open,close,profile,planner,blocks,include,rules,comments,profiles); }
            catch (Boundary uncertain) { failure=uncertain; }
            if (failure!=null && failure.exhausted()) throw failure;
            incomplete=failure;
            if (comments.isEmpty()) { sql=text; return; }
            char[] view=text.toCharArray();
            for (Span comment:comments) Arrays.fill(view,comment.start,comment.end,' ');
            sql=new String(view);
        }
    }

    static List<UnitPlan> planReferences(String text,String open,String close,String include,Set<String> ids,
                                         Map<String,String> lineComments,
                                         DialectProfile from,DialectProfile to,ScriptPlanner planner,
                                         io.utililabs.jsm.api.Limits limits,java.util.function.Consumer<MapperSymbol> symbols,
                                         java.util.function.Function<String,FileExtractors> profiles) {
        List<UnitPlan> result=new ArrayList<>();
        try {
            if (include!=null && (!referenceDirective(include,from) || !referenceDirective(include,to)))
                throw new Boundary("BLOCK_REFERENCE_CONFLICT",0);
            View original=new View(text,open,close,include,lineComments,from,planner,profiles);
            BlockReferences graph=new BlockReferences(original.sql,original.blocks,include,ids,planner,from,limits);
            graph.index(symbols);
            result=graph.plan(from,to,planner);
            if (original.incomplete!=null)
                return protectedUnits(result,original.incomplete,original.incomplete.offset);
            TextEdit.Preview preview=planner.preview(text);
            int cursor=0;
            int[] mapped=new int[original.comments.size()];
            for (UnitPlan unit:result) for (TextEdit edit:unit.edits) {
                while (cursor<original.comments.size() && original.comments.get(cursor).end<edit.range.start) {
                    mapped[cursor]=original.comments.get(cursor).start+(int)(preview.length()-text.length());
                    cursor++;
                }
                if (cursor<original.comments.size() && original.comments.get(cursor).start<=edit.range.end)
                    return UnitPlan.rejectEdits(result,"BLOCK_COMMENT_CONFLICT");
                if (!preview.append(edit)) return UnitPlan.rejectEdits(result,"PATCH_CONFLICT");
            }
            if (preview.isEmpty()) return result;
            if (preview.oversized()) return UnitPlan.rejectEdits(result,"PATCH_SIZE_LIMIT");
            String candidate=preview.finish();
            View after;
            BlockReferences target;
            try {
                after=new View(candidate,open,close,include,lineComments,to,planner,null);
                if (after.incomplete!=null) throw after.incomplete;
                target=new BlockReferences(after.sql,after.blocks,include,ids,planner,to,limits);
            } catch (Boundary error) {
                List<TextEdit> edits=new ArrayList<>();
                for (UnitPlan unit:result) edits.addAll(unit.edits);
                return protectedUnits(result,error,TextEdit.originalOffset(error.offset,edits));
            }
            if (original.comments.size()!=after.comments.size()) throw new Boundary("BLOCK_COMMENT_CONFLICT",0);
            for (int i=0;i<original.comments.size();i++) {
                Span old=original.comments.get(i),now=after.comments.get(i);
                int position=i<cursor?mapped[i]:old.start+(candidate.length()-text.length());
                if (position!=now.start || old.end-old.start!=now.end-now.start ||
                        !text.regionMatches(old.start,candidate,now.start,old.end-old.start))
                    throw new Boundary("BLOCK_COMMENT_CONFLICT",old.start);
            }
            graph.verify(target,UnitPlan.Coverage.of(text,candidate,result));
            return result;
        } catch (Boundary error) {
            return protectedUnits(result,error,error.offset);
        }
    }

    public static void validateMarkers(String open,String close) {
        if (open==null || close==null || open.isEmpty() || close.isEmpty() || open.length()>256 || close.length()>256 ||
                !open.equals(open.trim()) || !close.equals(close.trim()) || open.equals(close) ||
                open.indexOf('\n')>=0 || open.indexOf('\r')>=0 || close.indexOf('\n')>=0 || close.indexOf('\r')>=0 ||
                open.indexOf("{id}")!=open.lastIndexOf("{id}") || close.contains("{id}") || open.equals("{id}"))
            throw new InvalidInput("BLOCK_MARKER_CONFLICT");
        String overlap=markerId(open,close);
        if (overlap!=null && ID.matcher(overlap).matches()) throw new InvalidInput("BLOCK_MARKER_CONFLICT");
    }

    private static List<Block> read(String source,String open,String close,DialectProfile db,ScriptPlanner planner) {
        List<Block> blocks=new ArrayList<>();
        scan(source,open,close,db,planner,blocks);
        return Collections.unmodifiableList(blocks);
    }

    static final class Boundary extends IllegalArgumentException {
        private static final long serialVersionUID=1L;
        final int offset;
        final String queryId;
        boolean exhausted() { return "REFERENCE_INDEX_LIMIT".equals(getMessage()); }
        Boundary(String code,int offset) { this(code,offset,""); }
        Boundary(String code,int offset,String queryId) {
            super(code);
            this.offset=offset;
            this.queryId=queryId;
        }
    }

    private static void scan(String source,String open,String close,DialectProfile db,ScriptPlanner planner,List<Block> blocks) {
        scan(source,open,close,db,planner,blocks,null,Collections.emptyMap(),Collections.emptyList(),null);
    }
    private static void scan(String source,String open,String close,DialectProfile db,ScriptPlanner planner,
                             List<Block> blocks,String include,Map<String,String> rules,List<Span> comments,
                             java.util.function.Function<String,FileExtractors> profiles) {
        if (source==null || db==null) throw new InvalidInput("SQL_INPUT_REQUIRED");
        validateMarkers(open,close);
        if (planner!=null) planner.checkBlockMarkers(open,close);
        SqlLexer boundaries=planner==null?new SqlLexer(source,db,SqlLexer.Templates.NONE):planner.blockLexer(source,db);
        FileExtractors origin=null;
        Map<FileExtractors,SqlLexer> lexers=new IdentityHashMap<>();
        int field=open.indexOf("{id}");
        String prefix=field<0?open:open.substring(0,field);
        Set<String> ids=new HashSet<>();
        String id=null;
        int start=0,lexicalStart=0;
        String reference=include==null?null:include.substring(0,include.indexOf("{id}"));
        // Bound retained coordinates before allocating a graph or indexing
        // profiles. Quoted lookalikes consume no directive slots.
        int checkpoint=0,remaining=MapperSymbol.MAX_SITES;
        for (int line=0;line<source.length();) {
            if (line>=checkpoint) {
                SqlEngine.checkAnalysisCancellation();
                checkpoint=line>Integer.MAX_VALUE-8192?Integer.MAX_VALUE:line+8192;
            }
            int end=line;
            while (end<source.length() && source.charAt(end)!='\n' && source.charAt(end)!='\r') {
                if ((++end&8191)==0) SqlEngine.checkAnalysisCancellation();
            }
            int next=end;
            if (next<source.length() && source.charAt(next)=='\r') next++;
            if (next<source.length() && source.charAt(next)=='\n') next++;
            String marker=source.substring(line,end).trim();
            String rule=id==null || rules.isEmpty()?null:rules.getOrDefault(id,rules.get("*"));
            boolean annotation=rule!=null && marker.startsWith(rule) && (marker.length()==rule.length() ||
                    marker.charAt(rule.length())==' ' || marker.charAt(rule.length())=='\t');
            boolean use=reference!=null && marker.startsWith(reference);
            if (id!=null && (annotation || use || marker.equals(close) || marker.startsWith(prefix))) {
                int at=line;
                while (at<end && source.charAt(at)<=' ') at++;
                try {
                    if (!boundaries.blockBoundary(lexicalStart,at)) {
                        line=next;
                        continue;
                    }
                } catch (SqlProblem ex) {
                    if ("CANCELLED".equals(ex.getMessage())) throw new java.util.concurrent.CancellationException();
                    throw new Boundary("BLOCK_SQL_BOUNDARY_UNCERTAIN",ex.offset,id);
                }
                if (annotation || use) {
                    if (--remaining<0) throw new Boundary("REFERENCE_INDEX_LIMIT",at,id);
                    if (annotation) comments.add(new Span(line,end));
                    lexicalStart=next;
                    line=next;
                    continue;
                }
            }
            String opened=marker.equals(close)?null:identifier(open,marker,blocks.size()+1,line);
            if (opened!=null) {
                if (--remaining<0) throw new Boundary("REFERENCE_INDEX_LIMIT",line,opened);
                if (id!=null || !ids.add(opened)) throw new Boundary("BLOCK_MARKER_CONFLICT",line);
                start=next; lexicalStart=next; id=opened;
                if (profiles!=null) {
                    origin=profiles.apply(id);
                    if (origin==null) throw new Boundary("SOURCE_PROFILE_CONFLICT",line,id);
                    if (include!=null && !referenceDirective(include,origin.origin()))
                        throw new Boundary("BLOCK_REFERENCE_CONFLICT",line,id);
                    boundaries=lexers.computeIfAbsent(origin,f->f.scripts().blockLexer(source,f.origin()));
                }
            } else if (marker.equals(close)) {
                if (id==null) throw new Boundary("BLOCK_CLOSE_WITHOUT_START",line);
                Span span=new Span(start,line);
                blocks.add(new Block(id,span,origin));
                id=null;
            }
            line=next;
        }
        if (id!=null) throw new Boundary("BLOCK_END_REQUIRED",start,id);
        if (blocks.isEmpty()) throw new Boundary("BLOCK_START_REQUIRED",0);
    }
    private static String identifier(String open,String line,int number,int offset) {
        if (!open.contains("{id}")) return line.equals(open)?"block-"+number:null;
        String id=markerId(open,line);
        if (id!=null && !ID.matcher(id).matches()) throw new Boundary("BLOCK_ID_INVALID",offset);
        return id;
    }

    static String markerId(String open,String line) {
        int field=open.indexOf("{id}");
        if (field<0 || line.length()<open.length()-4 || !line.regionMatches(0,open,0,field)) return null;
        int suffix=open.length()-field-4;
        return line.regionMatches(line.length()-suffix,open,field+4,suffix)?
                line.substring(field,line.length()-suffix):null;
    }
}
