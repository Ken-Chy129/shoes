package cn.ken.shoes.service;

import cn.ken.shoes.client.EbayBrowseApiClient;
import cn.ken.shoes.client.EbayMarketingApiClient;
import cn.ken.shoes.client.EbayQuotaExceededException;
import cn.ken.shoes.client.EbaySellApiClient;
import cn.ken.shoes.client.EbayTradingApiClient;
import cn.ken.shoes.client.PoisonClient;
import cn.ken.shoes.config.EbayProperties;
import cn.ken.shoes.config.PriceSwitch;
import cn.ken.shoes.exception.TaskCancelledException;
import cn.ken.shoes.manager.TaskInputSnapshotStore;
import cn.ken.shoes.mapper.EbayListingMapper;
import cn.ken.shoes.mapper.TaskItemMapper;
import cn.ken.shoes.mapper.TaskMapper;
import cn.ken.shoes.model.ebay.EbayListingRegion;
import cn.ken.shoes.model.entity.EbayListingDO;
import cn.ken.shoes.model.entity.PoisonPriceDO;
import cn.ken.shoes.model.entity.TaskDO;
import cn.ken.shoes.model.entity.TaskItemDO;
import cn.ken.shoes.model.excel.EbayProfitRuleExcel;
import cn.ken.shoes.model.excel.EbayProfitTargetExcel;
import cn.ken.shoes.util.ShoesUtil;
import com.alibaba.fastjson.JSONObject;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.LongConsumer;

/**
 * eBay 盈利改价（含广告费）：与 {@link EbayPriceSyncService} 并列的独立任务，二者互斥。
 *
 * <p>每轮以 eBay 实时价格 x 为准，按 {@link EbayProfitCalculator} 计算利润，与目标盈利 a 比较：
 * <ul>
 *   <li>有得物价：算出严格满足利润 &gt; a 的最低美分价格 p*，当前价高于 p* 直接降到 p*，
 *       低于 p*（不盈利）直接调到 p*，相等不动；库存为 0 的同时恢复为 1；</li>
 *   <li>得物无价：库存置 0（不结束 listing）。</li>
 * </ul>
 * 广告费率取运行中按成交付费活动里该商品的实际费率，不在活动里按 0；得物无价时清零库存。
 * 只处理港区商品。按 GetSellerList 分页：拉一页、处理一页、写回一页，再拉下一页。
 *
 * <p>可选「活动折扣」：eBay 折扣活动里买家按折扣付款，折扣部分卖家承担一定比例
 * （如 15% 折扣、卖家承担 7 成 = 标价的 10.5%），这部分之后从货款扣回；开启后到手金额额外扣掉这笔补贴，
 * 其余算法不变。旧版独立的「eBay活动改价」（{@link #PROMO_TASK_TYPE}）已合并进来，只保留恢复历史任务的能力。
 *
 * <p>盈利改价按 {@link Rules} 给每个 SKU 单独定运费、目标盈利和广告费率：
 * <ul>
 *   <li>运费：特殊运费表（{@link EbaySpecialFreightService}，非 AG ×1.2）→ 按 AG/非AG 的 5 个尺码段运费；</li>
 *   <li>目标盈利：任务表格（可填「不动」跳过）→ 低价引流 SKU → 按得物价阈值取两档之一；</li>
 *   <li>广告费率：投了广告的商品按实际费率加减调整值计算（不改 eBay 上的真实费率）。</li>
 * </ul>
 * 旧版活动改价用 {@link Rules#flat} 退化为单一运费、单一盈利，行为不变。
 */
@Slf4j
@Service
public class EbayProfitPriceService {

    public static final String TASK_TYPE = "ebay_profit_price";
    public static final String PROMO_TASK_TYPE = "ebay_promo_profit_price";
    public static final BigDecimal DEFAULT_PROMO_DISCOUNT_PERCENT = new BigDecimal("15");
    public static final BigDecimal DEFAULT_PROMO_SELLER_SHARE_PERCENT = new BigDecimal("70");
    public static final int RESTORE_QUANTITY = 1;
    private static final BigDecimal MIN_PRICE = new BigDecimal("0.99");
    private static final BigDecimal MAX_SAFE_PRICE = new BigDecimal("999999.99");
    private static final long MIN_INTERVAL_HOURS = 1;
    private static final long MAX_INTERVAL_HOURS = 168;
    private static final BigDecimal MAX_PROFIT = new BigDecimal("100000");
    private static final int PARALLEL_BATCHES = 4;
    private static final int MAX_OVERRIDE_ROWS = 20000;
    private static final BigDecimal HUNDRED = new BigDecimal("100");
    static final String RELISTED_PREFIX = "[重新上架链接] ";
    /** 无操作明细每次批量写入的行数。 */
    static final int NOOP_INSERT_BATCH = 500;
    /** 表格里填这个值：该尺码/货号价格和库存都不改。 */
    public static final String HOLD = "不动";
    /** 非 AG 链接运费 = AG 运费 × 1.2（特殊运费表只填 AG 运费）。 */
    static final BigDecimal NON_AG_FREIGHT_FACTOR = new BigDecimal("1.2");
    /** 尺码段上界（含）：≤35、≤39.5、≤44、≤47.5，其余为第 5 段。 */
    private static final List<BigDecimal> SIZE_BUCKET_UPPER = List.of(new BigDecimal("35"), new BigDecimal("39.5"),
            new BigDecimal("44"), new BigDecimal("47.5"));
    public static final int SIZE_BUCKETS = SIZE_BUCKET_UPPER.size() + 1;
    private static final int MAX_LEAD_SKU_COUNT = 100;

    private final TaskMapper taskMapper;
    private final TaskItemMapper taskItemMapper;
    private final EbayListingMapper ebayListingMapper;
    private final EbaySellApiClient sellClient;
    private final EbayTradingApiClient tradingClient;
    private final EbayMarketingApiClient marketingClient;
    private final PoisonClient poisonClient;
    private final TaskInputSnapshotStore snapshotStore;
    private final EbayProperties properties;
    private final EbaySpecialFreightService specialFreightService;
    private final EbayBrowseApiClient browseClient;
    /** 卖家账号（Browse API 按卖家搜 AG 用），首次读到后不变。 */
    private volatile String seller;
    private final Consumer<Runnable> threadStarter;
    private final Map<Long, RunHandle> running = new java.util.concurrent.ConcurrentHashMap<>();
    private final ExecutorService updateExecutor = Executors.newVirtualThreadPerTaskExecutor();
    private final EbayRepricingRecovery recovery;
    /**
     * 本进程亲测确认 offer 与刊登脱钩的 SKU -> 对应 listingId。
     * 仅在「无并发拆批的 Inventory API 写入返回成功、下一轮拉取线上价/库存却纹丝未动」时才加入，
     * 避免历史脏快照或后台手动改价触发大量无谓的 Trading API 调用；换新刊登号后自动恢复走 Inventory API。
     */
    private final Map<String, String> decoupledListings = new java.util.concurrent.ConcurrentHashMap<>();
    /** 最近一次仅通过 Inventory API 写入的记录，待下一轮 GetSellerList 核实是否真正落到线上。 */
    private final Map<String, PendingWrite> pendingWrites = new java.util.concurrent.ConcurrentHashMap<>();

    private record PendingWrite(String listingId, BigDecimal beforePrice, BigDecimal targetPrice,
                                int beforeQuantity, Integer targetQuantity) {
        boolean unchanged(EbayTradingApiClient.ActiveSku live) {
            if (targetPrice != null && beforePrice != null && targetPrice.compareTo(beforePrice) != 0) {
                return live.price() != null && live.price().compareTo(beforePrice) == 0;
            }
            if (targetPrice == null && targetQuantity != null && targetQuantity == 0 && beforeQuantity > 0) {
                return live.availableQuantity() >= beforeQuantity;
            }
            if (targetQuantity != null && targetQuantity > 0 && beforeQuantity == 0) {
                return live.availableQuantity() == 0;
            }
            return false;
        }
    }

    @Autowired
    public EbayProfitPriceService(TaskMapper taskMapper, TaskItemMapper taskItemMapper,
                                  EbayListingMapper ebayListingMapper, EbaySellApiClient sellClient,
                                  EbayTradingApiClient tradingClient, EbayMarketingApiClient marketingClient,
                                  PoisonClient poisonClient, TaskInputSnapshotStore snapshotStore,
                                  EbayProperties properties, EbaySpecialFreightService specialFreightService,
                                  EbayBrowseApiClient browseClient) {
        this(taskMapper, taskItemMapper, ebayListingMapper, sellClient, tradingClient, marketingClient,
                poisonClient, snapshotStore, properties, specialFreightService, browseClient,
                runnable -> Thread.ofVirtual().name("Ebay-Profit-Price").start(runnable));
    }

    EbayProfitPriceService(TaskMapper taskMapper, TaskItemMapper taskItemMapper,
                           EbayListingMapper ebayListingMapper, EbaySellApiClient sellClient,
                           EbayTradingApiClient tradingClient, EbayMarketingApiClient marketingClient,
                           PoisonClient poisonClient, TaskInputSnapshotStore snapshotStore,
                           EbayProperties properties, EbaySpecialFreightService specialFreightService,
                           EbayBrowseApiClient browseClient, Consumer<Runnable> threadStarter) {
        this(taskMapper, taskItemMapper, ebayListingMapper, sellClient, tradingClient, marketingClient,
                poisonClient, snapshotStore, properties, specialFreightService, browseClient, threadStarter,
                new EbayRepricingRecovery(sellClient, ebayListingMapper, properties));
    }

    EbayProfitPriceService(TaskMapper taskMapper, TaskItemMapper taskItemMapper,
                           EbayListingMapper ebayListingMapper, EbaySellApiClient sellClient,
                           EbayTradingApiClient tradingClient, EbayMarketingApiClient marketingClient,
                           PoisonClient poisonClient, TaskInputSnapshotStore snapshotStore,
                           EbayProperties properties, EbaySpecialFreightService specialFreightService,
                           EbayBrowseApiClient browseClient, Consumer<Runnable> threadStarter,
                           EbayRepricingRecovery recovery) {
        this.recovery = recovery;
        this.taskMapper = taskMapper;
        this.taskItemMapper = taskItemMapper;
        this.ebayListingMapper = ebayListingMapper;
        this.sellClient = sellClient;
        this.tradingClient = tradingClient;
        this.marketingClient = marketingClient;
        this.poisonClient = poisonClient;
        this.snapshotStore = snapshotStore;
        this.properties = properties;
        this.specialFreightService = specialFreightService;
        this.browseClient = browseClient;
        this.threadStarter = threadStarter;
    }

    /**
     * 旧参数（单一运费、单一默认盈利、按货号盈利）换算成 {@link Rules}：5 个尺码段运费都用该运费，两档盈利都用默认盈利，
     * 不开广告调整和引流。用于恢复改造前创建的任务；与新任务一样会读特殊运费表，表里有数据时还会查 AG。
     *
     * @param overrides 按货号指定的目标盈利，优先于默认值；可为空
     * @return 任务ID；本任务或「eBay定时改价」正在运行时返回 null
     */
    public synchronized Long start(long intervalHours, BigDecimal defaultProfit, BigDecimal freight,
                                   List<EbayProfitTargetExcel> overrides) {
        validate(intervalHours, defaultProfit, freight);
        List<EbayProfitRuleExcel> rows = new ArrayList<>();
        normalizeOverrides(overrides).forEach((styleId, profit) ->
                rows.add(new EbayProfitRuleExcel(styleId, "", profit.toPlainString())));
        List<BigDecimal> freights = Collections.nCopies(SIZE_BUCKETS, freight);
        return start(intervalHours, Rules.of(freights, freights, BigDecimal.ZERO, defaultProfit, defaultProfit,
                null, null, null, null, null, rows));
    }

