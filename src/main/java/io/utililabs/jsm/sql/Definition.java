package io.utililabs.jsm.sql;

import io.utililabs.jsm.source.*;
import java.util.*;

/** The catalog object and column contracts created by a DDL statement. */
final class Definition {
    enum Kind { TABLE, ADD_COLUMN, DROP_TABLE, DROP_SEQUENCE, VIEW, SEQUENCE, INDEX, TABLE_COMMENT, COLUMN_COMMENT }
    static final class Field {
        final String name;
        final SqlType type;
        final boolean required,finite,explicitNull;
        final Span typeSpan,guard,nullableAnchor;
        final TypedValue defaultValue;

        Field(String name,SqlType type,boolean required,boolean finite,boolean explicitNull,Span typeSpan,Span guard,
              Span nullableAnchor,TypedValue defaultValue) {
            this.name=name; this.type=type; this.required=required; this.finite=finite;
            this.explicitNull=explicitNull;
            this.typeSpan=typeSpan; this.guard=guard;
            this.nullableAnchor=nullableAnchor; this.defaultValue=defaultValue;
        }
        boolean sameDomain(Field other) {
            return name.equals(other.name) && type.sameDomain(other.type) && required==other.required &&
                    finite==other.finite && TypedValue.sameOptional(defaultValue,other.defaultValue);
        }
    }
    // Field order and domain equality have already been checked against
    // the independent target parse. Bind insertions and deletions to that
    // ordinal as a zero-width target span can coincide with adjacent edits.
    Map<Span,Integer> fieldOrigins() {
        Map<Span,Integer> result=new HashMap<>();
        for (int i=0;i<fields.size();i++) {
            Field field=fields.get(i);
            result.put(field.typeSpan,i);
            result.put(field.guard,i);
            result.put(field.nullableAnchor,i);
        }
        return result;
    }

    String fieldEvidence(int index,String profile) {
        Field field=fields.get(index);
        return profile+" COLUMN "+(index+1)+" -> "+SqlType.evidence(field.type)+
                (field.required || primary.contains(field.name)?" NOT_NULL":" NULLABLE")+
                (field.finite?" FINITE":"")+(field.defaultValue!=null?" DEFAULT":"");
    }

    static final class UniqueKey {
        final String name;
        final List<String> columns;
        final Dialect.UniqueNulls nulls;
        UniqueKey(String name,List<String> columns) {
            this(name,columns,Dialect.UniqueNulls.REQUIRED);
        }
        UniqueKey(String name,List<String> columns,Dialect.UniqueNulls nulls) {
            this.nulls=nulls;
            this.name=name;
            this.columns=Collections.unmodifiableList(new ArrayList<>(columns));
        }
        @Override public boolean equals(Object other) {
            if (!(other instanceof UniqueKey)) return false;
            UniqueKey key=(UniqueKey)other;
            return Objects.equals(name,key.name) && columns.equals(key.columns) && nulls==key.nulls;
        }
        @Override public int hashCode() { return Objects.hash(name,columns,nulls); }
    }
    static final class ForeignKey {
        enum Action {
            IMPLICIT, NO_ACTION, RESTRICT, CASCADE, SET_NULL, SET_DEFAULT;

            static Action fromJdbc(int code) {
                switch (code) {
                    case java.sql.DatabaseMetaData.importedKeyCascade: return CASCADE;
                    case java.sql.DatabaseMetaData.importedKeyRestrict: return RESTRICT;
                    case java.sql.DatabaseMetaData.importedKeySetNull: return SET_NULL;
                    case java.sql.DatabaseMetaData.importedKeyNoAction: return NO_ACTION;
                    case java.sql.DatabaseMetaData.importedKeySetDefault: return SET_DEFAULT;
                    default: throw new IllegalArgumentException("SCHEMA_FOREIGN_KEY_CONTRACT_REQUIRED");
                }
            }

            boolean changesRows() {
                return this==CASCADE || this==SET_NULL || this==SET_DEFAULT;
            }

