package io.utililabs.jsm.sql;

import com.google.gson.*;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The closed JSON values on which the native path forms can be compared. */
final class JsonPath {
    enum State { SQL_NULL, JSON_NULL, MISSING, STRING, INTEGER, DECIMAL, BOOLEAN }

    private static final Pattern MEMBER=Pattern.compile("[A-Za-z_][A-Za-z_0-9]{0,63}");
    // Static fields must also be safe as unescaped SQL text literals.
    private static final Pattern FIELD=Pattern.compile("[A-Za-z_0-9][A-Za-z_0-9 .-]{0,63}");
    private static final Pattern INDEX=Pattern.compile("0|[1-9][0-9]{0,8}");
    private static final Pattern STEP=Pattern.compile("\\.("+MEMBER+")|\\[("+INDEX+")\\]|\\.\"("+FIELD+")\"");
    private static final Pattern FROM_END=Pattern.compile("-[1-9][0-9]{0,8}");

    static boolean fromEnd(String field) {
        return field!=null && FROM_END.matcher(field).matches();
    }
    private static final Pattern NUMERIC_KEY=Pattern.compile("[0-9]{1,64}");
    private static final Pattern NUMBER=Pattern.compile("-?[0-9]{1,18}(?:\\.[0-9]{1,18})?");

    static boolean member(String value) { return value!=null && MEMBER.matcher(value).matches(); }

    static boolean field(String value) { return value!=null && FIELD.matcher(value).matches(); }

    static String selector(String field) {
        return member(field)?"."+field:".\""+field+"\"";
    }

    static String presenceKey(String path,int at) throws SqlProblem {
        List<String> fields=new ArrayList<>();
        walk(null,path,true,fields,at,null);
        // The path delimiter, not the spelling of its value, distinguishes
        // a quoted numeric object key from a root array index.
        return fields.size()==1 && path.startsWith("$.")?fields.get(0):path;
    }

    final String nativePath;
    final List<String> fields;
    final State state;
    final String value;
    private final String document;
    private final int ordinal;
    boolean bound() { return ordinal>0; }

    private JsonPath(String document,int ordinal,String nativePath,List<String> fields,State state,String value) {
        this.ordinal=ordinal;
        this.document=document; this.nativePath=nativePath; this.fields=Collections.unmodifiableList(fields);
        this.state=state; this.value=value;
    }

    // Canonical selectors retain the role inferred from the document.
    // PostgreSQL's text segment alone cannot distinguish [0] from ."0".
    String segment(int index,int at) throws SqlProblem {
        if (index<0 || index>=fields.size()) throw new SqlProblem("JSON_PATH_CONTRACT_REQUIRED",at);
        Matcher steps=STEP.matcher(nativePath);
        int next=1;
        for (int i=0;i<=index;i++) {
            if (!steps.region(next,nativePath.length()).lookingAt()) throw new SqlProblem("JSON_PATH_CONTRACT_REQUIRED",at);
            next=steps.end();
        }
        return steps.group();
    }

    JsonPath nullDocument() {
        return new JsonPath(null,ordinal,nativePath,fields,State.SQL_NULL,null);
    }

    static JsonPath read(String document,int ordinal,List<String> paths,boolean postgres,int maxDepth,int at) throws SqlProblem {
        return read(document,ordinal,paths,postgres,maxDepth,at,new HashMap<>());
    }

