package com.dac.threatdetector.core.engine;

import com.dac.threatdetector.core.error.ThreatException;
import com.dac.threatdetector.core.model.AnalysisRequest;
import com.dac.threatdetector.core.model.InputType;
import com.dac.threatdetector.core.model.IpcAnalysisResult;
import com.dac.threatdetector.core.model.ItemResult;
import com.dac.threatdetector.core.model.NotVerifiedReason;
import com.dac.threatdetector.core.model.Verdict;
import com.dac.threatdetector.core.service.CsvParser.CsvRowItem;
import com.dac.threatdetector.core.service.MessageRules;
import com.dac.threatdetector.core.service.Scorer;
import com.dac.threatdetector.core.service.UrlInspector;
import com.dac.threatdetector.core.service.UrlRules;
import com.dac.threatdetector.core.service.Validator;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * Concurrent batch engine. A bounded Semaphore limits the number of items in
 * flight, a completion service delivers results in completion order, and the
 * caller's thread acts as the single aggregator (no mutex on counters).
 */
public final class Engine {

    /** Minimum interval between progress updates sent to the UI. */
    public static final long PROGRESS_FLUSH_MS = 40;

    /* Finished verdicts are pure functions of the validated input, so replaying
       one is safe; the TTL only bounds staleness. Package-visible for tests. */
    static final VerdictCache VERDICTS = new VerdictCache(1024, Duration.ofMinutes(10).toNanos());

    @FunctionalInterface
    interface ItemAnalyzer {
        ItemResult analyze(AnalysisRequest request) throws Exception;
    }

    @FunctionalInterface
    public interface ItemCancelCheck {
        boolean isCancelled(String itemId);
    }

    @FunctionalInterface
    public interface PauseCheck {
        boolean isPaused();
    }

    /** Public convenience overload for per-item cancellation with default analyzer. */
    public static List<ItemResult> runBatchWithItemCancel(
            List<CsvRowItem> items,
            EventSink sink,
            CancellationToken cancelToken,
            int concurrencyLimit,
            long minItemDurationMs,
            ItemCancelCheck isItemCancelled) throws ThreatException {
        return runBatch(items, sink, cancelToken, concurrencyLimit, minItemDurationMs,
                Engine::analyzeItem, isItemCancelled);
    }

    private Engine() {
    }

    public static ItemResult analyzeItem(AnalysisRequest request) {
        long start = System.nanoTime();
        String id = request.id() != null ? request.id() : "req-" + uuidSimple();
        InputType inputType = request.inputType() != null
                ? request.inputType()
                : Validator.detectInputType(request.content());

        String clean;
        try {
            clean = Validator.validateInput(request.content(), inputType);
        } catch (ThreatException e) {
            return new ItemResult(id, inputType, request.content(),
                    new Verdict.NotVerified(e.toNotVerifiedReason()), elapsedMs(start));
        }

        String cacheKey = inputType + "\u0000" + clean;
        Verdict cached = VERDICTS.get(cacheKey);
        if (cached != null) {
            return new ItemResult(id, inputType, request.content(), cached, elapsedMs(start));
        }

        Verdict verdict;
        if (inputType == InputType.URL) {
            try {
                UrlInspector.ParsedUrl parsed = UrlInspector.parse(clean);
                verdict = Scorer.scoreHits(UrlRules.evaluate(parsed));
            } catch (ThreatException e) {
                verdict = new Verdict.NotVerified(e.toNotVerifiedReason());
            }
        } else {
            verdict = Scorer.scoreHits(MessageRules.evaluate(clean));
        }

        VERDICTS.put(cacheKey, verdict);
        return new ItemResult(id, inputType, request.content(), verdict, elapsedMs(start));
    }

    public static List<ItemResult> runBatch(
            List<CsvRowItem> items,
            EventSink sink,
            CancellationToken cancelToken,
            int concurrencyLimit,
            long minItemDurationMs) throws ThreatException {
        return runBatch(items, sink, cancelToken, concurrencyLimit, minItemDurationMs,
                Engine::analyzeItem, id -> false, () -> false);
    }

