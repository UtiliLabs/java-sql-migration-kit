package io.utililabs.jsm.sql;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Objects;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.EnumMap;
import java.nio.charset.StandardCharsets;

/** Character expressions retain either exact text or a bounded domain and its input lineage. */
final class TextValue implements TypedValue {
    static final int MAX_UNITS=512;
    enum Op { COLUMN, ALTERNATIVES, DERIVED, LITERAL, BIND, TIMESTAMP_DISPLAY, NUMERIC_DISPLAY, REPLACE, TRIM, SUBSTRING, LPAD, RPAD, CONCATENATE, CONCAT_WS, REPEAT, CAST, LOWER, UPPER, BINARY_COLLATION, JSON_SCALAR }
    final Op op;
    final String value;
    final TextValue input;
    private final Object source;
    final int start,count;
    private final SqlType domain;
    private final Nullability joinNulls;
    private final boolean joinNonempty;
    private final int operandHash;
    // Per immutable expression, including an unknown result. Never share caller
    // evidence through a global cache or use a capacity as an observed string.
    private transient volatile java.util.Optional<NumericRange> characters,encodedBytes,digits;

    private TextValue(Op op,String value,TextValue input,Object source,int start,int count,SqlType domain) {
        this(op,value,input,source,start,count,domain,null,false);
    }

    private TextValue(Op op,String value,TextValue input,Object source,int start,int count,SqlType domain,
                      Nullability joinNulls,boolean joinNonempty) {
        this.joinNulls=joinNulls;
        this.joinNonempty=joinNonempty;
        // Immutable operand lists can reuse child hashes even for long operator chains.
        this.operandHash=source instanceof List<?>?source.hashCode():0;
        this.op=op; this.value=value; this.input=input; this.source=source;
        this.start=start; this.count=count; this.domain=domain;
    }
    /** One immutable snapshot per expression, reused for every comparison and flow pass. */
    private static final class Alternatives extends java.util.AbstractList<TextValue> implements java.util.RandomAccess {
        private final TextValue[] values;
        Alternatives(List<TextValue> source) { values=source.toArray(new TextValue[0]); }
        @Override public TextValue get(int index) { return values[index]; }
        @Override public int size() { return values.length; }
    }

    static TextValue alternatives(List<TextValue> values,int at) throws SqlProblem {
        if (values.isEmpty()) throw new SqlProblem("BIND_CHARACTER_DOMAIN_REQUIRED",at);
        TextValue first=values.get(0);
        if (values.size()==1) return first;
        Nullability state=TypedValue.alternativeNullability(values);
        String exact=first.value;
        long minimum=-1;
        for (TextValue value:values) {
            if (first.domain==null || value.domain==null || !first.domain.sameCharacterDomain(value.domain))
                throw new SqlProblem("TEXT_RETURN_WIDTH_CONTRACT_REQUIRED",at);
            if (!Objects.equals(exact,value.value)) exact=null;
            if (value.nullability()!=Nullability.NULL_ONLY) {
                long units=value.minimumUnits();
                if (minimum<0 || units<minimum) minimum=units;
            }
        }
        if (minimum<0) minimum=0;
        if (minimum>Integer.MAX_VALUE) throw new SqlProblem("TEXT_RETURN_WIDTH_CONTRACT_REQUIRED",at);
        return new TextValue(Op.ALTERNATIVES,exact,null,new Alternatives(values),
                0,(int)minimum,first.domain,state,minimum>0);
    }

    // A predicate does not publish a JDBC column. Its input alternatives need no
    // synthetic common VARCHAR width, but each keeps its binding and collation.
    static TextValue comparisonChoices(List<TextValue> values) {
        if (values.size()==1) return values.get(0);
        return new TextValue(Op.ALTERNATIVES,null,null,new Alternatives(values),
                0,0,null,TypedValue.alternativeNullability(values),false);
    }

    static List<? extends TypedValue> comparisonChoices(TypedValue value) {
        if (value instanceof TextValue) {
            TextValue text=(TextValue)value;
            if (text.domain==null && text.source instanceof Alternatives) return (Alternatives)text.source;
        }
        return Collections.singletonList(value);
    }

    static TextValue column(TypedValue field,DialectProfile profile,int at) throws SqlProblem {
        if (!(field instanceof Scalar) || ((Scalar)field).field==null || field.type()==null ||
                !field.type().verifiedVarchar() || field.type().textWidth!=profile.textWidth ||
                !field.excludesEmptyText() && profile.dialect.has(Dialect.Feature.EMPTY_IS_NULL))
            throw new SqlProblem("TEXT_COLUMN_DOMAIN_REQUIRED",at);
        return new TextValue(Op.COLUMN,field.knownText(),null,field,0,0,field.type());
    }

    List<TextValue> columnChoices() {
        if (op!=Op.COLUMN || !variable() || nullability()==Nullability.UNKNOWN)
            return Collections.singletonList(this);
        TextBounds bounds=((Scalar)source).textBounds();
        boolean nullable=nullability()==Nullability.NULLABLE;
        if (bounds==null || bounds.alternatives.isEmpty() || nullable && bounds.alternatives.size()>=TextBounds.MAX_VALUES)
            return Collections.singletonList(this);
        List<TextValue> choices=new ArrayList<>();
        for (String text:bounds.alternatives)
            choices.add(new TextValue(op,text,null,source,0,0,domain,Nullability.NOT_NULL,true));
        if (nullable) choices.add(new TextValue(op,null,null,source,0,0,domain,Nullability.NULL_ONLY,false));
        return choices;
    }

    static TextValue derived(TypedValue value,DialectProfile profile,int at) throws SqlProblem {
        if (value.type()==null || !value.type().verifiedVarchar() || value.type().textWidth!=profile.textWidth ||
                value.nullability()!=Nullability.NULL_ONLY && !value.excludesEmptyText())
            throw new SqlProblem("TEXT_DERIVED_DOMAIN_REQUIRED",at);
        return new TextValue(Op.DERIVED,value.knownText(),null,value,0,0,value.type());
    }

    // Resolve finite character alternatives without losing the complete owning
    // expression. Null arms of COALESCE fall through to its next argument.
    static List<TextValue> derivedChoices(TypedValue owner,DialectProfile profile,int at) throws SqlProblem {
        TextValue original=derived(owner,profile,at);
        List<TextValue> result=new ArrayList<>();
        if (!original.variable() || owner.nullability()==Nullability.UNKNOWN)
            return Collections.singletonList(original);
        java.util.Set<String> distinct=nonNullTexts(owner);
        if (distinct==null) return Collections.singletonList(original);
        if (owner.nullability()==Nullability.NULLABLE) distinct.add(null);
        if (distinct.isEmpty() || distinct.size()>64) return Collections.singletonList(original);
        for (String exact:distinct) result.add(new TextValue(Op.DERIVED,exact,null,owner,0,0,owner.type(),
                exact==null?Nullability.NULL_ONLY:Nullability.NOT_NULL,exact!=null));
        return result;
    }

    static String singleNonNullText(TypedValue value) {
        String exact=value.knownText();
        if (exact!=null) return exact;
        java.util.Set<String> choices=nonNullTexts(value);
        return choices!=null && choices.size()==1?choices.iterator().next():null;
    }

    private static java.util.Set<String> nonNullTexts(TypedValue owner) {
        Deque<TypedValue> work=new java.util.ArrayDeque<>();
        work.push(owner);
        int budget=128;
        java.util.Set<String> distinct=new java.util.LinkedHashSet<>();
        while (!work.isEmpty()) {
            TypedValue value=work.pop();
            if (--budget<0 || value.nullability()==Nullability.UNKNOWN)
                return null;
            if (value.nullability()==Nullability.NULL_ONLY) continue;
            String exact=value.knownText();
            if (exact!=null) {
                if (exact.isEmpty() || exact.length()>MAX_UNITS)
                    return null;
                distinct.add(exact);
                if (distinct.size()>64) return null;
                continue;
            }
            if (value instanceof Scalar || value instanceof SubqueryValue ||
                    value instanceof TextValue && ((TextValue)value).op==Op.COLUMN) {
                TextBounds bounds=value.textBounds();
                if (bounds==null || bounds.alternatives.isEmpty()) return null;
                distinct.addAll(bounds.alternatives);
                if (distinct.size()>TextBounds.MAX_VALUES) return null;
                continue;
            }
            List<?> children;
            if (value instanceof CaseValue) children=((CaseValue)value).reachable;
            else if (value instanceof WindowValue) children=((WindowValue)value).reachable();
            else if (value instanceof NullFallback) children=((NullFallback)value).reachable;
            else if (value instanceof TextValue && ((TextValue)value).op==Op.ALTERNATIVES)
                children=(List<?>)((TextValue)value).source;
            else return null;
            if (children.isEmpty() || children.size()>budget-work.size()) return null;
            for (int i=children.size()-1;i>=0;i--) {
                Object child=children.get(i);
                if (!(child instanceof TypedValue)) return null;
                work.push((TypedValue)child);
            }
        }
        return distinct;
    }

    boolean variable() { return value==null && nullability()!=Nullability.NULL_ONLY; }

