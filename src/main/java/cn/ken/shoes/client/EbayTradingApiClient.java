package cn.ken.shoes.client;

import cn.ken.shoes.config.EbayProperties;
import cn.ken.shoes.service.EbayOAuthService;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;
import org.xml.sax.helpers.DefaultHandler;

import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import java.io.IOException;
import java.io.StringReader;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * eBay Trading API（XML）调用：订单、留下的信用评价、运送服务名称、按 listing 改价。
 *
 * <p>订单主体走 Trading API（只需通用 scope）；买家/课税地址、促销标记与发货时间
 * 由 {@link EbayFulfillmentApiClient} 补充（需要 sell.fulfillment.readonly 授权）。
 */
@Component
public class EbayTradingApiClient {

    private static final MediaType XML_MEDIA_TYPE = MediaType.get("text/xml; charset=utf-8");
    private static final Set<String> SUCCESS_ACKS = Set.of("Success", "Warning");
    private static final String COMPATIBILITY_LEVEL = "1423";
    private static final int MAX_ATTEMPTS = 3;
    /** GetOrders 每页上限 100。 */
    public static final int ORDERS_PAGE_SIZE = 100;
    /** GetOrders 的 CreateTimeFrom 最多回溯 90 天。 */
    public static final int MAX_ORDER_DAYS = 90;
    private static final int FEEDBACK_PAGE_SIZE = 200;
    private static final int MAX_FEEDBACK_PAGES = 50;

    private final EbayOAuthService oauthService;
    private final OkHttpClient httpClient;
    private final HttpUrl endpoint;
    private final EbayTradingQuotaGuard quotaGuard;

    @Autowired
    public EbayTradingApiClient(EbayProperties properties, EbayOAuthService oauthService,
                                EbayTradingQuotaGuard quotaGuard) {
        this(oauthService, new OkHttpClient.Builder()
                        .connectTimeout(30, TimeUnit.SECONDS)
                        .readTimeout(60, TimeUnit.SECONDS)
                        .writeTimeout(30, TimeUnit.SECONDS)
                        .build(),
                properties.getTradingApiEndpoint(), quotaGuard);
    }

    EbayTradingApiClient(EbayOAuthService oauthService, OkHttpClient httpClient, String endpoint) {
        this(oauthService, httpClient, endpoint, new EbayTradingQuotaGuard());
    }

    EbayTradingApiClient(EbayOAuthService oauthService, OkHttpClient httpClient, String endpoint,
                         EbayTradingQuotaGuard quotaGuard) {
        this.oauthService = oauthService;
        this.httpClient = httpClient;
        this.quotaGuard = quotaGuard;
        HttpUrl parsed = HttpUrl.parse(endpoint);
        if (parsed == null || !("https".equals(parsed.scheme())
                || ("http".equals(parsed.scheme())
                && ("localhost".equals(parsed.host()) || "127.0.0.1".equals(parsed.host()))))) {
            throw new IllegalArgumentException("eBay Trading API endpoint must use HTTPS");
        }
        this.endpoint = parsed;
    }

    public record OrdersPage(List<Element> orders, boolean hasMore, int totalPages, int totalEntries) {
    }

    /** 按创建时间拉取一页卖家订单（全部状态，含明细）。 */
    public OrdersPage getOrders(Instant createdFrom, Instant createdTo, int pageNumber) {
        String payload = """
                <?xml version="1.0" encoding="utf-8"?>
                <GetOrdersRequest xmlns="urn:ebay:apis:eBLBaseComponents">
                  <CreateTimeFrom>%s</CreateTimeFrom>
                  <CreateTimeTo>%s</CreateTimeTo>
                  <OrderRole>Seller</OrderRole>
                  <OrderStatus>All</OrderStatus>
                  <DetailLevel>ReturnAll</DetailLevel>
                  <Pagination>
                    <EntriesPerPage>%d</EntriesPerPage>
                    <PageNumber>%d</PageNumber>
                  </Pagination>
                </GetOrdersRequest>
                """.formatted(createdFrom.truncatedTo(ChronoUnit.SECONDS),
                createdTo.truncatedTo(ChronoUnit.SECONDS), ORDERS_PAGE_SIZE, pageNumber);
        Document document = call("GetOrders", payload);
        List<Element> orders = new ArrayList<>();
        Element orderArray = firstElement(document.getDocumentElement(), "OrderArray");
        if (orderArray != null) {
            for (Node node = orderArray.getFirstChild(); node != null; node = node.getNextSibling()) {
                if (node instanceof Element element && "Order".equals(element.getLocalName())) {
                    orders.add(element);
                }
            }
        }
        Element root = document.getDocumentElement();
        return new OrdersPage(orders,
                "true".equalsIgnoreCase(text(root, "HasMoreOrders")),
                parseInt(text(root, "PaginationResult/TotalNumberOfPages")),
                parseInt(text(root, "PaginationResult/TotalNumberOfEntries")));
    }

    /** GetSellerList 每页上限 200。 */
    private static final int SELLER_LIST_PAGE_SIZE = 200;
    private static final int MAX_SELLER_LIST_PAGES = 500;

