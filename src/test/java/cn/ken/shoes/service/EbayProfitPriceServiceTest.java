package cn.ken.shoes.service;

import cn.ken.shoes.client.EbayMarketingApiClient;
import cn.ken.shoes.client.EbayBrowseApiClient;
import cn.ken.shoes.client.EbaySellApiClient;
import cn.ken.shoes.client.EbayTradingApiClient;
import cn.ken.shoes.client.PoisonClient;
import cn.ken.shoes.config.EbayProperties;
import cn.ken.shoes.config.PriceSwitch;
import cn.ken.shoes.manager.TaskInputSnapshotStore;
import cn.ken.shoes.mapper.EbayListingMapper;
import cn.ken.shoes.mapper.TaskItemMapper;
import cn.ken.shoes.mapper.TaskMapper;
import cn.ken.shoes.model.entity.EbayListingDO;
import cn.ken.shoes.model.entity.PoisonPriceDO;
import cn.ken.shoes.model.entity.TaskDO;
import cn.ken.shoes.model.entity.TaskItemDO;
import cn.ken.shoes.model.excel.EbayProfitTargetExcel;
import cn.ken.shoes.model.excel.EbayProfitRuleExcel;
import cn.ken.shoes.service.EbayProfitPriceService.Action;
import cn.ken.shoes.service.EbayProfitPriceService.Decision;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.*;

class EbayProfitPriceServiceTest {

    private static final BigDecimal RATE = new BigDecimal("6.7");
    private static final BigDecimal FREIGHT = new BigDecimal("25");
    private static final BigDecimal AD = new BigDecimal("4");

    @Test
    void usesExactProfitForRaisingKeepingAndLoweringAtBoundary() {
        BigDecimal cost = new BigDecimal("103");
        BigDecimal target = new BigDecimal("50");
        Decision raised = EbayProfitPriceService.decide(new BigDecimal("36"), 1, cost, AD, target, RATE, FREIGHT);
        assertThat(raised.newPrice()).isEqualByComparingTo("36.40");
        assertThat(raised.profitAfterStep()).isEqualByComparingTo("50.001044");
        assertThat(EbayProfitCalculator.exactProfit(new BigDecimal("36.39"), AD, RATE, cost, FREIGHT))
                .isLessThan(target);
        Decision kept = EbayProfitPriceService.decide(new BigDecimal("36.40"), 1, cost, AD, target, RATE, FREIGHT);
        assertThat(kept.action()).isEqualTo(Action.KEEP);
        Decision lowered = EbayProfitPriceService.decide(new BigDecimal("37.40"), 1, cost, AD, target, RATE, FREIGHT);
        assertThat(lowered.action()).isEqualTo(Action.LOWER_PRICE);
        assertThat(lowered.newPrice()).isEqualByComparingTo("36.40");
        // Exact equality still fails the strict > comparison.
        Decision equal = EbayProfitPriceService.decide(new BigDecimal("36.40"), 1, cost, AD,
                new BigDecimal("50.001044"), RATE, FREIGHT);
        assertThat(equal.action()).isEqualTo(Action.RAISE_PRICE);
        assertThat(equal.newPrice()).isEqualByComparingTo("36.41");
    }

    private TaskMapper taskMapper;
    private TaskItemMapper taskItemMapper;
    private EbayListingMapper listingMapper;
    private EbaySellApiClient sellClient;
    private EbayTradingApiClient tradingClient;
    private EbayMarketingApiClient marketingClient;
    private PoisonClient poisonClient;
    private TaskInputSnapshotStore snapshotStore;
    private EbaySpecialFreightService specialFreightService;
    private EbayBrowseApiClient browseClient;
    private EbayProfitPriceService service;
    private List<Runnable> started;
    private Double oldRate;
    private Integer oldFreight;

    @BeforeEach
    void setUp() {
        taskMapper = mock(TaskMapper.class);
        taskItemMapper = mock(TaskItemMapper.class);
        listingMapper = mock(EbayListingMapper.class);
        sellClient = mock(EbaySellApiClient.class);
        tradingClient = mock(EbayTradingApiClient.class);
        marketingClient = mock(EbayMarketingApiClient.class);
        poisonClient = mock(PoisonClient.class);
        snapshotStore = mock(TaskInputSnapshotStore.class);
        specialFreightService = mock(EbaySpecialFreightService.class);
        browseClient = mock(EbayBrowseApiClient.class);
        EbayProperties properties = new EbayProperties();
        properties.setDefaultMarketplaceId("EBAY_US");
        properties.setDefaultCurrency("USD");
        oldRate = PriceSwitch.EXCHANGE_RATE;
        oldFreight = PriceSwitch.FREIGHT;
        PriceSwitch.EXCHANGE_RATE = 6.7d;
        PriceSwitch.FREIGHT = 25;
        started = new ArrayList<>();
        service = new EbayProfitPriceService(taskMapper, taskItemMapper, listingMapper, sellClient, tradingClient,
                marketingClient, poisonClient, snapshotStore, properties, specialFreightService, browseClient,
                started::add);
        when(sellClient.bulkUpdatePriceQuantity(anyList())).thenAnswer(invocation -> {
            List<EbaySellApiClient.OfferPriceQuantity> updates = invocation.getArgument(0);
            return updates.stream().map(u -> new EbaySellApiClient.OfferUpdateResult(u.sku(), u.offerId(), 200, null))
                    .toList();
        });
    }

    @AfterEach
    void tearDown() {
        PriceSwitch.EXCHANGE_RATE = oldRate;
        PriceSwitch.FREIGHT = oldFreight;
    }

    // x=150, g=4% -> 利润 = 128.05065*6.7 - 得物价 - 25 = 857.94 - 得物价 - 25

    @Test
    void lowersDirectlyToLowestProfitablePriceInsteadOfOneDollarStep() {
        // x=150 利润 332.94，目标 100：直接跳到最低盈利价，远低于 149
        BigDecimal poison = new BigDecimal("500");
        BigDecimal target = new BigDecimal("100");
        Decision d = EbayProfitPriceService.decide(new BigDecimal("150"), 1, poison, AD, target, RATE, FREIGHT);
        assertThat(d.action()).isEqualTo(Action.LOWER_PRICE);
        assertThat(d.newPrice()).isLessThan(new BigDecimal("149"));
        assertThat(d.newQuantity()).isNull();
        assertThat(d.profit()).isEqualByComparingTo("332.939355");
        assertThat(d.profitAfterStep()).isGreaterThan(target);
        assertThat(EbayProfitCalculator.exactProfit(d.newPrice().subtract(new BigDecimal("0.01")), AD, RATE,
                poison, FREIGHT)).isLessThanOrEqualTo(target);
        // 再跑一轮价格不再变化
        Decision again = EbayProfitPriceService.decide(d.newPrice(), 1, poison, AD, target, RATE, FREIGHT);
        assertThat(again.action()).isEqualTo(Action.KEEP);
    }

    @Test
    void lowersHighPriceTo150WhenOnlyHighFeeTierIsProfitable() {
        // 目标 300：<150 走 12.7% 档位都不盈利，≥150 才盈利，最低盈利价正好是 150.00
        Decision d = EbayProfitPriceService.decide(new BigDecimal("200"), 1, new BigDecimal("500"), AD,
                new BigDecimal("300"), RATE, FREIGHT);
        assertThat(d.action()).isEqualTo(Action.LOWER_PRICE);
        assertThat(d.newPrice()).isEqualByComparingTo("150.00");
        assertThat(d.profitAfterStep()).isGreaterThan(new BigDecimal("300"));
    }

    @Test
    void keepsPriceWhenAlreadyAtLowestProfitablePrice() {
        Decision d = EbayProfitPriceService.decide(new BigDecimal("150"), 1, new BigDecimal("500"), AD,
                new BigDecimal("300"), RATE, FREIGHT);
        assertThat(d.action()).isEqualTo(Action.KEEP);
        assertThat(d.newPrice()).isNull();
    }

    @Test
    void raisesToLowestCentThatIsProfitable() {
        Decision d = EbayProfitPriceService.decide(new BigDecimal("150"), 2, new BigDecimal("500"), AD,
                new BigDecimal("332.94"), RATE, FREIGHT);
        assertThat(d.action()).isEqualTo(Action.RAISE_PRICE);
        assertThat(d.newPrice()).isGreaterThan(new BigDecimal("150"));
        assertThat(d.profitAfterStep()).isGreaterThan(new BigDecimal("332.94"));
        assertThat(EbayProfitCalculator.exactProfit(d.newPrice().subtract(new BigDecimal("0.01")), AD, RATE,
                new BigDecimal("500"), FREIGHT)).isLessThanOrEqualTo(new BigDecimal("332.94"));
        assertThat(d.newQuantity()).isNull();
    }

    @Test
    void raisesAndRestoresWhenNotProfitableAndNoStock() {
        Decision d = EbayProfitPriceService.decide(new BigDecimal("150"), 0, new BigDecimal("900"), AD,
                new BigDecimal("0"), RATE, FREIGHT);
        assertThat(d.action()).isEqualTo(Action.RAISE_AND_RESTORE);
        assertThat(d.newPrice()).isGreaterThan(new BigDecimal("150"));
        assertThat(d.newQuantity()).isEqualTo(1);
    }

    @Test
    void raisingCanStopExactlyAtFeeThreshold() {
        Decision d = EbayProfitPriceService.decide(new BigDecimal("149"), 1, new BigDecimal("500"), AD,
                new BigDecimal("300"), RATE, FREIGHT);
        assertThat(d.action()).isEqualTo(Action.RAISE_PRICE);
        assertThat(d.newPrice()).isEqualByComparingTo("150.00");
        assertThat(d.profitAfterStep()).isGreaterThan(new BigDecimal("300"));
    }

    @Test
    void findsMinimalProfitableCentOnBothSidesOf150() {
        for (String cost : List.of("100", "500", "1000", "2500")) {
            for (String ad : List.of("0", "4", "15")) {
                BigDecimal poison = new BigDecimal(cost);
                BigDecimal rate = new BigDecimal(ad);
                Decision d = EbayProfitPriceService.decide(new BigDecimal("10"), 1, poison, rate,
                        new BigDecimal("50"), RATE, FREIGHT);
                assertThat(d.action()).isEqualTo(Action.RAISE_PRICE);
                assertThat(d.profitAfterStep()).isGreaterThan(new BigDecimal("50"));
                assertThat(EbayProfitCalculator.exactProfit(d.newPrice().subtract(new BigDecimal("0.01")),
                        rate, RATE, poison, FREIGHT)).isLessThanOrEqualTo(new BigDecimal("50"));
            }
        }
    }

