package cn.ken.shoes.controller;

import cn.hutool.core.util.StrUtil;
import cn.ken.shoes.ShoesContext;
import cn.ken.shoes.config.StockXConfig;
import cn.ken.shoes.config.TaskSwitch;
import cn.ken.shoes.common.PageResult;
import cn.ken.shoes.common.Result;
import cn.ken.shoes.common.ListingFetchMode;
import cn.ken.shoes.common.DelistMode;
import cn.ken.shoes.common.ModelSearchOperation;
import cn.ken.shoes.common.TaskTypeEnum;
import cn.ken.shoes.common.SearchTypeEnum;
import cn.ken.shoes.common.StockXSortEnum;
import cn.ken.shoes.common.StockXOrderCategory;
import cn.ken.shoes.common.StockXPurchaseOperation;
import cn.ken.shoes.manager.ConfigManager;
import cn.ken.shoes.manager.TaskExecutorManager;
import cn.ken.shoes.manager.TaskInputSnapshotStore;
import cn.ken.shoes.manager.StockXPriceRateStateManager;
import cn.ken.shoes.model.entity.TaskDO;
import cn.ken.shoes.model.excel.ModelNoSearchExcel;
import cn.ken.shoes.model.excel.ModelSearchListingByModelExcel;
import cn.ken.shoes.model.excel.ModelSearchListingExcel;
import cn.ken.shoes.model.excel.StockXDelistInputExcel;
import cn.ken.shoes.model.excel.StockXPriceDownInputExcel;
import cn.ken.shoes.model.excel.StockXBidDeleteInputExcel;
import cn.ken.shoes.model.excel.StockXBidInputExcel;
import cn.ken.shoes.model.excel.StockXBidUpdateInputExcel;
import cn.ken.shoes.model.excel.StockXCustodialPriceInputExcel;
import cn.ken.shoes.model.stockx.StockXBidFeePolicy;
import cn.ken.shoes.model.task.TaskRequest;
import cn.ken.shoes.service.TaskService;
import cn.ken.shoes.service.StockXReplenishmentService;
import cn.ken.shoes.service.StockXShippingExtensionService;
import com.alibaba.excel.EasyExcel;
import com.alibaba.fastjson.JSONObject;
import jakarta.annotation.Resource;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

@RestController
@RequestMapping("task")
public class TaskController {

    private static final long MAX_BID_EXCEL_SIZE = 10 * 1024 * 1024L;

    @Resource
    private TaskService taskService;

    @Resource
    private TaskExecutorManager taskExecutorManager;

    @Resource
    private ConfigManager configManager;

    @Resource
    private TaskInputSnapshotStore taskInputSnapshotStore;

    @Resource
    private StockXShippingExtensionService shippingExtensionService;

    @Resource
    private StockXReplenishmentService replenishmentService;

    @Resource
    private StockXPriceRateStateManager stockXPriceRateStateManager;

    @GetMapping("page")
    public PageResult<List<TaskDO>> queryTasks(TaskRequest request) {
        return taskService.queryTasksByCondition(request);
    }

    /** 仅展示本服务实际观察到的调用/429，不代表StockX官方剩余额度，也不用于本地主动拦截。 */
    @GetMapping("stockx/rateStatus")
    public Result<List<StockXPriceRateStateManager.Snapshot>> stockXRateStatus() {
        StockXConfig.getAccounts().forEach(account -> stockXPriceRateStateManager.snapshot(account.getName()));
        return Result.buildSuccess(stockXPriceRateStateManager.snapshots());
    }

    @DeleteMapping("delete")
    public Result<Void> deleteTask(@RequestParam Long taskId) {
        try {
            taskService.deleteTask(taskId);
            return Result.buildSuccess();
        } catch (IllegalStateException e) {
            return Result.buildError(e.getMessage());
        }
    }

    @PostMapping("cancelById")
    public Result<Void> cancelTaskById(@RequestParam Long taskId) {
        taskService.cancelTaskById(taskId);
        return Result.buildSuccess();
    }

    @PostMapping("{taskId}/resume")
    public Result<String> resumeTask(@PathVariable Long taskId) {
        try {
            return Result.buildSuccess(String.valueOf(taskService.resumeTaskById(taskId)));
        } catch (IllegalArgumentException | IllegalStateException e) {
            return Result.buildError(e.getMessage());
        }
    }

    @PostMapping("{taskId}/rerun")
    public Result<String> rerunTask(@PathVariable Long taskId) {
        try {
            return Result.buildSuccess(String.valueOf(taskService.rerunTaskById(taskId)));
        } catch (IllegalArgumentException | IllegalStateException e) {
            return Result.buildError(e.getMessage());
        }
    }

    // ==================== 统一任务管理接口 ====================

    @PostMapping("start")
    public Result<Void> startTask(@RequestParam String taskType) {
        TaskTypeEnum type = TaskTypeEnum.fromCode(taskType);
        if (type == null) {
            return Result.buildError("无效的任务类型: " + taskType);
        }
        if (type != TaskTypeEnum.LISTING && type != TaskTypeEnum.PRICE_DOWN) {
            return Result.buildError("该任务类型不支持通用启动接口，请使用对应的专用接口: " + taskType);
        }
        Long taskId = taskExecutorManager.startTask(type);
        if (taskId == null) {
            return Result.buildError("任务已在运行，请等待当前任务结束: " + taskType);
        }
        return Result.buildSuccess();
    }

    @PostMapping("cancel")
    public Result<Void> cancelTask(@RequestParam String taskType) {
        TaskTypeEnum type = TaskTypeEnum.fromCode(taskType);
        if (type == null) {
            return Result.buildError("无效的任务类型: " + taskType);
        }
        taskExecutorManager.cancelTask(type);
        return Result.buildSuccess();
    }

