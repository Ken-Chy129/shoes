package cn.ken.shoes.client;

import cn.hutool.core.lang.Pair;
import cn.hutool.core.util.StrUtil;
import cn.hutool.core.util.URLUtil;
import cn.ken.shoes.common.SearchTypeEnum;
import cn.ken.shoes.common.StockXOrderCategory;
import cn.ken.shoes.common.StockXPurchaseOperation;
import cn.ken.shoes.config.StockXConfig;
import cn.ken.shoes.exception.StockXNoResponseException;
import cn.ken.shoes.exception.StockXRateLimitException;
import cn.ken.shoes.exception.StockXRateLimitType;
import cn.ken.shoes.manager.StockXReadAccountPool;
import cn.ken.shoes.model.stockx.StockXAccount;
import cn.ken.shoes.model.entity.BrandDO;
import cn.ken.shoes.model.entity.StockXItemDO;
import cn.ken.shoes.model.entity.StockXPriceDO;
import cn.ken.shoes.model.excel.StockXOrderExcel;
import cn.ken.shoes.model.excel.StockXPriceExcel;
import cn.ken.shoes.model.ebay.EbayProductMetadata;
import cn.ken.shoes.model.stockx.StockXListingCreateItem;
import cn.ken.shoes.model.stockx.StockXBidCreateItem;
import cn.ken.shoes.model.stockx.StockXBidUpdateItem;
import cn.ken.shoes.model.stockx.StockXBidBatch;
import cn.ken.shoes.model.stockx.StockXBidDeleteItem;
import cn.ken.shoes.model.stockx.StockXBidDeleteResult;
import cn.ken.shoes.model.stockx.StockXSale;
import cn.ken.shoes.util.BrandUtil;
import cn.ken.shoes.util.HttpUtil;
import cn.ken.shoes.util.LimiterHelper;
import cn.ken.shoes.util.ShoesUtil;
import cn.ken.shoes.util.StockXRateLimitGuard;
import cn.ken.shoes.util.SizeConvertUtil;
import cn.ken.shoes.util.TimeUtil;
import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import okhttp3.Headers;
import okhttp3.HttpUrl;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.util.CollectionUtils;

import java.nio.charset.Charset;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import java.util.*;
import java.util.stream.Collectors;

import static java.lang.StringTemplate.STR;

@Slf4j
@Component
public class StockXClient {

    private static final int MAX_METADATA_IMAGES = 8;
    private static final List<String> REPRESENTATIVE_ROTATION_FRAMES =
            List.of("01", "07", "13", "19", "25", "31");
    private final StockXReadAccountPool readAccountPool = new StockXReadAccountPool();

    @Value("${stockx.clientId}")
    private String clientId;

    @Value("${stockx.redirectUri}")
    private String redirectUri;

    @Value("${stockx.state}")
    private String state;

    @Value("${stockx.clientSecret}")
    private String clientSecret;

    @Value("${stockx.apiKey}")
    private String apiKey;

    @Value("${stockx.authorization}")
    private String authorization;

    private final String expireTime = "2027-01-06T23:22:45+0800";

    private static final String UPDATE_SELLER_CLIENT_VERSION = "2026.07.16.00";

    public JSONObject queryOrders(String after) {
        JSONObject jsonObject = queryPro(buildOrder(after));
        if (jsonObject == null) {
            return null;
        }
        JSONObject result = new JSONObject(true);
        List<StockXOrderExcel> orders = new ArrayList<>();
        JSONObject ask = jsonObject.getJSONObject("data").getJSONObject("viewer").getJSONObject("asks");
        JSONObject pageInfo = ask.getJSONObject("pageInfo");
        result.put("hasMore", pageInfo.getBoolean("hasNextPage"));
        result.put("endCursor", pageInfo.getString("endCursor"));
        result.put("orders", orders);
        for (JSONObject edge : ask.getJSONArray("edges").toJavaList(JSONObject.class)) {
            StockXOrderExcel stockXOrderExcel = new StockXOrderExcel();
            JSONObject node = edge.getJSONObject("node");
            stockXOrderExcel.setOrderNumber(node.getString("orderNumber"));
            stockXOrderExcel.setUsd(node.getInteger("amount"));
            stockXOrderExcel.setSoldOn(TimeUtil.formatISO(node.getString("soldOn"), TimeUtil.MM_DD_YYYY));
            JSONObject productVariant = node.getJSONObject("productVariant");
            JSONObject product = productVariant.getJSONObject("product");
            stockXOrderExcel.setTitle(product.getString("title"));
            stockXOrderExcel.setName(product.getString("name"));
            stockXOrderExcel.setStyleId(product.getString("styleId"));
            List<JSONObject> sizeList = productVariant.getJSONObject("sizeChart").getJSONArray("displayOptions").toJavaList(JSONObject.class);
            for (JSONObject sizeObject : sizeList) {
                String size = sizeObject.getString("size");
                if (size.contains("US")) {
                    stockXOrderExcel.setUsSize(ShoesUtil.getShoesSizeFrom(size));
                } else if (size.contains("EU")) {
                    stockXOrderExcel.setEuSize(ShoesUtil.getShoesSizeFrom(size));
                }
            }
            orders.add(stockXOrderExcel);
        }
        return result;
    }

    /**
     * 查询 StockX Pro 历史记录列表。请求结构来自 pro.stockx.com/history/* 的 SellerListings persisted query。
     */
    public JSONObject queryOrderListings(StockXOrderCategory category, int pageNumber, StockXAccount account) {
        String country = StrUtil.isNotBlank(account.getCountry()) ? account.getCountry() : "US";
        JSONObject response = queryPro(
                buildOrderListingsRequest(category, pageNumber, country).toJSONString(),
                buildViperHeaders(account),
                account.getName());
        if (response == null) {
            return null;
        }
        if ("Unauthorized".equals(response.getString("message"))) {
            JSONObject unauthorized = new JSONObject();
            unauthorized.put("_unauthorized", true);
            return unauthorized;
        }
        JSONObject data = response.getJSONObject("data");
        JSONObject viewer = data != null ? data.getJSONObject("viewer") : null;
        JSONObject sellerListings = viewer != null ? viewer.getJSONObject("sellerListings") : null;
        if (category.isShipment() && response.getJSONArray("errors") != null
                && !response.getJSONArray("errors").isEmpty()) {
            throw new IllegalStateException("StockX货运查询返回错误，请稍后重试");
        }
        if (sellerListings == null) {
            log.error("queryOrderListings[{}] 响应无sellerListings, category:{}, page:{}, response:{}",
                    account.getName(), category, pageNumber,
                    response.toJSONString().substring(0, Math.min(300, response.toJSONString().length())));
        }
        return sellerListings;
    }

    /**
     * 查询已完成订单的最终货款。StockX 详情接口按 listingId 返回扣除费用后的 payoutPricing.total。
     */
    public BigDecimal queryOrderPayout(String listingId, StockXAccount account) {
        JSONObject response = queryPro(
                buildOrderPayoutRequest(listingId).toJSONString(),
                buildViperHeaders(account),
                account.getName());
        if (response == null || "Unauthorized".equals(response.getString("message"))) {
            return null;
        }
        JSONObject data = response.getJSONObject("data");
        JSONObject viewer = data != null ? data.getJSONObject("viewer") : null;
        JSONObject sellerListing = viewer != null ? viewer.getJSONObject("sellerListing") : null;
        JSONObject associatedOrders = sellerListing != null ? sellerListing.getJSONObject("associatedOrders") : null;
        JSONObject order = associatedOrders != null ? associatedOrders.getJSONObject("standardizedSellOrder") : null;
        JSONObject payoutPricing = order != null ? order.getJSONObject("payoutPricing") : null;
        return payoutPricing != null ? payoutPricing.getBigDecimal("total") : null;
    }

    static JSONObject buildOrderListingsRequest(StockXOrderCategory category, int pageNumber, String country) {
        JSONObject request = new JSONObject(true);
        request.put("operationName", "SellerListings");

        JSONObject variables = new JSONObject(true);
        variables.put("skipGuidance", true);
        variables.put("skipFlexEligible", true);
        variables.put("pageSize", 50);
        variables.put("sort", "MATCHED_AT");
        variables.put("order", "DESC");
        variables.put("country", country);
        variables.put("market", country);
        variables.put("pageNumber", pageNumber);
        variables.put("currencyCode", "USD");

        JSONObject filters = new JSONObject(true);
        filters.put("listingStatus", Map.of("in", category.getListingStatuses()));
        if (!category.getOrderStatuses().isEmpty()) {
            filters.put("orderStatus", Map.of("in", category.getOrderStatuses()));
        }
        filters.put("spreadCurrency", "USD");
        if (category.isShipment()) {
            filters.put("inventoryType", Map.of("in", List.of("STANDARD")));
            filters.put("optionalVerification", Map.of("is", true));
        }
        variables.put("filters", filters);
        request.put("variables", variables);
        if (category.isShipment()) {
            // 货运明细显式选择所需字段，不依赖历史订单 persisted query 的字段集合。
            request.put("query", """
                    query SellerListings($filters: SellerListingFilters, $pageSize: Int, $pageNumber: Int,
                        $sort: SellerListingSortField, $order: AscDescOrderInput) {
                      viewer {
                        sellerListings(filters: $filters, pageSize: $pageSize, pageNumber: $pageNumber,
                            sort: $sort, order: $order) {
                          pageInfo { hasNextPage endCursor totalCount }
                          edges { node {
                            id amount currency soldOn
                            associatedOrders { standardizedSellOrder { orderNumber shipByDate status } }
                            shipment { displayId trackingNumber deleted }
                            productVariant {
                              id traits { size } sizeChart { displayOptions { size } }
                              product { title styleId }
                            }
                          } }
                        }
                      }
                    }
                    """);
        } else {
            request.put("extensions", persistedQuery("0be46d884e6e6945514543ade66ea6f8c7d081bdd799623ac1d7b4e16348b733"));
        }
        return request;
    }

    static JSONObject buildOrderPayoutRequest(String listingId) {
        JSONObject request = new JSONObject(true);
        request.put("operationName", "SellerListingStandardizedSellOrder");
        request.put("variables", new JSONObject().fluentPut("id", listingId));
        request.put("extensions", persistedQuery("f94ee23520a6ce8aa553f97ec790d67a81b6f0ab652a6dd20178ca21c3f4695e"));
        return request;
    }

    /** 查询 StockX Pro 待处理订单，返回 viewer.asks 分页对象。 */
    public JSONObject queryPendingAsks(String after, StockXAccount account) {
        String country = StrUtil.isNotBlank(account.getCountry()) ? account.getCountry() : "US";
        JSONObject response = queryPro(
                buildPendingAsksRequest(after, country).toJSONString(),
                buildViperHeaders(account),
                account.getName());
        if (response == null) {
            return null;
        }
        if ("Unauthorized".equals(response.getString("message"))) {
            return new JSONObject(true).fluentPut("_unauthorized", true);
        }
        JSONObject data = response.getJSONObject("data");
        JSONObject viewer = data != null ? data.getJSONObject("viewer") : null;
        JSONObject asks = viewer != null ? viewer.getJSONObject("asks") : null;
        if (asks == null) {
            log.error("queryPendingAsks[{}] 响应无viewer.asks, reason:{}",
                    account.getName(), extractGraphqlError(response));
        }
        return asks;
    }

    /**
     * 查询 StockX Pro「购买」模块中的出价、进行中订单或历史记录。
     * 返回对应的 viewer.bids / viewer.buying 游标分页对象。
     */
    public JSONObject queryPurchasePage(StockXPurchaseOperation operation, String after,
                                        StockXAccount account) {
        return queryPurchasePage(operation, after, null, account);
    }

    /**
     * 按 StockX Pro 出价页搜索框检索当前有效出价（服务端按货号/名称搜索）。
     * 指定货号撤销用它代替全量分页扫描，调用方仍需按货号精确过滤。
     */
    public JSONObject searchCurrentBidsPage(String query, String after, StockXAccount account) {
        if (StrUtil.isBlank(query)) {
            throw new IllegalArgumentException("搜索关键词不能为空");
        }
        return queryPurchasePage(StockXPurchaseOperation.BIDS, after, query, account);
    }

    private JSONObject queryPurchasePage(StockXPurchaseOperation operation, String after,
                                         String query, StockXAccount account) {
        String country = StrUtil.isNotBlank(account.getCountry()) ? account.getCountry() : "US";
        JSONObject response = queryPro(
                buildPurchaseRequest(operation, after, country, query).toJSONString(),
                buildViperHeaders(account),
                account.getName());
        if (response == null) {
            return null;
        }
        if ("Unauthorized".equals(response.getString("message"))) {
            return new JSONObject(true).fluentPut("_unauthorized", true);
        }
        JSONObject data = response.getJSONObject("data");
        JSONObject viewer = data != null ? data.getJSONObject("viewer") : null;
        JSONObject result = viewer != null
                ? viewer.getJSONObject(operation == StockXPurchaseOperation.BIDS ? "bids" : "buying")
                : null;
        if (result == null) {
            log.error("queryPurchasePage[{}] 响应缺少购买数据, operation:{}, reason:{}",
                    account.getName(), operation.getCode(), extractGraphqlError(response));
        }
        return result;
    }

    /**
     * 批量查询 variant 的卖价与前两档求购盘口。使用 GraphQL alias 将一页出价合并为一次请求。
     * 返回值以 variantId 为 key，value 为对应的 Market 对象。
     */
    public Map<String, JSONObject> queryBidMarketData(List<String> variantIds, StockXAccount account) {
        if (CollectionUtils.isEmpty(variantIds)) {
            return Map.of();
        }
        JSONObject response = queryPro(buildBidMarketDataRequest(variantIds,
                        StrUtil.blankToDefault(account.getCountry(), "US")).toJSONString(),
                buildViperHeaders(account), account.getName());
        if (response == null) {
            return null;
        }
        if ("Unauthorized".equals(response.getString("message"))) {
            throw new IllegalStateException("StockX Token已过期，请更新Token");
        }
        JSONArray errors = response.getJSONArray("errors");
        if (errors != null && !errors.isEmpty()) {
            log.error("queryBidMarketData[{}] 查询失败, reason:{}",
                    account.getName(), extractGraphqlError(response));
            return null;
        }
        JSONObject data = response.getJSONObject("data");
        if (data == null) {
            return null;
        }
        Map<String, JSONObject> result = new LinkedHashMap<>();
        for (int i = 0; i < variantIds.size(); i++) {
            JSONObject variant = data.getJSONObject("v" + i);
            JSONObject market = variant != null ? variant.getJSONObject("market") : null;
            if (market == null) {
                return null;
            }
            result.put(variantIds.get(i), market);
        }
        return result;
    }

    public List<StockXSale> queryVariantSales(String variantId, StockXAccount account) {
        if (StrUtil.isBlank(variantId)) return Collections.emptyList();
        String market = StrUtil.blankToDefault(account != null ? account.getCountry() : null, "US");
        List<StockXSale> sales = new ArrayList<>();
        String after = null;
        Set<String> cursors = new HashSet<>();
        Instant cutoff = Instant.now().minus(90, ChronoUnit.DAYS);
        while (true) {
            String request = buildVariantSalesRequest(variantId, market, after).toJSONString();
            JSONObject response = account != null && StrUtil.isNotBlank(account.getApiKey())
                    ? queryDirectPro(request, market, account)
                    : queryReadPro(request, market, account);
            if (response == null) {
                throw new IllegalStateException("StockX成交记录接口无响应");
            }
            JSONArray errors = response.getJSONArray("errors");
            if (errors != null && !errors.isEmpty()) {
                String message = errors.getJSONObject(0) != null
                        ? errors.getJSONObject(0).getString("message") : null;
                throw new IllegalStateException("StockX成交记录查询失败: "
                        + StrUtil.blankToDefault(message, "未知错误"));
            }
            JSONObject data = response != null ? response.getJSONObject("data") : null;
            JSONObject variant = data != null ? data.getJSONObject("variant") : null;
            JSONObject marketData = variant != null ? variant.getJSONObject("market") : null;
            JSONObject connection = marketData != null ? marketData.getJSONObject("sales") : null;
            JSONArray edges = connection != null ? connection.getJSONArray("edges") : null;
            if (edges == null) {
                throw new IllegalStateException("StockX成交记录响应缺少sales字段");
            }
            boolean reachedCutoff = false;
            for (JSONObject edge : edges.toJavaList(JSONObject.class)) {
                JSONObject node = edge.getJSONObject("node");
                if (node == null || node.getBigDecimal("amount") == null || StrUtil.isBlank(node.getString("createdAt"))) continue;
                Instant createdAt = Instant.parse(node.getString("createdAt"));
                if (createdAt.isBefore(cutoff)) reachedCutoff = true;
                else sales.add(new StockXSale(node.getBigDecimal("amount"), createdAt));
            }
            JSONObject pageInfo = connection.getJSONObject("pageInfo");
            String next = pageInfo != null ? pageInfo.getString("endCursor") : null;
            if (reachedCutoff || StrUtil.isBlank(next)) break;
            if (!cursors.add(next)) throw new IllegalStateException("成交记录分页游标重复");
            after = next;
        }
        return sales;
    }

    /** 待处理订单按原币种匹配成交记录；返回 null 交由任务重试，不能等同于空历史。 */
    public JSONObject queryVariantSalesPage(String variantId, String currencyCode, String after,
                                            StockXAccount account) {
        if (StrUtil.isBlank(variantId) || currencyCode == null || !currencyCode.matches("[A-Z]{3}")) {
            throw new IllegalArgumentException("成交记录查询缺少有效variant或币种");
        }
        String market = StrUtil.blankToDefault(account != null ? account.getCountry() : null, "US");
        String request = buildVariantSalesRequest(variantId, market, after, currencyCode).toJSONString();
        JSONObject response = account != null && StrUtil.isNotBlank(account.getApiKey())
                ? queryDirectPro(request, market, account) : queryReadPro(request, market, account);
        if (response == null) return null;
        JSONArray errors = response.getJSONArray("errors");
        if (errors != null && !errors.isEmpty()) {
            throw new IllegalStateException("StockX成交记录查询失败");
        }
        JSONObject data = response.getJSONObject("data");
        JSONObject variant = data == null ? null : data.getJSONObject("variant");
        JSONObject marketData = variant == null ? null : variant.getJSONObject("market");
        if (variant == null || !variantId.equals(variant.getString("id"))
                || marketData == null || !currencyCode.equals(marketData.getString("currencyCode"))) {
            throw new IllegalStateException("StockX成交记录variant或币种不匹配");
        }
        JSONObject sales = marketData.getJSONObject("sales");
        if (sales == null || sales.getJSONArray("edges") == null) {
            throw new IllegalStateException("StockX成交记录响应缺少sales字段");
        }
        return sales;
    }

