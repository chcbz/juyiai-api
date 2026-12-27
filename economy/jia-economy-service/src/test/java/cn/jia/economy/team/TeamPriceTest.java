package cn.jia.economy.team;

import cn.jia.economy.task.TeamBilling.Member;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class TeamPriceTest {
    private final Member copy = new Member("copy", "agt_" + "1".repeat(32), "same", 1);
    private final Member story = new Member("story", "agt_" + "2".repeat(32), "same", 2);
    private final Member faq = new Member("faq", "agt_" + "3".repeat(32), "third", 3);

    @Test void floorEachOfferBeforeSumming() {
        var a = TeamPrice.line(copy, "a", 101, 500);
        var b = TeamPrice.line(story, "b", 59, 500);
        var c = TeamPrice.line(faq, "c", 40, 500);
        assertEquals(List.of(96L,57L,38L), List.of(a.netWen(),b.netWen(),c.netWen()));
        assertEquals(new TeamPrice(160,7), TeamPrice.sum(List.of(a,b),500));
        assertEquals(new TeamPrice(200,9), TeamPrice.sum(List.of(a,c,b),500));
    }

    @Test void wideIntermediateButNeverWrapAnAmount() {
        var big = TeamPrice.line(copy,"a",Long.MAX_VALUE,9999);
        assertEquals(922337203685478L,big.netWen());
        assertEquals(0,TeamPrice.line(copy,"a",Long.MAX_VALUE,0).feeWen());
        assertThrows(RuntimeException.class,()->TeamPrice.line(copy,"a",1,10000));
        assertThrows(RuntimeException.class,()->TeamPrice.line(copy,"a",0,0));
        assertThrows(RuntimeException.class,()->TeamPrice.sum(List.of(big,TeamPrice.line(story,"b",1,9999)),9999));
        assertThrows(RuntimeException.class,()->TeamPrice.sum(List.of(big,big),9999));
    }
}
