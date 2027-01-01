package io.utililabs.jsm.source;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.*;
import java.util.Map;
import java.util.TreeMap;
import java.util.List;
import java.util.regex.*;

/** Immutable original bytes and their strict decoding. Edits copy the untouched bytes. */
public final class SourceDocument {
    private final transient byte[] bytes;
    private final int bom;
    private final transient Charset charset;

    /** Physical encoding after BOM and container declaration reconciliation. */
    public boolean matchesEncoding(Charset expected) {
        return charset.equals(expected) || expected==StandardCharsets.UTF_16 && bom!=0 &&
                (charset.equals(StandardCharsets.UTF_16LE) || charset.equals(StandardCharsets.UTF_16BE));
    }
    public final transient String text;
    private transient Span.Locations locations;

    /** One-based line and Unicode code-point column in the immutable decoded document. */
    public synchronized int[] location(int offset) {
        requireSource();
        if (locations==null) locations=new Span.Locations(text.length());
        return locations.at(text,offset);
    }
    private static final Pattern XML_ENCODING = Pattern.compile("\\sencoding\\s*=\\s*(['\"])([A-Za-z][A-Za-z0-9._-]*)\\1");

    private static final Map<String,Charset> STANDARD=names(StandardCharsets.UTF_8,StandardCharsets.UTF_16,
            StandardCharsets.UTF_16LE,StandardCharsets.UTF_16BE,StandardCharsets.ISO_8859_1,StandardCharsets.US_ASCII);

    private static Map<String,Charset> names(Charset... charsets) {
        Map<String,Charset> result=new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (Charset charset:charsets) if (charset!=null) {
            result.put(charset.name(),charset);
            for (String alias:charset.aliases()) result.put(alias,charset);
        }
        return result;
    }

    // A reduced runtime can omit either legacy decoder. Never consult a
    // service provider using a name taken directly from an input document.
    private static final class Legacy {
        static final Map<String,Charset> KOREAN=names(optional("EUC-KR"),optional("MS949"));
        private static Charset optional(String name) {
            try { return Charset.forName(name); }
            catch (UnsupportedCharsetException | java.util.ServiceConfigurationError unavailable) { return null; }
        }
    }

    public static Charset encoding(String name) {
        if (name==null || name.isEmpty() || name.length()>128) throw new io.utililabs.jsm.internal.InputSnapshot.InvalidInput("ENCODING_UNSUPPORTED");
        for (int i=0;i<name.length();i++) if (name.charAt(i)>127) throw new io.utililabs.jsm.internal.InputSnapshot.InvalidInput("ENCODING_UNSUPPORTED");
        Charset found=STANDARD.get(name);
        if (found==null) found=Legacy.KOREAN.get(name);
        if (found==null) throw new io.utililabs.jsm.internal.InputSnapshot.InvalidInput("ENCODING_UNSUPPORTED");
        return found;
    }

    private enum Mark {
        NONE(null,0), UTF8(StandardCharsets.UTF_8,3),
        LE(StandardCharsets.UTF_16LE,2), BE(StandardCharsets.UTF_16BE,2);

        final Charset charset;
        final int size;
        Mark(Charset charset,int size) { this.charset=charset; this.size=size; }

        static Mark read(byte[] bytes) {
            if (bytes==null) throw new IllegalArgumentException("FILE_INPUT_REQUIRED");
            if (begins(bytes,0xff,0xfe,0,0) || begins(bytes,0,0,0xfe,0xff))
                throw new io.utililabs.jsm.internal.InputSnapshot.InvalidInput("ENCODING_UNSUPPORTED");
            if (begins(bytes,0xef,0xbb,0xbf)) return UTF8;
            if (begins(bytes,0xff,0xfe)) return LE;
            if (begins(bytes,0xfe,0xff)) return BE;
            return NONE;
        }

