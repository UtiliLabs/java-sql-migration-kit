package io.utililabs.jsm.sql;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.*;

/** Conservative cardinality bounds carried by the parsed relation graph. */
final class RowBounds {
    static final long UNKNOWN=-1;

    /** A row of an already bounded derived relation. Java null denotes missing proof. */
    static final class Extremes {
        final List<TypedValue> arguments;
        final boolean greatest,ignoreNulls;
        boolean mixed;
        Extremes(List<TypedValue> arguments,boolean greatest,boolean ignoreNulls) {
            this.arguments=arguments;
            this.greatest=greatest;
            this.ignoreNulls=ignoreNulls;
        }
    }

    private static final class Evaluation {
        private final List<Map<String,Integer>> ordinals;
        private final Evaluation outer;
        // Nested reads share one work budget and one execution outcome.
        // A scalar cardinality error cannot be folded into an unknown guard.
        private final Evaluation root;
        private boolean cardinalityError,unprovedCardinality;
        private boolean unsafeScalar() { return root.cardinalityError || root.unprovedCardinality; }
        private final int nesting;
        private final boolean outerSubtotal;
        Evaluation() {
            ordinals=new ArrayList<>();
            outer=null;
            root=this;
            nesting=0;
            outerSubtotal=false;
        }
        Evaluation(Probe probe,Evaluation outer) {
            this.outer=outer;
            nesting=outer.nesting+1;
            outerSubtotal=outer.outerSubtotal || !outer.omitted.isEmpty();
            ordinals=probe.deferred==null?probe.ordinals:new ArrayList<>();
            width=probe.deferred==null?probe.width:0;
            root=outer.root;
        }
        private int width;
        private List<BigDecimal> row;
        private int remaining=65536;
        private boolean spend(int work) {
            if (root!=this) return root.spend(work);
            if (unsafeScalar() || work<=0 || work>remaining) {
                remaining=0;
                return false;
            }
            // A nested probe inherits this counter. Large multiset steps must
            // also poll when they jump across a checkpoint.
            int before=remaining;
            remaining-=work;
            if ((before>>>8)!=(remaining>>>8)) SqlEngine.checkAnalysisCancellation();
            return true;
        }
        private Constants members;
        private boolean subtotalOnly;
        private final Map<WindowValue,Map<List<BigDecimal>,Scalar>> windows=new IdentityHashMap<>();

        List<BigDecimal> key(Collection<Scalar> fields) {
            List<BigDecimal> values=new ArrayList<>(fields.size());
            for (Scalar field:fields) {
                Scalar item=value(field,0);
                if (item==null) return null;
                values.add(item.value==null?null:item.value.stripTrailingZeros());
            }
            return values;
        }
        private Set<Scalar> omitted=Collections.emptySet();

        void append(SchemaCatalog.Relation relation) {
            Map<String,Integer> fields=new HashMap<>();
            for (String name:relation.fields.keySet()) fields.put(name,width++);
            ordinals.add(fields);
        }
        boolean select(List<BigDecimal> values) {
            row=values;
            return row.size()==width;
        }

        private static Scalar exact(SqlType type,BigDecimal number) {
            if (number==null) return Scalar.sqlNull(type);
            if (type==null) return Scalar.literal(number,null);
            if (type.integer==null && type.family!=SqlType.Family.EXACT_DECIMAL) return null;
            try {
                BigDecimal converted=type.exactNumber(number);
                return converted==null?null:Scalar.literal(converted,type);
            } catch (ArithmeticException inexact) { return null; }
        }

        // A missing Java result means insufficient evidence. SQL NULL is a typed Scalar.
        Scalar choice(List<Condition> guards,List<TypedValue> arms,SqlType type,int depth) {
            if (guards==null) {
                for (TypedValue option:arms) {
                    Scalar current=value(option,depth+1);
                    if (current==null) return null;
                    if (current.value!=null) return exact(type,current.value);
                }
                return Scalar.sqlNull(type);
            }
            if (arms.size()!=guards.size()+1) return null;
            BitSet possible=new BitSet();
            if (!possibleArms(guards,depth,possible)) return null;
            Scalar result=null;
            for (int arm=possible.nextSetBit(0);arm>=0;arm=possible.nextSetBit(arm+1)) {
                Scalar chosen=value(arms.get(arm),depth+1);
                if (chosen==null) return null;
                Scalar converted=exact(type,chosen.value);
                if (converted==null || result!=null && !Objects.equals(result.value,converted.value)) return null;
                result=converted;
            }
            return result;
        }

        // Unresolved guards can both select an arm and fall through. SQL
        // UNKNOWN only falls through. Keep the union across all input rows.
        private Map<List<Condition>,BitSet> caseDomains;

        private boolean possibleArms(List<Condition> guards,int depth,BitSet selected) {
            BitSet reachable=null;
            for (int i=0;i<guards.size();i++) {
                Condition guard=guards.get(i);
                if (guard==null || !spend(1)) return false;
                Condition.Truth result=match(guard,depth+1);
                if (unsafeScalar()) return false;
                // Subtotals can turn a nonnullable source key into NULL.
                // Only intersect the original proof on unpadded rows.
                if (result==Condition.Truth.UNRESOLVED && reachable==null && !outerSubtotal && omitted.isEmpty()) {
                    if (caseDomains==null) caseDomains=new IdentityHashMap<>();
                    reachable=caseDomains.computeIfAbsent(guards,Condition::caseArms);
                }
                if (reachable!=null && !reachable.get(i)) {
                    if (result==Condition.Truth.TRUE) return false;
                    continue;
                }
                if (result==Condition.Truth.TRUE || result==Condition.Truth.UNRESOLVED) selected.set(i);
                if (result==Condition.Truth.TRUE) return true;
            }
            if (reachable==null || reachable.get(guards.size())) selected.set(guards.size());
            return true;
        }

        Scalar extreme(Extremes operation,SqlType type,int depth) {
            BigDecimal best=null;
            boolean hasNull=false;
            for (TypedValue argument:operation.arguments) {
                Scalar input=value(argument,depth+1);
                if (input==null) return null;
                if (input.value!=null) best=NumericExtreme.choose(operation.greatest,best,input.value);
                else hasNull=true;
            }
            operation.mixed|=hasNull && best!=null;
            return hasNull && !operation.ignoreNulls?Scalar.sqlNull(type):exact(type,best);
        }

        Scalar value(TypedValue expression,int depth) {
            if (expression==null || depth>96 || !spend(1)) return null;
            SqlType type=expression.type();
            if (expression instanceof SubqueryValue) {
                SubqueryValue query=(SubqueryValue)expression;
                if (query.cardinality==SubqueryValue.Cardinality.MULTIPLE) {
                    root.cardinalityError=true;
                    return null;
                }
                Scalar result=query.probe==null?null:query.probe.scalar(this,depth+1);
                if (result==null && query.cardinality==SubqueryValue.Cardinality.UNRESOLVED && !root.cardinalityError)
                    root.unprovedCardinality=true;
                if (query.probe!=null) return result;
            }
            if (expression instanceof GroupingContract.Indicator) {
                if (members==null && !subtotalOnly) return null;
                return exact(type,((GroupingContract.Indicator)expression).mask(omitted));
            }
            if (expression instanceof WindowValue) {
                Map<List<BigDecimal>,Scalar> results=windows.get(expression);
                return results==null?null:results.get(row);
            }
            if (expression instanceof AggregateValue) {
                if (members==null) return null;
                Constants group=members;
                List<BigDecimal> saved=row;
                Set<Scalar> rolledUp=omitted;
                members=null;
                omitted=Collections.emptySet();
                Scalar result=group.aggregate((AggregateValue)expression,this);
                members=group;
                row=saved;
                omitted=rolledUp;
                return result;
            }
            if (expression instanceof Scalar) {
                Scalar scalar=(Scalar)expression;
                if (scalar.constant()) return scalar.origin==Scalar.Origin.CONSTANT && scalar.value==null?null:scalar;
                if (scalar.origin==Scalar.Origin.BIND) {
                    if (scalar.nullability()==TypedValue.Nullability.NULL_ONLY) return Scalar.sqlNull(type);
                    NumericRange domain=scalar.numericRange();
                    return scalar.nullability()==TypedValue.Nullability.NOT_NULL && domain!=null && domain.exact()!=null?
                            exact(type,domain.min):null;
                }
                if (omitted.contains(scalar)) return Scalar.sqlNull(type);
                Evaluation owner=this;
                for (int level=0;level<scalar.scopeDepth;level++) {
                    owner=owner.outer;
                    if (owner==null) return null;
                }
                if (scalar.field==null || scalar.relation<0 || scalar.relation>=owner.ordinals.size()) return null;
                if (!owner.omitted.isEmpty() && owner.omitted.contains(Scalar.column(scalar.relation,scalar.field,0)))
                    return Scalar.sqlNull(type);
                Integer index=owner.ordinals.get(scalar.relation).get(scalar.field.name);
                return index==null || owner.row==null || index>=owner.row.size()?null:exact(type,owner.row.get(index));
            }
            if (expression instanceof ArithmeticValue) {
                Scalar computed=arithmetic(((ArithmeticValue)expression).expression,depth+1);
                return computed==null?null:exact(type,computed.value);
            }
            if (expression instanceof NumericPower) {
                NumericPower power=(NumericPower)expression;
                Scalar input=value(power.base,depth+1);
                if (input==null) return null;
                if (input.value==null) return exact(type,null);
                BigDecimal result=power.raise(input.value);
                return result==null?null:exact(type,result);
            }
            if (expression instanceof NumericRounding) {
                NumericRounding rounding=(NumericRounding)expression;
                Scalar input=value(rounding.operand,depth+1);
                return input==null?null:exact(type,input.value==null?null:rounding.rounded(input.value));
            }
            if (expression instanceof NumericExtreme) {
                NumericExtreme op=(NumericExtreme)expression;
                return extreme(new Extremes(op.arguments,op.greatest,op.ignoreNulls),type,depth);
            }
            if (expression instanceof NumericNullIf) {
                NumericNullIf guard=(NumericNullIf)expression;
                Scalar input=value(guard.input,depth+1);
                Scalar compare=value(guard.excluded,depth+1);
                return input==null || compare==null?null:exact(type,NumericNullIf.select(input.value,compare.value));
            }
            if (expression instanceof NumericDivision) {
                NumericDivision division=(NumericDivision)expression;
                Scalar numerator=value(division.dividend,depth+1),denominator=value(division.divisor,depth+1);
                if (numerator==null || denominator==null) return null;
                if (numerator.value==null || denominator.value==null) return Scalar.sqlNull(type);
                try { return exact(type,division.exactResult(numerator.value,denominator.value)); }
                catch (ArithmeticException unproved) { return null; }
            }
            if (expression instanceof NullFallback)
                return choice(null,((NullFallback)expression).inputs,type,depth);
            if (expression instanceof CaseValue) {
                CaseValue branch=(CaseValue)expression;
                return choice(branch.guards,branch.results,type,depth);
            }
            if (expression.nullability()==TypedValue.Nullability.NULL_ONLY) return Scalar.sqlNull(type);
            if (expression.nullability()!=TypedValue.Nullability.NOT_NULL || expression.knownNumber()==null) return null;
            return exact(type,expression.knownNumber());
        }

