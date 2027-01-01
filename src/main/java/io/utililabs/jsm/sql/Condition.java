package io.utililabs.jsm.sql;

import java.util.*;

/** Typed predicate tree shared by filters and searched CASE, independent of the parser AST. */
final class Condition {
    enum Op { AND, OR, NOT, IS_TRUE, IS_NOT_TRUE, IS_NULL, IS_NOT_NULL, EQ, NE, LT, LE, GT, GE, BETWEEN, IN, EXISTS, IN_QUERY, NULL_SAFE_EQUAL, LIKE, JSON_EXISTS;

        String comparisonSymbol() {
            switch (this) {
                case EQ: return "=";
                case NE: return "<>";
                case LT: return "<";
                case LE: return "<=";
                case GT: return ">";
                case GE: return ">=";
                default: return null;
            }
        }
    }
    enum Truth { TRUE, FALSE, SQL_UNKNOWN, UNRESOLVED }
    final Op op;
    final Condition first,second;
    final TypedValue left,right;
    final Truth truth;
    // UNRESOLVED describes missing proof, never a fourth SQL truth value.
    private static final int YES=1, NO=2, UNKNOWN=4, ANY=YES|NO|UNKNOWN;
    private static final Truth[] SQL_TRUTHS={Truth.TRUE,Truth.FALSE,Truth.SQL_UNKNOWN};
    private final int outcomes;
    private final int structuralHash;
    // Local parser coordinates are excluded from equality and hashing.
    private int sourceStart=-1;

    Condition located(int at) {
        if (sourceStart<0) sourceStart=at;
        return this;
    }

    // Facts necessary for a SQL TRUE (or FALSE) result. UNKNOWN does not
    // satisfy either polarity. Retain only common facts across alternatives.
    Map<Integer,Set<String>> requiredColumns() {
        return requiredColumns(true,false,0,new int[]{8192});
    }

    private Map<Integer,Set<String>> requiredColumns(boolean positive,boolean nullOnly,int depth,int[] remaining) {
        Map<Integer,Set<String>> result=new HashMap<>();
        if (depth>=96 || --remaining[0]<0) return result;
        switch (op) {
            case NOT:
                return first==null?result:first.requiredColumns(!positive,nullOnly,depth+1,remaining);
            case IS_TRUE: case IS_NOT_TRUE:
                boolean desired=positive==(op==Op.IS_TRUE);
                return first!=null && (desired || (first.outcomes&UNKNOWN)==0)?
                        first.requiredColumns(desired,nullOnly,depth+1,remaining):result;
            case AND: case OR:
                if (first==null || second==null) return result;
                if (positive!=(op==Op.AND)) {
                    Condition only=soleAlternative(positive);
                    if (only!=null) return only.requiredColumns(positive,nullOnly,depth+1,remaining);
                }
                Map<Integer,Set<String>> a=first.requiredColumns(positive,nullOnly,depth+1,remaining);
                Map<Integer,Set<String>> b=second.requiredColumns(positive,nullOnly,depth+1,remaining);
                if (positive==(op==Op.AND)) {
                    b.forEach((owner,fields)->a.computeIfAbsent(owner,k->new HashSet<>()).addAll(fields));
                } else {
                    a.keySet().retainAll(b.keySet());
                    a.forEach((owner,fields)->fields.retainAll(b.get(owner)));
                    a.values().removeIf(Set::isEmpty);
                }
                return a;
            case EQ: case NE: case LT: case LE: case GT: case GE:
                if (nullOnly) break;
                requireColumn(result,left);
                requireColumn(result,right);
                break;
            case IS_NULL: case IS_NOT_NULL:
                if (positive==(op==(nullOnly?Op.IS_NULL:Op.IS_NOT_NULL))) requireColumn(result,left);
                break;
            case IN_QUERY:
                // NULL NOT IN (empty subquery) may pass.
                if (!nullOnly && positive) requireColumn(result,left);
                break;
            case IN: case BETWEEN:
                if (!nullOnly && !members.isEmpty()) requireColumn(result,left);
                break;
            case NULL_SAFE_EQUAL:
                if (nullOnly && !positive) break;
                TypedValue.Nullability needed=positive && !nullOnly?TypedValue.Nullability.NOT_NULL:TypedValue.Nullability.NULL_ONLY;
                if (right!=null && right.nullability()==needed) requireColumn(result,left);
                if (left!=null && left.nullability()==needed) requireColumn(result,right);
                break;
            default: break;
        }
        return result;
    }

    private static void requireColumn(Map<Integer,Set<String>> result,TypedValue value) {
        // Only operators proving both directions of NULL propagation may
        // transfer a non-null observation to a nested column.
        for (int depth=0;value!=null && depth<96;depth++) {
            if (value instanceof Scalar) {
                Scalar key=(Scalar)value;
                if (key.localColumnRead()) result.computeIfAbsent(key.relation,k->new HashSet<>()).add(key.field.name);
                return;
            }
            value=value.nullPreservingInput();
        }
    }

    boolean canMatch() { return (outcomes&YES)!=0; }

    // Only a matching polarity can contribute rows. UNKNOWN satisfies neither
    // WHERE p nor WHERE NOT p. Never discard the branch from the source tree.
    private Condition soleAlternative(boolean positive) {
        int wanted=positive?YES:NO;
        if (first==null || second==null || (outcomes&wanted)==0) return null;
        if ((first.outcomes&wanted)==0) return second;
        if ((second.outcomes&wanted)==0) return first;
        return null;
    }

    // For mandatory equality and candidate-key proofs, peel only wrappers
    // whose acceptance implies that the inner predicate itself was TRUE.
    Condition mandatoryTerm() {
        Condition term=this;
        for (int i=0;i<96;i++) {
            if (term.partition!=null && term.partition.ordered && term.partition.yes==Guard.SAME &&
                    term.partition.key.safeToRepeat()) return term.partition.key;
            Condition next=null;
            if (term.op==Op.OR) next=term.soleAlternative(true);
            else if (term.op==Op.IS_TRUE) next=term.first;
            else if (term.op==Op.NOT && term.first!=null &&
                    (term.first.op==Op.NOT || term.first.op==Op.IS_NOT_TRUE)) next=term.first.first;
            if (next==null) break;
            term=next;
        }
        return term;
    }

    // A declared exact type supplies a grid even without a CHECK constraint.
    private static NumericRange guardRange(TypedValue value) {
        NumericRange range=value.numericRange();
        if (range!=null || !(value instanceof Scalar)) return range;
        Scalar column=(Scalar)value;
        if (!column.directKey()) return null;
        if (column.type.integer!=null) return column.type.integer.range();
        // directKey has already checked the complete precision and scale.
        // Dialect admission is checked separately for each statement.
        return column.field.finite && column.type.family==SqlType.Family.EXACT_DECIMAL &&
                column.type.precision<=Dialect.MAX_EXACT_PRECISION?column.type.decimalRange():null;
    }

    // A conjunction may fix a key even when neither comparison is an
    // equality. Accumulate only mandatory, NULL-rejecting numeric bounds.
    void restrictKey(Map<Scalar,NumericRange> domains,Map<Scalar,Set<java.math.BigDecimal>> exclusions) {
        if (!canMatch()) return;
        Guard guard=Guard.of(this);
        boolean membership=op==Op.IN || op==Op.BETWEEN;
        if (!membership) {
            if (!guard.ordered || (guard.yes&Guard.MISSING)!=0) return;
            if (guard.key.left.knownNumber()!=null || (!(guard.key.left instanceof Scalar) ||
                    !((Scalar)guard.key.left).directKey()) && guard.key.right instanceof Scalar) guard=guard.swap();
        }
        if (!(guard.key.left instanceof Scalar)) return;
        Scalar column=(Scalar)guard.key.left;
        if (!column.directKey() || !column.type.exactNumericDomain() ||
                domains.size()>=64 && !domains.containsKey(column)) return;
        NumericRange prior=domains.getOrDefault(column,guardRange(column));
        if (prior==null) return;
        NumericRange narrowed;
        if (membership) {
            if (members.isEmpty() || members.size()>64) return;
            for (TypedValue member:members)
                if (member.nullability()!=TypedValue.Nullability.NULL_ONLY &&
                        (member.type()==null || !member.type().exactNumericDomain())) return;
            if (op==Op.IN) {
                // Comparison admission already checked promotion on both ends.
                // Filter each arm before union so off-grid values cannot fill gaps.
                NumericRange.Outcomes matches=new NumericRange.Outcomes();
                for (TypedValue member:members) {
                    if (member.nullability()==TypedValue.Nullability.NULL_ONLY) continue;
                    NumericRange candidate=NumericRange.projected(member);
                    if (candidate==null) return;
                    NumericRange shared=prior.intersection(candidate);
                    if (shared!=null) matches.add(shared.discrete(column.type));
                }
                narrowed=matches.domain(column.type);
            } else {
                if (members.size()!=2) return;
                NumericRange low=members.get(0).numericRange(),high=members.get(1).numericRange();
                if (low==null || high==null) return;
                narrowed=prior.constrained(Op.GE,low.min,column.type);
                if (narrowed!=null) narrowed=narrowed.constrained(Op.LE,high.max,column.type);
            }
        } else {
            TypedValue bound=guard.key.right;
            if (bound.type()==null || !bound.type().exactNumericDomain() ||
                    bound.nullability()!=TypedValue.Nullability.NOT_NULL || !bound.safeToRepeat()) return;
            java.math.BigDecimal number=bound.knownNumber();
            if (number!=null && guard.yes==(Guard.LESS|Guard.MORE)) {
                Set<java.math.BigDecimal> removed=exclusions.computeIfAbsent(column,k->new TreeSet<>());
                if (removed.size()<64) removed.add(number);
                domains.putIfAbsent(column,prior);
                return;
            }
            narrowed=Guard.restrict(prior,guard.yes,bound,column.type);
        }
        if (narrowed==null) return;
        domains.put(column,narrowed);
    }

    /** CASE consumes only TRUE. Track the remaining outcomes of each repeatable
     * guard, including UNKNOWN after both p and NOT p have been tested. */
    static List<TypedValue> caseChoices(List<Condition> guards,List<TypedValue> results) {
        List<TypedValue> selected=new ArrayList<>();
        caseArms(guards,results,selected,null);
        return selected;
    }

    static BitSet caseArms(List<Condition> guards) {
        return caseArms(guards,null,null,null);
    }

