package com.shopwise;

import java.util.List;
import java.util.Map;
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
@RequestMapping("/api/v1/local")
@Profile("!prod & !sandbox")
@ConditionalOnProperty(name = "SHOPWISE_LOCAL_FIXTURES", havingValue = "true")
class LocalAfterSales {
  record Shipment(UUID requestId, String lineId, int quantity, String tracking) {}
  record ReturnDraft(UUID requestId, String lineId, int quantity, String reason) {}
  record SupportDraft(UUID requestId, String reason, String lineId) {
    SupportDraft(UUID requestId, String reason) { this(requestId, reason, null); }
  }
  record StaffReply(String reply) {}
  private static final Map<String, String> SHOPS_BY_STAFF = Map.of("staff", "cedar", "staff2", "harbor");
  private final JdbcTemplate db;
  private final LocalCommerce commerce;

  LocalAfterSales(JdbcTemplate db, LocalCommerce commerce) { this.db = db; this.commerce = commerce; }

  @GetMapping("/staff/orders")
  List<Map<String, Object>> staffOrders(Authentication staff) {
    return db.queryForList("select id,number,status,city from local_order where shop_id=? order by placed_at desc,id", shop(staff));
  }

  @GetMapping("/staff/orders/{id}")
  Map<String, Object> staffOrder(Authentication staff, @PathVariable String id) {
    return commerce.orderForShop(shop(staff), id);
  }

  @PostMapping("/staff/orders/{id}/ship")
  @Transactional
  Map<String, Object> ship(Authentication staff, @PathVariable String id, @RequestBody Shipment input) {
    if (input.requestId() == null || input.lineId() == null || input.quantity() < 1 || input.tracking() == null
        || input.tracking().isBlank() || input.tracking().length() > 100) throw bad("请核对包裹和运单");
    lockOrder(id, "shop_id", shop(staff));
    String parcel = input.requestId().toString();
    var prior = db.queryForList("select id,line_id,quantity,tracking,status from local_parcel where order_id=? and id=?", id, parcel);
    if (!prior.isEmpty()) {
      var current = prior.get(0);
      if (!current.get("line_id").equals(input.lineId()) || !current.get("quantity").equals(input.quantity())
          || !input.tracking().equals(current.get("tracking"))) throw conflict("请求编号已用于其他包裹");
      return current;
    }
    var line = one("select quantity from local_order_line where order_id=? and id=?", id, input.lineId());
    int allocated = db.queryForObject("select coalesce(sum(quantity),0) from local_parcel where order_id=? and line_id=?",
        Integer.class, id, input.lineId());
    if (input.quantity() > (int) line.get("quantity") - allocated) throw conflict("包裹数量超过未分配的商品数量");
    var result = one("""
        insert into local_parcel(order_id,id,line_id,quantity,status,tracking,checked_at)
        values(?,?,?,?,'IN_TRANSIT',?,clock_timestamp()) returning id,line_id,quantity,tracking,status
        """, id, parcel, input.lineId(), input.quantity(), input.tracking());
    updateFulfillment(id);
    return result;
  }

  @PostMapping("/orders/{id}/parcels/{parcel}/receive")
  @Transactional
  Map<String, Object> receive(Authentication buyer, @PathVariable String id, @PathVariable String parcel) {
    lockOrder(id, "buyer", buyer.getName());
    var current = one("select status from local_parcel where order_id=? and id=?", id, parcel);
    if ("DELIVERED".equals(current.get("status"))) return commerce.order(buyer, id);
    if (!"IN_TRANSIT".equals(current.get("status"))) throw conflict("该包裹尚未发货");
    db.update("update local_parcel set status='DELIVERED',checked_at=clock_timestamp() where order_id=? and id=?", id, parcel);
    updateFulfillment(id);
    return commerce.order(buyer, id);
  }

  @PostMapping("/orders/{id}/returns")
  @Transactional
  Map<String, Object> requestReturn(Authentication buyer, @PathVariable String id, @RequestBody ReturnDraft input) {
    return recordReturn(buyer, id, input, null);
  }

