package io.utililabs.jsm.extract;

import io.utililabs.jsm.internal.InputSnapshot;
import java.util.*;
import io.utililabs.jsm.sql.ScriptPlanner;
import io.utililabs.jsm.sql.SqlPlan;
import io.utililabs.jsm.source.TextEdit;
import io.utililabs.jsm.source.Span;
import java.util.function.IntUnaryOperator;

/** File-relative edits and location for one identified SQL consumer or declaration. */
public final class UnitPlan {
    @FunctionalInterface
    interface Encoder {
        String encode(int index,int begin,int end,String replacement);
    }

    // An insertion at the end of a token belongs before any physical gap
    // leading to the next token. Reuse every unchanged escape verbatim.
    static TextEdit encodedEdit(TextEdit edit,String source,Span range,String original,IntUnaryOperator start,
                                IntUnaryOperator finish,Encoder encoder) {
        return encodedEdit(edit,source,range,original,start,finish,encoder,false);
    }

    static TextEdit encodedLines(TextEdit edit,String source,Span range,String original,IntUnaryOperator start,
                                 IntUnaryOperator finish,Encoder encoder) {
        return encodedEdit(edit,source,range,original,start,finish,encoder,
                original.indexOf('\n')>=0 || original.indexOf('\r')>=0);
    }

    private static TextEdit encodedEdit(TextEdit edit,String source,Span range,String original,IntUnaryOperator start,
                                        IntUnaryOperator finish,Encoder encoder,boolean continuations) {
        StringBuilder mapped=new StringBuilder();
        int[] cursor={range.start};
        edit.changedRuns((first,last,text)->{
            int begin=first==edit.original.length()?range.end:start.applyAsInt(first);
            int end=first==last?begin:finish.applyAsInt(last);
            if (begin<cursor[0] || end>range.end || !Span.scalarRange(source,begin,end))
                throw new IllegalArgumentException("PATCH_SOURCE_CONFLICT");
            mapped.append(source,cursor[0],begin);
            int part=first,segment=0,raw=begin;
            // Only split a one-to-one change at decoded code point boundaries.
            // The host encoder rejects any remaining physical line break.
            if (continuations && edit.original.codePointCount(first,last)==text.codePointCount(0,text.length())) {
                for (int i=first,j=0;i<last;) {
                    if (i>first) {
                        int left=finish.applyAsInt(i),right=start.applyAsInt(i);
                        if (right>left && left>=raw && right<=end && source.charAt(left)=='\\' &&
                                !Character.isWhitespace(text.codePointAt(j))) {
                            mapped.append(encoder.encode(part,raw,left,text.substring(segment,j))).append(source,left,right);
                            segment=j;
                            part=i;
                            raw=right;
                        }
                    }
                    i+=Character.charCount(edit.original.codePointAt(i));
                    j+=Character.charCount(text.codePointAt(j));
                }
            }
            mapped.append(encoder.encode(part,raw,end,text.substring(segment)));
            cursor[0]=end;
        });
        return edit.remap(range,original,mapped.append(source,cursor[0],range.end).toString());
    }

    /** Compare reparsed SQL spans and preserve every intervening container
     * character. An edit must belong entirely to exactly one SQL span. */
    static final class Coverage {
        private final transient String source,target;
        private final transient Iterator<TextEdit> edits;
        private transient TextEdit next;
        private transient boolean valid;
        private int before,after;

        Coverage(String source,String target,Iterator<TextEdit> edits) {
            this.source=source;
            this.target=target;
            this.edits=edits;
            valid=source!=null && target!=null && edits!=null && advance();
        }

        // A null or redacted edit is missing evidence, never the end of a
        // valid stream. Check ordering even across adjacent container spans.
        private boolean advance() {
            TextEdit previous=next;
            if (!edits.hasNext()) {
                next=null;
                return true;
            }
            next=edits.next();
            return next!=null && next.followsEdit(previous) && next.matchesSource(source);
        }

        static Coverage of(String source,String target,List<UnitPlan> plans) {
            return new Coverage(source,target,plans.stream().flatMap(unit->unit.edits.stream()).iterator());
        }

        boolean match(int start,int end,int left,int right) {
            if (!valid) return false;
            valid=false;
            if (start<before || left<after || !Span.scalarRange(source,start,end) ||
                    !Span.scalarRange(target,left,right) ||
                    start-before!=left-after || !source.regionMatches(before,target,after,start-before)) return false;
            int raw=start,out=left;
            while (next!=null && (next.range.start<end || next.range.start==end && next.original.isEmpty())) {
                int untouched=next.range.start-raw;
                if (untouched<0 || next.range.end>end || untouched>right-out ||
                        !source.regionMatches(raw,target,out,untouched)) return false;
                out+=untouched;
                if (next.replacement.length()>right-out || !target.startsWith(next.replacement,out)) return false;
                out+=next.replacement.length();
                raw=next.range.end;
                if (!advance()) return false;
            }
            if (end-raw!=right-out || !source.regionMatches(raw,target,out,end-raw)) return false;
            before=end;
            after=right;
            valid=true;
            return true;
        }

