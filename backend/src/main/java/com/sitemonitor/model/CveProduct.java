package com.sitemonitor.model;

import jakarta.persistence.*;
import lombok.Data;
import java.time.Instant;

/** İzlenen ürün (CVE sekmesi). Yalnız eklenme anından SONRA yayınlanan CVE'ler bildirilir. */
@Data
@Entity
@Table(name = "cve_products")
public class CveProduct {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @Column(nullable = false, length = 120)
    private String name;
    /** İsteğe bağlı CPE eşleşmesi, "vendor:product" (ör. apache:http_server). */
    @Column(length = 200)
    private String cpe;
    /** Virgülle ayrılmış e-posta adresleri; boşsa yalnız sekmede görünür. */
    @Column(length = 1000)
    private String recipients;
    @Column(nullable = false)
    private Instant createdAt;
}
