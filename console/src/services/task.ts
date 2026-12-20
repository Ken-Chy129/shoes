// 任务类型常量
const TASK_TYPE = {
    LISTING: 'listing',
    PRICE_DOWN: 'price_down',
    LIGHTNING_PRICE_DOWN: 'lightning_price_down',
    FETCH_LISTINGS: 'fetch_listings',
    EXCEL_DELIST: 'excel_delist',
    MODEL_SEARCH: 'model_search',
    PURCHASE: 'purchase',
    PURCHASE_GUIDANCE: 'purchase_guidance',
    EXTEND_SHIPPING: 'extend_shipping',
    REPLENISHMENT: 'replenishment',
    EBAY_BULK_LISTING: 'ebay_bulk_listing',
    EBAY_POISON_LISTING: 'ebay_poison_listing',
    EBAY_PRICE_SYNC: 'ebay_price_sync',
    EBAY_DELIST: 'ebay_delist',
    EBAY_ZERO_STOCK: 'ebay_zero_stock',
    EBAY_FETCH_ORDERS: 'ebay_fetch_orders',
    EBAY_ADD_TRACKING: 'ebay_add_tracking',
    EBAY_PROFIT_PRICE: 'ebay_profit_price',
    EBAY_PROMO_PROFIT_PRICE: 'ebay_promo_profit_price',
    EBAY_FETCH_LISTINGS: 'ebay_fetch_listings',
    EBAY_END_LISTINGS: 'ebay_end_listings',
    EBAY_RELIST_LISTINGS: 'ebay_relist_listings',
    EBAY_SET_PRICE: 'ebay_set_price',
    EBAY_SET_QUANTITY: 'ebay_set_quantity',
    EBAY_REBIND_DECOUPLED: 'ebay_rebind_decoupled',
};

