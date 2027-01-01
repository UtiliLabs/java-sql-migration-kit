package io.utililabs.jsm.source;

import io.utililabs.jsm.internal.InputSnapshot.InvalidInput;

/** Case-sensitive root-relative matching with identical rules on Windows and Unix. */
public final class RelativeGlob {
    public final String pattern;
    private final String[] segments;
    private final boolean recursive;
    public RelativeGlob(String pattern) {
        if (pattern==null || pattern.isEmpty() || pattern.length()>1024 || pattern.startsWith("/") ||
                pattern.indexOf('\\')>=0 || pattern.indexOf(':')>=0) throw new InvalidInput("Invalid root-relative glob");
        this.pattern=pattern;
        segments=pattern.split("/",-1);
        recursive=java.util.Arrays.asList(segments).contains("**");
        for (String s:segments) if (s.isEmpty() || s.equals("..") || s.equals(".") || s.contains("**") && !s.equals("**"))
            throw new InvalidInput("Invalid glob component");
    }

    public boolean matches(String path) {
        if (path==null) return false;
        if (path.isEmpty()) {
            for (String segment:segments) if (!segment.equals("**")) return false;
            return true;
        }
        // Advance one path component at a time. Ordinary patterns need no
        // workspace, and recursive masks reuse one row for the entire path.
        boolean[] active=null;
        if (recursive) {
            active=new boolean[segments.length+1];
            active[0]=true;
            for (int i=0;i<segments.length && segments[i].equals("**");i++) active[i+1]=true;
        }
        int index=0;
        for (int start=0;;) {
            int slash=path.indexOf('/',start);
            int end=slash<0?path.length():slash;
            if (end==start) return false;
            if (active==null) {
                if (index>=segments.length || !component(segments[index++],path,start,end)) return false;
            } else {
                boolean diagonal=active[0];
                active[0]=false;
                boolean matched=false;
                for (int i=0;i<segments.length;i++) {
                    boolean previous=active[i+1];
                    active[i+1]=segments[i].equals("**")?previous || active[i]:
                            diagonal && component(segments[i],path,start,end);
                    matched|=active[i+1];
                    diagonal=previous;
                }
                if (!matched) return false;
            }
            if (slash<0) return active==null?index==segments.length:active[segments.length];
            start=end+1;
        }
    }

    private static boolean component(String mask,String text,int start,int end) {
        int token=0,pos=start,star=-1,retry=start;
        while (pos<end) {
            int expected=token<mask.length()?mask.codePointAt(token):-1;
            if (expected=='*') { star=token++; retry=pos; }
            else if (expected=='?' || expected==text.codePointAt(pos)) {
                token+=Character.charCount(expected);
                pos+=Character.charCount(text.codePointAt(pos));
            } else if (star>=0) {
                token=star+1;
                retry+=Character.charCount(text.codePointAt(retry));
                pos=retry;
            } else return false;
        }
        while (token<mask.length() && mask.charAt(token)=='*') token++;
        return token==mask.length();
    }
}
