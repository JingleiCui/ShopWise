package com.shopwise;

import jakarta.servlet.http.HttpSession;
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
@RequestMapping("/api/v1/assistant/orders")
@Profile("!prod & !sandbox")
@ConditionalOnProperty(name = "SHOPWISE_LOCAL_FIXTURES", havingValue = "true")
class LocalAssistantActions {
  record Confirm(UUID taskId, UUID requestId, String lineId, int quantity, String reason) {}
  private final JdbcTemplate db;
  private final LocalCommerce commerce;
  private final LocalAfterSales afterSales;

  LocalAssistantActions(JdbcTemplate db, LocalCommerce commerce, LocalAfterSales afterSales) {
    this.db = db;
    this.commerce = commerce;
    this.afterSales = afterSales;
  }

  @PostMapping("/{id}/{action:returns|support}")
  @Transactional
  Map<String, Object> confirm(Authentication buyer, HttpSession session, @PathVariable String id,
                              @PathVariable String action, @RequestBody Confirm input) {
    String shop = db.queryForList("select shop_id from local_order where id=? and buyer=?", String.class,
        id, buyer.getName()).stream().findFirst().orElseThrow(LocalAssistantActions::missing);
    if (!(session.getAttribute(DiscoveryChat.PUBLIC_THREAD) instanceof UUID browserThread)
        || !DiscoveryChat.scopedThread(browserThread, shop).equals(input.taskId())
        || !id.equals(session.getAttribute("local-order/" + shop))) throw missing();
    var receipt = "returns".equals(action)
        ? afterSales.recordReturn(buyer, id, new LocalAfterSales.ReturnDraft(input.requestId(), input.lineId(), input.quantity(), input.reason()), input.taskId())
        : afterSales.recordSupport(buyer, id, new LocalAfterSales.SupportDraft(input.requestId(), input.reason(), input.lineId()), input.taskId());
    return Map.of("id", receipt.get("id"), "status", receipt.get("status"), "order", commerce.order(buyer, id));
  }

  private static ResponseStatusException missing() {
    return new ResponseStatusException(HttpStatus.NOT_FOUND, "请在对话中重新选择本人订单");
  }
}
