package io.utililabs.jsm.source;

/** Half-open UTF-16 offsets into a particular source document. */
public final class Span {
    public final int start;
    public final int end;

    public Span(int start, int end) {
        if (start < 0 || end < start) throw new IllegalArgumentException("Invalid source span");
        this.start = start;
        this.end = end;
    }

    /** Check Java offsets before narrowing to int or slicing a UTF-16 string. */
    public static boolean scalarRange(String text,long start,long end) {
        return text!=null && start>=0 && start<=end && end<=text.length() &&
                boundary(text,(int)start) && boundary(text,(int)end);
    }

    private static boolean boundary(String source,int at) {
        return at==0 || at==source.length() || !Character.isLowSurrogate(source.charAt(at)) ||
                !Character.isHighSurrogate(source.charAt(at-1));
    }

    public static int[] location(String text,int offset) {
        return advance(text,0,Math.max(0,Math.min(offset,text.length())),1,1);
    }

    static int[] advance(CharSequence text,int from,int end,int row,int column) {
        for (int i=from;i<end;i++) {
            char current=text.charAt(i);
            if (current=='\r' || current=='\n') {
                if (current!='\n' || i==0 || text.charAt(i-1)!='\r') row++;
                column=1;
            } else if (!Character.isLowSurrogate(current) || i==0 || !Character.isHighSurrogate(text.charAt(i-1))) {
                column++;
            }
        }
        return new int[]{row,column};
    }

    /** Incremental coordinates for ordered physical symbols. A split between
     * CR and LF must not advance the line number twice. */
    public static final class Cursor {
        private final String source;
        private int offset,line=1,column=1;
        public Cursor(String source) { this.source=java.util.Objects.requireNonNull(source); }
        public int[] at(int next) {
            if (next<offset || !scalarRange(source,next,next)) throw new IllegalArgumentException("SOURCE_RANGE_INVALID");
            int[] location=advance(source,offset,next,line,column);
            offset=next;
            line=location[0];
            column=location[1];
            return location;
        }
    }

    /** Sparse checkpoints can split CRLF or a surrogate pair. Concurrent
     * readers share the bounded index but never receive its mutable state. */
    public static java.util.function.IntFunction<int[]> locations(String text) {
        Locations index=new Locations(text.length());
        return offset->index.at(text,offset);
    }

    static final class Locations {
        private static final int STEP=2048;
        private final int[] rows,columns;
        private int indexed;
        Locations(int length) {
            rows=new int[1+length/STEP];
            columns=new int[rows.length];
            rows[0]=columns[0]=1;
        }
        synchronized int[] at(String text,int offset) {
            int end=Math.max(0,Math.min(offset,text.length()));
            int block=end/STEP;
            while (indexed<block) {
                int[] next=advance(text,indexed*STEP,(indexed+1)*STEP,rows[indexed],columns[indexed]);
                indexed++;
                rows[indexed]=next[0];
                columns[indexed]=next[1];
            }
            return advance(text,block*STEP,end,rows[block],columns[block]);
        }
    }

    /** Per-document lookup for call sites visited out of source order. */
    public static java.util.function.IntFunction<int[]> indexedLocations(String text) {
        Locations index=new Locations(text.length());
        return offset->{
            if (!scalarRange(text,offset,offset)) throw new IllegalArgumentException("SOURCE_RANGE_INVALID");
            return index.at(text,offset);
        };
    }

    public String in(String source) {
        return source.substring(start, end);
    }

    @Override public boolean equals(Object other) {
        if (!(other instanceof Span)) return false;
        Span span=(Span)other;
        return start==span.start && end==span.end;
    }

    @Override public int hashCode() { return 31*start+end; }
}
