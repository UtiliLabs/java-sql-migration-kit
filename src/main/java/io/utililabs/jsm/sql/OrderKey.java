package io.utililabs.jsm.sql;

import io.utililabs.jsm.source.*;
import java.util.*;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.LongValue;
import net.sf.jsqlparser.expression.Function;
import net.sf.jsqlparser.expression.CaseExpression;
import net.sf.jsqlparser.expression.WhenClause;
import net.sf.jsqlparser.expression.BinaryExpression;
import net.sf.jsqlparser.expression.operators.conditional.AndExpression;
import net.sf.jsqlparser.expression.operators.conditional.OrExpression;
import net.sf.jsqlparser.expression.operators.relational.IsNullExpression;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.statement.select.OrderByElement;

/** A typed sort key, including its effective NULL placement. */
final class OrderKey {
    enum Nulls { FIRST, LAST, IRRELEVANT, UNCONFIRMED }
    final int column,anchor;
    final Scalar expression;
    final boolean ascending,analytic;
    final Nulls nulls;
    final Span keyword,placement;
    final Span rank;
    private final String rankField,keywordStyle;

    private OrderKey(int column,Scalar expression,int anchor,boolean ascending,Nulls nulls,Span keyword,Span placement,boolean analytic,String keywordStyle) {
        this.keywordStyle=keywordStyle;
        this.analytic=analytic;
        this.column=column; this.anchor=anchor; this.ascending=ascending; this.nulls=nulls;
        this.expression=expression;
        this.keyword=keyword; this.placement=placement;
        rank=null; rankField=null;
    }

    private OrderKey(OrderKey base,Span rank,String field,Nulls effective) {
        analytic=base.analytic;
        keywordStyle=base.keywordStyle;
        column=base.column; expression=base.expression; anchor=base.anchor; ascending=base.ascending;
        keyword=base.keyword; placement=base.placement; nulls=effective;
        this.rank=rank;
        rankField=field;
    }
    static boolean explicitNulls(Dialect db) {
        switch (db) {
            case ORACLE: case POSTGRESQL: case TIBERO: return true;
            default: return false;
        }
    }
    private static Nulls defaultNulls(Dialect db,boolean ascending) {
        boolean low;
        switch (db) {
            case MYSQL: case MARIADB: case SQLSERVER: low=true; break;
            case ORACLE: case POSTGRESQL: case TIBERO: low=false; break;
            default: throw new IllegalArgumentException("Unknown sorting profile");
        }
        return low==ascending?Nulls.FIRST:Nulls.LAST;
    }
    // Tibero 7.2.2 SQL Reference documents different defaults in
    // analytic order_by_clause and SELECT order_by_clause. A hidden
    // result key also has column=-1; its position is not its scope.
    static Nulls defaultPlacement(DialectProfile profile,boolean ascending,boolean analytic) {
        if (!analytic || profile.dialect!=Dialect.TIBERO) return defaultNulls(profile.dialect,ascending);
        if (!profile.atLeast(7,2,2) || !profile.beforeVersion(70203)) return Nulls.UNCONFIRMED;
        return ascending?Nulls.FIRST:Nulls.LAST;
    }

    static Map<String,String> placementEvidence(DialectProfile profile) {
        Map<String,String> evidence=new LinkedHashMap<>();
        evidence.put("explicit",explicitNulls(profile.dialect)?"ALLOWED":"FORBIDDEN");
        evidence.put("groupOrder",profile.groupOrder().name());
        evidence.put("resultAscending",defaultPlacement(profile,true,false).name());
        Nulls window=defaultPlacement(profile,true,true);
        evidence.put("windowAscending",window.name());
        return Collections.unmodifiableMap(evidence);
    }

    static Iterator<OrderByElement> entries(List<?> items,SqlCursor cursor) throws SqlProblem {
        List<OrderByElement> keys=SqlSyntax.astSnapshot(items,OrderByElement.class,cursor.position());
        if (keys.isEmpty()) throw cursor.problem("ORDER_KEY_EXPRESSION_REQUIRED");
        return keys.iterator();
    }

