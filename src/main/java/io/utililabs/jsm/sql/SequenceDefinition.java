package io.utililabs.jsm.sql;

import io.utililabs.jsm.source.Span;
import io.utililabs.jsm.source.TextEdit;
import java.math.BigInteger;
import java.util.*;

/** Sequence bounds and allocation behavior shared by DDL and generated-key expressions. */
final class SequenceDefinition {
    private enum Attribute { TYPE, START, STEP, MIN, MAX, CACHE, CYCLE }
    final long start,step,min,max;
    final boolean cycles;
    final Span type,cache,cycle,end,with,by;

    private SequenceDefinition(long start,long step,long min,long max,boolean cycles,Span type,Span cache,Span cycle,Span end,Span with,Span by) {
        this.start=start; this.step=step; this.min=min; this.max=max; this.cycles=cycles;
        this.type=type; this.cache=cache; this.cycle=cycle; this.end=end; this.with=with; this.by=by;
    }

    static void requireSupport(DialectProfile profile,int at) throws SqlProblem {
        if (profile.dialect==Dialect.MYSQL)
            throw new SqlProblem("SEQUENCE_TARGET_GENERATOR_REQUIRED",at);
        SqlPlan.Feature.SEQUENCE.require(profile,at);
    }

    static SequenceDefinition read(SqlCursor cursor) throws SqlProblem {
        Dialect db=cursor.syntax.dialect;
        requireSupport(cursor.syntax.profile,cursor.position());
        Map<Attribute,Span> slots=new EnumMap<>(Attribute.class);
        Long start=null,step=null,min=null,max=null;
        boolean cycles=false;
        Span with=null,by=null;
        while (!cursor.finished() && !cursor.at(";")) {
            Token word=cursor.take();
            int at=word.span.start;
            Attribute attribute;
            switch (Token.keyword(word.span.in(cursor.syntax.sql))) {
                case "AS":
                    if (!typed(db) || !slots.isEmpty()) throw new SqlProblem("SEQUENCE_TYPE_REQUIRED",at);
                    cursor.expect("BIGINT");
                    attribute=Attribute.TYPE; break;
                case "START": with=connector(cursor,word,"WITH"); start=integer(cursor); attribute=Attribute.START; break;
                case "INCREMENT": by=connector(cursor,word,"BY"); step=integer(cursor); attribute=Attribute.STEP; break;
                case "MINVALUE": min=integer(cursor); attribute=Attribute.MIN; break;
                case "MAXVALUE": max=integer(cursor); attribute=Attribute.MAX; break;
                case "CACHE":
                    if (db!=Dialect.POSTGRESQL || integer(cursor)!=1)
                        throw new SqlProblem("SEQUENCE_ALLOCATION_EVIDENCE_REQUIRED",at);
                    attribute=Attribute.CACHE; break;
                case "NOCACHE":
                    if (spaced(db)) throw new SqlProblem("SEQUENCE_CLAUSE_REQUIRED",at);
                    attribute=Attribute.CACHE; break;
                case "CYCLE": cycles=true; attribute=Attribute.CYCLE; break;
                case "NOCYCLE":
                    if (spaced(db)) throw new SqlProblem("SEQUENCE_CLAUSE_REQUIRED",at);
                    cycles=false; attribute=Attribute.CYCLE; break;
                case "NO":
                    if (!spaced(db)) throw new SqlProblem("SEQUENCE_CLAUSE_REQUIRED",at);
                    if (db==Dialect.SQLSERVER && cursor.at("CACHE")) {
                        cursor.take(); attribute=Attribute.CACHE;
                    } else {
                        cursor.expect("CYCLE"); cycles=false; attribute=Attribute.CYCLE;
                    }
                    break;
                default: throw new SqlProblem("SEQUENCE_CLAUSE_REQUIRED",at);
            }
            if (slots.putIfAbsent(attribute,new Span(at,cursor.previousEnd()))!=null)
                throw new SqlProblem("SEQUENCE_DUPLICATE_CLAUSE",at);
        }
        if (start==null || step==null || min==null || max==null || step==0 || min>=max ||
                start<min || start>max || !validBounds(db,min,max,step))
            throw cursor.problem("SEQUENCE_EXPLICIT_BOUNDS_REQUIRED");
        Span cache=slots.get(Attribute.CACHE);
        if (cache==null && db!=Dialect.POSTGRESQL) throw cursor.problem("SEQUENCE_ALLOCATION_EVIDENCE_REQUIRED");
        int end=cursor.previousEnd();
        return new SequenceDefinition(start,step,min,max,cycles,slots.get(Attribute.TYPE),cache,slots.get(Attribute.CYCLE),
                new Span(end,end),with,by);
    }

    private static Span connector(SqlCursor cursor,Token keyword,String text) throws SqlProblem {
        if (cursor.at(text)) return cursor.take().span;
        if (cursor.syntax.dialect!=Dialect.POSTGRESQL || !cursor.syntax.profile.baselineFamily())
            throw cursor.problem("SEQUENCE_CLAUSE_REQUIRED");
        return new Span(keyword.span.end,keyword.span.end);
    }

    private static void insertConnector(SqlSyntax source,List<TextEdit> edits,Span span,String text) {
        if (span.start!=span.end) return;
        String spelling=Character.isLowerCase(source.sql.charAt(span.start-1))?text.toLowerCase(Locale.ROOT):text;
        edits.add(new TextEdit(span,""," "+spelling,Rule.DDL_SEQUENCE.id));
    }

