package cn.ken.shoes.service;

import cn.ken.shoes.client.EbayApiException;
import cn.ken.shoes.client.EbayTaxonomyApiClient;
import cn.ken.shoes.config.EbayProperties;
import cn.ken.shoes.model.ebay.EbayProductMetadata;
import cn.ken.shoes.util.SizeConvertUtil;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Slf4j
@Service
public class EbayListingTaxonomyService {

    private static final String DEFAULT_DEPARTMENT = "Men";
    private static final String KIDS_DEPARTMENT = "Unisex Kids";
    private static final String BABY_DEPARTMENT = "Unisex Baby & Toddler";

    private final EbayProperties properties;
    /** eBay 鞋类类目的产地属性名，和统一填写的产地。 */
    public static final String COUNTRY_OF_ORIGIN_ASPECT = "Country of Origin";
    public static final String DEFAULT_COUNTRY_OF_ORIGIN = "Vietnam";

    private final EbayTaxonomyApiClient client;
    private final Map<String, CategoryChoice> categoryCache = new ConcurrentHashMap<>();
    private final Map<String, List<AspectRule>> aspectCache = new ConcurrentHashMap<>();

    public EbayListingTaxonomyService(EbayProperties properties, EbayTaxonomyApiClient client) {
        this.properties = properties;
        this.client = client;
    }

    public ResolvedTaxonomy resolve(String categoryOverride, String styleCode,
                                    EbayProductMetadata metadata, String sizeSystem,
                                    String sizeValue) {
        if (metadata == null) {
            throw new IllegalArgumentException("商品资料不能为空");
        }
        String department = department(sizeSystem, metadata.getGender(), metadata.getTitle());
        if (department == null) {
            // EU 码本身不分男女，资料库又没给性别时按男鞋处理：EU 码换算美码
            // 时男码是各品牌尺码表的标准维度，这样能保证大多数货号可以上架，
            // 而不是整个货号卡在“无法判断性别”上。
            log.info("商品{}未识别到性别，EU尺码按男鞋处理", styleCode);
            department = DEFAULT_DEPARTMENT;
        }
        CategoryChoice category = categoryOverride == null || categoryOverride.isBlank()
                ? resolveCategory(metadata, department)
                : new CategoryChoice(numericId(categoryOverride, "分类ID"), null);
        List<AspectRule> rules = loadAspectRules(category.id());
        Map<String, List<String>> aspects = rules.isEmpty()
                ? fallbackAspects(metadata, styleCode, sizeSystem, sizeValue, department)
                : buildAspects(rules, metadata, styleCode, sizeSystem, sizeValue, department);
        return new ResolvedTaxonomy(category.id(), category.name(), aspects, department);
    }

    private CategoryChoice resolveCategory(EbayProductMetadata metadata, String department) {
        String query = String.join(" ", nonBlank(metadata.getTitle(), "商品标题"),
                department == null ? "" : department, "Shoes").replaceAll("\\s+", " ").trim();
        return categoryCache.computeIfAbsent(query, ignored -> {
            try {
                CategoryChoice suggestion = firstShoeSuggestion(
                        client.getCategorySuggestions(properties.getDefaultCategoryTreeId(), query));
                if (suggestion != null) {
                    return suggestion;
                }
            } catch (EbayApiException | IllegalStateException ignoredError) {
                // Taxonomy is advisory. Standard sneakers retain the existing safe fallback.
            }
            if (isStandardShoe(metadata.getProductType())) {
                if (BABY_DEPARTMENT.equals(department)) {
                    return new CategoryChoice(properties.getDefaultBabyCategoryId(), "Baby Shoes");
                }
                if (KIDS_DEPARTMENT.equals(department)) {
                    return new CategoryChoice(properties.getDefaultKidsCategoryId(),
                            "Unisex Kids' Shoes");
                }
                boolean women = "Women".equals(department);
                return new CategoryChoice(women
                        ? properties.getDefaultWomensCategoryId()
                        : properties.getDefaultMensCategoryId(),
                        women ? "Women's Athletic Shoes" : "Men's Athletic Shoes");
            }
            throw new IllegalArgumentException("无法自动识别eBay类目，请在Excel填写分类ID");
        });
    }