        Charset xmlLayout(byte[] bytes) {
            if (this!=NONE) return charset;
            if (bytes.length>=2) {
                if (bytes[0]==0 && openingByte(bytes[1])) return StandardCharsets.UTF_16BE;
                if (bytes[1]==0 && openingByte(bytes[0])) return StandardCharsets.UTF_16LE;
            }
            return null;
        }

        private static boolean openingByte(byte value) {
            return value=='<' || value==' ' || value=='\r' || value=='\n' || value=='\t';
        }

        String head(byte[] bytes,Charset layout) {
            return new String(bytes,size,Math.min(4096,bytes.length-size),
                    layout==null ? StandardCharsets.ISO_8859_1 : layout);
        }
    }

    /** Sniff the structural opening without first decoding a legacy XML payload as UTF-8. */
    public static boolean xmlOpening(byte[] bytes,Charset explicit) {
        return xmlOpening(bytes,explicit,null);
    }

    public static boolean xmlOpening(byte[] bytes,Charset explicit,java.util.function.BooleanSupplier cancelled) {
        Mark mark=Mark.read(bytes);
        Charset layout=mark.xmlLayout(bytes);
        if (layout==null && explicit!=null) layout=encoding(explicit.name());
        boolean little=StandardCharsets.UTF_16LE.equals(layout);
        int width=little || StandardCharsets.UTF_16BE.equals(layout) || StandardCharsets.UTF_16.equals(layout)?2:1;
        int low=width==2 && !little?1:0;
        // A long whitespace prefix must not hide a mapper. For ordinary files
        // this path returns after the first byte, without a decoded head copy.
        for (int i=mark.size;i<=bytes.length-width;i+=width) {
            if (((i-mark.size)&8191)==0) checkCancellation(cancelled);
            if (width==2 && bytes[i+1-low]!=0) return false;
            int c=bytes[i+low]&255;
            if (c==' ' || c=='\t' || c=='\r' || c=='\n') continue;
            if (c!='<') return false;
            String head=new String(bytes,i,Math.min(24,bytes.length-i),
                    layout==null?StandardCharsets.UTF_8:layout);
            // A processing instruction can legally precede an extensionless
            // mapper. Do not classify arbitrary <?...?> fragments as XML:
            // require a subsequent opening and never interpret the payload.
            if (head.startsWith("<?") && !head.startsWith("<?xml")) {
                if (head.length()<3 || !(Character.isLetter(head.codePointAt(2)) || head.charAt(2)=='_'))
                    return false;
                boolean question=false;
                for (i+=2*width;i<=bytes.length-width;i+=width) {
                    if (((i-mark.size)&8191)==0) checkCancellation(cancelled);
                    int unit=bytes[i+low]&255;
                    if (width==2) unit|=(bytes[i+1-low]&255)<<8;
                    if (unit==0) return false;
                    if (question && unit=='>') break;
                    question=unit=='?';
                }
                if (i>bytes.length-width) return false;
                continue;
            }
            return head.startsWith("<?xml") || head.startsWith("<!DOCTYPE") || head.startsWith("<!--") ||
                    head.length()>1 && (Character.isLetter(head.codePointAt(1)) || head.charAt(1)=='_');
        }
        return false;
    }