        boolean complete() {
            return valid && next==null && source.length()-before==target.length()-after &&
                    source.regionMatches(before,target,after,source.length()-before);
        }
    }

    public final String id, diagnostic;
    public final String valueFlow,subject,fragmentLocation,sharedGroup;
    public final int offset;
    public final int sqlUnits;
    /** Count of concrete mapper paths, independent of statement count. */
    public final int mapperPaths,javaPaths;
    /** Java alternatives that already contribute a first mapper path. */
    public final int mapperRoots;
    public final boolean fragment,scriptUnit;
    public final boolean inactiveVendor;
    public final boolean alreadyTarget;
    public final List<TextEdit> edits;
    public final Set<SqlPlan.Feature> features;
    public final Set<String> sqlShapes;
    // A consumer has a single primary diagnostic. Preserve the earliest
    // one of equal severity while examining the remaining alternatives.
    static UnitPlan primaryFailure(UnitPlan prior,UnitPlan next) {
        if ("CANCELLED".equals(next.diagnostic)) throw new java.util.concurrent.CancellationException();
        return prior==null || next.severity()>prior.severity()?next:prior;
    }

    private int severity() {
        if (diagnostic.endsWith("INTERNAL_FAILURE")) return 3;
        return diagnostic.endsWith("_LIMIT")?2:1;
    }

    public UnitPlan withFeatures(Collection<SqlPlan.Feature> values,Set<String> shapes) {
        if (values.isEmpty() && shapes.isEmpty()) return this;
        return new UnitPlan(id,offset,diagnostic,edits,subject,valueFlow,sqlUnits,fragment,inactiveVendor,alreadyTarget,
                fragmentLocation,sharedGroup,mapperPaths,javaPaths,mapperRoots,values.isEmpty()?Collections.emptySet():Collections.unmodifiableSet(EnumSet.copyOf(values)),
                shapes.isEmpty()?Collections.emptySet():Collections.unmodifiableSet(new LinkedHashSet<>(shapes)),scriptUnit);
    }
    UnitPlan(String id,int offset,String diagnostic,List<TextEdit> edits) {
        this(id,offset,diagnostic,edits,"","");
    }
    UnitPlan(String id,int offset,String diagnostic,List<TextEdit> edits,String subject,String valueFlow) {
        this(id,offset,diagnostic,edits,subject,valueFlow,
                diagnostic.startsWith("EMBEDDED_") || diagnostic.startsWith("STRUCTURED_") ||
                diagnostic.equals("JAVA_SQL_CONSUMER_REQUIRED") || diagnostic.equals("JAVA_DYNAMIC_EXPRESSION_REQUIRED")
                || diagnostic.equals("JAVA_RECEIVER_TYPE_REQUIRED")?-1:diagnostic.equals("SHARED_FRAGMENT_REFERENCES_REQUIRED")?0:1);
    }
    UnitPlan(String id,int offset,String diagnostic,List<TextEdit> edits,String subject,String valueFlow,int sqlUnits) {
        this(id,offset,diagnostic,edits,subject,valueFlow,sqlUnits,false,false,false);
    }
    // Only the script verifier may authorize splitting a consumer. Its edits
    // have already been mapped one-to-one to the enclosing file by the reader.
    static boolean addScript(List<UnitPlan> units,String id,ScriptPlanner.Analysis analysis,
                          List<TextEdit> mapped,java.util.function.IntUnaryOperator position) {
        // Validate the complete translation before publishing any slices.
        // Escapes may change spelling and length, but never edit ownership.
        List<TextEdit> verified=analysis.independentRead()?analysis.verifiedEdits:analysis.aggregate.edits;
        boolean aligned=mapped!=null && mapped.size()==verified.size();
        for (int i=0;aligned && i<verified.size();i++) {
            TextEdit edit=mapped.get(i),origin=verified.get(i);
            aligned=origin.sameOwnership(edit) && edit.followsEdit(i==0?null:mapped.get(i-1));
        }
        if (!aligned) {
            units.add(new UnitPlan(id,position.applyAsInt(0),"SCRIPT_PATCH_MAPPING_INTERNAL_FAILURE",
                    Collections.emptyList(),"","",analysis.statementCount()).withScriptEvidence(analysis));
            return false;
        }
        if (!analysis.independentRead() || analysis.items.size()<2) {
            addCoupledScript(units,id,analysis,mapped,position);
            return true;
        }
        int index=0,number=0;
        for (ScriptPlanner.Item item:analysis.items) {
            SqlPlan part=item.result;
            int end=index+part.edits.size();
            units.add(new UnitPlan(id+"/"+(++number),position.applyAsInt(item.unit.span.start+part.offset),
                    part.diagnostic,mapped.subList(index,end),part.subject,part.valueFlow,item.isStatement()?1:0).withFeatures(item.features(),part.sqlShapes).scriptScope(!item.isStatement()));
            index=end;
        }
        return true;
    }

