package io.utililabs.jsm.sql;

import io.utililabs.jsm.source.Span;
import io.utililabs.jsm.sql.Definition.ForeignKey;
import io.utililabs.jsm.sql.Definition.ForeignKey.Action;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.*;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.schema.Sequence;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.alter.Alter;
import net.sf.jsqlparser.statement.alter.AlterExpression;
import net.sf.jsqlparser.statement.alter.AlterOperation;
import net.sf.jsqlparser.statement.comment.Comment;
import net.sf.jsqlparser.statement.create.index.CreateIndex;
import net.sf.jsqlparser.statement.create.table.*;
import net.sf.jsqlparser.statement.create.sequence.CreateSequence;
import net.sf.jsqlparser.statement.create.view.CreateView;
import net.sf.jsqlparser.statement.select.PlainSelect;

/** Reads only the DDL clauses for which the target catalog and result domains can be compared. */
final class DefinitionReader {
    private final QueryReader reader;
    private final SqlCursor cursor;
    private final Dialect db;
    private final ExpressionReader names;
    private List<String> owner;
    private final Set<String> declaredColumns=new HashSet<>();

    DefinitionReader(QueryReader reader) throws SqlProblem {
        this.reader=reader; this.cursor=reader.cursor; this.db=cursor.syntax.dialect;
        names=new ExpressionReader(reader,new RelationScope(new PlainSelect(),reader,null,Collections.emptyMap(),0),
                Collections.emptyMap(),0);
    }

    Definition drop(net.sf.jsqlparser.statement.drop.Drop drop) throws SqlProblem {
        boolean sequence=Token.sameWord("SEQUENCE",drop.getType());
        if (!sequence && !Token.sameWord("TABLE",drop.getType()) || drop.isUsingTemporary() ||
                drop.isMaterialized() || present(drop.getParameters()))
            throw cursor.problem("DDL_DROP_FORM_REQUIRED");
        cursor.expect("DROP"); cursor.expect(sequence?"SEQUENCE":"TABLE");
        if (drop.isIfExists()) {
            DialectGrammar.requireDropGuard(cursor.syntax.profile,cursor.position());
            cursor.expect("IF"); cursor.expect("EXISTS");
        }
        Definition first=dropItem(drop.getName(),sequence,drop.isIfExists());
        if (cursor.at(",")) {
            DialectProfile profile=cursor.syntax.profile;
            if (!profile.baselineFamily() || db==Dialect.ORACLE || db==Dialect.TIBERO)
                throw cursor.problem("DDL_DROP_LIST_VERSION_REQUIRED");
            String group=first.dropGroup();
            if (group.isEmpty()) throw cursor.problem("DDL_DROP_GROUP_REQUIRED");
            Set<List<String>> seen=new HashSet<>();
            seen.add(first.name);
            while (cursor.at(",")) {
                cursor.take();
                int index=cursor.index();
                List<Token> code=cursor.syntax.active;
                if (index+2>=code.size()) throw cursor.problem("DDL_DROP_FORM_REQUIRED");
                Table table=new Table(dropIdentifier(code.get(index)),dropIdentifier(code.get(index+2)));
                Definition next=dropItem(table,sequence,drop.isIfExists());
                if (!group.equals(next.dropGroup()) || !seen.add(next.name))
                    throw cursor.problem("DDL_DROP_GROUP_REQUIRED");
                reader.contract.additionalDrops.add(next);
            }
        }
        reader.contract.register(names);
        return first;
    }

    private String dropIdentifier(Token token) throws SqlProblem {
        if (token.kind!=Token.Kind.WORD && token.kind!=Token.Kind.IDENTIFIER)
            throw new SqlProblem("DDL_DROP_FORM_REQUIRED",token.span.start);
        return token.span.in(cursor.syntax.sql);
    }

    private Definition dropItem(Table table,boolean sequence,boolean conditional) throws SqlProblem {
        List<String> mapped=object(table);
        SchemaCatalog.DropContract approval=reader.schema.dropContract(owner);
        if (approval!=null && conditional!=approval.ifExists)
            throw cursor.problem("DDL_DROP_GUARD_CONTRACT_REQUIRED");
        if (sequence) {
            SequenceDefinition.requireSupport(cursor.syntax.profile,0);
            SequenceDefinition generator=reader.schema.sequence(owner);
            if (owner.size()!=2 || generator==null || approval==null)
                throw cursor.problem("DDL_DROP_CONTRACT_REQUIRED");
            if (!owner.equals(mapped)) throw cursor.problem("OBJECT_MAPPING_WRITE_REQUIRED");
            return new Definition(mapped,generator,approval);
        }
        SchemaCatalog.Relation relation=reader.schema.lookup(owner);
        reader.schema.requireReferenceEvidence(true,true,cursor.position());
        if (owner.size()!=2 || approval==null || relation==null ||
                relation.fields.values().stream().anyMatch(field->!field.writableDomain(db)))
            throw cursor.problem("DDL_DROP_CONTRACT_REQUIRED");
        return new Definition(reader.mappings.relation(relation),approval);
    }

