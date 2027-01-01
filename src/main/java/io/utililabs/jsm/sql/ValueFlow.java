package io.utililabs.jsm.sql;

import java.util.*;
import net.sf.jsqlparser.expression.*;
import net.sf.jsqlparser.expression.operators.relational.*;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.statement.select.OrderByElement;

/** Statement-local definition/use graph. Report paths contain operation names, never literal or parameter text. */
final class ValueFlow {
    static final class Fact {
        final String operation;
        final SqlType type;
        final List<Fact> inputs;
        final String issue;
        final int offset;
        final TemporalFormat.YearBasis inputYear;
        Fact(String operation,SqlType type,List<Fact> inputs,String issue,int offset) {
            this(operation,type,inputs,issue,offset,TemporalFormat.YearBasis.UNKNOWN);
        }
        Fact(String operation,SqlType type,List<Fact> inputs,String issue,int offset,TemporalFormat.YearBasis inputYear) {
            this(operation,type,inputs,issue,offset,inputYear,false);
        }
        Fact(String operation,SqlType type,List<Fact> inputs,String issue,int offset,TemporalFormat.YearBasis inputYear,
             boolean missingText) {
            this.operation=operation; this.type=type; this.inputs=inputs; this.issue=issue; this.offset=offset;
            this.inputYear=inputYear;
            Fact origin=issue.isEmpty()?null:this;
            for (Fact child:inputs) if (child.firstCause!=null) {
                origin=child.firstCause;
                break;
            }
            firstCause=origin;
            Fact symbol="BIND".equals(operation) || "VARIABLE".equals(operation)?this:null;
            Fact incomplete=missingText || "VARIABLE".equals(operation)?this:null;
            Fact concatenation=null;
            for (Fact child:inputs) {
                if (symbol==null) symbol=child.firstSymbol;
                if (incomplete==null) incomplete=child.missingTextInput;
                if (concatenation==null) concatenation=child.boundConcat;
            }
            firstSymbol=symbol;
            missingTextInput=incomplete;
            boundConcat=symbol!=null && ("CONCAT".equals(operation) || "CONCAT_OPERATOR".equals(operation) ||
                    "CONCAT_WS".equals(operation))?this:concatenation;
        }
        private final Fact firstCause,firstSymbol,boundConcat,missingTextInput;
        Fact cause() { return firstCause; }

        // Shared subexpressions follow their first source path, without recursive expansion.
        private Fact find(Fact target,List<String> path,int offset,String... operations) {
            Set<Fact> visited=Collections.newSetFromMap(new IdentityHashMap<Fact,Boolean>());
            Deque<Iterator<Fact>> stack=new ArrayDeque<>();
            Deque<Fact> ancestry=new ArrayDeque<>();
            stack.push(Collections.singletonList(this).iterator());
            while (!stack.isEmpty()) {
                Iterator<Fact> children=stack.peek();
                if (!children.hasNext()) {
                    stack.pop();
                    if (!ancestry.isEmpty()) ancestry.pop();
                    continue;
                }
                Fact node=children.next();
                if (!visited.add(node)) continue;
                boolean found=node==target;
                for (String name:operations) if ((offset<0 || node.offset==offset) && node.operation.equals(name)) { found=true; break; }
                if (found) {
                    if (path!=null) {
                        path.add(node.operation);
                        for (Fact parent:ancestry) path.add(parent.operation);
                    }
                    return node;
                }
                if (!node.inputs.isEmpty()) {
                    ancestry.push(node);
                    stack.push(node.inputs.iterator());
                }
            }
            return null;
        }
        boolean trace(Fact cause,List<String> path) { return find(cause,path,-1)!=null; }
        Fact input(String... operations) { return find(null,null,-1,operations); }
    }