    /** 成交明细为只读请求；直连可避免共享网页代理连接数耗尽导致整项任务失败。 */
    protected JSONObject queryDirectPro(String body, String country, StockXAccount account) {
        acquireReadPermit(account.getName());
        String raw = HttpUtil.doPost(StockXConfig.GRAPHQL, body,
                buildViperHeaders(account), false);
        if (StrUtil.isBlank(raw)) {
            return null;
        }
        try {
            JSONObject response = JSON.parseObject(raw);
            if (StockXRateLimitGuard.isRateLimited(raw)) {
                throw new StockXRateLimitException(account.getName(),
                        StockXReadAccountPool.DEFAULT_READ_COOLDOWN_MS,
                        "StockX成交记录接口限流", StockXRateLimitType.GENERAL,
                        StockXRateLimitGuard.matchedSignal(raw));
            }
            if (response != null && "Unauthorized".equalsIgnoreCase(response.getString("message"))) {
                throw new IllegalStateException("StockX Token已过期，请更新Token");
            }
            return response;
        } catch (StockXRateLimitException | IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            log.warn("StockX成交记录响应无法解析, bodyLen:{}", raw.length());
            return null;
        }
    }

    static JSONObject buildVariantSalesRequest(String variantId, String market, String after) {
        return buildVariantSalesRequest(variantId, market, after, "USD");
    }

    private static JSONObject buildVariantSalesRequest(String variantId, String market, String after,
                                                       String currencyCode) {
        return new JSONObject(true)
                .fluentPut("operationName", "VariantSales")
                .fluentPut("variables", new JSONObject(true).fluentPut("id", variantId)
                        .fluentPut("currencyCode", currencyCode).fluentPut("market", market)
                        .fluentPut("after", after).fluentPut("viewerContext", "BUYER"))
                .fluentPut("query", "query VariantSales($id:String!,$currencyCode:CurrencyCode,$market:String,$after:String,$viewerContext:MarketViewerContext){variant(id:$id){id market(currencyCode:$currencyCode){currencyCode sales(market:$market,after:$after,viewerContext:$viewerContext){edges{cursor node{amount createdAt orderType}} pageInfo{total startCursor endCursor}}}}}");
    }

    static JSONObject buildPurchaseRequest(StockXPurchaseOperation operation, String after, String country) {
        return buildPurchaseRequest(operation, after, country, null);
    }

    static JSONObject buildPurchaseRequest(StockXPurchaseOperation operation, String after,
                                           String country, String query) {
        Objects.requireNonNull(operation, "operation");
        if (operation == StockXPurchaseOperation.CREATE_BIDS
                || operation == StockXPurchaseOperation.UPDATE_BIDS
                || operation == StockXPurchaseOperation.DELETE_BIDS) {
            throw new IllegalArgumentException(operation.getLabel() + "使用独立写接口");
        }
        String market = StrUtil.isNotBlank(country) ? country : "US";
        JSONObject request = new JSONObject(true);
        request.put("operationName", operation.getOperationName());

        JSONObject variables = new JSONObject(true);
        variables.put("first", 50);
        variables.put("sort", operation == StockXPurchaseOperation.BIDS ? "UPDATED_AT" : "MATCHED_AT");
        variables.put("order", "DESC");
        variables.put("currencyCode", "USD");
        variables.put("after", StrUtil.blankToDefault(after, ""));
        variables.put("state", operation.getState());
        if (operation == StockXPurchaseOperation.BIDS) {
            variables.put("country", market);
            variables.put("market", market);
            variables.put("filters", new JSONObject(true).fluentPut(
                    "listingType", Map.of("in", List.of("STANDARD", "NORMAL"))));
            if (StrUtil.isNotBlank(query)) {
                variables.put("query", query.trim());
            }
        }
        request.put("variables", variables);
        request.put("extensions", persistedQuery(operation == StockXPurchaseOperation.BIDS
                ? "da212069375e2bfd5e9aca755cf773d65b836c94e98f0a6a49347f89c0fc56a2"
                : "e6da13338345ed277de50220547d8dd5de59e78a8b4cbf3d73ee6d6f25b3d76a"));
        return request;
    }

    static JSONObject buildBidMarketDataRequest(List<String> variantIds, String country) {
        if (CollectionUtils.isEmpty(variantIds) || variantIds.size() > 50) {
            throw new IllegalArgumentException("每批行情查询数量必须在1到50之间");
        }
        String market = StrUtil.blankToDefault(country, "US");
        JSONObject variables = new JSONObject(true);
        variables.put("market", market);
        StringBuilder definitions = new StringBuilder("$market:String!");
        StringBuilder selections = new StringBuilder();
        for (int i = 0; i < variantIds.size(); i++) {
            String variantId = StrUtil.trim(variantIds.get(i));
            if (StrUtil.isBlank(variantId)) {
                throw new IllegalArgumentException("variantId不能为空");
            }
            definitions.append(",$id").append(i).append(":String!");
            variables.put("id" + i, variantId);
            selections.append("v").append(i).append(":variant(id:$id").append(i).append("){id market(currencyCode:USD){")
                    .append("state(country:$market,market:$market){askServiceLevels{")
                    .append("standard{lowest{amount}} expressStandard{lowest{amount}}}} ")
                    .append("priceLevels(transactionType:BID,page:1,limit:2,market:$market){")
                    .append("edges{node{amount count}}}}}");
        }
        return new JSONObject(true)
                .fluentPut("operationName", "BidMarketLevels")
                .fluentPut("variables", variables)
                .fluentPut("query", "query BidMarketLevels(" + definitions + "){" + selections + "}");
    }

    static JSONObject buildCreateBidsRequest(List<StockXBidCreateItem> items) {
        if (items == null || items.isEmpty() || items.size() > 100) {
            throw new IllegalArgumentException("每批出价数量必须在1到100之间");
        }
        JSONArray input = new JSONArray();
        for (StockXBidCreateItem item : items) {
            if (item == null || StrUtil.isBlank(item.variantId()) || item.amount() == null
                    || item.amount().compareTo(BigDecimal.ZERO) <= 0
                    || StrUtil.isBlank(item.localizedSizeType())) {
                throw new IllegalArgumentException("出价variantId、金额和尺码类型不能为空");
            }
            input.add(new JSONObject(true)
                    .fluentPut("amount", item.amount())
                    .fluentPut("deliveryOptionType", "BUY_INTO_FLEX")
                    .fluentPut("context", "BID")
                    .fluentPut("currency", "USD")
                    .fluentPut("expiresIn", 365)
                    .fluentPut("variantId", item.variantId().trim())
                    .fluentPut("localizedSizeType", item.localizedSizeType().trim().toLowerCase(Locale.ROOT)));
        }
        JSONObject request = new JSONObject(true);
        request.put("operationName", "BulkCreateBids");
        request.put("query", "mutation BulkCreateBids($input: [CreateBidInput!]) {\n"
                + "  createBids(input: $input) {\n"
                + "    id\n"
                + "    status\n"
                + "  }\n"
                + "}");
        request.put("variables", new JSONObject(true).fluentPut("input", input));
        return request;
    }

    public StockXBidBatch createBids(List<StockXBidCreateItem> items, StockXAccount account) {
        JSONObject request = buildCreateBidsRequest(items);
        JSONObject response = queryPro(request.toJSONString(), buildViperHeaders(account),
                account.getName(), true);
        if (response == null) {
            throw new StockXNoResponseException("创建出价失败:无响应(网络异常或被拦截)");
        }
        if ("Unauthorized".equals(response.getString("message"))) {
            throw new IllegalStateException("TOKEN_EXPIRED");
        }
        return parseCreateBidsResponse(response);
    }

    static JSONObject buildUpdateBidsRequest(List<StockXBidUpdateItem> items) {
        if (items == null || items.isEmpty() || items.size() > 50) {
            throw new IllegalArgumentException("每批修改出价数量必须在1到50之间");
        }
        String expires = Instant.now().plus(365, ChronoUnit.DAYS).toString();
        JSONArray input = new JSONArray();
        for (StockXBidUpdateItem item : items) {
            if (item == null || StrUtil.isBlank(item.id()) || item.amount() == null
                    || item.amount().compareTo(BigDecimal.ZERO) <= 0
                    || item.amount().stripTrailingZeros().scale() > 0
                    || StrUtil.isBlank(item.deliveryOptionType())
                    || StrUtil.isBlank(item.currency())) {
                throw new IllegalArgumentException("修改出价的出价ID、正整数金额、配送方式和币种不能为空");
            }
            JSONObject update = new JSONObject(true)
                    .fluentPut("id", item.id().trim())
                    .fluentPut("amount", item.amount())
                    .fluentPut("deliveryOptionType", item.deliveryOptionType().trim())
                    .fluentPut("currency", item.currency().trim().toUpperCase(Locale.ROOT))
                    .fluentPut("expires", expires);
            if (StrUtil.isNotBlank(item.checkoutType())) {
                update.put("checkoutType", item.checkoutType().trim());
            }
            input.add(update);
        }
        JSONObject request = new JSONObject(true);
        request.put("operationName", "BulkUpdateBids");
        request.put("query", "mutation BulkUpdateBids($input: [UpdateBidInput!]) {\n"
                + "  updateBids(input: $input) {\n"
                + "    id\n"
                + "    status\n"
                + "  }\n"
                + "}");
        request.put("variables", new JSONObject(true).fluentPut("input", input));
        return request;
    }

    public StockXBidBatch updateBids(List<StockXBidUpdateItem> items, StockXAccount account) {
        JSONObject response = queryPro(buildUpdateBidsRequest(items).toJSONString(),
                buildViperHeaders(account), account.getName(), true);
        if (response == null) {
            throw new StockXNoResponseException("修改出价失败:无响应(网络异常或被拦截)");
        }
        if ("Unauthorized".equals(response.getString("message"))) {
            throw new IllegalStateException("TOKEN_EXPIRED");
        }
        return parseUpdateBidsResponse(response);
    }

    static StockXBidBatch parseCreateBidsResponse(JSONObject response) {
        JSONObject data = response != null ? response.getJSONObject("data") : null;
        JSONObject batch = data != null ? data.getJSONObject("createBids") : null;
        if (batch == null || StrUtil.isBlank(batch.getString("id"))
                || StrUtil.isBlank(batch.getString("status"))) {
            throw new IllegalStateException("创建出价响应缺少批次信息");
        }
        String status = batch.getString("status").trim().toUpperCase(Locale.ROOT);
        if ("FAILED".equals(status) || "CREATION_FAILED".equals(status)) {
            throw new IllegalStateException("创建出价批次失败:" + status);
        }
        return new StockXBidBatch(batch.getString("id").trim(), status);
    }

    static StockXBidBatch parseUpdateBidsResponse(JSONObject response) {
        JSONObject data = response != null ? response.getJSONObject("data") : null;
        JSONObject batch = data != null ? data.getJSONObject("updateBids") : null;
        if (batch == null || StrUtil.isBlank(batch.getString("id"))
                || StrUtil.isBlank(batch.getString("status"))) {
            throw new IllegalStateException("修改出价响应缺少批次信息");
        }
        String status = batch.getString("status").trim().toUpperCase(Locale.ROOT);
        if ("FAILED".equals(status) || "UPDATE_FAILED".equals(status)) {
            throw new IllegalStateException("修改出价批次失败:" + status);
        }
        return new StockXBidBatch(batch.getString("id").trim(), status);
    }

    static JSONObject buildDeleteBidsRequest(List<StockXBidDeleteItem> items) {
        if (items == null || items.isEmpty() || items.size() > 10) {
            throw new IllegalArgumentException("每批撤销出价数量必须在1到10之间");
        }
        StringBuilder query = new StringBuilder("mutation DeleteBidBatch {\n");
        for (int i = 0; i < items.size(); i++) {
            StockXBidDeleteItem item = items.get(i);
            String chainId = item != null ? StrUtil.trim(item.chainId()) : null;
            String currency = item != null ? StrUtil.trim(item.currencyCode()) : null;
            if (StrUtil.isBlank(chainId) || !chainId.matches("[A-Za-z0-9_-]+")) {
                throw new IllegalArgumentException("撤销出价chainId格式无效");
            }
            if (StrUtil.isBlank(currency) || !currency.matches("[A-Za-z]{3}")) {
                throw new IllegalArgumentException("撤销出价币种格式无效");
            }
            query.append("  d").append(i)
                    .append(": deleteBid(input: {chainId: \"").append(chainId)
                    .append("\", currencyCode: ").append(currency.toUpperCase(Locale.ROOT))
                    .append("}) { status }\n");
        }
        query.append('}');
        return new JSONObject(true)
                .fluentPut("operationName", "DeleteBidBatch")
                .fluentPut("query", query.toString())
                .fluentPut("variables", new JSONObject(true));
    }

    public List<StockXBidDeleteResult> deleteBids(List<StockXBidDeleteItem> items,
                                                   StockXAccount account) {
        JSONObject response = queryPro(buildDeleteBidsRequest(items).toJSONString(),
                buildViperHeaders(account), account.getName(), true);
        if (response == null) {
            throw new StockXNoResponseException("撤销出价失败:无响应(网络异常或被拦截)");
        }
        if ("Unauthorized".equals(response.getString("message"))) {
            throw new IllegalStateException("TOKEN_EXPIRED");
        }
        return parseDeleteBidsResponse(response, items);
    }

    static List<StockXBidDeleteResult> parseDeleteBidsResponse(
            JSONObject response, List<StockXBidDeleteItem> items) {
        JSONObject data = response != null ? response.getJSONObject("data") : null;
        if (data == null) {
            throw new IllegalStateException("撤销出价响应缺少data:"
                    + extractGraphqlError(response));
        }
        List<StockXBidDeleteResult> results = new ArrayList<>(items.size());
        for (int i = 0; i < items.size(); i++) {
            JSONObject result = data.getJSONObject("d" + i);
            String status = result != null ? StrUtil.trim(result.getString("status")) : null;
            if (StrUtil.isBlank(status)) {
                throw new IllegalStateException("撤销出价响应缺少d" + i + ".status");
            }
            boolean success = status.toLowerCase(Locale.ROOT).endsWith("deleted successfully");
            results.add(new StockXBidDeleteResult(items.get(i).chainId(), status, success));
        }
        return results;
    }

    /** 请求单个订单延期。chainId 必须使用 ViewerAsks.node.id（即 askId）。 */
    public boolean extendShipDate(String orderId, String askId, StockXAccount account) {
        JSONObject response = queryPro(
                buildExtendShipDateRequest(orderId, askId).toJSONString(),
                buildViperHeaders(account),
                account.getName());
        if (response == null) {
            return false;
        }
        if ("Unauthorized".equals(response.getString("message"))) {
            throw new IllegalStateException("TOKEN_EXPIRED");
        }
        JSONObject data = response.getJSONObject("data");
        JSONObject extension = data != null ? data.getJSONObject("requestSellerShippingExtension") : null;
        if (extension != null && extension.getBooleanValue("approved")) {
            return true;
        }
        log.warn("extendShipDate[{}] 被拒绝, reason:{}", account.getName(), extractGraphqlError(response));
        return false;
    }

    static JSONObject buildPendingAsksRequest(String after, String country) {
        JSONObject request = new JSONObject(true);
        request.put("operationName", "ViewerAsks");

        JSONObject variables = new JSONObject(true);
        variables.put("skipGuidance", true);
        variables.put("skipFlexEligible", true);
        variables.put("includeHasAttributedAd", true);
        variables.put("pageSize", 30);
        variables.put("sort", "MATCHED_AT");
        variables.put("order", "DESC");
        variables.put("country", country);
        variables.put("market", country);
        variables.put("currencyCode", "USD");
        variables.put("state", "PENDING");
        variables.put("query", "");
        if (StrUtil.isNotBlank(after)) {
            variables.put("after", after);
        }

        JSONObject filters = new JSONObject(true);
        filters.put("vertical", Map.of("in", List.of()));
        filters.put("shipmentId", Map.of("in", List.of()));
        filters.put("lowestAsk", new JSONObject(true));
        filters.put("expired", new JSONObject(true));
        filters.put("includeBulkShipmentItems", new JSONObject(true));
        filters.put("statesList", Map.of("in", List.of(410, 411, 415)));
        filters.put("productId", Map.of("in", List.of()));
        filters.put("inventoryType", Map.of("in", List.of("STANDARD")));
        filters.put("askType", Map.of("in", List.of("STANDARD", "AUCTION")));
        variables.put("filters", filters);

        request.put("variables", variables);
        request.put("extensions", persistedQuery("960abd9d0f94d676dc187d3eca887f6de57d182c1fbbed124da1927ad1d3581c"));
        return request;
    }

    static JSONObject buildExtendShipDateRequest(String orderId, String askId) {
        JSONObject request = new JSONObject(true);
        request.put("operationName", "ExtendShipDate");
        request.put("variables", new JSONObject(true)
                .fluentPut("orderId", orderId)
                .fluentPut("note", "Seller self-serve shipping extension")
                .fluentPut("chainId", askId));
        request.put("extensions", persistedQuery("356331b5cf0da7f170d55185e49db5188ba5201cf97645ac3ef3f4de1ccd3149"));
        return request;
    }

    private static JSONObject persistedQuery(String sha256Hash) {
        JSONObject extension = new JSONObject(true);
        extension.put("persistedQuery", new JSONObject(true)
                .fluentPut("version", 1)
                .fluentPut("sha256Hash", sha256Hash));
        return extension;
    }

