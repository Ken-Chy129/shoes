package cn.ken.shoes.client;

import cn.ken.shoes.model.entity.PoisonPriceDO;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.assertj.core.groups.Tuple;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

class PoisonClientPartnerBatchPriceTest {

    @Test
    void parsesPartnerBatchPricesAndFiltersZeroPrices() {
        String updateTime = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        String response = """
                {
                  "code": 200,
                  "sku_list": [
                    {
                      "article_number": "FW2499",
                      "update_time": "%s",
                      "data": [
                        {"size": "36", "minprice": 152000},
                        {"size": "36.5", "minprice": 145900},
                        {"size": "37", "minprice": 0}
                      ]
                    }
                  ]
                }
                """.formatted(updateTime);

        Optional<List<PoisonPriceDO>> parsed = PoisonClient.parsePartnerBatchPriceResponse(response);

        assertThat(parsed).isPresent();
        assertThat(parsed.orElseThrow())
                .extracting(PoisonPriceDO::getModelNo, PoisonPriceDO::getEuSize, PoisonPriceDO::getPrice)
                .containsExactlyInAnyOrder(
                        Tuple.tuple("FW2499", "36", 1520),
                        Tuple.tuple("FW2499", "36.5", 1459)
                );
    }

    @Test
    void parsesNormalAndLightningChannelPricesAndAppliesMaxPriceCap() throws Exception {
        String updateTime = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        String response = """
                {
                  "code": 200,
                  "sku_list": [
                    {
                      "article_number": "FW2499",
                      "update_time": "%s",
                      "data": [
                        {"size": "36", "极速发货": 0.0, "普通发货": 165900.0, "闪电直发": 189900.0, "品牌直发": 0.0, "minprice": 165900.0},
                        {"size": "36.5", "极速发货": 0.0, "普通发货": 180800.0, "闪电直发": 0.0, "品牌直发": 0.0, "minprice": 180800.0},
                        {"size": "42.5", "极速发货": 0.0, "普通发货": 0.0, "闪电直发": 59700.0, "品牌直发": 0.0, "minprice": 59700.0},
                        {"size": "43", "极速发货": 0.0, "普通发货": 480000.0, "闪电直发": 520000.0, "品牌直发": 0.0, "minprice": 480000.0}
                      ]
                    }
                  ]
                }
                """.formatted(updateTime);

        List<PoisonPriceDO> prices = PoisonClient.parsePartnerBatchPriceResponse(response).orElseThrow();

        assertThat(prices)
                .extracting(
                        PoisonPriceDO::getEuSize,
                        PoisonPriceDO::getPrice,
                        PoisonPriceDO::getNormalPrice,
                        PoisonPriceDO::getLightningPrice,
                        PoisonPriceDO::isChannelResolved)
                .containsExactly(
                        Tuple.tuple("36", 1659, 1659, 1899, true),
                        Tuple.tuple("36.5", 1808, 1808, null, true),
                        Tuple.tuple("42.5", 597, null, 597, true),
                        Tuple.tuple("43", 4800, 4800, null, true)
                );

        ObjectMapper mapper = new ObjectMapper();
        JsonNode size365Json = mapper.readTree(mapper.writeValueAsString(prices.get(1)));
        assertThat(size365Json.get("price").intValue()).isEqualTo(1808);
        assertThat(size365Json.get("normalPrice").intValue()).isEqualTo(1808);
        assertThat(size365Json.has("lightningPrice")).isTrue();
        assertThat(size365Json.get("lightningPrice").isNull()).isTrue();
        assertThat(size365Json.has("channelResolved")).isFalse();
    }

    @Test
    void mergesMultipleSkusForSameEuSizeByChannelMinimums() {
        String updateTime = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        String response = """
                {
                  "code": 200,
                  "sku_list": [
                    {
                      "article_number": "JS4442",
                      "update_time": "%s",
                      "data": [
                        {"size": "粉蓝色 38", "普通发货": 21700.0, "闪电直发": 0.0, "minprice": 21700.0},
                        {"size": "白黑色 38", "普通发货": 23000.0, "闪电直发": 22500.0, "minprice": 22500.0}
                      ]
                    }
                  ]
                }
                """.formatted(updateTime);

        List<PoisonPriceDO> prices = PoisonClient.parsePartnerBatchPriceResponse(response).orElseThrow();

        assertThat(prices)
                .extracting(
                        PoisonPriceDO::getEuSize,
                        PoisonPriceDO::getPrice,
                        PoisonPriceDO::getNormalPrice,
                        PoisonPriceDO::getLightningPrice)
                .containsExactly(Tuple.tuple("38", 217, 217, 225));
    }

    @Test
    void treatsPartnerApiErrorsAsUnavailableForFallback() {
        Optional<List<PoisonPriceDO>> parsed = PoisonClient.parsePartnerBatchPriceResponse(
                "{\"code\":401,\"message\":\"unauthorized\"}"
        );

        assertThat(parsed).isEmpty();
    }

    @Test
    void treatsSuccessfulEmptyResponseAsConfirmedNoPrice() {
        Optional<List<PoisonPriceDO>> parsed = PoisonClient.parsePartnerBatchPriceResponse(
                "{\"code\":200,\"sku_list\":[]}"
        );

        assertThat(parsed).isPresent();
        assertThat(parsed.orElseThrow()).isEmpty();
    }

    @Test
    void detectsPartnerRateLimitResponses() {
        assertThat(PoisonClient.isPartnerRateLimited(
                "{\"error\":\"rate_limit_exceeded\",\"httpStatusCode\":429,\"transportHttpStatus\":429}"))
                .isTrue();
        assertThat(PoisonClient.isPartnerRateLimited("{\"error\":\"rate_limit_exceeded\"}")).isTrue();
        assertThat(PoisonClient.isPartnerRateLimited("{\"code\":200,\"sku_list\":[]}")).isFalse();
        assertThat(PoisonClient.isPartnerRateLimited(null)).isFalse();
    }

    @Test
    void legacyDistTokenExpiredIsTechnicalFailure() {
        assertThat(PoisonClient.parseLegacyDistResponse(
                "{\"code\":30400002,\"msg\":\"access token expired\"}", 1)).isEmpty();
        assertThat(PoisonClient.parseLegacyDistResponse(null, 1)).isEmpty();
        assertThat(PoisonClient.parseLegacyDistResponse(
                "{\"code\":200,\"data\":{\"spuList\":[]}}", 1)).contains(List.of());
    }
}
