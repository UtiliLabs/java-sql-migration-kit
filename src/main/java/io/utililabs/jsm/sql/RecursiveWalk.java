package io.utililabs.jsm.sql;

import io.utililabs.jsm.source.Span;
import io.utililabs.jsm.source.TextEdit;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.*;
import net.sf.jsqlparser.expression.*;
import net.sf.jsqlparser.expression.operators.arithmetic.Addition;
import net.sf.jsqlparser.expression.operators.arithmetic.Multiplication;
import net.sf.jsqlparser.expression.operators.arithmetic.Subtraction;
import net.sf.jsqlparser.expression.operators.conditional.AndExpression;
import net.sf.jsqlparser.expression.operators.conditional.OrExpression;
import net.sf.jsqlparser.expression.operators.relational.*;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.statement.select.PlainSelect;
import net.sf.jsqlparser.statement.select.SelectItem;

/** A deterministic recursive state with a finite, typed guard. */
final class RecursiveWalk {
    // CONNECT BY applies the root predicate once and the edge predicate per
    // generation. Neither predicate is an ordinary post-join WHERE filter.
    static void requireHierarchy(PlainSelect select,SqlCursor cursor) throws SqlProblem {
        OracleHierarchicalExpression hierarchy=select.getOracleHierarchical();
        if (hierarchy==null) return;
        SqlSyntax syntax=cursor.syntax;
        int at=syntax.expressionOffset(hierarchy,cursor.position());
        Expression edge=hierarchy.getConnectExpression();
        if (edge==null) throw new SqlProblem("AST_EXPRESSION_INCOMPLETE",at);
        Set<String> facts=new LinkedHashSet<>();
        facts.add(hierarchy.getStartExpression()==null?"ROOT_ALL":"ROOT_FILTER");
        if (select.getWhere()!=null) facts.add("POST_FILTER");
        Deque<Expression> pending=new ArrayDeque<>();
        pending.push(edge);
        Set<Expression> seen=Collections.newSetFromMap(new IdentityHashMap<>());
        while (!pending.isEmpty()) {
            Expression term=pending.pop();
            if (!seen.add(term)) throw new SqlProblem("AST_EXPRESSION_INCOMPLETE",at);
            if (seen.size()>SqlLexer.TOKEN_LIMIT) throw new SqlProblem("TOKEN_LIMIT",at);
            if ((seen.size()&255)==0) SqlSyntax.checkpoint(at);
            if (term instanceof SupportsOldOracleJoinSyntax) {
                int prior=((SupportsOldOracleJoinSyntax)term).getOraclePriorPosition();
                if (prior==SupportsOldOracleJoinSyntax.ORACLE_PRIOR_START) facts.add("PRIOR_LEFT");
                if (prior==SupportsOldOracleJoinSyntax.ORACLE_PRIOR_END) facts.add("PRIOR_RIGHT");
            }
            if (term instanceof BinaryExpression) {
                BinaryExpression pair=(BinaryExpression)term;
                if (pair.getLeftExpression()==null || pair.getRightExpression()==null)
                    throw new SqlProblem("AST_EXPRESSION_INCOMPLETE",at);
                if (term instanceof OrExpression) facts.add("EDGE_OR");
                pending.push(pair.getRightExpression());
                pending.push(pair.getLeftExpression());
            } else if (term instanceof Parenthesis || term instanceof NotExpression) {
                Expression inner=term instanceof Parenthesis?((Parenthesis)term).getExpression():
                        ((NotExpression)term).getExpression();
                if (inner==null) throw new SqlProblem("AST_EXPRESSION_INCOMPLETE",at);
                pending.push(inner);
            }
        }
        // Preserve parser ownership of the query block. Ignore strings,
        // comments, quoted names and descendants of nested SELECT statements.
        Set<String> projectedFacts=new LinkedHashSet<>();
        Set<Integer> rootProjections=new HashSet<>();
        for (Object item:SqlSyntax.astCells(select.getSelectItems(),at)) {
            Expression value=SqlSyntax.astPart(item,SelectItem.class,at).getExpression();
            if (value instanceof CastExpression && rootConstant((CastExpression)value)!=null)
                rootProjections.add(syntax.expressionOffset(((CastExpression)value).getLeftExpression(),-1));
        }
        int depth=0,subquery=-1;
        boolean connected=false;
        for (int i=cursor.index();i<syntax.active.size();i++) {
            if ((i&255)==0) SqlSyntax.checkpoint(at);
            Token token=syntax.active.get(i);
            if (syntax.is(token,"(")) { depth++; continue; }
            if (syntax.is(token,")")) {
                if (depth==0) break;
                if (depth--==subquery) subquery=-1;
                continue;
            }
            if (subquery>=0 || token.kind!=Token.Kind.WORD) continue;
            if (depth>0 && syntax.is(token,"SELECT")) { subquery=depth; continue; }
            if (depth==0 && (syntax.is(token,"UNION") || syntax.is(token,"MINUS") ||
                    syntax.is(token,"EXCEPT") || syntax.is(token,"INTERSECT"))) break;
            if (depth==0 && syntax.is(token,"CONNECT") && i+1<syntax.active.size() &&
                    syntax.is(syntax.active.get(i+1),"BY")) {
                connected=true;
                at=token.span.start;
            }
            if (depth==0 && (syntax.is(token,"ORDER") || syntax.is(token,"START"))) connected=false;
            if (rootProjections.contains(token.span.start)) {
                projectedFacts.add(syntax.is(token,"LEVEL")?"LEVEL":"LEAF");
                continue;
            }
            if (syntax.is(token,"ROWNUM")) facts.add("ROWNUM");
            else if (syntax.is(token,"LEVEL")) facts.add(connected?"LEVEL_EDGE":"LEVEL");
            else if (syntax.is(token,"CONNECT_BY_ISLEAF")) facts.add("LEAF");
            else if (syntax.is(token,"CONNECT_BY_ISCYCLE")) facts.add("CYCLE_FLAG");
            else if (syntax.is(token,"CONNECT_BY_ROOT")) facts.add("ROOT_VALUE");
            else if (syntax.is(token,"SYS_CONNECT_BY_PATH")) facts.add("PATH");
        }
        if (rootOnly(select,syntax,edge,facts)) return;
        facts.addAll(projectedFacts);
        facts.add(hierarchy.isNoCycle()?"NOCYCLE":"CYCLE_CHECK");
        if (select.isOracleSiblings()) facts.add("SIBLING_ORDER");
        else if (select.getOrderByElements()!=null && !select.getOrderByElements().isEmpty()) facts.add("RESULT_ORDER");
        String code;
        if (syntax.dialect!=Dialect.ORACLE) code="HIERARCHY_DIALECT_REQUIRED";
        else if (facts.contains("CYCLE_FLAG") && !hierarchy.isNoCycle()) code="HIERARCHY_NOCYCLE_REQUIRED";
        else if (facts.contains("PATH") || facts.contains("ROOT_VALUE") || facts.contains("LEAF"))
            code="HIERARCHY_RETURN_CONTRACT_REQUIRED";
        else if (select.isOracleSiblings()) code="HIERARCHY_SIBLING_ORDER_REQUIRED";
        else code="HIERARCHY_EDGE_CONTRACT_REQUIRED";
        throw new SqlProblem(code,at,"CONNECT_BY",String.join(" → ",facts));
    }