    public static SourceDocument decodeXml(byte[] input, Charset explicit) throws CharacterCodingException {
        Mark mark=Mark.read(input);
        Charset layout=mark.xmlLayout(input);
        String head=mark.head(input,layout);
        Charset declaration = null;
        if (head.startsWith("<?xml") && head.length() > 5 && Character.isWhitespace(head.charAt(5))) {
            int end = head.indexOf("?>");
            if (end < 0) throw new IllegalArgumentException("XML_DECLARATION_LIMIT");
            Matcher name = XML_ENCODING.matcher(head.substring(5,end));
            if (name.find()) {
                String label=name.group(2);
                if (name.find()) throw new IllegalArgumentException("XML_ENCODING_CONFLICT");
                try { declaration = encoding(label); }
                catch (IllegalArgumentException ex) {
                    throw new IllegalArgumentException("XML_ENCODING_UNSUPPORTED");
                }
            }
        }
        Charset encoding = explicit != null ? explicit : layout != null ? layout : declaration;
        if (mark==Mark.NONE && layout!=null && declaration==null && explicit==null)
            throw new IllegalArgumentException("XML_ENCODING_REQUIRED");
        if (layout==null && head.startsWith("<?xml") && encoding!=null && encoding.name().startsWith("UTF-16"))
            throw new IllegalArgumentException("XML_ENCODING_CONFLICT");
        if (!compatible(encoding,layout) || !compatible(encoding,declaration) || !compatible(layout,declaration)) {
            throw new IllegalArgumentException("XML_ENCODING_CONFLICT");
        }
        if (StandardCharsets.UTF_16.equals(encoding) && layout != null) encoding = layout;
        return decode(input,encoding);
    }

    private static boolean compatible(Charset a, Charset b) {
        return a == null || b == null || a.equals(b) ||
                (a.equals(StandardCharsets.UTF_16) && (b.equals(StandardCharsets.UTF_16LE) || b.equals(StandardCharsets.UTF_16BE))) ||
                (b.equals(StandardCharsets.UTF_16) && (a.equals(StandardCharsets.UTF_16LE) || a.equals(StandardCharsets.UTF_16BE)));
    }

    /** Coordinates only. Do not retain the decoded prefix or invalid bytes. */
    public static final class InvalidEncoding extends CharacterCodingException {
        private static final long serialVersionUID=1L;
        public final int byteOffset,line,column;
        private InvalidEncoding(int byteOffset,CharBuffer prefix) {
            this.byteOffset=byteOffset;
            int[] point=Span.advance(prefix,0,prefix.remaining(),1,1);
            line=point[0];
            column=point[1];
        }
    }

    private SourceDocument(byte[] bytes, int bom, Charset charset) throws CharacterCodingException {
        this.bytes = bytes;
        this.bom = bom;
        this.charset = charset;
        ByteBuffer input=ByteBuffer.wrap(bytes,bom,bytes.length-bom);
        CharsetDecoder decoder=charset.newDecoder();
        // All admitted encodings produce at most one UTF-16 unit per byte,
        // or per complete two-byte code unit for explicit UTF-16 byte order.
        boolean wide=charset.equals(StandardCharsets.UTF_16LE) || charset.equals(StandardCharsets.UTF_16BE);
        int units=wide?(input.remaining()+1)/2:input.remaining();
        CharBuffer output=CharBuffer.allocate(Math.min(units,FileInput.bufferCapacity()/Character.BYTES));
        CoderResult status=decoder.decode(input,output,true);
        if (status.isUnderflow()) status=decoder.flush(output);
        output.flip();
        if (status.isError()) throw new InvalidEncoding(input.position(),output);
        if (status.isOverflow()) throw new io.utililabs.jsm.internal.InputSnapshot.InvalidInput("INPUT_MEMORY_LIMIT");
        if (!status.isUnderflow() || input.hasRemaining()) throw new IllegalStateException("DECODER_CAPACITY_INVALID");
        this.text=output.toString();
    }

    public static SourceDocument decode(byte[] input, Charset declared) throws CharacterCodingException {
        if (input==null) throw new IllegalArgumentException("FILE_INPUT_REQUIRED");
        if (!FileInput.fitsBuffer(input.length))
            throw new io.utililabs.jsm.internal.InputSnapshot.InvalidInput("INPUT_MEMORY_LIMIT");
        byte[] bytes = input.clone();
        Mark mark=Mark.read(bytes);
        Charset marked=mark.charset;
        if (!compatible(marked,declared)) {
            throw new IllegalArgumentException("ENCODING_BOM_CONFLICT");
        }
        Charset actual = marked != null ? marked : declared != null ? declared : StandardCharsets.UTF_8;
        actual=actual==StandardCharsets.UTF_8?actual:encoding(actual.name());
        if (actual==StandardCharsets.UTF_16)
            throw new io.utililabs.jsm.internal.InputSnapshot.InvalidInput("ENCODING_UNSUPPORTED");
        return new SourceDocument(bytes, mark.size, actual);
    }

