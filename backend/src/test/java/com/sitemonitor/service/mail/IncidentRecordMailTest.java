package com.sitemonitor.service.mail;

import com.sitemonitor.service.mail.IncidentRecordMail.Input;
import com.sitemonitor.service.mail.IncidentRecordMail.Section;
import com.sitemonitor.service.mail.IncidentRecordMail.Severity;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * Olay &amp; Hata Geçmişi bildirim postası — "Yönetici özeti" düzeni (2026-12-03): band (önem renginde üst kenar), durum
 * şeridi, kutucuklar, zaman çizelgesi, bölüm kartları, künye. Kurallar: bilinmeyen değer "—" (asla 0 / yeşil), SLA "İhlal yok"
 * yalnız çözülmüş + ihlalsiz kayıtta ve NÖTR (yeşil değil), girilmeyen teknik hata adedi hiç görünmez, künyede yalnız dolu
 * alanlar, ham kod görünmez, düz metin aynı bilgiyi aynı sırada taşır.
 */
class IncidentRecordMailTest {

    private static final String CTA = "https://sm.example.com/?tab=incident-history&incident=7";

    private static Map<String, Object> base() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("title", "Ödeme servisi kesintisi");
        m.put("team_name", "Takım A");
        return m;
    }

    private static Map<String, Object> resolvedCritical() {
        Map<String, Object> m = base();
        m.put("severity", "CRITICAL");
        m.put("status", "RESOLVED");
        m.put("channel", "Mobil");
        m.put("service", "odeme.example.com");
        m.put("category", "INFRASTRUCTURE");
        m.put("occurred_at", "2026-06-18T10:00:00");      // 13:00 IST
        m.put("detected_at", "2026-06-18T10:05:00");      // 13:05 IST
        m.put("resolved_at", "2026-06-18T11:30:00");      // 14:30 IST
        m.put("duration_minutes", 90);
        m.put("affected_customers", 1250);
        m.put("tech_error_count", 12450L);
        m.put("sla_breached", false);
        m.put("error_budget_burn_pct", 38.5);
        m.put("problem_types", "Gecikme, ,Hata");
        m.put("outage_related", true);
        m.put("outage_id", "INC-0915");
        m.put("runbook_url", "https://wiki.example.com/rb?a=1&b=2");
        return m;
    }

    private static List<Section> sections(String rca, String impact, String resolution, String description) {
        return List.of(
                new Section("Kök Neden (RCA)", rca, rca == null ? "" : "<p>" + MailKit.esc(rca) + "</p>", true),
                new Section("İş Etkisi", impact, impact == null ? "" : "<p>" + MailKit.esc(impact) + "</p>", true),
                new Section("Çözüm / Müdahale Adımları", resolution, resolution == null ? "" : "<p>" + MailKit.esc(resolution) + "</p>", true),
                new Section("Teknik Açıklama", description, description == null ? "" : "<p>" + MailKit.esc(description) + "</p>", false));
    }

    private static MailDoc mail(Map<String, Object> inc, String kind) {
        return IncidentRecordMail.build(new Input(inc, "Ayşe Yılmaz", kind, CTA, sections(null, null, null, null), "03.12.2026 10:00"));
    }

    /** Görünen metin: gövde, yorumlar ve etiketler atılmış (öznitelik değerleri sayılmaz). */
    private static String visible(String html) {
        String body = html.substring(html.indexOf("<body"));
        return body.replaceAll("<!--[\\s\\S]*?-->", " ").replaceAll("<[^>]+>", " ").replaceAll("\\s+", " ");
    }

    private static String tile(String html, String key) {
        int i = html.indexOf("data-tile=\"" + key + "\"");
        assertThat(i).as("kutucuk %s", key).isPositive();
        int end = html.indexOf("</td>", i);
        return html.substring(i, end);
    }

    // ── Tam düzen ────────────────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("çözülmüş kritik olay: band (kırmızı üst kenar, etiket, hap), durum cümlesi, 4 kutucuk, çizelge, düğme, künye")
    void resolvedCritical_fullLayout() {
        Map<String, Object> inc = resolvedCritical();
        MailDoc d = IncidentRecordMail.build(new Input(inc, "Ayşe Yılmaz", "RESOLVED", CTA,
                sections("Havuz tükendi", "Ödemeler durdu", "Havuz büyütüldü", null), "03.12.2026 10:00"));
        String html = d.html();

        assertThat(html).contains("data-slot=\"inc-mail-band\" data-severity=\"CRITICAL\"")
                .contains("border-top:4px solid #dc2626").contains(">OLAY ÇÖZÜLDÜ</td>")
                .contains("data-slot=\"inc-mail-severity\"").contains(">KRİTİK</td>")
                .contains("Takım A · Mobil · 18.06.2026 13:00");
        assertThat(html).contains("data-slot=\"inc-mail-status\" data-tone=\"success\"").contains("Olay 1 sa 30 dk sonra çözüldü")
                .doesNotContain("SLA ihlal edildi");
        assertThat(tile(html, "duration")).contains("data-state=\"value\"").contains(">1 sa 30 dk</p>");
        assertThat(tile(html, "customers")).contains("data-state=\"value\"").contains(">1.250</p>");
        assertThat(tile(html, "tech_errors")).contains("data-state=\"value\"").contains(">12.450</p>");
        assertThat(tile(html, "sla")).contains("data-state=\"clear\"").contains(">İhlal yok</p>")
                .doesNotContain(MailTokens.Tone.SUCCESS.bg);
        assertThat(html).doesNotContain("Karşılandı");
        assertThat(html).contains("data-step=\"0\" data-done=\"true\"").contains("data-step=\"1\" data-done=\"true\"")
                .contains("data-step=\"2\" data-done=\"true\"").contains(">13:05</p>").contains(">14:30</p>")
                .contains("Tespit: oluştan 5 dk sonra · Çözüm: oluştan 1 sa 30 dk sonra");
        assertThat(html).contains("Olay kaydını aç").contains("olay kaydını açın");
        assertThat(html).contains(">Havuz tükendi</p>").contains(">Ödemeler durdu</p>").contains(">Havuz büyütüldü</p>")
                .doesNotContain("Henüz girilmeyen bölümler").doesNotContain("Teknik Açıklama");
        assertThat(html).contains("Olay künyesi").contains("Kategori</td>").contains(">Altyapı</td>")
                .contains(">Gecikme, Hata</td>").contains(">%38,5</td>")
                .contains(">Evet · Kesinti ID: INC-0915</td>")
                .contains("href=\"https://wiki.example.com/rb?a=1&amp;b=2\"");
        // teknik hata adedi künyede TEKRARLANMAZ (kutucukta)
        assertThat(html).doesNotContain("Teknik hata adedi").doesNotContain("Teknik hata</td>");
        // sıra: band → durum → kutucuklar → çizelge → düğme → bölümler → künye
        assertThat(html.indexOf("inc-mail-band")).isLessThan(html.indexOf("inc-mail-status"));
        assertThat(html.indexOf("inc-mail-status")).isLessThan(html.indexOf("inc-mail-tiles"));
        assertThat(html.indexOf("inc-mail-tiles")).isLessThan(html.indexOf("inc-mail-timeline"));
        assertThat(html.indexOf("inc-mail-timeline")).isLessThan(html.indexOf("Olay kaydını aç"));
        assertThat(html.indexOf("Olay kaydını aç")).isLessThan(html.indexOf("Kök Neden (RCA)"));
        assertThat(html.indexOf("Çözüm / Müdahale Adımları")).isLessThan(html.indexOf("Olay künyesi"));
    }

    @Test
    @DisplayName("düz metin: aynı bilgi aynı sırada (selamlama, band, durum, kutucuklar, çizelge, bölümler, künye, bağlantı)")
    void plainText_sameFactsSameOrder() {
        MailDoc d = IncidentRecordMail.build(new Input(resolvedCritical(), "Ayşe Yılmaz", "RESOLVED", CTA,
                sections("Havuz **tükendi**", null, null, null), "03.12.2026 10:00"));
        String t = d.text();
        assertThat(MailKit.plainTextFor(d.html())).isEqualTo(t);
        String[] order = {
                "Sayın Ayşe Yılmaz, ekibinize ait bir olay kaydı çözüldü",
                "OLAY ÇÖZÜLDÜ · KRİTİK\nÖdeme servisi kesintisi\nTakım A · Mobil · 18.06.2026 13:00",
                "✔ Olay 1 sa 30 dk sonra çözüldü",
                "Süre: 1 sa 30 dk\nEtkilenen müşteri: 1.250\nTeknik hata: 12.450\nSLA: İhlal yok\n",
                "ZAMAN ÇİZELGESİ\nOluş: 18.06.2026 13:00\nTespit: 18.06.2026 13:05\nÇözülme: 18.06.2026 14:30\n"
                        + "Tespit: oluştan 5 dk sonra · Çözüm: oluştan 1 sa 30 dk sonra",
                "KÖK NEDEN (RCA)\nHavuz **tükendi**",
                "Henüz girilmeyen bölümler: İş Etkisi · Çözüm / Müdahale Adımları",
                "OLAY KÜNYESİ\nÖnem: Kritik\nDurum: Çözüldü\nTakım: Takım A\nKanal: Mobil\nServis / Domain: odeme.example.com\n"
                        + "Kategori: Altyapı\nProblem tipi: Gecikme, Hata\n",
                "Error Budget Tüketimi: %38,5\nKesinti kaynaklı: Evet · Kesinti ID: INC-0915\n"
                        + "Runbook: https://wiki.example.com/rb?a=1&b=2\n",
                "Olay kaydını aç: " + CTA,
        };
        int at = -1;
        for (String s : order) {
            int i = t.indexOf(s);
            assertThat(i).as("düz metinde '%s'", s).isGreaterThan(at);
            at = i;
        }
        assertThat(t).doesNotContain("CRITICAL").doesNotContain("RESOLVED").doesNotContain("INFRASTRUCTURE");
    }

    // ── Kutucuklar ───────────────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("kutucuklar: hiçbiri değer taşımıyorsa satır çizilmez; bilinmeyen '—' (nötr), çözülmemiş süre 'Sürüyor'")
    void tiles_knownUnknownAndSkipped() {
        // Açık, hiçbir sayı yok → satır yok (ne HTML'de ne düz metinde)
        Map<String, Object> open = base();
        open.put("severity", "HIGH");
        open.put("status", "OPEN");
        MailDoc none = mail(open, "NEW");
        assertThat(none.html()).doesNotContain("inc-mail-tiles");
        assertThat(none.text()).doesNotContain("Süre:").doesNotContain("SLA:");

        // Yalnız müşteri sayısı → satır var; süre "Sürüyor", SLA "—"; 0 bir değerdir. Teknik hata adedi girilmemiş → kutucuğu
        // HİÇ yok (girilmeyen değer bildirim postasında görünmez); satır 3 kutucuk (%33)
        Map<String, Object> some = new LinkedHashMap<>(open);
        some.put("affected_customers", 0);
        MailDoc someMail = mail(some, "UPDATED");
        String html = someMail.html();
        assertThat(tile(html, "duration")).contains("data-state=\"ongoing\"").contains(">Sürüyor</p>");
        assertThat(tile(html, "customers")).contains("data-state=\"value\"").contains(">0</p>");
        assertThat(tile(html, "sla")).contains("data-state=\"unknown\"").contains(">—</p>");
        assertThat(html).doesNotContain("data-tile=\"tech_errors\"").doesNotContain("Teknik hata");
        assertThat(someMail.text()).doesNotContain("Teknik hata");
        assertThat(html).contains("max-width:33%").doesNotContain("max-width:25%")
                .contains("<!--[if mso]><td width=\"33%\" valign=\"top\"><![endif]-->");
        // bilinmeyen değer ASLA yeşil ya da kırmızı zemin almaz
        assertThat(tile(html, "sla")).doesNotContain(MailTokens.Tone.SUCCESS.bg).doesNotContain(MailTokens.Tone.DESTRUCTIVE.bg);

        // Çözülmüş ama süre hesaplanamıyor (çözülme zamanı yok) → "—" (Sürüyor değil)
        Map<String, Object> res = base();
        res.put("status", "RESOLVED");
        res.put("tech_error_count", "1250");
        String r = mail(res, "RESOLVED").html();
        assertThat(tile(r, "duration")).contains("data-state=\"unknown\"").contains(">—</p>");
        assertThat(tile(r, "tech_errors")).contains(">1.250</p>");

        // Süre zamanlardan hesaplanır (dakika ASLA atılmaz); ters sıradaki zamanlar süre üretmez
        Map<String, Object> times = base();
        times.put("status", "RESOLVED");
        times.put("occurred_at", "2026-06-18T10:00:00");
        times.put("resolved_at", "2026-06-19T12:15:00");
        assertThat(tile(mail(times, "RESOLVED").html(), "duration")).contains(">1 gün 2 sa 15 dk</p>");
        times.put("resolved_at", "2026-06-18T09:00:00");
        assertThat(mail(times, "RESOLVED").html()).doesNotContain("data-tile=\"duration\" data-state=\"value\"");
    }

    @Test
    @DisplayName("kutucuk satırı: 4 kutucuk %25, teknik hata yokken 3 kutucuk %33; hiçbir kutucukta yeşil zemin yok")
    void tileRowWidths() {
        Map<String, Object> four = resolvedCritical();
        String h4 = mail(four, "RESOLVED").html();
        assertThat(count(h4, "data-tile=\"")).isEqualTo(4);
        assertThat(h4).contains("max-width:25%").doesNotContain("max-width:33%");

        Map<String, Object> three = resolvedCritical();
        three.remove("tech_error_count");
        String h3 = mail(three, "RESOLVED").html();
        assertThat(count(h3, "data-tile=\"")).isEqualTo(3);
        assertThat(h3).contains("max-width:33%").doesNotContain("max-width:25%").doesNotContain("data-tile=\"tech_errors\"");
        // sıra: Süre → Etkilenen müşteri → SLA
        assertThat(h3.indexOf("data-tile=\"duration\"")).isLessThan(h3.indexOf("data-tile=\"customers\""));
        assertThat(h3.indexOf("data-tile=\"customers\"")).isLessThan(h3.indexOf("data-tile=\"sla\""));
        // telefonda .tile sınıfı ikişerli diziyor (3 → 2 + 1); her kutucuk aynı sınıfı taşır
        assertThat(count(h3, "<div class=\"tile\"")).isEqualTo(3);
        for (String h : new String[]{h4, h3}) assertThat(h).doesNotContain("bgcolor=\"" + MailTokens.Tone.SUCCESS.bg + "\" data-tile");
    }

    @Test
    @DisplayName("süre metni: dakika ASLA atılmaz — 1499 dk '1 gün 59 dk', 1575 '1 gün 2 sa 15 dk'; sıfır parçalar yazılmaz")
    void durationTextNeverUnderStates() {
        assertThat(IncidentRecordMail.durationText(0)).isEqualTo("< 1 dk");
        assertThat(IncidentRecordMail.durationText(45)).isEqualTo("45 dk");
        assertThat(IncidentRecordMail.durationText(60)).isEqualTo("1 sa");
        assertThat(IncidentRecordMail.durationText(90)).isEqualTo("1 sa 30 dk");
        assertThat(IncidentRecordMail.durationText(1440)).isEqualTo("1 gün");
        assertThat(IncidentRecordMail.durationText(1499)).isEqualTo("1 gün 59 dk");
        assertThat(IncidentRecordMail.durationText(1500)).isEqualTo("1 gün 1 sa");
        assertThat(IncidentRecordMail.durationText(1575)).isEqualTo("1 gün 2 sa 15 dk");
        assertThat(IncidentRecordMail.durationText(14_400 + 1)).isEqualTo("10 gün 1 dk");
    }

    @Test
    @DisplayName("saklanan süre ≠ damgalar: Süre kutucuğu saklanan süreyi, cümle ve çizelge farkı gösterilen damgaları yazar")
    void storedDurationDiffersFromStamps() {
        Map<String, Object> m = base();
        m.put("status", "RESOLVED");
        m.put("occurred_at", "2026-06-18T10:00:00");
        m.put("resolved_at", "2026-06-18T11:30:00");   // damgalar: 1 sa 30 dk
        m.put("duration_minutes", 120);                 // elle girilmiş süre: 2 sa
        MailDoc d = mail(m, "RESOLVED");
        String html = d.html();
        assertThat(tile(html, "duration")).contains(">2 sa</p>");
        assertThat(html).contains("Olay 1 sa 30 dk sonra çözüldü").contains("Çözüm: oluştan 1 sa 30 dk sonra")
                .doesNotContain("2 sa sonra çözüldü").doesNotContain("oluştan 2 sa sonra");
        assertThat(d.text()).contains("Süre: 2 sa\n").contains("Çözüm: oluştan 1 sa 30 dk sonra");

        // çözülme damgası yok → cümle ve fark saklanan süreye düşer (yedek)
        m.remove("resolved_at");
        String fb = mail(m, "RESOLVED").html();
        assertThat(fb).contains("Olay 2 sa sonra çözüldü").contains("Çözüm: oluştan 2 sa sonra");
    }

    private static int count(String s, String needle) {
        int n = 0;
        for (int i = s.indexOf(needle); i >= 0; i = s.indexOf(needle, i + needle.length())) n++;
        return n;
    }

    @Test
    @DisplayName("SLA: ihlal kırmızı + cümlede 'SLA ihlal edildi'; 'İhlal yok' yalnız çözülmüş ve ihlalsiz, NÖTR; açık + false / bilinmeyen '—'")
    void slaStates() {
        Map<String, Object> breach = base();
        breach.put("status", "OPEN");
        breach.put("sla_breached", true);
        String b = mail(breach, "NEW").html();
        assertThat(tile(b, "sla")).contains("data-state=\"breach\"").contains(">İhlal</p>")
                .contains(MailTokens.Tone.DESTRUCTIVE.bg);
        assertThat(b).contains("&nbsp;&middot; <span").contains("white-space:nowrap\">SLA ihlal edildi</span>");
        assertThat(mail(breach, "NEW").text()).contains("Yeni olay — Açık · SLA ihlal edildi");

        Map<String, Object> openOk = base();
        openOk.put("status", "INVESTIGATING");
        openOk.put("sla_breached", false);
        openOk.put("affected_customers", 3);
        assertThat(tile(mail(openOk, "UPDATED").html(), "sla")).contains("data-state=\"unknown\"").doesNotContain("İhlal yok");

        // alanın varsayılanı false — "karşılandı" iddia edilmez: nötr "İhlal yok", kart zemini + ana yazı rengi, asla yeşil
        Map<String, Object> resolvedOk = base();
        resolvedOk.put("status", "RESOLVED");
        resolvedOk.put("sla_breached", false);
        MailDoc ok = mail(resolvedOk, "RESOLVED");
        assertThat(tile(ok.html(), "sla")).contains("data-state=\"clear\"").contains(">İhlal yok</p>")
                .contains("background-color:" + MailTokens.CARD + ";").doesNotContain(MailTokens.Tone.SUCCESS.bg)
                .doesNotContain(MailTokens.SUCCESS).doesNotContain(MailTokens.Tone.SUCCESS.text);
        assertThat(ok.html()).doesNotContain("Karşılandı");
        assertThat(ok.text()).contains("SLA: İhlal yok").doesNotContain("Karşılandı");

        // önizlemede bozuk değer (metin "false") karşılandı sayılmaz
        Map<String, Object> bad = new LinkedHashMap<>(resolvedOk);
        bad.put("sla_breached", "false");
        bad.put("affected_customers", 1);
        assertThat(tile(mail(bad, "RESOLVED").html(), "sla")).contains("data-state=\"unknown\"");
    }

    // ── Durum cümlesi ────────────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("durum cümlesi her tür için: yeni / güncellendi / çözüldü; bilinmeyen önem ya da durum ham yazılmaz")
    void statusSentencePerKind() {
        Map<String, Object> m = base();
        m.put("severity", "HIGH");
        m.put("status", "INVESTIGATING");
        String n = mail(m, "NEW").html();
        assertThat(n).contains("data-tone=\"warning\"").contains("Yüksek önemde yeni olay — İnceleniyor").contains(">YENİ OLAY</td>");

        Map<String, Object> unknown = base();
        unknown.put("severity", "SEV9");
        unknown.put("status", "FOO");
        String u = mail(unknown, "NEW").html();
        assertThat(u).contains("data-severity=\"unknown\"").contains("border-top:4px solid " + IncidentRecordMail.EDGE_UNKNOWN)
                .contains("data-tone=\"info\"").doesNotContain("inc-mail-severity");
        assertThat(visible(u)).contains("Yeni olay").doesNotContain("SEV9").doesNotContain("FOO");

        Map<String, Object> mit = base();
        mit.put("status", "MITIGATED");
        assertThat(mail(mit, "UPDATED").html()).contains(">OLAY GÜNCELLENDİ</td>").contains("Durum: Hafifletildi")
                .contains("data-tone=\"warning\"");
        assertThat(mail(unknown, "SOMETHING").html()).contains("Olay kaydı güncellendi").contains("data-tone=\"neutral\"");

        Map<String, Object> quick = base();
        quick.put("duration_minutes", 0);
        assertThat(mail(quick, "RESOLVED").html()).contains("Olay 1 dakikadan kısa sürede çözüldü");
        assertThat(mail(base(), "RESOLVED").html()).contains("data-tone=\"success\"").contains("Olay çözüldü");
    }

    @Test
    @DisplayName("zaten çözülmüş girilen YENİ kayıt ve durumu Çözüldü olan güncelleme: yeşil şerit '… — X sonra çözüldü' (kırmızı '!' değil)")
    void newRecordAlreadyResolved_isSuccess() {
        Map<String, Object> m = base();
        m.put("severity", "HIGH");
        m.put("status", "RESOLVED");
        m.put("occurred_at", "2026-06-18T10:00:00");
        m.put("resolved_at", "2026-06-18T10:45:00");
        MailDoc n = mail(m, "NEW");
        assertThat(n.html()).contains("data-slot=\"inc-mail-status\" data-tone=\"success\"")
                .contains("Yüksek önemde yeni olay — 45 dk sonra çözüldü")
                .doesNotContain("data-tone=\"destructive\"").doesNotContain("data-tone=\"warning\"")
                .contains(">YENİ OLAY</td>");
        assertThat(n.text()).contains("✔ Yüksek önemde yeni olay — 45 dk sonra çözüldü").doesNotContain("(!)");
        // gelen kutusu özeti de çözüldüğünü söyler
        assertThat(n.html()).contains("\">Yüksek · Takım A · Yeni olay — 45 dk sonra çözüldü&#8199;");

        // kritik + önemsiz cümle başı da aynı (kritik kırmızı tonu çözülmüş kayıtta kullanılmaz)
        m.put("severity", "CRITICAL");
        assertThat(mail(m, "NEW").html()).contains("data-tone=\"success\"").contains("Kritik önemde yeni olay — 45 dk sonra çözüldü");
        m.remove("severity");
        assertThat(mail(m, "NEW").html()).contains("data-tone=\"success\"").contains("Yeni olay — 45 dk sonra çözüldü");

        // durumu Çözüldü olan GÜNCELLEME
        assertThat(mail(m, "UPDATED").html()).contains("data-tone=\"success\"")
                .contains("Olay kaydı güncellendi — 45 dk sonra çözüldü");
        // çözülme zamanı ve süre yoksa cümle süresiz
        Map<String, Object> bare = base();
        bare.put("status", "RESOLVED");
        assertThat(mail(bare, "NEW").html()).contains("data-tone=\"success\"").contains("Yeni olay — çözüldü");
    }

    @Test
    @DisplayName("ham kod görünmez: önem / durum / kategori Türkçe adlarıyla")
    void noRawCodes() {
        Map<String, Object> m = resolvedCritical();
        m.put("status", "INVESTIGATING");
        m.put("category", "DATABASE");
        String v = visible(mail(m, "UPDATED").html());
        assertThat(v).doesNotContain("CRITICAL").doesNotContain("INVESTIGATING").doesNotContain("DATABASE")
                .doesNotContain("RESOLVED").contains("Veritabanı").contains("İnceleniyor").contains("Kritik");
        // kod olmayan kategori kayıttaki metniyle
        m.put("category", "Ödeme altyapısı");
        assertThat(mail(m, "UPDATED").html()).contains(">Ödeme altyapısı</td>");
    }

    // ── Zaman çizelgesi ──────────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("zaman çizelgesi: eksik tespit '—', çözülmemiş 'Henüz çözülmedi' (boş halka); ofsetli / saniyesiz zaman okunur")
    void timelineMissingSteps() {
        Map<String, Object> m = base();
        m.put("status", "OPEN");
        m.put("occurred_at", "2026-06-18T13:00:00+03:00");
        String html = mail(m, "NEW").html();
        assertThat(html).contains("data-step=\"0\" data-done=\"true\"").contains("data-step=\"1\" data-done=\"false\"")
                .contains("data-step=\"2\" data-done=\"false\"").contains(">Henüz çözülmedi</p>")
                .doesNotContain("inc-mail-deltas").contains(">13:00</p>");
        assertThat(mail(m, "NEW").text()).contains("Oluş: 18.06.2026 13:00\nTespit: —\nÇözülme: Henüz çözülmedi\n");

        // çözülmüş ama çözülme zamanı yok → "—" (henüz çözülmedi denmez); saniyesiz zaman
        Map<String, Object> r = base();
        r.put("status", "RESOLVED");
        r.put("occurred_at", "2026-06-18T10:00");
        r.put("detected_at", "2026-06-18T09:00:00");   // oluştan önce → tespit farkı yazılmaz
        String rh = mail(r, "RESOLVED").html();
        assertThat(rh).doesNotContain("Henüz çözülmedi").contains(">13:00</p>").doesNotContain("Tespit: ")
                .doesNotContain("inc-mail-deltas");

        // okunamayan dolu zaman ham metniyle (kaçışlı) gösterilir, düşmez
        Map<String, Object> raw = base();
        raw.put("occurred_at", "dün <öğlen>");
        assertThat(mail(raw, "NEW").html()).contains("dün &lt;öğlen&gt;").doesNotContain("dün <öğlen>");
    }

    @Test
    @DisplayName("farklar GÖSTERİLEN dakikalardan: 10:00:45 → 10:01:10 '1 dk' (saniye farkı 25 sn olsa da); 10:00:10 → 10:00:50 aynı dakika")
    void deltasFollowDisplayedMinutes() {
        // dakika sınırını geçen 25 saniye: ekranda 13:00 → 13:01 — fark "1 dk" (saniye farkı 0 dk diyordu)
        Map<String, Object> cross = base();
        cross.put("status", "RESOLVED");
        cross.put("occurred_at", "2026-06-18T10:00:45");
        cross.put("detected_at", "2026-06-18T10:01:10");
        cross.put("resolved_at", "2026-06-18T11:30:05");
        MailDoc c = mail(cross, "RESOLVED");
        assertThat(c.html()).contains(">13:00</p>").contains(">13:01</p>").contains(">14:30</p>")
                .contains("Tespit: oluştan 1 dk sonra · Çözüm: oluştan 1 sa 30 dk sonra")
                .contains("Olay 1 sa 30 dk sonra çözüldü");
        assertThat(c.text()).contains("Tespit: oluştan 1 dk sonra · Çözüm: oluştan 1 sa 30 dk sonra");

        // aynı gösterilen dakika (40 saniye arayla): "oluşla aynı dakikada"
        Map<String, Object> same = base();
        same.put("occurred_at", "2026-06-18T10:00:10");
        same.put("detected_at", "2026-06-18T10:00:50");
        assertThat(mail(same, "NEW").html()).contains("Tespit: oluşla aynı dakikada").doesNotContain("Tespit: oluştan");
    }

    @Test
    @DisplayName("runbook: kaydın kuralına uyan adres bağlantı; şemasız / boşluklu / javascript: düz metin")
    void runbookFollowsRecordRule() {
        Map<String, Object> ok = base();
        ok.put("runbook_url", "https://wiki_host:8443/runbook/odeme");
        assertThat(mail(ok, "NEW").html()).contains("href=\"https://wiki_host:8443/runbook/odeme\"");
        for (String bad : new String[]{"wiki.example.com/runbook", "https://wiki.example.com/run book", "javascript:alert(1)",
                "https://"}) {
            Map<String, Object> m = base();
            m.put("runbook_url", bad);
            String html = mail(m, "NEW").html();
            assertThat(html).as("runbook '%s'", bad).contains("Runbook</td>").doesNotContain("href=\"" + MailKit.esc(bad) + "\"");
        }
    }

    @Test
    @DisplayName("alt bilgi: 'neden aldınız' cümlesi GERÇEK alıcı kaynaklarından; bilinmiyorsa kaynak sayılmaz")
    void footerNamesRealRecipientSources() {
        record C(IncidentRecordMail.Recipients r, String phrase) {}
        List<C> cases = List.of(
                new C(new IncidentRecordMail.Recipients(false, true, true), "takımın e-posta adresine ve takım liderine gönderildi."),
                new C(new IncidentRecordMail.Recipients(true, false, true), "takımın varsayılan bildirim grubuna ve takım liderine gönderildi."),
                new C(new IncidentRecordMail.Recipients(false, true, false), "takımın e-posta adresine gönderildi."),
                new C(new IncidentRecordMail.Recipients(true, false, false), "takımın varsayılan bildirim grubuna gönderildi."),
                new C(new IncidentRecordMail.Recipients(false, false, true), "takım liderine gönderildi."));
        for (C c : cases) {
            MailDoc d = IncidentRecordMail.build(new Input(base(), "M", "NEW", CTA, sections(null, null, null, null), null, c.r()));
            assertThat(d.text()).as("kaynak %s", c.r()).contains("bildirim gönderilmesi seçildiği için " + c.phrase());
            assertThat(visible(d.html())).contains("seçildiği için " + c.phrase());
            for (String other : new String[]{"takımın e-posta adresine", "takımın varsayılan bildirim grubuna", "takım liderine"}) {
                if (!c.phrase().contains(other)) assertThat(d.text()).as("%s / %s", c.r(), other).doesNotContain(other);
            }
        }
        // bilinmiyor (null) ya da hiçbiri → kaynak saymaz, "liderine" iddiası yok
        for (IncidentRecordMail.Recipients r : new IncidentRecordMail.Recipients[]{null, new IncidentRecordMail.Recipients(false, false, false)}) {
            MailDoc d = IncidentRecordMail.build(new Input(base(), "M", "NEW", CTA, sections(null, null, null, null), null, r));
            assertThat(d.text()).contains("bildirim gönderilmesi seçildiği için gönderildi.")
                    .doesNotContain("liderine").doesNotContain("adresine").doesNotContain("grubuna");
        }
        assertThat(IncidentRecordMail.recipientsPhrase(new IncidentRecordMail.Recipients(true, true, true)))
                .isEqualTo("takımın varsayılan bildirim grubuna, takımın e-posta adresine ve takım liderine");
    }

    // ── Künye ────────────────────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("künye: yalnız dolu alanlar; kesinti evet / hayır / bilinmeyen; runbook yalnız güvenli şemada bağlantı")
    void factsOnlyWhenFilled() {
        // hiçbir künye alanı yok → kart hiç çizilmez
        Map<String, Object> bare = new LinkedHashMap<>();
        bare.put("title", "Başlık");
        assertThat(mail(bare, "NEW").html()).doesNotContain("Olay künyesi");

        Map<String, Object> m = base();
        String plain = mail(m, "NEW").html();
        assertThat(plain).contains("Olay künyesi").contains(">Takım A</td>")
                .doesNotContain("Kesinti kaynaklı").doesNotContain("Runbook").doesNotContain("Error Budget")
                .doesNotContain("Etiketler").doesNotContain("Hata kodu");

        for (Object bad : new Object[]{"true", "evet", 1}) {
            Map<String, Object> x = base();
            x.put("outage_related", bad);
            x.put("outage_id", "INC-1");
            assertThat(mail(x, "NEW").html()).as("cevap %s", bad).doesNotContain("Kesinti kaynaklı").doesNotContain("INC-1");
        }
        Map<String, Object> no = base();
        no.put("outage_related", false);
        no.put("outage_id", "INC-ESKI");
        assertThat(mail(no, "NEW").html()).contains(">Hayır</td>").doesNotContain("INC-ESKI");

        Map<String, Object> js = base();
        js.put("runbook_url", "javascript:alert(1)");
        assertThat(mail(js, "NEW").html()).contains("Runbook</td>").contains(">javascript:alert(1)</td>")
                .doesNotContain("href=\"javascript:");

        Map<String, Object> codes = base();
        codes.put("error_code", "E-42");
        codes.put("function_code", " ");
        codes.put("tags", "a,,b");
        codes.put("affected_transactions", 18200);
        codes.put("error_budget_burn_pct", -3);
        String c = mail(codes, "NEW").html();
        assertThat(c).contains("Hata kodu</td>").contains(">E-42</td>").doesNotContain("Fonksiyon kodu")
                .contains(">a, b</td>").contains(">18.200</td>").doesNotContain("Error Budget");
    }

    // ── Bölümler ─────────────────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("bölümler: dolu olanlar kart; boş kalan zorunlu üçü tek nötr kutuda adlarıyla; boş Teknik Açıklama anılmaz")
    void sectionsAndMissingList() {
        MailDoc d = IncidentRecordMail.build(new Input(base(), null, "NEW", CTA,
                sections(null, "Etki **var**", null, null), null));
        String html = d.html();
        assertThat(html).contains(">Etki **var**</p>").contains("Henüz girilmeyen bölümler")
                .contains("Kök Neden (RCA) · Çözüm / Müdahale Adımları").doesNotContain("Teknik Açıklama");
        assertThat(d.text()).contains("İŞ ETKİSİ\nEtki **var**")
                .contains("Henüz girilmeyen bölümler: Kök Neden (RCA) · Çözüm / Müdahale Adımları");
        // hepsi dolu → kutu yok
        String all = IncidentRecordMail.build(new Input(base(), null, "NEW", CTA,
                sections("a", "b", "c", "d"), null)).html();
        assertThat(all).doesNotContain("Henüz girilmeyen bölümler").contains("Teknik Açıklama");
    }

    // ── Uzun metin, önizleme, boş girdi ──────────────────────────────────────────────────────────

    @Test
    @DisplayName("uzun başlık / ekip / servis sarar (kesilmez); başlık kaçışlı")
    void longTextWraps() {
        Map<String, Object> m = base();
        String longTitle = "Odeme".repeat(60) + " <b>";
        m.put("title", longTitle);
        m.put("team_name", "Dijital Kanallar Mobil Bankacılık ve Uzun Adlı Uygulama Geliştirme Ekibi (Grup / Müdürlük)");
        m.put("service", "çok-uzun-bir-alt-alan-adı-örneği.servisler.ornek-kurum-adı.example.com");
        String html = mail(m, "NEW").html();
        int h1 = html.indexOf("<h1 class=\"h1\"");
        String head = html.substring(h1, html.indexOf("</h1>", h1));
        assertThat(head).contains("overflow-wrap:anywhere").contains("Odeme".repeat(60) + " &lt;b&gt;").doesNotContain("<b>");
        int meta = html.indexOf("Dijital Kanallar Mobil", h1);   // önizleme satırı (preheader) bandın önünde
        assertThat(html.substring(html.lastIndexOf("<p ", meta), meta)).contains("overflow-wrap:anywhere");
        assertThat(html).doesNotContain("text-overflow:ellipsis").doesNotContain("white-space:nowrap;overflow:hidden");
    }

    @Test
    @DisplayName("bağlantı yok / güvensiz bağlantı: düğme ve kapanış bağlantısı çizilmez; önizlemenin gerçek bağlantısı düğme çizer; null girdi güvenli")
    void missingOrUnsafeLinkAndNullSafety() {
        // önizleme de gerçek bağlantıyı verir (kayıtsız form: olay kimliği yok) → düğme VAR
        String preview = IncidentRecordMail.build(new Input(resolvedCritical(), "M", "NEW",
                "https://sm.example.com/?tab=incident-history", sections(null, null, null, null), null)).html();
        assertThat(preview).contains("Olay kaydını aç").contains("href=\"https://sm.example.com/?tab=incident-history\"");
        for (String cta : new String[]{null, "", "   ", "javascript:alert(1)"}) {
            String html = IncidentRecordMail.build(new Input(resolvedCritical(), "M", "RESOLVED", cta,
                    sections(null, null, null, null), null)).html();
            assertThat(html).as("cta '%s'", cta).doesNotContain("Olay kaydını aç").doesNotContain("olay kaydını açın")
                    .doesNotContain("javascript:alert");
        }
        assertThatCode(() -> IncidentRecordMail.build(new Input(null, null, null, null, null, null)).html()).doesNotThrowAnyException();
        MailDoc empty = IncidentRecordMail.build(new Input(null, null, null, null, null, null));
        assertThat(empty.html()).contains("Sayın Yetkili,").contains(">—</h1>").doesNotContain("Olay künyesi")
                .doesNotContain("inc-mail-tiles").contains("Olay kaydı güncellendi");
        assertThat(empty.text()).contains("Sayın Yetkili");
    }

    @Test
    @DisplayName("preheader ve belge başlığı: '<Önem> · <Takım> · <durum>'; belge başlığı '[Site Monitor] <tür> — <başlık>'")
    void preheaderAndTitle() {
        assertThat(IncidentRecordMail.preheader(Severity.CRITICAL, "Takım A", "Olay 1 sa 30 dk sonra çözüldü", false))
                .isEqualTo("Kritik · Takım A · Olay 1 sa 30 dk sonra çözüldü");
        assertThat(IncidentRecordMail.preheader(Severity.HIGH, "Takım A", "Yüksek önemde yeni olay — Açık", true))
                .isEqualTo("Yüksek · Takım A · Yeni olay — Açık · SLA ihlal edildi");
        assertThat(IncidentRecordMail.preheader(null, null, "Olay kaydı güncellendi", false)).isEqualTo("Olay kaydı güncellendi");

        Map<String, Object> m = resolvedCritical();
        m.put("title", "Ödeme <x>");
        String html = mail(m, "RESOLVED").html();
        assertThat(html).contains("<title>[Site Monitor] Olay Çözüldü — Ödeme &lt;x&gt;</title>")
                .contains("\">Kritik · Takım A · Olay 1 sa 30 dk sonra çözüldü&#8199;");
        assertThat(mail(base(), "NEW").html()).contains("<title>[Site Monitor] Yeni Olay Bildirimi — Ödeme servisi kesintisi</title>");
        assertThat(mail(base(), "UPDATED").html()).contains("<title>[Site Monitor] Olay Güncellendi — Ödeme servisi kesintisi</title>");
    }

    @Test
    @DisplayName("Outlook: sol renkli şerit yok, önem kenarı üstte; çizelge yalnız tablo (flex / grid yok); kutucuklarda MSO hayalet hücre")
    void outlookSafeMarkup() {
        String html = mail(resolvedCritical(), "RESOLVED").html();
        assertThat(html).doesNotContain("border-left:").doesNotContain("display:flex").doesNotContain("display:grid")
                .contains("<!--[if mso]><td width=\"25%\" valign=\"top\"><![endif]-->");
        String timeline = html.substring(html.indexOf("data-slot=\"inc-mail-timeline\""), html.indexOf("Tespit: oluştan 5 dk sonra"));
        assertThat(timeline).doesNotContain("<img").doesNotContain("<div");
    }
}
