package cn.jia.agent.service.impl.team.core;

/** Safe to project: never attach the JSON body, binding, wallet or a private file locator. */
public final class TeamFailure extends cn.jia.agent.team.TeamPortException {
    private final String code;
    private final boolean runtimePending;
    public TeamFailure(String code) { this(code,false); }
    private TeamFailure(String code,boolean runtimePending) {
        super(code); this.code=code; this.runtimePending=runtimePending;
    }
    // Internal recovery hint only. The caller still sees the original stale-plan contract.
    static TeamFailure waitingForRuntime() { return new TeamFailure("PLAN_STALE",true); }
    boolean runtimePending() { return runtimePending; }
    public String code() { return code; }
    public int status() {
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
