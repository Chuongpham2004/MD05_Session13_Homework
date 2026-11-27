package org.example.md05_session13_homework.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * API demo cho E-commerce Backend. Moi lan goi API se sinh ra metric
 * http_server_requests_seconds_* de Prometheus thu thap.
 */
@RestController
@RequestMapping("/api/products")
public class ProductController {

    @GetMapping
    public List<Map<String, Object>> getProducts() {
        return List.of(
                Map.of("id", 1, "name", "Laptop", "price", 15000000),
                Map.of("id", 2, "name", "Mouse", "price", 250000)
        );
    }
}
