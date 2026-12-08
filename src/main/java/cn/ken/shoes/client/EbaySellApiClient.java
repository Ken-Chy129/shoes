package cn.ken.shoes.client;

import cn.ken.shoes.config.EbayProperties;
import cn.ken.shoes.service.EbayOAuthService;
import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONException;
import com.alibaba.fastjson.JSONObject;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

@Slf4j
@Component
public class EbaySellApiClient {

    private static final MediaType JSON_MEDIA_TYPE = MediaType.get("application/json; charset=utf-8");
    private static final RequestBody EMPTY_JSON_BODY = RequestBody.create(JSON_MEDIA_TYPE, new byte[0]);
    /** 只读请求遇到 eBay 偶发 5xx（多为 25001 内部错误）时的最大尝试次数。 */
    private static final int MAX_READ_ATTEMPTS = 4;
    private static final long READ_RETRY_BASE_DELAY_MS = 1000L;

    private final EbayOAuthService oauthService;
    private final OkHttpClient httpClient;
    private final HttpUrl inventoryBaseUrl;
    private final HttpUrl accountBaseUrl;

    @Autowired
    public EbaySellApiClient(EbayProperties properties, EbayOAuthService oauthService) {
        this(
                properties,
                oauthService,
                new OkHttpClient.Builder()
                        .connectTimeout(30, TimeUnit.SECONDS)
                        .readTimeout(30, TimeUnit.SECONDS)
                        .writeTimeout(30, TimeUnit.SECONDS)
                        .build(),
                properties.getInventoryApiEndpoint(),
                properties.getAccountApiEndpoint());
    }

    EbaySellApiClient(EbayProperties properties, EbayOAuthService oauthService,
                      OkHttpClient httpClient, String inventoryBaseUrl, String accountBaseUrl) {
        this.oauthService = oauthService;
        this.httpClient = httpClient;
        this.inventoryBaseUrl = requireHttpUrl(inventoryBaseUrl);
        this.accountBaseUrl = requireHttpUrl(accountBaseUrl);
    }

    public void createOrReplaceInventoryItem(String sku, JSONObject payload, String contentLanguage) {
        HttpUrl url = inventoryUrl("inventory_item").newBuilder()
                .addPathSegment(requireValue(sku, "sku"))
                .build();
        Request request = request(url, contentLanguage)
                .put(jsonBody(payload))
                .build();
        execute(request, Set.of(200, 204));
    }

    public String createOffer(JSONObject payload, String contentLanguage) {
        Request request = request(inventoryUrl("offer"), contentLanguage)
                .post(jsonBody(payload))
                .build();
        JSONObject response = execute(request, Set.of(200, 201));
        return requiredResponseField(response, "offerId");
    }

    public void createOrReplaceInventoryItemGroup(String inventoryItemGroupKey,
                                                   JSONObject payload,
                                                   String contentLanguage) {
        HttpUrl url = inventoryUrl("inventory_item_group").newBuilder()
                .addPathSegment(requireValue(inventoryItemGroupKey, "inventoryItemGroupKey"))
                .build();
        Request request = request(url, contentLanguage)
                .put(jsonBody(payload))
                .build();
        execute(request, Set.of(200, 204));
    }

    public Optional<JSONObject> getInventoryItemGroup(String inventoryItemGroupKey) {
        HttpUrl url = inventoryUrl("inventory_item_group").newBuilder()
                .addPathSegment(requireValue(inventoryItemGroupKey, "inventoryItemGroupKey"))
                .build();
        Request request = request(url, null).get().build();
        return Optional.ofNullable(execute(request, Set.of(200), true));
    }

    /**
     * 删除商品组本身，组内的库存项与 offer 全部保留。
     * eBay 侧偶发会把某个组的服务端状态弄坏，之后整组发布只回 25001，
     * 删掉再用同一个 key 重建即可恢复。组不存在时按已删除处理。
     */
    public void deleteInventoryItemGroup(String inventoryItemGroupKey) {
        HttpUrl url = inventoryUrl("inventory_item_group").newBuilder()
                .addPathSegment(requireValue(inventoryItemGroupKey, "inventoryItemGroupKey"))
                .build();
        Request request = request(url, null).delete().build();
        execute(request, Set.of(200, 204), true);
    }

    /** 读取单个库存项；SKU 不存在时返回空。 */
    public Optional<JSONObject> getInventoryItem(String sku) {
        HttpUrl url = inventoryUrl("inventory_item").newBuilder()
                .addPathSegment(requireValue(sku, "sku"))
                .build();
        Request request = request(url, null).get().build();
        return Optional.ofNullable(execute(request, Set.of(200), true));
    }

