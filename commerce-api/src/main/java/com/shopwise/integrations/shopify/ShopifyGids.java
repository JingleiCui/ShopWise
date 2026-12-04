package com.shopwise.integrations.shopify;

public final class ShopifyGids {
    private ShopifyGids() {}

    public static boolean matches(String value,String resource) {
        return value!=null && value.matches("gid://shopify/"+resource+"/[1-9][0-9]{0,19}");
    }
}