    // An edge that excludes depth two cannot be taken even once. Under
    // these restrictions START WITH is the only operation selecting rows.
    private static boolean rootOnly(PlainSelect select,SqlSyntax syntax,Expression edge,Set<String> facts)
            throws SqlProblem {
        if (syntax.dialect!=Dialect.ORACLE || select.isOracleSiblings() ||
                select.getWhere()!=null && select.getOracleHierarchical().getStartExpression()!=null ||
                select.getOracleHierarchical().isNoCycle() || !(select.getFromItem() instanceof net.sf.jsqlparser.schema.Table) ||
                select.getJoins()!=null && !select.getJoins().isEmpty() || select.getGroupBy()!=null ||
                select.getHaving()!=null || select.getTop()!=null ||
                select.getFetch()!=null || select.getOffset()!=null || select.getLimit()!=null ||
                !facts.contains("LEVEL_EDGE") || !Arrays.asList("ROOT_FILTER","ROOT_ALL","POST_FILTER","LEVEL_EDGE","EDGE_OR").containsAll(facts))
            return false;
        try {
            Guard condition=readGuard(edge,Collections.singletonMap("LEVEL",0),syntax,
                    syntax.expressionOffset(edge,0),0,new int[]{64});
            if (condition.accepts(new BigInteger[]{BigInteger.valueOf(2)})) return false;
        } catch (SqlProblem invalid) {
            invalid.requireRetryable();
            if (!invalid.getMessage().startsWith("RECURSION_")) throw invalid;
            return false;
        }
        for (Object item:SqlSyntax.astCells(select.getSelectItems(),0)) {
            Expression projection=SqlSyntax.astPart(item,SelectItem.class,0).getExpression();
            if (!rowLocal(projection,syntax)) return false;
        }
        return true;
    }

    // Only an explicitly typed, unqualified pseudocolumn in a proved
    // single-level tree has a portable value and a declared output type.
    static String rootConstant(CastExpression cast) {
        if (cast==null || !(cast.getLeftExpression() instanceof Column)) return null;
        Column column=(Column)cast.getLeftExpression();
        if (column.getTable()!=null) return null;
        String name=column.getColumnName();
        return Token.sameWord(name,"LEVEL") || Token.sameWord(name,"CONNECT_BY_ISLEAF")?name:null;
    }

    // A projection may read the current root and invariant operands. Leave
    // type, range, binding and exception checks to the usual projection reader.
    private static boolean rowLocal(Expression projection,SqlSyntax syntax) throws SqlProblem {
        Deque<Expression> pending=new ArrayDeque<>();
        pending.push(SqlSyntax.astPart(projection,Expression.class,0));
        int remaining=SqlLexer.TOKEN_LIMIT;
        while (!pending.isEmpty()) {
            if (--remaining<0) throw new SqlProblem("TOKEN_LIMIT",0);
            if ((remaining&255)==0) SqlSyntax.checkpoint(0);
            Expression term=syntax.ungroup(pending.pop(),0);
            if (term instanceof CastExpression)
                pending.push(SqlSyntax.astPart(((CastExpression)term).getLeftExpression(),Expression.class,0));
            else if (term instanceof SignedExpression)
                pending.push(SqlSyntax.astPart(((SignedExpression)term).getExpression(),Expression.class,0));
            else if (term instanceof Addition || term instanceof Subtraction || term instanceof Multiplication) {
                BinaryExpression pair=(BinaryExpression)term;
                pending.push(SqlSyntax.astPart(pair.getLeftExpression(),Expression.class,0));
                pending.push(SqlSyntax.astPart(pair.getRightExpression(),Expression.class,0));
            } else if (!(term instanceof Column || term instanceof LongValue || term instanceof DoubleValue ||
                    term instanceof StringValue || term instanceof NullValue || term instanceof JdbcParameter ||
                    term instanceof JdbcNamedParameter || term instanceof net.sf.jsqlparser.statement.select.AllColumns))
                return false;
        }
        return true;
    }

    static Condition roots(PlainSelect select,ExpressionReader expressions,SqlCursor cursor,QueryContract contract)
            throws SqlProblem {
        OracleHierarchicalExpression hierarchy=select.getOracleHierarchical();
        Condition predicate=null;
        // With all rows as roots and no possible children, a post-filter
        // keeps its original scope. Never fuse it with a START predicate.
        if (select.getWhere()!=null) {
            cursor.expect("WHERE");
            predicate=expressions.predicate(select.getWhere());
        } else if (hierarchy.getStartExpression()!=null) {
            Span start=cursor.expect("START").span;
            Span with=cursor.expect("WITH").span;
            contract.rootKeywords.put(start,true);
            contract.rootKeywords.put(with,false);
            predicate=expressions.predicate(hierarchy.getStartExpression());
        }
        int begin=cursor.index();
        cursor.expect("CONNECT");
        cursor.expect("BY");
        levelTokens(hierarchy.getConnectExpression(),cursor,0);
        // Delete active tokens only. Comments, CRLF, tabs and whitespace
        // between these positions are independently verified as original text.
        for (int i=begin;i<cursor.index();i++) contract.rootKeywords.put(cursor.syntax.active.get(i).span,false);
        return predicate;
    }

    // Independently consume the exact limited grammar used by the depth proof.
    // Never erase casts, parameter slots or references to physical columns.
    private static void levelTokens(Expression input,SqlCursor cursor,int depth) throws SqlProblem {
        if (input==null || depth>18) throw cursor.problem("HIERARCHY_EDGE_CONTRACT_REQUIRED");
        SqlSyntax.GroupedOperand grouped=cursor.syntax.groupedOperand(input,cursor.position());
        for (int i=0;i<grouped.depth;i++) cursor.expect("(");
        Expression term=grouped.value;
        if (term instanceof BinaryExpression) {
            BinaryExpression pair=(BinaryExpression)term;
            levelTokens(pair.getLeftExpression(),cursor,depth+1);
            if (pair instanceof AndExpression) cursor.expect("AND");
            else if (pair instanceof OrExpression) cursor.expect("OR");
            else cursor.comparisonOperator(pair.getStringExpression());
            levelTokens(pair.getRightExpression(),cursor,depth+1);
        } else if (term instanceof NotExpression) {
            cursor.expect("NOT");
            levelTokens(((NotExpression)term).getExpression(),cursor,depth+1);
        } else if (term instanceof Between) {
            Between range=(Between)term;
            levelTokens(range.getLeftExpression(),cursor,depth+1);
            if (range.isNot()) cursor.expect("NOT");
            cursor.expect("BETWEEN");
            levelTokens(range.getBetweenExpressionStart(),cursor,depth+1);
            cursor.expect("AND");
            levelTokens(range.getBetweenExpressionEnd(),cursor,depth+1);
        } else if (term instanceof InExpression) {
            InExpression list=(InExpression)term;
            levelTokens(list.getLeftExpression(),cursor,depth+1);
            if (list.isNot()) cursor.expect("NOT");
            cursor.expect("IN");
            cursor.expect("(");
            if (!(list.getRightExpression() instanceof ParenthesedExpressionList<?>))
                throw cursor.problem("HIERARCHY_EDGE_CONTRACT_REQUIRED");
            int index=0;
            for (Expression member:SqlSyntax.astSnapshot((ParenthesedExpressionList<?>)list.getRightExpression(),
                    Expression.class,cursor.position())) {
                if (index++>0) cursor.expect(",");
                levelTokens(member,cursor,depth+1);
            }
            cursor.expect(")");
        } else if (term instanceof Column && ((Column)term).getTable()==null &&
                Token.sameWord(((Column)term).getColumnName(),"LEVEL")) {
            cursor.expect("LEVEL");
        } else if (term instanceof LongValue) {
            Token bound=cursor.take();
            String raw=bound.span.in(cursor.syntax.sql);
            if (bound.kind!=Token.Kind.NUMBER || !raw.matches("[0-9]{1,10}") ||
                    !new BigInteger(raw).equals(SqlSyntax.unsignedLiteral((LongValue)term)))
                throw new SqlProblem("HIERARCHY_EDGE_CONTRACT_REQUIRED",bound.span.start);
        } else throw cursor.problem("HIERARCHY_EDGE_CONTRACT_REQUIRED");
        for (int i=0;i<grouped.depth;i++) cursor.expect(")");
    }

