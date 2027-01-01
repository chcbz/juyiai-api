package cn.jia.economy.task;

import cn.jia.economy.service.EconomyScope;
import java.util.List;

/** Internal only. The caller locks the authenticated provider and resolves the current binding. */
public interface TeamEarnings {
    record Provider(String ownerJiacn, String agentId, long bindingId) {}
    record Credit(long postedAt, String status, long netWen) {}
    record Cursor(long postedAt, long rowId) {}
    record Page(List<Credit> rows, Cursor nextCursor) {}

    Page posted(EconomyScope scope, Provider provider, Cursor before, int limit);
}
