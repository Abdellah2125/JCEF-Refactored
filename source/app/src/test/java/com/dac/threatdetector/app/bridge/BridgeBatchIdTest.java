package com.dac.threatdetector.app.bridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class BridgeBatchIdTest {

    @Test
    void batchIdsRemainUniqueUnderConcurrentStarts() {
        int count = 10_000;
        Set<String> ids = ConcurrentHashMap.newKeySet();

        IntStream.range(0, count)
                .parallel()
                .forEach(ignored -> ids.add(Bridge.nextBatchId()));

        assertEquals(count, ids.size());
        assertTrue(ids.stream().allMatch(id -> id.matches("batch-\\d+-\\d+")));
    }
}
