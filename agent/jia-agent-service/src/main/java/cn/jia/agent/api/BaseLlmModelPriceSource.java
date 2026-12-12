package cn.jia.agent.api;

import cn.jia.agent.position.PositionSkillException;
import java.nio.charset.StandardCharsets;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.List;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.zip.GZIPInputStream;

/** Exact-model import of the supported tier expression format. No expression execution. */
@Component
public final class BaseLlmModelPriceSource {
    public static final String URL="https://basellm.github.io/llm-metadata/api/newapi/ratio_config-v1-base.json";
    static final String MODELS="https://basellm.github.io/llm-metadata/api/i18n/zh/newapi/models.json";
    static final String VENDORS="https://basellm.github.io/llm-metadata/api/i18n/zh/newapi/vendors.json";
    private static final BigDecimal USD_TO_CNY=new BigDecimal("6.6879"); // Existing CYF public-reference conversion, not live FX.
    private static final String RATE="((?:0|[1-9][0-9]{0,8})(?:\\.[0-9]{1,10})?)";
    private static final String TERMS="p\\s*\\*\\s*"+RATE+"\\s*\\+\\s*cr\\s*\\*\\s*"+RATE
            +"\\s*\\+\\s*cc\\s*\\*\\s*"+RATE+"\\s*\\+\\s*cc12h\\s*\\*\\s*"+RATE
            +"(?:\\s*\\+\\s*ai\\s*\\*\\s*"+RATE+")?\\s*\\+\\s*c\\s*\\*\\s*"+RATE;
    private static final Pattern EXPRESSION=Pattern.compile("^len\\s*<=\\s*([1-9][0-9]{0,8})\\s*\\?\\s*tier\\(\"[a-zA-Z0-9_]+\",\\s*"
            +TERMS+"\\s*\\)\\s*:\\s*tier\\(\"[a-zA-Z0-9_]+\",\\s*"+TERMS+"\\s*\\)$");
    private static final String[] CATEGORIES={"INPUT","CACHED_INPUT","cc","cc12h","ai","OUTPUT"};
    private static final int MAX_BYTES=2*1024*1024;
    private final HttpClient http;

    BaseLlmModelPriceSource() {
        this(0);
    }

    @Autowired
    BaseLlmModelPriceSource(@Value("${jia.agent.basellm.local-http-proxy-port:0}") int proxyPort) {
        this.http = newHttpClient(proxyPort);
    }

