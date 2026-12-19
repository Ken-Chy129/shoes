-- ========================================
-- Shoes Price Tracking System Database Schema
-- 球鞋价格追踪系统数据库表结构
-- ========================================

-- -------------------------------------------
-- 品牌表：存储各平台的品牌信息
-- -------------------------------------------
CREATE TABLE brand
(
    name       VARCHAR(64)          NOT NULL COMMENT '品牌名称',
    total      INT                  NOT NULL COMMENT '该品牌商品总数',
    crawl_cnt  INT                  NULL     COMMENT '已爬取数量',
    need_crawl TINYINT(1) DEFAULT 1 NOT NULL COMMENT '是否需要爬取：1-是，0-否',
    platform   VARCHAR(16)          NULL     COMMENT '平台标识：kickscrew/stockx/poison',
    CONSTRAINT brand_pk UNIQUE (name, platform)
) COMMENT '品牌信息表';

-- -------------------------------------------
-- 自定义商品表：用户自定义的货号和尺码配置
-- -------------------------------------------
CREATE TABLE custom_model
(
    model_no VARCHAR(64) NOT NULL COMMENT '商品货号',
    eu_size  VARCHAR(16) NOT NULL COMMENT '欧码尺码',
    type     INT         NOT NULL COMMENT '类型：1-黑名单，2-白名单，3-特殊定价',
    CONSTRAINT custom_model_pk UNIQUE (model_no, eu_size, type)
) COMMENT '自定义商品配置表';

-- -------------------------------------------
-- KickScrew商品表：存储KickScrew平台的商品基础信息
-- -------------------------------------------
CREATE TABLE kick_screw_item
(
    model_no     VARCHAR(32)  NOT NULL PRIMARY KEY COMMENT '商品货号（主键）',
    title        VARCHAR(128) NULL     COMMENT '商品标题',
    brand        VARCHAR(32)  NULL     COMMENT '品牌名称',
    product_type VARCHAR(32)  NULL     COMMENT '商品类型：shoes/apparel等',
    gender       VARCHAR(16)  NULL     COMMENT '性别：men/women/unisex/kids',
    release_year INT          NULL     COMMENT '发售年份',
    image        TEXT         NULL     COMMENT '商品图片URL',
    handle       VARCHAR(256) NULL     COMMENT 'URL路径标识'
) COMMENT 'KickScrew商品信息表';

CREATE INDEX kick_screw_item_brand_index ON kick_screw_item (brand);

-- -------------------------------------------
-- 跨平台商品资料库：外部资料按货号复用，人工修改不被后续补全覆盖
-- -------------------------------------------
CREATE TABLE product_catalog
(
    model_no          VARCHAR(255) NOT NULL PRIMARY KEY COMMENT '商品货号',
    title             VARCHAR(255) NOT NULL COMMENT '商品标题',
    brand             VARCHAR(65)  NULL COMMENT '品牌',
    description       TEXT         NULL COMMENT '商品描述',
    product_type      VARCHAR(64)  NULL COMMENT '商品类型',
    model_name        VARCHAR(128) NULL COMMENT 'eBay型号/Model',
    product_line      VARCHAR(128) NULL COMMENT 'eBay产品线/Product Line',
    country_of_origin VARCHAR(64)  NULL COMMENT '商品原产国，不根据仓库推断',
    gender            VARCHAR(32)  NULL COMMENT '性别',
    color             VARCHAR(128) NULL COMMENT '颜色',
    colorway          VARCHAR(255) NULL COMMENT '配色',
    upper_material    VARCHAR(128) NULL COMMENT '鞋面材质',
    image_urls        TEXT         NOT NULL COMMENT '图片URL JSON数组',
    source            VARCHAR(32)  NOT NULL COMMENT '资料来源',
    source_updated_at DATETIME     NOT NULL COMMENT '来源更新时间',
    manual_override   TINYINT(1) DEFAULT 0 NOT NULL COMMENT '人工资料保护标记',
    gmt_create        DATETIME DEFAULT CURRENT_TIMESTAMP NOT NULL,
    gmt_modified      DATETIME DEFAULT CURRENT_TIMESTAMP NOT NULL ON UPDATE CURRENT_TIMESTAMP,
    INDEX idx_product_catalog_brand (brand),
    INDEX idx_product_catalog_source (source),
    INDEX idx_product_catalog_modified (gmt_modified)
) COMMENT '跨平台商品资料库';

