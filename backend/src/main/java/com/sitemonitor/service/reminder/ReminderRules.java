package com.sitemonitor.service.reminder;

import com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException;
import com.sitemonitor.service.IncidentService;
import com.sitemonitor.util.Msg;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;

/**
 * Hatırlatmaların SAF kuralları (2026-12-11, Hatırlatmalar modülü) — sınırlar, alan doğrulaması, tekrar hesabı ve
 * "şu an hangi bildirim düşer" planı. Veritabanı / Spring yok; kurallar tablo testleriyle pinlenir ({@code ReminderRulesTest}).
 *
 * <p><b>Bitiş anı</b>: {@code due_date} (İstanbul günü) + {@code due_time} (HH:mm; yoksa gönderim saati ayarı). Tarihsiz
 * hatırlatmada bitiş anı yoktur (yalnız yıllık geçerlilik sorusu).
 *
 * <p><b>Tekrar kuralı</b>: tamamlanınca sonraki hedef, ilk hedef tarihinden (çapa) ileri doğru ızgaranın (çapa + k × aralık)
 * <b>tamamlanan hedeften VE bugünden sonraki ilk</b> tarihidir; tamamlanma anı hesaba girmez (erken tamamlanan yıllık
 * hatırlatma sonraki yılın aynı gününe, geç tamamlanan geçmişte kalan dönemleri atlayıp ilk GELECEK ızgara tarihine gider).
 * Her tarih çapadan hesaplanır (31 Ocak + 1 ay = 28/29 Şubat, + 2 ay = 31 Mart). Saat korunur.
 *
 * <p><b>Bildirim zinciri</b> (seçilen SAATTE): ön uyarı L gün önce aynı saatte, hedef anı, sonra her gün aynı saatte geciken
 * hatırlatması; yalnız {@code scheduled_at}'tan sonraki anlar uygundur (yeni / değişen hedef eski anları göndermez) ve her
 * turda EN SON uygun an seçilir — pod kapalıyken kaçırılan bildirim döndüğünde bir kez gönderilir, sel olmaz. Takım
 * hatırlatması hedeften {@value #ESCALATE_AFTER_DAYS} gün sonra hâlâ açıksa yöneticiye ayrı zincir; son teyitten
 * {@value #VALIDITY_DAYS} gün sonra "hâlâ geçerli mi" sorusu.
 */
public final class ReminderRules {

    private ReminderRules() { }

    public static final ZoneId ZONE = ZoneId.of("Europe/Istanbul");

    public static final String OWNER_TEAM = "TEAM";
    public static final String OWNER_USER = "USER";

    public static final String STATUS_ACTIVE = "ACTIVE";
    public static final String STATUS_DONE = "DONE";

    public static final String REPEAT_NONE = "NONE";
    public static final String REPEAT_MONTH = "MONTH";
    public static final String REPEAT_YEAR = "YEAR";
    public static final List<String> REPEAT_UNITS = List.of(REPEAT_NONE, REPEAT_MONTH, REPEAT_YEAR);

    public static final String PRIORITY_NONE = "NONE";
    /** Öncelik sırası kalıcı (sıralama: yüksek önce). */
    public static final List<String> PRIORITIES = List.of("NONE", "LOW", "MEDIUM", "HIGH");

    /** Liste renk paleti — kalıcı anahtarlar (istemci tema-okunur karşılıkları çizer). */
    public static final List<String> COLORS = List.of("blue", "green", "amber", "red", "violet", "teal", "pink", "slate");

    /** Bildirim türleri — kalıcı adlar ({@code reminder_notices.kind}). */
    public static final String KIND_PRE = "PRE";
    public static final String KIND_DUE = "DUE";
    public static final String KIND_OVERDUE = "OVERDUE";
    public static final String KIND_ESCALATE = "ESCALATE";
    public static final String KIND_VALIDITY = "VALIDITY";
    public static final List<String> KINDS = List.of(KIND_PRE, KIND_DUE, KIND_OVERDUE, KIND_ESCALATE, KIND_VALIDITY);

