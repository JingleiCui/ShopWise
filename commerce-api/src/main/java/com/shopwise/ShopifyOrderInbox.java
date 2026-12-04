package com.shopwise;

import com.shopwise.integrations.shopify.ShopifyGids;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.OffsetDateTime;
import java.util.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.*;

@RestController
class ShopifyOrderInbox {
    private static final int MAX_BODY=1_048_576;
    private static final Set<String> TOPICS=Set.of("orders/create","orders/updated","refunds/create");
    private final MerchantRegistry merchants;
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final MerchantOrderProjection projection;
    private final ShopifyRefundReceipts refunds;

    ShopifyOrderInbox(JdbcTemplate db, ObjectMapper json, ShopifyRefundReceipts refunds,
                      MerchantOrderProjection projection, MerchantRegistry merchants) {
        this.db = db;
        this.json = json;
        this.refunds = refunds;
        this.projection = projection;
        this.merchants = merchants;
    }

    @PostMapping("/webhooks/shopify")
    @Transactional
    ResponseEntity<Void> receive(HttpServletRequest request,
        @RequestHeader("X-Shopify-Shop-Domain") String from,
        @RequestHeader("X-Shopify-Hmac-Sha256") String signature,
        @RequestHeader("X-Shopify-Topic") String topic,
        @RequestHeader("X-Shopify-Event-Id") String event) throws IOException {
        var merchant = merchants.find(from);
        if (merchant == null || merchant.webhook().isBlank()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        String shop = merchant.domain();
        byte[] raw=request.getInputStream().readNBytes(MAX_BODY+1);
        if (raw.length>MAX_BODY) throw new ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE);
        if (!verify(raw,signature,merchant.webhook())) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        if (!TOPICS.contains(topic)) return ResponseEntity.noContent().build();
        if (!event.matches("[A-Za-z0-9-]{1,128}")) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        try {
            var data=json.readTree(raw);
            if ("refunds/create".equals(topic)) {
                refunds.ingest(shop,data);
                return ResponseEntity.noContent().build();
            }
            String order=data.required("admin_graphql_api_id").asString();
            if (!order.matches("gid://shopify/Order/[0-9]+")) throw new IllegalArgumentException();
            String customer=data.path("customer").path("admin_graphql_api_id").asString("");
            if (!customer.matches("gid://shopify/Customer/[0-9]+")) customer=null;
            var snapshot=new LinkedHashMap<String,Object>();
            for(String key:List.of("name","currency","current_total_price","financial_status","fulfillment_status","cancelled_at","created_at"))
                snapshot.put(key,data.path(key).asString(null));
            var checkout = MerchantOrderProjection.checkoutReference(data.path("note_attributes"),"name");
            if (checkout != null) snapshot.put(MerchantCheckout.ATTRIBUTION,checkout);
            var parcels=new ArrayList<Map<String,String>>();
            for(var item:data.path("fulfillments")) {
                var numbers = new LinkedHashSet<String>();
                numbers.add(item.path("tracking_number").asString(""));
                for (var number : item.path("tracking_numbers")) numbers.add(number.asString(""));
                numbers.remove("");
                if (numbers.isEmpty()) numbers.add(null);
                for (String number : numbers) {
                    var parcel = new LinkedHashMap<String, String>();
                    parcel.put("status", item.path("status").asString(null));
                    parcel.put("tracking_company", item.path("tracking_company").asString(null));
                    parcel.put("tracking_number", number);
                    parcels.add(parcel);
                }
            }
            snapshot.put("fulfillments",parcels);
            var titles = new LinkedHashSet<String>();
            var variants = new LinkedHashSet<String>();
            for (var line : data.path("line_items")) {
                String title = line.path("title").asString("");
                String variant = "gid://shopify/ProductVariant/" + line.path("variant_id").asString("");
                if (variants.size() < 50 && ShopifyGids.matches(variant, "ProductVariant")) variants.add(variant);
                if (!title.isBlank() && titles.size() < 20) titles.add(title.substring(0, Math.min(200, title.length())));
            }
            snapshot.put("productTitles", titles);
            snapshot.put("productVariants", variants);
            if (data.has("line_items") && data.has("fulfillments"))
                snapshot.put("returnableLines",ShopifyRefundReceipts.shippedLines(data));
            db.update("""
              insert into shopify_inbox(shop,event_id,order_gid,customer_gid,topic,source_updated,snapshot)
              values (?,?,?,?,?,?,cast(? as jsonb)) on conflict(shop,event_id) do nothing
              """,shop,event,order,customer,topic,OffsetDateTime.parse(data.required("updated_at").asString()),json.writeValueAsString(snapshot));
        } catch(IllegalArgumentException | java.time.DateTimeException | tools.jackson.core.JacksonException invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Invalid order event");
        }
        return ResponseEntity.noContent().build();
    }

    static boolean verify(byte[] body,String provided,String secret) {
        try {
            var mac=Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8),"HmacSHA256"));
            return MessageDigest.isEqual(mac.doFinal(body),Base64.getDecoder().decode(provided));
        } catch(IllegalArgumentException | GeneralSecurityException invalid) { return false; }
    }

    @Scheduled(fixedDelay=3000)
    @Transactional
    public void project() {
        var batch=db.queryForList("""
            select shop,event_id,order_gid,customer_gid,source_updated,snapshot::text
              from shopify_inbox where processed_at is null
              order by received_at,event_id limit 30 for update skip locked
            """);
        for(var item:batch) {
            String shop = (String) item.get("shop");
            projection.store(shop,(String)item.get("order_gid"),(String)item.get("customer_gid"),
                ((java.sql.Timestamp)item.get("source_updated")).toInstant().atOffset(java.time.ZoneOffset.UTC),(String)item.get("snapshot"));
            db.update("update shopify_inbox set processed_at=now() where shop=? and event_id=?",shop,item.get("event_id"));
        }
    }

    @Scheduled(fixedDelay=3600000)
    void purge() { db.update("delete from shopify_inbox where processed_at<now()-interval '7 days'"); }

    @GetMapping("/api/v1/merchant/orders")
    List<JsonNode> orders(java.security.Principal buyer,HttpServletResponse response) {
        response.setHeader("Cache-Control","no-store");
        return owned(buyer, merchants.selectedDomain(), null, null);
    }

    List<JsonNode> owned(java.security.Principal buyer, String shop, String number, String orderId) {
        var args = new ArrayList<Object>(List.of(shop, buyer.getName()));
        String where = "";
        if (number != null) {
            where = " and lower(ltrim(o.snapshot->>'name', '#'))=lower(?)";
            args.add(number);
        }
        if (orderId != null) {
            where += " and o.order_gid=?";
            args.add(orderId);
        }
        return db.query("""
          select ((o.snapshot - 'shopwise_checkout_ref') || jsonb_build_object('id',o.order_gid))::text
            from merchant_orders o join merchant_binding b on b.shop=o.shop and b.customer_gid=o.customer_gid
           where o.shop=? and b.buyer=?
          """ + where + " order by o.source_updated desc, o.order_gid desc limit 50",
            (r,i) -> json.readTree(r.getString(1)), args.toArray());
    }
}
