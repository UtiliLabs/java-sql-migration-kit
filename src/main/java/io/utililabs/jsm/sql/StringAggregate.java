package io.utililabs.jsm.sql;

import io.utililabs.jsm.source.Span;
import io.utililabs.jsm.source.TextEdit;
import java.util.*;
import net.sf.jsqlparser.expression.*;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.statement.select.OrderByElement;

/** Ordered concatenation of bounded variable-width input. */
final class StringAggregate implements TypedValue {
    final Span function,orderBoundary,arguments,tail,separatorToken;
    private final long byteLimit;
    private final boolean distinct,binaryInput,orderGap;
    private final BitSet measureKeys;
    final Span distinctToken;
    final int argumentAnchor;
    private boolean uniqueValues;
    final Scalar input;
    private final List<String> separators;
    private final int separatorOrdinal;
    private final int separatorBytes,separatorCharacters;
    private TextBounds resultBounds;
    private Nullability resultState;
    final List<OrderKey> order;
    private final SqlType output;

    private StringAggregate(Span function,Span orderBoundary,Scalar input,List<String> separators,int separatorOrdinal,
                            List<OrderKey> order,SqlType output,Span arguments,Span tail,Span separatorToken,long byteLimit,
                            Span distinctToken,int argumentAnchor,boolean binaryInput,BitSet measureKeys,boolean orderGap) {
        this.argumentAnchor=argumentAnchor;
        this.orderGap=orderGap;
        this.distinctToken=distinctToken;
        this.distinct=distinctToken!=null;
        this.binaryInput=binaryInput;
        this.measureKeys=(BitSet)measureKeys.clone();
        this.arguments=arguments; this.tail=tail; this.separatorToken=separatorToken; this.byteLimit=byteLimit;
        this.function=function; this.orderBoundary=orderBoundary; this.input=input;
        this.separators=separators;
        this.separatorOrdinal=separatorOrdinal;
        int bytes=0,units=0;
        for (String choice:separators) {
            bytes=Math.max(bytes,choice.getBytes(java.nio.charset.StandardCharsets.UTF_8).length);
            units=Math.max(units,choice.codePointCount(0,choice.length()));
        }
        separatorBytes=bytes;
        separatorCharacters=units;
        this.order=Collections.unmodifiableList(order); this.output=output;
    }

    static String name(Dialect db) {
        switch (db) {
            case POSTGRESQL: return "pg_catalog.string_agg";
            case SQLSERVER: return "STRING_AGG";
            case ORACLE: return "LISTAGG";
            case MYSQL: case MARIADB: return "GROUP_CONCAT";
            default: return null;
        }
    }

    static boolean recognizes(Expression value,Dialect db) {
        String expected=name(db);
        if (expected==null) return false;
        if (value instanceof MySQLGroupConcat) return grouped(db);
        if (value instanceof AnalyticExpression) {
            AnalyticExpression call=(AnalyticExpression)value;
            return call.getType()==AnalyticType.WITHIN_GROUP && Token.sameWord(expected,call.getName());
        }
        if (!(value instanceof Function) || db!=Dialect.POSTGRESQL) return false;
        List<String> parts=((Function)value).getMultipartName();
        return Token.sameWord(expected,FunctionContracts.nativeName(parts,db)) ||
                FunctionContracts.simple((Function)value,"string_agg");
    }

    static boolean grouped(Dialect db) {
        return db==Dialect.MYSQL || db==Dialect.MARIADB;
    }

    private static long limit(DialectProfile profile,int at) throws SqlProblem {
        // Prove the native accumulator before considering the outer cast.
        if (profile.dialect==Dialect.ORACLE) return 4000;
        if (profile.dialect==Dialect.SQLSERVER) return 8000;
        if (!grouped(profile.dialect)) return Long.MAX_VALUE;
        String max=profile.session.get("group-concat-max-len");
        if (max==null) throw new SqlProblem("STRING_AGGREGATE_LIMIT_REQUIRED",at);
        return new java.math.BigInteger(max).min(java.math.BigInteger.valueOf(Long.MAX_VALUE)).longValue();
    }