    private static boolean begins(byte[] bytes, int... prefix) {
        if (bytes.length < prefix.length) return false;
        for (int i = 0; i < prefix.length; i++) {
            if ((bytes[i] & 255) != prefix[i]) return false;
        }
        return true;
    }

    /** Validate the entire edit set before returning a candidate. No file access. */
    public byte[] patch(List<TextEdit> edits) throws CharacterCodingException {
        return prepare(edits).materialize();
    }

    public static class PatchRejected extends IllegalArgumentException {
        private static final long serialVersionUID=1L;
        private PatchRejected(String code) { super(code); }
    }

    public static final class PatchLimit extends PatchRejected {
        private static final long serialVersionUID=1L;
        private PatchLimit() { super("PATCH_SIZE_LIMIT"); }
    }

    private static void checkCancellation(java.util.function.BooleanSupplier cancelled) {
        if (Thread.currentThread().isInterrupted() || cancelled!=null && cancelled.getAsBoolean())
            throw new java.util.concurrent.CancellationException();
    }

    /** A checked byte plan. Static analysis never allocates the full output file. */
    public final class Patch {
        public final List<Span> ranges;
        private final transient ByteBuffer[] replacements;
        private final int size;

        private Patch(List<TextEdit> edits,java.util.function.BooleanSupplier cancelled) throws CharacterCodingException {
            ranges=byteRanges(edits,cancelled);
            replacements=new ByteBuffer[ranges.size()];
            if (ranges.isEmpty()) {
                if (bytes.length>FileInput.MAX_BYTES) throw new PatchLimit();
                size=bytes.length;
                return;
            }
            long length=bytes.length;
            for (Span range:ranges) length-=range.end-range.start;
            CharsetEncoder encoder=charset.newEncoder();
            CharsetDecoder decoder=charset.newDecoder();
            CharBuffer scratch=CharBuffer.allocate(2048);
            int capacity=Math.min(FileInput.MAX_BYTES,FileInput.bufferCapacity());
            if (length>capacity) throw new PatchRejected("PATCH_MEMORY_LIMIT");
            for (int i=0;i<ranges.size();i++) {
                if ((i & 255)==0) checkCancellation(cancelled);
                String value=edits.get(i).replacement;
                if (length+value.length()>FileInput.MAX_BYTES) throw new PatchLimit();
                // CharsetEncoder.encode(CharBuffer) grows its buffer without
                // knowing the patch budget. Bound allocation before encoding.
                int remaining=capacity-(int)length;
                if (value.length()>remaining) throw new PatchRejected("PATCH_MEMORY_LIMIT");
                int limit=(int)Math.min(remaining,Math.ceil((double)encoder.maxBytesPerChar()*value.length()));
                // SQL tokens are usually ASCII. Retain one byte per unit in
                // variable-width encodings until a wider code point is seen.
                int initial=charset.equals(StandardCharsets.UTF_16LE) || charset.equals(StandardCharsets.UTF_16BE)?
                        limit:Math.min(limit,value.length());
                ByteBuffer encoded=ByteBuffer.allocate(initial);
                CharBuffer chars=CharBuffer.wrap(value);
                encoder.reset();
                CoderResult status=encoder.encode(chars,encoded,true);
                if (status.isOverflow() && initial<limit) {
                    checkCancellation(cancelled);
                    int wider=(int)Math.min(limit,encoded.position()+Math.ceil((double)encoder.maxBytesPerChar()*chars.remaining()));
                    ByteBuffer expanded=ByteBuffer.allocate(wider);
                    encoded.flip();
                    expanded.put(encoded);
                    encoded=expanded;
                    status=encoder.encode(chars,encoded,true);
                }
                if (status.isUnderflow()) status=encoder.flush(encoded);
                if (status.isError()) status.throwException();
                if (status.isOverflow()) {
                    if (capacity==FileInput.MAX_BYTES) throw new PatchLimit();
                    throw new PatchRejected("PATCH_MEMORY_LIMIT");
                }
                encoded.flip();
                try { compare(decoder,scratch,encoded.duplicate(),value,0,value.length(),
                        value.length()>scratch.capacity()?cancelled:null); }
                catch (PatchRejected invalid) { throw new CharacterCodingException(); }
                length+=encoded.remaining();
                replacements[i]=encoded;
            }
            if (!FileInput.fitsBuffer(length)) throw new PatchRejected("PATCH_MEMORY_LIMIT");
            size=(int)length;
            // Deleting a prefix can expose a byte order mark, even across edits.
            // Only the first four output bytes can affect encoding detection.
            if (!ranges.isEmpty() && ranges.get(0).start<4) {
                ByteBuffer prefix=ByteBuffer.allocate(Math.min(4,size));
                write(prefix,cancelled);
                try {
                    if (Mark.read(prefix.array()).size==bom) return;
                } catch (IllegalArgumentException unsupportedMark) {
                    // The edit would make the file appear to be UTF-32.
                }
                throw new PatchRejected("ENCODING_BOM_CHANGED");
            }
        }

