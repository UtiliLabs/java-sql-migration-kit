package io.utililabs.jsm.sql;

import io.utililabs.jsm.source.Span;
import io.utililabs.jsm.source.TextEdit;
import java.util.*;
import java.math.BigDecimal;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.Function;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.statement.insert.ConflictActionType;
import net.sf.jsqlparser.statement.insert.Insert;
import net.sf.jsqlparser.statement.insert.InsertConflictAction;
import net.sf.jsqlparser.statement.insert.InsertConflictTarget;
import net.sf.jsqlparser.statement.update.UpdateSet;

/** A batch can touch each target row at most once through its sole unique key. */
final class Upsert {
    static boolean hasDuplicateUpdate(Insert insert) {
        return insert.getDuplicateUpdateSets()!=null && !insert.getDuplicateUpdateSets().isEmpty();
    }

    static final class Head {
        final List<String> key;
        final Set<String> inserted;
        final List<UpdateSet> assignments;
        final Span span;

        Head(List<String> key,List<UpdateSet> assignments,Span span,List<String> columns) {
            inserted=new HashSet<>(columns);
            this.key=key; this.assignments=assignments; this.span=span;
        }
    }

    /** A field of the proposed row after assignment to the insert column, never the existing target row. */
    static final class Incoming implements TypedValue {
        final SchemaCatalog.Field field;
        final Span qualifier,separator,closing;

        private Incoming(SchemaCatalog.Field field,Span qualifier,Span separator,Span closing) {
            this.field=field; this.qualifier=qualifier; this.separator=separator; this.closing=closing;
        }
        @Override public SqlType type() { return field.type; }
        @Override public Nullability nullability() { return field.nullability; }
        @Override public MetadataInput.CivilRange civilRange() { return field.civilRange; }
        @Override public boolean printableKey() { return field.printableKey; }
        @Override public boolean excludesEmptyText() { return field.excludesEmptyText; }
        @Override public boolean sameValue(TypedValue other) {
            if (!(other instanceof Incoming)) return false;
            SchemaCatalog.Field target=((Incoming)other).field;
            return field.name.equals(target.name) && field.sameDomain(target);
        }
    }

    static Incoming incoming(Expression expr,Head head,SchemaCatalog.Relation table,ExpressionReader reader,ObjectMappings mappings) throws SqlProblem {
        SqlCursor cursor=reader.cursor;
        boolean pg=cursor.syntax.dialect==Dialect.POSTGRESQL;
        Column column;
        if (pg && expr instanceof Column && cursor.at("EXCLUDED")) {
            column=(Column)expr;
            if (column.getTable()==null || !Token.sameWord("excluded",column.getTable().getName()) ||
                    "excluded".equals(table.name.get(table.name.size()-1)))
                throw cursor.problem("DML_UPSERT_BRANCH_REQUIRED");
        } else if (!pg && expr instanceof Function && cursor.at("VALUES")) {
            Function call=(Function)expr;
            List<String> parts=FunctionContracts.requireName(call,cursor.position());
            if (parts.size()!=1 || !Token.sameWord("VALUES",parts.get(0)) || call.getParameters()==null ||
                    call.getParameters().size()!=1 || !(FunctionContracts.argument(call,0,cursor.position()) instanceof Column))
                throw cursor.problem("DML_UPSERT_BRANCH_REQUIRED");
            column=(Column)FunctionContracts.argument(call,0,cursor.position());
            if (column.getTable()!=null && column.getTable().getName()!=null)
                throw cursor.problem("DML_UPSERT_BRANCH_REQUIRED");
        } else return null;
        Span prefix=cursor.take().span;
        Span separator=cursor.expect(pg?".":"(").span;
        if (!pg && prefix.end!=separator.start) throw cursor.problem("FUNCTION_NAME_SESSION_REQUIRED");
        String name=SchemaCatalog.identifier(column.getColumnName(),cursor.syntax.dialect);
        SchemaCatalog.Field field=table.fields.get(name);
        if (field==null || !head.inserted.contains(name) || !field.plain)
            throw cursor.problem("DML_UPSERT_INPUT_COLUMN_REQUIRED");
        String mapped=mappings.column(table.name,name);
        reader.objectName(column.getColumnName(),mapped);
        if (!name.equals(mapped)) field=field.renamed(mapped);
        int end=cursor.previousEnd();
        Span closing=pg?new Span(end,end):cursor.expect(")").span;
        return new Incoming(field,prefix,separator,closing);
    }

