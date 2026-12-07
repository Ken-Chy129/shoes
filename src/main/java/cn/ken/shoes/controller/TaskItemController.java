package cn.ken.shoes.controller;

import cn.hutool.core.util.StrUtil;
import cn.ken.shoes.common.PageResult;
import cn.ken.shoes.common.TaskTypeEnum;
import cn.ken.shoes.common.ModelSearchOperation;
import cn.ken.shoes.common.StockXPurchaseOperation;
import cn.ken.shoes.model.excel.StockXShipmentTaskExcel;
import cn.ken.shoes.mapper.TaskItemMapper;
import cn.ken.shoes.mapper.TaskMapper;
import cn.ken.shoes.model.entity.TaskDO;
import cn.ken.shoes.model.entity.TaskItemDO;
import cn.ken.shoes.model.excel.TaskItemExcel;
import cn.ken.shoes.model.excel.ModelSearchListingExcel;
import cn.ken.shoes.model.excel.StockXOrderTaskExcel;
import cn.ken.shoes.model.excel.StockXListingTaskExcel;
import cn.ken.shoes.model.excel.StockXPurchaseGuidanceExcel;
import cn.ken.shoes.model.excel.StockXPurchaseOrderExcel;
import cn.ken.shoes.model.excel.EbayListingTaskExcel;
import cn.ken.shoes.service.EbayOrderFetchService;
import cn.ken.shoes.service.EbayOrderReportBuilder;
import cn.ken.shoes.service.EbayTrackingUploadService;
import com.alibaba.excel.EasyExcel;
import com.alibaba.fastjson.JSONObject;
import jakarta.annotation.Resource;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.bind.annotation.*;

import cn.ken.shoes.common.Result;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.List;

@RestController
@RequestMapping("taskItem")
public class TaskItemController {

    @Resource
    private TaskItemMapper taskItemMapper;

    @Resource
    private TaskMapper taskMapper;

    @Resource
    private EbayOrderFetchService ebayOrderFetchService;

    @Resource
    private cn.ken.shoes.service.EbayListingManageService ebayListingManageService;

    @GetMapping("page")
    public PageResult<List<TaskItemDO>> queryTaskItems(
            @RequestParam Long taskId,
            @RequestParam(required = false) Integer round,
            @RequestParam(required = false) String operateResult,
            @RequestParam(required = false) String styleId,
            @RequestParam(required = false) String euSize,
            @RequestParam(defaultValue = "1") Integer pageIndex,
            @RequestParam(defaultValue = "15") Integer pageSize) {
        int startIndex = (pageIndex - 1) * pageSize;
        List<TaskItemDO> items = taskItemMapper.selectByCondition(taskId, round, operateResult, styleId, euSize, startIndex, pageSize);
        Long total = taskItemMapper.countByCondition(taskId, round, operateResult, styleId, euSize);
        PageResult<List<TaskItemDO>> result = PageResult.buildSuccess(items);
        result.setTotal(total);
        return result;
    }

    @GetMapping("operateResults")
    public Result<List<String>> getOperateResults(@RequestParam Long taskId) {
        return Result.buildSuccess(taskItemMapper.selectDistinctOperateResults(taskId));
    }