-- -------------------------------------------
-- KickScrew价格表：存储KickScrew平台的商品价格
-- -------------------------------------------
CREATE TABLE kick_screw_price
(
    id       BIGINT AUTO_INCREMENT PRIMARY KEY COMMENT '主键ID',
    model_no VARCHAR(128) NULL COMMENT '商品货号',
    eu_size  VARCHAR(16)  NULL COMMENT '欧码尺码',
    price    INT          NULL COMMENT '价格（单位：分/cents）',
    CONSTRAINT model_no_size_ukey UNIQUE (model_no, eu_size)
) COMMENT 'KickScrew价格表';

-- -------------------------------------------
-- 必须爬取表：存储需要强制爬取的商品
-- -------------------------------------------
CREATE TABLE must_crawl
(
    platform VARCHAR(32) NOT NULL COMMENT '平台标识',
    model_no VARCHAR(64) NOT NULL COMMENT '商品货号'
) COMMENT '强制爬取商品表';

-- -------------------------------------------
-- 得物商品表：存储得物平台的商品基础信息
-- -------------------------------------------
CREATE TABLE poison_item
(
    id             BIGINT AUTO_INCREMENT PRIMARY KEY COMMENT '主键ID',
    article_number VARCHAR(64)  NOT NULL COMMENT '商品货号',
    brand_name     VARCHAR(32)  NULL     COMMENT '品牌名称',
    category_name  VARCHAR(32)  NULL     COMMENT '分类名称',
    spu_id         INT          NOT NULL COMMENT '得物SPU ID',
    spu_logo       TEXT         NULL     COMMENT '商品图片URL',
    title          VARCHAR(256) NOT NULL COMMENT '商品标题',
    release_year   INT          NULL     COMMENT '发售年份',
    CONSTRAINT poison_item_pk_2 UNIQUE (article_number)
) COMMENT '得物商品信息表';

-- -------------------------------------------
-- 得物价格表：存储得物平台的商品价格
-- -------------------------------------------
CREATE TABLE poison_price
(
    id              BIGINT AUTO_INCREMENT PRIMARY KEY COMMENT '主键ID',
    model_no        VARCHAR(128) NULL COMMENT '商品货号',
    eu_size         VARCHAR(16)  NULL COMMENT '欧码尺码',
    price           INT          NULL COMMENT '普通发货与闪电直发最低价（单位：元）',
    normal_price    INT          NULL COMMENT '普通发货最低价（单位：元）',
    lightning_price INT          NULL COMMENT '闪电直发最低价（单位：元）',
    update_time     DATE         NULL COMMENT '价格更新时间',
    CONSTRAINT poison_price_pk UNIQUE (model_no, eu_size)
) COMMENT '得物价格表';

