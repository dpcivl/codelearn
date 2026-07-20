package com.codelearn.web;

import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Tiny liveness endpoint returning the app name + status.
 * Deep health (DB, disk, etc.) is served by Spring Actuator at /actuator/health.
 */
@RestController
public class HealthController {

    @GetMapping("/health")
    public Map<String, String> health() {
        return Map.of("app", "codelearn", "status", "UP");
    }
}
