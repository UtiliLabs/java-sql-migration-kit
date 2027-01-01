package io.utililabs.jsm.sql;

import io.utililabs.jsm.source.Span;
import io.utililabs.jsm.source.TextEdit;
import java.util.*;
import net.sf.jsqlparser.expression.Function;
import net.sf.jsqlparser.expression.Parenthesis;
import net.sf.jsqlparser.expression.operators.relational.ExpressionList;
import net.sf.jsqlparser.expression.operators.relational.ParenthesedExpressionList;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.statement.select.GroupByElement;
import net.sf.jsqlparser.statement.select.PlainSelect;

/** The GROUP BY row domain and the HAVING filter are independent of the input WHERE filter. */
final class GroupingContract {
    /** A subtotal bit depends on key membership, never on the stored value of the key. */
    static final class Indicator implements TypedValue {
        final List<Scalar> arguments;
        private final SqlType output;
        Indicator(List<Scalar> arguments,SqlType output,int at) throws SqlProblem {
            this.arguments=Collections.unmodifiableList(new ArrayList<>(arguments));
            this.output=output;
            if (!numericRange().fits(output)) throw new SqlProblem("GROUPING_RESULT_DOMAIN_REQUIRED",at);
        }
        static String spelling(DialectProfile profile,int count,int at) throws SqlProblem {
            switch (profile.dialect) {
                case ORACLE: case SQLSERVER: return count==1?"GROUPING":"GROUPING_ID";
                case POSTGRESQL: case MYSQL: if (DialectGrammar.Production.GROUPING_INDICATOR.accepts(profile)) return "GROUPING";
                    break;
                default: break;
            }
            throw new SqlProblem("GROUPING_FUNCTION_PROFILE_REQUIRED",at);
        }
        java.math.BigDecimal mask(Set<Scalar> omitted) {
            int bits=0;
            for (Scalar argument:arguments) bits=(bits<<1) | (omitted.contains(argument)?1:0);
            return java.math.BigDecimal.valueOf(bits);
        }
        @Override public SqlType type() { return output; }
        @Override public Nullability nullability() { return Nullability.NOT_NULL; }
        @Override public NumericRange numericRange() {
            return new NumericRange(java.math.BigDecimal.ZERO,java.math.BigDecimal.valueOf((1L<<arguments.size())-1),0);
        }
        @Override public boolean sameValue(TypedValue value) {
            if (!(value instanceof Indicator)) return false;
            Indicator other=(Indicator)value;
            return arguments.equals(other.arguments) && output.sameDomain(other.output);
        }
    }
    final List<Scalar> keys;
    final List<List<Scalar>> sets;
    final Condition having;
    final List<Condition.Truth> setFilters;
    final boolean aggregated;
    final boolean extended;
    final Span rollupStart,rollupEnd;
    final List<Span> nestedDelimiters;
    final boolean suffixRollup;
    private final boolean ordered;
    final boolean implicitOrder;
    private final boolean observableOrder;
    final Span orderSuppression;
    final int groupEnd;
    final String groupStyle;
    private GroupingContract(List<Scalar> keys,List<List<Scalar>> sets,Condition having,boolean aggregated,
                             boolean extended,Span rollupStart,Span rollupEnd,boolean suffixRollup,boolean ordered,
                             boolean implicitOrder,Span orderSuppression,int groupEnd,boolean observableOrder,String groupStyle,
                             List<Span> nestedDelimiters) {
        this.nestedDelimiters=Collections.unmodifiableList(nestedDelimiters);
        this.groupStyle=groupStyle;
        this.observableOrder=observableOrder;
        this.implicitOrder=implicitOrder && observableOrder;
        this.orderSuppression=orderSuppression;
        this.groupEnd=groupEnd;
        this.keys=Collections.unmodifiableList(keys); this.sets=Collections.unmodifiableList(sets);
        this.having=having; this.aggregated=aggregated; this.extended=extended;
        this.setFilters=RowBounds.havingFilters(this);
        this.rollupStart=rollupStart; this.rollupEnd=rollupEnd; this.suffixRollup=suffixRollup; this.ordered=ordered;
    }
    // Among surviving groups, a key with one possible bucket (including NULL)
    // cannot distinguish groups and need not be projected, sorted or partitioned.
    Set<Scalar> varyingKeys(Domains domains) {
        Set<Scalar> varying=domains.canonical(keys);
        if (!extended) varying.removeIf(key->Long.valueOf(1).equals(domains.widths.get(key)));
        return varying;
    }