-- -------------------------------------------
-- StockX搜索任务表：存储StockX平台的搜索任务
-- -------------------------------------------
CREATE TABLE search_task
(
    id           BIGINT AUTO_INCREMENT PRIMARY KEY    COMMENT '主键ID',
    platform     VARCHAR(255)                         NOT NULL COMMENT '平台标识',
    type         VARCHAR(32)                          NULL     COMMENT '任务类型：keyword-关键词搜索，model-货号搜索',
    query        MEDIUMTEXT                           NOT NULL COMMENT '搜索关键词或货号',
    sorts        VARCHAR(500)                         NOT NULL COMMENT '排序规则，逗号分隔',
    page_count   INT                                  NOT NULL COMMENT '每个排序规则查询的页数',
    search_type  VARCHAR(20)                          NULL     COMMENT '搜索类型：shoes-鞋类，clothes-服饰',
    progress     INT      DEFAULT 0                   NOT NULL COMMENT '进度百分比(0-100)',
    status       VARCHAR(20)                          NOT NULL COMMENT '任务状态：pending-待执行，running-执行中，success-成功，failed-失败',
    file_path    VARCHAR(500)                         NULL     COMMENT '生成的文件路径',
    start_time   DATETIME                             NULL     COMMENT '任务开始时间',
    end_time     DATETIME                             NULL     COMMENT '任务结束时间',
    gmt_create   DATETIME DEFAULT CURRENT_TIMESTAMP   NOT NULL COMMENT '创建时间',
    gmt_modified DATETIME DEFAULT CURRENT_TIMESTAMP   NOT NULL ON UPDATE CURRENT_TIMESTAMP COMMENT '修改时间',
    version      INT      DEFAULT 0                   NULL     COMMENT '乐观锁版本号'
) COMMENT 'StockX搜索任务表';

CREATE INDEX idx_gmt_create   ON search_task (gmt_create);
CREATE INDEX idx_search_type  ON search_task (search_type);
CREATE INDEX idx_status       ON search_task (status);

-- -------------------------------------------
-- 尺码对照表：存储不同品牌的尺码转换关系
-- -------------------------------------------
CREATE TABLE size_chart
(
    brand         VARCHAR(64) NOT NULL COMMENT '品牌名称',
    gender        VARCHAR(16) NOT NULL COMMENT '性别：men/women/kids',
    eu_size       VARCHAR(16) NOT NULL COMMENT '欧码尺码',
    us_size       VARCHAR(16) NOT NULL COMMENT '美码尺码（通用）',
    men_us_size   VARCHAR(16) NULL COMMENT '男款美码尺码',
    women_us_size VARCHAR(16) NULL COMMENT '女款美码尺码',
    uk_size       VARCHAR(16) NULL COMMENT '英码尺码',
    cm_size       VARCHAR(16) NULL COMMENT '厘米尺码',
    dunk_brand    VARCHAR(64) NULL COMMENT 'Dunk品牌特殊标识',
    stockx_brand  VARCHAR(64) NULL COMMENT 'StockX品牌标识',
    UNIQUE KEY uk_brand_gender_size (brand, gender, eu_size, us_size)
) COMMENT '尺码对照表';

-- -------------------------------------------
-- 特殊定价表：存储需要特殊处理的商品价格
-- -------------------------------------------
CREATE TABLE special_price
(
    model_no VARCHAR(128) NOT NULL COMMENT '商品货号',
    eu_size  VARCHAR(16)  NOT NULL COMMENT '欧码尺码',
    price    INT          NOT NULL COMMENT '特殊价格（单位：分）'
) COMMENT '特殊定价表';

-- -------------------------------------------
-- StockX商品表：存储StockX平台的商品基础信息
-- -------------------------------------------
CREATE TABLE stockx_item
(
    product_id   VARCHAR(64)  NOT NULL PRIMARY KEY COMMENT 'StockX商品ID（主键）',
    brand        VARCHAR(32)  NULL     COMMENT '品牌名称',
    product_type VARCHAR(32)  NULL     COMMENT '商品类型：sneakers/apparel等',
    model_no     VARCHAR(64)  NULL     COMMENT '商品货号',
    url_key      VARCHAR(128) NULL     COMMENT 'URL路径标识',
    title        VARCHAR(128) NULL     COMMENT '商品标题'
) COMMENT 'StockX商品信息表';

