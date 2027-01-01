package io.utililabs.jsm.sql;

import io.utililabs.jsm.api.Limits;
import io.utililabs.jsm.source.TextEdit;
import java.math.BigDecimal;
import java.sql.*;
import java.util.*;

/** Single, non-replacing CREATE TABLE with a closed numeric column and primary key contract. */
public final class VerifiedDefinition {
    public final DialectProfile from,to;
    public final String original,candidate,table;
    private final Definition left,right;

    private VerifiedDefinition(SqlSyntax source,Definition left,SqlSyntax target,Definition right) {
        from=source.profile; to=target.profile;
        original=source.sql; candidate=target.sql;
        this.left=left; this.right=right;
        table=left.name.get(0);
    }

    public static VerifiedDefinition admit(String original,String candidate,List<TextEdit> edits,
                                            DialectProfile from,DialectProfile to,Limits limits) throws SqlProblem {
        SchemaCatalog empty=SchemaCatalog.empty();
        SqlSyntax source=new SqlSyntax(original,from,limits);
        QueryContract expected=QueryReader.read(source,to.dialect,empty);
        DialectGrammar.validate(source,expected);
        requireClosed(source,expected.definition,limits);
        SqlSyntax target=new SqlSyntax(candidate,to,limits);
        QueryContract actual=SqlVerifier.verify(source,expected,target,empty,edits);
        requireClosed(target,actual.definition,limits);
        return new VerifiedDefinition(source,expected.definition,target,actual.definition);
    }

    private static void requireClosed(SqlSyntax syntax,Definition table,Limits limits) throws SqlProblem {
        if (table==null || table.kind!=Definition.Kind.TABLE || table.name.size()!=1 || !table.unique.isEmpty() ||
                !table.name.get(0).matches("[A-Za-z][A-Za-z0-9_]{0,29}") || table.fields.isEmpty() ||
                table.fields.size()>Math.min(io.utililabs.jsm.db.JdbcTestLimits.DEFAULT.rows,io.utililabs.jsm.db.JdbcTestLimits.DEFAULT.bytes/256))
            throw new SqlProblem("JDBC_DDL_FIXTURE_SCOPE_REQUIRED",0);
        for (Token token:syntax.tokens) switch (token.kind) {
            case WORD: case NUMBER: case IDENTIFIER: case SPACE: break;
            case SYMBOL:
                if (Arrays.asList("(",")",",").contains(token.span.in(syntax.sql))) break;
            default: throw new SqlProblem("JDBC_DDL_FIXTURE_SCOPE_REQUIRED",token.span.start);
        }
        for (Definition.Field field:table.fields)
            if (!field.name.matches("[A-Za-z][A-Za-z0-9_]{0,29}") || field.defaultValue!=null ||
                    field.guard.start!=field.guard.end || !field.finite)
                throw new SqlProblem("JDBC_DDL_FIXTURE_COLUMN_REQUIRED",field.typeSpan.start);
    }

    private static SchemaCatalog fixtureCatalog(Definition table) {
        Map<String,SchemaCatalog.Field> fields=new LinkedHashMap<>();
        for (Definition.Field f:table.fields)
            fields.put(f.name,new SchemaCatalog.Field(f.name,f.type,f.required || table.primary.contains(f.name),true,f.finite));
        SchemaCatalog.Relation relation=new SchemaCatalog.Relation(table.name,fields,true,new LinkedHashSet<>(table.primary));
        SchemaCatalog.WriteContract effects=new SchemaCatalog.WriteContract("fresh-table",false,Collections.emptyList(),"");
        return new SchemaCatalog(Collections.singletonMap(table.name,relation),Collections.emptyList(),Collections.emptySet(),
                Collections.singletonMap(table.name,effects));
    }

    public Insert admitInsert(String sql,String revised,List<TextEdit> edits,Limits limits) throws SqlProblem {
        SqlSyntax source=new SqlSyntax(sql,from,limits);
        QueryContract before=QueryReader.read(source,to.dialect,fixtureCatalog(left));
        DialectGrammar.validate(source,before);
        requireInsert(source,before,left,limits);
        SqlSyntax target=new SqlSyntax(revised,to,limits);
        QueryContract after=SqlVerifier.verify(source,before,target,fixtureCatalog(right),edits);
        requireInsert(target,after,right,limits);
        return new Insert(sql,revised,before.mutation);
    }

