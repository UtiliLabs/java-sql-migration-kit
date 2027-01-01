package io.utililabs.jsm.extract;

import io.utililabs.jsm.api.Limits;
import io.utililabs.jsm.extract.QueryBlocks.Block;
import io.utililabs.jsm.extract.QueryBlocks.Boundary;
import io.utililabs.jsm.source.Span;
import io.utililabs.jsm.source.TextEdit;
import io.utililabs.jsm.sql.*;
import java.util.*;

/** File-local, whole-line references. SQL analysis stays in ScriptPlanner. */
final class BlockReferences {
    private static final class Segment {
        final Span raw;
        final String reference;
        final Node dependency;
        List<TextEdit> vote;
        Segment(int start,int end,String reference) { this(start,end,reference,null); }
        Segment(int start,int end,String reference,Node dependency) {
            this.dependency=dependency;
            raw=new Span(start,end);
            this.reference=reference;
        }
    }
    private static final class Node {
        final Block block;
        final boolean fragment;
        final List<Segment> parts=new ArrayList<>();
        final List<Node> neighbors=new ArrayList<>();
        final List<Node> consumers=new ArrayList<>();
        int pending,height=1;
        long work,expandedSize,fragmentCharacters;
        int group=-1,offset,count;
        String problem="",expected;
        UnitPlan plan;
        List<UnitPlan> outcomes;
        boolean isolated;
        Node(Block block,boolean fragment) {
            this.block=block;
            this.fragment=fragment;
            count=fragment?0:-1;
            offset=block.sql.start;
        }
    }
    private final String text;
    private final Limits limits;
    private final Map<String,Node> nodes=new LinkedHashMap<>();
    private int remaining=65536;
    private long characters;

    BlockReferences(String text,List<Block> blocks,String include,Set<String> ids,ScriptPlanner planner,
                    DialectProfile profile,Limits limits) {
        this.text=text;
        this.limits=limits;
        characters=4L*limits.maxFileBytes;
        for (Block block:blocks) nodes.put(block.id,new Node(block,ids.contains(block.id)));
        SqlLexer fallback=planner.blockLexer(text,profile);
        Map<FileExtractors,SqlLexer> lexers=new IdentityHashMap<>();
        String prefix=include==null?null:include.substring(0,include.indexOf("{id}"));
        for (Node node:nodes.values()) {
            SqlEngine.checkAnalysisCancellation();
            FileExtractors origin=node.block.origin;
            SqlLexer lexer=origin==null?fallback:lexers.computeIfAbsent(origin,f->f.scripts().blockLexer(text,f.origin()));
            int start=node.block.sql.start,end=node.block.sql.end;
            for (int line=start;prefix!=null && line<end;) {
                int next=line;
                while (next<end && text.charAt(next)!='\r' && text.charAt(next)!='\n') {
                    if ((next&4095)==0) SqlEngine.checkAnalysisCancellation();
                    next++;
                }
                int at=line,tail=next;
                while (at<tail && text.charAt(at)<=' ') at++;
                while (tail>at && text.charAt(tail-1)<=' ') tail--;
                if (next<end && text.charAt(next)=='\r') next++;
                if (next<end && text.charAt(next)=='\n') next++;
                if (at<tail && text.startsWith(prefix,at)) {
                    try {
                        if (!lexer.blockBoundary(start,at)) { line=next; continue; }
                    } catch (SqlProblem issue) {
                        if ("CANCELLED".equals(issue.getMessage())) throw new java.util.concurrent.CancellationException();
                        throw new Boundary("BLOCK_SQL_BOUNDARY_UNCERTAIN",issue.offset);
                    }
                    String id=QueryBlocks.markerId(include,text.substring(at,tail));
                    Node target=nodes.get(id);
                    if (target==null || !target.fragment) {
                        node.problem="BLOCK_REFERENCE_REQUIRED";
                        node.offset=at;
                    } else {
                        if (node.block.origin!=target.block.origin) {
                            node.problem="SOURCE_PROFILE_CONFLICT";
                            node.offset=at;
                        }
                        node.neighbors.add(target);
                        target.neighbors.add(node);
                        target.consumers.add(node);
                        node.pending++;
                    }
                    if (start<line) node.parts.add(new Segment(start,line,null));
                    node.parts.add(new Segment(at,next,id==null?"":id,target!=null && target.fragment?target:null));
                    start=next;
                }
                line=next;
            }
            if (start<end) node.parts.add(new Segment(start,end,null));
        }
        measure();
    }