    static List<OrderKey> read(List<OrderByElement> items,List<QueryContract.Column> columns,
                               QueryReader reader,ExpressionReader expressions,boolean allowRank) throws SqlProblem {
        if (items==null) return Collections.emptyList();
        SqlCursor cursor=reader.cursor;
        String orderStyle=cursor.expect("ORDER").span.in(cursor.syntax.sql);
        cursor.expect("BY");
        List<OrderKey> result=new ArrayList<>();
        Dialect db=cursor.syntax.dialect;
        Map<String,Integer> labels=null;
        Map<Scalar,Integer> projected=null;
        Set<Integer> positions=new HashSet<>();
        Set<Scalar> hidden=new HashSet<>();
        boolean folded=RelationScope.reviewCase(db) || RelationScope.reviewCase(reader.target);
        Iterator<OrderByElement> entries=OrderKey.entries(items,cursor);
        while (entries.hasNext()) {
            OrderByElement item=entries.next();
            if (!result.isEmpty()) cursor.expect(",");
            if (item.getExpression()==null) throw cursor.problem("ORDER_KEY_EXPRESSION_REQUIRED");
            int rankStart=cursor.position();
            if (item.getExpression() instanceof Function)
                FunctionContracts.checkRuntimeContract(((Function)item.getExpression()).getMultipartName(),db,rankStart);
            Rank prefix=rank(item,entries,expressions,allowRank,cursor);
            RankInputs tested=prefix==null?null:prefix.tested;
            Nulls ranked=prefix==null?null:prefix.nulls;
            if (prefix!=null) item=prefix.item;
            int keyStart=cursor.position();
            SqlSyntax.GroupedOperand operand=expressions!=null?
                    cursor.syntax.groupedOperand(item.getExpression(),keyStart):null;
            if (operand!=null && (operand.value instanceof net.sf.jsqlparser.expression.CollateExpression ||
                    operand.value instanceof net.sf.jsqlparser.expression.CastExpression ||
                    operand.value instanceof Function)) {
                // Keep grouping and comments in the source. Consume the expression
                // again at its own location, including its own physical bind slots.
                for (int i=0;i<operand.depth;i++) cursor.expect("(");
                TypedValue repeated=expressions.resultValue(operand.value);
                for (int i=0;i<operand.depth;i++) cursor.expect(")");
                int index=projectedExpression(columns,repeated,rankStart);
                OrderKey key;
                if (index<1) {
                    // A lossless cast of an input column can be ordered without
                    // adding a projection. Keep its result domain for comparison,
                    // and use the source column only as the null witness.
                    if (!allowRank || !(repeated instanceof Scalar) || !repeated.safeToRepeat() ||
                            !(operand.value instanceof net.sf.jsqlparser.expression.CastExpression) ||
                            rankColumn((Scalar)repeated,db)==null ||
                            columns.stream().anyMatch(col->col.value instanceof AggregateValue))
                        throw new SqlProblem("ORDER_KEY_EXPRESSION_REQUIRED",rankStart);
                    Scalar field=(Scalar)repeated;
                    if (!hidden.add(field) && (db==Dialect.SQLSERVER || reader.target==Dialect.SQLSERVER))
                        throw new SqlProblem("ORDER_KEY_DUPLICATE",rankStart);
                    key=direction(item,cursor,-1,field,cursor.previousEnd(),false,field.nullability(),false,orderStyle);
                } else {
                    if (!positions.add(index) && (db==Dialect.SQLSERVER || reader.target==Dialect.SQLSERVER))
                        throw new SqlProblem("ORDER_KEY_DUPLICATE",rankStart);
                    QueryContract.Column output=columns.get(index-1);
                    requireOrderDomain(output,cursor);
                    key=direction(item,cursor,index,null,cursor.previousEnd(),output.rowConstant,output.nullability,false,orderStyle);
                }
                if (tested!=null) {
                    if (!tested.matches(rankInputs(repeated,db)))
                        throw new SqlProblem("ORDER_NULL_RANK_MISMATCH",rankStart);
                    key=new OrderKey(key,new Span(rankStart,keyStart),null,
                            key.nulls==Nulls.IRRELEVANT?Nulls.IRRELEVANT:ranked);
                } else if (allowRank && !key.matchesDefault(reader.target) &&
                        !explicitNulls(reader.target)) {
                    String field=rankReference(expressions,repeated,reader.target,key.keywordStyle);
                    if (field!=null) key=new OrderKey(key,new Span(rankStart,rankStart),field,key.nulls);
                }
                expressions.finishEvaluations(QueryContract.Node.Site.ORDER,result.size(),rankStart);
                result.add(key);
                continue;
            }
            Column sortColumn=item.getExpression() instanceof Column?(Column)item.getExpression():null;
            boolean inputOnly=false;
            if (sortColumn!=null && sortColumn.getTable()==null) {
                if (labels==null) {
                    // Expansion (ß/SS) and single-code-point case collisions
                    // (Kelvin sign/K) must both invalidate ambiguous lookups.
                    // The exact spelling is checked again before binding.
                    labels=folded?new TreeMap<>(String.CASE_INSENSITIVE_ORDER):new HashMap<>();
                    for (int i=0;i<columns.size();i++) {
                        if ((i&255)==255) SqlSyntax.checkpoint(rankStart);
                        String label=columns.get(i).label;
                        if (!label.isEmpty()) labels.merge(folded?IdentifierRules.collisionKey(label):label,i+1,(a,b)->0);
                    }
                    if (expressions!=null) expressions.relations.checkOrderLabels(labels,columns,folded);
                }
                String name=SchemaCatalog.identifier(sortColumn.getColumnName(),db);
                inputOnly=allowRank && expressions!=null && !labels.containsKey(folded?IdentifierRules.collisionKey(name):name);
            }
            if (sortColumn!=null && (inputOnly || sortColumn.getTable()!=null)) {
                if (expressions==null) throw cursor.problem("ORDER_KEY_EXPRESSION_REQUIRED");
                int at=cursor.position();
                Scalar reference=orderedField(item,expressions);
                if (inputOnly && (!reference.directKey() || labels.containsKey(folded?
                        IdentifierRules.collisionKey(reference.field.name):reference.field.name)))
                    throw new SqlProblem("ORDER_LABEL_INPUT_COLLISION",at);
                if (tested!=null && !reference.equals(tested.field)) throw new SqlProblem("ORDER_NULL_RANK_MISMATCH",rankStart);
                if (projected==null) {
                    projected=new HashMap<>();
                    for (int i=0;i<columns.size();i++) {
                        if ((i&255)==255) SqlSyntax.checkpoint(rankStart);
                        TypedValue value=columns.get(i).value;
                        if (!(value instanceof Scalar)) continue;
                        Scalar field=(Scalar)value;
                        if (field.origin==Scalar.Origin.COLUMN && field.inputType==field.type && field.scopeDepth==0)
                            projected.merge(field,i+1,(a,b)->0);
                    }
                }
                int index=projected.getOrDefault(reference,-1);
                if (index==0 || index<0 && (!allowRank || !reference.directKey() ||
                        columns.stream().anyMatch(col->col.value instanceof AggregateValue)))
                    throw new SqlProblem("ORDER_LABEL_AMBIGUOUS_OR_MISSING",at);
                boolean fresh=index<0?hidden.add(reference):positions.add(index);
                if (!fresh && (db==Dialect.SQLSERVER || reader.target==Dialect.SQLSERVER))
                    throw new SqlProblem("ORDER_KEY_DUPLICATE",at);
                int end=cursor.previousEnd();
                OrderKey key=direction(item,cursor,index,index<0?reference:null,end,false,
                        index<0?reference.nullability():columns.get(index-1).nullability,false,orderStyle);
                if (tested!=null) key=new OrderKey(key,new Span(rankStart,at),null,
                        key.nulls==Nulls.IRRELEVANT?Nulls.IRRELEVANT:ranked);
                else if (allowRank && !key.matchesDefault(reader.target) && !explicitNulls(reader.target)) {
                    String field=inputOnly?rankReference(expressions,reference,reader.target,key.keywordStyle):
                            qualifiedName(expressions,at,end,reader.target);
                    if (!inputOnly && field!=null) field+=Token.styleKeywords(key.keywordStyle," IS NULL");
                    if (field!=null) key=new OrderKey(key,new Span(at,at),field,key.nulls);
                }
                if (expressions!=null) expressions.finishEvaluations(QueryContract.Node.Site.ORDER,result.size(),rankStart);
                result.add(key);
                continue;
            }
            Token ordinal=cursor.take();
            String text=ordinal.span.in(cursor.syntax.sql);
            int column;
            if (item.getExpression() instanceof LongValue) {
                column=cursor.positiveInteger(ordinal,item.getExpression(),6,"ORDER_KEY_POSITION_REQUIRED");
                if (column>columns.size())
                    throw new SqlProblem("ORDER_KEY_POSITION_REQUIRED",ordinal.span.start);
            } else if (sortColumn!=null && labels!=null) {
                if (sortColumn.getTable()!=null || !text.equals(sortColumn.getColumnName()))
                    throw new SqlProblem("ORDER_KEY_EXPRESSION_REQUIRED",ordinal.span.start);
                String name=SchemaCatalog.identifier(text,db);
                column=labels.getOrDefault(folded?IdentifierRules.collisionKey(name):name,0);
                if (column<0) throw new SqlProblem("ORDER_LABEL_INPUT_COLLISION",ordinal.span.start);
                if (column==0 || !name.equals(columns.get(column-1).label))
                    throw new SqlProblem("ORDER_LABEL_AMBIGUOUS_OR_MISSING",ordinal.span.start);
                reader.contract.names.put(ordinal.span,name);
            } else throw new SqlProblem("ORDER_KEY_EXPRESSION_REQUIRED",ordinal.span.start);
            QueryContract.Column resultColumn=columns.get(column-1);
            if (!positions.add(column) && (db==Dialect.SQLSERVER || reader.target==Dialect.SQLSERVER))
                throw new SqlProblem("ORDER_KEY_DUPLICATE",ordinal.span.start);
            requireOrderDomain(resultColumn,cursor);
            OrderKey key=direction(item,cursor,column,null,ordinal.span.end,resultColumn.rowConstant,resultColumn.nullability,false,orderStyle);
            if (tested!=null) {
                if (!tested.matches(rankInputs(resultColumn.value,db))) throw new SqlProblem("ORDER_NULL_RANK_MISMATCH",rankStart);
                key=new OrderKey(key,new Span(rankStart,ordinal.span.start),null,
                        key.nulls==Nulls.IRRELEVANT?Nulls.IRRELEVANT:ranked);
            } else if (allowRank && expressions!=null &&
                    !key.matchesDefault(reader.target) && !explicitNulls(reader.target)) {
                String field=rankReference(expressions,resultColumn.value,reader.target,key.keywordStyle);
                if (field!=null) key=new OrderKey(key,new Span(rankStart,rankStart),field,key.nulls);
            }
            if (expressions!=null) expressions.finishEvaluations(QueryContract.Node.Site.ORDER,result.size(),rankStart);
            result.add(key);
        }
        return Collections.unmodifiableList(result);
    }
    static List<OrderKey> groupOrder(GroupingContract group,List<QueryContract.Column> columns,SqlCursor cursor)
            throws SqlProblem {
        if (group.extended) throw new SqlProblem("GROUPING_ORDER_PROFILE_REQUIRED",group.groupEnd);
        List<OrderKey> result=new ArrayList<>();
        Set<Integer> used=new HashSet<>();
        for (Scalar key:group.keys) {
            int index=projectedExpression(columns,key,group.groupEnd);
            if (index<1) throw new SqlProblem("GROUPING_ORDER_PROFILE_REQUIRED",group.groupEnd);
            if (!used.add(index)) continue;
            QueryContract.Column column=columns.get(index-1);
            requireOrderDomain(column,cursor);
            Nulls nulls=column.rowConstant || column.nullability==TypedValue.Nullability.NOT_NULL ||
                    column.nullability==TypedValue.Nullability.NULL_ONLY?Nulls.IRRELEVANT:
                    defaultPlacement(cursor.syntax.profile,true,false);
            result.add(new OrderKey(index,null,group.groupEnd,true,nulls,null,null,false,""));
        }
        return Collections.unmodifiableList(result);
    }

