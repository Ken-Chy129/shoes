package cn.ken.shoes.manager;

import cn.ken.shoes.ShoesContext;
import cn.ken.shoes.common.PriceDownType;
import cn.ken.shoes.model.excel.StockXDelistInputExcel;
import cn.ken.shoes.model.excel.ModelNoSearchExcel;
import cn.ken.shoes.model.excel.ModelSearchListingByModelExcel;
import cn.ken.shoes.model.excel.ModelSearchListingExcel;
import cn.ken.shoes.model.excel.StockXBidDeleteInputExcel;
import cn.ken.shoes.model.excel.StockXBidInputExcel;
import cn.ken.shoes.model.excel.StockXBidUpdateInputExcel;
import cn.ken.shoes.model.excel.EbayListingExcel;
import cn.ken.shoes.model.excel.EbayTrackingExcel;
import cn.ken.shoes.model.excel.EbayPoisonListingExcel;
import cn.ken.shoes.model.excel.EbayProfitTargetExcel;
import cn.ken.shoes.model.excel.EbayProfitRuleExcel;
import cn.ken.shoes.model.excel.EbayItemIdExcel;
import cn.ken.shoes.model.excel.EbaySetPriceExcel;
import cn.ken.shoes.model.excel.EbaySetQuantityExcel;
import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Component
public class TaskInputSnapshotStore {

    private static final String PRICE_DOWN_FILE = "price-down.json";
    private static final String DELIST_FILE = "delist.json";
    private static final String MODEL_SEARCH_PRICE_FILE = "model-search-price.json";
    private static final String MODEL_SEARCH_LISTING_FILE = "model-search-listing.json";
    private static final String MODEL_SEARCH_LISTING_BY_MODEL_FILE = "model-search-listing-by-model.json";
    private static final String SEARCH_MODEL_NO_FILE = "search-model-no.json";
    private static final String CREATE_BIDS_FILE = "create-bids.json";
    private static final String UPDATE_BIDS_FILE = "update-bids.json";
    private static final String DELETE_BIDS_FILE = "delete-bids.json";
    private static final String PURCHASE_GUIDANCE_FILE = "purchase-guidance.json";
    private static final String EBAY_BULK_LISTING_FILE = "ebay-bulk-listing.json";
    private static final String EBAY_POISON_LISTING_FILE = "ebay-poison-listing.json";
    private static final String EBAY_TRACKING_FILE = "ebay-tracking.json";
    private static final String EBAY_PROFIT_TARGETS_FILE = "ebay-profit-targets.json";
    private static final String EBAY_PROFIT_RULES_FILE = "ebay-profit-rules.json";
    private static final String EBAY_ITEM_ID_FILE = "ebay-item-ids.json";
    private static final String EBAY_SET_PRICE_FILE = "ebay-set-price.json";
    private static final String EBAY_SET_QUANTITY_FILE = "ebay-set-quantity.json";

    private final Path root;

    public TaskInputSnapshotStore() {
        this(Paths.get("files/task-input"));
    }

    public TaskInputSnapshotStore(Path root) {
        this.root = root.toAbsolutePath().normalize();
    }

    public void savePriceDown(Long taskId, Map<String, ShoesContext.PriceDownConfig> input) {
        JSONObject data = new JSONObject(true);
        input.forEach((key, config) -> data.put(key, new JSONObject()
                .fluentPut("minPrice", config.minPrice())
                .fluentPut("skip", config.skip())
                .fluentPut("priceDownType", config.type().getCode())));
        write(taskPath(taskId, PRICE_DOWN_FILE), data.toJSONString());
    }

    public Optional<Map<String, ShoesContext.PriceDownConfig>> loadPriceDown(Long taskId) {
        Path path = taskPath(taskId, PRICE_DOWN_FILE);
        if (!Files.exists(path)) {
            return Optional.empty();
        }
        try {
            JSONObject data = JSON.parseObject(Files.readString(path));
            Map<String, ShoesContext.PriceDownConfig> result = new LinkedHashMap<>();
            data.forEach((key, value) -> {
                JSONObject config = (JSONObject) value;
                result.put(key, new ShoesContext.PriceDownConfig(
                        config.getIntValue("minPrice"), config.getBooleanValue("skip"),
                        PriceDownType.fromCode(config.getString("priceDownType"))));
            });
            return Optional.of(result);
        } catch (Exception e) {
            throw new IllegalStateException("读取压价任务输入快照失败: " + taskId, e);
        }
    }