    /** eBay 上一个 SKU 的实时价格与可售数量（可售 = Quantity - QuantitySold）。 */
    /**
     * 在架刊登里的一个尺码。parentSku：多尺码刊登自身的 SKU（单品刊登为 null）；
     * title / country：所在刊登的标题和商品所在地（HK / US），用于认不出映射的刊登。
     */
    public record ActiveSku(String sku, String listingId, java.math.BigDecimal price, int availableQuantity,
                            String parentSku, String title, String country) {
        public ActiveSku(String sku, String listingId, java.math.BigDecimal price, int availableQuantity) {
            this(sku, listingId, price, availableQuantity, null, null, null);
        }

        public ActiveSku(String sku, String listingId, java.math.BigDecimal price, int availableQuantity,
                         String parentSku) {
            this(sku, listingId, price, availableQuantity, parentSku, null, null);
        }
    }

    /** GetSellerList 的一页：页码从 1 开始，totalPages 为 eBay 当次返回的总页数。 */
    public record ActiveSkuPage(int pageNumber, int totalPages, List<ActiveSku> skus) {
    }

    /**
     * 用 GetSellerList 读取全部在架商品的 SKU 实时价格与可售数量（含多属性商品的每个尺码）。
     * 结束时间窗口取未来 119 天：GTC 商品每 30 天续期，都会落在窗口内。
     */
    public List<ActiveSku> getActiveSkus(java.util.function.BooleanSupplier cancelled) {
        List<ActiveSku> result = new ArrayList<>();
        forEachActiveSkuPage(cancelled, page -> result.addAll(page.skus()));
        return result;
    }

    /**
     * 逐页读取在架商品，每读到一页立即交给 consumer 处理，处理完再读下一页，
     * 让调用方按接近实时的价格/库存处理，不必等全部页读完。consumer 抛出的异常直接向上传播并终止翻页。
     */
    public void forEachActiveSkuPage(java.util.function.BooleanSupplier cancelled,
                                     java.util.function.Consumer<ActiveSkuPage> consumer) {
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        StringBuilder selectors = new StringBuilder();
        for (String selector : List.of("ItemArray.Item.ItemID", "ItemArray.Item.SKU", "ItemArray.Item.Title", "ItemArray.Item.Country",
                "ItemArray.Item.StartPrice", "ItemArray.Item.Quantity",
                "ItemArray.Item.SellingStatus.QuantitySold",
                "ItemArray.Item.Variations.Variation.SKU", "ItemArray.Item.Variations.Variation.StartPrice",
                "ItemArray.Item.Variations.Variation.Quantity",
                "ItemArray.Item.Variations.Variation.SellingStatus.QuantitySold",
                "PaginationResult", "HasMoreItems")) {
            selectors.append("  <OutputSelector>").append(selector).append("</OutputSelector>\n");
        }
        for (int page = 1; page <= MAX_SELLER_LIST_PAGES; page++) {
            if (cancelled != null && cancelled.getAsBoolean()) {
                throw new java.util.concurrent.CancellationException("cancelled");
            }
            String payload = """
                    <?xml version="1.0" encoding="utf-8"?>
                    <GetSellerListRequest xmlns="urn:ebay:apis:eBLBaseComponents">
                      <EndTimeFrom>%s</EndTimeFrom>
                      <EndTimeTo>%s</EndTimeTo>
                      <GranularityLevel>Coarse</GranularityLevel>
                      <IncludeVariations>true</IncludeVariations>
                      <Pagination>
                        <EntriesPerPage>%d</EntriesPerPage>
                        <PageNumber>%d</PageNumber>
                      </Pagination>
                    %s</GetSellerListRequest>
                    """.formatted(now, now.plus(119, ChronoUnit.DAYS), SELLER_LIST_PAGE_SIZE, page, selectors);
            Document document = call("GetSellerList", payload);
            Element root = document.getDocumentElement();
            List<Element> items = children(firstElement(root, "ItemArray"), "Item");
            List<ActiveSku> skus = new ArrayList<>();
            for (Element item : items) {
                String itemId = text(item, "ItemID");
                String title = text(item, "Title");
                String country = text(item, "Country");
                List<Element> variations = children(firstElement(item, "Variations"), "Variation");
                if (variations.isEmpty()) {
                    addActiveSku(skus, text(item, "SKU"), itemId, text(item, "StartPrice"),
                            text(item, "Quantity"), text(item, "SellingStatus/QuantitySold"), null, title, country);
                }
                String parentSku = variations.isEmpty() ? null : text(item, "SKU");
                for (Element variation : variations) {
                    addActiveSku(skus, text(variation, "SKU"), itemId, text(variation, "StartPrice"),
                            text(variation, "Quantity"), text(variation, "SellingStatus/QuantitySold"), parentSku,
                            title, country);
                }
            }
            int totalPages = parseInt(text(root, "PaginationResult/TotalNumberOfPages"));
            if (items.isEmpty()) {
                break;
            }
            consumer.accept(new ActiveSkuPage(page, Math.max(totalPages, page), List.copyOf(skus)));
            if (page >= totalPages) {
                break;
            }
        }
    }

    private static void addActiveSku(List<ActiveSku> result, String sku, String itemId, String price,
                                     String quantity, String sold, String parentSku, String title,
                                     String country) {
        if (sku == null || itemId == null || price == null) {
            return;
        }
        try {
            int available = Math.max(0, parseInt(quantity) - parseInt(sold));
            result.add(new ActiveSku(sku, itemId, new java.math.BigDecimal(price), available, parentSku, title,
                    country));
        } catch (NumberFormatException ignored) {
            // 价格异常的 SKU 跳过，不参与改价
        }
    }

    /** ReviseInventoryStatus 单次最多改 4 个 SKU。 */
    public static final int REVISE_INVENTORY_LIMIT = 4;

    /**
     * 按 listing + SKU 改价格/可售数量。price 或 quantity 为 null 表示不改该项；
     * quantity 是可售数量（eBay 会自动加上已售数量）。
     */
    public record InventoryRevision(String itemId, String sku, java.math.BigDecimal price, Integer quantity) {
    }

