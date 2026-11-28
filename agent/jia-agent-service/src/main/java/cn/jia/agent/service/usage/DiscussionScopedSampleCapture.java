package cn.jia.agent.service.usage;

import cn.jia.agent.service.TaskDiscussionCaptureOrigin;
import cn.jia.economy.usage.ConfirmedSampleEvidence.*;
import cn.jia.economy.usage.UsageCaptureProjection;
import java.util.*;
import tools.jackson.databind.ObjectMapper;

/** Trusted CHAT origin is supplied by Chat's original-admission port, never by captured wire fields. */
final class DiscussionScopedSampleCapture implements ScopedFold {
    private static final ObjectMapper JSON=new ObjectMapper();
    private final ScopedExecution execution;private final TaskDiscussionCaptureOrigin.Original original;
    private final NativeSampleResponseDecoder decoder;private final NativeCaptureCoverage coverage;
    private final List<ScopedOperation> operations=new ArrayList<>();private boolean incomplete;
    DiscussionScopedSampleCapture(ScopedExecution execution,TaskDiscussionCaptureOrigin.Original original,NativeSampleResponseDecoder decoder) {
        this.execution=execution;this.original=original;this.decoder=decoder;
        this.coverage=NativeCaptureCoverage.forDiscussion(execution.captureId(),original);
    }
    @Override public void accept(UsageCaptureProjection.Row row) {
        if(row.sourceRevision()==null){incomplete=true;return;}
        Map<?,?> envelope=JSON.readValue(row.evidenceJson(),Map.class);
        if(!row.evidenceSha256().equals(NativeCaptureEvidence.digest(envelope))||!execution.execution().equals(envelope.get("executionId"))
                ||!execution.run().equals(envelope.get("runId"))||!execution.captureId().equals(envelope.get("captureId"))
                ||!row.recordId().equals(envelope.get("recordId"))||!row.sourceRevision().equals(envelope.get("sourceRevision")))
            throw new IllegalStateException("Damaged original discussion evidence");
        coverage.accept(row);
        if("RESPONSE".equals(envelope.get("kind"))) {
            var response=new Response(execution.memberRevision(),execution.captureId(),execution.captureRevision(),row.recordId(),row.sourceRevision(),
                    row.evidenceSha256(),row.evidenceJson(),execution.execution(),execution.run(),"RESPONSE",false);
            var fact=decoder.decode(response);if(fact==null){incomplete=true;return;}
            operations.add(new ScopedOperation(original.configuration().routeRefs().getFirst(),
                    new Operation(execution.memberRevision(),execution.captureId(),execution.captureRevision(),row.recordId(),row.sourceRevision(),fact)));
        }
    }
    @Override public ScopedCapture finish() {
        if(coverage.finish().state()!=UsageCaptureProjection.Coverage.COMPLETE||incomplete||operations.isEmpty())return null;
        var actual=coverage.costConfiguration();
        if(!original.configuration().equals(actual))return null;
        return new ScopedCapture(ScopedSource.DISCUSSION,actual.sha256(),operations);
    }
}