enum TASK_API {
    PAGE = '/api/task/page',
    START = '/api/task/start',
    CANCEL = '/api/task/cancel',
    STOCKX_UPLOAD_PRICE_DOWN_EXCEL = '/api/task/stockx/uploadPriceDownExcel',
    STOCKX_PRICE_DOWN_EXCEL_DATA = '/api/task/stockx/priceDownExcelData',
    // StockX Excel 多账号压价
    STOCKX_START_EXCEL_PRICE_DOWN = '/api/task/stockx/startExcelPriceDown',
    STOCKX_START_LIGHTNING_PRICE_DOWN = '/api/task/stockx/startLightningPriceDown',
    STOCKX_RATE_STATUS = '/api/task/stockx/rateStatus',
    // 任务明细
    TASK_ITEM_PAGE = '/api/taskItem/page',
    TASK_ITEM_EXPORT = '/api/taskItem/export',
    TASK_ITEM_OPERATE_RESULTS = '/api/taskItem/operateResults',
    // 删除任务
    DELETE = '/api/task/delete',
    // 按taskId取消任务
    CANCEL_BY_ID = '/api/task/cancelById',
    LIFECYCLE = '/api/task',
    // StockX 搜索上架
    START_MODEL_NO_SEARCH_LIST = '/api/task/stockx/startModelNoSearchList',
    START_SEARCH_LIST = '/api/task/stockx/startSearchList',
    START_MODEL_NO_SEARCH_LIST_BY_EXCEL = '/api/task/stockx/startModelNoSearchListByExcel',
    // StockX 获取上架商品
    START_FETCH_LISTINGS = '/api/task/stockx/startFetchListings',
    // StockX 下架
    UPLOAD_DELIST_EXCEL = '/api/task/stockx/uploadDelistExcel',
    DELIST_EXCEL_DATA = '/api/task/stockx/delistExcelData',
    START_DELIST = '/api/task/stockx/startDelist',
    START_EXCEL_DELIST = '/api/task/stockx/startExcelDelist',
    // StockX 获取订单（待处理/已完成/已取消/待付款）
    START_FETCH_ORDERS = '/api/task/stockx/startFetchOrders',
    START_FETCH_SHIPMENTS = '/api/task/stockx/startFetchShipments',
    START_UPDATE_CUSTODIAL_PRICES = '/api/task/stockx/startUpdateCustodialPrices',
    // StockX 购买（出价/进行中订单/历史记录）
    START_PURCHASE = '/api/task/stockx/startPurchase',
    // StockX 创建出价（Excel：货号/尺码/价格）
    START_CREATE_BIDS = '/api/task/stockx/startCreateBids',
    // StockX 修改出价（Excel：出价ID/价格）
    START_UPDATE_BIDS = '/api/task/stockx/startUpdateBids',
    // StockX 按指定货号撤销出价（Excel：货号）
    START_DELETE_BIDS = '/api/task/stockx/startDeleteBids',
    START_PURCHASE_GUIDANCE = '/api/task/stockx/startPurchaseGuidance',
    START_KEYWORD_PURCHASE_GUIDANCE = '/api/task/stockx/startKeywordPurchaseGuidance',
    // StockX 订单延期（手动触发，定时任务复用同一类型）
    START_SHIPPING_EXTENSION = '/api/task/stockx/startShippingExtension',
    // StockX 补单（按售出时间范围）
    START_REPLENISHMENT = '/api/task/stockx/startReplenishment',
    // eBay Excel 批量上架
    EBAY_START_BULK_LISTING = '/api/task/ebay/startBulkListing',
    EBAY_BULK_LISTING_TEMPLATE = '/api/task/ebay/bulkListingTemplate',
    // eBay 得物价上架（Excel 只填货号；上架价 = 得物价×1.25÷6.6+50）
    EBAY_START_POISON_LISTING = '/api/task/ebay/startPoisonListing',
    EBAY_POISON_LISTING_TEMPLATE = '/api/task/ebay/poisonListingTemplate',
    EBAY_START_PRICE_SYNC = '/api/task/ebay/startPriceSync',
    // eBay 下架（结束在架listing，保留offer与库存以便重新上架）
    EBAY_START_DELIST = '/api/task/ebay/startDelist',
    EBAY_START_ZERO_STOCK = '/api/task/ebay/startZeroStock',
    EBAY_CANCEL_DELIST = '/api/task/ebay/cancelDelist',
    // eBay 获取订单（导出格式与卖家中心下载报告一致）
    EBAY_START_FETCH_ORDERS = '/api/task/ebay/startFetchOrders',
    // eBay 添加追踪号码（上传 订单编号+追踪号码 Excel）
    EBAY_START_ADD_TRACKING = '/api/task/ebay/startAddTracking',
    EBAY_TRACKING_TEMPLATE = '/api/task/ebay/trackingTemplate',
    // eBay 盈利改价（含广告费；默认目标盈利 + 可选按货号目标盈利 Excel）
    EBAY_START_PROFIT_PRICE = '/api/task/ebay/startProfitPrice',
    EBAY_PROFIT_TARGET_TEMPLATE = '/api/task/ebay/profitTargetTemplate',
    EBAY_PROFIT_RULE_TEMPLATE = '/api/task/ebay/profitRuleTemplate',
    // eBay 特殊运费（盈利改价每轮读取；填AG运费，非AG ×1.2）
    EBAY_SPECIAL_FREIGHT_LIST = '/api/task/ebay/specialFreight/list',
    EBAY_SPECIAL_FREIGHT_SAVE = '/api/task/ebay/specialFreight/save',
    EBAY_SPECIAL_FREIGHT_DELETE = '/api/task/ebay/specialFreight/delete',
    EBAY_SPECIAL_FREIGHT_IMPORT = '/api/task/ebay/specialFreight/import',
    EBAY_SPECIAL_FREIGHT_TEMPLATE = '/api/task/ebay/specialFreight/template',
    // eBay 活动改价：盈利改价基础上，到手再扣卖家承担的折扣补贴（标价 × 折扣% × 卖家承担%）
    // eBay 刊登管理：获取刊登 / 按编号下架 / 按编号重新上架 / 指定尺码改价
    EBAY_START_FETCH_LISTINGS = '/api/task/ebay/startFetchListings',
    EBAY_START_END_LISTINGS = '/api/task/ebay/startEndListings',
    EBAY_END_LISTINGS_TEMPLATE = '/api/task/ebay/endListingsTemplate',
    EBAY_START_RELIST_LISTINGS = '/api/task/ebay/startRelistListings',
    EBAY_RELIST_LISTINGS_TEMPLATE = '/api/task/ebay/relistListingsTemplate',
    EBAY_START_SET_PRICE = '/api/task/ebay/startSetPrice',
    EBAY_SET_PRICE_TEMPLATE = '/api/task/ebay/setPriceTemplate',
    EBAY_START_SET_QUANTITY = '/api/task/ebay/startSetQuantity',
    EBAY_SET_QUANTITY_TEMPLATE = '/api/task/ebay/setQuantityTemplate',
    EBAY_START_REBIND_DECOUPLED = '/api/task/ebay/startRebindDecoupled',
}

export {TASK_API, TASK_TYPE}