    @PostMapping("ebay/startPriceSync")
    public Result<String> startEbayPriceSync(@RequestBody JSONObject body) {
        long intervalHours = body.getLongValue("intervalHours");
        BigDecimal priceMultiplier = body.getBigDecimal("priceMultiplier");
        BigDecimal priceAddition = body.getBigDecimal("priceAddition");
        try {
            Long taskId = taskExecutorManager.startEbayPriceSync(intervalHours, priceMultiplier, priceAddition);
            if (taskId == null) {
                return Result.buildError("eBay定时改价任务已在运行，或参数/账号配置无效");
            }
            return Result.buildSuccess(String.valueOf(taskId));
        } catch (IllegalArgumentException e) {
            return Result.buildError(e.getMessage());
        }
    }

    /**
     * 启动 eBay 下架任务。styleIds 为空表示下架当前在架的全部商品；
     * 下架只结束在架 listing，offer 与库存数据保留，便于之后重新上架。
     */
    @PostMapping("ebay/startDelist")
    public Result<String> startEbayDelist(@RequestBody(required = false) JSONObject body) {
        List<String> styleIds = ebayStyleIds(body);
        try {
            Long taskId = taskExecutorManager.startEbayDelist(styleIds);
            if (taskId == null) {
                return Result.buildError("eBay下架或库存清零任务已在运行，请等待当前任务结束");
            }
            return Result.buildSuccess(String.valueOf(taskId));
        } catch (IllegalArgumentException e) {
            return Result.buildError(e.getMessage());
        }
    }

    /** 将当前在架商品的 SKU 库存设为 0，但不撤回 offer。 */
    @PostMapping("ebay/startZeroStock")
    public Result<String> startEbayZeroStock(@RequestBody(required = false) JSONObject body) {
        try {
            Long taskId = taskExecutorManager.startEbayZeroStock(ebayStyleIds(body));
            if (taskId == null) {
                return Result.buildError("eBay下架或库存清零任务已在运行，请等待当前任务结束");
            }
            return Result.buildSuccess(String.valueOf(taskId));
        } catch (IllegalArgumentException e) {
            return Result.buildError(e.getMessage());
        }
    }

    private List<String> ebayStyleIds(JSONObject body) {
        List<String> styleIds = new ArrayList<>();
        var array = body == null ? null : body.getJSONArray("styleIds");
        if (array != null) {
            for (int i = 0; i < array.size(); i++) {
                String value = array.getString(i);
                if (value != null && !value.isBlank()) {
                    styleIds.add(value);
                }
            }
        }
        return styleIds;
    }

    /** 获取最近 days 天（默认且最多 90 天）的 eBay 订单，导出格式与卖家中心下载报告一致。 */
    @PostMapping("ebay/startFetchOrders")
    public Result<String> startEbayFetchOrders(@RequestBody(required = false) JSONObject body) {
        Integer days = body == null ? null : body.getInteger("days");
        try {
            Long taskId = taskExecutorManager.startEbayFetchOrders(days);
            if (taskId == null) {
                return Result.buildError("eBay获取订单任务已在运行，请等待当前任务结束");
            }
            return Result.buildSuccess(String.valueOf(taskId));
        } catch (IllegalArgumentException e) {
            return Result.buildError(e.getMessage());
        }
    }

    @PostMapping("ebay/cancelDelist")
    public Result<Void> cancelEbayDelist(@RequestParam Long taskId) {
        taskExecutorManager.cancelEbayDelist(taskId);
        return Result.buildSuccess();
    }

    @PostMapping("stockx/startUpdateCustodialPrices")
    public Result<String> startUpdateCustodialPrices(@RequestParam("file") MultipartFile file,
                                                     @RequestParam("accountId") String accountId) throws IOException {
        if (StrUtil.isBlank(accountId)) return Result.buildError("accountId不能为空");
        String fileError = validateExcelFile(file, "寄存改价Excel");
        if (fileError != null) return Result.buildError(fileError);
        List<StockXCustodialPriceInputExcel> rows;
        try {
            rows = EasyExcel.read(file.getInputStream()).head(StockXCustodialPriceInputExcel.class).sheet().doReadSync();
        } catch (RuntimeException e) {
            return Result.buildError("无法读取寄存改价Excel，请确认表头为listingId、价格");
        }
        if (rows == null || rows.isEmpty()) return Result.buildError("Excel中未找到寄存改价数据");
        Set<String> ids = new HashSet<>();
        for (int i = 0; i < rows.size(); i++) {
            StockXCustodialPriceInputExcel row = rows.get(i);
            String prefix = "寄存改价Excel第" + (i + 2) + "行：";
            if (row == null || StrUtil.isBlank(row.getListingId())) return Result.buildError(prefix + "listingId必填");
            row.setListingId(row.getListingId().trim());
            if (!ids.add(row.getListingId().toLowerCase(Locale.ROOT))) return Result.buildError(prefix + "listingId重复");
            BigDecimal price = row.getPrice();
            if (price == null || price.signum() <= 0 || price.stripTrailingZeros().scale() > 0
                    || price.compareTo(BigDecimal.valueOf(Integer.MAX_VALUE)) > 0) {
                return Result.buildError(prefix + "价格必须为大于0且不超过2147483647的整数美元");
            }
            row.setPrice(price.setScale(0));
        }
        Long taskId = taskExecutorManager.startUpdateCustodialPrices(accountId, rows);
        return taskId == null ? Result.buildError("账号不存在或已停用，或该账号寄存压价/改价任务仍在运行")
                : Result.buildSuccess(String.valueOf(taskId));
    }

    // ==================== StockX Excel 压价 ====================

    public Result<Integer> uploadPriceDownExcel(MultipartFile file,
                                                String accountId,
                                                String inventoryType) throws IOException {
        return uploadPriceDownExcel(file, accountId, inventoryType, null, null);
    }