    private static int projectedExpression(List<QueryContract.Column> columns,TypedValue repeated,int at) throws SqlProblem {
        if (!repeated.safeToRepeat() || repeated.type()==null) return -1;
        for (int i=0;i<columns.size();i++) {
            if ((i&255)==0) SqlSyntax.checkpoint(at);
            TypedValue value=columns.get(i).value;
            if (value.safeToRepeat() && TypedValue.sameResult(value,repeated)) return i+1;
        }
        return -1;
    }

    private static void requireOrderDomain(QueryContract.Column value,SqlCursor cursor) throws SqlProblem {
        if (value.binaryOrder) return;
        SqlType type=value.type();
        if (type==null || !type.knownNumericDomain(cursor.syntax.dialect) &&
                !value.provenCivilInput() && !value.provenCastResult())
            throw cursor.problem("ORDER_TYPE_CONTRACT_REQUIRED");
    }
    private static Scalar orderedField(OrderByElement item,ExpressionReader reader) throws SqlProblem {
        return reader.orderedColumn((net.sf.jsqlparser.schema.Column)item.getExpression(),"ORDER_KEY_EXPRESSION_REQUIRED");
    }
    static OrderKey aggregateInput(OrderByElement item,ExpressionReader reader,Scalar input) throws SqlProblem {
        if (item==null || !(item.getExpression() instanceof net.sf.jsqlparser.expression.CollateExpression))
            throw reader.cursor.problem("STRING_AGGREGATE_ORDER_REQUIRED");
        TypedValue key=reader.resultValue(item.getExpression());
        if (!(key instanceof TextValue) || !input.sameValue(((TextValue)key).binaryOrderColumn()))
            throw reader.cursor.problem("STRING_AGGREGATE_ORDER_REQUIRED");
        // NULL measure rows do not participate in this aggregate.
        return direction(item,reader.cursor,-1,input,reader.cursor.previousEnd(),false,TypedValue.Nullability.NOT_NULL,false,"");
    }

