package io.utililabs.jsm.sql;

import java.util.BitSet;
import io.utililabs.jsm.source.Span;
import net.sf.jsqlparser.expression.AnalyticExpression;
import net.sf.jsqlparser.expression.ArrayConstructor;
import net.sf.jsqlparser.expression.TimezoneExpression;
import net.sf.jsqlparser.expression.CollateExpression;
import net.sf.jsqlparser.expression.ExtractExpression;
import net.sf.jsqlparser.expression.TrimFunction;
import net.sf.jsqlparser.expression.operators.relational.ExistsExpression;
import net.sf.jsqlparser.expression.operators.relational.IsBooleanExpression;
import net.sf.jsqlparser.expression.BinaryExpression;
import net.sf.jsqlparser.expression.CastExpression;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.Function;
import net.sf.jsqlparser.expression.Parenthesis;
import net.sf.jsqlparser.expression.WhenClause;
import net.sf.jsqlparser.expression.CaseExpression;
import net.sf.jsqlparser.expression.SignedExpression;
import net.sf.jsqlparser.expression.NotExpression;
import net.sf.jsqlparser.expression.operators.relational.Between;
import net.sf.jsqlparser.expression.operators.relational.InExpression;
import net.sf.jsqlparser.expression.operators.relational.IsNullExpression;

/** Verifies that the external AST accounts for every significant token of the supported production. */
final class SqlCursor {
    final SqlSyntax syntax;
    private int index;
    private int projectionDepth;

    // Nested CAST, CASE and routine calls re-enter projection through different
    // readers. Keep their recursion budget on the shared statement cursor.
    void enterProjection() throws SqlProblem {
        if (projectionDepth>=syntax.maxDepth) throw problem("PARSE_DEPTH_LIMIT");
        syntax.enterReader(position());
        projectionDepth++;
    }

    void leaveProjection() { projectionDepth--; syntax.leaveReader(); }

    // Validate only the immediate mandatory edges. Children consume their own
    // depth budget when visited. SQL NULL is a real expression, not a missing edge.
    void requireOperand(Expression expression) throws SqlProblem {
        if (expression==null) throw problem("AST_EXPRESSION_INCOMPLETE");
        requireShape(expression);
        if (expression instanceof CastExpression) {
            CastExpression cast=(CastExpression)expression;
            if (cast.getColDataType()==null || cast.getColDataType().getDataType()==null)
                throw problem("AST_EXPRESSION_INCOMPLETE");
            requireChild(expression,cast.getLeftExpression());
        } else if (expression instanceof CollateExpression) {
            CollateExpression collation=(CollateExpression)expression;
            requireChild(expression,collation.getLeftExpression());
            requireSpelling(collation.getCollate());
        } else if (expression instanceof ExtractExpression) {
            ExtractExpression extract=(ExtractExpression)expression;
            requireChild(expression,extract.getExpression());
            requireSpelling(extract.getName());
        } else if (expression instanceof TrimFunction) {
            TrimFunction trim=(TrimFunction)expression;
            requireChild(expression,trim.isUsingFromKeyword()?trim.getFromExpression():trim.getExpression());
            if (trim.getExpression()==expression) throw problem("AST_EXPRESSION_INCOMPLETE");
        } else if (expression instanceof ExistsExpression) {
            requireChild(expression,((ExistsExpression)expression).getRightExpression());
        } else if (expression instanceof IsBooleanExpression) {
            requireChild(expression,((IsBooleanExpression)expression).getLeftExpression());
        } else if (expression instanceof AnalyticExpression) {
            AnalyticExpression call=(AnalyticExpression)expression;
            requireSpelling(call.getName());
            if (call.getExpression()==expression || call.getOffset()==expression ||
                    call.getDefaultValue()==expression || call.getFilterExpression()==expression)
                throw problem("AST_EXPRESSION_INCOMPLETE");
        } else if (expression instanceof CaseExpression) {
            CaseExpression choice=(CaseExpression)expression;
            if (choice.getSwitchExpression()==choice || choice.getElseExpression()==choice)
                throw problem("AST_EXPRESSION_INCOMPLETE");
        } else if (expression instanceof BinaryExpression) {
            BinaryExpression pair=(BinaryExpression)expression;
            requireChild(expression,pair.getLeftExpression());
            requireChild(expression,pair.getRightExpression());
        } else if (expression instanceof Parenthesis) {
            requireChild(expression,((Parenthesis)expression).getExpression());
        } else if (expression instanceof SignedExpression) {
            requireChild(expression,((SignedExpression)expression).getExpression());
        } else if (expression instanceof NotExpression) {
            requireChild(expression,((NotExpression)expression).getExpression());
        } else if (expression instanceof IsNullExpression) {
            requireChild(expression,((IsNullExpression)expression).getLeftExpression());
        } else if (expression instanceof Between) {
            Between test=(Between)expression;
            requireChild(expression,test.getLeftExpression());
            requireChild(expression,test.getBetweenExpressionStart());
            requireChild(expression,test.getBetweenExpressionEnd());
        } else if (expression instanceof InExpression) {
            InExpression test=(InExpression)expression;
            requireChild(expression,test.getLeftExpression());
            requireChild(expression,test.getRightExpression());
        } else if (expression instanceof WhenClause) {
            WhenClause branch=(WhenClause)expression;
            requireChild(expression,branch.getWhenExpression());
            requireChild(expression,branch.getThenExpression());
        }
    }

