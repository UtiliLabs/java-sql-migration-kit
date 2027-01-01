package io.utililabs.jsm.sql;

import io.utililabs.jsm.source.Span;
import java.util.*;
import net.sf.jsqlparser.expression.Alias;
import net.sf.jsqlparser.expression.*;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.select.*;
import io.utililabs.jsm.sql.QueryContract.JoinKind;

/** A SELECT scope with stable relation ordinals and separate ON and projected nullability. */
final class RelationScope {
    // An explicit join extends only the factors since the previous comma.
    static final class JoinGroup {
        final int start;
        int lastRightOrFull=-1;
        JoinGroup(int start) { this.start=start; }
    }

    static final class Binding {
        final JoinGroup group;
        final Table table;
        final SchemaCatalog.Relation relation;
        final List<String> identity,physicalName;
        final String localName;
        final String mappedLocalName;
        final ObjectMappings mappings;
        final JoinKind kind;
        final int sourceQuery;
        final Map<String,String> keyAliases;
        final Expression on;
        final Join join;
        boolean startsGroup() { return join!=null && join.isSimple() && !lateral && kind==JoinKind.CROSS; }
        // Key order is significant for both the ON predicate and SELECT *.
        final Map<String,Integer> usingSources=new LinkedHashMap<>();
        boolean mergedKey(String name) { return kind==JoinKind.FULL && usingSources.containsKey(name); }
        final int previousRightOrFull;
        final QueryReader.Derived derived;
        final boolean lateral;
        final boolean symbolic,atMostOne;
        boolean ordinaryJoin;
        Span aliasAs,aliasTail;
        int sourceStart;
        Condition condition;

        final Alias alias;
        final List<Alias.AliasColumn> columnAliases;
        boolean exposes(String label) {
            return relation!=null && (sourceQuery<0?mappings.exposes(relation,label):relation.fields.containsKey(label));
        }

        Binding(FromItem item,QueryReader reader,JoinKind kind,Join join,Expression on,JoinGroup group,
                Map<String,QueryReader.Cte> ctes,int depth,RelationScope correlation) throws SqlProblem {
            alias=item.getAlias();
            columnAliases=alias==null || alias.getAliasColumns()==null?Collections.emptyList():
                    SqlSyntax.astSnapshot(alias.getAliasColumns(),Alias.AliasColumn.class,reader.cursor.position());
            if (!columnAliases.isEmpty() && !(item instanceof ParenthesedSelect))
                throw reader.cursor.problem("RELATION_ALIAS_COLUMNS_REQUIRED");
            Dialect dialect=reader.cursor.syntax.dialect;
            mappings=reader.mappings;
            this.kind=kind; this.join=join; this.on=on;
            this.group=group;
            this.previousRightOrFull=group.lastRightOrFull;
            lateral=correlation!=null;
            if (item instanceof Table) {
                table=(Table)item;
                derived=null;
                List<String> spelled=SchemaCatalog.tableName(table,dialect);
                boolean nativeDual=DialectGrammar.nativeDualName(dialect,spelled);
                if (nativeDual && !DialectGrammar.systemDual(reader.cursor.syntax.profile))
                    throw new SqlProblem("SINGLE_ROW_RELATION_PROFILE_REQUIRED",tableOffset(table,reader.cursor));
                QueryReader.Cte cte=spelled.size()==1?ctes.get(spelled.get(0)):null;
                if (cte==null && spelled.size()==1 && reader.shadowsTable(ctes,spelled.get(0),dialect))
                    throw new SqlProblem("CTE_CASE_RESOLUTION_REQUIRED",tableOffset(table,reader.cursor));
                if (cte!=null && cte.relation==null)
                    throw reader.cursor.problem(cte.pendingSibling?"CTE_OUTER_RELATION_REQUIRED":"CTE_FORWARD_OR_RECURSIVE_REFERENCE");
                if (cte!=null) cte.referenced=true;
                try {
                    if (cte!=null) relation=cte.relation;
                    else if (reader.cursor.syntax.ast instanceof net.sf.jsqlparser.statement.select.Select)
                        relation=reader.schema.readRelation(spelled,mappings);
                    else relation=reader.schema.lookup(spelled);
                }
                catch (SqlProblem problem) { throw problem.atOffset(tableOffset(table,reader.cursor)); }
                if (nativeDual && relation==null)
                    throw new SqlProblem("SINGLE_ROW_RELATION_CONTRACT_REQUIRED",tableOffset(table,reader.cursor));
                physicalName=cte==null && relation!=null?relation.name:spelled;
                sourceQuery=cte==null?-1:cte.query;
                identity=cte==null?reader.mappedTable(physicalName):physicalName;
                if (cte==null && identity.size()==1 && reader.shadowsTable(ctes,identity.get(0),reader.target))
                    throw new SqlProblem("CTE_CASE_RESOLUTION_REQUIRED",tableOffset(table,reader.cursor));
                localName=SchemaCatalog.identifier(alias==null?table.getName():alias.getName(),dialect);
                mappedLocalName=alias==null?identity.get(identity.size()-1):localName;
                symbolic=relation==null && !reader.schema.hasRelationInventory() && identity.equals(physicalName);
            } else {
                if (!(item instanceof ParenthesedSelect) || alias==null) throw reader.cursor.problem("RELATION_SCOPE_RULE_REQUIRED");
                table=null;
                localName=SchemaCatalog.identifier(alias.getName(),dialect);
                mappedLocalName=localName;
                derived=reader.derived((ParenthesedSelect)item,ctes,depth,correlation);
                identity=physicalName=Collections.singletonList(localName);
                List<String> outputNames=new ArrayList<>(columnAliases.size());
                for (Alias.AliasColumn column:columnAliases) {
                    if (column.name==null || column.name.isEmpty() || column.colDataType!=null)
                        throw reader.cursor.problem("RELATION_ALIAS_COLUMNS_REQUIRED");
                    outputNames.add(SchemaCatalog.identifier(column.name,dialect));
                }
                if (!outputNames.isEmpty() && outputNames.size()!=derived.query.columns.size()) {
                    if (dialect!=Dialect.POSTGRESQL || outputNames.size()>derived.query.columns.size())
                        throw reader.cursor.problem("RELATION_ALIAS_COLUMN_COUNT_REQUIRED");
                    for (int i=outputNames.size();i<derived.query.columns.size();i++) {
                        String label=derived.query.columns.get(i).label;
                        if (label==null || label.isEmpty()) throw reader.cursor.problem("RELATION_ALIAS_COLUMNS_REQUIRED");
                        outputNames.add(label);
                    }
                }
                relation=reader.rowShape(localName,derived.query,outputNames);
                sourceQuery=derived.query.id;
                symbolic=false;
            }
            long bound=sourceQuery>=0 && sourceQuery<reader.contract.nodes.size()
                    ?reader.contract.nodes.get(sourceQuery).resultRows:RowBounds.UNKNOWN;
            atMostOne=bound==0 || bound==1;
            keyAliases=projectionAliases(reader);
        }

        // Carry repeated scalar positions through CTE column lists and derived
        // aliases without enumerating the Cartesian product of key spellings.
        private Map<String,String> projectionAliases(QueryReader reader) throws SqlProblem {
            QueryContract graph=reader.contract;
            if (sourceQuery<0 || sourceQuery>=graph.nodes.size() || relation==null) return Collections.emptyMap();
            QueryContract.Node node=graph.nodes.get(sourceQuery);
            while (node.kind==QueryContract.Kind.GROUP) {
                QueryContract.Node inner=reader.groupInput(node);
                if (inner.id<=node.id) throw new SqlProblem("AST_EXPRESSION_INCOMPLETE",node.sourceStart);
                node=inner;
            }
            if (node.kind!=QueryContract.Kind.BLOCK || node.recursive || node.columns.size()!=relation.fields.size())
                return Collections.emptyMap();
            Map<Scalar,String> first=new HashMap<>();
            Map<String,String> aliases=new HashMap<>();
            int position=0;
            for (String name:relation.fields.keySet()) {
                TypedValue value=node.columns.get(position++).value;
                if (!(value instanceof Scalar) || !((Scalar)value).directKey()) continue;
                String original=first.putIfAbsent((Scalar)value,name);
                if (original!=null) aliases.put(name,original);
            }
            return Collections.unmodifiableMap(aliases);
        }
        private static int tableOffset(Table table,SqlCursor cursor) {
            if (table.getASTNode()!=null && table.getASTNode().jjtGetFirstToken()!=null) {
                int at=table.getASTNode().jjtGetFirstToken().absoluteBegin-1;
                String name=table.getSchemaName()==null?table.getName():table.getSchemaName();
                if (at>=0 && name!=null && cursor.syntax.sql.startsWith(name,at)) return at;
            }
            return cursor.position();
        }

        QueryContract.Relation contract() {
            List<Set<String>> keys=new ArrayList<>();
            for (Set<String> candidate:relation==null?Collections.<Set<String>>emptyList():relation.candidateKeys) {
                Set<String> mapped=new LinkedHashSet<>();
                boolean distinguishesPadding=false;
                for (String column:candidate) {
                    SchemaCatalog.Field field=relation.fields.get(column);
                    if (field==null) break;
                    distinguishesPadding|=field.notNull;
                    mapped.add(mappedField(column));
                }
                // The two unmatched sides of a FULL JOIN can both produce an
                // all-NULL tuple even when each derived input is DISTINCT.
                if (kind==JoinKind.FULL && !distinguishesPadding) continue;
                if (mapped.size()!=candidate.size()) continue;
                if (!keyAliases.isEmpty()) {
                    Set<String> canonical=new LinkedHashSet<>();
                    for (String name:mapped) canonical.add(keyAliases.getOrDefault(name,name));
                    mapped=canonical;
                }
                keys.add(Collections.unmodifiableSet(mapped));
            }
            Map<Set<String>,Set<String>> conditional=new LinkedHashMap<>();
            if (relation!=null) for (Set<String> candidate:relation.nullableKeys) {
                Set<String> mapped=new LinkedHashSet<>(),required=new LinkedHashSet<>();
                for (String column:candidate) {
                    String label=mappedField(column);
                    mapped.add(label);
                    if (!relation.fields.get(column).notNull) required.add(label);
                }
                if (mapped.size()==candidate.size()) conditional.put(mapped,required);
            }
            JoinKind effective=ordinaryJoin && kind==JoinKind.CROSS?JoinKind.INNER:kind;
            if (lateral && !ordinaryJoin && kind==JoinKind.INNER && condition==null) effective=JoinKind.CROSS;
            return new QueryContract.Relation(identity,mappedLocalName,sourceQuery,effective,condition,aliasAs,Collections.unmodifiableList(keys),
                    Collections.unmodifiableMap(conditional),lateral && !ordinaryJoin,atMostOne,sourceStart,keyAliases,
                    sourceQuery<0 || relation==null?Collections.emptyList():relation.fields.keySet(),group.start,columnAliases.size(),aliasTail);
        }

