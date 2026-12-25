package com.sitemonitor.service.oncallroutine;

import com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException;
import com.sitemonitor.util.Msg;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * Nöbet rutini takım ayarları (2026-11-26) — SAF. Saklanan belge ESNEK okunur (geçersiz değer → varsayılan); kayıt KATI ve
 * KISMİ uygulanır ({@link #apply}): yalnız gönderilen anahtarlar değişir, iç içe kısmi nesneler kabul edilir, saklananla aynı
 * değer yeniden doğrulanmaz. Alan hataları {@code settings.<yol>}.
 */
public final class OnCallRoutineSettings {

    private OnCallRoutineSettings() {}

    static final ObjectMapper JSON = new ObjectMapper();
    public static final int MAX_REMINDER_TIMES = 4;
    public static final String DEFAULT_DAY_START = "09:00";

    public record Reminders(boolean enabled, List<String> times, boolean sectionDeadlines, boolean dueMorning) {
        public Reminders {
            times = times == null ? List.of() : List.copyOf(times);
        }
    }

    public record Notice(boolean enabled, boolean mail, boolean push) { }

    /**
     * Takım ayarları. {@code messageTemplates} (2026-12-02, "Kişiye bildir" Z7): bildirim penceresinde tek tıkla eklenen
     * hazır mesajlar (≤ {@link OnCallRoutineCodes#MAX_MESSAGE_TEMPLATES}, her biri ≤ {@link OnCallRoutineCodes#MESSAGE_TEMPLATE_MAX}
     * karakter, tek satır, tekrarsız). Boş liste JSON'a YAZILMAZ (eski ayar belgeleri aynı kalır).
     */
    /**
     * Sorun çözüm süresi (2026-12-11, paket B): önem başına saat. Kapalıyken hiçbir bildirim gitmez ve sorunlar yalnız nötr
     * yaş rozetini taşır (bugünkü davranış). Süre açılıştan (yeniden açılmışsa yeniden açılıştan) sayılır.
     */
    public record Sla(boolean enabled, int highHours, int mediumHours, int lowHours) {
        public int hoursFor(String severity) {
            if ("HIGH".equals(severity)) return highHours;
            if ("LOW".equals(severity)) return lowHours;
            return mediumHours;
        }
    }

    /** Tekrarlayan sorun (2026-12-11, paket B): aynı görevde {@code days} gün içinde en az {@code count} sorun → işaret. */
    public record Recurring(boolean enabled, int count, int days) { }

    /** Sorun yönetimi ayarları — ikisi de varsayılan KAPALI. */
    public record ProblemRules(Sla sla, Recurring recurring) {
        public ProblemRules {
            if (sla == null) sla = defaultSla();
            if (recurring == null) recurring = defaultRecurring();
        }
    }

    public static Sla defaultSla() {
        return new Sla(false, OnCallRoutineCodes.SLA_DEFAULT_HIGH_HOURS, OnCallRoutineCodes.SLA_DEFAULT_MEDIUM_HOURS,
                OnCallRoutineCodes.SLA_DEFAULT_LOW_HOURS);
    }

    public static Recurring defaultRecurring() {
        return new Recurring(false, OnCallRoutineCodes.RECURRING_DEFAULT_COUNT, OnCallRoutineCodes.RECURRING_DEFAULT_DAYS);
    }

    public static ProblemRules defaultProblems() {
        return new ProblemRules(defaultSla(), defaultRecurring());
    }

    public record Settings(boolean enabled, List<Integer> workdays, boolean skipHolidays, String dayStart,
                           Reminders reminders, Notice completionNotice, Notice handoverNotice, List<String> messageTemplates,
                           ProblemRules problems, boolean channelSummary, boolean managerNotice, boolean autoComplete) {
        public Settings {
            workdays = workdays == null ? List.of() : List.copyOf(workdays);
            messageTemplates = messageTemplates == null ? List.of() : List.copyOf(messageTemplates);
            if (problems == null) problems = defaultProblems();
        }

        /** Otomatik tamamlama kapalı (2026-12-25 N-B öncesi biçim). */
        public Settings(boolean enabled, List<Integer> workdays, boolean skipHolidays, String dayStart,
                        Reminders reminders, Notice completionNotice, Notice handoverNotice, List<String> messageTemplates,
                        ProblemRules problems, boolean channelSummary, boolean managerNotice) {
            this(enabled, workdays, skipHolidays, dayStart, reminders, completionNotice, handoverNotice, messageTemplates,
                    problems, channelSummary, managerNotice, false);
        }

        /** Kanal özeti ve müdür bildirimi kapalı (2026-12-24 N-C öncesi biçim). */
        public Settings(boolean enabled, List<Integer> workdays, boolean skipHolidays, String dayStart,
                        Reminders reminders, Notice completionNotice, Notice handoverNotice, List<String> messageTemplates,
                        ProblemRules problems) {
            this(enabled, workdays, skipHolidays, dayStart, reminders, completionNotice, handoverNotice, messageTemplates,
                    problems, false, false);
        }

        /** Sorun ayarları varsayılan (paket B öncesi biçim). */
        public Settings(boolean enabled, List<Integer> workdays, boolean skipHolidays, String dayStart,
                        Reminders reminders, Notice completionNotice, Notice handoverNotice, List<String> messageTemplates) {
            this(enabled, workdays, skipHolidays, dayStart, reminders, completionNotice, handoverNotice, messageTemplates, null);
        }

        /** Mesaj kalıpsız (eski biçim). */
        public Settings(boolean enabled, List<Integer> workdays, boolean skipHolidays, String dayStart,
                        Reminders reminders, Notice completionNotice, Notice handoverNotice) {
            this(enabled, workdays, skipHolidays, dayStart, reminders, completionNotice, handoverNotice, List.of(), null);
        }

        public LocalTime dayStartTime() {
            try {
                return LocalTime.parse(dayStart);
            } catch (Exception e) {
                return LocalTime.of(9, 0);
            }
        }
    }

    public static Settings defaults() {
        return new Settings(true, List.of(1, 2, 3, 4, 5), true, DEFAULT_DAY_START,
                new Reminders(true, List.of("16:30", "17:30"), true, true),
                new Notice(true, true, true), new Notice(true, true, true));
    }

    // ── Okuma (esnek) ────────────────────────────────────────────────────────────────────────────

    public static Settings read(String json) {
        if (json == null || json.isBlank()) return defaults();
        try {
            Object raw = JSON.readValue(json, Object.class);
            if (!(raw instanceof Map<?, ?> m)) return defaults();
            return lenient(m);
        } catch (RuntimeException e) {
            return defaults();
        }
    }

    private static Settings lenient(Map<?, ?> m) {
        Settings d = defaults();
        boolean enabled = m.get("enabled") instanceof Boolean b ? b : d.enabled();
        List<Integer> workdays = workdaysOrNull(m.get("workdays"));
        if (workdays == null) workdays = d.workdays();
        boolean skip = m.get("skip_holidays") instanceof Boolean b ? b : d.skipHolidays();
        String dayStart = timeOrNull(m.get("day_start"));
        if (dayStart == null) dayStart = d.dayStart();
        Reminders r = d.reminders();
        if (m.get("reminders") instanceof Map<?, ?> rm) {
            List<String> times = timesOrNull(rm.get("times"));
            r = new Reminders(rm.get("enabled") instanceof Boolean b ? b : r.enabled(),
                    times == null ? r.times() : times,
                    rm.get("section_deadlines") instanceof Boolean b ? b : r.sectionDeadlines(),
                    rm.get("due_morning") instanceof Boolean b ? b : r.dueMorning());
        }
        Notice c = notice(m.get("completion_notice"), d.completionNotice());
        Notice h = notice(m.get("handover_notice"), d.handoverNotice());
        List<String> templates = templatesOrNull(m.get("message_templates"), false);
        return new Settings(enabled, workdays, skip, dayStart, r, c, h, templates == null ? List.of() : templates,
                lenientProblems(m.get("problems")), Boolean.TRUE.equals(m.get("channel_summary")),
                Boolean.TRUE.equals(m.get("manager_notice")), Boolean.TRUE.equals(m.get("auto_complete")));
    }

    /** Sorun ayarları esnek okuma: aralık dışı sayı → varsayılan. */
    static ProblemRules lenientProblems(Object raw) {
        if (!(raw instanceof Map<?, ?> pm)) return defaultProblems();
        Sla ds = defaultSla();
        Sla sla = ds;
        if (pm.get("sla") instanceof Map<?, ?> sm) {
            sla = new Sla(sm.get("enabled") instanceof Boolean b ? b : ds.enabled(),
                    hoursOr(sm.get("high_hours"), ds.highHours()), hoursOr(sm.get("medium_hours"), ds.mediumHours()),
                    hoursOr(sm.get("low_hours"), ds.lowHours()));
        }
        Recurring dr = defaultRecurring();
        Recurring rec = dr;
        if (pm.get("recurring") instanceof Map<?, ?> rm) {
            rec = new Recurring(rm.get("enabled") instanceof Boolean b ? b : dr.enabled(),
                    intIn(rm.get("count"), OnCallRoutineCodes.RECURRING_MIN_COUNT, OnCallRoutineCodes.RECURRING_MAX_COUNT, dr.count()),
                    intIn(rm.get("days"), OnCallRoutineCodes.RECURRING_MIN_DAYS, OnCallRoutineCodes.RECURRING_MAX_DAYS, dr.days()));
        }
        return new ProblemRules(sla, rec);
    }

    private static int hoursOr(Object raw, int def) {
        return intIn(raw, OnCallRoutineCodes.SLA_MIN_HOURS, OnCallRoutineCodes.SLA_MAX_HOURS, def);
    }

    /** Tam sayı ve [min, max] içinde → değer; değilse null. */
    static Integer intOrNull(Object raw, int min, int max) {
        if (!(raw instanceof Number n) || n.doubleValue() != Math.rint(n.doubleValue())) return null;
        double d = n.doubleValue();
        if (d < min || d > max) return null;
        return (int) d;
    }

    private static int intIn(Object raw, int min, int max, int def) {
        Integer v = intOrNull(raw, min, max);
        return v == null ? def : v;
    }

    private static Notice notice(Object raw, Notice def) {
        if (!(raw instanceof Map<?, ?> nm)) return def;
        Notice n = new Notice(nm.get("enabled") instanceof Boolean b ? b : def.enabled(),
                nm.get("mail") instanceof Boolean b ? b : def.mail(),
                nm.get("push") instanceof Boolean b ? b : def.push());
        // açık ama kanalsız saklanmış (elle düzenlenmiş satır) → varsayılan kanallar
        return n.enabled() && !n.mail() && !n.push() ? new Notice(true, true, true) : n;
    }

    // ── Kısmi uygulama (katı) ────────────────────────────────────────────────────────────────────

    /**
     * {@code patch} (gönderilen kısmi nesne) saklananın üstüne uygulanır. Yalnız gönderilen anahtarlar değişir; saklananla
     * AYNI değer yeniden doğrulanmaz. Bilinmeyen anahtarlar yok sayılır.
     */
    public static Settings apply(Settings stored, Map<?, ?> patch) {
        Settings s = stored == null ? defaults() : stored;
        if (patch == null || patch.isEmpty()) return s;
        boolean enabled = s.enabled();
        if (patch.containsKey("enabled")) enabled = bool(patch.get("enabled"), "settings.enabled");
        List<Integer> workdays = s.workdays();
        if (patch.containsKey("workdays")) {
            Object raw = patch.get("workdays");
            List<Integer> parsed = workdaysOrNull(raw);
            if (!sameInts(raw, s.workdays())) {
                if (parsed == null || !strictWorkdays(raw)) {
                    throw field("settings.workdays", "İş günleri 1 (Pazartesi) – 7 (Pazar) arasından en az bir gün olmalı ve tekrar etmemeli.",
                            "Workdays must be at least one day between 1 (Monday) and 7 (Sunday), without repeats.");
                }
                workdays = parsed;
            }
        }
        boolean skip = s.skipHolidays();
        if (patch.containsKey("skip_holidays")) skip = bool(patch.get("skip_holidays"), "settings.skip_holidays");
        String dayStart = s.dayStart();
        if (patch.containsKey("day_start")) {
            Object raw = patch.get("day_start");
            if (!(raw instanceof String str && str.trim().equals(s.dayStart()))) {
                String t = timeOrNull(raw);
                if (t == null) throw field("settings.day_start", "Gün başlangıcı SS:dd biçiminde olmalı (ör. 09:00).",
                        "The day start must be HH:mm (e.g. 09:00).");
                dayStart = t;
            }
        }
        Reminders r = s.reminders();
        if (patch.containsKey("reminders")) {
            if (!(patch.get("reminders") instanceof Map<?, ?> rm)) {
                throw field("settings.reminders", "Hatırlatma ayarları bozuk gönderildi.", "The reminder settings were sent broken.");
            }
            boolean en = rm.containsKey("enabled") ? bool(rm.get("enabled"), "settings.reminders.enabled") : r.enabled();
            List<String> times = r.times();
            if (rm.containsKey("times")) {
                Object raw = rm.get("times");
                List<String> parsed = timesOrNull(raw);
                if (!(parsed != null && parsed.equals(r.times()))) {
                    if (parsed == null || !strictTimes(raw)) {
                        throw field("settings.reminders.times", "En çok " + MAX_REMINDER_TIMES + " farklı hatırlatma saati girilebilir (SS:dd).",
                                "You can enter at most " + MAX_REMINDER_TIMES + " different reminder times (HH:mm).");
                    }
                    times = parsed;
                }
            }
            boolean sd = rm.containsKey("section_deadlines")
                    ? bool(rm.get("section_deadlines"), "settings.reminders.section_deadlines") : r.sectionDeadlines();
            boolean dm = rm.containsKey("due_morning")
                    ? bool(rm.get("due_morning"), "settings.reminders.due_morning") : r.dueMorning();
            r = new Reminders(en, times, sd, dm);
        }
        Notice c = applyNotice(s.completionNotice(), patch, "completion_notice");
        Notice h = applyNotice(s.handoverNotice(), patch, "handover_notice");
        List<String> templates = s.messageTemplates();
        if (patch.containsKey("message_templates")) {
            List<String> parsed = templatesOrNull(patch.get("message_templates"), true);
            if (parsed == null) {
                throw field("settings.message_templates", "Mesaj kalıpları bozuk gönderildi. Sayfayı yenileyip yeniden deneyin.",
                        "The message templates were sent broken. Reload the page and try again.");
            }
            templates = parsed;
        }
        ProblemRules problems = applyProblems(s.problems(), patch);
        boolean channelSummary = patch.containsKey("channel_summary")
                ? bool(patch.get("channel_summary"), "settings.channel_summary") : s.channelSummary();
        boolean managerNotice = patch.containsKey("manager_notice")
                ? bool(patch.get("manager_notice"), "settings.manager_notice") : s.managerNotice();
        boolean autoComplete = patch.containsKey("auto_complete")
                ? bool(patch.get("auto_complete"), "settings.auto_complete") : s.autoComplete();
        return new Settings(enabled, workdays, skip, dayStart, r, c, h, templates, problems, channelSummary, managerNotice,
                autoComplete);
    }

    /**
     * Sorun ayarlarının kısmi uygulaması ({@code problems: {sla: {...}, recurring: {...}}}). Yalnız gönderilen alt anahtarlar
     * değişir; saklananla aynı değer yeniden doğrulanmaz. Alan hataları {@code settings.problems.<grup>.<alan>}.
     */
    static ProblemRules applyProblems(ProblemRules stored, Map<?, ?> patch) {
        ProblemRules p = stored == null ? defaultProblems() : stored;
        if (!patch.containsKey("problems")) return p;
        if (!(patch.get("problems") instanceof Map<?, ?> pm)) {
            throw field("settings.problems", "Sorun ayarları bozuk gönderildi.", "The problem settings were sent broken.");
        }
        Sla sla = p.sla();
        if (pm.containsKey("sla")) {
            if (!(pm.get("sla") instanceof Map<?, ?> sm)) {
                throw field("settings.problems.sla", "Çözüm süresi ayarı bozuk gönderildi.", "The resolution time setting was sent broken.");
            }
            boolean en = sm.containsKey("enabled") ? bool(sm.get("enabled"), "settings.problems.sla.enabled") : sla.enabled();
            int high = hoursField(sm, "high_hours", sla.highHours());
            int medium = hoursField(sm, "medium_hours", sla.mediumHours());
            int low = hoursField(sm, "low_hours", sla.lowHours());
            sla = new Sla(en, high, medium, low);
        }
        Recurring rec = p.recurring();
        if (pm.containsKey("recurring")) {
            if (!(pm.get("recurring") instanceof Map<?, ?> rm)) {
                throw field("settings.problems.recurring", "Tekrarlayan sorun ayarı bozuk gönderildi.",
                        "The recurring problem setting was sent broken.");
            }
            boolean en = rm.containsKey("enabled") ? bool(rm.get("enabled"), "settings.problems.recurring.enabled") : rec.enabled();
            int count = rec.count();
            if (rm.containsKey("count") && !sameInt(rm.get("count"), rec.count())) {
                Integer v = intOrNull(rm.get("count"), OnCallRoutineCodes.RECURRING_MIN_COUNT, OnCallRoutineCodes.RECURRING_MAX_COUNT);
                if (v == null) {
                    throw field("settings.problems.recurring.count",
                            "Sorun sayısı " + OnCallRoutineCodes.RECURRING_MIN_COUNT + " ile " + OnCallRoutineCodes.RECURRING_MAX_COUNT
                                    + " arasında bir tam sayı olmalı.",
                            "The problem count must be a whole number between " + OnCallRoutineCodes.RECURRING_MIN_COUNT + " and "
                                    + OnCallRoutineCodes.RECURRING_MAX_COUNT + ".");
                }
                count = v;
            }
            int days = rec.days();
            if (rm.containsKey("days") && !sameInt(rm.get("days"), rec.days())) {
                Integer v = intOrNull(rm.get("days"), OnCallRoutineCodes.RECURRING_MIN_DAYS, OnCallRoutineCodes.RECURRING_MAX_DAYS);
                if (v == null) {
                    throw field("settings.problems.recurring.days",
                            "Gün sayısı " + OnCallRoutineCodes.RECURRING_MIN_DAYS + " ile " + OnCallRoutineCodes.RECURRING_MAX_DAYS
                                    + " arasında bir tam sayı olmalı.",
                            "The number of days must be a whole number between " + OnCallRoutineCodes.RECURRING_MIN_DAYS + " and "
                                    + OnCallRoutineCodes.RECURRING_MAX_DAYS + ".");
                }
                days = v;
            }
            rec = new Recurring(en, count, days);
        }
        return new ProblemRules(sla, rec);
    }

    private static boolean sameInt(Object raw, int stored) {
        return raw instanceof Number n && n.doubleValue() == stored;
    }

    private static int hoursField(Map<?, ?> m, String key, int stored) {
        if (!m.containsKey(key) || sameInt(m.get(key), stored)) return stored;
        Integer v = intOrNull(m.get(key), OnCallRoutineCodes.SLA_MIN_HOURS, OnCallRoutineCodes.SLA_MAX_HOURS);
        if (v == null) {
            throw field("settings.problems.sla." + key,
                    "Çözüm süresi " + OnCallRoutineCodes.SLA_MIN_HOURS + " ile " + OnCallRoutineCodes.SLA_MAX_HOURS
                            + " saat arasında bir tam sayı olmalı.",
                    "The resolution time must be a whole number of hours between " + OnCallRoutineCodes.SLA_MIN_HOURS + " and "
                            + OnCallRoutineCodes.SLA_MAX_HOURS + ".");
        }
        return v;
    }

    /**
     * Mesaj kalıpları: dize listesi, boşlukları kırpılır, boş öğe düşer, büyük / küçük harfe duyarsız tekrar düşer. Katı okumada
     * çok uzun öğe, satır sonu ya da sınır aşımı alan hatasıdır ({@code settings.message_templates}); esnek okumada kırpılır.
     * Liste değil → null.
     */
    public static List<String> templatesOrNull(Object raw, boolean strict) {
        if (raw == null) return List.of();
        if (!(raw instanceof List<?> list)) return null;
        if (strict && list.size() > OnCallRoutineCodes.MAX_MESSAGE_TEMPLATES * 3) {
            throw field("settings.message_templates", "En çok " + OnCallRoutineCodes.MAX_MESSAGE_TEMPLATES + " mesaj kalıbı eklenebilir.",
                    "You can add at most " + OnCallRoutineCodes.MAX_MESSAGE_TEMPLATES + " message templates.");
        }
        List<String> out = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (Object o : list) {
            if (!(o instanceof String str)) {
                if (strict) throw field("settings.message_templates", "Mesaj kalıbı metin olmalı.", "A message template must be text.");
                continue;
            }
            String t = str.trim();
            if (t.isEmpty()) continue;
            if (t.indexOf('\n') >= 0 || t.indexOf('\r') >= 0) {
                if (strict) throw field("settings.message_templates", "Mesaj kalıbı tek satır olmalı.", "A message template must be a single line.");
                t = t.replace('\r', ' ').replace('\n', ' ');
            }
            if (t.length() > OnCallRoutineCodes.MESSAGE_TEMPLATE_MAX) {
                if (strict) throw field("settings.message_templates", "Bir mesaj kalıbı en çok " + OnCallRoutineCodes.MESSAGE_TEMPLATE_MAX
                        + " karakter olabilir.", "A message template can be at most " + OnCallRoutineCodes.MESSAGE_TEMPLATE_MAX + " characters.");
                t = t.substring(0, OnCallRoutineCodes.MESSAGE_TEMPLATE_MAX);
            }
            if (!seen.add(t.toLowerCase(java.util.Locale.ROOT))) continue;
            out.add(t);
        }
        if (out.size() > OnCallRoutineCodes.MAX_MESSAGE_TEMPLATES) {
            if (strict) throw field("settings.message_templates", "En çok " + OnCallRoutineCodes.MAX_MESSAGE_TEMPLATES + " mesaj kalıbı eklenebilir.",
                    "You can add at most " + OnCallRoutineCodes.MAX_MESSAGE_TEMPLATES + " message templates.");
            return new ArrayList<>(out.subList(0, OnCallRoutineCodes.MAX_MESSAGE_TEMPLATES));
        }
        return out;
    }

    private static Notice applyNotice(Notice stored, Map<?, ?> patch, String key) {
        if (!patch.containsKey(key)) return stored;
        if (!(patch.get(key) instanceof Map<?, ?> nm)) {
            throw field("settings." + key, "Bildirim ayarı bozuk gönderildi.", "The notification setting was sent broken.");
        }
        boolean en = nm.containsKey("enabled") ? bool(nm.get("enabled"), "settings." + key + ".enabled") : stored.enabled();
        boolean mail = nm.containsKey("mail") ? bool(nm.get("mail"), "settings." + key + ".mail") : stored.mail();
        boolean push = nm.containsKey("push") ? bool(nm.get("push"), "settings." + key + ".push") : stored.push();
        Notice n = new Notice(en, mail, push);
        if (!n.equals(stored) && n.enabled() && !n.mail() && !n.push()) {
            throw field("settings." + key + ".mail", "Bildirim açıkken en az bir kanal (e-posta ya da push) seçili olmalı. Bir kanal seçin ya da bildirimi kapatın.",
                    "While the notification is on, at least one channel (e-mail or push) must be chosen. Choose a channel or turn the notification off.");
        }
        return n;
    }

    // ── Yardımcılar ──────────────────────────────────────────────────────────────────────────────

    private static boolean bool(Object raw, String field) {
        if (raw instanceof Boolean b) return b;
        throw field(field, "Açık / kapalı değeri bekleniyor.", "An on / off value is expected.");
    }

    private static List<Integer> workdaysOrNull(Object raw) {
        if (!(raw instanceof List<?> list) || list.isEmpty() || list.size() > 7) return null;
        TreeSet<Integer> out = new TreeSet<>();
        for (Object o : list) {
            if (!(o instanceof Number n) || n.doubleValue() != Math.rint(n.doubleValue())) return null;
            int v = n.intValue();
            if (v < 1 || v > 7) return null;
            out.add(v);
        }
        return new ArrayList<>(out);
    }

    private static boolean strictWorkdays(Object raw) {
        List<Integer> p = workdaysOrNull(raw);
        return p != null && raw instanceof List<?> l && p.size() == l.size();
    }

    private static boolean sameInts(Object raw, List<Integer> stored) {
        List<Integer> p = workdaysOrNull(raw);
        return p != null && raw instanceof List<?> l && p.size() == l.size() && p.equals(stored);
    }

    private static String timeOrNull(Object raw) {
        if (!(raw instanceof String s)) return null;
        String t = s.trim();
        return OnCallRoutineTemplate.HHMM.matcher(t).matches() ? t : null;
    }

    private static List<String> timesOrNull(Object raw) {
        if (!(raw instanceof List<?> list) || list.size() > MAX_REMINDER_TIMES) return null;
        TreeSet<String> out = new TreeSet<>();
        for (Object o : list) {
            String t = timeOrNull(o);
            if (t == null) return null;
            out.add(t);
        }
        return new ArrayList<>(out);
    }

    private static boolean strictTimes(Object raw) {
        List<String> p = timesOrNull(raw);
        return p != null && raw instanceof List<?> l && p.size() == l.size();
    }

    private static FieldValidationException field(String field, String tr, String en) {
        return new FieldValidationException(field, Msg.t(tr, en));
    }

    // ── Yazma ────────────────────────────────────────────────────────────────────────────────────

    public static Map<String, Object> toWire(Settings s) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("enabled", s.enabled());
        m.put("workdays", new ArrayList<>(s.workdays()));
        m.put("skip_holidays", s.skipHolidays());
        m.put("day_start", s.dayStart());
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("enabled", s.reminders().enabled());
        r.put("times", new ArrayList<>(s.reminders().times()));
        r.put("section_deadlines", s.reminders().sectionDeadlines());
        r.put("due_morning", s.reminders().dueMorning());
        m.put("reminders", r);
        m.put("completion_notice", noticeWire(s.completionNotice()));
        m.put("handover_notice", noticeWire(s.handoverNotice()));
        if (!s.messageTemplates().isEmpty()) m.put("message_templates", new ArrayList<>(s.messageTemplates()));
        m.put("problems", problemsWire(s.problems()));
        // N-C (2026-12-24): gün özeti kanala, tamamlanmayan gün için müdür bildirimi — varsayılan kapalı
        m.put("channel_summary", s.channelSummary());
        m.put("manager_notice", s.managerNotice());
        // N-B (2026-12-25): bağlı izlemesi sağlıklı görevi otomatik tamamlama — varsayılan kapalı
        m.put("auto_complete", s.autoComplete());
        return m;
    }

    /** Sorun ayarlarının tel biçimi (yanıtta HER ZAMAN — ön yüz varsayılanları buradan okur). */
    public static Map<String, Object> problemsWire(ProblemRules p) {
        ProblemRules r = p == null ? defaultProblems() : p;
        Map<String, Object> sla = new LinkedHashMap<>();
        sla.put("enabled", r.sla().enabled());
        sla.put("high_hours", r.sla().highHours());
        sla.put("medium_hours", r.sla().mediumHours());
        sla.put("low_hours", r.sla().lowHours());
        Map<String, Object> rec = new LinkedHashMap<>();
        rec.put("enabled", r.recurring().enabled());
        rec.put("count", r.recurring().count());
        rec.put("days", r.recurring().days());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("sla", sla);
        m.put("recurring", rec);
        return m;
    }

    /** Bildirim ayarının tel biçimi (şablon / ayar yanıtı ve gün sayfası {@code settings.completion_notice} — tek kaynak). */
    static Map<String, Object> noticeWire(Notice n) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("enabled", n.enabled());
        m.put("mail", n.mail());
        m.put("push", n.push());
        return m;
    }

    /** Saklanan belge: sorun ayarları varsayılansa YAZILMAZ (paket B öncesi belgeler aynı kalır). */
    public static String toJson(Settings s) {
        Map<String, Object> m = toWire(s);
        if (defaultProblems().equals(s.problems())) m.remove("problems");
        // N-C: kapalıyken YAZILMAZ (eski belgeler birebir aynı kalır)
        if (!s.channelSummary()) m.remove("channel_summary");
        if (!s.managerNotice()) m.remove("manager_notice");
        if (!s.autoComplete()) m.remove("auto_complete");
        return JSON.writeValueAsString(m);
    }
}
