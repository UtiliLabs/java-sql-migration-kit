package io.utililabs.jsm.extract;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import io.utililabs.jsm.sql.BindContract;
import java.beans.Introspector;
import java.util.*;
import java.util.function.Function;
import java.util.function.Predicate;

/** Links a constructor or setter to a JavaBean getter through a verified field copy. */
final class JavaDto {
    static String qualifiedName(TypeDeclaration<?> type) {
        Deque<String> names=new ArrayDeque<>();
        Node owner=type;
        while (owner instanceof TypeDeclaration) {
            names.addFirst(((TypeDeclaration<?>)owner).getNameAsString());
            owner=owner.getParentNode().orElse(null);
        }
        return owner instanceof CompilationUnit?inPackage((CompilationUnit)owner,String.join(".",names)):"";
    }

    static String inPackage(CompilationUnit unit,String name) {
        return unit.getPackageDeclaration().map(pkg->pkg.getNameAsString()+"."+name).orElse(name);
    }

    static void describe(TypeDeclaration<?> declaration,String name,int offset,Function<String,MapperSymbol.ValueType> types,
                         Predicate<String> implicitJavaLang,Function<ConstructorDeclaration,String> signature,
                         Function<List<Parameter>,String> recordSignature,java.util.function.BiFunction<Node,String,String> sourceType,
                         java.util.function.Consumer<MapperSymbol> sink) {
        if (declaration instanceof RecordDeclaration) {
            RecordDeclaration record=(RecordDeclaration)declaration;
            List<Parameter> components=record.getParameters();
            if (components.isEmpty() || components.size()>32 || !record.getTypeParameters().isEmpty() ||
                    record.getConstructors().size()>1 || !record.getImplementedTypes().isEmpty() ||
                    components.stream().anyMatch(Parameter::isVarArgs)) {
                sink.accept(MapperSymbol.recordType(name,offset,"",-1,Collections.emptyList()));
                return;
            }
            String signatureKey=recordSignature.apply(components);
            sink.accept(MapperSymbol.recordType(name,offset,signatureKey,components.size(),
                    recordProperties(record,types,implicitJavaLang,signatureKey.split(",",-1))));
            return;
        }
        List<MapperSymbol.DtoProperty> destinations=declaredGetters(declaration,types,sourceType);
        List<ConstructorDeclaration> constructors=declaration.getConstructors();
        if (constructors.size()>32 || constructors.stream().anyMatch(c->c.getParameters().stream().anyMatch(Parameter::isVarArgs))) {
            sink.accept(MapperSymbol.dtoType(name,offset,"",-1,destinations));
            return;
        }
        if (constructors.isEmpty()) sink.accept(describe(declaration,name,offset,types,implicitJavaLang,destinations,null,"",-1));
        else for (ConstructorDeclaration constructor:constructors)
            sink.accept(describe(declaration,name,offset,types,implicitJavaLang,destinations,constructor,signature.apply(constructor),constructor.getParameters().size()));
    }

    // A declared getter can prove that an output destination is an immutable
    // record even when constructor flow is unknown. No input ordinal is assigned.
    private static List<MapperSymbol.DtoProperty> declaredGetters(TypeDeclaration<?> declaration,
            Function<String,MapperSymbol.ValueType> types,java.util.function.BiFunction<Node,String,String> sourceType) {
        if (!(declaration instanceof ClassOrInterfaceDeclaration) ||
                !((ClassOrInterfaceDeclaration)declaration).getTypeParameters().isEmpty()) return Collections.emptyList();
        List<MapperSymbol.DtoProperty> result=new ArrayList<>();
        for (MethodDeclaration method:declaration.getMethods()) {
            String getter=method.getNameAsString();
            if (!getter.startsWith("get") || getter.length()<4 || !method.isPublic() || method.isStatic() ||
                    !method.getParameters().isEmpty() || !method.getTypeParameters().isEmpty() ||
                    !method.getType().isClassOrInterfaceType() ||
                    method.getType().asClassOrInterfaceType().getTypeArguments().isPresent()) continue;
            String spelling=method.getTypeAsString();
            if (types.apply(spelling)!=MapperSymbol.ValueType.UNKNOWN) continue;
            String nested=sourceType.apply(method,spelling);
            if (!nested.isEmpty()) result.add(new MapperSymbol.DtoProperty(Introspector.decapitalize(getter.substring(3)),
                    -2,MapperSymbol.ValueType.UNKNOWN,false,"",null,MapperSymbol.Transfer.COPY,nested));
        }
        return result;
    }

