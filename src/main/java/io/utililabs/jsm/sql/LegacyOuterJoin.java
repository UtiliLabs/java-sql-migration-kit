package io.utililabs.jsm.sql;

import io.utililabs.jsm.source.Span;
import io.utililabs.jsm.source.TextEdit;
import java.util.*;
import net.sf.jsqlparser.expression.*;
import net.sf.jsqlparser.expression.operators.conditional.AndExpression;
import net.sf.jsqlparser.expression.operators.relational.*;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.select.*;

/** Oracle column-side outer markers in a two-table, left-associated WHERE. */
final class LegacyOuterJoin {
    final QueryContract.JoinKind kind;
    final Expression match,filter;
    final List<Span> markers=new ArrayList<>();
    Span comma,where,boundary;

    private LegacyOuterJoin(int optional,Expression match,Expression filter) {
        kind=optional==1?QueryContract.JoinKind.LEFT:QueryContract.JoinKind.RIGHT;
        this.match=match;
        this.filter=filter;
    }

    static LegacyOuterJoin read(PlainSelect select,List<Join> joins,SqlCursor cursor) throws SqlProblem {
        Expression root=select.getWhere();
        if (root==null || !DialectGrammar.Production.MARKED_OUTER_JOIN.accepts(cursor.syntax.profile) || joins==null || joins.size()!=1 ||
                !joins.get(0).isSimple() || !(select.getFromItem() instanceof Table) ||
                !(joins.get(0).getRightItem() instanceof Table)) return null;
        Deque<Expression> terms=new ArrayDeque<>();
        while (root instanceof AndExpression) {
            if (terms.size()>=32) return null;
            AndExpression and=(AndExpression)root;
            if (and.getRightExpression()==null || and.getLeftExpression()==null) return null;
            terms.push(and.getRightExpression());
            root=and.getLeftExpression();
        }
        terms.push(root);
        MatchScope scope=new MatchScope();
        Expression match=null,filter=null;
        for (Expression term:terms) {
            // A parenthesized group is indivisible. Moving the WHERE boundary
            // through it would reassign comments and change predicate precedence.
            if (postFilter(term,0)) {
                if (match==null) return null;
                filter=append(filter,term);
            } else {
                if (!scope.accept(term,select,joins.get(0),cursor,0)) return null;
                if (filter!=null) throw cursor.problem("LEGACY_JOIN_SCOPE_REQUIRED");
                match=append(match,term);
            }
        }
        if (!scope.related) return null;
        return new LegacyOuterJoin(scope.optional,match,filter);
    }

    private static final class MatchScope {
        private String[] owners;
        private int optional=-1,remaining=128;
        private boolean related;

        boolean accept(Expression term,PlainSelect select,Join join,SqlCursor cursor,int depth) throws SqlProblem {
            if (depth>32 || --remaining<0) return false;
            if (term instanceof Parenthesis)
                return accept(((Parenthesis)term).getExpression(),select,join,cursor,depth+1);
            if (term instanceof AndExpression) {
                AndExpression group=(AndExpression)term;
                return accept(group.getLeftExpression(),select,join,cursor,depth+1) &&
                        accept(group.getRightExpression(),select,join,cursor,depth+1);
            }
            if (!(term instanceof ComparisonOperator)) return false;
            ComparisonOperator comparison=(ComparisonOperator)term;
            int side=comparison.getOldOracleJoinSyntax();
            if (side==SupportsOldOracleJoinSyntax.NO_ORACLE_JOIN) return false;
            if (side!=SupportsOldOracleJoinSyntax.ORACLE_JOIN_LEFT && side!=SupportsOldOracleJoinSyntax.ORACLE_JOIN_RIGHT)
                throw cursor.problem("LEGACY_JOIN_SCOPE_REQUIRED");
            if (owners==null) owners=new String[]{alias((Table)select.getFromItem()),alias((Table)join.getRightItem())};
            boolean first=side==SupportsOldOracleJoinSyntax.ORACLE_JOIN_RIGHT;
            Expression marked=first?comparison.getLeftExpression():comparison.getRightExpression();
            Expression other=first?comparison.getRightExpression():comparison.getLeftExpression();
            int owner=owner(marked,owners);
            if (owner<0 || optional>=0 && owner!=optional) throw cursor.problem("LEGACY_JOIN_SCOPE_REQUIRED");
            optional=owner;
            if (other instanceof Column) {
                if (owner(other,owners)!=1-owner) throw cursor.problem("LEGACY_JOIN_SCOPE_REQUIRED");
                related=true;
            } else if (!constant(other)) throw cursor.problem("LEGACY_JOIN_SCOPE_REQUIRED");
            return true;
        }
    }

