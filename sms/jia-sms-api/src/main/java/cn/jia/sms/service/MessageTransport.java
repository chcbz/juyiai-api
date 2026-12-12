package cn.jia.sms.service;

/** One provider attempt. ACCEPTED is not evidence of delivery to a device. */
public interface MessageTransport {
    enum Outcome { ACCEPTED, REJECTED, UNKNOWN, UNCONFIGURED, EXPIRED }
    boolean configured(String channel);
    Outcome send(String operation, String channel, String account, String title, String content, long expiresAt);
}