    // Keep alternating AND/OR groups intact. Flatten only identical operators,
    // so a nullable fallback nested in strict arithmetic retains its grouping.
    private static final class RankInputs {
        final Scalar field;
        final boolean all;
        final Set<RankInputs> terms;
        private final int hash;

        RankInputs(Scalar field) {
            this.field=field;
            all=false;
            terms=Collections.emptySet();
            hash=field.hashCode();
        }

        private RankInputs(boolean all,Set<RankInputs> terms) {
            field=null;
            this.all=all;
            this.terms=terms;
            hash=31*terms.hashCode()+(all?1:0);
        }

        static RankInputs group(boolean all,Set<RankInputs> terms) {
            if (terms.isEmpty()) return null;
            return terms.size()==1?terms.iterator().next():new RankInputs(all,terms);
        }

        boolean appendTo(Set<RankInputs> siblings,boolean conjunction,boolean rejectDuplicates) {
            if (field!=null || all!=conjunction) return siblings.add(this) || !rejectDuplicates;
            for (RankInputs child:terms) if (!siblings.add(child) && rejectDuplicates) return false;
            return true;
        }

        @Override public int hashCode() { return hash; }
        @Override public boolean equals(Object other) {
            if (!(other instanceof RankInputs)) return false;
            RankInputs that=(RankInputs)other;
            return hash==that.hash && all==that.all && Objects.equals(field,that.field) && terms.equals(that.terms);
        }

