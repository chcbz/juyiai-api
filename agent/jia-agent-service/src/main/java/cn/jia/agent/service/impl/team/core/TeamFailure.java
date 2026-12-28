package cn.jia.agent.service.impl.team.core;

/** Safe to project: never attach the JSON body, binding, wallet or a private file locator. */
public final class TeamFailure extends cn.jia.agent.team.TeamPortException {
    private final String code;
    private final boolean readinessPending;
    public TeamFailure(String code) { this(code,false); }
    private TeamFailure(String code,boolean readinessPending) {
        super(code); this.code=code; this.readinessPending=readinessPending;
    }
    // Internal recovery hint only. Preserve the public error code for each gate.
    static TeamFailure waitingForRuntime() { return new TeamFailure("PLAN_STALE",true); }
    static TeamFailure waitingForDispatch() { return new TeamFailure("TEAM_UNAVAILABLE",true); }
    boolean readinessPending() { return readinessPending; }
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
