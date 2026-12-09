package cn.ken.shoes.service;

import cn.ken.shoes.client.EbayApiException;
import cn.ken.shoes.client.EbayQuotaExceededException;
import cn.ken.shoes.config.EbayProperties;
import cn.ken.shoes.manager.TaskInputSnapshotStore;
import cn.ken.shoes.mapper.EbayListingMapper;
import cn.ken.shoes.mapper.TaskItemMapper;
import cn.ken.shoes.mapper.TaskMapper;
import cn.ken.shoes.model.ebay.EbayListingRegion;
import cn.ken.shoes.model.ebay.EbayListingRequest;
import cn.ken.shoes.model.ebay.EbayListingResult;
import cn.ken.shoes.model.ebay.EbayProductMetadata;
import cn.ken.shoes.model.entity.EbayListingDO;
import cn.ken.shoes.model.entity.TaskDO;
import cn.ken.shoes.model.entity.TaskItemDO;
import cn.ken.shoes.model.excel.EbayListingExcel;
import cn.ken.shoes.util.SizeConvertUtil;
import cn.ken.shoes.util.ShoesUtil;
import com.alibaba.fastjson.JSONObject;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.Date;
import java.util.HashSet;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;

@Service
@Slf4j
public class EbayBulkListingService {

    public static final String TASK_TYPE = "ebay_bulk_listing";

    private final TaskMapper taskMapper;
    private final TaskItemMapper taskItemMapper;
    private final EbayListingMapper ebayListingMapper;
    private final TaskInputSnapshotStore snapshotStore;
    private final EbayProductMetadataService metadataService;
    private final EbayListingFactory listingFactory;
    private final EbayListingService listingService;
    private final Executor executor;
    private final EbayProperties properties;
    private final Map<Long, AtomicBoolean> running = new ConcurrentHashMap<>();

    @Autowired
    public EbayBulkListingService(TaskMapper taskMapper,
                                  TaskItemMapper taskItemMapper,
                                  EbayListingMapper ebayListingMapper,
                                  TaskInputSnapshotStore snapshotStore,
                                  EbayProductMetadataService metadataService,
                                  EbayListingFactory listingFactory,
                                  EbayListingService listingService,
                                  EbayProperties properties) {
        this(taskMapper, taskItemMapper, ebayListingMapper, snapshotStore, metadataService,
                listingFactory, listingService,
                command -> Thread.ofVirtual().name("Ebay-Bulk-Listing").start(command), properties);
    }

    EbayBulkListingService(TaskMapper taskMapper,
                           TaskItemMapper taskItemMapper,
                           EbayListingMapper ebayListingMapper,
                           TaskInputSnapshotStore snapshotStore,
                           EbayProductMetadataService metadataService,
                           EbayListingFactory listingFactory,
                           EbayListingService listingService,
                           Executor executor) {
        this(taskMapper, taskItemMapper, ebayListingMapper, snapshotStore, metadataService,
                listingFactory, listingService, executor, new EbayProperties());
    }

    EbayBulkListingService(TaskMapper taskMapper,
                                   TaskItemMapper taskItemMapper,
                                   EbayListingMapper ebayListingMapper,
                                   TaskInputSnapshotStore snapshotStore,
                                   EbayProductMetadataService metadataService,
                                   EbayListingFactory listingFactory,
                                   EbayListingService listingService,
                                   Executor executor,
                                   EbayProperties properties) {
        this.taskMapper = taskMapper;
        this.taskItemMapper = taskItemMapper;
        this.ebayListingMapper = ebayListingMapper;
        this.snapshotStore = snapshotStore;
        this.metadataService = metadataService;
        this.listingFactory = listingFactory;
        this.listingService = listingService;
        this.executor = executor;
        this.properties = properties;
    }

    public Long start(List<EbayListingExcel> rows) {
        return start(rows, EbayListingRegion.HK);
    }