    @Test
    void roundUsesTaskFreightRatherThanGlobalConfiguration() {
        when(listingMapper.selectActive()).thenReturn(List.of(listing("SKU-A", "offer-A", "AAA-1", "HK")));
        when(marketingClient.getRunningAdRates()).thenReturn(Map.of("L-A", AD));
        when(poisonClient.batchQueryPrice(anyList())).thenReturn(List.of(poison("AAA-1", 500)));
        pages(List.of(sku("SKU-A", "L-A", "150", 1)));
        // Global freight=25 would keep $150 at target ¥300; task freight=100 must raise the price.
        service.runSingleRound(7L, 1, new BigDecimal("300"), new BigDecimal("100"), Map.of(), new AtomicBoolean());
        verify(sellClient).bulkUpdatePriceQuantity(argThat(updates -> updates.size() == 1
                && updates.get(0).price().compareTo(new BigDecimal("150")) > 0
                && updates.get(0).availableQuantity() == null));
    }

    @Test
    void rejectsInvalidFreightBeforeCreatingTask() {
        for (BigDecimal freight : List.of(new BigDecimal("-1"), new BigDecimal("100001"))) {
            assertThatThrownBy(() -> service.start(1, BigDecimal.ZERO, freight, List.of()))
                    .hasMessageContaining("运费");
        }
        assertThatThrownBy(() -> service.start(1, BigDecimal.ZERO, null, List.of()))
                .hasMessageContaining("运费");
        verify(taskMapper, never()).insert(any(TaskDO.class));
    }

    @Test
    void restoresStockWhenProfitableAndOutOfStock() {
        Decision keep = EbayProfitPriceService.decide(new BigDecimal("150"), 0, new BigDecimal("500"), AD,
                new BigDecimal("300"), RATE, FREIGHT);
        assertThat(keep.action()).isEqualTo(Action.RESTORE);
        assertThat(keep.newQuantity()).isEqualTo(1);
        assertThat(keep.newPrice()).isNull();

        Decision lower = EbayProfitPriceService.decide(new BigDecimal("150"), 0, new BigDecimal("500"), AD,
                new BigDecimal("100"), RATE, FREIGHT);
        assertThat(lower.action()).isEqualTo(Action.LOWER_AND_RESTORE);
        assertThat(lower.newPrice()).isLessThan(new BigDecimal("149"));
        assertThat(lower.newQuantity()).isEqualTo(1);
    }

    @Test
    void treatsMissingPoisonPriceAsNotProfitable() {
        assertThat(EbayProfitPriceService.decide(new BigDecimal("150"), 1, null, AD, BigDecimal.ZERO, RATE, FREIGHT)
                .action()).isEqualTo(Action.ZERO_STOCK);
        assertThat(EbayProfitPriceService.decide(new BigDecimal("150"), 0, null, AD, BigDecimal.ZERO, RATE, FREIGHT)
                .action()).isEqualTo(Action.ALREADY_ZERO);
    }

    @Test
    void runsOneRoundUsingLivePricesAdRatesAndPerStyleTargets() {
        when(listingMapper.selectActive()).thenReturn(List.of(
                listing("SKU-A", "offer-A", "AAA-1", "HK"),
                listing("SKU-B", "offer-B", "BBB-2", "HK"),
                listing("SKU-US", "offer-US", "CCC-3", "US")));
        pages(List.of(
                sku("SKU-A", "L-A", "150", 1),
                sku("SKU-B", "L-B", "150", 1),
                sku("SKU-US", "L-US", "150", 1)));
        when(marketingClient.getRunningAdRates()).thenReturn(Map.of("L-A", AD));
        when(poisonClient.batchQueryPrice(anyList())).thenReturn(List.of(
                poison("AAA-1", 500), poison("BBB-2", 500)));

        // A：默认目标 100，广告 4% -> 降价；B：Excel 设目标 900 -> 调高至盈利
        service.runSingleRound(7L, 1, new BigDecimal("100"), Map.of("BBB-2", new BigDecimal("900")),
                new AtomicBoolean());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<EbaySellApiClient.OfferPriceQuantity>> sent = ArgumentCaptor.forClass(List.class);
        verify(sellClient).bulkUpdatePriceQuantity(sent.capture());
        assertThat(sent.getValue()).hasSize(2);
        EbaySellApiClient.OfferPriceQuantity a = sent.getValue().stream().filter(u -> u.sku().equals("SKU-A"))
                .findFirst().orElseThrow();
        BigDecimal expectedA = EbayProfitPriceService.minimumProfitablePrice(new BigDecimal("500"), AD,
                new BigDecimal("100"), RATE, FREIGHT);
        assertThat(expectedA).isLessThan(new BigDecimal("149"));
        assertThat(a.price()).isEqualByComparingTo(expectedA);
        assertThat(a.availableQuantity()).isNull();
        EbaySellApiClient.OfferPriceQuantity b = sent.getValue().stream().filter(u -> u.sku().equals("SKU-B"))
                .findFirst().orElseThrow();
        assertThat(b.price()).isGreaterThan(new BigDecimal("150"));
        assertThat(b.availableQuantity()).isNull();

        verify(poisonClient).batchQueryPrice(argThat(list -> !list.contains("CCC-3")));
        ArgumentCaptor<TaskItemDO> items = ArgumentCaptor.forClass(TaskItemDO.class);
        verify(taskItemMapper, times(2)).insert(items.capture());
        assertThat(items.getAllValues()).extracting(TaskItemDO::getOperateResult)
                .anySatisfy(r -> assertThat(r).startsWith("降价").contains("广告4%"))
                .anySatisfy(r -> assertThat(r).startsWith("调价至盈利").contains("目标¥900"));
        verify(listingMapper).updatePriceAndQuantity("SKU-A", expectedA, 1);
        verify(listingMapper).updatePriceAndQuantity(eq("SKU-B"), argThat(price -> price.compareTo(new BigDecimal("150")) > 0), eq(1));
    }

    @Test
    void abortsRoundWithoutChangesWhenAdRatesUnavailable() {
        when(listingMapper.selectActive()).thenReturn(List.of(listing("SKU-A", "offer-A", "AAA-1", "HK")));
        pages(List.of(sku("SKU-A", "L-A", "150", 1)));
        when(marketingClient.getRunningAdRates()).thenThrow(new RuntimeException("403"));

        assertThatThrownBy(() -> service.runSingleRound(7L, 1, BigDecimal.ZERO, Map.of(), new AtomicBoolean()))
                .hasMessageContaining("403");
        verify(tradingClient, never()).forEachActiveSkuPage(any(), any());
        verify(sellClient, never()).bulkUpdatePriceQuantity(anyList());
    }

    @Test
    void processesEachPageBeforeReadingTheNextAndSkipsDuplicatesAcrossPages() {
        when(listingMapper.selectActive()).thenReturn(List.of(
                listing("SKU-A", "offer-A", "AAA-1", "HK"),
                listing("SKU-B", "offer-B", "BBB-2", "HK")));
        when(marketingClient.getRunningAdRates()).thenReturn(Map.of());
        when(poisonClient.batchQueryPrice(anyList())).thenReturn(List.of(
                poison("AAA-1", 500), poison("BBB-2", 500)));
        List<String> events = new ArrayList<>();
        when(sellClient.bulkUpdatePriceQuantity(anyList())).thenAnswer(invocation -> {
            List<EbaySellApiClient.OfferPriceQuantity> updates = invocation.getArgument(0);
            updates.forEach(u -> events.add("write:" + u.sku()));
            return updates.stream().map(u -> new EbaySellApiClient.OfferUpdateResult(u.sku(), u.offerId(), 200, null))
                    .toList();
        });
        doAnswer(invocation -> {
            java.util.function.Consumer<EbayTradingApiClient.ActiveSkuPage> consumer = invocation.getArgument(1);
            events.add("page1");
            consumer.accept(new EbayTradingApiClient.ActiveSkuPage(1, 2, List.of(sku("SKU-A", "L-A", "150", 1))));
            events.add("page2");
            // 页边界移动导致 SKU-A 在第 2 页再次出现：一轮内不能降两次价
            consumer.accept(new EbayTradingApiClient.ActiveSkuPage(2, 2, List.of(
                    sku("SKU-A", "L-A", "150", 1), sku("SKU-B", "L-B", "150", 1))));
            return null;
        }).when(tradingClient).forEachActiveSkuPage(any(), any());

        service.runSingleRound(7L, 1, new BigDecimal("100"), Map.of(), new AtomicBoolean());

        assertThat(events).containsExactly("page1", "write:SKU-A", "page2", "write:SKU-B");
        verify(poisonClient, times(2)).batchQueryPrice(anyList());
        verify(taskMapper).updateTaskFailReason(7L, null);
    }

    @Test
    void stopsRepricingListingsRemovedByEbayForPolicyViolations() {
        when(listingMapper.selectActive()).thenReturn(List.of(listing("SKU-A", "offer-A", "AAA-1", "HK")));
        when(marketingClient.getRunningAdRates()).thenReturn(Map.of());
        when(poisonClient.batchQueryPrice(anyList())).thenReturn(List.of(poison("AAA-1", 500)));
        when(sellClient.bulkUpdatePriceQuantity(anyList())).thenAnswer(invocation -> {
            List<EbaySellApiClient.OfferPriceQuantity> updates = invocation.getArgument(0);
            return updates.stream().map(u -> new EbaySellApiClient.OfferUpdateResult(u.sku(), u.offerId(), 400,
                    "HTTP 400: 25097: This listing has been removed for violating Counterfeit items policy."))
                    .toList();
        });
        pages(List.of(sku("SKU-A", "L-A", "150", 1)));

        service.runSingleRound(7L, 1, new BigDecimal("100"), Map.of(), new AtomicBoolean());

        verify(listingMapper).markGroupEnded("AAA-1", "hk");
        ArgumentCaptor<TaskItemDO> item = ArgumentCaptor.forClass(TaskItemDO.class);
        verify(taskItemMapper).insert(item.capture());
        assertThat(item.getValue().getOperateResult()).contains("25097").contains("已停止改价");
        verify(taskMapper).updateTaskFailReason(7L, null);
        verify(listingMapper, never()).updatePriceAndQuantity(anyString(), any(), any());
    }

