package cn.ken.shoes.manager;

import cn.hutool.core.util.StrUtil;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import cn.ken.shoes.ShoesContext;
import cn.ken.shoes.client.StockXClient;
import cn.ken.shoes.common.LightningPricePolicy;
import cn.ken.shoes.common.ListingFetchMode;
import cn.ken.shoes.common.DelistMode;
import cn.ken.shoes.common.ModelSearchOperation;
import cn.ken.shoes.common.TaskTypeEnum;
import cn.ken.shoes.common.StockXOrderCategory;
import cn.ken.shoes.common.StockXPurchaseOperation;
import cn.ken.shoes.config.StockXConfig;
import cn.ken.shoes.config.TaskSwitch;
import cn.ken.shoes.mapper.TaskItemMapper;
import cn.ken.shoes.mapper.TaskMapper;
import cn.ken.shoes.model.entity.TaskDO;
import cn.ken.shoes.model.excel.StockXDelistInputExcel;
import cn.ken.shoes.model.excel.ModelNoSearchExcel;
import cn.ken.shoes.model.excel.ModelSearchListingByModelExcel;
import cn.ken.shoes.model.excel.ModelSearchListingExcel;
import cn.ken.shoes.model.excel.StockXBidDeleteInputExcel;
import cn.ken.shoes.model.excel.StockXBidInputExcel;
import cn.ken.shoes.model.excel.StockXBidUpdateInputExcel;
import cn.ken.shoes.model.excel.StockXCustodialPriceInputExcel;
import cn.ken.shoes.model.search.ModelNoSearchSizeFilter;
import cn.ken.shoes.model.stockx.StockXAccount;
import cn.ken.shoes.model.stockx.StockXBidFeePolicy;
import cn.ken.shoes.service.StockXService;
import cn.ken.shoes.service.StockXReplenishmentService;
import cn.ken.shoes.service.StockXShippingExtensionService;
import cn.ken.shoes.service.EbayPriceSyncService;
import cn.ken.shoes.service.EbayBulkListingService;
import cn.ken.shoes.service.EbayPoisonListingService;
import cn.ken.shoes.service.EbayDelistService;
import cn.ken.shoes.service.EbayOrderFetchService;
import cn.ken.shoes.service.EbayTrackingUploadService;
import cn.ken.shoes.service.EbayProfitPriceService;
import cn.ken.shoes.model.excel.EbayProfitTargetExcel;
import cn.ken.shoes.model.excel.EbayTrackingExcel;
import cn.ken.shoes.task.*;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 任务执行管理器
 */
@Slf4j
@Component
public class TaskExecutorManager {

    @Resource
    private StockXService stockXService;

    @Resource
    private StockXClient stockXClient;

    @Resource
    private StockXPriceUpdateCoordinator priceUpdateCoordinator;

    @Resource
    private KcTaskRunner kcTaskRunner;

    @Resource
    private KcPriceDownTaskRunner kcPriceDownTaskRunner;

    @Resource
    private TaskMapper taskMapper;

    @Resource
    private TaskItemMapper taskItemMapper;

    @Resource
    private PriceManager priceManager;

    @Resource
    private StockXShippingExtensionService shippingExtensionService;

    @Resource
    private StockXReplenishmentService replenishmentService;

    @Resource
    private EbayPriceSyncService ebayPriceSyncService;

    @Resource
    private EbayBulkListingService ebayBulkListingService;

    @Resource
    private EbayPoisonListingService ebayPoisonListingService;

    @Resource
    private cn.ken.shoes.service.EbayListingManageService ebayListingManageService;

    @Resource
    private EbayDelistService ebayDelistService;

    @Resource
    private EbayOrderFetchService ebayOrderFetchService;

    @Resource
    private EbayTrackingUploadService ebayTrackingUploadService;

    @Resource
    private EbayProfitPriceService ebayProfitPriceService;

    @Resource
    private TaskInputSnapshotStore taskInputSnapshotStore;

    /**
     * 启动任务（KC平台）
     */
    public synchronized Long startTask(TaskTypeEnum taskType) {
        switch (taskType) {
            case LISTING -> {
                if (kcTaskRunner.isInit()) {
                    return null;
                }
                TaskSwitch.CANCEL_KC_LISTING_TASK = false;
                Long kcListingTaskId = createTask("kickscrew", taskType.getCode());
                TaskSwitch.CURRENT_KC_LISTING_TASK_ID = kcListingTaskId;
                TaskSwitch.CURRENT_KC_LISTING_ROUND = 0;
                new Thread(kcTaskRunner, "KC-Listing-Task").start();
                return kcListingTaskId;
            }
            case PRICE_DOWN -> {
                if (kcPriceDownTaskRunner.isInit()) {
                    return null;
                }
                TaskSwitch.CANCEL_KC_PRICE_DOWN_TASK = false;
                Long kcPdTaskId = createTask("kickscrew", taskType.getCode());
                TaskSwitch.CURRENT_KC_PRICE_DOWN_TASK_ID = kcPdTaskId;
                TaskSwitch.CURRENT_KC_PRICE_DOWN_ROUND = 0;
                new Thread(kcPriceDownTaskRunner, "KC-PriceDown-Task").start();
                return kcPdTaskId;
            }
            default -> {
                log.warn("startTask不支持的任务类型: {}", taskType);
                return null;
            }
        }
    }

    public void cancelTask(TaskTypeEnum taskType) {
        switch (taskType) {
            case LISTING -> TaskSwitch.CANCEL_KC_LISTING_TASK = true;
            case PRICE_DOWN -> TaskSwitch.CANCEL_KC_PRICE_DOWN_TASK = true;
            default -> log.warn("cancelTask不支持的任务类型: {}", taskType);
        }
    }

    /**
     * 服务重启后自动恢复运行中的任务。
     * 崩溃/重启会丢失 JVM 内的任务线程与 TaskSwitch 状态，但 DB task 表里 status=running 的行完整保留了恢复所需入参。
     * 流程：快照 running 行 -> 全部置为 shelved -> 对 resumeOnStartup=true 的类型按 (platform, code) 重新拉起（新建任务行重跑）。
     * 注意：必须在 StockX 账号配置加载完成后调用（依赖 StockXConfig.getAccount）。
     */
    public void resumeRunningTasks() {
        List<TaskDO> runningTasks = taskMapper.selectList(new QueryWrapper<TaskDO>().eq("status", "running"));
        // 先把旧的 running 行统一置为 shelved（此时尚未重建新行，不受影响）
        taskMapper.shelveHistoryTasks(List.of());
        if (runningTasks == null || runningTasks.isEmpty()) {
            return;
        }
        int resumed = 0;
        for (TaskDO task : runningTasks) {
            TaskTypeEnum taskType = TaskTypeEnum.fromCode(task.getTaskType());
            if (taskType == null || !taskType.isResumeOnStartup()) {
                continue;
            }
            try {
                if (resumeTask(task, taskType)) {
                    resumed++;
                    log.info("重启恢复任务成功: platform={}, type={}, account={}, oldTaskId={}",
                            task.getPlatform(), taskType.getDesc(), task.getAccountName(), task.getId());
                }
            } catch (Exception e) {
                log.error("重启恢复任务失败: platform={}, type={}, account={}, oldTaskId={}, params={}",
                        task.getPlatform(), taskType.getDesc(), task.getAccountName(), task.getId(), task.getParams(), e);
            }
        }
        log.info("重启任务恢复完成，共恢复 {} 个任务（扫描 {} 个运行中任务）", resumed, runningTasks.size());
    }

    /**
     * 按 (platform, taskType) 分派到对应的 start* 方法重新拉起。返回是否成功分派。
     */
    private boolean resumeTask(TaskDO task, TaskTypeEnum taskType) {
        String platform = task.getPlatform();
        String account = task.getAccountName();
        JSONObject params = task.getParams() == null ? new JSONObject() : JSONObject.parseObject(task.getParams());
        if ("kickscrew".equals(platform)) {
            return switch (taskType) {
                case LISTING -> startTask(TaskTypeEnum.LISTING) != null;
                case PRICE_DOWN -> startTask(TaskTypeEnum.PRICE_DOWN) != null;
                default -> false;
            };
        }
        if ("stockx".equals(platform)) {
            if (StockXConfig.getAccount(account) == null) {
                return false;
            }
            return switch (taskType) {
                case PRICE_DOWN, LIGHTNING_PRICE_DOWN -> {
                    boolean hasExcel = params.getBooleanValue("hasExcel");
                    Map<String, ShoesContext.PriceDownConfig> input = Map.of();
                    if (hasExcel) {
                        var snapshot = taskInputSnapshotStore.loadPriceDown(task.getId());
                        if (snapshot.isEmpty()) {
                            log.error("重启恢复压价任务失败：历史Excel快照不存在, taskId:{}", task.getId());
                            yield false;
                        }
                        input = snapshot.get();
                    }
                    yield startExcelPriceDown(
                            account,
                            params.getString("inventoryType"),
                            hasExcel,
                            params.getBooleanValue("processOutsideExcel"),
                            params.getString("unprofitableAction"),
                            params.getLongValue("interval"),
                            listingFetchMode(params),
                            input,
                            taskType,
                            extractLightningPolicy(taskType, params)) != null;
                }
                case MODEL_SEARCH -> {
                    ModelSearchOperation operation = ModelSearchOperation.fromCode(params.getString("operation"));
                    if (operation == null) {
                        yield startSearchList(
                                account,
                                params.getString("keywords"),
                                params.getString("sorts"),
                                params.getIntValue("pageCount"),
                                params.getString("searchType"),
                                params.getIntValue("maxListCount"),
                                true,
                                readModelNoSizeFilters(params)) != null;
                    }
                    yield startModelSearchFromSnapshot(account, operation, task.getId()) != null;
                }
                case LISTING -> {
                    if (isModelNoSearch(params) && params.getString("keywords") == null) {
                        var snapshot = taskInputSnapshotStore.loadSearchModelNoInput(task.getId());
                        if (snapshot.isEmpty()) {
                            log.error("重启恢复货号搜索上架失败：历史货号快照不存在, taskId:{}", task.getId());
                            yield false;
                        }
                        yield startModelNoSearchList(account, snapshot.get(),
                                params.getString("searchType"), params.getIntValue("maxListCount")) != null;
                    }
                    yield startSearchList(
                            account,
                            params.getString("keywords"),
                            params.getString("sorts"),
                            params.getIntValue("pageCount"),
                            params.getString("searchType"),
                            params.getIntValue("maxListCount"),
                            isModelNoSearch(params)) != null;
                }
                default -> false;
            };
        }
        if ("ebay".equals(platform) && taskType == TaskTypeEnum.EBAY_PRICE_SYNC) {
            return startEbayPriceSync(params.getLongValue("intervalHours"),
                    params.getBigDecimal("priceMultiplier"), params.getBigDecimal("priceAddition")) != null;
        }
        if ("ebay".equals(platform) && (taskType == TaskTypeEnum.EBAY_PROFIT_PRICE
                || taskType == TaskTypeEnum.EBAY_PROMO_PROFIT_PRICE)) {
            return startEbayProfitPriceFromSnapshot(task, params) != null;
        }
        log.warn("重启恢复：不支持的平台: {}", platform);
        return false;
    }