    static TextValue literal(String value) { return new TextValue(Op.LITERAL,value,null,null,0,0,null); }
    static TextValue storedLiteral(String value,SqlType domain) {
        return new TextValue(Op.LITERAL,value,null,null,0,0,domain);
    }
    int bindingOrdinal() { return op==Op.BIND?((Scalar)source).bind:0; }
    static TextValue bound(BindContract contract,int ordinal) {
        return new TextValue(Op.BIND,contract.exactText(),null,Scalar.bound(contract,ordinal),0,0,null);
    }
    static TextValue boundedBind(BindContract contract,int ordinal,SqlType capacity) {
        return new TextValue(Op.BIND,null,null,Scalar.bound(contract,ordinal),0,contract.minCharacters,capacity,
                contract.nullability,!contract.mayBeEmpty);
    }
    static TextValue json(JsonPath path,int pathOrdinal,boolean memberPath) {
        return new TextValue(Op.JSON_SCALAR,path.value,null,path,pathOrdinal,memberPath?1:0,null);
    }
    static TextValue timestamp(FormattedTimestamp timestamp,DialectProfile.TextWidth width,int at) throws SqlProblem {
        if (timestamp.input!=null) {
            if (width==DialectProfile.TextWidth.UNCONFIRMED) throw new SqlProblem("TEXT_UNICODE_WIDTH_REQUIRED",at);
            return new TextValue(Op.TIMESTAMP_DISPLAY,null,null,timestamp,0,0,SqlType.character(
                    timestamp.size.units(width==DialectProfile.TextWidth.UTF8_BYTES,null),false,width));
        }
        return new TextValue(Op.TIMESTAMP_DISPLAY,timestamp.render(at),null,timestamp,0,0,null);
    }
    static TextValue number(Scalar value,String mask,char decimal,DialectProfile.TextWidth width,int at,List<TextValue> maskInputs) throws SqlProblem {
        return number(value,mask,decimal,width,at,maskInputs,value.bind!=0);
    }
    static TextValue number(TypedValue value,String mask,char decimal,DialectProfile.TextWidth width,int at,
                            List<TextValue> maskInputs,boolean bound) throws SqlProblem {
        java.math.BigDecimal exact=value.nullability()==Nullability.NOT_NULL?value.knownNumber():null;
        return number(value,mask,decimal,width,at,maskInputs,bound,exact);
    }
    static TextValue number(TypedValue value,String mask,char decimal,DialectProfile.TextWidth width,int at,
                            List<TextValue> maskInputs,boolean bound,java.math.BigDecimal exact) throws SqlProblem {
        return number(value,NumericFormat.parse(mask,at),decimal,width,at,maskInputs,bound,exact);
    }
    static TextValue number(TypedValue value,NumericFormat format,char decimal,DialectProfile.TextWidth width,int at,
                            List<TextValue> maskInputs,boolean bound,java.math.BigDecimal exact) throws SqlProblem {
        String mask=format.mask;
        if (exact==null) {
            if (width==DialectProfile.TextWidth.UNCONFIRMED) throw new SqlProblem("TEXT_UNICODE_WIDTH_REQUIRED",at);
            NumericRange numbers=format.checkedDomain(value,at);
            int size=format.widths(numbers,null).max.intValueExact();
            return new TextValue(Op.NUMERIC_DISPLAY,null,null,new NumericDisplay.Value(value,format,mask.indexOf('.')>=0 || mask.indexOf(',')>=0?decimal:'.',maskInputs,bound,numbers),
                    0,0,SqlType.character(size,false,width));
        }
        String rendered=format.fixedDecimal(exact,at);
        if (decimal==',') rendered=NumericDisplay.localized(rendered);
        char point=mask.indexOf('.')>=0 || mask.indexOf(',')>=0?decimal:'.';
        return new TextValue(Op.NUMERIC_DISPLAY,rendered,null,new NumericDisplay.Value(value,format,point,maskInputs,bound,NumericRange.point(exact)),0,0,null);
    }
    TextValue replace(TextValue find,TextValue replacement,Dialect from,Dialect to,int at) throws SqlProblem {
        if (find.value==null || replacement.value==null || find.value.isEmpty() || replacement.value.isEmpty())
            throw new SqlProblem("TEXT_REPLACE_NULL_OR_EMPTY_REQUIRED",at);
        boolean exact=literalMatching(from) && literalMatching(to);
        if (!exact && (variable() || value!=null && (!value.matches("[0-9]+") || !find.value.matches("[0-9]+"))))
            throw new SqlProblem("TEXT_REPLACE_COLLATION_REQUIRED",at);
        List<TextValue> operands=java.util.Arrays.asList(this,find,replacement);
        if (variable()) {
            if (!excludesEmptyText() || domain==null || !domain.verifiedVarchar())
                throw new SqlProblem("TEXT_REPLACE_DOMAIN_REQUIRED",at);
            boolean bytes=domain.textWidth==DialectProfile.TextWidth.UTF8_BYTES;
            NumericRange measured=boundLength(bytes);
            long limit=measured==null?domain.length:Math.min(domain.length,measured.max.longValueExact());
            int matched=units(find.value,bytes),inserted=units(replacement.value,bytes);
            if (inserted>matched) limit+=matchLimit(limit,matched,find,bytes)*(inserted-matched);
            if (limit>MAX_UNITS) throw new SqlProblem("TEXT_REPLACE_RESULT_LIMIT",at);
            return boundedJoin(Op.REPLACE,operands,0,SqlType.character((int)limit,false,domain.textWidth),nullability(),true);
        }
        String result=value==null?null:value.replace(find.value,replacement.value);
        if (result!=null && result.length()>MAX_UNITS) throw new SqlProblem("TEXT_REPLACE_RESULT_LIMIT",at);
        return concatenate(Op.REPLACE,operands,0,result);
    }

    // A match consumes both code points and encoded bytes. The tighter ceiling
    // limits expansion, even when the declared VARCHAR capacity is much larger.
    private long matchLimit(long capacity,int matched,TextValue find,boolean bytes) {
        long matches=capacity/matched;
        if (matches==0) return 0;
        NumericRange other=boundLength(!bytes);
        if (other!=null) matches=Math.min(matches,other.max.longValueExact()/units(find.value,!bytes));
        return matches;
    }

    private static boolean literalMatching(Dialect dialect) {
        return dialect==Dialect.POSTGRESQL || dialect==Dialect.MYSQL || dialect==Dialect.MARIADB;
    }

    static TextValue exponent(TypedValue input,NumericFormat format,Dialect dialect,int at,
                              List<TextValue> masks,boolean bound,java.math.BigDecimal exact) throws SqlProblem {
        String result=format.exponent(exact,NumericDisplay.exponentMarker(dialect),at);
        return new TextValue(Op.NUMERIC_DISPLAY,result,null,new NumericDisplay.Value(input,format,'.',
                masks,bound,NumericRange.point(exact)),0,0,null);
    }

    boolean scientificDisplay() {
        return op==Op.NUMERIC_DISPLAY && source instanceof NumericDisplay.Value &&
                ((NumericDisplay.Value)source).format.scientific;
    }

    TextValue exponentReplacement(char find,char replacement,int at) throws SqlProblem {
        if (op!=Op.NUMERIC_DISPLAY || value==null || value.indexOf(find)<0 ||
                !((NumericDisplay.Value)source).format.scientific)
            throw new SqlProblem("NUMERIC_EXPONENT_RENDERING_REQUIRED",at);
        return new TextValue(op,value.replace(find,replacement),null,source,0,0,null);
    }

    TextValue decimalReplacement(boolean swap,int at) throws SqlProblem {
        if (op!=Op.NUMERIC_DISPLAY || !(source instanceof NumericDisplay.Value))
            throw new SqlProblem("NUMERIC_FORMAT_DECIMAL_REPLACEMENT_REQUIRED",at);
        NumericDisplay.Value number=(NumericDisplay.Value)source;
        if (number.point!='.' || swap!=(number.mask.indexOf(',')>=0) || !swap && number.mask.indexOf('.')<0)
            throw new SqlProblem("NUMERIC_FORMAT_DECIMAL_REPLACEMENT_REQUIRED",at);
        // Swapping ASCII decimal/group separators changes neither capacity
        // nor the set of values already checked for this branch.
        NumericDisplay.Value converted=new NumericDisplay.Value(number.input,number.format,',',
                number.maskInputs,number.bound,number.numbers);
        return new TextValue(Op.NUMERIC_DISPLAY,value==null?null:NumericDisplay.localized(value),null,converted,0,0,domain);
    }

    boolean sameNumericPicture(TextValue other) {
        if (other==null || !(source instanceof NumericDisplay.Value) || !(other.source instanceof NumericDisplay.Value))
            return false;
        NumericDisplay.Value a=(NumericDisplay.Value)source,b=(NumericDisplay.Value)other.source;
        return a.bound==b.bound && a.maskInputs.equals(b.maskInputs) && TypedValue.sameResult(a.input,b.input) && a.mask.equals(b.mask);
    }
    private void requireCapacity(int at) throws SqlProblem {
        if (domain==null || domain.length==null || domain.length<=0)
            throw new SqlProblem("TEXT_RETURN_WIDTH_CONTRACT_REQUIRED",at);
    }

    // Space trimming and full prefix slices retain numeric date fields.
    // Partial slices require a separate proof of the surviving fields.
    private TextValue displayOrigin(int at,List<TextValue> path) throws SqlProblem {
        TextValue current=unwrappedText();
        while (current.op==Op.TRIM || current.op==Op.SUBSTRING) {
            if (current.op==Op.TRIM) {
                if (((TextTrim.Spec)current.source).character!=' ') break;
            } else {
                current.input.requireCapacity(at);
            }
            path.add(current);
            current=current.input.unwrappedText();
        }
        return current;
    }

