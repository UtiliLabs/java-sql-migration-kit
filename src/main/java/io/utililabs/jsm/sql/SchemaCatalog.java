package io.utililabs.jsm.sql;

import io.utililabs.jsm.api.Limits;

import java.util.*;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.create.sequence.CreateSequence;
import net.sf.jsqlparser.statement.create.index.CreateIndex;
import net.sf.jsqlparser.statement.create.view.CreateView;
import net.sf.jsqlparser.statement.alter.Alter;
import net.sf.jsqlparser.statement.comment.Comment;
import net.sf.jsqlparser.statement.create.table.*;

/** Offline schema evidence for physical tables. An ambiguous or partial schema is rejected as evidence. */
public final class SchemaCatalog {
    static final class WriteContract {
        static final class Identity {
            final String column;
            final long next,increment;
            final String request,label,jdbcType;
            final boolean orderedValues;

            Identity(String column,long next,long increment,String request,String label,String jdbcType,boolean orderedValues) {
                this.orderedValues=orderedValues;
                this.column=column;
                this.next=next;
                this.increment=increment;
                this.request=request;
                this.label=label;
                this.jdbcType=jdbcType;
            }

            void requireAllocation(Relation table,int count,int at) throws SqlProblem {
                if (count<1 || count>1 && !orderedValues)
                    throw new SqlProblem("DML_IDENTITY_ALLOCATION_REQUIRED",at);
                requireRange(table,count,at);
            }

            void requireRange(Relation table,long count,int at) throws SqlProblem {
                Field field=table.fields.get(column);
                if (count<1 || field==null || field.type==null || field.type.integer==null)
                    throw new SqlProblem("DML_IDENTITY_ALLOCATION_REQUIRED",at);
                java.math.BigInteger first=java.math.BigInteger.valueOf(next);
                java.math.BigInteger last=first.add(java.math.BigInteger.valueOf(increment)
                        .multiply(java.math.BigInteger.valueOf(count-1L)));
                if (!field.type.integer.contains(first) || !field.type.integer.contains(last))
                    throw new SqlProblem("DML_IDENTITY_RANGE_REQUIRED",at);
            }

            // Maximum whole executions of this statement, not individual
            // rows. A signed BIGINT sequence may span more than Long.MAX_VALUE.
            long executionLimit(Relation table,int width) {
                Field field=table.fields.get(column);
                if (width<=0 || increment==0 || field==null || field.type==null || field.type.integer==null) return 0;
                NumericRange range=field.type.integer.range();
                java.math.BigInteger first=java.math.BigInteger.valueOf(next);
                if (!field.type.integer.contains(first)) return 0;
                java.math.BigInteger boundary=(increment>0?range.max:range.min).toBigIntegerExact();
                return boundary.subtract(first).divide(java.math.BigInteger.valueOf(increment))
                        .add(java.math.BigInteger.ONE).divide(java.math.BigInteger.valueOf(width))
                        .min(java.math.BigInteger.valueOf(Long.MAX_VALUE)).longValue();
            }

            boolean matches(Identity other) {
                return other!=null && column.equals(other.column) && next==other.next && increment==other.increment;
            }

            boolean sameDriverResult(Identity other) {
                return matches(other) && !request.isEmpty() && request.equals(other.request) &&
                        label.equals(other.label) && jdbcType.equals(other.jdbcType);
            }
        }
        final Identity identity;
        final String id;
        final boolean successfulRowsOnly,unconfirmedKeys;
        private final boolean unknownChild,unknownParent;
        final List<String> upsertKey;
        final String updatedRows;
        private final Set<String> childColumns,parentColumns;
        private final List<ChildKey> childKeys;

        static final class ChildKey {
            final Set<String> columns;
            final boolean simple;
            ChildKey(Collection<String> columns,boolean simple) {
                this.columns=Collections.unmodifiableSet(new LinkedHashSet<>(columns));
                this.simple=simple;
            }
        }

        WriteContract(String id,boolean successfulRowsOnly,List<String> upsertKey,String updatedRows) {
            this(id,successfulRowsOnly,upsertKey,updatedRows,Collections.emptyList(),Collections.emptySet(),null,false,false,false);
        }

        WriteContract(String id,boolean successfulRowsOnly,List<String> upsertKey,String updatedRows,
                      List<ChildKey> groups,Set<String> parentColumns,Identity identity,boolean unconfirmedKeys,
                      boolean unknownChild,boolean unknownParent) {
            this.unknownChild=unknownChild;
            this.unknownParent=unknownParent;
            this.unconfirmedKeys=unconfirmedKeys;
            this.identity=identity;
            Set<String> all=new LinkedHashSet<>();
            for (ChildKey group:groups) all.addAll(group.columns);
            this.childKeys=Collections.unmodifiableList(new ArrayList<>(groups));
            this.childColumns=Collections.unmodifiableSet(all);
            this.parentColumns=Collections.unmodifiableSet(new LinkedHashSet<>(parentColumns));
            this.id=id; this.successfulRowsOnly=successfulRowsOnly;
            this.upsertKey=Collections.unmodifiableList(new ArrayList<>(upsertKey));
            this.updatedRows=updatedRows;
        }

        WriteContract mapped(List<String> table,ObjectMappings mappings) throws SqlProblem {
            if (identity!=null && !identity.column.equals(mappings.column(table,identity.column)))
                throw new SqlProblem("OBJECT_MAPPING_WRITE_REQUIRED",0);
            List<String> key=mappings.columns(table,upsertKey);
            List<ChildKey> children=new ArrayList<>(childKeys.size());
            for (ChildKey group:childKeys) {
                List<String> mapped=mappings.columns(table,group.columns);
                children.add(group.columns.equals(new LinkedHashSet<>(mapped))?group:new ChildKey(mapped,group.simple));
            }
            Set<String> parents=new LinkedHashSet<>(mappings.columns(table,parentColumns));
            if (key.equals(upsertKey) && children.equals(childKeys) && parents.equals(parentColumns)) return this;
            return new WriteContract(id,successfulRowsOnly,key,updatedRows,children,parents,identity,unconfirmedKeys,
                    unknownChild,unknownParent);
        }

        WriteContract withUnconfirmedKeys() {
            return unconfirmedKeys?this:new WriteContract(id,successfulRowsOnly,upsertKey,updatedRows,
                    childKeys,parentColumns,identity,true,unknownChild,unknownParent);
        }

        boolean assignsChildKey(Collection<String> columns) {
            return !childColumns.isEmpty() && !Collections.disjoint(childColumns,columns);
        }

        // A PLAIN_ROWS declaration cannot override observed constraints on an affected key.
        void checkReferences(Mutation.Kind kind,Relation table,List<String> columns,List<List<TypedValue>> rows,
                             int offset) throws SqlProblem {
            if (kind!=Mutation.Kind.DELETE && unconfirmedKeys)
                throw new SqlProblem("SCHEMA_WRITE_KEY_CONTRACT_REQUIRED",offset);
            if (unknownChild && kind!=Mutation.Kind.DELETE ||
                    unknownParent && kind!=Mutation.Kind.INSERT)
                throw new SqlProblem("SCHEMA_REFERENCE_OWNER_REQUIRED",offset);
            if (kind==Mutation.Kind.DELETE && !parentColumns.isEmpty() ||
                    kind==Mutation.Kind.UPDATE && !Collections.disjoint(parentColumns,columns))
                throw new SqlProblem("DML_FOREIGN_KEY_EFFECTS_REQUIRED",offset);
            if (childColumns.isEmpty() || kind==Mutation.Kind.DELETE ||
                    kind==Mutation.Kind.UPDATE && !assignsChildKey(columns)) return;
            Map<String,Integer> slots=new HashMap<>();
            for (int i=0;i<columns.size();i++) slots.put(columns.get(i),i);
            if (rows.isEmpty()) throw new SqlProblem("DML_FOREIGN_KEY_EFFECTS_REQUIRED",offset);
            for (ChildKey key:childKeys) {
                if (kind==Mutation.Kind.UPDATE && Collections.disjoint(key.columns,slots.keySet())) continue;
                // A witness must belong to this constraint and this assignment row.
                int required=key.simple?1:key.columns.size();
                int omittedNulls=0;
                List<Integer> assigned=new ArrayList<>();
                for (String child:key.columns) {
                    Integer slot=slots.get(child);
                    if (slot!=null) assigned.add(slot);
                    else if (kind==Mutation.Kind.INSERT && (identity==null || !identity.column.equals(child)) &&
                            Mutation.defaultValue(table.fields.get(child),offset).nullability()==TypedValue.Nullability.NULL_ONLY)
                        omittedNulls++;
                }
                for (List<TypedValue> row:rows) {
                    int nulls=omittedNulls;
                    for (int slot:assigned) {
                        if (row==null || slot>=row.size() || row.get(slot)==null)
                            throw new SqlProblem("DML_FOREIGN_KEY_EFFECTS_REQUIRED",offset);
                        if (row.get(slot).nullability()==TypedValue.Nullability.NULL_ONLY) nulls++;
                    }
                    if (nulls<required) throw new SqlProblem("DML_FOREIGN_KEY_EFFECTS_REQUIRED",offset);
                }
            }
        }
    }

