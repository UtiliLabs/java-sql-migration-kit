package io.utililabs.jsm.sql;

import io.utililabs.jsm.source.*;
import java.util.*;

/** Owned row delimiters for a single atomic INSERT over independent typed inputs. */
final class InsertRows {
    static final class Tuple {
        final Span before,open,close;
        Tuple(Span before,Span open,Span close) { this.before=before; this.open=open; this.close=close; }
    }
    final Span values;
    final List<Tuple> tuples=new ArrayList<>();
    private List<SqlType> firstTypes;
    final Map<Span,SqlType> assignmentCasts=new LinkedHashMap<>();

    // VALUES supplies a target type to a direct bind. UNION ALL does not.
    // A bare NULL also loses its target context. Keep its spelling and
    // attach only the two insertion points, just as for a direct marker.
    TypedValue projectInput(Span marker,TypedValue value,TypedValue assigned,SqlType type,Dialect target) {
        if (!(assigned instanceof Scalar) || type.family!=SqlType.Family.EXACT_DECIMAL ||
                !type.knownNumericDomain(target)) return value;
        Scalar scalar=(Scalar)assigned;
        if (!scalar.rawBind && !Scalar.bareNull(value)) return value;
        assignmentCasts.put(marker,type);
        return scalar.rawBind?scalar.cast(type,null):assigned;
    }
    boolean compatible=true;
    final Span defaultKeyword;
    final Span emptyColumnsOpen,emptyColumnsClose,emptyValuesOpen;
    final int defaultColumns;

    InsertRows(Span values) { this(values,null,null,null,null,0); }

    private InsertRows(Span values,Span defaultKeyword,Span emptyColumnsOpen,Span emptyColumnsClose,Span emptyValuesOpen,int defaultColumns) {
        this.values=values;
        this.defaultKeyword=defaultKeyword;
        this.emptyColumnsOpen=emptyColumnsOpen;
        this.emptyColumnsClose=emptyColumnsClose;
        this.emptyValuesOpen=emptyValuesOpen;
        this.defaultColumns=defaultColumns;
    }

    static InsertRows defaultRow(Span values,Span keyword,Span columnsOpen,Span columnsClose,Span valuesOpen,int columnCount) {
        return new InsertRows(values,keyword,columnsOpen,columnsClose,valuesOpen,columnCount);
    }

    static boolean standardDefaults(Dialect dialect) { return dialect==Dialect.POSTGRESQL || dialect==Dialect.SQLSERVER; }

    void containsDefault() { compatible=false; }

    static boolean independentInput(TypedValue value) {
        if (!(value instanceof Scalar)) return false;
        Scalar scalar=(Scalar)value;
        return scalar.constant() || scalar.origin==Scalar.Origin.BIND && !scalar.rawBind;
    }

    // A VALUES cell moved into a SELECT must be independent of every table and query scope.
    // Walk every arm, including unreachable guards. Repeatability alone does not prove independence.
    static boolean rowExpression(TypedValue value) {
        return localExpression(value,false);
    }

    static boolean localExpression(TypedValue value,boolean allowTarget) {
        return localTree(value,0,allowTarget?1:0,false);
    }

    static boolean matchPredicate(Condition predicate,int sources) {
        return localTree(predicate,0,sources,true);
    }

    static boolean assignmentInputs(TypedValue value,int sources) {
        return localTree(value,0,sources,false);
    }

    static boolean mergeExpression(TypedValue value,boolean matched) {
        return localTree(value,matched?0:1,2,false);
    }

    static boolean branchPredicate(Condition predicate,boolean matched) {
        return localTree(predicate,matched?0:1,2,false);
    }

