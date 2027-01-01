package io.utililabs.jsm.db;

import java.io.*;
import java.sql.*;
import java.util.*;
import io.utililabs.jsm.sql.DialectProfile;

/** Explicit JDBC metadata access. No application SQL or fixture setup is executed here. */
public final class JdbcMetadata {
    public static final class Snapshot {
        public final int schemaVersion=1;
        public final Map<String,String> environment=new LinkedHashMap<>();
        public final List<Map<String,Object>> tables=new ArrayList<>(), columns=new ArrayList<>(), routines=new ArrayList<>(), arguments=new ArrayList<>();
        public final List<Map<String,Object>> procedures=new ArrayList<>(), procedureArguments=new ArrayList<>();
        public final List<Map<String,Object>> primaryKeys=new ArrayList<>(),uniqueIndexes=new ArrayList<>(),foreignKeys=new ArrayList<>();
        public final Set<String> incomplete=new LinkedHashSet<>();
    }

    public static Snapshot read(ConnectionSettings settings) throws IOException {
        return read(settings,ignored->{});
    }
    public static Snapshot read(ConnectionSettings settings,java.util.function.Consumer<String> progress) throws IOException {
        progress.accept("JDBC_CONNECT");
        try (ReadConnection session=ReadConnection.open(settings)) {
            Connection db=session.db;
            DatabaseMetaData meta=db.getMetaData();
            Snapshot result=new Snapshot();
            result.environment.put("dialect",settings.dialect.id());
            result.environment.putAll(environment(meta,settings.dialect));
            result.environment.put("collectedAt",java.time.Instant.now().toString());
            String catalog=db.getCatalog();
            Budget budget=new Budget(settings.limits.rows,settings.limits.bytes);
            String schema;
            try { schema=db.getSchema(); } catch (SQLFeatureNotSupportedException | AbstractMethodError missing) { schema=null; }
            if (catalog!=null) result.environment.put("catalog",catalog);
            if (schema!=null) result.environment.put("schema",schema);
            progress.accept("JDBC_TABLES");
            try (ResultSet tables=meta.getTables(catalog,pattern(meta,schema),"%",new String[]{"TABLE","BASE TABLE","VIEW"})) {
                rows(budget,tables,result.tables,"TABLE_CAT","TABLE_SCHEM","TABLE_NAME","TABLE_TYPE");
            }
            progress.accept("JDBC_COLUMNS");
            try (ResultSet cols=meta.getColumns(catalog,pattern(meta,schema),"%","%")) {
                rows(budget,cols,result.columns,"TABLE_CAT","TABLE_SCHEM","TABLE_NAME","COLUMN_NAME","ORDINAL_POSITION","DATA_TYPE","TYPE_NAME","COLUMN_SIZE","DECIMAL_DIGITS","NUM_PREC_RADIX","CHAR_OCTET_LENGTH","NULLABLE","COLUMN_DEF","IS_AUTOINCREMENT","IS_GENERATEDCOLUMN");
            }
            Set<Map<String,Object>> references=new LinkedHashSet<>();
            for (KeyKind kind:KeyKind.values()) {
                progress.accept(kind==KeyKind.UNIQUE_INDEX?"JDBC_UNIQUE_INDEXES":"JDBC_"+kind.name()+"S");
                keys(meta,result,budget,kind,references);
            }
            result.foreignKeys.addAll(references);
            progress.accept("JDBC_FUNCTIONS");
            try (ResultSet routines=meta.getFunctions(catalog,pattern(meta,schema),"%")) {
                rows(budget,routines,result.routines,"FUNCTION_CAT","FUNCTION_SCHEM","FUNCTION_NAME","SPECIFIC_NAME","FUNCTION_TYPE");
            } catch (SQLFeatureNotSupportedException | AbstractMethodError missing) { result.incomplete.add("FUNCTION_METADATA_UNAVAILABLE"); }
            progress.accept("JDBC_ARGUMENTS");
            try (ResultSet args=meta.getFunctionColumns(catalog,pattern(meta,schema),"%","%")) {
                rows(budget,args,result.arguments,"FUNCTION_CAT","FUNCTION_SCHEM","FUNCTION_NAME","SPECIFIC_NAME","COLUMN_NAME","COLUMN_TYPE","ORDINAL_POSITION","DATA_TYPE","TYPE_NAME","PRECISION","SCALE","LENGTH","NULLABLE");
            } catch (SQLFeatureNotSupportedException | AbstractMethodError missing) { result.incomplete.add("FUNCTION_SIGNATURES_UNAVAILABLE"); }
            progress.accept("JDBC_PROCEDURES");
            try (ResultSet procedures=meta.getProcedures(catalog,pattern(meta,schema),"%")) {
                rows(budget,procedures,result.procedures,"PROCEDURE_CAT","PROCEDURE_SCHEM","PROCEDURE_NAME","SPECIFIC_NAME","PROCEDURE_TYPE");
            } catch (SQLFeatureNotSupportedException | AbstractMethodError missing) { result.incomplete.add("PROCEDURE_METADATA_UNAVAILABLE"); }
            progress.accept("JDBC_PROCEDURE_ARGUMENTS");
            try (ResultSet args=meta.getProcedureColumns(catalog,pattern(meta,schema),"%","%")) {
                rows(budget,args,result.procedureArguments,"PROCEDURE_CAT","PROCEDURE_SCHEM","PROCEDURE_NAME",
                        "SPECIFIC_NAME","COLUMN_NAME","COLUMN_TYPE","ORDINAL_POSITION","DATA_TYPE","TYPE_NAME","PRECISION","SCALE","LENGTH","NULLABLE");
            } catch (SQLFeatureNotSupportedException | AbstractMethodError missing) { result.incomplete.add("PROCEDURE_SIGNATURES_UNAVAILABLE"); }
            return result;
        } catch (SQLException ex) { throw ReadConnection.failure(ex,"JDBC_METADATA_FAILED"); }
    }