            boolean accepts(Field field,boolean required) {
                if (field==null) return false;
                if (this==SET_NULL) return !required;
                // Without a declared default only a nullable child has an
                // implicit NULL. Explicit defaults are typed in Field.
                return this!=SET_DEFAULT || !required || field.defaultValue!=null &&
                        field.defaultValue.nullability()!=TypedValue.Nullability.NULL_ONLY;
            }
        }
        final UniqueKey child;
        final List<String> parent, referenced;
        final Action delete, update;
        ForeignKey(UniqueKey child,List<String> parent,List<String> referenced,Action delete,Action update) {
            this.child=child;
            this.parent=Collections.unmodifiableList(new ArrayList<>(parent));
            this.referenced=Collections.unmodifiableList(new ArrayList<>(referenced));
            this.delete=delete;
            this.update=update;
        }
        @Override public boolean equals(Object other) {
            if (!(other instanceof ForeignKey)) return false;
            ForeignKey key=(ForeignKey)other;
            return child.equals(key.child) && parent.equals(key.parent) && referenced.equals(key.referenced) &&
                    delete==key.delete && update==key.update;
        }
        @Override public int hashCode() { return Objects.hash(child,parent,referenced,delete,update); }
    }
    final List<ForeignKey> references;
    final List<UniqueKey> unique;
    final Kind kind;
    final List<String> name,columns,primary;
    final String primaryName;
    final List<Field> fields;
    final String comment;
    final SequenceDefinition sequence;
    final IndexDefinition index;
    final Span commentHeader,commentClause;
    final AddLayout addition;
    final Span onlyKeyword;

    static final class AddLayout {
        Span first,open,close;
        int firstColumn;
        final List<Span> actions=new ArrayList<>(),keywords=new ArrayList<>();
        boolean grouped() { return open!=null && open.start!=open.end; }

        boolean groupFor(Dialect db) {
            switch (db) {
                case ORACLE: case TIBERO: return grouped() || !actions.isEmpty();
                case MYSQL: case MARIADB: return grouped();
                default: return false;
            }
        }

        void edits(SqlSyntax source,Dialect target,List<TextEdit> edits) {
            if (!DefinitionReader.columnKeyword(target))
                for (Span keyword:keywords) edits.add(new TextEdit(keyword,keyword.in(source.sql),"",Rule.DDL_ADD_COLUMN.id));
            boolean group=groupFor(target);
            if (group!=grouped()) {
                String prefix=group?"(":first.end==open.start && firstColumn==open.end?" ":"";
                edits.add(new TextEdit(open,open.in(source.sql),prefix,Rule.DDL_ADD_COLUMN.id));
                edits.add(new TextEdit(close,close.in(source.sql),group?")":"",Rule.DDL_ADD_COLUMN.id));
            }
            boolean repeat=!group && target.has(Dialect.Feature.MULTIPLE_ADD);
            for (Span action:actions) {
                if (repeat==(action.start!=action.end)) continue;
                edits.add(new TextEdit(action,action.in(source.sql),repeat?first.in(source.sql)+" ":"",Rule.DDL_ADD_COLUMN.id));
            }
        }
    }
    private final SchemaCatalog.Relation priorTable;
    private final SchemaCatalog.DropContract dropContract;

    boolean guardedDrop() { return dropContract!=null && dropContract.ifExists; }
    String dropGroup() { return dropContract==null?"":dropContract.independentGroup; }

    Definition(List<String> name,SequenceDefinition sequence,SchemaCatalog.DropContract dropContract) {
        this(Kind.DROP_SEQUENCE,name,Collections.emptyList(),Collections.emptyList(),null,Collections.emptyList(),
                null,null,null,sequence,null,Collections.emptyList(),null,null,null,dropContract,Collections.emptyList());
    }

    Definition(SchemaCatalog.Relation existing,SchemaCatalog.DropContract dropContract) {
        this(Kind.DROP_TABLE,existing.name,new ArrayList<>(existing.fields.keySet()),Collections.emptyList(),null,
                Collections.emptyList(),null,null,null,null,null,Collections.emptyList(),null,null,existing,dropContract,Collections.emptyList());
    }

    Definition(Kind kind,List<String> name,List<String> columns,List<String> primary,String primaryName,List<Field> fields,List<UniqueKey> unique,List<ForeignKey> references) {
        this(kind,name,columns,primary,primaryName,fields,null,null,null,null,null,unique,null,null,null,null,references);
    }

    Definition(SchemaCatalog.Relation existing,List<String> columns,List<Field> added,AddLayout addition,Span onlyKeyword) {
        this(Kind.ADD_COLUMN,existing.name,columns,Collections.emptyList(),null,added,
                null,null,null,null,null,Collections.emptyList(),addition,onlyKeyword,existing,null,Collections.emptyList());
    }

    Definition(Kind kind,List<String> name,String comment,Span header,Span clause) {
        this(kind,name,Collections.emptyList(),Collections.emptyList(),null,Collections.emptyList(),comment,header,clause,null,null,Collections.emptyList());
    }

    Definition(List<String> name,SequenceDefinition sequence) {
        this(Kind.SEQUENCE,name,Collections.emptyList(),Collections.emptyList(),null,Collections.emptyList(),null,null,null,sequence,null,Collections.emptyList());
    }

    Definition(List<String> table,IndexDefinition index) {
        this(Kind.INDEX,table,Collections.emptyList(),Collections.emptyList(),null,Collections.emptyList(),null,null,null,null,index,Collections.emptyList());
    }

