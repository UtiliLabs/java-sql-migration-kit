package io.utililabs.jsm.sql;

import io.utililabs.jsm.source.Span;
import java.util.Arrays;
import java.util.Objects;

/** LIKE pattern compiled to literal characters and the two portable wildcard units. */
final class TextPattern implements TypedValue {
    private static final int MANY=-1,ONE=-2;
    final TextValue expression;
    private final Character escape;
    private final int[] units;
    private boolean digitsOnly=true;

    /** Only a closed alphabet can prove that dot and a single LIKE unit agree.
     * Anchors refer to the entire value because the input cannot contain newlines. */
    static final class Predicate {
        final Span operator,literal;
        final String translated;
        private final TextValue input,pattern;
        Predicate(Span operator,Span literal,String translated,TextValue input,TextValue pattern) {
            this.input=input;
            this.pattern=pattern;
            this.operator=operator;
            this.literal=literal;
            this.translated=translated;
        }
        String evidence() {
            return (translated==null?"LIKE":"DIGIT_SEARCH")+"("+input.domainEvidence()+","+
                    pattern.domainEvidence()+") -> PREDICATE";
        }
    }

    /** Closed digit grammar. Parse once per predicate, independent of the
     * number of possible input values. No host regex engine or backtracking. */
    static final class DigitSearch {
        private final boolean anchored,terminal;
        private final char[] atoms;
        private final int[] counts;
        private int size,width,gap=-1,gapStart,extra=-1;

        DigitSearch(String pattern,int at) throws SqlProblem {
            if (pattern==null || pattern.isEmpty() || pattern.length()>256) throw invalid(at);
            anchored=pattern.startsWith("^");
            terminal=pattern.endsWith("$");
            atoms=new char[pattern.length()];
            counts=new int[pattern.length()];
            int end=pattern.length()-(terminal?1:0);
            for (int i=anchored?1:0;i<end;) {
                char c=pattern.charAt(i++);
                boolean digitClass=c=='[';
                if (digitClass) {
                    int close=pattern.indexOf(']',i);
                    if (close<0 || close>=end) throw invalid(at);
                    c=classAtom(pattern,i,close,at);
                    digitClass=c=='.';
                    i=close+1;
                } else if (c!='.' && !digit(c)) throw invalid(at);
                int n=1;
                boolean repeat=digitClass && i<end && "*+?".indexOf(pattern.charAt(i))>=0;
                if (repeat) {
                    if (gap>=0) throw invalid(at);
                    char quantifier=pattern.charAt(i++);
                    n=quantifier=='+'?1:0;
                    if (quantifier=='?') extra=1; // same upper bound as {0,1}
                } else if (i<end && pattern.charAt(i)=='{') {
                    int begin=++i;
                    while (i<end && digit(pattern.charAt(i))) i++;
                    n=count(pattern,begin,i,at);
                    if (digitClass && i<end && pattern.charAt(i)==',') {
                        begin=++i;
                        while (i<end && digit(pattern.charAt(i))) i++;
                        int maximum=begin==i?-1:count(pattern,begin,i,at);
                        if (maximum>=0 && maximum<n || maximum==0) throw invalid(at);
                        repeat=maximum!=n;
                        if (repeat) {
                            if (gap>=0) throw invalid(at);
                            if (maximum>=0) extra=maximum-n;
                        }
                    } else if (n==0) throw invalid(at);
                    if (i>=end || pattern.charAt(i++)!='}') throw invalid(at);
                }
                width+=n;
                if (width+Math.max(0,extra)>256) throw invalid(at);
                if (n!=0) {
                    atoms[size]=c;
                    counts[size++]=n;
                }
                if (repeat) {
                    gap=size;
                    gapStart=width;
                }
            }
            if (width==0 && gap<0 && anchored && terminal) throw invalid(at);
        }

        private static boolean digit(char c) { return c>='0' && c<='9'; }

        private static int count(String raw,int start,int end,int at) throws SqlProblem {
            if (end==start || end-start>3 || end-start>1 && raw.charAt(start)=='0') throw invalid(at);
            int value=0;
            for (int i=start;i<end;i++) value=value*10+raw.charAt(i)-'0';
            if (value>255) throw invalid(at);
            return value;
        }

