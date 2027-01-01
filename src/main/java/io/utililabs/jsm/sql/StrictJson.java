package io.utililabs.jsm.sql;

import io.utililabs.jsm.internal.InputSnapshot.InvalidInput;
import io.utililabs.jsm.source.FileInput;

import com.google.gson.*;
import com.google.gson.stream.JsonReader;
import java.io.*;
import java.math.BigDecimal;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.regex.Pattern;

/** Shared reader for query literals, replay evidence and fixture manifests. */
public final class StrictJson {
    // Independent of nesting depth: a flat array of tiny values can expand
    // into millions of allocated nodes long before reaching a file byte limit.
    // A flat document also retains its parent arrays, keys and object maps.
    static final int MAX_VALUES=(int)Math.min(1<<20,Runtime.getRuntime().maxMemory()/512L);
    private StrictJson() {}

    /** Bound trusted serializer output by the same budgets as the replay reader.
     * No second tree, decoded copy or additional pass over the input is needed. */
    public static OutputStream replayOutput(OutputStream destination) {
        return replayOutput(destination,FileInput.MAX_BYTES,MAX_VALUES);
    }

    static OutputStream replayOutput(OutputStream destination,int bytes,int values) {
        return new FilterOutputStream(destination) {
            private int remaining=bytes,available=values-1;
            private boolean quoted,escape,first;
            private final byte[] single=new byte[1];

            @Override public void write(int b) throws IOException {
                single[0]=(byte)b;
                write(single,0,1);
            }

            @Override public void write(byte[] data,int offset,int length) throws IOException {
                if (offset<0 || length<0 || offset>data.length-length) throw new IndexOutOfBoundsException();
                if (length>remaining || !FileInput.fitsBuffer((long)bytes-remaining+length))
                    throw new IOException("REPLAY_DOCUMENT_LIMIT");
                // For valid UTF-8 JSON, each nonempty container adds one value
                // plus one per structural comma. Object names do not add nodes.
                for (int i=offset,end=offset+length;i<end;i++) {
                    int c=data[i];
                    if (quoted) {
                        if (escape) escape=false;
                        else if (c=='\\') escape=true;
                        else if (c=='"') quoted=false;
                        continue;
                    }
                    if (c<=' ') continue;
                    if (c==',' || first && c!=']' && c!='}') {
                        if (available--<=0) throw new IOException("REPLAY_DOCUMENT_LIMIT");
                    }
                    first=c=='[' || c=='{';
                    quoted=c=='"';
                }
                remaining-=length;
                out.write(data,offset,length);
            }
        };
    }

    public static JsonObject plan(byte[] bytes,java.util.function.BooleanSupplier cancelled) throws IOException {
        try {
            String text=io.utililabs.jsm.source.SourceDocument.decode(bytes,java.nio.charset.StandardCharsets.UTF_8).text;
            return object(text,cancelled);
        } catch (IllegalArgumentException | java.nio.charset.CharacterCodingException invalid) {
            boolean stopped="CANCELLED".equals(invalid.getMessage()) || Thread.currentThread().isInterrupted();
            if (stopped) throw new InterruptedIOException("CANCELLED");
            if ("JSON_DOCUMENT_VALUE_LIMIT".equals(invalid.getMessage())) throw new IOException(invalid.getMessage());
            throw new IOException("PLAN_FORMAT_INVALID");
        }
    }

    public static JsonObject object(String text,java.util.function.BooleanSupplier cancelled) {
        return SqlSyntax.scoped(()->object(text),cancelled);
    }

    public static JsonObject object(String text) {
        try {
            JsonElement value=parse(text,128,0,null);
            if (value.isJsonObject()) return value.getAsJsonObject();
        } catch (SqlProblem invalid) {
            throw new InvalidInput(invalid.getMessage());
        }
        throw new InvalidInput("JSON_DOCUMENT_REQUIRED");
    }

    static JsonElement parse(String document,int maxDepth,int at,Pattern numbers) throws SqlProblem {
        return parse(document,maxDepth,at,numbers,MAX_VALUES);
    }

