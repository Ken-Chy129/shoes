package cn.ken.shoes.service;

import cn.ken.shoes.client.EbayAnalyticsApiClient;
import cn.ken.shoes.client.EbayBrowseApiClient;
import cn.ken.shoes.client.EbayQuotaExceededException;
import cn.ken.shoes.client.EbayApiException;
import cn.ken.shoes.client.EbaySellApiClient;
import cn.ken.shoes.client.EbayTradingApiClient;
import cn.ken.shoes.client.EbayTradingApiClient.ListingVariation;
import cn.ken.shoes.client.EbayTradingApiClient.SellerListing;
import cn.ken.shoes.config.EbayProperties;
import cn.ken.shoes.manager.TaskInputSnapshotStore;
import cn.ken.shoes.mapper.EbayListingMapper;
import cn.ken.shoes.mapper.TaskItemMapper;
import cn.ken.shoes.mapper.TaskMapper;
import cn.ken.shoes.model.entity.EbayListingDO;
import cn.ken.shoes.model.entity.TaskDO;
import cn.ken.shoes.model.entity.TaskItemDO;
import cn.ken.shoes.model.excel.EbayItemIdExcel;
import cn.ken.shoes.model.excel.EbaySetPriceExcel;
import cn.ken.shoes.model.excel.EbaySetQuantityExcel;
import cn.ken.shoes.model.ebay.EbayListingRegion;
import cn.ken.shoes.model.task.TaskRequest;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * eBay 刊登管理的四个任务，全部以 eBay 物品编号（刊登号）为准，不管刊登是不是本系统发布的：
 * <ul>
 *   <li>获取刊登：列出在售 / 已结束的刊登，带品牌、货号、在售尺码、数量、剩余时间、浏览、收藏、售出、价格区间。</li>
 *   <li>按编号下架：结束指定刊登。</li>
 *   <li>按编号重新上架：把已结束的刊登重新上架（会生成新编号）。</li>
 *   <li>指定尺码改价：把指定刊登的指定尺码改成指定价格。</li>
 *   <li>指定尺码改库存：把指定刊登的指定尺码的可售数量改成指定值。</li>
 * </ul>
 *
 * <p>系统自己发布的刊登，eBay 上同时存在一份 offer 记录。只改刊登不改 offer 会让两边价格对不上，
 * 之后任何按 offer 的操作都可能把价格改回去，所以系统刊登走 Inventory API，其余走 Trading API。
 */
@Slf4j
@Service
public class EbayListingManageService {

    public static final String FETCH_TASK_TYPE = "ebay_fetch_listings";
    public static final String END_TASK_TYPE = "ebay_end_listings";
    public static final String RELIST_TASK_TYPE = "ebay_relist_listings";
    public static final String SET_PRICE_TASK_TYPE = "ebay_set_price";
    public static final String SET_QUANTITY_TASK_TYPE = "ebay_set_quantity";
    public static final String REBIND_DECOUPLED_TASK_TYPE = "ebay_rebind_decoupled";
    public static final int MAX_QUANTITY = 100;