    // MyBatis Reflector reads record components through zero-argument methods.
    private static List<MapperSymbol.DtoProperty> recordProperties(RecordDeclaration record,
            Function<String,MapperSymbol.ValueType> types,Predicate<String> implicitJavaLang,String[] signature) {
        Map<String,MapperSymbol.Transfer> transfers=new HashMap<>();
        Set<String> overridden=new HashSet<>();
        Map<String,MapperSymbol.Transfer> readers=new HashMap<>();
        Map<String,String> components=new LinkedHashMap<>();
        for (Parameter p:record.getParameters())
            if (components.put(p.getNameAsString(),p.getTypeAsString())!=null) return Collections.emptyList();
        boolean explicit=!record.getConstructors().isEmpty();
        if (explicit) {
            ConstructorDeclaration canonical=record.getConstructors().get(0);
            if (!canonical.getTypeParameters().isEmpty() || canonical.getParameters().size()!=components.size())
                return Collections.emptyList();
            Map<String,Integer> copies=assignments(canonical,components,transfers);
            for (int i=0;i<components.size();i++) {
                String key=record.getParameter(i).getNameAsString();
                if (!Integer.valueOf(i).equals(copies.get(key)) || !key.equals(canonical.getParameter(i).getNameAsString()) ||
                        canonical.getParameter(i).isVarArgs()) return Collections.emptyList();
            }
        }
        for (BodyDeclaration<?> member:record.getMembers()) {
            if (member instanceof MethodDeclaration) {
                MethodDeclaration method=(MethodDeclaration)member;
                String key=method.getNameAsString();
                if (method.getParameters().isEmpty() && components.containsKey(key) &&
                        (method.isStatic() || !method.isPublic() || !components.get(key).equals(method.getTypeAsString()) ||
                        !key.equals(getterField(method,readers)))) overridden.add(key);
            } else if (member instanceof CompactConstructorDeclaration) {
                if (explicit) return Collections.emptyList();
                explicit=true;
                Set<String> written=new HashSet<>();
                for (Statement statement:((CompactConstructorDeclaration)member).getBody().getStatements()) {
                    if (!statement.isExpressionStmt() || !statement.asExpressionStmt().getExpression().isAssignExpr())
                        return Collections.emptyList();
                    AssignExpr copy=statement.asExpressionStmt().getExpression().asAssignExpr();
                    if (!copy.getTarget().isNameExpr() || copy.getOperator()!=AssignExpr.Operator.ASSIGN)
                        return Collections.emptyList();
                    String key=copy.getTarget().asNameExpr().getNameAsString();
                    if (!components.containsKey(key) || !written.add(key) || !key.equals(inputName(copy.getValue(),key,transfers)))
                        return Collections.emptyList();
                }
            }
        }
        List<MapperSymbol.DtoProperty> properties=new ArrayList<>();
        for (int i=0;i<record.getParameters().size();i++) {
            Parameter p=record.getParameter(i);
            String key=p.getNameAsString(),spelling=p.getTypeAsString();
            MapperSymbol.ValueType type=types.apply(spelling);
            MapperSymbol.Transfer transfer=transfers.getOrDefault(key,MapperSymbol.Transfer.COPY);
            MapperSymbol.Transfer read=readers.getOrDefault(key,MapperSymbol.Transfer.COPY);
            String nested=nestedType(type,signature,i);
            if (overridden.contains(key) || type==MapperSymbol.ValueType.UNKNOWN && nested.isEmpty() ||
                    (transfer!=MapperSymbol.Transfer.COPY || read!=MapperSymbol.Transfer.COPY) && type!=MapperSymbol.ValueType.STRING) continue;
            properties.add(new MapperSymbol.DtoProperty(key,i,type,implicitJavaLang.test(spelling),"",
                    JdbcSource.signedJavaType(spelling),transfer,nested,read));
        }
        return properties;
    }

