package cn.ken.shoes.client;

import cn.ken.shoes.ShoesContext;
import cn.ken.shoes.common.KickScrewApiConstant;
import cn.ken.shoes.common.PoisonApiConstant;
import cn.ken.shoes.config.PoisonSwitch;
import cn.ken.shoes.model.entity.PoisonItemDO;
import cn.ken.shoes.model.entity.PoisonPriceDO;
import cn.ken.shoes.service.ConfigService;
import cn.ken.shoes.util.HttpUtil;
import cn.ken.shoes.util.LimiterHelper;
import cn.ken.shoes.util.ShoesUtil;
import cn.ken.shoes.util.SignUtil;
import com.alibaba.fastjson.*;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.Resource;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import okhttp3.Headers;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.util.CollectionUtils;
import org.springframework.web.util.UriComponentsBuilder;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

@Slf4j
@Component
public class PoisonClient {

    @Value("${poison.url:}")
    private String url;

    @Value("${poison.appKey}")
    private String appKey;

    @Value("${poison.appSecret}")
    private String appSecret;

    @Value("${poison.token:}")
    private String token;

    @Value("${poison.tokenV2:}")
    private String tokenV2;

    @Value("${poison.v3Url:}")
    private String v3Url;

    @Value("${poison.tokenV3:}")
    private String tokenV3;

    @Value("${poison.v4Code:}")
    private String v4Code;

    @Value("${poison.distToken:}")
    private String distToken;

    @Value("${poison.partnerBatchPriceUrl:}")
    private String partnerBatchPriceUrl;

    @Value("${poison.partnerBatchPriceToken:}")
    private String partnerBatchPriceToken;

    @Value("${poison.popUrl:https://open.poizon.com/dop/api/v1/pop/api/v1/market/channel}")
    private String popUrl;

    @Value("${poison.popAccessToken:}")
    private String popAccessToken;

    @Value("${poison.popLanguage:zh}")
    private String popLanguage;

    @Value("${poison.popTimeZone:Asia/Shanghai}")
    private String popTimeZone;

    @Value("${poison.popRedirectUri:https://shoes.ken-chy129.cn/poison/callback}")
    private String popRedirectUri;

    @Resource
    private ConfigService configService;

    private static final String POP_OAUTH_CONFIG_FILE = "poison-oauth.properties";
    private static final String DIST_API_URL = "https://distopen.poizon.com/open/api/v1/distribute/product/querySpuList";
    private static final String POP_TOKEN_URL = "https://open.poizon.com/api/v1/h5/passport/v1/oauth2/token";
    private static final String POP_REFRESH_TOKEN_URL = "https://open.poizon.com/api/v1/h5/passport/v1/oauth2/refresh_token";
    private static final long TOKEN_REFRESH_BUFFER_MS = 10 * 60 * 1000L;
    private static final int POP_ARTICLE_BATCH_SIZE = 200;
    private static final int POP_BID_SPU_BATCH_SIZE = 50;

    private String popRefreshToken;
    private long popAccessTokenExpiresAt;
    private long popRefreshTokenExpiresAt;
    private String popOpenId;

    private final ConcurrentHashMap<String, Long> spuIdCache = new ConcurrentHashMap<>();

    @PostConstruct
    public void loadPopOAuthToken() {
        Properties properties = configService.loadConfig(POP_OAUTH_CONFIG_FILE);
        popAccessToken = properties.getProperty("access.token", popAccessToken);
        popRefreshToken = properties.getProperty("refresh.token", popRefreshToken);
        popOpenId = properties.getProperty("open.id", popOpenId);
        popAccessTokenExpiresAt = parseLong(properties.getProperty("access.token.expires.at"), 0L);
        popRefreshTokenExpiresAt = parseLong(properties.getProperty("refresh.token.expires.at"), 0L);
    }

    /**
     * 兼容旧调用方：技术失败时返回空集合。eBay 等调用方已把“非空请求得到空集合”当作查价异常跳过；
     * 需要区分“确认无价”和“查询失败”的调用方请使用 {@link #tryBatchQueryPrice(List)}。
     */
    public List<PoisonPriceDO> batchQueryPrice(List<String> modelNos) {
        return tryBatchQueryPrice(modelNos).orElse(Collections.emptyList());
    }

    /**
     * 批量查询得物价格。
     *
     * @return 有值表示接口给出了可信结果（空集合即确认无价）；empty 表示所有价格源都技术失败
     * （限流、鉴权过期、网络错误等），调用方不能据此判定无价、缓存无价或下架。
     */
    public Optional<List<PoisonPriceDO>> tryBatchQueryPrice(List<String> modelNos) {
        if (CollectionUtils.isEmpty(modelNos)) {
            return Optional.of(Collections.emptyList());
        }

        /*
         * POP 是已验证可用、但尚未正式切换价格口径的备用实现，因此必须显式打开开关才会执行。
         * 开关关闭时不会发起任何 POP 请求，当前 partner batchprice 的生产行为保持不变。
         *
         * 切换顺序：
         * 1. use.pop.api=true：优先 POP；POP 技术失败时继续执行下面的现有链路。
         * 2. partner batchprice：当前生产主链路（429 时按 Retry-After 全局退避重试）。
         * 3. legacy distopen：partner 请求失败时的最后回退。
         *
         * 任一链路 code=200 但没有价格属于“确认无价”；只有全部链路技术失败才返回 empty。
         */
        if (Boolean.TRUE.equals(PoisonSwitch.USE_POP_API)) {
            Optional<List<PoisonPriceDO>> popPrices = batchQueryPriceByPopApi(modelNos);
            if (popPrices.isPresent()) {
                return popPrices;
            }
            log.warn("POP batch price unavailable, falling back to current price source, modelCount:{}",
                    modelNos.size());
        }

        Optional<List<PoisonPriceDO>> partnerPrices = batchQueryPriceByPartnerApi(modelNos);
        if (partnerPrices.isPresent()) {
            return partnerPrices;
        }
        Optional<List<PoisonPriceDO>> legacyPrices = tryBatchQueryPriceByLegacyDistApi(modelNos);
        if (legacyPrices.isEmpty()) {
            log.error("得物查价全部价格源失败，本次结果按查询失败处理（不判无价）, modelCount:{}, sample:{}",
                    modelNos.size(), modelNos.subList(0, Math.min(5, modelNos.size())));
        }
        return legacyPrices;
    }

    /**
     * 仅通过支持渠道拆分（普通发货/闪电直发）的价格源批量查价；不回退无渠道字段的 POP / legacy 源。
     *
     * @return 有值表示渠道价格源给出了可信结果（空集合即确认无价）；empty 表示渠道价格源技术失败，
     * 调用方不得据此判定“无闪电价”或执行下架。
     */
    public Optional<List<PoisonPriceDO>> tryBatchQueryChannelPrice(List<String> modelNos) {
        if (CollectionUtils.isEmpty(modelNos)) {
            return Optional.of(Collections.emptyList());
        }
        Optional<List<PoisonPriceDO>> partnerPrices = batchQueryPriceByPartnerApi(modelNos);
        if (partnerPrices.isEmpty()) {
            log.warn("得物渠道查价源不可用，本次结果按查询失败处理（不回退无渠道源、不判无闪电价）, modelCount:{}, sample:{}",
                    modelNos.size(), modelNos.subList(0, Math.min(5, modelNos.size())));
        }
        return partnerPrices;
    }

