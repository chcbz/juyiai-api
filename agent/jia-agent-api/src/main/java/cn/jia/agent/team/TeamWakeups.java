package cn.jia.agent.team;

import java.util.List;

/** Task scheduler port, not an HTTP endpoint. Hints carry no credential, material or price.
 * Poll a bounded batch per configured tenant/client and kind. Process each outside the scan
 * transaction; duplicate hints are harmless. A failing hint must not stop the rest of the page. */
public interface TeamWakeups {
    enum Kind { RECRUIT, INIT }
    record Due(Kind kind,TeamScope scope,String ref,long version,long at) {}
    enum Outcome { SUPERSEDED, EXPIRED, SIGNED, INITIALIZED }
    List<Due> due(String tenantId,String clientId,Kind kind,int limit);
    Outcome process(Due hint);
}
