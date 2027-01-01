package io.utililabs.jsm.sql;

import java.util.Objects;

/** Bounds for non-null text. Neither unit can substitute for the other. */
final class TextBounds {
    static final int MAX_VALUES=64,MAX_VALUE_UNITS=4096;
    static final SqlType LENGTH=SqlType.decimal("DECIMAL",19,0);
    final NumericRange characters,bytes;

    static NumericRange alternatives(NumericRange a,NumericRange b) {
        if (a==null) return b;
        if (a.choices.isEmpty() && a.exact()==null || b.choices.isEmpty() && b.exact()==null)
            return a.union(b);
        NumericRange.Outcomes outcomes=new NumericRange.Outcomes();
        outcomes.add(a);
        outcomes.add(b);
        return outcomes.domain(LENGTH);
    }

    static NumericRange slice(NumericRange original,int skip,int count) {
        if (original.choices.isEmpty())
            return TextValue.lengths(retained(original.min,skip,count),retained(original.max,skip,count));
        NumericRange.Outcomes widths=new NumericRange.Outcomes();
        for (TypedValue choice:original.choices) {
            long size=retained(choice.knownNumber(),skip,count);
            widths.add(TextValue.lengths(size,size));
        }
        return widths.domain(LENGTH);
    }

    private static long retained(java.math.BigDecimal length,int skip,int count) {
        return Math.max(0L,Math.min(count,length.longValueExact()-skip));
    }

    // Finite payloads belong only to the in-memory semantic proof. They are
    // neither sampled values nor a substitute for the original SQL.
    final transient java.util.Set<String> alternatives;

    private TextBounds(NumericRange characters,NumericRange bytes) {
        this(characters,bytes,java.util.Collections.emptySet());
    }

    private TextBounds(NumericRange characters,NumericRange bytes,java.util.Set<String> alternatives) {
        this.alternatives=alternatives;
        this.characters=characters;
        this.bytes=bytes;
    }

    static TextBounds of(NumericRange characters,NumericRange bytes) {
        return characters==null && bytes==null?null:new TextBounds(characters,bytes);
    }

    // A UTF-8 scalar consumes at least one byte. Equal outer bounds prove
    // one byte per character, but say nothing about padding or printability.
    static boolean singleByte(TypedValue value) {
        TextBounds bounds=value.textBounds();
        return bounds!=null && bounds.bytes!=null && bounds.characters!=null &&
                bounds.bytes.max.compareTo(bounds.characters.min)==0;
    }

    NumericRange length(boolean encoded) { return encoded?bytes:characters; }

    // SQL space trimming never consumes tabs or CR/LF. Record only lengths before discarding payloads.
    static void measureTrim(java.util.Map<TextTrim.Side,TextBounds> result,String text,int chars,int bytes) {
        int start=0,end=text.length();
        while (start<end && text.charAt(start)==' ') start++;
        while (end>0 && text.charAt(end-1)==' ') end--;
        for (TextTrim.Side side:TextTrim.Side.values()) {
            int removed=side==TextTrim.Side.LEADING?start:side==TextTrim.Side.TRAILING?
                    text.length()-end:Math.min(text.length(),start+text.length()-end);
            result.merge(side,of(TextValue.lengths(chars-removed,chars-removed),
                    TextValue.lengths(bytes-removed,bytes-removed)),TextBounds::merge);
        }
    }

    boolean complete() { return characters!=null && bytes!=null; }

    static boolean completeTrim(java.util.Map<TextTrim.Side,TextBounds> sides) {
        for (TextTrim.Side side:TextTrim.Side.values()) {
            TextBounds value=sides.get(side);
            if (value==null || !value.complete()) return false;
        }
        return true;
    }

    TextBounds merge(TextBounds other) {
        return of(union(characters,other.characters),union(bytes,other.bytes));
    }