        // Only NumericInputs supplies a cache. The same read-only tuple and
        // expression nodes recur as each enclosing operator is range-checked.
        // Grouping, windows and correlated probes own different evaluations.
        private IdentityHashMap<List<BigDecimal>,IdentityHashMap<ArithmeticValue.Node,Scalar>> arithmeticRows;
        private int cachedValues;

        private Scalar arithmetic(ArithmeticValue.Node node,int depth) {
            if (node==null || depth>96 || !spend(1)) return null;
            if (arithmeticRows==null || row==null || !node.repeatable || node.input!=null ||
                    members!=null || !omitted.isEmpty()) return compute(node,depth);
            IdentityHashMap<ArithmeticValue.Node,Scalar> known=arithmeticRows.get(row);
            Scalar saved=known==null?null:known.get(node);
            if (saved!=null) return saved;
            List<BigDecimal> input=row;
            Scalar result=compute(node,depth);
            if (result!=null && row==input && cachedValues<2048) {
                arithmeticRows.computeIfAbsent(input,unused->new IdentityHashMap<>()).put(node,result);
                cachedValues++;
            }
            return result;
        }

        private Scalar compute(ArithmeticValue.Node node,int depth) {
            if (node.input!=null) return value(node.input,depth+1);
            Scalar left=arithmetic(node.left,depth+1);
            Scalar right=node.right==null?null:arithmetic(node.right,depth+1);
            if (left==null || node.right!=null && right==null) return null;
            if (left.value==null || right!=null && right.value==null) return Scalar.sqlNull(node.capacity);
            NumericRange point=ArithmeticValue.Node.apply(node.op,NumericRange.point(left.value),
                    right==null?null:NumericRange.point(right.value));
            return point.exact()==null?null:exact(node.capacity,point.min);
        }

        // Only branch selection and row admission collapse UNKNOWN. Inside NOT/OR
        // the full SQL truth is required. Subtotals can null out non-null keys.
        Condition.Truth match(Condition condition,int depth) {
            if (!outerSubtotal && omitted.isEmpty() && rejects(condition)) return Condition.Truth.FALSE;
            Condition.Truth result=test(condition,depth);
            return unsafeScalar()?Condition.Truth.UNRESOLVED:result;
        }

        private Condition.Truth test(Condition condition,int depth) {
            if (condition==null) return Condition.Truth.TRUE;
            if (depth>96 || !spend(1)) return Condition.Truth.UNRESOLVED;
            if (!outerSubtotal && omitted.isEmpty() && condition.truth!=Condition.Truth.UNRESOLVED) return condition.truth;
            if (condition.first!=null) {
                Condition.Truth first=test(condition.first,depth+1);
                if ((condition.second==null || !condition.second.requiresScalarCheck) &&
                        (condition.op==Condition.Op.AND && first==Condition.Truth.FALSE ||
                         condition.op==Condition.Op.OR && first==Condition.Truth.TRUE)) return first;
                return Condition.logic(condition.op,first,condition.second==null?null:test(condition.second,depth+1));
            }
            if (condition.query>=0 && condition.membershipRows==null)
                return condition.probe==null?Condition.Truth.UNRESOLVED:condition.probe.test(condition,this,depth+1);
            if (condition.op==Condition.Op.LIKE) return Condition.Truth.UNRESOLVED;
            Scalar left=value(condition.left,depth+1);
            if (condition.membershipRows!=null)
                return condition.membershipRows.membership(left);
            if (condition.op==Condition.Op.IN) {
                if (condition.members.isEmpty()) return Condition.Truth.UNRESOLVED;
                Condition.Truth matches=Condition.Truth.FALSE;
                for (TypedValue member:condition.members) {
                    if (root.remaining<=0 || unsafeScalar()) return Condition.Truth.UNRESOLVED;
                    Condition.Truth same=Condition.evaluatedComparison(Condition.Op.EQ,left,value(member,depth+1));
                    matches=Condition.logic(Condition.Op.OR,matches,same);
                    if (matches==Condition.Truth.TRUE && !condition.requiresScalarCheck) break;
                }
                return matches;
            }
            if (condition.op==Condition.Op.BETWEEN) {
                if (condition.members.size()!=2) return Condition.Truth.UNRESOLVED;
                Condition.Truth lower=Condition.evaluatedComparison(Condition.Op.GE,left,value(condition.members.get(0),depth+1));
                if (lower==Condition.Truth.FALSE && !condition.requiresScalarCheck) return lower;
                return Condition.logic(Condition.Op.AND,lower,
                        Condition.evaluatedComparison(Condition.Op.LE,left,value(condition.members.get(1),depth+1)));
            }
            if (condition.op==Condition.Op.IS_NULL || condition.op==Condition.Op.IS_NOT_NULL)
                return left==null?Condition.Truth.UNRESOLVED:Condition.compare(condition.op,left,null);
            return Condition.evaluatedComparison(condition.op,left,value(condition.right,depth+1));
        }
    }

    /** A bounded input before WHERE. Only scalar reads observe the number of matching copies. */
    static final class Probe {
        private final Constants rows;
        private final Condition predicate;
        private final List<QueryContract.Column> columns;
        private final GroupingContract grouping;
        private final boolean distinct;
        private final List<Map<String,Integer>> ordinals;
        private final int width;

        private final RowLimit limit;
        private final List<OrderKey> ordering;
        private final Collection<WindowValue> windows;
        private final List<QueryContract.Node> operands;
        private final List<QueryContract.SetKind> operators;

        private final RelationScope deferred;
        private final QueryContract graph;

        static boolean available(ProjectionContract block) {
            if (block.joinedRows!=null) return true;
            for (RelationScope.Binding binding:block.relations.bindings)
                if (binding.sourceQuery<0 || binding.relation==null || !binding.relation.orderedFields) return false;
            return true;
        }

        Probe(ProjectionContract block,QueryContract.Node node,QueryContract graph) {
            deferred=block.joinedRows==null && !block.relations.bindings.isEmpty()?block.relations:null;
            this.graph=deferred==null?null:graph;
            operands=Collections.emptyList();
            operators=Collections.emptyList();
            windows=new ArrayList<>(block.expressions.windows.values());
            rows=block.joinedRows==null?Constants.singletonInput():block.joinedRows;
            limit=node.limit;
            ordering=node.ordering;
            distinct=block.distinct;
            predicate=block.predicate;
            columns=block.columns;
            grouping=block.grouping;
            Evaluation layout=new Evaluation();
            if (deferred==null) for (RelationScope.Binding binding:block.relations.bindings) layout.append(binding.relation);
            ordinals=layout.ordinals;
            width=layout.width;
        }

        private Probe(QueryContract.Node node,List<QueryContract.Node> arms) {
            deferred=null;
            graph=null;
            operands=arms;
            operators=node.operators;
            columns=node.columns;
            limit=node.limit;
            ordering=node.ordering;
            rows=null;
            predicate=null;
            grouping=null;
            distinct=false;
            ordinals=Collections.emptyList();
            width=0;
            windows=Collections.emptyList();
        }

        static Probe composite(QueryContract.Node node,QueryContract graph) {
            if (node.operands.isEmpty() || node.operands.size()>256 ||
                    node.operators.size()!=node.operands.size()-1 || node.columns.size()>64) return null;
            List<QueryContract.Node> arms=new ArrayList<>(node.operands.size());
            boolean dependent=false;
            for (int id:node.operands) {
                QueryContract.Node arm=graph.nodes.get(id);
                if (arm.probe!=null) dependent=true;
                else if (arm.constants==null && arm.resultRows!=0 && arm.minimumRows==0) return null;
                arms.add(arm);
            }
            return dependent?new Probe(node,arms):null;
        }

        Condition.Truth test(Condition condition,Evaluation outer,int depth) {
            if (condition.op==Condition.Op.EXISTS) return presence(outer,depth);
            if (columns.size()!=1) return Condition.Truth.UNRESOLVED;
            Scalar operand=outer.value(condition.left,depth);
            // NULL IN (empty) is FALSE, whereas NULL IN (any nonempty set)
            // is SQL UNKNOWN. A missing evaluator result is not a SQL NULL.
            if (condition.op==Condition.Op.IN_QUERY && (operand!=null && operand.nullability()==TypedValue.Nullability.NULL_ONLY ||
                    columns.get(0).nullability==TypedValue.Nullability.NULL_ONLY)) {
                Condition.Truth found=presence(outer,depth);
                return found==Condition.Truth.TRUE?Condition.Truth.SQL_UNKNOWN:found;
            }
            Constants result=read(outer,depth,false);
            return result==null?Condition.Truth.UNRESOLVED:result.membership(operand);
        }