    Definition table(CreateTable table) throws SqlProblem {
        if (table.isOrReplace() || table.isIfNotExists() || table.getSelect()!=null || table.getLikeTable()!=null ||
                present(table.getCreateOptionsStrings()) || present(table.getTableOptionsStrings()) ||
                !present(table.getColumnDefinitions()))
            throw cursor.problem("DDL_TABLE_CLAUSE_REQUIRED");
        cursor.expect("CREATE"); cursor.expect("TABLE");
        List<String> name=object(table.getTable());
        cursor.expect("(");
        List<Definition.Field> fields=new ArrayList<>();
        Set<String> columns=new LinkedHashSet<>();
        List<String> primary=new ArrayList<>();
        List<Definition.UniqueKey> unique=new ArrayList<>();
        for (ColumnDefinition column:table.getColumnDefinitions()) {
            if (!fields.isEmpty()) cursor.expect(",");
            Definition.Field field=column(column,primary,unique);
            if (!columns.add(field.name)) throw cursor.problem("DDL_COLUMN_CONFLICT");
            fields.add(field);
        }
        List<ForeignKey> references=new ArrayList<>();
        Map<String,Definition.Field> byName=new HashMap<>();
        for (Definition.Field field:fields) byName.put(field.name,field);
        String primaryName=null;
        Set<String> constraintNames=new HashSet<>();
        if (present(table.getIndexes())) for (Index index:table.getIndexes()) {
            boolean foreign=index instanceof ForeignKeyIndex;
            boolean pk=index!=null && Token.sameWord("PRIMARY KEY",index.getType());
            List<String> components=SchemaCatalog.keyParts(index,cursor.position());
            if (components.isEmpty() ||
                    (pk?!primary.isEmpty():!foreign && !Token.sameWord("UNIQUE",index.getType())))
                throw cursor.problem("DDL_CONSTRAINT_CONTRACT_REQUIRED");
            cursor.expect(",");
            String constraint=null;
            if (cursor.at("CONSTRAINT")) {
                cursor.take();
                constraint=logical(index.getName());
                if (!constraintNames.add(constraint)) throw cursor.problem("DDL_CONSTRAINT_CONTRACT_REQUIRED");
            } else if (index.getName()!=null) throw cursor.problem("DDL_CONSTRAINT_CONTRACT_REQUIRED");
            if (pk) {
                cursor.expect("PRIMARY"); cursor.expect("KEY");
                primaryName=constraint;
            } else if (foreign) {
                cursor.expect("FOREIGN"); cursor.expect("KEY");
            } else cursor.expect("UNIQUE");
            cursor.expect("(");
            Set<String> parts=new LinkedHashSet<>();
            for (String key:components) {
                if (!parts.isEmpty()) cursor.expect(",");
                if (key==null || !declaredColumns.contains(SchemaCatalog.identifier(key,db)))
                    throw cursor.problem("DDL_KEY_COLUMN_REQUIRED");
                String column=columnName(key);
                if (!columns.contains(column) || !parts.add(column)) throw cursor.problem("DDL_KEY_COLUMN_REQUIRED");
            }
            cursor.expect(")");
            if (pk) primary.addAll(parts);
            else if (foreign) references.add(reference((ForeignKeyIndex)index,
                    new Definition.UniqueKey(constraint,new ArrayList<>(parts)),byName));
            else unique.add(new Definition.UniqueKey(constraint,new ArrayList<>(parts)));
        }
        cursor.expect(")");
        Set<String> required=new HashSet<>(primary);
        for (Definition.Field field:fields) {
            if (field.type.binaryCapacity() && (primary.contains(field.name) ||
                    unique.stream().anyMatch(key->key.columns.contains(field.name)) ||
                    references.stream().anyMatch(link->link.child.columns.contains(field.name))))
                throw new SqlProblem("DDL_BINARY_KEY_REQUIRED",field.typeSpan.start);
            if (field.explicitNull && required.contains(field.name)) throw new SqlProblem("DDL_COLUMN_CONSTRAINT_REQUIRED",field.typeSpan.start);
            if (db==Dialect.SQLSERVER && !field.required && !field.explicitNull && !required.contains(field.name))
                throw new SqlProblem("DDL_COLUMN_NULLABILITY_REQUIRED",field.typeSpan.start);
            if (field.required) required.add(field.name);
            if (field.defaultValue!=null && field.defaultValue.nullability()==TypedValue.Nullability.NULL_ONLY &&
                    required.contains(field.name))
                throw new SqlProblem("DDL_DEFAULT_CONTRACT_REQUIRED",field.typeSpan.start);
        }
        Set<Set<String>> seen=new HashSet<>();
        if (!primary.isEmpty()) seen.add(new HashSet<>(primary));
        for (int i=0;i<unique.size();i++) {
            Definition.UniqueKey key=unique.get(i);
            boolean nullable=!required.containsAll(key.columns);
            Dialect.UniqueNulls nulls=db.uniqueNulls(key.columns.size(),nullable);
            if (nulls==Dialect.UniqueNulls.UNKNOWN || !seen.add(new HashSet<>(key.columns)))
                throw cursor.problem("DDL_CONSTRAINT_CONTRACT_REQUIRED");
            if (nullable) unique.set(i,new Definition.UniqueKey(key.name,key.columns,nulls));
        }
        Set<ForeignKey> links=new HashSet<>();
        for (ForeignKey link:references) {
            if (!links.add(link)) throw cursor.problem("DDL_FOREIGN_ACTION_REQUIRED");
            for (String column:link.child.columns) {
                Definition.Field field=byName.get(column);
                boolean mandatory=required.contains(column);
                if (!link.delete.accepts(field,mandatory) || !link.update.accepts(field,mandatory))
                    throw cursor.problem("DDL_FOREIGN_ACTION_REQUIRED");
            }
            // Resolve a self-reference against the complete declaration, including
            // keys that follow the FK. A previous schema snapshot cannot certify it.
            boolean self=name.equals(link.parent);
            if (self && !primary.equals(link.referenced) &&
                    unique.stream().noneMatch(key->key.columns.equals(link.referenced)))
                throw cursor.problem("DDL_FOREIGN_KEY_REQUIRED");
            if ((self || references.size()>1) && (link.delete.changesRows() || link.update.changesRows()))
                throw cursor.problem("DDL_CASCADE_PATH_REQUIRED");
        }
        reader.contract.register(names);
        return new Definition(Definition.Kind.TABLE,name,new ArrayList<>(columns),primary,primaryName,fields,unique,references);
    }

