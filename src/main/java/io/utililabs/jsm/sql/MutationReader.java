package io.utililabs.jsm.sql;

import io.utililabs.jsm.source.Span;
import java.util.*;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.JdbcParameter;
import net.sf.jsqlparser.expression.NullValue;
import net.sf.jsqlparser.expression.Parenthesis;
import net.sf.jsqlparser.expression.operators.relational.ExpressionList;
import net.sf.jsqlparser.expression.operators.relational.ParenthesedExpressionList;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.insert.Insert;
import net.sf.jsqlparser.statement.merge.*;
import net.sf.jsqlparser.statement.update.*;
import net.sf.jsqlparser.statement.delete.Delete;
import net.sf.jsqlparser.statement.select.PlainSelect;
import net.sf.jsqlparser.statement.select.Select;
import net.sf.jsqlparser.statement.select.Values;
import net.sf.jsqlparser.statement.select.Join;
import net.sf.jsqlparser.statement.select.ParenthesedSelect;

/** Reads write statements through the same scoped expressions and lossless cursor as queries. */
final class MutationReader {
    private final QueryReader reader;
    private final SqlCursor cursor;
    private final Dialect dialect;
    private final int statementStart;
    private final List<int[]> inputOffsets=new ArrayList<>();
    private int[] updateOffsets=new int[0];
    private int predicateStart;
    private SchemaCatalog.Relation writeOwner;
    private SchemaCatalog.WriteContract writeEffects;

    private SchemaCatalog.WriteContract effectsFor(SchemaCatalog.Relation table) throws SqlProblem {
        if (writeOwner!=null && writeOwner!=table) throw cursor.problem("DML_TARGET_RELATION_REQUIRED");
        if (writeEffects==null) {
            SchemaCatalog.WriteContract found=reader.schema.writeContract(table.name);
            if (found==null) throw cursor.problem("DML_WRITE_EFFECTS_REQUIRED");
            writeOwner=table;
            writeEffects=found;
        }
        return writeEffects;
    }

    MutationReader(QueryReader reader) {
        this.reader=reader;
        this.cursor=reader.cursor;
        statementStart=predicateStart=cursor.position();
        this.dialect=cursor.syntax.dialect;
    }

    Mutation insert(Insert statement) throws SqlProblem {
        boolean conflict=Upsert.hasDuplicateUpdate(statement) || statement.getConflictTarget()!=null || statement.getConflictAction()!=null;
        if (conflict && (statement.getReturningClause()!=null || statement.getOutputClause()!=null ||
                !(statement.getSelect() instanceof Values)))
            throw cursor.problem("DML_UPSERT_BRANCH_REQUIRED");
        if (statement.getModifierPriority()!=null || statement.isModifierIgnore() ||
                statement.getSetUpdateSets()!=null && !statement.getSetUpdateSets().isEmpty() ||
                statement.getWithItemsList()!=null && !statement.getWithItemsList().isEmpty())
            throw cursor.problem("DML_INSERT_CLAUSE_REQUIRED");
        ExpressionReader expressions=expressions(new PlainSelect());
        cursor.expect("INSERT");
        cursor.expect("INTO");
        SchemaCatalog.Relation table=target(statement.getTable(),expressions);
        Span emptyColumnsOpen=null,emptyColumnsClose=null;
        List<String> columns;
        if (statement.getColumns()==null || statement.getColumns().isEmpty()) {
            columns=new ArrayList<>(table.fields.keySet());
            int next=cursor.index()+1;
            if (dialect.has(Dialect.Feature.EMPTY_VALUES) && cursor.at("(") && next<cursor.syntax.active.size() &&
                    cursor.syntax.is(cursor.syntax.active.get(next),")")) {
                emptyColumnsOpen=cursor.take().span;
                emptyColumnsClose=cursor.expect(")").span;
            }
        } else columns=columnList(statement.getColumns(),table,expressions);
        SchemaCatalog.WriteContract.Identity identity=effectsFor(table).identity;
        if (identity!=null && (conflict || columns.contains(identity.column)))
            throw cursor.problem("DML_IDENTITY_ALLOCATION_REQUIRED");
        verifyOmittedDefaults(table,columns);
        int outputAnchor=cursor.previousEnd();
        DmlResult result=DmlResult.read(statement.getOutputClause(),null,reader,table,Mutation.Kind.INSERT,outputAnchor);
        Select source=statement.getSelect();
        if (source==null) throw cursor.problem("DML_INSERT_SOURCE_REQUIRED");
        int query=-1;
        InsertRows delimiters=null;
        List<List<TypedValue>> rows;
        if (source instanceof Values && ((Values)source).getExpressions()!=null && ((Values)source).getExpressions().isEmpty()) {
            if (conflict || columns.size()!=table.fields.size() || present(statement.getColumns()))
                throw cursor.problem("DML_DEFAULT_ROW_PROFILE_REQUIRED");
            Span keyword=null,open=null;
            if (InsertRows.standardDefaults(dialect)) keyword=cursor.expect("DEFAULT").span;
            else if (!dialect.has(Dialect.Feature.EMPTY_VALUES)) throw cursor.problem("DML_DEFAULT_ROW_PROFILE_REQUIRED");
            Span values=cursor.expect("VALUES").span;
            if (keyword==null) {
                open=cursor.expect("(").span;
                cursor.expect(")");
            }
            delimiters=InsertRows.defaultRow(values,keyword,emptyColumnsOpen,emptyColumnsClose,open,columns.size());
            List<TypedValue> defaults=new ArrayList<>();
            for (String column:columns) defaults.add(Mutation.defaultValue(table.fields.get(column),values.start));
            rows=Collections.singletonList(defaults);
        } else if (emptyColumnsOpen!=null) {
            throw cursor.problem("DML_DEFAULT_ROW_PROFILE_REQUIRED");
        } else if (source instanceof Values) {
            delimiters=new InsertRows(cursor.expect("VALUES").span);
            rows=values((Values)source,table,columns,expressions,delimiters);
        } else {
            QueryContract.Node origin=reader.query(source,Collections.emptyMap(),null,1,false,true);
            List<QueryContract.Node> fixedRows=inputRows(origin);
            if (fixedRows.isEmpty()) {
                query=origin.id;
                rows=Collections.singletonList(queryAssignments(origin,table,columns,false));
            } else {
                rows=new ArrayList<>();
                for (QueryContract.Node row:fixedRows) rows.add(queryAssignments(row,table,columns,true));
            }
        }
        Upsert upsert=null;
        if (conflict) {
            Upsert.Head head=Upsert.head(statement,cursor,columns,rows,effectsFor(table));
            Map<String,TypedValue> conflictValues=validateAssignments(
                    readAssignments(head.assignments,table,expressions,head),table,null);
            upsert=new Upsert(head,conflictValues,updateOffsets);
        }
        if (statement.getReturningClause()!=null)
            result=DmlResult.read(statement.getOutputClause(),statement.getReturningClause(),reader,table,Mutation.Kind.INSERT,outputAnchor);
        return complete(Mutation.Kind.INSERT,table,columns,rows,query,null,expressions,delimiters,result,upsert);
    }

