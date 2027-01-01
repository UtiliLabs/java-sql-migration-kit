package io.utililabs.jsm.sql;

import io.utililabs.jsm.source.Span;
import io.utililabs.jsm.source.TextEdit;
import java.util.*;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.statement.select.SelectItem;
import net.sf.jsqlparser.statement.OutputClause;
import net.sf.jsqlparser.statement.ReturningClause;

/** The row image, ordered columns and labels returned by a mutation. */
final class DmlResult {
    static final class Field {
        final String column,label;
        final SchemaCatalog.Field domain;
        final Span qualifier,name,alias;
        final IdentifierRules.Position aliasPosition;

        Field(String column,String label,SchemaCatalog.Field domain,Span qualifier,Span name,Span alias,
              IdentifierRules.Position aliasPosition) {
            this.aliasPosition=aliasPosition;
            this.column=column; this.label=label; this.qualifier=qualifier; this.name=name; this.alias=alias;
            this.domain=domain;
        }
    }

    final boolean before,output;
    final Span keyword,clause;
    final int preceding,outputAnchor;
    final List<Field> fields;

    private DmlResult(boolean before,boolean output,Span keyword,Span clause,int preceding,int outputAnchor,List<Field> fields) {
        this.before=before; this.output=output; this.keyword=keyword; this.clause=clause;
        this.preceding=preceding; this.outputAnchor=outputAnchor; this.fields=fields;
    }

    static DmlResult read(OutputClause output,ReturningClause returning,QueryReader reader,SchemaCatalog.Relation table,
                          Mutation.Kind kind,int anchor) throws SqlProblem {
        SqlCursor cursor=reader.cursor;
        boolean outputForm=cursor.at("OUTPUT");
        if (!outputForm && output==null && returning==null) return null;
        if (outputForm && returning!=null || output!=null && (!outputForm || output.getOutputTable()!=null ||
                        output.getTableVariable()!=null || output.getColumnList()!=null && !output.getColumnList().isEmpty()) ||
                !outputForm && returning.getDataItems()!=null && !returning.getDataItems().isEmpty())
            throw cursor.problem("DML_RETURNING_DESTINATION_REQUIRED");
        cursor.syntax.observe(outputForm?SqlPlan.Feature.OUTPUT:SqlPlan.Feature.RETURNING);
        requireSupport(cursor.syntax.profile,kind,outputForm,cursor.position());
        int preceding=cursor.previousEnd();
        Span keyword=cursor.expect(outputForm?"OUTPUT":"RETURNING").span;
        boolean before=kind==Mutation.Kind.DELETE;
        // INSERT/DELETE OUTPUT may be omitted from the parser view. When
        // present, the parser and lossless cursor must agree on every slot.
        List<?> parsed=output==null?returning:output.getSelectItemList();
        if (output!=null && parsed==null) throw cursor.problem("AST_EXPRESSION_INCOMPLETE");
        // Keep malformed slots until astAt can report the corresponding
        // physical column instead of the first RETURNING expression.
        if (parsed!=null) parsed=SqlSyntax.astCells(parsed,cursor.position());
        List<Field> fields=new ArrayList<>();
        Set<String> labels=new HashSet<>();
        do {
            if (!fields.isEmpty()) cursor.expect(",");
            Span qualifier=null;
            if (outputForm) {
                String image=before?"DELETED":"INSERTED";
                if (!cursor.at(image)) throw cursor.problem("DML_RETURNING_ROW_IMAGE_REQUIRED");
                int from=cursor.expect(image).span.start;
                qualifier=new Span(from,cursor.expect(".").span.end);
            }
            Span name=identifierToken(cursor,outputForm?IdentifierRules.Position.AFTER_DOT:IdentifierRules.Position.NAME);
            String key=SchemaCatalog.identifier(name.in(cursor.syntax.sql),cursor.syntax.dialect);
            SchemaCatalog.Field domain=table.fields.get(key);
            if (domain==null) throw new SqlProblem("DML_RETURNING_COLUMNS_REQUIRED",name.start);
            Span alias=null;
            String label=key;
            SelectItem<?> item=parsed==null?null:SqlSyntax.astAt(parsed,fields.size(),SelectItem.class,name.start);
            boolean as=cursor.at("AS");
            IdentifierRules.Position position=as?IdentifierRules.Position.AS_LABEL:IdentifierRules.Position.LABEL;
            if (as || (item!=null?item.getAlias()!=null:bareOutputAlias(cursor))) {
                if (as) cursor.take();
                alias=identifierToken(cursor,position);
                label=SchemaCatalog.identifier(alias.in(cursor.syntax.sql),cursor.syntax.dialect);
            }
            if (label.isEmpty() || !labels.add(label)) throw cursor.problem("DML_RETURNING_LABEL_REQUIRED");
            IdentifierRules.requireLabel(label,cursor.syntax.profile,alias==null?name.start:alias.start);
            if (item!=null) {
                Column column=SqlSyntax.astPart(item.getExpression(),Column.class,name.start);
                Dialect dialect=cursor.syntax.dialect;
                if (!key.equals(SchemaCatalog.identifier(column.getColumnName(),dialect)) ||
                        (alias==null)!=(item.getAlias()==null))
                    throw new SqlProblem("DML_RETURNING_COLUMNS_REQUIRED",name.start);
                if (alias!=null) {
                    String spelling=item.getAlias().getName();
                    if (spelling==null || spelling.isEmpty()) throw new SqlProblem("AST_EXPRESSION_INCOMPLETE",alias.start);
                    if (item.getAlias().isUseAs()!=as || !label.equals(SchemaCatalog.identifier(spelling,dialect)))
                        throw new SqlProblem("DML_RETURNING_LABEL_REQUIRED",alias.start);
                }
            }
            fields.add(new Field(reader.mappings.column(table.name,key),label,domain,qualifier,name,alias,position));
        } while (cursor.at(","));
        if (cursor.at("INTO")) throw cursor.problem("DML_RETURNING_DESTINATION_REQUIRED");
        if (parsed!=null && parsed.size()!=fields.size()) throw cursor.problem("DML_RETURNING_COLUMNS_REQUIRED");
        return new DmlResult(before,outputForm,keyword,new Span(keyword.start,cursor.previousEnd()),preceding,anchor,fields);
    }

