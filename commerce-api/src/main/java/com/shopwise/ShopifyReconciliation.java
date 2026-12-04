package com.shopwise;

import com.shopwise.integrations.shopify.ShopifyGids;

import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.databind.*;

@Component
class ShopifyReconciliation {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(ShopifyReconciliation.class);
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final MerchantRegistry merchants;
    private final ShopifyAdminToken token;
    private final MerchantOrderProjection projection;
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    ShopifyReconciliation(JdbcTemplate db, ObjectMapper json, MerchantRegistry merchants,
                          ShopifyAdminToken token, MerchantOrderProjection projection) {
        this.db = db;
        this.json = json;
        this.merchants = merchants;
        this.token = token;
        this.projection = projection;
    }

    @Scheduled(initialDelay=30000,fixedDelay=300000)
    void reconcile() {
        for (var merchant : merchants.registered()) {
            if (Thread.currentThread().isInterrupted()) return;
            if (token.enabled(merchant.domain())) reconcile(merchant.domain());
        }
    }

    private void reconcile(String shop) {
        var watermark=db.query("select watermark from merchant_sync where shop=?",
            (r,i)->r.getObject(1,OffsetDateTime.class),shop);
        var until=OffsetDateTime.now(ZoneOffset.UTC).minusMinutes(1);
        var since=watermark.isEmpty()?until.minusDays(1):watermark.get(0).minusMinutes(2);
        if (!until.isAfter(since)) return;
        String filter="updated_at:>='"+since.toInstant()+"' updated_at:<'"+until.toInstant()+"'";
        long started = System.nanoTime();
        int synced = 0;
        try {
            String cursor=null;
            do {
                JsonNode orders=page(shop,filter,cursor);
                for (JsonNode order:orders.path("nodes")) {
                    upsert(shop,order);
                    synced++;
                }
                cursor=orders.path("pageInfo").path("hasNextPage").asBoolean(false)?
                    orders.path("pageInfo").required("endCursor").asString():null;
            } while (cursor!=null);
            db.update("""
                insert into merchant_sync(shop,watermark,last_success) values (?, ?, now())
                on conflict(shop) do update set watermark=greatest(merchant_sync.watermark,excluded.watermark),
                last_success=now(),last_error=null
                """,shop,until);
            LOG.info("merchant sync shop={} records={} durationMs={}", shop, synced, (System.nanoTime() - started) / 1_000_000);
        } catch(InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch(IOException | RuntimeException unavailable) {
            LOG.warn("merchant sync shop={} result={} durationMs={}", shop, unavailable.getClass().getSimpleName(),
                (System.nanoTime() - started) / 1_000_000);
            db.update("""
                insert into merchant_sync(shop,watermark,last_success,last_error) values (?,?,'-infinity',now())
                on conflict(shop) do update set last_error=now()
                """,shop,since);
        }
    }

    private JsonNode page(String shop,String filter,String cursor) throws IOException,InterruptedException {
        String query="""
            query($query:String!,$cursor:String) {
              orders(first:5,query:$query,after:$cursor,sortKey:UPDATED_AT) {
                pageInfo { hasNextPage endCursor }
                nodes {
                  id name createdAt updatedAt cancelledAt displayFinancialStatus displayFulfillmentStatus
                  customAttributes { key value }
                  customer { id } currentTotalPriceSet { presentmentMoney { amount currencyCode } }
                  lineItems(first:30) { nodes { title variant { id } } }
                  fulfillmentsCount { count }
                  fulfillments(first:6) {
                    status trackingInfo { company number }
                    fulfillmentLineItems(first:10) { pageInfo { hasNextPage }
                      nodes { quantity lineItem { id title } }
                    }
                  }
                }
              }
            }
            """;
        Map<String,String> vars=cursor==null?Map.of("query",filter):Map.of("query",filter,"cursor",cursor);
        var request=HttpRequest.newBuilder(URI.create("https://"+shop+"/admin/api/2026-10/graphql.json"))
            .timeout(Duration.ofSeconds(8)).header("Content-Type","application/json").header("X-Shopify-Access-Token",token.get(shop))
            .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(Map.of("query",query,"variables",vars)))).build();
        var response=http.send(request,HttpResponse.BodyHandlers.ofString());
        if (response.statusCode()==401) token.invalidate(shop);
        if (response.statusCode()!=200) throw new IOException("Admin orders unavailable");
        var result=json.readTree(response.body());
        if (result.has("errors") || !result.path("data").hasNonNull("orders")) throw new IOException("Admin orders query failed");
        return result.path("data").path("orders");
    }

    void upsert(JsonNode order) {
        upsert(merchants.selectedDomain(), order);
    }

    private void upsert(String shop, JsonNode order) {
        var price=order.path("currentTotalPriceSet").path("presentmentMoney");
        var snapshot=new LinkedHashMap<String,Object>();
        snapshot.put("name",order.path("name").asString(null));
        snapshot.put("created_at",order.path("createdAt").asString(null));
        var checkout = MerchantOrderProjection.checkoutReference(order.path("customAttributes"),"key");
        if (checkout != null) snapshot.put(MerchantCheckout.ATTRIBUTION,checkout);
        snapshot.put("currency",price.path("currencyCode").asString(null));
        snapshot.put("current_total_price",price.path("amount").asString(null));
        snapshot.put("financial_status",order.path("displayFinancialStatus").asString("").toLowerCase(Locale.ROOT));
        snapshot.put("fulfillment_status",order.path("displayFulfillmentStatus").asString("").toLowerCase(Locale.ROOT));
        snapshot.put("cancelled_at",order.path("cancelledAt").asString(null));
        if (order.has("lineItems")) {
            var titles = new LinkedHashSet<String>();
            var variants = new LinkedHashSet<String>();
            for (var line : order.path("lineItems").path("nodes")) {
                String title = line.path("title").asString("");
                if (!title.isBlank()) titles.add(title.substring(0, Math.min(200, title.length())));
                String variant = line.path("variant").path("id").asString("");
                if (ShopifyGids.matches(variant, "ProductVariant")) variants.add(variant);
            }
            snapshot.put("productTitles", titles);
            snapshot.put("productVariants", variants);
        }
        var parcels=new ArrayList<Map<String,String>>();
        for(var fulfillment:order.path("fulfillments")) for(var tracking:fulfillment.path("trackingInfo")) {
            var parcel=new LinkedHashMap<String,String>();
            parcel.put("tracking_company",tracking.path("company").asString(null));
            parcel.put("tracking_number",tracking.path("number").asString(null));
            parcels.add(parcel);
        }
        snapshot.put("fulfillments",parcels);
        var shipments=order.path("fulfillments");
        boolean complete=order.path("fulfillmentsCount").path("count").asInt(-1)==shipments.size();
        var shipped=new LinkedHashMap<String,Map<String,Object>>();
        for(var fulfillment:shipments) {
            if (!"SUCCESS".equalsIgnoreCase(fulfillment.path("status").asString(""))) continue;
            var items=fulfillment.path("fulfillmentLineItems");
            complete &= !items.path("pageInfo").path("hasNextPage").asBoolean(true);
            for(var entry:items.path("nodes")) {
                var line=entry.path("lineItem");
                String id=line.path("id").asString("");
                int quantity=entry.path("quantity").asInt(0);
                if (!ShopifyGids.matches(id,"LineItem") || quantity<1) continue;
                var existing=shipped.computeIfAbsent(id,k->new HashMap<>(Map.of("id",id,"title",line.path("title").asString("商品"),"quantity",0)));
                existing.put("quantity",(Integer)existing.get("quantity")+quantity);
            }
        }
        if (complete) snapshot.put("returnableLines",shipped.values());
        projection.store(shop,order.required("id").asString(),order.path("customer").path("id").asString(null),
            OffsetDateTime.parse(order.required("updatedAt").asString()),json.writeValueAsString(snapshot));
    }
}