  Map<String, Object> recordReturn(Authentication buyer, String id, ReturnDraft input, UUID taskId) {
    if (input.requestId() == null || input.lineId() == null || input.quantity() < 1 || input.reason() == null
        || input.reason().isBlank() || input.reason().length() > 800) throw bad("请核对退货数量和原因");
    lockOrder(id, "buyer", buyer.getName());
    var prior = db.queryForList("select * from local_return where id=? and order_id=?", input.requestId(), id);
    if (!prior.isEmpty()) {
      var found = prior.get(0);
      if (!found.get("line_id").equals(input.lineId()) || !found.get("quantity").equals(input.quantity())
          || !found.get("reason").equals(input.reason()) || !java.util.Objects.equals(found.get("assistant_task_id"), taskId))
        throw conflict("请求编号已用于其他售后条件");
      return found;
    }
    if (input.quantity() > commerce.returnable(id, input.lineId()))
      throw conflict("该规格没有足够的可退件数，请核对收货状态和订单政策");
    var result = db.queryForList("""
        insert into local_return(id,order_id,line_id,quantity,reason,status,assistant_task_id)
        values(?,?,?,?,?,'REQUESTED',?) on conflict(id) do nothing returning *
        """, input.requestId(), id, input.lineId(), input.quantity(), input.reason(), taskId);
    if (result.isEmpty()) throw conflict("该请求编号已使用");
    event(input.requestId(), "REQUESTED");
    return result.get(0);
  }

  @GetMapping("/staff/returns")
  List<Map<String, Object>> staffReturns(Authentication staff) {
    return db.queryForList("""
        select r.*,o.number from local_return r join local_order o on o.id=r.order_id
        where o.shop_id=? order by r.updated_at desc,r.id
        """, shop(staff));
  }

  @PostMapping("/staff/returns/{id}/{action:approve|decline|receive|refund}")
  @Transactional
  Map<String, Object> action(Authentication staff, @PathVariable UUID id, @PathVariable String action) {
    var current = one("""
        select r.* from local_return r join local_order o on o.id=r.order_id where r.id=? and o.shop_id=? for update of o,r
        """, id, shop(staff));
    String previous = (String) current.get("status");
    String next = switch (action) {
      case "approve" -> "APPROVED";
      case "decline" -> "DECLINED";
      case "receive" -> "RECEIVED";
      case "refund" -> "REFUNDED";
      default -> throw bad("未知售后操作");
    };
    if (previous.equals(next)) return current;
    if (!(switch (next) {
      case "APPROVED", "DECLINED" -> "REQUESTED".equals(previous);
      case "RECEIVED" -> "APPROVED".equals(previous);
      case "REFUNDED" -> "RECEIVED".equals(previous);
      default -> false;
    })) throw conflict("当前售后状态无法执行此操作");
    if ("REFUNDED".equals(next)) db.update("""
        insert into local_refund(order_id,id,line_id,quantity,amount_minor,status)
        select r.order_id,r.id::text,r.line_id,r.quantity,r.quantity*l.amount_minor,'REFUNDED'
        from local_return r join local_order_line l on l.order_id=r.order_id and l.id=r.line_id where r.id=?
        """, id);
    event(id, next);
    return one("update local_return set status=?,updated_at=now() where id=? returning *", next, id);
  }

  @PostMapping("/orders/{id}/support")
  @Transactional
  Map<String, Object> support(Authentication buyer, @PathVariable String id, @RequestBody SupportDraft input) {
    return recordSupport(buyer, id, input, null);
  }

  Map<String, Object> recordSupport(Authentication buyer, String id, SupportDraft input, UUID taskId) {
    if (input.requestId() == null || input.reason() == null || input.reason().isBlank() || input.reason().length() > 800)
      throw bad("请填写需要人工核实的问题");
    lockOrder(id, "buyer", buyer.getName());
    if (input.lineId() != null) one("select id from local_order_line where order_id=? and id=?", id, input.lineId());
    var inserted = db.queryForList("""
        insert into local_ticket(id,order_id,reason,status,line_id,assistant_task_id)
        values(?,?,?,'OPEN',?,?) on conflict(id) do nothing returning *
        """, input.requestId(), id, input.reason(), input.lineId(), taskId);
    if (!inserted.isEmpty()) {
      ticketEvent(input.requestId(), "OPEN");
      return inserted.get(0);
    }
    var existing = one("select * from local_ticket where id=? and order_id=?", input.requestId(), id);
    if (!input.reason().equals(existing.get("reason")) || !java.util.Objects.equals(input.lineId(), existing.get("line_id"))
        || !java.util.Objects.equals(taskId, existing.get("assistant_task_id"))) throw conflict("请求编号已用于其他问题");
    return existing;
  }

