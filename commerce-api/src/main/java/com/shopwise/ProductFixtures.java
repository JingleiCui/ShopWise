package com.shopwise;

import java.time.OffsetDateTime;
import java.util.Map;
import java.util.List;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

@Component
@Profile("product-fixture & !sandbox & !prod")
class ProductFixtures implements ApplicationRunner {
    static final String A = "lantern-a.myshopify.com", B = "lantern-b.myshopify.com";
    static final String MAIN_CUSTOMER = "gid://shopify/Customer/301", OTHER_CUSTOMER = "gid://shopify/Customer/302";
    private final JdbcTemplate db;
    private final ObjectMapper json;

    ProductFixtures(JdbcTemplate db, ObjectMapper json) { this.db = db; this.json = json; }

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        for (String user : List.of("buyer", "buyer2", "staff"))
            db.update("insert into users(username,password) values (?,'fixture') on conflict do nothing", user);
        db.update("insert into merchant_staff(shop,username) values (?,'staff') on conflict do nothing", B);
        db.update("insert into merchant_binding(shop,buyer,customer_gid) values (?,'buyer',?), (?,'buyer2',?) on conflict do nothing",
            A, MAIN_CUSTOMER, B, OTHER_CUSTOMER);
        order(A, MAIN_CUSTOMER, "800", "#SW1001", "A-ONLY", "玄黑台灯");
        order(B, MAIN_CUSTOMER, "800", "#SW1001", "B-ONLY", "晴光阅读灯");
        order(B, OTHER_CUSTOMER, "801", "#SW1002", "B-PRIVATE", "深蓝阅读灯");
    }

    private void order(String shop, String customer, String id, String number, String tracking, String title) {
        String snapshot = json.writeValueAsString(Map.of("name", number, "created_at", OffsetDateTime.now().minusDays(1).toString(),
            "financial_status", "paid", "fulfillment_status", "fulfilled", "productTitles", List.of(title), "productVariants", List.of("gid://shopify/ProductVariant/101"),
            "fulfillments", List.of(Map.of("status", "success", "tracking_company", "测试物流", "tracking_number", tracking)),
            "returnableLines", List.of(Map.of("id", "gid://shopify/LineItem/501", "title", title, "quantity", 2))));
        db.update("""
            insert into merchant_orders(shop,order_gid,customer_gid,source_updated,snapshot)
            values (?,?,?,now(),cast(? as jsonb)) on conflict do nothing
            """, shop, "gid://shopify/Order/" + id, customer, snapshot);
    }
}