    /**
     * 将一个库存项的可售数量改为指定值，同时保留 eBay 已保存的商品资料。
     * Inventory Item 的 PUT 是整对象替换，不能只发送 quantity。
     *
     * @return 修改前的库存数量
     */
    public int updateInventoryItemQuantity(String sku, int quantity, String contentLanguage) {
        if (quantity < 0) {
            throw new IllegalArgumentException("inventory quantity cannot be negative");
        }
        JSONObject current = getInventoryItem(sku)
                .orElseThrow(() -> new EbayApiException("eBay inventory item does not exist: " + sku));
        JSONObject payload = new JSONObject(true);
        for (String field : List.of("condition", "conditionDescription", "product")) {
            if (current.containsKey(field)) {
                payload.put(field, current.get(field));
            }
        }
        if (current.containsKey("packageWeightAndSize")) {
            JSONObject sanitized = sanitizePackageWeightAndSize(current.getJSONObject("packageWeightAndSize"));
            if (sanitized != null) {
                payload.put("packageWeightAndSize", sanitized);
            }
        }
        JSONObject availability = current.getJSONObject("availability");
        if (availability == null) {
            availability = new JSONObject(true);
        } else {
            availability = JSONObject.parseObject(availability.toJSONString());
        }
        payload.put("availability", availability);
        JSONObject shipAvailability = availability.getJSONObject("shipToLocationAvailability");
        if (shipAvailability == null) {
            shipAvailability = new JSONObject(true);
            availability.put("shipToLocationAvailability", shipAvailability);
        }
        int previousQuantity = shipAvailability.getIntValue("quantity");
        shipAvailability.put("quantity", quantity);
        createOrReplaceInventoryItem(sku, payload, contentLanguage);
        return previousQuantity;
    }

    /**
     * eBay GET inventory_item 偶发返回 weight.value=0.0 的历史数据，PUT 原样回写会被 25709 拒绝。
     * 这里清洗掉无效重量；若移除后已无有效包裹信息（weight/dimensions/packageType 均为空），则整块省略。
     */
    private static JSONObject sanitizePackageWeightAndSize(JSONObject raw) {
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        JSONObject copy = JSONObject.parseObject(raw.toJSONString());
        JSONObject weight = copy.getJSONObject("weight");
        if (weight != null) {
            BigDecimal value = null;
            try {
                value = weight.getBigDecimal("value");
            } catch (RuntimeException ignored) {
                value = null;
            }
            if (value == null || value.compareTo(BigDecimal.ZERO) <= 0) {
                copy.remove("weight");
            }
        }
        boolean hasWeight = copy.getJSONObject("weight") != null;
        boolean hasDimensions = copy.getJSONObject("dimensions") != null;
        boolean hasPackageType = hasText(copy.getString("packageType"));
        if (!hasWeight && !hasDimensions && !hasPackageType) {
            return null;
        }
        return copy;
    }

    public String publishOffer(String offerId) {
        HttpUrl url = inventoryUrl("offer").newBuilder()
                .addPathSegment(requireValue(offerId, "offerId"))
                .addPathSegment("publish")
                .build();
        Request request = request(url, null)
                .post(EMPTY_JSON_BODY)
                .build();
        JSONObject response = execute(request, Set.of(200));
        return requiredResponseField(response, "listingId");
    }

    public String publishOfferByInventoryItemGroup(String inventoryItemGroupKey,
                                                   String marketplaceId) {
        JSONObject payload = new JSONObject(true);
        payload.put("inventoryItemGroupKey",
                requireValue(inventoryItemGroupKey, "inventoryItemGroupKey"));
        payload.put("marketplaceId", requireValue(marketplaceId, "marketplaceId"));
        Request request = request(inventoryUrl("offer").newBuilder()
                .addPathSegment("publish_by_inventory_item_group")
                .build(), null)
                .post(jsonBody(payload))
                .build();
        JSONObject response = execute(request, Set.of(200));
        return requiredResponseField(response, "listingId");
    }

