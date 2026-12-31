package com.sitemonitor.service.mydash;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Sabah özeti saf kuralları (P-D, 2026-12-25): gönderim dilimi (Türkiye saati, 3 saatlik pencere, gece yarısını aşan dilim),
 * hafta içi kuralı, sonraki gönderim, kayıtlı görünüm referansları ve bağlantılar.
 * 2026-12-25 Cuma, 26 Cumartesi, 27 Pazar, 28 Pazartesi.
 */
class MydashMailRulesTest {

    @Test
    @DisplayName("due: seçilen saatten itibaren 3 saat açık; öncesi ve sonrası kapalı (Türkiye saati = UTC+3)")
    void dueWindow() {
        assertThat(MydashMailRules.due("08:00", true, Instant.parse("2026-12-25T04:59:59Z"))).isNull();
        MydashMailRules.Due d = MydashMailRules.due("08:00", true, Instant.parse("2026-12-25T05:00:00Z"));
        assertThat(d).isNotNull();
        assertThat(d.day()).isEqualTo(LocalDate.parse("2026-12-25"));
        assertThat(d.start()).isEqualTo(Instant.parse("2026-12-25T05:00:00Z"));
        assertThat(d.windowEnd()).isEqualTo(Instant.parse("2026-12-25T08:00:00Z"));
        assertThat(MydashMailRules.due("08:00", true, Instant.parse("2026-12-25T07:59:59Z"))).isNotNull();
        assertThat(MydashMailRules.due("08:00", true, Instant.parse("2026-12-25T08:00:00Z"))).isNull();
        assertThat(MydashMailRules.due("08:00", true, null)).isNull();
    }

    @Test
    @DisplayName("due: yalnız hafta içi seçiliyse Cumartesi / Pazar dilimi yok; seçili değilse var")
    void weekdaysOnly() {
        Instant sat = Instant.parse("2026-12-26T06:00:00Z");
        assertThat(MydashMailRules.due("08:00", true, sat)).isNull();
        assertThat(MydashMailRules.due("08:00", false, sat)).isNotNull();
        assertThat(MydashMailRules.due("08:00", true, Instant.parse("2026-12-27T06:00:00Z"))).isNull();
        assertThat(MydashMailRules.due("08:00", true, Instant.parse("2026-12-28T06:00:00Z"))).isNotNull();
    }

    @Test
    @DisplayName("due: gece yarısını aşan pencere dünün dilimidir (Cuma 23:00 → Cumartesi 00:30 hâlâ Cuma'nın özeti)")
    void windowAcrossMidnight() {
        MydashMailRules.Due d = MydashMailRules.due("23:00", true, Instant.parse("2026-12-25T21:30:00Z"));
        assertThat(d).isNotNull();
        assertThat(d.day()).isEqualTo(LocalDate.parse("2026-12-25"));
        // Cumartesi 23:00 dilimi hafta içi kuralında yok; Pazar 00:30 → Cumartesi'nin dilimi de yok.
        assertThat(MydashMailRules.due("23:00", true, Instant.parse("2026-12-26T21:30:00Z"))).isNull();
        assertThat(MydashMailRules.due("23:00", false, Instant.parse("2026-12-26T21:30:00Z")).day())
                .isEqualTo(LocalDate.parse("2026-12-26"));
    }

    @Test
    @DisplayName("Saat: yalnız HH:mm (00:00–23:59); bozuk saklı değer varsayılan 08:00 okunur (gönderim durmaz)")
    void timeRule() {
        assertThat(MydashMailRules.validTime("00:00")).isTrue();
        assertThat(MydashMailRules.validTime("23:59")).isTrue();
        assertThat(MydashMailRules.validTime("24:00")).isFalse();
        assertThat(MydashMailRules.validTime("8:00")).isFalse();
        assertThat(MydashMailRules.validTime("08:60")).isFalse();
        assertThat(MydashMailRules.validTime(null)).isFalse();
        assertThat(MydashMailRules.timeOf("bozuk").toString()).isEqualTo("08:00");
        assertThat(MydashMailRules.due("bozuk", true, Instant.parse("2026-12-25T05:30:00Z"))).isNotNull();
    }

