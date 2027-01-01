package io.utililabs.jsm.sql;

import io.utililabs.jsm.source.Span;
import io.utililabs.jsm.source.TextEdit;
import java.util.*;
import net.sf.jsqlparser.expression.*;

/** Exact byte alternatives with one verified result width and an unchanged input marker. */
final class BinaryValue implements TypedValue {
    private final byte[][] alternatives;
    private final Set<Key> domain;
    private final int ordinal,width;
    private final Nullability nullable;
    final Span name,prefix,suffix;
    final Span hexadecimalOption;

    private BinaryValue(byte[][] alternatives,int ordinal,int width,boolean nullable,Span name,Span prefix,
                        Span suffix,Span hexadecimalOption) {
        this.alternatives=alternatives;
        this.domain=domainOf(alternatives);
        this.ordinal=ordinal;
        this.width=width;
        this.nullable=nullable?Nullability.NULLABLE:Nullability.NOT_NULL;
        this.name=name; this.prefix=prefix; this.suffix=suffix; this.hexadecimalOption=hexadecimalOption;
    }

    private static String spelling(Dialect db) {
        switch (db) {
            case POSTGRESQL: return "pg_catalog.decode";
            case SQLSERVER: return "CONVERT";
            case MYSQL: case MARIADB: return "UNHEX";
            default: return "HEXTORAW";
        }
    }

    static boolean recognizes(Function call,Dialect db) {
        List<String> name=FunctionContracts.nameParts(call);
        if (!Token.sameWord(spelling(db),FunctionContracts.nativeName(name,db))) return false;
        if (db!=Dialect.SQLSERVER) return true;
        if (call.getParameters()==null || call.getParameters().isEmpty()) return false;
        Object type=((List<?>)call.getParameters()).get(0);
        return type instanceof Function && type!=call && FunctionContracts.simple((Function)type,"VARBINARY");
    }

    static BinaryValue read(Function call,ExpressionReader reader,SchemaCatalog schema) throws SqlProblem {
        SqlCursor cursor=reader.cursor;
        Dialect db=cursor.syntax.dialect;
        int arity=db==Dialect.SQLSERVER?3:db==Dialect.POSTGRESQL?2:1;
        List<Expression> args=FunctionContracts.arguments(call,arity,arity,cursor.position(),"BINARY_FORM_REQUIRED");
        Span name=reader.functionName(call,cursor.position());
        reader.requireTextCallBoundary(name);
        int prefixStart=cursor.position(),length=0;
        int i=0;
        if (db==Dialect.SQLSERVER) {
            Function type=SqlSyntax.astAt(args,i++,Function.class,cursor.position());
            if (type==call || !FunctionContracts.simple(type,"VARBINARY"))
                throw cursor.problem("AST_EXPRESSION_INCOMPLETE");
            if (type.getParameters()==null || type.getParameters().size()!=1)
                throw cursor.problem("BINARY_WIDTH_REQUIRED");
            Expression width=SqlSyntax.astAt(type.getParameters(),0,Expression.class,cursor.position());
            cursor.expect("VARBINARY"); cursor.expect("(");
            length=cursor.positiveInteger(cursor.take(),width,3,"BINARY_WIDTH_REQUIRED");
            cursor.expect(")"); cursor.expect(",");
        }
        Span prefix=new Span(prefixStart,cursor.position());
        Expression operand=args.get(i++);
        int at=cursor.position(),ordinal=0;
        List<String> inputs;
        if (operand instanceof JdbcParameter) {
            ordinal=cursor.bindOrdinal((JdbcParameter)operand);
            inputs=reader.consumeTextBind(ordinal,QueryContract.ArgumentRole.BINARY_INPUT).textAlternatives("BINARY_BIND_DOMAIN_REQUIRED",at);
        } else {
            if (!(operand instanceof StringValue)) throw cursor.problem("BINARY_LITERAL_REQUIRED");
            Token literal=cursor.take();
            String hex=LiteralQuotes.parsed((StringValue)operand,at);
            if (literal.kind!=Token.Kind.STRING || !literal.span.in(cursor.syntax.sql).equals("'"+hex+"'"))
                throw new SqlProblem("BINARY_HEX_DIGITS_REQUIRED",at);
            inputs=Collections.singletonList(hex);
        }
        byte[][] values=new byte[inputs.size()][];
        int width=0;
        boolean nullable=false;
        for (int k=0;k<inputs.size();k++) {
            String hex=inputs.get(k);
            if (hex==null) { nullable=true; continue; }
            values[k]=decode(hex,at);
            int size=values[k].length;
            if (width!=0 && width!=size || db==Dialect.SQLSERVER && size!=length)
                throw new SqlProblem("BINARY_WIDTH_REQUIRED",prefix.start);
            width=size;
        }
        if (width==0) throw new SqlProblem("BINARY_BIND_DOMAIN_REQUIRED",at);
        int suffixStart=cursor.previousEnd();
        Span option=null;
        if (db==Dialect.SQLSERVER) {
            cursor.expect(",");
            Token style=cursor.take();
            if (cursor.positiveInteger(style,args.get(i),1,"BINARY_STYLE_REQUIRED")!=2)
                throw new SqlProblem("BINARY_STYLE_REQUIRED",style.span.start);
        } else if (db==Dialect.POSTGRESQL) {
            cursor.expect(",");
            Token encoding=cursor.take();
            if (!(args.get(i) instanceof StringValue) ||
                    !"hex".equals(LiteralQuotes.parsed((StringValue)args.get(i),encoding.span.start)) ||
                    encoding.kind!=Token.Kind.STRING || !"'hex'".equals(encoding.span.in(cursor.syntax.sql)))
                throw new SqlProblem("BINARY_STYLE_REQUIRED",encoding.span.start);
            option=encoding.span;
        }
        Span suffix=new Span(suffixStart,cursor.previousEnd());
        cursor.expect(")");
        List<SqlType> types=db==Dialect.SQLSERVER?Arrays.asList(SqlType.binary(length),SqlType.text(),SqlType.signed(IntegerType.INTEGER)):
                db==Dialect.POSTGRESQL?Arrays.asList(SqlType.text(),SqlType.text()):Collections.singletonList(SqlType.text());
        schema.requireBuiltin(call,db,types,name.start);
        return new BinaryValue(values,ordinal,width,nullable,name,prefix,suffix,option);
    }