    static java.util.Map<TextTrim.Side,TextBounds> combinedTrim(java.util.Map<TextTrim.Side,TextBounds> left,
                                                               java.util.Map<TextTrim.Side,TextBounds> right) {
        if (!completeTrim(left) || !completeTrim(right)) return java.util.Collections.emptyMap();
        java.util.Map<TextTrim.Side,TextBounds> result=new java.util.EnumMap<>(TextTrim.Side.class);
        for (TextTrim.Side side:TextTrim.Side.values()) result.put(side,left.get(side).merge(right.get(side)));
        return java.util.Collections.unmodifiableMap(result);
    }

    // Preserve holes in measured lengths through affine operations. Two
    // variable operands can be correlated, so never invent Cartesian choices.
    static NumericRange plus(NumericRange a,NumericRange b) {
        if (a==null || b==null) return null;
        if (b.exact()!=null && b.min.signum()==0) return a;
        if (a.exact()!=null && a.min.signum()==0) return b;
        if (b.exact()!=null && !a.choices.isEmpty()) return project(a,b,false);
        if (a.exact()!=null && !b.choices.isEmpty()) return project(b,a,false);
        return a.add(b);
    }

    static NumericRange times(NumericRange a,int count) {
        if (a==null || count<0) return null;
        if (count==1) return a;
        if (count==0) return TextValue.lengths(0,0);
        NumericRange copies=TextValue.lengths(count,count);
        return a.choices.isEmpty()?a.multiply(copies):project(a,copies,true);
    }

    private static NumericRange project(NumericRange input,NumericRange constant,boolean product) {
        NumericRange.Outcomes lengths=new NumericRange.Outcomes();
        for (TypedValue alternative:input.choices) {
            NumericRange point=alternative.numericRange();
            lengths.add(product?point.multiply(constant):point.add(constant));
        }
        return lengths.domain(LENGTH);
    }

    TextBounds plus(TextBounds right) {
        return of(plus(characters,right.characters),plus(bytes,right.bytes));
    }

    // When the first operand is entirely spaces, leading trim continues into the second.
    // Trailing trim is symmetric. Interior spaces survive if both operands have content.
    static java.util.Map<TextTrim.Side,TextBounds> joinedTrim(TextBounds left,java.util.Map<TextTrim.Side,TextBounds> a,
                                                             TextBounds right,java.util.Map<TextTrim.Side,TextBounds> b) {
        if (left==null || right==null || !left.complete() || !right.complete() || !completeTrim(a) || !completeTrim(b))
            return java.util.Collections.emptyMap();
        TextBounds x=a.get(TextTrim.Side.BOTH),y=b.get(TextTrim.Side.BOTH);
        TextBounds l=a.get(TextTrim.Side.LEADING),r=b.get(TextTrim.Side.TRAILING);
        boolean leftBlank=x.characters.max.signum()==0,rightBlank=y.characters.max.signum()==0;
        TextBounds leading=leftBlank?b.get(TextTrim.Side.LEADING):l.plus(right);
        TextBounds trailing=rightBlank?a.get(TextTrim.Side.TRAILING):left.plus(r);
        TextBounds both=leftBlank?y:rightBlank?x:l.plus(r);
        if (!leftBlank && x.characters.min.signum()==0) {
            leading=leading.merge(b.get(TextTrim.Side.LEADING));
            both=both.merge(y);
        }
        if (!rightBlank && y.characters.min.signum()==0) {
            trailing=trailing.merge(a.get(TextTrim.Side.TRAILING));
            both=both.merge(x);
        }
        java.util.Map<TextTrim.Side,TextBounds> result=new java.util.EnumMap<>(TextTrim.Side.class);
        result.put(TextTrim.Side.LEADING,leading);
        result.put(TextTrim.Side.TRAILING,trailing);
        result.put(TextTrim.Side.BOTH,both);
        return java.util.Collections.unmodifiableMap(result);
    }

    TextBounds times(int count) {
        return of(times(characters,count),times(bytes,count));
    }