    /**
     * 手动继续已暂停任务：复用原任务ID和已完成明细，不创建新任务行。
     */
    public Long resumePausedTask(TaskDO task) {
        if (task == null || !"stockx".equals(task.getPlatform())) {
            return null;
        }
        TaskTypeEnum taskType = TaskTypeEnum.fromCode(task.getTaskType());
        if (taskType == null) {
            return null;
        }
        JSONObject params = task.getParams() == null ? new JSONObject() : JSONObject.parseObject(task.getParams());
        return switch (taskType) {
            case PRICE_DOWN, LIGHTNING_PRICE_DOWN -> resumeExcelPriceDown(task, taskType, params);
            case LISTING -> resumeSearchList(task, params, isModelNoSearch(params));
            case MODEL_SEARCH -> ModelSearchOperation.fromCode(params.getString("operation")) != null
                    ? resumeModelSearch(task, params)
                    : resumeSearchList(task, params, true);
            case EXCEL_DELIST -> resumeExcelDelist(task, params);
            case PURCHASE_GUIDANCE -> resumePurchaseGuidance(task, params);
            default -> null;
        };
    }

    /**
     * 按历史任务保存的平台、账号与参数创建一个全新的任务。
     */
    public boolean canRerun(TaskDO task) {
        if (task == null) {
            return false;
        }
        TaskTypeEnum taskType = TaskTypeEnum.fromCode(task.getTaskType());
        if (taskType == null || taskType == TaskTypeEnum.UPDATE_CUSTODIAL_PRICES) {
            return false;
        }
        if ("stockx".equals(task.getPlatform())) {
            return true;
        }
        return ("kickscrew".equals(task.getPlatform())
                && (taskType == TaskTypeEnum.LISTING || taskType == TaskTypeEnum.PRICE_DOWN))
                || ("ebay".equals(task.getPlatform())
                && (taskType == TaskTypeEnum.EBAY_PRICE_SYNC
                || taskType == TaskTypeEnum.EBAY_PROFIT_PRICE
                || taskType == TaskTypeEnum.EBAY_PROMO_PROFIT_PRICE
                || taskType == TaskTypeEnum.EBAY_BULK_LISTING
                || taskType == TaskTypeEnum.EBAY_POISON_LISTING
                || taskType == TaskTypeEnum.EBAY_DELIST
                || taskType == TaskTypeEnum.EBAY_ZERO_STOCK
                || taskType == TaskTypeEnum.EBAY_FETCH_ORDERS
                || taskType == TaskTypeEnum.EBAY_ADD_TRACKING
                || taskType == TaskTypeEnum.EBAY_FETCH_LISTINGS
                || taskType == TaskTypeEnum.EBAY_END_LISTINGS
                || taskType == TaskTypeEnum.EBAY_RELIST_LISTINGS
                || taskType == TaskTypeEnum.EBAY_SET_PRICE
                || taskType == TaskTypeEnum.EBAY_SET_QUANTITY));
    }

    public Long rerunTask(TaskDO source) {
        if (!canRerun(source)) {
            return null;
        }
        TaskTypeEnum taskType = TaskTypeEnum.fromCode(source.getTaskType());
        if (taskType == null) {
            return null;
        }
        JSONObject params = source.getParams() == null ? new JSONObject() : JSONObject.parseObject(source.getParams());
        if ("kickscrew".equals(source.getPlatform())) {
            return startTask(taskType);
        }
        if ("ebay".equals(source.getPlatform()) && taskType == TaskTypeEnum.EBAY_PRICE_SYNC) {
            return startEbayPriceSync(params.getLongValue("intervalHours"),
                    params.getBigDecimal("priceMultiplier"), params.getBigDecimal("priceAddition"));
        }
        if ("ebay".equals(source.getPlatform()) && (taskType == TaskTypeEnum.EBAY_PROFIT_PRICE
                || taskType == TaskTypeEnum.EBAY_PROMO_PROFIT_PRICE)) {
            return startEbayProfitPriceFromSnapshot(source, params);
        }
        if ("ebay".equals(source.getPlatform()) && taskType == TaskTypeEnum.EBAY_DELIST) {
            return startEbayDelist(styleIds(params));
        }
        if ("ebay".equals(source.getPlatform()) && taskType == TaskTypeEnum.EBAY_ZERO_STOCK) {
            return startEbayZeroStock(styleIds(params));
        }
        if ("ebay".equals(source.getPlatform()) && taskType == TaskTypeEnum.EBAY_FETCH_ORDERS) {
            return startEbayFetchOrders(params.getInteger("days"));
        }
        if ("ebay".equals(source.getPlatform()) && taskType == TaskTypeEnum.EBAY_ADD_TRACKING) {
            var snapshot = taskInputSnapshotStore.loadEbayTrackingInput(source.getId());
            return snapshot.isEmpty() || snapshot.get().isEmpty()
                    ? null : startEbayAddTracking(snapshot.get());
        }
        if ("ebay".equals(source.getPlatform()) && taskType == TaskTypeEnum.EBAY_FETCH_LISTINGS) {
            return ebayListingManageService.startFetch(params.getString("scope"), params.getInteger("viewDays"));
        }
        if ("ebay".equals(source.getPlatform()) && taskType == TaskTypeEnum.EBAY_REBIND_DECOUPLED) {
            return ebayListingManageService.startRebindDecoupled(
                    params.getInteger("maxCount"), params.getBoolean("dryRun"), null);
        }
        if ("ebay".equals(source.getPlatform()) && (taskType == TaskTypeEnum.EBAY_END_LISTINGS
                || taskType == TaskTypeEnum.EBAY_RELIST_LISTINGS)) {
            var snapshot = taskInputSnapshotStore.loadEbayItemIdInput(source.getId());
            if (snapshot.isEmpty() || snapshot.get().isEmpty()) {
                return null;
            }
            return taskType == TaskTypeEnum.EBAY_END_LISTINGS
                    ? ebayListingManageService.startEnd(snapshot.get())
                    : ebayListingManageService.startRelist(snapshot.get());
        }
        if ("ebay".equals(source.getPlatform()) && taskType == TaskTypeEnum.EBAY_SET_PRICE) {
            var snapshot = taskInputSnapshotStore.loadEbaySetPriceInput(source.getId());
            return snapshot.isEmpty() || snapshot.get().isEmpty()
                    ? null : ebayListingManageService.startSetPrice(snapshot.get());
        }
        if ("ebay".equals(source.getPlatform()) && taskType == TaskTypeEnum.EBAY_SET_QUANTITY) {
            var snapshot = taskInputSnapshotStore.loadEbaySetQuantityInput(source.getId());
            return snapshot.isEmpty() || snapshot.get().isEmpty()
                    ? null : ebayListingManageService.startSetQuantity(snapshot.get());
        }
        if ("ebay".equals(source.getPlatform()) && taskType == TaskTypeEnum.EBAY_POISON_LISTING) {
            var snapshot = taskInputSnapshotStore.loadEbayPoisonListingInput(source.getId());
            return snapshot.isEmpty() || snapshot.get().isEmpty()
                    ? null : ebayPoisonListingService.start(snapshot.get(),
                    cn.ken.shoes.model.ebay.EbayListingRegion.fromCode(params.getString("region")));
        }
        if ("ebay".equals(source.getPlatform()) && taskType == TaskTypeEnum.EBAY_BULK_LISTING) {
            var snapshot = taskInputSnapshotStore.loadEbayBulkListingInput(source.getId());
            return snapshot.isEmpty() || snapshot.get().isEmpty()
                    ? null : ebayBulkListingService.start(snapshot.get(),
                    cn.ken.shoes.model.ebay.EbayListingRegion.fromCode(params.getString("region")));
        }
        if (!"stockx".equals(source.getPlatform())) {
            return null;
        }
        String account = source.getAccountName();
        return switch (taskType) {
            case PRICE_DOWN, LIGHTNING_PRICE_DOWN -> {
                String inventoryType = inventoryType(params);
                boolean hasExcel = params.getBooleanValue("hasExcel");
                Map<String, ShoesContext.PriceDownConfig> input = Map.of();
                if (hasExcel) {
                    var snapshot = taskInputSnapshotStore.loadPriceDown(source.getId());
                    if (snapshot.isEmpty()) {
                        yield null;
                    }
                    input = snapshot.get();
                }
                yield startExcelPriceDown(
                        account,
                        inventoryType,
                        hasExcel,
                        params.getBooleanValue("processOutsideExcel"),
                        params.getString("unprofitableAction"),
                        params.getLongValue("interval"),
                        listingFetchMode(params),
                        input,
                        taskType,
                        extractLightningPolicy(taskType, params));
            }
            case LISTING -> {
                if (isModelNoSearch(params) && params.getString("keywords") == null) {
                    var snapshot = taskInputSnapshotStore.loadSearchModelNoInput(source.getId());
                    yield snapshot.isEmpty() ? null : startModelNoSearchList(account, snapshot.get(),
                            params.getString("searchType"), params.getIntValue("maxListCount"));
                }
                yield startSearchList(
                        account,
                        params.getString("keywords"),
                        params.getString("sorts"),
                        params.getIntValue("pageCount"),
                        params.getString("searchType"),
                        params.getIntValue("maxListCount"),
                        isModelNoSearch(params));
            }
            case MODEL_SEARCH -> {
                ModelSearchOperation operation = ModelSearchOperation.fromCode(params.getString("operation"));
                yield operation != null
                        ? startModelSearchFromSnapshot(account, operation, source.getId())
                        : startSearchList(
                                account,
                                params.getString("keywords"),
                                params.getString("sorts"),
                                params.getIntValue("pageCount"),
                                params.getString("searchType"),
                                params.getIntValue("maxListCount"),
                                true,
                                readModelNoSizeFilters(params));
            }
            case FETCH_LISTINGS -> startFetchListings(account, inventoryType(params));
            case UPDATE_CUSTODIAL_PRICES -> null;
            case EXCEL_DELIST -> {
                String inventoryType = inventoryType(params);
                DelistMode mode = delistMode(params);
                if (mode == DelistMode.ALL) {
                    yield startDelist(account, inventoryType, mode);
                }
                var snapshot = taskInputSnapshotStore.loadDelist(source.getId());
                yield snapshot.isEmpty() || snapshot.get().isEmpty()
                        ? null : startDelist(account, inventoryType, mode, snapshot.get());
            }
            case FETCH_ORDERS -> {
                List<StockXOrderCategory> categories = parseOrderCategories(params, false);
                yield categories.isEmpty() ? null : startFetchOrders(account, categories);
            }
            case FETCH_SHIPMENTS -> {
                List<StockXOrderCategory> categories = parseOrderCategories(params, true);
                yield categories.isEmpty() ? null : startFetchShipments(account, categories);
            }
            case PURCHASE -> {
                StockXPurchaseOperation operation = StockXPurchaseOperation.fromCode(params.getString("operation"));
                if (operation == StockXPurchaseOperation.CREATE_BIDS) {
                    var snapshot = taskInputSnapshotStore.loadCreateBidsInput(source.getId());
                    yield snapshot.isPresent() && !snapshot.get().isEmpty()
                            ? startCreateBids(account, snapshot.get(), bidFeePolicy(params, false)) : null;
                }
                if (operation == StockXPurchaseOperation.UPDATE_BIDS) {
                    var snapshot = taskInputSnapshotStore.loadUpdateBidsInput(source.getId());
                    yield snapshot.isPresent() && !snapshot.get().isEmpty()
                            ? startUpdateBids(account, snapshot.get(),
                            params.getLongValue("interval") > 0 ? params.getLongValue("interval") : 300L,
                            bidFeePolicy(params, true)) : null;
                }
                if (operation == StockXPurchaseOperation.DELETE_BIDS
                        && "style_ids".equalsIgnoreCase(params.getString("deleteMode"))) {
                    var snapshot = taskInputSnapshotStore.loadDeleteBidsInput(source.getId());
                    yield snapshot.isPresent() && !snapshot.get().isEmpty()
                            ? startDeleteBids(account, snapshot.get()) : null;
                }
                yield operation != null ? startPurchase(account, operation) : null;
            }
            case PURCHASE_GUIDANCE -> {
                if ("keyword".equals(params.getString("searchMode"))) {
                    yield startKeywordPurchaseGuidance(account, params.getString("keywords"),
                            params.getString("sorts"), params.getIntValue("pageCount"),
                            params.getString("searchType"));
                }
                var snapshot = taskInputSnapshotStore.loadPurchaseGuidanceInput(source.getId());
                yield snapshot.isPresent() && !snapshot.get().isEmpty()
                        ? startPurchaseGuidance(account, snapshot.get()) : null;
            }
            case EXTEND_SHIPPING -> shippingExtensionService.startManualAccount(account);
            case REPLENISHMENT -> startReplenishmentFromParams(account, params);
            case EBAY_BULK_LISTING -> null;
            case EBAY_POISON_LISTING -> null;
            case EBAY_PRICE_SYNC -> startEbayPriceSync(params.getLongValue("intervalHours"),
                    params.getBigDecimal("priceMultiplier"), params.getBigDecimal("priceAddition"));
            case EBAY_DELIST -> startEbayDelist(styleIds(params));
            case EBAY_ZERO_STOCK -> startEbayZeroStock(styleIds(params));
            case EBAY_FETCH_ORDERS -> startEbayFetchOrders(params.getInteger("days"));
            case EBAY_ADD_TRACKING -> null;
            case EBAY_PROFIT_PRICE, EBAY_PROMO_PROFIT_PRICE -> null;
            case EBAY_FETCH_LISTINGS, EBAY_END_LISTINGS, EBAY_RELIST_LISTINGS, EBAY_REBIND_DECOUPLED, EBAY_SET_PRICE, EBAY_SET_QUANTITY -> null;
        };
    }

