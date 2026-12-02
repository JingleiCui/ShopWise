package com.shopwise;

import java.security.MessageDigest;
import java.util.HexFormat;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

@Component
@Profile("!prod & !sandbox")
@ConditionalOnProperty(name = "SHOPWISE_LOCAL_FIXTURES", havingValue = "true")
class LocalFixtureSeed implements ApplicationRunner {
  private final JdbcTemplate db;
  private final ObjectMapper json;

  LocalFixtureSeed(JdbcTemplate db, ObjectMapper json) {
    this.db = db;
    this.json = json;
  }

  @Override
  @Transactional
  public void run(ApplicationArguments args) throws Exception {
    byte[] bytes;
    try (var input = new ClassPathResource("local-fixtures.json").getInputStream()) {
      bytes = input.readAllBytes();
    }
    var data = json.readTree(bytes);
    String version = data.required("dataVersion").asString();
    String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    int inserted = db.update("insert into local_fixture_version values(?,?) on conflict do nothing", version, hash);
    if (inserted == 0) {
      var known = db.queryForObject("select sha256 from local_fixture_version where version=?", String.class, version);
      if (!hash.equals(known)) throw new IllegalStateException("Fixture version changed bytes: " + version);
      return;
    }
    for (var shop : data.required("shops")) {
      db.update("insert into local_shop values(?,?,?) on conflict(id) do nothing",
          shop.get("id").asString(), shop.get("name").asString(), shop.get("transactional").asBoolean());
    }
    for (var sku : data.required("skus")) {
      db.update("""
          insert into local_sku(id,shop_id,model,category,title,variant,currency,amount_minor,stock,
                                shipping_minor,remote_shipping_minor,delivery_days,checked_at)
          values(?,?,?,?,?,?,?,?,?,?,?,?,cast(? as timestamptz)) on conflict(id) do nothing
          """,
          sku.get("id").asString(), sku.get("shopId").asString(), sku.get("model").asString(),
          sku.get("category").asString(), sku.get("title").asString(), sku.get("variant").asString(),
          sku.get("currency").asString(), sku.get("amountMinor").asInt(), sku.get("stock").asInt(),
          sku.get("shippingMinor").asInt(), sku.get("remoteShippingMinor").asInt(), sku.get("deliveryDays").asInt(),
          sku.get("checkedAt").asString());
    }
    for (var policy : data.required("policies")) {
      db.update("insert into local_policy values(?,?,?,cast(? as timestamptz),cast(? as timestamptz)) on conflict(id) do nothing",
          policy.get("id").asString(), policy.get("shopId").asString(), policy.get("returnDays").asInt(),
          policy.get("startsAt").asString(), policy.get("endsAt").asString(null));
    }
    for (var order : data.required("orders")) {
      String id = order.get("id").asString();
      String shop = order.get("shopId").asString();
      db.update("insert into local_order values(?,?,?,?,?,cast(? as timestamptz),?,?,?,?) on conflict(id) do nothing",
          id, shop, order.get("buyer").asString(), order.get("number").asString(), order.get("status").asString(),
          order.get("placedAt").asString(), order.get("currency").asString(), order.get("city").asString(),
          order.get("shippingMinor").asInt(), order.get("totalMinor").asInt());
      for (var line : order.get("lines")) {
        db.update("insert into local_order_line values(?,?,?,?,?,?,?,?,?) on conflict(order_id,id) do nothing",
            id, line.get("id").asString(), shop, line.get("skuId").asString(), line.get("title").asString(),
            line.get("variant").asString(), line.get("amountMinor").asInt(), line.get("quantity").asInt(),
            line.get("policyId").asString());
      }
      for (var parcel : order.get("packages")) {
        db.update("insert into local_parcel values(?,?,?,?,?,?,cast(? as timestamptz)) on conflict(order_id,id) do nothing",
            id, parcel.get("id").asString(), parcel.get("lineId").asString(), parcel.get("quantity").asInt(),
            parcel.get("status").asString(), parcel.get("tracking").asString(null), parcel.get("checkedAt").asString());
      }
      for (var refund : order.get("refunds")) {
        db.update("insert into local_refund values(?,?,?,?,?,?) on conflict(order_id,id) do nothing",
            id, refund.get("id").asString(), refund.get("lineId").asString(), refund.get("quantity").asInt(),
            refund.get("amountMinor").asInt(), refund.get("status").asString());
      }
    }
  }
}
