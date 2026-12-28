package cn.jia.agent.team;

import java.util.Map;
import static cn.jia.agent.team.TeamFailure.*;

/** Closed team commands share scalar validation; no number/string coercion. */
public final class TeamFields {
    private TeamFields() { }
    public static String text(Map<String,?> m, String key) {
        if (!(m.get(key) instanceof String s) || !TeamPlan.id(s)) throw invalid();
        return s;
    }
    public static long decimal(Map<String,?> m, String key) {
        String value = text(m,key);
        require(value.matches("0|[1-9][0-9]{0,18}"));
        try { return Long.parseLong(value); } catch (NumberFormatException overflow) { throw invalid(); }
    }
    @SuppressWarnings("unchecked") public static Map<String,Object> map(Object o) {
        if (!(o instanceof Map<?,?>)) throw invalid();
        return (Map<String,Object>)o;
    }
}
