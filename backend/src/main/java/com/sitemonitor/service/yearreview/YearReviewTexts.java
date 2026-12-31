package com.sitemonitor.service.yearreview;

import com.sitemonitor.config.GlobalExceptionHandler.CodedConflictException;
import com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException;
import com.sitemonitor.service.evalstate.EvalStateSql;
import com.sitemonitor.util.Msg;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Yıl Özeti metinleri (2026-12-31): giriş, teşekkür, gelecek yıl daveti ve öne çıkanlar listesi — yıl × dil başına bir satır
 * ({@code year_review_texts}). Satır yoksa ya da bir alan boşsa varsayılan metin kullanılır (2026 için hazır metin, diğer
 * yıllar için genel metin). Kaydı yalnız GENEL yönetici yapar (denetleyici tarafta); yalnız gönderilen alanlar yazılır, sürüm
 * ({@code version}) eşleşmezse 409 {@code CONCURRENT_MODIFICATION}. Değişiklik yoksa yazım ve denetim kaydı yoktur.
 */
@Service
public class YearReviewTexts {

    public static final int INTRO_MAX = 2000;
    public static final int THANKS_MAX = 2000;
    public static final int INVITE_MAX = 1000;
    public static final int HIGHLIGHTS_MAX = 15;
    public static final int HIGHLIGHT_TITLE_MAX = 80;
    public static final int HIGHLIGHT_BODY_MAX = 300;
    public static final List<String> LANGS = List.of("tr", "en");
    /** API alan adları (kalıcı). */
    public static final List<String> FIELDS = List.of("intro", "thanks", "invite", "highlights");

    static final JsonMapper JSON = JsonMapper.builder().build();

    private final JdbcTemplate jdbc;
    private final Clock clock;

    @Autowired
    public YearReviewTexts(JdbcTemplate base) {
        this(base, Clock.systemUTC());
    }

    YearReviewTexts(JdbcTemplate base, Clock clock) {
        this.jdbc = EvalStateSql.withQueryTimeout(base, YearReviewCompute.QUERY_TIMEOUT_SECONDS);
        this.clock = clock;
    }

    public record Highlight(String title, String body) { }

