package io.utililabs.jsm.sql;

import io.utililabs.jsm.source.*;
import java.math.BigInteger;
import java.util.*;
import net.sf.jsqlparser.expression.AllValue;
import net.sf.jsqlparser.expression.BinaryExpression;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.NullValue;
import net.sf.jsqlparser.expression.LongValue;
import net.sf.jsqlparser.expression.JdbcParameter;
import net.sf.jsqlparser.statement.select.*;

/** Row selection from a proved ordering, including complete peer groups at the boundary. */
final class RowLimit {
    enum Syntax { LIMIT, LIMIT_COMMA, FETCH, OFFSET_ROWS, OFFSET, TOP, ROWNUM }
    // Use the smallest possible offset and largest count for the upper row bound.
    final int offset,maxOffset;
    final Integer count,minCount;
    private final Operand skip,take;

    private static final class Operand {
        final int low,high,ordinal;
        final Span token;
        final int[] choices;
        Operand(int literal) { this(literal,literal,0,null,new int[0]); }
        Operand(int low,int high,int ordinal,Span marker,int[] choices) {
            this.choices=choices;
            this.low=low; this.high=high; this.ordinal=ordinal; this.token=marker;
        }
        boolean same(Operand other) {
            return other!=null && low==other.low && high==other.high && ordinal==other.ordinal &&
                    Arrays.equals(choices,other.choices);
        }
        boolean hits(long first,long last) {
            if (first>last || high<first || low>last) return false;
            if (choices.length==0) return true;
            int i=Arrays.binarySearch(choices,(int)Math.max(low,first));
            if (i<0) i=-i-1;
            return i<choices.length && choices[i]<=last;
        }
    }

    // Positions strictly inside a peer group split rows with identical sort keys.
    // Sparse alternatives stay discrete. Never enumerate a parameter interval.
    boolean cutsPeers(int start,int end) {
        long first=(long)start+1,last=(long)end-1;
        if (first>last) return false;
        if (skip.hits(first,last)) return true;
        return !extendTies && endInside(first,last);
    }

    boolean endInside(long first,long last) {
        if (take==null || first>last) return false;
        if (skip.choices.length==0) return take.hits(first-skip.high,last-skip.low);
        if (take.choices.length==0) return skip.hits(first-take.high,last-take.low);
        for (int value:skip.choices) if (take.hits(first-value,last-value)) return true;
        return false;
    }

    boolean skips(int rows) { return skip.hits(rows,rows); }

    boolean bound() { return skip.ordinal!=0 || take!=null && take.ordinal!=0; }
    boolean variable() { return offset!=maxOffset || !Objects.equals(count,minCount); }
    final Span span;
    final Syntax syntax;
    final boolean explicitOffset,offsetWithRows;
    final boolean extendTies;
    private final boolean withTies;
    final int header,tail;
    private RowLimit(Operand offset,Operand count,Span span,Syntax syntax,boolean explicitOffset,boolean offsetWithRows,
                     boolean withTies,boolean extendTies,int header,int tail) {
        skip=offset; take=count;
        this.offset=offset.low; maxOffset=offset.high;
        this.count=count==null?null:count.high;
        minCount=count==null?null:count.low;
        this.span=span; this.syntax=syntax;
        this.explicitOffset=explicitOffset;
        this.offsetWithRows=offsetWithRows;
        this.withTies=withTies; this.extendTies=extendTies; this.header=header; this.tail=tail;
    }

    /** An Oracle outer ROWNUM cap is applied to the ordered input, before outer projection. */
    static final class OuterCap {
        private final List<String> tokens=new ArrayList<>();
        private int count;
        private int remaining=64;

        static OuterCap recognize(PlainSelect select,SqlSyntax syntax) throws SqlProblem {
            Dialect db=syntax.dialect;
            if (db!=Dialect.ORACLE || !(select.getFromItem() instanceof ParenthesedSelect) ||
                    select.getFromItem() instanceof LateralSubSelect || select.getFromItem().getAlias()==null ||
                    select.getJoins()!=null && !select.getJoins().isEmpty() || select.getDistinct()!=null ||
                    select.getGroupBy()!=null || select.getHaving()!=null || select.getOrderByElements()!=null ||
                    select.getLimit()!=null || select.getOffset()!=null || select.getFetch()!=null || select.getTop()!=null ||
                    select.getSelectItems()==null || select.getSelectItems().isEmpty()) return null;
            for (Object element:SqlSyntax.astCells(select.getSelectItems(),0)) {
                SelectItem<?> item=SqlSyntax.astPart(element,SelectItem.class,0);
                if ( !(item.getExpression() instanceof net.sf.jsqlparser.schema.Column ||
                        item.getExpression() instanceof AllColumns)) return null;
            }
            if (select.getWhere()==null) return null;
            OuterCap cap=new OuterCap();
            long end=cap.prefix(select.getWhere(),syntax,false);
            if (end<1 || end>Integer.MAX_VALUE) return null;
            cap.count=(int)end;
            return cap;
        }

