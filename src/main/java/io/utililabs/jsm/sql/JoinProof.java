package io.utililabs.jsm.sql;

import io.utililabs.jsm.source.Span;
import java.util.*;

/** Checks the boundaries and key ownership of rewritten joins against the target parse. */
final class JoinProof {
    private final Map<Span,QueryContract.Wildcard> wildcards=new HashMap<>();
    private final Map<Span,JoinUsing> named=new HashMap<>();
    private final Map<Span,JoinUsing.MergedColumn> merged=new HashMap<>();
    private final Map<Span,LegacyOuterJoin> legacy=new HashMap<>();
    private final Map<Span,LateralJoin> lateral=new HashMap<>();
    private final SqlSyntax source,target;
    private final QueryContract original,candidate;

    JoinProof(SqlSyntax source,QueryContract before,SqlSyntax target,QueryContract after) throws SqlProblem {
        this.source=source;
        this.target=target;
        this.original=before;
        this.candidate=after;
        if (before==null) return;
        if (source.dialect==Dialect.ORACLE && target.dialect!=Dialect.ORACLE) {
            for (LegacyOuterJoin join:before.legacyJoins) {
                legacy.put(join.comma,join);
                legacy.put(join.where,join);
                if (join.boundary!=null) legacy.put(join.boundary,join);
                for (Span marker:join.markers) legacy.put(marker,join);
            }
        }
        for (QueryContract.Wildcard star:before.namedJoinWildcards) wildcards.put(star.marker,star);
        if (target.dialect==Dialect.SQLSERVER && source.dialect!=target.dialect) {
            for (JoinUsing join:before.usingJoins) {
                named.put(join.clause,join);
                if (join.natural!=null) named.put(join.natural,join);
            }
            for (JoinUsing.MergedColumn key:before.mergedJoinColumns) merged.put(key.range,key);
        }
        for (LateralJoin x:before.lateralJoins) {
            if (x.ordinary!=null) {
                requirePrefix(x);
                lateral.put(x.ordinary.predicate,x);
                lateral.put(x.tautology==null?new Span(x.afterAlias,x.afterAlias):x.tautology,x);
            } else if (source.sql.charAt(x.prefix.start)==',' && LateralJoin.lateral(target.profile) &&
                    target.dialect!=Dialect.POSTGRESQL) {
                requirePrefix(x);
            } else if (x.apply && !LateralJoin.apply(target.profile) || !x.apply && !LateralJoin.lateral(target.profile)) {
                if (x.requiresOn && x.tautology==null)
                    throw new SqlProblem("LATERAL_JOIN_CONDITION_REQUIRED",x.afterAlias);
                requirePrefix(x);
                if (x.outer || x.requiresOn) lateral.put(x.apply?new Span(x.afterAlias,x.afterAlias):x.tautology,x);
            } else if (x.booleanWord!=null && target.dialect==Dialect.ORACLE) lateral.put(x.booleanWord,x);
        }
    }

    boolean legacy(Span range,Span changed) {
        LegacyOuterJoin join=legacy.remove(range);
        if (join==null) return false;
        String prior=range.in(source.sql),next=changed.in(target.sql);
        if (range.equals(join.comma)) {
            if (!",".equals(prior)) return false;
            String expected=join.kind==QueryContract.JoinKind.LEFT?"LEFT JOIN":"RIGHT JOIN";
            String left=range.start>0 && Character.isWhitespace(source.sql.charAt(range.start-1))?"":" ";
            String right=range.end<source.sql.length() && Character.isWhitespace(source.sql.charAt(range.end))?"":" ";
            return Token.sameWord(next,left+expected+right);
        }
        if (range.equals(join.where)) return Token.sameWord(prior,"WHERE") && Token.sameWord(next,"ON");
        if (range.equals(join.boundary)) return Token.sameWord(prior,"AND") && Token.sameWord(next,"WHERE");
        if (!"(+)".equals(prior)) return false;
        boolean adjacent=range.end<source.sql.length() &&
                Character.isLetter(source.sql.codePointAt(range.end));
        if (!adjacent) return next.isEmpty();
        return " ".equals(next) && changed.end<target.sql.length() &&
                Character.isLetter(target.sql.codePointAt(changed.end));
    }

    boolean complete() { return legacy.isEmpty() && named.isEmpty() && merged.isEmpty() && lateral.isEmpty() && wildcards.isEmpty(); }