    static final class Field {
        final String name;
        final SqlType type;
        final boolean notNull;
        final TypedValue.Nullability nullability;
        final boolean plain;
        final boolean finite;
        final NumericRange range;
        final TypedValue defaultValue;
        final boolean excludesEmptyText,printableKey;
        final TextBounds lengths;
        final String exactText;
        final boolean binaryOrder;
        final Set<BinaryValue.Key> byteValues;
        final TemporalValue.TimeBounds times;
        final MetadataInput.CivilRange civilRange;
        Field(String name,SqlType type,boolean notNull,boolean plain) {
            this(name,type,notNull,plain,false);
        }
        Field(String name,SqlType type,boolean notNull,boolean plain,boolean finite) {
            this(name,type,notNull,plain,finite,null);
        }
        Field(String name,SqlType type,boolean notNull,boolean plain,boolean finite,NumericRange range) {
            this(name,type,notNull,plain,finite,range,null);
        }
        private Field(String name,SqlType type,boolean notNull,boolean plain,boolean finite,NumericRange range,TypedValue defaultValue) {
            this(name,type,notNull?TypedValue.Nullability.NOT_NULL:TypedValue.Nullability.NULLABLE,plain,finite,range,defaultValue);
        }
        private Field(String name,SqlType type,TypedValue.Nullability nullable,boolean plain,boolean finite,NumericRange range,TypedValue defaultValue) {
            this(name,type,nullable,plain,finite,range,defaultValue,false,null,false,null,null,
                    Collections.emptySet(),false,null);
        }
        private Field(String name,SqlType type,TypedValue.Nullability nullable,boolean plain,boolean finite,NumericRange range,
                      TypedValue defaultValue,boolean excludesEmptyText,MetadataInput.CivilRange civilRange,boolean printableKey,
                      TextBounds lengths,String exactText,Set<BinaryValue.Key> byteValues,boolean binaryOrder,
                      TemporalValue.TimeBounds times) {
            this.times=times;
            this.binaryOrder=binaryOrder;
            this.byteValues=byteValues;
            this.exactText=nullable==TypedValue.Nullability.NOT_NULL?exactText:null;
            this.lengths=lengths;
            this.printableKey=printableKey;
            this.civilRange=civilRange;
            this.excludesEmptyText=excludesEmptyText;
            this.name=name; this.type=type; this.nullability=nullable;
            this.notNull=nullable==TypedValue.Nullability.NOT_NULL; this.plain=plain;
            this.finite=finite;
            this.range=range;
            this.defaultValue=defaultValue;
        }
        static Field projected(String name,QueryContract.Column column) {
            return new Field(name,column.value.type(),column.nullability,true,column.finite,column.range,null,
                    column.excludesEmptyText(),column.civilRange(),column.printableKey(),column.textBounds(),column.knownText(),column.binaryDomain(),column.binaryOrder,column.times);
        }
        static Field unresolved(String name) {
            return new Field(name,SqlType.UNRESOLVED_COLUMN,TypedValue.Nullability.UNKNOWN,true,false,null,null);
        }
        Field civil(MetadataInput.CivilRange bounds) {
            return new Field(name,type,nullability,plain,finite,range,defaultValue,excludesEmptyText,bounds,
                    printableKey,lengths,exactText,byteValues,binaryOrder,times);
        }
        Field binaryKey() {
            if (!printableKey || !type.verifiedVarchar()) throw new IllegalArgumentException("CHARACTER_KEY_TYPE_REQUIRED");
            return new Field(name,type,nullability,plain,finite,range,defaultValue,excludesEmptyText,civilRange,
                    true,lengths,exactText,byteValues,true,times);
        }
        Field printableText() { return withTextConstraint(true); }
        Field nonemptyText() { return withTextConstraint(false); }
        private Field withTextConstraint(boolean printable) {
            if (exactText!=null && (exactText.isEmpty() || printable && !TypedValue.printableKey(exactText)))
                throw new IllegalArgumentException("SCHEMA_TEXT_DOMAIN_CONFLICT");
            if (excludesEmptyText && (!printable || printableKey)) return this;
            return new Field(name,type,nullability,plain,finite,range,defaultValue,true,civilRange,
                    printableKey || printable,lengths,exactText,byteValues,binaryOrder,times);
        }
        boolean writableDomain(Dialect dialect) {
            return plain && type!=null && (type.binaryCapacity() || type.knownNumericDomain(dialect) || type.verifiedVarchar() &&
                    (excludesEmptyText || !dialect.has(Dialect.Feature.EMPTY_IS_NULL)) ||
                    type.temporal() && civilRange!=null || type.storesClockTime(dialect) && times!=null);
        }
        boolean acceptsAssignment(Dialect dialect) {
            return writableDomain(dialect) || plain && type!=null && (type.storesClockTime(dialect) ||
                    type.family==SqlType.Family.LOGICAL && type==SqlType.logicalResult(dialect) ||
                    type.binaryFloat() && SqlType.binaryFloatProfile(dialect));
        }
        // Printable keys contain only single-byte ASCII. Equal VARCHAR
        // capacities then describe exactly the same permitted values.
        boolean sameKeyWidth(Field other) {
            return printableKey && other!=null && other.printableKey && type!=null && other.type!=null &&
                    type.verifiedVarchar() && other.type.verifiedVarchar() &&
                    type.length.equals(other.type.length) && type.nativeName.equals(other.type.nativeName);
        }
        boolean sameDomain(Field other) {
            return other!=null && type!=null && nullability==other.nullability &&
                    (type==SqlType.UNRESOLVED_COLUMN?type==other.type:type.sameDomain(other.type) || sameKeyWidth(other)) &&
                    printableKey==other.printableKey && excludesEmptyText==other.excludesEmptyText && Objects.equals(range,other.range) &&
                    Objects.equals(times,other.times) && Objects.equals(civilRange,other.civilRange) && Objects.equals(lengths,other.lengths) && Objects.equals(exactText,other.exactText) && binaryOrder==other.binaryOrder && byteValues.equals(other.byteValues);
        }
        Field clockRange(TemporalValue.TimeBounds bounds) {
            return new Field(name,type,nullability,plain,finite,range,defaultValue,excludesEmptyText,civilRange,
                    printableKey,lengths,exactText,byteValues,binaryOrder,bounds);
        }
        Field withDefault(TypedValue value) { return new Field(name,type,nullability,plain,finite,range,value,excludesEmptyText,civilRange,printableKey,lengths,exactText,byteValues,binaryOrder,times); }
        Field confirmedFinite() { return new Field(name,type,nullability,plain,true,range,defaultValue,excludesEmptyText,civilRange,printableKey,lengths,exactText,byteValues,binaryOrder,times); }
        Field renamed(String renamed) { return new Field(renamed,type,nullability,plain,finite,range,defaultValue,excludesEmptyText,civilRange,printableKey,lengths,exactText,byteValues,binaryOrder,times); }
        Field restricted(boolean required,NumericRange narrowed) {
            TypedValue.Nullability state=required?TypedValue.Nullability.NOT_NULL:nullability;
            if (state==nullability && narrowed==range) return this;
            return new Field(name,type,state,plain,finite,narrowed,defaultValue,excludesEmptyText,civilRange,
                    printableKey,lengths,exactText,byteValues,binaryOrder,times);
        }
        Field nullExtended(String renamed) {
            return new Field(renamed,type,TypedValue.Nullability.NULLABLE,plain,finite,range,null,excludesEmptyText,civilRange,printableKey,lengths,exactText,byteValues,binaryOrder,times);
        }
    }
    static final class Relation {
        final List<String> name;
        final Map<String,Field> fields;
        final boolean orderedFields;
        final boolean ordinaryDdl;
        private final List<String> declaredPrimary;
        private final Set<List<String>> declaredUnique;
        final Set<String> primaryKey;
        final List<Set<String>> candidateKeys;
        final List<Set<String>> nullableKeys;
        final Map<String,IndexDefinition.Evidence> availableIndexes;
        // Relational uniqueness includes a single NULL bucket. It is not a
        // declared UNIQUE constraint and must never authorize a physical write.
        static Relation derived(String name,Map<String,Field> fields,Collection<Set<String>> projected) {
            return derived(Collections.singletonList(name),fields,projected);
        }
        static Relation derived(List<String> name,Map<String,Field> fields,Collection<Set<String>> projected) {
            return new Relation(name,fields,true,Collections.emptySet(),
                    Collections.emptyMap(),projected,false,Collections.emptyList(),Collections.emptyList(),true);
        }

        Relation(List<String> name,Map<String,Field> fields) {
            this(name,fields,true);
        }
        Relation(List<String> name,Map<String,Field> fields,boolean orderedFields) {
            this(name,fields,orderedFields,Collections.emptySet());
        }
        Relation(List<String> name,Map<String,Field> fields,boolean orderedFields,Set<String> primaryKey) {
            this(name,fields,orderedFields,primaryKey,Collections.emptyMap());
        }
        Relation(List<String> name,Map<String,Field> fields,boolean orderedFields,Set<String> primaryKey,
                 Map<String,IndexDefinition.Evidence> availableIndexes) {
            this(name,fields,orderedFields,primaryKey,availableIndexes,Collections.emptyList());
        }
        Relation(List<String> name,Map<String,Field> fields,boolean orderedFields,Set<String> primaryKey,
                 Map<String,IndexDefinition.Evidence> availableIndexes,Collection<Set<String>> unique) {
            this(name,fields,orderedFields,primaryKey,availableIndexes,unique,false);
        }
        Relation(List<String> name,Map<String,Field> fields,boolean orderedFields,Set<String> primaryKey,
                 Map<String,IndexDefinition.Evidence> availableIndexes,Collection<Set<String>> unique,boolean ordinaryDdl) {
            this(name,fields,orderedFields,primaryKey,availableIndexes,unique,ordinaryDdl,primaryKey,unique,false);
        }
        private Relation(List<String> name,Map<String,Field> fields,boolean orderedFields,Set<String> primaryKey,
                         Map<String,IndexDefinition.Evidence> availableIndexes,Collection<Set<String>> unique,boolean ordinaryDdl,
                         Collection<String> declaredKey,Collection<? extends Collection<String>> constraints,boolean derived) {
            declaredPrimary=new ArrayList<>(declaredKey);
            declaredUnique=new HashSet<>();
            for (Collection<String> key:constraints) declaredUnique.add(new ArrayList<>(key));
            this.name=Collections.unmodifiableList(new ArrayList<>(name));
            this.fields=Collections.unmodifiableMap(new LinkedHashMap<>(fields));
            this.orderedFields=orderedFields;
            this.ordinaryDdl=ordinaryDdl;
            this.primaryKey=Collections.unmodifiableSet(new LinkedHashSet<>(primaryKey));
            Set<Set<String>> keys=new LinkedHashSet<>();
            if (!primaryKey.isEmpty()) keys.add(this.primaryKey);
            Set<Set<String>> conditional=new LinkedHashSet<>();
            for (Set<String> key:unique) {
                if (key.isEmpty() || !fields.keySet().containsAll(key)) continue;
                boolean nullable=!derived && key.stream().anyMatch(k->!fields.get(k).notNull);
                (nullable?conditional:keys).add(Collections.unmodifiableSet(new LinkedHashSet<>(key)));
            }
            nullableKeys=Collections.unmodifiableList(new ArrayList<>(conditional));
            candidateKeys=Collections.unmodifiableList(new ArrayList<>(keys));
            this.availableIndexes=Collections.unmodifiableMap(new LinkedHashMap<>(availableIndexes));
        }

        Relation remapped(ObjectMappings mappings,Map<String,Field> mappedFields,Set<String> key,List<Set<String>> unique) {
            List<String> primary=new ArrayList<>(declaredPrimary.size());
            for (String column:declaredPrimary) primary.add(mappings.column(name,column));
            List<List<String>> constraints=new ArrayList<>();
            for (List<String> columns:declaredUnique) {
                List<String> mapped=new ArrayList<>(columns.size());
                for (String column:columns) mapped.add(mappings.column(name,column));
                constraints.add(mapped);
            }
            return new Relation(mappings.table(name),mappedFields,orderedFields,key,Collections.emptyMap(),unique,
                    ordinaryDdl,primary,constraints,false);
        }

        boolean declaresKey(List<String> columns) {
            return !columns.isEmpty() && (declaredPrimary.equals(columns) || declaredUnique.contains(columns));
        }

        // A nullable unique key may reject writes even when it cannot prove a total row order.
        boolean sameWriteKeys(Relation other) {
            if (other==null || !primaryKey.equals(other.primaryKey)) return false;
            if (declaredUnique.equals(other.declaredUnique)) return true;
            return uniqueColumnSets().equals(other.uniqueColumnSets());
        }

        private Set<Set<String>> uniqueColumnSets() {
            Set<Set<String>> result=new HashSet<>();
            for (List<String> key:declaredUnique) result.add(new HashSet<>(key));
            return result;
        }