    // Within each set the projected grouping keys must identify a bucket.
    // Across sets, each projected GROUPING bit distinguishes membership even
    // when the stored value and the subtotal placeholder are both SQL NULL.
    BitSet projectedKey(List<QueryContract.Column> columns,Domains domains) {
        Set<Scalar> remaining=varyingKeys(domains);
        Set<Scalar> bits=new HashSet<>();
        BitSet positions=new BitSet();
        for (int i=0;i<columns.size();i++) {
            if ((i&255)==0) SqlEngine.checkAnalysisCancellation();
            TypedValue value=columns.get(i).value;
            if (value instanceof Scalar && remaining.remove(domains.representative((Scalar)value)))
                positions.set(i+1);
            if (sets.size()>1 && value instanceof Indicator && bits.addAll(((Indicator)value).arguments))
                positions.set(i+1);
        }
        if (sets.size()==1) return remaining.isEmpty()?positions:null;
        Set<Set<Scalar>> seen=new HashSet<>();
        for (int i=0;i<sets.size();i++) {
            if ((i&255)==0) SqlEngine.checkAnalysisCancellation();
            Condition.Truth accepted=setFilters.get(i);
            if (accepted==Condition.Truth.FALSE || accepted==Condition.Truth.SQL_UNKNOWN) continue;
            Set<Scalar> signature=new HashSet<>();
            for (Scalar key:sets.get(i)) {
                Scalar canonical=domains.representative(key);
                if (remaining.contains(canonical) && !Long.valueOf(1).equals(domains.widths.get(canonical))) return null;
                if (bits.contains(key)) signature.add(key);
            }
            if (!seen.add(signature)) return null;
        }
        return positions;
    }

    static final class Domains {
        private final Map<Scalar,Scalar> representatives;
        final Map<Scalar,Long> widths;
        final Map<Scalar,QueryContract.Column> outputs;
        static final Domains EMPTY=new Domains(Collections.emptyMap(),Collections.emptyMap(),Collections.emptyMap());
        private Domains(Map<Scalar,Scalar> representatives,Map<Scalar,Long> widths,Map<Scalar,QueryContract.Column> outputs) {
            this.outputs=Collections.unmodifiableMap(outputs);
            this.representatives=Collections.unmodifiableMap(representatives);
            this.widths=Collections.unmodifiableMap(widths);
        }
        Scalar representative(Scalar key) { return representatives.getOrDefault(key,key); }
        Set<Scalar> canonical(Collection<Scalar> keys) {
            Set<Scalar> set=new LinkedHashSet<>();
            for (Scalar key:keys) set.add(representative(key));
            return set;
        }
    }

    Domains domains(Condition predicate,QueryContract graph,Dialect db) {
        if (keys.isEmpty()) return Domains.EMPTY;
        List<QueryContract.Column> columns=new ArrayList<>(keys.size());
        for (Scalar key:keys) columns.add(new QueryContract.Column(key,"",null));
        // A subtotal may omit one side of an equality and introduce NULL.
        Map<Scalar,Scalar> representatives=new HashMap<>();
        // Ordinary group keys retain the same value on each input and its
        // emitted group. HAVING cannot constrain an aggregate's input members.
        if (!extended && having!=null)
            predicate=predicate==null?having:Condition.logical(Condition.Op.AND,predicate,having);
        if (predicate!=null) columns=predicate.filteredOutputs(columns,graph,db,extended?null:representatives);
        Map<Scalar,QueryContract.Column> outputs=new HashMap<>();
        Map<Scalar,Long> widths=new HashMap<>();
        for (QueryContract.Column column:columns) {
            long count=column.distinctValues();
            Scalar key=(Scalar)column.value;
            if (!extended && predicate!=null) outputs.put(key,column);
            if (count>0) widths.merge(representatives.getOrDefault(key,key),count,Math::min);
        }
        return new Domains(representatives,widths,outputs);
    }