    private CategoryChoice firstShoeSuggestion(JSONObject response) {
        JSONArray suggestions = response == null ? null : response.getJSONArray("categorySuggestions");
        if (suggestions == null) {
            return null;
        }
        for (Object value : suggestions) {
            if (!(value instanceof JSONObject suggestion)) {
                continue;
            }
            JSONObject category = suggestion.getJSONObject("category");
            if (category == null) {
                continue;
            }
            String categoryId = category.getString("categoryId");
            String categoryName = category.getString("categoryName");
            if (categoryId == null || !categoryId.matches("[0-9]{1,20}")
                    || categoryName == null || categoryName.isBlank()
                    || !isShoePath(suggestion, categoryName)) {
                continue;
            }
            return new CategoryChoice(categoryId, categoryName.trim());
        }
        return null;
    }

    private boolean isShoePath(JSONObject suggestion, String categoryName) {
        StringBuilder path = new StringBuilder(categoryName);
        JSONArray ancestors = suggestion.getJSONArray("categoryTreeNodeAncestors");
        if (ancestors != null) {
            for (Object value : ancestors) {
                if (value instanceof JSONObject ancestor) {
                    path.append(' ').append(ancestor.getString("categoryName"));
                }
            }
        }
        String normalized = path.toString().toLowerCase(Locale.ROOT);
        return normalized.contains("shoe") || normalized.contains("footwear")
                || normalized.contains("sneaker");
    }

    private List<AspectRule> loadAspectRules(String categoryId) {
        return aspectCache.computeIfAbsent(categoryId, ignored -> {
            try {
                return parseAspectRules(client.getItemAspectsForCategory(
                        properties.getDefaultCategoryTreeId(), categoryId));
            } catch (EbayApiException | IllegalStateException ignoredError) {
                return List.of();
            }
        });
    }

    private List<AspectRule> parseAspectRules(JSONObject response) {
        JSONArray aspects = response == null ? null : response.getJSONArray("aspects");
        if (aspects == null) {
            return List.of();
        }
        List<AspectRule> rules = new ArrayList<>();
        for (Object value : aspects) {
            if (!(value instanceof JSONObject aspect)) {
                continue;
            }
            String name = aspect.getString("localizedAspectName");
            if (name == null || name.isBlank() || name.length() > 65) {
                continue;
            }
            JSONObject constraint = aspect.getJSONObject("aspectConstraint");
            boolean required = constraint != null && constraint.getBooleanValue("aspectRequired");
            String mode = constraint == null ? null : constraint.getString("aspectMode");
            int maxLength = constraint == null || constraint.getIntValue("aspectMaxLength") <= 0
                    ? 65 : Math.min(65, constraint.getIntValue("aspectMaxLength"));
            List<String> allowedValues = parseAllowedValues(aspect.getJSONArray("aspectValues"));
            rules.add(new AspectRule(name.trim(), required, mode, maxLength, allowedValues));
        }
        return List.copyOf(rules);
    }

    private List<String> parseAllowedValues(JSONArray values) {
        if (values == null) {
            return List.of();
        }
        List<String> result = new ArrayList<>();
        for (Object value : values) {
            if (!(value instanceof JSONObject item)) {
                continue;
            }
            String localizedValue = item.getString("localizedValue");
            if (localizedValue != null && !localizedValue.isBlank()
                    && localizedValue.length() <= 65) {
                result.add(localizedValue);
            }
        }
        return List.copyOf(result);
    }

    private Map<String, List<String>> buildAspects(List<AspectRule> rules,
                                                    EbayProductMetadata metadata,
                                                    String styleCode, String sizeSystem,
                                                    String sizeValue, String department) {
        Map<String, List<String>> result = new LinkedHashMap<>();
        List<String> missing = new ArrayList<>();
        for (AspectRule rule : rules) {
            String candidate = aspectValue(rule, metadata, styleCode,
                    sizeSystem, sizeValue, department);
            String normalized = normalizeAllowedValue(rule, candidate);
            if (normalized == null || normalized.isBlank()) {
                if (rule.required()) {
                    missing.add(rule.name());
                }
                continue;
            }
            result.put(rule.name(), List.of(limit(normalized.trim(), rule.maxLength())));
        }
        if (!missing.isEmpty()) {
            throw new IllegalArgumentException("当前eBay类目缺少必填属性："
                    + String.join("、", missing) + "；请在商品资料库补充后重试");
        }
        if (result.isEmpty()) {
            return fallbackAspects(metadata, styleCode, sizeSystem, sizeValue, department);
        }
        return result;
    }