    private ForeignKey reference(ForeignKeyIndex fk,Definition.UniqueKey child,
                                 Map<String,Definition.Field> fields) throws SqlProblem {
        cursor.expect("REFERENCES");
        Table table=fk.getTable();
        List<?> rawKeys=fk.getReferencedColumnNames();
        List<String> keys=rawKeys==null?Collections.emptyList():SqlSyntax.astSnapshot(rawKeys,String.class,cursor.position());
        if (table==null || table.getAlias()!=null || keys.size()!=child.columns.size())
            throw cursor.problem("DDL_FOREIGN_KEY_REQUIRED");
        List<String> raw=SchemaCatalog.tableName(table,db);
        boolean self=raw.equals(owner);
        SchemaCatalog.Relation parent=self?null:reader.schema.lookup(raw);
        if (!self && (parent==null || !raw.equals(parent.name) ||
                reader.mappings.table(raw).equals(reader.mappings.table(owner))))
            throw cursor.problem("DDL_FOREIGN_PARENT_REQUIRED");
        List<String> identity=objectIdentity(table,raw);
        cursor.expect("(");
        List<String> original=new ArrayList<>(),mapped=new ArrayList<>();
        for (String key:keys) {
            if (!original.isEmpty()) cursor.expect(",");
            String column=SchemaCatalog.identifier(key,db);
            String target=reader.mappings.column(raw,column);
            Definition.Field local=fields.get(child.columns.get(original.size()));
            SqlType domain;
            boolean finite;
            if (self) {
                Definition.Field source=fields.get(target);
                if (!declaredColumns.contains(column) || source==null)
                    throw cursor.problem("DDL_FOREIGN_KEY_REQUIRED");
                domain=source.type;
                finite=source.finite;
            } else {
                SchemaCatalog.Field source=parent.fields.get(column);
                if (source==null || !source.plain) throw cursor.problem("DDL_FOREIGN_DOMAIN_REQUIRED");
                domain=source.type;
                finite=source.finite;
            }
            if (domain==null || local==null || !local.type.sameNumericDomain(domain) ||
                    domain.needsFiniteEvidence(db) && !finite)
                throw cursor.problem("DDL_FOREIGN_DOMAIN_REQUIRED");
            original.add(column);
            names.objectName(key,target);
            mapped.add(target);
        }
        cursor.expect(")");
        if (!self && !parent.declaresKey(original) || new HashSet<>(mapped).size()!=mapped.size())
            throw cursor.problem("DDL_FOREIGN_KEY_REQUIRED");
        Action delete=Action.IMPLICIT,update=Action.IMPLICIT;
        while (cursor.at("ON")) {
            cursor.take();
            if (cursor.at("DELETE") && delete==Action.IMPLICIT) {
                cursor.take(); delete=action(false);
            } else if (cursor.at("UPDATE") && update==Action.IMPLICIT) {
                cursor.take(); update=action(true);
            } else throw cursor.problem("DDL_FOREIGN_ACTION_REQUIRED");
        }
        return new ForeignKey(child,identity,mapped,delete,update);
    }

    private Action action(boolean update) throws SqlProblem {
        if (db==Dialect.TIBERO || update && db==Dialect.ORACLE)
            throw cursor.problem("DDL_FOREIGN_ACTION_REQUIRED");
        if (cursor.at("CASCADE")) { cursor.take(); return Action.CASCADE; }
        if (cursor.at("SET")) {
            cursor.take();
            if (cursor.at("DEFAULT")) {
                cursor.syntax.observe(SqlPlan.Feature.FOREIGN_SET_DEFAULT);
                SqlPlan.Feature.FOREIGN_SET_DEFAULT.require(cursor.syntax.profile,cursor.position());
                cursor.take();
                return Action.SET_DEFAULT;
            }
            cursor.expect("NULL");
            return Action.SET_NULL;
        }
        if (db!=Dialect.ORACLE && cursor.at("NO")) {
            cursor.take(); cursor.expect("ACTION"); return Action.NO_ACTION;
        }
        if (db!=Dialect.ORACLE && db!=Dialect.SQLSERVER && cursor.at("RESTRICT")) {
            cursor.take(); return Action.RESTRICT;
        }
        throw cursor.problem("DDL_FOREIGN_ACTION_REQUIRED");
    }

    Definition sequence(CreateSequence create) throws SqlProblem {
        Sequence object=create.getSequence();
        if (object==null || object.getSchemaName()==null || object.getDatabase()!=null &&
                object.getDatabase().getDatabaseName()!=null)
            throw cursor.problem("SEQUENCE_QUALIFIED_NAME_REQUIRED");
        cursor.expect("CREATE"); cursor.expect("SEQUENCE");
        String schema=logical(object.getSchemaName());
        cursor.expect(".");
        String name=logical(object.getName());
        SequenceDefinition sequence=SequenceDefinition.read(cursor);
        reader.contract.register(names);
        return new Definition(Arrays.asList(schema,name),sequence);
    }