    private Definition(Kind kind,List<String> name,List<String> columns,List<String> primary,String primaryName,
                       List<Field> fields,String comment,Span header,Span clause,SequenceDefinition sequence,IndexDefinition index,List<UniqueKey> unique) {
        this(kind,name,columns,primary,primaryName,fields,comment,header,clause,sequence,index,unique,null,null,null,null,Collections.emptyList());
    }

    private Definition(Kind kind,List<String> name,List<String> columns,List<String> primary,String primaryName,
                       List<Field> fields,String comment,Span header,Span clause,SequenceDefinition sequence,IndexDefinition index,
                       List<UniqueKey> unique,AddLayout addition,Span onlyKeyword,SchemaCatalog.Relation priorTable,SchemaCatalog.DropContract dropContract,
                       List<ForeignKey> references) {
        this.references=Collections.unmodifiableList(new ArrayList<>(references));
        this.dropContract=dropContract;
        this.priorTable=priorTable;
        this.addition=addition; this.onlyKeyword=onlyKeyword;
        this.unique=Collections.unmodifiableList(new ArrayList<>(unique));
        this.kind=kind; this.name=name; this.columns=columns; this.primary=primary;
        this.primaryName=primaryName; this.fields=fields;
        this.comment=comment; this.commentHeader=header; this.commentClause=clause;
        this.sequence=sequence;
        this.index=index;
    }

    void verify(Definition target) throws SqlProblem {
        if (target==null || kind!=target.kind || !name.equals(target.name) || !columns.equals(target.columns) ||
                !primary.equals(target.primary) || !unique.equals(target.unique) || !references.equals(target.references) || !Objects.equals(primaryName,target.primaryName) || fields.size()!=target.fields.size())
            throw new SqlProblem("DDL_OBJECT_CONTRACT_CHANGED",0);
        if (!Objects.equals(dropContract,target.dropContract)) throw new SqlProblem("DDL_DROP_CONTRACT_CHANGED",0);
        if (kind==Kind.DROP_TABLE) {
            if (!priorTable.primaryKey.equals(target.priorTable.primaryKey) ||
                    !priorTable.candidateKeys.equals(target.priorTable.candidateKeys))
                throw new SqlProblem("DDL_DROP_CONTRACT_CHANGED",0);
            for (String field:columns) if (!priorTable.fields.get(field).sameDomain(target.priorTable.fields.get(field)))
                throw new SqlProblem("DDL_DROP_CONTRACT_CHANGED",0);
            return;
        }
        if (priorTable!=null && !priorTable.sameDeclaredShape(target.priorTable))
            throw new SqlProblem("DDL_ADD_TABLE_SHAPE_CHANGED",onlyKeyword.start);
        for (int i=0;i<fields.size();i++) if (!fields.get(i).sameDomain(target.fields.get(i)))
            throw new SqlProblem("DDL_COLUMN_CONTRACT_CHANGED",fields.get(i).typeSpan.start);
        if (!Objects.equals(comment,target.comment)) throw new SqlProblem("DDL_COMMENT_VALUE_CHANGED",commentClause.start);
        if (sequence!=null && !sequence.matches(target.sequence)) throw new SqlProblem("DDL_SEQUENCE_CONTRACT_CHANGED",0);
        if (index!=null && !index.matches(target.index)) throw new SqlProblem("DDL_INDEX_CONTRACT_CHANGED",0);
    }

    static String maximum(SqlType type) {
        return type.decimalMaximum().toPlainString();
    }

    List<TextEdit> edits(SqlSyntax original,DialectProfile profile) throws SqlProblem {
        if (guardedDrop()) DialectGrammar.requireDropGuard(profile,0);
        if (kind==Kind.DROP_SEQUENCE) {
            SequenceDefinition.requireSupport(profile,0);
            return Collections.emptyList();
        }
        if (sequence!=null) return sequence.edits(original,profile);
        if (index!=null) return index.edits(original,profile,name.get(0));
        Dialect target=profile.dialect;
        if (comment!=null) return commentEdits(original,target);
        List<TextEdit> edits=new ArrayList<>();
        if (kind==Kind.ADD_COLUMN) {
            addition.edits(original,target,edits);
            if (target==Dialect.POSTGRESQL && onlyKeyword.start==onlyKeyword.end)
                edits.add(new TextEdit(onlyKeyword,"","ONLY ",Rule.DDL_ADD_COLUMN.id));
            else if (target!=Dialect.POSTGRESQL && onlyKeyword.start!=onlyKeyword.end)
                edits.add(new TextEdit(onlyKeyword,onlyKeyword.in(original.sql),"",Rule.DDL_ADD_COLUMN.id));
        }
        for (Field field:fields) {
            if (field.type.binaryCapacity() && !field.type.unpaddedBytes(profile))
                throw new SqlProblem("DDL_BINARY_STORAGE_REQUIRED",field.typeSpan.start);
            TextEdit type=field.type.binaryCapacity()?null:typeEdit(original,field,target);
            if (type!=null) edits.add(type);
            TextEdit guard=guardEdit(original,field,target);
            if (guard!=null) edits.add(guard);
            if (target==Dialect.SQLSERVER && !field.required && !field.explicitNull && !primary.contains(field.name))
                edits.add(new TextEdit(field.nullableAnchor,""," NULL",Rule.DDL_NULLABILITY.id));
        }
        return edits;
    }