        String mappedField(String field) { return sourceQuery<0?mappings.column(physicalName,field):field; }
    }
    final List<Binding> bindings=new ArrayList<>();
    void checkOrderLabels(Map<String,Integer> labels,List<QueryContract.Column> columns,boolean folded) {
        if (labels.isEmpty()) return;
        // A self-join exposes the same field set through multiple aliases.
        // Such a name cannot be the sole input of a projected ORDER BY label.
        // Index by the resolved relation, never the last component of its name.
        Map<SchemaCatalog.Relation,Integer> owners=new IdentityHashMap<>();
        for (int i=0;i<bindings.size();i++) {
            if ((i&255)==255) SqlEngine.checkAnalysisCancellation();
            SchemaCatalog.Relation relation=bindings.get(i).relation;
            if (relation!=null) owners.merge(relation,i,(first,other)->-1);
        }
        int checked=0;
        for (Binding binding:bindings) {
            Integer owner=owners.remove(binding.relation);
            if (owner==null) continue;
            for (String name:binding.relation.fields.keySet()) {
                if ((++checked&255)==0) SqlEngine.checkAnalysisCancellation();
                String mapped=binding.mappedField(name);
                checkOrderLabel(labels,columns,folded?IdentifierRules.collisionKey(name):name,mapped,owner);
                if (!name.equals(mapped))
                    checkOrderLabel(labels,columns,folded?IdentifierRules.collisionKey(mapped):mapped,mapped,owner);
            }
        }
    }
    private static void checkOrderLabel(Map<String,Integer> labels,List<QueryContract.Column> columns,
                                        String label,String mapped,int relation) {
        int index=labels.getOrDefault(label,0);
        if (index<=0) return;
        TypedValue projected=columns.get(index-1).value;
        if (projected instanceof Scalar) {
            Scalar scalar=(Scalar)projected;
            if (relation>=0 && scalar.scopeDepth==0 && scalar.relation==relation && scalar.field!=null &&
                    scalar.field.name.equals(mapped) && scalar.inputType==scalar.type) return;
        }
        labels.put(label,-1);
    }
    final long inputRows;
    private final boolean grouped;
    private final Map<String,Integer> qualifiers;
    private final Map<String,Integer> destinationAliases;
    private final QueryReader reader;

    static boolean reviewCase(Dialect dialect) {
        return dialect==Dialect.SQLSERVER || dialect.has(Dialect.Feature.COLUMN_CASE_REVIEW);
    }

    private boolean exposesAfterMapping(Binding binding,String name) {
        return binding.exposes(name) || reviewCase(target) && reader.exposesIgnoringCase(binding,name,true);
    }
    private final Dialect db;
    private final Dialect target;
    private final boolean systemDual;
    private final RelationScope parent;
    private long externalLookups;
    long externalLookups() { return externalLookups; }
    private final Set<String> usingColumns=new LinkedHashSet<>();
    private int firstVisible,visible;
    private JoinGroup currentGroup=new JoinGroup(0);
    private boolean inJoin;
    LegacyOuterJoin legacy;
    void outerMarker(SqlCursor cursor,TypedValue value) throws SqlProblem {
        if (legacy==null || !inJoin) throw cursor.problem("LEGACY_JOIN_SCOPE_REQUIRED");
        legacy.consume(cursor,value);
    }

    RelationScope(PlainSelect select,QueryReader reader,RelationScope parent,Map<String,QueryReader.Cte> ctes,int depth) throws SqlProblem {
        db=reader.cursor.syntax.dialect;
        target=reader.target;
        this.reader=reader;
        qualifiers=reviewCase(db)?new TreeMap<>(String.CASE_INSENSITIVE_ORDER):new HashMap<>();
        destinationAliases=reviewCase(target)?new TreeMap<>(String.CASE_INSENSITIVE_ORDER):new HashMap<>();
        this.parent=parent;
        grouped=select.getGroupBy()!=null;
        systemDual=isSystemDual(select,reader.cursor.syntax.profile);
        if (select.getFromItem()!=null && !systemDual) add(select.getFromItem(),reader,JoinKind.FROM,null,null,ctes,depth);
        int groupStart=0;
        List<Join> joins=select.getJoins();
        if (joins!=null) joins=SqlSyntax.astSnapshot(joins,Join.class,reader.cursor.position());
        legacy=LegacyOuterJoin.read(select,joins,reader.cursor);
        if (joins!=null) for (Join join:joins) {
            if (bindings.isEmpty() || join.getRightItem()==null) throw reader.cursor.problem("RELATION_SCOPE_RULE_REQUIRED");
            if (join.isStraight() ||
                    join.isSemi() || join.isGlobal() || join.isWindowJoin() || join.getJoinHint()!=null)
                throw new SqlProblem("RELATION_SCOPE_RULE_REQUIRED",0);
            // A final comma after a single explicit join tree has that
            // entire tree as its left input. A preceding comma or a join
            // following the lateral factor changes precedence on lowering.
            boolean commaLateral=join.isSimple() && join.getRightItem() instanceof LateralSubSelect;
            if (commaLateral && (db!=Dialect.POSTGRESQL || groupStart!=0 || join!=joins.get(joins.size()-1)))
                throw reader.cursor.problem("LATERAL_JOIN_SCOPE_REQUIRED");
            if (join.isSimple() && !commaLateral && legacy==null) {
                groupStart=bindings.size();
                currentGroup=new JoinGroup(groupStart);
            } else if (groupStart>0 && (join.isApply() ||
                    join.getRightItem() instanceof LateralSubSelect ||
                    bindings.get(groupStart).symbolic && !join.isCross()))
                throw reader.cursor.problem("MIXED_JOIN_PRECEDENCE_REQUIRED");
            JoinKind kind=join.isCross() || join.isSimple()?JoinKind.CROSS:join.isFull()?JoinKind.FULL:
                    join.isLeft() || join.isApply() && join.isOuter()?JoinKind.LEFT:join.isRight()?JoinKind.RIGHT:JoinKind.INNER;
            if (join.isOuter() && (kind==JoinKind.INNER || kind==JoinKind.CROSS))
                throw new SqlProblem("JOIN_KIND_CONFLICT",0);
            Collection<Expression> rawConditions=join.getOnExpressions();
            List<Expression> conditions=rawConditions==null?Collections.emptyList():
                    SqlSyntax.astSnapshot(rawConditions,Expression.class,reader.cursor.position());
            if (legacy!=null) {
                if (!conditions.isEmpty() || join.isNatural() || join.isApply()) throw reader.cursor.problem("LEGACY_JOIN_SCOPE_REQUIRED");
                kind=legacy.kind;
                conditions=Collections.singletonList(legacy.match);
            }
            int count=conditions.size();
            List<Column> using=join.getUsingColumns();
            Map<String,Integer> sources=null;
            boolean lateral=join.getRightItem() instanceof LateralSubSelect;
            if (join.isApply() || lateral) {
                if (join.isSimple() && !commaLateral || join.isNatural() || using!=null && !using.isEmpty() ||
                        kind!=JoinKind.CROSS && kind!=JoinKind.LEFT && !(lateral && kind==JoinKind.INNER) ||
                        !(join.getRightItem() instanceof ParenthesedSelect) || join.isApply() && lateral ||
                        count!=(join.isApply() || kind==JoinKind.CROSS?0:1))
                    throw reader.cursor.problem("LATERAL_JOIN_SCOPE_REQUIRED");
                if (join.isApply()?!LateralJoin.apply(reader.cursor.syntax.profile):!LateralJoin.lateral(reader.cursor.syntax.profile))
                    throw reader.cursor.problem("LATERAL_JOIN_PROFILE_REQUIRED");
            } else if (join.isNatural() || using!=null && !using.isEmpty()) {
                if (db==Dialect.SQLSERVER || kind==JoinKind.CROSS || count!=0 ||
                        bindings.isEmpty() || bindings.size()-groupStart>1 && db!=Dialect.POSTGRESQL &&
                        (kind==JoinKind.FULL || join.isNatural()) ||
                        using!=null && (using.size()>8 || join.isNatural() && !using.isEmpty()))
                    throw reader.cursor.problem("JOIN_USING_SCOPE_REQUIRED");
                sources=new LinkedHashMap<>();
                if (using!=null) for (Column column:SqlSyntax.astSnapshot(using,Column.class,reader.cursor.position())) {
                    if (column.getTable()!=null) throw reader.cursor.problem("JOIN_USING_KEY_REQUIRED");
                    String name=SchemaCatalog.identifier(column.getColumnName(),db);
                    if (sources.containsKey(name)) throw reader.cursor.problem("JOIN_USING_KEY_REQUIRED");
                    int owner=keyOwner(name,groupStart,bindings.size(),reader.cursor.position());
                    sources.put(name,owner);
                }
            } else if (count!=(kind==JoinKind.CROSS?0:1)) throw new SqlProblem("JOIN_CONDITION_REQUIRED",0);
            add(join.getRightItem(),reader,kind,join,count==1?conditions.get(0):null,ctes,depth);
            if (sources!=null) {
                if (join.isNatural()) naturalColumns(reader.cursor,sources,groupStart);
                // A named edge needs a real right schema. A separate comma
                // sibling may still expose explicitly qualified symbolic fields.
                if (bindings.get(bindings.size()-1).relation==null)
                    throw reader.cursor.problem("RELATION_CONTRACT_REQUIRED");
                for (Map.Entry<String,Integer> source:sources.entrySet()) {
                    if (bindings.get(source.getValue()).mergedKey(source.getKey()) &&
                            db!=Dialect.POSTGRESQL)
                        throw reader.cursor.problem("JOIN_USING_COALESCED_KEY_REQUIRED");
                }
                bindings.get(bindings.size()-1).usingSources.putAll(sources);
                usingColumns.addAll(sources.keySet());
            }
        }
        visible=bindings.size();
        inputRows=RowBounds.joined(bindings,reader.contract);
    }