    Definition index(CreateIndex create) throws SqlProblem {
        return index(create,false);
    }

    // A supplied schema describes an installed index. Deployment SQL must
    // independently prove that the name is free and the requested key is safe.
    Definition index(CreateIndex create,boolean installed) throws SqlProblem {
        Index index=create.getIndex();
        if (index==null || create.isUsingIfNotExists() || present(create.getTailParameters()) ||
                index.getUsing()!=null || present(index.getIndexSpec()) || !present(index.getColumns()) ||
                index.getColumns().size()>8)
            throw cursor.problem("DDL_INDEX_FORM_REQUIRED");
        cursor.expect("CREATE");
        boolean unique=cursor.at("UNIQUE");
        if (unique) cursor.take();
        Span nonclustered=null;
        if (cursor.at("NONCLUSTERED") && db==Dialect.SQLSERVER) nonclustered=cursor.take().span;
        if (index.getType()!=null && !index.getType().isEmpty() &&
                !(unique && Token.sameWord(index.getType(),"UNIQUE")) &&
                !(nonclustered!=null && Token.sameWord(index.getType(),"NONCLUSTERED")))
            throw cursor.problem("DDL_INDEX_FORM_REQUIRED");
        cursor.expect("INDEX");
        List<?> indexName=index.getNameParts();
        if (indexName==null || !(installed && indexName.size()==1) &&
                indexName.size()!=(db.has(Dialect.Feature.OWNER_QUALIFIED_INDEX)?2:1))
            throw cursor.problem("DDL_INDEX_NAMESPACE_REQUIRED");
        int at=cursor.position();
        Span qualifier=new Span(at,at);
        String owner=null;
        if (indexName.size()==2) {
            Token spelling=cursor.expect(SqlSyntax.namePart(indexName,0,at));
            Token dot=cursor.expect(".");
            if (spelling.span.end!=dot.span.start) throw cursor.problem("DDL_INDEX_NAMESPACE_TRIVIA_REQUIRED");
            owner=SchemaCatalog.identifier(spelling.span.in(cursor.syntax.sql),db);
            qualifier=new Span(spelling.span.start,dot.span.end);
        }
        String name=logical(SqlSyntax.namePart(indexName,indexName.size()-1,cursor.position()));
        cursor.expect("ON");
        List<String> table=object(create.getTable());
        if (table.size()!=2 && !(installed && table.size()==1 && owner==null) ||
                owner==null && table.size()==2 && db.has(Dialect.Feature.OWNER_QUALIFIED_INDEX) ||
                owner!=null && !owner.equals(this.owner.get(0)))
            throw cursor.problem("DDL_INDEX_NAMESPACE_REQUIRED");
        SchemaCatalog.Relation relation=reader.schema.lookup(create.getTable(),db);
        IndexDefinition.Evidence evidence=relation==null?null:relation.availableIndexes.get(name);
        if (relation==null || installed && !relation.ordinaryDdl || !installed && evidence==null)
            throw new SqlProblem("DDL_INDEX_ENVIRONMENT_REQUIRED",at);
        if (!installed && unique && evidence.uniqueKey.isEmpty()) throw new SqlProblem("DDL_INDEX_FORM_REQUIRED",at);
        if (!installed && !unique && !evidence.uniqueKey.isEmpty()) throw new SqlProblem("DDL_INDEX_UNIQUE_EVIDENCE_REQUIRED",at);
        cursor.expect("(");
        List<IndexDefinition.Key> keys=new ArrayList<>();
        List<String> physical=new ArrayList<>();
        Set<String> distinct=new HashSet<>();
        for (Object part:SqlSyntax.astCells(index.getColumns(),cursor.position())) {
            if (!keys.isEmpty()) cursor.expect(",");
            if (!(part instanceof Index.ColumnParams)) throw cursor.problem("DDL_INDEX_KEY_REQUIRED");
            Index.ColumnParams column=(Index.ColumnParams)part;
            String key=columnName(column.getColumnName());
            boolean descending=cursor.at("DESC");
            if (descending || cursor.at("ASC")) cursor.take();
            if (descending) cursor.syntax.observe(SqlPlan.Feature.DESC_INDEX);
            if (descending && !IndexDefinition.supportsDescending(cursor.syntax.profile))
                throw cursor.problem("DDL_INDEX_SORT_PROFILE_REQUIRED");
            String original=SchemaCatalog.identifier(column.getColumnName(),db);
            physical.add(original);
            SchemaCatalog.Field field=relation.fields.get(original);
            if (field==null || field.type==null || !field.plain ||
                    !installed && !field.notNull && !original.equals(evidence.notNullFilter) && !unique ||
                    !field.type.knownNumericDomain(db) || unique && field.type.needsFiniteEvidence(db) && !field.finite ||
                    !distinct.add(key))
                throw cursor.problem("DDL_INDEX_KEY_DOMAIN_REQUIRED");
            keys.add(new IndexDefinition.Key(key,field.type,descending,field.notNull));
        }
        cursor.expect(")");
        if (!installed && unique && !physical.equals(evidence.uniqueKey)) throw cursor.problem("DDL_INDEX_UNIQUE_EVIDENCE_REQUIRED");
        String filter=null;
        if (cursor.at("WHERE")) {
            if ((db!=Dialect.POSTGRESQL && db!=Dialect.SQLSERVER) || !cursor.syntax.profile.baselineFamily() ||
                    !installed && evidence.notNullFilter==null) throw cursor.problem("DDL_INDEX_FILTER_EVIDENCE_REQUIRED");
            cursor.take();
            int position=cursor.index();
            if (cursor.finished()) throw cursor.problem("DDL_INDEX_FILTER_EVIDENCE_REQUIRED");
            String raw=cursor.syntax.active.get(position).span.in(cursor.syntax.sql);
            String filterColumn=SchemaCatalog.identifier(raw,db);
            if (!installed && !evidence.notNullFilter.equals(filterColumn) || !physical.contains(filterColumn))
                throw cursor.problem("DDL_INDEX_FILTER_EVIDENCE_REQUIRED");
            filter=columnName(raw);
            cursor.expect("IS"); cursor.expect("NOT"); cursor.expect("NULL");
        } else if (!installed && evidence.notNullFilter!=null) throw cursor.problem("DDL_INDEX_FILTER_EVIDENCE_REQUIRED");
        reader.contract.register(names);
        boolean nullable=false;
        for (IndexDefinition.Key key:keys) if (!key.required && !key.column.equals(filter)) nullable=true;
        Dialect.UniqueNulls policy=db.uniqueNulls(keys.size(),nullable);
        if (policy==Dialect.UniqueNulls.UNKNOWN) throw cursor.problem("DDL_INDEX_KEY_DOMAIN_REQUIRED");
        reader.contract.declaredOwner=this.owner;
        return new Definition(table,new IndexDefinition(name,keys,qualifier,nonclustered,unique,filter,policy));
    }