    @Test
    void withdrawsTheListingOnlyWhenNoSizeOnItHasAPoisonPrice() {
        EbayListingDO a42 = listing("SKU-A42", "offer-A42", "AAA-1", "HK");
        EbayListingDO b42 = listing("SKU-B42", "offer-B42", "BBB-2", "HK");
        EbayListingDO b43 = listing("SKU-B43", "offer-B43", "BBB-2", "HK");
        b43.setEuSize("43");
        when(listingMapper.selectActive()).thenReturn(List.of(a42, b42, b43));
        when(marketingClient.getRunningAdRates()).thenReturn(Map.of());
        PoisonPriceDO b43Price = poison("BBB-2", 500);
        b43Price.setEuSize("43");
        // AAA-1 整组无价；BBB-2 的 42 码无价但 43 码有价。
        when(poisonClient.batchQueryPrice(anyList())).thenReturn(List.of(b43Price));
        when(sellClient.bulkUpdatePriceQuantity(anyList())).thenAnswer(invocation -> {
            List<EbaySellApiClient.OfferPriceQuantity> updates = invocation.getArgument(0);
            return updates.stream().map(u -> Integer.valueOf(0).equals(u.availableQuantity())
                    ? new EbaySellApiClient.OfferUpdateResult(u.sku(), u.offerId(), 400, "HTTP 400: 25004: quantity")
                    : new EbaySellApiClient.OfferUpdateResult(u.sku(), u.offerId(), 200, null)).toList();
        });
        pages(List.of(sku("SKU-A42", "L-A", "150", 1),
                sku("SKU-B42", "L-B", "150", 1), sku("SKU-B43", "L-B", "150", 1)));

        service.runSingleRound(7L, 1, new BigDecimal("100"), Map.of(), new AtomicBoolean());

        verify(sellClient).withdrawOfferByInventoryItemGroup(
                EbayListingFactory.inventoryGroupKey("AAA-1", cn.ken.shoes.model.ebay.EbayListingRegion.HK), "EBAY_US");
        verify(sellClient, times(1)).withdrawOfferByInventoryItemGroup(anyString(), anyString());
        verify(listingMapper).markGroupEnded("AAA-1", "hk");
        verify(listingMapper, never()).markGroupEnded(eq("BBB-2"), anyString());
        verify(taskMapper).updateTaskFailReason(7L, "本轮有 1 个商品处理失败");
    }

    @Test
    void keepsEarlierPagesWhenALaterPageFails() {
        when(listingMapper.selectActive()).thenReturn(List.of(listing("SKU-A", "offer-A", "AAA-1", "HK")));
        when(marketingClient.getRunningAdRates()).thenReturn(Map.of());
        when(poisonClient.batchQueryPrice(anyList())).thenReturn(List.of(poison("AAA-1", 500)));
        doAnswer(invocation -> {
            java.util.function.Consumer<EbayTradingApiClient.ActiveSkuPage> consumer = invocation.getArgument(1);
            consumer.accept(new EbayTradingApiClient.ActiveSkuPage(1, 3, List.of(sku("SKU-A", "L-A", "150", 1))));
            throw new RuntimeException("GetSellerList timeout");
        }).when(tradingClient).forEachActiveSkuPage(any(), any());

        assertThatThrownBy(() -> service.runSingleRound(7L, 1, new BigDecimal("100"), Map.of(), new AtomicBoolean()))
                .isInstanceOf(EbayProfitPriceService.RoundInterruptedException.class)
                .hasMessageContaining("第2页").hasMessageContaining("前1页已处理");
        verify(sellClient).bulkUpdatePriceQuantity(anyList());
    }

    @Test
    void calculationFailuresDoNotBlockSamePageOrFollowingPages() {
        when(listingMapper.selectActive()).thenReturn(List.of(
                listing("BAD", "offer-bad", "BAD", "HK"),
                listing("LIMIT", "offer-limit", "LIMIT", "HK"),
                listing("A", "offer-A", "A", "HK"), listing("B", "offer-B", "B", "HK")));
        // With 90% ads, raising cannot reach the target even at the safety limit.
        when(marketingClient.getRunningAdRates()).thenReturn(Map.of("L-bad", new BigDecimal("90"),
                "L-limit", new BigDecimal("90")));
        when(poisonClient.batchQueryPrice(anyList())).thenReturn(List.of(
                poison("BAD", 500), poison("LIMIT", 500), poison("A", 500), poison("B", 500)));
        doAnswer(invocation -> {
            java.util.function.Consumer<EbayTradingApiClient.ActiveSkuPage> consumer = invocation.getArgument(1);
            consumer.accept(new EbayTradingApiClient.ActiveSkuPage(1, 2, List.of(
                    sku("BAD", "L-bad", "150", 1), sku("LIMIT", "L-limit", "999999.99", 0),
                    sku("A", "L-A", "150", 1))));
            consumer.accept(new EbayTradingApiClient.ActiveSkuPage(2, 2, List.of(sku("B", "L-B", "150", 1))));
            return null;
        }).when(tradingClient).forEachActiveSkuPage(any(), any());

        service.runSingleRound(7L, 1, new BigDecimal("100"), Map.of(), new AtomicBoolean());

        verify(sellClient, times(2)).bulkUpdatePriceQuantity(argThat(updates -> updates.size() == 1
                && List.of("A", "B").contains(updates.get(0).sku())));
        verify(listingMapper, never()).updatePriceAndQuantity(eq("BAD"), any(), any());
        verify(listingMapper, never()).updatePriceAndQuantity(eq("LIMIT"), any(), any());
        ArgumentCaptor<TaskItemDO> items = ArgumentCaptor.forClass(TaskItemDO.class);
        verify(taskItemMapper, times(4)).insert(items.capture());
        assertThat(items.getAllValues()).filteredOn(i -> List.of("BAD", "LIMIT").contains(i.getSku()))
                .hasSize(2).allSatisfy(i -> {
                    assertThat(i.getOperateResult()).contains("失败(计算盈利价").contains("价格和库存未改动");
                    assertThat(i.getTargetPrice()).isNull();
                    assertThat(i.getListingQuantity()).isEqualTo("BAD".equals(i.getSku()) ? 1 : 0);
                });
        verify(taskMapper).updateTaskFailReason(7L, "本轮有 2 个商品处理失败");
        verify(taskMapper, atLeastOnce()).updateTaskAttributes(eq(7L), argThat(json -> {
            var attrs = com.alibaba.fastjson.JSONObject.parseObject(json);
            return attrs.getIntValue("failed") == 2 && attrs.getIntValue("pages") == 2
                    && attrs.getIntValue("lowered") == 2;
        }));
    }

    @Test
    void skipsPageWhenPoisonReturnsNothingInsteadOfZeroingStock() {
        when(listingMapper.selectActive()).thenReturn(List.of(listing("SKU-A", "offer-A", "AAA-1", "HK")));
        when(marketingClient.getRunningAdRates()).thenReturn(Map.of());
        when(poisonClient.batchQueryPrice(anyList())).thenReturn(List.of());
        pages(List.of(sku("SKU-A", "L-A", "150", 1)));

        service.runSingleRound(7L, 1, new BigDecimal("100"), Map.of(), new AtomicBoolean());

        verify(sellClient, never()).bulkUpdatePriceQuantity(anyList());
        verify(taskMapper).updateTaskFailReason(eq(7L), contains("得物查价未返回结果"));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<TaskItemDO>> noops = ArgumentCaptor.forClass(List.class);
        verify(taskItemMapper).insertRepricingBatch(noops.capture());
        assertThat(noops.getValue()).singleElement().satisfies(item -> {
            assertThat(item.getSku()).isEqualTo("SKU-A");
            assertThat(item.getRound()).isEqualTo(1);
            assertThat(item.getOperateResult()).startsWith("跳过-得物查价无结果(");
        });
    }

    @Test
    void recordsUnchangedSizesSoEveryCoveredSkuHasADetailRow() {
        BigDecimal target = new BigDecimal("100");
        BigDecimal atTarget = EbayProfitPriceService.minimumProfitablePrice(new BigDecimal("500"), BigDecimal.ZERO,
                target, RATE, FREIGHT);
        EbayListingDO noStyle = listing("SKU-N", "offer-N", "AAA-1", "HK");
        noStyle.setStyleId(null);
        when(listingMapper.selectActive()).thenReturn(List.of(
                listing("SKU-K", "offer-K", "AAA-1", "HK"),
                listing("SKU-Z", "offer-Z", "ZZZ-9", "HK"),
                noStyle));
        when(marketingClient.getRunningAdRates()).thenReturn(Map.of());
        when(poisonClient.batchQueryPrice(anyList())).thenReturn(List.of(poison("AAA-1", 500)));
        pages(List.of(
                sku("SKU-K", "L-K", atTarget.toPlainString(), 1),
                sku("SKU-Z", "L-Z", "150", 0),
                sku("SKU-N", "L-N", "150", 1)));

        service.runSingleRound(7L, 1, target, Map.of(), new AtomicBoolean());

        verify(sellClient, never()).bulkUpdatePriceQuantity(anyList());
        verify(taskItemMapper, never()).insert(any(TaskItemDO.class));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<TaskItemDO>> noops = ArgumentCaptor.forClass(List.class);
        verify(taskItemMapper).insertRepricingBatch(noops.capture());
        Map<String, String> results = noops.getValue().stream()
                .collect(java.util.stream.Collectors.toMap(TaskItemDO::getSku, TaskItemDO::getOperateResult));
        assertThat(results.get("SKU-K")).startsWith("无须改价(已是目标价 $" + atTarget.toPlainString());
        assertThat(results.get("SKU-Z")).isEqualTo("无须改价(得物无价，库存已为0)");
        assertThat(results.get("SKU-N")).isEqualTo("跳过-映射信息不全(缺少货号，价格和库存未改动)");
    }

    @Test
    void promoDecisionFindsLowestPriceMeetingTargetAfterSellerSubsidy() {
        BigDecimal subsidy = new BigDecimal("0.105");
        BigDecimal poison = new BigDecimal("1000");
        BigDecimal target = new BigDecimal("-30");
        Decision d = EbayProfitPriceService.decide(new BigDecimal("300"), 1, poison, AD, subsidy, target, RATE,
                FREIGHT);
        BigDecimal p = d.newPrice();
        assertThat(EbayProfitCalculator.exactProfit(p, AD, subsidy, RATE, poison, FREIGHT)).isGreaterThan(target);
        assertThat(EbayProfitCalculator.exactProfit(p.subtract(new BigDecimal("0.01")), AD, subsidy, RATE, poison,
                FREIGHT)).isLessThanOrEqualTo(target);
        // 补贴要靠更高的标价覆盖
        assertThat(p).isGreaterThan(EbayProfitPriceService.minimumProfitablePrice(poison, AD, target, RATE, FREIGHT));
    }