    /**
     * ReviseInventoryStatus：直接按 listing 号改价格和库存，不依赖 Inventory API 的 offer。
     * 用于 eBay 后台「重新上架」出来的 listing：它们复用了系统的 SKU，但不属于系统的 offer，
     * 只能这样改。整次调用失败时抛出 {@link EbayApiException}；价格库存未变化的 Warning 视为成功。
     */
    public void reviseInventoryStatus(List<InventoryRevision> revisions) {
        if (revisions == null || revisions.isEmpty()) {
            return;
        }
        if (revisions.size() > REVISE_INVENTORY_LIMIT) {
            throw new IllegalArgumentException("ReviseInventoryStatus单次最多" + REVISE_INVENTORY_LIMIT + "个SKU");
        }
        StringBuilder statuses = new StringBuilder();
        for (InventoryRevision revision : revisions) {
            if (revision.itemId() == null || revision.itemId().isBlank()
                    || (revision.price() == null && revision.quantity() == null)) {
                throw new IllegalArgumentException("改价参数不完整");
            }
            statuses.append("  <InventoryStatus>\n")
                    .append("    <ItemID>").append(escapeXml(revision.itemId())).append("</ItemID>\n");
            // 单品刊登可以没有 SKU，只按刊登号改；多尺码刊登必须带 SKU 指定尺码。
            if (revision.sku() != null && !revision.sku().isBlank()) {
                statuses.append("    <SKU>").append(escapeXml(revision.sku())).append("</SKU>\n");
            }
            if (revision.price() != null) {
                statuses.append("    <StartPrice>").append(revision.price().toPlainString()).append("</StartPrice>\n");
            }
            if (revision.quantity() != null) {
                statuses.append("    <Quantity>").append(revision.quantity()).append("</Quantity>\n");
            }
            statuses.append("  </InventoryStatus>\n");
        }
        String payload = """
                <?xml version="1.0" encoding="utf-8"?>
                <ReviseInventoryStatusRequest xmlns="urn:ebay:apis:eBLBaseComponents">
                %s</ReviseInventoryStatusRequest>
                """.formatted(statuses);
        call("ReviseInventoryStatus", payload);
    }

    // ==================== 刊登列表 / 单个刊登 / 下架 / 重新上架 ====================

    /** 刊登里的一个尺码（多属性刊登的 Variation；单品刊登时只有一个，size 为空）。 */
    public record ListingVariation(String sku, String size, java.math.BigDecimal price, int quantity, int sold) {
        /** 可售数量 = 总数量 - 已售。 */
        public int available() {
            return Math.max(0, quantity - sold);
        }
    }

    /**
     * 一个刊登的概要（GetSellerList / GetItem 通用）。listingStatus 为 eBay 原值：Active / Completed / Ended。
     * relistParentId：它是从哪条旧刊登重新上架来的；relistedItemId：它已被重新上架成哪条新刊登。
     * country：商品所在地（发货地）两位国家代码，如 US / HK。
     */
    public record SellerListing(String itemId, String title, String sku, String listingStatus,
                                Instant startTime, Instant endTime, String timeLeft, int watchCount,
                                String categoryName, String viewItemUrl, String listingType,
                                String relistParentId, String relistedItemId, String endingReason,
                                String country, List<ListingVariation> variations) {
        public boolean active() {
            return "Active".equalsIgnoreCase(listingStatus);
        }

        public boolean hasVariations() {
            return variations.size() > 1 || (variations.size() == 1 && variations.get(0).size() != null);
        }
    }

    public record SellerListingPage(int pageNumber, int totalPages, int totalEntries, List<SellerListing> listings) {
    }

    private static final List<String> SELLER_LISTING_SELECTORS = List.of(
            "ItemArray.Item.ItemID", "ItemArray.Item.Title", "ItemArray.Item.SKU",
            "ItemArray.Item.Quantity", "ItemArray.Item.StartPrice", "ItemArray.Item.TimeLeft",
            "ItemArray.Item.WatchCount", "ItemArray.Item.ListingType", "ItemArray.Item.RelistParentID",
            "ItemArray.Item.ListingDetails", "ItemArray.Item.SellingStatus",
            "ItemArray.Item.PrimaryCategory.CategoryName", "ItemArray.Item.Variations.Variation",
            "ItemArray.Item.Country",
            "PaginationResult", "HasMoreItems");

    /**
     * 按结束时间窗口读取一页刊登（含每个尺码、收藏人数、剩余时间）。eBay 限制窗口不超过 120 天：
     * 在售的 GTC 刊登每 30 天续期，结束时间都在未来 30 天内；已结束的取过去 119 天。
     */
    public SellerListingPage getSellerListings(Instant endTimeFrom, Instant endTimeTo, int pageNumber) {
        StringBuilder selectors = new StringBuilder();
        for (String selector : SELLER_LISTING_SELECTORS) {
            selectors.append("  <OutputSelector>").append(selector).append("</OutputSelector>\n");
        }
        String payload = """
                <?xml version="1.0" encoding="utf-8"?>
                <GetSellerListRequest xmlns="urn:ebay:apis:eBLBaseComponents">
                  <EndTimeFrom>%s</EndTimeFrom>
                  <EndTimeTo>%s</EndTimeTo>
                  <GranularityLevel>Coarse</GranularityLevel>
                  <IncludeVariations>true</IncludeVariations>
                  <IncludeWatchCount>true</IncludeWatchCount>
                  <Pagination>
                    <EntriesPerPage>%d</EntriesPerPage>
                    <PageNumber>%d</PageNumber>
                  </Pagination>
                %s</GetSellerListRequest>
                """.formatted(endTimeFrom.truncatedTo(ChronoUnit.SECONDS), endTimeTo.truncatedTo(ChronoUnit.SECONDS),
                SELLER_LIST_PAGE_SIZE, pageNumber, selectors);
        Element root = call("GetSellerList", payload).getDocumentElement();
        List<SellerListing> listings = new ArrayList<>();
        for (Element item : children(firstElement(root, "ItemArray"), "Item")) {
            SellerListing listing = parseListing(item);
            if (listing != null) {
                listings.add(listing);
            }
        }
        return new SellerListingPage(pageNumber, parseInt(text(root, "PaginationResult/TotalNumberOfPages")),
                parseInt(text(root, "PaginationResult/TotalNumberOfEntries")), List.copyOf(listings));
    }

