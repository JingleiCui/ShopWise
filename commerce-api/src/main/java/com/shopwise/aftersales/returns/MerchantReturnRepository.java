package com.shopwise.aftersales.returns;

import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
class MerchantReturnRepository {
    private final JdbcTemplate db;
    private static final String VIEW="""
        select r.id,r.order_gid as "orderId",r.line_gid as "lineId",r.quantity,r.reason,r.status,
          r.staff_note as "staffNote",r.created_at as "createdAt",r.updated_at as "updatedAt",
          r.refund_id as "refundId",receipt.amount as "refundAmount",receipt.currency as "refundCurrency",
          (select o.snapshot->>'name' from merchant_orders o where o.shop=r.shop and o.order_gid=r.order_gid) as "orderNumber"
        from merchant_return r left join merchant_refund_receipt receipt on receipt.shop=r.shop and receipt.id=r.refund_id
        """;

    MerchantReturnRepository(JdbcTemplate db) { this.db = db; }

    List<Map<String,Object>> own(String buyer, String shop, String orderId) {
        return db.queryForList(VIEW + """
            where r.shop=? and r.buyer=? and (cast(? as text) is null or r.order_gid=?)
              and exists (
                select 1 from merchant_orders o join merchant_binding b on b.shop=o.shop and b.customer_gid=o.customer_gid
                where o.shop=r.shop and o.order_gid=r.order_gid and b.buyer=r.buyer
              )
            order by r.created_at desc limit 50
            """,
            shop, buyer, orderId, orderId);
    }

    List<Map<String,Object>> queue(String shop) {
        return db.queryForList(VIEW+" where r.shop=? order by r.updated_at desc limit 100",shop);
    }

    List<String> lockOrder(String shop, String orderId, String buyer) {
        return db.queryForList("""
          select o.snapshot::text from merchant_orders o join merchant_binding b on b.shop=o.shop and b.customer_gid=o.customer_gid
          where o.shop=? and o.order_gid=? and b.buyer=? for update of o
          """,String.class,shop,orderId,buyer);
    }

    List<Map<String,Object>> replay(String shop, String buyer, UUID id) {
        return db.queryForList(VIEW+" where r.shop=? and r.buyer=? and r.id=?",shop,buyer,id);
    }

    int insert(UUID id, String shop, String orderId, String buyer, String lineId, int quantity, String reason) {
        return db.update("""
            insert into merchant_return(id,shop,order_gid,buyer,line_gid,quantity,reason)
            values (?,?,?,?,?,?,?) on conflict(id) do nothing
            """,id,shop,orderId,buyer,lineId,quantity,reason);
    }

    List<Map<String,Object>> reconcileCandidates(String shop, UUID id) {
        return db.queryForList("""
                select order_gid,line_gid,quantity,created_at from merchant_return where shop=? and id=? and status='RECEIVED'
                """, shop, id);
    }

    List<Map<String,Object>> lockReturn(String shop, UUID id) {
        return db.queryForList("select status,order_gid,line_gid,quantity,refund_id,created_at from merchant_return where shop=? and id=? for update",shop,id);
    }

    void update(String shop, UUID id, String state, String note, String receipt) {
        db.update("update merchant_return set status=?,staff_note=coalesce(?,staff_note),refund_id=?,updated_at=now() where shop=? and id=?",
                state,note,receipt,shop,id);
    }

    long consumedQuantity(String shop, String orderId, String lineId) {
        var held=db.queryForObject("""
            select coalesce(sum(quantity),0) from merchant_return
            where shop=? and order_gid=? and line_gid=? and status<>'DECLINED'
            """,Long.class,shop,orderId,lineId);
        var external=db.queryForObject("""
            select coalesce(sum(receipt.quantity),0) from merchant_refund_receipt receipt
            where receipt.shop=? and receipt.order_gid=? and receipt.line_gid=?
            and not exists(select 1 from merchant_return r where r.shop=receipt.shop and r.refund_id=receipt.id)
            """,Long.class,shop,orderId,lineId);
        return held + external;
    }

    boolean hasReceipt(String shop, String receipt,Map<String,Object> current) {
        return !db.queryForList("""
              select 1 from merchant_refund_receipt
              where shop=? and id=? and order_gid=? and line_gid=? and quantity=? and source_created_at>=?
              """,Integer.class,shop,receipt,current.get("order_gid"),current.get("line_gid"),current.get("quantity"),current.get("created_at")).isEmpty();
    }

    boolean staffCanAccess(String shop, String user) {
        return !db.queryForList("select 1 from merchant_staff where shop=? and username=?", Integer.class, shop, user).isEmpty();
    }
    void audit(UUID id,String status,String actor) {
        db.update("insert into merchant_return_event(return_id,status,actor) values (?,?,?)",id,status,actor);
    }
    Map<String,Object> view(String shop, UUID id) { return db.queryForMap(VIEW+" where r.id=? and r.shop=?",id,shop); }
}