    /**
     * 结束整个多尺码 listing（保留 offer 与库存数据，之后可整组重新发布）。
     *
     * <p>和 {@link #withdrawOffer(String)} 不同，这里不把任何错误当作「已下架」：
     * 调用方会据此把映射标记为 ended 并停止改价，误判会让仍在线的 listing 脱离管理。
     * 下架是幂等的，5xx 按只读请求一样退避重试。
     */
    public void withdrawOfferByInventoryItemGroup(String inventoryItemGroupKey,
                                                  String marketplaceId) {
        JSONObject payload = new JSONObject(true);
        payload.put("inventoryItemGroupKey",
                requireValue(inventoryItemGroupKey, "inventoryItemGroupKey"));
        payload.put("marketplaceId", requireValue(marketplaceId, "marketplaceId"));
        Request request = request(inventoryUrl("offer").newBuilder()
                .addPathSegment("withdraw_by_inventory_item_group")
                .build(), null)
                .post(jsonBody(payload))
                .build();
        execute(request, Set.of(200, 204), false, Set.of(), true);
    }

    public void createInventoryLocation(String merchantLocationKey, JSONObject payload) {
        HttpUrl url = inventoryUrl("location").newBuilder()
                .addPathSegment(requireValue(merchantLocationKey, "merchantLocationKey"))
                .build();
        Request request = request(url, null)
                .post(jsonBody(payload))
                .build();
        execute(request, Set.of(204));
    }

    public JSONObject getInventoryLocations() {
        return get(inventoryUrl("location"));
    }

    /**
     * Returns all active offers for the configured marketplace. The Inventory API
     * is paginated, so callers do not need to know the eBay page size.
     */
    /**
     * 读取这些 SKU 下仍在售的 offer。
     *
     * <p>eBay 的 {@code GET /offer} 必须带 SKU：只按站点和 listing_status
     * 过滤会被拒绝（错误码 25707），因此枚举在架商品只能逐个 SKU 查询。
     * 单个 SKU 查询失败不会中断整批，保证一个坏 SKU 不影响其余商品。
     */
    public List<JSONObject> getActiveOffersBySkus(Collection<String> skus) {
        List<JSONObject> offers = new ArrayList<>();
        for (String sku : skus == null ? List.<String>of() : skus) {
            if (sku == null || sku.isBlank()) {
                continue;
            }
            for (JSONObject offer : getOffersBySku(sku)) {
                if (isActiveOffer(offer)) {
                    offers.add(offer);
                }
            }
        }
        return List.copyOf(offers);
    }

    /**
     * 判断 offer 是否仍占用一个在售 listing。已结束或从未发布的返回 false。
     */
    public boolean isActiveOffer(JSONObject offer) {
        if (offer == null) {
            return false;
        }
        JSONObject listing = offer.getJSONObject("listing");
        String listingStatus = listing == null ? null : listing.getString("listingStatus");
        if (listingStatus != null) {
            return "ACTIVE".equalsIgnoreCase(listingStatus)
                    || "OUT_OF_STOCK".equalsIgnoreCase(listingStatus);
        }
        return "PUBLISHED".equalsIgnoreCase(offer.getString("status"));
    }

    /**
     * Returns every offer associated with an inventory SKU, including
     * unpublished offers that can be safely reused instead of recreated.
     */
    public List<JSONObject> getOffersBySku(String sku) {
        return getOffers(builder -> builder
                .addQueryParameter("sku", requireValue(sku, "sku")), true);
    }

    private List<JSONObject> getOffers(Consumer<HttpUrl.Builder> filters,
                                       boolean unavailableOfferMeansEmpty) {
        List<JSONObject> offers = new ArrayList<>();
        int offset = 0;
        int limit = 200;
        while (true) {
            HttpUrl.Builder builder = inventoryUrl("offer").newBuilder();
            filters.accept(builder);
            HttpUrl url = builder
                    .addQueryParameter("limit", String.valueOf(limit))
                    .addQueryParameter("offset", String.valueOf(offset))
                    .build();
            JSONObject page = unavailableOfferMeansEmpty
                    ? execute(request(url, null).get().build(), Set.of(200), false, Set.of("25713"))
                    : get(url);
            if (page == null) {
                break;
            }
            var pageOffers = page.getJSONArray("offers");
            if (pageOffers == null || pageOffers.isEmpty()) {
                break;
            }
            for (int i = 0; i < pageOffers.size(); i++) {
                JSONObject offer = pageOffers.getJSONObject(i);
                if (offer != null) {
                    offers.add(offer);
                }
            }
            Integer total = page.getInteger("total");
            if (total != null ? offers.size() >= total : pageOffers.size() < limit) {
                break;
            }
            offset += pageOffers.size();
        }
        return List.copyOf(offers);
    }

    /**
     * Fetches an offer in its editable representation. This is useful because
     * updateOffer is a replacement request and must preserve the existing policies.
     */
    public JSONObject getOffer(String offerId) {
        HttpUrl url = inventoryUrl("offer").newBuilder()
                .addPathSegment(requireValue(offerId, "offerId"))
                .build();
        return get(url);
    }