    private static BitSet caseArms(List<Condition> guards,List<TypedValue> results,List<TypedValue> selected,
                                   Map<Condition,Integer> admitted) {
        BitSet choices=new BitSet();
        Map<Condition,Integer> remaining=admitted==null?new HashMap<>():new HashMap<>(admitted);
        for (int i=0;i<guards.size();i++) {
            Condition guard=guards.get(i);
            if (!guard.canMatch()) continue;
            if (guard.truth==Truth.TRUE) {
                choices.set(i);
                if (selected!=null) selected.add(caseResult(results.get(i),remaining,guards.get(i)));
                return choices;
            }
            if (remaining.size()>=64 || !guard.safeToRepeat()) {
                choices.set(i);
                if (selected!=null) selected.add(caseResult(results.get(i),remaining,guards.get(i)));
                continue;
            }
            Guard view=Guard.of(guard);
            if (view.ordered && !remaining.containsKey(view.key)) {
                Guard swapped=view.swap();
                if (remaining.containsKey(swapped.key)) view=swapped;
            }
            guard=view.key;
            int possible=remaining.getOrDefault(guard,view.domain())&view.domain();
            Condition nullable=view.nullKey();
            if (nullable!=null) possible&=Guard.expandNull(remaining.getOrDefault(nullable,YES|NO));
            if ((possible&view.yes)!=0) {
                choices.set(i);
                if (selected!=null) {
                    remaining.put(guard,possible&view.yes);
                    selected.add(caseResult(results.get(i),remaining,guards.get(i)));
                }
            }
            int rest=possible&~view.yes;
            if (rest==0) return choices;
            remaining.put(guard,rest);
            if (nullable!=null) remaining.put(nullable,Guard.collapseNull(rest));
        }
        choices.set(guards.size());
        if (selected!=null) selected.add(caseResult(results.get(guards.size()),remaining,null));
        return choices;
    }

    // Only the observed result domain is refined. The original arm stays
    // intact for independent comparison, type checking and source ownership.
    private static TypedValue caseResult(TypedValue value,Map<Condition,Integer> remaining,Condition matched) {
        if (!(value instanceof Scalar) || matched==null && remaining.isEmpty()) return value;
        Scalar column=(Scalar)value;
        // IS NULL needs the same read and scope, not a sortable key or a
        // numeric range. Preserve the declared domain on the selected arm.
        if (!column.localColumnRead()) return value;
        NumericRange initial=guardRange(column),range=initial;
        boolean required=column.nullability()==TypedValue.Nullability.NOT_NULL;
        // TRUE selects a WHEN. An ELSE may also follow UNKNOWN, so do not
        // transfer facts from a negated predicate to the fall-through arm.
        if (!required && matched!=null && matched.safeToRepeat()) {
            required=matched.requiredColumns().getOrDefault(column.relation,Collections.emptySet()).contains(column.field.name);
            if (!required && matched.requiredColumns(true,true,0,new int[]{8192})
                    .getOrDefault(column.relation,Collections.emptySet()).contains(column.field.name))
                return Scalar.sqlNull(column.type);
        }
        for (Map.Entry<Condition,Integer> entry:remaining.entrySet()) {
            Condition key=entry.getKey();
            int states=entry.getValue();
            if (key.op==Op.IS_NULL && column.sameValue(key.left)) {
                if (states==YES) return Scalar.sqlNull(column.type);
                if (states==NO) required=true;
                continue;
            }
            if (range==null || key.op!=Op.EQ || guardRange(key.left)==null || guardRange(key.right)==null) continue;
            TypedValue bound;
            if (column.sameValue(key.left)) bound=key.right;
            else if (column.sameValue(key.right)) {
                states=Guard.swap(states);
                bound=key.left;
            } else continue;
            if ((states&Guard.MISSING)==0) required=true;
            if (bound.nullability()!=TypedValue.Nullability.NOT_NULL) continue;
            if (states==Guard.MISSING) return Scalar.sqlNull(column.type);
            range=Guard.restrict(range,states,bound,column.type);
            if (range==null) return value;
        }
        SchemaCatalog.Field field=column.field.restricted(required,range==initial?column.field.range:range);
        return field==column.field?value:Scalar.column(column.relation,field,column.scopeDepth);
    }

    // Disjoint input states for a repeatable predicate. Exact numeric pairs
    // share LT/EQ/GT/NULL states across comparisons, including reversed reads.
    // Other predicates retain the three possible outcomes of the base test.
    private static final class Guard {
        private static final int LESS=1, SAME=2, MORE=4, MISSING=8;
        final Condition key;
        final boolean ordered;
        final int yes,no,unknown;

        Guard(Condition key,boolean ordered,int yes,int no,int unknown) {
            this.key=key;
            this.ordered=ordered;
            this.yes=yes;
            this.no=no;
            this.unknown=unknown;
        }

        int domain() { return yes|no|unknown; }
        int outcomes() { return (yes==0?0:YES)|(no==0?0:NO)|(unknown==0?0:UNKNOWN); }

        static Guard of(Condition c) {
            if (c.partition!=null) return c.partition;
            int match=0;
            switch (c.op) {
                case LT: match=LESS; break;
                case LE: match=LESS|SAME; break;
                case EQ: match=SAME; break;
                case NE: match=LESS|MORE; break;
                case GE: match=SAME|MORE; break;
                case GT: match=MORE; break;
                default: break;
            }
            if (match!=0 && guardRange(c.left)!=null && guardRange(c.right)!=null) {
                Condition key=c.op==Op.EQ?c:test(Op.EQ,c.left,c.right);
                int possible=(key.outcomes&YES)!=0?SAME:0;
                if ((key.outcomes&NO)!=0) possible|=LESS|MORE;
                return new Guard(key,true,(c.outcomes&YES)!=0?possible&match:0,
                        (c.outcomes&NO)!=0?possible&~match:0,(c.outcomes&UNKNOWN)!=0?MISSING:0);
            }
            boolean inverse=c.op==Op.NE || c.op==Op.GE || c.op==Op.GT || c.op==Op.IS_NOT_NULL;
            Condition key=inverse?test(complement(c.op),c.left,c.right):c;
            return new Guard(key,false,key.outcomes&(inverse?NO:YES),key.outcomes&(inverse?YES:NO),
                    key.outcomes&UNKNOWN);
        }

        static NumericRange restrict(NumericRange range,int states,TypedValue bound,SqlType type) {
            java.math.BigDecimal point=bound.knownNumber();
            if (point==null) {
                if (bound.type()==null || !bound.type().exactNumericDomain()) return range;
                NumericRange alternatives=NumericRange.projected(bound);
                if (alternatives==null) return range;
                // A row may match any reachable bound. For an inequality use
                // the least restrictive endpoint, never one arbitrary branch.
                switch (states&~MISSING) {
                    case SAME: return range.intersection(alternatives);
                    case LESS: case LESS|SAME: point=alternatives.max; break;
                    case MORE: case MORE|SAME: point=alternatives.min; break;
                    case LESS|MORE: point=alternatives.exact(); break;
                    default: return range;
                }
                if (point==null) return range;
            }
            switch (states&~MISSING) {
                case SAME: return range.intersection(NumericRange.point(point));
                case LESS: return range.constrained(Op.LT,point,type);
                case MORE: return range.constrained(Op.GT,point,type);
                case LESS|SAME: return range.constrained(Op.LE,point,type);
                case MORE|SAME: return range.constrained(Op.GE,point,type);
                case LESS|MORE: return range.constrained(Op.NE,point,type);
                default: return range;
            }
        }

        private static int swap(int states) {
            return (states&(SAME|MISSING))|((states&LESS)<<2)|((states&MORE)>>2);
        }

        Guard swap() {
            return new Guard(test(Op.EQ,key.right,key.left),true,swap(yes),swap(no),swap(unknown));
        }

        // With exactly one nullable operand, the missing comparison state
        // identifies its NULL path. With two, it cannot identify either.
        Condition nullKey() {
            if (!ordered) return null;
            boolean a=key.left.nullability()!=TypedValue.Nullability.NOT_NULL;
            boolean b=key.right.nullability()!=TypedValue.Nullability.NOT_NULL;
            return a==b?null:test(Op.IS_NULL,a?key.left:key.right,null);
        }

        static int expandNull(int states) {
            return ((states&YES)!=0?MISSING:0)|((states&NO)!=0?LESS|SAME|MORE:0);
        }

        static int collapseNull(int states) {
            return ((states&MISSING)!=0?YES:0)|((states&~MISSING)!=0?NO:0);
        }

        private Guard alignNull(Guard other) {
            if (other.key.op!=Op.IS_NULL || !other.key.equals(nullKey())) return null;
            return new Guard(key,true,expandNull(other.yes),expandNull(other.no),expandNull(other.unknown));
        }

        // Align two thresholds on the same exact column. A state may cross
        // the other cut. Keep it only if every reachable subrange gives the
        // same SQL truth, otherwise try the other cut or use the full product.
        private Guard atThreshold(Op op,Guard other) {
            if (!Scalar.sameNumericColumn(key.left,other.key.left)) return null;
            java.math.BigDecimal pivot=key.right.knownNumber(),bound=other.key.right.knownNumber();
            if (pivot==null || bound==null || !key.right.safeToRepeat() || !other.key.right.safeToRepeat() ||
                    key.right.nullability()!=TypedValue.Nullability.NOT_NULL ||
                    other.key.right.nullability()!=TypedValue.Nullability.NOT_NULL) return null;
            int order=pivot.compareTo(bound);
            int t=0,f=0,u=0;
            for (int state=LESS;state<=MISSING;state<<=1) {
                if ((domain()&state)==0) continue;
                int candidates=state;
                if (state!=MISSING && order!=0) {
                    int near=order<0?LESS:MORE;
                    candidates=state==near || state==SAME?near:LESS|SAME|MORE;
                }
                candidates&=other.domain();
                if (candidates==0) continue;
                int result=combine(op,truths(state),other.truths(candidates));
                if (result==YES) t|=state;
                else if (result==NO) f|=state;
                else if (result==UNKNOWN) u|=state;
                else return null;
            }
            return (t|f|u)==0?null:new Guard(key,true,t,f,u);
        }

        private int truths(int states) {
            return ((states&yes)==0?0:YES)|((states&no)==0?0:NO)|((states&unknown)==0?0:UNKNOWN);
        }

        static Guard logical(Op op,Condition first,Condition second) {
            Guard a=of(first);
            if (second==null) {
                if (op==Op.NOT) return new Guard(a.key,a.ordered,a.no,a.yes,a.unknown);
                int other=a.no|a.unknown;
                return op==Op.IS_TRUE?new Guard(a.key,a.ordered,a.yes,other,0):
                        new Guard(a.key,a.ordered,other,a.yes,0);
            }
            Guard b=of(second);
            if (a.ordered!=b.ordered) {
                if (a.ordered) b=a.alignNull(b);
                else a=b.alignNull(a);
                if (a==null || b==null || !first.safeToRepeat() || !second.safeToRepeat()) return null;
            }
            if (!a.key.equals(b.key)) {
                if (!b.ordered) return null;
                Guard reverse=b.swap();
                if (a.key.equals(reverse.key)) b=reverse;
                else {
                    if (a.key.left.knownNumber()!=null) a=a.swap();
                    if (b.key.left.knownNumber()!=null) b=reverse;
                    Guard aligned=a.atThreshold(op,b);
                    return aligned!=null?aligned:b.atThreshold(op,a);
                }
            }
            if (!a.key.safeToRepeat() || !b.key.safeToRepeat()) return null;
            int domain=a.domain()&b.domain();
            if (domain==0) return null;
            int yes=(op==Op.AND?a.yes&b.yes:a.yes|b.yes)&domain;
            int no=(op==Op.AND?a.no|b.no:a.no&b.no)&domain;
            return new Guard(a.key,a.ordered,yes,no,domain&~(yes|no));
        }
    }