    private List<TypedValue> queryAssignments(QueryContract.Node origin,SchemaCatalog.Relation table,List<String> columns,
                                              boolean fixedRow) throws SqlProblem {
        if (origin==null || columns.isEmpty() || columns.size()!=origin.columns.size()) throw cursor.problem("DML_ASSIGNMENT_COUNT_REQUIRED");
        if (fixedRow) reader.contract.registerProjectedRow(origin,inputOffsets.size()*columns.size());
        int[] offsets=new int[columns.size()];
        inputOffsets.add(offsets);
        List<TypedValue> assigned=new ArrayList<>();
        for (int i=0;i<columns.size();i++) {
            QueryContract.Column result=projection(origin.columns.get(i),origin.sourceStart);
            offsets[i]=result.labelOffset(origin.sourceStart);
            // Set and grouping outputs can differ from their first projection in both range and nullability.
            assigned.add(Mutation.assign(table.fields.get(columns.get(i)),fixedRow?result.value:result,dialect,offsets[i]));
        }
        return assigned;
    }

    private List<QueryContract.Node> inputRows(QueryContract.Node origin) throws SqlProblem {
        if (origin==null) throw cursor.problem("AST_EXPRESSION_INCOMPLETE");
        if (singleInputRow(origin) && reader.contract.nodes.size()==1) return Collections.singletonList(origin);
        if (origin.kind!=QueryContract.Kind.SET || !origin.ordering.isEmpty() || origin.limit!=null ||
                !origin.declarations.isEmpty() || origin.operators.stream().anyMatch(kind->kind!=QueryContract.SetKind.UNION_ALL) ||
                reader.contract.nodes.size()!=origin.operands.size()+1) return Collections.emptyList();
        if (origin.operands.size()<2 || origin.operators.size()!=origin.operands.size()-1)
            throw new SqlProblem("AST_EXPRESSION_INCOMPLETE",origin.sourceStart);
        List<QueryContract.Node> rows=new ArrayList<>();
        for (Integer id:origin.operands) {
            QueryContract.Node row=reader.inputNode(origin,id);
            if (row.columns.size()!=origin.columns.size()) throw new SqlProblem("DML_ASSIGNMENT_COUNT_REQUIRED",row.sourceStart);
            if (!singleInputRow(row)) return Collections.emptyList();
            rows.add(row);
        }
        return rows;
    }

    private static QueryContract.Column projection(QueryContract.Column column,int at) throws SqlProblem {
        if (column==null || column.value==null) throw new SqlProblem("AST_EXPRESSION_INCOMPLETE",at);
        return column;
    }

    private static boolean singleInputRow(QueryContract.Node node) throws SqlProblem {
        if (node.kind!=QueryContract.Kind.BLOCK || !node.relations.isEmpty() || !node.declarations.isEmpty() ||
                node.predicate!=null || !node.ordering.isEmpty() || node.limit!=null || node.grouping!=null || node.distinct)
            return false;
        if (node.columns.isEmpty()) throw new SqlProblem("AST_EXPRESSION_INCOMPLETE",node.sourceStart);
        for (QueryContract.Column column:node.columns)
            if (!InsertRows.rowExpression(projection(column,node.sourceStart).value)) return false;
        return true;
    }

