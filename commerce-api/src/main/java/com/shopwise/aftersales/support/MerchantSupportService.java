package com.shopwise.aftersales.support;

import com.shopwise.MerchantRegistry;
import java.security.Principal;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
public class MerchantSupportService {
    public record Request(UUID requestId, String orderId, String reason) {}
    public record Answer(String message, boolean close) {}

    private final MerchantSupportRepository repository;
    private final MerchantRegistry merchants;

    MerchantSupportService(MerchantSupportRepository repository, MerchantRegistry merchants) {
        this.repository = repository;
        this.merchants = merchants;
    }

    public Map<String,Object> open(Principal buyer, Request request) {
        String shop = merchants.selectedDomain();
        String reason = validate(request.reason(), 800);
        if (request.requestId() == null || request.orderId() == null || !request.orderId().matches("gid://shopify/Order/[0-9]+"))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请提供订单和申请编号");
        String returnPolicy = merchants.returnPolicy(shop);
        String policy = returnPolicy.isBlank() ? "" : " · 商家政策：" + returnPolicy;
        var matches = repository.createOrFind(shop, buyer.getName(), request.requestId(), request.orderId(), reason, policy);
        if (matches.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "未找到可登记的本人订单");
        return matches.get(0);
    }

    public List<Map<String,Object>> own(Principal buyer) {
        return repository.own(merchants.selectedDomain(), buyer.getName());
    }

    public List<Map<String,Object>> queue(Principal staff) {
        String shop = merchants.selectedDomain();
        authorize(staff, shop);
        return repository.queue(shop);
    }

    public Map<String,String> answer(Principal staff, UUID id, Answer answer) {
        String shop = merchants.selectedDomain();
        authorize(staff, shop);
        String status = answer.close() ? "CLOSED" : "ANSWERED";
        if (repository.answer(shop, id, validate(answer.message(), 1200), status) != 1)
            throw new ResponseStatusException(HttpStatus.CONFLICT, "工单已关闭或不存在");
        return Map.of("status", status);
    }

    public void authorize(Principal staff, String shop) {
        if (!repository.staffCanAccess(shop, staff.getName()))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "没有此店铺的客服权限");
    }

    private static String validate(String value,int limit) {
        if(value==null || value.isBlank() || value.strip().length()>limit)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"请核对说明字数");
        return value.strip();
    }
}