    boolean wildcard(Span range,Span changed,boolean mergedKeys) {
        QueryContract.Wildcard star=wildcards.remove(range);
        if (star==null || mergedKeys!=star.mergedKeys || star.columns.isEmpty() || !"*".equals(range.in(source.sql)))
            return false;
        Phrase p=new Phrase(target.sql,changed.start,changed.end);
        for (int i=0;i<star.columns.size();i++) {
            if (i>0 && !p.take(", ")) return false;
            QueryContract.Column column=star.columns.get(i);
            if (column.value instanceof NullFallback && mergedKeys) {
                List<TypedValue> inputs=((NullFallback)column.value).inputs;
                if (inputs.size()<2 || inputs.size()>NullFallback.MAX_COALESCE_INPUTS || !p.take("CAST(COALESCE(")) return false;
                for (int j=0;j<inputs.size();j++)
                    if (j>0 && !p.take(", ") || !p.reference(star,inputs.get(j),false)) return false;
                if (!castEnd(p,column.type())) return false;
            } else {
                if (!p.reference(star,column.value,i==0 && star.qualified)) return false;
                if (!mergedKeys && column.label.equals(((Scalar)column.value).field.name)) continue;
            }
            if (!p.take(" AS ") || !p.identifier(column.label)) return false;
        }
        return p.done();
    }

    boolean using(Span range,Span changed) {
        JoinUsing join=named.remove(range);
        if (join==null) return false;
        if (range.equals(join.natural)) return changed.start==changed.end;
        int start=changed.start;
        if (join.natural!=null) {
            if (start>=changed.end || target.sql.charAt(start)!=' ') return false;
            start++;
        }
        Condition predicate=candidate.joinPredicates.get(new Span(start,changed.end));
        if (predicate==null) return false;
        Phrase p=new Phrase(target.sql,start,changed.end);
        if (!p.take("ON ")) return false;
        if (join.left.isEmpty() && !p.take("1 = 1")) return false;
        for (int i=0;i<join.left.size();i++) {
            if (i>0 && !p.take(" AND ")) return false;
            JoinUsing.MergedColumn key=join.mergedInputs.get(i);
            if (key==null?!p.field(join.leftRelations.get(i),join.left.get(i)):!mergedInput(p,key)) return false;
            if (!p.take(" = ") ||
                    !p.field(join.rightRelation,join.right.get(i))) return false;
        }
        if (!p.done()) return false;
        String left=keyEvidence(join.natural==null?"USING":"NATURAL",join.predicate,join.left.size());
        String right=keyEvidence("ON",predicate,join.left.size());
        if (left==null || right==null) return false;
        original.verifiedRoles.put(range,left);
        candidate.verifiedRoles.put(changed,right);
        return true;
    }

    // Read each side's own predicate tree. Check every key, bounding only
    // the displayed type detail. No table names, column names or values.
    private static String keyEvidence(String form,Condition predicate,int keys) {
        return keyEvidence(form,predicate,keys,null);
    }

    private static String keyEvidence(String form,Condition predicate,int keys,List<LateralJoin.Key> correlations) {
        if (predicate==null) return null;
        StringBuilder result=new StringBuilder("JOIN ").append(form).append(" KEYS ").append(keys);
        Deque<Condition> pending=new ArrayDeque<>();
        pending.push(predicate);
        int count=0;
        while (!pending.isEmpty()) {
            Condition test=pending.pop();
            if (test.op==Condition.Op.AND && test.first!=null && test.second!=null) {
                pending.push(test.second);
                pending.push(test.first);
                continue;
            }
            if (test.left==null || test.right==null) return null;
            if (correlations==null) {
                if (test.op!=Condition.Op.EQ) return null;
            } else if (count>=correlations.size() || test.op!=correlations.get(count).comparison ||
                    test.op.comparisonSymbol()==null) return null;
            if (++count<=8 && keys>0) result.append(' ').append(test.op).append('(').append(QueryContract.domain(test.left))
                    .append(',').append(QueryContract.domain(test.right)).append(')');
        }
        if (count!=Math.max(1,keys)) return null;
        if (keys==0) result.append(" TRUE");
        if (keys>8) result.append(" +").append(keys-8);
        return result.toString();
    }

    boolean merged(Span range,Span changed) {
        JoinUsing.MergedColumn key=merged.remove(range);
        if (key==null || !key.type.knownNumericDomain(target.dialect)) return false;
        Phrase p=new Phrase(target.sql,changed.start,changed.end);
        return mergedInput(p,key) && p.done();
    }

    private boolean mergedInput(Phrase p,JoinUsing.MergedColumn key) {
        if (key.owners.size()<2 || key.owners.size()>NullFallback.MAX_COALESCE_INPUTS ||
                !p.take("CAST(COALESCE(")) return false;
        for (int i=0;i<key.owners.size();i++)
            if (i>0 && !p.take(", ") || !p.field(key.owners.get(i),key.columns.get(i))) return false;
        return castEnd(p,key.type);
    }

