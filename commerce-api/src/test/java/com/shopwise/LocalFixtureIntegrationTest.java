package com.shopwise;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@SpringBootTest(properties = "SHOPWISE_LOCAL_FIXTURES=true")
@EnabledIfEnvironmentVariable(named = "SHOPWISE_DB_TESTS", matches = "true")
class LocalFixtureIntegrationTest {
  @Autowired LocalFixtureSeed fixtures;
  @Autowired JdbcTemplate db;
  @Autowired LocalCheckout checkout;
  @Autowired LocalAfterSales afterSales;

  @Test
  @Transactional
  void reimportKeepsIdsAndLiveInventory() throws Exception {
    var ids = db.queryForList("select id from local_sku order by id", String.class);
    assertEquals(306, ids.size());
    assertEquals(305, db.queryForObject("select count(*) from local_sku where stock>0", Integer.class));
    assertEquals(60, db.queryForObject("select count(*) from products where source='DummyJSON'", Integer.class));
    db.update("update local_sku set stock=2 where id='cedar-electronics-01-1'");

    fixtures.run(new DefaultApplicationArguments());

    assertEquals(ids, db.queryForList("select id from local_sku order by id", String.class));
    assertEquals(2, db.queryForObject("select stock from local_sku where id='cedar-electronics-01-1'", Integer.class));
    assertEquals(3, db.queryForObject("select count(*) from local_order where id in ('cedar-1001','harbor-1001','harbor-1002')", Integer.class));
    assertEquals(1, db.queryForObject("select count(*) from local_fixture_version", Integer.class));
  }