    private List<TextEdit> commentEdits(SqlSyntax original,Dialect target) throws SqlProblem {
        if (target==Dialect.SQLSERVER || target.has(Dialect.Feature.ALTER_TABLE_COMMENT) && kind==Kind.COLUMN_COMMENT)
            throw new SqlProblem("DDL_COMMENT_STORAGE_REQUIRED",commentHeader.start);
        if (original.dialect.has(Dialect.Feature.ALTER_TABLE_COMMENT)==target.has(Dialect.Feature.ALTER_TABLE_COMMENT)) return Collections.emptyList();
        String header=commentHeader.in(original.sql),clause=commentClause.in(original.sql);
        boolean alter=original.dialect.has(Dialect.Feature.ALTER_TABLE_COMMENT);
        if (!Token.sameWord(header,alter?"ALTER TABLE":"COMMENT ON TABLE") ||
                (alter ? !Token.sameWord(clause,"COMMENT") && !Token.sameWord(clause,"COMMENT =") &&
                         !Token.sameWord(clause,"COMMENT=") : !Token.sameWord(clause,"IS")))
            throw new SqlProblem("DDL_COMMENT_TRIVIA_REQUIRED",commentHeader.start);
        return Arrays.asList(commentEdit(commentHeader,header,alter?"COMMENT ON TABLE":"ALTER TABLE"),
                commentEdit(commentClause,clause,alter?"IS":"COMMENT"));
    }

    private static TextEdit commentEdit(Span span,String before,String after) {
        if (Character.isLowerCase(before.charAt(0))) after=after.toLowerCase(Locale.ROOT);
        return new TextEdit(span,before,after,Rule.DDL_COMMENT.id);
    }

    private static TextEdit typeEdit(SqlSyntax syntax,Field field,Dialect target) throws SqlProblem {
        SqlType type=field.type;
        String before=field.typeSpan.in(syntax.sql);
        String desired;
        if (type.integer!=null) {
            if (target.has(Dialect.Feature.NUMBER_INTEGER)) throw new SqlProblem("DDL_INTEGER_DOMAIN_REQUIRED",field.typeSpan.start);
            if (IntegerType.column(target,before)==type.integer) return null;
            desired=type.integer.columnSpelling(target);
            if (desired==null) throw new SqlProblem("DDL_INTEGER_DOMAIN_REQUIRED",field.typeSpan.start);
        } else {
            if (!type.knownNumericDomain(target)) throw new SqlProblem("DDL_DECIMAL_DOMAIN_LOSS",field.typeSpan.start);
            if (target.decimalCast(before)) return null;
            desired=target.decimalCast;
        }
        if (before.equals(before.toLowerCase(Locale.ROOT))) desired=desired.toLowerCase(Locale.ROOT);
        return new TextEdit(field.typeSpan,before,desired,Rule.DDL_TYPE.id);
    }

    private static TextEdit guardEdit(SqlSyntax syntax,Field field,Dialect target) throws SqlProblem {
        if (field.type.binaryCapacity() || field.type.integer!=null || syntax.dialect==target) return null;
        if (!field.finite && target!=Dialect.POSTGRESQL) throw new SqlProblem("DDL_NUMERIC_FINITE_DOMAIN_REQUIRED",field.typeSpan.start);
        if (target==Dialect.POSTGRESQL) {
            String column="\""+field.name.replace("\"","\"\"")+"\"";
            return new TextEdit(field.guard,""," CHECK ("+column+" <= "+maximum(field.type)+")",Rule.DDL_FINITE.id);
        }
        if (field.guard.start==field.guard.end) return null;
        String before=field.guard.in(syntax.sql);
        if (before.indexOf('\n')>=0 || before.indexOf('\r')>=0) throw new SqlProblem("DDL_CONSTRAINT_TRIVIA_REQUIRED",field.guard.start);
        return new TextEdit(field.guard,before,"",Rule.DDL_FINITE.id);
    }
}
