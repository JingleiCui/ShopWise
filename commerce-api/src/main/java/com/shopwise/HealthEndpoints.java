package com.shopwise;

import org.springframework.http.ResponseEntity;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import java.util.Map;

@RestController
class HealthEndpoints {
    private final JdbcTemplate db;
    private final Environment environment;
    HealthEndpoints(JdbcTemplate db, Environment environment) {
        this.db = db;
        this.environment = environment;
    }

    @GetMapping("/api/storefront")
    Map<String, Boolean> storefront() {
        boolean demo = !environment.matchesProfiles("prod", "sandbox")
            && (!environment.matchesProfiles("load-fixture") || environment.getProperty("SHOPWISE_DEMO_ORDERS", Boolean.class, false));
        boolean local = !environment.matchesProfiles("prod", "sandbox")
            && environment.getProperty("SHOPWISE_LOCAL_FIXTURES", Boolean.class, false);
        return Map.of("demo", demo, "local", local);
    }
    @GetMapping("/api/health/live")
    Map<String,String> liveness() { return Map.of("status","UP"); }

    @GetMapping("/api/health/ready")
    ResponseEntity<Map<String,String>> readiness() {
        try {
            db.queryForObject("select 1",Integer.class);
            return ResponseEntity.ok(Map.of("status","UP"));
        } catch (org.springframework.dao.DataAccessException unavailable) {
            return ResponseEntity.status(503).body(Map.of("status","DOWN"));
        }
    }
}