    public static final int MAX_TITLE = 200;
    public static final int MAX_NOTES = 4000;
    public static final int MAX_URL = 2000;
    public static final int MAX_NOTE = 1000;
    public static final int MAX_TAGS = 20;
    public static final int MAX_TAG_LEN = 50;
    public static final int MAX_SUBTASKS = 50;
    public static final int MAX_SUBTASK_TITLE = 200;
    public static final int MAX_LEAD_VALUES = 6;
    public static final int MAX_LEAD_DAYS = 3650;
    public static final List<Integer> DEFAULT_LEADS = List.of(90, 30, 7);
    public static final int MAX_EVERY_MONTHS = 120;
    public static final int MAX_EVERY_YEARS = 50;
    public static final int MAX_PER_TEAM = 500;
    public static final int MAX_PER_USER = 200;
    public static final int MAX_LISTS = 50;
    public static final int MAX_LIST_NAME = 80;
    public static final int MAX_IMAGES = 8;
    /** Sahip (takım / kişi) başına toplam görsel baytı. */
    public static final long MAX_TEAM_IMAGE_BYTES = 200L * 1024 * 1024;
    public static final long MAX_USER_IMAGE_BYTES = 50L * 1024 * 1024;
    public static final int ESCALATE_AFTER_DAYS = 3;
    public static final int VALIDITY_DAYS = 365;
    public static final int MAX_COMPLETIONS_KEPT = 50;
    public static final int SOON_DAYS = 7;
    /** Geciken zincirinin üst sınırı (gün) — anahtar sayacı sonsuza büyümez. */
    public static final int MAX_OVERDUE_DAYS = 36_500;
    public static final LocalDate MIN_DATE = LocalDate.of(2000, 1, 1);
    public static final LocalDate MAX_DATE = LocalDate.of(2100, 12, 31);
    public static final String DEFAULT_SEND_TIME = "09:00";

    public static LocalDate today(Instant now) {
        return now.atZone(ZONE).toLocalDate();
    }

    // ── Alan doğrulaması ─────────────────────────────────────────────────────────────────────────

    public static String title(Object raw) {
        if (raw != null && !(raw instanceof String)) throw field("title", "Başlık metin olmalı", "The title must be text");
        String s = raw == null ? "" : oneLine((String) raw).trim();
        if (s.isEmpty()) throw field("title", "Başlık boş olamaz — hatırlatmaya kısa bir ad verin",
                "The title can't be empty — give the reminder a short name");
        if (s.length() > MAX_TITLE) throw field("title", "Başlık en çok " + MAX_TITLE + " karakter olabilir — kısaltın",
                "The title can be at most " + MAX_TITLE + " characters — shorten it");
        return s;
    }

    /** Notlar: isteğe bağlı düz metin (satır sonları kalır), en çok {@value #MAX_NOTES} karakter; boş → null. */
    public static String notes(Object raw) {
        if (raw != null && !(raw instanceof String)) throw field("notes", "Notlar metin olmalı", "Notes must be text");
        String s = raw == null ? "" : clean((String) raw).strip();
        if (s.length() > MAX_NOTES) throw field("notes", "Notlar en çok " + MAX_NOTES + " karakter olabilir — kısaltın",
                "Notes can be at most " + MAX_NOTES + " characters — shorten them");
        return s.isEmpty() ? null : s;
    }

    /** Bağlantı: isteğe bağlı, http(s) + sunucu adı, boşluk / denetim karakteri yok, ≤ {@value #MAX_URL}; boş → null. */
    public static String url(Object raw) {
        if (raw != null && !(raw instanceof String)) throw field("url", "Bağlantı metin olmalı", "The link must be text");
        String s = raw == null ? "" : ((String) raw).trim();
        if (s.isEmpty()) return null;
        if (s.length() > MAX_URL) throw field("url", "Bağlantı en çok " + MAX_URL + " karakter olabilir",
                "The link can be at most " + MAX_URL + " characters");
        if (IncidentService.runbookUrlProblem(s)) {
            throw field("url", "Bağlantı http:// ya da https:// ile başlayan geçerli bir adres olmalı (ör. https://wiki.example.com/sayfa)",
                    "The link must be a valid address starting with http:// or https:// (e.g. https://wiki.example.com/page)");
        }
        return s;
    }

    public static String note(Object raw) {
        if (raw != null && !(raw instanceof String)) throw field("note", "Not metin olmalı", "The note must be text");
        String s = raw == null ? "" : clean((String) raw).strip();
        if (s.length() > MAX_NOTE) throw field("note", "Not en çok " + MAX_NOTE + " karakter olabilir — kısaltın",
                "The note can be at most " + MAX_NOTE + " characters — shorten it");
        return s.isEmpty() ? null : s;
    }

    public static boolean bool(Object raw, String fieldName) {
        if (raw instanceof Boolean b) return b;
        throw field(fieldName, "Bu alan evet / hayır (true / false) olmalı", "This field must be true or false");
    }

    public static String priority(Object raw) {
        if (raw == null || (raw instanceof String s && s.isBlank())) return PRIORITY_NONE;
        if (raw instanceof String s && PRIORITIES.contains(s.trim().toUpperCase(Locale.ROOT))) {
            return s.trim().toUpperCase(Locale.ROOT);
        }
        throw field("priority", "Öncelik Yok, Düşük, Orta ya da Yüksek olmalı", "Priority must be None, Low, Medium or High");
    }

