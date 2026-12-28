package cn.jia.agent.service.impl.team.core;

import cn.jia.agent.team.TeamFailure;

/** Only the two transient readiness gates get the short mandate retry window. */
final class TeamReadinessPending extends TeamFailure {
    private TeamReadinessPending(String code) { super(code); }
    static TeamReadinessPending runtime() { return new TeamReadinessPending("PLAN_STALE"); }
    static TeamReadinessPending dispatch() { return new TeamReadinessPending("TEAM_UNAVAILABLE"); }
}