        boolean matches(RankInputs other) { return equals(other); }

        String render(ExpressionReader expressions,Dialect target,String style) {
            if (field!=null) {
                if (field.relation<0 || field.relation>=expressions.relations.bindings.size()) return null;
                String owner=expressions.relations.bindings.get(field.relation).mappedLocalName;
                if (owner==null || owner.isEmpty()) return null;
                return SchemaCatalog.quoteIdentifier(owner,target)+"."+SchemaCatalog.quoteIdentifier(field.field.name,target)+
                        Token.styleKeywords(style," IS NULL");
            }
            StringJoiner text=new StringJoiner(Token.styleKeywords(style,all?" AND ":" OR "));
            for (RankInputs term:terms) {
                String part=term.render(expressions,target,style);
                if (part==null) return null;
                text.add(term.field==null?"("+part+")":part);
            }
            return text.toString();
        }
    }

    private static RankInputs readRank(Expression expression,ExpressionReader reader,int depth) throws SqlProblem {
        SqlCursor cursor=reader.cursor;
        if (depth>32) throw cursor.problem("PARSE_DEPTH_LIMIT");
        SqlSyntax.GroupedOperand group=cursor.syntax.groupedOperand(expression,cursor.position());
        for (int i=0;i<group.depth;i++) cursor.expect("(");
        Expression condition=group.value;
        RankInputs result;
        if (condition instanceof AndExpression || condition instanceof OrExpression) {
            boolean all=condition instanceof AndExpression;
            Deque<Expression> terms=new ArrayDeque<>();
            while (all?condition instanceof AndExpression:condition instanceof OrExpression) {
                BinaryExpression op=(BinaryExpression)condition;
                if (op.getRightExpression()==null || op.getLeftExpression()==null || terms.size()>=cursor.syntax.active.size())
                    throw cursor.problem("ORDER_NULL_RANK_MISMATCH");
                terms.push(op.getRightExpression());
                condition=op.getLeftExpression();
            }
            Set<RankInputs> tested=new LinkedHashSet<>();
            do {
                if (!tested.isEmpty()) cursor.expect(all?"AND":"OR");
                if (!readRank(condition,reader,depth+1).appendTo(tested,all,true))
                    throw cursor.problem("ORDER_NULL_RANK_MISMATCH");
                condition=terms.poll();
            } while (condition!=null);
            result=RankInputs.group(all,tested);
        } else {
            if (!(condition instanceof IsNullExpression)) throw cursor.problem("ORDER_KEY_EXPRESSION_REQUIRED");
            IsNullExpression test=(IsNullExpression)condition;
            if (test.isNot() || !(test.getLeftExpression() instanceof Column) ||
                    ((Column)test.getLeftExpression()).getTable()==null)
                throw cursor.problem("ORDER_KEY_EXPRESSION_REQUIRED");
            result=new RankInputs(reader.orderedColumn((Column)test.getLeftExpression(),"ORDER_KEY_EXPRESSION_REQUIRED"));
            cursor.expect("IS"); cursor.expect("NULL");
        }
        for (int i=0;i<group.depth;i++) cursor.expect(")");
        return result;
    }