    @Test
    void startsPromoTaskWithSubsidyParamsAndRunsRoundsWithSubsidy() {
        doAnswer(invocation -> {
            ((TaskDO) invocation.getArgument(0)).setId(66L);
            return 1;
        }).when(taskMapper).insert(any(TaskDO.class));

        assertThat(service.startPromo(1, new BigDecimal("-30"), FREIGHT, new BigDecimal("15"),
                new BigDecimal("70"), List.of())).isEqualTo(66L);
        ArgumentCaptor<TaskDO> created = ArgumentCaptor.forClass(TaskDO.class);
        verify(taskMapper).insert(created.capture());
        assertThat(created.getValue().getTaskType()).isEqualTo(EbayProfitPriceService.PROMO_TASK_TYPE);
        com.alibaba.fastjson.JSONObject params = com.alibaba.fastjson.JSONObject.parseObject(
                created.getValue().getParams());
        assertThat(params.getBigDecimal("discountPercent")).isEqualByComparingTo("15");
        assertThat(params.getBigDecimal("sellerSharePercent")).isEqualByComparingTo("70");
        assertThat(params.getBigDecimal("sellerSubsidyRate")).isEqualByComparingTo("0.105");
        assertThat(started).hasSize(1);
    }

    @Test
    void promoRoundWritesSubsidyAdjustedPrice() {
        BigDecimal subsidy = new BigDecimal("0.105");
        when(listingMapper.selectActive()).thenReturn(List.of(listing("SKU-A", "offer-A", "AAA-1", "HK")));
        when(marketingClient.getRunningAdRates()).thenReturn(Map.of());
        when(poisonClient.batchQueryPrice(anyList())).thenReturn(List.of(poison("AAA-1", 1000)));
        pages(List.of(sku("SKU-A", "L-A", "300", 1)));

        service.runSingleRound(7L, 1, new BigDecimal("-30"), FREIGHT, subsidy, Map.of(), new AtomicBoolean());

        BigDecimal expected = EbayProfitPriceService.minimumProfitablePrice(new BigDecimal("1000"), BigDecimal.ZERO,
                subsidy, new BigDecimal("-30"), RATE, FREIGHT);
        verify(sellClient).bulkUpdatePriceQuantity(argThat(updates -> updates.size() == 1
                && updates.get(0).price().compareTo(expected) == 0));
        ArgumentCaptor<TaskItemDO> items = ArgumentCaptor.forClass(TaskItemDO.class);
        verify(taskItemMapper).insert(items.capture());
        assertThat(items.getValue().getOperateResult()).contains("活动补贴10.5%");
    }

    @Test
    void rejectsInvalidPromoParamsAndRefusesWhileAnyRepricingRuns() {
        assertThatThrownBy(() -> service.startPromo(1, BigDecimal.ZERO, FREIGHT, BigDecimal.ZERO,
                new BigDecimal("70"), List.of())).hasMessageContaining("活动折扣");
        assertThatThrownBy(() -> service.startPromo(1, BigDecimal.ZERO, FREIGHT, new BigDecimal("15"),
                new BigDecimal("101"), List.of())).hasMessageContaining("卖家承担");
        when(taskMapper.selectRunningTask("ebay", EbayProfitPriceService.PROMO_TASK_TYPE, "running"))
                .thenReturn(new TaskDO());
        assertThat(service.start(1, new BigDecimal("50"), FREIGHT, List.of())).isNull();
        assertThat(service.startPromo(1, new BigDecimal("50"), FREIGHT, new BigDecimal("15"),
                new BigDecimal("70"), List.of())).isNull();
        verify(taskMapper, never()).insert(any(TaskDO.class));
    }

    @Test
    void profitRulesWithPromoSwitchDeductSubsidyAndPersistParams() {
        List<BigDecimal> freights = java.util.Collections.nCopies(5, new BigDecimal("25"));
        EbayProfitPriceService.Rules promo = EbayProfitPriceService.Rules.of(freights, freights,
                new BigDecimal("450"), new BigDecimal("-30"), new BigDecimal("-30"), null, null, null,
                new BigDecimal("15"), new BigDecimal("70"), List.of());
        assertThat(promo.subsidyRate()).isEqualByComparingTo("0.105");
        assertThat(rules(null, null, null, List.of()).subsidyRate()).isEqualByComparingTo("0");

        doAnswer(invocation -> {
            ((TaskDO) invocation.getArgument(0)).setId(67L);
            return 1;
        }).when(taskMapper).insert(any(TaskDO.class));
        assertThat(service.start(1, promo)).isEqualTo(67L);
        ArgumentCaptor<TaskDO> created = ArgumentCaptor.forClass(TaskDO.class);
        verify(taskMapper).insert(created.capture());
        assertThat(created.getValue().getTaskType()).isEqualTo(EbayProfitPriceService.TASK_TYPE);
        com.alibaba.fastjson.JSONObject params = com.alibaba.fastjson.JSONObject.parseObject(
                created.getValue().getParams());
        assertThat(params.getBigDecimal("discountPercent")).isEqualByComparingTo("15");
        assertThat(params.getBigDecimal("sellerSharePercent")).isEqualByComparingTo("70");
        assertThat(params.getBigDecimal("sellerSubsidyRate")).isEqualByComparingTo("0.105");
        // 服务重启后按参数恢复，活动折扣不能丢。
        assertThat(EbayProfitPriceService.Rules.fromParams(params, List.of()).subsidyRate())
                .isEqualByComparingTo("0.105");

        when(listingMapper.selectActive()).thenReturn(List.of(listing("SKU-A", "offer-A", "AAA-1", "HK")));
        when(marketingClient.getRunningAdRates()).thenReturn(Map.of());
        when(poisonClient.batchQueryPrice(anyList())).thenReturn(List.of(poison("AAA-1", 1000)));
        pages(List.of(sku("SKU-A", "L-A", "300", 1)));
        service.runSingleRound(7L, 1, promo, promo.subsidyRate(), new AtomicBoolean());
        BigDecimal expected = EbayProfitPriceService.minimumProfitablePrice(new BigDecimal("1000"), BigDecimal.ZERO,
                new BigDecimal("0.105"), new BigDecimal("-30"), RATE, FREIGHT);
        verify(sellClient).bulkUpdatePriceQuantity(argThat(updates -> updates.size() == 1
                && updates.get(0).price().compareTo(expected) == 0));
        assertThat(results().get("SKU-A")).contains("活动补贴10.5%");
    }

    @Test
    void profitRulesRejectIncompleteOrInvalidPromo() {
        List<BigDecimal> freights = java.util.Collections.nCopies(5, new BigDecimal("25"));
        assertThatThrownBy(() -> EbayProfitPriceService.Rules.of(freights, freights, new BigDecimal("450"),
                BigDecimal.ONE, BigDecimal.ONE, null, null, null, new BigDecimal("15"), null, List.of()))
                .hasMessageContaining("同时填写");
        assertThatThrownBy(() -> EbayProfitPriceService.Rules.of(freights, freights, new BigDecimal("450"),
                BigDecimal.ONE, BigDecimal.ONE, null, null, null, new BigDecimal("100"), new BigDecimal("70"),
                List.of())).hasMessageContaining("活动折扣");
        assertThatThrownBy(() -> EbayProfitPriceService.Rules.of(freights, freights, new BigDecimal("450"),
                BigDecimal.ONE, BigDecimal.ONE, null, null, null, new BigDecimal("15"), new BigDecimal("101"),
                List.of())).hasMessageContaining("卖家承担");
    }

    @Test
    void refusesToStartWhileLegacyPriceSyncRunning() {
        when(taskMapper.selectRunningTask("ebay", EbayPriceSyncService.TASK_TYPE, "running"))
                .thenReturn(new TaskDO());
        assertThat(service.start(1, new BigDecimal("50"), FREIGHT, List.of())).isNull();
        verify(taskMapper, never()).insert(any(TaskDO.class));
    }

    @Test
    void startsAndSavesOverrideSnapshot() {
        EbayProfitTargetExcel row = new EbayProfitTargetExcel();
        row.setStyleId(" dd1391-100 ");
        row.setTargetProfit(new BigDecimal("80"));
        doAnswer(invocation -> {
            ((TaskDO) invocation.getArgument(0)).setId(55L);
            return 1;
        }).when(taskMapper).insert(any(TaskDO.class));

        assertThat(service.start(2, new BigDecimal("50"), new BigDecimal("30"), List.of(row))).isEqualTo(55L);
        ArgumentCaptor<TaskDO> created = ArgumentCaptor.forClass(TaskDO.class);
        verify(taskMapper).insert(created.capture());
        com.alibaba.fastjson.JSONObject params = com.alibaba.fastjson.JSONObject.parseObject(
                created.getValue().getParams());
        assertThat(params.getJSONArray("agFreights").toJavaList(BigDecimal.class))
                .hasSize(EbayProfitPriceService.SIZE_BUCKETS).allMatch(f -> f.compareTo(new BigDecimal("30")) == 0);
        assertThat(params.getIntValue("ruleCount")).isEqualTo(1);
        assertThat(started).hasSize(1);
        verify(snapshotStore).saveEbayProfitRules(eq(55L), argThat(list -> list.size() == 1
                && "DD1391-100".equals(list.get(0).getTarget()) && "".equals(list.get(0).getSize())
                && "80.00".equals(list.get(0).getTargetProfit())));
        assertThat(service.canRun()).isFalse();
    }