    /** @return 任务ID；任一改价任务正在运行时返回 null */
    public synchronized Long start(long intervalHours, Rules rules) {
        validate(intervalHours, BigDecimal.ZERO, BigDecimal.ZERO);
        return start(Mode.PROFIT, intervalHours, rules, rules.params(), taskId -> {
            if (!rules.targets().isEmpty()) {
                snapshotStore.saveEbayProfitRules(taskId, rules.rows());
            }
        });
    }

    /**
     * 启动旧版「eBay活动改价」（单一运费/盈利 + 活动补贴）。新建任务已改为盈利改价里的「活动折扣」开关，
     * 这里只用于恢复改造前创建、仍在运行的活动改价任务。卖家承担的补贴 = 标价 × 折扣% × 卖家承担%，在到手金额里扣除。
     *
     * @param discountPercent    活动折扣百分数（15 表示买家少付 15%）
     * @param sellerSharePercent 折扣部分卖家承担的百分数（70 表示卖家承担 7 成）
     * @return 任务ID；任一改价任务正在运行时返回 null
     */
    public synchronized Long startPromo(long intervalHours, BigDecimal defaultProfit, BigDecimal freight,
                                        BigDecimal discountPercent, BigDecimal sellerSharePercent,
                                        List<EbayProfitTargetExcel> overrides) {
        validatePromo(discountPercent, sellerSharePercent);
        validate(intervalHours, defaultProfit, freight);
        Map<String, BigDecimal> targets = normalizeOverrides(overrides);
        List<EbayProfitTargetExcel> snapshot = new ArrayList<>();
        targets.forEach((styleId, profit) -> {
            EbayProfitTargetExcel row = new EbayProfitTargetExcel();
            row.setStyleId(styleId);
            row.setTargetProfit(profit);
            snapshot.add(row);
        });
        Mode mode = Mode.promo(discountPercent, sellerSharePercent);
        JSONObject params = new JSONObject(true)
                .fluentPut("defaultProfit", defaultProfit)
                .fluentPut("freight", freight)
                .fluentPut("discountPercent", mode.discountPercent())
                .fluentPut("sellerSharePercent", mode.sellerSharePercent())
                .fluentPut("sellerSubsidyRate", mode.subsidyRate())
                .fluentPut("overrideCount", snapshot.size());
        return start(mode, intervalHours, Rules.flat(defaultProfit, freight, targets)
                .withPromo(discountPercent, sellerSharePercent), params, taskId -> {
            if (!snapshot.isEmpty()) {
                snapshotStore.saveEbayProfitTargets(taskId, snapshot);
            }
        });
    }

    private Long start(Mode mode, long intervalHours, Rules rules, JSONObject ruleParams,
                       LongConsumer saveSnapshot) {
        if (!canRun()) {
            return null;
        }
        TaskDO task = new TaskDO();
        task.setPlatform("ebay");
        task.setTaskType(mode.taskType());
        task.setAccountName(properties.getEnvironment());
        task.setStatus(TaskDO.TaskStatusEnum.RUNNING.getCode());
        task.setStartTime(new Date());
        task.setRound(0);
        JSONObject params = new JSONObject(true).fluentPut("intervalHours", intervalHours);
        params.putAll(ruleParams);
        task.setParams(params.fluentPut("marketplaceId", properties.getDefaultMarketplaceId()).toJSONString());
        taskMapper.insert(task);
        RunHandle handle = new RunHandle();
        running.put(task.getId(), handle);
        try {
            saveSnapshot.accept(task.getId());
            threadStarter.accept(() -> runLoop(task.getId(), mode, intervalHours, rules, handle));
            return task.getId();
        } catch (RuntimeException e) {
            running.remove(task.getId());
            taskMapper.updateTaskFailed(task.getId(), "任务输入保存或启动失败");
            throw e;
        }
    }

    public synchronized void cancel(Long taskId) {
        RunHandle handle = running.get(taskId);
        if (handle == null) {
            taskMapper.cancelRunningTask(taskId);
            return;
        }
        handle.cancelled.set(true);
        handle.stop.countDown();
    }

    /** 盈利改价、活动改价、定时改价三者互斥：都改同一批港区商品的价格。 */
    public boolean canRun() {
        return running.isEmpty()
                && taskMapper.selectRunningTask("ebay", TASK_TYPE, TaskDO.TaskStatusEnum.RUNNING.getCode()) == null
                && taskMapper.selectRunningTask("ebay", PROMO_TASK_TYPE,
                TaskDO.TaskStatusEnum.RUNNING.getCode()) == null
                && taskMapper.selectRunningTask("ebay", EbayPriceSyncService.TASK_TYPE,
                TaskDO.TaskStatusEnum.RUNNING.getCode()) == null;
    }