    Definition view(CreateView view) throws SqlProblem {
        if (view.isOrReplace() || view.isMaterialized() || view.isIfNotExists() || view.getSelect()==null)
            throw cursor.problem("DDL_VIEW_CLAUSE_REQUIRED");
        cursor.expect("CREATE"); cursor.expect("VIEW");
        List<String> name=object(view.getView());
        List<String> columns=new ArrayList<>();
        List<String> declared=new ArrayList<>();
        if (present(view.getColumnNames())) {
            cursor.expect("(");
            for (Object item:SqlSyntax.astCells(view.getColumnNames(),cursor.position())) {
                Column column=SqlSyntax.astPart(item,Column.class,cursor.position());
                if (column.getColumnName()==null || column.getTable()!=null && column.getTable().getName()!=null)
                    throw cursor.problem("DDL_VIEW_COLUMN_REQUIRED");
                if (!columns.isEmpty()) cursor.expect(",");
                declared.add(SchemaCatalog.identifier(column.getColumnName(),db));
                columns.add(columnName(column.getColumnName()));
            }
            cursor.expect(")");
        }
        cursor.expect("AS");
        QueryContract.Node result=reader.query(view.getSelect(),Collections.emptyMap(),null,1,false,!columns.isEmpty());
        if (!columns.isEmpty() && columns.size()!=result.columns.size()) throw cursor.problem("DDL_VIEW_COLUMN_COUNT_REQUIRED");
        if (columns.isEmpty()) for (QueryContract.Column column:result.columns) columns.add(column.label);
        requireViewNames(columns,reader.target);
        requireViewNames(declared.isEmpty()?columns:declared,db);
        if (!reader.contract.closedRead() || !cursor.syntax.bindings.isEmpty())
            throw cursor.problem("DDL_VIEW_ACCESS_CONTRACT_REQUIRED");
        reader.contract.declaredOwner=owner;
        reader.contract.declaredView=reader.rowShape(owner,result,declared);
        reader.contract.register(names);
        return new Definition(Definition.Kind.VIEW,name,columns,Collections.emptyList(),null,Collections.emptyList(),Collections.emptyList(),Collections.emptyList());
    }

    private void requireViewNames(List<String> names,Dialect dialect) throws SqlProblem {
        Set<String> distinct=RelationScope.reviewCase(dialect)?new TreeSet<>(String.CASE_INSENSITIVE_ORDER):new HashSet<>();
        for (String name:names)
            if (name==null || name.isEmpty() || !distinct.add(name)) throw cursor.problem("DDL_VIEW_COLUMN_REQUIRED");
    }

    Definition comment(Comment ast) throws SqlProblem {
        if (db.has(Dialect.Feature.ALTER_TABLE_COMMENT) || db==Dialect.SQLSERVER || ast.getComment()==null || ast.getView()!=null ||
                (ast.getTable()==null)==(ast.getColumn()==null))
            throw cursor.problem("DDL_COMMENT_STORAGE_REQUIRED");
        int start=cursor.expect("COMMENT").span.start;
        cursor.expect("ON");
        boolean column=ast.getColumn()!=null;
        Span header=new Span(start,cursor.expect(column?"COLUMN":"TABLE").span.end);
        List<String> name=new ArrayList<>(object(column?ast.getColumn().getTable():ast.getTable()));
        if (column) {
            cursor.expect(".");
            name.add(columnName(ast.getColumn().getColumnName()));
        }
        Span clause=cursor.expect("IS").span;
        return comment(column?Definition.Kind.COLUMN_COMMENT:Definition.Kind.TABLE_COMMENT,name,header,clause,
                ast.getComment().toString());
    }

