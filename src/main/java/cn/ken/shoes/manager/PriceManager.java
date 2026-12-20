package cn.ken.shoes.manager;

import cn.ken.shoes.ShoesContext;
import cn.ken.shoes.common.LightningPricePolicy;
import cn.ken.shoes.common.PoisonPriceMode;
import cn.ken.shoes.client.PoisonClient;
import cn.ken.shoes.exception.PoisonPriceUnavailableException;
import cn.ken.shoes.mapper.PoisonPriceMapper;
import cn.ken.shoes.model.entity.PoisonPriceDO;
import cn.ken.shoes.util.ShoesUtil;
import cn.ken.shoes.util.SqlHelper;
import cn.ken.shoes.util.TimeUtil;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.google.common.cache.CacheBuilder;
import com.google.common.cache.CacheLoader;
import com.google.common.cache.LoadingCache;
import com.google.common.util.concurrent.ExecutionError;
import com.google.common.util.concurrent.UncheckedExecutionException;
import jakarta.annotation.Resource;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Collectors;

@Slf4j
@Service
public class PriceManager {

    @Resource
    private PoisonPriceMapper poisonPriceMapper;

    @Resource
    private PoisonClient poisonClient;

    private final LoadingCache<String, Map<String, PoisonPriceDO>> CACHE = CacheBuilder.newBuilder()
                .maximumSize(100000) // 设置最大容量
                .expireAfterWrite(24, TimeUnit.HOURS)
                .build(new CacheLoader<>() {
                    @NonNull
                    @Override
                    public Map<String, PoisonPriceDO> load(@NonNull String key) {
                        return loadPrice(key);
                    }
                }); // 加载逻辑

    /**
     * 加载单个货号价格。查询失败时抛出 {@link PoisonPriceUnavailableException}，Guava 不会缓存异常，
     * 下次访问会重新查询；只有接口确认无价才缓存空 Map。
     */
    @NonNull
    public Map<String, PoisonPriceDO> loadPrice(String modelNo) {
        // 处理形如 xxx/xxxx 的货号，先查前面的，查不到再查后面的
        if (modelNo.contains("/")) {
            String[] parts = modelNo.split("/", 2);
            List<PoisonPriceDO> poisonPriceDOList = queryOrThrow(parts[0].trim());
            if (poisonPriceDOList.isEmpty()) {
                poisonPriceDOList = queryOrThrow(parts[1].trim());
            }
            return toSizeMap(poisonPriceDOList);
        }

        // 普通货号，直接查询
        List<PoisonPriceDO> poisonPriceDOList = queryOrThrow(modelNo);
        if (poisonPriceDOList.isEmpty()) {
            // Salomon特殊处理：StockX货号L47XXXX00，得物可能是47XXXX
            String altModelNo = toSalomonPoisonModelNo(modelNo);
            if (altModelNo != null) {
                poisonPriceDOList = queryOrThrow(altModelNo);
            }
        }
        return toSizeMap(poisonPriceDOList);
    }

    /**
     * 仅通过支持渠道拆分的价格源加载单个货号价格；渠道源失败时抛出 {@link PoisonPriceUnavailableException}，
     * 避免将无渠道字段的回退源误判为“无闪电价”。
     */
    @NonNull
    public Map<String, PoisonPriceDO> loadChannelPrice(String modelNo) {
        if (modelNo.contains("/")) {
            String[] parts = modelNo.split("/", 2);
            List<PoisonPriceDO> poisonPriceDOList = queryChannelOrThrow(parts[0].trim());
            if (poisonPriceDOList.isEmpty()) {
                poisonPriceDOList = queryChannelOrThrow(parts[1].trim());
            }
            return toSizeMap(poisonPriceDOList);
        }

        List<PoisonPriceDO> poisonPriceDOList = queryChannelOrThrow(modelNo);
        if (poisonPriceDOList.isEmpty()) {
            String altModelNo = toSalomonPoisonModelNo(modelNo);
            if (altModelNo != null) {
                poisonPriceDOList = queryChannelOrThrow(altModelNo);
            }
        }
        return toSizeMap(poisonPriceDOList);
    }

