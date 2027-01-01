package io.utililabs.jsm.sql;

import io.utililabs.jsm.source.Span;
import io.utililabs.jsm.source.TextEdit;
import java.math.BigDecimal;
import java.util.*;
import net.sf.jsqlparser.expression.*;

/** A first-match character position. Physical argument order is distinct from the two semantic roles. */
final class TextSearch implements TypedValue {
    enum Form {
        INSTR("INSTR",false,SqlPlan.Feature.SEARCH_INSTR),
        STRPOS("pg_catalog.strpos",false,SqlPlan.Feature.SEARCH_STRPOS),
        LOCATE("LOCATE",true,SqlPlan.Feature.SEARCH_LOCATE),
        POSITION("POSITION",true,SqlPlan.Feature.SEARCH_POSITION),
        CHARINDEX("CHARINDEX",true,SqlPlan.Feature.SEARCH_CHARINDEX);
        final SqlPlan.Feature feature;
        final String spelling;
        final boolean needleFirst;
        Form(String spelling,boolean needleFirst,SqlPlan.Feature feature) {
            this.spelling=spelling;
            this.needleFirst=needleFirst;
            this.feature=feature;
        }

        boolean acceptsOccurrence(Dialect dialect) {
            return this==INSTR && SqlPlan.Feature.SEARCH_INSTR_OCCURRENCE.production.declaredFor(dialect);
        }

        boolean acceptsStart(Dialect dialect) {
            return nativeTo(dialect) && (this==LOCATE || this==CHARINDEX ||
                    this==INSTR && SqlPlan.Feature.SEARCH_INSTR_START.production.declaredFor(dialect));
        }

        boolean nativeTo(Dialect dialect) { return feature.production.declaredFor(dialect); }
    }

    SqlPlan.Feature nativeForm() {
        if (form!=Form.INSTR || suffix==null) return form.feature;
        return occurrence==null?SqlPlan.Feature.SEARCH_INSTR_START:SqlPlan.Feature.SEARCH_INSTR_OCCURRENCE;
    }

    static Form recognize(Function call,Dialect db) {
        if (db==Dialect.POSTGRESQL && FunctionContracts.simple(call,"POSITION")) return Form.POSITION;
        String name=FunctionContracts.nativeName(call.getMultipartName(),db);
        for (Form form:Form.values()) if (form.nativeTo(db) && Token.sameWord(form.spelling,name)) return form;
        return null;
    }

    final Form form;
    final Span name,separator,first,last,suffix,occurrence;
    final TextValue data,needle;
    private final SqlType type;
    private final BigDecimal number;
    private final NumericRange range;
    private final Nullability nullable;
    private final int start;

    boolean supported(Form candidate,Dialect db) {
        if (start==0 || dropsDefault(db)) return candidate.nativeTo(db);
        return candidate.acceptsStart(db);
    }

    boolean dropsDefault(Dialect db) {
        if (start!=1) return false;
        for (Form candidate:Form.values()) if (candidate.acceptsStart(db)) return false;
        return true;
    }

    // If every explicit-start form would reorder nonmovable arguments,
    // retain the native two-argument form. Only a bare literal 1 can disappear.
    boolean keepNativeOrder(SqlSyntax source,Dialect db) {
        if (start!=1 || !form.nativeTo(db) || form.acceptsStart(db) || dropsDefault(db)) return false;
        for (Form candidate:Form.values())
            if (candidate.needleFirst==form.needleFirst && candidate.acceptsStart(db)) return false;
        return !canSwap(source) && removableDefault(source.sql);
    }

    boolean removableDefault(String sql) {
        return suffix!=null && suffix.in(sql).matches(",[ \t]*1") &&
                sql.substring(last.end,suffix.start).trim().isEmpty() &&
                (occurrence!=null || plainClose(sql,suffix.end));
    }

    boolean removableOccurrence(String sql) {
        return occurrence!=null && suffix!=null && occurrence.in(sql).matches(",[ \t]*1") &&
                sql.substring(suffix.end,occurrence.start).trim().isEmpty() && plainClose(sql,occurrence.end);
    }