    private String aspectValue(AspectRule rule, EbayProductMetadata metadata,
                               String styleCode, String sizeSystem,
                               String sizeValue, String department) {
        String name = normalizedAspectName(rule.name());
        return switch (name) {
            case "brand", "marke" -> metadata.getBrand();
            case "department", "gender", "abteilung" -> department;
            // eBay uses different localized names for the same shoe-size
            // dimension across categories. Athletic shoes expose "US Shoe
            // Size", while soccer cleats (for example category 109133) use
            // the shorter "US Size".
            case "usshoesize", "ussize" -> usShoeSize(
                    rule, metadata, sizeSystem, sizeValue, department);
            case "eushoesize", "eusize" -> "EU".equals(sizeSystem) ? sizeValue : null;
            case "color", "colour", "farbe" -> color(metadata);
            case "uppermaterial", "obermaterial" -> firstPresent(
                    metadata.getUpperMaterial(), inferredUpperMaterial(metadata.getTitle()));
            case "style", "stil" -> firstPresent(
                    metadata.getProductType(), inferredStyle(metadata.getTitle()));
            case "type", "producttype", "produktart" -> firstPresent(
                    metadata.getProductType(), "Athletic");
            case "stylecode", "mpn" -> styleCode;
            case "model", "modell", "modelname", "modellbezeichnung" -> metadata.getModelName();
            case "productline", "produktlinie" -> metadata.getProductLine();
            // 运营要求：产地统一填越南，不使用商品资料里的原产国。
            case "countryoforigin", "countryregionofmanufacture", "ursprungsland" -> DEFAULT_COUNTRY_OF_ORIGIN;
            default -> null;
        };
    }

    private String normalizeAllowedValue(AspectRule rule, String candidate) {
        if (candidate == null || candidate.isBlank() || rule.allowedValues().isEmpty()
                || !usesStandardValues(rule)) {
            return candidate;
        }
        String exact = rule.allowedValues().stream()
                .filter(value -> value.equalsIgnoreCase(candidate.trim()))
                .findFirst()
                .orElse(null);
        if (exact != null) {
            return exact;
        }
        String normalized = rule.allowedValues().stream()
                .filter(value -> normalizedValue(value)
                        .equals(normalizedValue(candidate)))
                .findFirst()
                .orElse(null);
        return normalized != null ? normalized : synonym(rule, candidate);
    }

    private String synonym(AspectRule rule, String candidate) {
        List<String> allowedValues = rule.allowedValues();
        if (isColorAspect(rule.name())) {
            String extracted = EbayTitleColorExtractor.extract(candidate);
            if (extracted != null) {
                for (String color : extracted.split("/")) {
                    String match = allowedValues.stream()
                            .filter(value -> value.equalsIgnoreCase(color)
                                    || color.equalsIgnoreCase(EbayTitleColorExtractor.extract(value)))
                            .findFirst()
                            .orElse(null);
                    if (match != null) {
                        return match;
                    }
                }
            }
        }
        String normalized = candidate.toLowerCase(Locale.ROOT);
        if (isDepartmentAspect(rule.name())) {
            if (normalized.contains("women") || normalized.contains("female")) {
                return allowedValue(allowedValues, "Women");
            }
            if (normalized.contains("baby") || normalized.contains("toddler")
                    || normalized.contains("infant")) {
                return firstAllowedValue(allowedValues,
                        BABY_DEPARTMENT, "Unisex Baby", "Baby", "Unisex Kids");
            }
            if (normalized.contains("kid") || normalized.contains("youth")
                    || normalized.contains("grade school")) {
                return firstAllowedValue(allowedValues,
                        "Unisex Kids", "Girls", "Boys", "Kids");
            }
            if (normalized.contains("unisex")) {
                return firstAllowedValue(allowedValues, "Unisex Adults", "Unisex");
            }
            if (normalized.contains("men") || normalized.contains("male")) {
                return allowedValue(allowedValues, "Men");
            }
        }
        if (isStyleOrTypeAspect(rule.name())
                && (normalized.contains("sneaker") || normalized.contains("shoe"))) {
            return allowedValues.stream()
                    .filter(value -> value.equalsIgnoreCase("Sneaker")
                            || value.equalsIgnoreCase("Athletic"))
                    .findFirst().orElse(null);
        }
        if (isStyleOrTypeAspect(rule.name())
                && (normalized.contains("slide") || normalized.contains("slipper")
                || normalized.contains("sandal") || normalized.contains("mule"))) {
            return firstAllowedValue(allowedValues,
                    "Slide", "Slides", "Sandal", "Slipper", "Mule", "Athletic");
        }
        return null;
    }

