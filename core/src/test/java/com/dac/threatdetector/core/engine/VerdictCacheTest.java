package com.dac.threatdetector.core.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.dac.threatdetector.core.model.AnalysisRequest;
import com.dac.threatdetector.core.model.InputType;
import com.dac.threatdetector.core.model.ItemResult;
import com.dac.threatdetector.core.model.NotVerifiedReason;
import com.dac.threatdetector.core.model.Verdict;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class VerdictCacheTest {

    private static Verdict unverified() {
        return new Verdict.NotVerified(new NotVerifiedReason.Other("cache test"));
    }

    @Test
    void replaysTheSameVerdictForTheSameInput() {
        String url = "https://verdict-cache-test.example.com/login";
        long hitsBefore = Engine.VERDICTS.hits();

        ItemResult first = Engine.analyzeItem(new AnalysisRequest("c1", InputType.URL, url));
        ItemResult second = Engine.analyzeItem(new AnalysisRequest("c2", InputType.URL, url));

        assertEquals(first.verdict(), second.verdict());
        assertTrue(Engine.VERDICTS.hits() > hitsBefore, "second analysis must be served from cache");
        assertEquals(url, second.content(), "cache hit keeps the caller's original content");
        assertEquals("c2", second.id());
    }

    @Test
    void cachedNotVerifiedStaysNotVerified() {
        String content = "http://";
        long hitsBefore = Engine.VERDICTS.hits();
        ItemResult first = Engine.analyzeItem(new AnalysisRequest("n1", InputType.URL, content));
        ItemResult second = Engine.analyzeItem(new AnalysisRequest("n2", InputType.URL, content));

        assertTrue(first.verdict() instanceof Verdict.NotVerified, "malformed URL must stay unverified");
        assertTrue(second.verdict() instanceof Verdict.NotVerified, "a cache hit must not upgrade the level");
        assertTrue(Engine.VERDICTS.hits() > hitsBefore, "malformed URL verdicts are cached too");
    }

    @Test
    void evictsTheLeastRecentlyUsedEntryAtTheCap() {
        VerdictCache cache = new VerdictCache(2, TimeUnit.MINUTES.toNanos(10));
        cache.put("a", unverified());
        cache.put("b", unverified());
        assertNotNull(cache.get("a"), "touch a so b becomes the eldest");
        cache.put("c", unverified());

        assertEquals(2, cache.size());
        assertNull(cache.get("b"), "least recently used entry is evicted");
        assertNotNull(cache.get("a"));
        assertNotNull(cache.get("c"));
        assertEquals(1, cache.evictions());
    }

    @Test
    void expiredEntriesAreNotReturned() {
        VerdictCache cache = new VerdictCache(4, 0);
        cache.put("k", unverified());
        assertNull(cache.get("k"), "zero TTL entries expire immediately");
    }

    @Test
    void sharesCachedInstancesWithoutCopying() {
        VerdictCache cache = new VerdictCache(4, TimeUnit.MINUTES.toNanos(10));
        Verdict verdict = unverified();
        cache.put("k", verdict);
        assertSame(verdict, cache.get("k"));
    }
}