    public void updateOffer(String offerId, JSONObject payload, String contentLanguage) {
        HttpUrl url = inventoryUrl("offer").newBuilder()
                .addPathSegment(requireValue(offerId, "offerId"))
                .build();
        Request request = request(url, contentLanguage)
                .put(jsonBody(payload))
                .build();
        execute(request, Set.of(200, 204));
    }

    /**
     * 更新单个 offer（含 UNPUBLISHED 状态）的可售数量，保留其余政策与定价字段。
     */
    public void updateOfferQuantity(String offerId, int quantity, String contentLanguage) {
        if (quantity < 0) {
            throw new IllegalArgumentException("offer quantity cannot be negative");
        }
        updateOfferPriceAndQuantity(offerId, null, null, quantity, contentLanguage);
    }

    /**
     * 更新单个 offer（含 UNPUBLISHED 状态）的价格与/或可售数量，保留其余政策与描述字段。
     * PUT /offer/{offerId} 是整对象替换，因此先读取再去掉只读响应字段（offerId/status/listing）。
     * 若价格与数量均已与目标值一致，则跳过 PUT 写入。
     */
    public void updateOfferPriceAndQuantity(String offerId, BigDecimal price, String currency,
                                            Integer quantity, String contentLanguage) {
        updateOfferPriceAndQuantity(offerId, price, currency, quantity, contentLanguage, null, false);
    }

    /**
     * 更新单个 offer（含 UNPUBLISHED 状态）的价格、可售数量与政策/发货地配置。
     * 当 fallbackPolicies 非空时：
     * - forceOverwritePolicies=false：仅补齐缺失的 fulfillmentPolicyId/paymentPolicyId/returnPolicyId/merchantLocationKey；
     * - forceOverwritePolicies=true：统一刷新为当前区域配置（用于修复失效政策引发的 25007 等报错）。
     * 若价格、数量、政策与发货地均无需改动，则跳过 PUT 写入。
     */
    public void updateOfferPriceAndQuantity(String offerId, BigDecimal price, String currency,
                                            Integer quantity, String contentLanguage,
                                            EbayProperties.ListingSettings fallbackPolicies,
                                            boolean forceOverwritePolicies) {
        if (price == null && quantity == null && fallbackPolicies == null) {
            throw new IllegalArgumentException("price, quantity, or fallbackPolicies is required");
        }
        if (quantity != null && quantity < 0) {
            throw new IllegalArgumentException("offer quantity cannot be negative");
        }
        if (price != null && price.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("offer price must be positive");
        }
        JSONObject current = getOffer(offerId);
        BigDecimal targetPrice = price == null ? null : price.setScale(2, RoundingMode.HALF_UP);
        boolean quantityMatches = quantity == null
                || (current.getInteger("availableQuantity") != null
                && current.getInteger("availableQuantity").intValue() == quantity.intValue());
        boolean priceMatches = targetPrice == null || offerPriceMatches(current, targetPrice, currency);
        JSONObject payload = JSONObject.parseObject(current.toJSONString());
        boolean policiesChanged = applyOfferPolicies(payload, fallbackPolicies, forceOverwritePolicies);
        if (quantityMatches && priceMatches && !policiesChanged) {
            return;
        }
        payload.remove("offerId");
        payload.remove("status");
        payload.remove("listing");
        if (quantity != null) {
            payload.put("availableQuantity", quantity);
        }
        if (targetPrice != null) {
            JSONObject pricing = payload.getJSONObject("pricingSummary");
            if (pricing == null) {
                pricing = new JSONObject(true);
                payload.put("pricingSummary", pricing);
            }
            JSONObject priceObj = pricing.getJSONObject("price");
            String resolvedCurrency = currency != null && !currency.isBlank()
                    ? currency.trim()
                    : (priceObj != null && priceObj.getString("currency") != null
                    ? priceObj.getString("currency") : "USD");
            pricing.put("price", new JSONObject(true)
                    .fluentPut("currency", resolvedCurrency)
                    .fluentPut("value", targetPrice.toPlainString()));
        }
        updateOffer(offerId, payload, contentLanguage);
    }