    @PostMapping("stockx/uploadPriceDownExcel")
    public Result<Integer> uploadPriceDownExcel(@RequestParam("file") MultipartFile file,
                                                @RequestParam("accountId") String accountId,
                                                @RequestParam("inventoryType") String inventoryType,
                                                @RequestParam(value = "taskType", required = false) String taskType,
                                                @RequestParam(value = "listingFetchMode", required = false) String listingFetchMode) throws IOException {
        if (!"STANDARD".equals(inventoryType) && !"CUSTODIAL".equals(inventoryType)) {
            return Result.buildError("无效的库存类型: " + inventoryType);
        }
        if (StockXConfig.getAccount(accountId) == null) {
            return Result.buildError("账号不存在: " + accountId);
        }
        if (StrUtil.isNotBlank(taskType) || StrUtil.isNotBlank(listingFetchMode)) {
            boolean wantLightning = TaskTypeEnum.LIGHTNING_PRICE_DOWN.getCode().equalsIgnoreCase(taskType);
            ListingFetchMode fetchMode = ListingFetchMode.fromCode(listingFetchMode);
            if (!TaskSwitch.canStartExcel(accountId, inventoryType, fetchMode, wantLightning)) {
                return Result.buildError("该账号对应库存类型的压价/改价任务正在运行，请先终止后再上传新Excel");
            }
        }
        List<StockXPriceDownInputExcel> list = EasyExcel.read(file.getInputStream())
                .head(StockXPriceDownInputExcel.class)
                .sheet()
                .doReadSync();
        try {
            ShoesContext.loadPriceDownExcel(accountId, inventoryType, list);
        } catch (IllegalArgumentException e) {
            return Result.buildError(e.getMessage());
        }
        // 落盘持久化，供服务重启后恢复压价任务用
        configManager.savePriceDownExcel(accountId, inventoryType);
        return Result.buildSuccess(ShoesContext.getPriceDownMap(accountId, inventoryType).size());
    }

    @GetMapping("stockx/priceDownExcelData")
    public Result<List<Map<String, Object>>> getPriceDownExcelData(@RequestParam(value = "taskId", required = false) Long taskId,
                                                                   @RequestParam("accountId") String accountId,
                                                                   @RequestParam("inventoryType") String inventoryType) {
        Map<String, ShoesContext.PriceDownConfig> sourceMap = null;
        if (taskId != null) {
            if (taskInputSnapshotStore != null) {
                sourceMap = taskInputSnapshotStore.loadPriceDown(taskId).orElse(null);
            }
            if (sourceMap == null && taskService != null) {
                TaskDO task = taskService.getTaskById(taskId);
                if (task != null && task.getParams() != null) {
                    try {
                        JSONObject params = JSONObject.parseObject(task.getParams());
                        if (params != null && Boolean.FALSE.equals(params.getBoolean("hasExcel"))) {
                            sourceMap = Map.of();
                        }
                    } catch (Exception ignored) {
                    }
                }
            }
        }
        if (sourceMap == null) {
            sourceMap = ShoesContext.getPriceDownMap(accountId, inventoryType);
        }
        List<Map<String, Object>> result = new ArrayList<>();
        sourceMap.forEach((key, config) -> {
            String[] parts = key.split(":");
            result.add(Map.of(
                    "styleId", parts[0],
                    "size", parts.length > 1 ? parts[1] : "",
                    "minPrice", config.minPrice(),
                    "priceDownType", config.type().getCode()
            ));
        });
        return Result.buildSuccess(result);
    }

    // ==================== StockX Excel 多账号压价任务控制 ====================

    @PostMapping("stockx/startExcelPriceDown")
    public Result<Boolean> startExcelPriceDown(@RequestBody JSONObject body) {
        String accountId = body.getString("accountId");
        String inventoryType = body.getString("inventoryType");
        if (StrUtil.isBlank(accountId) || StrUtil.isBlank(inventoryType)) {
            return Result.buildError("accountId和inventoryType不能为空");
        }
        if (!"STANDARD".equals(inventoryType) && !"CUSTODIAL".equals(inventoryType)) {
            return Result.buildError("无效的库存类型: " + inventoryType);
        }
        boolean hasExcel = body.getBooleanValue("hasExcel");
        boolean processOutside = body.getBooleanValue("processOutsideExcel");
        ListingFetchMode fetchMode = ListingFetchMode.fromCode(body.getString("listingFetchMode"));
        if (fetchMode == ListingFetchMode.EXCEL_SEARCH && !hasExcel) {
            return Result.buildError("按Excel货号搜索必须上传压价Excel");
        }
        String unprofitableAction = body.getString("unprofitableAction");
        // 逐任务轮询间隔（秒）：缺省/<=0 时后端回退默认值
        long interval = body.getLongValue("interval");
        Long taskId = taskExecutorManager.startExcelPriceDown(accountId, inventoryType, hasExcel, processOutside,
                unprofitableAction != null ? unprofitableAction : "markup", interval, fetchMode);
        if (taskId == null) {
            return Result.buildError("任务已在运行、账号不存在或Excel输入为空");
        }
        return Result.buildSuccess(true);
    }

