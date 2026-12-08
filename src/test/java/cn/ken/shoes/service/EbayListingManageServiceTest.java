package cn.ken.shoes.service;

import cn.ken.shoes.client.EbayAnalyticsApiClient;
import cn.ken.shoes.client.EbayApiException;
import cn.ken.shoes.client.EbaySellApiClient;
import cn.ken.shoes.client.EbayTradingApiClient;
import cn.ken.shoes.client.EbayTradingApiClient.ListingVariation;
import cn.ken.shoes.client.EbayTradingApiClient.SellerListing;
import cn.ken.shoes.config.EbayProperties;
import cn.ken.shoes.manager.TaskInputSnapshotStore;
import cn.ken.shoes.mapper.EbayListingMapper;
import cn.ken.shoes.mapper.TaskItemMapper;
import cn.ken.shoes.mapper.TaskMapper;
import cn.ken.shoes.model.entity.EbayListingDO;
import cn.ken.shoes.model.entity.TaskItemDO;
import cn.ken.shoes.model.excel.EbayItemIdExcel;
import cn.ken.shoes.model.excel.EbaySetPriceExcel;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class EbayListingManageServiceTest {

    @TempDir
    Path tempDir;

    private TaskMapper taskMapper;
    private TaskItemMapper taskItemMapper;
    private EbayListingMapper listingMapper;
    private EbayTradingApiClient trading;
    private EbaySellApiClient sell;
    private EbayAnalyticsApiClient analytics;
    private cn.ken.shoes.client.EbayBrowseApiClient browse;
    private EbayListingManageService service;

    @BeforeEach
    void setUp() {
        taskMapper = mock(TaskMapper.class);
        taskItemMapper = mock(TaskItemMapper.class);
        listingMapper = mock(EbayListingMapper.class);
        trading = mock(EbayTradingApiClient.class);
        sell = mock(EbaySellApiClient.class);
        analytics = mock(EbayAnalyticsApiClient.class);
        browse = mock(cn.ken.shoes.client.EbayBrowseApiClient.class);
        EbayProperties properties = new EbayProperties();
        service = new EbayListingManageService(taskMapper, taskItemMapper, listingMapper, trading, sell, analytics,
                browse, mock(TaskInputSnapshotStore.class), properties, Runnable::run,
                Clock.fixed(Instant.parse("2026-11-09T00:00:00Z"), ZoneOffset.UTC), tempDir);
        when(listingMapper.selectBySkus(anyList())).thenReturn(List.of());
        when(listingMapper.selectByListingIds(anyList())).thenReturn(List.of());
    }

    private static SellerListing listing(String itemId, String status, String parent, ListingVariation... variations) {
        return new SellerListing(itemId, "Nike Dunk Low DD1391-100", "G1", status,
                Instant.parse("2026-11-01T00:00:00Z"), Instant.parse("2026-12-01T00:00:00Z"), "P2DT10H37M34S", 5,
                "Athletic Shoes", null, "FixedPriceItem", parent, null, null, "HK", List.of(variations));
    }

    @Test
    void parsesItemIdsFromNumbersLinksAndScientificNotation() {
        assertThat(EbayListingManageService.parseItemId("407333465699")).isEqualTo("407333465699");
        assertThat(EbayListingManageService.parseItemId("https://www.ebay.com/itm/407333465699?x=1"))
                .isEqualTo("407333465699");
        assertThat(EbayListingManageService.parseItemId("https://www.ebay.com/itm/Nike-Dunk/407333465699"))
                .isEqualTo("407333465699");
        assertThat(EbayListingManageService.parseItemId("4.07333465699E11")).isEqualTo("407333465699");
        assertThat(EbayListingManageService.parseItemId("abc")).isNull();
    }

    @Test
    void normalizesPriceTargetsAndRejectsBadRows() {
        EbaySetPriceExcel row = new EbaySetPriceExcel();
        row.setItemId("407333465699");
        row.setSize("US 9.50");
        row.setPrice("$129.9");
        EbaySetPriceExcel empty = new EbaySetPriceExcel();
        empty.setItemId("407333465699");
        empty.setSize("10");

        var targets = EbayListingManageService.normalizePriceTargets(List.of(row, empty));

        assertThat(targets).hasSize(1);
        assertThat(targets.get(0).size()).isEqualTo("9.5");
        assertThat(targets.get(0).price()).isEqualByComparingTo("129.90");

        row.setPrice("1.234");
        assertThatThrownBy(() -> EbayListingManageService.normalizePriceTargets(List.of(row)))
                .hasMessageContaining("两位小数");
    }

    @Test
    void matchesSizeOrSku() {
        SellerListing listing = listing("1", "Active", null,
                new ListingVariation("S9", "9", new BigDecimal("100"), 1, 0),
                new ListingVariation("S95", "9.5", new BigDecimal("110"), 1, 0));

        assertThat(EbayListingManageService.match(listing,
                new EbayListingManageService.PriceTarget("1", "9.50", null, BigDecimal.TEN)).sku()).isEqualTo("S95");
        assertThat(EbayListingManageService.match(listing,
                new EbayListingManageService.PriceTarget("1", null, "s9", BigDecimal.TEN)).size()).isEqualTo("9");
        assertThatThrownBy(() -> EbayListingManageService.match(listing,
                new EbayListingManageService.PriceTarget("1", "11", null, BigDecimal.TEN)))
                .hasMessageContaining("没有尺码 11");
    }

    @Test
    void normalizesQuantityTargetsAndRejectsBadRows() {
        cn.ken.shoes.model.excel.EbaySetQuantityExcel row = new cn.ken.shoes.model.excel.EbaySetQuantityExcel();
        row.setItemId("407333465699");
        row.setSize("US 9.50");
        row.setQuantity("5.0");
        cn.ken.shoes.model.excel.EbaySetQuantityExcel empty = new cn.ken.shoes.model.excel.EbaySetQuantityExcel();
        empty.setItemId("407333465699");
        empty.setSize("10");

        var targets = EbayListingManageService.normalizeQuantityTargets(List.of(row, empty));

        assertThat(targets).hasSize(1);
        assertThat(targets.get(0).size()).isEqualTo("9.5");
        assertThat(targets.get(0).quantity()).isEqualTo(5);
        assertThat(targets.get(0).price()).isNull();

        row.setQuantity("0");
        assertThat(EbayListingManageService.normalizeQuantityTargets(List.of(row)).get(0).quantity()).isZero();
        row.setQuantity("101");
        assertThatThrownBy(() -> EbayListingManageService.normalizeQuantityTargets(List.of(row)))
                .hasMessageContaining("0到100");
        row.setQuantity("2.5");
        assertThatThrownBy(() -> EbayListingManageService.normalizeQuantityTargets(List.of(row)))
                .hasMessageContaining("整数");
    }

    @Test
    void buildsListingRowWithOnSaleSizesPriceRangeAndStyleFromMapping() {
        EbayListingDO mapping = new EbayListingDO();
        mapping.setSku("S9");
        mapping.setListingId("1");
        mapping.setStyleId("DD1391-100");
        mapping.setBrand("Nike");
        mapping.setEuSize("42.5");
        when(listingMapper.selectBySkus(anyList())).thenReturn(List.of(mapping));
        SellerListing listing = listing("1", "Active", null,
                new ListingVariation("S9", "9", new BigDecimal("100"), 2, 1),
                new ListingVariation("S10", "10", new BigDecimal("150"), 1, 1),
                new ListingVariation("S85", "8.5", new BigDecimal("90"), 1, 0));

        var row = service.toRow(listing, service.lookup(List.of(listing)), 12, null);

        assertThat(row.brand()).isEqualTo("Nike");
        assertThat(row.styleId()).isEqualTo("DD1391-100");
        assertThat(row.sizes()).isEqualTo("8.5,9");
        assertThat(row.quantity()).isEqualTo(2);
        assertThat(row.sold()).isEqualTo(2);
        assertThat(row.minPrice()).isEqualByComparingTo("90");
        assertThat(row.maxPrice()).isEqualByComparingTo("100");
        assertThat(row.timeLeft()).isEqualTo("2天10小时");
        assertThat(row.views()).isEqualTo(12);
        assertThat(row.source()).isEqualTo("系统上架");
        assertThat(row.sizeRows()).hasSize(3);
        assertThat(row.sizeRows().get(0).euSize()).isEqualTo("42.5");
    }

    @Test
    void fetchReadsAuthenticityFromSellerSearchAndMarksMissingOnesNotFound() {
        SellerListing first = listing("1", "Active", null,
                new ListingVariation("S9", "9", new BigDecimal("200"), 1, 0),
                new ListingVariation("S95", "9.5", new BigDecimal("90"), 1, 0));
        SellerListing inSearch = listing("2", "Active", null, new ListingVariation("T9", "9", BigDecimal.TEN, 1, 0));
        SellerListing notInSearch = listing("3", "Active", null, new ListingVariation("U9", "9", BigDecimal.TEN, 2, 0));
        SellerListing soldOut = listing("4", "Active", null, new ListingVariation("V9", "9", BigDecimal.TEN, 1, 1));
        when(trading.getSellerListings(any(), any(), anyInt())).thenReturn(new EbayTradingApiClient.SellerListingPage(
                1, 1, 4, List.of(first, inSearch, notInSearch, soldOut)));
        when(analytics.getListingViews(anyList(), any(), any(), anyString())).thenReturn(java.util.Map.of());
        when(browse.getListing("1", true))
                .thenReturn(new cn.ken.shoes.client.EbayBrowseApiClient.ListingAuthenticity("shop", true));
        when(browse.searchSeller("shop", 0)).thenReturn(new cn.ken.shoes.client.EbayBrowseApiClient.SearchPage(
                2, java.util.Map.of("1", true, "2", false)));

        service.runFetch(12L, EbayListingManageService.SCOPE_ACTIVE, 30, new AtomicBoolean());

        verify(browse).searchSeller("shop", 0);
        verify(browse, never()).getListing(eq("2"), org.mockito.ArgumentMatchers.anyBoolean());
        verify(browse, never()).getListing(eq("3"), org.mockito.ArgumentMatchers.anyBoolean());
        verify(browse, never()).getListing(eq("4"), org.mockito.ArgumentMatchers.anyBoolean());
        var report = service.loadReport(12L).orElseThrow();
        assertThat(report).extracting(EbayListingManageService.ListingRow::authenticity)
                .containsExactly("是", "否", "未搜到", "无库存");
        assertThat(report.get(0).shipFrom()).isEqualTo("香港");
        verify(taskMapper, never()).updateTaskFailReason(eq(12L), anyString());
    }

    @Test
    void fetchStillSucceedsWhenBrowseQuotaIsExhausted() {
        SellerListing active = listing("1", "Active", null, new ListingVariation("S9", "9", BigDecimal.TEN, 1, 0));
        when(trading.getSellerListings(any(), any(), anyInt()))
                .thenReturn(new EbayTradingApiClient.SellerListingPage(1, 1, 1, List.of(active)));
        when(analytics.getListingViews(anyList(), any(), any(), anyString())).thenReturn(java.util.Map.of());
        when(browse.getListing("1", true))
                .thenThrow(new cn.ken.shoes.client.EbayQuotaExceededException("eBay Browse API今日额度已用完(HTTP 429)"));

        service.runFetch(13L, EbayListingManageService.SCOPE_ACTIVE, 30, new AtomicBoolean());

        verify(taskMapper).updateTaskStatus(13L, "success");
        verify(taskMapper).updateTaskFailReason(eq(13L), org.mockito.ArgumentMatchers.contains("1条在售刊登未获取"));
        assertThat(service.loadReport(13L).orElseThrow().get(0).authenticity()).isNull();
    }

    @Test
    void styleFallsBackToTitleWhenNoMapping() {
        assertThat(EbayListingManageService.styleFromTitle("Nike Air Force 1 Low White CZ1055-100"))
                .isEqualTo("CZ1055-100");
    }

    @Test
    void fetchSavesReportAndStillSucceedsWhenViewsUnavailable() {
        SellerListing active = listing("1", "Active", "0", new ListingVariation("S9", "9", BigDecimal.TEN, 1, 0));
        when(trading.getSellerListings(any(), any(), anyInt()))
                .thenReturn(new EbayTradingApiClient.SellerListingPage(1, 1, 1, List.of(active)));
        when(analytics.getListingViews(anyList(), any(), any(), anyString()))
                .thenThrow(new EbayApiException("eBay Analytics API无权限"));

        service.runFetch(7L, EbayListingManageService.SCOPE_ACTIVE, 30, new AtomicBoolean());

        verify(taskItemMapper).insert(any(TaskItemDO.class));
        verify(taskMapper).updateTaskFailReason(eq(7L), org.mockito.ArgumentMatchers.contains("浏览人数获取失败"));
        verify(taskMapper).updateTaskStatus(7L, "success");
        var report = service.loadReport(7L).orElseThrow();
        assertThat(report).hasSize(1);
        assertThat(report.get(0).views()).isNull();
        assertThat(report.get(0).sizeRows()).hasSize(1);
    }

    @Test
    void viewsDateRangeUsesPacificDateSoEndIsNeverInTheFuture() {
        SellerListing active = listing("1", "Active", null, new ListingVariation("S9", "9", BigDecimal.TEN, 1, 0));
        when(trading.getSellerListings(any(), any(), anyInt()))
                .thenReturn(new EbayTradingApiClient.SellerListingPage(1, 1, 1, List.of(active)));
        when(analytics.getListingViews(anyList(), any(), any(), anyString())).thenReturn(java.util.Map.of("1", 42));

        // 固定时钟 2026-11-09T00:00Z：北京已是 11-09 08:00，美西还是 11-08
        service.runFetch(11L, EbayListingManageService.SCOPE_ACTIVE, 30, new AtomicBoolean());

        verify(analytics).getListingViews(anyList(), eq(java.time.LocalDate.parse("2026-10-10")),
                eq(java.time.LocalDate.parse("2026-11-08")), anyString());
        assertThat(service.loadReport(11L).orElseThrow().get(0).views()).isEqualTo(42);
    }

    @Test
    void endBatchesNonSystemListingsWithEndItemsAndNeverReadsThem() {
        List<String> ids = java.util.stream.IntStream.rangeClosed(1, 12).mapToObj(String::valueOf).toList();
        when(trading.endItems(anyList())).thenAnswer(invocation -> {
            List<String> batch = invocation.getArgument(0);
            return batch.stream().map(id -> "2".equals(id)
                    ? new EbayTradingApiClient.EndItemResult(id, false, true, null)
                    : "3".equals(id) ? new EbayTradingApiClient.EndItemResult(id, false, false, "291 not allowed")
                    : new EbayTradingApiClient.EndItemResult(id, true, false, null)).toList();
        });

        service.runEnd(8L, ids, new AtomicBoolean());

        ArgumentCaptor<List<String>> batches = ArgumentCaptor.forClass(List.class);
        verify(trading, org.mockito.Mockito.times(2)).endItems(batches.capture());
        assertThat(batches.getAllValues().get(0)).hasSize(10);
        assertThat(batches.getAllValues().get(1)).containsExactly("11", "12");
        verify(trading, never()).getItem(anyString());
        verify(trading, never()).endItem(anyString());
        verify(listingMapper).markListingEnded("2");
        verify(listingMapper, never()).markListingEnded("3");
        verify(taskMapper).updateTaskFailed(eq(8L), org.mockito.ArgumentMatchers.contains("成功 11，失败 1"));
    }

    @Test
    void endWithdrawsSystemListingByGroupWithoutTradingCalls() {
        EbayListingDO mapping = new EbayListingDO();
        mapping.setSku("S9");
        mapping.setOfferId("OF1");
        mapping.setListingId("1");
        mapping.setStyleId("DD1391-100");
        mapping.setRegion("us");
        when(listingMapper.selectByListingIds(anyList())).thenReturn(List.of(mapping));

        service.runEnd(8L, List.of("1"), new AtomicBoolean());

        verify(sell).withdrawOfferByInventoryItemGroup(
                eq(EbayListingFactory.inventoryGroupKey("DD1391-100", cn.ken.shoes.model.ebay.EbayListingRegion.US)),
                any());
        verify(trading, never()).endItems(anyList());
        verify(trading, never()).getItem(anyString());
        verify(listingMapper).markListingEnded("1");
        verify(taskMapper).updateTaskStatus(8L, "success");
    }

    @Test
    void endFallsBackToEndItemsWhenSystemWithdrawFails() {
        EbayListingDO mapping = new EbayListingDO();
        mapping.setSku("S9");
        mapping.setListingId("1");
        mapping.setStyleId("DD1391-100");
        when(listingMapper.selectByListingIds(anyList())).thenReturn(List.of(mapping, new EbayListingDO() {{
            setSku("S10");
            setListingId("1");
        }}));
        org.mockito.Mockito.doThrow(new EbayApiException("boom")).when(sell)
                .withdrawOfferByInventoryItemGroup(anyString(), any());
        when(trading.endItems(List.of("1"))).thenReturn(List.of(
                new EbayTradingApiClient.EndItemResult("1", true, false, null)));

        service.runEnd(8L, List.of("1"), new AtomicBoolean());

        verify(trading).endItems(List.of("1"));
        verify(taskMapper).updateTaskStatus(8L, "success");
    }

    @Test
    void relistDoesNotReadListingFirst() {
        when(trading.relistFixedPriceItem("1")).thenReturn("99");

        service.runRelist(9L, List.of("1"), new AtomicBoolean());

        verify(trading, never()).getItem(anyString());
        verify(listingMapper).relinkListing("1", "99");
        ArgumentCaptor<TaskItemDO> item = ArgumentCaptor.forClass(TaskItemDO.class);
        verify(taskItemMapper).updateById(item.capture());
        assertThat(item.getValue().getOfferId()).isEqualTo("99");
    }

    @Test
    void setPriceReadsListingOnceAndSyncsSystemOffer() {
        EbayListingDO mapping = new EbayListingDO();
        mapping.setSku("S9");
        mapping.setOfferId("OF1");
        mapping.setListingId("1");
        when(listingMapper.selectBySkus(anyList())).thenReturn(List.of(mapping));
        when(trading.getItem("1")).thenReturn(listing("1", "Active", null,
                new ListingVariation("S9", "9", new BigDecimal("140.18"), 1, 0),
                new ListingVariation("S10", "10", new BigDecimal("150"), 1, 0)));
        when(sell.bulkUpdatePriceQuantity(anyList())).thenReturn(List.of(
                new EbaySellApiClient.OfferUpdateResult("S9", "OF1", 200, null)));

        service.runSetPrice(10L, List.of(
                new EbayListingManageService.PriceTarget("1", "9", null, new BigDecimal("130.85")),
                new EbayListingManageService.PriceTarget("1", "10", null, new BigDecimal("150.00"))),
                new AtomicBoolean());

        verify(trading).getItem("1");
        ArgumentCaptor<List<EbayTradingApiClient.InventoryRevision>> revisions = ArgumentCaptor.forClass(List.class);
        verify(trading).reviseInventoryStatus(revisions.capture());
        assertThat(revisions.getValue()).hasSize(1);
        assertThat(revisions.getValue().get(0).sku()).isEqualTo("S9");
        assertThat(revisions.getValue().get(0).price()).isEqualByComparingTo("130.85");
        verify(sell).bulkUpdatePriceQuantity(anyList());
        verify(taskMapper).updateTaskStatus(10L, "success");
        verify(taskMapper, atLeastOnce()).updateTaskAttributes(eq(10L), anyString());
    }

    @Test
    void setQuantityRevisesOnlyQuantityAndSyncsSystemOffer() {
        EbayListingDO mapping = new EbayListingDO();
        mapping.setSku("S9");
        mapping.setOfferId("OF1");
        mapping.setListingId("1");
        when(listingMapper.selectBySkus(anyList())).thenReturn(List.of(mapping));
        when(trading.getItem("1")).thenReturn(listing("1", "Active", null,
                new ListingVariation("S9", "9", new BigDecimal("140"), 5, 2),
                new ListingVariation("S10", "10", new BigDecimal("150"), 4, 0)));
        when(sell.bulkUpdatePriceQuantity(anyList())).thenReturn(List.of(
                new EbaySellApiClient.OfferUpdateResult("S9", "OF1", 200, null)));

        service.runSetQuantity(10L, List.of(
                new EbayListingManageService.PriceTarget("1", "9", null, null, 0),
                new EbayListingManageService.PriceTarget("1", "10", null, null, 4)),
                new AtomicBoolean());

        ArgumentCaptor<List<EbayTradingApiClient.InventoryRevision>> revisions = ArgumentCaptor.forClass(List.class);
        verify(trading).reviseInventoryStatus(revisions.capture());
        assertThat(revisions.getValue()).singleElement().satisfies(revision -> {
            assertThat(revision.sku()).isEqualTo("S9");
            assertThat(revision.quantity()).isZero();
            assertThat(revision.price()).isNull();
        });
        ArgumentCaptor<List<EbaySellApiClient.OfferPriceQuantity>> offers = ArgumentCaptor.forClass(List.class);
        verify(sell).bulkUpdatePriceQuantity(offers.capture());
        assertThat(offers.getValue().get(0).availableQuantity()).isZero();
        assertThat(offers.getValue().get(0).price()).isNull();
        verify(listingMapper).updatePriceAndQuantity("S9", null, 0);
        ArgumentCaptor<TaskItemDO> items = ArgumentCaptor.forClass(TaskItemDO.class);
        verify(taskItemMapper, org.mockito.Mockito.times(2)).insert(items.capture());
        assertThat(items.getAllValues()).extracting(TaskItemDO::getOperateResult)
                .containsExactlyInAnyOrder("库存未变(4)", "改库存成功 3→0");
        verify(taskMapper).updateTaskStatus(10L, "success");
    }

    @Test
    void setQuantityWithoutSizeChangesEverySizeOfListing() {
        when(trading.getItem("1")).thenReturn(listing("1", "Active", null,
                new ListingVariation("S9", "9", new BigDecimal("140"), 5, 2),
                new ListingVariation("S10", "10", new BigDecimal("150"), 0, 0),
                new ListingVariation("S11", "11", new BigDecimal("160"), 1, 0)));

        service.runSetQuantity(10L, List.of(new EbayListingManageService.PriceTarget("1", null, null, null, 0)),
                new AtomicBoolean());

        verify(trading, org.mockito.Mockito.times(1)).getItem("1");
        ArgumentCaptor<List<EbayTradingApiClient.InventoryRevision>> revisions = ArgumentCaptor.forClass(List.class);
        verify(trading).reviseInventoryStatus(revisions.capture());
        assertThat(revisions.getValue()).extracting(EbayTradingApiClient.InventoryRevision::sku)
                .containsExactly("S9", "S11");
        assertThat(revisions.getValue()).allSatisfy(revision -> assertThat(revision.quantity()).isZero());
        ArgumentCaptor<TaskItemDO> items = ArgumentCaptor.forClass(TaskItemDO.class);
        verify(taskItemMapper, org.mockito.Mockito.times(3)).insert(items.capture());
        assertThat(items.getAllValues()).extracting(TaskItemDO::getOperateResult)
                .containsExactlyInAnyOrder("改库存成功 3→0", "库存未变(0)", "改库存成功 1→0");
        verify(taskMapper).updateTaskStatus(10L, "success");
    }

    @Test
    void setPriceUsesSkuFromLatestFetchReportAndBatchesFourPerCall() throws Exception {
        java.util.List<EbayListingManageService.SizeRow> sizes = new java.util.ArrayList<>();
        for (int i = 4; i <= 9; i++) {
            sizes.add(new EbayListingManageService.SizeRow("1", String.valueOf(i), new BigDecimal("100"),
                    "S" + i, 1, 0, null));
        }
        EbayListingManageService.ListingRow row = new EbayListingManageService.ListingRow("1", "在售", null, null,
                "Nike Dunk Low DD1391-100", "", 6, 6, 0, null, null, null, null, null, 0, null, "G1", null, null,
                null, null, null, sizes, null, null);
        java.nio.file.Files.createDirectories(tempDir.resolve("77"));
        java.nio.file.Files.writeString(tempDir.resolve("77").resolve("ebay-listings.json"),
                new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(List.of(row)));
        cn.ken.shoes.model.entity.TaskDO task = new cn.ken.shoes.model.entity.TaskDO();
        task.setId(77L);
        when(taskMapper.selectByCondition(any())).thenReturn(List.of(task));

        List<EbayListingManageService.PriceTarget> targets = new java.util.ArrayList<>();
        for (int i = 4; i <= 9; i++) {
            targets.add(new EbayListingManageService.PriceTarget("1", String.valueOf(i), null, new BigDecimal("120")));
        }
        service.runSetPrice(10L, targets, new AtomicBoolean());

        verify(trading, never()).getItem(anyString());
        ArgumentCaptor<List<EbayTradingApiClient.InventoryRevision>> revisions = ArgumentCaptor.forClass(List.class);
        verify(trading, org.mockito.Mockito.times(2)).reviseInventoryStatus(revisions.capture());
        assertThat(revisions.getAllValues().get(0)).hasSize(4);
        assertThat(revisions.getAllValues().get(1)).extracting(EbayTradingApiClient.InventoryRevision::sku)
                .containsExactly("S8", "S9");
        verify(taskMapper).updateTaskStatus(10L, "success");
    }

    @Test
    void setPriceRetriesOneByOneWhenBatchFails() {
        org.mockito.Mockito.doThrow(new EbayApiException("eBay ReviseInventoryStatus失败：21916 bad sku"))
                .doNothing().doThrow(new EbayApiException("eBay ReviseInventoryStatus失败：21916 bad sku"))
                .when(trading).reviseInventoryStatus(anyList());

        service.runSetPrice(10L, List.of(
                new EbayListingManageService.PriceTarget("1", null, "S9", new BigDecimal("120")),
                new EbayListingManageService.PriceTarget("1", null, "BAD", new BigDecimal("120"))),
                new AtomicBoolean());

        verify(trading, never()).getItem(anyString());
        verify(trading, org.mockito.Mockito.times(3)).reviseInventoryStatus(anyList());
        verify(taskMapper).updateTaskFailed(eq(10L), org.mockito.ArgumentMatchers.contains("成功 1，失败 1"));
    }

    @Test
    void relistRestocksAndRetriesSystemGroupOn25004WithoutTradingFallback() {
        EbayListingDO s9 = new EbayListingDO();
        s9.setSku("S9");
        s9.setOfferId("OF9");
        s9.setListingId("1");
        s9.setStyleId("DD1391-100");
        s9.setRegion("hk");
        s9.setQuantity(0);
        when(listingMapper.selectByListingIds(anyList())).thenReturn(List.of(s9));
        String groupKey = EbayListingFactory.inventoryGroupKey("DD1391-100",
                cn.ken.shoes.model.ebay.EbayListingRegion.HK);
        when(sell.publishOfferByInventoryItemGroup(eq(groupKey), any()))
                .thenThrow(new EbayApiException("eBay API request failed (HTTP 400): 25004: invalid quantity"))
                .thenReturn("99");
        when(sell.bulkUpdatePriceQuantity(anyList())).thenReturn(List.of(
                new EbaySellApiClient.OfferUpdateResult("S9", "OF9", 200, null)));

        service.runRelist(9L, List.of("1"), new AtomicBoolean());

        ArgumentCaptor<List<EbaySellApiClient.OfferPriceQuantity>> restock = ArgumentCaptor.forClass(List.class);
        verify(sell).bulkUpdatePriceQuantity(restock.capture());
        assertThat(restock.getValue()).singleElement().satisfies(u -> {
            assertThat(u.sku()).isEqualTo("S9");
            assertThat(u.offerId()).isEqualTo("OF9");
            assertThat(u.availableQuantity()).isEqualTo(1);
            assertThat(u.syncInventoryQuantity()).isTrue();
            assertThat(u.price()).isNull();
        });
        verify(trading, never()).relistFixedPriceItem(anyString());
        verify(listingMapper).updatePriceAndQuantity("S9", null, 1);
        verify(listingMapper).relinkListing("1", "99");
        verify(taskMapper).updateTaskStatus(9L, "success");
    }

    @Test
    void relistFallsBackToIndividualInventoryRestockWhenBulkRejectsUnpublishedOffer() {
        EbayListingDO s9 = new EbayListingDO();
        s9.setSku("S9");
        s9.setOfferId("OF9");
        s9.setListingId("1");
        s9.setStyleId("DD1391-100");
        s9.setRegion("hk");
        s9.setQuantity(0);
        when(listingMapper.selectByListingIds(anyList())).thenReturn(List.of(s9));
        String groupKey = EbayListingFactory.inventoryGroupKey("DD1391-100",
                cn.ken.shoes.model.ebay.EbayListingRegion.HK);
        when(sell.publishOfferByInventoryItemGroup(eq(groupKey), any()))
                .thenThrow(new EbayApiException("eBay API request failed (HTTP 400): 25004: invalid quantity"))
                .thenReturn("99");
        when(sell.bulkUpdatePriceQuantity(anyList())).thenReturn(List.of(
                new EbaySellApiClient.OfferUpdateResult("S9", "OF9", 400, "HTTP 400: 25713: unpublished")));

        service.runRelist(9L, List.of("1"), new AtomicBoolean());

        verify(sell).updateInventoryItemQuantity(eq("S9"), eq(1), anyString());
        verify(sell).updateOfferQuantity(eq("OF9"), eq(1), anyString());
        verify(trading, never()).relistFixedPriceItem(anyString());
        verify(listingMapper).relinkListing("1", "99");
        verify(taskMapper).updateTaskStatus(9L, "success");
    }

    @Test
    void rebindDecoupledSyncsLivePriceAndQtyEndsInBatchAndRepublishesGroup() {
        SellerListing decoupled = new SellerListing(
                "407416907899", "Nike Dunk DD1391-100", null, "Active",
                Instant.now(), Instant.now().plusSeconds(86400), "P1D", 0,
                "Athletic Shoes", "https://www.ebay.com/itm/407416907899", "FixedPriceItem",
                "407200000001", null, null, "HK",
                List.of(
                        new ListingVariation("SKU-40", "7", new BigDecimal("188.50"), 1, 0),
                        new ListingVariation("SKU-41", "8", new BigDecimal("195.00"), 1, 1)
                ));
        when(trading.getSellerListings(any(), any(), eq(1))).thenReturn(
                new EbayTradingApiClient.SellerListingPage(1, 1, 1, List.of(decoupled)));

        EbayListingDO m40 = new EbayListingDO();
        m40.setSku("SKU-40");
        m40.setOfferId("OF-40");
        m40.setListingId("407416907899");
        m40.setStyleId("DD1391-100");
        m40.setRegion("hk");
        m40.setStatus("active");
        EbayListingDO m41 = new EbayListingDO();
        m41.setSku("SKU-41");
        m41.setOfferId("OF-41");
        m41.setListingId("407416907899");
        m41.setStyleId("DD1391-100");
        m41.setRegion("hk");
        m41.setStatus("active");
        when(listingMapper.selectByListingIds(anyList())).thenReturn(List.of(m40, m41));
        when(listingMapper.selectActive()).thenReturn(List.of(m40, m41));

        String groupKey = EbayListingFactory.inventoryGroupKey("DD1391-100",
                cn.ken.shoes.model.ebay.EbayListingRegion.HK);
        when(sell.getInventoryItemGroup(groupKey)).thenReturn(java.util.Optional.of(new com.alibaba.fastjson.JSONObject()));
        when(sell.getOffer("OF-40")).thenReturn(com.alibaba.fastjson.JSON.parseObject(
                "{\"offerId\":\"OF-40\",\"status\":\"UNPUBLISHED\"}"));
        when(trading.endItems(List.of("407416907899"))).thenReturn(List.of(
                new EbayTradingApiClient.EndItemResult("407416907899", true, false, null)));
        when(sell.publishOfferByInventoryItemGroup(eq(groupKey), any())).thenReturn("407999999999");

        service.runRebindDecoupled(50L, 0, false, List.of(), new AtomicBoolean());

        verify(sell).updateInventoryItemQuantity(eq("SKU-40"), eq(1), anyString());
        verify(sell).updateOfferPriceAndQuantity(eq("OF-40"), eq(new BigDecimal("188.50")), anyString(), eq(1), anyString(), any(), eq(false));
        verify(sell).updateInventoryItemQuantity(eq("SKU-41"), eq(0), anyString());
        verify(sell).updateOfferPriceAndQuantity(eq("OF-41"), eq(new BigDecimal("195.00")), anyString(), eq(0), anyString(), any(), eq(false));
        verify(trading).endItems(List.of("407416907899"));
        verify(sell).publishOfferByInventoryItemGroup(eq(groupKey), any());
        verify(trading, never()).relistFixedPriceItem(anyString());
        verify(listingMapper).relinkListing("407416907899", "407999999999");
        verify(taskMapper).updateTaskStatus(50L, "success");
    }

    @Test
    void rebindDecoupledSkipsAlreadyBoundDuplicateGroupAndAllZeroStockListings() {
        SellerListing bound = new SellerListing(
                "407000000001", "Bound Shoe AA-1", null, "Active",
                Instant.now(), Instant.now().plusSeconds(86400), "P1D", 0,
                "Shoes", null, "FixedPriceItem", "407000000000", null, null, "HK",
                List.of(new ListingVariation("SKU-B", "9", new BigDecimal("150"), 1, 0)));
        SellerListing zeroStock = new SellerListing(
                "407000000002", "Zero Shoe BB-2", null, "Active",
                Instant.now(), Instant.now().plusSeconds(86400), "P1D", 0,
                "Shoes", null, "FixedPriceItem", "407000000099", null, null, "HK",
                List.of(new ListingVariation("SKU-Z", "9", new BigDecimal("150"), 1, 1)));
        SellerListing dupOrig = new SellerListing(
                "407000000003", "Dup Shoe CC-3", null, "Active",
                Instant.now(), Instant.now().plusSeconds(86400), "P1D", 0,
                "Shoes", null, "FixedPriceItem", null, null, null, "HK",
                List.of(new ListingVariation("SKU-C", "9", new BigDecimal("150"), 1, 0)));
        SellerListing dupRelist = new SellerListing(
                "407000000004", "Dup Shoe CC-3", null, "Active",
                Instant.now(), Instant.now().plusSeconds(86400), "P1D", 0,
                "Shoes", null, "FixedPriceItem", "407000000003", null, null, "HK",
                List.of(new ListingVariation("SKU-C", "9", new BigDecimal("150"), 1, 0)));
        when(trading.getSellerListings(any(), any(), eq(1))).thenReturn(
                new EbayTradingApiClient.SellerListingPage(1, 1, 4, List.of(bound, zeroStock, dupOrig, dupRelist)));

        EbayListingDO mb = new EbayListingDO();
        mb.setSku("SKU-B"); mb.setOfferId("OF-B"); mb.setListingId("407000000001");
        mb.setStyleId("AA-1"); mb.setRegion("hk"); mb.setStatus("active");
        EbayListingDO mz = new EbayListingDO();
        mz.setSku("SKU-Z"); mz.setOfferId("OF-Z"); mz.setListingId("407000000002");
        mz.setStyleId("BB-2"); mz.setRegion("hk"); mz.setStatus("active");
        EbayListingDO mc1 = new EbayListingDO();
        mc1.setSku("SKU-C1"); mc1.setOfferId("OF-C1"); mc1.setListingId("407000000003");
        mc1.setStyleId("CC-3"); mc1.setRegion("hk"); mc1.setStatus("active");
        EbayListingDO mc2 = new EbayListingDO();
        mc2.setSku("SKU-C2"); mc2.setOfferId("OF-C2"); mc2.setListingId("407000000004");
        mc2.setStyleId("CC-3"); mc2.setRegion("hk"); mc2.setStatus("active");
        when(listingMapper.selectByListingIds(anyList())).thenReturn(List.of(mb, mz, mc2));
        when(listingMapper.selectActive()).thenReturn(List.of(mb, mz, mc1, mc2));

        String gkB = EbayListingFactory.inventoryGroupKey("AA-1", cn.ken.shoes.model.ebay.EbayListingRegion.HK);
        when(sell.getInventoryItemGroup(gkB)).thenReturn(java.util.Optional.of(new com.alibaba.fastjson.JSONObject()));
        when(sell.getOffer("OF-B")).thenReturn(com.alibaba.fastjson.JSON.parseObject(
                "{\"offerId\":\"OF-B\",\"status\":\"PUBLISHED\",\"listing\":{\"listingId\":\"407000000001\"}}"));

        service.runRebindDecoupled(51L, 0, false, List.of(), new AtomicBoolean());

        verify(trading, never()).endItems(anyList());
        verify(sell, never()).publishOfferByInventoryItemGroup(anyString(), any());
        verify(taskMapper).updateTaskStatus(51L, "success");
    }

    @Test
    void rebindDecoupledDryRunConfirmsWithoutEndingOrPublishing() {
        SellerListing decoupled = new SellerListing(
                "407416907899", "Nike Dunk DD1391-100", null, "Active",
                Instant.now(), Instant.now().plusSeconds(86400), "P1D", 0,
                "Shoes", null, "FixedPriceItem", "407200000001", null, null, "HK",
                List.of(new ListingVariation("SKU-40", "7", new BigDecimal("188.50"), 1, 0)));
        when(trading.getSellerListings(any(), any(), eq(1))).thenReturn(
                new EbayTradingApiClient.SellerListingPage(1, 1, 1, List.of(decoupled)));
        EbayListingDO m40 = new EbayListingDO();
        m40.setSku("SKU-40"); m40.setOfferId("OF-40"); m40.setListingId("407416907899");
        m40.setStyleId("DD1391-100"); m40.setRegion("hk"); m40.setStatus("active");
        when(listingMapper.selectByListingIds(anyList())).thenReturn(List.of(m40));
        when(listingMapper.selectActive()).thenReturn(List.of(m40));
        String groupKey = EbayListingFactory.inventoryGroupKey("DD1391-100",
                cn.ken.shoes.model.ebay.EbayListingRegion.HK);
        when(sell.getInventoryItemGroup(groupKey)).thenReturn(java.util.Optional.of(new com.alibaba.fastjson.JSONObject()));
        when(sell.getOffer("OF-40")).thenReturn(com.alibaba.fastjson.JSON.parseObject(
                "{\"offerId\":\"OF-40\",\"status\":\"UNPUBLISHED\"}"));

        service.runRebindDecoupled(52L, 0, true, List.of(), new AtomicBoolean());

        verify(trading, never()).endItems(anyList());
        verify(sell, never()).publishOfferByInventoryItemGroup(anyString(), any());
        verify(sell, never()).updateInventoryItemQuantity(anyString(), anyInt(), anyString());
        verify(taskMapper).updateTaskStatus(52L, "success");
    }

    @Test
    void rebindDecoupledDoesNotEndLiveListingIfInventorySyncFails() {
        SellerListing decoupled = new SellerListing(
                "407416907899", "Nike Dunk DD1391-100", null, "Active",
                Instant.now(), Instant.now().plusSeconds(86400), "P1D", 0,
                "Shoes", null, "FixedPriceItem", "407200000001", null, null, "HK",
                List.of(new ListingVariation("SKU-40", "7", new BigDecimal("188.50"), 1, 0)));
        when(trading.getSellerListings(any(), any(), eq(1))).thenReturn(
                new EbayTradingApiClient.SellerListingPage(1, 1, 1, List.of(decoupled)));
        EbayListingDO m40 = new EbayListingDO();
        m40.setSku("SKU-40"); m40.setOfferId("OF-40"); m40.setListingId("407416907899");
        m40.setStyleId("DD1391-100"); m40.setRegion("hk"); m40.setStatus("active");
        when(listingMapper.selectByListingIds(anyList())).thenReturn(List.of(m40));
        when(listingMapper.selectActive()).thenReturn(List.of(m40));
        String groupKey = EbayListingFactory.inventoryGroupKey("DD1391-100",
                cn.ken.shoes.model.ebay.EbayListingRegion.HK);
        when(sell.getInventoryItemGroup(groupKey)).thenReturn(java.util.Optional.of(new com.alibaba.fastjson.JSONObject()));
        when(sell.getOffer("OF-40")).thenReturn(com.alibaba.fastjson.JSON.parseObject(
                "{\"offerId\":\"OF-40\",\"status\":\"UNPUBLISHED\"}"));
        org.mockito.Mockito.doThrow(new EbayApiException("HTTP 404: inventory item missing"))
                .when(sell).updateInventoryItemQuantity(eq("SKU-40"), eq(1), anyString());

        service.runRebindDecoupled(53L, 0, false, List.of(), new AtomicBoolean());

        verify(trading, never()).endItems(anyList());
        verify(sell, never()).publishOfferByInventoryItemGroup(anyString(), any());
        verify(taskMapper).updateTaskFailed(eq(53L), org.mockito.ArgumentMatchers.contains("失败 1"));
    }

    @Test
    void rebindDecoupledRetriesWithForcedPolicyRefreshOn25007AndBackfillsExtraGroupSku() {
        SellerListing decoupled = new SellerListing(
                "407419054690", "Nike Dunk DJ7952-001", null, "Active",
                Instant.now(), Instant.now().plusSeconds(86400), "P1D", 0,
                "Athletic Shoes", null, "FixedPriceItem", "407333465617", null, null, "HK",
                List.of(new ListingVariation("SKU-1", "8.5", new BigDecimal("921.65"), 1, 0)));
        when(trading.getItem("407419054690")).thenReturn(decoupled);

        // Simulate multi-hop relist: listingId in DB is ancestor 407282096501 (ended), resolved via SKU fallback.
        EbayListingDO oldRow = new EbayListingDO();
        oldRow.setSku("SKU-1");
        oldRow.setOfferId("OF-1");
        oldRow.setListingId("407282096501");
        oldRow.setStyleId("DJ7952-001");
        oldRow.setRegion("hk");
        oldRow.setStatus("ended");
        when(listingMapper.selectBySkus(List.of("SKU-1"))).thenReturn(List.of(oldRow));
        when(listingMapper.selectByListingIds(List.of("407282096501"))).thenReturn(List.of(oldRow));

        String groupKey = EbayListingFactory.inventoryGroupKey("DJ7952-001",
                cn.ken.shoes.model.ebay.EbayListingRegion.HK);
        when(sell.getInventoryItemGroup(groupKey)).thenReturn(java.util.Optional.of(
                com.alibaba.fastjson.JSON.parseObject("{\"variantSKUs\":[\"SKU-1\",\"SKU-EXTRA\"]}")));
        when(sell.getOffer("OF-1")).thenReturn(com.alibaba.fastjson.JSON.parseObject(
                "{\"offerId\":\"OF-1\",\"status\":\"UNPUBLISHED\"}"));
        when(sell.getOffersBySku("SKU-EXTRA")).thenReturn(List.of(
                com.alibaba.fastjson.JSON.parseObject("{\"offerId\":\"OF-EXTRA\",\"marketplaceId\":\"EBAY_US\"}")));
        when(trading.endItems(List.of("407419054690"))).thenReturn(List.of(
                new EbayTradingApiClient.EndItemResult("407419054690", true, false, null)));
        when(sell.publishOfferByInventoryItemGroup(eq(groupKey), any()))
                .thenThrow(new EbayApiException("eBay API request failed (HTTP 400): 25007: invalid data in the associated Fulfillment policy"))
                .thenReturn("407999888777");

        service.runRebindDecoupled(54L, 0, false, List.of("407419054690"), new AtomicBoolean());

        verify(sell).updateOfferPriceAndQuantity(eq("OF-1"), eq(new BigDecimal("921.65")), anyString(), eq(1), anyString(), any(), eq(false));
        verify(sell).updateOfferPriceAndQuantity(eq("OF-EXTRA"), eq(null), eq(null), eq(null), anyString(), any(), eq(false));
        verify(sell).updateOfferPriceAndQuantity(eq("OF-1"), eq(null), eq(null), eq(null), anyString(), any(), eq(true));
        verify(sell).updateOfferPriceAndQuantity(eq("OF-EXTRA"), eq(null), eq(null), eq(null), anyString(), any(), eq(true));
        verify(listingMapper).relinkListing("407282096501", "407999888777");
        verify(trading, never()).relistFixedPriceItem(anyString());
        verify(taskMapper).updateTaskStatus(54L, "success");
    }

    @Test
    void rebindDecoupledAutoRestoresEndedListingWhenRepublishFails() {
        SellerListing decoupled = new SellerListing(
                "407416907899", "Nike Dunk DD1391-100", null, "Active",
                Instant.now(), Instant.now().plusSeconds(86400), "P1D", 0,
                "Shoes", null, "FixedPriceItem", "407200000001", null, null, "HK",
                List.of(new ListingVariation("SKU-40", "7", new BigDecimal("188.50"), 1, 0)));
        when(trading.getSellerListings(any(), any(), eq(1))).thenReturn(
                new EbayTradingApiClient.SellerListingPage(1, 1, 1, List.of(decoupled)));
        EbayListingDO m40 = new EbayListingDO();
        m40.setSku("SKU-40"); m40.setOfferId("OF-40"); m40.setListingId("407416907899");
        m40.setStyleId("DD1391-100"); m40.setRegion("hk"); m40.setStatus("active");
        when(listingMapper.selectByListingIds(anyList())).thenReturn(List.of(m40));
        when(listingMapper.selectActive()).thenReturn(List.of(m40));
        String groupKey = EbayListingFactory.inventoryGroupKey("DD1391-100",
                cn.ken.shoes.model.ebay.EbayListingRegion.HK);
        when(sell.getInventoryItemGroup(groupKey)).thenReturn(java.util.Optional.of(new com.alibaba.fastjson.JSONObject()));
        when(sell.getOffer("OF-40")).thenReturn(com.alibaba.fastjson.JSON.parseObject(
                "{\"offerId\":\"OF-40\",\"status\":\"UNPUBLISHED\"}"));
        when(trading.endItems(List.of("407416907899"))).thenReturn(List.of(
                new EbayTradingApiClient.EndItemResult("407416907899", true, false, null)));
        when(sell.publishOfferByInventoryItemGroup(eq(groupKey), any()))
                .thenThrow(new EbayApiException("HTTP 400: 25002: missing Style"));
        when(trading.relistFixedPriceItem("407416907899")).thenReturn("407888777666");

        service.runRebindDecoupled(55L, 0, false, List.of(), new AtomicBoolean());

        verify(trading).relistFixedPriceItem("407416907899");
        verify(taskMapper).updateTaskFailed(eq(55L), org.mockito.ArgumentMatchers.contains("失败 1"));
        ArgumentCaptor<TaskItemDO> captor = ArgumentCaptor.forClass(TaskItemDO.class);
        verify(taskItemMapper, atLeastOnce()).insert(captor.capture());
        assertThat(captor.getAllValues().stream().map(TaskItemDO::getOperateResult))
                .anyMatch(r -> r != null && r.contains("已自动恢复原刊登，新编号 407888777666"));
    }

    @Test
    void rebindDecoupledDoesNotThrowNpeWhenLiveVariationMissingAndLocalQuantityNull() {
        SellerListing decoupled = new SellerListing(
                "407335384809", "Nike Dunk DD1391-100", null, "Active",
                Instant.now(), Instant.now().plusSeconds(86400), "P1D", 0,
                "Shoes", null, "FixedPriceItem", "407200000001", null, null, "HK",
                List.of(new ListingVariation("SKU-LIVE", "8", new BigDecimal("199.00"), 1, 0)));
        when(trading.getItem("407335384809")).thenReturn(decoupled);

        EbayListingDO liveRow = new EbayListingDO();
        liveRow.setSku("SKU-LIVE");
        liveRow.setOfferId("OF-LIVE");
        liveRow.setListingId("407335384809");
        liveRow.setStyleId("DD1391-100");
        liveRow.setRegion("hk");
        liveRow.setStatus("active");
        // Second SKU is missing from live variations and has null local quantity -> previously threw NPE on unboxing.
        EbayListingDO nullQtyRow = new EbayListingDO();
        nullQtyRow.setSku("SKU-NULL-QTY");
        nullQtyRow.setOfferId("OF-NULL-QTY");
        nullQtyRow.setListingId("407335384809");
        nullQtyRow.setStyleId("DD1391-100");
        nullQtyRow.setRegion("hk");
        nullQtyRow.setStatus("active");
        nullQtyRow.setQuantity(null);
        when(listingMapper.selectByListingIds(List.of("407335384809"))).thenReturn(List.of(liveRow, nullQtyRow));

        String groupKey = EbayListingFactory.inventoryGroupKey("DD1391-100",
                cn.ken.shoes.model.ebay.EbayListingRegion.HK);
        when(sell.getInventoryItemGroup(groupKey)).thenReturn(java.util.Optional.of(
                com.alibaba.fastjson.JSON.parseObject("{\"variantSKUs\":[\"SKU-LIVE\",\"SKU-NULL-QTY\"]}")));
        when(sell.getOffer("OF-LIVE")).thenReturn(com.alibaba.fastjson.JSON.parseObject(
                "{\"offerId\":\"OF-LIVE\",\"status\":\"UNPUBLISHED\"}"));
        when(trading.endItems(List.of("407335384809"))).thenReturn(List.of(
                new EbayTradingApiClient.EndItemResult("407335384809", true, false, null)));
        when(sell.publishOfferByInventoryItemGroup(eq(groupKey), any())).thenReturn("407999000111");

        service.runRebindDecoupled(56L, 0, false, List.of("407335384809"), new AtomicBoolean());

        verify(sell).updateInventoryItemQuantity(eq("SKU-LIVE"), eq(1), anyString());
        verify(sell, never()).updateInventoryItemQuantity(eq("SKU-NULL-QTY"), anyInt(), anyString());
        verify(listingMapper).relinkListing("407335384809", "407999000111");
        verify(taskMapper).updateTaskStatus(56L, "success");
    }

    @Test
    void rebindDecoupledRealignsGroupWhenOverwrittenByUnpublishedOldSkus() {
        SellerListing decoupled = new SellerListing(
                "407419351671", "Nike Dunk US Sizes", null, "Active",
                Instant.now(), Instant.now().plusSeconds(86400), "P1D", 0,
                "Shoes", null, "FixedPriceItem", "407200000002", null, null, "HK",
                List.of(
                        new ListingVariation("SKU-US-7", "7", new BigDecimal("210.00"), 1, 0),
                        new ListingVariation("SKU-US-8", "8", new BigDecimal("220.00"), 1, 0)));
        when(trading.getItem("407419351671")).thenReturn(decoupled);

        EbayListingDO us7 = new EbayListingDO();
        us7.setSku("SKU-US-7"); us7.setOfferId("OF-US-7"); us7.setListingId("407419351671");
        us7.setStyleId("DD1391-200"); us7.setRegion("hk"); us7.setStatus("active");
        EbayListingDO us8 = new EbayListingDO();
        us8.setSku("SKU-US-8"); us8.setOfferId("OF-US-8"); us8.setListingId("407419351671");
        us8.setStyleId("DD1391-200"); us8.setRegion("hk"); us8.setStatus("active");
        when(listingMapper.selectByListingIds(List.of("407419351671"))).thenReturn(List.of(us7, us8));

        String groupKey = EbayListingFactory.inventoryGroupKey("DD1391-200",
                cn.ken.shoes.model.ebay.EbayListingRegion.HK);
        // Group was overwritten by ended EU listing SKUs
        when(sell.getInventoryItemGroup(groupKey)).thenReturn(java.util.Optional.of(
                com.alibaba.fastjson.JSON.parseObject("""
                        {"inventoryItemGroupKey":"EBAY_GROUP_DD1391-200_HK",
                         "title":"Nike Dunk US Sizes",
                         "description":"desc",
                         "imageUrls":["https://img.example/1.jpg"],
                         "aspects":{"Brand":["Nike"],"US Shoe Size":["stale"]},
                         "variantSKUs":["SKU-EU-40","SKU-EU-41"],
                         "variesBy":{"specifications":[{"name":"EU Shoe Size","values":["40","41"]}]}}
                        """)));
        when(sell.getOffer("OF-US-7")).thenReturn(com.alibaba.fastjson.JSON.parseObject(
                "{\"offerId\":\"OF-US-7\",\"status\":\"UNPUBLISHED\"}"));
        when(sell.getOffersBySku("SKU-EU-40")).thenReturn(List.of(
                com.alibaba.fastjson.JSON.parseObject("{\"offerId\":\"OF-EU-40\",\"status\":\"UNPUBLISHED\",\"marketplaceId\":\"EBAY_US\"}")));
        when(sell.getOffersBySku("SKU-EU-41")).thenReturn(List.of(
                com.alibaba.fastjson.JSON.parseObject("{\"offerId\":\"OF-EU-41\",\"status\":\"UNPUBLISHED\",\"marketplaceId\":\"EBAY_US\"}")));
        when(sell.getInventoryItem("SKU-US-7")).thenReturn(java.util.Optional.of(
                com.alibaba.fastjson.JSON.parseObject("{\"product\":{\"aspects\":{\"US Shoe Size\":[\"7\"]}}}")));
        when(sell.getInventoryItem("SKU-US-8")).thenReturn(java.util.Optional.of(
                com.alibaba.fastjson.JSON.parseObject("{\"product\":{\"aspects\":{\"US Shoe Size\":[\"8\"]}}}")));
        when(trading.endItems(List.of("407419351671"))).thenReturn(List.of(
                new EbayTradingApiClient.EndItemResult("407419351671", true, false, null)));
        when(sell.publishOfferByInventoryItemGroup(eq(groupKey), any())).thenReturn("407999000222");

        service.runRebindDecoupled(57L, 0, false, List.of("407419351671"), new AtomicBoolean());

        verify(sell).deleteInventoryItemGroup(groupKey);
        ArgumentCaptor<com.alibaba.fastjson.JSONObject> groupCaptor =
                ArgumentCaptor.forClass(com.alibaba.fastjson.JSONObject.class);
        verify(sell).createOrReplaceInventoryItemGroup(eq(groupKey), groupCaptor.capture(), anyString());
        com.alibaba.fastjson.JSONObject rebuilt = groupCaptor.getValue();
        assertThat(rebuilt).doesNotContainKey("inventoryItemGroupKey");
        assertThat(rebuilt.getJSONArray("variantSKUs")).containsExactly("SKU-US-7", "SKU-US-8");
        com.alibaba.fastjson.JSONObject spec = rebuilt.getJSONObject("variesBy")
                .getJSONArray("specifications").getJSONObject(0);
        assertThat(spec.getString("name")).isEqualTo("US Shoe Size");
        assertThat(spec.getJSONArray("values")).containsExactly("7", "8");
        assertThat(rebuilt.getJSONObject("aspects")).doesNotContainKey("US Shoe Size");
        // Removed EU SKUs must not have their policies updated
        verify(sell, never()).updateOfferPriceAndQuantity(eq("OF-EU-40"), any(), any(), any(), any(), any(), org.mockito.ArgumentMatchers.anyBoolean());
        verify(sell, never()).updateOfferPriceAndQuantity(eq("OF-EU-41"), any(), any(), any(), any(), any(), org.mockito.ArgumentMatchers.anyBoolean());
        verify(listingMapper).relinkListing("407419351671", "407999000222");
        verify(taskMapper).updateTaskStatus(57L, "success");
    }

    @Test
    void rebindDecoupledAbortsWithoutEndingWhenOldGroupSkuStillPublished() {
        SellerListing decoupled = new SellerListing(
                "407419351672", "Nike Dunk Conflict", null, "Active",
                Instant.now(), Instant.now().plusSeconds(86400), "P1D", 0,
                "Shoes", null, "FixedPriceItem", "407200000003", null, null, "HK",
                List.of(new ListingVariation("SKU-US-7", "7", new BigDecimal("210.00"), 1, 0)));
        when(trading.getItem("407419351672")).thenReturn(decoupled);

        EbayListingDO us7 = new EbayListingDO();
        us7.setSku("SKU-US-7"); us7.setOfferId("OF-US-7"); us7.setListingId("407419351672");
        us7.setStyleId("DD1391-300"); us7.setRegion("hk"); us7.setStatus("active");
        when(listingMapper.selectByListingIds(List.of("407419351672"))).thenReturn(List.of(us7));

        String groupKey = EbayListingFactory.inventoryGroupKey("DD1391-300",
                cn.ken.shoes.model.ebay.EbayListingRegion.HK);
        when(sell.getInventoryItemGroup(groupKey)).thenReturn(java.util.Optional.of(
                com.alibaba.fastjson.JSON.parseObject("{\"variantSKUs\":[\"SKU-EU-40\"],\"title\":\"T\"}")));
        when(sell.getOffer("OF-US-7")).thenReturn(com.alibaba.fastjson.JSON.parseObject(
                "{\"offerId\":\"OF-US-7\",\"status\":\"UNPUBLISHED\"}"));
        when(sell.getOffersBySku("SKU-EU-40")).thenReturn(List.of(
                com.alibaba.fastjson.JSON.parseObject("{\"offerId\":\"OF-EU-40\",\"status\":\"PUBLISHED\",\"marketplaceId\":\"EBAY_US\"}")));

        service.runRebindDecoupled(58L, 0, false, List.of("407419351672"), new AtomicBoolean());

        verify(sell, never()).deleteInventoryItemGroup(anyString());
        verify(trading, never()).endItems(anyList());
        verify(sell, never()).publishOfferByInventoryItemGroup(anyString(), any());
        verify(taskMapper).updateTaskFailed(eq(58L), org.mockito.ArgumentMatchers.contains("失败 1"));
    }

    @Test
    void rebindDecoupledRepairsCorruptedGroupOn25001AndRetriesPublish() {
        SellerListing decoupled = new SellerListing(
                "407419340632", "Nike Dunk 25001", null, "Active",
                Instant.now(), Instant.now().plusSeconds(86400), "P1D", 0,
                "Shoes", null, "FixedPriceItem", "407200000004", null, null, "HK",
                List.of(new ListingVariation("SKU-1", "9", new BigDecimal("250.00"), 1, 0)));
        when(trading.getItem("407419340632")).thenReturn(decoupled);

        EbayListingDO row = new EbayListingDO();
        row.setSku("SKU-1"); row.setOfferId("OF-1"); row.setListingId("407419340632");
        row.setStyleId("DD1391-400"); row.setRegion("hk"); row.setStatus("active");
        when(listingMapper.selectByListingIds(List.of("407419340632"))).thenReturn(List.of(row));

        String groupKey = EbayListingFactory.inventoryGroupKey("DD1391-400",
                cn.ken.shoes.model.ebay.EbayListingRegion.HK);
        when(sell.getInventoryItemGroup(groupKey)).thenReturn(java.util.Optional.of(
                com.alibaba.fastjson.JSON.parseObject("""
                        {"inventoryItemGroupKey":"EBAY_GROUP_DD1391-400_HK",
                         "title":"Nike Dunk 25001",
                         "variantSKUs":["SKU-1"],
                         "variesBy":{"specifications":[{"name":"US Shoe Size","values":["9"]}]}}
                        """)));
        when(sell.getOffer("OF-1")).thenReturn(com.alibaba.fastjson.JSON.parseObject(
                "{\"offerId\":\"OF-1\",\"status\":\"UNPUBLISHED\"}"));
        when(trading.endItems(List.of("407419340632"))).thenReturn(List.of(
                new EbayTradingApiClient.EndItemResult("407419340632", true, false, null)));
        when(sell.publishOfferByInventoryItemGroup(eq(groupKey), any()))
                .thenThrow(new EbayApiException("eBay API request failed (HTTP 500): 25001: There was a system error."))
                .thenReturn("407999000333");

        service.runRebindDecoupled(59L, 0, false, List.of("407419340632"), new AtomicBoolean());

        verify(sell).deleteInventoryItemGroup(groupKey);
        verify(sell).createOrReplaceInventoryItemGroup(eq(groupKey), any(), anyString());
        verify(listingMapper).relinkListing("407419340632", "407999000333");
        verify(trading, never()).relistFixedPriceItem(anyString());
        verify(taskMapper).updateTaskStatus(59L, "success");
    }

    @Test
    void rejectsEmptyItemIdInput() {
        assertThatThrownBy(() -> EbayListingManageService.normalizeItemIds(List.of(new EbayItemIdExcel())))
                .hasMessageContaining("没有物品编号");
    }
}