    public Long startPurchaseGuidance(String accountId, List<ModelNoSearchExcel> rows) {
        StockXAccount account = StockXConfig.getAccount(accountId);
        if (account == null || rows == null || rows.isEmpty()) return null;
        List<ModelNoSearchExcel> snapshot = rows.stream().filter(row -> row != null
                        && StrUtil.isNotBlank(row.getModelNo()) && StrUtil.isNotBlank(row.getSize()))
                .map(row -> {
                    ModelNoSearchExcel copy = new ModelNoSearchExcel();
                    copy.setModelNo(row.getModelNo().trim());
                    copy.setSize(row.getSize().trim());
                    return copy;
                }).toList();
        if (snapshot.isEmpty()) return null;
        Long taskId = createTask("stockx", TaskTypeEnum.PURCHASE_GUIDANCE.getCode(), account.getName(),
                new JSONObject(true).fluentPut("inputCount", snapshot.size()).toJSONString());
        try {
            taskInputSnapshotStore.savePurchaseGuidanceInput(taskId, snapshot);
        } catch (RuntimeException e) {
            taskMapper.deleteById(taskId);
            throw e;
        }
        TaskSwitch.markSearchListRunning(taskId);
        TaskSwitch.resetSearchListCancel(taskId);
        new Thread(new StockXPurchaseGuidanceTaskRunner(account, taskId, snapshot, stockXClient,
                priceManager, taskMapper, taskItemMapper), "StockX-Purchase-Guidance-" + taskId).start();
        return taskId;
    }

    /**
     * 按关键词搜索获取购买价格参考：沿用搜索上架的 关键词 × 排序 × 页码 遍历方式，
     * 对搜索到的每个尺码计算建议出价，结果附带 variantId 可直接用于创建出价。
     */
    public Long startKeywordPurchaseGuidance(String accountId, String keywords, String sorts,
                                             int pageCount, String searchType) {
        StockXAccount account = StockXConfig.getAccount(accountId);
        if (account == null || keywords == null) return null;
        List<String> keywordList = splitLines(keywords);
        if (keywordList.isEmpty()) return null;
        List<String> sortList = splitSorts(sorts);
        StockXPurchaseGuidanceTaskRunner.KeywordQuery query = new StockXPurchaseGuidanceTaskRunner.KeywordQuery(
                keywordList, sortList, pageCount > 0 ? pageCount : 3, defaultIfBlank(searchType, "shoes"));
        String params = new JSONObject(true)
                .fluentPut("searchMode", "keyword")
                .fluentPut("keywords", String.join("\n", query.keywords()))
                .fluentPut("sorts", String.join(",", query.sorts()))
                .fluentPut("pageCount", query.pageCount())
                .fluentPut("searchType", query.searchType())
                .toJSONString();
        Long taskId = createTask("stockx", TaskTypeEnum.PURCHASE_GUIDANCE.getCode(), account.getName(), params);
        TaskSwitch.markSearchListRunning(taskId);
        TaskSwitch.resetSearchListCancel(taskId);
        try {
            new Thread(new StockXPurchaseGuidanceTaskRunner(account, taskId, query, stockXClient,
                    priceManager, taskMapper, taskItemMapper), "StockX-Purchase-Guidance-" + taskId).start();
        } catch (RuntimeException e) {
            taskMapper.updateTaskFailed(taskId, "任务启动失败: " + e.getMessage());
            TaskSwitch.clearSearchListRunState(taskId);
            throw e;
        }
        return taskId;
    }

    public Long startEbayDelist(java.util.List<String> styleIds) {
        return ebayDelistService.start(styleIds);
    }

    public Long startEbayZeroStock(java.util.List<String> styleIds) {
        return ebayDelistService.startZeroStock(styleIds);
    }

    public Long startEbayFetchOrders(Integer days) {
        return ebayOrderFetchService.start(days);
    }

    public Long startEbayAddTracking(List<EbayTrackingExcel> rows) {
        return ebayTrackingUploadService.start(rows);
    }

    public Long startEbayProfitPrice(long intervalHours, java.math.BigDecimal defaultProfit,
                                     java.math.BigDecimal freight,
                                     List<EbayProfitTargetExcel> overrides) {
        return ebayProfitPriceService.start(intervalHours, defaultProfit, freight, overrides);
    }

    public Long startEbayPromoProfitPrice(long intervalHours, java.math.BigDecimal defaultProfit,
                                          java.math.BigDecimal freight, java.math.BigDecimal discountPercent,
                                          java.math.BigDecimal sellerSharePercent,
                                          List<EbayProfitTargetExcel> overrides) {
        return ebayProfitPriceService.startPromo(intervalHours, defaultProfit, freight, discountPercent,
                sellerSharePercent, overrides);
    }

    /**
     * 按原任务参数和「按货号目标盈利」快照重新拉起盈利改价。原任务有单独设置的货号、但快照缺失/损坏/条数对不上时
     * 拒绝启动：否则这些货号会悄悄退回默认目标盈利，按更低的门槛被降价。
     */
    Long startEbayProfitPriceFromSnapshot(TaskDO source, JSONObject params) {
        if (EbayProfitPriceService.TASK_TYPE.equals(source.getTaskType()) && params.containsKey("agFreights")) {
            return startEbayProfitPriceFromRules(source, params);
        }
        int expected = params.getIntValue("overrideCount");
        List<EbayProfitTargetExcel> targets;
        String problem = null;
        try {
            targets = taskInputSnapshotStore.loadEbayProfitTargets(source.getId()).orElse(null);
        } catch (RuntimeException e) {
            log.error("读取eBay盈利改价目标盈利快照失败, taskId:{}", source.getId(), e);
            targets = null;
            problem = "按货号目标盈利快照读取失败";
        }
        if (expected > 0 && (targets == null || targets.size() != expected)) {
            if (problem == null) {
                problem = targets == null ? "按货号目标盈利快照不存在"
                        : "按货号目标盈利快照条数不符（应为" + expected + "，实际" + targets.size() + "）";
            }
            log.error("eBay盈利改价未恢复：{}, taskId:{}", problem, source.getId());
            try {
                taskMapper.updateTaskFailReason(source.getId(), problem + "，为避免按默认目标盈利改价已停止恢复，请重新上传Excel创建任务");
            } catch (Exception e) {
                log.warn("eBay盈利改价恢复失败原因写入失败, taskId:{}", source.getId(), e);
            }
            return null;
        }
        // 兼容本参数上线前创建的历史任务：没有 freight 时沿用当时的全局运费配置。
        java.math.BigDecimal freight = params.getBigDecimal("freight");
        if (freight == null) {
            freight = java.math.BigDecimal.valueOf(cn.ken.shoes.config.PriceSwitch.FREIGHT == null
                    ? 0 : cn.ken.shoes.config.PriceSwitch.FREIGHT);
        }
        List<EbayProfitTargetExcel> overrides = targets == null ? List.of() : targets;
        if (EbayProfitPriceService.PROMO_TASK_TYPE.equals(source.getTaskType())) {
            return startEbayPromoProfitPrice(params.getLongValue("intervalHours"),
                    params.getBigDecimal("defaultProfit"), freight, params.getBigDecimal("discountPercent"),
                    params.getBigDecimal("sellerSharePercent"), overrides);
        }
        return startEbayProfitPrice(params.getLongValue("intervalHours"), params.getBigDecimal("defaultProfit"),
                freight, overrides);
    }

