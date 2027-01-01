package io.utililabs.jsm.sql;

import io.utililabs.jsm.source.Span;
import java.time.*;
import java.util.*;
import net.sf.jsqlparser.expression.*;

/** Civil time plus an ordered display contract. Numeric masks on a valid literal cannot yield SQL NULL. */
final class FormattedTimestamp implements TypedValue {
    enum Role { FUNCTION, MASK }
    static final class Slot {
        final Role role;
        final FormattedTimestamp value;
        Slot(Role role,FormattedTimestamp value) { this.role=role; this.value=value; }
        boolean matches(Slot other) { return other!=null && role==other.role && TypedValue.sameResult(value,other.value); }
        String lower(String original,DialectProfile from,DialectProfile to,int offset) throws SqlProblem {
            if (functionName(to.dialect)==null) throw new SqlProblem("FORMAT_TARGET_FUNCTION_REQUIRED",offset);
            if (to.dialect.has(Dialect.Feature.TERRITORY_WEEKDAY) && to.gregorianWeekStart==null)
                throw new SqlProblem(value.format.requiresWeekdaySession()?"FORMAT_WEEKDAY_SESSION_REQUIRED":"FORMAT_RETURN_SESSION_REQUIRED",offset);
            if (value.format.requiresUnicode() && (from.textWidth==DialectProfile.TextWidth.UNCONFIRMED ||
                    to.textWidth==DialectProfile.TextWidth.UNCONFIRMED))
                throw new SqlProblem("TEXT_UNICODE_WIDTH_REQUIRED",offset);
            if (value.literalScale>to.dialect.civilTimestampPrecision())
                throw new SqlProblem("TIMESTAMP_PRECISION_LOSS",offset);
            value.checkBoundMask(to);
            if (from.dialect==to.dialect && from.gregorianWeekStart==to.gregorianWeekStart ||
                    from.dialect.has(Dialect.Feature.PERCENT_DATE_FORMAT) && to.dialect.has(Dialect.Feature.PERCENT_DATE_FORMAT)) return original;
            if (role==Role.MASK) {
                String rendered="'"+value.format.nativeTimestampMask(to.dialect,value.civil,
                        from.gregorianWeekStart,to.gregorianWeekStart,offset)+"'";
                // Percent specifiers are case sensitive. For template fields
                // preserve the original case when only the spelling differs.
                if (!from.dialect.has(Dialect.Feature.PERCENT_DATE_FORMAT) &&
                        !to.dialect.has(Dialect.Feature.PERCENT_DATE_FORMAT) && Token.sameWord(original,rendered))
                    return original;
                return rendered;
            }
            String target=functionName(to.dialect);
            return Token.sameWord(original,target)?original:target;
        }
    }