    private final Set<Expression> resolving=Collections.newSetFromMap(new IdentityHashMap<Expression,Boolean>());
    private final SqlSyntax syntax;
    private final Dialect target;
    private final RelationScope relations;
    private final SchemaCatalog schema;
    private final Map<Expression,Fact> facts=new IdentityHashMap<>();
    ValueFlow(SqlSyntax syntax,Dialect target,RelationScope relations,SchemaCatalog schema) {
        this.syntax=syntax; this.target=target; this.relations=relations; this.schema=schema;
    }

    private TemporalFormat.YearBasis expectedYear(Expression mask,int pos) throws SqlProblem {
        mask=syntax.ungroup(mask,pos);
        String literal=mask instanceof StringValue?LiteralQuotes.parsed((StringValue)mask,pos):null;
        try {
            if (literal!=null && literal.length()<=256)
                return TemporalFormat.parse(literal,syntax.dialect,pos).yearBasis();
            if (mask instanceof JdbcParameter) {
                BindContract bind=syntax.binding((JdbcParameter)mask);
                if (bind!=null && bind.nullability==TypedValue.Nullability.NOT_NULL && bind.hasTextAlternatives())
                    return TemporalFormat.parseChoices(bind.textAlternatives("FORMAT_BIND_VALUE_REQUIRED",pos),
                            syntax.dialect,32,pos).yearBasis();
            }
        } catch (SqlProblem unresolvedFormat) {
            unresolvedFormat.requireRetryable();
            // Keep the original format diagnostic when no unique year contract exists.
            return TemporalFormat.YearBasis.UNKNOWN;
        }
        return TemporalFormat.YearBasis.UNKNOWN;
    }

    /** Bind evidence cannot cross between the value and mask arguments. */
    private boolean knownTextSources(Expression expression,int at) throws SqlProblem {
        Set<Expression> integers=Collections.newSetFromMap(new IdentityHashMap<Expression,Boolean>());
        List<Expression> markers=ExpressionReader.maskSources(expression,syntax.dialect,at,integers);
        for (Expression source:markers) {
            Fact fact=facts.get(source);
            if (fact==null) return false;
            if (integers.contains(source) && source instanceof JdbcParameter &&
                    ExpressionReader.maskIntegerInput(syntax.binding((JdbcParameter)source))) continue;
            if (fact.missingTextInput!=null) return false;
        }
        return !markers.isEmpty();
    }

    SqlProblem explain(Expression root,SqlProblem original) throws SqlProblem {
        String code=original.getMessage();
        if (code.startsWith("WINDOW_") && original.flow.isEmpty()) {
            // A different argument may also be unresolved. Only attach the path
            // of a symbol at the actual failing token, preserving the window rule.
            List<String> path=new ArrayList<>();
            if (original.offset>=0 && resolve(root,original.offset,1).find(null,path,original.offset,"BIND","VARIABLE")!=null)
                return new SqlProblem(code,original.offset,original.subject,String.join(" → ",path),original.inputYear);
            return original;
        }
        if (!(code.equals("BIND_CHARACTER_DOMAIN_REQUIRED") || code.equals("EXPRESSION_TYPE_REQUIRED") || code.equals("BIND_TYPE_AND_NULLABILITY_REQUIRED") ||
                code.equals("PREDICATE_RULE_REQUIRED") || code.equals("FUNCTION_SIGNATURE_OR_RULE_REQUIRED") ||
                code.equals("DATE_PARSE_INPUT_REQUIRED") || code.startsWith("FORMAT_") || code.startsWith("NUMERIC_FORMAT_"))) return original;
        Fact result=resolve(root,original.offset,1);
        SqlProblem input=formatInput(result,original.subject);
        if (code.startsWith("FORMAT_BIND_"))
            return input==null || input.offset!=original.offset?original:
                    new SqlProblem(code,original.offset,original.subject,input.flow,original.inputYear);
        if (input!=null) return input;
        if (code.equals("DATE_PARSE_INPUT_REQUIRED") || code.equals("BIND_CHARACTER_DOMAIN_REQUIRED")) return original;
        Fact cause=result.cause();
        if (cause==null) return original;
        // Text shape facts describe a potential dependency. They cannot
        // explain an unresolved enclosing routine when its inputs are known.
        if (code.equals("FUNCTION_SIGNATURE_OR_RULE_REQUIRED") &&
                (cause.issue.equals("TRIM_CHARACTER_AND_EMPTY_CONTRACT_REQUIRED") ||
                        cause.issue.equals("TEXT_LENGTH_UNIT_AND_NULL_CONTRACT_REQUIRED")))
            return original;
        if ((code.startsWith("FORMAT_") || code.startsWith("NUMERIC_FORMAT_")) &&
                !cause.issue.startsWith("FORMAT_") && !cause.issue.startsWith("NUMERIC_FORMAT_")) return original;
        List<String> path=new ArrayList<>();
        result.trace(cause,path);
        return new SqlProblem(cause.issue,cause.offset,original.subject,String.join(" → ",path));
    }

