package io.utililabs.jsm.sql;

import io.utililabs.jsm.source.Span;
import java.util.*;

/** Pairs DDL grammar slots from separately parsed declarations. No conversion plan is consulted. */
final class DefinitionProof {
    private final Map<Span,Rule> required=new HashMap<>();
    private final Map<Span,Span> destination=new HashMap<>();
    private final SqlSyntax source,target;

    DefinitionProof(SqlSyntax source,QueryContract before,SqlSyntax target,QueryContract after) throws SqlProblem {
        this.source=source;
        this.target=target;
        Definition x=before==null?null:before.definition,y=after==null?null:after.definition;
        if (x==null && y==null) return;
        if (x==null || y==null || x.kind!=y.kind || x.fields.size()!=y.fields.size())
            throw new SqlProblem("DDL_OBJECT_CONTRACT_CHANGED",0);
        if (source.dialect==target.dialect) return;
        switch (x.kind) {
            case SEQUENCE: sequence(x.sequence,y.sequence); break;
            case INDEX:
                String prefix=x.index.qualifier.in(source.sql);
                String owner=x.name.get(0);
                String expected="";
                if (target.dialect.has(Dialect.Feature.OWNER_QUALIFIED_INDEX))
                    expected=(prefix.isEmpty()?SchemaCatalog.quoteIdentifier(owner,target.dialect):
                            SchemaCatalog.identifierSpelling(prefix.substring(0,prefix.length()-1),owner,target.dialect))+".";
                if (!expected.equals(y.index.qualifier.in(target.sql)))
                    throw new SqlProblem("DDL_INDEX_NAMESPACE_REQUIRED",x.index.qualifier.start);
                pair(Rule.DDL_INDEX,x.index.qualifier,y.index.qualifier);
                if (x.index.nonclustered!=null && target.dialect!=Dialect.SQLSERVER)
                    drop(Rule.DDL_INDEX,x.index.nonclustered);
                break;
            case TABLE_COMMENT:
                if (source.dialect.has(Dialect.Feature.ALTER_TABLE_COMMENT)!=target.dialect.has(Dialect.Feature.ALTER_TABLE_COMMENT)) {
                    boolean alter=target.dialect.has(Dialect.Feature.ALTER_TABLE_COMMENT);
                    word(Rule.DDL_COMMENT,x.commentHeader,y.commentHeader,alter?"ALTER TABLE":"COMMENT ON TABLE");
                    word(Rule.DDL_COMMENT,x.commentClause,y.commentClause,alter?"COMMENT":"IS");
                }
                break;
            case ADD_COLUMN:
                additions(x.addition,y.addition);
                if (x.onlyKeyword.start==x.onlyKeyword.end && target.dialect==Dialect.POSTGRESQL) {
                    if (!target.sql.startsWith("ONLY ",y.onlyKeyword.start))
                        throw new SqlProblem("DDL_ADD_COLUMN_FORM_REQUIRED",x.onlyKeyword.start);
                    pair(Rule.DDL_ADD_COLUMN,x.onlyKeyword,new Span(y.onlyKeyword.start,y.onlyKeyword.start+5));
                } else if (x.onlyKeyword.start!=x.onlyKeyword.end && target.dialect!=Dialect.POSTGRESQL)
                    drop(Rule.DDL_ADD_COLUMN,x.onlyKeyword);
                break;
            default: break;
        }
        for (int i=0;i<x.fields.size();i++) field(x.fields.get(i),y.fields.get(i),x.primary);
    }

    private void additions(Definition.AddLayout a,Definition.AddLayout b) throws SqlProblem {
        if (a.actions.size()!=b.actions.size() || a.groupFor(target.dialect)!=b.grouped())
            throw new SqlProblem("DDL_ADD_COLUMN_FORM_REQUIRED",a.first.start);
        if (!DefinitionReader.columnKeyword(target.dialect))
            for (Span keyword:a.keywords) drop(Rule.DDL_ADD_COLUMN,keyword);
        if (a.grouped()!=b.grouped()) {
            if (a.grouped()) {
                if (a.first.end==a.open.start && a.open.end==a.firstColumn) {
                    if (b.firstColumn!=b.first.end+1 || target.sql.charAt(b.first.end)!=' ')
                        throw new SqlProblem("DDL_ADD_COLUMN_FORM_REQUIRED",a.open.start);
                    pair(Rule.DDL_ADD_COLUMN,a.open,new Span(b.first.end,b.firstColumn));
                } else drop(Rule.DDL_ADD_COLUMN,a.open);
                drop(Rule.DDL_ADD_COLUMN,a.close);
            } else {
                pair(Rule.DDL_ADD_COLUMN,a.open,b.open);
                pair(Rule.DDL_ADD_COLUMN,a.close,b.close);
            }
        }
        for (int i=0;i<a.actions.size();i++) {
            Span x=a.actions.get(i),y=b.actions.get(i);
            if (x.start!=x.end && y.start==y.end) drop(Rule.DDL_ADD_COLUMN,x);
            if (x.start==x.end && y.start!=y.end) {
                if (!target.sql.startsWith(a.first.in(source.sql)+" ",y.start))
                    throw new SqlProblem("DDL_ADD_COLUMN_FORM_REQUIRED",x.start);
                pair(Rule.DDL_ADD_COLUMN,x,new Span(y.start,y.end+1));
            }
        }
    }