    final Head head;
    private final Map<String,TypedValue> assignments;
    Set<String> updatedColumns() { return Collections.unmodifiableSet(assignments.keySet()); }

    private final int[] offsets;

    Upsert(Head head,Map<String,TypedValue> assignments,int[] offsets) {
        this.offsets=offsets.clone();
        this.head=head; this.assignments=Collections.unmodifiableMap(new LinkedHashMap<>(assignments));
    }

    // Conflict assignments read the proposed row, not the existing row.
    // Bind by mapped input identity while checking the original constraint.
    void checkReferences(SchemaCatalog.WriteContract effects,SchemaCatalog.Relation table,List<String> inputs,
                         List<List<TypedValue>> rows,int at) throws SqlProblem {
        List<String> columns=new ArrayList<>(assignments.keySet());
        List<TypedValue> values=new ArrayList<>(assignments.values());
        if (!effects.assignsChildKey(assignments.keySet())) {
            effects.checkReferences(Mutation.Kind.UPDATE,table,columns,Collections.singletonList(values),at);
            return;
        }
        Map<Integer,Integer> incoming=new LinkedHashMap<>();
        if (rows.isEmpty()) throw new SqlProblem("DML_UPSERT_BRANCH_REQUIRED",at);
        Map<String,Integer> slots=new HashMap<>();
        for (int i=0;i<inputs.size();i++) {
            if (slots.put(inputs.get(i),i)!=null) throw new SqlProblem("DML_COLUMN_CONFLICT",at);
        }
        for (int i=0;i<values.size();i++) {
            if (!(values.get(i) instanceof Incoming)) continue;
            Integer slot=slots.get(((Incoming)values.get(i)).field.name);
            if (slot==null) throw new SqlProblem("DML_UPSERT_INPUT_COLUMN_REQUIRED",at);
            incoming.put(i,slot);
        }
        for (List<TypedValue> row:rows) {
            SqlSyntax.checkpoint(at);
            for (Map.Entry<Integer,Integer> input:incoming.entrySet())
                values.set(input.getKey(),SqlSyntax.astAt(row,input.getValue(),TypedValue.class,at));
            effects.checkReferences(Mutation.Kind.UPDATE,table,columns,Collections.singletonList(values),at);
            if (incoming.isEmpty()) break;
        }
    }

    Upsert mapped(SchemaCatalog.Relation table,ObjectMappings mappings) {
        if (!mappings.changes(table.name,table.fields.keySet())) return this;
        Head normalized=new Head(mappings.columns(table.name,head.key),head.assignments,head.span,
                mappings.columns(table.name,head.inserted));
        Map<String,TypedValue> written=new LinkedHashMap<>();
        assignments.forEach((name,value)->written.put(mappings.column(table.name,name),value));
        return new Upsert(normalized,written,offsets);
    }