    /** 新版盈利改价（分段运费/两档盈利/表格含「不动」）：表格快照缺失或条数不符时同样拒绝恢复。 */
    private Long startEbayProfitPriceFromRules(TaskDO source, JSONObject params) {
        int expected = params.getIntValue("ruleCount");
        List<cn.ken.shoes.model.excel.EbayProfitRuleExcel> rows;
        String problem = null;
        try {
            rows = taskInputSnapshotStore.loadEbayProfitRules(source.getId()).orElse(null);
        } catch (RuntimeException e) {
            log.error("读取eBay盈利改价表格快照失败, taskId:{}", source.getId(), e);
            rows = null;
            problem = "盈利改价表格快照读取失败";
        }
        if (expected > 0 && (rows == null || rows.size() != expected)) {
            if (problem == null) {
                problem = rows == null ? "盈利改价表格快照不存在"
                        : "盈利改价表格快照条数不符（应为" + expected + "，实际" + rows.size() + "）";
            }
            log.error("eBay盈利改价未恢复：{}, taskId:{}", problem, source.getId());
            try {
                taskMapper.updateTaskFailReason(source.getId(), problem + "，为避免按默认目标盈利改价已停止恢复，请重新上传Excel创建任务");
            } catch (Exception e) {
                log.warn("eBay盈利改价恢复失败原因写入失败, taskId:{}", source.getId(), e);
            }
            return null;
        }
        EbayProfitPriceService.Rules rules;
        try {
            rules = EbayProfitPriceService.Rules.fromParams(params, rows == null ? List.of() : rows);
        } catch (RuntimeException e) {
            // 含参数缺失导致的空指针：同样要写原因，否则列表里只显示「已搁置」。
            try {
                taskMapper.updateTaskFailReason(source.getId(), "盈利改价参数校验失败，已停止恢复，请重新创建任务：" + e.getMessage());
            } catch (Exception ex) {
                log.warn("eBay盈利改价恢复失败原因写入失败, taskId:{}", source.getId(), ex);
            }
            throw e;
        }
        return ebayProfitPriceService.start(params.getLongValue("intervalHours"), rules);
    }

    public void cancelEbayProfitPrice(Long taskId) {
        ebayProfitPriceService.cancel(taskId);
    }

    public void cancelEbayAddTracking(Long taskId) {
        ebayTrackingUploadService.cancel(taskId);
    }

    public void cancelEbayFetchOrders(Long taskId) {
        ebayOrderFetchService.cancel(taskId);
    }

    public void cancelEbayDelist(Long taskId) {
        ebayDelistService.cancel(taskId);
    }

    public void cancelEbayBulkListing(Long taskId) {
        ebayBulkListingService.cancel(taskId);
    }

    public void cancelEbayListingManage(Long taskId) {
        ebayListingManageService.cancel(taskId);
    }

    public void cancelEbayPoisonListing(Long taskId) {
        ebayPoisonListingService.cancel(taskId);
    }

    /**
     * 下架任务的货号参数：缺失或为空表示下架全部在架商品。
     */
    private java.util.List<String> styleIds(JSONObject params) {
        var array = params == null ? null : params.getJSONArray("styleIds");
        if (array == null) {
            return java.util.List.of();
        }
        java.util.List<String> styleIds = new java.util.ArrayList<>();
        for (int i = 0; i < array.size(); i++) {
            String value = array.getString(i);
            if (value != null && !value.isBlank()) {
                styleIds.add(value);
            }
        }
        return java.util.List.copyOf(styleIds);
    }

    public Long startEbayPriceSync(long intervalHours, java.math.BigDecimal priceMultiplier) {
        return ebayPriceSyncService.start(intervalHours, priceMultiplier);
    }

    /** priceAddition 为 null 时（历史任务参数）沿用服务端默认加价。 */
    public Long startEbayPriceSync(long intervalHours, java.math.BigDecimal priceMultiplier,
                                   java.math.BigDecimal priceAddition) {
        return ebayPriceSyncService.start(intervalHours, priceMultiplier, priceAddition);
    }

    public void cancelEbayPriceSync(Long taskId) {
        ebayPriceSyncService.cancel(taskId);
    }

    private Long startReplenishmentFromParams(String account, JSONObject params) {
        DateTimeFormatter formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
        Instant startTime = LocalDateTime.parse(params.getString("soldStartTime"), formatter)
                .atZone(ZoneId.of("Asia/Shanghai")).toInstant();
        Instant endTime = LocalDateTime.parse(params.getString("soldEndTime"), formatter)
                .atZone(ZoneId.of("Asia/Shanghai")).toInstant();
        return replenishmentService.startManualAccount(account, startTime, endTime);
    }

    private String inventoryType(JSONObject params) {
        return defaultIfBlank(params.getString("inventoryType"), "STANDARD");
    }

    private ListingFetchMode listingFetchMode(JSONObject params) {
        return ListingFetchMode.fromCode(params.getString("listingFetchMode"));
    }

    private DelistMode delistMode(JSONObject params) {
        DelistMode mode = DelistMode.fromCode(params.getString("delistMode"));
        return mode != null ? mode : DelistMode.EXCEL;
    }

    private String defaultIfBlank(String value, String defaultValue) {
        return value == null || value.isBlank() ? defaultValue : value;
    }

    private List<StockXOrderCategory> parseOrderCategories(JSONObject params, boolean shipments) {
        List<StockXOrderCategory> categories = new ArrayList<>();
        String key = shipments ? "shipmentTypes" : "orderTypes";
        if (!(params.get(key) instanceof List<?> types)) {
            return categories;
        }
        for (Object type : types) {
            StockXOrderCategory category = type instanceof String code
                    ? StockXOrderCategory.fromCode(code).orElse(null) : null;
            if (category == null || category.isShipment() != shipments) {
                return List.of();
            }
            if (!categories.contains(category)) {
                categories.add(category);
            }
        }
        return categories;
    }

    /**
     * 创建任务记录
     */
    private Long createTask(String platform, String taskType) {
        return createTask(platform, taskType, null);
    }

    private Long createTask(String platform, String taskType, String accountName) {
        return createTask(platform, taskType, accountName, null);
    }

    private Long createTask(String platform, String taskType, String accountName, String params) {
        TaskDO taskDO = new TaskDO();
        taskDO.setPlatform(platform);
        taskDO.setTaskType(taskType);
        taskDO.setAccountName(accountName);
        taskDO.setParams(params);
        taskDO.setStatus(TaskDO.TaskStatusEnum.RUNNING.getCode());
        taskDO.setStartTime(new Date());
        taskDO.setRound(0);
        taskMapper.insert(taskDO);

        return taskDO.getId();
    }


    public Long startUpdateCustodialPrices(String accountId, List<StockXCustodialPriceInputExcel> rows) {
        StockXAccount account = StockXConfig.getAccount(accountId);
        if (account == null || !account.isEnabled() || rows == null || rows.isEmpty()
                || !TaskSwitch.tryStartCustodialPriceUpdate(account.getName())) return null;
        Long taskId = null;
        try {
            String params = new JSONObject().fluentPut("inventoryType", "CUSTODIAL")
                    .fluentPut("inputCount", rows.size()).toJSONString();
            taskId = createTask("stockx", TaskTypeEnum.UPDATE_CUSTODIAL_PRICES.getCode(), account.getName(), params);
            new Thread(new StockXCustodialPriceTaskRunner(account, taskId, List.copyOf(rows),
                    stockXClient, priceUpdateCoordinator, taskMapper, taskItemMapper),
                    "StockX-CustodialPrice-" + account.getName()).start();
            return taskId;
        } catch (RuntimeException e) {
            TaskSwitch.clearCustodialPriceUpdate(account.getName());
            if (taskId != null) taskMapper.updateTaskFailed(taskId, "寄存改价任务启动失败");
            throw e;
        }
    }

    // ==================== StockX Excel 多账号压价 ====================

    public Long startExcelPriceDown(String accountId, String inventoryType, boolean hasExcel,
                                    boolean processOutsideExcel, String unprofitableAction,
                                    long intervalSeconds) {
        return startExcelPriceDown(accountId, inventoryType, hasExcel, processOutsideExcel,
                unprofitableAction, intervalSeconds, ListingFetchMode.ALL);
    }

    public Long startExcelPriceDown(String accountId, String inventoryType, boolean hasExcel,
                                    boolean processOutsideExcel, String unprofitableAction,
                                    long intervalSeconds, ListingFetchMode fetchMode) {
        return startExcelPriceDown(accountId, inventoryType, hasExcel, processOutsideExcel,
                unprofitableAction, intervalSeconds, fetchMode, null, TaskTypeEnum.PRICE_DOWN, null);
    }

    public Long startLightningPriceDown(String accountId, String inventoryType, boolean hasExcel,
                                        boolean processOutsideExcel, String unprofitableAction,
                                        long intervalSeconds, ListingFetchMode fetchMode,
                                        Integer lightningDiffThreshold, String noLightningAction) {
        LightningPricePolicy policy = LightningPricePolicy.of(lightningDiffThreshold, noLightningAction);
        return startExcelPriceDown(accountId, inventoryType, hasExcel, processOutsideExcel,
                unprofitableAction, intervalSeconds, fetchMode, null,
                TaskTypeEnum.LIGHTNING_PRICE_DOWN, policy);
    }

