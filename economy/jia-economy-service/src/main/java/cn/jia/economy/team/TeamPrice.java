package cn.jia.economy.team;

import cn.jia.economy.task.TaskBillingException;
import cn.jia.economy.task.TeamBilling.Line;
import cn.jia.economy.task.TeamBilling.Member;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;

import static cn.jia.economy.task.TaskBillingException.Reason.QUOTE_BINDING_CHANGED;

record TeamPrice(long total, long fees) {
    static void require(boolean condition) {
        if (!condition) throw new TaskBillingException(QUOTE_BINDING_CHANGED);
    }

    static void id(String value) {
        require(validId(value));
    }

    static boolean validId(String value) {
        return value != null && !value.isBlank() && value.equals(value.strip()) && value.length() <= 100
                && StandardCharsets.UTF_8.newEncoder().canEncode(value)
                && value.codePoints().noneMatch(Character::isISOControl);
    }

    static boolean validMember(Member m) {
        return m!=null && validId(m.ownerJiacn()) && validId(m.slot()) && m.agentId()!=null
                && m.agentId().matches("agt_[0-9a-f]{32}") && m.bindingId()>0;
    }

    static Line line(Member member, String offer, long gross, int bps) {
        id(offer);
        require(gross > 0 && bps >= 0 && bps < 10000);
        long fee = BigInteger.valueOf(gross).multiply(BigInteger.valueOf(bps))
                .divide(BigInteger.valueOf(10000)).longValueExact();
        return new Line(member, offer, gross, fee, gross - fee);
    }

    static void members(List<Member> members) {
        require(members.size() >= 2 && members.size() <= 8);
        var agents = new HashSet<String>();
        var bindings = new HashSet<Long>();
        String previous = "";
        for (var m : members) {
            require(validMember(m) && m.slot().compareTo(previous) > 0
                    && agents.add(m.agentId()) && bindings.add(m.bindingId()));
            previous = m.slot();
        }
    }

    static TeamPrice sum(List<Line> lines, int bps) {
        members(lines.stream().map(Line::member).toList());
        long total = 0, fees = 0;
        for (var item : lines) {
            require(line(item.member(), item.offerId(), item.grossWen(), bps).equals(item));
            total = Math.addExact(total, item.grossWen());
            fees = Math.addExact(fees, item.feeWen());
        }
        return new TeamPrice(total, fees);
    }
}
