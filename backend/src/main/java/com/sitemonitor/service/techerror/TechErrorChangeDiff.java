package com.sitemonitor.service.techerror;

import com.sitemonitor.service.techerror.TechErrorTemplate.Column;
import com.sitemonitor.service.techerror.TechErrorTemplate.Field;
import com.sitemonitor.service.techerror.TechErrorTemplate.Section;
import com.sitemonitor.service.techerror.TechErrorTemplate.TableRow;
import com.sitemonitor.service.techerror.TechErrorTemplate.Template;
import com.sitemonitor.service.techerror.TechErrorValues.Issue;
import com.sitemonitor.service.techerror.TechErrorValues.Values;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Teknik hata raporunun iki değer hâli arasındaki FARK (2026-10-14, değişiklik geçmişi). Saf işlev: şablona göre alan,
 * konu, metin bölümü, yönetici özeti ve tablo hücresi bazında "eski → yeni" satırları üretir. Değerler PDF'teki gibi
 * biçimlenir ({@link TechErrorFormat}, şablonun dili); etiketler yer tutucuları çözülmüş hâlleriyle yazılır — şablon
 * sonradan değişse de geçmiş okunur. Uzun metin düz metne indirilip {@link #PREVIEW} karakterde kesilir (uzunluklar
 * ayrıca yazılır). En çok {@link #MAX_CHANGES} satır; fazlası yalnız sayılır.
 */
public final class TechErrorChangeDiff {

    private TechErrorChangeDiff() {}

    public static final int MAX_CHANGES = 200;
    public static final int PREVIEW = 300;

    /**
     * Tek değişiklik. {@code op}: set (boştan değere) | clear (değerden boşa) | change | add / remove / reorder (konu) | manual
     * (özet elle yazıldı) | auto (özet otomatiğe döndü). {@code before}/{@code after} biçimli metin ya da null (boş).
     *
     * <p>{@code key} (2026-10-16, otomatik kayıt birleştirme): değişen ŞEYİN kalıcı kimliği — alan / konu + parçası / tablo
     * hücresi / bölüm (`f:<alan>`, `i:<bölüm>:<konu>:<parça>`, `t:<bölüm>:<satır>:<sütun>`, `x:<bölüm>`, `s:<bölüm>`);
     * görünen ad değildir (iki "Başlıksız konu" aynı ada sahip). {@code beforeHash}/{@code afterHash}: HAM değerin kısa
     * parmak izi ("0" = boş) — önizleme kayıplıdır (kalın, satır sonu, 4 ondalık), "eski hâline döndü" kararı buna göre.
     * Eski kayıtlarda yoktur: anahtarsız satır asla birleştirilmez ya da düşürülmez. {@code subject}: konu satırlarında
     * konunun o anki adı — birleşmiş "eklendi" satırı son yazılan adı gösterir (ilk otomatik kayıttaki yarım adı değil).
     */
    public record Change(String section, String label, String type, String op, String before, String after,
                         Integer beforeLength, Integer afterLength, String key, String beforeHash, String afterHash,
                         String subject) {

        public Change(String section, String label, String type, String op, String before, String after,
                      Integer beforeLength, Integer afterLength) {
            this(section, label, type, op, before, after, beforeLength, afterLength, null, null, null, null);
        }

        /** Aynı satır, yalnız kalıcı anahtarla (değeri olmayan satır — sıralama: asla "değişmedi" sayılmaz). */
        Change keyOnly(String k) {
            return new Change(section, label, type, op, before, after, beforeLength, afterLength, k, null, null, subject);
        }

        /** Aynı satır, kalıcı anahtar ve ham değer parmak izleriyle. */
        Change keyed(String k, Object rawBefore, Object rawAfter) {
            return new Change(section, label, type, op, before, after, beforeLength, afterLength, k, fp(rawBefore), fp(rawAfter),
                    subject);
        }

        /** Aynı satır, konunun o anki adıyla. */
        Change about(String s) {
            return new Change(section, label, type, op, before, after, beforeLength, afterLength, key, beforeHash, afterHash, s);
        }

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("section", section);
            m.put("label", label);
            m.put("type", type);
            m.put("op", op);
            m.put("before", before);
            m.put("after", after);
            if (beforeLength != null) m.put("before_length", beforeLength);
            if (afterLength != null) m.put("after_length", afterLength);
            if (key != null) m.put("key", key);
            if (beforeHash != null) m.put("bh", beforeHash);
            if (afterHash != null) m.put("ah", afterHash);
            if (subject != null) m.put("subject", subject);
            return m;
        }
    }

    /** Konunun varlığı (ekle / çıkar satırlarının parmak izi "1"); kendi nesnesi — "1" yazılmış bir metinle karışmaz. */
    static final Object PRESENT = new Object();

    /**
     * Ham değerin kısa parmak izi: boş → "0"; sayı {@link #same} gibi değerle (5 ile 5.0 aynı); diğerleri metniyle — SHA-256'nın
     * ilk 16 onaltılık hanesi ("h" önekli). Değer okunamaz, yalnız eşitlik söylenir.
     */
    static String fp(Object v) {
        if (v == null) return "0";
        if (v == PRESENT) return "1";
        String s = v instanceof Number n ? Double.toString(n.doubleValue()) : String.valueOf(v);
        try {
            byte[] d = java.security.MessageDigest.getInstance("SHA-256").digest(s.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder b = new StringBuilder("h");
            for (int i = 0; i < 8; i++) b.append(String.format("%02x", d[i]));
            return b.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            return null;                                   // parmak izi yok → satır asla "değişmedi" sayılmaz
        }
    }

    public record Result(List<Change> changes, int more) {
        public boolean isEmpty() { return changes.isEmpty() && more == 0; }
    }

    public static Result diff(Template t, Values before, Values after, String channel, int year, int month) {
        Collector c = new Collector();
        String lang = t.lang();
        boolean en = "en".equals(lang);
        for (Section s : t.sections()) {
            String section = res(s.title(), channel, year, month, lang);
            switch (s.kind()) {
                case "metrics" -> {
                    for (Field f : s.fields()) {
                        Object b = before.fields().get(f.id()), a = after.fields().get(f.id());
                        // Kısaltma da rapordur (2026-10-18): "4,4G" → "4.400.000.000" görünen bir değişikliktir
                        Integer bu = before.unit(f.id()), au = after.unit(f.id());
                        if (same(b, a) && Objects.equals(bu, au)) continue;
                        String label = res(f.label(), channel, year, month, lang);
                        String key = "f:" + f.id();
                        if ("textarea".equals(f.type()) || "text".equals(f.type())) {
                            c.text(key, section, label, f.type(), str(b), str(a));
                        } else {
                            c.add(new Change(section, label, f.type(), op(b, a),
                                    b == null ? null : TechErrorFormat.value(f, b, lang, bu),
                                    a == null ? null : TechErrorFormat.value(f, a, lang, au), null, null).keyed(key, raw(b, bu), raw(a, au)));
                        }
                    }
                    // Raporun o aya özel hedefi (2026-10-17, 4b): "<alan> — bu ayın hedefi"; şablon hedefine dönüş = kaldırıldı
                    for (Field f : s.fields()) {
                        if (f.target() == null) continue;
                        Object b = before.targets().get(f.id()), a = after.targets().get(f.id());
                        if (same(b, a)) continue;
                        String label = res(f.label(), channel, year, month, lang) + " — " + (en ? "this month's target" : "bu ayın hedefi");
                        c.add(new Change(section, label, "percent", op(b, a),
                                b == null ? null : TechErrorFormat.value(f, b, lang),
                                a == null ? null : TechErrorFormat.value(f, a, lang), null, null).keyed("g:" + f.id(), b, a));
                    }
                    // B2 birim sorusunun onayı (2026-12-25): "<alan> — birim onayı" satırı. Rakam değişip onay düştüyse
                    // satır yazılmaz (rakamın kendi satırı yeter; onay o rakam için verilmişti)
                    for (Field f : s.fields()) {
                        String b = before.scaleOk().get(f.id()), a = after.scaleOk().get(f.id());
                        if (Objects.equals(b, a)) continue;
                        boolean valueSame = same(before.fields().get(f.id()), after.fields().get(f.id()));
                        if (a == null && !valueSame) continue;
                        String label = res(f.label(), channel, year, month, lang) + " — " + (en ? "unit confirmation" : "birim onayı");
                        c.add(new Change(section, label, "text", op(b, a), scaleText(f, b, lang, en), scaleText(f, a, lang, en),
                                null, null).keyed("k:" + f.id(), b, a));
                    }
                }
                case "issues" -> issues(c, s, section, before.issues().get(s.id()), after.issues().get(s.id()), en, lang,
                        channel, year, month, before, after);
                case "text" -> {
                    // Saklı metin yoksa şablonun varsayılan metni GÖRÜNÜR — yer tutucuları çözülmüş hâliyle (düzenleyici ve
                    // PDF gibi); fark görünen metinler arasında (inceleme 2026-10-14: ham {kanal} "önce" diye yazılıyordu)
                    String def = TechErrorTemplate.resolveText(s.text(), channel, year, month, lang);
                    String b = before.texts().containsKey(s.id()) ? before.texts().get(s.id()) : def;
                    String a = after.texts().containsKey(s.id()) ? after.texts().get(s.id()) : def;
                    if (!Objects.equals(nz(b), nz(a))) c.text("x:" + s.id(), section, section, "text", emptyNull(b), emptyNull(a));
                }
                case "summary" -> {
                    String b = before.texts().get(s.id()), a = after.texts().get(s.id());
                    if (Objects.equals(b, a)) continue;
                    String key = "s:" + s.id();
                    if (b == null) c.textOp(key, section, section, "summary", "manual", null, a);
                    else if (a == null) c.textOp(key, section, section, "summary", "auto", b, null);
                    else c.text(key, section, section, "summary", b, a);
                }
                case "table" -> {
                    for (TableRow r : s.rows()) {
                        for (Column col : s.columns()) {
                            Object b = cell(before, s.id(), r.id(), col.id()), a = cell(after, s.id(), r.id(), col.id());
                            Integer bu = before.cellUnit(s.id(), r.id(), col.id()), au = after.cellUnit(s.id(), r.id(), col.id());
                            if (same(b, a) && Objects.equals(bu, au)) continue;
                            String label = res(r.label(), channel, year, month, lang) + " — " + res(col.label(), channel, year, month, lang);
                            c.add(new Change(section, label, "table", op(b, a),
                                    b == null ? null : TechErrorFormat.cell(col, b, lang, bu),
                                    a == null ? null : TechErrorFormat.cell(col, a, lang, au), null, null)
                                    .keyed("t:" + s.id() + ":" + r.id() + ":" + col.id(), raw(b, bu), raw(a, au)));
                        }
                    }
                }
                default -> { /* images: görseller ayrı olaylarla izlenir */ }
            }
        }
        return new Result(c.out, c.more);
    }

    private static void issues(Collector c, Section s, String section, List<Issue> before, List<Issue> after, boolean en,
                               String lang, String channel, int year, int month, Values vb, Values va) {
        Map<String, Issue> b = new LinkedHashMap<>(), a = new LinkedHashMap<>();
        if (before != null) for (Issue i : before) b.put(i.id(), i);
        if (after != null) for (Issue i : after) a.put(i.id(), i);
        String pattern = s.itemTitle();
        // Sıra da rapordur (PDF'teki sıra): ortak konuların sırası değiştiyse tek satır (inceleme 2026-10-14 — yalnız sırası
        // değişen kayıt boş bir olay yazıyordu)
        List<String> commonBefore = new ArrayList<>(), commonAfter = new ArrayList<>();
        for (String id : b.keySet()) if (a.containsKey(id)) commonBefore.add(id);
        for (String id : a.keySet()) if (b.containsKey(id)) commonAfter.add(id);
        String ik = "i:" + s.id() + ":";
        if (!commonBefore.equals(commonAfter)) {
            c.add(new Change(section, section, "issue", "reorder", null, null, null, null).keyOnly(ik + "order"));
        }
        for (Issue i : b.values()) {
            if (a.containsKey(i.id())) continue;
            String gone = res(title(i, pattern, en), channel, year, month, lang);
            c.add(new Change(section, gone, "issue", "remove", gone, null, null, null).keyed(ik + i.id() + ":item", PRESENT, null));
        }
        for (Issue i : a.values()) {
            Issue old = b.get(i.id());
            String name = res(title(i, pattern, en), channel, year, month, lang);
            String k = ik + i.id() + ":";
            c.subject = name;                                    // bu konunun satırları adını taşır
            if (old == null) {
                c.add(new Change(section, name, "issue", "add", null, name, null, null).keyed(k + "item", null, PRESENT));
                continue;
            }
            if (!Objects.equals(nz(old.topic()), nz(i.topic()))) {
                c.add(new Change(section, name + " · " + (en ? "Topic" : "Konu"), "text", op(emptyNull(old.topic()), emptyNull(i.topic())),
                        emptyNull(old.topic()), emptyNull(i.topic()), null, null).keyed(k + "topic", emptyNull(old.topic()), emptyNull(i.topic())));
            }
            // Otomatik başlık konudan üretilir: yalnız elle yazılan başlığın değişimi ayrı satır
            String ot = old.titleAuto() ? null : emptyNull(old.title()), nt = i.titleAuto() ? null : emptyNull(i.title());
            if (!Objects.equals(ot, nt)) {
                c.add(new Change(section, name + " · " + (en ? "Title" : "Başlık"), "text", op(ot, nt), ot, nt, null, null)
                        .keyed(k + "title", ot, nt));
            }
            if (!Objects.equals(nz(old.description()), nz(i.description()))) {
                c.text(k + "desc", section, name + " · " + label(s.descriptionLabel(), en ? "Description" : "Açıklama"), "textarea",
                        emptyNull(old.description()), emptyNull(i.description()));
            }
            Integer cbu = vb.issueUnit(s.id(), i.id(), "customers"), cau = va.issueUnit(s.id(), i.id(), "customers");
            if (!same(old.customers(), i.customers()) || !Objects.equals(cbu, cau)) {
                c.add(new Change(section, name + " · " + label(s.customersLabel(), en ? "Affected customers" : "Etkilenen müşteri"),
                        "number", op(old.customers(), i.customers()), num(old.customers(), lang, cbu), num(i.customers(), lang, cau), null, null)
                        .keyed(k + "customers", raw(old.customers(), cbu), raw(i.customers(), cau)));
            }
            Integer ebu = vb.issueUnit(s.id(), i.id(), "errors"), eau = va.issueUnit(s.id(), i.id(), "errors");
            if (!same(old.errors(), i.errors()) || !Objects.equals(ebu, eau)) {
                c.add(new Change(section, name + " · " + label(s.errorsLabel(), en ? "Errors" : "Hata adedi"),
                        "number", op(old.errors(), i.errors()), num(old.errors(), lang, ebu), num(i.errors(), lang, eau), null, null)
                        .keyed(k + "errors", raw(old.errors(), ebu), raw(i.errors(), eau)));
            }
            anomalyRows(c, s, section, name, k, old, i, en, channel, year, month, lang);
        }
        c.subject = null;
    }

    /**
     * Anomali cevaplarının satırları (2026-10-18): tarih ("12 Eylül 2026"), saat aralığı ("14:00–15:30" — başlangıç, bitiş ve
     * "ertesi gün" TEK satır), kesinti (Evet / Hayır), Kesinti ID, müşteri etkisi, görsel açıklamaları. Etiketler şablonun
     * (çözülmüş) soru adlarıdır. Pay ({@code share}) türetilir — hata adedinin ya da toplamın satırı söyler, ayrıca yazılmaz.
     */
    private static void anomalyRows(Collector c, Section s, String section, String name, String k, Issue old, Issue i, boolean en,
                                    String channel, int year, int month, String lang) {
        var o = s.opts();
        if (!Objects.equals(old.date(), i.date())) {
            String b = TechErrorIssueText.day(old.date(), en), a = TechErrorIssueText.day(i.date(), en);
            c.add(new Change(section, name + " · " + (en ? "Date" : "Tarih"), "text", op(b, a), b, a, null, null)
                    .keyed(k + "date", old.date(), i.date()));
        }
        String br = TechErrorIssueText.range(old, en), ar = TechErrorIssueText.range(i, en);
        if (!Objects.equals(br, ar)) {
            c.add(new Change(section, name + " · " + (en ? "Time range" : "Saat aralığı"), "text", op(br, ar), br, ar, null, null)
                    .keyed(k + "time", br, ar));
        }
        if (!Objects.equals(old.outage(), i.outage())) {
            String lbl = label(res(o.outageLabel(), channel, year, month, lang), en ? "Caused by an outage?" : "Kesinti kaynaklı mı?");
            c.add(new Change(section, name + " · " + lbl, "yesno", op(old.outage(), i.outage()), yn(old.outage(), en), yn(i.outage(), en),
                    null, null).keyed(k + "outage", old.outage(), i.outage()));
        }
        if (!Objects.equals(old.outageId(), i.outageId())) {
            String lbl = label(res(o.outageIdLabel(), channel, year, month, lang), en ? "Outage ID" : "Kesinti ID");
            c.add(new Change(section, name + " · " + lbl, "text", op(old.outageId(), i.outageId()), old.outageId(), i.outageId(), null, null)
                    .keyed(k + "outage_id", old.outageId(), i.outageId()));
        }
        if (!Objects.equals(old.impact(), i.impact())) {
            String lbl = label(res(o.impactLabel(), channel, year, month, lang), en ? "Was there customer impact?" : "Müşteri etkisi var mı?");
            c.add(new Change(section, name + " · " + lbl, "yesno", op(old.impact(), i.impact()), yn(old.impact(), en), yn(i.impact(), en),
                    null, null).keyed(k + "impact", old.impact(), i.impact()));
        }
        for (int n = 1; n <= TechErrorTemplate.MAX_ISSUE_IMAGES; n++) {
            String b = old.caption(n), a = i.caption(n);
            if (Objects.equals(b, a)) continue;
            c.add(new Change(section, name + " · " + (en ? "Image " + n + " caption" : "Görsel " + n + " açıklaması"), "text", op(b, a), b, a,
                    null, null).keyed(k + "caption" + n, b, a));
        }
    }

    private static String yn(Boolean b, boolean en) {
        return b == null ? null : TechErrorFormat.yesNo(b, en);
    }

    /** Değişiklik toplayıcı: sınır aşılınca yalnız sayar. */
    private static final class Collector {
        final List<Change> out = new ArrayList<>();
        int more;
        String subject;                                          // konu satırları eklenirken o konunun adı

        void add(Change ch) {
            if (out.size() < MAX_CHANGES) out.add(subject == null ? ch : ch.about(subject));
            else more++;
        }

        void text(String key, String section, String label, String type, String b, String a) {
            textOp(key, section, label, type, op(b, a), b, a);
        }

        void textOp(String key, String section, String label, String type, String op, String b, String a) {
            add(new Change(section, label, type, op, preview(b), preview(a), cutLength(b), cutLength(a)).keyed(key, b, a));
        }
    }

    /** Uzun metnin okunur kısa hâli: işaretleme düşer (madde "- " kalır), satırlar boşlukla birleşir, PREVIEW'da kesilir. */
    static String preview(String s) {
        if (s == null) return null;
        String plain = plainOf(s);
        if (plain.length() <= PREVIEW) return plain;
        // Vekil çifti ortadan bölünmez (yalnız yüksek yarı yazılırsa "?" olur — capResolved ile aynı kural)
        int end = Character.isHighSurrogate(plain.charAt(PREVIEW - 1)) ? PREVIEW - 1 : PREVIEW;
        return plain.substring(0, end).stripTrailing() + "…";
    }

    /** Önizleme kesildiyse okunan metnin TAM uzunluğu, kesilmediyse null (işaretleme sayılmaz — "kısaltıldı" sanılmasın). */
    static Integer cutLength(String s) {
        if (s == null) return null;
        String plain = plainOf(s);
        return plain.length() > PREVIEW ? plain.length() : null;
    }

    private static String plainOf(String s) {
        return TechErrorRichText.plain(s).replace('\n', ' ').replaceAll(" {2,}", " ").strip();
    }

    private static String title(Issue i, String pattern, boolean en) {
        String t = i.displayTitle(pattern);
        return t == null || t.isBlank() ? (en ? "Untitled topic" : "Başlıksız konu") : t;
    }

    private static String label(String raw, String fallback) {
        return raw == null || raw.isBlank() ? fallback : raw;
    }

    private static Object cell(Values v, String sid, String row, String col) {
        Map<String, Map<String, Object>> t = v.tables().get(sid);
        if (t == null) return null;
        Map<String, Object> r = t.get(row);
        return r == null ? null : r.get(col);
    }

    private static String op(Object b, Object a) {
        return b == null ? "set" : a == null ? "clear" : "change";
    }

    /** Birim onayının görünen metni: "Onaylandı: geçen ay X, bu ay Y" (yoksa {@code null}). */
    private static String scaleText(Field f, String v, String lang, boolean en) {
        if (v == null) return null;
        Double cur = TechErrorScaleCheck.part(v, 0), prev = TechErrorScaleCheck.part(v, 1);
        if (cur == null || prev == null) return en ? "Confirmed" : "Onaylandı";
        String c = TechErrorFormat.value(f, cur, lang), p = TechErrorFormat.value(f, prev, lang);
        return en ? "Confirmed: last month " + p + ", this month " + c : "Onaylandı: geçen ay " + p + ", bu ay " + c;
    }

    /** Sayılar değerle karşılaştırılır (5 ile 5.0 aynı); diğerleri eşitlikle. */
    static boolean same(Object a, Object b) {
        if (a == null || b == null) return a == b;
        if (a instanceof Number x && b instanceof Number y) return Double.compare(x.doubleValue(), y.doubleValue()) == 0;
        return a.equals(b);
    }

    private static String num(Number n, String lang, Integer unit) {
        return n == null ? null : TechErrorFormat.count(n, lang, unit);
    }

    /**
     * Parmak izine giren ham değer: kısaltmasız sayı OLDUĞU GİBİ (eski olayların izleri değişmez); kısaltmalı sayı
     * "değer@üs" metni — 4,4G ile 4.400.000.000 farklı izdir, otomatik kayıt birleştirmesi "eski hâline döndü" sanmaz.
     */
    static Object raw(Object v, Integer unit) {
        if (v == null || unit == null || !(v instanceof Number n)) return v;
        return Double.toString(n.doubleValue()) + "@" + unit;
    }

    private static String res(String s, String channel, int year, int month, String lang) {
        return TechErrorTemplate.resolve(s == null ? "" : s, channel, year, month, lang);
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    private static String emptyNull(String s) {
        return s == null || s.isEmpty() ? null : s;
    }
}