    private void field(Definition.Field a,Definition.Field b,List<String> primary) throws SqlProblem {
        String original=a.typeSpan.in(source.sql);
        Dialect db=target.dialect;
        if (a.type.binaryCapacity()) {
            if (!a.type.unpaddedBytes(source.profile) || !b.type.unpaddedBytes(target.profile) ||
                    !a.type.sameDomain(b.type) || !original.equals(b.typeSpan.in(target.sql)))
                throw new SqlProblem("DDL_BINARY_STORAGE_REQUIRED",a.typeSpan.start);
        } else if (a.type.integer!=null?IntegerType.column(db,original)!=a.type.integer:!db.decimalCast(original)) {
            String word=a.type.integer!=null?a.type.integer.columnSpelling(db):db.decimalCast;
            if (word==null) throw new SqlProblem("DDL_INTEGER_DOMAIN_REQUIRED",a.typeSpan.start);
            if (original.equals(original.toLowerCase(Locale.ROOT))) word=word.toLowerCase(Locale.ROOT);
            if (!b.typeSpan.in(target.sql).equals(word)) throw new SqlProblem("DDL_COLUMN_TYPE_REQUIRED",a.typeSpan.start);
            pair(Rule.DDL_TYPE,a.typeSpan,b.typeSpan);
        }
        if (!a.type.binaryCapacity() && a.type.integer==null) {
            if (db==Dialect.POSTGRESQL) {
                if (!b.finite || b.guard.start==b.guard.end ||
                        !b.guard.in(target.sql).equals(" CHECK (\""+a.name.replace("\"","\"\"")+"\" <= "+Definition.maximum(a.type)+")"))
                    throw new SqlProblem("DDL_NUMERIC_FINITE_DOMAIN_REQUIRED",a.typeSpan.start);
                pair(Rule.DDL_FINITE,a.guard,b.guard);
            } else if (a.guard.start!=a.guard.end) drop(Rule.DDL_FINITE,a.guard);
        }
        if (db==Dialect.SQLSERVER && !a.required && !a.explicitNull && !primary.contains(a.name)) {
            int at=b.nullableAnchor.start;
            if (!b.explicitNull || !target.sql.startsWith(" NULL",at))
                throw new SqlProblem("DDL_COLUMN_CONSTRAINT_REQUIRED",a.typeSpan.start);
            pair(Rule.DDL_NULLABILITY,a.nullableAnchor,new Span(at,at+5));
        }
    }

    private void connector(Span original,Span candidate,String word) throws SqlProblem {
        boolean omitted=original.start==original.end;
        if (omitted && target.dialect!=Dialect.POSTGRESQL) {
            String expected=Character.isLowerCase(source.sql.charAt(original.start-1))?word.toLowerCase(Locale.ROOT):word;
            if (candidate.start==0 || target.sql.charAt(candidate.start-1)!=' ' ||
                    !candidate.in(target.sql).equals(expected))
                throw new SqlProblem("SEQUENCE_CLAUSE_REQUIRED",original.start);
            pair(Rule.DDL_SEQUENCE,original,new Span(candidate.start-1,candidate.end));
        } else if (!original.in(source.sql).equals(candidate.in(target.sql)))
            throw new SqlProblem("SEQUENCE_CLAUSE_REQUIRED",original.start);
    }

    private void compactClause(Span original,Span candidate,String spelling) throws SqlProblem {
        Span[] parts=new SqlCursor(source).tokenPair(original);
        if (parts[1].start==parts[0].end+1 && source.sql.charAt(parts[0].end)==' ') {
            if (spelling.isEmpty()) drop(Rule.DDL_SEQUENCE,original);
            else word(Rule.DDL_SEQUENCE,original,candidate,spelling);
            return;
        }
        if (spelling.isEmpty()) drop(Rule.DDL_SEQUENCE,parts[0]);
        else word(Rule.DDL_SEQUENCE,parts[0],candidate,spelling);
        drop(Rule.DDL_SEQUENCE,parts[1]);
    }