    static GroupingContract read(PlainSelect select,ExpressionReader expressions,Set<String> aliases,
                                 QueryReader.Use use) throws SqlProblem {
        SqlCursor cursor=expressions.cursor;
        GroupByElement ast=select.getGroupBy();
        List<Scalar> keys=new ArrayList<>();
        List<List<Scalar>> sets=new ArrayList<>();
        Span rollupStart=null,rollupEnd=null;
        List<Span> nestedDelimiters=new ArrayList<>();
        boolean extended=false;
        String groupStyle="";
        expressions.clauseAliases=aliases;
        if (ast!=null) {
            groupStyle=cursor.expect("GROUP").span.in(cursor.syntax.sql);
            cursor.expect("BY");
            int start=cursor.position();
            List<?> ordinary=ast.getGroupByExpressionList();
            if (ordinary!=null) {
                if (ordinary.size()>32) throw cursor.problem("GROUPING_DIMENSION_LIMIT");
                ordinary=SqlSyntax.astSnapshot(ordinary,Object.class,start);
            }
            List<?> groupingSets=ast.getGroupingSets();
            if (ast.isMysqlWithRollup() && !cursor.syntax.dialect.has(Dialect.Feature.ROLLUP_SUFFIX))
                throw cursor.problem("GROUPING_SET_CONTRACT_REQUIRED");
            if (groupingSets!=null && !groupingSets.isEmpty()) {
                if (groupingSets.size()>256 || ordinary!=null && !ordinary.isEmpty())
                    throw cursor.problem("GROUPING_SET_CONTRACT_REQUIRED");
                cursor.syntax.observe(SqlPlan.Feature.STANDARD_GROUPING);
                SqlPlan.Feature.STANDARD_GROUPING.require(cursor.syntax.profile,start);
                extended=true;
                cursor.expect("GROUPING"); cursor.expect("SETS"); cursor.expect("(");
                Set<Scalar> dimensions=new LinkedHashSet<>();
                int firstStart=start,firstEnd=start;
                groupingSets=SqlSyntax.astSnapshot(groupingSets,Object.class,start);
                for (Object set:groupingSets) {
                    if (!(set instanceof ExpressionList<?>)) throw cursor.problem("GROUPING_SET_CONTRACT_REQUIRED");
                    ExpressionList<?> item=(ExpressionList<?>)set;
                    if (!sets.isEmpty()) cursor.expect(",");
                    boolean wrapped=item instanceof ParenthesedExpressionList;
                    if (wrapped) cursor.expect("(");
                    if (sets.isEmpty()) firstStart=cursor.position();
                    Object single=item.size()==1?SqlSyntax.astAt(item,0,Object.class,cursor.position()):null;
                    if (single instanceof Function) {
                        dimensions.addAll(readOperator((Function)single,expressions,sets,null));
                    } else {
                        List<Scalar> members=readKeys(item,expressions);
                        dimensions.addAll(members);
                        sets.add(members);
                    }
                    if (dimensions.size()>32 || sets.size()>256) throw cursor.problem("GROUPING_DIMENSION_LIMIT");
                    if (firstEnd==start) firstEnd=cursor.previousEnd();
                    if (wrapped) cursor.expect(")");
                }
                cursor.expect(")");
                keys.addAll(dimensions);
                if (isRollup(keys,sets) && groupingSets.size()==sets.size()) {
                    rollupStart=new Span(start,firstStart);
                    rollupEnd=new Span(firstEnd,cursor.previousEnd());
                    expressions.consumeRollupReferences(rollupEnd);
                }
            } else if (ordinary!=null && ordinary.stream().anyMatch(Function.class::isInstance)) {
                cursor.syntax.observe(SqlPlan.Feature.STANDARD_GROUPING);
                SqlPlan.Feature.STANDARD_GROUPING.require(cursor.syntax.profile,start);
                if (ast.isMysqlWithRollup()) throw cursor.problem("GROUPING_DIMENSION_LIMIT");
                extended=true;
                sets.add(Collections.emptyList());
                int factor=0;
                for (Object element:ordinary) {
                    if (factor++>0) cursor.expect(",");
                    List<List<Scalar>> alternatives=new ArrayList<>();
                    List<Scalar> dimensions;
                    if (element instanceof Function && cursor.at("GROUPING")) {
                        dimensions=readFactor((Function)element,expressions,alternatives,nestedDelimiters,0);
                    } else if (element instanceof Function) {
                        Function call=(Function)element;
                        boolean rollup=cursor.at("ROLLUP");
                        Span[] delimiters=new Span[2];
                        dimensions=readOperator(call,expressions,alternatives,delimiters);
                        if (rollup && ordinary.size()==1 && isRollup(dimensions,alternatives)) {
                            rollupStart=new Span(start,delimiters[0].end);
                            rollupEnd=delimiters[1];
                        }
                    } else {
                        dimensions=readKeys(Collections.singletonList(element),expressions);
                        alternatives.add(dimensions);
                    }
                    if ((long)sets.size()*alternatives.size()>256 || keys.size()+dimensions.size()>32)
                        throw cursor.problem("GROUPING_DIMENSION_LIMIT");
                    for (Scalar dimension:dimensions) if (!keys.contains(dimension)) keys.add(dimension);
                    // Different paths to the same set still emit different subtotal rows.
                    List<List<Scalar>> product=new ArrayList<>();
                    for (List<Scalar> prefix:sets) for (List<Scalar> part:alternatives) {
                        Set<Scalar> combination=new LinkedHashSet<>(prefix);
                        combination.addAll(part);
                        product.add(new ArrayList<>(combination));
                    }
                    sets=product;
                }
            } else {
                keys=readKeys(ordinary,expressions);
                if (keys.isEmpty()) throw cursor.problem("GROUP_KEY_EXPRESSION_REQUIRED");
                if (ast.isMysqlWithRollup()) {
                    extended=true;
                    rollupStart=new Span(start,start);
                    int end=cursor.previousEnd();
                    cursor.expect("WITH");
                    rollupEnd=new Span(end,cursor.expect("ROLLUP").span.end);
                    expand(keys,sets,true,cursor);
                } else sets.add(keys);
            }
        }
        Condition having=null;
        if (select.getHaving()!=null) {
            int at=cursor.expect("HAVING").span.start;
            expressions.finishEvaluations(QueryContract.Node.Site.GROUPS,0,at);
            expressions.aggregateContext=true;
            having=expressions.predicate(select.getHaving());
            expressions.finishEvaluations(QueryContract.Node.Site.HAVING,0,at);
            expressions.aggregateContext=false;
        }
        for (Map.Entry<Span,Indicator> indicator:expressions.indicators.entrySet())
            if (!extended || !keys.containsAll(indicator.getValue().arguments))
                throw new SqlProblem("GROUPING_KEY_REQUIRED",indicator.getKey().start);
        boolean aggregated=!expressions.aggregates.isEmpty() || !expressions.stringAggregates.isEmpty();
        if (having!=null && ast==null && !aggregated) throw cursor.problem("HAVING_GROUP_CONTEXT_REQUIRED");
        if (ast==null && !aggregated) return null;
        if (expressions.nestedQuery || !new HashSet<>(keys).containsAll(expressions.groupReferences))
            throw cursor.problem("GROUP_SCOPE_CONTRACT_REQUIRED");
        boolean ordered=select.getOrderByElements()!=null && !select.getOrderByElements().isEmpty();
        if (ast!=null && ast.isMysqlWithRollup() && ordered) {
            cursor.syntax.observe(SqlPlan.Feature.ORDERED_SUFFIX_ROLLUP);
            SqlPlan.Feature.ORDERED_SUFFIX_ROLLUP.require(cursor.syntax.profile,cursor.position());
        }
        if (sets.isEmpty()) sets.add(Collections.emptyList());
        int end=cursor.previousEnd();
        DialectProfile profile=cursor.syntax.profile;
        boolean grouped=!keys.isEmpty();
        Span suppression=null;
        if (grouped && profile.supportsOrderSuppression() && ordered && !extended &&
                select.getOrderByElements().size()==1) {
            net.sf.jsqlparser.statement.select.OrderByElement item=OrderKey.entries(select.getOrderByElements(),cursor).next();
            if (item!=null && item.getExpression() instanceof net.sf.jsqlparser.expression.NullValue &&
                    !item.isAscDescPresent() && item.getNullOrdering()==null) {
                int start=cursor.expect("ORDER").span.start;
                cursor.expect("BY");
                int last=cursor.expect("NULL").span.end;
                // Own a single separating space only. Comments and line breaks
                // preceding ORDER belong to the unchanged statement.
                if (start==end+1 && cursor.syntax.sql.charAt(end)==' ') start=end;
                suppression=new Span(start,last);
            }
        }
        // A set operand or a derived relation has no independent presentation
        // order. An ORDER clause inserted there can bind to the entire set.
        boolean observable=use==QueryReader.Use.STATEMENT || select.getLimit()!=null || select.getOffset()!=null ||
                select.getFetch()!=null || select.getTop()!=null;
        if (observable && grouped && !ordered && profile.groupOrder()==DialectProfile.GroupOrder.CONDITIONAL)
            throw new SqlProblem("GROUPING_ORDER_PROFILE_REQUIRED",end);
        return new GroupingContract(keys,sets,having,aggregated,extended,rollupStart,rollupEnd,
                ast!=null && ast.isMysqlWithRollup(),ordered,grouped && !ordered &&
                profile.groupOrder()==DialectProfile.GroupOrder.ASCENDING_KEYS,suppression,end,observable,groupStyle,nestedDelimiters);
    }