    List<TextEdit> edits(SqlSyntax sql,Dialect target) {
        if (sql.dialect==target) return Collections.emptyList();
        List<TextEdit> edits=new ArrayList<>();
        String desired=spelling(target);
        String original=name.in(sql.sql);
        if (original.equals(original.toLowerCase(Locale.ROOT))) desired=desired.toLowerCase(Locale.ROOT);
        if (!Token.sameWord(original,desired)) edits.add(new TextEdit(name,original,desired,Rule.BINARY_HEX.id));
        if ((sql.dialect==Dialect.SQLSERVER)!=(target==Dialect.SQLSERVER))
            edits.add(new TextEdit(prefix,prefix.in(sql.sql),target==Dialect.SQLSERVER?"VARBINARY("+width+"), ":"",Rule.BINARY_HEX.id));
        if (sql.dialect==Dialect.SQLSERVER || sql.dialect==Dialect.POSTGRESQL || target==Dialect.SQLSERVER || target==Dialect.POSTGRESQL)
            edits.add(new TextEdit(suffix,suffix.in(sql.sql),target==Dialect.SQLSERVER?", 2":target==Dialect.POSTGRESQL?", 'hex'":"",
                    Rule.BINARY_HEX.id));
        return edits;
    }

    private static byte[] decode(String hex,int at) throws SqlProblem {
        if (hex.length()<2 || hex.length()>512 || hex.length()%2!=0 || !hex.matches("[0-9A-Fa-f]+"))
            throw new SqlProblem("BINARY_HEX_DIGITS_REQUIRED",at);
        byte[] bytes=new byte[hex.length()/2];
        for (int i=0;i<bytes.length;i++)
            bytes[i]=(byte)((Character.digit(hex.charAt(i*2),16)<<4) | Character.digit(hex.charAt(i*2+1),16));
        return bytes;
    }

    static BinaryValue storedLiteral(Dialect db,String sql,String hex) throws SqlProblem {
        byte[] bytes=decode(hex,0);
        if (!(db==Dialect.MYSQL || db==Dialect.MARIADB || db==Dialect.SQLSERVER) ||
                !sql.matches("0x[0-9a-fA-F]+") || !sql.substring(2).equalsIgnoreCase(hex))
            throw new SqlProblem("BINARY_LITERAL_REQUIRED",0);
        Span literal=new Span(0,sql.length());
        return new BinaryValue(new byte[][]{bytes},0,bytes.length,false,literal,null,null,null);
    }

    // Nullability is tracked separately. Empty evidence means the finite domain
    // was not established. Never infer a value from a storage capacity.
    static final class Key {
        private final byte[] payload;
        private Key(byte[] payload) { this.payload=payload; }
        byte[] copy() { return payload.clone(); }
        @Override public boolean equals(Object other) {
            return other instanceof Key && Arrays.equals(payload,((Key)other).payload);
        }
        @Override public int hashCode() { return Arrays.hashCode(payload); }
    }

    @Override public Set<Key> binaryDomain() { return domain; }

    private static Set<Key> domainOf(byte[][] alternatives) {
        if (alternatives.length>64) return Collections.emptySet();
        if (alternatives.length==1 && alternatives[0]!=null) return Collections.singleton(new Key(alternatives[0]));
        Set<Key> values=new HashSet<>();
        for (byte[] bytes:alternatives)
            if (bytes!=null) values.add(new Key(bytes));
        return Collections.unmodifiableSet(values);
    }

    byte[] bytes() throws SqlProblem {
        if (alternatives.length!=1 || alternatives[0]==null)
            throw new SqlProblem("BINARY_EXECUTION_INPUT_REQUIRED",name.start);
        return alternatives[0].clone();
    }
    @Override public boolean safeToRepeat() { return ordinal==0; }
    @Override public String operationEvidence() { return "HEX_DECODE"; }
    @Override public SqlType type() { return SqlType.binary(width); }
    @Override public Nullability nullability() { return nullable; }
    @Override public boolean sameValue(TypedValue other) {
        if (!(other instanceof BinaryValue)) return false;
        BinaryValue target=(BinaryValue)other;
        return ordinal==target.ordinal && width==target.width && nullable==target.nullable &&
                Arrays.deepEquals(alternatives,target.alternatives);
    }
}