    private Expression checkedPredicate;

    void checkPredicateInputs(Expression where) throws SqlProblem {
        if (where==null || where==checkedPredicate) return;
        Fact result=resolve(where,0,1);
        SqlProblem input=formatInput(result,"");
        if (input!=null) throw input;
        if (syntax.dialect==Dialect.ORACLE && target.has(Dialect.Feature.STRICT_CONCAT)) pattern(result);
        checkedPredicate=where;
    }

    private SqlProblem formatInput(Fact root,String subject) throws SqlProblem {
        Fact role=root.input("DB_FORMAT_ARGUMENT");
        if (role==null) role=root.input("FORMATTED_DATA_ARGUMENT");
        if (role==null) return null;
        if (role.inputs.size()!=1) throw new SqlProblem("AST_EXPRESSION_INCOMPLETE",role.offset);
        Fact source=role.inputs.get(0);
        List<String> path=new ArrayList<>();
        Fact symbol=source.missingTextInput==null?source.firstSymbol:source.missingTextInput;
        if (symbol!=null) source.trace(symbol,path);
        else path.add(source.operation);
        root.trace(role,path);
        return new SqlProblem(role.issue,symbol==null?source.offset:symbol.offset,subject,String.join(" → ",path),role.inputYear);
    }

    private void pattern(Fact root) throws SqlProblem {
        Set<Fact> visited=Collections.newSetFromMap(new IdentityHashMap<Fact,Boolean>());
        Deque<Fact> pending=new ArrayDeque<>();
        pending.push(root);
        while (!pending.isEmpty()) {
            Fact node=pending.pop();
            if ((visited.size()&255)==0) SqlSyntax.checkpoint(node.offset);
            if (!visited.add(node)) continue;
            checkPattern(node);
            for (int i=node.inputs.size()-1;i>=0;i--) pending.push(node.inputs.get(i));
        }
    }

    private void checkPattern(Fact node) throws SqlProblem {
        if (node.operation.equals("LIKE")) {
            if (node.inputs.size()<2) throw new SqlProblem("AST_EXPRESSION_INCOMPLETE",node.offset);
            Fact pattern=node.inputs.get(1);
            // An earlier literal-only concatenation in a sibling CASE arm
            // does not discharge a later branch's escaping and NULL obligations.
            Fact concat=pattern.boundConcat;
            if (concat!=null) {
                Fact symbol=concat.firstSymbol;
                List<String> path=new ArrayList<>();
                if (!concat.trace(symbol,path) || path.isEmpty())
                    throw new SqlProblem("AST_EXPRESSION_INCOMPLETE",concat.offset);
                path.remove(path.size()-1);
                if (!pattern.trace(concat,path)) throw new SqlProblem("AST_EXPRESSION_INCOMPLETE",pattern.offset);
                path.add(node.operation);
                throw new SqlProblem("LIKE_CONCAT_NULL_AND_ESCAPE_REQUIRED",symbol.offset,"",String.join(" → ",path));
            }
        }
    }