    public JSONObject queryToDeal(String after) {
        JSONObject jsonObject = queryPro(buildOrder(after));
        if (jsonObject == null) {
            return null;
        }
        JSONObject result = new JSONObject(true);
        if (jsonObject.getJSONObject("data") == null || jsonObject.getJSONObject("data").getJSONObject("viewer") == null) {
            log.error("queryToDeal error, {}", jsonObject);
            return null;
        }
        JSONObject ask = jsonObject.getJSONObject("data").getJSONObject("viewer").getJSONObject("asks");
        if (!ask.containsKey("edges")) {
            log.error("queryToDeal error, no edges, result:{}", jsonObject);
            return null;
        }
        JSONObject pageInfo = ask.getJSONObject("pageInfo");
        result.put("hasMore", pageInfo.getBoolean("hasNextPage"));
        result.put("endCursor", pageInfo.getString("endCursor"));
        List<JSONObject> nodes = new ArrayList<>();
        result.put("nodes", nodes);
        for (JSONObject edge : ask.getJSONArray("edges").toJavaList(JSONObject.class)) {
            JSONObject node = edge.getJSONObject("node");
            if (Boolean.parseBoolean(node.getString("shippingExtensionRequested"))) {
                continue;
            }
            nodes.add(node);
        }
        return result;
    }

    public void extendItem(String chainId, String orderId) {
        JSONObject body = new JSONObject(true);
        body.put("operationName", "ExtendShipDate");
        JSONObject variables = new JSONObject(true);
        body.put("variables", variables);
        variables.put("chainId", chainId);
        variables.put("orderId", orderId);
        variables.put("note", "Seller self-serve shipping extension");
        body.put("query", "mutation ExtendShipDate($chainId: String, $orderId: String) {\n  requestSellerShippingExtension(\n    input: {chainId: $chainId, orderId: $orderId}\n  ) {\n    approved\n    shipByDateExtendedTo\n    __typename\n  }\n}");
        queryPro(body.toJSONString());
    }

    public String deleteItems(List<String> idList) {
        return deleteItems(idList, null);
    }

    /**
     * 批量下架，返回 StockX 批次id(QUEUED)；失败返回 null。
     * 注意：返回非null只代表"已受理"，是否真正下架需用 {@link #verifyDeleteBatch} 按 batchId 回查。
     */
    public String deleteItems(List<String> idList, StockXAccount account) {
        if (idList.isEmpty()) {
            return null;
        }
        String accName = account != null ? account.getName() : null;
        JSONObject body = new JSONObject(true);
        body.put("operationName", "BulkDeleteSellerListings");
        JSONObject variables = new JSONObject(true);
        List<Map<String, String>> input = new ArrayList<>();
        for (String id : idList) {
            input.add(Map.of("id", id));
        }
        variables.put("input", input);
        body.put("variables", variables);
        JSONObject extensions = new JSONObject(true);
        JSONObject persistedQuery = new JSONObject(true);
        persistedQuery.put("version", 1);
        persistedQuery.put("sha256Hash", "c6e5f5ce76a05d8877c3f61c5e98678c31855ee46276011e9b8f047eefdad036");
        extensions.put("persistedQuery", persistedQuery);
        body.put("extensions", extensions);
        Headers headers = account != null ? buildViperHeaders(account) : buildProHeaders();
        JSONObject jsonObject = queryPro(body.toJSONString(), headers, accName, true);
        log.info("deleteItems, result:{}", jsonObject);
        if (jsonObject == null) {
            throw new RuntimeException("下架失败:无响应(网络异常或被拦截)");
        }
        if ("Unauthorized".equals(jsonObject.getString("message"))) {
            throw new RuntimeException("TOKEN_EXPIRED");
        }
        JSONObject data = jsonObject.getJSONObject("data");
        JSONObject deleteBatch = data != null ? data.getJSONObject("deleteBatchListings") : null;
        if (deleteBatch != null && deleteBatch.getString("id") != null) {
            return deleteBatch.getString("id");
        }
        String reason = extractGraphqlError(jsonObject);
        log.error("deleteItems[{}] failed, reason:{}", accName, reason);
        throw new RuntimeException("下架失败:" + reason);
    }

    /** 下架校验轮询参数 */
    private static final int DELETE_VERIFY_MAX_ATTEMPTS = 5;
    private static final long DELETE_VERIFY_DELAY_MS = 2000;

