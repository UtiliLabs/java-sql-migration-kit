package io.utililabs.jsm.source;

import java.util.Objects;

public final class TextEdit {
    /** A wrapper insertion precedes a replacement at the same character. */
    public static final java.util.Comparator<TextEdit> ORDER=java.util.Comparator
            .comparingInt((TextEdit edit)->edit.range.start).thenComparingInt(edit->edit.range.end)
            // Rule discovery order can change when fragments are merged. Predecessors
            // always sort before dependent insertions. followsEdit checks the exact pair.
            .thenComparingInt(edit->edit.predecessor==null?0:1);

    public final Span range;

    public boolean matchesSource(String source) {
        return source!=null && hasPayload() && range.end<=source.length() && range.end-range.start==original.length() &&
                Span.scalarRange(source,range.start,range.end) &&
                source.regionMatches(range.start,original,0,original.length()) && validReplacement();
    }

    // A report can describe an edit but cannot supply its executable payload.
    private boolean hasPayload() {
        return range!=null && range.start>=0 && range.end>=range.start &&
                original!=null && replacement!=null && rule!=null;
    }

    private boolean validReplacement() {
        for (int i=0;i<replacement.length();i++) {
            char c=replacement.charAt(i);
            if (Character.isHighSurrogate(c)) {
                if (++i==replacement.length() || !Character.isLowSurrogate(replacement.charAt(i))) return false;
            } else if (Character.isLowSurrogate(c)) return false;
        }
        return true;
    }

    /** Size ordered edits before allocating text. A later deletion can offset an insertion. */
    public static final class Preview {
        private final transient String source;
        private final int limit;
        private final java.util.List<TextEdit> edits=new java.util.ArrayList<>();
        private long units;
        private boolean rejected;
        private transient String candidate;

        public Preview(String source) { this(source,FileInput.MAX_BYTES); }

        public Preview(String source,int limit) {
            this.source=Objects.requireNonNull(source);
            if (limit<0) throw new IllegalArgumentException("PATCH_SIZE_LIMIT");
            this.limit=limit;
            units=source.length();
        }

        private void requireSource() {
            if (source==null || edits==null) throw new IllegalStateException("PATCH_SOURCE_CONFLICT");
        }

        public boolean append(TextEdit edit) {
            requireSource();
            if (candidate!=null) throw new IllegalStateException("PATCH_ALREADY_FINISHED");
            TextEdit previous=edits.isEmpty()?null:edits.get(edits.size()-1);
            if (rejected || edit==null || !edit.followsEdit(previous) || !edit.matchesSource(source)) {
                rejected=true;
                return false;
            }
            units+=edit.replacement.length()-edit.original.length();
            edits.add(edit);
            return true;
        }

        public boolean isEmpty() { requireSource(); return edits.isEmpty(); }
        public boolean oversized() {
            long count=length();
            // No replacement means finish() reuses the original String.
            return count>limit || !edits.isEmpty() && !FileInput.fitsBuffer(2L*count);
        }
        public long length() { requireSource(); return units; }

        public String finish() {
            requireSource();
            if (rejected) throw new IllegalStateException("PATCH_CONFLICT");
            if (oversized()) throw new IllegalStateException("PATCH_SIZE_LIMIT");
            if (candidate==null) {
                if (edits.isEmpty()) return candidate=source;
                StringBuilder output=new StringBuilder((int)units);
                int prior=0;
                for (TextEdit edit:edits) {
                    output.append(source,prior,edit.range.start).append(edit.replacement);
                    prior=edit.range.end;
                }
                candidate=output.append(source,prior,source.length()).toString();
            }
            return candidate;
        }
    }

    /** Map a candidate position through ordered nonoverlapping edits. */
    public static int originalOffset(int offset,Iterable<TextEdit> edits) {
        if (edits==null) throw new IllegalArgumentException("PATCH_SOURCE_CONFLICT");
        int delta=0;
        for (TextEdit edit:edits) {
            if (edit==null || !edit.hasPayload()) throw new IllegalArgumentException("PATCH_SOURCE_CONFLICT");
            int start=edit.range.start+delta;
            if (offset<start) break;
            int end=start+edit.replacement.length();
            if (offset<end) return edit.range.start;
            delta=end-edit.range.end;
        }
        return offset-delta;
    }

