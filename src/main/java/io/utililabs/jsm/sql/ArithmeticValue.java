package io.utililabs.jsm.sql;

import java.math.*;
import java.util.*;

/** Exact numeric intermediates in an explicitly typed expression. */
final class ArithmeticValue implements TypedValue {
    enum Op { INPUT, POSITIVE, NEGATIVE, ADD, SUBTRACT, MULTIPLY, ABSOLUTE, BIT_AND, BIT_OR, BIT_XOR;
        boolean bitwise() { return this==BIT_AND || this==BIT_OR || this==BIT_XOR; }
        String operator(Dialect dialect) {
            if (this==BIT_XOR) return dialect==Dialect.POSTGRESQL?"#":"^";
            if (this==BIT_AND) return "&";
            if (this==BIT_OR) return "|";
            throw new IllegalStateException("Not a bit operation");
        }
    }
    static final class Node {
        final Op op;
        final TypedValue input;
        final boolean repeatable;
        final SqlType capacity;
        final NumericRange range;
        final List<NumericRange> choices;
        final Node left,right;
        private final int hash;
        final Nullability nulls;

        private Node(Op op,TypedValue input,SqlType capacity,NumericRange range,Node left,Node right,Nullability nulls,int position)
                throws SqlProblem {
            this(op,input,capacity,range,left,right,nulls,position,null);
        }
        private Node(Op op,TypedValue input,SqlType capacity,NumericRange range,Node left,Node right,Nullability nulls,
                     int position,NumericRange.Outcomes observed) throws SqlProblem {
            bitDerived=op.bitwise() || left!=null && left.bitDerived || right!=null && right.bitDerived;
            if (bitDerived && unsigned(capacity) && (range!=null && range.min.signum()<0 ||
                    left!=null && left.negativePossible() || right!=null && right.negativePossible()))
                throw new SqlProblem("BITWISE_UNSIGNED_DOMAIN_REQUIRED",position);
            List<NumericRange> alternatives=Collections.emptyList();
            if (range!=null && range.exact()==null) {
                NumericRange.Outcomes finite=observed;
                if (finite==null && input!=null) {
                    finite=new NumericRange.Outcomes();
                    for (TypedValue branch:NumericRange.evaluationInputs(input)) {
                        if (branch.nullability()==Nullability.NULL_ONLY) continue;
                        NumericRange point=branch.numericRange();
                        if (point==null || point.exact()==null) { finite=null; break; }
                        finite.add(point);
                    }
                } else if (finite==null) finite=evaluateChoices(op,left,right,position);
                if (finite!=null) {
                    if (finite.bounds()!=null && input==null) range=finite.bounds();
                    alternatives=finite.distinct();
                }
            }
            if (nulls!=Nullability.NULL_ONLY && (range==null || !range.fits(capacity)))
                throw new SqlProblem("ARITHMETIC_INTERMEDIATE_RANGE_REQUIRED",position);
            unsignedDifference=op!=Op.INPUT && (left.unsignedDifference ||
                    right!=null && right.unsignedDifference || op==Op.SUBTRACT &&
                    (unsigned(left.capacity) || right!=null && unsigned(right.capacity)));
            this.op=op; this.input=input; this.capacity=capacity; this.range=range;
            this.left=left; this.right=right; this.nulls=nulls;
            choices=alternatives;
            repeatable=input!=null?input.safeToRepeat():left.repeatable && (right==null || right.repeatable);
            hash=Objects.hash(op,range,left,right,nulls,repeatable);
        }

        // Numeric bit operators can introduce unsigned intermediates. Check the entire
        // consuming arithmetic chain before the explicit outer cast restores its type.
        boolean verifyUnsigned(int at,DialectProfile.IntegerDifference difference) throws SqlProblem {
            Deque<Node> work=new ArrayDeque<>();
            work.push(this);
            int visited=0;
            while (!work.isEmpty()) {
                Node node=work.pop();
                if (node.op==Op.INPUT) continue;
                if ((visited++&255)==0) SqlSyntax.checkpoint(at);
                if (difference==DialectProfile.IntegerDifference.UNCONFIRMED && node.unsignedDifference &&
                        node.range!=null && (node.negativePossible() || !node.range.fits(SqlType.signed(IntegerType.BIGINT))))
                    throw new SqlProblem("ARITHMETIC_INTERMEDIATE_RANGE_REQUIRED",at);
                boolean inherited=node.left.bitDerived || node.right!=null && node.right.bitDerived;
                if (node.op.bitwise() && (node.left.negativePossible() || node.right.negativePossible()) ||
                        inherited && (node.negativePossible() || node.op==Op.NEGATIVE || node.left.negativePossible() ||
                                node.right!=null && node.right.negativePossible()))
                    throw new SqlProblem("BITWISE_UNSIGNED_DOMAIN_REQUIRED",at);
                if (node.right!=null) work.push(node.right);
                work.push(node.left);
            }
            return bitDerived;
        }