    @GetMapping("export")
    public void exportTaskItems(
            @RequestParam Long taskId,
            @RequestParam(required = false) Integer round,
            @RequestParam(required = false) String operateResult,
            @RequestParam(required = false) String styleId,
            @RequestParam(required = false) String euSize,
            HttpServletResponse response) throws IOException {
        // 查询所有符合条件的数据（不分页）
        List<TaskItemDO> items = taskItemMapper.selectByCondition(taskId, round, operateResult, styleId, euSize, 0, Integer.MAX_VALUE);

        TaskDO task = taskMapper.selectById(taskId);
        String fileName = buildExportFileName(taskId);
        response.setContentType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
        response.setCharacterEncoding("utf-8");
        String encodedName = URLEncoder.encode(fileName, StandardCharsets.UTF_8).replace("+", "%20");
        response.setHeader("Content-disposition", "attachment;filename*=utf-8''" + encodedName + ".xlsx");

        if (task != null && EbayOrderFetchService.TASK_TYPE.equals(task.getTaskType())) {
            writeEbayOrderReport(response, taskId, items);
            return;
        }

        if (task != null && EbayTrackingUploadService.TASK_TYPE.equals(task.getTaskType())) {
            SimpleDateFormat trackingDateFormat = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss");
            List<List<String>> head = List.of(List.of("订单编号"), List.of("追踪号码"), List.of("物流公司"),
                    List.of("物品编号"), List.of("标题"), List.of("SKU"), List.of("执行结果"), List.of("执行时间"));
            List<List<String>> data = new ArrayList<>();
            for (TaskItemDO item : items) {
                data.add(java.util.Arrays.asList(StrUtil.nullToEmpty(item.getOrderNumber()),
                        StrUtil.nullToEmpty(item.getTrackingNumber()), StrUtil.nullToEmpty(item.getShippingCarrier()),
                        StrUtil.nullToEmpty(item.getListingId()), StrUtil.nullToEmpty(item.getTitle()),
                        StrUtil.nullToEmpty(item.getSku()), StrUtil.nullToEmpty(item.getOperateResult()),
                        item.getOperateTime() == null ? "" : trackingDateFormat.format(item.getOperateTime())));
            }
            EasyExcel.write(response.getOutputStream()).head(head).sheet("eBay追踪号码").doWrite(data);
            return;
        }

        if (task != null && cn.ken.shoes.service.EbayListingManageService.FETCH_TASK_TYPE.equals(task.getTaskType())) {
            writeEbayListingReport(response, taskId, items);
            return;
        }

        if (task != null && (cn.ken.shoes.service.EbayListingManageService.END_TASK_TYPE.equals(task.getTaskType())
                || cn.ken.shoes.service.EbayListingManageService.RELIST_TASK_TYPE.equals(task.getTaskType())
                || cn.ken.shoes.service.EbayListingManageService.REBIND_DECOUPLED_TASK_TYPE.equals(task.getTaskType())
                || cn.ken.shoes.service.EbayListingManageService.SET_PRICE_TASK_TYPE.equals(task.getTaskType())
                || cn.ken.shoes.service.EbayListingManageService.SET_QUANTITY_TASK_TYPE.equals(task.getTaskType()))) {
            SimpleDateFormat manageDateFormat = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss");
            boolean relist = cn.ken.shoes.service.EbayListingManageService.RELIST_TASK_TYPE.equals(task.getTaskType())
                    || cn.ken.shoes.service.EbayListingManageService.REBIND_DECOUPLED_TASK_TYPE.equals(task.getTaskType());
            boolean setPrice = cn.ken.shoes.service.EbayListingManageService.SET_PRICE_TASK_TYPE.equals(task.getTaskType());
            boolean setQuantity = cn.ken.shoes.service.EbayListingManageService.SET_QUANTITY_TASK_TYPE
                    .equals(task.getTaskType());
            List<List<String>> head = new ArrayList<>(List.of(List.of("物品编号")));
            if (relist) {
                head.add(List.of("新物品编号"));
            }
            if (setPrice) {
                head.addAll(List.of(List.of("尺码"), List.of("SKU"), List.of("原价格($)"), List.of("新价格($)")));
            }
            if (setQuantity) {
                head.addAll(List.of(List.of("尺码"), List.of("SKU"), List.of("新库存")));
            }
            head.addAll(List.of(List.of("货号"), List.of("标题"), List.of("执行结果"), List.of("执行时间")));
            List<List<String>> data = new ArrayList<>();
            for (TaskItemDO item : items) {
                List<String> row = new ArrayList<>(List.of(StrUtil.nullToEmpty(item.getListingId())));
                if (relist) {
                    row.add(StrUtil.nullToEmpty(item.getOfferId()));
                }
                if (setPrice) {
                    row.addAll(java.util.Arrays.asList(StrUtil.nullToEmpty(item.getSize()),
                            StrUtil.nullToEmpty(item.getSku()), plain(item.getCurrentPrice()),
                            plain(item.getTargetPrice())));
                }
                if (setQuantity) {
                    row.addAll(java.util.Arrays.asList(StrUtil.nullToEmpty(item.getSize()),
                            StrUtil.nullToEmpty(item.getSku()),
                            item.getListingQuantity() == null ? "" : String.valueOf(item.getListingQuantity())));
                }
                row.addAll(java.util.Arrays.asList(StrUtil.nullToEmpty(item.getStyleId()),
                        StrUtil.nullToEmpty(item.getTitle()), StrUtil.nullToEmpty(item.getOperateResult()),
                        item.getOperateTime() == null ? "" : manageDateFormat.format(item.getOperateTime())));
                data.add(row);
            }
            EasyExcel.write(response.getOutputStream()).head(head).sheet("执行明细").doWrite(data);
            return;
        }

        boolean promoProfitTask = task != null
                && cn.ken.shoes.service.EbayProfitPriceService.PROMO_TASK_TYPE.equals(task.getTaskType());
        if (task != null && (promoProfitTask
                || cn.ken.shoes.service.EbayProfitPriceService.TASK_TYPE.equals(task.getTaskType()))) {
            SimpleDateFormat profitDateFormat = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss");
            List<List<String>> head = List.of(List.of("轮次"), List.of("物品编号"), List.of("SKU"), List.of("货号"),
                    List.of("尺码"), List.of("标题"), List.of("原价格($)"), List.of("新价格($)"), List.of("库存"),
                    List.of("得物价(¥)"), List.of("利润(¥)"), List.of("执行结果"), List.of("执行时间"));
            List<List<String>> data = new ArrayList<>();
            for (TaskItemDO item : items) {
                data.add(java.util.Arrays.asList(item.getRound() == null ? "" : String.valueOf(item.getRound()),
                        StrUtil.nullToEmpty(item.getListingId()), StrUtil.nullToEmpty(item.getSku()),
                        StrUtil.nullToEmpty(item.getStyleId()), StrUtil.nullToEmpty(item.getEuSize()),
                        StrUtil.nullToEmpty(item.getTitle()), plain(item.getCurrentPrice()), plain(item.getTargetPrice()),
                        item.getListingQuantity() == null ? "" : String.valueOf(item.getListingQuantity()),
                        plain(item.getPoisonPrice()), plain(item.getProfit35()),
                        StrUtil.nullToEmpty(item.getOperateResult()),
                        item.getOperateTime() == null ? "" : profitDateFormat.format(item.getOperateTime())));
            }
            EasyExcel.write(response.getOutputStream()).head(head)
                    .sheet(promoProfitTask ? "eBay活动改价" : "eBay盈利改价").doWrite(data);
            return;
        }

        if (task != null && ("ebay_bulk_listing".equals(task.getTaskType())
                || "ebay_poison_listing".equals(task.getTaskType())
                || "ebay_price_sync".equals(task.getTaskType())
                || "ebay_delist".equals(task.getTaskType())
                || "ebay_zero_stock".equals(task.getTaskType()))) {
            SimpleDateFormat ebayDateFormat = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss");
            List<EbayListingTaskExcel> ebayRows = new ArrayList<>();
            for (TaskItemDO item : items) {
                EbayListingTaskExcel excel = new EbayListingTaskExcel();
                excel.setSku(item.getSku());
                excel.setOfferId(item.getOfferId());
                excel.setListingId(item.getListingId());
                excel.setBrand(item.getBrand());
                excel.setTitle(item.getTitle());
                excel.setStyleId(item.getStyleId());
                excel.setSize(item.getSize());
                excel.setQuantity(item.getListingQuantity());
                excel.setPrice(item.getCurrentPrice());
                excel.setPoisonPrice(item.getPoisonPrice());
                excel.setOperateResult(item.getOperateResult());
                excel.setOperateTime(item.getOperateTime() != null
                        ? ebayDateFormat.format(item.getOperateTime()) : "-");
                ebayRows.add(excel);
            }
            EasyExcel.write(response.getOutputStream(), EbayListingTaskExcel.class)
                    .sheet("eBay商品明细")
                    .doWrite(ebayRows);
            return;
        }

        if (task != null && TaskTypeEnum.UPDATE_CUSTODIAL_PRICES.getCode().equals(task.getTaskType())) {
            List<List<String>> head = List.of(List.of("listingId"), List.of("货号"), List.of("尺码"),
                    List.of("标题"), List.of("原价格($)"), List.of("目标价格($)"), List.of("执行结果"), List.of("执行时间"));
            SimpleDateFormat dateFormat = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss");
            List<List<String>> data = items.stream().map(item -> List.of(
                    StrUtil.nullToEmpty(item.getListingId()), StrUtil.nullToEmpty(item.getStyleId()),
                    StrUtil.nullToEmpty(item.getSize()), StrUtil.nullToEmpty(item.getTitle()),
                    plain(item.getCurrentPrice()), plain(item.getTargetPrice()),
                    StrUtil.nullToEmpty(item.getOperateResult()),
                    item.getOperateTime() == null ? "" : dateFormat.format(item.getOperateTime()))).toList();
            EasyExcel.write(response.getOutputStream()).head(head).sheet("寄存改价明细").doWrite(data);
            return;
        }

        if (task != null && TaskTypeEnum.FETCH_SHIPMENTS.getCode().equals(task.getTaskType())) {
            SimpleDateFormat dateFormat = new SimpleDateFormat("yyyy-MM-dd");
            List<StockXShipmentTaskExcel> rows = new ArrayList<>();
            for (TaskItemDO item : items) {
                StockXShipmentTaskExcel row = new StockXShipmentTaskExcel();
                row.setShipmentId(item.getShipmentId());
                row.setTrackingNumber(item.getTrackingNumber());
                row.setStatus(item.getOrderStatus());
                row.setOrderNumber(item.getOrderNumber());
                row.setId(item.getListingId());
                row.setProductId(item.getProductId());
                row.setTitle(item.getTitle());
                row.setStyleId(item.getStyleId());
                row.setSize(item.getSize());
                row.setEuSize(item.getEuSize());
                row.setSalePrice(formatMoney(item.getSalePrice(), item.getCurrencyCode()));
                row.setSoldOn(item.getSoldOn() == null ? "-" : dateFormat.format(item.getSoldOn()));
                row.setShipByDate(item.getOperateTime() == null ? "-" : dateFormat.format(item.getOperateTime()));
                rows.add(row);
            }
            EasyExcel.write(response.getOutputStream(), StockXShipmentTaskExcel.class)
                    .sheet("货运明细").doWrite(rows);
            return;
        }

        if (task != null && TaskTypeEnum.FETCH_ORDERS.getCode().equals(task.getTaskType())) {
            List<StockXOrderTaskExcel> orderExcelList = new ArrayList<>();
            SimpleDateFormat orderDateFormat = new SimpleDateFormat("yyyy-MM-dd");
            for (TaskItemDO item : items) {
                StockXOrderTaskExcel excel = new StockXOrderTaskExcel();
                excel.setId(item.getListingId());
                excel.setProductId(item.getProductId());
                excel.setTitle(item.getTitle());
                excel.setStyleId(item.getStyleId());
                excel.setSize(item.getSize());
                excel.setEuSize(item.getEuSize());
                excel.setOrderNumber(item.getOrderNumber());
                excel.setPurchaseOrderNumber(item.getPurchaseOrderNumber());
                excel.setPurchasePrice(formatMoney(item.getPurchasePrice(), item.getPurchaseCurrencyCode()));
                excel.setSoldOn(item.getSoldOn() != null ? orderDateFormat.format(item.getSoldOn()) : "-");
                boolean pending = "待处理".equals(item.getOrderStatus());
                excel.setShipByDate(pending && item.getOperateTime() != null
                        ? orderDateFormat.format(item.getOperateTime()) : "-");
                excel.setSalePrice(formatMoney(item.getSalePrice(), item.getCurrencyCode()));
                excel.setPayoutAmount("销售完成".equals(item.getOrderStatus())
                        ? formatMoney(item.getPayoutAmount(), item.getCurrencyCode()) : "-");
                excel.setPoisonPrice(pending && item.getPoisonPrice() != null
                        ? "¥" + item.getPoisonPrice() : "-");
                excel.setStatus(item.getOrderStatus());
                excel.setExtensionStatus(pending ? item.getOperateResult() : "-");
                excel.setReplenishmentOrder(!pending ? "-" : item.getReplenishmentOrder() == null
                        ? "未判定" : item.getReplenishmentOrder() ? "补单" : "正常单");
                orderExcelList.add(excel);
            }
            EasyExcel.write(response.getOutputStream(), StockXOrderTaskExcel.class)
                    .sheet("订单明细")
                    .doWrite(orderExcelList);
            return;
        }

        if (task != null && TaskTypeEnum.PURCHASE_GUIDANCE.getCode().equals(task.getTaskType())) {
            List<StockXPurchaseGuidanceExcel> rows = new ArrayList<>();
            for (TaskItemDO item : items) {
                StockXPurchaseGuidanceExcel row = new StockXPurchaseGuidanceExcel();
                row.setStyleId(item.getStyleId()); row.setSize(item.getSize()); row.setEuSize(item.getEuSize());
                row.setTitle(item.getTitle()); row.setVariantId(item.getProductId());
                row.setHighestBidPrice(item.getHighestBidPrice()); row.setLowestAskPrice(item.getLowestPrice());
                row.setFlexLowestAskPrice(item.getFlexLowestPrice());
                row.setPoisonPrice(item.getPoisonPrice());
                row.setLatestSalePrice(item.getSalePrice()); row.setLatestSaleAt(item.getSoldOn());
                row.setAveragePrice7d(item.getAverageSalePrice7d()); row.setMedianPrice7d(item.getMedianSalePrice7d());
                row.setSalesCount7d(item.getSalesCount7d()); row.setAveragePrice30d(item.getAverageSalePrice30d());
                row.setMedianPrice30d(item.getMedianSalePrice30d()); row.setSalesCount30d(item.getSalesCount30d());
                row.setAveragePrice90d(item.getAverageSalePrice90d()); row.setMedianPrice90d(item.getMedianSalePrice90d());
                row.setSalesCount90d(item.getSalesCount90d()); row.setRecommendedBid(item.getRecommendedBid());
                row.setReferencePriceLabel(item.getReferencePriceLabel()); row.setReferenceSalePrice(item.getReferenceSalePrice());
                row.setSalesTrend(item.getSalesTrend()); row.setSalesActivity(item.getSalesActivity());
                row.setReason(item.getOperateResult()); rows.add(row);
            }
            EasyExcel.write(response.getOutputStream(), StockXPurchaseGuidanceExcel.class)
                    .sheet("购买价格参考").doWrite(rows);
            return;
        }

        if (task != null && TaskTypeEnum.PURCHASE.getCode().equals(task.getTaskType())
                && isPurchaseOrderOperation(task)) {
            // 买家侧订单/历史记录的价格存放在 salePrice，通用导出只读 currentPrice，会把价格列全部导成 "-"。
            SimpleDateFormat purchaseDateFormat = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss");
            List<StockXPurchaseOrderExcel> purchaseRows = new ArrayList<>();
            for (TaskItemDO item : items) {
                StockXPurchaseOrderExcel excel = new StockXPurchaseOrderExcel();
                excel.setOrderNumber(item.getOrderNumber());
                excel.setChainId(item.getListingId());
                excel.setVariantId(item.getProductId());
                excel.setBrand(item.getBrand());
                excel.setTitle(item.getTitle());
                excel.setStyleId(item.getStyleId());
                excel.setSize(item.getSize());
                excel.setEuSize(item.getEuSize());
                excel.setPurchasePrice(formatMoney(item.getSalePrice(), item.getCurrencyCode()));
                excel.setOrderStatus(item.getOrderStatus());
                excel.setPurchaseTime(item.getSoldOn() != null
                        ? purchaseDateFormat.format(item.getSoldOn()) : "-");
                purchaseRows.add(excel);
            }
            EasyExcel.write(response.getOutputStream(), StockXPurchaseOrderExcel.class)
                    .sheet("购买明细")
                    .doWrite(purchaseRows);
            return;
        }

        if (task != null && TaskTypeEnum.MODEL_SEARCH.getCode().equals(task.getTaskType())) {
            JSONObject params = task.getParams() != null ? JSONObject.parseObject(task.getParams()) : new JSONObject();
            if (ModelSearchOperation.fromCode(params.getString("operation")) != null) {
                List<ModelSearchListingExcel> modelSearchRows = new ArrayList<>();
                for (TaskItemDO item : items) {
                    ModelSearchListingExcel excel = new ModelSearchListingExcel();
                    excel.setVariantId(item.getProductId());
                    excel.setBrand(item.getBrand());
                    excel.setTitle(item.getTitle());
                    excel.setModelNo(item.getStyleId());
                    excel.setUsSize(item.getSize());
                    excel.setEuSize(item.getEuSize());
                    excel.setStandardLowestPrice(item.getLowestPrice());
                    excel.setFlexLowestPrice(item.getFlexLowestPrice());
                    excel.setTargetPrice(item.getTargetPrice());
                    excel.setQuantity(item.getListingQuantity());
                    excel.setOperateResult(item.getOperateResult());
                    modelSearchRows.add(excel);
                }
                EasyExcel.write(response.getOutputStream(), ModelSearchListingExcel.class)
                        .sheet("货号搜索上架")
                        .doWrite(modelSearchRows);
                return;
            }
        }

        // 转换为 Excel 模型
        SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss");
        boolean custodialListings = task != null && TaskTypeEnum.FETCH_LISTINGS.getCode().equals(task.getTaskType())
                && StrUtil.isNotBlank(task.getParams())
                && "CUSTODIAL".equals(JSONObject.parseObject(task.getParams()).getString("inventoryType"));
        List<TaskItemExcel> excelList = new ArrayList<>();
        for (TaskItemDO item : items) {
            TaskItemExcel excel;
            if (custodialListings) {
                StockXListingTaskExcel listing = new StockXListingTaskExcel();
                listing.setPurchaseOrderNumber(item.getPurchaseOrderNumber());
                listing.setPurchasePrice(formatMoney(item.getPurchasePrice(), item.getPurchaseCurrencyCode()));
                excel = listing;
            } else {
                excel = new TaskItemExcel();
            }
            excel.setListingId(item.getListingId());
            excel.setVariantId(item.getProductId());
            excel.setBrand(item.getBrand());
            excel.setTitle(item.getTitle());
            excel.setRound(item.getRound());
            excel.setStyleId(item.getStyleId());
            excel.setSize(item.getSize());
            excel.setEuSize(item.getEuSize());
            excel.setCurrentPrice(item.getCurrentPrice() != null ? "$" + item.getCurrentPrice() : "-");
            excel.setLowestPrice(item.getLowestPrice() != null ? "$" + item.getLowestPrice() : "-");
            excel.setFlexLowestPrice(item.getFlexLowestPrice() != null ? "$" + item.getFlexLowestPrice() : "-");
            excel.setHighestBidPrice(item.getHighestBidPrice() != null ? "$" + item.getHighestBidPrice() : "-");
            excel.setHighestBidCount(item.getHighestBidCount());
            excel.setSecondHighestBidPrice(item.getSecondHighestBidPrice() != null
                    ? "$" + item.getSecondHighestBidPrice() : "-");
            excel.setSecondHighestBidCount(item.getSecondHighestBidCount());
            excel.setListingQuantity(item.getListingQuantity());
            excel.setPoisonPrice(item.getPoisonPrice() != null ? "¥" + item.getPoisonPrice() : "-");
            excel.setPoison35Price(item.getPoison35Price() != null ? "¥" + item.getPoison35Price() : "-");
            excel.setProfit35(item.getProfit35() != null ? "$" + item.getProfit35().setScale(2, java.math.RoundingMode.HALF_UP) : "-");
            excel.setProfitRate35(item.getProfitRate35() != null ? String.format("%.2f%%", item.getProfitRate35().doubleValue() * 100) : "-");
            excel.setOperateResult(item.getOperateResult());
            excel.setOperateTime(item.getOperateTime() != null ? sdf.format(item.getOperateTime()) : "-");
            excelList.add(excel);
        }

        // 写入 Excel
        EasyExcel.write(response.getOutputStream(), custodialListings ? StockXListingTaskExcel.class : TaskItemExcel.class)
                .sheet("任务明细")
                .doWrite(excelList);
    }