    private Fact resolve(Expression expr,int fallback,int depth) throws SqlProblem {
        if (expr==null) throw new SqlProblem("AST_EXPRESSION_INCOMPLETE",fallback);
        if (depth>syntax.maxDepth) throw new SqlProblem("PARSE_DEPTH_LIMIT",fallback);
        Fact cached=facts.get(expr);
        if (cached!=null) return cached;
        SqlSyntax.checkpoint(fallback);
        syntax.enterReader(fallback);
        try {
            if (!resolving.add(expr)) throw new SqlProblem("AST_EXPRESSION_INCOMPLETE",fallback);
            try {
                if (operator(expr)) return operators(expr,fallback,depth);
                return analyze(expr,fallback,depth);
            } finally {
                resolving.remove(expr);
            }
        } finally {
            syntax.leaveReader();
        }
    }

    private static boolean operator(Expression e) {
        return e instanceof BinaryExpression || e instanceof Parenthesis || e instanceof NotExpression ||
                e instanceof SignedExpression || e instanceof CollateExpression;
    }

    private static final class Operator {
        final Expression expression;
        final int at;
        final List<Fact> inputs=new ArrayList<>(2);
        Operator(Expression expression,int at) { this.expression=expression; this.at=at; }

        Expression child() {
            if (expression instanceof BinaryExpression) {
                BinaryExpression pair=(BinaryExpression)expression;
                if (inputs.isEmpty()) return pair.getLeftExpression();
                if (inputs.size()==1) return pair.getRightExpression();
                return ((LikeExpression)pair).getEscape();
            }
            if (expression instanceof Parenthesis) return ((Parenthesis)expression).getExpression();
            if (expression instanceof NotExpression) return ((NotExpression)expression).getExpression();
            if (expression instanceof SignedExpression) return ((SignedExpression)expression).getExpression();
            return ((CollateExpression)expression).getLeftExpression();
        }

        boolean complete() {
            if (!(expression instanceof BinaryExpression)) return !inputs.isEmpty();
            return inputs.size()>=(expression instanceof LikeExpression && ((LikeExpression)expression).getEscape()!=null?3:2);
        }

        Fact finish() {
            if (expression instanceof Parenthesis) return inputs.get(0);
            boolean typed=expression instanceof SignedExpression || expression instanceof CollateExpression;
            String op=expression instanceof SignedExpression?"SIGN":expression instanceof CollateExpression?"COLLATE":
                    expression instanceof NotExpression?"NOT":expression instanceof LikeExpression?"LIKE":
                    expression instanceof net.sf.jsqlparser.expression.operators.arithmetic.Concat?"CONCAT_OPERATOR":"BINARY";
            return new Fact(op,typed?inputs.get(0).type:null,inputs,"",at);
        }
    }

    // Left-deep operators can be thousands of nodes deep without nested SQL parentheses.
    // Only active ancestors are cyclic. A repeated completed operand is a shared fact.
    private Fact operators(Expression root,int fallback,int depth) throws SqlProblem {
        Deque<Operator> path=new ArrayDeque<>();
        path.push(new Operator(root,syntax.expressionOffset(root,fallback)));
        try {
            for (;;) {
                Operator current=path.peek();
                if (current.complete()) {
                    Fact result=current.finish();
                    facts.put(current.expression,result);
                    path.pop();
                    if (path.isEmpty()) return result;
                    resolving.remove(current.expression);
                    path.peek().inputs.add(result);
                    continue;
                }
                Expression child=current.child();
                int level=depth+path.size();
                if (level>syntax.maxDepth) throw new SqlProblem("PARSE_DEPTH_LIMIT",current.at);
                if (!operator(child) || facts.containsKey(child)) {
                    current.inputs.add(resolve(child,current.at,level));
                    continue;
                }
                SqlSyntax.checkpoint(current.at);
                int at=syntax.expressionOffset(child,current.at);
                if (!resolving.add(child)) throw new SqlProblem("AST_EXPRESSION_INCOMPLETE",current.at);
                path.push(new Operator(child,at));
            }
        } finally {
            for (Operator frame:path) if (frame.expression!=root) resolving.remove(frame.expression);
        }
    }