    @PostMapping("stockx/startLightningPriceDown")
    public Result<Boolean> startLightningPriceDown(@RequestBody JSONObject body) {
        String accountId = body.getString("accountId");
        String inventoryType = body.getString("inventoryType");
        if (StrUtil.isBlank(accountId) || StrUtil.isBlank(inventoryType)) {
            return Result.buildError("accountId和inventoryType不能为空");
        }
        if (!"STANDARD".equals(inventoryType) && !"CUSTODIAL".equals(inventoryType)) {
            return Result.buildError("无效的库存类型: " + inventoryType);
        }
        boolean hasExcel = body.getBooleanValue("hasExcel");
        boolean processOutside = body.getBooleanValue("processOutsideExcel");
        ListingFetchMode fetchMode = ListingFetchMode.fromCode(body.getString("listingFetchMode"));
        if (fetchMode == ListingFetchMode.EXCEL_SEARCH && !hasExcel) {
            return Result.buildError("按Excel货号搜索必须上传压价Excel");
        }
        Integer diffThreshold = body.getInteger("lightningDiffThreshold");
        if (diffThreshold != null && diffThreshold < 0) {
            return Result.buildError("闪电差价阈值不能小于0");
        }
        String noLightningAction = body.getString("noLightningAction");
        if (StrUtil.isNotBlank(noLightningAction)
                && !"delist".equalsIgnoreCase(noLightningAction)
                && !"add_100".equalsIgnoreCase(noLightningAction)) {
            return Result.buildError("无效的无闪电价操作: " + noLightningAction);
        }
        String unprofitableAction = body.getString("unprofitableAction");
        long interval = body.getLongValue("interval");
        Long taskId = taskExecutorManager.startLightningPriceDown(
                accountId, inventoryType, hasExcel, processOutside,
                unprofitableAction != null ? unprofitableAction : "markup",
                interval, fetchMode, diffThreshold, noLightningAction);
        if (taskId == null) {
            return Result.buildError("任务已在运行（含同账号普通压价/寄存改价）、账号不存在或Excel输入为空");
        }
        return Result.buildSuccess(true);
    }

    // ==================== StockX 搜索上架 ====================

    @PostMapping("stockx/startSearchList")
    public Result<String> startSearchList(@RequestBody JSONObject body) {
        String accountId = body.getString("accountId");
        String keywords = body.getString("keywords");
        String sorts = body.getString("sorts");
        Integer pageCount = body.getInteger("pageCount");
        String searchType = body.getString("searchType");
        Integer maxListCount = body.getInteger("maxListCount");
        String searchMode = StrUtil.blankToDefault(body.getString("searchMode"), "keyword");

        if (!"keyword".equals(searchMode)) {
            return Result.buildError("无效的搜索模式: " + searchMode);
        }
        if (StrUtil.isBlank(accountId) || StrUtil.isBlank(keywords) || StrUtil.isBlank(sorts)) {
            return Result.buildError("accountId、keywords和sorts不能为空");
        }

        Long taskId = taskExecutorManager.startSearchList(
                accountId, keywords, sorts,
                pageCount != null ? pageCount : 3,
                searchType != null ? searchType : "shoes",
                maxListCount != null ? maxListCount : 0,
                false);

        if (taskId == null) {
            return Result.buildError("账号不存在或搜索内容为空");
        }
        return Result.buildSuccess(String.valueOf(taskId));
    }

    /**
     * 货号搜索上架：货号清单通过 Excel 上传，只需一列「货号」，可选填「尺码」限定上架尺码。
     * 相比输入框粘贴，几万行货号不会卡死页面，也不会撑爆任务参数字段。
     */
    @PostMapping("stockx/startModelNoSearchListByExcel")
    public Result<String> startModelNoSearchListByExcel(@RequestParam("file") MultipartFile file,
                                                        @RequestParam("accountId") String accountId,
                                                        @RequestParam(value = "searchType", required = false,
                                                                defaultValue = "shoes") String searchType,
                                                        @RequestParam(value = "maxListCount", required = false,
                                                                defaultValue = "0") Integer maxListCount)
            throws IOException {
        if (StrUtil.isBlank(accountId)) {
            return Result.buildError("accountId不能为空");
        }
        List<ModelNoSearchExcel> rows = EasyExcel.read(file.getInputStream())
                .head(ModelNoSearchExcel.class)
                .sheet()
                .doReadSync();
        if (rows == null || rows.isEmpty()) {
            return Result.buildError("Excel中未找到数据");
        }
        Long taskId = taskExecutorManager.startModelNoSearchList(accountId, rows, searchType,
                maxListCount != null ? maxListCount : 0);
        if (taskId == null) {
            return Result.buildError("账号不存在或Excel中未找到有效货号");
        }
        return Result.buildSuccess(String.valueOf(taskId));
    }

    // ==================== StockX 货号搜索上架 ====================

    @PostMapping("stockx/startModelNoSearchList")
    public Result<String> startModelNoSearchList(@RequestParam("file") MultipartFile file,
                                                  @RequestParam("accountId") String accountId,
                                                  @RequestParam(value = "operation", required = false,
                                                          defaultValue = "fetch_price") String operationCode) throws IOException {
        ModelSearchOperation operation = ModelSearchOperation.fromCode(operationCode);
        if (operation == null) {
            return Result.buildError("无效的操作类型: " + operationCode);
        }
        Long taskId;
        if (operation == ModelSearchOperation.FETCH_PRICE) {
            List<ModelNoSearchExcel> list = EasyExcel.read(file.getInputStream())
                    .head(ModelNoSearchExcel.class)
                    .sheet()
                    .doReadSync();
            if (list == null || list.isEmpty()) {
                return Result.buildError("Excel中未找到数据");
            }
            boolean hasInvalidRow = list.stream().anyMatch(row -> row == null
                    || StrUtil.isBlank(row.getModelNo()) || StrUtil.isBlank(row.getSize()));
            if (hasInvalidRow) {
                return Result.buildError("获取最低价时，Excel中的货号和尺码均为必填");
            }
            taskId = taskExecutorManager.startModelSearchPriceFetch(accountId, list);
        } else if (operation == ModelSearchOperation.CREATE_LISTING) {
            List<ModelSearchListingExcel> list = EasyExcel.read(file.getInputStream())
                    .head(ModelSearchListingExcel.class)
                    .sheet()
                    .doReadSync();
            if (list == null || list.isEmpty()) {
                return Result.buildError("Excel中未找到上架数据");
            }
            taskId = taskExecutorManager.startModelSearchListing(accountId, list);
        } else {
            List<ModelSearchListingByModelExcel> list = EasyExcel.read(file.getInputStream())
                    .head(ModelSearchListingByModelExcel.class)
                    .sheet()
                    .doReadSync();
            if (list == null || list.isEmpty()) {
                return Result.buildError("Excel中未找到上架数据");
            }
            taskId = taskExecutorManager.startModelSearchListingByModel(accountId, list);
        }
        if (taskId == null) {
            return Result.buildError("账号不存在");
        }
        return Result.buildSuccess(String.valueOf(taskId));
    }

