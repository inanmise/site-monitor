package com.sitemonitor.service.techerror;

import com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException;
import com.sitemonitor.service.techerror.TechErrorCalc.Result;
import com.sitemonitor.service.techerror.TechErrorCalc.Status;
import com.sitemonitor.service.techerror.TechErrorTemplate.Calc;
import com.sitemonitor.service.techerror.TechErrorTemplate.Field;
import com.sitemonitor.service.techerror.TechErrorTemplate.Template;
import com.sitemonitor.service.techerror.TechErrorValues.Values;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Otomatik hesaplanan oranlar (2026-10-16, kullanıcı isteği: "kullanıcı adetleri girer, yüzdeleri sistem hesaplar").
 * {@link #TABLE} istemcinin aynası ({@code techErrorModel.calcResult}) için de TEK doğruluk tablosu: JS testi bu
 * dosyadan okur — iki taraf ayrışamaz.
 */
class TechErrorCalcTest {

    /**
     * { formül, şablondaki başvuru alanları (kimlik=tür), bu ayın değerleri, geçen ay ("-" = rapor yok), durum, değer }.
     * Formül: {@code ratio:a/b} = a ÷ b × 100, {@code ratio:a-c/b} = (a − c) ÷ b × 100, {@code change:a}, {@code increase:a}.
     */
    static final String[][] TABLE = {
            { "ratio:a/b", "a=number,b=number", "a=5,b=200", "-", "OK", "2.5" },
            { "ratio:a-c/b", "a=number,b=number,c=number", "a=50,b=1000,c=10", "-", "OK", "4" },
            { "ratio:a/b", "a=number,b=number", "a=1,b=3", "-", "OK", "33.33" },
            { "ratio:a/b", "a=number,b=number", "a=2.675,b=100", "-", "OK", "2.68" },
            { "ratio:a/b", "a=number,b=number", "a=8529,b=1234567", "-", "OK", "0.69" },
            // inceleme 2026-10-16: 59 / 4000 × 100 = 1,4749999999999999 (kısa gösterim) → 1,47 — ekran da 1,47 (1,48 değil)
            { "ratio:a/b", "a=number,b=number", "a=59,b=4000", "-", "OK", "1.47" },
            // kullanıcı kararı 2026-10-16: 0,01'in altı 2 anlamlı hane (en çok 6 ondalık) — sahte %0 yok
            { "ratio:a/b", "a=number,b=number", "a=28,b=1000000", "-", "OK", "0.0028" },
            { "ratio:a/b", "a=number,b=number", "a=405,b=10000000", "-", "OK", "0.0041" },
            { "ratio:a/b", "a=number,b=number", "a=1,b=1000000000", "-", "OK", "0" },
            { "ratio:a/b", "a=number,b=number", "a=0,b=100", "-", "OK", "0" },
            { "ratio:a/b", "a=number,b=number", "a=5250,b=1250000", "-", "OK", "0.42" },
            { "ratio:a/b", "a=number,b=number", "a=5", "-", "MISSING", "" },
            { "ratio:a-c/b", "a=number,b=number,c=number", "a=50,b=1000", "-", "MISSING", "" },
            { "ratio:a/b", "a=number,b=number", "a=5,b=0", "-", "ZERO", "" },
            { "ratio:a-c/b", "a=number,b=number,c=number", "a=5,b=100,c=10", "-", "NEGATIVE", "" },
            { "ratio:a/b", "a=percent,b=number", "a=5,b=100", "-", "BAD_REF", "" },
            { "ratio:a/b", "b=number", "b=100", "-", "BAD_REF", "" },
            { "ratio:a/b", "a=number,b=number", "a=1000000000000000,b=1", "-", "RANGE", "" },
            { "change:a", "a=number", "a=110", "a=100", "OK", "10" },
            { "change:a", "a=number", "a=90", "a=100", "OK", "10" },
            { "change:a", "a=number", "a=1250000", "a=1000000", "OK", "25" },
            { "change:a", "a=number", "a=110", "-", "MANUAL", "" },
            { "change:a", "a=number", "a=110", "", "MANUAL", "" },
            { "change:a", "a=number", "", "a=100", "MISSING", "" },
            { "change:a", "a=number", "a=5", "a=0", "ZERO", "" },
            { "change:a", "a=percent", "a=5", "a=4", "BAD_REF", "" },
            { "increase:a", "a=number", "a=110", "a=100", "OK", "true" },
            { "increase:a", "a=number", "a=90", "a=100", "OK", "false" },
            { "increase:a", "a=number", "a=100", "a=100", "EQUAL", "" },
            { "increase:a", "a=number", "a=100", "-", "MANUAL", "" },
            { "increase:a", "a=number", "", "a=100", "MISSING", "" },
            { "increase:a", "a=number", "a=5", "a=0", "OK", "true" },
            // 2026-10-17 (4b) hedef karşılaştırması: alan "tür@hedef@daha-iyi"; yüksek iyi → ≥, düşük iyi → ≤; eşitlik tutturuldu
            { "compare:a", "a=percent@99.95@higher", "a=99.99", "-", "OK", "true" },
            { "compare:a", "a=percent@99.95@higher", "a=99.95", "-", "OK", "true" },
            { "compare:a", "a=percent@99.95@higher", "a=99.9", "-", "OK", "false" },
            { "compare:a", "a=percent@1@lower", "a=0.42", "-", "OK", "true" },
            { "compare:a", "a=percent@1@lower", "a=1", "-", "OK", "true" },
            { "compare:a", "a=percent@1@lower", "a=1.5", "-", "OK", "false" },
            // yön yazılmamış yüzde: varsayılan düşük-iyi (hata oranı)
            { "compare:a", "a=percent@1", "a=0.5", "-", "OK", "true" },
            { "compare:a", "a=percent@99.95@higher", "", "-", "MISSING", "" },
            { "compare:a", "a=percent@99.95@higher", "", "a=99.9", "MISSING", "" },
            // hedefsiz yüzde, sayı alanı, olmayan alan → formül kullanılamaz (elle)
            { "compare:a", "a=percent", "a=99.9", "-", "BAD_REF", "" },
            // yönsüz ("none") alan hedefle karşılaştırılamaz (inceleme 2026-10-17: "yüksek" sayılıp rengi ters çeviriyordu)
            { "compare:a", "a=percent@1@none", "a=0.5", "-", "BAD_REF", "" },
            { "compare:a", "a=number", "a=5", "-", "BAD_REF", "" },
            { "compare:a", "b=percent@99.95@higher", "b=99.9", "-", "BAD_REF", "" },
    };

    /**
     * Anomali konularından toplam ({@code issue_sum}, 2026-12-25) — istemci aynası {@code techErrorModel.issueSumResult}
     * için TEK doğruluk tablosu (JS testi bu dosyadan okur; {@link #TABLE}'dan SONRA durmalı — JS ilk "TABLE = {" bloğunu
     * okur). { anomali bölümleri, konular, durum, değer, eksik konular }.
     * Bölüm: {@code s1=ask} (kesinti sorusu açık), {@code s1=noask} (kapalı), sonuna {@code +hide} = "müşteri etkisi yoksa
     * konuyu rapora alma". Konu: {@code bölüm:kimlik=kesinti/adet[/i0]} — kesinti y (Evet) | n (Hayır) | u (cevapsız),
     * adet boş = girilmemiş, {@code i0} = müşteri etkisi yok.
     */
    static final String[][] ISSUE_SUM_TABLE = {
            { "s1=ask", "s1:a=y/1200,s1:b=y/300,s1:c=n/5000", "OK", "1500", "" },
            // cevapsız konu sayılmaz
            { "s1=ask", "s1:a=y/1200,s1:b=u/700", "OK", "1200", "" },
            // kesinti kaynaklı konunun adedi boş → kısmi toplam YOK, değer kaldırılır
            { "s1=ask", "s1:a=y/1200,s1:b=y/", "MISSING", "", "b" },
            { "s1=ask", "s1:a=y/,s1:b=y/", "MISSING", "", "a,b" },
            // kesinti kaynaklı konu yok → elle (girilen değer kalır)
            { "s1=ask", "s1:a=n/1200,s1:b=u/", "MANUAL", "", "" },
            { "s1=ask", "", "MANUAL", "", "" },
            // hiçbir bölüm kesinti sorusunu sormuyor / anomali bölümü yok → elle
            { "s1=noask", "s1:a=y/1200", "MANUAL", "", "" },
            { "", "", "MANUAL", "", "" },
            // birden çok bölüm: soran bütün bölümler toplanır, sormayanlar sayılmaz (adedi boş olsa da)
            { "s1=ask,s2=ask", "s1:a=y/1200,s2:b=y/300", "OK", "1500", "" },
            { "s1=ask,s2=noask", "s1:a=y/100,s2:b=y/900", "OK", "100", "" },
            { "s1=ask,s2=noask", "s1:a=y/5,s2:b=y/", "OK", "5", "" },
            // PDF'e girmeyen konu (müşteri etkisi yok + "konuyu rapora alma") SAYILIR
            { "s1=ask+hide", "s1:a=y/1200/i0,s1:b=y/300", "OK", "1500", "" },
            { "s1=ask", "s1:a=y/0", "OK", "0", "" },
            { "s1=ask", "s1:a=y/999999999999999,s1:b=y/2", "RANGE", "", "" },
    };

    static Calc calcOf(String spec) {
        String[] p = spec.split(":", 2);
        if (!"ratio".equals(p[0])) return new Calc(p[0], null, null, null, p[1]);
        String[] nd = p[1].split("/", 2);
        String[] num = nd[0].split("-", 2);
        return Calc.ratio(num[0], num.length > 1 ? num[1] : null, nd[1]);
    }

    static Map<String, Object> numbers(String spec) {
        if ("-".equals(spec)) return null;
        Map<String, Object> m = new LinkedHashMap<>();
        if (spec.isEmpty()) return m;
        for (String kv : spec.split(",")) {
            String[] p = kv.split("=", 2);
            m.put(p[0], Double.parseDouble(p[1]));
        }
        return m;
    }

    @Test
    @DisplayName("doğruluk tablosu: oran, düşülen sayı, bölen 0, eksik girdi, geçersiz başvuru, değişim ve artış (geçen ay yoksa elle)")
    void truthTable() {
        assertThat(TABLE.length).isGreaterThanOrEqualTo(20);
        for (String[] row : TABLE) {
            Calc c = calcOf(row[0]);
            Map<String, Field> byId = new HashMap<>();
            for (String kv : row[1].split(",")) {
                String[] p = kv.split("=", 2);
                String[] tv = p[1].split("@", 3);     // tür[@hedef[@daha-iyi]] (4b)
                byId.put(p[0], new Field(p[0], p[0], tv[0], null, null, null, tv.length > 1 ? Double.valueOf(tv[1]) : null,
                        tv.length > 2 ? tv[2] : null));
            }
            boolean yesNo = "increase".equals(c.kind()) || "compare".equals(c.kind());
            Field f = new Field("x", "x", yesNo ? "yesno" : "percent", null, null, c);
            byId.put("x", f);
            Result r = TechErrorCalc.result(f, byId, numbers(row[2]), numbers(row[3]));
            assertThat(r.status()).as(String.join(" | ", row)).isEqualTo(Status.valueOf(row[4]));
            if (row[5].isEmpty()) {
                assertThat(r.value()).as(String.join(" | ", row)).isNull();
            } else if ("true".equals(row[5]) || "false".equals(row[5])) {
                assertThat(r.value()).as(String.join(" | ", row)).isEqualTo(Boolean.parseBoolean(row[5]));
            } else {
                assertThat(TechErrorValues.compact((Double) r.value()).doubleValue()).as(String.join(" | ", row))
                        .isEqualTo(Double.parseDouble(row[5]));
            }
        }
    }

    static Template tpl() {
        return TechErrorTemplate.defaults("tr");
    }

    /** {@link #ISSUE_SUM_TABLE} bölüm tanımından şablon: varsayılan anomali bölümünün kopyaları, kimlik ve sorular değişir. */
    static Template issueSumTemplate(String spec) {
        Template base = TechErrorTemplate.defaults("tr");
        TechErrorTemplate.Section issues = base.sections().stream().filter(x -> "issues".equals(x.kind())).findFirst().orElseThrow();
        List<TechErrorTemplate.Section> out = new ArrayList<>();
        out.add(base.sections().stream().filter(x -> "summary".equals(x.id())).findFirst().orElseThrow());
        if (!spec.isEmpty()) {
            for (String part : spec.split(",")) {
                String[] p = part.split("=", 2);
                boolean ask = p[1].startsWith("ask");
                boolean hide = p[1].endsWith("+hide");
                TechErrorTemplate.IssueOptions o = TechErrorTemplate.IssueOptions.defaults(false);
                o = new TechErrorTemplate.IssueOptions(o.askTime(), o.timeLabel(), ask, o.outageLabel(), o.outageIdLabel(),
                        o.askImpact(), o.impactLabel(), hide ? "hide_topic" : o.noImpactDisplay(), o.allowImages(), o.ratioOf());
                out.add(new TechErrorTemplate.Section(p[0], "issues", issues.title(), issues.fields(), issues.slots(),
                        issues.itemTitle(), issues.descriptionLabel(), issues.customersLabel(), issues.errorsLabel(),
                        issues.text(), issues.lines(), issues.columns(), issues.rows(), issues.host(), issues.tiles(), o));
            }
        }
        return new Template(base.lang(), base.title(), out);
    }

    /** {@link #ISSUE_SUM_TABLE} konu tanımı → bölüm kimliğine göre konular. */
    static Map<String, List<TechErrorValues.Issue>> issueSumTopics(String spec) {
        Map<String, List<TechErrorValues.Issue>> out = new LinkedHashMap<>();
        if (spec.isEmpty()) return out;
        for (String part : spec.split(",")) {
            String[] sp = part.split(":", 2);
            String[] kv = sp[1].split("=", 2);
            String[] a = kv[1].split("/", -1);
            Boolean outage = switch (a[0]) { case "y" -> Boolean.TRUE; case "n" -> Boolean.FALSE; default -> null; };
            Number errors = a[1].isEmpty() ? null : Long.valueOf(a[1]);
            Boolean impact = a.length > 2 && "i0".equals(a[2]) ? Boolean.FALSE : null;
            out.computeIfAbsent(sp[0], k -> new ArrayList<>()).add(new TechErrorValues.Issue(kv[0], "Konu " + kv[0], null, true,
                    null, null, errors, null, null, null, false, outage, Boolean.TRUE.equals(outage) ? "INC-" + kv[0] : null,
                    impact, Map.of(), null));
        }
        return out;
    }

    @Test
    @DisplayName("2026-12-25 doğruluk tablosu (anomali toplamı): yalnız kesinti kaynaklı konular, eksik adet kısmi toplam değil, "
            + "kesinti sorusu yoksa elle, birden çok bölüm, PDF'e girmeyen konu sayılır")
    void issueSumTruthTable() {
        assertThat(ISSUE_SUM_TABLE.length).isGreaterThanOrEqualTo(10);
        for (String[] row : ISSUE_SUM_TABLE) {
            Result r = TechErrorCalc.issueSum(issueSumTemplate(row[0]), issueSumTopics(row[1]));
            String label = String.join(" | ", row);
            assertThat(r.status()).as(label).isEqualTo(Status.valueOf(row[2]));
            if (row[3].isEmpty()) assertThat(r.value()).as(label).isNull();
            else assertThat(((Number) r.value()).doubleValue()).as(label).isEqualTo(Double.parseDouble(row[3]));
            assertThat(r.missing()).as(label).containsExactlyElementsOf(row[4].isEmpty() ? List.of() : List.of(row[4].split(",")));
        }
        // Konusuz çağrı (tek alan sonucu) her zaman elle — toplam yalnız uygulamada hesaplanır
        Field sum = tpl().allFields().stream().filter(TechErrorCalc::issueSumField).findFirst().orElseThrow();
        assertThat(TechErrorCalc.result(sum, Map.of(), Map.of(), null).status()).isEqualTo(Status.MANUAL);
    }

    static Values issueValues(Map<String, Object> fields, String topics) {
        return new Values(fields, issueSumTopics(topics), Map.of());
    }

    @Test
    @DisplayName("2026-12-25 uygulama (varsayılan şablon): kesinti kaynaklı adet konulardan toplanır, girilen değer yok sayılır; "
            + "kesinti hariç oran ve kesinti payı toplamı okur")
    void issueSumApplied() {
        Map<String, Object> f = new HashMap<>(Map.of("total-tx", 100000, "error-count", 2000, "had-outage", true,
                "outage-errors", 99));
        TechErrorCalc.Applied a = TechErrorCalc.applyDetailed(tpl(),
                issueValues(f, "issues:a=y/1200,issues:b=y/300,issues:c=n/5000"), null);
        Map<String, Object> out = a.values().fields();
        assertThat(out.get("outage-errors")).isEqualTo(1500L);
        assertThat(a.statuses().get("outage-errors")).isEqualTo(Status.OK);
        // (2000 − 1500) ÷ 100000 × 100 = 0,5 ; 1500 ÷ 2000 × 100 = 75
        assertThat(((Number) out.get("error-rate-excl")).doubleValue()).isEqualTo(0.5);
        assertThat(((Number) out.get("outage-share")).doubleValue()).isEqualTo(75.0);
    }

    @Test
    @DisplayName("2026-12-25: kesinti kaynaklı konu yoksa elle — girilen değer kalır ve oranlar onu okur")
    void issueSumManualKeepsTyped() {
        Map<String, Object> f = new HashMap<>(Map.of("total-tx", 100000, "error-count", 2000, "had-outage", true,
                "outage-errors", 400));
        TechErrorCalc.Applied a = TechErrorCalc.applyDetailed(tpl(), issueValues(f, "issues:a=n/1200,issues:b=u/"), null);
        assertThat(a.statuses().get("outage-errors")).isEqualTo(Status.MANUAL);
        assertThat(a.values().fields().get("outage-errors")).isEqualTo(400);
        assertThat(((Number) a.values().fields().get("outage-share")).doubleValue()).isEqualTo(20.0);
        // Kesinti sorusu kapalı şablon da elle
        Template noAsk = TechErrorTestTemplates.withoutOutageQuestion(tpl());
        TechErrorCalc.Applied b = TechErrorCalc.applyDetailed(noAsk, issueValues(f, "issues:a=y/1200"), null);
        assertThat(b.statuses().get("outage-errors")).isEqualTo(Status.MANUAL);
        assertThat(b.values().fields().get("outage-errors")).isEqualTo(400);
    }

    @Test
    @DisplayName("2026-12-25: adedi boş kesinti kaynaklı konu → değer kaldırılır, oranlar da boş (kısmi toplam yazılmaz)")
    void issueSumMissingRemovesValue() {
        Map<String, Object> f = new HashMap<>(Map.of("total-tx", 100000, "error-count", 2000, "had-outage", true,
                "outage-errors", 400));
        TechErrorCalc.Applied a = TechErrorCalc.applyDetailed(tpl(), issueValues(f, "issues:a=y/1200,issues:b=y/"), null);
        assertThat(a.statuses().get("outage-errors")).isEqualTo(Status.MISSING);
        assertThat(a.values().fields()).doesNotContainKey("outage-errors").doesNotContainKey("outage-share")
                .doesNotContainKey("error-rate-excl");
        assertThat(a.values().fields()).containsKey("error-rate");
    }

    @Test
    @DisplayName("2026-12-25: 'Dönemde kesinti oldu mu?' Hayır → kesinti adedi muaf, hesaplanmaz (konular kesinti kaynaklı olsa da)")
    void issueSumExempt() {
        Map<String, Object> f = new HashMap<>(Map.of("total-tx", 100000, "error-count", 2000, "had-outage", false,
                "outage-errors", 400));
        TechErrorCalc.Applied a = TechErrorCalc.applyDetailed(tpl(), issueValues(f, "issues:a=y/1200"), null);
        assertThat(a.values().fields()).doesNotContainKey("outage-errors").doesNotContainKey("outage-share");
        assertThat(a.statuses()).doesNotContainKey("outage-errors");
    }

    @Test
    @DisplayName("2026-12-25: zincir istisnası yalnız orana — değişim / artış / karşılaştırma toplam alanına başvuramaz")
    void issueSumChainOnlyForRatio() {
        Field sum = new Field("s", "s", "number", null, null, Calc.issueSum());
        Map<String, Field> byId = new HashMap<>(Map.of("s", sum, "b", new Field("b", "b", "number", null, null, null)));
        Field ratio = new Field("r", "r", "percent", null, null, Calc.ratio("s", null, "b"));
        assertThat(TechErrorCalc.result(ratio, byId, Map.of("s", 5, "b", 100), null).status()).isEqualTo(Status.OK);
        Field change = new Field("c", "c", "percent", null, null, Calc.change("s"));
        assertThat(TechErrorCalc.result(change, byId, Map.of("s", 5), Map.of("s", 4)).status()).isEqualTo(Status.BAD_REF);
        Field inc = new Field("i", "i", "yesno", null, null, Calc.increase("s"));
        assertThat(TechErrorCalc.result(inc, byId, Map.of("s", 5), Map.of("s", 4)).status()).isEqualTo(Status.BAD_REF);
    }


    @Test
    @DisplayName("uygulama (varsayılan şablon): oranlar adetlerden; istemcinin gönderdiği oran yok sayılır; eksik girdide oran boş")
    void applyOnDefaults() {
        Template t = tpl();
        Map<String, Object> f = new HashMap<>();
        f.put("total-tx", 1250000);
        f.put("error-count", 5250);
        f.put("unmapped-count", 120);
        f.put("quota-count", 80);
        f.put("had-outage", true);
        f.put("outage-errors", 250);
        f.put("error-rate", 9.9);                                    // istemci yanlış gönderse de sunucu hesaplar
        f.put("sla-rate", 99.5);                                     // elle girilen yüzde aynen kalır
        Values v = TechErrorCalc.apply(t, TechErrorValues.normalize(Map.of("fields", f), t), Map.of("total-tx", 1000000L));
        assertThat(v.fields()).containsEntry("error-rate", 0.42)
                .containsEntry("error-rate-excl", 0.4)
                .containsEntry("unmapped-rate", 2.29)
                .containsEntry("quota-rate", 1.52)
                .containsEntry("outage-share", 4.76)
                .containsEntry("tx-increase", true)
                .containsEntry("tx-increase-pct", 25L)
                .containsEntry("sla-rate", 99.5);
        // Teknik hata adedi silinince ona bağlı oranlar BOŞ (eski hesap kalmaz)
        f.remove("error-count");
        Values v2 = TechErrorCalc.apply(t, TechErrorValues.normalize(Map.of("fields", f), t), Map.of("total-tx", 1000000L));
        assertThat(v2.fields()).doesNotContainKeys("error-rate", "error-rate-excl", "unmapped-rate", "quota-rate", "outage-share")
                .containsEntry("tx-increase-pct", 25L);
    }

    @Test
    @DisplayName("uygulama: geçen ayın raporu yoksa değişim ve artış ELLE (girilen değer kalır); 'kesinti yok' cevabında hariç oran muaf")
    void applyManualAndExempt() {
        Template t = tpl();
        Map<String, Object> f = new HashMap<>();
        f.put("total-tx", 1000);
        f.put("error-count", 10);
        f.put("tx-increase", false);
        f.put("tx-increase-pct", 3.5);
        f.put("had-outage", false);
        f.put("outage-errors", 4);                                   // muaf: saklanmaz
        Values v = TechErrorCalc.apply(t, TechErrorValues.normalize(Map.of("fields", f), t), null);
        assertThat(v.fields()).containsEntry("tx-increase", false).containsEntry("tx-increase-pct", 3.5)
                .containsEntry("error-rate", 1L)
                .doesNotContainKeys("outage-errors", "error-rate-excl", "outage-share");
        // Geçen ay rapor var ama toplam işlem girilmemiş → yine elle
        Values v2 = TechErrorCalc.apply(t, TechErrorValues.normalize(Map.of("fields", f), t), Map.of("error-count", 5L));
        assertThat(v2.fields()).containsEntry("tx-increase-pct", 3.5);
        // Değişim yoksa (aynı adet) artış boş, değişim %0
        Values v3 = TechErrorCalc.apply(t, TechErrorValues.normalize(Map.of("fields", f), t), Map.of("total-tx", 1000L));
        assertThat(v3.fields()).doesNotContainKey("tx-increase").containsEntry("tx-increase-pct", 0L);
    }

    @Test
    @DisplayName("uygulama: formülü kullanılamayan alan (başvurduğu alan şablondan silinmiş) elle girilir — değer korunur")
    void applyBadRefKeepsManual() {
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("lang", "tr");
        raw.put("title", "{kanal}");
        raw.put("sections", List.of(Map.of("id", "m", "kind", "metrics", "title", "G", "fields", List.of(
                Map.of("id", "total", "label", "Toplam", "type", "number"),
                Map.of("id", "rate", "label", "Oran", "type", "percent", "calc",
                        Map.of("kind", "ratio", "num", "silinmis", "den", "total"))))));
        Template t = TechErrorTemplate.normalize(raw);       // başvuru kayıtta reddedilmez
        assertThat(t.allFields().get(1).calc().num()).isEqualTo("silinmis");
        Values v = TechErrorCalc.apply(t, TechErrorValues.normalize(Map.of("fields", Map.of("total", 10, "rate", 7.5)), t), null);
        assertThat(v.fields()).containsEntry("rate", 7.5);
    }

    static Map<String, Object> oneField(Map<String, Object> field) {
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("lang", "tr");
        raw.put("title", "{kanal}");
        List<Object> fields = new ArrayList<>();
        fields.add(Map.of("id", "a", "label", "A", "type", "number"));
        fields.add(Map.of("id", "b", "label", "B", "type", "number"));
        fields.add(field);
        raw.put("sections", List.of(Map.of("id", "m", "kind", "metrics", "title", "G", "fields", fields)));
        return raw;
    }

    @Test
    @DisplayName("şablon: hesap biçimce denetlenir (tür, alan türü, zorunlu alan, kendine başvuru, kimlik); saklıda geçersiz hesap düşer")
    void templateValidation() {
        Map<String, Object> ok = oneField(Map.of("id", "r", "label", "R", "type", "percent",
                "calc", Map.of("kind", "ratio", "num", "a", "den", "b")));
        Template t = TechErrorTemplate.normalize(ok);
        assertThat(t.allFields().get(2).calc()).isEqualTo(Calc.ratio("a", null, "b"));
        // Gidiş-dönüş: JSON'da yalnız dolu anahtarlar
        assertThat(TechErrorTemplate.toJson(t)).contains("\"calc\":{\"kind\":\"ratio\",\"num\":\"a\",\"den\":\"b\"}");
        assertThat(TechErrorTemplate.fromStored(TechErrorTemplate.toJson(t)).allFields().get(2).calc()).isEqualTo(Calc.ratio("a", null, "b"));
        // 2026-12-25 anomali toplamı: sayı alanında geçerli, başvurusuz (yazılan başvurular düşer), JSON'da yalnız tür
        Template sumT = TechErrorTemplate.normalize(oneField(Map.of("id", "r", "label", "R", "type", "number",
                "calc", Map.of("kind", "issue_sum", "of", "a"))));
        assertThat(sumT.allFields().get(2).calc()).isEqualTo(Calc.issueSum());
        assertThat(TechErrorTemplate.toJson(sumT)).contains("\"calc\":{\"kind\":\"issue_sum\"}");
        assertThat(TechErrorTemplate.fromStored(TechErrorTemplate.toJson(sumT)).allFields().get(2).calc()).isEqualTo(Calc.issueSum());
        // Boş tür = elle
        assertThat(TechErrorTemplate.normalize(oneField(Map.of("id", "r", "label", "R", "type", "percent",
                "calc", Map.of("kind", "")))).allFields().get(2).calc()).isNull();

        List<Map<String, Object>> bad = List.of(
                Map.of("id", "r", "label", "R", "type", "number", "calc", Map.of("kind", "ratio", "num", "a", "den", "b")),
                Map.of("id", "r", "label", "R", "type", "percent", "calc", Map.of("kind", "increase", "of", "a")),
                Map.of("id", "r", "label", "R", "type", "yesno", "calc", Map.of("kind", "change", "of", "a")),
                Map.of("id", "r", "label", "R", "type", "percent", "calc", Map.of("kind", "ratio", "num", "a")),
                Map.of("id", "r", "label", "R", "type", "percent", "calc", Map.of("kind", "ratio", "num", "r", "den", "b")),
                Map.of("id", "r", "label", "R", "type", "percent", "calc", Map.of("kind", "ratio", "num", "A B", "den", "b")),
                Map.of("id", "r", "label", "R", "type", "percent", "calc", Map.of("kind", "sum", "num", "a", "den", "b")),
                // 2026-12-25: anomali toplamı yalnız sayı alanında
                Map.of("id", "r", "label", "R", "type", "percent", "calc", Map.of("kind", "issue_sum")),
                Map.of("id", "r", "label", "R", "type", "yesno", "calc", Map.of("kind", "issue_sum")),
                Map.of("id", "r", "label", "R", "type", "percent", "calc", "ratio"));
        for (Map<String, Object> field : bad) {
            assertThatThrownBy(() -> TechErrorTemplate.normalize(oneField(field))).as(field.toString())
                    .isInstanceOf(FieldValidationException.class);
            // Saklı şablon hoşgörülü: alan kalır, hesap düşer (alan elle girilir)
            Template stored = TechErrorTemplate.fromStored(TechErrorTemplate.JSON.writeValueAsString(oneField(field)));
            assertThat(stored.allFields()).extracting(Field::id).contains("r");
            assertThat(stored.allFields().stream().filter(x -> "r".equals(x.id())).findFirst().orElseThrow().calc()).isNull();
        }
    }

    @Test
    @DisplayName("2026-10-17 (4b): raporun o aya özel hedefi şablonun hedefini ezer; karşılaştırma hesaplanmış yüzdeyi görür (iki geçiş)")
    void compareUsesReportTargetAndComputedPercent() {
        Template t = tpl();
        Map<String, Object> f = new HashMap<>();
        f.put("sla-rate", 99.9);
        // Şablon hedefi %99,95 → altında; raporun hedefi %99,8 → tutturuldu
        Values base = TechErrorCalc.apply(t, TechErrorValues.normalize(Map.of("fields", f), t), null);
        assertThat(base.fields()).containsEntry("sla-above", false);
        Values own = TechErrorCalc.apply(t, TechErrorValues.normalize(Map.of("fields", f, "targets", Map.of("sla-rate", 99.8)), t), null);
        assertThat(own.fields()).containsEntry("sla-above", true);
        assertThat(own.targets()).containsEntry("sla-rate", 99.8);
        // Hesaplanan yüzdeye karşılaştırma: hata oranı (5 / 1000 = %0,5) hedef %1'in altında → "iyi" sorusu Evet
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("lang", "tr");
        raw.put("title", "{kanal}");
        raw.put("sections", List.of(Map.of("id", "m", "kind", "metrics", "title", "G", "fields", List.of(
                Map.of("id", "a", "label", "Hata", "type", "number"),
                Map.of("id", "b", "label", "İşlem", "type", "number"),
                Map.of("id", "r", "label", "Oran", "type", "percent", "target", 1, "better", "lower",
                        "calc", Map.of("kind", "ratio", "num", "a", "den", "b")),
                Map.of("id", "ok", "label", "Hedefte mi?", "type", "yesno", "calc", Map.of("kind", "compare", "of", "r"))))));
        Template ct = TechErrorTemplate.normalize(raw);
        Values cv = TechErrorCalc.apply(ct, TechErrorValues.normalize(Map.of("fields", Map.of("a", 5, "b", 1000, "ok", false)), ct), null);
        assertThat(cv.fields()).containsEntry("r", 0.5).containsEntry("ok", true);
        // Oran hesaplanamadıysa (bölen yok) karşılaştırma da boş — eski / girilen değer kalmaz
        Values miss = TechErrorCalc.apply(ct, TechErrorValues.normalize(Map.of("fields", Map.of("a", 5, "ok", true)), ct), null);
        assertThat(miss.fields()).doesNotContainKeys("r", "ok");
    }

    @Test
    @DisplayName("inceleme 2026-10-16: otomatik hesaplanan evet/hayır sorusu 'Hayır ise sorma' hedefi olamaz (katı 400, saklıda bağ düşer)")
    void computedQuestionIsNotASkipTarget() {
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("lang", "tr");
        raw.put("title", "{kanal}");
        raw.put("sections", List.of(Map.of("id", "m", "kind", "metrics", "title", "G", "fields", List.of(
                Map.of("id", "a", "label", "A", "type", "number"),
                Map.of("id", "q", "label", "Artış?", "type", "yesno", "calc", Map.of("kind", "increase", "of", "a")),
                Map.of("id", "d", "label", "Bağlı", "type", "number", "skip_if_no", "q")))));
        assertThatThrownBy(() -> TechErrorTemplate.normalize(raw)).isInstanceOf(FieldValidationException.class);
        Template stored = TechErrorTemplate.fromStored(TechErrorTemplate.JSON.writeValueAsString(raw));
        assertThat(stored.allFields().get(2).skipIfNo()).isNull();
        assertThat(stored.allFields().get(1).calc()).isNotNull();
    }

    @Test
    @DisplayName("varsayılan şablon: her hesaplanan alanın başvuruları şablonda hesaplanmayan sayı alanı (formül kullanılabilir)")
    void defaultsAreUsable() {
        for (String lang : List.of("tr", "en")) {
            Template t = TechErrorTemplate.defaults(lang);
            Map<String, Field> byId = new HashMap<>();
            for (Field f : t.allFields()) byId.put(f.id(), f);
            List<Field> calcs = t.allFields().stream().filter(f -> f.calc() != null).toList();
            // 2026-10-17 (4b): "SLA hedefin üstünde mi?" hedef karşılaştırmasıyla otomatik (Verileri bölümünde, oranlardan önce)
            // 2026-12-25: "Kesinti kaynaklı teknik hata adedi" anomali konularından toplanır (Verileri bölümünde, ilk hesap)
            assertThat(calcs).extracting(Field::id).containsExactly("outage-errors", "sla-above", "error-rate", "error-rate-excl",
                    "unmapped-rate", "quota-rate", "outage-share", "tx-increase", "tx-increase-pct");
            for (Field f : calcs) {
                if (TechErrorCalc.issueSumField(f)) {
                    assertThat(f.type()).as(lang + " " + f.id()).isEqualTo("number");
                    assertThat(f.calc().refs()).as(lang + " " + f.id()).isEmpty();
                    continue;
                }
                if ("compare".equals(f.calc().kind())) {
                    // Karşılaştırma hedefi olan bir yüzde alanına başvurur (hesaplanan olabilir) — "girdi" kuralı ona uygulanmaz
                    Field of = byId.get(f.calc().of());
                    assertThat(of.type()).as(lang + " " + f.id()).isEqualTo("percent");
                    assertThat(TechErrorTemplate.effectiveTarget(of, Map.of())).as(lang + " " + f.id()).isNotNull();
                    continue;
                }
                // Oran, anomali toplamı alanına başvurabilir (zincir istisnası — toplam her şeyden önce hesaplanır)
                assertThat(f.calc().refs()).as(lang + " " + f.id()).allMatch(r -> "ratio".equals(f.calc().kind())
                        ? TechErrorCalc.ratioRef(byId.get(r)) : TechErrorCalc.input(byId.get(r)));
            }
            // Özet cümleleri yeni oranlara bağlı
            String lines = String.join("\n", t.sections().get(0).lines());
            assertThat(lines).contains("{f:unmapped-rate}").contains("{f:quota-rate}");
        }
    }

    @Test
    @DisplayName("2026-10-16: küçük yüzde 2 anlamlı haneyle gösterilir (en çok 6 ondalık) — sahte %0 yok; istemci formatPercent aynı")
    void smallPercentDisplay() {
        assertThat(TechErrorFormat.percent(0.0028, false)).isEqualTo("%0,0028");
        assertThat(TechErrorFormat.percent(0.00004, true)).isEqualTo("0.00004%");
        assertThat(TechErrorFormat.percent(0.0000025, false)).isEqualTo("%0,000003");
        assertThat(TechErrorFormat.percent(0.42, false)).isEqualTo("%0,42");
        assertThat(TechErrorFormat.percent(0, false)).isEqualTo("%0");
        assertThat(TechErrorCalc.roundRate(59 / 4000.0 * 100)).isEqualTo(1.47);
        assertThat(TechErrorCalc.roundRate(0.00405)).isEqualTo(0.0041);
        assertThat(TechErrorCalc.roundRate(1e-7)).isZero();
    }
}