    Mutation update(Update statement) throws SqlProblem {
        boolean joined=statement.getFromItem()!=null;
        if (joined && (dialect!=Dialect.POSTGRESQL && dialect!=Dialect.SQLSERVER || !(statement.getFromItem() instanceof Table)) ||
                !joined && present(statement.getJoins()) || present(statement.getStartJoins()) ||
                present(statement.getWithItemsList()) || present(statement.getOrderByElements()) ||
                statement.getLimit()!=null || statement.getModifierPriority()!=null || statement.isModifierIgnore())
            throw cursor.problem("DML_UPDATE_CLAUSE_REQUIRED");
        PlainSelect targetScope=new PlainSelect().withFromItem(statement.getTable());
        List<Join> joins=statement.getJoins()==null?Collections.emptyList():
                SqlSyntax.astSnapshot(statement.getJoins(),Join.class,cursor.position());
        boolean direct=joined && statement.getTable()!=null && statement.getTable().getAlias()==null &&
                (reader.target==Dialect.POSTGRESQL || reader.target==Dialect.SQLSERVER) &&
                joins.stream().allMatch(join->join.isSimple() && join.getRightItem() instanceof Table);
        if (direct) {
            List<Join> sources=new ArrayList<>();
            Join first=new Join();
            first.setSimple(true);
            first.setFromItem(statement.getFromItem());
            sources.add(first);
            sources.addAll(joins);
            targetScope.withJoins(sources);
        }
        ExpressionReader expressions=expressions(targetScope);
        cursor.expect("UPDATE");
        SchemaCatalog.Relation table=writeTarget(statement.getTable(),expressions,SqlPlan.Feature.UPDATE_TARGET_ALIAS);
        cursor.expect("SET");
        expressions.joinedAssignment=joined;
        Map<String,QueryContract.Column> pending=readAssignments(statement.getUpdateSets(),table,expressions,null);
        int outputAnchor=cursor.previousEnd();
        DmlResult result=DmlResult.read(statement.getOutputClause(),null,reader,table,Mutation.Kind.UPDATE,outputAnchor);
        Condition filter;
        if (expressions.readsJoinedSource) {
            if (!direct || statement.getOutputClause()!=null || statement.getReturningClause()!=null)
                throw cursor.problem("DML_UPDATE_MATCH_ASSIGNMENT_REQUIRED");
            filter=sourceAssignment(statement.getWhere(),expressions);
        } else if (joined) {
            RelationScope parent=direct?new RelationScope(new PlainSelect().withFromItem(statement.getTable()),
                    reader,null,Collections.emptyMap(),0):expressions.relations;
            filter=matchingRows("FROM",new PlainSelect().withFromItem(statement.getFromItem())
                    .withJoins(joins),statement.getWhere(),parent);
        } else filter=predicate(statement.getWhere(),expressions);
        if (statement.getReturningClause()!=null)
            result=DmlResult.read(statement.getOutputClause(),statement.getReturningClause(),reader,table,Mutation.Kind.UPDATE,outputAnchor);
        // A direct UPDATE FROM reads the matched row in the assignment scope.
        // A rewritten EXISTS predicate belongs to a different scope.
        Condition local=!joined || expressions.readsJoinedSource?filter:null;
        Map<String,TypedValue> assignments=validateAssignments(pending,table,local);
        return complete(Mutation.Kind.UPDATE,table,new ArrayList<>(assignments.keySet()),
                Collections.singletonList(new ArrayList<>(assignments.values())),-1,filter,expressions,null,result,null);
    }

    // All assignment reads are checked during expression binding, including nested CASE branches.

    private Condition sourceAssignment(Expression where,ExpressionReader expressions) throws SqlProblem {
        List<RelationScope.Binding> bindings=expressions.relations.bindings;
        if (where==null || bindings.size()<2) throw cursor.problem("DML_UPDATE_MATCH_SCOPE_REQUIRED");
        RelationScope.Binding target=bindings.get(0);
        for (int i=1;i<bindings.size();i++) {
            RelationScope.Binding source=bindings.get(i);
            if (source.relation==null || source.identity.equals(target.identity) ||
                    source.mappedLocalName.equals(target.mappedLocalName))
                throw cursor.problem("DML_UPDATE_MATCH_SCOPE_REQUIRED");
            cursor.expect(i==1?"FROM":",");
            RelationScope.consumeBinding(source,expressions);
            QueryContract.Relation relation=source.contract();
            reader.contract.updateSources.add(relation);
            reader.contract.relations.add(relation);
        }
        expressions.matchQualifierIssue="DML_UPDATE_MATCH_SCOPE_REQUIRED";
        Condition condition=predicate(where,expressions);
        if (!InsertRows.matchPredicate(condition,bindings.size()) ||
                !RelationScope.singleWriteMatch(target.contract(),reader.contract.updateSources,condition))
            throw cursor.problem("DML_UPDATE_MATCH_ASSIGNMENT_REQUIRED");
        return condition;
    }

    private Map<String,TypedValue> validateAssignments(Map<String,QueryContract.Column> pending,
                                                       SchemaCatalog.Relation table,Condition filter) throws SqlProblem {
        updateOffsets=new int[pending.size()];
        List<String> names=new ArrayList<>(pending.keySet());
        List<TypedValue> values=validateValues(names,new ArrayList<>(pending.values()),table,filter,updateOffsets);
        Map<String,TypedValue> assigned=new LinkedHashMap<>();
        for (int i=0;i<names.size();i++) assigned.put(names.get(i),values.get(i));
        return assigned;
    }

    private List<TypedValue> validateValues(List<String> names,List<QueryContract.Column> pending,
            SchemaCatalog.Relation table,Condition filter,int[] offsets) throws SqlProblem {
        if (names==null || pending==null || offsets==null || table==null ||
                names.size()!=pending.size() || offsets.length!=pending.size())
            throw cursor.problem("DML_ASSIGNMENT_COUNT_REQUIRED");
        // Validate the complete shape before predicate propagation dereferences an expression.
        for (int i=0;i<pending.size();i++) {
            if ((i&255)==0) SqlSyntax.checkpoint(cursor.position());
            QueryContract.Column item=projection(pending.get(i),cursor.position());
            offsets[i]=item.labelOffset(cursor.position());
            if (names.get(i)==null || !table.fields.containsKey(names.get(i)))
                throw new SqlProblem("DML_COLUMN_CONFLICT",offsets[i]);
        }
        List<QueryContract.Column> results=filter==null?pending:filter.filteredOutputs(pending,reader.contract,dialect);
        if (results==null || results.size()!=pending.size())
            throw cursor.problem("DML_ASSIGNMENT_COUNT_REQUIRED");
        List<TypedValue> values=new ArrayList<>(pending.size());
        for (int i=0;i<pending.size();i++) {
            QueryContract.Column original=pending.get(i);
            QueryContract.Column result=projection(results.get(i),offsets[i]);
            TypedValue input=result==original?original.value:result;
            values.add(Mutation.assign(table.fields.get(names.get(i)),input,dialect,offsets[i]));
        }
        return values;
    }

