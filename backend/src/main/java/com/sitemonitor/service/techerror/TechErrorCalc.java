package com.sitemonitor.service.techerror;

import com.sitemonitor.service.techerror.TechErrorTemplate.Calc;
import com.sitemonitor.service.techerror.TechErrorTemplate.Field;
import com.sitemonitor.service.techerror.TechErrorTemplate.Section;
import com.sitemonitor.service.techerror.TechErrorTemplate.Template;
import com.sitemonitor.service.techerror.TechErrorValues.Values;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Otomatik hesaplanan alanlar (2026-10-16, kullanıcı isteği: "yüzdeleri kullanıcı değil sistem hesaplasın; kullanıcı
 * adetleri girer, ilgili yüzdelik alanlar yazarken otomatik dolar"). Formül {@link Calc}'tadır; burada SONUÇ:
 * <ul>
 *   <li>{@code OK} — değer hesaplandı (saklanır, PDF / e-posta / özet / trend onu okur);</li>
 *   <li>{@code MISSING} / {@code ZERO} / {@code NEGATIVE} / {@code EQUAL} / {@code RANGE} — formül kullanılabilir ama bu
 *       ayın rakamlarıyla sonuç yok (girdi boş, bölen 0, düşülen sayı büyük, değişim yok, aralık dışı): alan BOŞ kalır;</li>
 *   <li>{@code MANUAL} / {@code BAD_REF} — formül kullanılamıyor (geçen ayın raporu ya da değeri yok; başvurulan alan
 *       şablonda yok, sayı değil ya da kendisi hesaplanıyor): alan ELLE girilir, girilen değer korunur.</li>
 * </ul>
 * Sunucu kaydederken ({@code saveValues}), şablon yenilenirken ve PDF / e-posta üretilirken uygular; istemci aynı kuralı
 * yazarken gösterir ({@code techErrorModel.calcResult} — doğruluk tablosu {@code TechErrorCalcTest.TABLE}, JS testi
 * Java kaynağından okur). Hesaplanan alanlar başka hesaplanan alana başvuramaz: sıra ve döngü sorunu yok — tek istisna
 * {@code issue_sum} (2026-12-25, kullanıcı isteği: "kesinti kaynaklı teknik hata adedi anormal artış gösteren hatalar
 * üzerinden otomatik beslenmeli"): anomali konularından toplanan sayı alanına oran hesapları başvurabilir; toplam HER
 * ŞEYDEN ÖNCE hesaplanır ({@link #issueSum}), kendisi hiçbir alana başvurmaz.
 */
public final class TechErrorCalc {

    private TechErrorCalc() {}

    public enum Status { OK, MISSING, ZERO, NEGATIVE, EQUAL, RANGE, MANUAL, BAD_REF }

    /** Hesap sonucu: {@code value} yalnız OK'de dolu (oran / değişim: ham yüzde; artış: Boolean); {@code missing} boş girdiler. */
    public record Result(Status status, Object value, List<String> missing) {
        static Result of(Status s) { return new Result(s, null, List.of()); }
    }

    /** Formül girdisi olabilecek alan: şablonda, SAYI türünde, kendisi hesaplanmayan. */
    static boolean input(Field f) {
        return f != null && "number".equals(f.type()) && f.calc() == null;
    }

    /** Alan anomali konularından toplanıyor mu ({@code issue_sum}, 2026-12-25)? */
    public static boolean issueSumField(Field f) {
        return f != null && f.calc() != null && TechErrorTemplate.ISSUE_SUM.equals(f.calc().kind());
    }

    /**
     * ORAN hesabının başvurusu olabilecek alan (2026-12-25): {@link #input} ya da anomali konularından toplanan sayı alanı —
     * zincirin tek istisnası (toplam önce hesaplanır). Değişim / artış / karşılaştırma bunu KULLANMAZ. İstemci aynası:
     * {@code techErrorModel.calcRatioRef}.
     */
    public static boolean ratioRef(Field f) {
        return f != null && "number".equals(f.type()) && (f.calc() == null || issueSumField(f));
    }

    /**
     * Anomali konularından toplam (2026-12-25): kesinti sorusunu ({@code ask_outage}) soran BÜTÜN anomali bölümlerinde
     * "kesinti kaynaklı: Evet" konuların teknik hata adetleri toplanır. Hayır / cevapsız konu sayılmaz; PDF'e girmeyen konu
     * (müşteri etkisi yok + "konuyu rapora alma") SAYILIR — kesinti ondan kaynaklıdır. Sonuç:
     * <ul>
     *   <li>{@code MANUAL} — hiçbir bölüm kesinti sorusunu sormuyor ya da kesinti kaynaklı konu yok: alan elle girilir;</li>
     *   <li>{@code MISSING} — kesinti kaynaklı bir konunun adedi boş ({@code missing} = o konuların kimlikleri): değer
     *       kaldırılır, kısmi toplam YAZILMAZ;</li>
     *   <li>{@code RANGE} — toplam saklama sınırını aşıyor; {@code OK} — toplam (tam sayı).</li>
     * </ul>
     * Birim (kısaltma) taşımaz. İstemci aynası: {@code techErrorModel.issueSumResult} (doğruluk tablosu
     * {@code TechErrorCalcTest.ISSUE_SUM_TABLE}).
     */
    public static Result issueSum(Template t, Map<String, List<TechErrorValues.Issue>> issues) {
        if (t == null) return Result.of(Status.MANUAL);
        boolean asked = false;
        int counted = 0;
        double sum = 0;
        List<String> missing = new ArrayList<>();
        for (Section s : t.sections()) {
            if (!"issues".equals(s.kind()) || !s.opts().askOutage()) continue;
            asked = true;
            List<TechErrorValues.Issue> list = issues == null ? null : issues.get(s.id());
            if (list == null) continue;
            for (TechErrorValues.Issue i : list) {
                if (i == null || !Boolean.TRUE.equals(i.outage())) continue;
                counted++;
                Double e = TechErrorValues.number(i.errors());
                if (e == null) missing.add(i.id());
                else sum += e;
            }
        }
        if (!asked || counted == 0) return Result.of(Status.MANUAL);
        if (!missing.isEmpty()) return new Result(Status.MISSING, null, List.copyOf(missing));
        if (!Double.isFinite(sum) || sum > TechErrorValues.MAX_NUMBER) return Result.of(Status.RANGE);
        return new Result(Status.OK, TechErrorValues.compact(sum), List.of());
    }

    /**
     * Tek alanın sonucu. {@code fields} bu raporun değerleri (muaf alanlar düşmüş), {@code previous} geçen ayın raporunun
     * AYNI kimlik ve türdeki alanları (rapor yoksa null). Hesaplanmayan alan → null.
     */
    public static Result result(Field f, Map<String, Field> byId, Map<String, Object> fields, Map<String, Object> previous) {
        return result(f, byId, fields, previous, Map.of());
    }

    /**
     * {@link #result(Field, Map, Map, Map)} + raporun o aya özel hedefleri ({@code targets}; 2026-10-17, 4b — hedef
     * karşılaştırması okur). {@code fields} karşılaştırmada HESAPLANMIŞ yüzdeyi de içerebilir ({@link #apply} ikinci geçiş).
     */
    public static Result result(Field f, Map<String, Field> byId, Map<String, Object> fields, Map<String, Object> previous,
                                Map<String, Object> targets) {
        Calc c = f == null ? null : f.calc();
        if (c == null) return null;
        // Anomali konularından toplam konuları ister (yalnız {@link #applyDetailed} / {@link #issueSum}); konusuz çağrıda elle
        if (TechErrorTemplate.ISSUE_SUM.equals(c.kind())) return Result.of(Status.MANUAL);
        if ("compare".equals(c.kind())) {
            // Hedef karşılaştırması: başvurulan yüzde alanının etkin hedefi (raporun o aya özel hedefi, yoksa şablonun);
            // yön alanın "daha iyi"si — yüksek iyi → ≥, düşük iyi → ≤ (eşitlik hedef tutturuldu, kullanıcı kararı)
            Field of = byId.get(c.of());
            if (of == null || !"percent".equals(of.type())) return Result.of(Status.BAD_REF);
            Double target = TechErrorTemplate.effectiveTarget(of, targets);
            if (target == null) return Result.of(Status.BAD_REF);
            // Yönsüz ("none") alan hedefle karşılaştırılamaz (kayıt reddeder, saklı okuma hedefi düşürür — saf yol için de)
            String better = TechErrorTemplate.effectiveBetter(of);
            if ("none".equals(better)) return Result.of(Status.BAD_REF);
            Double cur = TechErrorValues.number(fields.get(of.id()));
            if (cur == null) return new Result(Status.MISSING, null, List.of(of.id()));
            boolean lower = "lower".equals(better);
            return new Result(Status.OK, lower ? cur <= target : cur >= target, List.of());
        }
        if ("ratio".equals(c.kind())) {
            List<String> missing = new ArrayList<>(3);
            Double[] v = new Double[3];
            String[] refs = {c.num(), c.minus(), c.den()};
            for (int i = 0; i < refs.length; i++) {
                if (refs[i] == null) continue;
                if (!ratioRef(byId.get(refs[i]))) return Result.of(Status.BAD_REF);
                v[i] = TechErrorValues.number(fields.get(refs[i]));
                if (v[i] == null) missing.add(refs[i]);
            }
            if (!missing.isEmpty()) return new Result(Status.MISSING, null, List.copyOf(missing));
            if (v[2] == 0) return Result.of(Status.ZERO);
            double numerator = v[0] - (v[1] == null ? 0 : v[1]);
            if (numerator < 0) return Result.of(Status.NEGATIVE);
            return ranged(numerator / v[2] * 100);
        }
        // change / increase: geçen ayın aynı alanına göre
        if (!input(byId.get(c.of()))) return Result.of(Status.BAD_REF);
        Double prev = previous == null ? null : TechErrorValues.number(previous.get(c.of()));
        if (prev == null) return Result.of(Status.MANUAL);
        Double cur = TechErrorValues.number(fields.get(c.of()));
        if (cur == null) return new Result(Status.MISSING, null, List.of(c.of()));
        if ("increase".equals(c.kind())) {
            int cmp = Double.compare(cur, prev);
            return cmp == 0 ? Result.of(Status.EQUAL) : new Result(Status.OK, cmp > 0, List.of());
        }
        if (prev == 0) return Result.of(Status.ZERO);
        return ranged(Math.abs(cur - prev) / prev * 100);
    }

    /**
     * Saklanabilir yüzde aralığında mı (TechErrorValues.MAX_PERCENT): dışındaki sonuç okurken düşerdi → boş. Sonuç
     * {@link #roundRate} ile yuvarlanır — istemci {@code roundCalc} ile aynı: ekran, PDF, e-posta ve özet aynı değeri gösterir.
     */
    private static Result ranged(double pct) {
        if (!Double.isFinite(pct) || Math.abs(pct) > TechErrorValues.MAX_PERCENT) return Result.of(Status.RANGE);
        return new Result(Status.OK, roundRate(pct), List.of());
    }

    /**
     * Hesaplanan oranın yuvarlaması (kullanıcı kararı 2026-10-16): virgülden sonra 2 hane, yarım yukarı; sıfırdan büyük ama
     * 0,01'in altındaki oran 2 ANLAMLI haneyle (en çok 6 ondalık — saklama hassasiyeti): 0,0028 · 0,0041 — hata varken
     * sahte %0 yazılmaz. Ondalık GÖSTERİMDEN ({@code BigDecimal.valueOf} = en kısa gösterim): 1,4749999999999999 → 1,47;
     * istemci aynı basamaklardan yuvarlar (eskiden ekranda 1,48, PDF'te 1,47 çıkıyordu — inceleme 2026-10-16).
     */
    static double roundRate(double d) {
        if (d == 0) return 0;
        java.math.BigDecimal b = java.math.BigDecimal.valueOf(d);
        int scale = Math.abs(d) < 0.01 ? smallScale(b) : 2;
        return b.setScale(scale, java.math.RoundingMode.HALF_UP).doubleValue();
    }

    /** 0,01'in altındaki sayının 2 anlamlı hanesi için ondalık sayısı (en çok 6): 0,0028 → 4, 0,00042 → 5. */
    public static int smallScale(java.math.BigDecimal b) {
        return Math.min(6, 2 - (b.precision() - b.scale()));
    }

    /**
     * Bu raporda en az bir oran GERÇEKTEN hesaplandı mı (PDF / e-posta notu "oranları Site Monitor hesapladı" der): muaf
     * olmayan, formülü kullanılabilen ve sonucu çıkan bir oran alanı. Geçen ayı isteyen değişim / artış bakılmaz — elle
     * girilmiş olabilir (ilk rapor). {@code fields} raporun değerleri.
     */
    public static boolean anyRatioComputed(Template t, Map<String, Object> fields) {
        if (t == null || fields == null) return false;
        Map<String, Field> byId = new HashMap<>();
        for (Field f : t.allFields()) byId.put(f.id(), f);
        for (Field f : t.allFields()) {
            if (f.calc() == null || !"ratio".equals(f.calc().kind()) || TechErrorTemplate.exempt(f, fields)) continue;
            Result r = result(f, byId, fields, null);
            if (r != null && r.status() == Status.OK) return true;
        }
        return false;
    }

    /**
     * Şablondaki tüm hesaplanan alanları uygular: OK → hesaplanan değer (virgülden sonra 2 hane), boş sonuç → değer kaldırılır, formül kullanılamıyorsa (MANUAL / BAD_REF) girilen değer kalır. Muaf
     * hesaplanan alan hesaplanmaz (değeri zaten saklanmaz). Sorgu yapmaz; geçen ay {@code previous} ile gelir.
     */
    public static Values apply(Template t, Values v, Map<String, Object> previous) {
        return applyDetailed(t, v, previous).values();
    }

    /**
     * {@link #apply} + alan başına SONUÇ durumu (değer dışa aktarımı okur: {@code computed} = durum {@link Status#OK} — MANUAL /
     * BAD_REF'te girilen değer kalır ve "hesaplandı" denmez). Muaf hesaplanan alanın durumu yoktur. Hesaplanan alan yoksa
     * değerler AYNI nesnedir ve durum haritası boştur (anomali konularının payı değişmedikçe — {@link TechErrorIssueShare}).
     */
    public record Applied(Values values, Map<String, Status> statuses) {
        public Status status(String fieldId) {
            return statuses.get(fieldId);
        }
    }

    public static Applied applyDetailed(Template t, Values v, Map<String, Object> previous) {
        if (t == null || v == null) return new Applied(v, Map.of());
        Map<String, Field> byId = new HashMap<>();
        boolean any = false;
        for (Field f : t.allFields()) {
            byId.put(f.id(), f);
            any |= f.calc() != null;
        }
        // Anomali konularının payı (2026-10-18) hesaplanan alan olmasa da uygulanır — oranlardan SONRA (toplam alanı girdi)
        if (!any) return new Applied(TechErrorIssueShare.apply(t, v), Map.of());
        Map<String, Status> statuses = new HashMap<>();
        Map<String, Object> fields = new LinkedHashMap<>(v.fields());
        Map<String, Object> inputs = v.fields();
        // 0. geçiş (2026-12-25): anomali konularından toplam — her şeyden önce; oran hesapları toplanan değeri girdi okur
        // (MANUAL'de girilen değeri, boş sonuçta değer yok → oran da boş)
        Result sum = null;
        Map<String, Object> summed = null;
        for (Field f : t.allFields()) {
            if (!issueSumField(f)) continue;
            if (summed == null) summed = new LinkedHashMap<>(v.fields());
            if (TechErrorTemplate.exempt(f, v.fields())) {
                fields.remove(f.id());
                summed.remove(f.id());
                continue;
            }
            if (sum == null) sum = issueSum(t, v.issues());
            statuses.put(f.id(), sum.status());
            switch (sum.status()) {
                case OK -> {
                    fields.put(f.id(), sum.value());
                    summed.put(f.id(), sum.value());
                }
                case MANUAL, BAD_REF -> { /* elle girilen değer kalır */ }
                default -> {
                    fields.remove(f.id());
                    summed.remove(f.id());
                }
            }
        }
        if (summed != null) inputs = summed;
        // 1. geçiş: oran / değişim / artış (girdileri yalnız girilen adetler); 2. geçiş: hedef karşılaştırması — hesaplanmış
        // yüzdeyi de görür (2026-10-17, 4b: "teknik hata oranı hedefin altında mı" gibi bir karşılaştırma oranı okur)
        for (int pass = 0; pass < 2; pass++) {
            for (Field f : t.allFields()) {
                if (f.calc() == null || issueSumField(f) || "compare".equals(f.calc().kind()) != (pass == 1)) continue;
                if (TechErrorTemplate.exempt(f, inputs)) {
                    fields.remove(f.id());
                    continue;
                }
                Result r = result(f, byId, pass == 0 ? inputs : fields, previous, v.targets());
                statuses.put(f.id(), r.status());
                switch (r.status()) {
                    case OK -> fields.put(f.id(), r.value() instanceof Double d ? TechErrorValues.compact(d) : r.value());
                    case MANUAL, BAD_REF -> { /* elle girilen değer kalır */ }
                    default -> fields.remove(f.id());
                }
            }
        }
        return new Applied(TechErrorIssueShare.apply(t, v.withFields(fields)), statuses);
    }
}