    static JsonPath read(String document,int ordinal,List<String> paths,boolean postgres,int maxDepth,int at,
                         Map<String,JsonElement> parsed) throws SqlProblem {
        if (paths==null || paths.isEmpty() || paths.size()>(postgres?16:1))
            throw new SqlProblem("JSON_PATH_CONTRACT_REQUIRED",at);
        for (String segment:paths) if (segment==null) throw new SqlProblem("JSON_PATH_CONTRACT_REQUIRED",at);
        JsonElement resolved=parsed.get(document);
        if (document!=null && resolved==null) {
            resolved=parse(document,Math.min(maxDepth,32),at);
            parsed.put(document,resolved);
        }
        List<String> fields=new ArrayList<>();
        StringBuilder nativePath=new StringBuilder();
        if (postgres) {
            nativePath.append("$");
            for (int i=0;i<paths.size();i++) {
                String field=paths.get(i);
                // PostgreSQL decides the role of each text segment from the
                // current container. A null-only bind has no such witness.
                if (document==null && NUMERIC_KEY.matcher(field).matches())
                    throw new SqlProblem("JSON_PATH_CONTAINER_REQUIRED",at);
                boolean array=resolved!=null && resolved.isJsonArray();
                // PostgreSQL jsonb_get_element counts negative indices from
                // the current array, including when nested under another index.
                // A member named "-1" is never an array witness.
                if (fromEnd(field)) {
                    if (!array) throw new SqlProblem("JSON_PATH_CONTAINER_REQUIRED",at);
                    int absolute=resolved.getAsJsonArray().size()+Integer.parseInt(field);
                    if (absolute<0) throw new SqlProblem("JSON_PATH_CONTRACT_REQUIRED",at);
                    field=Integer.toString(absolute);
                }
                if (array && !INDEX.matcher(field).matches() || !array && !field(field))
                    throw new SqlProblem("JSON_PATH_CONTRACT_REQUIRED",at);
                nativePath.append(array?"["+field+"]":selector(field));
                fields.add(field);
                resolved=step(resolved,field,array,document==null,i+1==paths.size(),at);
            }
        } else {
            String path=paths.get(0);
            resolved=walk(resolved,path,document==null,fields,at,nativePath);
        }
        if (resolved==null) return new JsonPath(document,ordinal,nativePath.toString(),fields,
                document==null?State.SQL_NULL:State.MISSING,null);
        if (resolved.isJsonNull()) return new JsonPath(document,ordinal,nativePath.toString(),fields,State.JSON_NULL,null);
        if (!resolved.isJsonPrimitive()) throw new SqlProblem("JSON_SCALAR_TYPE_REQUIRED",at);
        JsonPrimitive primitive=resolved.getAsJsonPrimitive();
        if (primitive.isBoolean())
            return new JsonPath(document,ordinal,nativePath.toString(),fields,State.BOOLEAN,primitive.getAsString());
        if (primitive.isNumber()) {
            java.math.BigDecimal number=primitive.getAsBigDecimal();
            if (number.signum()==0 && primitive.getAsString().startsWith("-"))
                throw new SqlProblem("JSON_NUMBER_FORMAT_REQUIRED",at);
            return new JsonPath(document,ordinal,nativePath.toString(),fields,
                    number.scale()==0?State.INTEGER:State.DECIMAL,number.toPlainString());
        }
        String value=resolved.getAsString();
        if (value.isEmpty() || value.length()>64 || !value.matches("[ -~]+"))
            throw new SqlProblem("JSON_CHARACTER_CONTRACT_REQUIRED",at);
        return new JsonPath(document,ordinal,nativePath.toString(),fields,State.STRING,value);
    }

    static boolean present(JsonElement root,String path,int at) throws SqlProblem {
        // JsonNull and containers are values. Only an absent member has no element.
        return walk(root,path,false,new ArrayList<>(),at,null)!=null;
    }

    private static JsonElement walk(JsonElement resolved,String path,boolean sqlNull,List<String> fields,int at,StringBuilder canonical)
            throws SqlProblem {
        if (path==null || !path.startsWith("$") || path.length()<2) throw new SqlProblem("JSON_PATH_CONTRACT_REQUIRED",at);
        if (canonical!=null) canonical.append('$');
        Matcher tokens=STEP.matcher(path);
        int next=1;
        while (next<path.length()) {
            if (fields.size()==16 || !tokens.region(next,path.length()).lookingAt())
                throw new SqlProblem("JSON_PATH_CONTRACT_REQUIRED",at);
            boolean array=tokens.group(2)!=null;
            String field=array?tokens.group(2):tokens.group(1)!=null?tokens.group(1):tokens.group(3);
            if (canonical!=null) canonical.append(array?"["+field+"]":selector(field));
            if (sqlNull && canonical!=null && array) throw new SqlProblem("JSON_PATH_CONTAINER_REQUIRED",at);
            fields.add(field);
            next=tokens.end();
            resolved=step(resolved,field,array,sqlNull,next==path.length(),at);
        }
        return resolved;
    }

    private static JsonElement step(JsonElement current,String field,boolean array,boolean sqlNull,boolean last,int at) throws SqlProblem {
        if (sqlNull) return null;
        if (current==null || (array?!current.isJsonArray():!current.isJsonObject()))
            throw new SqlProblem("JSON_PATH_CONTAINER_REQUIRED",at);
        JsonElement result;
        if (array) {
            if (field==null || !INDEX.matcher(field).matches()) throw new SqlProblem("JSON_PATH_CONTRACT_REQUIRED",at);
            int index=Integer.parseInt(field);
            JsonArray values=current.getAsJsonArray();
            result=index>=values.size()?null:values.get(index);
        } else result=current.getAsJsonObject().get(field);
        if (result==null && !last) throw new SqlProblem("JSON_PATH_CONTAINER_REQUIRED",at);
        return result;
    }

    static JsonElement container(String document,int maxDepth,int at) throws SqlProblem {
        JsonElement root=parse(document,Math.min(maxDepth,32),at);
        if (root==null || !root.isJsonObject() && !root.isJsonArray())
            throw new SqlProblem("JSON_PATH_CONTAINER_REQUIRED",at);
        return root;
    }

    private static JsonElement parse(String document,int maxDepth,int at) throws SqlProblem {
        return StrictJson.parse(document,maxDepth,at,NUMBER);
    }

    @Override public boolean equals(Object other) {
        if (!(other instanceof JsonPath)) return false;
        JsonPath path=(JsonPath)other;
        return ordinal==path.ordinal && Objects.equals(document,path.document) && nativePath.equals(path.nativePath) && state==path.state &&
                Objects.equals(value,path.value);
    }

    @Override public int hashCode() { return Objects.hash(document,ordinal,nativePath,state,value); }
}
