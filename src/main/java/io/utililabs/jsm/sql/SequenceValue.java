package io.utililabs.jsm.sql;

import io.utililabs.jsm.source.Span;
import io.utililabs.jsm.source.TextEdit;
import java.sql.JDBCType;
import java.util.*;
import net.sf.jsqlparser.expression.*;
import net.sf.jsqlparser.schema.Column;

/** One evaluation of a schema-qualified, nontransactional sequence generator. */
final class SequenceValue implements TypedValue {
    enum Syntax { PSEUDOCOLUMN, NEXT_VALUE_FOR, REGCLASS }
    final Span range,literal;
    private final Syntax syntax;
    private final List<String> identity;
    private final SequenceDefinition generator;
    private final SqlType domain;
    final boolean current;

    /** Owned by one uninterrupted script. Only a verified allocation establishes a session value. */
    static final class Session {
        private final Map<List<String>,SequenceDefinition> initialized=new HashMap<>();
        // A script may consume identity values without proving that it owns
        // the session needed for CURRVAL. Clearing session state cannot refund
        // values already allocated by preceding statements.
        private final boolean ownsSession;
        private final Map<List<String>,Long> allocations=new HashMap<>();
        // Indices refer to published script items, not tokens or line numbers.
        // Identity allocation order survives loss of the CURRVAL session.
        private final Map<List<String>,Integer> issuedBy=new HashMap<>(),allocatedBy=new HashMap<>();
        private int statement=-1;
        private Set<Integer> dependencies=Collections.emptySet();

        void beginStatement(int index) {
            statement=index;
            dependencies=Collections.emptySet();
        }

        private void dependsOn(Integer owner) {
            if (owner==null || owner<0 || owner>=statement) return;
            if (dependencies.isEmpty()) dependencies=new LinkedHashSet<>();
            dependencies.add(owner);
        }

        Set<Integer> dependencies() {
            return dependencies.isEmpty()?Collections.emptySet():Collections.unmodifiableSet(dependencies);
        }

        private DialectProfile source,target;

        Session() { this(true); }
        Session(boolean ownsSession) { this.ownsSession=ownsSession; }

        // Collect every producer before lowering a single call. A failure
        // in the first current-value lookup must not hide later dependencies.
        void observeInputs(QueryContract contract) {
            for (SequenceValue call:contract.sequenceCalls.values())
                dependsOn(issuedBy.get(call.identity));
            Mutation write=contract.mutation;
            if (write!=null && write.kind==Mutation.Kind.INSERT && write.effects.identity!=null)
                dependsOn(allocatedBy.get(write.table.name));
        }

        void allocate(QueryContract original,QueryContract candidate) throws SqlProblem {
            Mutation left=original==null?null:original.mutation;
            if (left==null || left.kind!=Mutation.Kind.INSERT || left.effects.identity==null) return;
            Mutation right=candidate==null?null:candidate.mutation;
            if (right==null || right.kind!=Mutation.Kind.INSERT || right.effects.identity==null ||
                    !left.table.name.equals(right.table.name) || left.values.size()!=right.values.size())
                throw new SqlProblem("DML_IDENTITY_ALLOCATION_CHANGED",left.start);
            long prior=allocations.getOrDefault(right.table.name,0L);
            if (prior>Long.MAX_VALUE-left.values.size()) throw new SqlProblem("DML_IDENTITY_RANGE_REQUIRED",left.start);
            long total=prior+left.values.size();
            if (prior!=0) {
                left.effects.identity.requireRange(left.table,total,left.start);
                right.effects.identity.requireRange(right.table,total,left.start);
            }
            allocations.put(right.table.name,total);
            if (statement>=0) allocatedBy.put(right.table.name,statement);
        }

        void clear() {
            initialized.clear();
            issuedBy.clear();
            source=null;
            target=null;
        }

        boolean matches(DialectProfile from,DialectProfile to) {
            return source!=null && source.sameParsingContext(from) && target.sameParsingContext(to);
        }

        void accept(QueryContract contract,DialectProfile from,DialectProfile to) {
            if (!ownsSession) return;
            if (!matches(from,to)) clear();
            if (contract==null) return;
            if (contract.sequenceCalls.isEmpty() && !contract.closedRead()) clear();
            for (SequenceValue value:contract.sequenceCalls.values()) {
                if (value.current) continue;
                source=from;
                target=to;
                initialized.put(value.identity,value.generator);
                if (statement>=0) issuedBy.put(value.identity,statement);
            }
        }
    }

    private SequenceValue(Reference reference,SequenceDefinition generator,SqlType domain) throws SqlProblem {
        this.identity=reference.identity; this.generator=generator; this.domain=domain;
        current=reference.current;
        this.syntax=reference.syntax; this.range=reference.range; this.literal=reference.literal;
        if (!bounds(0).fits(domain))
            throw new SqlProblem("SEQUENCE_RETURN_DOMAIN_REQUIRED",range.start);
    }