    private static final class Rank {
        final RankInputs tested;
        final Nulls nulls;
        final OrderByElement item;
        Rank(RankInputs tested,Nulls nulls,OrderByElement item) {
            this.tested=tested; this.nulls=nulls; this.item=item;
        }
    }

    private static Rank rank(OrderByElement item,Iterator<OrderByElement> entries,ExpressionReader expressions,
                             boolean allowRank,SqlCursor cursor) throws SqlProblem {
        if (!(item.getExpression() instanceof CaseExpression)) return null;
        if (!allowRank || expressions==null || !entries.hasNext() || item.isAscDescPresent() || item.getNullOrdering()!=null)
            throw cursor.problem("ORDER_KEY_EXPRESSION_REQUIRED");
        CaseExpression choice=(CaseExpression)item.getExpression();
        if (choice.getSwitchExpression()!=null || choice.getWhenClauses()==null || choice.getWhenClauses().size()!=1)
            throw cursor.problem("ORDER_KEY_EXPRESSION_REQUIRED");
        WhenClause branch=cursor.branch(choice,0);
        cursor.expect("CASE"); cursor.expect("WHEN");
        RankInputs tested=readRank(branch.getWhenExpression(),expressions,0);
        cursor.expect("THEN");
        Nulls ranked=cursor.at("0")?Nulls.FIRST:Nulls.LAST;
        if (!(branch.getThenExpression() instanceof LongValue) || !(choice.getElseExpression() instanceof LongValue) ||
                !Integer.toString(ranked==Nulls.FIRST?0:1).equals(((LongValue)branch.getThenExpression()).getStringValue()) ||
                !Integer.toString(ranked==Nulls.FIRST?1:0).equals(((LongValue)choice.getElseExpression()).getStringValue()))
            throw cursor.problem("ORDER_NULL_RANK_MISMATCH");
        cursor.expect(ranked==Nulls.FIRST?"0":"1"); cursor.expect("ELSE");
        cursor.expect(ranked==Nulls.FIRST?"1":"0"); cursor.expect("END"); cursor.expect(",");
        OrderByElement next=entries.next();
        Expression body=cursor.syntax.ungroup(next.getExpression(),cursor.position());
        if (!(next.getExpression() instanceof Column) && !(next.getExpression() instanceof LongValue) &&
                !(body instanceof net.sf.jsqlparser.expression.CastExpression) && !(body instanceof Function)
                || next.getNullOrdering()!=null)
            throw cursor.problem("ORDER_NULL_RANK_MISMATCH");
        return new Rank(tested,ranked,next);
    }

    // Collapse a physical NULL discriminator and its matching column into one
    // semantic key. Peer groups and uniqueness proofs use only that key.
    static OrderKey analytic(Iterator<OrderByElement> entries,ExpressionReader reader,Dialect target) throws SqlProblem {
        return analytic(entries.next(),entries,reader,target);
    }