        /** Replay the byte plan against independently supplied character edits.
         * Decode bounded segments, so a bad byte boundary cannot borrow bytes
         * from its neighbour and verification never needs a second whole file. */
        public void verify(List<TextEdit> expected,java.util.function.BooleanSupplier cancelled) {
            if (ranges==null) throw new PatchRejected("PATCH_EVIDENCE_MISMATCH");
            verifySnapshot(snapshot(expected,cancelled,ranges.size(),"PATCH_EVIDENCE_MISMATCH"),cancelled);
        }

        private void verifySnapshot(List<TextEdit> expected,java.util.function.BooleanSupplier cancelled) {
            checkCancellation(cancelled);
            if (replacements==null || ranges==null || expected.size()!=ranges.size() || replacements.length!=ranges.size())
                throw new PatchRejected("PATCH_EVIDENCE_MISMATCH");
            if (ranges.isEmpty()) return;
            CharsetDecoder decoder=charset.newDecoder();
            CharBuffer scratch=CharBuffer.allocate(4096);
            int character=0,offset=bom,index=0;
            long total=bom;
            TextEdit previous=null;
            for (Object raw:expected) {
                if (!(raw instanceof TextEdit) || index>=ranges.size())
                    throw new PatchRejected("PATCH_EVIDENCE_MISMATCH");
                TextEdit edit=(TextEdit)raw;
                if (!edit.followsEdit(previous) || !edit.matchesSource(text) || edit.range.start<character)
                    throw new PatchRejected("PATCH_EVIDENCE_MISMATCH");
                previous=edit;
                Span bytesOfEdit=ranges.get(index);
                if (bytesOfEdit.start<offset || bytesOfEdit.end>bytes.length)
                    throw new PatchRejected("PATCH_COORDINATE_MISMATCH");
                int gap=bytesOfEdit.start-offset;
                compare(decoder,scratch,ByteBuffer.wrap(bytes,offset,gap),text,character,edit.range.start,cancelled);
                compare(decoder,scratch,ByteBuffer.wrap(bytes,bytesOfEdit.start,bytesOfEdit.end-bytesOfEdit.start),
                        edit.original,0,edit.original.length(),cancelled);
                ByteBuffer replacement=replacements[index++].duplicate();
                total+=gap+replacement.remaining();
                compare(decoder,scratch,replacement,edit.replacement,0,edit.replacement.length(),cancelled);
                character=edit.range.end;
                offset=bytesOfEdit.end;
            }
            if (index!=ranges.size() || total+bytes.length-offset!=size)
                throw new PatchRejected("PATCH_BYTE_MISMATCH");
            compare(decoder,scratch,ByteBuffer.wrap(bytes,offset,bytes.length-offset),text,character,text.length(),cancelled);
        }

