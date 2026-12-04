package com.shopwise;

import com.shopwise.aftersales.support.MerchantSupportService;

import java.security.Principal;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.bind.annotation.*;

@Service
public class MerchantControls {
    private final JdbcTemplate db;

    MerchantControls(JdbcTemplate db) { this.db = db; }

    public boolean paused(String shop) {
        return Boolean.TRUE.equals(db.queryForObject(
            "select exists(select 1 from merchant_controls where shop=? and returns_paused)", Boolean.class, shop));
    }

    void set(String shop, boolean paused, Principal staff) {
        db.update("""
            insert into merchant_controls(shop,returns_paused,actor) values (?,?,?)
            on conflict(shop) do update set returns_paused=excluded.returns_paused,actor=excluded.actor,updated_at=now()
            """, shop, paused, staff.getName());
    }
}

@RestController
@RequestMapping("/api/v1/merchant/staff/controls")
class MerchantControlsController {
    record Controls(Boolean returnsPaused) {}
    private final MerchantRegistry merchants;
    private final MerchantSupportService support;
    private final MerchantControls controls;

    MerchantControlsController(MerchantRegistry merchants, MerchantSupportService support, MerchantControls controls) {
        this.merchants = merchants;
        this.support = support;
        this.controls = controls;
    }

    @GetMapping
    Controls get(Principal staff) {
        String shop = merchants.selectedDomain();
        support.authorize(staff, shop);
        return new Controls(controls.paused(shop));
    }

    @PostMapping
    Controls update(Principal staff, @RequestBody Controls settings) {
        String shop = merchants.selectedDomain();
        support.authorize(staff, shop);
        if (settings.returnsPaused() == null)
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.BAD_REQUEST,
                "请选择是否暂停在线退货");
        controls.set(shop, settings.returnsPaused(), staff);
        return settings;
    }
}