    @Test
    void revisesRelistedCopyByListingIdAndKeepsManagedListingOnOfferPath() {
        EbayListingDO mapping = listing("SKU-A", "offer-A", "AAA-1", "HK");
        mapping.setListingId("L-MAIN");
        when(listingMapper.selectActive()).thenReturn(List.of(mapping));
        when(marketingClient.getRunningAdRates()).thenReturn(Map.of());
        when(poisonClient.batchQueryPrice(anyList())).thenReturn(List.of(poison("AAA-1", 500)));
        when(sellClient.bulkUpdatePriceQuantity(anyList())).thenAnswer(invocation -> {
            List<EbaySellApiClient.OfferPriceQuantity> updates = invocation.getArgument(0);
            return updates.stream().map(u -> new EbaySellApiClient.OfferUpdateResult(u.sku(), u.offerId(), 200, null))
                    .toList();
        });
        pages(List.of(sku("SKU-A", "L-MAIN", "150", 1), sku("SKU-A", "L-COPY", "150", 1)));

        service.runSingleRound(7L, 1, new BigDecimal("100"), Map.of(), new AtomicBoolean());

        ArgumentCaptor<List<EbaySellApiClient.OfferPriceQuantity>> offers = ArgumentCaptor.forClass(List.class);
        verify(sellClient).bulkUpdatePriceQuantity(offers.capture());
        assertThat(offers.getValue()).extracting(EbaySellApiClient.OfferPriceQuantity::offerId)
                .containsExactly("offer-A");
        ArgumentCaptor<List<EbayTradingApiClient.InventoryRevision>> revisions = ArgumentCaptor.forClass(List.class);
        verify(tradingClient).reviseInventoryStatus(revisions.capture());
        EbayTradingApiClient.InventoryRevision revision = revisions.getValue().getFirst();
        assertThat(revision.itemId()).isEqualTo("L-COPY");
        assertThat(revision.sku()).isEqualTo("SKU-A");
        assertThat(revision.price()).isEqualByComparingTo(offers.getValue().getFirst().price());
        // 映射快照只按系统 listing 回写一次
        verify(listingMapper, times(1)).updatePriceAndQuantity(eq("SKU-A"), any(), any());
        ArgumentCaptor<TaskItemDO> items = ArgumentCaptor.forClass(TaskItemDO.class);
        verify(taskItemMapper, times(2)).insert(items.capture());
        assertThat(items.getAllValues()).extracting(TaskItemDO::getOperateResult)
                .anySatisfy(r -> assertThat(r).startsWith(EbayProfitPriceService.RELISTED_PREFIX + "降价"))
                .anySatisfy(r -> assertThat(r).startsWith("降价"));
    }

    @Test
    void repricesRelistedSizeMissingFromMappingByDerivingStyleAndSizeFromSku() {
        EbayListingDO mapping = listing("SKU-A", "offer-A", "CZ1055-100", "HK");
        mapping.setListingId("L-MAIN");
        when(listingMapper.selectActive()).thenReturn(List.of(mapping));
        when(marketingClient.getRunningAdRates()).thenReturn(Map.of());
        PoisonPriceDO eu38 = poison("CZ1055-100", 300);
        eu38.setEuSize("38");
        when(poisonClient.batchQueryPrice(anyList())).thenReturn(List.of(eu38));
        String groupKey = EbayListingFactory.inventoryGroupKey("CZ1055-100", cn.ken.shoes.model.ebay.EbayListingRegion.HK);
        // 映射里没有 EU38，但它挂在本系统商品组的重新上架 listing 上
        pages(List.of(new EbayTradingApiClient.ActiveSku("EBAYCZ1055100EU38NEW31790D34", "L-COPY",
                new BigDecimal("76"), 1, groupKey),
                new EbayTradingApiClient.ActiveSku("FOREIGN-SKU", "L-OTHER", new BigDecimal("76"), 1, "OTHER-GROUP")));

        service.runSingleRound(7L, 1, new BigDecimal("100"), Map.of(), new AtomicBoolean());

        ArgumentCaptor<List<EbayTradingApiClient.InventoryRevision>> revisions = ArgumentCaptor.forClass(List.class);
        verify(tradingClient).reviseInventoryStatus(revisions.capture());
        EbayTradingApiClient.InventoryRevision revision = revisions.getValue().getFirst();
        assertThat(revision.itemId()).isEqualTo("L-COPY");
        assertThat(revision.sku()).isEqualTo("EBAYCZ1055100EU38NEW31790D34");
        assertThat(revision.price()).isGreaterThan(new BigDecimal("76"));
        verify(sellClient, never()).bulkUpdatePriceQuantity(anyList());
        verify(listingMapper, never()).updatePriceAndQuantity(any(), any(), any());
        ArgumentCaptor<TaskItemDO> items = ArgumentCaptor.forClass(TaskItemDO.class);
        verify(taskItemMapper).insert(items.capture());
        assertThat(items.getValue().getStyleId()).isEqualTo("CZ1055-100");
        assertThat(items.getValue().getEuSize()).isEqualTo("38");
        assertThat(items.getValue().getOperateResult()).startsWith(EbayProfitPriceService.RELISTED_PREFIX);
    }

    @Test
    void repricesRelistedCopyWhoseStyleOnlyHasEndedMappings() {
        when(listingMapper.selectActive()).thenReturn(List.of(listing("SKU-A", "offer-A", "AAA-1", "HK")));
        EbayListingDO ended = listing("EBAY-DH-EU42", "offer-old", "DH9761-301", "hk");
        ended.setListingId("L-OLD");
        ended.setStatus("ended");
        when(listingMapper.selectEnded()).thenReturn(List.of(ended));
        when(marketingClient.getRunningAdRates()).thenReturn(Map.of());
        when(poisonClient.batchQueryPrice(anyList())).thenReturn(List.of(poison("DH9761-301", 500)));
        String group = EbayListingFactory.inventoryGroupKey("DH9761-301", cn.ken.shoes.model.ebay.EbayListingRegion.HK);
        pages(List.of(new EbayTradingApiClient.ActiveSku("EBAY-DH-EU42", "L-COPY", new BigDecimal("150"), 1,
                group, "Nike Dunk Low DH9761-301", "HK")));

        service.runSingleRound(7L, 1, new BigDecimal("100"), Map.of(), new AtomicBoolean());

        ArgumentCaptor<List<EbayTradingApiClient.InventoryRevision>> revisions = ArgumentCaptor.forClass(List.class);
        verify(tradingClient).reviseInventoryStatus(revisions.capture());
        assertThat(revisions.getValue().getFirst().itemId()).isEqualTo("L-COPY");
        assertThat(revisions.getValue().getFirst().sku()).isEqualTo("EBAY-DH-EU42");
        verify(sellClient, never()).bulkUpdatePriceQuantity(anyList());
        assertThat(results().get("EBAY-DH-EU42")).startsWith(EbayProfitPriceService.RELISTED_PREFIX);
    }

    @Test
    void endedSystemListingStillLiveIsNotRevisedByListingId() {
        when(listingMapper.selectActive()).thenReturn(List.of(listing("SKU-A", "offer-A", "AAA-1", "HK")));
        EbayListingDO ended = listing("EBAY-OLD-EU42", "offer-old", "DH9761-301", "hk");
        ended.setListingId("L-OLD");
        when(listingMapper.selectEnded()).thenReturn(List.of(ended));
        when(marketingClient.getRunningAdRates()).thenReturn(Map.of());
        pages(List.of(new EbayTradingApiClient.ActiveSku("EBAY-OLD-EU42", "L-OLD", new BigDecimal("150"), 1,
                null, "Nike Dunk Low DH9761-301", "HK")));

        service.runSingleRound(7L, 1, new BigDecimal("100"), Map.of(), new AtomicBoolean());

        verify(tradingClient, never()).reviseInventoryStatus(anyList());
        assertThat(noopResults()).containsEntry("EBAY-OLD-EU42",
                "跳过-无法识别货号尺码(单品刊登，SKU看不出尺码，价格和库存未改动)");
    }

    @Test
    void derivesSizeFromTitleStyleCodeWhenNoMappingKnowsTheStyle() {
        when(listingMapper.selectActive()).thenReturn(List.of(listing("SKU-A", "offer-A", "AAA-1", "HK")));
        when(marketingClient.getRunningAdRates()).thenReturn(Map.of());
        PoisonPriceDO eu44 = poison("1183C102-002", 400);
        eu44.setEuSize("44");
        when(poisonClient.batchQueryPrice(anyList())).thenReturn(List.of(eu44));
        String sku = EbayListingFactory.variantSku("1183C102-002", "EU44", cn.ken.shoes.model.ebay.EbayListingRegion.HK);
        pages(List.of(new EbayTradingApiClient.ActiveSku(sku, "L-SINGLE", new BigDecimal("202.94"), 1, null,
                "ASICS Onitsuka Tiger Mexico 66 1183C102-002", "HK")));

        service.runSingleRound(7L, 1, new BigDecimal("100"), Map.of(), new AtomicBoolean());

        verify(tradingClient).reviseInventoryStatus(argThat(list -> list.size() == 1
                && "L-SINGLE".equals(list.get(0).itemId())));
        ArgumentCaptor<TaskItemDO> items = ArgumentCaptor.forClass(TaskItemDO.class);
        verify(taskItemMapper).insert(items.capture());
        assertThat(items.getValue().getStyleId()).isEqualTo("1183C102-002");
        assertThat(items.getValue().getEuSize()).isEqualTo("44");
    }

    @Test
    void recordsUnrecognizedHkListingsButIgnoresUsListings() {
        when(listingMapper.selectActive()).thenReturn(List.of(listing("SKU-A", "offer-A", "AAA-1", "HK")));
        when(marketingClient.getRunningAdRates()).thenReturn(Map.of());
        String group = EbayListingFactory.inventoryGroupKey("CW2190-002", cn.ken.shoes.model.ebay.EbayListingRegion.HK);
        pages(List.of(
                // 系统上架后变成单品的刊登：SKU 是商品组 key，看不出尺码
                new EbayTradingApiClient.ActiveSku(group, "L-SINGLE", new BigDecimal("833.38"), 2, null,
                        "Nike Zoom Kobe 6 Protro CW2190-002", "HK"),
                new EbayTradingApiClient.ActiveSku("ZZPROBE01S9", "L-PROBE", new BigDecimal("10"), 1,
                        "ZZPROBE01GROUP", "Probe listing", "HK"),
                new EbayTradingApiClient.ActiveSku("US-SKU", "L-US", new BigDecimal("10"), 1, null,
                        "Nike Air Max US-1", "US")));

        service.runSingleRound(7L, 1, new BigDecimal("100"), Map.of(), new AtomicBoolean());

        Map<String, String> noops = noopResults();
        assertThat(noops).containsEntry(group, "跳过-无法识别货号尺码(单品刊登，SKU看不出尺码，价格和库存未改动)");
        assertThat(noops.get("ZZPROBE01S9")).startsWith("跳过-无法识别货号尺码(系统里没有这个尺码的上架记录");
        assertThat(noops).doesNotContainKey("US-SKU");
        verify(tradingClient, never()).reviseInventoryStatus(anyList());
        verify(taskMapper, atLeastOnce()).updateTaskAttributes(eq(7L), contains("\"unrecognized\":2"));
    }

    private Map<String, String> noopResults() {
        ArgumentCaptor<List<TaskItemDO>> batches = ArgumentCaptor.forClass(List.class);
        verify(taskItemMapper, atLeastOnce()).insertRepricingBatch(batches.capture());
        Map<String, String> results = new java.util.HashMap<>();
        batches.getAllValues().forEach(batch -> batch.forEach(i -> results.put(i.getSku(), i.getOperateResult())));
        return results;
    }