    private static String nestedType(MapperSymbol.ValueType type,String[] signature,int ordinal) {
        if (type!=MapperSymbol.ValueType.UNKNOWN || ordinal<0 || ordinal>=signature.length) return "";
        String component=signature[ordinal];
        return component.startsWith("@")?component.substring(1):"";
    }

    private static MapperSymbol describe(TypeDeclaration<?> declaration,String name,int offset,Function<String,MapperSymbol.ValueType> types,
                                         Predicate<String> implicitJavaLang,List<MapperSymbol.DtoProperty> destinations,
                                         ConstructorDeclaration constructor,String signature,int declaredArity) {
        MapperSymbol unresolved=MapperSymbol.dtoType(name,offset,signature,declaredArity,destinations);
        if (!(declaration instanceof ClassOrInterfaceDeclaration)) return unresolved;
        ClassOrInterfaceDeclaration type=(ClassOrInterfaceDeclaration)declaration;
        if (type.isInterface() || type.isAbstract() || !type.getTypeParameters().isEmpty() ||
                !type.getExtendedTypes().isEmpty() || !type.getImplementedTypes().isEmpty() ||
                type.getMembers().stream().anyMatch(member->member instanceof InitializerDeclaration)) return unresolved;
        int arity=constructor==null?0:constructor.getParameters().size();
        if (arity>32 || arity>0 && !type.isFinal() || constructor!=null && (!constructor.getTypeParameters().isEmpty() ||
                constructor.getParameters().stream().anyMatch(Parameter::isVarArgs) ||
                arity==0 && !constructor.getBody().getStatements().isEmpty())) return unresolved;
        Map<String,String> fields=new HashMap<>();
        for (FieldDeclaration field:type.getFields()) {
            if (field.isStatic() || !field.isPrivate() || field.isFinal()!=(arity>0)) return unresolved;
            for (VariableDeclarator variable:field.getVariables()) {
                if (variable.getInitializer().isPresent() || fields.put(variable.getNameAsString(),variable.getTypeAsString())!=null) return unresolved;
            }
        }
        Map<String,MapperSymbol.Transfer> transfers=new HashMap<>();
        Map<String,Integer> assignments=arity==0?Collections.emptyMap():assignments(constructor,fields,transfers);
        Map<String,String> setters=arity==0?setters(type,fields,transfers):Collections.emptyMap();
        if (fields.isEmpty() || (arity==0?setters.isEmpty():assignments.size()!=fields.size())) return unresolved;
        String[] components=signature.split(",",-1);
        Map<String,MapperSymbol.DtoProperty> properties=new LinkedHashMap<>();
        for (MethodDeclaration method:type.getMethods()) {
            String getter=method.getNameAsString();
            if (!getter.startsWith("get") || getter.length()<4 || !method.isPublic() || method.isStatic() ||
                    !method.getParameters().isEmpty()) continue;
            Map<String,MapperSymbol.Transfer> readers=new HashMap<>();
            String field=getterField(method,readers);
            if (field==null) continue;
            MapperSymbol.Transfer read=readers.getOrDefault(field,MapperSymbol.Transfer.COPY);
            Integer ordinal=arity==0?(setters.containsKey(field)?Integer.valueOf(-1):null):assignments.get(field);
            if (ordinal==null || !method.getTypeAsString().equals(fields.get(field))) continue;
            MapperSymbol.ValueType valueType=types.apply(method.getTypeAsString());
            MapperSymbol.Transfer transfer=transfers.getOrDefault(field,MapperSymbol.Transfer.COPY);
            String nested=nestedType(valueType,components,ordinal);
            if (valueType==MapperSymbol.ValueType.UNKNOWN && nested.isEmpty() ||
                    (transfer!=MapperSymbol.Transfer.COPY || read!=MapperSymbol.Transfer.COPY) && valueType!=MapperSymbol.ValueType.STRING) continue;
            String property=Introspector.decapitalize(getter.substring(3));
            boolean requiresProducer=implicitJavaLang.test(method.getTypeAsString());
            if (properties.putIfAbsent(property,new MapperSymbol.DtoProperty(property,ordinal,valueType,requiresProducer,
                    setters.getOrDefault(field,""),JdbcSource.signedJavaType(method.getTypeAsString()),transfer,nested,read))!=null || properties.size()>64)
                return unresolved;
        }
        for (MapperSymbol.DtoProperty destination:destinations) properties.putIfAbsent(destination.name,destination);
        return MapperSymbol.dtoType(name,offset,signature,arity,new ArrayList<>(properties.values()));
    }