    public boolean follows(Span previous) {
        return hasPayload() && (previous==null || range.start>=previous.end && !range.equals(previous));
    }
    /** An insertion may explicitly follow one different rule at the same coordinate. */
    private final String predecessor;
    public boolean followsEdit(TextEdit previous) {
        if (!hasPayload() || previous!=null && !previous.hasPayload()) return false;
        if (previous==null || follows(previous.range)) return true;
        return range.start==range.end && range.equals(previous.range) &&
                original.isEmpty() && previous.original.isEmpty() &&
                !replacement.isEmpty() && !previous.replacement.isEmpty() &&
                previous.predecessor==null && previous.rule.equals(predecessor);
    }

    public static TextEdit insertion(int at,String text,String rule,String predecessor) {
        if (text.isEmpty() || rule.equals(predecessor)) throw new IllegalArgumentException("PATCH_CONFLICT");
        return new TextEdit(new Span(at,at),"",text,rule,null,null,Objects.requireNonNull(predecessor));
    }
    public final transient String original;
    public final transient String replacement;
    public final String rule;
    /** Data-free SQL contracts from the two parses. Container-only edits have no SQL contract. */
    public final String sourceContract,targetContract;

    public TextEdit(Span range, String original, String replacement, String rule) {
        this(range,original,replacement,rule,null,null);
    }

    public TextEdit(Span range,String original,String replacement,String rule,String sourceContract,String targetContract) {
        this(range,original,replacement,rule,sourceContract,targetContract,null);
    }

    private TextEdit(Span range,String original,String replacement,String rule,String sourceContract,String targetContract,
                     String predecessor) {
        this.predecessor=predecessor;
        this.sourceContract=sourceContract;
        this.targetContract=targetContract;
        this.range = Objects.requireNonNull(range);
        this.original = Objects.requireNonNull(original);
        this.replacement = Objects.requireNonNull(replacement);
        this.rule = Objects.requireNonNull(rule);
    }

    private void requirePayload() {
        if (!hasPayload()) throw new IllegalArgumentException("PATCH_SOURCE_CONFLICT");
    }

    /** A shared origin must agree on insertion order as well as text and type evidence. */
    public boolean sameOperation(TextEdit other) {
        return sameOperationAt(other,0);
    }

    /** Compare a local edit to its enclosing document without allocating a translated copy. */
    public boolean sameOperationAt(TextEdit other,int base) {
        return base>=0 && sameOwnership(other) &&
                (long)base+range.start==other.range.start && (long)base+range.end==other.range.end &&
                original.equals(other.original) && replacement.equals(other.replacement);
    }

    /** Container escaping may change the text and coordinates, never the rule,
     * insertion dependency, or the two semantic contracts. */
    public boolean sameOwnership(TextEdit other) {
        return hasPayload() && other!=null && other.hasPayload() &&
                original.isEmpty()==other.original.isEmpty() &&
                rule.equals(other.rule) && Objects.equals(predecessor,other.predecessor) &&
                Objects.equals(sourceContract,other.sourceContract) && Objects.equals(targetContract,other.targetContract);
    }

    public TextEdit remap(Span location,String before,String after) {
        requirePayload();
        return new TextEdit(location,before,after,rule,sourceContract,targetContract,predecessor);
    }

    @FunctionalInterface
    public interface EncodedChange {
        void replace(int first,int end,String decoded);
    }

    /** Report changed runs relative to the decoded token. Hosts retain the
     * exact bytes of matching code points, including escapes and line joins. */
    public void changedRuns(EncodedChange sink) {
        requirePayload();
        int n=original.length(),m=replacement.length();
        int i=0,j=0;
        if (original.codePointCount(0,n)==replacement.codePointCount(0,m)) {
            int first=-1,start=-1;
            while (i<n) {
                int a=original.codePointAt(i),b=replacement.codePointAt(j);
                if (a!=b && first<0) { first=i; start=j; }
                else if (a==b && first>=0) {
                    sink.replace(first,i,replacement.substring(start,j));
                    first=-1;
                }
                i+=Character.charCount(a);
                j+=Character.charCount(b);
            }
            if (first>=0) sink.replace(first,i,replacement.substring(start));
            return;
        }
        while (i<n && j<m && original.codePointAt(i)==replacement.codePointAt(j)) {
            i+=Character.charCount(original.codePointAt(i));
            j=i;
        }
        while (n>i && m>j && original.codePointBefore(n)==replacement.codePointBefore(m)) {
            int width=Character.charCount(original.codePointBefore(n));
            n-=width;
            m-=width;
        }
        sink.replace(i,n,replacement.substring(j,m));
    }

    public TextEdit withEvidence(String source,String target) {
        requirePayload();
        return new TextEdit(range,original,replacement,rule,source,target,predecessor);
    }
}