    // Count each include with its multiplicity before expanding any root. Saturating
    // costs prevent an exponential or cyclic declaration from starving other groups.
    private void measure() {
        Deque<Node> ready=new ArrayDeque<>();
        for (Node node:nodes.values()) {
            SqlEngine.checkAnalysisCancellation();
            if (node.pending==0) ready.addLast(node);
            if (node.fragment) node.work=node.parts.size();
            for (Segment piece:node.parts) if (piece.reference==null)
                node.expandedSize+=piece.raw.end-piece.raw.start;
        }
        while (!ready.isEmpty()) {
            SqlEngine.checkAnalysisCancellation();
            Node child=ready.removeFirst();
            if (child.problem.isEmpty()) {
                if (child.height>Math.min(64,limits.maxParseDepth)) child.problem="TEMPLATE_DEPTH_LIMIT";
                else if (child.work>65536 || child.expandedSize>limits.maxFileBytes)
                    child.problem="TEMPLATE_EXPANSION_LIMIT";
                else for (Segment edge:child.parts) if (edge.reference!=null) {
                    Node dependency=edge.dependency;
                    if (dependency==null || !dependency.problem.isEmpty()) {
                        child.problem="BLOCK_REFERENCE_REQUIRED";
                        child.offset=edge.raw.start;
                        break;
                    }
                }
            }
            for (Node parent:child.consumers) {
                parent.height=Math.max(parent.height,child.height+1);
                parent.work=Math.min(65537L,parent.work+child.work);
                parent.fragmentCharacters=Math.min(1L+limits.maxFileBytes,parent.fragmentCharacters+child.expandedSize);
                parent.expandedSize=Math.min(1L+limits.maxFileBytes,parent.expandedSize+child.expandedSize);
                if (--parent.pending==0) ready.addLast(parent);
            }
        }
        for (Node node:nodes.values()) {
            if (!node.problem.isEmpty()) continue;
            if (node.pending!=0) {
                for (Segment part:node.parts) if (part.dependency!=null && part.dependency.pending!=0) {
                    node.offset=part.raw.start;
                    break;
                }
                node.problem="BLOCK_REFERENCE_CYCLE";
            }
        }
    }

    void index(java.util.function.Consumer<MapperSymbol> symbols) {
        for (Node node:nodes.values()) {
            if (node.fragment) symbols.accept(new MapperSymbol(MapperSymbol.Kind.FRAGMENT,"blocks",
                    node.block.id,node.block.id,node.block.sql.start));
            for (Segment part:node.parts) if (part.reference!=null && !part.reference.isEmpty())
                symbols.accept(new MapperSymbol(MapperSymbol.Kind.INCLUDE,"blocks",part.reference,node.block.id,part.raw.start));
        }
    }

    private final class Expansion {
        final List<Segment> leaves=new ArrayList<>();
        final Set<Node> stack=new HashSet<>();
        final StringBuilder sql=new StringBuilder();
        void append(Node node,int at) {
            SqlEngine.checkAnalysisCancellation();
            if (node==null || !node.problem.isEmpty()) throw new Boundary("BLOCK_REFERENCE_REQUIRED",at);
            // Reserve the complete expansion before copying even the first
            // segment. A rejected root cannot consume another reader's budget.
            if (stack.isEmpty()) {
                if (node.work>remaining || node.fragmentCharacters>characters)
                    throw new Boundary("TEMPLATE_EXPANSION_LIMIT",at);
                remaining-=(int)node.work;
                characters-=node.fragmentCharacters;
            }
            if (!stack.add(node)) throw new Boundary("BLOCK_REFERENCE_CYCLE",at);
            if (stack.size()>Math.min(64,limits.maxParseDepth)) throw new Boundary("TEMPLATE_DEPTH_LIMIT",at);
            int scanned=0;
            for (Segment part:node.parts) {
                if ((scanned++&255)==0) SqlEngine.checkAnalysisCancellation();
                if (part.reference!=null) append(part.dependency,part.raw.start);
                else {
                    int size=part.raw.end-part.raw.start;
                    if (size>limits.maxFileBytes-sql.length())
                        throw new Boundary("TEMPLATE_EXPANSION_LIMIT",at);
                    leaves.add(part);
                    sql.append(text,part.raw.start,part.raw.end);
                }
            }
            stack.remove(node);
        }