  @GetMapping("/staff/support")
  List<Map<String, Object>> tickets(Authentication staff) {
    return db.queryForList("""
        select t.id,o.id as "orderId",o.number,o.status as "orderStatus",t.reason,t.status,t.reply,t.line_id as "lineId"
        from local_ticket t join local_order o on o.id=t.order_id where o.shop_id=? order by t.updated_at desc,t.id
        """, shop(staff));
  }

  @PostMapping("/staff/support/{id}/{action:reply|close}")
  @Transactional
  Map<String, Object> ticketAction(Authentication staff, @PathVariable UUID id, @PathVariable String action,
                                   @RequestBody(required=false) StaffReply data) {
    var ticket = one("""
        select t.* from local_ticket t join local_order o on o.id=t.order_id where t.id=? and o.shop_id=? for update of t
        """, id, shop(staff));
    String previous = (String) ticket.get("status");
    if ("close".equals(action)) {
      if ("CLOSED".equals(previous)) return ticket;
      if (!"ANSWERED".equals(previous)) throw conflict("请先回复买家");
      ticketEvent(id, "CLOSED");
      return one("update local_ticket set status='CLOSED',updated_at=now() where id=? returning *", id);
    }
    if (data == null || data.reply() == null || data.reply().isBlank() || data.reply().length() > 800)
      throw bad("请填写回复");
    if ("CLOSED".equals(previous)) throw conflict("工单已关闭");
    if ("ANSWERED".equals(previous) && data.reply().equals(ticket.get("reply"))) return ticket;
    ticketEvent(id, "ANSWERED");
    return one("update local_ticket set status='ANSWERED',reply=?,updated_at=now() where id=? returning *", data.reply(), id);
  }

  @PostMapping("/orders/{order}/support/{id}/reopen")
  @Transactional
  Map<String, Object> reopen(Authentication buyer, @PathVariable String order, @PathVariable UUID id) {
    lockOrder(order, "buyer", buyer.getName());
    var ticket = one("select * from local_ticket where id=? and order_id=? for update", id, order);
    if ("OPEN".equals(ticket.get("status"))) return ticket;
    ticketEvent(id, "REOPENED");
    return one("update local_ticket set status='OPEN',updated_at=now() where id=? returning *", id);
  }

  private void ticketEvent(UUID id, String action) {
    db.update("insert into local_ticket_event(ticket_id,action) values(?,?)", id, action);
  }

  private void lockOrder(String id, String scope, String owner) {
    String query = "buyer".equals(scope) ? "select id from local_order where id=? and buyer=? for update"
        : "select id from local_order where id=? and shop_id=? for update";
    one(query, id, owner);
  }

  private void updateFulfillment(String id) {
    db.update("""
        update local_order set status=case
          when (select coalesce(sum(quantity),0) from local_parcel where order_id=? and status='DELIVERED')
            =(select sum(quantity) from local_order_line where order_id=?) then 'COMPLETED'
          when (select coalesce(sum(quantity),0) from local_parcel where order_id=? and status in ('IN_TRANSIT','DELIVERED'))
            =(select sum(quantity) from local_order_line where order_id=?) then 'SHIPPED'
          else 'PARTIALLY_SHIPPED' end where id=?
        """, id, id, id, id, id);
  }

  private void event(UUID id, String status) {
    db.update("insert into local_return_event(return_id,status) values(?,?)", id, status);
  }

  private Map<String, Object> one(String sql, Object... params) {
    return db.queryForList(sql, params).stream().findFirst().orElseThrow(() ->
        new ResponseStatusException(HttpStatus.NOT_FOUND, "找不到该业务记录"));
  }

  private static String shop(Authentication staff) {
    String shop = SHOPS_BY_STAFF.get(staff.getName());
    if (shop == null) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "店员未分配店铺");
    return shop;
  }

  private static ResponseStatusException bad(String message) { return new ResponseStatusException(HttpStatus.BAD_REQUEST, message); }
  private static ResponseStatusException conflict(String message) { return new ResponseStatusException(HttpStatus.CONFLICT, message); }
}
