package cn.ken.shoes.controller;

import cn.ken.shoes.service.EbayProfitPriceService;
import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import java.util.List;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class EbayProfitPriceControllerTest {
    @Test
    void startsProfitTaskWithBucketFreightsWithoutExcel() {
        EbayProfitPriceService service = mock(EbayProfitPriceService.class);
        when(service.start(eq(1L), any(EbayProfitPriceService.Rules.class))).thenReturn(99L);
        List<BigDecimal> ag = List.of(bd("30"), bd("35"), bd("40"), bd("45"), bd("50"));
        List<BigDecimal> nonAg = List.of(bd("36"), bd("42"), bd("48"), bd("54"), bd("60"));
        var result = new EbayProfitPriceController(service).startProfitPrice(1, ag, nonAg, bd("500"),
                bd("30"), bd("80"), bd("-2"), 6, bd("-20"), null, null, null);
        assertThat(result.getSuccess()).isTrue();
        assertThat(result.getData()).isEqualTo("99");
        verify(service).start(eq(1L), argThat((EbayProfitPriceService.Rules r) -> r.agFreights().equals(ag)
                && r.leadMinSkuCount() == 6 && r.adRateAdjust().compareTo(bd("-2")) == 0 && r.targets().isEmpty()));
    }

    @Test
    void rejectsWrongFreightCount() {
        EbayProfitPriceService service = mock(EbayProfitPriceService.class);
        var result = new EbayProfitPriceController(service).startProfitPrice(1, List.of(bd("30")),
                List.of(bd("30")), bd("500"), bd("30"), bd("80"), null, null, null, null, null, null);
        assertThat(result.getSuccess()).isFalse();
        verify(service, never()).start(anyLong(), any(EbayProfitPriceService.Rules.class));
    }

    private static BigDecimal bd(String value) {
        return new BigDecimal(value);
    }

    @Test
    void startsProfitTaskWithPromoDiscount() {
        EbayProfitPriceService service = mock(EbayProfitPriceService.class);
        when(service.start(eq(1L), any(EbayProfitPriceService.Rules.class))).thenReturn(77L);
        List<BigDecimal> freights = List.of(bd("25"), bd("25"), bd("25"), bd("25"), bd("25"));
        var result = new EbayProfitPriceController(service).startProfitPrice(1, freights, freights, bd("500"),
                bd("-30"), bd("-30"), null, null, null, bd("15"), bd("70"), null);
        assertThat(result.getSuccess()).isTrue();
        assertThat(result.getData()).isEqualTo("77");
        verify(service).start(eq(1L), argThat((EbayProfitPriceService.Rules r) ->
                r.discountPercent().compareTo(bd("15")) == 0 && r.subsidyRate().compareTo(bd("0.105")) == 0));
    }

    @Test
    void rejectsPromoDiscountWithoutSellerShare() {
        EbayProfitPriceService service = mock(EbayProfitPriceService.class);
        List<BigDecimal> freights = List.of(bd("25"), bd("25"), bd("25"), bd("25"), bd("25"));
        var result = new EbayProfitPriceController(service).startProfitPrice(1, freights, freights, bd("500"),
                bd("-30"), bd("-30"), null, null, null, bd("15"), null, null);
        assertThat(result.getSuccess()).isFalse();
        verify(service, never()).start(anyLong(), any(EbayProfitPriceService.Rules.class));
    }
}
