package com.dac.threatdetector.core.engine;

import com.dac.threatdetector.core.model.Verdict;
import java.util.LinkedHashMap;

/**
 * Bounded, thread-safe LRU cache for finished item verdicts. Keys are the exact
 * validated input plus its input type; the TTL bounds staleness and the entry
 * cap bounds memory.
 */
final class VerdictCache {

    private record Entry(Verdict verdict, long expiresAt) {
    }

    private final int maxEntries;
    private final long ttlNanos;
    private final LinkedHashMap<String, Entry> entries;
    private long hits;
    private long misses;
    private long evictions;

    VerdictCache(int maxEntries, long ttlNanos) {
        if (maxEntries < 1) {
            throw new IllegalArgumentException("Cache needs at least one entry");
        }
        if (ttlNanos < 0) {
            throw new IllegalArgumentException("TTL cannot be negative");
        }
        this.maxEntries = maxEntries;
        this.ttlNanos = ttlNanos;
        this.entries = new LinkedHashMap<>(64, 0.75f, true);
    }

    /** Returns the cached verdict, or null when absent or expired. */
    synchronized Verdict get(String key) {
        Entry entry = entries.get(key);
        if (entry == null) {
            misses++;
            return null;
        }
        if (entry.expiresAt() <= System.nanoTime()) {
            entries.remove(key);
            misses++;
            return null;
        }
        hits++;
        return entry.verdict();
    }

    synchronized void put(String key, Verdict verdict) {
        if (key == null || verdict == null) {
            return;
        }
        long now = System.nanoTime();
        entries.values().removeIf(entry -> entry.expiresAt() <= now);
        entries.put(key, new Entry(verdict, now + ttlNanos));
        while (entries.size() > maxEntries) {
            entries.remove(entries.keySet().iterator().next());
            evictions++;
        }
    }

    synchronized void clear() {
        entries.clear();
    }

    synchronized int size() {
        return entries.size();
    }

    synchronized long hits() {
        return hits;
    }

    synchronized long misses() {
        return misses;
    }

    synchronized long evictions() {
        return evictions;
    }
}