    private void sequence(SequenceDefinition a,SequenceDefinition b) throws SqlProblem {
        Dialect db=target.dialect;
        boolean spaced=db==Dialect.POSTGRESQL || db==Dialect.SQLSERVER;
        connector(a.with,b.with,"WITH");
        connector(a.by,b.by,"BY");
        if (a.type!=null && !spaced) compactClause(a.type,null,"");
        String cache=db==Dialect.POSTGRESQL?"CACHE 1":db==Dialect.SQLSERVER?"NO CACHE":"NOCACHE";
        if (a.cache!=null && spaced && (source.dialect==Dialect.POSTGRESQL || source.dialect==Dialect.SQLSERVER)) {
            if (b.cache==null) throw new SqlProblem("SEQUENCE_ALLOCATION_EVIDENCE_REQUIRED",a.cache.start);
            Span[] old=new SqlCursor(source).tokenPair(a.cache),next=new SqlCursor(target).tokenPair(b.cache);
            int split=cache.indexOf(' ');
            String rendered=Character.isLowerCase(source.sql.charAt(a.cache.start))?cache.toLowerCase(Locale.ROOT):cache;
            if (!next[0].in(target.sql).equals(rendered.substring(0,split)) ||
                    !next[1].in(target.sql).equals(rendered.substring(split+1)) ||
                    !source.sql.substring(old[0].end,old[1].start).equals(target.sql.substring(next[0].end,next[1].start)))
                throw new SqlProblem("SEQUENCE_CLAUSE_TRIVIA_REQUIRED",a.cache.start);
            for (int i=0;i<old.length;i++) pair(Rule.DDL_SEQUENCE,old[i],next[i]);
        } else if (a.cache!=null && !spaced && (source.dialect==Dialect.POSTGRESQL || source.dialect==Dialect.SQLSERVER))
            compactClause(a.cache,b.cache,cache);
        else if (a.cache!=null) word(Rule.DDL_SEQUENCE,a.cache,b.cache,cache);
        else if (db!=Dialect.POSTGRESQL) {
            if (b.cache==null || b.cache.start==0 || target.sql.charAt(b.cache.start-1)!=' ' ||
                    !b.cache.in(target.sql).equals(cache)) throw new SqlProblem("SEQUENCE_ALLOCATION_EVIDENCE_REQUIRED",a.end.start);
            pair(Rule.DDL_SEQUENCE,a.end,new Span(b.cache.start-1,b.cache.end));
        }
        if (a.cycle!=null && !a.cycles) {
            if (!spaced && (source.dialect==Dialect.POSTGRESQL || source.dialect==Dialect.SQLSERVER))
                compactClause(a.cycle,b.cycle,"NOCYCLE");
            else word(Rule.DDL_SEQUENCE,a.cycle,b.cycle,spaced?"NO CYCLE":"NOCYCLE");
        }
    }

    private void word(Rule rule,Span x,Span y,String word) throws SqlProblem {
        String old=x.in(source.sql);
        if (y==null) throw new SqlProblem("PATCH_RULE_SCOPE_MISMATCH",x.start);
        if (old.equals(y.in(target.sql))) return;
        if (!old.isEmpty() && Character.isLowerCase(old.charAt(0))) word=word.toLowerCase(Locale.ROOT);
        if (!y.in(target.sql).equals(word)) throw new SqlProblem("PATCH_RULE_SCOPE_MISMATCH",x.start);
        pair(rule,x,y);
    }

    private void drop(Rule rule,Span original) throws SqlProblem {
        if (required.put(original,rule)!=null) throw new SqlProblem("PATCH_RULE_SCOPE_MISMATCH",original.start);
    }

    private void pair(Rule rule,Span x,Span y) throws SqlProblem {
        if (x.in(source.sql).equals(y.in(target.sql))) return;
        drop(rule,x);
        destination.put(x,y);
    }

    boolean consumes(String id,Span range,Span changed) {
        Rule rule=required.remove(range);
        if (rule==null || !rule.id.equals(id)) return false;
        Span y=destination.remove(range);
        return y==null?changed.start==changed.end:y.equals(changed);
    }

    boolean isEmpty() { return required.isEmpty(); }
}