        // Evaluate the class over the proved alphabet only. LIKE can
        // represent a singleton or the complete set, never an arbitrary subset.
        private static char classAtom(String pattern,int i,int end,int at) throws SqlProblem {
            boolean inverse=i<end && pattern.charAt(i)=='^';
            if (inverse) i++;
            if (i==end) throw invalid(at);
            int mask=0;
            while (i<end) {
                char first=pattern.charAt(i++),last=first;
                if (!digit(first)) throw invalid(at);
                if (i<end && pattern.charAt(i)=='-') {
                    if (++i==end) throw invalid(at);
                    last=pattern.charAt(i++);
                    if (!digit(last) || first>last) throw invalid(at);
                }
                for (char digit=first;digit<=last;digit++) mask|=1<<(digit-'0');
            }
            if (inverse) mask^=0x3ff;
            if (mask==0x3ff) return '.';
            if (Integer.bitCount(mask)!=1) throw invalid(at);
            return (char)('0'+Integer.numberOfTrailingZeros(mask));
        }

        private static SqlProblem invalid(int at) {
            return new SqlProblem("REGEXP_PATTERN_DOMAIN_REQUIRED",at);
        }

        String like() {
            StringBuilder result=new StringBuilder(width+2);
            for (int i=0;i<=size;i++) {
                if (i==gap || i==0 && !anchored || i==size && !terminal) result.append('%');
                if (i==size) break;
                char token=atoms[i]=='.'?'_':atoms[i];
                for (int j=0;j<counts[i];j++) result.append(token);
            }
            return result.toString();
        }

        // Equality of two unknown truth values is not evidence. Prove the
        // language over the digit alphabet by consuming the parsed LIKE units.
        boolean covers(TextPattern target) {
            return extra<0 && matchesUnits(target);
        }

        boolean covers(TextPattern target,TextValue input,int at) throws SqlProblem {
            if (extra<0) return covers(target);
            if (!matchesUnits(target)) return false;
            if (input.nullability()==Nullability.NULL_ONLY) return true;
            // A trailing unanchored run needs only its minimum. Otherwise
            // prove that % cannot accept more than the source permits.
            if (!terminal && gap==size || !anchored && gap==0) return true;
            // An unanchored prefix containing only digit wildcards can slide
            // right to absorb surplus digits without crossing a fixed atom.
            if (!anchored) {
                int i=0;
                while (i<gap && atoms[i]=='.') i++;
                if (i==gap) return true;
            }
            if (!input.variable()) return input.value!=null && input.value.length()<=width+extra;
            NumericRange lengths=input.digitWidths(at);
            return lengths!=null && lengths.max.compareTo(java.math.BigDecimal.valueOf(width+extra))<=0;
        }

        private boolean matchesUnits(TextPattern target) {
            int[] units=target.units;
            int pos=0;
            if ((!anchored || gap==0) && (pos>=units.length || units[pos++]!=MANY)) return false;
            for (int i=0;i<size;i++) {
                if (i>0 && i==gap && (pos>=units.length || units[pos++]!=MANY)) return false;
                int expected=atoms[i]=='.'?ONE:atoms[i];
                for (int j=0;j<counts[i];j++)
                    if (pos>=units.length || units[pos++]!=expected) return false;
            }
            if (size>0 && (!terminal || gap==size) && (pos>=units.length || units[pos++]!=MANY)) return false;
            return pos==units.length;
        }

        private Condition.Truth searchWidths(NumericRange widths,int at) throws SqlProblem {
            if (widths==null || widths.min.signum()<=0)
                throw new SqlProblem("REGEXP_INPUT_DOMAIN_REQUIRED",at);
            java.math.BigDecimal required=java.math.BigDecimal.valueOf(width);
            java.math.BigDecimal limit=anchored && terminal && (gap<0 || extra>=0)?
                    java.math.BigDecimal.valueOf(width+Math.max(0,extra)):null;
            if (widths.max.compareTo(required)<0 || limit!=null && widths.min.compareTo(limit)>0)
                return Condition.Truth.FALSE;
            if (limit!=null && !widths.choices.isEmpty()) {
                boolean found=false;
                for (TypedValue choice:widths.choices) {
                    java.math.BigDecimal n=choice.knownNumber();
                    if (n==null) throw new SqlProblem("REGEXP_INPUT_DOMAIN_REQUIRED",at);
                    if (n.compareTo(required)>=0 && n.compareTo(limit)<=0) { found=true; break; }
                }
                if (!found) return Condition.Truth.FALSE;
            }
            if (widths.min.compareTo(required)<0 || limit!=null && widths.max.compareTo(limit)>0)
                return Condition.Truth.UNRESOLVED;
            for (int i=0;i<size;i++) if (atoms[i]!='.') return Condition.Truth.UNRESOLVED;
            return Condition.Truth.TRUE;
        }