    private List<PoisonPriceDO> queryOrThrow(String modelNo) {
        return poisonClient.tryQueryPriceByModelNo(modelNo)
                .orElseThrow(() -> new PoisonPriceUnavailableException(modelNo));
    }

    private List<PoisonPriceDO> queryChannelOrThrow(String modelNo) {
        return poisonClient.tryQueryChannelPriceByModelNo(modelNo)
                .orElseThrow(() -> new PoisonPriceUnavailableException(modelNo));
    }

    private static Map<String, PoisonPriceDO> toSizeMap(List<PoisonPriceDO> prices) {
        if (prices == null || prices.isEmpty()) {
            return Map.of();
        }
        return prices.stream().collect(Collectors.toMap(
                PoisonPriceDO::getEuSize, Function.identity(), (existing, replacement) -> existing));
    }

    /**
     * Salomon货号转换：L47XXXX00 → 47XXXX
     */
    private String toSalomonPoisonModelNo(String modelNo) {
        if (modelNo != null && modelNo.length() > 3
                && modelNo.startsWith("L") && modelNo.endsWith("00")) {
            return modelNo.substring(1, modelNo.length() - 2);
        }
        return null;
    }

    /**
     * 查询得物价，查询失败与无价都返回 null。只用于展示/非破坏性场景；
     * 会据“无价”下架、清库存的场景必须用 {@link #getPoisonPriceOrThrow}。
     */
    public Integer getPoisonPrice(String modelNo, String euSize) {
        return getPoisonPrice(modelNo, euSize, PoisonPriceMode.AUTO);
    }

    public Integer getPoisonPrice(String modelNo, String euSize, PoisonPriceMode mode) {
        try {
            return getPoisonPriceOrThrow(modelNo, euSize, mode);
        } catch (PoisonPriceUnavailableException e) {
            return null;
        }
    }

    public Integer getPoisonPriceOrThrow(String modelNo, String euSize) {
        return getPoisonPriceOrThrow(modelNo, euSize, PoisonPriceMode.AUTO);
    }

    /**
     * @return 得物价；null 表示接口确认该货号尺码无价
     * @throws PoisonPriceUnavailableException 查价技术失败，调用方不能当作无价处理
     */
    public Integer getPoisonPriceOrThrow(String modelNo, String euSize, PoisonPriceMode mode) {
        if (modelNo == null || euSize == null) {
            return null;
        }
        if (modelNo.contains("/")) {
            String[] parts = modelNo.split("\\s*/\\s*");
            Integer bestPrice = null;
            PoisonPriceUnavailableException failure = null;
            for (String part : parts) {
                Integer price;
                try {
                    price = getSinglePoisonPrice(part, euSize, mode);
                } catch (PoisonPriceUnavailableException e) {
                    failure = e;
                    continue;
                }
                if (price != null && (bestPrice == null || price < bestPrice)) {
                    bestPrice = price;
                }
            }
            // 有一个子货号查到价格即可用；全部无价但有子货号查询失败时不能判无价。
            if (bestPrice == null && failure != null) {
                throw failure;
            }
            return bestPrice;
        }
        return getSinglePoisonPrice(modelNo, euSize, mode);
    }

    /**
     * 按闪电压价规则解析得物成本价；查价接口失败抛出 {@link PoisonPriceUnavailableException}。
     */
    public LightningPricePolicy.Resolution getLightningPoisonPriceOrThrow(
            String modelNo, String euSize, LightningPricePolicy policy) {
        if (modelNo == null || euSize == null || policy == null) {
            return new LightningPricePolicy.Resolution(LightningPricePolicy.ResolutionStatus.NO_MIN_PRICE, null);
        }
        if (modelNo.contains("/")) {
            String[] parts = modelNo.split("\\s*/\\s*");
            Integer bestPrice = null;
            boolean sawNoLightningWithMinPrice = false;
            PoisonPriceUnavailableException failure = null;
            for (String part : parts) {
                LightningPricePolicy.Resolution resolution;
                try {
                    resolution = getSingleLightningPoisonPrice(part, euSize, policy);
                } catch (PoisonPriceUnavailableException e) {
                    failure = e;
                    continue;
                }
                if (resolution.status() == LightningPricePolicy.ResolutionStatus.RESOLVED
                        && resolution.costPrice() != null) {
                    if (bestPrice == null || resolution.costPrice() < bestPrice) {
                        bestPrice = resolution.costPrice();
                    }
                } else if (resolution.status() == LightningPricePolicy.ResolutionStatus.NO_LIGHTNING_PRICE) {
                    sawNoLightningWithMinPrice = true;
                }
            }
            if (bestPrice != null) {
                return new LightningPricePolicy.Resolution(LightningPricePolicy.ResolutionStatus.RESOLVED, bestPrice);
            }
            if (failure != null) {
                throw failure;
            }
            return new LightningPricePolicy.Resolution(
                    sawNoLightningWithMinPrice
                            ? LightningPricePolicy.ResolutionStatus.NO_LIGHTNING_PRICE
                            : LightningPricePolicy.ResolutionStatus.NO_MIN_PRICE,
                    null);
        }
        return getSingleLightningPoisonPrice(modelNo, euSize, policy);
    }