    @Test
    void endsRelistedCopyWhenItsOnlySizeHasNoPriceAndCannotBeZeroed() {
        EbayListingDO mapping = listing("SKU-A", "offer-A", "AAA-1", "HK");
        mapping.setListingId("L-MAIN");
        when(listingMapper.selectActive()).thenReturn(List.of(mapping));
        when(marketingClient.getRunningAdRates()).thenReturn(Map.of());
        when(poisonClient.batchQueryPrice(anyList())).thenReturn(List.of(poison("OTHER-1", 500)));
        doThrow(new cn.ken.shoes.client.EbayApiException(
                "eBay ReviseInventoryStatus失败：942 Quantity is not valid for an item with variations"))
                .when(tradingClient).reviseInventoryStatus(anyList());
        when(tradingClient.endItem("L-COPY")).thenReturn(true);
        pages(List.of(sku("SKU-A", "L-COPY", "150", 1)));

        service.runSingleRound(7L, 1, new BigDecimal("100"), Map.of(), new AtomicBoolean());

        verify(tradingClient).endItem("L-COPY");
        assertThat(results().get("SKU-A")).startsWith(EbayProfitPriceService.RELISTED_PREFIX)
                .contains("已结束该链接");
    }

    @Test
    void keepsRelistedCopyWhenAnotherSizeStillHasAPrice() {
        EbayListingDO a = listing("SKU-A", "offer-A", "AAA-1", "HK");
        a.setListingId("L-MAIN");
        EbayListingDO b = listing("SKU-B", "offer-B", "AAA-1", "HK");
        b.setListingId("L-MAIN");
        b.setEuSize("43");
        when(listingMapper.selectActive()).thenReturn(List.of(a, b));
        when(marketingClient.getRunningAdRates()).thenReturn(Map.of());
        when(poisonClient.batchQueryPrice(anyList())).thenReturn(List.of(poison("AAA-1", "43", 500)));
        doAnswer(invocation -> {
            List<EbayTradingApiClient.InventoryRevision> list = invocation.getArgument(0);
            if (list.stream().anyMatch(r -> r.quantity() != null && r.quantity() == 0)) {
                throw new cn.ken.shoes.client.EbayApiException(
                        "eBay ReviseInventoryStatus失败：942 Quantity is not valid for an item with variations");
            }
            return null;
        }).when(tradingClient).reviseInventoryStatus(anyList());
        pages(List.of(sku("SKU-A", "L-COPY", "150", 1), sku("SKU-B", "L-COPY", "150", 1)));

        service.runSingleRound(7L, 1, new BigDecimal("100"), Map.of(), new AtomicBoolean());

        verify(tradingClient, never()).endItem(anyString());
        assertThat(results().get("SKU-A")).contains("942").contains("未结束链接");
    }

    @Test
    void revisesBatchesOfTheSameRelistedListingSequentially() {
        List<EbayListingDO> mappings = new ArrayList<>();
        List<EbayTradingApiClient.ActiveSku> live = new ArrayList<>();
        for (int i = 0; i < 9; i++) {
            EbayListingDO m = listing("SKU-" + i, "offer-" + i, "AAA-1", "HK");
            m.setListingId("L-MAIN");
            mappings.add(m);
            live.add(sku("SKU-" + i, "L-COPY", "150", 1));
        }
        when(listingMapper.selectActive()).thenReturn(mappings);
        when(marketingClient.getRunningAdRates()).thenReturn(Map.of());
        when(poisonClient.batchQueryPrice(anyList())).thenReturn(List.of(poison("AAA-1", 500)));
        java.util.concurrent.atomic.AtomicInteger inFlight = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger maxInFlight = new java.util.concurrent.atomic.AtomicInteger();
        doAnswer(invocation -> {
            maxInFlight.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
            Thread.sleep(30);
            inFlight.decrementAndGet();
            return null;
        }).when(tradingClient).reviseInventoryStatus(anyList());
        pages(live);

        service.runSingleRound(7L, 1, new BigDecimal("100"), Map.of(), new AtomicBoolean());

        verify(tradingClient, times(3)).reviseInventoryStatus(anyList());
        assertThat(maxInFlight.get()).isEqualTo(1);
    }

    @Test
    void relistedCopyBatchQuotaErrorDoesNotRetryEachSku() {
        EbayListingDO a = listing("SKU-A", "offer-A", "AAA-1", "HK");
        a.setListingId("L-MAIN");
        EbayListingDO b = listing("SKU-B", "offer-B", "AAA-1", "HK");
        b.setListingId("L-MAIN");
        when(listingMapper.selectActive()).thenReturn(List.of(a, b));
        when(marketingClient.getRunningAdRates()).thenReturn(Map.of());
        when(poisonClient.batchQueryPrice(anyList())).thenReturn(List.of(poison("AAA-1", 500)));
        doThrow(new cn.ken.shoes.client.EbayQuotaExceededException(
                "eBay ReviseInventoryStatus失败：518 Trading API今日调用额度已用完"))
                .when(tradingClient).reviseInventoryStatus(anyList());
        pages(List.of(sku("SKU-A", "L-COPY", "150", 1), sku("SKU-B", "L-COPY", "150", 1)));

        service.runSingleRound(7L, 1, new BigDecimal("100"), Map.of(), new AtomicBoolean());

        verify(tradingClient, times(1)).reviseInventoryStatus(anyList());
        ArgumentCaptor<TaskItemDO> items = ArgumentCaptor.forClass(TaskItemDO.class);
        verify(taskItemMapper, times(2)).insert(items.capture());
        assertThat(items.getAllValues()).allSatisfy(i -> assertThat(i.getOperateResult()).contains("518"));
    }

    @Test
    void relistedCopyBatchFailureRetriesEachSkuAndOnlyFailsTheBadOne() {
        EbayListingDO a = listing("SKU-A", "offer-A", "AAA-1", "HK");
        a.setListingId("L-MAIN");
        EbayListingDO b = listing("SKU-B", "offer-B", "AAA-1", "HK");
        b.setListingId("L-MAIN");
        when(listingMapper.selectActive()).thenReturn(List.of(a, b));
        when(marketingClient.getRunningAdRates()).thenReturn(Map.of());
        when(poisonClient.batchQueryPrice(anyList())).thenReturn(List.of(poison("AAA-1", 500)));
        doAnswer(invocation -> {
            List<EbayTradingApiClient.InventoryRevision> list = invocation.getArgument(0);
            if (list.stream().anyMatch(r -> r.sku().equals("SKU-B"))) {
                throw new cn.ken.shoes.client.EbayApiException("eBay ReviseInventoryStatus失败：bad");
            }
            return null;
        }).when(tradingClient).reviseInventoryStatus(anyList());
        pages(List.of(sku("SKU-A", "L-COPY", "150", 1), sku("SKU-B", "L-COPY", "150", 1)));

        service.runSingleRound(7L, 1, new BigDecimal("100"), Map.of(), new AtomicBoolean());

        verify(tradingClient, times(3)).reviseInventoryStatus(anyList());
        verify(sellClient, never()).bulkUpdatePriceQuantity(anyList());
        ArgumentCaptor<TaskItemDO> items = ArgumentCaptor.forClass(TaskItemDO.class);
        verify(taskItemMapper, times(2)).insert(items.capture());
        assertThat(items.getAllValues())
                .anySatisfy(i -> assertThat(i.getOperateResult()).contains("降价").doesNotContain("失败"))
                .anySatisfy(i -> assertThat(i.getOperateResult()).contains("失败(").contains("bad"));
    }

    @Test
    void rejectsInvalidExcelRows() {
        EbayProfitTargetExcel row = new EbayProfitTargetExcel();
        row.setStyleId("AAA");
        assertThatThrownBy(() -> EbayProfitPriceService.normalizeOverrides(List.of(row)))
                .hasMessageContaining("第2行目标盈利无效");
    }

    private void pages(List<EbayTradingApiClient.ActiveSku> skus) {
        doAnswer(invocation -> {
            java.util.function.Consumer<EbayTradingApiClient.ActiveSkuPage> consumer = invocation.getArgument(1);
            consumer.accept(new EbayTradingApiClient.ActiveSkuPage(1, 1, skus));
            return null;
        }).when(tradingClient).forEachActiveSkuPage(any(), any());
    }

    @Test
    void confirmedDecoupledOfferRevisesListingDirectlyAndRecoversOnNewListingId() {
        EbayListingDO mapping = listing("SKU-A", "offer-A", "AAA-1", "HK");
        mapping.setListingId("L-MAIN");
        mapping.setPrice(new BigDecimal("130.85"));
        when(listingMapper.selectActive()).thenReturn(List.of(mapping));
        when(marketingClient.getRunningAdRates()).thenReturn(Map.of());
        when(poisonClient.batchQueryPrice(anyList())).thenReturn(List.of(poison("AAA-1", 500)));
        when(sellClient.bulkUpdatePriceQuantity(anyList())).thenAnswer(invocation -> {
            List<EbaySellApiClient.OfferPriceQuantity> updates = invocation.getArgument(0);
            return updates.stream().map(u -> new EbaySellApiClient.OfferUpdateResult(u.sku(), u.offerId(), 200, null))
                    .toList();
        });
        pages(List.of(sku("SKU-A", "L-MAIN", "140.18", 1)));

        // 第 1 轮：即使历史快照与线上价不一致，也不盲目调 Trading API，先用 Inventory API 验证
        service.runSingleRound(7L, 1, new BigDecimal("100"), Map.of(), new AtomicBoolean());
        verify(tradingClient, never()).reviseInventoryStatus(anyList());

        // 第 2 轮：eBay 线上价仍停在 140.18（纹丝未动），实锤脱钩，改走 ReviseInventoryStatus 同步
        service.runSingleRound(7L, 2, new BigDecimal("100"), Map.of(), new AtomicBoolean());
        ArgumentCaptor<List<EbaySellApiClient.OfferPriceQuantity>> offers = ArgumentCaptor.forClass(List.class);
        verify(sellClient, times(2)).bulkUpdatePriceQuantity(offers.capture());
        ArgumentCaptor<List<EbayTradingApiClient.InventoryRevision>> revisions = ArgumentCaptor.forClass(List.class);
        verify(tradingClient, times(1)).reviseInventoryStatus(revisions.capture());
        assertThat(revisions.getValue().getFirst().itemId()).isEqualTo("L-MAIN");
        assertThat(revisions.getValue().getFirst().sku()).isEqualTo("SKU-A");
        assertThat(revisions.getValue().getFirst().price())
                .isEqualByComparingTo(offers.getAllValues().get(1).getFirst().price());
        ArgumentCaptor<TaskItemDO> items = ArgumentCaptor.forClass(TaskItemDO.class);
        verify(taskItemMapper, times(2)).insert(items.capture());
        assertThat(items.getAllValues().get(1).getOperateResult()).contains("已同步刊登价");

        // 第 3 轮：同一 listingId 已知脱钩，哪怕快照与线上一致也继续同步
        mapping.setPrice(new BigDecimal("140.18"));
        service.runSingleRound(7L, 3, new BigDecimal("100"), Map.of(), new AtomicBoolean());
        verify(tradingClient, times(2)).reviseInventoryStatus(anyList());

        // 第 4 轮：换成新 listingId（重新上架）后自动脱离脱钩集合，恢复只走 Inventory API
        mapping.setListingId("L-NEW");
        pages(List.of(sku("SKU-A", "L-NEW", "140.18", 1)));
        service.runSingleRound(7L, 4, new BigDecimal("100"), Map.of(), new AtomicBoolean());
        verify(tradingClient, times(2)).reviseInventoryStatus(anyList());
    }