    NumericRange parsedNumericRange(SqlType result,DialectProfile profile,int at) throws SqlProblem {
        List<TextValue> path=new ArrayList<>();
        TextValue display=displayOrigin(at,path);
        boolean trimmed=false,trailingTrim=false,sliced=false;
        for (TextValue step:path) {
            if (step.op==Op.SUBSTRING && (step.start!=1 || step.count<step.input.domain.length)) sliced=true;
            if (step.op==Op.TRIM) {
                TextTrim.Side side=((TextTrim.Spec)step.source).side;
                trimmed|=side!=TextTrim.Side.TRAILING;
                trailingTrim|=side!=TextTrim.Side.LEADING;
            }
        }
        // A complete numeric round trip keeps its signed domain. For a slice
        // or a composed display, prove the alphabet independently of width.
        if (display.op==Op.NUMERIC_DISPLAY && !sliced)
            return ((NumericDisplay.Value)display.source).parsedRange(trimmed,trailingTrim,result,profile,at);
        NumericRange bounds;
        String invalid=sliced?"NUMERIC_TEXT_SLICE_REQUIRED":"NUMERIC_TEXT_VALUE_REQUIRED";
        if (display.op==Op.TIMESTAMP_DISPLAY) {
            bounds=TemporalFormat.numericSlice(displaySlice((FormattedTimestamp)display.source,path,at));
            if (bounds==null) throw new SqlProblem(invalid,at);
        } else {
            NumericRange widths=display.displayDigits(path,at);
            if (widths==null || widths.min.signum()<=0 || widths.max.compareTo(java.math.BigDecimal.valueOf(38))>0)
                throw new SqlProblem(invalid,at);
            int digits=widths.max.intValueExact();
            bounds=new NumericRange(java.math.BigDecimal.ZERO,
                    java.math.BigDecimal.TEN.pow(digits).subtract(java.math.BigDecimal.ONE),0);
        }
        if (!bounds.fits(result)) throw new SqlProblem("NUMERIC_TEXT_ROUNDING_OR_RANGE_REQUIRED",at);
        return bounds;
    }

    private static int[] displaySlice(FormattedTimestamp timestamp,List<TextValue> path,int at) throws SqlProblem {
        int[] result=displaySlice(timestamp.format.displayPositions(at),path);
        if (result==null) throw new SqlProblem("DATE_PARSE_SLICE_REQUIRED",at);
        return result;
    }

    private static int[] displaySlice(int[] positions,List<TextValue> path) {
        int first=0,end=positions.length;
        for (int i=path.size()-1;i>=0;i--) {
            TextValue step=path.get(i);
            if (step.op==Op.SUBSTRING) {
                if (step.start<1 || step.count<0 || step.start>end-first) return null;
                first+=step.start-1;
                end=first+Math.min(step.count,end-first);
            } else {
                TextTrim.Side side=((TextTrim.Spec)step.source).side;
                if (side!=TextTrim.Side.TRAILING) while (first<end && positions[first]==' ') first++;
                if (side!=TextTrim.Side.LEADING) while (first<end && positions[end-1]==' ') end--;
            }
        }
        return first==0 && end==positions.length?positions:Arrays.copyOfRange(positions,first,end);
    }

    NumericRange digitWidths(int at) throws SqlProblem {
        java.util.Optional<NumericRange> cached=digits;
        if (cached==null) {
            List<TextValue> path=new ArrayList<>();
            TextValue display=displayOrigin(at,path);
            cached=java.util.Optional.ofNullable(display.displayDigits(path,at));
            digits=cached;
        }
        return cached.orElse(null);
    }

    private NumericRange displayDigits(List<TextValue> path,int at) throws SqlProblem {
        if (op==Op.TIMESTAMP_DISPLAY) {
            int[] units=displaySlice((FormattedTimestamp)source,path,at);
            for (int unit:units) if (unit>=0 && (unit<'0' || unit>'9')) return null;
            return units.length==0?null:lengths(units.length,units.length);
        }
        int step=path.size()-1;
        NumericRange widths;
        if (op==Op.NUMERIC_DISPLAY) {
            boolean leadingTrim=false;
            while (step>=0 && path.get(step).op==Op.TRIM) {
                if (((TextTrim.Spec)path.get(step--).source).side!=TextTrim.Side.TRAILING) leadingTrim=true;
            }
            NumericDisplay.Value display=(NumericDisplay.Value)source;
            widths=display.digitWidths(leadingTrim);
            if (widths==null && !path.isEmpty()) {
                // Trimming alone can remove the two positive PR blanks or
                // the trailing MI blank. Test every sign layout, even when
                // no substring follows the trim.
                NumericRange.Outcomes lengths=new NumericRange.Outcomes();
                List<int[]> layouts=display.format.digitLayouts(display.numbers);
                if (layouts.isEmpty()) return null;
                for (int[] layout:layouts) {
                    int[] retained=displaySlice(layout,path);
                    if (retained==null || retained.length==0) return null;
                    for (int position:retained) if (position!='0') return null;
                    lengths.add(NumericRange.point(java.math.BigDecimal.valueOf(retained.length)));
                }
                return lengths.domain(SqlType.decimal("DECIMAL",10,0));
            }
        } else if (op==Op.ALTERNATIVES || op==Op.LPAD || op==Op.RPAD || op==Op.REPEAT || op==Op.CONCATENATE || op==Op.CONCAT_WS) {
            if (!digitComponents(at)) return null;
            widths=boundLength(false);
        } else return null;
        if (widths==null || widths.min.signum()<=0) return null;
        // Once the alphabet is all digits, trimming spaces cannot affect length.
        for (;step>=0;step--) {
            TextValue slice=path.get(step);
            if (slice.op!=Op.SUBSTRING) continue;
            if (slice.start<1 || slice.count<1) return null;
            widths=TextBounds.slice(widths,slice.start-1,slice.count);
            if (widths.min.signum()==0) return null;
        }
        return widths;
    }

    // A separator or fill string contributes to the alphabet even if it is
    // omitted on some branches. Never infer digits just from the result width.
    private boolean digitComponents(int at) throws SqlProblem {
        Deque<TextValue> work=new ArrayDeque<>();
        work.push(this);
        int remaining=512;
        while (!work.isEmpty()) {
            if (--remaining<0) return false;
            TextValue part=work.pop();
            if (part.nullability()==Nullability.NULL_ONLY) continue;
            if (part.value!=null) {
                for (int i=0;i<part.value.length();i++) {
                    char c=part.value.charAt(i);
                    if (c<'0' || c>'9') return false;
                }
                continue;
            }
            switch (part.op) {
                case LPAD: case RPAD:
                    work.push(part.input);
                    work.push((TextValue)part.source);
                    break;
                case CAST: case BINARY_COLLATION:
                    TextValue original=part.unwrappedText();
                    if (original==part) return false;
                    work.push(original);
                    break;
                case ALTERNATIVES: case REPEAT: case CONCATENATE: case CONCAT_WS:
                    List<?> pieces=(List<?>)part.source;
                    if (pieces.size()+work.size()>remaining) return false;
                    for (Object piece:pieces) work.push((TextValue)piece);
                    break;
                case TRIM: case SUBSTRING:
                    List<TextValue> steps=new ArrayList<>();
                    TextValue origin=part.displayOrigin(at,steps);
                    if (origin.op==Op.TIMESTAMP_DISPLAY || origin.op==Op.NUMERIC_DISPLAY) {
                        if (origin.displayDigits(steps,at)==null) return false;
                    } else {
                        if (origin==part) return false;
                        work.push(origin);
                    }
                    break;
                case TIMESTAMP_DISPLAY: case NUMERIC_DISPLAY:
                    if (part.digitWidths(at)==null) return false;
                    break;
                default: return false;
            }
        }
        return true;
    }

    MetadataInput.CivilRange parsedDateRange(TemporalFormat parser,int at) throws SqlProblem {
        List<TextValue> path=new ArrayList<>();
        TextValue display=displayOrigin(at,path);
        if (display.op!=Op.TIMESTAMP_DISPLAY || nullability()==Nullability.UNKNOWN)
            throw new SqlProblem("DATE_PARSE_INPUT_REQUIRED",at);
        FormattedTimestamp timestamp=(FormattedTimestamp)display.source;
        if (path.isEmpty()) {
            if (!parser.equals(timestamp.format)) throw new SqlProblem("DATE_PARSE_FORMAT_REQUIRED",at);
        } else {
            int[] positions=displaySlice(timestamp,path,at);
            int[] expected=parser.displayPositions(at);
            if (positions.length!=expected.length) throw new SqlProblem("DATE_PARSE_SLICE_REQUIRED",at);
            for (int i=0;i<expected.length;i++)
                if (expected[i]!=positions[i]) throw new SqlProblem("DATE_PARSE_FORMAT_REQUIRED",at);
        }
        MetadataInput.CivilRange days=timestamp.input==null?null:timestamp.input.civilRange();
        if (days==null || days.min.getYear()<1583 || days.max.getYear()>9998)
            throw new SqlProblem("DATE_PARSE_INPUT_REQUIRED",at);
        return days;
    }