    private Map<String,QueryContract.Column> readAssignments(List<UpdateSet> sets,SchemaCatalog.Relation table,
                                                             ExpressionReader expressions,Upsert.Head conflict) throws SqlProblem {
        List<UpdateSet> assignments=sets==null?Collections.emptyList():SqlSyntax.astSnapshot(sets,UpdateSet.class,cursor.position());
        if (assignments.isEmpty()) throw cursor.problem("DML_ASSIGNMENT_COUNT_REQUIRED");
        Map<String,QueryContract.Column> assigned=new LinkedHashMap<>();
        Set<String> writes=new HashSet<>();
        for (UpdateSet assignment:assignments) {
            if (!assigned.isEmpty()) cursor.expect(",");
            String column=column(assignmentPart(assignment.getColumns(),Column.class),table,expressions);
            if (conflict!=null && conflict.key.contains(column)) throw cursor.problem("DML_UPSERT_KEY_UPDATE_REQUIRED");
            cursor.expect("=");
            int at=cursor.position();
            Expression rhs=assignmentPart(assignment.getValues(),Expression.class);
            TypedValue value;
            if (defaultOperand(rhs)) {
                cursor.take();
                value=Mutation.defaultValue(table.fields.get(column),at);
            } else {
                value=conflict==null?null:Upsert.incoming(rhs,conflict,table,expressions,reader.mappings);
                if (value==null) value=expressions.assignment(rhs,writes,table.fields.get(column));
            }
            expressions.finishEvaluations(conflict==null?QueryContract.Node.Site.ASSIGNMENT:QueryContract.Node.Site.CONFLICT,
                    assigned.size(),at);
            if (conflict!=null && !(value instanceof Upsert.Incoming) && !InsertRows.rowExpression(value))
                throw new SqlProblem("DML_UPSERT_BRANCH_REQUIRED",at);
            QueryContract.Column output=new QueryContract.Column(value,"",new Span(at,cursor.previousEnd()));
            if (assigned.putIfAbsent(column,output)!=null)
                throw cursor.problem("DML_COLUMN_CONFLICT");
            writes.add(reader.mappings.column(table.name,column));
        }
        return assigned;
    }

    private <T> T assignmentPart(List<?> parts,Class<T> type) throws SqlProblem {
        if (parts==null) throw cursor.problem("DML_ASSIGNMENT_COUNT_REQUIRED");
        List<T> items=SqlSyntax.astSnapshot(parts,type,cursor.position());
        if (items.size()!=1) throw cursor.problem("DML_ASSIGNMENT_COUNT_REQUIRED");
        return items.get(0);
    }

