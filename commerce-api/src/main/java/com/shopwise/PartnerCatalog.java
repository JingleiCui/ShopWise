package com.shopwise;

import com.shopwise.discovery.CatalogProvider;
import com.shopwise.discovery.Offer;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.stereotype.Component;

@Component
public class PartnerCatalog {
    private final MerchantRegistry registry;
    private final MerchantCheckout shopify;
    private final String fixtureTimeout;

    PartnerCatalog(MerchantRegistry registry, MerchantCheckout shopify,
                   @org.springframework.beans.factory.annotation.Value("${SHOPWISE_PRODUCT_FIXTURE_TIMEOUT_SHOP:}") String fixtureTimeout) {
        this.registry = registry;
        this.shopify = shopify;
        this.fixtureTimeout = fixtureTimeout;
    }

    public List<CatalogProvider> providers() {
        return registry.registered().stream().filter(merchant -> merchant.info().checkout() || merchant.fixture())
            .map(merchant -> (CatalogProvider) new Store(merchant)).toList();
    }

    private final class Store implements CatalogProvider {
        private final MerchantRegistry.Merchant merchant;

        Store(MerchantRegistry.Merchant merchant) { this.merchant = merchant; }

        public String name() { return "merchant-" + merchant.domain(); }

        public boolean enabled() { return true; }

        public List<Offer> search(String query) throws Exception {
            if (!merchant.fixture()) return shopify.catalog(merchant, query, null);
            if (merchant.domain().equals(fixtureTimeout)) throw new java.net.http.HttpTimeoutException("sample merchant timeout");
            String keyword = query.toLowerCase(Locale.ROOT);
            if (!keyword.contains("lamp") && !keyword.contains("灯")) return List.of();
            return fixtureOffers();
        }

        public List<Offer> lookup(String id) throws Exception {
            if (!id.matches("gid://shopify/ProductVariant/[0-9]+")) return List.of();
            if (!merchant.fixture()) return shopify.catalog(merchant, null, id);
            return fixtureOffers().stream().filter(offer -> offer.variantId().equals(id)).toList();
        }

        public List<Offer> details(String id) throws Exception { return lookup(id); }

        private List<Offer> fixtureOffers() {
            boolean first = merchant.domain().equals("lantern-a.myshopify.com");
            var black = lamp("101", "黑色", first ? 25900 : 23900, "4006381333931", "三级");
            return first ? List.of(black, lamp("102", "白色", 19900, "036000291452", "不可调光"))
                         : List.of(black, lamp("103", "蓝色", 22900, "9780201379624", "无极调光"));
        }

        private Offer lamp(String id, String color, long price, String gtin, String dimming) {
            return new Offer(name(), "gid://shopify/Product/" + id, "gid://shopify/ProductVariant/" + id,
                "晴光阅读灯 · " + color, color, merchant.info().name(),
                "https://" + merchant.domain() + "/products/reading-lamp?variant=" + id,
                "CNY", price, "CN", true, Instant.now(), "new", gtin, null, null, null,
                Map.of("color", color, "dimming", dimming), null, merchant.domain(), merchant.returnPolicy(), null, null);
        }
    }
}