    static OrderKey analytic(OrderByElement item,Iterator<OrderByElement> entries,ExpressionReader reader,
                             Dialect target) throws SqlProblem {
        SqlCursor cursor=reader.cursor;
        int start=cursor.position();
        Rank prefix=rank(item,entries,reader,true,cursor);
        int fieldStart=cursor.position();
        OrderKey key=window(prefix==null?item:prefix.item,reader);
        if (prefix!=null) {
            if (!Objects.equals(key.expression,prefix.tested.field)) throw new SqlProblem("ORDER_NULL_RANK_MISMATCH",start);
            return new OrderKey(key,new Span(start,fieldStart),null,
                    key.nulls==Nulls.IRRELEVANT?Nulls.IRRELEVANT:prefix.nulls);
        }
        if (!key.matchesDefault(target) && !explicitNulls(target)) {
            String field=rankReference(reader,key.expression,target,key.keywordStyle);
            if (field!=null) return new OrderKey(key,new Span(start,start),field,key.nulls);
        }
        return key;
    }

    static OrderKey window(OrderByElement item,ExpressionReader reader) throws SqlProblem {
        SqlCursor cursor=reader.cursor;
        if (item==null || !(item.getExpression() instanceof net.sf.jsqlparser.schema.Column))
            throw cursor.problem("WINDOW_ORDER_KEY_REQUIRED");
        Scalar expression=orderedField(item,reader);
        return direction(item,cursor,-1,expression,cursor.previousEnd(),false,expression.nullability(),true,"");
    }
    private static OrderKey direction(OrderByElement item,SqlCursor cursor,int column,Scalar expression,int anchor,
                                      boolean constant,TypedValue.Nullability nullable,boolean analytic,String style) throws SqlProblem {
        Dialect db=cursor.syntax.dialect;
        boolean asc=!item.isAscDescPresent() || item.isAsc();
        if (item.isAscDescPresent()) {
            Span direction=cursor.expect(asc?"ASC":"DESC").span;
            anchor=direction.end;
            style=direction.in(cursor.syntax.sql);
        }
        Nulls nulls=defaultPlacement(cursor.syntax.profile,asc,analytic);
        Span keyword=null,placement=null;
        if (item.getNullOrdering()!=null) {
            if (!explicitNulls(db)) throw cursor.problem("ORDER_NULL_SYNTAX_UNAVAILABLE");
            keyword=cursor.expect("NULLS").span;
            style=keyword.in(cursor.syntax.sql);
            nulls=item.getNullOrdering()==OrderByElement.NullOrdering.NULLS_FIRST?Nulls.FIRST:Nulls.LAST;
            placement=cursor.expect(nulls.name()).span;
        }
        if (constant || nullable==TypedValue.Nullability.NOT_NULL || nullable==TypedValue.Nullability.NULL_ONLY) nulls=Nulls.IRRELEVANT;
        else if (nulls==Nulls.UNCONFIRMED)
            throw new SqlProblem("WINDOW_NULL_ORDER_PROFILE_REQUIRED",anchor);
        return new OrderKey(column,expression,anchor,asc,nulls,keyword,placement,analytic,style);
    }
    // A strict expression is NULL exactly when at least one nullable
    // operand is NULL. Do not use these dependencies as uniqueness proof.
    private static RankInputs rankInputs(TypedValue value,Dialect db) {
        return rankInputs(value,db,0,new int[]{4096});
    }

    private static RankInputs rankInputs(TypedValue value,Dialect db,int depth,int[] budget) {
        if (value==null || depth>32 || --budget[0]<0) return null;
        if (value instanceof Scalar) {
            Scalar source=rankColumn((Scalar)value,db);
            return source==null?null:new RankInputs(source);
        }
        if (!value.safeToRepeat() || value.nullability()==TypedValue.Nullability.NULL_ONLY) return null;
        Deque<TypedValue> inputs=new ArrayDeque<>();
        boolean fallback=false;
        if (value instanceof ArithmeticValue) {
            ((ArithmeticValue)value).nullableInputs(inputs);
        } else if (value instanceof NumericDivision) {
            NumericDivision division=(NumericDivision)value;
            inputs.add(division.dividend);
            inputs.add(division.divisor);
        } else if (value instanceof NullFallback) {
            if (value.type()==null || !value.type().knownNumericDomain(db)) return null;
            fallback=true;
            inputs.addAll(((NullFallback)value).reachable);
        } else if (value instanceof NumericExtreme) {
            NumericExtreme extreme=(NumericExtreme)value;
            fallback=extreme.ignoreNulls;
            inputs.addAll(extreme.arguments);
        } else {
            TypedValue input=value.nullPreservingInput();
            if (input==null || input==value) return null;
            inputs.add(input);
        }
        Set<RankInputs> terms=new LinkedHashSet<>();
        for (TypedValue input:inputs) {
            if (input.nullability()==TypedValue.Nullability.NULL_ONLY) {
                if (!fallback) return null;
            } else if (input.nullability()==TypedValue.Nullability.NOT_NULL) {
                if (fallback) return null;
            } else {
                RankInputs child=rankInputs(input,db,depth+1,budget);
                if (child==null) return null;
                child.appendTo(terms,fallback,false);
            }
        }
        return RankInputs.group(fallback,terms);
    }