    private boolean usesStandardValues(AspectRule rule) {
        return isSelectionOnly(rule)
                || isUsSizeAspect(rule.name())
                || isColorAspect(rule.name())
                || isDepartmentAspect(rule.name())
                || isStyleOrTypeAspect(rule.name())
                || isUpperMaterialAspect(rule.name());
    }

    private boolean isUsSizeAspect(String rawName) {
        String name = normalizedAspectName(rawName);
        return "usshoesize".equals(name) || "ussize".equals(name);
    }

    private boolean isColorAspect(String rawName) {
        String name = normalizedAspectName(rawName);
        return "color".equals(name) || "colour".equals(name) || "farbe".equals(name);
    }

    private boolean isDepartmentAspect(String rawName) {
        String name = normalizedAspectName(rawName);
        return "department".equals(name) || "gender".equals(name) || "abteilung".equals(name);
    }

    private boolean isStyleOrTypeAspect(String rawName) {
        String name = normalizedAspectName(rawName);
        return "style".equals(name) || "stil".equals(name)
                || "type".equals(name) || "producttype".equals(name)
                || "produktart".equals(name);
    }

    private boolean isUpperMaterialAspect(String rawName) {
        String name = normalizedAspectName(rawName);
        return "uppermaterial".equals(name) || "obermaterial".equals(name);
    }

    private String normalizedAspectName(String rawName) {
        return rawName == null ? ""
                : rawName.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
    }

    private String normalizedValue(String value) {
        return value == null ? ""
                : value.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
    }

    /**
     * 买家在 eBay 上看到的鞋码有时是 "9 Men/10.5 Women" 这种男女合并标签，
     * 但那只在类目真的把合并串列入标准值时才能用。Taxonomy 把鞋码声明为
     * FREE_TEXT，可发布接口仍会拿标准值校验：向 15709 提交 "4 Men/5.5 Women"
     * 会被错误 25129 拒掉（已对生产实测）。所以默认用单性别标准码，
     * 仅当类目候选值里确实包含合并标签时才输出合并串。
     */
    private String usShoeSize(AspectRule rule, EbayProductMetadata metadata,
                              String sizeSystem, String sizeValue, String department) {
        String standard = standardUsShoeSize(metadata, sizeSystem, sizeValue, department);
        if (isKidsDepartment(department) || !categoryOffersCombinedSizes(rule)) {
            return standard;
        }
        String combined = "EU".equals(sizeSystem)
                ? SizeConvertUtil.getKcUsSizeDisplay(
                        metadata.getBrand(), targetGender(department), sizeValue, metadata.getTitle())
                : SizeConvertUtil.getKcUsSizeDisplayFromUs(
                        metadata.getBrand(), sizeSystem, sizeValue, targetGender(department), metadata.getTitle());
        return isCombinedSize(combined) ? combined : standard;
    }

    /** 类目的尺码候选值里是否存在男女合并标签。 */
    private boolean categoryOffersCombinedSizes(AspectRule rule) {
        return rule.allowedValues().stream().anyMatch(this::isCombinedSize);
    }