-- -------------------------------------------
-- StockX价格表：存储StockX平台的商品价格
-- -------------------------------------------
CREATE TABLE stockx_price
(
    variant_id         VARCHAR(128) NOT NULL PRIMARY KEY COMMENT 'StockX变体ID（主键）',
    model_no           VARCHAR(64)  NOT NULL COMMENT '商品货号',
    product_id         VARCHAR(128) NULL     COMMENT 'StockX商品ID',
    eu_size            VARCHAR(16)  NULL     COMMENT '欧码尺码',
    sell_faster_amount INT          NULL     COMMENT '快速出售价格（单位：美分）',
    earn_more_amount   INT          NULL     COMMENT '赚更多价格（单位：美分）',
    sell_now_amount    INT          NULL     COMMENT '立即出售价格（单位：美分）'
) COMMENT 'StockX价格表';

-- -------------------------------------------
-- 任务表：存储系统任务执行记录
-- -------------------------------------------
CREATE TABLE task
(
    id           BIGINT AUTO_INCREMENT PRIMARY KEY COMMENT '主键ID',
    platform     VARCHAR(16) NOT NULL COMMENT '平台标识：kickscrew/stockx/poison',
    task_type    VARCHAR(32) NOT NULL COMMENT '任务类型：price_sync/item_crawl等',
    start_time   DATETIME    NULL     COMMENT '任务开始时间',
    end_time     DATETIME    NULL     COMMENT '任务结束时间',
    cost         VARCHAR(32) NULL     COMMENT '任务耗时',
    status       VARCHAR(16) NOT NULL COMMENT '任务状态：running/success/failed/stop/cancel',
    round        INT         DEFAULT 0 COMMENT '执行轮次',
    account_name VARCHAR(64) NULL     COMMENT '账号名称',
    fail_reason  VARCHAR(500) NULL    COMMENT '失败原因',
    params       TEXT        NULL     COMMENT '任务输入参数(JSON)',
    attributes   TEXT        NULL     COMMENT '任务运行态属性(JSON)'
) COMMENT '任务执行记录表';

