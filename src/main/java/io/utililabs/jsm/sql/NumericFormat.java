package io.utililabs.jsm.sql;

import java.util.*;
import java.math.*;

/** TO_CHAR numeric display elements remain distinct from the numeric object's precision and scale. */
final class NumericFormat {
    static final int MAX_MASK_UNITS=64;
    enum Element { ZERO, OPTIONAL_DIGIT, DECIMAL, GROUP, LOCAL_DECIMAL, LOCAL_GROUP, SIGN, TRAILING_MINUS,
        NEGATIVE_BRACKETS, CURRENCY, LOCAL_CURRENCY, FILL_MODE, SCIENTIFIC, LITERAL }
    static final class Part {
        final Element kind;
        final String text;
        Part(Element kind,String text) { this.kind=kind; this.text=text; }
    }
    final String mask;
    final List<Part> parts;
    final int integerSlots,optionalSlots;
    final boolean grouped,trailing,brackets,fill;
    private final boolean validLayout;
    final int mandatoryFraction, optionalFraction;
    final boolean local, scientific, currency;
    private NumericFormat(String mask,List<Part> parts,int mandatory,int optional,boolean local,boolean scientific) {
        this.mask=mask;
        this.parts=Collections.unmodifiableList(parts); mandatoryFraction=mandatory; optionalFraction=optional;
        this.local=local; this.scientific=scientific;
        fill=!parts.isEmpty() && parts.get(0).kind==Element.FILL_MODE;
        currency=fill && mask.startsWith("FM") && parts.size()>2 && (parts.get(1).kind==Element.CURRENCY ||
                "\"$\"".equals(parts.get(1).text));
        int width=0,section=0,padding=0;
        boolean fraction=false,separated=false,minus=false,paired=false,valid=true;
        for (Part part:parts) {
            if (currency && part==parts.get(1)) continue;
            if (minus) valid=false;
            switch (part.kind) {
                case FILL_MODE:
                    if (part!=parts.get(0)) valid=false;
                    break;
                case TRAILING_MINUS: minus=true; break;
                case NEGATIVE_BRACKETS: minus=true; paired=true; break;
                case DECIMAL: fraction=true; break;
                case GROUP:
                    if (fraction || section==0 || section>3 || separated && section!=3) valid=false;
                    separated=true;
                    section=0;
                    break;
                case ZERO: case OPTIONAL_DIGIT:
                    if (!fraction) {
                        if (part.kind==Element.OPTIONAL_DIGIT) {
                            if (width!=padding) valid=false;
                            padding++;
                        }
                        width++;
                        section++;
                    }
                    break;
                default: valid=false;
            }
        }
        integerSlots=width; optionalSlots=padding;
        grouped=separated; trailing=minus; brackets=paired;
        // Mandatory digits keep their zeros. Optional fractional slots and sign
        // modifiers have dialect-specific fill semantics and need separate proof.
        validLayout=valid && (!fill || padding<width && optional==0 && !minus && (!separated || padding==0)) && width>0 && (!fraction || mandatory+optional>0 && padding<width) &&
                (!separated || section==3);
    }