    private enum KeyKind { PRIMARY_KEY, UNIQUE_INDEX, FOREIGN_KEY, EXPORTED_KEY }

    private static void keys(DatabaseMetaData meta,Snapshot snapshot,Budget budget,KeyKind type,
                             Set<Map<String,Object>> references) throws IOException {
        for (Map<String,Object> table:snapshot.tables) {
            if (Thread.currentThread().isInterrupted()) throw new IOException("JDBC_METADATA_CANCELLED");
            Object kind=table.get("TABLE_TYPE");
            if (!"TABLE".equals(kind) && !"BASE TABLE".equals(kind)) continue;
            List<Map<String,Object>> complete=new ArrayList<>();
            try {
                String catalog=(String)table.get("TABLE_CAT"),schema=(String)table.get("TABLE_SCHEM"),name=(String)table.get("TABLE_NAME");
                try (ResultSet keys=type==KeyKind.PRIMARY_KEY?meta.getPrimaryKeys(catalog,schema,name):
                        type==KeyKind.UNIQUE_INDEX?meta.getIndexInfo(catalog,schema,name,true,true):
                        type==KeyKind.FOREIGN_KEY?meta.getImportedKeys(catalog,schema,name):
                                meta.getExportedKeys(catalog,schema,name)) {
                    if (keys==null) throw new SQLFeatureNotSupportedException();
                    switch (type) {
                        case PRIMARY_KEY:
                            rows(budget,keys,complete,"TABLE_CAT","TABLE_SCHEM","TABLE_NAME","COLUMN_NAME","KEY_SEQ","PK_NAME");
                            break;
                        case UNIQUE_INDEX:
                            rows(budget,keys,complete,"TABLE_CAT","TABLE_SCHEM","TABLE_NAME","INDEX_NAME","INDEX_QUALIFIER",
                                    "COLUMN_NAME","ORDINAL_POSITION","NON_UNIQUE","TYPE","FILTER_CONDITION");
                            break;
                        case FOREIGN_KEY: case EXPORTED_KEY:
                            rows(budget,keys,complete,"FKTABLE_CAT","FKTABLE_SCHEM","FKTABLE_NAME","FKCOLUMN_NAME",
                                    "PKTABLE_CAT","PKTABLE_SCHEM","PKTABLE_NAME","PKCOLUMN_NAME","KEY_SEQ",
                                    "FK_NAME","PK_NAME","UPDATE_RULE","DELETE_RULE","DEFERRABILITY");
                            break;
                    }
                }
                if (type==KeyKind.PRIMARY_KEY) snapshot.primaryKeys.addAll(complete);
                else if (type==KeyKind.UNIQUE_INDEX) snapshot.uniqueIndexes.addAll(complete);
                else references.addAll(complete);
            } catch (SQLFeatureNotSupportedException | AbstractMethodError missing) {
                snapshot.incomplete.add(type.name()+"_METADATA_UNAVAILABLE");
                return;
            } catch (SQLException failure) {
                snapshot.incomplete.add(type.name()+"_COLLECTION_FAILED");
            }
        }
    }