    static Head head(Insert insert,SqlCursor cursor,List<String> columns,List<List<TypedValue>> rows,
                     SchemaCatalog.WriteContract evidence) throws SqlProblem {
        if (evidence==null) throw cursor.problem("DML_UPSERT_KEY_REQUIRED");
        List<String> key=evidence.upsertKey;
        if (key.isEmpty()) throw cursor.problem("DML_UPSERT_KEY_REQUIRED");
        requireDistinctKeys(columns,key,rows,cursor.position(),"DML_UPSERT_SINGLE_ROW_REQUIRED");
        Dialect db=cursor.syntax.dialect;
        int start=cursor.expect("ON").span.start;
        List<UpdateSet> sets;
        if (db==Dialect.POSTGRESQL && !hasDuplicateUpdate(insert)) {
            cursor.syntax.observe(SqlPlan.Feature.ON_CONFLICT);
            SqlPlan.Feature.ON_CONFLICT.require(cursor.syntax.profile,start);
            InsertConflictTarget target=insert.getConflictTarget();
            InsertConflictAction action=insert.getConflictAction();
            if (target==null || target.getIndexExpression()!=null || target.getWhereExpression()!=null ||
                    target.getConstraintName()!=null || target.getIndexColumnNames()==null ||
                    action==null ||
                    action.getConflictActionType()!=ConflictActionType.DO_UPDATE || action.getWhereExpression()!=null)
                throw cursor.problem("DML_UPSERT_BRANCH_REQUIRED");
            cursor.expect("CONFLICT"); cursor.expect("(");
            Set<String> columnsInClause=new HashSet<>();
            List<String> indexes=SqlSyntax.astSnapshot(target.getIndexColumnNames(),String.class,cursor.position());
            if (indexes.size()!=key.size()) throw cursor.problem("DML_UPSERT_BRANCH_REQUIRED");
            for (String raw:indexes) {
                if (!columnsInClause.isEmpty()) cursor.expect(",");
                int at=cursor.expect(raw).span.start;
                String actual=SchemaCatalog.identifier(raw,db);
                if (!key.contains(actual) || !columnsInClause.add(actual))
                    throw new SqlProblem("DML_UPSERT_KEY_REQUIRED",at);
            }
            cursor.expect(")"); cursor.expect("DO"); cursor.expect("UPDATE"); cursor.expect("SET");
            sets=action.getUpdateSets();
        } else if (DialectGrammar.Production.DUPLICATE_UPDATE.accepts(cursor.syntax.profile) && hasDuplicateUpdate(insert) && insert.getConflictAction()==null &&
                insert.getConflictTarget()==null) {
            cursor.expect("DUPLICATE"); cursor.expect("KEY"); cursor.expect("UPDATE");
            sets=insert.getDuplicateUpdateSets();
        } else throw cursor.problem("DML_UPSERT_TARGET_FORM_REQUIRED");
        return new Head(key,sets,new Span(start,cursor.previousEnd()),columns);
    }

    static void requireDistinctKeys(List<String> columns,List<String> key,List<? extends List<? extends TypedValue>> rows,
                                    int at,String conflict) throws SqlProblem {
        if (columns==null || rows==null || key==null || rows.isEmpty() || key.isEmpty())
            throw new SqlProblem(conflict,at);
        Set<String> requested=new HashSet<>();
        for (String part:key) if (part==null || part.isEmpty() || !requested.add(part))
            throw new SqlProblem("DML_UPSERT_KEY_REQUIRED",at);
        int[] indices=new int[key.size()];
        Map<String,Integer> positions=new HashMap<>();
        for (int i=0;i<columns.size();i++) {
            if ((i&255)==0) SqlSyntax.checkpoint(at);
            if (columns.get(i)==null || positions.put(columns.get(i),i)!=null) throw new SqlProblem("DML_COLUMN_CONFLICT",at);
        }
        for (int i=0;i<indices.length;i++) {
            Integer position=positions.get(key.get(i));
            if (position==null) throw new SqlProblem("DML_UPSERT_INPUT_KEY_REQUIRED",at);
            indices[i]=position;
        }
        List<NumericRange[]> domains=new ArrayList<>(rows.size());
        boolean points=true;
        for (List<? extends TypedValue> row:rows) {
            if ((domains.size()&255)==0) SqlSyntax.checkpoint(at);
            if (row==null || row.size()!=columns.size()) throw new SqlProblem("DML_UPSERT_INPUT_KEY_REQUIRED",at);
            NumericRange[] tuple=new NumericRange[indices.length];
            for (int k=0;k<indices.length;k++) {
                if ((k&1023)==1023) SqlSyntax.checkpoint(at);
                int index=indices[k];
                TypedValue value=row.get(index);
                NumericRange range=value==null?null:NumericRange.projected(value);
                if (range==null || range.scale<0 || value.nullability()!=TypedValue.Nullability.NOT_NULL ||
                        range.min.compareTo(range.max)>0)
                    throw new SqlProblem("DML_UPSERT_INPUT_KEY_REQUIRED",at);
                tuple[k]=range;
                points&=range.exact()!=null;
            }
            domains.add(tuple);
        }
        if (domains.size()<2) return;
        if (points) {
            Map<List<BigDecimal>,Integer> seen=new HashMap<>();
            for (NumericRange[] row:domains) {
                if ((seen.size()&255)==0) SqlSyntax.checkpoint(at);
                List<BigDecimal> exact=new ArrayList<>(row.length);
                for (NumericRange part:row) exact.add(part.min.stripTrailingZeros());
                int ordinal=seen.size()+1;
                Integer prior=seen.putIfAbsent(exact,ordinal);
                if (prior!=null) throw duplicate(conflict,at,prior,ordinal);
            }
        } else requireSeparated(domains,at,conflict);
    }