    // A property is a lossless result receiver only when its accessors copy
    // the same backing field in both directions without a transformation.
    static Map<String,VariableDeclarator> resultProperties(List<MethodDeclaration> methods,
            Map<String,VariableDeclarator> fields,Predicate<MethodDeclaration> excluded) {
        Map<String,MethodDeclaration> accessors=new HashMap<>();
        Set<String> duplicates=new HashSet<>();
        for (MethodDeclaration method:methods) {
            String name=method.getNameAsString();
            if (!name.startsWith("get") && !name.startsWith("set")) continue;
            if (accessors.putIfAbsent(name,method)!=null) duplicates.add(name);
        }
        Map<String,VariableDeclarator> result=new HashMap<>();
        for (Map.Entry<String,MethodDeclaration> entry:accessors.entrySet()) {
            String name=entry.getKey();
            if (!name.startsWith("get") || name.length()==3 || duplicates.contains(name)) continue;
            String suffix=name.substring(3),writer="set"+suffix;
            MethodDeclaration getter=entry.getValue(),setter=accessors.get(writer);
            if (setter==null || duplicates.contains(writer) || !plainAccessor(getter) || !plainAccessor(setter) ||
                    excluded.test(getter) || excluded.test(setter) || !getter.getParameters().isEmpty() ||
                    setter.getParameters().size()!=1 || !setter.getType().isVoidType()) continue;
            Parameter parameter=setter.getParameter(0);
            String field=reference(returned(getter.getBody().get()),true);
            Copy write=directCopy(setter.getBody().get());
            if (field==null || write==null || !field.equals(write.field) || parameter.isVarArgs() ||
                    !parameter.getNameAsString().equals(reference(write.value,false))) continue;
            VariableDeclarator variable=fields.get(field);
            if (variable==null || !variable.getTypeAsString().equals(getter.getTypeAsString()) ||
                    !variable.getTypeAsString().equals(parameter.getTypeAsString())) continue;
            String property=Introspector.decapitalize(suffix);
            if (result.putIfAbsent(property,variable)!=null) return Collections.emptyMap();
        }
        return result;
    }

    private static boolean plainAccessor(MethodDeclaration method) {
        return (method.isPublic() || method.isProtected()) && !method.isStatic() && method.getBody().isPresent() &&
                method.getTypeParameters().isEmpty();
    }