  @Test
  void concurrentConfirmationCreatesOneSimulatedPayment() throws Exception {
    var owner = UsernamePasswordAuthenticationToken.unauthenticated("quote-" + UUID.randomUUID(), "unused");
    var other = UsernamePasswordAuthenticationToken.unauthenticated("other", "unused");
    String sku = "cedar-office-04-2";
    int stock = db.queryForObject("select stock from local_sku where id=?", Integer.class, sku);
    var preview = new LocalCheckout.Preview(UUID.randomUUID(), sku, 1, "拉萨");
    var quote = checkout.quote(owner, preview);
    assertEquals(quote.id(), checkout.quote(owner, preview).id());
    assertEquals(4800, quote.shippingMinor());
    assertEquals(404, assertThrows(ResponseStatusException.class, () -> checkout.confirm(other, quote.id())).getStatusCode().value());
    var executor = Executors.newFixedThreadPool(2);
    try {
      var first = executor.submit(() -> checkout.confirm(owner, quote.id()));
      var second = executor.submit(() -> checkout.confirm(owner, quote.id()));
      String order = first.get(5, TimeUnit.SECONDS).orderId();
      assertEquals(order, second.get(5, TimeUnit.SECONDS).orderId());
      assertEquals(stock - 1, db.queryForObject("select stock from local_sku where id=?", Integer.class, sku));
      assertEquals(1, db.queryForObject("select count(*) from local_order_event where order_id=?", Integer.class, order));
      assertEquals("cedar-returns-v2", db.queryForObject("select policy_id from local_order_line where order_id=?", String.class, order));
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  @Transactional
  void rejectsPriceChangesAndReadOnlyShops() {
    var owner = UsernamePasswordAuthenticationToken.unauthenticated("quote-" + UUID.randomUUID(), "unused");
    String sku = "cedar-office-04-3";
    var quote = checkout.quote(owner, new LocalCheckout.Preview(UUID.randomUUID(), sku, 1, "杭州"));
    db.update("update local_sku set amount_minor=amount_minor+100 where id=?", sku);
    assertEquals(409, assertThrows(ResponseStatusException.class, () -> checkout.confirm(owner, quote.id())).getStatusCode().value());
    assertEquals(false, db.queryForObject("select valid from local_quote where id=?", Boolean.class, quote.id()));
    assertEquals(400, assertThrows(ResponseStatusException.class, () -> checkout.quote(owner,
        new LocalCheckout.Preview(UUID.randomUUID(), "field-office-04-3", 1, "杭州"))).getStatusCode().value());
  }

  @Test
  @Transactional
  void staleOrUnavailableQuotesCannotCreateOrders() {
    var owner = UsernamePasswordAuthenticationToken.unauthenticated("quote-" + UUID.randomUUID(), "unused");
    String sku = "cedar-office-03-1";
    var expiry = checkout.quote(owner, new LocalCheckout.Preview(UUID.randomUUID(), sku, 1, "杭州"));
    var soldOut = checkout.quote(owner, new LocalCheckout.Preview(UUID.randomUUID(), sku, 1, "杭州"));
    db.update("update local_quote set expires_at=clock_timestamp()-interval '1 second' where id=?", expiry.id());
    assertEquals(409, assertThrows(ResponseStatusException.class, () -> checkout.confirm(owner, expiry.id())).getStatusCode().value());
    db.update("update local_sku set stock=0 where id=?", sku);
    assertEquals(409, assertThrows(ResponseStatusException.class, () -> checkout.confirm(owner, soldOut.id())).getStatusCode().value());
    assertEquals(0, db.queryForObject("select count(*) from local_order where buyer=?", Integer.class, owner.getName()));
  }

  @Test
  @Transactional
  void splitFulfillmentAndPartialRefundKeepShopBoundaries() {
    var owner = UsernamePasswordAuthenticationToken.unauthenticated("return-" + UUID.randomUUID(), "unused");
    var staff = UsernamePasswordAuthenticationToken.unauthenticated("staff", "unused");
    var otherStaff = UsernamePasswordAuthenticationToken.unauthenticated("staff2", "unused");
    var quote = checkout.quote(owner, new LocalCheckout.Preview(UUID.randomUUID(), "cedar-office-02-1", 2, "杭州"));
    String order = checkout.confirm(owner, quote.id()).orderId();
    var first = new LocalAfterSales.Shipment(UUID.randomUUID(), "line-1", 1, "LOCAL-FIRST");
    var second = new LocalAfterSales.Shipment(UUID.randomUUID(), "line-1", 1, "LOCAL-SECOND");
    assertEquals(404, assertThrows(ResponseStatusException.class, () -> afterSales.ship(otherStaff, order, first)).getStatusCode().value());
    afterSales.ship(staff, order, first);
    assertEquals("PARTIALLY_SHIPPED", afterSales.receive(owner, order, first.requestId().toString()).get("status"));
    afterSales.ship(staff, order, second);
    assertEquals("COMPLETED", afterSales.receive(owner, order, second.requestId().toString()).get("status"));
    var request = new LocalAfterSales.ReturnDraft(UUID.randomUUID(), "line-1", 1, "尺码不合适");
    assertEquals("REQUESTED", afterSales.requestReturn(owner, order, request).get("status"));
    assertEquals(request.requestId(), afterSales.requestReturn(owner, order, request).get("id"));
    assertEquals(404, assertThrows(ResponseStatusException.class,
        () -> afterSales.action(otherStaff, request.requestId(), "approve")).getStatusCode().value());
    assertEquals(409, assertThrows(ResponseStatusException.class,
        () -> afterSales.action(staff, request.requestId(), "refund")).getStatusCode().value());
    afterSales.action(staff, request.requestId(), "approve");
    afterSales.action(staff, request.requestId(), "receive");
    afterSales.action(staff, request.requestId(), "refund");
    afterSales.action(staff, request.requestId(), "refund");
    assertEquals(quote.unitMinor(), db.queryForObject("select amount_minor from local_refund where order_id=?", Integer.class, order));
    assertEquals(4, db.queryForObject("select count(*) from local_return_event where return_id=?", Integer.class, request.requestId()));
    var ticket = new LocalAfterSales.SupportDraft(UUID.randomUUID(), "核对退款金额");
    assertEquals("OPEN", afterSales.support(owner, order, ticket).get("status"));
    assertEquals(ticket.requestId(), afterSales.support(owner, order, ticket).get("id"));
    var reply = new LocalAfterSales.StaffReply("已核对该订单的模拟退款回执");
    assertEquals(404, assertThrows(ResponseStatusException.class,
        () -> afterSales.ticketAction(otherStaff, ticket.requestId(), "reply", reply)).getStatusCode().value());
    assertEquals("ANSWERED", afterSales.ticketAction(staff, ticket.requestId(), "reply", reply).get("status"));
    assertEquals("CLOSED", afterSales.ticketAction(staff, ticket.requestId(), "close", null).get("status"));
    assertEquals("OPEN", afterSales.reopen(owner, order, ticket.requestId()).get("status"));
    assertEquals(4, db.queryForObject("select count(*) from local_ticket_event where ticket_id=?", Integer.class, ticket.requestId()));
  }
}