    public static int priorityRank(String p) {
        int i = p == null ? 0 : PRIORITIES.indexOf(p);
        return Math.max(0, i);
    }

    /**
     * Etiketler: dizi ya da virgüllü metin; her biri kırpılır, virgül içeremez, ≤ {@value #MAX_TAG_LEN} karakter, en çok
     * {@value #MAX_TAGS}; harf büyüklüğünden bağımsız tekilleştirilir (ilk yazım kalır).
     */
    public static List<String> tags(Object raw) {
        if (raw == null) return List.of();
        List<Object> parts = new ArrayList<>();
        if (raw instanceof Collection<?> c) {
            if (c.size() > 100) throw tagsError();
            parts.addAll(c);
        } else if (raw instanceof String s) {
            if (s.length() > 2000) throw tagsError();
            for (String p : s.split(",")) parts.add(p);
        } else {
            throw tagsError();
        }
        Map<String, String> out = new LinkedHashMap<>();
        for (Object p : parts) {
            if (!(p instanceof String s)) throw tagsError();
            String t = oneLine(s).trim();
            if (t.isEmpty()) continue;
            if (t.indexOf(',') >= 0 || t.length() > MAX_TAG_LEN) throw tagsError();
            out.putIfAbsent(t.toLowerCase(Locale.ROOT), t);
        }
        if (out.size() > MAX_TAGS) throw tagsError();
        return List.copyOf(out.values());
    }

    public static String tagsCsv(List<String> tags) {
        return tags == null || tags.isEmpty() ? null : String.join(",", tags);
    }

    public static List<String> storedTags(String csv) {
        if (csv == null || csv.isBlank()) return List.of();
        List<String> out = new ArrayList<>();
        for (String p : csv.split(",")) {
            String t = p.trim();
            if (!t.isEmpty()) out.add(t);
            if (out.size() >= MAX_TAGS) break;
        }
        return out;
    }

    public static String listName(Object raw, String fieldName) {
        if (raw != null && !(raw instanceof String)) throw field(fieldName, "Liste adı metin olmalı", "The list name must be text");
        String s = raw == null ? "" : oneLine((String) raw).trim();
        if (s.isEmpty()) throw field(fieldName, "Liste adı boş olamaz", "The list name can't be empty");
        if (s.length() > MAX_LIST_NAME) throw field(fieldName, "Liste adı en çok " + MAX_LIST_NAME + " karakter olabilir",
                "The list name can be at most " + MAX_LIST_NAME + " characters");
        return s;
    }

    public static String color(Object raw, String fieldName) {
        if (raw instanceof String s && COLORS.contains(s.trim().toLowerCase(Locale.ROOT))) return s.trim().toLowerCase(Locale.ROOT);
        throw field(fieldName, "Renk listedeki seçeneklerden biri olmalı", "The colour must be one of the offered options");
    }

    public static String subtaskTitle(Object raw) {
        if (!(raw instanceof String s) || oneLine(s).trim().isEmpty()) {
            throw field("subtasks", "Alt görev adı boş olamaz", "A subtask title can't be empty");
        }
        String t = oneLine(s).trim();
        if (t.length() > MAX_SUBTASK_TITLE) throw field("subtasks",
                "Alt görev adı en çok " + MAX_SUBTASK_TITLE + " karakter olabilir",
                "A subtask title can be at most " + MAX_SUBTASK_TITLE + " characters");
        return t;
    }

    public static LocalDate date(Object raw, String fieldName) {
        if (!(raw instanceof String s) || !s.trim().matches("\\d{4}-\\d{2}-\\d{2}")) {
            throw field(fieldName, "Tarih yyyy-AA-gg biçiminde gerçek bir gün olmalı (ör. 2027-03-01)",
                    "The date must be a real day in yyyy-MM-dd form (e.g. 2027-03-01)");
        }
        LocalDate d;
        try {
            d = LocalDate.parse(s.trim());
        } catch (DateTimeParseException e) {
            throw field(fieldName, "Böyle bir gün yok — tarihi kontrol edin", "There is no such day — check the date");
        }
        return inRange(d, fieldName);
    }

    /** Saat: {@code HH:mm} (00:00–23:59); boş → null (o gün gönderim saati kullanılır). */
    public static String time(Object raw) {
        if (raw == null || (raw instanceof String s && s.isBlank())) return null;
        if (raw instanceof String s && validTime(s)) return s.trim();
        throw field("due_time", "Saat SS:dd biçiminde olmalı (ör. 14:30)", "The time must be in HH:mm form (e.g. 14:30)");
    }