    @Test
    void staleSnapshotThatUpdatesSuccessfullyNeverCallsTradingApi() {
        EbayListingDO mapping = listing("SKU-A", "offer-A", "AAA-1", "HK");
        mapping.setListingId("L-MAIN");
        // 模拟历史脏快照：快照是 130.85，线上是 140.18
        mapping.setPrice(new BigDecimal("130.85"));
        when(listingMapper.selectActive()).thenReturn(List.of(mapping));
        when(marketingClient.getRunningAdRates()).thenReturn(Map.of());
        when(poisonClient.batchQueryPrice(anyList())).thenReturn(List.of(poison("AAA-1", 500)));
        java.util.concurrent.atomic.AtomicReference<BigDecimal> written = new java.util.concurrent.atomic.AtomicReference<>();
        when(sellClient.bulkUpdatePriceQuantity(anyList())).thenAnswer(invocation -> {
            List<EbaySellApiClient.OfferPriceQuantity> updates = invocation.getArgument(0);
            written.set(updates.getFirst().price());
            return updates.stream().map(u -> new EbaySellApiClient.OfferUpdateResult(u.sku(), u.offerId(), 200, null))
                    .toList();
        });
        pages(List.of(sku("SKU-A", "L-MAIN", "140.18", 1)));

        service.runSingleRound(7L, 1, new BigDecimal("100"), Map.of(), new AtomicBoolean());

        // 第 2 轮：线上已变成第 1 轮写入的价格，说明并未脱钩，换成本再改价也不应触发 Trading API
        when(poisonClient.batchQueryPrice(anyList())).thenReturn(List.of(poison("AAA-1", 480)));
        pages(List.of(sku("SKU-A", "L-MAIN", written.get().toPlainString(), 1)));
        service.runSingleRound(7L, 2, new BigDecimal("100"), Map.of(), new AtomicBoolean());

        verify(tradingClient, never()).reviseInventoryStatus(anyList());
    }

    @Test
    void driftSyncFailureIsReportedAndSnapshotNotUpdated() {
        EbayListingDO mapping = listing("SKU-A", "offer-A", "AAA-1", "HK");
        mapping.setListingId("L-MAIN");
        mapping.setPrice(new BigDecimal("130.85"));
        when(listingMapper.selectActive()).thenReturn(List.of(mapping));
        when(marketingClient.getRunningAdRates()).thenReturn(Map.of());
        when(poisonClient.batchQueryPrice(anyList())).thenReturn(List.of(poison("AAA-1", 500)));
        when(sellClient.bulkUpdatePriceQuantity(anyList())).thenAnswer(invocation -> {
            List<EbaySellApiClient.OfferPriceQuantity> updates = invocation.getArgument(0);
            return updates.stream().map(u -> new EbaySellApiClient.OfferUpdateResult(u.sku(), u.offerId(), 200, null))
                    .toList();
        });
        org.mockito.Mockito.doThrow(new cn.ken.shoes.client.EbayApiException("eBay ReviseInventoryStatus失败：boom"))
                .when(tradingClient).reviseInventoryStatus(anyList());
        pages(List.of(sku("SKU-A", "L-MAIN", "140.18", 1)));

        // 第 1 轮写入后未生效 -> 第 2 轮确认脱钩并尝试同步刊登价，同步失败时不更新快照
        service.runSingleRound(7L, 1, new BigDecimal("100"), Map.of(), new AtomicBoolean());
        org.mockito.Mockito.clearInvocations(listingMapper, taskItemMapper);

        service.runSingleRound(7L, 2, new BigDecimal("100"), Map.of(), new AtomicBoolean());

        verify(listingMapper, never()).updatePriceAndQuantity(eq("SKU-A"), any(), any());
        ArgumentCaptor<TaskItemDO> items = ArgumentCaptor.forClass(TaskItemDO.class);
        verify(taskItemMapper).insert(items.capture());
        assertThat(items.getValue().getOperateResult()).startsWith("失败(刊登价同步");
    }

    @Test
    void multiSizeListingIsNeverSplitAcrossConcurrentBulkBatches() {
        List<EbayListingDO> mappings = new ArrayList<>();
        List<EbayTradingApiClient.ActiveSku> liveSkus = new ArrayList<>();
        // L1 有 20 个尺码，L2 有 6 个尺码：旧按 25 切会把 L2 拆成 5+1 并发覆盖，现在必须完整落在同一批
        for (int i = 0; i < 20; i++) {
            String sku = "L1-SKU-" + i;
            EbayListingDO m = listing(sku, "offer-L1-" + i, "AAA-1", "HK");
            m.setListingId("L1");
            mappings.add(m);
            liveSkus.add(sku(sku, "L1", "200.00", 1));
        }
        for (int i = 0; i < 6; i++) {
            String sku = "L2-SKU-" + i;
            EbayListingDO m = listing(sku, "offer-L2-" + i, "BBB-2", "HK");
            m.setListingId("L2");
            mappings.add(m);
            liveSkus.add(sku(sku, "L2", "200.00", 1));
        }
        when(listingMapper.selectActive()).thenReturn(mappings);
        when(marketingClient.getRunningAdRates()).thenReturn(Map.of());
        when(poisonClient.batchQueryPrice(anyList())).thenReturn(List.of(poison("AAA-1", 500), poison("BBB-2", 500)));
        List<List<EbaySellApiClient.OfferPriceQuantity>> captured = java.util.Collections.synchronizedList(new ArrayList<>());
        when(sellClient.bulkUpdatePriceQuantity(anyList())).thenAnswer(invocation -> {
            List<EbaySellApiClient.OfferPriceQuantity> updates = invocation.getArgument(0);
            captured.add(List.copyOf(updates));
            return updates.stream().map(u -> new EbaySellApiClient.OfferUpdateResult(u.sku(), u.offerId(), 200, null))
                    .toList();
        });
        pages(liveSkus);

        service.runSingleRound(7L, 1, new BigDecimal("100"), Map.of(), new AtomicBoolean());

        assertThat(captured).hasSize(2);
        long l2Batches = captured.stream()
                .filter(batch -> batch.stream().anyMatch(u -> u.sku().startsWith("L2-SKU-")))
                .count();
        assertThat(l2Batches).isEqualTo(1);
    }

    @Test
    void consistentOfferAndListingDoesNotCallTradingApi() {
        EbayListingDO mapping = listing("SKU-A", "offer-A", "AAA-1", "HK");
        mapping.setListingId("L-MAIN");
        mapping.setPrice(new BigDecimal("150"));
        when(listingMapper.selectActive()).thenReturn(List.of(mapping));
        when(marketingClient.getRunningAdRates()).thenReturn(Map.of());
        when(poisonClient.batchQueryPrice(anyList())).thenReturn(List.of(poison("AAA-1", 500)));
        when(sellClient.bulkUpdatePriceQuantity(anyList())).thenAnswer(invocation -> {
            List<EbaySellApiClient.OfferPriceQuantity> updates = invocation.getArgument(0);
            return updates.stream().map(u -> new EbaySellApiClient.OfferUpdateResult(u.sku(), u.offerId(), 200, null))
                    .toList();
        });
        pages(List.of(sku("SKU-A", "L-MAIN", "150", 1)));

        service.runSingleRound(7L, 1, new BigDecimal("100"), Map.of(), new AtomicBoolean());

        verify(tradingClient, never()).reviseInventoryStatus(anyList());
    }

    private static EbayTradingApiClient.ActiveSku sku(String sku, String listingId, String price, int quantity) {
        return new EbayTradingApiClient.ActiveSku(sku, listingId, new BigDecimal(price), quantity);
    }

    // ==================== 盈利改价新规则 ====================

    @Test
    void sizeBucketBoundaries() {
        assertThat(EbayProfitPriceService.sizeBucket("35")).isEqualTo(0);
        assertThat(EbayProfitPriceService.sizeBucket("35⅓")).isEqualTo(0);
        assertThat(EbayProfitPriceService.sizeBucket("35.5")).isEqualTo(1);
        assertThat(EbayProfitPriceService.sizeBucket("EU 39.5")).isEqualTo(1);
        assertThat(EbayProfitPriceService.sizeBucket("39⅔")).isEqualTo(1);
        assertThat(EbayProfitPriceService.sizeBucket("44")).isEqualTo(2);
        assertThat(EbayProfitPriceService.sizeBucket("44.5")).isEqualTo(3);
        assertThat(EbayProfitPriceService.sizeBucket("47.5")).isEqualTo(3);
        assertThat(EbayProfitPriceService.sizeBucket("48")).isEqualTo(4);
    }