    /**
     * 按 listingId 回查校验批量下架是否真正生效。
     * <p>Ground truth(已实测)：删除成功的 listing 会以 <b>status=DELETED</b> 返回(或查不到)；
     * 仍是 status=ACTIVE 说明没删掉。改用 listingId 精确查当前状态(不再用会衰减的 batchId 视图，
     * 那会把"还没落地"误判成"已删除")，与官方 Pro 网页判定一致。
     *
     * @param batchId 仅用于日志定位(不再参与查询)
     * @param cancelled 取消判定（可空），轮询期间响应取消
     * @return Map&lt;listingId, 结果文案&gt;：下架成功 / 下架失败 / 下架失败:{原因} / 下架未确认
     */
    public Map<String, String> verifyDeleteBatch(String batchId, List<String> listingIds, StockXAccount account,
                                                 java.util.function.Supplier<Boolean> cancelled) {
        Set<String> pending = new HashSet<>(listingIds);
        Map<String, JSONObject> states = new HashMap<>(); // 累积每条最近一次读到的 node
        boolean everRead = false;
        int attemptsUsed = 0, queryFails = 0;
        for (int attempt = 1; attempt <= DELETE_VERIFY_MAX_ATTEMPTS && !pending.isEmpty(); attempt++) {
            if (cancelled != null && Boolean.TRUE.equals(cancelled.get())) {
                break;
            }
            attemptsUsed = attempt;
            Map<String, JSONObject> current = verifyListingsByListingIds(new ArrayList<>(pending), account);
            if (current == null) {
                // 校验查询失败，本轮无法判定：不可当作"已删除"，重试
                queryFails++;
                log.warn("verifyDeleteBatch 本轮查询失败, account:{}, batchId:{}, attempt:{}, 待确认{}条", account.getName(), batchId, attempt, pending.size());
            } else {
                everRead = true;
                states.putAll(current);
                // 已删除 = 查不到 或 status 已非 ACTIVE(DELETED/CANCELED/INACTIVE)
                pending.removeIf(id -> {
                    JSONObject node = current.get(id);
                    return node == null || !"ACTIVE".equalsIgnoreCase(node.getString("status"));
                });
            }
            if (pending.isEmpty() || attempt == DELETE_VERIFY_MAX_ATTEMPTS) {
                break;
            }
            long waited = 0;
            while (waited < DELETE_VERIFY_DELAY_MS) {
                if (cancelled != null && Boolean.TRUE.equals(cancelled.get())) {
                    break;
                }
                try {
                    Thread.sleep(Math.min(500, DELETE_VERIFY_DELAY_MS - waited));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
                waited += 500;
            }
        }

        Map<String, String> result = new HashMap<>();
        int ok = 0, fail = 0, unconfirmed = 0;
        for (String id : listingIds) {
            if (!everRead) {
                // 从未成功读到校验结果，不能误判成功/失败
                result.put(id, "下架未确认");
                unconfirmed++;
                continue;
            }
            if (!pending.contains(id)) {
                // 轮询中已确认删除(某轮查不到 或 status 已非 ACTIVE)。以 pending 归属为准，
                // 不再读 states——states 可能残留更早一轮的 ACTIVE 快照，会把已删的误判成"仍在架"。
                result.put(id, "下架成功");
                ok++;
                continue;
            }
            // 仍在 pending = 多轮后仍是 ACTIVE(或该条始终没被单独读到)
            JSONObject node = states.get(id);
            if (node == null) {
                result.put(id, "下架未确认");
                unconfirmed++;
                continue;
            }
            JSONObject lastOp = node.getJSONObject("lastOperation");
            String errCode = lastOp != null ? lastOp.getString("errorCode") : null;
            if (errCode != null) {
                String msg = lastOp.getString("displayMessage");
                result.put(id, "下架失败:" + (StrUtil.isNotBlank(msg) ? msg : errCode));
                fail++;
            } else if (Boolean.TRUE.equals(node.getBoolean("synced"))) {
                result.put(id, "下架失败"); // 仍在架且已同步，没删掉
                fail++;
            } else {
                result.put(id, "下架未确认"); // 仍在处理
                unconfirmed++;
            }
        }
        log.info("verifyDeleteBatch 完成, account:{}, batchId:{}, 总数:{}, 用了{}/{}轮(查询失败{}次), 下架成功:{}, 失败:{}, 未确认:{}",
                account.getName(), batchId, listingIds.size(), attemptsUsed, DELETE_VERIFY_MAX_ATTEMPTS, queryFails, ok, fail, unconfirmed);
        return result;
    }

    public List<StockXPriceDO> queryPrice(String productId) {
        JSONObject jsonObject = queryReadPro(buildPriceQueryRequest(productId), "HK", null);
        if (jsonObject == null) {
            return Collections.emptyList();
        }
        List<JSONObject> variants = jsonObject.getJSONObject("data").getJSONObject("product").getJSONArray("variants").toJavaList(JSONObject.class);
        String modelNo = jsonObject.getJSONObject("data").getJSONObject("product").getString("styleId");
        if (modelNo == null) {
            log.error("queryPrice.modelNo is null, productId:{}", productId);
            return Collections.emptyList();
        }
        List<StockXPriceDO> result = new ArrayList<>();
        for (JSONObject variant : variants) {
            StockXPriceDO stockXPriceDO = new StockXPriceDO();
            stockXPriceDO.setProductId(productId);
            String variantId = variant.getString("id");
            stockXPriceDO.setVariantId(variantId);
            JSONObject euOption = variant.getJSONObject("sizeChart").getJSONArray("displayOptions").toJavaList(JSONObject.class).stream().filter(option -> option.getString("type").equals("eu")).findFirst().orElse(null);
            if (euOption == null) {
                log.error("queryPrice.euOption is null, productId:{}, variantId:{}, variant:{}", productId, variantId, variant);
                continue;
            }
            stockXPriceDO.setEuSize(ShoesUtil.getShoesSizeFrom(euOption.getString("size")));
            JSONObject highestBid = variant.getJSONObject("market").getJSONObject("state").getJSONObject("highestBid");
            stockXPriceDO.setSellNowAmount(Optional.ofNullable(highestBid).map(bid -> bid.getInteger("amount")).orElse(0));
            JSONObject guidance = variant.getJSONObject("pricingGuidance").getJSONObject("marketConsensusGuidance").getJSONObject("standardSellerGuidance");
            stockXPriceDO.setEarnMoreAmount(guidance.getInteger("earnMore"));
            stockXPriceDO.setSellFasterAmount(guidance.getInteger("sellFaster"));
            stockXPriceDO.setModelNo(modelNo);
            result.add(stockXPriceDO);
        }
        return result;
    }

    public boolean queryListing(String batchId) {
        LimiterHelper.limitStockxApi(null);
        String rawResult = HttpUtil.doGet(StockXConfig.GET_LISTING_STATUS.replace("{batchId}", batchId), buildHeaders());
        if (rawResult == null) {
            return false;
        }
        JSONObject result = JSON.parseObject(rawResult);
        return "COMPLETED".equals(result.getString("status"));
    }

    public boolean queryListing(String batchId, StockXAccount account) {
        LimiterHelper.limitStockxApi(account.getName());
        String url = StockXConfig.GET_LISTING_STATUS.replace("{batchId}", batchId);
        String rawResult = HttpUtil.doGet(url, buildHeaders(account));
        if (rawResult == null) {
            return false;
        }
        try {
            JSONObject result = JSON.parseObject(rawResult);
            return "COMPLETED".equals(result.getString("status"));
        } catch (Exception e) {
            log.error("queryListing[{}] response非JSON, batchId:{}", account.getName(), batchId);
            return false;
        }
    }

    public String createListing(List<Pair<String, Integer>> items) {
        LimiterHelper.limitStockxApi(null);
        List<Map<String, Object>> toCreate = new ArrayList<>();
        for (Pair<String, Integer> item : items) {
            String variantId = item.getKey();
            Integer price = item.getValue();
            Map<String, Object> map = new HashMap<>();
            map.put("variantId", variantId);
            map.put("amount", String.valueOf(price));
            map.put("quantity", 1);
            map.put("expiresAt", expireTime);
            toCreate.add(map);
        }
        JSONObject jsonObject = new JSONObject(true);
        jsonObject.put("items", toCreate);
        String rawResult = HttpUtil.doPost(StockXConfig.CREATE_LISTING, jsonObject.toJSONString(), buildHeaders());
        if (rawResult == null) {
            return null;
        }
        JSONObject result = JSON.parseObject(rawResult);
        String batchId = result.getString("batchId");
        String totalItems = result.getString("totalItems");
        return batchId;
    }

    public Pair<Integer, List<StockXPriceExcel>> searchItemWithPrice(String query, Integer pageIndex, String sort, String searchType, String country) {
        return searchItemWithPrice(query, pageIndex, sort, searchType, country, null);
    }

    public Pair<Integer, List<StockXPriceExcel>> searchItemWithPrice(String query, Integer pageIndex, String sort, String searchType, String country, StockXAccount account) {
        if (pageIndex == null) {
            pageIndex = 1;
        }
        SearchTypeEnum searchTypeEnum = SearchTypeEnum.from(searchType);
        if (searchTypeEnum == null) {
            return Pair.of(0, Collections.emptyList());
        }
        String finalCountry = country != null ? country : "HK";
        JSONObject jsonObject = queryReadPro(
                buildItemSearchRequest(query, pageIndex, sort, finalCountry), finalCountry, account);
        // 无响应通常是代理偶发重置(HttpUtil 已重试3次)。这里按"该页无结果"返回而不是直接抛错，
        // 避免长任务因为其中一页的抖动整体失败；如果所有排序都拿不到数据，
        // SearchService 会在收尾时把任务判定为失败，不会写出空文件报成功。
        if (jsonObject == null) {
            log.error("searchItemWithPrice no response, query:{}, page:{}", query, pageIndex);
            return Pair.of(0, Collections.emptyList());
        }
        if ("Unauthorized".equals(jsonObject.getString("message"))) {
            log.error("searchItemWithPrice|Token已过期或无效，请更新Token");
            return null;
        }
        JSONArray searchErrors = jsonObject.getJSONArray("errors");
        if (searchErrors != null && !searchErrors.isEmpty()) {
            String message = searchErrors.getJSONObject(0) != null
                    ? searchErrors.getJSONObject(0).getString("message") : null;
            throw new IllegalStateException("StockX商品搜索失败: "
                    + StrUtil.blankToDefault(message, "未知错误"));
        }
        JSONObject data = jsonObject.getJSONObject("data");
        if (data == null || data.getJSONObject("browse") == null || data.getJSONObject("browse").getJSONObject("results") == null) {
            log.error("searchItemWithPrice unexpected response, query:{}, response:{}", query, jsonObject.toJSONString());
            throw new IllegalStateException("StockX商品搜索响应结构异常");
        }
        JSONObject results = data.getJSONObject("browse").getJSONObject("results");
        JSONObject pageInfo = results.getJSONObject("pageInfo");
        Integer pageCount = pageInfo.getInteger("pageCount");
        if (pageCount == null) {
            pageCount = (int) Math.ceil(pageInfo.getDouble("total") / pageInfo.getInteger("limit"));
        }
        List<JSONObject> itemList = results.getJSONArray("edges").toJavaList(JSONObject.class);
        List<StockXPriceExcel> result = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch latch = new CountDownLatch(itemList.size());
        AtomicReference<StockXRateLimitException> rateLimitFailure = new AtomicReference<>();
        for (JSONObject item : itemList) {
            Thread.startVirtualThread(() -> {
                try {
                    JSONObject node = item.getJSONObject("node");
                    String title = node.getString("title");
                    String urlKey = node.getString("urlKey");
                    List<StockXPriceExcel> itemResult = fetchItemDetail(
                            urlKey, title, searchTypeEnum, finalCountry, account);
                    result.addAll(itemResult);
                } catch (StockXRateLimitException e) {
                    rateLimitFailure.compareAndSet(null, e);
                } catch (Exception e) {
                    log.error("searchItemWithPrice fetchItemDetail error", e);
                } finally {
                    latch.countDown();
                }
            });
        }
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (rateLimitFailure.get() != null) {
            throw rateLimitFailure.get();
        }
        return Pair.of(pageCount, result);
    }

    /**
     * 按货号精确查询商品价格。与通用搜索不同，这里不会展开全部搜索结果：
     * 依次校验候选商品的 styleId，命中后只查询该商品的市场数据并立即返回。
     */
    public List<StockXPriceExcel> searchExactItemWithPrice(String modelNo, String searchType,
                                                           String country, StockXAccount account) {
        SearchTypeEnum searchTypeEnum = SearchTypeEnum.from(searchType);
        if (searchTypeEnum == null || StrUtil.isBlank(modelNo)) {
            return Collections.emptyList();
        }
        String finalCountry = country != null ? country : "HK";
        List<String> aliases = splitModelAliases(modelNo);

        // 官方 Catalog API 的商品搜索比网页 browse 查询稳定，且直接返回 styleId/productId。
        // 老账号可能没有 API Key，因此仍保留下方 GraphQL 流程作为兼容兜底。
        if (account != null && StrUtil.isNotBlank(account.getApiKey())
                && StrUtil.isNotBlank(account.getAuthorization())) {
            List<StockXPriceExcel> catalogResult = searchExactItemWithCatalog(aliases, searchTypeEnum, account);
            if (catalogResult != null && !catalogResult.isEmpty()) {
                return catalogResult;
            }
        }

        Set<String> checkedUrlKeys = new HashSet<>();
        for (String alias : aliases) {
            JSONObject searchResponse = queryReadPro(
                    buildItemSearchRequest(alias, 1, "featured", finalCountry), finalCountry, account);
            if (searchResponse == null) {
                continue;
            }
            if ("Unauthorized".equals(searchResponse.getString("message"))) {
                log.error("searchExactItemWithPrice|Token已过期或无效，请更新Token");
                return null;
            }
            JSONArray errors = searchResponse.getJSONArray("errors");
            if (errors != null && !errors.isEmpty()) {
                String message = errors.getJSONObject(0) != null
                        ? errors.getJSONObject(0).getString("message") : null;
                throw new IllegalStateException("StockX商品搜索失败: "
                        + StrUtil.blankToDefault(message, "未知错误"));
            }
            JSONObject data = searchResponse.getJSONObject("data");
            JSONObject browse = data != null ? data.getJSONObject("browse") : null;
            JSONObject results = browse != null ? browse.getJSONObject("results") : null;
            JSONArray edges = results != null ? results.getJSONArray("edges") : null;
            if (data == null || browse == null || results == null || edges == null) {
                throw new IllegalStateException("StockX商品搜索响应结构异常");
            }
            if (CollectionUtils.isEmpty(edges)) {
                continue;
            }

            for (JSONObject edge : edges.toJavaList(JSONObject.class)) {
                JSONObject node = edge.getJSONObject("node");
                JSONObject productSummary = node != null && node.getJSONObject("product") != null
                        ? node.getJSONObject("product") : node;
                String urlKey = productSummary != null ? productSummary.getString("urlKey") : null;
                if (StrUtil.isBlank(urlKey) || !checkedUrlKeys.add(urlKey)) {
                    continue;
                }
                JSONObject productResponse = queryReadPro(buildGetProductRequest(urlKey), finalCountry, account);
                JSONObject productData = productResponse != null ? productResponse.getJSONObject("data") : null;
                JSONObject product = productData != null ? productData.getJSONObject("product") : null;
                String actualModelNo = product != null ? product.getString("styleId") : null;
                if (!matchesAnyModelAlias(aliases, actualModelNo)) {
                    continue;
                }

                JSONObject marketResponse = queryReadPro(
                        buildGetMarketDataRequest(urlKey, finalCountry), finalCountry, account);
                String title = productSummary != null ? productSummary.getString("title") : null;
                return buildPriceRows(urlKey, title, searchTypeEnum, productResponse, marketResponse);
            }
        }
        return Collections.emptyList();
    }

    private List<StockXPriceExcel> searchExactItemWithCatalog(List<String> aliases,
                                                               SearchTypeEnum searchTypeEnum,
                                                               StockXAccount account) {
        for (String alias : aliases) {
            HttpUrl searchUrl = Objects.requireNonNull(HttpUrl.parse(StockXConfig.SEARCH_ITEMS)).newBuilder()
                    .addQueryParameter("query", alias)
                    .addQueryParameter("pageNumber", "1")
                    .addQueryParameter("pageSize", "20")
                    .build();
            Object searchPayload = queryCatalog(searchUrl.toString(), account);
            if (!(searchPayload instanceof JSONObject searchResponse)) {
                continue;
            }
            JSONArray products = searchResponse.getJSONArray("products");
            if (products == null) {
                continue;
            }
            for (JSONObject product : products.toJavaList(JSONObject.class)) {
                if (!matchesAnyModelAlias(aliases, product.getString("styleId"))) {
                    continue;
                }
                String productId = product.getString("productId");
                if (StrUtil.isBlank(productId)) {
                    continue;
                }
                String variantsUrl = StockXConfig.SEARCH_SIZE.replace("{productId}", productId);
                String marketUrl = StockXConfig.SEARCH_PRICE.replace("{productId}", productId);
                Object variantsPayload = queryCatalog(variantsUrl, account);
                Object marketPayload = queryCatalog(marketUrl, account);
                if (variantsPayload instanceof JSONArray variants && marketPayload instanceof JSONArray market) {
                    List<StockXPriceExcel> rows = buildCatalogPriceRows(product, variants, market, searchTypeEnum);
                    if (!rows.isEmpty()) {
                        return rows;
                    }
                }
            }
        }
        return Collections.emptyList();
    }

    private List<StockXPriceExcel> buildCatalogPriceRows(JSONObject product, JSONArray variants,
                                                          JSONArray market, SearchTypeEnum searchTypeEnum) {
        Map<String, JSONObject> marketByVariant = market.toJavaList(JSONObject.class).stream()
                .filter(value -> StrUtil.isNotBlank(value.getString("variantId")))
                .collect(Collectors.toMap(value -> value.getString("variantId"), value -> value,
                        (first, ignored) -> first));
        List<StockXPriceExcel> result = new ArrayList<>();
        for (JSONObject variant : variants.toJavaList(JSONObject.class)) {
            String variantId = variant.getString("variantId");
            JSONObject marketData = marketByVariant.get(variantId);
            JSONObject sizeChart = variant.getJSONObject("sizeChart");
            JSONArray conversions = sizeChart != null ? sizeChart.getJSONArray("availableConversions") : null;
            if (marketData == null || conversions == null) {
                continue;
            }
            Map<String, String> sizeMap = conversions.toJavaList(JSONObject.class).stream()
                    .filter(value -> StrUtil.isNotBlank(value.getString("type")))
                    .collect(Collectors.toMap(value -> value.getString("type"), value -> value.getString("size"),
                            (first, ignored) -> first));
            StockXPriceExcel row = new StockXPriceExcel();
            row.setId(variantId);
            row.setUk(product.getString("urlKey"));
            row.setModelNo(product.getString("styleId"));
            row.setTitle(product.getString("title"));
            row.setBrand(product.getString("brand"));
            row.setEuSize(ShoesUtil.getShoesSizeFrom(sizeMap.get("eu")));
            row.setUsmSize(getUsSize(searchTypeEnum, sizeMap));
            row.setUswSize(getUsWomenSize(searchTypeEnum, sizeMap));
            JSONObject defaultConversion = sizeChart.getJSONObject("defaultConversion");
            row.setSizeLabel(StrUtil.blankToDefault(variant.getString("variantValue"),
                    defaultConversion != null ? defaultConversion.getString("size") : null));
            row.setSizeType(defaultConversion != null ? defaultConversion.getString("type") : null);
            row.setPrice(marketData.getInteger("lowestAskAmount"));
            row.setStandardPrice(marketData.getInteger("lowestAskAmount"));
            row.setFlexPrice(marketData.getInteger("flexLowestAskAmount"));
            row.setPurchasePrice(marketData.getInteger("highestBidAmount"));
            result.add(row);
        }
        return result;
    }

    protected Object queryCatalog(String url, StockXAccount account) {
        LimiterHelper.limitStockxApi(account.getName());
        String raw = HttpUtil.doGet(url, buildHeaders(account), false);
        if (StrUtil.isBlank(raw)) {
            return null;
        }
        try {
            Object payload = JSON.parse(raw);
            if (payload instanceof JSONObject object) {
                if (StockXRateLimitGuard.isRateLimited(raw)) {
                    throw new StockXRateLimitException(account.getName(),
                            StockXReadAccountPool.DEFAULT_READ_COOLDOWN_MS,
                            "StockX Catalog接口限流", StockXRateLimitType.GENERAL,
                            StockXRateLimitGuard.matchedSignal(raw));
                }
                if ("Unauthorized".equalsIgnoreCase(object.getString("message"))) {
                    throw new IllegalStateException("StockX Token已过期，请更新Token");
                }
            }
            return payload;
        } catch (StockXRateLimitException | IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            log.warn("StockX Catalog响应无法解析, url:{}, bodyLen:{}", url, raw.length());
            return null;
        }
    }

    /**
     * 按货号精确查询 StockX 商品资料和官方图库图片，供 eBay 商品资料补全兜底使用。
     * 这里只读取商品详情，不查询市场价格，避免兜底时额外消耗价格查询请求。
     */
    public EbayProductMetadata queryProductMetadataByModelNo(String modelNo) {
        if (StrUtil.isBlank(modelNo)) {
            return null;
        }
        String requestedModelNo = modelNo.trim();
        List<String> aliases = splitModelAliases(requestedModelNo);
        Set<String> checkedUrlKeys = new HashSet<>();
        for (String alias : aliases) {
            JSONObject searchResponse = queryReadPro(
                    buildItemSearchRequest(alias, 1, "featured", "US"), "US", null);
            JSONObject data = searchResponse != null ? searchResponse.getJSONObject("data") : null;
            JSONObject browse = data != null ? data.getJSONObject("browse") : null;
            JSONObject results = browse != null ? browse.getJSONObject("results") : null;
            JSONArray edges = results != null ? results.getJSONArray("edges") : null;
            if (CollectionUtils.isEmpty(edges)) {
                continue;
            }
            for (JSONObject edge : edges.toJavaList(JSONObject.class)) {
                JSONObject node = edge.getJSONObject("node");
                JSONObject summary = node != null && node.getJSONObject("product") != null
                        ? node.getJSONObject("product") : node;
                String urlKey = summary != null ? summary.getString("urlKey") : null;
                if (StrUtil.isBlank(urlKey) || !checkedUrlKeys.add(urlKey)) {
                    continue;
                }
                JSONObject productResponse = queryReadPro(buildGetProductRequest(urlKey), "US", null);
                JSONObject productData = productResponse != null ? productResponse.getJSONObject("data") : null;
                JSONObject product = productData != null ? productData.getJSONObject("product") : null;
                if (product == null || !matchesAnyModelAlias(aliases, product.getString("styleId"))) {
                    continue;
                }

                EbayProductMetadata metadata = new EbayProductMetadata();
                metadata.setTitle(firstNonBlank(product.getString("title"),
                        summary != null ? summary.getString("title") : null));
                metadata.setBrand(product.getString("brand"));
                metadata.setModelName(product.getString("model"));
                metadata.setGender(product.getString("gender"));
                metadata.setProductType(product.getString("productCategory"));
                // 配色、产品线在 traits 里，eBay 的 Color 属性靠配色解析，比从标题猜准。
                Map<String, String> traits = traitValues(product.getJSONArray("traits"));
                metadata.setColorway(traits.get("colorway"));
                metadata.setProductLine(traits.get("product line"));
                // StockX 描述经常为空，或者按账号地区返回中文；eBay 美国站需要英文，
                // 这时用标题/配色/发售信息拼一段简短英文描述。
                metadata.setDescription(usableEnglishDescription(
                        product.getString("description"), metadata, traits));
                LinkedHashSet<String> images = new LinkedHashSet<>();
                appendMediaUrls(product.get("media"), images);
                if (images.isEmpty() && summary != null) {
                    // 详情没有图时才用搜索结果的缩略图；两者通常是同一张图的不同尺寸，不能叠加。
                    appendMediaUrls(summary.get("media"), images);
                }
                metadata.setImageUrls(distinctByPath(images).stream().limit(MAX_METADATA_IMAGES).toList());
                if (StrUtil.isNotBlank(metadata.getTitle()) && !metadata.getImageUrls().isEmpty()) {
                    return metadata;
                }
            }
        }
        return null;
    }

    private static String firstNonBlank(String first, String second) {
        return StrUtil.isNotBlank(first) ? first : second;
    }

    private static Map<String, String> traitValues(JSONArray traits) {
        Map<String, String> result = new HashMap<>();
        if (traits == null) {
            return result;
        }
        for (Object value : traits) {
            if (!(value instanceof JSONObject trait)) {
                continue;
            }
            String name = trait.getString("name");
            String traitValue = trait.getString("value");
            if (StrUtil.isNotBlank(name) && StrUtil.isNotBlank(traitValue)) {
                result.putIfAbsent(name.trim().toLowerCase(Locale.ROOT), traitValue.trim());
            }
        }
        return result;
    }

    /**
     * 描述为空或明显不是英文（含 CJK 字符）时，用已知信息拼一段英文描述。
     */
    static String usableEnglishDescription(String description, EbayProductMetadata metadata,
                                           Map<String, String> traits) {
        if (StrUtil.isNotBlank(description) && !containsCjk(description)) {
            return description.trim();
        }
        StringBuilder text = new StringBuilder();
        text.append(metadata.getTitle().trim()).append('.');
        if (StrUtil.isNotBlank(metadata.getColorway())) {
            text.append(" Colorway: ").append(metadata.getColorway()).append('.');
        }
        String style = traits.get("style");
        if (StrUtil.isNotBlank(style)) {
            text.append(" Style code: ").append(style).append('.');
        }
        String releaseDate = traits.get("release date");
        if (StrUtil.isNotBlank(releaseDate)) {
            text.append(" Released ").append(releaseDate).append('.');
        }
        text.append(" Brand new, 100% authentic, ships in the original box.");
        return text.toString();
    }

    private static boolean containsCjk(String text) {
        return text.codePoints().anyMatch(cp -> {
            Character.UnicodeScript script = Character.UnicodeScript.of(cp);
            return script == Character.UnicodeScript.HAN
                    || script == Character.UnicodeScript.HIRAGANA
                    || script == Character.UnicodeScript.KATAKANA
                    || script == Character.UnicodeScript.HANGUL;
        });
    }

    private static void appendMediaUrls(Object rawMedia, Set<String> images) {
        if (rawMedia instanceof JSONArray mediaArray) {
            for (Object value : mediaArray) {
                appendMediaUrls(value, images);
            }
            return;
        }
        if (!(rawMedia instanceof JSONObject media)) {
            return;
        }
        // 商品详情的 media 是对象：imageUrl 为 700px 主图，all360Images 为 36 帧环拍图；
        // 搜索结果的 media 只有 smallImageUrl/thumbUrl。优先大图，环拍图只取几帧代表角度。
        String mainImage = firstNonBlank(media.getString("imageUrl"),
                firstNonBlank(media.getString("smallImageUrl"), media.getString("thumbUrl")));
        if (StrUtil.isNotBlank(mainImage) && !isRotationFrame(mainImage)) {
            images.add(mainImage);
        }
        JSONArray rotation = media.getJSONArray("all360Images");
        if (rotation != null && !rotation.isEmpty()) {
            // 以接口返回的真实帧列表为准：有的商品只有 24/26 帧，按固定帧号拼接会拿到不存在的图。
            List<String> frames = rotation.toJavaList(String.class).stream()
                    .filter(StrUtil::isNotBlank).toList();
            images.addAll(evenlySpacedFrames(frames, MAX_METADATA_IMAGES - images.size()));
            return;
        }
        if (StrUtil.isNotBlank(mainImage) && isRotationFrame(mainImage)) {
            addRepresentativeFrames(mainImage, images);
        }
    }

    /** 从环拍帧里均匀取 count 帧（含第 1 帧），覆盖不同角度。 */
    static List<String> evenlySpacedFrames(List<String> frames, int count) {
        if (frames == null || frames.isEmpty() || count <= 0) {
            return List.of();
        }
        if (frames.size() <= count) {
            return frames;
        }
        List<String> picked = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            picked.add(frames.get((int) ((long) i * frames.size() / count)));
        }
        return picked;
    }

    /** 同一路径只保留第一张（主图 imageUrl 和 smallImageUrl 只是尺寸参数不同）。 */
    static List<String> distinctByPath(Collection<String> urls) {
        Set<String> paths = new HashSet<>();
        List<String> result = new ArrayList<>();
        for (String url : urls) {
            if (StrUtil.isBlank(url)) {
                continue;
            }
            int query = url.indexOf('?');
            String path = (query >= 0 ? url.substring(0, query) : url).toLowerCase(Locale.ROOT);
            if (paths.add(path)) {
                result.add(url);
            }
        }
        return result;
    }

    private static boolean isRotationFrame(String url) {
        return url != null && url.contains("/360/")
                && url.matches(".*img\\d{2}\\.[A-Za-z0-9]+(?:\\?.*)?");
    }

    private static void addRepresentativeFrames(String frameUrl, Set<String> images) {
        for (String frame : REPRESENTATIVE_ROTATION_FRAMES) {
            images.add(frameUrl.replaceFirst("img\\d{2}(?=\\.)", "img" + frame));
        }
    }

    private static boolean matchesAnyModelAlias(List<String> aliases, String actualModelNo) {
        if (aliases == null || aliases.isEmpty()) {
            return false;
        }
        return splitModelAliases(actualModelNo).stream()
                .anyMatch(actualAlias -> aliases.stream()
                        .anyMatch(requestedAlias -> requestedAlias.equalsIgnoreCase(actualAlias)));
    }

    private static List<String> splitModelAliases(String modelNo) {
        if (StrUtil.isBlank(modelNo)) {
            return Collections.emptyList();
        }
        return Arrays.stream(modelNo.split("\\s*[/／]\\s*"))
                .map(String::trim)
                .filter(StrUtil::isNotBlank)
                .distinct()
                .toList();
    }

    private List<StockXPriceExcel> fetchItemDetail(String urlKey, String title,
                                                   SearchTypeEnum searchTypeEnum, String country,
                                                   StockXAccount preferredAccount) {
        JSONObject[] responses = new JSONObject[2];
        CountDownLatch detailLatch = new CountDownLatch(2);
        AtomicReference<StockXRateLimitException> rateLimitFailure = new AtomicReference<>();
        Thread.startVirtualThread(() -> {
            try {
                responses[0] = queryReadPro(buildGetProductRequest(urlKey), country, preferredAccount);
            } catch (StockXRateLimitException e) {
                rateLimitFailure.compareAndSet(null, e);
            } finally {
                detailLatch.countDown();
            }
        });
        Thread.startVirtualThread(() -> {
            try {
                responses[1] = queryReadPro(
                        buildGetMarketDataRequest(urlKey, country), country, preferredAccount);
            } catch (StockXRateLimitException e) {
                rateLimitFailure.compareAndSet(null, e);
            } finally {
                detailLatch.countDown();
            }
        });
        try {
            detailLatch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Collections.emptyList();
        }
        if (rateLimitFailure.get() != null) {
            throw rateLimitFailure.get();
        }
        return buildPriceRows(urlKey, title, searchTypeEnum, responses[0], responses[1]);
    }