    private void naturalColumns(SqlCursor cursor,Map<String,Integer> sources,int groupStart) throws SqlProblem {
        int end=bindings.size()-1;
        Binding right=bindings.get(end);
        for (int i=groupStart;i<=end;i++) {
            SchemaCatalog.Relation relation=bindings.get(i).relation;
            if (relation==null || !relation.orderedFields)
                throw cursor.problem("JOIN_USING_SCHEMA_COMPLETENESS_REQUIRED");
        }
        // PostgreSQL discovers common names in the projected left order.
        // Merged keys precede the remaining input fields, newest edge first.
        // Resolve only matches, so unrelated duplicate labels stay legal.
        int scanned=0;
        for (int i=end-1;i>groupStart;i--)
            for (String name:bindings.get(i).usingSources.keySet())
                naturalKey(cursor,sources,groupStart,end,right,name);
        for (int i=groupStart;i<end;i++) {
            for (String name:bindings.get(i).relation.fields.keySet()) {
                if ((++scanned&63)==0) SqlSyntax.checkpoint(cursor.position());
                naturalKey(cursor,sources,groupStart,end,right,name);
            }
        }
    }

    private void naturalKey(SqlCursor cursor,Map<String,Integer> sources,int begin,int end,Binding right,
                            String name) throws SqlProblem {
        if (sources.containsKey(name)) return;
        if (right.relation.fields.containsKey(name)) {
            if (sources.size()>=8) throw cursor.problem("JOIN_USING_SCOPE_REQUIRED");
            int owner=keyOwner(name,begin,end,cursor.position());
            sources.put(name,owner);
        } else if (possibleCaseMatch(right,name)) throw cursor.problem("JOIN_USING_KEY_CASE_REQUIRED");
    }

    private static boolean isSystemDual(PlainSelect select,DialectProfile profile) throws SqlProblem {
        if (!DialectGrammar.systemDual(profile) || !(select.getFromItem() instanceof Table) ||
                select.getJoins()!=null && !select.getJoins().isEmpty()) return false;
        Table table=(Table)select.getFromItem();
        List<?> names=SchemaCatalog.tableParts(table,0);
        return table.getAlias()==null && table.getPivot()==null && table.getUnPivot()==null && names.size()==2 &&
                Token.sameWord(table.getSchemaName(),"SYS") && Token.sameWord(table.getName(),"DUAL");
    }
    private void add(FromItem item,QueryReader reader,JoinKind kind,Join join,Expression on,Map<String,QueryReader.Cte> ctes,
                     int depth) throws SqlProblem {
        if (item==null) throw reader.cursor.problem("RELATION_SCOPE_RULE_REQUIRED");
        boolean lateral=join!=null && (join.isApply() || item instanceof LateralSubSelect);
        if (item instanceof LateralSubSelect && !lateral) throw reader.cursor.problem("LATERAL_JOIN_SCOPE_REQUIRED");
        visible=bindings.size();
        Binding binding=new Binding(item,reader,kind,join,on,currentGroup,ctes,depth,lateral?this:null);
        if (qualifiers.putIfAbsent(aliasKey(binding.localName,db),bindings.size())!=null ||
                destinationAliases.putIfAbsent(aliasKey(binding.mappedLocalName,target),bindings.size())!=null)
            throw new SqlProblem("RELATION_ALIAS_CONFLICT",0);
        if (kind==JoinKind.RIGHT || kind==JoinKind.FULL) currentGroup.lastRightOrFull=bindings.size();
        bindings.add(binding);
    }
    boolean isEmpty() { return bindings.isEmpty(); }

    boolean uniqueWindowKeys(Collection<Scalar> keys,Condition filter) {
        return !grouped && (inputRows==0 || inputRows==1 || uniqueInputs(keys,filter));
    }

    boolean uniqueInputs(Collection<Scalar> keys,Condition filter) {
        if (bindings.isEmpty()) return true;
        List<QueryContract.Relation> inputs=new ArrayList<>();
        for (Binding binding:bindings) {
            if (binding.relation==null) return false;
            inputs.add(binding.contract());
        }
        return uniqueKeys(inputs,keys,filter);
    }

    static boolean coversKey(QueryContract.Relation relation,Set<String> fixed) {
        return !relation.lateral && relation.candidateKeys.stream().anyMatch(key->!key.isEmpty() && fixed.containsAll(key));
    }

    static boolean uniqueKeys(List<QueryContract.Relation> inputs,Collection<Scalar> keys,Condition filter) {
        if (inputs.isEmpty()) return false;
        KeyProof proof=new KeyProof(inputs,filter);
        for (Scalar key:keys) if (key.directKey()) proof.fix(key);
        return proof.complete();
    }

    // Preserve only the positions needed to distinguish rows. In particular,
    // projecting a non-key payload does not make it a required paging key.
    static BitSet projectedKey(List<QueryContract.Relation> inputs,List<QueryContract.Column> columns,Condition filter) {
        if (inputs.isEmpty()) return null;
        KeyProof proof=new KeyProof(inputs,filter);
        if (proof.unsupported) return null;
        Map<Integer,Map<String,Integer>> positions=new LinkedHashMap<>();
        for (int i=0;i<columns.size();i++) {
            TypedValue value=columns.get(i).value;
            if (!(value instanceof Scalar)) continue;
            Scalar scalar=(Scalar)value;
            if (scalar.directKey() && scalar.relation<inputs.size())
                positions.computeIfAbsent(scalar.relation,key->new HashMap<>()).putIfAbsent(inputs.get(scalar.relation).keyName(scalar.field.name),i+1);
        }
        BitSet result=new BitSet();
        if (proof.complete()) return result;
        for (Map.Entry<Integer,Map<String,Integer>> projected:positions.entrySet()) {
            int owner=projected.getKey();
            if (proof.known.get(owner)) continue;
            Set<String> fixed=proof.fixed.get(owner);
            Map<String,Integer> available=projected.getValue();
            Set<String> winner=null;
            int minimum=Integer.MAX_VALUE;
            for (Set<String> key:proof.keys(owner)) {
                if (key.isEmpty()) continue;
                int cost=0;
                for (String field:key) {
                    if (fixed.contains(field)) continue;
                    if (!available.containsKey(field)) { cost=Integer.MAX_VALUE; break; }
                    cost++;
                }
                if (cost<minimum) { winner=key; minimum=cost; }
            }
            if (winner==null) continue;
            for (String field:winner) if (!fixed.contains(field)) result.set(available.get(field));
            proof.identify(owner);
            if (proof.complete()) return result;
        }
        // An equivalent projected column may belong to a different relation
        // than the key itself. Retain every additional anchor used in this proof.
        for (int i=0;i<columns.size();i++) {
            TypedValue value=columns.get(i).value;
            if (!(value instanceof Scalar)) continue;
            Scalar field=(Scalar)value;
            if (!field.directKey() || field.relation>=inputs.size() || proof.known.get(field.relation) ||
                    proof.fixed.get(field.relation).contains(inputs.get(field.relation).keyName(field.field.name))) continue;
            result.set(i+1);
            proof.fix(field);
            if (proof.complete()) return result;
        }
        return null;
    }

    static boolean preservesRow(List<QueryContract.Relation> inputs,Condition filter,int index) {
        if (index<0 || index>=inputs.size()) return false;
        if (inputs.size()==1) return true;
        KeyProof proof=new KeyProof(inputs,filter);
        proof.identify(index);
        return proof.complete();
    }

    // Bound the number of possible key tuples before aggregate and page checks.
    // Outer ON restrictions apply only after the padding proof succeeds.
    long contributorBound(Condition filter,QueryContract graph) {
        return contributorBound(filter,graph,Collections.emptySet());
    }

    long contributorBound(Condition filter,QueryContract graph,Collection<Scalar> fixedGroup) {
        // ON conditions are available here, unlike at scope construction.
        long joined=RowBounds.joined(bindings,graph);
        if (RowBounds.rejects(filter) || joined==0) return 0;
        if (bindings.isEmpty() || joined==1) return joined;
        List<QueryContract.Relation> inputs=new ArrayList<>();
        for (Binding binding:bindings) {
            if (binding.relation==null) return joined;
            inputs.add(binding.contract());
        }
        KeyProof proof=new KeyProof(inputs,filter);
        if (proof.paddedPrefixUnresolved) return joined;
        for (Scalar key:fixedGroup) if (key.directKey()) proof.fix(key);
        if (proof.complete()) return 1;
        if (proof.unsupported) return joined;
        long upper=1;
        // A source constrained by the preceding key closure contributes no extra factor.
        for (int i=0;i<inputs.size();i++) {
            if (proof.known.get(i)) continue;
            QueryContract.Relation relation=inputs.get(i);
            int id=relation.sourceQuery;
            long rows=id>=0 && id<graph.nodes.size()?graph.nodes.get(id).resultRows:RowBounds.UNKNOWN;
            if (rows==RowBounds.UNKNOWN) continue;
            long factor=Math.max(1,rows);
            if (upper>Long.MAX_VALUE/factor) return joined;
            upper*=factor;
            proof.identify(i);
            if (proof.complete()) break;
        }
        if (!proof.complete()) {
            long combinations=proof.enumerate(graph,db);
            if (combinations<1 || upper>Long.MAX_VALUE/combinations || !proof.complete()) return joined;
            upper*=combinations;
        }
        return joined==RowBounds.UNKNOWN?upper:Math.min(joined,upper);
    }

    static boolean singleWriteMatch(QueryContract.Relation target,List<QueryContract.Relation> sources,Condition filter) {
        if (filter==null || sources.isEmpty()) return false;
        List<QueryContract.Relation> inputs=new ArrayList<>(sources.size()+1);
        inputs.add(target);
        inputs.addAll(sources);
        return preservesRow(inputs,filter,0);
    }

    /** Necessary per-column bounds. Never enumerate combinations of disjuncts. */
    private static final class KeyDomains {
        final Map<Scalar,NumericRange> bounds=new HashMap<>();
        final Map<Scalar,Set<java.math.BigDecimal>> exclusions=new HashMap<>();