    private final Guard partition;

    private static int mask(Truth value) {
        return value==Truth.TRUE?YES:value==Truth.FALSE?NO:value==Truth.SQL_UNKNOWN?UNKNOWN:ANY;
    }

    private static int combine(Op op,int a,int b) {
        int result=0;
        for (Truth x:SQL_TRUTHS) if ((a&mask(x))!=0) {
            if (b==0) result|=mask(logic(op,x,null));
            else for (Truth y:SQL_TRUTHS) if ((b&mask(y))!=0) result|=mask(logic(op,x,y));
        }
        return result;
    }

    private static int comparisonOutcomes(Op op,TypedValue a,TypedValue b) {
        if (a instanceof TextValue || b instanceof TextValue) {
            List<? extends TypedValue> xs=TextValue.comparisonChoices(a),ys=TextValue.comparisonChoices(b);
            if (xs.isEmpty() || ys.isEmpty() || (long)xs.size()*ys.size()>64) return ANY;
            int result=0;
            for (TypedValue x:xs) for (TypedValue y:ys) {
                result|=pairOutcomes(op,x,y);
                if (result==ANY) return ANY;
            }
            return result;
        }
        return pairOutcomes(op,a,b);
    }

    private static int pairOutcomes(Op op,TypedValue a,TypedValue b) {
        if (a.nullability()==TypedValue.Nullability.NULL_ONLY || b.nullability()==TypedValue.Nullability.NULL_ONLY)
            return UNKNOWN;
        int nullable=a.nullability()==TypedValue.Nullability.NOT_NULL &&
                b.nullability()==TypedValue.Nullability.NOT_NULL?0:UNKNOWN;
        return nullable | (mask(comparePresent(op,a,b))&(YES|NO));
    }

    private int possibleOutcomes() {
        if (first!=null) return combine(op,first.outcomes,second==null?0:second.outcomes);
        switch (op) {
            case IS_NULL: case IS_NOT_NULL: case EXISTS: return YES|NO;
            case NULL_SAFE_EQUAL:
                if (ArithmeticValue.relation(left,right)==ArithmeticValue.Relation.EQUAL) return YES;
                // Null-safe equality never returns SQL UNKNOWN. Two nullable operands
                // can still match on NULL even when their numeric domains are disjoint.
                int present=comparisonOutcomes(Op.EQ,left,right)&(YES|NO);
                boolean a=left.nullability()!=TypedValue.Nullability.NOT_NULL;
                boolean b=right.nullability()!=TypedValue.Nullability.NOT_NULL;
                return present | (a && b?YES:0) | (a || b?NO:0);
            case EQ: case NE: case LT: case LE: case GT: case GE:
                return comparisonOutcomes(op,left,right);
            default: return ANY;
        }
    }
    final List<TypedValue> members;
    final int query;
    // Closed subquery evidence is shared across outer rows, never re-executed per operand.
    final RowBounds.Constants membershipRows;
    final RowBounds.Probe probe;
    final boolean requiresScalarCheck;

    private static boolean mayReturnMany(TypedValue value) {
        if (!(value instanceof SubqueryValue)) return false;
        SubqueryValue.Cardinality shape=((SubqueryValue)value).cardinality;
        return shape==SubqueryValue.Cardinality.MULTIPLE || shape==SubqueryValue.Cardinality.UNRESOLVED;
    }

    private Condition(Op op,Condition first,Condition second,TypedValue left,TypedValue right,Truth truth) {
        this(op,first,second,left,right,mask(truth),Collections.emptyList());
    }
    private Condition(Op op,Condition first,Condition second,TypedValue left,TypedValue right,int domain,List<TypedValue> members) {
        this(op,first,second,left,right,domain,members,null,null);
    }
    private Condition(Op op,Condition first,Condition second,TypedValue left,TypedValue right,int domain,
                      List<TypedValue> members,QueryContract.Node node,RowBounds.Constants membershipRows) {
        this.op=op; this.first=first; this.second=second; this.left=left; this.right=right;
        this.members=members;
        this.query=node==null?-1:node.id;
        this.probe=node==null?null:node.probe;
        this.membershipRows=membershipRows;
        // Boolean identities do not establish whether evaluating a scalar
        // read is safe. A CASE arm is selected separately by its own guard.
        requiresScalarCheck=first!=null && first.requiresScalarCheck || second!=null && second.requiresScalarCheck ||
                mayReturnMany(left) || mayReturnMany(right) || !members.isEmpty() && members.stream().anyMatch(Condition::mayReturnMany);
        partition=first==null || requiresScalarCheck?null:Guard.logical(op,first,second);
        outcomes=requiresScalarCheck?ANY:partition!=null?partition.outcomes():domain==ANY?possibleOutcomes():domain;
        this.truth=truthOf(outcomes);
        structuralHash=Objects.hash(op,this.truth,first,second,members.size(),query);
    }
    /** Restrict only the rows emitted by WHERE. Never use this proof to validate
     * the filter itself, sibling expressions, or rows introduced by grouping. */
    /** WHERE facts are shared within one projection. FILTER facts stay local
     * to the aggregate that owns them. Exhaustion retains the wider domain. */
    static final class Contributors {
        private final Condition where;
        private final QueryContract graph;
        private final Dialect dialect;
        private Map<Scalar,QueryContract.Column> inputs;
        private Map<AggregateValue,QueryContract.Column> filtered;
        private int[] budget;

        Contributors(Condition where,QueryContract graph,Dialect dialect) {
            this.where=where;
            this.graph=graph;
            this.dialect=dialect;
        }

        private Contributors postGroup;

        Contributors windowInputs(boolean grouped) {
            if (!grouped || where==null) return this;
            if (postGroup==null) postGroup=new Contributors(null,graph,dialect);
            return postGroup;
        }

        private Map<Condition,Integer> admitted;

        // WHERE admits only TRUE. Every conjunct must match, whereas OR
        // and nullable negations cannot be split into independent facts.
        private Map<Condition,Integer> admittedStates() {
            if (!where.canMatch() || !where.safeToRepeat()) return Collections.emptyMap();
            Map<Condition,Integer> facts=new HashMap<>();
            Deque<Condition> pending=new ArrayDeque<>();
            pending.push(where);
            int work=128;
            while (!pending.isEmpty() && facts.size()<62 && --work>=0) {
                Condition term=pending.pop();
                if (term.op==Op.AND && term.first!=null && term.second!=null) {
                    pending.push(term.second);
                    pending.push(term.first);
                    if (term!=where) continue;
                }
                Guard view=Guard.of(term);
                if (view.ordered && !facts.containsKey(view.key)) {
                    Guard reversed=view.swap();
                    if (facts.containsKey(reversed.key)) view=reversed;
                }
                int accepted=view.yes & facts.getOrDefault(view.key,view.domain());
                if (accepted==0) return Collections.emptyMap();
                facts.put(view.key,accepted);
                Condition nullable=view.nullKey();
                if (nullable!=null) {
                    int state=Guard.collapseNull(accepted)&facts.getOrDefault(nullable,YES|NO);
                    if (state==0) return Collections.emptyMap();
                    facts.put(nullable,state);
                }
            }
            return facts;
        }

        CaseValue select(CaseValue value) {
            if (!value.safeToRepeat() || where==null) return value;
            if (admitted==null) admitted=admittedStates();
            if (admitted.isEmpty()) return value;
            List<TypedValue> selected=new ArrayList<>();
            caseArms(value.guards,value.results,selected,admitted);
            return value.restrictedTo(selected);
        }

        TypedValue surviving(TypedValue value) {
            return where!=null && value instanceof Scalar && ((Scalar)value).localColumnRead()?
                    column((Scalar)value,null):value;
        }

        TypedValue input(AggregateValue aggregate) {
            TypedValue value=aggregate.input;
            if (!(value instanceof Scalar) || !((Scalar)value).localColumnRead() ||
                    where==null && aggregate.filter==null) return value;
            Scalar key=(Scalar)value;
            if (aggregate.filter==null) return column(key,null);
            if (filtered==null) filtered=new IdentityHashMap<>();
            return filtered.computeIfAbsent(aggregate,a->column(key,a.filter));
        }

        QueryContract.Column column(Scalar key,Condition local) {
            if (inputs==null) inputs=new HashMap<>();
            QueryContract.Column shared=inputs.get(key);
            if (shared==null) {
                shared=restrict(new QueryContract.Column(key,"",null),where);
                inputs.put(key,shared);
            }
            return restrict(shared,local);
        }

        private QueryContract.Column restrict(QueryContract.Column source,Condition filter) {
            if (filter==null) return source;
            if (budget==null) budget=new int[]{8192};
            if (budget[0]<=0) return source;
            return filter.filteredOutputs(Collections.singletonList(source),graph,dialect,null,budget).get(0);
        }
    }

    List<QueryContract.Column> filteredOutputs(List<QueryContract.Column> columns,QueryContract graph,Dialect db) {
        return filteredOutputs(columns,graph,db,null);
    }

    List<QueryContract.Column> filteredOutputs(List<QueryContract.Column> columns,QueryContract graph,Dialect db,
                                              Map<Scalar,Scalar> representatives) {
        return filteredOutputs(columns,graph,db,representatives,new int[]{8192});
    }

    List<QueryContract.Column> filteredOutputs(List<QueryContract.Column> columns,QueryContract graph,Dialect db,
                                              Map<Scalar,Scalar> representatives,int[] budget) {
        Condition mandatory=mandatoryTerm();
        List<QueryContract.Column> results=new ArrayList<>(columns.size());
        for (QueryContract.Column column:columns) {
            if (column.value instanceof Scalar && budget[0]>0 && filterable((Scalar)column.value,db)) {
                QueryContract.Column narrowed=filter(column,0,budget,graph,db);
                // A later conjunct may have bounded an earlier exclusion.
                if ((mandatory.op==Op.AND || mandatory.op==Op.NOT) &&
                        (narrowed.textBounds()!=null && !Objects.equals(column.textBounds(),narrowed.textBounds()) ||
                                narrowed.range!=null && !Objects.equals(column.range,narrowed.range) ||
                                narrowed.times!=null && !Objects.equals(column.times,narrowed.times) ||
                                narrowed.civilRange()!=null && !Objects.equals(column.civilRange(),narrowed.civilRange())))
                    narrowed=filter(narrowed,0,budget,graph,db);
                if (narrowed.range!=null && narrowed.range!=column.range) {
                    NumericRange discrete=narrowed.range.discrete(column.type());
                    if (discrete!=narrowed.range)
                        narrowed=new QueryContract.Column(column.value,column.label,column.labelSpan,narrowed.nullability,false,discrete);
                }
                results.add(narrowed);
            } else results.add(column);
        }
        if ((mandatory.op==Op.AND || mandatory.op==Op.EQ && representatives!=null) && !results.isEmpty())
            mandatory.propagateEqualities(results,graph,db,budget,representatives);
        return Collections.unmodifiableList(results);
    }

