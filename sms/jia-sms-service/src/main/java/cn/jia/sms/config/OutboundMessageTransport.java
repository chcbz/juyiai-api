package cn.jia.sms.config;

import cn.jia.sms.service.MessageTransport;
import cn.jia.sms.service.SmsServiceProvider;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.json.JsonMapper;

/** Credentials and destination adapters stay outside agent execution and conversation history. */
@Component
public final class OutboundMessageTransport implements MessageTransport {
    private final SmsExternalEmailClient email;
    private final ObjectProvider<SmsServiceProvider> sms;
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final JsonMapper json=JsonMapper.builder().build();
    @Value("${jia.message.smtp.host:}") String host;
    @Value("${jia.message.smtp.from:}") String from;
    @Value("${jia.message.smtp.username:}") String username;
    @Value("${jia.message.smtp.password:}") String password;
    @Value("${sms.aliyun.accessKeyId:}") String keyId;
    @Value("${sms.aliyun.accessKeySecret:}") String keySecret;
    @Value("${jia.message.sms.template:}") String template;
    @Value("${jia.message.sms.signature:}") String signature;
    @Value("${jia.message.wechat.endpoint:}") String endpoint;
    @Value("${jia.message.wechat.token:}") String token;

    public OutboundMessageTransport(SmsExternalEmailClient email,
            @Qualifier("aliyunSmsService") ObjectProvider<SmsServiceProvider> sms) {
        this.email=email; this.sms=sms;
    }
    @Override public boolean configured(String channel) {
        return switch(channel) {
            case "EMAIL" -> !host.isBlank() && !from.isBlank() && !username.isBlank() && !password.isBlank();
            case "SMS" -> !keyId.isBlank() && !keySecret.isBlank() && !template.isBlank() && !signature.isBlank() && sms.getIfAvailable()!=null;
            case "WECHAT" -> endpoint.startsWith("https://") && !token.isBlank();
            default -> false;
        };
    }
    @Override public Outcome send(String operation,String channel,String account,String title,String content,long expiresAt) {
        if(TransactionSynchronizationManager.isActualTransactionActive()) throw new IllegalStateException("Provider in transaction");
        if(System.currentTimeMillis()>=expiresAt) return Outcome.EXPIRED;
        if(!configured(channel)) return Outcome.UNCONFIGURED;
        try {
            return switch(channel) {
                case "EMAIL" -> email.sendPlain(title,content,from,account,username,password,host) ? Outcome.ACCEPTED : Outcome.UNKNOWN;
                case "SMS" -> {
                    var result=sms.getObject().sendSmsTemplate(account,template,signature,Map.of("title",title,"content",content),null,null,null);
                    yield result.isSuccess()?Outcome.ACCEPTED:result.getCode()==null?Outcome.UNKNOWN:Outcome.REJECTED;
                }
                case "WECHAT" -> sendFriend(operation,account,title,content,expiresAt);
                default -> Outcome.REJECTED;
            };
        } catch(InterruptedException interrupted) {
            Thread.currentThread().interrupt();return Outcome.UNKNOWN;
        } catch(Exception uncertain) { return Outcome.UNKNOWN; }
    }
    // A verified personal-contact connector, never an Official Account/openid or a caller-supplied URL.
    private Outcome sendFriend(String operation,String account,String title,String content,long expiresAt) throws Exception {
        var body=json.writeValueAsBytes(Map.of("account",account,"title",title,"content",content,
                "requireFriend",true,"expiresAt",expiresAt));
        var request=HttpRequest.newBuilder(URI.create(endpoint)).timeout(Duration.ofSeconds(20))
                .header("Authorization","Bearer "+token).header("Content-Type","application/json")
                .header("Idempotency-Key",operation).POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
        int status=http.send(request,HttpResponse.BodyHandlers.discarding()).statusCode();
        return status==202?Outcome.ACCEPTED:status>=400 && status<500?Outcome.REJECTED:Outcome.UNKNOWN;
    }
}
