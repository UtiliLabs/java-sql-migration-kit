package io.utililabs.jsm.api;

import com.google.gson.*;
import io.utililabs.jsm.db.JdbcMetadata;
import io.utililabs.jsm.sql.*;
import java.util.*;
import org.junit.Test;
import static org.junit.Assert.*;

public class MetadataResultTest {
    @Test public void writeFailuresKeepTheirDispositionWithoutPublishingProviderText() {
        for (String code:Arrays.asList("SOURCE_CHANGED","SCHEMA_CHANGED","SCHEMA_SNAPSHOT_EXPIRED")) {
            assertEquals(code,ApplyResult.failureCode(new java.io.IOException(code),"WRITE_FAILED"));
            assertEquals("MISMATCH",ApplyResult.failureStatus(code));
        }
        assertEquals("REVIEW_REQUIRED",ApplyResult.failureStatus("SOURCE_LINK_COUNT_CONFLICT"));
        assertEquals("WRITE_FAILED",ApplyResult.failureCode(new java.io.IOException("PRIVATE_ACCOUNT_NAME"),"WRITE_FAILED"));
        assertEquals("WRITE_IO_FAILED",ApplyResult.failureCode(
                new java.nio.file.NoSuchFileException("SOURCE_CHANGED"),"WRITE_IO_FAILED"));
        assertEquals("CANCELLED",ApplyResult.failureCode(new java.nio.channels.ClosedByInterruptException(),"WRITE_FAILED"));
    }

