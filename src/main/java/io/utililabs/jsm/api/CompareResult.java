package io.utililabs.jsm.api;

import io.utililabs.jsm.report.ReportComparison;
import java.util.*;

/** Differences between saved reports, without executing database queries. */
public final class CompareResult {
    /** One change associated with a report entry. */
    public static final class Difference {
        /** Recorded location, statement identity and change classification. */
        public final String path,queryId,change;
        private Difference(ReportComparison.Difference d) { path=d.path; queryId=d.queryId; change=d.change; }
    }
    /** Differences in deterministic comparison order. */
    public final List<Difference> differences;
    CompareResult(List<ReportComparison.Difference> entries) {
        List<Difference> items=new ArrayList<>();
        for (ReportComparison.Difference d:entries) items.add(new Difference(d));
        differences=Collections.unmodifiableList(items);
    }
}
