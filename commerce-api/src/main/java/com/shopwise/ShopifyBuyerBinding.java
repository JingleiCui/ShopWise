package com.shopwise;

import jakarta.servlet.http.*;
import java.io.IOException;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.Duration;
import java.util.*;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.*;

@RestController
@RequestMapping("/api/v1/merchant/binding")
class ShopifyBuyerBinding {
    private static final String RESUME = ShopifyBuyerBinding.class.getName() + ".resume";
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final MerchantRegistry merchants;
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final SecureRandom random=new SecureRandom();

    ShopifyBuyerBinding(JdbcTemplate db, ObjectMapper json, MerchantRegistry merchants) {
        this.db = db;
        this.json = json;
        this.merchants = merchants;
    }

    @GetMapping
    Map<String,Boolean> status(java.security.Principal buyer,HttpServletResponse response) {
        response.setHeader("Cache-Control","no-store");
        var selected = merchants.selected();
        return selected == null ? Map.of("enabled", false, "bound", false) : status(buyer, selected);
    }

    Map<String, Boolean> status(java.security.Principal buyer, MerchantRegistry.Merchant merchant) {
        boolean bound=!db.queryForList("select 1 from merchant_binding where shop=? and buyer=?",Integer.class,merchant.domain(),buyer.getName()).isEmpty();
        return Map.of("enabled", merchant.info().binding() || merchant.fixture(), "bound", bound);
    }

    @PostMapping("/start")
    Map<String,String> start(java.security.Principal buyer,HttpSession session,HttpServletResponse response,
                             @RequestParam(required=false) String resume) {
        response.setHeader("Cache-Control","no-store");
        var merchant = merchants.selected();
        if (merchant == null || merchant.authorize() == null && !merchant.fixture()) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"店铺身份绑定尚未开放");
        String state=secret(), verifier=secret();
        if ("assistant".equals(resume)) session.setAttribute(RESUME, state);
        db.update("""
            insert into merchant_binding_flow(state,buyer,session_id,verifier,expires_at,shop)
            values (?,?,?,?,now()+interval '8 minutes',?)
            """,state,buyer.getName(),session.getId(),verifier,merchant.domain());
        if (merchant.fixture())
            return Map.of("authorizationUrl", "/api/v1/merchant/binding/callback?state=" + state + "&code=local-fixture");
        String challenge=Base64.getUrlEncoder().withoutPadding().encodeToString(sha256(verifier));
        return Map.of("authorizationUrl",merchant.authorize()+"?"+form(Map.of("client_id",merchant.customerId(),"response_type","code",
            "redirect_uri",merchant.redirect(),"state",state,"scope","openid email customer-account-api:full",
            "code_challenge_method","S256","code_challenge",challenge,"nonce",secret())));
    }

    @GetMapping("/callback")
    ResponseEntity<Void> callback(@RequestParam String state,@RequestParam String code,java.security.Principal buyer,
                                  HttpSession session) throws IOException,InterruptedException {
        if (!state.matches("[A-Za-z0-9_-]{43}") || code.length()>4096)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"身份绑定请求已失效");
        var existing=db.queryForList("""
            delete from merchant_binding_flow where state=? and buyer=? and session_id=? and expires_at>now()
            returning verifier,shop
            """,state,buyer.getName(),session.getId());
        if (existing.isEmpty()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"身份绑定请求已失效");
        var flow = existing.get(0);
        var merchant = merchants.resolve((String) flow.get("shop"));
        if (merchant == null || flow.get("shop") == null)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"身份绑定请求已失效");
        String gid;
        if (merchant.fixture()) {
            if (!"local-fixture".equals(code) || !Set.of("buyer", "buyer2").contains(buyer.getName()))
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "样例买家身份无效");
            gid = buyer.getName().equals("buyer") ? ProductFixtures.MAIN_CUSTOMER : ProductFixtures.OTHER_CUSTOMER;
        } else {
            if (merchant.customerToken() == null)
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"身份绑定请求已失效");
            var issued=send(merchant.customerToken(),"application/x-www-form-urlencoded",form(Map.of(
                "client_id",merchant.customerId(),"grant_type","authorization_code", "redirect_uri",merchant.redirect(),
                "code",code,"code_verifier",(String) flow.get("verifier"))),null);
            String access=issued.path("access_token").asString("");
            if (access.isBlank()) throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,"商家身份校验失败");
            var profile=send(merchant.customerGraphql(),"application/json",json.writeValueAsString(Map.of("query","query { customer { id } }")),access);
            gid=profile.path("data").path("customer").path("id").asString("");
        }
        if (!gid.matches("gid://shopify/Customer/[0-9]+")) throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,"无法核实商家买家身份");
        try {
            int inserted=db.update("""
                insert into merchant_binding(shop,buyer,customer_gid) values (?,?,?)
                on conflict(shop,buyer) do update set customer_gid=excluded.customer_gid
                where merchant_binding.customer_gid=excluded.customer_gid
                """,merchant.domain(),buyer.getName(),gid);
            if (inserted==0) throw new ResponseStatusException(HttpStatus.CONFLICT,"账户已绑定另一商家身份");
        } catch(DuplicateKeyException conflict) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,"该商家身份已绑定其他账户");
        }
        boolean resumeAssistant = state.equals(session.getAttribute(RESUME));
        if (resumeAssistant) {
            session.removeAttribute(RESUME);
            session.setAttribute(DiscoveryChat.BOUND_SHOP, merchant.domain());
        }
        return ResponseEntity.status(HttpStatus.SEE_OTHER)
            .location(URI.create(resumeAssistant ? "/#/discover?assistant=1" : "/#/merchant?shop="+merchant.domain()))
            .cacheControl(CacheControl.noStore()).build();
    }

    @DeleteMapping
    void unlink(java.security.Principal buyer,HttpSession session) {
        String shop = merchants.selectedDomain();
        db.update("delete from merchant_binding_flow where shop=? and buyer=? and session_id=?",shop,buyer.getName(),session.getId());
        db.update("delete from merchant_binding where shop=? and buyer=?",shop,buyer.getName());
    }
    @Scheduled(fixedDelay=3600000)
    void expire() { db.update("delete from merchant_binding_flow where expires_at<now()"); }

    private JsonNode send(URI endpoint,String type,String payload,String access) throws IOException,InterruptedException {
        var request=HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(6))
            .header("Content-Type",type).header("User-Agent","ShopWise/1.0").POST(HttpRequest.BodyPublishers.ofString(payload));
        if (access!=null) request.header("Authorization",access);
        var result=http.send(request.build(),HttpResponse.BodyHandlers.ofString());
        if (result.statusCode()!=200) throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,"商家身份服务暂不可用");
        return json.readTree(result.body());
    }
    private String secret() {
        byte[] bytes=new byte[32]; random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
    private static byte[] sha256(String value) {
        try { return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.US_ASCII)); }
        catch(NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
    private static String form(Map<String,String> parameters) {
        return parameters.entrySet().stream().map(e->URLEncoder.encode(e.getKey(),StandardCharsets.UTF_8)+"="+
            URLEncoder.encode(e.getValue(),StandardCharsets.UTF_8)).collect(java.util.stream.Collectors.joining("&"));
    }
}
