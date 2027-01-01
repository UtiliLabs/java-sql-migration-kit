package io.utililabs.jsm.sql;

import io.utililabs.jsm.source.Span;
import io.utililabs.jsm.source.TextEdit;
import java.util.*;

/** Surface forms of a derived relation evaluated with the preceding row in scope. */
final class LateralJoin {
    final Span prefix,tautology,booleanWord;
    final int afterAlias;
    final boolean outer,apply,requiresOn;
    final Ordinary ordinary;

    LateralJoin(Span prefix,Span tautology,Span booleanWord,int afterAlias,QueryContract.JoinKind kind,boolean apply,Ordinary ordinary) {
        this.prefix=prefix; this.tautology=tautology; this.booleanWord=booleanWord; this.afterAlias=afterAlias;
        this.requiresOn=!apply && kind!=QueryContract.JoinKind.CROSS;
        this.outer=kind==QueryContract.JoinKind.LEFT; this.apply=apply; this.ordinary=ordinary;
    }

    static final class Ordinary {
        final Span predicate;
        final List<Key> keys;
        final Condition correlation;
        Ordinary(Span predicate,List<Key> keys,Condition correlation) {
            this.correlation=correlation;
            this.predicate=predicate;
            this.keys=Collections.unmodifiableList(new ArrayList<>(keys));
        }
        String condition(Dialect target,boolean lower) {
            StringJoiner clauses=new StringJoiner(lower?" and ":" AND ",lower?"on ":"ON ","");
            for (Key key:keys) {
                String local=JoinUsing.qualified(key.localAlias,key.localColumn,target);
                String outer=JoinUsing.qualified(key.outerAlias,key.outerColumn,target);
                String operator=" "+key.comparison.comparisonSymbol()+" ";
                clauses.add(key.localFirst?local+operator+outer:outer+operator+local);
            }
            return clauses.toString();
        }
    }

    static final class Key {
        final String localAlias,localColumn,outerAlias,outerColumn;
        final boolean localFirst;
        final Condition.Op comparison;
        Key(String localAlias,String localColumn,String outerAlias,String outerColumn,boolean localFirst,Condition.Op comparison) {
            this.comparison=comparison;
            this.localAlias=localAlias; this.localColumn=localColumn;
            this.outerAlias=outerAlias; this.outerColumn=outerColumn; this.localFirst=localFirst;
        }
    }

    static boolean apply(DialectProfile profile) {
        return DialectGrammar.Production.APPLY.accepts(profile);
    }

    static boolean lateral(DialectProfile profile) {
        return DialectGrammar.Production.LATERAL.accepts(profile);
    }

    List<TextEdit> edits(SqlSyntax source,DialectProfile target) throws SqlProblem {
        if (ordinary!=null) return lowerOrdinary(source,target.dialect);
        if (apply && apply(target)) return Collections.emptyList();
        if (!apply && lateral(target)) {
            if (source.sql.charAt(prefix.start)==',' && target.dialect!=Dialect.POSTGRESQL)
                return prefixEdits(source,"CROSS JOIN LATERAL",lowerCase(source));
            if (booleanWord!=null && target.dialect==Dialect.ORACLE)
                return Collections.singletonList(new TextEdit(booleanWord,booleanWord.in(source.sql),"1=1",Rule.LATERAL_JOIN.id));
            return Collections.emptyList();
        }
        boolean targetApply=apply(target);
        if (!targetApply && !lateral(target)) throw new SqlProblem("LATERAL_JOIN_TARGET_REQUIRED",prefix.start);
        if (targetApply && requiresOn && tautology==null) throw new SqlProblem("LATERAL_JOIN_CONDITION_REQUIRED",afterAlias);
        String replacement=targetApply?(outer?"OUTER APPLY":"CROSS APPLY"):(outer?"LEFT JOIN LATERAL":"CROSS JOIN LATERAL");
        boolean lower=lowerCase(source);
        List<TextEdit> edits=prefixEdits(source,replacement,lower);
        if (requiresOn && targetApply) {
            String condition=tautology.in(source.sql);
            checkTrivia(condition,tautology.start);
            edits.add(new TextEdit(tautology,condition,"",Rule.LATERAL_JOIN.id));
        } else if (outer) {
            edits.add(new TextEdit(new Span(afterAlias,afterAlias),"",lower?" on 1=1":" ON 1=1",Rule.LATERAL_JOIN.id));
        }
        return edits;
    }

