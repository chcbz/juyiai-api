package cn.jia.agent.service.impl.team.core;

import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;
import static cn.jia.agent.service.impl.team.core.TeamFailure.*;

/** UTF-8 byte order, not UTF-16 natural order. Semantic sets are ordered by their owner before encoding. */
public final class TeamJson {
    private TeamJson() {}
    private static final JsonMapper JSON = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    public static final Comparator<String> UTF8 = (a,b) -> Arrays.compareUnsigned(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    public static Map<String,Object> object(String raw) {
        try {
            Map<String,Object> value = JSON.readValue(raw, new TypeReference<>() {});
            canonical(value);
            return value;
        } catch (Exception malformed) { throw invalid(); }
    }
    public static <T> T read(String raw, Class<T> type) {
        try { return JSON.readValue(raw, type); }
        catch (Exception damaged) { throw unavailable(); }
    }
    public static String canonical(Object value) {
        var out = new StringBuilder();
        encode(out, JSON.convertValue(value, Object.class), 0);
        return out.toString();
    }
    public static String digest(Object value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical(value).getBytes(StandardCharsets.UTF_8))); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
    private static void encode(StringBuilder out, Object v, int depth) {
        require(depth < 40);
        if (v instanceof Map<?,?> map) {
            out.append('{');
            boolean comma = false;
            for (String k : map.keySet().stream().map(String.class::cast).sorted(UTF8).toList()) {
                if (comma) out.append(',');
                quote(out,k); out.append(':'); encode(out,map.get(k),depth+1);
                comma = true;
            }
            out.append('}');
        } else if (v instanceof List<?> list) {
            out.append('[');
            for (int i=0;i<list.size();i++) {
                if (i!=0) out.append(',');
                encode(out,list.get(i),depth+1);
            }
            out.append(']');
        } else if (v instanceof String text) quote(out,text);
        else if (v instanceof Integer || v instanceof Long || v instanceof Boolean) out.append(v);
        else throw invalid();
    }
    private static void quote(StringBuilder out, String text) {
        out.append('"');
        text.codePoints().forEach(c -> {
            require(c < 0xd800 || c > 0xdfff);
            if (c < 32) out.append("\\u00").append(HexFormat.of().toHexDigits((byte)c));
            else {
                if (c=='"' || c=='\\') out.append('\\');
                out.appendCodePoint(c);
            }
        });
        out.append('"');
    }
}
