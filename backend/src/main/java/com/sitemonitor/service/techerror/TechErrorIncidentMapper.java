package com.sitemonitor.service.techerror;

import com.sitemonitor.model.IncidentRecord;
import com.sitemonitor.service.techerror.TechErrorTemplate.Section;
import com.sitemonitor.service.techerror.TechErrorTemplate.Template;
import com.sitemonitor.service.techerror.TechErrorValues.Issue;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.*;

import static com.sitemonitor.service.techerror.TechErrorIncidentLinks.*;

/**
 * Olay kaydı → anomali konusu alan eşlemesi (2026-11-20; SAF — veritabanına dokunmaz, doğruluk tablosuyla sınanır). Saat
 * dilimi Europe/Istanbul ({@link TechErrorReportService#ZONE}); olay zamanları UTC metin — ilk 19 karakter okunur
 * ({@code yyyy-MM-ddTHH:mm} de kabul edilir), okunamayan = boş.
 *
 * <p>Gruplar ve kurallar sözleşmede ({@code olay-ice-alma-api.md}); özet: konu = başlık (tek satır, ≤ 120, kelime
 * sınırında kırpılır); açıklama = seçilen parçalar (kök neden, iş etkisi, çözüm, teknik açıklama) kalın başlıklarla; tarih
 * yalnız raporun ayı içindeyse; saat aralığı yalnız tarih yazıldıysa ve aynı gün / ertesi gün (≤ 24 sa) kuralına uyuyorsa;
 * hata adedi; kesinti (Evet + ID / Hayır / cevapsız); müşteri etkisi (sayı > 0 → Evet, 0 → Hayır).
 *
 * <p>Bölümün sormadığı soruların değerleri {@link TechErrorValues#conform} ile düşer; o soruların notları da yazılmaz.
 */
public final class TechErrorIncidentMapper {

    private TechErrorIncidentMapper() {}

    /** Açıklamanın sınırı (konunun katı kuralı, {@link TechErrorValues#MAX_LONG_TEXT}). */
    static final int MAX_DESCRIPTION = TechErrorValues.MAX_LONG_TEXT;
    static final int MAX_TOPIC = TechErrorValues.MAX_TOPIC;
    private static final DateTimeFormatter DMY_HM = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm");

    /**
     * Eşlemenin girdisi (olay kaydının ilgili alanları). İlk 13 bileşen eşlemenin alan gruplarını besler; sonrakiler
     * (2026-12-24) yalnız "Olay bilgileri" parçalarının satırlarını ({@link TechErrorIncidentLinks#FACT_PARTS}).
     */
    public record Source(Long id, String title, String occurredAt, String resolvedAt, Long techErrorCount, Boolean outageRelated,
                         String outageId, Integer affectedCustomers, String rcaSummary, String businessImpact,
                         String resolutionSteps, String description, String updatedAt,
                         String detectedAt, Integer durationMinutes, Integer affectedTransactions, String severity, String status,
                         String category, String service, String channel, String affectedServices, String affectedApp,
                         String affectedSystems, String errorCode, String functionCode, String channelCode, String problemTypes,
                         String tags, Boolean slaBreached, Double errorBudgetBurnPct) {

        /** Eski 13 bileşenli kurucu (olay bilgileri alanları boş). */
        public Source(Long id, String title, String occurredAt, String resolvedAt, Long techErrorCount, Boolean outageRelated,
                      String outageId, Integer affectedCustomers, String rcaSummary, String businessImpact,
                      String resolutionSteps, String description, String updatedAt) {
            this(id, title, occurredAt, resolvedAt, techErrorCount, outageRelated, outageId, affectedCustomers, rcaSummary,
                    businessImpact, resolutionSteps, description, updatedAt, null, null, null, null, null, null, null, null,
                    null, null, null, null, null, null, null, null, null, null);
        }

        public static Source of(IncidentRecord e) {
            return new Source(e.getId(), e.getTitle(), e.getOccurredAt(), e.getResolvedAt(), e.getTechErrorCount(),
                    e.getOutageRelated(), e.getOutageId(), e.getAffectedCustomers(), e.getRcaSummary(), e.getBusinessImpact(),
                    e.getResolutionSteps(), e.getDescription(), e.getUpdatedAt(), e.getDetectedAt(), e.getDurationMinutes(),
                    e.getAffectedTransactions(), e.getSeverity(), e.getStatus(), e.getCategory(), e.getService(),
                    e.getChannel(), e.getAffectedServices(), e.getAffectedApp(), e.getAffectedSystems(), e.getErrorCode(),
                    e.getFunctionCode(), e.getChannelCode(), e.getProblemTypes(), e.getTags(), e.getSlaBreached(),
                    e.getErrorBudgetBurnPct());
        }
    }

