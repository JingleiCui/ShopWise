package com.shopwise;

import com.shopwise.integrations.shopify.ShopifyGids;

import jakarta.servlet.http.*;
import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.*;

@RestController
@RequestMapping("/api/v1/assistant")
class DiscoveryChat {
    static final String PUBLIC_THREAD = DiscoveryChat.class.getName() + ".catalog";
    record OfferRef(String provider, String variantId, String shopId) {}
    static final String BOUND_SHOP = DiscoveryChat.class.getName() + ".boundShop";
    private static final String PENDING = DiscoveryChat.class.getName() + ".pending";
    record Turn(String message, List<OfferRef> references, UUID requestId, String shop, String orderId, String variantId, UUID taskId, String shopId) {}
    private record Pending(String buyer, String message, String shop, String orderId, String variantId, long expiresAt) implements java.io.Serializable {}
    private static final java.util.regex.Pattern PROVIDER = java.util.regex.Pattern.compile(
        "shopify|ebay|local|merchant-[a-z0-9][a-z0-9-]{0,62}\\.myshopify\\.com");

    private final URI endpoint;
    private final String key;
    private final ObjectMapper json;
    private final ConversationLocks locks;
    private final JdbcTemplate db;
    private final MerchantAssistant merchant;
    private final ObjectProvider<LocalCommerce> localCommerce;
    private final java.util.concurrent.Semaphore concurrent=new java.util.concurrent.Semaphore(20);
    private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(DiscoveryChat.class);
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    DiscoveryChat(@Value("${AGENT_URL:http://127.0.0.1:18082}") String url,@Value("${SERVICE_KEY:local-shopwise-agent}") String key,
                  ObjectMapper json,ConversationLocks locks,JdbcTemplate db,MerchantAssistant merchant,
                  ObjectProvider<LocalCommerce> localCommerce) {
        this.endpoint=URI.create(url+"/discovery/turn"); this.key=key; this.json=json; this.locks=locks; this.db=db;
        this.merchant=merchant;
        this.localCommerce=localCommerce;
    }

