package cn.jia.agent.news;

import cn.jia.agent.mapper.NewsScheduleMapper.Dispatch;
import cn.jia.agent.service.HallRequestDraftService.OwnerScope;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.Map;

/** Trusted international news provider: search + delivery to a verified recipient. No user-supplied URLs. */
@Component
public class NewsGateway {
    private final String endpoint;
    private final String token;
    private final JsonMapper json=JsonMapper.builder().build();
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    public NewsGateway(@Value("${jia.news.endpoint:}") String endpoint, @Value("${jia.news.token:}") String token) {
        this.endpoint=endpoint; this.token=token;
    }
    boolean configured() { return endpoint.startsWith("https://") && !token.isBlank(); }

    String deliver(OwnerScope s,String id,Dispatch d) {
        if (!configured()) return "UNCONFIGURED";
        try {
            String body=json.writeValueAsString(Map.of("tenantId",s.tenantId(),"clientId",s.clientId(),
                    "ownerJiacn",s.ownerJiacn(),"topic",d.topic(),"period",d.period(),"scheduledAt",d.nextAt(),
                    "channel",d.channel(),"account",d.account(),"expiresAt",NewsSchedules.endExclusive(d.endDate())));
            var request=HttpRequest.newBuilder(URI.create(endpoint)).timeout(Duration.ofSeconds(30))
                    .header("Authorization","Bearer "+token).header("Content-Type","application/json")
                    .header("Idempotency-Key",id+":"+d.nextAt()).POST(HttpRequest.BodyPublishers.ofString(body)).build();
            int status=http.send(request,HttpResponse.BodyHandlers.discarding()).statusCode();
            if(status==202) return "ACCEPTED";
            return status>=400 && status<500 ? "REJECTED" : "UNKNOWN";
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt(); return "UNKNOWN";
        } catch (Exception unavailable) { return "UNKNOWN"; }
    }
}
