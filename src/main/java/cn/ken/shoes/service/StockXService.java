package cn.ken.shoes.service;

import cn.hutool.core.lang.Pair;
import cn.hutool.core.util.StrUtil;
import cn.ken.shoes.ShoesContext;
import cn.ken.shoes.client.StockXClient;
import cn.ken.shoes.common.LightningPricePolicy;
import cn.ken.shoes.common.ListingFetchMode;
import cn.ken.shoes.common.PoisonPriceMode;
import cn.ken.shoes.common.PriceDownType;
import cn.ken.shoes.config.StockXConfig;
import cn.ken.shoes.config.TaskSwitch;
import cn.ken.shoes.exception.PoisonPriceUnavailableException;
import cn.ken.shoes.exception.StockXRateLimitException;
import cn.ken.shoes.exception.TaskCancelledException;
import cn.ken.shoes.model.stockx.StockXAccount;
import cn.ken.shoes.model.stockx.StockXFeeConfig;
import cn.ken.shoes.model.stockx.StockXListingCreateItem;
import cn.ken.shoes.manager.PriceManager;
import cn.ken.shoes.manager.StockXPriceRateStateManager;
import cn.ken.shoes.manager.StockXPriceUpdateCoordinator;
import cn.ken.shoes.mapper.BrandMapper;
import cn.ken.shoes.mapper.SearchTaskMapper;
import cn.ken.shoes.mapper.StockXPriceMapper;
import cn.ken.shoes.mapper.TaskItemMapper;
import cn.ken.shoes.mapper.TaskMapper;
import cn.ken.shoes.model.entity.*;
import cn.ken.shoes.model.excel.StockXPriceExcel;
import cn.ken.shoes.model.excel.ModelNoSearchExcel;
import cn.ken.shoes.model.excel.ModelSearchListingByModelExcel;
import cn.ken.shoes.model.excel.ModelSearchListingExcel;
import cn.ken.shoes.model.search.ModelNoSearchSizeFilter;
import cn.ken.shoes.util.ShoesUtil;
import cn.ken.shoes.util.TimeUtil;
import com.alibaba.fastjson.JSONObject;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import jakarta.annotation.Resource;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Collectors;

@Slf4j
@Service
public class StockXService {

    /** StockX asks 批量创建同时限制规格数和上架总数。 */
    private static final int MODEL_SEARCH_LISTING_BATCH_SIZE = 25;
    private static final int MODEL_SEARCH_LISTING_BATCH_QUANTITY_LIMIT = 100;

    @Resource
    private StockXClient stockXClient;

    @Resource
    private StockXShippingExtensionService shippingExtensionService;

    @Resource
    private PriceManager priceManager;

    @Resource
    private BrandMapper brandMapper;

    @Resource
    private StockXPriceMapper stockXPriceMapper;

    @Resource
    private SearchTaskMapper searchTaskMapper;

    @Resource
    private TaskItemMapper taskItemMapper;

    @Resource
    private TaskMapper taskMapper;

    @Resource
    private StockXPriceUpdateCoordinator priceUpdateCoordinator;

    @Resource
    private StockXPriceRateStateManager priceRateStateManager;

    public void extendAllItems() {
        shippingExtensionService.extendAllEnabledAccounts("manual");
    }

    public void refreshBrand() {
        List<BrandDO> brandDOList = stockXClient.queryBrands();
        brandMapper.batchInsertOrUpdate(brandDOList);
    }

    @SneakyThrows
    public void refreshPrices() {
        // todo: 暂未实现
    }

    /**
     * 更新 TaskItem 操作结果
     */
    private void updateTaskItemResult(Long taskItemId, String result) {
        updateTaskItemResult(taskItemId, result, null);
    }

    /** 更新结果，并可选地记录压价目标价(targetPrice 非空时写入，供后续对账比对 amount==目标价) */
    private void updateTaskItemResult(Long taskItemId, String result, Integer targetPrice) {
        if (taskItemId == null) {
            return;
        }
        TaskItemDO updateItem = new TaskItemDO();
        updateItem.setId(taskItemId);
        updateItem.setOperateResult(result);
        updateItem.setOperateTime(new Date());
        if (targetPrice != null) {
            updateItem.setTargetPrice(BigDecimal.valueOf(targetPrice));
        }
        taskItemMapper.updateById(updateItem);
    }

