package cn.ken.shoes.service;

import cn.ken.shoes.client.EbayApiException;
import cn.ken.shoes.client.EbayQuotaExceededException;
import cn.ken.shoes.client.EbaySellApiClient;
import cn.ken.shoes.client.EbayTradingApiClient;
import cn.ken.shoes.config.EbayProperties;
import cn.ken.shoes.model.ebay.EbayInventoryLocationRequest;
import cn.ken.shoes.model.ebay.EbayListingRequest;
import cn.ken.shoes.model.ebay.EbayListingResult;
import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.LongConsumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Slf4j
@Service
public class EbayListingService {

    private static final int MAX_IDEMPOTENT_WRITE_ATTEMPTS = 5;
    private static final Pattern SINGLE_LISTING_SKU = Pattern.compile("SKU:\\s*([A-Za-z0-9_-]+)");
    private static final Pattern LEADING_SIZE_NUMBER = Pattern.compile("^\\s*(\\d+(?:\\.\\d+)?)");
    private static final Comparator<String> SIZE_ORDER = Comparator.comparing(
            EbayListingService::numericSize, Comparator.nullsLast(Comparator.naturalOrder()));

    private final EbaySellApiClient apiClient;
    private final EbayProperties properties;
    private final EbayPictureService pictureService;
    private final EbayTradingApiClient tradingClient;
    private final LongConsumer retrySleeper;

    @Autowired
    public EbayListingService(EbaySellApiClient apiClient, EbayProperties properties,
                              EbayPictureService pictureService,
                              EbayTradingApiClient tradingClient) {
        this(apiClient, properties, pictureService, tradingClient, EbayListingService::sleep);
    }

    EbayListingService(EbaySellApiClient apiClient, EbayProperties properties,
                       EbayPictureService pictureService, LongConsumer retrySleeper) {
        this(apiClient, properties, pictureService, null, retrySleeper);
    }

    EbayListingService(EbaySellApiClient apiClient, EbayProperties properties,
                       EbayPictureService pictureService, EbayTradingApiClient tradingClient,
                       LongConsumer retrySleeper) {
        this.apiClient = apiClient;
        this.properties = properties;
        this.pictureService = pictureService;
        this.tradingClient = tradingClient;
        this.retrySleeper = retrySleeper;
    }

    public EbayListingResult publish(EbayListingRequest request) {
        List<String> hostedImageUrls = pictureService.hostImages(
                request.getImageUrls(), request.getSku());
        createOrReplaceInventoryItemWithRetry(request, hostedImageUrls);
        JSONObject payload = offerPayload(request);
        OfferSnapshot existing = findOffer(request.getSku(), request.getMarketplaceId());
        String offerId;
        String listingId;
        if (existing == null) {
            offerId = apiClient.createOffer(payload, request.getContentLanguage());
            listingId = publishOfferWithRepair(
                    offerId, request, hostedImageUrls, payload);
        } else {
            offerId = existing.offerId();
            updateOfferWithRetry(
                    offerId, payload, request.getContentLanguage());
            listingId = existing.published()
                    ? existing.listingId()
                    : publishOfferWithRepair(
                    offerId, request, hostedImageUrls, payload);
        }
        return new EbayListingResult(request.getSku(), offerId, listingId, properties.getEnvironment());
    }