    private static SqlProblem duplicate(String code,int at,int first,int second) {
        return new SqlProblem(code,at,"CONFLICT","ROW["+Math.min(first,second)+"] → ROW["+Math.max(first,second)+"]");
    }

    // Interleaved IN lists can share an interval without sharing any point.
    // Partition by connected components, never by a Cartesian product of keys.
    private static boolean splitDiscrete(List<NumericRange[]> rows,int part,List<List<NumericRange[]>> remaining,
                                         int at) throws SqlProblem {
        long entries=0;
        int intervals=0;
        int checked=0;
        for (NumericRange[] row:rows) {
            if ((checked++&255)==0) SqlSyntax.checkpoint(at);
            NumericRange cell=row[part];
            if (cell.choices.isEmpty() && cell.exact()==null) intervals++;
            entries+=Math.max(1,cell.choices.size());
            if (entries>65536) return false;
        }
        if (intervals==rows.size()) return false;
        int[] parent=new int[rows.size()];
        Map<BigDecimal,Integer> first=intervals==0?new HashMap<>():new TreeMap<>();
        List<Integer> ranges=new ArrayList<>(intervals);
        for (int i=0;i<rows.size();i++) {
            if ((i&255)==0) SqlSyntax.checkpoint(at);
            parent[i]=i;
            NumericRange cell=rows.get(i)[part];
            if (cell.choices.isEmpty() && cell.exact()==null) ranges.add(i);
            else if (cell.choices.isEmpty()) connect(first,parent,i,cell.min);
            else for (TypedValue point:cell.choices) {
                if (point==null || point.knownNumber()==null) throw new SqlProblem("DML_UPSERT_INPUT_KEY_REQUIRED",at);
                connect(first,parent,i,point.knownNumber());
            }
        }
        // Merge each interval component with just the points it covers.
        // A row with sparse alternatives may link otherwise disjoint components.
        if (!ranges.isEmpty()) {
            ranges.sort(Comparator.comparing(index->rows.get(index)[part].min));
            Iterator<Map.Entry<BigDecimal,Integer>> points=first.entrySet().iterator();
            Map.Entry<BigDecimal,Integer> point=points.hasNext()?points.next():null;
            int owner=-1,visited=0;
            BigDecimal high=null;
            for (int index:ranges) {
                if ((visited++&255)==0) SqlSyntax.checkpoint(at);
                NumericRange cell=rows.get(index)[part];
                if (high==null || cell.min.compareTo(high)>0) {
                    owner=index;
                    high=cell.max;
                } else {
                    union(parent,index,owner);
                    high=high.max(cell.max);
                }
                while (point!=null && point.getKey().compareTo(high)<=0) {
                    if ((visited++&255)==0) SqlSyntax.checkpoint(at);
                    if (point.getKey().compareTo(cell.min)>=0) union(parent,index,point.getValue());
                    point=points.hasNext()?points.next():null;
                }
            }
        }
        Map<Integer,List<NumericRange[]>> clusters=new LinkedHashMap<>();
        for (int i=0;i<rows.size();i++) {
            int owner=root(parent,i);
            if (owner!=i)
                clusters.computeIfAbsent(owner,k->new ArrayList<>(Collections.singletonList(rows.get(k)))).add(rows.get(i));
        }
        remaining.addAll(clusters.values());
        return true;
    }