    private Long startExcelPriceDown(String accountId, String inventoryType, boolean hasExcel,
                                     boolean processOutsideExcel, String unprofitableAction,
                                     long intervalSeconds,
                                     ListingFetchMode fetchMode,
                                     Map<String, ShoesContext.PriceDownConfig> inputOverride,
                                     TaskTypeEnum taskType,
                                     LightningPricePolicy lightningPolicy) {
        inventoryType = defaultIfBlank(inventoryType, "STANDARD");
        fetchMode = fetchMode != null ? fetchMode : ListingFetchMode.ALL;
        TaskTypeEnum effectiveTaskType = taskType != null ? taskType : TaskTypeEnum.PRICE_DOWN;
        StockXAccount account = StockXConfig.getAccount(accountId);
        if (account == null) {
            log.error("账号不存在: {}", accountId);
            return null;
        }
        if (fetchMode == ListingFetchMode.EXCEL_SEARCH && !hasExcel) {
            log.error("[{}]{}压价任务拒绝启动：按Excel货号搜索模式未上传Excel", accountId, inventoryType);
            return null;
        }
        JSONObject paramsJson = new JSONObject()
                .fluentPut("inventoryType", inventoryType)
                .fluentPut("hasExcel", hasExcel)
                .fluentPut("processOutsideExcel", processOutsideExcel)
                .fluentPut("listingFetchMode", fetchMode.getCode())
                .fluentPut("unprofitableAction", unprofitableAction)
                .fluentPut("interval", intervalSeconds);
        if (lightningPolicy != null) {
            paramsJson.fluentPut("lightningDiffThreshold", lightningPolicy.diffThreshold())
                    .fluentPut("noLightningAction", lightningPolicy.noLightningAction().getCode());
        }
        String params = paramsJson.toJSONString();
        // 保险：标记含 Excel 但压价数据为空（多见于重启后持久化也丢失）→ 拒绝盲跑，避免击穿最低价贱卖
        Map<String, ShoesContext.PriceDownConfig> effectiveInput = hasExcel
                ? new LinkedHashMap<>(inputOverride != null
                        ? inputOverride
                        : ShoesContext.getPriceDownMap(accountId, inventoryType))
                : Map.of();
        if (hasExcel && effectiveInput.isEmpty()) {
            log.error("[{}]{}压价任务拒绝启动：标记含Excel但压价数据为空", accountId, inventoryType);
            return null;
        }
        if (!TaskSwitch.tryStartExcel(accountId, inventoryType, fetchMode, lightningPolicy)) {
            log.info("压价任务通道已在运行: {}:{}:{}", accountId, inventoryType, fetchMode.getCode());
            return null;
        }
        Long taskId = null;
        try {
            taskId = createTask("stockx", effectiveTaskType.getCode(), account.getName(), params);
            taskInputSnapshotStore.savePriceDown(taskId, effectiveInput);
            // 逐任务轮询间隔：>0 时按本次填写的值 seed 运行时缓存（不写账号配置）；<=0 时回退账号配置/默认值
            if (intervalSeconds > 0) {
                TaskSwitch.setExcelIntervalRuntime(accountId, inventoryType, fetchMode, intervalSeconds * 1000);
            }
            TaskSwitch.setExcelTaskId(accountId, inventoryType, fetchMode, taskId);
            TaskSwitch.resetExcelCancel(accountId, inventoryType, fetchMode);
            TaskSwitch.resetExcelRound(accountId, inventoryType, fetchMode);
            TaskSwitch.setProcessOutsideExcel(accountId, inventoryType, fetchMode, processOutsideExcel);
            TaskSwitch.setUnprofitableAction(accountId, inventoryType, fetchMode,
                    unprofitableAction != null ? unprofitableAction : "markup");
            TaskSwitch.setPriceDownInput(accountId, inventoryType, fetchMode, effectiveInput);

            StockXExcelPriceDownTaskRunner runner = new StockXExcelPriceDownTaskRunner(
                    account, inventoryType, fetchMode, stockXService, taskMapper);
            String threadPrefix = lightningPolicy != null ? "StockX-LightningPriceDown-" : "StockX-PriceDown-";
            new Thread(runner, threadPrefix + account.getName() + "-" + inventoryType
                    + "-" + fetchMode.getCode()).start();
            log.info("{}任务已启动: [{}] {}", effectiveTaskType.getDesc(), account.getName(), inventoryType);
            return taskId;
        } catch (RuntimeException e) {
            if (taskId != null) {
                taskMapper.updateTaskFailed(taskId, "任务输入保存或启动失败: " + e.getMessage());
            }
            TaskSwitch.clearExcelState(accountId, inventoryType, fetchMode);
            throw e;
        }
    }

    private static LightningPricePolicy extractLightningPolicy(TaskTypeEnum taskType, JSONObject params) {
        if (taskType != TaskTypeEnum.LIGHTNING_PRICE_DOWN) {
            return null;
        }
        Integer threshold = params != null ? params.getInteger("lightningDiffThreshold") : null;
        String action = params != null ? params.getString("noLightningAction") : null;
        return LightningPricePolicy.of(threshold, action);
    }

    private Long resumeExcelPriceDown(TaskDO task, TaskTypeEnum taskType, JSONObject params) {
        String accountId = task.getAccountName();
        String inventoryType = inventoryType(params);
        StockXAccount account = StockXConfig.getAccount(accountId);
        boolean hasExcel = params.getBooleanValue("hasExcel");
        ListingFetchMode fetchMode = listingFetchMode(params);
        LightningPricePolicy lightningPolicy = extractLightningPolicy(taskType, params);
        if (account == null) {
            return null;
        }
        if (fetchMode == ListingFetchMode.EXCEL_SEARCH && !hasExcel) {
            return null;
        }
        if (!TaskSwitch.tryStartExcel(accountId, inventoryType, fetchMode, lightningPolicy)) {
            return null;
        }
        boolean resumed = false;
        boolean started = false;
        try {
            Map<String, ShoesContext.PriceDownConfig> input = Map.of();
            if (hasExcel) {
                var snapshot = taskInputSnapshotStore.loadPriceDown(task.getId());
                if (snapshot.isEmpty() || snapshot.get().isEmpty()) {
                    return null;
                }
                input = snapshot.get();
            }
            long intervalSeconds = params.getLongValue("interval");
            if (intervalSeconds > 0) {
                TaskSwitch.setExcelIntervalRuntime(accountId, inventoryType, fetchMode, intervalSeconds * 1000);
            }
            if (taskMapper.resumeTask(task.getId()) == 0) {
                return null;
            }
            resumed = true;
            TaskSwitch.setExcelTaskId(accountId, inventoryType, fetchMode, task.getId());
            TaskSwitch.setExcelRound(accountId, inventoryType, fetchMode,
                    task.getRound() != null ? task.getRound() : 0);
            TaskSwitch.resetExcelCancel(accountId, inventoryType, fetchMode);
            TaskSwitch.setProcessOutsideExcel(accountId, inventoryType, fetchMode,
                    params.getBooleanValue("processOutsideExcel"));
            TaskSwitch.setUnprofitableAction(accountId, inventoryType, fetchMode,
                    params.getString("unprofitableAction") != null ? params.getString("unprofitableAction") : "markup");
            TaskSwitch.setPriceDownInput(accountId, inventoryType, fetchMode, input);
            String threadPrefix = lightningPolicy != null ? "StockX-LightningPriceDown-" : "StockX-PriceDown-";
            new Thread(new StockXExcelPriceDownTaskRunner(account, inventoryType, fetchMode, stockXService, taskMapper),
                    threadPrefix + account.getName() + "-" + inventoryType
                            + "-" + fetchMode.getCode()).start();
            started = true;
            return task.getId();
        } catch (RuntimeException e) {
            if (resumed) {
                taskMapper.updateTaskPaused(task.getId(), "任务恢复启动失败: " + e.getMessage());
            }
            throw e;
        } finally {
            if (!started) {
                TaskSwitch.clearExcelState(accountId, inventoryType, fetchMode);
            }
        }
    }

    // ==================== StockX 搜索上架 ====================

    public Long startModelSearchPriceFetch(String accountId, List<ModelNoSearchExcel> rows) {
        return startModelSearch(accountId, ModelSearchOperation.FETCH_PRICE, rows, List.of(), List.of());
    }

    public Long startModelSearchListing(String accountId, List<ModelSearchListingExcel> rows) {
        return startModelSearch(accountId, ModelSearchOperation.CREATE_LISTING, List.of(), rows, List.of());
    }

    public Long startModelSearchListingByModel(String accountId, List<ModelSearchListingByModelExcel> rows) {
        return startModelSearch(accountId, ModelSearchOperation.CREATE_LISTING_BY_MODEL,
                List.of(), List.of(), rows);
    }

    private Long startModelSearch(String accountId, ModelSearchOperation operation,
                                  List<ModelNoSearchExcel> priceRows,
                                  List<ModelSearchListingExcel> listingRows,
                                  List<ModelSearchListingByModelExcel> listingByModelRows) {
        StockXAccount account = StockXConfig.getAccount(accountId);
        if (account == null) {
            log.error("账号不存在: {}", accountId);
            return null;
        }
        int inputCount = switch (operation) {
            case FETCH_PRICE -> priceRows.size();
            case CREATE_LISTING -> listingRows.size();
            case CREATE_LISTING_BY_MODEL -> listingByModelRows.size();
        };
        JSONObject params = new JSONObject(true)
                .fluentPut("operation", operation.getCode())
                .fluentPut("inputCount", inputCount);
        Long taskId = null;
        try {
            taskId = createTask("stockx", TaskTypeEnum.MODEL_SEARCH.getCode(), account.getName(), params.toJSONString());
            if (operation == ModelSearchOperation.FETCH_PRICE) {
                taskInputSnapshotStore.saveModelSearchPriceInput(taskId, priceRows);
            } else if (operation == ModelSearchOperation.CREATE_LISTING) {
                taskInputSnapshotStore.saveModelSearchListingInput(taskId, listingRows);
            } else {
                taskInputSnapshotStore.saveModelSearchListingByModelInput(taskId, listingByModelRows);
            }
            startModelSearchRunner(account, taskId, operation, priceRows, listingRows, listingByModelRows);
            return taskId;
        } catch (RuntimeException e) {
            if (taskId != null) {
                taskMapper.updateTaskFailed(taskId, "任务启动失败: " + e.getMessage());
                TaskSwitch.clearSearchListRunState(taskId);
            }
            throw e;
        }
    }

    private void startModelSearchRunner(StockXAccount account, Long taskId, ModelSearchOperation operation,
                                        List<ModelNoSearchExcel> priceRows,
                                        List<ModelSearchListingExcel> listingRows,
                                        List<ModelSearchListingByModelExcel> listingByModelRows) {
        TaskSwitch.markSearchListRunning(taskId);
        TaskSwitch.resetSearchListCancel(taskId);
        TaskSwitch.resetSearchVerification(taskId);
        StockXModelSearchTaskRunner runner = new StockXModelSearchTaskRunner(
                account, taskId, operation, priceRows, listingRows, listingByModelRows,
                stockXService, taskMapper);
        new Thread(runner, "StockX-ModelSearch-" + operation.getCode() + "-" + account.getName()).start();
    }

    private Long startModelSearchFromSnapshot(String accountId, ModelSearchOperation operation, Long sourceTaskId) {
        if (operation == ModelSearchOperation.FETCH_PRICE) {
            var input = taskInputSnapshotStore.loadModelSearchPriceInput(sourceTaskId);
            return input.isPresent() && !input.get().isEmpty()
                    ? startModelSearchPriceFetch(accountId, input.get()) : null;
        }
        if (operation == ModelSearchOperation.CREATE_LISTING) {
            var input = taskInputSnapshotStore.loadModelSearchListingInput(sourceTaskId);
            return input.isPresent() && !input.get().isEmpty()
                    ? startModelSearchListing(accountId, input.get()) : null;
        }
        var input = taskInputSnapshotStore.loadModelSearchListingByModelInput(sourceTaskId);
        return input.isPresent() && !input.get().isEmpty()
                ? startModelSearchListingByModel(accountId, input.get()) : null;
    }

