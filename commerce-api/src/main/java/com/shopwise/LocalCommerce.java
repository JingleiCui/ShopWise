package com.shopwise;

import com.shopwise.discovery.LocalCatalog;
import jakarta.servlet.http.HttpSession;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1/local")
@Profile("!prod & !sandbox")
@ConditionalOnProperty(name = "SHOPWISE_LOCAL_FIXTURES", havingValue = "true")
class LocalCommerce {
  private static final Pattern RETURN_ACTION = Pattern.compile("^(?:我(?:要|想)|帮我|申请|办理)?退货[。！!？?]?$|(?:这单|这笔|订单.*)(?:能退|要退|申请退货|想退)");
  private static final String RETURNABLE = """
      greatest(0, coalesce((select sum(quantity) from local_parcel p where p.order_id=l.order_id
        and p.line_id=l.id and p.status='DELIVERED' and clock_timestamp()<=p.checked_at+v.return_days*interval '1 day'),0)
        -coalesce((select sum(quantity) from local_return r where r.order_id=l.order_id and r.line_id=l.id
          and r.status in ('REQUESTED','APPROVED','RECEIVED')),0)
        -coalesce((select sum(quantity) from local_refund f where f.order_id=l.order_id and f.line_id=l.id and f.status='REFUNDED'),0))
      """;
  private static final String ORDER_FIELDS = """
      select o.id,o.shop_id as "shopId",s.name as "shopName",o.number,o.status,o.placed_at as "placedAt",
             o.currency,o.city,o.shipping_minor as "shippingMinor",o.total_minor as "totalMinor"
      from local_order o join local_shop s on s.id=o.shop_id
      """;

  private final JdbcTemplate db;
  private final LocalCatalog catalog;

  LocalCommerce(JdbcTemplate db, LocalCatalog catalog) {
    this.db = db;
    this.catalog = catalog;
  }

  @GetMapping("/shops")
  List<Map<String, Object>> shops() {
    return db.queryForList("select id,name,transactional from local_shop order by id");
  }

  @GetMapping("/offers")
  List<Map<String, Object>> offers(@RequestParam(defaultValue = "") String q,
                                   @RequestParam(defaultValue = "") String shopId,
                                   @RequestParam(defaultValue = "") String category) {
    if (q.length() > 120 || shopId.length() > 40 || category.length() > 40)
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "查询条件过长");
    return catalog.offers(q, shopId, category, "", 500);
  }

  @GetMapping("/orders")
  List<Map<String, Object>> orders(Authentication buyer, @RequestParam(defaultValue = "") String shopId) {
    return db.queryForList(ORDER_FIELDS + "where o.buyer=? and (?='' or o.shop_id=?) order by o.placed_at desc,o.id",
        buyer.getName(), shopId, shopId);
  }

  @GetMapping("/orders/{id}")
  Map<String, Object> order(Authentication buyer, @PathVariable String id) {
    return detail(db.queryForList(ORDER_FIELDS + "where o.buyer=? and o.id=?", buyer.getName(), id), id);
  }

  Map<String, Object> orderForShop(String shop, String id) {
    return detail(db.queryForList(ORDER_FIELDS + "where o.shop_id=? and o.id=?", shop, id), id);
  }

  private Map<String, Object> detail(List<Map<String, Object>> candidates, String id) {
    var order = candidates.stream()
        .findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "订单不存在"));
    order.put("lines", db.queryForList("""
        select l.id,l.sku_id as "skuId",l.title,l.variant,l.amount_minor as "amountMinor",l.quantity,
               l.policy_id as "policyId",v.return_days as "returnDays", %s as "returnableQuantity"
        from local_order_line l join local_policy v on v.id=l.policy_id where l.order_id=? order by l.id
        """.formatted(RETURNABLE), id));
    order.put("packages", db.queryForList("""
        select id,line_id as "lineId",quantity,status,tracking,checked_at as "checkedAt"
        from local_parcel where order_id=? order by id
        """, id));
    order.put("refunds", db.queryForList("""
        select id,line_id as "lineId",quantity,status,amount_minor as "amountMinor"
        from local_refund where order_id=? order by id
        """, id));
    order.put("returnCases", db.queryForList("""
        select id,line_id as "lineId",quantity,status,updated_at as "updatedAt"
        from local_return where order_id=? order by updated_at desc,id
        """, id));
    order.put("tickets", db.queryForList("""
        select id,reason,status,reply,line_id as "lineId",updated_at as "updatedAt" from local_ticket where order_id=? order by updated_at desc,id
        """, id));
    return order;
  }

  int returnable(String orderId, String lineId) {
    return db.queryForList("select " + RETURNABLE + " from local_order_line l join local_policy v on v.id=l.policy_id"
        + " where l.order_id=? and l.id=?", Integer.class, orderId, lineId).stream().findFirst().orElse(0);
  }

  static MerchantAssistant.Intent intent(String question) {
    return RETURN_ACTION.matcher(question.strip()).find() ? MerchantAssistant.Intent.RETURN : MerchantAssistant.intent(question);
  }

  Map<String, Object> assist(Authentication buyer, String shopId, String question, MerchantAssistant.Intent intent,
                             HttpSession session, UUID taskId) {
    var reply = new java.util.LinkedHashMap<String, Object>();
    reply.put("offers", List.of());
    reply.put("filters", Map.of());
    if (buyer == null) {
      reply.put("text", "登录后可以查看你在这家店的模拟订单。");
      reply.put("serviceAction", "login");
      return reply;
    }
    if (SessionController.staff(buyer)) {
      reply.put("text", "请使用买家账号查看订单。");
      return reply;
    }
    if (intent == MerchantAssistant.Intent.ACCOUNT) {
      reply.put("text", "当前模拟买家为 " + buyer.getName() + "。");
      return reply;
    }
    var owned = orders(buyer, shopId);
    String number = MerchantAssistant.orderNumber(question);
    if (number != null) owned = owned.stream().filter(row -> number.equals(row.get("number"))).toList();
    String selection = "local-order/" + shopId;
    if (number == null && !owned.isEmpty() && question.matches("(?s).*(最近|最新|上一单).*")) {
      owned = owned.subList(0,1);
    } else if (number == null && (intent != MerchantAssistant.Intent.ORDER || question.contains("这单"))) {
      var selected = owned.stream().filter(row -> row.get("id").equals(session.getAttribute(selection))).findFirst();
      if (selected.isPresent()) owned = List.of(selected.get());
    }
    if (owned.isEmpty()) {
      reply.put("text", "这家店没有符合条件的本人订单。");
    } else if (owned.size() == 1) {
      String id = (String) owned.get(0).get("id");
      session.setAttribute(selection, id);
      reply.put("text", switch (intent) {
        case HANDOFF -> "请核对这笔订单，并补充需要人工核实的问题。";
        case RETURN -> "请查看可退件数与订单政策，再确认退货。";
        default -> "以下是这笔模拟订单的记录。";
      });
      reply.put("localOrder", order(buyer, id));
      reply.put("localAction", Map.of("taskId", taskId, "preferred", intent.name()));
    } else {
      reply.put("text", "请选择要查看的订单。");
      reply.put("localOrders", owned.subList(0, Math.min(owned.size(), 10)));
    }
    return reply;
  }
}