        boolean sameDeclaredShape(Relation other) {
            if (other==null || !ordinaryDdl || !other.ordinaryDdl || !orderedFields || !other.orderedFields ||
                    !name.equals(other.name) || !declaredPrimary.equals(other.declaredPrimary) ||
                    !declaredUnique.equals(other.declaredUnique) ||
                    fields.size()!=other.fields.size()) return false;
            Iterator<Field> target=other.fields.values().iterator();
            for (Field field:fields.values()) {
                Field compared=target.next();
                if (!field.name.equals(compared.name) || field.type==SqlType.UNRESOLVED_COLUMN ||
                        !field.sameDomain(compared) || field.plain!=compared.plain || field.finite!=compared.finite ||
                        !TypedValue.sameOptional(field.defaultValue,compared.defaultValue)) return false;
            }
            return true;
        }
    }

    enum Gap { PRIMARY_KEY, UNIQUE_INDEX, IMPORTED_KEYS, EXPORTED_KEYS, FUNCTION, PROCEDURE }

    private final transient Set<Gap> gaps;

    // Collection gaps are snapshot-wide. Report them only after local proof
    // fails, without attributing a driver failure to a particular table.
    private String missingKeys() {
        return gaps.contains(Gap.PRIMARY_KEY)?
                (gaps.contains(Gap.UNIQUE_INDEX)?"PRIMARY_KEY+UNIQUE_INDEX":"PRIMARY_KEY"):
                gaps.contains(Gap.UNIQUE_INDEX)?"UNIQUE_INDEX":"";
    }

    SqlProblem missingOrderProof(String code,int at,boolean physical) {
        String missing=missingKeys();
        if (physical && !missing.isEmpty()) return new SqlProblem("SCHEMA_ORDER_KEY_COLLECTION_INCOMPLETE",at,missing,code);
        return new SqlProblem(code,at);
    }

    void requireWriteEvidence(Mutation.Kind action,boolean conflictUpdate,int at) throws SqlProblem {
        // A confirmed ordering key can prove a read order, but cannot prove
        // absence of another uniqueness violation on a newly stored row.
        String missing=missingKeys();
        if (action!=Mutation.Kind.DELETE && !missing.isEmpty())
            throw new SqlProblem("SCHEMA_WRITE_KEY_COLLECTION_INCOMPLETE",at,missing,action.name());
        requireReferences(action,conflictUpdate,at);
    }

    void requireReferences(Mutation.Kind action,boolean conflictUpdate,int at) throws SqlProblem {
        // JDBC reports missing imported and exported keys independently.
        // A simple insert checks child keys, a delete checks parent effects.
        requireReferenceEvidence(action!=Mutation.Kind.DELETE,action!=Mutation.Kind.INSERT || conflictUpdate,at);
    }

    void requireReferenceEvidence(boolean imported,boolean exported,int at) throws SqlProblem {
        if (imported && gaps.contains(Gap.IMPORTED_KEYS) || exported && gaps.contains(Gap.EXPORTED_KEYS))
            throw new SqlProblem("SCHEMA_REFERENCE_COLLECTION_INCOMPLETE",at);
    }

    void requireProcedureEvidence(int at) throws SqlProblem {
        if (gaps.contains(Gap.PROCEDURE)) throw new SqlProblem("SCHEMA_PROCEDURE_COLLECTION_INCOMPLETE",at);
    }

    private void requireFunctionEvidence(int at) throws SqlProblem {
        if (gaps.contains(Gap.FUNCTION)) throw new SqlProblem("SCHEMA_FUNCTION_COLLECTION_INCOMPLETE",at);
    }

    private final transient Map<List<String>,Relation> relations;
    private final transient Map<List<String>,SequenceDefinition> sequences;
    private final transient Map<String,List<MetadataInput.Routine>> localRoutines;
    private final transient Set<List<String>> procedures;
    private final transient Map<List<String>,Map<Integer,MetadataInput.Routine>> callableNames;
    private final transient Map<String,MetadataInput.Routine> callableIds;
    MetadataInput.Routine procedure(List<String> name,int arity) {
        return callableNames.getOrDefault(name,Collections.emptyMap()).get(arity);
    }
    MetadataInput.Routine procedure(String id) { return callableIds.get(id); }
    private final transient Map<List<String>,WriteContract> writeContracts;
    static final class DropContract {
        final String id;
        final boolean ifExists;
        final String independentGroup;
        DropContract(String id,boolean ifExists,String independentGroup) {
            this.id=id; this.ifExists=ifExists; this.independentGroup=independentGroup;
        }
        @Override public boolean equals(Object other) {
            return other instanceof DropContract && ifExists==((DropContract)other).ifExists &&
                    id.equals(((DropContract)other).id) && independentGroup.equals(((DropContract)other).independentGroup);
        }
        @Override public int hashCode() { return Objects.hash(id,ifExists,independentGroup); }
    }
    private final transient Map<List<String>,DropContract> drops;
    DropContract dropContract(List<String> name) { return drops.get(name); }
    private final transient String databaseProduct;
    private final transient DialectProfile parsedProfile;
    // Preserve the physical spelling used by mappings, keys and result contracts.
    // The server setting affects database/table lookup, never a column or a bind.
    private final transient Map<List<String>,List<String>> tableNames;
    private final transient Map<List<String>,List<String>> scriptNames;
    private final transient boolean collisionOnly;

    static List<String> tableKey(List<String> path) {
        List<String> result=new ArrayList<>(path.size());
        for (String part:path) result.add(Token.keyword(part));
        return result;
    }

    private void indexTable(List<String> name) throws SqlProblem {
        if (tableNames!=null && tableNames.putIfAbsent(tableKey(name),name)!=null)
            throw new SqlProblem("SCHEMA_TABLE_CONFLICT",0);
    }

    private void checkColumnOwners(Relation table) throws SqlProblem {
        if (!collisionOnly) return;
        Set<String> names=new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        for (String name:table.fields.keySet()) {
            if ((names.size()&255)==0) SqlSyntax.checkpoint(0);
            if (!names.add(name)) throw new SqlProblem("SCHEMA_COLUMN_CONFLICT",0);
        }
    }

    private List<String> tableOwner(List<String> path) {
        if (tableNames==null || collisionOnly) return path;
        List<String> key=tableKey(path);
        List<String> local=scriptNames==null?null:scriptNames.get(key);
        return local!=null?local:tableNames.getOrDefault(key,path);
    }

    void requireProfile(DialectProfile profile) throws SqlProblem {
        if (profile==null) throw new SqlProblem("SQL_INPUT_REQUIRED",0);
        if (parsedProfile!=null && !parsedProfile.sameParsingContext(profile))
            throw new SqlProblem("SCHEMA_PARSING_PROFILE_MISMATCH",0);
        if (!java.time.Instant.MAX.equals(validUntil) && !java.time.Instant.now().isBefore(validUntil))
            throw new SqlProblem("SCHEMA_SNAPSHOT_EXPIRED",0);
    }
    private final transient Map<String,List<String>> resolvedTables;
    private final transient Map<List<String>,String> unresolvedRelations;
    private final transient Map<List<String>,List<String>> readTargets;
    private final transient Map<List<String>,List<MetadataInput.Routine>> qualifiedRoutines;
    private final transient Map<String,MetadataInput.Routine> approvedRoutines;
    SchemaCatalog(Map<List<String>,Relation> relations,List<MetadataInput.Routine> routines,Set<List<String>> procedures,
                  Map<List<String>,WriteContract> writeContracts) {
        this(relations,routines,procedures,writeContracts,Collections.emptyMap());
    }

    SchemaCatalog(Map<List<String>,Relation> relations,List<MetadataInput.Routine> routines,Set<List<String>> procedures,
                  Map<List<String>,WriteContract> writeContracts,Map<List<String>,SequenceDefinition> sequences) {
        this(relations,routines,procedures,writeContracts,sequences,"");
    }

    SchemaCatalog(Map<List<String>,Relation> relations,List<MetadataInput.Routine> routines,Set<List<String>> procedures,
                  Map<List<String>,WriteContract> writeContracts,Map<List<String>,SequenceDefinition> sequences,String databaseProduct) {
        this(relations,routines,procedures,writeContracts,sequences,databaseProduct,Collections.emptyMap(),java.time.Instant.MAX,
                Collections.emptyList(),Collections.emptyMap(),Collections.emptyMap(),Collections.emptyMap(),null,Collections.emptySet());
    }

    SchemaCatalog(Map<List<String>,Relation> relations,List<MetadataInput.Routine> routines,Set<List<String>> procedures,
                  Map<List<String>,WriteContract> writeContracts,Map<List<String>,SequenceDefinition> sequences,String databaseProduct,
                  Map<String,List<String>> resolvedTables,java.time.Instant validUntil,List<MetadataInput.Routine> calls,
                  Map<List<String>,DropContract> drops,Map<List<String>,String> unresolvedRelations,
                  Map<List<String>,List<String>> readTargets,DialectProfile parsedProfile,Set<Gap> gaps) {
        this.gaps=gaps.isEmpty()?Collections.emptySet():Collections.unmodifiableSet(EnumSet.copyOf(gaps));
        localTables=null;
        localRoutines=new HashMap<>();
        qualifiedRoutines=new HashMap<>();
        approvedRoutines=new HashMap<>();
        callableIds=new HashMap<>();
        callableNames=new HashMap<>();
        this.readTargets=Collections.unmodifiableMap(new LinkedHashMap<>(readTargets));
        this.parsedProfile=parsedProfile;
        scriptNames=null;
        tableNames=parsedProfile!=null && parsedProfile.foldTargetOwners()?new HashMap<>():null;
        collisionOnly=tableNames!=null && !parsedProfile.foldsTableNames();
        if (tableNames!=null) {
            try {
                for (Map.Entry<List<String>,Relation> entry:relations.entrySet()) {
                    indexTable(entry.getKey());
                    checkColumnOwners(entry.getValue());
                }
                for (List<String> name:unresolvedRelations.keySet()) indexTable(name);
            } catch (SqlProblem conflict) {
                throw new IllegalArgumentException(conflict.getMessage());
            }
        }
        // Like relations, this map belongs exclusively to the local loader.
        // Later statements must see earlier unresolved names during the same pass.
        this.unresolvedRelations=Collections.unmodifiableMap(unresolvedRelations);
        this.drops=Collections.unmodifiableMap(new LinkedHashMap<>(drops));
        for (MetadataInput.Routine signature:calls) {
            Map<Integer,MetadataInput.Routine> byArity=callableNames.computeIfAbsent(signature.name,k->new HashMap<>());
            int total=signature.arguments.size();
            for (int n=total-signature.trailingDefaults.size();n<=total;n++)
                if (byArity.putIfAbsent(n,signature)!=null) throw new IllegalArgumentException("PROCEDURE_CALL_CONTRACT_REQUIRED");
            callableIds.put(signature.approvedContract,signature);
        }
        this.validUntil=validUntil;
        this.resolvedTables=Collections.unmodifiableMap(new LinkedHashMap<>(resolvedTables));
        this.relations=Collections.unmodifiableMap(relations);
        this.sequences=Collections.unmodifiableMap(sequences);
        this.procedures=Collections.unmodifiableSet(procedures);
        this.writeContracts=Collections.unmodifiableMap(writeContracts);
        Set<String> requests=new HashSet<>();
        for (WriteContract contract:writeContracts.values()) {
            WriteContract.Identity identity=contract.identity;
            if (identity!=null) requests.add("COLUMN_NAME".equals(identity.request)?
                    "COLUMN_NAME:"+identity.column:identity.request);
        }
        driverKeyRequests=Collections.unmodifiableSet(requests);
        this.databaseProduct=databaseProduct;
        for (MetadataInput.Routine routine:routines) {
            String local=routine.name.get(routine.name.size()-1);
            localRoutines.computeIfAbsent(local,key->new ArrayList<>()).add(routine);
            qualifiedRoutines.computeIfAbsent(routine.name,key->new ArrayList<>()).add(routine);
            if (routine.approvedContract!=null) approvedRoutines.put(routine.approvedContract,routine);
        }
    }
    // Share the immutable snapshot, including its original validity deadline.
    // One script only owns the declarations it creates or extends.
    private final transient Map<List<String>,Relation> localTables;
    private SchemaCatalog(SchemaCatalog base,Map<List<String>,Relation> localTables,DialectProfile profile) {
        this.localTables=localTables;
        gaps=base.gaps;
        localRoutines=base.localRoutines;
        qualifiedRoutines=base.qualifiedRoutines;
        approvedRoutines=base.approvedRoutines;
        callableIds=base.callableIds;
        callableNames=base.callableNames;
        relations=base.relations;
        sequences=base.sequences;
        procedures=base.procedures;
        writeContracts=base.writeContracts;
        driverKeyRequests=base.driverKeyRequests;
        drops=base.drops;
        installedIndexes=base.installedIndexes;
        databaseProduct=base.databaseProduct;
        parsedProfile=base.parsedProfile;
        tableNames=base.tableNames==null && profile.foldTargetOwners()?Collections.emptyMap():base.tableNames;
        collisionOnly=tableNames!=null && !profile.foldsTableNames();
        scriptNames=tableNames==null?null:new HashMap<>();
        resolvedTables=base.resolvedTables;
        unresolvedRelations=base.unresolvedRelations;
        readTargets=base.readTargets;
        validUntil=base.validUntil;
    }

