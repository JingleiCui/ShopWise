package com.shopwise;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import java.net.InetSocketAddress;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import com.sun.net.httpserver.HttpServer;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties={
    "SHOPWISE_SANDBOX_BUYER_PASSWORD=fixture-only-buyer-918",
    "SHOPWISE_SANDBOX_STAFF_PASSWORD=fixture-only-staff-832",
    "SHOPIFY_PILOT_SHOP=sandbox-check.myshopify.com",
    "SHOPIFY_WEBHOOK_SECRET=fixture-webhook-secret-19",
    "SHOPIFY_STOREFRONT_TOKEN=fixture-storefront-token",
    "SHOPIFY_CART_ENCRYPTION_KEY=fixture-only-encryption-key-32-characters",
    "SHOPIFY_CUSTOMER_CLIENT_ID=fixture-client",
    "SHOPIFY_CUSTOMER_AUTHORIZE_URL=https://example.com/auth",
    "SHOPIFY_CUSTOMER_TOKEN_URL=https://example.com/token",
    "SHOPIFY_CUSTOMER_GRAPHQL_URL=https://example.com/graph",
    "SHOPIFY_CUSTOMER_REDIRECT_URL=https://example.com/api/v1/merchant/binding/callback"
})
@ActiveProfiles("sandbox")
@EnabledIfEnvironmentVariable(named="SHOPWISE_DB_TESTS",matches="true")
class SandboxBindingTest {
    private static HttpServer catalogAgent;
    private static final AtomicInteger catalogTurns = new AtomicInteger();
    private static final AtomicReference<String> catalogThread = new AtomicReference<>();