    // Only mandatory equalities in this scope connect domains. Do not transfer
    // restrictions through competing branches, nullable equality or a widening cast.
    private void propagateEqualities(List<QueryContract.Column> results,QueryContract graph,Dialect db,int[] budget,
                                     Map<Scalar,Scalar> representatives) {
        Map<Scalar,List<Scalar>> edges=new HashMap<>();
        Deque<Condition> terms=new ArrayDeque<>();
        terms.push(this);
        while (!terms.isEmpty()) {
            if (--budget[0]<0) return;
            Condition term=terms.pop().mandatoryTerm();
            if (term.op==Op.AND) {
                terms.push(term.second);
                terms.push(term.first);
            } else if (term.op==Op.EQ && term.left instanceof Scalar && term.right instanceof Scalar) {
                Scalar a=(Scalar)term.left,b=(Scalar)term.right;
                if (!a.directKey() || !b.directKey() || a.equals(b)) continue;
                boolean numeric=a.type.knownNumericDomain(db) && b.type.knownNumericDomain(db) &&
                        (a.type.sameNumericDomain(b.type) || SqlType.exactEnvelope(Arrays.asList(a,b),db)!=null);
                boolean text=a.portableBinaryOrder() && b.portableBinaryOrder() && a.type.sameDomain(b.type);
                if (!numeric && !text && (!a.type.sameTemporalDomain(b.type) ||
                        !a.provenCivilInput() || !b.provenCivilInput())) continue;
                edges.computeIfAbsent(a,k->new ArrayList<>()).add(b);
                edges.computeIfAbsent(b,k->new ArrayList<>()).add(a);
            }
        }
        if (edges.isEmpty()) return;
        Map<Scalar,QueryContract.Column> domains=new HashMap<>();
        for (int i=0;i<results.size();i++) {
            QueryContract.Column output=results.get(i);
            if (!(output.value instanceof Scalar) || output.nullability==TypedValue.Nullability.NULL_ONLY) continue;
            Scalar field=(Scalar)output.value;
            if (!edges.containsKey(field)) continue;
            if (!domains.containsKey(field)) {
                Set<Scalar> group=new LinkedHashSet<>();
                Deque<Scalar> pending=new ArrayDeque<>();
                pending.push(field);
                QueryContract.Column shared=output;
                while (!pending.isEmpty()) {
                    Scalar key=pending.pop();
                    if (!group.add(key)) continue;
                    pending.addAll(edges.get(key));
                    QueryContract.Column peer=filter(new QueryContract.Column(key,"",null),0,budget,graph,db);
                    if (budget[0]<0) return;
                    shared=equalDomain(shared,peer);
                    if (shared==null) return;
                }
                for (Scalar key:group) {
                    domains.put(key,shared);
                    if (representatives!=null) representatives.put(key,field);
                }
            }
            QueryContract.Column narrowed=equalDomain(output,domains.get(field));
            if (narrowed!=null) results.set(i,narrowed);
        }
    }

    private static QueryContract.Column equalDomain(QueryContract.Column output,QueryContract.Column peer) {
        if (peer.nullability==TypedValue.Nullability.NULL_ONLY) return null;
        if (output.type().family==SqlType.Family.TIME) {
            if (output.times==null || peer.times==null) return null;
            TemporalValue.TimeBounds shared=output.times.constrained(Op.EQ,peer.times,output.type());
            return shared==null?null:output.filteredTime(shared);
        }
        if (output.binaryOrder && peer.binaryOrder && output.type().verifiedVarchar()) {
            if (TextBounds.disjoint(output,peer)) return null;
            TextBounds shared=TextBounds.set(QueryContract.SetKind.INTERSECT,output,peer);
            return new QueryContract.Column(output.value,output.label,output.labelSpan,TypedValue.Nullability.NOT_NULL,
                    false,null,true,null,true,true,shared,TextBounds.intersectionValue(output,peer,shared));
        }
        NumericRange range=output.range;
        MetadataInput.CivilRange civil=output.civilRange();
        if (!output.type().sameNumericDomain(peer.type()) && output.type().exactNumericDomain() &&
                peer.type().exactNumericDomain()) {
            // Mixed decimal grids can intersect at only a subset of either
            // column. Keep sparse alternatives in the receiving SQL type.
            if (range==null && peer.range==null && !output.finite && !peer.finite &&
                    output.type().integer==null && peer.type().integer==null) return null;
            NumericRange local=range==null?NumericRange.declared(output.type()):range;
            NumericRange remote=peer.range==null?NumericRange.declared(peer.type()):peer.range;
            if (local==null || remote==null) return null;
            range=local.intersection(remote);
            if (range==null) return null;
            range=range.withChoiceType(output.type());
        } else if (peer.range!=null) {
            range=range==null?peer.range:range.intersection(peer.range);
            if (range==null) return null;
        } else if (peer.civilRange()!=null) {
            civil=civil==null?peer.civilRange():civil.intersection(peer.civilRange());
            if (civil==null) return null;
        }
        return new QueryContract.Column(output.value,output.label,output.labelSpan,
                TypedValue.Nullability.NOT_NULL,false,range,false,civil);
    }

    private static boolean filterable(Scalar value,Dialect db) {
        if (value.field==null || value.type==null || value.relation<0 || value.scopeDepth!=0) return false;
        if (value.type==value.field.type && (value.type.verifiedVarchar() || value.type.binaryCapacity() || value.type.decodedBinary())) return true;
        return value.directKey() && (value.type.knownNumericDomain(db) || value.provenCivilInput());
    }

    private QueryContract.Column filter(QueryContract.Column input,int depth,int[] budget,QueryContract graph,Dialect db) {
        return filter(input,depth,budget,graph,db,false);
    }