    /**
     * Eşleme sonucu. {@code issue}: eşlenmiş değerler BÖLÜMÜN sorularına uydurulmuş ({@link TechErrorValues#conform}) hâlde;
     * {@code notes}: not kodları; {@code hidden}: "müşteri etkisi yok → konu rapora girmez" bölümünde Hayır;
     * {@code dateOutsideMonth}: olayın tarihi ayın dışında (önce ya da sonra) — senkron, konuda tarih varken boş tarihi yazmaz.
     */
    public record Result(Issue issue, List<String> notes, boolean hidden, boolean dateOutsideMonth) { }

    /** Olayı {@code section} bölümünün {@code issueId} kimlikli konusu olarak eşler. {@code parts}: açıklama parçaları (null = varsayılan). */
    public static Result map(Source src, Section section, Template t, YearMonth period, Collection<String> parts, String issueId) {
        TechErrorTemplate.IssueOptions o = section.opts();
        boolean en = t.en();
        LinkedHashSet<String> notes = new LinkedHashSet<>();

        // ── Konu ──
        String topic = TechErrorTemplate.line(src.title());
        if (topic.length() > MAX_TOPIC) {
            topic = clipWords(topic, MAX_TOPIC);
            notes.add(N_TOPIC_CLIPPED);
        }

        // ── Ne zaman? ──
        ZonedDateTime occurred = parse(src.occurredAt());
        ZonedDateTime resolved = parse(src.resolvedAt());
        String date = null, start = null, end = null;
        boolean nextDay = false, outside = false;
        String startedLine = null;
        if (occurred != null) {
            LocalDate d = occurred.toLocalDate();
            YearMonth ym = YearMonth.from(d);
            if (ym.equals(period)) {
                date = d.toString();
                String[] range = timeRange(occurred, resolved);
                if (range == null) {
                    if (o.askTime()) notes.add(N_TIME_UNKNOWN);
                } else {
                    start = range[0];
                    end = range[1];
                    nextDay = "1".equals(range[2]);
                }
            } else {
                outside = true;
                // Başlangıç satırı bölüm zaman sorusunu sorsa da sormasa da yazılır (inceleme 2026-11-20) — açıklamada en az
                // bir parça varsa (yalnız bu satırdan oluşan açıklama yazılmaz); notlar yalnız sorulan soru için
                if (ym.isBefore(period)) {
                    startedLine = (en ? "Start: " : "Başlangıç: ") + DMY_HM.format(occurred.toLocalDateTime());
                    if (o.askTime()) notes.add(N_STARTED_BEFORE_MONTH);
                } else if (o.askTime()) {
                    notes.add(N_DATE_OUTSIDE_MONTH);
                }
            }
        } else if (o.askTime()) {
            notes.add(N_TIME_UNKNOWN);
        }

        // ── Açıklama ──
        Desc desc = description(src, parts, en, startedLine);
        if (desc.clipped()) notes.add(N_DESCRIPTION_CLIPPED);

        // ── Hata adedi ──
        Number errors = src.techErrorCount() == null || src.techErrorCount() < 0 ? null : src.techErrorCount();

        // ── Kesinti ──
        Boolean outage = null;
        String outageId = null;
        if (Boolean.TRUE.equals(src.outageRelated())) {
            String id = TechErrorTemplate.line(src.outageId());
            if (id.length() > TechErrorValues.MAX_OUTAGE_ID) id = id.substring(0, TechErrorValues.MAX_OUTAGE_ID).trim();
            if (!id.isEmpty()) {
                outage = true;
                outageId = id;
            } else if (o.askOutage()) {
                notes.add(N_OUTAGE_ID_MISSING);
            }
        } else if (Boolean.FALSE.equals(src.outageRelated())) {
            outage = false;
        }

        // ── Müşteri etkisi ──
        Boolean impact = null;
        Number customers = null;
        Integer ac = src.affectedCustomers();
        if (ac != null && ac >= 0) {
            if (o.askImpact()) {
                if (ac > 0) {
                    impact = true;
                    customers = ac.longValue();
                } else {
                    impact = false;
                }
            } else {
                customers = ac.longValue();
            }
        }

        String title = TechErrorIncidentLinks.autoTitle(section.itemTitle(), topic);
        Issue raw = new Issue(issueId, topic, title, true, desc.text(), customers, errors, date, start, end, nextDay, outage,
                outageId, impact, Map.of(), null);
        Issue conformed = TechErrorValues.conform(List.of(raw), section).get(0);
        boolean hidden = o.hideTopic() && Boolean.FALSE.equals(conformed.impact());
        if (hidden) notes.add(N_WILL_BE_HIDDEN);
        List<String> ordered = new ArrayList<>();
        for (String n : NOTE_CODES) if (notes.contains(n)) ordered.add(n);
        return new Result(conformed, List.copyOf(ordered), hidden, outside);
    }