    private static List<Scalar> readKeys(List<?> items,ExpressionReader reader) throws SqlProblem {
        if (items==null || items.size()>32) throw reader.cursor.problem("GROUP_KEY_EXPRESSION_REQUIRED");
        List<Scalar> keys=new ArrayList<>();
        for (Object key:items) {
            if (!(key instanceof Column)) throw reader.cursor.problem("GROUP_KEY_EXPRESSION_REQUIRED");
            if (!keys.isEmpty()) reader.cursor.expect(",");
            keys.add(reader.orderedColumn((Column)key,"GROUP_KEY_EXPRESSION_REQUIRED"));
        }
        return keys;
    }

    private static boolean isRollup(List<Scalar> keys,List<List<Scalar>> sets) {
        if (keys.isEmpty() || keys.size()>8 || sets.size()!=keys.size()+1) return false;
        for (int i=0;i<sets.size();i++)
            if (!sets.get(i).equals(keys.subList(0,keys.size()-i))) return false;
        return true;
    }

    private static List<Scalar> readFactor(Function call,ExpressionReader reader,List<List<Scalar>> alternatives,
                                           List<Span> delimiters,int depth)
            throws SqlProblem {
        SqlCursor cursor=reader.cursor;
        List<?> args=call.getParameters();
        if (!FunctionContracts.simple(call,"JSMGSETS") || args==null || args.isEmpty() || args.size()>256)
            throw cursor.problem("GROUPING_SET_CONTRACT_REQUIRED");
        if (depth>8) throw cursor.problem("GROUPING_DIMENSION_LIMIT");
        if (depth>0 && cursor.syntax.dialect!=Dialect.POSTGRESQL)
            throw cursor.problem("GROUPING_SET_CONTRACT_REQUIRED");
        for (String token:Arrays.asList("GROUPING","SETS","(")) {
            Span span=cursor.expect(token).span;
            if (depth>0) delimiters.add(span);
        }
        Set<Scalar> keys=new LinkedHashSet<>();
        for (Object arg:SqlSyntax.astSnapshot(args,Object.class,cursor.position())) {
            if (!alternatives.isEmpty()) cursor.expect(",");
            if (arg instanceof Function && cursor.at("GROUPING")) {
                List<List<Scalar>> child=new ArrayList<>();
                keys.addAll(readFactor((Function)arg,reader,child,delimiters,depth+1));
                alternatives.addAll(child);
            } else if (arg instanceof Function) {
                keys.addAll(readOperator((Function)arg,reader,alternatives,null));
            } else {
                boolean tuple=arg instanceof ParenthesedExpressionList<?>;
                boolean singleton=arg instanceof Parenthesis;
                boolean wrapped=tuple || singleton || cursor.at("(");
                if (wrapped) cursor.expect("(");
                List<Scalar> members;
                if (wrapped && cursor.at(")")) {
                    if (!(arg instanceof Column) || !"X".equals(((Column)arg).getColumnName()))
                        throw cursor.problem("GROUPING_SET_CONTRACT_REQUIRED");
                    members=Collections.emptyList();
                } else {
                    Object key=singleton?((Parenthesis)arg).getExpression():arg;
                    members=readKeys(tuple?(List<?>)arg:Collections.singletonList(key),reader);
                    if (wrapped && !tuple && !singleton) throw cursor.problem("GROUPING_SET_CONTRACT_REQUIRED");
                }
                if (wrapped) cursor.expect(")");
                alternatives.add(members);
                keys.addAll(members);
            }
            if (keys.size()>32 || alternatives.size()>256) throw cursor.problem("GROUPING_DIMENSION_LIMIT");
        }
        Span close=cursor.expect(")").span;
        if (depth>0) delimiters.add(close);
        return new ArrayList<>(keys);
    }

