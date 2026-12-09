package cn.ken.shoes.util;

import cn.ken.shoes.model.entity.SizeChartDO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** 线上 Puma 与 Converse（Chuck / 其他系列）尺码表转换测试。 */
class SizeConvertUtilTest {

    @BeforeEach
    void setUp() {
        // 女款行放前面，确保结果不依赖行的顺序；女款行 us_size 填的是男码
        SizeConvertUtil.initCache(List.of(
                row("PUMA", "Puma", "WOMENS", "40.5", "8.5", "9.5"),
                row("PUMA", "Puma", "WOMENS", "39", "7.5", "8.5"),
                row("PUMA", "Puma", "WOMENS", "36", "5", "6"),
                row("PUMA", "Puma", "MENS", "41", "8.5", "10"),
                row("PUMA", "Puma", "MENS", "39", "7", "8.5"),
                row("PUMA", "Puma", "MENS", "37", "5", "6.5"),
                // Converse 其他系列
                row("Converse", "Converse", "MENS", "38.5", "6", "7.5"),
                row("Converse", "Converse", "MENS", "39", "6.5", "8"),
                row("Converse", "Converse", "MENS", "40", "7", "8.5"),
                row("Converse", "Converse", "WOMENS", "39", "6.5", "8"),
                row("Converse", "Converse", "WOMENS", "40", "7", "8.5"),
                kidsRow("Converse", "Converse", "KIDS", "35", "3"),
                // Converse Chuck 系列（stockx_brand 留空，避免污染 BrandUtil）
                row("Converse Chuck", null, "MENS", "39", "6", "8"),
                row("Converse Chuck", null, "MENS", "39.5", "6.5", "8.5"),
                row("Converse Chuck", null, "MENS", "41.5", "8", "10"),
                row("Converse Chuck", null, "WOMENS", "39", "6", "8"),
                row("Converse Chuck", null, "WOMENS", "39.5", "6.5", "8.5")));
    }

    @Test
    void ebayMensSizeUsesMensRowsByDefault() {
        assertThat(SizeConvertUtil.getKcEuSizeFromUs("PUMA", "USM", "8.5")).isEqualTo("41");
        assertThat(SizeConvertUtil.getKcEuSizeFromUs("PUMA", "USM", "5")).isEqualTo("37");
    }

    @Test
    void ebayUsesProductGenderRowsWhenKnown() {
        assertThat(SizeConvertUtil.getKcEuSizeFromUs("PUMA", "USM", "8.5", "Women")).isEqualTo("40.5");
        assertThat(SizeConvertUtil.getKcEuSizeFromUs("PUMA", "USM", "8.5", "Men")).isEqualTo("41");
        assertThat(SizeConvertUtil.getKcEuSizeFromUs("PUMA", "USW", "8.5")).isEqualTo("39");
    }

    @Test
    void stockXWomensSizeUsesWomensColumn() {
        assertThat(SizeConvertUtil.getStockXEuSize("Puma", "8.5")).isEqualTo("41");
        assertThat(SizeConvertUtil.getStockXEuSize("Puma", "5")).isEqualTo("37");
        assertThat(SizeConvertUtil.getStockXEuSize("Puma", "8.5W")).isEqualTo("39");
        assertThat(SizeConvertUtil.getStockXEuSize("Puma", "6W")).isEqualTo("36");
    }

    @Test
    void converseChuckTitleRoutesToChuckSizeChart() {
        String chuckTitle = "Converse Chuck Taylor All Star 70 Hi Sky High Farm Workwear";
        String otherTitle = "Converse Run Star Hike High 'White Black Gum'";

        // EU -> US
        assertThat(SizeConvertUtil.getKcUsSize("Converse", "men", "39", chuckTitle)).isEqualTo("6");
        assertThat(SizeConvertUtil.getKcUsSize("Converse", "men", "39.5", chuckTitle)).isEqualTo("6.5");
        assertThat(SizeConvertUtil.getKcUsSize("Converse", "women", "39.5", chuckTitle)).isEqualTo("8.5");
        assertThat(SizeConvertUtil.getKcUsSizeDisplay("Converse", "men", "39", chuckTitle))
                .isEqualTo("6 Men/8 Women");
        // Chuck 表里不存在 38.5，不得回退到普通表
        assertThat(SizeConvertUtil.getKcUsSize("Converse", "men", "38.5", chuckTitle)).isNull();

        // 非 Chuck 标题走普通表
        assertThat(SizeConvertUtil.getKcUsSize("Converse", "men", "39", otherTitle)).isEqualTo("6.5");
        assertThat(SizeConvertUtil.getKcUsSize("Converse", "men", "38.5", otherTitle)).isEqualTo("6");
        assertThat(SizeConvertUtil.getKcUsSize("Converse", "men", "39.5", otherTitle)).isNull();
        assertThat(SizeConvertUtil.getKcUsSizeDisplay("Converse", "men", "39", otherTitle))
                .isEqualTo("6.5 Men/8 Women");

        // US -> EU
        assertThat(SizeConvertUtil.getKcEuSizeFromUs("Converse", "USM", "6.5", "men", chuckTitle)).isEqualTo("39.5");
        assertThat(SizeConvertUtil.getKcEuSizeFromUs("Converse", "USW", "8.5", "women", chuckTitle)).isEqualTo("39.5");
        assertThat(SizeConvertUtil.getKcEuSizeFromUs("Converse", "USM", "6.5", "men", otherTitle)).isEqualTo("39");
        assertThat(SizeConvertUtil.getKcEuSizeFromUs("Converse", "USW", "8.5", "women", otherTitle)).isEqualTo("40");

        // StockX 兜底转换
        assertThat(SizeConvertUtil.getStockXEuSize("Converse", "6.5", chuckTitle)).isEqualTo("39.5");
        assertThat(SizeConvertUtil.getStockXEuSize("Converse", "8.5W", chuckTitle)).isEqualTo("39.5");
        assertThat(SizeConvertUtil.getStockXEuSize("Converse", "6.5", otherTitle)).isEqualTo("39");
        assertThat(SizeConvertUtil.getStockXEuSize("Converse", "8.5W", otherTitle)).isEqualTo("40");

        // 童鞋回退到 Converse KIDS 表
        assertThat(SizeConvertUtil.getKcUsSize("Converse", "kids", "35", "Converse Chuck Taylor All Star (GS)"))
                .isEqualTo("3");
    }

    private static SizeChartDO row(String brand, String stockxBrand, String gender,
                                   String eu, String menUs, String womenUs) {
        SizeChartDO chart = new SizeChartDO();
        chart.setBrand(brand);
        chart.setStockxBrand(stockxBrand);
        chart.setGender(gender);
        chart.setEuSize(eu);
        chart.setUsSize(menUs);
        chart.setMenUSSize(menUs);
        chart.setWomenUSSize(womenUs);
        return chart;
    }

    private static SizeChartDO kidsRow(String brand, String stockxBrand, String gender, String eu, String us) {
        SizeChartDO chart = new SizeChartDO();
        chart.setBrand(brand);
        chart.setStockxBrand(stockxBrand);
        chart.setGender(gender);
        chart.setEuSize(eu);
        chart.setUsSize(us);
        return chart;
    }
}