    static HttpClient newHttpClient(int proxyPort) {
        var builder = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NEVER);
        if (proxyPort != 0) {
            builder.proxy(ProxySelector.of(new InetSocketAddress("127.0.0.1", proxyPort)));
        }
        return builder.build();
    }
    private final JsonMapper json=JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build();

    record Quote(String model,String version,String sourceSha256,long threshold,Map<String,String> shortUsd,Map<String,String> longUsd,Map<String,String> catalog) {
        Map<String,Object> priceData() {
            return Map.of("basis","BASELLM_NEWAPI_ZH_REFERENCE_USD_TO_CNY_6.6879", "shortContextMaxInputTokens",threshold,
                    "yuanPerMillionTokens",yuan(shortUsd),"longContextYuanPerMillionTokens",yuan(longUsd),
                    "catalog",catalog,"reference",Map.of("source",URL,"sha256",sourceSha256,"currency","USD",
                            "unit","perMillionTokens","base",shortUsd,"longContext",longUsd));
        }
        private static Map<String,String> yuan(Map<String,String> rates) {
            var result=new TreeMap<String,String>();
            for(var key:List.of("INPUT","CACHED_INPUT","OUTPUT"))
                result.put(key,new BigDecimal(rates.get(key)).multiply(USD_TO_CNY).stripTrailingZeros().toPlainString());
            return result;
        }
    }

    Quote read(String model) {
        var models=fetch(MODELS);var vendors=fetch(VENDORS);var prices=fetch(URL);
        try {
            CompletableFuture.allOf(models,vendors,prices).get(12,java.util.concurrent.TimeUnit.SECONDS);
            return resolve(model,body(models),body(vendors),body(prices));
        } catch(InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new PositionSkillException(503,"MODEL_PRICE_SOURCE_UNAVAILABLE");
        } catch(java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException failure) {
            throw new PositionSkillException(503,"MODEL_PRICE_SOURCE_UNAVAILABLE");
        } finally {for(var pending:List.of(models,vendors,prices))if(!pending.isDone())pending.cancel(true);}
    }
    private CompletableFuture<HttpResponse<byte[]>> fetch(String source){
        var request=HttpRequest.newBuilder(URI.create(source)).timeout(Duration.ofSeconds(12))
                .header("Accept-Encoding", "gzip").GET().build();
        return http.sendAsync(request, response -> {
            if (response.statusCode() != 200) return HttpResponse.BodySubscribers.replacing(new byte[0]);
            var encoding = String.join(",", response.headers().allValues("Content-Encoding"));
            return new BoundedPriceResponse(encoding);
        });
    }
    private static byte[] body(CompletableFuture<HttpResponse<byte[]>> pending){
        var response=pending.join();if(response.statusCode()!=200)throw new PositionSkillException(503,"MODEL_PRICE_SOURCE_UNAVAILABLE");return response.body();
    }
    private JsonNode catalogRow(byte[] bytes,String key,String expected) {
        JsonNode doc;
        try {doc=json.readTree(bytes);}catch(tools.jackson.core.JacksonException invalid){throw new PositionSkillException(503,"MODEL_CATALOG_INVALID");}
        if(doc==null||!doc.path("success").asBoolean(false)||!doc.path("data").isArray())throw new PositionSkillException(503,"MODEL_CATALOG_INVALID");
        JsonNode found=null;
        for(var row:doc.path("data"))if(expected.equals(row.path(key).asText())&&row.path("status").asInt()==1){
            if(found!=null)throw new PositionSkillException(503,"MODEL_CATALOG_AMBIGUOUS");found=row;
        }
        if(found==null)throw new PositionSkillException(404,"MODEL_CATALOG_ENTRY_MISSING");return found;
    }
    Quote resolve(String model,byte[] models,byte[] vendors,byte[] prices){
        var entry=catalogRow(models,"model_name",model);var vendor=entry.path("vendor_name");
        if(!vendor.isTextual()||vendor.asText().isBlank())throw new PositionSkillException(503,"MODEL_CATALOG_INVALID");
        catalogRow(vendors,"name",vendor.asText());var q=parse(prices,model);
        return new Quote(q.model(),q.version(),q.sourceSha256(),q.threshold(),q.shortUsd(),q.longUsd(),Map.of(
                "language","zh","modelSource",MODELS,"vendorSource",VENDORS,"vendor",vendor.asText(),"description",entry.path("description").asText(""),
                "modelsSha256",sha256(models),"vendorsSha256",sha256(vendors)));
    }
    Quote parse(byte[] bytes,String model) {
        JsonNode root;
        try {root=json.readTree(bytes);}
        catch(tools.jackson.core.JacksonException invalid){throw new PositionSkillException(503,"MODEL_PRICE_SOURCE_INVALID");}
        if(root==null || !root.path("success").asBoolean(false))throw new PositionSkillException(503,"MODEL_PRICE_SOURCE_INVALID");
        var data=root.path("data");
        var mode=data.path("billing_mode").path(model);
        var expr=data.path("billing_expr").path(model);
        if(mode.isMissingNode() || expr.isMissingNode())throw new PositionSkillException(404,"MODEL_PRICE_SOURCE_MISSING");
        if(!"tiered_expr".equals(mode.asText()) || !expr.isTextual() || expr.asText().length()>1024)
            throw new PositionSkillException(422,"MODEL_PRICE_FORMAT_UNSUPPORTED");
        var match=EXPRESSION.matcher(expr.asText().strip());
        if(!match.matches())throw new PositionSkillException(422,"MODEL_PRICE_FORMAT_UNSUPPORTED");
        var base=referenceRates(match,2);
        var extended=referenceRates(match,2+CATEGORIES.length);
        if(base.containsKey("ai")!=extended.containsKey("ai"))
            throw new PositionSkillException(422,"MODEL_PRICE_FORMAT_UNSUPPORTED");
        long threshold=Long.parseLong(match.group(1));
        var version="basellm-"+sha256(("v1\n"+model+"\n"+USD_TO_CNY+"\n"+threshold+"\n"+base+"\n"+extended).getBytes(StandardCharsets.UTF_8));
        return new Quote(model,version,sha256(bytes),threshold,Map.copyOf(base),Map.copyOf(extended),Map.of());
    }
    private static TreeMap<String,String> referenceRates(java.util.regex.Matcher match,int startGroup) {
        var rates=new TreeMap<String,String>();
        for(int i=0;i<CATEGORIES.length;i++) {
            var rate=match.group(startGroup+i);
            // New API's ai is audio input, retained in the USD reference only.
            if(rate!=null)rates.put(CATEGORIES[i],new BigDecimal(rate).stripTrailingZeros().toPlainString());
        }
        return rates;
    }
    // Limit both wire and expanded JSON. Hash and parse the actual source JSON, not the gzip stream.
    static byte[] decodeBody(byte[] bytes, String encoding) throws IOException {
        return switch (encoding.strip().toLowerCase(Locale.ROOT)) {
            case "", "identity" -> bytes;
            case "gzip" -> {
                try (var input = new GZIPInputStream(new ByteArrayInputStream(bytes))) {
                    var expanded = input.readNBytes(MAX_BYTES + 1);
                    if (expanded.length > MAX_BYTES) throw new IOException("Expanded price response exceeds bound");
                    yield expanded;
                }
            }
            default -> throw new IOException("Unsupported price response encoding");
        };
    }

    private static final class BoundedPriceResponse implements HttpResponse.BodySubscriber<byte[]> {
        private final CompletableFuture<byte[]> body=new CompletableFuture<>();
        private final ByteArrayOutputStream bytes=new ByteArrayOutputStream();
        private final String encoding;
        private Flow.Subscription upstream;
        BoundedPriceResponse(String encoding) {this.encoding=encoding;}
        @Override public CompletableFuture<byte[]> getBody(){return body;}
        @Override public void onSubscribe(Flow.Subscription subscription){upstream=subscription;upstream.request(1);}
        @Override public void onNext(List<ByteBuffer> chunks) {
            for(var chunk:chunks) {
                if(chunk.remaining()>MAX_BYTES-bytes.size()) {
                    upstream.cancel();body.completeExceptionally(new IOException("Price response exceeds bound"));return;
                }
                var data=new byte[chunk.remaining()];chunk.get(data);bytes.writeBytes(data);
            }
            upstream.request(1);
        }
        @Override public void onError(Throwable failure){body.completeExceptionally(failure);}
        @Override public void onComplete(){
            try { body.complete(decodeBody(bytes.toByteArray(), encoding)); }
            catch (IOException invalid) { body.completeExceptionally(invalid); }
        }
    }

    private static String sha256(byte[] bytes) {
        try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));}
        catch(NoSuchAlgorithmException impossible){throw new IllegalStateException(impossible);}
    }
}