    private List<StockXPriceExcel> buildPriceRows(String urlKey, String title, SearchTypeEnum searchTypeEnum,
                                                   JSONObject productResp, JSONObject marketResp) {
        if (productResp == null || marketResp == null) {
            log.info("fetchItemDetail response is null, urlKey:{}", urlKey);
            return Collections.emptyList();
        }
        JSONObject productData = productResp.getJSONObject("data");
        JSONObject marketData = marketResp.getJSONObject("data");
        if (productData == null || productData.getJSONObject("product") == null
                || marketData == null || marketData.getJSONObject("product") == null) {
            log.info("fetchItemDetail product is null, urlKey:{}", urlKey);
            return Collections.emptyList();
        }
        JSONObject product = productData.getJSONObject("product");
        JSONObject marketProduct = marketData.getJSONObject("product");
        String modelNo = product.getString("styleId");
        if (StrUtil.isBlank(modelNo)) {
            log.info("缺少货号，urlKey:{}", urlKey);
            return Collections.emptyList();
        }
        JSONArray productVariants = product.getJSONArray("variants");
        JSONArray marketVariants = marketProduct.getJSONArray("variants");
        if (CollectionUtils.isEmpty(productVariants) || CollectionUtils.isEmpty(marketVariants)) {
            log.info("缺少尺码，urlKey:{}", urlKey);
            return Collections.emptyList();
        }
        Map<String, JSONObject> marketVariantMap = new HashMap<>();
        for (JSONObject mv : marketVariants.toJavaList(JSONObject.class)) {
            marketVariantMap.put(mv.getString("id"), mv);
        }
        List<StockXPriceExcel> itemResult = new ArrayList<>();
        for (JSONObject variant : productVariants.toJavaList(JSONObject.class)) {
            String variantId = variant.getString("id");
            JSONObject sizeChart = variant.getJSONObject("sizeChart");
            if (sizeChart == null) {
                continue;
            }
            JSONObject marketVariant = marketVariantMap.get(variantId);
            if (marketVariant == null) {
                continue;
            }
            StockXPriceExcel excel = new StockXPriceExcel();
            excel.setTitle(title);
            excel.setBrand(product.getString("brand"));
            excel.setId(variantId);
            excel.setUk(urlKey);
            excel.setModelNo(modelNo);
            Map<String, String> sizeMap = sizeChart.getJSONArray("displayOptions").toJavaList(JSONObject.class)
                    .stream().collect(Collectors.toMap(o -> o.getString("type"), o -> o.getString("size")));
            applyDisplaySizeLabel(excel, sizeChart.getJSONArray("displayOptions"));
            excel.setEuSize(ShoesUtil.getShoesSizeFrom(sizeMap.get("eu")));
            excel.setUsmSize(getUsSize(searchTypeEnum, sizeMap));
            excel.setUswSize(getUsWomenSize(searchTypeEnum, sizeMap));
            JSONObject mvMarket = marketVariant.getJSONObject("market");
            if (mvMarket != null && mvMarket.getJSONObject("state") != null) {
                JSONObject state = mvMarket.getJSONObject("state");
                excel.setPrice(Optional.ofNullable(state.getJSONObject("lowestAsk")).map(a -> a.getInteger("amount")).orElse(0));
                excel.setPurchasePrice(Optional.ofNullable(state.getJSONObject("highestBid")).map(b -> b.getInteger("amount")).orElse(0));
                JSONObject askLevels = state.getJSONObject("askServiceLevels");
                if (askLevels != null) {
                    excel.setStandardPrice(Optional.ofNullable(askLevels.getJSONObject("standard"))
                            .map(level -> level.getJSONObject("lowest"))
                            .map(lowest -> lowest.getInteger("amount"))
                            .orElse(null));
                    excel.setFlexPrice(Optional.ofNullable(askLevels.getJSONObject("expressStandard"))
                            .map(level -> level.getJSONObject("lowest"))
                            .map(lowest -> lowest.getInteger("amount"))
                            .orElse(null));
                }
                if (excel.getStandardPrice() == null) {
                    excel.setStandardPrice(excel.getPrice());
                }
            }
            if (mvMarket != null && mvMarket.getJSONObject("salesInformation") != null) {
                excel.setLast72HoursSales(Optional.ofNullable(mvMarket.getJSONObject("salesInformation").getInteger("salesLast72Hours")).orElse(0));
            }
            if (mvMarket != null && mvMarket.getJSONObject("statistics") != null) {
                JSONObject statistics = mvMarket.getJSONObject("statistics");
                applySaleWindow(excel, statistics.getJSONObject("last7Days"), 7);
                applySaleWindow(excel, statistics.getJSONObject("last30Days"), 30);
                applySaleWindow(excel, statistics.getJSONObject("last90Days"), 90);
                excel.setLast90DaysSales(excel.getSalesCount90Days() != null
                        ? excel.getSalesCount90Days() : 0);
            }
            itemResult.add(excel);
        }
        return itemResult;
    }

    /** 网页 GraphQL 没有 defaultConversion，优先取 us 类型的展示尺码作为原始尺码。 */
    static void applyDisplaySizeLabel(StockXPriceExcel excel, JSONArray displayOptions) {
        if (displayOptions == null || displayOptions.isEmpty()) {
            return;
        }
        List<JSONObject> options = displayOptions.toJavaList(JSONObject.class);
        JSONObject chosen = options.stream()
                .filter(option -> option != null && StrUtil.isNotBlank(option.getString("size")))
                .filter(option -> StrUtil.startWithIgnoreCase(option.getString("type"), "us"))
                .findFirst()
                .orElseGet(() -> options.stream()
                        .filter(option -> option != null && StrUtil.isNotBlank(option.getString("size")))
                        .findFirst().orElse(null));
        if (chosen == null) {
            return;
        }
        String size = chosen.getString("size").trim();
        excel.setSizeLabel(size.replaceFirst("(?i)^(US\\s*[MW]?|EU|UK)\\s+", ""));
        excel.setSizeType(chosen.getString("type"));
    }

    private static void applySaleWindow(StockXPriceExcel excel, JSONObject statistics, int days) {
        if (statistics == null) {
            return;
        }
        BigDecimal average = statistics.getBigDecimal("averagePrice");
        BigDecimal median = statistics.getBigDecimal("medianPrice");
        Integer count = statistics.getInteger("salesCount");
        switch (days) {
            case 7 -> {
                excel.setAveragePrice7Days(average);
                excel.setMedianPrice7Days(median);
                excel.setSalesCount7Days(count);
            }
            case 30 -> {
                excel.setAveragePrice30Days(average);
                excel.setMedianPrice30Days(median);
                excel.setSalesCount30Days(count);
            }
            case 90 -> {
                excel.setAveragePrice90Days(average);
                excel.setMedianPrice90Days(median);
                excel.setSalesCount90Days(count);
            }
            default -> throw new IllegalArgumentException("不支持的成交统计区间: " + days);
        }
    }

    private String getUsSize(SearchTypeEnum searchTypeEnum, Map<String, String> sizeMap) {
        return searchTypeEnum == SearchTypeEnum.SHOES ? getUsShoesSize(sizeMap) : getUsClothesSize(sizeMap);
    }

    private String getUsWomenSize(SearchTypeEnum searchTypeEnum, Map<String, String> sizeMap) {
        String womenSize = sizeMap.get("us w");
        if (StrUtil.isBlank(womenSize)) {
            String genericUsSize = sizeMap.get("us");
            if (StrUtil.containsIgnoreCase(genericUsSize, "W")) {
                womenSize = genericUsSize;
            }
        }
        return searchTypeEnum == SearchTypeEnum.SHOES
                ? ShoesUtil.getShoesSizeFrom(womenSize)
                : ShoesUtil.getClothesSize(womenSize);
    }

    private String getUsShoesSize(Map<String, String> sizeMap) {
        String usSize;
        usSize = ShoesUtil.getShoesSizeFrom(sizeMap.get("us"));
        if (StrUtil.isNotBlank(usSize)) {
            return usSize;
        }
        usSize = ShoesUtil.getShoesSizeFrom(sizeMap.get("us m"));
        if (StrUtil.isNotBlank(usSize)) {
            return usSize;
        }
        return ShoesUtil.getShoesSizeFrom(sizeMap.get("us w"));
    }

    private String getUsClothesSize(Map<String, String> sizeMap) {
        String usSize;
        usSize = ShoesUtil.getClothesSize(sizeMap.get("us"));
        if (StrUtil.isNotBlank(usSize)) {
            return usSize;
        }
        usSize = ShoesUtil.getClothesSize(sizeMap.get("us m"));
        if (StrUtil.isNotBlank(usSize)) {
            return usSize;
        }
        return ShoesUtil.getClothesSize(sizeMap.get("us w"));
    }

    public List<BrandDO> queryBrands() {
        JSONObject jsonObject = queryReadPro(buildBrandQueryRequest("nike", 1, 1), "HK", null);
        if (jsonObject == null) {
            return Collections.emptyList();
        }
        List<JSONObject> quickList = jsonObject.getJSONObject("data").getJSONObject("browse").getJSONObject("filtersConfig").getJSONArray("quick").toJavaList(JSONObject.class);
        JSONObject brandJson = quickList.stream().filter(json -> json.getString("name").equals("BRANDS")).findFirst().orElse(null);
        if (brandJson == null) {
            return Collections.emptyList();
        }
        List<BrandDO> result = new ArrayList<>();
        for (JSONObject option : brandJson.getJSONArray("options").toJavaList(JSONObject.class)) {
            BrandDO brand = new BrandDO();
            brand.setName(option.getString("value"));
            brand.setTotal(option.getInteger("count"));
            brand.setCrawlCnt(Math.min(brand.getTotal(), 1000));
            brand.setNeedCrawl(true);
            brand.setPlatform("stockx");
            result.add(brand);
        }
        return result;
    }

    private String buildItemSearchRequest(String query, Integer index, String sort, String country) {
        // StockX 会不定期淘汰 persisted-query 哈希；复用完整查询文本可避免旧哈希静默返回空结果。
        JSONObject requestJson = JSON.parseObject(buildBrandQueryRequest("nike", 1, 1));
        JSONObject variables = new JSONObject(true);
        variables.put("country", country);
        variables.put("currency", "USD");
        variables.put("enableOpenSearch", false);
        variables.put("flow", "SEARCH_RESULTS");
        variables.put("market", country);
        variables.put("page", Map.of("index", index, "limit", 40));
        variables.put("filters", List.of());
        variables.put("query", query);
        variables.put("sort", Map.of("id", sort));
        requestJson.put("variables", variables);
        return requestJson.toJSONString();
    }

    /**
     * 商品资料查询。字段与 {@link #buildPriceRows} 的解析保持一致，并覆盖 eBay 资料兜底所需的
     * description/model/gender/media。
     */
    private static final String GET_PRODUCT_QUERY = """
            query GetProduct($id: String!) {
              product(id: $id) {
                id
                urlKey
                title
                brand
                styleId
                description
                model
                gender
                productCategory
                media { thumbUrl smallImageUrl imageUrl all360Images }
                traits { name value }
                variants { id sizeChart { displayOptions { size type } } }
              }
            }""";

    /**
     * 行情查询。实测(2026-09-10) Viper 网关的 MarketStatistics 提供 last72Hours/last90Days/annual/lastSale，
     * 其中 PeriodStatistics 只有 salesCount 和 averagePrice；没有 last7Days/last30Days 和 medianPrice，
     * 缺失区间按既有约定保持为空而不补 0。
     */
    private static final String GET_MARKET_DATA_QUERY = """
            query GetMarketData($id: String!, $currencyCode: CurrencyCode!, $country: String!, $market: String!) {
              product(id: $id) {
                id
                variants {
                  id
                  market(currencyCode: $currencyCode) {
                    state(country: $country, market: $market) {
                      lowestAsk { amount }
                      highestBid { amount }
                      askServiceLevels {
                        standard { lowest { amount } }
                        expressStandard { lowest { amount } }
                      }
                    }
                    salesInformation { salesLast72Hours }
                    statistics(market: $market) {
                      last90Days { salesCount averagePrice }
                      annual { averagePrice salesCount }
                      lastSale { amount }
                    }
                  }
                }
              }
            }""";

    private String buildGetProductRequest(String urlKey) {
        JSONObject requestJson = new JSONObject(true);
        requestJson.put("operationName", "GetProduct");
        // 只读请求走 Viper(pro.stockx.com) 指纹，而 Viper 网关不认 Iron 的 persisted 哈希
        // (返回 PersistedQueryNotFound)，所以这里必须带完整查询文本。
        requestJson.put("query", GET_PRODUCT_QUERY);
        JSONObject variables = new JSONObject(true);
        variables.put("id", urlKey);
        requestJson.put("variables", variables);
        return requestJson.toJSONString();
    }

    private String buildGetMarketDataRequest(String urlKey, String country) {
        JSONObject requestJson = new JSONObject(true);
        requestJson.put("operationName", "GetMarketData");
        requestJson.put("query", GET_MARKET_DATA_QUERY);
        JSONObject variables = new JSONObject(true);
        variables.put("id", urlKey);
        variables.put("currencyCode", "USD");
        variables.put("country", country);
        variables.put("market", country);
        requestJson.put("variables", variables);
        return requestJson.toJSONString();
    }

    private String buildBrandQueryRequest(String brand, Integer index, Integer limit) {
        JSONObject requestJson = new JSONObject(true);
        requestJson.put("operationName", "getDiscoveryData");
        requestJson.put("query", "fragment FiltersFragment on BrowseFilter {\n  id\n  name\n  type\n  ... on BrowseFilterTree {\n    isCollapsed\n    multiSelectEnabled\n    options {\n      id\n      name\n      count\n      selected\n      children\n      level\n      value\n    }\n  }\n  ... on BrowseFilterList {\n    isCollapsed\n    multiSelectEnabled\n    listFilterStyle: style\n    options {\n      id\n      name\n      count\n      selected\n      value\n    }\n  }\n  ... on BrowseFilterBoolean {\n    id\n    name\n    type\n    selected\n    booleanFilterStyle: style\n  }\n  ... on BrowseFilterRange {\n    id\n    isCollapsed\n    name\n    type\n    minimum {\n      value\n    }\n    maximum {\n      value\n    }\n  }\n  ... on BrowseFilterColor {\n    id\n    isCollapsed\n    name\n    type\n    options {\n      name\n      value\n      count\n      selected\n      swatchColor\n      borderColor\n    }\n  }\n}\n\nquery getDiscoveryData($country: String!, $currency: CurrencyCode, $filters: [BrowseFilterInput], $flow: BrowseFlow, $market: String, $query: String, $sort: BrowseSortInput, $page: BrowsePageInput, $enableOpenSearch: Boolean) {\n  browse(\n    filters: $filters\n    flow: $flow\n    sort: $sort\n    page: $page\n    market: $market\n    query: $query\n    experiments: {ads: {enabled: true}, dynamicFilter: {enabled: true}, dynamicFilterDefinitions: {enabled: true}, multiselect: {enabled: true}, openSearch: {enabled: $enableOpenSearch}}\n  ) {\n    filtersConfig {\n      quick {\n        ...FiltersFragment\n      }\n      advanced {\n        ...FiltersFragment\n      }\n    }\n    results {\n      edges {\n        isAd\n        adIdentifier\n        adServiceLevel\n        adInventoryId\n        objectId\n        node {\n          __typename\n          ... on Variant {\n            id\n            favorite\n            market(currencyCode: $currency) {\n              state(country: $country, market: $market) {\n                highestBid {\n                  amount\n                  updatedAt\n                }\n                lowestAsk {\n                  amount\n                  updatedAt\n                }\n                askServiceLevels {\n                  expressExpedited {\n                    count\n                    lowest {\n                      amount\n                    }\n                  }\n                  expressStandard {\n                    count\n                    lowest {\n                      amount\n                    }\n                  }\n                }\n              }\n              statistics(market: $market) {\n                annual {\n                  averagePrice\n                  volatility\n                  salesCount\n                  pricePremium\n                }\n                last72Hours {\n                  salesCount\n                }\n                lastSale {\n                  amount\n                }\n              }\n            }\n            product {\n              id\n              name\n              urlKey\n              title\n              brand\n              gender\n              description\n              model\n              condition\n              productCategory\n              browseVerticals\n              listingType\n              media {\n                thumbUrl\n                smallImageUrl\n              }\n              traits(filterTypes: [RELEASE_DATE]) {\n                name\n                value\n              }\n            }\n            sizeChart {\n              baseSize\n              baseType\n              displayOptions {\n                size\n                type\n              }\n            }\n          }\n          ... on Product {\n            id\n            name\n            urlKey\n            title\n            brand\n            description\n            model\n            condition\n            productCategory\n            browseVerticals\n            listingType\n            favorite\n            media {\n              thumbUrl\n              smallImageUrl\n            }\n            traits(filterTypes: [RELEASE_DATE]) {\n              name\n              value\n            }\n            market(currencyCode: $currency) {\n              state(country: $country, market: $market) {\n                highestBid {\n                  amount\n                  updatedAt\n                }\n                lowestAsk {\n                  amount\n                  updatedAt\n                }\n                askServiceLevels {\n                  expressExpedited {\n                    count\n                    lowest {\n                      amount\n                    }\n                  }\n                  expressStandard {\n                    count\n                    lowest {\n                      amount\n                    }\n                  }\n                }\n              }\n              statistics(market: $market) {\n                annual {\n                  averagePrice\n                  volatility\n                  salesCount\n                  pricePremium\n                }\n                last72Hours {\n                  salesCount\n                }\n                lastSale {\n                  amount\n                }\n              }\n            }\n            variants {\n              id\n            }\n          }\n        }\n      }\n      pageInfo {\n        limit\n        page\n        pageCount\n        queryId\n        queryIndex\n        total\n      }\n    }\n    seo {\n      title\n      blurb\n      richBlurb\n      meta {\n        name\n        value\n      }\n    }\n    sort {\n      id\n      name\n      description\n      seoUrlKey\n      short\n    }\n  }\n}");
        JSONObject variables = new JSONObject(true);
        variables.put("country", "HK");
        variables.put("currency", "USD");
        variables.put("enableOpenSearch", false);
        List<Filter> filters = new ArrayList<>();
        filters.add(new Filter("category", List.of("shoes", "sneakers")));
        filters.add(new Filter("brand", List.of(brand)));
        variables.put("filters", filters);
        variables.put("flow", "CATEGORY");
        variables.put("market", "HK");
        variables.put("page", Map.of("index", index, "limit", limit));
        variables.put("sort", Map.of("id", "most-active"));
        requestJson.put("variables", variables);
        return requestJson.toJSONString();
    }