    private static List<Scalar> readOperator(Function call,ExpressionReader reader,List<List<Scalar>> sets,
                                             Span[] delimiters) throws SqlProblem {
        SqlCursor cursor=reader.cursor;
        boolean rollup=cursor.at("ROLLUP");
        String operator=rollup?"ROLLUP":"CUBE";
        List<?> args=call.getParameters();
        if (!FunctionContracts.simple(call,operator) || args==null || args.isEmpty())
            throw cursor.problem("GROUP_KEY_EXPRESSION_REQUIRED");
        // A lone composite is the parameter list itself in JSqlParser 4.9.
        // Preserve its tuple boundary just as for a tuple among siblings.
        if (args instanceof ParenthesedExpressionList<?>) args=Collections.singletonList(args);
        if (args.size()>8) throw cursor.problem("GROUP_KEY_EXPRESSION_REQUIRED");
        FunctionContracts.requireName(call,cursor.position());
        cursor.expect(operator);
        Span open=cursor.expect("(").span;
        List<List<Scalar>> units=new ArrayList<>();
        List<Scalar> keys=new ArrayList<>();
        for (Object arg:args) {
            if (!units.isEmpty()) cursor.expect(",");
            boolean composite=arg instanceof ParenthesedExpressionList<?>;
            if (composite) cursor.expect("(");
            List<Scalar> unit=readKeys(composite?(List<?>)arg:Collections.singletonList(arg),reader);
            if (composite) cursor.expect(")");
            if (unit.isEmpty() || keys.size()+unit.size()>32) throw cursor.problem("GROUPING_DIMENSION_LIMIT");
            keys.addAll(unit);
            units.add(unit);
        }
        Span close=cursor.expect(")").span;
        if (delimiters!=null) { delimiters[0]=open; delimiters[1]=close; }
        if (new HashSet<>(keys).size()!=keys.size()) throw cursor.problem("GROUPING_DIMENSION_LIMIT");
        expandUnits(units,sets,rollup,cursor);
        return keys;
    }

