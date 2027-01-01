package io.utililabs.jsm.sql;

import java.sql.JDBCType;
import java.util.*;

/** Static key-query cardinality, type, and label validation shared by mapper adapters. */
final class SelectKeyContract {
    private final JDBCType type;
    private final List<String> labels;

    final String suppliedCandidate;

    SelectKeyContract(JDBCType type,String label) {
        this(type,label,null);
    }

    SelectKeyContract(JDBCType type,String label,String suppliedCandidate) {
        this.type=type;
        this.labels=Collections.singletonList(label);
        this.suppliedCandidate=suppliedCandidate;
    }

    SelectKeyContract(List<String> labels) {
        this.type=null;
        this.labels=new ArrayList<>(labels);
        this.suppliedCandidate=null;
    }

    List<BindContract> binding(SqlSyntax parsed,QueryContract graph) throws SqlProblem {
        if (parsed==null || !(parsed.ast instanceof net.sf.jsqlparser.statement.select.PlainSelect) ||
                graph==null || graph.argumentProjection || !graph.describes(parsed) ||
                graph.nodes.size()!=1 || !parsed.bindings.isEmpty() && !parsed.prepared)
            throw new SqlProblem("SELECT_KEY_QUERY_CONTRACT_REQUIRED",0);
        QueryContract.Node root=graph.nodes.get(0);
        if (root==null || root.columns==null || root.columns.size()!=labels.size() ||
                root.minimumRows!=1 || root.resultRows!=1 || root.predicate!=null ||
                !root.relations.isEmpty() || root.limit!=null || root.grouping!=null)
            throw new SqlProblem("SELECT_KEY_QUERY_CONTRACT_REQUIRED",0);
        for (QueryContract.Column column:root.columns)
            if (column==null || column.value==null || column.labelSpan==null)
                throw new SqlProblem("SELECT_KEY_RETURN_CONTRACT_REQUIRED",0);
        if (labels.size()==1)
            return Collections.singletonList(binding(root.columns.get(0),type,labels.get(0)));
        Map<String,QueryContract.Column> byLabel=new HashMap<>();
        Set<String> folded=new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        for (QueryContract.Column column:root.columns) {
            if (column.label==null || !folded.add(column.label))
                throw new SqlProblem("SELECT_KEY_RETURN_CONTRACT_REQUIRED",column.labelSpan.start);
            byLabel.put(column.label,column);
        }
        List<BindContract> result=new ArrayList<>(labels.size());
        for (String label:labels) {
            QueryContract.Column column=byLabel.remove(label);
            if (column==null || column.value.type()==null)
                throw new SqlProblem("SELECT_KEY_RETURN_CONTRACT_REQUIRED",0);
            SqlType domain=column.value.type();
            JDBCType jdbc=domain.integer!=null?domain.integer.jdbcType():
                    domain.family==SqlType.Family.EXACT_DECIMAL?JDBCType.DECIMAL:null;
            result.add(binding(column,jdbc,label));
        }
        return Collections.unmodifiableList(result);
    }

    private static BindContract binding(QueryContract.Column column,JDBCType type,String label) throws SqlProblem {
        if (type==null || column.value==null || column.nullability!=TypedValue.Nullability.NOT_NULL ||
                label!=null && !label.equals(column.label))
            throw new SqlProblem("SELECT_KEY_RETURN_CONTRACT_REQUIRED",column.labelSpan.start);
        if (column.value instanceof SequenceValue)
            return ((SequenceValue)column.value).keyBinding(type);
        SqlType domain=column.value.type();
        NumericRange bounds=column.numericRange();
        if (domain==null || !domain.matchesNumericJdbc(type.getVendorTypeNumber()) || bounds==null ||
                !bounds.fits(domain) || column.value.knownNumber()==null && !column.value.safeToRepeat())
            throw new SqlProblem("SELECT_KEY_RETURN_CONTRACT_REQUIRED",column.labelSpan.start);
        return BindContract.key(type,domain,bounds,column.labelSpan.start);
    }

}