        private final boolean unsignedDifference,bitDerived;

        private static boolean unsigned(SqlType type) {
            return type.integer!=null && type.integer.unsigned;
        }

        private boolean negativePossible() { return range!=null && range.min.signum()<0; }

        private List<NumericRange> points() {
            return range.exact()==null?choices:Collections.singletonList(range);
        }

        private static NumericRange.Outcomes evaluateChoices(Op op,Node left,Node right,int at) throws SqlProblem {
            if (left.choices.isEmpty() && (right==null || right.choices.isEmpty())) return null;
            List<NumericRange> a=left.points(),b=right==null?Collections.singletonList(null):right.points();
            if (a.isEmpty() || b.isEmpty() || (long)a.size()*b.size()>4096) return null;
            NumericRange.Outcomes outcomes=new NumericRange.Outcomes();
            for (NumericRange x:a) {
                SqlSyntax.checkpoint(at);
                for (NumericRange y:b) outcomes.add(apply(op,x,y));
            }
            return outcomes;
        }
        static Node input(TypedValue input,SqlType capacity,Dialect dialect,int at) throws SqlProblem {
            Scalar scalar=input instanceof Scalar?(Scalar)input:null;
            if (input==null || dialect==null || scalar!=null && scalar.rawBind || capacity==null || !capacity.knownNumericDomain(dialect))
                throw new SqlProblem("ARITHMETIC_OPERAND_DOMAIN_REQUIRED",at);
            SqlType original=scalar==null?capacity:scalar.inputType;
            NumericRange range=input.numericRange();
            if (range==null && input.nullability()!=Nullability.NULL_ONLY)
                range=NumericRange.declared(original==null || !original.knownNumericDomain(dialect)?capacity:original);
            return new Node(Op.INPUT,input,capacity,range,null,null,input.nullability(),at);
        }
        static Node unary(Op op,Node operand,SqlType type,int at) throws SqlProblem {
            if (operand==null || type==null || op!=Op.NEGATIVE && op!=Op.POSITIVE && op!=Op.ABSOLUTE)
                throw new SqlProblem("AST_EXPRESSION_INCOMPLETE",at);
            if (operand.nulls==Nullability.NULL_ONLY)
                return new Node(op,null,type,null,operand,null,Nullability.NULL_ONLY,at);
            NumericRange range=apply(op,operand.range,null);
            return new Node(op,null,type,range,operand,null,operand.nulls,at);
        }
        static Node binary(Op op,Node left,Node right,Dialect dialect,int at,RowBounds.NumericInputs inputs) throws SqlProblem {
            return binary(op,left,right,dialect,at,inputs,DialectProfile.IntegerDifference.UNCONFIRMED);
        }
        static Node binary(Op op,Node left,Node right,Dialect dialect,int at,RowBounds.NumericInputs inputs,
                           DialectProfile.IntegerDifference difference) throws SqlProblem {
            if (op==null || left==null || right==null || dialect==null ||
                    !op.bitwise() && op!=Op.ADD && op!=Op.SUBTRACT && op!=Op.MULTIPLY)
                throw new SqlProblem("AST_EXPRESSION_INCOMPLETE",at);
            SqlType type=capacity(op,left.capacity,right.capacity,dialect,at,difference);
            if (left.nulls==Nullability.NULL_ONLY || right.nulls==Nullability.NULL_ONLY)
                return new Node(op,null,type,null,left,right,Nullability.NULL_ONLY,at);
            if (inputs!=null && (left.range.exact()==null || right.range.exact()==null ||
                    left.nulls!=Nullability.NOT_NULL || right.nulls!=Nullability.NOT_NULL)) {
                List<RowBounds.Operands> pairs=inputs.pairs(left,right);
                if (!pairs.isEmpty()) {
                    NumericRange.Outcomes observed=new NumericRange.Outcomes();
                    for (RowBounds.Operands pair:pairs) {
                        if (pair.left.value==null || pair.right.value==null) {
                            observed.addNull();
                            continue;
                        }
                        NumericRange point=apply(op,pair.left.numericRange(),pair.right.numericRange());
                        observed.add(point);
                    }
                    return new Node(op,null,type,observed.bounds(),left,right,observed.observedNullability(),at,observed);
                }
            }
            Nullability state=TypedValue.strictNullability(left.nulls,right.nulls);
            int sign=op.bitwise()?(left.sameRead(right)?1:0):relativeSign(left,right);
            if (sign!=0) {
                NumericRange.Outcomes observed=new NumericRange.Outcomes();
                if (op==Op.SUBTRACT && sign>0 || op==Op.ADD && sign<0 || op==Op.BIT_XOR)
                    observed.add(NumericRange.point(BigDecimal.ZERO));
                else if (op.bitwise()) observed.add(left.range);
                else if (!left.choices.isEmpty()) {
                    for (NumericRange point:left.choices)
                        observed.add(apply(op,point,sign<0?point.negate():point));
                } else if (op==Op.ADD || op==Op.SUBTRACT) {
                    // The cancellation cases above are already resolved. Both
                    // remaining forms are twice the same read, including gaps at zero.
                    NumericRange doubled=left.range.add(left.range);
                    observed.add(left.range.excludesZero?doubled.provenNonzero():doubled);
                } else if (op==Op.MULTIPLY) {
                    NumericRange absolute=left.range.absolute();
                    NumericRange squared=absolute.multiply(absolute);
                    observed.add(sign<0?squared.negate():squared);
                }
                if (observed.bounds()!=null)
                    return new Node(op,null,type,observed.bounds(),left,right,state,at,observed);
            }
            NumericRange range=apply(op,left.range,right.range);
            return new Node(op,null,type,range,left,right,state,at);
        }