        void finish() {
            // Delay holes until intersections have made a wide interval small.
            exclusions.forEach((column,removed)->{
                NumericRange remaining=bounds.get(column).excluding(removed,column.type);
                if (remaining!=null) bounds.put(column,remaining);
            });
        }

        void include(Condition test,int depth,int[] budget) {
            if (test.op!=Condition.Op.OR) {
                test.restrictKey(bounds,exclusions);
                return;
            }
            if (depth>=16 || budget[0]<=0 || test.first==null || test.second==null) return;
            KeyDomains left=branch(test.first,depth+1,budget);
            if (left.bounds.isEmpty()) return;
            KeyDomains right=branch(test.second,depth+1,budget);
            // A column missing in either arm is unrestricted by the disjunction.
            left.bounds.forEach((column,a)->{
                NumericRange b=right.bounds.get(column);
                if (b==null || bounds.size()>=64 && !bounds.containsKey(column)) return;
                NumericRange combined=a.unionRows(b,column.type);
                NumericRange prior=bounds.get(column);
                if (prior!=null && combined!=null) combined=prior.intersection(combined);
                if (combined!=null) bounds.put(column,combined);
            });
        }

        private static KeyDomains branch(Condition root,int depth,int[] budget) {
            KeyDomains result=new KeyDomains();
            Deque<Condition> pending=new ArrayDeque<>();
            pending.push(root);
            while (!pending.isEmpty()) {
                if (--budget[0]<0) return new KeyDomains();
                Condition term=pending.pop().mandatoryTerm();
                if (term.op==Condition.Op.AND) {
                    if (term.first==null || term.second==null) return new KeyDomains();
                    pending.push(term.first);
                    pending.push(term.second);
                } else result.include(term,depth,budget);
            }
            result.finish();
            return result;
        }
    }

    /** Propagate only mandatory equalities. An unanchored cycle proves no row identity. */
    private static final class KeyProof {
        final List<QueryContract.Relation> inputs;
        final List<List<Scalar>> dependents=new ArrayList<>();
        final List<Set<String>> fixed=new ArrayList<>();
        final BitSet known=new BitSet();
        final Deque<Integer> ready=new ArrayDeque<>();
        final Map<Scalar,List<Scalar>> equalities=new HashMap<>();
        final int[] nullableSide;
        final Map<Integer,List<Integer>> singleMatches=new HashMap<>();
        final Map<Integer,List<Set<String>>> filteredKeys=new HashMap<>();
        final List<Condition> mandatoryFilters=new ArrayList<>();
        Map<Scalar,NumericRange> mandatoryBounds=Collections.emptyMap();
        final Deque<Scalar> anchors=new ArrayDeque<>();
        boolean unsupported,paddedPrefixUnresolved;

        KeyProof(List<QueryContract.Relation> inputs,Condition filter) {
            this.inputs=inputs;
            nullableSide=new int[inputs.size()];
            for (int i=0;i<inputs.size();i++) {
                dependents.add(new ArrayList<>());
                fixed.add(new HashSet<>());
            }
            for (QueryContract.Relation relation:inputs)
                if (relation.lateral) { unsupported=true; return; }
            Map<Integer,Set<String>> required=filter==null?new HashMap<>():filter.requiredColumns();
            // Work backwards through the left-deep join tree. A later
            // mandatory match can reject earlier padding. Never let an ON
            // clause prove its own outer join was matched.
            BitSet requiredOwners=new BitSet(inputs.size());
            Arrays.fill(nullableSide,-1);
            for (int owner:required.keySet())
                if (owner>=0 && owner<inputs.size()) requiredOwners.set(owner);
            for (int i=inputs.size()-1;i>0;i--) {
                QueryContract.Relation join=inputs.get(i);
                boolean padsLeft=(join.kind==JoinKind.RIGHT || join.kind==JoinKind.FULL) &&
                        requiredOwners.previousSetBit(i-1)<join.groupStart;
                boolean padsRight=(join.kind==JoinKind.LEFT || join.kind==JoinKind.FULL) && !requiredOwners.get(i);
                if (padsLeft && (padsRight || i-join.groupStart!=1)) {
                    // An entire padded subtree cannot be identified by one
                    // nullable leaf. Keep the explicit all-keys proof only.
                    paddedPrefixUnresolved=true;
                    return;
                }
                if (padsLeft || padsRight) {
                    // A two-input RIGHT join is driven by its right row. The
                    // local ON key may constrain its partner, never the driver.
                    nullableSide[i]=padsLeft?join.groupStart:i;
                    continue;
                }
                if (join.on==null) continue;
                for (Map.Entry<Integer,Set<String>> entry:join.on.requiredColumns().entrySet()) {
                    int owner=entry.getKey();
                    if (owner<0 || owner>i) continue;
                    required.computeIfAbsent(owner,k->new HashSet<>()).addAll(entry.getValue());
                    requiredOwners.set(owner);
                }
            }
            qualifyKeys(required);
            // A bounded derived source cannot multiply a prefix. A LEFT join emits
            // either the match or padding for each prefix, never both.
            for (int i=0;i<inputs.size();i++) if (inputs.get(i).atMostOne) identify(i);
            KeyDomains domains=new KeyDomains();
            int[] branchBudget={512};
            for (int i=1;i<inputs.size();i++) {
                QueryContract.Relation join=inputs.get(i);
                if (join.on!=null) collect(join.on,i,domains,branchBudget);
            }
            if (filter!=null) collect(filter,-1,domains,branchBudget);
            domains.finish();
            mandatoryBounds=domains.bounds;
            mandatoryBounds.forEach((column,range)->{
                if (range.exact()!=null) fix(column);
            });
        }

        List<Set<String>> keys(int owner) {
            return filteredKeys.getOrDefault(owner,inputs.get(owner).candidateKeys);
        }

        // Only restrictions applying to every emitted row may qualify a
        // nullable physical key. In particular, an outer ON is insufficient.
        private void qualifyKeys(Map<Integer,Set<String>> required) {
            for (Map.Entry<Integer,Set<String>> entry:required.entrySet()) {
                int index=entry.getKey();
                if (index<0 || index>=inputs.size()) continue;
                QueryContract.Relation input=inputs.get(index);
                input.nullableKeys.forEach((key,nullable)->{
                    if (entry.getValue().containsAll(nullable))
                        filteredKeys.computeIfAbsent(index,k->new ArrayList<>(input.candidateKeys)).add(key);
                });
            }
        }

        // ON proves uniqueness of a match, never non-nullability of the emitted row.
        // A fixed driving tuple emits either that one match or one padded row.
        private void singleMatch(int index,Set<String> bound) {
            int owner=nullableSide[index];
            if (known.get(owner)) return;
            QueryContract.Relation join=inputs.get(index);
            if (bound!=null) {
                QueryContract.Relation input=inputs.get(owner);
                if (bound.isEmpty() || !covers(bound,input.candidateKeys) && !covers(bound,input.nullableKeys.keySet())) return;
            }
            int next=owner==index?known.nextClearBit(join.groupStart):index;
            if (owner==index?next>=index:known.get(index)) identify(owner);
            else singleMatches.computeIfAbsent(next,k->new ArrayList<>()).add(index);
        }

        private static boolean covers(Set<String> fields,Collection<Set<String>> keys) {
            for (Set<String> key:keys) if (!key.isEmpty() && fields.containsAll(key)) return true;
            return false;
        }

        // Called only for admitted predicates. Lossless exact promotion is
        // injective on the key even when the opposite operand has more digits.
        private static boolean comparableKey(Scalar key,TypedValue operand) {
            SqlType other=operand.type();
            return other!=null && (key.type.sameDomain(other) ||
                    key.type.exactNumericDomain() && other.exactNumericDomain());
        }

        private static void matchField(Set<String> bound,QueryContract.Relation input,Scalar key,Scalar value,
                                       int start,int end) {
            if (!comparableKey(key,value)) return;
            if (value.constant() || value.origin==Scalar.Origin.BIND && !value.rawBind ||
                    value.origin==Scalar.Origin.COLUMN && value.scopeDepth>0 ||
                    value.directKey() && value.relation!=key.relation && value.relation>=start && value.relation<=end)
                bound.add(input.keyName(key.field.name));
        }

        void collect(Condition condition,int index,KeyDomains domains,int[] branchBudget) {
            int nullableSide=index<0?-1:this.nullableSide[index];
            Set<String> bound=nullableSide<0?null:new HashSet<>();
            if (nullableSide<0) mandatoryFilters.add(condition);
            Deque<Condition> pending=new ArrayDeque<>();
            pending.push(condition);
            while (!pending.isEmpty()) {
                Condition test=pending.pop().mandatoryTerm();
                if (test.op==Condition.Op.AND) {
                    if (test.first==null || test.second==null) { unsupported=true; return; }
                    pending.push(test.first);
                    pending.push(test.second);
                    continue;
                }
                if (nullableSide<0) domains.include(test,0,branchBudget);
                if (test.left instanceof Scalar && test.right instanceof Scalar &&
                        (test.op==Condition.Op.EQ || test.op==Condition.Op.NULL_SAFE_EQUAL &&
                                (test.left.nullability()==TypedValue.Nullability.NOT_NULL ||
                                        test.right.nullability()==TypedValue.Nullability.NOT_NULL))) {
                    Scalar a=(Scalar)test.left,b=(Scalar)test.right;
                    link(a,b,nullableSide);
                    link(b,a,nullableSide);
                    if (bound!=null && test.op==Condition.Op.EQ) {
                        // Ordinary equality rejects SQL NULL for each matched component.
                        QueryContract.Relation input=inputs.get(nullableSide);
                        int start=inputs.get(index).groupStart;
                        if (a.directKey() && a.relation==nullableSide) matchField(bound,input,a,b,start,index);
                        if (b.directKey() && b.relation==nullableSide) matchField(bound,input,b,a,start,index);
                    }
                }
            }
            if (bound!=null) singleMatch(index,bound);
        }