    final List<BigInteger> seeds,steps;
    // -1 denotes a literal stride. Otherwise the signed stride scales a previous-row column.
    // Both operands are resolved against the same preceding row.
    private final List<Integer> bases,drivers;
    private final BitSet products,copies,assignments,reflections;
    private final Guard termination;
    private final BitSet guardState;
    final int rows;
    private final NumericRange[] inputDomains,outputDomains;
    private final BitSet uniqueColumns=new BitSet();
    private RecursiveWalk(List<BigInteger> seeds,List<BigInteger> steps,List<Integer> bases,List<Integer> drivers,BitSet products,BitSet copies,BitSet assignments,BitSet reflections,Guard termination,
                          QueryContract.Node anchor,Dialect dialect,int at)
            throws SqlProblem {
        this.seeds=Collections.unmodifiableList(seeds);
        this.steps=Collections.unmodifiableList(steps);
        this.bases=Collections.unmodifiableList(bases);
        this.drivers=Collections.unmodifiableList(drivers);
        this.products=(BitSet)products.clone();
        this.copies=(BitSet)copies.clone();
        this.assignments=(BitSet)assignments.clone();
        this.reflections=(BitSet)reflections.clone();
        // A cycle in the column graph is not a repeated row. Each driver
        // reads a finite previous-row slot. Only independent linear drivers
        // admit the closed form below. All other graphs use bounded iteration.
        boolean multiple=false;
        for (int i=0;i<drivers.size();i++) if (bases.get(i)!=i ||
                drivers.get(i)>=0 && drivers.get(drivers.get(i))>=0) {
            multiple=true;
            break;
        }
        this.termination=termination;
        Guard primary=termination;
        while (primary.first!=null) primary=primary.first;
        int control=primary.control,limitColumn=primary.limitColumn;
        BigInteger bound=primary.bound;
        Condition.Op guard=primary.op;
        // A driven counter can pause or reverse before reaching its bound.
        // The exact previous-row state, not a monotonicity assumption, decides termination.
        boolean stateful=termination.first!=null || termination.nullTest() || !linear(control) ||
                limitColumn>=0 && !linear(limitColumn);
        BitSet referenced=stateful?termination.references():null;
        guardState=stateful?dependencies(referenced):null;
        int expected=0;
        if (!stateful) {
            BigInteger seed=seeds.get(control),step=steps.get(control);
            if (limitColumn>=0) {
                seed=seed.subtract(seeds.get(limitColumn));
                step=step.subtract(steps.get(limitColumn));
            }
            expected=linearRows(seed,step,guard,bound,at);
        }
        if (stateful || !reflections.isEmpty() || !assignments.isEmpty() || !copies.isEmpty() || multiple || !products.isEmpty()) {
            List<StateRange> columns=new ArrayList<>();
            for (QueryContract.Column column:anchor.columns) columns.add(new StateRange(column.type()));
            BigInteger[] values=seeds.toArray(new BigInteger[0]);
            int count=1;
            // The terminal row is returned but never consumed by the member.
            // Counters outside the guard dependency closure cannot prevent a cycle.
            // Brent checkpoints retain a single row even for wide recursive members.
            BigInteger[] checkpoint=values;
            // Oracle without CYCLE compares just the aliases referenced by WHERE.
            // Keep exact tuples only when their drivers add hidden state. Otherwise
            // every recurrence already implies an infinite deterministic walk.
            Set<List<BigInteger>> ancestors=stateful && dialect.has(Dialect.Feature.RECURSIVE_WHERE_CYCLE)
                    && !guardState.equals(referenced)?new HashSet<>():null;
            int period=0,window=1;
            while (termination.accepts(values)) {
                if (++count>10_000 || (long)count*values.length>1_000_000)
                    throw new SqlProblem("RECURSION_BOUND_LIMIT",at);
                if (ancestors!=null) {
                    List<BigInteger> key=new ArrayList<>(referenced.cardinality());
                    for (int i=referenced.nextSetBit(0);i>=0;i=referenced.nextSetBit(i+1)) key.add(values[i]);
                    if (!ancestors.add(key)) throw new SqlProblem("RECURSION_WHERE_CYCLE",at);
                }
                for (int i=0;i<values.length;i++) columns.get(i).accept(values[i]);
                values=checkedAdvance(values,at);
                if (stateful) {
                    if (sameGuardState(checkpoint,values)) throw new SqlProblem("RECURSION_TERMINATION_REQUIRED",at);
                    if (++period==window) {
                        checkpoint=values;
                        window*=2;
                        period=0;
                    }
                }
            }
            if (!stateful && count!=expected) throw new SqlProblem("RECURSION_TERMINATION_REQUIRED",at);
            rows=count;
            inputDomains=new NumericRange[values.length];
            outputDomains=new NumericRange[values.length];
            for (int i=0;i<values.length;i++) {
                StateRange column=columns.get(i);
                if (count>1) inputDomains[i]=column.snapshot(at);
                column.accept(values[i]);
                // Include the terminal row. Alternating or reflected sequences
                // can be injective even when they are not monotone.
                if (column.monotonic || column.points!=null && column.points.size()==count)
                    uniqueColumns.set(i);
                outputDomains[i]=column.snapshot(at);
                if (count==1) inputDomains[i]=outputDomains[i];
            }
            return;
        }
        inputDomains=outputDomains=null;
        rows=expected;
        for (int i=0;i<steps.size();i++) {
            int driver=drivers.get(i);
            if (steps.get(i).signum()==0) continue;
            // Member inputs stop one row before the published output. A linear
            // driver has a fixed nonzero sign iff both endpoints have that sign.
            if (driver<0 || rows==1 || seeds.get(driver).signum()*
                    value(driver,rows-2).signum()>0) uniqueColumns.set(i);
        }
    }