    private String formatMoney(java.math.BigDecimal amount, String currencyCode) {
        if (amount == null) {
            return "-";
        }
        String prefix = "USD".equals(currencyCode) ? "$" : (StrUtil.isNotBlank(currencyCode) ? currencyCode + " " : "");
        return prefix + amount.setScale(2, java.math.RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
    }

    private boolean isPurchaseOrderOperation(TaskDO task) {
        if (StrUtil.isBlank(task.getParams())) {
            return false;
        }
        StockXPurchaseOperation operation;
        try {
            operation = StockXPurchaseOperation.fromCode(
                    JSONObject.parseObject(task.getParams()).getString("operation"));
        } catch (RuntimeException e) {
            return false;
        }
        return operation == StockXPurchaseOperation.ORDERS || operation == StockXPurchaseOperation.HISTORY;
    }

    /**
     * eBay 订单导出：列与卖家中心「下载报告」一致，末尾追加 货号/US码/EU码/订单日期/发货截止日期。
     * 有筛选条件时只导出筛选后的订单行。
     */
    private void writeEbayOrderReport(HttpServletResponse response, Long taskId,
                                      List<TaskItemDO> items) throws IOException {
        List<String> columns = EbayOrderReportBuilder.allColumns();
        List<java.util.LinkedHashMap<String, String>> rows = ebayOrderFetchService.loadReport(taskId)
                .orElseGet(ArrayList::new);
        java.util.Set<String> selectedOrders = new java.util.HashSet<>();
        for (TaskItemDO item : items) {
            selectedOrders.add(item.getOrderNumber() + "|" + item.getListingId());
        }
        List<List<String>> head = new ArrayList<>();
        for (String column : columns) {
            head.add(List.of(column));
        }
        List<List<String>> data = new ArrayList<>();
        if (rows.isEmpty()) {
            SimpleDateFormat dateFormat = new SimpleDateFormat("yyyy-MM-dd HH:mm");
            dateFormat.setTimeZone(java.util.TimeZone.getTimeZone("Asia/Shanghai"));
            for (TaskItemDO item : items) {
                java.util.Map<String, String> row = new java.util.HashMap<>();
                row.put("订单编号", item.getOrderNumber());
                row.put("物品编号", item.getListingId());
                row.put("物品标题", item.getTitle());
                row.put("自定义标签", item.getSku());
                row.put("成交价", item.getSalePrice() == null ? "" : "US $" + item.getSalePrice());
                row.put(EbayOrderReportBuilder.COL_STYLE_ID, item.getStyleId());
                row.put(EbayOrderReportBuilder.COL_US_SIZE, item.getSize());
                row.put(EbayOrderReportBuilder.COL_EU_SIZE, item.getEuSize());
                row.put(EbayOrderReportBuilder.COL_ORDER_DATE,
                        item.getSoldOn() == null ? "" : dateFormat.format(item.getSoldOn()));
                row.put(EbayOrderReportBuilder.COL_SHIP_BY,
                        item.getOperateTime() == null ? "" : dateFormat.format(item.getOperateTime()));
                data.add(columns.stream().map(column -> StrUtil.nullToEmpty(row.get(column))).toList());
            }
        } else {
            for (java.util.LinkedHashMap<String, String> row : rows) {
                if (!selectedOrders.contains(row.get("订单编号") + "|" + row.get("物品编号"))) {
                    continue;
                }
                data.add(columns.stream().map(column -> StrUtil.nullToEmpty(row.get(column))).toList());
            }
        }
        EasyExcel.write(response.getOutputStream()).head(head).sheet("eBay订单").doWrite(data);
    }

    private String buildExportFileName(Long taskId) {
        TaskDO task = taskMapper.selectById(taskId);
        if (task == null) {
            return "任务明细_" + taskId;
        }
        StringBuilder sb = new StringBuilder();
        // 平台
        String platform = task.getPlatform();
        if ("stockx".equals(platform)) {
            sb.append("StockX");
        } else if ("kickscrew".equals(platform)) {
            sb.append("KC");
        } else if ("ebay".equals(platform)) {
            sb.append("eBay");
        } else if (StrUtil.isNotBlank(platform)) {
            sb.append(platform);
        }
        // 任务类型
        TaskTypeEnum type = TaskTypeEnum.fromCode(task.getTaskType());
        if (type != null) {
            sb.append("_").append(type.getDesc());
        } else if (StrUtil.isNotBlank(task.getTaskType())) {
            sb.append("_").append(task.getTaskType());
        }
        // 账号
        if (StrUtil.isNotBlank(task.getAccountName())) {
            sb.append("_").append(task.getAccountName());
        }
        // 时间
        if (task.getStartTime() != null) {
            sb.append("_").append(new SimpleDateFormat("MMdd_HHmm").format(task.getStartTime()));
        }
        return sb.toString();
    }

    /**
     * 一张表，一个尺码一行，每行都带上所在链接的信息。前 4 列（物品编号、尺码、新价格、SKU）与「指定尺码改价」
     * 模板一致：填好「新价格」即可直接上传改价；第一列物品编号也可直接用于按编号下架 / 重新上架。
     */
    private void writeEbayListingReport(HttpServletResponse response, Long taskId, List<TaskItemDO> items)
            throws IOException {
        java.util.Set<String> wanted = new java.util.HashSet<>();
        for (TaskItemDO item : items) {
            wanted.add(item.getListingId());
        }
        List<cn.ken.shoes.service.EbayListingManageService.ListingRow> rows = ebayListingManageService
                .loadReport(taskId).orElse(List.of()).stream().filter(row -> wanted.contains(row.itemId())).toList();
        List<List<String>> head = java.util.stream.Stream.of("物品编号", "尺码", "新价格(USD)", "SKU", "当前价($)",
                "库存", "已售", "EU码", "状态", "发货地", "正品保证", "品牌", "货号", "标题", "链接在售尺码", "链接在售尺码数", "链接总库存",
                "链接已售", "链接最低价($)", "链接最高价($)", "剩余时间", "结束时间", "浏览人数", "收藏人数", "开始时间",
                "商品组SKU", "来源", "原刊登编号", "重新上架后编号", "分类", "链接")
                .map(List::of).toList();
        List<List<String>> data = new ArrayList<>();
        for (var row : rows) {
            List<String> listingCols = java.util.Arrays.asList(row.status(), StrUtil.nullToEmpty(row.shipFrom()),
                    StrUtil.nullToEmpty(row.authenticity()), StrUtil.nullToEmpty(row.brand()),
                    StrUtil.nullToEmpty(row.styleId()), StrUtil.nullToEmpty(row.title()),
                    StrUtil.nullToEmpty(row.sizes()), String.valueOf(row.sizeCount()), String.valueOf(row.quantity()),
                    String.valueOf(row.sold()), plain(row.minPrice()), plain(row.maxPrice()),
                    StrUtil.nullToEmpty(row.timeLeft()), StrUtil.nullToEmpty(row.endTime()),
                    row.views() == null ? "未获取" : String.valueOf(row.views()), String.valueOf(row.watchers()),
                    StrUtil.nullToEmpty(row.startTime()), StrUtil.nullToEmpty(row.sku()),
                    StrUtil.nullToEmpty(row.source()), StrUtil.nullToEmpty(row.relistParentId()),
                    StrUtil.nullToEmpty(row.relistedItemId()), StrUtil.nullToEmpty(row.category()),
                    StrUtil.nullToEmpty(row.url()));
            var sizes = row.sizeRows() == null || row.sizeRows().isEmpty()
                    ? List.of(new cn.ken.shoes.service.EbayListingManageService.SizeRow(row.itemId(), null, null,
                    null, 0, 0, null))
                    : row.sizeRows();
            for (var size : sizes) {
                List<String> line = new ArrayList<>(java.util.Arrays.asList(row.itemId(),
                        StrUtil.nullToEmpty(size.size()), "", StrUtil.nullToEmpty(size.sku()), plain(size.price()),
                        String.valueOf(size.quantity()), String.valueOf(size.sold()),
                        StrUtil.nullToEmpty(size.euSize())));
                line.addAll(listingCols);
                data.add(line);
            }
        }
        EasyExcel.write(response.getOutputStream()).head(head).sheet("刊登明细").doWrite(data);
    }

    private static String plain(Object value) {
        if (value == null) {
            return "";
        }
        return value instanceof java.math.BigDecimal decimal ? decimal.toPlainString() : String.valueOf(value);
    }
}