    public Long start(List<EbayListingExcel> rows, EbayListingRegion region) {
        EbayListingRegion effectiveRegion = region == null ? EbayListingRegion.HK : region;
        if (!properties.isRegionConfigured(effectiveRegion)) {
            throw new IllegalArgumentException(effectiveRegion.getLabel()
                    + "上架未配置发货地点或运输政策，请联系管理员配置后再试");
        }
        EbayProperties.ListingSettings settings = properties.listingSettings(effectiveRegion);
        List<EbayListingExcel> input = rows == null ? List.of() : List.copyOf(rows);
        validateInput(input);
        TaskDO task = new TaskDO();
        task.setPlatform("ebay");
        task.setTaskType(TASK_TYPE);
        task.setAccountName(properties.getEnvironment());
        task.setStatus(TaskDO.TaskStatusEnum.RUNNING.getCode());
        task.setStartTime(new Date());
        task.setRound(0);
        task.setParams(new JSONObject(true)
                .fluentPut("inputCount", input.size())
                .fluentPut("marketplaceId", properties.getDefaultMarketplaceId())
                .fluentPut("currency", properties.getDefaultCurrency())
                .fluentPut("region", effectiveRegion.getCode())
                .fluentPut("merchantLocationKey", settings.merchantLocationKey())
                .fluentPut("fulfillmentPolicyId", settings.fulfillmentPolicyId())
                .toJSONString());
        taskMapper.insert(task);
        try {
            snapshotStore.saveEbayBulkListingInput(task.getId(), input);
            AtomicBoolean cancelled = new AtomicBoolean(false);
            running.put(task.getId(), cancelled);
            executor.execute(() -> run(task.getId(), input, cancelled, effectiveRegion));
            return task.getId();
        } catch (RuntimeException e) {
            running.remove(task.getId());
            taskMapper.updateTaskFailed(task.getId(), "任务输入保存或启动失败");
            throw e;
        }
    }

    void run(Long taskId, List<EbayListingExcel> rows) {
        run(taskId, rows, new AtomicBoolean(false));
    }

    public void cancel(Long taskId) {
        AtomicBoolean cancelled = running.get(taskId);
        if (cancelled != null) {
            cancelled.set(true);
        }
    }

    void run(Long taskId, List<EbayListingExcel> rows, AtomicBoolean cancelled) {
        run(taskId, rows, cancelled, EbayListingRegion.HK);
    }

    void run(Long taskId, List<EbayListingExcel> rows, AtomicBoolean cancelled,
             EbayListingRegion region) {
        run(taskId, rows, cancelled, region, null, null);
    }