    private List<TextEdit> lowerOrdinary(SqlSyntax source,Dialect target) throws SqlProblem {
        String predicate=ordinary.predicate.in(source.sql);
        if (predicate.indexOf('\r')>=0 || predicate.indexOf('\n')>=0)
            throw new SqlProblem("LATERAL_JOIN_TRIVIA_REQUIRED",ordinary.predicate.start);
        boolean lower=lowerCase(source);
        String keyword=outer?"LEFT JOIN":"INNER JOIN",join=ordinary.condition(target,lower);
        Span clause=tautology==null?new Span(afterAlias,afterAlias):tautology;
        if (tautology!=null) checkTrivia(tautology.in(source.sql),tautology.start);
        List<TextEdit> edits=prefixEdits(source,keyword,lower);
        edits.add(new TextEdit(ordinary.predicate,predicate,"",Rule.LATERAL_JOIN.id));
        edits.add(new TextEdit(clause,clause.in(source.sql),tautology==null?" "+join:join,Rule.LATERAL_JOIN.id));
        return edits;
    }

    boolean lowerCase(SqlSyntax source) throws SqlProblem {
        int index=source.activeIndexAt(prefix.start);
        if (source.sql.charAt(prefix.start)==',') index++;
        String first=source.active.get(index).span.in(source.sql);
        return first.equals(first.toLowerCase(Locale.ROOT));
    }

    // Only a single adjacent plain space can belong to a redundant keyword.
    // Other separators remain outside the patch, including the end of line comments.
    List<Span> words(SqlSyntax source) throws SqlProblem {
        int start=source.activeIndexAt(prefix.start);
        List<Span> parts=new ArrayList<>(4);
        for (int i=start;i<source.active.size() && parts.size()<4;i++) {
            Span word=source.active.get(i).span;
            if (word.end>prefix.end) break;
            if (word.end==prefix.end) {
                if (parts.isEmpty()) break;
                parts.add(word);
                return parts;
            }
            if (i!=start && i+1<source.active.size() && source.active.get(i+1).span.start==word.end+1
                    && source.sql.charAt(word.end)==' ') word=new Span(word.start,word.end+1);
            else if (i>start && parts.get(parts.size()-1).end==word.start-1
                    && source.sql.charAt(word.start-1)==' ') word=new Span(word.start-1,word.end);
            parts.add(word);
        }
        throw new SqlProblem("LATERAL_JOIN_TRIVIA_REQUIRED",prefix.start);
    }

    private List<TextEdit> prefixEdits(SqlSyntax source,String keyword,boolean lower) throws SqlProblem {
        List<Span> parts=words(source);
        List<TextEdit> edits=new ArrayList<>();
        int split=source.sql.charAt(prefix.start)==','?keyword.lastIndexOf(' '):keyword.indexOf(' ');
        for (int i=0;i<parts.size();i++) {
            Span part=parts.get(i);
            String original=part.in(source.sql);
            String output=i==0?keyword.substring(0,split):i==parts.size()-1?keyword.substring(split+1):"";
            if (original.equals(",")) {
                if (part.start>0 && !Character.isWhitespace(source.sql.charAt(part.start-1))) output=" "+output;
                if (part.end==parts.get(i+1).start) output+=" ";
            }
            if (!Token.sameWord(original,output))
                edits.add(new TextEdit(part,original,lower?output.toLowerCase(Locale.ROOT):output,Rule.LATERAL_JOIN.id));
        }
        return edits;
    }

    private static void checkTrivia(String raw,int at) throws SqlProblem {
        if (!raw.matches("[A-Za-z0-9= \\t]+")) throw new SqlProblem("LATERAL_JOIN_TRIVIA_REQUIRED",at);
    }
}
