package cn.ken.shoes.service;

import cn.ken.shoes.client.PoisonClient;
import cn.ken.shoes.client.StockXClient;
import cn.ken.shoes.common.ListingFetchMode;
import cn.ken.shoes.config.PriceSwitch;
import cn.ken.shoes.config.TaskSwitch;
import cn.ken.shoes.manager.PriceManager;
import cn.ken.shoes.manager.StockXPriceRateStateManager;
import cn.ken.shoes.manager.StockXPriceUpdateCoordinator;
import cn.ken.shoes.mapper.TaskItemMapper;
import cn.ken.shoes.model.entity.PoisonPriceDO;
import cn.ken.shoes.model.entity.TaskItemDO;
import cn.ken.shoes.model.stockx.StockXAccount;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

class StockXServicePriceDownPaginationTest {

    @Test
    void defersDeletionsUntilAfterAllPagesScannedWithoutSkippingListings() throws Exception {
        String accountName = "defer-delete-account-" + System.nanoTime();
        Double previousExchangeRate = PriceSwitch.EXCHANGE_RATE;
        PriceSwitch.EXCHANGE_RATE = 7.0;
        StockXAccount account = testAccount(accountName);

        // 模拟 6 页（每页 2 条，共 12 条），超过 4 页一批的分页批次边界
        List<JSONObject> liveListings = new ArrayList<>();
        for (int i = 1; i <= 12; i++) {
            boolean profitable = (i % 2 == 1);
            String styleId = profitable ? "SKU-EARN-" + i : "SKU-DEL-" + i;
            liveListings.add(sellingItem("L-" + i, styleId, "8.5", "42", 220, 200));
        }
        int pageSize = 2;

        PriceManager priceManager = priceManagerFor(modelNos -> {
            List<PoisonPriceDO> result = new ArrayList<>();
            for (String modelNo : modelNos) {
                if (modelNo.startsWith("SKU-EARN-")) {
                    result.add(poisonPrice(modelNo, "42", 800));
                }
            }
            return Optional.of(result);
        });

        List<String> events = new ArrayList<>();
        Map<String, String> submittedUpdates = new LinkedHashMap<>();
        List<String> deletedIds = new ArrayList<>();
        StockXClient client = new StockXClient() {
            @Override
            public JSONObject querySellingItemsByInventoryType(String inventoryType, Integer pageNumber,
                                                               StockXAccount ignored) {
                events.add("query:" + pageNumber);
                int from = (pageNumber - 1) * pageSize;
                if (from >= liveListings.size()) {
                    return page(List.of(), false);
                }
                int to = Math.min(from + pageSize, liveListings.size());
                List<JSONObject> slice = new ArrayList<>(liveListings.subList(from, to));
                boolean hasMore = to < liveListings.size();
                return page(slice, hasMore);
            }

            @Override
            public String batchUpdateListingsGraphql(List<Map<String, String>> items, StockXAccount ignored) {
                events.add("update:" + items.size());
                for (Map<String, String> item : items) {
                    submittedUpdates.put(item.get("listingId"), item.get("amount"));
                }
                return "batch-upd";
            }

            @Override
            public Map<String, JSONObject> verifyListingsByListingIds(List<String> listingIds, StockXAccount ignored) {
                Map<String, JSONObject> verified = new LinkedHashMap<>();
                for (String id : listingIds) {
                    String target = submittedUpdates.get(id);
                    verified.put(id, new JSONObject()
                            .fluentPut("amount", target != null ? Integer.parseInt(target) : 220)
                            .fluentPut("synced", true));
                }
                return verified;
            }

            @Override
            public String deleteItems(List<String> listingIds, StockXAccount ignored) {
                events.add("delete:" + listingIds.size());
                deletedIds.addAll(listingIds);
                // 真实 StockX 删单会立即缩小在线列表
                liveListings.removeIf(item -> listingIds.contains(item.getString("id")));
                return "batch-del";
            }

            @Override
            public Map<String, String> verifyDeleteBatch(String batchId, List<String> listingIds,
                                                         StockXAccount ignored, Supplier<Boolean> cancelCheck) {
                Map<String, String> map = new LinkedHashMap<>();
                for (String id : listingIds) {
                    map.put(id, "下架成功");
                }
                return map;
            }
        };

        TaskItemCapture capture = new TaskItemCapture();
        StockXService service = buildService(client, priceManager, capture.mapper);

        try {
            startDelistAllTask(accountName, 1001L);
            service.priceDownWithExcelForAccount(account, "STANDARD", ListingFetchMode.ALL);

            // 12 条上架记录（包含第 5、6 页的 L-9..L-12）全部被扫到且落入 task_item，零漏扫
            assertThat(capture.items.values())
                    .extracting(TaskItemDO::getListingId)
                    .containsExactlyInAnyOrder(
                            "L-1", "L-2", "L-3", "L-4", "L-5", "L-6",
                            "L-7", "L-8", "L-9", "L-10", "L-11", "L-12");

            // 第 1 批压价在查第 5 页前就实时提交；批量下架延迟到第 6 页扫完之后统一执行
            int firstUpdateIdx = events.indexOf("update:4");
            int page5Idx = events.indexOf("query:5");
            int page6Idx = events.indexOf("query:6");
            int deleteIdx = events.indexOf("delete:6");
            assertThat(firstUpdateIdx).isGreaterThan(-1).isLessThan(page5Idx);
            assertThat(deleteIdx).isGreaterThan(page6Idx);

            assertThat(deletedIds).containsExactly("L-2", "L-4", "L-6", "L-8", "L-10", "L-12");
            for (String deletedId : deletedIds) {
                assertThat(capture.byListingId(deletedId).getOperateResult()).isEqualTo("下架成功");
            }
        } finally {
            PriceSwitch.EXCHANGE_RATE = previousExchangeRate;
            TaskSwitch.clearExcelState(accountName, "STANDARD");
        }
    }

