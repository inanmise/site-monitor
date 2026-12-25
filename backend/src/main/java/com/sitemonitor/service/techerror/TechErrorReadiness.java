package com.sitemonitor.service.techerror;

import com.sitemonitor.service.techerror.TechErrorTemplate.Field;
import com.sitemonitor.service.techerror.TechErrorTemplate.Section;
import com.sitemonitor.service.techerror.TechErrorTemplate.Slot;
import com.sitemonitor.service.techerror.TechErrorTemplate.Template;
import com.sitemonitor.service.techerror.TechErrorValues.Issue;
import com.sitemonitor.service.techerror.TechErrorValues.Values;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Kanal teknik hata raporunun DOLULUK ölçüsü (2026-12-25, UX paketi A — "Kanal listesinde hazırlık yüzdesi"): kullanıcının
 * doldurması gereken şeylerin kaçı dolu. Saf — sorgu yok, saat yok. İstemcideki ikizi
 * {@code frontend/src/components/techerror/progress/progressModel.js}; ikisi TEK doğruluk tablosunu paylaşır
 * ({@code TechErrorReadinessTest.PROGRESS_TABLE}, JS testi Java kaynağından okur).
 *
 * <p>Sayılanlar:
 * <ul>
 *   <li><b>Rakam alanları</b> — {@code metrics} bölümlerinin (özet kartına gömülenler dahil) {@code number} / {@code percent} /
 *       {@code yesno} alanları; muaf alan ("Hayır ise sorma") sayılmaz; OTOMATİK hesaplanan alan (formülü kullanılabilir:
 *       durumu {@code MANUAL} / {@code BAD_REF} DIŞINDA) sayılmaz — onu kullanıcı doldurmaz; {@code MANUAL} / {@code BAD_REF}
 *       alan elle girilir, sayılır. Formülü DÜZELTİLEBİLİR bir nedenle sonuç vermeyen alan ({@link #fixable}: bölen 0 ama
 *       hata var, negatif, aralık dışı, adedi boş kesinti konusu) hazırlık listesindeki gibi BOŞ sayılır (toplama girer, dolu
 *       değildir) — yüzde 100 ile "N boş alan" asla birlikte görünmez. Dolu = değer var (boş metin dolu değildir).</li>
 *   <li><b>Görsel yuvaları</b> — {@code images} bölümlerinin yuvaları; dolu = o yuvada görsel var. Konu görselleri isteğe
 *       bağlıdır, sayılmaz.</li>
 *   <li><b>Konuların zorunlu cevapları</b> — "Kesinti kaynaklı mı?" Evet ise Kesinti ID (1); geçerli bir saat girilmişse
 *       başlangıç + bitiş (2) ve ikisi de varsa tarih (1). Saklı raporda yarım aralık olamaz (katı kayıt reddeder, hoşgörülü
 *       okuma düşürür); düzenleyicinin taslağı yarım aralığı sayar — paylaşılan tablo yarım aralık içermez.</li>
 * </ul>
 * Hazırlık (uyarılar, alıcılar) bu ölçünün parçası DEĞİLDİR: yüzde 100 "boş alan yok" demektir, "rapor hazır" değil.
 */
public final class TechErrorReadiness {

    /** Sayılan rakam alanı türleri (istemcide {@code READY_FIGURE_TYPES}). */
    public static final Set<String> FIGURE_TYPES = Set.of("number", "percent", "yesno");

    private TechErrorReadiness() { }

    /** Doluluk: {@code filled} / {@code total}. {@code total} 0 ise yüzde yoktur. */
    public record Progress(int filled, int total) {
        /** Aşağı yuvarlanmış yüzde (99,6 → 99; 100 yalnız hepsi doluyken); toplam 0 → null. */
        public Integer percent() {
            return total <= 0 ? null : (int) Math.floor(filled * 100.0 / total);
        }

        public Map<String, Object> asMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("filled", filled);
            m.put("total", total);
            return m;
        }
    }

    /**
     * @param previous  geçen ayın aynı kimlik + aynı türdeki rakam alanları (değişim / artış formülleri için;
     *                  {@link TechErrorReportService#sameTypeFields}); yoksa null
     * @param imageSlots raporda görseli olan yuva kimlikleri; null = görseller okunmadı → ölçü bilinmez (null döner)
     * @return ölçü; şablon yoksa ya da görseller bilinmiyorsa null
     */
    public static Progress progress(Template t, Values v, Map<String, Object> previous, Set<String> imageSlots) {
        if (t == null || imageSlots == null) return null;
        Values vals = v == null ? Values.empty() : v;
        Map<String, Object> fields = vals.fields() == null ? Map.of() : vals.fields();
        Map<String, TechErrorCalc.Status> statuses = TechErrorCalc.applyDetailed(t, vals, previous).statuses();
        int filled = 0;
        int total = 0;
        for (Section s : t.sections()) {
            if (s == null || s.kind() == null) continue;
            switch (s.kind()) {
                case "metrics" -> {
                    for (Field f : s.fields() == null ? List.<Field>of() : s.fields()) {
                        if (f == null || !FIGURE_TYPES.contains(f.type())) continue;
                        if (TechErrorTemplate.exempt(f, fields)) continue;
                        if (f.calc() != null) {
                            TechErrorCalc.Status st = statuses.get(f.id());
                            // Düzeltilebilir sonuçsuzluk (girdi yanlış): hazırlık listesindeki gibi BOŞ sayılır, asla dolu değil
                            if (fixable(f, st, fields)) {
                                total++;
                                continue;
                            }
                            if (computed(st)) continue;
                        }
                        total++;
                        if (!blank(fields.get(f.id()))) filled++;
                    }
                }
                case "images" -> {
                    for (Slot sl : s.slots() == null ? List.<Slot>of() : s.slots()) {
                        if (sl == null) continue;
                        total++;
                        if (imageSlots.contains(sl.id())) filled++;
                    }
                }
                case "issues" -> {
                    TechErrorTemplate.IssueOptions o = s.opts();
                    List<Issue> list = vals.issues() == null ? null : vals.issues().get(s.id());
                    if (list == null) continue;
                    for (Issue i : list) {
                        if (i == null) continue;
                        if (o.askOutage() && Boolean.TRUE.equals(i.outage())) {
                            total++;
                            if (i.outageId() != null && !i.outageId().isBlank()) filled++;
                        }
                        if (o.askTime()) {
                            boolean a = i.start() != null;
                            boolean b = i.end() != null;
                            if (a || b) {
                                total += 2;
                                filled += (a ? 1 : 0) + (b ? 1 : 0);
                            }
                            if (a && b) {
                                total++;
                                if (i.date() != null && !i.date().isBlank()) filled++;
                            }
                        }
                    }
                }
                default -> { }
            }
        }
        return new Progress(filled, total);
    }

    /**
     * Hesaplanan alanın formülü kullanılabiliyor mu (değeri sistem yazar)? Durumu yoksa (hesap haritasında yok) ya da
     * {@code MANUAL} / {@code BAD_REF} ise alan elle girilir. İstemcide {@code res && !CALC_MANUAL.has(res.status)}.
     */
    static boolean computed(TechErrorCalc.Status st) {
        return st != null && st != TechErrorCalc.Status.MANUAL && st != TechErrorCalc.Status.BAD_REF;
    }

    /**
     * Hesaplanan alanın sonuçsuzluğu "düzeltilecek bir girdi" mi (istemcide {@code readinessModel.fixableCalc}, aynı kural):
     * anomali konularından toplamın {@code MISSING}'i (kesinti kaynaklı bir konunun adedi boş); {@code NEGATIVE} /
     * {@code RANGE}; {@code ZERO} yalnız oranda ve pay (num − minus) sıfırdan farklıyken (bölen 0 ama hata var). 0 ÷ 0 ile
     * değişim / artışın {@code ZERO}'su doğru girdinin sonucudur. Girdiler kullanıcının girdiği değerlerdir.
     */
    static boolean fixable(Field f, TechErrorCalc.Status st, Map<String, Object> fields) {
        if (st == null || f == null || f.calc() == null) return false;
        if (st == TechErrorCalc.Status.MISSING) return TechErrorCalc.issueSumField(f);
        if (st == TechErrorCalc.Status.NEGATIVE || st == TechErrorCalc.Status.RANGE) return true;
        if (st != TechErrorCalc.Status.ZERO || !"ratio".equals(f.calc().kind())) return false;
        Double num = f.calc().num() == null ? null : TechErrorValues.number(fields.get(f.calc().num()));
        if (num == null) return false;
        Double minus = f.calc().minus() == null ? null : TechErrorValues.number(fields.get(f.calc().minus()));
        return num - (minus == null ? 0d : minus) != 0d;
    }

    static boolean blank(Object v) {
        return v == null || (v instanceof String s && s.isBlank());
    }
}