-- -------------------------------------------
-- 任务明细表：存储任务操作的商品详情
-- -------------------------------------------
CREATE TABLE task_item
(
    id             BIGINT AUTO_INCREMENT PRIMARY KEY COMMENT '主键ID',
    task_id        BIGINT       NOT NULL COMMENT '关联任务ID',
    round          INT          DEFAULT 0 COMMENT '执行轮次',
    title          VARCHAR(255) NULL     COMMENT '标题',
    listing_id     VARCHAR(64)  NULL     COMMENT '上架ID',
    sku            VARCHAR(50)  NULL     COMMENT 'eBay卖家SKU',
    offer_id       VARCHAR(64)  NULL     COMMENT 'eBay Offer ID',
    product_id     VARCHAR(64)  NULL     COMMENT '商品ID',
    style_id       VARCHAR(64)  NULL     COMMENT '货号',
    size           VARCHAR(16)  NULL     COMMENT '尺码',
    eu_size        VARCHAR(16)  NULL     COMMENT 'EU码',
    order_number   VARCHAR(64)  NULL     COMMENT 'StockX订单号',
    tracking_number VARCHAR(64) NULL     COMMENT '物流追踪号码',
    shipment_id VARCHAR(64) NULL         COMMENT 'StockX展示货运号',
    shipping_carrier VARCHAR(64) NULL    COMMENT '物流公司',
    order_status   VARCHAR(32)  NULL     COMMENT 'StockX订单状态',
    replenishment_order TINYINT(1) NULL COMMENT '待处理订单补单判定：1补单，0正常单，NULL未判定或不适用',
    currency_code  VARCHAR(8)   NULL     COMMENT '订单币种',
    sale_price     DECIMAL(12,2) NULL    COMMENT '出售价格',
    payout_amount  DECIMAL(12,2) NULL    COMMENT '预计或实际货款',
    purchase_order_number VARCHAR(64) NULL COMMENT 'StockX原购买订单号',
    purchase_price DECIMAL(12,2) NULL COMMENT 'StockX原购买成交价（非含税费总成本）',
    purchase_currency_code VARCHAR(10) NULL COMMENT 'StockX原购买币种',
    sold_on        DATETIME     NULL     COMMENT '出售日期',
    current_price  DECIMAL(10,2) NULL    COMMENT '当前售价',
    target_price   DECIMAL(10,2) NULL    COMMENT '压价目标价(本轮提交的新报价，用于校验/对账比对amount)',
    lowest_price   DECIMAL(10,2) NULL    COMMENT '最低价',
    flex_lowest_price DECIMAL(10,2) NULL COMMENT 'Flex/寄存市场最低价',
    highest_bid_price DECIMAL(10,2) NULL COMMENT 'StockX市场最高求购价',
    highest_bid_count INT NULL COMMENT 'StockX市场最高求购价数量',
    second_highest_bid_price DECIMAL(10,2) NULL COMMENT 'StockX市场第二档求购价',
    second_highest_bid_count INT NULL COMMENT 'StockX市场第二档求购数量',
    average_sale_price_7d DECIMAL(10,2) NULL COMMENT 'StockX最近7天平均成交价',
    median_sale_price_7d DECIMAL(10,2) NULL COMMENT 'StockX最近7天成交中位价',
    sales_count_7d INT NULL COMMENT 'StockX最近7天成交量',
    average_sale_price_30d DECIMAL(10,2) NULL COMMENT 'StockX最近30天平均成交价',
    median_sale_price_30d DECIMAL(10,2) NULL COMMENT 'StockX最近30天成交中位价',
    sales_count_30d INT NULL COMMENT 'StockX最近30天成交量',
    average_sale_price_90d DECIMAL(10,2) NULL COMMENT 'StockX最近90天平均成交价',
    median_sale_price_90d DECIMAL(10,2) NULL COMMENT 'StockX最近90天成交中位价',
    sales_count_90d INT NULL COMMENT 'StockX最近90天成交量',
    recommended_bid DECIMAL(10,2) NULL COMMENT 'StockX建议出价',
    reference_sale_price DECIMAL(10,2) NULL COMMENT '建议所用成交参考价',
    reference_price_label VARCHAR(32) NULL COMMENT '成交参考价说明',
    sales_activity VARCHAR(16) NULL COMMENT '成交活跃度',
    sales_trend VARCHAR(16) NULL COMMENT '近期走势',
    listing_quantity INT NULL COMMENT '本次请求的上架数量',
    poison_price   DECIMAL(10,2) NULL    COMMENT '毒价格',
    poison_35_price DECIMAL(10,2) NULL   COMMENT '毒3.5价格',
    profit_35      DECIMAL(10,2) NULL    COMMENT '3.5利润',
    profit_rate_35 DECIMAL(10,4) NULL    COMMENT '3.5利润率',
    operate_result VARCHAR(255) NULL     COMMENT '操作结果',
    operate_time   DATETIME     NULL     COMMENT '操作时间',
    INDEX idx_task_id (task_id),
    INDEX idx_task_operate_time (task_id, operate_time),
    INDEX idx_result_operate_time (operate_result, operate_time),
    INDEX idx_task_result (task_id, operate_result)
) COMMENT '任务明细表';

CREATE TABLE IF NOT EXISTS ebay_listing_image_state
(
    style_id     VARCHAR(255) NOT NULL PRIMARY KEY COMMENT '货号',
    image_source VARCHAR(32)  NOT NULL COMMENT '已上架商品组当前图片来源(kickscrew/stockx)',
    gmt_create   DATETIME DEFAULT CURRENT_TIMESTAMP NOT NULL,
    gmt_modified DATETIME DEFAULT CURRENT_TIMESTAMP NOT NULL ON UPDATE CURRENT_TIMESTAMP
) COMMENT 'eBay已上架商品图片来源，供图片替换补数据使用';