    @Test
    void retriesTransientSinglePageNullFailureAndCompletesScan() throws Exception {
        String accountName = "page-retry-ok-" + System.nanoTime();
        StockXAccount account = testAccount(accountName);
        PriceManager priceManager = priceManagerFor(modelNos -> Optional.of(List.of()));

        Map<Integer, AtomicInteger> pageAttempts = new HashMap<>();
        StockXClient client = new StockXClient() {
            @Override
            public JSONObject querySellingItemsByInventoryType(String inventoryType, Integer pageNumber,
                                                               StockXAccount ignored) {
                int attempt = pageAttempts.computeIfAbsent(pageNumber, k -> new AtomicInteger()).incrementAndGet();
                if (pageNumber == 2 && attempt <= 2) {
                    return null;
                }
                return switch (pageNumber) {
                    case 1 -> page(List.of(sellingItem("L-1", "SKU-1", "8.5", "42", 200, 180)), true);
                    case 2 -> page(List.of(sellingItem("L-2", "SKU-2", "8.5", "42", 200, 180)), true);
                    case 3 -> page(List.of(sellingItem("L-3", "SKU-3", "8.5", "42", 200, 180)), false);
                    default -> page(List.of(), false);
                };
            }
        };

        TaskItemCapture capture = new TaskItemCapture();
        StockXService service = buildService(client, priceManager, capture.mapper);

        try {
            TaskSwitch.tryStartExcel(accountName, "STANDARD", ListingFetchMode.ALL, null);
            TaskSwitch.setExcelTaskId(accountName, "STANDARD", ListingFetchMode.ALL, 1002L);
            TaskSwitch.setPriceDownInput(accountName, "STANDARD", ListingFetchMode.ALL, Map.of());
            TaskSwitch.setProcessOutsideExcel(accountName, "STANDARD", ListingFetchMode.ALL, false);

            service.priceDownWithExcelForAccount(account, "STANDARD", ListingFetchMode.ALL);

            assertThat(pageAttempts.get(2)).hasValue(3);
            assertThat(capture.items.values())
                    .extracting(TaskItemDO::getListingId)
                    .containsExactly("L-1", "L-2", "L-3");
        } finally {
            TaskSwitch.clearExcelState(accountName, "STANDARD");
        }
    }