    static StringAggregate read(CastExpression cast,ExpressionReader reader,SchemaCatalog schema,Dialect target) throws SqlProblem {
        SqlCursor cursor=reader.cursor;
        Dialect db=cursor.syntax.dialect;
        Expression value=cast.getLeftExpression();
        Expression argument,delimiter;
        List<OrderByElement> keys;
        List<String> parts;
        cursor.openCast(cast);
        Span name;
        boolean group=grouped(db),distinct=false;
        if (value instanceof MySQLGroupConcat) {
            MySQLGroupConcat call=(MySQLGroupConcat)value;
            distinct=call.isDistinct();
            if (call.getExpressionList()==null || call.getExpressionList().size()!=1)
                throw cursor.problem("STRING_AGGREGATE_FORM_REQUIRED");
            argument=SqlSyntax.astAt(call.getExpressionList(),0,Expression.class,cursor.position()); delimiter=null;
            keys=call.getOrderByElements();
            name=cursor.expect("GROUP_CONCAT").span;
            parts=Collections.singletonList("GROUP_CONCAT");
        } else if (value instanceof Function) {
            Function call=(Function)value;
            distinct=call.isDistinct();
            if (call.getParameters()==null || call.getParameters().size()!=2 ||
                    call.isUnique() || call.isAllColumns() || call.isEscaped() || call.getNamedParameters()!=null ||
                    call.getKeep()!=null || call.getAttribute()!=null || call.isIgnoreNulls())
                throw cursor.problem("STRING_AGGREGATE_FORM_REQUIRED");
            int at=cursor.position();
            name=reader.functionName(call,at);
            argument=SqlSyntax.astAt(call.getParameters(),0,Expression.class,at);
            delimiter=SqlSyntax.astAt(call.getParameters(),1,Expression.class,at);
            keys=call.getOrderByElements();
            parts=call.getMultipartName();
        } else {
            AnalyticExpression call=(AnalyticExpression)value;
            distinct=call.isDistinct();
            if (db==Dialect.POSTGRESQL || call.isAllColumns() || call.isUnique() || distinct && db!=Dialect.ORACLE ||
                    call.getFilterExpression()!=null || call.getDefaultValue()!=null || call.getKeep()!=null ||
                    call.getPartitionExpressionList()!=null && !call.getPartitionExpressionList().isEmpty() || call.getWindowElement()!=null || call.getWindowName()!=null ||
                    call.isIgnoreNulls() || call.isIgnoreNullsOutside() || call.getFuncOrderBy()!=null)
                throw cursor.problem("STRING_AGGREGATE_FORM_REQUIRED");
            argument=call.getExpression(); delimiter=call.getOffset();
            keys=call.getOrderByElements();
            parts=Collections.singletonList(call.getName());
            name=cursor.expect(call.getName()).span;
        }
        // The ORDER BY rewrite must start after the complete delimiter,
        // not at the end of a marker or literal inside its parentheses.
        int delimiterDepth=0;
        if (!group && delimiter instanceof Parenthesis) {
            SqlSyntax.GroupedOperand operand=cursor.syntax.groupedOperand(delimiter,cursor.position());
            delimiter=operand.value;
            delimiterDepth=operand.depth;
        }
        boolean binaryInput=argument instanceof CollateExpression;
        if (!(argument instanceof Column) && !binaryInput || !group && !(delimiter instanceof StringValue) && !(delimiter instanceof JdbcParameter) ||
                keys==null || keys.isEmpty() || keys.size()>64)
            throw cursor.problem("STRING_AGGREGATE_FORM_REQUIRED");
        reader.requireTextCallBoundary(name);
        int anchor=cursor.previousEnd();
        Span distinctToken=distinct?cursor.expect("DISTINCT").span:null;
        TypedValue input=reader.resultValue(argument);
        if (binaryInput) {
            if (!(input instanceof TextValue)) throw cursor.problem("STRING_AGGREGATE_ORDER_REQUIRED");
            input=((TextValue)input).binaryOrderColumn();
        }
        if (!(input instanceof Scalar) || input.type()==null || !input.type().verifiedVarchar() ||
                !input.excludesEmptyText() || input.type().textWidth!=cursor.syntax.profile.textWidth)
            throw cursor.problem("STRING_AGGREGATE_INPUT_REQUIRED");
        schema.requireBuiltin(parts,db,Arrays.asList(input.type(),SqlType.text()),name.start);
        int argumentEnd=cursor.previousEnd(),delimiterEnd=argumentEnd;
        Span literal=null;
        String separator=null;
        int separatorOrdinal=0;
        List<String> choices=null;
        if (!group) {
            cursor.expect(",");
            for (int i=0;i<delimiterDepth;i++) cursor.expect("(");
            if (delimiter instanceof JdbcParameter) {
                int at=cursor.position();
                if (grouped(target)) throw cursor.problem("STRING_AGGREGATE_SEPARATOR_REQUIRED");
                separatorOrdinal=cursor.bindOrdinal((JdbcParameter)delimiter);
                choices=reader.consumeTextBind(separatorOrdinal,QueryContract.ArgumentRole.AGGREGATE_SEPARATOR)
                        .textAlternatives("STRING_AGGREGATE_SEPARATOR_REQUIRED",at);
                literal=new Span(at,cursor.previousEnd());
            } else {
                Token token=cursor.take();
                literal=token.span;
                if (LiteralQuotes.alternative(token,cursor.syntax.sql,db))
                    throw new SqlProblem("STRING_AGGREGATE_SEPARATOR_REQUIRED",literal.start);
                separator=LiteralQuotes.read(token,cursor.syntax,LiteralQuotes.parsed((StringValue)delimiter,literal.start),
                        "STRING_AGGREGATE_SEPARATOR_REQUIRED");
            }
            for (int i=0;i<delimiterDepth;i++) cursor.expect(")");
            delimiterEnd=cursor.previousEnd();
            if (db!=Dialect.POSTGRESQL) {
                cursor.expect(")"); cursor.expect("WITHIN"); cursor.expect("GROUP"); cursor.expect("(");
            }
        }
        // Leave comments and noncanonical spacing attached to ORDER BY.
        // Both parses derive the same ownership boundary from active tokens.
        int prior=cursor.previousEnd(),orderAt=cursor.position();
        boolean orderGap=orderAt>prior && (orderAt-prior!=1 || cursor.syntax.sql.charAt(prior)!=' ');
        int ownedEnd=orderGap?prior:orderAt;
        Span boundary=new Span(delimiterEnd,ownedEnd);
        Span arguments=new Span(argumentEnd,ownedEnd);
        cursor.expect("ORDER"); cursor.expect("BY");
        List<OrderKey> order=new ArrayList<>();
        BitSet measureKeys=new BitSet();
        Iterator<OrderByElement> entries=OrderKey.entries(keys,cursor);
        while (entries.hasNext()) {
            if (order.size()>=32) throw cursor.problem("STRING_AGGREGATE_FORM_REQUIRED");
            if (!order.isEmpty()) cursor.expect(",");
            OrderByElement item=entries.next();
            if (binaryInput && item.getExpression() instanceof CollateExpression) {
                measureKeys.set(order.size());
                order.add(OrderKey.aggregateInput(item,reader,(Scalar)input));
            } else order.add(OrderKey.analytic(item,entries,reader,target));
        }
        if (distinct && db==Dialect.POSTGRESQL && measureKeys.cardinality()!=order.size())
            throw cursor.problem("STRING_AGGREGATE_DISTINCT_DOMAIN_REQUIRED");
        int orderEnd=cursor.previousEnd();
        if (group && cursor.at(")") && ((MySQLGroupConcat)value).getSeparator()==null) {
            // The default is a comma. No source literal owns this value.
            separator=",";
        } else if (group) {
            cursor.expect("SEPARATOR");
            Token token=cursor.take();
            literal=token.span;
            String raw=literal.in(cursor.syntax.sql);
            if (token.kind!=Token.Kind.STRING || raw.length()<2 || !raw.equals(((MySQLGroupConcat)value).getSeparator()) ||
                    raw.charAt(0)!=39 || raw.charAt(raw.length()-1)!=39)
                throw new SqlProblem("STRING_AGGREGATE_SEPARATOR_REQUIRED",literal.start);
            separator=LiteralQuotes.read(token,cursor.syntax,raw.substring(1,raw.length()-1),
                    "STRING_AGGREGATE_SEPARATOR_REQUIRED");
        }
        if (choices==null) choices=Collections.singletonList(separator);
        if (choices.isEmpty()) throw cursor.problem("STRING_AGGREGATE_SEPARATOR_REQUIRED");
        for (String choice:choices) {
            if (choice==null || choice.isEmpty() && (db.has(Dialect.Feature.EMPTY_IS_NULL) ||
                    target.has(Dialect.Feature.EMPTY_IS_NULL)) || choice.length()>64 ||
                    choice.codePointCount(0,choice.length())>32 || choice.indexOf(92)>=0 ||
                    choice.codePoints().anyMatch(c->Character.isISOControl(c) || c>=0xd800 && c<=0xdfff))
                throw new SqlProblem("STRING_AGGREGATE_SEPARATOR_REQUIRED",literal==null?argumentEnd:literal.start);
        }
        Span tail=new Span(orderEnd,group?cursor.previousEnd():orderEnd);
        cursor.expect(")"); cursor.castAs();
        Span type=cursor.take().span;
        if (!SqlType.variableCharacterCast(db,type.in(cursor.syntax.sql)))
            throw new SqlProblem("STRING_AGGREGATE_WIDTH_REQUIRED",type.start);
        SqlType output=SqlType.character(reader.consumeCharacterWidth(cast),false,input.type().textWidth);
        reader.casts.put(type,output);
        return new StringAggregate(name,boundary,(Scalar)input,choices,separatorOrdinal,order,output,arguments,tail,literal,
                limit(cursor.syntax.profile,name.start),distinctToken,anchor,binaryInput,measureKeys,orderGap);
    }