    private transient Set<List<String>> installedIndexes=Collections.emptySet();

    void checkInstalledNamespace(QueryContract contract,Dialect db) throws SqlProblem {
        if (installedIndexes.isEmpty() || db!=Dialect.POSTGRESQL || contract.definition==null) return;
        Definition definition=contract.definition;
        switch (definition.kind) {
            case TABLE: case VIEW: case SEQUENCE:
                List<String> owner=contract.declaredOwner==null?definition.name:contract.declaredOwner;
                if (installedIndexes.contains(owner)) throw new SqlProblem("DDL_INDEX_NAME_EVIDENCE_REQUIRED",0);
                break;
            default: break;
        }
    }

    private transient boolean expiredDeclarations;
    private transient Map<List<String>,SequenceDefinition> localSequences;
    private transient Set<List<String>> filteredUniqueTables;
    private Relation checkedRelation(List<String> name) throws SqlProblem {
        if (expiredDeclarations && localTables!=null && localTables.containsKey(name))
            throw new SqlProblem("DDL_SCRIPT_SCOPE_REQUIRED",0);
        return directRelation(name);
    }

    private Relation directRelation(List<String> name) {
        Relation local=localTables==null?null:localTables.get(name);
        return local==null?relations.get(name):local;
    }

    private SchemaCatalog(Map<List<String>,Relation> relations) {
        this(relations,Collections.emptyList(),Collections.emptySet(),Collections.emptyMap());
    }
    public final transient java.time.Instant validUntil;
    private static final SchemaCatalog ABSENT=new SchemaCatalog(Collections.emptyMap());
    public static SchemaCatalog empty() { return ABSENT; }
    boolean supplied() { return this!=ABSENT; }

    // Sequence-only DDL carries no relation inventory. Keep explicit snapshots
    // authoritative even when a collector returned no tables. Script overlays
    // become authoritative as soon as a local table or view is published.
    boolean hasRelationInventory() {
        if (!supplied()) return false;
        return !relations.isEmpty() || localTables!=null && !localTables.isEmpty() ||
                !databaseProduct.isEmpty() || !unresolvedRelations.isEmpty() ||
                !resolvedTables.isEmpty() || !readTargets.isEmpty();
    }
    /** Position of an offline DDL failure, without retaining the input or parser exception. */
    public static final class DeclarationProblem extends IllegalArgumentException {
        private static final long serialVersionUID=1L;
        public final int line,column;

        public final String subject,valueFlow;

        private DeclarationProblem(SqlProblem problem,String content) {
            super(problem.getMessage());
            subject=problem.subject;
            valueFlow=problem.flow;
            int[] position=io.utililabs.jsm.source.Span.location(content,problem.offset);
            line=position[0];
            column=position[1];
        }
    }

    public static SchemaCatalog read(String content,DialectProfile profile,boolean snapshot,
                                     java.util.function.BooleanSupplier cancelled) {
        return read(content,profile,snapshot,cancelled,Limits.builder().build());
    }

    public static SchemaCatalog read(String content,DialectProfile profile,boolean snapshot,
                                     java.util.function.BooleanSupplier cancelled,Limits limits) {
        return read(content,profile,snapshot,cancelled,limits,null);
    }

    /** Project analysis can retain independent declarations while reporting uncertain view dependencies. */
    public static SchemaCatalog read(String content,DialectProfile profile,boolean snapshot,
                                     java.util.function.BooleanSupplier cancelled,Limits limits,
                                     java.util.function.Consumer<SqlProblem> dependencyIssue) {
        return SqlSyntax.scoped(()->{
            try {
                SqlSyntax.checkpoint(0);
                SchemaCatalog parsed=snapshot?MetadataInput.load(content,profile,limits):ddl(content,profile,limits,dependencyIssue);
                SqlSyntax.checkpoint(0);
                return parsed;
            } catch (SqlProblem problem) {
                if (content==null || snapshot || "CANCELLED".equals(problem.getMessage()))
                    throw new IllegalArgumentException(problem.getMessage());
                throw new DeclarationProblem(problem,content);
            }
        },cancelled);
    }

    public static SchemaCatalog metadata(String json,DialectProfile profile) { return MetadataInput.load(json,profile,Limits.builder().build()); }
    void requireInput() {
        if (relations==null || validUntil==null) throw new IllegalArgumentException("SCHEMA_INPUT_REQUIRED");
    }
    public String databaseProduct() { requireInput(); return databaseProduct; }

    List<MetadataInput.Routine> approvedCandidates(List<String> spelling,Dialect dialect,int offset) throws SqlProblem {
        FunctionContracts.checkRuntimeContract(spelling,dialect,offset);
        if (approvedRoutines.isEmpty() ||
                spelling.size()!=2 && !(dialect.has(Dialect.Feature.PACKAGES) && spelling.size()==3)) return null;
        List<String> name=new ArrayList<>(spelling.size());
        for (String part:spelling) name.add(identifier(part,dialect));
        List<MetadataInput.Routine> matches=qualifiedRoutines.get(name);
        if (matches==null || matches.stream().noneMatch(r->r.approvedContract!=null)) return null;
        requireFunctionEvidence(offset);
        if (procedures.contains(name)) throw new SqlProblem("FUNCTION_OVERLOAD_EVIDENCE_REQUIRED",offset);
        return matches;
    }

    static MetadataInput.Routine resolveRoutine(List<MetadataInput.Routine> candidates,List<TypedValue> arguments,
                                         Dialect dialect,int at) throws SqlProblem {
        if (arguments==null || arguments.stream().anyMatch(Objects::isNull))
            throw new SqlProblem("AST_EXPRESSION_INCOMPLETE",at);
        if (candidates==null || candidates.isEmpty()) throw new SqlProblem("FUNCTION_OVERLOAD_EVIDENCE_REQUIRED",at);
        if (candidates.size()==1) {
            MetadataInput.Routine only=candidates.get(0);
            if (only==null) throw new SqlProblem("FUNCTION_OVERLOAD_EVIDENCE_REQUIRED",at);
            if (only.approvedContract==null) throw new SqlProblem("FUNCTION_TARGET_MAPPING_AND_EFFECTS_REQUIRED",at);
            return only;
        }
        MetadataInput.Routine selected=null;
        for (MetadataInput.Routine candidate:candidates) {
            if (candidate==null || (!candidate.fixedArity && candidate.trailingDefaults.isEmpty()) || candidate.overload.isEmpty() ||
                    !candidate.scalarResult() || !candidate.orderedParameters())
                throw new SqlProblem("FUNCTION_OVERLOAD_EVIDENCE_REQUIRED",at);
            if (!candidate.acceptsArity(arguments.size())) continue;
            boolean exact=true;
            for (int i=0;i<arguments.size();i++) {
                MetadataInput.Routine.Parameter parameter=candidate.arguments.get(i+1);
                if (parameter==null || parameter.mode!=java.sql.DatabaseMetaData.functionColumnIn ||
                        !parameter.supports(dialect))
                    throw new SqlProblem("FUNCTION_OVERLOAD_EVIDENCE_REQUIRED",at);
                SqlType actual=arguments.get(i).type();
                // Precision or length modifiers alone do not identify an overload.
                if (actual==null || actual.family!=parameter.type.family || actual.integer!=parameter.type.integer)
                    exact=false;
            }
            if (!exact) continue;
            if (selected!=null) throw new SqlProblem("FUNCTION_OVERLOAD_EVIDENCE_REQUIRED",at);
            selected=candidate;
        }
        if (selected==null) throw new SqlProblem("FUNCTION_OVERLOAD_EVIDENCE_REQUIRED",at);
        if (selected.approvedContract==null) throw new SqlProblem("FUNCTION_TARGET_MAPPING_AND_EFFECTS_REQUIRED",at);
        return selected;
    }

    MetadataInput.Routine targetRoutine(String contract,List<TypedValue> arguments,Dialect dialect,int offset) throws SqlProblem {
        requireFunctionEvidence(offset);
        MetadataInput.Routine routine=approvedRoutines.get(contract);
        if (routine==null) throw new SqlProblem("FUNCTION_TARGET_MAPPING_AND_EFFECTS_REQUIRED",offset);
        if (procedures.contains(routine.name) ||
                resolveRoutine(qualifiedRoutines.get(routine.name),arguments,dialect,offset)!=routine)
            throw new SqlProblem("FUNCTION_OVERLOAD_EVIDENCE_REQUIRED",offset);
        return routine;
    }

    void requireBuiltin(net.sf.jsqlparser.expression.Function function,Dialect dialect,List<SqlType> args,int at)
            throws SqlProblem {
        requireBuiltin(FunctionContracts.nameParts(function),dialect,args,at);
    }

    void requireBuiltin(List<String> parts,Dialect dialect,List<SqlType> args,int at) throws SqlProblem {
        String issue=routineIssue(parts,dialect,args);
        if (!issue.isEmpty()) throw new SqlProblem(issue,at,routineSubject(parts,dialect,args));
    }

