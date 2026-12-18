package cn.jia.chat.service;

import java.util.Map;
import java.util.Set;

/** Optional final-message projection, never a dispatch, price or consent. */
public record ConversationProposal(String kind, String unit, int day, String time, String instruction) {
    private static final Set<String> FIELDS = Set.of("kind", "unit", "day", "time", "instruction");

    public static ConversationProposal read(Object raw) {
        if (!(raw instanceof Map<?, ?> m) || !FIELDS.equals(m.keySet())
                || !(m.get("kind") instanceof String kind) || !(m.get("unit") instanceof String unit)
                || !(m.get("day") instanceof Integer day) || !(m.get("time") instanceof String time)
                || !time.matches("(?:[01][0-9]|2[0-3]):[0-5][0-9]") || !(m.get("instruction") instanceof String text)) return null;
        if (kind.equals("COMMISSION_RESCHEDULE")) {
            return unit.equals("KEEP") && day == 0 && text.isEmpty() ? new ConversationProposal(kind, unit, day, time, text) : null;
        }
        if (!kind.equals("COMMISSION_CREATE") || text.strip().length() < 2 || text.length() > 500
                || text.contains("://") || text.chars().anyMatch(Character::isISOControl)) return null;
        boolean valid = switch (unit) {
            case "WEEKS" -> day >= 1 && day <= 7;
            case "MONTHS" -> day >= 1 && day <= 31;
            case "ONCE", "DAYS" -> day == 0;
            default -> false;
        };
        return valid ? new ConversationProposal(kind, unit, day, time, text.strip()) : null;
    }
}