    TextSearch(Form form,Span name,Span separator,Span first,Span last,TextValue a,TextValue b,SqlType type,int start,Span suffix) throws SqlProblem {
        this(form,name,separator,first,last,a,b,type,start,suffix,null);
    }

    TextSearch(Form form,Span name,Span separator,Span first,Span last,TextValue a,TextValue b,SqlType type,
               int start,Span suffix,Span occurrence) throws SqlProblem {
        this.occurrence=occurrence;
        this.suffix=suffix;
        this.form=form; this.name=name; this.separator=separator; this.first=first; this.last=last;
        data=form.needleFirst?b:a;
        needle=form.needleFirst?a:b;
        this.type=type;
        this.start=start;
        nullable=TypedValue.strictNullability(data.nullability(),needle.nullability());
        if (nullable==Nullability.NULL_ONLY) {
            number=null;
            range=null;
            return;
        }
        if (data.variable() || needle.variable()) {
            if (!data.printableKey() || !needle.printableKey() ||
                    data.op!=TextValue.Op.BINARY_COLLATION && needle.op!=TextValue.Op.BINARY_COLLATION)
                throw new SqlProblem("TEXT_SEARCH_COLLATION_REQUIRED",name.start);
            if (data.variable() && (data.type()==null || data.type().length==null) ||
                    needle.variable() && (needle.type()==null || needle.type().length==null) ||
                    data.nullability()==Nullability.UNKNOWN || needle.nullability()==Nullability.UNKNOWN)
                throw new SqlProblem("TEXT_SEARCH_DOMAIN_REQUIRED",name.start);
            // A widening VARCHAR cast changes capacity, not the reachable
            // positions. Printable binary keys have one byte per character.
            long width=data.maximumKeyUnits(name.start);
            if (needle.maximumKeyUnits(name.start)>8000)
                throw new SqlProblem("TEXT_SEARCH_DOMAIN_REQUIRED",name.start);
            long lastPosition=Math.max(0,width-Math.max(1,needle.minimumUnits())+1);
            if (start>lastPosition) lastPosition=0;
            range=new NumericRange(BigDecimal.ZERO,BigDecimal.valueOf(lastPosition),0);
            if (!range.fits(type)) throw new SqlProblem("TEXT_SEARCH_RESULT_OVERFLOW",name.start);
            number=lastPosition==0 && nullable==Nullability.NOT_NULL?type.exactNumber(BigDecimal.ZERO):null;
            return;
        }
        if (data.value.isEmpty() || needle.value.isEmpty())
            throw new SqlProblem("TEXT_SEARCH_EMPTY_REQUIRED",name.start);
        int offset=start<=1?0:data.value.offsetByCodePoints(0,Math.min(start-1,data.value.codePointCount(0,data.value.length())));
        int index=data.value.indexOf(needle.value,offset);
        if (index!=offset && !(digits(data.value) && digits(needle.value)) &&
                data.op!=TextValue.Op.BINARY_COLLATION && needle.op!=TextValue.Op.BINARY_COLLATION)
            throw new SqlProblem("TEXT_SEARCH_COLLATION_REQUIRED",name.start);
        number=type.exactNumber(BigDecimal.valueOf(index<0?0:data.value.codePointCount(0,index)+1L));
        if (number==null) throw new SqlProblem("TEXT_SEARCH_RESULT_OVERFLOW",name.start);
        range=NumericRange.point(number);
    }

    private static boolean digits(String text) { return text.chars().allMatch(c->c>='0' && c<='9'); }