        // UNION and UNION ALL preserve presence even when projection values
        // cannot be materialized (e.g. parameters). Above an offset, only
        // UNION ALL permits adding row counts without comparing tuples.
        private Condition.Truth presence(Evaluation outer,int depth) {
            if (depth>96 || outer.nesting>=32 || !outer.spend(1)) return Condition.Truth.UNRESOLVED;
            boolean offset=limit!=null && limit.maxOffset>0;
            boolean byArm=!operands.isEmpty();
            for (QueryContract.SetKind op:operators)
                if (op!=QueryContract.SetKind.UNION_ALL && (offset || op!=QueryContract.SetKind.UNION)) byArm=false;
            if (byArm && offset) for (QueryContract.Node arm:operands) {
                Probe child=arm.probe;
                if (child!=null && (child.limit!=null || child.distinct || !child.operands.isEmpty())) byArm=false;
            }
            if (!byArm) {
                Constants result=read(outer,depth,true);
                return result==null?Condition.Truth.UNRESOLVED:pagePresence(result.total,result.total);
            }
            long least=0,most=0;
            for (QueryContract.Node arm:operands) {
                if (!outer.spend(1)) return Condition.Truth.UNRESOLVED;
                long low=arm.minimumRows,high=arm.resultRows;
                if (arm.probe!=null) {
                    if (offset) {
                        Constants input=arm.probe.read(outer,depth+1,true);
                        if (input!=null) low=high=input.total;
                    } else {
                        Condition.Truth found=arm.probe.presence(outer,depth+1);
                        if (found==Condition.Truth.TRUE) low=high=1;
                        else if (found==Condition.Truth.FALSE) low=high=0;
                    }
                }
                if (outer.unsafeScalar()) return Condition.Truth.UNRESOLVED;
                least=offset?add(least,low):Math.max(least,low);
                most=most==UNKNOWN || high==UNKNOWN?UNKNOWN:add(most,high);
            }
            return pagePresence(least,most);
        }

        private Condition.Truth pagePresence(long least,long most) {
            if (most==0) return Condition.Truth.FALSE;
            if (limit!=null) {
                if (most!=UNKNOWN && most<=limit.offset || limit.count!=null && limit.count==0)
                    return Condition.Truth.FALSE;
                if (least<=limit.maxOffset || limit.minCount!=null && limit.minCount==0)
                    return Condition.Truth.UNRESOLVED;
            }
            return least>0?Condition.Truth.TRUE:Condition.Truth.UNRESOLVED;
        }

        Scalar scalar(Evaluation outer,int depth) {
            if (columns.size()!=1) return null;
            Constants result=read(outer,depth,false);
            // Multiple copies cause a cardinality error even if the projected numbers are equal.
            if (result==null) return null;
            if (result.total>1) {
                outer.root.cardinalityError=true;
                return null;
            }
            if (result.isEmpty()) return Scalar.sqlNull(columns.get(0).type());
            if (!result.singleColumn() || result.copies.size()!=1) return null;
            return Evaluation.exact(columns.get(0).type(),result.copies.keySet().iterator().next().get(0));
        }

        private Constants read(Evaluation outer,int depth,boolean exists) {
            if (depth>96 || outer.nesting>=32 || !outer.spend(1)) return null;
            if (!operands.isEmpty()) {
                // Parentheses and set operators do not introduce a new SQL binding scope.
                // Evaluate every arm against the same outer tuple before applying the page.
                Constants result=null;
                for (int i=0;i<operands.size();i++) {
                    QueryContract.Node arm=operands.get(i);
                    Constants part=arm.probe==null?Constants.read(arm):arm.probe.read(outer,depth+1,false);
                    if (part==null) return null;
                    int tuples=part.copies.size()+(result==null?0:result.copies.size());
                    if (!outer.spend(1+tuples*Math.max(1,columns.size()))) return null;
                    result=i==0?part:result.combine(part,operators.get(i-1));
                    if (result==null) return null;
                }
                return exists?result:page(result);
            }
            Evaluation inner=new Evaluation(this,outer);
            Constants joined=deferred==null?rows:Constants.join(deferred,graph,false,inner);
            if (joined==null) return null;
            Constants input=joined.filter(inner,predicate);
            if (input==null) return null;
            // DISTINCT affects presence only when rows can be skipped.
            boolean presenceOnly=exists && (!distinct || limit==null || limit.maxOffset==0);
            if (presenceOnly && grouping==null) return input;
            Constants projected=input.project(presenceOnly?Collections.emptyList():columns,grouping,
                    distinct && !presenceOnly,inner,presenceOnly?Collections.emptyList():windows,null);
            return exists?projected:page(projected);
        }

        private Constants page(Constants projected) {
            if (projected==null || limit==null) return projected;
            return projected.limit(limit,ordering);
        }
    }

    /** Bounded multiset proof for closed numeric projections. Keys never replace result values. */
    // Two operands must come from the same row. Empty evidence means unknown,
    // while an observed SQL NULL is carried by a typed Scalar.sqlNull.
    static final class Operands {
        final Scalar left,right;
        Operands(Scalar left,Scalar right) { this.left=left; this.right=right; }
    }

    static final class NumericInputs {
        private final Evaluation evaluation=new Evaluation();
        private final Constants rows;
        private NumericInputs(Constants rows,RelationScope scope) {
            this.rows=rows;
            evaluation.arithmeticRows=new IdentityHashMap<>();
            for (RelationScope.Binding binding:scope.bindings) evaluation.append(binding.relation);
        }
        static NumericInputs of(RelationScope scope,QueryContract graph) {
            if (scope==null || scope.bindings.isEmpty()) return null;
            return bounded(scope,Constants.join(scope,graph,true));
        }
        static NumericInputs bounded(RelationScope scope,Constants rows) {
            if (rows==null || rows.copies.isEmpty() || rows.copies.size()>64) return null;
            return new NumericInputs(rows,scope);
        }
        Constants exactJoin(RelationScope scope) {
            for (RelationScope.Binding binding:scope.bindings)
                if (binding.lateral || binding.kind!=QueryContract.JoinKind.FROM && binding.kind!=QueryContract.JoinKind.CROSS) return null;
            return rows;
        }
        // Refine only after every input row was evaluated. Never publish a prefix.
        List<TypedValue> choices(List<Condition> guards,List<TypedValue> arms,SqlType type) {
            if (evaluation.remaining<=0) return Collections.emptyList();
            if (type.integer!=null || type.family==SqlType.Family.EXACT_DECIMAL)
                return collect(e->e.choice(guards,arms,type,0));
            // Numeric predicates can select a text or civil-time arm. Preserve its
            // own domain and provenance without materializing a numeric surrogate.
            if (guards==null || guards.size()+1!=arms.size()) return Collections.emptyList();
            return selectArms(guards,arms,null);
        }

        // Restrict later choices only to tuples that could pass through every
        // earlier fallback operand. Keep complete arguments for verification.
        List<TypedValue> fallbackInputs(List<TypedValue> inputs) {
            if (evaluation.remaining<=0 || evaluation.unsafeScalar()) return inputs;
            BitSet pending=new BitSet();
            pending.set(0,rows.copies.size());
            List<TypedValue> result=null;
            for (int i=0;i<inputs.size() && !pending.isEmpty();i++) {
                TypedValue input=inputs.get(i);
                if (input instanceof CaseValue && input.safeToRepeat()) {
                    CaseValue branch=(CaseValue)input;
                    List<TypedValue> choices=selectArms(branch.guards,branch.results,pending);
                    if (choices.isEmpty()) return inputs;
                    if (result==null) result=new ArrayList<>(inputs);
                    result.set(i,branch.restrictedTo(choices));
                } else if (input.nullability()==TypedValue.Nullability.NOT_NULL) break;
            }
            return result==null?inputs:Collections.unmodifiableList(result);
        }

        private List<TypedValue> selectArms(List<Condition> guards,List<TypedValue> arms,BitSet pending) {
            if (guards.size()+1!=arms.size()) return Collections.emptyList();
            BitSet selected=new BitSet(),current=pending==null?selected:new BitSet();
            int index=-1;
            for (List<BigDecimal> row:rows.copies.keySet()) {
                index++;
                if (pending!=null) {
                    if (!pending.get(index)) continue;
                    current.clear();
                }
                if (!evaluation.select(row) || !evaluation.possibleArms(guards,0,current))
                    return Collections.emptyList();
                if (pending==null) continue;
                if (current.isEmpty()) return Collections.emptyList();
                selected.or(current);
                boolean nullable=false;
                for (int arm=current.nextSetBit(0);arm>=0;arm=current.nextSetBit(arm+1))
                    if (arms.get(arm).nullability()!=TypedValue.Nullability.NOT_NULL) { nullable=true; break; }
                if (!nullable) pending.clear(index);
            }
            List<TypedValue> possible=new ArrayList<>(selected.cardinality());
            for (int i=selected.nextSetBit(0);i>=0;i=selected.nextSetBit(i+1)) possible.add(arms.get(i));
            return Collections.unmodifiableList(possible);
        }

        List<TypedValue> extremes(Extremes operation,SqlType type) {
            return collect(e->e.extreme(operation,type,0));
        }

        private List<TypedValue> collect(java.util.function.Function<Evaluation,Scalar> evaluate) {
            List<TypedValue> results=new ArrayList<>(rows.copies.size());
            for (List<BigDecimal> row:rows.copies.keySet()) {
                if (!evaluation.select(row)) return Collections.emptyList();
                Scalar chosen=evaluate.apply(evaluation);
                if (chosen==null) return Collections.emptyList();
                results.add(chosen);
            }
            return Collections.unmodifiableList(results);
        }

        List<Operands> pairs(TypedValue left,TypedValue right) {
            if (!left.safeToRepeat() || !right.safeToRepeat()) return Collections.emptyList();
            return evaluate(e->e.value(left,0),e->e.value(right,0));
        }
        List<Operands> pairs(ArithmeticValue.Node left,ArithmeticValue.Node right) {
            if (!left.repeatable || !right.repeatable) return Collections.emptyList();
            return evaluate(e->e.arithmetic(left,0),e->e.arithmetic(right,0));
        }
        private List<Operands> evaluate(java.util.function.Function<Evaluation,Scalar> left,
                                        java.util.function.Function<Evaluation,Scalar> right) {
            if (evaluation.remaining<=0) return Collections.emptyList();
            List<Operands> pairs=new ArrayList<>(rows.copies.size());
            for (List<BigDecimal> row:rows.copies.keySet()) {
                if (!evaluation.select(row)) return Collections.emptyList();
                Scalar a=left.apply(evaluation);
                if (a==null) return Collections.emptyList();
                Scalar b=right.apply(evaluation);
                if (b==null) return Collections.emptyList();
                pairs.add(new Operands(a,b));
            }
            return pairs;
        }
    }

    static final class Constants {
        private final Map<List<BigDecimal>,Integer> copies=new HashMap<>();
        // An empty set has no observed shape. A single zero-column row
        // represents the input of SELECT without FROM, never a NULL cell.
        private int width=-1;
        private int total;