    Definition alter(Alter ast) throws SqlProblem {
        if (ast==null || ast.isUseTableIfExists() || ast.getAlterExpressions()==null || ast.getAlterExpressions().isEmpty())
            throw cursor.problem("DDL_ALTER_CONTRACT_REQUIRED");
        List<AlterExpression> clauses=SqlSyntax.astSnapshot(ast.getAlterExpressions(),AlterExpression.class,cursor.position());
        if (clauses.isEmpty()) throw cursor.problem("DDL_ALTER_CONTRACT_REQUIRED");
        AlterExpression expression=clauses.get(0);
        AlterOperation op=expression.getOperation();
        if (op==AlterOperation.ADD) return addColumns(ast,clauses);
        if (clauses.size()!=1) throw cursor.problem("DDL_ALTER_CONTRACT_REQUIRED");
        if (!db.has(Dialect.Feature.ALTER_TABLE_COMMENT) || ast.isUseOnly())
            throw cursor.problem("DDL_ALTER_CONTRACT_REQUIRED");
        if (op!=AlterOperation.COMMENT && op!=AlterOperation.COMMENT_WITH_EQUAL_SIGN)
            throw cursor.problem("DDL_ALTER_CONTRACT_REQUIRED");
        int start=cursor.expect("ALTER").span.start;
        Span header=new Span(start,cursor.expect("TABLE").span.end);
        List<String> name=object(ast.getTable());
        start=cursor.expect("COMMENT").span.start;
        if (op==AlterOperation.COMMENT_WITH_EQUAL_SIGN) cursor.expect("=");
        return comment(Definition.Kind.TABLE_COMMENT,name,header,new Span(start,cursor.previousEnd()),expression.getCommentText());
    }

    static boolean columnKeyword(Dialect db) {
        return db==Dialect.POSTGRESQL || db==Dialect.MYSQL || db==Dialect.MARIADB;
    }

    private Definition addColumns(Alter ast,List<AlterExpression> clauses) throws SqlProblem {
        if (db==Dialect.TIBERO && !cursor.syntax.profile.baselineFamily() || ast.isUseOnly() && db!=Dialect.POSTGRESQL ||
                db==Dialect.POSTGRESQL && reader.target!=db && !ast.isUseOnly())
            throw cursor.problem("DDL_ADD_COLUMN_SCOPE_REQUIRED");
        cursor.expect("ALTER"); cursor.expect("TABLE");
        int start=cursor.position();
        Span only=ast.isUseOnly()?cursor.expect("ONLY").span:new Span(start,start);
        object(ast.getTable());
        SchemaCatalog.Relation existing=reader.schema.lookup(owner);
        if (existing==null || !existing.ordinaryDdl || !existing.name.equals(owner))
            throw cursor.problem("DDL_ADD_TABLE_EVIDENCE_REQUIRED");
        declaredColumns.addAll(existing.fields.keySet());
        existing=reader.mappings.relation(existing);
        List<String> shape=new ArrayList<>(existing.fields.keySet());
        Set<String> occupied=new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        occupied.addAll(shape);
        List<Definition.Field> additions=new ArrayList<>();
        Definition.AddLayout layout=new Definition.AddLayout();
        for (AlterExpression clause:clauses) {
            if (clause==null || clause.getOperation()!=AlterOperation.ADD || clause.isUseIfNotExists() ||
                    clause.getColDataTypeList()==null || clause.getColDataTypeList().size()!=1)
                throw cursor.problem("DDL_ADD_COLUMN_SCOPE_REQUIRED");
            boolean first=additions.isEmpty();
            if (!first) cursor.expect(",");
            boolean action=first || !layout.grouped() && db.has(Dialect.Feature.MULTIPLE_ADD);
            if (!first && !action && !layout.grouped() && db!=Dialect.SQLSERVER)
                throw cursor.problem("DDL_ADD_COLUMN_SCOPE_REQUIRED");
            int at=cursor.position();
            if (action) {
                Span add=cursor.expect("ADD").span;
                if (first) layout.first=add;
                else layout.actions.add(add);
            } else layout.actions.add(new Span(at,at));
            if (action && cursor.at("COLUMN")) {
                if (!columnKeyword(db)) throw cursor.problem("DDL_ADD_COLUMN_FORM_REQUIRED");
                layout.keywords.add(cursor.take().span);
            }
            if (first) {
                int begin=cursor.position();
                if (cursor.at("(") && (db==Dialect.POSTGRESQL || db==Dialect.SQLSERVER))
                    throw cursor.problem("DDL_ADD_COLUMN_FORM_REQUIRED");
                layout.open=cursor.at("(")?cursor.take().span:new Span(begin,begin);
                layout.firstColumn=cursor.position();
            }
            List<String> primary=new ArrayList<>();
            List<Definition.UniqueKey> unique=new ArrayList<>();
            ColumnDefinition addition=SqlSyntax.astAt(clause.getColDataTypeList(),0,ColumnDefinition.class,cursor.position());
            SchemaCatalog.requireColumnParts(addition,cursor.position());
            Definition.Field added=column(addition,primary,unique);
            // A nullable default can affect only future writes on SQL Server.
            // A mandatory column must populate existing rows with the same exact constant.
            if (added.required!=(added.defaultValue!=null && added.defaultValue.nullability()==TypedValue.Nullability.NOT_NULL) ||
                    !primary.isEmpty() || !unique.isEmpty() ||
                    db==Dialect.SQLSERVER && !added.required && !added.explicitNull)
                throw new SqlProblem("DDL_ADD_COLUMN_EFFECT_REQUIRED",added.typeSpan.start);
            if (!occupied.add(added.name))
                throw new SqlProblem("DDL_ADD_COLUMN_EXISTS",added.typeSpan.start);
            shape.add(added.name);
            additions.add(added);
        }
        int end=cursor.previousEnd();
        layout.close=layout.grouped()?cursor.expect(")").span:new Span(end,end);
        reader.contract.register(names);
        return new Definition(existing,shape,additions,layout,only);
    }

