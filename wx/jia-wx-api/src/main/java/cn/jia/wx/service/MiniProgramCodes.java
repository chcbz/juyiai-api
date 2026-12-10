package cn.jia.wx.service;

/** Trusted backend port. Callers authorize their own business resource. */
public interface MiniProgramCodes {
    record Image(String mime, byte[] bytes) {}
    Image generate(String appId, String page, String scene, boolean transparent);
    final class Unavailable extends RuntimeException {
        public Unavailable(String reason) { super(reason); }
    }
}