    private LightningPricePolicy.Resolution getSingleLightningPoisonPrice(
            String modelNo, String euSize, LightningPricePolicy policy) {
        String normalizedEuSize = ShoesUtil.normalizeUnicodeFraction(euSize);
        Integer specialPrice = ShoesContext.getSpecialPrice(modelNo, euSize);
        if (specialPrice == null && !Objects.equals(euSize, normalizedEuSize)) {
            specialPrice = ShoesContext.getSpecialPrice(modelNo, normalizedEuSize);
        }
        if (specialPrice != null) {
            return new LightningPricePolicy.Resolution(LightningPricePolicy.ResolutionStatus.RESOLVED, specialPrice);
        }
        Map<String, PoisonPriceDO> sizePriceMap = CACHE.getIfPresent(modelNo);
        if (sizePriceMap == null || needsChannelRefresh(sizePriceMap)) {
            sizePriceMap = loadChannelPrice(modelNo);
            CACHE.put(modelNo, sizePriceMap);
        }
        PoisonPriceDO priceDO = sizePriceMap.get(normalizedEuSize);
        if (priceDO == null && !Objects.equals(euSize, normalizedEuSize)) {
            priceDO = sizePriceMap.get(euSize);
        }
        return policy.resolve(priceDO);
    }

    private Integer getSinglePoisonPrice(String modelNo, String euSize, PoisonPriceMode mode) {
        String normalizedEuSize = ShoesUtil.normalizeUnicodeFraction(euSize);
        Integer specialPrice = ShoesContext.getSpecialPrice(modelNo, euSize);
        if (specialPrice == null && !Objects.equals(euSize, normalizedEuSize)) {
            specialPrice = ShoesContext.getSpecialPrice(modelNo, normalizedEuSize);
        }
        if (specialPrice != null) {
            return specialPrice;
        }
        Map<String, PoisonPriceDO> sizePriceMap = getCachedOrLoad(modelNo);
        PoisonPriceDO normalPrice = sizePriceMap.get(normalizedEuSize);
        if (normalPrice == null && !Objects.equals(euSize, normalizedEuSize)) {
            normalPrice = sizePriceMap.get(euSize);
        }
        if (normalPrice == null) {
            return null;
        }
        boolean useThreeFive = mode == PoisonPriceMode.THREE_FIVE
                || (mode == PoisonPriceMode.AUTO
                && (ShoesUtil.isThreeFiveModel(modelNo, euSize)
                || ShoesUtil.isThreeFiveModel(modelNo, normalizedEuSize)));
        if (useThreeFive) {
            return ShoesUtil.getThreeFivePrice(normalPrice.getPrice());
        }
        return normalPrice.getPrice();
    }

    private Map<String, PoisonPriceDO> getCachedOrLoad(String modelNo) {
        try {
            return CACHE.get(modelNo);
        } catch (ExecutionException | UncheckedExecutionException | ExecutionError e) {
            if (e.getCause() instanceof PoisonPriceUnavailableException unavailable) {
                throw unavailable;
            }
            log.warn("load poison price error, modelNo:{}, error:{}", modelNo, e.getMessage());
            throw new PoisonPriceUnavailableException(modelNo);
        }
    }

