package io.utililabs.jsm.sql;

import io.utililabs.jsm.source.Span;
import io.utililabs.jsm.source.TextEdit;
import java.util.*;

/** A named join's equality keys and their source coordinates. */
final class JoinUsing {
    static final class MergedColumn {
        final Span range;
        final List<String> owners,columns;
        final SqlType type;

        MergedColumn(Span range,List<RelationScope.Binding> bindings,int edge,String name,SqlType type) throws SqlProblem {
            this.range=range; this.type=type;
            List<String> aliases=new ArrayList<>(),fields=new ArrayList<>();
            for (int index:RelationScope.mergedOwners(bindings,edge,name,range.start)) {
                RelationScope.Binding owner=bindings.get(index);
                aliases.add(owner.mappedLocalName);
                fields.add(owner.mappedField(name));
            }
            owners=Collections.unmodifiableList(aliases);
            columns=Collections.unmodifiableList(fields);
        }

        TextEdit edit(SqlSyntax source,Dialect target) throws SqlProblem {
            return new TextEdit(range,range.in(source.sql),expression(target),Rule.JOIN_MERGED_KEY.id);
        }

        String expression(Dialect target) throws SqlProblem {
            List<String> terms=new ArrayList<>(owners.size());
            for (int i=0;i<owners.size();i++) terms.add(qualified(owners.get(i),columns.get(i),target));
            return merged(range,type,target,terms);
        }
    }

    private static String merged(Span range,SqlType type,Dialect target,List<String> terms) throws SqlProblem {
        if (target!=Dialect.SQLSERVER || !type.knownNumericDomain(target))
            throw new SqlProblem("JOIN_USING_COALESCED_TYPE_REQUIRED",range.start);
        String name=type.integer==null?target.decimalCast+"("+type.precision+","+type.scale+")":type.integer.spelling(target);
        return "CAST(COALESCE("+String.join(", ",terms)+") AS "+name+")";
    }

    static void expand(List<QueryContract.Wildcard> stars,DialectProfile destination,int limit,List<TextEdit> edits)
            throws SqlProblem {
        // Non-overlapping replacements all survive in the result. Bound their
        // combined size even before the final ordered preview accounts for deletions.
        int remaining=limit;
        for (QueryContract.Wildcard star:stars) {
            TextEdit edit=expand(star,destination,remaining);
            remaining-=edit.replacement.length();
            edits.add(edit);
        }
    }

    private static TextEdit expand(QueryContract.Wildcard star,DialectProfile destination,int remaining) throws SqlProblem {
        Dialect target=destination.dialect;
        StringBuilder projection=new StringBuilder();
        int count=0;
        for (QueryContract.Column column:star.columns) {
            if ((count++&127)==0) SqlSyntax.checkpoint(star.marker.start);
            IdentifierRules.requireLabel(column.label,destination,star.marker.start);
            String item;
            boolean alias=star.mergedKeys;
            if (column.value instanceof NullFallback && star.mergedKeys) {
                List<TypedValue> inputs=((NullFallback)column.value).inputs;
                if (inputs.size()<2 || inputs.size()>NullFallback.MAX_COALESCE_INPUTS)
                    throw new SqlProblem("JOIN_USING_COALESCED_TYPE_REQUIRED",star.marker.start);
                List<String> terms=new ArrayList<>(inputs.size());
                for (TypedValue input:inputs) terms.add(reference(star,input,target,false));
                item=merged(star.marker,column.type(),target,terms);
            } else {
                item=reference(star,column.value,target,star.qualified && projection.length()==0);
                alias|=!column.label.equals(((Scalar)column.value).field.name);
            }
            if (alias) item+=" AS "+SchemaCatalog.quoteIdentifier(column.label,target);
            int separator=projection.length()==0?0:2;
            if (item.length()>remaining-projection.length()-separator)
                throw new SqlProblem("PATCH_SIZE_LIMIT",star.marker.start);
            if (separator!=0) projection.append(", ");
            projection.append(item);
        }
        return new TextEdit(star.marker,"*",projection.toString(),
                star.mergedKeys?Rule.JOIN_EXPANDED_WILDCARD.id:Rule.MAPPED_WILDCARD.id);
    }