    java.util.Map<TextTrim.Side,TextBounds> repeatedTrim(java.util.Map<TextTrim.Side,TextBounds> input,int count) {
        if (count<1 || !complete() || !completeTrim(input)) return java.util.Collections.emptyMap();
        if (count==1) return input;
        TextBounds both=input.get(TextTrim.Side.BOTH);
        if (both.characters.max.signum()==0) return input;
        TextBounds leading=input.get(TextTrim.Side.LEADING),trailing=input.get(TextTrim.Side.TRAILING);
        TextBounds rest=times(count-1);
        TextBounds trimmed=leading.plus(trailing).plus(times(count-2));
        java.util.Map<TextTrim.Side,TextBounds> result=new java.util.EnumMap<>(TextTrim.Side.class);
        for (TextTrim.Side side:TextTrim.Side.values()) {
            TextBounds width=side==TextTrim.Side.BOTH?trimmed:input.get(side).plus(rest);
            if (both.characters.min.signum()==0) width=width.merge(both);
            result.put(side,width);
        }
        return java.util.Collections.unmodifiableMap(result);
    }

    static boolean fits(TypedValue input,SqlType target) {
        if (input==null || target==null || !target.verifiedVarchar()) return false;
        boolean encoded=target.textWidth==DialectProfile.TextWidth.UTF8_BYTES;
        String exact=input.knownText();
        if (exact!=null) return TextValue.units(exact,encoded)<=target.length;
        if (target.admitsCharacterCast(input.type())) return true;
        TextBounds bounds=input.textBounds();
        NumericRange used=bounds==null?null:bounds.length(encoded);
        return used!=null && used.max.compareTo(java.math.BigDecimal.valueOf(target.length))<=0;
    }

    static TextBounds alternatives(Iterable<? extends TypedValue> inputs) {
        TextBounds result=null;
        java.util.Set<String> candidates=new java.util.TreeSet<>();
        for (TypedValue input:inputs) {
            if (input.nullability()==TypedValue.Nullability.NULL_ONLY) continue;
            TextBounds next=input.textBounds();
            if (next==null) return null;
            if (candidates!=null && !collect(candidates,input,next)) candidates=null;
            result=result==null?next:of(union(result.characters,next.characters),union(result.bytes,next.bytes));
            if (result==null) return null;
        }
        return result==null?null:result.withValues(candidates);
    }

    TextBounds withValues(java.util.Set<String> candidates) {
        if (candidates==null || candidates.isEmpty() || candidates.size()>MAX_VALUES ||
                candidates.stream().anyMatch(v->v.isEmpty() || v.length()>MAX_VALUE_UNITS) ||
                candidates.stream().mapToInt(String::length).sum()>MAX_VALUE_UNITS) return of(characters,bytes);
        if (alternatives.equals(candidates)) return this;
        return new TextBounds(characters,bytes,java.util.Collections.unmodifiableSet(new java.util.TreeSet<>(candidates)));
    }

    // Restrict only when the complete candidate set is known. An empty
    // intersection never means that the surviving value is SQL NULL.
    TextBounds restrict(TextBounds prior,java.util.Set<String> accepted) {
        java.util.Set<String> known=prior==null?java.util.Collections.emptySet():prior.alternatives;
        if (accepted==null && known.isEmpty()) return this;
        java.util.Set<String> kept=new java.util.TreeSet<>();
        for (String value:accepted==null?known:accepted) {
            if (!known.isEmpty() && !known.contains(value)) continue;
            if (characters!=null && !characters.mayContain(java.math.BigDecimal.valueOf(TextValue.units(value,false)))) continue;
            if (bytes!=null && !bytes.mayContain(java.math.BigDecimal.valueOf(TextValue.units(value,true)))) continue;
            kept.add(value);
        }
        if (kept.isEmpty()) return null;
        NumericRange.Outcomes chars=new NumericRange.Outcomes(),octets=new NumericRange.Outcomes();
        for (String value:kept) {
            long count=TextValue.units(value,false),size=TextValue.units(value,true);
            chars.add(TextValue.lengths(count,count));
            octets.add(TextValue.lengths(size,size));
        }
        return of(chars.domain(LENGTH),octets.domain(LENGTH)).withValues(kept);
    }

