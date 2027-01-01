package io.utililabs.jsm.api;

import io.utililabs.jsm.source.TextEdit;
import java.io.IOException;
import java.io.Writer;
import java.util.List;
import java.util.function.BooleanSupplier;

/** Zero-context unified preview from verified source offsets. No line matching or secondary SQL pass. */
final class PreviewDiff {
    private PreviewDiff() {}

    static void write(Writer out,String key,String text,List<TextEdit> edits,BooleanSupplier cancelled) throws IOException {
        if (edits.isEmpty()) return;
        for (int i=0;i<key.length();i++)
            if (Character.isISOControl(key.charAt(i))) throw new IOException("PREVIEW_PATH_CONTROL");
        int priorEnd=0;
        for (TextEdit edit:edits) {
            WriteSet.requireActive(cancelled);
            if (edit==null || !edit.matchesSource(text) || edit.range.start<priorEnd)
                throw new IOException("PREVIEW_PATCH_CONFLICT");
            priorEnd=edit.range.end;
        }
        String name=key.replace("\\","\\\\").replace("\"","\\\"");
        out.write("--- \"a/"+name+"\"\n+++ \"b/"+name+"\"\n");
        int cursor=0,line=1,delta=0;
        char[] buffer=new char[8192];
        for (int i=0;i<edits.size();) {
            WriteSet.requireActive(cancelled);
            int start=edits.get(i).range.start;
            while (cursor<start) {
                int lf=nextLine(text,cursor,start,cancelled);
                if (lf<0 || lf>=start) break;
                cursor=lf+1;
                line++;
            }
            int copied=cursor,end=cursor;
            StringBuilder after=new StringBuilder();
            do {
                WriteSet.requireActive(cancelled);
                TextEdit edit=edits.get(i++);
                after.append(text,copied,edit.range.start).append(edit.replacement);
                copied=edit.range.end;
                if (copied>=end) {
                    // When both streams are at a line boundary the next source
                    // line is unrelated and may contain sensitive material.
                    boolean originalBoundary=boundary(text,copied);
                    boolean changedBoundary=boundary(after,after.length());
                    if (originalBoundary && changedBoundary) end=copied;
                    else {
                        int lf=nextLine(text,copied,text.length(),cancelled);
                        end=lf<0?text.length():lf+1;
                    }
                }
            } while (i<edits.size() && (edits.get(i).range.start<end ||
                    end==text.length() && edits.get(i).range.start==end && !boundary(text,end)));
            after.append(text,copied,end);
            int removed=lines(text,cursor,end,cancelled),added=lines(after,0,after.length(),cancelled);
            out.write("@@ -"+(removed==0?line-1:line)+","+removed+" +"+(line+delta-(added==0?1:0))+","+added+" @@\n");
            emit(out,'-',text,cursor,end,buffer,cancelled);
            emit(out,'+',after,0,after.length(),buffer,cancelled);
            line+=removed;
            delta+=added-removed;
            cursor=end;
        }
    }

    // Treat CRLF as one separator even when a patch offset lies between
    // its two characters. A bare CR is a full line break in legacy sources.
    private static boolean boundary(CharSequence text,int offset) {
        if (offset==0) return true;
        char previous=text.charAt(offset-1);
        return previous=='\n' || previous=='\r' && (offset==text.length() || text.charAt(offset)!='\n');
    }

    private static int nextLine(CharSequence value,int start,int end,BooleanSupplier cancelled) throws IOException {
        for (int i=start;i<end;i++) {
            if ((i&8191)==0) WriteSet.requireActive(cancelled);
            if (boundary(value,i+1)) return i;
        }
        return -1;
    }

    private static int lines(CharSequence value,int start,int end,BooleanSupplier cancelled) throws IOException {
        int count=0;
        while (start<end) {
            count++;
            int lf=nextLine(value,start,end,cancelled);
            if (lf<0) break;
            start=lf+1;
        }
        return count;
    }

    private static void emit(Writer out,char prefix,CharSequence value,int start,int end,char[] buffer,
                             BooleanSupplier cancelled) throws IOException {
        int used=0;
        boolean lineStart=true;
        for (int i=start;i<end;i++) {
            if (used>=buffer.length-2 && !Character.isSurrogatePair(buffer[used-1],value.charAt(i))) {
                WriteSet.requireActive(cancelled);
                out.write(buffer,0,used);
                used=0;
            }
            if (lineStart) buffer[used++]=prefix;
            char c=value.charAt(i);
            lineStart=boundary(value,i+1);
            // The review file requires an LF before each diff prefix.
            buffer[used++]=lineStart && c=='\r'?'\n':c;
        }
        WriteSet.requireActive(cancelled);
        if (used>0) out.write(buffer,0,used);
        if (!lineStart) out.write("\n\\ No newline at end of file\n");
    }
}