    /**
     * poisonPriceOf：可选，给明细记录得物价（得物价上架任务用）；
     * extraAttributes：可选，合并进任务统计（如得物无价被跳过的货号数）。
     */
    void run(Long taskId, List<EbayListingExcel> rows, AtomicBoolean cancelled,
             EbayListingRegion region, java.util.function.Function<EbayListingExcel, java.math.BigDecimal> poisonPriceOf,
             JSONObject extraAttributes) {
        int succeeded = 0;
        int failed = 0;
        Map<String, List<RowContext>> groups = new LinkedHashMap<>();
        for (EbayListingExcel row : rows) {
            if (cancelled.get()) {
                break;
            }
            TaskItemDO item = initialTaskItem(taskId, row);
            if (poisonPriceOf != null) {
                item.setPoisonPrice(poisonPriceOf.apply(row));
            }
            taskItemMapper.insert(item);
            String groupKey = trim(row.getStyleId()).toUpperCase(Locale.ROOT);
            groups.computeIfAbsent(groupKey, ignored -> new ArrayList<>())
                    .add(new RowContext(row, item));
        }

        String quotaExhausted = null;
        for (Map.Entry<String, List<RowContext>> entry : groups.entrySet()) {
            if (cancelled.get()) {
                break;
            }
            List<RowContext> group = entry.getValue();
            if (quotaExhausted != null) {
                // 额度重置前继续调用必然失败，剩下的货号直接标记，不再请求 eBay。
                String error = "未上架(" + quotaExhausted + ")";
                for (RowContext context : group) {
                    context.item().setOperateResult(error);
                    context.item().setOperateTime(new Date());
                    taskItemMapper.updateById(context.item());
                }
                failed += group.size();
                continue;
            }
            try {
                List<EbayListingRequest> requests = new ArrayList<>(group.size());
                List<RowContext> buildable = new ArrayList<>(group.size());
                for (RowContext context : group) {
                    EbayProductMetadata metadata = metadataService.resolve(context.row());
                    try {
                        requests.add(listingFactory.create(context.row(), metadata, region));
                        buildable.add(context);
                    } catch (IllegalArgumentException e) {
                        // 单个尺码的属性不全（如尺码表缺这个欧码、换算不出美码）只影响这一个
                        // 尺码，同货号其它尺码照常上架。
                        log.info("eBay上架跳过尺码, taskId:{}, styleId:{}, size:{}, reason:{}",
                                taskId, entry.getKey(), context.row().getSize(), e.getMessage());
                        context.item().setOperateResult("上架失败(" + safeError(e) + ")");
                        context.item().setOperateTime(new Date());
                        taskItemMapper.updateById(context.item());
                        failed++;
                    }
                }
                if (buildable.size() < group.size()) {
                    group = buildable;
                    if (group.isEmpty()) {
                        continue;
                    }
                }
                List<EbayListingResult> results = listingService.publishGroup(
                        listingFactory.groupKey(entry.getKey(), region), requests);
                if (results.size() != group.size()) {
                    throw new IllegalStateException("eBay返回的尺码结果数量不一致");
                }
                for (int i = 0; i < group.size(); i++) {
                    markSucceeded(group.get(i).item(), requests.get(i), results.get(i));
                }
                // eBay 侧已经上架成功，映射写入失败不能把整组记为上架失败。
                for (RowContext context : group) {
                    saveListingMapping(taskId, context.item(), region);
                }
                succeeded += group.size();
            } catch (Exception e) {
                log.warn("eBay bulk listing group failed, taskId:{}, styleId:{}, sizeCount:{}, type:{}",
                        taskId, entry.getKey(), group.size(), e.getClass().getSimpleName(), e);
                if (e instanceof EbayQuotaExceededException) {
                    quotaExhausted = safeError(e);
                }
                String error = "上架失败(" + safeError(e) + ")";
                group.forEach(context -> context.item().setOperateResult(error));
                failed += group.size();
            }
            for (RowContext context : group) {
                context.item().setOperateTime(new Date());
                taskItemMapper.updateById(context.item());
            }
        }
        try {
            JSONObject attributes = new JSONObject(true)
                    .fluentPut("total", rows.size())
                    .fluentPut("succeeded", succeeded)
                    .fluentPut("failed", failed)
                    .fluentPut("remaining", rows.size() - succeeded - failed);
            if (extraAttributes != null) {
                attributes.putAll(extraAttributes);
            }
            taskMapper.updateTaskAttributes(taskId, attributes.toJSONString());
            if (cancelled.get()) {
                taskMapper.updateTaskStatus(taskId, TaskDO.TaskStatusEnum.CANCEL.getCode());
            } else if (failed == 0) {
                taskMapper.updateTaskStatus(taskId, TaskDO.TaskStatusEnum.SUCCESS.getCode());
            } else {
                taskMapper.updateTaskFailed(taskId,
                        "批量上架完成：成功 " + succeeded + "，失败 " + failed + "，请查看任务明细");
            }
        } finally {
            running.remove(taskId);
        }
    }

    private void markSucceeded(TaskItemDO item, EbayListingRequest request,
                               EbayListingResult result) {
        item.setTitle(request.getTitle());
        item.setBrand(request.getBrand());
        item.setSku(result.getSku());
        item.setOfferId(result.getOfferId());
        item.setListingId(result.getListingId());
        item.setEuSize(resolveEuSize(request, item.getSize()));
        item.setOperateResult("上架成功");
    }

    /**
     * 写入长期映射表。失败时只记日志并在明细上标注，eBay 上的商品已经存在，
     * 之后可以用 SKU 从任务明细补回映射。
     */
    private void saveListingMapping(Long taskId, TaskItemDO item, EbayListingRegion region) {
        try {
            EbayListingDO listing = new EbayListingDO();
            listing.setSku(item.getSku());
            listing.setOfferId(item.getOfferId());
            listing.setListingId(item.getListingId());
            listing.setStyleId(item.getStyleId());
            listing.setSize(item.getSize());
            listing.setEuSize(item.getEuSize());
            listing.setTitle(item.getTitle());
            listing.setBrand(item.getBrand());
            listing.setPrice(item.getCurrentPrice());
            listing.setQuantity(item.getListingQuantity());
            listing.setSourceTaskId(taskId);
            listing.setRegion((region == null ? EbayListingRegion.HK : region).getCode());
            ebayListingMapper.upsert(listing);
        } catch (Exception e) {
            log.error("eBay上架映射写入失败, taskId:{}, sku:{}, offerId:{}",
                    taskId, item.getSku(), item.getOfferId(), e);
            item.setOperateResult("上架成功(映射写入失败，改价不会覆盖该商品)");
        }
    }