    static void addCoupledScript(List<UnitPlan> units,String id,ScriptPlanner.Analysis analysis,
                                 List<TextEdit> mapped,java.util.function.IntUnaryOperator position) {
        SqlPlan whole=analysis.aggregate;
        if (analysis.statementCount()<0 && !analysis.items.isEmpty()) {
            // Only confirmed prefix units are countable. Never emit a patch from
            // a container whose remaining lexical boundary could not be proved.
            List<UnitPlan> prefix=new ArrayList<>();
            for (ScriptPlanner.Item item:analysis.items) {
                SqlPlan part=item.result;
                int offset=position.applyAsInt(item.unit.span.start+part.offset);
                String code=part.diagnostic.isEmpty() && !part.edits.isEmpty()?
                        "SCRIPT_INCOMPLETE_BOUNDARY":part.diagnostic;
                prefix.add(new UnitPlan(id+"/"+(prefix.size()+1),offset,code,Collections.emptyList(),
                        part.subject,part.valueFlow,item.isStatement()?1:0).withFeatures(item.features(),part.sqlShapes).scriptScope(!item.isStatement()));
            }
            SqlPlan boundary=analysis.scriptOutcome();
            prefix.add(new UnitPlan(id,position.applyAsInt(boundary.offset),boundary.diagnostic,
                    Collections.emptyList(),boundary.subject,boundary.valueFlow,-1).scriptScope(true));
            units.addAll(prefix);
            return;
        }
        units.add(new UnitPlan(id,position.applyAsInt(whole.offset),whole.diagnostic,
                whole.diagnostic.isEmpty()?mapped:Collections.emptyList(),whole.subject,whole.valueFlow,
                analysis.statementCount()).withScriptEvidence(analysis));
        if (analysis.scriptOutcome()!=whole) {
            SqlPlan boundary=analysis.scriptOutcome();
            units.add(new UnitPlan(id+"/boundary",position.applyAsInt(boundary.offset),boundary.diagnostic,
                    Collections.emptyList(),boundary.subject,boundary.valueFlow,0).scriptScope(true));
        }
        // Keep coupled scripts atomic. Additional failed statements need
        // their own mapped location without counting the script twice.
        if (!whole.diagnostic.isEmpty() && analysis.items.size()>1) {
            int ordinal=0;
            for (ScriptPlanner.Item item:analysis.items) {
                ordinal++;
                SqlPlan part=item.result;
                if (part.diagnostic.isEmpty()) continue;
                int offset=item.unit.span.start+part.offset;
                if (whole.offset==offset && whole.diagnostic.equals(part.diagnostic)) continue;
                units.add(new UnitPlan(id+"/"+ordinal,position.applyAsInt(offset),part.diagnostic,
                        Collections.emptyList(),part.subject,part.valueFlow,0).withFeatures(item.features(),part.sqlShapes).scriptScope(!item.isStatement()));
            }
        }
    }

    private UnitPlan scriptScope(boolean script) {
        if (script==scriptUnit) return this;
        return new UnitPlan(id,offset,diagnostic,edits,subject,valueFlow,sqlUnits,fragment,inactiveVendor,alreadyTarget,
                fragmentLocation,sharedGroup,mapperPaths,javaPaths,mapperRoots,features,sqlShapes,script);
    }

    UnitPlan withScriptEvidence(ScriptPlanner.Analysis analysis) {
        boolean script=analysis.statementCount()!=1;
        SqlPlan outcome=analysis.aggregate;
        if (!diagnostic.isEmpty()) for (ScriptPlanner.Item item:analysis.items) {
            if (diagnostic.equals(item.result.diagnostic) &&
                    outcome.offset==item.unit.span.start+item.result.offset) script=!item.isStatement();
        }
        return withFeatures(outcome.features,outcome.sqlShapes).scriptScope(script ||
                analysis.hasScriptDiagnostic() && outcome==analysis.scriptOutcome());
    }

    /** Container verification owns edits, not the diagnostics from independent SQL units. */
    static List<UnitPlan> rejectEdits(List<UnitPlan> units,String reason) {
        for (int i=0;i<units.size();i++) {
            UnitPlan unit=units.get(i);
            if (unit.edits.isEmpty()) continue;
            units.set(i,unit.revised(unit.edits.get(0).range.start,
                    unit.diagnostic.isEmpty()?reason:unit.diagnostic,Collections.emptyList(),unit.sqlUnits));
        }
        return units;
    }