        private static Constants singletonInput() {
            Constants result=new Constants();
            result.addCopies(Collections.emptyList(),1);
            return result;
        }

        Constants selectPositions(int[] positions,boolean distinct) {
            if (positions.length>64) return null;
            Constants result=new Constants();
            for (Map.Entry<List<BigDecimal>,Integer> entry:copies.entrySet()) {
                List<BigDecimal> row=new ArrayList<>(positions.length);
                for (int index:positions) {
                    if (index<0 || index>=entry.getKey().size()) return null;
                    row.add(entry.getKey().get(index));
                }
                if (distinct && result.copies.containsKey(row)) continue;
                if (!result.addCopies(row,distinct?1:entry.getValue())) return null;
            }
            return result;
        }

        static Constants repeatedRow(List<BigDecimal> values,long count) {
            if (count<0 || count>256 || values.size()>64) return null;
            Constants rows=new Constants();
            if (count>0) {
                List<BigDecimal> key=new ArrayList<>(values.size());
                for (BigDecimal value:values) key.add(value==null?null:value.stripTrailingZeros());
                rows.addCopies(key,(int)count);
            }
            return rows;
        }

        static Constants recursive(RecursiveWalk walk) {
            if (walk.rows>256 || walk.seeds.size()>64) return null;
            Constants result=new Constants();
            BigInteger[] values=walk.seeds.toArray(new BigInteger[0]);
            for (int i=0;i<walk.rows;i++) {
                if (i>0) values=walk.advance(values);
                List<BigDecimal> key=new ArrayList<>(walk.seeds.size());
                for (int col=0;col<walk.seeds.size();col++)
                    key.add(new BigDecimal(values[col]).stripTrailingZeros());
                if (!result.addCopies(key,1)) return null;
            }
            return result;
        }

        static Constants read(QueryContract.Node node) {
            if (node.resultRows==0) return new Constants();
            if (node.constants!=null) return node.constants;
            if (node.kind!=QueryContract.Kind.BLOCK || node.minimumRows!=node.resultRows ||
                    node.resultRows<1 || node.resultRows>256 || node.columns.size()>64) return null;
            List<BigDecimal> key=new ArrayList<>(node.columns.size());
            for (QueryContract.Column column:node.columns) {
                SqlType type=column.type();
                if (type==null || type.integer==null && type.family!=SqlType.Family.EXACT_DECIMAL) return null;
                BigDecimal n=null;
                if (column.nullability!=TypedValue.Nullability.NULL_ONLY) {
                    if (column.nullability!=TypedValue.Nullability.NOT_NULL || column.range==null) return null;
                    n=column.range.exact();
                    if (n==null) return null;
                }
                key.add(n==null?null:n.stripTrailingZeros());
            }
            Constants result=new Constants();
            return result.addCopies(key,(int)node.resultRows)?result:null;
        }

        /** Bind lateral inputs once per distinct left tuple within the multiset proof budget. */
        // Projection analysis precedes ON parsing. For operand bounds include every
        // possible match and every possible outer NULL extension. Never report these
        // as actual output rows of a conditioned join.
        static Constants join(RelationScope scope,QueryContract graph,boolean possible) {
            return join(scope,graph,possible,new Evaluation());
        }

        private static Constants join(RelationScope scope,QueryContract graph,boolean possible,Evaluation evaluation) {
            Constants rows=null,prefix=null;
            int probes=16384,prefixWidth=0;
            for (RelationScope.Binding binding:scope.bindings) {
                if (binding.startsGroup()) {
                    prefix=rows;
                    prefixWidth=evaluation.width;
                }
                if (binding.sourceQuery<0 || binding.sourceQuery>=graph.nodes.size() || binding.relation==null ||
                        !binding.relation.orderedFields || binding.relation.fields.isEmpty()) return null;
                QueryContract.Node source=graph.nodes.get(binding.sourceQuery);
                Probe dependent=binding.lateral?source.probe:null;
                if (binding.lateral && (rows==null || binding.kind==QueryContract.JoinKind.RIGHT ||
                        binding.kind==QueryContract.JoinKind.FULL)) return null;
                Constants right=dependent==null?read(source):null;
                if (dependent==null && right==null) return null;
                int leftWidth=evaluation.width;
                evaluation.append(binding.relation);
                if (evaluation.width>64) return null;
                if (rows==null) {
                    if (binding.kind!=QueryContract.JoinKind.FROM) return null;
                    rows=right;
                    continue;
                }
                if (!possible && !binding.lateral && binding.condition==null && binding.kind!=QueryContract.JoinKind.CROSS) return null;
                boolean keepLeft=binding.kind==QueryContract.JoinKind.LEFT || binding.kind==QueryContract.JoinKind.FULL;
                boolean keepRight=binding.kind==QueryContract.JoinKind.RIGHT || binding.kind==QueryContract.JoinKind.FULL;
                Set<List<BigDecimal>> matched=new HashSet<>();
                Constants joined=new Constants();
                for (Map.Entry<List<BigDecimal>,Integer> left:rows.copies.entrySet()) {
                    if (left.getKey().size()!=leftWidth) return null;
                    if (dependent!=null) {
                        // The right block sees only the preceding bindings. Its own fields
                        // are never accessible through the outer row.
                        evaluation.row=left.getKey();
                        right=dependent.read(evaluation,0,false);
                        if (right==null) return null;
                    }
                    boolean found=false;
                    for (Map.Entry<List<BigDecimal>,Integer> row:right.copies.entrySet()) {
                        if (--probes<0 || !evaluation.spend(1)) return null;
                        List<BigDecimal> combined=concatenate(left.getKey(),row.getKey());
                        if (!evaluation.select(combined)) return null;
                        Condition.Truth match=possible?Condition.Truth.TRUE:evaluation.match(binding.condition,0);
                        if (match==Condition.Truth.UNRESOLVED) return null;
                        if (match!=Condition.Truth.TRUE) continue;
                        found=!possible;
                        if (keepRight && !possible) matched.add(row.getKey());
                        if (!joined.addCopies(combined,left.getValue()*row.getValue())) return null;
                    }
                    if (keepLeft && !found && !joined.addCopies(concatenate(left.getKey(),
                            Collections.nCopies(evaluation.width-leftWidth,null)),left.getValue())) return null;
                }
                if (keepRight) for (Map.Entry<List<BigDecimal>,Integer> row:right.copies.entrySet()) {
                    if (row.getKey().size()!=evaluation.width-leftWidth) return null;
                    if (matched.contains(row.getKey())) continue;
                    // ON cannot see the comma prefix. An unmatched right tuple
                    // must be emitted once per prefix copy, even for an empty
                    // local left input, and never for an empty prefix.
                    List<BigDecimal> padded=concatenate(Collections.nCopies(leftWidth-prefixWidth,null),row.getKey());
                    if (prefix==null) {
                        if (!joined.addCopies(padded,row.getValue())) return null;
                    } else for (Map.Entry<List<BigDecimal>,Integer> prior:prefix.copies.entrySet()) {
                        if (--probes<0 || !evaluation.spend(1) || prior.getKey().size()!=prefixWidth ||
                                !joined.addCopies(concatenate(prior.getKey(),padded),prior.getValue()*row.getValue()))
                            return null;
                    }
                }
                rows=joined;
            }
            return rows;
        }

        Constants filter(RelationScope scope,Condition predicate) {
            if (predicate==null) return this;
            Evaluation evaluation=new Evaluation();
            for (RelationScope.Binding binding:scope.bindings) evaluation.append(binding.relation);
            return filter(evaluation,predicate);
        }

        private Constants filter(Evaluation evaluation,Condition predicate) {
            if (predicate==null) return this;
            Constants selected=new Constants();
            for (Map.Entry<List<BigDecimal>,Integer> row:copies.entrySet()) {
                if (!evaluation.select(row.getKey())) return null;
                Condition.Truth match=evaluation.match(predicate,0);
                if (match==Condition.Truth.UNRESOLVED) return null;
                if (match==Condition.Truth.TRUE && !selected.addCopies(row.getKey(),row.getValue())) return null;
            }
            return selected;
        }

        private static List<BigDecimal> concatenate(List<BigDecimal> left,List<BigDecimal> right) {
            List<BigDecimal> result=new ArrayList<>(left.size()+right.size());
            result.addAll(left);
            result.addAll(right);
            return result;
        }

        private boolean addCopies(List<BigDecimal> key,int count) {
            if (count<1 || count>256-total || width>=0 && width!=key.size()) return false;
            width=key.size();
            copies.merge(key,count,Integer::sum);
            total+=count;
            return true;
        }

        static void project(ProjectionContract block,QueryContract.Node node) {
            Constants input=block.inputConstants;
            if (input==null || block.columns.size()>64) return;
            List<QueryContract.Column> numeric=new ArrayList<>(block.columns.size());
            BitSet positions=new BitSet();
            for (int i=0;i<block.columns.size();i++) {
                QueryContract.Column column=block.columns.get(i);
                SqlType type=column.type();
                if (type==null || type.integer==null && type.family!=SqlType.Family.EXACT_DECIMAL) continue;
                if (block.grouping!=null && block.grouping.extended && column.value instanceof WindowValue) return;
                positions.set(i);
                numeric.add(column);
            }
            boolean complete=numeric.size()==block.columns.size();
            if (!complete && numeric.isEmpty()) return;
            Evaluation evaluation=new Evaluation();
            for (RelationScope.Binding binding:block.relations.bindings) evaluation.append(binding.relation);
            Collection<WindowValue> windows=block.expressions.windows.values();
            if (!complete && !windows.isEmpty()) {
                // A text or civil window has its own typed proof. Evaluating it
                // as BigDecimal would erase independently known numeric ranks.
                List<WindowValue> selected=new ArrayList<>();
                for (WindowValue window:windows) {
                    SqlType domain=window.type();
                    if (domain!=null && (domain.integer!=null || domain.family==SqlType.Family.EXACT_DECIMAL))
                        selected.add(window);
                }
                windows=selected;
            }
            ProjectionEvidence evidence=new ProjectionEvidence(numeric.size());
            Constants result=input.project(numeric,block.grouping,complete && block.distinct,evaluation,windows,evidence);
            if (result==null || evaluation.unsafeScalar() || evaluation.remaining==0) return;
            if (complete && evidence.complete) node.constants=result;
            if (!evidence.observed) return;
            // Per-column domains survive unknown siblings. Only complete tuples
            // can prove DISTINCT, joins, multiplicity, scalar reads or paging.
            List<QueryContract.Column> fields=new ArrayList<>(block.columns);
            int ordinal=0;
            for (int i=positions.nextSetBit(0);i>=0;i=positions.nextSetBit(i+1))
                fields.set(i,evidence.refine(ordinal++,fields.get(i)));
            node.columns=Collections.unmodifiableList(fields);
        }