    private static void requireInsert(SqlSyntax syntax,QueryContract graph,Definition definition,Limits limits) throws SqlProblem {
        Mutation m=graph.mutation;
        if (m==null || !m.fixedInsertRows() || m.result!=null || !m.table.name.equals(definition.name) ||
                !graph.mappedFunctions.isEmpty() || !graph.sequenceCalls.isEmpty() || m.values.isEmpty() ||
                m.columns.size()!=definition.fields.size() || m.values.size()>io.utililabs.jsm.db.JdbcTestLimits.DEFAULT.rows ||
                m.values.size()*(128L+256L*m.columns.size())>io.utililabs.jsm.db.JdbcTestLimits.DEFAULT.bytes)
            throw new SqlProblem("JDBC_INSERT_FIXTURE_SCOPE_REQUIRED",0);
        for (Token token:syntax.tokens) switch (token.kind) {
            case WORD: case IDENTIFIER: case NUMBER: case SPACE: break;
            case SYMBOL:
                if (Arrays.asList("(",")",",","+","-").contains(token.span.in(syntax.sql))) break;
            default: throw new SqlProblem("JDBC_INSERT_FIXTURE_SCOPE_REQUIRED",token.span.start);
        }
        for (List<TypedValue> row:m.values) for (TypedValue cell:row)
            if (!(cell instanceof Scalar) || !((Scalar)cell).constant())
                throw new SqlProblem("JDBC_INSERT_FIXTURE_SCOPE_REQUIRED",0);
    }

    public final class Insert {
        public final String original,candidate;
        public final int count;
        private final Mutation insert;
        private Insert(String original,String candidate,Mutation insert) {
            this.original=original; this.candidate=candidate;
            this.insert=insert;
            count=insert.values.size();
        }
        public VerifiedDefinition definition() { return VerifiedDefinition.this; }
        public String select(boolean source) {
            Dialect d=source?from.dialect:to.dialect;
            StringJoiner columns=new StringJoiner(", ");
            for (String name:insert.columns) columns.add(d.identifierOpen+name+d.identifierClose);
            return "SELECT "+columns+" FROM "+d.identifierOpen+table+d.identifierClose;
        }
        public boolean matches(ResultSet rows,java.util.function.BooleanSupplier cancelled) throws SQLException {
            Map<List<BigDecimal>,Integer> expected=new HashMap<>();
            for (List<TypedValue> row:insert.values) {
                List<BigDecimal> values=new ArrayList<>();
                for (TypedValue v:row) values.add(v.knownNumber());
                expected.merge(values,1,Integer::sum);
            }
            while (rows.next()) {
                if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) throw new SQLException("CANCELLED","57014");
                List<BigDecimal> values=new ArrayList<>();
                for (int i=1;i<=insert.columns.size();i++) {
                    BigDecimal value=rows.getBigDecimal(i);
                    if ((value==null)!=rows.wasNull() || value!=null &&
                            (value.precision()>1000 || Math.abs((long)value.scale())>1000)) return false;
                    values.add(value);
                }
                Integer copies=expected.get(values);
                if (copies==null) return false;
                if (copies==1) expected.remove(values); else expected.put(values,copies-1);
            }
            return expected.isEmpty();
        }
    }

    /** Consume JDBC metadata once, keeping values and physical identifiers out of reports. */
    public boolean matches(boolean source,ResultSet columns,ResultSet keys) throws SQLException {
        Definition definition=source?left:right;
        for (int i=0;i<definition.fields.size();i++) {
            Definition.Field field=definition.fields.get(i);
            boolean required=field.required || definition.primary.contains(field.name);
            if (!columns.next() || !table.equals(columns.getString("TABLE_NAME")) ||
                    !field.name.equals(columns.getString("COLUMN_NAME")) ||
                    columns.getInt("ORDINAL_POSITION")!=i+1 || columns.wasNull() ||
                    !field.type.matchesNumericJdbc(columns.getInt("DATA_TYPE")) || columns.wasNull() ||
                    columns.getInt("NULLABLE")!=(required?DatabaseMetaData.columnNoNulls:DatabaseMetaData.columnNullable) ||
                    columns.wasNull() || columns.getString("COLUMN_DEF")!=null) return false;
            if (field.type.integer==null && (columns.getInt("COLUMN_SIZE")!=field.type.precision || columns.wasNull() ||
                    columns.getInt("DECIMAL_DIGITS")!=field.type.scale || columns.wasNull())) return false;
        }
        if (columns.next()) return false;
        BitSet observed=new BitSet();
        while (keys.next()) {
            int index=keys.getInt("KEY_SEQ");
            if (keys.wasNull() || index<1 || index>definition.primary.size() || observed.get(index) ||
                    !table.equals(keys.getString("TABLE_NAME")) ||
                    !definition.primary.get(index-1).equals(keys.getString("COLUMN_NAME")) ||
                    definition.primaryName!=null && !definition.primaryName.equals(keys.getString("PK_NAME"))) return false;
            observed.set(index);
        }
        return observed.cardinality()==definition.primary.size();
    }
}