        // A fragment can appear in several positions. Index occurrences,
        // not the shared segment, and only when diagnostics need coordinates.
        private int[] starts;
        int original(int offset,int fallback) {
            if (offset<0 || offset>=sql.length()) return fallback;
            if (starts==null) {
                starts=new int[leaves.size()];
                int cursor=0;
                for (int i=0;i<starts.length;i++) {
                    starts[i]=cursor;
                    Span raw=leaves.get(i).raw;
                    cursor+=raw.end-raw.start;
                }
            }
            int index=Arrays.binarySearch(starts,offset);
            if (index<0) index=-index-2;
            return leaves.get(index).raw.start+(offset-starts[index]);
        }

        void vote(List<TextEdit> edits,int fallback) {
            int index=0,start=0;
            for (Segment leaf:leaves) {
                int end=start+(leaf.raw.end-leaf.raw.start);
                List<TextEdit> proposed=new ArrayList<>();
                while (index<edits.size()) {
                    TextEdit edit=edits.get(index);
                    if (edit.range.start>=end && end<sql.length()) break;
                    if (edit.range.start<start || edit.range.end>end ||
                            start>0 && edit.range.start==start && edit.range.end==start)
                        throw new Boundary("BLOCK_REFERENCE_EDIT_CONFLICT",leaf.raw.start);
                    int shift=leaf.raw.start-start;
                    proposed.add(edit.remap(new Span(edit.range.start+shift,edit.range.end+shift),
                            edit.original,edit.replacement));
                    index++;
                }
                if (leaf.vote==null) leaf.vote=proposed;
                else if (!UnitPlan.sameEdits(leaf.vote,proposed))
                    throw new Boundary("BLOCK_REFERENCE_EDIT_CONFLICT",leaf.raw.start);
                start=end;
            }
            if (index!=edits.size()) throw new Boundary("BLOCK_REFERENCE_EDIT_CONFLICT",fallback);
        }
    }