    static NumericFormat parse(String mask,int position) throws SqlProblem {
        if (mask==null || mask.isEmpty()) throw new SqlProblem("NUMERIC_FORMAT_MODEL_UNRESOLVED",position);
        if (mask.length()>MAX_MASK_UNITS) throw new SqlProblem("FORMAT_MASK_LENGTH_REQUIRED",position);
        boolean fraction=false,locale=false,scientific=false;
        int mandatory=0,optional=0;
        List<Part> parts=new ArrayList<>();
        for (int i=0;i<mask.length();) {
            int start=i;
            Element e;
            if (Token.matches(mask,i,"EEEE")) { e=Element.SCIENTIFIC;i+=4;scientific=true; }
            else if (Token.matches(mask,i,"FM")) { e=Element.FILL_MODE;i+=2; }
            else if (Token.matches(mask,i,"MI")) { e=Element.TRAILING_MINUS;i+=2; }
            else if (Token.matches(mask,i,"PR")) { e=Element.NEGATIVE_BRACKETS;i+=2; }
            else {
                char c=Token.upper(mask.charAt(i++));
                switch(c) {
                    case '0': e=Element.ZERO;if (fraction) mandatory++; break;
                    case '9': e=Element.OPTIONAL_DIGIT;if (fraction) optional++; break;
                    case '.': case 'D':
                        if (fraction) throw new SqlProblem("NUMERIC_FORMAT_MODEL_UNRESOLVED",position);
                        fraction=true; e=c=='.'?Element.DECIMAL:Element.LOCAL_DECIMAL; locale|=c=='D'; break;
                    case ',': e=Element.GROUP;break;
                    case 'G': e=Element.LOCAL_GROUP;locale=true;break;
                    case 'S': e=Element.SIGN;break;
                    case '$': e=Element.CURRENCY;break;
                    case 'L': case 'C': e=Element.LOCAL_CURRENCY;locale=true;break;
                    case '"':
                        int end=mask.indexOf('"',i);
                        if(end<0)throw new SqlProblem("NUMERIC_FORMAT_MODEL_UNRESOLVED",position);
                        i=end+1; e=Element.LITERAL;break;
                    case ' ': e=Element.LITERAL;break;
                    default: throw new SqlProblem("NUMERIC_FORMAT_MODEL_UNRESOLVED",position);
                }
            }
            parts.add(new Part(e,mask.substring(start,i)));
        }
        return new NumericFormat(mask,parts,mandatory,optional,locale,scientific);
    }

    // Runtime variants may change padding, but cannot move a sign, separator or decimal point.
    static boolean sameLayout(String first,String next) {
        if (first==null || next==null || first.length()!=next.length()) return false;
        for (int i=0;i<first.length();i++) {
            char a=first.charAt(i),b=next.charAt(i);
            if (a!=b && !((a=='0' || a=='9') && (b=='0' || b=='9'))) return false;
        }
        return true;
    }

    String reviewReason() {
        if (local) return "NUMERIC_FORMAT_LOCALE_REQUIRED";
        if (scientific) return "NUMERIC_EXPONENT_RENDERING_REQUIRED";
        return "NUMERIC_PADDING_AND_SCALE_RULE_REQUIRED";
    }

    String currencyMask(Dialect dialect) {
        return "FM"+(dialect==Dialect.POSTGRESQL?"\"$\"":"$")+mask.substring(2+parts.get(1).text.length());
    }

    boolean portableExponent() {
        if (!scientific || parts.size()<4 || parts.get(0).kind!=Element.OPTIONAL_DIGIT ||
                parts.get(1).kind!=Element.DECIMAL || parts.get(parts.size()-1).kind!=Element.SCIENTIFIC ||
                !parts.get(parts.size()-1).text.equals("EEEE") || parts.size()>40) return false;
        for (int i=2;i<parts.size()-1;i++) if (parts.get(i).kind!=Element.OPTIONAL_DIGIT) return false;
        return true;
    }

    String exponent(BigDecimal value,char marker,int at) throws SqlProblem {
        if (!portableExponent() || value==null || marker!='e' && marker!='E')
            throw new SqlProblem("NUMERIC_EXPONENT_RENDERING_REQUIRED",at);
        long power=value.signum()==0?0L:(long)value.precision()-value.scale()-1;
        if (power < -99 || power>99 || value.precision()>38)
            throw new SqlProblem("NUMERIC_FORMAT_OVERFLOW",at);
        BigDecimal coefficient=value.signum()==0?BigDecimal.ZERO:value.abs().scaleByPowerOfTen(-(int)power);
        try { coefficient=coefficient.setScale(optionalFraction,RoundingMode.UNNECESSARY); }
        catch (ArithmeticException loss) { throw new SqlProblem("NUMERIC_FORMAT_ROUNDING_REQUIRED",at); }
        return (value.signum()<0?"-":" ")+coefficient.toPlainString()+marker+(power<0?"-":"+")+
                (Math.abs(power)<10?"0":"")+Math.abs(power);
    }