        // For bounds only. Keep both expression trees, their intermediate
        // overflow checks and their operator identities for verification.
        private int unarySign() {
            switch (op) {
                case POSITIVE: return 1;
                case NEGATIVE: return -1;
                case ABSOLUTE:
                    if (left.range==null) return 0;
                    if (left.range.min.signum()>=0) return 1;
                    return left.range.max.signum()<=0?-1:0;
                default: return 0;
            }
        }

        private static int relativeSign(Node a,Node b) {
            int sign=1,step;
            while ((step=a.unarySign())!=0) { sign*=step; a=a.left; }
            while ((step=b.unarySign())!=0) { sign*=step; b=b.left; }
            return a.sameRead(b)?sign:0;
        }

        // Matching domains alone do not correlate independent alternatives or markers.
        private boolean sameRead(Node other) {
            return matches(other,true);
        }

        private boolean matches(Node other,boolean read) {
            if (other==null || hash!=other.hash) return false;
            Deque<Node> pending=new ArrayDeque<>();
            Node a=this,b=other;
            for (;;) {
                if (a.hash!=b.hash || a.op!=b.op || a.nulls!=b.nulls || a.repeatable!=b.repeatable ||
                        !Objects.equals(a.range,b.range) ||
                        read && (!a.repeatable || !a.capacity.sameNumericDomain(b.capacity))) return false;
                if (a.op==Op.INPUT) {
                    if (read?!sameNumericRead(a.input,b.input):!TypedValue.sameOptional(a.input,b.input)) return false;
                    if (pending.isEmpty()) return true;
                    a=pending.pop();
                    b=pending.pop();
                } else {
                    if ((a.right==null)!=(b.right==null)) return false;
                    if (a.right!=null) { pending.push(b.right); pending.push(a.right); }
                    a=a.left;
                    b=b.left;
                }
            }
        }

        static NumericRange apply(Op op,NumericRange left,NumericRange right) {
            switch (op) {
                case POSITIVE: return left;
                case NEGATIVE: return left.negate();
                case ABSOLUTE: return left.absolute();
                case ADD: return left.add(right);
                case SUBTRACT: return left.subtract(right);
                case MULTIPLY: return left.multiply(right);
                case BIT_AND: case BIT_OR: case BIT_XOR:
                    if (left.exact()!=null && right.exact()!=null) {
                        BigInteger a=left.min.toBigIntegerExact(),b=right.min.toBigIntegerExact();
                        return NumericRange.point(new BigDecimal(op==Op.BIT_AND?a.and(b):op==Op.BIT_XOR?a.xor(b):a.or(b)));
                    }
                    BitInterval operation=op==Op.BIT_AND?BitInterval.AND:op==Op.BIT_OR?BitInterval.OR:BitInterval.XOR;
                    return operation.range(left,right);
                default: throw new IllegalArgumentException("Expected arithmetic operator");
            }
        }