    Mutation merge(Merge statement) throws SqlProblem {
        List<MergeOperation> raw=statement.getOperations();
        List<MergeOperation> operations=raw==null?Collections.emptyList():SqlSyntax.astSnapshot(raw,MergeOperation.class,cursor.position());
        boolean sourceTable=statement.getFromItem() instanceof Table;
        if (statement.getTable()==null ||
                !sourceTable && (!(statement.getFromItem() instanceof ParenthesedSelect) || statement.getFromItem().getAlias()==null) ||
                statement.getOutputClause()!=null || present(statement.getWithItemsList()) ||
                operations.isEmpty() || operations.size()>3 || statement.getOnCondition()==null)
            throw cursor.problem("DML_MERGE_BRANCH_REQUIRED");
        Join sourceJoin=new Join().withCross(true);
        sourceJoin.setFromItem(statement.getFromItem());
        PlainSelect scopeShape=new PlainSelect().withFromItem(statement.getTable()).withJoins(Collections.singletonList(sourceJoin));
        RelationScope scope=new RelationScope(scopeShape,reader,null,Collections.emptyMap(),0);
        ExpressionReader expressions=expressions(scope);
        cursor.expect("MERGE"); cursor.expect("INTO");
        if (scope.bindings.size()!=2) throw cursor.problem("DML_MERGE_SOURCE_REQUIRED");
        RelationScope.Binding target=scope.bindings.get(0);
        SchemaCatalog.Relation table=target(statement.getTable(),expressions,target);
        SchemaCatalog.WriteContract effects=effectsFor(table);
        SchemaCatalog.WriteContract mappedEffects=effects.mapped(table.name,reader.mappings);
        if (effects.upsertKey.isEmpty()) throw cursor.problem("DML_UPSERT_KEY_REQUIRED");
        cursor.expect("USING");
        RelationScope.Binding incoming=scope.bindings.get(1);
        if (incoming.relation==null || incoming.localName.equals(target.localName) ||
                incoming.mappedLocalName.equals(target.mappedLocalName))
            throw cursor.problem("DML_MERGE_SOURCE_REQUIRED");
        List<QueryContract.Node> inputs=Collections.emptyList();
        if (sourceTable) {
            if (incoming.identity.equals(target.identity) || incoming.relation.candidateKeys.isEmpty())
                throw cursor.problem("DML_MERGE_SOURCE_REQUIRED");
        } else {
            if (incoming.derived==null || incoming.derived.query==null) throw cursor.problem("DML_MERGE_SOURCE_REQUIRED");
            QueryContract.Node input=incoming.derived.query;
            inputs=singleInputRow(input)?Collections.singletonList(input):inputRows(input);
            if (inputs.isEmpty()) {
                if (incoming.relation.candidateKeys.isEmpty() ||
                        reader.contract.relations.stream().anyMatch(r->r.sourceQuery<0 && r.identity.equals(target.identity)))
                    throw cursor.problem("DML_MERGE_SOURCE_REQUIRED");
            } else {
                for (QueryContract.Node row:inputs) {
                    SqlSyntax.checkpoint(cursor.position());
                    if (row==null || row.resultRows!=1 || row.columns==null ||
                            row.columns.size()!=incoming.relation.fields.size())
                        throw cursor.problem("DML_MERGE_SOURCE_REQUIRED");
                    for (QueryContract.Column column:row.columns)
                        if (column==null || !column.rowConstant) throw cursor.problem("DML_MERGE_SOURCE_REQUIRED");
                }
            }
        }
        RelationScope.consumeBinding(incoming,expressions);
        QueryContract.Relation source=incoming.contract();
        reader.contract.relations.add(target.contract());
        reader.contract.relations.add(source);
        predicateStart=cursor.expect("ON").span.start;
        if (dialect.has(Dialect.Feature.MERGE_ON_PARENTHESES) && !cursor.at("(")) throw cursor.problem("DML_MERGE_MATCH_KEY_REQUIRED");
        Condition match=expressions.predicate(statement.getOnCondition());
        expressions.finishEvaluations(QueryContract.Node.Site.MATCH,0,predicateStart);
        Map<String,Scalar> matches=mergeKey(match,mappedEffects.upsertKey);
        List<String> sourceKeys=new ArrayList<>();
        for (String key:mappedEffects.upsertKey) sourceKeys.add(matches.get(key).field.name);
        if (inputs.isEmpty()) {
            Set<String> compared=new HashSet<>(sourceKeys);
            if (!RelationScope.coversKey(source,compared))
                throw cursor.problem("DML_MERGE_SOURCE_REQUIRED");
        } else if (inputs.size()>1) {
            List<List<QueryContract.Column>> rows=new ArrayList<>(inputs.size());
            for (QueryContract.Node row:inputs) rows.add(row.columns);
            Upsert.requireDistinctKeys(new ArrayList<>(incoming.relation.fields.keySet()),sourceKeys,rows,
                    cursor.position(),"DML_MERGE_SOURCE_REQUIRED");
        }
        List<Mutation.Branch> branches=new ArrayList<>(operations.size());
        List<String> columns=Collections.emptyList();
        List<TypedValue> inserted=Collections.emptyList();
        Map<String,TypedValue> updates=Collections.emptyMap();
        EnumSet<Mutation.Kind> seen=EnumSet.noneOf(Mutation.Kind.class);
        boolean unconditionalMatch=false;
        for (MergeOperation operation:operations) {
            int branchStart=cursor.position();
            Mutation.Kind action;
            Expression guard;
            if (operation instanceof MergeInsert) {
                MergeInsert insert=(MergeInsert)operation;
                if (insert.getWhereCondition()!=null) throw cursor.problem("DML_MERGE_BRANCH_REQUIRED");
                action=Mutation.Kind.INSERT;
                guard=insert.getAndPredicate();
            } else if (operation instanceof MergeUpdate) {
                MergeUpdate update=(MergeUpdate)operation;
                if (update.getWhereCondition()!=null || update.getDeleteWhereCondition()!=null)
                    throw cursor.problem("DML_MERGE_BRANCH_REQUIRED");
                action=Mutation.Kind.UPDATE;
                guard=update.getAndPredicate();
            } else if (operation instanceof MergeDelete) {
                action=Mutation.Kind.DELETE;
                guard=((MergeDelete)operation).getAndPredicate();
            } else throw cursor.problem("DML_MERGE_BRANCH_REQUIRED");
            boolean matched=action!=Mutation.Kind.INSERT;
            if (!seen.add(action) || matched && unconditionalMatch ||
                    (guard!=null || action==Mutation.Kind.DELETE) && dialect!=Dialect.POSTGRESQL && dialect!=Dialect.SQLSERVER)
                throw cursor.problem("DML_MERGE_BRANCH_REQUIRED");
            if (matched && guard==null) unconditionalMatch=true;
            cursor.expect("WHEN");
            if (!matched) cursor.expect("NOT");
            cursor.expect("MATCHED");
            Condition predicate=null;
            if (guard!=null) {
                cursor.expect("AND");
                predicate=expressions.predicate(guard);
                expressions.finishEvaluations(QueryContract.Node.Site.BRANCH,branches.size(),branchStart);
                if (!InsertRows.branchPredicate(predicate,matched)) throw cursor.problem("DML_MERGE_BRANCH_REQUIRED");
            }
            branches.add(new Mutation.Branch(action,predicate,branchStart));
            cursor.expect("THEN");
            cursor.expect(action.name());
            if (action==Mutation.Kind.UPDATE) {
                cursor.expect("SET");
                Map<String,QueryContract.Column> pending=readAssignments(((MergeUpdate)operation).getUpdateSets(),table,expressions,null);
                for (QueryContract.Column value:pending.values()) requireMergeAssignment(value.value,true);
                Condition local=predicate==null?match:Condition.logical(Condition.Op.AND,match,predicate);
                updates=validateAssignments(pending,table,local);
                for (String key:effects.upsertKey) if (updates.containsKey(key))
                    throw cursor.problem("DML_UPSERT_KEY_UPDATE_REQUIRED");
            } else if (action==Mutation.Kind.INSERT) {
                MergeInsert insert=(MergeInsert)operation;
                columns=columnList(insert.getColumns(),table,expressions);
                inserted=mergeValues(insert,table,columns,matches,expressions,effects,predicate);
            }
            boolean changes=action==Mutation.Kind.UPDATE;
            reader.schema.requireWriteEvidence(action,false,cursor.position());
            effects.checkReferences(action,table,changes?new ArrayList<>(updates.keySet()):columns,
                    Collections.singletonList(changes?new ArrayList<>(updates.values()):inserted),
                    cursor.position());
        }
        reader.contract.registerWrite(expressions);
        return new Mutation(Mutation.Kind.MERGE,reader.mappings.relation(table),mappedEffects,
                reader.mappings.columns(table.name,columns),
                Arrays.asList(inserted,new ArrayList<>(updates.values())),incoming.sourceQuery,match,null,null,null,
                reader.mappings.columns(table.name,updates.keySet()),branches,statementStart,predicateStart,
                Arrays.asList(inputOffsets.isEmpty()?new int[0]:inputOffsets.get(0),updateOffsets));
    }