    List<UnitPlan> plan(DialectProfile fallback,DialectProfile to,ScriptPlanner defaultPlanner) {
        Set<Integer> blocked=new HashSet<>(),changed=new HashSet<>();
        int group=0;
        for (Node root:nodes.values()) {
            if (root.group>=0) continue;
            Deque<Node> pending=new ArrayDeque<>();
            root.group=++group;
            pending.add(root);
            while (!pending.isEmpty()) {
                SqlEngine.checkAnalysisCancellation();
                Node node=pending.removeFirst();
                for (Node next:node.neighbors) if (next.group<0) {
                    next.group=group;
                    pending.addLast(next);
                }
            }
        }
        boolean unresolved=false;
        Set<Integer> unavailable=new HashSet<>();
        // Keep lexical ownership and reference edges even if metadata for one
        // profile is missing. No consumer may evaluate an unavailable fragment.
        for (Node node:nodes.values()) {
            FileExtractors origin=node.block.origin;
            if (origin!=null && !origin.profileDiagnostic.isEmpty()) {
                node.problem=origin.profileDiagnostic;
                unavailable.add(node.group);
            }
        }
        for (Node node:nodes.values()) {
            SqlEngine.checkAnalysisCancellation();
            if (unavailable.contains(node.group)) { blocked.add(node.group); continue; }
            if (!node.problem.isEmpty()) { blocked.add(node.group); continue; }
            if (node.fragment) continue;
            FileExtractors origin=node.block.origin;
            DialectProfile from=origin==null?fallback:origin.origin();
            ScriptPlanner planner=origin==null?defaultPlanner:origin.scripts();
            if (origin!=null && from.dialect==to.dialect) {
                // A standalone target-language block owns no source edits.
                // Keep it outside the fallback barrier for unresolved scripts,
                // while still protecting any shared definitions it consumes.
                node.isolated=node.neighbors.isEmpty();
                node.plan=UnitPlan.alreadyTarget(node.block.id,node.offset);
                continue;
            }
            if (node.neighbors.isEmpty()) {
                QueryBlocks.Standalone result=QueryBlocks.standalone(text,node.block,from,to,planner,true);
                node.outcomes=result.units;
                node.isolated=result.isolated;
                node.expected=result.expected;
                unresolved|=result.unresolved;
                continue;
            }
            try {
                Expansion expanded=new Expansion();
                expanded.append(node,node.offset);
                ScriptPlanner.Analysis analysis=planner.inspect(expanded.sql.toString(),from,to);
                node.isolated=analysis.independentRead();
                node.count=analysis.statementCount();
                SqlPlan aggregate=analysis.aggregate;
                node.plan=new UnitPlan(node.block.id,node.offset,aggregate.diagnostic,Collections.emptyList(),
                        aggregate.subject,aggregate.valueFlow,node.count);
                if (!aggregate.diagnostic.isEmpty()) {
                    node.problem=aggregate.diagnostic;
                    node.outcomes=new ArrayList<>();
                    UnitPlan.addCoupledScript(node.outcomes,node.block.id,analysis,Collections.emptyList(),
                            offset->expanded.original(offset,node.block.sql.end));
                    blocked.add(node.group);
                    continue;
                }
                node.plan=node.plan.withScriptEvidence(analysis);
                expanded.vote(aggregate.edits,node.offset);
                node.expected=aggregate.candidate;
                if (!aggregate.edits.isEmpty()) changed.add(node.group);
            } catch (RuntimeException failure) {
                node.plan=QueryBlocks.blockFailure(node.block,failure,node.count);
                node.problem=node.plan.diagnostic;
                node.offset=node.plan.offset;
                node.outcomes=null;
                node.expected=null;
                node.isolated=false;
                blocked.add(node.group);
            }
        }
        if (unresolved || !blocked.isEmpty()) for (Node node:nodes.values()) {
            if (!node.fragment && !node.isolated && node.plan!=null) blocked.add(node.group);
            if (node.outcomes!=null && !node.isolated) {
                UnitPlan.rejectEdits(node.outcomes,"BLOCK_DEPENDENCY_REQUIRED");
                node.expected=null;
            }
        }
        List<UnitPlan> result=new ArrayList<>();
        for (Node node:nodes.values()) {
            SqlEngine.checkAnalysisCancellation();
            if (node.outcomes!=null) { result.addAll(node.outcomes); continue; }
            List<TextEdit> edits=new ArrayList<>();
            if (blocked.contains(node.group)) {
                if (node.problem.isEmpty()) node.problem="BLOCK_DEPENDENCY_REQUIRED";
                node.expected=null;
            } else for (Segment part:node.parts) if (part.vote!=null) edits.addAll(part.vote);
            String id=node.block.id;
            UnitPlan unit;
            if (node.plan!=null && node.plan.alreadyTarget && node.problem.isEmpty()) unit=node.plan;
            else if (node.plan!=null) unit=node.plan.revised(node.offset,node.problem,edits,node.count);
            else if (node.fragment && edits.isEmpty())
                unit=UnitPlan.fragment(id,node.offset).revised(node.offset,node.problem,edits,node.count);
            else unit=new UnitPlan(id,node.offset,node.problem,edits,"","",node.count);
            if (!node.neighbors.isEmpty() && changed.contains(node.group) && !blocked.contains(node.group) &&
                    (!node.fragment || !edits.isEmpty()))
                unit=unit.coupled("block-"+node.group);
            result.add(unit);
        }
        return result;
    }

    void verify(BlockReferences target,UnitPlan.Coverage coverage) {
        Iterator<Node> after=target.nodes.values().iterator();
        for (Node node:nodes.values()) {
            SqlEngine.checkAnalysisCancellation();
            if (!after.hasNext()) throw new Boundary("BLOCK_MARKER_CONFLICT",node.offset);
            Node other=after.next();
            if (!node.block.id.equals(other.block.id) || node.parts.size()!=other.parts.size())
                throw new Boundary("BLOCK_ID_CONFLICT",node.offset);
            for (int i=0;i<node.parts.size();i++) {
                Segment left=node.parts.get(i),right=other.parts.get(i);
                if (!Objects.equals(left.reference,right.reference) || left.reference==null &&
                        !coverage.match(left.raw.start,left.raw.end,right.raw.start,right.raw.end))
                    throw new Boundary("BLOCK_REFERENCE_EDIT_CONFLICT",left.raw.start);
            }
            if (node.expected==null) continue;
            Expansion rebuilt=target.new Expansion();
            try { rebuilt.append(other,node.offset); }
            catch (Boundary invalid) {
                // Nested references belong to the target document. Anchor a
                // failed replay at the owning statement in the original file.
                throw new Boundary(invalid.getMessage(),node.offset,node.block.id);
            }
            if (!node.expected.contentEquals(rebuilt.sql)) throw new Boundary("BLOCK_REFERENCE_EDIT_CONFLICT",node.offset);
        }
        if (after.hasNext() || !coverage.complete()) throw new Boundary("BLOCK_MARKER_CONFLICT",0);
    }
}
