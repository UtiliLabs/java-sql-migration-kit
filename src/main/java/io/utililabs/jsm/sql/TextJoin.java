package io.utililabs.jsm.sql;

import io.utililabs.jsm.source.Span;
import io.utililabs.jsm.sql.TypedValue.Nullability;
import io.utililabs.jsm.source.TextEdit;
import java.util.*;

/** Concatenation of proved character values, including the native treatment of NULL. */
final class TextJoin {
    private final List<TextValue> operands;
    final TextValue result;
    final Span name,separator;
    final int start,end;
    private final boolean varying;
    // One SQL occurrence owns one set of edits, even when its operands have many values.
    private final List<TextJoin> alternatives=new ArrayList<>();

    void include(TextJoin alternative) throws SqlProblem {
        if (alternative==null || alternative==this || !alternative.alternatives.isEmpty() ||
                alternative.result.op!=result.op || operands.size()!=alternative.operands.size())
            throw new SqlProblem("TEXT_CONCAT_SIGNATURE_REQUIRED",start);
        alternatives.add(alternative);
    }

    boolean sameOutcomes(TextJoin other) {
        if (alternatives.size()!=other.alternatives.size() || !result.sameValue(other.result)) return false;
        for (int i=0;i<alternatives.size();i++)
            if (!alternatives.get(i).result.sameValue(other.alternatives.get(i).result)) return false;
        return true;
    }

    TextJoin(List<TextValue> operands,Span name,Span separator,int start,int end,Dialect dialect) throws SqlProblem {
        this(operands,name,separator,start,end,dialect,TextValue.Op.CONCATENATE,0);
    }

    TextJoin(List<TextValue> operands,Span name,Span separator,int start,int end,Dialect dialect,
             TextValue.Op operation,int copies) throws SqlProblem {
        if (operands==null || operands.size()>8 || dialect==null || operands.stream().anyMatch(Objects::isNull) ||
                !(operation==TextValue.Op.REPEAT && operands.size()==1 ||
                  operation==TextValue.Op.CONCAT_WS && operands.size()>=3 ||
                  operation==TextValue.Op.CONCATENATE && operands.size()>=2 &&
                          (!dialect.has(Dialect.Feature.BINARY_CONCAT) || operands.size()==2)))
            throw new SqlProblem("TEXT_CONCAT_SIGNATURE_REQUIRED",start);
        if (operation==TextValue.Op.REPEAT && (copies<1 || copies>TextValue.MAX_UNITS))
            throw new SqlProblem("TEXT_REPEAT_COUNT_REQUIRED",start);
        this.operands=Collections.unmodifiableList(new ArrayList<>(operands));
        this.name=name; this.separator=separator; this.start=start; this.end=end;
        varying=operands.stream().anyMatch(TextValue::variable);
        if (varying) {
            result=bounded(dialect,name!=null,operation,copies);
            return;
        }
        if (operation!=TextValue.Op.CONCATENATE) {
            String value=operation==TextValue.Op.REPEAT?repeat(copies):separated();
            result=TextValue.concatenate(operation,operands,copies,value);
            return;
        }
        result=TextValue.concatenate(operation,operands,0,evaluate(dialect,name!=null));
    }

    String evidence() {
        StringJoiner args=new StringJoiner(",",result.op.name()+"(",")");
        Nullability output=result.nullability();
        for (TextJoin branch:alternatives)
            output=TypedValue.alternativeNullability(output,branch.result.nullability());
        for (int i=0;i<operands.size();i++) {
            Nullability state=operands.get(i).nullability();
            for (TextJoin branch:alternatives)
                state=TypedValue.alternativeNullability(state,branch.operands.get(i).nullability());
            args.add("CHARACTER "+state);
        }
        if (result.op==TextValue.Op.REPEAT) args.add("INTEGER NOT_NULL");
        return args+" -> CHARACTER "+output;
    }

