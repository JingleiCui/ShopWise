package com.shopwise.discovery;

import java.math.BigDecimal;
import java.net.URI;
import java.time.Instant;
import java.util.Currency;
import java.util.Map;

public record Offer(String provider, String productId, String variantId, String title, String variant,
                    String source, String url, String currency, Long amountMinor, String destination,
                    Boolean available, Instant observedAt, String condition, String gtin,
                    ReferenceRates.Reference referenceCny, String brand, String mpn, Map<String,String> attributes, String imageUrl,
                    String merchantShop, String returnPolicy, String shopId, Delivery delivery) {
    public record Delivery(int shippingMinor, int remoteShippingMinor, int deliveryDays) {}
    public Offer(String provider, String productId, String variantId, String title, String variant,
                 String source, String url, String currency, Long amountMinor, String destination,
                 Boolean available, Instant observedAt, String condition, String gtin,
                 ReferenceRates.Reference referenceCny, String brand, String mpn, Map<String,String> attributes) {
        this(provider, productId, variantId, title, variant, source, url, currency, amountMinor, destination,
            available, observedAt, condition, gtin, referenceCny, brand, mpn, attributes, null);
    }
    public Offer(String provider, String productId, String variantId, String title, String variant,
                 String source, String url, String currency, Long amountMinor, String destination,
                 Boolean available, Instant observedAt, String condition, String gtin,
                 ReferenceRates.Reference referenceCny, String brand, String mpn, Map<String,String> attributes,
                 String imageUrl) {
        this(provider, productId, variantId, title, variant, source, url, currency, amountMinor, destination,
            available, observedAt, condition, gtin, referenceCny, brand, mpn, attributes, imageUrl, null, null, null, null);
    }
    Offer withReference(ReferenceRates.Reference reference) {
        return new Offer(provider,productId,variantId,title,variant,source,url,currency,amountMinor,destination,available,
            observedAt,condition,gtin,reference,brand,mpn,attributes,imageUrl,merchantShop,returnPolicy,shopId,delivery);
    }
    @com.fasterxml.jackson.annotation.JsonProperty("price")
    public BigDecimal price() {
        if (amountMinor == null || currency == null) return null;
        try {
            int scale = Currency.getInstance(currency).getDefaultFractionDigits();
            return scale < 0 ? null : BigDecimal.valueOf(amountMinor, scale);
        } catch (IllegalArgumentException ignored) { return null; }
    }

    public static Map<String, String> normalizedAttributes(Map<String, String> raw) {
        var fields = new java.util.LinkedHashMap<String, String>();
        raw.forEach((key, value) -> ProductMatch.attribute(fields, key, value));
        return Map.copyOf(fields);
    }

    public static String imageUrl(String raw) {
        String url = merchantUrl(raw);
        return url.isEmpty() ? null : url;
    }

    public static String merchantUrl(String raw) {
        try {
            URI uri = URI.create(raw);
            if ("https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null && uri.getUserInfo() == null) return raw;
        } catch (IllegalArgumentException ignored) { }
        return "";
    }
}
