package io.utililabs.jsm.sql;

import java.math.BigDecimal;
import java.util.Objects;

/** Text interpreted as an exact numeric object with an explicit destination domain. */
final class NumericParse implements TypedValue {
    final TextValue text;
    private final NumericRange range;
    private final Nullability nulls;
    private final SqlType result;
    private final BigDecimal value;

    NumericParse(TextValue text,SqlType result,DialectProfile profile,int offset) throws SqlProblem {
        this.text=text;
        this.result=result;
        nulls=text.nullability();
        if (nulls==Nullability.NULL_ONLY) {
            value=null;
            range=null;
        } else if (text.knownText()!=null && nulls==Nullability.NOT_NULL) {
            value=parse(text.knownText(),result,profile,offset);
            range=NumericRange.point(value);
        } else {
            if (nulls==Nullability.UNKNOWN)
                throw new SqlProblem("NUMERIC_TEXT_VALUE_REQUIRED",offset);
            range=text.parsedNumericRange(result,profile,offset);
            value=result.knownResult(range,nulls);
        }
    }

    private static final java.util.regex.Pattern INTEGER=java.util.regex.Pattern.compile("[+-]?[0-9]{1,38}");
    private static final java.util.regex.Pattern DECIMAL=java.util.regex.Pattern.compile("[+-]?[0-9]{1,38}(?:\\.[0-9]{1,38})?");

    private static BigDecimal parse(String input,SqlType result,DialectProfile profile,int offset) throws SqlProblem {
        BigDecimal value;
        java.util.regex.Pattern syntax=result.integer==null?DECIMAL:INTEGER;
        if (input==null || !syntax.matcher(input).matches()) throw new SqlProblem("NUMERIC_TEXT_VALUE_REQUIRED",offset);
        if (input.indexOf('.')>=0 && !decimalPoint(profile))
            throw new SqlProblem("NUMERIC_TEXT_LOCALE_REQUIRED",offset);
        try { value=result.exactNumber(new BigDecimal(input)); }
        catch (ArithmeticException rounding) { throw new SqlProblem("NUMERIC_TEXT_ROUNDING_OR_RANGE_REQUIRED",offset); }
        if (value==null) throw new SqlProblem("NUMERIC_TEXT_ROUNDING_OR_RANGE_REQUIRED",offset);
        return value;
    }

    static boolean decimalPoint(DialectProfile profile) {
        if (profile.dialect==Dialect.ORACLE) {
            String setting=profile.session.get("number-format");
            return setting!=null && setting.length()==2 && setting.charAt(0)=='.' && setting.charAt(1)!='.';
        }
        return profile.dialect!=Dialect.TIBERO;
    }

    @Override public SqlType type() { return result; }
    @Override public BigDecimal knownNumber() { return value; }
    @Override public NumericRange numericRange() { return range; }
    @Override public Nullability nullability() { return nulls; }
    @Override public boolean safeToRepeat() { return text.safeToRepeat(); }
    @Override public boolean sameValue(TypedValue other) {
        if (!(other instanceof NumericParse)) return false;
        NumericParse parsed=(NumericParse)other;
        return text.equals(parsed.text) && result.sameNumericDomain(parsed.result) &&
                nulls==parsed.nulls && Objects.equals(range,parsed.range) && Objects.equals(value,parsed.value);
    }
}