    private TextValue bounded(Dialect dialect,boolean function,TextValue.Op op,int copies) throws SqlProblem {
        if (dialect.has(Dialect.Feature.BINARY_CONCAT) && operands.size()!=2)
            throw new SqlProblem("TEXT_CONCAT_SIGNATURE_REQUIRED",start);
        boolean repeat=op==TextValue.Op.REPEAT, separated=op==TextValue.Op.CONCAT_WS;
        if (separated && operands.get(0).nullability()!=Nullability.NOT_NULL)
            throw new SqlProblem("TEXT_CONCAT_SEPARATOR_REQUIRED",start);
        DialectProfile.TextWidth width=null;
        for (TextValue value:operands) if (value.variable()) {
            if (value.type()==null || !value.type().verifiedVarchar() ||
                    width!=null && width!=value.type().textWidth)
                throw new SqlProblem("TEXT_UNICODE_WIDTH_REQUIRED",start);
            width=value.type().textWidth;
        }
        boolean strict=repeat || !separated && (dialect.has(Dialect.Feature.STRICT_CONCAT) ||
                !function && (dialect==Dialect.POSTGRESQL || dialect==Dialect.SQLSERVER));
        boolean nullable=false,alwaysNull=false,nonempty=false,required=false;
        long maximum=0,separatorWidth=0;
        int included=0,mandatory=0;
        boolean bytes=width==DialectProfile.TextWidth.UTF8_BYTES;
        for (int i=0;i<operands.size();i++) {
            TextValue value=operands.get(i);
            NumericRange lengths=value.boundLength(bytes);
            if (lengths!=null && lengths.max.compareTo(java.math.BigDecimal.valueOf(512))>0 &&
                    value.nullability()!=Nullability.NULL_ONLY && !(separated && i==0))
                throw new SqlProblem("TEXT_CONCAT_RESULT_LIMIT",start);
            // Saturate unused separator evidence. A single included slot has
            // no separator, two or more must still pass the result limit.
            long units=lengths!=null?lengths.max.min(java.math.BigDecimal.valueOf(513)).longValueExact():
                    value.variable()?value.type().length:0;
            if (separated && i==0) {
                separatorWidth=units;
                continue;
            }
            if (value.nullability()!=Nullability.NULL_ONLY) {
                if (included++>0) maximum+=separatorWidth;
                maximum+=units*(repeat?copies:1);
            }
            if (value.nullability()==Nullability.NOT_NULL) mandatory++;
            nullable|=value.nullability()!=Nullability.NOT_NULL;
            alwaysNull|=value.nullability()==Nullability.NULL_ONLY;
            nonempty|=value.excludesEmptyText();
            required|=value.excludesEmptyText() && value.nullability()==Nullability.NOT_NULL;
        }
        // Empty strings still occupy a slot in CONCAT_WS, while SQL NULL does not.
        if (separated && mandatory>=2 && operands.get(0).excludesEmptyText()) required=true;
        if (maximum<1 || maximum>512) throw new SqlProblem("TEXT_CONCAT_RESULT_LIMIT",start);
        if (nullable && (dialect==Dialect.MARIADB || dialect==Dialect.TIBERO ||
                dialect.has(Dialect.Feature.EMPTY_IS_NULL) && !required))
            throw new SqlProblem("TEXT_CONCAT_NULL_PROFILE_REQUIRED",start);
        Nullability nulls=!strict || !nullable?Nullability.NOT_NULL:alwaysNull?Nullability.NULL_ONLY:Nullability.NULLABLE;
        return TextValue.boundedJoin(op,operands,copies,SqlType.character((int)maximum,false,width),
                nulls,strict?nonempty:required);
    }

    private String repeat(int copies) throws SqlProblem {
        String value=operands.get(0).value;
        if (value==null) throw new SqlProblem("TEXT_CONCAT_OPERAND_TYPE_REQUIRED",start);
        if (value.isEmpty()) return value;
        if ((long)value.length()*copies>512) throw new SqlProblem("TEXT_CONCAT_RESULT_LIMIT",start);
        StringBuilder text=new StringBuilder(value.length()*copies);
        for (int i=0;i<copies;i++) text.append(value);
        return text.toString();
    }

    private String separated() throws SqlProblem {
        String delimiter=operands.get(0).value;
        if (delimiter==null) throw new SqlProblem("TEXT_CONCAT_SEPARATOR_REQUIRED",start);
        StringJoiner text=new StringJoiner(delimiter);
        for (int i=1;i<operands.size();i++) {
            String value=operands.get(i).value;
            if (value!=null) text.add(value);
            if (text.length()>512) throw new SqlProblem("TEXT_CONCAT_RESULT_LIMIT",start);
        }
        return text.toString();
    }

