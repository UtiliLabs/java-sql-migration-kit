package io.utililabs.jsm.api;

import io.utililabs.jsm.db.JdbcMetadata;
import java.util.*;

public final class MetadataResult {
    public final int schemaVersion;
    public final String collectedSha256;
    public final List<Map<String,Object>> primaryKeys,uniqueIndexes,foreignKeys;
    public final Map<String,String> environment;
    public final List<Map<String,Object>> tables, columns, routines, arguments;
    public final List<Map<String,Object>> procedures, procedureArguments;
    public final Set<String> incomplete;
    public final List<String> progressDiagnostics;
    MetadataResult(JdbcMetadata.Snapshot snapshot,List<String> delivery) {
        progressDiagnostics=Collections.unmodifiableList(new ArrayList<>(delivery));
        schemaVersion=snapshot.schemaVersion;
        environment=Collections.unmodifiableMap(new LinkedHashMap<>(snapshot.environment));
        tables=freeze(snapshot.tables);
        columns=freeze(snapshot.columns);
        primaryKeys=freeze(snapshot.primaryKeys);
        uniqueIndexes=freeze(snapshot.uniqueIndexes);
        foreignKeys=freeze(snapshot.foreignKeys);
        routines=freeze(snapshot.routines);
        arguments=freeze(snapshot.arguments);
        procedures=freeze(snapshot.procedures);
        procedureArguments=freeze(snapshot.procedureArguments);
        incomplete=Collections.unmodifiableSet(new LinkedHashSet<>(snapshot.incomplete));
        collectedSha256=io.utililabs.jsm.sql.MetadataDigest.collected(environment,tables,columns,primaryKeys,
                routines,arguments,procedures,procedureArguments,incomplete,uniqueIndexes,foreignKeys);
    }
    private static List<Map<String,Object>> freeze(List<Map<String,Object>> rows) {
        List<Map<String,Object>> copy=new ArrayList<>();
        for (Map<String,Object> row:rows) copy.add(Collections.unmodifiableMap(new LinkedHashMap<>(row)));
        return Collections.unmodifiableList(copy);
    }
}