    private static Expression append(Expression previous,Expression term) {
        return previous==null?term:new AndExpression(previous,term);
    }
    private static boolean constant(Expression value) {
        return value instanceof LongValue || value instanceof StringValue || value instanceof JdbcParameter ||
                value instanceof CastExpression && ((CastExpression)value).getLeftExpression() instanceof JdbcParameter;
    }
    // Filter only the null-extended rows. Never absorb a second unmarked
    // column comparison into a partially marked composite join key.
    private static boolean postFilter(Expression term,int depth) {
        if (depth>32) return false;
        if (term instanceof Parenthesis) return postFilter(((Parenthesis)term).getExpression(),depth+1);
        if (term instanceof AndExpression || term instanceof net.sf.jsqlparser.expression.operators.conditional.OrExpression) {
            BinaryExpression branch=(BinaryExpression)term;
            return postFilter(branch.getLeftExpression(),depth+1) && postFilter(branch.getRightExpression(),depth+1);
        }
        if (term instanceof IsNullExpression) return ((IsNullExpression)term).getLeftExpression() instanceof Column;
        if (term instanceof Between) {
            Between range=(Between)term;
            return range.getLeftExpression() instanceof Column && constant(range.getBetweenExpressionStart()) &&
                    constant(range.getBetweenExpressionEnd());
        }
        if (term instanceof InExpression) {
            InExpression in=(InExpression)term;
            if (!(in.getLeftExpression() instanceof Column) || !(in.getRightExpression() instanceof ParenthesedExpressionList<?>))
                return false;
            ParenthesedExpressionList<?> items=(ParenthesedExpressionList<?>)in.getRightExpression();
            if (items.isEmpty() || items.size()>256) return false;
            for (Expression item:items) if (!constant(item)) return false;
            return true;
        }
        if (!(term instanceof ComparisonOperator)) return false;
        ComparisonOperator comparison=(ComparisonOperator)term;
        if (comparison.getOldOracleJoinSyntax()!=SupportsOldOracleJoinSyntax.NO_ORACLE_JOIN) return false;
        Expression a=comparison.getLeftExpression(),b=comparison.getRightExpression();
        return a instanceof Column && constant(b) || b instanceof Column && constant(a);
    }
    private static String alias(Table table) throws SqlProblem {
        String name=table.getAlias()==null?table.getName():table.getAlias().getName();
        if (name==null || name.isEmpty()) throw new SqlProblem("LEGACY_JOIN_SCOPE_REQUIRED",0);
        return SchemaCatalog.identifier(name,Dialect.ORACLE);
    }
    private static int owner(Expression expression,String[] owners) throws SqlProblem {
        if (!(expression instanceof Column)) return -1;
        Table qualifier=((Column)expression).getTable();
        if (qualifier==null || qualifier.getName()==null || owners[0].equals(owners[1])) return -1;
        String name=SchemaCatalog.identifier(qualifier.getName(),Dialect.ORACLE);
        return name.equals(owners[0])?0:name.equals(owners[1])?1:-1;
    }

    void consume(SqlCursor cursor,TypedValue column) throws SqlProblem {
        if (!(column instanceof Scalar) || ((Scalar)column).scopeDepth!=0 ||
                ((Scalar)column).relation!=(kind==QueryContract.JoinKind.LEFT?1:0))
            throw cursor.problem("LEGACY_JOIN_SCOPE_REQUIRED");
        int start=cursor.expect("(").span.start;
        cursor.expect("+");
        Span span=new Span(start,cursor.expect(")").span.end);
        if (!span.in(cursor.syntax.sql).equals("(+)")) throw new SqlProblem("LEGACY_JOIN_TRIVIA_REQUIRED",start);
        markers.add(span);
    }

    void emit(SqlSyntax source,List<TextEdit> edits) {
        String sql=source.sql;
        String join=kind==QueryContract.JoinKind.LEFT?"LEFT JOIN":"RIGHT JOIN";
        String keyword=where.in(sql);
        String before=comma.start>0 && Character.isWhitespace(sql.charAt(comma.start-1))?"":" ";
        String after=comma.end<sql.length() && Character.isWhitespace(sql.charAt(comma.end))?"":" ";
        replace(edits,sql,comma,before+FunctionContracts.builtinCase(keyword,join)+after);
        replace(edits,sql,where,FunctionContracts.builtinCase(keyword,"ON"));
        if (boundary!=null) replace(edits,sql,boundary,keyword);
        for (Span marker:markers) {
            // The closing parenthesis can be the only token boundary before
            // AND, GROUP, ORDER, etc. Keep comments and existing gaps intact.
            boolean gap=marker.end<sql.length() && Character.isLetter(sql.codePointAt(marker.end));
            replace(edits,sql,marker,gap?" ":"");
        }
    }

    private static void replace(List<TextEdit> edits,String sql,Span span,String replacement) {
        edits.add(new TextEdit(span,span.in(sql),replacement,Rule.LEGACY_OUTER_JOIN.id));
    }
}
