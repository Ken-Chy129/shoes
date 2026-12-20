package cn.ken.shoes.common;

import lombok.AllArgsConstructor;
import lombok.Getter;

/**
 * 任务类型枚举
 */
@Getter
@AllArgsConstructor
public enum TaskTypeEnum {

    LISTING("listing", "上架", true),
    PRICE_DOWN("price_down", "压价", true),
    LIGHTNING_PRICE_DOWN("lightning_price_down", "闪电压价", true),
    FETCH_LISTINGS("fetch_listings", "获取上架商品", false),
    UPDATE_CUSTODIAL_PRICES("update_custodial_prices", "修改寄存商品价格", false),
    EXCEL_DELIST("excel_delist", "下架", false),
    MODEL_SEARCH("model_search", "货号搜索上架", true),
    FETCH_ORDERS("fetch_orders", "获取订单", false),
    FETCH_SHIPMENTS("fetch_shipments", "获取货运信息", false),
    PURCHASE("purchase", "购买", false),
    PURCHASE_GUIDANCE("purchase_guidance", "购买价格参考", false),
    EXTEND_SHIPPING("extend_shipping", "订单延期", false),
    REPLENISHMENT("replenishment", "补单", false),
    EBAY_BULK_LISTING("ebay_bulk_listing", "eBay批量上架", false),
    EBAY_POISON_LISTING("ebay_poison_listing", "eBay得物价上架", false),
    EBAY_PRICE_SYNC("ebay_price_sync", "eBay定时改价", true),
    EBAY_PROFIT_PRICE("ebay_profit_price", "eBay盈利改价", true),
    EBAY_PROMO_PROFIT_PRICE("ebay_promo_profit_price", "eBay活动改价", true),
    EBAY_DELIST("ebay_delist", "eBay下架", false),
    EBAY_ZERO_STOCK("ebay_zero_stock", "eBay库存清零", false),
    EBAY_FETCH_ORDERS("ebay_fetch_orders", "eBay获取订单", false),
    EBAY_ADD_TRACKING("ebay_add_tracking", "eBay添加追踪号码", false),
    EBAY_FETCH_LISTINGS("ebay_fetch_listings", "获取刊登", false),
    EBAY_END_LISTINGS("ebay_end_listings", "按编号下架", false),
    EBAY_RELIST_LISTINGS("ebay_relist_listings", "按编号重新上架", false),
    EBAY_SET_PRICE("ebay_set_price", "指定尺码改价", false),
    EBAY_SET_QUANTITY("ebay_set_quantity", "指定尺码改库存", false),
    EBAY_REBIND_DECOUPLED("ebay_rebind_decoupled", "修复脱钩刊登", false),
    ;

    private final String code;
    private final String desc;

    /**
     * 服务重启时是否自动重新拉起该类型的运行中任务
     */
    private final boolean resumeOnStartup;

    public static TaskTypeEnum fromCode(String code) {
        for (TaskTypeEnum type : values()) {
            if (type.getCode().equals(code)) {
                return type;
            }
        }
        return null;
    }
}
