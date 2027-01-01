package io.utililabs.jsm.extract;

import io.utililabs.jsm.source.TextEdit;
import io.utililabs.jsm.sql.*;
import java.util.*;

final class StructuredQueries {
    static List<UnitPlan> plan(String source, String kind, List<String> keys, int depth,
                               DialectProfile from, DialectProfile to, ScriptPlanner planner) {
        try {
            StructuredDocument.Selectors selectors=new StructuredDocument.Selectors(keys);
            StructuredDocument original = new StructuredDocument(source, kind, selectors, depth);
            if (!keys.isEmpty() && original.values.isEmpty())
                return original.rejected.isEmpty()?review("STRUCTURED_PATH_NOT_FOUND",0):original.rejected;
            List<UnitPlan> units = new ArrayList<>();
            List<TextEdit> edits = new ArrayList<>();
            EmbeddedQueries.Budget budget=new EmbeddedQueries.Budget();
            int number=0;
            for (StructuredScalar scalar : original.values) {
                SqlEngine.checkAnalysisCancellation();
                String id = "value-" + (++number);
                if (keys.isEmpty()) {
                    List<UnitPlan> candidates = EmbeddedQueries.candidates(scalar.value,from,true);
                    if (candidates.isEmpty()) continue;
                    StructuredScalar.Coordinates positions = scalar.new Coordinates(source);
                    for (UnitPlan item : candidates)
                        if (!budget.add(units,item,id+"/"+item.id,positions.position(item.offset),"STRUCTURED_PATH_REQUIRED")) break;
                    if (budget.exhausted()) break;
                    continue;
                }
                ScriptPlanner.Analysis analysis=null;
                StructuredScalar.Coordinates positions=null;
                List<UnitPlan> staged=new ArrayList<>();
                try {
                    analysis=planner.inspect(scalar.value,from,to);
                    SqlPlan plan=analysis.aggregate;
                    if ("CANCELLED".equals(plan.diagnostic)) throw new java.util.concurrent.CancellationException();
                    positions=scalar.new Coordinates(source);
                    List<TextEdit> local = new ArrayList<>();
                    boolean partial=!plan.diagnostic.isEmpty() && analysis.independentRead();
                    TextEdit.Preview decoded=partial?planner.preview(scalar.value):null;
                    for (TextEdit edit : partial?analysis.verifiedEdits:plan.edits) {
                        if (decoded!=null && !decoded.append(edit))
                            throw new StructuredDocument.Problem("STRUCTURED_SOURCE_MAPPING_REQUIRED",scalar.start);
                        local.add(positions.translate(edit));
                    }
                    if (decoded!=null && decoded.oversized())
                        throw new StructuredDocument.Problem("PATCH_SIZE_LIMIT",scalar.start);
                    String expected=decoded==null?plan.candidate:decoded.finish();
                    if (UnitPlan.addScript(staged,id,analysis,local,positions::position)) {
                        original.events.set(scalar.event,expected);
                        edits.addAll(local);
                    }
                    units.addAll(staged);
                } catch (StructuredDocument.Problem mapping) {
                    int count=analysis==null?-1:analysis.statementCount();
                    boolean hasSqlIssue=analysis!=null && !analysis.aggregate.diagnostic.isEmpty();
                    if (hasSqlIssue) {
                        java.util.function.IntUnaryOperator locate=positions==null?ignored->scalar.start:positions::position;
                        UnitPlan.addCoupledScript(units,id,analysis,Collections.emptyList(),locate);
                    }
                    units.add(new UnitPlan(hasSqlIssue?id+"/mapping":id,mapping.offset,mapping.getMessage(),
                            Collections.emptyList(),"","",hasSqlIssue?0:count));
                } catch (java.util.concurrent.CancellationException cancelled) {
                    throw cancelled;
                } catch (RuntimeException defect) {
                    units.add(new UnitPlan(id,scalar.start,"STRUCTURED_INTERNAL_FAILURE",Collections.emptyList(),
                            SqlPlan.defectSignature(defect),"",analysis==null?-1:analysis.statementCount()));
                }
            }
            units.addAll(original.rejected);
            if (units.isEmpty() && keys.isEmpty() && ScriptLayout.looksLikeScript(source,from.dialect))
                return review("STRUCTURED_SQL_CONTAINER_AMBIGUOUS",0);
            if (!edits.isEmpty()) {
                TextEdit.Preview candidate=planner.preview(source);
                for (TextEdit edit : edits) {
                    if (!candidate.append(edit)) return UnitPlan.rejectEdits(units,"STRUCTURED_SOURCE_MAPPING_REQUIRED");
                }
                if (candidate.oversized()) return UnitPlan.rejectEdits(units,"PATCH_SIZE_LIMIT");
                try {
                    StructuredDocument target = new StructuredDocument(candidate.finish(), kind, selectors, depth);
                    if (!original.sameSelection(target,edits) || !target.events.equals(original.events))
                        return UnitPlan.rejectEdits(units,"STRUCTURED_CONTRACT_MISMATCH");
                } catch (StructuredDocument.Problem ex) {
                    return UnitPlan.rejectEdits(units,"STRUCTURED_CONTRACT_MISMATCH");
                }
            }
            return units;
        } catch (StructuredDocument.Problem ex) {
            return review(ex.getMessage(), ex.offset);
        }
    }

    private static List<UnitPlan> review(String code, int offset) {
        return Collections.singletonList(new UnitPlan("container", offset, code, Collections.emptyList(), "", "", -1));
    }
}