    /** 读取单个刊登（含尺码）；刊登不存在时抛出 {@link EbayApiException}。 */
    public SellerListing getItem(String itemId) {
        String payload = """
                <?xml version="1.0" encoding="utf-8"?>
                <GetItemRequest xmlns="urn:ebay:apis:eBLBaseComponents">
                  <ItemID>%s</ItemID>
                  <IncludeVariations>true</IncludeVariations>
                  <IncludeWatchCount>true</IncludeWatchCount>
                </GetItemRequest>
                """.formatted(escapeXml(itemId));
        Element item = firstElement(call("GetItem", payload).getDocumentElement(), "Item");
        SellerListing listing = item == null ? null : parseListing(item);
        if (listing == null) {
            throw new EbayApiException("eBay GetItem失败：未返回刊登" + itemId);
        }
        return listing;
    }

    /**
     * 结束刊登（EndItem）。刊登早已结束时返回 false，不算失败。
     * 只用于不是系统 offer 发布的刊登；系统刊登要走 Inventory API 的 withdraw，否则 offer 状态会对不上。
     */
    public boolean endItem(String itemId) {
        String payload = """
                <?xml version="1.0" encoding="utf-8"?>
                <EndItemRequest xmlns="urn:ebay:apis:eBLBaseComponents">
                  <ItemID>%s</ItemID>
                  <EndingReason>NotAvailable</EndingReason>
                </EndItemRequest>
                """.formatted(escapeXml(itemId));
        try {
            call("EndItem", payload);
            return true;
        } catch (EbayApiException e) {
            // 1047：刊登已结束
            if (e.getMessage() != null && e.getMessage().contains("：1047 ")) {
                return false;
            }
            throw e;
        }
    }

    /** EndItems 单次最多结束 10 条刊登。 */
    public static final int END_ITEMS_LIMIT = 10;

    /** 批量下架中单条刊登的结果：ended=true 本次结束；alreadyEnded=true 早已结束；都为 false 时看 error。 */
    public record EndItemResult(String itemId, boolean ended, boolean alreadyEnded, String error) {
    }

    /**
     * 批量结束刊登（EndItems，一次最多 10 条，只算一次调用）。返回顺序与入参一致。
     * 部分失败不抛异常，逐条给出结果；整次调用失败（网络、限流、鉴权等）抛出 {@link EbayApiException}。
     */
    public List<EndItemResult> endItems(List<String> itemIds) {
        if (itemIds == null || itemIds.isEmpty()) {
            return List.of();
        }
        if (itemIds.size() > END_ITEMS_LIMIT) {
            throw new IllegalArgumentException("EndItems单次最多" + END_ITEMS_LIMIT + "条");
        }
        StringBuilder containers = new StringBuilder();
        for (int i = 0; i < itemIds.size(); i++) {
            containers.append("  <EndItemRequestContainer>\n")
                    .append("    <MessageID>").append(i).append("</MessageID>\n")
                    .append("    <ItemID>").append(escapeXml(itemIds.get(i))).append("</ItemID>\n")
                    .append("    <EndingReason>NotAvailable</EndingReason>\n")
                    .append("  </EndItemRequestContainer>\n");
        }
        String payload = """
                <?xml version="1.0" encoding="utf-8"?>
                <EndItemsRequest xmlns="urn:ebay:apis:eBLBaseComponents">
                %s</EndItemsRequest>
                """.formatted(containers);
        Document document = call("EndItems", payload, false);
        Map<Integer, Element> byMessage = new java.util.HashMap<>();
        for (Element container : children(document.getDocumentElement(), "EndItemResponseContainer")) {
            Integer index = parseIndex(text(container, "CorrelationID"));
            if (index != null) {
                byMessage.put(index, container);
            }
        }
        String ack = text(document.getDocumentElement(), "Ack");
        if (byMessage.isEmpty() && !SUCCESS_ACKS.contains(ack)) {
            throw new EbayApiException("eBay EndItems失败：" + firstError(document));
        }
        List<EndItemResult> results = new ArrayList<>();
        for (int i = 0; i < itemIds.size(); i++) {
            Element container = byMessage.get(i);
            String itemId = itemIds.get(i);
            if (container == null) {
                results.add(new EndItemResult(itemId, false, false, "eBay未返回结果"));
                continue;
            }
            String error = errorOf(container);
            if (error == null) {
                results.add(new EndItemResult(itemId, true, false, null));
            } else if (error.startsWith("1047 ")) {
                results.add(new EndItemResult(itemId, false, true, null));
            } else {
                results.add(new EndItemResult(itemId, false, false, error));
            }
        }
        return results;
    }

