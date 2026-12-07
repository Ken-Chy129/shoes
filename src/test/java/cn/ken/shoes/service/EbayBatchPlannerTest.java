package cn.ken.shoes.service;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class EbayBatchPlannerTest {

    private record Entry(String group, String sku) {
    }

    @Test
    void keepsEachListingIntactInsideOneBatchWithoutSplittingAcrossConcurrentBatches() {
        // L1 有 20 个，L2 有 6 个（原按 25 切会把 L2 拆进第 1 批的 5 个和第 2 批的 1 个）
        List<Entry> items = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            items.add(new Entry("L1", "L1-" + i));
        }
        for (int i = 0; i < 6; i++) {
            items.add(new Entry("L2", "L2-" + i));
        }
        for (int i = 0; i < 5; i++) {
            items.add(new Entry("L3", "L3-" + i));
        }

        List<List<List<Entry>>> waves = EbayBatchPlanner.planWaves(items, Entry::group, 25, 4);

        assertThat(waves).hasSize(1);
        List<List<Entry>> wave = waves.get(0);
        // L1(20) + L3(5) 拼满第 1 批，L2(6) 完整留在第 2 批，绝不被拦腰拆开
        assertThat(wave).hasSize(2);
        assertThat(wave.get(0)).hasSize(25);
        assertThat(wave.get(1)).hasSize(6);
        assertThat(wave.get(1)).allSatisfy(e -> assertThat(e.group()).isEqualTo("L2"));
        assertNoGroupSplitWithinAnyWave(waves);
        assertAllItemsPreserved(items, waves);
    }

    @Test
    void serializesOversizedListingChunksAcrossDifferentWaves() {
        List<Entry> items = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            items.add(new Entry("BIG", "BIG-" + i));
        }
        for (int i = 0; i < 10; i++) {
            items.add(new Entry("SMALL", "SMALL-" + i));
        }

        List<List<List<Entry>>> waves = EbayBatchPlanner.planWaves(items, Entry::group, 25, 4);

        // BIG 的 30 个切成 25 + 5，必须落在两个不同波次串行执行
        assertThat(waves).hasSize(2);
        assertNoGroupSplitWithinAnyWave(waves);
        assertAllItemsPreserved(items, waves);
    }

    @Test
    void treatsBlankKeysAsIndependentItemsAndRespectsBatchAndWaveLimits() {
        List<Entry> items = new ArrayList<>();
        for (int i = 0; i < 60; i++) {
            items.add(new Entry(i % 2 == 0 ? null : " ", "SKU-" + i));
        }

        List<List<List<Entry>>> waves = EbayBatchPlanner.planWaves(items, Entry::group, 25, 2);

        assertThat(waves).hasSize(2);
        for (List<List<Entry>> wave : waves) {
            assertThat(wave.size()).isLessThanOrEqualTo(2);
            for (List<Entry> batch : wave) {
                assertThat(batch.size()).isLessThanOrEqualTo(25);
            }
        }
        assertAllItemsPreserved(items, waves);
    }

    private static void assertNoGroupSplitWithinAnyWave(List<List<List<Entry>>> waves) {
        for (List<List<Entry>> wave : waves) {
            Set<String> seenInWave = new HashSet<>();
            for (List<Entry> batch : wave) {
                Set<String> inBatch = new HashSet<>();
                for (Entry entry : batch) {
                    inBatch.add(entry.group());
                }
                for (String group : inBatch) {
                    assertThat(seenInWave.add(group))
                            .as("group %s must not appear in two concurrent batches in the same wave", group)
                            .isTrue();
                }
            }
        }
    }

    private static void assertAllItemsPreserved(List<Entry> expected, List<List<List<Entry>>> waves) {
        List<Entry> actual = waves.stream()
                .flatMap(List::stream)
                .flatMap(List::stream)
                .toList();
        assertThat(actual).containsExactlyInAnyOrderElementsOf(expected);
    }
}