    private QueryContract.Column filter(QueryContract.Column input,int depth,int[] budget,QueryContract graph,Dialect db,
                                        boolean negative) {
        if (depth>=48 || --budget[0]<0 || input.nullability==TypedValue.Nullability.NULL_ONLY) return input;
        if (op==Op.NOT) return first.filter(input,depth+1,budget,graph,db,!negative);
        // A negative truth test also accepts UNKNOWN, unless the operand is two-valued.
        if (op==Op.IS_TRUE || op==Op.IS_NOT_TRUE) {
            boolean invert=(op==Op.IS_NOT_TRUE)!=negative;
            if (invert && (first.outcomes&UNKNOWN)!=0) return input;
            return first.filter(input,depth+1,budget,graph,db,invert);
        }
        if (op==Op.IN_QUERY && input.type().verifiedVarchar() && matchesTextKey(input,left)) {
            if (graph==null || query<0 || query>=graph.nodes.size()) return input;
            QueryContract.Node subquery=graph.nodes.get(query);
            if (subquery.columns==null || subquery.columns.size()!=1 ||
                    subquery.resultRows==0 || negative && subquery.minimumRows<1) return input;
            QueryContract.Column projected=subquery.columns.get(0);
            // Output rows of a positive membership test match a non-null
            // comparison. With NOT IN this only holds for nonempty input.
            if (!negative && input.printableKey() && projected.printableKey() &&
                    projected.portableBinaryOrder() && input.type().sameCharacterDomain(projected.type())) {
                QueryContract.Column match=matchingValues(input,Collections.singletonList(projected),false,budget);
                if (match!=null) return match;
            }
            return test(Op.IS_NOT_NULL,input.value,null).filter(input,depth+1,budget,graph,db);
        }
        if (negative && (op==Op.IN || op==Op.IN_QUERY) && input.value.sameValue(left))
            return excludeMembers(input,budget,db,graph);
        if (op==Op.NULL_SAFE_EQUAL) {
            TypedValue bound=input.value.sameValue(left)?right:input.value.sameValue(right)?left:null;
            if (bound==null) return input;
            TypedValue.Nullability state=bound.nullability();
            if (state==TypedValue.Nullability.NULL_ONLY)
                return test(negative?Op.IS_NOT_NULL:Op.IS_NULL,input.value,null).filter(input,depth+1,budget,graph,db);
            // DISTINCT from a nullable argument admits every non-null value
            // when the argument is NULL. No exclusion is then unconditional.
            if (negative && state!=TypedValue.Nullability.NOT_NULL) return input;
            Condition comparison=test(negative?Op.NE:Op.EQ,input.value,bound);
            if (input.nullability!=TypedValue.Nullability.NOT_NULL &&
                    (negative || state!=TypedValue.Nullability.NOT_NULL))
                comparison=logical(Op.OR,comparison,test(Op.IS_NULL,input.value,null));
            return comparison.filter(input,depth+1,budget,graph,db);
        }
        if (negative && op==Op.BETWEEN && members.size()==2 && input.value.sameValue(left)) {
            // NOT (x >= lo AND x <= hi) is true if either strict comparison
            // succeeds. An UNKNOWN arm cannot contribute a row on its own.
            Condition below=test(Op.LT,left,members.get(0)),above=test(Op.GT,left,members.get(1));
            Condition outside=members.get(0).nullability()==TypedValue.Nullability.NULL_ONLY?above:
                    members.get(1).nullability()==TypedValue.Nullability.NULL_ONLY?below:logical(Op.OR,below,above);
            return outside.filter(input,depth+1,budget,graph,db);
        }
        if (op==Op.LIKE && input.type().verifiedVarchar() && input.printableKey())
            return filterPattern(input,negative,budget);
        Op predicate=negative?complement(op):op;
        if (predicate==null) return input;
        if (predicate==Op.AND) {
            QueryContract.Column narrowed=first.filter(input,depth+1,budget,graph,db,negative);
            return second.filter(narrowed,depth+1,budget,graph,db,negative);
        }
        if (predicate==Op.OR) {
            Condition only=soleAlternative(!negative);
            if (only!=null) return only.filter(input,depth+1,budget,graph,db,negative);
            QueryContract.Column a=first.filter(input,depth+1,budget,graph,db,negative);
            QueryContract.Column b=second.filter(input,depth+1,budget,graph,db,negative);
            if (a==input || b==input) return input;
            if (input.type().family==SqlType.Family.TIME)
                return a.combineTimes(b,QueryContract.SetKind.UNION_ALL,TypedValue.alternativeNullability(Arrays.asList(a,b)));
            if (input.type().decodedBinary()) return a.combineBytes(b,QueryContract.SetKind.UNION_ALL,
                    TypedValue.alternativeNullability(Arrays.asList(a,b)));
            NumericRange range;
            if (a.nullability==TypedValue.Nullability.NULL_ONLY) range=b.range;
            else if (b.nullability==TypedValue.Nullability.NULL_ONLY) range=a.range;
            else range=a.range==null || b.range==null?null:a.range.unionRows(b.range,input.type());
            return new QueryContract.Column(input.value,input.label,input.labelSpan,
                    TypedValue.alternativeNullability(Arrays.asList(a,b)),false,range,
                    input.excludesEmptyText() || TypedValue.nonemptyAlternatives(Arrays.asList(a,b)),
                    MetadataInput.CivilRange.alternatives(Arrays.asList(a,b)),input.binaryOrder,input.printableKey(),
                    TextBounds.alternatives(Arrays.asList(a,b)),TextBounds.setValue(QueryContract.SetKind.UNION_ALL,a,b));
        }
        if (input.type().verifiedVarchar()) {
            QueryContract.Column matching=matchingText(input,predicate,budget);
            if (matching!=null) return matching;
            TypedValue measured=left;
            TextLength length=TextLength.measurement(left,input.value);
            if (length==null) {
                measured=right;
                length=TextLength.measurement(right,input.value);
            }
            if (length!=null && measured.numericRange()!=null) {
                // Reuse numeric comparison, negation and membership semantics without
                // feeding the narrowed length back into the expression being checked.
                QueryContract.Column metric=length.metric(measured,input);
                if (metric==null) return input;
                QueryContract.Column allowed=filter(metric,depth+1,budget,graph,db,negative);
                if (allowed==metric) return input;
                if (allowed.nullability==TypedValue.Nullability.NULL_ONLY)
                    return new QueryContract.Column(input.value,input.label,input.labelSpan,allowed.nullability,false,null);
                if (allowed.range==null || allowed.nullability!=TypedValue.Nullability.NOT_NULL) return input;
                TextBounds bounds=length.constrain(input,allowed.range);
                if (bounds==null) return input;
                return new QueryContract.Column(input.value,input.label,input.labelSpan,allowed.nullability,false,null,
                        input.excludesEmptyText() || bounds.characters.min.signum()>0 || bounds.bytes.min.signum()>0,
                        null,input.binaryOrder,input.printableKey(),bounds,input.knownText());
            }
        }
        boolean lhs=input.value.sameValue(left);
        if (!lhs && !input.value.sameValue(right)) return input;
        if (predicate==Op.IS_NULL)
            return new QueryContract.Column(input.value,input.label,input.labelSpan,TypedValue.Nullability.NULL_ONLY,false,null);
        if (input.type().decodedBinary()) {
            if (predicate==Op.IS_NOT_NULL) return input.matchingBytes(Collections.emptySet(),false);
            if (predicate==Op.EQ || predicate==Op.NE) {
                TypedValue compared=lhs?right:left;
                Set<BinaryValue.Key> keys=compared.binaryDomain();
                // A choice of several possible operands cannot exclude any one unconditionally.
                if (predicate==Op.NE && keys.size()!=1) keys=Collections.emptySet();
                return input.matchingBytes(keys,predicate==Op.NE);
            }
            if (predicate==Op.IN_QUERY && graph!=null && query>=0 && query<graph.nodes.size()) {
                List<QueryContract.Column> projected=graph.nodes.get(query).columns;
                if (projected!=null && projected.size()==1) return input.matchingBytes(projected.get(0).binaryDomain(),false);
            }
            if (predicate==Op.IN) {
                Set<BinaryValue.Key> keys=new HashSet<>();
                for (TypedValue value:members) {
                    if (value.nullability()==TypedValue.Nullability.NULL_ONLY) continue;
                    Set<BinaryValue.Key> domain=value.binaryDomain();
                    if (domain.isEmpty() || (budget[0]-=domain.size())<0) return input;
                    keys.addAll(domain);
                    if (keys.size()>64) return input;
                }
                return input.matchingBytes(keys,false);
            }
            return input;
        }
        if (input.type().verifiedVarchar() || input.type().binaryCapacity()) {
            if (predicate!=Op.IS_NOT_NULL) return input;
            return new QueryContract.Column(input.value,input.label,input.labelSpan,TypedValue.Nullability.NOT_NULL,
                    false,null,input.excludesEmptyText(),null,input.binaryOrder,input.printableKey(),input.textBounds(),input.knownText());
        }
        QueryContract.Column member=null;
        if (predicate==Op.IN_QUERY) {
            if (graph==null || query<0 || query>=graph.nodes.size()) return input;
            List<QueryContract.Column> columns=graph.nodes.get(query).columns;
            if (columns==null || columns.size()!=1) return input;
            member=columns.get(0);
        }
        if (input.times!=null)
            return filterTime(input,lhs?predicate:reversed(predicate),member!=null?member:lhs?right:left,budget);
        if (input.civilRange()!=null)
            return filterCivil(input,lhs?predicate:reversed(predicate),member!=null?member:lhs?right:left,budget);
        NumericRange restriction=null;
        if (predicate==Op.IN_QUERY) {
            restriction=member.range;
            if (restriction==null) return input;
            if (!input.type().sameNumericDomain(member.type())) {
                // A wider subquery cannot widen the filtered outer column.
                // Intersect grids before carrying sparse matching values.
                if (!input.type().knownNumericDomain(db) || !finiteDomain(input,db)) return input;
                restriction=restriction.intersection(NumericRange.declared(input.type()));
                if (restriction==null) return input;
                restriction=restriction.withChoiceType(input.type());
            }
        } else if (predicate==Op.EQ || predicate==Op.IN) {
            List<TypedValue> values=predicate==Op.IN?members:Collections.singletonList(lhs?right:left);
            if (values.size()>64 || (budget[0]-=values.size())<0) return input;
            for (TypedValue item:values) {
                if (item.nullability()==TypedValue.Nullability.NULL_ONLY) continue;
                NumericRange range=comparableBounds(input,item,db);
                if (range==null) return input;
                range=range.intersection(NumericRange.declared(input.type()));
                if (range==null) continue;
                range=range.withChoiceType(input.type());
                restriction=restriction==null?range:restriction.unionRows(range,input.type());
            }
            if (restriction==null) return input;
        } else if (predicate==Op.BETWEEN && members.size()==2) {
            TypedValue lo=members.get(0),hi=members.get(1);
            NumericRange lower=comparableBounds(input,lo,db),upper=comparableBounds(input,hi,db);
            if (lower==null || upper==null || lower.min.compareTo(upper.max)>0) return input;
            restriction=NumericRange.declared(input.type()).constrained(Op.GE,lower.min,input.type());
            if (restriction==null) return input;
            restriction=restriction.constrained(Op.LE,upper.max,input.type());
            if (restriction==null) return input;
        } else if (predicate==Op.GT || predicate==Op.GE || predicate==Op.LT || predicate==Op.LE || predicate==Op.NE) {
            TypedValue bound=lhs?right:left;
            NumericRange bounds=comparableBounds(input,bound,db);
            if (bounds==null) return input;
            Op direction=lhs?predicate:reversed(predicate);
            // Retain every possible caller. A non-singleton exclusion cannot remove a point.
            java.math.BigDecimal endpoint=direction==Op.NE?bounds.exact():
                    direction==Op.GT || direction==Op.GE?bounds.min:bounds.max;
            if (endpoint==null) return input;
            NumericRange original=input.range;
            if (original==null) {
                if (!finiteDomain(input,db)) return input;
                original=NumericRange.declared(input.type());
            }
            restriction=original.constrained(direction,endpoint,input.type());
            if (restriction==null) return input;
        } else if (predicate!=Op.IS_NOT_NULL) return input;
        NumericRange range=input.range;
        if (restriction!=null) {
            range=range==null?restriction:range.intersection(restriction);
            if (range==null) return input;
        }
        return new QueryContract.Column(input.value,input.label,input.labelSpan,TypedValue.Nullability.NOT_NULL,false,range);
    }

    private static boolean finiteDomain(QueryContract.Column input,Dialect db) {
        return !input.type().needsFiniteEvidence(db) || input.finite;
    }

    private static NumericRange comparableBounds(QueryContract.Column input,TypedValue bound,Dialect db) {
        if (bound==null || bound.nullability()==TypedValue.Nullability.NULL_ONLY ||
                SqlType.exactEnvelope(Arrays.asList(input,bound),db)==null) return null;
        NumericRange range=NumericRange.projected(bound);
        return range!=null && range.fits(bound.type())?range:null;
    }

    private QueryContract.Column filterTime(QueryContract.Column input,Op predicate,TypedValue bound,int[] budget) {
        if (predicate==Op.IS_NOT_NULL) return input.filteredTime(input.times);
        if (predicate==null) return input;
        TemporalValue.TimeBounds range=input.times;
        if (predicate==Op.IN || predicate==Op.BETWEEN) {
            if (members.size()>64 || (budget[0]-=members.size())<0) return input;
            TemporalValue.TimeBounds union=null;
            if (predicate==Op.BETWEEN && members.size()!=2) return input;
            for (int i=0;i<members.size();i++) {
                TypedValue item=members.get(i);
                if (predicate==Op.IN && item.nullability()==TypedValue.Nullability.NULL_ONLY) continue;
                if (!input.type().sameTemporalDomain(item.type())) return input;
                TemporalValue.TimeBounds times=TemporalValue.TimeBounds.of(item);
                if (times==null) return input;
                if (predicate==Op.IN)
                    union=union==null?times:TemporalValue.TimeBounds.combine(union,times,QueryContract.SetKind.UNION_ALL);
                else {
                    range=range.constrained(i==0?Op.GE:Op.LE,times,input.type());
                    if (range==null) return input;
                }
            }
            if (predicate==Op.IN) range=range.constrained(predicate,union,input.type());
        } else {
            if (bound==null || !input.type().sameTemporalDomain(bound.type())) return input;
            range=range.constrained(predicate,TemporalValue.TimeBounds.of(bound),input.type());
        }
        return input.filteredTime(range);
    }