    // For two moving columns the comparison uses their exact gap and relative
    // stride. These are proof values only and never introduce SQL arithmetic.
    private static int linearRows(BigInteger seed,BigInteger step,Condition.Op guard,BigInteger bound,int at)
            throws SqlProblem {
        BigInteger delta=bound.subtract(seed);
        BigInteger repetitions;
        if (guard==Condition.Op.EQ) {
            if (delta.signum()!=0) return 1;
            if (step.signum()==0) throw new SqlProblem("RECURSION_TERMINATION_REQUIRED",at);
            return 2;
        }
        if (guard==Condition.Op.NE) {
            if (delta.signum()==0) return 1;
            if (step.signum()==0) throw new SqlProblem("RECURSION_TERMINATION_REQUIRED",at);
            BigInteger[] reach=delta.divideAndRemainder(step);
            if (reach[0].signum()<0 || reach[1].signum()!=0)
                throw new SqlProblem("RECURSION_TERMINATION_REQUIRED",at);
            repetitions=reach[0];
        } else {
            boolean ascending=guard==Condition.Op.LT || guard==Condition.Op.LE;
            BigInteger distance=ascending?delta:delta.negate();
            if (guard==Condition.Op.LT || guard==Condition.Op.GT) distance=distance.subtract(BigInteger.ONE);
            if (distance.signum()<0) return 1;
            if (step.signum()!=(ascending?1:-1)) throw new SqlProblem("RECURSION_TERMINATION_REQUIRED",at);
            repetitions=distance.divide(step.abs()).add(BigInteger.ONE);
        }
        if (repetitions.compareTo(BigInteger.valueOf(10_000))>=0) throw new SqlProblem("RECURSION_BOUND_LIMIT",at);
        return repetitions.intValueExact()+1;
    }

    private static final class StateRange {
        final SqlType type;
        BigInteger min,max,previous;
        int direction;
        boolean monotonic=true;
        boolean zero;
        Set<BigInteger> points=new LinkedHashSet<>();
        StateRange(SqlType type) { this.type=type; }

        void accept(BigInteger value) {
            if (previous!=null && monotonic) {
                int delta=value.compareTo(previous);
                if (delta==0 || direction!=0 && delta!=direction) monotonic=false;
                direction=delta;
            }
            previous=value;
            min=min==null?value:min.min(value);
            max=max==null?value:max.max(value);
            zero|=value.signum()==0;
            if (points!=null && points.add(value) && points.size()>64) points=null;
        }

        NumericRange snapshot(int at) throws SqlProblem {
            NumericRange bounds=range(min,max);
            if (!bounds.fits(type)) throw new SqlProblem("RECURSION_VALUE_RANGE_REQUIRED",at);
            if (points==null) return zero?bounds:bounds.provenNonzero();
            if (points.size()==1) return bounds;
            List<NumericRange> choices=new ArrayList<>(points.size());
            for (BigInteger value:points) choices.add(NumericRange.point(new BigDecimal(value)));
            return bounds.withPoints(choices,type);
        }
    }

    private boolean linear(int i) {
        return bases.get(i)==i && drivers.get(i)<0 && !assignments.get(i) && !products.get(i) && !reflections.get(i);
    }

    private BitSet dependencies(BitSet referenced) {
        BitSet used=(BitSet)referenced.clone();
        Deque<Integer> pending=new ArrayDeque<>();
        for (int i=used.nextSetBit(0);i>=0;i=used.nextSetBit(i+1)) pending.addLast(i);
        while (!pending.isEmpty()) {
            int i=pending.removeFirst();
            int base=bases.get(i),driver=drivers.get(i);
            if (!used.get(base)) {
                used.set(base);
                pending.addLast(base);
            }
            if (driver>=0 && !used.get(driver)) {
                used.set(driver);
                pending.addLast(driver);
            }
        }
        return used;
    }

    private boolean sameGuardState(BigInteger[] previous,BigInteger[] current) {
        for (int i=guardState.nextSetBit(0);i>=0;i=guardState.nextSetBit(i+1))
            if (!previous[i].equals(current[i])) return false;
        return true;
    }

    private BigInteger[] checkedAdvance(BigInteger[] previous,int at) throws SqlProblem {
        SqlSyntax.checkpoint(at);
        BigInteger[] next=advance(previous);
        for (BigInteger number:next) if (number.bitLength()>512)
            throw new SqlProblem("RECURSION_VALUE_RANGE_REQUIRED",at);
        return next;
    }

    // All expressions in the member read the same previous row, regardless of projection order.
    BigInteger[] advance(BigInteger[] previous) {
        BigInteger[] next=new BigInteger[previous.length];
        for (int i=0;i<next.length;i++) {
            int driver=drivers.get(i);
            if (assignments.get(i)) {
                next[i]=steps.get(i);
                continue;
            }
            if (copies.get(i)) {
                next[i]=previous[driver];
                continue;
            }
            BigInteger increment=steps.get(i);
            if (driver>=0) increment=increment.signum()>0?previous[driver]:previous[driver].negate();
            BigInteger base=previous[bases.get(i)];
            next[i]=reflections.get(i)?increment.subtract(base):
                    products.get(i)?base.multiply(increment):base.add(increment);
        }
        return next;
    }

    private BigInteger value(int index,int row) {
        BigInteger n=BigInteger.valueOf(row);
        int driver=drivers.get(index);
        BigInteger accumulated=driver<0?n:seeds.get(driver).multiply(n).add(
                steps.get(driver).multiply(n.multiply(n.subtract(BigInteger.ONE)).shiftRight(1)));
        return seeds.get(index).add(steps.get(index).multiply(accumulated));
    }

    private NumericRange domain(int index,int count,SqlType type,int at) throws SqlProblem {
        BigInteger seed=seeds.get(index),last=value(index,count-1);
        BigInteger lo=seed.min(last),hi=seed.max(last);
        int driver=drivers.get(index);
        int turn=0;
        // The discrete difference is linear. Check both sides of its only possible sign change.
        if (driver>=0 && steps.get(driver).signum()!=0) {
            BigInteger pivot=seeds.get(driver).negate().divide(steps.get(driver));
            if (pivot.signum()>=0 && pivot.compareTo(BigInteger.valueOf(count-1))<0) {
                turn=pivot.intValue()+1;
                BigInteger a=value(index,turn-1),b=value(index,turn);
                lo=lo.min(a).min(b);
                hi=hi.max(a).max(b);
            }
        }
        NumericRange range=range(lo,hi);
        if (!range.fits(type)) throw new SqlProblem("RECURSION_VALUE_RANGE_REQUIRED",at);
        if (range.exact()!=null) return range;
        // A nonconstant quadratic can visit each value at most twice.
        if (count<=64 || driver>=0 && count<=128) {
            NumericRange.Outcomes outcomes=new NumericRange.Outcomes();
            for (int i=0;i<count;i++) outcomes.add(NumericRange.point(new BigDecimal(value(index,i))));
            return outcomes.domain(type);
        }
        if (range.excludesZero) return range;
        // A range spanning both signs does not imply a zero row. The
        // previous-row increments have at most one turn in this closed form.
        if (containsZero(index,0,turn) || containsZero(index,turn,count-1)) return range;
        return range.provenNonzero();
    }

