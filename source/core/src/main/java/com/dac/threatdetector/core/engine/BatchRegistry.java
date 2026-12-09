package com.dac.threatdetector.core.engine;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Registry of in-flight batch cancellation tokens, mirroring state.rs. */
public final class BatchRegistry {

    private final Map<String, CancellationToken> tokens = new ConcurrentHashMap<>();
    private final Map<String, Set<String>> cancelledItems = new ConcurrentHashMap<>();
    private final Map<String, CancellationToken> pauseTokens = new ConcurrentHashMap<>();

    public void insert(String batchId, CancellationToken token) {
        tokens.put(batchId, token);
        cancelledItems.remove(batchId);
        pauseTokens.put(batchId, new CancellationToken());
    }

    /** Returns false for an unknown batch (already finished or never started). */
    public boolean cancel(String batchId) {
        CancellationToken token = tokens.get(batchId);
        if (token == null) {
            return false;
        }
        token.cancel();
        return true;
    }

    /** Cancels one queued/in-flight item inside a known batch. */
    public boolean cancelItem(String batchId, String itemId) {
        if (batchId == null || itemId == null || !tokens.containsKey(batchId)) {
            return false;
        }
        cancelledItems.computeIfAbsent(batchId, ignored -> ConcurrentHashMap.newKeySet()).add(itemId);
        return true;
    }

    /** Pauses starting new items for a known batch. In-flight items continue. */
    public boolean pause(String batchId) {
        CancellationToken t = pauseTokens.get(batchId);
        if (t == null || !tokens.containsKey(batchId)) return false;
        t.cancel();
        return true;
    }

    /** Resumes a paused batch. */
    public boolean resume(String batchId) {
        if (!tokens.containsKey(batchId)) return false;
        pauseTokens.put(batchId, new CancellationToken());
        return true;
    }

    public boolean isPaused(String batchId) {
        CancellationToken t = pauseTokens.get(batchId);
        return t != null && t.isCancelled();
    }

    public boolean isItemCancelled(String batchId, String itemId) {
        Set<String> items = cancelledItems.get(batchId);
        return items != null && items.contains(itemId);
    }

    /** Cooperatively cancels every batch still registered during application shutdown. */
    public void cancelAll() {
        tokens.values().forEach(CancellationToken::cancel);
        pauseTokens.clear();
    }

    public void remove(String batchId) {
        tokens.remove(batchId);
        cancelledItems.remove(batchId);
        pauseTokens.remove(batchId);
    }
}