    private static Map<String,String> setters(ClassOrInterfaceDeclaration type,Map<String,String> fields,
            Map<String,MapperSymbol.Transfer> transfers) {
        Map<String,String> writers=new HashMap<>();
        Set<String> names=new HashSet<>();
        for (MethodDeclaration method:type.getMethods()) {
            String name=method.getNameAsString();
            if (!name.startsWith("set")) continue;
            BlockStmt body=method.getBody().orElse(null);
            if (!names.add(name) || !method.isPublic() || method.isStatic() || !method.getType().isVoidType() ||
                    !method.getTypeParameters().isEmpty() || method.getParameters().size()!=1 ||
                    method.getParameter(0).isVarArgs() || body==null) return Collections.emptyMap();
            Copy copy=setterAssignment(body,method.getParameter(0).getNameAsString());
            if (copy==null) return Collections.emptyMap();
            String field=copy.field;
            Parameter input=method.getParameter(0);
            if (!input.getNameAsString().equals(copy.source(transfers)) ||
                    field==null || !fields.containsKey(field) ||
                    !fields.get(field).equals(input.getTypeAsString()) ||
                    writers.putIfAbsent(field,name)!=null) return Collections.emptyMap();
        }
        return writers;
    }

    private static Map<String,Integer> assignments(ConstructorDeclaration constructor,Map<String,String> fields,
            Map<String,MapperSymbol.Transfer> transfers) {
        Map<String,Integer> ordinal=new HashMap<>(),assignments=new HashMap<>();
        for (int i=0;i<constructor.getParameters().size();i++) ordinal.put(constructor.getParameter(i).getNameAsString(),i);
        BlockStmt body=constructor.getBody();
        for (int i=0;i<body.getStatements().size();i++) {
            Statement statement=body.getStatement(i);
            Copy copy;
            if (localDeclaration(statement)) {
                if (++i>=body.getStatements().size()) return Collections.emptyMap();
                copy=localCopy(statement,body.getStatement(i),ordinal.keySet());
            } else copy=assignment(statement);
            if (copy==null) return Collections.emptyMap();
            String field=copy.field;
            Integer index=ordinal.get(copy.source(transfers));
            if (field==null || !fields.containsKey(field) || index==null ||
                    !fields.get(field).equals(constructor.getParameter(index).getTypeAsString()) ||
                    assignments.putIfAbsent(field,index)!=null) return Collections.emptyMap();
        }
        return assignments;
    }

    // Borrow AST nodes without reparenting them. Both branches must perform
    // exactly one write to the same field, with no other effects.
    private static final class Copy {
        final String field;
        final Expression value,condition,alternative;
        Copy(String field,Expression value,Expression condition,Expression alternative) {
            this.field=field; this.value=value; this.condition=condition; this.alternative=alternative;
        }
        String source(Map<String,MapperSymbol.Transfer> transfers) {
            return condition==null?inputName(value,field,transfers):
                    transferSource(value,field,transfers,false,condition,alternative);
        }
    }

    private static Statement single(Statement statement) {
        if (statement==null || !statement.isBlockStmt()) return statement;
        BlockStmt block=statement.asBlockStmt();
        return block.getStatements().size()==1?block.getStatement(0):null;
    }

    private static Copy directCopy(Statement statement) {
        Statement one=single(statement);
        if (one==null || !one.isExpressionStmt()) return null;
        Expression expression=one.asExpressionStmt().getExpression();
        if (!expression.isAssignExpr()) return null;
        AssignExpr write=expression.asAssignExpr();
        String field=thisField(write.getTarget());
        return field==null || write.getOperator()!=AssignExpr.Operator.ASSIGN?null:
                new Copy(field,write.getValue(),null,null);
    }

    private static boolean localDeclaration(Statement statement) {
        return statement.isExpressionStmt() && statement.asExpressionStmt().getExpression().isVariableDeclarationExpr();
    }

    // A single dominating, immediately consumed local carries the same transfer
    // as a field initializer. Do not substitute across writes or method calls.
    private static Copy localCopy(Statement declaration,Statement write,Set<String> parameters) {
        VariableDeclarationExpr locals=declaration.asExpressionStmt().getExpression().asVariableDeclarationExpr();
        if (locals.getVariables().size()!=1) return null;
        VariableDeclarator local=locals.getVariable(0);
        String type=local.getTypeAsString();
        if (!("String".equals(type) || "java.lang.String".equals(type)) || !local.getInitializer().isPresent())
            return null;
        Copy copy=directCopy(write);
        if (copy==null || !copy.value.isNameExpr() ||
                !local.getNameAsString().equals(copy.value.asNameExpr().getNameAsString())) return null;
        if (parameters.contains(local.getNameAsString())) return null;
        return new Copy(copy.field,local.getInitializer().get(),null,null);
    }