        Condition.Truth search(TextValue input,int at) throws SqlProblem {
            if (input.nullability()==Nullability.NULL_ONLY) return Condition.Truth.SQL_UNKNOWN;
            if (input.variable()) return searchWidths(input.digitWidths(at),at);
            String value=input.value;
            if (value==null || value.isEmpty()) throw new SqlProblem("REGEXP_INPUT_DOMAIN_REQUIRED",at);
            for (int i=0;i<value.length();i++) if (value.charAt(i)<'0' || value.charAt(i)>'9')
                throw new SqlProblem("REGEXP_INPUT_DOMAIN_REQUIRED",at);
            int last=value.length()-width;
            if (last<0 || gap<0 && anchored && terminal && last!=0) return Condition.Truth.FALSE;
            // One arbitrary digit run separates two fixed sequences. For a
            // non-anchored prefix the earliest match leaves the largest suffix.
            // Search the source atoms independently of the translated LIKE.
            if (gap>=0) {
                int[] budget={1_048_576};
                int end=last+gapStart;
                int start=terminal && extra>=0?Math.max(0,last-extra):0;
                int stop=anchored?0:last;
                while (start<=stop) {
                    int first=find(value,0,gap,start,stop,budget,at);
                    if (first<0) break;
                    int lo=first+gapStart;
                    int hi=extra<0?end:lo+Math.min(extra,end-lo);
                    if (find(value,gap,size,terminal?end:lo,hi,budget,at)>=0) return Condition.Truth.TRUE;
                    if (extra<0 || terminal) break;
                    start=first+1;
                }
                return Condition.Truth.FALSE;
            }
            return find(value,0,size,terminal?last:0,anchored?0:last,new int[]{1_048_576},at)<0?
                    Condition.Truth.FALSE:Condition.Truth.TRUE;
        }

        private int find(String value,int begin,int end,int first,int last,int[] budget,int at) throws SqlProblem {
            candidate: for (int start=first;start<=last;start++) {
                if (--budget[0]<0) throw new SqlProblem("TEXT_BRANCH_LIMIT",at);
                int position=start;
                for (int i=begin;i<end;i++) {
                    if ((budget[0]-=counts[i])<0) throw new SqlProblem("TEXT_BRANCH_LIMIT",at);
                    int stop=position+counts[i];
                    if (atoms[i]=='.') position=stop;
                    else while (position<stop) if (value.charAt(position++)!=atoms[i]) continue candidate;
                }
                return start;
            }
            return -1;
        }
    }

    TextPattern(TextValue expression,Character escape,int at) throws SqlProblem {
        this.expression=expression; this.escape=escape;
        if (expression.variable()) throw new SqlProblem("LIKE_COLLATION_EVIDENCE_REQUIRED",at);
        if (expression.value==null) { units=new int[0]; return; }
        if (escape==null && expression.value.indexOf('\\')>=0)
            throw new SqlProblem("LIKE_ESCAPE_CONTRACT_REQUIRED",at);
        int[] pattern=new int[expression.value.length()];
        int size=0;
        for (int i=0;i<expression.value.length();i++) {
            int next=expression.value.codePointAt(i);
            i+=Character.charCount(next)-1;
            int unit;
            if (escape!=null && next==escape) {
                if (++i>=expression.value.length()) throw new SqlProblem("LIKE_ESCAPE_CONTRACT_REQUIRED",at);
                unit=expression.value.codePointAt(i);
                if (unit!='%' && unit!='_' && unit!=escape)
                    throw new SqlProblem("LIKE_ESCAPE_CONTRACT_REQUIRED",at);
            } else unit=next=='%'?MANY:next=='_'?ONE:next;
            if (unit>=0 && (unit<'0' || unit>'9')) digitsOnly=false;
            if (unit!=MANY || size==0 || pattern[size-1]!=MANY) pattern[size++]=unit;
        }
        units=Arrays.copyOf(pattern,size);
    }