    @Test
    void stopsGracefullyAfterRetryExhaustionAndStillExecutesPriorPendingDeletes() throws Exception {
        String accountName = "page-retry-exhausted-" + System.nanoTime();
        StockXAccount account = testAccount(accountName);
        PriceManager priceManager = priceManagerFor(modelNos -> Optional.of(List.of()));

        AtomicInteger page5Attempts = new AtomicInteger();
        List<String> deletedIds = new ArrayList<>();
        StockXClient client = new StockXClient() {
            @Override
            public JSONObject querySellingItemsByInventoryType(String inventoryType, Integer pageNumber,
                                                               StockXAccount ignored) {
                if (pageNumber <= 4) {
                    return page(List.of(sellingItem("L-" + pageNumber, "SKU-" + pageNumber, "8.5", "42", 200, 180)), true);
                }
                page5Attempts.incrementAndGet();
                return null;
            }

            @Override
            public String deleteItems(List<String> listingIds, StockXAccount ignored) {
                deletedIds.addAll(listingIds);
                return "batch-del-exhausted";
            }

            @Override
            public Map<String, String> verifyDeleteBatch(String batchId, List<String> listingIds,
                                                         StockXAccount ignored, Supplier<Boolean> cancelCheck) {
                Map<String, String> map = new LinkedHashMap<>();
                for (String id : listingIds) {
                    map.put(id, "下架成功");
                }
                return map;
            }
        };

        TaskItemCapture capture = new TaskItemCapture();
        StockXService service = buildService(client, priceManager, capture.mapper);

        try {
            startDelistAllTask(accountName, 1003L);
            assertThatCode(() -> service.priceDownWithExcelForAccount(account, "STANDARD", ListingFetchMode.ALL))
                    .doesNotThrowAnyException();

            assertThat(page5Attempts).hasValue(3);
            assertThat(deletedIds).containsExactly("L-1", "L-2", "L-3", "L-4");
            for (String lid : deletedIds) {
                assertThat(capture.byListingId(lid).getOperateResult()).isEqualTo("下架成功");
            }
        } finally {
            TaskSwitch.clearExcelState(accountName, "STANDARD");
        }
    }

    @Test
    void deduplicatesListingsAcrossPagesWithoutAbortingWhenAnEntireBatchIsDuplicate() throws Exception {
        String accountName = "dedup-pages-" + System.nanoTime();
        StockXAccount account = testAccount(accountName);
        PriceManager priceManager = priceManagerFor(modelNos -> Optional.of(List.of()));

        StockXClient client = new StockXClient() {
            @Override
            public JSONObject querySellingItemsByInventoryType(String inventoryType, Integer pageNumber,
                                                               StockXAccount ignored) {
                return switch (pageNumber) {
                    case 1 -> page(List.of(
                            sellingItem("L-1", "SKU-1", "8.5", "42", 200, 180),
                            sellingItem("L-2", "SKU-2", "8.5", "42", 200, 180)), true);
                    // 第 2~4 页包含重复项与新项 L-3
                    case 2 -> page(List.of(sellingItem("L-1", "SKU-1", "8.5", "42", 200, 180)), true);
                    case 3 -> page(List.of(sellingItem("L-2", "SKU-2", "8.5", "42", 200, 180)), true);
                    case 4 -> page(List.of(sellingItem("L-3", "SKU-3", "8.5", "42", 200, 180)), true);
                    // 第 5~8 页整批全部为重复项，但 hasMore 仍为 true，不能误判结束
                    case 5, 6, 7, 8 -> page(List.of(sellingItem("L-3", "SKU-3", "8.5", "42", 200, 180)), true);
                    // 第 9 页有新项 L-4
                    case 9 -> page(List.of(sellingItem("L-4", "SKU-4", "8.5", "42", 200, 180)), false);
                    default -> page(List.of(), false);
                };
            }
        };

        TaskItemCapture capture = new TaskItemCapture();
        StockXService service = buildService(client, priceManager, capture.mapper);

        try {
            TaskSwitch.tryStartExcel(accountName, "STANDARD", ListingFetchMode.ALL, null);
            TaskSwitch.setExcelTaskId(accountName, "STANDARD", ListingFetchMode.ALL, 1004L);
            TaskSwitch.setPriceDownInput(accountName, "STANDARD", ListingFetchMode.ALL, Map.of());
            TaskSwitch.setProcessOutsideExcel(accountName, "STANDARD", ListingFetchMode.ALL, false);

            service.priceDownWithExcelForAccount(account, "STANDARD", ListingFetchMode.ALL);

            assertThat(capture.items.values())
                    .extracting(TaskItemDO::getListingId)
                    .containsExactly("L-1", "L-2", "L-3", "L-4");
        } finally {
            TaskSwitch.clearExcelState(accountName, "STANDARD");
        }
    }