    private static Copy setterAssignment(BlockStmt body,String parameter) {
        if (body.getStatements().size()==2 && localDeclaration(body.getStatement(0)))
            return localCopy(body.getStatement(0),body.getStatement(1),Collections.singleton(parameter));
        if (body.getStatements().size()==1) return assignment(body.getStatement(0));
        if (body.getStatements().size()!=2 || !body.getStatement(0).isIfStmt()) return null;
        IfStmt branch=body.getStatement(0).asIfStmt();
        if (branch.getElseStmt().isPresent() || !branch.getThenStmt().isBlockStmt()) return null;
        BlockStmt guarded=branch.getThenStmt().asBlockStmt();
        if (guarded.getStatements().size()!=2 || !guarded.getStatement(1).isReturnStmt() ||
                guarded.getStatement(1).asReturnStmt().getExpression().isPresent()) return null;
        return pairedCopy(branch.getCondition(),guarded.getStatement(0),body.getStatement(1));
    }

    private static Copy assignment(Statement statement) {
        if (!statement.isIfStmt()) return directCopy(statement);
        IfStmt branch=statement.asIfStmt();
        return pairedCopy(branch.getCondition(),branch.getThenStmt(),branch.getElseStmt().orElse(null));
    }

    private static Copy pairedCopy(Expression condition,Statement left,Statement right) {
        Copy yes=directCopy(left),no=directCopy(right);
        return yes!=null && no!=null && yes.field.equals(no.field)?
                new Copy(yes.field,yes.value,condition,no.value):null;
    }

    private static String inputName(Expression value,String field,Map<String,MapperSymbol.Transfer> transfers) {
        if (field==null) return null;
        return transferSource(value,field,transfers,false);
    }

    private static String reference(Expression value,boolean getter) {
        if (value==null) return null;
        return value.isNameExpr()?value.asNameExpr().getNameAsString():getter?thisField(value):null;
    }

    private static String transferSource(Expression value,String field,Map<String,MapperSymbol.Transfer> transfers,boolean getter) {
        if (value.isConditionalExpr()) {
            ConditionalExpr choice=value.asConditionalExpr();
            return transferSource(choice.getThenExpr(),field,transfers,getter,choice.getCondition(),choice.getElseExpr());
        }
        return transferSource(value,field,transfers,getter,null,null);
    }

