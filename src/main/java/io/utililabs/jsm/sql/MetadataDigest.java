package io.utililabs.jsm.sql;

import com.google.gson.*;
import io.utililabs.jsm.internal.InputSnapshot;
import java.nio.charset.StandardCharsets;
import io.utililabs.jsm.source.ContentHash;
import java.security.MessageDigest;
import java.util.*;

/** Hash only collected JDBC facts. Operator annotations belong to the full configuration hash. */
public final class MetadataDigest {
    private static final String INVALID="SCHEMA_SNAPSHOT_HASH_MISMATCH";
    private static final Gson JSON=new GsonBuilder().disableHtmlEscaping().create();
    private static final String[] SECTIONS={"tables","columns","primaryKeys","routines","arguments",
            "procedures","procedureArguments","incomplete","uniqueIndexes","foreignKeys"};
    private final MessageDigest hash=ContentHash.sha256();

    private MetadataDigest() {}

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException(INVALID);
    }

    public static String collected(Map<String,String> environment, List<Map<String,Object>> tables,
            List<Map<String,Object>> columns,List<Map<String,Object>> primaryKeys,
            List<Map<String,Object>> routines,List<Map<String,Object>> arguments,
            List<Map<String,Object>> procedures,List<Map<String,Object>> procedureArguments,Set<String> incomplete) {
        return collected(environment,tables,columns,primaryKeys,routines,arguments,procedures,procedureArguments,incomplete,null,null);
    }

    public static String collected(Map<String,String> environment, List<Map<String,Object>> tables,
            List<Map<String,Object>> columns,List<Map<String,Object>> primaryKeys,
            List<Map<String,Object>> routines,List<Map<String,Object>> arguments,
            List<Map<String,Object>> procedures,List<Map<String,Object>> procedureArguments,Set<String> incomplete,
            List<Map<String,Object>> uniqueIndexes,List<Map<String,Object>> foreignKeys) {
        if (environment==null || (uniqueIndexes==null)!=(foreignKeys==null)) throw invalid();
        MetadataDigest digest=new MetadataDigest();
        digest.fields(environment);
        List<Collection<?>> rows=Arrays.<Collection<?>>asList(tables,columns,primaryKeys,routines,arguments,
                procedures,procedureArguments,incomplete,uniqueIndexes,foreignKeys);
        int count=uniqueIndexes==null?SECTIONS.length-2:SECTIONS.length;
        for (int i=0;i<count;i++) {
            String section=SECTIONS[i];
            digest.line(section);
            boolean names="incomplete".equals(section);
            InputSnapshot.visit(rows.get(i),Integer.MAX_VALUE,INVALID,item->{
                if (names && item instanceof String) digest.line(JSON.toJson(item));
                else if (!names && item instanceof Map) digest.fields((Map<?,?>)item);
                else throw invalid();
            });
        }
        return digest.finish();
    }

    static String collected(JsonObject snapshot) {
        if (snapshot==null) throw invalid();
        MetadataDigest digest=new MetadataDigest();
        digest.row(snapshot.get("environment"),false);
        int count=snapshot.has("uniqueIndexes") || snapshot.has("foreignKeys")?SECTIONS.length:SECTIONS.length-2;
        for (int i=0;i<count;i++) {
            JsonElement rows=snapshot.get(SECTIONS[i]);
            if (rows==null || !rows.isJsonArray()) throw invalid();
            digest.section(SECTIONS[i],rows.getAsJsonArray());
        }
        return digest.finish();
    }

    private void section(String section,JsonArray rows) {
        line(section);
        boolean names="incomplete".equals(section);
        for (JsonElement item:rows) row(item,names);
    }

    private void row(JsonElement row,boolean name) {
        if (row==null) throw invalid();
        if (name) {
            if (!row.isJsonPrimitive() || !row.getAsJsonPrimitive().isString()) throw invalid();
            line(JSON.toJson(row));
            return;
        }
        if (!row.isJsonObject()) throw invalid();
        fields(row.getAsJsonObject().asMap());
    }

    // Validate one flat row at a time. SQL NULL is omitted from the legacy
    // digest but still occupies its key during duplicate detection.
    private void fields(Map<?,?> row) {
        Map<String,JsonElement> sorted=new TreeMap<>();
        InputSnapshot.fields(row,Integer.MAX_VALUE,INVALID,(key,raw)->{
            if (!(key instanceof String)) throw invalid();
            JsonElement value;
            if (raw==null || raw instanceof JsonNull) value=JsonNull.INSTANCE;
            else if (raw instanceof JsonPrimitive) value=(JsonPrimitive)raw;
            else if (raw instanceof String) value=new JsonPrimitive((String)raw);
            else if (raw instanceof Boolean) value=new JsonPrimitive((Boolean)raw);
            else if (raw instanceof Character) value=new JsonPrimitive((Character)raw);
            else if (raw instanceof Number) value=new JsonPrimitive((Number)raw);
            else throw invalid();
            if ((!value.isJsonPrimitive() && !value.isJsonNull()) || sorted.put((String)key,value)!=null) throw invalid();
        });
        sorted.values().removeIf(JsonElement::isJsonNull);
        line(JSON.toJson(sorted));
    }

    private void line(String text) {
        hash.update(text.getBytes(StandardCharsets.UTF_8));
        hash.update((byte)'\n');
    }

    private String finish() { return ContentHash.hex(hash.digest()); }
}