    TextValue trim(TextTrim.Spec spec,int at) throws SqlProblem {
        if (variable()) {
            requireCapacity(at);
            if (spec.character!=' ') throw new SqlProblem("TEXT_TRIM_COLLATION_REQUIRED",at);
            SqlType result=domain;
            if (op==Op.NUMERIC_DISPLAY) {
                int width=((NumericDisplay.Value)source).widths(spec.side).max.intValueExact();
                if (width!=domain.length) result=SqlType.character(width,false,domain.textWidth);
            }
            if (op==Op.TIMESTAMP_DISPLAY) {
                int width=((FormattedTimestamp)source).size.units(domain.textWidth==DialectProfile.TextWidth.UTF8_BYTES,spec.side);
                if (width>0 && width!=domain.length) result=SqlType.character(width,false,domain.textWidth);
            }
            return new TextValue(Op.TRIM,null,this,spec,0,0,result);
        }
        if (value==null) return new TextValue(Op.TRIM,null,this,spec,0,0,null);
        if (spec.character!=' ' && op!=Op.BINARY_COLLATION && value.codePoints().anyMatch(cp->cp>126))
            throw new SqlProblem("TEXT_TRIM_COLLATION_REQUIRED",at);
        if (Character.isLetter(spec.character) && op!=Op.BINARY_COLLATION) {
            char alternate=Character.isLowerCase(spec.character)?Character.toUpperCase(spec.character):Character.toLowerCase(spec.character);
            if (value.indexOf(alternate)>=0) throw new SqlProblem("TEXT_TRIM_COLLATION_REQUIRED",at);
        }
        int first=0,last=value.length();
        if (spec.side!=TextTrim.Side.TRAILING) while (first<last && value.charAt(first)==spec.character) first++;
        if (spec.side!=TextTrim.Side.LEADING) while (first<last && value.charAt(last-1)==spec.character) last--;
        return new TextValue(Op.TRIM,value.substring(first,last),this,spec,0,0,null);
    }
    static int units(String value,boolean bytes) {
        if (value==null) return 0;
        return bytes?value.getBytes(StandardCharsets.UTF_8).length:value.codePointCount(0,value.length());
    }

    TextValue slice(int start,int count,int at) throws SqlProblem {
        int size=units(value,false);
        if (start<1 || count<1)
            throw new SqlProblem("TEXT_SUBSTRING_INDEX_CONTRACT_REQUIRED",at);
        if (variable()) {
            requireCapacity(at);
            long factor=domain.textWidth==DialectProfile.TextWidth.UTF8_BYTES && !asciiOnly()?4L:1L;
            // Each skipped character consumes at least one byte even for a byte capacity.
            int limit=(int)Math.min(Math.max(1L,domain.length-(long)start+1),count*factor);
            return new TextValue(Op.SUBSTRING,null,this,null,start,count,SqlType.character(limit,false,domain.textWidth));
        }
        if (value==null) return new TextValue(Op.SUBSTRING,null,this,null,start,count,null);
        if (start>size) return new TextValue(Op.SUBSTRING,"",this,null,start,count,null);
        int first=value.offsetByCodePoints(0,start-1);
        int end=value.offsetByCodePoints(first,Math.min(size-start+1,count));
        return new TextValue(Op.SUBSTRING,value.substring(first,end),this,null,start,count,null);
    }
    TextValue pad(Op side,int width,TextValue fill,int at,Dialect from,Dialect to) throws SqlProblem {
        if (width<1 || width>MAX_UNITS || fill.value!=null && fill.value.isEmpty() ||
                value!=null && value.isEmpty()) throw new SqlProblem("TEXT_PADDING_DOMAIN_REQUIRED",at);
        if ((variable() || fill.variable()) && nullability()!=Nullability.NULL_ONLY &&
                fill.nullability()!=Nullability.NULL_ONLY) {
            if (!excludesEmptyText() || !fill.excludesEmptyText() ||
                    variable() && (domain==null || domain.textWidth!=DialectProfile.TextWidth.UTF8_CODE_POINTS) ||
                    fill.variable() && (fill.domain==null || fill.domain.textWidth!=DialectProfile.TextWidth.UTF8_CODE_POINTS) ||
                    !characterPadding(from) || !characterPadding(to))
                throw new SqlProblem("TEXT_PADDING_DOMAIN_REQUIRED",at);
            Nullability state=nullability()==Nullability.UNKNOWN || fill.nullability()==Nullability.UNKNOWN?Nullability.UNKNOWN:
                    nullability()==Nullability.NOT_NULL && fill.nullability()==Nullability.NOT_NULL?Nullability.NOT_NULL:Nullability.NULLABLE;
            return new TextValue(side,null,this,fill,0,width,SqlType.character(width,false,DialectProfile.TextWidth.UTF8_CODE_POINTS),
                    state,true);
        }
        String rendered=null;
        if (value!=null && fill.value!=null) {
            if ((!asciiOnly() || !fill.asciiOnly()) && (!characterPadding(from) || !characterPadding(to)))
                throw new SqlProblem("TEXT_FUNCTION_CHARACTER_UNIT_REQUIRED",at);
            int missing=width-units(value,false);
            if (missing<=0) rendered=value.substring(0,value.offsetByCodePoints(0,width));
            else {
                String padding=paddingPrefix(fill.value,missing);
                rendered=side==Op.LPAD?padding+value:value+padding;
            }
        }
        return new TextValue(side,rendered,this,fill,0,width,null);
    }

    private static String paddingPrefix(String fill,int missing) {
        int period=units(fill,false);
        StringBuilder result=new StringBuilder(missing);
        for (int i=0;i<missing/period;i++) result.append(fill);
        return result.append(fill,0,fill.offsetByCodePoints(0,missing%period)).toString();
    }

    static boolean characterPadding(Dialect db) {
        return db==Dialect.POSTGRESQL || db==Dialect.MYSQL || db==Dialect.MARIADB;
    }

    // Capacity evidence is scoped to the producing expression. In particular,
    // a derived column or a later operator can carry its input's SqlType but
    // must not inherit permission to cross a declaration's width unit.
    private boolean closedScalarCast() {
        return op==Op.CAST && input!=null && input.closedSingleByteScalar();
    }

    private boolean singleByteOutput() {
        if (domain==null || !domain.singleByteResult || !domain.verifiedVarchar()) return false;
        if (op!=Op.ALTERNATIVES) return closedScalarCast();
        for (TextValue alternative:(Alternatives)source) if (!alternative.closedScalarCast()) return false;
        return true;
    }

    boolean sameOutputDomain(TextValue other) {
        if (domain==null || other.domain==null) return domain==other.domain;
        if (op==other.op && (op==Op.COLUMN || op==Op.BINARY_COLLATION)) {
            Scalar a=op==Op.COLUMN && source instanceof Scalar?(Scalar)source:binaryOrderColumn();
            Scalar b=op==Op.COLUMN && other.source instanceof Scalar?(Scalar)other.source:other.binaryOrderColumn();
            if (a!=null && b!=null && a.sameKeyWidth(b) && domain==a.type() && other.domain==b.type()) return true;
        }
        return domain.sameCharacterDomain(other.domain) || singleByteOutput() && other.singleByteOutput() &&
                domain.length.equals(other.domain.length) && domain.nativeName.equals(other.domain.nativeName);
    }

    boolean closedSingleByteScalar() {
        // Only finite, fully parsed JSON outcomes qualify. Preserve the
        // distinction between SQL NULL and missing in the underlying path.
        return op==Op.JSON_SCALAR && (value==null || !value.isEmpty() && !value.endsWith(" ") && ascii(true));
    }

    TextValue cast(int length,boolean fixed,DialectProfile.TextWidth width,int at) throws SqlProblem {
        return cast(length,fixed,width,at,false);
    }

    TextValue cast(int length,boolean fixed,DialectProfile.TextWidth width,int at,boolean singleByte) throws SqlProblem {
        if (variable()) {
            if (domain==null || domain.length==null || domain.textWidth!=width || fixed)
                throw new SqlProblem("TEXT_RETURN_WIDTH_CONTRACT_REQUIRED",at);
            if (domain.length>length) {
                NumericRange capacity=boundLength(width==DialectProfile.TextWidth.UTF8_BYTES);
                if (capacity==null || capacity.max.compareTo(java.math.BigDecimal.valueOf(length))>0)
                    throw new SqlProblem("TEXT_RETURN_WIDTH_CONTRACT_REQUIRED",at);
            }
        }
        int used=units(value,width==DialectProfile.TextWidth.UTF8_BYTES);
        // A width-preserving input proof survives removal of edge
        // spaces. A short result by itself says nothing about the
        // declaration's unit, even if its current payload is ASCII.
        boolean staticAscii=(op==Op.LITERAL || op==Op.NUMERIC_DISPLAY) && value!=null && asciiOnly();
        boolean boundedTrim=op==Op.TRIM && input!=null && input.value!=null &&
                input.value.length()==length && input.asciiOnly() && value!=null && asciiOnly();
        if (length<1 || length>MAX_UNITS || used>length ||
                !fixed && width==DialectProfile.TextWidth.UNCONFIRMED && used!=0 && length!=used && !boundedTrim && !staticAscii)
            throw new SqlProblem(fixed?"TEXT_FIXED_WIDTH_TRUNCATION_REQUIRED":"TEXT_RETURN_WIDTH_CONTRACT_REQUIRED",at);
        String padded=value;
        if (fixed && padded!=null && used<length) {
            StringBuilder adjusted=new StringBuilder(value);
            for (int unit=used;unit<length;unit++) adjusted.append(' ');
            padded=adjusted.toString();
        }
        SqlType result=singleByte && !fixed && closedSingleByteScalar()?SqlType.singleByteVarchar(length,width):
                SqlType.character(length,fixed,width);
        return new TextValue(Op.CAST,padded,this,null,0,0,result);
    }

    TextValue withBinaryCollation() { return new TextValue(Op.BINARY_COLLATION,value,this,null,0,0,domain); }

    TextValue changeCase(Op operation,int at) throws SqlProblem {
        if (variable()) throw new SqlProblem("TEXT_CASE_COLLATION_REQUIRED",at);
        if (value==null) return new TextValue(operation,null,this,null,0,0,null);
        boolean upper=operation==Op.UPPER;
        if (op!=Op.BINARY_COLLATION && value.indexOf(upper?'i':'I')>=0)
            throw new SqlProblem("TEXT_CASE_COLLATION_REQUIRED",at);
        String converted=upper?value.toUpperCase(Locale.ROOT):value.toLowerCase(Locale.ROOT);
        return new TextValue(operation,converted,this,null,0,0,null);
    }