    // Portable binary ordering already excludes trailing blanks. Without it
    // different lengths alone do not imply inequality under SQL collations.
    private static java.util.Set<String> candidates(QueryContract.Column column) {
        if (column.knownText()!=null) return java.util.Collections.singleton(column.knownText());
        TextBounds bounds=column.textBounds();
        return bounds==null?java.util.Collections.emptySet():bounds.alternatives;
    }

    private static boolean comparable(QueryContract.Column a,QueryContract.Column b) {
        return a.binaryOrder && b.binaryOrder && a.printableKey() && b.printableKey();
    }

    static boolean disjoint(QueryContract.Column a,QueryContract.Column b) {
        if (!comparable(a,b)) return false;
        java.util.Set<String> left=candidates(a),right=candidates(b);
        if (!left.isEmpty() && !right.isEmpty() && java.util.Collections.disjoint(left,right)) return true;
        TextBounds x=a.textBounds(),y=b.textBounds();
        return x!=null && y!=null && (apart(x.characters,y.characters) || apart(x.bytes,y.bytes));
    }

    private static boolean apart(NumericRange a,NumericRange b) {
        return a!=null && b!=null && a.intersection(b)==null;
    }

    static String setValue(QueryContract.SetKind operation,QueryContract.Column a,QueryContract.Column b) {
        String left=a.knownText(),right=b.knownText();
        if (!operation.intersection()) return operation.difference() || Objects.equals(left,right)?left:null;
        return intersectionValue(a,b,set(operation,a,b));
    }

    static String intersectionValue(QueryContract.Column a,QueryContract.Column b,TextBounds shared) {
        if (!comparable(a,b)) return Objects.equals(a.knownText(),b.knownText())?a.knownText():null;
        if (shared==null || shared.alternatives.size()!=1) return null;
        return shared.alternatives.iterator().next();
    }

    private static boolean collect(java.util.Set<String> values,TypedValue column,TextBounds bounds) {
        if (column.nullability()==TypedValue.Nullability.NULL_ONLY) return true;
        if (column.nullability()==TypedValue.Nullability.UNKNOWN) return false;
        String single=column.knownText();
        if (single!=null) {
            if (single.isEmpty() || single.length()>MAX_VALUE_UNITS) return false;
            values.add(single);
        } else {
            if (bounds.alternatives.isEmpty()) return false;
            values.addAll(bounds.alternatives);
        }
        return values.size()<=MAX_VALUES;
    }

    static TextBounds set(QueryContract.SetKind operation,QueryContract.Column a,QueryContract.Column b) {
        if (operation.difference()) return a.textBounds();
        if (!operation.intersection()) return alternatives(java.util.Arrays.asList(a,b));
        TextBounds left=a.textBounds(),right=b.textBounds();
        if (left==null && right==null) return null;
        TextBounds shared=left==null?right:right==null?left:
                of(intersection(left.characters,right.characters),intersection(left.bytes,right.bytes));
        if (shared==null) return null;
        if (!comparable(a,b)) return shared.withValues(null);
        java.util.Set<String> x=candidates(a),y=candidates(b);
        if (x.isEmpty() && y.isEmpty()) return shared;
        java.util.Set<String> common=new java.util.TreeSet<>(x.isEmpty()?y:x);
        if (!y.isEmpty()) common.retainAll(y);
        return shared.restrict(null,common);
    }

    private static NumericRange union(NumericRange a,NumericRange b) {
        return a==null || b==null?null:alternatives(a,b);
    }

    private static NumericRange intersection(NumericRange a,NumericRange b) {
        return a==null?b:b==null?a:a.intersection(b);
    }

    @Override public boolean equals(Object other) {
        return other instanceof TextBounds && Objects.equals(characters,((TextBounds)other).characters) &&
                Objects.equals(bytes,((TextBounds)other).bytes) && alternatives.equals(((TextBounds)other).alternatives);
    }

    @Override public int hashCode() { return Objects.hash(characters,bytes,alternatives); }
}