    // Preserve written precision even for trailing zeroes and minute-only masks.
    private final int literalScale;
    final LocalDateTime civil;
    final TemporalFormat format;
    private final TemporalFormat display;
    final TemporalFormat.DisplaySize size;
    private final int maskOffset;
    final transient List<TextValue> boundMasks;
    final TypedValue input;
    private FormattedTimestamp(LocalDateTime civil,TypedValue input,TemporalFormat format,DayOfWeek weekStart,int offset,
                               List<TextValue> boundMasks,int literalScale) throws SqlProblem {
        this.literalScale=literalScale;
        this.input=input;
        this.civil=civil; this.format=format; display=format.bindWeekday(civil,weekStart,offset);
        size=input==null?null:display.displaySize(offset);
        this.boundMasks=boundMasks; maskOffset=offset;
    }
    static String functionName(Dialect db) {
        switch (db) {
            case POSTGRESQL: return "pg_catalog.to_char";
            case MYSQL: case MARIADB: return "DATE_FORMAT";
            case ORACLE: case TIBERO: return "TO_CHAR";
            default: return null;
        }
    }
    static boolean recognizes(Expression expr,Dialect db,RelationScope relations,SchemaCatalog schema,int at) throws SqlProblem {
        if (!(expr instanceof Function)) return false;
        Function call=(Function)expr;
        String name=functionName(db);
        if (name==null || !Token.sameWord(name,FunctionContracts.nativeName(call.getMultipartName(),db)) ||
                call.getParameters()==null || call.getParameters().size()!=2 ||
                !(FunctionContracts.argument(call,1,at) instanceof StringValue || !ExpressionReader.maskSources(FunctionContracts.argument(call,1,at),db,at).isEmpty()))
            return false;
        Expression input=FunctionContracts.argument(call,0,at);
        if (input instanceof Function) {
            List<MetadataInput.Routine> candidates=schema.approvedCandidates(((Function)input).getMultipartName(),db,at);
            return candidates!=null && candidates.stream().anyMatch(r->r.approvedContract!=null && r.returns!=null &&
                    r.returns.type!=null && r.returns.type.family==SqlType.Family.TIMESTAMP);
        }
        return FunctionContracts.temporalArgument(input,relations.argumentType(input,at));
    }
    static FormattedTimestamp read(Function call,ExpressionReader reader,Map<Span,Slot> slots) throws SqlProblem {
        SqlCursor cursor=reader.cursor;
        int start=cursor.position();
        List<String> parts=FunctionContracts.requireName(call,start);
        if (call.getParameters()==null || call.getParameters().size()!=2)
            throw new SqlProblem("AST_EXPRESSION_INCOMPLETE",start);
        Token name=cursor.expect(parts.get(0));
        if (parts.size()==2) { cursor.expect("."); name=cursor.expect(parts.get(1)); }
        Span function=new Span(start,name.span.end);
        if (function.end-start!=String.join(".",parts).length()) throw cursor.problem("FUNCTION_QUALIFIER_TRIVIA_REQUIRED");
        Token open=cursor.expect("(");
        if (!cursor.functionBoundary(function,open.span.start))
            throw new SqlProblem("FUNCTION_NAME_SESSION_REQUIRED",function.end);
        Expression argument=FunctionContracts.argument(call,0,cursor.position());
        TypedValue input=null;
        LocalDateTime civil=null;
        int scale=-1;
        if (argument instanceof DateTimeLiteralExpression) {
            DateTimeLiteralExpression timestamp=(DateTimeLiteralExpression)argument;
            civil=literal(timestamp,cursor);
            scale=TemporalValue.literalScale(timestamp.getValue());
        }
        else {
            int dataStart=cursor.position();
            input=reader.outputValue(argument);
            reader.argumentSince(dataStart,QueryContract.ArgumentRole.TIME_OUTPUT_VALUE);
            if (input==null || input.type()==null || input.type().family!=SqlType.Family.TIMESTAMP || input.type().zone!=SqlType.Zone.NONE ||
                    input.civilRange()==null || input.type().fractionDigits==null)
                throw new SqlProblem("FORMAT_TIMESTAMP_TYPE_REQUIRED",start);
        }
        Dialect dialect=cursor.syntax.dialect;
        SqlType argumentType=input==null?SqlType.metadata(dialect.civilTimestampCast(),null,scale,dialect):input.type();
        reader.requireTimestampFunction(call,argumentType,start);
        return format(call,reader,slots,function,civil,input,scale);
    }

    private static LocalDateTime literal(DateTimeLiteralExpression timestamp,SqlCursor cursor) throws SqlProblem {
        if (timestamp.getType()!=DateTimeLiteralExpression.DateTime.TIMESTAMP) throw cursor.problem("FORMAT_TIMESTAMP_TYPE_REQUIRED");
        cursor.expect("TIMESTAMP");
        Token data=cursor.take();
        String raw=data.span.in(cursor.syntax.sql);
        if (data.kind!=Token.Kind.STRING || !raw.equals(timestamp.getValue()) || !TemporalValue.civilLiteral(raw,cursor.syntax.dialect))
            throw new SqlProblem("FORMAT_TIMESTAMP_LITERAL_REQUIRED",data.span.start);
        if (TemporalValue.literalScale(raw)>cursor.syntax.dialect.civilTimestampPrecision())
            throw new SqlProblem("TIMESTAMP_PRECISION_LOSS",data.span.start);
        LocalDateTime civil;
        try { civil=TemporalValue.parseCivil(raw); }
        catch (DateTimeException ex) { throw new SqlProblem("FORMAT_TIMESTAMP_VALUE_INVALID",data.span.start); }
        if (civil.getYear()<1583) throw new SqlProblem("FORMAT_CALENDAR_PROFILE_REQUIRED",data.span.start);
        return civil;
    }