    private static void expand(List<Scalar> keys,List<List<Scalar>> sets,boolean rollup,SqlCursor cursor) throws SqlProblem {
        if (keys.isEmpty() || keys.size()>8 || new HashSet<>(keys).size()!=keys.size())
            throw cursor.problem("GROUPING_DIMENSION_LIMIT");
        List<List<Scalar>> units=new ArrayList<>();
        for (Scalar key:keys) units.add(Collections.singletonList(key));
        expandUnits(units,sets,rollup,cursor);
    }

    // Composite members share a single bit. Keep repeated sets from independent branches.
    private static void expandUnits(List<List<Scalar>> units,List<List<Scalar>> sets,boolean rollup,SqlCursor cursor)
            throws SqlProblem {
        int count=rollup?units.size()+1:1<<units.size();
        if (sets.size()+count>256) throw cursor.problem("GROUPING_DIMENSION_LIMIT");
        for (int i=count-1;i>=0;i--) {
            List<Scalar> set=new ArrayList<>();
            for (int k=0;k<units.size();k++) if (rollup?k<i:(i&(1<<k))!=0) set.addAll(units.get(k));
            sets.add(set);
        }
    }

    private static void requireStandard(DialectProfile profile,int at) throws SqlProblem {
        SqlPlan.Feature.STANDARD_GROUPING.require(profile,at);
    }