    private Definition comment(Definition.Kind kind,List<String> name,Span header,Span clause,String parsed)
            throws SqlProblem {
        Token token=cursor.take();
        if (parsed==null || parsed.length()<2 || parsed.charAt(0)!='\'' || parsed.charAt(parsed.length()-1)!='\'')
            throw new SqlProblem("DDL_COMMENT_LITERAL_REQUIRED",token.span.start);
        String content=LiteralQuotes.read(token,cursor.syntax,parsed.substring(1,parsed.length()-1),"DDL_COMMENT_LITERAL_REQUIRED");
        if (content.isEmpty() || content.getBytes(StandardCharsets.UTF_8).length>1024 ||
                content.chars().anyMatch(c->c=='\\' || Character.isISOControl(c) || Character.isSurrogate((char)c)) ||
                content.trim().toUpperCase(Locale.ROOT).contains("NDB_TABLE="))
            throw new SqlProblem("DDL_COMMENT_LITERAL_REQUIRED",token.span.start);
        names.recordLiteral(token,content);
        reader.contract.register(names);
        return new Definition(kind,name,content,header,clause);
    }

    private Definition.Field column(ColumnDefinition ast,List<String> primary,List<Definition.UniqueKey> unique) throws SqlProblem {
        if (ast==null || ast.getColumnName()==null) throw cursor.problem("DDL_COLUMN_REQUIRED");
        String original=SchemaCatalog.identifier(ast.getColumnName(),db);
        if (!declaredColumns.add(original)) throw cursor.problem(cursor.syntax.ast instanceof Alter?
                "DDL_ADD_COLUMN_EXISTS":"DDL_COLUMN_CONFLICT");
        String name=columnName(ast.getColumnName());
        if (!reader.mappings.isEmpty()) {
            reader.contract.declaredOwner=owner;
            if (!original.equals(name)) {
                if (reader.contract.declaredNames.isEmpty()) reader.contract.declaredNames=new HashMap<>();
                reader.contract.declaredNames.put(name,original);
            }
        }
        ColDataType declared=ast.getColDataType();
        if (declared==null || declared.getDataType()==null) throw cursor.problem("DDL_COLUMN_TYPE_REQUIRED");
        String spelling=declared.getDataType();
        boolean combined=Token.keyword(spelling).endsWith(" UNSIGNED");
        if (combined) spelling=spelling.substring(0,spelling.length()-9);
        Span typeSpan=cursor.expect(spelling).span;
        SqlType type=SqlType.declaredColumn(declared,db);
        if (combined || cursor.at("UNSIGNED")) {
            IntegerType domain=IntegerType.column(db,spelling+" UNSIGNED");
            if (domain==null) throw cursor.problem("DDL_COLUMN_TYPE_REQUIRED");
            typeSpan=new Span(typeSpan.start,cursor.expect("UNSIGNED").span.end);
            type=SqlType.signed(domain);
        }
        List<String> args=declared.getArgumentsStringList();
        if (type.binaryCapacity()) {
            if ("VARBINARY".equals(type.nativeName)) cursor.syntax.observe(SqlPlan.Feature.UNPADDED_VARBINARY);
            if (!type.unpaddedBytes(cursor.syntax.profile))
                throw new SqlProblem("DDL_BINARY_STORAGE_REQUIRED",typeSpan.start);
            cursor.expect("(");
            cursor.modifier(type.length);
            cursor.expect(")");
        } else if (!type.knownNumericDomain(db)) throw new SqlProblem("DDL_COLUMN_TYPE_REQUIRED",typeSpan.start);
        else if (type.integer==null) {
            if (args==null || args.isEmpty() || args.size()>2 || args.stream().anyMatch(Objects::isNull))
                throw new SqlProblem("DDL_COLUMN_TYPE_REQUIRED",typeSpan.start);
            cursor.decimalModifiers(type);
        } else if (present(args)) throw cursor.problem("DDL_COLUMN_TYPE_REQUIRED");
        Span nullableAnchor=new Span(cursor.previousEnd(),cursor.previousEnd());
        boolean notNull=false,nullableDeclared=false,key=false;
        int priorUnique=unique.size();
        Span finite=null;
        TypedValue defaultValue=null;
        while (cursor.at("NOT") || cursor.at("NULL") || cursor.at("PRIMARY") || cursor.at("CHECK") || cursor.at("UNIQUE") || cursor.at("DEFAULT")) {
            if (cursor.at("DEFAULT")) {
                if (defaultValue!=null || (db==Dialect.ORACLE || db==Dialect.TIBERO) &&
                        (nullableDeclared || key || unique.size()!=priorUnique))
                    throw cursor.problem("DDL_DEFAULT_CONTRACT_REQUIRED");
                defaultValue=constantDefault(type);
            } else if (cursor.at("UNIQUE")) {
                cursor.take();
                unique.add(new Definition.UniqueKey(null,Collections.singletonList(name)));
            } else if (cursor.at("PRIMARY")) {
                if (!primary.isEmpty()) throw cursor.problem("DDL_KEY_COLUMN_REQUIRED");
                cursor.take(); cursor.expect("KEY");
                primary.add(name); key=true;
            } else if (cursor.at("CHECK")) {
                if (finite!=null || type.integer!=null || db!=Dialect.POSTGRESQL) throw cursor.problem("DDL_COLUMN_CONSTRAINT_REQUIRED");
                finite=finiteCheck(original,type);
            } else {
                if (nullableDeclared) throw cursor.problem("DDL_COLUMN_CONSTRAINT_REQUIRED");
                nullableDeclared=true;
                if (cursor.at("NOT")) { cursor.take(); notNull=true; }
                cursor.expect("NULL");
            }
        }
        if (nullableDeclared && !notNull && key) throw cursor.problem("DDL_COLUMN_CONSTRAINT_REQUIRED");
        boolean knownFinite=type.integer!=null || db!=Dialect.POSTGRESQL || finite!=null;
        if (finite==null) finite=new Span(cursor.previousEnd(),cursor.previousEnd());
        return new Definition.Field(name,type,notNull || key,knownFinite,nullableDeclared && !notNull,typeSpan,finite,
                nullableAnchor,defaultValue);
    }