    // SQL Server OUTPUT may be blanked in the parser view. Never consume the
    // next clause, destination or statement as a bare column alias.
    private static boolean bareOutputAlias(SqlCursor cursor) {
        if (cursor.finished()) return false;
        Token token=cursor.syntax.active.get(cursor.index());
        if (token.kind==Token.Kind.IDENTIFIER) return true;
        return token.kind==Token.Kind.WORD && !cursor.at("INTO") && !cursor.at("VALUES") &&
                !cursor.at("SELECT") && !cursor.at("DEFAULT") && !cursor.at("WHERE") &&
                !cursor.at("FROM") && !cursor.at("OPTION") && !cursor.at("WITH");
    }

    private static Span identifierToken(SqlCursor cursor,IdentifierRules.Position position) throws SqlProblem {
        Token token=cursor.take();
        if (token.kind!=Token.Kind.WORD && token.kind!=Token.Kind.IDENTIFIER)
            throw new SqlProblem("DML_RETURNING_COLUMNS_REQUIRED",token.span.start);
        IdentifierRules.validate(token.span.in(cursor.syntax.sql),cursor.syntax.profile,position,token.span.start);
        return token.span;
    }

    private static void requireSupport(DialectProfile profile,Mutation.Kind kind,boolean output,int at) throws SqlProblem {
        DialectGrammar.Production form=output?DialectGrammar.Production.OUTPUT:DialectGrammar.Production.RETURNING;
        if (!form.accepts(profile) || profile.dialect==Dialect.MARIADB && kind==Mutation.Kind.UPDATE) throw new SqlProblem("DML_RETURNING_TARGET_FORM_REQUIRED",at);
    }

    String evidence(String profile) {
        StringBuilder detail=new StringBuilder(profile).append(before?" BEFORE ROW":" AFTER ROW");
        if (fields.size()>16) return detail.append(" COLUMNS ").append(fields.size()).toString();
        for (int i=0;i<fields.size();i++) {
            SchemaCatalog.Field domain=fields.get(i).domain;
            detail.append(" COLUMN ").append(i+1).append(" -> ").append(SqlType.evidence(domain.type))
                    .append(' ').append(domain.nullability);
        }
        return detail.toString();
    }

    void verify(DmlResult other) throws SqlProblem {
        String code="DML_RETURNING_CONTRACT_CHANGED";
        if (other==null) throw new SqlProblem(code,keyword.start,"MISSING","RETURN ROW");
        if (before!=other.before) throw new SqlProblem(code,keyword.start,"ROW_IMAGE",
                before?"BEFORE → AFTER":"AFTER → BEFORE");
        if (fields.size()!=other.fields.size())
            throw Mutation.cardinality(code,other.fields.size()<fields.size()?fields.get(other.fields.size()).name.start:keyword.start,
                    "RETURN COLUMN",fields.size(),other.fields.size());
        for (int i=0;i<fields.size();i++) {
            Field left=fields.get(i),right=other.fields.get(i);
            String reason=!Objects.equals(left.column,right.column)?"ORIGIN":
                    !Objects.equals(left.label,right.label)?"LABEL":
                    left.domain==null || !left.domain.sameDomain(right.domain)?"DOMAIN":null;
            if (reason!=null) {
                Span anchor=left.alias!=null && reason.equals("LABEL")?left.alias:left.name;
                throw new SqlProblem(code,anchor==null?keyword.start:anchor.start,reason,
                        "RETURN COLUMN "+(i+1)+" "+reason);
            }
        }
    }