    private String standardUsShoeSize(EbayProductMetadata metadata, String sizeSystem,
                                      String sizeValue, String department) {
        String targetGender = targetGender(department);
        if ("EU".equals(sizeSystem)) {
            return ebayUsSize(SizeConvertUtil.getKcUsSize(
                    metadata.getBrand(), targetGender, sizeValue, metadata.getTitle()), department);
        }
        boolean inputMatchesDepartment = ("USW".equals(sizeSystem) && "Women".equals(department))
                || ("USM".equals(sizeSystem) && !"Women".equals(department));
        if (inputMatchesDepartment) {
            return sizeValue;
        }
        String euSize = SizeConvertUtil.getKcEuSizeFromUs(
                metadata.getBrand(), sizeSystem, sizeValue, targetGender, metadata.getTitle());
        String converted = ebayUsSize(SizeConvertUtil.getKcUsSize(
                metadata.getBrand(), targetGender, euSize, metadata.getTitle()), department);
        return converted == null || converted.isBlank() ? sizeValue : converted;
    }

    private String targetGender(String department) {
        if (BABY_DEPARTMENT.equals(department)) {
            return "baby";
        }
        if (KIDS_DEPARTMENT.equals(department)) {
            return "kids";
        }
        return "Women".equals(department) ? "women" : "men";
    }

    private boolean isKidsDepartment(String department) {
        return KIDS_DEPARTMENT.equals(department) || BABY_DEPARTMENT.equals(department);
    }

    /**
     * 尺码表里的童鞋码带 Y/C/K 后缀（5.5Y、10C），而 eBay 童鞋类目的
     * US Shoe Size 标准值只是数字（5.5、10），提交前把后缀去掉。
     */
    private String ebayUsSize(String usSize, String department) {
        if (usSize == null || !isKidsDepartment(department)) {
            return usSize;
        }
        String stripped = usSize.trim().replaceAll("(?i)[YCK]$", "").trim();
        return stripped.isEmpty() ? usSize : stripped;
    }

    private boolean isCombinedSize(String value) {
        return value != null && value.contains(" Men/") && value.endsWith(" Women");
    }

    private boolean isSelectionOnly(AspectRule rule) {
        return "SELECTION_ONLY".equalsIgnoreCase(rule.mode());
    }

    private Map<String, List<String>> fallbackAspects(EbayProductMetadata metadata,
                                                       String styleCode, String sizeSystem,
                                                       String sizeValue, String department) {
        Map<String, List<String>> result = new LinkedHashMap<>();
        put(result, "Brand", metadata.getBrand());
        if (sizeSystem.startsWith("US")) {
            put(result, "US Shoe Size", sizeValue);
        } else {
            put(result, "EU Shoe Size", sizeValue);
        }
        put(result, "Department", department);
        put(result, "Color", metadata.getColor());
        put(result, "Upper Material", metadata.getUpperMaterial());
        put(result, COUNTRY_OF_ORIGIN_ASPECT, DEFAULT_COUNTRY_OF_ORIGIN);
        return result;
    }

    private void put(Map<String, List<String>> target, String name, String value) {
        if (value != null && !value.isBlank()) {
            target.put(name, List.of(limit(value.trim(), 65)));
        }
    }

    private String department(String sizeSystem, String metadataGender, String title) {
        String normalized = metadataGender == null ? "" : metadataGender.toLowerCase(Locale.ROOT);
        String normalizedTitle = title == null ? "" : title.toLowerCase(Locale.ROOT);
        // 资料库的性别对童鞋只到 "kids" 这一级，先看标题里的年龄段标记：
        // GS=Grade School(大童) 用 Y 码，PS=Preschool(小童)/TD=Toddler(婴童) 用 C 码。
        if (hasBabyMarker(normalizedTitle)) {
            return BABY_DEPARTMENT;
        }
        if (hasKidsMarker(normalizedTitle)) {
            return KIDS_DEPARTMENT;
        }
        if (normalized.contains("baby") || normalized.contains("toddler")
                || normalized.contains("infant")) {
            return BABY_DEPARTMENT;
        }
        if (normalized.contains("women") || normalized.contains("female")) {
            return "Women";
        }
        if (normalized.contains("men") || normalized.contains("male")) {
            return "Men";
        }
        if (normalized.contains("unisex")) {
            return "Unisex Adults";
        }
        if (normalized.contains("kid") || normalized.contains("youth")
                || normalized.contains("grade school")) {
            return KIDS_DEPARTMENT;
        }
        if (normalizedTitle.contains("(wmns)") || normalizedTitle.contains("(women")
                || normalizedTitle.contains(" women's") || normalizedTitle.startsWith("women")) {
            return "Women";
        }
        if ("USW".equals(sizeSystem)) {
            return "Women";
        }
        if ("USM".equals(sizeSystem)) {
            return "Men";
        }
        return null;
    }