    // ==================== StockX 获取上架商品 ====================

    @PostMapping("stockx/startPurchaseGuidance")
    public Result<String> startPurchaseGuidance(@RequestParam("file") MultipartFile file,
                                                @RequestParam("accountId") String accountId) throws IOException {
        List<ModelNoSearchExcel> rows = EasyExcel.read(file.getInputStream())
                .head(ModelNoSearchExcel.class).sheet().doReadSync();
        if (rows == null || rows.isEmpty()) return Result.buildError("Excel中未找到数据");
        if (rows.stream().anyMatch(row -> row == null || StrUtil.isBlank(row.getModelNo())
                || StrUtil.isBlank(row.getSize()))) {
            return Result.buildError("Excel中的货号和尺码均为必填");
        }
        Long taskId = taskExecutorManager.startPurchaseGuidance(accountId, rows);
        return taskId != null ? Result.buildSuccess(String.valueOf(taskId)) : Result.buildError("账号不存在或输入为空");
    }

    @PostMapping("stockx/startKeywordPurchaseGuidance")
    public Result<String> startKeywordPurchaseGuidance(@RequestBody JSONObject body) {
        String accountId = body.getString("accountId");
        String keywords = body.getString("keywords");
        if (StrUtil.isBlank(accountId) || StrUtil.isBlank(keywords)) {
            return Result.buildError("accountId和keywords不能为空");
        }
        Integer pageCount = body.getInteger("pageCount");
        if (pageCount != null && (pageCount < 1 || pageCount > 50)) {
            return Result.buildError("查询页数必须在1到50之间");
        }
        String searchType = body.getString("searchType");
        if (StrUtil.isNotBlank(searchType) && SearchTypeEnum.from(searchType.trim()) == null) {
            return Result.buildError("搜索类型无效: " + searchType + "（仅支持 shoes / clothes）");
        }
        String sorts = body.getString("sorts");
        if (StrUtil.isNotBlank(sorts)) {
            List<String> invalidSorts = java.util.Arrays.stream(sorts.split("[,\\n]"))
                    .map(String::trim).filter(StrUtil::isNotBlank)
                    .filter(sort -> StockXSortEnum.from(sort) == null).toList();
            if (!invalidSorts.isEmpty()) {
                return Result.buildError("排序方式无效: " + String.join(",", invalidSorts));
            }
        }
        Long taskId = taskExecutorManager.startKeywordPurchaseGuidance(accountId, keywords,
                sorts, pageCount != null ? pageCount : 3, StrUtil.trim(searchType));
        return taskId != null ? Result.buildSuccess(String.valueOf(taskId)) : Result.buildError("账号不存在或关键词为空");
    }

    @PostMapping("stockx/startFetchListings")
    public Result<String> startFetchListings(@RequestBody JSONObject body) {
        String accountId = body.getString("accountId");
        String inventoryType = body.getString("inventoryType");
        if (StrUtil.isBlank(accountId) || StrUtil.isBlank(inventoryType)) {
            return Result.buildError("accountId和inventoryType不能为空");
        }
        Long taskId = taskExecutorManager.startFetchListings(accountId, inventoryType);
        if (taskId == null) {
            return Result.buildError("任务已在运行或账号不存在");
        }
        return Result.buildSuccess(String.valueOf(taskId));
    }

    // ==================== StockX 订单延期 ====================

    @PostMapping("stockx/startShippingExtension")
    public Result<String> startShippingExtension(@RequestBody JSONObject body) {
        String accountId = body.getString("accountId");
        if (StrUtil.isBlank(accountId)) {
            return Result.buildError("accountId不能为空");
        }
        Long taskId = shippingExtensionService.startManualAccount(accountId);
        if (taskId == null) {
            return Result.buildError("任务正在运行、账号不存在或账号未启用");
        }
        return Result.buildSuccess(String.valueOf(taskId));
    }

    // ==================== StockX 补单 ====================

    @PostMapping("stockx/startReplenishment")
    public Result<String> startReplenishment(@RequestBody JSONObject body) {
        String accountId = body.getString("accountId");
        String soldStartTime = body.getString("soldStartTime");
        String soldEndTime = body.getString("soldEndTime");
        if (StrUtil.isBlank(accountId) || StrUtil.isBlank(soldStartTime) || StrUtil.isBlank(soldEndTime)) {
            return Result.buildError("accountId和售出时间范围不能为空");
        }
        try {
            DateTimeFormatter formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
            Instant startTime = LocalDateTime.parse(soldStartTime, formatter)
                    .atZone(ZoneId.of("Asia/Shanghai")).toInstant();
            Instant endTime = LocalDateTime.parse(soldEndTime, formatter)
                    .atZone(ZoneId.of("Asia/Shanghai")).toInstant();
            if (!startTime.isBefore(endTime)) {
                return Result.buildError("售出开始时间必须早于结束时间");
            }
            Long taskId = replenishmentService.startManualAccount(accountId, startTime, endTime);
            if (taskId == null) {
                return Result.buildError("任务正在运行、账号不存在或账号未启用");
            }
            return Result.buildSuccess(String.valueOf(taskId));
        } catch (DateTimeParseException e) {
            return Result.buildError("售出时间格式应为yyyy-MM-dd HH:mm:ss");
        }
    }

    // ==================== StockX 下架 ====================