    private static boolean applyOfferPolicies(JSONObject payload, EbayProperties.ListingSettings fallbackPolicies,
                                              boolean forceOverwrite) {
        if (fallbackPolicies == null) {
            return false;
        }
        boolean changed = false;
        if (hasText(fallbackPolicies.merchantLocationKey())) {
            String curLoc = payload.getString("merchantLocationKey");
            String targetLoc = fallbackPolicies.merchantLocationKey().trim();
            if (!hasText(curLoc) || (forceOverwrite && !targetLoc.equals(curLoc.trim()))) {
                payload.put("merchantLocationKey", targetLoc);
                changed = true;
            }
        }
        JSONObject policies = payload.getJSONObject("listingPolicies");
        boolean policiesCreated = false;
        if (policies == null) {
            policies = new JSONObject(true);
            policiesCreated = true;
        }
        boolean policyFieldChanged = false;
        policyFieldChanged |= applyPolicyField(policies, "fulfillmentPolicyId",
                fallbackPolicies.fulfillmentPolicyId(), forceOverwrite);
        policyFieldChanged |= applyPolicyField(policies, "paymentPolicyId",
                fallbackPolicies.paymentPolicyId(), forceOverwrite);
        policyFieldChanged |= applyPolicyField(policies, "returnPolicyId",
                fallbackPolicies.returnPolicyId(), forceOverwrite);
        if (policyFieldChanged) {
            if (policiesCreated) {
                payload.put("listingPolicies", policies);
            }
            changed = true;
        }
        return changed;
    }