        // Count possible tuples per candidate key. Restrict over whole predicates so
        // an OR arm with no constraint on this column cannot be dropped from the proof.
        long enumerate(QueryContract graph,Dialect db) {
            if (mandatoryFilters.isEmpty()) return RowBounds.UNKNOWN;
            Map<Scalar,Long> domains=new LinkedHashMap<>();
            Deque<Condition> pending=new ArrayDeque<>(mandatoryFilters);
            while (!pending.isEmpty()) {
                Condition term=pending.pop().mandatoryTerm();
                collectDomain(domains,term.left);
                collectDomain(domains,term.right);
                if (term.op==Condition.Op.AND) {
                    if (term.first==null || term.second==null) return RowBounds.UNKNOWN;
                    pending.push(term.first);
                    pending.push(term.second);
                } else if (term.op==Condition.Op.IN && term.left instanceof Scalar &&
                        term.members!=null && !term.members.isEmpty()) {
                    Scalar key=(Scalar)term.left;
                    if (!domains.containsKey(key)) continue;
                    boolean stable=true;
                    for (TypedValue member:term.members) {
                        if (!(member instanceof Scalar) || !comparableKey(key,member)) { stable=false; break; }
                        Scalar value=(Scalar)member;
                        if (!value.constant() && !(value.origin==Scalar.Origin.BIND && !value.rawBind)) {
                            stable=false;
                            break;
                        }
                    }
                    if (stable) domains.merge(key,(long)term.members.size(),Math::min);
                } else if (term.op==Condition.Op.OR || term.op==Condition.Op.NOT ||
                        term.op==Condition.Op.IS_TRUE || term.op==Condition.Op.IS_NOT_TRUE) {
                    // Only discover columns below a disjunction or negation. An IN list
                    // in one branch cannot independently constrain the full predicate.
                    discover(term,domains);
                }
            }
            if (domains.isEmpty()) return RowBounds.UNKNOWN;
            List<QueryContract.Column> columns=new ArrayList<>();
            for (Scalar key:domains.keySet())
                columns.add(new QueryContract.Column(key,key.field.name,null));
            Map<Integer,Map<String,Long>> widths=new LinkedHashMap<>();
            // Use one shared traversal budget, even for a long chain of joins.
            // Narrowing stops at the last proven bound if the budget runs out.
            int[] budget={8192};
            for (Condition predicate:mandatoryFilters) {
                if (budget[0]<=0) break;
                columns=predicate.filteredOutputs(columns,graph,db,null,budget);
            }
            for (QueryContract.Column column:columns) {
                if (!(column.value instanceof Scalar)) continue;
                Scalar key=(Scalar)column.value;
                if (!domains.containsKey(key)) continue;
                long size=domains.get(key);
                long width=column.distinctValues();
                if (width>0) size=Math.min(size,width);
                if (size<Long.MAX_VALUE)
                    widths.computeIfAbsent(key.relation,k->new HashMap<>()).merge(inputs.get(key.relation).keyName(key.field.name),size,Math::min);
            }
            long count=1;
            for (Map.Entry<Integer,Map<String,Long>> entry:widths.entrySet()) {
                int owner=entry.getKey();
                if (known.get(owner)) continue;
                long best=Long.MAX_VALUE;
                for (Set<String> candidate:keys(owner)) {
                    if (candidate.isEmpty()) continue;
                    long factor=1;
                    for (String field:candidate) {
                        if (fixed.get(owner).contains(field)) continue;
                        Long width=entry.getValue().get(field);
                        if (width==null || factor>Long.MAX_VALUE/width) { factor=Long.MAX_VALUE; break; }
                        factor*=width;
                    }
                    best=Math.min(best,factor);
                }
                if (best==Long.MAX_VALUE || count>Long.MAX_VALUE/best) continue;
                count*=best;
                identify(owner);
                if (complete()) return count;
            }
            return RowBounds.UNKNOWN;
        }

        private void discover(Condition term,Map<Scalar,Long> domains) {
            Deque<Condition> pending=new ArrayDeque<>();
            pending.push(term);
            while (!pending.isEmpty()) {
                Condition child=pending.pop();
                collectDomain(domains,child.left);
                collectDomain(domains,child.right);
                if (child.first!=null) pending.push(child.first);
                if (child.second!=null) pending.push(child.second);
            }
        }

        private void collectDomain(Map<Scalar,Long> domains,TypedValue value) {
            if (!(value instanceof Scalar)) return;
            Scalar key=(Scalar)value;
            if (!key.directKey() || key.relation>=inputs.size() || known.get(key.relation) ||
                    fixed.get(key.relation).contains(inputs.get(key.relation).keyName(key.field.name))) return;
            NumericRange bound=mandatoryBounds.get(key);
            long size=bound==null?RowBounds.UNKNOWN:bound.cardinalityBound();
            domains.putIfAbsent(key,size>0?size:Long.MAX_VALUE);
        }

        void link(Scalar key,Scalar operand,int nullableSide) {
            if (!key.directKey() || key.relation>=inputs.size() ||
                    nullableSide>=0 && key.relation!=nullableSide || !comparableKey(key,operand)) return;
            // A correlated column is fixed within one execution of this subquery.
            if (operand.constant() || operand.origin==Scalar.Origin.BIND && !operand.rawBind ||
                    operand.origin==Scalar.Origin.COLUMN && operand.scopeDepth>0) {
                if (nullableSide<0) fix(key);
            } else if (operand.directKey() && operand.relation<inputs.size()) {
                if (operand.relation!=key.relation) dependents.get(operand.relation).add(key);
                // An outer join can pad one side. Its ON predicate proves
                // at most one match only once the driving row is identified.
                if (nullableSide<0 && !operand.equals(key))
                    equalities.computeIfAbsent(operand,k->new ArrayList<>()).add(key);
            }
        }

        void fix(Scalar key) {
            int owner=key.relation;
            if (owner<0 || owner>=inputs.size() || known.get(owner)) return;
            QueryContract.Relation relation=inputs.get(owner);
            if (relation!=null && fixed.get(owner).add(relation.keyName(key.field.name))) {
                anchors.addLast(key);
                if (keys(owner).stream().anyMatch(fixed.get(owner)::containsAll)) identify(owner);
            }
        }

        void identify(int index) {
            if (!known.get(index)) {
                known.set(index);
                ready.add(index);
            }
        }

        boolean complete() {
            if (unsupported) return false;
            while (!ready.isEmpty() || !anchors.isEmpty()) {
                List<Scalar> next;
                if (ready.isEmpty()) next=equalities.get(anchors.removeFirst());
                else {
                    int driver=ready.removeFirst();
                    next=dependents.get(driver);
                    List<Integer> waiting=singleMatches.remove(driver);
                    if (waiting!=null) for (int index:waiting) singleMatch(index,null);
                }
                if (next!=null) for (Scalar column:next) fix(column);
            }
            return known.cardinality()==inputs.size();
        }
    }

    boolean physical(Scalar value,int at) throws SqlProblem {
        return owner(value,at).bindings.get(value.relation).sourceQuery<0;
    }

    private RelationScope owner(Scalar value,int at) throws SqlProblem {
        if (value==null || value.field==null || value.scopeDepth<0 || value.relation<0)
            throw new SqlProblem("COLUMN_SCOPE_REQUIRED",at);
        RelationScope scope=this;
        for (int i=0;i<value.scopeDepth;i++) {
            scope=scope.parent;
            if (scope==null) throw new SqlProblem("COLUMN_SCOPE_REQUIRED",at);
        }
        if (value.relation<scope.firstVisible || value.relation>=scope.visible || value.relation>=scope.bindings.size())
            throw new SqlProblem("COLUMN_SCOPE_REQUIRED",at);
        return scope;
    }

    private static String aliasKey(String name,Dialect dialect) {
        return reviewCase(dialect)?IdentifierRules.collisionKey(name):name;
    }

    private Integer qualifiedBinding(List<String> path,int at) throws SqlProblem {
        if (path==null || path.isEmpty()) throw new SqlProblem("COLUMN_SCOPE_REQUIRED",at);
        String qualifier=path.get(path.size()-1);
        if (qualifier==null || qualifier.isEmpty()) throw new SqlProblem("COLUMN_SCOPE_REQUIRED",at);
        Integer index=qualifiers.get(aliasKey(qualifier,db));
        if (index!=null && !qualifier.equals(bindings.get(index).localName))
            throw new SqlProblem("COLUMN_SCOPE_AMBIGUOUS",at);
        if (index==null || path.size()==1) return index;
        Binding owner=bindings.get(index);
        // The qualifier was matched against the local spelling above. An
        // approved synonym can differ from its base only in that last part.
        if (owner.alias!=null || owner.sourceQuery>=0 || path.size()!=2 || owner.physicalName.size()!=2 ||
                !owner.physicalName.get(0).equals(path.get(0)) || owner.identity.size()!=2)
            throw new SqlProblem("COLUMN_SCOPE_REQUIRED",at);
        return index;
    }

    private static void readQualifier(Table qualifier,Binding owner,ExpressionReader reader) throws SqlProblem {
        if (qualifier.getSchemaName()!=null) {
            reader.objectName(qualifier.getSchemaName(),owner.identity.get(0));
            reader.cursor.expect(".");
        }
        if (owner.alias==null) reader.objectName(qualifier.getName(),owner.mappedLocalName);
        else reader.tableAlias(qualifier.getName());
        reader.cursor.expect(".");
    }

    // Search only scopes that can capture this particular reference after remapping.
    private String checkCapture(Scalar value,Binding original,boolean qualified,int at) throws SqlProblem {
        String qualifier=original.mappedLocalName;
        boolean collision=false,shadowed=false;
        RelationScope scope=this;
        for (int depth=0;depth<=value.scopeDepth;depth++,scope=scope.parent) {
            if ((depth&31)==31) SqlSyntax.checkpoint(at);
            // JOIN ON and LATERAL can see only a subrange of the registered
            // names. A later sibling must not shadow an earlier correlation.
            Integer alias=scope.destinationAliases.get(aliasKey(qualifier,scope.target));
            if (alias!=null && alias>=scope.firstVisible && alias<scope.visible &&
                    scope.bindings.get(alias)!=original) shadowed=true;
            if (!qualified && !collision) collision=scope.captures(value.field.name,original,at);
            if ((qualified || collision) && shadowed) throw new SqlProblem("COLUMN_SCOPE_AMBIGUOUS",at);
        }
        return collision?qualifier:null;
    }