    WhenClause branch(CaseExpression owner,int index) throws SqlProblem {
        WhenClause clause=SqlSyntax.astAt(owner.getWhenClauses(),index,WhenClause.class,position());
        requireOperand(clause);
        requireChild(owner,clause.getWhenExpression());
        requireChild(owner,clause.getThenExpression());
        return clause;
    }

    private void requireSpelling(String spelling) throws SqlProblem {
        if (spelling==null || spelling.isEmpty()) throw problem("AST_EXPRESSION_INCOMPLETE");
    }

    private void requireChild(Expression owner,Expression child) throws SqlProblem {
        if (child==null || child==owner) throw problem("AST_EXPRESSION_INCOMPLETE");
        requireShape(child);
    }

    // Inspect one layer only. A malformed graph may point back through a
    // nested wrapper, so structural checks must not recurse into other lists.
    private void requireShape(Expression value) throws SqlProblem {
        int at=syntax.expressionOffset(value,position());
        SqlSyntax.requireLeaf(value,at);
        if (value instanceof Function) {
            FunctionContracts.requireName((Function)value,at);
        } else if (value instanceof TimezoneExpression) {
            TimezoneExpression zone=(TimezoneExpression)value;
            Expression input=zone.getLeftExpression();
            if (input==null || input==zone || zone.getTimezoneExpressions()==null || zone.getTimezoneExpressions().isEmpty())
                throw problem("AST_EXPRESSION_INCOMPLETE");
            SqlSyntax.requireLeaf(input,at);
            if (input instanceof Function) FunctionContracts.requireName((Function)input,syntax.expressionOffset(input,at));
            SqlSyntax.astParts(zone.getTimezoneExpressions(),Expression.class,zone,at,null);
        } else if (value instanceof ArrayConstructor) {
            SqlSyntax.astParts(((ArrayConstructor)value).getExpressions(),Expression.class,value,at,null);
        }
    }

    void checkOperand(Expression expression,int depth) throws SqlProblem {
        requireOperand(expression);
        if (depth>syntax.maxDepth) throw problem("PARSE_DEPTH_LIMIT");
        if ((depth&31)==0) SqlSyntax.checkpoint(position());
    }

    private final BitSet consumed=new BitSet();
    int bindCount;
    private final java.util.Deque<Boolean> postfix=new java.util.ArrayDeque<>();
    final java.util.Set<Span> castTokens=new java.util.HashSet<>();
    // Record parser-owned boundaries separately from generated edit text.
    final java.util.Map<Span,Integer> postfixOpenings=new java.util.HashMap<>();
    final java.util.Set<Span> postfixClosings=new java.util.HashSet<>();
    final java.util.Map<Span,String> castSyntax=new java.util.LinkedHashMap<>();
    SqlCursor(SqlSyntax syntax) {
        this.syntax=syntax;
    }
    boolean finished() { return index==syntax.active.size(); }
    void openCast(CastExpression expression) throws SqlProblem {
        requireOperand(expression);
        boolean suffix=syntax.dialect==Dialect.POSTGRESQL && !expression.isUseCastKeyword();
        postfix.push(suffix);
        if (suffix) {
            int at=position();
            Span opening=new Span(at,at);
            postfixOpenings.merge(opening,1,Integer::sum);
            castSyntax.merge(opening,"CAST(",String::concat);
        } else {
            Span name=expect("CAST").span;
            Span open=expect("(").span;
            if (!functionBoundary(name,open.start)) throw new SqlProblem("FUNCTION_NAME_SESSION_REQUIRED",name.end);
            castTokens.add(new Span(name.start,open.end));
        }
    }

    boolean functionBoundary(Span name,int open) {
        if (name.end==open || !syntax.dialect.has(Dialect.Feature.FUNCTION_SPACING)) return true;
        if (open<name.end || !syntax.profile.baselineFamily()) return false;
        if (!syntax.profile.ignoresFunctionSpace() &&
                IdentifierRules.spacingSensitive(name.in(syntax.sql),syntax.dialect)) return false;
        for (int i=name.end;i<open;i++) {
            char c=syntax.sql.charAt(i);
            if (c!=' ' && c!='\t' && c!='\n' && c!='\r') return false;
        }
        return true;
    }

    void castAs() throws SqlProblem {
        if (postfix.isEmpty()) throw problem("CAST_SCOPE_REQUIRED");
        if (!postfix.peek()) { castTokens.add(expect("AS").span); return; }
        Span operator=expect("::").span;
        castTokens.add(operator);
        String before=operator.start>0 && Character.isWhitespace(syntax.sql.charAt(operator.start-1))?"":" ";
        String after=operator.end<syntax.sql.length() && Character.isWhitespace(syntax.sql.charAt(operator.end))?"":" ";
        castSyntax.put(operator,before+"AS"+after);
    }

