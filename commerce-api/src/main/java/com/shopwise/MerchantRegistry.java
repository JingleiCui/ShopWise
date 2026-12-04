package com.shopwise;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.server.ResponseStatusException;

@Component
public class MerchantRegistry {
    // Credentials are deliberately absent from the public DTO.
    public record Shop(String shop, String name, boolean checkout, boolean binding) {}
    record Merchant(Shop info, String webhook, String storefront, String encryption, String adminToken,
                    String adminId, String adminSecret, String customerId, String redirect, URI authorize,
                    URI customerToken, URI customerGraphql, String returnPolicy, boolean fixture) {
        boolean supportEnabled() {
            return fixture || info.binding() && (!webhook.isBlank() || !adminToken.isBlank() || !adminId.isBlank());
        }
        String domain() { return info.shop(); }
        @Override public String toString() { return domain(); }
    }

    private final Map<String, Merchant> configured = new LinkedHashMap<>();
    private final String defaultShop;

    MerchantRegistry(Environment environment) {
        String legacy = environment.getProperty("SHOPIFY_PILOT_SHOP", "");
        if (!legacy.isBlank()) register(environment, "SHOPIFY_", legacy, false);
        for (String key : environment.getProperty("SHOPWISE_MERCHANTS", "").split(",")) {
            if (key.isBlank()) continue;
            String alias = key.strip().toUpperCase(java.util.Locale.ROOT);
            if (!alias.matches("[A-Z0-9_]{1,40}")) throw new IllegalArgumentException("Invalid merchant configuration alias");
            String prefix = "SHOPWISE_MERCHANT_" + alias + "_";
            register(environment, prefix, environment.getRequiredProperty(prefix + "SHOP"), false);
        }
        if (environment.matchesProfiles("product-fixture & !prod & !sandbox")) {
            register(environment, "PRODUCT_FIXTURE_A_", "lantern-a.myshopify.com", true);
            register(environment, "PRODUCT_FIXTURE_B_", "lantern-b.myshopify.com", true);
        }
        defaultShop = !legacy.isBlank() ? legacy : (configured.size() == 1 ? configured.keySet().iterator().next() : "");
    }

    private void register(Environment environment, String prefix, String domain, boolean fixture) {
        if (!domain.matches("[a-z0-9][a-z0-9-]{0,62}\\.myshopify\\.com") || configured.containsKey(domain))
            throw new IllegalArgumentException("Invalid or duplicate merchant shop domain");
        java.util.function.Function<String, String> get = key -> environment.getProperty(prefix + key, "");
        String hook = get.apply("WEBHOOK_SECRET");
        String storefront = get.apply("STOREFRONT_TOKEN");
        String encryption = get.apply("CART_ENCRYPTION_KEY");
        String customerId = get.apply("CUSTOMER_CLIENT_ID");
        String redirect = get.apply("CUSTOMER_REDIRECT_URL");
        String adminId = get.apply("ADMIN_CLIENT_ID");
        String adminSecret = get.apply("ADMIN_CLIENT_SECRET");
        if ((!hook.isBlank() && hook.length() < 24) || (!storefront.isBlank() && encryption.length() < 32)
            || adminId.isBlank() != adminSecret.isBlank())
            throw new IllegalArgumentException("Invalid merchant credentials");
        boolean binding = !customerId.isBlank();
        if (binding && !"/api/v1/merchant/binding/callback".equals(https(redirect).getPath()))
            throw new IllegalArgumentException("Configure the registered buyer callback URL");
        String name = get.apply("NAME");
        if (fixture) {
            name = prefix.equals("PRODUCT_FIXTURE_A_") ? "晨光照明" : "晚灯商店";
            hook = prefix.equals("PRODUCT_FIXTURE_A_") ? "product-fixture-signature-lantern-a" : "product-fixture-signature-lantern-b";
        }
        var info = new Shop(domain, name.isBlank() ? domain : name, !storefront.isBlank(), binding || fixture);
        configured.put(domain, new Merchant(info, hook, storefront, encryption, get.apply("ADMIN_TOKEN"), adminId,
            adminSecret, customerId, redirect, binding ? https(get.apply("CUSTOMER_AUTHORIZE_URL")) : null,
            binding ? https(get.apply("CUSTOMER_TOKEN_URL")) : null, binding ? https(get.apply("CUSTOMER_GRAPHQL_URL")) : null,
            fixture ? (prefix.equals("PRODUCT_FIXTURE_A_") ? "签收后 7 天内可向商家申请。" : "签收后 14 天内可向商家申请。") : get.apply("RETURN_POLICY"), fixture));
    }

    private static URI https(String raw) {
        URI uri = URI.create(raw);
        if (!"https".equals(uri.getScheme()) || uri.getHost() == null || uri.getUserInfo() != null
            || uri.getFragment() != null || uri.getQuery() != null)
            throw new IllegalArgumentException("Customer account URLs must be explicit HTTPS endpoints");
        return uri;
    }

    public List<Shop> shops() { return configured.values().stream().map(Merchant::info).toList(); }

    List<Merchant> registered() { return List.copyOf(configured.values()); }

    Merchant find(String domain) {
        if (domain == null || domain.isBlank()) return null;
        return configured.get(domain);
    }

    Merchant resolve(String domain) {
        if (domain == null || domain.isBlank()) return configured.get(defaultShop);
        Merchant merchant = find(domain);
        if (merchant == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "商家暂不可用");
        return merchant;
    }

    Merchant selected() {
        var request = RequestContextHolder.getRequestAttributes();
        String domain = request instanceof ServletRequestAttributes attributes
            ? attributes.getRequest().getParameter("shop") : null;
        return resolve(domain);
    }

    public String returnPolicy(String domain) {
        Merchant merchant = find(domain);
        return merchant == null ? "" : merchant.returnPolicy();
    }

    public String selectedDomain() {
        var merchant = selected();
        if (merchant == null && !configured.isEmpty())
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请先选择商家");
        return merchant == null ? "" : merchant.domain();
    }
}

@RestController
class MerchantDirectory {
    private final MerchantRegistry registry;
    private final JdbcTemplate db;

    MerchantDirectory(MerchantRegistry registry, JdbcTemplate db) { this.registry = registry; this.db = db; }

    @GetMapping("/api/v1/discovery/merchants")
    List<MerchantRegistry.Shop> publicShops() { return registry.shops(); }

    @GetMapping("/api/v1/merchant/staff/shops")
    List<MerchantRegistry.Shop> staffShops(java.security.Principal staff) {
        var membership = db.queryForList("select shop from merchant_staff where username=?", String.class, staff.getName());
        return registry.shops().stream().filter(shop -> membership.contains(shop.shop())).toList();
    }
}