    static Syntax syntax(Expression expression,Dialect db) {
        if (db.has(Dialect.Feature.SEQUENCE_PSEUDOCOLUMN) && expression instanceof Column) {
            Column column=(Column)expression;
            if (column.getTable()!=null && (Token.sameWord("NEXTVAL",column.getColumnName()) ||
                    Token.sameWord("CURRVAL",column.getColumnName()))) return Syntax.PSEUDOCOLUMN;
        }
        if ((db==Dialect.SQLSERVER || db==Dialect.MARIADB) && expression instanceof NextValExpression &&
                ((NextValExpression)expression).isUsingNextValueFor()) return Syntax.NEXT_VALUE_FOR;
        if (db==Dialect.POSTGRESQL && expression instanceof Function) {
            List<String> parts=((Function)expression).getMultipartName();
            String key=FunctionContracts.nativeKey(parts,db);
            if ("NEXTVAL".equals(key) || "CURRVAL".equals(key))
                return Syntax.REGCLASS;
        }
        return null;
    }

    static final class Reference {
        final Syntax syntax;
        final Span range,literal;
        final List<String> identity;
        final boolean current;

        private Reference(Syntax syntax,Span range,Span literal,List<String> identity,boolean current) {
            this.current=current;
            this.syntax=syntax; this.range=range; this.literal=literal; this.identity=identity;
        }

        SequenceValue resolve(SchemaCatalog catalog,SqlType type) throws SqlProblem {
            SequenceDefinition generator=catalog.sequence(identity);
            if (generator==null) throw new SqlProblem("SEQUENCE_DECLARATION_REQUIRED",range.start);
            return new SequenceValue(this,generator,type);
        }
    }

    static Reference read(SqlCursor cursor,Syntax form,Expression expression) throws SqlProblem {
        int start=cursor.position();
        Dialect db=cursor.syntax.dialect;
        SequenceDefinition.requireSupport(cursor.syntax.profile,start);
        Span literal=null;
        boolean current=false;
        List<String> name;
        if (form==Syntax.REGCLASS) {
            Function call=(Function)expression;
            List<String> parts=FunctionContracts.requireName(call,cursor.position());
            if (call.getParameters()==null || call.getParameters().size()!=1 ||
                    !(FunctionContracts.argument(call,0,cursor.position()) instanceof StringValue)) throw cursor.problem("SEQUENCE_QUALIFIED_NAME_REQUIRED");
            String key=FunctionContracts.nativeKey(parts,Dialect.POSTGRESQL);
            current="CURRVAL".equals(key);
            if (!current && !"NEXTVAL".equals(key)) throw cursor.problem("SEQUENCE_QUALIFIED_NAME_REQUIRED");
            cursor.expect(parts.get(0)); cursor.expect(".");
            cursor.expect(parts.get(1)); cursor.expect("(");
            Token token=cursor.take();
            literal=token.span;
            String raw=literal.in(cursor.syntax.sql);
            if (token.kind!=Token.Kind.STRING || raw.length()>1024 || raw.indexOf('\\')>=0 ||
                    !raw.equals("'"+LiteralQuotes.parsed((StringValue)FunctionContracts.argument(call,0,cursor.position()),literal.start)+"'"))
                throw new SqlProblem("SEQUENCE_QUALIFIED_NAME_REQUIRED",literal.start);
            String argument=LiteralQuotes.quotedBody(literal,cursor.syntax.sql,"SEQUENCE_QUALIFIED_NAME_REQUIRED",false,null);
            try {
                List<Token> tokens=new SqlLexer(argument,cursor.syntax.profile,SqlLexer.Templates.NONE)
                        .readExact(3,"SEQUENCE_QUALIFIED_NAME_REQUIRED");
                if (!".".equals(tokens.get(1).span.in(argument)))
                    throw new SqlProblem("SEQUENCE_QUALIFIED_NAME_REQUIRED",0);
                name=Arrays.asList(identifier(tokens.get(0),argument,cursor.syntax.profile),
                        identifier(tokens.get(2),argument,cursor.syntax.profile));
            } catch (SqlProblem problem) { throw problem.atOffset(literal.start); }
            cursor.expect(")");
        } else {
            if (form==Syntax.NEXT_VALUE_FOR) {
                current=db==Dialect.MARIADB && cursor.at("PREVIOUS");
                cursor.expect(current?"PREVIOUS":"NEXT"); cursor.expect("VALUE"); cursor.expect("FOR");
            }
            Token owner=cursor.take(); cursor.expect("."); Token object=cursor.take();
            name=Arrays.asList(identifier(owner,cursor.syntax.sql,cursor.syntax.profile),
                    identifier(object,cursor.syntax.sql,cursor.syntax.profile));
            if (form==Syntax.PSEUDOCOLUMN) {
                cursor.expect(".");
                current=cursor.at("CURRVAL");
                cursor.expect(current?"CURRVAL":"NEXTVAL");
            }
        }
        if (current && !Rule.currentSequence(db)) throw new SqlProblem("SEQUENCE_SESSION_VALUE_REQUIRED",start);
        return new Reference(form,new Span(start,cursor.previousEnd()),literal,name,current);
    }