    @DynamicPropertySource
    static void discoveryFixture(DynamicPropertyRegistry registry) throws Exception {
        catalogAgent = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        catalogAgent.createContext("/discovery/turn", request -> {
            try (request) {
                String body = new String(request.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                if (!body.contains("查耳机") || body.contains("PARCEL") || body.contains("99038")) {
                    request.sendResponseHeaders(400, -1);
                    return;
                }
                var thread = new ObjectMapper().readTree(body).path("threadId").asString();
                String existing = catalogThread.getAndSet(thread);
                if (existing != null && !existing.equals(thread)) {
                    request.sendResponseHeaders(409, -1);
                    return;
                }
                catalogTurns.incrementAndGet();
                byte[] result = """
                    {"text":"目录查询结果","filters":{},"offers":[{"provider":"shopify","title":"Fixture headphones"}]}
                    """.getBytes(StandardCharsets.UTF_8);
                request.sendResponseHeaders(200, result.length);
                request.getResponseBody().write(result);
            }
        });
        catalogAgent.start();
        registry.add("AGENT_URL", () -> "http://127.0.0.1:" + catalogAgent.getAddress().getPort());
    }

    @AfterAll static void closeCatalogFixture() {
        if (catalogAgent != null) catalogAgent.stop(0);
    }

    @LocalServerPort int port;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate db;
    @Autowired ShopifyOrderInbox inbox;
    @Autowired ShopifyBuyerBinding binding;
    @Autowired MerchantCheckout checkout;
    private final HttpClient http=HttpClient.newHttpClient();

    @Test void jdbcLoginStartsBoundOAuthFlowWithoutUsingDemoAccounts() throws Exception {
        var first=send("/api/csrf",null,null,null);
        String cookie=cookie(first);
        String csrf=json.readTree(first.body()).path("token").asString();
        var login=send("/api/login",cookie,csrf,Map.of("username","sandbox-buyer","password","fixture-only-buyer-918"));
        assertEquals(200,login.statusCode());
        assertNotEquals(cookie,cookie(login));
        cookie=cookie(login);
        csrf=json.readTree(send("/api/csrf",cookie,null,null).body()).path("token").asString();
        var start=send("/api/v1/merchant/binding/start",cookie,csrf,Map.of());
        assertEquals(200,start.statusCode());
        assertTrue(start.body().contains("code_challenge_method=S256"));
        assertTrue(db.queryForObject("select count(*) from merchant_binding_flow where buyer='sandbox-buyer'",Integer.class)>0);
        assertEquals(400,send("/api/v1/merchant/binding/callback?state=invalid&code=test",cookie,null,null).statusCode());
        assertEquals(403,send("/api/v1/merchant/staff/returns",cookie,null,null).statusCode());
        var demo=send("/api/login",cookie,csrf,Map.of("username","buyer","password","ShopWise123!"));
        assertEquals(401,demo.statusCode());
    }

    @Test void assistantReadsOnlyBoundOrdersFromSignedEventsAndStopsAfterUnbind() throws Exception {
        var csrfResponse = send("/api/csrf", null, null, null);
        String cookie = cookie(csrfResponse);
        String csrf = json.readTree(csrfResponse.body()).path("token").asString();
        String path = "/api/v1/assistant/turn";
        assertTrue(send(path, cookie, csrf, Map.of("message", "查耳机")).body().contains("Fixture headphones"));
        var anonymous = send(path, cookie, csrf, Map.of("message", "查我的订单"));
        assertEquals(200, anonymous.statusCode());
        assertTrue(anonymous.body().contains("\"serviceAction\":\"login\""));
        assertEquals("no-store", anonymous.headers().firstValue("Cache-Control").orElseThrow());

        cookie = cookie(send("/api/login", cookie, csrf,
            Map.of("username", "sandbox-buyer", "password", "fixture-only-buyer-918")));
        csrf = json.readTree(send("/api/csrf", cookie, null, null).body()).path("token").asString();
        assertTrue(send(path, cookie, csrf, Map.of("message", "查物流")).body().contains("\"serviceAction\":\"bind\""));

        String shop = "sandbox-check.myshopify.com";
        String customer = "gid://shopify/Customer/99038";
        String order = "gid://shopify/Order/99038";
        String olderOrder = "gid://shopify/Order/99037";
        String foreignOrder = "gid://shopify/Order/99039";
        UUID sale = UUID.randomUUID();
        try {
            db.update("insert into merchant_binding(shop,buyer,customer_gid) values (?,?,?)", shop, "sandbox-buyer", customer);
            webhook(shop, 99038, 99038, "PARCEL-OWN");
            webhook(shop, 99039, 99039, "PARCEL-PRIVATE");
            webhook(shop, 99037, 99038, "PARCEL-OLDER");
            inbox.project();
            db.update("""
                insert into merchant_return(id,shop,order_gid,buyer,line_gid,quantity,reason,status)
                values (?,?,?,'sandbox-buyer','gid://shopify/LineItem/1',1,'fixture-private-note','APPROVED')
                """, sale, shop, order);
            var lookup = send(path, cookie, csrf, Map.of("message", "查最近订单"));
            assertTrue(lookup.body().contains("#99038"));
            assertTrue(lookup.body().contains("已发货"));
            assertFalse(lookup.body().contains("PARCEL-PRIVATE"));
            assertFalse(lookup.body().contains("@example.com"));
            var choices = send(path, cookie, csrf, Map.of("message", "查我的订单"));
            assertTrue(choices.body().contains("请选择一笔订单"));
            assertTrue(choices.body().contains("#99037"));
            assertFalse(choices.body().contains("#99039"));
            assertEquals(1, catalogTurns.get());
            var catalog = send(path, cookie, csrf, Map.of("message", "查耳机"));
            assertTrue(catalog.body().contains("Fixture headphones"));
            var foreign = send(path, cookie, csrf, Map.of("message", "查订单 #99039"));
            assertTrue(foreign.body().contains("未找到可查询"));
            assertFalse(foreign.body().contains("PARCEL-PRIVATE"));
            var tracking = send(path, cookie, csrf, Map.of("message", "那它的物流呢"));
            assertTrue(tracking.body().contains("PARCEL-OWN"));
            assertTrue(tracking.body().contains("PARCEL-OWN-SECOND"));
            var returns = send(path, cookie, csrf, Map.of("message", "售后进度怎么样"));
            assertTrue(returns.body().contains(sale.toString()));
            assertTrue(returns.body().contains("已批准"));
            assertFalse(returns.body().contains("fixture-private-note"));
            assertEquals(2, catalogTurns.get());

            db.update("delete from merchant_binding where shop=? and buyer='sandbox-buyer'", shop);
            var revoked = send(path, cookie, csrf, Map.of("message", "查物流"));
            assertTrue(revoked.body().contains("\"serviceAction\":\"bind\""));
            assertFalse(revoked.body().contains("PARCEL-OWN"));
        } finally {
            db.update("delete from merchant_return where id=?", sale);
            db.update("delete from merchant_binding where shop=? and buyer='sandbox-buyer'", shop);
            db.update("delete from shopify_inbox where shop=? and order_gid in (?,?,?)", shop, order, olderOrder, foreignOrder);
            db.update("delete from merchant_orders where shop=? and order_gid in (?,?,?)", shop, order, olderOrder, foreignOrder);
        }
    }

    private void webhook(String shop, int order, int customer, String tracking) throws Exception {
        String body = """
            {"admin_graphql_api_id":"gid://shopify/Order/%d","name":"#%d","financial_status":"paid",
            "fulfillment_status":"fulfilled","updated_at":"2026-11-29T00:00:00Z","created_at":"2026-11-%dT00:00:00Z",
            "customer":{"admin_graphql_api_id":"gid://shopify/Customer/%d","email":"private@example.com"},
            "fulfillments":[{"status":"success","tracking_company":"Fixture Carrier","tracking_number":"%s",
            "tracking_numbers":["%s","%s-SECOND"]}]}
            """.formatted(order, order, order - 99010, customer, tracking, tracking, tracking);
        signedWebhook(shop,"orders/updated",body);
    }

    @Test void approvedPartnerCatalogReturnsOnlyPublishedVariantsWithScopedSupport() throws Exception {
        var storefront = mock(HttpClient.class);
        var original = ReflectionTestUtils.getField(checkout,"http");
        ReflectionTestUtils.setField(checkout, "http", storefront);
        try {
            when(storefront.<String>send(any(HttpRequest.class),any())).thenAnswer(call -> {
                HttpRequest request = call.getArgument(0);
                assertEquals("sandbox-check.myshopify.com", request.uri().getHost());
                assertEquals("fixture-storefront-token", request.headers().firstValue("Shopify-Storefront-Private-Token").orElseThrow());
                return response("""
                    {"data":{"search":{"nodes":[
                      {"id":"gid://shopify/Product/11","title":"台灯",
                       "onlineStoreUrl":"https://example.com/products/lamp?campaign=summer",
                       "variants":{"nodes":[{"id":"gid://shopify/ProductVariant/71","title":"蓝色",
                         "availableForSale":true,"barcode":"4006381333931","price":{"amount":"229.00","currencyCode":"CNY"},
                         "selectedOptions":[{"name":"Color","value":"Blue"}]}]}},
                      {"id":"gid://shopify/Product/12","title":"未发布",
                       "variants":{"nodes":[{"id":"gid://shopify/ProductVariant/72"}]}}
                    ]}}}
                    """);
            });
            var result = send("/api/v1/discovery?q=desk%20lamp&budget=300",null,null,null);
            assertEquals(200,result.statusCode(),result.body());
            var sources = json.readTree(result.body()).path("sources");
            var source = sources.valueStream()
                .filter(item -> item.path("provider").asString().equals("merchant-sandbox-check.myshopify.com"))
                .findFirst().orElseThrow();
            assertEquals(1,source.path("offers").size(),result.body());
            var offer = source.path("offers").get(0);
            assertEquals("sandbox-check.myshopify.com",offer.path("merchantShop").asString());
            assertEquals("blue",offer.path("attributes").path("color").asString());
            assertEquals("https://example.com/products/lamp?campaign=summer&variant=71",offer.path("url").asString());
            assertFalse(result.body().contains("fixture-storefront-token"));
        } finally {
            ReflectionTestUtils.setField(checkout,"http",original);
        }
    }

    @Test void sandboxHostedCheckoutAndRefundAreVisibleInTheAssistant() throws Exception {
        String shop = "sandbox-check.myshopify.com";
        String order = "gid://shopify/Order/99100";
        String customer = "gid://shopify/Customer/99100";
        String refund = "gid://shopify/Refund/99101";
        UUID checkoutId = UUID.randomUUID(), returnId = UUID.randomUUID(), ticketId = UUID.randomUUID();
        var oauth = mock(HttpClient.class);
        var storefront = mock(HttpClient.class);
        var originalOAuth = ReflectionTestUtils.getField(binding,"http");
        var originalStorefront = ReflectionTestUtils.getField(checkout,"http");
        ReflectionTestUtils.setField(binding,"http",oauth);
        ReflectionTestUtils.setField(checkout,"http",storefront);
        String cart = """
            {"id":"gid://shopify/Cart/fixture","checkoutUrl":"https://sandbox-check.myshopify.com/checkouts/fixture",
             "cost":{"totalAmount":{"amount":"19.90","currencyCode":"USD"}},
             "lines":{"nodes":[{"quantity":1,"merchandise":{"id":"gid://shopify/ProductVariant/71","availableForSale":true}}]}}
            """;
        when(oauth.<String>send(any(HttpRequest.class),any())).thenAnswer(call -> {
            HttpRequest request = call.getArgument(0);
            if (request.uri().getPath().equals("/token")) return response("{\"access_token\":\"fixture-customer-token\"}");
            assertEquals("fixture-customer-token",request.headers().firstValue("Authorization").orElseThrow());
            return response("{\"data\":{\"customer\":{\"id\":\"" + customer + "\"}}}");
        });
        var createCart = response("{\"data\":{\"cartCreate\":{\"userErrors\":[],\"cart\":" + cart + "}}}");
        var readCart = response("{\"data\":{\"cart\":" + cart + "}}");
        when(storefront.<String>send(any(HttpRequest.class),any())).thenReturn(createCart,readCart);
        try {
            var buyer = loginAs("sandbox-buyer","fixture-only-buyer-918");
            var staff = loginAs("sandbox-staff","fixture-only-staff-832");
            String buyerCookie = buyer.get("cookie"), buyerCsrf = buyer.get("csrf");
            var start = send("/api/v1/merchant/binding/start?resume=assistant",buyerCookie,buyerCsrf,Map.of());
            assertEquals(200,start.statusCode());
            var authorization = URI.create(json.readTree(start.body()).path("authorizationUrl").asString());
            var state = java.util.regex.Pattern.compile("(?:^|&)state=([A-Za-z0-9_-]+)").matcher(authorization.getRawQuery());
            assertTrue(state.find());
            String callback = "/api/v1/merchant/binding/callback?code=fixture&state=" + state.group(1);
            var bound = send(callback,buyerCookie,null,null);
            assertEquals(303,bound.statusCode());
            assertEquals("/#/discover?assistant=1", bound.headers().firstValue("Location").orElseThrow());
            assertEquals(400,send(callback,buyerCookie,null,null).statusCode());

            var quote = send("/api/v1/merchant/checkout",buyerCookie,buyerCsrf,Map.of(
                "requestId",checkoutId,"items",java.util.List.of(Map.of("variantId","gid://shopify/ProductVariant/71","quantity",1))));
            assertEquals(200,quote.statusCode(),quote.body());
            assertFalse(quote.body().contains("checkoutUrl"));
            var handoff = send("/api/v1/merchant/checkout/" + checkoutId + "/confirm",buyerCookie,buyerCsrf,Map.of());
            assertEquals(200,handoff.statusCode(),handoff.body());
            assertTrue(handoff.body().contains("/checkouts/fixture"));
            String reference = db.queryForObject(
                "select reference::text from merchant_checkout_attribution where checkout_id=? and handed_off_at is not null",String.class,checkoutId);

            // An otherwise genuine merchant event for another customer must not attribute this checkout.
            signedWebhook(shop,"orders/updated",paidOrder(order,"gid://shopify/Customer/4782",reference,0));
            inbox.project();
            assertNull(db.queryForObject("select paid_order_gid from merchant_checkout_attribution where checkout_id=?",String.class,checkoutId));
            signedWebhook(shop,"orders/updated",paidOrder(order,customer,reference,1));
            inbox.project();
            assertEquals(order,db.queryForObject("select paid_order_gid from merchant_checkout_attribution where checkout_id=?",String.class,checkoutId));
            String assistant = "/api/v1/assistant/turn";
            var tracking = send(assistant,buyerCookie,buyerCsrf,Map.of("message","查订单 #99100 物流"));
            assertTrue(tracking.body().contains("SANDBOX-TRACK"));
            assertFalse(tracking.body().contains(reference));

            String returnPath = "/api/v1/merchant/returns";
            var application = Map.of("requestId",returnId,"orderId",order,"lineId","gid://shopify/LineItem/19","quantity",1,"reason","fixture return");
            var filed = send(returnPath,buyerCookie,buyerCsrf,application);
            assertEquals(200,filed.statusCode(),filed.body());
            assertEquals(returnId.toString(),json.readTree(send(returnPath,buyerCookie,buyerCsrf,application).body()).path("id").asString());
            String casePath = "/api/v1/merchant/staff/returns/" + returnId;
            assertEquals(200,send(casePath+"/approve",staff.get("cookie"),staff.get("csrf"),Map.of()).statusCode());
            assertEquals(200,send(casePath+"/receive",staff.get("cookie"),staff.get("csrf"),Map.of()).statusCode());
            assertEquals(409,send(casePath+"/reconcile",staff.get("cookie"),staff.get("csrf"),Map.of("refundId",refund)).statusCode());
            signedWebhook(shop,"refunds/create","""
                {"admin_graphql_api_id":"%s","order_id":99100,"created_at":"%s",
                 "refund_line_items":[{"line_item_id":19,"quantity":1}],
                 "transactions":[{"id":99102,"kind":"refund","status":"success","amount":"19.90","currency":"USD"}]}
                """.formatted(refund,java.time.OffsetDateTime.now().plusSeconds(2)));
            assertEquals(200,send(casePath+"/reconcile",staff.get("cookie"),staff.get("csrf"),Map.of("refundId",refund)).statusCode());
            var refundReply = send(assistant,buyerCookie,buyerCsrf,Map.of("message","查订单 #99100 的售后进度"));
            assertTrue(refundReply.body().contains("退款已核实"));
            assertTrue(refundReply.body().contains("19.90"));
            var transfer = send(assistant,buyerCookie,buyerCsrf,Map.of("message","转人工客服"));
            assertTrue(transfer.body().contains("\"supportDraft\""));
            assertTrue(transfer.body().contains(order));
            var ticket = send("/api/v1/merchant/support",buyerCookie,buyerCsrf,
                Map.of("requestId",ticketId,"orderId",order,"reason","fixture logistics question"));
            assertEquals(200,ticket.statusCode(),ticket.body());
            assertTrue(ticket.body().contains(ticketId.toString()));
            var answered = send("/api/v1/merchant/staff/support/"+ticketId,staff.get("cookie"),staff.get("csrf"),
                Map.of("message","fixture answer","close",true));
            assertEquals(200,answered.statusCode(),answered.body());
        } finally {
            ReflectionTestUtils.setField(binding,"http",originalOAuth);
            ReflectionTestUtils.setField(checkout,"http",originalStorefront);
            db.update("delete from merchant_return_event where return_id=?",returnId);
            db.update("delete from merchant_support where id=?",ticketId);
            db.update("delete from merchant_return where id=?",returnId);
            db.update("delete from merchant_refund_receipt where shop=? and id=?",shop,refund);
            db.update("delete from merchant_binding where shop=? and buyer='sandbox-buyer'",shop);
            db.update("delete from shopify_inbox where shop=? and order_gid=?",shop,order);
            db.update("delete from merchant_orders where shop=? and order_gid=?",shop,order);
            db.update("delete from merchant_checkout where id=?",checkoutId);
            db.update("delete from merchant_checkout_request where id=?",checkoutId);
            db.update("delete from merchant_checkout_attribution where checkout_id=?",checkoutId);
        }
    }

    private String paidOrder(String order,String customer,String reference,int offset) {
        return """
            {"admin_graphql_api_id":"%s","name":"#99100","financial_status":"paid","fulfillment_status":"fulfilled",
             "updated_at":"%s","customer":{"admin_graphql_api_id":"%s"},
             "note_attributes":[{"name":"shopwise_checkout_ref","value":"%s"}],
             "line_items":[{"id":19,"quantity":1,"name":"Fixture headphones"}],
             "fulfillments":[{"status":"success","tracking_number":"SANDBOX-TRACK","line_items":[{"id":19,"quantity":1}]}]}
            """.formatted(order,java.time.OffsetDateTime.now().plusSeconds(offset),customer,reference);
    }

    @SuppressWarnings("unchecked")
    private static HttpResponse<String> response(String body) {
        var result = (HttpResponse<String>) mock(HttpResponse.class);
        when(result.statusCode()).thenReturn(200);
        when(result.body()).thenReturn(body);
        return result;
    }

    private Map<String,String> loginAs(String username,String password) throws Exception {
        var anonymous = send("/api/csrf",null,null,null);
        String cookie = cookie(anonymous);
        String csrf = json.readTree(anonymous.body()).path("token").asString();
        var login = send("/api/login",cookie,csrf,Map.of("username",username,"password",password));
        assertEquals(200,login.statusCode());
        cookie = cookie(login);
        return Map.of("cookie",cookie,"csrf",json.readTree(send("/api/csrf",cookie,null,null).body()).path("token").asString());
    }

    private void signedWebhook(String shop,String topic,String body) throws Exception {
        var mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec("fixture-webhook-secret-19".getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String signature = Base64.getEncoder().encodeToString(mac.doFinal(body.getBytes(StandardCharsets.UTF_8)));
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/webhooks/shopify"))
            .header("Content-Type", "application/json").header("X-Shopify-Shop-Domain", shop)
            .header("X-Shopify-Topic",topic).header("X-Shopify-Event-Id", UUID.randomUUID().toString())
            .header("X-Shopify-Hmac-Sha256", signature).POST(HttpRequest.BodyPublishers.ofString(body)).build();
        assertEquals(204, http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode());
    }

    private String cookie(HttpResponse<?> response) {
        String value=response.headers().firstValue("Set-Cookie").orElseThrow();
        assertTrue(value.contains("Secure"));
        assertTrue(value.contains("SameSite=Lax"));
        return value.split(";",2)[0];
    }

    private HttpResponse<String> send(String path,String cookie,String csrf,Map<String,?> body) throws Exception {
        var request=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+path));
        if (cookie!=null) request.header("Cookie",cookie);
        if (csrf!=null) request.header("X-CSRF-TOKEN",csrf);
        if (body!=null) request.header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
        return http.send(request.build(),HttpResponse.BodyHandlers.ofString());
    }
}