        // A valid subtree accepts exactly positions 1 through end. A tautology
        // has no upper limit. Reject holes and empty prefixes even inside OR.
        private static final long UNBOUNDED=Long.MAX_VALUE;
        private static final long UNKNOWN=-1;

        private long prefix(Expression input,SqlSyntax syntax,boolean negated) throws SqlProblem {
            if (input==null || --remaining<0) return UNKNOWN;
            SqlSyntax.GroupedOperand predicate=syntax.groupedOperand(input,0);
            Expression where=predicate.value;
            groups(predicate.depth,"(");
            long end;
            boolean and=where instanceof net.sf.jsqlparser.expression.operators.conditional.AndExpression;
            if (and || where instanceof net.sf.jsqlparser.expression.operators.conditional.OrExpression) {
                BinaryExpression both=(BinaryExpression)where;
                long left=prefix(both.getLeftExpression(),syntax,negated);
                if (left==UNKNOWN) return UNKNOWN;
                tokens.add(and?"AND":"OR");
                long right=prefix(both.getRightExpression(),syntax,negated);
                if (right==UNKNOWN) return UNKNOWN;
                end=and!=negated?Math.min(left,right):Math.max(left,right);
            } else if (where instanceof net.sf.jsqlparser.expression.NotExpression) {
                tokens.add("NOT");
                end=prefix(((net.sf.jsqlparser.expression.NotExpression)where).getExpression(),syntax,!negated);
            } else if (where instanceof net.sf.jsqlparser.expression.operators.relational.Between) {
                net.sf.jsqlparser.expression.operators.relational.Between range=
                        (net.sf.jsqlparser.expression.operators.relational.Between)where;
                if (range.isNot()!=negated || side(range.getLeftExpression(),syntax)!=-1) return UNKNOWN;
                if (range.isNot()) tokens.add("NOT");
                tokens.add("BETWEEN");
                int start=side(range.getBetweenExpressionStart(),syntax);
                if (start<0 || start>1) return UNKNOWN;
                tokens.add("AND");
                end=side(range.getBetweenExpressionEnd(),syntax);
                if (end<1) return UNKNOWN;
            } else if (where instanceof BinaryExpression) {
                BinaryExpression comparison=(BinaryExpression)where;
                String operator=comparison.getStringExpression();
                if (!Arrays.asList("<","<=",">",">=","=").contains(operator)) return UNKNOWN;
                int left=side(comparison.getLeftExpression(),syntax);
                tokens.add(operator);
                int right=side(comparison.getRightExpression(),syntax);
                if (left==-2 || right==-2 || (left==-1)==(right==-1)) return UNKNOWN;
                int value=left==-1?right:left;
                if ("=".equals(operator)) {
                    if (negated || value!=1) return UNKNOWN;
                    end=1;
                } else {
                    boolean upper=(left==-1)==operator.startsWith("<");
                    boolean strict=operator.length()==1;
                    if (upper!=negated) {
                        end=strict!=negated?value-1:value;
                        if (end<1) return UNKNOWN;
                    } else {
                        if (value>(strict!=negated?0:1)) return UNKNOWN;
                        end=UNBOUNDED;
                    }
                }
            } else return UNKNOWN;
            groups(predicate.depth,")");
            return end;
        }

        private void groups(int depth,String token) {
            for (int i=0;i<depth;i++) tokens.add(token);
        }

