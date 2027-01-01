package io.utililabs.jsm.sql;

import java.math.BigDecimal;
import java.util.*;

/** Statement-level effects, independent of how the source dialect spells an assignment. */
final class Mutation {
    enum Kind { INSERT, UPDATE, DELETE, MERGE }
    final Kind kind;
    final SchemaCatalog.Relation table;
    final SchemaCatalog.WriteContract effects;
    final List<String> columns;
    final List<List<TypedValue>> values;
    final int query;
    final Condition predicate;
    final InsertRows insertRows;
    final DmlResult result;
    final Upsert upsert;
    final List<String> mergeUpdateColumns;
    static final class Branch {
        final Kind action;
        final Condition guard;
        final int start;
        Branch(Kind action,Condition guard,int start) { this.action=action; this.guard=guard; this.start=start; }
    }
    final List<Branch> branches;
    final int start;
    private final int predicateStart;
    private final List<int[]> offsets;

    private int assignmentOffset(int row,int column) {
        if (row>=0 && row<offsets.size() && column>=0 && column<offsets.get(row).length)
            return offsets.get(row)[column];
        if (kind==Kind.MERGE) {
            Kind action=row==0?Kind.INSERT:Kind.UPDATE;
            for (Branch branch:branches) if (branch.action==action) return branch.start;
        }
        return insertRows==null || insertRows.values==null?start:insertRows.values.start;
    }

    Mutation(Kind kind,SchemaCatalog.Relation table,SchemaCatalog.WriteContract effects,List<String> columns,List<List<TypedValue>> values,
             int query,Condition predicate,InsertRows insertRows,DmlResult result,Upsert upsert,List<String> mergeUpdateColumns,List<Branch> branches,
             int start,int predicateStart,List<int[]> offsets) {
        this.start=start;
        this.predicateStart=predicateStart;
        this.offsets=new ArrayList<>(offsets.size());
        for (int[] row:offsets) this.offsets.add(row.clone());
        this.kind=kind; this.table=table; this.effects=effects;
        this.columns=Collections.unmodifiableList(new ArrayList<>(columns));
        List<List<TypedValue>> rows=new ArrayList<>();
        for (List<TypedValue> row:values) rows.add(Collections.unmodifiableList(new ArrayList<>(row)));
        this.values=Collections.unmodifiableList(rows);
        this.query=query; this.predicate=predicate;
        this.insertRows=insertRows;
        this.result=result;
        this.upsert=upsert;
        this.branches=Collections.unmodifiableList(new ArrayList<>(branches));
        this.mergeUpdateColumns=Collections.unmodifiableList(new ArrayList<>(mergeUpdateColumns));
    }

    boolean fixedInsertRows() {
        return kind==Kind.INSERT && upsert==null && query<0 && values.stream().flatMap(Collection::stream)
                .allMatch(InsertRows::rowExpression);
    }

    static void requireColumn(SchemaCatalog.Field field,int at) throws SqlProblem {
        if (field==null || field.type==null || field.type==SqlType.UNRESOLVED_COLUMN)
            throw new SqlProblem("DML_COLUMN_DOMAIN_REQUIRED",at);
    }

    static TypedValue defaultValue(SchemaCatalog.Field field,int offset) throws SqlProblem {
        requireColumn(field,offset);
        if (field.defaultValue!=null) {
            if (field.notNull && field.defaultValue.nullability()!=TypedValue.Nullability.NOT_NULL)
                throw new SqlProblem("DML_DEFAULT_VALUE_REQUIRED",offset);
            return field.defaultValue;
        }
        if (field.notNull) throw new SqlProblem("DML_DEFAULT_VALUE_REQUIRED",offset);
        return Scalar.sqlNull(field.type);
    }