    /**
     * {@code due_at}: SmartDateTimeField sözleşmesi — UTC, bölge eki yok ({@code yyyy-MM-ddTHH:mm[:ss]}) ya da {@code Z} /
     * ofsetli. İstanbul gün + dakikaya çevrilir.
     */
    public static LocalDateTime dueAt(Object raw) {
        if (!(raw instanceof String s) || s.isBlank() || s.length() > 40) {
            throw field("due_at", "Tarih ve saat okunamadı — yeniden seçin", "The date and time couldn't be read — pick them again");
        }
        String v = s.trim();
        Instant at;
        try {
            if (v.endsWith("Z") || v.endsWith("z") || v.matches(".*[+-]\\d\\d:?\\d\\d$")) {
                at = java.time.OffsetDateTime.parse(v.endsWith("z") ? v.substring(0, v.length() - 1) + "Z" : v).toInstant();
            } else {
                at = LocalDateTime.parse(v).toInstant(java.time.ZoneOffset.UTC);
            }
        } catch (DateTimeParseException e) {
            throw field("due_at", "Tarih ve saat okunamadı — yeniden seçin", "The date and time couldn't be read — pick them again");
        }
        LocalDateTime local = at.atZone(ZONE).toLocalDateTime().truncatedTo(ChronoUnit.MINUTES);
        inRange(local.toLocalDate(), "due_at");
        return local;
    }

    private static LocalDate inRange(LocalDate d, String fieldName) {
        if (d.isBefore(MIN_DATE) || d.isAfter(MAX_DATE)) {
            throw field(fieldName, "Tarih 2000 ile 2100 yılları arasında olmalı", "The date must be between the years 2000 and 2100");
        }
        return d;
    }