        // Negative sentinels cannot collide with unsigned row literals.
        private int side(Expression input,SqlSyntax syntax) throws SqlProblem {
            if (input==null) return -2;
            SqlSyntax.GroupedOperand part=syntax.groupedOperand(input,0);
            groups(part.depth,"(");
            int result;
            if (part.value instanceof Column) {
                Column key=(Column)part.value;
                if (key.getTable()!=null || !Token.sameWord(key.getColumnName(),"ROWNUM")) return -2;
                result=-1;
                tokens.add("ROWNUM");
            } else if (part.value instanceof LongValue) {
                BigInteger raw=SqlSyntax.unsignedLiteral((LongValue)part.value);
                if (raw==null || raw.signum()<0 || raw.bitLength()>31) return -2;
                result=raw.intValue();
                tokens.add(raw.toString());
            } else return -2;
            groups(part.depth,")");
            return result;
        }

        RowLimit attach(QueryContract.Node inner,SqlCursor cursor,SchemaCatalog schema) throws SqlProblem {
            int end=cursor.previousEnd();
            if (inner.limit!=null || inner.ordering.isEmpty())
                throw missingProof(schema,inner,end,inner.limit==null);
            return finish(inner,cursor,schema,new RowLimit(new Operand(0),new Operand(count),new Span(end,end),
                    Syntax.ROWNUM,false,false,false,false,-1,end));
        }

        Span consume(SqlCursor cursor) throws SqlProblem {
            int start=cursor.expect("WHERE").span.start;
            for (String token:tokens) {
                char initial=token.charAt(0);
                if (initial>='0' && initial<='9') {
                    Span number=cursor.take().span;
                    String raw=number.in(cursor.syntax.sql);
                    if (!raw.matches("[0-9]{1,10}") || !new BigInteger(raw).toString().equals(token))
                        throw new SqlProblem("ROW_LIMIT_INTEGER_REQUIRED",number.start);
                } else if (initial=='<' || initial=='>' || initial=='=') cursor.comparisonOperator(token);
                else cursor.expect(token);
            }
            Span clause=new Span(start,cursor.previousEnd());
            if (!clause.in(cursor.syntax.sql).matches("[A-Za-z0-9()<=> \t]+"))
                throw new SqlProblem("ROW_LIMIT_TRIVIA_REWRITE_REQUIRED",start);
            return clause;
        }
    }

    static final class TopClause {
        final Operand count;
        final boolean ties;
        final Span span;
        TopClause(Operand count,boolean ties,Span span) { this.count=count; this.ties=ties; this.span=span; }
    }

    static TopClause readTop(Top top,SqlCursor cursor) throws SqlProblem {
        if (top==null) return null;
        int start=cursor.expect("TOP").span.start;
        if (cursor.syntax.dialect!=Dialect.SQLSERVER || top.isPercentage())
            throw new SqlProblem("ROW_LIMIT_TOP_CONTRACT_REQUIRED",start);
        if (top.hasParenthesis()) cursor.expect("(");
        Operand count=integer(top.getExpression(),cursor);
        if (count.ordinal!=0 && !top.hasParenthesis()) throw cursor.problem("ROW_LIMIT_TOP_CONTRACT_REQUIRED");
        if (top.hasParenthesis()) cursor.expect(")");
        if (top.isWithTies()) { cursor.expect("WITH"); cursor.expect("TIES"); }
        return new TopClause(count,top.isWithTies(),new Span(start,cursor.previousEnd()));
    }