    private String buildPriceQueryRequest(String id) {
        JSONObject requestJson = new JSONObject(true);
        requestJson.put("operationName", "ProductVariants");
        requestJson.put("query", "query ProductVariants($id: String!, $currency: CurrencyCode!, $country: String!, $market: String!, $skipFlexEligible: Boolean!, $skipGuidance: Boolean!) {\n  product(id: $id) {\n    id\n    styleId\n    traits {\n      value\n      name\n     }\n    variants {\n      id\n      isFlexEligible @skip(if: $skipFlexEligible)\n      sizeChart {\n        displayOptions {\n          size\n          type\n          }\n        }\n      market(currencyCode: $currency) {\n        state(country: $country, market: $market) {\n          highestBid {\n            amount\n            }\n          }\n        }\n      pricingGuidance(country: $country, market: $market, currencyCode: $currency) @skip(if: $skipGuidance) {\n        marketConsensusGuidance {\n          standardSellerGuidance {\n            sellFaster\n            earnMore\n            }\n          }\n        }\n      }\n      }\n}");
        JSONObject variables = new JSONObject(true);
        variables.put("id", id);
        variables.put("currency", "USD");
        variables.put("country", "HK");
        variables.put("market", "HK");
        variables.put("skipFlexEligible", true);
        variables.put("skipGuidance", false);
        requestJson.put("variables", variables);
        return requestJson.toJSONString();
    }

    private String buildOrder(String after) {
        JSONObject requestJson = new JSONObject(true);
        requestJson.put("operationName", "ViewerAsks");
        requestJson.put("query", "query ViewerAsks($query: String, $after: String, $pageSize: Int, $currencyCode: CurrencyCode, $state: AsksGeneralState, $filters: AsksFiltersInput, $sort: AsksSortInput, $order: AscDescOrderInput, $country: String!, $market: String!, $skipGuidance: Boolean = true, $skipFlexEligible: Boolean = true, $includeHasAttributedAd: Boolean = false) {\n  viewer {\n    asks(\n      query: $query\n      after: $after\n      first: $pageSize\n      includeHasAttributedAd: $includeHasAttributedAd\n      currencyCode: $currencyCode\n      state: $state\n      filters: $filters\n      sort: $sort\n      order: $order\n    ) {\n      pageInfo {\n        endCursor\n        hasNextPage\n        totalCount\n        __typename\n      }\n      edges {\n        node {\n          ...AskAttributes\n          __typename\n        }\n        __typename\n      }\n      __typename\n    }\n    __typename\n  }\n}\n\nfragment AskAttributes on Ask {\n  id\n  amount\n  created\n  bidAskSpread\n  currentCurrency\n  expires\n  soldOn\n  orderNumber\n  state\n  dateToShipBy\n  authCenter\n  inventoryType\n  shippingExtensionRequested\n  associatedAutomation {\n    status\n    id\n    fields {\n      price\n      __typename\n    }\n    __typename\n  }\n  pricingGuidance(country: $country, market: $market) @skip(if: $skipGuidance) {\n    marketConsensusGuidance {\n      standardSellerGuidance {\n        earnMore\n        sellFaster\n        beatUSPrice\n        marketRange {\n          idealMinPrice\n          idealMaxPrice\n          fairMinPrice\n          fairMaxPrice\n          __typename\n        }\n        __typename\n      }\n      flexSellerGuidance {\n        earnMore\n        sellFaster\n        beatUSPrice\n        marketRange {\n          idealMinPrice\n          idealMaxPrice\n          fairMinPrice\n          fairMaxPrice\n          __typename\n        }\n        __typename\n      }\n      __typename\n    }\n    __typename\n  }\n  shipment {\n    id\n    bulk\n    deleted\n    displayId\n    trackingNumber\n    trackingUrl\n    deliveryDate\n    commercialInvoiceUrl\n    documents {\n      sellerShippingInstructions\n      sellerShippingInstructionsThermal\n      __typename\n    }\n    __typename\n  }\n  productVariant {\n    id\n    isFlexEligible @skip(if: $skipFlexEligible)\n    traits {\n      size\n      sizeDescriptor\n      __typename\n    }\n    sizeChart {\n      displayOptions {\n        size\n        __typename\n      }\n      baseType\n      __typename\n    }\n    market(currencyCode: $currencyCode) {\n      state(country: $country, market: $market) {\n        bidInventoryTypes {\n          standard {\n            highest {\n              amount\n              chainId\n              __typename\n            }\n            __typename\n          }\n          __typename\n        }\n        askServiceLevels {\n          standard {\n            lowest {\n              amount\n              __typename\n            }\n            __typename\n          }\n          expressStandard {\n            lowest {\n              amount\n              __typename\n            }\n            __typename\n          }\n          __typename\n        }\n        __typename\n      }\n      __typename\n    }\n    product {\n      id\n      name\n      styleId\n      model\n      title\n      productCategory\n      contentGroup\n      browseVerticals\n      primaryCategory\n      minimumBid(currencyCode: $currencyCode)\n      traits {\n        name\n        value\n        __typename\n      }\n      taxInformation {\n        id\n        code\n        __typename\n      }\n      media {\n        thumbUrl\n        __typename\n      }\n      sizeDescriptor\n      hazardousMaterial {\n        lithiumIonBucket\n        __typename\n      }\n      lockSelling\n      listingType\n      __typename\n    }\n    __typename\n  }\n  hasAttributedAd\n  __typename\n}");
        JSONObject variables = new JSONObject(true);
        variables.put("country", "HK");
        variables.put("market", "HK");
        variables.put("pageSize", 30);
        variables.put("sort", "MATCHED_AT");
        variables.put("order", "DESC");
        variables.put("skipFlexEligible", true);
        variables.put("skipGuidance", true);
        variables.put("includeHasAttributedAd", true);
        variables.put("query", "");
        if (StrUtil.isNotBlank(after)) {
            variables.put("after", after);
        }
        JSONObject filters = new JSONObject(true);
        filters.put("vertical", Map.of("in", List.of()));
        filters.put("shipmentId", Map.of("in", List.of()));
        filters.put("lowestAsk", new JSONObject(true));
        filters.put("expired", new JSONObject(true));
        filters.put("includeBulkShipmentItems", new JSONObject(true));
        filters.put("statesList", Map.of("in", List.of(410, 411, 415)));
        filters.put("productId", Map.of("in", List.of()));
        filters.put("inventoryType", Map.of("in", List.of("STANDARD")));
        variables.put("filters", filters);
        variables.put("state", "PENDING");
        requestJson.put("variables", variables);
        return requestJson.toJSONString();
    }

    private JSONObject queryPro(String body) {
        LimiterHelper.limitStockxGraphql(null);
        String rawResult = HttpUtil.doPost(StockXConfig.GRAPHQL, body, buildProHeaders());
        if (rawResult == null) {
            return null;
        }
        JSONObject jsonObject;
        try {
            jsonObject = JSON.parseObject(rawResult);
        } catch (Exception e) {
            log.error("queryPro response非JSON, response:{}", rawResult.substring(0, Math.min(200, rawResult.length())));
            return null;
        }
        if (jsonObject.containsKey("status")) {
            log.error("queryHotItemsByBrandWithPrice error, msg:{}", jsonObject.getString("message"));
            return null;
        }
        if (jsonObject.containsKey("blockScript")) {
            log.error("queryHotItemsByBrandWithPrice|查询被拦截");
            return null;
        }
        return jsonObject;
    }

    /**
     * 只读 GraphQL 统一使用 Viper(pro.stockx.com) 指纹。
     * <p>实测(2026-09-08)：stockx.com 的 Iron 指纹对 getDiscoveryData/GetProduct/GetMarketData
     * 一律返回 Cloudflare 403，同一账号同一查询换成 Viper 立即正常返回。
     */
    private Headers buildReadHeaders(StockXAccount account, String country) {
        return Headers.of(
                "Content-Type", "application/json",
                "accept", "*/*",
                "accept-language", "zh-CN",
                "authorization", account.getAuthorization().strip(),
                "apollographql-client-name", "Viper",
                "apollographql-client-version", "2026.06.11.00",
                "selected-country", country,
                "origin", "https://pro.stockx.com",
                "referer", "https://pro.stockx.com/",
                "User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/149.0.0.0 Safari/537.36 Edg/149.0.0.0",
                "sec-ch-ua", "\"Microsoft Edge\";v=\"149\", \"Chromium\";v=\"149\", \"Not)A;Brand\";v=\"24\"",
                "sec-ch-ua-mobile", "?0",
                "sec-ch-ua-platform", "\"Windows\"",
                "sec-fetch-dest", "empty",
                "sec-fetch-mode", "cors",
                "sec-fetch-site", "same-site",
                "x-stockx-device-id", HttpUtil.getStockXDeviceId()
        );
    }

    private Headers buildProHeaders(StockXAccount account, String country) {
        return Headers.of(
                "Content-Type", "application/json",
                "accept", "application/json",
                "accept-language", "zh-CN",
                "authorization", account.getAuthorization().strip(),
                "apollographql-client-name", "Iron",
                "apollographql-client-version", "2026.06.11.00",
                "app-platform", "Iron",
                "app-version", "2026.06.11.00",
                "selected-country", country,
                "origin", "https://stockx.com",
                "referer", "https://stockx.com/",
                "User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/149.0.0.0 Safari/537.36 Edg/149.0.0.0",
                "sec-ch-ua", "\"Microsoft Edge\";v=\"149\", \"Chromium\";v=\"149\", \"Not)A;Brand\";v=\"24\"",
                "sec-ch-ua-mobile", "?0",
                "sec-ch-ua-platform", "\"Windows\"",
                "sec-fetch-dest", "empty",
                "sec-fetch-mode", "cors",
                "sec-fetch-site", "same-site",
                "x-stockx-device-id", HttpUtil.getStockXDeviceId()
        );
    }

    private Headers buildProHeaders() {
        return Headers.of(
                "Content-Type", "application/json",
                "accept", "application/json",
                "accept-language", "zh-CN",
                "authorization", getAuthorization(),
                "apollographql-client-name", "Iron",
                "apollographql-client-version", "2026.06.11.00",
                "app-platform", "Iron",
                "app-version", "2026.06.11.00",
                "selected-country", "HK",
                "origin", "https://stockx.com",
                "referer", "https://stockx.com/",
                "User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/149.0.0.0 Safari/537.36 Edg/149.0.0.0",
                "sec-ch-ua", "\"Microsoft Edge\";v=\"149\", \"Chromium\";v=\"149\", \"Not)A;Brand\";v=\"24\"",
                "sec-ch-ua-mobile", "?0",
                "sec-ch-ua-platform", "\"Windows\"",
                "sec-fetch-dest", "empty",
                "sec-fetch-mode", "cors",
                "sec-fetch-site", "same-site",
                "x-stockx-device-id", HttpUtil.getStockXDeviceId()
        );
    }

    private Headers buildHeaders() {
        return Headers.of(
                "Content-Type", "application/json",
                "Authorization", getAuthorization(),
                "x-api-key", apiKey
        );
    }

    private String getAuthorization() {
        List<StockXAccount> accounts = StockXConfig.getEnabledAccounts();
        if (!accounts.isEmpty()) {
            return accounts.get(0).getAuthorization().strip();
        }
        return authorization;
    }

    /**
     * 使用显式 GraphQL query 查询在售商品（区分库存类型）
     */
    public JSONObject querySellingItemsByInventoryType(String inventoryType, Integer pageNumber) {
        return doQuerySellingItemsByInventoryType(inventoryType, pageNumber, buildViperHeaders(), "US", null);
    }

    private JSONObject doQuerySellingItemsByInventoryType(String inventoryType, Integer pageNumber, Headers headers, String country, String accountName) {
        return doQuerySellingItemsByInventoryType(inventoryType, pageNumber, headers, country, accountName, null);
    }

    private JSONObject doQuerySellingItemsByInventoryType(String inventoryType, Integer pageNumber, Headers headers,
                                                          String country, String accountName, String styleId) {
        JSONObject requestJson = StrUtil.isNotBlank(styleId)
                ? buildSellingItemsSearchRequest(inventoryType, pageNumber, country, styleId)
                : buildSellingItemsRequest(inventoryType, pageNumber, country);

        int maxRetries = 3;
        JSONObject sellerListings = null;
        for (int retry = 0; retry <= maxRetries; retry++) {
            JSONObject jsonObject = queryPro(requestJson.toJSONString(), headers, accountName);
            if (jsonObject == null) {
                return null;
            }
            if ("Unauthorized".equals(jsonObject.getString("message"))) {
                log.error("querySellingItemsByInventoryType|Token已过期或无效，请更新Token");
                JSONObject errorResult = new JSONObject(true);
                errorResult.put("_unauthorized", true);
                return errorResult;
            }
            JSONObject data = jsonObject.getJSONObject("data");
            JSONObject viewer = data != null ? data.getJSONObject("viewer") : null;
            sellerListings = viewer != null ? viewer.getJSONObject("sellerListings") : null;
            if (sellerListings != null) {
                break;
            }
            boolean hasConnReset = jsonObject.containsKey("errors") && jsonObject.toJSONString().contains("ECONNRESET");
            if (hasConnReset && retry < maxRetries) {
                log.warn("querySellingItemsByInventoryType ECONNRESET, retry {}/{}, page:{}, styleId:{}",
                        retry + 1, maxRetries, pageNumber, styleId);
                try { Thread.sleep(3000L * (retry + 1)); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return null; }
                continue;
            }
            log.error("querySellingItemsByInventoryType response invalid, page:{}, styleId:{}, response:{}",
                    pageNumber, styleId, jsonObject.toJSONString());
            return null;
        }
        if (sellerListings == null) {
            return null;
        }

        JSONObject result = new JSONObject(true);
        JSONObject pageInfo = sellerListings.getJSONObject("pageInfo");
        result.put("hasMore", pageInfo.getBoolean("hasNextPage"));

        List<JSONObject> items = new ArrayList<>();
        result.put("items", items);
        for (JSONObject edge : sellerListings.getJSONArray("edges").toJavaList(JSONObject.class)) {
            JSONObject node = edge.getJSONObject("node");
            JSONObject productVariant = node.getJSONObject("productVariant");
            if (productVariant == null) {
                continue;
            }
            JSONObject item = new JSONObject(true);
            item.put("id", node.getString("id"));
            if ("CUSTODIAL".equals(inventoryType)) {
                item.put("purchaseOrderNumber", cn.ken.shoes.task.StockXPurchaseOrigin.orderNumber(node));
            }
            item.put("amount", node.getInteger("amount"));
            item.put("isExpired", node.getBoolean("isExpired"));
            item.put("variantId", productVariant.getString("id"));

            JSONObject product = productVariant.getJSONObject("product");
            if (product == null) {
                continue;
            }
            item.put("styleId", product.getString("styleId"));
            item.put("productName", product.getString("model"));
            String itemBrand = BrandUtil.extractStockXBrand(product.getString("model"));
            if (itemBrand == null) {
                itemBrand = BrandUtil.extractStockXBrand(product.getString("primaryCategory"));
            }
            item.put("brand", itemBrand);

            String size = Optional.ofNullable(productVariant.getJSONObject("traits"))
                    .map(traits -> traits.getString("size"))
                    .orElse(null);
            item.put("size", size);

            Optional<String> euSizeFromChart = Optional.ofNullable(productVariant.getJSONObject("sizeChart"))
                    .map(sc -> sc.getJSONArray("displayOptions"))
                    .map(arr -> arr.toJavaList(JSONObject.class))
                    .flatMap(list -> list.stream()
                            .filter(option -> option.getString("size").startsWith("EU"))
                            .findFirst()
                            .map(euOption -> ShoesUtil.getShoesSizeFrom(euOption.getString("size"))));
            if (euSizeFromChart.isPresent()) {
                item.put("euSize", euSizeFromChart.get());
            } else if (size != null) {
                String primaryCategory = product.getString("primaryCategory");
                String brand = BrandUtil.extractStockXBrand(product.getString("model"));
                if (brand == null) {
                    brand = BrandUtil.extractStockXBrand(primaryCategory);
                }
                if (brand != null) {
                    String productTitle = product.getString("title");
                    if (productTitle == null || productTitle.isBlank()) {
                        productTitle = product.getString("model");
                    }
                    String euSize = SizeConvertUtil.getStockXEuSize(brand, size, productTitle);
                    if (euSize != null) {
                        item.put("euSize", euSize);
                    }
                }
            }

            // 解析两种最低价
            Optional.ofNullable(productVariant.getJSONObject("market"))
                    .map(m -> m.getJSONObject("state"))
                    .map(s -> s.getJSONObject("askServiceLevels"))
                    .ifPresent(askLevels -> {
                        Optional.ofNullable(askLevels.getJSONObject("standard"))
                                .map(s -> s.getJSONObject("lowest"))
                                .map(l -> l.getInteger("amount"))
                                .ifPresent(amount -> item.put("standardLowest", amount));
                        Optional.ofNullable(askLevels.getJSONObject("expressStandard"))
                                .map(s -> s.getJSONObject("lowest"))
                                .map(l -> l.getInteger("amount"))
                                .ifPresent(amount -> item.put("expressStandardLowest", amount));
                    });

            items.add(item);
        }
        return result;
    }

    /** 改价前必须取得完整可信的寄存列表，不沿用展示查询中跳过异常商品的行为。 */
    public JSONObject queryCustodialPricePage(int pageNumber, StockXAccount account) {
        String country = StrUtil.isNotBlank(account.getCountry()) ? account.getCountry() : "US";
        return requirePriceListings(queryPro(
                buildSellingItemsRequest("CUSTODIAL", pageNumber, country).toJSONString(),
                buildViperHeaders(account), account.getName()));
    }

    private static JSONObject requirePriceListings(JSONObject response) {
        if (response != null && "Unauthorized".equals(response.getString("message"))) {
            throw new IllegalStateException("Token已过期，请更新Token");
        }
        if (response == null || (response.getJSONArray("errors") != null
                && !response.getJSONArray("errors").isEmpty())) {
            throw new IllegalStateException("寄存商品查询失败，未取得完整数据");
        }
        JSONObject data = response.getJSONObject("data");
        JSONObject viewer = data == null ? null : data.getJSONObject("viewer");
        JSONObject listings = viewer == null ? null : viewer.getJSONObject("sellerListings");
        JSONObject page = listings == null ? null : listings.getJSONObject("pageInfo");
        JSONArray edges = listings == null ? null : listings.getJSONArray("edges");
        if (page == null || !(page.get("hasNextPage") instanceof Boolean) || edges == null
                || (edges.isEmpty() && page.getBooleanValue("hasNextPage"))) {
            throw new IllegalStateException("寄存商品分页信息无效");
        }
        return listings;
    }