    private Long resumeModelSearch(TaskDO task, JSONObject params) {
        ModelSearchOperation operation = ModelSearchOperation.fromCode(params.getString("operation"));
        StockXAccount account = StockXConfig.getAccount(task.getAccountName());
        if (operation == null || account == null || TaskSwitch.isSearchListRunning(task.getId())) {
            return null;
        }
        List<ModelNoSearchExcel> priceRows = List.of();
        List<ModelSearchListingExcel> listingRows = List.of();
        List<ModelSearchListingByModelExcel> listingByModelRows = List.of();
        if (operation == ModelSearchOperation.FETCH_PRICE) {
            var input = taskInputSnapshotStore.loadModelSearchPriceInput(task.getId());
            if (input.isEmpty() || input.get().isEmpty()) {
                return null;
            }
            priceRows = input.get();
        } else if (operation == ModelSearchOperation.CREATE_LISTING) {
            var input = taskInputSnapshotStore.loadModelSearchListingInput(task.getId());
            if (input.isEmpty() || input.get().isEmpty()) {
                return null;
            }
            listingRows = input.get();
        } else {
            var input = taskInputSnapshotStore.loadModelSearchListingByModelInput(task.getId());
            if (input.isEmpty() || input.get().isEmpty()) {
                return null;
            }
            listingByModelRows = input.get();
        }
        if (taskMapper.resumeTask(task.getId()) == 0) {
            return null;
        }
        try {
            startModelSearchRunner(account, task.getId(), operation,
                    priceRows, listingRows, listingByModelRows);
            return task.getId();
        } catch (RuntimeException e) {
            taskMapper.updateTaskPaused(task.getId(), "任务恢复启动失败: " + e.getMessage());
            TaskSwitch.clearSearchListRunState(task.getId());
            throw e;
        }
    }

    public Long startSearchList(String accountId, String keywords, String sorts,
                                int pageCount, String searchType, int maxListCount,
                                boolean modelNoSearch) {
        return startSearchList(accountId, keywords, sorts, pageCount, searchType,
                maxListCount, modelNoSearch, Map.of());
    }

    public Long startSearchList(String accountId, String keywords, String sorts,
                                int pageCount, String searchType, int maxListCount,
                                boolean modelNoSearch, Map<String, Set<String>> modelNoSizeFilters) {
        sorts = defaultIfBlank(sorts, "featured");
        pageCount = pageCount > 0 ? pageCount : 3;
        searchType = defaultIfBlank(searchType, "shoes");
        maxListCount = Math.max(maxListCount, 0);
        modelNoSizeFilters = modelNoSizeFilters != null ? modelNoSizeFilters : Map.of();
        if (modelNoSearch) {
            sorts = "featured";
            pageCount = 1;
        }
        if (keywords == null || keywords.isBlank()) {
            return null;
        }
        StockXAccount account = StockXConfig.getAccount(accountId);
        if (account == null) {
            log.error("账号不存在: {}", accountId);
            return null;
        }
        String taskTypeCode = TaskTypeEnum.LISTING.getCode();
        JSONObject paramsJson = new JSONObject()
                .fluentPut("keywords", keywords)
                .fluentPut("sorts", sorts)
                .fluentPut("pageCount", pageCount)
                .fluentPut("searchType", searchType)
                .fluentPut("maxListCount", maxListCount)
                .fluentPut("searchMode", modelNoSearch ? "model_no" : "keyword")
                .fluentPut("modelNoSearch", modelNoSearch);
        if (modelNoSearch && !modelNoSizeFilters.isEmpty()) {
            paramsJson.put("modelNoSizeFilters", modelNoSizeFilters);
        }
        String params = paramsJson.toJSONString();
        Long taskId = null;
        try {
            taskId = createTask("stockx", taskTypeCode, account.getName(), params);
            startSearchListRunner(account, taskId, keywords, sorts, pageCount, searchType,
                    maxListCount, modelNoSearch, modelNoSizeFilters);
            return taskId;
        } catch (RuntimeException e) {
            if (taskId != null) {
                taskMapper.updateTaskFailed(taskId, "任务启动失败: " + e.getMessage());
                TaskSwitch.clearSearchListRunState(taskId);
            }
            throw e;
        }
    }

    /**
     * 按 Excel 货号清单启动搜索上架。货号清单可能达到数万行，只把行数写进任务参数，
     * 完整清单落快照文件，避免撑爆 task.params 字段并保证暂停恢复、重跑可复用原始输入。
     */
    public Long startModelNoSearchList(String accountId, List<ModelNoSearchExcel> rows,
                                       String searchType, int maxListCount) {
        List<ModelNoSearchExcel> input = rows != null ? List.copyOf(rows) : List.of();
        String keywords = joinModelNos(input);
        if (keywords.isBlank()) {
            return null;
        }
        StockXAccount account = StockXConfig.getAccount(accountId);
        if (account == null) {
            log.error("账号不存在: {}", accountId);
            return null;
        }
        searchType = defaultIfBlank(searchType, "shoes");
        maxListCount = Math.max(maxListCount, 0);
        String params = new JSONObject()
                .fluentPut("sorts", "featured")
                .fluentPut("pageCount", 1)
                .fluentPut("searchType", searchType)
                .fluentPut("maxListCount", maxListCount)
                .fluentPut("searchMode", "model_no")
                .fluentPut("modelNoSearch", true)
                .fluentPut("modelNoCount", keywords.split("\\n").length)
                .toJSONString();
        Long taskId = null;
        try {
            taskId = createTask("stockx", TaskTypeEnum.LISTING.getCode(), account.getName(), params);
            taskInputSnapshotStore.saveSearchModelNoInput(taskId, input);
            startSearchListRunner(account, taskId, keywords, "featured", 1, searchType,
                    maxListCount, true, ModelNoSearchSizeFilter.build(input));
            return taskId;
        } catch (RuntimeException e) {
            if (taskId != null) {
                taskMapper.updateTaskFailed(taskId, "任务启动失败: " + e.getMessage());
                TaskSwitch.clearSearchListRunState(taskId);
            }
            throw e;
        }
    }

    private void startSearchListRunner(StockXAccount account, Long taskId, String keywords, String sorts,
                                       int pageCount, String searchType, int maxListCount,
                                       boolean modelNoSearch, Map<String, Set<String>> modelNoSizeFilters) {
        TaskSwitch.markSearchListRunning(taskId);
        TaskSwitch.resetSearchListCancel(taskId);
        TaskSwitch.resetSearchVerification(taskId);
        StockXSearchListTaskRunner runner = new StockXSearchListTaskRunner(
                account, taskId, keywords, sorts, pageCount, searchType, maxListCount, modelNoSearch,
                modelNoSizeFilters, stockXService, taskMapper);
        new Thread(runner, "StockX-SearchList-" + account.getName() + "-" + taskId).start();
        log.info("搜索上架任务已启动: [{}]", account.getName());
    }

    private String joinModelNos(List<ModelNoSearchExcel> rows) {
        return rows.stream()
                .filter(row -> row != null && row.getModelNo() != null && !row.getModelNo().isBlank())
                .map(row -> row.getModelNo().trim())
                .distinct()
                .collect(Collectors.joining("\n"));
    }

    private Long resumeSearchList(TaskDO task, JSONObject params, boolean modelNoSearch) {
        String accountId = task.getAccountName();
        StockXAccount account = StockXConfig.getAccount(accountId);
        if (account == null) {
            return null;
        }
        String keywords = params.getString("keywords");
        Map<String, Set<String>> sizeFilters = readModelNoSizeFilters(params);
        if (keywords == null && modelNoSearch) {
            var snapshot = taskInputSnapshotStore.loadSearchModelNoInput(task.getId());
            if (snapshot.isEmpty()) {
                return null;
            }
            keywords = joinModelNos(snapshot.get());
            sizeFilters = ModelNoSearchSizeFilter.build(snapshot.get());
        }
        if (keywords == null || keywords.isBlank()) {
            return null;
        }
        if (TaskSwitch.isSearchListRunning(task.getId())) {
            return null;
        }
        if (taskMapper.resumeTask(task.getId()) == 0) {
            return null;
        }
        try {
            startSearchListRunner(account, task.getId(), keywords,
                    defaultIfBlank(params.getString("sorts"), "featured"),
                    params.getIntValue("pageCount") > 0 ? params.getIntValue("pageCount") : 3,
                    defaultIfBlank(params.getString("searchType"), "shoes"),
                    Math.max(params.getIntValue("maxListCount"), 0), modelNoSearch,
                    sizeFilters);
            return task.getId();
        } catch (RuntimeException e) {
            taskMapper.updateTaskPaused(task.getId(), "任务恢复启动失败: " + e.getMessage());
            TaskSwitch.clearSearchListRunState(task.getId());
            throw e;
        }
    }

    private Map<String, Set<String>> readModelNoSizeFilters(JSONObject params) {
        JSONObject filtersJson = params.getJSONObject("modelNoSizeFilters");
        if (filtersJson == null || filtersJson.isEmpty()) {
            return Map.of();
        }
        Map<String, Set<String>> filters = new LinkedHashMap<>();
        for (String modelNo : filtersJson.keySet()) {
            JSONArray sizesJson = filtersJson.getJSONArray(modelNo);
            if (sizesJson == null || sizesJson.isEmpty()) {
                continue;
            }
            filters.put(modelNo, new LinkedHashSet<>(sizesJson.toJavaList(String.class)));
        }
        return filters;
    }

    private boolean isModelNoSearch(JSONObject params) {
        return params != null && (params.getBooleanValue("modelNoSearch")
                || "model_no".equals(params.getString("searchMode")));
    }

    // ==================== StockX 获取上架商品 ====================