    private static void connect(Map<BigDecimal,Integer> first,int[] parent,int row,BigDecimal point) {
        Integer previous=first.putIfAbsent(point.stripTrailingZeros(),row);
        if (previous!=null) union(parent,row,previous);
    }

    private static void union(int[] parent,int row,int previous) {
        int a=root(parent,row),b=root(parent,previous);
        parent[Math.max(a,b)]=Math.min(a,b);
    }

    private static int root(int[] parent,int index) {
        while (parent[index]!=index) {
            parent[index]=parent[parent[index]];
            index=parent[index];
        }
        return index;
    }

    /** Split overlapping intervals by the next key component, without enumerating parameter values. */
    private static void requireSeparated(List<NumericRange[]> domains,int at,String conflict) throws SqlProblem {
        // Sort references only. Preserve original row positions for diagnostics.
        List<List<NumericRange[]>> groups=Collections.singletonList(new ArrayList<>(domains));
        int width=domains.get(0).length;
        for (int i=0;i<width && !groups.isEmpty();i++) {
            final int part=i;
            List<List<NumericRange[]>> remaining=new ArrayList<>();
            for (List<NumericRange[]> group:groups) {
                SqlSyntax.checkpoint(at);
                if (group.size()>=32 && splitDiscrete(group,part,remaining,at)) continue;
                group.sort(Comparator.comparing(row->row[part].min));
                int start=0;
                BigDecimal high=group.get(0)[part].max;
                for (int j=1;j<group.size();j++) {
                    if ((j&255)==0) SqlSyntax.checkpoint(at);
                    NumericRange cell=group.get(j)[part];
                    if (cell.min.compareTo(high)>0) {
                        if (j-start>1) remaining.add(new ArrayList<>(group.subList(start,j)));
                        start=j;
                        high=cell.max;
                    } else high=high.max(cell.max);
                }
                if (group.size()-start>1)
                    remaining.add(start==0?group:new ArrayList<>(group.subList(start,group.size())));
            }
            groups=remaining;
        }
        // Connected interval clusters can contain disjoint pairs. Only compare
        // the residual clusters, using the exact alternatives of every component.
        long budget=1_000_000;
        int compared=0;
        for (List<NumericRange[]> group:groups) {
            // A transitive overlap chain need not imply all pairs overlap.
            // Expire closed ranges before spending the exact-intersection budget.
            group.sort(Comparator.comparing(row->row[0].min));
            PriorityQueue<NumericRange[]> ends=new PriorityQueue<>(Comparator.comparing(row->row[0].max));
            Set<NumericRange[]> active=new LinkedHashSet<>();
            for (NumericRange[] row:group) {
                SqlSyntax.checkpoint(at);
                while (!ends.isEmpty() && ends.peek()[0].max.compareTo(row[0].min)<0)
                    active.remove(ends.remove());
                for (NumericRange[] prior:active) {
                    boolean separated=false;
                    for (int k=width-1;k>=0;k--) {
                        if ((++compared&1023)==0) SqlSyntax.checkpoint(at);
                        NumericRange a=row[k],b=prior[k];
                        budget-=1+a.choices.size()+b.choices.size();
                        if (budget<0) throw new SqlProblem("DML_UPSERT_KEY_PROOF_LIMIT",at);
                        if (a.min.compareTo(b.max)>0 || b.min.compareTo(a.max)>0 || a.intersection(b)==null) {
                            separated=true;
                            break;
                        }
                    }
                    if (!separated) throw duplicate(conflict,at,domains.indexOf(prior)+1,domains.indexOf(row)+1);
                }
                active.add(row);
                ends.add(row);
            }
        }
    }