    private static boolean applyPolicyField(JSONObject policies, String key, String target, boolean forceOverwrite) {
        if (!hasText(target)) {
            return false;
        }
        String trimmedTarget = target.trim();
        String current = policies.getString(key);
        if (!hasText(current) || (forceOverwrite && !trimmedTarget.equals(current.trim()))) {
            policies.put(key, trimmedTarget);
            return true;
        }
        return false;
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private static boolean offerPriceMatches(JSONObject offer, BigDecimal targetPrice, String currency) {
        JSONObject pricing = offer.getJSONObject("pricingSummary");
        JSONObject priceObj = pricing == null ? null : pricing.getJSONObject("price");
        if (priceObj == null || priceObj.getString("value") == null) {
            return false;
        }
        try {
            BigDecimal currentPrice = new BigDecimal(priceObj.getString("value").trim());
            if (currentPrice.compareTo(targetPrice) != 0) {
                return false;
            }
            return currency == null || currency.isBlank()
                    || currency.trim().equalsIgnoreCase(priceObj.getString("currency"));
        } catch (NumberFormatException e) {
            return false;
        }
    }

    /** bulkUpdatePriceQuantity 单次请求最多 25 个 offer。 */
    public static final int BULK_PRICE_QUANTITY_LIMIT = 25;

    /**
     * 单个 offer 的价格/库存改动；price 或 availableQuantity 为 null 表示不改该字段。
     * syncInventoryQuantity 为 true 且 availableQuantity 非空时，同时更新库存项的
     * shipToLocationAvailability.quantity（用于整组库存被清零后补库存再发布）。
     */
    public record OfferPriceQuantity(String sku, String offerId, BigDecimal price,
                                     String currency, Integer availableQuantity,
                                     boolean syncInventoryQuantity) {
        public OfferPriceQuantity(String sku, String offerId, BigDecimal price,
                                  String currency, Integer availableQuantity) {
            this(sku, offerId, price, currency, availableQuantity, false);
        }
    }

    /** 单个 offer 的批量改价结果；error 为 null 表示成功。 */
    public record OfferUpdateResult(String sku, String offerId, int statusCode, String error) {
        public boolean success() {
            return error == null;
        }
    }

    /**
     * 按 offerId 直接批量改价格/库存（每次最多 25 个），无需先读取 offer。
     *
     * <p>eBay 对整批返回 200 或 207（部分成功），逐个 offer 的结果在
     * {@code responses[]} 里。写入的是目标绝对值，请求可安全重试，
     * 因此 5xx 会像只读请求一样退避重试。
     */
    public List<OfferUpdateResult> bulkUpdatePriceQuantity(List<OfferPriceQuantity> updates) {
        if (updates == null || updates.isEmpty()) {
            return List.of();
        }
        if (updates.size() > BULK_PRICE_QUANTITY_LIMIT) {
            throw new IllegalArgumentException("bulkUpdatePriceQuantity accepts at most "
                    + BULK_PRICE_QUANTITY_LIMIT + " offers per request");
        }
        JSONArray requests = new JSONArray();
        for (OfferPriceQuantity update : updates) {
            if (update.price() == null && update.availableQuantity() == null) {
                throw new IllegalArgumentException("price or availableQuantity is required");
            }
            JSONObject offer = new JSONObject(true);
            offer.put("offerId", requireValue(update.offerId(), "offerId"));
            if (update.price() != null) {
                offer.put("price", new JSONObject(true)
                        .fluentPut("currency", requireValue(update.currency(), "currency"))
                        .fluentPut("value", update.price().toPlainString()));
            }
            if (update.availableQuantity() != null) {
                offer.put("availableQuantity", update.availableQuantity());
            }
            JSONArray offers = new JSONArray();
            offers.add(offer);
            JSONObject item = new JSONObject(true)
                    .fluentPut("sku", requireValue(update.sku(), "sku"));
            if (update.syncInventoryQuantity() && update.availableQuantity() != null) {
                item.put("shipToLocationAvailability", new JSONObject(true)
                        .fluentPut("quantity", update.availableQuantity()));
            }
            item.put("offers", offers);
            requests.add(item);
        }
        Request request = request(inventoryUrl("bulk_update_price_quantity"), null)
                .post(jsonBody(new JSONObject(true).fluentPut("requests", requests)))
                .build();
        JSONObject response = execute(request, Set.of(200, 207), false, Set.of(), true);
        return bulkUpdateResults(updates, response);
    }

    private List<OfferUpdateResult> bulkUpdateResults(List<OfferPriceQuantity> updates,
                                                      JSONObject response) {
        Map<String, JSONObject> byOfferId = new HashMap<>();
        JSONArray responses = response == null ? null : response.getJSONArray("responses");
        for (int i = 0; responses != null && i < responses.size(); i++) {
            JSONObject item = responses.getJSONObject(i);
            if (item != null && item.getString("offerId") != null) {
                byOfferId.putIfAbsent(item.getString("offerId"), item);
            }
        }
        List<OfferUpdateResult> results = new ArrayList<>(updates.size());
        for (OfferPriceQuantity update : updates) {
            JSONObject item = byOfferId.get(update.offerId());
            if (item == null) {
                results.add(new OfferUpdateResult(update.sku(), update.offerId(), 0,
                        "eBay未返回该offer的处理结果"));
                continue;
            }
            int statusCode = item.getIntValue("statusCode");
            String error = statusCode >= 200 && statusCode < 300
                    ? null : summarizeError(new JSONObject(true)
                    .fluentPut("errors", item.getJSONArray("errors")).toJSONString());
            if (error != null && statusCode > 0) {
                error = "HTTP " + statusCode + ": " + error;
            }
            results.add(new OfferUpdateResult(update.sku(), update.offerId(), statusCode, error));
        }
        return List.copyOf(results);
    }

    /**
     * 分页读取账号下所有库存项的 SKU。
     *
     * <p>eBay 的 {@code GET /offer} 只支持按 SKU 查询，按站点直接列出
     * 全部 offer 会被拒绝（错误码 25707），所以枚举在架商品必须先取
     * 库存项 SKU，再用 {@link #getOffersBySku(String)} 逐个查 offer。
     */
    public List<String> getInventoryItemSkus() {
        List<String> skus = new ArrayList<>();
        int offset = 0;
        int limit = 100;
        while (true) {
            HttpUrl url = inventoryUrl("inventory_item").newBuilder()
                    .addQueryParameter("limit", String.valueOf(limit))
                    .addQueryParameter("offset", String.valueOf(offset))
                    .build();
            JSONObject page = get(url);
            if (page == null) {
                break;
            }
            var items = page.getJSONArray("inventoryItems");
            if (items == null || items.isEmpty()) {
                break;
            }
            for (int i = 0; i < items.size(); i++) {
                JSONObject item = items.getJSONObject(i);
                String sku = item == null ? null : item.getString("sku");
                if (sku != null && !sku.isBlank()) {
                    skus.add(sku);
                }
            }
            Integer total = page.getInteger("total");
            if (total != null ? skus.size() >= total : items.size() < limit) {
                break;
            }
            offset += items.size();
        }
        return List.copyOf(skus);
    }

    /**
     * 结束单个 offer 对应的在架 listing，但保留 offer 与库存数据，
     * 便于之后重新上架。eBay 对已结束或未发布的 offer 返回 25002/25004，
     * 这里视为「已下架」而不是失败。
     */
    public boolean withdrawOffer(String offerId) {
        HttpUrl url = inventoryUrl("offer").newBuilder()
                .addPathSegment(requireValue(offerId, "offerId"))
                .addPathSegment("withdraw")
                .build();
        Request request = request(url, null)
                .post(EMPTY_JSON_BODY)
                .build();
        try {
            execute(request, Set.of(200, 204));
            return true;
        } catch (EbayApiException e) {
            if (isAlreadyWithdrawn(e)) {
                return false;
            }
            throw e;
        }
    }

    /**
     * eBay 在 offer 已经结束或从未发布时返回这些错误码，对下架来说是幂等成功。
     * 25082 表示该变体已不在 listing 上（库存置 0 后被 eBay 移除），同样无需再下架。
     */
    private boolean isAlreadyWithdrawn(EbayApiException error) {
        String message = error.getMessage();
        return message != null && (message.contains("25002:")
                || message.contains("25004:")
                || message.contains("25044:")
                || message.contains("25082:")
                || message.contains("25801:"));
    }

    public JSONObject getFulfillmentPolicies(String marketplaceId) {
        return get(policyUrl("fulfillment_policy", marketplaceId));
    }

    public JSONObject getPaymentPolicies(String marketplaceId) {
        return get(policyUrl("payment_policy", marketplaceId));
    }

    public JSONObject getReturnPolicies(String marketplaceId) {
        return get(policyUrl("return_policy", marketplaceId));
    }

    private JSONObject get(HttpUrl url) {
        Request request = request(url, null).get().build();
        return execute(request, Set.of(200));
    }

    private HttpUrl policyUrl(String resource, String marketplaceId) {
        return accountUrl(resource).newBuilder()
                .addQueryParameter("marketplace_id", requireValue(marketplaceId, "marketplaceId"))
                .build();
    }

    private Request.Builder request(HttpUrl url, String contentLanguage) {
        Request.Builder builder = new Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .header("Authorization", "Bearer " + oauthService.getValidAccessToken());
        if (contentLanguage != null && !contentLanguage.isBlank()) {
            builder.header("Content-Language", contentLanguage);
        }
        return builder;
    }

    private RequestBody jsonBody(JSONObject payload) {
        if (payload == null) {
            throw new IllegalArgumentException("payload is required");
        }
        return RequestBody.create(JSON_MEDIA_TYPE, payload.toJSONString());
    }

    private JSONObject execute(Request request, Set<Integer> expectedStatusCodes) {
        return execute(request, expectedStatusCodes, false);
    }

    private JSONObject execute(Request request, Set<Integer> expectedStatusCodes,
                               boolean nullOnNotFound) {
        return execute(request, expectedStatusCodes, nullOnNotFound, Set.of());
    }

    private JSONObject execute(Request request, Set<Integer> expectedStatusCodes,
                               boolean nullOnNotFound, Set<String> nullOnErrorIds) {
        return execute(request, expectedStatusCodes, nullOnNotFound, nullOnErrorIds,
                "GET".equals(request.method()));
    }

    private JSONObject execute(Request request, Set<Integer> expectedStatusCodes,
                               boolean nullOnNotFound, Set<String> nullOnErrorIds,
                               boolean retryTransient) {
        for (int attempt = 1; ; attempt++) {
            try {
                return executeOnce(request, expectedStatusCodes, nullOnNotFound, nullOnErrorIds);
            } catch (TransientServerError e) {
                if (!retryTransient || attempt >= MAX_READ_ATTEMPTS) {
                    throw e.failure;
                }
                sleepBeforeReadRetry(attempt);
            }
        }
    }

    private void sleepBeforeReadRetry(int attempt) {
        try {
            Thread.sleep(READ_RETRY_BASE_DELAY_MS * attempt);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new EbayApiException("eBay API read retry interrupted", e);
        }
    }

    /** 包装 5xx 失败，只在 execute 内部用来区分可重试的只读请求。 */
    private static final class TransientServerError extends RuntimeException {
        private final EbayApiException failure;

        private TransientServerError(EbayApiException failure) {
            super(failure.getMessage(), null, false, false);
            this.failure = failure;
        }
    }

    private JSONObject executeOnce(Request request, Set<Integer> expectedStatusCodes,
                                   boolean nullOnNotFound, Set<String> nullOnErrorIds) {
        try (Response response = httpClient.newCall(request).execute()) {
            String responseText = responseText(response.body());
            if (response.code() == 404 && (nullOnNotFound
                    || nullOnErrorIds.contains(firstErrorId(responseText)))) {
                return null;
            }
            if (!expectedStatusCodes.contains(response.code())) {
                EbayApiException failure = new EbayApiException("eBay API request failed (HTTP " + response.code()
                        + "): " + summarizeError(responseText));
                if (response.code() >= 500) {
                    throw new TransientServerError(failure);
                }
                throw failure;
            }
            if (responseText.isBlank()) {
                return new JSONObject();
            }
            try {
                JSONObject json = JSON.parseObject(responseText);
                if (json == null) {
                    throw new EbayApiException("eBay API returned a malformed JSON response");
                }
                return json;
            } catch (JSONException e) {
                throw new EbayApiException("eBay API returned a malformed JSON response", e);
            }
        } catch (IOException e) {
            throw new EbayApiException("eBay API request failed due to a network error", e);
        }
    }

    private String responseText(ResponseBody body) throws IOException {
        return body == null ? "" : body.string();
    }

    private String summarizeError(String responseText) {
        if (responseText == null || responseText.isBlank()) {
            return "empty response";
        }
        // Keep eBay's documented error code and text so task details are
        // actionable, while deliberately excluding parameters and request data
        // that can echo credentials or other sensitive values.
        if (responseText.trim().startsWith("{") || responseText.trim().startsWith("[")) {
            try {
                JSONObject response = JSON.parseObject(responseText);
                var errors = response == null ? null : response.getJSONArray("errors");
                JSONObject error = errors == null || errors.isEmpty()
                        ? null : errors.getJSONObject(0);
                if (error != null) {
                    String code = error.getString("errorId");
                    String message = firstNonBlank(
                            error.getString("longMessage"), error.getString("message"));
                    if (message != null) {
                        if (containsSensitiveMarker(message)) {
                            return code == null || code.isBlank()
                                    ? "provider error" : "eBay error " + code;
                        }
                        String summary = (code == null || code.isBlank() ? "" : code + ": ")
                                + message.replaceAll("\\s+", " ").trim();
                        return summary.length() <= 500 ? summary : summary.substring(0, 500);
                    }
                    if (code != null && !code.isBlank()) {
                        return "eBay error " + code;
                    }
                }
            } catch (JSONException ignored) {
                // Fall through to the generic label for malformed provider JSON.
            }
            log.warn("eBay返回无法解析的错误响应: {}", redactedSnippet(responseText));
            return "provider error";
        }
        String compact = responseText.replaceAll("\\s+", " ").trim();
        compact = compact.replaceAll("(?i)(bearer\\s+|access-token[=:]\\s*)[^\\s,;]+", "$1[redacted]");
        return compact.length() <= 500 ? compact : compact.substring(0, 500);
    }

    /** 只用于日志排查：去掉可能的凭据片段并截断，不写入任务明细。 */
    private String redactedSnippet(String responseText) {
        String compact = responseText.replaceAll("\\s+", " ").trim();
        if (containsSensitiveMarker(compact)) {
            return "[redacted: response mentions credentials]";
        }
        return compact.length() <= 1000 ? compact : compact.substring(0, 1000);
    }

    private String firstErrorId(String responseText) {
        if (responseText == null || responseText.isBlank()) {
            return null;
        }
        try {
            JSONObject response = JSON.parseObject(responseText);
            var errors = response == null ? null : response.getJSONArray("errors");
            JSONObject error = errors == null || errors.isEmpty()
                    ? null : errors.getJSONObject(0);
            return error == null ? null : error.getString("errorId");
        } catch (JSONException ignored) {
            return null;
        }
    }

    private String firstNonBlank(String first, String second) {
        return first != null && !first.isBlank() ? first : second;
    }

    private boolean containsSensitiveMarker(String value) {
        return value.toLowerCase(java.util.Locale.ROOT)
                .matches(".*(access[-_ ]?token|refresh[-_ ]?token|bearer|client[-_ ]?secret).*?");
    }

    private String requiredResponseField(JSONObject response, String field) {
        String value = response.getString(field);
        if (value == null || value.isBlank()) {
            throw new EbayApiException("eBay API response is missing " + field);
        }
        return value;
    }

    private HttpUrl inventoryUrl(String resource) {
        return inventoryBaseUrl.newBuilder().addPathSegment(resource).build();
    }

    private HttpUrl accountUrl(String resource) {
        return accountBaseUrl.newBuilder().addPathSegment(resource).build();
    }

    private HttpUrl requireHttpUrl(String url) {
        HttpUrl parsed = HttpUrl.parse(url);
        if (parsed == null || !("https".equals(parsed.scheme()) || isLoopbackHttp(parsed))) {
            throw new IllegalArgumentException("eBay API endpoint must use HTTPS");
        }
        return parsed;
    }

    private boolean isLoopbackHttp(HttpUrl url) {
        return "http".equals(url.scheme())
                && ("localhost".equals(url.host()) || "127.0.0.1".equals(url.host()));
    }

    private String requireValue(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " is required");
        }
        return value;
    }
}