    public Long startFetchListings(String accountId, String inventoryType) {
        inventoryType = defaultIfBlank(inventoryType, "STANDARD");
        String key = accountId + ":" + inventoryType;
        StockXAccount account = StockXConfig.getAccount(accountId);
        if (account == null) {
            log.error("账号不存在: {}", accountId);
            return null;
        }
        if (!TaskSwitch.tryStartFetchListings(key)) {
            log.info("获取上架商品任务已在运行: {}", key);
            return null;
        }
        String params = new JSONObject().fluentPut("inventoryType", inventoryType).toJSONString();
        Long taskId = null;
        try {
            taskId = createTask("stockx", TaskTypeEnum.FETCH_LISTINGS.getCode(), account.getName(), params);
            TaskSwitch.setFetchListingsTaskId(key, taskId);
            TaskSwitch.resetFetchListingsCancel(key);

            StockXFetchListingsTaskRunner runner = new StockXFetchListingsTaskRunner(
                    account, taskId, inventoryType, stockXClient, taskMapper, taskItemMapper);
            new Thread(runner, "StockX-FetchListings-" + account.getName() + "-" + inventoryType).start();
            log.info("获取上架商品任务已启动: [{}] {}", account.getName(), inventoryType);
            return taskId;
        } catch (RuntimeException e) {
            if (taskId != null) {
                taskMapper.updateTaskFailed(taskId, "任务启动失败: " + e.getMessage());
            }
            TaskSwitch.clearFetchListingsState(key);
            throw e;
        }
    }

    // ==================== StockX 下架 ====================

    public Long startExcelDelist(String accountId, String inventoryType) {
        return startDelist(accountId, inventoryType, DelistMode.EXCEL,
                List.copyOf(ShoesContext.getDelistList(accountId, defaultIfBlank(inventoryType, "STANDARD"))));
    }

    public Long startDelist(String accountId, String inventoryType, DelistMode mode) {
        List<StockXDelistInputExcel> input = mode == DelistMode.EXCEL
                ? List.copyOf(ShoesContext.getDelistList(accountId, defaultIfBlank(inventoryType, "STANDARD")))
                : List.of();
        return startDelist(accountId, inventoryType, mode, input);
    }

    private Long startDelist(String accountId, String inventoryType, DelistMode mode,
                             List<StockXDelistInputExcel> input) {
        inventoryType = defaultIfBlank(inventoryType, "STANDARD");
        mode = mode != null ? mode : DelistMode.EXCEL;
        String key = accountId + ":" + inventoryType;
        if (mode == DelistMode.EXCEL && (input == null || input.isEmpty())) {
            return null;
        }
        StockXAccount account = StockXConfig.getAccount(accountId);
        if (account == null) {
            log.error("账号不存在: {}", accountId);
            return null;
        }
        if (!TaskSwitch.tryStartExcelDelist(key)) {
            log.info("下架任务已在运行: {}", key);
            return null;
        }
        String params = new JSONObject()
                .fluentPut("inventoryType", inventoryType)
                .fluentPut("delistMode", mode.getCode())
                .toJSONString();
        Long taskId = null;
        try {
            taskId = createTask("stockx", TaskTypeEnum.EXCEL_DELIST.getCode(), account.getName(), params);
            List<StockXDelistInputExcel> snapshot = input != null ? List.copyOf(input) : List.of();
            if (mode == DelistMode.EXCEL) {
                taskInputSnapshotStore.saveDelist(taskId, snapshot);
            }
            TaskSwitch.setExcelDelistTaskId(key, taskId);
            TaskSwitch.resetExcelDelistCancel(key);

            StockXExcelDelistTaskRunner runner = new StockXExcelDelistTaskRunner(
                    account, taskId, inventoryType, mode, stockXClient, taskMapper, taskItemMapper,
                    taskInputSnapshotStore, 0, snapshot);
            new Thread(runner, "StockX-Delist-" + mode.getCode() + "-" + account.getName()
                    + "-" + inventoryType).start();
            log.info("下架任务已启动: [{}] {} mode:{}", account.getName(), inventoryType, mode.getCode());
            return taskId;
        } catch (RuntimeException e) {
            if (taskId != null) {
                taskMapper.updateTaskFailed(taskId, "任务输入保存或启动失败: " + e.getMessage());
            }
            TaskSwitch.clearExcelDelistState(key);
            throw e;
        }
    }

    /**
     * 购买价格参考因限流暂停后继续：关键词模式跳过已写入明细的 variantId；
     * 货号Excel模式按原始输入重新执行（先清空旧明细，避免重复行）。
     */
    private Long resumePurchaseGuidance(TaskDO task, JSONObject params) {
        StockXAccount account = StockXConfig.getAccount(task.getAccountName());
        if (account == null || TaskSwitch.isSearchListRunning(task.getId())) {
            return null;
        }
        boolean keywordMode = "keyword".equals(params.getString("searchMode"));
        StockXPurchaseGuidanceTaskRunner runner;
        if (keywordMode) {
            StockXPurchaseGuidanceTaskRunner.KeywordQuery query = new StockXPurchaseGuidanceTaskRunner.KeywordQuery(
                    splitLines(params.getString("keywords")), splitSorts(params.getString("sorts")),
                    params.getIntValue("pageCount") > 0 ? params.getIntValue("pageCount") : 3,
                    defaultIfBlank(params.getString("searchType"), "shoes"));
            if (query.keywords().isEmpty()) {
                return null;
            }
            runner = new StockXPurchaseGuidanceTaskRunner(account, task.getId(), query, stockXClient,
                    priceManager, taskMapper, taskItemMapper);
        } else {
            var snapshot = taskInputSnapshotStore.loadPurchaseGuidanceInput(task.getId());
            if (snapshot.isEmpty() || snapshot.get().isEmpty()) {
                return null;
            }
            runner = new StockXPurchaseGuidanceTaskRunner(account, task.getId(), snapshot.get(), stockXClient,
                    priceManager, taskMapper, taskItemMapper);
        }
        if (taskMapper.resumeTask(task.getId()) == 0) {
            return null;
        }
        try {
            if (keywordMode) {
                runner.withResumedVariantIds(taskItemMapper.selectProcessedProductIdsByTaskId(task.getId()));
            } else {
                taskItemMapper.deleteByTaskId(task.getId());
            }
            TaskSwitch.markSearchListRunning(task.getId());
            TaskSwitch.resetSearchListCancel(task.getId());
            new Thread(runner, "StockX-Purchase-Guidance-" + task.getId()).start();
            return task.getId();
        } catch (RuntimeException e) {
            taskMapper.updateTaskPaused(task.getId(), "任务恢复启动失败: " + e.getMessage());
            TaskSwitch.clearSearchListRunState(task.getId());
            throw e;
        }
    }

    private static List<String> splitLines(String value) {
        return value == null ? List.of()
                : value.lines().map(String::trim).filter(v -> !v.isEmpty()).distinct().toList();
    }

    private List<String> splitSorts(String value) {
        return defaultIfBlank(value, "featured").lines()
                .flatMap(line -> java.util.Arrays.stream(line.split(",")))
                .map(String::trim).filter(v -> !v.isEmpty()).distinct().toList();
    }

    private Long resumeExcelDelist(TaskDO task, JSONObject params) {
        String accountId = task.getAccountName();
        String inventoryType = inventoryType(params);
        DelistMode mode = delistMode(params);
        String key = accountId + ":" + inventoryType;
        StockXAccount account = StockXConfig.getAccount(accountId);
        if (account == null) {
            return null;
        }
        var snapshot = taskInputSnapshotStore.loadDelist(task.getId());
        if (mode == DelistMode.EXCEL && (snapshot.isEmpty() || snapshot.get().isEmpty())) {
            return null;
        }
        if (!TaskSwitch.tryStartExcelDelist(key)) {
            return null;
        }
        List<StockXDelistInputExcel> input = snapshot.orElseGet(List::of);
        if (taskMapper.resumeTask(task.getId()) == 0) {
            TaskSwitch.setExcelDelistRunning(key, false);
            return null;
        }
        try {
            TaskSwitch.setExcelDelistTaskId(key, task.getId());
            TaskSwitch.resetExcelDelistCancel(key);
            StockXExcelDelistTaskRunner runner = new StockXExcelDelistTaskRunner(
                    account, task.getId(), inventoryType, mode, stockXClient, taskMapper, taskItemMapper,
                    taskInputSnapshotStore, task.getRound() != null ? task.getRound() : 0, input);
            new Thread(runner, "StockX-Delist-" + mode.getCode() + "-" + account.getName()
                    + "-" + inventoryType).start();
            return task.getId();
        } catch (RuntimeException e) {
            taskMapper.updateTaskPaused(task.getId(), "任务恢复启动失败: " + e.getMessage());
            TaskSwitch.setExcelDelistRunning(key, false);
            throw e;
        }
    }

    // ==================== StockX 获取订单 ====================

    public Long startFetchOrders(String accountId, List<StockXOrderCategory> categories) {
        return startFetchOrders(accountId, categories, false);
    }

    public Long startFetchShipments(String accountId, List<StockXOrderCategory> categories) {
        return startFetchOrders(accountId, categories, true);
    }

    private Long startFetchOrders(String accountId, List<StockXOrderCategory> categories, boolean shipments) {
        if (categories == null || categories.isEmpty()
                || categories.stream().anyMatch(category -> category == null || category.isShipment() != shipments)) {
            return null;
        }
        StockXAccount account = StockXConfig.getAccount(accountId);
        if (account == null) {
            log.error("账号不存在: {}", accountId);
            return null;
        }
        String stateKey = TaskSwitch.fetchOrdersKey(account.getName(), shipments);
        TaskTypeEnum taskType = shipments ? TaskTypeEnum.FETCH_SHIPMENTS : TaskTypeEnum.FETCH_ORDERS;
        if (!TaskSwitch.tryStartFetchOrders(stateKey)) {
            log.info("{}任务已在运行: {}", taskType.getDesc(), accountId);
            return null;
        }
        String params = new JSONObject()
                .fluentPut(shipments ? "shipmentTypes" : "orderTypes",
                        categories.stream().map(StockXOrderCategory::getCode).distinct().toList())
                .toJSONString();
        Long taskId = null;
        try {
            taskId = createTask("stockx", taskType.getCode(), account.getName(), params);
            TaskSwitch.resetFetchOrdersCancel(stateKey);

            StockXFetchOrdersTaskRunner runner = new StockXFetchOrdersTaskRunner(
                    account, taskId, categories.stream().distinct().toList(),
                    stockXClient, priceManager, taskMapper, taskItemMapper);
            new Thread(runner, "StockX-" + taskType.getCode() + "-" + account.getName()).start();
            log.info("{}任务已启动: [{}], categories:{}", taskType.getDesc(), account.getName(), categories);
            return taskId;
        } catch (RuntimeException e) {
            if (taskId != null) {
                taskMapper.updateTaskFailed(taskId, "任务启动失败: " + e.getMessage());
            }
            TaskSwitch.clearFetchOrdersState(stateKey);
            throw e;
        }
    }

    // ==================== StockX 购买 ====================