    /**
     * Saat aralığı {@code [başlangıç, bitiş, ertesiGün("1"/"0")]} ya da {@code null} (bilinmiyor): çözülmemiş, çözüm başlangıçtan
     * önce, dakikaya yuvarlanınca eşit, 24 saatten uzun ya da ertesi günden sonra biten.
     */
    static String[] timeRange(ZonedDateTime occurred, ZonedDateTime resolved) {
        if (occurred == null || resolved == null || resolved.isBefore(occurred)) return null;
        ZonedDateTime s = occurred.truncatedTo(ChronoUnit.MINUTES);
        ZonedDateTime e = resolved.truncatedTo(ChronoUnit.MINUTES);
        long minutes = Duration.between(s, e).toMinutes();
        if (minutes <= 0 || minutes > 24 * 60) return null;
        String hs = s.toLocalTime().toString().substring(0, 5);
        String he = e.toLocalTime().toString().substring(0, 5);
        LocalDate ds = s.toLocalDate(), de = e.toLocalDate();
        if (de.equals(ds) && he.compareTo(hs) > 0) return new String[]{ hs, he, "0" };
        if (de.equals(ds.plusDays(1)) && he.compareTo(hs) <= 0) return new String[]{ hs, he, "1" };
        return null;
    }

    /** UTC metin zamanı → Istanbul; ilk 19 karakter ({@code yyyy-MM-ddTHH:mm:ss}) ya da 16 karakter ({@code …THH:mm}). */
    static ZonedDateTime parse(String s) {
        if (s == null) return null;
        String t = s.trim();
        if (t.length() >= 19) t = t.substring(0, 19);
        else if (t.length() == 16) t = t + ":00";
        else return null;
        if (t.charAt(10) == ' ') t = t.substring(0, 10) + "T" + t.substring(11);
        try {
            return LocalDateTime.parse(t).atZone(ZoneOffset.UTC).withZoneSameInstant(TechErrorReportService.ZONE);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    /** {@code max} karaktere kelime sınırında kırpar ve "…" ekler (sonuç ≤ max). Kelime sınırı yoksa düz keser. */
    static String clipWords(String s, int max) {
        if (s.length() <= max) return s;
        int limit = max - 1;                                      // "…" için yer
        int cut = -1;
        for (int k = limit; k > limit / 2; k--) {
            if (k < s.length() && s.charAt(k) == ' ') {
                cut = k;
                break;
            }
        }
        String head = cut > 0 ? s.substring(0, cut) : s.substring(0, limit);
        if (!head.isEmpty() && Character.isHighSurrogate(head.charAt(head.length() - 1))) head = head.substring(0, head.length() - 1);
        return head.strip() + "…";
    }

    record Desc(String text, boolean clipped) { }

    /**
     * Seçilen parçalar sırayla: önce seçili olay bilgileri tek bir "Olay bilgileri" bloğunda (her parça bir madde satırı,
     * değeri olmayan parça satır yazmaz), sonra metin parçaları kalın başlık satırı + dönüştürülmüş metinle; 10 000'e satır
     * sınırında kırpılır. Zaman çizelgesi satırı yazıldıysa "Başlangıç" satırı yazılmaz (oluş zamanı zaten oradadır).
     */
    static Desc description(Source src, Collection<String> parts, boolean en, String startedLine) {
        Set<String> chosen = parts == null ? new HashSet<>(DEFAULT_PARTS) : new HashSet<>(parts);
        List<String> blocks = new ArrayList<>();
        boolean clipped = false;
        List<String> facts = new ArrayList<>();
        boolean timelineWritten = false;
        for (String p : FACT_PARTS) {
            if (!chosen.contains(p)) continue;
            String line = factLine(p, src, en);
            if (line == null) continue;
            facts.add("- " + line);
            if (P_TIMELINE.equals(p)) timelineWritten = true;
        }
        if (!facts.isEmpty()) blocks.add("**" + (en ? "Incident facts" : "Olay bilgileri") + "**\n" + String.join("\n", facts));
        if (timelineWritten) startedLine = null;
        for (String p : TEXT_PARTS) {
            if (!chosen.contains(p)) continue;
            String md = switch (p) {
                case P_RCA -> src.rcaSummary();
                case P_IMPACT -> src.businessImpact();
                case P_RESOLUTION -> src.resolutionSteps();
                default -> src.description();
            };
            TechErrorIncidentText.Converted c = TechErrorIncidentText.convert(md);
            if (c.inputClipped()) clipped = true;
            String body = TechErrorTemplate.multiline(c.text());
            if (TechErrorRichText.blank(body)) continue;
            blocks.add("**" + heading(p, en) + "**\n" + body);
        }
        // Başlangıç satırı yalnız açıklamada bir parça varsa (bütün parçalar boş → açıklama boş, sözleşme)
        if (startedLine != null && !blocks.isEmpty()) blocks.add(0, startedLine);
        String all = String.join("\n\n", blocks);
        if (all.length() > MAX_DESCRIPTION) {
            // Satır sınırında kes; son satır sınırı çok gerideyse (tek uzun paragraf) metni kaybetmemek için düz kes
            int cut = all.lastIndexOf('\n', MAX_DESCRIPTION);
            all = cut > MAX_DESCRIPTION / 2 ? all.substring(0, cut) : hardCut(all, MAX_DESCRIPTION);
            clipped = true;
        }
        all = TechErrorTemplate.multiline(all);
        if (all.length() > MAX_DESCRIPTION) {
            all = hardCut(all, MAX_DESCRIPTION);
            clipped = true;
        }
        return new Desc(all.stripTrailing(), clipped);
    }

    /** {@code max} karakterde keser; vekil çifti bölünmez. */
    private static String hardCut(String s, int max) {
        if (s.length() <= max) return s;
        int cut = max;
        if (Character.isHighSurrogate(s.charAt(cut - 1))) cut--;
        return s.substring(0, cut);
    }

    /** Parçanın kalın başlığı (şablon dilinde). */
    static String heading(String part, boolean en) {
        return switch (part) {
            case P_RCA -> en ? "Root cause" : "Kök neden";
            case P_IMPACT -> en ? "Business impact" : "İş etkisi";
            case P_RESOLUTION -> en ? "Resolution" : "Çözüm";
            default -> en ? "Technical description" : "Teknik açıklama";
        };
    }

    /** Olay bilgileri satırında tek bir metin değerinin üst sınırı (alan sütunları en çok 500). */
    static final int MAX_FACT_VALUE = 300;

    /**
     * Bir olay bilgileri parçasının madde satırı (başında "- " yok) ya da değeri yoksa {@code null}. Etiketler olay formundaki
     * adlarla aynı, şablon dilinde; sayılar şablon dilinin biçiminde; metin değerleri tek satır, kalın işaretleri etkisiz.
     */
    static String factLine(String part, Source src, boolean en) {
        String lang = en ? "en" : "tr";
        List<String> items = new ArrayList<>();
        switch (part) {
            case P_ERRORS -> {
                Long n = src.techErrorCount();
                if (n != null && n >= 0) items.add((en ? "Technical errors: " : "Teknik hata adedi: ") + "**" + TechErrorFormat.count(n, lang) + "**");
            }
            case P_CUSTOMERS -> {
                Integer c = src.affectedCustomers(), tx = src.affectedTransactions();
                if (c != null && c >= 0) items.add((en ? "Affected customers: " : "Etkilenen müşteri: ") + TechErrorFormat.count(c, lang));
                if (tx != null && tx >= 0) items.add((en ? "Affected transactions: " : "Etkilenen işlem: ") + TechErrorFormat.count(tx, lang));
            }
            case P_TIMELINE -> {
                ZonedDateTime occurred = parse(src.occurredAt()), detected = parse(src.detectedAt()), resolved = parse(src.resolvedAt());
                if (occurred != null) items.add((en ? "Occurred: " : "Oluş: ") + DMY_HM.format(occurred.toLocalDateTime()));
                if (detected != null) items.add((en ? "Detected: " : "Tespit: ") + DMY_HM.format(detected.toLocalDateTime()));
                if (resolved != null) items.add((en ? "Resolved: " : "Çözülme: ") + DMY_HM.format(resolved.toLocalDateTime()));
                else if (occurred != null) items.add(en ? "Resolved: not yet" : "Çözülme: henüz çözülmedi");
                Integer minutes = src.durationMinutes();
                if ((minutes == null || minutes < 0) && occurred != null && resolved != null && !resolved.isBefore(occurred)) {
                    long m = Duration.between(occurred, resolved).toMinutes();
                    minutes = m > Integer.MAX_VALUE ? null : (int) m;
                }
                if (minutes != null && minutes >= 0 && (occurred != null || resolved != null)) {
                    items.add((en ? "Duration: " : "Süre: ") + durationText(minutes, en));
                }
            }
            case P_OUTAGE -> {
                if (Boolean.TRUE.equals(src.outageRelated())) {
                    String id = value(src.outageId());
                    items.add((en ? "Outage-related: Yes" : "Kesinti kaynaklı: Evet")
                            + (id == null ? "" : (en ? " (Outage ID: " : " (Kesinti ID: ") + id + ")"));
                } else if (Boolean.FALSE.equals(src.outageRelated())) {
                    items.add(en ? "Outage-related: No" : "Kesinti kaynaklı: Hayır");
                }
            }
            case P_CLASSIFICATION -> {
                String sev = severityText(src.severity(), en), st = statusText(src.status(), en), cat = categoryText(src.category(), en);
                if (sev != null) items.add((en ? "Severity: " : "Önem: ") + sev);
                if (st != null) items.add((en ? "Status: " : "Durum: ") + st);
                if (cat != null) items.add((en ? "Category: " : "Kategori: ") + cat);
            }
            case P_SERVICES -> {
                add(items, en ? "Service / Domain" : "Servis / Domain", list(src.service()));
                add(items, en ? "Channel" : "Kanal", list(src.channel()));
                add(items, en ? "Affected services" : "Etkilenen servisler", list(src.affectedServices()));
                add(items, en ? "Affected application" : "Etkilenen uygulama", list(src.affectedApp()));
                add(items, en ? "Affected systems" : "Etkilenen sistemler", list(src.affectedSystems()));
            }
            case P_CODES -> {
                add(items, en ? "Error code" : "Hata kodu", value(src.errorCode()));
                add(items, en ? "Function code" : "Fonksiyon kodu", value(src.functionCode()));
                add(items, en ? "Channel code" : "Kanal kodu", value(src.channelCode()));
            }
            case P_TYPES -> {
                add(items, en ? "Problem types" : "Problem tipi", list(src.problemTypes()));
                add(items, en ? "Tags" : "Etiketler", list(src.tags()));
            }
            case P_SLA -> {
                // SLA sütunu varsayılanı false: "ihlal yok" kanıtlanamaz, yalnız ihlal yazılır (olay e-postasının kuralı)
                if (Boolean.TRUE.equals(src.slaBreached())) items.add(en ? "SLA breached" : "SLA ihlal edildi");
                Double b = src.errorBudgetBurnPct();
                if (b != null && Double.isFinite(b) && b >= 0) {
                    items.add((en ? "Error budget burn: " : "Hata bütçesi tüketimi: ") + TechErrorFormat.percent(b, en));
                }
            }
            default -> { }
        }
        return items.isEmpty() ? null : String.join(" · ", items);
    }

    private static void add(List<String> items, String label, String value) {
        if (value != null) items.add(label + ": " + value);
    }

    /** Tek satırlık metin değeri (kalın işaretleri etkisiz, ≤ {@link #MAX_FACT_VALUE}); boşsa {@code null}. */
    static String value(String raw) {
        if (raw == null) return null;
        String v = TechErrorSummary.neutral(TechErrorTemplate.line(raw)).strip();
        if (v.isEmpty()) return null;
        return v.length() > MAX_FACT_VALUE ? clipWords(v, MAX_FACT_VALUE) : v;
    }

    /** Virgüllü liste değeri: öğeler kırpılır, boşlar ve tekrarlar atılır, ", " ile birleşir; boşsa {@code null}. */
    static String list(String raw) {
        if (raw == null || raw.isBlank()) return null;
        LinkedHashSet<String> out = new LinkedHashSet<>();
        int n = 0;
        for (String part : raw.split(",", 101)) {
            if (++n > 100) break;
            String v = part.strip();
            if (!v.isEmpty()) out.add(v);
        }
        return out.isEmpty() ? null : value(String.join(", ", out));
    }

    /** Süre metni: "1 gün 2 sa 15 dk" / "1 d 2 h 15 min" — sıfır parçalar yazılmaz, 0 → "0 dk". */
    static String durationText(int minutes, boolean en) {
        int d = minutes / (24 * 60), h = (minutes % (24 * 60)) / 60, m = minutes % 60;
        List<String> p = new ArrayList<>();
        if (d > 0) p.add(d + (en ? " d" : " gün"));
        if (h > 0) p.add(h + (en ? " h" : " sa"));
        if (m > 0 || p.isEmpty()) p.add(m + (en ? " min" : " dk"));
        return String.join(" ", p);
    }

    static String severityText(String code, boolean en) {
        if (code == null) return null;
        return switch (code.strip().toUpperCase(Locale.ROOT)) {
            case "CRITICAL" -> en ? "Critical" : "Kritik";
            case "HIGH" -> en ? "High" : "Yüksek";
            case "MEDIUM" -> en ? "Medium" : "Orta";
            case "LOW" -> en ? "Low" : "Düşük";
            default -> null;
        };
    }

    static String statusText(String code, boolean en) {
        if (code == null) return null;
        return switch (code.strip().toUpperCase(Locale.ROOT)) {
            case "OPEN" -> en ? "Open" : "Açık";
            case "INVESTIGATING" -> en ? "Investigating" : "İnceleniyor";
            case "MITIGATED" -> en ? "Mitigated" : "Hafifletildi";
            case "RESOLVED" -> en ? "Resolved" : "Çözüldü";
            default -> null;
        };
    }

    static String categoryText(String code, boolean en) {
        if (code == null) return null;
        return switch (code.strip().toUpperCase(Locale.ROOT)) {
            case "DATABASE" -> en ? "Database" : "Veritabanı";
            case "NETWORK" -> en ? "Network" : "Ağ";
            case "CERTIFICATE" -> en ? "Certificate" : "Sertifika";
            case "APPLICATION" -> en ? "Application" : "Uygulama";
            case "INFRASTRUCTURE" -> en ? "Infrastructure" : "Altyapı";
            case "OTHER" -> en ? "Other" : "Diğer";
            default -> null;
        };
    }

    /** Önizlemenin açıklama özeti: ≤ 600 karakter. */
    public static String preview(String description) {
        if (description == null) return "";
        if (description.length() <= 600) return description;
        String head = description.substring(0, 599);
        if (Character.isHighSurrogate(head.charAt(head.length() - 1))) head = head.substring(0, 598);
        return head + "…";
    }
}