    private List<TypedValue> mergeValues(MergeInsert insert,SchemaCatalog.Relation table,List<String> columns,
            Map<String,Scalar> matches,ExpressionReader expressions,SchemaCatalog.WriteContract effects,Condition guard) throws SqlProblem {
        if (!columns.containsAll(effects.upsertKey)) throw cursor.problem("DML_MERGE_INSERT_KEY_REQUIRED");
        if (effects.identity!=null) throw cursor.problem("DML_IDENTITY_ALLOCATION_REQUIRED");
        verifyOmittedDefaults(table,columns);
        List<?> operands=assignmentRow(insert.getValues(),columns.size());
        cursor.expect("VALUES"); cursor.expect("(");
        int[] offsets=new int[columns.size()];
        inputOffsets.add(offsets);
        List<QueryContract.Column> pending=new ArrayList<>();
        for (int i=0;i<columns.size();i++) {
            if (i!=0) cursor.expect(",");
            int at=cursor.position();
            String column=columns.get(i);
            Expression operand=SqlSyntax.astPart(operands.get(i),Expression.class,at);
            TypedValue value;
            if (defaultOperand(operand)) {
                cursor.take();
                value=Mutation.defaultValue(table.fields.get(column),at);
            } else value=expressions.writeInput(operand,table.fields.get(column));
            expressions.finishEvaluations(QueryContract.Node.Site.INSERT_VALUE,i,at);
            requireMergeAssignment(value,false);
            Scalar key=matches.get(reader.mappings.column(table.name,column));
            if (key!=null && !key.sameValue(value)) throw new SqlProblem("DML_MERGE_INSERT_KEY_REQUIRED",at);
            pending.add(new QueryContract.Column(value,"",new Span(at,cursor.previousEnd())));
        }
        cursor.expect(")");
        // ON did not match. Only this branch's own source predicate holds.
        return validateValues(columns,pending,table,guard,offsets);
    }

    private Map<String,Scalar> mergeKey(Condition match,List<String> key) throws SqlProblem {
        Map<String,Scalar> matched=new LinkedHashMap<>();
        Deque<Condition> clauses=new ArrayDeque<>();
        if (match==null || key==null || key.isEmpty()) throw cursor.problem("DML_MERGE_MATCH_KEY_REQUIRED");
        Set<String> required=new HashSet<>(key);
        clauses.add(match);
        long budget=2L*required.size()-1;
        while (!clauses.isEmpty()) {
            if (--budget<0) throw cursor.problem("DML_MERGE_MATCH_KEY_REQUIRED");
            Condition part=clauses.removeFirst();
            if (part.op==Condition.Op.AND) {
                if (part.first==null || part.second==null) throw cursor.problem("AST_EXPRESSION_INCOMPLETE");
                clauses.addFirst(part.second); clauses.addFirst(part.first);
                continue;
            }
            if (part.op!=Condition.Op.EQ || !(part.left instanceof Scalar) || !(part.right instanceof Scalar))
                throw cursor.problem("DML_MERGE_MATCH_KEY_REQUIRED");
            Scalar left=(Scalar)part.left,right=(Scalar)part.right;
            Scalar target=left.relation==0?left:right,source=left.relation==0?right:left;
            if (target.origin!=Scalar.Origin.COLUMN || target.relation!=0 || target.field==null || !required.contains(target.field.name) ||
                    source.origin!=Scalar.Origin.COLUMN || source.relation!=1 || source.field==null || !source.field.notNull ||
                    !target.field.type.sameNumericDomain(target.type) || !source.field.type.sameNumericDomain(source.type) ||
                    matched.putIfAbsent(target.field.name,source)!=null)
                throw cursor.problem("DML_MERGE_MATCH_KEY_REQUIRED");
        }
        if (matched.size()!=key.size()) throw cursor.problem("DML_MERGE_MATCH_KEY_REQUIRED");
        return matched;
    }

    private void requireMergeAssignment(TypedValue value,boolean matched) throws SqlProblem {
        if (!InsertRows.mergeExpression(value,matched))
            throw cursor.problem("DML_MERGE_BRANCH_REQUIRED");
    }

    Mutation delete(Delete statement) throws SqlProblem {
        if (present(statement.getTables()) || present(statement.getJoins()) ||
                present(statement.getOrderByElements()) || present(statement.getWithItemsList()) || statement.getLimit()!=null ||
                statement.getModifierPriority()!=null || statement.isModifierIgnore() || statement.isModifierQuick())
            throw cursor.problem("DML_DELETE_CLAUSE_REQUIRED");
        ExpressionReader expressions=expressions(new PlainSelect().withFromItem(statement.getTable()));
        cursor.expect("DELETE");
        cursor.expect("FROM");
        SchemaCatalog.Relation table=writeTarget(statement.getTable(),expressions,SqlPlan.Feature.DELETE_TARGET_ALIAS);
        int outputAnchor=cursor.previousEnd();
        DmlResult result=DmlResult.read(statement.getOutputClause(),null,reader,table,Mutation.Kind.DELETE,outputAnchor);
        Condition filter;
        List<Table> using=statement.getUsingList();
        List<Table> sources=using==null?Collections.emptyList():SqlSyntax.astSnapshot(using,Table.class,cursor.position());
        if (!sources.isEmpty()) {
            if (dialect!=Dialect.POSTGRESQL) throw cursor.problem("DML_DELETE_USING_SCOPE_REQUIRED");
            List<Join> joins=new ArrayList<>();
            for (int i=1;i<sources.size();i++) {
                Join cross=new Join();
                cross.setSimple(true);
                cross.setFromItem(sources.get(i));
                joins.add(cross);
            }
            filter=matchingRows("USING",new PlainSelect().withFromItem(
                    sources.get(0)).withJoins(joins),
                    statement.getWhere(),expressions.relations);
        } else filter=predicate(statement.getWhere(),expressions);
        if (statement.getReturningClause()!=null)
            result=DmlResult.read(statement.getOutputClause(),statement.getReturningClause(),reader,table,Mutation.Kind.DELETE,outputAnchor);
        return complete(Mutation.Kind.DELETE,table,Collections.emptyList(),Collections.emptyList(),-1,filter,expressions,null,result,null);
    }