        private static final class ProjectionEvidence {
            final NumericRange.Outcomes[] domains;
            boolean complete=true,observed;
            ProjectionEvidence(int width) {
                domains=new NumericRange.Outcomes[width];
                Arrays.setAll(domains,i->new NumericRange.Outcomes());
            }
            void unknown(int index) {
                complete=false;
                domains[index]=null;
            }
            void observe(int index,BigDecimal number) {
                observed=true;
                NumericRange.Outcomes domain=domains[index];
                if (domain==null) return;
                if (number==null) domain.addNull();
                else domain.add(NumericRange.point(number));
            }
            QueryContract.Column refine(int index,QueryContract.Column column) {
                NumericRange.Outcomes domain=domains[index];
                if (domain==null || !observed) return column;
                return new QueryContract.Column(column.value,column.label,column.labelSpan,
                        domain.observedNullability(),column.rowConstant,domain.domain(column.type()));
            }
        }

        private Constants project(List<QueryContract.Column> columns,GroupingContract grouping,boolean distinct,
                                  Evaluation evaluation,Collection<WindowValue> windows,ProjectionEvidence evidence) {
            Constants output=new Constants();
            if (grouping==null) {
                for (WindowValue window:windows) if (!evaluateWindow(window,evaluation)) return null;
                for (Map.Entry<List<BigDecimal>,Integer> row:copies.entrySet()) {
                    if (!evaluation.select(row.getKey()) || !output.emit(columns,distinct,evaluation,row.getValue(),evidence)) return null;
                }
            } else {
                if (!windows.isEmpty() && (grouping.extended || grouping.sets.size()!=1)) return null;
                if (grouping.sets.size()>256 || (long)grouping.sets.size()*total>16384) return null;
                for (List<Scalar> keys:grouping.sets) {
                    if (!evaluation.spend(1)) return null;
                    evaluation.members=null;
                    evaluation.omitted=Collections.emptySet();
                    Map<List<BigDecimal>,Constants> groups=new HashMap<>();
                    if (keys.isEmpty()) groups.put(Collections.emptyList(),new Constants());
                    for (Map.Entry<List<BigDecimal>,Integer> row:copies.entrySet()) {
                        if (!evaluation.select(row.getKey())) return null;
                        List<BigDecimal> key=evaluation.key(keys);
                        if (key==null) return null;
                        if (!groups.computeIfAbsent(key,k->new Constants()).addCopies(row.getKey(),row.getValue())) return null;
                    }
                    evaluation.omitted=new HashSet<>(grouping.keys);
                    evaluation.omitted.removeAll(keys);
                    // Window ordering sees one row per surviving group. Keep the
                    // original members for sibling aggregates evaluated at projection.
                    Constants admitted=windows.isEmpty()?null:new Constants();
                    Map<List<BigDecimal>,Constants> members=windows.isEmpty()?Collections.emptyMap():new HashMap<>();
                    for (Constants group:groups.values()) {
                        evaluation.members=group;
                        List<BigDecimal> representative=group.isEmpty()?Collections.nCopies(evaluation.width,null):
                                group.copies.keySet().iterator().next();
                        if (!evaluation.select(representative)) return null;
                        Condition.Truth match=evaluation.match(grouping.having,0);
                        if (match==Condition.Truth.UNRESOLVED) return null;
                        if (match!=Condition.Truth.TRUE) continue;
                        if (admitted==null) {
                            if (!output.emit(columns,distinct,evaluation,1,evidence)) return null;
                        } else if (!admitted.addCopies(representative,1) || members.put(representative,group)!=null)
                            return null;
                    }
                    if (admitted!=null) {
                        evaluation.members=null;
                        for (WindowValue window:windows) if (!admitted.evaluateWindow(window,evaluation)) return null;
                        for (Map.Entry<List<BigDecimal>,Constants> entry:members.entrySet()) {
                            evaluation.members=entry.getValue();
                            if (!evaluation.select(entry.getKey()) || !output.emit(columns,distinct,evaluation,1,evidence)) return null;
                        }
                    }
                }
            }
            return output;
        }

        private boolean emit(List<QueryContract.Column> columns,boolean distinct,Evaluation evaluation,int count,
                             ProjectionEvidence evidence) {
            List<BigDecimal> key=new ArrayList<>(columns.size());
            for (int i=0;i<columns.size();i++) {
                Scalar field=evaluation.value(columns.get(i).value,0);
                if (field==null) {
                    // Correlated probes require all values. Never encode missing
                    // evidence as SQL NULL, even in a temporary tuple.
                    if (evidence==null || evaluation.unsafeScalar() || evaluation.root.remaining==0) return false;
                    evidence.unknown(i);
                    continue;
                }
                BigDecimal value=field.value==null?null:field.value.stripTrailingZeros();
                if (evidence!=null) evidence.observe(i,value);
                key.add(value);
            }
            if (evidence!=null && !evidence.complete) return true;
            if (distinct && copies.containsKey(key)) return true;
            return addCopies(key,distinct?1:count);
        }

        private static int compare(List<BigDecimal> left,List<BigDecimal> right,List<OrderKey> order) {
            int i=0;
            for (OrderKey key:order) {
                int index=key.column<0?i:key.column-1;
                i++;
                BigDecimal a=left.get(index),b=right.get(index);
                if (a==b) continue;
                if (a==null || b==null) return (a==null)==(key.nulls==OrderKey.Nulls.FIRST)?-1:1;
                int cmp=a.compareTo(b);
                if (cmp!=0) return key.ascending?cmp:-cmp;
            }
            return 0;
        }

        boolean uniqueKeys(RelationScope scope,List<Scalar> fields) {
            if (!unique()) return false;
            Evaluation evaluation=new Evaluation();
            for (RelationScope.Binding binding:scope.bindings) evaluation.append(binding.relation);
            Set<List<BigDecimal>> seen=new HashSet<>();
            for (List<BigDecimal> row:copies.keySet()) {
                if (!evaluation.select(row)) return false;
                List<BigDecimal> key=evaluation.key(fields);
                if (key==null || !seen.add(key)) return false;
            }
            return true;
        }

        // Keep physical copies for ROWS offsets and treat equal ORDER keys as one RANGE peer group.
        private boolean evaluateWindow(WindowValue window,Evaluation evaluation) {
            Map<List<BigDecimal>,List<List<BigDecimal>>> partitions=new HashMap<>();
            Map<List<BigDecimal>,List<BigDecimal>> order=new HashMap<>();
            List<Scalar> fields=new ArrayList<>();
            for (OrderKey key:window.order) {
                if (key.expression==null || key.column>=0) return false;
                fields.add(key.expression);
            }
            for (Map.Entry<List<BigDecimal>,Integer> entry:copies.entrySet()) {
                List<BigDecimal> row=entry.getKey();
                if (!evaluation.select(row)) return false;
                List<BigDecimal> partition=evaluation.key(window.partitions);
                List<BigDecimal> sort=evaluation.key(fields);
                if (partition==null || sort==null) return false;
                order.put(row,sort);
                partitions.computeIfAbsent(partition,k->new ArrayList<>()).addAll(Collections.nCopies(entry.getValue(),row));
            }
            Map<List<BigDecimal>,Scalar> results=new HashMap<>();
            Comparator<List<BigDecimal>> comparator=(a,b)->compare(order.get(a),order.get(b),window.order);
            for (List<List<BigDecimal>> rows:partitions.values()) {
                if (!window.order.isEmpty()) {
                    if (!knownPlacement(rows,window.order,order::get,true)) return false;
                    rows.sort(comparator);
                }
                // Full-frame aggregates have one contributor set across all
                // peer groups. Keep the result local to this partition.
                boolean whole=window.aggregate!=null && window.frame.entirePartition();
                int rank=0;
                for (int first=0,after;first<rows.size();first=after) {
                    after=whole || window.order.isEmpty()?rows.size():first+1;
                    while (after<rows.size() && comparator.compare(rows.get(first),rows.get(after))==0) after++;
                    rank++;
                    // Keep duplicate rows in the aggregate but evaluate identical frames only once.
                    boolean shared=window.aggregate!=null && window.frame.sharedByPeers();
                    Scalar result=null;
                    for (int i=first;i<after;i++) {
                        if (!shared || i==first) result=windowResult(window,evaluation,rows,order,i,first,after,rank);
                        if (result==null) return false;
                        Scalar prior=results.put(rows.get(i),result);
                        if (prior!=null && !prior.same(result)) return false;
                    }
                }
            }
            evaluation.windows.put(window,results);
            return true;
        }

        // Rows have already been sorted in the declared direction. Find the
        // first inclusive or first excluded key, keeping all peers together.
        private static int distanceBoundary(List<List<BigDecimal>> rows,Map<List<BigDecimal>,List<BigDecimal>> order,
                                            int position,long distance,boolean ascending,boolean upper) {
            if (distance==Long.MIN_VALUE) return 0;
            if (distance==Long.MAX_VALUE) return rows.size();
            BigDecimal center=order.get(rows.get(position)).get(0);
            if (center==null) return -1;
            BigDecimal limit=center.add(BigDecimal.valueOf(ascending?distance:-distance));
            int low=0,high=rows.size();
            while (low<high) {
                int mid=(low+high)>>>1;
                BigDecimal key=order.get(rows.get(mid)).get(0);
                if (key==null) return -1;
                int cmp=ascending?key.compareTo(limit):limit.compareTo(key);
                if (cmp<0 || upper && cmp==0) low=mid+1;
                else high=mid;
            }
            return low;
        }