    private boolean captures(String name,Binding original,int at) throws SqlProblem {
        for (int i=firstVisible;i<visible;i++) {
            if (((i-firstVisible)&63)==63) SqlSyntax.checkpoint(at);
            Binding candidate=bindings.get(i);
            if (candidate!=original && exposesAfterMapping(candidate,name)) return true;
        }
        return false;
    }

    Scalar column(Column column,ExpressionReader reader,int at) throws SqlProblem {
        if (column==null) throw new SqlProblem("AST_EXPRESSION_INCOMPLETE",at);
        String qualifierIssue=reader.requiredQualifierIssue();
        if (qualifierIssue!=null && (column.getTable()==null || column.getTable().getName()==null))
            throw new SqlProblem(qualifierIssue,at);
        Table qualifier=column.getTable();
        Scalar value=resolve(column,at);
        RelationScope scope=owner(value,at);
        Binding binding=scope.bindings.get(value.relation);
        if (qualifier!=null) {
            if (value.scopeDepth>0 && qualifier.getSchemaName()==null)
                checkCapture(value,binding,true,at);
            readQualifier(qualifier,binding,reader);
        } else {
            String sourceName=SchemaCatalog.identifier(column.getColumnName(),db);
            if (scope.mergedAt(sourceName)>=0) {
                if (target==Dialect.SQLSERVER) {
                    if (value.scopeDepth>0) checkCapture(value,binding,true,at);
                    reader.usingKeyQualifiers.put(new Span(at,at),binding.mappedLocalName);
                } else if (value.scopeDepth>0) {
                    // The merged key must stay unqualified. Only inner scopes
                    // can capture it, not the two inputs which produced it.
                    for (RelationScope inner=this;inner!=scope;inner=inner.parent)
                        if (inner.captures(value.field.name,binding,at))
                            throw new SqlProblem("COLUMN_SCOPE_AMBIGUOUS",at);
                }
            } else if (value.scopeDepth>0 || visible>1) {
                String required=checkCapture(value,binding,false,at);
                if (required!=null) reader.requiredOwners.put(new Span(at,at),required);
            }
        }
        reader.objectName(column.getColumnName(),value.field.name);
        return value;
    }

    private int mergedAt(String name) {
        if (usingColumns.contains(name))
            for (int i=visible-1;i>firstVisible;i--) if (bindings.get(i).usingSources.containsKey(name)) return i;
        return -1;
    }

    /** Resolve a left-deep join prefix. A FULL key needs both sides, never a single owner. */
    private int keyOwner(String name,int begin,int end,int at) throws SqlProblem {
        Integer owner=null;
        for (int i=begin;i<end;i++) {
            Binding next=bindings.get(i);
            if (next.relation==null) throw new SqlProblem("RELATION_CONTRACT_REQUIRED",at);
            if (next.usingSources.containsKey(name)) {
                // Keep the edge producing a FULL key. It identifies the
                // merged expression, never just its right physical column.
                if (next.kind==JoinKind.FULL || next.kind==JoinKind.RIGHT) owner=i;
            } else if (next.relation.fields.containsKey(name)) {
                if (owner!=null) throw new SqlProblem("COLUMN_SCOPE_AMBIGUOUS",at);
                owner=i;
            } else if (possibleCaseMatch(next,name)) {
                throw new SqlProblem("JOIN_USING_KEY_CASE_REQUIRED",at);
            }
        }
        if (owner==null) throw new SqlProblem("JOIN_USING_KEY_DOMAIN_REQUIRED",at);
        return owner;
    }

    private boolean participates(int index,String name) {
        if (!usingColumns.contains(name)) return false;
        for (int i=Math.max(index,1);i<bindings.size();i++) {
            Integer left=bindings.get(i).usingSources.get(name);
            if (left!=null && (i==index || left==index)) return true;
        }
        return false;
    }

    NullFallback mergedColumn(Column column,ExpressionReader reader) throws SqlProblem {
        if (column.getTable()!=null || usingColumns.isEmpty()) return null;
        String name=SchemaCatalog.identifier(column.getColumnName(),db);
        if (mergedAt(name)<0) return null;
        int edge=keyOwner(name,firstVisible,visible,reader.cursor.position());
        if (!bindings.get(edge).mergedKey(name)) return null;
        NullFallback value=coalescedKey(edge,name,reader,reader.cursor.position());
        Binding right=bindings.get(edge),left=bindings.get(right.usingSources.get(name));
        if (target==Dialect.SQLSERVER) {
            Span range=reader.cursor.expect(column.getColumnName()).span;
            reader.mergedJoinColumns.add(new JoinUsing.MergedColumn(range,bindings,edge,name,value.type()));
        } else {
            if (!left.mappedField(name).equals(right.mappedField(name))) throw reader.cursor.problem("JOIN_USING_KEY_MAPPING_REQUIRED");
            reader.objectName(column.getColumnName(),left.mappedField(name));
        }
        return value;
    }

    // A FULL key selects the first non-null physical value, in join
    // order. INNER/LEFT carry that key forward, RIGHT starts a new owner.
    static List<Integer> mergedOwners(List<Binding> bindings,int edge,String name,int at) throws SqlProblem {
        List<Integer> owners=new ArrayList<>();
        int current=edge;
        while (true) {
            Binding input=bindings.get(current);
            owners.add(current);
            if (!input.mergedKey(name)) break;
            Integer prior=input.usingSources.get(name);
            if (prior==null || prior<input.group.start || prior>=current)
                throw new SqlProblem("JOIN_USING_KEY_DOMAIN_REQUIRED",at);
            if (owners.size()>=NullFallback.MAX_COALESCE_INPUTS) throw new SqlProblem("JOIN_USING_SCOPE_REQUIRED",at);
            current=prior;
        }
        Collections.reverse(owners);
        return owners;
    }

    private NullFallback coalescedKey(int edge,String name,ExpressionReader reader,int at) throws SqlProblem {
        List<TypedValue> values=new ArrayList<>();
        SqlType type=null;
        for (int owner:mergedOwners(bindings,edge,name,at)) {
            SchemaCatalog.Relation relation=bindings.get(owner).relation;
            SchemaCatalog.Field field=relation==null?null:relation.fields.get(name);
            if (field==null || !field.plain || type!=null && !type.sameNumericDomain(field.type))
                throw new SqlProblem("JOIN_USING_COALESCED_TYPE_REQUIRED",at);
            Scalar value=boundColumn(owner,field,0);
            reader.requireNumericColumn(value,at);
            values.add(value);
            if (type==null) type=field.type;
        }
        return new NullFallback(values,type,db,at);
    }

    List<QueryContract.Column> wildcard(AllColumns star,ExpressionReader reader,boolean expand) throws SqlProblem {
        SqlCursor cursor=reader.cursor;
        if (star.getExceptColumns()!=null && !star.getExceptColumns().isEmpty() ||
                star.getReplaceExpressions()!=null && !star.getReplaceExpressions().isEmpty() || bindings.isEmpty())
            throw cursor.problem("WILDCARD_CONTRACT_REQUIRED");
        if (!usingColumns.isEmpty()) {
            if (!(star instanceof AllTableColumns)) {
                int at=cursor.position();
                // Named joins already have a hard 128-field input bound.
                List<QueryContract.Column> merged=namedWildcard(reader,expand);
                reader.reserveOutputs(merged.size(),at);
                return merged;
            }
            if (db.has(Dialect.Feature.USING_KEY_UNQUALIFIED) || target.has(Dialect.Feature.USING_KEY_UNQUALIFIED)) throw cursor.problem("JOIN_USING_WILDCARD_CONTRACT_REQUIRED");
        }
        int from=0,to=bindings.size();
        if (star instanceof AllTableColumns) {
            Table qualifier=((AllTableColumns)star).getTable();
            if (qualifier==null) throw cursor.problem("COLUMN_SCOPE_REQUIRED");
            Integer index=qualifiedBinding(SchemaCatalog.tableName(qualifier,db),cursor.position());
            if (index==null) throw cursor.problem("COLUMN_SCOPE_REQUIRED");
            readQualifier(qualifier,bindings.get(index),reader);
            from=index;
            to=index+1;
        }
        Token marker=cursor.expect("*");
        List<QueryContract.Column> fields=new ArrayList<>();
        boolean remapped=false;
        for (int i=from;i<to;i++) {
            SchemaCatalog.Relation relation=bindings.get(i).relation;
            if (relation==null || !relation.orderedFields || relation.fields.isEmpty())
                throw new SqlProblem("WILDCARD_COLUMN_ORDER_REQUIRED",marker.span.start);
            reader.reserveOutputs(relation.fields.size(),marker.span.start);
            for (SchemaCatalog.Field field:relation.fields.values()) {
                if ((fields.size()&255)==0) SqlSyntax.checkpoint(marker.span.start);
                if (!field.plain) throw new SqlProblem("WILDCARD_COLUMN_ORIGIN_REQUIRED",marker.span.start);
                Scalar value=boundColumn(i,field,0);
                reader.requireOutputColumn(value,marker.span.start);
                remapped|=!field.name.equals(value.field.name);
                fields.add(new QueryContract.Column(value,field.name,marker.span));
            }
        }
        if (expand || remapped) {
            if (fields.size()>1024)
                throw new SqlProblem("OBJECT_MAPPING_WILDCARD_LABEL_REQUIRED",marker.span.start);
            boolean prefixPresent=star instanceof AllTableColumns;
            reader.namedJoinWildcards.add(new QueryContract.Wildcard(marker.span,prefixPresent,false,fields,bindings));
        }
        return fields;
    }