    static TextValue boundedJoin(Op op,List<TextValue> operands,int count,SqlType domain,Nullability nulls,boolean nonempty) {
        return new TextValue(op,null,null,Collections.unmodifiableList(new ArrayList<>(operands)),0,count,domain,nulls,nonempty);
    }

    static TextValue concatenate(Op op,List<TextValue> operands,int count,String value) {
        // A dialect-free construction has no proof of strict vs NULL-skipping
        // concatenation when a concrete result is absent and an operand varies.
        Nullability state=null;
        if (value==null) for (TextValue operand:operands) if (operand.variable()) {
            state=Nullability.UNKNOWN;
            break;
        }
        return new TextValue(op,value,null,Collections.unmodifiableList(new ArrayList<>(operands)),0,count,null,state,false);
    }
    @Override public SqlType type() { return domain; }
    @Override public String knownText() { return value; }
    @Override public String operationEvidence() {
        if (op==Op.TRIM) return "TRIM_"+((TextTrim.Spec)source).side+"("+SqlType.evidence(input.type())+")";
        if (op!=Op.JSON_SCALAR) return op.name();
        JsonPath path=(JsonPath)source;
        return "JSON_SCALAR("+(path.bound()?"BOUND_DOCUMENT":"LITERAL_DOCUMENT")+
                (start>0?",BOUND_PATH":"")+","+path.state+")";
    }
    @Override public String domainEvidence() {
        return op==Op.JSON_SCALAR?"CHARACTER "+nullability():TypedValue.super.domainEvidence();
    }
    boolean appendLocalInputs(Deque<Object> pending) {
        if (input!=null) pending.push(input);
        switch (op) {
            case LITERAL: case JSON_SCALAR: return true;
            case BIND: return domain!=null && source instanceof Scalar;
            case TRIM: case SUBSTRING: case CAST: case BINARY_COLLATION: case LOWER: case UPPER:
                return input!=null;
            case NUMERIC_DISPLAY:
                if (!(source instanceof NumericDisplay.Value)) return false;
                NumericDisplay.Value number=(NumericDisplay.Value)source;
                if (number.input==null || number.maskInputs==null) return false;
                pending.push(number.input);
                pending.addAll(number.maskInputs);
                return true;
            case TIMESTAMP_DISPLAY: case COLUMN: case DERIVED: case LPAD: case RPAD:
                if (!(source instanceof TypedValue)) return false;
                pending.push(source);
                return true;
            case ALTERNATIVES: case REPLACE: case REPEAT: case CONCATENATE: case CONCAT_WS:
                if (!(source instanceof List<?>) || ((List<?>)source).isEmpty()) return false;
                for (Object child:(List<?>)source) {
                    if (!(child instanceof TypedValue)) return false;
                    pending.push(child);
                }
                return true;
            default: return false;
        }
    }

    // Evaluate nested joins bottom-up. A downstream check can ask for a
    // different property without expanding the same operand subtree again.
    private enum Property { REPEATABLE, ASCII, PRINTABLE, UNPADDED, CHARACTERS, BYTES, TRIM }
    private transient volatile int knownFlags;

    private boolean known(Property property) {
        switch (property) {
            case CHARACTERS: return characters!=null;
            case BYTES: return encodedBytes!=null;
            case TRIM: return trimBounds!=null;
            default: return (knownFlags & (1<<property.ordinal()))!=0;
        }
    }

    private void evaluate(Property property) {
        if (known(property)) return;
        Deque<TextValue> nodes=new ArrayDeque<>();
        nodes.push(this);
        while (!nodes.isEmpty()) {
            TextValue current=nodes.peek();
            if (current.known(property)) {
                nodes.pop();
                continue;
            }
            if ((nodes.size()&63)==0) SqlEngine.checkAnalysisCancellation();
            if (current.source instanceof List<?>) {
                for (Object child:(List<?>)current.source) {
                    if (child instanceof TextValue && ((TextValue)child).source instanceof List<?> &&
                            !((TextValue)child).known(property)) nodes.push((TextValue)child);
                }
                if (nodes.peek()!=current) continue;
            }
            nodes.pop();
            current.measure(property);
        }
    }

    private void measure(Property property) {
        boolean result;
        switch (property) {
            case CHARACTERS: characters=java.util.Optional.ofNullable(computeLength(false)); return;
            case BYTES: encodedBytes=java.util.Optional.ofNullable(computeLength(true)); return;
            case TRIM:
                TrimBounds measured=measureTrim();
                if (measured!=null && (measured.whole==null || !measured.whole.complete() ||
                        !TextBounds.completeTrim(measured.trimmed))) measured=null;
                trimBounds=java.util.Optional.ofNullable(measured);
                return;
            case REPEATABLE: result=repeatable(); break;
            case UNPADDED: result=unpadded(); break;
            default: result=characterSet(property==Property.PRINTABLE);
        }
        int bit=1<<property.ordinal();
        synchronized (this) { knownFlags|=bit | (result?bit<<8:0); }
    }

    private boolean fact(Property property) {
        evaluate(property);
        return (knownFlags & (256<<property.ordinal()))!=0;
    }

    @Override public boolean safeToRepeat() {
        return source instanceof List<?>?fact(Property.REPEATABLE):repeatable();
    }

    private boolean repeatable() {
        if (op==Op.JSON_SCALAR) return start==0 && !((JsonPath)source).bound();
        if (op==Op.DERIVED) return ((TypedValue)source).safeToRepeat();
        // A checked explicit cast fixes both the marker type and its capacity.
        // Stable evaluation does not authorize duplicating a physical marker.
        if (op==Op.CAST && input!=null && input.op==Op.BIND && domain!=null && domain.verifiedVarchar())
            return input.bindingOrdinal()>0 && input.nullability()!=Nullability.UNKNOWN;
        if (op==Op.BIND || input!=null && !input.safeToRepeat()) return false;
        if (op==Op.TIMESTAMP_DISPLAY) return ((FormattedTimestamp)source).safeToRepeat();
        if (op==Op.NUMERIC_DISPLAY) {
            NumericDisplay.Value display=(NumericDisplay.Value)source;
            return display.maskInputs.isEmpty() && !display.bound && display.input.safeToRepeat();
        }
        if (source instanceof TypedValue && !((TypedValue)source).safeToRepeat()) return false;
        if (source instanceof List<?>) for (Object child:(List<?>)source)
            if (child instanceof TypedValue && !((TypedValue)child).safeToRepeat()) return false;
        return true;
    }
    @Override public Nullability nullability() {
        if (op==Op.NUMERIC_DISPLAY) return ((NumericDisplay.Value)source).input.nullability();
        if (op==Op.TIMESTAMP_DISPLAY) return ((FormattedTimestamp)source).nullability();
        if (joinNulls!=null) return joinNulls;
        if (op==Op.COLUMN || op==Op.DERIVED) return ((TypedValue)source).nullability();
        if (input!=null && (op==Op.SUBSTRING || op==Op.TRIM || op==Op.CAST || op==Op.BINARY_COLLATION))
            return input.nullability();
        return value==null?Nullability.NULL_ONLY:Nullability.NOT_NULL;
    }
    boolean asciiOnly() { return ascii(false); }

    /** Character repertoire, length and the final character are independent facts. */
    private boolean ascii(boolean printable) {
        return value==null && source instanceof List<?>?fact(printable?Property.PRINTABLE:Property.ASCII):characterSet(printable);
    }

    private boolean characterSet(boolean printable) {
        if (value!=null) return value.chars().allMatch(c->printable?c>=32 && c<=126:c<128);
        if (op==Op.BIND) return printable?((Scalar)source).printableBinding():((Scalar)source).asciiBinding();
        if (op==Op.COLUMN || op==Op.DERIVED) {
            TypedValue origin=(TypedValue)source;
            return origin.printableKey() || !printable && TextBounds.singleByte(origin);
        }
        switch (op) {
            case TIMESTAMP_DISPLAY:
                TemporalFormat.DisplaySize size=((FormattedTimestamp)source).size;
                return size!=null && (printable?size.printable:size.bytes==size.characters);
            case NUMERIC_DISPLAY: return true;
            case TRIM: case SUBSTRING: case BINARY_COLLATION: case CAST:
                return input.ascii(printable);
            case LPAD: case RPAD:
                return input.ascii(printable) && ((TextValue)source).ascii(printable);
            case ALTERNATIVES: case CONCATENATE: case CONCAT_WS: case REPEAT: case REPLACE:
                if (!(source instanceof List<?>) || ((List<?>)source).isEmpty()) return false;
                for (Object item:(List<?>)source) {
                    if (!(item instanceof TextValue)) return false;
                    TextValue part=(TextValue)item;
                    if (part.nullability()!=Nullability.NULL_ONLY && !part.ascii(printable)) return false;
                }
                return true;
            default: return false;
        }
    }

    @Override public boolean printableKey() {
        return excludesEmptyText() && ascii(true) && excludesTrailingSpace();
    }

    private boolean untruncated(int capacity) {
        if (value!=null) return units(value,false)<=capacity;
        if (domain!=null && domain.length!=null && domain.length<=capacity) return true;
        NumericRange length=boundLength(false);
        return length!=null && length.max.longValueExact()<=capacity;
    }

    // RPAD may end inside a repetition, exposing an internal space in an
    // otherwise unpadded fill. Only whole cycles inherit its suffix proof.
    private boolean rightPadUnpadded() {
        if (!input.untruncated(count) || !input.excludesTrailingSpace()) return false;
        NumericRange size=input.boundLength(false);
        if (size!=null && size.min.longValueExact()==count) return true;
        TextValue fill=(TextValue)source;
        if (fill.value!=null && fill.value.indexOf(' ')<0) return true;
        if (!fill.excludesTrailingSpace()) return false;
        NumericRange period=fill.boundLength(false);
        if (period==null || period.min.compareTo(period.max)!=0 || period.min.signum()<=0) return false;
        long step=period.min.longValueExact();
        return step==1 || size!=null && size.min.compareTo(size.max)==0 && (count-size.min.longValueExact())%step==0;
    }

