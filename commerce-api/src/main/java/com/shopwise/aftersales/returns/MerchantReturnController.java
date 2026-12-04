package com.shopwise.aftersales.returns;

import java.security.Principal;
import java.util.*;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/merchant")
class MerchantReturnController {
    private final MerchantReturnService returns;

    MerchantReturnController(MerchantReturnService returns) { this.returns = returns; }

    @GetMapping("/returns")
    List<Map<String,Object>> own(Principal buyer) { return returns.own(buyer); }

    @GetMapping("/staff/returns")
    List<Map<String,Object>> queue(Principal staff) { return returns.queue(staff); }

    @PostMapping("/returns")
    Map<String,Object> open(Principal buyer, @RequestBody MerchantReturnService.Application request) {
        return returns.open(buyer, request);
    }

    @PostMapping("/staff/returns/{id}/{action:approve|decline|receive|reconcile}")
    Map<String,Object> decide(Principal staff, @PathVariable UUID id, @PathVariable String action,
                              @RequestBody MerchantReturnService.Decision request) {
        return returns.decide(staff, id, action, request);
    }
}