    private boolean containsZero(int index,int first,int last) {
        int sign=value(index,first).signum(),end=value(index,last).signum();
        if (sign==0 || end==0) return true;
        if (sign==end) return false;
        while (last-first>1) {
            int mid=first+(last-first)/2;
            int current=value(index,mid).signum();
            if (current==0) return true;
            if (current==sign) first=mid;
            else last=mid;
        }
        return false;
    }

    SchemaCatalog.Relation relation(String name,List<String> aliases,QueryContract.Node anchor,boolean input,int at)
            throws SqlProblem {
        int count=input?Math.max(1,rows-1):rows;
        NumericRange[] domains=input?inputDomains:outputDomains;
        Map<String,SchemaCatalog.Field> fields=new LinkedHashMap<>();
        for (int i=0;i<aliases.size();i++) {
            String label=aliases.get(i);
            SqlType type=anchor.columns.get(i).type();
            NumericRange range=domains==null?domain(i,count,type,at):domains[i];
            fields.put(label,new SchemaCatalog.Field(label,type,true,true,true,range));
        }
        int control=termination.control,limitColumn=termination.limitColumn;
        List<Set<String>> additional=new ArrayList<>();
        for (int i=uniqueColumns.nextSetBit(0);i>=0;i=uniqueColumns.nextSetBit(i+1))
            if (i!=control) additional.add(Collections.singleton(aliases.get(i)));
        if (guardState!=null) {
            if (control>=0 && uniqueColumns.get(control))
                additional.add(0,Collections.singleton(aliases.get(control)));
            if (!guardState.intersects(uniqueColumns)) {
                Set<String> key=new LinkedHashSet<>();
                for (int i=guardState.nextSetBit(0);i>=0;i=guardState.nextSetBit(i+1)) key.add(aliases.get(i));
                additional.add(key);
            }
        } else if (uniqueColumns.get(control) || rows==1)
            additional.add(0,Collections.singleton(aliases.get(control)));
        else if (limitColumn>=0 && !uniqueColumns.get(limitColumn))
            additional.add(0,new LinkedHashSet<>(Arrays.asList(aliases.get(control),aliases.get(limitColumn))));
        return SchemaCatalog.Relation.derived(name,fields,additional);
    }

    static RecursiveWalk discover(QueryContract.Node anchor,PlainSelect member,List<String> aliases,SqlSyntax syntax,int at)
            throws SqlProblem {
        if (syntax==null || aliases==null || aliases.isEmpty())
            throw new SqlProblem("RECURSION_STEP_CONTRACT_REQUIRED",at);
        SqlSyntax.astParts(aliases,String.class,null,at,null);
        Dialect dialect=syntax.dialect;
        if (anchor==null || anchor.columns==null || anchor.columns.size()!=aliases.size() || member==null || member.getSelectItems()==null || member.getSelectItems().size()!=aliases.size())
            throw new SqlProblem("RECURSION_STEP_CONTRACT_REQUIRED",at);
        List<BigInteger> seeds=new ArrayList<>(),steps=new ArrayList<>();
        BitSet products=new BitSet(),copies=new BitSet(),assignments=new BitSet(),reflections=new BitSet();
        List<Integer> drivers=new ArrayList<>(Collections.nCopies(aliases.size(),-1));
        List<Integer> bases=new ArrayList<>(aliases.size());
        Map<String,Integer> positions=new HashMap<>();
        for (int i=0;i<aliases.size();i++) if (positions.put(aliases.get(i),i)!=null)
            throw new SqlProblem("RECURSION_STEP_CONTRACT_REQUIRED",at);
        for (int i=0;i<aliases.size();i++) {
            bases.add(i);
            QueryContract.Column column=SqlSyntax.astAt(anchor.columns,i,QueryContract.Column.class,at);
            TypedValue start=column.value;
            SqlType type=start==null?null:start.type();
            BigDecimal seed=exact(start);
            if (type==null || !type.knownNumericDomain(dialect) || type.family==SqlType.Family.UNSIGNED_INTEGER ||
                    seed==null || start instanceof Scalar && ((Scalar)start).rawBind)
                throw new SqlProblem("RECURSION_ANCHOR_REQUIRED",at);
            try { seeds.add(seed.toBigIntegerExact()); }
            catch (ArithmeticException fractional) { throw new SqlProblem("RECURSION_ANCHOR_REQUIRED",at); }
            SelectItem<?> item=SqlSyntax.astAt(member.getSelectItems(),i,SelectItem.class,at);
            Expression next=syntax.ungroup(SqlSyntax.astPart(item.getExpression(),Expression.class,at),at);
            Expression expression=next instanceof CastExpression?
                    syntax.ungroup(((CastExpression)next).getLeftExpression(),at):next;
            if (expression instanceof Column) {
                String name=((Column)expression).getColumnName();
                if (name==null || name.isEmpty()) throw new SqlProblem("AST_EXPRESSION_INCOMPLETE",at);
                Integer from=positions.get(SchemaCatalog.identifier(name,dialect));
                if (from==null) throw new SqlProblem("RECURSION_STEP_CONTRACT_REQUIRED",at);
                if (from!=i) {
                    copies.set(i);
                    drivers.set(i,from);
                }
                steps.add(BigInteger.ZERO);
                continue;
            }
            if (!(next instanceof CastExpression)) throw new SqlProblem("RECURSION_STEP_CONTRACT_REQUIRED",at);
            // A constant member replaces the previous value, it is not
            // an additive stride. The seed still belongs to the output.
            if (expression instanceof LongValue || expression instanceof SignedExpression ||
                    expression instanceof JdbcParameter) {
                assignments.set(i);
                steps.add(integer(next,syntax,at));
                continue;
            }
            if (expression instanceof Multiplication) products.set(i);
            else if (!(expression instanceof Addition) && !(expression instanceof Subtraction))
                throw new SqlProblem("RECURSION_STEP_CONTRACT_REQUIRED",at);
            BinaryExpression stride=(BinaryExpression)expression;
            Expression left=syntax.ungroup(stride.getLeftExpression(),at),right=syntax.ungroup(stride.getRightExpression(),at);
            // Normalize only the state equation. Keep the parsed tree, operand
            // order and bind coordinates untouched for independent verification.
            if (expression instanceof Subtraction && !(left instanceof Column) && right instanceof Column) {
                // c - x depends on the prior x with coefficient -1. Even a
                // nonzero constant can generate a two-cycle rather than progress.
                Integer base=positions.get(SchemaCatalog.identifier(((Column)right).getColumnName(),dialect));
                if (base==null) throw new SqlProblem("RECURSION_STEP_CONTRACT_REQUIRED",at);
                bases.set(i,base);
                reflections.set(i);
                steps.add(integer(left,syntax,at));
                continue;
            }
            if (!(expression instanceof Subtraction) && (isState(right,aliases.get(i),dialect) ||
                    !(left instanceof Column) && right instanceof Column)) {
                Expression swap=right;
                right=left;
                left=swap;
            }
            if (!(left instanceof Column)) throw new SqlProblem("RECURSION_STEP_CONTRACT_REQUIRED",at);
            Integer base=positions.get(SchemaCatalog.identifier(((Column)left).getColumnName(),dialect));
            if (base==null) throw new SqlProblem("RECURSION_STEP_CONTRACT_REQUIRED",at);
            bases.set(i,base);
            BigInteger step;
            if (right instanceof Column) {
                Integer driver=positions.get(SchemaCatalog.identifier(((Column)right).getColumnName(),dialect));
                if (driver==null) throw new SqlProblem("RECURSION_STEP_CONTRACT_REQUIRED",at);
                drivers.set(i,driver);
                step=BigInteger.ONE;
            } else step=integer(right,syntax,at);
            steps.add(expression instanceof Subtraction?step.negate():step);
        }
        Guard termination=readGuard(member.getWhere(),positions,syntax,at,0,new int[]{64});
        return new RecursiveWalk(seeds,steps,bases,drivers,products,copies,assignments,reflections,termination,anchor,dialect,at);
    }