    Scalar binaryOrderColumn() {
        // Expanding finite column values must not detach a comparison
        // from its originating column. No computed branches are aliases.
        if (op==Op.ALTERNATIVES && source instanceof Alternatives) {
            Scalar common=null;
            for (TextValue branch:(Alternatives)source) {
                if (branch.op!=Op.BINARY_COLLATION) return null;
                Scalar key=branch.binaryOrderColumn();
                if (key==null || common!=null && !common.same(key)) return null;
                common=key;
            }
            return common;
        }
        if (op!=Op.BINARY_COLLATION || input==null) return null;
        Scalar common=null;
        if (input.op==Op.ALTERNATIVES && input.source instanceof Alternatives) {
            for (TextValue branch:(Alternatives)input.source) {
                if (branch.op!=Op.COLUMN || !(branch.source instanceof Scalar)) return null;
                Scalar key=(Scalar)branch.source;
                if (common!=null && !common.same(key)) return null;
                common=key;
            }
        } else if (input.op==Op.COLUMN && input.source instanceof Scalar) common=(Scalar)input.source;
        return common!=null && common.printableKey()?common:null;
    }

    @Override public boolean portableBinaryOrder() {
        if (domain==null || !domain.verifiedVarchar()) return false;
        if (op==Op.COLUMN) return ((Scalar)source).portableBinaryOrder();
        if (op==Op.ALTERNATIVES) {
            for (Object branch:(List<?>)source)
                if (!(branch instanceof TextValue) || !((TextValue)branch).portableBinaryOrder()) return false;
            return true;
        }
        return op==Op.BINARY_COLLATION && (nullability()==Nullability.NULL_ONLY || printableKey());
    }

    boolean excludesTrailingSpace() {
        return value==null && source instanceof List<?>?fact(Property.UNPADDED):unpadded();
    }

    private boolean unpadded() {
        if (value!=null) return !value.endsWith(" ");
        if (op==Op.BIND) return ((Scalar)source).unpaddedBinding();
        if (op==Op.COLUMN || op==Op.DERIVED) return ((TypedValue)source).printableKey();
        switch (op) {
            case TRIM:
                TextTrim.Spec spec=(TextTrim.Spec)source;
                return spec.character==' ' && spec.side!=TextTrim.Side.LEADING || input.excludesTrailingSpace();
            case BINARY_COLLATION: return input.excludesTrailingSpace();
            case CAST: return domain!=null && !domain.fixedWidth && input.excludesTrailingSpace();
            case SUBSTRING:
                return input.untruncated((int)Math.min(Integer.MAX_VALUE,(long)start-1+count)) &&
                        input.excludesTrailingSpace();
            case LPAD: return input.untruncated(count) && input.excludesTrailingSpace();
            case RPAD: return rightPadUnpadded();
            case REPLACE:
                List<?> operands=(List<?>)source;
                return ((TextValue)operands.get(0)).excludesTrailingSpace() &&
                        ((TextValue)operands.get(2)).excludesTrailingSpace();
            case REPEAT: case CONCATENATE: case CONCAT_WS:
                List<?> parts=(List<?>)source;
                for (int i=parts.size()-1;i>=(op==Op.CONCAT_WS?1:0);i--) {
                    TextValue part=(TextValue)parts.get(i);
                    if (part.nullability()==Nullability.NULL_ONLY) continue;
                    if (!part.excludesTrailingSpace()) return false;
                    boolean terminates=part.excludesEmptyText();
                    if (!terminates && op==Op.CONCAT_WS) {
                        // A present empty final slot exposes the separator. A NULL
                        // slot is omitted, so also inspect the preceding operand.
                        TextValue delimiter=(TextValue)parts.get(0);
                        if (!delimiter.excludesTrailingSpace()) return false;
                        terminates=delimiter.excludesEmptyText();
                    }
                    if (terminates && part.nullability()==Nullability.NOT_NULL) return true;
                }
                return true;
            case TIMESTAMP_DISPLAY: return ((FormattedTimestamp)source).size.trailing==0;
            case NUMERIC_DISPLAY: return !((NumericDisplay.Value)source).trailingSign();
            case ALTERNATIVES:
                for (Object item:(List<?>)source) {
                    TextValue branch=(TextValue)item;
                    if (branch.nullability()!=Nullability.NULL_ONLY && !branch.excludesTrailingSpace()) return false;
                }
                return true;
            default: return false;
        }
    }

    private boolean characterBound() {
        return domain!=null && (domain.textWidth==DialectProfile.TextWidth.UTF8_CODE_POINTS || asciiOnly());
    }

    @Override public TextBounds textBounds() {
        TextBounds lengths=TextBounds.of(boundLength(false),boundLength(true));
        if (lengths==null || value!=null) return lengths;
        TextValue origin=this;
        while (origin.op==Op.BINARY_COLLATION || origin.op==Op.CAST && origin.domain!=null && !origin.domain.fixedWidth)
            origin=origin.input;
        if (origin.op==Op.ALTERNATIVES) return lengths.withValues(nonNullTexts(origin));
        if (origin.op==Op.COLUMN || origin.op==Op.DERIVED) {
            TextBounds sourceBounds=((TypedValue)origin.source).textBounds();
            if (sourceBounds!=null && !sourceBounds.alternatives.isEmpty()) return lengths.withValues(sourceBounds.alternatives);
        }
        return lengths;
    }

    NumericRange boundLength(boolean bytes) {
        Property property=bytes?Property.BYTES:Property.CHARACTERS;
        if (!known(property)) {
            if (source instanceof List<?>) evaluate(property);
            else measure(property);
        }
        return (bytes?encodedBytes:characters).orElse(null);
    }

    // Separate "no operand yet" from an included empty string: only the latter
    // consumes a separator. Merge nullable paths at each step, without expanding combinations.
    private transient volatile java.util.Optional<TrimBounds> trimBounds;

    private static final class TrimBounds {
        final TextBounds whole;
        final Map<TextTrim.Side,TextBounds> trimmed;

        TrimBounds(TextBounds whole,Map<TextTrim.Side,TextBounds> trimmed) {
            this.whole=whole;
            this.trimmed=trimmed;
        }

        TrimBounds append(TrimBounds right) {
            return new TrimBounds(whole.plus(right.whole),TextBounds.joinedTrim(whole,trimmed,right.whole,right.trimmed));
        }

        TrimBounds either(TrimBounds right) {
            return new TrimBounds(whole.merge(right.whole),TextBounds.combinedTrim(trimmed,right.trimmed));
        }

        static TrimBounds exact(String value) {
            int chars=units(value,false),bytes=units(value,true);
            Map<TextTrim.Side,TextBounds> widths=new EnumMap<>(TextTrim.Side.class);
            TextBounds.measureTrim(widths,value,chars,bytes);
            return new TrimBounds(TextBounds.of(lengths(chars,chars),lengths(bytes,bytes)),widths);
        }
    }

    private TrimBounds trimBounds() {
        if (trimBounds==null) {
            if (source instanceof List<?>) evaluate(Property.TRIM);
            else measure(Property.TRIM);
        }
        return trimBounds.orElse(null);
    }

    // Any whole number of periods is the same payload, even when the
    // slice starts after the first copy. Never divide a UTF-8 byte count.
    private int retainedCopies(TextValue repeated,boolean preserveEdges) {
        if (repeated.op!=Op.REPEAT) return 0;
        TextValue unit=(TextValue)((List<?>)repeated.source).get(0);
        NumericRange width=unit.boundLength(false);
        if (width==null || width.exact()==null || width.min.signum()<=0 ||
                width.min.compareTo(java.math.BigDecimal.valueOf(Integer.MAX_VALUE))>0) return 0;
        long period=width.min.longValueExact(),skip=start-1L;
        // A rotated whole period has the same octet count, but its
        // leading/trailing spaces may differ. Trim needs original edges.
        if (preserveEdges && skip%period!=0) return 0;
        long retained=Math.min((long)count,period*repeated.count-skip);
        return retained<=0 || retained%period!=0?0:(int)(retained/period);
    }