    static RowLimit read(Select select,QueryContract.Node query,SqlCursor cursor,TopClause top,int header,SchemaCatalog schema) throws SqlProblem {
        Limit limit=select.getLimit();
        Offset offset=select.getOffset();
        Fetch fetch=select.getFetch();
        int tail=cursor.previousEnd();
        if (top!=null) {
            if (limit!=null || offset!=null || fetch!=null) throw cursor.problem("ROW_LIMIT_TOP_CONTRACT_REQUIRED");
            return finish(query,cursor,schema,new RowLimit(new Operand(0),top.count,top.span,Syntax.TOP,false,false,top.ties,
                    top.ties && !query.uniqueOrder(),header,tail));
        }
        if (limit==null && offset==null && fetch==null) return null;
        int start=cursor.position();
        Operand skip=new Operand(0),count=null;
        boolean ties=false;
        Syntax syntax;
        if (limit!=null) {
            if (fetch!=null || limit.getRowCount() instanceof AllValue || limit.getRowCount() instanceof NullValue ||
                    limit.getByExpressions()!=null && !limit.getByExpressions().isEmpty())
                throw cursor.problem("ROW_LIMIT_DOMAIN_REQUIRED");
            cursor.expect("LIMIT");
            syntax=Syntax.LIMIT;
            if (limit.getOffset()!=null) {
                skip=integer(limit.getOffset(),cursor);
                cursor.expect(",");
                syntax=Syntax.LIMIT_COMMA;
            }
            count=integer(limit.getRowCount(),cursor);
        } else syntax=Syntax.OFFSET;
        boolean explicitOffset=offset!=null;
        if (explicitOffset) {
            if (syntax==Syntax.LIMIT_COMMA) throw cursor.problem("ROW_LIMIT_DOMAIN_REQUIRED");
            cursor.expect("OFFSET");
            skip=integer(offset.getOffset(),cursor);
            if (limit==null && (cursor.at("ROW") || cursor.at("ROWS"))) {
                cursor.take();
                syntax=Syntax.OFFSET_ROWS;
            }
        }
        boolean offsetRows=syntax==Syntax.OFFSET_ROWS;
        if (fetch!=null) {
            cursor.expect("FETCH");
            if (!(cursor.at("FIRST") || cursor.at("NEXT"))) throw cursor.problem("ROW_FETCH_CONTRACT_REQUIRED");
            cursor.take();
            if ((cursor.at("ROW") || cursor.at("ROWS")) && cursor.syntax.dialect!=Dialect.SQLSERVER) count=new Operand(1);
            else count=integer(fetch.getExpression(),cursor);
            rows(cursor);
            if (cursor.at("WITH")) {
                cursor.take(); cursor.expect("TIES"); ties=true;
            } else {
                if (!cursor.at("ONLY")) throw cursor.problem("ROW_LIMIT_TIES_OR_PERCENT_REQUIRED");
                cursor.take();
            }
            syntax=Syntax.FETCH;
            if (missingOffsetRows(cursor.syntax.dialect,explicitOffset,offsetRows))
                throw cursor.problem("ROW_LIMIT_OFFSET_REQUIRED");
        }
        return finish(query,cursor,schema,new RowLimit(skip,count,new Span(start,cursor.previousEnd()),syntax,explicitOffset,offsetRows,
                ties,ties && !query.uniqueOrder(),header,tail));
    }

    private static SqlProblem missingProof(SchemaCatalog schema,QueryContract.Node node,int at,boolean eligible) {
        return schema.missingOrderProof("ROW_LIMIT_ORDER_PROOF_REQUIRED",at,
                eligible && !node.ordering.isEmpty() && node.grouping==null &&
                node.relations.stream().anyMatch(r->r.sourceQuery<0 && !r.identity.isEmpty()));
    }

    // Sort ties are interchangeable only when every varying output has exact
    // ordering equality. Use the combined set domain, never the first arm.
    // This permits a stable cut but cannot remove WITH TIES.
    private static boolean identicalSetPeers(QueryContract.Node query,Dialect dialect) {
        if (query.kind!=QueryContract.Kind.SET || query.columns.isEmpty() || query.ordering.isEmpty()) return false;
        BitSet positions=new BitSet();
        for (OrderKey key:query.ordering) {
            if (key.column<1 || key.column>query.columns.size()) return false;
            positions.set(key.column);
        }
        for (int i=0;i<query.columns.size();i++) {
            QueryContract.Column column=query.columns.get(i);
            if (column.distinctValues()==1) continue;
            SqlType type=column.type();
            if (!positions.get(i+1) || type==null || !(type.knownNumericDomain(dialect) ||
                    type.temporal() && type.zone==SqlType.Zone.NONE && type.fractionDigits!=null &&
                            column.provenCivilInput())) return false;
        }
        return true;
    }

