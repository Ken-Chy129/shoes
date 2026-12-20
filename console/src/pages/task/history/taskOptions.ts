export const TASK_TYPE_LABELS: Record<string, string> = {
  price_down: '压价',
  lightning_price_down: '闪电压价',
  listing: '搜索上架',
  model_search: '货号搜索上架',
  excel_delist: '下架',
  fetch_listings: '获取上架商品',
  update_custodial_prices: '修改寄存商品价格',
  fetch_orders: '获取订单',
  fetch_shipments: '获取货运信息',
  purchase: '购买',
  purchase_guidance: '购买价格参考',
  extend_shipping: '订单延期',
  replenishment: '补单',
  ebay_bulk_listing: '批量上架',
  ebay_poison_listing: '得物价上架',
  ebay_price_sync: '定时改价',
  ebay_delist: 'eBay下架',
  ebay_zero_stock: 'eBay库存清零',
  ebay_fetch_orders: 'eBay获取订单',
  ebay_add_tracking: 'eBay添加追踪号码',
  ebay_profit_price: 'eBay盈利改价',
  ebay_promo_profit_price: 'eBay活动改价',
  ebay_fetch_listings: '获取刊登',
  ebay_end_listings: '按编号下架',
  ebay_relist_listings: '按编号重新上架',
  ebay_set_price: '指定尺码改价',
  ebay_set_quantity: '指定尺码改库存',
  ebay_rebind_decoupled: '修复脱钩刊登',
};

export const EBAY_TASK_OPTIONS = [
  {label: TASK_TYPE_LABELS.ebay_bulk_listing, value: 'ebay_bulk_listing'},
  {label: TASK_TYPE_LABELS.ebay_poison_listing, value: 'ebay_poison_listing'},
  {label: TASK_TYPE_LABELS.ebay_price_sync, value: 'ebay_price_sync'},
  {label: TASK_TYPE_LABELS.ebay_profit_price, value: 'ebay_profit_price'},
  {label: TASK_TYPE_LABELS.ebay_delist, value: 'ebay_delist'},
  {label: TASK_TYPE_LABELS.ebay_zero_stock, value: 'ebay_zero_stock'},
  {label: TASK_TYPE_LABELS.ebay_fetch_orders, value: 'ebay_fetch_orders'},
  {label: TASK_TYPE_LABELS.ebay_add_tracking, value: 'ebay_add_tracking'},
  {label: TASK_TYPE_LABELS.ebay_fetch_listings, value: 'ebay_fetch_listings'},
  {label: TASK_TYPE_LABELS.ebay_end_listings, value: 'ebay_end_listings'},
  {label: TASK_TYPE_LABELS.ebay_relist_listings, value: 'ebay_relist_listings'},
  {label: TASK_TYPE_LABELS.ebay_set_price, value: 'ebay_set_price'},
  {label: TASK_TYPE_LABELS.ebay_set_quantity, value: 'ebay_set_quantity'},
  {label: TASK_TYPE_LABELS.ebay_rebind_decoupled, value: 'ebay_rebind_decoupled'},
];

export const STOCKX_TASK_OPTIONS = [
  {label: TASK_TYPE_LABELS.price_down, value: 'price_down'},
  {label: TASK_TYPE_LABELS.lightning_price_down, value: 'lightning_price_down'},
  {label: TASK_TYPE_LABELS.listing, value: 'listing'},
  {label: TASK_TYPE_LABELS.model_search, value: 'model_search'},
  {label: TASK_TYPE_LABELS.excel_delist, value: 'excel_delist'},
  {label: TASK_TYPE_LABELS.fetch_listings, value: 'fetch_listings'},
  {label: TASK_TYPE_LABELS.update_custodial_prices, value: 'update_custodial_prices'},
  {label: TASK_TYPE_LABELS.fetch_orders, value: 'fetch_orders'},
  {label: TASK_TYPE_LABELS.fetch_shipments, value: 'fetch_shipments'},
  {label: TASK_TYPE_LABELS.purchase, value: 'purchase'},
  {label: TASK_TYPE_LABELS.purchase_guidance, value: 'purchase_guidance'},
  {label: TASK_TYPE_LABELS.extend_shipping, value: 'extend_shipping'},
  {label: TASK_TYPE_LABELS.replenishment, value: 'replenishment'},
];

export const ALL_TASK_OPTIONS = [
  ...STOCKX_TASK_OPTIONS,
  ...EBAY_TASK_OPTIONS,
];

export const STOCKX_ORDER_TYPE_OPTIONS = [
  {label: '待处理', value: 'pending'},
  {label: '已完成', value: 'completed'},
  {label: '已取消', value: 'cancelled'},
  {label: '待付款', value: 'pending_payout'},
];

export const STOCKX_SHIPMENT_TYPE_OPTIONS = [
  {label: '已打包', value: 'packed'},
  {label: '已发货', value: 'shipped'},
  {label: '已收到', value: 'received'},
];

export const STOCKX_PURCHASE_OPERATION_OPTIONS = [
  {label: '获取出价', value: 'bids'},
  {label: '获取订单', value: 'orders'},
  {label: '获取历史记录', value: 'history'},
  {label: '创建出价', value: 'create_bids'},
  {label: '修改出价', value: 'update_bids'},
  {label: '撤销出价', value: 'delete_bids'},
];