    private TrimBounds measureTrim() {
        if (value!=null) return TrimBounds.exact(value);
        if (op==Op.BINARY_COLLATION || op==Op.CAST && domain!=null && !domain.fixedWidth)
            return input.trimBounds();
        if (op==Op.SUBSTRING) {
            if (start==1 && input.untruncated(count)) return input.trimBounds();
            TextValue repeated=input.unwrappedText();
            int copies=retainedCopies(repeated,true);
            if (copies==0) return null;
            TrimBounds unit=((TextValue)((List<?>)repeated.source).get(0)).trimBounds();
            if (unit==null || unit.whole==null) return null;
            return new TrimBounds(unit.whole.times(copies),unit.whole.repeatedTrim(unit.trimmed,copies));
        }
        if (op==Op.NUMERIC_DISPLAY) {
            NumericDisplay.Value display=(NumericDisplay.Value)source;
            Map<TextTrim.Side,TextBounds> widths=new EnumMap<>(TextTrim.Side.class);
            for (TextTrim.Side side:TextTrim.Side.values()) {
                NumericRange size=display.widths(side);
                widths.put(side,TextBounds.of(size,size));
            }
            NumericRange whole=display.widths(null);
            return new TrimBounds(TextBounds.of(whole,whole),widths);
        }
        if (op==Op.BIND) {
            Scalar bind=(Scalar)source;
            Map<TextTrim.Side,TextBounds> widths=new EnumMap<>(TextTrim.Side.class);
            for (TextTrim.Side side:TextTrim.Side.values()) {
                NumericRange chars=bind.trimmedLength(side,false),bytes=bind.trimmedLength(side,true);
                if (chars==null || bytes==null) return null;
                widths.put(side,TextBounds.of(chars,bytes));
            }
            return new TrimBounds(textBounds(),widths);
        }
        if (op==Op.TRIM && ((TextTrim.Spec)source).character==' ') {
            TrimBounds before=input.trimBounds();
            if (before==null) return null;
            TextTrim.Side applied=((TextTrim.Spec)source).side;
            Map<TextTrim.Side,TextBounds> widths=new EnumMap<>(TextTrim.Side.class);
            for (TextTrim.Side side:TextTrim.Side.values())
                widths.put(side,before.trimmed.get(side==applied?side:TextTrim.Side.BOTH));
            return new TrimBounds(before.trimmed.get(applied),widths);
        }
        if (op==Op.LPAD || op==Op.RPAD) {
            NumericRange size=input.boundLength(false);
            if (size==null || size.exact()==null || size.max.longValueExact()>count) return null;
            TrimBounds data=input.trimBounds();
            int missing=count-size.max.intValueExact();
            if (data==null || data.whole==null || missing==0) return data;
            TextValue fill=(TextValue)source;
            if (fill.value==null || fill.value.isEmpty()) return null;
            TrimBounds padding=TrimBounds.exact(paddingPrefix(fill.value,missing));
            return op==Op.LPAD?padding.append(data):data.append(padding);
        }
        if (op!=Op.CONCATENATE && op!=Op.CONCAT_WS && op!=Op.REPEAT && op!=Op.ALTERNATIVES) return null;
        List<?> parts=(List<?>)source;
        TrimBounds present=null,separator=null;
        boolean absent=true;
        for (int i=op==Op.CONCAT_WS?1:0;i<parts.size();i++) {
            TextValue part=(TextValue)parts.get(i);
            if (part.nullability()==Nullability.NULL_ONLY) continue;
            TrimBounds next=part.trimBounds();
            if (next==null || next.whole==null) return null;
            if (op==Op.REPEAT) return count<=0?null:new TrimBounds(next.whole.times(count),
                    next.whole.repeatedTrim(next.trimmed,count));
            if (op==Op.ALTERNATIVES) {
                present=present==null?next:present.either(next);
                continue;
            }
            TrimBounds included=next;
            if (present!=null) {
                TrimBounds prefix=present;
                if (op==Op.CONCAT_WS) {
                    if (separator==null) separator=((TextValue)parts.get(0)).trimBounds();
                    if (separator==null || separator.whole==null) return null;
                    prefix=prefix.append(separator);
                }
                included=prefix.append(next);
                if (absent) included=included.either(next);
            }
            boolean optional=part.nullability()!=Nullability.NOT_NULL && joinNulls==Nullability.NOT_NULL;
            if (optional && present!=null) included=included.either(present);
            if (!optional) absent=false;
            present=included;
        }
        if (op==Op.ALTERNATIVES || !absent) return present;
        TrimBounds empty=TrimBounds.exact("");
        return present==null?empty:present.either(empty);
    }

    private NumericRange trimmedBinding(boolean bytes) {
        TrimBounds measured=trimBounds();
        return measured==null?null:measured.whole.length(bytes);
    }

    // Varying casts were checked for truncation at construction. They do
    // not move display positions. The original nodes remain in the contract.
    private TextValue unwrappedText() {
        TextValue value=this;
        while (value.op==Op.BINARY_COLLATION || value.op==Op.CAST && value.domain!=null && !value.domain.fixedWidth)
            value=value.input;
        return value;
    }

    private NumericRange computeLength(boolean bytes) {
        TextValue value=unwrappedText();
        if (value.value!=null) {
            int size=units(value.value,bytes);
            return lengths(size,size);
        }
        if (value.nullability()==Nullability.NULL_ONLY) return null;
        if (value.op==Op.BIND) return ((Scalar)value.source).boundLength(bytes);
        if ((value.op==Op.COLUMN || value.op==Op.DERIVED) && value.domain!=null && value.domain.verifiedVarchar()) {
            TextBounds measured=((TypedValue)value.source).textBounds();
            if (measured!=null && measured.length(bytes)!=null) return measured.length(bytes);
            return lengths(value.excludesEmptyText()?1:0,value.domain.characterLimit(bytes,value.asciiOnly()));
        }
        if (value.op==Op.TIMESTAMP_DISPLAY || value.op==Op.TRIM && value.input.op==Op.TIMESTAMP_DISPLAY) {
            int size=value.timestampUnits(bytes);
            return lengths(size,size);
        }
        if (value.op==Op.NUMERIC_DISPLAY || value.op==Op.TRIM && value.input.op==Op.NUMERIC_DISPLAY)
            return value.op==Op.NUMERIC_DISPLAY?((NumericDisplay.Value)value.source).widths(null):
                    ((NumericDisplay.Value)value.input.source).widths(((TextTrim.Spec)value.source).side);
        if (value.op==Op.LPAD || value.op==Op.RPAD) {
            if (!bytes || value.asciiOnly()) return lengths(value.count,value.count);
            NumericRange chars=value.input.boundLength(false),octets=value.input.boundLength(true);
            if (chars==null || octets==null || chars.max.longValueExact()>value.count)
                return lengths(value.count,4L*value.count);
            long low=value.count-chars.max.longValueExact(),high=value.count-chars.min.longValueExact();
            TextValue fill=(TextValue)value.source;
            if (low==high && low>0 && fill.value!=null && !fill.value.isEmpty()) {
                int period=units(fill.value,false);
                int end=fill.value.offsetByCodePoints(0,(int)(low%period));
                long added=low/period*units(fill.value,true)+units(fill.value.substring(0,end),true);
                return lengths(octets.min.longValueExact()+added,octets.max.longValueExact()+added);
            }
            return lengths(Math.max(value.count,octets.min.longValueExact()+low),
                    Math.min(4L*value.count,octets.max.longValueExact()+high*(fill.asciiOnly()?1:4)));
        }
        if (value.op==Op.REPLACE) return value.replacementLength(bytes);
        if (value.op==Op.TRIM) {
            NumericRange measured=value.trimmedBinding(bytes);
            if (measured!=null) return measured;
            NumericRange original=value.input.boundLength(bytes);
            if (original==null) return null;
            TextTrim.Spec spec=(TextTrim.Spec)value.source;
            if (spec.side==TextTrim.Side.TRAILING && spec.character==' ' && value.input.excludesTrailingSpace())
                return original;
            return lengths(value.excludesEmptyText()?1:0,original.max.longValueExact());
        }
        if (value.op==Op.ALTERNATIVES) {
            NumericRange combined=null;
            for (Object item:(List<?>)value.source) {
                TextValue part=(TextValue)item;
                if (part.nullability()==Nullability.NULL_ONLY) continue;
                NumericRange range=part.boundLength(bytes);
                if (range==null) return null;
                combined=TextBounds.alternatives(combined,range);
            }
            return combined;
        }
        if (value.op==Op.CONCATENATE || value.op==Op.CONCAT_WS || value.op==Op.REPEAT)
            return value.joinedLengths(bytes);
        if (value.op==Op.SUBSTRING) {
            NumericRange characters=value.input.boundLength(false);
            if (characters==null) return null;
            int skip=value.start-1;
            NumericRange retained=TextBounds.slice(characters,skip,value.count);
            if (!bytes || value.input.asciiOnly()) return retained;
            long min=retained.min.longValueExact(),max=retained.max.longValueExact();
            {
                NumericRange encoded=value.input.boundLength(true);
                if (encoded==null) return null;
                if (skip==0 && characters.max.longValueExact()<=value.count) return encoded;
                TextValue repeated=value.input.unwrappedText();
                int copies=value.retainedCopies(repeated,false);
                if (copies>0) {
                    NumericRange unit=((TextValue)((List<?>)repeated.source).get(0)).boundLength(true);
                    if (unit!=null) return TextBounds.times(unit,copies);
                }
                // Each skipped character costs at least one byte. Each retained one uses at most four.
                long omitted=Math.max(0L,characters.max.longValueExact()-min);
                min=Math.max(min,encoded.min.longValueExact()-4L*omitted);
                max=Math.min(4L*max,Math.max(0L,encoded.max.longValueExact()-skip));
            }
            return new NumericRange(java.math.BigDecimal.valueOf(min),java.math.BigDecimal.valueOf(max),0);
        }
        return null;
    }

    static NumericRange lengths(long low,long high) {
        return new NumericRange(java.math.BigDecimal.valueOf(low),java.math.BigDecimal.valueOf(high),0);
    }

    private NumericRange replacementLength(boolean bytes) {
        List<?> operands=(List<?>)source;
        NumericRange original=((TextValue)operands.get(0)).boundLength(bytes);
        if (original==null) return null;
        int matched=units(((TextValue)operands.get(1)).value,bytes);
        int inserted=units(((TextValue)operands.get(2)).value,bytes);
        if (matched==0 || inserted==0) return null;
        long low=original.min.longValueExact(),high=original.max.longValueExact();
        // A shorter replacement can make the next multiple smaller than the
        // previous length. Bound both the remainder and the next complete match.
        long matches=((TextValue)operands.get(0)).matchLimit(high,matched,(TextValue)operands.get(1),bytes);
        if (inserted<matched) {
            long reduction=matches*(matched-inserted);
            low=Math.max(low-reduction,low/matched*inserted+Math.min(low%matched,inserted));
        } else high+=matches*(inserted-matched);
        return lengths(low,high);
    }

