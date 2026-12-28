package cn.jia.agent.team;

/** Safe to project: never attach the JSON body, binding, wallet or a private file locator. */
public class TeamFailure extends TeamPortException {
    private final String code;
    public TeamFailure(String code) { super(code); this.code=code; }
    public final String code() { return code; }
    public final int status() {
        return switch (code) {
            case "TEAM_INVALID" -> 400;
            case "TEAM_NOT_FOUND" -> 404;
            case "TEAM_LIMIT" -> 429;
            case "TEAM_UNAVAILABLE" -> 503;
            default -> 409;
        };
    }
    public static TeamFailure invalid() { return new TeamFailure("TEAM_INVALID"); }
    public static TeamFailure missing() { return new TeamFailure("TEAM_NOT_FOUND"); }
    public static TeamFailure stale() { return new TeamFailure("PLAN_STALE"); }
    public static TeamFailure unavailable() { return new TeamFailure("TEAM_UNAVAILABLE"); }
    public static void require(boolean ok) { if (!ok) throw invalid(); }
}