    public static LocalDate storedDate(String s) {
        if (s == null || s.length() != 10) return null;
        try {
            return LocalDate.parse(s);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    public static String repeatUnit(Object raw) {
        if (raw == null || (raw instanceof String s && s.isBlank())) return REPEAT_NONE;
        if (!(raw instanceof String s)) throw field("repeat_unit", "Tekrar türü geçersiz", "Invalid repeat type");
        String u = s.trim().toUpperCase(Locale.ROOT);
        if (!REPEAT_UNITS.contains(u)) throw field("repeat_unit", "Tekrar türü tek seferlik, ay ya da yıl olmalı",
                "The repeat type must be one-off, months or years");
        return u;
    }

    public static Integer repeatEvery(Object raw, String unit) {
        if (REPEAT_NONE.equals(unit)) return null;
        Integer n = wholeNumber(raw);
        int max = REPEAT_MONTH.equals(unit) ? MAX_EVERY_MONTHS : MAX_EVERY_YEARS;
        if (n == null || n < 1 || n > max) {
            throw field("repeat_every", REPEAT_MONTH.equals(unit)
                            ? "Ay aralığı 1 ile " + MAX_EVERY_MONTHS + " arasında bir tam sayı olmalı"
                            : "Yıl aralığı 1 ile " + MAX_EVERY_YEARS + " arasında bir tam sayı olmalı",
                    REPEAT_MONTH.equals(unit)
                            ? "The month interval must be a whole number between 1 and " + MAX_EVERY_MONTHS
                            : "The year interval must be a whole number between 1 and " + MAX_EVERY_YEARS);
        }
        return n;
    }

    /** Ön uyarı günleri (0 düşer, tekil, büyükten küçüğe); {@code null} → 90 / 30 / 7, boş dizi → ön uyarı yok. */
    public static List<Integer> leads(Object raw) {
        if (raw == null) return DEFAULT_LEADS;
        List<Object> parts = new ArrayList<>();
        if (raw instanceof Collection<?> c) {
            if (c.size() > 50) throw leadsError();
            parts.addAll(c);
        } else if (raw instanceof String s) {
            if (s.length() > 200) throw leadsError();
            for (String p : s.split(",")) if (!p.isBlank()) parts.add(p.trim());
        } else {
            throw leadsError();
        }
        TreeSet<Integer> set = new TreeSet<>(java.util.Comparator.reverseOrder());
        for (Object p : parts) {
            Integer n = wholeNumber(p);
            if (n == null || n < 0 || n > MAX_LEAD_DAYS) throw leadsError();
            if (n > 0) set.add(n);
        }
        if (set.size() > MAX_LEAD_VALUES) throw leadsError();
        return List.copyOf(set);
    }

    public static List<Integer> storedLeads(String csv) {
        if (csv == null) return DEFAULT_LEADS;
        TreeSet<Integer> set = new TreeSet<>(java.util.Comparator.reverseOrder());
        if (csv.length() <= 200) {
            for (String p : csv.split(",")) {
                String t = p.trim();
                if (!t.matches("\\d{1,4}")) continue;
                int n = Integer.parseInt(t);
                if (n > 0 && n <= MAX_LEAD_DAYS) set.add(n);
                if (set.size() >= MAX_LEAD_VALUES) break;
            }
        }
        return List.copyOf(set);
    }

    public static String leadsCsv(List<Integer> leads) {
        StringBuilder b = new StringBuilder();
        for (Integer n : leads) {
            if (b.length() > 0) b.append(',');
            b.append(n);
        }
        return b.toString();
    }

    public static boolean validTime(String s) {
        if (s == null || !s.trim().matches("\\d{2}:\\d{2}")) return false;
        int h = Integer.parseInt(s.trim().substring(0, 2)), m = Integer.parseInt(s.trim().substring(3));
        return h <= 23 && m <= 59;
    }

    public static LocalTime parseTime(String s, LocalTime fallback) {
        if (!validTime(s)) return fallback;
        String v = s.trim();
        return LocalTime.of(Integer.parseInt(v.substring(0, 2)), Integer.parseInt(v.substring(3)));
    }

    public static LocalTime sendTime(String s) {
        return parseTime(s, LocalTime.of(9, 0));
    }

    // ── Tekrar ──────────────────────────────────────────────────────────────────────────────────

    static LocalDate gridDate(LocalDate anchor, String unit, int every, long k) {
        return REPEAT_YEAR.equals(unit) ? anchor.plusYears(every * k) : anchor.plusMonths(every * k);
    }

    /** Sınıf açıklamasındaki kural (GÜN karşılaştırması); tek seferlikte null. En çok 1200 adım. */
    public static LocalDate nextTarget(LocalDate anchor, String unit, Integer every, LocalDate done, LocalDate today) {
        if (anchor == null || every == null || every < 1 || REPEAT_NONE.equals(unit) || unit == null) return null;
        LocalDate floor = done.isAfter(today) ? done : today;
        long months = ChronoUnit.MONTHS.between(anchor, floor);
        long step = REPEAT_YEAR.equals(unit) ? 12L * every : every;
        long k = Math.max(1, months / step - 1);
        for (int i = 0; i < 1200; i++, k++) {
            LocalDate d = gridDate(anchor, unit, every, k);
            if (d.isAfter(floor)) return d.isAfter(MAX_DATE) ? null : d;
        }
        return null;
    }

    /**
     * Tamamlamada kullanılan kural — ANLAR karşılaştırılır (gün değil): sonraki hedef, tamamlanan hedeften sonraki ve henüz
     * GEÇMEMİŞ ilk ızgara tarihidir. Saatli kayıtta "geçmemiş" = bitiş anı {@code now}'dan sonra (bugün 17:00'deki dönem
     * 10:00'da tamamlanan eski dönemden sonra hâlâ sıradadır, atlanmaz); saatsiz kayıtta bugünün dönemi gün boyu sıradadır
     * (sözleşme 2: saatsiz hatırlatma bütün gün "bugün"). Tek seferlikte null. En çok 1200 adım.
     */
    public static LocalDate nextTarget(LocalDate anchor, String unit, Integer every, LocalDate done, Instant now, String time,
                                       LocalTime fallback) {
        if (anchor == null || every == null || every < 1 || REPEAT_NONE.equals(unit) || unit == null || done == null) return null;
        LocalDate today = today(now);
        boolean timed = validTime(time);
        LocalDate start = done.isAfter(today) ? done : today;
        long months = ChronoUnit.MONTHS.between(anchor, start);
        long step = REPEAT_YEAR.equals(unit) ? 12L * every : every;
        long k = Math.max(1, months / step - 2);
        for (int i = 0; i < 1200; i++, k++) {
            LocalDate d = gridDate(anchor, unit, every, k);
            if (!d.isAfter(done)) continue;
            boolean pending = timed ? dueMoment(d, time, fallback).isAfter(now) : !d.isBefore(today);
            if (pending) return d.isAfter(MAX_DATE) ? null : d;
        }
        return null;
    }

    // ── Bildirim planı ──────────────────────────────────────────────────────────────────────────

    /** Bitiş anı (İstanbul). Tarih yoksa null; saat yoksa {@code fallback} (gönderim saati). */
    public static Instant dueMoment(LocalDate date, String time, LocalTime fallback) {
        if (date == null) return null;
        return ZonedDateTime.of(date, parseTime(time, fallback), ZONE).toInstant();
    }

    /** Düşen bir bildirim: tür + talep başvurusu (tekil anahtarın parçası) + anı. */
    public record Moment(String kind, String ref, Instant at) { }

    /**
     * Ana zincir: şimdiye kadar düşmüş anların EN SONU; yoksa null. Ön uyarı L gün önce aynı saatte, hedef anı ({@code DUE}),
     * sonra her gün aynı saatte {@code OVERDUE}. Başvuru bitiş anını içerir — tarih ya da saat değişince yeni zincir başlar.
     * Ön uyarı yalnız {@code ≥ scheduledAt} ise düşer.
     *
     * <p>Hedef anı geçtikten sonra İSTANBUL TAKVİM GÜNÜ başına en çok BİR ana bildirim: gün sayısı {@code k} takvim günüdür
     * (hedef günü 0 = {@code DUE}, sonraki günler {@code OVERDUE over:<hedef>:<k>}) — başvuru ile e-postadaki "N gündür
     * gecikiyor" aynı sayıyı söyler. Bugünün anı ({@code hedef saati}) henüz gelmediyse önceki günün anı BUGÜN gönderilmez
     * (null): geçmiş tarihle oluşturulan / yeniden açılan / tarihi geçmişe alınan ya da kesintiden dönen bir hatırlatma
     * bugün saat 08:00'de geçmiş bir günün bildirimini, 09:00'da da bugünün bildirimini almaz — tek bildirim bugünün anında
     * gider. {@code DUE} yalnız hedef GÜNÜNDE döner. Bugünün anı geçtiyse ve taban ondan sonraysa (ör. 10:00'da oluşturuldu,
     * hedef saati 09:00) an tabana çekilir: ilk bildirim ertesi güne kalmaz; tek (en son) an seçildiği için sel olmaz, tekil
     * talep + {@code notified_main} tekrarı keser.
     */
    public static Moment mainDue(LocalDate date, String time, LocalTime fallback, List<Integer> leads, Instant scheduledAt,
                                 Instant now) {
        if (date == null) return null;
        ZonedDateTime m = ZonedDateTime.of(date, parseTime(time, fallback), ZONE);
        String key = key(m, time);
        Instant mi = m.toInstant();
        Instant floor = scheduledAt == null ? Instant.EPOCH : scheduledAt;
        if (now.isBefore(mi)) {
            Moment best = null;
            for (Integer l : leads) {                   // büyükten küçüğe: son eşleşen = hedefe en yakın düşmüş uyarı
                if (l == null || l <= 0) continue;
                Instant at = m.minusDays(l).toInstant();
                if (!at.isAfter(now) && !at.isBefore(floor)) best = new Moment(KIND_PRE, "pre:" + l + ":" + key, at);
            }
            return best;
        }
        long k = ChronoUnit.DAYS.between(date, today(now));   // takvim günü (İstanbul): başvuru ile e-posta metni aynı sayı
        Instant at;
        if (k > MAX_OVERDUE_DAYS) {
            k = MAX_OVERDUE_DAYS;
            at = m.plusDays(k).toInstant();
        } else {
            at = m.plusDays(k).toInstant();                    // bugünün anı (k = 0: hedef anı)
            if (now.isBefore(at)) return null;                 // bugünün anı gelmedi: önceki günün anı bugün gönderilmez
        }
        if (at.isBefore(floor)) at = floor;   // bugünün anı tabandan önce: en son an tabanda bir kez (yukarıdaki açıklama)
        return k == 0 ? new Moment(KIND_DUE, "due:" + key, at) : new Moment(KIND_OVERDUE, "over:" + key + ":" + k, at);
    }

    /**
     * Yükseltme (yalnız takım hatırlatması): bitişten {@value #ESCALATE_AFTER_DAYS} gün sonra ya da — hatırlatma bitişten
     * sonra oluşturuldu / yeniden açıldı / tarihi geçmişe alındıysa — tabandan {@value #ESCALATE_AFTER_DAYS} gün sonra
     * (hangisi geç ise). Başvuru hedefe bağlı ({@code esc:<hedef>}): hedef başına en çok bir kez.
     */
    public static Moment escalation(LocalDate date, String time, LocalTime fallback, Instant scheduledAt, Instant now) {
        if (date == null) return null;
        ZonedDateTime m = ZonedDateTime.of(date, parseTime(time, fallback), ZONE);
        Instant at = m.plusDays(ESCALATE_AFTER_DAYS).toInstant();
        if (scheduledAt != null) {
            Instant fromFloor = scheduledAt.atZone(ZONE).plusDays(ESCALATE_AFTER_DAYS).toInstant();
            if (fromFloor.isAfter(at)) at = fromFloor;
        }
        if (now.isBefore(at)) return null;
        return new Moment(KIND_ESCALATE, "esc:" + key(m, time), at);
    }

    /** Hedef anahtarı (bildirim başvurusunun hedef parçası): saatli kayıtta {@code yyyy-MM-ddTHH:mm}, saatsizde gün. */
    public static String targetKey(LocalDate date, String time, LocalTime fallback) {
        if (date == null) return null;
        return key(ZonedDateTime.of(date, parseTime(time, fallback), ZONE), time);
    }

    /**
     * Başvurudan hedef anahtarı: {@code pre:<L>:<hedef>}, {@code due:<hedef>}, {@code over:<hedef>:<k>}, {@code esc:<hedef>};
     * geçerlilik ({@code val:}) ve tanınmayan biçim → null (hedefe bağlı değil).
     */
    public static String refTarget(String ref) {
        if (ref == null) return null;
        if (ref.startsWith("due:")) return ref.substring(4);
        if (ref.startsWith("esc:")) return ref.substring(4);
        if (ref.startsWith("pre:")) {
            int c = ref.indexOf(':', 4);
            return c < 0 ? null : ref.substring(c + 1);
        }
        if (ref.startsWith("over:")) {
            int c = ref.lastIndexOf(':');
            return c <= 5 ? null : ref.substring(5, c);
        }
        return null;
    }

    /** Gecikme başvurusunun gün sayısı ({@code over:<hedef>:<k>}); değilse / okunamazsa null. */
    static Long overdueDay(String ref) {
        if (ref == null || !ref.startsWith("over:")) return null;
        int c = ref.lastIndexOf(':');
        if (c <= 5 || c == ref.length() - 1 || ref.length() - c > 12) return null;
        try {
            return Long.parseLong(ref.substring(c + 1));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** Ön uyarı başvurusunun gün sayısı ({@code pre:<L>:…}); değilse null. */
    static Integer preLead(String ref) {
        if (ref == null || !ref.startsWith("pre:")) return null;
        int c = ref.indexOf(':', 4);
        if (c < 0) return null;
        String n = ref.substring(4, c);
        return n.matches("\\d{1,4}") ? Integer.parseInt(n) : null;
    }

    /**
     * Aynı hedef için DAHA YAKIN bir uyarı (küçük gün sayılı ön uyarı, ya da hedef / gecikme bildirimi) zaten gönderildiyse,
     * daha GEVŞEK ön uyarı bir daha gönderilmez (ör. 30 günlük uyarı gitti, sonra 30 listeden çıkarıldı → 90 günlük uyarı
     * tekrar düşmez; eski talep satırı saklama süresiyle silinmiş olsa da).
     */
    public static boolean staleWarning(Moment m, String notifiedMain) {
        if (m == null || !KIND_PRE.equals(m.kind()) || notifiedMain == null) return false;
        String target = refTarget(m.ref());
        if (target == null || !target.equals(refTarget(notifiedMain))) return false;
        if (!notifiedMain.startsWith("pre:")) return true;   // hedef / gecikme bildirimi zaten gitti
        Integer sent = preLead(notifiedMain), lead = preLead(m.ref());
        return sent != null && lead != null && lead > sent;
    }

    /** Geçerlilik sorusu: çapadan {@value #VALIDITY_DAYS} gün sonra gönderim saatinde. */
    public static Moment validity(LocalDate anchor, LocalTime sendTime, Instant now) {
        if (anchor == null) return null;
        Instant at = ZonedDateTime.of(anchor.plusDays(VALIDITY_DAYS), sendTime, ZONE).toInstant();
        return now.isBefore(at) ? null : new Moment(KIND_VALIDITY, "val:" + anchor, at);
    }

    /**
     * Talep başvurusunun bitiş parçası. Saatli kayıtta tarih + saat; SAATSİZ kayıtta yalnız tarih — genel gönderim saati
     * ({@code send-time}) değişince aynı an yeni bir anahtarla İKİNCİ kez gönderilmesin (saat yalnız "ne zaman" kararıdır).
     */
    private static String key(ZonedDateTime m, String time) {
        if (!validTime(time)) return m.toLocalDate().toString();
        return m.toLocalDate() + "T" + String.format(Locale.ROOT, "%02d:%02d", m.getHour(), m.getMinute());
    }

    /** "Hâlâ geçerli mi?" sorusu yalnız yıllık tekrarlı ya da tarihsiz hatırlatmalara sorulur. */
    public static boolean validityApplies(String repeatUnit, LocalDate due) {
        return due == null || REPEAT_YEAR.equals(repeatUnit);
    }

    /**
     * Liste durumu: undated | upcoming | due_soon (≤ 7 gün) | due_today | overdue | done. Saatsiz hatırlatma kendi gününde
     * BÜTÜN gün {@code due_today}, ertesi gün {@code overdue} (sözleşme 2 — istemcinin {@code stateOf}'u aynı kural); saatli
     * hatırlatma bitiş anı geçince {@code overdue}.
     */
    public static String state(String status, LocalDate date, String time, LocalTime fallback, Instant now) {
        if (STATUS_DONE.equals(status)) return "done";
        if (date == null) return "undated";
        LocalDate today = today(now);
        long d = ChronoUnit.DAYS.between(today, date);
        if (d < 0) return "overdue";
        if (d == 0) {
            if (!validTime(time)) return "due_today";
            return now.isBefore(dueMoment(date, time, fallback)) ? "due_today" : "overdue";
        }
        return d <= SOON_DAYS ? "due_soon" : "upcoming";
    }

    /** Kişi adı sütunlara sığsın ({@code *_by_name} 200): 200 karakterde vekil çiftini bölmeden kesilir; null kalır. */
    public static String cutName(String name) {
        if (name == null || name.length() <= MAX_NAME) return name;
        int end = MAX_NAME;
        if (Character.isHighSurrogate(name.charAt(end - 1))) end--;
        return name.substring(0, end);
    }

    public static final int MAX_NAME = 200;

    public static boolean validityDue(LocalDate anchor, LocalDate today) {
        return anchor != null && !today.isBefore(anchor.plusDays(VALIDITY_DAYS));
    }

    /**
     * "dd.MM.yyyy HH:mm" (İstanbul) — e-posta / push metni. Saatsiz hatırlatmada yalnız "dd.MM.yyyy": bildirimin gönderildiği
     * sistem saati (ayar) hatırlatmanın saati değildir, metne saat olarak yazılmaz (inceleme 2026-12-24).
     */
    public static String fmt(LocalDate date, String time) {
        if (date == null) return "";
        if (!validTime(time)) {
            return String.format(Locale.ROOT, "%02d.%02d.%04d", date.getDayOfMonth(), date.getMonthValue(), date.getYear());
        }
        LocalTime t = parseTime(time, LocalTime.MIDNIGHT);
        return String.format(Locale.ROOT, "%02d.%02d.%04d %02d:%02d", date.getDayOfMonth(), date.getMonthValue(),
                date.getYear(), t.getHour(), t.getMinute());
    }

    // ── Yardımcılar ─────────────────────────────────────────────────────────────────────────────

    static Integer wholeNumber(Object raw) {
        if (raw instanceof Integer i) return i;
        if (raw instanceof Long l) return l >= Integer.MIN_VALUE && l <= Integer.MAX_VALUE ? l.intValue() : null;
        if (raw instanceof Number n) {
            double v = n.doubleValue();
            return v == Math.rint(v) && Math.abs(v) < 1e9 ? (int) v : null;
        }
        if (raw instanceof String s && s.trim().matches("\\d{1,9}")) return Integer.parseInt(s.trim());
        return null;
    }

    static String clean(String s) {
        StringBuilder b = new StringBuilder(s.length());
        String n = s.replace("\r\n", "\n").replace('\r', '\n');
        for (int i = 0; i < n.length(); i++) {
            char c = n.charAt(i);
            if (c == '\n' || c == '\t' || c >= 0x20 && c != 0x7f) b.append(c);
        }
        return b.toString();
    }

    static String oneLine(String s) {
        return clean(s).replace('\n', ' ').replace('\t', ' ');
    }

    private static FieldValidationException leadsError() {
        return field("lead_days", "Ön uyarı günleri 0 ile " + MAX_LEAD_DAYS + " arasında tam sayılar olmalı; en çok "
                        + MAX_LEAD_VALUES + " değer",
                "Advance-notice days must be whole numbers between 0 and " + MAX_LEAD_DAYS + "; at most " + MAX_LEAD_VALUES
                        + " values");
    }

    private static FieldValidationException tagsError() {
        return field("tags", "Etiketler en çok " + MAX_TAGS + " tane olabilir; her biri en çok " + MAX_TAG_LEN
                        + " karakter ve virgülsüz olmalı",
                "There can be at most " + MAX_TAGS + " tags; each at most " + MAX_TAG_LEN + " characters, without commas");
    }

    static FieldValidationException field(String name, String tr, String en) {
        return new FieldValidationException(name, Msg.t(tr, en));
    }
}