        private static SqlType capacity(Op op,SqlType left,SqlType right,Dialect dialect,int at,
                                        DialectProfile.IntegerDifference difference) throws SqlProblem {
            if (op.bitwise()) {
                if (left.integer==null || right.integer==null)
                    throw new SqlProblem("BITWISE_INTEGER_WIDTH_REQUIRED",at);
                if (dialect.has(Dialect.Feature.SIGNED_CAST))
                    return SqlType.signed(IntegerType.UNSIGNED_BIGINT);
                if (left.integer.covers(right.integer)) return left;
                if (right.integer.covers(left.integer)) return right;
                throw new SqlProblem("BITWISE_INTEGER_WIDTH_REQUIRED",at);
            }
            if (left.integer!=null && right.integer!=null) {
                if (dialect.has(Dialect.Feature.BIGINT_ARITHMETIC)) {
                    boolean signed=op==Op.SUBTRACT && difference==DialectProfile.IntegerDifference.SIGNED;
                    return SqlType.signed(!signed && (unsigned(left) || unsigned(right))?
                            IntegerType.UNSIGNED_BIGINT:IntegerType.BIGINT);
                }
                if (dialect==Dialect.SQLSERVER && IntegerType.INTEGER.covers(left.integer) &&
                        IntegerType.INTEGER.covers(right.integer)) return SqlType.signed(IntegerType.INTEGER);
                if (left.integer.covers(right.integer)) return left;
                if (right.integer.covers(left.integer)) return right;
                throw new SqlProblem("ARITHMETIC_INTERMEDIATE_RANGE_REQUIRED",at);
            }
            int a=left.integer==null?left.precision:left.integer.decimalDigits();
            int b=right.integer==null?right.precision:right.integer.decimalDigits();
            int scale,precision;
            if (op==Op.MULTIPLY) {
                scale=left.scale+right.scale;
                precision=a+b+(dialect==Dialect.SQLSERVER?1:0);
            } else {
                scale=Math.max(left.scale,right.scale);
                precision=Math.max(a-left.scale,b-right.scale)+scale+1;
            }
            if (!dialect.exactDecimal(precision,scale)) throw new SqlProblem("ARITHMETIC_INTERMEDIATE_RANGE_REQUIRED",at);
            return SqlType.decimal(dialect.decimalCast,precision,scale);
        }
        @Override public boolean equals(Object other) {
            return this==other || other instanceof Node && matches((Node)other,false);
        }
        @Override public int hashCode() { return hash; }
    }
    enum Relation {
        INDEPENDENT, EQUAL, OPPOSITE, NOT_LESS, NOT_GREATER, NEG_ABS_LEFT, NEG_ABS_RIGHT;

        boolean magnitudeLeft() { return this==NOT_LESS || this==NEG_ABS_LEFT; }
        boolean negativeMagnitude() { return this==NEG_ABS_LEFT || this==NEG_ABS_RIGHT; }
        static Relation magnitude(boolean left,int sign) {
            if (sign<0) return left?NEG_ABS_LEFT:NEG_ABS_RIGHT;
            return left?NOT_LESS:NOT_GREATER;
        }
    }

    // A value relation is weaker than structural identity. It can narrow a
    // predicate but cannot authorize removal of either evaluation.
    private static Relation withScalar(ArithmeticValue expression,Scalar scalar,boolean scalarFirst) {
        if (!scalar.directKey() || !expression.safeToRepeat() || !expression.output.sameNumericDomain(scalar.type))
            return Relation.INDEPENDENT;
        Node node=expression.expression;
        int sign=1,step;
        int magnitude=0;
        while (node.op!=Op.INPUT) {
            if ((step=node.unarySign())!=0) sign*=step;
            else if (node.op==Op.ABSOLUTE) {
                if (magnitude==0) magnitude=sign;
            }
            else return Relation.INDEPENDENT;
            node=node.left;
        }
        if (!Scalar.sameNumericColumn(node.input,scalar)) return Relation.INDEPENDENT;
        if (magnitude!=0) return Relation.magnitude(!scalarFirst,magnitude);
        return sign>0?Relation.EQUAL:Relation.OPPOSITE;
    }