    public List<PoisonPriceDO> queryPriceByModelNo(String modelNo) {
        return tryQueryPriceByModelNo(modelNo).orElse(Collections.emptyList());
    }

    /** @return empty 表示查询失败（不是无价）；空集合表示确认无价或已在无价名单中。 */
    public Optional<List<PoisonPriceDO>> tryQueryPriceByModelNo(String modelNo) {
        if (modelNo == null) {
            return Optional.of(Collections.emptyList());
        }
        if (ShoesContext.isNoPrice(modelNo)) {
            return Optional.of(Collections.emptyList());
        }
        Optional<List<PoisonPriceDO>> result = tryBatchQueryPrice(List.of(modelNo));
        // 只有接口确认无价才进入无价名单；查询失败不能让货号一直被当成无价。
        if (result.isPresent() && result.get().isEmpty()) {
            ShoesContext.addNoPrice(modelNo);
        }
        return result;
    }

    /** @return empty 表示渠道价格源查询失败（不是无闪电价）；空集合表示确认无价或已在无价名单中。 */
    public Optional<List<PoisonPriceDO>> tryQueryChannelPriceByModelNo(String modelNo) {
        if (modelNo == null) {
            return Optional.of(Collections.emptyList());
        }
        if (ShoesContext.isNoPrice(modelNo)) {
            return Optional.of(Collections.emptyList());
        }
        Optional<List<PoisonPriceDO>> result = tryBatchQueryChannelPrice(List.of(modelNo));
        if (result.isPresent() && result.get().isEmpty()) {
            ShoesContext.addNoPrice(modelNo);
        }
        return result;
    }

    private Optional<List<PoisonPriceDO>> batchQueryPriceByPartnerApi(List<String> modelNos) {
        if (partnerBatchPriceUrl == null || partnerBatchPriceUrl.isBlank()
                || partnerBatchPriceToken == null || partnerBatchPriceToken.isBlank()) {
            return Optional.empty();
        }
        List<PoisonPriceDO> allPrices = new ArrayList<>();
        for (List<String> batch : com.google.common.collect.Lists.partition(modelNos, 200)) {
            Optional<List<PoisonPriceDO>> parsed = queryPartnerBatchWithBackoff(batch);
            if (parsed.isEmpty()) {
                return Optional.empty();
            }
            allPrices.addAll(parsed.get());
        }
        return Optional.of(allPrices);
    }

    /** partner 代理限流后最多重试次数（不含首次请求）。 */
    static final int PARTNER_RATE_LIMIT_MAX_RETRIES = 4;
    private static final long PARTNER_DEFAULT_RETRY_AFTER_MS = 2_000L;
    private static final long PARTNER_MAX_BACKOFF_MS = 30_000L;

    private Optional<List<PoisonPriceDO>> queryPartnerBatchWithBackoff(List<String> batch) {
        JSONObject params = new JSONObject();
        params.put("artno_list", batch);
        Headers headers = Headers.of(
                "Authorization", "Bearer " + partnerBatchPriceToken,
                "Content-Type", "application/json"
        );
        for (int attempt = 0; attempt <= PARTNER_RATE_LIMIT_MAX_RETRIES; attempt++) {
            PartnerRateLimitGate.awaitPermit();
            String response;
            try {
                response = HttpUtil.doPost(partnerBatchPriceUrl, params.toJSONString(), headers, false);
            } catch (RuntimeException e) {
                log.warn("partner batch price request failed, falling back, modelCount:{}, error:{}",
                        batch.size(), e.getMessage());
                return Optional.empty();
            }
            if (isPartnerRateLimited(response)) {
                long backoffMs = Math.min(PARTNER_MAX_BACKOFF_MS,
                        PARTNER_DEFAULT_RETRY_AFTER_MS * (1L << attempt));
                PartnerRateLimitGate.pauseFor(backoffMs);
                log.warn("partner batch price 限流(429), 全局暂停{}ms后重试, attempt:{}/{}, modelCount:{}",
                        backoffMs, attempt + 1, PARTNER_RATE_LIMIT_MAX_RETRIES + 1, batch.size());
                continue;
            }
            Optional<List<PoisonPriceDO>> parsed = parsePartnerBatchPriceResponse(response);
            if (parsed.isEmpty()) {
                log.warn("partner batch price unavailable, falling back, modelCount:{}, response:{}",
                        batch.size(), response == null ? null
                                : response.substring(0, Math.min(200, response.length())));
            }
            return parsed;
        }
        log.warn("partner batch price 限流重试耗尽, falling back, modelCount:{}", batch.size());
        return Optional.empty();
    }

