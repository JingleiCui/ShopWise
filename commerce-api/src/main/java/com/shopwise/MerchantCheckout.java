package com.shopwise;

import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.nio.charset.StandardCharsets;
import java.security.*;
import javax.crypto.Cipher;
import javax.crypto.spec.*;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.*;

@RestController
@RequestMapping("/api/v1/merchant")
class MerchantCheckout {
    static final String ATTRIBUTION = "shopwise_checkout_ref";
    record Item(String variantId,int quantity) {}
    record Preview(UUID requestId,List<Item> items) {}
    private static final String FIELDS="""
        id checkoutUrl totalQuantity
        cost { subtotalAmount { amount currencyCode } totalAmount { amount currencyCode } totalTaxAmount { amount currencyCode } }
        lines(first:20) { nodes { quantity merchandise { ... on ProductVariant { id title availableForSale } } } }
        """;
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final MerchantRegistry merchants;
    private final org.springframework.transaction.support.TransactionTemplate transactions;
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    MerchantCheckout(JdbcTemplate db, ObjectMapper json, MerchantRegistry merchants,
                     org.springframework.transaction.PlatformTransactionManager transactionManager) {
        this.db = db;
        this.json = json;
        this.merchants = merchants;
        this.transactions = new org.springframework.transaction.support.TransactionTemplate(transactionManager);
    }

