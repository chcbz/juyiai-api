package cn.jia.agent.team;

/** Stable, non-sensitive failure for cross-module callers. Roll back; do not acknowledge an action. */
public abstract class TeamPortException extends RuntimeException {
    protected TeamPortException(String code) { super(code); }
    public abstract String code();
    public abstract int status();
}
