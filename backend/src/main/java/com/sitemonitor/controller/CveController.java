package com.sitemonitor.controller;

import com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException;
import com.sitemonitor.model.CveAlert;
import com.sitemonitor.model.CveProduct;
import com.sitemonitor.model.CveSyncState;
import com.sitemonitor.repository.CveAlertRepository;
import com.sitemonitor.repository.CveProductRepository;
import com.sitemonitor.repository.CveSyncStateRepository;
import com.sitemonitor.util.EmailFormat;
import jakarta.servlet.http.HttpSession;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;

/** CVE sekmesi. Okuma: oturumu olan herkes. Ürün yönetimi ve alıcı adresleri: yalnız global yönetici. */
@RestController
@RequestMapping("/api/cve")
@RequiredArgsConstructor
public class CveController {

    private static final int MAX_PRODUCTS = 100;

    private final CveProductRepository products;
    private final CveAlertRepository alerts;
    private final CveSyncStateRepository states;

    public record ProductRequest(String name, String cpe, String recipients) {}

    @GetMapping
    public Map<String, Object> overview(HttpSession session) {
        boolean admin = SessionScope.isGlobalAdmin(session);
        List<CveProduct> all = products.findAll();
        Map<Long, String> names = all.stream().collect(Collectors.toMap(CveProduct::getId, CveProduct::getName));
        List<Map<String, Object>> productRows = all.stream().map(p -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", p.getId());
            m.put("name", p.getName());
            m.put("cpe", p.getCpe());
            if (admin) m.put("recipients", p.getRecipients());
            return m;
        }).toList();
        List<Map<String, Object>> alertRows = alerts.findTop500ByOrderByDetectedAtDescIdDesc().stream().map(a -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", a.getId());
            m.put("cve_id", a.getCveId());
            m.put("product", names.get(a.getProductId()));
            m.put("score", a.getScore());
            m.put("description", a.getDescription());
            m.put("published_at", a.getPublishedAt());
            m.put("email_status", a.getEmailStatus());
            return m;
        }).toList();
        CveSyncState state = states.findById(1L).orElse(null);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("can_manage", admin);
        body.put("products", productRows);
        body.put("alerts", alertRows);
        body.put("synced_until", state == null ? null : state.getSyncedUntil());
        body.put("sync_failed", state != null && state.getLastError() != null);
        return body;
    }

    @PostMapping("/products")
    public ResponseEntity<Map<String, Object>> add(@RequestBody ProductRequest req, HttpSession session) {
        if (!SessionScope.isGlobalAdmin(session)) return forbidden();
        String name = trim(req.name());
        String cpe = trim(req.cpe()).toLowerCase(Locale.ROOT);
        String recipients = trim(req.recipients());
        if (name.length() < 3 || name.length() > 120) throw new FieldValidationException("name", "3-120");
        if (!cpe.isEmpty() && (cpe.length() > 200 || cpe.split(":").length != 2))
            throw new FieldValidationException("cpe", "vendor:product");
        if (recipients.length() > 1000 || (!recipients.isEmpty()
                && !Arrays.stream(recipients.split(",")).allMatch(r -> EmailFormat.isValid(r.trim()))))
            throw new FieldValidationException("recipients", "e-mail");
        if (products.count() >= MAX_PRODUCTS) throw new FieldValidationException("name", "max " + MAX_PRODUCTS);
        CveProduct p = new CveProduct();
        p.setName(name);
        p.setCpe(cpe.isEmpty() ? null : cpe);
        p.setRecipients(recipients.isEmpty() ? null : recipients);
        p.setCreatedAt(Instant.now());
        products.save(p);
        return ResponseEntity.ok(Map.of("success", true));
    }

    @DeleteMapping("/products/{id}")
    public ResponseEntity<Map<String, Object>> delete(@PathVariable Long id, HttpSession session) {
        if (!SessionScope.isGlobalAdmin(session)) return forbidden();
        alerts.deleteByProductId(id);
        products.deleteById(id);
        return ResponseEntity.ok(Map.of("success", true));
    }

    private static ResponseEntity<Map<String, Object>> forbidden() {
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("success", false));
    }

    private static String trim(String s) {
        return s == null ? "" : s.trim();
    }
}
