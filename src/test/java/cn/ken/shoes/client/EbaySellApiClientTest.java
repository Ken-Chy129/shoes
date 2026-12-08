package cn.ken.shoes.client;

import cn.ken.shoes.config.EbayProperties;
import cn.ken.shoes.service.EbayOAuthService;
import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class EbaySellApiClientTest {

    private MockWebServer server;
    private EbaySellApiClient client;

    @BeforeEach
    void setUp() throws IOException {
        server = new MockWebServer();
        server.start();
        EbayProperties properties = new EbayProperties();
        properties.setEnvironment("sandbox");
        EbayOAuthService oauthService = mock(EbayOAuthService.class);
        when(oauthService.getValidAccessToken()).thenReturn("access-token");
        OkHttpClient httpClient = new OkHttpClient.Builder()
                .readTimeout(2, TimeUnit.SECONDS)
                .build();
        client = new EbaySellApiClient(
                properties,
                oauthService,
                httpClient,
                server.url("/sell/inventory/v1/").toString(),
                server.url("/sell/account/v1/").toString());
    }

    @AfterEach
    void tearDown() throws IOException {
        server.shutdown();
    }

    @Test
    void bulkUpdatesPriceAndQuantityAndMapsPartialResults() throws Exception {
        server.enqueue(jsonResponse("""
                {"responses":[
                  {"statusCode":200,"sku":"SKU-1","offerId":"offer-1"},
                  {"statusCode":400,"sku":"SKU-2","offerId":"offer-2",
                   "errors":[{"errorId":25713,"message":"This Offer is not available."}]}]}
                """).setResponseCode(207));

        List<EbaySellApiClient.OfferUpdateResult> results = client.bulkUpdatePriceQuantity(List.of(
                new EbaySellApiClient.OfferPriceQuantity("SKU-1", "offer-1",
                        new java.math.BigDecimal("49.32"), "USD", null),
                new EbaySellApiClient.OfferPriceQuantity("SKU-2", "offer-2", null, "USD", 0)));

        RecordedRequest request = server.takeRequest();
        assertThat(request.getMethod()).isEqualTo("POST");
        assertThat(request.getPath()).isEqualTo("/sell/inventory/v1/bulk_update_price_quantity");
        JSONObject body = JSON.parseObject(request.getBody().readUtf8());
        JSONObject first = body.getJSONArray("requests").getJSONObject(0);
        assertThat(first.getString("sku")).isEqualTo("SKU-1");
        JSONObject firstOffer = first.getJSONArray("offers").getJSONObject(0);
        assertThat(firstOffer.getString("offerId")).isEqualTo("offer-1");
        assertThat(firstOffer.getJSONObject("price").getString("value")).isEqualTo("49.32");
        assertThat(firstOffer.getJSONObject("price").getString("currency")).isEqualTo("USD");
        assertThat(firstOffer).doesNotContainKey("availableQuantity");
        JSONObject secondOffer = body.getJSONArray("requests").getJSONObject(1)
                .getJSONArray("offers").getJSONObject(0);
        assertThat(secondOffer).doesNotContainKey("price");
        assertThat(secondOffer.getInteger("availableQuantity")).isZero();

        assertThat(results).hasSize(2);
        assertThat(results.get(0).success()).isTrue();
        assertThat(results.get(1).success()).isFalse();
        assertThat(results.get(1).error()).contains("400").contains("25713");
    }

    @Test
    void bulkUpdateRetriesTransientServerErrorsAndRejectsOversizedBatches() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(500).setBody("{\"errors\":[{\"errorId\":25001}]}"));
        server.enqueue(jsonResponse("""
                {"responses":[{"statusCode":200,"sku":"SKU-1","offerId":"offer-1"}]}"""));

        List<EbaySellApiClient.OfferUpdateResult> results = client.bulkUpdatePriceQuantity(List.of(
                new EbaySellApiClient.OfferPriceQuantity("SKU-1", "offer-1",
                        new java.math.BigDecimal("10"), "USD", null)));

        assertThat(server.getRequestCount()).isEqualTo(2);
        assertThat(results.get(0).success()).isTrue();

        List<EbaySellApiClient.OfferPriceQuantity> tooMany = new java.util.ArrayList<>();
        for (int i = 0; i < 26; i++) {
            tooMany.add(new EbaySellApiClient.OfferPriceQuantity("S" + i, "o" + i, null, "USD", 0));
        }
        assertThatThrownBy(() -> client.bulkUpdatePriceQuantity(tooMany))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void withdrawsAWholeInventoryItemGroupAndRetriesServerErrors() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(500).setBody(
                "{\"errors\":[{\"errorId\":25002,\"message\":\"System error.\"}]}"));
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));

        client.withdrawOfferByInventoryItemGroup("group/1", "EBAY_US");

        assertThat(server.getRequestCount()).isEqualTo(2);
        RecordedRequest request = server.takeRequest();
        assertThat(request.getMethod()).isEqualTo("POST");
        assertThat(request.getPath()).isEqualTo("/sell/inventory/v1/offer/withdraw_by_inventory_item_group");
        JSONObject body = JSON.parseObject(request.getBody().readUtf8());
        assertThat(body.getString("inventoryItemGroupKey")).isEqualTo("group/1");
        assertThat(body.getString("marketplaceId")).isEqualTo("EBAY_US");
    }

    @Test
    void groupWithdrawDoesNotTreatErrorsAsAlreadyWithdrawn() {
        server.enqueue(new MockResponse().setResponseCode(400).setBody(
                "{\"errors\":[{\"errorId\":25002,\"message\":\"A user error has occurred.\"}]}"));

        assertThatThrownBy(() -> client.withdrawOfferByInventoryItemGroup("group/1", "EBAY_US"))
                .isInstanceOf(EbayApiException.class)
                .hasMessageContaining("25002");
    }

    @Test
    void reportsTheErrorIdWhenEbayOmitsTheMessage() {
        server.enqueue(new MockResponse().setResponseCode(400)
                .setBody("{\"errors\":[{\"errorId\":25709}]}"));

        assertThatThrownBy(() -> client.bulkUpdatePriceQuantity(List.of(
                new EbaySellApiClient.OfferPriceQuantity("SKU-1", "offer-1",
                        new java.math.BigDecimal("10"), "USD", null))))
                .hasMessageContaining("HTTP 400")
                .hasMessageContaining("eBay error 25709");
    }

    @Test
    void replacesInventoryItemWithEncodedSkuAndRequiredHeaders() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(204));
        JSONObject payload = JSON.parseObject("""
                {"condition":"NEW","availability":{"shipToLocationAvailability":{"quantity":2}}}
                """);

        client.createOrReplaceInventoryItem("shoe/42 blue", payload, "en-US");

        RecordedRequest request = server.takeRequest();
        assertThat(request.getMethod()).isEqualTo("PUT");
        assertThat(request.getPath()).isEqualTo("/sell/inventory/v1/inventory_item/shoe%2F42%20blue");
        assertThat(request.getHeader("Authorization")).isEqualTo("Bearer access-token");
        assertThat(request.getHeader("Content-Language")).isEqualTo("en-US");
        assertThat(request.getHeader("Content-Type")).startsWith("application/json");
        assertThat(JSON.parseObject(request.getBody().readUtf8()))
                .isEqualTo(payload);
    }

    @Test
    void updatesOnlyInventoryQuantityWhilePreservingTheCompleteItem() throws Exception {
        server.enqueue(jsonResponse("""
                {"sku":"shoe/42 blue","locale":"en_US","condition":"NEW",
                 "product":{"title":"Keep me","aspects":{"Brand":["Nike"]}},
                 "availability":{"shipToLocationAvailability":{"quantity":3}}}
                """));
        server.enqueue(new MockResponse().setResponseCode(204));

        int previousQuantity = client.updateInventoryItemQuantity("shoe/42 blue", 0, "en-US");

        assertThat(previousQuantity).isEqualTo(3);
        RecordedRequest get = server.takeRequest();
        assertThat(get.getMethod()).isEqualTo("GET");
        assertThat(get.getPath()).isEqualTo("/sell/inventory/v1/inventory_item/shoe%2F42%20blue");
        RecordedRequest put = server.takeRequest();
        JSONObject payload = JSON.parseObject(put.getBody().readUtf8());
        assertThat(put.getMethod()).isEqualTo("PUT");
        assertThat(payload).doesNotContainKey("sku");
        assertThat(payload).doesNotContainKey("locale");
        assertThat(payload.getString("condition")).isEqualTo("NEW");
        assertThat(payload.getJSONObject("product").getString("title")).isEqualTo("Keep me");
        assertThat(payload.getJSONObject("availability")
                .getJSONObject("shipToLocationAvailability").getIntValue("quantity")).isZero();
    }

    @Test
    void createsAndPublishesOffer() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(201)
                .setHeader("Content-Type", "application/json")
                .setBody("{\"offerId\":\"offer-123\"}"));
        server.enqueue(new MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("{\"listingId\":\"listing-456\"}"));
        JSONObject offer = JSON.parseObject("""
                {"sku":"sku-1","marketplaceId":"EBAY_US","format":"FIXED_PRICE"}
                """);

        String offerId = client.createOffer(offer, "en-US");
        String listingId = client.publishOffer(offerId);

        assertThat(offerId).isEqualTo("offer-123");
        assertThat(listingId).isEqualTo("listing-456");
        RecordedRequest createRequest = server.takeRequest();
        assertThat(createRequest.getPath()).isEqualTo("/sell/inventory/v1/offer");
        assertThat(createRequest.getHeader("Content-Language")).isEqualTo("en-US");
        RecordedRequest publishRequest = server.takeRequest();
        assertThat(publishRequest.getPath()).isEqualTo("/sell/inventory/v1/offer/offer-123/publish");
        assertThat(publishRequest.getHeader("Content-Type")).startsWith("application/json");
        assertThat(publishRequest.getBodySize()).isZero();
    }

    @Test
    void createsAndPublishesAnInventoryItemGroup() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(204));
        server.enqueue(jsonResponse("{\"listingId\":\"listing-group-456\"}"));
        JSONObject group = JSON.parseObject("""
                {"title":"Test Sneaker","variantSKUs":["sku-9","sku-10"]}
                """);

        client.createOrReplaceInventoryItemGroup("style/1", group, "en-US");
        String listingId = client.publishOfferByInventoryItemGroup("style/1", "EBAY_US");

        assertThat(listingId).isEqualTo("listing-group-456");
        RecordedRequest groupRequest = server.takeRequest();
        assertThat(groupRequest.getMethod()).isEqualTo("PUT");
        assertThat(groupRequest.getPath())
                .isEqualTo("/sell/inventory/v1/inventory_item_group/style%2F1");
        assertThat(groupRequest.getHeader("Content-Language")).isEqualTo("en-US");
        assertThat(JSON.parseObject(groupRequest.getBody().readUtf8())).isEqualTo(group);
        RecordedRequest publishRequest = server.takeRequest();
        assertThat(publishRequest.getMethod()).isEqualTo("POST");
        assertThat(publishRequest.getPath())
                .isEqualTo("/sell/inventory/v1/offer/publish_by_inventory_item_group");
        assertThat(JSON.parseObject(publishRequest.getBody().readUtf8()))
                .containsEntry("inventoryItemGroupKey", "style/1")
                .containsEntry("marketplaceId", "EBAY_US");
    }

    @Test
    void createsLocationAndReadsListingPrerequisites() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(204));
        server.enqueue(jsonResponse("{\"locations\":[{\"merchantLocationKey\":\"sz-main\"}]}"));
        server.enqueue(jsonResponse("{\"fulfillmentPolicies\":[{\"fulfillmentPolicyId\":\"f-1\"}]}"));
        server.enqueue(jsonResponse("{\"paymentPolicies\":[{\"paymentPolicyId\":\"p-1\"}]}"));
        server.enqueue(jsonResponse("{\"returnPolicies\":[{\"returnPolicyId\":\"r-1\"}]}"));

        client.createInventoryLocation("sz/main", new JSONObject().fluentPut("name", "Shenzhen"));
        JSONObject locations = client.getInventoryLocations();
        JSONObject fulfillment = client.getFulfillmentPolicies("EBAY_US");
        JSONObject payment = client.getPaymentPolicies("EBAY_US");
        JSONObject returns = client.getReturnPolicies("EBAY_US");

        assertThat(locations.getJSONArray("locations")).hasSize(1);
        assertThat(fulfillment.getJSONArray("fulfillmentPolicies")).hasSize(1);
        assertThat(payment.getJSONArray("paymentPolicies")).hasSize(1);
        assertThat(returns.getJSONArray("returnPolicies")).hasSize(1);
        assertThat(server.takeRequest().getPath()).isEqualTo("/sell/inventory/v1/location/sz%2Fmain");
        assertThat(server.takeRequest().getPath()).isEqualTo("/sell/inventory/v1/location");
        assertThat(server.takeRequest().getPath())
                .isEqualTo("/sell/account/v1/fulfillment_policy?marketplace_id=EBAY_US");
        assertThat(server.takeRequest().getPath())
                .isEqualTo("/sell/account/v1/payment_policy?marketplace_id=EBAY_US");
        assertThat(server.takeRequest().getPath())
                .isEqualTo("/sell/account/v1/return_policy?marketplace_id=EBAY_US");
    }

    @Test
    void readsEveryInventoryItemSkuAcrossPages() throws Exception {
        server.enqueue(jsonResponse(
                "{\"inventoryItems\":[{\"sku\":\"SKU-1\"}],\"total\":2}"));
        server.enqueue(jsonResponse(
                "{\"inventoryItems\":[{\"sku\":\"SKU-2\"}],\"total\":2}"));

        assertThat(client.getInventoryItemSkus()).containsExactly("SKU-1", "SKU-2");

        assertThat(server.takeRequest().getPath())
                .isEqualTo("/sell/inventory/v1/inventory_item?limit=100&offset=0");
        assertThat(server.takeRequest().getPath())
                .isEqualTo("/sell/inventory/v1/inventory_item?limit=100&offset=1");
    }

    @Test
    void withdrawsAnOfferToEndTheListing() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(204));

        assertThat(client.withdrawOffer("offer-1")).isTrue();

        RecordedRequest request = server.takeRequest();
        assertThat(request.getMethod()).isEqualTo("POST");
        assertThat(request.getPath())
                .isEqualTo("/sell/inventory/v1/offer/offer-1/withdraw");
    }

    @Test
    void reportsAnAlreadyEndedOfferAsNotWithdrawnInsteadOfFailing() {
        server.enqueue(jsonResponse(
                "{\"errors\":[{\"errorId\":25002,\"message\":\"offer is not published\"}]}")
                .setResponseCode(400));

        assertThat(client.withdrawOffer("offer-1")).isFalse();
    }

    @Test
    void propagatesUnexpectedWithdrawFailures() {
        server.enqueue(jsonResponse(
                "{\"errors\":[{\"errorId\":25001,\"message\":\"system error\"}]}")
                .setResponseCode(500));

        assertThatThrownBy(() -> client.withdrawOffer("offer-1"))
                .isInstanceOf(EbayApiException.class);
    }

    @Test
    void retriesReadOnlyRequestsOnTransientServerErrors() {
        server.enqueue(jsonResponse(
                "{\"errors\":[{\"errorId\":25001,\"message\":\"system error\"}]}")
                .setResponseCode(500));
        server.enqueue(jsonResponse("""
                {"offers":[{"offerId":"offer-1","sku":"SKU-1"}],"total":1}
                """));

        assertThat(client.getOffersBySku("SKU-1"))
                .extracting(offer -> offer.getString("offerId"))
                .containsExactly("offer-1");
        assertThat(server.getRequestCount()).isEqualTo(2);
    }

    @Test
    void doesNotRetryWritesOnServerErrors() {
        server.enqueue(jsonResponse(
                "{\"errors\":[{\"errorId\":25001,\"message\":\"system error\"}]}")
                .setResponseCode(500));

        assertThatThrownBy(() -> client.publishOffer("offer-1"))
                .isInstanceOf(EbayApiException.class)
                .hasMessageContaining("HTTP 500");
        assertThat(server.getRequestCount()).isEqualTo(1);
    }

    @Test
    void readsActiveOffersBySkuAndUpdatesAnOffer() throws Exception {
        server.enqueue(jsonResponse("""
                {"offers":[{"offerId":"offer-1","sku":"SKU-1",
                  "listing":{"listingStatus":"ACTIVE"}}],"total":1}
                """));
        server.enqueue(jsonResponse("""
                {"offers":[{"offerId":"offer-2","sku":"SKU-2",
                  "listing":{"listingStatus":"ENDED"}}],"total":1}
                """));
        server.enqueue(new MockResponse().setResponseCode(204));

        assertThat(client.getActiveOffersBySkus(List.of("SKU-1", "SKU-2")))
                .extracting(o -> o.getString("offerId"))
                .containsExactly("offer-1");
        JSONObject payload = JSON.parseObject("""
                {"sku":"SKU-1","availableQuantity":0,"pricingSummary":{"price":{"currency":"USD","value":"10.00"}}}
                """);
        client.updateOffer("offer-1", payload, "en-US");

        assertThat(server.takeRequest().getPath())
                .isEqualTo("/sell/inventory/v1/offer?sku=SKU-1&limit=200&offset=0");
        assertThat(server.takeRequest().getPath())
                .isEqualTo("/sell/inventory/v1/offer?sku=SKU-2&limit=200&offset=0");
        RecordedRequest update = server.takeRequest();
        assertThat(update.getMethod()).isEqualTo("PUT");
        assertThat(update.getPath()).isEqualTo("/sell/inventory/v1/offer/offer-1");
        assertThat(JSON.parseObject(update.getBody().readUtf8())).isEqualTo(payload);
    }

    @Test
    void treatsAPublishedOfferWithoutListingDetailAsActive() {
        assertThat(client.isActiveOffer(JSON.parseObject(
                "{\"offerId\":\"offer-1\",\"status\":\"PUBLISHED\"}"))).isTrue();
        assertThat(client.isActiveOffer(JSON.parseObject(
                "{\"offerId\":\"offer-2\",\"status\":\"UNPUBLISHED\"}"))).isFalse();
        assertThat(client.isActiveOffer(JSON.parseObject("""
                {"offerId":"offer-3","status":"PUBLISHED",
                 "listing":{"listingStatus":"OUT_OF_STOCK"}}
                """))).isTrue();
    }

    @Test
    void readsAllOffersForOneSkuWithPagination() throws Exception {
        server.enqueue(jsonResponse("{\"offers\":[{\"offerId\":\"offer-1\",\"sku\":\"SKU/1\"}],\"total\":2}"));
        server.enqueue(jsonResponse("{\"offers\":[{\"offerId\":\"offer-2\",\"sku\":\"SKU/1\"}],\"total\":2}"));

        assertThat(client.getOffersBySku("SKU/1"))
                .extracting(offer -> offer.getString("offerId"))
                .containsExactly("offer-1", "offer-2");

        assertThat(server.takeRequest().getPath())
                .isEqualTo("/sell/inventory/v1/offer?sku=SKU%2F1&limit=200&offset=0");
        assertThat(server.takeRequest().getPath())
                .isEqualTo("/sell/inventory/v1/offer?sku=SKU%2F1&limit=200&offset=1");
    }

    @Test
    void treatsEbayOfferUnavailableAsNoOfferForSkuLookup() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(404)
                .setHeader("Content-Type", "application/json")
                .setBody("""
                        {"errors":[{"errorId":25713,"message":"This Offer is not available."}]}
                        """));

        assertThat(client.getOffersBySku("NEW-SKU")).isEmpty();

        assertThat(server.takeRequest().getPath())
                .isEqualTo("/sell/inventory/v1/offer?sku=NEW-SKU&limit=200&offset=0");
    }

    @Test
    void doesNotHideOtherNotFoundErrorsDuringSkuLookup() {
        server.enqueue(new MockResponse().setResponseCode(404)
                .setHeader("Content-Type", "application/json")
                .setBody("""
                        {"errors":[{"errorId":25710,"message":"Inventory item not found"}]}
                        """));

        assertThatThrownBy(() -> client.getOffersBySku("BROKEN-SKU"))
                .isInstanceOf(EbayApiException.class)
                .hasMessageContaining("25710");
    }

    @Test
    void readsInventoryItemGroupAndTreatsNotFoundAsMissing() throws Exception {
        server.enqueue(jsonResponse("""
                {"title":"Test Sneaker","variantSKUs":["sku-9","sku-10"]}
                """));
        server.enqueue(new MockResponse().setResponseCode(404));

        assertThat(client.getInventoryItemGroup("style/1"))
                .get()
                .extracting(group -> group.getString("title"))
                .isEqualTo("Test Sneaker");
        assertThat(client.getInventoryItemGroup("missing/style")).isEmpty();

        assertThat(server.takeRequest().getPath())
                .isEqualTo("/sell/inventory/v1/inventory_item_group/style%2F1");
        assertThat(server.takeRequest().getPath())
                .isEqualTo("/sell/inventory/v1/inventory_item_group/missing%2Fstyle");
    }

    @Test
    void rejectsUnsuccessfulOrMalformedProviderResponsesWithoutLeakingSecrets() {
        server.enqueue(new MockResponse().setResponseCode(400)
                .setHeader("Content-Type", "application/json")
                .setBody("{\"errors\":[{\"errorId\":25002,\"message\":\"bad request access-token\"}]}"));

        assertThatThrownBy(() -> client.createOffer(new JSONObject(), "en-US"))
                .isInstanceOf(EbayApiException.class)
                .hasMessageContaining("HTTP 400")
                .hasMessageNotContaining("access-token")
                .hasMessageNotContaining("bad request");

        server.enqueue(jsonResponse("{}"));
        assertThatThrownBy(() -> client.publishOffer("offer-without-listing"))
                .isInstanceOf(EbayApiException.class)
                .hasMessageContaining("missing listingId");
    }

    @Test
    void includesSafeEbayErrorDetailsInFailures() {
        server.enqueue(new MockResponse().setResponseCode(404)
                .setHeader("Content-Type", "application/json")
                .setBody("""
                        {"errors":[{"errorId":25710,"message":"Inventory item not found",
                        "longMessage":"No inventory item exists for the supplied SKU."}]}
                        """));

        assertThatThrownBy(() -> client.createOffer(new JSONObject(), "en-US"))
                .isInstanceOf(EbayApiException.class)
                .hasMessageContaining("HTTP 404")
                .hasMessageContaining("25710")
                .hasMessageContaining("No inventory item exists for the supplied SKU");
    }

    @Test
    void bulkUpdateCanAlsoSyncShipToLocationAvailability() throws Exception {
        server.enqueue(jsonResponse("{\"responses\":[{\"statusCode\":200,\"sku\":\"SKU-1\",\"offerId\":\"offer-1\"}]}"));

        List<EbaySellApiClient.OfferUpdateResult> results = client.bulkUpdatePriceQuantity(List.of(
                new EbaySellApiClient.OfferPriceQuantity("SKU-1", "offer-1", null, "USD", 1, true)));

        RecordedRequest request = server.takeRequest();
        JSONObject item = JSON.parseObject(request.getBody().readUtf8()).getJSONArray("requests").getJSONObject(0);
        assertThat(item.getJSONObject("shipToLocationAvailability").getInteger("quantity")).isEqualTo(1);
        assertThat(item.getJSONArray("offers").getJSONObject(0).getInteger("availableQuantity")).isEqualTo(1);
        assertThat(results.get(0).success()).isTrue();
    }

    @Test
    void updatesOfferQuantityPreservingPoliciesAndStrippingReadOnlyFields() throws Exception {
        server.enqueue(jsonResponse("""
                {"offerId":"offer-1","sku":"SKU-1","marketplaceId":"EBAY_US","format":"FIXED_PRICE",
                 "status":"UNPUBLISHED","availableQuantity":0,"categoryId":"15709",
                 "pricingSummary":{"price":{"value":"120.00","currency":"USD"}},
                 "listing":{"listingId":"old-1","listingStatus":"ENDED"}}
                """));
        server.enqueue(new MockResponse().setResponseCode(204));

        client.updateOfferQuantity("offer-1", 1, "en-US");

        RecordedRequest get = server.takeRequest();
        assertThat(get.getMethod()).isEqualTo("GET");
        assertThat(get.getPath()).isEqualTo("/sell/inventory/v1/offer/offer-1");
        RecordedRequest put = server.takeRequest();
        assertThat(put.getMethod()).isEqualTo("PUT");
        assertThat(put.getPath()).isEqualTo("/sell/inventory/v1/offer/offer-1");
        JSONObject body = JSON.parseObject(put.getBody().readUtf8());
        assertThat(body.getInteger("availableQuantity")).isEqualTo(1);
        assertThat(body.getString("categoryId")).isEqualTo("15709");
        assertThat(body).doesNotContainKeys("offerId", "status", "listing");
    }

    @Test
    void updatesOfferPriceAndQuantityAndSkipsPutWhenUnchanged() throws Exception {
        server.enqueue(jsonResponse("""
                {"offerId":"offer-1","sku":"SKU-1","marketplaceId":"EBAY_US","format":"FIXED_PRICE",
                 "status":"UNPUBLISHED","availableQuantity":0,"categoryId":"15709",
                 "pricingSummary":{"price":{"value":"120.00","currency":"USD"}},
                 "listing":{"listingId":"old-1","listingStatus":"ENDED"}}
                """));
        server.enqueue(new MockResponse().setResponseCode(204));

        client.updateOfferPriceAndQuantity("offer-1", new BigDecimal("185.5"), "USD", 2, "en-US");

        server.takeRequest(); // GET
        RecordedRequest put = server.takeRequest();
        assertThat(put.getMethod()).isEqualTo("PUT");
        JSONObject body = JSON.parseObject(put.getBody().readUtf8());
        assertThat(body.getInteger("availableQuantity")).isEqualTo(2);
        assertThat(body.getJSONObject("pricingSummary").getJSONObject("price").getString("value")).isEqualTo("185.50");
        assertThat(body.getJSONObject("pricingSummary").getJSONObject("price").getString("currency")).isEqualTo("USD");
        assertThat(body).doesNotContainKeys("offerId", "status", "listing");

        // Second call with identical price & quantity should only GET and skip PUT.
        server.enqueue(jsonResponse("""
                {"offerId":"offer-1","sku":"SKU-1","status":"UNPUBLISHED","availableQuantity":2,
                 "pricingSummary":{"price":{"value":"185.50","currency":"USD"}}}
                """));
        int before = server.getRequestCount();
        client.updateOfferPriceAndQuantity("offer-1", new BigDecimal("185.50"), "USD", 2, "en-US");
        assertThat(server.getRequestCount() - before).isEqualTo(1);
    }

    @Test
    void backfillsMissingPoliciesAndForceOverwritesWhenRequested() throws Exception {
        // Price & quantity already match, but listingPolicies is missing IDs -> must PUT to backfill.
        server.enqueue(jsonResponse("""
                {"offerId":"offer-9","sku":"SKU-9","marketplaceId":"EBAY_US","format":"FIXED_PRICE",
                 "status":"UNPUBLISHED","availableQuantity":1,"categoryId":"15709",
                 "merchantLocationKey":"hong_kong_mong_kok",
                 "listingPolicies":{"eBayPlusIfEligible":false},
                 "pricingSummary":{"price":{"value":"921.65","currency":"USD"}}}
                """));
        server.enqueue(new MockResponse().setResponseCode(204));

        EbayProperties.ListingSettings defaults = new EbayProperties.ListingSettings(
                "hong_kong_mong_kok", "260724625010", "260724811010", "260724808010");
        client.updateOfferPriceAndQuantity("offer-9", new BigDecimal("921.65"), "USD", 1, "en-US", defaults, false);

        server.takeRequest(); // GET
        RecordedRequest put = server.takeRequest();
        assertThat(put.getMethod()).isEqualTo("PUT");
        JSONObject body = JSON.parseObject(put.getBody().readUtf8());
        JSONObject pol = body.getJSONObject("listingPolicies");
        assertThat(pol.getString("fulfillmentPolicyId")).isEqualTo("260724625010");
        assertThat(pol.getString("paymentPolicyId")).isEqualTo("260724811010");
        assertThat(pol.getString("returnPolicyId")).isEqualTo("260724808010");
        assertThat(pol.getBoolean("eBayPlusIfEligible")).isFalse();

        // When non-blank policies already exist and forceOverwrite=false -> skip PUT.
        server.enqueue(jsonResponse("""
                {"offerId":"offer-9","sku":"SKU-9","status":"UNPUBLISHED","availableQuantity":1,
                 "merchantLocationKey":"hong_kong_mong_kok",
                 "listingPolicies":{"fulfillmentPolicyId":"OLD_POLICY","paymentPolicyId":"260724811010","returnPolicyId":"260724808010"},
                 "pricingSummary":{"price":{"value":"921.65","currency":"USD"}}}
                """));
        int before = server.getRequestCount();
        client.updateOfferPriceAndQuantity("offer-9", new BigDecimal("921.65"), "USD", 1, "en-US", defaults, false);
        assertThat(server.getRequestCount() - before).isEqualTo(1);
        server.takeRequest(); // drain skipped GET

        // When forceOverwrite=true -> overwrite OLD_POLICY with current default.
        server.enqueue(jsonResponse("""
                {"offerId":"offer-9","sku":"SKU-9","status":"UNPUBLISHED","availableQuantity":1,
                 "merchantLocationKey":"hong_kong_mong_kok",
                 "listingPolicies":{"fulfillmentPolicyId":"OLD_POLICY","paymentPolicyId":"260724811010","returnPolicyId":"260724808010"},
                 "pricingSummary":{"price":{"value":"921.65","currency":"USD"}}}
                """));
        server.enqueue(new MockResponse().setResponseCode(204));
        client.updateOfferPriceAndQuantity("offer-9", null, null, null, "en-US", defaults, true);
        server.takeRequest(); // GET
        RecordedRequest putForce = server.takeRequest();
        assertThat(putForce.getMethod()).isEqualTo("PUT");
        assertThat(JSON.parseObject(putForce.getBody().readUtf8())
                .getJSONObject("listingPolicies").getString("fulfillmentPolicyId")).isEqualTo("260724625010");
    }

    @Test
    void updatesInventoryQuantitySanitizingInvalidZeroWeightPackageInfo() throws Exception {
        // Case 1: weight.value=0.0 and no dimensions/packageType -> omit packageWeightAndSize completely.
        server.enqueue(jsonResponse("""
                {"sku":"SKU-ZERO-W","condition":"NEW",
                 "packageWeightAndSize":{"weight":{"value":0.0,"unit":"POUND"},"shippingIrregular":false},
                 "product":{"title":"Shoe","aspects":{"Brand":["Nike"]}},
                 "availability":{"shipToLocationAvailability":{"quantity":1}}}
                """));
        server.enqueue(new MockResponse().setResponseCode(204));

        client.updateInventoryItemQuantity("SKU-ZERO-W", 2, "en-US");

        server.takeRequest(); // GET
        RecordedRequest put1 = server.takeRequest();
        JSONObject payload1 = JSON.parseObject(put1.getBody().readUtf8());
        assertThat(payload1).doesNotContainKey("packageWeightAndSize");
        assertThat(payload1.getJSONObject("availability")
                .getJSONObject("shipToLocationAvailability").getIntValue("quantity")).isEqualTo(2);

        // Case 2: weight.value=0.0 with packageType -> strip weight only, keep packageType.
        server.enqueue(jsonResponse("""
                {"sku":"SKU-BOX-W","condition":"NEW",
                 "packageWeightAndSize":{"weight":{"value":0.0,"unit":"POUND"},"packageType":"MAILING_BOX"},
                 "product":{"title":"Shoe"},
                 "availability":{"shipToLocationAvailability":{"quantity":1}}}
                """));
        server.enqueue(new MockResponse().setResponseCode(204));

        client.updateInventoryItemQuantity("SKU-BOX-W", 1, "en-US");

        server.takeRequest(); // GET
        RecordedRequest put2 = server.takeRequest();
        JSONObject payload2 = JSON.parseObject(put2.getBody().readUtf8());
        JSONObject pkg2 = payload2.getJSONObject("packageWeightAndSize");
        assertThat(pkg2).isNotNull();
        assertThat(pkg2).doesNotContainKey("weight");
        assertThat(pkg2.getString("packageType")).isEqualTo("MAILING_BOX");

        // Case 3: positive weight -> preserved.
        server.enqueue(jsonResponse("""
                {"sku":"SKU-OK-W","condition":"NEW",
                 "packageWeightAndSize":{"weight":{"value":2.5,"unit":"POUND"}},
                 "product":{"title":"Shoe"},
                 "availability":{"shipToLocationAvailability":{"quantity":1}}}
                """));
        server.enqueue(new MockResponse().setResponseCode(204));

        client.updateInventoryItemQuantity("SKU-OK-W", 1, "en-US");

        server.takeRequest(); // GET
        RecordedRequest put3 = server.takeRequest();
        JSONObject payload3 = JSON.parseObject(put3.getBody().readUtf8());
        assertThat(payload3.getJSONObject("packageWeightAndSize")
                .getJSONObject("weight").getBigDecimal("value")).isEqualByComparingTo("2.5");
    }

    private MockResponse jsonResponse(String body) {
        return new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(body);
    }
}
