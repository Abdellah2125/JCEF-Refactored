package com.dac.threatdetector.app.bridge;

import com.dac.threatdetector.app.WindowsTheme;
import com.dac.threatdetector.core.ai.AiCommands;
import com.dac.threatdetector.core.ai.AiService;
import com.dac.threatdetector.core.ai.AiTransport;
import com.dac.threatdetector.core.ai.AiTypes;
import com.dac.threatdetector.core.engine.BatchRegistry;
import com.dac.threatdetector.core.engine.CancellationToken;
import com.dac.threatdetector.core.engine.Engine;
import com.dac.threatdetector.core.engine.EventSink;
import com.dac.threatdetector.core.error.ThreatException;
import com.dac.threatdetector.core.model.AnalysisRequest;
import com.dac.threatdetector.core.model.InputType;
import com.dac.threatdetector.core.model.IpcAnalysisResult;
import com.dac.threatdetector.core.service.CsvParser;
import com.dac.threatdetector.core.service.CsvParser.CsvRowItem;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Public bridge object exposed to JavaScript as window.__tdJavaBridge.
 *
 * <p>call() runs on the host UI thread, parses the arguments, and hands all
 * real work to virtual threads. Replies and events go back through a bounded,
 * coalescing outbox drained on the UI thread one {@link BridgeHost#deliver}
 * call per chunk.
 */
public final class Bridge implements AutoCloseable {

    private static final AtomicLong BATCH_SEQUENCE = new AtomicLong();

    private static final Logger LOG = Logger.getLogger(Bridge.class.getName());

    private final BridgeHost host;
    private final ObjectMapper mapper = new ObjectMapper();
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final BatchRegistry registry = new BatchRegistry();
    private final AtomicBoolean pageReady = new AtomicBoolean(false);
    private final AiCommands ai;

    /* --perf diagnostics: FX-thread time spent inside the JS delivery call. */
    private volatile long scriptNanos;
    private volatile long scriptCount;
    private volatile long droppedProgress;
    private volatile long deliveredEvents;

    /* --delivery-- */
    private static final int OUTBOX_CAP = 2000;
    private static final int MAX_CHUNK_EVENTS = 400;
    private static final double CHUNK_TARGET_MS = 8.0;
    private final Set<String> subscribed = ConcurrentHashMap.newKeySet();
    private final Object outboxLock = new Object();
    private final LinkedHashMap<Object, String> outbox = new LinkedHashMap<>();
    private final AtomicLong deliverySeq = new AtomicLong();
    private volatile boolean deliveryReady;
    private boolean deliveryScheduled;
    private int chunkEvents = 64;

    public Bridge(BridgeHost host) {
        this(host, defaultAiConfigPath());
    }

    public Bridge(BridgeHost host, Path aiConfigPath) {
        this.host = host;
        AiService aiService = new AiService(new AiTransport.JdkHttpTransport(), aiConfigPath);
        this.ai = new AiCommands(aiService);
    }

    private static Path defaultAiConfigPath() {
        String appData = System.getenv("APPDATA");
        if (appData != null && !appData.isBlank()) {
            return Path.of(appData, "Threat Detector", "ai-overview.json");
        }
        String home = System.getProperty("user.home", ".");
        return Path.of(home, "Threat Detector", "ai-overview.json");
    }

    public long scriptCount() {
        return scriptCount;
    }

    public long scriptNanos() {
        return scriptNanos;
    }

    public long droppedProgress() {
        return droppedProgress;
    }

    public long deliveredEvents() {
        return deliveredEvents;
    }

    public void setPageReady(boolean ready) {
        pageReady.set(ready);
        if (!ready) {
            detach();
        }
    }

    /** Marks the page as reachable for delivery; called once per load. */
    public void attachPage() {
        deliveryReady = true;
    }

    /** Called from the shim on an internal link click, before the swap. */
    public void navPrepare() {
        host.navPrepare();
    }

    private void detach() {
        synchronized (outboxLock) {
            deliveryReady = false;
            outbox.clear();
            deliveryScheduled = false;
        }
        LOG.fine("Page detached; pending deliveries cleared");
    }

    /** Called from the shim when an event gains or loses its last listener. */
    public void subscribe(String name, boolean on) {
        if (name == null || name.isEmpty()) {
            return;
        }
        if (on) {
            subscribed.add(name);
        } else {
            subscribed.remove(name);
        }
    }

    /** Replaces the whole subscription set (JSON array, from __tdShim.__subs). */
    public void setSubscriptions(String jsonArray) {
        try {
            JsonNode names = mapper.readTree(
                    jsonArray == null || jsonArray.isBlank() ? "[]" : jsonArray);
            subscribed.clear();
            if (names != null && names.isArray()) {
                for (JsonNode name : names) {
                    if (name.isTextual()) {
                        subscribed.add(name.asText());
                    }
                }
            }
        } catch (Exception error) {
            LOG.log(Level.WARNING, "Could not read event subscriptions", error);
        }
    }

    /** Entry point called from js/core/java-shim.js. */
    public void call(String callId, String command, String jsonArgs) {
        try {
            JsonNode args = mapper.readTree(jsonArgs == null || jsonArgs.isBlank() ? "{}" : jsonArgs);
            switch (command) {
                case "analyze_item" -> analyzeItem(callId, args);
                case "analyze_csv" -> analyzeCsv(callId, args);
                case "analyze_csv_content" -> analyzeCsvContent(callId, args);
                case "cancel_batch" -> cancelBatch(callId, args);
            case "pause_batch" -> pauseBatch(callId, args);
            case "resume_batch" -> resumeBatch(callId, args);
            case "cancel_item" -> cancelItem(callId, args);
                case "pick_csv" -> pickCsv(callId);
                case "get_system_theme" -> systemTheme(callId);
                case "ai_get_status" -> aiGetStatus(callId);
                case "ai_save_settings" -> aiSaveSettings(callId, args);
                case "ai_clear_key" -> aiClearKey(callId, args);
                case "ai_test_connection" -> aiTestConnection(callId, args);
                case "ai_list_models" -> aiListModels(callId, args);
                case "ai_overview" -> aiOverview(callId, args);
                default -> reject(callId, "Unknown command: " + command);
            }
        } catch (Throwable error) {
            LOG.log(Level.WARNING, "Bridge command failed: " + command, error);
            reject(callId, error);
        }
    }

    /** Command body that may fail; the wrapper turns any failure into a reject. */
    @FunctionalInterface
    private interface Command {
        void run() throws Exception;
    }

    private void submit(String callId, Command command) {
        try {
            workers.submit(() -> {
                try {
                    command.run();
                } catch (Throwable error) {
                    reject(callId, error);
                }
            });
        } catch (RejectedExecutionException closing) {
            /* A page callback can still arrive while the app is shutting the
               worker pool down. There is no one left to answer, so drop it
               quietly instead of logging a warning and throwing out of the
               bridge call. */
            LOG.log(Level.FINE, "Bridge command rejected during shutdown: " + callId);
        }
    }

    private void analyzeItem(String callId, JsonNode args) {
        submit(callId, () -> {
            JsonNode request = args.path("request");
            if (!request.hasNonNull("content")) {
                reject(callId, "missing field `content`");
                return;
            }
            String id = request.hasNonNull("id") ? request.get("id").asText() : null;
            String type = request.hasNonNull("inputType") ? request.get("inputType").asText() : null;
            IpcAnalysisResult result = Engine.analyzeItem(new AnalysisRequest(
                    id, InputType.fromWire(type), request.get("content").asText()))
                    .toIpcShape(nowMs());
            resolve(callId, result);
        });
    }

    private void analyzeCsv(String callId, JsonNode args) {
        submit(callId, () -> startBatch(callId,
                CsvParser.parseCsvFile(Path.of(requireText(args, "path"))), args.path("options")));
    }

    private void analyzeCsvContent(String callId, JsonNode args) {
        submit(callId, () -> startBatch(callId,
                CsvParser.parseCsvText(requireText(args, "name"), requireText(args, "content")),
                args.path("options")));
    }

    private void startBatch(String callId, List<CsvRowItem> items, JsonNode options) {
        String batchId = nextBatchId();
        CancellationToken token = new CancellationToken();
        registry.insert(batchId, token);

        long duration = Math.max(0, options.path("minItemDurationMs").asLong(0));
        int concurrency = options.path("concurrency").asInt(8);
        if (concurrency < 1) {
            concurrency = 8;
        }
        int limit = Math.min(concurrency, 32);

        // Queue the start reply first so the page knows the batch id before
        // any item event is delivered.
        resolve(callId, new BatchStartInfo(batchId, items.size()));
        Sink sink = new Sink(batchId);
        try {
            final String activeBatchId = batchId;
            workers.submit(() -> {
                try {
                    Engine.runBatch(items, sink, token, limit, duration,
                            itemId -> registry.isItemCancelled(activeBatchId, itemId),
                            () -> registry.isPaused(activeBatchId));
                } catch (Throwable error) {
                    LOG.log(Level.WARNING, "Batch " + activeBatchId + " failed", error);
                    // A terminal event is required even when the engine exits
                    // exceptionally; the UI can then settle any remaining rows.
                    sink.ensureBatchDone();
                } finally {
                    registry.remove(activeBatchId);
                }
            });
        } catch (RejectedExecutionException closing) {
            LOG.log(Level.FINE, "Batch rejected during shutdown: " + batchId, closing);
            sink.ensureBatchDone();
            registry.remove(batchId);
        }
    }

    private void cancelBatch(String callId, JsonNode args) {
        resolve(callId, registry.cancel(requireText(args, "batchId")));
    }

    private void pauseBatch(String callId, JsonNode args) {
        resolve(callId, registry.pause(requireText(args, "batchId")));
    }

    private void resumeBatch(String callId, JsonNode args) {
        resolve(callId, registry.resume(requireText(args, "batchId")));
    }

    private void cancelItem(String callId, JsonNode args) {
        String batchId = requireText(args, "batchId");
        String itemId = requireText(args, "itemId");
        resolve(callId, registry.cancelItem(batchId, itemId));
    }

    private void pickCsv(String callId) {
        try {
            host.pickCsv(path -> resolve(callId, path),
                    error -> reject(callId, message(error)));
        } catch (Throwable error) {
            reject(callId, message(error));
        }
    }

    /**
     * Windows app-mode theme for the page's matchMedia. Answered off the FX
     * thread: dark=true/false, or dark=null when unknown. The shim keeps its
     * previous value when null.
     */
    private void systemTheme(String callId) {
        submit(callId, () -> {
            Optional<Boolean> dark = WindowsTheme.isDark();
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("dark", dark.orElse(null));
            payload.put("source", dark.isPresent() ? "registry" : "unavailable");
            resolve(callId, payload);
        });
    }

    private void aiGetStatus(String callId) {
        submit(callId, () -> resolve(callId, ai.aiGetStatus()));
    }

    private void aiSaveSettings(String callId, JsonNode args) {
        submit(callId, () -> {
            JsonNode patchNode = args == null ? null : args.get("patch");
            AiTypes.SettingsPatch patch = patchNode == null || patchNode.isNull()
                    ? new AiTypes.SettingsPatch(null, null, null, null, null)
                    : mapper.convertValue(patchNode, AiTypes.SettingsPatch.class);
            resolve(callId, ai.aiSaveSettings(patch));
        });
    }

    private void aiClearKey(String callId, JsonNode args) {
        submit(callId, () -> {
            ai.aiClearKey(requireText(args, "provider"));
            resolve(callId, null);
        });
    }

    private void aiTestConnection(String callId, JsonNode args) {
        submit(callId, () -> resolve(callId, ai.aiTestConnection(requireText(args, "provider"))));
    }

    private void aiListModels(String callId, JsonNode args) {
        submit(callId, () -> resolve(callId, ai.aiListModels(requireText(args, "provider"))));
    }

    private void aiOverview(String callId, JsonNode args) {
        submit(callId, () -> {
            JsonNode requestNode = args == null ? null : args.get("request");
            AiTypes.OverviewRequest request = requestNode == null || requestNode.isNull()
                    ? new AiTypes.OverviewRequest(null, null)
                    : new AiTypes.OverviewRequest(
                            requestNode.hasNonNull("scope") ? requestNode.get("scope").asText() : null,
                            requestNode.get("payload"));
            resolve(callId, ai.aiOverview(request));
        });
    }

    /**
     * Emits one analysis:* event to the page. Safe from any thread. Events with
     * no listener are never serialized; the dashboard subscribes to item-start
     * so in-flight rows can be shown as "Analyzing" while a batch runs.
     */
    public void emit(String name, Object payload) {
        if (!pageReady.get() || !subscribed.contains(name)) {
            return;
        }
        String json;
        try {
            json = mapper.writeValueAsString(payload);
        } catch (Exception e) {
            LOG.log(Level.WARNING, "Could not serialize event " + name, e);
            return;
        }
        enqueue("{\"n\":" + jsString(name) + ",\"p\":" + json + "}",
                coalesceKey(name, payload));
    }

    /** Progress is a snapshot, so only the latest value is useful. */
    private static String coalesceKey(String name, Object payload) {
        if ("analysis:progress".equals(name)) {
            return "progress";
        }
        if ("analysis:item-start".equals(name)
                && payload instanceof ItemStartEvent start && start.id() != null) {
            return "item-start:" + start.id();
        }
        if ("analysis:item-start".equals(name)) {
            return "item-start:";
        }
        return null;
    }

    private void resolve(String callId, Object payload) {
        try {
            enqueue("{\"r\":" + jsString(callId) + ",\"v\":" + mapper.writeValueAsString(payload) + "}", null);
        } catch (Exception e) {
            reject(callId, "Could not serialize reply: " + message(e));
        }
    }

    private void reject(String callId, String message) {
        enqueue("{\"r\":" + jsString(callId) + ",\"e\":"
                + jsString(message == null ? "" : message) + "}", null);
    }

    private void reject(String callId, Throwable error) {
        if (error instanceof AiTypes.AiErrorException aiError) {
            try {
                String payload = mapper.writeValueAsString(aiError.body());
                enqueue("{\"r\":" + jsString(callId) + ",\"e\":" + jsString(payload) + "}", null);
                return;
            } catch (Exception ignored) {
                // Fall back to plain message below.
            }
        }
        reject(callId, message(error));
    }

    /**
     * Adds one pre-serialized message to the outbox and schedules a drain.
     * Above the cap only coalescable progress entries are discarded; replies
     * and results keep queuing because losing one would corrupt the batch.
     */
    private void enqueue(String messageJson, String coalesceKey) {
        boolean schedule;
        synchronized (outboxLock) {
            Object key = coalesceKey != null ? coalesceKey : "m" + deliverySeq.incrementAndGet();
            outbox.put(key, messageJson);
            if (outbox.size() > OUTBOX_CAP) {
                int before = outbox.size();
                outbox.entrySet().removeIf(entry -> entry.getKey() instanceof String keyName
                        && (keyName.equals("progress") || keyName.startsWith("item-start:")));
                droppedProgress += before - outbox.size();
            }
            schedule = !deliveryScheduled && deliveryReady && pageReady.get();
            if (schedule) {
                deliveryScheduled = true;
            }
        }
        if (schedule) {
            host.runOnUiThread(this::deliverChunk);
        }
    }

    /**
     * Sends at most {@code chunkEvents} messages in one host delivery call. The
     * next chunk size follows the measured duration, keeping one FX-thread call
     * near {@link #CHUNK_TARGET_MS} ms instead of blocking a whole pulse.
     */
    private void deliverChunk() {
        List<String> batch = new ArrayList<>(Math.min(chunkEvents, 128));
        synchronized (outboxLock) {
            if (!deliveryReady || !pageReady.get() || outbox.isEmpty()) {
                deliveryScheduled = false;
                return;
            }
            var iterator = outbox.values().iterator();
            while (iterator.hasNext() && batch.size() < chunkEvents) {
                batch.add(iterator.next());
                iterator.remove();
            }
            deliveryScheduled = false;
        }
        if (batch.isEmpty()) {
            return;
        }
        String json = "[" + String.join(",", batch) + "]";

        long started = System.nanoTime();
        boolean ok = true;
        try {
            host.deliver(json);
        } catch (Throwable error) {
            ok = false;
            LOG.log(Level.FINE, "JS delivery failed", error);
        }
        long elapsed = System.nanoTime() - started;
        scriptCount++;
        scriptNanos += elapsed;
        deliveredEvents += batch.size();
        adaptChunk(batch.size(), elapsed);

        boolean more;
        synchronized (outboxLock) {
            more = !outbox.isEmpty() && deliveryReady;
            if (more) {
                deliveryScheduled = true;
            }
        }
        if (!ok) {
            // The page went away between attach and delivery; drop what is left
            // rather than retrying against a dead document.
            detach();
            return;
        }
        if (more) {
            host.runOnUiThread(this::deliverChunk);
        }
    }

    private void adaptChunk(int sent, long nanos) {
        double ms = nanos / 1_000_000.0;
        if (ms > CHUNK_TARGET_MS) {
            chunkEvents = Math.max(8, sent / 2);
        } else if (ms < 2.0) {
            chunkEvents = Math.min(MAX_CHUNK_EVENTS, Math.max(16, sent * 2));
        }
    }

    private String jsString(String value) {
        try {
            return mapper.writeValueAsString(value == null ? "" : value);
        } catch (Exception e) {
            return "\"\"";
        }
    }

    private static String requireText(JsonNode args, String field) {
        JsonNode node = args.get(field);
        if (node == null || node.isNull()) {
            throw new IllegalArgumentException("missing field `" + field + "`");
        }
        return node.asText();
    }

    private static String message(Throwable error) {
        if (error instanceof ThreatException threat) {
            return threat.getMessage();
        }
        String text = error.getMessage();
        return text == null || text.isEmpty() ? error.getClass().getSimpleName() : text;
    }

    static String nextBatchId() {
        return "batch-" + System.currentTimeMillis() + "-" + BATCH_SEQUENCE.incrementAndGet();
    }

    private static long nowMs() {
        return System.currentTimeMillis();
    }

    @Override
    public void close() {
        // Signal active batch engines before interrupting bridge workers.
        // Each engine owns a separate executor for its item-analysis tasks.
        registry.cancelAll();
        workers.shutdownNow();
    }

    public record BatchStartInfo(String batchId, int total) {
    }

    public record ItemStartEvent(String batchId, String id, String input) {
    }

    public record ItemDoneEvent(String batchId, String input, IpcAnalysisResult result) {
    }

    public record ProgressEvent(String batchId, int done, int total, int pct) {
    }

    public record BatchDoneEvent(String batchId, int count, List<IpcAnalysisResult> results) {
    }

    /** EventSink that forwards engine callbacks to the active batch's page. */
    private final class Sink implements EventSink {
        private final String batchId;
        private final AtomicBoolean batchDone = new AtomicBoolean();

        Sink(String batchId) {
            this.batchId = batchId;
        }

        void ensureBatchDone() {
            onBatchDone(0, List.of());
        }

        @Override
        public void onItemStart(String itemId, String content) {
            emit("analysis:item-start", new ItemStartEvent(batchId, itemId, content));
        }

        @Override
        public void onItemDone(IpcAnalysisResult result) {
            emit("analysis:item-done", new ItemDoneEvent(batchId, result.input(), result));
        }

        @Override
        public void onProgress(int done, int total) {
            emit("analysis:progress",
                    new ProgressEvent(batchId, done, total, total == 0 ? 0 : done * 100 / total));
        }

        @Override
        public void onBatchDone(int count, List<IpcAnalysisResult> results) {
            if (batchDone.compareAndSet(false, true)) {
                emit("analysis:batch-done", new BatchDoneEvent(batchId, count, results));
            }
        }
    }
}