        private void compare(CharsetDecoder decoder,CharBuffer scratch,ByteBuffer input,String expected,
                             int begin,int end,java.util.function.BooleanSupplier cancelled) {
            int position=begin;
            decoder.reset();
            do {
                checkCancellation(cancelled);
                scratch.clear();
                CoderResult result=decoder.decode(input,scratch,true);
                if (result.isError()) throw new PatchRejected("PATCH_COORDINATE_MISMATCH");
                int count=scratch.position();
                if (count>end-position || result.isOverflow() && count==0)
                    throw new PatchRejected("PATCH_BYTE_MISMATCH");
                scratch.flip();
                if (!scratch.equals(CharBuffer.wrap(expected,position,position+count)))
                    throw new PatchRejected("PATCH_BYTE_MISMATCH");
                position+=count;
                if (result.isUnderflow()) break;
            } while (true);
            if (input.hasRemaining() || position!=end)
                throw new PatchRejected("PATCH_BYTE_MISMATCH");
        }

        public byte[] materialize() { return materialize(null); }

        public byte[] materialize(java.util.function.BooleanSupplier cancelled) {
            checkCancellation(cancelled);
            if (replacements==null) throw new IllegalStateException("PATCH_SOURCE_CONFLICT");
            ByteBuffer out=ByteBuffer.allocate(size);
            write(out,cancelled);
            if (out.hasRemaining()) throw new IllegalStateException("PATCH_SIZE_MISMATCH");
            byte[] result=out.array();
            if (!matches(result,cancelled)) throw new PatchRejected("PATCH_BYTE_MISMATCH");
            return result;
        }

        /** Verify an independently supplied candidate from the tail. Offsets are
         * original byte positions, including the BOM. No second output is built. */
        public boolean matches(byte[] candidate) { return matches(candidate,null); }

        private boolean matches(byte[] candidate,java.util.function.BooleanSupplier cancelled) {
            checkCancellation(cancelled);
            if (candidate==null || replacements==null || candidate.length!=size) return false;
            int sourceEnd=bytes.length,targetEnd=candidate.length;
            for (int i=ranges.size()-1;i>=0;i--) {
                if ((i&255)==0) checkCancellation(cancelled);
                Span range=ranges.get(i);
                int unchanged=sourceEnd-range.end;
                targetEnd-=unchanged;
                if (targetEnd<0 || !ByteBuffer.wrap(candidate,targetEnd,unchanged)
                        .equals(ByteBuffer.wrap(bytes,range.end,unchanged))) return false;
                ByteBuffer expected=replacements[i];
                targetEnd-=expected.remaining();
                if (targetEnd<0 || !expected.equals(ByteBuffer.wrap(candidate,targetEnd,expected.remaining()))) return false;
                sourceEnd=range.start;
            }
            return sourceEnd==targetEnd && ByteBuffer.wrap(bytes,0,sourceEnd).equals(ByteBuffer.wrap(candidate,0,targetEnd));
        }

        private void write(ByteBuffer out,java.util.function.BooleanSupplier cancelled) {
            int prior=0;
            for (int i=0;i<ranges.size() && out.hasRemaining();i++) {
                if ((i&255)==0) checkCancellation(cancelled);
                Span range=ranges.get(i);
                out.put(bytes,prior,Math.min(out.remaining(),range.start-prior));
                ByteBuffer value=replacements[i].duplicate();
                if (value.remaining()>out.remaining()) value.limit(value.position()+out.remaining());
                out.put(value);
                prior=range.end;
            }
            out.put(bytes,prior,Math.min(out.remaining(),bytes.length-prior));
        }
    }