    /**
     * 在售挂单显式 GraphQL 查询。
     * StockX 会不定期下线旧的 SellerListings persistedQuery 哈希（返回 PersistedQueryNotFound），
     * 因此直接传完整查询文本，覆盖挂单拉取、全量下架、自动压价与寄存改价所需字段。
     */
    private static final String SELLER_LISTINGS_QUERY = """
            query SellerListings(
              $filters: SellerListingFilters,
              $pageSize: Int,
              $pageNumber: Int,
              $sort: SellerListingSortField,
              $order: AscDescOrderInput,
              $query: String,
              $currencyCode: CurrencyCode!,
              $country: String!,
              $market: String!
            ) {
              viewer {
                sellerListings(
                  filters: $filters,
                  pageSize: $pageSize,
                  pageNumber: $pageNumber,
                  sort: $sort,
                  order: $order,
                  query: $query
                ) {
                  pageInfo { hasNextPage }
                  edges {
                    node {
                      id
                      amount
                      currency
                      isExpired
                      inventoryType
                      associatedOrders {
                        flexIntakeOrder {
                          sources {
                            type
                            id
                          }
                        }
                      }
                      productVariant {
                        id
                        traits { size }
                        sizeChart { displayOptions { size } }
                        product {
                          styleId
                          model
                          title
                          primaryCategory
                        }
                        market(currencyCode: $currencyCode) {
                          state(country: $country, market: $market) {
                            askServiceLevels {
                              standard { lowest { amount } }
                              expressStandard { lowest { amount } }
                            }
                          }
                        }
                      }
                    }
                  }
                }
              }
            }
            """;

    static JSONObject buildSellingItemsRequest(String inventoryType, Integer pageNumber, String country) {
        JSONObject requestJson = new JSONObject(true);
        requestJson.put("operationName", "SellerListings");
        requestJson.put("query", SELLER_LISTINGS_QUERY);

        JSONObject variables = new JSONObject(true);
        variables.put("pageSize", 100);
        variables.put("sort", "CREATED_AT");
        variables.put("order", "DESC");
        variables.put("country", country);
        variables.put("market", country);
        variables.put("pageNumber", pageNumber != null ? pageNumber : 1);
        variables.put("currencyCode", "USD");

        JSONObject filters = new JSONObject(true);
        filters.put("spreadCurrency", "USD");
        filters.put("inventoryType", Map.of("in", List.of(inventoryType)));
        if ("CUSTODIAL".equals(inventoryType)) {
            filters.put("listingStatus", Map.of("in", List.of("ACTIVE", "ON_HOLD")));
        } else {
            filters.put("listingStatus", Map.of("in", List.of("ACTIVE")));
            filters.put("listingType", Map.of("in", List.of("VERIFIED")));
        }
        variables.put("filters", filters);
        requestJson.put("variables", variables);
        return requestJson;
    }

    static JSONObject buildSellingItemsSearchRequest(String inventoryType, Integer pageNumber,
                                                     String country, String styleId) {
        JSONObject requestJson = buildSellingItemsRequest(inventoryType, pageNumber, country);
        JSONObject variables = requestJson.getJSONObject("variables");
        variables.put("pageSize", 50);
        variables.put("query", styleId);
        return requestJson;
    }

    /**
     * V2 API 批量更新 listing 价格
     */
    public String batchUpdateListings(List<Map<String, String>> items) {
        LimiterHelper.limitStockxApi(null);
        JSONObject body = new JSONObject(true);
        body.put("items", items);
        String rawResult = HttpUtil.doPost(StockXConfig.BATCH_UPDATE_LISTING, body.toJSONString(), buildHeaders());
        if (rawResult == null) {
            log.error("batchUpdateListings failed, response is null");
            return null;
        }
        JSONObject result;
        try {
            result = JSON.parseObject(rawResult);
        } catch (Exception e) {
            log.error("batchUpdateListings response非JSON, totalItems:{}, response:{}", items.size(), rawResult.substring(0, Math.min(200, rawResult.length())));
            return null;
        }
        String batchId = result.getString("batchId");
        if (batchId == null) {
            log.warn("batchUpdateListings response无batchId, totalItems:{}, response:{}", items.size(), rawResult);
        } else {
            log.info("batchUpdateListings success, batchId:{}, totalItems:{}", batchId, items.size());
        }
        return batchId;
    }

    /**
     * V2 API 查询批量更新状态
     */
    public JSONObject queryBatchUpdateStatus(String batchId) {
        LimiterHelper.limitStockxApi(null);
        String url = StockXConfig.BATCH_UPDATE_LISTING_STATUS.replace("{batchId}", batchId);
        String rawResult = HttpUtil.doGet(url, buildHeaders());
        if (rawResult == null) {
            return null;
        }
        try {
            return JSON.parseObject(rawResult);
        } catch (Exception e) {
            log.error("queryBatchUpdateStatus response非JSON, batchId:{}, response:{}", batchId, rawResult.substring(0, Math.min(200, rawResult.length())));
            return null;
        }
    }

    protected JSONObject queryPro(String body, Headers headers, String accountName) {
        // 默认按"读"处理：不进限流冷却 Guard。StockX 的 "Batch usage limit" 429 只对批量写计数，读不消耗该配额。
        return queryPro(body, headers, accountName, false);
    }

    /**
     * 执行与卖家身份无关的只读 GraphQL 请求。同市场账号轮转使用；某账号限流时立即切换下一个账号。
     */
    protected JSONObject queryReadPro(String body, String country, StockXAccount preferredAccount) {
        StockXReadAccountPool.Selection selection = readAccountPool.selection(country, preferredAccount);
        List<StockXAccount> candidates = selection.candidates();
        if (candidates.isEmpty()) {
            if (preferredAccount == null && !selection.configuredMarketPool()) {
                // 兼容尚未配置账号池的旧单账号接口。
                return queryPro(body, buildProHeaders(), null);
            }
            String accountName = preferredAccount != null ? preferredAccount.getName() : null;
            throw new StockXRateLimitException(accountName,
                    StockXReadAccountPool.DEFAULT_READ_COOLDOWN_MS,
                    "StockX同区账号均在限流冷却中，请稍后再试");
        }

        StockXRateLimitException lastRateLimit = null;
        int rateLimitedCount = 0;
        JSONObject unauthorized = null;
        List<StockXAccount> locallyBusy = new ArrayList<>();
        for (StockXAccount candidate : candidates) {
            if (!tryAcquireReadPermit(candidate.getName())) {
                locallyBusy.add(candidate);
                log.debug("StockX只读请求本地1QPS令牌忙，先尝试同区其他账号, market:{}, busyAccount:{}",
                        country, candidate.getName());
                continue;
            }
            ReadAttempt attempt = attemptReadCandidate(body, country, candidate);
            if (attempt.rateLimit() != null) {
                lastRateLimit = attempt.rateLimit();
                rateLimitedCount++;
            } else if (attempt.result() != null) {
                if ("Unauthorized".equals(attempt.result().getString("message"))) {
                    unauthorized = attempt.result();
                } else {
                    return attempt.result();
                }
            }
        }

        // 所有立即可用的账号均未成功时，再等待本地令牌忙的账号；不把本地排队记作StockX限流。
        for (StockXAccount candidate : locallyBusy) {
            acquireReadPermit(candidate.getName());
            ReadAttempt attempt = attemptReadCandidate(body, country, candidate);
            if (attempt.rateLimit() != null) {
                lastRateLimit = attempt.rateLimit();
                rateLimitedCount++;
            } else if (attempt.result() != null) {
                if ("Unauthorized".equals(attempt.result().getString("message"))) {
                    unauthorized = attempt.result();
                } else {
                    return attempt.result();
                }
            }
        }
        if (rateLimitedCount == candidates.size() && lastRateLimit != null) {
            String preferredName = preferredAccount != null ? preferredAccount.getName() : null;
            throw new StockXRateLimitException(preferredName,
                    StockXReadAccountPool.DEFAULT_READ_COOLDOWN_MS,
                    "StockX同区账号均已限流，请稍后再试",
                    StockXRateLimitType.GENERAL, lastRateLimit.getSignal());
        }
        return unauthorized;
    }

    protected boolean tryAcquireReadPermit(String accountName) {
        return LimiterHelper.tryLimitStockx(accountName);
    }

    protected void acquireReadPermit(String accountName) {
        LimiterHelper.limitStockxGraphql(accountName);
    }

    protected JSONObject executeReadCandidate(String body, Headers headers, String accountName) {
        return queryPro(body, headers, accountName, false, null, true);
    }

    private ReadAttempt attemptReadCandidate(String body, String country, StockXAccount candidate) {
        try {
            JSONObject result = executeReadCandidate(
                    body, buildReadHeaders(candidate, country), candidate.getName());
            if (result != null && !"Unauthorized".equals(result.getString("message"))) {
                readAccountPool.markSuccess(candidate.getName());
            }
            return new ReadAttempt(result, null);
        } catch (StockXRateLimitException e) {
            readAccountPool.markRateLimited(candidate.getName());
            log.warn("StockX只读请求因服务端限流切换账号, market:{}, limitedAccount:{}, signal:{}",
                    country, candidate.getName(), e.getSignal());
            return new ReadAttempt(null, e);
        }
    }

    private record ReadAttempt(JSONObject result, StockXRateLimitException rateLimit) {
    }

    /**
     * @param rateLimited true 表示写操作需经 {@link StockXRateLimitGuard} 处理真实429。
     *                    无论读写，所有账号请求都共享官方1 request/s令牌。
     */
    private JSONObject queryPro(String body, Headers headers, String accountName, boolean rateLimited) {
        return queryPro(body, headers, accountName, rateLimited, null);
    }

    private JSONObject queryPro(String body, Headers headers, String accountName, boolean rateLimited, Runnable onFirstRateLimit) {
        return queryPro(body, headers, accountName, rateLimited, onFirstRateLimit, false);
    }

    private JSONObject queryPro(String body, Headers headers, String accountName, boolean rateLimited,
                                Runnable onFirstRateLimit, boolean permitAlreadyAcquired) {
        String rawResult;
        if (!permitAlreadyAcquired) {
            LimiterHelper.limitStockxGraphql(accountName);
        }
        if (rateLimited) {
            String label = null;
            try {
                label = JSON.parseObject(body).getString("operationName");
            } catch (Exception ignore) {
                // label 仅用于限流日志定位，解析失败忽略
            }
            rawResult = StockXRateLimitGuard.execute(
                    () -> HttpUtil.doPost(StockXConfig.GRAPHQL, body, headers),
                    accountName, label, onFirstRateLimit);
        } else {
            rawResult = HttpUtil.doPost(StockXConfig.GRAPHQL, body, headers);
        }
        if (rawResult == null) {
            return null;
        }
        JSONObject jsonObject;
        try {
            jsonObject = JSON.parseObject(rawResult);
        } catch (Exception e) {
            log.error("queryPro response非JSON, response:{}", rawResult.substring(0, Math.min(200, rawResult.length())));
            return null;
        }
        if (jsonObject == null) {
            log.error("queryPro 响应体为空或解析为null, account:{}, rawLen:{}, raw:[{}]", accountName, rawResult.length(),
                    rawResult.substring(0, Math.min(500, rawResult.length())));
            return null;
        }
        if (StockXRateLimitGuard.isRateLimited(rawResult)) {
            String signal = StockXRateLimitGuard.matchedSignal(rawResult);
            throw new StockXRateLimitException(accountName, StockXReadAccountPool.DEFAULT_READ_COOLDOWN_MS,
                    "StockX只读请求限流(" + signal + ")", StockXRateLimitType.GENERAL, signal);
        }
        if (Integer.valueOf(403).equals(jsonObject.getInteger("transportHttpStatus"))) {
            log.error("queryPro|只读请求HTTP403被拦截, account:{}", accountName);
            return null;
        }
        if ("Unauthorized".equals(jsonObject.getString("message"))) {
            log.error("queryPro|Token已过期或无效，请更新Token");
            return jsonObject;
        }
        if (jsonObject.containsKey("status")) {
            log.error("queryPro error, msg:{}", jsonObject.getString("message"));
            return null;
        }
        if (jsonObject.containsKey("blockScript")) {
            log.error("queryPro|查询被拦截");
            return null;
        }
        return jsonObject;
    }

    private Headers buildViperHeaders() {
        return Headers.of(
                "Content-Type", "application/json",
                "accept", "*/*",
                "accept-language", "zh-CN",
                "authorization", getAuthorization(),
                "apollographql-client-name", "Viper",
                "apollographql-client-version", "2026.06.11.00",
                "User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/149.0.0.0 Safari/537.36 Edg/149.0.0.0",
                "origin", "https://pro.stockx.com",
                "referer", "https://pro.stockx.com/",
                "sec-ch-ua", "\"Microsoft Edge\";v=\"149\", \"Chromium\";v=\"149\", \"Not)A;Brand\";v=\"24\"",
                "sec-ch-ua-mobile", "?0",
                "sec-ch-ua-platform", "\"Windows\"",
                "sec-fetch-dest", "empty",
                "sec-fetch-mode", "cors",
                "sec-fetch-site", "same-site",
                "x-stockx-device-id", HttpUtil.getStockXDeviceId()
        );
    }

    // ==================== 多账号支持：带 StockXAccount 参数的方法重载 ====================

    private Headers buildHeaders(StockXAccount account) {
        return Headers.of(
                "Content-Type", "application/json",
                "Authorization", account.getAuthorization().strip(),
                "x-api-key", account.getApiKey().strip()
        );
    }

    private Headers buildViperHeaders(StockXAccount account) {
        return Headers.of(
                "Content-Type", "application/json",
                "accept", "*/*",
                "accept-language", "zh-CN",
                "authorization", account.getAuthorization().strip(),
                "apollographql-client-name", "Viper",
                "apollographql-client-version", "2026.06.11.00",
                "User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/149.0.0.0 Safari/537.36 Edg/149.0.0.0",
                "origin", "https://pro.stockx.com",
                "referer", "https://pro.stockx.com/",
                "sec-ch-ua", "\"Microsoft Edge\";v=\"149\", \"Chromium\";v=\"149\", \"Not)A;Brand\";v=\"24\"",
                "sec-ch-ua-mobile", "?0",
                "sec-ch-ua-platform", "\"Windows\"",
                "sec-fetch-dest", "empty",
                "sec-fetch-mode", "cors",
                "sec-fetch-site", "same-site",
                "x-stockx-device-id", HttpUtil.getStockXDeviceId()
        );
    }

    public JSONObject querySellingItemsByInventoryType(String inventoryType, Integer pageNumber, StockXAccount account) {
        String country = account.getCountry() != null ? account.getCountry() : "US";
        return doQuerySellingItemsByInventoryType(inventoryType, pageNumber, buildViperHeaders(account), country, account.getName());
    }

    public JSONObject querySellingItemsByStyleId(String inventoryType, Integer pageNumber,
                                                 String styleId, StockXAccount account) {
        String country = StrUtil.isNotBlank(account.getCountry()) ? account.getCountry() : "US";
        return doQuerySellingItemsByInventoryType(inventoryType, pageNumber, buildViperHeaders(account),
                country, account.getName(), styleId);
    }

    public String batchUpdateListings(List<Map<String, String>> items, StockXAccount account) {
        LimiterHelper.limitStockxApi(account.getName());
        JSONObject body = new JSONObject(true);
        body.put("items", items);
        String rawResult = HttpUtil.doPost(StockXConfig.BATCH_UPDATE_LISTING, body.toJSONString(), buildHeaders(account));
        if (rawResult == null) {
            log.error("batchUpdateListings[{}] failed, response is null", account.getName());
            return null;
        }
        JSONObject result;
        try {
            result = JSON.parseObject(rawResult);
        } catch (Exception e) {
            log.error("batchUpdateListings[{}] response非JSON, totalItems:{}, response:{}", account.getName(), items.size(), rawResult.substring(0, Math.min(200, rawResult.length())));
            return null;
        }
        String batchId = result.getString("batchId");
        if (batchId == null) {
            log.warn("batchUpdateListings[{}] response无batchId, totalItems:{}, response:{}", account.getName(), items.size(), rawResult);
        } else {
            log.info("batchUpdateListings[{}] success, batchId:{}, totalItems:{}", account.getName(), batchId, items.size());
        }
        return batchId;
    }

    /**
     * 批量压价(GraphQL)，返回 StockX 批次id(QUEUED)；失败返回 null。
     * 注意：返回非null只代表"已受理"，是否真正同步需用 {@link #verifyListingsByListingIds} 按 listingId 回查。
     */
    public String batchUpdateListingsGraphql(List<Map<String, String>> items, StockXAccount account) {
        JSONObject requestJson = new JSONObject(true);
        requestJson.put("operationName", "BulkUpdateListings");
        JSONObject variables = new JSONObject(true);
        List<JSONObject> graphqlItems = new ArrayList<>();
        for (Map<String, String> item : items) {
            JSONObject gi = new JSONObject(true);
            gi.put("id", item.get("listingId"));
            gi.put("amount", item.get("amount"));
            gi.put("expiresAt", expireTime);
            gi.put("currency", "USD");
            gi.put("checkoutTraceId", UUID.randomUUID().toString());
            gi.put("actionContext", "ASK");
            graphqlItems.add(gi);
        }
        variables.put("items", graphqlItems);
        requestJson.put("variables", variables);
        JSONObject extensions = new JSONObject(true);
        JSONObject persistedQuery = new JSONObject(true);
        persistedQuery.put("version", 1);
        persistedQuery.put("sha256Hash", "9b512eb2b0884486754955fca273c6410f9ca690f3e9b04c509bb4f1efe26f45");
        extensions.put("persistedQuery", persistedQuery);
        requestJson.put("extensions", extensions);

        JSONObject result = queryPro(requestJson.toJSONString(), buildViperHeaders(account), account.getName(), true);
        if (result == null) {
            log.error("batchUpdateListingsGraphql[{}] failed, response is null, totalItems:{}", account.getName(), items.size());
            throw new StockXNoResponseException("提交失败:无响应(网络异常或被拦截)");
        }
        if ("Unauthorized".equals(result.getString("message"))) {
            throw new RuntimeException("TOKEN_EXPIRED");
        }
        JSONObject data = result.getJSONObject("data");
        JSONObject updateBatch = data != null ? data.getJSONObject("updateBatchListings") : null;
        if (updateBatch != null && updateBatch.getString("id") != null) {
            String batchId = updateBatch.getString("id");
            log.info("batchUpdateListingsGraphql[{}] queued, batchId:{}, totalItems:{}, status:{}",
                    account.getName(), batchId, items.size(), updateBatch.getString("status"));
            return batchId;
        }
        String reason = extractGraphqlError(result);
        log.error("batchUpdateListingsGraphql[{}] failed, totalItems:{}, signal:{}, reason:{}, response:{}",
                account.getName(), items.size(), StockXRateLimitGuard.matchedSignal(result.toJSONString()), reason,
                StockXRateLimitGuard.sanitizeForLog(result.toJSONString(), 800));
        throw new RuntimeException("提交失败:" + reason);
    }

