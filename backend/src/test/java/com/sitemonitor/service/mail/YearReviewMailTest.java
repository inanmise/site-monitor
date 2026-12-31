package com.sitemonitor.service.mail;

import com.sitemonitor.service.yearreview.YearReviewSamples;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

class YearReviewMailTest {

    private static final String BASE = "https://sitemonitor.example.com";

    private static int count(String s, String needle) {
        Matcher m = Pattern.compile(Pattern.quote(needle)).matcher(s);
        int n = 0;
        while (m.find()) n++;
        return n;
    }

    @Test
    void turkishMailCarriesTheYearAndTheNumbers() {
        MailDoc.Mail m = YearReviewMail.build(YearReviewSamples.payload(2026, false, "tr"), "tr", BASE);
        assertThat(YearReviewMail.subject(2026, "tr")).isEqualTo("[Site Monitor] 2026 Yıl Özeti");
        assertThat(m.html()).contains("2026 Site Monitor'de nasıl geçti".replace("'", "&#39;"))
                .contains("58.210")              // oturum
                .contains("%99,87")              // erişilebilirlik
                .contains("7 dk")                // ortanca sahiplenme
                .contains("Ağ Operasyon Takımı") // teşekkür çipi
                .contains("Kuantum Geçişi analizi")
                .contains(BASE + "/?tab=yearreview&amp;yr_y=2026");
        assertThat(m.text()).contains("58.210").contains("2027 yılını birlikte şekillendirelim");
        assertThat(count(m.html(), "cid:brand-logo")).isEqualTo(1);
        // Biten yıl: "henüz bitmedi" notu yok.
        assertThat(m.text()).doesNotContain("henüz bitmedi");
    }

    @Test
    void englishMailUsesEnglishFormats() {
        MailDoc.Mail m = YearReviewMail.build(YearReviewSamples.payload(2026, false, "en"), "en", BASE);
        assertThat(YearReviewMail.subject(2026, "en")).isEqualTo("[Site Monitor] 2026 Year in Review");
        assertThat(m.html()).contains("58,210").contains("99.87%").contains("Let&#39;s shape 2027 together");
        assertThat(m.text()).contains("2026 at Site Monitor");
    }

    @Test
    void neverCarriesPeopleOrTheOneWordBrand() {
        for (String lang : new String[]{"tr", "en"}) {
            MailDoc.Mail m = YearReviewMail.build(YearReviewSamples.payload(2026, false, lang), lang, BASE);
            // Kişi listesi (maskeli de olsa) postada yer almaz.
            assertThat(m.html()).doesNotContain("ab•••c").doesNotContain("de•••f");
            assertThat(m.text()).doesNotContain("ab•••c");
            assertThat(m.html()).doesNotContainPattern("SiteMonitor(?!\\.example)");
            // Outlook: sol şerit yok.
            assertThat(m.html()).doesNotContain("border-left:4px").doesNotContain("border-left: 4px");
        }
    }

    @Test
    void liveYearSaysItIsNotOver() {
        MailDoc.Mail m = YearReviewMail.build(YearReviewSamples.payload(2026, true, "tr"), "tr", BASE);
        assertThat(m.text()).contains("Yıl henüz bitmedi; rakamlar 31 Aralık 2026 itibarıyladır.");
    }

    @Test
    void unreadableSectionIsSaidNotZero() {
        Map<String, Object> data = YearReviewSamples.withUnreadable(YearReviewSamples.payload(2026, false, "tr"), "alarms");
        MailDoc.Mail m = YearReviewMail.build(data, "tr", BASE);
        assertThat(m.text()).contains("Bu bölüm özet hazırlanırken okunamadı.");
        assertThat(m.text()).doesNotContain("Açılan alarm");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> withSection(Map<String, Object> data, String name, Map<String, Object> patch) {
        Map<String, Object> s = new LinkedHashMap<>((Map<String, Object>) data.get("sections"));
        Map<String, Object> sec = new LinkedHashMap<>((Map<String, Object>) s.get(name));
        sec.putAll(patch);
        s.put(name, sec);
        Map<String, Object> out = new LinkedHashMap<>(data);
        out.put("sections", s);
        return out;
    }

    @Test
    void renewalsOutsideRetentionAreSaidNotZero() {
        for (String lang : new String[]{"tr", "en"}) {
            Map<String, Object> renewals = new LinkedHashMap<>();
            renewals.put("renewals", null);
            renewals.put("before_expiry", null);
            renewals.put("clamped", true);
            Map<String, Object> data = withSection(YearReviewSamples.payload(2025, false, lang), "certificates",
                    Map.of("renewals", renewals, "errors", Map.of("renewals", "retention")));
            MailDoc.Mail m = YearReviewMail.build(data, lang, BASE);
            if ("tr".equals(lang)) {
                assertThat(m.text()).contains("okunamadı").contains("saklama süresi dışında")
                        .doesNotContain("Yenilenen sertifika: 0");
            } else {
                assertThat(m.text()).contains("could not be read").contains("retention period");
            }
        }
    }

    @Test
    void truncatedCountsAreLowerBounds() {
        Map<String, Object> data = withSection(YearReviewSamples.payload(2026, false, "tr"), "usage",
                Map.of("new_users_truncated", true));
        data = withSection(data, "thanks", Map.of("feedback_truncated", true, "teams_truncated", true));
        MailDoc.Mail tr = YearReviewMail.build(data, "tr", BASE);
        assertThat(tr.text()).contains("en az 188").contains("en az 47 bildirim").contains("Bu yıl en az 4 takım");
        MailDoc.Mail en = YearReviewMail.build(data, "en", BASE);
        assertThat(en.text()).contains("at least 188").contains("at least 47 reports").contains("at least 4 teams");
        // Bayrak yoksa "en az" yazılmaz.
        MailDoc.Mail plain = YearReviewMail.build(YearReviewSamples.payload(2026, false, "tr"), "tr", BASE);
        assertThat(plain.text()).doesNotContain("en az ");
    }

    @Test
    void unknownValuesAreDashesAndNoButtonWithoutHttpBase() {
        Map<String, Object> data = new LinkedHashMap<>(YearReviewSamples.payload(2026, false, "tr"));
        MailDoc.Mail m = YearReviewMail.build(data, "tr", "javascript:alert(1)");
        assertThat(m.html()).doesNotContain("tab=yearreview").doesNotContain("javascript:");
        assertThat(YearReviewMail.num(null, false)).isEqualTo("—");
        assertThat(YearReviewMail.pct(99.999, false)).isEqualTo("%99,99");
        assertThat(YearReviewMail.duration(1500, true)).isEqualTo("1 d 1 h");
        assertThat(YearReviewMail.duration(65, false)).isEqualTo("1 sa 5 dk");
    }
}