    private void operand(List<Fact> inputs,String role,Expression expression,int at,int depth) throws SqlProblem {
        Fact value=resolve(expression,at,depth+1);
        inputs.add(new Fact(role,value.type,Collections.singletonList(value),"",value.offset));
    }

    private void ordering(List<Fact> inputs,String role,List<?> keys,int at,int depth) throws SqlProblem {
        if (keys==null) return;
        for (Object key:keys)
            operand(inputs,role,SqlSyntax.astPart(key,OrderByElement.class,at).getExpression(),at,depth);
    }

    private void frame(List<Fact> inputs,String role,WindowOffset edge,int at,int depth) throws SqlProblem {
        if (edge!=null && edge.getExpression()!=null) operand(inputs,role,edge.getExpression(),at,depth);
    }

    private void analytic(List<Fact> inputs,AnalyticExpression call,int at,int depth) throws SqlProblem {
        if (call.getExpression()!=null) operand(inputs,"VALUE",call.getExpression(),at,depth);
        if (call.getOffset()!=null) operand(inputs,"SECOND_ARGUMENT",call.getOffset(),at,depth);
        if (call.getDefaultValue()!=null) operand(inputs,"DEFAULT_VALUE",call.getDefaultValue(),at,depth);
        ordering(inputs,"AGGREGATE_ORDER",call.getFuncOrderBy(),at,depth);
        if (call.getFilterExpression()!=null) operand(inputs,"FILTER",call.getFilterExpression(),at,depth);
        if (call.getPartitionExpressionList()!=null)
            for (Object item:call.getPartitionExpressionList())
                operand(inputs,"PARTITION_BY",SqlSyntax.astPart(item,Expression.class,at),at,depth);
        ordering(inputs,"ORDER_BY",call.getOrderByElements(),at,depth);
        WindowElement element=call.getWindowElement();
        if (element==null) return;
        frame(inputs,"FRAME_OFFSET",element.getOffset(),at,depth);
        WindowRange range=element.getRange();
        if (range!=null) {
            frame(inputs,"FRAME_START",range.getStart(),at,depth);
            frame(inputs,"FRAME_END",range.getEnd(),at,depth);
        }
    }