    private boolean castEnd(Phrase p,SqlType type) {
        if (type==null || !type.knownNumericDomain(target.dialect) || !p.take(") AS ")) return false;
        if (type.integer!=null) {
            if (!p.take(type.integer.spelling(target.dialect))) return false;
        } else if (!p.take(target.dialect.decimalCast) || !p.take("("+type.precision+","+type.scale+")")) return false;
        return p.take(")");
    }

    private final Map<Span,String> prefixWords=new HashMap<>();

    private void requirePrefix(LateralJoin x) throws SqlProblem {
        List<Span> words=x.words(source);
        boolean lower=x.lowerCase(source);
        String first,last;
        if (x.ordinary!=null) {
            first=x.outer?"LEFT":"INNER";
            last="JOIN";
        } else if (source.sql.charAt(x.prefix.start)==',' && LateralJoin.lateral(target.profile)) {
            first="CROSS JOIN";
            last="LATERAL";
        } else if (x.apply) {
            first=x.outer?"LEFT":"CROSS";
            last="JOIN LATERAL";
        } else {
            first=x.outer?"OUTER":"CROSS";
            last="APPLY";
        }
        for (int i=0;i<words.size();i++) {
            Span word=words.get(i);
            String expected=i==0?first:i==words.size()-1?last:"";
            if (i==0 && word.in(source.sql).equals(",")) {
                if (word.start>0 && !Character.isWhitespace(source.sql.charAt(word.start-1))) expected=" "+expected;
                if (word.end==words.get(1).start) expected+=" ";
            }
            if (Token.sameWord(word.in(source.sql),expected)) continue;
            lateral.put(word,x);
            prefixWords.put(word,lower?expected.toLowerCase(Locale.ROOT):expected);
        }
    }

    boolean lateral(Span range,Span changed) throws SqlProblem {
        LateralJoin x=lateral.remove(range);
        if (x==null) return false;
        String expected=prefixWords.remove(range);
        if (expected!=null) return expected.equals(changed.in(target.sql));
        if (range.equals(x.booleanWord)) return changed.in(target.sql).equals("1=1");
        boolean lower=x.lowerCase(source);
        LateralJoin.Ordinary join=x.ordinary;
        if (join==null) return x.apply?changed.in(target.sql).equals(lower?" on 1=1":" ON 1=1"):changed.start==changed.end;
        if (range.equals(join.predicate)) return changed.start==changed.end;
        Phrase p=new Phrase(target.sql,changed.start,changed.end);
        if (x.tautology==null && !p.take(" ")) return false;
        Condition predicate=candidate.joinPredicates.get(new Span(p.at,changed.end));
        if (predicate==null || !p.take(lower?"on ":"ON ")) return false;
        for (int i=0;i<join.keys.size();i++) {
            if (i>0 && !p.take(lower?" and ":" AND ")) return false;
            LateralJoin.Key key=join.keys.get(i);
            boolean local=key.localFirst;
            if (!p.field(local?key.localAlias:key.outerAlias,local?key.localColumn:key.outerColumn) ||
                    !p.take(" "+key.comparison.comparisonSymbol()+" ") || !p.field(local?key.outerAlias:key.localAlias,local?key.outerColumn:key.localColumn))
                return false;
        }
        if (!p.done()) return false;
        String correlation=keyEvidence("CORRELATED WHERE",join.correlation,join.keys.size(),join.keys);
        String on=keyEvidence("ON",predicate,join.keys.size(),join.keys);
        if (correlation==null || on==null) return false;
        original.verifiedRoles.put(join.predicate,correlation);
        candidate.verifiedRoles.put(changed,on);
        return true;
    }

    private final class Phrase {
        final String sql;
        final int end;
        int at;
        Phrase(String sql,int start,int end) { this.sql=sql; this.at=start; this.end=end; }
        boolean take(String word) {
            if (word==null || word.length()>end-at || !sql.startsWith(word,at)) return false;
            at+=word.length();
            return true;
        }
        boolean identifier(String name) {
            int start=at;
            return name!=null && take(SchemaCatalog.quoteIdentifier(name,target.dialect)) &&
                    name.equals(candidate.names.get(new Span(start,at)));
        }
        boolean reference(QueryContract.Wildcard star,TypedValue value,boolean retainedOwner) {
            if (!(value instanceof Scalar)) return false;
            Scalar field=(Scalar)value;
            return field.field!=null && (retainedOwner || identifier(star.owners.get(field.relation)) && take(".")) &&
                    identifier(field.field.name);
        }
        boolean field(String owner,String column) {
            return take(SchemaCatalog.quoteIdentifier(owner,target.dialect)) && take(".") &&
                    take(SchemaCatalog.quoteIdentifier(column,target.dialect));
        }
        boolean done() { return at==end; }
    }
}