    private static RowLimit finish(QueryContract.Node query,SqlCursor cursor,SchemaCatalog schema,RowLimit limit) throws SqlProblem {
        int start=limit.span.start;
        if ((!limit.withTies || query.ordering.isEmpty() || limit.maxOffset!=0) &&
                !query.uniqueOrder() && !identicalSetPeers(query,cursor.syntax.dialect) &&
                (query.constants==null || !query.constants.stablePage(limit,query.ordering)))
            throw missingProof(schema,query,start,true);
        if (limit.minCount!=null && limit.minCount==0) {
            if (limit.take.ordinal!=0) throw pageBindProblem(limit.take.token.start,limit.take.ordinal);
            throw new SqlProblem("ROW_LIMIT_ZERO_CONTRACT_REQUIRED",start);
        }
        if (!allowed(cursor.syntax.profile,limit.syntax) || limit.withTies && !allowsTies(cursor.syntax.profile,limit.syntax))
            throw new SqlProblem("ROW_LIMIT_PROFILE_REQUIRED",start);
        if (limit.extendTies && query.constants!=null &&
                query.constants.endsBetweenPeers(limit,query.ordering)) {
            limit=new RowLimit(limit.skip,limit.take,limit.span,limit.syntax,limit.explicitOffset,
                    limit.offsetWithRows,true,false,limit.header,limit.tail);
        }
        if (cursor.syntax.dialect==Dialect.ORACLE) {
            Set<String> labels=new HashSet<>();
            for (QueryContract.Column column:query.columns) if (!labels.add(column.label))
                throw new SqlProblem("ROW_LIMIT_COLUMN_LABEL_CONFLICT",start);
        }
        return limit;
    }

    private static void rows(SqlCursor cursor) throws SqlProblem {
        if (!(cursor.at("ROW") || cursor.at("ROWS"))) throw cursor.problem("ROW_LIMIT_SYNTAX_REQUIRED");
        cursor.take();
    }
    private static Operand integer(Expression expression,SqlCursor cursor) throws SqlProblem {
        int start=cursor.position();
        if (expression instanceof JdbcParameter) {
            int ordinal=cursor.bindOrdinal((JdbcParameter)expression);
            BindContract bind=cursor.syntax.bindings.get(ordinal-1);
            if (bind==null || bind.nullability!=TypedValue.Nullability.NOT_NULL || bind.domain==null ||
                    bind.domain.integer==null || bind.range==null || bind.range.scale!=0)
                throw pageBindProblem(start,ordinal);
            int min,max;
            int[] choices=new int[bind.range.choices.size()];
            try {
                for (int i=0;i<choices.length;i++) {
                    java.math.BigDecimal value=bind.range.choices.get(i).knownNumber();
                    if (value==null) throw pageBindProblem(start,ordinal);
                    choices[i]=value.intValueExact();
                }
                Arrays.sort(choices);
                min=bind.range.min.intValueExact();
                max=bind.range.max.intValueExact();
            } catch (ArithmeticException outside) { throw pageBindProblem(start,ordinal); }
            if (min<0 || max<min) throw pageBindProblem(start,ordinal);
            Span marker=cursor.take().span;
            cursor.bindCount++;
            return new Operand(min,max,ordinal,marker,choices);
        }
        if (!(expression instanceof LongValue)) throw cursor.problem("ROW_LIMIT_INTEGER_REQUIRED");
        Span literal=cursor.take().span;
        String raw=literal.in(cursor.syntax.sql);
        if (!raw.matches("[0-9]{1,10}")) throw new SqlProblem("ROW_LIMIT_INTEGER_REQUIRED",start);
        BigInteger value=new BigInteger(raw);
        if (!value.equals(SqlSyntax.unsignedLiteral((LongValue)expression)) || value.compareTo(BigInteger.valueOf(Integer.MAX_VALUE))>0)
            throw new SqlProblem("ROW_LIMIT_INTEGER_REQUIRED",start);
        return new Operand(value.intValue(),value.intValue(),0,literal,new int[0]);
    }

    private static SqlProblem pageBindProblem(int at,int ordinal) {
        return new SqlProblem("ROW_LIMIT_BIND_DOMAIN_REQUIRED",at,"","BIND["+ordinal+"] → ROW_LIMIT");
    }

    void collectNativeForms(Dialect dialect,Set<SqlPlan.Feature> features) {
        if (syntax==Syntax.FETCH || syntax==Syntax.OFFSET_ROWS && dialect!=Dialect.POSTGRESQL)
            features.add(SqlPlan.Feature.FETCH);
        if (syntax==Syntax.FETCH && withTies) features.add(SqlPlan.Feature.FETCH_TIES);
    }