    private QueryContract.Column filterCivil(QueryContract.Column input,Op predicate,TypedValue bound,int[] budget) {
        MetadataInput.CivilRange dates=input.civilRange();
        if (predicate==Op.IN || predicate==Op.BETWEEN) {
            if (members.size()>64 || (budget[0]-=members.size())<0) return input;
            for (TypedValue item:members)
                if (item.nullability()!=TypedValue.Nullability.NULL_ONLY &&
                        !input.type().sameTemporalDomain(item.type())) return input;
            if (predicate==Op.IN) {
                MetadataInput.CivilRange joined=MetadataInput.CivilRange.alternatives(members);
                if (joined==null) return input;
                dates=dates.intersection(joined);
            } else {
                if (members.size()!=2) return input;
                dates=dates.constrained(Op.GE,members.get(0).civilRange(),false);
                if (dates!=null) dates=dates.constrained(Op.LE,members.get(1).civilRange(),false);
            }
        } else if (predicate!=Op.IS_NOT_NULL) {
            if (bound==null || !input.type().sameTemporalDomain(bound.type())) return input;
            dates=dates.constrained(predicate,bound.civilRange(),input.type().family==SqlType.Family.DATE);
        }
        if (dates==null) return input;
        return new QueryContract.Column(input.value,input.label,input.labelSpan,TypedValue.Nullability.NOT_NULL,
                false,null,false,dates);
    }

    // A binary comparison of printable, unpadded keys constrains the exact
    // emitted text. The comparison's COLLATE does not change the SELECT domain.
    private QueryContract.Column filterPattern(QueryContract.Column input,boolean negative,int[] budget) {
        NumericRange union=null;
        String exact=null;
        boolean firstPattern=true;
        for (int i=-2;i<members.size();i+=2) {
            if (--budget[0]<0) return input;
            TypedValue operand=i<0?left:members.get(i);
            TypedValue pattern=i<0?right:members.get(i+1);
            if (!matchesTextKey(input,operand) || !(pattern instanceof TextPattern)) return input;
            if (pattern.nullability()==TypedValue.Nullability.NULL_ONLY) continue;
            TextPattern candidate=(TextPattern)pattern;
            long capacity=input.type().characterLimit(false,true);
            NumericRange lengths=negative?TextValue.lengths(1,capacity):candidate.matchedLengths(capacity);
            if (lengths==null) continue;
            String literal=negative?null:candidate.matchedLiteral();
            if (firstPattern) exact=literal;
            else if (!Objects.equals(exact,literal)) exact=null;
            firstPattern=false;
            union=TextBounds.alternatives(union,lengths);
        }
        QueryContract.Column match=matchingDomain(input,union,exact,null);
        return match==null?input:match;
    }

    private QueryContract.Column matchingText(QueryContract.Column input,Op predicate,int[] budget) {
        if (!input.printableKey() || predicate!=Op.EQ && predicate!=Op.IN && predicate!=Op.BETWEEN) return null;
        boolean lhs=matchesTextKey(input,left);
        if (predicate==Op.EQ) {
            if (!lhs && !matchesTextKey(input,right)) return null;
            return matchingValues(input,Collections.singletonList(lhs?right:left),false,budget);
        }
        if (!lhs || members==null || members.isEmpty() || predicate==Op.BETWEEN && members.size()!=2) return null;
        return matchingValues(input,members,predicate==Op.BETWEEN,budget);
    }

    // A positive comparison can only emit a non-null member. Keep the
    // feasible lengths even when the surviving spelling is not unique.
    // BETWEEN includes interior strings and needs identical endpoints.
    private static QueryContract.Column matchingValues(QueryContract.Column input,List<? extends TypedValue> values,
                                                       boolean between,int[] budget) {
        NumericRange.Outcomes lengths=new NumericRange.Outcomes();
        boolean seen=false;
        Set<String> accepted=new TreeSet<>();
        String exact=null;
        for (TypedValue value:values) {
            if (value==null || --budget[0]<0) return null;
            for (TypedValue choice:TextValue.comparisonChoices(value)) {
                if (choice==null || --budget[0]<0) return null;
                if (choice.nullability()==TypedValue.Nullability.NULL_ONLY) {
                    if (between) return null;
                    continue;
                }
                String text=choice.knownText();
                if (TypedValue.printableKey(text)) {
                    lengths.add(TextValue.lengths(text.length(),text.length()));
                    if (accepted!=null) {
                        if (text.length()>TextBounds.MAX_VALUE_UNITS || accepted.size()>=TextBounds.MAX_VALUES) accepted=null;
                        else accepted.add(text);
                    }
                } else {
                    accepted=null;
                    if (text!=null || between || !choice.printableKey()) return null;
                    TextBounds bounds=choice.textBounds();
                    if (bounds==null || bounds.characters==null) return null;
                    lengths.add(bounds.characters);
                }
                if (!seen) exact=text;
                else if (!Objects.equals(exact,text)) exact=null;
                seen=true;
                if (between && exact==null) return null;
            }
        }
        return seen?matchingDomain(input,lengths.domain(TextBounds.LENGTH),exact,accepted):null;
    }

    private static QueryContract.Column matchingDomain(QueryContract.Column input,NumericRange lengths,String exact,
                                                        Set<String> accepted) {
        if (lengths==null) return null;
        // Printable keys are single-byte on the verified domains. Both
        // constraints must hold even when only one unit was filtered before.
        long capacity=input.type().characterLimit(false,true);
        if (capacity<1) return null;
        lengths=lengths.intersection(TextValue.lengths(1,capacity));
        TextBounds prior=input.textBounds();
        if (prior!=null && lengths!=null && prior.characters!=null) lengths=lengths.intersection(prior.characters);
        if (prior!=null && lengths!=null && prior.bytes!=null) lengths=lengths.intersection(prior.bytes);
        if (lengths==null) return null;
        if (!TypedValue.printableKey(exact)) exact=null;
        if (input.knownText()!=null) {
            if (exact!=null && !exact.equals(input.knownText())) return null;
            exact=input.knownText();
            lengths=lengths.intersection(TextValue.lengths(exact.length(),exact.length()));
            if (lengths==null) return null;
        }
        TextBounds narrowed=TextBounds.of(lengths,lengths).restrict(prior,
                exact==null?accepted:Collections.singleton(exact));
        if (narrowed==null) return null;
        if (exact==null && narrowed.alternatives.size()==1) exact=narrowed.alternatives.iterator().next();
        return new QueryContract.Column(input.value,input.label,input.labelSpan,TypedValue.Nullability.NOT_NULL,
                false,null,true,null,input.binaryOrder,true,narrowed,exact);
    }

    private static boolean matchesTextKey(QueryContract.Column column,TypedValue operand) {
        if (operand instanceof TextValue) {
            Scalar key=((TextValue)operand).binaryOrderColumn();
            return key!=null && column.value.sameValue(key);
        }
        return operand!=null && column.binaryOrder && column.value.sameValue(operand);
    }

    private QueryContract.Column excludeMembers(QueryContract.Column input,int[] budget,Dialect db,QueryContract graph) {
        if (input.type().decodedBinary()) {
            Set<BinaryValue.Key> excluded=new HashSet<>();
            if (op==Op.IN_QUERY) {
                if (graph==null || query<0 || query>=graph.nodes.size()) return input;
                QueryContract.Node source=graph.nodes.get(query);
                // An empty subquery accepts NULL NOT IN as well. A finite upper
                // domain does not establish which members the query produced.
                if (source.minimumRows<1 || source.columns==null || source.columns.size()!=1) return input;
                QueryContract.Column output=source.columns.get(0);
                if (output.nullability==TypedValue.Nullability.NOT_NULL && output.binaryDomain().size()==1)
                    excluded.addAll(output.binaryDomain());
            } else {
                if (members.isEmpty() || members.size()>64 || (budget[0]-=members.size())<0) return input;
                for (TypedValue item:members) {
                    Set<BinaryValue.Key> domain=item.binaryDomain();
                    if (domain.size()==1 && item.nullability()==TypedValue.Nullability.NOT_NULL) excluded.addAll(domain);
                }
            }
            return input.matchingBytes(excluded,true);
        }
        if (input.times!=null) {
            List<? extends TypedValue> candidates=members;
            if (op==Op.IN_QUERY) {
                if (graph==null || query<0 || query>=graph.nodes.size()) return input;
                QueryContract.Node source=graph.nodes.get(query);
                if (source.minimumRows<1 || source.columns==null || source.columns.size()!=1) return input;
                candidates=source.columns;
            }
            if (candidates.isEmpty() || candidates.size()>64 || (budget[0]-=candidates.size())<0) return input;
            Set<Long> excluded=new HashSet<>();
            for (TypedValue item:candidates) {
                TemporalValue.TimeBounds bounds=TemporalValue.TimeBounds.of(item);
                if (item.nullability()!=TypedValue.Nullability.NOT_NULL || bounds==null ||
                        !bounds.first.equals(bounds.last) || !input.type().sameTemporalDomain(item.type())) return input;
                excluded.add(bounds.first.toNanoOfDay());
            }
            return input.filteredTime(input.times.excluding(excluded,input.type()));
        }
        if (op==Op.IN && input.type().family==SqlType.Family.DATE && input.civilRange()!=null) {
            if (members.isEmpty() || members.size()>64 || (budget[0]-=members.size())<0) return input;
            Set<java.time.LocalDate> excluded=new HashSet<>();
            for (TypedValue item:members) {
                MetadataInput.CivilRange day=item.civilRange();
                if (item.nullability()!=TypedValue.Nullability.NOT_NULL || day==null ||
                        !day.min.equals(day.max) || !input.type().sameTemporalDomain(item.type())) return input;
                excluded.add(day.min);
            }
            MetadataInput.CivilRange dates=input.civilRange().excluding(excluded);
            if (dates==null) return input;
            return new QueryContract.Column(input.value,input.label,input.labelSpan,TypedValue.Nullability.NOT_NULL,
                    false,null,false,dates);
        }
        if (!input.type().knownNumericDomain(db)) return input;
        List<java.math.BigDecimal> excluded;
        if (op==Op.IN_QUERY) {
            if (membershipRows==null) return input;
            excluded=membershipRows.exclusionKeys();
        } else {
            if (members.size()>64) return input;
            excluded=new ArrayList<>(members.size());
            for (TypedValue item:members) {
                if (comparableBounds(input,item,db)==null || item.nullability()!=TypedValue.Nullability.NOT_NULL ||
                        item.knownNumber()==null) return input;
                excluded.add(item.knownNumber());
            }
        }
        // NULL survives NOT IN (empty set). A NULL member also prevents a true comparison.
        if (excluded.isEmpty() || (budget[0]-=excluded.size())<0) return input;
        NumericRange range=input.range;
        if (range==null) {
            if (!finiteDomain(input,db)) return input;
            range=NumericRange.declared(input.type());
        }
        range=range.excluding(excluded,input.type());
        if (range==null) return input;
        return new QueryContract.Column(input.value,input.label,input.labelSpan,TypedValue.Nullability.NOT_NULL,false,range);
    }