    @Test
    void persistsCompletedDeleteChunksImmediatelyWhenCancelledMidDelete() throws Exception {
        String accountName = "cancel-mid-delete-" + System.nanoTime();
        StockXAccount account = testAccount(accountName);
        PriceManager priceManager = priceManagerFor(modelNos -> Optional.of(List.of()));

        List<JSONObject> page1Items = new ArrayList<>();
        for (int i = 1; i <= 60; i++) {
            page1Items.add(sellingItem("L-" + i, "SKU-" + i, "8.5", "42", 200, 180));
        }
        List<Integer> deleteChunkSizes = new ArrayList<>();
        StockXClient client = new StockXClient() {
            @Override
            public JSONObject querySellingItemsByInventoryType(String inventoryType, Integer pageNumber,
                                                               StockXAccount ignored) {
                return pageNumber == 1 ? page(page1Items, false) : page(List.of(), false);
            }

            @Override
            public String deleteItems(List<String> listingIds, StockXAccount ignored) {
                deleteChunkSizes.add(listingIds.size());
                return "del-chunk-" + deleteChunkSizes.size();
            }

            @Override
            public Map<String, String> verifyDeleteBatch(String batchId, List<String> listingIds,
                                                         StockXAccount ignored, Supplier<Boolean> cancelCheck) {
                Map<String, String> map = new LinkedHashMap<>();
                for (String id : listingIds) {
                    map.put(id, "下架成功");
                }
                // 第一批 50 条校验完成后取消任务
                TaskSwitch.cancelExcel(accountName, "STANDARD", ListingFetchMode.ALL);
                return map;
            }
        };

        TaskItemCapture capture = new TaskItemCapture();
        StockXService service = buildService(client, priceManager, capture.mapper);

        try {
            startDelistAllTask(accountName, 1005L);
            service.priceDownWithExcelForAccount(account, "STANDARD", ListingFetchMode.ALL);

            assertThat(deleteChunkSizes).containsExactly(50);
            for (int i = 1; i <= 50; i++) {
                assertThat(capture.byListingId("L-" + i).getOperateResult()).isEqualTo("下架成功");
            }
            for (int i = 51; i <= 60; i++) {
                assertThat(capture.byListingId("L-" + i).getOperateResult()).isEqualTo("待下架-得物无价");
            }
        } finally {
            TaskSwitch.clearExcelState(accountName, "STANDARD");
        }
    }

    private static void startDelistAllTask(String accountName, long taskId) {
        TaskSwitch.tryStartExcel(accountName, "STANDARD", ListingFetchMode.ALL, null);
        TaskSwitch.setExcelTaskId(accountName, "STANDARD", ListingFetchMode.ALL, taskId);
        TaskSwitch.setPriceDownInput(accountName, "STANDARD", ListingFetchMode.ALL, Map.of());
        TaskSwitch.setProcessOutsideExcel(accountName, "STANDARD", ListingFetchMode.ALL, true);
        TaskSwitch.setUnprofitableAction(accountName, "STANDARD", ListingFetchMode.ALL, "delist");
    }