    void requireContract(SqlSyntax source,DialectProfile target,Mutation.Kind kind,SchemaCatalog.WriteContract from,
                         SchemaCatalog.WriteContract to) throws SqlProblem {
        boolean targetOutput=target.dialect==Dialect.SQLSERVER;
        requireSupport(target,kind,targetOutput,keyword.start);
        if (output!=targetOutput && (from==null || !from.successfulRowsOnly || to==null || !to.successfulRowsOnly))
            throw new SqlProblem("DML_RETURNING_SUCCESSFUL_RESULT_REQUIRED",keyword.start);
        if (kind!=Mutation.Kind.INSERT && source.dialect!=target.dialect &&
                (source.dialect==Dialect.POSTGRESQL || target.dialect==Dialect.POSTGRESQL))
            for (Field field:fields) if (field.domain.type.integer==null && field.domain.type.family!=SqlType.Family.LOGICAL &&
                    (source.dialect!=Dialect.POSTGRESQL || !field.domain.finite))
                throw new SqlProblem("DML_RETURNING_FINITE_DOMAIN_REQUIRED",field.name.start);
    }

    List<TextEdit> edits(SqlSyntax source,DialectProfile target,Mutation.Kind kind,SchemaCatalog.WriteContract from,
                         SchemaCatalog.WriteContract to) throws SqlProblem {
        requireContract(source,target,kind,from,to);
        boolean targetOutput=target.dialect==Dialect.SQLSERVER;
        List<TextEdit> pieces=new ArrayList<>();
        if (output!=targetOutput) {
            String nativeKeyword=targetOutput?"OUTPUT":"RETURNING";
            add(source,pieces,keyword,Token.styleKeywords(keyword.in(source.sql),nativeKeyword));
        }
        for (Field field:fields) {
            IdentifierRules.requireLabel(field.label,target,field.alias==null?field.name.start:field.alias.start);
            String name=SchemaCatalog.identifierSpelling(field.name.in(source.sql),field.column,target.dialect,target,
                    targetOutput?IdentifierRules.Position.AFTER_DOT:IdentifierRules.Position.NAME);
            if (!output && targetOutput) name=(before?"DELETED.":"INSERTED.")+name;
            if (field.alias==null && !field.column.equals(field.label))
                name+=" AS "+SchemaCatalog.quoteIdentifier(field.label,target.dialect);
            if (output && !targetOutput) add(source,pieces,field.qualifier,"");
            add(source,pieces,field.name,name);
            if (field.alias!=null)
                add(source,pieces,field.alias,SchemaCatalog.identifierSpelling(field.alias.in(source.sql),field.label,
                        target.dialect,target,field.aliasPosition));
        }
        if (output==targetOutput) return pieces;
        int tail=tail(source);
        if (targetOutput && outputAnchor==preceding || !targetOutput && tail==clause.end) return pieces;
        StringBuilder text=new StringBuilder(" ");
        int next=clause.start;
        for (TextEdit edit:pieces) {
            text.append(source.sql,next,edit.range.start).append(edit.replacement);
            next=edit.range.end;
        }
        text.append(source.sql,next,clause.end);
        int start=clause.start==preceding+1 && source.sql.charAt(preceding)==' '?preceding:clause.start;
        Span removed=new Span(start,clause.end);
        int anchor=targetOutput?outputAnchor:tail;
        return Arrays.asList(new TextEdit(removed,removed.in(source.sql),"",Rule.DML_RETURN_ROWS.id),
                new TextEdit(new Span(anchor,anchor),"",text.toString(),Rule.DML_RETURN_ROWS.id));
    }

    static int tail(SqlSyntax sql) throws SqlProblem {
        int last=sql.active.size()-1;
        if (last>=0 && sql.is(sql.active.get(last),";")) last--;
        if (last<0) throw new SqlProblem("QUERY_SOURCE_RANGE_REQUIRED",0);
        return sql.active.get(last).span.end;
    }

    private static void add(SqlSyntax source,List<TextEdit> pieces,Span range,String spelling) {
        String before=range.in(source.sql);
        if (!before.equals(spelling)) pieces.add(new TextEdit(range,before,spelling,Rule.DML_RETURN_ROWS.id));
    }
}