    // The joined sources are local and the single write target is one scope outward.
    private static boolean localTree(Object value,int firstSource,int sources,boolean correlated) {
        if (value==null) return false;
        if (sources==0 && value instanceof Scalar) return independentInput((Scalar)value);
        Deque<Object> pending=new ArrayDeque<>();
        pending.push(value);
        Set<Object> seen=Collections.newSetFromMap(new IdentityHashMap<Object,Boolean>());
        while (!pending.isEmpty()) {
            Object current=pending.pop();
            if (!seen.add(current)) continue;
            if (current instanceof Scalar) {
                Scalar scalar=(Scalar)current;
                if (independentInput(scalar)) continue;
                if (scalar.origin!=Scalar.Origin.COLUMN || scalar.relation<0) return false;
                if (scalar.scopeDepth==0) {
                    if (scalar.relation<firstSource || scalar.relation>=sources) return false;
                } else if (!correlated || scalar.scopeDepth!=1 || scalar.relation!=0) return false;
            } else if (current instanceof TextValue) {
                if (!((TextValue)current).appendLocalInputs(pending)) return false;
            } else if (current instanceof TextPattern) {
                pending.push(((TextPattern)current).expression);
            } else if (current instanceof TextSearch) {
                TextSearch search=(TextSearch)current;
                pending.push(search.data);
                pending.push(search.needle);
            } else if (current instanceof NumericChoices<?>) {
                pending.addAll(((NumericChoices<?>)current).values);
            } else if (current instanceof MappedFunction) {
                MappedFunction call=(MappedFunction)current;
                if (!call.safeToRepeat()) return false;
                pending.addAll(call.arguments);
            } else if (current instanceof ExpressionReader.LogicalCast || current instanceof BinaryValue || current instanceof JsonScalar) {
                // Explicit truth literals, literal bytes and closed JSON inputs have no table dependencies.
                continue;
            } else if (current instanceof TextLength) {
                pending.push(((TextLength)current).input);
            } else if (current instanceof NumericParse) {
                pending.push(((NumericParse)current).text);
            } else if (current instanceof FormattedTimestamp) {
                FormattedTimestamp format=(FormattedTimestamp)current;
                if (format.input!=null) pending.push(format.input);
                else if (format.civil==null) return false;
                if (format.boundMasks!=null) pending.addAll(format.boundMasks);
            } else if (current instanceof DateInput) {
                DateInput date=(DateInput)current;
                pending.addAll(date.texts);
                pending.addAll(date.boundMasks);
            } else if (current instanceof CalendarField) {
                pending.push(((CalendarField)current).input);
            } else if (current instanceof TemporalDifference) {
                TemporalDifference difference=(TemporalDifference)current;
                pending.push(difference.start);
                pending.push(difference.end);
            } else if (current instanceof TemporalTruncation) {
                pending.push(((TemporalTruncation)current).input);
            } else if (current instanceof TemporalShift) {
                TemporalShift shift=(TemporalShift)current;
                pending.push(shift.input);
                if (shift.step!=null) pending.push(shift.step);
            } else if (current instanceof TemporalValue.Cast) {
                pending.push(((TemporalValue.Cast)current).input);
            } else if (current instanceof TemporalValue || current instanceof TemporalValue.Bound) {
                continue;
            } else if (current instanceof NumericPower) {
                pending.push(((NumericPower)current).base);
            } else if (current instanceof NumericExtreme) {
                pending.addAll(((NumericExtreme)current).arguments);
            } else if (current instanceof NumericNullIf) {
                NumericNullIf guard=(NumericNullIf)current;
                pending.push(guard.input);
                pending.push(guard.excluded);
            } else if (current instanceof NumericDivision) {
                NumericDivision division=(NumericDivision)current;
                pending.push(division.dividend);
                pending.push(division.divisor);
            } else if (current instanceof NumericRounding) {
                pending.push(((NumericRounding)current).operand);
            } else if (current instanceof ArithmeticValue) {
                pending.push(((ArithmeticValue)current).expression);
            } else if (current instanceof ArithmeticValue.Node) {
                ArithmeticValue.Node node=(ArithmeticValue.Node)current;
                if (node.input!=null) pending.push(node.input);
                else {
                    pending.push(node.left);
                    if (node.right!=null) pending.push(node.right);
                }
            } else if (current instanceof NullFallback) {
                pending.addAll(((NullFallback)current).inputs);
            } else if (current instanceof CaseValue) {
                CaseValue choice=(CaseValue)current;
                pending.addAll(choice.guards);
                pending.addAll(choice.results);
            } else if (current instanceof Condition) {
                Condition test=(Condition)current;
                if (test.query>=0) return false;
                if (test.first!=null) pending.push(test.first);
                if (test.second!=null) pending.push(test.second);
                if (test.left!=null) pending.push(test.left);
                if (test.right!=null) pending.push(test.right);
                pending.addAll(test.members);
            } else return false;
        }
        return true;
    }