    private static StockXAccount testAccount(String accountName) {
        StockXAccount account = new StockXAccount();
        account.setName(accountName);
        account.setCountry("US");
        account.setTransferFeeRate(0.03);
        account.setMerchantFeeRate(0.07);
        account.setMinMerchantFee(5.0);
        account.setFreight(25);
        account.setMinProfit(0);
        return account;
    }

    private static StockXService buildService(StockXClient client,
                                              PriceManager priceManager,
                                              TaskItemMapper taskItemMapper) throws Exception {
        StockXService service = new StockXService();
        service.sellingItemsPageRetryBaseDelayMs = 0L;
        setField(service, "stockXClient", client);
        setField(service, "priceManager", priceManager);
        setField(service, "taskItemMapper", taskItemMapper);
        StockXPriceRateStateManager rateState = new StockXPriceRateStateManager(
                Clock.systemUTC(), Files.createTempDirectory("stockx-pagination-rate").resolve("state.json"));
        setField(service, "priceRateStateManager", rateState);
        setField(service, "priceUpdateCoordinator", new StockXPriceUpdateCoordinator(client, rateState));
        return service;
    }

    private static PriceManager priceManagerFor(java.util.function.Function<List<String>, Optional<List<PoisonPriceDO>>> batchLoader)
            throws Exception {
        PriceManager manager = new PriceManager();
        setField(manager, "poisonClient", new PoisonClient() {
            @Override
            public Optional<List<PoisonPriceDO>> tryBatchQueryPrice(List<String> modelNos) {
                return batchLoader.apply(modelNos);
            }

            @Override
            public Optional<List<PoisonPriceDO>> tryQueryPriceByModelNo(String modelNo) {
                return batchLoader.apply(List.of(modelNo));
            }
        });
        return manager;
    }

    private static JSONObject page(List<JSONObject> items, boolean hasMore) {
        JSONArray array = new JSONArray();
        array.addAll(items);
        return new JSONObject(true)
                .fluentPut("items", array)
                .fluentPut("hasMore", hasMore);
    }

    private static JSONObject sellingItem(String listingId, String styleId, String size, String euSize,
                                          int amount, int standardLowest) {
        return new JSONObject(true)
                .fluentPut("id", listingId)
                .fluentPut("styleId", styleId)
                .fluentPut("size", size)
                .fluentPut("euSize", euSize)
                .fluentPut("amount", amount)
                .fluentPut("standardLowest", standardLowest);
    }

    private static PoisonPriceDO poisonPrice(String modelNo, String euSize, int minPrice) {
        PoisonPriceDO price = new PoisonPriceDO();
        price.setModelNo(modelNo);
        price.setEuSize(euSize);
        price.setPrice(minPrice);
        return price;
    }

    private static void setField(Object target, String fieldName, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(fieldName);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static final class TaskItemCapture {
        final Map<Long, TaskItemDO> items = new LinkedHashMap<>();
        final AtomicLong idGen = new AtomicLong(1L);
        final TaskItemMapper mapper = (TaskItemMapper) Proxy.newProxyInstance(
                TaskItemMapper.class.getClassLoader(),
                new Class[]{TaskItemMapper.class},
                (proxy, method, args) -> {
                    if ("insert".equals(method.getName())) {
                        TaskItemDO item = (TaskItemDO) args[0];
                        long id = idGen.incrementAndGet();
                        item.setId(id);
                        items.put(id, item);
                        return 1;
                    }
                    if ("updateById".equals(method.getName())) {
                        TaskItemDO patch = (TaskItemDO) args[0];
                        TaskItemDO existing = items.get(patch.getId());
                        if (existing != null && patch.getOperateResult() != null) {
                            existing.setOperateResult(patch.getOperateResult());
                        }
                        if (existing != null && patch.getPoisonPrice() != null) {
                            existing.setPoisonPrice(patch.getPoisonPrice());
                        }
                        return 1;
                    }
                    return null;
                });

        TaskItemDO byListingId(String listingId) {
            return items.values().stream()
                    .filter(i -> listingId.equals(i.getListingId()))
                    .findFirst()
                    .orElseThrow();
        }
    }
}
