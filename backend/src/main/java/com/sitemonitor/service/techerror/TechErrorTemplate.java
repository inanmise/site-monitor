package com.sitemonitor.service.techerror;

import com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException;
import com.sitemonitor.util.Msg;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Kanal teknik hata raporu ŞABLONU (2026-10-13, kullanıcı isteği: "her ekip kendi teknik hata raporunun şablonunu
 * kendisi oluşturabilmeli; X kanalı şablonunu aç dediğinde onu açmalı"). Şablon kanal başınadır ve sıralı BÖLÜMLERDEN
 * oluşur:
 * <ul>
 *   <li>{@code metrics} — gösterge alanları (sayı, yüzde, evet-hayır, kısa metin, uzun metin); {@code host} ile bir
 *       yönetici özetinin kartına GÖMÜLEBİLİR (2026-10-17, {@link Section});</li>
 *   <li>{@code issues} — tekrarlanan anomali başlıkları ("{konu}: Hata Artışı", açıklama, etkilenen müşteri, hata
 *       adedi);</li>
 *   <li>{@code text} — serbest metin (varsayılan metin şablonda, düzenlemesi raporda);</li>
 *   <li>{@code images} — grafik yuvaları; {@code half} iki kolonlu ızgarada bir kolon, {@code full} iki kolon genişliği;</li>
 *   <li>{@code summary} — YÖNETİCİ ÖZETİ (2026-10-14): cümle kalıpları; {@code {f:<alan>}} girilen değerle dolar,
 *       {@code {f:<evet/hayır alanı>?evet metni|hayır metni}} cevaba göre seçer. Değeri boş ya da muaf bir alana
 *       dayanan cümle kendiliğinden düşer ({@link TechErrorSummary}); rapor metni elle de düzenleyebilir;</li>
 *   <li>{@code table} — sütunları (sayı / yüzde / metin) ve satırları (grup başlığı ya da satır) şablonda tanımlı
 *       tablo; değerler raporda girilir. Varsayılan şablonda kullanılmaz (SLA tablosu ekran görüntüsüdür).</li>
 * </ul>
 * Gösterge alanı OTOMATİK hesaplanabilir ({@link Calc}, 2026-10-16): oran = adet ÷ adet × 100, önceki aya göre değişim ve
 * artış — kullanıcı adetleri girer, sistem oranı doldurur ({@link TechErrorCalc}).
 * Başlıklarda {@code {kanal}} / {@code {ay}} / {@code {yil}} (EN: {@code {channel}} / {@code {month}} / {@code {year}})
 * raporun kanalı ve dönemiyle dolar. Alan ve yuva kimlikleri KALICIDIR: ad değişse de geçmiş raporların değerleri kaybolmaz.
 *
 * <p>İstemciden gelen şablon {@link #normalize(Object)} ile KATI doğrulanır (alan hatası → 400 {@code VALIDATION_FAILED});
 * saklı şablon {@link #fromStored(String)} ile HOŞGÖRÜLÜ okunur (kural sonradan sıkılaşsa da eski kayıt açılır). Bütün
 * döngüler girdi boyutuyla sınırlıdır (bölüm ≤ 20, alan ≤ 30, yuva ≤ 40, JSON ≤ 64 KB).
 */
public final class TechErrorTemplate {

    private TechErrorTemplate() {}

    public static final int MAX_JSON_CHARS = 64 * 1024;
    public static final int MAX_SECTIONS = 20;
    public static final int MAX_FIELDS = 30;
    public static final int MAX_SLOTS = 40;
    public static final int MAX_TITLE = 200;
    public static final int MAX_LABEL = 200;
    public static final int MAX_HINT = 300;
    public static final int MAX_ISSUE_LABEL = 120;
    public static final int MAX_SECTION_TEXT = 10_000;
    /**
     * Yer tutucu çözümünün üst sınırı (inceleme 2026-10-13): 200 karakterlik bir başlık kalıbı {@code {kanal}}'ı onlarca
     * kez tekrarlayıp binlerce karaktere büyüyebiliyordu (PDF kırpması karakter başına ölçer). Başlık / etiket 300,
     * metin bölümü 12 000 karakterde kesilir ("…"). İstemci aynı sınırı uygular ({@code techErrorModel.js}).
     */
    public static final int MAX_RESOLVED = 300;
    public static final int MAX_RESOLVED_TEXT = 12_000;
    public static final int MAX_SUMMARY_LINES = 20;
    public static final int MAX_SUMMARY_LINE = 500;
    public static final int MAX_COLUMNS = 10;
    public static final int MAX_ROWS = 40;
    public static final int MAX_COLUMN_LABEL = 120;

    public static final List<String> KINDS = List.of("metrics", "issues", "text", "images", "summary", "table", "trend");
    /** Otomatik trend bölümünde en çok bu kadar alan (her alan bir grafik; 2026-10-15, Faz C). */
    public static final int MAX_TREND_SERIES = 8;
    public static final List<String> COLUMN_TYPES = List.of("number", "percent", "text");
    public static final List<String> FIELD_TYPES = List.of("number", "percent", "yesno", "text", "textarea");
    public static final List<String> WIDTHS = List.of("half", "full");
    /**
     * Otomatik hesap türleri (2026-10-16): {@code ratio} / {@code change} yüzde alanında, {@code increase} evet/hayır alanında;
     * {@code compare} (2026-10-17, 4b) evet/hayır alanında — hedefi olan bir yüzde alanı hedefi tutturdu mu;
     * {@code issue_sum} (2026-12-25) sayı alanında — anomali konularından kesinti kaynaklı olanların teknik hata adetleri
     * toplamı (başvurusu yok). Adlar KALICI.
     */
    public static final List<String> CALC_KINDS = List.of("ratio", "change", "increase", "compare", "issue_sum");
    /** Anomali konularından toplam hesabının adı (2026-12-25, kalıcı). */
    public static final String ISSUE_SUM = "issue_sum";
    /** "Daha iyi" yönü (2026-10-17, 4b): {@code lower} düşük iyi (hata oranı), {@code higher} yüksek iyi (SLA), {@code none} yönsüz (adet). */
    public static final List<String> BETTER = List.of("lower", "higher", "none");
    /** Yönetici özetinin başındaki renkli kutucuk şeridinde en çok bu kadar alan (kullanıcı kararı 2026-10-17: 4–6). */
    public static final int MAX_TILES = 6;
    public static final List<String> LANGS = List.of("tr", "en");
    /**
     * Müşteri etkisi YOKSA ne gösterilir (2026-10-18, anomali konuları): {@code hide_count} müşteri sayısı sorulmaz /
     * basılmaz, konu kalır ("Müşteri etkisi yok"); {@code hide_topic} konu PDF'e ve e-postaya hiç girmez.
     */
    public static final List<String> NO_IMPACT_DISPLAY = List.of("hide_count", "hide_topic");
    /** Anomali konusu başına en çok bu kadar görsel (tam genişlik, isteğe bağlı açıklama). */
    public static final int MAX_ISSUE_IMAGES = 2;
    /** Konu görselinin yuva kimliği öneki: {@code iss:<bölüm>:<konu>:<1|2>}. */
    public static final String ISSUE_SLOT_PREFIX = "iss:";

    static final Pattern ID = Pattern.compile("[a-z0-9][a-z0-9_-]{0,39}");
    static final ObjectMapper JSON = new ObjectMapper();

    /**
     * Gösterge alanı. {@code skipIfNo} (2026-10-14, kullanıcı isteği: "kesinti yok işareti koyarsa bu alan muaf olsun"):
     * şablondaki bir evet/hayır sorusunun kimliği — o soru "Hayır" işaretlenirse alan MUAF olur: formda sorulmaz,
     * değeri saklanmaz, PDF'e ve e-postaya girmez. Soru boşsa ya da "Evet" ise alan istenir. Zincir yok: bağlanılan
     * soru kendisi başka bir soruya bağlı olamaz.
     */
    public record Field(String id, String label, String type, String hint, String skipIfNo, Calc calc, Double target, String better) {
        public Field(String id, String label, String type, String hint) {
            this(id, label, type, hint, null, null, null, null);
        }

        public Field(String id, String label, String type, String hint, String skipIfNo) {
            this(id, label, type, hint, skipIfNo, null, null, null);
        }

        public Field(String id, String label, String type, String hint, String skipIfNo, Calc calc) {
            this(id, label, type, hint, skipIfNo, calc, null, null);
        }

        public Field withCalc(Calc c) {
            return new Field(id, label, type, hint, skipIfNo, c, target, better);
        }

        public Field withHint(String h) {
            return new Field(id, label, type, h, skipIfNo, calc, target, better);
        }

        /**
         * Hedef (yalnız yüzde alanı, 0–100; 2026-10-17, 4b — "şablonda SLA hedef değeri") ve "daha iyi" yönü
         * ({@link #BETTER}; hedefi olan alanda zorunlu). Rapor, hedefi o ay için değiştirebilir ({@code Values.targets}).
         */
        public Field withTarget(Double t, String b) {
            return new Field(id, label, type, hint, skipIfNo, calc, t, b);
        }
    }

    /**
     * Alanın etkin hedefi: raporun o aya özel hedefi, yoksa şablondaki; yüzde alanı değilse ya da ŞABLONDA hedefi yoksa
     * {@code null} — rapor hedefi yalnız şablon hedefli alanda geçer (TechErrorValues de yalnız onu saklar; inceleme
     * 2026-10-17: yedekten dönen bayat bir rapor hedefi ekranda PDF'te olmayan bir hedef gösteriyordu).
     */
    public static Double effectiveTarget(Field f, Map<String, Object> targets) {
        if (f == null || !"percent".equals(f.type()) || f.target() == null) return null;
        Double d = targets == null ? null : TechErrorValues.number(targets.get(f.id()));
        return d != null ? d : f.target();
    }

    /** Alanın etkin "daha iyi" yönü: açıkça yazılmışsa o; yoksa yüzde → {@code lower}, sayı → {@code none}, diğer → {@code none}. */
    public static String effectiveBetter(Field f) {
        if (f == null) return "none";
        if (f.better() != null) return f.better();
        return "percent".equals(f.type()) ? "lower" : "none";
    }

    /**
     * Alanın OTOMATİK hesabı (2026-10-16, kullanıcı isteği: "yüzdeleri kullanıcı değil sistem hesaplasın; üstte adetler,
     * altta oranlar"):
     * <ul>
     *   <li>{@code ratio} (yüzde alanı) — ({@code num} − {@code minus}) ÷ {@code den} × 100; {@code minus} isteğe bağlı;</li>
     *   <li>{@code change} (yüzde alanı) — bu ayın {@code of} değerinin GEÇEN AYIN raporundaki değerine göre değişimi,
     *       işaretsiz (yönü {@code increase} alanı söyler);</li>
     *   <li>{@code increase} (evet/hayır alanı) — bu ayın {@code of} değeri geçen aydan büyük mü;</li>
     *   <li>{@code issue_sum} (sayı alanı, 2026-12-25) — kesinti sorusunu soran BÜTÜN anomali bölümlerinde "kesinti
     *       kaynaklı: Evet" konuların teknik hata adetleri toplamı; başvurusu yoktur. Oran hesapları böyle bir alana
     *       başvurabilir (zincirin tek istisnası — toplam önce hesaplanır).</li>
     * </ul>
     * Başvurular ({@code num} / {@code minus} / {@code den} / {@code of}) aynı şablonun hesaplanmayan SAYI alanlarıdır.
     * Kayıtta türüne göre REDDEDİLMEZ (alan silmek / türünü değiştirmek kilitlenmesin — özet ve trend ile aynı kural):
     * formül kullanılamazsa alan elle girilir ve şablon düzenleyici uyarır. Hesap {@link TechErrorCalc}'tadır.
     */
    public record Calc(String kind, String num, String minus, String den, String of) {
        public static Calc ratio(String num, String minus, String den) { return new Calc("ratio", num, minus, den, null); }

        public static Calc change(String of) { return new Calc("change", null, null, null, of); }

        public static Calc increase(String of) { return new Calc("increase", null, null, null, of); }

        /**
         * Hedef karşılaştırması (2026-10-17, 4b; evet/hayır alanı): {@code of} hedefi olan bir YÜZDE alanı (hesaplanan da
         * olabilir — oranlar önce, karşılaştırma sonra hesaplanır); yön alanın "daha iyi"sinden: yüksek iyi → değer ≥ hedef,
         * düşük iyi → değer ≤ hedef (eşitlik hedef tutturuldu — kullanıcı kararı).
         */
        public static Calc compare(String of) { return new Calc("compare", null, null, null, of); }

        /** Anomali konularından kesinti kaynaklı teknik hata toplamı (2026-12-25; sayı alanı, başvurusuz). */
        public static Calc issueSum() { return new Calc(ISSUE_SUM, null, null, null, null); }

        /** Formülün başvurduğu alan kimlikleri (sırayla, boşlar atlanır). */
        public List<String> refs() {
            List<String> out = new ArrayList<>(3);
            for (String r : "ratio".equals(kind) ? new String[] {num, minus, den} : new String[] {of}) if (r != null) out.add(r);
            return out;
        }
    }

    /** Alan bu değerlerle muaf mı (bağlı olduğu evet/hayır sorusu açıkça "Hayır")? */
    public static boolean exempt(Field f, Map<String, Object> values) {
        return f != null && f.skipIfNo() != null && values != null && Boolean.FALSE.equals(values.get(f.skipIfNo()));
    }

    public record Slot(String id, String label, String width) { }

    /**
     * ANOMALİ bölümünün soruları (2026-10-18, kullanıcı isteği: "her konu için başlık, NE ZAMAN (gün + saat aralığı), kaç
     * teknik hata, tüm teknik hatalar içindeki payı otomatik, kesinti kaynaklı mı (Evet ise Kesinti ID zorunlu), müşteri etkisi
     * var mı — yoksa müşteri etkisi gösterilmesin, isteğe bağlı görseller; rapor metinleri bunlara göre üretilsin"):
     * <ul>
     *   <li>{@code askTime} — tarih (raporun ayı içinde) + başlangıç / bitiş saati ({@code timeLabel} grup adı);</li>
     *   <li>{@code askOutage} — "Kesinti kaynaklı mı?" ({@code outageLabel}); Evet ise {@code outageIdLabel} zorunlu;</li>
     *   <li>{@code askImpact} — "Müşteri etkisi var mı?" ({@code impactLabel}); müşteri sayısı yalnız Evet'te sorulur;
     *       {@code noImpactDisplay} Hayır'da ne gösterileceği ({@link #NO_IMPACT_DISPLAY});</li>
     *   <li>{@code allowImages} — konu başına en çok {@link #MAX_ISSUE_IMAGES} görsel;</li>
     *   <li>{@code ratioOf} — "tüm teknik hatalar" olarak kullanılan SAYI alanının kimliği: konunun hata adedinin payı otomatik
     *       hesaplanır ({@link TechErrorIssueShare}); başvuru kayıtta türüne göre reddedilmez (özet / trend kuralı — düzenleyici
     *       uyarır).</li>
     * </ul>
     * Hiçbiri açık değilse ({@link #legacy}) bölüm 2026-10-18 öncesi gibidir: müşteri sayısı her zaman sorulur, PDF / e-posta
     * eski sayaç satırını basar (bayt bayt). Hiç ayarlanmamış bölümde ({@code Section.options == null}) şablon JSON'una anahtar
     * yazılmaz — eski şablonun JSON'u aynı kalır; ayarlanmış bölümde ("hepsi kapalı" dahil) dört aç / kapa anahtarı yazılır.
     */
    public record IssueOptions(boolean askTime, String timeLabel, boolean askOutage, String outageLabel, String outageIdLabel,
                               boolean askImpact, String impactLabel, String noImpactDisplay, boolean allowImages, String ratioOf) {
        public static final IssueOptions NONE = new IssueOptions(false, null, false, null, null, false, null, null, false, null);

        /** Yeni sorulardan hiçbiri açık değil: eski düzen (sayaç satırı, müşteri her zaman sorulur). */
        public boolean legacy() {
            return !askTime && !askOutage && !askImpact && !allowImages && ratioOf == null;
        }

        /** Müşteri etkisi olmayan konu rapora (PDF / e-posta) hiç girmez. */
        public boolean hideTopic() {
            return askImpact && "hide_topic".equals(noImpactDisplay);
        }

        /** Varsayılan anomali soruları — hepsi açık, pay "Ay içindeki teknik hata adedi"ne göre (şablon dili). */
        public static IssueOptions defaults(boolean en) {
            return new IssueOptions(true, en ? DEFAULT_TIME_LABEL_EN : DEFAULT_TIME_LABEL_TR,
                    true, en ? DEFAULT_OUTAGE_LABEL_EN : DEFAULT_OUTAGE_LABEL_TR, en ? DEFAULT_OUTAGE_ID_LABEL_EN : DEFAULT_OUTAGE_ID_LABEL_TR,
                    true, en ? DEFAULT_IMPACT_LABEL_EN : DEFAULT_IMPACT_LABEL_TR, "hide_count", true, DEFAULT_RATIO_OF);
        }
    }

    static final String DEFAULT_TIME_LABEL_TR = "Ne zaman?";
    static final String DEFAULT_TIME_LABEL_EN = "When?";
    static final String DEFAULT_OUTAGE_LABEL_TR = "Kesinti kaynaklı mı?";
    static final String DEFAULT_OUTAGE_LABEL_EN = "Caused by an outage?";
    static final String DEFAULT_OUTAGE_ID_LABEL_TR = "Kesinti ID";
    static final String DEFAULT_OUTAGE_ID_LABEL_EN = "Outage ID";
    static final String DEFAULT_IMPACT_LABEL_TR = "Müşteri etkisi var mı?";
    static final String DEFAULT_IMPACT_LABEL_EN = "Was there customer impact?";
    /** Varsayılan "tüm teknik hatalar" alanı (varsayılan şablonun "Ay içindeki teknik hata adedi"). */
    static final String DEFAULT_RATIO_OF = "error-count";

    /** Konu görselinin yuva kimliği: {@code iss:<bölüm>:<konu>:<n>} (n = 1 … {@link #MAX_ISSUE_IMAGES}). */
    public static String issueSlotId(String sectionId, String issueId, int n) {
        return ISSUE_SLOT_PREFIX + sectionId + ":" + issueId + ":" + n;
    }

    /** Ayrıştırılmış konu görseli yuvası: bölüm, konu, sıra (1 / 2). */
    public record IssueSlot(String sectionId, String issueId, int n) { }

    /** {@code iss:<bölüm>:<konu>:<n>} → parçalar; biçim tutmuyorsa {@code null} (kimlikler {@link #ID} kuralına uymalı). */
    public static IssueSlot parseIssueSlot(String slotId) {
        if (slotId == null || !slotId.startsWith(ISSUE_SLOT_PREFIX) || slotId.length() > 120) return null;
        String[] p = slotId.substring(ISSUE_SLOT_PREFIX.length()).split(":", -1);
        if (p.length != 3 || !ID.matcher(p[0]).matches() || !ID.matcher(p[1]).matches()) return null;
        if (p[2].length() != 1 || p[2].charAt(0) < '1' || p[2].charAt(0) > (char) ('0' + MAX_ISSUE_IMAGES)) return null;
        return new IssueSlot(p[0], p[1], p[2].charAt(0) - '0');
    }

    /** Tablo sütunu: {@code type} sayı / yüzde / metin. */
    public record Column(String id, String label, String type) { }

    /** Tablo satırı: {@code group} = kalın grup başlığı satırı (kendi değerleri olabilir, ör. ara toplam). */
    public record TableRow(String id, String label, boolean group) { }

    /**
     * Şablon bölümü. {@code host} (2026-10-17, kullanıcı kararı: "map yapılmamış ve kota hataları yönetici özeti kartında
     * girilsin; açıklama ilgili cümlenin hemen altında görünsün"): yalnız GÖSTERGE bölümünde, aynı şablondaki bir
     * YÖNETİCİ ÖZETİ bölümünün kimliği. Böyle bir bölüm "gömülüdür": rapor düzenleyicide özet kartının içinde gösterilir,
     * PDF'e kendi bölümü olarak basılmaz; metin alanları özet cümlelerinin altına not olarak düşer
     * ({@link TechErrorSummary#blocks}). Alanları yine gösterge alanıdır (değer, hesap, muafiyet, trend, geçmiş aynen).
     */
    public record Section(String id, String kind, String title, List<Field> fields, List<Slot> slots, String itemTitle,
                          String descriptionLabel, String customersLabel, String errorsLabel, String text,
                          List<String> lines, List<Column> columns, List<TableRow> rows, String host, List<String> tiles,
                          IssueOptions options) {
        /** Anomali sorusuz (2026-10-18 öncesi imza): {@code options} yok — eski düzen. */
        public Section(String id, String kind, String title, List<Field> fields, List<Slot> slots, String itemTitle,
                       String descriptionLabel, String customersLabel, String errorsLabel, String text,
                       List<String> lines, List<Column> columns, List<TableRow> rows, String host, List<String> tiles) {
            this(id, kind, title, fields, slots, itemTitle, descriptionLabel, customersLabel, errorsLabel, text,
                    lines, columns, rows, host, tiles, null);
        }

        /** Anomali bölümünün soruları; tanımsızsa (eski kayıt ya da başka tür) {@link IssueOptions#NONE}. */
        public IssueOptions opts() {
            return options == null ? IssueOptions.NONE : options;
        }

        /** Aynı bölüm, başka anomali sorularıyla. */
        public Section withOptions(IssueOptions o) {
            return new Section(id, kind, title, fields, slots, itemTitle, descriptionLabel, customersLabel, errorsLabel, text,
                    lines, columns, rows, host, tiles, o);
        }

        public Section(String id, String kind, String title, List<Field> fields, List<Slot> slots, String itemTitle,
                       String descriptionLabel, String customersLabel, String errorsLabel, String text,
                       List<String> lines, List<Column> columns, List<TableRow> rows, String host) {
            this(id, kind, title, fields, slots, itemTitle, descriptionLabel, customersLabel, errorsLabel, text,
                    lines, columns, rows, host, List.of());
        }

        public Section(String id, String kind, String title, List<Field> fields, List<Slot> slots, String itemTitle,
                       String descriptionLabel, String customersLabel, String errorsLabel, String text,
                       List<String> lines, List<Column> columns, List<TableRow> rows) {
            this(id, kind, title, fields, slots, itemTitle, descriptionLabel, customersLabel, errorsLabel, text,
                    lines, columns, rows, null, List.of());
        }

        public Section(String id, String kind, String title, List<Field> fields, List<Slot> slots, String itemTitle,
                       String descriptionLabel, String customersLabel, String errorsLabel, String text) {
            this(id, kind, title, fields, slots, itemTitle, descriptionLabel, customersLabel, errorsLabel, text,
                    List.of(), List.of(), List.of(), null, List.of());
        }

        /** Aynı bölüm, başka alanlarla ({@code host} / {@code tiles} dahil diğer her şey korunur). */
        public Section withFields(List<Field> f) {
            return new Section(id, kind, title, f, slots, itemTitle, descriptionLabel, customersLabel, errorsLabel, text,
                    lines, columns, rows, host, tiles, options);
        }

        /** Aynı bölüm, başka cümlelerle (özet) / serilerle (trend). */
        public Section withLines(List<String> l) {
            return new Section(id, kind, title, fields, slots, itemTitle, descriptionLabel, customersLabel, errorsLabel, text,
                    l, columns, rows, host, tiles, options);
        }

        public Section withHost(String h) {
            return new Section(id, kind, title, fields, slots, itemTitle, descriptionLabel, customersLabel, errorsLabel, text,
                    lines, columns, rows, h, tiles, options);
        }

        public Section withTitle(String t) {
            return new Section(id, kind, t, fields, slots, itemTitle, descriptionLabel, customersLabel, errorsLabel, text,
                    lines, columns, rows, host, tiles, options);
        }

        /**
         * Yönetici özetinin başındaki renkli KUTUCUKLAR (2026-10-17, 4b): alan kimlikleri (sayı / yüzde; ≤ {@link #MAX_TILES}).
         * Kayıtta türüne göre REDDEDİLMEZ (özet / trend ile aynı kural); çizimde uygun olmayan alan atlanır
         * ({@link TechErrorTiles}).
         */
        public Section withTiles(List<String> tl) {
            return new Section(id, kind, title, fields, slots, itemTitle, descriptionLabel, customersLabel, errorsLabel, text,
                    lines, columns, rows, host, tl == null ? List.of() : tl, options);
        }
    }

    /**
     * Gösterge bölümünün gömülü olduğu yönetici özeti bölümü; bölüm gömülü değilse (ya da başvurusu geçersizse) {@code null}.
     * İstemcide aynı kural: {@code techErrorModel.hostOf}.
     */
    public static Section hostOf(Template t, Section s) {
        if (t == null || s == null || !"metrics".equals(s.kind()) || s.host() == null) return null;
        for (Section x : t.sections()) if ("summary".equals(x.kind()) && x.id().equals(s.host())) return x;
        return null;
    }

    /** Yönetici özeti bölümüne gömülü gösterge bölümleri, şablon sırasıyla (bölüm özet değilse boş). */
    public static List<Section> embeddedSections(Template t, String summaryId) {
        List<Section> out = new ArrayList<>();
        if (t == null || summaryId == null) return out;
        boolean summary = false;
        for (Section x : t.sections()) if ("summary".equals(x.kind()) && x.id().equals(summaryId)) summary = true;
        if (!summary) return out;
        for (Section x : t.sections()) if ("metrics".equals(x.kind()) && summaryId.equals(x.host())) out.add(x);
        return out;
    }

    public record Template(String lang, String title, List<Section> sections) {

        public List<Field> allFields() {
            List<Field> out = new ArrayList<>();
            for (Section s : sections) if ("metrics".equals(s.kind())) out.addAll(s.fields());
            return out;
        }

        public List<Slot> allSlots() {
            List<Slot> out = new ArrayList<>();
            for (Section s : sections) if ("images".equals(s.kind())) out.addAll(s.slots());
            return out;
        }

        public Slot slot(String id) {
            for (Slot s : allSlots()) if (s.id().equals(id)) return s;
            return null;
        }

        /** Kimliği verilen bölüm (yoksa {@code null}). */
        public Section section(String id) {
            for (Section s : sections) if (s.id().equals(id)) return s;
            return null;
        }

        public boolean en() { return "en".equals(lang); }
    }

    // ── Okuma / yazma ────────────────────────────────────────────────────────────────────────────────

    /** Saklı JSON'u HOŞGÖRÜLÜ okur; okunamıyorsa varsayılan şablon (rapor yine açılır, PDF yine üretilir). */
    public static Template fromStored(String json) {
        try {
            Object raw = json == null || json.isBlank() ? null : JSON.readValue(json, Object.class);
            if (raw != null) return parse(raw, false);
        } catch (RuntimeException ignored) { /* aşağıda varsayılan */ }
        return defaults("tr");
    }

    /**
     * Saklı JSON'u HOŞGÖRÜLÜ okur ama varsayılana DÜŞMEZ (2026-10-18, takım kütüphanesi incelemesi): JSON boş / okunamıyor,
     * kök nesne değil ya da hiçbir bölümü okunamıyorsa boş döner. Kullanıcının SEÇTİĞİ bir kayıt (kütüphane şablonu)
     * için: {@link #fromStored} burada sistem şablonunu "seçtiğiniz kayıt" diye verirdi — çağıran "okunamadı" der.
     */
    public static Optional<Template> readStored(String json) {
        try {
            Object raw = json == null || json.isBlank() ? null : JSON.readValue(json, Object.class);
            return raw == null ? Optional.empty() : Optional.ofNullable(parse(raw, false, false));
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    /** İstemci şablonunu KATI doğrular ve normalleştirir. Hata → {@link FieldValidationException} (alan {@code template}). */
    public static Template normalize(Object raw) {
        Template t = parse(raw, true);
        if (toJson(t).length() > MAX_JSON_CHARS) {
            throw invalid(Msg.t("Şablon çok büyük (en çok 64 KB). Bölüm, alan ya da metin sayısını azaltın.",
                    "The template is too large (at most 64 KB). Remove some sections, fields or text."));
        }
        return t;
    }

    public static String toJson(Template t) {
        return JSON.writeValueAsString(toMap(t));
    }

    public static Map<String, Object> toMap(Template t) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("v", 1);
        m.put("lang", t.lang());
        m.put("title", t.title());
        List<Map<String, Object>> secs = new ArrayList<>();
        for (Section s : t.sections()) {
            Map<String, Object> sm = new LinkedHashMap<>();
            sm.put("id", s.id());
            sm.put("kind", s.kind());
            sm.put("title", s.title());
            switch (s.kind()) {
                case "metrics" -> {
                    if (s.host() != null) sm.put("host", s.host());
                    List<Map<String, Object>> fs = new ArrayList<>();
                    for (Field f : s.fields()) {
                        Map<String, Object> fm = new LinkedHashMap<>();
                        fm.put("id", f.id());
                        fm.put("label", f.label());
                        fm.put("type", f.type());
                        if (f.hint() != null && !f.hint().isEmpty()) fm.put("hint", f.hint());
                        if (f.skipIfNo() != null) fm.put("skip_if_no", f.skipIfNo());
                        if (f.calc() != null) fm.put("calc", calcMap(f.calc()));
                        if (f.target() != null) fm.put("target", f.target());
                        if (f.better() != null) fm.put("better", f.better());
                        fs.add(fm);
                    }
                    sm.put("fields", fs);
                }
                case "images" -> {
                    List<Map<String, Object>> ss = new ArrayList<>();
                    for (Slot sl : s.slots()) {
                        Map<String, Object> slm = new LinkedHashMap<>();
                        slm.put("id", sl.id());
                        slm.put("label", sl.label());
                        slm.put("width", sl.width());
                        ss.add(slm);
                    }
                    sm.put("slots", ss);
                }
                case "issues" -> {
                    sm.put("item_title", s.itemTitle());
                    sm.put("description_label", s.descriptionLabel());
                    sm.put("customers_label", s.customersLabel());
                    sm.put("errors_label", s.errorsLabel());
                    // Anomali soruları (2026-10-18): soruları hiç ayarlanmamış (eski) bölümde HİÇBİR anahtar yazılmaz — sorusuz eski
                    // şablonun JSON'u bayt bayt aynı kalır (rapor kopyası ↔ kanal şablonu karşılaştırması sahte "şablon değişti"
                    // demesin). Ayarlanmış bölümde dört aç / kapa anahtarı HER ZAMAN yazılır (kapalı = false): ekibin hepsini
                    // kapattığı bölüm "hiç ayarlanmamış" bölümden ayrılır — göç onu yeniden açmaz (inceleme 2026-10-18)
                    IssueOptions o = s.options();
                    if (o != null) {
                        sm.put("ask_time", o.askTime());
                        if (o.askTime()) sm.put("time_label", o.timeLabel());
                        sm.put("ask_outage", o.askOutage());
                        if (o.askOutage()) {
                            sm.put("outage_label", o.outageLabel());
                            sm.put("outage_id_label", o.outageIdLabel());
                        }
                        sm.put("ask_impact", o.askImpact());
                        if (o.askImpact()) {
                            sm.put("impact_label", o.impactLabel());
                            sm.put("no_impact_display", o.noImpactDisplay());
                        }
                        sm.put("allow_images", o.allowImages());
                        if (o.ratioOf() != null) sm.put("ratio_of", o.ratioOf());
                    }
                }
                case "summary" -> {
                    sm.put("lines", new ArrayList<>(s.lines()));
                    if (!s.tiles().isEmpty()) sm.put("tiles", new ArrayList<>(s.tiles()));
                }
                case "trend" -> sm.put("series", new ArrayList<>(s.lines()));
                case "table" -> {
                    List<Map<String, Object>> cs = new ArrayList<>();
                    for (Column c : s.columns()) {
                        Map<String, Object> cm = new LinkedHashMap<>();
                        cm.put("id", c.id());
                        cm.put("label", c.label());
                        cm.put("type", c.type());
                        cs.add(cm);
                    }
                    List<Map<String, Object>> rs = new ArrayList<>();
                    for (TableRow r : s.rows()) {
                        Map<String, Object> rm = new LinkedHashMap<>();
                        rm.put("id", r.id());
                        rm.put("label", r.label());
                        if (r.group()) rm.put("group", true);
                        rs.add(rm);
                    }
                    sm.put("columns", cs);
                    sm.put("rows", rs);
                }
                default -> sm.put("text", s.text() == null ? "" : s.text());
            }
            secs.add(sm);
        }
        m.put("sections", secs);
        return m;
    }

    static Map<String, Object> calcMap(Calc c) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("kind", c.kind());
        if (c.num() != null) m.put("num", c.num());
        if (c.minus() != null) m.put("minus", c.minus());
        if (c.den() != null) m.put("den", c.den());
        if (c.of() != null) m.put("of", c.of());
        return m;
    }

    // ── Ayrıştırma ───────────────────────────────────────────────────────────────────────────────────

    private static Template parse(Object raw, boolean strict) {
        return parse(raw, strict, true);
    }

    /** {@code fallback} false (yalnız {@link #readStored}): okunamayan şablon varsayılan yerine {@code null}. */
    private static Template parse(Object raw, boolean strict, boolean fallback) {
        if (!(raw instanceof Map<?, ?> map)) {
            if (strict) throw invalid(Msg.t("Şablon okunamadı: beklenen yapı gelmedi. Sayfayı yenileyip tekrar deneyin.",
                    "The template couldn't be read: the expected structure didn't arrive. Reload the page and try again."));
            return fallback ? defaults("tr") : null;
        }
        String lang = str(map.get("lang"));
        if (lang == null || !LANGS.contains(lang)) {
            if (strict && lang != null && !lang.isEmpty()) {
                throw invalid(Msg.t("Rapor dili Türkçe ya da İngilizce olmalı.", "The report language must be Turkish or English."));
            }
            lang = "tr";
        }
        String title = line(map.get("title"));
        if (title.isEmpty()) {
            if (strict) throw invalid(Msg.t("Rapor başlığı boş olamaz. Örnek: {kanal} Kanalı Teknik Hata Mesajları - {ay} {yil}",
                    "The report title can't be empty. Example: {channel} Channel Technical Error Messages - {month} {year}"));
            title = defaults(lang).title();
        }
        title = cut(title, MAX_TITLE, strict, Msg.t("Rapor başlığı en çok 200 karakter olabilir.",
                "The report title can be at most 200 characters."));

        Object rs = map.get("sections");
        List<?> rawSections = rs instanceof List<?> l ? l : List.of();
        if (rawSections.isEmpty()) {
            if (strict) throw invalid(Msg.t("Şablonda en az bir bölüm olmalı.", "The template needs at least one section."));
            return fallback ? new Template(lang, title, defaults(lang).sections()) : null;
        }
        if (rawSections.size() > MAX_SECTIONS) {
            if (strict) throw invalid(Msg.t("Şablonda en çok 20 bölüm olabilir.", "A template can have at most 20 sections."));
            rawSections = rawSections.subList(0, MAX_SECTIONS);
        }

        Set<String> sectionIds = new HashSet<>();
        Set<String> fieldIds = new HashSet<>();
        Set<String> slotIds = new HashSet<>();
        int slotCount = 0;
        List<Section> sections = new ArrayList<>();
        int si = 0;
        for (Object o : rawSections) {
            si++;
            if (!(o instanceof Map<?, ?> sm)) {
                if (strict) throw invalid(where(si) + Msg.t("bölüm okunamadı.", "the section couldn't be read."));
                continue;
            }
            String kind = str(sm.get("kind"));
            if (kind == null || !KINDS.contains(kind)) {
                if (strict) throw invalid(where(si) + Msg.t("bölüm türü tanınmadı.", "the section type isn't recognised."));
                continue;
            }
            String id = id(sm.get("id"), "s", si, sectionIds, strict, where(si));
            String stitle = line(sm.get("title"));
            if (stitle.isEmpty()) {
                if (strict) throw invalid(where(si) + Msg.t("bölüm başlığı boş olamaz.", "the section title can't be empty."));
                stitle = "—";
            }
            stitle = cut(stitle, MAX_LABEL, strict, where(si) + Msg.t("bölüm başlığı en çok 200 karakter olabilir.",
                    "the section title can be at most 200 characters."));
            String host = host(sm.get("host"), kind, si, strict);
            switch (kind) {
                case "metrics" -> {
                    List<Field> fields = fields(sm.get("fields"), si, fieldIds, strict);
                    if (fields.isEmpty()) {
                        if (strict) throw invalid(where(si) + Msg.t("gösterge bölümünde en az bir alan olmalı.",
                                "a figures section needs at least one field."));
                        continue;
                    }
                    sections.add(new Section(id, kind, stitle, fields, List.of(), null, null, null, null, null,
                            List.of(), List.of(), List.of(), host));
                }
                case "images" -> {
                    List<Slot> slots = slots(sm.get("slots"), si, slotIds, strict, MAX_SLOTS - slotCount);
                    if (slots.isEmpty()) {
                        if (strict) throw invalid(where(si) + Msg.t("görsel bölümünde en az bir yuva olmalı.",
                                "an images section needs at least one slot."));
                        continue;
                    }
                    slotCount += slots.size();
                    sections.add(new Section(id, kind, stitle, List.of(), slots, null, null, null, null, null));
                }
                case "issues" -> {
                    boolean en = "en".equals(lang);
                    // Boş etiketin yerine konan ad: istemci kaydında (katı) bugünkü varsayılan (2026-10-17 adları); SAKLI
                    // okumada (hoşgörülü) eski varsayılan — etiketi hiç yazılmamış eski kayıt o gün gördüğü adı korur
                    String item = labelOr(sm.get("item_title"), en ? (strict ? "{topic}: Error Increase" : "{topic} issue")
                            : (strict ? "{konu}: Hata Artışı" : "{konu} Konusu ile yaşanan problem"), MAX_LABEL, strict, si);
                    String d = labelOr(sm.get("description_label"), en
                            ? (strict ? "What happened? (when, where, impact)" : "When, where and how did it happen?")
                            : (strict ? "Ne oldu? (zaman, yer, etki)" : "Ne zaman, nerede, nasıl gerçekleşti?"), MAX_ISSUE_LABEL, strict, si);
                    String c = labelOr(sm.get("customers_label"), en ? "Affected customers" : "Etkilenen müşteri sayısı",
                            MAX_ISSUE_LABEL, strict, si);
                    String e = labelOr(sm.get("errors_label"), en
                            ? (strict ? "Technical errors caused by this topic" : "Technical errors caused by this issue")
                            : (strict ? "Bu konudan kaynaklı teknik hata adedi" : "Bu sorundan kaynaklı teknik hata adedi"),
                            MAX_ISSUE_LABEL, strict, si);
                    sections.add(new Section(id, kind, stitle, List.of(), List.of(), item, d, c, e, null)
                            .withOptions(issueOptions(sm, en, si, strict)));
                }
                case "summary" -> {
                    List<String> lines = summaryLines(sm.get("lines"), si, strict);
                    if (lines.isEmpty()) {
                        if (strict) throw invalid(where(si) + Msg.t("yönetici özetinde en az bir cümle olmalı.",
                                "an executive summary needs at least one sentence."));
                        continue;
                    }
                    sections.add(new Section(id, kind, stitle, List.of(), List.of(), null, null, null, null, null,
                            lines, List.of(), List.of(), null, tiles(sm.get("tiles"), si, strict)));
                }
                case "trend" -> {
                    // Kanalın son 12 ayının GİRİLEN rakamlarından çubuk grafikler (2026-10-15, Faz C): alan kimlikleri
                    // `lines` içinde tutulur, dışarıda `series` adıyla
                    List<String> series = trendSeries(sm.get("series"), si, strict);
                    if (series.isEmpty()) {
                        if (strict) throw invalid(where(si) + Msg.t("otomatik trend bölümünde en az bir alan seçilmeli.",
                                "an automatic trend section needs at least one field."));
                        continue;
                    }
                    sections.add(new Section(id, kind, stitle, List.of(), List.of(), null, null, null, null, null,
                            series, List.of(), List.of()));
                }
                case "table" -> {
                    List<Column> cols = columns(sm.get("columns"), si, strict);
                    List<TableRow> rows = tableRows(sm.get("rows"), si, strict);
                    if (cols.isEmpty() || rows.isEmpty()) {
                        if (strict) throw invalid(where(si) + Msg.t("tabloda en az bir sütun ve bir satır olmalı.",
                                "a table needs at least one column and one row."));
                        continue;
                    }
                    sections.add(new Section(id, kind, stitle, List.of(), List.of(), null, null, null, null, null,
                            List.of(), cols, rows));
                }
                default -> {
                    String text = multiline(sm.get("text"));
                    text = cut(text, MAX_SECTION_TEXT, strict, where(si) + Msg.t("metin en çok 10 000 karakter olabilir.",
                            "the text can be at most 10,000 characters."));
                    sections.add(new Section(id, kind, stitle, List.of(), List.of(), null, null, null, null, text));
                }
            }
        }
        if (sections.isEmpty()) return fallback ? new Template(lang, title, defaults(lang).sections()) : null;
        List<Section> resolved = resolveHosts(resolveSkipRefs(sections, strict), strict);
        if (strict) validateSummaryRefs(resolved);
        return new Template(lang, title, resolved);
    }

    /**
     * Bölümün {@code host} değeri BİÇİMCE (2026-10-17): yoksa / boşsa {@code null}; yalnız gösterge bölümünde ve kimlik
     * biçiminde bir metin olabilir. Katı: hata; hoşgörülü: düşer (eski sürümün yazdığı ya da bozulmuş kayıt yine açılır).
     * Hedefin aynı şablonda bir yönetici özeti olması bütün bölümler okununca denetlenir ({@link #resolveHosts}).
     */
    private static String host(Object raw, String kind, int si, boolean strict) {
        if (raw == null || raw instanceof String hs && hs.isBlank()) return null;
        if (!"metrics".equals(kind)) {
            if (strict) throw invalid(where(si) + Msg.t("yalnız gösterge bölümleri yönetici özeti kartında gösterilebilir. "
                            + "Bu bölümün gösterim yerini kaldırıp yeniden kaydedin.",
                    "only figures sections can be shown inside an executive summary card. Remove where this section is shown and save again."));
            return null;
        }
        String v = raw instanceof String hs ? hs.trim() : null;
        if (v == null || !ID.matcher(v).matches()) {
            if (strict) throw invalid(where(si) + Msg.t("gösterim yeri okunamadı. Bölümün gösterim yerini yeniden seçip kaydedin.",
                    "where to show the section couldn't be read. Pick where to show it again and save."));
            return null;
        }
        return v;
    }

    /**
     * Anomali bölümünün soruları (2026-10-18) BİÇİMCE: aç / kapa anahtarları ({@code true} / {@code false}; katıda başka değer
     * 400), açık sorunun etiketi (boşsa bugünkü varsayılan, en çok {@link #MAX_ISSUE_LABEL}), müşteri etkisi yoksa gösterim
     * ({@link #NO_IMPACT_DISPLAY}; boşsa {@code hide_count}) ve "tüm teknik hatalar" alanı ({@code ratio_of}: kimlik biçimi —
     * şablonda olması / sayı olması denetlenmez, düzenleyici uyarır). Hiçbiri açık değilse ve anahtarlardan hiçbiri yazılmamışsa
     * {@code null} (eski, hiç ayarlanmamış bölüm); anahtar yazılmışsa hepsi kapalı bir seçenek (eski düzen, göç dokunmaz). ESKİ bir
     * pod bu anahtarları tanımaz: hoşgörülü okumada yok sayar (bölüm eski düzende görünür), şablonu o pod kaydederse düşer.
     */
    private static IssueOptions issueOptions(Map<?, ?> sm, boolean en, int si, boolean strict) {
        boolean time = flag(sm.get("ask_time"), si, strict);
        boolean outage = flag(sm.get("ask_outage"), si, strict);
        boolean impact = flag(sm.get("ask_impact"), si, strict);
        boolean images = flag(sm.get("allow_images"), si, strict);
        String ratioOf = str(sm.get("ratio_of"));
        if (ratioOf != null && ratioOf.isEmpty()) ratioOf = null;
        if (ratioOf != null && !ID.matcher(ratioOf).matches()) {
            if (strict) throw invalid(where(si) + Msg.t("“tüm teknik hatalar” alanı okunamadı. Alanı yeniden seçip kaydedin.",
                    "the “all technical errors” field couldn't be read. Pick the field again and save."));
            ratioOf = null;
        }
        String display = impact ? str(sm.get("no_impact_display")) : null;
        if (impact && (display == null || display.isEmpty())) display = "hide_count";
        if (impact && !NO_IMPACT_DISPLAY.contains(display)) {
            if (strict) throw invalid(where(si) + Msg.t("müşteri etkisi yokken ne gösterileceği tanınmadı (müşteri sayısını gizle / konuyu rapora alma).",
                    "what to show without customer impact isn't recognised (hide the customer count / leave the topic out)."));
            display = "hide_count";
        }
        IssueOptions o = new IssueOptions(time,
                time ? labelOr(sm.get("time_label"), en ? DEFAULT_TIME_LABEL_EN : DEFAULT_TIME_LABEL_TR, MAX_ISSUE_LABEL, strict, si) : null,
                outage,
                outage ? labelOr(sm.get("outage_label"), en ? DEFAULT_OUTAGE_LABEL_EN : DEFAULT_OUTAGE_LABEL_TR, MAX_ISSUE_LABEL, strict, si) : null,
                outage ? labelOr(sm.get("outage_id_label"), en ? DEFAULT_OUTAGE_ID_LABEL_EN : DEFAULT_OUTAGE_ID_LABEL_TR, MAX_ISSUE_LABEL, strict, si) : null,
                impact,
                impact ? labelOr(sm.get("impact_label"), en ? DEFAULT_IMPACT_LABEL_EN : DEFAULT_IMPACT_LABEL_TR, MAX_ISSUE_LABEL, strict, si) : null,
                display, images, ratioOf);
        // Hiçbir soru açık değilse: anahtarlardan biri bile YAZILMIŞSA (ekip hepsini kapattı) ayarlanmış sayılır — boş değil,
        // "hepsi kapalı" seçenek olarak kalır (göç yeniden açmaz); hiç anahtar yoksa null (eski, hiç ayarlanmamış bölüm)
        if (o.legacy() && !configured(sm)) return null;
        return o;
    }

    /** Bölümde anomali sorularının aç / kapa anahtarlarından biri ya da "tüm teknik hatalar" alanı yazılmış mı? */
    private static boolean configured(Map<?, ?> sm) {
        for (String k : List.of("ask_time", "ask_outage", "ask_impact", "allow_images")) {
            if (sm.get(k) instanceof Boolean) return true;
        }
        return sm.get("ratio_of") instanceof String;
    }

    /** Aç / kapa anahtarı: yok / {@code false} → kapalı, {@code true} → açık; başka değer katıda 400, hoşgörülüde kapalı. */
    private static boolean flag(Object raw, int si, boolean strict) {
        if (raw == null || Boolean.FALSE.equals(raw)) return false;
        if (Boolean.TRUE.equals(raw)) return true;
        if (strict) throw invalid(where(si) + Msg.t("anomali sorularının aç / kapa değeri okunamadı. Sayfayı yenileyip tekrar deneyin.",
                "an on / off value of the anomaly questions couldn't be read. Reload the page and try again."));
        return false;
    }

    /**
     * Gömülü gösterge bölümlerinin hedefi aynı şablondaki bir YÖNETİCİ ÖZETİ bölümü olmalı. Katı: değilse 400; hoşgörülü:
     * bağ düşer, bölüm ayrı bölüm olarak gösterilir (değer kaybolmaz).
     */
    private static List<Section> resolveHosts(List<Section> sections, boolean strict) {
        Set<String> summaries = new HashSet<>();
        for (Section s : sections) if ("summary".equals(s.kind())) summaries.add(s.id());
        List<Section> out = new ArrayList<>(sections.size());
        for (Section s : sections) {
            if (s.host() == null || summaries.contains(s.host())) {
                out.add(s);
                continue;
            }
            if (strict) {
                throw invalid(Msg.t("“" + s.title() + "” bölümü bir yönetici özeti kartında gösterilecek şekilde ayarlanmış ama o özet "
                                + "bölümü şablonda yok. Gösterim yerini “Ayrı bölüm olarak” seçin ya da şablondaki bir yönetici özetini seçin.",
                        "The “" + s.title() + "” section is set to show inside an executive summary card, but that summary section "
                                + "isn't in the template. Set where to show it to “As a separate section” or pick an executive summary "
                                + "of the template."));
            }
            out.add(s.withHost(null));
        }
        return List.copyOf(out);
    }

    /**
     * Trend alanı: sayı ya da yüzde (grafiğe dökülebilen) gösterge. Trend bölümünün başvurusu kayıtta REDDEDİLMEZ
     * (şablonda olmayan ya da türü sayı / yüzde olmayan alan — alan silmek / türünü değiştirmek trend yüzünden
     * kilitlenmesin, özet cümleleriyle aynı kural): o grafik çizilmez, düzenleyici bölümün altında uyarır.
     */
    public static boolean trendable(Field f) {
        return f != null && ("number".equals(f.type()) || "percent".equals(f.type()));
    }

    /**
     * Özet kutucukları (2026-10-17, 4b): alan kimlikleri, tekil, en çok {@link #MAX_TILES}. Alanın varlığı / türü kayıtta
     * denetlenmez (alan silmek şablonu kilitlemesin; çizimde atlanır). Hoşgörülü okumada bozuk kimlik düşer.
     */
    private static List<String> tiles(Object raw, int si, boolean strict) {
        if (raw == null) return List.of();
        List<?> list = raw instanceof List<?> l ? l : List.of();
        if (!(raw instanceof List<?>)) {
            if (strict) throw invalid(where(si) + Msg.t("kutucuk listesi okunamadı.", "the tile list couldn't be read."));
            return List.of();
        }
        if (list.size() > MAX_TILES) {
            if (strict) throw invalid(where(si) + Msg.t("yönetici özetinde en çok " + MAX_TILES + " kutucuk olabilir.",
                    "an executive summary can have at most " + MAX_TILES + " tiles."));
            list = list.subList(0, MAX_TILES);
        }
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (Object o : list) {
            String ref = str(o);
            if (ref == null || !ID.matcher(ref).matches()) {
                if (strict) throw invalid(where(si) + Msg.t("kutucuklarda okunamayan bir alan kimliği var.",
                        "the tiles have a field id that can't be read."));
                continue;
            }
            out.add(ref);
        }
        return List.copyOf(out);
    }

    /**
     * Alan hedefi (2026-10-17, 4b) BİÇİMCE: yoksa / boşsa {@code null}; yalnız yüzde alanında, 0–100 arası sayı. Katı: hata;
     * hoşgörülü: düşer. Hedefi olan alanın "daha iyi" yönü de olmalı — {@link #fields} denetler.
     */
    private static Double target(Object raw, String type, boolean strict, String at) {
        if (raw == null || (raw instanceof String s && s.isBlank())) return null;
        if (!"percent".equals(type)) {
            if (strict) throw invalid(at + Msg.t("hedef yalnız yüzde alanında olabilir.", "a target is only allowed on a percentage field."));
            return null;
        }
        Double d = TechErrorValues.number(raw);
        if (d == null) {
            if (strict) throw invalid(at + Msg.t("hedef bir sayı olmalı (ör. 99,95).", "the target must be a number (e.g. 99.95)."));
            return null;
        }
        if (d < 0 || d > 100) {
            if (strict) throw invalid(at + Msg.t("hedef %0 ile %100 arasında olmalı.", "the target must be between 0% and 100%."));
            return null;
        }
        return d;
    }

    /** "Daha iyi" yönü BİÇİMCE: yoksa / boşsa {@code null}; sayı / yüzde alanında, {@link #BETTER} değerlerinden biri. */
    private static String better(Object raw, String type, boolean strict, String at) {
        String v = str(raw);
        if (v == null || v.isEmpty()) return null;
        if (!"number".equals(type) && !"percent".equals(type)) {
            if (strict) throw invalid(at + Msg.t("“daha iyi” yönü yalnız sayı ve yüzde alanında olabilir.",
                    "a “better” direction is only allowed on number and percentage fields."));
            return null;
        }
        if (!BETTER.contains(v)) {
            if (strict) throw invalid(at + Msg.t("“daha iyi” yönü tanınmadı (düşük / yüksek / yok).",
                    "the “better” direction isn't recognised (lower / higher / none)."));
            return null;
        }
        return v;
    }

    private static List<String> trendSeries(Object raw, int si, boolean strict) {
        List<?> list = raw instanceof List<?> l ? l : List.of();
        if (list.size() > MAX_TREND_SERIES) {
            if (strict) throw invalid(where(si) + Msg.t("otomatik trend bölümünde en çok 8 alan olabilir.",
                    "an automatic trend section can have at most 8 fields."));
            list = list.subList(0, MAX_TREND_SERIES);
        }
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (Object o : list) {
            String ref = str(o);
            if (ref == null || !ID.matcher(ref).matches()) {
                if (strict) throw invalid(where(si) + Msg.t("otomatik trend bölümünde okunamayan bir alan kimliği var.",
                        "an automatic trend section has a field id that can't be read."));
                continue;
            }
            out.add(ref);
        }
        return List.copyOf(out);
    }

    /**
     * Özet cümlelerinin YAZIMI denetlenir (kapanmamış ya da geçersiz kimlikli {@code {f:…}} → 400). Şablondan çıkarılmış
     * bir alana ya da türü evet/hayır olmayan bir alanda seçime dayanan cümle REDDEDİLMEZ: alan silmek özet yüzünden
     * kilitlenmesin; o cümle raporda kendiliğinden düşer ve şablon düzenleyicisi cümlenin altında uyarır
     * ({@code techErrorModel.summaryLineIssues}).
     */
    private static void validateSummaryRefs(List<Section> sections) {
        for (Section s : sections) {
            if (!"summary".equals(s.kind())) continue;
            for (String line : s.lines()) {
                if (TechErrorSummary.malformed(line)) {
                    throw invalid(Msg.t("Yönetici özeti: “" + line + "” cümlesinde okunamayan bir alan başvurusu var. Biçim {f:alan-kimliği} ya da {f:alan-kimliği?evet metni|hayır metni} olmalı.",
                            "Executive summary: the sentence “" + line + "” has a field reference that can't be read. Use {f:field-id} or {f:field-id?yes text|no text}."));
                }
            }
        }
    }

    private static List<String> summaryLines(Object raw, int si, boolean strict) {
        List<?> list = raw instanceof List<?> l ? l : List.of();
        if (list.size() > MAX_SUMMARY_LINES) {
            if (strict) throw invalid(where(si) + Msg.t("yönetici özetinde en çok 20 cümle olabilir.",
                    "an executive summary can have at most 20 sentences."));
            list = list.subList(0, MAX_SUMMARY_LINES);
        }
        List<String> out = new ArrayList<>();
        for (Object o : list) {
            String v = line(o);
            if (v.isEmpty()) continue;
            out.add(cut(v, MAX_SUMMARY_LINE, strict, where(si) + Msg.t("bir özet cümlesi en çok 500 karakter olabilir.",
                    "a summary sentence can be at most 500 characters.")));
        }
        return List.copyOf(out);
    }

    private static List<Column> columns(Object raw, int si, boolean strict) {
        List<?> list = raw instanceof List<?> l ? l : List.of();
        if (list.size() > MAX_COLUMNS) {
            if (strict) throw invalid(where(si) + Msg.t("bir tabloda en çok 10 sütun olabilir.", "a table can have at most 10 columns."));
            list = list.subList(0, MAX_COLUMNS);
        }
        Set<String> ids = new HashSet<>();
        List<Column> out = new ArrayList<>();
        int ci = 0;
        for (Object o : list) {
            ci++;
            String at = where(si) + Msg.t(ci + ". sütun: ", "column " + ci + ": ");
            if (!(o instanceof Map<?, ?> m)) {
                if (strict) throw invalid(at + Msg.t("okunamadı.", "couldn't be read."));
                continue;
            }
            String label = line(m.get("label"));
            if (label.isEmpty()) {
                if (strict) throw invalid(at + Msg.t("sütun adı boş olamaz.", "the column name can't be empty."));
                continue;
            }
            label = cut(label, MAX_COLUMN_LABEL, strict, at + Msg.t("sütun adı en çok 120 karakter olabilir.",
                    "the column name can be at most 120 characters."));
            String type = str(m.get("type"));
            if (type == null || !COLUMN_TYPES.contains(type)) {
                if (strict && type != null && !type.isEmpty()) {
                    throw invalid(at + Msg.t("sütun türü sayı, yüzde ya da metin olmalı.", "the column type must be number, percentage or text."));
                }
                type = "number";
            }
            out.add(new Column(id(m.get("id"), "c", ci, ids, strict, at), label, type));
        }
        return List.copyOf(out);
    }

    private static List<TableRow> tableRows(Object raw, int si, boolean strict) {
        List<?> list = raw instanceof List<?> l ? l : List.of();
        if (list.size() > MAX_ROWS) {
            if (strict) throw invalid(where(si) + Msg.t("bir tabloda en çok 40 satır olabilir.", "a table can have at most 40 rows."));
            list = list.subList(0, MAX_ROWS);
        }
        Set<String> ids = new HashSet<>();
        List<TableRow> out = new ArrayList<>();
        int ri = 0;
        for (Object o : list) {
            ri++;
            String at = where(si) + Msg.t(ri + ". satır: ", "row " + ri + ": ");
            if (!(o instanceof Map<?, ?> m)) {
                if (strict) throw invalid(at + Msg.t("okunamadı.", "couldn't be read."));
                continue;
            }
            String label = line(m.get("label"));
            if (label.isEmpty()) {
                if (strict) throw invalid(at + Msg.t("satır adı boş olamaz.", "the row name can't be empty."));
                continue;
            }
            label = cut(label, MAX_LABEL, strict, at + Msg.t("satır adı en çok 200 karakter olabilir.",
                    "the row name can be at most 200 characters."));
            out.add(new TableRow(id(m.get("id"), "r", ri, ids, strict, at), label, Boolean.TRUE.equals(m.get("group"))));
        }
        return List.copyOf(out);
    }

    /**
     * {@code skip_if_no} bağlarını doğrular: hedef aynı şablondaki bir EVET/HAYIR alanı olmalı, alanın kendisi olmamalı
     * ve kendisi başka bir soruya bağlı olmamalı (zincir / döngü yok). Katı: hata; hoşgörülü: bağ düşer.
     */
    private static List<Section> resolveSkipRefs(List<Section> sections, boolean strict) {
        Map<String, Field> byId = new HashMap<>();
        for (Section s : sections) for (Field f : s.fields()) byId.put(f.id(), f);
        List<Section> out = new ArrayList<>(sections.size());
        for (Section s : sections) {
            if (!"metrics".equals(s.kind())) { out.add(s); continue; }
            List<Field> fs = new ArrayList<>(s.fields().size());
            for (Field f : s.fields()) {
                String ref = f.skipIfNo();
                if (ref == null) { fs.add(f); continue; }
                Field target = byId.get(ref);
                // Otomatik hesaplanan soru (2026-10-16) bağ hedefi olamaz: muafiyet kaydedilen cevaptan önce kararlaştırılır,
                // hesap cevabı değiştirince bağlı alan yanlış gizlenir / değeri düşerdi (inceleme)
                boolean ok = target != null && !ref.equals(f.id()) && "yesno".equals(target.type()) && target.skipIfNo() == null
                        && target.calc() == null;
                if (!ok && strict) {
                    throw invalid(Msg.t("“" + f.label() + "” alanı yalnız şablondaki elle cevaplanan bir evet/hayır sorusuna "
                                    + "bağlanabilir (kendisine, otomatik hesaplanan bir soruya ya da başka bir soruya bağlı bir soruya "
                                    + "değil). Bağı kaldırıp yeniden seçin.",
                            "The “" + f.label() + "” field can only be tied to a yes/no question answered by hand in the template "
                                    + "(not to itself, to an automatically calculated question or to a question that is tied to "
                                    + "another one). Remove the link and pick again."));
                }
                fs.add(ok ? f : new Field(f.id(), f.label(), f.type(), f.hint(), null, f.calc()));
            }
            out.add(s.withFields(List.copyOf(fs)));
        }
        return List.copyOf(out);
    }

    private static List<Field> fields(Object raw, int si, Set<String> ids, boolean strict) {
        List<?> list = raw instanceof List<?> l ? l : List.of();
        if (list.size() > MAX_FIELDS) {
            if (strict) throw invalid(where(si) + Msg.t("bir bölümde en çok 30 alan olabilir.", "a section can have at most 30 fields."));
            list = list.subList(0, MAX_FIELDS);
        }
        List<Field> out = new ArrayList<>();
        int fi = 0;
        for (Object o : list) {
            fi++;
            String at = where(si) + Msg.t(fi + ". alan: ", "field " + fi + ": ");
            if (!(o instanceof Map<?, ?> fm)) {
                if (strict) throw invalid(at + Msg.t("okunamadı.", "couldn't be read."));
                continue;
            }
            String type = str(fm.get("type"));
            if (type == null || !FIELD_TYPES.contains(type)) {
                if (strict) throw invalid(at + Msg.t("alan türü tanınmadı.", "the field type isn't recognised."));
                continue;
            }
            String label = line(fm.get("label"));
            if (label.isEmpty()) {
                if (strict) throw invalid(at + Msg.t("alan adı boş olamaz.", "the field name can't be empty."));
                continue;
            }
            label = cut(label, MAX_LABEL, strict, at + Msg.t("alan adı en çok 200 karakter olabilir.",
                    "the field name can be at most 200 characters."));
            String hint = cut(line(fm.get("hint")), MAX_HINT, strict, at + Msg.t("açıklama en çok 300 karakter olabilir.",
                    "the description can be at most 300 characters."));
            String id = id(fm.get("id"), "f", ids.size() + 1, ids, strict, at);
            // Bağ burada yalnız biçimce okunur; hedefin varlığı / türü tüm bölümler okununca denetlenir (resolveSkipRefs)
            String skip = str(fm.get("skip_if_no"));
            if (skip != null && (skip.isBlank() || !ID.matcher(skip).matches())) {
                if (strict && !skip.isBlank()) throw invalid(at + Msg.t("bağlı soru kimliği geçersiz.", "the linked question id is invalid."));
                skip = null;
            }
            Calc calc = calc(fm.get("calc"), type, id, strict, at);
            Double target = target(fm.get("target"), type, strict, at);
            String better = better(fm.get("better"), type, strict, at);
            if (target != null && (better == null || "none".equals(better))) {
                // Yönsüz hedef karşılaştırılamaz (SLA'da yüksek iyi, hata oranında düşük iyi; inceleme 2026-10-17: "yön yok" da
                // yönsüzdür — "yüksek" sayılıp rengi ters çeviriyordu): katı 400, saklı okumada hedef düşer, yön kalır
                if (strict) throw invalid(at + Msg.t("hedefi olan alan için “daha iyi” yönü düşük ya da yüksek olmalı.",
                        "a field with a target needs a “better” direction of lower or higher."));
                target = null;
            }
            out.add(new Field(id, label, type, hint.isEmpty() ? null : hint, skip, calc, target, better));
        }
        return out;
    }

    /**
     * Hesap tanımı BİÇİMCE okunur (tür, zorunlu başvurular, kimlik biçimi, alanın kendisine başvurmama, alan türüyle
     * uyum). Başvurulan alanın varlığı / türü denetlenmez (bkz. {@link Calc}). Boş {@code kind} = elle girilir.
     */
    private static Calc calc(Object raw, String type, String fieldId, boolean strict, String at) {
        if (raw == null) return null;
        if (!(raw instanceof Map<?, ?> m)) {
            if (strict) throw invalid(at + Msg.t("otomatik hesap okunamadı.", "the automatic calculation couldn't be read."));
            return null;
        }
        String kind = str(m.get("kind"));
        if (kind == null || kind.isEmpty()) return null;
        if (!CALC_KINDS.contains(kind)) {
            if (strict) throw invalid(at + Msg.t("otomatik hesap türü tanınmadı.", "the automatic calculation type isn't recognised."));
            return null;
        }
        if (ISSUE_SUM.equals(kind)) {
            // Başvurusuz: kesinti sorusunu soran anomali bölümlerinin konuları toplanır (TechErrorCalc.issueSum)
            if (!"number".equals(type)) {
                if (strict) throw invalid(at + Msg.t("anomali konularından toplam yalnız sayı alanında kullanılabilir.",
                        "a sum from the anomaly topics can only be used on a number field."));
                return null;
            }
            return Calc.issueSum();
        }
        boolean percentKind = !"increase".equals(kind) && !"compare".equals(kind);
        if (percentKind ? !"percent".equals(type) : !"yesno".equals(type)) {
            if (strict) throw invalid(at + (percentKind
                    ? Msg.t("oran ve değişim hesabı yalnız yüzde alanında kullanılabilir.",
                            "a ratio or change calculation can only be used on a percentage field.")
                    : Msg.t("artış ve hedef karşılaştırması yalnız evet/hayır alanında kullanılabilir.",
                            "an increase or target comparison can only be used on a yes/no field.")));
            return null;
        }
        String[] keys = "ratio".equals(kind) ? new String[] {"num", "minus", "den"} : new String[] {"of"};
        Map<String, String> refs = new LinkedHashMap<>();
        for (String k : keys) {
            String ref = str(m.get(k));
            if (ref == null || ref.isEmpty()) {
                if ("minus".equals(k)) continue;
                if (strict) throw invalid(at + Msg.t("otomatik hesap için gereken alan seçilmedi.",
                        "a field the automatic calculation needs hasn't been picked."));
                return null;
            }
            if (!ID.matcher(ref).matches() || ref.equals(fieldId)) {
                if (strict) throw invalid(at + (ref.equals(fieldId)
                        ? Msg.t("bir alan kendi hesabında kullanılamaz.", "a field can't be used in its own calculation.")
                        : Msg.t("otomatik hesapta okunamayan bir alan kimliği var.",
                                "the automatic calculation has a field id that can't be read.")));
                return null;
            }
            refs.put(k, ref);
        }
        return "ratio".equals(kind)
                ? Calc.ratio(refs.get("num"), refs.get("minus"), refs.get("den"))
                : new Calc(kind, null, null, null, refs.get("of"));
    }

    private static List<Slot> slots(Object raw, int si, Set<String> ids, boolean strict, int room) {
        List<?> list = raw instanceof List<?> l ? l : List.of();
        if (list.size() > room) {
            if (strict) throw invalid(where(si) + Msg.t("şablonda toplam en çok 40 görsel yuvası olabilir.",
                    "a template can have at most 40 image slots in total."));
            list = list.subList(0, Math.max(0, room));
        }
        List<Slot> out = new ArrayList<>();
        int i = 0;
        for (Object o : list) {
            i++;
            String at = where(si) + Msg.t(i + ". yuva: ", "slot " + i + ": ");
            if (!(o instanceof Map<?, ?> m)) {
                if (strict) throw invalid(at + Msg.t("okunamadı.", "couldn't be read."));
                continue;
            }
            String label = line(m.get("label"));
            if (label.isEmpty()) {
                if (strict) throw invalid(at + Msg.t("görsel adı boş olamaz.", "the image name can't be empty."));
                continue;
            }
            label = cut(label, MAX_LABEL, strict, at + Msg.t("görsel adı en çok 200 karakter olabilir.",
                    "the image name can be at most 200 characters."));
            String width = str(m.get("width"));
            if (width == null || !WIDTHS.contains(width)) {
                if (strict && width != null && !width.isEmpty()) {
                    throw invalid(at + Msg.t("genişlik yarım ya da tam olmalı.", "the width must be half or full."));
                }
                width = "half";
            }
            String id = id(m.get("id"), "g", ids.size() + 1, ids, strict, at);
            out.add(new Slot(id, label, width));
        }
        return out;
    }

    private static String labelOr(Object raw, String fallback, int max, boolean strict, int si) {
        String v = line(raw);
        if (v.isEmpty()) return fallback;
        return cut(v, max, strict, where(si) + Msg.t("etiket en çok " + max + " karakter olabilir.",
                "a label can be at most " + max + " characters."));
    }

    /** Kimlik: geçerliyse ve tekilse olduğu gibi; boşsa üretilir; geçersiz / tekrarlı → katıda hata, hoşgörülüde üretilir. */
    private static String id(Object raw, String prefix, int n, Set<String> used, boolean strict, String at) {
        String v = str(raw);
        if (v != null && !v.isEmpty()) {
            if (!ID.matcher(v).matches()) {
                if (strict) throw invalid(at + Msg.t("kimlik geçersiz.", "the id is invalid."));
                v = null;
            } else if (used.contains(v)) {
                if (strict) throw invalid(at + Msg.t("aynı kimlik iki kez kullanılmış; sayfayı yenileyip tekrar deneyin.",
                        "the same id is used twice; reload the page and try again."));
                v = null;
            }
        }
        if (v == null || v.isEmpty()) {
            int k = n;
            v = prefix + "-" + k;
            for (int guard = 0; used.contains(v) && guard < 10_000; guard++) v = prefix + "-" + (++k);
        }
        used.add(v);
        return v;
    }

    // ── Yer tutucular ve ay adları ───────────────────────────────────────────────────────────────────

    private static final String[] MONTHS_TR = { "Ocak", "Şubat", "Mart", "Nisan", "Mayıs", "Haziran", "Temmuz", "Ağustos",
            "Eylül", "Ekim", "Kasım", "Aralık" };
    private static final String[] MONTHS_EN = { "January", "February", "March", "April", "May", "June", "July", "August",
            "September", "October", "November", "December" };

    public static String monthName(int month, String lang) {
        if (month < 1 || month > 12) return String.valueOf(month);
        return ("en".equals(lang) ? MONTHS_EN : MONTHS_TR)[month - 1];
    }

    /** {@code {kanal}}, {@code {ay}}, {@code {yil}} (ve EN karşılıkları) → kanal adı, ay adı, yıl. Diğer metin aynen kalır. */
    public static String resolve(String pattern, String channel, int year, int month, String lang) {
        return capResolved(resolveRaw(pattern, channel, year, month, lang), MAX_RESOLVED);
    }

    /** Metin bölümü için aynı çözüm, daha geniş sınırla ({@link #MAX_RESOLVED_TEXT}). */
    public static String resolveText(String pattern, String channel, int year, int month, String lang) {
        return capResolved(resolveRaw(pattern, channel, year, month, lang), MAX_RESOLVED_TEXT);
    }

    private static String resolveRaw(String pattern, String channel, int year, int month, String lang) {
        if (pattern == null) return "";
        String ch = channel == null ? "" : channel;
        String mo = monthName(month, lang);
        String yr = String.valueOf(year);
        return pattern.replace("{kanal}", ch).replace("{channel}", ch)
                .replace("{ay}", mo).replace("{month}", mo)
                .replace("{yil}", yr).replace("{yıl}", yr).replace("{year}", yr);
    }

    /** {@code max} karakteri aşan çözümü "…" ile keser (vekil çiftini bölmeden). */
    static String capResolved(String s, int max) {
        if (s == null || s.length() <= max) return s;
        int end = max - 1;
        if (Character.isHighSurrogate(s.charAt(end - 1))) end--;
        return s.substring(0, end) + "…";
    }

    /** Anomali başlığı kalıbı: {@code {konu}} / {@code {topic}} → konu. Konu boşsa yer tutucu ve ardındaki boşluk düşer. */
    public static String resolveIssueTitle(String pattern, String topic) {
        String p = pattern == null ? "" : pattern;
        String t = topic == null ? "" : topic.trim();
        String out = p.replace("{konu}", t).replace("{topic}", t);
        return capResolved(out.replaceAll("\\s{2,}", " ").trim(), MAX_RESOLVED);
    }

    // ── Varsayılan şablon (kullanıcının verdiği rapor düzeni) ────────────────────────────────────────

    /** Önceki aya göre değişim / artış alanlarının ipucu (geçen ayın raporu yoksa elle girilir). Göç de bunları yazar. */
    static final String DEFAULT_HINT_CHANGE_TR = "Geçen ayın raporu yoksa elle girin (işaretsiz, ör. 3,5); varsa otomatik hesaplanır";
    static final String DEFAULT_HINT_CHANGE_EN = "Enter by hand when there is no report for last month (no sign, e.g. 3.5); otherwise it's calculated";
    static final String DEFAULT_HINT_INCREASE_TR = "Geçen ayın raporu yoksa elle seçin; varsa otomatik belirlenir";
    static final String DEFAULT_HINT_INCREASE_EN = "Pick by hand when there is no report for last month; otherwise it's set automatically";
    /** SLA hedef karşılaştırması ipucu (2026-10-17, 4b): eşitlik hedef tutturuldu sayılır (kullanıcı kararı). */
    static final String DEFAULT_HINT_SLA_TR = "SLA oranı hedefle karşılaştırılarak otomatik belirlenir (hedefe eşit = tutturuldu)";
    static final String DEFAULT_HINT_SLA_EN = "Set automatically by comparing the SLA rate with the target (equal to the target = met)";
    /** Varsayılan SLA hedefi (kullanıcı örneği: %99,95). */
    static final double DEFAULT_SLA_TARGET = 99.95;
    /** Varsayılan kutucuklar (kullanıcı kararı 2026-10-17: 6 karışık — oran, adet, SLA). */
    static final List<String> DEFAULT_TILES = List.of("error-rate", "total-tx", "error-count", "unmapped-count", "quota-count", "sla-rate");

    /**
     * Kesinti cümlesi (2026-10-18, kullanıcı kararı: "Verileri bölümünde yalnız 'Dönemde kesinti oldu mu?' sorusu kalıyor —
     * özete bir cümle olarak ekleyip bölümü tamamen kaldıralım"): iki dal da dolu, böylece cevap her durumda özette yazılır
     * ve soru Verileri'nde tekrar basılmaz. Kesinti kaynaklı adet cümlesinin hemen önünde: "Dönemde kesinti yaşanmıştır.
     * Teknik hataların … adedi kesinti kaynaklı …"; Hayır'da adet cümlesi (muaf) düşer, yalnız bu cümle kalır.
     */
    public static final String OUTAGE_LINE_TR = "{f:had-outage?Dönemde kesinti yaşanmıştır.|Dönemde kesinti yaşanmamıştır.}";
    public static final String OUTAGE_LINE_EN = "{f:had-outage?There was an outage in the period.|There was no outage in the period.}";

    public static Template defaults(String lang) {
        return "en".equals(lang) ? defaultsEn() : defaultsTr();
    }

    private static Template defaultsTr() {
        List<Section> s = new ArrayList<>();
        // 2026-10-17 (4b): önceki aya göre fark cümlesi ({d:…}) ve hedef farklı SLA cümlesi ({t:…} / {dt:…}); kutucuk şeridi
        s.add(summary("exec-summary", "Yönetici Özeti", List.of(
                "{kanal} Kanalı {ay} {yil} verilerine göre teknik hata oranı {f:error-rate} olarak gerçekleşmiştir.",
                "Kesintiler hariç teknik hata oranı {f:error-rate-excl} olarak hesaplanmaktadır.",
                "{kanal} Kanalından yapılan toplam işlem adedi {f:total-tx} olarak gerçekleşmiştir.",
                "Bir önceki aya göre işlem adedinde {f:tx-increase-pct} {f:tx-increase?artış|azalış} görülmüştür.",
                "Ay içindeki teknik hata adedi {f:error-count} olarak gerçekleşmiştir.",
                "Önceki aya göre teknik hata adedi {d:error-count}, teknik hata oranı {d:error-rate} değişmiştir.",
                "Map yapılmamış hata adedi {f:unmapped-count} olup teknik hataların {f:unmapped-rate} kadarını oluşturmaktadır.",
                "Kota hatası adedi {f:quota-count} olup teknik hataların {f:quota-rate} kadarını oluşturmaktadır.",
                OUTAGE_LINE_TR,
                "Teknik hataların {f:outage-errors} adedi kesinti kaynaklı olup teknik hataların {f:outage-share} kadarını oluşturmaktadır.",
                "SLA taahhüdü kapsamında kritik fonksiyonların SLA oranı {f:sla-rate} (hedef {t:sla-rate}, fark {dt:sla-rate}) ile "
                        + "{f:sla-above?hedef başarıyla tutturulmuştur|hedefin altında kalmıştır}.")).withTiles(DEFAULT_TILES));
        // Üstte kullanıcının GİRDİĞİ veriler, altta OTOMATİK oranlar (kullanıcı kararı 2026-10-16: "kullanıcı adetleri
        // girer, yüzdeleri sistem hesaplar"). Kimlikler önceki varsayılanla aynı: trend, özet ve geçmiş ay ipuçları sürer.
        // Map yapılmamış ve kota hataları (adet + açıklama) teknik hata adedinin hemen ardında girilir (kullanıcı kararı
        // 2026-10-17, 7. sürüm: özet kartındaki gömülü bloklar kaldırıldı — gömme özelliği şablon düzenleyicide duruyor)
        s.add(metrics("summary", "{kanal} Kanalı — {ay} {yil} Verileri", List.of(
                new Field("total-tx", "Toplam işlem adedi", "number", "{kanal} kanalından yapılan toplam işlem"),
                new Field("error-count", "Ay içindeki teknik hata adedi", "number", null),
                new Field("unmapped-count", "Map yapılmamış hata adedi", "number", null),
                new Field("unmapped-note", "Map yapılmamış hatalar hakkında açıklama", "textarea", null),
                new Field("quota-count", "Kota hatası adedi", "number", null),
                new Field("quota-note", "Kota hataları hakkında açıklama", "textarea", null),
                new Field("had-outage", "Dönemde kesinti oldu mu?", "yesno",
                        "“Hayır” işaretlenirse kesinti kaynaklı hata adedi ve kesinti günleri hariç oran istenmez, PDF'e girmez"),
                new Field("outage-errors", "Kesinti kaynaklı teknik hata adedi", "number", null, "had-outage", Calc.issueSum()),
                new Field("sla-rate", "Kritik fonksiyonların SLA oranı", "percent",
                        "SLA taahhüdü kapsamındaki kritik fonksiyonlar (elle girilir)", null, null, DEFAULT_SLA_TARGET, "higher"),
                new Field("sla-above", "SLA hedefin üstünde mi?", "yesno", DEFAULT_HINT_SLA_TR, null, Calc.compare("sla-rate")))));
        s.add(metrics("rates", "{kanal} Kanalı — {ay} {yil} Oranları (otomatik)", List.of(
                new Field("error-rate", "Teknik hata oranı", "percent", null, null, Calc.ratio("error-count", null, "total-tx")),
                new Field("error-rate-excl", "Kesinti günleri hariç teknik hata oranı", "percent", null, "had-outage",
                        Calc.ratio("error-count", "outage-errors", "total-tx")),
                new Field("unmapped-rate", "Map yapılmamış hataların teknik hatalara oranı", "percent", null, null,
                        Calc.ratio("unmapped-count", null, "error-count")),
                new Field("quota-rate", "Kota hatalarının teknik hatalara oranı", "percent", null, null,
                        Calc.ratio("quota-count", null, "error-count")),
                new Field("outage-share", "Kesinti kaynaklı hataların teknik hatalara oranı", "percent", null, "had-outage",
                        Calc.ratio("outage-errors", null, "error-count")),
                new Field("tx-increase", "Önceki aya göre artış var mı?", "yesno", DEFAULT_HINT_INCREASE_TR, null,
                        Calc.increase("total-tx")),
                new Field("tx-increase-pct", "Önceki aya göre değişim oranı", "percent", DEFAULT_HINT_CHANGE_TR, null,
                        Calc.change("total-tx")))));
        // Anomali başlıkları (kullanıcı kararı 2026-10-17: "Anormal Artış Gösteren Hatalar", "{konu}: Hata Artışı"); 2026-10-18:
        // her konuda ne zaman (tarih + saat aralığı), kesinti (ID zorunlu), müşteri etkisi, görseller ve otomatik pay
        s.add(new Section("issues", "issues", "Anormal Artış Gösteren Hatalar", List.of(), List.of(),
                "{konu}: Hata Artışı", "Ne oldu? (zaman, yer, etki)", "Etkilenen müşteri sayısı",
                "Bu konudan kaynaklı teknik hata adedi", null).withOptions(IssueOptions.defaults(false)));
        // SLA erişilebilirlik tablosu ELLE GİRİLMEZ (kullanıcı kararı 2026-10-15): raporlama aracındaki tablonun ekran
        // görüntüsü tam genişlikte (iki kolon) yüklenir — tek görüntü ya da iki ayrı görüntü (ör. iki alt kanal)
        s.add(new Section("sla-shots", "images", "SLA Erişilebilirlik Tablosu", List.of(), List.of(
                new Slot("sla-shot-1", "{kanal} Kanalı SLA Erişilebilirlik Tablosu", "full"),
                new Slot("sla-shot-2", "{kanal} Kanalı SLA Erişilebilirlik Tablosu (ikinci görüntü)", "full")),
                null, null, null, null, null));
        s.add(new Section("trend-note", "text", "Grafikler hakkında", List.of(), List.of(), null, null, null, null,
                "Yıllık trend ve detay grafikleri aşağıda paylaşılmıştır."));
        // Otomatik trend bölümü VARSAYILANDA YOK (kullanıcı kararı 2026-10-16: "bu grafikleri görsel olarak ben sağlayacağım");
        // isteyen ekip şablon düzenleyiciden ekleyebilir
        s.addAll(defaultCharts(false));
        return new Template("tr", "{kanal} Kanalı Teknik Hata Mesajları - {ay} {yil}", List.copyOf(s));
    }

    private static Template defaultsEn() {
        List<Section> s = new ArrayList<>();
        s.add(summary("exec-summary", "Executive Summary", List.of(
                "Based on {month} {year} figures, the {channel} channel's technical error rate was {f:error-rate}.",
                "Excluding outage days, the technical error rate is {f:error-rate-excl}.",
                "Total transactions through {channel} were {f:total-tx}.",
                "Compared with the previous month, transactions show a {f:tx-increase-pct} {f:tx-increase?increase|decrease}.",
                "There were {f:error-count} technical errors in the month.",
                "Compared with the previous month, technical errors changed by {d:error-count} and the technical error rate by {d:error-rate}.",
                "There were {f:unmapped-count} unmapped errors, {f:unmapped-rate} of the technical errors.",
                "There were {f:quota-count} quota errors, {f:quota-rate} of the technical errors.",
                OUTAGE_LINE_EN,
                "{f:outage-errors} technical errors were caused by outages, {f:outage-share} of the technical errors.",
                "Under the SLA commitment the critical functions' SLA rate was {f:sla-rate} (target {t:sla-rate}, difference {dt:sla-rate}), "
                        + "so {f:sla-above?the target was met|the target was missed}.")).withTiles(DEFAULT_TILES));
        s.add(metrics("summary", "{channel} Channel — {month} {year} Figures", List.of(
                new Field("total-tx", "Total transactions", "number", "All transactions made through {channel}"),
                new Field("error-count", "Technical errors in the month", "number", null),
                new Field("unmapped-count", "Unmapped errors", "number", null),
                new Field("unmapped-note", "About the unmapped errors", "textarea", null),
                new Field("quota-count", "Quota errors", "number", null),
                new Field("quota-note", "About the quota errors", "textarea", null),
                new Field("had-outage", "Was there an outage in the period?", "yesno",
                        "If “No”, the outage-caused errors and the rate excluding outage days aren't asked or printed"),
                new Field("outage-errors", "Technical errors caused by outages", "number", null, "had-outage", Calc.issueSum()),
                new Field("sla-rate", "SLA rate of critical functions", "percent",
                        "Critical functions covered by the SLA commitment (entered by hand)", null, null, DEFAULT_SLA_TARGET, "higher"),
                new Field("sla-above", "Above the SLA target?", "yesno", DEFAULT_HINT_SLA_EN, null, Calc.compare("sla-rate")))));
        s.add(metrics("rates", "{channel} Channel — {month} {year} Rates (automatic)", List.of(
                new Field("error-rate", "Technical error rate", "percent", null, null, Calc.ratio("error-count", null, "total-tx")),
                new Field("error-rate-excl", "Technical error rate excluding outage days", "percent", null, "had-outage",
                        Calc.ratio("error-count", "outage-errors", "total-tx")),
                new Field("unmapped-rate", "Share of unmapped errors in technical errors", "percent", null, null,
                        Calc.ratio("unmapped-count", null, "error-count")),
                new Field("quota-rate", "Share of quota errors in technical errors", "percent", null, null,
                        Calc.ratio("quota-count", null, "error-count")),
                new Field("outage-share", "Share of outage-caused errors in technical errors", "percent", null, "had-outage",
                        Calc.ratio("outage-errors", null, "error-count")),
                new Field("tx-increase", "Increase compared with the previous month?", "yesno", DEFAULT_HINT_INCREASE_EN, null,
                        Calc.increase("total-tx")),
                new Field("tx-increase-pct", "Change compared with the previous month", "percent", DEFAULT_HINT_CHANGE_EN, null,
                        Calc.change("total-tx")))));
        s.add(new Section("issues", "issues", "Errors With an Abnormal Increase", List.of(), List.of(),
                "{topic}: Error Increase", "What happened? (when, where, impact)", "Affected customers",
                "Technical errors caused by this topic", null).withOptions(IssueOptions.defaults(true)));
        s.add(new Section("sla-shots", "images", "SLA Availability Table", List.of(), List.of(
                new Slot("sla-shot-1", "{channel} Channel SLA Availability Table", "full"),
                new Slot("sla-shot-2", "{channel} Channel SLA Availability Table (second screenshot)", "full")),
                null, null, null, null, null));
        s.add(new Section("trend-note", "text", "About the charts", List.of(), List.of(), null, null, null, null,
                "The yearly trend and detail charts are shared below."));
        s.addAll(defaultCharts(true));
        return new Template("en", "{channel} Channel Technical Error Messages - {month} {year}", List.copyOf(s));
    }

    /**
     * Varsayılan grafik bölümleri (kullanıcı kararı 2026-10-16: "Grafikler hakkında" altında YALNIZ iki görsel bölümü —
     * son 12 ayın yıllık göstergeleri ve raporun ayının günlük göstergeleri; düzen ve genişlikler kullanıcının verdiği gibi).
     * Kimlikler eski varsayılanda aynı anlamdaki yuvanınkiyle aynı (şablon yenilenirken görsel taşınır); anlamı değişen
     * yuvanın kimliği yeni. Göç ({@link TechErrorCalcMigration}) eski varsayılan grafik bölümlerini bununla değiştirir.
     */
    static List<Section> defaultCharts(boolean en) {
        if (en) {
            return List.of(
                    images("charts", "12-Month Summaries - Yearly Indicators",
                            new Slot("annual-summary", "Annual Operations and Error Distribution Summary (Last 12 Months)", "half"),
                            new Slot("monthly-tx", "Total Operations (Last 12 Months)", "half"),
                            new Slot("annual-tech-rate", "Technical/Business Error Rate Trend (Last 12 Months)", "full"),
                            new Slot("quota-unmapped-monthly", "Quota & Unmapped Errors (Last 12 Months)", "full"),
                            new Slot("tech-ratio-monthly", "Technical Errors as a Share of All Operations (Last 12 Months)", "full"),
                            new Slot("annual-table", "Operations and Error Summary Table by Department and Directorate (Last 12 Months)", "full"),
                            new Slot("channel-tech-errors", "Technical Errors by Channel (Last 12 Months)", "half"),
                            new Slot("channel-business-errors", "Business Errors by Channel (Last 12 Months)", "half")),
                    images("charts-daily", "{month} {year} Summaries - Daily Indicators",
                            new Slot("month-summary", "{month} {year} Operations and Error Distribution Summary", "half"),
                            new Slot("daily-tx", "{month} {year} Total Operations (Daily)", "half"),
                            new Slot("month-tech-counts", "{month} {year} Technical Errors by Directorate", "half"),
                            new Slot("month-business-counts", "{month} {year} Business Errors by Directorate", "half"),
                            new Slot("daily-rate-trend", "{month} {year} Technical/Business Error Rate Trend (Daily)", "full"),
                            new Slot("daily-quota-unmapped", "{month} {year} Quota & Unmapped Errors (Daily)", "full"),
                            new Slot("tech-ratio", "{month} {year} Technical Errors as a Share of All Operations (Daily)", "full")));
        }
        return List.of(
                images("charts", "12 Aylık Özetler - Yıllık Göstergeler",
                        new Slot("annual-summary", "Yıllık Operasyon ve Hata Dağılım Özeti (Son 12 Ay)", "half"),
                        new Slot("monthly-tx", "Toplam Operasyon Adetleri (Son 12 Ay)", "half"),
                        new Slot("annual-tech-rate", "Teknik/Business Hata Oranı Trendi (Son 12 Ay)", "full"),
                        new Slot("quota-unmapped-monthly", "Kota & Maplenmemiş Hata Adetleri (Son 12 Ay)", "full"),
                        new Slot("tech-ratio-monthly", "Teknik Hataların Tüm Operasyonlara Oranı (Son 12 Ay)", "full"),
                        new Slot("annual-table", "Bölüm ve Müdürlük Bazlı Toplam Operasyon ve Hata Özet Tablosu (Son 12 Ay)", "full"),
                        new Slot("channel-tech-errors", "Kanal Bazında Teknik Hata Adetleri (Son 12 Ay)", "half"),
                        new Slot("channel-business-errors", "Kanal Bazında Business Hata Adetleri (Son 12 Ay)", "half")),
                images("charts-daily", "{ay} {yil} Özetler - Günlük Göstergeler",
                        new Slot("month-summary", "{ay} {yil} Operasyon ve Hata Dağılım Özeti", "half"),
                        new Slot("daily-tx", "{ay} {yil} Toplam Operasyon Adetleri (Günlük)", "half"),
                        new Slot("month-tech-counts", "{ay} {yil} Müdürlük Bazında Teknik Hata Adetleri", "half"),
                        new Slot("month-business-counts", "{ay} {yil} Müdürlük Bazında Business Hata Adetleri", "half"),
                        new Slot("daily-rate-trend", "{ay} {yil} Teknik/Business Hata Oranı Trendi (Günlük)", "full"),
                        new Slot("daily-quota-unmapped", "{ay} {yil} Kota & Maplenmemiş Hata Adetleri (Günlük)", "full"),
                        new Slot("tech-ratio", "{ay} {yil} Teknik Hataların Tüm Operasyonlara Oranı (Günlük)", "full")));
    }

    private static Section images(String id, String title, Slot... slots) {
        return new Section(id, "images", title, List.of(), List.of(slots), null, null, null, null, null);
    }

    private static Section metrics(String id, String title, List<Field> fields) {
        return new Section(id, "metrics", title, fields, List.of(), null, null, null, null, null);
    }

    private static Section summary(String id, String title, List<String> lines) {
        return new Section(id, "summary", title, List.of(), List.of(), null, null, null, null, null, lines, List.of(), List.of());
    }

    // ── Metin yardımcıları ───────────────────────────────────────────────────────────────────────────

    private static String where(int si) {
        return Msg.t(si + ". bölüm: ", "Section " + si + ": ");
    }

    static FieldValidationException invalid(String msg) {
        return new FieldValidationException("template", msg);
    }

    static String str(Object o) {
        return o == null ? null : String.valueOf(o).trim();
    }

    /** Tek satır: denetim karakterleri ve satır sonları boşluğa döner. */
    static String line(Object o) {
        if (o == null) return "";
        String s = String.valueOf(o);
        StringBuilder b = new StringBuilder(Math.min(s.length(), 4096));
        for (int i = 0; i < s.length() && b.length() < 4096; i++) {
            char c = s.charAt(i);
            b.append(Character.isISOControl(c) ? ' ' : c);
        }
        return b.toString().replaceAll(" {2,}", " ").trim();
    }

    /**
     * Çok satır: \n korunur, diğer denetim karakterleri düşer, \r\n → \n. Satır BAŞINDAKİ sekme iki boşluk olur (zengin
     * metinde bir alt düzey — ekrandaki önizleme sekmeyi de iki boşluk sayar; inceleme 2026-10-14: Word / Outlook'tan
     * yapıştırılan "\t- madde" önizlemede alt madde, PDF'te üst madde çıkıyordu); satır içindeki sekme tek boşluk.
     */
    static String multiline(Object o) {
        if (o == null) return "";
        String s = String.valueOf(o).replace("\r\n", "\n").replace('\r', '\n');
        // Tarama sınırı en uzun izinli metin (çözülmüş metin bölümü, 12 000) + pay: üstünü çağıran sınır denetimi yakalar
        StringBuilder b = new StringBuilder(Math.min(s.length(), MAX_RESOLVED_TEXT + 64));
        boolean lineStart = true;
        for (int i = 0; i < s.length() && b.length() <= MAX_RESOLVED_TEXT + 32; i++) {
            char c = s.charAt(i);
            if (c == '\t') {
                b.append(lineStart ? "  " : " ");
                continue;
            }
            if (c == '\n' || !Character.isISOControl(c)) b.append(c);
            lineStart = c == '\n' || (lineStart && c == ' ');
        }
        // Baştaki BOŞ satırlar ve sondaki boşluk düşer; ilk dolu satırın girintisi KALIR ("  - alt madde" ile başlayan
        // açıklama PDF'te de alt madde — eskiden strip() onu üst maddeye çeviriyordu)
        String out = b.toString();
        int from = 0;
        for (int k = 0; k < out.length(); ) {
            int nl = out.indexOf('\n', k);
            int end = nl < 0 ? out.length() : nl;
            if (!TechErrorRichText.blank(out.substring(k, end))) { from = k; break; }
            if (nl < 0) { from = out.length(); break; }
            k = nl + 1;
            from = k;
        }
        return out.substring(from).stripTrailing();
    }

    private static String cut(String s, int max, boolean strict, String msg) {
        if (s == null) return "";
        if (s.length() <= max) return s;
        if (strict) throw invalid(msg);
        return s.substring(0, max);
    }
}