    // Group only equivalent call sites. Delimiters within quoted identifiers
    // cannot merge distinct owner/package/function paths. Never publish names.
    static String routineSubject(List<String> parts,Dialect dialect,List<SqlType> args) throws SqlProblem {
        if (dialect==null || args==null || !FunctionContracts.validName(parts))
            throw new SqlProblem("AST_EXPRESSION_INCOMPLETE",0);
        StringBuilder key=new StringBuilder(dialect.id()).append('/').append(parts.size());
        for (String part:parts) {
            String name=identifier(part,dialect);
            key.append('/').append(name.length()).append(':').append(name);
        }
        key.append('/').append(args.size());
        for (SqlType type:args) {
            String domain=SqlType.evidence(type);
            key.append('/').append(domain.length()).append(':').append(domain);
        }
        return io.utililabs.jsm.source.ContentHash.hash(key.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    String routineIssue(net.sf.jsqlparser.expression.Function function,Dialect dialect,List<SqlType> args) throws SqlProblem {
        return routineIssue(FunctionContracts.nameParts(function),dialect,args);
    }

    String routineIssue(List<String> parts,Dialect dialect,List<SqlType> args) throws SqlProblem {
        if (args==null || dialect==null || !FunctionContracts.validName(parts)) throw new SqlProblem("AST_EXPRESSION_INCOMPLETE",0);
        List<String> name=new ArrayList<>();
        for (String part:parts) name.add(identifier(part,dialect));
        List<MetadataInput.Routine> group=name.size()==1?localRoutines.get(name.get(0)):qualifiedRoutines.get(name);
        if (group==null) return procedures.contains(name)?"ROUTINE_IS_PROCEDURE_REVIEW":"";
        if (args.stream().anyMatch(java.util.Objects::isNull) || procedures.contains(name)) return "FUNCTION_OVERLOAD_EVIDENCE_REQUIRED";
        MetadataInput.Routine signature=null;
        for (MetadataInput.Routine routine:group) {
            if (!routine.orderedParameters()) return group.size()==1?
                    "FUNCTION_PARAMETER_CONTRACT_REQUIRED":"FUNCTION_OVERLOAD_EVIDENCE_REQUIRED";
            if (!routine.acceptsArity(args.size()) || !possibleArguments(routine,args)) continue;
            if (signature!=null) return "FUNCTION_OVERLOAD_EVIDENCE_REQUIRED";
            signature=routine;
        }
        if (signature==null) return "FUNCTION_OVERLOAD_EVIDENCE_REQUIRED";
        if (signature.conflictingResult) return "FUNCTION_RESULT_SHAPE_CONFLICT";
        if (!signature.name.equals(name) || signature.overload.isEmpty() || !signature.scalarResult())
            return "FUNCTION_OWNERSHIP_OR_RETURN_CONTRACT_REQUIRED";
        for (int i=0;i<args.size();i++) {
            MetadataInput.Routine.Parameter parameter=signature.arguments.get(i+1);
            if (parameter==null || parameter.mode!=java.sql.DatabaseMetaData.functionColumnIn ||
                    !parameter.supports(dialect) || !MappedFunction.sameDomain(parameter.type,args.get(i)))
                return "FUNCTION_PARAMETER_CONTRACT_REQUIRED";
        }
        if (signature.returns==null || !signature.returns.supports(dialect) ||
                signature.returns.nullable==java.sql.DatabaseMetaData.functionNullableUnknown)
            return "FUNCTION_OWNERSHIP_OR_RETURN_CONTRACT_REQUIRED";
        return "FUNCTION_TARGET_MAPPING_AND_EFFECTS_REQUIRED";
    }

    private static boolean possibleArguments(MetadataInput.Routine routine,List<SqlType> arguments) {
        for (int i=0;i<arguments.size();i++) {
            SqlType actual=arguments.get(i);
            MetadataInput.Routine.Parameter expected=routine.arguments.get(i+1);
            if (expected==null || expected.type==null) continue;
            if (actual!=null && actual.family!=SqlType.Family.UNKNOWN &&
                    expected.type.family!=SqlType.Family.UNKNOWN && actual.family!=expected.type.family) return false;
            if (actual!=null && actual.integer!=null && expected.type.integer!=null &&
                    actual.integer!=expected.type.integer) return false;
        }
        return true;
    }

    // Read the parser's structural list directly. Its flattened name getter
    // discards prefix widths and can dereference an incomplete component.
    // Validate erased parser collections once, before either DDL consumer
    // traverses typed lists or derives uniqueness from a partial declaration.
    static void requireTableParts(CreateTable table,int at) throws SqlProblem {
        requireStrings(table.getCreateOptionsStrings(),at,"SCHEMA_TABLE_SHAPE_REQUIRED");
        requireStrings(table.getTableOptionsStrings(),at,"SCHEMA_TABLE_SHAPE_REQUIRED");
        List<?> columns=table.getColumnDefinitions(),indexes=table.getIndexes();
        if (columns!=null) SqlSyntax.visitParts(columns,table,at,raw->requireColumnParts(raw,at));
        if (indexes!=null) SqlSyntax.visitParts(indexes,table,at,raw->{
            if (!(raw instanceof Index)) throw new SqlProblem("SCHEMA_TABLE_SHAPE_REQUIRED",at);
            if (raw instanceof ForeignKeyIndex)
                requireStrings(((ForeignKeyIndex)raw).getReferencedColumnNames(),at,"DDL_FOREIGN_KEY_REQUIRED");
        });
    }

    static void requireColumnParts(Object raw,int at) throws SqlProblem {
        if (!(raw instanceof ColumnDefinition)) throw new SqlProblem("DDL_COLUMN_TYPE_REQUIRED",at);
        ColumnDefinition column=(ColumnDefinition)raw;
        requireStrings(column.getColumnSpecs(),at,"DDL_COLUMN_CONSTRAINT_REQUIRED");
        if (column.getColDataType()!=null)
            requireStrings(column.getColDataType().getArgumentsStringList(),at,"DDL_COLUMN_TYPE_REQUIRED");
    }

    private static void requireStrings(List<?> items,int at,String reason) throws SqlProblem {
        if (items==null) return;
        SqlSyntax.visitParts(items,null,at,item->{
            if (!(item instanceof String)) throw new SqlProblem(reason,at);
        });
    }

    static List<String> keyParts(Index index,int at) throws SqlProblem {
        if (index==null || index.getColumns()==null || index.getColumns().isEmpty())
            throw new SqlProblem("DDL_KEY_COLUMN_REQUIRED",at);
        List<String> names=new ArrayList<>();
        boolean plain=true;
        for (Object raw:SqlSyntax.astCells(index.getColumns(),at)) {
            if (!(raw instanceof Index.ColumnParams)) throw new SqlProblem("DDL_KEY_COLUMN_REQUIRED",at);
            Index.ColumnParams part=(Index.ColumnParams)raw;
            if (part.getColumnName()==null || part.getColumnName().isEmpty())
                throw new SqlProblem("DDL_KEY_COLUMN_REQUIRED",at);
            if (part.getParams()!=null && !part.getParams().isEmpty()) plain=false;
            names.add(part.getColumnName());
        }
        return plain?names:Collections.emptyList();
    }

    public static SchemaCatalog ddl(String ddl,DialectProfile profile) throws SqlProblem {
        return ddl(ddl,profile,Limits.builder().build());
    }

    private static SchemaCatalog ddl(String ddl,DialectProfile profile,Limits limits) throws SqlProblem {
        return ddl(ddl,profile,limits,null);
    }

    private static SchemaCatalog ddl(String ddl,DialectProfile profile,Limits limits,
                                     java.util.function.Consumer<SqlProblem> dependencyIssue) throws SqlProblem {
        Map<List<String>,Relation> tables=new LinkedHashMap<>();
        Map<List<String>,SequenceDefinition> generators=new LinkedHashMap<>();
        // Only this reader owns the backing maps. Each statement sees the
        // preceding declarations, and no partial catalog escapes on failure.
        Map<List<String>,String> conditional=new LinkedHashMap<>();
        SchemaCatalog declarations=new SchemaCatalog(tables,Collections.emptyList(),Collections.emptySet(),Collections.emptyMap(),generators,
                "",Collections.emptyMap(),java.time.Instant.MAX,Collections.emptyList(),Collections.emptyMap(),
                conditional,Collections.emptyMap(),profile,Collections.emptySet());
        Set<List<String>> indexes=new HashSet<>();
        long declarationCopies=0;
        for (ScriptLayout.Unit unit:ScriptLayout.split(ddl,profile)) {
            SqlSyntax.checkpoint(unit.span.start);
            if (unit.kind==ScriptLayout.Kind.TRIVIA || unit.kind==ScriptLayout.Kind.TERMINATOR) continue;
            if (unit.kind!=ScriptLayout.Kind.SQL) throw new SqlProblem("SCHEMA_CLIENT_CONTEXT_REQUIRED",unit.span.start);
            if (unit.nesting>limits.maxParseDepth)
                throw new SqlProblem("PARSE_DEPTH_LIMIT",unit.span.start+unit.nestingOffset);
            SqlSyntax syntax=null;
            try (SqlSyntax.Deadline budget=new SqlSyntax.Deadline(limits)) {
                syntax=new SqlSyntax(unit.span.in(ddl),profile,limits);
                int at=syntax.active.isEmpty()?0:syntax.active.get(0).span.start;
                if (syntax.ast instanceof CreateIndex) {
                    QueryReader reader=new QueryReader(syntax,profile.dialect,declarations);
                    Definition index=new DefinitionReader(reader).index(
                            (CreateIndex)syntax.ast,true);
                    reader.contract.definition=index;
                    reader.finish();
                    Relation table=declarations.lookup(index.name);
                    if (table==null) throw new SqlProblem("DDL_INDEX_ENVIRONMENT_REQUIRED",at);
                    List<String> key=index.index.identity(table.name,profile.dialect);
                    reserveIndex(indexes,key,profile.dialect,tables,conditional,generators,at);
                    IndexDefinition.Evidence evidence=index.index.installedEvidence();
                    if (!evidence.uniqueKey.isEmpty() && evidence.notNullFilter==null) {
                        declarationCopies=reserveCopy(table,declarationCopies,at);
                        tables.put(table.name,indexedRelation(table,index.index.name,evidence,profile.dialect!=Dialect.POSTGRESQL));
                    }
                    continue;
                }
                if (syntax.ast instanceof CreateView) {
                    Relation view=QueryReader.read(syntax,profile.dialect,declarations).declaredView;
                    if (view==null) throw new SqlProblem("DDL_VIEW_COLUMN_REQUIRED",0);
                    declarations.checkColumnOwners(view);
                    declarations.indexTable(view.name);
                    if (profile.dialect==Dialect.POSTGRESQL && indexes.contains(view.name))
                        throw new SqlProblem("DDL_INDEX_NAME_EVIDENCE_REQUIRED",at);
                    if (generators.containsKey(view.name) || conditional.containsKey(view.name) ||
                            tables.putIfAbsent(view.name,view)!=null)
                        throw new SqlProblem("SCHEMA_TABLE_CONFLICT",0);
                    SqlSyntax.checkpoint(0);
                    continue;
                }
                if (syntax.ast instanceof Alter || syntax.ast instanceof Comment) {
                    Definition definition=QueryReader.read(syntax,profile.dialect,declarations).definition;
                    declarationCopies=declarations.applyDeclaration(tables,definition,declarationCopies);
                    SqlSyntax.checkpoint(0);
                    continue;
                }
                if (syntax.ast instanceof CreateSequence) {
                    Definition definition=QueryReader.read(syntax,profile.dialect,empty()).definition;
                    if (profile.dialect==Dialect.POSTGRESQL && indexes.contains(definition.name))
                        throw new SqlProblem("DDL_INDEX_NAME_EVIDENCE_REQUIRED",at);
                    if (tables.containsKey(definition.name) || conditional.containsKey(definition.name) ||
                            generators.putIfAbsent(definition.name,definition.sequence)!=null)
                        throw new SqlProblem("SCHEMA_SEQUENCE_CONFLICT",at);
                    SqlSyntax.checkpoint(at);
                    continue;
                }
                if (!(syntax.ast instanceof CreateTable)) throw new SqlProblem("SCHEMA_DDL_NOT_RESOLVED",at);
                CreateTable create=(CreateTable)syntax.ast;
                if (create.getTable()==null || create.getColumnDefinitions()==null || create.getColumnDefinitions().isEmpty() ||
                        create.getSelect()!=null || create.getLikeTable()!=null)
                    throw new SqlProblem("SCHEMA_TABLE_SHAPE_REQUIRED",at);
                if (create.getCreateOptionsStrings()!=null && create.getCreateOptionsStrings().stream().anyMatch(SchemaCatalog::localTableOption))
                    throw new SqlProblem("TEMPORARY_RELATION_SCOPE_REQUIRED",at);
                List<String> name=tableName(create.getTable(),profile.dialect);
                IdentifierRules.requirePath(name,profile,at);
                if (profile.dialect==Dialect.POSTGRESQL && indexes.contains(name))
                    throw new SqlProblem("DDL_INDEX_NAME_EVIDENCE_REQUIRED",at);
                if (generators.containsKey(name)) throw new SqlProblem("SCHEMA_SEQUENCE_CONFLICT",at);
                // An existing object may have an entirely different shape.
                // No declaration inside the skipped branch proves a column or key.
                if (create.isIfNotExists()) {
                    if (!tables.containsKey(name) && !conditional.containsKey(name)) {
                        declarations.indexTable(name);
                        conditional.put(name,"SCHEMA_CONDITIONAL_TABLE_REQUIRED");
                    }
                    continue;
                }
                if (conditional.containsKey(name)) throw new SqlProblem("SCHEMA_TABLE_CONFLICT",at);
                Relation guarded=declarations.constrainedTable(create,syntax);
                if (guarded!=null) {
                    declarations.indexTable(name);
                    if (tables.put(name,guarded)!=null) throw new SqlProblem("SCHEMA_TABLE_CONFLICT",at);
                    SqlSyntax.checkpoint(at);
                    continue;
                }
                Map<String,Field> fields=new LinkedHashMap<>();
                Set<String> primary=new LinkedHashSet<>();
                List<Set<String>> unique=new ArrayList<>();
                for (ColumnDefinition column:create.getColumnDefinitions()) {
                    if ((fields.size()&255)==0) SqlSyntax.checkpoint(at);
                    if (column==null || column.getColDataType()==null || column.getColDataType().getDataType()==null)
                        throw new SqlProblem("DDL_COLUMN_TYPE_REQUIRED",at);
                    String key=identifier(column.getColumnName(),profile.dialect);
                    IdentifierRules.requireLength(key,profile.dialect,profile,IdentifierRules.Position.NAME,at);
                    ColDataType type=column.getColDataType();
                    List<String> specs=column.getColumnSpecs();
                    String spec=specs==null ? "" : Token.keyword(String.join(" ",specs));
                    boolean unsigned=spec.equals("UNSIGNED") || spec.startsWith("UNSIGNED ");
                    if (unsigned) spec=spec.substring("UNSIGNED".length()).trim();
                    boolean uniqueRequired=spec.equals("NOT NULL UNIQUE") || spec.equals("UNIQUE NOT NULL");
                    if (uniqueRequired || spec.equals("UNIQUE") || spec.equals("NULL UNIQUE"))
                        unique.add(Collections.singleton(key));
                    boolean inlinePrimary=spec.equals("PRIMARY KEY") || spec.equals("NOT NULL PRIMARY KEY") ||
                            spec.equals("PRIMARY KEY NOT NULL");
                    boolean notNull=spec.equals("NOT NULL") || inlinePrimary || uniqueRequired;
                    if (inlinePrimary) primary.add(key);
                    boolean plain=spec.isEmpty() || spec.equals("NULL") || spec.equals("UNIQUE") || spec.equals("NULL UNIQUE") || notNull;
                    SqlType declared=SqlType.declaredColumn(type,profile.dialect);
                    if (unsigned) {
                        IntegerType storage=type==null?null:IntegerType.column(profile.dialect,type.getDataType()+" UNSIGNED");
                        if (storage==null || declared.integer==null) throw new SqlProblem("DDL_COLUMN_TYPE_REQUIRED",at);
                        declared=SqlType.signed(storage);
                    }
                    boolean finite=declared.knownNumericDomain(profile.dialect) && !declared.needsFiniteEvidence(profile.dialect);
                    Field field=new Field(key,declared,notNull,plain,finite);
                    if (fields.put(key,field)!=null) throw new SqlProblem("SCHEMA_COLUMN_CONFLICT",at);
                }
                if (primary.size()>1) throw new SqlProblem("SCHEMA_PRIMARY_KEY_CONFLICT",at);
                if (create.getIndexes()!=null) for (Index index:create.getIndexes()) {
                    if (index==null) throw new SqlProblem("SCHEMA_TABLE_SHAPE_REQUIRED",at);
                    SqlSyntax.checkpoint(at);
                    if (Token.sameWord(index.getType(),"UNIQUE") || Token.sameWord(index.getType(),"UNIQUE KEY")) {
                        if (index.getIndexSpec()!=null && !index.getIndexSpec().isEmpty()) continue;
                        List<String> components=keyParts(index,at);
                        // Prefix/expression indexes are not full-column keys.
                        if (!components.isEmpty()) unique.add(resolveKey(components,fields,profile.dialect,
                                "DDL_KEY_COLUMN_REQUIRED",at));
                        continue;
                    }
                    if (!Token.sameWord(index.getType(),"PRIMARY KEY")) continue;
                    List<String> components=keyParts(index,at);
                    if (!primary.isEmpty() || components.isEmpty())
                        throw new SqlProblem("SCHEMA_PRIMARY_KEY_CONFLICT",at);
                    primary.addAll(resolveKey(components,fields,profile.dialect,
                            "SCHEMA_PRIMARY_KEY_CONFLICT",at));
                }
                // PostgreSQL scans can include inherited rows outside the parent's constraint.
                // A declared deferred or disabled key cannot prove uniqueness at statement time.
                String statement=syntax.sql;
                boolean unsafe=syntax.tokens.stream().anyMatch(token ->
                        token.kind==Token.Kind.WORD && unsafeKeyOption(token.span.in(statement)));
                boolean localKeys=!unsafe && profile.dialect!=Dialect.POSTGRESQL;
                if (!unsafe) for (String key:primary) {
                    Field field=fields.get(key);
                    if (field==null) throw new SqlProblem("SCHEMA_PRIMARY_KEY_CONFLICT",at);
                    fields.put(key,field.restricted(true,field.range));
                }
                boolean ordinary=!unsafe && (create.getIndexes()==null || create.getIndexes().stream().allMatch(index->
                        index!=null && (Token.sameWord(index.getType(),"PRIMARY KEY") || Token.sameWord(index.getType(),"UNIQUE")))) &&
                        !create.isOrReplace() &&
                        (create.getCreateOptionsStrings()==null || create.getCreateOptionsStrings().isEmpty()) &&
                        (create.getTableOptionsStrings()==null || create.getTableOptionsStrings().isEmpty()) &&
                        fields.values().stream().allMatch(field->field.plain);
                Relation table=new Relation(name,fields,true,localKeys?primary:Collections.emptySet(),
                        Collections.emptyMap(),localKeys?unique:Collections.emptyList(),ordinary,
                        unsafe?Collections.emptySet():primary,unsafe?Collections.emptyList():unique,false);
                declarations.checkColumnOwners(table);
                declarations.indexTable(name);
                if (tables.put(name,table)!=null)
                    throw new SqlProblem("SCHEMA_TABLE_CONFLICT",at);
                SqlSyntax.checkpoint(at);
            } catch (SqlProblem problem) {
                if (dependencyIssue==null || syntax==null || !"SCHEMA_CONDITIONAL_TABLE_REQUIRED".equals(problem.getMessage()))
                    throw problem.atOffset(unit.span.start+problem.offset);
                // Reserve names but never publish columns, keys or cardinalities from unresolved DDL.
                int at=syntax.active.isEmpty()?0:syntax.active.get(0).span.start;
                String role;
                try {
                    if (syntax.ast instanceof CreateView) {
                        CreateView view=(CreateView)syntax.ast;
                        if (view.isOrReplace() || view.isIfNotExists() || view.isMaterialized() || view.getView()==null)
                            throw problem;
                        List<String> name=tableName(view.getView(),profile.dialect);
                        IdentifierRules.requirePath(name,profile,at);
                        if (tables.containsKey(name) || conditional.containsKey(name) || generators.containsKey(name) ||
                                profile.dialect==Dialect.POSTGRESQL && indexes.contains(name))
                            throw new SqlProblem("SCHEMA_TABLE_CONFLICT",at);
                        declarations.indexTable(name);
                        conditional.put(name,problem.getMessage());
                        role="VIEW_DEPENDENCY";
                    } else if (syntax.ast instanceof CreateIndex) {
                        CreateIndex index=(CreateIndex)syntax.ast;
                        List<String> owner=declarations.tableOwner(tableName(index.getTable(),profile.dialect));
                        if (!conditional.containsKey(owner) || index.getIndex()==null) throw problem;
                        List<?> parts=index.getIndex().getNameParts();
                        if (parts==null || parts.isEmpty()) throw problem;
                        String name=identifier(SqlSyntax.namePart(parts,parts.size()-1,at),profile.dialect);
                        IdentifierRules.requireLength(name,profile.dialect,profile,IdentifierRules.Position.NAME,at);
                        reserveIndex(indexes,IndexDefinition.identity(owner,profile.dialect,name),profile.dialect,
                                tables,conditional,generators,at);
                        role="INDEX_DEPENDENCY";
                    } else if (syntax.ast instanceof Alter) {
                        List<String> owner=declarations.tableOwner(tableName(((Alter)syntax.ast).getTable(),profile.dialect));
                        if (!conditional.containsKey(owner)) throw problem;
                        role="ALTER_DEPENDENCY";
                    } else if (syntax.ast instanceof Comment) {
                        role="COMMENT_DEPENDENCY";
                    } else throw problem;
                } catch (SqlProblem conflict) {
                    throw conflict.atOffset(unit.span.start+conflict.offset);
                }
                dependencyIssue.accept(new SqlProblem(problem.getMessage(),unit.span.start+Math.max(at,problem.offset),role));
            }
        }
        declarations.installedIndexes=Collections.unmodifiableSet(indexes);
        return declarations;
    }

    private static void reserveIndex(Set<List<String>> indexes,List<String> key,Dialect dialect,
                                     Map<List<String>,Relation> tables,Map<List<String>,String> conditional,
                                     Map<List<String>,SequenceDefinition> generators,int at) throws SqlProblem {
        if (!indexes.add(key) || dialect==Dialect.POSTGRESQL &&
                (tables.containsKey(key) || conditional.containsKey(key) || generators.containsKey(key)))
            throw new SqlProblem("DDL_INDEX_NAME_EVIDENCE_REQUIRED",at);
    }

    private static Set<String> resolveKey(List<String> components,Map<String,Field> fields,Dialect dialect,
                                          String code,int at) throws SqlProblem {
        Set<String> resolved=new LinkedHashSet<>();
        for (String component:components) {
            String name=identifier(component,dialect);
            if (!fields.containsKey(name) || !resolved.add(name)) throw new SqlProblem(code,at);
        }
        return resolved;
    }

    private long applyDeclaration(Map<List<String>,Relation> tables,Definition definition,long copies) throws SqlProblem {
        if (definition==null) throw new SqlProblem("SCHEMA_DDL_NOT_RESOLVED",0);
        List<String> path=definition.name;
        boolean column=definition.kind==Definition.Kind.COLUMN_COMMENT;
        if (path.isEmpty() || column && path.size()<2) throw new SqlProblem("SCHEMA_TABLE_SHAPE_REQUIRED",0);
        int last=path.size()-1;
        List<String> owner=tableOwner(column?path.subList(0,last):path);
        Relation prior=tables.get(owner);
        if (prior==null && unresolvedRelations.containsKey(owner))
            throw new SqlProblem(unresolvedRelations.get(owner),0);
        if (prior==null) throw new SqlProblem("RELATION_CONTRACT_REQUIRED",0);
        if (column) {
            if (!prior.fields.containsKey(path.get(last))) throw new SqlProblem("COLUMN_TYPE_OR_ORIGIN_REQUIRED",0);
            return copies;
        }
        if (definition.kind==Definition.Kind.TABLE_COMMENT) return copies;
        long reserved=reserveCopy(prior,copies,0);
        Relation next=extendRelation(prior,owner,definition,Collections.emptyMap());
        checkColumnOwners(next);
        tables.put(owner,next);
        return reserved;
    }

    private static Relation extendRelation(Relation prior,List<String> path,Definition definition,
                                           Map<String,String> names) throws SqlProblem {
        if (definition.kind!=Definition.Kind.ADD_COLUMN || !prior.ordinaryDdl)
            throw new SqlProblem("SCHEMA_DDL_NOT_RESOLVED",0);
        Map<String,Field> fields=new LinkedHashMap<>(prior.fields);
        for (Definition.Field added:definition.fields) {
            Field field=declaredField(added,false,names);
            if (fields.putIfAbsent(field.name,field)!=null)
                throw new SqlProblem("DDL_ADD_COLUMN_EXISTS",added.typeSpan.start);
        }
        List<Set<String>> keys=new ArrayList<>(prior.candidateKeys);
        keys.addAll(prior.nullableKeys);
        return new Relation(path,fields,prior.orderedFields,prior.primaryKey,prior.availableIndexes,
                keys,true,prior.declaredPrimary,prior.declaredUnique,false);
    }

    private static Field declaredField(Definition.Field column,boolean primary,Map<String,String> names) {
        Field field=new Field(names.getOrDefault(column.name,column.name),column.type,column.required || primary,true,column.finite);
        return column.defaultValue==null?field:field.withDefault(column.defaultValue);
    }

    private Relation constrainedTable(CreateTable create,SqlSyntax syntax) throws SqlProblem {
        if (create.getColumnDefinitions().stream().noneMatch(column->
                column!=null && column.getColumnSpecs()!=null && column.getColumnSpecs().stream().anyMatch(word->
                        Token.sameWord(word,"DEFAULT") || syntax.dialect==Dialect.POSTGRESQL && Token.sameWord(word,"CHECK"))))
            return null;
        Definition definition;
        try {
            QueryReader reader=new QueryReader(syntax,syntax.dialect,this);
            definition=new DefinitionReader(reader).table(create);
            reader.finish();
        } catch (SqlProblem uncertain) {
            uncertain.requireRetryable();
            return null; // General schema reading still retains unproved columns as type evidence.
        }
        return declaredRelation(definition,syntax.dialect,definition.name,Collections.emptyMap());
    }

    private static List<String> declaredKey(List<String> columns,Map<String,String> names) {
        if (names.isEmpty()) return columns;
        List<String> key=new ArrayList<>(columns.size());
        for (String column:columns) key.add(names.getOrDefault(column,column));
        return key;
    }

    private static Relation declaredRelation(Definition definition,Dialect dialect,List<String> owner,Map<String,String> names) {
        Map<String,Field> fields=new LinkedHashMap<>();
        List<String> declaredPrimary=declaredKey(definition.primary,names);
        Set<String> primary=new LinkedHashSet<>(declaredPrimary);
        for (Definition.Field column:definition.fields) {
            Field field=declaredField(column,primary.contains(names.getOrDefault(column.name,column.name)),names);
            fields.put(field.name,field);
        }
        // A PostgreSQL scan may include inherited rows outside the parent's primary key.
        boolean local=dialect!=Dialect.POSTGRESQL;
        List<List<String>> unique=new ArrayList<>();
        List<Set<String>> keys=new ArrayList<>();
        for (Definition.UniqueKey constraint:definition.unique) {
            List<String> key=declaredKey(constraint.columns,names);
            unique.add(key);
            if (local) keys.add(new LinkedHashSet<>(key));
        }
        return new Relation(owner,fields,true,local?primary:Collections.emptySet(),Collections.emptyMap(),
                keys,definition.references.isEmpty(),declaredPrimary,unique,false);
    }

    private static long reserveCopy(Relation table,long used,int at) throws SqlProblem {
        long cost=(long)table.fields.size()+table.availableIndexes.size();
        for (List<String> key:table.declaredUnique) cost+=1L+key.size();
        for (Set<String> key:table.candidateKeys) cost+=1L+key.size();
        for (Set<String> key:table.nullableKeys) cost+=1L+key.size();
        if (cost>SqlLexer.TOKEN_LIMIT-used) throw new SqlProblem("TOKEN_LIMIT",at);
        return used+cost;
    }

    private static Relation indexedRelation(Relation table,String name,IndexDefinition.Evidence evidence,
                                            boolean coversReads) {
        Map<String,IndexDefinition.Evidence> available=new LinkedHashMap<>(table.availableIndexes);
        available.remove(name);
        List<Set<String>> keys=new ArrayList<>(table.candidateKeys);
        keys.addAll(table.nullableKeys);
        Set<List<String>> declarations=new HashSet<>(table.declaredUnique);
        if (!evidence.uniqueKey.isEmpty() && evidence.notNullFilter==null) {
            if (coversReads) keys.add(new LinkedHashSet<>(evidence.uniqueKey));
            declarations.add(evidence.uniqueKey);
        }
        return new Relation(table.name,table.fields,table.orderedFields,table.primaryKey,available,
                keys,table.ordinaryDdl,table.declaredPrimary,declarations,false);
    }

    /** Private to one script. Only verified declarations may extend its catalog view. */
    static final class Declarations {
        private final Map<List<String>,Relation> tables=new LinkedHashMap<>();
        final SchemaCatalog catalog;
        Declarations(SchemaCatalog base,DialectProfile profile) { catalog=new SchemaCatalog(base,tables,profile); }
        private long copiedFields;
        private final Set<List<String>> indexNames=new HashSet<>();

        void expire() { catalog.expiredDeclarations=true; }

        Runnable prepare(QueryContract contract,Dialect db) throws SqlProblem {
            Definition definition=contract.definition;
            List<String> owner=contract.declaredOwner==null?definition.name:contract.declaredOwner;
            if (definition.kind==Definition.Kind.SEQUENCE) {
                if (definition.sequence==null || owner.size()!=2 || catalog.sequence(owner)!=null ||
                        catalog.lookup(owner)!=null || db==Dialect.POSTGRESQL && indexNames.contains(owner))
                    throw new SqlProblem("SCHEMA_SEQUENCE_CONFLICT",0);
                return ()->{
                    if (catalog.localSequences==null) catalog.localSequences=new LinkedHashMap<>();
                    catalog.localSequences.put(owner,definition.sequence);
                };
            }
            if (definition.kind==Definition.Kind.TABLE || definition.kind==Definition.Kind.VIEW) {
                if (db==Dialect.POSTGRESQL && indexNames.contains(owner))
                    throw new SqlProblem("SCHEMA_TABLE_CONFLICT",0);
                List<String> folded=catalog.scriptNames==null?null:tableKey(owner);
                if (folded!=null && (catalog.scriptNames.containsKey(folded) || catalog.tableNames.containsKey(folded)) ||
                        catalog.lookup(owner)!=null || catalog.sequence(owner)!=null ||
                        owner.size()==2 && catalog.resolvedTables.containsKey(owner.get(1)))
                    throw new SqlProblem("SCHEMA_TABLE_CONFLICT",0);
                Relation relation=definition.kind==Definition.Kind.VIEW?contract.declaredView:
                        declaredRelation(definition,db,owner,contract.declaredNames);
                if (relation==null || !owner.equals(relation.name)) throw new SqlProblem("DDL_VIEW_COLUMN_REQUIRED",0);
                catalog.checkColumnOwners(relation);
                return ()->{
                    tables.put(owner,relation);
                    if (folded!=null) catalog.scriptNames.put(folded,owner);
                };
            } else if (definition.kind==Definition.Kind.INDEX) {
                Relation table=catalog.lookup(owner);
                String name=definition.index.name;
                IndexDefinition.Evidence evidence=table==null?null:table.availableIndexes.get(name);
                if (evidence==null) throw new SqlProblem("DDL_INDEX_ENVIRONMENT_REQUIRED",0);
                List<String> index=definition.index.identity(owner,db);
                if (indexNames.contains(index) || db==Dialect.POSTGRESQL &&
                        (catalog.lookup(index)!=null || catalog.sequence(index)!=null))
                    throw new SqlProblem("DDL_INDEX_NAME_EVIDENCE_REQUIRED",0);
                long reserved=reserveCopy(table,copiedFields,0);
                boolean filtered=evidence.notNullFilter!=null && !evidence.uniqueKey.isEmpty();
                Relation next=indexedRelation(table,name,evidence,true);
                return ()->{
                    indexNames.add(index);
                    tables.put(table.name,next);
                    copiedFields=reserved;
                    // A partial index can reject writes without proving a
                    // table-wide key. It cannot certify an unconditional upsert.
                    if (filtered) {
                        if (catalog.filteredUniqueTables==null) catalog.filteredUniqueTables=new HashSet<>();
                        catalog.filteredUniqueTables.add(table.name);
                    }
                };
            } else if (definition.kind==Definition.Kind.ADD_COLUMN) {
                // Bound the cost of repeated ALTER on a single wide table.
                Relation table=catalog.lookup(owner);
                if (table==null) throw new SqlProblem("DDL_ADD_TABLE_EVIDENCE_REQUIRED",0);
                long reserved=reserveCopy(table,copiedFields,0);
                Relation next=extendRelation(table,table.name,definition,contract.declaredNames);
                catalog.checkColumnOwners(next);
                return ()->{
                    tables.put(table.name,next);
                    copiedFields=reserved;
                };
            }
            return ()->{};
        }
    }

    private static boolean unsafeKeyOption(String word) {
        switch (Token.keyword(word)) {
            case "DEFERRABLE": case "DISABLE": case "DISABLED": case "NOVALIDATE": case "NOT_VALID": case "NOT_ENFORCED": case "ENFORCED": case "FILTER": case "WHERE": return true;
            default: return false;
        }
    }

    private static boolean localTableOption(String word) {
        return Token.sameWord(word,"TEMP") || Token.sameWord(word,"TEMPORARY");
    }

    boolean requiresQualification(List<String> physical) {
        if (physical.size()!=2 || directRelation(physical)==null) return false;
        String local=physical.get(1);
        return !physical.equals(resolvedTables.get(local));
    }

    Relation lookup(Table table,Dialect db) throws SqlProblem { return lookup(tableName(table,db)); }
    Relation readRelation(List<String> name,ObjectMappings mappings) throws SqlProblem {
        if (name==null || name.isEmpty() || name.stream().anyMatch(Objects::isNull))
            throw new SqlProblem("SCHEMA_IDENTIFIER_REQUIRED",0);
        if (!readTargets.isEmpty()) {
            List<String> path=tableOwner(name);
            List<String> owner=path.size()==1?resolvedTables.get(path.get(0)):path;
            List<String> target=owner==null?null:readTargets.get(owner);
            if (target!=null) {
                if (mappings.explicitlyMaps(owner)) throw new SqlProblem("SYNONYM_TARGET_CONTRACT_REQUIRED",0);
                Relation actual=checkedRelation(target);
                if (actual==null) throw new SqlProblem("SYNONYM_TARGET_CONTRACT_REQUIRED",0);
                return actual;
            }
        }
        return lookup(name);
    }
    Relation lookup(List<String> name) throws SqlProblem {
        name=tableOwner(name);
        if (name.size()==1 && resolvedTables.containsKey(name.get(0))) {
            List<String> owner=resolvedTables.get(name.get(0));
            String issue=unresolvedRelations.get(owner);
            if (issue!=null && !"SCHEMA_VIEW_DEFINITION_REQUIRED".equals(issue) && !"RELATION_CONTRACT_REQUIRED".equals(issue))
                throw new SqlProblem(issue,0);
            Relation resolved=checkedRelation(owner);
            if (resolved==null) throw new SqlProblem("SCHEMA_SEARCH_PATH_SHADOWED",0);
            return resolved;
        }
        String issue=unresolvedRelations.get(name);
        if (issue!=null) throw new SqlProblem(issue,0);
        return checkedRelation(name);
    }
    Collection<Relation> tables() { return relations.values(); }
    Set<String> fieldNames(List<String> name) {
        Relation relation=directRelation(name);
        return relation==null?Collections.emptySet():relation.fields.keySet();
    }
    SequenceDefinition sequence(List<String> name) throws SqlProblem {
        if (localSequences!=null) {
            SequenceDefinition local=localSequences.get(name);
            if (local!=null) {
                if (expiredDeclarations) throw new SqlProblem("DDL_SCRIPT_SCOPE_REQUIRED",0);
                return local;
            }
        }
        return sequences.get(name);
    }
    static void confirmColumnDomains(String ddl,DialectProfile profile,Map<List<String>,Map<String,Field>> metadata,Limits limits)
            throws SqlProblem {
        if (ddl.isEmpty()) return;
        SchemaCatalog domains=ddl(ddl,profile,limits);
        if (!domains.sequences.isEmpty() || domains.relations.isEmpty())
            throw new SqlProblem("SCHEMA_COLUMN_DOMAIN_EVIDENCE_REQUIRED",0);
        for (Relation known:domains.relations.values()) {
            Map<String,Field> observed=metadata.get(known.name);
            if (observed==null || !observed.keySet().equals(known.fields.keySet()) ||
                    known.fields.values().stream().noneMatch(field->field.finite && field.type.needsFiniteEvidence(profile.dialect)))
                throw new SqlProblem("SCHEMA_COLUMN_DOMAIN_EVIDENCE_REQUIRED",0);
            for (Field field:known.fields.values()) {
                Field actual=observed.get(field.name);
                if (!actual.plain || actual.notNull!=field.notNull || !field.type.sameNumericDomain(actual.type))
                    throw new SqlProblem("SCHEMA_COLUMN_DOMAIN_EVIDENCE_REQUIRED",0);
                if (field.finite && field.type.needsFiniteEvidence(profile.dialect))
                    observed.put(field.name,actual.confirmedFinite());
            }
        }
    }

    static Map<List<String>,SequenceDefinition> sequenceEvidence(String ddl,DialectProfile profile,Limits limits,
                                                                 Set<List<String>> tables) throws SqlProblem {
        if (ddl.isEmpty()) return Collections.emptyMap();
        SchemaCatalog catalog=ddl(ddl,profile,limits);
        if (!catalog.relations.isEmpty() || catalog.sequences.isEmpty() ||
                !Collections.disjoint(tables,catalog.sequences.keySet()))
            throw new SqlProblem("SCHEMA_SEQUENCE_CONFLICT",0);
        return catalog.sequences;
    }
    private final transient Set<String> driverKeyRequests;
    boolean hasDriverKeyRequest(String column) {
        return driverKeyRequests.contains(column==null?"RETURN_GENERATED_KEYS":"COLUMN_NAME:"+column);
    }

    WriteContract writeContract(List<String> table) {
        WriteContract write=writeContracts.get(table);
        return write!=null && filteredUniqueTables!=null && filteredUniqueTables.contains(table)?
                write.withUnconfirmedKeys():write;
    }

    static boolean temporaryName(String raw) {
        return raw!=null && (raw.startsWith("#") || raw.startsWith("[#") || raw.startsWith("@") ||
                raw.startsWith("\"#"));
    }

    static List<?> tableParts(Table table,int at) throws SqlProblem {
        List<?> parts=table==null?null:table.getNameParts();
        if (parts==null || parts.isEmpty()) throw new SqlProblem("RELATION_CONTRACT_REQUIRED",at);
        if (parts.size()>2) throw new SqlProblem("REMOTE_RELATION_CONTRACT_REQUIRED",at);
        for (int i=0;i<parts.size();i++) SqlSyntax.namePart(parts,i,at);
        return parts;
    }

    static List<String> tableName(Table table,Dialect db) throws SqlProblem {
        List<?> names=tableParts(table,0);
        String raw=(String)names.get(0);
        if (db.has(Dialect.Feature.DATABASE_LINK) && raw.indexOf('@')>=0 && table.getDBLinkName()!=null && !table.getDBLinkName().equals(raw)) {
            List<Token> relation=new SqlLexer(raw,db,SqlLexer.Templates.NONE)
                    .readExact(1,"REMOTE_RELATION_CONTRACT_REQUIRED");
            if (relation.get(0).kind!=Token.Kind.IDENTIFIER)
                throw new SqlProblem("REMOTE_RELATION_CONTRACT_REQUIRED",0);
        }
        if (db==Dialect.SQLSERVER && temporaryName(raw))
            throw new SqlProblem("TEMPORARY_RELATION_SCOPE_REQUIRED",0);
        if (table.getIndexHint()!=null || table.getSqlServerHints()!=null)
            throw new SqlProblem("HINT_TARGET_EVIDENCE_REQUIRED",0,table.getIndexHint()!=null?"INDEX_HINT":"TABLE_HINT");
        if (table.getSampleClause()!=null) throw new SqlProblem("RELATION_SAMPLING_CONTRACT_REQUIRED",0);
        List<String> parts=new ArrayList<>(2);
        if (table.getSchemaName()!=null) parts.add(identifier(table.getSchemaName(),db));
        parts.add(identifier(table.getName(),db));
        return Collections.unmodifiableList(parts);
    }

    static String identifier(String spelling,Dialect db) throws SqlProblem {
        if (spelling==null || spelling.isEmpty()) throw new SqlProblem("IDENTIFIER_PROFILE_REQUIRED",0);
        char c=spelling.charAt(0);
        char close=c=='[' ? ']' : c;
        if (c=='"' || c==96 || c=='[') {
            // SqlSyntax checks ANSI_QUOTES / QUOTED_IDENTIFIER before decoding AST names.
            boolean valid=c==db.identifierOpen || c=='"' && (db==Dialect.MYSQL || db==Dialect.MARIADB || db==Dialect.SQLSERVER);
            if (!valid || spelling.length()<2 || spelling.charAt(spelling.length()-1)!=close)
                throw new SqlProblem("IDENTIFIER_PROFILE_REQUIRED",0);
            int end=spelling.length()-1;
            for (int i=1;i<end;i++) {
                if (spelling.charAt(i)==close && (++i>=end || spelling.charAt(i)!=close))
                    throw new SqlProblem("IDENTIFIER_PROFILE_REQUIRED",i-1);
            }
            return spelling.substring(1,end).replace(""+close+close,""+close);
        }
        if (!IdentifierRules.simpleName(spelling,db)) throw new SqlProblem("IDENTIFIER_FOLDING_REQUIRED",0);
        return db.foldIdentifier(spelling);
    }

    static String identifierSpelling(String raw,String name,Dialect target) throws SqlProblem {
        return identifierSpelling(raw,name,target,null,IdentifierRules.Position.NAME);
    }

    static String identifierSpelling(String raw,String name,Dialect target,DialectProfile profile,
                                     IdentifierRules.Position position) throws SqlProblem {
        if (raw==null || raw.isEmpty() || name==null || name.isEmpty())
            throw new SqlProblem("IDENTIFIER_PROFILE_REQUIRED",0);
        IdentifierRules.requireLength(name,target,profile,position,0);
        boolean unquoted=Character.isLetter(raw.charAt(0)) || raw.charAt(0)=='_';
        boolean portable=unquoted && IdentifierRules.simpleName(raw,target) && name.equals(target.foldIdentifier(raw)) &&
                !IdentifierRules.requiresQuotes(raw,target,profile,position);
        boolean quoted=IdentifierRules.quoted(raw,target,profile);
        if (unquoted?portable:quoted && name.equals(identifier(raw,target))) return raw;
        return quoteIdentifier(name,target);
    }

    // Catalog keys are decoded names. A leading quote can itself be data.
    static String physicalSpelling(String name,Dialect dialect) throws SqlProblem {
        IdentifierRules.requireLength(name,dialect,IdentifierRules.Position.NAME,0);
        return IdentifierRules.simpleName(name,dialect) && name.equals(dialect.foldIdentifier(name)) &&
                !IdentifierRules.requiresQuotes(name,dialect,null,IdentifierRules.Position.NAME)?
                name:quoteIdentifier(name,dialect);
    }

    static String quoteIdentifier(String name,Dialect dialect) {
        char open=dialect.identifierOpen,close=dialect.identifierClose;
        return open+name.replace(String.valueOf(close),""+close+close)+close;
    }
}
