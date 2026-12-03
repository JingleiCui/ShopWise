package com.shopwise;

import java.security.Principal;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1/merchant")
class MerchantSupport {
    record Request(UUID requestId,String orderId,String reason) {}
    record Answer(String message,boolean close) {}
    private final JdbcTemplate db;
    private final MerchantRegistry merchants;
    MerchantSupport(JdbcTemplate db,MerchantRegistry merchants) { this.db=db; this.merchants=merchants; }

    @PostMapping("/support")
    Map<String,Object> open(Principal buyer,@RequestBody Request request) {
        String shop = merchants.selectedDomain();
        String reason=validate(request.reason(),800);
        if (request.requestId()==null || request.orderId()==null || !request.orderId().matches("gid://shopify/Order/[0-9]+"))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"请提供订单和申请编号");
        var current = merchants.find(shop);
        String policy = current == null || current.returnPolicy().isBlank() ? "" : " · 商家政策：" + current.returnPolicy();
        db.update("""
            insert into merchant_support(id,shop,order_gid,buyer,reason,context)
            select ?,o.shop,o.order_gid,b.buyer,?,concat_ws(' · ',o.snapshot->>'name',
                case o.snapshot->>'fulfillment_status' when 'fulfilled' then '已发货'
                    when 'partial' then '部分发货' else '履约状态待确认' end,
                nullif((select string_agg(name,'、') from (
                    select left(value,200) as name from jsonb_array_elements_text(coalesce(o.snapshot->'productTitles','[]')) limit 3
                ) titles),'')) || ? from merchant_orders o join merchant_binding b
            on b.shop=o.shop and b.customer_gid=o.customer_gid
            where o.shop=? and o.order_gid=? and b.buyer=? on conflict(id) do nothing
            """,request.requestId(),reason,policy,shop,request.orderId(),buyer.getName());
        var matches=db.queryForList("""
            select id,status from merchant_support where id=? and shop=? and buyer=? and order_gid=? and reason=?
            """,request.requestId(),shop,buyer.getName(),request.orderId(),reason);
        if (matches.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND,"未找到可登记的本人订单");
        return matches.get(0);
    }

    @GetMapping("/support")
    List<Map<String,Object>> own(Principal buyer) {
        String shop = merchants.selectedDomain();
        return db.queryForList("""
            select id,order_gid as "orderId",reason,context,reply,status,created_at as "createdAt"
            from merchant_support ticket where shop=? and buyer=?
              and exists (
                select 1 from merchant_orders o join merchant_binding b on b.shop=o.shop and b.customer_gid=o.customer_gid
                where o.shop=ticket.shop and o.order_gid=ticket.order_gid and b.buyer=ticket.buyer
              )
            order by created_at desc limit 50
            """,shop,buyer.getName());
    }

    @GetMapping("/staff/support")
    List<Map<String,Object>> queue(Principal staff) {
        String shop = merchants.selectedDomain();
        authorize(staff, shop);
        return db.queryForList("""
            select id,order_gid as "orderId",reason,context,reply,status,created_at as "createdAt"
            from merchant_support where shop=? order by (status='OPEN') desc,created_at desc limit 100
            """,shop);
    }

    @PostMapping("/staff/support/{id}")
    Map<String,String> answer(Principal staff,@PathVariable UUID id,@RequestBody Answer answer) {
        String shop = merchants.selectedDomain();
        authorize(staff, shop);
        String status=answer.close()?"CLOSED":"ANSWERED";
        if (db.update("update merchant_support set reply=?,status=?,updated_at=now() where shop=? and id=? and status<>'CLOSED'",
            validate(answer.message(),1200),status,shop,id)!=1)
            throw new ResponseStatusException(HttpStatus.CONFLICT,"工单已关闭或不存在");
        return Map.of("status",status);
    }

    private static String validate(String value,int limit) {
        if(value==null || value.isBlank() || value.strip().length()>limit)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"请核对说明字数");
        return value.strip();
    }
    void authorize(Principal staff, String shop) {
        if(db.queryForList("select 1 from merchant_staff where shop=? and username=?",Integer.class,shop,staff.getName()).isEmpty())
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,"没有此店铺的客服权限");
    }
}