    private void requireSource() {
        if (bytes==null || text==null || charset==null) throw new PatchRejected("PATCH_SOURCE_CONFLICT");
    }

    // The caller may reuse its list during progress/cancellation callbacks.
    // Retain one ordering for validation, encoding and dispatch to owning units.
    private List<TextEdit> snapshot(List<TextEdit> edits,java.util.function.BooleanSupplier cancelled) {
        requireSource();
        // At most one nonempty span per UTF-16 unit, plus a predecessor
        // and its dependent insertion at each boundary (including EOF).
        int maximum=(int)Math.min(Integer.MAX_VALUE,3L*text.length()+2);
        return snapshot(edits,cancelled,maximum,"PATCH_SOURCE_CONFLICT");
    }

    private List<TextEdit> snapshot(List<TextEdit> edits,java.util.function.BooleanSupplier cancelled,
                                    int maximum,String issue) {
        // Only poll the thread while reading caller-owned data. A callback
        // may clear or repopulate that list as soon as we invoke it.
        checkCancellation(null);
        List<TextEdit> copy=new java.util.ArrayList<>();
        try {
            io.utililabs.jsm.internal.InputSnapshot.visit(edits,maximum,issue,item->{
                if ((copy.size()&255)==0) {
                    checkCancellation(null);
                    // Include ranges, replacement buffers and reverse ordering.
                    if (!FileInput.fitsBuffer(160L*(copy.size()+1))) throw new PatchRejected("PATCH_MEMORY_LIMIT");
                }
                if (!(item instanceof TextEdit) || ((TextEdit)item).range==null) throw new PatchRejected(issue);
                copy.add((TextEdit)item);
            });
        } catch (io.utililabs.jsm.internal.InputSnapshot.InvalidInput changed) {
            throw new PatchRejected(issue);
        }
        checkCancellation(cancelled);
        return copy;
    }

    /** Decode once in physical order, then return byte spans in the owning units' order. */
    public List<Span> planRanges(List<TextEdit> edits,java.util.function.BooleanSupplier verification) throws CharacterCodingException {
        return planRanges(edits,verification,verification!=null);
    }

    public List<Span> planRanges(List<TextEdit> edits,java.util.function.BooleanSupplier cancelled,boolean replay)
            throws CharacterCodingException {
        edits=snapshot(edits,cancelled);
        boolean ordered=true;
        TextEdit previous=null;
        for (TextEdit edit:edits) {
            if (previous!=null && TextEdit.ORDER.compare(previous,edit)>0) { ordered=false; break; }
            previous=edit;
        }
        List<TextEdit> physical=edits;
        if (!ordered) {
            physical=new java.util.ArrayList<>(edits);
            int[] comparisons={0};
            physical.sort((a,b)->{
                if ((comparisons[0]++&4095)==0) checkCancellation(cancelled);
                return TextEdit.ORDER.compare(a,b);
            });
        }
        Patch patch=new Patch(physical,cancelled);
        if (replay) patch.verifySnapshot(physical,cancelled);
        checkCancellation(cancelled);
        if (ordered) return patch.ranges;
        java.util.Map<TextEdit,Span> spans=new java.util.IdentityHashMap<>();
        for (int i=0;i<physical.size();i++) {
            if ((i&1023)==0) checkCancellation(cancelled);
            spans.put(physical.get(i),patch.ranges.get(i));
        }
        List<Span> result=new java.util.ArrayList<>(edits.size());
        for (TextEdit edit:edits) {
            if ((result.size()&1023)==0) checkCancellation(cancelled);
            result.add(spans.get(edit));
        }
        return java.util.Collections.unmodifiableList(result);
    }

    public Patch prepare(List<TextEdit> edits) throws CharacterCodingException {
        return prepare(edits,null);
    }