    @PostMapping("stockx/uploadDelistExcel")
    public Result<Integer> uploadDelistExcel(@RequestParam("file") MultipartFile file,
                                              @RequestParam("accountId") String accountId,
                                              @RequestParam("inventoryType") String inventoryType) throws IOException {
        if (StockXConfig.getAccount(accountId) == null) {
            return Result.buildError("账号不存在: " + accountId);
        }
        if (!"STANDARD".equals(inventoryType) && !"CUSTODIAL".equals(inventoryType)) {
            return Result.buildError("无效的库存类型: " + inventoryType);
        }
        List<StockXDelistInputExcel> list = EasyExcel.read(file.getInputStream())
                .head(StockXDelistInputExcel.class)
                .sheet()
                .doReadSync();
        try {
            ShoesContext.loadDelistExcel(accountId, inventoryType, list);
        } catch (IllegalArgumentException e) {
            return Result.buildError(e.getMessage());
        }
        configManager.saveDelistExcel(accountId, inventoryType);
        return Result.buildSuccess(ShoesContext.getDelistList(accountId, inventoryType).size());
    }

    @GetMapping("stockx/delistExcelData")
    public Result<List<Map<String, Object>>> getDelistExcelData(@RequestParam("accountId") String accountId,
                                                                 @RequestParam("inventoryType") String inventoryType) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (var item : ShoesContext.getDelistList(accountId, inventoryType)) {
            result.add(Map.of(
                    "listingId", item.getListingId() != null ? item.getListingId() : "",
                    "styleId", item.getStyleId() != null ? item.getStyleId() : "",
                    "size", item.getSize() != null ? item.getSize() : ""
            ));
        }
        return Result.buildSuccess(result);
    }

    @PostMapping("stockx/startDelist")
    public Result<String> startDelist(@RequestBody JSONObject body) {
        String accountId = body.getString("accountId");
        String inventoryType = body.getString("inventoryType");
        if (StrUtil.isBlank(accountId) || StrUtil.isBlank(inventoryType)) {
            return Result.buildError("accountId和inventoryType不能为空");
        }
        if (!"STANDARD".equals(inventoryType) && !"CUSTODIAL".equals(inventoryType)) {
            return Result.buildError("无效的库存类型: " + inventoryType);
        }
        DelistMode delistMode = DelistMode.fromCode(body.getString("delistMode"));
        if (delistMode == null) {
            return Result.buildError("无效的下架类型: " + body.getString("delistMode"));
        }
        if (delistMode == DelistMode.EXCEL && ShoesContext.getDelistList(accountId, inventoryType).isEmpty()) {
            return Result.buildError("请先上传下架Excel");
        }
        Long taskId = taskExecutorManager.startDelist(accountId, inventoryType, delistMode);
        if (taskId == null) {
            return Result.buildError("任务已在运行或账号不存在");
        }
        return Result.buildSuccess(String.valueOf(taskId));
    }

    /** 兼容旧前端：未传模式时仍按 Excel 下架处理。 */
    @PostMapping("stockx/startExcelDelist")
    public Result<String> startExcelDelist(@RequestBody JSONObject body) {
        if (StrUtil.isBlank(body.getString("delistMode"))) {
            body.put("delistMode", DelistMode.EXCEL.getCode());
        }
        return startDelist(body);
    }

    // ==================== StockX 获取订单 ====================

    @PostMapping("stockx/startFetchOrders")
    public Result<String> startFetchOrders(@RequestBody JSONObject body) {
        String accountId = body.getString("accountId");
        var orderTypes = body.getJSONArray("orderTypes");
        if (StrUtil.isBlank(accountId) || orderTypes == null || orderTypes.isEmpty()) {
            return Result.buildError("accountId和orderTypes不能为空");
        }
        LinkedHashSet<StockXOrderCategory> categories = new LinkedHashSet<>();
        for (String code : orderTypes.toJavaList(String.class)) {
            StockXOrderCategory category = StockXOrderCategory.fromCode(code).orElse(null);
            if (category == null || category.isShipment()) {
                return Result.buildError("无效的订单类型: " + code);
            }
            categories.add(category);
        }
        Long taskId = taskExecutorManager.startFetchOrders(accountId, new ArrayList<>(categories));
        if (taskId == null) {
            return Result.buildError("任务已在运行或账号不存在");
        }
        return Result.buildSuccess(String.valueOf(taskId));
    }

    // ==================== StockX 获取货运信息 ====================

    @PostMapping("stockx/startFetchShipments")
    public Result<String> startFetchShipments(@RequestBody JSONObject body) {
        if (body == null || !(body.get("accountId") instanceof String accountId)
                || StrUtil.isBlank(accountId)
                || !(body.get("shipmentTypes") instanceof List<?> types) || types.isEmpty()) {
            return Result.buildError("accountId和shipmentTypes不能为空，shipmentTypes必须为数组");
        }
        LinkedHashSet<StockXOrderCategory> categories = new LinkedHashSet<>();
        for (Object type : types) {
            StockXOrderCategory category = type instanceof String code
                    ? StockXOrderCategory.fromCode(code).orElse(null) : null;
            if (category == null || !category.isShipment()) {
                return Result.buildError("无效的货运类型，仅支持packed、shipped、received");
            }
            categories.add(category);
        }
        Long taskId = taskExecutorManager.startFetchShipments(accountId, new ArrayList<>(categories));
        return taskId == null ? Result.buildError("货运任务已在运行或账号不存在")
                : Result.buildSuccess(String.valueOf(taskId));
    }

    // ==================== StockX 购买 ====================

    @PostMapping("stockx/startPurchase")
    public Result<String> startPurchase(@RequestBody JSONObject body) {
        String accountId = body.getString("accountId");
        if (StrUtil.isBlank(accountId)) {
            return Result.buildError("accountId不能为空");
        }
        StockXPurchaseOperation operation = StockXPurchaseOperation.fromCode(body.getString("operation"));
        if (operation == null) {
            return Result.buildError("无效的购买操作: " + body.getString("operation"));
        }
        if (operation == StockXPurchaseOperation.CREATE_BIDS
                || operation == StockXPurchaseOperation.UPDATE_BIDS) {
            return Result.buildError(operation.getLabel() + "请使用Excel上传接口");
        }
        Long taskId = taskExecutorManager.startPurchase(accountId, operation);
        if (taskId == null) {
            return Result.buildError("该账号的「" + operation.getLabel() + "」任务已在运行，或账号不存在");
        }
        return Result.buildSuccess(String.valueOf(taskId));
    }

    @PostMapping("stockx/startDeleteBids")
    public Result<String> startDeleteBids(@RequestParam("file") MultipartFile file,
                                          @RequestParam("accountId") String accountId) throws IOException {
        if (StrUtil.isBlank(accountId)) {
            return Result.buildError("accountId不能为空");
        }
        String fileError = validateExcelFile(file, "货号Excel");
        if (fileError != null) {
            return Result.buildError(fileError);
        }
        List<StockXBidDeleteInputExcel> rows;
        try {
            rows = EasyExcel.read(file.getInputStream())
                    .head(StockXBidDeleteInputExcel.class)
                    .sheet()
                    .doReadSync();
        } catch (RuntimeException e) {
            return Result.buildError("无法读取Excel，请确认文件格式和表头为货号");
        }
        LinkedHashMap<String, StockXBidDeleteInputExcel> uniqueRows = new LinkedHashMap<>();
        if (rows != null) {
            for (StockXBidDeleteInputExcel row : rows) {
                if (row == null || StrUtil.isBlank(row.getStyleId())) {
                    continue;
                }
                String normalized = row.getStyleId().trim().toUpperCase(Locale.ROOT);
                row.setStyleId(normalized);
                uniqueRows.putIfAbsent(normalized, row);
            }
        }
        if (uniqueRows.isEmpty()) {
            return Result.buildError("Excel中未找到有效货号");
        }
        Long taskId = taskExecutorManager.startDeleteBids(accountId,
                new ArrayList<>(uniqueRows.values()));
        if (taskId == null) {
            return Result.buildError("任务已在运行、账号不存在或Excel中未找到有效货号");
        }
        return Result.buildSuccess(String.valueOf(taskId));
    }

    @PostMapping("stockx/startCreateBids")
    public Result<String> startCreateBids(@RequestParam("file") MultipartFile file,
                                          @RequestParam("accountId") String accountId,
                                          @RequestParam(value = "feeMonitorEnabled", defaultValue = "false")
                                          boolean feeMonitorEnabled,
                                          @RequestParam(value = "merchantFeeRate", defaultValue = "0.07")
                                          BigDecimal merchantFeeRate,
                                          @RequestParam(value = "minMerchantFee", defaultValue = "5.79")
                                          BigDecimal minMerchantFee,
                                          @RequestParam(value = "transferFeeRate", defaultValue = "0.03")
                                          BigDecimal transferFeeRate) throws IOException {
        if (StrUtil.isBlank(accountId)) {
            return Result.buildError("accountId不能为空");
        }
        StockXBidFeePolicy feePolicy;
        try {
            feePolicy = new StockXBidFeePolicy(feeMonitorEnabled, merchantFeeRate,
                    minMerchantFee, transferFeeRate, false);
        } catch (IllegalArgumentException e) {
            return Result.buildError(e.getMessage());
        }
        String fileError = validateBidExcelFile(file);
        if (fileError != null) {
            return Result.buildError(fileError);
        }
        List<StockXBidInputExcel> rows;
        try {
            rows = EasyExcel.read(file.getInputStream())
                    .head(StockXBidInputExcel.class)
                    .sheet()
                    .doReadSync();
        } catch (RuntimeException e) {
            return Result.buildError("无法读取Excel，请确认文件格式和表头正确");
        }
        String rowsError = validateBidRows(rows);
        if (rowsError != null) {
            return Result.buildError(rowsError);
        }
        Long taskId = taskExecutorManager.startCreateBids(accountId, rows, feePolicy);
        if (taskId == null) {
            return Result.buildError("任务已在运行、账号不存在或Excel输入为空");
        }
        return Result.buildSuccess(String.valueOf(taskId));
    }

    public Result<String> startCreateBids(MultipartFile file, String accountId) throws IOException {
        return startCreateBids(file, accountId, false,
                StockXBidFeePolicy.DEFAULT_MERCHANT_FEE_RATE,
                StockXBidFeePolicy.DEFAULT_MIN_MERCHANT_FEE,
                StockXBidFeePolicy.DEFAULT_TRANSFER_FEE_RATE);
    }

    @PostMapping("stockx/startUpdateBids")
    public Result<String> startUpdateBids(@RequestParam("file") MultipartFile file,
                                          @RequestParam("accountId") String accountId,
                                          @RequestParam(value = "interval", defaultValue = "300")
                                          long intervalSeconds,
                                          @RequestParam(value = "feeMonitorEnabled", defaultValue = "false")
                                          boolean feeMonitorEnabled,
                                          @RequestParam(value = "merchantFeeRate", defaultValue = "0.07")
                                          BigDecimal merchantFeeRate,
                                          @RequestParam(value = "minMerchantFee", defaultValue = "5.79")
                                          BigDecimal minMerchantFee,
                                          @RequestParam(value = "transferFeeRate", defaultValue = "0.03")
                                          BigDecimal transferFeeRate,
                                          @RequestParam(value = "processOutsideExcel", defaultValue = "false")
                                          boolean processOutsideExcel) throws IOException {
        if (StrUtil.isBlank(accountId)) {
            return Result.buildError("accountId不能为空");
        }
        if (intervalSeconds < 60 || intervalSeconds > 86400) {
            return Result.buildError("轮询间隔必须在60到86400秒之间");
        }
        StockXBidFeePolicy feePolicy;
        try {
            feePolicy = new StockXBidFeePolicy(feeMonitorEnabled, merchantFeeRate,
                    minMerchantFee, transferFeeRate, processOutsideExcel);
        } catch (IllegalArgumentException e) {
            return Result.buildError(e.getMessage());
        }
        String fileError = validateBidExcelFile(file);
        if (fileError != null) {
            return Result.buildError(fileError);
        }
        List<StockXBidUpdateInputExcel> rows;
        try {
            rows = EasyExcel.read(file.getInputStream())
                    .head(StockXBidUpdateInputExcel.class)
                    .sheet()
                    .doReadSync();
        } catch (RuntimeException e) {
            return Result.buildError("无法读取Excel，请确认文件格式和表头为出价ID、价格、费率配置是否启用");
        }
        String rowsError = validateBidUpdateRows(rows, feePolicy.enabled());
        if (rowsError != null) {
            return Result.buildError(rowsError);
        }
        Long taskId = taskExecutorManager.startUpdateBids(accountId, rows, intervalSeconds, feePolicy);
        if (taskId == null) {
            return Result.buildError("任务已在运行、账号不存在或Excel输入为空");
        }
        return Result.buildSuccess(String.valueOf(taskId));
    }

    public Result<String> startUpdateBids(MultipartFile file, String accountId,
                                          long intervalSeconds) throws IOException {
        return startUpdateBids(file, accountId, intervalSeconds, false,
                StockXBidFeePolicy.DEFAULT_MERCHANT_FEE_RATE,
                StockXBidFeePolicy.DEFAULT_MIN_MERCHANT_FEE,
                StockXBidFeePolicy.DEFAULT_TRANSFER_FEE_RATE, false);
    }

    private String validateBidExcelFile(MultipartFile file) {
        return validateExcelFile(file, "出价Excel");
    }

    private String validateExcelFile(MultipartFile file, String label) {
        if (file == null || file.isEmpty()) {
            return "请上传" + label;
        }
        if (file.getSize() > MAX_BID_EXCEL_SIZE) {
            return label + "不能超过10MB";
        }
        String filename = StrUtil.blankToDefault(file.getOriginalFilename(), "").toLowerCase(Locale.ROOT);
        if (!filename.endsWith(".xlsx") && !filename.endsWith(".xls")) {
            return "仅支持.xlsx或.xls格式";
        }
        return null;
    }

    private String validateBidRows(List<StockXBidInputExcel> rows) {
        if (rows == null || rows.isEmpty()) {
            return "Excel中未找到出价数据";
        }
        Set<String> seen = new HashSet<>();
        for (int index = 0; index < rows.size(); index++) {
            StockXBidInputExcel row = rows.get(index);
            int excelRow = index + 2;
            if (row == null || StrUtil.isBlank(row.getStyleId())) {
                return "出价Excel第" + excelRow + "行的货号必填";
            }
            if (StrUtil.isBlank(row.getSize()) && StrUtil.isBlank(row.getVariantId())) {
                return "出价Excel第" + excelRow + "行的尺码和variantId至少填写一个";
            }
            BigDecimal price = row.getPrice();
            if (price == null || price.compareTo(BigDecimal.ZERO) <= 0) {
                return "出价Excel第" + excelRow + "行的价格必须大于0";
            }
            if (price.stripTrailingZeros().scale() > 0) {
                return "出价Excel第" + excelRow + "行的价格必须为整数美元";
            }
            row.setStyleId(row.getStyleId().trim());
            row.setSize(StrUtil.isBlank(row.getSize()) ? null : row.getSize().trim());
            row.setVariantId(StrUtil.isBlank(row.getVariantId()) ? null : row.getVariantId().trim());
            row.setPrice(price.stripTrailingZeros());
            String duplicateKey = row.getVariantId() != null
                    ? "variant\u0000" + row.getVariantId().toLowerCase(Locale.ROOT)
                    : row.getStyleId().toUpperCase(Locale.ROOT) + "\u0000"
                    + row.getSize().toUpperCase(Locale.ROOT).replaceAll("\\s+", "");
            if (!seen.add(duplicateKey)) {
                return row.getVariantId() != null
                        ? "出价Excel第" + excelRow + "行的variantId重复"
                        : "出价Excel第" + excelRow + "行的货号和尺码重复";
            }
        }
        return null;
    }

    private String validateBidUpdateRows(List<StockXBidUpdateInputExcel> rows,
                                         boolean feeMonitorEnabled) {
        if (rows == null || rows.isEmpty()) {
            return "Excel中未找到修改出价数据";
        }
        Set<String> seen = new HashSet<>();
        for (int index = 0; index < rows.size(); index++) {
            StockXBidUpdateInputExcel row = rows.get(index);
            int excelRow = index + 2;
            if (row == null || StrUtil.isBlank(row.getBidId())) {
                return "修改出价Excel第" + excelRow + "行的出价ID必填";
            }
            BigDecimal price = row.getPrice();
            if (price == null || price.compareTo(BigDecimal.ZERO) <= 0) {
                return "修改出价Excel第" + excelRow + "行的价格必须大于0";
            }
            if (price.stripTrailingZeros().scale() > 0) {
                return "修改出价Excel第" + excelRow + "行的价格必须为整数美元";
            }
            row.setBidId(row.getBidId().trim());
            row.setPrice(price.stripTrailingZeros());
            if (feeMonitorEnabled) {
                Boolean rowFeeEnabled;
                try {
                    rowFeeEnabled = StockXBidFeePolicy.parseExcelEnabled(row.getFeeConfigEnabled());
                } catch (IllegalArgumentException e) {
                    return "修改出价Excel第" + excelRow + "行的" + e.getMessage();
                }
                if (rowFeeEnabled == null) {
                    return "修改出价Excel第" + excelRow + "行的费率配置是否启用必填";
                }
                row.setFeeConfigEnabled(rowFeeEnabled ? "是" : "否");
            } else {
                row.setFeeConfigEnabled(null);
            }
            if (!seen.add(row.getBidId().toLowerCase(Locale.ROOT))) {
                return "修改出价Excel第" + excelRow + "行的出价ID重复";
            }
        }
        return null;
    }

}
