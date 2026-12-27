package cn.jia.chat.service;

import cn.jia.agent.team.*;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class TeamChatServiceTest {
    @Test void revisionRequiresExplicitTargetsAndCountsCodePoints() {
        var ref = new TeamAccess.Delivery("d", "1", "b".repeat(64));
        for (var ids : List.of(List.<String>of(), List.of("shots", "shots"), List.of(" "))) {
            assertThrows(TeamPortException.class, () -> TeamChatService.validate(
                    new TeamAccess.Revision("p", 1, 2, ref, ids, "修改")));
        }
        for (String text : List.of(" ", "\ud800", "💡".repeat(501))) {
            assertThrows(TeamPortException.class, () -> TeamChatService.validate(
                    new TeamAccess.Revision("p", 1, 2, ref, List.of("shots"), text)));
        }
        TeamChatService.validate(new TeamAccess.Revision("p", 1, 2, ref, List.of("shots"), "💡".repeat(500)));
    }
}