    static TypedValue assign(SchemaCatalog.Field field,TypedValue value,Dialect db,int at) throws SqlProblem {
        requireColumn(field,at);
        if (value==null) throw new SqlProblem("AST_EXPRESSION_INCOMPLETE",at);
        TypedValue.Nullability nulls=value.nullability();
        if (nulls==null || nulls==TypedValue.Nullability.UNKNOWN || field.notNull && nulls!=TypedValue.Nullability.NOT_NULL)
            throw new SqlProblem("DML_ASSIGNMENT_NULLABILITY_REQUIRED",at);
        // Only a bare SQL NULL takes its type from the destination. Keep typed
        // expressions and bind markers so independent verification sees their origin.
        if (Scalar.bareNull(value))
            return Scalar.sqlNull(field.type);
        if (field.type.family==SqlType.Family.LOGICAL || field.type.binaryFloat()) {
            if (!field.type.sameDomain(value.type()) || !value.provenCastResult())
                throw new SqlProblem("DML_ASSIGNMENT_TYPE_REQUIRED",at);
            return value;
        }
        if (field.type.binaryCapacity()) {
            SqlType input=value.type();
            if (input==null || !(input.decodedBinary() || input.binaryCapacity() && db!=Dialect.ORACLE))
                throw new SqlProblem("DML_ASSIGNMENT_TYPE_REQUIRED",at);
            if (input.length>field.type.length)
                throw new SqlProblem("DML_ASSIGNMENT_BINARY_CAPACITY_REQUIRED",at);
            return value;
        }
        if (field.type.verifiedVarchar()) {
            boolean literal=value instanceof TextValue && ((TextValue)value).op==TextValue.Op.LITERAL;
            // A fully occupied ASCII CHAR has neither implicit padding nor
            // a trailing blank which a fixed-to-variable cast could discard.
            SqlType input=value.type();
            boolean occupied=input!=null && input.fullWidthLiteral(value.knownText());
            if (!literal && !occupied && (input==null || !input.verifiedVarchar() ||
                    input.textWidth!=field.type.textWidth))
                throw new SqlProblem("DML_ASSIGNMENT_TYPE_REQUIRED",at);
            if (value.nullability()!=TypedValue.Nullability.NULL_ONLY) {
                if (!value.excludesEmptyText() && (field.excludesEmptyText || db.has(Dialect.Feature.EMPTY_IS_NULL)) ||
                        field.printableKey && !value.printableKey())
                    throw new SqlProblem("DML_ASSIGNMENT_CHARACTER_DOMAIN_REQUIRED",at);
                if (!TextBounds.fits(value,field.type))
                    throw new SqlProblem("DML_ASSIGNMENT_CHARACTER_CAPACITY_REQUIRED",at);
            }
            return value;
        }
        if (field.type.temporal()) {
            SqlType input=value.type();
            // Assignment can pad a narrower civil fraction exactly. Keep the
            // expression's declared scale for the independent comparison.
            if (!field.type.sameDomain(input) && !(field.type.admitsCivilCast(input) &&
                    field.type.nativeName.equals(input.nativeName) && input.fractionDigits>=0 &&
                    input.fractionDigits<field.type.fractionDigits))
                throw new SqlProblem("DML_ASSIGNMENT_TYPE_REQUIRED",at);
            if (value.nullability()!=TypedValue.Nullability.NULL_ONLY &&
                    (field.type.family==SqlType.Family.TIME?
                            !field.type.storesClockTime(db) || !TemporalValue.TimeBounds.fits(value,field.type) ||
                                    field.times!=null && !field.times.contains(value):
                            field.civilRange==null || !field.civilRange.contains(value.civilRange())))
                throw new SqlProblem("DML_ASSIGNMENT_CIVIL_RANGE_REQUIRED",at);
            return value;
        }
        if (!field.type.knownNumericDomain(db)) throw new SqlProblem("DML_ASSIGNMENT_TYPE_REQUIRED",at);
        if (value instanceof Scalar) {
            Scalar scalar=(Scalar)value;
            if (scalar.origin==Scalar.Origin.SQL_NULL && scalar.type!=null && scalar.type.knownNumericDomain(db))
                return Scalar.sqlNull(field.type);
            if (scalar.rawBind && !scalar.provenNumericBind(db))
                throw new SqlProblem("DML_ASSIGNMENT_BIND_CONTEXT_REQUIRED",at);
            if (scalar.value!=null) return assignedNumber(field.type,scalar,at);
        }
        if (!field.type.admitsExact(value,db))
            throw new SqlProblem("DML_ASSIGNMENT_TYPE_REQUIRED",at);
        return value;
    }