        private static Scalar windowResult(WindowValue window,Evaluation evaluation,List<List<BigDecimal>> rows,
                                           Map<List<BigDecimal>,List<BigDecimal>> order,
                                           int position,int first,int after,int rank) {
            SqlType type=window.type();
            int size=rows.size();
            long target;
            switch (window.operation) {
                case ROW_NUMBER: return Evaluation.exact(type,BigDecimal.valueOf(position+1));
                case RANK: return Evaluation.exact(type,BigDecimal.valueOf(first+1));
                case DENSE_RANK: return Evaluation.exact(type,BigDecimal.valueOf(rank));
                case LEAD: target=(long)position+window.offset; break;
                case LAG: target=(long)position-window.offset; break;
                default:
                    int lo,hi;
                    if (window.frame.valueDistance()) {
                        if (window.order.size()!=1 || !evaluation.spend(2*(32-Integer.numberOfLeadingZeros(size)))) return null;
                        boolean ascending=window.order.get(0).ascending;
                        lo=distanceBoundary(rows,order,position,window.frame.start,ascending,false);
                        hi=distanceBoundary(rows,order,position,window.frame.end,ascending,true);
                        if (lo<0 || hi<lo) return null;
                    } else {
                        lo=window.frame.first(position,first,size);
                        hi=window.frame.after(position,after,size);
                    }
                    if (window.aggregate!=null) {
                        Constants frame=new Constants();
                        for (int i=lo;i<hi;i++) {
                            if (!evaluation.spend(1) || !frame.addCopies(rows.get(i),1)) return null;
                        }
                        return frame.aggregate(window.aggregate,evaluation);
                    }
                    if (lo>=hi) return Scalar.sqlNull(type);
                    target=window.operation==WindowValue.Operation.FIRST_VALUE?lo:hi-1;
            }
            boolean outside=target<0 || target>=size;
            if (outside && window.fallback==null) return Scalar.sqlNull(type);
            if (!evaluation.select(rows.get(outside?position:(int)target))) return null;
            Scalar result=evaluation.value(outside?window.fallback:window.input,0);
            return result==null?null:Evaluation.exact(type,result.value);
        }

        // Projected rows use SQL ordinals. Window keys have already been
        // packed in sort order. Validate their layout before comparing tuples.
        private static boolean knownPlacement(Collection<List<BigDecimal>> rows,List<OrderKey> order,
                java.util.function.Function<List<BigDecimal>,List<BigDecimal>> extract,boolean packed) {
            if (order==null || order.isEmpty()) return false;
            for (OrderKey key:order) if (key==null || key.nulls==null || !packed && key.column<1) return false;
            if (rows.isEmpty()) return true;
            List<BigDecimal> first=extract.apply(rows.iterator().next());
            if (first==null || packed && first.size()!=order.size()) return false;
            BitSet uniform=new BitSet();
            for (int k=0;k<order.size();k++) {
                OrderKey key=order.get(k);
                int index=packed?k:key.column-1;
                if (index<0 || index>=first.size()) return false;
                if (key.nulls==OrderKey.Nulls.IRRELEVANT) uniform.set(index);
            }
            // An all-NULL key forms one peer group. Mixed nullness requires
            // an actual placement rule, never a comparator default.
            for (List<BigDecimal> row:rows) {
                List<BigDecimal> values=extract.apply(row);
                if (values==null || values.size()!=first.size()) return false;
                for (int k=uniform.nextSetBit(0);k>=0;k=uniform.nextSetBit(k+1))
                    if ((values.get(k)==null)!=(first.get(k)==null)) return false;
            }
            return true;
        }

        private boolean projectedOrder(List<OrderKey> order) {
            return knownPlacement(copies.keySet(),order,java.util.function.Function.identity(),false);
        }

        boolean uniqueOrder(List<OrderKey> order) {
            if (!unique() || !projectedOrder(order)) return false;
            Set<List<BigDecimal>> seen=new HashSet<>();
            for (List<BigDecimal> row:copies.keySet()) {
                List<BigDecimal> key=new ArrayList<>(order.size());
                for (OrderKey sort:order) key.add(row.get(sort.column-1));
                if (!seen.add(key)) return false;
            }
            return true;
        }

        // A page is deterministic if neither cut splits distinguishable rows tied on every sort key.
        boolean stablePage(RowLimit limit,List<OrderKey> order) {
            return safeCuts(limit,order,false);
        }

        // Removing WITH TIES requires preserving multiplicity even when all
        // copies of a boundary tuple have identical projected values.
        boolean endsBetweenPeers(RowLimit limit,List<OrderKey> order) {
            return safeCuts(limit,order,true);
        }

        private boolean safeCuts(RowLimit limit,List<OrderKey> order,boolean checkTies) {
            if (limit==null || !projectedOrder(order)) return false;
            if (limit.offset>=total) return true;
            boolean skipOnly=limit.count==null || limit.extendTies && !checkTies;
            if (limit.maxOffset==0 && (skipOnly || limit.minCount>=total)) return true;
            return safeCuts(limit,order,checkTies,sortedRows(order));
        }

        private List<List<BigDecimal>> sortedRows(List<OrderKey> order) {
            List<List<BigDecimal>> sorted=new ArrayList<>(copies.keySet());
            sorted.sort((a,b)->compare(a,b,order));
            return sorted;
        }

        private boolean safeCuts(RowLimit limit,List<OrderKey> order,boolean checkTies,List<List<BigDecimal>> sorted) {
            long end=limit.count==null || limit.extendTies && !checkTies?
                    limit.maxOffset:(long)limit.maxOffset+limit.count;
            int position=0;
            for (int i=0;i<sorted.size();) {
                int first=i;
                int start=position;
                do {
                    position+=copies.get(sorted.get(i++));
                } while (i<sorted.size() && compare(sorted.get(first),sorted.get(i),order)==0);
                if (checkTies?limit.endInside((long)start+1,(long)position-1):
                        i-first>1 && limit.cutsPeers(start,position)) return false;
                if (position>=end) break;
            }
            return true;
        }

        Constants limit(RowLimit limit,List<OrderKey> order) {
            return limit(limit,order,null);
        }

        private int pageEnd(int offset,Integer count,int[] peers) {
            if (count==null || count>=total-offset) return total;
            int end=offset+count;
            return peers==null || count==0?end:peers[end-1];
        }

        private Constants limit(RowLimit limit,List<OrderKey> order,QueryContract.Node owner) {
            if (total<=limit.offset || limit.count!=null && limit.count==0) return new Constants();
            if (limit.maxOffset==0 && (limit.minCount==null || limit.minCount>=total)) return this;
            if (order.isEmpty() || !projectedOrder(order)) return null;
            // Correlated probes are ordered only after substituting the outer row.
            List<List<BigDecimal>> rows=sortedRows(order);
            if (owner==null && (!limit.extendTies || limit.maxOffset>0) && !safeCuts(limit,order,false,rows)) return null;
            // The closed model has at most 256 rows. Index physical positions,
            // never the (possibly much larger) driver parameter interval.
            int[] peers=limit.extendTies?new int[total]:null;
            int first=0,position=0,firstTupleEnd=0;
            for (int i=0;i<rows.size();i++) {
                position+=copies.get(rows.get(i));
                if (firstTupleEnd==0 && position>limit.offset) firstTupleEnd=position;
                if (peers!=null && (i+1==rows.size() || compare(rows.get(i),rows.get(i+1),order)!=0)) {
                    Arrays.fill(peers,first,position,position);
                    first=position;
                }
            }
            int end=pageEnd(limit.offset,limit.minCount,peers);
            if (limit.variable()) {
                int low=end-limit.offset,high=low;
                for (int offset=limit.offset;offset<=Math.min(limit.maxOffset,total);offset++) {
                    if (!limit.skips(offset)) continue;
                    low=Math.min(low,pageEnd(offset,limit.minCount,peers)-offset);
                    high=Math.max(high,pageEnd(offset,limit.count,peers)-offset);
                }
                if (limit.maxOffset>=total) low=0;
                // Equal cardinality alone cannot prove identical contents.
                // A moving start may only slide within copies of one tuple.
                if (low!=high || limit.maxOffset!=limit.offset && (long)limit.maxOffset+high>firstTupleEnd) {
                    if (owner!=null) {
                        owner.minimumRows=low;
                        owner.resultRows=high;
                    }
                    return null;
                }
            }
            Constants result=new Constants();
            position=0;
            for (List<BigDecimal> row:rows) {
                int next=position+copies.get(row);
                int retained=Math.min(end,next)-Math.max(position,limit.offset);
                if (retained>0 && !result.addCopies(row,retained)) return null;
                position=next;
                if (position>=end) break;
            }
            return result;
        }

        int size() { return total; }
        boolean isEmpty() { return total==0; }

        boolean unique() { return total==copies.size(); }

        // Rows are canonical exact numeric tuples. List equality includes the
        // positions of SQL NULLs, as required for set membership.
        boolean disjoint(Constants other) {
            return other!=null && Collections.disjoint(copies.keySet(),other.copies.keySet());
        }

        // Compare each output tuple, including SQL NULL. For subtraction
        // even a single surviving copy differs from DISTINCT when matched.
        boolean sameDistinctResult(Constants right,QueryContract.SetKind operation) {
            if (operation!=QueryContract.SetKind.INTERSECT_ALL && operation!=QueryContract.SetKind.DIFFERENCE_ALL)
                return false;
            for (Map.Entry<List<BigDecimal>,Integer> entry:copies.entrySet()) {
                int left=entry.getValue();
                if (left==1) continue;
                int matched=right.copies.getOrDefault(entry.getKey(),0);
                if (operation.intersection()?matched>1:matched<left) return false;
            }
            return true;
        }

        boolean sameRows(Constants other) {
            return other!=null && total==other.total && copies.equals(other.copies);
        }

        List<QueryContract.Column> refine(List<QueryContract.Column> columns) {
            if (copies.isEmpty()) return columns;
            ProjectionEvidence evidence=new ProjectionEvidence(columns.size());
            for (List<BigDecimal> row:copies.keySet()) {
                if (row.size()!=columns.size()) return columns;
                for (int i=0;i<columns.size();i++) evidence.observe(i,row.get(i));
            }
            List<QueryContract.Column> result=new ArrayList<>(columns.size());
            for (int i=0;i<columns.size();i++) result.add(evidence.refine(i,columns.get(i)));
            return Collections.unmodifiableList(result);
        }

