package cn.jia.sms.config;

import cn.jia.sms.entity.SmsSendResult;
import cn.jia.sms.service.SmsServiceProvider;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import static cn.jia.sms.service.MessageTransport.Outcome.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class OutboundMessageTransportTest {
    final SmsExternalEmailClient email=mock(SmsExternalEmailClient.class);
    final ObjectProvider<SmsServiceProvider> sms=mock(ObjectProvider.class);
    final OutboundMessageTransport adapter=new OutboundMessageTransport(email,sms);
    @Test void noProviderWhenExpiredOrPersonalConnectorMissing(){
        adapter.endpoint="";adapter.token="";
        assertEquals(UNCONFIGURED,adapter.send("k","WECHAT","friend","标题","内容",Long.MAX_VALUE));
        assertEquals(EXPIRED,adapter.send("k","SMS","12345678","标题","内容",1));
        verifyNoInteractions(email,sms);
    }
    @Test void sendsOnlyPlainMailAndConfiguredTemplate(){
        adapter.host="smtp.example.org";adapter.from="sender@example.org";adapter.username="user";adapter.password="test";
        when(email.sendPlain("标题","<a>",adapter.from,"to@example.org","user","test",adapter.host)).thenReturn(true);
        assertEquals(ACCEPTED,adapter.send("k","EMAIL","to@example.org","标题","<a>",Long.MAX_VALUE));
        var gateway=mock(SmsServiceProvider.class);adapter.keyId="test";adapter.keySecret="test";adapter.template="T";adapter.signature="S";
        when(sms.getIfAvailable()).thenReturn(gateway);when(sms.getObject()).thenReturn(gateway);
        var result=new SmsSendResult();result.setSuccess(true);
        when(gateway.sendSmsTemplate("12345678","T","S",Map.of("title","标题","content","内容"),null,null,null)).thenReturn(result);
        assertEquals(ACCEPTED,adapter.send("k","SMS","12345678","标题","内容",Long.MAX_VALUE));
        result.setSuccess(false);assertEquals(UNKNOWN,adapter.send("k","SMS","12345678","标题","内容",Long.MAX_VALUE));
    }
}