    private static Guard readGuard(Expression expression,Map<String,Integer> positions,SqlSyntax syntax,int at,
                                   int depth,int[] budget) throws SqlProblem {
        if (expression==null || depth>16 || --budget[0]<0)
            throw new SqlProblem("RECURSION_TERMINATION_REQUIRED",at);
        Expression predicate=syntax.ungroup(expression,at);
        if (predicate instanceof NotExpression)
            return new Guard(Condition.Op.NOT,readGuard(((NotExpression)predicate).getExpression(),
                    positions,syntax,at,depth+1,budget),null);
        if (predicate instanceof AndExpression || predicate instanceof OrExpression) {
            BinaryExpression node=(BinaryExpression)predicate;
            return new Guard(predicate instanceof AndExpression?Condition.Op.AND:Condition.Op.OR,
                    readGuard(node.getLeftExpression(),positions,syntax,at,depth+1,budget),
                    readGuard(node.getRightExpression(),positions,syntax,at,depth+1,budget));
        }
        if (predicate instanceof IsNullExpression) {
            IsNullExpression check=(IsNullExpression)predicate;
            int control=stateIndex(stateOperand(check.getLeftExpression(),syntax,at),positions,syntax.dialect,at);
            return new Guard(check.isNot()?Condition.Op.IS_NOT_NULL:Condition.Op.IS_NULL,control,-1,null);
        }
        if (predicate instanceof Between || predicate instanceof InExpression) {
            Expression subject;
            List<? extends Expression> limits;
            boolean negated;
            Condition.Op op;
            if (predicate instanceof Between) {
                Between range=(Between)predicate;
                subject=range.getLeftExpression();
                limits=Arrays.asList(range.getBetweenExpressionStart(),range.getBetweenExpressionEnd());
                negated=range.isNot();
                op=Condition.Op.BETWEEN;
            } else {
                InExpression list=(InExpression)predicate;
                if (!(list.getRightExpression() instanceof ParenthesedExpressionList<?>))
                    throw new SqlProblem("RECURSION_TERMINATION_REQUIRED",at);
                subject=list.getLeftExpression();
                limits=(ParenthesedExpressionList<?>)list.getRightExpression();
                negated=list.isNot();
                op=Condition.Op.IN;
            }
            if (limits.isEmpty() || limits.size()>budget[0]) throw new SqlProblem("RECURSION_TERMINATION_REQUIRED",at);
            budget[0]-=limits.size();
            List<Guard> members=new ArrayList<>();
            for (Expression limit:SqlSyntax.astSnapshot(limits,Expression.class,at)) {
                Condition.Op cmp=op==Condition.Op.IN?Condition.Op.EQ:members.isEmpty()?Condition.Op.GE:Condition.Op.LE;
                members.add(comparison(subject,limit,cmp,positions,syntax,at));
            }
            Guard group=new Guard(op,members);
            return negated?new Guard(Condition.Op.NOT,group,null):group;
        }
        Condition.Op guard;
        if (predicate instanceof EqualsTo) guard=Condition.Op.EQ;
        else if (predicate instanceof NotEqualsTo) guard=Condition.Op.NE;
        else if (predicate instanceof MinorThan) guard=Condition.Op.LT;
        else if (predicate instanceof MinorThanEquals) guard=Condition.Op.LE;
        else if (predicate instanceof GreaterThan) guard=Condition.Op.GT;
        else if (predicate instanceof GreaterThanEquals) guard=Condition.Op.GE;
        else throw new SqlProblem("RECURSION_TERMINATION_REQUIRED",at);
        BinaryExpression comparison=(BinaryExpression)predicate;
        Expression left=stateOperand(comparison.getLeftExpression(),syntax,at),right=comparison.getRightExpression();
        return left instanceof Column?comparison(left,right,guard,positions,syntax,at):
                comparison(right,left,Condition.reversed(guard),positions,syntax,at);
    }

    // Preserve literal casts for integer(). Column casts are candidates only:
    // verifyMember requires the original field, scope and exact numeric domain.
    private static Expression stateOperand(Expression operand,SqlSyntax syntax,int at) throws SqlProblem {
        Expression value=syntax.ungroup(operand,at);
        if (value instanceof CastExpression) {
            Expression inner=syntax.ungroup(((CastExpression)value).getLeftExpression(),at);
            if (inner instanceof Column) return inner;
        }
        return value;
    }

    private static int stateIndex(Expression expression,Map<String,Integer> positions,Dialect dialect,int at)
            throws SqlProblem {
        if (!(expression instanceof Column)) throw new SqlProblem("RECURSION_TERMINATION_REQUIRED",at);
        String name=((Column)expression).getColumnName();
        if (name==null || name.isEmpty()) throw new SqlProblem("AST_EXPRESSION_INCOMPLETE",at);
        Integer index=positions.get(SchemaCatalog.identifier(name,dialect));
        if (index==null) throw new SqlProblem("RECURSION_TERMINATION_REQUIRED",at);
        return index;
    }

    private static Guard comparison(Expression subject,Expression limit,Condition.Op guard,Map<String,Integer> positions,
                                    SqlSyntax syntax,int at) throws SqlProblem {
        Dialect dialect=syntax.dialect;
        int control=stateIndex(stateOperand(subject,syntax,at),positions,dialect,at);
        limit=stateOperand(limit,syntax,at);
        int limitColumn=-1;
        if (limit instanceof Column) {
            limitColumn=stateIndex(limit,positions,dialect,at);
            if (limitColumn==control) throw new SqlProblem("RECURSION_TERMINATION_REQUIRED",at);
        }
        return new Guard(guard,control,limitColumn,limitColumn<0?integer(limit,syntax,at):BigInteger.ZERO);
    }

