package cn.jia.task.scheduling;

import cn.jia.core.util.LunarUtil;
import cn.jia.task.common.TaskConstants;
import cn.jia.task.entity.TaskPlanEntity;
import java.util.Calendar;
import java.util.Set;

/** Sequential legacy projection: keep JVM zone, exclusive end and rolling Calendar.add month clamping. */
public final class TaskPlanRules {
    private TaskPlanRules() {}

    /** Seek the original recurrence, not a new recurrence anchored at edit time. */
    public static Long firstAtOrAfter(ScheduleRule rule, TaskPlanEntity plan, long now) {
        long start=rule.start();
        if (start>=now) return start;
        var calculator=rule.calculator();
        if (now>=calculator.endExclusive() || TaskConstants.TASK_PERIOD_DATE.equals(plan.getPeriod())) return null;
        int period=plan.getPeriod();
        if (period>=Calendar.HOUR_OF_DAY) {
            long step=period==Calendar.HOUR_OF_DAY ? 3600000L : period==Calendar.MINUTE ? 60000L : 1000L;
            long next=Math.addExact(now,Math.floorMod(Math.subtractExact(start,now),step));
            return next<calculator.endExclusive() ? next : null;
        }
        if (TaskConstants.COMMON_YES.equals(plan.getLunar())) {
            var day=Calendar.getInstance();
            day.setTimeInMillis(now);
            var origin=Calendar.getInstance();
            origin.setTimeInMillis(start);
            for (int field:new int[]{Calendar.HOUR_OF_DAY,Calendar.MINUTE,Calendar.SECOND,Calendar.MILLISECOND})
                day.set(field,origin.get(field));
            if (day.getTimeInMillis()>=now) day.add(Calendar.DAY_OF_MONTH,-1);
            return calculator.next(Math.max(start,day.getTimeInMillis()),0);
        }
        // Preserve sequential month-end clamping and DST adjustments.
        Long point=start;
        while (point!=null && point<now) point=calculator.next(point,0);
        return point;
    }

    public static ScheduleRule compile(TaskPlanEntity plan) {
        int period = plan.getPeriod();
        long start = plan.getStartTime();
        boolean once = TaskConstants.TASK_PERIOD_DATE.equals(period);
        boolean lunar = !once && TaskConstants.COMMON_YES.equals(plan.getLunar());
        if (!once && !Set.of(1,2,3,5,11,12,13).contains(period) || lunar && period != 1 && period != 2)
            throw new IllegalArgumentException("Unsupported legacy period");
        long end = once ? Long.MAX_VALUE : Math.max(Math.addExact(start,1),plan.getEndTime());
        var calendar = Calendar.getInstance();
        calendar.setTimeInMillis(start);
        int year=calendar.get(Calendar.YEAR);
        if (calendar.get(Calendar.ERA)!=1 || year<1889 || year>9999)
            throw new IllegalArgumentException("Unsupported plan date");
        var origin = lunar ? LunarUtil.solarToLunar(calendar.getTime()) : null;
        var calculator = new ScheduleCalculator(after -> {
            if (after < start) return start;
            if (once) return null;
            var current = (Calendar)calendar.clone();
            current.setTimeInMillis(after);
            if (!lunar) {
                current.add(period, 1);
                return current.getTimeInMillis();
            }
            while (current.getTimeInMillis() < end) {
                current.add(Calendar.DAY_OF_MONTH, 1);
                if (current.getTimeInMillis() >= end) break;
                var date = LunarUtil.solarToLunar(current.getTime());
                if (date.lunarDay == origin.lunarDay && (period == Calendar.MONTH || date.lunarMonth == origin.lunarMonth))
                    return current.getTimeInMillis();
            }
            return null;
        }, end, Long.MAX_VALUE, CronSchedule.Misfire.COALESCE);
        return new ScheduleRule(calendar.getTimeZone().toZoneId(), start, calculator);
    }
}