    private static String transferSource(Expression value,String field,Map<String,MapperSymbol.Transfer> transfers,
                                         boolean getter,Expression condition,Expression alternative) {
        String guard=null;
        BindContract fallback=null;
        if (condition!=null) {
            if (!condition.isBinaryExpr()) return null;
            BinaryExpr check=condition.asBinaryExpr();
            boolean equal=check.getOperator()==BinaryExpr.Operator.EQUALS;
            if (!equal && check.getOperator()!=BinaryExpr.Operator.NOT_EQUALS) return null;
            Expression tested=check.getLeft().isNullLiteralExpr()?check.getRight():
                    check.getRight().isNullLiteralExpr()?check.getLeft():null;
            guard=reference(tested,getter);
            if (guard==null) return null;
            Expression missing=equal?value:alternative;
            if (missing.isStringLiteralExpr()) {
                fallback=BindContract.dtoCharacterCapacity(missing.asStringLiteralExpr().asString());
                if (fallback==null) return null;
            } else if (!missing.isNullLiteralExpr()) return null;
            value=equal?alternative:value;
        }
        List<MapperSymbol.Transfer.Step> steps=new ArrayList<>();
        // Peel outside-in, then execute in Java order. Keep only the literal's
        // character and byte bounds in the cross-file transfer description.
        for (int depth=0;reference(value,getter)==null;depth++) {
            if (depth>=32 || steps.size()>=16) return null;
            if (value.isEnclosedExpr()) {
                value=value.asEnclosedExpr().getInner();
                continue;
            }
            if (value.isBinaryExpr()) {
                BinaryExpr join=value.asBinaryExpr();
                if (join.getOperator()!=BinaryExpr.Operator.PLUS) return null;
                boolean prefix=join.getLeft().isStringLiteralExpr();
                Expression literal=prefix?join.getLeft():join.getRight();
                if (!literal.isStringLiteralExpr()) return null;
                BindContract bound=BindContract.dtoCharacterCapacity(literal.asStringLiteralExpr().asString());
                if (bound==null) return null;
                steps.add(new MapperSymbol.Transfer.Step(prefix?"PREFIX":"SUFFIX",bound));
                value=prefix?join.getRight():join.getLeft();
                continue;
            }
            if (!value.isMethodCallExpr()) return null;
            MethodCallExpr call=value.asMethodCallExpr();
            if (!call.getScope().isPresent() || call.getTypeArguments().isPresent()) return null;
            if ("concat".equals(call.getNameAsString()) && call.getArguments().size()==1 &&
                    call.getArgument(0).isStringLiteralExpr()) {
                BindContract bound=BindContract.dtoCharacterCapacity(call.getArgument(0).asStringLiteralExpr().asString());
                if (bound==null) return null;
                steps.add(new MapperSymbol.Transfer.Step("CONCAT",bound));
                value=call.getScope().get();
                continue;
            }
            int count=call.getArguments().size();
            String name=call.getNameAsString();
            if (!(name.equals("trim") && count==0 || name.equals("substring") && (count==1 || count==2) ||
                    name.equals("repeat") && count==1)) return null;
            int first=0;
            Long end=null;
            for (int k=0;k<count;k++) {
                Expression arg=call.getArgument(k);
                if (!arg.isIntegerLiteralExpr()) return null;
                Long number=JdbcSource.integerLiteral(arg);
                if (number==null || number<0) return null;
                if (k==0) first=number.intValue();
                else end=number;
            }
            steps.add(new MapperSymbol.Transfer.Step(name.toUpperCase(Locale.ROOT),first,end));
            value=call.getScope().get();
        }
        String name=reference(value,getter);
        if (name==null) return null;
        if (guard!=null && !guard.equals(name)) return null;
        Collections.reverse(steps);
        if (!steps.isEmpty() || fallback!=null)
            transfers.put(getter?name:field,new MapperSymbol.Transfer(guard!=null,steps,fallback));
        return name;
    }

    private static String getterField(MethodDeclaration method,Map<String,MapperSymbol.Transfer> readers) {
        BlockStmt body=method.getBody().orElse(null);
        if (body==null || body.getStatements().isEmpty() || body.getStatements().size()>2) return null;
        Statement first=body.getStatement(0);
        if (!first.isIfStmt()) {
            Expression value=returned(first);
            return value!=null && body.getStatements().size()==1?transferSource(value,null,readers,true):null;
        }
        IfStmt branch=first.asIfStmt();
        if (branch.getElseStmt().isPresent()!=(body.getStatements().size()==1)) return null;
        Expression yes=returned(branch.getThenStmt());
        Expression no=returned(branch.getElseStmt().orElseGet(()->body.getStatement(1)));
        return yes==null || no==null?null:transferSource(yes,null,readers,true,branch.getCondition(),no);
    }

    private static Expression returned(Statement statement) {
        Statement one=single(statement);
        return one!=null && one.isReturnStmt()?one.asReturnStmt().getExpression().orElse(null):null;
    }

    private static String thisField(Expression expression) {
        if (!expression.isFieldAccessExpr()) return null;
        FieldAccessExpr access=expression.asFieldAccessExpr();
        return access.getScope().isThisExpr() && !access.getScope().asThisExpr().getTypeName().isPresent()?access.getNameAsString():null;
    }
}
