package cn.jia.agent.schedules;

import cn.jia.agent.mapper.ToolScheduleMapper.Pending;
import cn.jia.agent.service.HallRequestDraftService.OwnerScope;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.Map;

/** Delivery only: send the accepted matter output to a verified recipient. No user-supplied URLs. */
@Component
public class ScheduleDelivery {
    private final String endpoint;
    private final String token;
    private final String wechatContact;
    private final JsonMapper json=JsonMapper.builder().build();
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    public ScheduleDelivery(@Value("${jia.agent.schedule-delivery.endpoint:}") String endpoint, @Value("${jia.agent.schedule-delivery.token:}") String token,
                            @Value("${jia.agent.schedule-delivery.wechat-contact:}") String wechatContact) {
        this.wechatContact=wechatContact;
        this.endpoint=endpoint; this.token=token;
    }
    String wechatContact() { return wechatContact; }
    boolean configured() { return endpoint.startsWith("https://") && !token.isBlank(); }

    String deliver(OwnerScope s,String id,Pending d,String content) {
        if (!configured()) return "UNCONFIGURED";
        try {
            String body=json.writeValueAsString(Map.of("tenantId",s.tenantId(),"clientId",s.clientId(),
                    "ownerJiacn",s.ownerJiacn(),"taskId",d.taskId(),"content",content,"scheduledAt",d.at(),
                    "channel",d.channel(),"account",d.account(),"expiresAt",ToolSchedules.endExclusive(d.endDate())));
            var request=HttpRequest.newBuilder(URI.create(endpoint)).timeout(Duration.ofSeconds(30))
                    .header("Authorization","Bearer "+token).header("Content-Type","application/json")
                    .header("Idempotency-Key",id+":"+d.at()).POST(HttpRequest.BodyPublishers.ofString(body)).build();
            int status=http.send(request,HttpResponse.BodyHandlers.discarding()).statusCode();
            if(status==202) return "ACCEPTED";
            return status>=400 && status<500 ? "REJECTED" : "UNKNOWN";
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt(); return "UNKNOWN";
        } catch (Exception unavailable) { return "UNKNOWN"; }
    }
}