    private static Op complement(Op op) {
        switch (op) {
            case AND: return Op.OR;
            case OR: return Op.AND;
            case IS_NULL: return Op.IS_NOT_NULL;
            case IS_NOT_NULL: return Op.IS_NULL;
            case EQ: return Op.NE;
            case NE: return Op.EQ;
            case GT: return Op.LE;
            case GE: return Op.LT;
            case LT: return Op.GE;
            case LE: return Op.GT;
            default: return null;
        }
    }

    static Op reversed(Op op) {
        switch (op) {
            case GT: return Op.LT;
            case GE: return Op.LE;
            case LT: return Op.GT;
            case LE: return Op.GE;
            default: return op;
        }
    }

    static Condition logical(Op op,Condition a,Condition b) {
        return new Condition(op,a,b,null,null,logic(op,a.truth,b==null?null:b.truth));
    }
    static Truth logic(Op op,Truth x,Truth y) {
        if (op==Op.NOT) return x==Truth.TRUE?Truth.FALSE:x==Truth.FALSE?Truth.TRUE:x;
        if (op==Op.IS_TRUE || op==Op.IS_NOT_TRUE)
            return x==Truth.UNRESOLVED?x:bool(op==Op.IS_TRUE?x==Truth.TRUE:x!=Truth.TRUE);
        if (op==Op.AND && (x==Truth.FALSE || y==Truth.FALSE)) return Truth.FALSE;
        if (op==Op.OR && (x==Truth.TRUE || y==Truth.TRUE)) return Truth.TRUE;
        if (x==Truth.UNRESOLVED || y==Truth.UNRESOLVED) return Truth.UNRESOLVED;
        if (x==Truth.SQL_UNKNOWN || y==Truth.SQL_UNKNOWN) return Truth.SQL_UNKNOWN;
        return op==Op.AND?Truth.TRUE:Truth.FALSE;
    }
    private static int scalarOrder(String left,String right) {
        int a=0,b=0;
        while (a<left.length() && b<right.length()) {
            int x=left.codePointAt(a),y=right.codePointAt(b);
            if (x!=y) return Integer.compare(x,y);
            a+=Character.charCount(x);
            b+=Character.charCount(y);
        }
        return Integer.compare(left.length()-a,right.length()-b);
    }

    // A missing row evaluation has no known value. A SQL NULL on either
    // side still fixes an ordinary comparison to UNKNOWN, even under NOT.
    static Truth evaluatedComparison(Op op,Scalar left,Scalar right) {
        if (op==Op.NULL_SAFE_EQUAL)
            return left==null || right==null?Truth.UNRESOLVED:nullSafeEqual(left,right).truth;
        if (left!=null && left.nullability()==TypedValue.Nullability.NULL_ONLY ||
                right!=null && right.nullability()==TypedValue.Nullability.NULL_ONLY) return Truth.SQL_UNKNOWN;
        return left==null || right==null?Truth.UNRESOLVED:compare(op,left,right);
    }

    static Truth compare(Op op,TypedValue left,TypedValue right) {
        if (left instanceof TextValue || right instanceof TextValue) {
            List<? extends TypedValue> a=TextValue.comparisonChoices(left),b=TextValue.comparisonChoices(right);
            if ((long)a.size()*b.size()>64) return Truth.UNRESOLVED;
            if (a.size()>1 || b.size()>1) {
                Truth common=null;
                for (TypedValue x:a) for (TypedValue y:b) {
                    Truth current=compareOne(op,x,y);
                    if (common!=null && common!=current) return Truth.UNRESOLVED;
                    common=current;
                }
                if (common!=null) return common;
            }
        }
        return compareOne(op,left,right);
    }

    private static Truth compareOne(Op op,TypedValue left,TypedValue right) {
        if (op==Op.IS_NULL || op==Op.IS_NOT_NULL) {
            if (left.nullability()==TypedValue.Nullability.NULL_ONLY) return bool(op==Op.IS_NULL);
            if (left.nullability()==TypedValue.Nullability.NOT_NULL) return bool(op==Op.IS_NOT_NULL);
            return Truth.UNRESOLVED;
        }
        if (left.nullability()==TypedValue.Nullability.NULL_ONLY || right.nullability()==TypedValue.Nullability.NULL_ONLY) return Truth.SQL_UNKNOWN;
        if (left.nullability()!=TypedValue.Nullability.NOT_NULL || right.nullability()!=TypedValue.Nullability.NOT_NULL)
            return Truth.UNRESOLVED;
        return comparePresent(op,left,right);
    }

    private static Truth comparePresent(Op op,TypedValue left,TypedValue right) {
        if ((op==Op.EQ || op==Op.NE) && left.type()!=null && left.type().decodedBinary() &&
                left.type().sameDomain(right.type())) {
            Set<BinaryValue.Key> a=left.binaryDomain(),b=right.binaryDomain();
            if (a.isEmpty() || b.isEmpty()) return Truth.UNRESOLVED;
            if (Collections.disjoint(a,b)) return bool(op==Op.NE);
            return a.size()==1 && b.size()==1?bool(op==Op.EQ):Truth.UNRESOLVED;
        }
        if (left.knownText()!=null && left.knownText().equals(right.knownText()))
            return bool(op==Op.EQ || op==Op.LE || op==Op.GE);
        int low,high;
        MetadataInput.CivilRange dates=left.civilRange(),other=right.civilRange();
        if (left.knownText()!=null && right.knownText()!=null &&
                (left.portableBinaryOrder() && right.portableBinaryOrder() ||
                left instanceof TextValue && right instanceof TextValue &&
                (((TextValue)left).op==TextValue.Op.BINARY_COLLATION || ((TextValue)right).op==TextValue.Op.BINARY_COLLATION))) {
            low=high=scalarOrder(left.knownText(),right.knownText());
        } else if (left.type()!=null && left.type().family==SqlType.Family.TIME &&
                left.type().sameTemporalDomain(right.type())) {
            TemporalValue.TimeBounds a=TemporalValue.TimeBounds.of(left),b=TemporalValue.TimeBounds.of(right);
            if (a==null || b==null) return Truth.UNRESOLVED;
            low=a.first.compareTo(b.last);
            high=a.last.compareTo(b.first);
        } else if (dates!=null && other!=null) {
            low=dates.min.compareTo(other.max);
            high=dates.max.compareTo(other.min);
            // Inclusive day bounds cannot establish equality or order within a timestamp's day.
            if (left.type().family!=SqlType.Family.DATE && low<=0 && high>=0) return Truth.UNRESOLVED;
        } else {
            ArithmeticValue.Relation relation=ArithmeticValue.relation(left,right);
            if (relation==ArithmeticValue.Relation.EQUAL) return bool(op==Op.EQ || op==Op.LE || op==Op.GE);
            NumericRange a=NumericRange.projected(left),b=NumericRange.projected(right);
            if (a==null || b==null) return Truth.UNRESOLVED;
            switch (relation) {
                case OPPOSITE:
                    if ((op==Op.EQ || op==Op.NE) && (a.excludesZero || b.excludesZero))
                        return bool(op==Op.NE);
                    break;
                case NOT_LESS: case NEG_ABS_RIGHT:
                    if (op==Op.GE || op==Op.LT) return bool(op==Op.GE);
                    break;
                case NOT_GREATER: case NEG_ABS_LEFT:
                    if (op==Op.LE || op==Op.GT) return bool(op==Op.LE);
                    break;
                default: break;
            }
            low=a.min.compareTo(b.max);
            high=a.max.compareTo(b.min);
            if ((op==Op.EQ || op==Op.NE) && low<=0 && high>=0 && (low!=0 || high!=0) &&
                    NumericRange.disjoint(left,right,a,b)) return bool(op==Op.NE);
        }
        switch (op) {
            case EQ: case NE:
                if (low>0 || high<0) return bool(op==Op.NE);
                if (low==0 && high==0) return bool(op==Op.EQ);
                return Truth.UNRESOLVED;
            case LT: return high<0?Truth.TRUE:low>=0?Truth.FALSE:Truth.UNRESOLVED;
            case LE: return high<=0?Truth.TRUE:low>0?Truth.FALSE:Truth.UNRESOLVED;
            case GT: return low>0?Truth.TRUE:high<=0?Truth.FALSE:Truth.UNRESOLVED;
            case GE: return low>=0?Truth.TRUE:high<0?Truth.FALSE:Truth.UNRESOLVED;
            default: throw new IllegalArgumentException("Expected a comparison");
        }
    }
    static Condition presence(JsonPresence value) {
        return new Condition(Op.JSON_EXISTS,null,null,value,null,value.truth);
    }
    static Condition test(Op op,TypedValue left,TypedValue right) {
        return new Condition(op,null,null,left,right,compare(op,left,right));
    }
    static Condition nullSafeEqual(TypedValue left,TypedValue right) {
        // The scope has already applied outer-join null extension to both column references.
        if (left.nullability()==TypedValue.Nullability.NOT_NULL && right.nullability()==TypedValue.Nullability.NOT_NULL &&
                left.type()!=null && left.type().sameDomain(right.type()) &&
                (left.type().integer!=null || left.type().family==SqlType.Family.EXACT_DECIMAL ||
                        left.type().temporal() && left.provenCivilInput() && right.provenCivilInput()))
            return test(Op.EQ,left,right);
        Truth truth;
        if (left.nullability()==TypedValue.Nullability.NULL_ONLY) truth=compare(Op.IS_NULL,right,null);
        else if (right.nullability()==TypedValue.Nullability.NULL_ONLY) truth=compare(Op.IS_NULL,left,null);
        else truth=compare(Op.EQ,left,right);
        return new Condition(Op.NULL_SAFE_EQUAL,null,null,left,right,truth);
    }
    static Condition compareMany(Op op,TypedValue value,List<TypedValue> members,boolean negated) {
        // The same left operand participates in every comparison in a branch.
        // Combining across branches first would invent impossible IN/BETWEEN matches.
        List<? extends TypedValue> choices=value instanceof TextValue?TextValue.comparisonChoices(value):
                value.numericAlternatives().isEmpty()?Collections.singletonList(value):NumericRange.leaves(value);
        int domain=membership(op,value,members);
        if (choices.size()>1 && (long)choices.size()*members.size()<=256)
            domain=refineMembership(domain,op,value,choices,members);
        // Retain gaps in a projected numeric domain. Only enumerate a complete,
        // bounded grid, never a sample. The interval proof also retains equality
        // between two reads of the same input, lost when evaluating literal points.
        // A marker remains a single physical bind. Evaluating its proved
        // alternatives here does not duplicate it in the generated SQL.
        if (Integer.bitCount(domain)>1) {
            List<TypedValue> points=membershipPoints(value,members.size());
            if (!points.isEmpty()) domain=refineMembership(domain,op,value,points,members);
        }
        Condition predicate=new Condition(op,null,null,value,null,domain,Collections.unmodifiableList(new ArrayList<>(members)));
        return negated?logical(Op.NOT,predicate,null):predicate;
    }
    private static List<TypedValue> membershipPoints(TypedValue value,int comparisons) {
        if (comparisons<=0 || comparisons>256 || value.nullability()==TypedValue.Nullability.NULL_ONLY ||
                !value.safeToRepeat() && !(value instanceof Scalar && ((Scalar)value).origin==Scalar.Origin.BIND))
            return Collections.emptyList();
        NumericRange range=value.numericRange();
        if (range==null || range.exact()!=null) return Collections.emptyList();
        long count=range.cardinalityBound();
        if (count<=0 || count>64 || count*comparisons>256) return Collections.emptyList();
        return range.discrete(value.type()).choices;
    }

