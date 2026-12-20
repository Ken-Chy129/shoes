package cn.ken.shoes.service;

import cn.ken.shoes.ShoesContext;
import cn.ken.shoes.client.PoisonClient;
import cn.ken.shoes.client.StockXClient;
import cn.ken.shoes.common.LightningPricePolicy;
import cn.ken.shoes.common.LightningPricePolicy.NoLightningAction;
import cn.ken.shoes.common.LightningPricePolicy.ResolutionStatus;
import cn.ken.shoes.common.ListingFetchMode;
import cn.ken.shoes.common.PriceDownType;
import cn.ken.shoes.config.PriceSwitch;
import cn.ken.shoes.config.TaskSwitch;
import cn.ken.shoes.exception.PoisonPriceUnavailableException;
import cn.ken.shoes.manager.PriceManager;
import cn.ken.shoes.manager.StockXPriceRateStateManager;
import cn.ken.shoes.manager.StockXPriceUpdateCoordinator;
import cn.ken.shoes.mapper.TaskItemMapper;
import cn.ken.shoes.mapper.TaskMapper;
import cn.ken.shoes.model.entity.PoisonPriceDO;
import cn.ken.shoes.model.entity.TaskDO;
import cn.ken.shoes.model.entity.TaskItemDO;
import cn.ken.shoes.model.stockx.StockXAccount;
import cn.ken.shoes.model.stockx.StockXFeeConfig;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LightningPriceDownTest {

    @Test
    void resolvesLightningCostAccordingToThresholdAndMissingLightningPolicy() {
        LightningPricePolicy delistPolicy = LightningPricePolicy.of(50, "delist");
        LightningPricePolicy add100Policy = LightningPricePolicy.of(50, "add_100");

        // 闪电 1000，minprice 950，差值 <= 50 -> 按 950 算
        PoisonPriceDO withinThreshold = poisonPrice("SKU-1", "42", 950, 1000, true);
        assertThat(delistPolicy.resolve(withinThreshold))
                .isEqualTo(new LightningPricePolicy.Resolution(ResolutionStatus.RESOLVED, 950));

        // 闪电 1001，minprice 950，差值 > 50 -> 按 1001 算
        PoisonPriceDO overThreshold = poisonPrice("SKU-1", "42", 950, 1001, true);
        assertThat(delistPolicy.resolve(overThreshold))
                .isEqualTo(new LightningPricePolicy.Resolution(ResolutionStatus.RESOLVED, 1001));

        // 无闪电价但有 minprice：选下架 vs 选 minprice + 100 元
        PoisonPriceDO noLightning = poisonPrice("SKU-1", "42", 900, null, true);
        assertThat(delistPolicy.resolve(noLightning))
                .isEqualTo(new LightningPricePolicy.Resolution(ResolutionStatus.NO_LIGHTNING_PRICE, null));
        assertThat(add100Policy.resolve(noLightning))
                .isEqualTo(new LightningPricePolicy.Resolution(ResolutionStatus.RESOLVED, 1000));

        // 连 minprice 都没有：即使选了加一百也必须下架
        assertThat(add100Policy.resolve(null))
                .isEqualTo(new LightningPricePolicy.Resolution(ResolutionStatus.NO_MIN_PRICE, null));
        assertThat(add100Policy.resolve(poisonPrice("SKU-1", "42", null, null, true)))
                .isEqualTo(new LightningPricePolicy.Resolution(ResolutionStatus.NO_MIN_PRICE, null));
    }

    @Test
    void refreshesLegacyUnresolvedCacheBeforeResolvingLightningPrice() throws Exception {
        String modelNo = "LEGACY-LIGHTNING-" + System.nanoTime();
        PriceManager manager = new PriceManager();
        setField(manager, "poisonClient", new PoisonClient() {
            @Override
            public Optional<List<PoisonPriceDO>> tryQueryChannelPriceByModelNo(String queriedModelNo) {
                return Optional.of(List.of(poisonPrice(queriedModelNo, "42", 950, 990, true)));
            }
        });
        // 模拟启动时从数据库加载的历史旧记录（channelResolved=false 且无渠道字段）
        PoisonPriceDO legacy = poisonPrice(modelNo, "42", 950, null, false);
        manager.importPrice(Map.of(modelNo, Map.of("42", legacy)));

        LightningPricePolicy.Resolution resolution = manager.getLightningPoisonPriceOrThrow(
                modelNo, "42", new LightningPricePolicy(50, NoLightningAction.DELIST));

        assertThat(resolution).isEqualTo(new LightningPricePolicy.Resolution(ResolutionStatus.RESOLVED, 950));
    }

    @Test
    void throwsUnavailableInsteadOfFalseDelistWhenChannelSourceFailsEvenWithNonChannelFallbackCached() throws Exception {
        String modelNo = "FALLBACK-ONLY-" + System.nanoTime();
        PriceManager manager = new PriceManager();
        setField(manager, "poisonClient", new PoisonClient() {
            @Override
            public Optional<List<PoisonPriceDO>> tryQueryChannelPriceByModelNo(String queriedModelNo) {
                // Partner 渠道源故障不可用
                return Optional.empty();
            }

            @Override
            public Optional<List<PoisonPriceDO>> tryQueryPriceByModelNo(String queriedModelNo) {
                // Legacy 回退源只有最低价、无闪电字段（channelResolved=false）
                return Optional.of(List.of(poisonPrice(queriedModelNo, "42", 900, null, false)));
            }
        });
        // 先由普通查价把无渠道回退源结果写入了缓存
        assertThat(manager.getPoisonPriceOrThrow(modelNo, "42")).isEqualTo(900);

        // 闪电压价查价绝不能拿无渠道回退源判“无闪电价”下架，必须抛出不可用异常走本轮跳过
        assertThatThrownBy(() -> manager.getLightningPoisonPriceOrThrow(
                modelNo, "42", new LightningPricePolicy(50, NoLightningAction.DELIST)))
                .isInstanceOf(PoisonPriceUnavailableException.class);
    }

    @Test
    void preventsRunningNormalAndLightningPriceDownOnSameAccountAndInventory() {
        String account = "mutex-account-" + System.nanoTime();
        LightningPricePolicy policy = LightningPricePolicy.of(50, "delist");
        try {
            assertThat(TaskSwitch.tryStartExcel(account, "STANDARD", ListingFetchMode.ALL, null)).isTrue();
            // 同通道冲突
            assertThat(TaskSwitch.tryStartExcel(account, "STANDARD", ListingFetchMode.ALL, policy)).isFalse();
            // 跨获取方式（ALL vs EXCEL_SEARCH）也不允许普通压价与闪电压价混跑
            assertThat(TaskSwitch.tryStartExcel(account, "STANDARD", ListingFetchMode.EXCEL_SEARCH, policy)).isFalse();

            TaskSwitch.clearExcelState(account, "STANDARD");
            assertThat(TaskSwitch.tryStartExcel(account, "STANDARD", ListingFetchMode.ALL, policy)).isTrue();
            assertThat(TaskSwitch.getLightningPolicy(account, "STANDARD", ListingFetchMode.ALL)).isEqualTo(policy);
            assertThat(TaskSwitch.tryStartExcel(account, "STANDARD", ListingFetchMode.EXCEL_SEARCH, null)).isFalse();
        } finally {
            TaskSwitch.clearExcelState(account, "STANDARD");
        }
    }

    @Test
    void executesLightningPriceDownEndToEndWithDelistAndExcelFloorProtection() throws Exception {
        String accountName = "lightning-e2e-" + System.nanoTime();
        Double previousExchangeRate = PriceSwitch.EXCHANGE_RATE;
        PriceSwitch.EXCHANGE_RATE = 7.0;
        StockXAccount account = new StockXAccount();
        account.setName(accountName);
        account.setTransferFeeRate(0.03);
        account.setMerchantFeeRate(0.07);
        account.setMinMerchantFee(5.0);
        account.setFreight(25);
        account.setMinProfit(0);
        // 设置极高的 3.5 专属最低利润，验证闪电压价即使复用填了“得物3.5”的旧 Excel 也不会误用 3.5 费率
        StockXFeeConfig highSpecial35Fee = new StockXFeeConfig();
        highSpecial35Fee.setTransferFeeRate(0.03);
        highSpecial35Fee.setMerchantFeeRate(0.07);
        highSpecial35Fee.setMinMerchantFee(5.0);
        highSpecial35Fee.setFreight(25);
        highSpecial35Fee.setMinProfit(500);
        account.setSpecialStyle35FeeConfig(highSpecial35Fee);

        PriceManager priceManager = new PriceManager();
        setField(priceManager, "poisonClient", new PoisonClient() {
            @Override
            public Optional<List<PoisonPriceDO>> tryBatchQueryChannelPrice(List<String> modelNos) {
                List<PoisonPriceDO> result = new ArrayList<>();
                for (String modelNo : modelNos) {
                    switch (modelNo) {
                        // 闪电 1000，minprice 950（差 50 <= 50）-> 按 950 元算成本
                        case "SKU-NEAR" -> result.add(poisonPrice(modelNo, "42", 950, 1000, true));
                        // 只有 minprice 900，无闪电价
                        case "SKU-NO-LIGHTNING" -> result.add(poisonPrice(modelNo, "42", 900, null, true));
                        // 连 minprice 都没有 -> 空
                        default -> {
                        }
                    }
                }
                return Optional.of(result);
            }
        });

        Map<String, String> submittedUpdates = new LinkedHashMap<>();
        List<String> deletedIds = new ArrayList<>();
        StockXClient stockXClient = new StockXClient() {
            @Override
            public JSONObject querySellingItemsByInventoryType(String inventoryType, Integer pageNumber,
                                                               StockXAccount ignored) {
                JSONArray items = new JSONArray();
                items.add(sellingItem("L-NEAR", "SKU-NEAR", "8.5", "42", 220, 200));
                items.add(sellingItem("L-NO-LT", "SKU-NO-LIGHTNING", "8.5", "42", 220, 200));
                items.add(sellingItem("L-NONE", "SKU-NO-MIN", "8.5", "42", 220, 200));
                return new JSONObject().fluentPut("items", items).fluentPut("hasMore", false);
            }

            @Override
            public String batchUpdateListingsGraphql(List<Map<String, String>> items, StockXAccount ignored) {
                for (Map<String, String> item : items) {
                    submittedUpdates.put(item.get("listingId"), item.get("amount"));
                }
                return "batch-lightning";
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
                deletedIds.addAll(listingIds);
                return "del-batch";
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

        Map<Long, TaskItemDO> taskItems = new LinkedHashMap<>();
        Map<Long, List<String>> operateResultHistory = new LinkedHashMap<>();
        AtomicLong idGen = new AtomicLong(100L);
        TaskItemMapper taskItemMapper = (TaskItemMapper) Proxy.newProxyInstance(
                TaskItemMapper.class.getClassLoader(),
                new Class[]{TaskItemMapper.class},
                (proxy, method, args) -> {
                    if ("insert".equals(method.getName())) {
                        TaskItemDO item = (TaskItemDO) args[0];
                        long id = idGen.incrementAndGet();
                        item.setId(id);
                        taskItems.put(id, item);
                        return 1;
                    }
                    if ("updateById".equals(method.getName())) {
                        TaskItemDO patch = (TaskItemDO) args[0];
                        TaskItemDO existing = taskItems.get(patch.getId());
                        if (existing != null && patch.getOperateResult() != null) {
                            existing.setOperateResult(patch.getOperateResult());
                            operateResultHistory.computeIfAbsent(patch.getId(), k -> new ArrayList<>())
                                    .add(patch.getOperateResult());
                        }
                        if (existing != null && patch.getPoisonPrice() != null) {
                            existing.setPoisonPrice(patch.getPoisonPrice());
                        }
                        return 1;
                    }
                    return null;
                });

        StockXService service = new StockXService();
        setField(service, "stockXClient", stockXClient);
        setField(service, "priceManager", priceManager);
        setField(service, "taskItemMapper", taskItemMapper);
        StockXPriceRateStateManager rateState = new StockXPriceRateStateManager(
                Clock.systemUTC(), Files.createTempDirectory("lightning-rate").resolve("state.json"));
        setField(service, "priceRateStateManager", rateState);
        setField(service, "priceUpdateCoordinator", new StockXPriceUpdateCoordinator(stockXClient, rateState));

        // 上传带美元最低价保护线的 Excel（即使旧表格残留了 POISON_35 压价类型，闪电压价也应忽略并按默认费率压价）
        Map<String, ShoesContext.PriceDownConfig> excelInput = Map.of(
                "SKU-NEAR:8.5", new ShoesContext.PriceDownConfig(180, false, PriceDownType.POISON_35));

        try {
            // 场景1：无闪电价选择下架 -> SKU-NEAR 按 950 压价到 199，SKU-NO-LIGHTNING 与 SKU-NO-MIN 均下架
            TaskSwitch.tryStartExcel(accountName, "STANDARD", ListingFetchMode.ALL,
                    LightningPricePolicy.of(50, "delist"));
            TaskSwitch.setExcelTaskId(accountName, "STANDARD", ListingFetchMode.ALL, 1L);
            TaskSwitch.setPriceDownInput(accountName, "STANDARD", ListingFetchMode.ALL, excelInput);
            TaskSwitch.setProcessOutsideExcel(accountName, "STANDARD", ListingFetchMode.ALL, true);
            TaskSwitch.setUnprofitableAction(accountName, "STANDARD", ListingFetchMode.ALL, "delist");

            service.priceDownWithExcelForAccount(account, "STANDARD", ListingFetchMode.ALL);

            assertThat(submittedUpdates).containsEntry("L-NEAR", "199");
            assertThat(deletedIds).containsExactlyInAnyOrder("L-NO-LT", "L-NONE");
            TaskItemDO nearItem = taskItems.values().stream()
                    .filter(i -> "L-NEAR".equals(i.getListingId())).findFirst().orElseThrow();
            assertThat(nearItem.getPoisonPrice()).isEqualByComparingTo(BigDecimal.valueOf(950));
            TaskItemDO noLtItem = taskItems.values().stream()
                    .filter(i -> "L-NO-LT".equals(i.getListingId())).findFirst().orElseThrow();
            TaskItemDO noMinItem = taskItems.values().stream()
                    .filter(i -> "L-NONE".equals(i.getListingId())).findFirst().orElseThrow();
            assertThat(operateResultHistory.get(noLtItem.getId())).contains("待下架-得物无闪电价", "下架成功");
            assertThat(operateResultHistory.get(noMinItem.getId())).contains("待下架-得物无价", "下架成功");

            // 场景2：无闪电价选择 minprice + 100 元 -> SKU-NO-LIGHTNING 按 900 + 100 = 1000 元压价，SKU-NO-MIN 仍下架
            submittedUpdates.clear();
            deletedIds.clear();
            taskItems.clear();
            operateResultHistory.clear();
            TaskSwitch.setLightningPolicy(accountName, "STANDARD", ListingFetchMode.ALL,
                    LightningPricePolicy.of(50, "add_100"));

            service.priceDownWithExcelForAccount(account, "STANDARD", ListingFetchMode.ALL);

            assertThat(submittedUpdates).containsEntry("L-NEAR", "199").containsEntry("L-NO-LT", "199");
            assertThat(deletedIds).containsExactly("L-NONE");
            TaskItemDO add100Item = taskItems.values().stream()
                    .filter(i -> "L-NO-LT".equals(i.getListingId())).findFirst().orElseThrow();
            assertThat(add100Item.getPoisonPrice()).isEqualByComparingTo(BigDecimal.valueOf(1000));
        } finally {
            PriceSwitch.EXCHANGE_RATE = previousExchangeRate;
            TaskSwitch.clearExcelState(accountName, "STANDARD");
        }
    }

    @Test
    void includesLightningPriceDownInRoundBasedRetentionTypes() {
        assertThat(TaskItemRetentionService.ROUND_BASED_TYPES)
                .contains("price_down", "lightning_price_down");
    }

    @Test
    void cancellingStaleFinishedTaskDoesNotCancelRunningLightningTaskOnSameChannel() {
        String accountName = "cancel-guard-" + System.nanoTime();
        TaskDO staleFinishedTask = new TaskDO();
        staleFinishedTask.setId(10L);
        staleFinishedTask.setTaskType("price_down");
        staleFinishedTask.setAccountName(accountName);
        staleFinishedTask.setStatus(TaskDO.TaskStatusEnum.CANCEL.getCode());
        staleFinishedTask.setParams("{\"inventoryType\":\"STANDARD\",\"listingFetchMode\":\"all\"}");

        TaskDO activeLightningTask = new TaskDO();
        activeLightningTask.setId(20L);
        activeLightningTask.setTaskType("lightning_price_down");
        activeLightningTask.setAccountName(accountName);
        activeLightningTask.setStatus(TaskDO.TaskStatusEnum.RUNNING.getCode());
        activeLightningTask.setParams("{\"inventoryType\":\"STANDARD\",\"listingFetchMode\":\"all\"}");

        TaskMapper taskMapper = (TaskMapper) Proxy.newProxyInstance(
                TaskMapper.class.getClassLoader(),
                new Class[]{TaskMapper.class},
                (proxy, method, args) -> {
                    if ("selectById".equals(method.getName())) {
                        Long id = (Long) args[0];
                        return Long.valueOf(10L).equals(id) ? staleFinishedTask : activeLightningTask;
                    }
                    return null;
                });
        TaskService taskService = new TaskService(taskMapper, null, null);

        try {
            TaskSwitch.tryStartExcel(accountName, "STANDARD", ListingFetchMode.ALL,
                    LightningPricePolicy.of(50, "delist"));
            TaskSwitch.setExcelTaskId(accountName, "STANDARD", ListingFetchMode.ALL, 20L);

            taskService.cancelTaskById(10L);
            assertThat(TaskSwitch.isExcelCancelled(accountName, "STANDARD", ListingFetchMode.ALL)).isFalse();

            taskService.cancelTaskById(20L);
            assertThat(TaskSwitch.isExcelCancelled(accountName, "STANDARD", ListingFetchMode.ALL)).isTrue();
        } finally {
            TaskSwitch.clearExcelState(accountName, "STANDARD");
        }
    }

    private static PoisonPriceDO poisonPrice(String modelNo, String euSize,
                                             Integer minPrice, Integer lightningPrice,
                                             boolean channelResolved) {
        PoisonPriceDO price = new PoisonPriceDO();
        price.setModelNo(modelNo);
        price.setEuSize(euSize);
        price.setPrice(minPrice);
        price.setLightningPrice(lightningPrice);
        price.setChannelResolved(channelResolved);
        return price;
    }

    private static JSONObject sellingItem(String listingId, String styleId, String usSize, String euSize,
                                          int amount, int standardLowest) {
        return new JSONObject()
                .fluentPut("id", listingId)
                .fluentPut("styleId", styleId)
                .fluentPut("size", usSize)
                .fluentPut("euSize", euSize)
                .fluentPut("amount", amount)
                .fluentPut("standardLowest", standardLowest);
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
