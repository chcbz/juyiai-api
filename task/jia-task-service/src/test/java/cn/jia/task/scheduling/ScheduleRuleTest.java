package cn.jia.task.scheduling;

import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ScheduleRuleTest {
    long at(String iso) { return Instant.parse(iso+":00Z").toEpochMilli(); }
    final long start=at("2026-01-01T00:00");
    @Test void fixedIntervalsDoNotDriftOrReplayBacklog() {
        var data=new HashMap<String,Object>(Map.of("mode","INTERVAL","start","2026-01-01T08:00","every",90,"unit","MINUTES","count",2));
        var c=ScheduleRule.parse(data).calculator();
        long step=5400000;
        assertEquals(List.of(start,start+step),c.preview(start-1,0));
        assertEquals(new ScheduleCalculator.Decision(true,null),c.advance(start,start+step*100,1));
        data.put("misfire","SKIP"); c=ScheduleRule.parse(data).calculator();
        assertEquals(new ScheduleCalculator.Decision(false,start+step*101),c.advance(start,start+step*100,1));
        assertTrue(c.advance(start,start+5,1).emit());
    }
    @Test void calendarDeduplicatesLastDayAndSkipsMissingDates() {
        var c=ScheduleRule.parse(Map.of("mode","CALENDAR","start","2026-01-01T08:00","unit","MONTHS",
                "days",List.of(31,"LAST"),"times",List.of("10:00","09:00"),"endDate","2026-02-28")).calculator();
        assertEquals(List.of(at("2026-01-31T01:00"),at("2026-01-31T02:00"),at("2026-02-28T01:00"),at("2026-02-28T02:00")),c.preview(start,0));
        assertFalse(c.advance(at("2026-02-28T02:00"),at("2026-02-28T16:00"),0).emit());
        var months=ScheduleRule.parse(Map.of("mode","INTERVAL","start","2026-01-31T08:00","unit","MONTHS","every",1));
        assertEquals(at("2026-03-31T00:00"),months.calculator().next(months.start(),0));
    }
    @Test void weeklyMultipleDaysAndOnce() {
        var c=ScheduleRule.parse(Map.of("mode","CALENDAR","start","2026-01-01T08:00","unit","WEEKS","days",List.of(1,4),"times",List.of("08:00"))).calculator();
        assertEquals(at("2026-01-05T00:00"),c.next(start,0));
        assertEquals(List.of(start),ScheduleRule.parse(Map.of("mode","ONCE","start","2026-01-01T08:00")).calculator().preview(start-1,0));
    }
    @Test void dstSkipsGapsAndOnlyFiresOnceDuringOverlap() {
        var c=ScheduleRule.parse(Map.of("mode","CALENDAR","start","2026-01-01T00:00","zone","America/New_York","unit","DAYS","times",List.of("01:30","02:30"))).calculator();
        assertEquals(at("2026-03-09T05:30"),c.next(at("2026-03-08T06:30"),0));
        assertEquals(at("2026-11-01T07:30"),c.next(at("2026-11-01T05:30"),0));
    }
    @Test void rejectsUnknownSemantics() {
        for(var data: List.<Map<String,Object>>of(Map.of("mode","CRON"), Map.of("mode","ONCE","start","2026-01-01T08:00","handler","x"),
                Map.of("mode","ONCE","start","2026-01-01T08:00","zone","unknown"),Map.of("mode","INTERVAL","start","2026-01-01T08:00","every",0,"unit","MINUTES")))
            assertThrows(IllegalArgumentException.class,()->ScheduleRule.parse(data));
    }
}