    private static Scalar assignedNumber(SqlType type,Scalar scalar,int at) throws SqlProblem {
        BigDecimal converted;
        try { converted=type.exactNumber(scalar.value); }
        catch (ArithmeticException ex) { throw new SqlProblem("DML_ASSIGNMENT_ROUNDING_REQUIRED",at); }
        if (converted==null)
            throw new SqlProblem("DML_ASSIGNMENT_OVERFLOW",at);
        return scalar.cast(type,converted);
    }

    SchemaCatalog.WriteContract.Identity verifiedDriverKey(Mutation target) {
        SchemaCatalog.WriteContract.Identity identity=effects.identity;
        if (kind!=Kind.INSERT || target==null || values.size()!=1 || target.values.size()!=1 ||
                result!=null || target.result!=null || identity==null ||
                !identity.sameDriverResult(target.effects.identity)) return null;
        return identity;
    }

    private void verifyColumns(List<String> expected,List<String> actual,int row) throws SqlProblem {
        String role=kind==Kind.MERGE?(row==0?"INSERT":"UPDATE"):kind.name();
        int common=Math.min(expected.size(),actual.size());
        for (int i=0;i<common;i++) {
            if (!expected.get(i).equals(actual.get(i)))
                throw new SqlProblem("DML_ROW_CONTRACT_CHANGED",assignmentOffset(row,i),"ORIGIN",
                        role+" COLUMN "+(i+1)+" ORIGIN");
        }
        if (expected.size()!=actual.size())
            throw cardinality("DML_ROW_CONTRACT_CHANGED",assignmentOffset(row,common),role+" COLUMN",expected.size(),actual.size());
    }