    @Test public void schemaGuardRetainsTheIdentityOfTheHashedSnapshot() throws Exception {
        org.junit.rules.TemporaryFolder temp=new org.junit.rules.TemporaryFolder();
        temp.create();
        try (JsmSession session=Jsm.open()) {
            java.nio.file.Path root=temp.getRoot().toPath().toRealPath();
            java.nio.file.Path sql=root.resolve("read.sql"),ddl=root.resolve("tables.sql");
            java.nio.file.Files.write(sql,"SELECT CAST(1 AS INT) AS [n]".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            java.nio.file.Files.write(ddl,"CREATE TABLE ledger_row (n INT NOT NULL);".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            MigrationRequest request=MigrationRequest.builder().source(sql).from("sqlserver").to("postgresql")
                    .sourceSchema(ddl).build();
            MigrationResult live=session.prepareApply(request);
            assertTrue(live.schemaHashes.containsKey(ddl));
            boolean keyed=WriteSet.identity(ddl).fileKey()!=null;
            WriteSet.SchemaGuard guard=WriteSet.requireCurrentInputs(request,live);
            guard.requireCurrent();
            java.nio.file.Files.move(ddl,root.resolve("prior.sql"));
            java.nio.file.Files.copy(root.resolve("prior.sql"),ddl,java.nio.file.StandardCopyOption.COPY_ATTRIBUTES);
            if (keyed)
                assertEquals("SCHEMA_CHANGED",assertThrows(java.io.IOException.class,guard::requireCurrent).getMessage());
            java.nio.file.attribute.FileTime modified=java.nio.file.Files.getLastModifiedTime(ddl);
            java.nio.file.Files.write(ddl,"CREATE TABLE ledger_row (m INT NOT NULL);".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            java.nio.file.Files.setLastModifiedTime(ddl,modified);
            assertEquals("SCHEMA_CHANGED",assertThrows(java.io.IOException.class,guard::requireCurrent).getMessage());
        } finally { temp.delete(); }
    }

    @Test public void schemaParentIsBoundBeforeTheFirstPublicationCheck() throws Exception {
        org.junit.rules.TemporaryFolder temp=new org.junit.rules.TemporaryFolder();
        temp.create();
        try (JsmSession session=Jsm.open()) {
            java.nio.file.Path root=temp.getRoot().toPath().toRealPath();
            java.nio.file.Path folder=java.nio.file.Files.createDirectory(root.resolve("schemas"));
            java.nio.file.Path sql=root.resolve("read.sql"),ddl=folder.resolve("tables.sql");
            java.nio.file.Files.write(sql,"SELECT CAST(1 AS INT) AS [n]".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            java.nio.file.Files.write(ddl,"CREATE TABLE ledger_row (n INT NOT NULL);".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            MigrationRequest request=MigrationRequest.builder().source(sql).from("sqlserver").to("postgresql")
                    .sourceSchema(ddl).build();
            MigrationResult live=session.prepareApply(request);
            WriteSet.SchemaGuard guard=WriteSet.requireSchemas(request,live);
            java.nio.file.Path prior=java.nio.file.Files.move(folder,root.resolve("prior"));
            java.nio.file.Files.createDirectory(folder);
            java.nio.file.Files.move(prior.resolve("tables.sql"),ddl);
            assertEquals("SCHEMA_CHANGED",assertThrows(java.io.IOException.class,
                    ()->WriteSet.requireSchemas(request,live)).getMessage());
            assertEquals("SCHEMA_CHANGED",assertThrows(java.io.IOException.class,guard::requireCurrent).getMessage());
        } finally { temp.delete(); }
    }

    @org.junit.Test public void schemaDeadlineProtectsAnalysisAndReplayWithoutWaiting() {
        assertTrue(MigrationResult.expired(null));
        assertTrue(MigrationResult.expired(java.time.Instant.EPOCH));
        assertFalse(MigrationResult.expired(java.time.Instant.MAX));
        assertFalse(MigrationResult.expired(java.time.Instant.parse("9999-01-01T00:00:00Z")));
    }

    @Test public void namedFixturesBindRepeatedMarkersWithoutSubstitutingPayloads() throws Exception {
        DialectProfile server=new DialectProfile(Dialect.SQLSERVER,"2022"),pg=new DialectProfile(Dialect.POSTGRESQL,"16");
        ParameterStyle style=new ParameterStyle("@{","}","named-bind",null,
                Collections.singletonMap("input.n",java.sql.JDBCType.INTEGER));
        String sql="SELECT CAST(@{input.n} AS BIGINT) AS [first], CAST(@{input.n} AS BIGINT) AS [second], "+
                "CAST('@{shadow}' AS VARCHAR(9)) AS [literal]";
        SqlPlan plan=new SqlEngine().withParameterStyle(style).plan(sql,server,pg);
        assertEquals("",plan.diagnostic);
        JsonObject fixture=JsonParser.parseString("{'bindRows':[{'path':'q.sql','queryId':'sql-1',"+
                "'rows':[{'input.n':'42'},{'input.n':null}]}]}").getAsJsonObject();
        Map<String,List<MigrationResult.Entry>> files=Collections.singletonMap("q.sql",Collections.singletonList(
                new MigrationResult.Entry("q.sql","sql-1","READY_STATIC","")));
        List<Map<String,String>> rows=JdbcFixtures.bindRows(fixture,files).get("q.sql").get("sql-1");
        assertEquals(2,rows.size());
        Limits limits=Limits.builder().build();
        for (Map<String,String> row:rows) {
            VerifiedRead pair=VerifiedRead.admitNamed(sql,plan.candidate,plan.edits,server,pg,limits,style,row);
            assertEquals(sql.replace("@{input.n}","?"),pair.sourceSql);
            assertEquals(plan.candidate.replace("@{input.n}","?"),pair.targetSql);
        }
        for (String value:Arrays.asList("2147483648","7.01","x")) {
            SqlProblem issue=assertThrows(SqlProblem.class,()->VerifiedRead.admitNamed(sql,plan.candidate,plan.edits,
                    server,pg,limits,style,Collections.singletonMap("input.n",value)));
            assertEquals("JDBC_BIND_VALUE_REQUIRED",issue.getMessage());
        }
        JsonArray sets=fixture.getAsJsonArray("bindRows");
        sets.add(sets.get(0).deepCopy());
        assertThrows(IllegalArgumentException.class,()->JdbcFixtures.bindRows(fixture,files));
    }

    @Test public void replayRejectsAmbiguousInputsBeforeFirstExecution() throws Exception {
        String duplicate="{\"rows\":[{\"n\":\"1\",\"n\":null}]}";
        assertEquals("JSON_DUPLICATE_KEY_REQUIRED",assertThrows(IllegalArgumentException.class,()->
                PlanVerifier.object(duplicate.getBytes(java.nio.charset.StandardCharsets.UTF_8))).getMessage());
        assertEquals(1,PlanVerifier.object("{\"column\":1}".getBytes(java.nio.charset.StandardCharsets.UTF_8))
                .get("column").getAsInt());
        DialectProfile server=new DialectProfile(Dialect.SQLSERVER,"2022"),pg=new DialectProfile(Dialect.POSTGRESQL,"16");
        ParameterStyle style=new ParameterStyle("@{","}","named-bind",null,
                Collections.singletonMap("n",java.sql.JDBCType.INTEGER));
        String sql="SELECT CAST(@{n} AS BIGINT) AS [x]";
        SqlPlan plan=new SqlEngine().withParameterStyle(style).plan(sql,server,pg);
        List<Map<String,String>> rows=new ArrayList<>();
        rows.add(Collections.singletonMap("n","1"));
        rows.add(Collections.singletonMap("n","2147483648"));
        Limits limits=Limits.builder().build();
        assertEquals("JDBC_BIND_VALUE_REQUIRED",assertThrows(SqlProblem.class,()->VerifiedRead.namedRows(sql,plan.candidate,
                plan.edits,server,pg,limits,style,rows)).getMessage());
        rows.set(1,Collections.singletonMap("n","2"));
        VerifiedRead.NamedRows dataset=VerifiedRead.namedRows(sql,plan.candidate,plan.edits,server,pg,limits,style,rows);
        rows.clear();
        assertEquals(dataset.get(0).sourceSql,dataset.get(1).sourceSql);
        assertThrows(SqlProblem.class,()->dataset.get(2));
    }

    @Test public void schemaEvidenceCannotShadowFieldsThroughDuplicateJsonKeys() {
        DialectProfile pg=new DialectProfile(Dialect.POSTGRESQL,"16");
        String evidence="{\"schemaVersion\":1,\"environment\":{\"product\":\"Oracle\",\"product\":\"PostgreSQL\","+
                "\"dialect\":\"postgresql\",\"version\":\"16.2\"},\"tables\":[],\"columns\":[],\"routines\":[],\"arguments\":[]}";
        assertEquals("JSON_DUPLICATE_KEY_REQUIRED",assertThrows(IllegalArgumentException.class,
                ()->SchemaCatalog.metadata(evidence,pg)).getMessage());
        assertEquals("PostgreSQL",SchemaCatalog.metadata(evidence.replace("\"product\":\"Oracle\",",""),pg).databaseProduct());
    }

    @Test public void collectedFactsSurviveOfflineRoundTrip() {
        JdbcMetadata.Snapshot snapshot=new JdbcMetadata.Snapshot();
        DialectProfile pg=new DialectProfile(Dialect.POSTGRESQL,"16");
        snapshot.environment.put("dialect",Dialect.POSTGRESQL.id());
        snapshot.environment.put("product","PostgreSQL");
        snapshot.environment.put("version","16.2");
        snapshot.environment.put("major","16");
        snapshot.environment.put("minor","2");
        snapshot.environment.put("collectedAt","2020-01-01T00:00:00Z");
        Map<String,Object> key=new LinkedHashMap<>();
        key.put("TABLE_CAT",null);
        key.put("TABLE_NAME","a<b");
        key.put("COLUMN_NAME","id");
        snapshot.primaryKeys.add(key);
        MetadataResult result=new MetadataResult(snapshot,Collections.emptyList());
        key.clear();
        assertEquals("id",result.primaryKeys.get(0).get("COLUMN_NAME"));
        JsonObject json=JsonParser.parseString(new Gson().toJson(result)).getAsJsonObject();
        json.add("keyContracts",new JsonArray());
        JsonObject legacy=json.deepCopy();
        legacy.remove("foreignKeys"); legacy.remove("uniqueIndexes");
        legacy.addProperty("collectedSha256",MetadataDigest.collected(result.environment,result.tables,result.columns,
                result.primaryKeys,result.routines,result.arguments,result.procedures,result.procedureArguments,result.incomplete));
        assertEquals(java.time.Instant.MAX,SchemaCatalog.metadata(legacy.toString(),pg).validUntil);
        for (String section:Arrays.asList("foreignKeys","uniqueIndexes")) {
            JsonObject changed=json.deepCopy();
            changed.getAsJsonArray(section).add(new JsonObject());
            assertEquals("SCHEMA_SNAPSHOT_HASH_MISMATCH",assertThrows(IllegalArgumentException.class,
                    ()->SchemaCatalog.metadata(changed.toString(),pg)).getMessage());
        }
        assertEquals(java.time.Instant.MAX,SchemaCatalog.metadata(json.toString(),pg).validUntil);
        json.addProperty("validUntil","9999-01-01T00:00:00Z");
        assertEquals(java.time.Instant.parse("9999-01-01T00:00:00Z"),SchemaCatalog.metadata(json.toString(),pg).validUntil);
        json.addProperty("validUntil","2020-01-02T00:00:00Z");
        assertEquals("SCHEMA_SNAPSHOT_EXPIRED",assertThrows(IllegalArgumentException.class,
                ()->SchemaCatalog.metadata(json.toString(),pg)).getMessage());
        json.remove("validUntil");
        json.getAsJsonArray("primaryKeys").get(0).getAsJsonObject().addProperty("COLUMN_NAME","other");
        assertEquals("SCHEMA_SNAPSHOT_HASH_MISMATCH",assertThrows(IllegalArgumentException.class,
                ()->SchemaCatalog.metadata(json.toString(),pg)).getMessage());
        json.remove("primaryKeys");
        assertEquals("SCHEMA_SNAPSHOT_HASH_MISMATCH",assertThrows(IllegalArgumentException.class,
                ()->SchemaCatalog.metadata(json.toString(),pg)).getMessage());
    }
}
