package io.utililabs.jsm.api;

import com.google.gson.*;
import java.util.*;

final class JdbcFixtures {
    static java.time.LocalDateTime fixedUtc(JsonObject fixture) {
        JsonElement value=fixture.get("statementClockUtc");
        if (value==null) return null;
        if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()) {
            String text=value.getAsString();
            if (text.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}([.][0-9]{1,9})?Z")) {
                try { return java.time.LocalDateTime.parse(text.substring(0,text.length()-1)); }
                catch (java.time.DateTimeException invalid) { throw new IllegalArgumentException("JDBC_CLOCK_FIXTURE_REQUIRED"); }
            }
        }
        throw new IllegalArgumentException("JDBC_CLOCK_FIXTURE_REQUIRED");
    }

    static Map<String,Map<String,List<Map<String,String>>>> bindRows(JsonObject fixture,
            Map<String,List<MigrationResult.Entry>> files) {
        int[] cells={0};
        return scopedRows(fixture,files,"bindRows",values->{
            List<Map<String,String>> rows=new ArrayList<>();
            for (JsonElement value:values) {
                if (!value.isJsonObject() || value.getAsJsonObject().size()==0 || value.getAsJsonObject().size()>256)
                    throw new IllegalArgumentException("JDBC_BIND_DATASET_REQUIRED");
                Map<String,String> row=new LinkedHashMap<>();
                for (Map.Entry<String,JsonElement> pair:value.getAsJsonObject().entrySet()) {
                    JsonElement cell=pair.getValue();
                    if (++cells[0]>65536 || pair.getKey().length()>128 || !cell.isJsonNull() &&
                            (!cell.isJsonPrimitive() || !cell.getAsJsonPrimitive().isString() || cell.getAsString().length()>40))
                        throw new IllegalArgumentException("JDBC_BIND_VALUE_REQUIRED");
                    row.put(pair.getKey(),cell.isJsonNull()?null:cell.getAsString());
                }
                rows.add(row);
            }
            return rows;
        });
    }

    static final class ExpectedResults {
        final List<List<List<String>>> executions=new ArrayList<>();
        ExpectedResults(JsonArray input) {
            for (JsonElement execution:input) executions.add(read(execution));
        }

        private static List<List<String>> read(JsonElement execution) {
            if (!execution.isJsonArray()) throw new IllegalArgumentException("JDBC_EXPECTED_RESULT_REQUIRED");
            List<List<String>> rows=new ArrayList<>();
            for (JsonElement row:execution.getAsJsonArray()) {
                if (!row.isJsonArray() || row.getAsJsonArray().size()==0)
                    throw new IllegalArgumentException("JDBC_EXPECTED_ROW_REQUIRED");
                List<String> cells=new ArrayList<>();
                for (JsonElement cell:row.getAsJsonArray()) {
                    if (!cell.isJsonNull() && (!cell.isJsonPrimitive() || !cell.getAsJsonPrimitive().isString()))
                        throw new IllegalArgumentException("JDBC_EXPECTED_TEXT_REQUIRED");
                    cells.add(cell.isJsonNull()?null:cell.getAsString());
                }
                rows.add(cells);
            }
            return rows;
        }
    }

    private static <T> Map<String,Map<String,T>> scopedRows(JsonObject fixture,
            Map<String,List<MigrationResult.Entry>> files,String section,java.util.function.Function<JsonArray,T> parse) {
        Map<String,Map<String,T>> result=new HashMap<>();
        if (!fixture.has(section)) return result;
        JsonElement input=fixture.get(section);
        if (!input.isJsonArray() || input.getAsJsonArray().size()==0 || input.getAsJsonArray().size()>4096)
            throw new IllegalArgumentException("JDBC_BIND_DATASET_REQUIRED");
        for (JsonElement entry:input.getAsJsonArray()) {
            if (!entry.isJsonObject()) throw new IllegalArgumentException("JDBC_BIND_DATASET_REQUIRED");
            JsonObject data=entry.getAsJsonObject();
            for (String field:Arrays.asList("path","queryId"))
                if (!data.has(field) || !data.get(field).isJsonPrimitive() || !data.getAsJsonPrimitive(field).isString())
                    throw new IllegalArgumentException("JDBC_BIND_SCOPE_REQUIRED");
            String path=data.get("path").getAsString(),id=data.get("queryId").getAsString();
            if (data.size()!=3 || !data.has("rows") || !data.get("rows").isJsonArray() ||
                    !files.containsKey(path) || !id.matches("sql-[0-9]+"))
                throw new IllegalArgumentException("JDBC_BIND_SCOPE_REQUIRED");
            JsonArray values=data.getAsJsonArray("rows");
            if (values.size()==0 || values.size()>256) throw new IllegalArgumentException("JDBC_BIND_COUNT_REQUIRED");
            if (result.computeIfAbsent(path,k->new HashMap<>()).putIfAbsent(id,parse.apply(values))!=null)
                throw new IllegalArgumentException("JDBC_BIND_DUPLICATE_SCOPE");
        }
        result.forEach((path,queries)->{
            Set<String> missing=new HashSet<>(queries.keySet());
            for (MigrationResult.Entry entry:files.get(path)) missing.remove(entry.queryId);
            if (!missing.isEmpty()) throw new IllegalArgumentException("JDBC_BIND_SCOPE_REQUIRED");
        });
        return result;
    }

}
