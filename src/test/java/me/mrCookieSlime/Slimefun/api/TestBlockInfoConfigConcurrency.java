package me.mrCookieSlime.Slimefun.api;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

class TestBlockInfoConfigConcurrency {

    @Test
    @DisplayName("BlockInfoConfig wraps non-concurrent maps and guards null paths/values")
    void wrapsHashMapAndGuardsNulls() {
        Map<String, String> source = new HashMap<>();
        source.put("id", "SUPREME_TECH_GENERATOR");
        source.put("energy-charge", "100");
        source.put("null-val", null);

        BlockInfoConfig cfg = new BlockInfoConfig(source);

        Assertions.assertInstanceOf(ConcurrentHashMap.class, cfg.getMap());
        Assertions.assertEquals("SUPREME_TECH_GENERATOR", cfg.getString("id"));
        Assertions.assertEquals("100", cfg.getString("energy-charge"));
        Assertions.assertFalse(cfg.contains("null-val"));
        Assertions.assertFalse(cfg.contains(null));
        Assertions.assertNull(cfg.getString(null));
        Assertions.assertDoesNotThrow(() -> cfg.setValue(null, "ignored"));
    }

    @Test
    @DisplayName("EmptyBlockData still constructs with null backing map")
    void emptyBlockDataRemainsValid() {
        EmptyBlockData empty = new EmptyBlockData();
        Assertions.assertNull(empty.getString("id"));
        Assertions.assertThrows(UnsupportedOperationException.class, () -> empty.setValue("id", "X"));
    }

    @Test
    @DisplayName("Concurrent writes and BlockStorage.serializeBlockInfo never throw ConcurrentModificationException")
    void concurrentMutationsAndSerializationAreThreadSafe() throws Exception {
        BlockInfoConfig cfg = new BlockInfoConfig();
        cfg.setValue("id", "SUPREME_TECH_GENERATOR");
        cfg.setValue("energy-charge", "0");

        int writers = 2;
        int readers = 2;
        int iterations = 2500;
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(writers + readers);
        List<Future<?>> futures = new ArrayList<>();

        try {
            for (int w = 0; w < writers; w++) {
                final int workerId = w;
                futures.add(pool.submit(() -> {
                    start.await();
                    for (int i = 0; i < iterations; i++) {
                        cfg.setValue("energy-charge", String.valueOf(i));
                        String dynamicKey = "k-" + workerId + "-" + (i % 16);
                        if ((i & 1) == 0) {
                            cfg.setValue(dynamicKey, "v" + i);
                        } else {
                            cfg.setValue(dynamicKey, null);
                        }
                    }
                    return null;
                }));
            }

            for (int r = 0; r < readers; r++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    for (int i = 0; i < iterations; i++) {
                        String json = BlockStorage.serializeBlockInfo(cfg);
                        Assertions.assertNotNull(json);
                        JsonObject obj = JsonParser.parseString(json).getAsJsonObject();
                        Assertions.assertEquals("SUPREME_TECH_GENERATOR", obj.get("id").getAsString());
                    }
                    return null;
                }));
            }

            start.countDown();
            for (Future<?> f : futures) {
                f.get(30, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
            pool.awaitTermination(5, TimeUnit.SECONDS);
        }
    }
}