    /** Package-private overload for tests that inject a failing/blocking analyzer. */
    static List<ItemResult> runBatch(
            List<CsvRowItem> items,
            EventSink sink,
            CancellationToken cancelToken,
            int concurrencyLimit,
            long minItemDurationMs,
            ItemAnalyzer analyzer) throws ThreatException {
        return runBatch(items, sink, cancelToken, concurrencyLimit, minItemDurationMs, analyzer, id -> false, () -> false);
    }

    public static List<ItemResult> runBatch(
            List<CsvRowItem> items,
            EventSink sink,
            CancellationToken cancelToken,
            int concurrencyLimit,
            long minItemDurationMs,
            ItemAnalyzer analyzer,
            ItemCancelCheck isItemCancelled) throws ThreatException {
        return runBatch(items, sink, cancelToken, concurrencyLimit, minItemDurationMs, analyzer, isItemCancelled, () -> false);
    }

    public static List<ItemResult> runBatch(
            List<CsvRowItem> items,
            EventSink sink,
            CancellationToken cancelToken,
            int concurrencyLimit,
            long minItemDurationMs,
            ItemCancelCheck isItemCancelled,
            PauseCheck isPaused) throws ThreatException {
        return runBatch(items, sink, cancelToken, concurrencyLimit, minItemDurationMs, Engine::analyzeItem, isItemCancelled, isPaused);
    }