    @GetMapping("/products")
    List<Map<String,String>> products(java.security.Principal principal,HttpServletResponse response) throws IOException,InterruptedException {
        response.setHeader("Cache-Control","no-store");
        var merchant = merchants.selected();
        if (merchant == null || !merchant.info().checkout())
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"商家结账尚未启用");
        String shop = merchant.domain();
        requireBinding(shop, principal.getName());
        var data=call(merchant, """
          query @inContext(country: CN) {
            products(first: 12) { nodes {
              title variants(first: 8) { nodes { id title availableForSale price { amount currencyCode } } }
            } }
          }
          """,Map.of());
        var products=new ArrayList<Map<String,String>>();
        for (var product:data.path("products").path("nodes")) {
            for (var variant:product.path("variants").path("nodes")) {
                if (!variant.path("availableForSale").asBoolean(false)) continue;
                products.add(Map.of("id",variant.path("id").asString(),"product",product.path("title").asString(),
                    "variant",variant.path("title").asString(),"amount",variant.path("price").path("amount").asString(""),
                    "currency",variant.path("price").path("currencyCode").asString("")));
            }
        }
        return products;
    }

    @PostMapping("/checkout")
    JsonNode preview(@RequestBody Preview input,java.security.Principal principal,HttpServletResponse response) throws IOException,InterruptedException {
        response.setHeader("Cache-Control","no-store");
        var merchant = merchants.selected();
        if (merchant == null || !merchant.info().checkout())
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"商家结账尚未启用");
        String shop = merchant.domain();
        String buyer=principal.getName();
        requireBinding(shop, buyer);
        if (input.requestId()==null || input.items()==null || input.items().isEmpty() || input.items().size()>15)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"请提供购物车商品");
        var lines=new LinkedHashMap<String,Integer>();
        for (Item item:input.items()) {
            if (item==null || item.variantId()==null || !item.variantId().matches("gid://shopify/ProductVariant/[0-9]+")
                || item.quantity()<1 || item.quantity()>20 || lines.putIfAbsent(item.variantId(),item.quantity())!=null)
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"购物车规格或数量无效");
        }
        var saved=saved(shop, input.requestId(),buyer,String.class,"quote::text");
        if (!saved.isEmpty()) {
            JsonNode quote=json.readTree(saved.get(0));
            var expected=json.valueToTree(lines);
            if (!expected.equals(quote.path("requested"))) throw new ResponseStatusException(HttpStatus.CONFLICT,"此请求已用于其他商品");
            return quote;
        }
        if (!claim(shop, input.requestId(),buyer,lines)) {
            String status=db.queryForObject("select status from merchant_checkout_request where shop=? and buyer=? and id=?",
                String.class,shop,buyer,input.requestId());
            var completed=saved(shop, input.requestId(),buyer,String.class,"quote::text");
            if (!completed.isEmpty()) return json.readTree(completed.get(0));
            if ("READY".equals(status)) throw new ResponseStatusException(HttpStatus.GONE,"报价已失效，请重新核价");
            if ("REJECTED".equals(status))
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT,"商家暂时无法按所选规格备货");
            throw new ResponseStatusException(HttpStatus.CONFLICT,"报价仍在处理或结果待核实，请勿重复提交");
        }
        try {
            UUID reference = UUID.randomUUID();
            int registered = db.update("""
                insert into merchant_checkout_attribution(checkout_id,shop,customer_gid,reference)
                select ?,shop,customer_gid,? from merchant_binding where shop=? and buyer=?
                on conflict(checkout_id) do nothing
                """,input.requestId(),reference,shop,buyer);
            if (registered != 1) throw new ResponseStatusException(HttpStatus.CONFLICT,"结账请求已存在或绑定已变更");
            var variables=Map.of("input",Map.of("buyerIdentity",Map.of("countryCode","CN"),
                "attributes",List.of(Map.of("key",ATTRIBUTION,"value",reference.toString())),
                "lines",lines.entrySet().stream().map(e->Map.of("merchandiseId",e.getKey(),"quantity",e.getValue())).toList()));
            var result=call(merchant, "mutation($input:CartInput!){cartCreate(input:$input){cart{"+FIELDS+"} userErrors{code}}}",variables).path("cartCreate");
            if (!result.path("userErrors").isEmpty()) {
                mark(shop, input.requestId(),buyer,"REJECTED");
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT,"商家暂时无法按所选规格备货");
            }
            var cart=result.path("cart");
            var quote=quote(input.requestId(),cart,lines);
            return transactions.execute(status -> {
                db.update("""
                  insert into merchant_checkout(id,shop,buyer,cart_id,quote,expires_at)
                  values (?,?,?,?,cast(? as jsonb),now()+interval '5 minutes')
                  on conflict(id) do nothing
                  """,input.requestId(),shop,buyer,encrypt(merchant, cart.required("id").asString()),json.writeValueAsString(quote));
                var winner=saved(shop, input.requestId(),buyer,String.class,"quote::text");
                if (winner.isEmpty()) throw new ResponseStatusException(HttpStatus.CONFLICT,"报价已失效，请重新核价");
                JsonNode existing=json.readTree(winner.get(0));
                if (!json.valueToTree(lines).equals(existing.path("requested"))) throw new ResponseStatusException(HttpStatus.CONFLICT,"此请求已用于其他商品");
                db.update("""
                    with ready as (
                      update merchant_checkout_request set status='READY' where shop=? and buyer=? and id=? returning id
                    )
                    update merchant_checkout_attribution set eligible=true where checkout_id in (select id from ready)
                    """,shop,buyer,input.requestId());
                return existing;
            });
        } catch(IOException | InterruptedException | RuntimeException failure) {
            db.update("update merchant_checkout_request set status='UNKNOWN' where shop=? and buyer=? and id=? and status='PENDING'",
                shop,buyer,input.requestId());
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            throw failure;
        }
    }

    boolean claim(UUID id, String buyer, Map<String,Integer> lines) {
        return claim(merchants.selectedDomain(), id, buyer, lines);
    }

    private boolean claim(String shop, UUID id,String buyer,Map<String,Integer> lines) {
        int inserted=db.update("""
            insert into merchant_checkout_request(shop,buyer,id,requested,status)
            values (?,?,?,cast(? as jsonb),'PENDING') on conflict do nothing
            """,shop,buyer,id,json.writeValueAsString(lines));
        if (inserted==1) return true;
        var request=db.queryForMap("select requested::text,status from merchant_checkout_request where shop=? and buyer=? and id=?",shop,buyer,id);
        if (!json.valueToTree(lines).equals(json.readTree((String)request.get("requested"))))
            throw new ResponseStatusException(HttpStatus.CONFLICT,"此请求已用于其他商品");
        return false;
    }

    private void mark(String shop, UUID id,String buyer,String status) {
        db.update("update merchant_checkout_request set status=? where shop=? and buyer=? and id=?",status,shop,buyer,id);
    }

    @PostMapping("/checkout/{id}/confirm")
    Map<String,String> confirm(@PathVariable UUID id,java.security.Principal principal,HttpServletResponse response) throws IOException,InterruptedException {
        response.setHeader("Cache-Control","no-store");
        var merchant = merchants.selected();
        if (merchant == null || !merchant.info().checkout())
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"商家结账尚未启用");
        String shop = merchant.domain();
        String buyer=principal.getName();
        requireBinding(shop, buyer);
        var quotes=saved(shop, id,buyer,String.class,"quote::text");
        var carts=saved(shop, id,buyer,byte[].class,"cart_id");
        if (quotes.isEmpty() || carts.isEmpty()) throw new ResponseStatusException(HttpStatus.CONFLICT,"报价已失效，请重新核价");
        JsonNode previous=json.readTree(quotes.get(0));
        var requested=new LinkedHashMap<String,Integer>();
        for (var entry:previous.path("requested").properties()) requested.put(entry.getKey(),entry.getValue().intValue());
        var cart=call(merchant, "query($id:ID!){cart(id:$id){"+FIELDS+"}}",Map.of("id",decrypt(merchant, carts.get(0)))).path("cart");
        var current=quote(id,cart,requested);
        if (!current.equals(previous)) throw new ResponseStatusException(HttpStatus.CONFLICT,"商品或金额已变动，请重新核价");
        URI url=URI.create(cart.required("checkoutUrl").asString());
        if (!"https".equals(url.getScheme()) || url.getHost()==null || url.getUserInfo()!=null)
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,"商家结账链接无效");
        db.update("""
            update merchant_checkout_attribution a set handed_off_at=coalesce(handed_off_at, now())
            from merchant_binding b where a.checkout_id=? and a.shop=? and a.eligible
              and b.shop=a.shop and b.customer_gid=a.customer_gid and b.buyer=?
            """,id,shop,buyer);
        return Map.of("checkoutUrl",url.toString());
    }

    private void requireBinding(String shop, String buyer) {
        if (db.queryForList("select 1 from merchant_binding where shop=? and buyer=?",Integer.class,shop,buyer).isEmpty())
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,"请先绑定合作店买家身份");
    }
    private <T> List<T> saved(String shop, UUID id,String buyer,Class<T> type,String field) {
        return db.queryForList("select "+field+" from merchant_checkout where id=? and shop=? and buyer=? and expires_at>now()",type,id,shop,buyer);
    }
    private JsonNode quote(UUID id,JsonNode cart,Map<String,Integer> requested) {
        var actual=new LinkedHashMap<String,Integer>();
        for (var line:cart.path("lines").path("nodes")) {
            var variant=line.path("merchandise");
            if (!variant.path("availableForSale").asBoolean(false)) throw new ResponseStatusException(HttpStatus.CONFLICT,"商家规格已不可售");
            actual.put(variant.path("id").asString(),line.path("quantity").intValue());
        }
        if (!actual.equals(requested) || !cart.path("cost").hasNonNull("totalAmount"))
            throw new ResponseStatusException(HttpStatus.CONFLICT,"商家已调整购物车，请重新核价");
        return json.valueToTree(Map.of("id",id,"requested",requested,"cost",cart.path("cost"),"shippingStatus","UNKNOWN","finalTotal",false));
    }
    private byte[] encrypt(MerchantRegistry.Merchant merchant, String cart) {
        byte[] nonce=new byte[12];
        new SecureRandom().nextBytes(nonce);
        byte[] contents=crypt(merchant, Cipher.ENCRYPT_MODE,nonce,cart.getBytes(StandardCharsets.UTF_8));
        return java.nio.ByteBuffer.allocate(nonce.length+contents.length).put(nonce).put(contents).array();
    }
    private String decrypt(MerchantRegistry.Merchant merchant, byte[] encrypted) {
        return new String(crypt(merchant, Cipher.DECRYPT_MODE,Arrays.copyOf(encrypted,12),
            Arrays.copyOfRange(encrypted,12,encrypted.length)),StandardCharsets.UTF_8);
    }
    private byte[] crypt(MerchantRegistry.Merchant merchant, int mode,byte[] nonce,byte[] bytes) {
        try {
            var key=MessageDigest.getInstance("SHA-256").digest(merchant.encryption().getBytes(StandardCharsets.UTF_8));
            var cipher=Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(mode,new SecretKeySpec(key,"AES"),new GCMParameterSpec(128,nonce));
            return cipher.doFinal(bytes);
        } catch(GeneralSecurityException e) { throw new IllegalStateException("Cart encryption failed",e); }
    }
    List<com.shopwise.discovery.Offer> catalog(MerchantRegistry.Merchant merchant, String query, String id)
            throws IOException, InterruptedException {
        var data = id == null ? call(merchant, """
            query($query:String!) @inContext(country: CN) {
              search(first: 10, query: $query, types: [PRODUCT]) { nodes { ... on Product {
                id title onlineStoreUrl variants(first: 8) { nodes {
                  id title availableForSale barcode price { amount currencyCode }
                  selectedOptions { name value } image { url }
                }}
              }}}
            }
            """, Map.of("query", query)) : call(merchant, """
            query($id:ID!) @inContext(country: CN) {
              node(id:$id) { ... on ProductVariant {
                id title availableForSale barcode price { amount currencyCode }
                selectedOptions { name value } image { url }
                product { id title onlineStoreUrl }
              }}
            }
            """, Map.of("id", id));
        var offers = new ArrayList<com.shopwise.discovery.Offer>();
        if (id != null) {
            var variant = data.path("node");
            addOffer(offers, merchant, variant.path("product"), variant);
        } else {
            for (var product : data.path("search").path("nodes")) {
                for (var variant : product.path("variants").path("nodes")) addOffer(offers, merchant, product, variant);
            }
        }
        return offers;
    }

    private static void addOffer(List<com.shopwise.discovery.Offer> offers, MerchantRegistry.Merchant merchant,
                                 JsonNode product, JsonNode variant) {
        var id = variant.path("id").asString("");
        String url = com.shopwise.discovery.Offer.merchantUrl(product.path("onlineStoreUrl").asString(""));
        if (url.isBlank() || !id.matches("gid://shopify/ProductVariant/[0-9]+")) return;
        url = org.springframework.web.util.UriComponentsBuilder.fromUriString(url)
            .replaceQueryParam("variant", id.substring(id.lastIndexOf('/') + 1)).build(true).toUriString();
        var price = variant.path("price");
        var currency = price.path("currencyCode").asString("");
        long minor;
        try {
            int scale = Currency.getInstance(currency).getDefaultFractionDigits();
            if (scale < 0) return;
            minor = new java.math.BigDecimal(price.path("amount").asString()).movePointRight(scale).longValueExact();
        } catch (IllegalArgumentException | ArithmeticException invalid) { return; }
        var attributes = new LinkedHashMap<String,String>();
        for (var option : variant.path("selectedOptions"))
            attributes.put(option.path("name").asString(), option.path("value").asString());
        offers.add(new com.shopwise.discovery.Offer("merchant-" + merchant.domain(), product.path("id").asString(), id,
            product.path("title").asString(), variant.path("title").asString(), merchant.info().name(), url,
            currency, minor, "CN", variant.hasNonNull("availableForSale") ? variant.path("availableForSale").asBoolean() : null,
            java.time.Instant.now(), "new", variant.path("barcode").asString(null), null, null, null, com.shopwise.discovery.Offer.normalizedAttributes(attributes),
            com.shopwise.discovery.Offer.imageUrl(variant.path("image").path("url").asString("")),
            merchant.supportEnabled() ? merchant.domain() : null,
            merchant.supportEnabled() ? merchant.returnPolicy() : null, null, null));
    }

    private JsonNode call(MerchantRegistry.Merchant merchant, String query,Map<String,?> variables) throws IOException,InterruptedException {
        var request=HttpRequest.newBuilder(URI.create("https://"+merchant.domain()+"/api/2026-10/graphql.json"))
            .timeout(Duration.ofSeconds(7)).header("Content-Type","application/json")
            .header("Shopify-Storefront-Private-Token",merchant.storefront())
            .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(Map.of("query",query,"variables",variables)))).build();
        var response=http.send(request,HttpResponse.BodyHandlers.ofString());
        if (response.statusCode()!=200) throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,"无法连接商家结账");
        var data=json.readTree(response.body());
        if (data.has("errors") || !data.hasNonNull("data")) throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,"商家结账暂不可用");
        return data.path("data");
    }

    @Scheduled(fixedDelay=3600000)
    void expire() {
        db.update("update merchant_checkout_request set status='UNKNOWN' where status='PENDING' and created_at<now()-interval '30 seconds'");
        db.update("delete from merchant_checkout where expires_at<now()-interval '1 day'");
        db.update("delete from merchant_checkout_request where created_at<now()-interval '7 days'");
        db.update("delete from merchant_checkout_attribution where created_at<now()-interval '35 days'");
    }
}