    static String pattern(DatabaseMetaData meta,String schema) throws SQLException {
        if (schema==null) return null;
        String escape=meta.getSearchStringEscape();
        if (escape==null || escape.isEmpty()) {
            if (schema.contains("%") || schema.contains("_")) throw new SQLException("SCHEMA_PATTERN_UNAVAILABLE");
            return schema;
        }
        return schema.replace(escape,escape+escape).replace("%",escape+"%").replace("_",escape+"_");
    }

    static Map<String,String> environment(DatabaseMetaData meta,io.utililabs.jsm.sql.Dialect dialect)
            throws SQLException,IOException {
        if (meta==null) throw new IOException("JDBC_METADATA_FAILED");
        String product=meta.getDatabaseProductName(),version=meta.getDatabaseProductVersion();
        int major=meta.getDatabaseMajorVersion(),minor=meta.getDatabaseMinorVersion();
        String issue=new DialectProfile(dialect,null).environmentIssue(product,version,major,minor);
        if (!issue.isEmpty()) throw new IOException(issue);
        if (major<1 || minor<0) throw new IOException("JDBC_VERSION_UNCONFIRMED");
        Map<String,String> fields=new LinkedHashMap<>();
        fields.put("product",checkedField(product,"JDBC_PRODUCT_UNCONFIRMED"));
        fields.put("version",checkedField(version,"JDBC_VERSION_UNCONFIRMED"));
        fields.put("major",Integer.toString(major));
        fields.put("minor",Integer.toString(minor));
        fields.put("driver",checkedField(meta.getDriverName(),"JDBC_DRIVER_UNCONFIRMED"));
        fields.put("driverVersion",checkedField(meta.getDriverVersion(),"JDBC_DRIVER_UNCONFIRMED"));
        return fields;
    }

    private static String checkedField(String value,String code) throws IOException {
        if (value==null || value.length()>1024 || value.trim().isEmpty()) throw new IOException(code);
        String lower=value.toLowerCase(Locale.ROOT);
        if (lower.contains("jdbc:") || lower.contains("://") || lower.contains("=") || lower.contains("@") ||
                value.indexOf(0)>=0) throw new IOException(code);
        return value;
    }

    private static final class Budget {
        int rows; long bytes;
        Budget(int rows,long bytes) { this.rows=rows; this.bytes=bytes; }
    }
    private static void rows(Budget budget,ResultSet rs,List<Map<String,Object>> output,String... fields) throws SQLException,IOException {
        while (rs.next()) {
            if (Thread.currentThread().isInterrupted()) throw new IOException("JDBC_METADATA_CANCELLED");
            if (--budget.rows<0) throw new IOException("JDBC_METADATA_LIMIT");
            Map<String,Object> row=new LinkedHashMap<>();
            for (String field:fields) {
                if (field.equals("NON_UNIQUE")) {
                    boolean nonUnique=rs.getBoolean(field);
                    row.put(field,rs.wasNull()?null:nonUnique);
                    continue;
                }
                String value=rs.getString(field);
                if (value!=null) budget.bytes-=value.length()*2L;
                if (budget.bytes<0) throw new IOException("JDBC_METADATA_LIMIT");
                if (field.equals("COLUMN_DEF")) row.put("HAS_COLUMN_DEFAULT",value!=null && !value.isEmpty());
                else if (field.equals("FILTER_CONDITION")) row.put("HAS_FILTER",value!=null && !value.isEmpty());
                else row.put(field,value);
            }
            output.add(row);
        }
    }
}