    public static List<ItemResult> runBatch(
            List<CsvRowItem> items,
            EventSink sink,
            CancellationToken cancelToken,
            int concurrencyLimit,
            long minItemDurationMs,
            ItemAnalyzer analyzer,
            ItemCancelCheck isItemCancelled,
            PauseCheck isPaused) throws ThreatException {

        if (isPaused == null) throw new IllegalArgumentException("isPaused must not be null");
        int total = items.size();
        Semaphore semaphore = new Semaphore(Math.max(1, concurrencyLimit), true);
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        CompletionService<ItemResult> completion = new ExecutorCompletionService<>(executor);
        List<Future<ItemResult>> futures = new ArrayList<>();
        int submitted = 0;
        List<ItemResult> allResults = new ArrayList<>(total);
        boolean batchDoneEmitted = false;

        try {
            for (CsvRowItem item : items) {
                if (cancelToken.isCancelled()) {
                    break;
                }
                futures.add(completion.submit(() -> {
                    boolean acquired = false;
                    boolean started = false;
                    try {
                        // Cooperative pause: keep queued items from starting.
                        while (isPaused.isPaused() && !cancelToken.isCancelled() && !isItemCancelled.isCancelled(item.id())) {
                            Thread.sleep(100);
                        }
                        // If this specific item was cancelled while queued/paused, report a
                        // typed NotVerified result without consuming analysis work.
                        if (cancelToken.isCancelled()) {
                            return null;
                        }
                        if (isItemCancelled.isCancelled(item.id())) {
                            started = true;
                            sink.onItemStart(item.id(), item.content());
                            return notVerified(item, new NotVerifiedReason.ItemCancelled());
                        }

                        semaphore.acquire();
                        acquired = true;

                        // The item never started, so it is not reported at all.
                        if (cancelToken.isCancelled()) {
                            return null;
                        }
                        if (isItemCancelled.isCancelled(item.id())) {
                            started = true;
                            sink.onItemStart(item.id(), item.content());
                            return notVerified(item, new NotVerifiedReason.ItemCancelled());
                        }

                        started = true;
                        sink.onItemStart(item.id(), item.content());
                        if (minItemDurationMs > 0) {
                            // Sleep in small chunks so batch cancel/pause feels responsive.
                            long remaining = minItemDurationMs;
                            while (remaining > 0) {
                                if (cancelToken.isCancelled()) {
                                    return cancelledResult(item);
                                }
                                if (isItemCancelled.isCancelled(item.id())) {
                                    return notVerified(item, new NotVerifiedReason.ItemCancelled());
                                }
                                long step = Math.min(remaining, 100L);
                                Thread.sleep(step);
                                remaining -= step;
                            }
                        }
                        if (cancelToken.isCancelled()) {
                            return cancelledResult(item);
                        }
                        if (isItemCancelled.isCancelled(item.id())) {
                            return notVerified(item, new NotVerifiedReason.ItemCancelled());
                        }
                        if (item.parseError() != null) {
                            return notVerified(item, item.parseError());
                        }

                        AnalysisRequest request = new AnalysisRequest(
                                item.id(), item.inputType(), item.content());
                        try {
                            ItemResult result = analyzer.analyze(request);
                            if (cancelToken.isCancelled()) {
                                return cancelledResult(item);
                            }
                            if (isItemCancelled.isCancelled(item.id())) {
                                return notVerified(item, new NotVerifiedReason.ItemCancelled());
                            }
                            return result;
                        } catch (Throwable panic) {
                            // Isolation: one bad item becomes typed NotVerified.
                            return notVerified(item, new NotVerifiedReason.ExecutionPanicked(
                                    panicMessage(panic)));
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        if (cancelToken.isCancelled()) {
                            return started ? cancelledResult(item) : null;
                        }
                        if (isItemCancelled.isCancelled(item.id())) {
                            return notVerified(item, new NotVerifiedReason.ItemCancelled());
                        }
                        return started ? cancelledResult(item) : null;
                    } finally {
                        if (acquired) {
                            semaphore.release();
                        }
                    }
                }));
                submitted++;
            }

            long lastFlush = System.nanoTime();
            int doneCount = 0;

            for (int i = 0; i < submitted; i++) {
                ItemResult result;
                try {
                    result = completion.take().get();
                } catch (InterruptedException e) {
                    cancelToken.cancel();
                    Thread.currentThread().interrupt();
                    throw ThreatException.cancelled();
                } catch (ExecutionException e) {
                    Throwable cause = e.getCause() == null ? e : e.getCause();
                    result = notVerified("row-?", InputType.MESSAGE, "",
                            new NotVerifiedReason.ExecutionPanicked(panicMessage(cause)));
                }
                if (result == null) {
                    continue;
                }

                doneCount++;
                sink.onItemDone(result.toIpcShape(System.currentTimeMillis()));
                allResults.add(result);

                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - lastFlush);
                if (doneCount == total || elapsedMs >= PROGRESS_FLUSH_MS) {
                    sink.onProgress(doneCount, total);
                    lastFlush = System.nanoTime();
                }
            }

            long finalTs = System.currentTimeMillis();
            batchDoneEmitted = true;
            sink.onBatchDone(allResults.size(),
                    allResults.stream().map(r -> r.toIpcShape(finalTs)).toList());
            return allResults;
        } finally {
            // The engine owns these per-item workers. If the aggregator is
            // interrupted or a sink callback fails, do not leave analyzers
            // running after the batch has terminated.
            executor.shutdownNow();
            for (Future<ItemResult> future : futures) {
                future.cancel(true);
            }
            if (!batchDoneEmitted) {
                long finalTs = System.currentTimeMillis();
                sink.onBatchDone(allResults.size(),
                        allResults.stream().map(r -> r.toIpcShape(finalTs)).toList());
            }
        }
    }

    private static ItemResult cancelledResult(CsvRowItem item) {
        return notVerified(item, new NotVerifiedReason.BatchCancelled());
    }

    private static ItemResult notVerified(CsvRowItem item, NotVerifiedReason reason) {
        return notVerified(item.id(), item.inputType(), item.content(), reason);
    }

    private static ItemResult notVerified(
            String id, InputType inputType, String content, NotVerifiedReason reason) {
        return new ItemResult(id, inputType, content, new Verdict.NotVerified(reason), 0);
    }

    private static String panicMessage(Throwable error) {
        String message = error.getMessage();
        return message == null || message.isEmpty() ? "unknown panic payload" : message;
    }

    private static long elapsedMs(long startNanos) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
    }

    private static String uuidSimple() {
        return Long.toHexString(System.nanoTime());
    }
}