    private List<QueryContract.Column> namedWildcard(ExpressionReader reader,boolean expand) throws SqlProblem {
        SqlCursor cursor=reader.cursor;
        if (db!=Dialect.POSTGRESQL && db!=Dialect.MYSQL) throw cursor.problem("JOIN_USING_WILDCARD_CONTRACT_REQUIRED");
        int remaining=128;
        for (Binding binding:bindings) {
            if (binding.relation==null || !binding.relation.orderedFields ||
                    binding.relation.fields.size()>remaining)
                throw cursor.problem("JOIN_USING_SCHEMA_COMPLETENESS_REQUIRED");
            remaining-=binding.relation.fields.size();
        }
        Token marker=cursor.expect("*");
        Span span=marker.span;
        List<QueryContract.Column> fields=new ArrayList<>();
        // USING moves keys to the front of its joined table only. Comma
        // siblings retain their own projection and may repeat the same names.
        for (int start=0;start<bindings.size();) {
            int end=start+1;
            while (end<bindings.size() && !bindings.get(end).startsGroup()) end++;
            if (db==Dialect.MYSQL && end-start>2)
                throw cursor.problem("JOIN_USING_WILDCARD_CONTRACT_REQUIRED");
            Set<String> emitted=new HashSet<>();
            for (int i=end-1;i>start;i--) {
                Binding edge=bindings.get(i);
                Collection<String> keys=edge.usingSources.keySet();
                if (db==Dialect.MYSQL) {
                    keys=new ArrayList<>(bindings.get(start).relation.fields.keySet());
                    keys.retainAll(edge.usingSources.keySet());
                }
                for (String key:keys) if (emitted.add(key)) {
                    int owner=edge.kind==JoinKind.RIGHT || edge.kind==JoinKind.FULL?i:edge.usingSources.get(key);
                    if (bindings.get(owner).mergedKey(key)) {
                        NullFallback value=coalescedKey(owner,key,reader,span.start);
                        fields.add(new QueryContract.Column(value,key,span));
                    } else appendNamedField(fields,owner,key,span,reader);
                }
            }
            for (int i=start;i<end;i++) for (String name:bindings.get(i).relation.fields.keySet())
                if (!participates(i,name)) appendNamedField(fields,i,name,span,reader);
            start=end;
        }
        if (expand && target.has(Dialect.Feature.USING_KEY_UNQUALIFIED))
            throw new SqlProblem("JOIN_USING_QUALIFIED_KEY_REQUIRED",span.start);
        if (expand || target==Dialect.SQLSERVER)
            reader.namedJoinWildcards.add(new QueryContract.Wildcard(span,false,true,fields,bindings));
        return fields;
    }

    private void appendNamedField(List<QueryContract.Column> fields,int relation,String name,Span span,
                                  ExpressionReader reader) throws SqlProblem {
        Binding binding=bindings.get(relation);
        SchemaCatalog.Field field=binding.relation.fields.get(name);
        if (field==null || !field.plain) throw new SqlProblem("WILDCARD_COLUMN_ORIGIN_REQUIRED",span.start);
        Scalar value=boundColumn(relation,field,0);
        reader.requireOutputColumn(value,span.start);
        fields.add(new QueryContract.Column(value,name,span));
    }
    boolean fixedTextColumn(Expression expression,int at) throws SqlProblem {
        Scalar field=argumentColumn(expression,at);
        return field!=null && field.knownText()!=null;
    }

    SqlType argumentType(Expression expression,int at) throws SqlProblem {
        if (expression instanceof CastExpression)
            return SqlType.declared(((CastExpression)expression).getColDataType(),db);
        Scalar field=argumentColumn(expression,at);
        return field==null?null:field.type;
    }

    Scalar argumentColumn(Expression expression,int at) throws SqlProblem {
        if (!(expression instanceof Column)) return null;
        try { return resolve((Column)expression,at,false); }
        catch (SqlProblem missingEvidence) {
            missingEvidence.requireRetryable();
            return null;
        }
    }

    private Scalar resolve(Column column,int at) throws SqlProblem {
        return resolve(column,at,true);
    }

    private Scalar resolve(Column column,int at,boolean recordRead) throws SqlProblem {
        List<String> qualifier=column.getTable()==null?null:SchemaCatalog.tableName(column.getTable(),db);
        String name=SchemaCatalog.identifier(column.getColumnName(),db);
        int depth=0;
        for (RelationScope scope=this;scope!=null;scope=scope.parent,depth++) {
            if (depth==0) SqlSyntax.checkpoint(at);
            if (recordRead && depth>0) scope.externalLookups++;
            if ((depth&31)==31) SqlSyntax.checkpoint(at);
            Scalar found=scope.localColumn(qualifier,name,at,depth);
            if (found!=null) return found;
        }
        if (db==Dialect.ORACLE && qualifier!=null) FunctionContracts.checkBareGenerator(qualifier,name,at);
        throw new SqlProblem(qualifier==null?"RELATION_CONTRACT_REQUIRED":"COLUMN_SCOPE_REQUIRED",at);
    }

    // An unqualified name on a schema-free input can bind locally only
    // when no enclosing scope could supply it if the local column were absent.
    private boolean outerCandidate(String name,int at) throws SqlProblem {
        int checked=0;
        for (RelationScope scope=parent;scope!=null;scope=scope.parent) {
            if (scope.mergedAt(name)>=0) return true;
            for (int i=scope.firstVisible;i<scope.visible;i++) {
                if ((++checked&63)==0) SqlSyntax.checkpoint(at);
                Binding owner=scope.bindings.get(i);
                if (owner.relation==null || owner.relation.fields.containsKey(name) ||
                        scope.possibleCaseMatch(owner,name) ||
                        scope.exposesAfterMapping(owner,name)) return true;
            }
        }
        return false;
    }

    private boolean possibleCaseMatch(Binding owner,String name) {
        return reviewCase(db) && reader.exposesIgnoringCase(owner,name,false);
    }

    // Only an absent name may fall through. A local owner shadows every
    // outer owner of that name, even when it lacks the requested column.
    private Scalar localColumn(List<String> qualifier,String name,int at,int scopeDepth) throws SqlProblem {
        Integer index=null;
        if (qualifier!=null) {
            index=qualifiedBinding(qualifier,at);
            if (index==null) return null;
            if (index<firstVisible || index>=visible) throw new SqlProblem("COLUMN_SCOPE_REQUIRED",at);
            if ((db.has(Dialect.Feature.USING_KEY_UNQUALIFIED) || target.has(Dialect.Feature.USING_KEY_UNQUALIFIED)) && participates(index,name))
                throw new SqlProblem("JOIN_USING_QUALIFIED_KEY_REQUIRED",at);
        } else if (mergedAt(name)>=0) {
            index=keyOwner(name,firstVisible,visible,at);
            if (bindings.get(index).mergedKey(name)) throw new SqlProblem("JOIN_USING_COALESCED_KEY_REQUIRED",at);
        } else {
            for (int i=firstVisible;i<visible;i++) {
                if (i!=firstVisible && (i&63)==0) SqlSyntax.checkpoint(at);
                Binding binding=bindings.get(i);
                SchemaCatalog.Relation relation=binding.relation;
                if (relation==null) {
                    if (!binding.symbolic) throw new SqlProblem("RELATION_CONTRACT_REQUIRED",at);
                    // A complete derived projection can rule out a name even
                    // when the sole physical table has no schema. Check both
                    // original and mapped names in all visible outer scopes.
                    if (index!=null || outerCandidate(name,at)) throw new SqlProblem("COLUMN_SCOPE_AMBIGUOUS",at);
                    index=i;
                    continue;
                }
                if (relation.fields.containsKey(name)) {
                    if (index!=null) throw new SqlProblem("COLUMN_SCOPE_AMBIGUOUS",at);
                    index=i;
                } else if (possibleCaseMatch(binding,name)) {
                    // Never let a possible local match resolve to an outer table.
                    throw new SqlProblem("COLUMN_SCOPE_AMBIGUOUS",at);
                }
            }
        }
        if (index==null) return null;
        Binding binding=bindings.get(index);
        if (binding.symbolic) {
            if (!binding.mappedField(name).equals(name))
                throw new SqlProblem("COLUMN_TYPE_OR_ORIGIN_REQUIRED",at,"MAPPED_COLUMN","SCOPE "+scopeDepth+" RELATION "+(index+1));
            return boundColumn(index,SchemaCatalog.Field.unresolved(name),scopeDepth);
        }
        if (binding.relation==null) throw new SqlProblem("RELATION_CONTRACT_REQUIRED",at);
        SchemaCatalog.Field field=binding.relation.fields.get(name);
        if (field==null || !field.plain)
            throw new SqlProblem("COLUMN_TYPE_OR_ORIGIN_REQUIRED",at,field==null?"MISSING":"COLUMN_EXPRESSION",
                    "SCOPE "+scopeDepth+" RELATION "+(index+1));
        return boundColumn(index,field,scopeDepth);
    }
    private Scalar boundColumn(int index,SchemaCatalog.Field field,int scopeDepth) {
        String name=bindings.get(index).mappedField(field.name);
        boolean required=field.notNull && !nullExtended(index);
        if (required!=field.notNull)
            field=field.nullExtended(name);
        else if (!name.equals(field.name)) field=field.renamed(name);
        return Scalar.column(index,field,scopeDepth);
    }
    private boolean nullExtended(int index) {
        if (inJoin && index==visible-1) return false;
        JoinGroup group=bindings.get(index).group;
        int nullingJoin=inJoin && bindings.get(visible-1).group==group?
                bindings.get(visible-1).previousRightOrFull:group.lastRightOrFull;
        JoinKind own=bindings.get(index).kind;
        return index<nullingJoin || own==JoinKind.LEFT || own==JoinKind.FULL;
    }

    Span consume(ExpressionReader reader) throws SqlProblem {
        SqlCursor cursor=reader.cursor;
        if (bindings.isEmpty()) {
            int end=cursor.previousEnd();
            cursor.syntax.observe(systemDual?SqlPlan.Feature.SYSTEM_DUAL:SqlPlan.Feature.SELECT_WITHOUT_FROM);
            if (!systemDual) return new Span(end,end);
            Token from=cursor.expect("FROM");
            cursor.expect("SYS"); cursor.expect("."); cursor.expect("DUAL");
            int start=from.span.start;
            if (start==end+1 && cursor.syntax.sql.charAt(end)==' ') start=end;
            return new Span(start,cursor.previousEnd());
        }
        cursor.expect("FROM");
        consumeSources(reader);
        return null;
    }