    private static Integer parseIndex(String value) {
        try {
            return value == null ? null : Integer.valueOf(value.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 容器里第一条 Error 级别的错误（「错误码 描述」），没有时返回 null。 */
    private static String errorOf(Element container) {
        for (Element error : children(container, "Errors")) {
            if (!"Error".equals(text(error, "SeverityCode"))) {
                continue;
            }
            String code = text(error, "ErrorCode");
            String message = text(error, "ShortMessage");
            if (message == null) {
                message = text(error, "LongMessage");
            }
            return (code == null ? "" : code + " ") + (message == null ? "" : message);
        }
        return null;
    }

    /** 重新上架已结束的一口价刊登（RelistFixedPriceItem），返回新刊登号。 */
    public String relistFixedPriceItem(String itemId) {
        String payload = """
                <?xml version="1.0" encoding="utf-8"?>
                <RelistFixedPriceItemRequest xmlns="urn:ebay:apis:eBLBaseComponents">
                  <Item>
                    <ItemID>%s</ItemID>
                  </Item>
                </RelistFixedPriceItemRequest>
                """.formatted(escapeXml(itemId));
        String newItemId = text(call("RelistFixedPriceItem", payload).getDocumentElement(), "ItemID");
        if (newItemId == null) {
            throw new EbayApiException("eBay RelistFixedPriceItem失败：未返回新刊登号");
        }
        return newItemId;
    }

    private static SellerListing parseListing(Element item) {
        String itemId = text(item, "ItemID");
        if (itemId == null) {
            return null;
        }
        List<ListingVariation> variations = new ArrayList<>();
        for (Element variation : children(firstElement(item, "Variations"), "Variation")) {
            String size = null;
            for (Element nameValue : children(firstElement(variation, "VariationSpecifics"), "NameValueList")) {
                String value = text(nameValue, "Value");
                if (value != null) {
                    size = value;
                    break;
                }
            }
            variations.add(new ListingVariation(text(variation, "SKU"), size, decimal(text(variation, "StartPrice")),
                    parseInt(text(variation, "Quantity")), parseInt(text(variation, "SellingStatus/QuantitySold"))));
        }
        if (variations.isEmpty()) {
            String price = text(item, "StartPrice");
            if (price == null) {
                price = text(item, "SellingStatus/CurrentPrice");
            }
            variations.add(new ListingVariation(text(item, "SKU"), null, decimal(price),
                    parseInt(text(item, "Quantity")), parseInt(text(item, "SellingStatus/QuantitySold"))));
        }
        return new SellerListing(itemId, text(item, "Title"), text(item, "SKU"),
                text(item, "SellingStatus/ListingStatus"),
                instant(text(item, "ListingDetails/StartTime")), instant(text(item, "ListingDetails/EndTime")),
                text(item, "TimeLeft"), parseInt(text(item, "WatchCount")),
                text(item, "PrimaryCategory/CategoryName"), text(item, "ListingDetails/ViewItemURL"),
                text(item, "ListingType"), text(item, "RelistParentID"),
                text(item, "ListingDetails/RelistedItemID"), text(item, "ListingDetails/EndingReason"),
                text(item, "Country"), List.copyOf(variations));
    }

    private static java.math.BigDecimal decimal(String value) {
        if (value == null) {
            return null;
        }
        try {
            return new java.math.BigDecimal(value.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Instant instant(String value) {
        try {
            return value == null ? null : Instant.parse(value);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** GetOrders 按 OrderID 查询时单次最多携带的订单数。 */
    public static final int ORDER_ID_BATCH = 20;

    /** 按订单编号批量查询卖家订单（含明细与已有追踪号码）；单次不超过 {@link #ORDER_ID_BATCH} 个。 */
    public List<Element> getOrdersByIds(List<String> orderIds) {
        if (orderIds == null || orderIds.isEmpty()) {
            return List.of();
        }
        if (orderIds.size() > ORDER_ID_BATCH) {
            throw new IllegalArgumentException("单次最多查询" + ORDER_ID_BATCH + "个订单");
        }
        StringBuilder ids = new StringBuilder();
        for (String orderId : orderIds) {
            ids.append("    <OrderID>").append(escapeXml(orderId)).append("</OrderID>\n");
        }
        String payload = """
                <?xml version="1.0" encoding="utf-8"?>
                <GetOrdersRequest xmlns="urn:ebay:apis:eBLBaseComponents">
                  <OrderIDArray>
                %s  </OrderIDArray>
                  <OrderRole>Seller</OrderRole>
                  <DetailLevel>ReturnAll</DetailLevel>
                </GetOrdersRequest>
                """.formatted(ids);
        Document document = call("GetOrders", payload);
        return children(firstElement(document.getDocumentElement(), "OrderArray"), "Order");
    }

    public record ShipmentTracking(String trackingNumber, String carrier) {
    }

    /**
     * 给整个订单添加追踪号码并标记为已发货（CompleteSale，只传 OrderID 时作用于订单内全部物品）。
     * 与卖家中心「添加或编辑追踪号码」弹窗效果一致，eBay 会把追踪详情同步给买家。
     */
    public void addTracking(String orderId, List<ShipmentTracking> trackings) {
        if (orderId == null || orderId.isBlank() || trackings == null || trackings.isEmpty()) {
            throw new IllegalArgumentException("订单编号和追踪号码不能为空");
        }
        StringBuilder details = new StringBuilder();
        for (ShipmentTracking tracking : trackings) {
            details.append("""
                        <ShipmentTrackingDetails>
                          <ShipmentTrackingNumber>%s</ShipmentTrackingNumber>
                          <ShippingCarrierUsed>%s</ShippingCarrierUsed>
                        </ShipmentTrackingDetails>
                    """.formatted(escapeXml(tracking.trackingNumber()), escapeXml(tracking.carrier())));
        }
        String payload = """
                <?xml version="1.0" encoding="utf-8"?>
                <CompleteSaleRequest xmlns="urn:ebay:apis:eBLBaseComponents">
                  <OrderID>%s</OrderID>
                  <Shipped>true</Shipped>
                  <Shipment>
                %s  </Shipment>
                </CompleteSaleRequest>
                """.formatted(escapeXml(orderId), details);
        call("CompleteSale", payload);
    }

    private static String escapeXml(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&apos;");
    }

    /** 卖家已给买家留下信用评价的 OrderLineItemID 集合。 */
    public Set<String> getFeedbackLeftLineItemIds() {
        Set<String> lineItemIds = new HashSet<>();
        for (int page = 1; page <= MAX_FEEDBACK_PAGES; page++) {
            String payload = """
                    <?xml version="1.0" encoding="utf-8"?>
                    <GetFeedbackRequest xmlns="urn:ebay:apis:eBLBaseComponents">
                      <FeedbackType>FeedbackLeft</FeedbackType>
                      <DetailLevel>ReturnAll</DetailLevel>
                      <Pagination>
                        <EntriesPerPage>%d</EntriesPerPage>
                        <PageNumber>%d</PageNumber>
                      </Pagination>
                    </GetFeedbackRequest>
                    """.formatted(FEEDBACK_PAGE_SIZE, page);
            Document document = call("GetFeedback", payload);
            NodeList details = document.getElementsByTagNameNS("*", "FeedbackDetail");
            for (int i = 0; i < details.getLength(); i++) {
                Element detail = (Element) details.item(i);
                String lineItemId = text(detail, "OrderLineItemID");
                if (lineItemId == null) {
                    String itemId = text(detail, "ItemID");
                    String transactionId = text(detail, "TransactionID");
                    if (itemId != null && transactionId != null) {
                        lineItemId = itemId + "-" + transactionId;
                    }
                }
                if (lineItemId != null) {
                    lineItemIds.add(lineItemId);
                }
            }
            int totalPages = parseInt(text(document.getDocumentElement(),
                    "PaginationResult/TotalNumberOfPages"));
            if (details.getLength() < FEEDBACK_PAGE_SIZE || page >= totalPages) {
                break;
            }
        }
        return lineItemIds;
    }

    // ==================== 买家提问（Ask Seller a Question） ====================

    /** 消息相关的 Trading 调用名，用于单独统计和限额。 */
    public static final Set<String> MESSAGE_CALLS = Set.of(
            "GetMemberMessages", "AddMemberMessageRTQ", "SetNotificationPreferences", "GetNotificationPreferences");
    public static final String ASK_SELLER_QUESTION = "AskSellerQuestion";
    private static final int MEMBER_MESSAGES_PAGE_SIZE = 100;
    /** AddMemberMessageRTQ 的 Body 上限。 */
    public static final int MAX_REPLY_LENGTH = 2000;

    public record MemberQuestion(String messageId, String messageType, String questionType, String itemId,
                                 String itemTitle, String senderId, String subject, String body,
                                 String status, Instant createdAt) {
    }

    public record MemberQuestionPage(List<MemberQuestion> questions, int totalPages) {
    }

    /** 解析 GetMemberMessagesResponse（含 AskSellerQuestion 推送的 SOAP Body）里的 MemberMessageExchange。 */
    public static List<MemberQuestion> parseMemberQuestions(Element response) {
        List<MemberQuestion> questions = new ArrayList<>();
        for (Element exchange : children(firstElement(response, "MemberMessage"), "MemberMessageExchange")) {
            Element question = firstElement(exchange, "Question");
            String messageId = text(question, "MessageID");
            if (messageId == null) {
                continue;
            }
            Instant createdAt = null;
            String creation = text(exchange, "CreationDate");
            if (creation != null) {
                try {
                    createdAt = Instant.parse(creation);
                } catch (RuntimeException ignored) {
                    // 时间格式异常不影响处理
                }
            }
            questions.add(new MemberQuestion(messageId, text(question, "MessageType"), text(question, "QuestionType"),
                    text(exchange, "Item/ItemID"), text(exchange, "Item/Title"), text(question, "SenderID"),
                    text(question, "Subject"), text(question, "Body"), text(exchange, "MessageStatus"), createdAt));
        }
        return questions;
    }

    /** 按创建时间拉取一页未回复的买家消息（MailMessageType=All，由调用方按 MessageType 过滤）。 */
    public MemberQuestionPage getUnansweredMessages(Instant from, Instant to, int pageNumber) {
        String payload = """
                <?xml version="1.0" encoding="utf-8"?>
                <GetMemberMessagesRequest xmlns="urn:ebay:apis:eBLBaseComponents">
                  <MailMessageType>All</MailMessageType>
                  <MessageStatus>Unanswered</MessageStatus>
                  <StartCreationTime>%s</StartCreationTime>
                  <EndCreationTime>%s</EndCreationTime>
                  <Pagination>
                    <EntriesPerPage>%d</EntriesPerPage>
                    <PageNumber>%d</PageNumber>
                  </Pagination>
                </GetMemberMessagesRequest>
                """.formatted(from.truncatedTo(ChronoUnit.SECONDS), to.truncatedTo(ChronoUnit.SECONDS),
                MEMBER_MESSAGES_PAGE_SIZE, pageNumber);
        Element root = call("GetMemberMessages", payload).getDocumentElement();
        return new MemberQuestionPage(parseMemberQuestions(root),
                parseInt(text(root, "PaginationResult/TotalNumberOfPages")));
    }

    /** 回复买家提问（AddMemberMessageRTQ），不公开展示在刊登页。 */
    public void answerQuestion(String itemId, String parentMessageId, String recipientId, String body) {
        if (parentMessageId == null || parentMessageId.isBlank() || recipientId == null || recipientId.isBlank()) {
            throw new IllegalArgumentException("回复买家提问需要原消息ID和买家ID");
        }
        if (body == null || body.isBlank() || body.length() > MAX_REPLY_LENGTH) {
            throw new IllegalArgumentException("回复内容不能为空且不超过" + MAX_REPLY_LENGTH + "字符");
        }
        String item = itemId == null || itemId.isBlank()
                ? "" : "  <ItemID>" + escapeXml(itemId) + "</ItemID>\n";
        String payload = """
                <?xml version="1.0" encoding="utf-8"?>
                <AddMemberMessageRTQRequest xmlns="urn:ebay:apis:eBLBaseComponents">
                %s  <MemberMessage>
                    <Body>%s</Body>
                    <DisplayToPublic>false</DisplayToPublic>
                    <ParentMessageID>%s</ParentMessageID>
                    <RecipientID>%s</RecipientID>
                  </MemberMessage>
                </AddMemberMessageRTQRequest>
                """.formatted(item, escapeXml(body), escapeXml(parentMessageId), escapeXml(recipientId));
        call("AddMemberMessageRTQ", payload);
    }

    /**
     * 订阅 AskSellerQuestion 推送：设置应用级推送地址并为当前授权卖家开启该事件。
     * 注意 ApplicationURL 是应用级配置，会覆盖原有的 Platform Notifications 地址。
     */
    public void subscribeAskSellerQuestion(String deliveryUrl) {
        HttpUrl url = HttpUrl.parse(deliveryUrl == null ? "" : deliveryUrl);
        if (url == null || !"https".equals(url.scheme())) {
            throw new IllegalArgumentException("推送地址必须是 HTTPS");
        }
        String payload = """
                <?xml version="1.0" encoding="utf-8"?>
                <SetNotificationPreferencesRequest xmlns="urn:ebay:apis:eBLBaseComponents">
                  <ApplicationDeliveryPreferences>
                    <ApplicationEnable>Enable</ApplicationEnable>
                    <ApplicationURL>%s</ApplicationURL>
                    <DeviceType>Platform</DeviceType>
                  </ApplicationDeliveryPreferences>
                  <UserDeliveryPreferenceArray>
                    <NotificationEnable>
                      <EventType>AskSellerQuestion</EventType>
                      <EventEnable>Enable</EventEnable>
                    </NotificationEnable>
                  </UserDeliveryPreferenceArray>
                </SetNotificationPreferencesRequest>
                """.formatted(escapeXml(url.toString()));
        // 不传 PayloadVersion：eBay 拒绝 1423（12208），省略时按本次调用的 API 版本推送
        call("SetNotificationPreferences", payload);
    }

    /** 当前推送配置：level = Application（推送地址）或 User（已订阅事件），返回 name -> value 的扁平结果。 */
    public Map<String, String> getNotificationPreferences(String level) {
        if (!"Application".equals(level) && !"User".equals(level)) {
            throw new IllegalArgumentException("level 只能是 Application 或 User");
        }
        Element root = call("GetNotificationPreferences", """
                <?xml version="1.0" encoding="utf-8"?>
                <GetNotificationPreferencesRequest xmlns="urn:ebay:apis:eBLBaseComponents">
                  <PreferenceLevel>%s</PreferenceLevel>
                </GetNotificationPreferencesRequest>
                """.formatted(level)).getDocumentElement();
        Map<String, String> result = new LinkedHashMap<>();
        Element app = firstElement(root, "ApplicationDeliveryPreferences");
        if (app != null) {
            for (String field : List.of("ApplicationEnable", "ApplicationURL", "DeviceType", "PayloadVersion")) {
                result.put(field, text(app, field));
            }
        }
        for (Element enable : children(firstElement(root, "UserDeliveryPreferenceArray"), "NotificationEnable")) {
            String event = text(enable, "EventType");
            if (event != null) {
                result.put("event." + event, text(enable, "EventEnable"));
            }
        }
        return result;
    }

    /** 运送服务代码 -> 展示名称，例如 ExpressInternationalShipping_2 -> Express International Shipping。 */
    public Map<String, String> getShippingServiceDescriptions() {
        Document document = call("GeteBayDetails", """
                <?xml version="1.0" encoding="utf-8"?>
                <GeteBayDetailsRequest xmlns="urn:ebay:apis:eBLBaseComponents">
                  <DetailName>ShippingServiceDetails</DetailName>
                </GeteBayDetailsRequest>
                """);
        Map<String, String> descriptions = new LinkedHashMap<>();
        NodeList details = document.getElementsByTagNameNS("*", "ShippingServiceDetails");
        for (int i = 0; i < details.getLength(); i++) {
            Element detail = (Element) details.item(i);
            String code = text(detail, "ShippingService");
            String description = text(detail, "Description");
            if (code != null && description != null) {
                descriptions.putIfAbsent(code, description);
            }
        }
        return descriptions;
    }

    private Document call(String callName, String payload) {
        return call(callName, payload, true);
    }

    /**
     * requireSuccess=false 时 Ack 为 Failure/PartialFailure 也返回响应，由调用方逐条解析。
     * 额度用完(518)时不论 requireSuccess 都抛 {@link EbayQuotaExceededException}，并暂停后续所有 Trading 调用。
     */
    private Document call(String callName, String payload, boolean requireSuccess) {
        quotaGuard.checkAvailable(callName);
        for (int attempt = 1; ; attempt++) {
            Request request = new Request.Builder()
                    .url(endpoint)
                    .header("Accept", "text/xml")
                    .header("X-EBAY-API-CALL-NAME", callName)
                    .header("X-EBAY-API-COMPATIBILITY-LEVEL", COMPATIBILITY_LEVEL)
                    .header("X-EBAY-API-SITEID", "0")
                    .header("X-EBAY-API-IAF-TOKEN", oauthService.getValidAccessToken())
                    .post(RequestBody.create(XML_MEDIA_TYPE, payload))
                    .build();
            quotaGuard.recordRequest(callName);
            try (Response response = httpClient.newCall(request).execute()) {
                ResponseBody body = response.body();
                String responseText = body == null ? "" : body.string();
                if (response.code() >= 500 && attempt < MAX_ATTEMPTS) {
                    quotaGuard.recordFailure(callName);
                    sleep(attempt);
                    continue;
                }
                if (!response.isSuccessful()) {
                    quotaGuard.recordFailure(callName);
                    throw new EbayApiException("eBay " + callName + "失败(HTTP " + response.code() + ")");
                }
                Document document = parseXml(responseText, callName);
                if (hasErrorCode(document, EbayTradingQuotaGuard.QUOTA_ERROR_CODE)) {
                    quotaGuard.recordFailure(callName);
                    throw quotaGuard.tripped(callName);
                }
                String ack = text(document.getDocumentElement(), "Ack");
                if (!SUCCESS_ACKS.contains(ack)) {
                    quotaGuard.recordFailure(callName);
                    if (requireSuccess) {
                        throw new EbayApiException("eBay " + callName + "失败：" + firstError(document));
                    }
                }
                return document;
            } catch (IOException e) {
                quotaGuard.recordFailure(callName);
                if (attempt < MAX_ATTEMPTS) {
                    sleep(attempt);
                    continue;
                }
                throw new EbayApiException("eBay " + callName + "失败：网络异常", e);
            }
        }
    }

    /** 响应里是否有指定错误码的 Error（Warning 不算）。 */
    private static boolean hasErrorCode(Document document, String code) {
        NodeList errors = document.getElementsByTagNameNS("*", "Errors");
        for (int i = 0; i < errors.getLength(); i++) {
            Element error = (Element) errors.item(i);
            if ("Error".equals(text(error, "SeverityCode")) && code.equals(text(error, "ErrorCode"))) {
                return true;
            }
        }
        return false;
    }

    private void sleep(int attempt) {
        try {
            Thread.sleep(1000L * attempt);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new EbayApiException("eBay Trading API retry interrupted", e);
        }
    }

    private String firstError(Document document) {
        NodeList errors = document.getElementsByTagNameNS("*", "Errors");
        for (int i = 0; i < errors.getLength(); i++) {
            Element error = (Element) errors.item(i);
            if (!"Error".equals(text(error, "SeverityCode"))) {
                continue;
            }
            String code = text(error, "ErrorCode");
            String message = text(error, "ShortMessage");
            if (message == null) {
                message = text(error, "LongMessage");
            }
            String summary = (code == null ? "" : code + " ") + (message == null ? "" : message);
            return summary.length() <= 200 ? summary : summary.substring(0, 200);
        }
        return "未知错误";
    }

    private Document parseXml(String xml, String callName) {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            factory.setXIncludeAware(false);
            factory.setExpandEntityReferences(false);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            var builder = factory.newDocumentBuilder();
            builder.setErrorHandler(new DefaultHandler() {
                @Override
                public void error(SAXParseException e) throws SAXException {
                    throw e;
                }

                @Override
                public void fatalError(SAXParseException e) throws SAXException {
                    throw e;
                }
            });
            return builder.parse(new InputSource(new StringReader(xml)));
        } catch (ParserConfigurationException | SAXException | IOException e) {
            throw new EbayApiException("eBay " + callName + "失败：响应格式异常", e);
        }
    }

    // ==================== XML 路径工具（按 localName 逐级查找直接子元素） ====================

    public static Element firstElement(Element parent, String path) {
        if (parent == null || path == null) {
            return null;
        }
        Element current = parent;
        for (String segment : path.split("/")) {
            Element next = null;
            for (Node node = current.getFirstChild(); node != null; node = node.getNextSibling()) {
                if (node instanceof Element element && segment.equals(element.getLocalName())) {
                    next = element;
                    break;
                }
            }
            if (next == null) {
                return null;
            }
            current = next;
        }
        return current;
    }

    public static List<Element> children(Element parent, String localName) {
        List<Element> result = new ArrayList<>();
        if (parent == null) {
            return result;
        }
        for (Node node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (node instanceof Element element && localName.equals(element.getLocalName())) {
                result.add(element);
            }
        }
        return result;
    }

    /** 路径下第一个元素的去空白文本，不存在或为空时返回 null。 */
    public static String text(Element parent, String path) {
        Element element = firstElement(parent, path);
        if (element == null) {
            return null;
        }
        String value = element.getTextContent();
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static int parseInt(String value) {
        if (value == null) {
            return 0;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
