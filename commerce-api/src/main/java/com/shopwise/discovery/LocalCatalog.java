package com.shopwise.discovery;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
@Profile("!prod & !sandbox")
@ConditionalOnProperty(name = "SHOPWISE_LOCAL_FIXTURES", havingValue = "true")
public class LocalCatalog implements CatalogProvider {
  private static final Map<String, String> TERMS = Map.ofEntries(
      Map.entry("desk lamp", "阅读灯"), Map.entry("headphones", "耳机"), Map.entry("backpack", "背包"),
      Map.entry("charger", "充电器"), Map.entry("storage box", "收纳盒"), Map.entry("insulated cup", "保温杯"),
      Map.entry("yoga mat", "瑜伽垫"),
      Map.entry("desk lamp reading", "阅读灯"), Map.entry("headphones wireless", "无线耳机"),
      Map.entry("keyboard", "键盘"), Map.entry("mouse", "鼠标"), Map.entry("coat", "外套"),
      Map.entry("jacket", "外套"));
  private final JdbcTemplate db;

  LocalCatalog(JdbcTemplate db) {
    this.db = db;
  }

  public List<Map<String, Object>> offers(String query, String shopId, String category, String id, int limit) {
    return db.queryForList("""
        select k.id,k.shop_id as "shopId",s.name as "shopName",s.transactional,k.model,k.category,k.title,k.variant,
               k.currency,k.amount_minor as "amountMinor",k.stock,k.shipping_minor as "shippingMinor",
               k.remote_shipping_minor as "remoteShippingMinor",k.delivery_days as "deliveryDays",k.checked_at as "checkedAt"
        from local_sku k join local_shop s on s.id=k.shop_id
        where (?='' or k.shop_id=?) and (?='' or k.category=?) and (?='' or k.id=?)
           and position(lower(?) in lower(concat_ws(' ',k.title,k.variant,k.model,k.category,k.id)))>0
        order by k.title,k.model,k.amount_minor,k.id limit ?
        """, shopId, shopId, category, category, id, id, query.strip(), limit);
  }

  @Override public String name() { return "local"; }
  @Override public boolean enabled() { return true; }

  @Override
  public List<Offer> search(String query) {
    return search(query, "");
  }

  List<Offer> search(String query, String shopId) {
    String keyword = TERMS.getOrDefault(query.strip().toLowerCase(Locale.ROOT), query);
    return offers(keyword, shopId, "", "", 36).stream().map(this::offer).toList();
  }

  @Override
  public List<Offer> lookup(String id) {
    return offers("", "", "", id, 1).stream().map(this::offer).toList();
  }

  @Override public List<Offer> details(String id) { return lookup(id); }

  private Offer offer(Map<String, Object> row) {
    String variantId = (String) row.get("id");
    String model = (String) row.get("model");
    String shopId = (String) row.get("shopId");
    return new Offer(name(), shopId + "/" + model, variantId, (String) row.get("title"),
        (String) row.get("variant"), (String) row.get("shopName"), "", (String) row.get("currency"),
        ((Number) row.get("amountMinor")).longValue(), "CN", ((Number) row.get("stock")).intValue() > 0,
        Instant.now(), "NEW", null, null, "shopwise-fixture", model, Map.of("型号", model), null, null, null, shopId,
        new Offer.Delivery((int) row.get("shippingMinor"), (int) row.get("remoteShippingMinor"), (int) row.get("deliveryDays")));
  }
}