    private static String reference(QueryContract.Wildcard star,TypedValue value,Dialect target,boolean qualifiedPrefix)
            throws SqlProblem {
        if (!(value instanceof Scalar)) throw new SqlProblem("WILDCARD_COLUMN_ORIGIN_REQUIRED",star.marker.start);
        Scalar column=(Scalar)value;
        String owner=star.owners.get(column.relation);
        if (owner==null || owner.isEmpty() || column.field==null)
            throw new SqlProblem("OBJECT_MAPPING_WILDCARD_LABEL_REQUIRED",star.marker.start);
        return qualifiedPrefix?SchemaCatalog.quoteIdentifier(column.field.name,target):qualified(owner,column.field.name,target);
    }

    final Span clause,natural;
    final Condition predicate;
    final List<String> left,right,leftRelations;
    final Map<Integer,MergedColumn> mergedInputs=new HashMap<>();
    final String rightRelation;

    JoinUsing(Span clause,Span natural,List<RelationScope.Binding> bindings,RelationScope.Binding b) throws SqlProblem {
        this.clause=clause; this.natural=natural;
        predicate=b.condition;
        rightRelation=b.mappedLocalName;
        List<String> l=new ArrayList<>(),r=new ArrayList<>(),owners=new ArrayList<>();
        for (Map.Entry<String,Integer> source:b.usingSources.entrySet()) {
            RelationScope.Binding a=bindings.get(source.getValue());
            String key=source.getKey();
            if (a.mergedKey(key)) {
                mergedInputs.put(l.size(),new MergedColumn(clause,bindings,source.getValue(),key,a.relation.fields.get(key).type));
            }
            owners.add(a.mappedLocalName);
            l.add(a.mappedField(source.getKey()));
            r.add(b.mappedField(source.getKey()));
        }
        leftRelations=Collections.unmodifiableList(owners);
        left=Collections.unmodifiableList(l); right=Collections.unmodifiableList(r);
    }

    List<TextEdit> edits(SqlSyntax source,Dialect target) throws SqlProblem {
        if (target!=Dialect.SQLSERVER) return Collections.emptyList();
        String raw=clause.in(source.sql);
        for (int i=source.tokenIndexAt(clause.start);clause.start<clause.end && i<source.tokens.size();i++) {
            Token token=source.tokens.get(i);
            if (token.span.start>=clause.end) break;
            if ((i&1023)==0) SqlSyntax.checkpoint(token.span.start);
            if (token.span.start<clause.start || token.span.end>clause.end ||
                    token.trivia() && (token.kind!=Token.Kind.SPACE || !" ".equals(token.span.in(source.sql))))
                throw new SqlProblem("JOIN_USING_TRIVIA_REQUIRED",token.span.start);
        }
        String b=SchemaCatalog.quoteIdentifier(rightRelation,target);
        StringBuilder on=new StringBuilder(natural==null?"ON ":" ON ");
        if (left.isEmpty()) on.append("1 = 1");
        for (int i=0;i<left.size();i++) {
            if (i>0) on.append(" AND ");
            MergedColumn input=mergedInputs.get(i);
            on.append(input==null?qualified(leftRelations.get(i),left.get(i),target):input.expression(target)).append(" = ")
                    .append(b).append('.').append(SchemaCatalog.quoteIdentifier(right.get(i),target));
        }
        TextEdit predicate=new TextEdit(clause,raw,on.toString(),Rule.JOIN_USING.id);
        return natural==null?Collections.singletonList(predicate):
                Arrays.asList(new TextEdit(natural,natural.in(source.sql),"",Rule.JOIN_USING.id),predicate);
    }

    static String qualified(String relation,String column,Dialect dialect) {
        return SchemaCatalog.quoteIdentifier(relation,dialect)+"."+SchemaCatalog.quoteIdentifier(column,dialect);
    }
}