    void check(RelationScope scope,Condition predicate,Set<Scalar> grouping,long rows,
               QueryContract.Column values,boolean guaranteedGroup) throws SqlProblem {
        // Filtering out NULL inputs does not guarantee a row for a global
        // aggregate. An ordinary GROUP BY emits only populated groups.
        resultState=rows==0 || values.nullability==Nullability.NULL_ONLY?Nullability.NULL_ONLY:
                guaranteedGroup && values.nullability==Nullability.NOT_NULL?Nullability.NOT_NULL:Nullability.NULLABLE;
        // Use the contributor bound before DISTINCT reduces it. Within
        // each group, the input and the grouping key must identify a row.
        uniqueValues=rows==1 || resultState==Nullability.NULL_ONLY;
        if (!uniqueValues && binaryInput && input.printableKey()) {
            Set<Scalar> determinants=new HashSet<>(grouping);
            determinants.add(input);
            uniqueValues=scope.uniqueInputs(determinants,predicate);
        }
        // With a different leading sort key, equal measures may occur at
        // different positions. DISTINCT then needs a per-group uniqueness proof.
        if (distinct && !measureKeys.get(0) && !uniqueValues)
            throw new SqlProblem("STRING_AGGREGATE_DISTINCT_DOMAIN_REQUIRED",function.start);
        if (resultState==Nullability.NULL_ONLY) return;
        // Equal binary keys contribute identical text, so their order is immaterial.
        if (rows!=1 && measureKeys.isEmpty()) {
            Set<Scalar> keys=new HashSet<>(grouping);
            for (OrderKey key:order) keys.add(key.expression);
            if (!scope.uniqueInputs(keys,predicate))
                throw new SqlProblem("STRING_AGGREGATE_ORDER_REQUIRED",function.start);
        }
        if (distinct && input.printableKey()) {
            long keys=input.type().printableKeyCount();
            if (keys!=RowBounds.UNKNOWN && (rows==RowBounds.UNKNOWN || rows>keys)) rows=keys;
        }
        // A derived column can have a wide receiver but a much narrower
        // non-null value domain. Keep capacity and observed bounds separate.
        TextBounds lengths=values.textBounds();
        long chars=boundedWidth(input.type().characterLimit(false,input.printableKey()),
                lengths==null?null:lengths.characters);
        long bytes=boundedWidth(input.type().characterLimit(true,input.printableKey()),
                lengths==null?null:lengths.bytes);
        chars=Math.min(chars,bytes);
        bytes=Math.min(bytes,chars*(input.printableKey()?1L:4L));
        boolean byteWidth=output.textWidth==DialectProfile.TextWidth.UTF8_BYTES;
        long units=byteWidth?bytes:chars;
        int separatorUnits=byteWidth?separatorBytes:separatorCharacters;
        if (units<=0 || rows==RowBounds.UNKNOWN || rows>((long)output.length+separatorUnits)/(units+separatorUnits))
            throw new SqlProblem("STRING_AGGREGATE_WIDTH_REQUIRED",function.start);
        long maxBytes=rows*bytes+(rows-1)*separatorBytes;
        if (maxBytes>byteLimit) throw new SqlProblem("STRING_AGGREGATE_LIMIT_REQUIRED",function.start);
        long maxChars=rows*chars+(rows-1)*separatorCharacters;
        // A non-NULL result contains at least one nonempty measure. No
        // separator is guaranteed unless a second measure is guaranteed.
        long minChars=minimumWidth(lengths==null?null:lengths.characters,chars);
        long minBytes=Math.max(minChars,minimumWidth(lengths==null?null:lengths.bytes,bytes));
        resultBounds=TextBounds.of(TextValue.lengths(minChars,maxChars),TextValue.lengths(minBytes,maxBytes));
    }