    private static FormattedTimestamp format(Function call,ExpressionReader reader,Map<Span,Slot> slots,Span function,
                                             LocalDateTime civil,TypedValue input,int scale) throws SqlProblem {
        SqlCursor cursor=reader.cursor;
        cursor.expect(",");
        Expression argument=FunctionContracts.argument(call,1,cursor.position());
        int at=cursor.position();
        String body;
        List<TextValue> inputs=Collections.emptyList();
        if (!(argument instanceof StringValue)) {
            inputs=reader.maskInputs(argument,QueryContract.ArgumentRole.TIME_OUTPUT_MASK);
            body=inputs.get(0).knownText();
        } else {
            Token token=cursor.take();
            if (LiteralQuotes.alternative(token,cursor.syntax.sql,cursor.syntax.dialect))
                throw new SqlProblem("FORMAT_LITERAL_PROFILE_REQUIRED",at);
            body=LiteralQuotes.read(token,cursor.syntax,((StringValue)argument).getValue(),"FORMAT_LITERAL_PROFILE_REQUIRED");
        }
        Span mask=new Span(at,cursor.previousEnd());
        if (body.indexOf('\\')>=0 || body.indexOf('\'')>=0)
            throw new SqlProblem("FORMAT_LITERAL_PROFILE_REQUIRED",at);
        if (body.length()>TemporalFormat.renderLimit(cursor.syntax.dialect))
            throw new SqlProblem("FORMAT_MASK_LENGTH_REQUIRED",at);
        // An observed literal scale is not a declared timestamp precision.
        Integer precision=input==null?null:input.type().fractionDigits;
        TemporalFormat model=inputs.isEmpty()?TemporalFormat.parse(body,cursor.syntax.dialect,at,precision):
                TemporalFormat.parseChoices(ExpressionReader.maskChoices(inputs),cursor.syntax.dialect,
                        TemporalFormat.renderLimit(cursor.syntax.dialect),at,precision);
        if (model.requiresUnicode() && cursor.syntax.profile.textWidth==DialectProfile.TextWidth.UNCONFIRMED)
            throw new SqlProblem("TEXT_UNICODE_WIDTH_REQUIRED",at);
        DayOfWeek weekStart=cursor.syntax.profile.gregorianWeekStart;
        if (cursor.syntax.dialect.has(Dialect.Feature.TERRITORY_WEEKDAY) && weekStart==null)
            throw new SqlProblem(model.requiresWeekdaySession()?"FORMAT_WEEKDAY_SESSION_REQUIRED":"FORMAT_RETURN_SESSION_REQUIRED",at);
        model.nativeTimestampMask(cursor.syntax.dialect,civil,weekStart,weekStart,at);
        cursor.expect(")");
        FormattedTimestamp value=new FormattedTimestamp(civil,input,model,weekStart,at,inputs,scale);
        slots.put(function,new Slot(Role.FUNCTION,value));
        if (inputs.isEmpty()) slots.put(mask,new Slot(Role.MASK,value));
        return value;
    }

    private void checkBoundMask(DialectProfile target) throws SqlProblem {
        if (boundMasks.isEmpty()) return;
        try {
            TemporalFormat candidate=TemporalFormat.parseChoices(ExpressionReader.maskChoices(boundMasks),target.dialect,
                    TemporalFormat.renderLimit(target.dialect),maskOffset,input==null?null:input.type().fractionDigits);
            candidate.nativeTimestampMask(target.dialect,civil,target.gregorianWeekStart,target.gregorianWeekStart,maskOffset);
            if (display.equals(candidate.bindWeekday(civil,target.gregorianWeekStart,maskOffset))) return;
        } catch (SqlProblem differingMask) {
            differingMask.requireRetryable();
            throw new SqlProblem("FORMAT_BIND_TARGET_CONTRACT_REQUIRED",maskOffset);
        }
        throw new SqlProblem("FORMAT_BIND_TARGET_CONTRACT_REQUIRED",maskOffset);
    }
    @Override public String operationEvidence() {
        String argument=input==null?"TIMESTAMP("+literalScale+")":SqlType.evidence(input.type());
        return "TEMPORAL_FORMAT("+argument+")"+(size==null?"":" CHARACTERS "+size.characters+" BYTES "+size.bytes);
    }
    @Override public SqlType type() { return SqlType.text(); }
    @Override public boolean safeToRepeat() { return boundMasks.isEmpty() && (input==null || input.safeToRepeat()); }
    @Override public Nullability nullability() { return input==null?Nullability.NOT_NULL:input.nullability(); }
    String render(int at) throws SqlProblem { return display.renderCivilDigits(civil,at); }
    @Override public boolean sameValue(TypedValue other) { return equals(other); }
    @Override public boolean equals(Object other) {
        if (!(other instanceof FormattedTimestamp)) return false;
        FormattedTimestamp value=(FormattedTimestamp)other;
        return literalScale==value.literalScale && boundMasks.equals(value.boundMasks) && Objects.equals(civil,value.civil) &&
                TypedValue.sameOptional(input,value.input) && display.equals(value.display);
    }
    @Override public int hashCode() { return Objects.hash(civil,input,display,boundMasks,literalScale); }
}