    /** Project only masks that can pass HAVING. Repeated grouping sets
     * still count independently in RowBounds and in the row multiset. */
    void projectSubtotals(List<QueryContract.Column> fields,boolean emptyInput) {
        List<Set<Scalar>> omissions=new ArrayList<>();
        Set<Scalar> sometimes=new HashSet<>(),always=new HashSet<>(keys);
        for (int i=0;i<sets.size();i++) {
            Condition.Truth accepted=setFilters.get(i);
            if (accepted==Condition.Truth.FALSE || accepted==Condition.Truth.SQL_UNKNOWN ||
                    emptyInput && !sets.get(i).isEmpty()) continue;
            Set<Scalar> omitted=new HashSet<>(keys);
            omitted.removeAll(sets.get(i));
            omissions.add(omitted);
            sometimes.addAll(omitted);
            always.retainAll(omitted);
        }
        if (omissions.isEmpty()) return;
        Map<List<Scalar>,NumericRange> masks=new HashMap<>();
        for (int i=0;i<fields.size();i++) {
            if ((i&255)==0) SqlEngine.checkAnalysisCancellation();
            QueryContract.Column column=fields.get(i);
            TypedValue.Nullability state=column.nullability;
            NumericRange range=column.range;
            if (column.value instanceof Indicator) {
                Indicator indicator=(Indicator)column.value;
                range=masks.computeIfAbsent(indicator.arguments,arguments->{
                    NumericRange.Outcomes values=new NumericRange.Outcomes();
                    for (Set<Scalar> omitted:omissions) values.add(NumericRange.point(indicator.mask(omitted)));
                    return values.domain(indicator.type());
                });
            } else if (column.value instanceof Scalar && sometimes.contains(column.value)) {
                state=always.contains(column.value) || state==TypedValue.Nullability.NULL_ONLY?
                        TypedValue.Nullability.NULL_ONLY:TypedValue.Nullability.NULLABLE;
            } else continue;
            fields.set(i,new QueryContract.Column(column.value,column.label,column.labelSpan,state,false,range,
                    column.excludesEmptyText(),column.civilRange(),column.binaryOrder,column.printableKey(),column.textBounds(),column.knownText()));
        }
    }