    @Test
    @DisplayName("nextSend: bugün gönderildiyse hafta içi kuralıyla Pazartesi; kural yoksa yarın; gönderilmediyse açık pencere")
    void nextSend() {
        Instant now = Instant.parse("2026-12-25T06:00:00Z"); // Cuma 09:00
        LocalDate today = LocalDate.parse("2026-12-25");
        assertThat(MydashMailRules.nextSend("08:00", true, now, today)).isEqualTo(Instant.parse("2026-12-28T05:00:00Z"));
        assertThat(MydashMailRules.nextSend("08:00", false, now, today)).isEqualTo(Instant.parse("2026-12-26T05:00:00Z"));
        assertThat(MydashMailRules.nextSend("08:00", true, now, null)).isEqualTo(Instant.parse("2026-12-25T05:00:00Z"));
        // Pencere kapandıysa (11:00 sonrası) yarının / Pazartesi'nin saati.
        assertThat(MydashMailRules.nextSend("08:00", true, Instant.parse("2026-12-25T08:30:00Z"), null))
                .isEqualTo(Instant.parse("2026-12-28T05:00:00Z"));
        assertThat(MydashMailRules.nextSend("08:00", true, null, null)).isNull();
    }

    @Test
    @DisplayName("parseViews: hoşgörülü — bilinmeyen liste, boş ad, tekrar ve 5'ten fazlası düşer; bozuk JSON boş liste")
    void parseViews() {
        String json = "[{\"list\":\"http\",\"name\":\"Kritik\"},{\"list\":\"http\",\"name\":\"Kritik\"},"
                + "{\"list\":\"all\",\"name\":\"Durum tabanlı\"},{\"list\":\"ping\",\"name\":\" \"},"
                + "{\"list\":\"ping\",\"name\":\"A\"},{\"list\":\"dns\",\"name\":\"B\"},{\"list\":\"stats\",\"name\":\"C\"},"
                + "{\"list\":\"alerthistory\",\"name\":\"D\"},{\"list\":\"activity\",\"name\":\"E\"},null,{\"list\":3}]";
        List<MydashMailRules.ViewRef> refs = MydashMailRules.parseViews(json);
        assertThat(refs).extracting(MydashMailRules.ViewRef::name).containsExactly("Kritik", "A", "B", "C", "D");
        assertThat(refs).hasSize(MydashMailRules.MAX_VIEWS);
        assertThat(MydashMailRules.parseViews("{bozuk")).isEmpty();
        assertThat(MydashMailRules.parseViews(null)).isEmpty();
        assertThat(MydashMailRules.parseViews("")).isEmpty();
        String back = MydashMailRules.viewsJson(refs.subList(0, 2));
        assertThat(MydashMailRules.parseViews(back)).isEqualTo(refs.subList(0, 2));
        assertThat(MydashMailRules.viewsJson(List.of())).isNull();
    }

    @Test
    @DisplayName("VIEW_LISTS: yalnız adres-tabanlı listeler (izleme türleri + 6 sayfa); durum-tabanlılar seçilemez")
    void viewLists() {
        assertThat(MydashMailRules.VIEW_LISTS).contains("http", "dbquery", "heartbeat", "monitoring", "alerthistory",
                "stats", "incident-history", "activity", "incidents");
        assertThat(MydashMailRules.VIEW_LISTS).doesNotContain("all", "domains", "system", "admin-users");
    }

    @Test
    @DisplayName("Bağlantılar: kök adres yalnız http(s), sondaki / atılır; görünüm bağlantısı tab / boş değer atlar, kodlar")
    void links() {
        assertThat(MydashMailRules.base("https://sm.example.com/ ")).isEqualTo("https://sm.example.com");
        assertThat(MydashMailRules.base("https://sm.example.com///")).isEqualTo("https://sm.example.com");
        assertThat(MydashMailRules.base("ftp://x")).isNull();
        assertThat(MydashMailRules.base("  ")).isNull();
        assertThat(MydashMailRules.base(null)).isNull();
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("tab", "evil");
        params.put("q", "ödeme sistemi");
        params.put("stat", "down");
        params.put("empty", "");
        params.put("nul", null);
        assertThat(MydashMailRules.viewUrl("https://x", "http", params))
                .isEqualTo("https://x/?tab=http&q=%C3%B6deme%20sistemi&stat=down");
        assertThat(MydashMailRules.viewUrl(null, "http", params)).isNull();
        assertThat(MydashMailRules.manageUrl("https://x")).isEqualTo("https://x/?tab=mydash&md_mail=1");
        assertThat(MydashMailRules.manageUrl(null)).isNull();
    }
}