    String fixedMask(char decimal,int at) throws SqlProblem {
        if (portableExponent()) return mask;
        if (currency && validLayout && optionalSlots==0 && !grouped) return currencyMask(Dialect.ORACLE);
        StringBuilder mask=new StringBuilder();
        boolean group=false,localizedGroup=false,literalPoint=false;
        for (Part part:parts) {
            if (part.kind==Element.FILL_MODE && part==parts.get(0)) mask.append(part.text);
            else if (part.kind==Element.LOCAL_DECIMAL && decimal!='\0') mask.append('.');
            else if (part.kind==Element.LOCAL_GROUP && (decimal=='.' || decimal==',')) {
                localizedGroup=true;
                mask.append(',');
            } else if (part.kind==Element.GROUP) {
                group=true;
                mask.append(',');
            } else if (part.kind==Element.ZERO || part.kind==Element.OPTIONAL_DIGIT ||
                    part.kind==Element.TRAILING_MINUS || part.kind==Element.NEGATIVE_BRACKETS || part.kind==Element.DECIMAL) {
                literalPoint|=part.kind==Element.DECIMAL;
                mask.append(part.text);
            }
            else throw new SqlProblem(reviewReason(),at);
        }
        if (group && local || localizedGroup && literalPoint) throw new SqlProblem(reviewReason(),at);
        return mask.toString();
    }

    NumericRange checkedDomain(TypedValue input,int at) throws SqlProblem {
        NumericRange range=input.nullability()==TypedValue.Nullability.NULL_ONLY?
                NumericRange.point(BigDecimal.ZERO):NumericRange.projected(input);
        if (range==null) {
            SqlType type=input.type();
            if (type==null || type.integer==null && (type.family!=SqlType.Family.EXACT_DECIMAL ||
                    type.precision==null || type.scale==null)) throw new SqlProblem("NUMERIC_FORMAT_INPUT_REQUIRED",at);
            range=NumericRange.declared(type);
        }
        if (!range.exactAtScale(mandatoryFraction+optionalFraction))
            throw new SqlProblem("NUMERIC_FORMAT_ROUNDING_REQUIRED",at);
        if (currency && range.min.signum()<0) throw new SqlProblem("NUMERIC_FORMAT_SIGN_REQUIRED",at);
        fixedDecimal(range.min.abs().max(range.max.abs()),at);
        return range;
    }

    // Sign and padding are correlated. A long positive value cannot inherit
    // a minus from a shorter negative caller, even after a one-sided trim.
    NumericRange widths(NumericRange range,TextTrim.Side trim) {
        NumericRange.Outcomes sizes=new NumericRange.Outcomes();
        bands(range,(first,last,negative)->addWidths(sizes,first,last,negative,trim));
        return sizes.domain(SqlType.decimal("DECIMAL",10,0));
    }

    private interface Band {
        void visit(int first,int last,boolean negative);
    }

    private static void bands(NumericRange range,Band target) {
        if (!range.choices.isEmpty()) {
            for (TypedValue choice:range.choices) {
                BigDecimal n=choice.knownNumber();
                int count=wholeDigits(n);
                target.visit(count,count,n.signum()<0);
            }
        } else {
            if (range.min.signum()<0)
                target.visit(wholeDigits(range.max.min(BigDecimal.ZERO)),wholeDigits(range.min),true);
            if (range.max.signum()>=0)
                target.visit(wholeDigits(range.min.max(BigDecimal.ZERO)),wholeDigits(range.max),false);
        }
    }

    // Only the position of each digit matters. Use the renderer itself to
    // place signs, padding and suppressed separators, without sampling data.
    List<int[]> digitLayouts(NumericRange range) {
        if (range==null || !validLayout || integerSlots>38 || mandatoryFraction+optionalFraction>38)
            return Collections.emptyList();
        BitSet seen=new BitSet();
        List<int[]> layouts=new ArrayList<>();
        bands(range,(first,last,negative)->{
            for (int digits=first;digits<=last && digits<=integerSlots;digits++) {
                int slot=emptySlots(digits)*2+(negative?1:0);
                if (seen.get(slot)) continue;
                seen.set(slot);
                layouts.add(render(null,digits,negative).chars().toArray());
            }
        });
        return layouts;
    }