    void consumeSources(ExpressionReader reader) throws SqlProblem {
        SqlCursor cursor=reader.cursor;
        int groupStart=0;
        for (int i=0;i<bindings.size();i++) {
            Binding binding=bindings.get(i);
            Span natural=null;
            if (binding.relation==null && !binding.symbolic)
                throw cursor.problem("RELATION_CONTRACT_REQUIRED");
            if (binding.lateral) {
                consumeLateral(binding,i,reader);
                continue;
            }
            if (i>0 && legacy!=null) {
                legacy.comma=cursor.expect(",").span;
            } else if (i>0 && binding.startsGroup()) {
                cursor.expect(",");
                groupStart=i;
            }
            else if (i>0) {
                if (binding.join.isNatural()) natural=cursor.expect("NATURAL").span;
                if (binding.kind!=JoinKind.INNER || binding.join.isInner()) cursor.expect(binding.kind.name());
                if (binding.join.isOuter()) cursor.expect("OUTER");
                cursor.expect("JOIN");
            }
            consumeBinding(binding,reader);
            if (binding.on!=null) {
                Span keyword=cursor.expect(legacy==null?"ON":"WHERE").span;
                int on=keyword.start;
                if (legacy!=null) legacy.where=keyword;
                inJoin=true;
                firstVisible=groupStart;
                visible=i+1;
                try { binding.condition=reader.predicate(binding.on); }
                finally { inJoin=false; firstVisible=0; visible=bindings.size(); }
                if (legacy!=null) {
                    if (legacy.markers.isEmpty()) throw cursor.problem("LEGACY_JOIN_SCOPE_REQUIRED");
                    this.reader.contract.legacyJoins.add(legacy);
                }
                reader.finishEvaluations(QueryContract.Node.Site.JOIN,i,on);
                reader.joinPredicates.put(new Span(on,cursor.previousEnd()),binding.condition);
            } else if (natural!=null || !binding.usingSources.isEmpty()) consumeUsing(binding,i,reader,natural);
        }
    }

    private void consumeLateral(Binding binding,int index,ExpressionReader reader) throws SqlProblem {
        SqlCursor cursor=reader.cursor;
        int start=cursor.position();
        boolean apply=binding.join.isApply();
        if (apply) {
            cursor.expect(binding.kind==JoinKind.LEFT?"OUTER":"CROSS");
            cursor.expect("APPLY");
        } else if (binding.join.isSimple()) {
            cursor.expect(","); cursor.expect("LATERAL");
        } else {
            if (binding.kind!=JoinKind.INNER || binding.join.isInner()) cursor.expect(binding.kind.name());
            if (binding.join.isOuter()) cursor.expect("OUTER");
            cursor.expect("JOIN"); cursor.expect("LATERAL");
        }
        Span prefix=new Span(start,cursor.previousEnd());
        consumeBinding(binding,reader);
        int afterAlias=cursor.previousEnd();
        Span tautology=null,booleanWord=null;
        if (binding.on!=null) {
            start=cursor.expect("ON").span.start;
            if (cursor.at("TRUE") && (db==Dialect.POSTGRESQL || db==Dialect.MYSQL)) {
                booleanWord=cursor.take().span;
                tautology=new Span(start,booleanWord.end);
            } else {
                int at=cursor.index();
                inJoin=true;
                visible=index+1;
                try { binding.condition=reader.predicate(binding.on); }
                finally { inJoin=false; visible=bindings.size(); }
                reader.finishEvaluations(QueryContract.Node.Site.JOIN,index,start);
                Condition condition=binding.condition;
                if (cursor.index()==at+3 && condition.op==Condition.Op.EQ && condition.truth==Condition.Truth.TRUE &&
                        condition.left instanceof Scalar && ((Scalar)condition.left).constant() &&
                        condition.right instanceof Scalar && ((Scalar)condition.right).constant()) {
                    binding.condition=null;
                    tautology=new Span(start,cursor.previousEnd());
                }
            }
        }
        LateralJoin.Ordinary ordinary=null;
        if ((target==Dialect.MARIADB || target==Dialect.TIBERO) && (binding.on==null || tautology!=null))
            ordinary=ordinaryJoin(binding,index,reader);
        reader.lateralJoins.add(new LateralJoin(prefix,tautology,booleanWord,afterAlias,binding.kind,apply,ordinary));
    }

    private LateralJoin.Ordinary ordinaryJoin(Binding binding,int index,ExpressionReader reader) throws SqlProblem {
        QueryContract.Node query=binding.derived.query;
        Condition predicate=query.predicate;
        if (query.kind!=QueryContract.Kind.BLOCK || query.distinct || query.grouping!=null || query.limit!=null ||
                !query.declarations.isEmpty() || query.relations.size()!=1 || query.relations.get(0).sourceQuery>=0 ||
                !query.ordering.isEmpty() || query.predicateSpan==null || predicate==null) return null;
        // Retain the original left-associative AND shape and operand order. Publish
        // the rewritten contract only after every projected key has been resolved.
        Deque<Condition> terms=new ArrayDeque<>();
        while (predicate.op==Condition.Op.AND) {
            if (terms.size()>=31 || predicate.first==null || predicate.second==null) return null;
            terms.push(predicate.second);
            predicate=predicate.first;
        }
        terms.push(predicate);
        List<LateralJoin.Key> keys=new ArrayList<>();
        Condition joined=null;
        for (Condition term:terms) {
            if (term.op.comparisonSymbol()==null || !(term.left instanceof Scalar) || !(term.right instanceof Scalar)) return null;
            Scalar first=(Scalar)term.left,second=(Scalar)term.right;
            boolean localFirst=first.scopeDepth==0;
            Scalar local=localFirst?first:second,outer=localFirst?second:first;
            if (!plainColumn(local,0) || local.relation!=0 || !plainColumn(outer,1) ||
                    outer.relation<0 || outer.relation>=index) return null;
            QueryContract.Column projected=null;
            for (QueryContract.Column column:query.columns) {
                if (!(column.value instanceof Scalar) || !plainColumn((Scalar)column.value,0)) return null;
                if (column.value.sameValue(local)) projected=column;
            }
            if (projected==null || binding.relation==null) return null;
            SchemaCatalog.Field field=binding.relation.fields.get(projected.label);
            if (field==null) return null;
            Scalar a=Scalar.column(index,field,0),b=Scalar.column(outer.relation,outer.field,0);
            Condition pair=Condition.test(term.op,localFirst?a:b,localFirst?b:a);
            joined=joined==null?pair:Condition.logical(Condition.Op.AND,joined,pair);
            keys.add(new LateralJoin.Key(binding.mappedLocalName,projected.label,
                    bindings.get(outer.relation).mappedLocalName,outer.field.name,localFirst,term.op));
        }
        reader.replaceDerivedReferenceNames(query.predicateSpan);
        binding.condition=joined;
        binding.ordinaryJoin=true;
        LateralJoin.Ordinary ordinary=new LateralJoin.Ordinary(query.predicateSpan,keys,query.predicate);
        query.predicate=null;
        return ordinary;
    }

    private static boolean plainColumn(Scalar scalar,int depth) {
        return scalar.field!=null && scalar.scopeDepth==depth && scalar.type!=null && scalar.type.sameNumericDomain(scalar.field.type);
    }

    private void consumeUsing(Binding right,int index,ExpressionReader reader,Span natural) throws SqlProblem {
        SqlCursor cursor=reader.cursor;
        Iterator<Column> declared=natural==null?right.join.getUsingColumns().iterator():Collections.emptyIterator();
        int start=cursor.previousEnd();
        if (natural==null) {
            start=cursor.expect("USING").span.start;
            cursor.expect("(");
        }
        Condition keys=null;
        visible=index+1;
        inJoin=true;
        try {
            for (Map.Entry<String,Integer> source:right.usingSources.entrySet()) {
                String name=source.getKey();
                Binding left=bindings.get(source.getValue());
                if (keys!=null && natural==null) cursor.expect(",");
                int at=cursor.position();
                SchemaCatalog.Field a=left.relation.fields.get(name),b=right.relation.fields.get(name);
                if (b==null && possibleCaseMatch(right,name))
                    throw new SqlProblem("JOIN_USING_KEY_CASE_REQUIRED",at);
                if (a==null || b==null || !a.plain || !b.plain || !a.type.sameNumericDomain(b.type) ||
                        !a.type.knownNumericDomain(db)) throw new SqlProblem("JOIN_USING_KEY_DOMAIN_REQUIRED",at);
                if (natural==null) {
                    String spelled=declared.next().getColumnName();
                    if (target==Dialect.SQLSERVER) cursor.expect(spelled);
                    else {
                        String mapped=left.mappedField(name);
                        if (!mapped.equals(right.mappedField(name))) throw new SqlProblem("JOIN_USING_KEY_MAPPING_REQUIRED",at);
                        reader.objectName(spelled,mapped);
                    }
                }
                Scalar first=boundColumn(source.getValue(),a,0),second=boundColumn(index,b,0);
                reader.requireNumericColumn(first,at); reader.requireNumericColumn(second,at);
                TypedValue compared=left.mergedKey(name)?coalescedKey(source.getValue(),name,reader,at):first;
                Condition equals=Condition.test(Condition.Op.EQ,compared,second);
                keys=keys==null?equals:Condition.logical(Condition.Op.AND,keys,equals);
            }
        } finally { inJoin=false; visible=bindings.size(); }
        if (keys==null) {
            Scalar one=Scalar.literal(java.math.BigDecimal.ONE,null);
            keys=Condition.test(Condition.Op.EQ,one,one);
        }
        Span clause=new Span(start,natural==null?cursor.expect(")").span.end:start);
        right.condition=keys;
        reader.usingJoins.add(new JoinUsing(clause,natural,bindings,right));
    }

    static void consumeBinding(Binding binding,ExpressionReader reader) throws SqlProblem {
        SqlCursor cursor=reader.cursor;
        binding.sourceStart=cursor.position();
        Table table=binding.table;
        if (table==null) cursor.skipVerified(binding.derived.start,binding.derived.end);
        else reader.relationName(table,binding.identity);
        if (binding.alias!=null) {
            if (cursor.at("AS")) binding.aliasAs=cursor.take().span;
            reader.tableAlias(binding.alias.getName());
            if (!binding.columnAliases.isEmpty()) {
                cursor.expect("(");
                for (int i=0;i<binding.columnAliases.size();i++) {
                    if (i!=0) cursor.expect(",");
                    int end=reader.name(binding.columnAliases.get(i).name).span.end;
                    if (i+1==binding.columnAliases.size()) binding.aliasTail=new Span(end,end);
                }
                cursor.expect(")");
            }
        }
    }

}
