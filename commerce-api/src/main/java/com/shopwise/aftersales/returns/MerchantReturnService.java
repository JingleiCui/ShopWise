package com.shopwise.aftersales.returns;

import com.shopwise.MerchantRegistry;
import com.shopwise.MerchantControls;
import com.shopwise.ShopifyRefundReceipts;
import com.shopwise.integrations.shopify.ShopifyGids;
import java.security.Principal;
import java.util.*;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

@Service
public class MerchantReturnService {
    public record Application(UUID requestId, String orderId, String lineId, int quantity, String reason) {}
    public record Decision(String note, String refundId) {}

    private final MerchantReturnRepository repository;
    private final ObjectMapper json;
    private final MerchantRegistry merchants;
    private final MerchantControls controls;
    private final org.springframework.transaction.support.TransactionTemplate transactions;
    private final ShopifyRefundReceipts receipts;

    MerchantReturnService(MerchantReturnRepository repository,ObjectMapper json,ShopifyRefundReceipts receipts,MerchantRegistry merchants,
                    MerchantControls controls, org.springframework.transaction.PlatformTransactionManager transactionManager) {
        this.repository=repository; this.json=json; this.receipts=receipts; this.merchants=merchants;
        this.controls=controls;
        this.transactions = new org.springframework.transaction.support.TransactionTemplate(transactionManager);
    }

    public List<Map<String,Object>> own(Principal buyer) {
        return own(buyer, merchants.selectedDomain(), null);
    }

    public List<Map<String,Object>> own(Principal buyer, String shop, String orderId) {
        return repository.own(buyer.getName(), shop, orderId);
    }

    public List<Map<String,Object>> queue(Principal staff) {
        String shop = merchants.selectedDomain();
        authorize(staff, shop);
        return repository.queue(shop);
    }

    @Transactional
    public Map<String,Object> open(Principal buyer,Application request) {
        String shop = merchants.selectedDomain();
        String reason=required(request.reason());
        if (request.requestId()==null || !ShopifyGids.matches(request.orderId(),"Order") || !ShopifyGids.matches(request.lineId(),"LineItem")
            || request.quantity()<1 || request.quantity()>999)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"请核对订单、商品和退货数量");
        var order = repository.lockOrder(shop, request.orderId(), buyer.getName());
        if (order.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND,"未找到此订单");
        var replay = repository.replay(shop, buyer.getName(), request.requestId());
        if (!replay.isEmpty()) {
            var prior=replay.get(0);
            if (request.orderId().equals(prior.get("orderId")) && request.lineId().equals(prior.get("lineId")) &&
                request.quantity()==((Number)prior.get("quantity")).intValue() && reason.equals(prior.get("reason"))) return prior;
            throw new ResponseStatusException(HttpStatus.CONFLICT,"此请求编号已使用");
        }
        if (controls.paused(shop))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "该商家暂由人工客服处理退货，请提交工单");
        var snapshot=json.readTree(order.get(0));
        int shipped = ReturnPolicy.shippedQuantity(snapshot, request.lineId());
        if (request.quantity() > remaining(shop, request.orderId(), request.lineId(), shipped))
            throw new ResponseStatusException(HttpStatus.CONFLICT,"可退数量不足，或商家尚未同步发货明细");
        int inserted = repository.insert(request.requestId(), shop, request.orderId(), buyer.getName(), request.lineId(), request.quantity(), reason);
        if (inserted!=1) throw new ResponseStatusException(HttpStatus.CONFLICT,"此请求编号已使用");
        repository.audit(request.requestId(),"REQUESTED",buyer.getName());
        return repository.view(shop, request.requestId());
    }

    public Map<String,Object> decide(Principal staff,UUID id,String action,Decision input) {
        String shop = merchants.selectedDomain();
        authorize(staff, shop);
        if ("reconcile".equals(action) && ShopifyGids.matches(input.refundId(), "Refund")) {
            var candidates = repository.reconcileCandidates(shop, id);
            if (!candidates.isEmpty()) {
                var row = candidates.get(0);
                if (!repository.hasReceipt(shop, input.refundId(), row))
                    receipts.refresh(shop, input.refundId(), (String) row.get("order_gid"),
                        (String) row.get("line_gid"), ((Number) row.get("quantity")).intValue());
            }
        }
        return transactions.execute(status -> decideLocked(shop, staff.getName(), id, action, input));
    }

    private Map<String,Object> decideLocked(String shop, String staff, UUID id, String action, Decision input) {
        String note=input.note()==null?null:required(input.note());
        var rows = repository.lockReturn(shop, id);
        if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND,"退货申请不存在");
        var current=rows.get(0);
        String from=(String)current.get("status");
        String to=switch(action) {
            case "approve" -> "APPROVED";
            case "decline" -> "DECLINED";
            case "receive" -> "RECEIVED";
            default -> "REFUNDED";
        };
        if (from.equals(to) && (!to.equals("REFUNDED") || Objects.equals(current.get("refund_id"),input.refundId()))) return repository.view(shop, id);
        switch(to) {
            case "APPROVED","DECLINED" -> require(from,"REQUESTED");
            case "RECEIVED" -> require(from,"APPROVED");
            case "REFUNDED" -> require(from,"RECEIVED");
            default -> throw new IllegalStateException();
        }
        String receipt=null;
        if ("REFUNDED".equals(to)) {
            receipt=input.refundId();
            if (!ShopifyGids.matches(receipt,"Refund") || !repository.hasReceipt(shop, receipt,current))
                throw new ResponseStatusException(HttpStatus.CONFLICT,"未找到与该商品及数量一致的已成功退款记录");
        }
        try {
            repository.update(shop, id, to, note, receipt);
        } catch(DuplicateKeyException conflict) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,"此退款记录已关联其他申请");
        }
        repository.audit(id,to,staff);
        return repository.view(shop, id);
    }

    public int remaining(String shop, String orderId, String lineId, int shipped) {
        return (int) Math.max(0, shipped - repository.consumedQuantity(shop, orderId, lineId));
    }

    private void authorize(Principal staff, String shop) {
        if (!repository.staffCanAccess(shop, staff.getName()))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,"没有此店铺的客服权限");
    }
    private static String required(String value) {
        if (value==null || value.isBlank() || value.strip().length()>800)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"请填写 1 至 800 字的说明");
        return value.strip();
    }
    private static void require(String current,String expected) {
        if (!expected.equals(current)) throw new ResponseStatusException(HttpStatus.CONFLICT,"当前申请状态无法执行此操作");
    }
}