    private static boolean allowed(DialectProfile profile,Syntax syntax) {
        if (syntax==Syntax.ROWNUM) return profile.dialect==Dialect.ORACLE;
        if (syntax==Syntax.FETCH) return DialectGrammar.Production.FETCH.accepts(profile);
        switch (profile.dialect) {
            case MYSQL: case MARIADB: return syntax==Syntax.LIMIT || syntax==Syntax.LIMIT_COMMA;
            case POSTGRESQL: return syntax!=Syntax.LIMIT_COMMA && syntax!=Syntax.TOP;
            case SQLSERVER: if (syntax==Syntax.TOP) return true;
                return syntax==Syntax.OFFSET_ROWS && DialectGrammar.Production.FETCH.accepts(profile);
            case ORACLE: case TIBERO:
                return syntax==Syntax.OFFSET_ROWS && DialectGrammar.Production.FETCH.accepts(profile);
            default: return false;
        }
    }
    private static boolean allowsTies(DialectProfile profile,Syntax syntax) {
        if (syntax==Syntax.TOP) return profile.dialect==Dialect.SQLSERVER;
        return syntax==Syntax.FETCH && DialectGrammar.Production.FETCH_TIES.accepts(profile);
    }

    boolean sameRows(RowLimit other) {
        return other!=null && skip.same(other.skip) &&
                (take==null?other.take==null:take.same(other.take)) && extendTies==other.extendTies;
    }
    boolean requiresRewrite(DialectProfile target) {
        return !allowed(target,syntax) || withTies && !allowsTies(target,syntax) ||
                syntax==Syntax.FETCH && missingOffsetRows(target.dialect,explicitOffset,offsetWithRows);
    }
    private static boolean missingOffsetRows(Dialect db,boolean explicitOffset,boolean offsetWithRows) {
        return (db==Dialect.SQLSERVER || db==Dialect.MARIADB) && !offsetWithRows ||
                (db==Dialect.ORACLE || db==Dialect.TIBERO) && explicitOffset && !offsetWithRows;
    }

    static final String PAGE_ALIAS="jsm_page";

    List<TextEdit> membershipEdits(SqlSyntax source,DialectProfile target,Span page) throws SqlProblem {
        List<TextEdit> result=new ArrayList<>();
        result.add(insert(page.start,"SELECT * FROM ("));
        String close=") AS "+PAGE_ALIAS;
        for (TextEdit edit:edits(source,target)) {
            if (edit.range.start==page.end && edit.range.end==page.end) close=edit.replacement+close;
            else result.add(edit);
        }
        result.add(insert(page.end,close));
        return result;
    }

    // Keep literal spelling and trivia attached to the original operand whenever
    // the target clause can express the same physical order.
    boolean preserveOperands(SqlSyntax source) {
        if (syntax==Syntax.TOP || syntax==Syntax.ROWNUM || take==null || take.token==null) return false;
        if (bound()) {
            // Keep the existing one-slot form if the other operand has no
            // attached trivia and can legally change position around the bind.
            Operand literal=take.ordinal==0?take:skip;
            if (literal.ordinal!=0 || literal.token==null) return false;
            int index=operandIndex(source,literal.token.start);
            return index>0 && protectedGap(source.sql,source.active.get(index-1).span.end,literal.token.start) ||
                    index+1<source.active.size() && source.active.get(index+1).span.start<span.end &&
                    protectedGap(source.sql,literal.token.end,source.active.get(index+1).span.start);
        }
        for (int i=span.start;i<span.end;i++) {
            char c=source.sql.charAt(i);
            if (c=='/' || c=='-' || c=='#' || c=='\r' || c=='\n' || c=='\t') return true;
        }
        return false;
    }

    private List<Operand> anchors(RowLimit original) {
        List<Operand> ordered=new ArrayList<>(2);
        if (skip.token!=null && (skip.ordinal!=0 || original!=null && original.skip.token!=null)) ordered.add(skip);
        if (take!=null && take.token!=null && (take.ordinal!=0 || original!=null)) ordered.add(take);
        ordered.sort(Comparator.comparingInt(value->value.token.start));
        return ordered;
    }

    private static int operandIndex(SqlSyntax syntax,int offset) {
        int low=0,high=syntax.active.size();
        while (low<high) {
            int mid=(low+high)>>>1;
            if (syntax.active.get(mid).span.start<offset) low=mid+1;
            else high=mid;
        }
        return low;
    }