    void add(Tuple tuple,List<TypedValue> inputs,Dialect dialect) {
        tuples.add(tuple);
        List<SqlType> types=new ArrayList<>();
        for (TypedValue value:inputs) {
            SqlType type=value==null?null:value.type();
            if (type==null || !rowExpression(value) ||
                    !type.knownNumericDomain(dialect) && !value.provenNonNumericColumn())
                compatible=false;
            types.add(type);
        }
        if (firstTypes==null) firstTypes=types;
        else if (types.size()!=firstTypes.size()) compatible=false;
        else for (int i=0;i<types.size();i++)
            if (types.get(i)==null || !types.get(i).sameDomain(firstTypes.get(i))) compatible=false;
    }

    List<TextEdit> lower(SqlSyntax original,DialectProfile destination) throws SqlProblem {
        if (defaultColumns!=0) return lowerDefaultRow(original,destination.dialect);
        if (tuples.size()<=DialectGrammar.valuesRowLimit(destination)) return Collections.emptyList();
        boolean dual=DialectGrammar.requiresSingletonSource(destination);
        if (!compatible || dual && !DialectGrammar.systemDual(destination)) throw new SqlProblem("DML_VALUES_PROFILE_REQUIRED",values.start);
        List<TextEdit> edits=new ArrayList<>();
        String sql=original.sql;
        boolean lower=values.in(sql).equals(values.in(sql).toLowerCase(Locale.ROOT));
        String select=lower?"select":"SELECT";
        edits.add(edit(values,sql,select));
        for (Map.Entry<Span,SqlType> entry:assignmentCasts.entrySet()) {
            Span marker=entry.getKey();
            SqlType type=entry.getValue();
            String name=destination.dialect.decimalCast;
            if (!Token.sameWord(marker.in(sql),"NULL")) original.requireBinding(marker);
            edits.add(edit(new Span(marker.start,marker.start),sql,lower?"cast(":"CAST("));
            edits.add(edit(new Span(marker.end,marker.end),sql,(lower?" as "+name.toLowerCase(Locale.ROOT):" AS "+name)+
                    "("+type.precision+","+type.scale+"))"));
        }
        Span previousClose=null;
        for (Tuple row:tuples) {
            Span left=values;
            if (row.before!=null) {
                String union=lower?"union all select":"UNION ALL SELECT";
                boolean adjacent=!dual && previousClose!=null && previousClose.end==row.before.start;
                edits.add(edit(row.before,sql,startsAfterSpace(sql,adjacent?previousClose:row.before)?union:" "+union));
                left=row.before;
            }
            String separator=left.end==row.open.start && !Character.isWhitespace(sql.charAt(row.open.end))?" ":"";
            edits.add(edit(row.open,sql,separator));
            previousClose=row.close;
            String from=lower?"from sys.dual":"FROM SYS.DUAL";
            edits.add(edit(row.close,sql,!dual?"":startsAfterSpace(sql,row.close)?from:" "+from));
        }
        return edits;
    }

    private List<TextEdit> lowerDefaultRow(SqlSyntax original,Dialect destination) {
        if (defaultKeyword!=null?standardDefaults(destination):destination.has(Dialect.Feature.EMPTY_VALUES)) return Collections.emptyList();
        String sql=original.sql,word=values.in(sql);
        String key=word.equals(word.toLowerCase(Locale.ROOT))?"default":"DEFAULT";
        String defaults=String.join(", ",Collections.nCopies(defaultColumns,key));
        List<TextEdit> edits=new ArrayList<>();
        if (defaultKeyword!=null) {
            edits.add(defaultEdit(defaultKeyword,sql,""));
            edits.add(defaultEdit(values,sql,word+" ("+defaults+")"));
        } else {
            if (emptyColumnsOpen!=null) {
                edits.add(defaultEdit(emptyColumnsOpen,sql,""));
                edits.add(defaultEdit(emptyColumnsClose,sql,""));
            }
            edits.add(defaultEdit(emptyValuesOpen,sql,"("+defaults));
        }
        return edits;
    }

    private static TextEdit defaultEdit(Span span,String sql,String replacement) {
        return new TextEdit(span,span.in(sql),replacement,Rule.INSERT_DEFAULTS.id);
    }

    private static boolean startsAfterSpace(String sql,Span span) { return Character.isWhitespace(sql.charAt(span.start-1)); }

    private static TextEdit edit(Span span,String sql,String replacement) {
        return new TextEdit(span,span.in(sql),replacement,Rule.INSERT_ROWS.id);
    }
}