    Condition.Truth truth(TextValue input,Dialect from,Dialect to,int at) throws SqlProblem {
        if (input.nullability()==Nullability.NULL_ONLY || expression.value==null) return Condition.Truth.SQL_UNKNOWN;
        boolean sqlServer=from==Dialect.SQLSERVER || to==Dialect.SQLSERVER;
        boolean binary=input.op==TextValue.Op.BINARY_COLLATION || expression.op==TextValue.Op.BINARY_COLLATION;
        if (sqlServer && (!input.asciiOnly() || !input.excludesTrailingSpace() ||
                !expression.asciiOnly() || expression.value.indexOf('[')>=0))
            throw new SqlProblem("LIKE_DIALECT_PATTERN_REQUIRED",at);
        if (input.variable()) {
            if (digitsOnly && !binary) {
                NumericRange widths=input.digitWidths(at);
                if (widths!=null) return widthTruth(widths);
            }
            if (!binary || sqlServer && !input.printableKey())
                throw new SqlProblem("LIKE_COLLATION_EVIDENCE_REQUIRED",at);
            return Condition.Truth.UNRESOLVED;
        }
        if (!binary && (!digitsOnly || !input.value.matches("[0-9]*")))
            throw new SqlProblem("LIKE_COLLATION_EVIDENCE_REQUIRED",at);
        return matches(input.value,at)?Condition.Truth.TRUE:Condition.Truth.FALSE;
    }

    // Match against the non-null width interval only. Literal digits still
    // require value evidence unless the length alone makes a match impossible.
    private Condition.Truth widthTruth(NumericRange widths) {
        NumericRange possible=matchedLengths(widths.max.longValueExact());
        if (possible==null || possible.max.compareTo(widths.min)<0) return Condition.Truth.FALSE;
        if (!widths.choices.isEmpty()) {
            boolean overlap=false;
            for (TypedValue choice:widths.choices) {
                java.math.BigDecimal n=choice.knownNumber();
                if (n.compareTo(possible.min)>=0 && n.compareTo(possible.max)<=0) {
                    overlap=true;
                    break;
                }
            }
            if (!overlap) return Condition.Truth.FALSE;
        }
        for (int unit:units) if (unit>=0) return Condition.Truth.UNRESOLVED;
        return possible.min.compareTo(widths.min)<=0 && possible.max.compareTo(widths.max)>=0?
                Condition.Truth.TRUE:Condition.Truth.UNRESOLVED;
    }

    // Called only on a proven printable single-byte key under binary comparison.
    // Escaped wildcards count as literals. A percent can consume zero units.
    NumericRange matchedLengths(long capacity) {
        int required=0;
        boolean variable=false;
        for (int unit:units) {
            if (unit==MANY) variable=true;
            else required++;
        }
        if (required>capacity || !variable && required==0) return null;
        return TextValue.lengths(Math.max(1,required),variable?capacity:required);
    }

    String matchedLiteral() {
        for (int unit:units) if (unit<0) return null;
        return new String(units,0,units.length);
    }

    private boolean matches(String input,int at) throws SqlProblem {
        int[] characters=input.codePoints().toArray();
        int character=0,unit=0,lastMany=-1,retryAt=0;
        long budget=1_048_576L+4L*(characters.length+units.length);
        while (character<characters.length) {
            if (--budget<0) throw new SqlProblem("TEXT_BRANCH_LIMIT",at);
            if (unit<units.length && (units[unit]==ONE || units[unit]==characters[character])) {
                character++; unit++;
            } else if (unit<units.length && units[unit]==MANY) {
                lastMany=unit++;
                retryAt=character;
            } else if (lastMany>=0) {
                unit=lastMany+1;
                character=++retryAt;
            } else return false;
        }
        while (unit<units.length && units[unit]==MANY) unit++;
        return unit==units.length;
    }

    @Override public boolean safeToRepeat() { return expression.safeToRepeat(); }
    @Override public SqlType type() { return expression.type(); }
    @Override public Nullability nullability() { return expression.nullability(); }
    String mismatch(TextPattern other) {
        if (!Objects.equals(escape,other.escape)) return "ESCAPE";
        if (!Arrays.equals(units,other.units)) return "PATTERN_UNITS";
        return "PATTERN_EXPRESSION";
    }

    @Override public boolean sameValue(TypedValue other) {
        if (!(other instanceof TextPattern)) return false;
        TextPattern pattern=(TextPattern)other;
        return Objects.equals(escape,pattern.escape) && TypedValue.sameResult(expression,pattern.expression) && Arrays.equals(units,pattern.units);
    }
}
