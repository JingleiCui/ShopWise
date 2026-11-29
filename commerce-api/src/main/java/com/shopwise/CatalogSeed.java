package com.shopwise;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

@Component
@org.springframework.context.annotation.Profile("!prod & !sandbox")
public class CatalogSeed implements ApplicationRunner {
  record Sku(String label, BigDecimal price, int stock) {}

  record Product(
      long sourceId,
      String source,
      String version,
      String sourceUrl,
      String sourceTitle,
      String title,
      String description,
      String category,
      String kind,
      String image,
      String sourceImage,
      Map<String, String> attributes,
      List<Sku> skus) {}

  private final JdbcTemplate db;
  private final ObjectMapper json;
  private final boolean demoOrders;

  CatalogSeed(JdbcTemplate db, ObjectMapper json, @Value("${SHOPWISE_DEMO_ORDERS:false}") boolean demoOrders) {
    this.db = db;
    this.json = json;
    this.demoOrders = demoOrders;
  }

  @Override
  @Transactional
  public void run(ApplicationArguments args) throws Exception {
    try (var input = new ClassPathResource("catalog.json").getInputStream()) {
      for (var p : json.readValue(input, new TypeReference<List<Product>>() {})) {
        db.update(
            """
insert into products(id,source,version,title,description,category,kind,image,source_image,attributes,source_url,source_title)
values(?,?,?,?,?,?,?,?,?,cast(? as jsonb),?,?)
on conflict(id) do update set source_url=excluded.source_url,source_title=excluded.source_title
where products.source_url is distinct from excluded.source_url or products.source_title is distinct from excluded.source_title
""",
            p.sourceId,
            p.source,
            p.version,
            p.title,
            p.description,
            p.category,
            p.kind,
            p.image,
            p.sourceImage,
            json.writeValueAsString(p.attributes),
            p.sourceUrl,
            p.sourceTitle);
        for (var s : p.skus)
          db.update(
              "insert into skus(product_id,label,price,stock) values(?,?,?,?) on"
                  + " conflict(product_id,label) do nothing",
              p.sourceId,
              s.label,
              s.price,
              s.stock);
      }
    }
    if (demoOrders) seedOrders();
  }

  private void seedOrders() {
    db.queryForList("select pg_advisory_xact_lock(2017426471)");
    var batch = db.queryForObject("select to_char(current_date, 'YYYYMMDD')", String.class);
    // Each buyer has a different example, while existing user-created orders remain untouched.
    seedOrder(batch, "buyer", "SHIPPED", "服饰", "2 hours");
    seedOrder(batch, "buyer", "COMPLETED", "家居", "1 hour");
    seedOrder(batch, "buyer", "PAID", "数码", "3 hours");
    seedOrder(batch, "buyer2", "COMPLETED", "服饰", "1 hour");
  }

  private void seedOrder(String batch, String buyer, String status, String category, String age) {
    String order = "SW-DEMO-" + buyer + "-" + status + "-" + batch;
    if (Boolean.TRUE.equals(db.queryForObject(
        "select exists(select 1 from orders where buyer=? and id like ? and created_at>now()-interval '5 days')",
        Boolean.class, buyer, "SW-DEMO-" + buyer + "-" + status + "-%"))) return;
    String quote = "Q-" + order;
    var stock = db.queryForList("""
        select s.id from skus s join products p on p.id=s.product_id
        where p.category=? and s.stock>0 order by s.id limit 1 for update of s
        """, Long.class, category);
    if (stock.isEmpty()) return;
    long sku = stock.get(0);
    db.update("insert into buyer_carts(buyer) values(?) on conflict do nothing", buyer);
    db.update("""
        insert into quotes(id,buyer,revision,expires_at,subtotal,shipping)
        select ?,?,0,now(),s.price,case when s.price<99 then 8 else 0 end
        from skus s where s.id=?
        """, quote, buyer, sku);
    db.update("""
        insert into quote_lines(quote_id,sku_id,title,label,price,quantity)
        select ?,s.id,p.title,s.label,s.price,1
        from skus s join products p on p.id=s.product_id where s.id=?
        """, quote, sku);
    db.update("update skus set stock=stock-1 where id=?", sku);
    db.update("""
        insert into orders(id,quote_id,buyer,status,created_at,expires_at,received_at,tracking)
        values(?,?,?,?,now()-cast(? as interval),now(),
               case when ?='COMPLETED' then now()-interval '30 minutes' end,
               case when ? in ('SHIPPED','COMPLETED') then ? end)
        """, order, quote, buyer, status, age, status, status, "DEMO-" + batch + "-" + buyer);
    db.update("insert into order_events(order_id,status,at) values(?,'PAID',now()-cast(? as interval))", order, age);
    if (!"PAID".equals(status))
      db.update("insert into order_events(order_id,status,at) values(?,'SHIPPED',now()-interval '45 minutes')", order);
    if ("COMPLETED".equals(status))
      db.update("insert into order_events(order_id,status,at) values(?,'COMPLETED',now()-interval '30 minutes')", order);
  }
}