    public Patch prepare(List<TextEdit> edits,java.util.function.BooleanSupplier cancelled) throws CharacterCodingException {
        return new Patch(snapshot(edits,cancelled),cancelled);
    }

    /** Positions include any original BOM. Each range is found from the original byte stream. */
    public List<Span> byteRanges(List<TextEdit> edits) throws CharacterCodingException {
        return byteRanges(snapshot(edits,null),null);
    }

    private List<Span> byteRanges(List<TextEdit> edits,java.util.function.BooleanSupplier cancelled)
            throws CharacterCodingException {
        if (edits==null) throw new PatchRejected("PATCH_SOURCE_CONFLICT");
        requireSource();
        if (edits.isEmpty()) return java.util.Collections.emptyList();
        List<Span> ranges=new java.util.ArrayList<>(edits.size());
        ByteCursor coordinates=new ByteCursor(cancelled);
        TextEdit previous=null;
        for (TextEdit edit : edits) {
            if ((ranges.size() & 255)==0) checkCancellation(cancelled);
            if (edit==null) throw new PatchRejected("PATCH_SOURCE_CONFLICT");
            Span span = edit.range;
            if (!edit.followsEdit(previous) || !edit.matchesSource(text)) {
                throw new PatchRejected("PATCH_SOURCE_CONFLICT");
            }
            ranges.add(coordinates.range(span));
            previous=edit;
        }
        return java.util.Collections.unmodifiableList(ranges);
    }

    /** One pass over original bytes for ordered, non-overlapping physical spans.
     * Each consumer owns its decoder. Offsets include the original BOM. */
    public ByteCursor byteCursor() {
        requireSource();
        return new ByteCursor(null);
    }

    public final class ByteCursor {
        // Decoder validation already ran on the immutable input. UTF-16 uses
        // exactly two bytes per Java code unit, including surrogate pairs.
        private final int width=charset.equals(StandardCharsets.UTF_16LE) || charset.equals(StandardCharsets.UTF_16BE)?2:
                charset.equals(StandardCharsets.ISO_8859_1) || charset.equals(StandardCharsets.US_ASCII) ||
                charset.equals(StandardCharsets.UTF_8) && bytes.length-bom==text.length()?1:0;
        private final ByteBuffer input=width==0?ByteBuffer.wrap(bytes,bom,bytes.length-bom):null;
        private final CharsetDecoder decoder=width==0?charset.newDecoder():null;
        private final CharBuffer buffer=width==0?CharBuffer.allocate(2048):null;
        private int end;

        private final java.util.function.BooleanSupplier cancelled;
        private ByteCursor(java.util.function.BooleanSupplier cancelled) { this.cancelled=cancelled; }

        public Span range(Span span) throws CharacterCodingException {
            if (span==null || span.start<end || !Span.scalarRange(text,span.start,span.end))
                throw new PatchRejected("PATCH_SOURCE_CONFLICT");
            int begin,finish;
            if (width!=0) {
                begin=bom+span.start*width;
                finish=bom+span.end*width;
            } else {
                advance(input,decoder,buffer,span.start-end,cancelled);
                begin=input.position();
                advance(input,decoder,buffer,span.end-span.start,cancelled);
                finish=input.position();
            }
            end=span.end;
            return new Span(begin,finish);
        }
    }

    private static void advance(ByteBuffer bytes, CharsetDecoder decoder, CharBuffer scratch, int units,
                                java.util.function.BooleanSupplier cancelled) throws CharacterCodingException {
        while (units > 0) {
            checkCancellation(cancelled);
            scratch.clear();
            scratch.limit(Math.min(scratch.capacity(), units));
            CoderResult result = decoder.decode(bytes, scratch, false);
            if (result.isError()) result.throwException();
            if (scratch.position() == 0) throw new IllegalArgumentException("PATCH_SPLIT_CODEPOINT");
            units -= scratch.position();
        }
    }
}