    public static final String SCOPE_ACTIVE = "active";
    public static final String SCOPE_ENDED = "ended";
    public static final String SCOPE_ALL = "all";
    /** 已结束的刊登最多回溯的天数：eBay 单次查询窗口不超过 120 天。 */
    public static final int ENDED_LOOKBACK_DAYS = 119;
    public static final int MAX_INPUT_ROWS = 5000;
    private static final int MAX_PAGES = 500;
    private static final String REPORT_FILE = "ebay-listings.json";
    /** 报告是 record 列表，fastjson 1.x 不支持 record，用 Jackson 读写。 */
    private static final com.fasterxml.jackson.databind.ObjectMapper REPORT_MAPPER =
            new com.fasterxml.jackson.databind.ObjectMapper()
                    .configure(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    private static final ZoneId BEIJING = ZoneId.of("Asia/Shanghai");
    private static final Pattern ITEM_ID = Pattern.compile("^\\d{9,19}$");
    /** 链接里的物品编号：/itm/407333465699 或 /itm/标题/407333465699。 */
    private static final Pattern ITEM_URL = Pattern.compile("/itm/(?:[^/?#]+/)?(\\d{9,19})");
    /** 标题末尾的货号（系统标题格式：… 货号）。 */
    private static final Pattern TITLE_STYLE = Pattern.compile("([A-Z0-9]{2,}(?:-[A-Z0-9]{2,})+|[A-Z]{1,4}\\d{3,}[A-Z0-9]*)\\s*$");

    private final TaskMapper taskMapper;
    private final TaskItemMapper taskItemMapper;
    private final EbayListingMapper listingMapper;
    private final EbayTradingApiClient tradingClient;
    private final EbaySellApiClient sellClient;
    private final EbayAnalyticsApiClient analyticsClient;
    private final EbayBrowseApiClient browseClient;
    private final TaskInputSnapshotStore snapshotStore;
    private final EbayProperties properties;
    private final Executor executor;
    private final Clock clock;
    private final Path reportRoot;
    private final Map<Long, AtomicBoolean> running = new ConcurrentHashMap<>();
    private final Set<String> runningTypes = ConcurrentHashMap.newKeySet();

    @Autowired
    public EbayListingManageService(TaskMapper taskMapper, TaskItemMapper taskItemMapper,
                                    EbayListingMapper listingMapper, EbayTradingApiClient tradingClient,
                                    EbaySellApiClient sellClient, EbayAnalyticsApiClient analyticsClient,
                                    EbayBrowseApiClient browseClient, TaskInputSnapshotStore snapshotStore,
                                    EbayProperties properties) {
        this(taskMapper, taskItemMapper, listingMapper, tradingClient, sellClient, analyticsClient, browseClient,
                snapshotStore, properties, command -> Thread.ofVirtual().name("Ebay-Listing-Manage").start(command),
                Clock.systemUTC(), Paths.get("files/task-input"));
    }

    EbayListingManageService(TaskMapper taskMapper, TaskItemMapper taskItemMapper, EbayListingMapper listingMapper,
                             EbayTradingApiClient tradingClient, EbaySellApiClient sellClient,
                             EbayAnalyticsApiClient analyticsClient, EbayBrowseApiClient browseClient,
                             TaskInputSnapshotStore snapshotStore,
                             EbayProperties properties, Executor executor, Clock clock, Path reportRoot) {
        this.taskMapper = taskMapper;
        this.taskItemMapper = taskItemMapper;
        this.listingMapper = listingMapper;
        this.tradingClient = tradingClient;
        this.sellClient = sellClient;
        this.analyticsClient = analyticsClient;
        this.browseClient = browseClient;
        this.snapshotStore = snapshotStore;
        this.properties = properties;
        this.executor = executor;
        this.clock = clock;
        this.reportRoot = reportRoot.toAbsolutePath().normalize();
    }

    // ==================== 任务启动 ====================

    /**
     * 获取刊登。scope：active（在售，默认）/ ended（最近 119 天内结束的）/ all。
     * viewDays：浏览人数统计最近几天（1-90，默认 30）。
     *
     * @return 任务ID；已有同类任务在运行时返回 null
     */
    public synchronized Long startFetch(String scope, Integer viewDays) {
        String normalizedScope = normalizeScope(scope);
        int days = viewDays == null ? 30 : viewDays;
        if (days < 1 || days > EbayAnalyticsApiClient.MAX_DAYS) {
            throw new IllegalArgumentException("浏览人数统计天数需在1到" + EbayAnalyticsApiClient.MAX_DAYS + "之间");
        }
        JSONObject params = new JSONObject(true).fluentPut("scope", normalizedScope).fluentPut("viewDays", days);
        return launch(FETCH_TASK_TYPE, params, null, (taskId, cancelled) -> runFetch(taskId, normalizedScope, days,
                cancelled));
    }

    /** 按编号下架。 */
    public synchronized Long startEnd(List<EbayItemIdExcel> rows) {
        List<String> itemIds = normalizeItemIds(rows);
        return launch(END_TASK_TYPE, new JSONObject(true).fluentPut("inputCount", itemIds.size()),
                taskId -> snapshotStore.saveEbayItemIdInput(taskId, toRows(itemIds)),
                (taskId, cancelled) -> runEnd(taskId, itemIds, cancelled));
    }

    /** 按编号重新上架。 */
    public synchronized Long startRelist(List<EbayItemIdExcel> rows) {
        List<String> itemIds = normalizeItemIds(rows);
        return launch(RELIST_TASK_TYPE, new JSONObject(true).fluentPut("inputCount", itemIds.size()),
                taskId -> snapshotStore.saveEbayItemIdInput(taskId, toRows(itemIds)),
                (taskId, cancelled) -> runRelist(taskId, itemIds, cancelled));
    }

    /** 指定刊登的指定尺码改成指定价格。 */
    public synchronized Long startSetPrice(List<EbaySetPriceExcel> rows) {
        List<PriceTarget> targets = normalizePriceTargets(rows);
        List<EbaySetPriceExcel> snapshot = targets.stream().map(PriceTarget::toExcel).toList();
        return launch(SET_PRICE_TASK_TYPE, new JSONObject(true).fluentPut("inputCount", targets.size()),
                taskId -> snapshotStore.saveEbaySetPriceInput(taskId, snapshot),
                (taskId, cancelled) -> runSetPrice(taskId, targets, cancelled));
    }

    /** 指定刊登的指定尺码改成指定库存（可售数量）。 */
    public synchronized Long startSetQuantity(List<EbaySetQuantityExcel> rows) {
        List<PriceTarget> targets = normalizeQuantityTargets(rows);
        List<EbaySetQuantityExcel> snapshot = targets.stream().map(PriceTarget::toQuantityExcel).toList();
        return launch(SET_QUANTITY_TASK_TYPE, new JSONObject(true).fluentPut("inputCount", targets.size()),
                taskId -> snapshotStore.saveEbaySetQuantityInput(taskId, snapshot),
                (taskId, cancelled) -> runSetQuantity(taskId, targets, cancelled));
    }

    /**
     * 清理历史真脱钩刊登：扫描（或按指定编号）由 RelistFixedPriceItem 产生、已与 Inventory offer 脱钩的在售刊登，
     * 先把线上实时价格和库存同步回 Inventory offer，再按 10 条/批下架原脱钩刊登并用 Inventory API 立即重新发布，
     * 恢复 offer 绑定，彻底消除后续改价对 Trading API ReviseInventoryStatus 的消耗。
     *
     * @param maxCount 单次最多处理的确认脱钩刊登数（null 或 0 表示不限制）
     * @param dryRun   true 表示只扫描核验并记录清单，不下架也不重发布
     * @param itemIds  可选；为空时自动扫描全店在售刊登里 RelistParentID 非空的条目
     */
    public synchronized Long startRebindDecoupled(Integer maxCount, Boolean dryRun, List<String> itemIds) {
        int limit = maxCount == null ? 0 : maxCount;
        if (limit < 0 || limit > MAX_INPUT_ROWS) {
            throw new IllegalArgumentException("处理上限需在0到" + MAX_INPUT_ROWS + "之间（0表示全部）");
        }
        boolean dry = Boolean.TRUE.equals(dryRun);
        List<String> normalizedIds = normalizeOptionalItemIds(itemIds);
        JSONObject params = new JSONObject(true)
                .fluentPut("maxCount", limit)
                .fluentPut("dryRun", dry);
        if (!normalizedIds.isEmpty()) {
            params.put("inputCount", normalizedIds.size());
        }
        return launch(REBIND_DECOUPLED_TASK_TYPE, params, null,
                (taskId, cancelled) -> runRebindDecoupled(taskId, limit, dry, normalizedIds, cancelled));
    }

    public void cancel(Long taskId) {
        AtomicBoolean cancelled = running.get(taskId);
        if (cancelled != null) {
            cancelled.set(true);
        }
    }

    private interface Body {
        void run(Long taskId, AtomicBoolean cancelled);
    }

    private interface Snapshot {
        void save(Long taskId);
    }

    private Long launch(String taskType, JSONObject params, Snapshot snapshot, Body body) {
        if (taskMapper.selectRunningTask("ebay", taskType, TaskDO.TaskStatusEnum.RUNNING.getCode()) != null
                || runningTypes.contains(taskType)) {
            return null;
        }
        TaskDO task = new TaskDO();
        task.setPlatform("ebay");
        task.setTaskType(taskType);
        task.setAccountName(properties.getEnvironment());
        task.setStatus(TaskDO.TaskStatusEnum.RUNNING.getCode());
        task.setStartTime(new Date());
        task.setRound(0);
        task.setParams(params.toJSONString());
        taskMapper.insert(task);
        Long taskId = task.getId();
        AtomicBoolean cancelled = new AtomicBoolean(false);
        running.put(taskId, cancelled);
        runningTypes.add(taskType);
        try {
            if (snapshot != null) {
                snapshot.save(taskId);
            }
            executor.execute(() -> {
                try {
                    body.run(taskId, cancelled);
                } catch (Exception e) {
                    log.error("eBay刊登管理任务异常, taskId:{}, type:{}", taskId, taskType, e);
                    taskMapper.updateTaskFailed(taskId, "任务异常：" + safeError(e));
                } finally {
                    running.remove(taskId);
                    runningTypes.remove(taskType);
                }
            });
            return taskId;
        } catch (RuntimeException e) {
            running.remove(taskId);
            runningTypes.remove(taskType);
            taskMapper.updateTaskFailed(taskId, "任务输入保存或启动失败");
            throw e;
        }
    }

    // ==================== 获取刊登 ====================

    /** 一个刊登的信息（存成任务快照，导出时按尺码展开）。 */
    public record ListingRow(String itemId, String status, String brand, String styleId, String title,
                             String sizes, int sizeCount, int quantity, int sold, BigDecimal minPrice,
                             BigDecimal maxPrice, String timeLeft, String endTime, Integer views, int watchers,
                             String startTime, String sku, String source, String relistParentId,
                             String relistedItemId, String category, String url,
                             List<SizeRow> sizeRows, String shipFrom, String authenticity) {
    }

    /** 尺码明细，一行一个尺码；列顺序与「指定尺码改价」模板一致。 */
    public record SizeRow(String itemId, String size, BigDecimal price, String sku, int quantity, int sold,
                          String euSize) {
    }

    void runFetch(Long taskId, String scope, int viewDays, AtomicBoolean cancelled) {
        Instant now = clock.instant();
        List<SellerListing> listings = new ArrayList<>();
        JSONObject progress = new JSONObject(true);
        if (!SCOPE_ENDED.equals(scope)) {
            fetchWindow(taskId, now, now.plus(Duration.ofDays(ENDED_LOOKBACK_DAYS)), listings, cancelled, progress,
                    "active");
        }
        if (!SCOPE_ACTIVE.equals(scope)) {
            fetchWindow(taskId, now.minus(Duration.ofDays(ENDED_LOOKBACK_DAYS)), now, listings, cancelled, progress,
                    "ended");
        }
        if (cancelled.get()) {
            taskMapper.updateTaskStatus(taskId, TaskDO.TaskStatusEnum.CANCEL.getCode());
            return;
        }
        // 同一刊登可能出现在两个窗口的边界，去重。
        Map<String, SellerListing> byId = new LinkedHashMap<>();
        for (SellerListing listing : listings) {
            byId.putIfAbsent(listing.itemId(), listing);
        }
        Map<String, Integer> views = new HashMap<>();
        String viewsProblem = null;
        try {
            views = fetchViews(new ArrayList<>(byId.keySet()), viewDays, cancelled);
        } catch (RuntimeException e) {
            viewsProblem = "浏览人数获取失败：" + safeError(e);
            log.warn("获取刊登：浏览人数获取失败, taskId:{}", taskId, e);
        }
        JSONObject authStats = new JSONObject(true);
        Map<String, String> authenticity = fetchAuthenticity(taskId, byId.values(), cancelled, progress,
                authStats);
        Lookup lookup = lookup(byId.values());
        List<ListingRow> rows = new ArrayList<>();
        int active = 0;
        int ended = 0;
        for (SellerListing listing : byId.values()) {
            ListingRow row = toRow(listing, lookup, viewsProblem == null ? views.getOrDefault(listing.itemId(), 0) : null,
                    authenticity.get(listing.itemId()));
            rows.add(row);
            if (listing.active()) {
                active++;
            } else {
                ended++;
            }
        }
        saveReport(taskId, rows);
        List<TaskItemDO> items = new ArrayList<>();
        for (ListingRow row : rows) {
            items.add(toItem(taskId, row));
        }
        for (TaskItemDO item : items) {
            taskItemMapper.insert(item);
        }
        taskMapper.updateTaskAttributes(taskId, new JSONObject(true)
                .fluentPut("total", rows.size())
                .fluentPut("active", active)
                .fluentPut("ended", ended)
                .fluentPut("relisted", rows.stream().filter(r -> r.relistParentId() != null).count())
                .fluentPut("viewDays", viewDays)
                .fluentPut("viewsAvailable", viewsProblem == null)
                .fluentPutAll(authStats)
                .toJSONString());
        List<String> problems = new ArrayList<>();
        if (viewsProblem != null) {
            problems.add(viewsProblem + "（其余数据正常，可在系统设置重新授权eBay后重跑）");
        }
        if (authStats.getIntValue("authMissing") > 0) {
            problems.add("正品保证：" + authStats.getIntValue("authMissing") + "条在售刊登未获取"
                    + (authStats.getString("authError") == null ? "" : "（" + authStats.getString("authError") + "）"));
        }
        if (!problems.isEmpty()) {
            taskMapper.updateTaskFailReason(taskId, truncate(String.join("；", problems), 500));
        }
        taskMapper.updateTaskStatus(taskId, TaskDO.TaskStatusEnum.SUCCESS.getCode());
        log.info("获取刊登完成, taskId:{}, total:{}, active:{}, ended:{}", taskId, rows.size(), active, ended);
    }

    private void fetchWindow(Long taskId, Instant from, Instant to, List<SellerListing> sink, AtomicBoolean cancelled,
                             JSONObject progress, String label) {
        for (int page = 1; page <= MAX_PAGES; page++) {
            if (cancelled.get()) {
                return;
            }
            EbayTradingApiClient.SellerListingPage result = tradingClient.getSellerListings(from, to, page);
            sink.addAll(result.listings());
            progress.put(label + "Pages", page + "/" + Math.max(page, result.totalPages()));
            progress.put("fetched", sink.size());
            taskMapper.updateTaskAttributes(taskId, progress.toJSONString());
            if (result.listings().isEmpty() || page >= result.totalPages()) {
                return;
            }
        }
    }

    private Map<String, Integer> fetchViews(List<String> itemIds, int viewDays, AtomicBoolean cancelled) {
        Map<String, Integer> views = new HashMap<>();
        // eBay 流量报表按美国太平洋时间算日期，结束日期不能是「未来」：北京时间已到第二天时按北京算会被拒绝。
        LocalDate to = LocalDate.now(clock.withZone(ZoneId.of("America/Los_Angeles")));
        LocalDate from = to.minusDays(viewDays - 1L);
        for (List<String> batch : EbayAnalyticsApiClient.batches(itemIds)) {
            if (cancelled.get()) {
                break;
            }
            views.putAll(analyticsClient.getListingViews(batch, from, to, properties.getDefaultMarketplaceId()));
        }
        return views;
    }

    /**
     * 在售刊登是否有正品保证（刊登级别：任一在售尺码有即为「是」）。按卖家搜索一页 200 条，几十次调用查完；
     * 有库存但搜索里没有的（不在服装鞋包分类、超过搜索上限 10000 条、搜索索引滞后等）记为「未搜到」，不逐条补查；
     * 没有库存的刊登 eBay 搜不到，记为「无库存」。搜索失败（如额度用完）时没查到的留空。
     */
    private Map<String, String> fetchAuthenticity(Long taskId, java.util.Collection<SellerListing> listings,
                                                  AtomicBoolean cancelled, JSONObject progress, JSONObject stats) {
        List<SellerListing> inStock = new ArrayList<>();
        Map<String, String> result = new HashMap<>();
        for (SellerListing listing : listings) {
            if (!listing.active()) {
                continue;
            }
            if (listing.variations().stream().anyMatch(variation -> variation.available() > 0)) {
                inStock.add(listing);
            } else {
                result.put(listing.itemId(), "无库存");
            }
        }
        String error = null;
        int searched = 0;
        try {
            String seller = null;
            for (int i = 0; seller == null && i < inStock.size() && i < 3; i++) {
                SellerListing first = inStock.get(i);
                try {
                    EbayBrowseApiClient.ListingAuthenticity info = browseClient.getListing(first.itemId(),
                            first.hasVariations());
                    result.put(first.itemId(), yesNo(info.authenticityGuarantee()));
                    seller = info.seller();
                } catch (EbayQuotaExceededException e) {
                    throw e;
                } catch (RuntimeException e) {
                    log.warn("获取刊登：读取卖家账号失败, itemId:{}", first.itemId(), e);
                }
            }
            if (seller == null) {
                throw new EbayApiException("读不到卖家账号");
            }
            Set<String> wanted = new java.util.HashSet<>();
            inStock.forEach(listing -> wanted.add(listing.itemId()));
            int total = Integer.MAX_VALUE;
            for (int offset = 0; offset < Math.min(total, EbayBrowseApiClient.SEARCH_MAX_RESULTS) && !cancelled.get();
                 offset += EbayBrowseApiClient.SEARCH_PAGE_SIZE) {
                EbayBrowseApiClient.SearchPage page = browseClient.searchSeller(seller, offset);
                total = page.total();
                for (Map.Entry<String, Boolean> entry : page.byItemId().entrySet()) {
                    if (wanted.contains(entry.getKey())
                            && result.put(entry.getKey(), yesNo(entry.getValue())) == null) {
                        searched++;
                    }
                }
                if (page.byItemId().isEmpty()) {
                    break;
                }
                progress.put("authenticitySearch", Math.min(offset + EbayBrowseApiClient.SEARCH_PAGE_SIZE, total)
                        + "/" + total);
                taskMapper.updateTaskAttributes(taskId, progress.toJSONString());
            }
            for (SellerListing listing : inStock) {
                result.putIfAbsent(listing.itemId(), "未搜到");
            }
        } catch (RuntimeException e) {
            error = safeError(e);
            log.warn("获取刊登：正品保证读取失败, taskId:{}", taskId, e);
        }
        stats.fluentPut("authSearched", searched)
                .fluentPut("authNotFound", result.values().stream().filter("未搜到"::equals).count())
                .fluentPut("authMissing", inStock.stream().filter(l -> !result.containsKey(l.itemId())).count());
        if (error != null) {
            stats.put("authError", error);
        }
        return result;
    }

    private static String yesNo(boolean value) {
        return value ? "是" : "否";
    }

    private static String shipFrom(String country) {
        if (country == null || country.isBlank()) {
            return null;
        }
        return switch (country.trim().toUpperCase(Locale.ROOT)) {
            case "US" -> "美国";
            case "HK" -> "香港";
            case "CN" -> "中国大陆";
            default -> country.trim();
        };
    }

    ListingRow toRow(SellerListing listing, Lookup lookup, Integer views, String authenticity) {
        List<EbayListingDO> mappings = lookup.byListing.getOrDefault(listing.itemId(), List.of());
        EbayListingDO any = null;
        for (ListingVariation variation : listing.variations()) {
            EbayListingDO mapping = variation.sku() == null ? null : lookup.bySku.get(variation.sku());
            if (mapping != null) {
                any = mapping;
                break;
            }
        }
        if (any == null && !mappings.isEmpty()) {
            any = mappings.get(0);
        }
        String styleId = any != null && notBlank(any.getStyleId()) ? any.getStyleId().trim() : styleFromTitle(listing.title());
        String brand = any != null && notBlank(any.getBrand()) ? any.getBrand().trim() : null;
        boolean system = isSystemListing(listing, lookup);

        List<SizeRow> sizeRows = new ArrayList<>();
        List<String> onSale = new ArrayList<>();
        int quantity = 0;
        int sold = 0;
        BigDecimal min = null;
        BigDecimal max = null;
        for (ListingVariation variation : listing.variations()) {
            EbayListingDO mapping = variation.sku() == null ? null : lookup.bySku.get(variation.sku());
            String euSize = mapping == null ? null : mapping.getEuSize();
            sizeRows.add(new SizeRow(listing.itemId(), variation.size(), variation.price(), variation.sku(),
                    variation.available(), variation.sold(), euSize));
            quantity += variation.available();
            sold += variation.sold();
            if (variation.available() > 0) {
                if (variation.size() != null) {
                    onSale.add(variation.size());
                }
                if (variation.price() != null) {
                    min = min == null || variation.price().compareTo(min) < 0 ? variation.price() : min;
                    max = max == null || variation.price().compareTo(max) > 0 ? variation.price() : max;
                }
            }
        }
        if (min == null) {
            // 全部尺码都卖完/清零时，价格区间按全部尺码算，避免空白。
            for (ListingVariation variation : listing.variations()) {
                if (variation.price() != null) {
                    min = min == null || variation.price().compareTo(min) < 0 ? variation.price() : min;
                    max = max == null || variation.price().compareTo(max) > 0 ? variation.price() : max;
                }
            }
        }
        onSale.sort(EbayListingManageService::compareSize);
        String status = listing.active() ? "在售" : "已结束";
        String source = system ? "系统上架" : listing.relistParentId() != null ? "重新上架" : "其它";
        return new ListingRow(listing.itemId(), status, brand, styleId, listing.title(), String.join(",", onSale),
                onSale.size(), quantity, sold, min, max, listing.active() ? humanDuration(listing.timeLeft()) : "-",
                format(listing.endTime()), views, listing.watchCount(), format(listing.startTime()),
                listing.sku(), source, listing.relistParentId(), listing.relistedItemId(), listing.categoryName(),
                listing.viewItemUrl() == null ? "https://www.ebay.com/itm/" + listing.itemId() : listing.viewItemUrl(),
                List.copyOf(sizeRows), shipFrom(listing.country()), authenticity);
    }

    private TaskItemDO toItem(Long taskId, ListingRow row) {
        TaskItemDO item = new TaskItemDO();
        item.setTaskId(taskId);
        item.setRound(0);
        item.setListingId(row.itemId());
        item.setBrand(truncate(row.brand(), 64));
        item.setTitle(truncate(row.title(), 255));
        item.setStyleId(truncate(row.styleId(), 64));
        item.setSku(truncate(row.sku(), 50));
        item.setSize(truncate(row.sizeCount() + "个尺码", 16));
        item.setListingQuantity(row.quantity());
        item.setSalesCount7d(row.views());
        item.setHighestBidCount(row.watchers());
        item.setSalesCount30d(row.sold());
        item.setLowestPrice(row.minPrice());
        item.setCurrentPrice(row.maxPrice());
        item.setOrderStatus(row.status());
        item.setSalesActivity(truncate(row.timeLeft(), 16));
        item.setReferencePriceLabel(truncate(row.source(), 32));
        item.setShippingCarrier(truncate(row.shipFrom(), 64));
        item.setSalesTrend(truncate(row.authenticity(), 16));
        item.setOperateResult(truncate(row.status() + " | " + row.source() + " | 在售尺码 " + row.sizes(), 255));
        item.setOperateTime(new Date());
        return item;
    }

    public Optional<List<ListingRow>> loadReport(Long taskId) {
        Path path = reportPath(taskId);
        if (!Files.exists(path)) {
            return Optional.empty();
        }
        try {
            return Optional.of(REPORT_MAPPER.readValue(Files.readString(path),
                    new com.fasterxml.jackson.core.type.TypeReference<List<ListingRow>>() {
                    }));
        } catch (IOException | RuntimeException e) {
            throw new IllegalStateException("读取eBay刊登报告失败: " + taskId, e);
        }
    }

    private void saveReport(Long taskId, List<ListingRow> rows) {
        Path path = reportPath(taskId);
        try {
            Files.createDirectories(path.getParent());
            Files.writeString(path, REPORT_MAPPER.writeValueAsString(rows));
        } catch (IOException e) {
            throw new IllegalStateException("保存eBay刊登报告失败", e);
        }
    }

    private Path reportPath(Long taskId) {
        if (taskId == null || taskId <= 0) {
            throw new IllegalArgumentException("非法任务ID");
        }
        return reportRoot.resolve(String.valueOf(taskId)).resolve(REPORT_FILE).normalize();
    }

    // ==================== 按编号下架 ====================

    /**
     * 按编号下架，尽量少占 Trading API 每日额度：
     * 系统刊登按本地映射直接撤回 offer（Inventory API，不占额度）；其余刊登用 EndItems 每次 10 条。
     */
    void runEnd(Long taskId, List<String> itemIds, AtomicBoolean cancelled) {
        Map<String, List<EbayListingDO>> mappings = mappingsByListing(itemIds);
        int[] counters = new int[3]; // ended, already, failed
        int done = 0;
        List<String> viaTrading = new ArrayList<>();
        for (String itemId : itemIds) {
            if (cancelled.get()) {
                break;
            }
            List<EbayListingDO> own = mappings.getOrDefault(itemId, List.of());
            if (own.isEmpty()) {
                viaTrading.add(itemId);
                continue;
            }
            String result;
            try {
                Boolean withdrawn = withdrawSystemListing(itemId, own);
                if (withdrawn == null) {
                    viaTrading.add(itemId);
                    continue;
                }
                result = withdrawn ? "下架成功(系统刊登)" : "已是下架状态";
                counters[withdrawn ? 0 : 1]++;
                markEnded(itemId);
            } catch (Exception e) {
                counters[2]++;
                result = "下架失败(" + safeError(e) + ")";
                log.warn("按编号下架失败, taskId:{}, itemId:{}", taskId, itemId, e);
            }
            recordEnd(taskId, itemId, own, result);
            done++;
            writeProgress(taskId, itemIds.size(), done, endAttrs(counters));
        }
        for (int from = 0; from < viaTrading.size() && !cancelled.get();
             from += EbayTradingApiClient.END_ITEMS_LIMIT) {
            List<String> batch = viaTrading.subList(from,
                    Math.min(from + EbayTradingApiClient.END_ITEMS_LIMIT, viaTrading.size()));
            List<EbayTradingApiClient.EndItemResult> results;
            try {
                results = tradingClient.endItems(batch);
            } catch (Exception e) {
                log.warn("批量下架失败, taskId:{}, itemIds:{}", taskId, batch, e);
                String error = "下架失败(" + safeError(e) + ")";
                results = batch.stream().map(id -> new EbayTradingApiClient.EndItemResult(id, false, false,
                        error)).toList();
            }
            for (EbayTradingApiClient.EndItemResult endResult : results) {
                String result;
                if (endResult.ended()) {
                    counters[0]++;
                    result = "下架成功";
                    markEnded(endResult.itemId());
                } else if (endResult.alreadyEnded()) {
                    counters[1]++;
                    result = "已是下架状态";
                    markEnded(endResult.itemId());
                } else {
                    counters[2]++;
                    result = endResult.error() != null && endResult.error().startsWith("下架失败")
                            ? endResult.error() : "下架失败(" + endResult.error() + ")";
                }
                recordEnd(taskId, endResult.itemId(), mappings.getOrDefault(endResult.itemId(), List.of()), result);
                done++;
            }
            writeProgress(taskId, itemIds.size(), done, endAttrs(counters));
        }
        finish(taskId, cancelled, counters[2],
                "下架完成：成功 " + (counters[0] + counters[1]) + "，失败 " + counters[2]);
    }

    private static JSONObject endAttrs(int[] counters) {
        return new JSONObject(true).fluentPut("ended", counters[0]).fluentPut("alreadyEnded", counters[1])
                .fluentPut("failed", counters[2]);
    }

    /**
     * 系统刊登：先按商品组整组撤回，不行再撤回单个 offer，让 offer 记录和刊登一起结束。
     * 返回 true 已撤回，false 本来就已下架，null 撤不了（交给 EndItems）。
     */
    private Boolean withdrawSystemListing(String itemId, List<EbayListingDO> own) {
        EbayListingDO first = own.get(0);
        if (notBlank(first.getStyleId())) {
            try {
                String groupKey = EbayListingFactory.inventoryGroupKey(first.getStyleId().trim(),
                        EbayListingRegion.fromCode(first.getRegion()));
                sellClient.withdrawOfferByInventoryItemGroup(groupKey, properties.getDefaultMarketplaceId());
                return true;
            } catch (RuntimeException e) {
                log.warn("eBay整组撤回失败, itemId:{}, styleId:{}, {}", itemId, first.getStyleId(), safeError(e));
            }
        }
        if (own.size() == 1 && notBlank(first.getOfferId())) {
            try {
                return sellClient.withdrawOffer(first.getOfferId());
            } catch (RuntimeException e) {
                log.warn("eBay撤回offer失败, itemId:{}, {}", itemId, safeError(e));
            }
        }
        return null;
    }

    private Map<String, List<EbayListingDO>> mappingsByListing(java.util.Collection<String> itemIds) {
        Map<String, List<EbayListingDO>> result = new HashMap<>();
        try {
            for (List<String> batch : batches(new LinkedHashSet<>(itemIds))) {
                for (EbayListingDO mapping : listingMapper.selectByListingIds(batch)) {
                    if (mapping.getListingId() != null) {
                        result.computeIfAbsent(mapping.getListingId().trim(), key -> new ArrayList<>()).add(mapping);
                    }
                }
            }
        } catch (RuntimeException e) {
            log.warn("eBay刊登管理：读取本地上架映射失败", e);
        }
        return result;
    }

    private TaskItemDO recordEnd(Long taskId, String itemId, List<EbayListingDO> own, String result) {
        TaskItemDO item = new TaskItemDO();
        item.setTaskId(taskId);
        item.setRound(0);
        item.setListingId(itemId);
        if (!own.isEmpty()) {
            item.setTitle(truncate(own.get(0).getTitle(), 255));
            item.setStyleId(truncate(own.get(0).getStyleId(), 64));
        }
        item.setOperateResult(truncate(result, 255));
        item.setOperateTime(new Date());
        taskItemMapper.insert(item);
        return item;
    }

    private void markEnded(String itemId) {
        try {
            listingMapper.markListingEnded(itemId);
        } catch (Exception e) {
            log.warn("eBay映射状态更新失败, listingId:{}", itemId, e);
        }
    }

    // ==================== 按编号重新上架 ====================

    /**
     * 重新上架：不再先读一遍刊登。系统多尺码刊登按商品组重新发布（不占 Trading 额度），
     * 其余用 RelistFixedPriceItem，每条 1 次。仍在售 / 已重新上架过的由 eBay 报错，记为失败。
     */
    void runRelist(Long taskId, List<String> itemIds, AtomicBoolean cancelled) {
        Map<String, List<EbayListingDO>> mappings = mappingsByListing(itemIds);
        int relisted = 0;
        int skipped = 0;
        int failed = 0;
        int done = 0;
        for (String itemId : itemIds) {
            if (cancelled.get()) {
                break;
            }
            List<EbayListingDO> own = mappings.getOrDefault(itemId, List.of());
            String result;
            String newItemId = null;
            try {
                newItemId = own.isEmpty() ? null : republishSystemGroup(itemId, own);
                if (newItemId == null) {
                    newItemId = tradingClient.relistFixedPriceItem(itemId);
                }
                relink(itemId, newItemId);
                relisted++;
                result = "重新上架成功，新编号 " + newItemId;
            } catch (Exception e) {
                failed++;
                result = "重新上架失败(" + safeError(e) + ")";
                log.warn("按编号重新上架失败, taskId:{}, itemId:{}", taskId, itemId, e);
            }
            TaskItemDO item = recordEnd(taskId, itemId, own, result);
            if (newItemId != null && item != null) {
                // offerId 列在该任务里存新编号，便于导出对照。
                item.setOfferId(newItemId);
                taskItemMapper.updateById(item);
            }
            done++;
            writeProgress(taskId, itemIds.size(), done, new JSONObject(true)
                    .fluentPut("relisted", relisted).fluentPut("skipped", skipped).fluentPut("failed", failed));
        }
        finish(taskId, cancelled, failed, "重新上架完成：成功 " + relisted + "，跳过 " + skipped + "，失败 " + failed);
    }

    /**
     * 系统刊登按商品组重新发布，offer 记录跟着恢复，不占 Trading API 额度也不会与 offer 脱钩。
     * 遇到 25004（组内所有未发布 offer 库存均为 0）时，先批量把组内 offer 与库存项补成 1 再重试一次。
     * 发布出来的仍是原编号（说明还在售）或发布失败时返回 null，交给 RelistFixedPriceItem。
     */
    private String republishSystemGroup(String itemId, List<EbayListingDO> own) {
        EbayListingDO mapping = own.get(0);
        if (!notBlank(mapping.getStyleId())) {
            return null;
        }
        String groupKey;
        try {
            groupKey = EbayListingFactory.inventoryGroupKey(mapping.getStyleId().trim(),
                    EbayListingRegion.fromCode(mapping.getRegion()));
        } catch (RuntimeException e) {
            log.warn("eBay整组重新发布无法确定商品组，改用RelistFixedPriceItem, itemId:{}, {}", itemId, safeError(e));
            return null;
        }
        try {
            String listingId = sellClient.publishOfferByInventoryItemGroup(groupKey,
                    properties.getDefaultMarketplaceId());
            return notBlank(listingId) && !listingId.equals(itemId) ? listingId : null;
        } catch (RuntimeException e) {
            if (isZeroQuantityPublishFailure(e)) {
                String retried = restockAndRepublish(itemId, groupKey, own);
                if (retried != null) {
                    return retried;
                }
            }
            log.warn("eBay整组重新发布失败，改用RelistFixedPriceItem, itemId:{}, {}", itemId, safeError(e));
            return null;
        }
    }

    private static boolean isZeroQuantityPublishFailure(RuntimeException error) {
        String message = error == null ? null : error.getMessage();
        return message != null && message.contains("25004");
    }

    /** 25004 整组无库存时先批量补库存 1（同步库存项与 offer 数量），再重试一次整组发布。 */
    private String restockAndRepublish(String itemId, String groupKey, List<EbayListingDO> own) {
        List<EbayListingDO> withOffer = own.stream()
                .filter(m -> notBlank(m.getSku()) && notBlank(m.getOfferId()))
                .toList();
        if (withOffer.isEmpty()) {
            return null;
        }
        List<EbayListingDO> positive = withOffer.stream()
                .filter(m -> m.getQuantity() != null && m.getQuantity() > 0)
                .toList();
        List<EbayListingDO> candidates = positive.isEmpty() ? withOffer : positive;
        List<String> restockedSkus = new ArrayList<>();
        List<EbayListingDO> bulkFailed = new ArrayList<>();
        int limit = EbaySellApiClient.BULK_PRICE_QUANTITY_LIMIT;
        for (int from = 0; from < candidates.size(); from += limit) {
            List<EbayListingDO> slice = candidates.subList(from, Math.min(from + limit, candidates.size()));
            List<EbaySellApiClient.OfferPriceQuantity> batch = slice.stream()
                    .map(m -> new EbaySellApiClient.OfferPriceQuantity(
                            m.getSku(), m.getOfferId(), null, properties.getDefaultCurrency(), 1, true))
                    .toList();
            try {
                Map<String, EbaySellApiClient.OfferUpdateResult> byOffer = new HashMap<>();
                for (EbaySellApiClient.OfferUpdateResult result : sellClient.bulkUpdatePriceQuantity(batch)) {
                    if (result != null && result.offerId() != null) {
                        byOffer.putIfAbsent(result.offerId(), result);
                    }
                }
                for (EbayListingDO candidate : slice) {
                    EbaySellApiClient.OfferUpdateResult result = byOffer.get(candidate.getOfferId());
                    if (result != null && result.success()) {
                        restockedSkus.add(candidate.getSku());
                    } else {
                        bulkFailed.add(candidate);
                    }
                }
            } catch (RuntimeException e) {
                log.warn("eBay整组重上架批量补库存失败，改逐个补库存, itemId:{}, groupKey:{}, {}",
                        itemId, groupKey, safeError(e));
                bulkFailed.addAll(slice);
            }
        }
        // 已撤下的 UNPUBLISHED offer 可能被 bulkUpdatePriceQuantity 拒绝，逐个用 Inventory API 更新库存项与 offer。
        String contentLanguage = properties.getDefaultContentLanguage();
        for (EbayListingDO candidate : bulkFailed) {
            try {
                sellClient.updateInventoryItemQuantity(candidate.getSku(), 1, contentLanguage);
                sellClient.updateOfferQuantity(candidate.getOfferId(), 1, contentLanguage);
                restockedSkus.add(candidate.getSku());
            } catch (RuntimeException e) {
                log.warn("eBay整组重上架逐个补库存失败, itemId:{}, sku:{}, {}", itemId, candidate.getSku(), safeError(e));
            }
        }
        if (restockedSkus.isEmpty()) {
            return null;
        }
        try {
            String listingId = sellClient.publishOfferByInventoryItemGroup(groupKey,
                    properties.getDefaultMarketplaceId());
            if (notBlank(listingId) && !listingId.equals(itemId)) {
                for (String sku : restockedSkus) {
                    try {
                        listingMapper.updatePriceAndQuantity(sku, null, 1);
                    } catch (Exception e) {
                        log.warn("eBay重上架补库存快照更新失败, sku:{}", sku, e);
                    }
                }
                log.info("eBay整组重新发布25004补库存({})后重试成功, oldItemId:{}, newItemId:{}",
                        restockedSkus.size(), itemId, listingId);
                return listingId;
            }
            return null;
        } catch (RuntimeException e) {
            log.warn("eBay整组补库存后重新发布仍失败, itemId:{}, groupKey:{}, {}", itemId, groupKey, safeError(e));
            return null;
        }
    }

    private void relink(String oldItemId, String newItemId) {
        try {
            listingMapper.relinkListing(oldItemId, newItemId);
        } catch (Exception e) {
            log.warn("eBay映射刊登号更新失败, {} -> {}", oldItemId, newItemId, e);
        }
    }

    // ==================== 修复脱钩刊登 ====================

    private record RebindCandidate(String itemId, String relinkFromId, String groupKey, boolean isGroup,
                                   List<String> groupVariantSkus, JSONObject groupPayload,
                                   boolean offerNeedsWithdraw,
                                   List<EbayListingDO> own, SellerListing liveListing) {
    }

    private record PreparedRebind(Map<String, SyncedSnapshot> synced,
                                  List<String> effectiveGroupVariantSkus,
                                  JSONObject effectiveGroupPayload,
                                  boolean groupRealigned) {
    }

    private record RealignedGroup(List<String> variantSkus, JSONObject groupPayload) {
    }

    /**
     * 清理真脱钩刊登：
     * 1. 拉取在售刊登（或按指定编号读取），筛出 RelistParentID 非空且本地有系统上架映射的条目，跳过同组存在多条在架刊登的冲突组；
     * 2. 用 Inventory API 逐条核验 offer 确实未绑定到当前在售刊登（0 Trading 额度）；
     * 3. 演练模式到此为止；正式模式下按 10 条/批先同步实时价格与库存回 offer，再用 EndItems 批量下架原刊登，
     *    下架后立即走 Inventory API 重新发布并更新本地 listingId 映射（绝不回退 RelistFixedPriceItem）。
     */
    void runRebindDecoupled(Long taskId, int maxCount, boolean dryRun, List<String> explicitItemIds,
                            AtomicBoolean cancelled) {
        int scanned = 0;
        int candidatesCount = 0;
        int confirmedCount = 0;
        int rebound = 0;
        int skipped = 0;
        int failed = 0;
        JSONObject progress = new JSONObject(true)
                .fluentPut("dryRun", dryRun)
                .fluentPut("scanned", 0)
                .fluentPut("candidates", 0)
                .fluentPut("confirmed", 0)
                .fluentPut("rebound", 0)
                .fluentPut("skipped", 0)
                .fluentPut("failed", 0);

        Map<String, SellerListing> activeById = new LinkedHashMap<>();
        List<String> candidateIds = new ArrayList<>();
        if (explicitItemIds == null || explicitItemIds.isEmpty()) {
            Instant now = clock.instant();
            List<SellerListing> activeList = new ArrayList<>();
            fetchWindow(taskId, now, now.plus(Duration.ofDays(ENDED_LOOKBACK_DAYS)), activeList, cancelled, progress,
                    "active");
            if (cancelled.get()) {
                finish(taskId, cancelled, 0, "已取消");
                return;
            }
            for (SellerListing listing : activeList) {
                if (listing.active() && notBlank(listing.itemId())) {
                    activeById.put(listing.itemId().trim(), listing);
                }
            }
            scanned = activeById.size();
            for (SellerListing listing : activeById.values()) {
                if (notBlank(listing.relistParentId())) {
                    candidateIds.add(listing.itemId().trim());
                }
            }
        } else {
            candidateIds.addAll(explicitItemIds);
            scanned = candidateIds.size();
            for (String itemId : candidateIds) {
                if (cancelled.get()) {
                    finish(taskId, cancelled, 0, "已取消");
                    return;
                }
                try {
                    SellerListing live = tradingClient.getItem(itemId);
                    if (live != null && live.active()) {
                        activeById.put(itemId, live);
                    }
                } catch (EbayQuotaExceededException e) {
                    throw e;
                } catch (RuntimeException e) {
                    log.warn("修复脱钩读取刊登实时信息失败, taskId:{}, itemId:{}, {}", taskId, itemId, safeError(e));
                }
            }
        }

        candidatesCount = candidateIds.size();
        progress.put("scanned", scanned);
        progress.put("candidates", candidatesCount);
        writeProgress(taskId, candidatesCount, 0, progress);

        if (candidateIds.isEmpty()) {
            finish(taskId, cancelled, 0, "未发现需要修复的脱钩刊登");
            return;
        }

        Map<String, List<EbayListingDO>> mappingsById = mappingsByListing(candidateIds);
        Set<String> parentLookup = new LinkedHashSet<>();
        for (String itemId : candidateIds) {
            if (!mappingsById.containsKey(itemId)) {
                SellerListing live = activeById.get(itemId);
                if (live != null && notBlank(live.relistParentId())) {
                    parentLookup.add(live.relistParentId().trim());
                }
            }
        }
        Map<String, List<EbayListingDO>> parentMappings = parentLookup.isEmpty()
                ? Map.of() : mappingsByListing(parentLookup);

        // 统计每个商品组在 eBay 当前活跃刊登数，避免对「同组多条在架」的复杂组做破坏性操作。
        Map<String, Set<String>> activeGroupListings = new HashMap<>();
        if (!activeById.isEmpty()) {
            try {
                for (EbayListingDO row : listingMapper.selectActive()) {
                    String lid = row.getListingId() == null ? null : row.getListingId().trim();
                    if (!notBlank(lid) || !activeById.containsKey(lid)) {
                        continue;
                    }
                    String gk = safeGroupKey(row);
                    if (gk != null) {
                        activeGroupListings.computeIfAbsent(gk, k -> new LinkedHashSet<>()).add(lid);
                    }
                }
            } catch (RuntimeException e) {
                log.warn("修复脱钩：读取本地在售映射用于冲突检测失败", e);
            }
        }

        // 预统计候选里每个 groupKey 出现次数（含 parentMapping 匹配到的条目）。
        Map<String, Set<String>> candidateGroupListings = new HashMap<>();
        Map<String, List<EbayListingDO>> resolvedOwn = new LinkedHashMap<>();
        Map<String, String> resolvedRelinkFrom = new HashMap<>();
        Map<String, String> resolvedGroupKey = new HashMap<>();
        for (String itemId : candidateIds) {
            List<EbayListingDO> own = mappingsById.get(itemId);
            String relinkFrom = itemId;
            if (own == null || own.isEmpty()) {
                SellerListing live = activeById.get(itemId);
                String parentId = live == null ? null : live.relistParentId();
                if (notBlank(parentId)) {
                    List<EbayListingDO> byParent = parentMappings.get(parentId.trim());
                    if (byParent != null && !byParent.isEmpty()
                            && byParent.stream().allMatch(m -> !"active".equalsIgnoreCase(m.getStatus()))) {
                        own = byParent;
                        relinkFrom = parentId.trim();
                    }
                }
                if ((own == null || own.isEmpty()) && live != null) {
                    List<EbayListingDO> bySku = resolveEndedMappingByLiveSkus(live);
                    if (!bySku.isEmpty()) {
                        own = bySku;
                        relinkFrom = bySku.get(0).getListingId().trim();
                    }
                }
            }
            if (own != null && !own.isEmpty()) {
                resolvedOwn.put(itemId, own);
                resolvedRelinkFrom.put(itemId, relinkFrom);
                String gk = safeGroupKey(own.get(0));
                if (gk != null) {
                    resolvedGroupKey.put(itemId, gk);
                    candidateGroupListings.computeIfAbsent(gk, k -> new LinkedHashSet<>()).add(itemId);
                }
            }
        }

        List<RebindCandidate> confirmed = new ArrayList<>();
        int checked = 0;
        for (String itemId : candidateIds) {
            if (cancelled.get()) {
                break;
            }
            if (maxCount > 0 && confirmedCount >= maxCount) {
                break;
            }
            checked++;
            SellerListing live = activeById.get(itemId);
            List<EbayListingDO> own = resolvedOwn.getOrDefault(itemId, List.of());
            if (own.isEmpty()) {
                skipped++;
                recordEnd(taskId, itemId, List.of(), "跳过(本地无系统上架映射)");
                updateRebindProgress(taskId, candidatesCount, checked, progress, scanned, candidatesCount,
                        confirmedCount, rebound, skipped, failed);
                continue;
            }
            String groupKey = resolvedGroupKey.get(itemId);
            if (!notBlank(groupKey)) {
                skipped++;
                recordEnd(taskId, itemId, own, "跳过(缺少货号或区域，无法确定商品组)");
                updateRebindProgress(taskId, candidatesCount, checked, progress, scanned, candidatesCount,
                        confirmedCount, rebound, skipped, failed);
                continue;
            }
            Set<String> allActiveInGroup = new LinkedHashSet<>(activeGroupListings.getOrDefault(groupKey, Set.of()));
            allActiveInGroup.addAll(candidateGroupListings.getOrDefault(groupKey, Set.of()));
            if (allActiveInGroup.size() > 1) {
                skipped++;
                recordEnd(taskId, itemId, own, "跳过(同商品组存在多条在架刊登: " + String.join(",", allActiveInGroup) + ")");
                updateRebindProgress(taskId, candidatesCount, checked, progress, scanned, candidatesCount,
                        confirmedCount, rebound, skipped, failed);
                continue;
            }
            if (live != null && !live.variations().isEmpty()
                    && live.variations().stream().allMatch(v -> v.available() <= 0)) {
                skipped++;
                recordEnd(taskId, itemId, own, "跳过(当前全部尺码库存为0，避免误恢复有货)");
                updateRebindProgress(taskId, candidatesCount, checked, progress, scanned, candidatesCount,
                        confirmedCount, rebound, skipped, failed);
                continue;
            }
            List<EbayListingDO> withOffer = own.stream()
                    .filter(m -> notBlank(m.getSku()) && notBlank(m.getOfferId()))
                    .toList();
            if (withOffer.isEmpty()) {
                skipped++;
                recordEnd(taskId, itemId, own, "跳过(缺少有效SKU或offerId)");
                updateRebindProgress(taskId, candidatesCount, checked, progress, scanned, candidatesCount,
                        confirmedCount, rebound, skipped, failed);
                continue;
            }

            // 用 Inventory API 核验是否真脱钩，以及商品组/offer 是否存在（0 Trading 额度）
            boolean isGroup;
            List<String> groupVariantSkus;
            JSONObject groupPayload;
            try {
                Optional<JSONObject> groupOpt = sellClient.getInventoryItemGroup(groupKey);
                isGroup = groupOpt.isPresent();
                groupPayload = groupOpt.orElse(null);
                groupVariantSkus = extractVariantSkus(groupPayload);
            } catch (RuntimeException e) {
                failed++;
                recordEnd(taskId, itemId, own, "核验商品组失败(" + safeError(e) + ")");
                updateRebindProgress(taskId, candidatesCount, checked, progress, scanned, candidatesCount,
                        confirmedCount, rebound, skipped, failed);
                continue;
            }
            if (!isGroup && withOffer.size() > 1) {
                skipped++;
                recordEnd(taskId, itemId, own, "跳过(eBay商品组不存在，无法整组重绑)");
                updateRebindProgress(taskId, candidatesCount, checked, progress, scanned, candidatesCount,
                        confirmedCount, rebound, skipped, failed);
                continue;
            }

            JSONObject sampleOffer;
            try {
                sampleOffer = fetchFirstExistingOffer(withOffer);
            } catch (RuntimeException e) {
                failed++;
                recordEnd(taskId, itemId, own, "核验offer失败(" + safeError(e) + ")");
                updateRebindProgress(taskId, candidatesCount, checked, progress, scanned, candidatesCount,
                        confirmedCount, rebound, skipped, failed);
                continue;
            }
            if (sampleOffer == null) {
                skipped++;
                recordEnd(taskId, itemId, own, "跳过(eBay侧Inventory offer不存在)");
                updateRebindProgress(taskId, candidatesCount, checked, progress, scanned, candidatesCount,
                        confirmedCount, rebound, skipped, failed);
                continue;
            }

            String offerStatus = sampleOffer.getString("status");
            JSONObject offerListing = sampleOffer.getJSONObject("listing");
            String offerListingId = offerListing == null ? null : offerListing.getString("listingId");
            String offerListingStatus = offerListing == null ? null : offerListing.getString("listingStatus");
            boolean offerNeedsWithdraw = false;
            if ("PUBLISHED".equalsIgnoreCase(offerStatus)) {
                if (itemId.equals(offerListingId)) {
                    skipped++;
                    recordEnd(taskId, itemId, own, "跳过(offer已绑定当前刊登，无需修复)");
                    updateRebindProgress(taskId, candidatesCount, checked, progress, scanned, candidatesCount,
                            confirmedCount, rebound, skipped, failed);
                    continue;
                }
                if (notBlank(offerListingId) && (activeById.containsKey(offerListingId)
                        || "ACTIVE".equalsIgnoreCase(offerListingStatus)
                        || "OUT_OF_STOCK".equalsIgnoreCase(offerListingStatus))) {
                    skipped++;
                    recordEnd(taskId, itemId, own, "跳过(offer仍绑定在另一在架刊登 " + offerListingId + ")");
                    updateRebindProgress(taskId, candidatesCount, checked, progress, scanned, candidatesCount,
                            confirmedCount, rebound, skipped, failed);
                    continue;
                }
                offerNeedsWithdraw = true;
            }

            confirmedCount++;
            if (dryRun) {
                recordEnd(taskId, itemId, own, "确认脱钩(演练模式未改动，可重绑)");
            } else {
                confirmed.add(new RebindCandidate(itemId, resolvedRelinkFrom.get(itemId), groupKey, isGroup,
                        groupVariantSkus, groupPayload, offerNeedsWithdraw, own, live));
            }
            updateRebindProgress(taskId, candidatesCount, checked, progress, scanned, candidatesCount,
                    confirmedCount, rebound, skipped, failed);
        }

        if (dryRun || cancelled.get() || confirmed.isEmpty()) {
            updateRebindProgress(taskId, candidatesCount, checked, progress, scanned, candidatesCount,
                    confirmedCount, rebound, skipped, failed);
            finish(taskId, cancelled, failed, dryRun
                    ? "演练扫描完成：确认脱钩 " + confirmedCount + "，跳过 " + skipped + "，失败 " + failed
                    : "修复脱钩完成：成功 " + rebound + "，跳过 " + skipped + "，失败 " + failed);
            return;
        }

        // 正式执行：按 10 条/批先同步实时价与库存回 Inventory offer，再批量 EndItems 下架原刊登并立即重发布
        int processedConfirmed = 0;
        for (int from = 0; from < confirmed.size() && !cancelled.get();
             from += EbayTradingApiClient.END_ITEMS_LIMIT) {
            List<RebindCandidate> wave = confirmed.subList(from,
                    Math.min(from + EbayTradingApiClient.END_ITEMS_LIMIT, confirmed.size()));
            List<RebindCandidate> readyToEnd = new ArrayList<>();
            Map<String, PreparedRebind> preparedByItem = new HashMap<>();

            for (RebindCandidate candidate : wave) {
                if (cancelled.get()) {
                    break;
                }
                try {
                    PreparedRebind prepared = prepareInventoryForRebind(candidate);
                    if (prepared.synced().isEmpty()) {
                        failed++;
                        recordEnd(taskId, candidate.itemId(), candidate.own(),
                                "同步Inventory offer失败(无可用offer)，未下架原刊登");
                    } else {
                        preparedByItem.put(candidate.itemId(), prepared);
                        readyToEnd.add(candidate);
                    }
                } catch (RuntimeException e) {
                    failed++;
                    recordEnd(taskId, candidate.itemId(), candidate.own(),
                            "同步Inventory offer失败，未下架原刊登(" + safeError(e) + ")");
                    log.warn("修复脱钩同步offer失败，保留原刊登, taskId:{}, itemId:{}, {}",
                            taskId, candidate.itemId(), safeError(e));
                }
            }
            if (cancelled.get() || readyToEnd.isEmpty()) {
                processedConfirmed += wave.size();
                updateRebindProgress(taskId, confirmed.size(), processedConfirmed, progress, scanned, candidatesCount,
                        confirmedCount, rebound, skipped, failed);
                continue;
            }

            List<String> endBatch = readyToEnd.stream().map(RebindCandidate::itemId).toList();
            Map<String, EbayTradingApiClient.EndItemResult> endResults = new HashMap<>();
            try {
                for (EbayTradingApiClient.EndItemResult r : tradingClient.endItems(endBatch)) {
                    endResults.put(r.itemId(), r);
                }
            } catch (EbayQuotaExceededException e) {
                for (RebindCandidate c : readyToEnd) {
                    failed++;
                    recordEnd(taskId, c.itemId(), c.own(), "下架原刊登触发Trading限流，中止(" + safeError(e) + ")");
                }
                updateRebindProgress(taskId, confirmed.size(), processedConfirmed + wave.size(), progress,
                        scanned, candidatesCount, confirmedCount, rebound, skipped, failed);
                taskMapper.updateTaskFailed(taskId, "修复脱钩中途触发Trading限流：已成功 " + rebound + "，" + safeError(e));
                return;
            } catch (RuntimeException e) {
                log.warn("修复脱钩批量下架异常, taskId:{}, itemIds:{}", taskId, endBatch, e);
                for (RebindCandidate c : readyToEnd) {
                    failed++;
                    recordEnd(taskId, c.itemId(), c.own(), "批量下架原刊登失败(" + safeError(e) + ")");
                }
                processedConfirmed += wave.size();
                updateRebindProgress(taskId, confirmed.size(), processedConfirmed, progress, scanned, candidatesCount,
                        confirmedCount, rebound, skipped, failed);
                continue;
            }

            for (RebindCandidate candidate : readyToEnd) {
                EbayTradingApiClient.EndItemResult endResult = endResults.get(candidate.itemId());
                if (endResult == null || (!endResult.ended() && !endResult.alreadyEnded())) {
                    failed++;
                    String err = endResult == null ? "未返回下架结果" : endResult.error();
                    recordEnd(taskId, candidate.itemId(), candidate.own(), "下架原脱钩刊登失败(" + err + ")");
                    continue;
                }
                String newItemId = null;
                String recordedOfferOrItemId = null;
                String resultText;
                try {
                    PreparedRebind prepared = preparedByItem.get(candidate.itemId());
                    newItemId = republishAfterEndForRebind(candidate, prepared);
                    recordedOfferOrItemId = newItemId;
                    relink(candidate.relinkFromId(), newItemId);
                    updateSyncedLocalSnapshots(prepared == null ? Map.of() : prepared.synced());
                    rebound++;
                    resultText = "修复成功，新编号 " + newItemId;
                } catch (Exception e) {
                    failed++;
                    markEnded(candidate.itemId());
                    String restoredId = tryRestoreEndedListing(candidate.itemId());
                    if (notBlank(restoredId)) {
                        recordedOfferOrItemId = restoredId;
                        resultText = "原刊登已下架，Inventory重发布失败(" + safeError(e) + ")；已自动恢复原刊登，新编号 " + restoredId;
                    } else {
                        resultText = "原刊登已下架，Inventory重发布失败(" + safeError(e) + ")";
                    }
                    log.warn("修复脱钩下架后重发布失败, taskId:{}, oldItemId:{}, groupKey:{}, restoredId:{}",
                            taskId, candidate.itemId(), candidate.groupKey(), restoredId, e);
                }
                TaskItemDO item = recordEnd(taskId, candidate.itemId(), candidate.own(), resultText);
                if (recordedOfferOrItemId != null && item != null) {
                    item.setOfferId(recordedOfferOrItemId);
                    taskItemMapper.updateById(item);
                }
            }
            processedConfirmed += wave.size();
            updateRebindProgress(taskId, confirmed.size(), processedConfirmed, progress, scanned, candidatesCount,
                    confirmedCount, rebound, skipped, failed);
        }

        finish(taskId, cancelled, failed, "修复脱钩完成：成功 " + rebound + "，跳过 " + skipped + "，失败 " + failed);
    }

    private record SyncedSnapshot(BigDecimal price, Integer quantity) {
    }

    private PreparedRebind prepareInventoryForRebind(RebindCandidate candidate) {
        if (candidate.offerNeedsWithdraw()) {
            try {
                if (candidate.isGroup()) {
                    sellClient.withdrawOfferByInventoryItemGroup(candidate.groupKey(),
                            properties.getDefaultMarketplaceId());
                } else {
                    sellClient.withdrawOffer(candidate.own().get(0).getOfferId());
                }
            } catch (RuntimeException e) {
                log.warn("修复脱钩预撤回旧offer失败（继续尝试同步）, itemId:{}, {}", candidate.itemId(), safeError(e));
            }
        }
        Map<String, ListingVariation> liveBySku = new HashMap<>();
        if (candidate.liveListing() != null) {
            for (ListingVariation variation : candidate.liveListing().variations()) {
                if (notBlank(variation.sku())) {
                    liveBySku.put(variation.sku().trim(), variation);
                }
            }
        }
        String contentLanguage = properties.getDefaultContentLanguage();
        String currency = properties.getDefaultCurrency();
        EbayProperties.ListingSettings policyDefaults = resolveRebindPolicies(candidate.own());
        Map<String, SyncedSnapshot> synced = new LinkedHashMap<>();
        Set<String> coveredSkus = new LinkedHashSet<>();
        RuntimeException lastError = null;
        for (EbayListingDO mapping : candidate.own()) {
            if (!notBlank(mapping.getSku()) || !notBlank(mapping.getOfferId())) {
                continue;
            }
            String sku = mapping.getSku().trim();
            coveredSkus.add(sku);
            ListingVariation liveVar = liveBySku.get(sku);
            BigDecimal targetPrice = liveVar != null && liveVar.price() != null
                    && liveVar.price().compareTo(BigDecimal.ZERO) > 0
                    ? liveVar.price()
                    : (mapping.getPrice() != null && mapping.getPrice().compareTo(BigDecimal.ZERO) > 0
                    ? mapping.getPrice() : null);
            Integer targetQty = liveVar != null
                    ? Integer.valueOf(liveVar.available())
                    : (mapping.getQuantity() != null && mapping.getQuantity() >= 0 ? mapping.getQuantity() : null);
            try {
                if (targetQty != null) {
                    sellClient.updateInventoryItemQuantity(sku, targetQty, contentLanguage);
                }
                if (targetPrice != null || targetQty != null || policyDefaults != null) {
                    sellClient.updateOfferPriceAndQuantity(mapping.getOfferId().trim(), targetPrice, currency,
                            targetQty, contentLanguage, policyDefaults, false);
                }
                synced.put(sku, new SyncedSnapshot(targetPrice, targetQty));
            } catch (RuntimeException e) {
                lastError = e;
                log.warn("修复脱钩同步单SKU offer失败, itemId:{}, sku:{}, {}",
                        candidate.itemId(), sku, safeError(e));
            }
        }
        if (synced.isEmpty() && lastError != null) {
            throw lastError;
        }
        List<String> effectiveGroupSkus = candidate.groupVariantSkus() == null
                ? List.of() : candidate.groupVariantSkus();
        JSONObject effectiveGroupPayload = candidate.groupPayload();
        boolean groupRealigned = false;
        if (candidate.isGroup() && !synced.isEmpty() && effectiveGroupPayload != null
                && !effectiveGroupSkus.isEmpty()
                && !new LinkedHashSet<>(effectiveGroupSkus).containsAll(synced.keySet())) {
            RealignedGroup realigned = realignInventoryGroupForRebind(candidate, synced, contentLanguage);
            effectiveGroupSkus = realigned.variantSkus();
            effectiveGroupPayload = realigned.groupPayload();
            groupRealigned = true;
        }
        if (candidate.isGroup() && !groupRealigned && policyDefaults != null && !effectiveGroupSkus.isEmpty()) {
            syncExtraGroupOffersPolicies(candidate, effectiveGroupSkus, coveredSkus, policyDefaults, false);
        }
        return new PreparedRebind(synced, effectiveGroupSkus, effectiveGroupPayload, groupRealigned);
    }

    /**
     * 当商品组当前的 variantSKUs 已被同货号另一套尺码覆盖、未包含当前在售 own SKU 时，
     * 先核验所有将被移出的旧 SKU 均不处于 PUBLISHED/在售状态，再按当前 own SKU 安全重建商品组。
     * 该步骤在下架原刊登之前执行，失败时原在售刊登不受影响。
     */
    private RealignedGroup realignInventoryGroupForRebind(RebindCandidate candidate,
                                                          Map<String, SyncedSnapshot> synced,
                                                          String contentLanguage) {
        String marketplaceId = properties.getDefaultMarketplaceId();
        for (String oldSku : candidate.groupVariantSkus()) {
            if (!notBlank(oldSku) || synced.containsKey(oldSku.trim())) {
                continue;
            }
            List<JSONObject> offers = sellClient.getOffersBySku(oldSku.trim());
            if (offers == null) {
                continue;
            }
            for (JSONObject offer : offers) {
                if (offer == null) {
                    continue;
                }
                String offerMarketplace = offer.getString("marketplaceId");
                if (notBlank(marketplaceId) && notBlank(offerMarketplace)
                        && !marketplaceId.equalsIgnoreCase(offerMarketplace.trim())) {
                    continue;
                }
                if (isOfferPublishedOrActive(offer)) {
                    throw new IllegalStateException("商品组旧SKU仍处于PUBLISHED状态，拒绝覆盖重建: " + oldSku.trim());
                }
            }
        }
        Map<String, JSONObject> itemsBySku = new LinkedHashMap<>();
        for (String sku : synced.keySet()) {
            Optional<JSONObject> itemOpt = sellClient.getInventoryItem(sku);
            if (itemOpt != null && itemOpt.isPresent()) {
                itemsBySku.put(sku, itemOpt.get());
            }
        }
        if (itemsBySku.isEmpty()) {
            throw new IllegalStateException("未能读取到待重建商品组的库存项");
        }
        String originalSpecName = extractFirstVariesByName(candidate.groupPayload());
        List<String> candidateNames = new ArrayList<>();
        if (notBlank(originalSpecName)) {
            candidateNames.add(originalSpecName.trim());
        }
        for (String fallback : List.of("US Shoe Size", "US Size", "EU Shoe Size", "EU Size",
                "UK Shoe Size", "Shoe Size", "Size")) {
            if (candidateNames.stream().noneMatch(n -> n.equalsIgnoreCase(fallback))) {
                candidateNames.add(fallback);
            }
        }
        String chosenSpecName = null;
        int bestCoverage = 0;
        int bestDistinct = 0;
        for (String name : candidateNames) {
            int coverage = 0;
            Set<String> distinct = new LinkedHashSet<>();
            String matchedExactKey = null;
            for (JSONObject item : itemsBySku.values()) {
                Map.Entry<String, String> found = extractInventoryItemAspect(item, name);
                if (found != null && notBlank(found.getValue())) {
                    coverage++;
                    distinct.add(found.getValue());
                    if (matchedExactKey == null) {
                        matchedExactKey = found.getKey();
                    }
                }
            }
            if (coverage > bestCoverage
                    || (coverage == bestCoverage && coverage > 0 && distinct.size() > bestDistinct)) {
                bestCoverage = coverage;
                bestDistinct = distinct.size();
                chosenSpecName = matchedExactKey != null ? matchedExactKey : name;
            }
            if (notBlank(originalSpecName) && name.equalsIgnoreCase(originalSpecName)
                    && coverage == itemsBySku.size()) {
                break;
            }
        }
        if (!notBlank(chosenSpecName) || bestCoverage == 0) {
            throw new IllegalStateException("未能从库存项提取有效变体尺码属性，无法重建商品组");
        }
        Map<String, String> valueToSku = new LinkedHashMap<>();
        for (Map.Entry<String, JSONObject> entry : itemsBySku.entrySet()) {
            String sku = entry.getKey();
            Map.Entry<String, String> found = extractInventoryItemAspect(entry.getValue(), chosenSpecName);
            String val = found == null ? null : found.getValue();
            if (!notBlank(val)) {
                continue;
            }
            String existingSku = valueToSku.get(val);
            if (existingSku == null) {
                valueToSku.put(val, sku);
            } else {
                SyncedSnapshot curSnap = synced.get(sku);
                SyncedSnapshot prevSnap = synced.get(existingSku);
                boolean curInStock = curSnap != null && curSnap.quantity() != null && curSnap.quantity() > 0;
                boolean prevInStock = prevSnap != null && prevSnap.quantity() != null && prevSnap.quantity() > 0;
                if (curInStock && !prevInStock) {
                    valueToSku.put(val, sku);
                }
            }
        }
        if (valueToSku.isEmpty()) {
            throw new IllegalStateException("重建商品组缺少有效变体值");
        }
        List<String> rebuiltSkus = new ArrayList<>(valueToSku.values());
        List<String> rebuiltValues = new ArrayList<>(valueToSku.keySet());
        JSONObject rebuiltPayload = copyWritableGroupPayload(candidate.groupPayload());
        rebuiltPayload.put("variantSKUs", new JSONArray(new ArrayList<>(rebuiltSkus)));
        JSONObject spec = new JSONObject(true);
        spec.put("name", chosenSpecName);
        spec.put("values", new JSONArray(new ArrayList<>(rebuiltValues)));
        JSONObject variesBy = new JSONObject(true);
        variesBy.put("specifications", new JSONArray().fluentAdd(spec));
        rebuiltPayload.put("variesBy", variesBy);
        JSONObject groupAspects = rebuiltPayload.getJSONObject("aspects");
        if (groupAspects != null) {
            List<String> toRemove = new ArrayList<>();
            for (String key : groupAspects.keySet()) {
                if (key != null && key.equalsIgnoreCase(chosenSpecName)) {
                    toRemove.add(key);
                }
            }
            for (String key : toRemove) {
                groupAspects.remove(key);
            }
        }
        log.info("修复脱钩检测到商品组SKU与在售映射不一致，重建商品组, itemId:{}, groupKey:{}, spec:{}, oldSkus:{}, newSkus:{}",
                candidate.itemId(), candidate.groupKey(), chosenSpecName,
                candidate.groupVariantSkus().size(), rebuiltSkus.size());
        sellClient.deleteInventoryItemGroup(candidate.groupKey());
        sellClient.createOrReplaceInventoryItemGroup(candidate.groupKey(), rebuiltPayload, contentLanguage);
        return new RealignedGroup(List.copyOf(rebuiltSkus), rebuiltPayload);
    }

    private String republishAfterEndForRebind(RebindCandidate candidate, PreparedRebind prepared) {
        boolean policyRefreshed = false;
        boolean groupRepaired = false;
        boolean groupRealigned = prepared != null && prepared.groupRealigned();
        boolean restocked = false;
        List<String> effectiveGroupSkus = prepared != null && prepared.effectiveGroupVariantSkus() != null
                ? prepared.effectiveGroupVariantSkus()
                : candidate.groupVariantSkus();
        JSONObject effectiveGroupPayload = prepared != null && prepared.effectiveGroupPayload() != null
                ? prepared.effectiveGroupPayload()
                : candidate.groupPayload();
        while (true) {
            try {
                return publishCandidateOnce(candidate);
            } catch (RuntimeException e) {
                if (!policyRefreshed && isPolicyPublishFailure(e)) {
                    EbayProperties.ListingSettings policyDefaults = resolveRebindPolicies(candidate.own());
                    if (policyDefaults != null) {
                        policyRefreshed = true;
                        log.info("修复脱钩重发布命中政策错误，强制刷新区域政策后重试, itemId:{}, groupKey:{}, err:{}",
                                candidate.itemId(), candidate.groupKey(), safeError(e));
                        refreshAllCandidatePolicies(candidate, effectiveGroupSkus, policyDefaults);
                        continue;
                    }
                }
                if (!groupRealigned && candidate.isGroup() && isVariationSpecPublishFailure(e)
                        && prepared != null && !prepared.synced().isEmpty()
                        && isRecreateableGroupPayload(effectiveGroupPayload)) {
                    groupRealigned = true;
                    groupRepaired = true;
                    log.warn("修复脱钩重发布命中25013变体规格冲突，按在售SKU去重重建商品组后重试, itemId:{}, groupKey:{}, err:{}",
                            candidate.itemId(), candidate.groupKey(), safeError(e));
                    RealignedGroup realigned = realignInventoryGroupForRebind(
                            candidate, prepared.synced(), properties.getDefaultContentLanguage());
                    effectiveGroupSkus = realigned.variantSkus();
                    effectiveGroupPayload = realigned.groupPayload();
                    continue;
                }
                if (!groupRepaired && candidate.isGroup() && isCorruptedGroupPublishFailure(e)
                        && isRecreateableGroupPayload(effectiveGroupPayload)) {
                    groupRepaired = true;
                    log.warn("修复脱钩重发布命中25001/500，删除并重建商品组后重试, itemId:{}, groupKey:{}, err:{}",
                            candidate.itemId(), candidate.groupKey(), safeError(e));
                    JSONObject writablePayload = copyWritableGroupPayload(effectiveGroupPayload);
                    sellClient.deleteInventoryItemGroup(candidate.groupKey());
                    sellClient.createOrReplaceInventoryItemGroup(candidate.groupKey(), writablePayload,
                            properties.getDefaultContentLanguage());
                    continue;
                }
                if (!restocked && isZeroQuantityPublishFailure(e)) {
                    restocked = true;
                    String retried = retryPublishAfterZeroQuantity(candidate);
                    if (notBlank(retried)) {
                        return retried;
                    }
                }
                throw e;
            }
        }
    }

    private String publishCandidateOnce(RebindCandidate candidate) {
        if (candidate.isGroup()) {
            String listingId = sellClient.publishOfferByInventoryItemGroup(candidate.groupKey(),
                    properties.getDefaultMarketplaceId());
            if (notBlank(listingId) && !listingId.equals(candidate.itemId())) {
                return listingId;
            }
            throw new IllegalStateException("publishOfferByInventoryItemGroup未返回新刊登号(" + listingId + ")");
        }
        EbayListingDO only = candidate.own().get(0);
        String listingId = sellClient.publishOffer(only.getOfferId().trim());
        if (notBlank(listingId) && !listingId.equals(candidate.itemId())) {
            return listingId;
        }
        throw new IllegalStateException("publishOffer未返回新刊登号(" + listingId + ")");
    }

    private String retryPublishAfterZeroQuantity(RebindCandidate candidate) {
        if (candidate.isGroup()) {
            return restockAndRepublish(candidate.itemId(), candidate.groupKey(), candidate.own());
        }
        EbayListingDO only = candidate.own().get(0);
        String lang = properties.getDefaultContentLanguage();
        sellClient.updateInventoryItemQuantity(only.getSku().trim(), 1, lang);
        sellClient.updateOfferQuantity(only.getOfferId().trim(), 1, lang);
        String retried = sellClient.publishOffer(only.getOfferId().trim());
        return notBlank(retried) && !retried.equals(candidate.itemId()) ? retried : null;
    }

    private void refreshAllCandidatePolicies(RebindCandidate candidate, List<String> effectiveGroupSkus,
                                             EbayProperties.ListingSettings policyDefaults) {
        String contentLanguage = properties.getDefaultContentLanguage();
        Set<String> coveredSkus = new LinkedHashSet<>();
        for (EbayListingDO mapping : candidate.own()) {
            if (!notBlank(mapping.getSku()) || !notBlank(mapping.getOfferId())) {
                continue;
            }
            coveredSkus.add(mapping.getSku().trim());
            try {
                sellClient.updateOfferPriceAndQuantity(mapping.getOfferId().trim(), null, null, null,
                        contentLanguage, policyDefaults, true);
            } catch (RuntimeException e) {
                log.warn("修复脱钩强制刷新offer政策失败, itemId:{}, offerId:{}, {}",
                        candidate.itemId(), mapping.getOfferId(), safeError(e));
            }
        }
        if (candidate.isGroup() && effectiveGroupSkus != null && !effectiveGroupSkus.isEmpty()) {
            syncExtraGroupOffersPolicies(candidate, effectiveGroupSkus, coveredSkus, policyDefaults, true);
        }
    }

    private void syncExtraGroupOffersPolicies(RebindCandidate candidate, List<String> groupVariantSkus,
                                              Set<String> coveredSkus,
                                              EbayProperties.ListingSettings policyDefaults, boolean forceOverwrite) {
        String contentLanguage = properties.getDefaultContentLanguage();
        String marketplaceId = properties.getDefaultMarketplaceId();
        for (String extraSku : groupVariantSkus) {
            if (!notBlank(extraSku) || coveredSkus.contains(extraSku.trim())) {
                continue;
            }
            try {
                List<JSONObject> offers = sellClient.getOffersBySku(extraSku.trim());
                if (offers == null) {
                    continue;
                }
                for (JSONObject offer : offers) {
                    String offerId = offer == null ? null : offer.getString("offerId");
                    String offerMarketplace = offer == null ? null : offer.getString("marketplaceId");
                    if (!notBlank(offerId)) {
                        continue;
                    }
                    if (notBlank(marketplaceId) && notBlank(offerMarketplace)
                            && !marketplaceId.equalsIgnoreCase(offerMarketplace.trim())) {
                        continue;
                    }
                    sellClient.updateOfferPriceAndQuantity(offerId.trim(), null, null, null,
                            contentLanguage, policyDefaults, forceOverwrite);
                }
            } catch (RuntimeException e) {
                log.warn("修复脱钩补齐组内额外SKU offer政策失败, itemId:{}, sku:{}, {}",
                        candidate.itemId(), extraSku, safeError(e));
            }
        }
    }

    private static boolean isOfferPublishedOrActive(JSONObject offer) {
        if (offer == null) {
            return false;
        }
        if ("PUBLISHED".equalsIgnoreCase(offer.getString("status"))) {
            return true;
        }
        JSONObject listing = offer.getJSONObject("listing");
        String listingStatus = listing == null ? null : listing.getString("listingStatus");
        return "ACTIVE".equalsIgnoreCase(listingStatus) || "OUT_OF_STOCK".equalsIgnoreCase(listingStatus);
    }

    private static boolean isCorruptedGroupPublishFailure(Throwable e) {
        String msg = e == null ? null : e.getMessage();
        if (!notBlank(msg)) {
            return false;
        }
        return msg.contains("25001") || msg.contains("HTTP 500");
    }

    private static boolean isVariationSpecPublishFailure(Throwable e) {
        String msg = e == null ? null : e.getMessage();
        return notBlank(msg) && msg.contains("25013");
    }

    private static boolean isRecreateableGroupPayload(JSONObject groupPayload) {
        return groupPayload != null && !groupPayload.isEmpty() && !extractVariantSkus(groupPayload).isEmpty();
    }

    private static JSONObject copyWritableGroupPayload(JSONObject group) {
        JSONObject copy = new JSONObject(true);
        if (group == null) {
            return copy;
        }
        JSONObject cloned = JSONObject.parseObject(group.toJSONString());
        for (String field : List.of("title", "subtitle", "description", "imageUrls", "aspects",
                "variantSKUs", "variesBy", "videoIds")) {
            if (cloned.containsKey(field) && cloned.get(field) != null) {
                copy.put(field, cloned.get(field));
            }
        }
        return copy;
    }

    private static String extractFirstVariesByName(JSONObject group) {
        if (group == null) {
            return null;
        }
        JSONObject variesBy = group.getJSONObject("variesBy");
        JSONArray specs = variesBy == null ? null : variesBy.getJSONArray("specifications");
        if (specs == null || specs.isEmpty()) {
            return null;
        }
        JSONObject first = specs.getJSONObject(0);
        String name = first == null ? null : first.getString("name");
        return notBlank(name) ? name.trim() : null;
    }

    private static Map.Entry<String, String> extractInventoryItemAspect(JSONObject item, String aspectName) {
        if (item == null || !notBlank(aspectName)) {
            return null;
        }
        JSONObject product = item.getJSONObject("product");
        JSONObject aspects = product == null ? null : product.getJSONObject("aspects");
        if (aspects == null || aspects.isEmpty()) {
            return null;
        }
        String matchedKey = aspects.containsKey(aspectName) ? aspectName : null;
        if (matchedKey == null) {
            for (String key : aspects.keySet()) {
                if (key != null && key.equalsIgnoreCase(aspectName)) {
                    matchedKey = key;
                    break;
                }
            }
        }
        if (matchedKey == null) {
            return null;
        }
        JSONArray values = aspects.getJSONArray(matchedKey);
        if (values == null || values.isEmpty()) {
            return null;
        }
        for (int i = 0; i < values.size(); i++) {
            String val = values.getString(i);
            if (notBlank(val)) {
                return Map.entry(matchedKey, val.trim());
            }
        }
        return null;
    }

    private String tryRestoreEndedListing(String endedItemId) {
        try {
            String restored = tradingClient.relistFixedPriceItem(endedItemId);
            return notBlank(restored) ? restored.trim() : null;
        } catch (RuntimeException restoreErr) {
            log.warn("修复脱钩重发布失败后自动恢复原刊登失败, oldItemId:{}, {}", endedItemId, safeError(restoreErr));
            return null;
        }
    }

    private EbayProperties.ListingSettings resolveRebindPolicies(List<EbayListingDO> own) {
        if (own == null || own.isEmpty()) {
            return null;
        }
        EbayListingRegion region = EbayListingRegion.fromCode(own.get(0).getRegion());
        EbayProperties.ListingSettings settings = properties.listingSettings(region);
        if (settings == null) {
            return null;
        }
        if (!notBlank(settings.merchantLocationKey()) && !notBlank(settings.fulfillmentPolicyId())
                && !notBlank(settings.paymentPolicyId()) && !notBlank(settings.returnPolicyId())) {
            return null;
        }
        return settings;
    }

    private static boolean isPolicyPublishFailure(Throwable e) {
        String msg = e == null ? null : e.getMessage();
        if (!notBlank(msg)) {
            return false;
        }
        return msg.contains("25007") || msg.contains("25008") || msg.contains("25009")
                || msg.contains("Fulfillment policy") || msg.contains("Payment policy")
                || msg.contains("Return policy");
    }

    private static List<String> extractVariantSkus(JSONObject group) {
        if (group == null) {
            return List.of();
        }
        com.alibaba.fastjson.JSONArray arr = group.getJSONArray("variantSKUs");
        if (arr == null || arr.isEmpty()) {
            return List.of();
        }
        List<String> result = new ArrayList<>();
        for (int i = 0; i < arr.size(); i++) {
            String sku = arr.getString(i);
            if (notBlank(sku)) {
                result.add(sku.trim());
            }
        }
        return List.copyOf(result);
    }

    /**
     * 多次 RelistFixedPriceItem 链式重上架（A -> B -> C）时，C 的 RelistParentID 是 B 而本地库里仍记录 A（ended）。
     * 通过在售刊登里的 SKU 回查本地已结束映射：仅当所有命中的本地行唯一指向同一组、同一个已结束旧刊登号时才采用。
     */
    private List<EbayListingDO> resolveEndedMappingByLiveSkus(SellerListing live) {
        Set<String> skus = new LinkedHashSet<>();
        if (notBlank(live.sku())) {
            skus.add(live.sku().trim());
        }
        for (ListingVariation v : live.variations()) {
            if (notBlank(v.sku())) {
                skus.add(v.sku().trim());
            }
        }
        if (skus.isEmpty()) {
            return List.of();
        }
        List<EbayListingDO> matched;
        try {
            matched = listingMapper.selectBySkus(new ArrayList<>(skus));
        } catch (RuntimeException e) {
            log.warn("修复脱钩按SKU回查本地映射失败, itemId:{}, {}", live.itemId(), safeError(e));
            return List.of();
        }
        if (matched == null || matched.isEmpty()) {
            return List.of();
        }
        Set<String> listingIds = new LinkedHashSet<>();
        Set<String> groupKeys = new LinkedHashSet<>();
        for (EbayListingDO row : matched) {
            if (!notBlank(row.getListingId()) || "active".equalsIgnoreCase(row.getStatus())) {
                return List.of();
            }
            String gk = safeGroupKey(row);
            if (!notBlank(gk)) {
                return List.of();
            }
            listingIds.add(row.getListingId().trim());
            groupKeys.add(gk);
        }
        if (listingIds.size() != 1 || groupKeys.size() != 1) {
            return List.of();
        }
        String oldListingId = listingIds.iterator().next();
        List<EbayListingDO> full = listingMapper.selectByListingIds(List.of(oldListingId));
        List<EbayListingDO> candidates = (full != null && !full.isEmpty()) ? full : matched;
        if (candidates.stream().anyMatch(m -> "active".equalsIgnoreCase(m.getStatus()))) {
            return List.of();
        }
        return candidates;
    }

    private JSONObject fetchFirstExistingOffer(List<EbayListingDO> withOffer) {
        for (EbayListingDO mapping : withOffer) {
            try {
                JSONObject offer = sellClient.getOffer(mapping.getOfferId().trim());
                if (offer != null) {
                    return offer;
                }
            } catch (EbayApiException e) {
                if (e.getMessage() != null && e.getMessage().contains("HTTP 404")) {
                    continue;
                }
                throw e;
            }
        }
        return null;
    }

    private void updateSyncedLocalSnapshots(Map<String, SyncedSnapshot> synced) {
        for (Map.Entry<String, SyncedSnapshot> entry : synced.entrySet()) {
            SyncedSnapshot snap = entry.getValue();
            if (snap.price() == null && snap.quantity() == null) {
                continue;
            }
            try {
                listingMapper.updatePriceAndQuantity(entry.getKey(), snap.price(), snap.quantity());
            } catch (Exception e) {
                log.warn("修复脱钩本地快照更新失败, sku:{}", entry.getKey(), e);
            }
        }
    }

    private void updateRebindProgress(Long taskId, int total, int done, JSONObject progress,
                                      int scanned, int candidates, int confirmed,
                                      int rebound, int skipped, int failed) {
        progress.put("scanned", scanned);
        progress.put("candidates", candidates);
        progress.put("confirmed", confirmed);
        progress.put("rebound", rebound);
        progress.put("skipped", skipped);
        progress.put("failed", failed);
        writeProgress(taskId, total, done, progress);
    }

    private static String safeGroupKey(EbayListingDO mapping) {
        if (mapping == null || !notBlank(mapping.getStyleId())) {
            return null;
        }
        try {
            return EbayListingFactory.inventoryGroupKey(mapping.getStyleId().trim(),
                    EbayListingRegion.fromCode(mapping.getRegion()));
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static List<String> normalizeOptionalItemIds(List<String> rawIds) {
        if (rawIds == null || rawIds.isEmpty()) {
            return List.of();
        }
        Set<String> ids = new LinkedHashSet<>();
        for (String raw : rawIds) {
            if (!notBlank(raw)) {
                continue;
            }
            String id = parseItemId(raw);
            if (id == null) {
                throw new IllegalArgumentException("无法识别的物品编号：" + raw.trim());
            }
            ids.add(id);
        }
        if (ids.size() > MAX_INPUT_ROWS) {
            throw new IllegalArgumentException("单次最多" + MAX_INPUT_ROWS + "条物品编号");
        }
        return List.copyOf(ids);
    }

    // ==================== 指定尺码改价 ====================

    /**
     * 一行修改目标：size 与 sku 至少一个；size 按 eBay 上显示的尺码值匹配（例如 9.5）。
     * 改价任务只填 price，改库存任务只填 quantity（可售数量）。
     */
    record PriceTarget(String itemId, String size, String sku, BigDecimal price, Integer quantity) {
        PriceTarget(String itemId, String size, String sku, BigDecimal price) {
            this(itemId, size, sku, price, null);
        }

        EbaySetPriceExcel toExcel() {
            EbaySetPriceExcel excel = new EbaySetPriceExcel();
            excel.setItemId(itemId);
            excel.setSize(size);
            excel.setSku(sku);
            excel.setPrice(price.toPlainString());
            return excel;
        }

        EbaySetQuantityExcel toQuantityExcel() {
            EbaySetQuantityExcel excel = new EbaySetQuantityExcel();
            excel.setItemId(itemId);
            excel.setSize(size);
            excel.setSku(sku);
            excel.setQuantity(String.valueOf(quantity));
            return excel;
        }
    }

    /** 一个修改目标解析后的结果：要改的 SKU（单品刊登可为空）和改前价格、可售数量（未知时为空）。 */
    private record Resolved(PriceTarget target, String sku, String size, BigDecimal currentPrice, String title,
                            boolean singleItem, Integer currentQuantity) {
    }

    /**
     * 指定尺码改价，尽量少占 Trading API 每日额度：
     * SKU 先看 Excel 里填的，再看最近一次「获取刊登」的结果，都没有才读一次该刊登（每条刊登最多 1 次）；
     * 改价用 ReviseInventoryStatus 每次 4 个尺码；系统刊登的 offer 用 Inventory API 每批 25 个同步（不占额度）。
     */
    void runSetPrice(Long taskId, List<PriceTarget> targets, AtomicBoolean cancelled) {
        runRevise(taskId, targets, cancelled, false);
    }

    /** 指定尺码改库存，流程与改价相同，只是改的是可售数量。 */
    void runSetQuantity(Long taskId, List<PriceTarget> targets, AtomicBoolean cancelled) {
        runRevise(taskId, targets, cancelled, true);
    }

    private void runRevise(Long taskId, List<PriceTarget> targets, AtomicBoolean cancelled, boolean quantityMode) {
        String action = quantityMode ? "改库存" : "改价";
        Map<String, SellerListing> report = latestReportListings();
        Map<String, SellerListing> fetched = new HashMap<>();
        Map<String, String> readErrors = new HashMap<>();
        int[] counters = new int[3]; // changed, unchanged, failed
        int done = 0;

        List<Resolved> pending = new ArrayList<>();
        int total = targets.size();
        for (PriceTarget row : targets) {
            if (cancelled.get()) {
                break;
            }
            List<PriceTarget> expanded;
            try {
                expanded = quantityMode ? expandWholeListing(row, fetched, readErrors) : List.of(row);
            } catch (Exception e) {
                counters[2]++;
                recordPrice(taskId, new Resolved(row, row.sku(), row.size(), null, null, false, null),
                        action + "失败(" + safeError(e) + ")");
                done++;
                continue;
            }
            total += expanded.size() - 1;
            for (PriceTarget target : expanded) {
                try {
                    Resolved resolved = resolve(target, report, fetched, readErrors);
                    // 只有刚读到的实时值才可信，报告里的旧值不用来跳过。
                    boolean unchanged = fetched.containsKey(target.itemId()) && (quantityMode
                            ? target.quantity().equals(resolved.currentQuantity())
                            : resolved.currentPrice() != null && resolved.currentPrice().compareTo(target.price()) == 0);
                    if (unchanged) {
                        counters[1]++;
                        recordPrice(taskId, resolved, quantityMode ? "库存未变(" + target.quantity() + ")"
                                : "价格未变($" + target.price().toPlainString() + ")");
                        done++;
                    } else {
                        pending.add(resolved);
                    }
                } catch (Exception e) {
                    counters[2]++;
                    recordPrice(taskId, new Resolved(target, target.sku(), target.size(), null, null, false, null),
                            action + "失败(" + safeError(e) + ")");
                    done++;
                }
            }
        }
        writeProgress(taskId, total, done, priceAttrs(counters[0], counters[1], counters[2]));

        List<Resolved> succeeded = new ArrayList<>();
        int limit = EbayTradingApiClient.REVISE_INVENTORY_LIMIT;
        for (int from = 0; from < pending.size() && !cancelled.get(); from += limit) {
            List<Resolved> batch = pending.subList(from, Math.min(from + limit, pending.size()));
            Map<Resolved, String> errors = revise(batch);
            for (Resolved resolved : batch) {
                String error = errors.get(resolved);
                if (error == null) {
                    counters[0]++;
                    succeeded.add(resolved);
                    recordPrice(taskId, resolved, quantityMode
                            ? "改库存成功 " + (resolved.currentQuantity() == null ? "?" : resolved.currentQuantity())
                            + "→" + resolved.target().quantity()
                            : "改价成功 $" + plain(resolved.currentPrice()) + "→$"
                            + resolved.target().price().toPlainString());
                } else {
                    counters[2]++;
                    recordPrice(taskId, resolved, action + "失败(" + error + ")");
                }
                done++;
            }
            writeProgress(taskId, total, done, priceAttrs(counters[0], counters[1], counters[2]));
        }
        syncSystemOffers(succeeded);
        finish(taskId, cancelled, counters[2], action + "完成：成功 " + (counters[0] + counters[1])
                + "，失败 " + counters[2]);
    }

    private Resolved resolve(PriceTarget target, Map<String, SellerListing> report,
                             Map<String, SellerListing> fetched, Map<String, String> readErrors) {
        SellerListing known = fetched.containsKey(target.itemId()) ? fetched.get(target.itemId())
                : report.get(target.itemId());
        if (known != null && !known.active()) {
            throw new IllegalStateException("刊登已结束");
        }
        if (known != null) {
            try {
                ListingVariation variation = match(known, target);
                return resolved(target, known, variation);
            } catch (IllegalArgumentException e) {
                if (fetched.containsKey(target.itemId())) {
                    throw e;
                }
                // 报告可能过时（尺码有增减），读一次实时刊登再匹配。
            }
        }
        if (notBlank(target.sku()) && known == null) {
            return new Resolved(target, target.sku(), target.size(), null, null, false, null);
        }
        SellerListing live = liveListing(target.itemId(), fetched, readErrors);
        return resolved(target, live, match(live, target));
    }

    /**
     * 改库存时尺码和 SKU 都没填：按实时刊登展开成每个尺码一行（报告可能漏了新加的尺码，所以读实时的，
     * 每条刊登 1 次调用；已是目标库存的尺码会跳过，不占改库存的调用）。
     */
    private List<PriceTarget> expandWholeListing(PriceTarget target, Map<String, SellerListing> fetched,
                                                 Map<String, String> readErrors) {
        if (notBlank(target.size()) || notBlank(target.sku())) {
            return List.of(target);
        }
        SellerListing live = liveListing(target.itemId(), fetched, readErrors);
        if (!live.hasVariations()) {
            return List.of(target);
        }
        return live.variations().stream()
                .map(v -> new PriceTarget(target.itemId(), v.size(), v.sku(), null, target.quantity()))
                .toList();
    }

    /** 实时读一次刊登（同一刊登只读一次，读失败的也不重复读）。 */
    private SellerListing liveListing(String itemId, Map<String, SellerListing> fetched,
                                      Map<String, String> readErrors) {
        String readError = readErrors.get(itemId);
        if (readError != null) {
            throw new IllegalStateException("读取刊登：" + readError);
        }
        SellerListing live = fetched.get(itemId);
        if (live == null) {
            try {
                live = tradingClient.getItem(itemId);
            } catch (RuntimeException e) {
                readErrors.put(itemId, safeError(e));
                throw new IllegalStateException("读取刊登：" + safeError(e), e);
            }
            fetched.put(itemId, live);
        }
        if (!live.active()) {
            throw new IllegalStateException("刊登已结束");
        }
        return live;
    }

    private static Resolved resolved(PriceTarget target, SellerListing listing, ListingVariation variation) {
        if (listing.hasVariations() && !notBlank(variation.sku())) {
            throw new IllegalArgumentException("该尺码没有SKU，无法修改");
        }
        return new Resolved(target, variation.sku(), variation.size() != null ? variation.size() : target.size(),
                variation.price(), listing.title(), !listing.hasVariations(), variation.available());
    }

    /** 改一批（最多 4 个），返回失败的及原因；整批失败时逐个重试，找出具体是哪个尺码有问题。 */
    private Map<Resolved, String> revise(List<Resolved> batch) {
        Map<Resolved, String> errors = new HashMap<>();
        try {
            tradingClient.reviseInventoryStatus(batch.stream().map(this::revision).toList());
            return errors;
        } catch (Exception e) {
            if (batch.size() == 1 || isQuotaError(e)) {
                batch.forEach(resolved -> errors.put(resolved, safeError(e)));
                return errors;
            }
            log.warn("批量改价失败，逐个重试, {}", safeError(e));
        }
        for (Resolved resolved : batch) {
            try {
                tradingClient.reviseInventoryStatus(List.of(revision(resolved)));
            } catch (Exception e) {
                errors.put(resolved, safeError(e));
            }
        }
        return errors;
    }

    private EbayTradingApiClient.InventoryRevision revision(Resolved resolved) {
        // 单品刊登只按刊登号改；多尺码刊登必须带 SKU 指定尺码。
        return new EbayTradingApiClient.InventoryRevision(resolved.target().itemId(),
                resolved.singleItem() ? null : resolved.sku(),
                resolved.target().price(), resolved.target().quantity());
    }

    /** 518：应用当天的调用次数用完了，重试也没用。 */
    private static boolean isQuotaError(Exception e) {
        return e instanceof EbayQuotaExceededException
                || (e.getMessage() != null && e.getMessage().contains("：518 "));
    }

    /**
     * 系统刊登再把 offer 记录同步成同样的价格/库存，避免之后按 offer 的操作把它改回去。
     * 走 Inventory API，不占 Trading 额度；失败只记日志（刊登已经改好）。
     */
    private void syncSystemOffers(List<Resolved> succeeded) {
        Set<String> skus = new LinkedHashSet<>();
        succeeded.forEach(resolved -> {
            if (notBlank(resolved.sku())) {
                skus.add(resolved.sku());
            }
        });
        if (skus.isEmpty()) {
            return;
        }
        Map<String, EbayListingDO> bySku = new HashMap<>();
        try {
            for (List<String> batch : batches(skus)) {
                for (EbayListingDO mapping : listingMapper.selectBySkus(batch)) {
                    bySku.putIfAbsent(mapping.getSku(), mapping);
                }
            }
        } catch (RuntimeException e) {
            log.warn("eBay offer价格同步：读取本地映射失败", e);
            return;
        }
        List<EbaySellApiClient.OfferPriceQuantity> updates = new ArrayList<>();
        for (Resolved resolved : succeeded) {
            EbayListingDO mapping = resolved.sku() == null ? null : bySku.get(resolved.sku());
            if (mapping != null && notBlank(mapping.getOfferId())
                    && resolved.target().itemId().equals(nullToEmpty(mapping.getListingId()).trim())) {
                updates.add(new EbaySellApiClient.OfferPriceQuantity(resolved.sku(), mapping.getOfferId(),
                        resolved.target().price(), properties.getDefaultCurrency(), resolved.target().quantity()));
            }
        }
        int limit = EbaySellApiClient.BULK_PRICE_QUANTITY_LIMIT;
        for (int from = 0; from < updates.size(); from += limit) {
            List<EbaySellApiClient.OfferPriceQuantity> batch = updates.subList(from,
                    Math.min(from + limit, updates.size()));
            try {
                for (EbaySellApiClient.OfferUpdateResult result : sellClient.bulkUpdatePriceQuantity(batch)) {
                    if (!result.success()) {
                        log.warn("eBay offer价格同步失败(刊登已改好), sku:{}, {}", result.sku(), result.error());
                    }
                }
            } catch (Exception e) {
                log.warn("eBay offer价格同步失败(刊登已改好), {}个SKU", batch.size(), e);
            }
            for (EbaySellApiClient.OfferPriceQuantity update : batch) {
                try {
                    listingMapper.updatePriceAndQuantity(update.sku(), update.price(), update.availableQuantity());
                } catch (Exception e) {
                    log.warn("eBay映射价格更新失败, sku:{}", update.sku(), e);
                }
            }
        }
    }

    /** 最近一次成功的「获取刊登」任务ID；没有或查询失败时返回 null。 */
    private Long latestFetchTaskId() {
        try {
            TaskRequest request = new TaskRequest();
            request.setPlatform("ebay");
            request.setTaskType(FETCH_TASK_TYPE);
            request.setStatus(TaskDO.TaskStatusEnum.SUCCESS.getCode());
            request.setPageSize(1);
            List<TaskDO> tasks = taskMapper.selectByCondition(request);
            return tasks == null || tasks.isEmpty() ? null : tasks.get(0).getId();
        } catch (RuntimeException e) {
            log.warn("查询最近一次获取刊登任务失败", e);
            return null;
        }
    }

    /** 最近一次成功的「获取刊登」结果，按物品编号索引；没有或读取失败时返回空。 */
    private Map<String, SellerListing> latestReportListings() {
        Map<String, SellerListing> result = new HashMap<>();
        try {
            Long latest = latestFetchTaskId();
            if (latest == null) {
                return result;
            }
            for (ListingRow row : loadReport(latest).orElse(List.of())) {
                List<ListingVariation> variations = new ArrayList<>();
                for (SizeRow size : row.sizeRows() == null ? List.<SizeRow>of() : row.sizeRows()) {
                    variations.add(new ListingVariation(size.sku(), size.size(), size.price(), size.quantity(),
                            size.sold()));
                }
                if (!variations.isEmpty()) {
                    result.put(row.itemId(), new SellerListing(row.itemId(), row.title(), row.sku(),
                            "在售".equals(row.status()) ? "Active" : "Completed", null, null, null, 0, null, null,
                            null, null, null, null, null, List.copyOf(variations)));
                }
            }
        } catch (RuntimeException e) {
            log.warn("读取最近一次获取刊登结果失败，改为逐条读取刊登", e);
        }
        return result;
    }

    private static JSONObject priceAttrs(int changed, int unchanged, int failed) {
        return new JSONObject(true).fluentPut("changed", changed).fluentPut("unchanged", unchanged)
                .fluentPut("failed", failed);
    }

    static ListingVariation match(SellerListing listing, PriceTarget target) {
        if (notBlank(target.sku())) {
            for (ListingVariation variation : listing.variations()) {
                if (target.sku().equalsIgnoreCase(nullToEmpty(variation.sku()))) {
                    return variation;
                }
            }
            if (!notBlank(target.size())) {
                throw new IllegalArgumentException("刊登里没有SKU " + target.sku());
            }
        }
        if (!listing.hasVariations()) {
            if (notBlank(target.size()) && listing.variations().get(0).size() != null
                    && !sameSize(listing.variations().get(0).size(), target.size())) {
                throw new IllegalArgumentException("单尺码刊登，尺码对不上");
            }
            return listing.variations().get(0);
        }
        if (!notBlank(target.size())) {
            throw new IllegalArgumentException("多尺码刊登需要填写尺码");
        }
        List<ListingVariation> matches = new ArrayList<>();
        for (ListingVariation variation : listing.variations()) {
            if (variation.size() != null && sameSize(variation.size(), target.size())) {
                matches.add(variation);
            }
        }
        if (matches.isEmpty()) {
            List<String> sizes = listing.variations().stream().map(ListingVariation::size)
                    .filter(EbayListingManageService::notBlank).sorted(EbayListingManageService::compareSize).toList();
            throw new IllegalArgumentException("刊登里没有尺码 " + target.size() + "（现有：" + String.join(",", sizes) + "）");
        }
        if (matches.size() > 1) {
            throw new IllegalArgumentException("尺码 " + target.size() + " 匹配到多个，请填写SKU");
        }
        return matches.get(0);
    }

    // ==================== 公共 ====================

    /** 本地映射：按 SKU、按刊登号。 */
    record Lookup(Map<String, EbayListingDO> bySku, Map<String, List<EbayListingDO>> byListing) {
    }

    Lookup lookup(java.util.Collection<SellerListing> listings) {
        Set<String> skus = new LinkedHashSet<>();
        Set<String> itemIds = new LinkedHashSet<>();
        for (SellerListing listing : listings) {
            itemIds.add(listing.itemId());
            for (ListingVariation variation : listing.variations()) {
                if (notBlank(variation.sku())) {
                    skus.add(variation.sku());
                }
            }
        }
        Map<String, EbayListingDO> bySku = new HashMap<>();
        Map<String, List<EbayListingDO>> byListing = new HashMap<>();
        try {
            for (List<String> batch : batches(skus)) {
                for (EbayListingDO mapping : listingMapper.selectBySkus(batch)) {
                    bySku.putIfAbsent(mapping.getSku(), mapping);
                }
            }
            for (List<String> batch : batches(itemIds)) {
                for (EbayListingDO mapping : listingMapper.selectByListingIds(batch)) {
                    byListing.computeIfAbsent(mapping.getListingId(), key -> new ArrayList<>()).add(mapping);
                }
            }
        } catch (RuntimeException e) {
            log.warn("eBay刊登管理：读取本地上架映射失败，货号将从标题提取", e);
        }
        return new Lookup(bySku, byListing);
    }

    /** 系统刊登 = 本地映射里有 SKU 记在这个刊登号上（重新上架出来的副本刊登号不同，不算）。 */
    static boolean isSystemListing(SellerListing listing, Lookup lookup) {
        if (lookup.byListing.containsKey(listing.itemId())) {
            return true;
        }
        for (ListingVariation variation : listing.variations()) {
            EbayListingDO mapping = variation.sku() == null ? null : lookup.bySku.get(variation.sku());
            if (mapping != null && listing.itemId().equals(nullToEmpty(mapping.getListingId()).trim())) {
                return true;
            }
        }
        return false;
    }

    private void recordPrice(Long taskId, Resolved resolved, String result) {
        PriceTarget target = resolved.target();
        TaskItemDO item = new TaskItemDO();
        item.setTaskId(taskId);
        item.setRound(0);
        item.setListingId(target.itemId());
        item.setSize(truncate(resolved.size(), 16));
        item.setSku(truncate(resolved.sku(), 50));
        if (resolved.title() != null) {
            item.setTitle(truncate(resolved.title(), 255));
            item.setStyleId(truncate(styleFromTitle(resolved.title()), 64));
        }
        item.setCurrentPrice(resolved.currentPrice());
        item.setTargetPrice(target.price());
        // 改库存任务：新库存记在 listingQuantity，原库存写在执行结果里。
        item.setListingQuantity(target.quantity());
        item.setOperateResult(truncate(result, 255));
        item.setOperateTime(new Date());
        taskItemMapper.insert(item);
    }

    private void writeProgress(Long taskId, int total, int done, JSONObject counters) {
        JSONObject attributes = new JSONObject(true).fluentPut("total", total).fluentPut("done", done);
        attributes.putAll(counters);
        taskMapper.updateTaskAttributes(taskId, attributes.toJSONString());
    }

    private void finish(Long taskId, AtomicBoolean cancelled, int failed, String summary) {
        if (cancelled.get()) {
            taskMapper.updateTaskStatus(taskId, TaskDO.TaskStatusEnum.CANCEL.getCode());
        } else if (failed == 0) {
            taskMapper.updateTaskStatus(taskId, TaskDO.TaskStatusEnum.SUCCESS.getCode());
        } else {
            taskMapper.updateTaskFailed(taskId, summary + "，请查看任务明细");
        }
    }

    // ==================== 输入解析 ====================

    static String normalizeScope(String scope) {
        if (scope == null || scope.isBlank()) {
            return SCOPE_ACTIVE;
        }
        String value = scope.trim().toLowerCase(Locale.ROOT);
        if (!Set.of(SCOPE_ACTIVE, SCOPE_ENDED, SCOPE_ALL).contains(value)) {
            throw new IllegalArgumentException("不支持的刊登范围：" + scope);
        }
        return value;
    }

    /** 物品编号：纯数字，或包含 /itm/编号 的链接。 */
    static String parseItemId(String raw) {
        if (raw == null) {
            return null;
        }
        String value = raw.trim();
        if (value.endsWith(".0")) {
            value = value.substring(0, value.length() - 2);
        }
        if (ITEM_ID.matcher(value).matches()) {
            return value;
        }
        Matcher matcher = ITEM_URL.matcher(value);
        if (matcher.find()) {
            return matcher.group(1);
        }
        try {
            // Excel 把长数字存成科学计数法时（4.07333465699E11）还原。
            String plain = new BigDecimal(value).toPlainString();
            return ITEM_ID.matcher(plain).matches() ? plain : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    static List<String> normalizeItemIds(List<EbayItemIdExcel> rows) {
        Set<String> itemIds = new LinkedHashSet<>();
        int line = 1;
        for (EbayItemIdExcel row : rows == null ? List.<EbayItemIdExcel>of() : rows) {
            line++;
            if (row == null || row.getItemId() == null || row.getItemId().isBlank()) {
                continue;
            }
            String itemId = parseItemId(row.getItemId());
            if (itemId == null) {
                throw new IllegalArgumentException("第" + line + "行物品编号格式错误：" + row.getItemId());
            }
            itemIds.add(itemId);
        }
        if (itemIds.isEmpty()) {
            throw new IllegalArgumentException("Excel里没有物品编号");
        }
        if (itemIds.size() > MAX_INPUT_ROWS) {
            throw new IllegalArgumentException("单次最多" + MAX_INPUT_ROWS + "个物品编号");
        }
        return List.copyOf(itemIds);
    }

    static List<PriceTarget> normalizePriceTargets(List<EbaySetPriceExcel> rows) {
        Map<String, PriceTarget> targets = new LinkedHashMap<>();
        int line = 1;
        for (EbaySetPriceExcel row : rows == null ? List.<EbaySetPriceExcel>of() : rows) {
            line++;
            if (row == null || row.getPrice() == null || row.getPrice().isBlank()) {
                continue;
            }
            String itemId = parseItemId(row.getItemId());
            if (itemId == null) {
                throw new IllegalArgumentException("第" + line + "行物品编号格式错误：" + row.getItemId());
            }
            String size = row.getSize() == null || row.getSize().isBlank() ? null : normalizeSize(row.getSize());
            String sku = row.getSku() == null || row.getSku().isBlank() ? null : row.getSku().trim();
            BigDecimal price;
            try {
                price = new BigDecimal(row.getPrice().trim().replace("$", "").replace(",", ""));
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("第" + line + "行价格格式错误：" + row.getPrice());
            }
            if (price.compareTo(new BigDecimal("0.99")) < 0 || price.compareTo(new BigDecimal("99999")) > 0) {
                throw new IllegalArgumentException("第" + line + "行价格需在0.99到99999美元之间");
            }
            if (price.scale() > 2) {
                throw new IllegalArgumentException("第" + line + "行价格最多两位小数");
            }
            String key = itemId + "|" + (sku != null ? sku.toUpperCase(Locale.ROOT) : "size:" + size);
            // 同一尺码写了多行时以最后一行为准。
            targets.remove(key);
            targets.put(key, new PriceTarget(itemId, size, sku, price.setScale(2, RoundingMode.UNNECESSARY)));
        }
        if (targets.isEmpty()) {
            throw new IllegalArgumentException("Excel里没有要改价的行（新价格为空的行会被忽略）");
        }
        if (targets.size() > MAX_INPUT_ROWS) {
            throw new IllegalArgumentException("单次最多" + MAX_INPUT_ROWS + "行");
        }
        return List.copyOf(targets.values());
    }

    static List<PriceTarget> normalizeQuantityTargets(List<EbaySetQuantityExcel> rows) {
        Map<String, PriceTarget> targets = new LinkedHashMap<>();
        int line = 1;
        for (EbaySetQuantityExcel row : rows == null ? List.<EbaySetQuantityExcel>of() : rows) {
            line++;
            if (row == null || row.getQuantity() == null || row.getQuantity().isBlank()) {
                continue;
            }
            String itemId = parseItemId(row.getItemId());
            if (itemId == null) {
                throw new IllegalArgumentException("第" + line + "行物品编号格式错误：" + row.getItemId());
            }
            String size = row.getSize() == null || row.getSize().isBlank() ? null : normalizeSize(row.getSize());
            String sku = row.getSku() == null || row.getSku().isBlank() ? null : row.getSku().trim();
            int quantity;
            try {
                // Excel 数字单元格会读成 "5.0"。
                quantity = new BigDecimal(row.getQuantity().trim()).intValueExact();
            } catch (NumberFormatException | ArithmeticException e) {
                throw new IllegalArgumentException("第" + line + "行库存需为整数：" + row.getQuantity());
            }
            if (quantity < 0 || quantity > MAX_QUANTITY) {
                throw new IllegalArgumentException("第" + line + "行库存需在0到" + MAX_QUANTITY + "之间");
            }
            String key = itemId + "|" + (sku != null ? sku.toUpperCase(Locale.ROOT) : "size:" + size);
            // 同一尺码写了多行时以最后一行为准。
            targets.remove(key);
            targets.put(key, new PriceTarget(itemId, size, sku, null, quantity));
        }
        if (targets.isEmpty()) {
            throw new IllegalArgumentException("Excel里没有要改库存的行（新库存为空的行会被忽略）");
        }
        if (targets.size() > MAX_INPUT_ROWS) {
            throw new IllegalArgumentException("单次最多" + MAX_INPUT_ROWS + "行");
        }
        return List.copyOf(targets.values());
    }

    private static List<EbayItemIdExcel> toRows(List<String> itemIds) {
        return itemIds.stream().map(id -> {
            EbayItemIdExcel row = new EbayItemIdExcel();
            row.setItemId(id);
            return row;
        }).toList();
    }

    /** 尺码只保留数字部分比较：「US 9.5」「9.5」「9.50」都算 9.5。 */
    static String normalizeSize(String size) {
        String value = size.trim().toUpperCase(Locale.ROOT).replaceAll("^(US[MW]?|EU|UK)\\s*", "").trim();
        try {
            return new BigDecimal(value).stripTrailingZeros().toPlainString();
        } catch (NumberFormatException e) {
            return value;
        }
    }

    static boolean sameSize(String a, String b) {
        return normalizeSize(a).equalsIgnoreCase(normalizeSize(b));
    }

    static int compareSize(String a, String b) {
        try {
            return new BigDecimal(normalizeSize(a)).compareTo(new BigDecimal(normalizeSize(b)));
        } catch (NumberFormatException e) {
            return a.compareTo(b);
        }
    }

    static String styleFromTitle(String title) {
        if (title == null) {
            return null;
        }
        Matcher matcher = TITLE_STYLE.matcher(title.trim().replace("&apos;", "'"));
        return matcher.find() ? matcher.group(1) : null;
    }

    /** ISO 8601 时长（P2DT10H37M34S）转成「2天10小时」。 */
    static String humanDuration(String iso) {
        if (iso == null || iso.isBlank()) {
            return "-";
        }
        try {
            String value = iso.trim();
            long days = 0;
            int t = value.indexOf('T');
            String datePart = t >= 0 ? value.substring(1, t) : value.substring(1);
            if (datePart.endsWith("D")) {
                days = Long.parseLong(datePart.substring(0, datePart.length() - 1));
            }
            Duration duration = t >= 0 ? Duration.parse("PT" + value.substring(t + 1)) : Duration.ZERO;
            long hours = duration.toHours();
            long minutes = duration.toMinutesPart();
            if (days > 0) {
                return days + "天" + hours + "小时";
            }
            if (hours > 0) {
                return hours + "小时" + minutes + "分";
            }
            return minutes + "分";
        } catch (RuntimeException e) {
            return iso;
        }
    }

    private static String format(Instant instant) {
        return instant == null ? "" : java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
                .withZone(BEIJING).format(instant);
    }

    private static List<List<String>> batches(Set<String> values) {
        List<List<String>> result = new ArrayList<>();
        List<String> current = new ArrayList<>();
        for (String value : values) {
            current.add(value);
            if (current.size() >= 500) {
                result.add(current);
                current = new ArrayList<>();
            }
        }
        if (!current.isEmpty()) {
            result.add(current);
        }
        return result;
    }

    private static boolean notBlank(String value) {
        return value != null && !value.isBlank();
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private static String plain(BigDecimal value) {
        return value == null ? "?" : value.toPlainString();
    }

    private static String truncate(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }

    private static String safeError(Exception e) {
        String message = e.getMessage();
        if (message == null || message.isBlank()) {
            return e.getClass().getSimpleName();
        }
        return message.length() <= 160 ? message : message.substring(0, 160);
    }
}