    private long minimumWidth(NumericRange lengths,long capacity) throws SqlProblem {
        if (lengths==null || lengths.min.signum()<=0) return 1;
        java.math.BigDecimal least=lengths.min.setScale(0,java.math.RoundingMode.CEILING);
        if (least.compareTo(java.math.BigDecimal.valueOf(capacity))>0)
            throw new SqlProblem("STRING_AGGREGATE_WIDTH_REQUIRED",function.start);
        return least.longValueExact();
    }

    private static long boundedWidth(long capacity,NumericRange bounds) {
        if (bounds==null || bounds.max.signum()<=0 ||
                bounds.max.compareTo(java.math.BigDecimal.valueOf(capacity))>=0) return capacity;
        return bounds.max.setScale(0,java.math.RoundingMode.CEILING).longValueExact();
    }

    @Override public TextBounds textBounds() { return resultBounds; }

    boolean allKeysAreMeasure() { return measureKeys.cardinality()==order.size(); }

    private boolean needsDistinctRemoval(Dialect target) {
        return distinct && (target==Dialect.SQLSERVER ||
                target==Dialect.POSTGRESQL && !allKeysAreMeasure());
    }

    void plan(SqlSyntax source,Dialect target,List<TextEdit> edits) throws SqlProblem {
        if (source.dialect==target) return;
        if (needsDistinctRemoval(target)) {
            if (!uniqueValues) throw new SqlProblem("STRING_AGGREGATE_DISTINCT_DOMAIN_REQUIRED",function.start);
            edits.add(new TextEdit(distinctToken,distinctToken.in(source.sql),"",Rule.STRING_AGGREGATE.id));
        } else if (distinct && target!=Dialect.POSTGRESQL && target!=Dialect.ORACLE && !grouped(target))
            throw new SqlProblem("STRING_AGGREGATE_DISTINCT_DOMAIN_REQUIRED",function.start);
        String desired=name(target);
        if (desired==null) throw new SqlProblem("STRING_AGGREGATE_PROFILE_REQUIRED",function.start);
        CalendarField.rename(source,edits,function,desired,Rule.STRING_AGGREGATE);
        String gap=orderGap?"":" ";
        if (grouped(source.dialect)!=grouped(target)) {
            String quoted=separatorToken==null?"','":separatorToken.in(source.sql);
            String before=grouped(target)?gap:", "+quoted+(target==Dialect.POSTGRESQL?gap:") WITHIN GROUP (");
            OrderKey last=order.isEmpty()?null:order.get(order.size()-1);
            boolean retainedSpace=last!=null && last.keyword!=null && last.placement!=null &&
                    last.placement.start>last.keyword.end && Character.isWhitespace(source.sql.charAt(last.placement.start-1));
            String after=grouped(target)?(retainedSpace?"SEPARATOR ":" SEPARATOR ")+quoted:"";
            if (!before.equals(arguments.in(source.sql)))
                edits.add(new TextEdit(arguments,arguments.in(source.sql),before,Rule.STRING_AGGREGATE.id));
            if (!after.equals(tail.in(source.sql)))
                edits.add(new TextEdit(tail,tail.in(source.sql),after,Rule.STRING_AGGREGATE.id));
        } else if ((source.dialect==Dialect.POSTGRESQL)!=(target==Dialect.POSTGRESQL))
            edits.add(new TextEdit(orderBoundary,orderBoundary.in(source.sql),
                    target==Dialect.POSTGRESQL?gap:") WITHIN GROUP (",Rule.STRING_AGGREGATE.id));
    }