    /** 解析压价目标价(listingToTaskInfo 的 value)，解析失败返回 null */
    private static Integer parseTarget(Pair<Long, String> info) {
        if (info == null) {
            return null;
        }
        try {
            return Integer.valueOf(info.getValue());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    record PriceDownSubmission(String reference, List<Map<String, String>> submittedItems) {
    }

    enum ProfitDrivenAction {
        KEEP,
        SKIP,
        PRICE_DOWN,
        MARK_UP,
        DELETE
    }

    record ProfitDrivenDecision(ProfitDrivenAction action, Integer targetPrice, String result) {
    }

    static ProfitDrivenDecision decideProfitDrivenListing(int currentPrice,
                                                           boolean bestListing,
                                                           boolean anyIsLowest,
                                                           Integer lowestPrice,
                                                           int excelMinPrice,
                                                           boolean currentProfitable,
                                                           boolean newPriceProfitable,
                                                           String unprofitableAction) {
        return decideProfitDrivenListing(currentPrice, bestListing, anyIsLowest, lowestPrice, excelMinPrice,
                currentProfitable, newPriceProfitable, unprofitableAction, false);
    }

    /**
     * @param outsideExcel Excel 外商品且不盈利操作为"下架"时：当前价盈利但压价后不盈利也直接下架；选"加价"或 Excel 内商品仍保持
     */
    static ProfitDrivenDecision decideProfitDrivenListing(int currentPrice,
                                                           boolean bestListing,
                                                           boolean anyIsLowest,
                                                           Integer lowestPrice,
                                                           int excelMinPrice,
                                                           boolean currentProfitable,
                                                           boolean newPriceProfitable,
                                                           String unprofitableAction,
                                                           boolean outsideExcel) {
        if (lowestPrice == null || lowestPrice <= 1) {
            return new ProfitDrivenDecision(ProfitDrivenAction.MARK_UP, currentPrice + 100,
                    "待加价$100-无最低价");
        }
        if (currentPrice < excelMinPrice) {
            return new ProfitDrivenDecision(ProfitDrivenAction.MARK_UP, currentPrice + 100,
                    "待加价$100-低于Excel最低价");
        }
        if (anyIsLowest) {
            if (currentPrice <= lowestPrice) {
                return currentProfitable
                        ? new ProfitDrivenDecision(ProfitDrivenAction.KEEP, null, "保持-已是最低价且盈利")
                        : unprofitableDecision(currentPrice, unprofitableAction);
            }
            return currentProfitable
                    ? new ProfitDrivenDecision(ProfitDrivenAction.SKIP, null, "跳过-相同货号尺码已有最低价")
                    : unprofitableDecision(currentPrice, unprofitableAction);
        }
        if (bestListing) {
            int newPrice = lowestPrice - 1;
            if (newPrice >= excelMinPrice && newPriceProfitable) {
                return new ProfitDrivenDecision(ProfitDrivenAction.PRICE_DOWN, newPrice, "待压价");
            }
            if (currentProfitable && outsideExcel && "delist".equals(unprofitableAction)
                    && newPrice >= excelMinPrice) {
                return new ProfitDrivenDecision(ProfitDrivenAction.DELETE, null, "待下架-压价后不盈利");
            }
            if (currentProfitable) {
                String reason = newPrice < excelMinPrice
                        ? "保持-压价后低于Excel最低价"
                        : "保持-压价后不盈利但当前价盈利";
                return new ProfitDrivenDecision(ProfitDrivenAction.KEEP, null, reason);
            }
            return unprofitableDecision(currentPrice, unprofitableAction);
        }
        return currentProfitable
                ? new ProfitDrivenDecision(ProfitDrivenAction.SKIP, null, "跳过-相同货号尺码")
                : unprofitableDecision(currentPrice, unprofitableAction);
    }

    private static ProfitDrivenDecision unprofitableDecision(int currentPrice, String unprofitableAction) {
        if ("delist".equals(unprofitableAction)) {
            return new ProfitDrivenDecision(ProfitDrivenAction.DELETE, null, "待下架-不盈利");
        }
        return new ProfitDrivenDecision(ProfitDrivenAction.MARK_UP, currentPrice + 100,
                "待加价$100-不盈利");
    }

    /** 优先Bulk；真实批量限流切Single；两个通道都限流时任务保持运行并进入3小时可取消冷却。 */
    PriceDownSubmission submitPriceDownBatch(List<Map<String, String>> items,
                                              StockXAccount account,
                                              String inventoryType,
                                              Map<String, Pair<Long, String>> listingToTaskInfo) {
        return submitPriceDownBatch(items, account, inventoryType, ListingFetchMode.ALL, listingToTaskInfo);
    }

    private PriceDownSubmission submitPriceDownBatch(List<Map<String, String>> items,
                                                     StockXAccount account,
                                                     String inventoryType,
                                                     ListingFetchMode fetchMode,
                                                     Map<String, Pair<Long, String>> listingToTaskInfo) {
        StockXPriceUpdateCoordinator.Submission submission = priceUpdateCoordinator.submit(
                items,
                account,
                () -> TaskSwitch.isExcelCancelled(account.getName(), inventoryType, fetchMode),
                (item, reason) -> {
                    Pair<Long, String> info = listingToTaskInfo.get(item.get("listingId"));
                    if (info != null) {
                        updateTaskItemResult(info.getKey(), reason);
                    }
                },
                reason -> updatePriceTaskFailReason(account.getName(), inventoryType, fetchMode, reason),
                () -> updatePriceTaskFailReason(account.getName(), inventoryType, fetchMode, null));
        return new PriceDownSubmission(submission.reference(), submission.submittedItems());
    }

    private void updatePriceTaskFailReason(String accountName, String inventoryType,
                                           ListingFetchMode fetchMode, String reason) {
        Long taskId = TaskSwitch.getExcelTaskId(accountName, inventoryType, fetchMode);
        if (taskId != null && taskMapper != null) {
            taskMapper.updateTaskFailReason(taskId, reason);
        }
    }

    /** 压价校验轮询：最多查 5 次，每次间隔 2 秒，等待 StockX 异步同步完成 */
    private static final int PRICE_DOWN_VERIFY_MAX_ATTEMPTS = 5;
    private static final long PRICE_DOWN_VERIFY_DELAY_MS = 2000;

    /** 按货号搜索时单个货号最多拉取20页，避免异常分页导致单轮任务无限占用内存和时间 */
    private static final int SEARCH_MAX_PAGES_PER_STYLE = 20;

    /** 全量扫页时单页瞬时查询失败重试次数与基础退避间隔（单测可调小） */
    private static final int SELLING_ITEMS_PAGE_MAX_RETRIES = 3;
    long sellingItemsPageRetryBaseDelayMs = 2_000L;

    /** 上架校验轮询：最多查 18 次、每次间隔 5 秒(约 90s，全部落定即提前结束)，等待 StockX 异步创建 listing 落地 */
    private static final int CREATE_VERIFY_MAX_ATTEMPTS = 18;
    private static final long CREATE_VERIFY_DELAY_MS = 5000;
    private static final String ASKS_SUBGRAPH_FETCH_FAILURE = "Failed to fetch from Subgraph 'asks'";

    /**
     * 上架校验后台线程池：提交上架(QUEUED)后不阻塞搜索上架主任务，由后台线程按 variantID 异步回查并回填结果。
     * 有界(3线程+大队列)：校验读请求仍走账号级 1qps 限流，限制并发数避免把搜索读饿死；队列满时回退到调用线程执行(背压)。
     */
    private final ExecutorService listingVerifyExecutor = new ThreadPoolExecutor(
            3, 3, 0L, TimeUnit.MILLISECONDS,
            new LinkedBlockingQueue<>(2000),
            r -> {
                Thread t = new Thread(r, "StockX-ListVerify");
                t.setDaemon(true);
                return t;
            },
            new ThreadPoolExecutor.CallerRunsPolicy());

    /**
     * 提交压价后按 batchId 回查校验该批是否真正同步（synced），把每条明细从"已提交"升级为真实结果。
     * StockX 压价是异步的：mutation 只返回 QUEUED，需回查 listing 的 synced/lastOperation 才知道是否真正生效。
     *
     * @return 本批真实压价成功(已同步)的条数
     */
    private int verifyPriceDownBatch(String batchId, StockXAccount account, String inventoryType,
                                     ListingFetchMode fetchMode,
                                     List<Map<String, String>> subBatch,
                                     Map<String, Pair<Long, String>> listingToTaskInfo) {
        // 先标记"压价已提交"作为中间态（校验若中途异常，至少不会是 null）
        for (Map<String, String> item : subBatch) {
            Pair<Long, String> info = listingToTaskInfo.get(item.get("listingId"));
            if (info != null) {
                updateTaskItemResult(info.getKey(), "压价已提交");
            }
        }

        Set<String> pending = new HashSet<>();
        for (Map<String, String> item : subBatch) {
            pending.add(item.get("listingId"));
        }
        Map<String, JSONObject> states = new HashMap<>();
        int attemptsUsed = 0;
        int queryFails = 0;
        for (int attempt = 1; attempt <= PRICE_DOWN_VERIFY_MAX_ATTEMPTS && !pending.isEmpty(); attempt++) {
            if (TaskSwitch.isExcelCancelled(account.getName(), inventoryType, fetchMode)) {
                break;
            }
            attemptsUsed = attempt;
            // 按 listingId 查当前真实状态(不再用会衰减的 batchId 视图)：只查还没确认的那几条
            Map<String, JSONObject> current = stockXClient.verifyListingsByListingIds(new ArrayList<>(pending), account);
            if (current == null) {
                queryFails++;
                log.warn("[{}] 压价校验第{}轮查询失败, batchId:{}, 待确认{}条", account.getName(), attempt, batchId, pending.size());
            }
            if (current != null) {
                states.putAll(current);
                // 只把"已落定"的移出待确认队列：真报错(errorCode) 或 价已到位(amount==target)。
                // 不能只看 synced——在售挂单提交更新后仍是 synced(同步在旧价)，新价传播要时间，
                // 过早按 synced 收尾会读到旧价、误判"价格未生效"。未落定的留在队列，用后续轮次等价真到位。
                pending.removeIf(id -> {
                    JSONObject node = current.get(id);
                    if (node == null) {
                        return false;
                    }
                    JSONObject lastOp = node.getJSONObject("lastOperation");
                    if (lastOp != null && lastOp.getString("errorCode") != null) {
                        return true; // 真失败，终态
                    }
                    Integer tgt = parseTarget(listingToTaskInfo.get(id));
                    if (tgt == null) {
                        // 目标价解析不了：退回按 synced 判定，避免死等
                        return Boolean.TRUE.equals(node.getBoolean("synced"));
                    }
                    Integer amount = node.getInteger("amount");
                    return amount != null && amount.equals(tgt);
                });
            }
            if (pending.isEmpty() || attempt == PRICE_DOWN_VERIFY_MAX_ATTEMPTS) {
                break;
            }
            // 分片等待，期间响应取消
            long waited = 0;
            while (waited < PRICE_DOWN_VERIFY_DELAY_MS) {
                if (TaskSwitch.isExcelCancelled(account.getName(), inventoryType, fetchMode)) {
                    break;
                }
                try {
                    Thread.sleep(Math.min(500, PRICE_DOWN_VERIFY_DELAY_MS - waited));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
                waited += 500;
            }
        }

        int success = 0, unsynced = 0, unconfirmed = 0, clampFail = 0, opFail = 0;
        for (Map<String, String> item : subBatch) {
            String listingId = item.get("listingId");
            Pair<Long, String> info = listingToTaskInfo.get(listingId);
            if (info == null) {
                continue;
            }
            Integer target = parseTarget(info); // 解析失败(理论上不会)返回 null：跳过 amount 比对
            JSONObject node = states.get(listingId);
            String resultText;
            if (node == null) {
                resultText = "压价未确认";
                unconfirmed++;
            } else {
                JSONObject lastOp = node.getJSONObject("lastOperation");
                String errCode = lastOp != null ? lastOp.getString("errorCode") : null;
                Integer amount = node.getInteger("amount");
                if (errCode != null) {
                    // 真失败优先
                    String msg = lastOp.getString("displayMessage");
                    resultText = "压价失败:" + (StrUtil.isNotBlank(msg) ? msg : errCode);
                    opFail++;
                } else if (!Boolean.TRUE.equals(node.getBoolean("synced"))) {
                    resultText = "压价未同步";
                    unsynced++;
                } else if (target != null && amount != null && !amount.equals(target)) {
                    // synced=true 但生效价≠目标价：多是新价还没传播(内联窗口太短)，也可能真被钳制/丢弃。
                    // 不在此武断判失败，转中间态交对账；超时(30min)仍不到位再判"超时未生效"。
                    resultText = "压价价格未生效";
                    clampFail++;
                } else {
                    // 写上最终生效价(此时 amount==target)，方便直接看压到了多少
                    resultText = "压价成功($" + amount + ")";
                    success++;
                }
            }
            updateTaskItemResult(info.getKey(), resultText, target);
        }
        log.info("[{}] 压价批次校验完成, batchId:{}, 提交:{}, 用了{}/{}轮(查询失败{}次), 成功:{}, 未同步(转对账):{}, 未确认(转对账):{}, 价没到位(转对账):{}, 报错失败:{}",
                account.getName(), batchId, subBatch.size(), attemptsUsed, PRICE_DOWN_VERIFY_MAX_ATTEMPTS, queryFails,
                success, unsynced, unconfirmed, clampFail, opFail);
        priceRateStateManager.recordConfirmed(account.getName(), success);
        return success;
    }

    /**
     * 多账号 Excel 压价：对指定账号的在售商品进行压价
     */
    public void priceDownWithExcelForAccount(StockXAccount account, String inventoryType) {
        priceDownWithExcelForAccount(account, inventoryType, ListingFetchMode.ALL);
    }

    public void priceDownWithExcelForAccount(StockXAccount account, String inventoryType, ListingFetchMode fetchMode) {
        String accountId = account.getName();
        String accountName = account.getName();
        ListingFetchMode effectiveFetchMode = fetchMode != null ? fetchMode : ListingFetchMode.ALL;
        Map<String, ShoesContext.PriceDownConfig> priceDownInput =
                TaskSwitch.getPriceDownInput(accountId, inventoryType, effectiveFetchMode);
        boolean processOutsideExcel = TaskSwitch.isProcessOutsideExcel(
                accountId, inventoryType, effectiveFetchMode);
        String unprofitableAction = TaskSwitch.getUnprofitableAction(
                accountId, inventoryType, effectiveFetchMode);
        LightningPricePolicy lightningPolicy = TaskSwitch.getLightningPolicy(
                accountId, inventoryType, effectiveFetchMode);
        long taskStartTime = System.currentTimeMillis();
        int totalPriceDown = 0, totalSkip = 0;

        Long taskId = TaskSwitch.getExcelTaskId(accountId, inventoryType, effectiveFetchMode);
        int pageNumber = 1;
        boolean hasMore = true;
        int pagesPerBatch = 4;
        List<String> searchStyleIds = effectiveFetchMode == ListingFetchMode.EXCEL_SEARCH
                ? priceDownInput.entrySet().stream()
                .filter(entry -> !entry.getValue().skip())
                .map(entry -> entry.getKey().split(":", 2)[0])
                .filter(StrUtil::isNotBlank)
                .distinct()
                .sorted()
                .toList()
                : List.of();
        int searchStyleIndex = 0;

        List<String> roundToDelete = new ArrayList<>();
        Map<String, Long> roundDeleteToTaskInfo = new HashMap<>();
        Set<String> seenListingIds = new HashSet<>();

        while (effectiveFetchMode == ListingFetchMode.EXCEL_SEARCH ? searchStyleIndex < searchStyleIds.size() : hasMore) {
            if (TaskSwitch.isExcelCancelled(accountId, inventoryType, effectiveFetchMode)) {
                log.info("[{}]{}压价任务已取消", accountName, inventoryType);
                break;
            }

            // ===== 收集本批次（最多4页）的 listing =====
            List<JSONObject> batchItems = new ArrayList<>();
            int pagesCollected = 0;
            String searchedStyleId = null;
            boolean abortSearchRound = false;
            if (effectiveFetchMode == ListingFetchMode.EXCEL_SEARCH) {
                searchedStyleId = searchStyleIds.get(searchStyleIndex++);
                int searchPageNumber = 1;
                boolean searchHasMore = true;
                while (searchHasMore) {
                    if (TaskSwitch.isExcelCancelled(accountId, inventoryType, effectiveFetchMode)) break;
                    JSONObject jsonObject = stockXClient.querySellingItemsByStyleId(
                            inventoryType, searchPageNumber, searchedStyleId, account);
                    if (jsonObject == null) {
                        log.error("[{}] priceDownWithExcel 按货号查询失败，结束本轮等待重试, inventoryType:{}, styleId:{}, page:{}",
                                accountName, inventoryType, searchedStyleId, searchPageNumber);
                        abortSearchRound = true;
                        break;
                    }
                    if (jsonObject.getBooleanValue("_unauthorized")) {
                        log.error("[{}] priceDownWithExcel Token已过期，终止本轮压价", accountName);
                        throw new RuntimeException("TOKEN_EXPIRED");
                    }
                    List<JSONObject> items = jsonObject.getJSONArray("items").toJavaList(JSONObject.class);
                    String expectedStyleId = searchedStyleId;
                    for (JSONObject item : items) {
                        if (expectedStyleId.equalsIgnoreCase(item.getString("styleId"))) {
                            String listingId = item.getString("id");
                            if (StrUtil.isNotBlank(listingId) && !seenListingIds.add(listingId)) {
                                continue;
                            }
                            item.put("styleId", expectedStyleId);
                            batchItems.add(item);
                        }
                    }
                    searchHasMore = jsonObject.getBooleanValue("hasMore");
                    searchPageNumber++;
                    pagesCollected++;
                    if (searchHasMore && pagesCollected >= SEARCH_MAX_PAGES_PER_STYLE) {
                        log.error("[{}] priceDownWithExcel 按货号查询超过单货号{}页安全上限，放弃本轮且不处理部分数据, inventoryType:{}, styleId:{}",
                                accountName, SEARCH_MAX_PAGES_PER_STYLE, inventoryType, searchedStyleId);
                        abortSearchRound = true;
                        break;
                    }
                }
            } else {
                while (pagesCollected < pagesPerBatch && hasMore) {
                    if (TaskSwitch.isExcelCancelled(accountId, inventoryType, effectiveFetchMode)) break;
                    JSONObject jsonObject = querySellingItemsPageWithRetry(
                            accountId, inventoryType, effectiveFetchMode, pageNumber, account);
                    if (jsonObject == null) {
                        if (!TaskSwitch.isExcelCancelled(accountId, inventoryType, effectiveFetchMode)) {
                            log.error("[{}] priceDownWithExcel querySellingItems failed after {} attempts, inventoryType:{}, page:{}",
                                    accountName, SELLING_ITEMS_PAGE_MAX_RETRIES, inventoryType, pageNumber);
                        }
                        hasMore = false;
                        break;
                    }
                    if (jsonObject.getBooleanValue("_unauthorized")) {
                        log.error("[{}] priceDownWithExcel Token已过期，终止本轮压价", accountName);
                        throw new RuntimeException("TOKEN_EXPIRED");
                    }
                    var itemsArray = jsonObject.getJSONArray("items");
                    List<JSONObject> items = itemsArray != null ? itemsArray.toJavaList(JSONObject.class) : List.of();
                    if (items.isEmpty()) {
                        hasMore = false;
                        break;
                    }
                    for (JSONObject item : items) {
                        String listingId = item.getString("id");
                        if (StrUtil.isNotBlank(listingId) && !seenListingIds.add(listingId)) {
                            continue;
                        }
                        batchItems.add(item);
                    }
                    hasMore = jsonObject.getBooleanValue("hasMore");
                    pageNumber++;
                    pagesCollected++;
                }
            }

            if (abortSearchRound) {
                break;
            }

            if (batchItems.isEmpty()) {
                if (effectiveFetchMode == ListingFetchMode.EXCEL_SEARCH) {
                    log.info("[{}] priceDownWithExcel[{}] 货号{}未找到在售商品",
                            accountName, inventoryType, searchedStyleId);
                    continue;
                }
                if (hasMore && !TaskSwitch.isExcelCancelled(accountId, inventoryType, effectiveFetchMode)) {
                    continue;
                }
                break;
            }
            log.info("[{}] priceDownWithExcel[{}] {}收集{}页共{}条", accountName, inventoryType,
                    effectiveFetchMode == ListingFetchMode.EXCEL_SEARCH ? "货号" + searchedStyleId : "本批次",
                    pagesCollected, batchItems.size());

            // ===== 仅预加载实际会进行得物比价的货号 =====
            Set<String> poisonPreloadStyles = collectPoisonPricePreloadStyles(
                    batchItems, priceDownInput, processOutsideExcel, lightningPolicy != null);
            if (!poisonPreloadStyles.isEmpty()) {
                if (lightningPolicy != null) {
                    priceManager.batchLoadChannelPrices(poisonPreloadStyles);
                } else {
                    priceManager.batchLoadPrices(poisonPreloadStyles);
                }
            }

            // ===== 按 styleId:size 分组（跨页合并） =====
            Map<String, List<JSONObject>> grouped = new LinkedHashMap<>();
            for (JSONObject item : batchItems) {
                String styleId = item.getString("styleId");
                String size = item.getString("size");
                if (StrUtil.isBlank(styleId) || StrUtil.isBlank(size)) {
                    continue;
                }
                String key = STR."\{styleId}:\{size}";
                grouped.computeIfAbsent(key, k -> new ArrayList<>()).add(item);
            }

            // ===== 处理本批次所有分组 =====
            List<Map<String, String>> toPriceDown = new ArrayList<>();
            Map<String, Pair<Long, String>> listingToTaskInfo = new HashMap<>();

            for (Map.Entry<String, List<JSONObject>> entry : grouped.entrySet()) {
                if (TaskSwitch.isExcelCancelled(accountId, inventoryType, effectiveFetchMode)) break;

                String key = entry.getKey();
                List<JSONObject> listings = entry.getValue();
                String[] parts = key.split(":", 2);
                String styleId = parts[0];
                String size = parts[1];

                ShoesContext.PriceDownConfig config = priceDownInput.get(STR."\{styleId}:\{size}");

                // ===== Excel 外商品处理 =====
                if (config == null) {
                    if (!processOutsideExcel) {
                        totalSkip += listings.size();
                        for (JSONObject listing : listings) {
                            Long taskItemId = insertTaskItemForAccount(
                                    taskId, accountId, inventoryType, effectiveFetchMode, listing);
                            updateTaskItemResult(taskItemId, "跳过-不在Excel中");
                        }
                        continue;
                    }
                    totalSkip += processProfitDrivenPriceDownGroup(taskId, accountId, inventoryType, effectiveFetchMode,
                            styleId, listings, account, PriceDownType.DEFAULT, 0, true,
                            unprofitableAction, lightningPolicy,
                            toPriceDown, listingToTaskInfo, roundToDelete, roundDeleteToTaskInfo);
                    continue;
                }

                // ===== Excel 内商品处理 =====
                if (config.skip()) {
                    totalSkip += listings.size();
                    for (JSONObject listing : listings) {
                        Long taskItemId = insertTaskItemForAccount(
                                taskId, accountId, inventoryType, effectiveFetchMode, listing);
                        updateTaskItemResult(taskItemId, "跳过-Excel设为跳过");
                    }
                    continue;
                }

                if (lightningPolicy != null || config.type() != PriceDownType.DEFAULT) {
                    PriceDownType effectiveType = lightningPolicy != null ? PriceDownType.DEFAULT : config.type();
                    totalSkip += processProfitDrivenPriceDownGroup(taskId, accountId, inventoryType, effectiveFetchMode,
                            styleId, listings, account, effectiveType, config.minPrice(), false,
                            unprofitableAction, lightningPolicy,
                            toPriceDown, listingToTaskInfo, roundToDelete, roundDeleteToTaskInfo);
                    continue;
                }

                int excelMinPrice = config.minPrice();
                listings.sort(Comparator.comparingInt(a -> a.getIntValue("amount")));
                JSONObject bestListing = listings.get(0);

                Integer lowestPrice = ShoesUtil.resolveStockxLowest(inventoryType,
                        bestListing.getInteger("standardLowest"),
                        bestListing.getInteger("expressStandardLowest"));

                boolean anyIsLowest = lowestPrice != null && lowestPrice > 0
                        && listings.stream().anyMatch(l -> l.getIntValue("amount") <= lowestPrice);

                for (JSONObject listing : listings) {
                    String lid = listing.getString("id");
                    int amt = listing.getIntValue("amount");
                    Long itemId = insertTaskItemForAccount(
                            taskId, accountId, inventoryType, effectiveFetchMode, listing);

                    if (lowestPrice == null || lowestPrice <= 1) {
                        updateTaskItemResult(itemId, "跳过-无最低价");
                        totalSkip++;
                        continue;
                    }

                    int markUpPrice = amt + 100;
                    String markUpAmount = String.valueOf(markUpPrice);

                    if (anyIsLowest) {
                        if (amt >= excelMinPrice) {
                            updateTaskItemResult(itemId, amt <= lowestPrice ? "保持-已是最低价" : "跳过-相同货号尺码已有最低价");
                        } else {
                            toPriceDown.add(Map.of("listingId", lid, "amount", markUpAmount, "currencyCode", "USD"));
                            listingToTaskInfo.put(lid, Pair.of(itemId, markUpAmount));
                            updateTaskItemResult(itemId, "待加价$100-低于Excel最低价");
                        }
                    } else {
                        if (listing == listings.get(0)) {
                            int newPrice = lowestPrice - 1;
                            if (newPrice >= excelMinPrice) {
                                toPriceDown.add(Map.of("listingId", lid, "amount", String.valueOf(newPrice), "currencyCode", "USD"));
                                listingToTaskInfo.put(lid, Pair.of(itemId, String.valueOf(newPrice)));
                                updateTaskItemResult(itemId, "待压价");
                            } else if (amt >= excelMinPrice) {
                                updateTaskItemResult(itemId, "保持-压价后低于Excel最低价");
                            } else {
                                toPriceDown.add(Map.of("listingId", lid, "amount", markUpAmount, "currencyCode", "USD"));
                                listingToTaskInfo.put(lid, Pair.of(itemId, markUpAmount));
                                updateTaskItemResult(itemId, "待加价$100-低于Excel最低价");
                            }
                        } else {
                            if (amt >= excelMinPrice) {
                                updateTaskItemResult(itemId, "跳过-相同货号尺码");
                            } else {
                                toPriceDown.add(Map.of("listingId", lid, "amount", markUpAmount, "currencyCode", "USD"));
                                listingToTaskInfo.put(lid, Pair.of(itemId, markUpAmount));
                                updateTaskItemResult(itemId, "待加价$100-低于Excel最低价");
                            }
                        }
                    }
                }
            }

            // ===== 批量提交本批次压价（StockX限制每批最多100条） =====
            if (!toPriceDown.isEmpty()
                    && !TaskSwitch.isExcelCancelled(accountId, inventoryType, effectiveFetchMode)) {
                int batchLimit = 100;
                for (int i = 0; i < toPriceDown.size(); i += batchLimit) {
                    if (TaskSwitch.isExcelCancelled(accountId, inventoryType, effectiveFetchMode)) break;
                    List<Map<String, String>> subBatch = toPriceDown.subList(i, Math.min(i + batchLimit, toPriceDown.size()));
                    PriceDownSubmission submission;
                    try {
                        submission = submitPriceDownBatch(
                                subBatch, account, inventoryType, effectiveFetchMode, listingToTaskInfo);
                    } catch (StockXRateLimitException | TaskCancelledException e) {
                        throw e; // 限流冷却耗尽 / 取消：交给本轮与 runner 处理，不当作单批失败
                    } catch (RuntimeException e) {
                        if ("TOKEN_EXPIRED".equals(e.getMessage())) {
                            throw e; // Token 过期：终止本轮，runner 置任务失败"Token已过期"
                        }
                        // 其它失败：本批软失败并写入具体原因，继续下一批
                        String reason = e.getMessage() != null ? e.getMessage() : "提交失败";
                        if (reason.length() > 100) {
                            reason = reason.substring(0, 100);
                        }
                        for (Map<String, String> item : subBatch) {
                            Pair<Long, String> info = listingToTaskInfo.get(item.get("listingId"));
                            if (info != null) {
                                updateTaskItemResult(info.getKey(), reason);
                            }
                        }
                        continue;
                    }
                    if (submission.submittedItems().isEmpty()) {
                        continue;
                    }
                    // 已受理后按 listingId 回查实际价格，兼容批量和单条降级两种提交方式
                    int confirmed = verifyPriceDownBatch(submission.reference(), account, inventoryType,
                            effectiveFetchMode,
                            submission.submittedItems(), listingToTaskInfo);
                    totalPriceDown += confirmed;
                }
            }
        }

        // ===== 本轮扫页完成后统一批量下架，避免分页过程中删单导致后续页码偏移漏扫 =====
        int totalDelete = 0;
        if (!roundToDelete.isEmpty()
                && !TaskSwitch.isExcelCancelled(accountId, inventoryType, effectiveFetchMode)) {
            totalDelete = executePendingDeletes(account, inventoryType, effectiveFetchMode,
                    roundToDelete, roundDeleteToTaskInfo);
        }

        log.info("[{}] priceDownWithExcel[{}] finished, totalPriceDown:{}, totalDelete:{}, totalSkip:{}, cost:{}",
                accountName, inventoryType, totalPriceDown, totalDelete, totalSkip, TimeUtil.getCostMin(taskStartTime));
    }

    private JSONObject querySellingItemsPageWithRetry(String accountId,
                                                      String inventoryType,
                                                      ListingFetchMode fetchMode,
                                                      int pageNumber,
                                                      StockXAccount account) {
        for (int attempt = 1; attempt <= SELLING_ITEMS_PAGE_MAX_RETRIES; attempt++) {
            if (TaskSwitch.isExcelCancelled(accountId, inventoryType, fetchMode)) {
                return null;
            }
            JSONObject jsonObject = stockXClient.querySellingItemsByInventoryType(inventoryType, pageNumber, account);
            if (jsonObject != null) {
                return jsonObject;
            }
            if (attempt < SELLING_ITEMS_PAGE_MAX_RETRIES) {
                long delayMs = sellingItemsPageRetryBaseDelayMs * attempt;
                log.warn("[{}] priceDownWithExcel 第{}页查询返回空，{}/{}次重试前等待{}ms, inventoryType:{}",
                        account.getName(), pageNumber, attempt, SELLING_ITEMS_PAGE_MAX_RETRIES, delayMs, inventoryType);
                if (delayMs > 0) {
                    try {
                        Thread.sleep(delayMs);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return null;
                    }
                }
            }
        }
        return null;
    }

    private int executePendingDeletes(StockXAccount account,
                                      String inventoryType,
                                      ListingFetchMode effectiveFetchMode,
                                      List<String> pendingDeletes,
                                      Map<String, Long> deleteToTaskInfo) {
        String accountId = account.getName();
        List<String> uniqueToDelete = pendingDeletes.stream()
                .filter(StrUtil::isNotBlank)
                .distinct()
                .toList();
        if (uniqueToDelete.isEmpty()) {
            return 0;
        }
        log.info("[{}] priceDownWithExcel[{}] 扫页完成，开始统一批量下架共{}条",
                accountId, inventoryType, uniqueToDelete.size());
        // StockX 每批上限 100，此处按 50/批分批下架；每批各自回查校验并立即落库
        int delBatchLimit = 50;
        int confirmedDeletes = 0;
        for (int i = 0; i < uniqueToDelete.size(); i += delBatchLimit) {
            if (TaskSwitch.isExcelCancelled(accountId, inventoryType, effectiveFetchMode)) {
                break;
            }
            List<String> delChunk = uniqueToDelete.subList(i, Math.min(i + delBatchLimit, uniqueToDelete.size()));
            String delBatchId = null;
            String delFailReason = null;
            try {
                delBatchId = stockXClient.deleteItems(delChunk, account);
            } catch (StockXRateLimitException | TaskCancelledException e) {
                throw e; // 限流冷却耗尽 / 取消：交给本轮与 runner 处理
            } catch (RuntimeException e) {
                if ("TOKEN_EXPIRED".equals(e.getMessage())) {
                    throw e; // Token 过期：终止本轮
                }
                delFailReason = e.getMessage() != null ? e.getMessage() : "下架失败";
                if (delFailReason.length() > 100) {
                    delFailReason = delFailReason.substring(0, 100);
                }
            }
            Map<String, String> chunkResult;
            if (delFailReason != null) {
                chunkResult = new HashMap<>();
                for (String lid : delChunk) {
                    chunkResult.put(lid, delFailReason);
                }
            } else {
                // 已受理(QUEUED)，按 batchId 回查校验是否真正下架
                Map<String, String> verified = stockXClient.verifyDeleteBatch(delBatchId, delChunk, account,
                        () -> TaskSwitch.isExcelCancelled(accountId, inventoryType, effectiveFetchMode));
                chunkResult = verified != null ? verified : Map.of();
            }
            for (String lid : delChunk) {
                String result = chunkResult.getOrDefault(lid, "下架未确认");
                if ("下架成功".equals(result)) {
                    confirmedDeletes++;
                }
                Long tid = deleteToTaskInfo.get(lid);
                if (tid != null) {
                    updateTaskItemResult(tid, result);
                }
            }
        }
        return confirmedDeletes;
    }

    // ==================== 搜索上架 ====================

    public void fetchModelSearchPrices(StockXAccount account, Long taskId, List<ModelNoSearchExcel> inputRows) {
        String accountName = account.getName();
        String country = StrUtil.isNotBlank(account.getCountry()) ? account.getCountry() : "US";
        Map<String, List<StockXPriceExcel>> searchCache = new LinkedHashMap<>();
        int completed = 0;
        int total = inputRows.size();

        for (ModelNoSearchExcel input : inputRows) {
            if (TaskSwitch.isSearchListCancelled(taskId)) {
                return;
            }
            String modelNo = input != null && input.getModelNo() != null ? input.getModelNo().trim() : null;
            String requestedSize = input != null && input.getSize() != null ? input.getSize().trim() : null;
            TaskItemDO taskItem = new TaskItemDO();
            taskItem.setTaskId(taskId);
            taskItem.setRound(1);
            taskItem.setStyleId(modelNo);
            taskItem.setSize(requestedSize);
            taskItem.setOperateTime(new Date());

            if (StrUtil.isBlank(modelNo) || StrUtil.isBlank(requestedSize)) {
                taskItem.setOperateResult("获取失败-货号和尺码必填");
                taskItemMapper.insert(taskItem);
                updateModelSearchProgress(taskId, ++completed, total, "校验输入");
                continue;
            }

            String cacheKey = modelNo.toUpperCase(Locale.ROOT);
            List<StockXPriceExcel> candidates = searchCache.get(cacheKey);
            if (candidates == null) {
                List<StockXPriceExcel> searchResult = stockXClient.searchExactItemWithPrice(
                        modelNo, "shoes", country, account);
                if (searchResult == null) {
                    throw new RuntimeException("StockX Token已过期或无效，请更新Token");
                }
                candidates = searchResult;
                searchCache.put(cacheKey, candidates);
            }

            StockXPriceExcel matched = findModelSearchVariant(modelNo, requestedSize, candidates);
            if (matched == null) {
                taskItem.setOperateResult("获取失败-未找到对应货号尺码");
                taskItemMapper.insert(taskItem);
                updateModelSearchProgress(taskId, ++completed, total, modelNo + " / " + requestedSize);
                continue;
            }

            taskItem.setTitle(matched.getTitle());
            taskItem.setBrand(matched.getBrand());
            taskItem.setProductId(matched.getId());
            taskItem.setSize(resolveMatchedUsSize(requestedSize, matched));
            taskItem.setEuSize(matched.getEuSize());
            taskItem.setLowestPrice(ShoesUtil.toStockxPriceColumn(matched.getStandardPrice()));
            taskItem.setFlexLowestPrice(ShoesUtil.toStockxPriceColumn(matched.getFlexPrice()));
            if (taskItem.getLowestPrice() == null && taskItem.getFlexLowestPrice() == null) {
                taskItem.setOperateResult("获取成功-暂无最低价");
            } else if (taskItem.getLowestPrice() == null) {
                taskItem.setOperateResult("获取成功-暂无现货最低价");
            } else if (taskItem.getFlexLowestPrice() == null) {
                taskItem.setOperateResult("获取成功-暂无Flex最低价");
            } else {
                taskItem.setOperateResult("获取成功");
            }
            taskItemMapper.insert(taskItem);
            updateModelSearchProgress(taskId, ++completed, total, modelNo + " / " + requestedSize);
        }
    }

    private StockXPriceExcel findModelSearchVariant(String modelNo, String requestedSize,
                                                     List<StockXPriceExcel> candidates) {
        ModelNoSearchExcel resolvedInput = new ModelNoSearchExcel();
        resolvedInput.setModelNo(candidates.stream()
                .map(StockXPriceExcel::getModelNo)
                .filter(StrUtil::isNotBlank)
                .findFirst()
                .orElse(modelNo));
        resolvedInput.setSize(requestedSize);
        Map<String, Set<String>> sizeFilter = ModelNoSearchSizeFilter.build(List.of(resolvedInput));
        return candidates.stream()
                .filter(item -> ModelNoSearchSizeFilter.matches(
                        sizeFilter, item.getModelNo(), item.getUsmSize(), item.getUswSize(), item.getEuSize()))
                .findFirst()
                .orElse(null);
    }

    private String resolveMatchedUsSize(String requestedSize, StockXPriceExcel matched) {
        if (ModelNoSearchSizeFilter.isWomenSize(requestedSize) && StrUtil.isNotBlank(matched.getUswSize())) {
            return requestedSize.trim();
        }
        return StrUtil.blankToDefault(matched.getUsmSize(), requestedSize);
    }

    public void createModelSearchListings(StockXAccount account, Long taskId,
                                          List<ModelSearchListingExcel> inputRows) {
        String accountName = account.getName();
        Set<String> seenVariants = new HashSet<>();
        List<String> processedIds = taskItemMapper.selectProcessedProductIdsByTaskId(taskId);
        Set<String> alreadyProcessed = new HashSet<>(processedIds != null ? processedIds : List.of());
        List<StockXListingCreateItem> pending = new ArrayList<>();
        Map<String, Long> variantToTaskItemId = new HashMap<>();
        int processed = 0;

        for (ModelSearchListingExcel input : inputRows) {
            if (TaskSwitch.isSearchListCancelled(taskId)) {
                return;
            }
            String variantId = input != null && input.getVariantId() != null ? input.getVariantId().trim() : null;
            if (StrUtil.isNotBlank(variantId) && alreadyProcessed.contains(variantId)) {
                updateModelSearchProgress(taskId, ++processed, inputRows.size(), "已处理，跳过: " + variantId);
                continue;
            }
            TaskItemDO taskItem = new TaskItemDO();
            taskItem.setTaskId(taskId);
            taskItem.setRound(1);
            taskItem.setProductId(variantId);
            taskItem.setBrand(input != null ? input.getBrand() : null);
            taskItem.setTitle(input != null ? input.getTitle() : null);
            taskItem.setStyleId(input != null ? input.getModelNo() : null);
            taskItem.setSize(input != null ? input.getUsSize() : null);
            taskItem.setEuSize(input != null ? input.getEuSize() : null);
            taskItem.setLowestPrice(input != null ? input.getStandardLowestPrice() : null);
            taskItem.setFlexLowestPrice(input != null ? input.getFlexLowestPrice() : null);
            taskItem.setTargetPrice(input != null ? input.getTargetPrice() : null);
            taskItem.setCurrentPrice(input != null ? input.getTargetPrice() : null);
            taskItem.setListingQuantity(input != null ? input.getQuantity() : null);
            taskItem.setOperateTime(new Date());

            String invalidReason = validateModelSearchListing(input, variantId, seenVariants);
            if (invalidReason != null) {
                taskItem.setOperateResult("上架失败-" + invalidReason);
                taskItemMapper.insert(taskItem);
                updateModelSearchProgress(taskId, ++processed, inputRows.size(), "校验上架输入");
                continue;
            }

            seenVariants.add(variantId);
            taskItem.setOperateResult("待上架");
            taskItemMapper.insert(taskItem);
            StockXListingCreateItem createItem =
                    new StockXListingCreateItem(variantId, input.getTargetPrice(), input.getQuantity());
            if (wouldExceedModelSearchListingBatch(pending, createItem)) {
                batchCreateSpecifiedListings(taskId, pending, variantToTaskItemId, account);
                pending.clear();
                variantToTaskItemId.clear();
            }
            pending.add(createItem);
            variantToTaskItemId.put(variantId, taskItem.getId());
            processed++;
            updateModelSearchProgress(taskId, processed, inputRows.size(), variantId);
        }
        if (!pending.isEmpty()) {
            batchCreateSpecifiedListings(taskId, pending, variantToTaskItemId, account);
        }
    }

    public void createModelSearchListingsByModel(StockXAccount account, Long taskId,
                                                 List<ModelSearchListingByModelExcel> inputRows) {
        String country = StrUtil.isNotBlank(account.getCountry()) ? account.getCountry() : "US";
        Map<String, List<StockXPriceExcel>> searchCache = new LinkedHashMap<>();
        List<String> processedIds = taskItemMapper.selectProcessedProductIdsByTaskId(taskId);
        Set<String> alreadyProcessed = new HashSet<>(processedIds != null ? processedIds : List.of());
        List<TaskItemDO> pendingTaskItems = taskItemMapper.selectByCondition(
                taskId, null, "待上架", null, null, 0, Integer.MAX_VALUE);
        Map<String, TaskItemDO> pendingTaskItemByVariant = new LinkedHashMap<>();
        if (pendingTaskItems != null) {
            for (TaskItemDO pendingTaskItem : pendingTaskItems) {
                if (pendingTaskItem != null && StrUtil.isNotBlank(pendingTaskItem.getProductId())) {
                    pendingTaskItemByVariant.putIfAbsent(pendingTaskItem.getProductId().trim(), pendingTaskItem);
                }
            }
        }
        Map<String, ModelSearchListingGroup> groups = new LinkedHashMap<>();
        int processed = 0;

        // 先解析完整份 Excel，再按 StockX variantId 合并。不能边读边分批提交，否则同一货号尺码
        // 分散在不同批次时仍会重复上架。尺码别名（如 US 9.5 / EU 43.5）最终也会合并到同一 variant。
        for (ModelSearchListingByModelExcel input : inputRows) {
            if (TaskSwitch.isSearchListCancelled(taskId)) {
                return;
            }
            String modelNo = input != null && input.getModelNo() != null ? input.getModelNo().trim() : null;
            String requestedSize = input != null && input.getSize() != null ? input.getSize().trim() : null;

            String invalidReason = validateModelSearchListingByModel(input, modelNo, requestedSize);
            if (invalidReason != null) {
                TaskItemDO taskItem = buildModelSearchListingTaskItem(taskId, input, modelNo, requestedSize);
                taskItem.setOperateResult("上架失败-" + invalidReason);
                taskItemMapper.insert(taskItem);
                updateModelSearchPreparationProgress(taskId, ++processed, inputRows.size(), "校验上架输入");
                continue;
            }

            String cacheKey = modelNo.toUpperCase(Locale.ROOT);
            List<StockXPriceExcel> candidates = searchCache.get(cacheKey);
            if (candidates == null) {
                candidates = stockXClient.searchExactItemWithPrice(modelNo, "shoes", country, account);
                if (candidates == null) {
                    throw new RuntimeException("StockX Token已过期或无效，请更新Token");
                }
                searchCache.put(cacheKey, candidates);
            }
            StockXPriceExcel matched = findModelSearchVariant(modelNo, requestedSize, candidates);
            if (matched == null || StrUtil.isBlank(matched.getId())) {
                TaskItemDO taskItem = buildModelSearchListingTaskItem(taskId, input, modelNo, requestedSize);
                taskItem.setOperateResult("上架失败-未找到对应货号尺码");
                taskItemMapper.insert(taskItem);
                updateModelSearchPreparationProgress(
                        taskId, ++processed, inputRows.size(), modelNo + " / " + requestedSize);
                continue;
            }

            String variantId = matched.getId().trim();
            if (alreadyProcessed.contains(variantId)) {
                updateModelSearchPreparationProgress(
                        taskId, ++processed, inputRows.size(), "已处理，跳过: " + variantId);
                continue;
            }
            groups.computeIfAbsent(variantId,
                            ignored -> new ModelSearchListingGroup(
                                    matched, modelNo, requestedSize, input.getTargetPrice()))
                    .add(input);
            updateModelSearchPreparationProgress(
                    taskId, ++processed, inputRows.size(), modelNo + " / " + requestedSize);
        }

        List<StockXListingCreateItem> pending = new ArrayList<>();
        Map<String, Long> variantToTaskItemId = new HashMap<>();
        for (Map.Entry<String, ModelSearchListingGroup> entry : groups.entrySet()) {
            if (TaskSwitch.isSearchListCancelled(taskId)) {
                return;
            }
            String variantId = entry.getKey();
            ModelSearchListingGroup group = entry.getValue();
            StockXPriceExcel matched = group.matched();
            String matchedUsSize = resolveMatchedUsSize(group.requestedSize(), matched);
            TaskItemDO taskItem = buildModelSearchListingTaskItem(taskId, null,
                    StrUtil.blankToDefault(matched.getModelNo(), group.modelNo()),
                    matchedUsSize);
            taskItem.setProductId(variantId);
            taskItem.setBrand(matched.getBrand());
            taskItem.setTitle(matched.getTitle());
            taskItem.setStyleId(StrUtil.blankToDefault(matched.getModelNo(), group.modelNo()));
            taskItem.setSize(matchedUsSize);
            taskItem.setEuSize(matched.getEuSize());
            taskItem.setLowestPrice(ShoesUtil.toStockxPriceColumn(matched.getStandardPrice()));
            taskItem.setFlexLowestPrice(ShoesUtil.toStockxPriceColumn(matched.getFlexPrice()));
            taskItem.setTargetPrice(group.targetPrice());
            taskItem.setCurrentPrice(group.targetPrice());

            if (group.totalQuantity() > Integer.MAX_VALUE) {
                taskItem.setOperateResult("上架失败-合并数量超过整数上限");
                taskItemMapper.insert(taskItem);
                continue;
            }
            int mergedQuantity = (int) group.totalQuantity();
            taskItem.setListingQuantity(mergedQuantity);
            if (group.priceConflict()) {
                taskItem.setOperateResult("上架失败-相同货号尺码的上架价格不一致");
                taskItemMapper.insert(taskItem);
                continue;
            }

            taskItem.setOperateResult("待上架");
            TaskItemDO existingPending = pendingTaskItemByVariant.get(variantId);
            if (existingPending != null && existingPending.getId() != null) {
                taskItem.setId(existingPending.getId());
                taskItemMapper.updateById(taskItem);
            } else {
                taskItemMapper.insert(taskItem);
            }
            StockXListingCreateItem createItem =
                    new StockXListingCreateItem(variantId, group.targetPrice(), mergedQuantity);
            if (wouldExceedModelSearchListingBatch(pending, createItem)) {
                batchCreateSpecifiedListings(taskId, pending, variantToTaskItemId, account);
                pending.clear();
                variantToTaskItemId.clear();
            }
            pending.add(createItem);
            variantToTaskItemId.put(variantId, taskItem.getId());
        }
        if (!pending.isEmpty()) {
            batchCreateSpecifiedListings(taskId, pending, variantToTaskItemId, account);
        }
        updateModelSearchProgress(taskId, inputRows.size(), inputRows.size(), "完成");
    }

    private void updateModelSearchPreparationProgress(Long taskId, int current, int total, String detail) {
        JSONObject attrs = new JSONObject(true);
        int progress = total > 0 ? Math.min(current * 100 / total, 99) : 99;
        attrs.put("progress", progress);
        attrs.put("current", current);
        attrs.put("total", total);
        attrs.put("processed", current);
        attrs.put("detail", detail);
        taskMapper.updateTaskAttributes(taskId, attrs.toJSONString());
    }

    private TaskItemDO buildModelSearchListingTaskItem(Long taskId, ModelSearchListingByModelExcel input,
                                                       String modelNo, String requestedSize) {
        TaskItemDO taskItem = new TaskItemDO();
        taskItem.setTaskId(taskId);
        taskItem.setRound(1);
        taskItem.setStyleId(modelNo);
        taskItem.setSize(requestedSize);
        taskItem.setTargetPrice(input != null ? input.getTargetPrice() : null);
        taskItem.setCurrentPrice(input != null ? input.getTargetPrice() : null);
        taskItem.setListingQuantity(input != null ? input.getQuantity() : null);
        taskItem.setOperateTime(new Date());
        return taskItem;
    }

    private static final class ModelSearchListingGroup {
        private final StockXPriceExcel matched;
        private final String modelNo;
        private final String requestedSize;
        private final BigDecimal targetPrice;
        private long totalQuantity;
        private boolean priceConflict;

        private ModelSearchListingGroup(StockXPriceExcel matched, String modelNo,
                                        String requestedSize, BigDecimal targetPrice) {
            this.matched = matched;
            this.modelNo = modelNo;
            this.requestedSize = requestedSize;
            this.targetPrice = targetPrice;
        }

        private void add(ModelSearchListingByModelExcel input) {
            totalQuantity += input.getQuantity();
            if (targetPrice.compareTo(input.getTargetPrice()) != 0) {
                priceConflict = true;
            }
        }

        private StockXPriceExcel matched() {
            return matched;
        }

        private String modelNo() {
            return modelNo;
        }

        private String requestedSize() {
            return requestedSize;
        }

        private BigDecimal targetPrice() {
            return targetPrice;
        }

        private long totalQuantity() {
            return totalQuantity;
        }

        private boolean priceConflict() {
            return priceConflict;
        }
    }

    private String validateModelSearchListingByModel(ModelSearchListingByModelExcel input,
                                                     String modelNo, String requestedSize) {
        if (StrUtil.isBlank(modelNo)) {
            return "货号必填";
        }
        if (StrUtil.isBlank(requestedSize)) {
            return "尺码必填";
        }
        if (input.getTargetPrice() == null || input.getTargetPrice().compareTo(BigDecimal.ZERO) <= 0) {
            return "上架价格必须大于0";
        }
        if (input.getQuantity() == null || input.getQuantity() <= 0) {
            return "数量必须为正整数";
        }
        return null;
    }

    private String validateModelSearchListing(ModelSearchListingExcel input, String variantId,
                                              Set<String> seenVariants) {
        if (StrUtil.isBlank(variantId)) {
            return "variantId必填";
        }
        if (seenVariants.contains(variantId)) {
            return "variantId重复";
        }
        if (input.getTargetPrice() == null || input.getTargetPrice().compareTo(BigDecimal.ZERO) <= 0) {
            return "目标上架价必须大于0";
        }
        if (input.getQuantity() == null || input.getQuantity() <= 0) {
            return "上架数量必须为正整数";
        }
        return null;
    }

    private boolean wouldExceedModelSearchListingBatch(List<StockXListingCreateItem> pending,
                                                       StockXListingCreateItem next) {
        if (pending.isEmpty()) {
            return false;
        }
        long pendingQuantity = pending.stream()
                .mapToLong(StockXListingCreateItem::quantity)
                .sum();
        return pending.size() >= MODEL_SEARCH_LISTING_BATCH_SIZE
                || pendingQuantity + next.quantity() > MODEL_SEARCH_LISTING_BATCH_QUANTITY_LIMIT;
    }

    private void batchCreateSpecifiedListings(Long taskId, List<StockXListingCreateItem> items,
                                              Map<String, Long> variantToTaskItemId,
                                              StockXAccount account) {
        List<StockXListingCreateItem> createItems = excludeAlreadyActiveListings(
                items, variantToTaskItemId, account);
        if (createItems.isEmpty()) {
            return;
        }
        String batchId;
        try {
            batchId = stockXClient.createListingsWithQuantity(createItems, account);
        } catch (StockXRateLimitException | TaskCancelledException e) {
            throw e;
        } catch (RuntimeException e) {
            if ("TOKEN_EXPIRED".equals(e.getMessage())) {
                throw e;
            }
            if (isAmbiguousListingCreateFailure(e)) {
                List<String> variants = createItems.stream().map(StockXListingCreateItem::variantId).toList();
                log.warn("[{}] StockX asks子图暂不可用，上架结果未知，转入异步对账, taskId:{}, variants:{}",
                        account.getName(), taskId, variants.size());
                markCreatePendingAndVerify("asks-subgraph-unknown", taskId, account,
                        variants, variantToTaskItemId);
                return;
            }
            String reason = StrUtil.blankToDefault(e.getMessage(), "上架失败");
            if (reason.length() > 100) {
                reason = reason.substring(0, 100);
            }
            for (StockXListingCreateItem item : createItems) {
                updateTaskItemResult(variantToTaskItemId.get(item.variantId()), reason);
            }
            return;
        }

        List<String> variants = createItems.stream().map(StockXListingCreateItem::variantId).toList();
        markCreatePendingAndVerify(batchId, taskId, account, variants, variantToTaskItemId);
    }

    /**
     * 重跑历史任务前先按 variant 查询当前真实挂单；已经 ACTIVE 的条目直接复用，避免重复创建或叠加数量。
     * 查询失败时保持原行为继续提交，避免只读接口偶发故障阻断正常上架。
     */
    private List<StockXListingCreateItem> excludeAlreadyActiveListings(
            List<StockXListingCreateItem> items, Map<String, Long> variantToTaskItemId,
            StockXAccount account) {
        List<StockXListingCreateItem> candidates = new ArrayList<>(items);
        List<String> variantIds = candidates.stream().map(StockXListingCreateItem::variantId).toList();
        Map<String, JSONObject> states = stockXClient.verifyListingsByVariantIds(variantIds, account);
        if (states == null || states.isEmpty()) {
            return candidates;
        }
        int activeCount = 0;
        Iterator<StockXListingCreateItem> iterator = candidates.iterator();
        while (iterator.hasNext()) {
            StockXListingCreateItem item = iterator.next();
            if (!isListingActive(states.get(item.variantId()))) {
                continue;
            }
            updateTaskItemResult(variantToTaskItemId.get(item.variantId()), "已上架");
            iterator.remove();
            activeCount++;
        }
        if (activeCount > 0) {
            log.info("[{}] 搜索上架提交前跳过已在架variant: {}, 待创建: {}",
                    account.getName(), activeCount, candidates.size());
        }
        return candidates;
    }

    /** 复用任务上架与异步结果校验链路，供补单等任务提交已校验的上架项。 */
    public void submitTaskListings(Long taskId, List<StockXListingCreateItem> items,
                                   Map<String, Long> variantToTaskItemId,
                                   StockXAccount account) {
        batchCreateSpecifiedListings(taskId, items, variantToTaskItemId, account);
    }

    private void updateModelSearchProgress(Long taskId, int current, int total, String detail) {
        JSONObject attrs = new JSONObject(true);
        attrs.put("progress", total > 0 ? Math.min(current * 100 / total, 100) : 100);
        attrs.put("current", current);
        attrs.put("total", total);
        attrs.put("processed", current);
        attrs.put("detail", detail);
        taskMapper.updateTaskAttributes(taskId, attrs.toJSONString());
    }

    public boolean searchAndList(StockXAccount account, Long taskId, String keywords, String sorts,
                                 int pageCount, String searchType, int maxListCount, boolean modelNoSearch) {
        return searchAndList(account, taskId, keywords, sorts, pageCount, searchType,
                maxListCount, modelNoSearch, Map.of());
    }

    public boolean searchAndList(StockXAccount account, Long taskId, String keywords, String sorts,
                                 int pageCount, String searchType, int maxListCount, boolean modelNoSearch,
                                 Map<String, Set<String>> modelNoSizeFilters) {
        String accountName = account.getName();
        String country = account.getCountry() != null ? account.getCountry() : "US";
        int minExpectProfit = account.getMinProfit();

        // 计算预估总步数（关键词数 × 排序数 × 页数）
        String[] keywordArr = keywords.split("\n");
        String[] sortArr = modelNoSearch ? new String[]{"featured"} : sorts.split(",");
        int effectivePageCount = modelNoSearch ? 1 : pageCount;
        long validKeywords = Arrays.stream(keywordArr).map(String::trim).filter(s -> !s.isEmpty()).count();
        long validSorts = Arrays.stream(sortArr).map(String::trim).filter(s -> !s.isEmpty()).count();
        int totalSteps = (int) (validKeywords * validSorts * effectivePageCount);
        int currentStep = 0;

        List<String> previousProductIds = taskItemMapper.selectProcessedProductIdsByTaskId(taskId);
        Set<String> processedVariantIds = new HashSet<>(previousProductIds != null ? previousProductIds : List.of());
        Long previousSubmitted = taskItemMapper.countSubmittedListingsByTaskId(taskId);
        int totalListed = previousSubmitted != null
                ? (int) Math.min(previousSubmitted, Integer.MAX_VALUE) : 0;
        int totalProcessed = processedVariantIds.size();
        if (maxListCount > 0 && totalListed >= maxListCount) {
            updateSearchProgress(taskId, 100, totalSteps, totalSteps, totalListed, totalProcessed,
                    (int) validKeywords, (int) validKeywords, "已达到上架上限(" + maxListCount + "条)");
            return true;
        }

        // 1. 构建已在售 variantId 集合（去重用）
        Set<String> existingVariantIds = new HashSet<>();
        updateSearchProgress(taskId, 0, totalSteps, currentStep, totalListed, totalProcessed,
                0, (int) validKeywords, "正在收集已在售商品...");
        log.info("[{}] 搜索上架：开始收集已在售商品...", accountName);
        int page = 1;
        boolean hasMore = true;
        while (hasMore) {
            if (TaskSwitch.isSearchListCancelled(taskId)) return false;
            JSONObject result = stockXClient.querySellingItemsByInventoryType("STANDARD", page, account);
            if (result == null) break;
            if (result.getBooleanValue("_unauthorized")) {
                throw new RuntimeException("StockX Token已过期或无效，请更新Token");
            }
            com.alibaba.fastjson.JSONArray itemsArr = result.getJSONArray("items");
            if (itemsArr == null || itemsArr.isEmpty()) break;
            List<JSONObject> items = itemsArr.toJavaList(JSONObject.class);
            for (JSONObject item : items) {
                String variantId = item.getString("variantId");
                if (variantId != null) existingVariantIds.add(variantId);
            }
            hasMore = result.getBooleanValue("hasMore");
            page++;
        }
        log.info("[{}] 搜索上架：已在售商品{}条", accountName, existingVariantIds.size());

        // 2. 搜索并处理
        int keywordIdx = 0;
        List<Pair<String, Integer>> toList = new ArrayList<>();
        Map<String, Long> variantToTaskItemId = new HashMap<>();
        boolean reachedLimit = false;

        for (String keyword : keywordArr) {
            keyword = keyword.trim();
            if (keyword.isEmpty()) continue;
            keywordIdx++;
            if (TaskSwitch.isSearchListCancelled(taskId)) break;

            for (String sort : sortArr) {
                sort = sort.trim();
                if (sort.isEmpty()) continue;

                for (int pageIdx = 1; pageIdx <= effectivePageCount; pageIdx++) {
                    if (TaskSwitch.isSearchListCancelled(taskId)) break;
                    currentStep++;
                    int progress = totalSteps > 0 ? Math.min(currentStep * 100 / totalSteps, 99) : 0;
                    String detail = modelNoSearch
                            ? STR."货号: \{keyword} | 精确搜索"
                            : STR."关键词: \{keyword} | 排序: \{sort} | 页码: \{pageIdx}/\{effectivePageCount}";
                    updateSearchProgress(taskId, progress, totalSteps, currentStep, totalListed, totalProcessed, keywordIdx, (int) validKeywords, detail);

                    Pair<Integer, List<StockXPriceExcel>> searchResult;
                    if (modelNoSearch) {
                        List<StockXPriceExcel> exactItems = stockXClient.searchExactItemWithPrice(
                                keyword, searchType, country, account);
                        searchResult = exactItems != null ? Pair.of(1, exactItems) : null;
                    } else {
                        searchResult = stockXClient.searchItemWithPrice(
                                keyword, pageIdx, sort, searchType, country, account);
                    }
                    if (searchResult == null) {
                        throw new RuntimeException("StockX Token已过期或无效，请更新Token");
                    }

                    List<StockXPriceExcel> items = searchResult.getValue();
                    if (items == null || items.isEmpty()) break;

                    // 批量预加载得物价格
                    Set<String> modelNos = items.stream()
                            .map(StockXPriceExcel::getModelNo)
                            .filter(m -> m != null && !m.isEmpty())
                            .collect(Collectors.toSet());
                    if (!modelNos.isEmpty()) {
                        priceManager.batchLoadPrices(modelNos);
                    }

                    for (StockXPriceExcel item : items) {
                        if (TaskSwitch.isSearchListCancelled(taskId)) break;

                        String variantId = item.getId();
                        if (variantId == null || processedVariantIds.contains(variantId)) continue;
                        processedVariantIds.add(variantId);
                        totalProcessed++;

                        String modelNo = item.getModelNo();
                        String euSize = item.getEuSize();
                        if (modelNoSearch && !ModelNoSearchSizeFilter.matches(
                                modelNoSizeFilters, modelNo, item.getUsmSize(), item.getUswSize(), euSize)) {
                            continue;
                        }
                        Integer lowestAsk = ShoesUtil.normalizeStockxPrice(item.getPrice());

                        // 插入 TaskItemDO
                        TaskItemDO taskItemDO = new TaskItemDO();
                        taskItemDO.setTaskId(taskId);
                        taskItemDO.setRound(1);
                        taskItemDO.setTitle(item.getTitle());
                        taskItemDO.setBrand(item.getBrand());
                        taskItemDO.setProductId(variantId);
                        taskItemDO.setStyleId(modelNo);
                        taskItemDO.setSize(item.getUsmSize());
                        taskItemDO.setEuSize(euSize);
                        taskItemDO.setLowestPrice(ShoesUtil.toStockxPriceColumn(lowestAsk));
                        taskItemDO.setOperateTime(new Date());

                        // 跳过无价格
                        if (lowestAsk == null || lowestAsk <= 1) {
                            taskItemDO.setOperateResult("跳过-无最低价");
                            taskItemMapper.insert(taskItemDO);
                            continue;
                        }

                        // 已在售检查
                        if (existingVariantIds.contains(variantId)) {
                            taskItemDO.setCurrentPrice(BigDecimal.valueOf(lowestAsk));
                            taskItemDO.setOperateResult("跳过-已在售");
                            taskItemMapper.insert(taskItemDO);
                            continue;
                        }

                        // 禁爬/不比价检查
                        if (ShoesContext.isFlawsModel(modelNo, euSize)) {
                            taskItemDO.setOperateResult("跳过-禁爬货号");
                            taskItemMapper.insert(taskItemDO);
                            continue;
                        }
                        if (ShoesContext.isNotCompareModel(modelNo, euSize)) {
                            taskItemDO.setOperateResult("跳过-不比价货号");
                            taskItemMapper.insert(taskItemDO);
                            continue;
                        }

                        // 得物价格
                        Integer poisonPrice;
                        try {
                            poisonPrice = priceManager.getPoisonPriceOrThrow(modelNo, euSize);
                        } catch (PoisonPriceUnavailableException e) {
                            taskItemDO.setOperateResult("跳过-得物查价失败");
                            taskItemMapper.insert(taskItemDO);
                            continue;
                        }
                        if (poisonPrice == null) {
                            taskItemDO.setOperateResult("跳过-得物无价");
                            taskItemMapper.insert(taskItemDO);
                            continue;
                        }

                        int listPrice = lowestAsk - 1;
                        taskItemDO.setCurrentPrice(BigDecimal.valueOf(listPrice));
                        taskItemDO.setPoisonPrice(BigDecimal.valueOf(poisonPrice));
                        taskItemDO.setPoison35Price(BigDecimal.valueOf(poisonPrice));

                        double profit = ShoesUtil.getStockxEarn(poisonPrice, listPrice, account);
                        double profitRate = poisonPrice > 0 ? profit / poisonPrice : 0;
                        taskItemDO.setProfit35(BigDecimal.valueOf(profit).setScale(2, RoundingMode.HALF_UP));
                        taskItemDO.setProfitRate35(BigDecimal.valueOf(profitRate).setScale(4, RoundingMode.HALF_UP));

                        boolean profitable = ShoesUtil.canStockxEarn(poisonPrice, listPrice, minExpectProfit, account);
                        if (!profitable) {
                            taskItemDO.setOperateResult("跳过-不盈利");
                            taskItemMapper.insert(taskItemDO);
                            continue;
                        }

                        taskItemDO.setOperateResult("待上架");
                        taskItemMapper.insert(taskItemDO);
                        toList.add(Pair.of(variantId, listPrice));
                        variantToTaskItemId.put(variantId, taskItemDO.getId());
                        existingVariantIds.add(variantId);
                        totalListed++;

                        if (maxListCount > 0 && totalListed >= maxListCount) {
                            batchCreateListings(taskId, toList, variantToTaskItemId, account);
                            toList.clear();
                            variantToTaskItemId.clear();
                            reachedLimit = true;
                            log.info("[{}] 搜索上架达到上限({}/{}条)，停止搜索", accountName, totalListed, maxListCount);
                            break;
                        }

                        if (toList.size() >= 50) {
                            batchCreateListings(taskId, toList, variantToTaskItemId, account);
                            toList.clear();
                            variantToTaskItemId.clear();
                        }
                    }

                    if (reachedLimit) break;
                    int totalPages = searchResult.getKey();
                    if (pageIdx >= totalPages) break;
                }
                if (reachedLimit) break;
            }
            if (reachedLimit) break;
        }

        // 3. 处理剩余待上架
        if (!toList.isEmpty()) {
            batchCreateListings(taskId, toList, variantToTaskItemId, account);
        }

        if (reachedLimit) {
            String detail = STR."达到上架上限(\{maxListCount}条)";
            int progress = totalSteps > 0 ? Math.min(currentStep * 100 / totalSteps, 99) : 0;
            updateSearchProgress(taskId, progress, totalSteps, currentStep, totalListed, totalProcessed, keywordIdx, (int) validKeywords, detail);
        } else {
            updateSearchProgress(taskId, 100, totalSteps, currentStep, totalListed, totalProcessed, keywordIdx, (int) validKeywords, "完成");
        }

        log.info("[{}] 搜索上架完成，共处理{}条，上架{}条", accountName, totalProcessed, totalListed);
        return reachedLimit;
    }

    private void updateSearchProgress(Long taskId, int progress, int totalSteps, int currentStep, int listed,
                                      int processed, int keywordIdx, int keywordTotal, String detail) {
        if (taskId == null) return;
        JSONObject attrs = new JSONObject();
        attrs.put("progress", progress);     // 步数百分比(保留兼容)
        attrs.put("total", totalSteps);
        attrs.put("current", currentStep);
        attrs.put("listed", listed);         // 已上架数
        attrs.put("processed", processed);   // 已处理(搜索到并判断过)的商品数
        attrs.put("keywordIdx", keywordIdx); // 当前进行到第几个关键词
        attrs.put("keywordTotal", keywordTotal);
        attrs.put("detail", detail);
        taskMapper.updateTaskAttributes(taskId, attrs.toJSONString());
    }

    private void batchCreateListings(Long taskId, List<Pair<String, Integer>> items,
                                     Map<String, Long> variantToTaskItemId,
                                     StockXAccount account) {
        String batchId;
        try {
            batchId = stockXClient.createListingV2(items, account);
        } catch (StockXRateLimitException | TaskCancelledException e) {
            throw e; // 限流冷却耗尽 / 取消：交给 runner 处理
        } catch (RuntimeException e) {
            if ("TOKEN_EXPIRED".equals(e.getMessage())) {
                throw e; // Token 过期：终止任务
            }
            if (isAmbiguousListingCreateFailure(e)) {
                List<String> variants = items.stream().map(Pair::getKey).toList();
                log.warn("[{}] StockX asks子图暂不可用，上架结果未知，转入异步对账, taskId:{}, variants:{}",
                        account.getName(), taskId, variants.size());
                markCreatePendingAndVerify("asks-subgraph-unknown", taskId, account,
                        variants, variantToTaskItemId);
                return;
            }
            String reason = e.getMessage() != null ? e.getMessage() : "上架失败";
            if (reason.length() > 100) {
                reason = reason.substring(0, 100);
            }
            for (Pair<String, Integer> item : items) {
                Long taskItemId = variantToTaskItemId.get(item.getKey());
                if (taskItemId != null) {
                    updateTaskItemResult(taskItemId, reason);
                }
            }
            log.error("[{}] 批量上架失败, 共{}条, 原因:{}", account.getName(), items.size(), reason);
            return;
        }
        // 提交成功(QUEUED)：先把这批全部标"上架处理中"，再丢给后台线程异步按 variantID 回查回填，
        // 主任务不阻塞、继续往下搜索上架。(不再等 REST 批次完成——GraphQL 的 batchId 在官方 REST 查不到、永远 timeout)
        List<String> variants = items.stream().map(Pair::getKey).toList();
        markCreatePendingAndVerify(batchId, taskId, account, variants, variantToTaskItemId);
    }

    private static boolean isAmbiguousListingCreateFailure(RuntimeException error) {
        return error != null && StrUtil.containsIgnoreCase(error.getMessage(), ASKS_SUBGRAPH_FETCH_FAILURE);
    }

    private void markCreatePendingAndVerify(String verificationRef, Long taskId, StockXAccount account,
                                            List<String> variants, Map<String, Long> variantToTaskItemId) {
        List<String> variantsSnapshot = variants.stream()
                .filter(StrUtil::isNotBlank)
                .filter(variantId -> variantToTaskItemId.get(variantId) != null)
                .toList();
        if (variantsSnapshot.isEmpty()) {
            return;
        }
        Map<String, Long> idSnapshot = new HashMap<>();
        for (String variantId : variantsSnapshot) {
            Long taskItemId = variantToTaskItemId.get(variantId);
            idSnapshot.put(variantId, taskItemId);
            updateTaskItemResult(taskItemId, "上架处理中");
        }
        listingVerifyExecutor.submit(() -> {
            try {
                verifyCreateBatchAsync(verificationRef, taskId, account, variantsSnapshot, idSnapshot);
            } catch (Exception e) {
                log.error("[{}] 异步上架校验异常, ref:{}", account.getName(), verificationRef, e);
            }
        });
    }

    /**
     * 后台异步校验上架结果（按 variantID 查当前挂单，不再按 batchId 过滤）。运行在 listingVerifyExecutor 线程上，不阻塞主任务。
     * <p>已实测：SellerListings(batchId) 是临时视图、异步落地慢且会随时间衰减，按 batchId 会把"还没落地"
     * 误判成失败（曾出现已 ACTIVE 的 listing 被标"上架失败"）；按 variantID 查的是该 variant 的真实挂单。
     * <p>分类：synced/ACTIVE→已上架；node 带 errorCode→上架失败:原因；查询失败或暂未落地→保持"上架处理中"（不误判失败）。
     */
    void verifyCreateBatchAsync(String batchId, Long taskId, StockXAccount account,
                                List<String> expectVariants, Map<String, Long> variantToTaskItemId) {
        if (TaskSwitch.isSearchVerificationCancelled(taskId)) {
            return;
        }
        Map<String, JSONObject> byVariant = new HashMap<>();
        boolean everRead = false;
        for (int attempt = 1; attempt <= CREATE_VERIFY_MAX_ATTEMPTS; attempt++) {
            if (TaskSwitch.isSearchVerificationCancelled(taskId)) {
                return;
            }
            Map<String, JSONObject> states = stockXClient.verifyListingsByVariantIds(expectVariants, account);
            if (states != null) {
                everRead = true;
                byVariant = states;
            }
            // 全部已落定（已生效 或 带 errorCode 的真失败）即可提前结束等待
            boolean allResolved = everRead;
            for (String v : expectVariants) {
                if (!isListingResolved(byVariant.get(v))) {
                    allResolved = false;
                    break;
                }
            }
            if (allResolved || attempt == CREATE_VERIFY_MAX_ATTEMPTS) {
                break;
            }
            long waited = 0;
            while (waited < CREATE_VERIFY_DELAY_MS) {
                if (TaskSwitch.isSearchVerificationCancelled(taskId)) {
                    return;
                }
                try {
                    long sleepMs = Math.min(500, CREATE_VERIFY_DELAY_MS - waited);
                    Thread.sleep(sleepMs);
                    waited += sleepMs;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }

        if (TaskSwitch.isSearchVerificationCancelled(taskId)) {
            return;
        }

        int ok = 0, fail = 0, pending = 0;
        for (String variantId : expectVariants) {
            if (TaskSwitch.isSearchVerificationCancelled(taskId)) {
                return;
            }
            Long taskItemId = variantToTaskItemId.get(variantId);
            if (taskItemId == null) {
                continue;
            }
            String r = everRead ? resolveListingResult(byVariant.get(variantId)) : null;
            if (r == null) {
                r = "上架处理中"; // 查询失败 / 暂未落地：不误判失败，保持处理中(后台对账会继续重查)
                pending++;
            } else if ("已上架".equals(r)) {
                ok++;
            } else {
                fail++;
            }
            updateTaskItemResult(taskItemId, r);
        }
        log.info("[{}] 异步上架校验完成{}条, batchId:{}, 已上架:{}, 失败:{}, 处理中:{}",
                account.getName(), expectVariants.size(), batchId, ok, fail, pending);
    }

    /**
     * listing 是否真的在架。只认 status==ACTIVE。
     * <p>不能用 synced==true 判活——已实测 DELETED / INACTIVE / CANCELED 的挂单 synced 同样是 true；
     * synced 只表示"无挂起操作、已落定"，与死活正交。用 synced 判活会把死挂单误判成"已上架"
     * （曾实测：某 variant 零活跃挂单、仅剩历史死挂单，却被判"已上架"的假阳性）。
     */
    private boolean isListingActive(JSONObject node) {
        return node != null && "ACTIVE".equalsIgnoreCase(node.getString("status"));
    }

    /** listing 已落定（已生效 或 带 errorCode 的真失败），可结束等待 */
    private boolean isListingResolved(JSONObject node) {
        if (node == null) {
            return false;
        }
        if (isListingActive(node)) {
            return true;
        }
        JSONObject lastOp = node.getJSONObject("lastOperation");
        return lastOp != null && lastOp.getString("errorCode") != null;
    }

    /**
     * 根据挂单 node 判定终态结果：已上架 / 上架失败:原因。
     * 返回 null = 未落定(node 为空或还在同步、无错误码)，调用方应保持"上架处理中"等待下次重查。
     */
    private String resolveListingResult(JSONObject node) {
        if (node == null) {
            return null;
        }
        if (isListingActive(node)) {
            return "已上架";
        }
        JSONObject lastOp = node.getJSONObject("lastOperation");
        String errCode = lastOp != null ? lastOp.getString("errorCode") : null;
        if (errCode != null) {
            String msg = lastOp.getString("displayMessage");
            return "上架失败:" + (StrUtil.isNotBlank(msg) ? msg : errCode);
        }
        return null;
    }

    /** 对账：只重查结果不确定且超过该时长的条目(给同步内联校验留出时间) */
    private static final long RECONCILE_MIN_AGE_MS = 3 * 60 * 1000;
    /** "上架处理中" 超过该时长仍查不到挂单，判为终态失败，避免永远卡处理中 */
    private static final long RECONCILE_TIMEOUT_MS = 30 * 60 * 1000;
    private static final int RECONCILE_BATCH_LIMIT = 500;

    /**
     * 对账"上架处理中"及历史 asks 子图异常：按 variantID 重查当前挂单，回填 已上架/上架失败:原因；超过 {@link #RECONCILE_TIMEOUT_MS}
     * 仍查不到挂单则判终态失败，避免永远卡处理中。<b>只读不重发</b>，无限流螺旋风险；
     * 同时补掉"进程重启导致后台异步校验丢失、条目永久卡处理中"的缺口。由 PriceScheduler 定时调用。
     */
    public void reconcilePendingListings() {
        long now = System.currentTimeMillis();
        Date ageCutoff = new Date(now - RECONCILE_MIN_AGE_MS);
        // 两个分支都落在 idx_result_operate_time 的范围扫描上：历史 asks 子图异常只会以"上架失败"开头写入，
        // 先用前缀收窄再做包含匹配，避免对整张 task_item 做 '%...%' 全表扫描。
        List<TaskItemDO> pending = taskItemMapper.selectList(new QueryWrapper<TaskItemDO>()
                .and(query -> query.eq("operate_result", "上架处理中")
                        .or(legacy -> legacy.likeRight("operate_result", "上架失败")
                                .like("operate_result", ASKS_SUBGRAPH_FETCH_FAILURE)))
                .lt("operate_time", ageCutoff)
                .orderByAsc("operate_time")
                .last("LIMIT " + RECONCILE_BATCH_LIMIT));
        if (pending.isEmpty()) {
            return;
        }
        // taskId -> accountName
        Set<Long> taskIds = pending.stream().map(TaskItemDO::getTaskId).filter(Objects::nonNull).collect(Collectors.toSet());
        Map<Long, String> taskAccount = new HashMap<>();
        if (!taskIds.isEmpty()) {
            for (TaskDO t : taskMapper.selectBatchIds(taskIds)) {
                taskAccount.put(t.getId(), t.getAccountName());
            }
        }
        // 按账号分组(校验读走账号级 1qps 限流)
        Map<String, List<TaskItemDO>> byAccount = new HashMap<>();
        for (TaskItemDO it : pending) {
            String acc = taskAccount.get(it.getTaskId());
            if (acc != null && it.getProductId() != null) {
                byAccount.computeIfAbsent(acc, k -> new ArrayList<>()).add(it);
            }
        }
        int total = 0, done = 0, failed = 0, timeout = 0;
        for (Map.Entry<String, List<TaskItemDO>> e : byAccount.entrySet()) {
            StockXAccount account = StockXConfig.getAccount(e.getKey());
            if (account == null) {
                continue;
            }
            List<TaskItemDO> items = e.getValue();
            for (int i = 0; i < items.size(); i += 100) {
                List<TaskItemDO> chunk = items.subList(i, Math.min(i + 100, items.size()));
                List<String> variantIds = chunk.stream().map(TaskItemDO::getProductId).collect(Collectors.toList());
                Map<String, JSONObject> states = stockXClient.verifyListingsByVariantIds(variantIds, account);
                if (states == null) {
                    continue; // 查询失败，本轮跳过，下轮再试
                }
                for (TaskItemDO it : chunk) {
                    total++;
                    String r = resolveListingResult(states.get(it.getProductId()));
                    if (r != null) {
                        updateTaskItemResult(it.getId(), r);
                        if ("已上架".equals(r)) done++; else failed++;
                    } else if (it.getOperateTime() != null && it.getOperateTime().getTime() < now - RECONCILE_TIMEOUT_MS) {
                        updateTaskItemResult(it.getId(), "上架失败:超时未确认生成挂单");
                        timeout++;
                    }
                    // 否则保持"上架处理中"(不改 operate_time，保留 age 计时)，下轮再查
                }
            }
        }
        if (total > 0) {
            log.info("上架对账完成: 扫描{}, 已上架{}, 失败{}, 超时判失败{}", total, done, failed, timeout);
        }
    }

    /** 压价对账：需要重查的中间态(内联校验10s窗口没确认到的) */
    private static final List<String> PRICE_DOWN_PENDING_RESULTS = List.of("压价未确认", "压价未同步", "压价已提交", "压价价格未生效");

    /**
     * 对账"压价未确认/未同步/已提交"：内联校验只轮询约10s，StockX 的 batchId 视图异步落地慢且会衰减，
     * 大批次里常有条目在窗口内还没进视图(未确认)或还没 synced(未同步)——其实几秒后就压成了，
     * 但这些是终态、没有任何机制回头补确认，会持续堆积。这里按 listingId 重查当前挂单真实状态回填：
     * status==ACTIVE 且 synced → 压价成功；带 errorCode → 压价失败；超过 {@link #RECONCILE_TIMEOUT_MS}
     * 仍确认不到 → 判超时失败，避免永远卡中间态。<b>只读不重发</b>，无限流螺旋；同时补进程重启丢失校验的缺口。
     * 由 PriceScheduler 定时调用。
     */
    public void reconcilePendingPriceDown() {
        long now = System.currentTimeMillis();
        Date ageCutoff = new Date(now - RECONCILE_MIN_AGE_MS);
        List<TaskItemDO> pending = taskItemMapper.selectList(new QueryWrapper<TaskItemDO>()
                .in("operate_result", PRICE_DOWN_PENDING_RESULTS)
                .lt("operate_time", ageCutoff)
                .orderByAsc("operate_time")
                .last("LIMIT " + RECONCILE_BATCH_LIMIT));
        if (pending.isEmpty()) {
            return;
        }
        Set<Long> taskIds = pending.stream().map(TaskItemDO::getTaskId).filter(Objects::nonNull).collect(Collectors.toSet());
        Map<Long, String> taskAccount = new HashMap<>();
        if (!taskIds.isEmpty()) {
            for (TaskDO t : taskMapper.selectBatchIds(taskIds)) {
                taskAccount.put(t.getId(), t.getAccountName());
            }
        }
        Map<String, List<TaskItemDO>> byAccount = new HashMap<>();
        for (TaskItemDO it : pending) {
            String acc = taskAccount.get(it.getTaskId());
            if (acc != null && it.getListingId() != null) {
                byAccount.computeIfAbsent(acc, k -> new ArrayList<>()).add(it);
            }
        }
        int total = 0, done = 0, failed = 0, timeout = 0;
        for (Map.Entry<String, List<TaskItemDO>> e : byAccount.entrySet()) {
            StockXAccount account = StockXConfig.getAccount(e.getKey());
            if (account == null) {
                continue;
            }
            List<TaskItemDO> items = e.getValue();
            for (int i = 0; i < items.size(); i += 100) {
                List<TaskItemDO> chunk = items.subList(i, Math.min(i + 100, items.size()));
                List<String> listingIds = chunk.stream().map(TaskItemDO::getListingId).collect(Collectors.toList());
                Map<String, JSONObject> states = stockXClient.verifyListingsByListingIds(listingIds, account);
                if (states == null) {
                    continue; // 查询失败，本轮跳过，下轮再试
                }
                for (TaskItemDO it : chunk) {
                    total++;
                    JSONObject node = states.get(it.getListingId());
                    Integer tgt = it.getTargetPrice() != null ? it.getTargetPrice().intValue() : null;
                    String r = resolvePriceDownResult(node, tgt);
                    if (r != null) {
                        updateTaskItemResult(it.getId(), r);
                        if (r.startsWith("压价成功")) done++; else failed++;
                    } else if (it.getOperateTime() != null && it.getOperateTime().getTime() < now - RECONCILE_TIMEOUT_MS) {
                        // 超时仍未落定：区分"从没 synced"和"synced 但价没到位"，便于事后排因
                        String reason;
                        if (node != null && Boolean.TRUE.equals(node.getBoolean("synced"))) {
                            reason = "压价失败:超时未生效(实际$" + node.getInteger("amount") + ")";
                        } else {
                            reason = "压价失败:超时未确认同步";
                        }
                        updateTaskItemResult(it.getId(), reason);
                        timeout++;
                    }
                    // 否则保持中间态(不改 operate_time，保留 age 计时)，下轮再查
                }
            }
        }
        if (total > 0) {
            log.info("压价对账完成: 扫描{}, 压价成功{}, 失败{}, 超时判失败{}", total, done, failed, timeout);
        }
    }

    /**
     * 压价终态判定：压价成功 / 压价失败:原因 / null(未落定，调用方保持中间态或按超时处理)。
     * 与上架一致——只认 status==ACTIVE，不用 synced 判活(死挂单 synced 也是 true)。
     * <b>成功必须 amount==target</b>：synced 只代表挂单与市场同步，不代表我们的新报价已应用
     * (在售挂单更新后仍是 synced 但停在旧价)，若只按 synced 判成功，真没生效的会被误判成功。
     * synced 但价没到位时返回 null(继续 pending)，由调用方的超时分支兜底判失败。
     *
     * @param target 本条压价的目标价(来自 TaskItemDO.targetPrice)；为 null 时无从比对，退回按 synced 判成功
     */
    private String resolvePriceDownResult(JSONObject node, Integer target) {
        if (node == null) {
            return null;
        }
        JSONObject lastOp = node.getJSONObject("lastOperation");
        String errCode = lastOp != null ? lastOp.getString("errorCode") : null;
        if (errCode != null) {
            String msg = lastOp.getString("displayMessage");
            return "压价失败:" + (StrUtil.isNotBlank(msg) ? msg : errCode);
        }
        if (!"ACTIVE".equalsIgnoreCase(node.getString("status")) || !Boolean.TRUE.equals(node.getBoolean("synced"))) {
            return null; // 仍在同步/未落定
        }
        Integer amount = node.getInteger("amount");
        if (target == null) {
            // 无目标价可比(如进程重启丢失的"已提交")：退回按 synced 判成功
            return amount != null ? "压价成功($" + amount + ")" : "压价成功";
        }
        // 价已到位判成功并带上最终价；价没到位返回 null 继续 pending，交超时兜底
        return amount != null && amount.equals(target) ? "压价成功($" + amount + ")" : null;
    }

    /** 下架对账：需要重查的中间态 */
    private static final List<String> DELIST_PENDING_RESULTS = List.of("下架未确认");

    /**
     * 对账"下架未确认"：内联校验短窗口内没确认到就留下"未确认"，且是终态无兜底。
     * 这里按 listingId 重查该挂单当前真实状态：status!=ACTIVE 或查不到 → 下架成功；
     * 仍 ACTIVE 且 synced 且超过 {@link #RECONCILE_TIMEOUT_MS} → 判"下架失败:仍在架"；否则下轮再查。
     * <p>按 listingId 查(不用 variantID)，压价链路内下架与 Excel 下架都有 listingId，<b>两条路都能覆盖</b>。
     * <b>只读不重发</b>。由 PriceScheduler 定时调用。
     */
    public void reconcilePendingDelist() {
        long now = System.currentTimeMillis();
        Date ageCutoff = new Date(now - RECONCILE_MIN_AGE_MS);
        List<TaskItemDO> pending = taskItemMapper.selectList(new QueryWrapper<TaskItemDO>()
                .in("operate_result", DELIST_PENDING_RESULTS)
                .lt("operate_time", ageCutoff)
                .orderByAsc("operate_time")
                .last("LIMIT " + RECONCILE_BATCH_LIMIT));
        if (pending.isEmpty()) {
            return;
        }
        Set<Long> taskIds = pending.stream().map(TaskItemDO::getTaskId).filter(Objects::nonNull).collect(Collectors.toSet());
        Map<Long, String> taskAccount = new HashMap<>();
        if (!taskIds.isEmpty()) {
            for (TaskDO t : taskMapper.selectBatchIds(taskIds)) {
                taskAccount.put(t.getId(), t.getAccountName());
            }
        }
        Map<String, List<TaskItemDO>> byAccount = new HashMap<>();
        for (TaskItemDO it : pending) {
            String acc = taskAccount.get(it.getTaskId());
            if (acc != null && it.getListingId() != null) {
                byAccount.computeIfAbsent(acc, k -> new ArrayList<>()).add(it);
            }
        }
        int total = 0, done = 0, failed = 0;
        for (Map.Entry<String, List<TaskItemDO>> e : byAccount.entrySet()) {
            StockXAccount account = StockXConfig.getAccount(e.getKey());
            if (account == null) {
                continue;
            }
            List<TaskItemDO> items = e.getValue();
            for (int i = 0; i < items.size(); i += 100) {
                List<TaskItemDO> chunk = items.subList(i, Math.min(i + 100, items.size()));
                List<String> listingIds = chunk.stream().map(TaskItemDO::getListingId).collect(Collectors.toList());
                Map<String, JSONObject> states = stockXClient.verifyListingsByListingIds(listingIds, account);
                if (states == null) {
                    continue;
                }
                for (TaskItemDO it : chunk) {
                    total++;
                    boolean agedOut = it.getOperateTime() != null && it.getOperateTime().getTime() < now - RECONCILE_TIMEOUT_MS;
                    String r = resolveDelistResult(states.get(it.getListingId()), it.getListingId(), agedOut);
                    if (r != null) {
                        updateTaskItemResult(it.getId(), r);
                        if ("下架成功".equals(r)) done++; else failed++;
                    }
                }
            }
        }
        if (total > 0) {
            log.info("下架对账完成: 扫描{}, 下架成功{}, 失败{}", total, done, failed);
        }
    }

    /**
     * 下架终态判定：下架成功 / 下架失败:仍在架 / null(仍在处理，保持)。
     * 该 listing 已不在活跃挂单中(查不到 / 非ACTIVE) → 下架成功；
     * 仍 ACTIVE 且 synced 且已超时 → 下架失败:仍在架。
     */
    private String resolveDelistResult(JSONObject node, String listingId, boolean agedOut) {
        boolean stillActive = node != null
                && "ACTIVE".equalsIgnoreCase(node.getString("status"))
                && listingId != null && listingId.equals(node.getString("id"));
        if (!stillActive) {
            return "下架成功";
        }
        if (Boolean.TRUE.equals(node.getBoolean("synced")) && agedOut) {
            return "下架失败:仍在架";
        }
        return null; // 仍在处理，下轮再查
    }

    private Long insertTaskItemForAccount(Long taskId, String accountId, String inventoryType,
                                          ListingFetchMode fetchMode, JSONObject item) {
        if (taskId == null) return null;
        int round = TaskSwitch.getExcelRound(accountId, inventoryType, fetchMode);

        TaskItemDO taskItemDO = new TaskItemDO();
        taskItemDO.setTaskId(taskId);
        taskItemDO.setRound(round);
        taskItemDO.setTitle(item.getString("productName"));
        taskItemDO.setBrand(item.getString("brand"));
        taskItemDO.setListingId(item.getString("id"));
        taskItemDO.setProductId(item.getString("variantId"));
        taskItemDO.setStyleId(item.getString("styleId"));
        taskItemDO.setSize(item.getString("size"));
        taskItemDO.setEuSize(item.getString("euSize"));
        Integer amount = item.getInteger("amount");
        taskItemDO.setCurrentPrice(amount != null ? BigDecimal.valueOf(amount) : null);

        Integer lowestPrice = ShoesUtil.resolveStockxLowest(inventoryType,
                item.getInteger("standardLowest"),
                item.getInteger("expressStandardLowest"));
        taskItemDO.setLowestPrice(ShoesUtil.toStockxPriceColumn(lowestPrice));

        taskItemDO.setOperateTime(new Date());
        taskItemDO.setOperateResult("待处理");
        taskItemMapper.insert(taskItemDO);
        return taskItemDO.getId();
    }

    private void waitForBatchComplete(String batchId, StockXAccount account) {
        for (int i = 0; i < 12; i++) {
            try {
                Thread.sleep(5000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            JSONObject status = stockXClient.queryBatchUpdateStatus(batchId, account);
            if (status != null && "COMPLETED".equals(status.getString("status"))) {
                log.info("[{}] batch update completed, batchId:{}", account.getName(), batchId);
                return;
            }
        }
        log.warn("[{}] batch update timeout, batchId:{}", account.getName(), batchId);
    }

    private boolean isProfitable(int price, int excelMinPrice) {
        return price >= excelMinPrice;
    }

    private void updateTaskItemProfit(Long taskItemId, int poisonPrice, int sellPrice, StockXAccount account) {
        updateTaskItemProfit(taskItemId, poisonPrice, sellPrice,
                account.resolveFeeConfig(PriceDownType.DEFAULT));
    }

    private void updateTaskItemProfit(Long taskItemId, int poisonPrice, int sellPrice, StockXFeeConfig fees) {
        if (taskItemId == null) return;
        double profit = ShoesUtil.getStockxEarn(poisonPrice, sellPrice, fees);
        double profitRate = profit / poisonPrice;
        TaskItemDO update = new TaskItemDO();
        update.setId(taskItemId);
        update.setPoisonPrice(BigDecimal.valueOf(poisonPrice));
        update.setPoison35Price(BigDecimal.valueOf(poisonPrice));
        update.setProfit35(BigDecimal.valueOf(profit).setScale(2, RoundingMode.HALF_UP));
        update.setProfitRate35(BigDecimal.valueOf(profitRate).setScale(4, RoundingMode.HALF_UP));
        taskItemMapper.updateById(update);
    }

    private int processProfitDrivenPriceDownGroup(Long taskId,
                                                  String accountId,
                                                  String inventoryType,
                                                  ListingFetchMode fetchMode,
                                                  String styleId,
                                                  List<JSONObject> listings,
                                                  StockXAccount account,
                                                  PriceDownType priceDownType,
                                                  int excelMinPrice,
                                                  boolean outsideExcel,
                                                  String unprofitableAction,
                                                  LightningPricePolicy lightningPolicy,
                                                  List<Map<String, String>> toPriceDown,
                                                  Map<String, Pair<Long, String>> listingToTaskInfo,
                                                  List<String> toDelete,
                                                  Map<String, Long> deleteToTaskInfo) {
        String euSize = listings.get(0).getString("euSize");
        if (StrUtil.isBlank(euSize)) {
            for (JSONObject listing : listings) {
                Long taskItemId = insertTaskItemForAccount(
                        taskId, accountId, inventoryType, fetchMode, listing);
                updateTaskItemResult(taskItemId, "跳过-无法获取EU码");
            }
            return listings.size();
        }
        if (ShoesContext.isFlawsModel(styleId, euSize)) {
            for (JSONObject listing : listings) {
                Long taskItemId = insertTaskItemForAccount(
                        taskId, accountId, inventoryType, fetchMode, listing);
                updateTaskItemResult(taskItemId, "跳过-禁爬货号");
            }
            return listings.size();
        }
        if (ShoesContext.isNotCompareModel(styleId, euSize)) {
            for (JSONObject listing : listings) {
                Long taskItemId = insertTaskItemForAccount(
                        taskId, accountId, inventoryType, fetchMode, listing);
                updateTaskItemResult(taskItemId, "跳过-不比价货号");
            }
            return listings.size();
        }

        Integer poisonPrice;
        String missingPriceDelistReason = "待下架-得物无价";
        try {
            if (lightningPolicy != null) {
                LightningPricePolicy.Resolution resolution =
                        priceManager.getLightningPoisonPriceOrThrow(styleId, euSize, lightningPolicy);
                poisonPrice = resolution.status() == LightningPricePolicy.ResolutionStatus.RESOLVED
                        ? resolution.costPrice()
                        : null;
                if (resolution.status() == LightningPricePolicy.ResolutionStatus.NO_LIGHTNING_PRICE) {
                    missingPriceDelistReason = "待下架-得物无闪电价";
                }
            } else {
                PoisonPriceMode priceMode = switch (priceDownType) {
                    case DEFAULT -> PoisonPriceMode.AUTO;
                    case POISON -> PoisonPriceMode.NORMAL;
                    case POISON_35 -> PoisonPriceMode.THREE_FIVE;
                };
                poisonPrice = priceManager.getPoisonPriceOrThrow(styleId, euSize, priceMode);
            }
        } catch (PoisonPriceUnavailableException e) {
            // 查价失败（限流/鉴权等）不等于得物无价：保持原价不下架，下一轮再比价。
            for (JSONObject listing : listings) {
                Long taskItemId = insertTaskItemForAccount(
                        taskId, accountId, inventoryType, fetchMode, listing);
                updateTaskItemResult(taskItemId, "跳过-得物查价失败");
            }
            return listings.size();
        }
        if (poisonPrice == null) {
            for (JSONObject listing : listings) {
                Long taskItemId = insertTaskItemForAccount(
                        taskId, accountId, inventoryType, fetchMode, listing);
                String listingId = listing.getString("id");
                toDelete.add(listingId);
                deleteToTaskInfo.put(listingId, taskItemId);
                updateTaskItemResult(taskItemId, missingPriceDelistReason);
            }
            return 0;
        }

        StockXFeeConfig fees = account.resolveFeeConfig(
                lightningPolicy != null ? PriceDownType.DEFAULT : priceDownType);
        int minExpectProfit = fees.getMinProfit();
        int floorPrice = Math.max(excelMinPrice, 0);
        listings.sort(Comparator.comparingInt(item -> item.getIntValue("amount")));
        Integer lowestPrice = ShoesUtil.resolveStockxLowest(inventoryType,
                listings.get(0).getInteger("standardLowest"),
                listings.get(0).getInteger("expressStandardLowest"));
        boolean anyIsLowest = lowestPrice != null && lowestPrice > 0
                && listings.stream().anyMatch(item -> item.getIntValue("amount") <= lowestPrice);
        for (JSONObject listing : listings) {
            String listingId = listing.getString("id");
            int currentPrice = listing.getIntValue("amount");
            Long taskItemId = insertTaskItemForAccount(
                    taskId, accountId, inventoryType, fetchMode, listing);
            updateTaskItemProfit(taskItemId, poisonPrice, currentPrice, fees);

            boolean currentProfitable = ShoesUtil.canStockxEarn(
                    poisonPrice, currentPrice, minExpectProfit, fees);
            int candidatePrice = lowestPrice != null ? lowestPrice - 1 : 0;
            boolean candidateProfitable = lowestPrice != null && lowestPrice > 1
                    && ShoesUtil.canStockxEarn(poisonPrice, candidatePrice, minExpectProfit, fees);
            ProfitDrivenDecision decision = decideProfitDrivenListing(
                    currentPrice,
                    listing == listings.get(0),
                    anyIsLowest,
                    lowestPrice,
                    floorPrice,
                    currentProfitable,
                    candidateProfitable,
                    unprofitableAction,
                    outsideExcel);

            switch (decision.action()) {
                case PRICE_DOWN, MARK_UP -> {
                    String targetPrice = String.valueOf(decision.targetPrice());
                    toPriceDown.add(Map.of("listingId", listingId, "amount", targetPrice, "currencyCode", "USD"));
                    listingToTaskInfo.put(listingId, Pair.of(taskItemId, targetPrice));
                    updateTaskItemResult(taskItemId, decision.result());
                    if (decision.action() == ProfitDrivenAction.PRICE_DOWN) {
                        updateTaskItemProfit(taskItemId, poisonPrice, decision.targetPrice(), fees);
                    }
                }
                case DELETE -> {
                    toDelete.add(listingId);
                    deleteToTaskInfo.put(listingId, taskItemId);
                    updateTaskItemResult(taskItemId, decision.result());
                }
                case KEEP, SKIP -> updateTaskItemResult(taskItemId, decision.result());
            }
        }
        return 0;
    }

    static Set<String> collectPoisonPricePreloadStyles(List<JSONObject> batchItems,
                                                       String accountId,
                                                       String inventoryType,
                                                       boolean processOutsideExcel) {
        return collectPoisonPricePreloadStyles(
                batchItems, ShoesContext.getPriceDownMap(accountId, inventoryType), processOutsideExcel, false);
    }

    static Set<String> collectPoisonPricePreloadStyles(
            List<JSONObject> batchItems,
            Map<String, ShoesContext.PriceDownConfig> priceDownInput,
            boolean processOutsideExcel,
            boolean forcePoisonPrice) {
        Set<String> styleIds = new LinkedHashSet<>();
        for (JSONObject item : batchItems) {
            String styleId = item.getString("styleId");
            String size = item.getString("size");
            if (StrUtil.isBlank(styleId) || StrUtil.isBlank(size)) {
                continue;
            }
            ShoesContext.PriceDownConfig config = priceDownInput.get(STR."\{styleId}:\{size}");
            boolean needsPoisonPrice = config == null
                    ? processOutsideExcel
                    : !config.skip() && (forcePoisonPrice || config.type() != PriceDownType.DEFAULT);
            if (needsPoisonPrice) {
                styleIds.add(styleId);
            }
        }
        return styleIds;
    }

}