        Constants combine(Constants right,QueryContract.SetKind op) {
            // Both inputs are independently bounded. Only UNION ALL is
            // guaranteed to emit their sum. Bound the actual output instead.
            if (width>=0 && right.width>=0 && width!=right.width) return null;
            if (op==QueryContract.SetKind.UNION_ALL && total+right.total>256) return null;
            Constants result=new Constants();
            if (op==QueryContract.SetKind.UNION || op==QueryContract.SetKind.UNION_ALL) {
                result.copies.putAll(copies);
                right.copies.forEach((key,count)->result.copies.merge(key,count,Integer::sum));
                if (op==QueryContract.SetKind.UNION) {
                    if (result.copies.size()>256) return null;
                    result.copies.replaceAll((key,count)->1);
                }
            } else {
                for (Map.Entry<List<BigDecimal>,Integer> entry:copies.entrySet()) {
                    int a=entry.getValue(),b=right.copies.getOrDefault(entry.getKey(),0);
                    int n=op.intersection()?Math.min(a,b):op.removesDuplicates()?(b==0?1:0):Math.max(0,a-b);
                    if (n>0) result.copies.put(entry.getKey(),op.removesDuplicates()?1:n);
                }
            }
            if (!result.copies.isEmpty()) result.width=width>=0?width:right.width;
            for (int count:result.copies.values()) result.total+=count;
            return result;
        }

        QueryContract.Column aggregate(QueryContract.Column column,RelationScope source) {
            AggregateValue aggregate=(AggregateValue)column.value;
            Evaluation evaluation=new Evaluation();
            for (RelationScope.Binding binding:source.bindings) evaluation.append(binding.relation);
            Scalar exact=aggregate(aggregate,evaluation);
            if (exact==null) return null;
            return new QueryContract.Column(aggregate,column.label,column.labelSpan,exact.nullability(),false,
                    exact.value==null?null:NumericRange.point(exact.value));
        }

        private Scalar aggregate(AggregateValue aggregate,Evaluation evaluation) {
            TypedValue argument=aggregate.input;
            // A numeric row model has no representation for text, bytes or time.
            // Count only proved presence and never substitute a numeric payload.
            boolean presence=aggregate.operation==AggregateValue.Operation.COUNT &&
                    argument!=null && argument.type()!=null &&
                    (argument.type().verifiedVarchar() || argument.type().family==SqlType.Family.BINARY ||
                            argument.type().temporal());
            Set<BigDecimal> seen=aggregate.distinct && !presence?new HashSet<>():null;
            BigDecimal result=null;
            int contributors=0;
            for (Map.Entry<List<BigDecimal>,Integer> entry:copies.entrySet()) {
                if (!evaluation.select(entry.getKey())) return null;
                Condition.Truth accepts=evaluation.match(aggregate.filter,0);
                if (accepts==Condition.Truth.UNRESOLVED) return null;
                if (accepts!=Condition.Truth.TRUE) continue;
                if (presence) {
                    if (argument.nullability()==TypedValue.Nullability.NULL_ONLY) continue;
                    if (argument.nullability()!=TypedValue.Nullability.NOT_NULL ||
                            aggregate.distinct && argument.distinctNonNull()!=1) return null;
                    contributors=aggregate.distinct?1:contributors+entry.getValue();
                    continue;
                }
                Scalar item=argument==null?null:evaluation.value(argument,0);
                if (argument!=null && item==null) return null;
                BigDecimal value=item==null?BigDecimal.ONE:item.value;
                if (value==null || seen!=null && !seen.add(value.stripTrailingZeros())) continue;
                int count=seen==null?entry.getValue():1;
                contributors+=count;
                switch (aggregate.operation) {
                    case MIN: result=result==null?value:result.min(value); break;
                    case MAX: result=result==null?value:result.max(value); break;
                    case AVG: case SUM:
                        result=(result==null?BigDecimal.ZERO:result).add(value.multiply(BigDecimal.valueOf(count)));
                        break;
                    case COUNT: break;
                }
            }
            if (aggregate.operation==AggregateValue.Operation.COUNT) result=BigDecimal.valueOf(contributors);
            if (aggregate.operation==AggregateValue.Operation.AVG && contributors!=0) {
                try { result=result.divide(BigDecimal.valueOf(contributors)); }
                catch (ArithmeticException nonTerminating) { return null; }
            }
            return Evaluation.exact(aggregate.type(),result);
        }

        Map<List<BigDecimal>,Integer> counts() {
            Map<List<BigDecimal>,Integer> snapshot=new HashMap<>();
            copies.forEach((key,count)->snapshot.put(Collections.unmodifiableList(key),count));
            return snapshot;
        }

        List<BigDecimal> exclusionKeys() {
            if (copies.isEmpty() || copies.size()>64) return Collections.emptyList();
            List<BigDecimal> keys=new ArrayList<>(copies.size());
            for (List<BigDecimal> row:copies.keySet()) {
                if (row.size()!=1 || row.get(0)==null) return Collections.emptyList();
                keys.add(row.get(0));
            }
            return keys;
        }

        boolean containsNull() {
            return copies.containsKey(Collections.singletonList(null));
        }

        boolean singleColumn() { return width==1; }

        boolean onlyNull() { return copies.size()==1 && containsNull(); }

        boolean mayIntersect(NumericRange bounds) {
            if (copies.size()>64) return true;
            for (List<BigDecimal> row:copies.keySet()) {
                if (row.size()!=1) return true;
                BigDecimal value=row.get(0);
                if (value!=null && bounds.mayContain(value)) return true;
            }
            return false;
        }

        boolean contains(BigDecimal point) {
            return copies.containsKey(Collections.singletonList(point.stripTrailingZeros()));
        }

        Condition.Truth membership(TypedValue operand) {
            // Even an unresolved scalar cannot match an empty set. A nonempty
            // one-column set containing only SQL NULL yields UNKNOWN for every input.
            if (isEmpty()) return Condition.Truth.FALSE;
            if (!singleColumn()) return Condition.Truth.UNRESOLVED;
            if (onlyNull()) return Condition.Truth.SQL_UNKNOWN;
            return operand==null?Condition.Truth.UNRESOLVED:Condition.membershipTruth(operand,this);
        }
    }

    // A stored NOT NULL key can still be NULL in a subtotal. Re-evaluate each set
    // without fabricating input rows or assuming a particular aggregate result.
    static List<Condition.Truth> havingFilters(GroupingContract grouping) {
        if (grouping.having==null) return Collections.nCopies(grouping.sets.size(),Condition.Truth.TRUE);
        if (!grouping.extended) return Collections.nCopies(grouping.sets.size(),rejects(grouping.having)?Condition.Truth.FALSE:grouping.having.truth);
        Evaluation evaluator=new Evaluation();
        evaluator.subtotalOnly=true;
        List<Condition.Truth> filters=new ArrayList<>();
        for (List<Scalar> keys:grouping.sets) {
            evaluator.omitted=new HashSet<>(grouping.keys);
            evaluator.omitted.removeAll(keys);
            filters.add(evaluator.match(grouping.having,0));
        }
        return Collections.unmodifiableList(filters);
    }

    static long joined(List<RelationScope.Binding> bindings,QueryContract graph) {
        long rows=1,prefix=1;
        for (RelationScope.Binding relation:bindings) {
            if (relation.startsGroup()) {
                prefix=product(prefix,rows);
                rows=1;
            }
            long right=relation.sourceQuery<0 || relation.sourceQuery>=graph.nodes.size()?UNKNOWN:
                    graph.nodes.get(relation.sourceQuery).resultRows;
            if (rejects(relation.condition)) {
                switch (relation.kind) {
                    case INNER: rows=0; continue;
                    case LEFT: continue;
                    case RIGHT: rows=right; continue;
                    case FULL: rows=rows==UNKNOWN || right==UNKNOWN?UNKNOWN:add(rows,right); continue;
                    default: break;
                }
            }
            switch (relation.kind) {
                case FROM: rows=right; break;
                case LEFT: rows=product(rows,right==UNKNOWN?UNKNOWN:Math.max(1,right)); break;
                case RIGHT: rows=product(rows==UNKNOWN?UNKNOWN:Math.max(1,rows),right); break;
                case FULL:
                    // A matched subgraph of x by y rows contributes at most xy
                    // pairs plus the unmatched rows. The maximum is at a corner.
                    rows=rows==UNKNOWN || right==UNKNOWN?UNKNOWN:Math.max(multiply(rows,right),add(rows,right));
                    break;
                default: rows=product(rows,right);
            }
        }
        return product(prefix,rows);
    }

    private static long product(long left,long right) {
        if (left==0 || right==0) return 0;
        return left==UNKNOWN || right==UNKNOWN?UNKNOWN:multiply(left,right);
    }

    // The two inputs still have separate domains here. After UNION these may collapse
    // into the same interval, losing the proof that no tuple occurs in both arms.
    static int separatingColumn(QueryContract.Node left,QueryContract.Node right) {
        if (left.inputRows==0 || right.resultRows==0) return 0;
        return separatingOutput(left,right);
    }

    // Compare complete operands without confusing an empty input to an
    // aggregate with an empty output.
    static int separatingOutput(QueryContract.Node left,QueryContract.Node right) {
        // If an existing key already separates the operands, adding a
        // preceding branch label would invent a paging dependency. The left
        // input is an accumulated prefix, not the completed set expression.
        BitSet preferred=left.projectedKey==null?new BitSet():(BitSet)left.projectedKey.clone();
        if (right.projectedKey!=null) preferred.or(right.projectedKey);
        for (int position=preferred.nextSetBit(1);position>0 && position<=left.columns.size();
                position=preferred.nextSetBit(position+1))
            if (disjoint(left.columns.get(position-1),right.columns.get(position-1))) return position;
        for (int i=0;i<left.columns.size();i++)
            if (!preferred.get(i+1) && disjoint(left.columns.get(i),right.columns.get(i))) return i+1;
        return -1;
    }

