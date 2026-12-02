package com.shopwise;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.Set;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1/local/quotes")
@Profile("!prod & !sandbox")
@ConditionalOnProperty(name = "SHOPWISE_LOCAL_FIXTURES", havingValue = "true")
class LocalCheckout {
  private static final Set<String> STANDARD = Set.of("杭州", "上海", "北京", "深圳");
  private static final Set<String> REMOTE = Set.of("拉萨", "乌鲁木齐");

  record Preview(UUID requestId, String skuId, int quantity, String city) {}
  record Receipt(UUID id, String shopId, String skuId, int quantity, String city, String currency,
                 int unitMinor, int shippingMinor, long totalMinor, OffsetDateTime expiresAt, String orderId) {}
  private record Sku(String id, String shopId, String title, String variant, String currency,
                     int price, int stock, int shipping, int remoteShipping, boolean transactional) {
    int fee(String city) { return REMOTE.contains(city) ? remoteShipping : shipping; }
  }

  private final JdbcTemplate db;
  LocalCheckout(JdbcTemplate db) { this.db = db; }

  @PostMapping
  @Transactional
  Receipt quote(Authentication buyer, @RequestBody Preview input) {
    if (input.requestId() == null || input.skuId() == null || input.skuId().length() > 120 || input.quantity() < 1
        || input.quantity() > 999 || input.city() == null || (!STANDARD.contains(input.city()) && !REMOTE.contains(input.city())))
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请核对规格、数量和配送城市");
    String owner = buyer.getName();
    var prior = db.query("select * from local_quote where buyer=? and request_id=?", LocalCheckout::receipt, owner, input.requestId());
    if (!prior.isEmpty()) return match(prior.get(0), input);
    var sku = sku(input.skuId());
    if (!sku.transactional) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "该店铺只展示商品");
    if (sku.stock < input.quantity()) throw conflict("库存不足，请重新选择数量");
    db.update("""
        insert into local_quote(id,buyer,request_id,shop_id,sku_id,quantity,city,currency,unit_minor,shipping_minor,expires_at)
        values(?,?,?,?,?,?,?,?,?,?,clock_timestamp()+interval '10 minutes') on conflict(buyer,request_id) do nothing
        """, UUID.randomUUID(), owner, input.requestId(), sku.shopId, sku.id, input.quantity(), input.city(), sku.currency,
        sku.price, sku.fee(input.city()));
    return match(db.query("select * from local_quote where buyer=? and request_id=?", LocalCheckout::receipt,
        owner, input.requestId()).get(0), input);
  }

  @PostMapping("/{id}/confirm")
  @Transactional(noRollbackFor = ResponseStatusException.class)
  Receipt confirm(Authentication buyer, @PathVariable UUID id) {
    var rows = db.query("select * from local_quote where id=? and buyer=? for update", LocalCheckout::receipt, id, buyer.getName());
    if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "报价不存在");
    Receipt quote = rows.get(0);
    if (quote.orderId() != null) return quote;
    var sku = sku(quote.skuId());
    boolean live = Boolean.TRUE.equals(db.queryForObject("select valid and expires_at>clock_timestamp() from local_quote where id=?",
        Boolean.class, id));
    if (!live || !sku.transactional || sku.stock < quote.quantity() || sku.price != quote.unitMinor()
        || !sku.currency.equals(quote.currency()) || sku.fee(quote.city()) != quote.shippingMinor()) {
      db.update("update local_quote set valid=false where id=?", id);
      throw conflict("报价已失效，请重新核对价格和库存");
    }
    var policies = db.queryForList("""
        select id from local_policy where shop_id=? and starts_at<=transaction_timestamp()
          and (ends_at is null or ends_at>transaction_timestamp()) limit 2
        """, String.class, quote.shopId());
    if (policies.size() != 1) throw conflict("购买适用政策需要核实");
    String orderId = "local-" + UUID.randomUUID();
    db.update("update local_sku set stock=stock-? where id=?", quote.quantity(), sku.id);
    db.update("""
        insert into local_order(id,shop_id,buyer,number,status,placed_at,currency,city,shipping_minor,total_minor)
        values(?,?,?,nextval('local_order_number')::text,'PAID',transaction_timestamp(),?,?,?,?)
        """, orderId, sku.shopId, buyer.getName(), sku.currency, quote.city(), quote.shippingMinor(), quote.totalMinor());
    db.update("insert into local_order_line values(?,?,?,?,?,?,?,?,?)", orderId, "line-1", sku.shopId, sku.id, sku.title,
        sku.variant, sku.price, quote.quantity(), policies.get(0));
    db.update("insert into local_order_event(order_id,type) values(?,'SIMULATED_PAYMENT')", orderId);
    db.update("update local_quote set order_id=? where id=?", orderId, id);
    return db.query("select * from local_quote where id=?", LocalCheckout::receipt, id).get(0);
  }

  private Sku sku(String id) {
    return db.query("""
        select k.*,s.transactional from local_sku k join local_shop s on s.id=k.shop_id where k.id=? for update of k
        """, (row, index) -> new Sku(row.getString("id"), row.getString("shop_id"), row.getString("title"),
        row.getString("variant"), row.getString("currency"), row.getInt("amount_minor"), row.getInt("stock"),
        row.getInt("shipping_minor"), row.getInt("remote_shipping_minor"), row.getBoolean("transactional")), id)
        .stream().findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "商品规格不存在"));
  }

  private static Receipt receipt(ResultSet row, int index) throws SQLException {
    int price = row.getInt("unit_minor"), quantity = row.getInt("quantity"), shipping = row.getInt("shipping_minor");
    return new Receipt(row.getObject("id", UUID.class), row.getString("shop_id"), row.getString("sku_id"), quantity,
        row.getString("city"), row.getString("currency"), price, shipping, (long) quantity * price + shipping,
        row.getObject("expires_at", OffsetDateTime.class), row.getString("order_id"));
  }

  private static Receipt match(Receipt quote, Preview input) {
    if (!quote.skuId().equals(input.skuId()) || quote.quantity() != input.quantity() || !quote.city().equals(input.city()))
      throw conflict("该请求编号已用于其他报价条件");
    return quote;
  }

  private static ResponseStatusException conflict(String message) {
    return new ResponseStatusException(HttpStatus.CONFLICT, message);
  }
}