    /** Okunan metinler: {@code custom} = en az bir alan saklı değerden geliyor. */
    public record Texts(String lang, String intro, String thanks, String invite, List<Highlight> highlights, long version,
                        String updatedAt, String updatedBy, boolean custom) {

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("lang", lang);
            m.put("intro", intro);
            m.put("thanks", thanks);
            m.put("invite", invite);
            List<Map<String, Object>> hs = new ArrayList<>();
            for (Highlight h : highlights) {
                Map<String, Object> hm = new LinkedHashMap<>();
                hm.put("title", h.title());
                hm.put("body", h.body());
                hs.add(hm);
            }
            m.put("highlights", hs);
            m.put("version", version);
            m.put("updated_at", updatedAt);
            m.put("updated_by_name", updatedBy);
            m.put("custom", custom);
            return m;
        }
    }

    /** Kayıt sonucu: değişen alanlar (boş = yazım yok). */
    public record SaveResult(Texts texts, List<String> changed) { }

    public static String normLang(String lang) {
        String l = lang == null ? "" : lang.strip().toLowerCase(Locale.ROOT);
        return LANGS.contains(l) ? l : "tr";
    }

    public Texts read(int year, String lang) {
        String l = normLang(lang);
        List<Object[]> rows = jdbc.query("SELECT intro, thanks_text, invite_text, highlights_json, version, updated_at, "
                        + "updated_by_name FROM year_review_texts WHERE review_year = ? AND lang = ?",
                (rs, i) -> new Object[]{rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getLong(5),
                        rs.getString(6), rs.getString(7)}, year, l);
        Defaults d = defaults(year, l);
        if (rows.isEmpty()) return new Texts(l, d.intro, d.thanks, d.invite, d.highlights, 0, null, null, false);
        Object[] r = rows.get(0);
        List<Highlight> hs = parseHighlights((String) r[3]);
        boolean custom = r[0] != null || r[1] != null || r[2] != null || hs != null;
        return new Texts(l, or((String) r[0], d.intro), or((String) r[1], d.thanks), or((String) r[2], d.invite),
                hs == null ? d.highlights : hs, (Long) r[4], (String) r[5], (String) r[6], custom);
    }

    /**
     * Gönderilen alanları kaydeder. {@code body}: {@code version} (zorunlu tam sayı) + {@code intro} / {@code thanks} /
     * {@code invite} (metin; boş = varsayılana dön) + {@code highlights} ([{title, body}]; boş liste = varsayılana dön).
     */
    public SaveResult save(int year, String lang, Map<String, Object> body, String actor) {
        String l = normLang(lang);
        if (body == null) throw new FieldValidationException("version", Msg.t("Sürüm bilgisi eksik.", "The version is missing."));
        Object v = body.get("version");
        if (!(v instanceof Number n) || n.doubleValue() != Math.floor(n.doubleValue()) || n.longValue() < 0) {
            throw new FieldValidationException("version",
                    Msg.t("Sürüm bilgisi eksik ya da geçersiz.", "The version is missing or invalid."));
        }
        long expected = n.longValue();
        Texts current = read(year, l);
        // Doğrulama (yalnız gönderilen alanlar) — hiçbir şey yazılmadan önce.
        String intro = body.containsKey("intro") ? text(body.get("intro"), "intro", INTRO_MAX) : null;
        String thanks = body.containsKey("thanks") ? text(body.get("thanks"), "thanks", THANKS_MAX) : null;
        String invite = body.containsKey("invite") ? text(body.get("invite"), "invite", INVITE_MAX) : null;
        List<Highlight> highlights = body.containsKey("highlights") ? highlights(body.get("highlights")) : null;
        if (current.version() != expected) {
            Map<String, Object> extra = new LinkedHashMap<>();
            extra.put("current_version", current.version());
            extra.put("updated_by_name", current.updatedBy());
            extra.put("updated_at", current.updatedAt());
            throw new CodedConflictException("CONCURRENT_MODIFICATION", Msg.t(
                    "Metinler siz açtıktan sonra başka biri tarafından değiştirildi. Son hâli yükleyip yeniden deneyin.",
                    "Someone else changed these texts after you opened them. Load the latest version and try again."), extra);
        }
        Defaults d = defaults(year, l);
        List<String> changed = new ArrayList<>();
        // Saklı değer: varsayılana eşit / boş → null (varsayılan kullanılır).
        String newIntro = current.intro(), newThanks = current.thanks(), newInvite = current.invite();
        List<Highlight> newHighlights = current.highlights();
        if (body.containsKey("intro")) {
            String eff = intro == null ? d.intro : intro;
            if (!eff.equals(current.intro())) { changed.add("intro"); newIntro = eff; }
        }
        if (body.containsKey("thanks")) {
            String eff = thanks == null ? d.thanks : thanks;
            if (!eff.equals(current.thanks())) { changed.add("thanks"); newThanks = eff; }
        }
        if (body.containsKey("invite")) {
            String eff = invite == null ? d.invite : invite;
            if (!eff.equals(current.invite())) { changed.add("invite"); newInvite = eff; }
        }
        if (body.containsKey("highlights")) {
            List<Highlight> eff = highlights == null || highlights.isEmpty() ? d.highlights : highlights;
            if (!eff.equals(current.highlights())) { changed.add("highlights"); newHighlights = eff; }
        }
        if (changed.isEmpty()) return new SaveResult(current, List.of());
        String now = YearReviewPeriod.ISO.format(clock.instant());
        String sIntro = stored(newIntro, d.intro), sThanks = stored(newThanks, d.thanks), sInvite = stored(newInvite, d.invite);
        String sHighlights = newHighlights.equals(d.highlights) ? null : writeHighlights(newHighlights);
        String who = actor == null ? null : (actor.length() > 200 ? actor.substring(0, 200) : actor);
        int rows;
        if (expected == 0) {
            try {
                rows = jdbc.update("INSERT INTO year_review_texts (review_year, lang, intro, thanks_text, invite_text, "
                                + "highlights_json, version, updated_at, updated_by_name) VALUES (?, ?, ?, ?, ?, ?, 1, ?, ?)",
                        year, l, sIntro, sThanks, sInvite, sHighlights, now, who);
            } catch (DataIntegrityViolationException e) {
                rows = 0;
            }
        } else {
            rows = jdbc.update("UPDATE year_review_texts SET intro = ?, thanks_text = ?, invite_text = ?, highlights_json = ?, "
                            + "version = version + 1, updated_at = ?, updated_by_name = ? "
                            + "WHERE review_year = ? AND lang = ? AND version = ?",
                    sIntro, sThanks, sInvite, sHighlights, now, who, year, l, expected);
        }
        if (rows != 1) {
            Texts latest = read(year, l);
            Map<String, Object> extra = new LinkedHashMap<>();
            extra.put("current_version", latest.version());
            extra.put("updated_by_name", latest.updatedBy());
            extra.put("updated_at", latest.updatedAt());
            throw new CodedConflictException("CONCURRENT_MODIFICATION", Msg.t(
                    "Metinler aynı anda başka biri tarafından kaydedildi. Son hâli yükleyip yeniden deneyin.",
                    "Someone else saved these texts at the same time. Load the latest version and try again."), extra);
        }
        return new SaveResult(read(year, l), changed);
    }

    // ── Doğrulama ───────────────────────────────────────────────────────────────

    private static String text(Object raw, String field, int max) {
        if (raw == null) return null;
        if (!(raw instanceof String s)) {
            throw new FieldValidationException(field, Msg.t("Bu alan metin olmalı.", "This field must be text."));
        }
        String t = s.replace("\r\n", "\n").replace('\r', '\n').strip();
        if (t.isEmpty()) return null;
        if (t.codePointCount(0, t.length()) > max) {
            throw new FieldValidationException(field, Msg.t("En çok " + max + " karakter yazılabilir.",
                    "At most " + max + " characters are allowed."));
        }
        return t;
    }

    private static List<Highlight> highlights(Object raw) {
        if (raw == null) return null;
        if (!(raw instanceof List<?> list)) {
            throw new FieldValidationException("highlights", Msg.t("Öne çıkanlar bir liste olmalı.", "Highlights must be a list."));
        }
        if (list.size() > HIGHLIGHTS_MAX) {
            throw new FieldValidationException("highlights", Msg.t("En çok " + HIGHLIGHTS_MAX + " madde eklenebilir.",
                    "At most " + HIGHLIGHTS_MAX + " items can be added."));
        }
        List<Highlight> out = new ArrayList<>();
        for (int i = 0; i < list.size(); i++) {
            if (!(list.get(i) instanceof Map<?, ?> m)) {
                throw new FieldValidationException("highlights[" + i + "]", Msg.t("Madde biçimi geçersiz.", "Invalid item."));
            }
            String title = text(m.get("title"), "highlights[" + i + "].title", HIGHLIGHT_TITLE_MAX);
            String bodyText = text(m.get("body"), "highlights[" + i + "].body", HIGHLIGHT_BODY_MAX);
            if (title == null) {
                throw new FieldValidationException("highlights[" + i + "].title",
                        Msg.t("Madde başlığı boş olamaz.", "The item title cannot be empty."));
            }
            out.add(new Highlight(title.replace('\n', ' '), bodyText == null ? "" : bodyText));
        }
        return out;
    }

    private static String stored(String value, String def) {
        return value == null || value.equals(def) ? null : value;
    }

    private static String or(String v, String def) {
        return v == null || v.isBlank() ? def : v;
    }

    static List<Highlight> parseHighlights(String json) {
        if (json == null || json.isBlank()) return null;
        try {
            List<Map<String, Object>> raw = JSON.readValue(json, new TypeReference<List<Map<String, Object>>>() { });
            List<Highlight> out = new ArrayList<>();
            for (Map<String, Object> m : raw) {
                Object t = m.get("title");
                if (!(t instanceof String ts) || ts.isBlank()) continue;
                Object b = m.get("body");
                out.add(new Highlight(ts, b instanceof String bs ? bs : ""));
                if (out.size() >= HIGHLIGHTS_MAX) break;
            }
            return out.isEmpty() ? null : out;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String writeHighlights(List<Highlight> hs) {
        List<Map<String, Object>> raw = new ArrayList<>();
        for (Highlight h : hs) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("title", h.title());
            m.put("body", h.body());
            raw.add(m);
        }
        return JSON.writeValueAsString(raw);
    }

    // ── Varsayılan metinler ─────────────────────────────────────────────────────

    record Defaults(String intro, String thanks, String invite, List<Highlight> highlights) { }

    static Defaults defaults(int year, String lang) {
        boolean en = "en".equals(lang);
        int next = year + 1;
        if (year == 2026) {
            return en ? new Defaults(
                    "2026 was a busy and productive year for Site Monitor. From certificates to database queries, from on-call "
                            + "routines to the quantum transition, we watched a great deal together and caught many problems early. "
                            + "Below you will find the year in numbers and the highlights.",
                    "Thank you to every team and every person who used Site Monitor this year, reported problems, suggested "
                            + "improvements and brought their processes onto it. Every report and every idea made the product better.",
                    "Let us keep improving Site Monitor together in 2027. Send us your needs, ideas and the problems you run into "
                            + "with the \"Report a problem\" option in the app; we read every report.",
                    HIGHLIGHTS_2026_EN)
                    : new Defaults(
                    "2026, Site Monitor için yoğun ve verimli bir yıl oldu. Sertifikalardan veritabanı sorgularına, nöbet "
                            + "rutinlerinden kuantum geçişine kadar birlikte çok şey izledik, pek çok sorunu erkenden yakaladık. "
                            + "Aşağıda yılın rakamlarını ve öne çıkanları bulabilirsiniz.",
                    "Bu yıl Site Monitor'ü kullanan, sorun bildiren, öneri getiren ve süreçlerini bu ortama taşıyan bütün "
                            + "takımlarımıza ve kullanıcılarımıza teşekkür ederiz. Her bildirim ve her öneri ürünü daha iyi hâle getirdi.",
                    "2027'de Site Monitor'ü birlikte geliştirmeye devam edelim. İhtiyaçlarınızı, fikirlerinizi ve karşılaştığınız "
                            + "sorunları uygulamadaki \"Sorun bildir\" seçeneğiyle bize iletin; her bildirimi okuyoruz.",
                    HIGHLIGHTS_2026_TR);
        }
        return en ? new Defaults(
                "Here is how " + year + " went on Site Monitor: the year in numbers, the work of our teams and what changed in "
                        + "the product.",
                "Thank you to every team and every person who used Site Monitor in " + year + ", reported problems and "
                        + "suggested improvements.",
                "Let us keep improving Site Monitor together in " + next + ". Send us your ideas and problems with the "
                        + "\"Report a problem\" option in the app.",
                List.of())
                : new Defaults(
                year + " yılı Site Monitor'de nasıl geçti: yılın rakamları, takımlarımızın emeği ve üründe neler değişti.",
                year + " yılında Site Monitor'ü kullanan, sorun bildiren ve öneri getiren bütün takımlarımıza ve "
                        + "kullanıcılarımıza teşekkür ederiz.",
                next + " yılında Site Monitor'ü birlikte geliştirmeye devam edelim. Fikirlerinizi ve sorunları uygulamadaki "
                        + "\"Sorun bildir\" seçeneğiyle bize iletin.",
                List.of());
    }

    static final List<Highlight> HIGHLIGHTS_2026_TR = List.of(
            new Highlight("Kuantum Geçişi analizi", "Chrome'un 15 Mart 2027 kuralına hazırlık: sertifika zincirleri, TLS 1.3 ve "
                    + "hibrit anahtar değişimi tek sayfada; toplu tarama, tedarikçi takibi ve ilerleme grafikleri."),
            new Highlight("Nöbet Rutinleri", "Takımların günlük, haftalık ve aylık nöbet görevleri; sorumlu, devir notu, sorun "
                    + "kaydı ve uyum raporlarıyla."),
            new Highlight("Kanal Teknik Hata Raporları", "Kanal başına şablon, otomatik oranlar, PO onayı ve yöneticilere hazır "
                    + "PDF ile aylık rapor."),
            new Highlight("Kişisel Panom ve TV modu", "Herkesin kendi kutularıyla kurduğu pano; duvar ekranı için otomatik dönen "
                    + "TV görünümü."),
            new Highlight("Veritabanı sorgu izleme", "Yalnız okuyan güvenli SELECT sorgularıyla iş kurallarını izleme; eşikler, "
                    + "akıllı kurallar ve ayrıntılı alarm postası."),
            new Highlight("Nabız izleme", "Zamanlanmış işlerin çalışıp çalışmadığını işin kendisinin haber vermesiyle izleme; "
                    + "gecikme, hata ve uzun süren çalışma alarmları."),
            new Highlight("Alarm iletimi", "Bir takımın alarmlarını başka takımlara ya da seçilen kişilere de iletebilmesi."),
            new Highlight("Yönetici özeti", "Aylık erişilebilirlik, alarm, yenileme ve kuantum durumunu tek e-postada toplayan "
                    + "yönetici raporu."),
            new Highlight("7/24 konsolu", "İzleme ekibine açık alarmları, arama listesini ve kapsamı tek ekranda gösteren konsol."),
            new Highlight("Çok pod / yüksek erişilebilirlik", "Uygulamanın birden çok kopyayla, çift kontrol, çift alarm ya da "
                    + "kayıp bildirim olmadan çalışabilmesi."));

    static final List<Highlight> HIGHLIGHTS_2026_EN = List.of(
            new Highlight("Quantum transition analysis", "Preparing for Chrome's 15 March 2027 rule: certificate chains, TLS 1.3 "
                    + "and hybrid key exchange on one page, with bulk scans, vendor follow-up and progress charts."),
            new Highlight("On-call routines", "Daily, weekly and monthly on-call tasks for teams, with owners, handover notes, "
                    + "problem records and compliance reports."),
            new Highlight("Channel technical error reports", "Monthly reports per channel with templates, automatic rates, PO "
                    + "approval and a ready PDF for management."),
            new Highlight("Personal dashboard and TV mode", "A dashboard everyone builds from their own widgets, plus a rotating "
                    + "TV view for wall displays."),
            new Highlight("Database query monitoring", "Watching business rules with safe, read-only SELECT queries: thresholds, "
                    + "smart rules and detailed alarm e-mails."),
            new Highlight("Heartbeat monitoring", "Scheduled jobs report in themselves, so late, failed and overrunning runs raise "
                    + "alarms."),
            new Highlight("Alarm forwarding", "Teams can forward their alarms to other teams or to chosen people."),
            new Highlight("Executive summary", "A monthly management e-mail with availability, alarms, renewals and quantum "
                    + "readiness."),
            new Highlight("24/7 console", "One screen for the monitoring team: open alarms, call lists and coverage."),
            new Highlight("Multi-pod / high availability", "The application runs as several copies with no duplicate checks, "
                    + "duplicate alarms or lost notifications."));
}