    boolean availableFragment() {
        return fragment && diagnostic.isEmpty() && edits.isEmpty();
    }

    static UnitPlan fragment(String id,int offset) {
        return new UnitPlan(id,offset,"",Collections.emptyList(),"","",0,true,false,false);
    }
    static UnitPlan inactiveVendor(String id,int offset) {
        return new UnitPlan(id,offset,"",Collections.emptyList(),"","",0,false,true,false);
    }
    static UnitPlan alreadyTarget(String id,int offset) {
        // One identified mapper statement, irrespective of dynamic path count.
        // This unit is outside migration coverage and has no verified edits.
        return new UnitPlan(id,offset,"",Collections.emptyList(),"","",1,false,false,true);
    }
    public static UnitPlan declaration(String id,int offset,String diagnostic) {
        return new UnitPlan(id,offset,diagnostic,Collections.emptyList(),"","",0);
    }
    private UnitPlan(String id,int offset,String diagnostic,List<TextEdit> edits,String subject,String valueFlow,int sqlUnits,
                     boolean fragment,boolean inactiveVendor,boolean alreadyTarget) {
        this(id,offset,diagnostic,edits,subject,valueFlow,sqlUnits,fragment,inactiveVendor,alreadyTarget,"","",0,0,0,Collections.emptySet(),Collections.emptySet(),false);
    }
    UnitPlan fragmentDiagnostic(String location) {
        return new UnitPlan(id,offset,diagnostic,edits,subject,valueFlow,sqlUnits,fragment,inactiveVendor,alreadyTarget,location,sharedGroup,mapperPaths,javaPaths,mapperRoots,features,sqlShapes,scriptUnit);
    }
    UnitPlan coupled(String group) {
        return new UnitPlan(id,offset,diagnostic,edits,subject,valueFlow,sqlUnits,fragment,inactiveVendor,alreadyTarget,fragmentLocation,group,mapperPaths,javaPaths,mapperRoots,features,sqlShapes,scriptUnit);
    }
    static boolean sameEdits(List<TextEdit> expected,List<TextEdit> actual) {
        if (expected.size()!=actual.size()) return false;
        for (int i=0;i<expected.size();i++) {
            TextEdit a=expected.get(i),b=actual.get(i);
            if (a==null || !a.sameOperation(b) || i>0 && !a.followsEdit(expected.get(i-1))) return false;
        }
        return true;
    }

    UnitPlan withPathCounts(int branches,int paths,int roots) {
        return new UnitPlan(id,offset,diagnostic,edits,subject,valueFlow,sqlUnits,fragment,inactiveVendor,alreadyTarget,
                fragmentLocation,sharedGroup,paths,branches,roots,features,sqlShapes,scriptUnit);
    }
    UnitPlan withPathCounts(UnitPlan source) {
        return withPathCounts(source.javaPaths,source.mapperPaths,source.mapperRoots);
    }
    UnitPlan withJavaPaths(int count) {
        return withPathCounts(count,mapperPaths,mapperRoots);
    }
    UnitPlan withPaths(int count) {
        return withPathCounts(javaPaths,count,mapperRoots);
    }
    UnitPlan revised(int at,String reason,List<TextEdit> updates,int statements) {
        return new UnitPlan(id,at,reason,updates,subject,valueFlow,statements,fragment,inactiveVendor,alreadyTarget,
                fragmentLocation,sharedGroup,mapperPaths,javaPaths,mapperRoots,features,sqlShapes,scriptUnit);
    }
    private UnitPlan(String id,int offset,String diagnostic,List<TextEdit> edits,String subject,String valueFlow,int sqlUnits,
                     boolean fragment,boolean inactiveVendor,boolean alreadyTarget,String location,String group,int paths,int javaPaths,int mapperRoots,Set<SqlPlan.Feature> features,Set<String> shapes,boolean scriptUnit) {
        this.scriptUnit=scriptUnit;
        sqlShapes=shapes;
        this.features=features;
        this.javaPaths=javaPaths;
        this.mapperRoots=mapperRoots;
        mapperPaths=paths;
        sharedGroup=group;
        this.fragmentLocation=location;
        this.fragment=fragment;
        this.inactiveVendor=inactiveVendor;
        this.alreadyTarget=alreadyTarget;
        this.sqlUnits=sqlUnits;
        this.subject=subject; this.valueFlow=valueFlow;
        this.id=id; this.offset=offset; this.diagnostic=diagnostic;
        this.edits=InputSnapshot.freeze(edits);
    }
}
