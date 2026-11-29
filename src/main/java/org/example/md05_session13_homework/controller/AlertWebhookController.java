package org.example.md05_session13_homework.controller;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * Bai 6 (demo): nhan thong bao tu Alertmanager qua webhook va ghi ra log.
 * Thuc te se thay bang Slack / Email / Telegram / PagerDuty trong alertmanager.yml.
 */
@RestController
@RequestMapping("/api/alerts")
public class AlertWebhookController {

    private static final Logger log = LoggerFactory.getLogger(AlertWebhookController.class);

    @PostMapping("/webhook")
    @SuppressWarnings("unchecked")
    public ResponseEntity<Void> receive(@RequestBody Map<String, Object> payload) {
        List<Map<String, Object>> alerts = (List<Map<String, Object>>) payload.getOrDefault("alerts", List.of());
        for (Map<String, Object> alert : alerts) {
            Map<String, String> labels = (Map<String, String>) alert.getOrDefault("labels", Map.of());
            Map<String, String> annotations = (Map<String, String>) alert.getOrDefault("annotations", Map.of());
            log.warn("[ALERT {}] {} | severity={} | instance={} | {}",
                    String.valueOf(alert.get("status")).toUpperCase(),
                    labels.get("alertname"),
                    labels.get("severity"),
                    labels.get("instance"),
                    annotations.get("summary"));
        }
        return ResponseEntity.ok().build();
    }
}
