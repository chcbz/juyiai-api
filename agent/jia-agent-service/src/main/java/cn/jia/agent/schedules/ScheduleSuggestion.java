package cn.jia.agent.schedules;

import cn.jia.agent.mapper.ActionProposalMapper.Message;
import cn.jia.chat.service.ConversationProposal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Map;
import tools.jackson.databind.ObjectMapper;

/** Projection of one persisted assistant final. Never infer an action from user text. */
public record ScheduleSuggestion(String messageId,String kind,String unit,Integer day,String time,String instruction) {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final ZoneId BEIJING = ZoneId.of("Asia/Shanghai");

    static ScheduleSuggestion fromFinal(Message row, boolean editable) {
        if (row.proposal() == null || row.proposal().length() > 4096 || row.createdAt() == null) return null;
        ConversationProposal p;
        try {
            p = ConversationProposal.read(JSON.readValue(row.proposal(), Map.class));
        } catch (tools.jackson.core.JacksonException invalid) {
            return null;
        }
        if (p == null) return null;
        if (p.kind().equals("COMMISSION_RESCHEDULE")) {
            return editable ? new ScheduleSuggestion(row.id(), p.kind(), null, null, p.time(), null) : null;
        }
        // The current editor interprets ONCE as tomorrow; never shift yesterday's request forward.
        if (p.unit().equals("ONCE") && !LocalDate.ofInstant(Instant.ofEpochMilli(row.createdAt()), BEIJING)
                .equals(LocalDate.now(BEIJING))) return null;
        return new ScheduleSuggestion(row.id(), p.kind(), p.unit(), p.day() == 0 ? null : p.day(), p.time(), p.instruction());
    }
}