    public void putModelNoPrice(String modelNo, List<PoisonPriceDO> poisonPriceDOList) {
        Map<String, PoisonPriceDO> sizePriceMap = poisonPriceDOList.stream()
                .collect(
                        Collectors.toMap(
                                PoisonPriceDO::getEuSize,
                                poisonPriceDO -> poisonPriceDO,
                                (existing, replacement) -> existing
                        )
                );
        CACHE.put(modelNo, sizePriceMap);
    }

    public void importPrice(Map<String, Map<String, PoisonPriceDO>> modelNoPriceMap) {
        CACHE.putAll(modelNoPriceMap);
    }

    public long invalidateAll(boolean clearDb) {
        long size = CACHE.size();
        CACHE.invalidateAll();
        if (clearDb) {
            poisonPriceMapper.delete(new QueryWrapper<>());
        }
        return size;
    }

    /**
     * 批量预加载缺失的价格到缓存
     * 1. 遍历货号集合，找出缓存中不存在的货号
     * 2. 批量调用接口查询缺失货号的价格
     * 3. 更新缓存（包括设置空缓存，避免重复查询）
     * 4. 对于形如 xxx/xxxx 的货号，先查前半部分，查不到再查后半部分
     */
    public void batchLoadPrices(Set<String> modelNos) {
        batchLoadPrices(modelNos, false, false);
    }

    /** 仅从支持渠道拆分的价格源批量预加载，供闪电压价等严禁回退无渠道源的场景使用。 */
    public void batchLoadChannelPrices(Set<String> modelNos) {
        batchLoadPrices(modelNos, true, true);
    }

    public void batchLoadPrices(Set<String> modelNos, boolean requireChannelResolution) {
        batchLoadPrices(modelNos, requireChannelResolution, false);
    }

    private void batchLoadPrices(Set<String> modelNos, boolean requireChannelResolution, boolean strictChannelSource) {
        if (modelNos == null || modelNos.isEmpty()) {
            return;
        }
        // 找出缓存中不存在（或外部查价要求渠道拆分但当前仍是历史旧记录）的货号
        Set<String> missingModelNos = modelNos.stream()
                .filter(modelNo -> shouldLoadForQuery(modelNo, requireChannelResolution))
                .collect(Collectors.toSet());
        if (missingModelNos.isEmpty()) {
            return;
        }
        log.info("batchLoadPrices, total:{}, missing:{}", modelNos.size(), missingModelNos.size());

        // 拆分组合货号，所有子货号独立查询和缓存
        Set<String> allModelNos = new java.util.HashSet<>();
        for (String modelNo : missingModelNos) {
            if (modelNo.contains("/")) {
                for (String part : modelNo.split("\\s*/\\s*")) {
                    if (shouldLoadForQuery(part, requireChannelResolution)) {
                        allModelNos.add(part);
                    }
                }
            } else {
                allModelNos.add(modelNo);
            }
        }

        if (allModelNos.isEmpty()) {
            return;
        }

        // 批量查询所有子货号；查询失败时不写缓存（尤其不能写空 Map），后续按单货号懒加载再试。
        List<String> queryList = new ArrayList<>(allModelNos);
        Optional<List<PoisonPriceDO>> queried = strictChannelSource
                ? poisonClient.tryBatchQueryChannelPrice(queryList)
                : poisonClient.tryBatchQueryPrice(queryList);
        if (queried.isEmpty()) {
            log.warn("batchLoadPrices 得物查价失败，未写入缓存, count:{}", allModelNos.size());
            return;
        }
        List<PoisonPriceDO> poisonPriceDOList = queried.get();

        // 按货号分组并缓存
        Map<String, Map<String, PoisonPriceDO>> modelNoPriceMap = poisonPriceDOList.stream()
                .collect(Collectors.groupingBy(
                        PoisonPriceDO::getModelNo,
                        Collectors.toMap(
                                PoisonPriceDO::getEuSize,
                                Function.identity(),
                                (existing, replacement) -> existing
                        )
                ));

        for (String modelNo : allModelNos) {
            Map<String, PoisonPriceDO> priceMap = modelNoPriceMap.get(modelNo);
            CACHE.put(modelNo, priceMap != null ? priceMap : Map.of());
        }
    }

