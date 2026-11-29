package com.shopwise;

import java.time.OffsetDateTime;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Component
class MerchantOrderProjection {
    private final JdbcTemplate db;
    private final ObjectMapper json;
    MerchantOrderProjection(JdbcTemplate db,ObjectMapper json) { this.db=db; this.json=json; }

    static String checkoutReference(JsonNode attributes,String keyField) {
        String reference = null;
        for (var attr : attributes) {
            if (!MerchantCheckout.ATTRIBUTION.equals(attr.path(keyField).asString(""))) continue;
            String value = attr.path("value").asString("");
            if (reference != null || !value.matches("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")) return null;
            reference = value;
        }
        return reference;
    }

    @Transactional
    public void store(String shop,String order,String customer,OffsetDateTime updated,String snapshot) {
        int applied = db.update("""
            insert into merchant_orders(shop,order_gid,customer_gid,source_updated,snapshot)
            values (?,?,?,?,cast(? as jsonb)) on conflict(shop,order_gid) do update
            set customer_gid=case when excluded.source_updated>merchant_orders.source_updated
                                  then excluded.customer_gid else merchant_orders.customer_gid end,
                source_updated=excluded.source_updated,
                snapshot=case when excluded.source_updated=merchant_orders.source_updated
                          then excluded.snapshot || merchant_orders.snapshot
                          else merchant_orders.snapshot || excluded.snapshot end
            where merchant_orders.source_updated<=excluded.source_updated
            """,shop,order,customer,updated,snapshot);
        if (applied == 0 || customer == null) return;
        var facts = json.readTree(snapshot);
        var reference = facts.path(MerchantCheckout.ATTRIBUTION).asString("");
        if (reference.isBlank() || !"paid".equals(facts.path("financial_status").asString(""))) return;
        db.update("""
            update merchant_checkout_attribution a set paid_order_gid=?, paid_at=?
            where a.reference=? and a.shop=? and a.customer_gid=? and a.eligible
                and a.handed_off_at<=? and a.handed_off_at + interval '7 days'>=?
                and a.paid_order_gid is null
                and not exists (select 1 from merchant_checkout_attribution seen
                                where seen.shop=a.shop and seen.paid_order_gid=?)
            """,order,updated,UUID.fromString(reference),shop,customer,updated,updated,order);
    }
}