    private static Scalar rankColumn(Scalar field,Dialect db) {
        if (field.origin!=Scalar.Origin.COLUMN || field.field==null || field.scopeDepth!=0 ||
                field.relation<0 || field.type==null || field.inputType==null) return null;
        if (field.type==field.inputType) return field.directKey()?field:null;
        if (field.inputType!=field.field.type || !field.type.coversExact(field.inputType,db)) return null;
        return Scalar.column(field.relation,field.field,0);
    }

    private static String rankReference(ExpressionReader expressions,TypedValue value,Dialect target,String style) {
        RankInputs inputs=rankInputs(value,expressions.cursor.syntax.profile.dialect);
        return inputs==null?null:inputs.render(expressions,target,style);
    }

    private static String qualifiedName(ExpressionReader expressions,int start,int end,Dialect target) throws SqlProblem {
        SqlCursor cursor=expressions.cursor;
        int first=cursor.indexAt(start);
        List<Token> tokens=cursor.syntax.active;
        StringBuilder result=new StringBuilder();
        for (int i=first;i<tokens.size() && i<=first+4;i+=2) {
            if (i>first) {
                if (!cursor.syntax.is(tokens.get(i-1),".")) return null;
                result.append('.');
            }
            Span span=tokens.get(i).span;
            String part=expressions.names.get(span);
            if (part==null || span.end>end) return null;
            result.append(SchemaCatalog.identifierSpelling(span.in(cursor.syntax.sql),part,target,null,
                    i==first?IdentifierRules.Position.NAME:IdentifierRules.Position.AFTER_DOT));
            if (span.end==end) return i==first?null:result.toString();
        }
        return null;
    }

    String rankExpression() {
        // rankField may contain case-sensitive delimited identifiers.
        return rankField==null?null:Token.styleKeywords(keywordStyle,"CASE WHEN ")+rankField+
                Token.styleKeywords(keywordStyle," THEN "+(nulls==Nulls.FIRST?"0 ELSE 1":"1 ELSE 0")+" END, ");
    }

    String placementText() {
        return Token.styleKeywords(keywordStyle," NULLS "+nulls.name());
    }

    boolean sameOrder(OrderKey other) {
        // Hidden sort keys have no projected column to verify their typed
        // domain, range, nullability or binary collation on their behalf.
        return other!=null && analytic==other.analytic && column==other.column &&
                ascending==other.ascending && nulls==other.nulls && TypedValue.sameOptional(expression,other.expression);
    }
    boolean matchesDefault(Dialect target) {
        return nulls==Nulls.IRRELEVANT || !(analytic && target==Dialect.TIBERO) && nulls==defaultNulls(target,ascending);
    }
    void lower(String sql,Dialect target,List<TextEdit> edits) throws SqlProblem {
        if (rank!=null) {
            if (rankField==null) return;
            edits.add(new TextEdit(rank,"",rankExpression(),Rule.NULL_ORDER.id));
            if (keyword!=null) {
                edits.add(new TextEdit(keyword,keyword.in(sql),"",Rule.NULL_ORDER.id));
                edits.add(new TextEdit(placement,placement.in(sql),"",Rule.NULL_ORDER.id));
            }
            return;
        }
        boolean matches=matchesDefault(target);
        if (keyword!=null && explicitNulls(target)) return;
        if (!matches && !explicitNulls(target)) throw new SqlProblem("ORDER_NULL_REWRITE_REQUIRED",anchor);
        if (!matches) edits.add(new TextEdit(new Span(anchor,anchor),"",placementText(),Rule.NULL_ORDER.id));
        else if (keyword!=null) {
            edits.add(new TextEdit(keyword,keyword.in(sql),"",Rule.NULL_ORDER.id));
            edits.add(new TextEdit(placement,placement.in(sql),"",Rule.NULL_ORDER.id));
        }
    }
}