    void closeCast() throws SqlProblem {
        if (postfix.isEmpty()) throw problem("CAST_SCOPE_REQUIRED");
        if (!postfix.pop()) { castTokens.add(expect(")").span); return; }
        int end=previousEnd();
        Span closing=new Span(end,end);
        postfixClosings.add(closing);
        castSyntax.put(closing,")");
    }
    boolean omitPostfix(Span opening,Span operator,Span closing) {
        String prefix=castSyntax.get(opening);
        if (prefix==null || !prefix.startsWith("CAST(") || !castSyntax.containsKey(operator) ||
                !")".equals(castSyntax.get(closing))) return false;
        Integer count=postfixOpenings.get(opening);
        if (count==null || !postfixClosings.remove(closing)) return false;
        if (count==1) postfixOpenings.remove(opening);
        else postfixOpenings.put(opening,count-1);
        if (prefix.length()==5) castSyntax.remove(opening);
        else castSyntax.put(opening,prefix.substring(5));
        castSyntax.remove(operator);
        castSyntax.remove(closing);
        return true;
    }

    boolean at(String word) {
        return !finished() && (syntax.is(syntax.active.get(index),word) ||
                "?".equals(word) && syntax.active.get(index).kind==Token.Kind.CUSTOM_BIND);
    }
    int position() { return finished()?syntax.sql.length():syntax.active.get(index).span.start; }
    // Never ask the external AST to parse an unchecked integer. The
    // original lexeme owns the value, the AST must prove the same spelling.
    int positiveInteger(Token token,Expression expression,int digits,String issue) throws SqlProblem {
        if (token==null) throw problem(issue);
        int start=token.span.start,length=token.span.end-start;
        if (!(expression instanceof net.sf.jsqlparser.expression.LongValue) || token.kind!=Token.Kind.NUMBER)
            throw new SqlProblem(issue,start);
        String spelling=((net.sf.jsqlparser.expression.LongValue)expression).getStringValue();
        Integer value=SqlType.unsignedDigits(spelling,0,length,digits);
        if (spelling==null || value==null || spelling.length()!=length || spelling.charAt(0)=='0' || !syntax.sql.startsWith(spelling,start))
            throw new SqlProblem(issue,start);
        return value;
    }

    Token take() throws SqlProblem {
        if ((index & 1023)==0) SqlSyntax.checkpoint(position());
        if (finished()) throw problem("UNEXPECTED_END");
        if (consumed.get(index)) throw problem("QUERY_RANGE_OVERLAP");
        consumed.set(index);
        return syntax.active.get(index++);
    }
    void modifier(Integer expected) throws SqlProblem {
        if (finished() || !SqlType.modifier(syntax.active.get(index),syntax.sql,expected))
            throw problem("QUERY_SHAPE_CONTRACT_REQUIRED");
        take();
    }

    void decimalModifiers(SqlType type) throws SqlProblem {
        expect("(");
        modifier(type.precision);
        if (at(",")) {
            take();
            modifier(type.scale);
        } else if (!Integer.valueOf(0).equals(type.scale)) throw problem("EXPLICIT_DECIMAL_DOMAIN_REQUIRED");
        expect(")");
    }

    void comparisonOperator(String operator) throws SqlProblem {
        int start=position();
        for (int i=0;i<operator.length();i++)
            if (expect(String.valueOf(operator.charAt(i))).span.start!=start+i)
                throw problem("COMPARISON_BOUNDARY_REQUIRED");
    }

    Token expect(String word) throws SqlProblem {
        if (!at(word)) throw problem("QUERY_SHAPE_CONTRACT_REQUIRED");
        return take();
    }
    SqlProblem problem(String code) { return new SqlProblem(code,position()); }
    int index() { return index; }
    int previousEnd() { return index==0?0:syntax.active.get(index-1).span.end; }
    void seek(int index) throws SqlProblem {
        if (index<0 || index>syntax.active.size()) throw problem("QUERY_SOURCE_RANGE_REQUIRED");
        this.index=index;
    }
    Span[] tokenPair(Span clause) throws SqlProblem {
        int first=indexAt(clause.start);
        if (first+1>=syntax.active.size() || syntax.active.get(first+1).span.end!=clause.end)
            throw new SqlProblem("CLAUSE_TOKEN_PAIR_REQUIRED",clause.start);
        return new Span[]{syntax.active.get(first).span,syntax.active.get(first+1).span};
    }

    int indexAt(int offset) throws SqlProblem {
        return syntax.activeIndexAt(offset);
    }
    void skipVerified(int start,int end) throws SqlProblem {
        if (start<0 || index!=start || end<start || end>syntax.active.size() || consumed.nextClearBit(start)<end)
            throw problem("QUERY_SOURCE_RANGE_REQUIRED");
        index=end;
    }
    int bindOrdinal(net.sf.jsqlparser.expression.JdbcParameter marker) throws SqlProblem {
        return syntax.bindOrdinal(index,marker);
    }
    boolean allConsumed() { return finished() && postfix.isEmpty() && consumed.cardinality()==syntax.active.size(); }
}