    private static String identifier(Token token,String source,DialectProfile profile) throws SqlProblem {
        if (token.kind!=Token.Kind.WORD && token.kind!=Token.Kind.IDENTIFIER)
            throw new SqlProblem("SEQUENCE_QUALIFIED_NAME_REQUIRED",token.span.start);
        String name=IdentifierRules.validate(token.span.in(source),profile,IdentifierRules.Position.NAME,token.span.start);
        if (name.indexOf('\\')>=0 || name.chars().anyMatch(Character::isISOControl))
            throw new SqlProblem("SEQUENCE_QUALIFIED_NAME_REQUIRED",token.span.start);
        return name;
    }

    void requireSession(Session session,DialectProfile from,DialectProfile to) throws SqlProblem {
        if (!current) return;
        if (session==null || !session.matches(from,to) || !generator.matches(session.initialized.get(identity)))
            throw new SqlProblem("SEQUENCE_SESSION_VALUE_REQUIRED",range.start);
    }

    TextEdit edit(SqlSyntax source,DialectProfile target,SchemaCatalog targetCatalog,Session session) throws SqlProblem {
        requireSession(session,source.profile,target);
        if (current && !Rule.currentSequence(target.dialect))
            throw new SqlProblem("SEQUENCE_SESSION_VALUE_REQUIRED",range.start);
        SequenceDefinition.requireSupport(target,range.start);
        if (!generator.matches(targetCatalog.sequence(identity)))
            throw new SqlProblem("SEQUENCE_TARGET_DECLARATION_REQUIRED",range.start);
        Dialect db=target.dialect;
        Syntax nativeSyntax=db.has(Dialect.Feature.SEQUENCE_PSEUDOCOLUMN)?Syntax.PSEUDOCOLUMN:db==Dialect.POSTGRESQL?Syntax.REGCLASS:Syntax.NEXT_VALUE_FOR;
        if (source.dialect==db || syntax==Syntax.PSEUDOCOLUMN && nativeSyntax==syntax) return null;
        String qualified=SchemaCatalog.physicalSpelling(identity.get(0),db)+"."+
                SchemaCatalog.physicalSpelling(identity.get(1),db);
        String desired;
        switch (nativeSyntax) {
            case REGCLASS: desired=(current?"pg_catalog.currval(":"pg_catalog.nextval(")+LiteralQuotes.ordinary(qualified)+")"; break;
            case PSEUDOCOLUMN: desired=qualified+(current?".CURRVAL":".NEXTVAL"); break;
            default: desired=(current?"PREVIOUS":"NEXT")+" VALUE FOR "+qualified;
        }
        String old=range.in(source.sql);
        return old.equals(desired)?null:new TextEdit(range,old,desired,current?Rule.SEQUENCE_CURRENT.id:Rule.SEQUENCE_NEXT.id);
    }


    BindContract keyBinding(JDBCType type) throws SqlProblem {
        if (current) throw new SqlProblem("SEQUENCE_SESSION_VALUE_REQUIRED",range.start);
        if (type!=JDBCType.INTEGER && type!=JDBCType.BIGINT && type!=JDBCType.DECIMAL && type!=JDBCType.NUMERIC)
            throw new SqlProblem("SELECT_KEY_RETURN_CONTRACT_REQUIRED",range.start);
        return BindContract.key(type,domain,bounds(type==JDBCType.INTEGER || type==JDBCType.BIGINT?0:domain.scale),range.start);
    }

    @Override public NumericRange numericRange() { return bounds(domain.scale); }

    private NumericRange bounds(int scale) {
        return new NumericRange(java.math.BigDecimal.valueOf(generator.min),
                java.math.BigDecimal.valueOf(generator.max),scale);
    }

    @Override public SqlType type() { return domain; }
    @Override public Nullability nullability() { return Nullability.NOT_NULL; }
    @Override public boolean sameValue(TypedValue other) {
        if (!(other instanceof SequenceValue)) return false;
        SequenceValue value=(SequenceValue)other;
        return current==value.current && identity.equals(value.identity) && generator.matches(value.generator) && domain.sameNumericDomain(value.domain);
    }
}