    private TaskItemDO initialTaskItem(Long taskId, EbayListingExcel row) {
        TaskItemDO item = new TaskItemDO();
        item.setTaskId(taskId);
        item.setRound(0);
        item.setStyleId(trim(row.getStyleId()));
        item.setSize(trim(row.getSize()));
        item.setEuSize(resolveEuSize(null, row.getSize()));
        item.setCurrentPrice(row.getPrice());
        item.setCurrencyCode(properties.getDefaultCurrency());
        item.setListingQuantity(row.getQuantity());
        item.setOperateResult("待上架");
        item.setOperateTime(new Date());
        return item;
    }

    private String resolveEuSize(EbayListingRequest request, String rawSize) {
        if (rawSize == null || rawSize.isBlank()) {
            return null;
        }
        String normalized = ShoesUtil.normalizeUnicodeFraction(rawSize).toUpperCase(Locale.ROOT);
        if (normalized.startsWith("EU")) {
            return ShoesUtil.getShoesSizeFrom(normalized);
        }
        if (request != null && request.getBrand() != null) {
            String sizeSystem = normalized.startsWith("USW") ? "USW"
                    : normalized.startsWith("USM") ? "USM" : null;
            String sizeValue = ShoesUtil.getShoesSizeFrom(normalized);
            String department = request.getAspects() == null ? null
                    : request.getAspects().getOrDefault("Department", List.of()).stream()
                    .findFirst().orElse(null);
            String kcEuSize = SizeConvertUtil.getKcEuSizeFromUs(
                    request.getBrand(), sizeSystem, sizeValue, department, request.getTitle());
            if (kcEuSize != null) {
                return kcEuSize;
            }
            String us = request.getAspects() == null ? null
                    : request.getAspects().getOrDefault("US Shoe Size", List.of()).stream()
                    .findFirst().orElse(null);
            String eu = SizeConvertUtil.getStockXEuSize(
                    request.getBrand(), singleGenderSize(us), request.getTitle());
            if (eu != null) {
                return eu;
            }
        }
        return ShoesUtil.getShoesSizeFrom(normalized);
    }

    /**
     * eBay 的鞋码属性可能是 "9 Men/10.5 Women" 这种男女合并标签，
     * 而尺码表按单一美国码建索引，这里取男码一侧用于欧码反查。
     */
    private String singleGenderSize(String usSize) {
        if (usSize == null || !usSize.contains(" Men/")) {
            return usSize;
        }
        return usSize.substring(0, usSize.indexOf(" Men/")).trim();
    }

    private void validateInput(List<EbayListingExcel> rows) {
        if (rows.isEmpty()) {
            throw new IllegalArgumentException("Excel中没有可上架的数据");
        }
        Set<String> skuKeys = new HashSet<>();
        for (int i = 0; i < rows.size(); i++) {
            EbayListingExcel row = rows.get(i);
            try {
                if (row == null || trim(row.getStyleId()) == null) {
                    throw new IllegalArgumentException("货号不能为空");
                }
                EbayListingFactory.ParsedSize size = listingFactory.parseSize(row.getSize());
                if (row.getQuantity() == null || row.getQuantity() < 1 || row.getQuantity() > 999_999) {
                    throw new IllegalArgumentException("数量必须是1到999999之间的整数");
                }
                if (row.getPrice() == null || row.getPrice().signum() <= 0 || row.getPrice().scale() > 2) {
                    throw new IllegalArgumentException("上架价格必须是大于0且最多两位小数的USD金额");
                }
                String key = trim(row.getStyleId()).toUpperCase(Locale.ROOT) + ":" + size.normalized();
                if (!skuKeys.add(key)) {
                    throw new IllegalArgumentException("货号和尺码重复");
                }
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("第" + (i + 2) + "行：" + e.getMessage());
            }
        }
    }

    private String safeError(Exception error) {
        if (error instanceof IllegalArgumentException || error instanceof EbayApiException) {
            String message = error.getMessage();
            if (message != null && !message.isBlank()) {
                return message.length() <= 180 ? message : message.substring(0, 180);
            }
        }
        return "系统异常，请稍后重试";
    }

    private String trim(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private record RowContext(EbayListingExcel row, TaskItemDO item) {
    }
}