    private boolean hasKidsMarker(String normalizedTitle) {
        return normalizedTitle.contains("(gs)") || normalizedTitle.contains("grade school")
                || normalizedTitle.contains("(kids)") || normalizedTitle.contains("(youth)")
                || normalizedTitle.contains("big kids");
    }

    private boolean hasBabyMarker(String normalizedTitle) {
        return normalizedTitle.contains("(ps)") || normalizedTitle.contains("(td)")
                || normalizedTitle.contains("preschool") || normalizedTitle.contains("pre-school")
                || normalizedTitle.contains("toddler") || normalizedTitle.contains("infant")
                || normalizedTitle.contains("(baby)") || normalizedTitle.contains("little kids");
    }

    private String color(EbayProductMetadata metadata) {
        String value = firstPresent(EbayTitleColorExtractor.extract(metadata.getColor()),
                EbayTitleColorExtractor.extract(metadata.getColorway()));
        value = firstPresent(value, EbayTitleColorExtractor.extract(metadata.getTitle()));
        return firstPresent(value, "Multicolor");
    }

    private String inferredStyle(String title) {
        String normalized = title == null ? "" : title.toLowerCase(Locale.ROOT);
        if (normalized.contains("slide") || normalized.contains("slipper")
                || normalized.contains("mule")) {
            return "Slide";
        }
        return "Sneaker";
    }

    private String inferredUpperMaterial(String title) {
        String normalized = title == null ? "" : title.toLowerCase(Locale.ROOT);
        if (normalized.contains("slide") || normalized.contains("foam rnr")
                || normalized.contains("foam runner") || normalized.contains("clog")) {
            return "Rubber";
        }
        return "Leather";
    }

    private String allowedValue(List<String> allowedValues, String expected) {
        return allowedValues.stream()
                .filter(value -> value.equalsIgnoreCase(expected))
                .findFirst()
                .orElse(null);
    }

    private String firstAllowedValue(List<String> allowedValues, String... candidates) {
        for (String candidate : candidates) {
            String match = allowedValue(allowedValues, candidate);
            if (match != null) {
                return match;
            }
        }
        return null;
    }

    private boolean isStandardShoe(String productType) {
        if (productType == null) {
            return false;
        }
        String normalized = productType.toLowerCase(Locale.ROOT);
        return Arrays.stream(new String[]{"shoe", "sneaker", "footwear", "trainer"})
                .anyMatch(normalized::contains);
    }

    private String numericId(String value, String label) {
        String normalized = nonBlank(value, label);
        if (!normalized.matches("[0-9]{1,20}")) {
            throw new IllegalArgumentException(label + "必须是数字");
        }
        return normalized;
    }

    private String nonBlank(String value, String label) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(label + "不能为空");
        }
        return value.trim();
    }

    private String firstPresent(String first, String second) {
        return first != null && !first.isBlank() ? first : second;
    }

    private String limit(String value, int maxLength) {
        return value.length() <= maxLength ? value : value.substring(0, maxLength);
    }

    public record ResolvedTaxonomy(String categoryId, String categoryName,
                                   Map<String, List<String>> aspects, String department) {

        public ResolvedTaxonomy(String categoryId, String categoryName,
                                Map<String, List<String>> aspects) {
            this(categoryId, categoryName, aspects, null);
        }
    }

    private record CategoryChoice(String id, String name) {
    }

    private record AspectRule(String name, boolean required, String mode,
                              int maxLength, List<String> allowedValues) {
    }
}
