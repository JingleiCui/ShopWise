package com.shopwise.aftersales.support;

import java.security.Principal;
import java.util.*;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/merchant")
class MerchantSupportController {
    private final MerchantSupportService support;

    MerchantSupportController(MerchantSupportService support) { this.support = support; }

    @PostMapping("/support")
    Map<String,Object> open(Principal buyer, @RequestBody MerchantSupportService.Request request) {
        return support.open(buyer, request);
    }

    @GetMapping("/support")
    List<Map<String,Object>> own(Principal buyer) { return support.own(buyer); }

    @GetMapping("/staff/support")
    List<Map<String,Object>> queue(Principal staff) { return support.queue(staff); }

    @PostMapping("/staff/support/{id}")
    Map<String,String> answer(Principal staff, @PathVariable UUID id, @RequestBody MerchantSupportService.Answer answer) {
        return support.answer(staff, id, answer);
    }
}
