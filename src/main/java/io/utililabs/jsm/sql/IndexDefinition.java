package io.utililabs.jsm.sql;

import io.utililabs.jsm.source.Span;
import io.utililabs.jsm.source.TextEdit;
import java.util.*;

/** Ordered secondary index over existing base-table fields with a verified deployment scope. */
final class IndexDefinition {
    static final class Evidence {
        final List<String> uniqueKey;
        final String notNullFilter;
        Evidence(List<String> uniqueKey,String notNullFilter) {
            this.uniqueKey=Collections.unmodifiableList(new ArrayList<>(uniqueKey));
            this.notNullFilter=notNullFilter;
        }
    }

    static final class Key {
        final String column;
        final SqlType type;
        final boolean descending,required;
        Key(String column,SqlType type,boolean descending,boolean required) {
            this.required=required;
            this.column=column; this.type=type; this.descending=descending;
        }
        boolean matches(Key other) {
            return column.equals(other.column) && type.sameNumericDomain(other.type) && descending==other.descending &&
                    required==other.required;
        }
    }

    final String name;
    private final boolean unique;
    private final Dialect.UniqueNulls nulls;
    private final String notNullFilter;
    private final List<Key> keys;
    final Span qualifier,nonclustered;

    IndexDefinition(String name,List<Key> keys,Span qualifier,Span nonclustered,boolean unique,String notNullFilter,
                    Dialect.UniqueNulls nulls) {
        this.nulls=nulls;
        this.unique=unique;
        this.notNullFilter=notNullFilter;
        this.name=name; this.keys=Collections.unmodifiableList(new ArrayList<>(keys));
        this.qualifier=qualifier; this.nonclustered=nonclustered;
    }

    static boolean supportsDescending(DialectProfile profile) {
        return DialectGrammar.Production.DESC_INDEX.accepts(profile);
    }

    int keyCount() { return keys.size(); }

    Evidence installedEvidence() {
        List<String> columns=new ArrayList<>();
        if (unique) for (Key key:keys) columns.add(key.column);
        return new Evidence(columns,notNullFilter);
    }

    List<String> identity(List<String> table,Dialect dialect) {
        return identity(table,dialect,name);
    }

    static List<String> identity(List<String> table,Dialect dialect,String name) {
        List<String> result=new ArrayList<>(table);
        if (dialect==Dialect.POSTGRESQL || dialect.has(Dialect.Feature.OWNER_QUALIFIED_INDEX))
            result.remove(result.size()-1);
        result.add(name);
        return result;
    }

    String evidence() {
        StringBuilder value=new StringBuilder(unique?"UNIQUE INDEX":"INDEX");
        if (notNullFilter!=null) value.append(" FILTER_NOT_NULL");
        for (Key key:keys) value.append(' ').append(SqlType.evidence(key.type)).append(key.descending?" DESC":" ASC");
        return value.toString();
    }

    boolean matches(IndexDefinition other) {
        if (other==null || !name.equals(other.name) || keys.size()!=other.keys.size() || unique!=other.unique || nulls!=other.nulls ||
                !Objects.equals(notNullFilter,other.notNullFilter)) return false;
        for (int i=0;i<keys.size();i++) if (!keys.get(i).matches(other.keys.get(i))) return false;
        return true;
    }

    List<TextEdit> edits(SqlSyntax source,DialectProfile target,String schema) throws SqlProblem {
        List<TextEdit> edits=new ArrayList<>(2);
        if (!supportsDescending(target) && keys.stream().anyMatch(key->key.descending))
            throw new SqlProblem("DDL_INDEX_SORT_PROFILE_REQUIRED",qualifier.start);
        boolean qualified=qualifier.start!=qualifier.end;
        if (target.dialect.has(Dialect.Feature.OWNER_QUALIFIED_INDEX)) {
            if (!qualified) edits.add(new TextEdit(qualifier,"",SchemaCatalog.quoteIdentifier(schema,target.dialect)+".",Rule.DDL_INDEX.id));
            else {
                String before=qualifier.in(source.sql);
                String spelling=SchemaCatalog.identifierSpelling(before.substring(0,before.length()-1),schema,target.dialect)+".";
                if (!before.equals(spelling)) edits.add(new TextEdit(qualifier,before,spelling,Rule.DDL_INDEX.id));
            }
        } else if (qualified) edits.add(new TextEdit(qualifier,qualifier.in(source.sql),"",Rule.DDL_INDEX.id));
        if (nonclustered!=null && target.dialect!=Dialect.SQLSERVER)
            edits.add(new TextEdit(nonclustered,nonclustered.in(source.sql),"",Rule.DDL_INDEX.id));
        return edits;
    }
}