    // If each side consists solely of copies of the same tuple, SQL set
    // comparison (including NULL = NULL for this purpose) reduces to counts.
    static long repeatedTupleRows(QueryContract.Node left,QueryContract.Node right,QueryContract.SetKind operation) {
        long a=left.inputRows,b=right.resultRows;
        if (a<=0 || b<=0 || a!=left.minimumRows || b!=right.minimumRows ||
                operation==QueryContract.SetKind.UNION_ALL || left.columns.size()!=right.columns.size()) return UNKNOWN;
        for (int i=0;i<left.columns.size();i++) {
            QueryContract.Column x=left.columns.get(i),y=right.columns.get(i);
            if (x.nullability==TypedValue.Nullability.NULL_ONLY && y.nullability==TypedValue.Nullability.NULL_ONLY) continue;
            if (x.nullability!=TypedValue.Nullability.NOT_NULL || y.nullability!=TypedValue.Nullability.NOT_NULL)
                return UNKNOWN;
            if (x.range!=null && y.range!=null && x.range.exact()!=null && y.range.exact()!=null &&
                    x.range.min.compareTo(y.range.min)==0) continue;
            if (x.sameSingleBytes(y)) continue;
            if (x.binaryOrder && y.binaryOrder && x.knownText()!=null && x.knownText().equals(y.knownText())) continue;
            return UNKNOWN;
        }
        if (operation.removesDuplicates()) return operation.difference()?0:1;
        return operation.intersection()?Math.min(a,b):Math.max(0,a-b);
    }

    static long setMinimum(long left,boolean unique,boolean separate,
                           QueryContract.SetKind operation,QueryContract.Node right) {
        if (operation==QueryContract.SetKind.UNION_ALL) return add(left,right.minimumRows);
        if (operation.intersection()) return 0;
        long retained=unique || !operation.removesDuplicates()?left:Math.min(1,left);
        if (operation.difference() && (retained==0 || right.resultRows==0)) return retained;
        if (operation.difference()) {
            if (separate) return retained;
            return right.resultRows==UNKNOWN?0:Math.max(0,retained-right.resultRows);
        }
        long other=right.uniqueRows()?right.minimumRows:Math.min(1,right.minimumRows);
        return separate?add(retained,other):Math.max(retained,other);
    }

    static long setRows(long left,long right,QueryContract.SetKind operation,boolean separate,
                        List<QueryContract.Column> output) {
        long rows=left;
        if (operation.intersection()) {
            if (left==UNKNOWN || right!=UNKNOWN && right<left) rows=right;
            if (separate) return 0;
        } else if (!operation.difference()) {
            rows=left==UNKNOWN || right==UNKNOWN?UNKNOWN:add(left,right);
        }
        if (!operation.removesDuplicates()) return rows;
        long bound=distinctTuples(output);
        return bound!=UNKNOWN && (rows==UNKNOWN || bound<rows)?bound:rows;
    }

    private static boolean disjoint(QueryContract.Column a,QueryContract.Column b) {
        // INTERSECT treats two NULLs as equal even when the non-null domains are disjoint.
        if (a.nullability!=TypedValue.Nullability.NOT_NULL && b.nullability!=TypedValue.Nullability.NOT_NULL)
            return false;
        if (a.nullability==TypedValue.Nullability.NULL_ONLY || b.nullability==TypedValue.Nullability.NULL_ONLY)
            return true;
        return a.range!=null && b.range!=null &&
                a.range.intersection(b.range)==null ||
                a.civilRange()!=null && b.civilRange()!=null &&
                a.civilRange().intersection(b.civilRange())==null ||
                a.times!=null && b.times!=null && (a.times.first.isAfter(b.times.last) || b.times.first.isAfter(a.times.last)) ||
                a.disjointBytes(b) || TextBounds.disjoint(a,b);
    }

    static boolean rejects(Condition predicate) {
        return predicate!=null && !predicate.canMatch();
    }

    private static boolean accepts(Condition predicate) {
        return predicate==null || predicate.truth==Condition.Truth.TRUE;
    }

    // ON is resolved after the initial upper bound. Preserve the guaranteed
    // side of outer joins even when no value multiset can be materialized.
    private static long minimumInput(QueryContract.Node node,QueryContract graph) {
        if (!accepts(node.predicate)) return 0;
        long rows=1,prefix=1;
        int group=0;
        for (QueryContract.Relation relation:node.relations) {
            if (group!=relation.groupStart) {
                prefix=multiply(prefix,rows);
                group=relation.groupStart;
                rows=1;
            }
            int id=relation.sourceQuery;
            long right=id<0 || id>=graph.nodes.size() || relation.lateral?0:graph.nodes.get(id).minimumRows;
            boolean all=relation.on!=null && accepts(relation.on);
            switch (relation.kind) {
                case FROM: rows=right; break;
                case CROSS: rows=multiply(rows,right); break;
                case INNER: rows=all?multiply(rows,right):0; break;
                case LEFT: if (all) rows=multiply(rows,Math.max(1,right)); break;
                case RIGHT: rows=all?multiply(Math.max(1,rows),right):right; break;
                case FULL:
                    if (rejects(relation.on)) rows=add(rows,right);
                    else rows=Math.max(Math.max(rows,right),all?multiply(rows,right):0);
                    break;
                default: return 0;
            }
        }
        return multiply(prefix,rows);
    }

    static void finish(QueryContract.Node node,QueryContract graph) {
        if (node.kind==QueryContract.Kind.GROUP) {
            QueryContract.Node inner=graph.nodes.get(node.operands.get(0));
            node.constants=Constants.read(inner);
            if (node.constants==null) node.probe=node.limit==null?inner.probe:Probe.composite(node,graph);
        } else if (node.kind==QueryContract.Kind.SET && node.constants==null) {
            node.probe=Probe.composite(node,graph);
        }
        if (node.limit!=null && node.constants!=null) {
            int available=node.constants.total;
            RowLimit page=node.limit;
            if (page.variable()) {
                node.pageInput=node.constants;
                // Conservative fallback when the projected ordering is unavailable.
                node.minimumRows=Math.max(0,available-page.maxOffset);
                node.resultRows=Math.max(0,available-page.offset);
                if (page.count!=null) {
                    node.minimumRows=Math.min(node.minimumRows,page.minCount);
                    if (!page.extendTies) node.resultRows=Math.min(node.resultRows,page.count);
                }
            }
            node.constants=node.constants.limit(page,node.ordering,node);
            if (node.constants==null && page.variable()) {
                return;
            }
        }
        if (node.constants!=null) {
            node.minimumRows=node.resultRows=node.constants.total;
            if (node.limit!=null) node.columns=node.constants.refine(node.columns);
            return;
        }
        long minimum=0;
        if (node.kind==QueryContract.Kind.BLOCK) {
            long guaranteed=minimumInput(node,graph);
            if (node.grouping!=null) {
                for (int i=0;i<node.grouping.sets.size();i++)
                    if ((guaranteed>0 || node.grouping.sets.get(i).isEmpty()) &&
                            node.grouping.setFilters.get(i)==Condition.Truth.TRUE) minimum++;
            } else minimum=guaranteed;
            if (node.distinct) minimum=Math.min(1,minimum);
        } else if (node.kind==QueryContract.Kind.SET) {
            // Folded before each arm's domains are merged, then adjusted once for paging.
            minimum=node.minimumRows;
        } else if (node.kind==QueryContract.Kind.GROUP) {
            minimum=graph.nodes.get(node.operands.get(0)).minimumRows;
        }
        if (node.limit!=null) {
            minimum=Math.max(0,minimum-node.limit.maxOffset);
            if (node.limit.count!=null) minimum=Math.min(minimum,node.limit.minCount);
        }
        node.minimumRows=minimum;
        node.resultRows=result(node);
    }

    private static long result(QueryContract.Node node) {
        long rows=grouped(node);
        if (node.projectedKey!=null || node.distinct || !node.operators.isEmpty() &&
                node.operators.get(node.operators.size()-1).removesDuplicates()) {
            rows=boundUniqueRows(node,rows);
        }
        if (node.limit==null) return rows;
        if (rows!=UNKNOWN) rows=Math.max(0,rows-node.limit.offset);
        if (node.limit.count!=null && !node.limit.extendTies) rows=rows==UNKNOWN?node.limit.count:Math.min(rows,node.limit.count);
        return rows;
    }

    static long boundUniqueRows(QueryContract.Node node,long rows) {
        long possible=distinctTuples(node.columns,node.projectedKey);
        return possible==UNKNOWN?rows:rows==UNKNOWN?possible:Math.min(rows,possible);
    }

    // Never cap UNION ALL or an unprojected row set by a domain of visible values.
    private static long distinctTuples(List<QueryContract.Column> columns) {
        return distinctTuples(columns,null);
    }

    private static long distinctTuples(List<QueryContract.Column> columns,BitSet key) {
        if (columns==null || columns.isEmpty()) return UNKNOWN;
        long possible=1;
        for (int i=0;i<columns.size();i++) {
            if (key!=null && !key.get(i+1)) continue;
            long width=columns.get(i).distinctValues();
            if (width<1 || possible>Long.MAX_VALUE/width) return UNKNOWN;
            possible*=width;
        }
        return possible;
    }

    static long grouped(QueryContract.Node node) {
        long inputs=rejects(node.predicate)?0:node.inputRows;
        if (node.grouping==null) return inputs;
        long rows=0;
        for (int i=0;i<node.grouping.sets.size();i++) {
            Condition.Truth accepted=node.grouping.setFilters.get(i);
            if (accepted==Condition.Truth.FALSE || accepted==Condition.Truth.SQL_UNKNOWN) continue;
            List<Scalar> set=node.grouping.sets.get(i);
            if (set.isEmpty()) {
                rows=add(rows,1);
                continue;
            }
            long tuples=groupCardinality(set,node.groupDomains,Collections.emptySet(),inputs);
            if (tuples==UNKNOWN) return UNKNOWN;
            rows=add(rows,tuples);
        }
        return rows;
    }

    // Each ordinary group contributes one row to the window. Keys already
    // fixed by PARTITION BY contribute no additional distinct combinations.
    static long groupCardinality(List<Scalar> keys,GroupingContract.Domains domains,Set<Scalar> fixed,long inputs) {
        long tuples=1;
        for (Scalar key:domains.canonical(keys)) {
            if (fixed.contains(key)) continue;
            Long width=domains.widths.get(key);
            if (width==null || width<=0 || tuples>Long.MAX_VALUE/width) return inputs;
            tuples*=width;
        }
        return inputs==UNKNOWN?tuples:Math.min(tuples,inputs);
    }

    private static long multiply(long a,long b) {
        return b!=0 && a>Long.MAX_VALUE/b?Long.MAX_VALUE:a*b;
    }
    private static long add(long a,long b) {
        return a>Long.MAX_VALUE-b?Long.MAX_VALUE:a+b;
    }
}
