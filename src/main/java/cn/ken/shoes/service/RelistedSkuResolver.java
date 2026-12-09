package cn.ken.shoes.service;

import cn.ken.shoes.client.EbayTradingApiClient;
import cn.ken.shoes.model.ebay.EbayListingRegion;
import cn.ken.shoes.model.entity.EbayListingDO;
import cn.ken.shoes.util.SizeConvertUtil;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 认出在架映射里找不到的港区刊登尺码：eBay 后台「重新上架」出来的 listing，常带着系统早已不再在架
 * （映射已结束或根本没有）的尺码 SKU。SKU 只由货号 + 尺码决定，商品组 SKU 只由货号决定，所以能按以下顺序反推：
 * <ol>
 *   <li>已结束的港区映射里有这个 SKU：直接用它的货号、尺码；</li>
 *   <li>刊登的商品组 SKU 属于某个港区货号（在架或已结束）：枚举该货号的尺码 SKU 找出尺码；</li>
 *   <li>按刊登标题末尾的款号枚举尺码 SKU（单品刊登、或系统从没记录过的货号）。</li>
 * </ol>
 * 反推出来的映射标记为 {@link #DERIVED_STATUS}，按 listing 号直接改价，不走 offer。
 * 美区刊登、美区 SKU 一律不认。线程不安全，一轮内单线程使用。
 */
final class RelistedSkuResolver {

    static final String DERIVED_STATUS = "relisted_derived";
    private static final String[] SYSTEMS = {"EU", "USM", "USW"};
    /** 尺码按半码枚举：1 到 55。 */
    private static final int MIN_HALF_SIZE = 2;
    private static final int MAX_HALF_SIZE = 110;

    /** 港区商品组 key → 该货号的任一映射（取货号、品牌）。在架优先。 */
    private final Map<String, EbayListingDO> byGroupKey = new HashMap<>();
    /** 已结束的港区映射，按 SKU。 */
    private final Map<String, EbayListingDO> endedBySku = new HashMap<>();
    /** 货号（大写）→ 品牌，用于美码换欧码。 */
    private final Map<String, String> brandByStyle = new HashMap<>();
    /** 已结束映射记着的系统 listing 号：eBay 上仍在架说明是系统 offer 刊登，不能按 listing 号改，不认。 */
    private final Set<String> endedSystemListings = new HashSet<>();
    /** 美区映射的 SKU：这些不认。 */
    private final Set<String> usSkus = new HashSet<>();
    /** 货号 → (尺码 SKU → 规范化尺码)，按需计算。 */
    private final Map<String, Map<String, String>> sizesByStyle = new HashMap<>();

    RelistedSkuResolver(Collection<EbayListingDO> mappings) {
        this(mappings, java.util.List.of(), java.util.List.of());
    }

    /**
     * @param active 港区在架映射
     * @param ended  已结束映射（美区会被忽略）
     * @param usSkus 美区映射的 SKU
     */
    RelistedSkuResolver(Collection<EbayListingDO> active, Collection<EbayListingDO> ended, Collection<String> usSkus) {
        for (EbayListingDO mapping : active) {
            index(mapping);
        }
        for (EbayListingDO mapping : ended) {
            if (isUs(mapping)) {
                continue;
            }
            if (mapping.getSku() != null && !mapping.getSku().isBlank() && hasStyle(mapping)) {
                endedBySku.putIfAbsent(mapping.getSku(), mapping);
            }
            if (mapping.getListingId() != null && !mapping.getListingId().isBlank()) {
                endedSystemListings.add(mapping.getListingId().trim());
            }
            index(mapping);
        }
        this.usSkus.addAll(usSkus);
    }

    private void index(EbayListingDO mapping) {
        if (!hasStyle(mapping)) {
            return;
        }
        String styleId = mapping.getStyleId().trim();
        if (mapping.getBrand() != null && !mapping.getBrand().isBlank()) {
            brandByStyle.putIfAbsent(styleId.toUpperCase(Locale.ROOT), mapping.getBrand().trim());
        }
        try {
            byGroupKey.putIfAbsent(EbayListingFactory.inventoryGroupKey(styleId, EbayListingRegion.HK), mapping);
        } catch (IllegalArgumentException ignored) {
            // 货号不合法的映射不参与反推
        }
    }

    static boolean isDerived(EbayListingDO mapping) {
        return mapping != null && DERIVED_STATUS.equals(mapping.getStatus());
    }

    /** 美区刊登/美区 SKU、或三种方式都认不出时返回 null。 */
    EbayListingDO resolve(EbayTradingApiClient.ActiveSku current) {
        if (current == null || current.sku() == null || isUsListing(current) || usSkus.contains(current.sku())
                || (current.listingId() != null && endedSystemListings.contains(current.listingId().trim()))) {
            return null;
        }
        EbayListingDO ended = endedBySku.get(current.sku());
        if (ended != null) {
            return derived(current.sku(), ended.getStyleId().trim(), ended.getSize(),
                    firstNonBlank(ended.getEuSize(), euSize(ended.getBrand(), ended.getSize(), ended.getTitle())), ended.getTitle(),
                    ended.getBrand());
        }
        EbayListingDO base = current.parentSku() == null ? null : byGroupKey.get(current.parentSku());
        if (base != null) {
            EbayListingDO resolved = bySizeTable(current.sku(), base.getStyleId().trim(), base.getTitle(),
                    base.getBrand());
            if (resolved != null) {
                return resolved;
            }
        }
        String titleStyle = EbayListingManageService.styleFromTitle(current.title());
        if (titleStyle == null) {
            return null;
        }
        // 多尺码刊登的商品组 SKU 必须和标题款号对得上，避免标题里写错款号时套到别的货号上。
        if (current.parentSku() != null && !current.parentSku().equals(groupKey(titleStyle))) {
            return null;
        }
        String brand = brandByStyle.get(titleStyle.toUpperCase(Locale.ROOT));
        if (brand == null && current.title() != null && !current.title().isBlank()) {
            // 系统没记录过的货号：标题第一个词通常就是品牌（Nike / ASICS ...），只用于美码换欧码，换不出来就认不出。
            brand = current.title().trim().split("\\s+")[0];
        }
        return bySizeTable(current.sku(), titleStyle, current.title(), brand);
    }

    /** 旧调用方式（只按商品组反推）。 */
    EbayListingDO resolve(String parentSku, String sku) {
        return resolve(new EbayTradingApiClient.ActiveSku(sku, null, null, 0, parentSku));
    }

    private EbayListingDO bySizeTable(String sku, String styleId, String title, String brand) {
        String size = sizesByStyle.computeIfAbsent(styleId, RelistedSkuResolver::sizeTable).get(sku);
        if (size == null) {
            return null;
        }
        String euSize = euSize(brand, size, title);
        return euSize == null ? null : derived(sku, styleId, size, euSize, title, brand);
    }

    private static EbayListingDO derived(String sku, String styleId, String size, String euSize, String title,
                                         String brand) {
        if (euSize == null || euSize.isBlank()) {
            return null;
        }
        EbayListingDO derived = new EbayListingDO();
        derived.setSku(sku);
        derived.setStyleId(styleId);
        derived.setSize(size);
        derived.setEuSize(euSize.trim());
        derived.setTitle(title);
        derived.setBrand(brand);
        derived.setRegion(EbayListingRegion.HK.getCode());
        derived.setStatus(DERIVED_STATUS);
        return derived;
    }

    private static String groupKey(String styleId) {
        try {
            return EbayListingFactory.inventoryGroupKey(styleId, EbayListingRegion.HK);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static Map<String, String> sizeTable(String styleId) {
        Map<String, String> table = new HashMap<>();
        for (String system : SYSTEMS) {
            for (int half = MIN_HALF_SIZE; half <= MAX_HALF_SIZE; half++) {
                String value = BigDecimal.valueOf(half).divide(BigDecimal.valueOf(2)).stripTrailingZeros()
                        .toPlainString();
                String size = system + value;
                table.putIfAbsent(EbayListingFactory.variantSku(styleId, size, EbayListingRegion.HK), size);
            }
        }
        return table;
    }

    private static String euSize(String brand, String size, String title) {
        if (size == null || size.isBlank()) {
            return null;
        }
        String value = size.trim().toUpperCase(Locale.ROOT);
        if (value.startsWith("EU")) {
            return value.substring(2);
        }
        if (!value.startsWith("USM") && !value.startsWith("USW")) {
            return null;
        }
        String eu = SizeConvertUtil.getKcEuSizeFromUs(brand, value.substring(0, 3), value.substring(3), null, title);
        return eu == null || eu.isBlank() ? null : eu.trim();
    }

    private static boolean hasStyle(EbayListingDO mapping) {
        return mapping.getStyleId() != null && !mapping.getStyleId().isBlank();
    }

    private static boolean isUs(EbayListingDO mapping) {
        return mapping.getRegion() != null
                && EbayListingRegion.US.getCode().equalsIgnoreCase(mapping.getRegion().trim());
    }

    /** 美区刊登或美区 SKU。 */
    boolean isUs(EbayTradingApiClient.ActiveSku current) {
        return isUsListing(current) || (current.sku() != null && usSkus.contains(current.sku()));
    }

    private static boolean isUsListing(EbayTradingApiClient.ActiveSku current) {
        return current.country() != null && "US".equalsIgnoreCase(current.country().trim());
    }

    private static String firstNonBlank(String a, String b) {
        return a != null && !a.isBlank() ? a : b;
    }
}
