package cn.ken.shoes.common;

import cn.ken.shoes.model.entity.PoisonPriceDO;
import lombok.AllArgsConstructor;
import lombok.Getter;

/**
 * StockX 闪电压价任务的得物成本价取值策略。
 */
public record LightningPricePolicy(int diffThreshold, NoLightningAction noLightningAction) {

    public static final int DEFAULT_DIFF_THRESHOLD = 50;
    public static final int NO_LIGHTNING_MARKUP_YUAN = 100;

    public LightningPricePolicy {
        diffThreshold = Math.max(diffThreshold, 0);
        noLightningAction = noLightningAction != null ? noLightningAction : NoLightningAction.DELIST;
    }

    public static LightningPricePolicy of(Integer diffThreshold, String noLightningActionCode) {
        int threshold = diffThreshold != null ? diffThreshold : DEFAULT_DIFF_THRESHOLD;
        return new LightningPricePolicy(threshold, NoLightningAction.fromCode(noLightningActionCode));
    }

    public Resolution resolve(PoisonPriceDO priceDO) {
        if (priceDO == null) {
            return new Resolution(ResolutionStatus.NO_MIN_PRICE, null);
        }
        Integer minPrice = priceDO.getPrice();
        Integer lightningPrice = priceDO.getLightningPrice();
        boolean hasMinPrice = minPrice != null && minPrice > 0;
        boolean hasLightningPrice = lightningPrice != null && lightningPrice > 0;

        if (hasLightningPrice) {
            if (hasMinPrice && minPrice <= lightningPrice && (lightningPrice - minPrice) <= diffThreshold) {
                return new Resolution(ResolutionStatus.RESOLVED, minPrice);
            }
            return new Resolution(ResolutionStatus.RESOLVED, lightningPrice);
        }
        if (!hasMinPrice) {
            return new Resolution(ResolutionStatus.NO_MIN_PRICE, null);
        }
        if (noLightningAction == NoLightningAction.ADD_100) {
            return new Resolution(ResolutionStatus.RESOLVED, minPrice + NO_LIGHTNING_MARKUP_YUAN);
        }
        return new Resolution(ResolutionStatus.NO_LIGHTNING_PRICE, null);
    }

    @Getter
    @AllArgsConstructor
    public enum NoLightningAction {
        DELIST("delist"),
        ADD_100("add_100"),
        ;

        private final String code;

        public static NoLightningAction fromCode(String code) {
            if (ADD_100.code.equalsIgnoreCase(code)) {
                return ADD_100;
            }
            return DELIST;
        }
    }

    public enum ResolutionStatus {
        RESOLVED,
        NO_MIN_PRICE,
        NO_LIGHTNING_PRICE
    }

    public record Resolution(ResolutionStatus status, Integer costPrice) {
    }
}