    private String publishOfferWithRepair(String offerId, EbayListingRequest request,
                                          List<String> hostedImageUrls,
                                          JSONObject offerPayload) {
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                return apiClient.publishOffer(offerId);
            } catch (EbayApiException e) {
                if (attempt == 3 || !isRetryablePublishFailure(e)) {
                    throw e;
                }
                createOrReplaceInventoryItemWithRetry(request, hostedImageUrls);
                updateOfferWithRetry(
                        offerId, offerPayload, request.getContentLanguage());
                retrySleeper.accept(750L * attempt);
            }
        }
        throw new IllegalStateException("eBay发布重试未返回结果");
    }

    /**
     * 幂等写（PUT 库存项/商品组、更新已有 offer）：eBay 高峰期会对确实存在的资源
     * 偶发返回 25710（404），重试即可恢复。
     */
    private boolean isRetryableIdempotentWriteFailure(EbayApiException error) {
        String message = error.getMessage();
        return isRetryablePublishFailure(error)
                || (message != null && message.contains("25710:"));
    }

    private boolean isRetryablePublishFailure(EbayApiException error) {
        String message = error.getMessage();
        return message != null && (message.contains("25001:")
                || message.contains("25004:")
                || message.contains("25604:")
                || message.contains("HTTP 500"));
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("eBay发布重试被中断", e);
        }
    }

    public List<EbayListingResult> publishGroup(String inventoryItemGroupKey,
                                                List<EbayListingRequest> requests) {
        if (requests == null || requests.isEmpty()) {
            throw new IllegalArgumentException("多尺码商品至少需要一个尺码");
        }
        List<EbayListingRequest> variants = List.copyOf(requests);
        JSONObject existingGroup = apiClient.getInventoryItemGroup(inventoryItemGroupKey)
                .orElse(null);
        EbayListingRequest first = variants.getFirst();
        Set<String> incomingSkus = skusOf(variants);
        // 历史组里只保留仍在架且有库存的 SKU；库存为 0 但仍 PUBLISHED 的历史 SKU
        // 默认不带入（避免 25082），但在同尺码复用或 25604 Multi-SKU 降级保护时按需使用。
        Map<String, OfferSnapshot> retainedGroupOffers = new LinkedHashMap<>();
        Map<String, OfferSnapshot> droppedPublishedOffers = new LinkedHashMap<>();
        // 在架历史 SKU 实际使用的尺码值（读不到时为 null），后面既用来剔除
        // variesBy 里的残留值，也用来识别本次尺码是否和历史 SKU 撞车。
        Map<String, String> retainedSizeValues = new LinkedHashMap<>();
        Map<String, String> droppedSizeValues = new LinkedHashMap<>();
        Map<String, OfferSnapshot> existingOffers = new LinkedHashMap<>();
        if (existingGroup != null) {
            for (String sku : stringValues(existingGroup.getJSONArray("variantSKUs"))) {
                if (incomingSkus.contains(sku)) {
                    continue;
                }
                OfferSnapshot offer = findOffer(sku, first.getMarketplaceId());
                if (offer != null && offer.published() && offer.inStock()) {
                    retainedGroupOffers.put(sku, offer);
                } else if (offer != null && offer.published()) {
                    droppedPublishedOffers.put(sku, offer);
                    log.info("商品组{}中的历史SKU {}库存为0，默认不再带入（同尺码时复用）",
                            inventoryItemGroupKey, sku);
                } else {
                    log.info("商品组{}中的历史SKU {}已下架或未发布，本次不再带入",
                            inventoryItemGroupKey, sku);
                }
            }
            if (!retainedGroupOffers.isEmpty() || !droppedPublishedOffers.isEmpty()) {
                ExistingVariation existingVariation = existingVariation(existingGroup);
                if (!retainedGroupOffers.isEmpty()) {
                    for (String sku : retainedGroupOffers.keySet()) {
                        retainedSizeValues.put(sku, inventoryItemSizeValue(sku, existingVariation.name()));
                    }
                    // EU 码换算出的美码可能和组里已在架的 USM 码一样（EU38 与 USM5.5），
                    // 同一尺码值在组里只能出现一次，这时直接更新那条在架 SKU。
                    reuseSkusWithSameSize(variants, existingVariation.name(), retainedSizeValues);
                    incomingSkus = skusOf(variants);
                    for (String sku : incomingSkus) {
                        OfferSnapshot reused = retainedGroupOffers.remove(sku);
                        if (reused != null) {
                            existingOffers.put(sku, reused);
                            retainedSizeValues.remove(sku);
                        }
                    }
                }
                if (!droppedPublishedOffers.isEmpty()
                        && hasIncomingSizeInExistingVariation(
                                variants, existingVariation, existingOffers.keySet())) {
                    // 组里有库存为 0 但仍 PUBLISHED 的历史 SKU，且本次提交的尺码值落在历史
                    // variesBy 中：检查并复用同尺码历史 SKU，避免新建同码 SKU 导致 25013 重复尺码。
                    for (String sku : droppedPublishedOffers.keySet()) {
                        droppedSizeValues.put(sku, inventoryItemSizeValue(sku, existingVariation.name()));
                    }
                    reuseSkusWithSameSize(variants, existingVariation.name(), droppedSizeValues);
                    incomingSkus = skusOf(variants);
                    for (String sku : incomingSkus) {
                        OfferSnapshot reused = droppedPublishedOffers.remove(sku);
                        if (reused != null) {
                            existingOffers.put(sku, reused);
                            droppedSizeValues.remove(sku);
                        }
                    }
                }
            }
        }
        for (String sku : incomingSkus) {
            if (existingOffers.containsKey(sku)) {
                continue;
            }
            OfferSnapshot offer = findOffer(sku, first.getMarketplaceId());
            if (offer != null) {
                existingOffers.put(sku, offer);
            }
        }
        boolean anyLiveOffer = !retainedGroupOffers.isEmpty()
                || existingOffers.values().stream().anyMatch(OfferSnapshot::published);
        if (existingGroup != null && !anyLiveOffer) {
            // 整组都已下架：旧组只剩作废尺码，删掉后按全新商品处理。
            log.info("商品组{}已无在架SKU，删除旧组后重新创建", inventoryItemGroupKey);
            apiClient.deleteInventoryItemGroup(inventoryItemGroupKey);
            existingGroup = null;
            droppedPublishedOffers.clear();
            droppedSizeValues.clear();
        }
        // 单尺码也统一走商品组：先前单尺码直接发单品 listing，之后再补尺码时
        // eBay 会报 25704（SKU 已是单品 listing），同一货号就散成多个 listing。
        GroupAspects groupAspects = validateAndResolveGroupAspects(variants, existingGroup);
        List<String> liveImages = liveGroupImages(existingGroup);
        List<String> hostedImageUrls = liveImages.isEmpty()
                ? pictureService.hostImages(first.getImageUrls(), inventoryItemGroupKey)
                : liveImages;
        Set<String> allGroupSkus = new LinkedHashSet<>(retainedGroupOffers.keySet());
        allGroupSkus.addAll(incomingSkus);
        OfferSnapshot publishedGroupOffer = existingOffers.values().stream()
                .filter(OfferSnapshot::published)
                .findFirst()
                .orElseGet(() -> retainedGroupOffers.values().stream().findFirst().orElse(null));

        // 已在架的组里若有尺码脱离了 listing，写库存项会报 25604/25013。这类尺码
        // 先记下，等整组重新发布把它们挂回 listing 后再补写。
        List<EbayListingRequest> detachedItems = new ArrayList<>();
        EbayApiException detachedFailure = null;
        for (EbayListingRequest variant : variants) {
            if (publishedGroupOffer == null) {
                createOrReplaceInventoryItemWithRetry(variant, hostedImageUrls);
                continue;
            }
            try {
                createOrReplaceInventoryItemOnPublishedGroup(variant, hostedImageUrls);
            } catch (EbayApiException e) {
                if (!isDetachedInventoryFailure(e)) {
                    throw e;
                }
                log.warn("商品组{}中的SKU {}库存项写入失败（尺码已脱离listing），稍后整组重新发布",
                        inventoryItemGroupKey, variant.getSku());
                detachedItems.add(variant);
                detachedFailure = e;
            }
        }
        JSONObject groupPayload = inventoryGroupPayload(
                variants, groupAspects, hostedImageUrls, existingGroup,
                allGroupSkus, retainedSizeValues);
        JSONObject activeGroupPayload = groupPayload;
        boolean bridgeGroupUsed = false;
        boolean groupWriteDeferred = false;
        if (publishedGroupOffer == null) {
            createOrReplaceInventoryItemGroupWithRetry(
                    inventoryItemGroupKey, groupPayload, first.getContentLanguage());
        } else {
            try {
                retryIdempotentWrite(() -> apiClient.createOrReplaceInventoryItemGroup(
                        inventoryItemGroupKey, groupPayload, first.getContentLanguage()),
                        e -> isDetachedInventoryFailure(e) || isMultiToSingleSkuFailure(e));
            } catch (EbayApiException e) {
                if (isMultiToSingleSkuFailure(e) && !droppedPublishedOffers.isEmpty()) {
                    // 剔除库存为 0 的已发布历史 SKU 后，在新尺码发布前组内已发布 SKU 只剩 1 个，
                    // eBay 拒绝把 Multi-SKU 刊登降级为单 SKU（25604）。先临时保留这些不撞码的
                    // 历史 SKU 完成写组，等新尺码发布后再切回精简组。
                    log.warn("商品组{}剔除0库存SKU后触发25604多变体降单品限制，临时保留历史SKU写组待新尺码发布后清理",
                            inventoryItemGroupKey);
                    activeGroupPayload = buildBridgeGroupPayload(
                            variants, groupAspects, hostedImageUrls, existingGroup,
                            allGroupSkus, retainedSizeValues,
                            droppedPublishedOffers, droppedSizeValues);
                    createOrReplaceInventoryItemGroupWithRetry(
                            inventoryItemGroupKey, activeGroupPayload, first.getContentLanguage());
                    bridgeGroupUsed = true;
                } else if (isDetachedInventoryFailure(e)) {
                    // 整组 offer 数量都被清零时 eBay 连商品组也拒绝写入（25004），
                    // 先写回 offer 数量、整组重新发布后再补写。
                    log.warn("商品组{}写入失败（listing尺码已全部脱离），稍后整组重新发布",
                            inventoryItemGroupKey);
                    groupWriteDeferred = true;
                    detachedFailure = e;
                } else {
                    throw e;
                }
            }
        }

        boolean listingAlreadyPublished = publishedGroupOffer != null;
        String existingListingId = publishedGroupOffer == null
                ? null : publishedGroupOffer.listingId();
        Map<String, String> offerIds = new LinkedHashMap<>();
        Map<String, String> listingIds = new LinkedHashMap<>();
        List<PendingOffer> pendingOffers = new ArrayList<>();
        Map<String, EbayListingRequest> detachedOffers = new LinkedHashMap<>();
        for (EbayListingRequest variant : variants) {
            OfferSnapshot existing = existingOffers.get(variant.getSku());
            String offerId = null;
            if (existing == null) {
                try {
                    offerId = apiClient.createOffer(
                            offerPayload(variant), variant.getContentLanguage());
                } catch (EbayApiException e) {
                    // 查询 offer 偶发返回空（eBay 索引延迟/临时故障），offer 实际已存在：
                    // 重新查到后按已有 offer 更新。
                    existing = isOfferAlreadyExists(e)
                            ? findOffer(variant.getSku(), variant.getMarketplaceId()) : null;
                    if (existing == null) {
                        throw e;
                    }
                    log.warn("商品组{}中的SKU {}的offer已存在但先前未查到，改为更新",
                            inventoryItemGroupKey, variant.getSku());
                }
            }
            if (existing == null) {
                pendingOffers.add(new PendingOffer(variant.getSku(), offerId));
            } else {
                offerId = existing.offerId();
                try {
                    updateOfferWithRetry(
                            offerId, offerPayload(variant), variant.getContentLanguage());
                } catch (EbayApiException e) {
                    if (!existing.published()
                            || (!isDetachedVariationFailure(e) && !isVariationSpecificsMismatch(e))) {
                        throw e;
                    }
                    // 库存曾被清零的尺码会被 eBay 从 listing 上静默移除，offer 却仍是
                    // PUBLISHED；此时单独更新 offer 会报 25013（但新数量已写入 offer）。
                    // 先收集起来，所有尺码处理完后整组重新发布一次把它们挂回 listing。
                    log.warn("商品组{}中的SKU {}已脱离listing，稍后整组重新发布",
                            inventoryItemGroupKey, variant.getSku());
                    detachedOffers.put(offerId, variant);
                    detachedFailure = e;
                }
                if (existing.published()) {
                    listingIds.put(variant.getSku(), existing.listingId());
                } else {
                    pendingOffers.add(new PendingOffer(variant.getSku(), offerId));
                }
            }
            offerIds.put(variant.getSku(), offerId);
        }

        boolean pendingPublishedEarly = false;
        if (bridgeGroupUsed && listingAlreadyPublished && !pendingOffers.isEmpty()) {
            // 先把新尺码发布到在售刊登，让刊登具备 >=2 个有库存尺码后再切回精简组（去除 0 库存旧 SKU）。
            try {
                existingListingId = publishPendingOffers(
                        inventoryItemGroupKey, activeGroupPayload, first, variants,
                        hostedImageUrls, detachedItems, detachedOffers,
                        pendingOffers, listingIds, existingListingId);
            } catch (EbayApiException e) {
                if (!isSingleSkuListingConflict(e)) {
                    throw e;
                }
                existingListingId = republishAfterWithdrawingSingleListings(
                        e, inventoryItemGroupKey, activeGroupPayload, first, offerIds, allGroupSkus.size());
                listingIds.clear();
            }
            pendingPublishedEarly = true;
            if (allGroupSkus.size() >= 2 && tryReplaceCleanGroup(
                    inventoryItemGroupKey, groupPayload, first.getContentLanguage())) {
                activeGroupPayload = groupPayload;
                bridgeGroupUsed = false;
            }
        }

        if (!detachedOffers.isEmpty() || !detachedItems.isEmpty() || groupWriteDeferred) {
            String reboundListingId = reattachDetachedOffers(inventoryItemGroupKey, activeGroupPayload, first,
                    variants, detachedItems, hostedImageUrls, detachedOffers, groupWriteDeferred,
                    detachedFailure, existingListingId);
            if (reboundListingId != null && !reboundListingId.equals(existingListingId)) {
                existingListingId = reboundListingId;
                listingIds.clear();
            }
            if (bridgeGroupUsed && allGroupSkus.size() >= 2 && tryReplaceCleanGroup(
                    inventoryItemGroupKey, groupPayload, first.getContentLanguage())) {
                activeGroupPayload = groupPayload;
                bridgeGroupUsed = false;
            }
        }

        if (!pendingPublishedEarly) {
            try {
                if (listingAlreadyPublished) {
                    existingListingId = publishPendingOffers(
                            inventoryItemGroupKey, activeGroupPayload, first, variants,
                            hostedImageUrls, detachedItems, detachedOffers,
                            pendingOffers, listingIds, existingListingId);
                } else {
                    existingListingId = publishGroupWithMismatchRecovery(
                            inventoryItemGroupKey, activeGroupPayload, first, variants,
                            hostedImageUrls, detachedItems, detachedOffers, existingListingId);
                }
            } catch (EbayApiException e) {
                if (!isSingleSkuListingConflict(e)) {
                    throw e;
                }
                existingListingId = republishAfterWithdrawingSingleListings(
                        e, inventoryItemGroupKey, activeGroupPayload, first, offerIds, allGroupSkus.size());
                listingIds.clear();
            }
        }

        List<EbayListingResult> results = new ArrayList<>(variants.size());
        for (EbayListingRequest variant : variants) {
            results.add(new EbayListingResult(
                    variant.getSku(),
                    offerIds.get(variant.getSku()),
                    firstNonBlank(listingIds.get(variant.getSku()), existingListingId),
                    properties.getEnvironment()));
        }
        return List.copyOf(results);
    }

    private Set<String> skusOf(List<EbayListingRequest> variants) {
        return new LinkedHashSet<>(variants.stream()
                .map(EbayListingRequest::getSku)
                .toList());
    }

    /**
     * 本次提交的尺码若与组里某个在架 SKU 的尺码值相同，改为复用那个 SKU：
     * 后续会覆盖它的库存项并更新 offer 的价格/数量，而不是再建一个同码 SKU。
     */
    private void reuseSkusWithSameSize(List<EbayListingRequest> variants, String varyingName,
                                       Map<String, String> retainedSizeValues) {
        for (EbayListingRequest variant : variants) {
            List<String> value = effectiveAspects(variant).get(varyingName);
            if (value == null || value.size() != 1 || value.getFirst().isBlank()) {
                continue;
            }
            for (Map.Entry<String, String> retained : retainedSizeValues.entrySet()) {
                if (value.getFirst().equals(retained.getValue())
                        && !retained.getKey().equals(variant.getSku())) {
                    log.info("尺码{}已由在架SKU {}占用，本次SKU {}改为更新该SKU",
                            value.getFirst(), retained.getKey(), variant.getSku());
                    variant.setSku(retained.getKey());
                    break;
                }
            }
        }
    }

    /** 读取库存项实际使用的变体属性值；读不到或值不唯一时返回 null。 */
    private String inventoryItemSizeValue(String sku, String aspectName) {
        Optional<JSONObject> item;
        try {
            item = apiClient.getInventoryItem(sku);
        } catch (RuntimeException e) {
            log.warn("读取eBay库存项失败，保留其历史尺码, sku:{}", sku, e);
            return null;
        }
        if (item.isEmpty()) {
            return null;
        }
        List<String> value = aspectValues(item.get(), aspectName);
        return value.size() == 1 && !value.getFirst().isBlank() ? value.getFirst() : null;
    }

    /**
     * eBay 25704：组里某个 SKU 早先被当成单品 listing 发布过，不能再进多尺码
     * listing。把那条单品 offer 下架后整组重新发布，让所有尺码回到同一个 listing。
     */
    private String republishAfterWithdrawingSingleListings(EbayApiException error,
                                                           String inventoryItemGroupKey,
                                                           JSONObject groupPayload,
                                                           EbayListingRequest first,
                                                           Map<String, String> offerIds,
                                                           int maxAttempts) {
        EbayApiException current = error;
        for (int attempt = 0; attempt < Math.max(1, maxAttempts); attempt++) {
            String sku = conflictingSku(current);
            String offerId = sku == null ? null : offerIds.get(sku);
            if (offerId == null && sku != null) {
                OfferSnapshot offer = findOffer(sku, first.getMarketplaceId());
                offerId = offer == null ? null : offer.offerId();
            }
            if (offerId == null) {
                throw current;
            }
            log.warn("商品组{}中的SKU {}已是单品listing，下架该offer {}后整组重新发布",
                    inventoryItemGroupKey, sku, offerId);
            apiClient.withdrawOffer(offerId);
            try {
                return publishGroupWithRepair(inventoryItemGroupKey, groupPayload, first);
            } catch (EbayApiException e) {
                if (!isSingleSkuListingConflict(e)) {
                    throw e;
                }
                current = e;
            }
        }
        throw current;
    }

    private boolean isSingleSkuListingConflict(EbayApiException error) {
        String message = error.getMessage();
        return message != null && message.contains("25704:");
    }

    private boolean isOfferAlreadyExists(EbayApiException error) {
        String message = error.getMessage();
        return message != null && message.contains("25002:")
                && message.contains("Offer entity already exists");
    }

    private boolean isDetachedVariationFailure(EbayApiException error) {
        String message = error.getMessage();
        return message != null && message.contains("25013:")
                && message.contains("Missing name in the variation specifics");
    }

    private boolean isVariationSpecificsMismatch(EbayApiException error) {
        String message = error.getMessage();
        return message != null && message.contains("25013:")
                && message.contains("Variation Specifics provided does not match");
    }

    private boolean isMultiToSingleSkuFailure(EbayApiException error) {
        String message = error.getMessage();
        return message != null && message.contains("25604:")
                && message.contains("Multi-SKU to single SKU");
    }

    private boolean hasIncomingSizeInExistingVariation(List<EbayListingRequest> variants,
                                                       ExistingVariation existingVariation,
                                                       Set<String> alreadyMatchedSkus) {
        if (existingVariation.values().isEmpty()) {
            return false;
        }
        Set<String> existingValues = new LinkedHashSet<>(existingVariation.values());
        for (EbayListingRequest variant : variants) {
            if (alreadyMatchedSkus.contains(variant.getSku())) {
                continue;
            }
            List<String> value = effectiveAspects(variant).get(existingVariation.name());
            if (value != null && value.size() == 1 && existingValues.contains(value.getFirst())) {
                return true;
            }
        }
        return false;
    }

    private JSONObject buildBridgeGroupPayload(List<EbayListingRequest> variants,
                                               GroupAspects groupAspects,
                                               List<String> hostedImageUrls,
                                               JSONObject existingGroup,
                                               Set<String> allGroupSkus,
                                               Map<String, String> retainedSizeValues,
                                               Map<String, OfferSnapshot> droppedPublishedOffers,
                                               Map<String, String> droppedSizeValues) {
        Set<String> bridgeSkus = new LinkedHashSet<>(allGroupSkus);
        Map<String, String> bridgeSizeValues = new LinkedHashMap<>(retainedSizeValues);
        Set<String> occupiedSizes = new LinkedHashSet<>(groupAspects.values());
        retainedSizeValues.values().stream()
                .filter(Objects::nonNull)
                .forEach(occupiedSizes::add);
        for (String sku : droppedPublishedOffers.keySet()) {
            String sizeValue = droppedSizeValues.containsKey(sku)
                    ? droppedSizeValues.get(sku)
                    : inventoryItemSizeValue(sku, groupAspects.varyingName());
            droppedSizeValues.put(sku, sizeValue);
            if (sizeValue != null && occupiedSizes.contains(sizeValue)) {
                continue;
            }
            bridgeSkus.add(sku);
            bridgeSizeValues.put(sku, sizeValue);
            if (sizeValue != null) {
                occupiedSizes.add(sizeValue);
            }
        }
        return inventoryGroupPayload(
                variants, groupAspects, hostedImageUrls, existingGroup,
                bridgeSkus, bridgeSizeValues);
    }

    private boolean tryReplaceCleanGroup(String inventoryItemGroupKey,
                                         JSONObject cleanGroupPayload,
                                         String contentLanguage) {
        try {
            apiClient.createOrReplaceInventoryItemGroup(
                    inventoryItemGroupKey, cleanGroupPayload, contentLanguage);
            return true;
        } catch (EbayApiException e) {
            if (isMultiToSingleSkuFailure(e)) {
                log.warn("商品组{}切回精简组仍报25604，保留过渡组: {}",
                        inventoryItemGroupKey, e.getMessage());
                return false;
            }
            throw e;
        }
    }

    private String publishPendingOffers(String inventoryItemGroupKey,
                                        JSONObject groupPayload,
                                        EbayListingRequest first,
                                        List<EbayListingRequest> variants,
                                        List<String> hostedImageUrls,
                                        List<EbayListingRequest> detachedItems,
                                        Map<String, EbayListingRequest> detachedOffers,
                                        List<PendingOffer> pendingOffers,
                                        Map<String, String> listingIds,
                                        String existingListingId) {
        for (PendingOffer pending : pendingOffers) {
            String listingId;
            try {
                listingId = apiClient.publishOffer(pending.offerId());
            } catch (EbayApiException e) {
                if (!isOfferNotAvailable(e)) {
                    throw e;
                }
                // 已属于商品组的 offer 单独发布时 eBay 偶发报 25713，
                // 整组发布会把组里所有未发布的尺码一起挂到 listing 上。
                log.warn("商品组{}中的SKU {}单独发布报25713，改为整组发布",
                        inventoryItemGroupKey, pending.sku());
                String republishedId = publishGroupWithMismatchRecovery(
                        inventoryItemGroupKey, groupPayload, first, variants,
                        hostedImageUrls, detachedItems, detachedOffers, existingListingId);
                if (republishedId != null && !republishedId.equals(existingListingId)) {
                    listingIds.clear();
                } else {
                    for (PendingOffer rest : pendingOffers) {
                        listingIds.remove(rest.sku());
                    }
                }
                return republishedId;
            }
            listingIds.put(pending.sku(), listingId);
            if (existingListingId == null) {
                existingListingId = listingId;
            }
        }
        return existingListingId;
    }

    /**
     * 把脱离 listing 的已发布尺码挂回去：eBay 只在整组发布时才会重新纳入库存
     * 已恢复的变体，所以所有 offer 数量写好后整组发布一次，再补一次 offer 更新
     * 确认价格和数量都已落到 listing 上。若遇到脱钩重上架刊登导致的 25013 变体属性不匹配，
     * 结束该旧刊登并用 Inventory API 重建新刊登，返回新刊登号。
     */
    private String reattachDetachedOffers(String inventoryItemGroupKey,
                                          JSONObject groupPayload,
                                          EbayListingRequest first,
                                          List<EbayListingRequest> variants,
                                          List<EbayListingRequest> detachedItems,
                                          List<String> hostedImageUrls,
                                          Map<String, EbayListingRequest> detachedOffers,
                                          boolean groupWriteDeferred,
                                          EbayApiException originalFailure,
                                          String existingListingId) {
        log.warn("商品组{}有{}个库存项、{}个offer已脱离listing，整组重新发布",
                inventoryItemGroupKey, detachedItems.size(), detachedOffers.size());
        if (groupWriteDeferred && tryWriteGroupBeforeRepublish(
                inventoryItemGroupKey, groupPayload, first)) {
            // offer 数量已经写回，组也写进去了：直接用新组发布，避免用线上那份
            // 过期的组（尺码值和组内 SKU 对不上）发布而报 25013。
            groupWriteDeferred = false;
        }
        String publishedListingId;
        try {
            publishedListingId = publishGroupWithRepair(inventoryItemGroupKey, groupPayload, first);
        } catch (EbayApiException e) {
            if (!isVariationSpecificsMismatch(e)) {
                throw e;
            }
            return recoverFromVariationSpecificsMismatch(
                    e, inventoryItemGroupKey, groupPayload, first, variants,
                    hostedImageUrls, detachedItems, detachedOffers, existingListingId);
        }
        if (groupWriteDeferred) {
            createOrReplaceInventoryItemGroupWithRetry(
                    inventoryItemGroupKey, groupPayload, first.getContentLanguage());
        }
        for (EbayListingRequest variant : detachedItems) {
            try {
                createOrReplaceInventoryItemWithRetry(variant, hostedImageUrls);
            } catch (EbayApiException e) {
                EbayApiException failure = new EbayApiException(
                        "尺码" + variant.getSku() + "重新发布后库存项仍写入失败: " + e.getMessage());
                if (originalFailure != null) {
                    failure.addSuppressed(originalFailure);
                }
                throw failure;
            }
        }
        if (groupWriteDeferred) {
            // 商品组的最新内容（新尺码、图片等）要再发布一次才会落到 listing 上。
            publishedListingId = publishGroupWithMismatchRecovery(
                    inventoryItemGroupKey, groupPayload, first, variants,
                    hostedImageUrls, detachedItems, detachedOffers, existingListingId);
        }
        for (Map.Entry<String, EbayListingRequest> entry : detachedOffers.entrySet()) {
            EbayListingRequest variant = entry.getValue();
            try {
                updateOfferWithRetry(entry.getKey(), offerPayload(variant),
                        variant.getContentLanguage());
            } catch (EbayApiException e) {
                if (!isDetachedVariationFailure(e)) {
                    throw e;
                }
                // 整组已经重新发布成功，offer 的价格、数量在第一次更新时就已写入
                // （eBay 报 25013 但数据照样落库），尺码会随整组发布回到 listing。
                // 实测这类尺码线上都在架且价格已更新，不再判为上架失败。
                log.warn("商品组{}中的SKU {}重新发布后更新offer仍报25013，按已发布处理: {}",
                        inventoryItemGroupKey, variant.getSku(), e.getMessage());
            }
        }
        return firstNonBlank(publishedListingId, existingListingId);
    }

    private String publishGroupWithMismatchRecovery(String inventoryItemGroupKey,
                                                    JSONObject groupPayload,
                                                    EbayListingRequest first,
                                                    List<EbayListingRequest> variants,
                                                    List<String> hostedImageUrls,
                                                    List<EbayListingRequest> detachedItems,
                                                    Map<String, EbayListingRequest> detachedOffers,
                                                    String existingListingId) {
        try {
            return publishGroupWithRepair(inventoryItemGroupKey, groupPayload, first);
        } catch (EbayApiException e) {
            if (!isVariationSpecificsMismatch(e)) {
                throw e;
            }
            return recoverFromVariationSpecificsMismatch(
                    e, inventoryItemGroupKey, groupPayload, first, variants,
                    hostedImageUrls, detachedItems, detachedOffers, existingListingId);
        }
    }

    /**
     * 处理 25013「Variation Specifics provided does not match」：
     * 常见于旧刊登曾被 RelistFixedPriceItem 重新上架并与 Inventory offer 脱钩，但 eBay 后台
     * 仍把同一个 inventoryItemGroupKey 关联到那条旧刊登，导致整组发布试图合并进旧刊登时变体属性冲突。
     * 仅在确认冲突刊登属于 RelistFixedPriceItem 产生的脱钩刊登（或全部尺码库存为 0 / 已结束）时，
     * 才结束旧刊登并重建干净的商品组发布；非重上架且仍有货的在售刊登绝不自动下架。
     */
    private String recoverFromVariationSpecificsMismatch(EbayApiException originalError,
                                                         String inventoryItemGroupKey,
                                                         JSONObject groupPayload,
                                                         EbayListingRequest first,
                                                         List<EbayListingRequest> variants,
                                                         List<String> hostedImageUrls,
                                                         List<EbayListingRequest> detachedItems,
                                                         Map<String, EbayListingRequest> detachedOffers,
                                                         String existingListingId) {
        if (tradingClient == null) {
            throw originalError;
        }
        String conflictListingId = existingListingId;
        if (conflictListingId == null || conflictListingId.isBlank()) {
            for (EbayListingRequest variant : variants) {
                OfferSnapshot snapshot = findOffer(variant.getSku(), first.getMarketplaceId());
                if (snapshot != null && snapshot.listingId() != null && !snapshot.listingId().isBlank()) {
                    conflictListingId = snapshot.listingId();
                    break;
                }
            }
        }
        if (conflictListingId == null || conflictListingId.isBlank()) {
            throw originalError;
        }
        EbayTradingApiClient.SellerListing live;
        try {
            live = tradingClient.getItem(conflictListingId);
        } catch (EbayQuotaExceededException quota) {
            throw quota;
        } catch (RuntimeException ex) {
            log.warn("商品组{}发生25013变体冲突，读取冲突刊登{}失败，保留原错误: {}",
                    inventoryItemGroupKey, conflictListingId, ex.getMessage());
            throw originalError;
        }
        boolean alreadyEnded = live == null || !live.active();
        boolean relisted = live != null && live.relistParentId() != null && !live.relistParentId().isBlank();
        boolean allOutOfStock = live != null && !live.variations().isEmpty()
                && live.variations().stream().allMatch(v -> v.available() <= 0);
        if (!alreadyEnded && !relisted && !allOutOfStock) {
            log.warn("商品组{}冲突刊登{}非重上架产生且仍有库存，不自动下架",
                    inventoryItemGroupKey, conflictListingId);
            throw originalError;
        }
        if (!alreadyEnded) {
            log.warn("商品组{}整组发布遇25013变体冲突，冲突刊登{}为{}，结束旧刊登后重建发布",
                    inventoryItemGroupKey, conflictListingId,
                    relisted ? "RelistFixedPriceItem重上架刊登(parent=" + live.relistParentId() + ")" : "全0库存刊登");
            List<EbayTradingApiClient.EndItemResult> endResults = tradingClient.endItems(List.of(conflictListingId));
            EbayTradingApiClient.EndItemResult endResult = endResults.isEmpty() ? null : endResults.getFirst();
            if (endResult == null || (!endResult.ended() && !endResult.alreadyEnded())) {
                log.warn("商品组{}结束冲突刊登{}失败: {}",
                        inventoryItemGroupKey, conflictListingId,
                        endResult == null ? "无返回" : endResult.error());
                throw originalError;
            }
            retrySleeper.accept(1000L);
        } else {
            log.warn("商品组{}整组发布遇25013变体冲突，冲突刊登{}已结束，重建商品组后重新发布",
                    inventoryItemGroupKey, conflictListingId);
        }
        try {
            apiClient.deleteInventoryItemGroup(inventoryItemGroupKey);
        } catch (EbayApiException deleteErr) {
            if (deleteErr.getMessage() == null || !deleteErr.getMessage().contains("HTTP 404")) {
                throw deleteErr;
            }
        }
        for (EbayListingRequest variant : detachedItems) {
            createOrReplaceInventoryItemWithRetry(variant, hostedImageUrls);
        }
        createOrReplaceInventoryItemGroupWithRetry(
                inventoryItemGroupKey, groupPayload, first.getContentLanguage());
        for (Map.Entry<String, EbayListingRequest> entry : detachedOffers.entrySet()) {
            EbayListingRequest variant = entry.getValue();
            updateOfferWithRetry(entry.getKey(), offerPayload(variant), variant.getContentLanguage());
        }
        try {
            return publishGroupWithRepair(inventoryItemGroupKey, groupPayload, first);
        } catch (EbayApiException retryErr) {
            if (!isRetryablePublishFailure(retryErr) && !isVariationSpecificsMismatch(retryErr)) {
                throw retryErr;
            }
            retrySleeper.accept(1500L);
            return publishGroupWithRepair(inventoryItemGroupKey, groupPayload, first);
        }
    }

    private boolean tryWriteGroupBeforeRepublish(String inventoryItemGroupKey,
                                                 JSONObject groupPayload,
                                                 EbayListingRequest first) {
        try {
            apiClient.createOrReplaceInventoryItemGroup(
                    inventoryItemGroupKey, groupPayload, first.getContentLanguage());
            return true;
        } catch (EbayApiException e) {
            if (!isDetachedInventoryFailure(e)) {
                throw e;
            }
            log.warn("商品组{}重新发布前写组仍失败，先发布后再写: {}",
                    inventoryItemGroupKey, e.getMessage());
            return false;
        }
    }

    /**
     * 已在架商品组的库存项写入：25604/25004/25013 说明尺码脱离了 listing，重试无用，
     * 直接交给调用方在整组重新发布后补写；其余临时错误照常重试。
     */
    private void createOrReplaceInventoryItemOnPublishedGroup(
            EbayListingRequest request, List<String> hostedImageUrls) {
        retryIdempotentWrite(() -> apiClient.createOrReplaceInventoryItem(
                request.getSku(), inventoryPayload(request, hostedImageUrls),
                request.getContentLanguage()), this::isDetachedInventoryFailure);
    }

    private boolean isOfferNotAvailable(EbayApiException error) {
        String message = error.getMessage();
        return message != null && message.contains("25713:");
    }

    private boolean isDetachedInventoryFailure(EbayApiException error) {
        String message = error.getMessage();
        if (message == null || isMultiToSingleSkuFailure(error)) {
            return false;
        }
        // 25004：整组 offer 数量都被清零，eBay 拒绝写库存项，同样需要先把 offer
        // 数量写回再整组重新发布。
        return message.contains("25604:")
                || message.contains("25004:")
                || isDetachedVariationFailure(error)
                || isVariationSpecificsMismatch(error);
    }

    private String conflictingSku(EbayApiException error) {
        String message = error.getMessage();
        if (message == null) {
            return null;
        }
        Matcher matcher = SINGLE_LISTING_SKU.matcher(message);
        return matcher.find() ? matcher.group(1) : null;
    }

    /**
     * 整组发布。eBay 偶发会把某个商品组的服务端状态弄坏，此后该组的整组发布
     * 永远只回 25001（内部错误），而组内数据本身完全合法——把组删掉再用同一个
     * key 和同样的 payload 重建即可恢复。这里对 25001 做一次这样的自愈重试。
     */
    private String publishGroupWithRepair(String inventoryItemGroupKey,
                                          JSONObject groupPayload,
                                          EbayListingRequest first) {
        try {
            return apiClient.publishOfferByInventoryItemGroup(
                    inventoryItemGroupKey, first.getMarketplaceId());
        } catch (EbayApiException e) {
            if (!isCorruptedGroupFailure(e)) {
                throw e;
            }
            log.warn("商品组{}整组发布返回25001，删除并重建该组后重试", inventoryItemGroupKey, e);
            apiClient.deleteInventoryItemGroup(inventoryItemGroupKey);
            createOrReplaceInventoryItemGroupWithRetry(
                    inventoryItemGroupKey, groupPayload, first.getContentLanguage());
            return apiClient.publishOfferByInventoryItemGroup(
                    inventoryItemGroupKey, first.getMarketplaceId());
        }
    }

    private boolean isCorruptedGroupFailure(EbayApiException error) {
        String message = error.getMessage();
        return message != null && message.contains("25001:");
    }

    private void createOrReplaceInventoryItemWithRetry(
            EbayListingRequest request, List<String> hostedImageUrls) {
        retryIdempotentWrite(() -> apiClient.createOrReplaceInventoryItem(
                request.getSku(), inventoryPayload(request, hostedImageUrls),
                request.getContentLanguage()));
    }

    private void createOrReplaceInventoryItemGroupWithRetry(
            String inventoryItemGroupKey, JSONObject payload, String contentLanguage) {
        retryIdempotentWrite(() -> apiClient.createOrReplaceInventoryItemGroup(
                inventoryItemGroupKey, payload, contentLanguage));
    }

    private void updateOfferWithRetry(
            String offerId, JSONObject payload, String contentLanguage) {
        retryIdempotentWrite(() -> apiClient.updateOffer(
                offerId, payload, contentLanguage));
    }

    private void retryIdempotentWrite(Runnable operation) {
        retryIdempotentWrite(operation, ignored -> false);
    }

    private void retryIdempotentWrite(Runnable operation,
                                      java.util.function.Predicate<EbayApiException> stopRetrying) {
        for (int attempt = 1; attempt <= MAX_IDEMPOTENT_WRITE_ATTEMPTS; attempt++) {
            try {
                operation.run();
                return;
            } catch (EbayApiException e) {
                if (attempt == MAX_IDEMPOTENT_WRITE_ATTEMPTS
                        || !isRetryableIdempotentWriteFailure(e) || stopRetrying.test(e)) {
                    throw e;
                }
                retrySleeper.accept(750L * attempt);
            }
        }
    }

    /**
     * 只替换已在架商品组的图片：组和组内每个库存项都改成新的 eBay 托管图，其它字段保持 eBay 上的原值。
     *
     * @return 实际更新的库存项数量；商品组不存在或已无库存项时返回 -1
     */
    public int replaceGroupImages(String inventoryItemGroupKey, List<String> sourceImageUrls,
                                  String contentLanguage) {
        JSONObject group = apiClient.getInventoryItemGroup(inventoryItemGroupKey).orElse(null);
        if (group == null) {
            return -1;
        }
        List<String> skus = stringValues(group.getJSONArray("variantSKUs"));
        if (skus.isEmpty()) {
            return -1;
        }
        List<String> hosted = pictureService.hostImages(sourceImageUrls, inventoryItemGroupKey);
        JSONArray hostedArray = JSON.parseArray(JSON.toJSONString(hosted));
        int updated = 0;
        for (String sku : skus) {
            JSONObject item = apiClient.getInventoryItem(sku).orElse(null);
            if (item == null || item.getJSONObject("product") == null) {
                continue;
            }
            JSONObject payload = new JSONObject(true);
            for (String field : List.of("availability", "condition", "conditionDescription",
                    "packageWeightAndSize", "product")) {
                if (item.containsKey(field)) {
                    payload.put(field, item.get(field));
                }
            }
            payload.getJSONObject("product").put("imageUrls", hostedArray);
            retryIdempotentWrite(() -> apiClient.createOrReplaceInventoryItem(
                    sku, payload, contentLanguage));
            updated++;
        }
        JSONObject groupPayload = new JSONObject(true);
        for (String field : List.of("title", "subtitle", "description", "aspects",
                "variantSKUs", "variesBy", "videoIds")) {
            if (group.containsKey(field)) {
                groupPayload.put(field, group.get(field));
            }
        }
        groupPayload.put("imageUrls", hostedArray);
        createOrReplaceInventoryItemGroupWithRetry(inventoryItemGroupKey, groupPayload, contentLanguage);
        return updated;
    }

    /** 读取商品组当前在 eBay 上的数据；不存在时返回空。 */
    public java.util.Optional<JSONObject> getGroup(String inventoryItemGroupKey) {
        return apiClient.getInventoryItemGroup(inventoryItemGroupKey);
    }

    /**
     * 只改已在架商品组的标题：其它字段保持 eBay 上的原值，eBay 会同步修改在线 listing。
     */
    public void replaceGroupTitle(String inventoryItemGroupKey, JSONObject group, String title,
                                  String contentLanguage) {
        JSONObject groupPayload = new JSONObject(true);
        for (String field : List.of("title", "subtitle", "description", "imageUrls", "aspects",
                "variantSKUs", "variesBy", "videoIds")) {
            if (group.containsKey(field)) {
                groupPayload.put(field, group.get(field));
            }
        }
        groupPayload.put("title", title);
        createOrReplaceInventoryItemGroupWithRetry(inventoryItemGroupKey, groupPayload, contentLanguage);
    }

    /**
     * 只改已在架商品组的属性（Item Specifics）：其它字段保持 eBay 上的原值，eBay 会同步修改在线 listing。
     */
    public void replaceGroupAspects(String inventoryItemGroupKey, JSONObject group, JSONObject aspects,
                                   String contentLanguage) {
        JSONObject groupPayload = new JSONObject(true);
        for (String field : List.of("title", "subtitle", "description", "imageUrls", "aspects",
                "variantSKUs", "variesBy", "videoIds")) {
            if (group.containsKey(field)) {
                groupPayload.put(field, group.get(field));
            }
        }
        groupPayload.put("aspects", aspects);
        createOrReplaceInventoryItemGroupWithRetry(inventoryItemGroupKey, groupPayload, contentLanguage);
    }

    public JSONObject getPrerequisites(String marketplaceId) {
        JSONObject result = new JSONObject(true);
        result.put("environment", properties.getEnvironment());
        result.put("marketplaceId", marketplaceId);
        result.put("locations", apiClient.getInventoryLocations());
        result.put("fulfillmentPolicies", apiClient.getFulfillmentPolicies(marketplaceId));
        result.put("paymentPolicies", apiClient.getPaymentPolicies(marketplaceId));
        result.put("returnPolicies", apiClient.getReturnPolicies(marketplaceId));
        return result;
    }

    public void createInventoryLocation(EbayInventoryLocationRequest request) {
        JSONObject address = new JSONObject(true);
        address.put("addressLine1", request.getAddressLine1());
        putIfPresent(address, "addressLine2", request.getAddressLine2());
        address.put("city", request.getCity());
        address.put("stateOrProvince", request.getStateOrProvince());
        putIfPresent(address, "postalCode", request.getPostalCode());
        address.put("country", request.getCountry());

        JSONObject payload = new JSONObject(true);
        payload.put("name", request.getName());
        payload.put("merchantLocationStatus", "ENABLED");
        payload.put("locationTypes", new JSONArray().fluentAdd("WAREHOUSE"));
        payload.put("location", new JSONObject(true).fluentPut("address", address));
        apiClient.createInventoryLocation(request.getMerchantLocationKey(), payload);
    }

    private JSONObject inventoryPayload(EbayListingRequest request,
                                        List<String> hostedImageUrls) {
        JSONObject shipAvailability = new JSONObject(true)
                .fluentPut("quantity", request.getQuantity());
        JSONObject availability = new JSONObject(true)
                .fluentPut("shipToLocationAvailability", shipAvailability);

        JSONObject product = new JSONObject(true);
        product.put("title", request.getTitle());
        product.put("description", request.getDescription());
        product.put("imageUrls", JSON.parseArray(JSON.toJSONString(hostedImageUrls)));
        JSONObject aspects = JSON.parseObject(JSON.toJSONString(effectiveAspects(request)));
        product.put("aspects", aspects);
        putIfPresent(product, "brand", request.getBrand());
        putIfPresent(product, "mpn", request.getMpn());

        JSONObject payload = new JSONObject(true);
        payload.put("availability", availability);
        payload.put("condition", request.getCondition());
        payload.put("product", product);
        return payload;
    }

    private JSONObject offerPayload(EbayListingRequest request) {
        JSONObject price = new JSONObject(true);
        price.put("currency", request.getCurrency());
        price.put("value", request.getPrice().toPlainString());

        JSONObject policies = new JSONObject(true);
        policies.put("fulfillmentPolicyId", request.getFulfillmentPolicyId());
        policies.put("paymentPolicyId", request.getPaymentPolicyId());
        policies.put("returnPolicyId", request.getReturnPolicyId());

        JSONObject payload = new JSONObject(true);
        payload.put("sku", request.getSku());
        payload.put("marketplaceId", request.getMarketplaceId());
        payload.put("format", "FIXED_PRICE");
        payload.put("listingDuration", "GTC");
        payload.put("availableQuantity", request.getQuantity());
        payload.put("categoryId", request.getCategoryId());
        payload.put("merchantLocationKey", request.getMerchantLocationKey());
        payload.put("listingDescription", request.getDescription());
        payload.put("includeCatalogProductDetails", false);
        payload.put("pricingSummary", new JSONObject(true).fluentPut("price", price));
        payload.put("listingPolicies", policies);
        return payload;
    }

    private JSONObject inventoryGroupPayload(List<EbayListingRequest> variants,
                                             GroupAspects groupAspects,
                                             List<String> hostedImageUrls,
                                             JSONObject existingGroup,
                                             Set<String> groupSkus,
                                             Map<String, String> retainedSizeValues) {
        EbayListingRequest first = variants.getFirst();
        JSONObject payload = new JSONObject(true);
        payload.put("title", first.getTitle());
        payload.put("description", first.getDescription());
        payload.put("imageUrls", JSON.parseArray(JSON.toJSONString(hostedImageUrls)));
        payload.put("variantSKUs", JSON.parseArray(JSON.toJSONString(
                sortedGroupSkus(groupSkus, variants, groupAspects.varyingName(), retainedSizeValues))));
        payload.put("aspects", JSON.parseObject(JSON.toJSONString(groupAspects.common())));
        JSONObject specification = new JSONObject(true);
        specification.put("name", groupAspects.varyingName());
        specification.put("values", JSON.parseArray(JSON.toJSONString(
                mergedVariationValues(existingGroup, groupAspects, retainedSizeValues))));
        JSONObject variesBy = new JSONObject(true);
        variesBy.put("specifications", new JSONArray().fluentAdd(specification));
        payload.put("variesBy", variesBy);
        return payload;
    }

    private List<String> sortedGroupSkus(Set<String> groupSkus,
                                        List<EbayListingRequest> variants,
                                        String varyingName,
                                        Map<String, String> retainedSizeValues) {
        Map<String, String> sizeBySku = new LinkedHashMap<>(retainedSizeValues);
        for (EbayListingRequest variant : variants) {
            sizeBySku.put(variant.getSku(), effectiveAspects(variant).get(varyingName).getFirst());
        }
        // 读不到历史 SKU 的尺码时保留 SKU 顺序，不能把 values 的位置当作 SKU 映射。
        // 尺码选项仍独立排序；这里只调整提交的 SKU 列表，不能改变 Excel 对应的结果顺序。
        if (groupSkus.stream().anyMatch(sku -> sizeBySku.get(sku) == null)) {
            return List.copyOf(groupSkus);
        }
        return groupSkus.stream().sorted(Comparator.comparing(sizeBySku::get, SIZE_ORDER)).toList();
    }

    private static BigDecimal numericSize(String size) {
        if (size == null) {
            return null;
        }
        // eBay 使用数字或 "9 Men/10.5 Women" 标签；按首个尺码排序，保留原始标签。
        Matcher matcher = LEADING_SIZE_NUMBER.matcher(size);
        return matcher.find() ? new BigDecimal(matcher.group(1)) : null;
    }

    private GroupAspects validateAndResolveGroupAspects(List<EbayListingRequest> variants,
                                                        JSONObject existingGroup) {
        EbayListingRequest first = variants.getFirst();
        for (EbayListingRequest variant : variants.subList(1, variants.size())) {
            requireSame(first.getTitle(), variant.getTitle(), "标题");
            requireSame(first.getDescription(), variant.getDescription(), "描述");
            requireSame(first.getImageUrls(), variant.getImageUrls(), "图片");
            requireSame(first.getCondition(), variant.getCondition(), "商品状态");
            requireSame(first.getCategoryId(), variant.getCategoryId(), "类目");
            requireSame(first.getMarketplaceId(), variant.getMarketplaceId(), "站点");
            requireSame(first.getCurrency(), variant.getCurrency(), "币种");
            requireSame(first.getMerchantLocationKey(), variant.getMerchantLocationKey(), "发货地点");
            requireSame(first.getFulfillmentPolicyId(), variant.getFulfillmentPolicyId(), "物流政策");
            requireSame(first.getPaymentPolicyId(), variant.getPaymentPolicyId(), "付款政策");
            requireSame(first.getReturnPolicyId(), variant.getReturnPolicyId(), "退货政策");
            requireSame(first.getContentLanguage(), variant.getContentLanguage(), "语言");
        }

        if (variants.size() == 1) {
            String varyingName = existingGroup != null
                    ? existingVariation(existingGroup).name()
                    : singleVariantSizeAspect(first);
            List<String> value = effectiveAspects(first).get(varyingName);
            if (value == null || value.size() != 1 || value.getFirst().isBlank()) {
                throw new IllegalArgumentException("新增尺码缺少商品组使用的"
                        + varyingName + "属性");
            }
            Map<String, List<String>> common = new LinkedHashMap<>(effectiveAspects(first));
            common.remove(varyingName);
            return new GroupAspects(varyingName, List.of(value.getFirst()), common);
        }

        Map<String, List<String>> firstAspects = effectiveAspects(first);
        Set<String> aspectNames = new LinkedHashSet<>(firstAspects.keySet());
        variants.forEach(variant -> aspectNames.addAll(effectiveAspects(variant).keySet()));
        List<String> varyingNames = aspectNames.stream()
                .filter(name -> variants.stream()
                        .map(variant -> effectiveAspects(variant).get(name))
                        .distinct().count() > 1)
                .toList();
        if (varyingNames.size() != 1) {
            String detected = varyingNames.isEmpty()
                    ? "未识别到尺码属性"
                    : "检测到多个变化属性：" + String.join("、", varyingNames);
            throw new IllegalArgumentException(
                    "同一货号必须且只能按尺码生成变体（" + detected + "）");
        }
        String varyingName = varyingNames.getFirst();
        List<String> values = variants.stream()
                .map(variant -> effectiveAspects(variant).get(varyingName))
                .map(value -> {
                    if (value == null || value.size() != 1 || value.getFirst().isBlank()) {
                        throw new IllegalArgumentException("每个尺码变体必须有一个明确的尺码值");
                    }
                    return value.getFirst();
                })
                .distinct()
                .toList();
        if (values.size() != variants.size()) {
            throw new IllegalArgumentException("同一货号的尺码不能重复");
        }
        Map<String, List<String>> common = new LinkedHashMap<>();
        firstAspects.forEach((name, value) -> {
            if (!varyingName.equals(name)) {
                common.put(name, value);
            }
        });
        return new GroupAspects(varyingName, values, common);
    }

    /** 只有一个尺码且尚无商品组时，用请求里的尺码属性作为变体维度。 */
    private String singleVariantSizeAspect(EbayListingRequest request) {
        Map<String, List<String>> aspects = effectiveAspects(request);
        return aspects.keySet().stream()
                .filter(name -> isUsSizeAspect(name) || isEuSizeAspect(name))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException(
                        "同一货号必须且只能按尺码生成变体（未识别到尺码属性）"));
    }

    private List<String> mergedVariationValues(JSONObject existingGroup,
                                               GroupAspects groupAspects,
                                               Map<String, String> retainedSizeValues) {
        if (existingGroup == null) {
            return groupAspects.values().stream().distinct().sorted(SIZE_ORDER).toList();
        }
        ExistingVariation existingVariation = existingVariation(existingGroup);
        if (!groupAspects.varyingName().equals(existingVariation.name())) {
            throw new IllegalArgumentException("已有商品组的变体属性为"
                    + existingVariation.name() + "，不能改为" + groupAspects.varyingName());
        }
        // 只保留仍被组内其它 SKU 使用的历史值。上一次失败的上架会把作废的
        // 尺码串留在 variesBy 里，累积下来会让后续上架撞上早已不用的值而报错
        // （eBay 25129 报的尺码常常和本次提交的对不上，就是撞了这些残留）。
        LinkedHashSet<String> values = new LinkedHashSet<>(
                variationValuesInUse(existingVariation, retainedSizeValues));
        values.addAll(groupAspects.values());
        return values.stream().sorted(SIZE_ORDER).toList();
    }

    /**
     * 找出历史变体值里仍然有效的部分。
     *
     * <p>依据组内在架历史 SKU 实际在用的变体属性值，只有确认「组内没有任何
     * SKU 还在用」的历史值才会被剔除。有任何 SKU 的尺码没读到（网络抖动、
     * SKU 已删除）时一律保守保留，宁可多留也不误删别人的尺码。
     */
    private List<String> variationValuesInUse(ExistingVariation existingVariation,
                                              Map<String, String> retainedSizeValues) {
        if (existingVariation.values().isEmpty()) {
            return List.of();
        }
        if (retainedSizeValues.containsValue(null)) {
            return existingVariation.values();
        }
        Set<String> inUse = new LinkedHashSet<>(retainedSizeValues.values());
        return existingVariation.values().stream()
                .filter(inUse::contains)
                .toList();
    }

    private List<String> aspectValues(JSONObject inventoryItem, String aspectName) {
        JSONObject product = inventoryItem.getJSONObject("product");
        JSONObject aspects = product == null ? null : product.getJSONObject("aspects");
        return aspects == null ? List.of() : stringValues(aspects.getJSONArray(aspectName));
    }

    private ExistingVariation existingVariation(JSONObject existingGroup) {
        JSONObject variesBy = existingGroup == null
                ? null : existingGroup.getJSONObject("variesBy");
        JSONArray specifications = variesBy == null
                ? null : variesBy.getJSONArray("specifications");
        JSONObject specification = specifications == null || specifications.isEmpty()
                ? null : specifications.getJSONObject(0);
        String name = specification == null ? null : specification.getString("name");
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("已有eBay商品组缺少变体属性");
        }
        return new ExistingVariation(
                name, stringValues(specification.getJSONArray("values")));
    }

    /**
     * 仍在架的商品组已经带着 eBay 托管图片，直接沿用，避免每次补尺码/改库存
     * 都重新调用 UploadSiteHostedPictures 消耗每日额度。整组已下架时
     * existingGroup 已被置空，会重新托管。
     */
    private List<String> liveGroupImages(JSONObject existingGroup) {
        if (existingGroup == null) {
            return List.of();
        }
        List<String> images = stringValues(existingGroup.getJSONArray("imageUrls"));
        return pictureService.allEbayHosted(images) ? images : List.of();
    }

    private List<String> stringValues(JSONArray values) {
        if (values == null || values.isEmpty()) {
            return List.of();
        }
        List<String> result = new ArrayList<>(values.size());
        for (Object value : values) {
            if (value != null && !value.toString().isBlank()) {
                result.add(value.toString());
            }
        }
        return List.copyOf(result);
    }

    private OfferSnapshot findOffer(String sku, String marketplaceId) {
        return apiClient.getOffersBySku(sku).stream()
                .filter(Objects::nonNull)
                .filter(offer -> {
                    String offerMarketplace = offer.getString("marketplaceId");
                    return offerMarketplace == null
                            || marketplaceId.equalsIgnoreCase(offerMarketplace);
                })
                .map(this::offerSnapshot)
                .filter(Objects::nonNull)
                .sorted((left, right) -> Boolean.compare(
                        right.published(), left.published()))
                .findFirst()
                .orElse(null);
    }

    private OfferSnapshot offerSnapshot(JSONObject offer) {
        String offerId = offer.getString("offerId");
        if (offerId == null || offerId.isBlank()) {
            return null;
        }
        boolean published = isPublished(offer);
        String listingId = listingId(offer);
        Integer availableQuantity = offer.getInteger("availableQuantity");
        if (published && listingId == null) {
            JSONObject detail = apiClient.getOffer(offerId);
            listingId = listingId(detail);
            published = isPublished(detail) || published;
            if (availableQuantity == null && detail != null) {
                availableQuantity = detail.getInteger("availableQuantity");
            }
        }
        return new OfferSnapshot(offerId, published, listingId, availableQuantity);
    }

    /**
     * offer 是否还占着一个在售 listing。下架(withdraw)后的 offer 仍会带着旧的
     * listingId，但 listingStatus 已是 ENDED，不能再当成已发布去复用。
     */
    private boolean isPublished(JSONObject offer) {
        if (offer == null) {
            return false;
        }
        JSONObject listing = offer.getJSONObject("listing");
        String listingStatus = firstNonBlank(
                listing == null ? null : listing.getString("listingStatus"),
                offer.getString("listingStatus"));
        if (listingStatus != null) {
            return "ACTIVE".equalsIgnoreCase(listingStatus)
                    || "OUT_OF_STOCK".equalsIgnoreCase(listingStatus);
        }
        return "PUBLISHED".equalsIgnoreCase(offer.getString("status"))
                || listingId(offer) != null;
    }

    private String listingId(JSONObject offer) {
        if (offer == null) {
            return null;
        }
        JSONObject listing = offer.getJSONObject("listing");
        return firstNonBlank(
                offer.getString("listingId"),
                listing == null ? null : listing.getString("listingId"));
    }

    private String firstNonBlank(String first, String second) {
        return first != null && !first.isBlank() ? first : second;
    }

    private Map<String, List<String>> effectiveAspects(EbayListingRequest request) {
        Map<String, List<String>> aspects = new LinkedHashMap<>(request.getAspects());
        if (request.getBrand() != null && !request.getBrand().isBlank()) {
            aspects.put("Brand", List.of(request.getBrand().trim()));
        }
        // Excel continues to accept EU sizes, but taxonomy resolution may add
        // the converted US size required by eBay. Aspect names differ by
        // category (for example "US Shoe Size" vs "US Size"). Only one size
        // aspect may vary in an inventory item group, so keep the eBay-facing
        // US dimension and omit a duplicate EU dimension.
        boolean hasUsSize = aspects.keySet().stream().anyMatch(this::isUsSizeAspect);
        if (hasUsSize) {
            aspects.keySet().removeIf(this::isEuSizeAspect);
        }
        return aspects;
    }

    private boolean isUsSizeAspect(String rawName) {
        String name = normalizedAspectName(rawName);
        return "usshoesize".equals(name) || "ussize".equals(name);
    }

    private boolean isEuSizeAspect(String rawName) {
        String name = normalizedAspectName(rawName);
        return "eushoesize".equals(name) || "eusize".equals(name);
    }

    private String normalizedAspectName(String rawName) {
        return rawName == null ? ""
                : rawName.toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z0-9]", "");
    }

    private void requireSame(Object expected, Object actual, String label) {
        if (!Objects.equals(expected, actual)) {
            throw new IllegalArgumentException("同一货号的" + label + "必须一致");
        }
    }

    private void putIfPresent(JSONObject target, String key, String value) {
        if (value != null && !value.isBlank()) {
            target.put(key, value);
        }
    }

    private record GroupAspects(String varyingName, List<String> values,
                                Map<String, List<String>> common) {
    }

    private record ExistingVariation(String name, List<String> values) {
    }

    private record OfferSnapshot(String offerId, boolean published, String listingId,
                                 Integer availableQuantity) {
        /** 库存未知时保守地视为有货，避免因读不到数量而误剔尺码。 */
        boolean inStock() {
            return availableQuantity == null || availableQuantity > 0;
        }
    }

    private record PendingOffer(String sku, String offerId) {
    }
}