    private void addWidths(NumericRange.Outcomes sizes,int first,int last,boolean negative,
                           TextTrim.Side trim) {
        boolean left=fill || trim!=null && trim!=TextTrim.Side.TRAILING;
        boolean right=trim!=null && trim!=TextTrim.Side.LEADING;
        int fraction=mandatoryFraction+optionalFraction;
        int width=(currency?1:0)+integerSlots+(grouped?(integerSlots-1)/3:0)+(fraction==0?0:fraction+1);
        // PR owns both edges. A positive blank can disappear independently
        // at either edge, but both negative markers survive space trimming.
        if ((!trailing || brackets) && (negative || !left)) width++;
        if (trailing && (negative || !right)) width++;
        for (int digits=first;digits<=last;digits++) {
            sizes.add(NumericRange.point(BigDecimal.valueOf(width-(left?leadingSpaces(digits):0))));
            // Optional positions start contributing once the mandatory
            // positions are full. Keep every larger width up to the last slot.
            if (!left || optionalSlots==0 || digits>=integerSlots) break;
        }
    }

    private static int wholeDigits(BigDecimal n) {
        return n.signum()==0?1:Math.max(1,n.precision()-n.scale());
    }

    private int emptySlots(int digits) {
        return Math.min(optionalSlots,Math.max(0,integerSlots-digits));
    }

    int leadingSpaces(int digits) {
        int skipped=emptySlots(digits);
        // A suppressed separator occupies one padding position, not a printed comma.
        return grouped?skipped+(integerSlots-1)/3-(integerSlots-skipped-1)/3:skipped;
    }

    String fixedDecimal(BigDecimal value,int at) throws SqlProblem {
        if (local || scientific) throw new SqlProblem(reviewReason(),at);
        if (!validLayout) throw new SqlProblem(reviewReason(),at);
        int width=integerSlots,digits=mandatoryFraction+optionalFraction;
        if (value==null) throw new SqlProblem("NUMERIC_FORMAT_INPUT_REQUIRED",at);
        if (currency && value.signum()<0) throw new SqlProblem("NUMERIC_FORMAT_SIGN_REQUIRED",at);
        // Reject impossible exponents before BigDecimal allocates powers of ten.
        if (value.signum()!=0 && (long)value.precision()-value.scale()>width)
            throw new SqlProblem("NUMERIC_FORMAT_OVERFLOW",at);
        if (value.signum()!=0 && (long)value.scale()-digits>=value.precision())
            throw new SqlProblem("NUMERIC_FORMAT_ROUNDING_REQUIRED",at);
        BigDecimal exact;
        try { exact=(value.signum()==0?BigDecimal.ZERO:value.abs()).setScale(digits,RoundingMode.UNNECESSARY); }
        catch (ArithmeticException ex) { throw new SqlProblem("NUMERIC_FORMAT_ROUNDING_REQUIRED",at); }
        String decimal=exact.toPlainString();
        int wholeDigits=digits>0?decimal.length()-digits-1:decimal.length();
        if (wholeDigits>width) throw new SqlProblem("NUMERIC_FORMAT_OVERFLOW",at);
        return render(decimal,wholeDigits,value.signum()<0);
    }

    private String render(String decimal,int wholeDigits,boolean negative) {
        int spaces=leadingSpaces(wholeDigits),printed=integerSlots-emptySlots(wholeDigits);
        StringBuilder display=new StringBuilder();
        if (!fill) for (int i=0;i<spaces;i++) display.append(' ');
        if (currency) display.append('$');
        char sign=negative?'-':' ';
        if (brackets) display.append(negative?'<':' ');
        else if (!trailing && (!fill || sign=='-')) display.append(sign);
        for (int remaining=printed;remaining>0;remaining--) {
            if (grouped && remaining!=printed && remaining%3==0) display.append(',');
            display.append(decimal==null || remaining>wholeDigits?'0':decimal.charAt(wholeDigits-remaining));
        }
        if (decimal!=null) display.append(decimal,wholeDigits,decimal.length());
        else if (mandatoryFraction+optionalFraction>0) {
            display.append('.');
            for (int i=0;i<mandatoryFraction+optionalFraction;i++) display.append('0');
        }
        if (brackets) display.append(negative?'>':' ');
        else if (trailing) display.append(sign);
        return display.toString();
    }
}