    void verify(Mutation target) throws SqlProblem {
        if (target==null || kind!=target.kind || !table.name.equals(target.table.name) ||
                query!=target.query)
            throw new SqlProblem("DML_ROW_CONTRACT_CHANGED",start);
        verifyColumns(columns,target.columns,0);
        verifyColumns(mergeUpdateColumns,target.mergeUpdateColumns,1);
        Condition.Difference filter=Condition.difference(predicate,target.predicate);
        if (filter!=null) throw new SqlProblem("DML_ROW_CONTRACT_CHANGED",filter.offset(predicateStart),"FILTER","ROW "+filter.description);
        if (branches.size()!=target.branches.size())
            throw cardinality("DML_ROW_CONTRACT_CHANGED",target.branches.size()<branches.size()?
                    branches.get(target.branches.size()).start:start,"BRANCH",branches.size(),target.branches.size());
        for (int i=0;i<branches.size();i++) {
            Branch expected=branches.get(i),actual=target.branches.get(i);
            if (expected.action!=actual.action)
                throw new SqlProblem("DML_ROW_CONTRACT_CHANGED",expected.start,
                        "ACTION","BRANCH "+(i+1)+" "+expected.action+" → "+actual.action);
            Condition.Difference guard=Condition.difference(expected.guard,actual.guard);
            if (guard!=null) throw new SqlProblem("DML_ROW_CONTRACT_CHANGED",guard.offset(expected.start),
                    "GUARD","BRANCH "+(i+1)+" "+expected.action+" "+guard.description);
        }
        if (!effects.id.equals(target.effects.id)) throw new SqlProblem("DML_WRITE_EFFECTS_CHANGED",start);
        if (effects.identity==null?target.effects.identity!=null:!effects.identity.matches(target.effects.identity))
            throw new SqlProblem("DML_IDENTITY_ALLOCATION_CHANGED",start);
        if (effects.identity!=null && kind==Kind.INSERT) {
            if (values.size()!=target.values.size()) throw new SqlProblem("DML_IDENTITY_ALLOCATION_CHANGED",start);
            effects.identity.requireAllocation(table,values.size(),0);
            target.effects.identity.requireAllocation(target.table,target.values.size(),0);
        }
        if (result!=null) result.verify(target.result);
        else if (target.result!=null) throw new SqlProblem("DML_RETURNING_CONTRACT_CHANGED",start,"EXTRA","RETURN ROW");
        if (upsert!=null) upsert.verify(target.upsert);
        else if (target.upsert!=null) throw new SqlProblem("DML_UPSERT_CONTRACT_CHANGED",start,"EXTRA","CONFLICT");
        if (kind==Kind.MERGE && !effects.upsertKey.equals(target.effects.upsertKey))
            throw new SqlProblem("DML_UPSERT_CONTRACT_CHANGED",upsert==null?start:upsert.head.span.start);
        if (!table.fields.keySet().equals(target.table.fields.keySet()))
            throw new SqlProblem("DML_TABLE_CONTRACT_CHANGED",start,"COLUMNS",
                    "WRITE COLUMNS "+table.fields.size()+" → "+target.table.fields.size());
        if (!table.sameWriteKeys(target.table))
            throw new SqlProblem("DML_TABLE_CONTRACT_CHANGED",start,"KEYS","WRITE KEY CONTRACT");
        Set<String> written=new HashSet<>(columns);
        if (effects.identity!=null) written.add(effects.identity.column);
        int ordinal=0;
        String role=table.orderedFields?"COLUMN":"SCHEMA ENTRY";
        boolean inserts=kind==Kind.INSERT || kind==Kind.MERGE && !columns.isEmpty();
        for (SchemaCatalog.Field field:table.fields.values()) {
            if ((ordinal++ & 255)==0) SqlSyntax.checkpoint(start);
            SchemaCatalog.Field other=field==null?null:target.table.fields.get(field.name);
            if (other==null || field==null)
                throw new SqlProblem("DML_TABLE_CONTRACT_CHANGED",start,"MISSING","WRITE "+role+" "+ordinal+" MISSING");
            if (!field.sameDomain(other)) {
                String reason=field.nullability!=other.nullability?"NULLABILITY":
                        field.type==null || !field.type.sameDomain(other.type)?"TYPE":"VALUE_DOMAIN";
                throw new SqlProblem("DML_TABLE_CONTRACT_CHANGED",start,reason,
                        "WRITE "+role+" "+ordinal+" "+reason+" "+SqlType.evidence(field.type)+" "+field.nullability+
                        " → "+SqlType.evidence(other.type)+" "+other.nullability);
            }
            if (!inserts || written.contains(field.name)) continue;
            TypedValue left=defaultValue(field,start),right=defaultValue(other,start);
            TypedValue.Difference reason=TypedValue.difference(left,right);
            if (reason!=TypedValue.Difference.NONE)
                throw QueryContract.mismatch("DML_DEFAULT_VALUE_CHANGED",start,"OMITTED "+role,ordinal,reason,left,right);
        }
        if (values.size()!=target.values.size())
            throw cardinality("DML_ROW_CONTRACT_CHANGED",assignmentOffset(Math.min(values.size(),target.values.size()),0),
                    "ROW",values.size(),target.values.size());
        for (int row=0;row<values.size();row++) {
            if ((row & 255)==0) SqlSyntax.checkpoint(start);
            List<TypedValue> a=values.get(row),b=target.values.get(row);
            if (a.size()!=b.size())
                throw cardinality("DML_ASSIGNMENT_CONTRACT_CHANGED",assignmentOffset(row,Math.min(a.size(),b.size())),
                        "ROW "+(row+1)+" COLUMN",a.size(),b.size());
            for (int col=0;col<a.size();col++) {
                TypedValue left=a.get(col),right=b.get(col);
                TypedValue.Difference reason=TypedValue.difference(left,right);
                if (reason!=TypedValue.Difference.NONE)
                    throw QueryContract.mismatch("DML_ASSIGNMENT_CONTRACT_CHANGED",assignmentOffset(row,col),
                            "ROW "+(row+1)+" COLUMN",col+1,reason,left,right);
            }
        }
    }

    static SqlProblem cardinality(String code,int at,String role,int expected,int actual) {
        return new SqlProblem(code,at,"COUNT",role+" COUNT "+expected+" → "+actual);
    }
}