    List<Span> clauseParts(SqlSyntax syntax,RowLimit original) {
        List<Span> parts=new ArrayList<>(3);
        int start=span.start;
        for (Operand operand:anchors(original)) {
            // Work only on active clause tokens. Protected gaps on either
            // side of a marker remain attached to the original driver slot.
            int end=operand.token.start;
            int low=operandIndex(syntax,end);
            if (low>0) {
                Span previous=syntax.active.get(low-1).span;
                if (previous.start>=start && previous.end<=end &&
                        (start==span.start || protectedGap(syntax.sql,previous.end,end))) end=previous.end;
            }
            parts.add(new Span(start,end));
            start=operand.token.end;
            if (low+1<syntax.active.size()) {
                int next=syntax.active.get(low+1).span.start;
                if (next<span.end && protectedGap(syntax.sql,start,next)) start=next;
            }
        }
        parts.add(new Span(start,span.end));
        return parts;
    }

    private static boolean protectedGap(String sql,int start,int end) {
        for (int i=start;i<end;i++) if (sql.charAt(i)!=' ') return true;
        return false;
    }

    private static void appendOperand(List<StringBuilder> parts,Operand value,List<Operand> markers) throws SqlProblem {
        if (!markers.contains(value)) parts.get(parts.size()-1).append(value.low);
        else {
            Operand expected=parts.size()>markers.size()?null:markers.get(parts.size()-1);
            if (expected!=value) {
                if (value.ordinal==0 || expected!=null && expected.ordinal==0)
                    throw new SqlProblem("ROW_LIMIT_TRIVIA_REWRITE_REQUIRED",value.token.start);
                throw new SqlProblem("BIND_CONTRACT_CHANGED",value.token.start,"ORDER",
                        "ROW_LIMIT BIND["+value.ordinal+"] → "+(expected==null?"EXTRA":"BIND["+expected.ordinal+"]"));
            }
            parts.add(new StringBuilder());
        }
    }

    // Markers stay in the original byte stream. The changed clauses own only the gaps.
    private List<TextEdit> anchoredEdits(SqlSyntax source,DialectProfile target) throws SqlProblem {
        if (syntax==Syntax.TOP) throw new SqlProblem("ROW_LIMIT_TOP_CONTRACT_REQUIRED",span.start);
        RowLimit original=preserveOperands(source)?this:null;
        List<Operand> order=anchors(original);
        List<StringBuilder> rendered=new ArrayList<>(3);
        rendered.add(new StringBuilder());
        // A comma LIMIT places the offset marker first. When the target also
        // accepts standard FETCH, keep both driver slots at their original offsets.
        boolean offsetFirst=order.size()==2 && order.get(0)==skip;
        boolean standard=offsetFirst && !allowed(target,Syntax.LIMIT_COMMA) && allowed(target,Syntax.FETCH);
        if (extendTies) {
            if (!allowsTies(target,Syntax.FETCH))
                throw new SqlProblem("ROW_LIMIT_TIES_TARGET_REQUIRED",span.start);
            if (explicitOffset || target.dialect==Dialect.MARIADB) {
                rendered.get(0).append("OFFSET ");
                appendOperand(rendered,skip,order);
                rendered.get(rendered.size()-1).append(" ROWS ");
            }
            rendered.get(rendered.size()-1).append("FETCH FIRST ");
            appendOperand(rendered,take,order);
            rendered.get(rendered.size()-1).append(" ROWS WITH TIES");
        } else if (target.dialect.has(Dialect.Feature.LIMIT_OFFSET) && !standard) {
            if (take==null) throw new SqlProblem("ROW_LIMIT_TARGET_COUNT_REQUIRED",span.start);
            rendered.get(0).append("LIMIT ");
            if (offsetFirst && allowed(target,Syntax.LIMIT_COMMA)) {
                appendOperand(rendered,skip,order);
                rendered.get(rendered.size()-1).append(", ");
                appendOperand(rendered,take,order);
            } else {
                appendOperand(rendered,take,order);
                if (offset!=0 || order.contains(skip)) {
                    rendered.get(rendered.size()-1).append(" OFFSET ");
                    appendOperand(rendered,skip,order);
                }
            }
        } else {
            if (!allowed(target,take==null?Syntax.OFFSET_ROWS:Syntax.FETCH))
                throw new SqlProblem("ROW_LIMIT_PROFILE_REQUIRED",span.start);
            rendered.get(0).append("OFFSET ");
            appendOperand(rendered,skip,order);
            rendered.get(rendered.size()-1).append(" ROWS");
            if (take!=null) {
                rendered.get(rendered.size()-1).append(" FETCH NEXT ");
                appendOperand(rendered,take,order);
                rendered.get(rendered.size()-1).append(" ROWS ONLY");
            }
        }
        List<Span> parts=clauseParts(source,original);
        if (parts.size()!=rendered.size()) throw new SqlProblem("BIND_CONTRACT_CHANGED",span.start);
        List<TextEdit> edits=new ArrayList<>();
        String style=parts.get(0).in(source.sql);
        for (int i=0;i<parts.size();i++) {
            Span range=parts.get(i);
            String before=range.in(source.sql);
            if (!before.matches("[A-Za-z0-9, \t]*")) throw new SqlProblem("ROW_LIMIT_TRIVIA_REWRITE_REQUIRED",range.start);
            String text=rendered.get(i).toString();
            if (i>0 && range.start>order.get(i-1).token.end && text.startsWith(" "))
                text=text.substring(1);
            if (i<order.size() && range.end<order.get(i).token.start && text.endsWith(" "))
                text=text.substring(0,text.length()-1);
            String replacement=Token.styleKeywords(style,text);
            if (!before.equals(replacement)) edits.add(new TextEdit(range,before,replacement,Rule.ROW_LIMIT.id));
        }
        return edits;
    }