    private NumericRange joinedLengths(boolean bytes) {
        List<?> parts=(List<?>)source;
        NumericRange total=lengths(0,0);
        if (op==Op.CONCAT_WS) total=separatedLengths(parts,bytes);
        else {
            for (Object item:parts) {
                TextValue part=(TextValue)item;
                if (part.nullability()==Nullability.NULL_ONLY) continue;
                NumericRange length=part.boundLength(bytes);
                if (length==null) return null;
                if (part.nullability()!=Nullability.NOT_NULL && op!=Op.REPEAT &&
                        joinNulls!=Nullability.NULLABLE)
                    length=TextBounds.alternatives(length,lengths(0,0));
                total=TextBounds.plus(total,length);
                if (total==null) return null;
            }
            if (op==Op.REPEAT) total=TextBounds.times(total,count);
        }
        return total!=null && total.max.compareTo(java.math.BigDecimal.valueOf(Long.MAX_VALUE))<=0?total:null;
    }

    // A NULL slot omits its separator too. Keep one payload domain per
    // possible count, instead of independently unioning payload and glue.
    private static NumericRange separatedLengths(List<?> parts,boolean bytes) {
        if (parts.size()<3 || parts.size()>8) return null;
        NumericRange[] widths=new NumericRange[parts.size()];
        widths[0]=lengths(0,0);
        int included=0;
        for (int i=1;i<parts.size();i++) {
            TextValue part=(TextValue)parts.get(i);
            Nullability state=part.nullability();
            if (state==Nullability.NULL_ONLY) continue;
            NumericRange payload=part.boundLength(bytes);
            if (payload==null) return null;
            for (int n=++included;n>0;n--) {
                NumericRange previous=widths[n-1];
                if (state==Nullability.NOT_NULL) widths[n]=null;
                if (previous==null) continue;
                NumericRange next=TextBounds.plus(previous,payload);
                if (next==null) return null;
                widths[n]=TextBounds.alternatives(widths[n],next);
            }
            if (state==Nullability.NOT_NULL) widths[0]=null;
        }
        NumericRange separator=included>1?((TextValue)parts.get(0)).boundLength(bytes):null;
        NumericRange total=null;
        for (int n=0;n<=included;n++) {
            if (widths[n]==null) continue;
            NumericRange result=n<=1?widths[n]:TextBounds.plus(widths[n],TextBounds.times(separator,n-1));
            if (result==null) return null;
            total=TextBounds.alternatives(total,result);
        }
        return total;
    }

    private int timestampUnits(boolean bytes) {
        if (op==Op.TIMESTAMP_DISPLAY) return ((FormattedTimestamp)source).size.units(bytes,null);
        return ((FormattedTimestamp)input.source).size.units(bytes,((TextTrim.Spec)source).side);
    }

    long maximumKeyUnits(int at) throws SqlProblem {
        if (!printableKey()) throw new SqlProblem("TEXT_SEARCH_DOMAIN_REQUIRED",at);
        if (value!=null) return value.length();
        if (domain==null || domain.length==null || domain.length<=0)
            throw new SqlProblem("TEXT_SEARCH_DOMAIN_REQUIRED",at);
        long capacity=domain.length;
        for (boolean bytes:new boolean[]{false,true}) {
            NumericRange measured=boundLength(bytes);
            if (measured==null || measured.max.compareTo(java.math.BigDecimal.valueOf(capacity))>=0) continue;
            if (measured.max.signum()<=0 || !IntegerType.integral(measured.max))
                throw new SqlProblem("TEXT_SEARCH_DOMAIN_REQUIRED",at);
            capacity=measured.max.longValueExact();
        }
        return capacity;
    }

    long minimumUnits() {
        if (value!=null) return units(value,false);
        if (nullability()==Nullability.NULL_ONLY) return 0;
        if (op==Op.COLUMN || op==Op.DERIVED) {
            NumericRange length=boundLength(false);
            if (length!=null) return length.min.longValueExact();
        }
        if (op==Op.LPAD || op==Op.RPAD || op==Op.ALTERNATIVES || op==Op.BIND) return count;
        if (op==Op.REPEAT || op==Op.CONCATENATE || op==Op.CONCAT_WS) {
            NumericRange length=boundLength(false);
            if (length!=null) return Math.max(joinNonempty?1:0,length.min.longValueExact());
        }
        if (op==Op.TIMESTAMP_DISPLAY || op==Op.TRIM && input.op==Op.TIMESTAMP_DISPLAY) return timestampUnits(false);
        if (op==Op.NUMERIC_DISPLAY) return ((NumericDisplay.Value)source).widths(null).min.longValueExact();
        if (op==Op.TRIM && input.op==Op.NUMERIC_DISPLAY) {
            return ((NumericDisplay.Value)input.source).widths(((TextTrim.Spec)source).side).min.longValueExact();
        }
        if (op==Op.TRIM) {
            NumericRange measured=trimmedBinding(false);
            if (measured!=null) return measured.min.longValueExact();
        }
        if (op==Op.SUBSTRING) {
            NumericRange length=boundLength(false);
            if (length!=null) return length.min.longValueExact();
            if (input.characterBound()) return Math.max(0,Math.min(count,input.minimumUnits()-start+1));
        }
        if ((op==Op.BINARY_COLLATION || op==Op.CAST) && input.variable()) return input.minimumUnits();
        return excludesEmptyText()?1:0;
    }

    @Override public boolean excludesEmptyText() {
        if (value!=null) return !value.isEmpty();
        if (op==Op.TIMESTAMP_DISPLAY || op==Op.NUMERIC_DISPLAY) return true;
        if (op==Op.TRIM && input.op==Op.TIMESTAMP_DISPLAY && input.value==null) return timestampUnits(false)>0;
        if (op==Op.TRIM) {
            NumericRange measured=trimmedBinding(false);
            if (measured!=null) return measured.min.signum()>0;
        }
        if (op==Op.TRIM && (input.op==Op.NUMERIC_DISPLAY ||
                ((TextTrim.Spec)source).character==' ' && input.excludesEmptyText() && input.excludesTrailingSpace())) return true;
        if (op==Op.SUBSTRING && input.variable()) {
            NumericRange characters=input.boundLength(false);
            if (characters!=null) return characters.min.longValueExact()>=start;
            if (input.characterBound()) return input.minimumUnits()>=start;
        }
        if (joinNulls!=null) return joinNonempty;
        if (op==Op.COLUMN || op==Op.DERIVED) return ((TypedValue)source).excludesEmptyText();
        return (op==Op.CAST || op==Op.BINARY_COLLATION || op==Op.SUBSTRING && start==1) && input.excludesEmptyText();
    }
    // Only comparison operands may cross width units with an explicit printable ASCII proof.
    boolean sameSearchInput(TypedValue other) {
        if (sameValue(other)) return true;
        if (!(other instanceof TextValue)) return false;
        TextValue right=(TextValue)other;
        if (op!=Op.BINARY_COLLATION || right.op!=op || !portableBinaryOrder() || !right.portableBinaryOrder())
            return false;
        Scalar a=binaryOrderColumn(),b=right.binaryOrderColumn();
        return a!=null && b!=null && a.relation==b.relation && a.scopeDepth==b.scopeDepth &&
                a.field.name.equals(b.field.name) && a.nullability()==b.nullability() &&
                domain.length.equals(right.domain.length) && domain.nativeName.equals(right.domain.nativeName);
    }

    // A bind capacity is a proof for the operation, not a physical cast in the SQL.
    boolean sameLengthInput(TypedValue other) {
        if (op!=Op.BIND || domain==null || !(other instanceof TextValue)) return sameValue(other);
        TextValue right=(TextValue)other;
        return right.op==Op.BIND && right.domain!=null && domain.verifiedVarchar() && right.domain.verifiedVarchar() &&
                Objects.equals(source,right.source);
    }

    @Override public boolean sameValue(TypedValue other) {
        if (!(other instanceof TextValue)) return false;
        TextValue left=this,right=(TextValue)other;
        Deque<TextValue> pending=null;
        while (true) {
            if (left!=right) {
                if (left.joinNulls!=right.joinNulls || left.joinNonempty!=right.joinNonempty ||
                        left.op!=right.op || left.start!=right.start || left.count!=right.count ||
                        !Objects.equals(left.value,right.value) ||
                        !left.sameOutputDomain(right) ||
                        !TypedValue.sameOptional(left.input,right.input)) return false;
                if (left.source instanceof List<?>) {
                    if (!(right.source instanceof List<?>)) return false;
                    List<?> a=(List<?>)left.source,b=(List<?>)right.source;
                    if (a.size()!=b.size()) return false;
                    if (pending==null) pending=new ArrayDeque<>();
                    for (int i=a.size()-1;i>=0;i--) {
                        Object x=a.get(i),y=b.get(i);
                        if (x==y) continue;
                        if (!(x instanceof TextValue) || !(y instanceof TextValue)) {
                            if (!Objects.equals(x,y)) return false;
                        } else {
                            pending.push((TextValue)y);
                            pending.push((TextValue)x);
                        }
                    }
                } else if (left.op==Op.DERIVED?
                        !TypedValue.sameResult((TypedValue)left.source,(TypedValue)right.source):
                        !Objects.equals(left.source,right.source)) return false;
            }
            if (pending==null || pending.isEmpty()) return true;
            left=pending.pop();
            right=pending.pop();
        }
    }
    @Override public boolean equals(Object other) { return other instanceof TextValue && sameValue((TextValue)other); }
    @Override public int hashCode() { return Objects.hash(op,value,input,op==Op.DERIVED?null:source instanceof List<?>?Integer.valueOf(operandHash):source,start,count,domain==null?null:domain.length); }
}