    public void saveDelist(Long taskId, List<StockXDelistInputExcel> input) {
        write(taskPath(taskId, DELIST_FILE), JSON.toJSONString(input));
    }

    public Optional<List<StockXDelistInputExcel>> loadDelist(Long taskId) {
        Path path = taskPath(taskId, DELIST_FILE);
        if (!Files.exists(path)) {
            return Optional.empty();
        }
        try {
            List<StockXDelistInputExcel> input = JSON.parseArray(Files.readString(path), StockXDelistInputExcel.class);
            return Optional.of(input != null ? List.copyOf(input) : List.of());
        } catch (Exception e) {
            throw new IllegalStateException("读取下架任务输入快照失败: " + taskId, e);
        }
    }

    public void saveModelSearchPriceInput(Long taskId, List<ModelNoSearchExcel> input) {
        write(taskPath(taskId, MODEL_SEARCH_PRICE_FILE), JSON.toJSONString(input));
    }

    public Optional<List<ModelNoSearchExcel>> loadModelSearchPriceInput(Long taskId) {
        return loadList(taskId, MODEL_SEARCH_PRICE_FILE, ModelNoSearchExcel.class, "获取最低价");
    }

    public void saveModelSearchListingInput(Long taskId, List<ModelSearchListingExcel> input) {
        write(taskPath(taskId, MODEL_SEARCH_LISTING_FILE), JSON.toJSONString(input));
    }

    public Optional<List<ModelSearchListingExcel>> loadModelSearchListingInput(Long taskId) {
        return loadList(taskId, MODEL_SEARCH_LISTING_FILE, ModelSearchListingExcel.class, "指定价格上架");
    }

    public void saveModelSearchListingByModelInput(Long taskId, List<ModelSearchListingByModelExcel> input) {
        write(taskPath(taskId, MODEL_SEARCH_LISTING_BY_MODEL_FILE), JSON.toJSONString(input));
    }

    public Optional<List<ModelSearchListingByModelExcel>> loadModelSearchListingByModelInput(Long taskId) {
        return loadList(taskId, MODEL_SEARCH_LISTING_BY_MODEL_FILE,
                ModelSearchListingByModelExcel.class, "按货号尺码上架");
    }

    public void saveSearchModelNoInput(Long taskId, List<ModelNoSearchExcel> input) {
        write(taskPath(taskId, SEARCH_MODEL_NO_FILE), JSON.toJSONString(input));
    }

    public Optional<List<ModelNoSearchExcel>> loadSearchModelNoInput(Long taskId) {
        return loadList(taskId, SEARCH_MODEL_NO_FILE, ModelNoSearchExcel.class, "货号搜索上架");
    }

    public void saveCreateBidsInput(Long taskId, List<StockXBidInputExcel> input) {
        write(taskPath(taskId, CREATE_BIDS_FILE), JSON.toJSONString(input));
    }

    public Optional<List<StockXBidInputExcel>> loadCreateBidsInput(Long taskId) {
        return loadList(taskId, CREATE_BIDS_FILE, StockXBidInputExcel.class, "创建出价");
    }

    public void saveUpdateBidsInput(Long taskId, List<StockXBidUpdateInputExcel> input) {
        write(taskPath(taskId, UPDATE_BIDS_FILE), JSON.toJSONString(input));
    }

    public Optional<List<StockXBidUpdateInputExcel>> loadUpdateBidsInput(Long taskId) {
        return loadList(taskId, UPDATE_BIDS_FILE, StockXBidUpdateInputExcel.class, "修改出价");
    }

    public void saveDeleteBidsInput(Long taskId, List<StockXBidDeleteInputExcel> input) {
        write(taskPath(taskId, DELETE_BIDS_FILE), JSON.toJSONString(input));
    }

    public Optional<List<StockXBidDeleteInputExcel>> loadDeleteBidsInput(Long taskId) {
        return loadList(taskId, DELETE_BIDS_FILE, StockXBidDeleteInputExcel.class, "指定货号撤销出价");
    }

    public void savePurchaseGuidanceInput(Long taskId, List<ModelNoSearchExcel> input) {
        write(taskPath(taskId, PURCHASE_GUIDANCE_FILE), JSON.toJSONString(input));
    }

    public Optional<List<ModelNoSearchExcel>> loadPurchaseGuidanceInput(Long taskId) {
        return loadList(taskId, PURCHASE_GUIDANCE_FILE, ModelNoSearchExcel.class, "购买价格参考");
    }

    public void saveEbayBulkListingInput(Long taskId, List<EbayListingExcel> input) {
        write(taskPath(taskId, EBAY_BULK_LISTING_FILE), JSON.toJSONString(input));
    }