    private static int refineMembership(int original,Op op,TypedValue value,List<? extends TypedValue> choices,
                                        List<TypedValue> members) {
        int domain=value.nullability()==TypedValue.Nullability.NOT_NULL?0:UNKNOWN;
        for (TypedValue branch:choices) {
            domain|=membership(op,branch,members);
            if ((domain&original)==original) return original;
        }
        int refined=domain&original;
        return refined==0?ANY:refined;
    }

    private static int membership(Op op,TypedValue value,List<TypedValue> members) {
        if (op==Op.BETWEEN) return combine(Op.AND,comparisonOutcomes(Op.GE,value,members.get(0)),
                comparisonOutcomes(Op.LE,value,members.get(1)));
        int result=NO;
        for (TypedValue member:members) {
            result=combine(Op.OR,result,comparisonOutcomes(Op.EQ,value,member));
            if (result==YES) break;
        }
        return result;
    }
    static Condition formattedNullTest(boolean negated,FormattedTimestamp value) {
        return test(negated?Op.IS_NOT_NULL:Op.IS_NULL,value,null);
    }
    static Condition like(List<List<TextValue>> rows,Character escape,Dialect from,Dialect to,int at,boolean negated)
            throws SqlProblem {
        return like(rows,escape,from,to,at,negated,null);
    }

    static Condition like(List<List<TextValue>> rows,Character escape,Dialect from,Dialect to,int at,boolean negated,
                          TextPattern.DigitSearch sourceRegex) throws SqlProblem {
        if (rows.isEmpty()) throw new SqlProblem("BIND_CHARACTER_DOMAIN_REQUIRED",at);
        Map<TextValue,TextPattern> patterns=new IdentityHashMap<>();
        List<TypedValue> operands=new ArrayList<>(2*rows.size());
        int domain=0;
        for (List<TextValue> row:rows) {
            if (row==null || row.size()!=2 || row.get(0)==null || row.get(1)==null)
                throw new SqlProblem("BIND_CHARACTER_DOMAIN_REQUIRED",at);
            TextValue input=row.get(0),expression=row.get(1);
            TextPattern pattern=patterns.get(expression);
            if (pattern==null) {
                pattern=new TextPattern(expression,escape,at);
                patterns.put(expression,pattern);
            }
            if (sourceRegex!=null && !sourceRegex.covers(pattern,input,at))
                throw new SqlProblem("REGEXP_PATTERN_DOMAIN_REQUIRED",at);
            Truth outcome=pattern.truth(input,from,to,at);
            if (sourceRegex!=null && sourceRegex.search(input,at)!=outcome)
                throw new SqlProblem("REGEXP_PATTERN_DOMAIN_REQUIRED",at);
            domain|=outcome==Truth.UNRESOLVED?YES|NO:mask(outcome);
            if (outcome!=Truth.SQL_UNKNOWN && (input.nullability()!=TypedValue.Nullability.NOT_NULL ||
                    expression.nullability()!=TypedValue.Nullability.NOT_NULL)) domain|=UNKNOWN;
            operands.add(input);
            operands.add(pattern);
        }
        // Preserve every alternative for independent comparison even when their truth agrees.
        Condition test=new Condition(Op.LIKE,null,null,operands.get(0),operands.get(1),domain,
                Collections.unmodifiableList(operands.subList(2,operands.size())));
        return negated?logical(Op.NOT,test,null):test;
    }
    static Condition subquery(Op op,TypedValue operand,QueryContract.Node query,boolean negated) throws SqlProblem {
        if (query==null || op==Op.IN_QUERY && operand==null)
            throw new SqlProblem("AST_EXPRESSION_INCOMPLETE",query==null?0:query.sourceStart);
        QueryContract.Column projected=op==Op.IN_QUERY?QueryContract.singleProjection(query):null;
        RowBounds.Constants rows=op==Op.IN_QUERY?RowBounds.Constants.read(query):null;
        int domain;
        if (query.resultRows==0) domain=NO;
        else if (op==Op.EXISTS) domain=query.minimumRows>0?YES:YES|NO;
        else if (rows!=null) domain=membershipDomain(operand,rows);
        else {
            // Nonempty IN is an OR of comparisons. Empty input adds FALSE,
            // even when the probe itself is SQL NULL.
            domain=comparisonOutcomes(Op.EQ,operand,projected);
            if (query.minimumRows==0) domain|=NO;
        }
        Condition test=new Condition(op,null,null,operand,null,domain,Collections.emptyList(),query,rows);
        return negated?logical(Op.NOT,test,null):test;
    }
    private static Truth truthOf(int domain) {
        return domain==YES?Truth.TRUE:domain==NO?Truth.FALSE:domain==UNKNOWN?Truth.SQL_UNKNOWN:Truth.UNRESOLVED;
    }
    static Truth membershipTruth(TypedValue value,RowBounds.Constants rows) {
        return truthOf(membershipDomain(value,rows));
    }
    private static int membershipDomain(TypedValue value,RowBounds.Constants rows) {
        if (rows.size()==0) return NO;
        if (!rows.singleColumn()) return ANY;
        int result=value.nullability()==TypedValue.Nullability.NOT_NULL?0:UNKNOWN;
        int miss=rows.containsNull()?UNKNOWN:NO;
        List<TypedValue> points=membershipPoints(value,1);
        for (TypedValue branch:points.isEmpty()?NumericRange.leaves(value):points) {
            if (branch.nullability()!=TypedValue.Nullability.NOT_NULL) result|=UNKNOWN;
            if (branch.nullability()==TypedValue.Nullability.NULL_ONLY) continue;
            java.math.BigDecimal point=branch.knownNumber();
            NumericRange bounds=point==null?branch.numericRange():null;
            if (bounds!=null) point=bounds.exact();
            if (point!=null) result|=rows.contains(point)?YES:miss;
            else if (rows.onlyNull()) result|=UNKNOWN;
            else if (bounds!=null && !rows.mayIntersect(bounds)) result|=miss;
            else result|=YES|miss;
            if (result==ANY) break;
        }
        return result;
    }
    private static Truth bool(boolean value) { return value?Truth.TRUE:Truth.FALSE; }
    boolean safeToRepeat() {
        Deque<Condition> todo=new ArrayDeque<>();
        todo.push(this);
        while (!todo.isEmpty()) {
            Condition c=todo.pop();
            if (c.query>=0 || c.left!=null && !c.left.safeToRepeat() || c.right!=null && !c.right.safeToRepeat())
                return false;
            for (TypedValue member:c.members) if (!member.safeToRepeat()) return false;
            if (c.first!=null) todo.push(c.first);
            if (c.second!=null) todo.push(c.second);
        }
        return true;
    }
    @Override public boolean equals(Object other) {
        return this==other || other instanceof Condition && structuralHash==other.hashCode() &&
                difference(this,(Condition)other)==null;
    }

    // SQL values and identifiers must never become diagnostic text. Count
    // predicate nodes in source order, keeping the actual operands private.
    static final class Difference {
        final String description;
        private final int start;
        private Difference(String description,int start) {
            this.description=description;
            this.start=start;
        }
        int offset(int clause) { return start>=0?start:clause; }
    }

    static Difference difference(Condition source,Condition target) {
        if (source==target) return null;
        if (source==null || target==null) return new Difference(source==null?"ADDED":"REMOVED",-1);
        Deque<Condition> pending=null;
        Difference truthChange=null;
        int ordinal=0;
        for (;;) {
            ordinal++;
            String reason=source.localDifference(target);
            if (reason!=null) return new Difference("TERM "+ordinal+" "+reason,ordinal==1?-1:source.sourceStart);
            // A parent may have a different truth set solely because a child
            // changed. Prefer the original operand over this derived symptom.
            if (truthChange==null && (source.outcomes!=target.outcomes || source.truth!=target.truth))
                truthChange=new Difference("TERM "+ordinal+" TRUTH_DOMAIN",ordinal==1?-1:source.sourceStart);
            if (source.second!=null) {
                if (pending==null) pending=new ArrayDeque<>();
                pending.push(target.second);
                pending.push(source.second);
            }
            if (source.first!=null) {
                source=source.first;
                target=target.first;
            } else if (pending!=null && !pending.isEmpty()) {
                source=pending.pop();
                target=pending.pop();
            } else return truthChange;
        }
    }

    private String localDifference(Condition other) {
        if (op!=other.op) return op+" → "+other.op;
        if ((first==null)!=(other.first==null) || (second==null)!=(other.second==null)) return "BRANCH";
        if (query!=other.query) return "SUBQUERY";
        if (!sameOperand(left,other.left)) return operandReason(left,other.left,0);
        if (!sameOperand(right,other.right)) return operandReason(right,other.right,1);
        if (members.size()!=other.members.size()) return op==Op.LIKE?"LIKE_ALTERNATIVE_COUNT":"MEMBER_COUNT";
        for (int i=0;i<members.size();i++) {
            TypedValue a=members.get(i),b=other.members.get(i);
            if (!sameOperand(a,b)) return operandReason(a,b,i+2);
        }
        return null;
    }

    private String operandReason(TypedValue a,TypedValue b,int position) {
        // Only the ordinal and the changed contract dimension leave the verifier.
        if (op==Op.LIKE) {
            String role=(position%2==0?"LIKE_INPUT":"LIKE_PATTERN")+"["+(position/2+1)+"] ";
            if (a instanceof TextPattern && b instanceof TextPattern)
                return role+((TextPattern)a).mismatch((TextPattern)b);
            return role+TypedValue.difference(a,b);
        }
        String role=position==0?"LEFT_OPERAND":position==1?"RIGHT_OPERAND":
                op==Op.BETWEEN?(position==2?"LOWER_BOUND":"UPPER_BOUND"):"MEMBER["+(position-1)+"]";
        return role+" "+TypedValue.difference(a,b);
    }

    private boolean sameOperand(TypedValue a,TypedValue b) {
        if (op==Op.LIKE && a instanceof TextValue) return ((TextValue)a).sameSearchInput(b);
        return TypedValue.sameOptional(a,b);
    }
    @Override public int hashCode() { return structuralHash; }
}