    private String evaluate(Dialect dialect,boolean function) throws SqlProblem {
        if (dialect.has(Dialect.Feature.BINARY_CONCAT) && operands.size()!=2) throw new SqlProblem("TEXT_CONCAT_SIGNATURE_REQUIRED",start);
        boolean anyNull=operands.stream().anyMatch(value->value.value==null);
        boolean strict=dialect.has(Dialect.Feature.STRICT_CONCAT) || !function && (dialect==Dialect.POSTGRESQL || dialect==Dialect.SQLSERVER);
        if ((dialect==Dialect.TIBERO || dialect==Dialect.MARIADB) && anyNull)
            throw new SqlProblem("TEXT_CONCAT_NULL_PROFILE_REQUIRED",start);
        if (strict && anyNull) {
            if (dialect==Dialect.SQLSERVER &&
                    operands.stream().anyMatch(value->value.value==null && value.type()==null))
                throw new SqlProblem("TEXT_CONCAT_OPERAND_TYPE_REQUIRED",start);
            return null;
        }
        StringBuilder result=new StringBuilder();
        for (TextValue value:operands) {
            if (value.value!=null) result.append(value.value);
            if (result.length()>512) throw new SqlProblem("TEXT_CONCAT_RESULT_LIMIT",start);
        }
        return dialect.has(Dialect.Feature.EMPTY_IS_NULL) && result.length()==0?null:result.toString();
    }

    boolean matches(DialectProfile profile,boolean function) throws SqlProblem {
        Dialect target=profile.dialect;
        for (TextJoin alternative:alternatives) if (!alternative.matches(profile,function)) return false;
        if (function && target.has(Dialect.Feature.BINARY_CONCAT) && operands.size()!=2 || !function &&
                (!profile.pipesConcatenate() || operands.size()!=2)) return false;
        try {
            return varying?result.sameValue(bounded(target,function,result.op,result.count)):
                    Objects.equals(result.value,evaluate(target,function));
        }
        catch (SqlProblem unproved) { unproved.requireRetryable(); return false; }
    }

    private List<TextEdit> edits(SqlSyntax syntax,DialectProfile profile) throws SqlProblem {
        Dialect target=profile.dialect;
        String nativeName=FunctionContracts.joinName(target,result.op);
        if (result.op!=TextValue.Op.CONCATENATE) {
            if (nativeName==null) throw new SqlProblem("TEXT_CONCAT_TARGET_REQUIRED",start);
            return Token.sameWord(nativeName,name.in(syntax.sql))?Collections.emptyList():
                    Collections.singletonList(edit(syntax,name,nativeName));
        }
        boolean originalFunction=name!=null;
        boolean function=originalFunction;
        if (!matches(profile,function)) function=!function;
        if (!matches(profile,function)) throw new SqlProblem("TEXT_CONCAT_NULL_CONTRACT_REQUIRED",start);
        List<TextEdit> edits=new ArrayList<>();
        String operator=target==Dialect.SQLSERVER?"+":"||";
        if (originalFunction) {
            if (function) {
                String previous=name.in(syntax.sql);
                if (!Token.sameWord(previous,nativeName)) edits.add(edit(syntax,name,nativeName));
            } else {
                edits.add(edit(syntax,name,""));
                edits.add(edit(syntax,separator,operator));
            }
        } else if (function) {
            edits.add(edit(syntax,new Span(start,start),nativeName+"("));
            edits.add(edit(syntax,separator,","));
            edits.add(edit(syntax,new Span(end,end),")"));
        } else if (!separator.in(syntax.sql).equals(operator)) edits.add(edit(syntax,separator,operator));
        return edits;
    }

    static Map<Span,TextEdit> edits(List<TextJoin> joins,SqlSyntax source,DialectProfile target) throws SqlProblem {
        Map<Span,TextEdit> edits=new LinkedHashMap<>();
        for (TextJoin join:joins) for (TextEdit edit:join.edits(source,target)) {
            TextEdit previous=edits.putIfAbsent(edit.range,edit);
            if (previous==null) continue;
            if (edit.range.start!=edit.range.end) throw new SqlProblem("TEXT_CONCAT_PATCH_CONFLICT",edit.range.start);
            edits.put(edit.range,edit(source,edit.range,previous.replacement+edit.replacement));
        }
        return edits;
    }

    private static TextEdit edit(SqlSyntax syntax,Span span,String replacement) {
        return new TextEdit(span,span.in(syntax.sql),replacement,Rule.TEXT_CONCAT.id);
    }
}
