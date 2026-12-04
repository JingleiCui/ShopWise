package com.shopwise.aftersales.support;

import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
class MerchantSupportRepository {
    private final JdbcTemplate db;

    MerchantSupportRepository(JdbcTemplate db) { this.db = db; }

    List<Map<String,Object>> createOrFind(String shop, String buyer, UUID id, String orderId, String reason, String policy) {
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
            """,id,reason,policy,shop,orderId,buyer);
        return db.queryForList("""
            select id,status from merchant_support where id=? and shop=? and buyer=? and order_gid=? and reason=?
            """,id,shop,buyer,orderId,reason);
    }

    List<Map<String,Object>> own(String shop, String buyer) {
        return db.queryForList("""
            select id,order_gid as "orderId",reason,context,reply,status,created_at as "createdAt"
            from merchant_support ticket where shop=? and buyer=?
              and exists (
                select 1 from merchant_orders o join merchant_binding b on b.shop=o.shop and b.customer_gid=o.customer_gid
                where o.shop=ticket.shop and o.order_gid=ticket.order_gid and b.buyer=ticket.buyer
              )
            order by created_at desc limit 50
            """,shop,buyer);
    }

    List<Map<String,Object>> queue(String shop) {
        return db.queryForList("""
            select id,order_gid as "orderId",reason,context,reply,status,created_at as "createdAt"
            from merchant_support where shop=? order by (status='OPEN') desc,created_at desc limit 100
            """,shop);
    }

    int answer(String shop, UUID id, String message, String status) {
        return db.update("update merchant_support set reply=?,status=?,updated_at=now() where shop=? and id=? and status<>'CLOSED'",
            message,status,shop,id);
    }

    boolean staffCanAccess(String shop, String user) {
        return !db.queryForList("select 1 from merchant_staff where shop=? and username=?", Integer.class, shop, user).isEmpty();
    }
}