    List<TextEdit> edits(SqlSyntax source,DialectProfile target,List<OrderKey> order) throws SqlProblem {
        // MariaDB GROUP BY sorts by default. ORDER BY NULL suppresses that
        // extra order without introducing a sort key into the semantic IR.
        if (source.dialect!=target.dialect && !keys.isEmpty()) {
            if (implicitOrder) {
                if (order.isEmpty()) throw new SqlProblem("GROUPING_ORDER_PROFILE_REQUIRED",groupEnd);
                StringJoiner clause=new StringJoiner(", "," ORDER BY ","");
                for (OrderKey key:order) {
                    String nulls=key.matchesDefault(target.dialect)?"":" NULLS "+key.nulls.name();
                    clause.add(Integer.toString(key.column)+nulls);
                }
                return Collections.singletonList(new TextEdit(new Span(groupEnd,groupEnd),"",Token.styleKeywords(groupStyle,clause.toString()),Rule.GROUPING_ORDER.id));
            }
            boolean needsSuppression=observableOrder && !ordered &&
                    target.groupOrder()!=DialectProfile.GroupOrder.UNSPECIFIED;
            if (needsSuppression && (extended || !target.supportsOrderSuppression()))
                throw new SqlProblem("GROUPING_ORDER_PROFILE_REQUIRED",groupEnd);
            if (orderSuppression!=null) {
                if (target.supportsOrderSuppression()) return Collections.emptyList();
                String raw=orderSuppression.in(source.sql);
                if (!raw.matches("(?i) ?ORDER +BY +NULL"))
                    throw new SqlProblem("GROUPING_TRIVIA_REQUIRED",orderSuppression.start);
                return Collections.singletonList(new TextEdit(orderSuppression,raw,"",Rule.GROUPING_UNORDERED.id));
            }
            if (needsSuppression)
                return Collections.singletonList(new TextEdit(new Span(groupEnd,groupEnd),"",Token.styleKeywords(groupStyle," ORDER BY NULL"),Rule.GROUPING_UNORDERED.id));
        }
        if (!extended) return Collections.emptyList();
        if (!target.dialect.has(Dialect.Feature.ROLLUP_SUFFIX)) requireStandard(target,0);
        if (ordered && target.dialect.has(Dialect.Feature.ROLLUP_SUFFIX))
            SqlPlan.Feature.ORDERED_SUFFIX_ROLLUP.require(target,0);
        if (target.dialect.has(Dialect.Feature.ROLLUP_SUFFIX) && rollupStart==null)
            throw new SqlProblem("GROUPING_TARGET_PROFILE_REQUIRED",0);
        if (!nestedDelimiters.isEmpty() && target.dialect!=Dialect.POSTGRESQL) {
            List<TextEdit> edits=new ArrayList<>();
            for (Span delimiter:nestedDelimiters)
                edits.add(new TextEdit(delimiter,delimiter.in(source.sql),"",Rule.GROUPING_FLATTEN.id));
            return edits;
        }
        if (suffixRollup==target.dialect.has(Dialect.Feature.ROLLUP_SUFFIX)) return Collections.emptyList();
        String open=rollupStart.in(source.sql),close=rollupEnd.in(source.sql);
        if (suffixRollup && !Token.sameWord(close," WITH ROLLUP"))
            throw new SqlProblem("GROUPING_TRIVIA_REQUIRED",rollupStart.start);
        return Arrays.asList(new TextEdit(rollupStart,open,suffixRollup?"ROLLUP(":"",Rule.GROUPING_ROLLUP.id),
                new TextEdit(rollupEnd,close,suffixRollup?")":" WITH ROLLUP",Rule.GROUPING_ROLLUP.id));
    }
    String evidence() {
        StringJoiner types=new StringJoiner(",","GROUP_KEYS(",")");
        for (Scalar key:keys) types.add(key.domainEvidence());
        Set<Set<Scalar>> distinct=new HashSet<>();
        int totals=0;
        for (List<Scalar> set:sets) {
            if (set.isEmpty()) totals++;
            distinct.add(new HashSet<>(set));
        }
        return types+" SETS "+sets.size()+" REPEATED "+(sets.size()-distinct.size())+" TOTALS "+totals;
    }

    @Override public boolean equals(Object other) {
        if (!(other instanceof GroupingContract)) return false;
        GroupingContract group=(GroupingContract)other;
        return aggregated==group.aggregated && keys.equals(group.keys) && sets.equals(group.sets) && Objects.equals(having,group.having);
    }
    @Override public int hashCode() { return Objects.hash(keys,sets,having,aggregated); }
}
