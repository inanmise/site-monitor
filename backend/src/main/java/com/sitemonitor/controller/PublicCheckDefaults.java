package com.sitemonitor.controller;

/**
 * Herkese açık denetleyicinin ({@code /check}) kuruma özgü sabitleri — kullanıcı kararı (2026-12-07): ortam değişkeni
 * DEĞİL, statik. Kurum adresleri YALNIZ bu dosyada durur ({@code IdentityLeakGuardTest.EXEMPT}'te gerekçesiyle); başka
 * bir dosyaya taşınmaz, kopyalanmaz.
 */
final class PublicCheckDefaults {

    /** "Proxy üzerinden dene" seçeneğinin proxy'si ({@code http://host:port}); ziyaretçi değiştiremez. */
    static final String PROXY_URL = "http://dmzproxy.aknet.akb:8080";

    /** Bilgi şeridi başlığındaki ürün adı (ortamsız). */
    static final String APM_NAME = "Coremetry";

    /** Bilgi şeridi bağlantıları: {@code Etiket|https://adres} virgülle; ilki öne çıkan (varsayılan) adres. */
    static final String APM_LINKS =
            "Coremetry prod|https://coremetry-prod.akbank.com,Coremetry test|https://coremetry-test.akbank.com";

    private PublicCheckDefaults() {}
}