    @Override public String operationEvidence() {
        return "ORDERED_CONCAT("+(distinct?"DISTINCT,":"")+input.domainEvidence()+",KEYS="+order.size()+
                ",SEPARATOR="+(separatorToken==null?"DEFAULT":separatorOrdinal>0?"BIND":"LITERAL")+",IGNORE_NULLS)";
    }
    @Override public SqlType type() { return output; }
    @Override public boolean printableKey() { return input.printableKey() && separators.stream().allMatch(value->value.chars().allMatch(c->c>=32 && c<=126)); }
    @Override public boolean excludesEmptyText() { return true; }
    @Override public Nullability nullability() {
        if (resultState!=null) return resultState;
        return input.nullability()==Nullability.NULL_ONLY?Nullability.NULL_ONLY:Nullability.NULLABLE;
    }
    @Override public boolean sameValue(TypedValue other) {
        if (!(other instanceof StringAggregate)) return false;
        StringAggregate value=(StringAggregate)other;
        if (distinct!=value.distinct && !(uniqueValues && value.uniqueValues) ||
                binaryInput!=value.binaryInput || !measureKeys.equals(value.measureKeys) ||
                resultState!=value.resultState || !Objects.equals(resultBounds,value.resultBounds) ||
                !output.sameCharacterDomain(value.output) || !TypedValue.sameResult(input,value.input) ||
                separatorOrdinal!=value.separatorOrdinal || !separators.equals(value.separators) || order.size()!=value.order.size()) return false;
        for (int i=0;i<order.size();i++) if (!order.get(i).sameOrder(value.order.get(i))) return false;
        return true;
    }
}