    List<TextEdit> edits(SqlSyntax original,DialectProfile target) throws SqlProblem {
        if (!requiresRewrite(target)) return Collections.emptyList();
        if (syntax==Syntax.ROWNUM) {
            String clause;
            if (target.dialect.has(Dialect.Feature.LIMIT_OFFSET)) clause=" LIMIT "+count;
            else if (allowed(target,Syntax.FETCH)) clause=" OFFSET 0 ROWS FETCH NEXT "+count+" ROWS ONLY";
            else throw new SqlProblem("ROW_LIMIT_PROFILE_REQUIRED",span.start);
            return Collections.singletonList(TextEdit.insertion(tail,clause,Rule.ROW_LIMIT.id,Rule.NULL_ORDER.id));
        }
        if (bound() || preserveOperands(original)) return anchoredEdits(original,target);
        String before=span.in(original.sql);
        if (!before.matches("[A-Za-z0-9,() \\t]+")) throw new SqlProblem("ROW_LIMIT_TRIVIA_REWRITE_REQUIRED",span.start);
        String replacement;
        if (extendTies) {
            if (target.dialect==Dialect.SQLSERVER && header>=0 && offset==0) {
                return Arrays.asList(insert(header,Token.styleKeywords(before," TOP ("+count+") WITH TIES")),
                        new TextEdit(span,before,"",Rule.ROW_LIMIT.id));
            }
            if (!allowsTies(target,Syntax.FETCH)) throw new SqlProblem("ROW_LIMIT_TIES_TARGET_REQUIRED",span.start);
            String skipRows=explicitOffset || target.dialect==Dialect.MARIADB?"OFFSET "+offset+" ROWS ":"";
            replacement=skipRows+"FETCH FIRST "+count+" ROWS WITH TIES";
        } else if (target.dialect.has(Dialect.Feature.LIMIT_OFFSET)) {
            if (count==null) throw new SqlProblem("ROW_LIMIT_TARGET_COUNT_REQUIRED",span.start);
            replacement="LIMIT "+count+(offset==0?"":" OFFSET "+offset);
        } else {
            Syntax style=count==null?Syntax.OFFSET_ROWS:Syntax.FETCH;
            if (!allowed(target,style)) throw new SqlProblem("ROW_LIMIT_PROFILE_REQUIRED",span.start);
            replacement="OFFSET "+offset+" ROWS"+(count==null?"":" FETCH NEXT "+count+" ROWS ONLY");
        }
        replacement=Token.styleKeywords(before,replacement);
        if (syntax==Syntax.TOP) return Arrays.asList(new TextEdit(span,before,"",Rule.ROW_LIMIT.id),
                TextEdit.insertion(tail," "+replacement,Rule.ROW_LIMIT.id,Rule.NULL_ORDER.id));
        return Collections.singletonList(new TextEdit(span,before,replacement,Rule.ROW_LIMIT.id));
    }

    private static TextEdit insert(int at,String replacement) {
        return new TextEdit(new Span(at,at),"",replacement,Rule.ROW_LIMIT.id);
    }

}