    public Optional<List<EbayListingExcel>> loadEbayBulkListingInput(Long taskId) {
        return loadList(taskId, EBAY_BULK_LISTING_FILE, EbayListingExcel.class, "eBay批量上架");
    }

    public void saveEbayPoisonListingInput(Long taskId, List<EbayPoisonListingExcel> input) {
        write(taskPath(taskId, EBAY_POISON_LISTING_FILE), JSON.toJSONString(input));
    }

    public Optional<List<EbayPoisonListingExcel>> loadEbayPoisonListingInput(Long taskId) {
        return loadList(taskId, EBAY_POISON_LISTING_FILE, EbayPoisonListingExcel.class, "eBay得物价上架");
    }

    public void saveEbayTrackingInput(Long taskId, List<EbayTrackingExcel> input) {
        write(taskPath(taskId, EBAY_TRACKING_FILE), JSON.toJSONString(input));
    }

    public Optional<List<EbayTrackingExcel>> loadEbayTrackingInput(Long taskId) {
        return loadList(taskId, EBAY_TRACKING_FILE, EbayTrackingExcel.class, "eBay添加追踪号码");
    }

    public void saveEbayProfitTargets(Long taskId, List<EbayProfitTargetExcel> input) {
        write(taskPath(taskId, EBAY_PROFIT_TARGETS_FILE), JSON.toJSONString(input));
    }

    public Optional<List<EbayProfitTargetExcel>> loadEbayProfitTargets(Long taskId) {
        return loadList(taskId, EBAY_PROFIT_TARGETS_FILE, EbayProfitTargetExcel.class, "eBay盈利改价");
    }

    public void saveEbayProfitRules(Long taskId, List<EbayProfitRuleExcel> input) {
        write(taskPath(taskId, EBAY_PROFIT_RULES_FILE), JSON.toJSONString(input));
    }

    public Optional<List<EbayProfitRuleExcel>> loadEbayProfitRules(Long taskId) {
        return loadList(taskId, EBAY_PROFIT_RULES_FILE, EbayProfitRuleExcel.class, "eBay盈利改价");
    }

    public void saveEbayItemIdInput(Long taskId, List<EbayItemIdExcel> input) {
        write(taskPath(taskId, EBAY_ITEM_ID_FILE), JSON.toJSONString(input));
    }

    public Optional<List<EbayItemIdExcel>> loadEbayItemIdInput(Long taskId) {
        return loadList(taskId, EBAY_ITEM_ID_FILE, EbayItemIdExcel.class, "eBay物品编号");
    }

    public void saveEbaySetPriceInput(Long taskId, List<EbaySetPriceExcel> input) {
        write(taskPath(taskId, EBAY_SET_PRICE_FILE), JSON.toJSONString(input));
    }

    public Optional<List<EbaySetPriceExcel>> loadEbaySetPriceInput(Long taskId) {
        return loadList(taskId, EBAY_SET_PRICE_FILE, EbaySetPriceExcel.class, "指定尺码改价");
    }

    public void saveEbaySetQuantityInput(Long taskId, List<EbaySetQuantityExcel> input) {
        write(taskPath(taskId, EBAY_SET_QUANTITY_FILE), JSON.toJSONString(input));
    }

    public Optional<List<EbaySetQuantityExcel>> loadEbaySetQuantityInput(Long taskId) {
        return loadList(taskId, EBAY_SET_QUANTITY_FILE, EbaySetQuantityExcel.class, "指定尺码改库存");
    }

    private <T> Optional<List<T>> loadList(Long taskId, String fileName, Class<T> type, String label) {
        Path path = taskPath(taskId, fileName);
        if (!Files.exists(path)) {
            return Optional.empty();
        }
        try {
            List<T> input = JSON.parseArray(Files.readString(path), type);
            return Optional.of(input != null ? List.copyOf(input) : List.of());
        } catch (Exception e) {
            throw new IllegalStateException("读取" + label + "任务输入快照失败: " + taskId, e);
        }
    }

    private Path taskPath(Long taskId, String fileName) {
        if (taskId == null || taskId <= 0) {
            throw new IllegalArgumentException("非法任务ID");
        }
        return root.resolve(String.valueOf(taskId)).resolve(fileName).normalize();
    }

    private void write(Path path, String content) {
        try {
            Files.createDirectories(path.getParent());
            Files.writeString(path, content);
        } catch (IOException e) {
            throw new IllegalStateException("保存任务输入快照失败: " + path.getFileName(), e);
        }
    }
}