    void verifyMember(QueryContract.Node member,int reference,List<String> aliases,QueryContract.Node anchor,int at) throws SqlProblem {
        if (member==null || member.columns==null || aliases==null || aliases.size()!=seeds.size() ||
                anchor==null || anchor.columns==null || anchor.columns.size()!=aliases.size() ||
                member.kind!=QueryContract.Kind.BLOCK || member.columns.size()!=aliases.size() || member.distinct || member.grouping!=null ||
                member.limit!=null || !member.ordering.isEmpty() || member.relations.size()!=1 ||
                member.relations.get(0).sourceQuery!=reference)
            throw new SqlProblem("RECURSION_STEP_CONTRACT_REQUIRED",at);
        for (int i=0;i<aliases.size();i++) {
            if (member.columns.get(i)==null || member.columns.get(i).value==null ||
                    anchor.columns.get(i)==null || anchor.columns.get(i).value==null || anchor.columns.get(i).type()==null)
                throw new SqlProblem("AST_EXPRESSION_INCOMPLETE",at);
            TypedValue value=member.columns.get(i).value;
            SqlType type=anchor.columns.get(i).type();
            if (assignments.get(i)) {
                BigDecimal assigned=exact(value);
                if (!(value instanceof Scalar) || ((Scalar)value).rawBind || ((Scalar)value).field!=null ||
                        !type.sameNumericDomain(value.type()) || assigned==null ||
                        assigned.compareTo(new BigDecimal(steps.get(i)))!=0)
                    throw new SqlProblem("RECURSION_STEP_CONTRACT_REQUIRED",at);
                continue;
            }
            if (copies.get(i)) {
                if (!sameColumn(value,aliases.get(drivers.get(i))) || !type.sameNumericDomain(value.type()))
                    throw new SqlProblem("RECURSION_STEP_CONTRACT_REQUIRED",at);
                continue;
            }
            if (invariant(i) && sameColumn(value,aliases.get(i)) && type.sameNumericDomain(value.type())) continue;
            if (!(value instanceof ArithmeticValue)) throw new SqlProblem("RECURSION_STEP_CONTRACT_REQUIRED",at);
            int driver=drivers.get(i);
            verifyStep((ArithmeticValue)value,aliases.get(bases.get(i)),type,steps.get(i),driver<0?null:aliases.get(driver),products.get(i),reflections.get(i),at);
        }
        termination.verify(member.predicate,aliases,at);
    }

    private static final class Guard {
        final Condition.Op op;
        final int control,limitColumn;
        final BigInteger bound;
        final Guard first,second;
        final List<Guard> members;

        Guard(Condition.Op op,int control,int limitColumn,BigInteger bound) {
            this.op=op; this.control=control; this.limitColumn=limitColumn; this.bound=bound;
            first=second=null; members=Collections.emptyList();
        }
        Guard(Condition.Op op,Guard first,Guard second) {
            this.op=op; this.first=first; this.second=second; members=Collections.emptyList();
            control=limitColumn=-1; bound=null;
        }
        Guard(Condition.Op op,List<Guard> members) {
            this.op=op; this.members=Collections.unmodifiableList(members);
            first=members.get(0); second=null;
            control=limitColumn=-1; bound=null;
        }

        BitSet references() {
            BitSet used=new BitSet();
            Deque<Guard> pending=new ArrayDeque<>();
            pending.push(this);
            while (!pending.isEmpty()) {
                Guard term=pending.pop();
                if (!term.members.isEmpty()) pending.addAll(term.members);
                else if (term.first!=null) {
                    pending.push(term.first);
                    if (term.second!=null) pending.push(term.second);
                } else {
                    used.set(term.control);
                    if (term.limitColumn>=0) used.set(term.limitColumn);
                }
            }
            return used;
        }

        boolean nullTest() { return op==Condition.Op.IS_NULL || op==Condition.Op.IS_NOT_NULL; }

        boolean accepts(BigInteger[] row) {
            // All admitted anchors and transitions are total, non-null
            // integers. Unknown evidence never enters the row as Java null.
            if (nullTest()) return op==Condition.Op.IS_NOT_NULL;
            if (op==Condition.Op.BETWEEN) return first.accepts(row) && members.get(1).accepts(row);
            if (op==Condition.Op.IN) {
                for (Guard term:members) if (term.accepts(row)) return true;
                return false;
            }
            if (op==Condition.Op.NOT) return !first.accepts(row);
            if (op==Condition.Op.AND) return first.accepts(row) && second.accepts(row);
            if (op==Condition.Op.OR) return first.accepts(row) || second.accepts(row);
            int cmp=row[control].compareTo(limitColumn<0?bound:row[limitColumn]);
            switch (op) {
                case EQ: return cmp==0;
                case NE: return cmp!=0;
                case LT: return cmp<0;
                case LE: return cmp<=0;
                case GT: return cmp>0;
                case GE: return cmp>=0;
                default: throw new IllegalStateException("Invalid recursive comparison");
            }
        }

        void verify(Condition filter,List<String> aliases,int at) throws SqlProblem {
            if (filter==null) throw new SqlProblem("RECURSION_TERMINATION_REQUIRED",at);
            if (!members.isEmpty()) {
                if (filter.op!=op || filter.members.size()!=members.size())
                    throw new SqlProblem("RECURSION_TERMINATION_REQUIRED",at);
                for (int i=0;i<members.size();i++) {
                    Guard term=members.get(i);
                    term.verifyComparison(term.op,filter.left,filter.members.get(i),aliases,at);
                }
                return;
            }
            if (first!=null) {
                if (op!=filter.op) throw new SqlProblem("RECURSION_TERMINATION_REQUIRED",at);
                first.verify(filter.first,aliases,at);
                if (second!=null) second.verify(filter.second,aliases,at);
                return;
            }
            if (nullTest()) {
                if (filter.op!=op || !sameColumn(filter.left,aliases.get(control)) ||
                        filter.left.nullability()!=TypedValue.Nullability.NOT_NULL)
                    throw new SqlProblem("RECURSION_TERMINATION_REQUIRED",at);
                return;
            }
            verifyComparison(filter.op,filter.left,filter.right,aliases,at);
        }

        private void verifyComparison(Condition.Op comparison,TypedValue left,TypedValue right,List<String> aliases,int at)
                throws SqlProblem {
            boolean direct=sameColumn(left,aliases.get(control));
            TypedValue limit=direct?right:left;
            BigDecimal end=exact(limit);
            if ((direct?comparison:Condition.reversed(comparison))!=op ||
                    !direct && !sameColumn(right,aliases.get(control)) ||
                    (limitColumn>=0?!direct || !sameColumn(limit,aliases.get(limitColumn)):
                            end==null || end.compareTo(new BigDecimal(bound))!=0))
                throw new SqlProblem("RECURSION_TERMINATION_REQUIRED",at);
        }

        @Override public boolean equals(Object other) {
            if (!(other instanceof Guard)) return false;
            Guard g=(Guard)other;
            return op==g.op && control==g.control && limitColumn==g.limitColumn && Objects.equals(bound,g.bound)
                    && Objects.equals(first,g.first) && Objects.equals(second,g.second) && members.equals(g.members);
        }
        @Override public int hashCode() { return Objects.hash(op,control,limitColumn,bound,first,second,members); }
    }

