package com.shopwise;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

@Component
class ShopifyAdminToken {
    private record Token(String value, Instant expires) {}
    private final Map<String, Token> cache = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String, Object> locks = new java.util.concurrent.ConcurrentHashMap<>();
    private final MerchantRegistry merchants;
    private final ObjectMapper json;
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

    ShopifyAdminToken(ObjectMapper json, MerchantRegistry merchants) {
        this.json = json;
        this.merchants = merchants;
    }

    boolean enabled(String shop) {
        var merchant = merchants.find(shop);
        return merchant != null && (!merchant.adminId().isBlank() || !merchant.adminToken().isBlank());
    }

    String get(String shop) throws IOException, InterruptedException {
        var merchant = merchants.find(shop);
        if (merchant == null) throw new IOException("Unknown Shopify Admin shop");
        if (merchant.adminId().isBlank()) return merchant.adminToken();
        synchronized (locks.computeIfAbsent(shop, key -> new Object())) {
            Token cached = cache.get(shop);
            if (cached != null && Instant.now().isBefore(cached.expires())) return cached.value();
            return exchange(merchant);
        }
    }

    private String exchange(MerchantRegistry.Merchant merchant) throws IOException, InterruptedException {
        String shop = merchant.domain();
        var request=HttpRequest.newBuilder(URI.create("https://"+shop+"/admin/oauth/access_token"))
            .timeout(Duration.ofSeconds(4)).header("Content-Type","application/json")
            .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(Map.of("client_id",merchant.adminId(),
                "client_secret",merchant.adminSecret(),"grant_type","client_credentials")))).build();
        var response=http.send(request,HttpResponse.BodyHandlers.ofString());
        if (response.statusCode()!=200) throw new IOException("Shopify Admin token exchange failed");
        var body=json.readTree(response.body());
        String token=body.path("access_token").asString("");
        if (token.isBlank()) throw new IOException("Shopify Admin token missing");
        cache.put(shop, new Token(token, Instant.now().plusSeconds(
            Math.max(0, Math.min(86400, body.path("expires_in").asLong(86400)) - 60))));
        return token;
    }

    void invalidate(String shop) { cache.remove(shop); }
}