    TextEdit edit(SqlSyntax source,DialectProfile profile,SchemaCatalog.WriteContract evidence) throws SqlProblem {
        Dialect target=profile.dialect;
        if (target==Dialect.POSTGRESQL) SqlPlan.Feature.ON_CONFLICT.require(profile,head.span.start);
        if (!target.has(Dialect.Feature.DUPLICATE_KEY_UPDATE) && target!=Dialect.POSTGRESQL)
            throw new SqlProblem("DML_UPSERT_TARGET_FORM_REQUIRED",head.span.start);
        if (evidence==null || !head.key.equals(evidence.upsertKey))
            throw new SqlProblem("DML_UPSERT_TARGET_KEY_REQUIRED",head.span.start);
        if (source.dialect.has(Dialect.Feature.DUPLICATE_KEY_UPDATE)==target.has(Dialect.Feature.DUPLICATE_KEY_UPDATE)) return null;
        String old=head.span.in(source.sql);
        String desired;
        if (target.has(Dialect.Feature.DUPLICATE_KEY_UPDATE)) desired=Token.styleKeywords(old,"ON DUPLICATE KEY UPDATE");
        else {
            List<String> key=new ArrayList<>();
            for (String name:head.key) key.add(SchemaCatalog.physicalSpelling(name,target));
            desired=Token.styleKeywords(old,"ON CONFLICT")+" ("+String.join(", ",key)+") "+Token.styleKeywords(old,"DO UPDATE SET");
        }
        return new TextEdit(head.span,old,desired,Rule.DML_UPSERT.id);
    }

    List<Incoming> incomingValues() {
        List<Incoming> values=new ArrayList<>();
        for (TypedValue value:assignments.values()) if (value instanceof Incoming) values.add((Incoming)value);
        return values;
    }

    void lowerInputs(SqlSyntax source,DialectProfile target,List<TextEdit> edits) throws SqlProblem {
        boolean pg=target.dialect==Dialect.POSTGRESQL;
        if (pg==(source.dialect==Dialect.POSTGRESQL)) return;
        for (Incoming value:incomingValues()) {
            if (target.dialect==Dialect.MYSQL && !target.baselineFamily())
                throw new SqlProblem("DML_UPSERT_INPUT_VERSION_REQUIRED",value.qualifier.start);
            String prefix=value.qualifier.in(source.sql);
            if (!pg && value.qualifier.end!=value.separator.start)
                throw new SqlProblem("DML_UPSERT_TRIVIA_REQUIRED",value.qualifier.end);
            edits.add(new TextEdit(value.qualifier,prefix,Token.styleKeywords(prefix,pg?"EXCLUDED":"VALUES"),Rule.DML_UPSERT.id));
            edits.add(new TextEdit(value.separator,value.separator.in(source.sql),pg?".":"(",Rule.DML_UPSERT.id));
            edits.add(new TextEdit(value.closing,value.closing.in(source.sql),pg?"":")",Rule.DML_UPSERT.id));
        }
    }

    void verify(Upsert target) throws SqlProblem {
        String code="DML_UPSERT_CONTRACT_CHANGED";
        if (target==null) throw new SqlProblem(code,head.span.start,"MISSING","CONFLICT");
        if (!head.key.equals(target.head.key))
            throw new SqlProblem(code,head.span.start,"CONFLICT_KEY","CONFLICT KEY");
        if (assignments.size()!=target.assignments.size())
            throw Mutation.cardinality(code,target.assignments.size()<offsets.length?offsets[target.assignments.size()]:head.span.start,
                    "CONFLICT COLUMN",assignments.size(),target.assignments.size());
        java.util.Iterator<Map.Entry<String,TypedValue>> actual=target.assignments.entrySet().iterator();
        int column=0;
        for (Map.Entry<String,TypedValue> item:assignments.entrySet()) {
            int at=column<offsets.length?offsets[column]:head.span.start;
            column++;
            Map.Entry<String,TypedValue> candidate=actual.next();
            if (!item.getKey().equals(candidate.getKey()))
                throw new SqlProblem(code,at,"ORIGIN","CONFLICT COLUMN "+column+" ORIGIN");
            TypedValue.Difference reason=TypedValue.difference(item.getValue(),candidate.getValue());
            if (reason!=TypedValue.Difference.NONE)
                throw QueryContract.mismatch(code,at,"CONFLICT COLUMN",column,reason,
                        item.getValue(),candidate.getValue());
        }
    }
}