    private Fact analyze(Expression expr,int fallback,int depth) throws SqlProblem {
        int pos=syntax.expressionOffset(expr,fallback);
        List<Fact> args=new ArrayList<>();
        String op="EXPRESSION",issue="";
        boolean missingText=false;
        SqlType type=null;
        if (expr instanceof NullValue) {
            op="SQL_NULL";
        } else if (expr instanceof JdbcParameter || expr instanceof JdbcNamedParameter) {
            op="BIND";
            BindContract binding=expr instanceof JdbcParameter?syntax.binding((JdbcParameter)expr):null;
            if (binding!=null) pos=syntax.markerOffset((JdbcParameter)expr,pos);
            missingText=binding==null || !binding.hasTextAlternatives();
            type=SqlType.inputDomain(binding);
            if (binding==null || type==null || binding.nullability==TypedValue.Nullability.UNKNOWN)
                issue="BIND_TYPE_AND_NULLABILITY_REQUIRED";
        } else if (expr instanceof UserVariable) {
            op="VARIABLE"; issue="VARIABLE_DEFINITION_REQUIRED";
        } else if (expr instanceof CastExpression) {
            CastExpression cast=(CastExpression)expr;
            if (cast.getColDataType()==null || cast.getColDataType().getDataType()==null)
                throw new SqlProblem("AST_EXPRESSION_INCOMPLETE",pos);
            op="CAST"; type=SqlType.declared(cast.getColDataType(),syntax.dialect);
            args.add(resolve(cast.getLeftExpression(),pos,depth+1));
        } else if (expr instanceof Column) {
            op="COLUMN";
            Scalar field=relations==null?null:relations.argumentColumn(expr,pos);
            type=field==null?null:field.type;
            missingText=field==null || field.knownText()==null;
        } else if (expr instanceof StringValue) {
            LiteralQuotes.parsed((StringValue)expr,pos);
            op="STRING"; type=SqlType.text();
        } else if (expr instanceof LongValue || expr instanceof DoubleValue) {
            op="NUMBER"; type=SqlType.decimal("LITERAL",null,null);
        } else if (expr instanceof TrimFunction) {
            TrimFunction trim=(TrimFunction)expr;
            op="TRIM"; type=SqlType.text();
            if (trim.getExpression()!=null) args.add(resolve(trim.getExpression(),pos,depth+1));
            if (trim.getFromExpression()!=null) args.add(resolve(trim.getFromExpression(),pos,depth+1));
            issue="TRIM_CHARACTER_AND_EMPTY_CONTRACT_REQUIRED";
        } else if (expr instanceof AnalyticExpression) {
            AnalyticExpression call=(AnalyticExpression)expr;
            op=call.getType()==AnalyticType.FILTER_ONLY?"AGGREGATE":"WINDOW";
            analytic(args,call,pos,depth);
        } else if (expr instanceof Function) {
            Function fn=(Function)expr;
            List<String> parts=FunctionContracts.requireName(fn,pos);
            FunctionContracts.checkRuntimeContract(parts,syntax.dialect,pos);
            List<Expression> parameters=FunctionContracts.arguments(fn,pos);
            for (Expression arg:parameters) args.add(resolve(arg,pos,depth+1));
            if (fn.getNamedParameters()!=null) {
                int at=pos;
                SqlSyntax.visitParts(fn.getNamedParameters(),fn,at,arg->
                        args.add(resolve(SqlSyntax.astPart(arg,Expression.class,at),at,depth+1)));
            }
            ordering(args,"AGGREGATE_ORDER",fn.getOrderByElements(),pos,depth);
            String name=parts.size()==1?Token.keyword(parts.get(0)):FunctionContracts.nativeKey(parts,syntax.dialect);
            boolean simple=!name.isEmpty();
            FunctionContracts.FormatUse use=FunctionContracts.formatUse(fn,syntax.dialect);
            if (use!=null) {
                List<SqlType> signature=new ArrayList<>();
                for (Expression argument:parameters) {
                    // A standalone predicate has no relation scope. Only explicit
                    // casts still supply an overload domain in that context.
                    if (relations!=null) signature.add(relations.argumentType(argument,pos));
                    else if (argument instanceof CastExpression)
                        signature.add(SqlType.declared(((CastExpression)argument).getColDataType(),syntax.dialect));
                    else signature.add(null);
                }
                if (schema==null || !schema.routineIssue(fn,syntax.dialect,signature).isEmpty()) use=null;
            }
            if (simple && Arrays.asList("SUBSTR","SUBSTRING","TRIM","LPAD","RPAD","CONCAT","CONCAT_WS").contains(name)) {
                op=name; type=SqlType.text(); issue="TEXT_LENGTH_UNIT_AND_NULL_CONTRACT_REQUIRED";
            } else if (use!=null) {
                op=name;
                Fact data=args.get(0),mask=args.get(1);
                boolean textPath=DateInput.recognizes(fn,syntax.dialect) ||
                        FormattedTimestamp.recognizes(fn,syntax.dialect,relations,schema,pos) ||
                        Token.sameWord(FunctionContracts.nativeName(parts,syntax.dialect),FunctionContracts.numericDisplayName(syntax.dialect));
                if (use!=FunctionContracts.FormatUse.PARSE_DATETIME) type=SqlType.text();
                if (!(FunctionContracts.argument(fn,1,pos) instanceof StringValue) &&
                        !(textPath && knownTextSources(FunctionContracts.argument(fn,1,pos),pos)))
                    args.set(1,new Fact("DB_FORMAT_ARGUMENT",mask.type,Collections.singletonList(mask),
                            "FORMAT_RUNTIME_MASK_DOMAIN_REQUIRED",mask.offset));
                if (use==FunctionContracts.FormatUse.PARSE_DATETIME && data.firstSymbol!=null &&
                        data.input("FORMATTED_DATA_ARGUMENT","DB_FORMAT_ARGUMENT")==null &&
                        !(textPath && knownTextSources(FunctionContracts.argument(fn,0,pos),pos))) {
                    TemporalFormat.YearBasis expected=TemporalFormat.YearBasis.UNKNOWN;
                    // A formatter contract cannot be propagated back through a transforming expression.
                    if (data.operation.equals("BIND") || data.operation.equals("VARIABLE"))
                        expected=expectedYear(FunctionContracts.argument(fn,1,pos),pos);
                    args.set(0,new Fact("FORMATTED_DATA_ARGUMENT",data.type,Collections.singletonList(data),
                            "FORMAT_APPLICATION_INPUT_REQUIRED",data.offset,expected));
                }
                try { issue=FunctionContracts.unresolved(fn,data.type,syntax.dialect,target,pos).getMessage(); }
                catch (SqlProblem format) {
                    format.requireRetryable();
                    issue=format.getMessage();
                }
            } else op="CALL";
        } else if (expr instanceof CaseExpression) {
            CaseExpression choice=(CaseExpression)expr;
            op="CASE";
            if (choice.getSwitchExpression()!=null) args.add(resolve(choice.getSwitchExpression(),pos,depth+1));
            if (choice.getWhenClauses()!=null) for (Object item:choice.getWhenClauses()) {
                WhenClause branch=SqlSyntax.astPart(item,WhenClause.class,pos);
                args.add(resolve(branch.getWhenExpression(),pos,depth+1));
                args.add(resolve(branch.getThenExpression(),pos,depth+1));
            }
            if (choice.getElseExpression()!=null) args.add(resolve(choice.getElseExpression(),pos,depth+1));
            issue="BRANCH_RESULT_DOMAIN_REQUIRED";
        } else if (expr instanceof Between) {
            Between range=(Between)expr;
            op="BETWEEN";
            args.add(resolve(range.getLeftExpression(),pos,depth+1));
            args.add(resolve(range.getBetweenExpressionStart(),pos,depth+1));
            args.add(resolve(range.getBetweenExpressionEnd(),pos,depth+1));
        } else if (expr instanceof InExpression) {
            InExpression membership=(InExpression)expr;
            op="IN";
            args.add(resolve(membership.getLeftExpression(),pos,depth+1));
            Expression right=membership.getRightExpression();
            if (right==null) throw new SqlProblem("AST_EXPRESSION_INCOMPLETE",pos);
            // Subqueries are resolved in their own relation scope by QueryReader.
            if (right instanceof ExpressionList<?>) {
                int slot=0;
                for (Object item:(ExpressionList<?>)right) {
                    if (!(item instanceof Expression) || item==right)
                        throw new SqlProblem("AST_EXPRESSION_INCOMPLETE",syntax.listItemOffset(pos,"IN",slot));
                    args.add(resolve(SqlSyntax.astPart(item,Expression.class,pos),pos,depth+1));
                    slot++;
                }
            } else if (!(right instanceof net.sf.jsqlparser.statement.select.Select))
                args.add(resolve(right,pos,depth+1));
        } else if (expr instanceof IsBooleanExpression) {
            IsBooleanExpression test=(IsBooleanExpression)expr;
            op=test.isNot()?(test.isTrue()?"IS_NOT_TRUE":"IS_NOT_FALSE"):(test.isTrue()?"IS_TRUE":"IS_FALSE");
            args.add(resolve(test.getLeftExpression(),pos,depth+1));
        } else if (expr instanceof IsNullExpression) {
            op="IS_NULL";
            args.add(resolve(((IsNullExpression)expr).getLeftExpression(),pos,depth+1));
        }
        Fact value=new Fact(op,type,args,issue,pos,TemporalFormat.YearBasis.UNKNOWN,missingText);
        facts.put(expr,value);
        return value;
    }
}
