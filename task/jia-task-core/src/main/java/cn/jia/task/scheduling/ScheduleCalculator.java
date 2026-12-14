package cn.jia.task.scheduling;

import java.util.ArrayList;
import java.util.List;
import java.util.function.LongFunction;

/** Pure cursor calculations. The caller persists the decision and its business effect atomically. */
public record ScheduleCalculator(LongFunction<Long> successor, long endExclusive, long limit,
                                 CronSchedule.Misfire misfire) {
    public record Decision(boolean emit, Long next) {}

    public Long next(long after, long completed) {
        if (after >= endExclusive || completed >= limit) return null;
        Long value = successor.apply(after);
        if (value == null || value >= endExclusive) return null;
        if (value <= after) throw new IllegalStateException("Schedule did not advance");
        return value;
    }

    public List<Long> preview(long after, long completed) {
        var result = new ArrayList<Long>();
        while (result.size() < 5) {
            Long due = next(after, completed++);
            if (due == null) break;
            result.add(due);
            after = due;
        }
        return List.copyOf(result);
    }

    public Decision advance(long due, long now, long completed) {
        if (now >= endExclusive || completed >= limit) return new Decision(false, null);
        if (now < due) return new Decision(false, due);
        // Normal dispatch latency is not a miss until the following point is also due.
        Long following = next(due, completed);
        boolean emit = misfire == CronSchedule.Misfire.COALESCE || following == null || following > now;
        return new Decision(emit, next(now, completed + (emit ? 1 : 0)));
    }
}