    static JsonElement parse(String document,int maxDepth,int at,Pattern numbers,int maxValues) throws SqlProblem {
        if (document==null) throw new SqlProblem("JSON_DOCUMENT_REQUIRED",at);
        try (JsonReader reader=new JsonReader(SqlEngine.analysisReader(document))) {
            reader.setStrictness(Strictness.STRICT);
            if (maxDepth<1) throw new SqlProblem("JSON_DOCUMENT_DEPTH_LIMIT",at);
            reader.setNestingLimit(maxDepth==Integer.MAX_VALUE?maxDepth:maxDepth+1);
            JsonElement value=element(reader,maxDepth,at,numbers,Math.min(MAX_VALUES,maxValues));
            if (reader.peek()!=com.google.gson.stream.JsonToken.END_DOCUMENT)
                throw new SqlProblem("JSON_DOCUMENT_REQUIRED",at);
            return value;
        } catch (java.util.concurrent.CancellationException stopped) { throw new SqlProblem("CANCELLED",at); }
        catch (IOException | JsonParseException | IllegalStateException invalid) { throw new SqlProblem("JSON_DOCUMENT_REQUIRED",at); }
    }

    private static JsonElement element(JsonReader input,int maxDepth,int at,Pattern numbers,int remaining) throws IOException,SqlProblem {
        Deque<JsonElement> parents=new ArrayDeque<>();
        JsonElement root=null;
        int visited=0;
        do {
            if ((visited++ & 255)==0) SqlSyntax.checkpoint(at);
            JsonElement parent=parents.peek();
            if (parent!=null && !input.hasNext()) {
                if (parent.isJsonObject()) input.endObject(); else input.endArray();
                parents.pop();
                continue;
            }
            if (remaining--<=0) throw new SqlProblem("JSON_DOCUMENT_VALUE_LIMIT",at);
            if (parents.size()>=maxDepth) throw new SqlProblem("JSON_DOCUMENT_DEPTH_LIMIT",at);
            String key=null;
            if (parent!=null && parent.isJsonObject()) {
                key=unicode(input.nextName(),at);
                if (parent.getAsJsonObject().has(key)) throw new SqlProblem("JSON_DUPLICATE_KEY_REQUIRED",at);
            }
            JsonElement value;
            switch (input.peek()) {
                case BEGIN_OBJECT: input.beginObject(); value=new JsonObject(); parents.push(value); break;
                case BEGIN_ARRAY: input.beginArray(); value=new JsonArray(); parents.push(value); break;
                default: value=scalar(input,at,numbers);
            }
            if (parent==null) root=value;
            else if (key!=null) parent.getAsJsonObject().add(key,value);
            else parent.getAsJsonArray().add(value);
        } while (!parents.isEmpty());
        return root;
    }

    // Escaped surrogate halves can survive strict JSON parsing and be replaced
    // silently during UTF-8 encoding, changing document keys and evidence hashes.
    private static String unicode(String value,int at) throws SqlProblem {
        for (int i=0;i<value.length();i++) {
            if ((i & 4095)==4095) SqlSyntax.checkpoint(at);
            char c=value.charAt(i);
            if (!Character.isSurrogate(c)) continue;
            if (!Character.isHighSurrogate(c) || ++i==value.length() || !Character.isLowSurrogate(value.charAt(i)))
                throw new SqlProblem("JSON_UNICODE_REQUIRED",at);
        }
        return value;
    }

    private static JsonElement scalar(JsonReader input,int at,Pattern numbers) throws IOException,SqlProblem {
        switch (input.peek()) {
            case STRING: return new JsonPrimitive(unicode(input.nextString(),at));
            case BOOLEAN: return new JsonPrimitive(input.nextBoolean());
            case NULL: input.nextNull(); return JsonNull.INSTANCE;
            case NUMBER:
                if (numbers==null) return JsonParser.parseReader(input);
                String number=input.nextString();
                if (!numbers.matcher(number).matches()) throw new SqlProblem("JSON_NUMBER_DOMAIN_REQUIRED",at);
                BigDecimal decimal;
                try { decimal=new BigDecimal(number); }
                catch (NumberFormatException unsupported) { throw new SqlProblem("JSON_NUMBER_DOMAIN_REQUIRED",at); }
                // BigDecimal drops the sign of negative zero. Retain that lexeme for path evaluation.
                if (decimal.signum()==0 && number.startsWith("-")) return JsonParser.parseString(number);
                return new JsonPrimitive(decimal);
            default: throw new SqlProblem("JSON_DOCUMENT_REQUIRED",at);
        }
    }
}