    private Condition matchingRows(String keyword,PlainSelect sources,Expression condition,RelationScope target) throws SqlProblem {
        String unresolved=keyword.equals("USING")?"DML_DELETE_USING_SCOPE_REQUIRED":"DML_UPDATE_MATCH_SCOPE_REQUIRED";
        if (!(sources.getFromItem() instanceof Table)) throw cursor.problem(unresolved);
        if (sources.getJoins()!=null) {
            List<Join> joins=SqlSyntax.astSnapshot(sources.getJoins(),Join.class,cursor.position());
            sources.setJoins(joins);
            for (Join join:joins) {
                if (!(join.getRightItem() instanceof Table) || join.isNatural() ||
                        present(join.getUsingColumns()) || join.isApply()) throw cursor.problem(unresolved);
            }
        }
        Span join=cursor.expect(keyword).span;
        QueryContract.Node source=reader.matchingRows(sources,condition,target,join.start,unresolved);
        reader.contract.mutationJoin=new MutationJoin(join,cursor.previousEnd());
        return Condition.subquery(Condition.Op.EXISTS,null,source,false);
    }

    private Mutation complete(Mutation.Kind kind,SchemaCatalog.Relation table,List<String> columns,List<List<TypedValue>> rows,
                              int query,Condition filter,ExpressionReader expressions,InsertRows delimiters,DmlResult result,
                              Upsert upsert) throws SqlProblem {
        ObjectMappings mappings=reader.mappings;
        SchemaCatalog.WriteContract.Identity identity=effectsFor(table).identity;
        if (identity!=null) {
            if (kind==Mutation.Kind.INSERT) {
                if (query>=0 || upsert!=null || rows.size()>1 && result!=null)
                    throw cursor.problem("DML_IDENTITY_ALLOCATION_REQUIRED");
                identity.requireAllocation(table,rows.size(),cursor.position());
            } else if (kind==Mutation.Kind.UPDATE && columns.contains(identity.column))
                throw cursor.problem("DML_IDENTITY_ALLOCATION_REQUIRED");
        }
        reader.schema.requireWriteEvidence(kind,upsert!=null && !upsert.updatedColumns().isEmpty(),cursor.position());
        SchemaCatalog.WriteContract writes=effectsFor(table);
        writes.checkReferences(kind,table,columns,rows,cursor.position());
        if (upsert!=null && !upsert.updatedColumns().isEmpty())
            upsert.checkReferences(writes,table,mappings.columns(table.name,columns),rows,cursor.position());
        SchemaCatalog.Relation mapped=mappings.relation(table);
        if (reader.contract.relations.stream().anyMatch(relation->relation!=reader.contract.mutationTarget &&
                relation.sourceQuery<0 && relation.identity.equals(mapped.name)))
            throw cursor.problem("DML_TARGET_READ_SNAPSHOT_REQUIRED");
        List<String> names=mappings.columns(table.name,columns);
        reader.contract.registerWrite(expressions);
        SchemaCatalog.WriteContract effects=writes.mapped(table.name,mappings);
        if (kind==Mutation.Kind.UPDATE) inputOffsets.add(updateOffsets);
        return new Mutation(kind,mapped,effects,names,rows,query,filter,delimiters,result,
                upsert==null?null:upsert.mapped(table,mappings),
                Collections.emptyList(),Collections.emptyList(),statementStart,predicateStart,inputOffsets);
    }

    private Condition predicate(Expression where,ExpressionReader expressions) throws SqlProblem {
        if (where==null) return null;
        int start=cursor.expect("WHERE").span.start;
        predicateStart=start;
        Condition result=expressions.predicate(where);
        expressions.finishEvaluations(QueryContract.Node.Site.FILTER,0,start);
        reader.contract.mutationPredicate=new Span(start,cursor.previousEnd());
        return result;
    }

    private static boolean present(Collection<?> values) {
        return values!=null && !values.isEmpty();
    }

    private boolean defaultOperand(Expression input) {
        return input instanceof Column && ((Column)input).getTable()==null &&
                Token.sameWord("DEFAULT",((Column)input).getColumnName()) && cursor.at("DEFAULT");
    }

    private void verifyOmittedDefaults(SchemaCatalog.Relation table,List<String> columns) throws SqlProblem {
        Set<String> written=new HashSet<>(columns);
        SchemaCatalog.WriteContract.Identity identity=effectsFor(table).identity;
        if (identity!=null) written.add(identity.column);
        for (SchemaCatalog.Field field:table.fields.values())
            if (field.notNull && !written.contains(field.name)) Mutation.defaultValue(field,cursor.position());
    }

    private ExpressionReader expressions(PlainSelect scope) throws SqlProblem {
        return expressions(new RelationScope(scope,reader,null,Collections.emptyMap(),0));
    }

    private ExpressionReader expressions(RelationScope scope) {
        ExpressionReader expressions=new ExpressionReader(reader,scope,Collections.emptyMap(),0);
        expressions.aggregateContext=false;
        expressions.windowContext=false;
        return expressions;
    }

    private SchemaCatalog.Relation writeTarget(Table ast,ExpressionReader expressions,SqlPlan.Feature alias)
            throws SqlProblem {
        if (ast==null || ast.getAlias()==null) return target(ast,expressions);
        cursor.syntax.observe(alias);
        if (!alias.production.accepts(cursor.syntax.profile) || expressions.relations.bindings.size()!=1)
            throw cursor.problem("DML_TARGET_RELATION_REQUIRED");
        RelationScope.Binding binding=expressions.relations.bindings.get(0);
        SchemaCatalog.Relation table=target(ast,expressions,binding);
        reader.contract.mutationTarget=binding.contract();
        reader.contract.relations.add(reader.contract.mutationTarget);
        return table;
    }

    private SchemaCatalog.Relation target(Table ast,ExpressionReader expressions) throws SqlProblem {
        return target(ast,expressions,null);
    }

