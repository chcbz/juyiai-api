package cn.jia.agent.service.recommendation;

import cn.jia.agent.hosting.HostingRentHttp.Actor;
import cn.jia.agent.service.TaskFeatureEncoder;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;
import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/** Shared by independent task queries, only after task authorization. No raw text in completed cache. */
@Service
final class TaskQueryVectors {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(TaskQueryVectors.class);
    private record Key(String tenant, String client, String owner, String template,
                       String sha256, TaskFeatureEncoder.Identity identity) { }
    private record Entry(long created, TaskFeatureEncoder.Vector vector) { }
    private final Map<Key, Entry> ready = new LinkedHashMap<>(16, 0.75f, true);
    private final Map<Key, Flight> pending = new HashMap<>();
    // At most one extra wave of distinct inputs. Waiting uses no encoder or scheduler thread.
    private final LinkedHashMap<Key, Flight> waiting = new LinkedHashMap<>();
    private static final class Flight {
        final Sinks.One<Boolean> admission;
        final Mono<TaskFeatureEncoder.Vector> result;
        int subscribers;

        Flight(Mono<TaskFeatureEncoder.Vector> producer, Observation wait) {
            admission = wait == null ? null : Sinks.one();
            // Only an admitted producer outlives a cancelled subscriber. Empty means abandoned.
            result = admission == null ? producer.cache() : admission.asMono()
                    .doOnSuccess(ok -> wait.lowCardinalityKeyValue("outcome", ok == null ? "cancelled" : "admitted").stop())
                    .flatMap(ignored -> producer).cache();
        }
    }
    private record Lookup(String path, Mono<TaskFeatureEncoder.Vector> result) { }
    private final TaskFeatureEncoder encoder;
    private final ObservationRegistry observations;
    private final int capacity, concurrency;
    private final long ttlNanos;

    TaskQueryVectors(TaskFeatureEncoder encoder, int capacity, int concurrency, Duration ttl) {
        this(encoder, capacity, concurrency, ttl, java.util.Optional.empty());
    }
    @Autowired TaskQueryVectors(TaskFeatureEncoder encoder,
            @Value("${jia.agent.task-feature.cache-entries:256}") int capacity,
            @Value("${jia.agent.task-feature.max-inflight:8}") int concurrency,
            @Value("${jia.agent.task-feature.cache-ttl:PT10M}") Duration ttl, java.util.Optional<ObservationRegistry> registry) {
        this.observations = registry.orElse(ObservationRegistry.NOOP);
        this.encoder = encoder;
        if (capacity < 1 || concurrency < 1 || ttl.isNegative() || ttl.isZero())
            throw new IllegalArgumentException("invalid task feature cache configuration");
        this.capacity = capacity; this.concurrency = concurrency; this.ttlNanos = ttl.toNanos();
    }

    TaskFeatureEncoder.Identity identity() { return encoder.identity(); }

    Mono<TaskFeatureEncoder.Vector> encode(Actor actor, TaskRetrievalText input) {
        return encode(actor, input, "recommendation");
    }
    Mono<TaskFeatureEncoder.Vector> encodeQuote(Actor actor, TaskRetrievalText input) {
        return encode(actor, input, "quote");
    }
    private Mono<TaskFeatureEncoder.Vector> encode(Actor actor, TaskRetrievalText input, String operation) {
        return Mono.defer(() -> {
            var span = Observation.createNotStarted("cyf.task.feature.cache", observations)
                    .lowCardinalityKeyValue("operation", operation).start();
            String path = "error";
            try {
                var found = lookup(new Key(actor.tenantId(), actor.clientId(), actor.ownerJiacn(),
                        TaskRetrievalText.VERSION, input.sha256(), encoder.identity()), input, operation);
                path = found.path(); return found.result();
            } finally { span.lowCardinalityKeyValue("path", path).stop(); }
        });
    }
    private synchronized Lookup lookup(Key key, TaskRetrievalText input, String operation) {
        var entry = ready.get(key);
        if (entry != null) {
            if (System.nanoTime() - entry.created() < ttlNanos) return new Lookup("hit", Mono.just(entry.vector()));
            ready.remove(key);
        }
        var existing = pending.get(key);
        if (existing != null) return subscribe(key, existing, "join");
        if (waiting.size() >= concurrency) return new Lookup("saturated", Mono.error(new TaskFeatureEncoder.Unavailable()));
        boolean queued = pending.size() - waiting.size() >= concurrency;
        var wait = queued ? Observation.createNotStarted("cyf.task.feature.queue", observations)
                .lowCardinalityKeyValue("operation", operation).start() : null;
        var flight = new Flight(producer(key, input, operation, queued), wait);
        pending.put(key, flight);
        if (queued) waiting.put(key, flight);
        return subscribe(key, flight, queued ? "queued" : "miss");
    }

    private Lookup subscribe(Key key, Flight flight, String path) {
        if (flight.admission == null) return new Lookup(path, flight.result);
        flight.subscribers++;
        return new Lookup(path, flight.result.doOnCancel(() -> cancelWait(key, flight)));
    }

    private void cancelWait(Key key, Flight flight) {
        synchronized (this) {
            if (--flight.subscribers != 0 || !waiting.remove(key, flight)) return;
            pending.remove(key);
        }
        flight.admission.tryEmitEmpty();
    }

    private Mono<TaskFeatureEncoder.Vector> producer(Key key, TaskRetrievalText input, String operation, boolean queued) {
        long requested = System.nanoTime();
        return Mono.fromCallable(() -> {
            if (queued) {
                synchronized (this) {
                    // The last waiter may have left between promotion and scheduler dispatch.
                    if (pending.get(key).subscribers == 0) throw new TaskFeatureEncoder.Unavailable();
                }
            }
            if (!key.identity().equals(encoder.identity())) throw new TaskFeatureEncoder.Unavailable();
            // Only the shared producer is measured; waiters do not count as extra external calls.
            var span = Observation.createNotStarted("cyf.task.feature.encode", observations)
                    .lowCardinalityKeyValue("operation", operation).start();
            long started = System.nanoTime();
            String outcome = "error";
            try {
                var v = encoder.encode(input.text());
                if (v == null || !key.identity().equals(v.identity())) throw new TaskFeatureEncoder.InvalidResult();
                outcome = "ok"; return v;
            } catch (TaskFeatureEncoder.InvalidResult invalid) { outcome = "invalid"; throw invalid; }
            finally {
                long finished = System.nanoTime();
                span.lowCardinalityKeyValue("outcome", outcome).stop();
                if (finished - requested >= 800_000_000L) {
                    LOG.info("slow_task_feature_producer operation={} outcome={} before_encode_ms={} encode_ms={}",
                            operation, outcome, (started - requested) / 1_000_000, (finished - started) / 1_000_000);
                }
            }
        }).subscribeOn(Schedulers.boundedElastic())
                .doOnSuccess(v -> finish(key, v)).doOnError(e -> finish(key, null));
    }

    private void finish(Key key, TaskFeatureEncoder.Vector value) {
        Map.Entry<Key, Flight> next;
        synchronized (this) {
            if (value != null) {
                ready.put(key, new Entry(System.nanoTime(), value));
                if (ready.size() > capacity) ready.remove(ready.keySet().iterator().next());
            }
            pending.remove(key);
            next = waiting.pollFirstEntry();
        }
        // Reserve the released slot before waking the next producer, outside the cache lock.
        if (next != null) next.getValue().admission.tryEmitValue(true);
    }
}