    private void runLoop(Long taskId, Mode mode, long intervalHours, Rules rules, RunHandle handle) {
        int round = 0;
        boolean cancelled = false;
        try {
            while (!handle.cancelled.get()) {
                round++;
                try {
                    runSingleRound(taskId, round, rules, rules.subsidyRate(), handle.cancelled);
                    taskMapper.updateTaskRound(taskId, round);
                } catch (TaskCancelledException | java.util.concurrent.CancellationException e) {
                    break;
                } catch (Exception e) {
                    if (handle.cancelled.get()) {
                        break;
                    }
                    log.error("eBay盈利改价第{}轮失败, taskId={}", round, taskId, e);
                    recordRoundFailure(taskId, round, e);
                }
                if (handle.stop.await(intervalHours, TimeUnit.HOURS)) {
                    break;
                }
            }
            cancelled = true;
        } catch (InterruptedException e) {
            cancelled = true;
        } catch (Throwable e) {
            log.error("eBay盈利改价线程异常退出, taskId={}", taskId, e);
        } finally {
            running.remove(taskId);
            boolean interrupted = Thread.interrupted();
            persistTerminalStatus(taskId, cancelled || handle.cancelled.get()
                    ? TaskDO.TaskStatusEnum.CANCEL.getCode() : TaskDO.TaskStatusEnum.FAILED.getCode());
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** 一轮的决策结果，供测试直接断言。 */
    enum Action {
        LOWER_PRICE, RAISE_PRICE, RESTORE, LOWER_AND_RESTORE, RAISE_AND_RESTORE,
        ZERO_STOCK, KEEP, ALREADY_ZERO
    }

    record Decision(Action action, BigDecimal newPrice, Integer newQuantity, BigDecimal profit,
                    BigDecimal profitAfterStep) {
    }

    /**
     * 纯决策逻辑：有得物价时，统一算出严格满足「利润 &gt; 目标盈利」的最低美分售价 p*，
     * 当前价高于 p* 直接降到 p*，低于 p* 直接调到 p*，相等则不动；库存为 0 的同时恢复为 1。
     */
    static Decision decide(BigDecimal price, int availableQuantity, BigDecimal poisonPrice, BigDecimal adRate,
                           BigDecimal targetProfit, BigDecimal exchangeRate, BigDecimal freight) {
        return decide(price, availableQuantity, poisonPrice, adRate, BigDecimal.ZERO, targetProfit, exchangeRate,
                freight);
    }

    /** @param subsidyRate 卖家承担的活动补贴占标价比例，盈利改价为 0 */
    static Decision decide(BigDecimal price, int availableQuantity, BigDecimal poisonPrice, BigDecimal adRate,
                           BigDecimal subsidyRate, BigDecimal targetProfit, BigDecimal exchangeRate,
                           BigDecimal freight) {
        if (poisonPrice == null) {
            return availableQuantity > 0
                    ? new Decision(Action.ZERO_STOCK, null, 0, null, null)
                    : new Decision(Action.ALREADY_ZERO, null, null, null, null);
        }
        BigDecimal profit = EbayProfitCalculator.exactProfit(price, adRate, subsidyRate, exchangeRate, poisonPrice,
                freight);
        BigDecimal target = minimumProfitablePrice(poisonPrice, adRate, subsidyRate, targetProfit, exchangeRate,
                freight);
        BigDecimal targetPriceProfit = EbayProfitCalculator.exactProfit(
                target, adRate, subsidyRate, exchangeRate, poisonPrice, freight);
        boolean restore = availableQuantity <= 0;
        int cmp = target.compareTo(price);
        if (cmp < 0) {
            return restore
                    ? new Decision(Action.LOWER_AND_RESTORE, target, RESTORE_QUANTITY, profit, targetPriceProfit)
                    : new Decision(Action.LOWER_PRICE, target, null, profit, targetPriceProfit);
        }
        if (cmp > 0) {
            return restore
                    ? new Decision(Action.RAISE_AND_RESTORE, target, RESTORE_QUANTITY, profit, targetPriceProfit)
                    : new Decision(Action.RAISE_PRICE, target, null, profit, targetPriceProfit);
        }
        return restore
                ? new Decision(Action.RESTORE, null, RESTORE_QUANTITY, profit, profit)
                : new Decision(Action.KEEP, null, null, profit, profit);
    }

    /**
     * 按 $0.01 找全局最低盈利价（≥ $0.99）。利润在 &lt;$150 与 ≥$150 两段内各自单调递增，
     * 在 $150 处因成交费从 12.7% 降到 7% 向上跳，所以先在低价段找，找不到再到高价段找。
     */
    static BigDecimal minimumProfitablePrice(BigDecimal poisonPrice, BigDecimal adRate, BigDecimal targetProfit,
                                             BigDecimal exchangeRate, BigDecimal freight) {
        return minimumProfitablePrice(poisonPrice, adRate, BigDecimal.ZERO, targetProfit, exchangeRate, freight);
    }

    static BigDecimal minimumProfitablePrice(BigDecimal poisonPrice, BigDecimal adRate, BigDecimal subsidyRate,
                                             BigDecimal targetProfit, BigDecimal exchangeRate, BigDecimal freight) {
        Pricing pricing = new Pricing(poisonPrice, adRate, subsidyRate, targetProfit, exchangeRate, freight);
        long min = MIN_PRICE.movePointRight(2).longValueExact();
        long threshold = EbayProfitCalculator.HIGH_PRICE_THRESHOLD.movePointRight(2).longValueExact();
        long max = MAX_SAFE_PRICE.movePointRight(2).longValueExact();
        requireIncreasing(pricing, min, threshold - 1);
        if (profitable(threshold - 1, pricing)) {
            return BigDecimal.valueOf(searchLowest(min, threshold - 1,
                    pricing), 2);
        }
        requireIncreasing(pricing, threshold, max);
        long low = threshold;
        long high = threshold;
        while (high < max && !profitable(high, pricing)) {
            low = high + 1;
            high = Math.min(max, high * 2);
        }
        if (!profitable(high, pricing)) {
            throw new IllegalArgumentException("无法在安全调价上限内达到目标盈利");
        }
        return BigDecimal.valueOf(searchLowest(Math.min(low, high), high,
                pricing), 2);
    }

    /** 在 [low, high]（美分）内二分，前提：high 盈利且区间内利润单调递增。 */
    private static long searchLowest(long low, long high, Pricing pricing) {
        while (low < high) {
            long mid = low + (high - low) / 2;
            if (profitable(mid, pricing)) {
                high = mid;
            } else {
                low = mid + 1;
            }
        }
        return low;
    }

    private static boolean profitable(long cents, Pricing p) {
        return p.profit(cents).compareTo(p.targetProfit()) > 0;
    }

    /** 费率过高（总扣点 × 1.09 ≥ 1）时涨价反而亏更多，二分不成立，直接判失败而不是给出错误价格。 */
    private static void requireIncreasing(Pricing p, long fromCents, long toCents) {
        if (p.profit(toCents).compareTo(p.profit(fromCents)) <= 0) {
            throw new IllegalArgumentException("广告费率过高，提价无法提高利润");
        }
    }

    private record Pricing(BigDecimal poisonPrice, BigDecimal adRate, BigDecimal subsidyRate,
                           BigDecimal targetProfit, BigDecimal exchangeRate, BigDecimal freight) {
        BigDecimal profit(long cents) {
            return EbayProfitCalculator.exactProfit(BigDecimal.valueOf(cents, 2), adRate, subsidyRate,
                    exchangeRate, poisonPrice, freight);
        }
    }

    /** 任务类型：盈利改价，或旧版活动改价（仅恢复历史任务用）；补贴率本身由 {@link Rules#subsidyRate()} 决定。 */
    record Mode(String taskType, BigDecimal discountPercent, BigDecimal sellerSharePercent,
                BigDecimal subsidyRate) {
        static final Mode PROFIT = new Mode(TASK_TYPE, null, null, BigDecimal.ZERO);

        static Mode promo(BigDecimal discountPercent, BigDecimal sellerSharePercent) {
            BigDecimal rate = discountPercent.multiply(sellerSharePercent).divide(new BigDecimal("10000"));
            return new Mode(PROMO_TASK_TYPE, discountPercent, sellerSharePercent, rate);
        }

        boolean promo() {
            return PROMO_TASK_TYPE.equals(taskType);
        }
    }

    /**
     * 一轮：先读一次广告费率，再逐页读 eBay 在架商品（GetSellerList 每页 200 个 listing），
     * 每读到一页就立即查这一页的得物价、计算并写回 eBay，处理完再读下一页，保证用的是几秒内的实时价格/库存。
     *
     * <p>广告费率读取失败时整轮不改任何商品（按 0 计会低估成本而过度降价）；
     * 某页读取失败则本轮在该页中断，之前已处理的页保留，剩余商品留到下一轮。
     * 翻页期间有上下架会让页边界移动，同一 SKU 可能出现在两页，按 SKU 去重，保证一轮内每个商品最多处理一次。
     */
    void runSingleRound(Long taskId, int round, BigDecimal defaultProfit, Map<String, BigDecimal> targets,
                        AtomicBoolean cancelled) {
        runSingleRound(taskId, round, defaultProfit,
                BigDecimal.valueOf(PriceSwitch.FREIGHT == null ? 0 : PriceSwitch.FREIGHT), targets, cancelled);
    }

    void runSingleRound(Long taskId, int round, BigDecimal defaultProfit, BigDecimal freight,
                        Map<String, BigDecimal> targets,
                        AtomicBoolean cancelled) {
        runSingleRound(taskId, round, defaultProfit, freight, BigDecimal.ZERO, targets, cancelled);
    }

    void runSingleRound(Long taskId, int round, BigDecimal defaultProfit, BigDecimal freight,
                        BigDecimal subsidyRate, Map<String, BigDecimal> targets,
                        AtomicBoolean cancelled) {
        runSingleRound(taskId, round, Rules.flat(defaultProfit, freight, targets), subsidyRate, cancelled);
    }

    void runSingleRound(Long taskId, int round, Rules rules, BigDecimal subsidyRate, AtomicBoolean cancelled) {
        ensureNotCancelled(cancelled);
        BigDecimal exchangeRate = exchangeRate();

        Map<String, EbayListingDO> bySku = new HashMap<>();
        Set<String> usSkus = new HashSet<>();
        int skippedUsRegion = 0;
        for (EbayListingDO mapping : listOrEmpty(ebayListingMapper.selectActive())) {
            if (mapping.getSku() == null || mapping.getSku().isBlank()) {
                continue;
            }
            if (mapping.getRegion() != null
                    && EbayListingRegion.US.getCode().equalsIgnoreCase(mapping.getRegion().trim())) {
                skippedUsRegion++;
                usSkus.add(mapping.getSku());
                continue;
            }
            bySku.putIfAbsent(mapping.getSku(), mapping);
        }
        if (bySku.isEmpty()) {
            taskMapper.updateTaskFailReason(taskId, "未找到港区eBay上架映射，本轮无商品可改价");
            return;
        }

        // 已结束的映射用来认 eBay 后台重新上架、系统已无在架记录的刊登；读失败只是少认一些，不影响本轮。
        List<EbayListingDO> ended;
        try {
            ended = listOrEmpty(ebayListingMapper.selectEnded());
        } catch (RuntimeException e) {
            log.warn("eBay盈利改价读取已结束映射失败，本轮只按在架映射识别, taskId={}", taskId, e);
            ended = List.of();
        }
        for (EbayListingDO mapping : ended) {
            if (mapping.getSku() != null && mapping.getRegion() != null
                    && EbayListingRegion.US.getCode().equalsIgnoreCase(mapping.getRegion().trim())) {
                usSkus.add(mapping.getSku());
            }
        }
        RelistedSkuResolver resolver = new RelistedSkuResolver(bySku.values(), ended, usSkus);

        Map<String, BigDecimal> adRates = marketingClient.getRunningAdRates();
        ensureNotCancelled(cancelled);
        Map<String, BigDecimal> specialFreights = rules.profitRules() ? specialFreightService.load() : Map.of();

        Counters counters = new Counters(skippedUsRegion, adRates.size());
        Set<String> processed = new HashSet<>();
        EbayRepricingRecovery.Round recoveryRound = recovery.newRound();
        AtomicReference<Set<String>> agListings = new AtomicReference<>();
        try {
            tradingClient.forEachActiveSkuPage(cancelled::get, page -> {
                ensureNotCancelled(cancelled);
                if (agListings.get() == null) {
                    agListings.set(rules.needsAg(specialFreights)
                            ? authenticityGuaranteed(page, counters, cancelled) : Set.of());
                }
                processPage(taskId, round, page, bySku, resolver, processed, adRates, rules, specialFreights,
                        agListings.get(), exchangeRate, subsidyRate, counters, cancelled, recoveryRound);
                counters.pages = page.pageNumber();
                counters.totalPages = page.totalPages();
                writeAttributes(taskId, counters);
            });
        } catch (TaskCancelledException | java.util.concurrent.CancellationException e) {
            writeAttributes(taskId, counters);
            throw e;
        } catch (RuntimeException e) {
            writeAttributes(taskId, counters);
            throw new RoundInterruptedException("第" + (counters.pages + 1) + "页处理失败，本轮已中断（前"
                    + counters.pages + "页已处理）：" + safeError(e), e);
        }
        counters.notListed = (int) bySku.keySet().stream().filter(sku -> !processed.contains(sku)).count();
        List<String> problems = new ArrayList<>();
        if (counters.total == 0) {
            problems.add("本轮没有可改价的在架港区商品（映射" + bySku.size() + "个）");
        }
        if (counters.failed > 0) {
            problems.add("本轮有 " + counters.failed + " 个商品处理失败");
        }
        if (counters.poisonSkippedPages > 0) {
            problems.add(counters.poisonSkippedPages + " 页得物查价未返回结果，已跳过这些页");
        }
        if (counters.agError != null) {
            problems.add(counters.agError);
        }
        taskMapper.updateTaskFailReason(taskId, problems.isEmpty() ? null : String.join("；", problems));
        writeAttributes(taskId, counters);
    }

    /**
     * 本轮有正品保证（AG）的物品编号：按卖家账号把 Browse API 搜一遍（每页 200 条，几十次调用）。
     * 搜不到的（无库存、超过搜索上限 10000 条等）按非 AG；整体失败（含额度用完）时本轮全部按非 AG
     * （非 AG 运费更高，价格偏保守），原因写进任务。
     */
    private Set<String> authenticityGuaranteed(EbayTradingApiClient.ActiveSkuPage page, Counters counters,
                                               AtomicBoolean cancelled) {
        Set<String> result = new HashSet<>();
        try {
            String sellerName = sellerName(page);
            int total = Integer.MAX_VALUE;
            for (int offset = 0; offset < Math.min(total, EbayBrowseApiClient.SEARCH_MAX_RESULTS);
                 offset += EbayBrowseApiClient.SEARCH_PAGE_SIZE) {
                ensureNotCancelled(cancelled);
                EbayBrowseApiClient.SearchPage search = browseClient.searchSeller(sellerName, offset);
                total = search.total();
                search.byItemId().forEach((itemId, ag) -> {
                    if (Boolean.TRUE.equals(ag)) {
                        result.add(itemId);
                    }
                });
                if (search.byItemId().isEmpty()) {
                    break;
                }
            }
            if (total > EbayBrowseApiClient.SEARCH_MAX_RESULTS) {
                counters.agError = "正品保证(AG)查询共" + total + "条，超过搜索上限"
                        + EbayBrowseApiClient.SEARCH_MAX_RESULTS + "条，超出部分按非AG运费计算";
            }
        } catch (TaskCancelledException e) {
            throw e;
        } catch (RuntimeException e) {
            log.warn("eBay盈利改价AG查询失败，本轮按非AG运费计算", e);
            counters.agError = "正品保证(AG)查询失败，本轮全部按非AG运费计算：" + safeError(e);
            return Set.of();
        }
        counters.agListings = result.size();
        return result;
    }

    /** 用本页前几个链接读卖家账号（多尺码链接按商品组读）。 */
    private String sellerName(EbayTradingApiClient.ActiveSkuPage page) {
        if (seller != null) {
            return seller;
        }
        Set<String> tried = new HashSet<>();
        for (EbayTradingApiClient.ActiveSku sku : page.skus()) {
            if (tried.size() >= 3) {
                break;
            }
            if (isBlank(sku.listingId()) || !tried.add(sku.listingId())) {
                continue;
            }
            try {
                String name = browseClient.getListing(sku.listingId(), sku.parentSku() != null).seller();
                if (!isBlank(name)) {
                    seller = name;
                    return name;
                }
            } catch (EbayQuotaExceededException e) {
                throw e;
            } catch (RuntimeException e) {
                log.warn("eBay盈利改价读取卖家账号失败, itemId:{}", sku.listingId(), e);
            }
        }
        throw new IllegalStateException("读不到卖家账号");
    }

    private void processPage(Long taskId, int round, EbayTradingApiClient.ActiveSkuPage page,
                             Map<String, EbayListingDO> bySku, RelistedSkuResolver resolver,
                             Set<String> processed, Map<String, BigDecimal> adRates, Rules rules,
                             Map<String, BigDecimal> specialFreights, Set<String> agListings,
                             BigDecimal exchangeRate,
                             BigDecimal subsidyRate, Counters counters, AtomicBoolean cancelled,
                             EbayRepricingRecovery.Round recoveryRound) {
        List<Context> contexts = new ArrayList<>();
        Set<String> modelNos = new HashSet<>();
        Set<String> heldListings = new HashSet<>();
        // 价格和库存都没动的尺码也写一条明细（无须改价/跳过），按页批量写入，方便按货号核对是否被覆盖到。
        List<TaskItemDO> noops = new ArrayList<>();
        try {
            processPage(taskId, round, page, bySku, resolver, processed, adRates, rules, specialFreights,
                    agListings, exchangeRate, subsidyRate, counters, cancelled, recoveryRound,
                    contexts, modelNos, heldListings, noops);
        } finally {
            recordNoops(taskId, noops);
        }
    }

    private void processPage(Long taskId, int round, EbayTradingApiClient.ActiveSkuPage page,
                             Map<String, EbayListingDO> bySku, RelistedSkuResolver resolver,
                             Set<String> processed, Map<String, BigDecimal> adRates, Rules rules,
                             Map<String, BigDecimal> specialFreights, Set<String> agListings,
                             BigDecimal exchangeRate,
                             BigDecimal subsidyRate, Counters counters, AtomicBoolean cancelled,
                             EbayRepricingRecovery.Round recoveryRound,
                             List<Context> contexts, Set<String> modelNos, Set<String> heldListings,
                             List<TaskItemDO> noops) {
        for (EbayTradingApiClient.ActiveSku current : page.skus()) {
            EbayListingDO mapping = mappingOf(current, bySku, resolver);
            // 不在港区映射里、也推不出货号尺码的不处理：美区的直接略过；港区的写一条跳过明细，方便核对覆盖面。
            if (mapping == null) {
                if (!resolver.isUs(current) && processed.add(current.listingId() + "|" + current.sku())) {
                    counters.unrecognized++;
                    noops.add(unrecognizedItem(taskId, round, current));
                }
                continue;
            }
            // eBay 后台「重新上架」出来的 listing 复用了系统 SKU，但 listing 号和映射里的不同，
            // 改 offer 改不到它，要按 listing 号单独改。去重键带上 listing 号，和系统 listing 互不影响。
            boolean relisted = RelistedSkuResolver.isDerived(mapping) || isRelistedCopy(mapping, current);
            String dedupKey = relisted ? current.listingId() + "|" + current.sku() : current.sku();
            // 已在前面页处理过的跳过，避免一轮内重复降价。
            if (!processed.add(dedupKey)) {
                continue;
            }
            if (!relisted) {
                verifyPreviousWrite(current);
            }
            String euSize = firstNonBlank(mapping.getEuSize(), euSizeFrom(mapping.getSize()));
            if ((!relisted && isBlank(mapping.getOfferId())) || isBlank(mapping.getStyleId()) || euSize == null) {
                counters.skipped++;
                noops.add(buildItem(taskId, round, mapping, current, euSize, null, null, null,
                        current.availableQuantity(), "跳过-映射信息不全(缺少"
                                + missingFields(mapping, relisted, euSize) + "，价格和库存未改动)"));
                continue;
            }
            String styleId = mapping.getStyleId().trim();
            Context context = new Context(mapping, current, euSize, styleId,
                    rules.adjustAdRate(adRates.getOrDefault(current.listingId(), BigDecimal.ZERO)),
                    null, null, subsidyRate, relisted, "");
            String ruleKey = matchKey(rules.targets(), current.listingId(), styleId, euSize);
            if (ruleKey != null && rules.targets().get(ruleKey) == null) {
                // 表格里填了「不动」：价格和库存都不碰（得物无价也不清库存），也不参与引流计数。
                counters.total++;
                counters.held++;
                heldListings.add(current.listingId());
                recordItem(taskId, round, context, null, null, null, current.availableQuantity(),
                        (relisted ? RELISTED_PREFIX : "") + "按表格设置不动，跳过");
                continue;
            }
            contexts.add(context);
            modelNos.add(styleId);
        }
        if (contexts.isEmpty()) {
            return;
        }

        List<PoisonPriceDO> poisonPrices = poisonClient.batchQueryPrice(new ArrayList<>(modelNos));
        ensureNotCancelled(cancelled);
        if (poisonPrices == null || poisonPrices.isEmpty()) {
            // 整页一个价格都没有，多半是查价接口异常，不能据此把整页库存清零。
            counters.poisonSkippedPages++;
            counters.poisonSkipped += contexts.size();
            log.warn("eBay盈利改价第{}页得物查价无结果，跳过该页{}个商品, taskId={}", page.pageNumber(),
                    contexts.size(), taskId);
            for (Context context : contexts) {
                noops.add(buildItem(taskId, round, context, null, null, null,
                        context.live().availableQuantity(), "跳过-得物查价无结果(第" + page.pageNumber()
                                + "页整页没有查到得物价，价格和库存未改动，下轮重试)"));
            }
            return;
        }
        Map<String, BigDecimal> prices = new HashMap<>();
        for (PoisonPriceDO price : poisonPrices) {
            if (price != null && price.getModelNo() != null && price.getEuSize() != null
                    && price.getPrice() != null && price.getPrice() > 0) {
                prices.putIfAbsent(priceKey(price.getModelNo(), price.getEuSize()), BigDecimal.valueOf(price.getPrice()));
            }
        }

        counters.total += contexts.size();
        Set<String> pricedListings = pricedListings(page, bySku, resolver, prices);
        // 有「不动」尺码的链接仍有库存，不能当整组无价处理。
        pricedListings.addAll(heldListings);
        Set<Context> leads = leadSkus(contexts, prices, rules);
        counters.lead += leads.size();
        List<Planned> planned = new ArrayList<>();
        for (Context raw : contexts) {
            Context context = raw;
            BigDecimal poisonPrice = prices.get(priceKey(context.styleId(), context.euSize()));
            ensureNotCancelled(cancelled);
            Decision decision;
            try {
                context = priced(raw, poisonPrice, rules, specialFreights, agListings, leads.contains(raw));
                decision = decide(context.live().price(), context.live().availableQuantity(), poisonPrice,
                        context.adRate(), context.subsidyRate(), context.targetProfit(), exchangeRate,
                        context.freight());
            } catch (IllegalArgumentException | ArithmeticException e) {
                counters.failed++;
                log.warn("eBay盈利改价计算失败，保留价格和库存, taskId={}, sku={}",
                        taskId, context.mapping().getSku(), e);
                recordItem(taskId, round, context, poisonPrice, null, null,
                        context.live().availableQuantity(),
                        truncate((context.relisted() ? RELISTED_PREFIX : "")
                                + "失败(计算盈利价：" + safeError(e) + ")，价格和库存未改动", 250));
                continue;
            }
            if (decision.action() == Action.KEEP) {
                counters.kept++;
                noops.add(buildItem(taskId, round, context, poisonPrice, decision.profit(), null,
                        context.live().availableQuantity(), truncate("无须改价("
                                + (context.relisted() ? RELISTED_PREFIX : "") + "已是目标价 "
                                + detail(new Planned(context, poisonPrice, decision)) + ")", 250)));
            } else if (decision.action() == Action.ALREADY_ZERO) {
                counters.alreadyZero++;
                noops.add(buildItem(taskId, round, context, poisonPrice, null, null,
                        context.live().availableQuantity(), "无须改价("
                                + (context.relisted() ? RELISTED_PREFIX : "") + "得物无价，库存已为0)"));
            } else {
                planned.add(new Planned(context, poisonPrice, decision));
            }
        }

        List<Planned> relistedPlans = planned.stream().filter(p -> p.context().relisted()).toList();
        planned = planned.stream().filter(p -> !p.context().relisted()).toList();
        reviseRelistedCopies(taskId, round, relistedPlans, pricedListings, counters, cancelled);

        List<List<List<Planned>>> waves = EbayBatchPlanner.planWaves(
                planned, this::batchKey, EbaySellApiClient.BULK_PRICE_QUANTITY_LIMIT, PARALLEL_BATCHES);
        for (List<List<Planned>> wave : waves) {
            ensureNotCancelled(cancelled);
            List<Future<List<EbayRepricingRecovery.Resolution>>> futures = new ArrayList<>();
            for (List<Planned> batch : wave) {
                List<EbayRepricingRecovery.Target> batchTargets = batch.stream().map(p ->
                        new EbayRepricingRecovery.Target(new EbaySellApiClient.OfferPriceQuantity(
                                p.context().mapping().getSku(), p.context().mapping().getOfferId(),
                                p.decision().newPrice(), properties.getDefaultCurrency(),
                                p.decision().newQuantity()),
                                p.context().mapping().getStyleId(), p.context().mapping().getRegion(),
                                !pricedListings.contains(p.context().live().listingId()), true)).toList();
                futures.add(updateExecutor.submit(() -> recoveryRound.apply(batchTargets)));
            }
            List<List<EbayRepricingRecovery.Resolution>> results = new ArrayList<>();
            for (int b = 0; b < wave.size(); b++) {
                results.add(await(futures.get(b), wave.get(b)));
            }
            Map<Planned, String> syncErrors = syncDriftedListings(wave, results, cancelled);
            for (int b = 0; b < wave.size(); b++) {
                recordBatch(taskId, round, wave.get(b), results.get(b), counters, syncErrors);
            }
        }
    }

    /**
     * offer 记录的价格（映射快照）和买家看到的刊登价格对不上，说明这个尺码改 offer 已经不会同步到刊登了
     * （实测 eBay 返回成功、刊登价不变，每轮重复「降价」）。这种尺码在 offer 改成功后，再按 listing 号
     * + SKU 用 ReviseInventoryStatus 直接改刊登，把两边拉回一致。两边一致的尺码不额外调用，省 Trading API 额度。
     *
     * @return 需要同步的尺码 → 同步失败原因（成功为 null）
     */
    private Map<Planned, String> syncDriftedListings(List<List<Planned>> wave,
                                                     List<List<EbayRepricingRecovery.Resolution>> results,
                                                     AtomicBoolean cancelled) {
        Map<Planned, String> outcome = new java.util.IdentityHashMap<>();
        Map<String, List<Planned>> byListing = new LinkedHashMap<>();
        for (int b = 0; b < wave.size(); b++) {
            Map<String, EbayRepricingRecovery.Resolution> byOfferId = byOfferId(results.get(b));
            for (Planned plan : wave.get(b)) {
                EbayRepricingRecovery.Resolution result = byOfferId.get(plan.context().mapping().getOfferId());
                if (result != null && result.kind() == EbayRepricingRecovery.Kind.UPDATED && drifted(plan)) {
                    byListing.computeIfAbsent(plan.context().live().listingId(), ignored -> new ArrayList<>()).add(plan);
                }
            }
        }
        if (byListing.isEmpty()) {
            return outcome;
        }
        ensureNotCancelled(cancelled);
        List<List<Planned>> listings = new ArrayList<>(byListing.values());
        for (int i = 0; i < listings.size(); i += PARALLEL_BATCHES) {
            List<List<Planned>> group = listings.subList(i, Math.min(i + PARALLEL_BATCHES, listings.size()));
            List<Future<Map<Planned, String>>> futures = new ArrayList<>();
            for (List<Planned> listing : group) {
                futures.add(updateExecutor.submit(() -> reviseListing(listing)));
            }
            for (int b = 0; b < group.size(); b++) {
                Map<Planned, String> errors;
                try {
                    errors = futures.get(b).get();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new TaskCancelledException();
                } catch (java.util.concurrent.ExecutionException e) {
                    String error = e.getCause() instanceof Exception cause ? safeError(cause) : "系统异常";
                    errors = new java.util.IdentityHashMap<>();
                    for (Planned plan : group.get(b)) {
                        errors.put(plan, error);
                    }
                }
                for (Planned plan : group.get(b)) {
                    outcome.put(plan, errors.get(plan));
                }
            }
        }
        return outcome;
    }

    private String batchKey(Planned plan) {
        String listingId = plan.context().live().listingId();
        if (!isBlank(listingId)) {
            return listingId.trim();
        }
        String region = plan.context().mapping().getRegion();
        return plan.context().styleId() + "|" + (region == null ? "" : region.trim());
    }

    /**
     * 用本轮 GetSellerList 拉到的实时线上数据，核实上一轮单靠 Inventory API 写入是否落到了刊登。
     * 只有「上轮同 listing 写入返回成功，本轮线上价/库存仍停在改前原值」才确认为真脱钩。
     */
    private void verifyPreviousWrite(EbayTradingApiClient.ActiveSku live) {
        if (isBlank(live.listingId()) || isBlank(live.sku())) {
            return;
        }
        String sku = live.sku();
        String listingId = live.listingId().trim();
        String knownDecoupled = decoupledListings.get(sku);
        if (knownDecoupled != null && !knownDecoupled.equals(listingId)) {
            decoupledListings.remove(sku, knownDecoupled);
        }
        PendingWrite previous = pendingWrites.remove(sku);
        if (previous != null && listingId.equals(previous.listingId()) && previous.unchanged(live)) {
            decoupledListings.put(sku, listingId);
        }
    }

    private void rememberPendingWrite(Planned plan, EbayRepricingRecovery.Resolution result) {
        String listingId = plan.context().live().listingId();
        String sku = plan.context().live().sku();
        if (isBlank(listingId) || isBlank(sku)) {
            return;
        }
        Integer targetQty = plan.decision().newQuantity();
        if (targetQty == null && result.note() != null && result.note().contains("已补库存")) {
            targetQty = EbayRepricingRecovery.RESTOCK_QUANTITY;
        }
        pendingWrites.put(sku, new PendingWrite(listingId.trim(), plan.context().live().price(),
                plan.decision().newPrice(), plan.context().live().availableQuantity(), targetQty));
    }

    private boolean drifted(Planned plan) {
        if (isBlank(plan.context().live().listingId()) || isBlank(plan.context().live().sku())) {
            return false;
        }
        String listingId = plan.context().live().listingId().trim();
        return listingId.equals(decoupledListings.get(plan.context().live().sku()));
    }

    private static Map<String, EbayRepricingRecovery.Resolution> byOfferId(
            List<EbayRepricingRecovery.Resolution> results) {
        Map<String, EbayRepricingRecovery.Resolution> byOfferId = new HashMap<>();
        for (EbayRepricingRecovery.Resolution result : results) {
            if (result != null) {
                byOfferId.putIfAbsent(result.offerId(), result);
            }
        }
        return byOfferId;
    }

    /**
     * 先按 SKU 查映射；查不到时，若它挂在系统商品组的 listing 上（eBay 重新上架出来的副本里常有
     * 系统早已不再上架、映射里已没有的尺码），按货号反推出它对应的尺码。
     */
    private static EbayListingDO mappingOf(EbayTradingApiClient.ActiveSku current, Map<String, EbayListingDO> bySku,
                                           RelistedSkuResolver resolver) {
        EbayListingDO mapping = bySku.get(current.sku());
        return mapping != null ? mapping : resolver.resolve(current);
    }

    /** 认不出货号/尺码的港区刊登尺码：价格、库存都不动，只留一条明细。 */
    private static TaskItemDO unrecognizedItem(Long taskId, int round, EbayTradingApiClient.ActiveSku current) {
        EbayListingDO placeholder = new EbayListingDO();
        placeholder.setSku(current.sku());
        placeholder.setTitle(current.title());
        placeholder.setStyleId(EbayListingManageService.styleFromTitle(current.title()));
        String reason = current.parentSku() == null
                ? "单品刊登，SKU看不出尺码"
                : "系统里没有这个尺码的上架记录，SKU也反推不出货号尺码";
        return buildItem(taskId, round, placeholder, current, null, null, null, null,
                current.availableQuantity(), "跳过-无法识别货号尺码(" + reason + "，价格和库存未改动)");
    }

    /** 映射里记着系统 listing 号、而 eBay 上这条 SKU 挂在另一个 listing 上：是后台重新上架出来的副本。 */
    private static boolean isRelistedCopy(EbayListingDO mapping, EbayTradingApiClient.ActiveSku current) {
        return !isBlank(mapping.getListingId()) && !isBlank(current.listingId())
                && !mapping.getListingId().trim().equals(current.listingId().trim());
    }

    /**
     * 重新上架副本按 listing 号 + SKU 用 ReviseInventoryStatus 改价改库存，价格算法与系统 listing 完全一致。
     * 每次最多 4 个 SKU；整批失败时逐个重试，只让真正有问题的 SKU 失败。不回写映射快照（映射记的是系统 listing）。
     *
     * <p>同一 listing 的多次修改必须串行：eBay 对同一 listing 的并发修改会互相覆盖，只有最后一次生效
     * （实测 4 批并发改同一 listing，13 个尺码只有 4 个落地）。不同 listing 之间并行。
     */
    private void reviseRelistedCopies(Long taskId, int round, List<Planned> plans, Set<String> pricedListings,
                                      Counters counters, AtomicBoolean cancelled) {
        if (plans.isEmpty()) {
            return;
        }
        Map<String, List<Planned>> byListing = new LinkedHashMap<>();
        for (Planned plan : plans) {
            byListing.computeIfAbsent(plan.context().live().listingId(), ignored -> new ArrayList<>()).add(plan);
        }
        List<List<Planned>> listings = new ArrayList<>(byListing.values());
        for (int i = 0; i < listings.size(); i += PARALLEL_BATCHES) {
            ensureNotCancelled(cancelled);
            List<List<Planned>> wave = listings.subList(i, Math.min(i + PARALLEL_BATCHES, listings.size()));
            List<Future<Map<Planned, String>>> futures = new ArrayList<>();
            for (List<Planned> listing : wave) {
                futures.add(updateExecutor.submit(() -> reviseListing(listing)));
            }
            for (int b = 0; b < wave.size(); b++) {
                Map<Planned, String> errors;
                String endedNote = null;
                try {
                    errors = futures.get(b).get();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new TaskCancelledException();
                } catch (java.util.concurrent.ExecutionException e) {
                    String error = e.getCause() instanceof Exception cause ? safeError(cause) : "系统异常";
                    errors = new java.util.IdentityHashMap<>();
                    for (Planned plan : wave.get(b)) {
                        errors.put(plan, error);
                    }
                }
                if (lastStockRefused(wave.get(b), errors)) {
                    endedNote = endEmptyRelistedListing(wave.get(b), errors, pricedListings);
                }
                for (Planned plan : wave.get(b)) {
                    if (endedNote != null) {
                        counters.relisted++;
                        counters.groupWithdrawn++;
                        recordItem(taskId, round, plan, truncate(RELISTED_PREFIX + endedNote + " " + detail(plan), 250));
                    } else {
                        recordRelisted(taskId, round, plan, errors.get(plan), counters);
                    }
                }
            }
        }
    }

    /**
     * 多尺码刊登至少要留一个有货尺码，清掉最后一个有货尺码时 eBay 返回 942（Quantity is not valid for an
     * item with variations）。重新上架副本多是只剩一个尺码的多尺码刊登，得物无价时就会卡在这里。
     */
    private static boolean lastStockRefused(List<Planned> listing, Map<Planned, String> errors) {
        return listing.stream().anyMatch(plan -> plan.decision().action() == Action.ZERO_STOCK
                && errors.get(plan) != null && errors.get(plan).contains("942 "));
    }

    /**
     * 整条重新上架副本本轮都无得物价、又清不掉最后一个尺码时，直接结束这条刊登（它不是系统 offer 发布的，
     * 用 EndItem 不会弄乱 offer 状态）。同链接还有有价尺码时不结束，仍记失败。
     *
     * @return 结束成功时写入明细的说明；不结束或结束失败返回 null，并把原因补到失败信息里
     */
    private String endEmptyRelistedListing(List<Planned> listing, Map<Planned, String> errors,
                                           Set<String> pricedListings) {
        String listingId = listing.getFirst().context().live().listingId();
        if (pricedListings.contains(listingId)) {
            listing.stream().filter(errors::containsKey).forEach(plan -> errors.put(plan,
                    errors.get(plan) + "（eBay不允许多尺码链接清空最后一个有货尺码；同链接还有尺码有得物价，未结束链接）"));
            return null;
        }
        try {
            tradingClient.endItem(listingId);
            log.warn("eBay重新上架链接{}所有尺码均无得物价且无法清库存，已结束刊登", listingId);
            return "整条链接都无得物价，eBay不允许清空最后一个尺码的库存，已结束该链接";
        } catch (RuntimeException e) {
            String reason = "（整条链接无得物价，结束链接也失败：" + safeError(e) + "）";
            listing.stream().filter(errors::containsKey).forEach(plan -> errors.put(plan, errors.get(plan) + reason));
            return null;
        }
    }

    /** 同一 listing 的尺码按每批 4 个依次修改。 */
    private Map<Planned, String> reviseListing(List<Planned> plans) {
        Map<Planned, String> errors = new java.util.IdentityHashMap<>();
        for (List<Planned> batch : partition(plans, EbayTradingApiClient.REVISE_INVENTORY_LIMIT)) {
            errors.putAll(reviseBatch(batch));
        }
        return errors;
    }

    /** 返回失败的 SKU 及原因；成功的不在结果里。 */
    private Map<Planned, String> reviseBatch(List<Planned> batch) {
        Map<Planned, String> errors = new java.util.IdentityHashMap<>();
        try {
            tradingClient.reviseInventoryStatus(batch.stream().map(this::revision).toList());
            return errors;
        } catch (RuntimeException e) {
            // 额度用完(518)时逐个重试只会一起失败，整批直接记失败。
            if (batch.size() == 1 || e instanceof EbayQuotaExceededException) {
                batch.forEach(plan -> errors.put(plan, safeError(e)));
                return errors;
            }
        }
        for (Planned plan : batch) {
            try {
                tradingClient.reviseInventoryStatus(List.of(revision(plan)));
            } catch (RuntimeException e) {
                errors.put(plan, safeError(e));
            }
        }
        return errors;
    }

    private EbayTradingApiClient.InventoryRevision revision(Planned plan) {
        return new EbayTradingApiClient.InventoryRevision(plan.context().live().listingId(),
                plan.context().live().sku(), plan.decision().newPrice(), plan.decision().newQuantity());
    }

    private void recordRelisted(Long taskId, int round, Planned plan, String error, Counters counters) {
        counters.relisted++;
        String detail = detail(plan);
        String operateResult;
        if (error != null) {
            counters.failed++;
            operateResult = "失败(" + error + ") " + detail;
        } else {
            countAction(plan.decision().action(), counters);
            operateResult = label(plan.decision().action()) + " " + detail;
        }
        recordItem(taskId, round, plan, truncate(RELISTED_PREFIX + operateResult, 250));
    }

    private static void countAction(Action action, Counters counters) {
        switch (action) {
            case LOWER_PRICE -> counters.lowered++;
            case RAISE_PRICE -> counters.raised++;
            case RESTORE -> counters.restored++;
            case LOWER_AND_RESTORE -> {
                counters.lowered++;
                counters.restored++;
            }
            case RAISE_AND_RESTORE -> {
                counters.raised++;
                counters.restored++;
            }
            case ZERO_STOCK -> counters.zeroed++;
            default -> {
            }
        }
    }

    /**
     * 本页里仍有得物价的 listing。GetSellerList 按 listing 分页，同一 listing 的所有尺码都在同一页，
     * 因此可以据此判断「整组都无价」。不在港区映射里或缺货号/尺码的 SKU 价格未知，保守地算作有价。
     */
    private Set<String> pricedListings(EbayTradingApiClient.ActiveSkuPage page, Map<String, EbayListingDO> bySku,
                                       RelistedSkuResolver resolver, Map<String, BigDecimal> prices) {
        Set<String> priced = new HashSet<>();
        for (EbayTradingApiClient.ActiveSku current : page.skus()) {
            EbayListingDO mapping = mappingOf(current, bySku, resolver);
            String euSize = mapping == null ? null : firstNonBlank(mapping.getEuSize(), euSizeFrom(mapping.getSize()));
            if (mapping == null || isBlank(mapping.getStyleId()) || euSize == null
                    || prices.containsKey(priceKey(mapping.getStyleId().trim(), euSize))) {
                priced.add(current.listingId());
            }
        }
        return priced;
    }

    /** 本轮在中途某页失败：之前的页已处理，失败原因里需说明，不能写成「本轮未改价」。 */
    static final class RoundInterruptedException extends RuntimeException {
        RoundInterruptedException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private void recordBatch(Long taskId, int round, List<Planned> batch,
                             List<EbayRepricingRecovery.Resolution> results, Counters counters,
                             Map<Planned, String> syncErrors) {
        Map<String, EbayRepricingRecovery.Resolution> byOfferId = byOfferId(results);
        for (Planned plan : batch) {
            EbayRepricingRecovery.Resolution result = byOfferId.get(plan.context().mapping().getOfferId());
            Decision decision = plan.decision();
            String detail = detail(plan);
            String operateResult;
            if (result == null || result.failed()) {
                counters.failed++;
                operateResult = "失败(" + (result == null ? "eBay未返回该offer的处理结果" : result.error()) + ") " + detail;
            } else if (result.kind() == EbayRepricingRecovery.Kind.GROUP_WITHDRAWN) {
                counters.groupWithdrawn++;
                operateResult = result.note() + " " + detail;
            } else if (result.kind() == EbayRepricingRecovery.Kind.REMOVED_BY_EBAY) {
                counters.removedByEbay++;
                operateResult = result.note() + " " + detail;
            } else if (result.kind() == EbayRepricingRecovery.Kind.DETACHED) {
                counters.detached++;
                operateResult = result.note() + " " + detail;
            } else if (syncErrors.containsKey(plan) && syncErrors.get(plan) != null) {
                // offer 改了但刊登没跟上，买家看到的仍是旧价：算失败，不更新快照，下轮继续同步。
                counters.failed++;
                counters.synced++;
                operateResult = "失败(刊登价同步：" + syncErrors.get(plan) + ") " + detail;
            } else {
                countAction(decision.action(), counters);
                boolean synced = syncErrors.containsKey(plan);
                if (synced) {
                    counters.synced++;
                }
                operateResult = label(decision.action()) + " " + detail
                        + (result.note() == null ? "" : "；" + result.note())
                        + (synced ? "；已同步刊登价" : "");
                if (synced) {
                    if (!isBlank(plan.context().live().sku())) {
                        pendingWrites.remove(plan.context().live().sku());
                    }
                } else {
                    rememberPendingWrite(plan, result);
                }
                rememberSnapshot(plan);
            }
            recordItem(taskId, round, plan, truncate(operateResult, 250));
        }
    }

    private static String label(Action action) {
        return switch (action) {
            case LOWER_PRICE -> "降价";
            case RAISE_PRICE -> "调价至盈利";
            case RESTORE -> "恢复库存";
            case LOWER_AND_RESTORE -> "降价并恢复库存";
            case RAISE_AND_RESTORE -> "调价至盈利并恢复库存";
            case ZERO_STOCK -> "得物无价，库存置0";
            default -> "";
        };
    }

    private static String detail(Planned plan) {
        Decision d = plan.decision();
        StringBuilder text = new StringBuilder("$").append(plan.context().live().price().toPlainString());
        if (d.newPrice() != null) {
            text.append("→$").append(d.newPrice().toPlainString());
        }
        text.append(" 利润");
        text.append(d.profit() == null ? "-(得物无价)" : "¥" + displayProfit(d.profit()).toPlainString());
        if (d.newPrice() != null && d.profitAfterStep() != null) {
            text.append("→¥").append(displayProfit(d.profitAfterStep()).toPlainString());
        }
        BigDecimal target = plan.context().targetProfit();
        text.append(" 目标").append(target == null ? "-" : "¥" + target.stripTrailingZeros().toPlainString())
                .append(" 广告").append(plan.context().adRate().stripTrailingZeros().toPlainString()).append('%');
        if (plan.context().subsidyRate().signum() > 0) {
            text.append(" 活动补贴").append(plan.context().subsidyRate().movePointRight(2).stripTrailingZeros()
                    .toPlainString()).append('%');
        }
        return text.append(plan.context().note()).toString();
    }

    private void rememberSnapshot(Planned plan) {
        try {
            Integer quantity = plan.decision().newQuantity() != null ? plan.decision().newQuantity()
                    : Integer.valueOf(plan.context().live().availableQuantity());
            ebayListingMapper.updatePriceAndQuantity(plan.context().mapping().getSku(),
                    plan.decision().newPrice() != null ? plan.decision().newPrice() : plan.context().live().price(),
                    quantity);
        } catch (Exception e) {
            log.warn("eBay映射价格快照更新失败, sku:{}", plan.context().mapping().getSku(), e);
        }
    }

    private static BigDecimal displayProfit(BigDecimal profit) {
        return profit == null ? null : profit.setScale(2, RoundingMode.HALF_UP);
    }

    private void recordItem(Long taskId, int round, Planned plan, String result) {
        recordItem(taskId, round, plan.context(), plan.poisonPrice(), plan.decision().profit(),
                plan.decision().newPrice(), plan.decision().newQuantity() != null
                        ? plan.decision().newQuantity() : plan.context().live().availableQuantity(), result);
    }

    private void recordItem(Long taskId, int round, Context context, BigDecimal poisonPrice,
                            BigDecimal profit, BigDecimal targetPrice, Integer quantity, String result) {
        TaskItemDO item = buildItem(taskId, round, context, poisonPrice, profit, targetPrice, quantity, result);
        try {
            taskItemMapper.insert(item);
        } catch (Exception e) {
            log.warn("eBay盈利改价明细写入失败, taskId={}, sku={}", taskId, item.getSku(), e);
        }
    }

    private static TaskItemDO buildItem(Long taskId, int round, Context context, BigDecimal poisonPrice,
                                        BigDecimal profit, BigDecimal targetPrice, Integer quantity,
                                        String result) {
        return buildItem(taskId, round, context.mapping(), context.live(), context.euSize(), poisonPrice, profit,
                targetPrice, quantity, result);
    }

    private static TaskItemDO buildItem(Long taskId, int round, EbayListingDO mapping,
                                        EbayTradingApiClient.ActiveSku live, String euSize,
                                        BigDecimal poisonPrice, BigDecimal profit, BigDecimal targetPrice,
                                        Integer quantity, String result) {
        TaskItemDO item = new TaskItemDO();
        item.setTaskId(taskId);
        item.setRound(round);
        item.setTitle(mapping.getTitle());
        item.setListingId(live.listingId());
        item.setSku(mapping.getSku());
        item.setOfferId(mapping.getOfferId());
        item.setStyleId(mapping.getStyleId());
        item.setSize(mapping.getSize());
        item.setEuSize(euSize);
        item.setCurrentPrice(live.price());
        item.setTargetPrice(targetPrice);
        item.setListingQuantity(quantity);
        item.setPoisonPrice(poisonPrice);
        item.setProfit35(displayProfit(profit));
        item.setOperateResult(result);
        item.setOperateTime(new Date());
        return item;
    }

    /** 无操作明细按批写入；写失败只记日志，不影响改价。 */
    private void recordNoops(Long taskId, List<TaskItemDO> items) {
        for (List<TaskItemDO> batch : partition(items, NOOP_INSERT_BATCH)) {
            try {
                taskItemMapper.insertRepricingBatch(batch);
            } catch (Exception e) {
                log.warn("eBay盈利改价无操作明细写入失败, taskId={}, count={}", taskId, batch.size(), e);
            }
        }
    }

    private static String missingFields(EbayListingDO mapping, boolean relisted, String euSize) {
        List<String> missing = new ArrayList<>();
        if (!relisted && isBlank(mapping.getOfferId())) {
            missing.add("offer号");
        }
        if (isBlank(mapping.getStyleId())) {
            missing.add("货号");
        }
        if (euSize == null) {
            missing.add("EU尺码");
        }
        return String.join("/", missing);
    }

    private void writeAttributes(Long taskId, Counters c) {
        try {
            taskMapper.updateTaskAttributes(taskId, new JSONObject(true)
                    .fluentPut("total", c.total)
                    .fluentPut("lowered", c.lowered)
                    .fluentPut("raised", c.raised)
                    .fluentPut("restored", c.restored)
                    .fluentPut("zeroed", c.zeroed)
                    .fluentPut("kept", c.kept)
                    .fluentPut("alreadyZero", c.alreadyZero)
                    .fluentPut("failed", c.failed)
                    .fluentPut("groupWithdrawn", c.groupWithdrawn)
                    .fluentPut("removedByEbay", c.removedByEbay)
                    .fluentPut("detached", c.detached)
                    .fluentPut("relisted", c.relisted)
                    .fluentPut("synced", c.synced)
                    .fluentPut("skipped", c.skipped)
                    .fluentPut("skippedUsRegion", c.skippedUsRegion)
                    .fluentPut("notListed", c.notListed)
                    .fluentPut("poisonSkipped", c.poisonSkipped)
                    .fluentPut("adListings", c.adListings)
                    .fluentPut("held", c.held)
                    .fluentPut("leadSkus", c.lead)
                    .fluentPut("unrecognized", c.unrecognized)
                    .fluentPut("agListings", c.agListings)
                    .fluentPut("pages", c.pages)
                    .fluentPut("totalPages", c.totalPages)
                    .toJSONString());
        } catch (Exception e) {
            log.warn("eBay盈利改价进度写入失败, taskId={}", taskId, e);
        }
    }

    private List<EbayRepricingRecovery.Resolution> await(Future<List<EbayRepricingRecovery.Resolution>> future,
                                                         List<Planned> batch) {
        boolean interrupted = false;
        try {
            while (true) {
                try {
                    return future.get();
                } catch (InterruptedException e) {
                    interrupted = true;
                } catch (java.util.concurrent.ExecutionException e) {
                    String error = e.getCause() instanceof Exception cause ? safeError(cause) : "系统异常";
                    return batch.stream().map(p -> new EbayRepricingRecovery.Resolution(
                            p.context().mapping().getOfferId(), EbayRepricingRecovery.Kind.FAILED, error, null)).toList();
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void recordRoundFailure(Long taskId, int round, Exception e) {
        try {
            String reason = e instanceof RoundInterruptedException
                    ? "第" + round + "轮" + e.getMessage()
                    : "第" + round + "轮失败（本轮未改价）：" + safeError(e);
            taskMapper.updateTaskFailReason(taskId, truncate(reason, 500));
        } catch (Exception writeFailure) {
            log.warn("eBay盈利改价失败原因写入失败, taskId={}", taskId, writeFailure);
        }
    }

    private void persistTerminalStatus(Long taskId, String status) {
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                taskMapper.updateTaskStatus(taskId, status);
                return;
            } catch (Exception e) {
                log.warn("eBay盈利改价终态写入失败(第{}次), taskId={}", attempt, taskId, e);
                try {
                    Thread.sleep(1000L * attempt);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    // ==================== 输入与工具 ====================

    static Map<String, BigDecimal> normalizeOverrides(List<EbayProfitTargetExcel> rows) {
        Map<String, BigDecimal> targets = new LinkedHashMap<>();
        if (rows == null) {
            return targets;
        }
        List<String> errors = new ArrayList<>();
        int rowNumber = 1;
        for (EbayProfitTargetExcel row : rows) {
            rowNumber++;
            if (row == null || (isBlank(row.getStyleId()) && row.getTargetProfit() == null)) {
                continue;
            }
            if (isBlank(row.getStyleId())) {
                errors.add("第" + rowNumber + "行货号为空");
                continue;
            }
            if (row.getTargetProfit() == null || row.getTargetProfit().abs().compareTo(MAX_PROFIT) > 0) {
                errors.add("第" + rowNumber + "行目标盈利无效");
                continue;
            }
            targets.put(normalizeStyleId(row.getStyleId()), row.getTargetProfit().setScale(2, RoundingMode.HALF_UP));
        }
        if (!errors.isEmpty()) {
            throw new IllegalArgumentException(String.join("；", errors.subList(0, Math.min(10, errors.size())))
                    + (errors.size() > 10 ? " 等" + errors.size() + "处错误" : ""));
        }
        if (targets.size() > MAX_OVERRIDE_ROWS) {
            throw new IllegalArgumentException("单独设置的货号最多" + MAX_OVERRIDE_ROWS + "个");
        }
        return targets;
    }

    private void validate(long intervalHours, BigDecimal defaultProfit, BigDecimal freight) {
        if (intervalHours < MIN_INTERVAL_HOURS || intervalHours > MAX_INTERVAL_HOURS) {
            throw new IllegalArgumentException("执行间隔必须是1到168小时");
        }
        if (defaultProfit == null || defaultProfit.abs().compareTo(MAX_PROFIT) > 0) {
            throw new IllegalArgumentException("默认目标盈利必须在-100000到100000元之间");
        }
        if (freight == null || freight.signum() < 0 || freight.compareTo(MAX_PROFIT) > 0) {
            throw new IllegalArgumentException("运费必须在0到100000元之间");
        }
    }

    private static void validatePromo(BigDecimal discountPercent, BigDecimal sellerSharePercent) {
        if (discountPercent == null || discountPercent.signum() <= 0 || discountPercent.compareTo(HUNDRED) >= 0) {
            throw new IllegalArgumentException("活动折扣必须大于0%且小于100%");
        }
        if (sellerSharePercent == null || sellerSharePercent.signum() < 0 || sellerSharePercent.compareTo(HUNDRED) > 0) {
            throw new IllegalArgumentException("卖家承担比例必须在0%到100%之间");
        }
    }

    private static BigDecimal exchangeRate() {
        double rate = PriceSwitch.EXCHANGE_RATE == null ? 0D : PriceSwitch.EXCHANGE_RATE;
        if (rate <= 0D) {
            throw new IllegalStateException("汇率配置无效");
        }
        return BigDecimal.valueOf(rate);
    }

    static String normalizeStyleId(String styleId) {
        return styleId == null ? "" : styleId.trim().toUpperCase(Locale.ROOT);
    }

    // ==================== 盈利改价按 SKU 取值 ====================

    /**
     * 定下这个 SKU 的目标盈利和运费。目标盈利：表格 → 引流 → 得物价两档；
     * 运费：特殊运费表（非 AG ×1.2）→ 按 AG/非AG 的尺码段运费。得物无价时只清库存，用不到这两项。
     */
    private static Context priced(Context c, BigDecimal poisonPrice, Rules rules,
                                  Map<String, BigDecimal> specialFreights, Set<String> agListings, boolean lead) {
        if (poisonPrice == null) {
            return c;
        }
        String listingId = c.live().listingId();
        String ruleKey = matchKey(rules.targets(), listingId, c.styleId(), c.euSize());
        BigDecimal target;
        String targetSource;
        if (ruleKey != null) {
            target = rules.targets().get(ruleKey);
            targetSource = "表格";
        } else if (lead) {
            target = rules.leadProfit();
            targetSource = "引流";
        } else {
            boolean low = poisonPrice.compareTo(rules.profitThreshold()) <= 0;
            target = low ? rules.profitLow() : rules.profitHigh();
            targetSource = "得物价" + (low ? "≤" : ">") + rules.profitThreshold().stripTrailingZeros().toPlainString();
        }
        boolean ag = agListings.contains(listingId);
        String freightKey = matchKey(specialFreights, listingId, c.styleId(), c.euSize());
        BigDecimal freight = freightKey == null ? rules.bucketFreight(c.euSize(), ag)
                : ag ? specialFreights.get(freightKey) : specialFreights.get(freightKey).multiply(NON_AG_FREIGHT_FACTOR);
        String note = !rules.profitRules() ? "" : " 来源:" + targetSource + " 运费¥"
                + freight.stripTrailingZeros().toPlainString() + "(" + (ag ? "AG" : "非AG")
                + (freightKey == null ? "" : "·特殊") + ")";
        return new Context(c.mapping(), c.live(), c.euSize(), c.styleId(), c.adRate(), target, freight,
                c.subsidyRate(), c.relisted(), note);
    }

    /**
     * 低价引流：同一链接有得物价的 SKU 数 ≥ N 时，得物价最低（相同取尺码最小）的那个用引流目标盈利。
     * 表格里设了目标盈利的 SKU 计入数量但不当引流，改由剩下最低的那个当；设了「不动」的不在 contexts 里。
     */
    private static Set<Context> leadSkus(List<Context> contexts, Map<String, BigDecimal> prices, Rules rules) {
        Set<Context> leads = Collections.newSetFromMap(new IdentityHashMap<>());
        if (rules.leadMinSkuCount() == null) {
            return leads;
        }
        Map<String, List<Context>> byListing = new LinkedHashMap<>();
        for (Context c : contexts) {
            if (prices.containsKey(priceKey(c.styleId(), c.euSize()))) {
                byListing.computeIfAbsent(c.live().listingId(), ignored -> new ArrayList<>()).add(c);
            }
        }
        for (List<Context> listing : byListing.values()) {
            if (listing.size() < rules.leadMinSkuCount()) {
                continue;
            }
            listing.stream()
                    .filter(c -> matchKey(rules.targets(), c.live().listingId(), c.styleId(), c.euSize()) == null)
                    .min(Comparator.comparing((Context c) -> prices.get(priceKey(c.styleId(), c.euSize())))
                            .thenComparing(c -> sizeOrder(c.euSize())))
                    .ifPresent(leads::add);
        }
        return leads;
    }

    /** 按 物品编号+尺码 → 物品编号 → 货号+尺码 → 货号 的顺序，返回第一条存在的键；都没有返回 null。 */
    static String matchKey(Map<String, ?> rules, String listingId, String styleId, String euSize) {
        if (rules.isEmpty()) {
            return null;
        }
        for (String target : new String[]{listingId, styleId}) {
            if (isBlank(target)) {
                continue;
            }
            for (String size : new String[]{euSize, null}) {
                String key = ruleKey(target, size);
                if (rules.containsKey(key)) {
                    return key;
                }
            }
        }
        return null;
    }

    /** 表格/特殊运费的匹配键：「货号或物品编号|尺码」，尺码为空表示全尺码。 */
    public static String ruleKey(String target, String size) {
        return ruleTarget(target) + "|" + sizeKey(size);
    }

    /** 物品编号（也可以是商品链接）规整为纯数字，其余按货号转大写。 */
    public static String ruleTarget(String raw) {
        String itemId = EbayListingManageService.parseItemId(raw);
        return itemId != null ? itemId : normalizeStyleId(raw);
    }

    /** EU 尺码规整：⅔→.5、⅓ 舍去，去掉 EU 前缀和多余的 0（42.0→42），空为 ""。 */
    public static String sizeKey(String size) {
        if (isBlank(size)) {
            return "";
        }
        String value = ShoesUtil.normalizeUnicodeFraction(size.trim()).trim().toUpperCase(Locale.ROOT);
        if (value.startsWith("EU")) {
            value = value.substring(2).trim();
        }
        try {
            return new BigDecimal(value).stripTrailingZeros().toPlainString();
        } catch (NumberFormatException e) {
            return value;
        }
    }

    /** 尺码段下标 0~4：≤35、≤39.5、≤44、≤47.5、其余。 */
    static int sizeBucket(String euSize) {
        BigDecimal size;
        try {
            size = new BigDecimal(sizeKey(euSize));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("尺码" + euSize + "无法匹配运费尺码段");
        }
        for (int i = 0; i < SIZE_BUCKET_UPPER.size(); i++) {
            if (size.compareTo(SIZE_BUCKET_UPPER.get(i)) <= 0) {
                return i;
            }
        }
        return SIZE_BUCKET_UPPER.size();
    }

    private static BigDecimal sizeOrder(String euSize) {
        try {
            return new BigDecimal(sizeKey(euSize));
        } catch (NumberFormatException e) {
            return MAX_SAFE_PRICE;
        }
    }

    /**
     * 盈利改价每个 SKU 的取值规则。targets：{@link #ruleKey} → 目标盈利，值为 null 表示「不动」。
     * profitRules=false 是活动改价/旧单元测试用的单一运费、单一盈利，不读特殊运费表、不查 AG。
     *
     * @param agFreights      AG 链接 5 个尺码段运费（元）
     * @param nonAgFreights   非 AG 链接 5 个尺码段运费（元）
     * @param profitThreshold 得物价 ≤ 它用 profitLow，否则用 profitHigh
     * @param adRateAdjust    广告费率加减的百分点，只作用于投了广告的商品；null 为不调整
     * @param leadMinSkuCount 低价引流：链接有价 SKU 数 ≥ 它才选引流 SKU；null 为不开
     * @param discountPercent    活动折扣百分数（15 表示买家少付 15%）；null 为不在活动中
     * @param sellerSharePercent 折扣部分卖家承担的百分数；与 discountPercent 同时为空或同时有值
     */
    public record Rules(List<BigDecimal> agFreights, List<BigDecimal> nonAgFreights, BigDecimal profitThreshold,
                        BigDecimal profitLow, BigDecimal profitHigh, BigDecimal adRateAdjust,
                        Integer leadMinSkuCount, BigDecimal leadProfit, BigDecimal discountPercent,
                        BigDecimal sellerSharePercent, Map<String, BigDecimal> targets, boolean profitRules) {

        static Rules flat(BigDecimal profit, BigDecimal freight, Map<String, BigDecimal> styleTargets) {
            List<BigDecimal> freights = Collections.nCopies(SIZE_BUCKETS, freight);
            Map<String, BigDecimal> targets = new HashMap<>();
            styleTargets.forEach((styleId, value) -> targets.put(ruleKey(styleId, null), value));
            return new Rules(freights, freights, BigDecimal.ZERO, profit, profit, null, null, null, null, null,
                    targets, false);
        }

        /** 带上活动折扣（校验后）；两个参数都为空表示不在活动中。 */
        Rules withPromo(BigDecimal discount, BigDecimal sellerShare) {
            if (discount == null && sellerShare == null) {
                return new Rules(agFreights, nonAgFreights, profitThreshold, profitLow, profitHigh, adRateAdjust,
                        leadMinSkuCount, leadProfit, null, null, targets, profitRules);
            }
            validatePromo(discount, sellerShare);
            return new Rules(agFreights, nonAgFreights, profitThreshold, profitLow, profitHigh, adRateAdjust,
                    leadMinSkuCount, leadProfit, discount, sellerShare, targets, profitRules);
        }

        /** 卖家承担的活动补贴占标价比例（0.105 表示 10.5%），不在活动中为 0。 */
        public BigDecimal subsidyRate() {
            if (discountPercent == null || sellerSharePercent == null) {
                return BigDecimal.ZERO;
            }
            return discountPercent.multiply(sellerSharePercent).divide(new BigDecimal("10000"));
        }

        /** 校验并解析启动参数；rows 为「货号或物品编号、尺码、目标盈利/不动」表格，可为空。 */
        public static Rules of(List<BigDecimal> agFreights, List<BigDecimal> nonAgFreights, BigDecimal profitThreshold,
                               BigDecimal profitLow, BigDecimal profitHigh, BigDecimal adRateAdjust,
                               Integer leadMinSkuCount, BigDecimal leadProfit, List<EbayProfitRuleExcel> rows) {
            return of(agFreights, nonAgFreights, profitThreshold, profitLow, profitHigh, adRateAdjust,
                    leadMinSkuCount, leadProfit, null, null, rows);
        }

        /**
         * 同上，另带可选的活动折扣：开启后到手金额再扣卖家承担的补贴（标价 × 折扣% × 卖家承担%）。
         * discountPercent 与 sellerSharePercent 须同时为空（不在活动中）或同时填写。
         */
        public static Rules of(List<BigDecimal> agFreights, List<BigDecimal> nonAgFreights, BigDecimal profitThreshold,
                               BigDecimal profitLow, BigDecimal profitHigh, BigDecimal adRateAdjust,
                               Integer leadMinSkuCount, BigDecimal leadProfit, BigDecimal discountPercent,
                               BigDecimal sellerSharePercent, List<EbayProfitRuleExcel> rows) {
            requireFreights(agFreights, "AG");
            requireFreights(nonAgFreights, "非AG");
            if (profitThreshold == null || profitThreshold.signum() < 0 || profitThreshold.compareTo(MAX_PROFIT) > 0) {
                throw new IllegalArgumentException("得物价阈值必须在0到100000元之间");
            }
            requireProfit(profitLow, "得物价≤阈值的目标盈利");
            requireProfit(profitHigh, "得物价>阈值的目标盈利");
            if (adRateAdjust != null && adRateAdjust.abs().compareTo(HUNDRED) > 0) {
                throw new IllegalArgumentException("广告费率调整必须在-100到100之间");
            }
            if ((leadMinSkuCount == null) != (leadProfit == null)) {
                throw new IllegalArgumentException("低价引流需要同时填写SKU数量和引流目标盈利");
            }
            if (leadMinSkuCount != null) {
                if (leadMinSkuCount < 1 || leadMinSkuCount > MAX_LEAD_SKU_COUNT) {
                    throw new IllegalArgumentException("低价引流的SKU数量必须在1到" + MAX_LEAD_SKU_COUNT + "之间");
                }
                requireProfit(leadProfit, "引流目标盈利");
            }
            if ((discountPercent == null) != (sellerSharePercent == null)) {
                throw new IllegalArgumentException("活动折扣需要同时填写折扣和卖家承担比例");
            }
            return new Rules(List.copyOf(agFreights), List.copyOf(nonAgFreights), profitThreshold, profitLow,
                    profitHigh, adRateAdjust, leadMinSkuCount, leadProfit, null, null, parseRuleRows(rows), true)
                    .withPromo(discountPercent, sellerSharePercent);
        }

        /** 从任务参数恢复（服务重启）；表格行存在快照里。 */
        public static Rules fromParams(JSONObject params, List<EbayProfitRuleExcel> rows) {
            return of(params.getJSONArray("agFreights").toJavaList(BigDecimal.class),
                    params.getJSONArray("nonAgFreights").toJavaList(BigDecimal.class),
                    params.getBigDecimal("profitThreshold"), params.getBigDecimal("profitLow"),
                    params.getBigDecimal("profitHigh"), params.getBigDecimal("adRateAdjust"),
                    params.getInteger("leadMinSkuCount"), params.getBigDecimal("leadProfit"),
                    params.getBigDecimal("discountPercent"), params.getBigDecimal("sellerSharePercent"), rows);
        }

        JSONObject params() {
            JSONObject params = new JSONObject(true)
                    .fluentPut("agFreights", agFreights)
                    .fluentPut("nonAgFreights", nonAgFreights)
                    .fluentPut("profitThreshold", profitThreshold)
                    .fluentPut("profitLow", profitLow)
                    .fluentPut("profitHigh", profitHigh);
            if (adRateAdjust != null) {
                params.put("adRateAdjust", adRateAdjust);
            }
            if (leadMinSkuCount != null) {
                params.fluentPut("leadMinSkuCount", leadMinSkuCount).fluentPut("leadProfit", leadProfit);
            }
            if (discountPercent != null) {
                params.fluentPut("discountPercent", discountPercent)
                        .fluentPut("sellerSharePercent", sellerSharePercent)
                        .fluentPut("sellerSubsidyRate", subsidyRate());
            }
            return params.fluentPut("ruleCount", targets.size());
        }

        /** 快照用：把规则键还原成表格行。 */
        List<EbayProfitRuleExcel> rows() {
            List<EbayProfitRuleExcel> rows = new ArrayList<>();
            targets.forEach((key, value) -> {
                int split = key.lastIndexOf('|');
                rows.add(new EbayProfitRuleExcel(key.substring(0, split), key.substring(split + 1),
                        value == null ? HOLD : value.toPlainString()));
            });
            return rows;
        }

        /** 两套尺码段运费不同、或有特殊运费时才需要区分 AG（查 AG 要调 Browse API）。 */
        boolean needsAg(Map<String, BigDecimal> specialFreights) {
            if (!profitRules) {
                return false;
            }
            for (int i = 0; i < SIZE_BUCKETS; i++) {
                if (agFreights.get(i).compareTo(nonAgFreights.get(i)) != 0) {
                    return true;
                }
            }
            return !specialFreights.isEmpty();
        }

        BigDecimal bucketFreight(String euSize, boolean ag) {
            List<BigDecimal> freights = ag ? agFreights : nonAgFreights;
            // 五段运费相同（含旧任务换算）时不需要尺码，非数字尺码也能照常改价。
            if (freights.stream().allMatch(f -> f.compareTo(freights.get(0)) == 0)) {
                return freights.get(0);
            }
            return freights.get(sizeBucket(euSize));
        }

        /** 只调整投了广告的商品；调整后低于 0 按 0。 */
        BigDecimal adjustAdRate(BigDecimal adRate) {
            if (adRateAdjust == null || adRate == null || adRate.signum() <= 0) {
                return adRate;
            }
            return adRate.add(adRateAdjust).max(BigDecimal.ZERO);
        }

        private static void requireFreights(List<BigDecimal> freights, String name) {
            if (freights == null || freights.size() != SIZE_BUCKETS) {
                throw new IllegalArgumentException(name + "运费需要填" + SIZE_BUCKETS + "个尺码段");
            }
            for (BigDecimal freight : freights) {
                if (freight == null || freight.signum() < 0 || freight.compareTo(MAX_PROFIT) > 0) {
                    throw new IllegalArgumentException(name + "运费必须在0到100000元之间");
                }
            }
        }

        private static void requireProfit(BigDecimal profit, String name) {
            if (profit == null || profit.abs().compareTo(MAX_PROFIT) > 0) {
                throw new IllegalArgumentException(name + "必须在-100000到100000元之间");
            }
        }
    }

    /** 解析表格：目标盈利填数字或「不动」（存为 null）；同一货号/编号+尺码以最后一行为准。 */
    static Map<String, BigDecimal> parseRuleRows(List<EbayProfitRuleExcel> rows) {
        Map<String, BigDecimal> targets = new LinkedHashMap<>();
        List<String> errors = new ArrayList<>();
        int line = 1;
        for (EbayProfitRuleExcel row : rows == null ? List.<EbayProfitRuleExcel>of() : rows) {
            line++;
            if (row == null || (isBlank(row.getTarget()) && isBlank(row.getSize()) && isBlank(row.getTargetProfit()))) {
                continue;
            }
            if (isBlank(row.getTarget()) || row.getTarget().contains("|")) {
                errors.add("第" + line + "行货号或物品编号无效");
                continue;
            }
            String profit = row.getTargetProfit() == null ? "" : row.getTargetProfit().trim();
            BigDecimal value = null;
            if (!HOLD.equals(profit)) {
                try {
                    value = new BigDecimal(profit).setScale(2, RoundingMode.HALF_UP);
                } catch (NumberFormatException e) {
                    errors.add("第" + line + "行目标盈利只能填数字或「" + HOLD + "」");
                    continue;
                }
                if (value.abs().compareTo(MAX_PROFIT) > 0) {
                    errors.add("第" + line + "行目标盈利必须在-100000到100000元之间");
                    continue;
                }
            }
            targets.put(ruleKey(row.getTarget(), row.getSize()), value);
        }
        if (!errors.isEmpty()) {
            throw new IllegalArgumentException(String.join("；", errors.subList(0, Math.min(10, errors.size())))
                    + (errors.size() > 10 ? " 等" + errors.size() + "处错误" : ""));
        }
        if (targets.size() > MAX_OVERRIDE_ROWS) {
            throw new IllegalArgumentException("表格最多" + MAX_OVERRIDE_ROWS + "行");
        }
        return targets;
    }

    private static String priceKey(String modelNo, String euSize) {
        return modelNo.trim().toUpperCase(Locale.ROOT) + ":" + ShoesUtil.normalizeUnicodeFraction(euSize);
    }

    private static String euSizeFrom(String size) {
        if (size == null || size.isBlank()) {
            return null;
        }
        return ShoesUtil.getShoesSizeFrom(ShoesUtil.normalizeUnicodeFraction(size).toUpperCase(Locale.ROOT));
    }

    private void ensureNotCancelled(AtomicBoolean cancelled) {
        if (cancelled.get()) {
            throw new TaskCancelledException();
        }
    }

    private static <T> List<T> listOrEmpty(List<T> list) {
        return list == null ? List.of() : list;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static String firstNonBlank(String first, String second) {
        return !isBlank(first) ? first : second;
    }

    private static String truncate(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }

    private static String safeError(Exception e) {
        String message = e.getMessage();
        if (message == null || message.isBlank()) {
            return "系统异常";
        }
        message = message.replaceAll("\\s+", " ").trim();
        return message.length() <= 160 ? message : message.substring(0, 160);
    }

    private static <T> List<List<T>> partition(List<T> items, int size) {
        List<List<T>> batches = new ArrayList<>();
        for (int i = 0; i < items.size(); i += size) {
            batches.add(items.subList(i, Math.min(i + size, items.size())));
        }
        return batches;
    }

    /** relisted：eBay 后台重新上架出来的副本 listing，按 listing 号改，不走 offer。 */
    private record Context(EbayListingDO mapping, EbayTradingApiClient.ActiveSku live, String euSize,
                           String styleId, BigDecimal adRate, BigDecimal targetProfit, BigDecimal freight,
                           BigDecimal subsidyRate, boolean relisted, String note) {
    }

    private record Planned(Context context, BigDecimal poisonPrice, Decision decision) {
    }

    private static final class Counters {
        final int skippedUsRegion;
        final int adListings;
        int total;
        int skipped;
        int notListed;
        int poisonSkipped;
        int poisonSkippedPages;
        int pages;
        int totalPages;
        int lowered;
        int raised;
        int restored;
        int zeroed;
        int kept;
        int alreadyZero;
        int failed;
        int groupWithdrawn;
        int removedByEbay;
        int detached;
        /** 本轮处理的重新上架副本 SKU 数（含成功、失败），也计入 total 等统计。 */
        int relisted;
        /** 本轮 offer 与刊登价格脱钩、额外直接改刊登价的尺码数（含失败）。 */
        int synced;
        /** 表格设为「不动」跳过的 SKU 数。 */
        int held;
        /** 低价引流 SKU 数。 */
        int lead;
        /** 港区刊登里认不出货号/尺码、跳过的尺码数。 */
        int unrecognized;
        /** 本轮查到的 AG 链接数。 */
        int agListings;
        String agError;

        Counters(int skippedUsRegion, int adListings) {
            this.skippedUsRegion = skippedUsRegion;
            this.adListings = adListings;
        }
    }

    private static final class RunHandle {
        private final AtomicBoolean cancelled = new AtomicBoolean();
        private final CountDownLatch stop = new CountDownLatch(1);
    }
}