    private boolean shouldLoadForQuery(String modelNo, boolean requireChannelResolution) {
        if (modelNo == null || modelNo.isBlank()) {
            return false;
        }
        Map<String, PoisonPriceDO> cached = CACHE.getIfPresent(modelNo);
        if (cached == null) {
            return true;
        }
        return requireChannelResolution && needsChannelRefresh(cached);
    }

    private static boolean needsChannelRefresh(Map<String, PoisonPriceDO> sizePriceMap) {
        return sizePriceMap != null
                && !sizePriceMap.isEmpty()
                && sizePriceMap.values().stream().noneMatch(PriceManager::hasChannelResolution);
    }

    private static boolean hasChannelResolution(PoisonPriceDO price) {
        return price.isChannelResolved()
                || price.getNormalPrice() != null
                || price.getLightningPrice() != null;
    }

    /** 强制绕过24小时缓存，调用当前得物价格主链路刷新指定货号。 */
    public void refreshPrices(Set<String> modelNos) {
        if (modelNos == null || modelNos.isEmpty()) {
            return;
        }
        Set<String> cacheKeys = new HashSet<>();
        for (String modelNo : modelNos) {
            if (modelNo == null || modelNo.isBlank()) {
                continue;
            }
            cacheKeys.add(modelNo);
            if (modelNo.contains("/")) {
                cacheKeys.addAll(Arrays.stream(modelNo.split("\\s*/\\s*"))
                        .filter(value -> !value.isBlank())
                        .toList());
            }
        }
        CACHE.invalidateAll(cacheKeys);
        batchLoadPrices(modelNos);
    }

    public List<PoisonPriceDO> queryPriceForExternal(String modelNo) {
        try {
            Map<String, PoisonPriceDO> sizePriceMap = getCachedOrLoad(modelNo);
            if (needsChannelRefresh(sizePriceMap)) {
                try {
                    Map<String, PoisonPriceDO> refreshed = loadPrice(modelNo);
                    CACHE.put(modelNo, refreshed);
                    sizePriceMap = refreshed;
                } catch (PoisonPriceUnavailableException e) {
                    log.warn("refresh legacy poison price for channel fields failed, using cached price, modelNo:{}",
                            modelNo);
                }
            }
            return new ArrayList<>(sizePriceMap.values());
        } catch (PoisonPriceUnavailableException e) {
            log.error("queryPriceForExternal error, modelNo:{}", modelNo, e);
            return Collections.emptyList();
        }
    }

    public Map<String, List<PoisonPriceDO>> batchQueryPriceForExternal(List<String> modelNos) {
        if (modelNos == null || modelNos.isEmpty()) {
            return Collections.emptyMap();
        }
        batchLoadPrices(new java.util.LinkedHashSet<>(modelNos), true);
        Map<String, List<PoisonPriceDO>> result = new java.util.LinkedHashMap<>();
        for (String modelNo : modelNos) {
            if (modelNo == null || modelNo.isBlank()) {
                continue;
            }
            Map<String, PoisonPriceDO> cached = CACHE.getIfPresent(modelNo);
            if (cached != null && !cached.isEmpty()) {
                result.put(modelNo, new ArrayList<>(cached.values()));
            }
        }
        return result;
    }

    public void dumpPrice() {
        synchronized (PriceManager.class) {
            long start = System.currentTimeMillis();
            List<PoisonPriceDO> toInsert = new ArrayList<>();
            ConcurrentMap<String, Map<String, PoisonPriceDO>> map = CACHE.asMap();
            log.info("start dumpPoisonPrice, modelCnt:{}", map.size());
            for (Map<String, PoisonPriceDO> value : map.values()) {
                toInsert.addAll(value.values());
            }
            poisonPriceMapper.delete(new QueryWrapper<>());
            SqlHelper.batch(toInsert, poisonPriceDO -> poisonPriceMapper.insertOverwrite(poisonPriceDO));
            log.info("end dumpPoisonPrice, cnt:{}, cost:{}", toInsert.size(), TimeUtil.getCostMin(start));
        }
    }
}