    @GetMapping("/tasks/{id}")
    JsonNode restore(HttpSession session, @PathVariable UUID id, @RequestParam(defaultValue="") String shopId,
                     HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        if (!(session.getAttribute(PUBLIC_THREAD) instanceof UUID thread) || !id.equals(scopedThread(thread, shopId)))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return db.queryForList("select result::text from assistant_public_task where id=? and updated_at>now()-interval '1 day'",
                String.class, id).stream().findFirst().map(json::readTree)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    static UUID scopedThread(UUID browserThread, String shopId) {
        return shopId.isEmpty() ? browserThread : UUID.nameUUIDFromBytes(
            (browserThread + "/" + shopId).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    @PostMapping(value="/resume", produces="text/event-stream")
    void resume(HttpSession session, Authentication buyer, HttpServletResponse response) throws IOException {
        Object previous = session.getAttribute(PENDING);
        Object merchant = session.getAttribute(BOUND_SHOP);
        if (buyer == null || !(previous instanceof Pending pending) || !(merchant instanceof String shop)
            || !buyer.getName().equals(pending.buyer()) || pending.expiresAt() < System.currentTimeMillis()
            || pending.shop() != null && !pending.shop().equals(shop)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "没有待继续的查询");
        }
        session.removeAttribute(PENDING);
        session.removeAttribute(BOUND_SHOP);
        turn(session, buyer, new Turn(pending.message(), List.of(), null, shop, pending.orderId(), pending.variantId(), null, null), response);
    }

    @PostMapping(value="/turn",produces="text/event-stream")
    void turn(HttpSession session,Authentication buyer,@RequestBody Turn input,HttpServletResponse response) throws IOException {
        if (input.message()==null || input.message().isBlank() || input.message().length()>400)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"请输入 1 至 400 字的购物需求");
        String shopId = input.shopId() == null ? "" : input.shopId();
        var local = shopId.isEmpty() ? null : localCommerce.getIfAvailable();
        if (!shopId.isEmpty() && (local == null || !shopId.matches("[a-z0-9]{1,40}") || !Boolean.TRUE.equals(db.queryForObject(
            "select exists(select 1 from local_shop where id=?)", Boolean.class, shopId))))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "无效的本地店铺");
        var references = input.references() == null ? List.<OfferRef>of() : input.references();
        if (references.size() > 4 || references.stream().anyMatch(ref -> ref == null
                || ref.provider() == null || !PROVIDER.matcher(ref.provider()).matches()
                || ref.variantId() == null || ref.variantId().isBlank() || ref.variantId().length() > 220
                || ("local".equals(ref.provider()) && ref.shopId() != null
                    && (!ref.shopId().matches("[a-z0-9]{1,40}") || !ref.variantId().startsWith(ref.shopId() + "-"))))
                || (!shopId.isEmpty() && references.stream().anyMatch(ref -> !"local".equals(ref.provider())
                    || !ref.variantId().startsWith(shopId + "-")))
                || references.stream().map(ref -> List.of(ref.provider(), ref.variantId())).distinct().count() != references.size()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"请选择最多 4 个不同的商品规格");
        }
        if (!shopId.isEmpty() && input.shop() != null
            || input.shop() != null && !input.shop().matches("[a-z0-9][a-z0-9-]{0,62}\\.myshopify\\.com")
            || input.orderId() != null && (!ShopifyGids.matches(input.orderId(), "Order") || input.shop() == null)
            || input.variantId() != null && (!ShopifyGids.matches(input.variantId(), "ProductVariant") || input.shop() == null))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择有效的商家订单");
        // Stable across replicas without disclosing the browser session identifier to the Agent.
        Object publicThread = session.getAttribute(PUBLIC_THREAD);
        UUID browserThread = publicThread instanceof UUID existing ? existing : UUID.nameUUIDFromBytes(
            ("discover/" + session.getId()).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        UUID thread = scopedThread(browserThread, shopId);
        if (input.taskId()!=null && !input.taskId().equals(thread))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "找不到该选购任务");
        if (publicThread == null) session.setAttribute(PUBLIC_THREAD, browserThread);
        var service = local == null ? MerchantAssistant.intent(input.message()) : LocalCommerce.intent(input.message());
        if (!concurrent.tryAcquire()) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,"导购繁忙，请稍后再试");
        String requestId=(input.requestId()==null ? UUID.randomUUID() : input.requestId()).toString();
        long started=System.nanoTime();
        String outcome="error";
        try {
            var admitted=db.queryForList("""
                insert into discovery_quota(bucket,minute,turns) values ('all',date_trunc('minute',now()),1)
                on conflict(bucket,minute) do update set turns=discovery_quota.turns+1 where discovery_quota.turns<120
                returning turns""",Integer.class);
            if (admitted.isEmpty()) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,"导购繁忙，请稍后再试");
            try(var guard=locks.acquire(thread)) {
                response.setHeader("X-Request-Id",requestId);
                response.setContentType("text/event-stream;charset=UTF-8"); response.setHeader("Cache-Control","no-store");
                response.setHeader("X-Accel-Buffering","no");
                var out=response.getWriter();
                var progress = service == null ? "正在按中国收货条件查找商品…" : "正在查询合作店服务…";
                out.print("event: status\ndata: "+json.writeValueAsString(Map.of("text", progress))+"\n\n");
                out.flush();
                try {
                    if (service != null) {
                        Object result;
                        if (local == null) {
                            var reply = merchant.answer(service, input.message(), buyer, session, input.shop(), input.orderId(), input.variantId());
                            if ("bind".equals(reply.serviceAction()) && buyer != null) {
                                session.removeAttribute(BOUND_SHOP);
                                session.setAttribute(PENDING, new Pending(buyer.getName(), input.message(),
                                    input.shop(), input.orderId(), input.variantId(), System.currentTimeMillis() + Duration.ofMinutes(8).toMillis()));
                            } else {
                                session.removeAttribute(PENDING);
                            }
                            result = reply;
                        } else {
                            result = local.assist(buyer, shopId, input.message(), service, session, thread);
                        }
                        outcome = "merchant_" + service.name().toLowerCase(Locale.ROOT);
                        out.print("event: message\ndata: "+json.writeValueAsString(result)+"\n\n");
                        return;
                    }
                    var req=HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(9)).header("Content-Type","application/json")
                        .header("X-Service-Key",key).header("X-Request-Id",requestId).POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(Map.of("threadId",thread,"message",input.message(),"references",references,"shopId",shopId)))).build();
                    var res=http.send(req,HttpResponse.BodyHandlers.ofString());
                    if (res.statusCode()!=200) throw new IOException("agent unavailable");
                    var result=(tools.jackson.databind.node.ObjectNode) json.readTree(res.body());
                    outcome=result.path("status").asString("ok");
                    result.put("taskId", thread.toString());
                    if (!shopId.isEmpty()) result.put("shopId", shopId);
                    if ("ok".equals(outcome)) {
                        var snapshot=json.createObjectNode().put("taskId", thread.toString()).put("text", "已恢复上次选购结果。");
                        if (!shopId.isEmpty()) snapshot.put("shopId", shopId);
                        for (String field : List.of("offers", "filters", "matches", "comparison", "evidence")) {
                            if (result.has(field)) snapshot.set(field, result.get(field));
                        }
                        db.update("""
                            insert into assistant_public_task(id,result) values(?,cast(? as jsonb))
                            on conflict(id) do update set result=excluded.result,updated_at=now()
                            """, thread, json.writeValueAsString(snapshot));
                    }
                    out.print("event: message\ndata: "+json.writeValueAsString(result)+"\n\n");
                } catch(InterruptedException e) {
                    Thread.currentThread().interrupt();
                    out.print("event: error\ndata: {\"message\":\"查询中断，请重试\"}\n\n");
                } catch(IOException e) {
                    out.print("event: error\ndata: {\"message\":\"导购服务暂不可用，可使用商品搜索\"}\n\n");
                } catch(ResponseStatusException e) {
                    out.print("event: error\ndata: " + json.writeValueAsString(Map.of("message", e.getReason() == null ? "查询失败" : e.getReason())) + "\n\n");
                } catch(org.springframework.dao.DataAccessException e) {
                    out.print("event: error\ndata: {\"message\":\"合作店记录暂时无法查询，请稍后重试\"}\n\n");
                }
            }
        } finally {
            concurrent.release();
            LOG.info("discovery requestId={} outcome={} durationMs={}",requestId,outcome,(System.nanoTime()-started)/1_000_000);
        }
    }
    @org.springframework.scheduling.annotation.Scheduled(fixedDelay=3600000)
    void removeOldCounters() {
        db.update("delete from discovery_quota where minute < now()-interval '1 day'");
        db.update("delete from assistant_public_task where updated_at < now()-interval '1 day'");
    }
}