    List<TextEdit> edits(SqlSyntax source,Dialect target) throws SqlProblem {
        if (supported(form,target) && !dropsDefault(target)) return Collections.emptyList();
        boolean nativeOrder=keepNativeOrder(source,target);
        Form next=nativeOrder?form:null;
        if (!nativeOrder) for (Form candidate:Form.values()) {
            if (!supported(candidate,target)) continue;
            next=candidate;
            if (candidate.needleFirst==form.needleFirst) break;
        }
        if (next==null) throw new SqlProblem("TEXT_SEARCH_TARGET_REQUIRED",name.start);
        List<TextEdit> edits=new ArrayList<>();
        String current=name.in(source.sql);
        String replacement=FunctionContracts.builtinCase(current,next.spelling);
        if (form!=next) edits.add(new TextEdit(name,current,replacement,Rule.TEXT_SEARCH.id));
        if (nativeOrder || dropsDefault(target)) {
            if (!removableDefault(source.sql)) throw new SqlProblem("TEXT_SEARCH_TRIVIA_REQUIRED",suffix.start);
            edits.add(new TextEdit(suffix,suffix.in(source.sql),"",Rule.TEXT_SEARCH.id));
        }
        if (occurrence!=null && !next.acceptsOccurrence(target)) {
            if (!removableOccurrence(source.sql)) throw new SqlProblem("TEXT_SEARCH_TRIVIA_REQUIRED",occurrence.start);
            edits.add(new TextEdit(occurrence,occurrence.in(source.sql),"",Rule.TEXT_SEARCH.id));
        }
        if (next==Form.POSITION || form==Form.POSITION) {
            String delimiter=",";
            if (next==Form.POSITION) {
                String before=first.end==separator.start?" ":"";
                String after=last.start==separator.end?" ":"";
                delimiter=before+"IN"+after;
            }
            edits.add(new TextEdit(separator,separator.in(source.sql),delimiter,Rule.TEXT_SEARCH.id));
        }
        if (next.needleFirst!=form.needleFirst) {
            String a=first.in(source.sql),b=last.in(source.sql);
            if (!canSwap(source))
                throw new SqlProblem("TEXT_SEARCH_ARGUMENT_ORDER_REQUIRED",first.start);
            if (!a.equals(b)) {
                edits.add(new TextEdit(first,a,b,Rule.TEXT_SEARCH.id));
                edits.add(new TextEdit(last,b,a,Rule.TEXT_SEARCH.id));
            }
        }
        return edits;
    }

    boolean canSwap(SqlSyntax syntax) {
        return ordinary(first.in(syntax.sql)) && ordinary(last.in(syntax.sql)) &&
                syntax.sql.substring(name.end,first.start).trim().equals("(") &&
                syntax.sql.substring(first.end,separator.start).trim().isEmpty() &&
                syntax.sql.substring(separator.end,last.start).trim().isEmpty() &&
                (suffix==null?plainClose(syntax.sql,last.end):syntax.sql.substring(last.end,suffix.start).trim().isEmpty());
    }

    private static boolean ordinary(String literal) {
        return Token.sameWord(literal,"NULL") || literal.matches("'[0-9]+'");
    }

    private static boolean plainClose(String sql,int index) {
        while (index<sql.length() && Character.isWhitespace(sql.charAt(index))) index++;
        return index<sql.length() && sql.charAt(index)==')';
    }

    @Override public String operationEvidence() { return "TEXT_POSITION(DATA="+SqlType.evidence(data.type())+",NEEDLE="+SqlType.evidence(needle.type())+")"; }
    @Override public SqlType type() { return type; }
    @Override public BigDecimal knownNumber() { return nullability()==Nullability.NOT_NULL?number:null; }
    @Override public Nullability nullability() { return nullable; }
    @Override public NumericRange numericRange() { return range; }
    @Override public boolean safeToRepeat() { return data.safeToRepeat() && needle.safeToRepeat(); }
    @Override public boolean sameValue(TypedValue other) {
        if (!(other instanceof TextSearch)) return false;
        TextSearch search=(TextSearch)other;
        return Math.max(1,start)==Math.max(1,search.start) && nullable==search.nullable && Objects.equals(range,search.range) &&
                type.sameNumericDomain(search.type) && Objects.equals(number,search.number) &&
                data.sameSearchInput(search.data) && needle.sameSearchInput(search.needle);
    }
}