    static Relation relation(TypedValue a,TypedValue b) {
        // Identity of two reads of one finite column needs no range
        // estimate. Nullability is still handled by the predicate outcomes.
        if (Scalar.sameNumericColumn(a,b) && (a.type().integer!=null || ((Scalar)a).field.finite))
            return Relation.EQUAL;
        if (a==null || b==null || a.numericRange()==null || b.numericRange()==null)
            return Relation.INDEPENDENT;
        if (sameNumericRead(a,b)) return Relation.EQUAL;
        if (a instanceof Scalar && b instanceof ArithmeticValue) return withScalar((ArithmeticValue)b,(Scalar)a,true);
        if (b instanceof Scalar && a instanceof ArithmeticValue) return withScalar((ArithmeticValue)a,(Scalar)b,false);
        if (!(a instanceof ArithmeticValue) || !(b instanceof ArithmeticValue)) return Relation.INDEPENDENT;
        ArithmeticValue x=(ArithmeticValue)a,y=(ArithmeticValue)b;
        if (!x.output.sameNumericDomain(y.output) || !x.safeToRepeat() || !y.safeToRepeat())
            return Relation.INDEPENDENT;
        Node left=x.expression,right=y.expression;
        int sign=Node.relativeSign(left,right);
        if (sign!=0) return sign>0?Relation.EQUAL:Relation.OPPOSITE;
        Relation magnitude=magnitudeRelation(left,right,true);
        return magnitude==Relation.INDEPENDENT?magnitudeRelation(right,left,false):magnitude;
    }

    private static Relation magnitudeRelation(Node node,Node signed,boolean left) {
        int sign=1,step;
        while ((step=node.unarySign())!=0) {
            sign*=step;
            node=node.left;
        }
        return node.op==Op.ABSOLUTE && Node.relativeSign(node.left,signed)!=0?
                Relation.magnitude(left,sign):Relation.INDEPENDENT;
    }

    static boolean sameNumericRead(TypedValue a,TypedValue b) {
        if (a instanceof Scalar && b instanceof Scalar) {
            Scalar x=(Scalar)a,y=(Scalar)b;
            return x.constant()?x.same(y):Scalar.sameNumericColumn(x,y);
        }
        if (!(a instanceof ArithmeticValue) || !(b instanceof ArithmeticValue)) return false;
        ArithmeticValue x=(ArithmeticValue)a,y=(ArithmeticValue)b;
        return x.output.sameNumericDomain(y.output) && x.expression.sameRead(y.expression);
    }

    final Node expression;
    private final NumericRange resultRange;
    final SqlType output;
    ArithmeticValue(Node expression,SqlType output,int at) throws SqlProblem {
        NumericRange proof=expression.range;
        if (proof!=null) {
            // A complete finite set may prove an exact cast even when the
            // interval between its endpoints contains unrepresentable values.
            if (!expression.choices.isEmpty()) proof=proof.withPoints(expression.choices,expression.capacity);
            proof.requireCast(output,at);
            proof=proof.withChoiceType(output);
        }
        this.expression=expression;
        this.output=output;
        resultRange=proof;
    }
    @Override public List<TypedValue> numericAlternatives() {
        return resultRange==null?Collections.emptyList():resultRange.choices;
    }
    @Override public SqlType type() { return output; }
    // Every operation represented by this tree is strict. Division, NULLIF
    // and other operations with extra NULL paths remain opaque input values.
    void nullableInputs(Deque<TypedValue> inputs) {
        Deque<Node> pending=new ArrayDeque<>();
        pending.push(expression);
        while (!pending.isEmpty()) {
            Node node=pending.pop();
            if (node.nulls==Nullability.NOT_NULL) continue;
            if (node.op==Op.INPUT) inputs.addLast(node.input);
            else {
                if (node.right!=null) pending.push(node.right);
                pending.push(node.left);
            }
        }
    }

    @Override public Nullability nullability() { return expression.nulls; }
    @Override public boolean safeToRepeat() { return expression.repeatable; }
    @Override public NumericRange numericRange() { return resultRange; }
    @Override public BigDecimal knownNumber() {
        return output.knownResult(resultRange,nullability());
    }
    @Override public boolean sameValue(TypedValue other) {
        if (!(other instanceof ArithmeticValue)) return false;
        ArithmeticValue a=(ArithmeticValue)other;
        return expression.equals(a.expression) && output.sameNumericDomain(a.output) && numericAlternatives().equals(a.numericAlternatives());
    }
}
