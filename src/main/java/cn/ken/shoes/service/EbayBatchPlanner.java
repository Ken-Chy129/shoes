package cn.ken.shoes.service;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * 批量改价（bulkUpdatePriceQuantity）的分波打包器。
 *
 * <p>eBay 对同一条多尺码刊登的并发写入会互相覆盖，且接口仍返回成功。
 * 因此打包时满足两个约束：
 * <ol>
 *   <li>同一分组（通常是同一 listingId）在单个并发波次内最多只出现一次，绝不跨同波次的并发批次拆分；</li>
 *   <li>单组不超过 {@code maxBatchSize}（25）时完整落入同一个批次；超过时切分为多段并排入不同波次串行执行。</li>
 * </ol>
 */
final class EbayBatchPlanner {

    private EbayBatchPlanner() {
    }

    static <T> List<List<List<T>>> planWaves(List<T> items,
                                             Function<T, String> groupKeyFn,
                                             int maxBatchSize,
                                             int maxParallelBatches) {
        if (maxBatchSize <= 0) {
            throw new IllegalArgumentException("maxBatchSize must be positive");
        }
        if (maxParallelBatches <= 0) {
            throw new IllegalArgumentException("maxParallelBatches must be positive");
        }
        if (items == null || items.isEmpty()) {
            return List.of();
        }

        Map<String, List<T>> grouped = new LinkedHashMap<>();
        int anonIndex = 0;
        for (T item : items) {
            String rawKey = groupKeyFn == null ? null : groupKeyFn.apply(item);
            String key = (rawKey == null || rawKey.isBlank()) ? "__SINGLE__#" + (anonIndex++) : rawKey.trim();
            grouped.computeIfAbsent(key, ignored -> new ArrayList<>()).add(item);
        }

        List<Deque<List<T>>> pendingGroups = new ArrayList<>(grouped.size());
        for (List<T> groupItems : grouped.values()) {
            Deque<List<T>> chunks = new ArrayDeque<>();
            for (int i = 0; i < groupItems.size(); i += maxBatchSize) {
                chunks.add(new ArrayList<>(groupItems.subList(i, Math.min(i + maxBatchSize, groupItems.size()))));
            }
            pendingGroups.add(chunks);
        }

        List<List<List<T>>> waves = new ArrayList<>();
        while (!pendingGroups.isEmpty()) {
            List<List<T>> wave = new ArrayList<>(maxParallelBatches);
            List<Deque<List<T>>> nextPending = new ArrayList<>(pendingGroups.size());
            for (Deque<List<T>> chunks : pendingGroups) {
                List<T> head = chunks.peekFirst();
                if (placeInWave(wave, head, maxBatchSize, maxParallelBatches)) {
                    chunks.pollFirst();
                }
                if (!chunks.isEmpty()) {
                    nextPending.add(chunks);
                }
            }
            waves.add(wave);
            pendingGroups = nextPending;
        }
        return waves;
    }

    private static <T> boolean placeInWave(List<List<T>> wave, List<T> chunk,
                                           int maxBatchSize, int maxParallelBatches) {
        for (List<T> batch : wave) {
            if (batch.size() + chunk.size() <= maxBatchSize) {
                batch.addAll(chunk);
                return true;
            }
        }
        if (wave.size() < maxParallelBatches) {
            wave.add(new ArrayList<>(chunk));
            return true;
        }
        return false;
    }
}