    static boolean isPartnerRateLimited(String response) {
        if (response == null || response.isBlank()) {
            return false;
        }
        try {
            JSONObject root = JSON.parseObject(response);
            return root != null && (Objects.equals(root.getInteger("httpStatusCode"), 429)
                    || Objects.equals(root.getInteger("transportHttpStatus"), 429)
                    || "rate_limit_exceeded".equals(root.getString("error")));
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * partner 代理按调用方整体限流：任一线程收到 429 后，所有查价线程共同暂停，避免多个任务并发
     * 继续撞限流。稳态速率由 {@link LimiterHelper#limitPoisonPartnerPrice()} 控制。
     */
    static final class PartnerRateLimitGate {
        private static volatile long pausedUntilMs;

        private PartnerRateLimitGate() {
        }

        static void pauseFor(long millis) {
            long until = System.currentTimeMillis() + millis;
            synchronized (PartnerRateLimitGate.class) {
                if (until > pausedUntilMs) {
                    pausedUntilMs = until;
                }
            }
        }

        static void awaitPermit() {
            long waitMs;
            while ((waitMs = pausedUntilMs - System.currentTimeMillis()) > 0) {
                try {
                    Thread.sleep(Math.min(waitMs, 1_000L));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("得物查价等待限流冷却时被中断", e);
                }
            }
            LimiterHelper.limitPoisonPartnerPrice();
        }

        static void resetForTest() {
            pausedUntilMs = 0L;
        }
    }

    static Optional<List<PoisonPriceDO>> parsePartnerBatchPriceResponse(String response) {
        if (response == null || response.isBlank()) {
            return Optional.empty();
        }
        try {
            JSONObject root = JSON.parseObject(response);
            if (!Objects.equals(root.getInteger("code"), 200)) {
                return Optional.empty();
            }
            JSONArray skuList = root.getJSONArray("sku_list");
            if (skuList == null || skuList.isEmpty()) {
                return Optional.of(Collections.emptyList());
            }
            LocalDate oldestAcceptedDate = LocalDate.now().minusDays(3);
            long maxPriceInCents = PoisonSwitch.MAX_PRICE * 100L;
            Map<String, PoisonPriceDO> mergedPrices = new LinkedHashMap<>();
            for (int i = 0; i < skuList.size(); i++) {
                JSONObject item = skuList.getJSONObject(i);
                Date updateTime = item.getDate("update_time");
                if (updateTime == null || LocalDate.ofInstant(updateTime.toInstant(), ZoneId.systemDefault())
                        .isBefore(oldestAcceptedDate)) {
                    continue;
                }
                String modelNo = item.getString("article_number");
                JSONArray sizePrices = item.getJSONArray("data");
                if (modelNo == null || sizePrices == null) {
                    continue;
                }
                for (int j = 0; j < sizePrices.size(); j++) {
                    JSONObject sizePrice = sizePrices.getJSONObject(j);
                    Integer minPrice = parsePriceYuan(sizePrice, "minprice", maxPriceInCents);
                    String euSize = ShoesUtil.getShoesSizeFrom(sizePrice.getString("size"));
                    if (minPrice == null || euSize == null) {
                        continue;
                    }
                    PoisonPriceDO price = new PoisonPriceDO();
                    price.setModelNo(modelNo);
                    price.setEuSize(euSize);
                    price.setPrice(minPrice);
                    price.setNormalPrice(parsePriceYuan(sizePrice, "普通发货", maxPriceInCents));
                    price.setLightningPrice(parsePriceYuan(sizePrice, "闪电直发", maxPriceInCents));
                    price.setUpdateTime(updateTime);
                    price.setChannelResolved(true);

                    String key = modelNo + ":" + euSize;
                    mergedPrices.merge(key, price, PoisonClient::mergeSameSizePrice);
                }
            }
            return Optional.of(new ArrayList<>(mergedPrices.values()));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    private static Integer parsePriceYuan(JSONObject sizePrice, String fieldName, long maxPriceInCents) {
        Long priceInCents = sizePrice.getLong(fieldName);
        if (priceInCents == null || priceInCents <= 0 || priceInCents > maxPriceInCents) {
            return null;
        }
        return (int) (priceInCents / 100);
    }

    private static PoisonPriceDO mergeSameSizePrice(PoisonPriceDO existing, PoisonPriceDO candidate) {
        existing.setPrice(minNullable(existing.getPrice(), candidate.getPrice()));
        existing.setNormalPrice(minNullable(existing.getNormalPrice(), candidate.getNormalPrice()));
        existing.setLightningPrice(minNullable(existing.getLightningPrice(), candidate.getLightningPrice()));
        if (candidate.getUpdateTime() != null
                && (existing.getUpdateTime() == null || candidate.getUpdateTime().after(existing.getUpdateTime()))) {
            existing.setUpdateTime(candidate.getUpdateTime());
        }
        existing.setChannelResolved(existing.isChannelResolved() || candidate.isChannelResolved());
        return existing;
    }

    private static Integer minNullable(Integer first, Integer second) {
        if (first == null) {
            return second;
        }
        if (second == null) {
            return first;
        }
        return Math.min(first, second);
    }

    // ========== Official POP B2B price API (implemented, disabled by default) ==========

    /**
     * 官方 POP 查价必须分成两步，不能继续从 querySpuList.skuList 读取 minBidPrice：
     *
     * <ol>
     *   <li>querySpuList：按货号获取 dwSpuId，以及 dwSkuId -> 货号/尺码的映射。</li>
     *   <li>querySpuBidPrice：按 dwSpuId 获取每个 dwSkuId 对应的 minBidPrice。</li>
     *   <li>按 dwSkuId 合并两次响应，将分转换为人民币元。</li>
     * </ol>
     *
     * <p>官方同时提供 querySkuBidPrice，但实测它与 querySpuBidPrice 返回完全一致；按 SPU
     * 请求只需传少量 dwSpuId，因此这里优先使用 querySpuBidPrice。该方法仅在
     * {@link PoisonSwitch#USE_POP_API} 为 true 时由主链路调用。</p>
     *
     * @return 有值表示 POP 给出了可信结果（包括确认无价的空集合）；empty 表示技术失败，应回退
     */
    private Optional<List<PoisonPriceDO>> batchQueryPriceByPopApi(List<String> modelNos) {
        /*
         * 同一个标准尺码可能由多个原始尺码表示（例如 36⅔ 与 36.5），也可能因为货号重复、
         * 分页边界等原因跨批次出现。这里在整个请求维度统一去重，保留较低价格，避免未来
         * 打开开关后给压价任务返回相互冲突的同货号同尺码记录。
         */
        Map<String, PoisonPriceDO> lowestPriceByModelAndSize = new LinkedHashMap<>();
        for (List<String> articleBatch : com.google.common.collect.Lists.partition(
                modelNos, POP_ARTICLE_BATCH_SIZE)) {
            Optional<PopSpuLookup> lookupResult = queryPopSpuLookup(articleBatch);
            if (lookupResult.isEmpty()) {
                return Optional.empty();
            }
            PopSpuLookup lookup = lookupResult.get();
            if (lookup.spuIds().isEmpty()) {
                // code=200 且没有匹配 SPU，是业务上的真实无商品/无价，不应误走旧接口。
                continue;
            }

            /*
             * 文档没有给 querySpuBidPrice 标注大小上限。为避免一次请求的 SKU 返回量过大，
             * 这里保守地每 50 个 SPU 一批；任意一批技术失败时放弃整次 POP 结果并回退，
             * 避免把部分价格误当成其余货号无价。
             */
            for (List<Long> spuIdBatch : com.google.common.collect.Lists.partition(
                    lookup.spuIds(), POP_BID_SPU_BATCH_SIZE)) {
                Optional<List<PoisonPriceDO>> batchPrices = queryPopBidPrices(spuIdBatch, lookup);
                if (batchPrices.isEmpty()) {
                    return Optional.empty();
                }
                for (PoisonPriceDO price : batchPrices.get()) {
                    String key = price.getModelNo() + ":" + price.getEuSize();
                    lowestPriceByModelAndSize.merge(key, price,
                            (existing, replacement) -> replacement.getPrice() < existing.getPrice()
                                    ? replacement : existing);
                }
            }
        }
        return Optional.of(new ArrayList<>(lowestPriceByModelAndSize.values()));
    }

    private Optional<PopSpuLookup> queryPopSpuLookup(List<String> modelNos) {
        JSONObject params = new JSONObject();
        params.put("dwDesignerId", modelNos);
        params.put("pageSize", POP_ARTICLE_BATCH_SIZE);
        params.put("querySku", true);

        try {
            // enhancePopParams 可能触发 OAuth token 刷新，也必须纳入技术失败回退范围。
            enhancePopParams(params);
            LimiterHelper.limitPoisonPrice();
            // POP 为 HTTPS 官方接口，直连可避免把 OAuth token 交给 StockX 专用代理链路。
            String response = HttpUtil.doPost(popUrl + PoisonApiConstant.POP_QUERY_SPU_LIST,
                    params.toJSONString(), buildHeaders(), false);
            Optional<PopSpuLookup> parsed = parsePopSpuLookup(response);
            if (parsed.isEmpty()) {
                log.warn("POP querySpuList response invalid, modelNos:{}", modelNos);
            }
            return parsed;
        } catch (RuntimeException e) {
            log.warn("POP querySpuList request failed, modelNos:{}, error:{}", modelNos, e.getMessage());
            return Optional.empty();
        }
    }

    private Optional<List<PoisonPriceDO>> queryPopBidPrices(List<Long> spuIds, PopSpuLookup lookup) {
        JSONObject params = new JSONObject();
        params.put("dwSpuIds", spuIds);

        try {
            // token 失效、刷新失败或签名异常均视为 POP 不可用，由调用方回退现有价格源。
            enhancePopParams(params);
            LimiterHelper.limitPoisonPrice();
            String response = HttpUtil.doPost(popUrl + PoisonApiConstant.POP_QUERY_SPU_BID_PRICE,
                    params.toJSONString(), buildHeaders(), false);
            Optional<List<PoisonPriceDO>> parsed = parsePopBidPrices(response, lookup);
            if (parsed.isEmpty()) {
                log.warn("POP querySpuBidPrice response invalid, spuCount:{}", spuIds.size());
            }
            return parsed;
        } catch (RuntimeException e) {
            log.warn("POP querySpuBidPrice request failed, spuCount:{}, error:{}",
                    spuIds.size(), e.getMessage());
            return Optional.empty();
        }
    }

    static Optional<PopSpuLookup> parsePopSpuLookup(String response) {
        if (response == null || response.isBlank()) {
            return Optional.empty();
        }
        try {
            JSONObject root = JSON.parseObject(response);
            if (!Objects.equals(root.getInteger("code"), 200)) {
                return Optional.empty();
            }
            JSONObject data = root.getJSONObject("data");
            if (data == null) {
                return Optional.empty();
            }
            JSONArray spuList = data.getJSONArray("spuList");
            if (spuList == null) {
                // 成功码但缺少约定字段属于响应结构异常，不能误判为无价并触发下架。
                return Optional.empty();
            }
            if (spuList.isEmpty()) {
                return Optional.of(new PopSpuLookup(List.of(), Map.of()));
            }
            Long total = data.getLong("total");
            if (total != null && total > spuList.size()) {
                /*
                 * querySpuList 是分页接口。当前按货号批量查询通常一货号对应一个 SPU；如果
                 * total 明确大于本页数量，说明结果被截断。此时宁可回退，也不能把未返回的
                 * SPU 误判为无价。后续若实际遇到该场景，可在这里按 startId 补分页循环。
                 */
                return Optional.empty();
            }

            List<Long> spuIds = new ArrayList<>();
            Map<Long, PopSkuMetadata> skuMetadataById = new LinkedHashMap<>();
            for (int i = 0; i < spuList.size(); i++) {
                JSONObject spu = spuList.getJSONObject(i);
                Long spuId = spu.getLong("dwSpuId");
                String modelNo = spu.getString("dwDesignerId");
                JSONArray skuList = spu.getJSONArray("skuList");
                if (spuId == null || modelNo == null || modelNo.isBlank() || skuList == null) {
                    // querySku=true 时这些都是后续关联价格必需字段，缺失则整批回退。
                    return Optional.empty();
                }
                spuIds.add(spuId);
                for (int j = 0; j < skuList.size(); j++) {
                    JSONObject sku = skuList.getJSONObject(j);
                    Long skuId = sku.getLong("dwSkuId");
                    String euSize = ShoesUtil.getShoesSizeFrom(extractDistApiSize(sku));
                    if (skuId != null && euSize != null) {
                        skuMetadataById.putIfAbsent(skuId, new PopSkuMetadata(modelNo, euSize));
                    }
                }
            }
            return Optional.of(new PopSpuLookup(
                    List.copyOf(new LinkedHashSet<>(spuIds)), Map.copyOf(skuMetadataById)));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    static Optional<List<PoisonPriceDO>> parsePopBidPrices(String response, PopSpuLookup lookup) {
        if (response == null || response.isBlank() || lookup == null) {
            return Optional.empty();
        }
        try {
            JSONObject root = JSON.parseObject(response);
            if (!Objects.equals(root.getInteger("code"), 200)) {
                return Optional.empty();
            }
            JSONObject data = root.getJSONObject("data");
            if (data == null) {
                return Optional.empty();
            }
            JSONArray items = data.getJSONArray("items");
            if (items == null) {
                // 与空数组区分：字段缺失更可能是接口变更或异常响应，应回退现有价格源。
                return Optional.empty();
            }
            if (items.isEmpty()) {
                return Optional.of(Collections.emptyList());
            }

            Date queryTime = new Date();
            Map<String, PoisonPriceDO> lowestPriceByModelAndSize = new LinkedHashMap<>();
            for (int i = 0; i < items.size(); i++) {
                JSONObject item = items.getJSONObject(i);
                Long skuId = item.getLong("dwSkuId");
                Long minBidPrice = item.getLong("minBidPrice");
                PopSkuMetadata metadata = lookup.skuMetadataById().get(skuId);
                if (metadata == null || minBidPrice == null || minBidPrice <= 0
                        || minBidPrice > PoisonSwitch.MAX_PRICE * 100L) {
                    continue;
                }

                /*
                 * 价格口径暂定使用官方文档定义的 minBidPrice。响应中的 supplementPrice(HK)
                 * 是区域补充价格，当前 partner batchprice 的实测口径更接近 minBidPrice，
                 * 因此在正式确认业务含义前不混用该字段。
                 */
                PoisonPriceDO price = new PoisonPriceDO();
                price.setModelNo(metadata.modelNo());
                price.setEuSize(metadata.euSize());
                price.setPrice((int) (minBidPrice / 100));
                price.setUpdateTime(queryTime);

                String key = metadata.modelNo() + ":" + metadata.euSize();
                lowestPriceByModelAndSize.merge(key, price,
                        (existing, replacement) -> replacement.getPrice() < existing.getPrice()
                                ? replacement : existing);
            }
            return Optional.of(new ArrayList<>(lowestPriceByModelAndSize.values()));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    record PopSkuMetadata(String modelNo, String euSize) {
    }

    record PopSpuLookup(List<Long> spuIds, Map<Long, PopSkuMetadata> skuMetadataById) {
    }

    public List<PoisonPriceDO> queryPriceByModelNoV2(String modelNo) {
        // 已记录为得物无价的货号
        if (ShoesContext.isNoPrice(modelNo)) {
            return Collections.emptyList();
        }
        // 重试
        int times = 0;
        String result;
        do {
            result = doQueryPriceByModelNo(PoisonApiConstant.PRICE_BY_MODEL_NO_V2, modelNo, tokenV2);
            times++;
        } while (result == null && times <= 3);
        if (result == null) {
            log.error("queryPriceByModelNoV2 error, no result:{}", modelNo);
            return Collections.emptyList();
        }
        JSONObject jsonObject = JSON.parseObject(result);
        JSONObject priceData = jsonObject.getJSONObject("price_data");
        if (priceData == null) {
            ShoesContext.addNoPrice(modelNo);
            return Collections.emptyList();
        }
        Date time = jsonObject.getDate("time");
        LocalDate update = LocalDate.ofInstant(time.toInstant(), ZoneId.systemDefault());
        LocalDate threeDayAgo = LocalDate.now().minusDays(3);
        if (update.isBefore(threeDayAgo)) {
            log.error("queryPriceByModelNoV2 data is too old, update:{}", update);
            return Collections.emptyList();
        }
        List<PoisonPriceDO> poisonPriceDOList = new ArrayList<>();
        for (String euSize: priceData.keySet()) {
            JSONObject priceObject = priceData.getJSONObject(euSize);
            if (priceObject == null) {
                continue;
            }
            Integer price = priceObject.getInteger("price");
            if (price == null || price <= 0 || price > PoisonSwitch.MAX_PRICE) {
                continue;
            }
            PoisonPriceDO poisonPriceDO = new PoisonPriceDO();
            poisonPriceDO.setModelNo(modelNo);
            poisonPriceDO.setEuSize(ShoesUtil.normalizeUnicodeFraction(euSize));
            poisonPriceDO.setPrice(price);
            poisonPriceDO.setUpdateTime(time);
            poisonPriceDOList.add(poisonPriceDO);
        }
        return poisonPriceDOList;
    }

    public List<PoisonPriceDO> queryPriceByModelNoV1(String modelNo) {
        // 已记录为得物无价的货号
        if (ShoesContext.isNoPrice(modelNo)) {
            return Collections.emptyList();
        }
        // 重试
        int times = 0;
        String result;
        do {
            result = doQueryPriceByModelNo(PoisonApiConstant.PRICE_BY_MODEL_NO, modelNo, token);
            times++;
        } while (result == null && times <= 3);
        if (result == null) {
            log.error("queryPriceByModelNo error, no result:{}", modelNo);
            return Collections.emptyList();
        }
        if ("{}".equals(result)) {
            ShoesContext.addNoPrice(modelNo);
            return Collections.emptyList();
        }
        JSONObject jsonObject = JSON.parseObject(result);
        LocalDate update = LocalDate.ofInstant(jsonObject.getDate("update").toInstant(), ZoneId.systemDefault());
        LocalDate threeDayAgo = LocalDate.now().minusDays(3);
        if (update.isBefore(threeDayAgo)) {
            log.error("queryPriceByModelNo data is too old, update:{}", update);
            return Collections.emptyList();
        }
        List<JSONObject> dataList = jsonObject.getJSONArray("data").toJavaList(JSONObject.class);
        List<PoisonPriceDO> poisonPriceDOList = new ArrayList<>();
        Set<String> sizeSet = new HashSet<>();
        for (JSONObject data : dataList) {
            Integer price = data.getInteger("minprice");
            String size = ShoesUtil.getShoesSizeFrom(data.getString("size"));
            Date dataUpdate = jsonObject.getDate("update");
            if (dataUpdate == null) {
                continue;
            }
            if (LocalDate.ofInstant(dataUpdate.toInstant(), ZoneId.systemDefault()).isBefore(threeDayAgo)) {
                continue;
            }
            if (price == null || price == 0 || size == null || sizeSet.contains(size) || price > 100 * PoisonSwitch.MAX_PRICE) {
                continue;
            } else {
                sizeSet.add(size);
            }
            PoisonPriceDO poisonPriceDO = new PoisonPriceDO();
            poisonPriceDO.setModelNo(modelNo);
            poisonPriceDO.setEuSize(size);
            poisonPriceDO.setPrice(price / 100);
            poisonPriceDO.setUpdateTime(dataUpdate);
            poisonPriceDOList.add(poisonPriceDO);
        }
        return poisonPriceDOList;
    }

    private String doQueryPriceByModelNo(String baseUrl, String modelNo, String token) {
        LimiterHelper.limitPoisonPrice();
        String url = baseUrl
                .replace("{modelNo}", modelNo)
                .replace("{token}", token);
        return HttpUtil.doGet(url, false);
    }

    public List<PoisonPriceDO> queryPriceBySpuV2(String modelNo, Long spuId) {
        if (PoisonSwitch.USE_V4_API) {
            return queryPriceByModelNoV4(modelNo);
        }
        if (PoisonSwitch.USE_V3_API) {
            return queryPriceV3(modelNo, spuId);
        }
        String url = PoisonApiConstant.PRICE_BY_SPU
                .replace("{spuId}", String.valueOf(spuId))
                .replace("{token}", token);
        String result = HttpUtil.doGet(url);
        try {
            if ("{}".equals(result)) {
                return Collections.emptyList();
            }
            JSONArray dataJson = JSON.parseObject(result).getJSONArray("data");
            List<JSONObject> dataList = dataJson.toJavaList(JSONObject.class);
            List<PoisonPriceDO> poisonPriceDOList = new ArrayList<>();
            Set<String> sizeSet = new HashSet<>();
            for (JSONObject data : dataList) {
                Integer price = data.getInteger("minprice");
                String size = ShoesUtil.getShoesSizeFrom(data.getString("size"));
                if (price == null || price == 0 || size == null || sizeSet.contains(size) || price > 100 * PoisonSwitch.MAX_PRICE) {
                    continue;
                } else {
                    sizeSet.add(size);
                }
                PoisonPriceDO poisonPriceDO = new PoisonPriceDO();
                poisonPriceDO.setModelNo(modelNo);
                poisonPriceDO.setEuSize(size);
                poisonPriceDO.setPrice(price / 100);
                poisonPriceDOList.add(poisonPriceDO);
            }
            return poisonPriceDOList;
        } catch (Exception e) {
            log.error("queryPriceBySpuV2 error, msg:{}, model:{}, spuId:{}", e.getMessage(), modelNo, spuId);
            return Collections.emptyList();
        }
    }

    // ========== Dist API Methods (官方分销开放API) ==========

    public List<PoisonPriceDO> queryPriceByDistApi(String modelNo) {
        if (ShoesContext.isNoPrice(modelNo)) {
            return Collections.emptyList();
        }
        Optional<List<PoisonPriceDO>> result = tryBatchQueryPriceByDistApi(List.of(modelNo));
        if (result.isPresent() && result.get().isEmpty()) {
            ShoesContext.addNoPrice(modelNo);
        }
        return result.orElse(Collections.emptyList());
    }

    public List<PoisonPriceDO> batchQueryPriceByDistApi(List<String> modelNos) {
        return tryBatchQueryPriceByDistApi(modelNos).orElse(Collections.emptyList());
    }

    private Optional<List<PoisonPriceDO>> tryBatchQueryPriceByDistApi(List<String> modelNos) {
        if (CollectionUtils.isEmpty(modelNos)) {
            return Optional.of(Collections.emptyList());
        }
        if (Boolean.TRUE.equals(PoisonSwitch.USE_POP_API)) {
            Optional<List<PoisonPriceDO>> popPrices = batchQueryPriceByPopApi(modelNos);
            if (popPrices.isPresent()) {
                return popPrices;
            }
        }
        return tryBatchQueryPriceByLegacyDistApi(modelNos);
    }

    /**
     * 旧 distopen 接口仅作为最后回退保留。不要在这里重新判断 USE_POP_API，避免 POP 失败后
     * 被重复调用；主链路和 public 兼容方法会在进入本方法前完成一次 POP 尝试。
     * 任一批次技术失败（无响应、code!=200、解析失败）都放弃整次结果，避免把部分结果当成其余货号无价。
     */
    private Optional<List<PoisonPriceDO>> tryBatchQueryPriceByLegacyDistApi(List<String> modelNos) {
        List<PoisonPriceDO> allPrices = new ArrayList<>();
        List<List<String>> batches = com.google.common.collect.Lists.partition(modelNos, 200);
        for (List<String> batch : batches) {
            LimiterHelper.limitPoisonPrice();
            JSONObject params = new JSONObject();
            params.put("dwDesignerId", batch);
            params.put("pageSize", 200);
            params.put("querySku", true);
            String result = HttpUtil.doPost(DIST_API_URL, params.toJSONString(),
                    Headers.of("access-token", distToken, "Content-Type", "application/json"));
            Optional<List<PoisonPriceDO>> parsed = parseLegacyDistResponse(result, batch.size());
            if (parsed.isEmpty()) {
                return Optional.empty();
            }
            allPrices.addAll(parsed.get());
        }
        return Optional.of(allPrices);
    }

    static Optional<List<PoisonPriceDO>> parseLegacyDistResponse(String result, int batchSize) {
        if (result == null) {
            log.error("batchQueryPriceByDistApi error, no result, modelCount:{}", batchSize);
            return Optional.empty();
        }
        try {
            JSONObject json = JSON.parseObject(result);
            Integer code = json.getInteger("code");
            if (code == null || code != 200) {
                log.error("batchQueryPriceByDistApi error, code:{}, msg:{}", code, json.getString("msg"));
                return Optional.empty();
            }
            List<PoisonPriceDO> prices = new ArrayList<>();
            JSONObject data = json.getJSONObject("data");
            JSONArray spuList = data == null ? null : data.getJSONArray("spuList");
            if (spuList == null || spuList.isEmpty()) {
                return Optional.of(prices);
            }
            for (int i = 0; i < spuList.size(); i++) {
                JSONObject spu = spuList.getJSONObject(i);
                String articleNumber = spu.getString("dwDesignerId");
                JSONArray skuList = spu.getJSONArray("skuList");
                if (skuList == null) {
                    continue;
                }
                for (int j = 0; j < skuList.size(); j++) {
                    JSONObject sku = skuList.getJSONObject(j);
                    Long minBidPrice = sku.getLong("minBidPrice");
                    if (minBidPrice == null || minBidPrice <= 0 || minBidPrice > PoisonSwitch.MAX_PRICE * 100L) {
                        continue;
                    }
                    String euSize = ShoesUtil.normalizeUnicodeFraction(extractDistApiSize(sku));
                    if (euSize == null) {
                        continue;
                    }
                    PoisonPriceDO priceDO = new PoisonPriceDO();
                    priceDO.setModelNo(articleNumber);
                    priceDO.setEuSize(euSize);
                    priceDO.setPrice((int) (minBidPrice / 100));
                    priceDO.setUpdateTime(new Date());
                    prices.add(priceDO);
                }
            }
            return Optional.of(prices);
        } catch (Exception e) {
            log.error("batchQueryPriceByDistApi parse error, msg:{}", e.getMessage());
            return Optional.empty();
        }
    }

    private static String extractDistApiSize(JSONObject sku) {
        JSONArray saleAttr = sku.getJSONArray("saleAttr");
        if (saleAttr != null) {
            for (int i = 0; i < saleAttr.size(); i++) {
                JSONObject attr = saleAttr.getJSONObject(i);
                if ("Size".equals(attr.getString("enName"))) {
                    return attr.getString("enValue");
                }
            }
        }
        JSONArray sizeInfos = sku.getJSONArray("sizeInfos");
        if (sizeInfos != null) {
            for (int i = 0; i < sizeInfos.size(); i++) {
                JSONObject info = sizeInfos.getJSONObject(i);
                if (info.getString("sizeKey") != null && info.getString("sizeKey").contains("EU")) {
                    return info.getString("sizeValue");
                }
            }
        }
        return null;
    }

    // ========== V3 API Methods ==========

    public List<PoisonPriceDO> queryPriceByModelNoV3(String modelNo) {
        if (ShoesContext.isNoPrice(modelNo)) {
            return Collections.emptyList();
        }
        Long spuId = spuIdCache.get(modelNo);
        if (spuId == null) {
            spuId = searchSpuIdV3(modelNo);
            if (spuId == null) {
                ShoesContext.addNoPrice(modelNo);
                return Collections.emptyList();
            }
            spuIdCache.put(modelNo, spuId);
        }
        int times = 0;
        List<PoisonPriceDO> prices;
        do {
            prices = queryPriceV3(modelNo, spuId);
            times++;
        } while (prices.isEmpty() && times <= 3);
        return prices;
    }

    private Long searchSpuIdV3(String keyword) {
        LimiterHelper.limitPoisonPrice();
        String searchUrl = v3Url + PoisonApiConstant.V3_SEARCH_PRODUCT + "?keyword=" + keyword;
        String result = HttpUtil.doGet(searchUrl, buildV3Headers(), false);
        if (result == null) {
            log.error("searchSpuIdV3 error, no result, keyword:{}", keyword);
            return null;
        }
        try {
            JSONObject json = JSON.parseObject(result);
            Integer code = json.getInteger("code");
            if (code == null || code != 200) {
                log.error("searchSpuIdV3 error, result:{}", result);
                return null;
            }
            Object dataObj = json.get("data");
            if (dataObj == null) {
                return null;
            }
            JSONArray data;
            if (dataObj instanceof JSONArray) {
                data = (JSONArray) dataObj;
            } else {
                return null;
            }
            if (data.isEmpty()) {
                return null;
            }
            for (int i = 0; i < data.size(); i++) {
                JSONObject item = data.getJSONObject(i);
                if (keyword.equalsIgnoreCase(item.getString("articleNumber"))) {
                    return item.getLong("spuId");
                }
            }
            return data.getJSONObject(0).getLong("spuId");
        } catch (Exception e) {
            log.error("searchSpuIdV3 parse error, keyword:{}, msg:{}", keyword, e.getMessage());
            return null;
        }
    }

    private List<PoisonPriceDO> queryPriceV3(String modelNo, Long spuId) {
        LimiterHelper.limitPoisonPrice();
        String priceUrl = v3Url + PoisonApiConstant.V3_PRODUCT_PRICE + "?spu_id=" + spuId;
        String httpResult = HttpUtil.doGet(priceUrl, buildV3Headers(), false);
        if (httpResult == null) {
            log.error("queryPriceV3 error, no result, modelNo:{}, spuId:{}", modelNo, spuId);
            return Collections.emptyList();
        }
        try {
            JSONObject json = JSON.parseObject(httpResult);
            Integer code = json.getInteger("code");
            if (code == null || code != 200) {
                log.error("queryPriceV3 error, modelNo:{}, result:{}", modelNo, httpResult);
                return Collections.emptyList();
            }
            JSONObject data = json.getJSONObject("data");
            if (data == null) {
                return Collections.emptyList();
            }
            JSONArray skus = data.getJSONArray("skus");
            if (skus == null || skus.isEmpty()) {
                return Collections.emptyList();
            }
            Date updateTime = data.getDate("update_time");
            List<PoisonPriceDO> poisonPriceDOList = new ArrayList<>();
            for (int i = 0; i < skus.size(); i++) {
                JSONObject sku = skus.getJSONObject(i);
                Integer price = pickV3Price(sku);
                if (price == null || price <= 0 || price > 100 * PoisonSwitch.MAX_PRICE) {
                    continue;
                }
                PoisonPriceDO poisonPriceDO = new PoisonPriceDO();
                poisonPriceDO.setModelNo(modelNo);
                poisonPriceDO.setEuSize(extractSize(sku.getString("size")));
                poisonPriceDO.setPrice(price / 100);
                poisonPriceDO.setUpdateTime(updateTime);
                poisonPriceDOList.add(poisonPriceDO);
            }
            return poisonPriceDOList;
        } catch (Exception e) {
            log.error("queryPriceV3 parse error, modelNo:{}, spuId:{}, msg:{}", modelNo, spuId, e.getMessage());
            return Collections.emptyList();
        }
    }

    public JSONObject queryTokenInfo() {
        String infoUrl = v3Url + PoisonApiConstant.V3_TOKEN_INFO + "?token=" + tokenV3;
        String result = HttpUtil.doGet(infoUrl, buildV3Headers(), false);
        if (result == null) {
            log.error("queryTokenInfo error, no result");
            return null;
        }
        try {
            JSONObject json = JSON.parseObject(result);
            Integer code = json.getInteger("code");
            if (code == null || code != 200) {
                log.error("queryTokenInfo error, result:{}", result);
                return null;
            }
            return json.getJSONObject("data");
        } catch (Exception e) {
            log.error("queryTokenInfo parse error, msg:{}", e.getMessage());
            return null;
        }
    }

    // ========== V4 API Methods ==========

    public List<PoisonPriceDO> queryPriceByModelNoV4(String modelNo) {
        if (ShoesContext.isNoPrice(modelNo)) {
            return Collections.emptyList();
        }
        LimiterHelper.limitPoisonPrice();
        String priceUrl = PoisonApiConstant.V4_PRICE + "?huohao=" + modelNo + "&code=" + v4Code;
        String httpResult = HttpUtil.doGet(priceUrl, false);
        if (httpResult == null) {
            log.error("queryPriceByModelNoV4 error, no result, modelNo:{}", modelNo);
            return Collections.emptyList();
        }
        try {
            JSONObject json = JSON.parseObject(httpResult);
            Integer code = json.getInteger("code");
            if (code == null || code != 200) {
                if (code != 901) {
                    log.error("queryPriceByModelNoV4 error, modelNo:{}, result:{}", modelNo, httpResult);
                }
                return Collections.emptyList();
            }
            JSONArray dataArray = json.getJSONArray("data");
            if (dataArray == null || dataArray.isEmpty()) {
                ShoesContext.addNoPrice(modelNo);
                return Collections.emptyList();
            }
            Date updateTime = json.getDate("update_time");
            List<PoisonPriceDO> poisonPriceDOList = new ArrayList<>();
            for (int i = 0; i < dataArray.size(); i++) {
                JSONObject item = dataArray.getJSONObject(i);
                Double price = item.getDouble("price");
                if (price == null || price <= 0 || price > PoisonSwitch.MAX_PRICE) {
                    continue;
                }
                PoisonPriceDO poisonPriceDO = new PoisonPriceDO();
                poisonPriceDO.setModelNo(modelNo);
                poisonPriceDO.setEuSize(ShoesUtil.normalizeUnicodeFraction(item.getString("size")));
                poisonPriceDO.setPrice(price.intValue());
                poisonPriceDO.setUpdateTime(updateTime);
                poisonPriceDOList.add(poisonPriceDO);
            }
            if (poisonPriceDOList.isEmpty()) {
                ShoesContext.addNoPrice(modelNo);
            }
            return poisonPriceDOList;
        } catch (Exception e) {
            log.error("queryPriceByModelNoV4 parse error, modelNo:{}, msg:{}", modelNo, e.getMessage());
            return Collections.emptyList();
        }
    }

    public void preloadSpuIds(Map<String, Long> modelNoToSpuId) {
        spuIdCache.putAll(modelNoToSpuId);
    }

    private Integer pickV3Price(JSONObject sku) {
        Integer normalPrice = sku.getInteger("normal_price");
        Integer storagePrice = sku.getInteger("storage_price");
        boolean hasNormal = normalPrice != null && normalPrice > 0;
        boolean hasStorage = storagePrice != null && storagePrice > 0;
        if (hasNormal && hasStorage) {
            return Math.min(normalPrice, storagePrice);
        } else if (hasNormal) {
            return normalPrice;
        } else if (hasStorage) {
            return storagePrice;
        }
        return null;
    }

    private Headers buildV3Headers() {
        return Headers.of("Authorization", tokenV3);
    }

    private void enhancePopParams(JSONObject params) {
        String accessToken = getValidPopAccessToken();
        if (accessToken != null && !accessToken.isBlank()) {
            params.put("access_token", accessToken);
        } else {
            log.warn("POP access_token is empty. Open authorize URL and finish /poison/callback first.");
        }
        params.put("language", popLanguage);
        params.put("timeZone", popTimeZone);
        long timestamp = System.currentTimeMillis();
        String sign = SignUtil.sign(appKey, appSecret, timestamp, params);
        params.put("sign", sign);
    }

    public String buildPopAuthorizeUrl() {
        return "https://open.poizon.com/authorize?response_type=code"
                + "&redirect_uri=" + URLEncoder.encode(popRedirectUri, StandardCharsets.UTF_8)
                + "&client_id=" + appKey
                + "&scope=all";
    }

    public synchronized JSONObject exchangePopAuthorizationCode(String authorizationCode) {
        if (authorizationCode == null || authorizationCode.isBlank()) {
            throw new IllegalArgumentException("authorizationCode is blank");
        }
        JSONObject params = new JSONObject();
        params.put("client_id", appKey);
        params.put("client_secret", appSecret);
        params.put("authorization_code", authorizationCode);
        // OAuth 请求包含 client_secret/authorization_code，只允许直连得物官方 HTTPS 接口。
        String result = HttpUtil.doPost(POP_TOKEN_URL, params.toJSONString(), buildHeaders(), false);
        JSONObject json = parsePopTokenResponse(result, "exchangePopAuthorizationCode");
        persistPopOAuthToken(json.getJSONObject("data"));
        return getPopOAuthStatus();
    }

    public synchronized String getValidPopAccessToken() {
        long now = System.currentTimeMillis();
        if (popAccessToken != null && !popAccessToken.isBlank()
                && popAccessTokenExpiresAt > now + TOKEN_REFRESH_BUFFER_MS) {
            return popAccessToken;
        }
        if (popRefreshToken == null || popRefreshToken.isBlank()) {
            return popAccessToken;
        }
        if (popRefreshTokenExpiresAt > 0 && popRefreshTokenExpiresAt <= now + TOKEN_REFRESH_BUFFER_MS) {
            log.warn("POP refresh_token is expired or about to expire. Need re-authorization.");
            return popAccessToken;
        }
        JSONObject params = new JSONObject();
        params.put("client_id", appKey);
        params.put("client_secret", appSecret);
        params.put("refresh_token", popRefreshToken);
        // refresh_token 与 client_secret 不经过 StockX 代理，避免第三方代理接触得物凭证。
        String result = HttpUtil.doPost(POP_REFRESH_TOKEN_URL, params.toJSONString(), buildHeaders(), false);
        try {
            JSONObject json = parsePopTokenResponse(result, "refreshPopAccessToken");
            persistPopOAuthToken(json.getJSONObject("data"));
        } catch (Exception e) {
            log.error("refreshPopAccessToken error, msg:{}", e.getMessage());
        }
        return popAccessToken;
    }

    public JSONObject getPopOAuthStatus() {
        JSONObject status = new JSONObject();
        status.put("hasAccessToken", popAccessToken != null && !popAccessToken.isBlank());
        status.put("hasRefreshToken", popRefreshToken != null && !popRefreshToken.isBlank());
        status.put("openId", popOpenId);
        status.put("accessTokenExpiresAt", popAccessTokenExpiresAt);
        status.put("refreshTokenExpiresAt", popRefreshTokenExpiresAt);
        status.put("authorizeUrl", buildPopAuthorizeUrl());
        return status;
    }

    private JSONObject parsePopTokenResponse(String result, String operation) {
        if (result == null) {
            throw new IllegalStateException(operation + " no response");
        }
        JSONObject json = JSON.parseObject(result);
        Integer code = json.getInteger("code");
        JSONObject data = json.getJSONObject("data");
        if (code == null || code != 200 || data == null) {
            throw new IllegalStateException(operation + " failed: " + result);
        }
        return json;
    }

    private void persistPopOAuthToken(JSONObject data) {
        long now = System.currentTimeMillis();
        popAccessToken = data.getString("access_token");
        popRefreshToken = data.getString("refresh_token");
        popOpenId = data.getString("open_id");
        Long accessExpiresIn = data.getLong("access_token_expires_in");
        Long refreshExpiresIn = data.getLong("refresh_token_expires_in");
        popAccessTokenExpiresAt = accessExpiresIn == null ? 0L : now + accessExpiresIn * 1000L;
        popRefreshTokenExpiresAt = refreshExpiresIn == null ? 0L : now + refreshExpiresIn * 1000L;
        log.info("POP OAuth token persisted, openId:{}, accessTokenExpiresIn:{}s expiresAt:{}, refreshTokenExpiresIn:{}s expiresAt:{}",
                popOpenId, accessExpiresIn, new Date(popAccessTokenExpiresAt),
                refreshExpiresIn, new Date(popRefreshTokenExpiresAt));
        if (accessExpiresIn == null || refreshExpiresIn == null) {
            log.warn("POP token expires_in field missing (accessExpiresIn:{}, refreshExpiresIn:{}), "
                    + "check field names against POP doc, otherwise every query will trigger a refresh",
                    accessExpiresIn, refreshExpiresIn);
        }

        Properties properties = new Properties();
        properties.setProperty("access.token", Objects.toString(popAccessToken, ""));
        properties.setProperty("refresh.token", Objects.toString(popRefreshToken, ""));
        properties.setProperty("open.id", Objects.toString(popOpenId, ""));
        properties.setProperty("access.token.expires.at", String.valueOf(popAccessTokenExpiresAt));
        properties.setProperty("refresh.token.expires.at", String.valueOf(popRefreshTokenExpiresAt));
        configService.saveConfig(POP_OAUTH_CONFIG_FILE, properties);
    }

    private long parseLong(String value, long defaultValue) {
        if (value == null || value.isBlank()) {
            return defaultValue;
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    /**
     * 根据商品货号查询商品信息，主要为了拿到spuId用于查价
     * @param modelNumberList 商品货号
     * @return 商品详细信息
     */
    public List<PoisonItemDO> queryItemByModelNos(List<String> modelNumberList) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("article_numbers", modelNumberList);
        enhanceParams(params);
        String result = HttpUtil.doPost(url + PoisonApiConstant.BATCH_ARTICLE_NUMBER, JSON.toJSONString(params), buildHeaders());
        Result<List<PoisonItemDO>> parseRes = JSON.parseObject(result, new TypeReference<>() {});
        if (parseRes == null || CollectionUtils.isEmpty(parseRes.getData())) {
            log.error("queryItemByModelNos error, msg:{}", result);
            return Collections.emptyList();
        }
        return parseRes.getData();
    }

    private Headers buildHeaders() {
        return Headers.of(
                "Content-Type", "application/json"
        );
    }

    private void enhanceParams(Map<String, Object> params) {
        long timestamp = System.currentTimeMillis();
        String sign = SignUtil.sign(appKey, appSecret, timestamp, params);
        params.put("sign", sign);
        params.put("timestamp", timestamp);
        params.put("app_key", appKey);
    }

    /**
     * 从size字符串中提取尺码数字
     * 例如："灰色 35.5" -> "35.5"，"35.5" -> "35.5"
     */
    private String extractSize(String size) {
        if (size == null || size.isEmpty()) {
            return size;
        }
        size = ShoesUtil.normalizeUnicodeFraction(size);
        java.util.regex.Pattern pattern = java.util.regex.Pattern.compile("\\d+(\\.\\d+|\\s*\\d*/\\d*)?");
        java.util.regex.Matcher matcher = pattern.matcher(size);
        if (matcher.find()) {
            return matcher.group().trim();
        }
        return size;
    }

    @Data
    public static class Result<T> {

        private Integer code;

        private String msg;

        private T data;
    }
}