    private SchemaCatalog.Relation target(Table ast,ExpressionReader expressions,RelationScope.Binding binding) throws SqlProblem {
        if (ast==null || binding==null && ast.getAlias()!=null || ast.getPivot()!=null || ast.getUnPivot()!=null)
            throw cursor.problem("DML_TARGET_RELATION_REQUIRED");
        SchemaCatalog.Relation table=reader.schema.lookup(ast,dialect);
        if (table==null || !table.orderedFields || table.fields.isEmpty()) throw cursor.problem("DML_TARGET_SCHEMA_REQUIRED");
        List<String> destination=reader.mappedTable(table.name);
        SchemaCatalog.WriteContract contract=effectsFor(table);
        for (SchemaCatalog.Field field:table.fields.values()) {
            if (field==null || !field.acceptsAssignment(dialect)) throw cursor.problem("DML_COLUMN_DOMAIN_REQUIRED");
            if (!field.type.knownNumericDomain(dialect) && contract.upsertKey.contains(field.name))
                throw cursor.problem("DML_UPSERT_KEY_REQUIRED");
        }
        if (binding==null) expressions.relationName(ast,destination);
        else RelationScope.consumeBinding(binding,expressions);
        return table;
    }

    private List<String> columnList(ExpressionList<Column> list,SchemaCatalog.Relation table,ExpressionReader expressions)
            throws SqlProblem {
        if (list==null) throw cursor.problem("DML_COLUMN_LIST_REQUIRED");
        Set<String> names=new LinkedHashSet<>();
        cursor.expect("(");
        List<Column> items=SqlSyntax.astSnapshot(list,Column.class,cursor.position());
        if (items.isEmpty()) throw cursor.problem("DML_COLUMN_LIST_REQUIRED");
        for (Column item:items) {
            if (!names.isEmpty()) cursor.expect(",");
            String name=column(item,table,expressions);
            if (!names.add(name)) throw cursor.problem("DML_COLUMN_CONFLICT");
        }
        cursor.expect(")");
        return new ArrayList<>(names);
    }

    private String column(Column ast,SchemaCatalog.Relation table,ExpressionReader expressions) throws SqlProblem {
        if (ast==null || ast.getColumnName()==null || ast.getTable()!=null && ast.getTable().getName()!=null) throw cursor.problem("DML_COLUMN_REFERENCE_REQUIRED");
        String name=SchemaCatalog.identifier(ast.getColumnName(),dialect);
        if (!table.fields.containsKey(name)) throw cursor.problem("DML_COLUMN_DOMAIN_REQUIRED");
        expressions.objectName(ast.getColumnName(),reader.mappings.column(table.name,name));
        return name;
    }

    private List<List<TypedValue>> values(Values values,SchemaCatalog.Relation table,List<String> columns,
                                          ExpressionReader expressions,InsertRows shape) throws SqlProblem {
        ExpressionList<?> list=values.getExpressions();
        if (list==null) throw cursor.problem("DML_VALUES_SHAPE_REQUIRED");
        List<List<TypedValue>> result=new ArrayList<>();
        if (list instanceof ParenthesedExpressionList<?>) {
            result.add(tuple(list,table,columns,expressions,shape,null,false));
            return result;
        }
        List<Expression> rows=SqlSyntax.astSnapshot(list,Expression.class,cursor.position());
        if (rows.isEmpty()) throw cursor.problem("DML_VALUES_SHAPE_REQUIRED");
        if (rows.size()>1) cursor.syntax.observe(SqlPlan.Feature.MULTI_ROW_VALUES);
        boolean project=rows.size()>cursor.syntax.targetValuesRowLimit(reader.target);
        for (Expression row:rows) {
            Span before=result.isEmpty()?null:cursor.expect(",").span;
            if (row instanceof ParenthesedExpressionList<?>) {
                result.add(tuple((ParenthesedExpressionList<?>)row,table,columns,expressions,shape,before,project));
            } else if (row instanceof Parenthesis) {
                result.add(tuple(Collections.singletonList(((Parenthesis)row).getExpression()),table,columns,expressions,shape,before,project));
            } else throw cursor.problem("DML_VALUES_SHAPE_REQUIRED");
        }
        return result;
    }

    private List<?> assignmentRow(List<?> row,int width) throws SqlProblem {
        if (row==null || width==0) throw cursor.problem("DML_ASSIGNMENT_COUNT_REQUIRED");
        // Freeze the row width before allocating offsets. A malformed parser
        // list must not change loop bounds while assignments are being read.
        List<?> cells=SqlSyntax.astCells(row,cursor.position());
        if (cells.size()!=width) throw cursor.problem("DML_ASSIGNMENT_COUNT_REQUIRED");
        return cells;
    }

    private List<TypedValue> tuple(List<? extends Expression> operands,SchemaCatalog.Relation table,List<String> columns,
                                  ExpressionReader expressions,InsertRows shape,Span before,boolean project) throws SqlProblem {
        List<?> row=assignmentRow(operands,columns.size());
        Span open=cursor.expect("(").span;
        int[] offsets=new int[row.size()];
        inputOffsets.add(offsets);
        List<TypedValue> result=new ArrayList<>();
        List<TypedValue> inputs=new ArrayList<>();
        for (int i=0;i<row.size();i++) {
            if (i>0) cursor.expect(",");
            int at=cursor.position();
            SchemaCatalog.Field field=table.fields.get(columns.get(i));
            offsets[i]=at;
            Expression input=SqlSyntax.astPart(row.get(i),Expression.class,at);
            if (defaultOperand(input)) {
                cursor.take();
                shape.containsDefault();
                TypedValue value=Mutation.defaultValue(field,at);
                inputs.add(value);
                result.add(value);
            } else {
                TypedValue value=expressions.writeInput(input,field);
                expressions.finishEvaluations(QueryContract.Node.Site.INSERT_VALUE,(inputOffsets.size()-1)*row.size()+i,at);
                TypedValue assigned=Mutation.assign(field,value,dialect,at);
                if (project && (input instanceof JdbcParameter || input instanceof NullValue)) {
                    TypedValue projected=shape.projectInput(new Span(at,cursor.previousEnd()),value,assigned,field.type,reader.target);
                    if (projected!=value) assigned=projected;
                    value=projected;
                }
                inputs.add(value);
                result.add(assigned);
            }
        }
        shape.add(new InsertRows.Tuple(before,open,cursor.expect(")").span),inputs,dialect);
        return result;
    }
}