    boolean invariant(int i) {
        if (assignments.get(i)) return seeds.get(i).equals(steps.get(i));
        if (reflections.get(i)) return bases.get(i)==i && seeds.get(i).shiftLeft(1).equals(steps.get(i));
        return bases.get(i)==i && drivers.get(i)<0 && (products.get(i)?BigInteger.ONE.equals(steps.get(i)):steps.get(i).signum()==0);
    }

    private static boolean isState(Expression expression,String name,Dialect dialect) throws SqlProblem {
        if (!(expression instanceof Column)) return false;
        String label=((Column)expression).getColumnName();
        return label!=null && name.equals(SchemaCatalog.identifier(label,dialect));
    }

    private static void verifyStep(ArithmeticValue result,String column,SqlType type,BigInteger step,String driver,boolean product,boolean reflection,int at) throws SqlProblem {
        ArithmeticValue.Node expression=result.expression;
        if (expression==null || expression.left==null || expression.right==null ||
                (product?expression.op!=ArithmeticValue.Op.MULTIPLY:
                        expression.op!=ArithmeticValue.Op.ADD && expression.op!=ArithmeticValue.Op.SUBTRACT) ||
                !type.sameNumericDomain(result.output))
            throw new SqlProblem("RECURSION_STEP_CONTRACT_REQUIRED",at);
        ArithmeticValue.Node delta=expression.right;
        if (reflection) {
            if (expression.op!=ArithmeticValue.Op.SUBTRACT || !sameColumn(expression.right.input,column))
                throw new SqlProblem("RECURSION_STEP_CONTRACT_REQUIRED",at);
            delta=expression.left;
        } else if (!sameColumn(expression.left.input,column)) {
            if (expression.op==ArithmeticValue.Op.SUBTRACT || !sameColumn(expression.right.input,column))
                throw new SqlProblem("RECURSION_STEP_CONTRACT_REQUIRED",at);
            delta=expression.left;
        }
        if (delta.nulls!=TypedValue.Nullability.NOT_NULL || delta.range==null)
            throw new SqlProblem("RECURSION_STEP_CONTRACT_REQUIRED",at);
        if (driver!=null) {
            if (!sameColumn(delta.input,driver) || !product && (expression.op==ArithmeticValue.Op.ADD)!=(step.signum()>0))
                throw new SqlProblem("RECURSION_STEP_CONTRACT_REQUIRED",at);
            return;
        }
        if (delta.range.exact()==null)
            throw new SqlProblem("RECURSION_STEP_CONTRACT_REQUIRED",at);
        BigDecimal stride=delta.range.exact();
        if (!reflection && expression.op==ArithmeticValue.Op.SUBTRACT) stride=stride.negate();
        if (stride.compareTo(new BigDecimal(step))!=0) throw new SqlProblem("RECURSION_STEP_CONTRACT_REQUIRED",at);
    }

    private static boolean sameColumn(TypedValue value,String column) {
        if (!(value instanceof Scalar)) return false;
        Scalar scalar=(Scalar)value;
        return scalar.directKey() && scalar.origin==Scalar.Origin.COLUMN && scalar.relation==0 &&
                column!=null && column.equals(scalar.field.name) && scalar.type.sameNumericDomain(scalar.field.type);
    }



    private static BigDecimal exact(TypedValue value) {
        if (value==null || value.nullability()!=TypedValue.Nullability.NOT_NULL) return null;
        NumericRange domain=value.numericRange();
        return domain==null?value.knownNumber():domain.exact();
    }

    private static BigInteger integer(Expression expression,SqlSyntax syntax,int at) throws SqlProblem {
        Expression atom=syntax.ungroup(expression,at);
        if (atom instanceof CastExpression) {
            atom=syntax.ungroup(((CastExpression)atom).getLeftExpression(),at);
            if (atom instanceof JdbcParameter) {
                BindContract input=syntax.binding((JdbcParameter)atom);
                if (input==null || input.nullability!=TypedValue.Nullability.NOT_NULL ||
                        input.range==null || input.range.exact()==null || !input.range.exactAtScale(0))
                    throw new SqlProblem("RECURSION_CONSTANT_REQUIRED",at);
                return input.range.min.toBigIntegerExact();
            }
        }
        int sign=1;
        if (atom instanceof SignedExpression) {
            sign=((SignedExpression)atom).getSign()=='-'?-1:1;
            atom=syntax.ungroup(((SignedExpression)atom).getExpression(),at);
        }
        BigInteger magnitude=atom instanceof LongValue?SqlSyntax.unsignedLiteral((LongValue)atom):null;
        if (magnitude==null) throw new SqlProblem("RECURSION_CONSTANT_REQUIRED",at);
        return sign<0?magnitude.negate():magnitude;
    }

    private static NumericRange range(BigInteger a,BigInteger b) {
        return new NumericRange(new BigDecimal(a.min(b)),new BigDecimal(a.max(b)),0);
    }

    static boolean explicit(Dialect dialect) {
        return dialect.has(Dialect.Feature.RECURSIVE_KEYWORD);
    }

    static TextEdit keyword(SqlSyntax source,Dialect target,Span slot,boolean recursive) throws SqlProblem {
        if (slot==null) return null;
        if (slot.start<1 || slot.end>source.sql.length()) throw new SqlProblem("QUERY_SOURCE_RANGE_REQUIRED",slot.start);
        if (slot.start==slot.end) {
            if (!recursive || !explicit(target)) return null;
            Token with=SqlSyntax.astAt(source.tokens,source.tokenIndexAt(slot.start-1),Token.class,slot.start);
            if (with.span.end!=slot.start || !Token.sameWord(with.span.in(source.sql),"WITH"))
                throw new SqlProblem("QUERY_SOURCE_RANGE_REQUIRED",slot.start);
            return new TextEdit(slot,"",Token.styleKeywords(with.span.in(source.sql)," RECURSIVE"),Rule.RECURSIVE_KEYWORD.id);
        }
        if (!explicit(target)) {
            Token keyword=SqlSyntax.astAt(source.tokens,source.tokenIndexAt(slot.end-1),Token.class,slot.start);
            if (keyword.kind!=Token.Kind.WORD || !Token.sameWord(keyword.span.in(source.sql),"RECURSIVE"))
                throw new SqlProblem("RECURSION_KEYWORD_TRIVIA_REQUIRED",slot.start);
            Span owned=keyword.span.start==slot.start+1 && source.sql.charAt(slot.start)==' '?slot:keyword.span;
            return new TextEdit(owned,owned.in(source.sql),"",Rule.RECURSIVE_KEYWORD.id);
        }
        return null;
    }

    @Override public boolean equals(Object other) {
        if (!(other instanceof RecursiveWalk)) return false;
        RecursiveWalk walk=(RecursiveWalk)other;
        return rows==walk.rows && seeds.equals(walk.seeds) && steps.equals(walk.steps) &&
                bases.equals(walk.bases) && drivers.equals(walk.drivers) && products.equals(walk.products) && copies.equals(walk.copies) && assignments.equals(walk.assignments) && reflections.equals(walk.reflections) &&
                termination.equals(walk.termination);
    }
    @Override public int hashCode() { return Objects.hash(rows,termination,seeds,steps,bases,drivers,products,copies,assignments,reflections); }
}