    @Test
    void uniformFreightIgnoresNonNumericSize() {
        assertThat(rules(null, null, null, List.of()).bucketFreight("XL", false)).isEqualByComparingTo("25");
        List<BigDecimal> tiered = List.of(new BigDecimal("10"), new BigDecimal("20"), new BigDecimal("30"),
                new BigDecimal("40"), new BigDecimal("50"));
        EbayProfitPriceService.Rules rules = EbayProfitPriceService.Rules.of(tiered, tiered, new BigDecimal("450"),
                new BigDecimal("30"), new BigDecimal("80"), null, null, null, List.of());
        assertThat(rules.bucketFreight("42", false)).isEqualByComparingTo("30");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> rules.bucketFreight("XL", false))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void agSearchOverLimitIsReported() {
        singleListing();
        when(browseClient.getListing("L1", false)).thenReturn(new EbayBrowseApiClient.ListingAuthenticity("shop", true));
        when(browseClient.searchSeller(eq("shop"), anyInt())).thenReturn(
                new EbayBrowseApiClient.SearchPage(12000, Map.of("L1", true)));
        service.runSingleRound(7L, 1, agRules(), BigDecimal.ZERO, new AtomicBoolean());
        assertThat(results().get("SKU-A")).contains("运费¥25(AG)");
        verify(taskMapper).updateTaskFailReason(eq(7L), argThat(r -> r != null && r.contains("超过搜索上限")));
    }

    @Test
    void matchKeyPrefersItemIdThenSizeSpecific() {
        Map<String, BigDecimal> rules = new java.util.HashMap<>();
        rules.put("123|42", BigDecimal.ONE);
        rules.put("123|", BigDecimal.ONE);
        rules.put("AAA-1|42", BigDecimal.ONE);
        rules.put("AAA-1|", BigDecimal.ONE);
        assertThat(EbayProfitPriceService.matchKey(rules, "123", "aaa-1", "42")).isEqualTo("123|42");
        assertThat(EbayProfitPriceService.matchKey(rules, "123", "aaa-1", "43")).isEqualTo("123|");
        assertThat(EbayProfitPriceService.matchKey(rules, "999", "aaa-1", "42")).isEqualTo("AAA-1|42");
        assertThat(EbayProfitPriceService.matchKey(rules, "999", "aaa-1", "43")).isEqualTo("AAA-1|");
        assertThat(EbayProfitPriceService.matchKey(rules, "999", "BBB-2", "43")).isNull();
    }

    @Test
    void wholeStyleHoldButOneSizeHasNumber() {
        Map<String, BigDecimal> targets = EbayProfitPriceService.parseRuleRows(List.of(
                new EbayProfitRuleExcel("aaa-1", "", "不动"),
                new EbayProfitRuleExcel("https://www.ebay.com/itm/123456789012?var=1", "42⅔", "80")));
        assertThat(targets).containsEntry("AAA-1|", null).containsEntry("123456789012|42.5", new BigDecimal("80.00"));
        assertThat(EbayProfitPriceService.matchKey(targets, "123456789012", "AAA-1", "42.5"))
                .isEqualTo("123456789012|42.5");
        assertThat(EbayProfitPriceService.matchKey(targets, "123456789012", "AAA-1", "43")).isEqualTo("AAA-1|");
    }

    @Test
    void parseRuleRowsReportsBadRows() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> EbayProfitPriceService.parseRuleRows(List.of(
                        new EbayProfitRuleExcel("AAA-1", "", "abc"),
                        new EbayProfitRuleExcel("", "42", "50"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("第2行目标盈利").hasMessageContaining("第3行货号");
    }

    @Test
    void adRateAdjustOnlyForAdvertisedAndNotBelowZero() {
        EbayProfitPriceService.Rules rules = rules(new BigDecimal("-3"), null, null, List.of());
        assertThat(rules.adjustAdRate(BigDecimal.ZERO)).isEqualByComparingTo("0");
        assertThat(rules.adjustAdRate(new BigDecimal("2"))).isEqualByComparingTo("0");
        assertThat(rules.adjustAdRate(new BigDecimal("5"))).isEqualByComparingTo("2");
        assertThat(rules(null, null, null, List.of()).adjustAdRate(new BigDecimal("5"))).isEqualByComparingTo("5");
    }

    @Test
    void heldSkuIsNotTouchedEvenWithoutPoisonPrice() {
        EbayListingDO mapping = listing("SKU-A", "offer-A", "AAA-1", "HK");
        mapping.setListingId("L1");
        when(listingMapper.selectActive()).thenReturn(List.of(mapping));
        pages(List.of(sku("SKU-A", "L1", "999", 1)));

        service.runSingleRound(7L, 1, rules(null, null, null,
                List.of(new EbayProfitRuleExcel("AAA-1", "42", "不动"))), BigDecimal.ZERO, new AtomicBoolean());

        verify(poisonClient, never()).batchQueryPrice(anyList());
        verify(sellClient, never()).bulkUpdatePriceQuantity(anyList());
        assertThat(results()).containsEntry("SKU-A", "按表格设置不动，跳过");
    }

    @Test
    void leadSkuIsCheapestPricedSizeAndTableRowsAreSkipped() {
        threeSizeListing();
        service.runSingleRound(7L, 1, rules(null, 3, null, List.of()), BigDecimal.ZERO, new AtomicBoolean());
        Map<String, String> results = results();
        assertThat(results.get("S41")).contains("来源:引流");
        assertThat(results.get("S42")).contains("来源:得物价≤450");
        assertThat(results.get("S40")).contains("来源:得物价>450");

        org.mockito.Mockito.clearInvocations(taskItemMapper);
        service.runSingleRound(7L, 2, rules(null, 3, null, List.of(new EbayProfitRuleExcel("AAA-1", "41", "50"))),
                BigDecimal.ZERO, new AtomicBoolean());
        results = results();
        assertThat(results.get("S41")).contains("来源:表格");
        assertThat(results.get("S42")).contains("来源:引流");

        org.mockito.Mockito.clearInvocations(taskItemMapper);
        service.runSingleRound(7L, 3, rules(null, 4, null, List.of()), BigDecimal.ZERO, new AtomicBoolean());
        assertThat(results().values()).noneMatch(r -> r.contains("来源:引流"));
    }

    @Test
    void agListingUsesAgFreightAndFailureFallsBackToNonAg() {
        singleListing();
        when(browseClient.getListing("L1", false)).thenReturn(new EbayBrowseApiClient.ListingAuthenticity("shop", true));
        when(browseClient.searchSeller("shop", 0)).thenReturn(new EbayBrowseApiClient.SearchPage(1, Map.of("L1", true)));
        service.runSingleRound(7L, 1, agRules(), BigDecimal.ZERO, new AtomicBoolean());
        assertThat(results().get("SKU-A")).contains("运费¥25(AG)");

        org.mockito.Mockito.clearInvocations(taskItemMapper);
        when(browseClient.searchSeller("shop", 0)).thenThrow(new RuntimeException("quota"));
        service.runSingleRound(7L, 2, agRules(), BigDecimal.ZERO, new AtomicBoolean());
        assertThat(results().get("SKU-A")).contains("运费¥40(非AG)");
        verify(taskMapper).updateTaskFailReason(eq(7L), argThat(r -> r != null && r.contains("AG")));
    }

    @Test
    void specialFreightAppliesNonAgFactor() {
        singleListing();
        when(specialFreightService.load()).thenReturn(Map.of("AAA-1|", new BigDecimal("50")));
        when(browseClient.getListing("L1", false)).thenReturn(new EbayBrowseApiClient.ListingAuthenticity("shop", true));
        when(browseClient.searchSeller("shop", 0)).thenReturn(new EbayBrowseApiClient.SearchPage(0, Map.of()));
        service.runSingleRound(7L, 1, rules(null, null, null, List.of()), BigDecimal.ZERO, new AtomicBoolean());
        assertThat(results().get("SKU-A")).contains("运费¥60(非AG·特殊)");
    }

    private void singleListing() {
        EbayListingDO mapping = listing("SKU-A", "offer-A", "AAA-1", "HK");
        mapping.setListingId("L1");
        when(listingMapper.selectActive()).thenReturn(List.of(mapping));
        when(poisonClient.batchQueryPrice(anyList())).thenReturn(List.of(poison("AAA-1", 500)));
        pages(List.of(sku("SKU-A", "L1", "999", 1)));
    }

    private void threeSizeListing() {
        List<EbayListingDO> mappings = new ArrayList<>();
        List<EbayTradingApiClient.ActiveSku> skus = new ArrayList<>();
        for (String size : List.of("40", "41", "42")) {
            EbayListingDO mapping = listing("S" + size, "offer-" + size, "AAA-1", "HK");
            mapping.setListingId("L1");
            mapping.setEuSize(size);
            mappings.add(mapping);
            skus.add(sku("S" + size, "L1", "999", 1));
        }
        when(listingMapper.selectActive()).thenReturn(mappings);
        when(poisonClient.batchQueryPrice(anyList())).thenReturn(List.of(poison("AAA-1", "40", 500),
                poison("AAA-1", "41", 400), poison("AAA-1", "42", 400)));
        pages(skus);
    }

    private Map<String, String> results() {
        ArgumentCaptor<TaskItemDO> items = ArgumentCaptor.forClass(TaskItemDO.class);
        verify(taskItemMapper, org.mockito.Mockito.atLeastOnce()).insert(items.capture());
        Map<String, String> results = new java.util.HashMap<>();
        items.getAllValues().forEach(item -> results.put(item.getSku(), item.getOperateResult()));
        return results;
    }

    private static EbayProfitPriceService.Rules agRules() {
        return EbayProfitPriceService.Rules.of(java.util.Collections.nCopies(5, new BigDecimal("25")),
                java.util.Collections.nCopies(5, new BigDecimal("40")), new BigDecimal("450"), new BigDecimal("30"),
                new BigDecimal("80"), null, null, null, List.of());
    }

    private static EbayProfitPriceService.Rules rules(BigDecimal adRateAdjust, Integer leadCount, BigDecimal unused,
                                                      List<EbayProfitRuleExcel> rows) {
        List<BigDecimal> freights = java.util.Collections.nCopies(5, new BigDecimal("25"));
        return EbayProfitPriceService.Rules.of(freights, freights, new BigDecimal("450"), new BigDecimal("30"),
                new BigDecimal("80"), adRateAdjust, leadCount, leadCount == null ? null : new BigDecimal("-20"), rows);
    }

    private static PoisonPriceDO poison(String modelNo, String euSize, int price) {
        PoisonPriceDO p = poison(modelNo, price);
        p.setEuSize(euSize);
        return p;
    }

    private static EbayListingDO listing(String sku, String offerId, String styleId, String region) {
        EbayListingDO listing = new EbayListingDO();
        listing.setSku(sku);
        listing.setOfferId(offerId);
        listing.setStyleId(styleId);
        listing.setEuSize("42");
        listing.setRegion(region);
        return listing;
    }

    private static PoisonPriceDO poison(String modelNo, int price) {
        PoisonPriceDO p = new PoisonPriceDO();
        p.setModelNo(modelNo);
        p.setEuSize("42");
        p.setPrice(price);
        return p;
    }
}
