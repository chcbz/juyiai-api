package cn.jia.task.scheduling;

import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.function.LongFunction;
import static cn.jia.task.scheduling.CronSchedule.Misfire;

/** Compiled time rule. Handler identities, recipients and business payloads are never rule fields. */
public record ScheduleRule(ZoneId zone, long start, ScheduleCalculator calculator) {
    public static ScheduleRule cron(ZoneId zone, Misfire policy, LongFunction<Long> successor) {
        return new ScheduleRule(zone, Long.MIN_VALUE, new ScheduleCalculator(successor, Long.MAX_VALUE, Long.MAX_VALUE, policy));
    }

    private static void check(boolean valid) {
        if (!valid) throw new IllegalArgumentException("Invalid schedule rule");
    }
    private static int positive(Object value) {
        check(value instanceof Integer n && n > 0);
        return (Integer)value;
    }
    private static String text(Object value) {
        check(value instanceof String);
        return (String)value;
    }
    private static List<?> list(Object value, int max) {
        check(value instanceof List<?> values && !values.isEmpty() && values.size() <= max);
        return (List<?>)value;
    }
    private static LocalTime time(String value) {
        check(value.matches("[0-9]{2}:[0-9]{2}"));
        return LocalTime.parse(value);
    }
    private static Long point(LocalDateTime local, ZoneId zone) {
        // Skip nonexistent wall times; use only the earlier offset during an overlap.
        var offsets = zone.getRules().getValidOffsets(local);
        return offsets.isEmpty() ? null : local.toInstant(offsets.getFirst()).toEpochMilli();
    }

    /** Strict public vocabulary: internal cron expressions and targets cannot be supplied here. */
    public static ScheduleRule parse(Map<String,Object> data) {
        try {
            var keys = new HashSet<>(data.keySet());
            keys.removeAll(Set.of("mode","zone","start","endDate","count","misfire"));
            ZoneId zone = ZoneId.of(text(data.getOrDefault("zone", "Asia/Shanghai")));
            var policy = Misfire.valueOf(text(data.getOrDefault("misfire", "COALESCE")));
            String raw = text(data.get("start"));
            check(raw.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}"));
            var anchor = LocalDateTime.parse(raw);
            Long start = point(anchor, zone);
            check(start != null && !(data.containsKey("count") && data.containsKey("endDate")));
            long limit = data.containsKey("count") ? positive(data.get("count")) : Long.MAX_VALUE;
            // The public local-date vocabulary and date inputs use four-digit years.
            long end = LocalDate.of(10000,1,1).atStartOfDay(zone).toInstant().toEpochMilli();
            if (data.containsKey("endDate")) {
                String date = text(data.get("endDate"));
                check(date.length() == 10);
                end = LocalDate.parse(date).plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli();
                check(end > start);
            }
            LongFunction<Long> successor = switch (text(data.get("mode"))) {
                case "ONCE" -> {
                    check(!data.containsKey("count"));
                    yield after -> after < start ? start : null;
                }
                case "INTERVAL" -> {
                    keys.removeAll(Set.of("every", "unit"));
                    int every = positive(data.get("every"));
                    ChronoUnit unit = ChronoUnit.valueOf(text(data.get("unit")));
                    yield interval(anchor, zone, start, every, unit);
                }
                case "CALENDAR" -> {
                    keys.removeAll(Set.of("unit", "times"));
                    var times = list(data.get("times"), 1440).stream().map(t -> time(text(t))).distinct().sorted().toList();
                    String unit = text(data.get("unit"));
                    check(Set.of("DAYS","WEEKS","MONTHS","YEARS").contains(unit));
                    int month = 0;
                    if (unit.equals("YEARS")) {
                        keys.remove("month");
                        month = positive(data.get("month"));
                        check(month <= 12);
                    }
                    Set<Integer> days = new HashSet<>();
                    if (!unit.equals("DAYS")) {
                        keys.remove("days");
                        int max = unit.equals("WEEKS") ? 7 : month == 0 ? 31 : Month.of(month).maxLength();
                        for (Object day : list(data.get("days"), max + 1)) {
                            if ("LAST".equals(day) && !unit.equals("WEEKS")) days.add(-1);
                            else { int n = positive(day); check(n <= max); days.add(n); }
                        }
                    }
                    yield calendar(start, zone, times, unit, month, days);
                }
                default -> throw new IllegalArgumentException("Unknown schedule mode");
            };
            check(keys.isEmpty());
            return new ScheduleRule(zone, start, new ScheduleCalculator(successor, end, limit, policy));
        } catch (DateTimeException ex) { throw new IllegalArgumentException("Invalid schedule date or zone", ex); }
    }

    private static LongFunction<Long> interval(LocalDateTime anchor, ZoneId zone, long start, int every, ChronoUnit unit) {
        if (unit == ChronoUnit.MINUTES || unit == ChronoUnit.HOURS) {
            long step = every * unit.getDuration().toMillis();
            return after -> after < start ? start : start + ((after - start) / step + 1) * step;
        }
        check(Set.of(ChronoUnit.DAYS, ChronoUnit.WEEKS, ChronoUnit.MONTHS, ChronoUnit.YEARS).contains(unit));
        return after -> {
            if (after < start) return start;
            long n = unit.between(anchor, Instant.ofEpochMilli(after).atZone(zone).toLocalDateTime()) / every;
            // Always use the original anchor, never drift to February's clamped day.
            for (int i=0; i<400; i++, n++) {
                if (n * every > unit.between(anchor, LocalDateTime.of(10000,1,1,0,0))) break;
                var local = anchor.plus(n * every, unit);
                if (local.getYear() > 9999) break;
                if ((unit == ChronoUnit.MONTHS || unit == ChronoUnit.YEARS)
                        && local.getDayOfMonth() != anchor.getDayOfMonth()) continue;
                Long value = point(local, zone);
                if (value != null && value > after) return value;
            }
            return null;
        };
    }

    private static LongFunction<Long> calendar(long start, ZoneId zone, List<LocalTime> times,
                                               String unit, int month, Set<Integer> days) {
        return after -> {
            LocalDate date = Instant.ofEpochMilli(Math.max(start, after)).atZone(zone).toLocalDate();
            // At most eight years between leap days across a non-leap century.
            for (int i=0; i<366*9 && date.getYear()<=9999; i++, date=date.plusDays(1)) {
                if (month != 0 && date.getMonthValue() != month) continue;
                boolean match = switch (unit) {
                    case "DAYS" -> true;
                    case "WEEKS" -> days.contains(date.getDayOfWeek().getValue());
                    default -> days.contains(date.getDayOfMonth()) || days.contains(-1) && date.getDayOfMonth()==date.lengthOfMonth();
                };
                if (match) for (var time : times) {
                    Long value = point(date.atTime(time), zone);
                    if (value != null && value >= start && value > after) return value;
                }
            }
            return null;
        };
    }
}