    // The full signed BIGINT interval is wider than Long.MAX_VALUE.
    private static boolean validBounds(Dialect db,long min,long max,long step) {
        if (db==Dialect.MARIADB && (min==Long.MIN_VALUE || max==Long.MAX_VALUE)) return false;
        if (db==Dialect.TIBERO && (min<-999999999999999999L || max>999999999999999999L ||
                step<-999999999999999999L || step>999999999999999999L)) return false;
        BigInteger width=BigInteger.valueOf(max).subtract(BigInteger.valueOf(min));
        int cmp=BigInteger.valueOf(step).abs().compareTo(width);
        return db==Dialect.ORACLE?cmp<0:cmp<=0;
    }

    private static long integer(SqlCursor cursor) throws SqlProblem {
        boolean negative=cursor.at("-");
        if (negative || cursor.at("+")) cursor.take();
        Token digits=cursor.take();
        String sql=cursor.syntax.sql;
        int first=digits.span.start,end=digits.span.end;
        if (digits.kind!=Token.Kind.NUMBER || first>=end)
            throw new SqlProblem("SEQUENCE_EXPLICIT_BOUNDS_REQUIRED",first);
        // Bound conversion by significant digits without touching source padding.
        while (first<end-1 && sql.charAt(first)=='0') {
            if ((first&1023)==0) SqlSyntax.checkpoint(first);
            first++;
        }
        if (end-first>19) throw new SqlProblem("SEQUENCE_EXPLICIT_BOUNDS_REQUIRED",digits.span.start);
        for (int i=first;i<end;i++) if (sql.charAt(i)<'0' || sql.charAt(i)>'9')
            throw new SqlProblem("SEQUENCE_EXPLICIT_BOUNDS_REQUIRED",digits.span.start);
        BigInteger value=new BigInteger(sql.substring(first,end));
        if (negative) value=value.negate();
        if (value.bitLength()>63) throw new SqlProblem("SEQUENCE_EXPLICIT_BOUNDS_REQUIRED",digits.span.start);
        return value.longValue();
    }

    String evidence() {
        return "SEQUENCE BOUNDED_INTEGER "+(step<0?"DESC":"ASC")+(cycles?" CYCLE":" NO_CYCLE")+" SINGLE_ALLOCATION";
    }

    boolean matches(SequenceDefinition other) {
        return other!=null && start==other.start && step==other.step && min==other.min && max==other.max && cycles==other.cycles;
    }

    List<TextEdit> edits(SqlSyntax original,DialectProfile target) throws SqlProblem {
        requireSupport(target,end.start);
        Dialect db=target.dialect;
        if (!validBounds(db,min,max,step)) throw new SqlProblem("SEQUENCE_EXPLICIT_BOUNDS_REQUIRED",end.start);
        if (original.dialect==db) return Collections.emptyList();
        List<TextEdit> edits=new ArrayList<>();
        if (db!=Dialect.POSTGRESQL) {
            insertConnector(original,edits,with,"WITH");
            insertConnector(original,edits,by,"BY");
        }
        if (type!=null && !typed(db)) replace(original,edits,type,"");
        String nativeCache=db==Dialect.POSTGRESQL?"CACHE 1":db==Dialect.SQLSERVER?"NO CACHE":"NOCACHE";
        if (cache!=null && spaced(original.dialect) && spaced(db)) {
            Span[] parts=new SqlCursor(original).tokenPair(cache);
            String first=parts[0].in(original.sql);
            String[] words=(Character.isLowerCase(first.charAt(0))?nativeCache.toLowerCase(Locale.ROOT):nativeCache).split(" ");
            for (int i=0;i<parts.length;i++)
                edits.add(new TextEdit(parts[i],parts[i].in(original.sql),words[i],Rule.DDL_SEQUENCE.id));
        } else if (cache!=null) replace(original,edits,cache,nativeCache);
        else if (db!=Dialect.POSTGRESQL) edits.add(new TextEdit(end,""," "+nativeCache,Rule.DDL_SEQUENCE.id));
        if (cycle!=null && !cycles && spaced(db)!=spaced(original.dialect))
            replace(original,edits,cycle,spaced(db)?"NO CYCLE":"NOCYCLE");
        return edits;
    }

    private static boolean typed(Dialect db) { return db==Dialect.POSTGRESQL || db==Dialect.SQLSERVER; }
    private static boolean spaced(Dialect db) { return typed(db); }

    private static void replace(SqlSyntax original,List<TextEdit> edits,Span range,String nativeText) throws SqlProblem {
        String before=range.in(original.sql);
        if (Token.sameWord(before.replaceAll("[ \\t]+"," "),nativeText)) return;
        if (Character.isLowerCase(before.charAt(0))) nativeText=nativeText.toLowerCase(Locale.ROOT);
        if (!before.matches("[A-Za-z0-9]+(?: [A-Za-z0-9]+)?")) {
            // A pair may contain a line break or comment. Keep the gap byte
            // for byte; only the two active token ranges belong to the rule.
            Span[] parts=new SqlCursor(original).tokenPair(range);
            edits.add(new TextEdit(parts[0],parts[0].in(original.sql),nativeText,Rule.DDL_SEQUENCE.id));
            edits.add(new TextEdit(parts[1],parts[1].in(original.sql),"",Rule.DDL_SEQUENCE.id));
            return;
        }
        edits.add(new TextEdit(range,before,nativeText,Rule.DDL_SEQUENCE.id));
    }
}