    public Long startPurchase(String accountId, StockXPurchaseOperation operation) {
        if (operation == null || operation == StockXPurchaseOperation.CREATE_BIDS
                || operation == StockXPurchaseOperation.UPDATE_BIDS) {
            return null;
        }
        if (operation == StockXPurchaseOperation.DELETE_BIDS) {
            return startDeleteBidsTask(accountId, List.of());
        }
        StockXAccount account = StockXConfig.getAccount(accountId);
        if (account == null) {
            log.error("账号不存在: {}", accountId);
            return null;
        }
        if (!TaskSwitch.tryStartPurchase(accountId, operation)) {
            log.info("购买任务已在运行: {}", accountId);
            return null;
        }
        String params = new JSONObject(true)
                .fluentPut("operation", operation.getCode())
                .toJSONString();
        Long taskId = null;
        try {
            taskId = createTask("stockx", TaskTypeEnum.PURCHASE.getCode(), account.getName(), params);
            TaskSwitch.resetPurchaseCancel(accountId, operation);
            Runnable runner = new StockXPurchaseTaskRunner(
                    account, taskId, operation, stockXClient, taskMapper, taskItemMapper);
            new Thread(runner, "StockX-Purchase-" + operation.getCode() + "-" + account.getName()).start();
            log.info("购买任务已启动: [{}], operation:{}", account.getName(), operation.getCode());
            return taskId;
        } catch (RuntimeException e) {
            if (taskId != null) {
                taskMapper.updateTaskFailed(taskId, "任务启动失败: " + e.getMessage());
            }
            TaskSwitch.clearPurchaseState(accountId, operation);
            throw e;
        }
    }

    public Long startDeleteBids(String accountId, List<StockXBidDeleteInputExcel> inputRows) {
        if (inputRows == null || inputRows.isEmpty()
                || inputRows.stream().anyMatch(row -> row == null || StrUtil.isBlank(row.getStyleId()))) {
            return null;
        }
        LinkedHashMap<String, StockXBidDeleteInputExcel> uniqueRows = new LinkedHashMap<>();
        for (StockXBidDeleteInputExcel row : inputRows) {
            String styleId = row.getStyleId().trim().toUpperCase(Locale.ROOT);
            StockXBidDeleteInputExcel normalized = new StockXBidDeleteInputExcel();
            normalized.setStyleId(styleId);
            uniqueRows.putIfAbsent(styleId, normalized);
        }
        return startDeleteBidsTask(accountId, List.copyOf(uniqueRows.values()));
    }

    private Long startDeleteBidsTask(String accountId, List<StockXBidDeleteInputExcel> inputRows) {
        StockXAccount account = StockXConfig.getAccount(accountId);
        if (account == null) {
            log.error("账号不存在: {}", accountId);
            return null;
        }
        if (!TaskSwitch.tryStartPurchase(accountId, StockXPurchaseOperation.DELETE_BIDS)) {
            log.info("购买任务已在运行: {}", accountId);
            return null;
        }
        List<StockXBidDeleteInputExcel> snapshot = inputRows == null ? List.of() : List.copyOf(inputRows);
        boolean targeted = !snapshot.isEmpty();
        JSONObject taskParams = new JSONObject(true)
                .fluentPut("operation", StockXPurchaseOperation.DELETE_BIDS.getCode())
                .fluentPut("deleteMode", targeted ? "style_ids" : "all");
        if (targeted) {
            taskParams.put("inputCount", snapshot.size());
        }
        String params = taskParams.toJSONString();
        Long taskId = null;
        try {
            taskId = createTask("stockx", TaskTypeEnum.PURCHASE.getCode(), account.getName(), params);
            if (targeted) {
                taskInputSnapshotStore.saveDeleteBidsInput(taskId, snapshot);
            }
            TaskSwitch.resetPurchaseCancel(accountId, StockXPurchaseOperation.DELETE_BIDS);
            Set<String> targetStyleIds = snapshot.stream()
                    .map(StockXBidDeleteInputExcel::getStyleId)
                    .collect(Collectors.toCollection(LinkedHashSet::new));
            StockXDeleteBidsTaskRunner runner = new StockXDeleteBidsTaskRunner(
                    account, taskId, targetStyleIds, stockXClient, taskMapper, taskItemMapper);
            new Thread(runner, "StockX-Purchase-delete-bids-"
                    + (targeted ? "style-ids-" : "all-") + account.getName()).start();
            log.info("撤销出价任务已启动: [{}], deleteMode:{}, inputCount:{}",
                    account.getName(), targeted ? "style_ids" : "all", snapshot.size());
            return taskId;
        } catch (RuntimeException e) {
            if (taskId != null) {
                taskMapper.updateTaskFailed(taskId, "任务输入保存或启动失败: " + e.getMessage());
            }
            TaskSwitch.clearPurchaseState(accountId, StockXPurchaseOperation.DELETE_BIDS);
            throw e;
        }
    }

    public Long startCreateBids(String accountId, List<StockXBidInputExcel> inputRows) {
        return startCreateBids(accountId, inputRows, StockXBidFeePolicy.disabled());
    }

    public Long startCreateBids(String accountId, List<StockXBidInputExcel> inputRows,
                                StockXBidFeePolicy feePolicy) {
        if (inputRows == null || inputRows.isEmpty() || inputRows.stream().anyMatch(row -> row == null)) {
            return null;
        }
        feePolicy = feePolicy != null ? feePolicy : StockXBidFeePolicy.disabled();
        StockXAccount account = StockXConfig.getAccount(accountId);
        if (account == null) {
            log.error("账号不存在: {}", accountId);
            return null;
        }
        if (!TaskSwitch.tryStartPurchase(accountId, StockXPurchaseOperation.CREATE_BIDS)) {
            log.info("购买任务已在运行: {}", accountId);
            return null;
        }
        List<StockXBidInputExcel> snapshot = List.copyOf(inputRows);
        JSONObject paramsJson = new JSONObject(true)
                .fluentPut("operation", StockXPurchaseOperation.CREATE_BIDS.getCode())
                .fluentPut("inputCount", snapshot.size());
        appendBidFeeParams(paramsJson, feePolicy, false);
        String params = paramsJson.toJSONString();
        Long taskId = null;
        try {
            taskId = createTask("stockx", TaskTypeEnum.PURCHASE.getCode(), account.getName(), params);
            taskInputSnapshotStore.saveCreateBidsInput(taskId, snapshot);
            TaskSwitch.resetPurchaseCancel(accountId, StockXPurchaseOperation.CREATE_BIDS);
            StockXCreateBidsTaskRunner runner = new StockXCreateBidsTaskRunner(
                    account, taskId, snapshot, feePolicy, stockXClient, taskMapper, taskItemMapper);
            new Thread(runner, "StockX-Purchase-create-bids-" + account.getName()).start();
            log.info("创建出价任务已启动: [{}], inputCount:{}", account.getName(), snapshot.size());
            return taskId;
        } catch (RuntimeException e) {
            if (taskId != null) {
                taskMapper.updateTaskFailed(taskId, "任务输入保存或启动失败: " + e.getMessage());
            }
            TaskSwitch.clearPurchaseState(accountId, StockXPurchaseOperation.CREATE_BIDS);
            throw e;
        }
    }

    public Long startUpdateBids(String accountId, List<StockXBidUpdateInputExcel> inputRows,
                                long intervalSeconds) {
        return startUpdateBids(accountId, inputRows, intervalSeconds, StockXBidFeePolicy.disabled());
    }

    public Long startUpdateBids(String accountId, List<StockXBidUpdateInputExcel> inputRows,
                                long intervalSeconds, StockXBidFeePolicy feePolicy) {
        if (inputRows == null || inputRows.isEmpty() || inputRows.stream().anyMatch(row -> row == null)) {
            return null;
        }
        if (intervalSeconds < 60 || intervalSeconds > 86400) {
            throw new IllegalArgumentException("轮询间隔必须在60到86400秒之间");
        }
        feePolicy = feePolicy != null ? feePolicy : StockXBidFeePolicy.disabled();
        StockXAccount account = StockXConfig.getAccount(accountId);
        if (account == null) {
            log.error("账号不存在: {}", accountId);
            return null;
        }
        if (!TaskSwitch.tryStartPurchase(accountId, StockXPurchaseOperation.UPDATE_BIDS)) {
            log.info("购买任务已在运行: {}", accountId);
            return null;
        }
        List<StockXBidUpdateInputExcel> snapshot = List.copyOf(inputRows);
        JSONObject paramsJson = new JSONObject(true)
                .fluentPut("operation", StockXPurchaseOperation.UPDATE_BIDS.getCode())
                .fluentPut("inputCount", snapshot.size())
                .fluentPut("interval", intervalSeconds);
        appendBidFeeParams(paramsJson, feePolicy, true);
        String params = paramsJson.toJSONString();
        Long taskId = null;
        try {
            taskId = createTask("stockx", TaskTypeEnum.PURCHASE.getCode(), account.getName(), params);
            taskInputSnapshotStore.saveUpdateBidsInput(taskId, snapshot);
            TaskSwitch.resetPurchaseCancel(accountId, StockXPurchaseOperation.UPDATE_BIDS);
            StockXUpdateBidsTaskRunner runner = new StockXUpdateBidsTaskRunner(
                    account, taskId, snapshot, intervalSeconds, feePolicy,
                    stockXClient, taskMapper, taskItemMapper);
            new Thread(runner, "StockX-Purchase-update-bids-" + account.getName()).start();
            log.info("修改出价任务已启动: [{}], inputCount:{}", account.getName(), snapshot.size());
            return taskId;
        } catch (RuntimeException e) {
            if (taskId != null) {
                taskMapper.updateTaskFailed(taskId, "任务输入保存或启动失败: " + e.getMessage());
            }
            TaskSwitch.clearPurchaseState(accountId, StockXPurchaseOperation.UPDATE_BIDS);
            throw e;
        }
    }

    private static StockXBidFeePolicy bidFeePolicy(JSONObject params, boolean includeOutsideExcel) {
        return new StockXBidFeePolicy(params.getBooleanValue("feeMonitorEnabled"),
                params.getBigDecimal("merchantFeeRate"),
                params.getBigDecimal("minMerchantFee"),
                params.getBigDecimal("transferFeeRate"),
                includeOutsideExcel && params.getBooleanValue("processOutsideExcel"));
    }

    private static void appendBidFeeParams(JSONObject params, StockXBidFeePolicy feePolicy,
                                           boolean includeOutsideExcel) {
        params.put("feeMonitorEnabled", feePolicy.enabled());
        if (feePolicy.enabled()) {
            params.put("merchantFeeRate", feePolicy.merchantFeeRate());
            params.put("minMerchantFee", feePolicy.minMerchantFee());
            params.put("transferFeeRate", feePolicy.transferFeeRate());
        }
        if (includeOutsideExcel) {
            params.put("processOutsideExcel", feePolicy.enabled() && feePolicy.processOutsideExcel());
        }
    }

}