    private TypedValue constantDefault(SqlType type) throws SqlProblem {
        cursor.expect("DEFAULT");
        int wrappers=0;
        while (cursor.at("(")) {
            cursor.take();
            wrappers++;
        }
        TypedValue result;
        if (cursor.at("NULL")) {
            cursor.take();
            result=Scalar.sqlNull(type);
        } else if (type.binaryCapacity()) {
            Token zero=cursor.expect("0");
            Token digits=cursor.take();
            if (digits.kind!=Token.Kind.WORD || digits.span.start!=zero.span.end)
                throw new SqlProblem("DDL_DEFAULT_CONTRACT_REQUIRED",zero.span.start);
            String raw=cursor.syntax.sql.substring(zero.span.start,digits.span.end);
            try {
                result=BinaryValue.storedLiteral(db,raw,raw.substring(2));
            } catch (SqlProblem invalid) {
                throw invalid.atOffset(zero.span.start);
            }
            if (result.type().length>type.length)
                throw new SqlProblem("DDL_DEFAULT_ROUNDING_OR_RANGE_REQUIRED",zero.span.start);
        } else {
            BigDecimal value=null;
            boolean negative=cursor.at("-");
            if (negative || cursor.at("+")) cursor.take();
            Token number=cursor.take();
            if (number.kind==Token.Kind.NUMBER) value=SqlType.defaultMagnitude(number.span.in(cursor.syntax.sql));
            if (value==null) throw new SqlProblem("DDL_DEFAULT_CONTRACT_REQUIRED",number.span.start);
            try { value=type.exactNumber(negative?value.negate():value); }
            catch (ArithmeticException rounding) { throw new SqlProblem("DDL_DEFAULT_ROUNDING_OR_RANGE_REQUIRED",number.span.start); }
            if (value==null) throw new SqlProblem("DDL_DEFAULT_ROUNDING_OR_RANGE_REQUIRED",number.span.start);
            result=Scalar.literal(value,type);
        }
        for (int i=0;i<wrappers;i++) cursor.expect(")");
        return result;
    }

    private Span finiteCheck(String column,SqlType type) throws SqlProblem {
        int prior=cursor.previousEnd(),start=cursor.expect("CHECK").span.start;
        cursor.expect("(");
        Token reference=cursor.take();
        if (!column.equals(SchemaCatalog.identifier(reference.span.in(cursor.syntax.sql),db)))
            throw new SqlProblem("DDL_COLUMN_CONSTRAINT_REQUIRED",reference.span.start);
        String mapped=reader.mappings.column(owner,column);
        if (reader.target==db && !mapped.equals(column)) {
            names.names.put(reference.span,mapped);
            names.mappedNames.add(reference.span);
        }
        Token less=cursor.expect("<"),equal=cursor.expect("=");
        if (less.span.end!=equal.span.start) throw new SqlProblem("DDL_COLUMN_CONSTRAINT_REQUIRED",less.span.start);
        Token limit=cursor.take();
        String raw=limit.span.in(cursor.syntax.sql);
        if (limit.kind!=Token.Kind.NUMBER || !raw.equals(Definition.maximum(type)))
            throw new SqlProblem("DDL_COLUMN_CONSTRAINT_REQUIRED",limit.span.start);
        if (start==prior+1 && cursor.syntax.sql.charAt(prior)==' ') start=prior;
        return new Span(start,cursor.expect(")").span.end);
    }

    private List<String> object(Table table) throws SqlProblem {
        if (table==null || table.getAlias()!=null) throw cursor.problem("DDL_OBJECT_REQUIRED");
        owner=SchemaCatalog.tableName(table,db);
        return objectIdentity(table,owner);
    }

    private List<String> objectIdentity(Table table,List<String> relation) throws SqlProblem {
        List<String> identity=reader.mappedTable(relation);
        if (table.getSchemaName()!=null) { names.objectName(table.getSchemaName(),identity.get(0)); cursor.expect("."); }
        names.objectName(table.getName(),identity.get(identity.size()-1));
        return identity;
    }

    private String columnName(String raw) throws SqlProblem {
        if (raw==null) throw cursor.problem("DDL_IDENTIFIER_REQUIRED");
        String mapped=reader.mappings.column(owner,SchemaCatalog.identifier(raw,db));
        names.objectName(raw,mapped);
        return mapped;
    }

    private String logical(String raw) throws SqlProblem {
        if (raw==null) throw cursor.problem("DDL_IDENTIFIER_REQUIRED");
        return names.names.get(names.name(raw).span);
    }
    private static boolean present(Collection<?> values) { return values!=null && !values.isEmpty(); }
}