    /**
     * 单条更新卖家挂单价格。用于 BulkUpdateListings 无响应时的降级提交。
     */
    public void updateSellerListingGraphql(Map<String, String> item, StockXAccount account) {
        JSONObject request = buildUpdateSellerListingRequest(item, expireTime, UUID.randomUUID().toString());
        Headers headers = buildViperHeaders(account).newBuilder()
                .set("apollographql-client-version", UPDATE_SELLER_CLIENT_VERSION)
                .build();
        JSONObject result = queryPro(request.toJSONString(), headers, account.getName(), true);
        if (result == null) {
            throw new StockXNoResponseException("单条压价提交失败:无响应(网络异常或被拦截)");
        }
        if ("Unauthorized".equals(result.getString("message"))) {
            throw new RuntimeException("TOKEN_EXPIRED");
        }
        if (isUpdateSellerListingAccepted(result)) {
            log.info("updateSellerListingGraphql[{}] accepted, listingId:{}",
                    account.getName(), item.get("listingId"));
            return;
        }
        String reason = extractGraphqlError(result);
        log.error("updateSellerListingGraphql[{}] rejected, listingId:{}, signal:{}, reason:{}, response:{}",
                account.getName(), item.get("listingId"), StockXRateLimitGuard.matchedSignal(result.toJSONString()),
                reason, StockXRateLimitGuard.sanitizeForLog(result.toJSONString(), 800));
        throw new RuntimeException("单条压价提交失败:" + reason);
    }

    static JSONObject buildUpdateSellerListingRequest(Map<String, String> item, String expiresAt,
                                                       String checkoutTraceId) {
        String listingId = item.get("listingId");
        String amount = item.get("amount");
        if (StrUtil.isBlank(listingId) || StrUtil.isBlank(amount)) {
            throw new IllegalArgumentException("listingId和amount不能为空");
        }
        String currency = StrUtil.isNotBlank(item.get("currencyCode")) ? item.get("currencyCode") : "USD";
        JSONObject request = new JSONObject(true);
        request.put("operationName", "UpdateSellerListing");
        request.put("variables", new JSONObject(true)
                .fluentPut("id", listingId)
                .fluentPut("currency", currency)
                .fluentPut("amount", amount)
                .fluentPut("expiresAt", expiresAt)
                .fluentPut("checkoutTraceId", checkoutTraceId));
        request.put("extensions", persistedQuery(
                "fc0d0641bb5b1735c3a81893037b657411b45b9be395cf01b93e4c0c00db8ac6"));
        return request;
    }

    static boolean isUpdateSellerListingAccepted(JSONObject result) {
        if (result == null) {
            return false;
        }
        JSONArray errors = result.getJSONArray("errors");
        if (errors != null && !errors.isEmpty()) {
            return false;
        }
        JSONObject data = result.getJSONObject("data");
        return data != null && data.values().stream().anyMatch(Objects::nonNull);
    }

    /** 从 GraphQL 响应中提取简要错误信息(优先 errors[0].message)，用于写入明细 */
    private static String extractGraphqlError(JSONObject result) {
        if (result == null) {
            return "无响应";
        }
        String reason = null;
        try {
            JSONArray errors = result.getJSONArray("errors");
            if (errors != null && !errors.isEmpty()) {
                reason = errors.getJSONObject(0).getString("message");
            }
        } catch (Exception ignore) {
            // fallthrough
        }
        if (StrUtil.isBlank(reason)) {
            reason = result.getString("message");
        }
        if (StrUtil.isBlank(reason)) {
            reason = result.toJSONString();
        }
        return reason.length() > 120 ? reason.substring(0, 120) : reason;
    }

    /**
     * 按 variantID 列表回查当前挂单状态（返回 Map 的 key = variantID）。
     * <p>相比按 batchId 过滤更可靠：SellerListings(batchId) 是临时视图，提交后异步落地慢且会随时间衰减
     * （已实测同一批 50 条提交后只逐渐出现、又陆续从该 batchId 视图消失），按 batchId 会把"还没落地"误判成失败；
     * 而按 variantID 查的是该 variant 当前真实挂单（synced / status=ACTIVE / lastOperation.errorCode）。
     * <p>返回 null = 查询失败(无法判定)；空 Map = 这些 variant 当前都无挂单。
     */
    public Map<String, JSONObject> verifyListingsByVariantIds(List<String> variantIds, StockXAccount account) {
        Map<String, JSONObject> resultMap = new HashMap<>();
        if (CollectionUtils.isEmpty(variantIds) || account == null) {
            return resultMap;
        }
        String country = StrUtil.isNotBlank(account.getCountry()) ? account.getCountry() : "US";
        JSONObject requestJson = new JSONObject(true);
        requestJson.put("operationName", "SellerListings");
        JSONObject variables = new JSONObject(true);
        variables.put("skipGuidance", false);
        variables.put("skipFlexEligible", true);
        variables.put("country", country);
        variables.put("market", country);
        variables.put("currencyCode", "USD");
        variables.put("pageSize", 100);
        JSONObject filters = new JSONObject(true);
        filters.put("variantId", Map.of("in", variantIds));
        variables.put("filters", filters);
        requestJson.put("variables", variables);
        JSONObject extensions = new JSONObject(true);
        JSONObject persistedQuery = new JSONObject(true);
        persistedQuery.put("version", 1);
        persistedQuery.put("sha256Hash", "0be46d884e6e6945514543ade66ea6f8c7d081bdd799623ac1d7b4e16348b733");
        extensions.put("persistedQuery", persistedQuery);
        requestJson.put("extensions", extensions);

        JSONObject jsonObject = queryPro(requestJson.toJSONString(), buildViperHeaders(account), account.getName());
        if (jsonObject == null) {
            log.warn("verifyListingsByVariantIds 查询失败(响应为null), account:{}, variantCnt:{}", account.getName(), variantIds.size());
            return null;
        }
        JSONObject data = jsonObject.getJSONObject("data");
        JSONObject viewer = data != null ? data.getJSONObject("viewer") : null;
        JSONObject sellerListings = viewer != null ? viewer.getJSONObject("sellerListings") : null;
        if (sellerListings == null) {
            log.warn("verifyListingsByVariantIds 响应无 sellerListings(无法判定), account:{}, resp:{}",
                    account.getName(), jsonObject.toJSONString().substring(0, Math.min(200, jsonObject.toJSONString().length())));
            return null;
        }
        if (sellerListings.getJSONArray("edges") == null) {
            return resultMap; // 有 sellerListings 但无 edges = 这些 variant 当前都无挂单（空结果，可信）
        }
        // 同一 variant 可能同时返回多条挂单(历史 DELETED/INACTIVE/CANCELED + 新建 ACTIVE)，
        // 且死挂单的 synced 也是 true。若简单"后写覆盖"，死挂单会盖掉真正的 ACTIVE 挂单，
        // 导致上架校验/对账把已上架误判、或把死挂单当成结果。按 variant 归并时优先保留 ACTIVE，
        // 都不是 ACTIVE 时保留 listingUpdated 最新的一条(以便 errorCode 等终态信息仍可被读到)。
        for (JSONObject edge : sellerListings.getJSONArray("edges").toJavaList(JSONObject.class)) {
            JSONObject node = edge.getJSONObject("node");
            if (node == null) {
                continue;
            }
            String vid = node.getString("variantID");
            if (vid == null) {
                continue;
            }
            JSONObject existing = resultMap.get(vid);
            if (existing == null || preferListingNode(node, existing)) {
                resultMap.put(vid, node);
            }
        }
        return resultMap;
    }

    /** 归并同一 variant 的多条挂单：candidate 是否应取代 existing。ACTIVE 优先，其次取 listingUpdated 更晚者。 */
    private static boolean preferListingNode(JSONObject candidate, JSONObject existing) {
        boolean candActive = "ACTIVE".equalsIgnoreCase(candidate.getString("status"));
        boolean existActive = "ACTIVE".equalsIgnoreCase(existing.getString("status"));
        if (candActive != existActive) {
            return candActive;
        }
        String c = candidate.getString("listingUpdated");
        String e = existing.getString("listingUpdated");
        if (c == null) {
            return false;
        }
        if (e == null) {
            return true;
        }
        return c.compareTo(e) > 0; // ISO-8601 时间串可直接字典序比较
    }

    /**
     * 按 listingId 列表回查挂单当前真实状态（返回 Map 的 key = listingId）。
     * <p>相比按 batchId 查(临时视图)：batchId、异步落地慢且会随时间衰减，
     * 校验窗口内常查不到→误判"未确认"；而按 listingId 精确查这几条挂单的<b>当前真实状态</b>，
     * 1:1 返回、不带该 variant 的历史挂单、不撞 pageSize，且已删除的挂单会以 status=DELETED 返回（权威）。
     * 官方 Pro 网页判定挂单状态用的也是"查当前状态"，本方法与之对齐。
     * <p>返回 null = 查询失败(无法判定)；空 Map = 这些 listing 当前都查不到。
     */
    public Map<String, JSONObject> verifyListingsByListingIds(List<String> listingIds, StockXAccount account) {
        return verifyListingsByListingIds(listingIds, account, false);
    }

    public Map<String, JSONObject> verifyListingsByListingIds(List<String> listingIds, StockXAccount account,
                                                             boolean strict) {
        Map<String, JSONObject> resultMap = new HashMap<>();
        if (CollectionUtils.isEmpty(listingIds) || account == null) {
            return resultMap;
        }
        String country = StrUtil.isNotBlank(account.getCountry()) ? account.getCountry() : "US";
        JSONObject requestJson = new JSONObject(true);
        requestJson.put("operationName", "SellerListings");
        JSONObject variables = new JSONObject(true);
        variables.put("skipGuidance", false);
        variables.put("skipFlexEligible", true);
        variables.put("country", country);
        variables.put("market", country);
        variables.put("currencyCode", "USD");
        variables.put("pageSize", 100);
        JSONObject filters = new JSONObject(true);
        filters.put("listingIds", Map.of("in", listingIds)); // 实测 StockX 该查询的过滤字段名为 listingIds
        variables.put("filters", filters);
        requestJson.put("variables", variables);
        JSONObject extensions = new JSONObject(true);
        JSONObject persistedQuery = new JSONObject(true);
        persistedQuery.put("version", 1);
        persistedQuery.put("sha256Hash", "0be46d884e6e6945514543ade66ea6f8c7d081bdd799623ac1d7b4e16348b733");
        extensions.put("persistedQuery", persistedQuery);
        requestJson.put("extensions", extensions);

        JSONObject jsonObject = queryPro(requestJson.toJSONString(), buildViperHeaders(account), account.getName());
        if (strict) {
            JSONObject listings = requirePriceListings(jsonObject);
            if (listings.getJSONObject("pageInfo").getBooleanValue("hasNextPage")) {
                throw new IllegalStateException("改价回查结果不完整");
            }
            for (JSONObject edge : listings.getJSONArray("edges").toJavaList(JSONObject.class)) {
                JSONObject node = edge == null ? null : edge.getJSONObject("node");
                String id = node == null ? null : node.getString("id");
                if (StrUtil.isBlank(id) || !listingIds.contains(id) || resultMap.putIfAbsent(id, node) != null) {
                    throw new IllegalStateException("改价回查商品数据无效");
                }
            }
            return resultMap;
        }
        if (jsonObject == null) {
            log.warn("verifyListingsByListingIds 查询失败(响应为null), account:{}, cnt:{}", account.getName(), listingIds.size());
            return null;
        }
        JSONObject data = jsonObject.getJSONObject("data");
        JSONObject viewer = data != null ? data.getJSONObject("viewer") : null;
        JSONObject sellerListings = viewer != null ? viewer.getJSONObject("sellerListings") : null;
        if (sellerListings == null) {
            log.warn("verifyListingsByListingIds 响应无 sellerListings(无法判定), account:{}, resp:{}",
                    account.getName(), jsonObject.toJSONString().substring(0, Math.min(200, jsonObject.toJSONString().length())));
            return null;
        }
        if (sellerListings.getJSONArray("edges") == null) {
            return resultMap; // 有 sellerListings 但无 edges = 这些 listing 当前都查不到（空结果，可信）
        }
        for (JSONObject edge : sellerListings.getJSONArray("edges").toJavaList(JSONObject.class)) {
            JSONObject node = edge.getJSONObject("node");
            if (node == null) {
                continue;
            }
            String id = node.getString("id");
            if (id != null) {
                resultMap.put(id, node); // listingId 唯一，无需归并
            }
        }
        log.info("verifyListingsByListingIds[{}] 查询完成: 请求{}条, 命中{}条", account.getName(), listingIds.size(), resultMap.size());
        return resultMap;
    }

    public JSONObject queryBatchUpdateStatus(String batchId, StockXAccount account) {
        LimiterHelper.limitStockxApi(account.getName());
        String url = StockXConfig.BATCH_UPDATE_LISTING_STATUS.replace("{batchId}", batchId);
        String rawResult = HttpUtil.doGet(url, buildHeaders(account));
        if (rawResult == null) {
            return null;
        }
        try {
            return JSON.parseObject(rawResult);
        } catch (Exception e) {
            log.error("queryBatchUpdateStatus[{}] response非JSON, batchId:{}, response:{}", account.getName(), batchId, rawResult.substring(0, Math.min(200, rawResult.length())));
            return null;
        }
    }

    public String createListingV2(List<Pair<String, Integer>> itemList, StockXAccount account) {
        if (CollectionUtils.isEmpty(itemList)) {
            return null;
        }
        List<StockXListingCreateItem> createItems = itemList.stream()
                .map(item -> new StockXListingCreateItem(
                        item.getKey(), BigDecimal.valueOf(item.getValue()), 1))
                .toList();
        JSONObject body = buildCreateBatchListingsRequest(createItems, expireTime);
        // 上架(批量创建listing)同样是 asks 批量写，受 "Batch usage limit" 429 约束 → 走限流 Guard
        JSONObject jsonObject = queryPro(body.toJSONString(), buildViperHeaders(account), account.getName(), true);
        if (jsonObject == null) {
            throw new RuntimeException("上架失败:无响应(网络异常或被拦截)");
        }
        if ("Unauthorized".equals(jsonObject.getString("message"))) {
            throw new RuntimeException("TOKEN_EXPIRED");
        }
        JSONObject respData = jsonObject.getJSONObject("data");
        if (respData != null) {
            JSONObject batch = respData.getJSONObject("createBatchListings");
            if (batch != null && batch.getString("id") != null) {
                String batchId = batch.getString("id");
                log.info("[{}] createListingV2 success, batchId:{}, response:{}", account.getName(), batchId, jsonObject.toJSONString());
                return batchId;
            }
        }
        String reason = extractGraphqlError(jsonObject);
        log.error("[{}] createListingV2 failed, reason:{}, response:{}", account.getName(), reason,
                jsonObject.toJSONString().substring(0, Math.min(200, jsonObject.toJSONString().length())));
        throw new RuntimeException("上架失败:" + reason);
    }

    public String createListingsWithQuantity(List<StockXListingCreateItem> itemList, StockXAccount account) {
        if (CollectionUtils.isEmpty(itemList)) {
            return null;
        }
        JSONObject body = buildCreateBatchListingsRequest(itemList, expireTime);
        JSONObject jsonObject = queryPro(body.toJSONString(), buildViperHeaders(account), account.getName(), true);
        if (jsonObject == null) {
            throw new RuntimeException("上架失败:无响应(网络异常或被拦截)");
        }
        if ("Unauthorized".equals(jsonObject.getString("message"))) {
            throw new RuntimeException("TOKEN_EXPIRED");
        }
        JSONObject respData = jsonObject.getJSONObject("data");
        if (respData != null) {
            JSONObject batch = respData.getJSONObject("createBatchListings");
            if (batch != null && batch.getString("id") != null) {
                String batchId = batch.getString("id");
                log.info("[{}] createListingsWithQuantity success, batchId:{}, response:{}",
                        account.getName(), batchId, jsonObject.toJSONString());
                return batchId;
            }
        }
        String reason = extractGraphqlError(jsonObject);
        throw new RuntimeException("上架失败:" + reason);
    }

    static JSONObject buildCreateBatchListingsRequest(List<StockXListingCreateItem> itemList, String expiresAt) {
        JSONObject body = new JSONObject(true);
        body.put("operationName", "CreateBatchListings");
        JSONObject variables = new JSONObject(true);
        List<Map<String, Object>> data = new ArrayList<>();
        for (StockXListingCreateItem item : itemList) {
            data.add(Map.of(
                    "active", true,
                    "amount", item.amount().stripTrailingZeros().toPlainString(),
                    "currency", "USD",
                    "expiresAt", expiresAt,
                    "quantity", item.quantity(),
                    "variantID", item.variantId(),
                    "inventoryType", "STANDARD",
                    "actionContext", "ASK"
            ));
        }
        variables.put("items", data);
        body.put("variables", variables);
        JSONObject extensions = new JSONObject(true);
        extensions.put("persistedQuery", new JSONObject(true)
                .fluentPut("version", 1)
                .fluentPut("sha256Hash", "6cffac72ff965d13c139e02f75a23484e9dd06676b9b8d3ace038d43f3ddfa23"));
        body.put("extensions", extensions);
        return body;
    }

    @Data
    private static class Filter {

        private String id;

        private List<String> selectedValues;

        public Filter(String id, List<String> selectedValues) {
            this.id = id;
            this.selectedValues = selectedValues;
        }
    }
}
