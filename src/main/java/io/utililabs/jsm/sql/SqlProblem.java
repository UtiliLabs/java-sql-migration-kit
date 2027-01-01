package io.utililabs.jsm.sql;

/** Stable diagnostic code and source offset, safe for reporting without SQL text. */
public final class SqlProblem extends Exception {
    private static final long serialVersionUID=1L;
    public final int offset;
    public final String subject;
    public final String flow;
    final TemporalFormat.YearBasis inputYear;

    static boolean interrupted(String code) {
        return "CANCELLED".equals(code) || "SQL_PARSE_TIME_LIMIT".equals(code) || "SQL_PARSER_WORKER_LIMIT".equals(code);
    }

    void requireRetryable() throws SqlProblem {
        if (interrupted(getMessage()) || getMessage().endsWith("INTERNAL_FAILURE")) throw this;
    }

    SqlProblem atOffset(int at) {
        return at==offset?this:new SqlProblem(getMessage(),at,subject,flow,inputYear);
    }

    SqlProblem inArgument(int at,String role,int ordinal,String evidence) {
        String prefix=flow.isEmpty()?evidence:flow;
        String path=(prefix.isEmpty()?"":prefix+" → ")+role+"("+ordinal+")";
        return new SqlProblem(getMessage(),at,subject,path,inputYear);
    }

    /** Map target parser locations back through sorted, nonoverlapping original edits. */
    SqlProblem inSource(java.util.List<io.utililabs.jsm.source.TextEdit> edits,SchemaCatalog target) {
        int original=io.utililabs.jsm.source.TextEdit.originalOffset(offset,edits);
        String code=getMessage();
        if (target!=null) {
            if (code.equals("RELATION_CONTRACT_REQUIRED") || code.equals("DML_TARGET_SCHEMA_REQUIRED"))
                code=target.hasRelationInventory()?"TARGET_RELATION_UNRESOLVED":"TARGET_SCHEMA_REQUIRED";
            else if (code.equals("COLUMN_TYPE_OR_ORIGIN_REQUIRED")) code="TARGET_COLUMN_UNRESOLVED";
        }
        return new SqlProblem(code,original,subject,flow,inputYear);
    }

    SqlProblem(String code, int offset) {
        this(code,offset,"");
    }
    SqlProblem(String code, int offset, String subject) {
        this(code,offset,subject,"");
    }
    SqlProblem(String code, int offset, String subject,String flow) {
        this(code,offset,subject,flow,TemporalFormat.YearBasis.UNKNOWN);
    }
    SqlProblem(String code,int offset,String subject,String flow,TemporalFormat.YearBasis inputYear) {
        super(code==null || code.isEmpty() || subject==null || flow==null || inputYear==null?
                "SQL_INTERNAL_FAILURE":code);
        this.offset=offset;
        this.subject=subject==null?"":subject;
        this.flow=flow==null?"":flow;
        this.inputYear=inputYear==null?TemporalFormat.YearBasis.UNKNOWN:inputYear;
    }
}
