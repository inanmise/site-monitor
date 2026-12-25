package com.sitemonitor.service;

import com.sitemonitor.model.UserPreference;
import com.sitemonitor.repository.UserPreferenceRepository;
import com.sitemonitor.util.Msg;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Kişisel arayüz tercihleri (2026-10-02, onaylı öneri 23): kullanıcı başına TEK JSON belgesi ({@code user_preferences}).
 *
 * <p><b>Belge şeması — üst düzey anahtarlar BEYAZ LİSTELİ ({@link #TOP_KEYS}); bilinmeyen anahtar 400:</b>
 * <ul>
 *   <li>{@code favorites}: {@code [{type, id, name?}]} — dokuz izleme türünden favoriler (en çok {@value #MAX_FAVORITES}).
 *       Tür + kimlik tekilleşir; {@code name} yalnız komut paletindeki etiket içindir (bayatlayabilir).</li>
 *   <li>{@code landingTab}: girişte açılacak sekme kimliği (biçim denetlenir; görünürlüğü istemci App.jsx'in
 *       VALID_TABS + görünürlük kurallarıyla denetler — bilinmeyen/yasak değer yok sayılır, Pano açılır).</li>
 *   <li>{@code landingTabPhone}: telefonda (ekran &lt; 768 px) açılacak sekme (D2 2026-12-03; biçim landingTab ile aynı,
 *       boş = telefonda da {@code landingTab}).</li>
 *   <li>{@code savedViews}: {@code {listeAnahtarı: [{name, params, default?}]}} — liste başına en çok {@value #MAX_VIEWS_PER_LIST}
 *       görünüm; {@code params} o sekmenin sayfa-durumu URL parametreleri (metin değerler). {@code default: true} (D2
 *       2026-12-03) = sayfa adresinde durum paramı yokken uygulanan varsayılan görünüm — liste başına EN ÇOK BİR (ilki kalır).</li>
 *   <li>{@code local}: tarayıcıdaki beyaz listeli localStorage tercihlerinin aynası ({@link #LOCAL_KEYS} +
 *       {@link #LOCAL_PREFIXES} — ön yüz {@code hooks/userPrefsModel.js} ile AYNI liste; sapmayı
 *       {@code userPrefsWhitelistSync.test.js} yakalar).</li>
 * </ul>
 *
 * <p><b>Birleştirme:</b> PUT KISMİ bir nesnedir; verilen üst düzey anahtar belgedekinin YERİNE geçer, {@code null} anahtarı
 * siler. Tek istisna {@code local}: GİRDİ BAZINDA birleşir (değer {@code null} = o girdiyi sil) — iki cihazın farklı
 * tercihleri birbirini ezmesin (anahtar başına son yazan kazanır).
 *
 * <p><b>Sınırlar:</b> belge en çok {@value #MAX_BYTES} bayt (UTF-8 JSON); aşımı 400 {@code PREFERENCES_TOO_LARGE}. Hata metinleri arayüz dilinde
 * ({@link Msg#t}).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class UserPreferencesService {

    public static final int MAX_BYTES = 64 * 1024;
    /** Belge {@link #MAX_BYTES} sınırını aşınca 400 yanıtının kararlı kodu (istemci tanır — ad kalıcı). */
    public static final String PREFERENCES_TOO_LARGE = "PREFERENCES_TOO_LARGE";
    public static final int MAX_FAVORITES = 200;
    public static final int MAX_VIEWS_PER_LIST = 50;
    public static final int MAX_VIEW_LISTS = 40;
    public static final int MAX_VIEW_NAME = 60;
    public static final int MAX_VIEW_PARAMS = 30;
    public static final int MAX_PARAM_VALUE = 500;
    public static final int MAX_FAVORITE_NAME = 300;
    public static final int MAX_LOCAL_VALUE = 16 * 1024;

    public static final String FAVORITES = "favorites";
    public static final String LANDING_TAB = "landingTab";
    /** Telefonda (&lt; 768 px) açılış sekmesi (D2 2026-12-03) — boşsa {@link #LANDING_TAB} geçerlidir. */
    public static final String LANDING_TAB_PHONE = "landingTabPhone";
    public static final String SAVED_VIEWS = "savedViews";
    public static final String LOCAL = "local";
    /**
     * "Panom" kişisel pano yerleşimi (2026-10-11): {@code {v:1, widgets:[{id, type, size, style?, scope?, title?, thresholds?}],
     * range?, refreshSec?, phoneWidgets?}} — P-C 2026-12-24 alanları geçersizse düşer.
     */
    public static final String DASHBOARD = "dashboard";
    public static final int MAX_WIDGETS = 24;
    public static final Set<String> WIDGET_SIZES = Set.of("sm", "md", "lg");
    /**
     * Kutu görünümü (2026-10-13, kullanıcı kararı: Grafana "stat panel"): {@code stat} = kutunun tüm zemini durum rengine
     * boyanır. Alan yoksa klasik görünüm. Bilinmeyen değer REDDEDİLMEZ, düşürülür — daha yeni bir istemcinin eklediği
     * görünüm eski sunucuda kaydı bozmasın (kutu klasik görünüme döner).
     */
    public static final Set<String> WIDGET_STYLES = Set.of("stat");
    private static final java.util.regex.Pattern WIDGET_ID = java.util.regex.Pattern.compile("[a-z0-9-]{1,40}");
    private static final java.util.regex.Pattern WIDGET_TYPE = java.util.regex.Pattern.compile("[a-z_]{1,40}");

    /** Üst düzey anahtar beyaz listesi. */
    public static final Set<String> TOP_KEYS = Set.of(FAVORITES, LANDING_TAB, LANDING_TAB_PHONE, SAVED_VIEWS, LOCAL, DASHBOARD);

    /** Favori olabilen izleme türleri — sekme kimlikleriyle aynı (GlobalSearchService.MONITOR_KINDS). */
    public static final Set<String> MONITOR_TYPES =
            Set.of("http", "ping", "port", "dns", "domain", "keyword", "page", "pagespeed", "scripted", "dbquery",
                    "heartbeat");   // nabız izlemesi (12. tür, 2026-11-26) — ön yüz userPrefsModel.MONITOR_TYPES ile aynı

    /**
     * Kullanıcının tema seçimi (2026-10-05, ürün kararı: "kullanıcının şema seçimlerini hatırlayalım, sonraki
     * oturumlarında otomatik olarak o temada açalım") — ön yüz ThemeProvider'ın localStorage anahtarı. Değer
     * {@link ThemeCatalog} kimliği olmalı; bilinmeyen değer SESSİZCE YOK SAYILIR (400 değil — aynı PUT'taki diğer tercihler
     * düşmesin). Yöneticinin listeden kaldırdığı tema bilinen bir kimliktir → saklanır; istemci varsayılana düşer, tema
     * yeniden açılınca kişinin seçimi geri gelir.
     */
    public static final String THEME_LOCAL_KEY = "site-monitor-theme";

    /**
     * Sunucuda aynalanan localStorage anahtarları (TAM ad). Ön yüz {@code LOCAL_PREF_KEYS} ile birebir aynı — oturum,
     * taslak, önbellek, tur durumu, dil ve kişisel "son kullanılanlar" BİLİNÇLİ OLARAK yok. Tema 2026-10-05'ten beri
     * aynalanır ({@link #THEME_LOCAL_KEY}).
     */
    public static final List<String> LOCAL_KEYS = List.of(
            "sidebar-open", "today-panel-open",
            "certtable-view", "certtable-presets",
            "sm.audit.savedViews", "sm.audit.insightsOpen",
            "inventory-view", "inventory-saved-views", "inv-hygiene-open", "inv-stats-open",
            "cfg-health-open",
            "wr-thisweek-open", "wr-completion-open", "wr-help-open",
            "sm.userpush.sections",
            "renewal-view", "renewal-guide-platform",
            "sm.incidents.view", "incidents-banner-dismissed",
            "sm.warnings.view", "uptime-scope",
            "sm.checkRun.teams",
            "site-monitor-theme",
            // Kayıtta 7/24 onayı (2026-11-15): bu izleme için bir daha sorma listesi
            "sm.noc.noAsk",
            // Giriş sonrası eksikler penceresi (2026-11-15): daha sonra hatırlat / bir daha gösterme kararı — başka cihazda da
            "sm.gaps.state",
            // D2 (2026-12-03): sekme başlığında okunmamış sayı, masaüstü bildirimi ayarı ve eski görünüm kayıtlarının
            // (certtable-presets, inventory-saved-views, sm.audit.savedViews — üçü de aynalı) yeni yapıya taşındığı
            // listeler; işaret de aynalanır ki başka cihaz silinmiş eski görünümü geri getirmesin
            "sm.notify.title", "sm.notify.desktop", "sm.views.migrated");

    /** Önekli aileler (liste başına sayfa boyutu, izleme türü başına "Şimdi Kontrol Et" takım seçimi). */
    public static final List<String> LOCAL_PREFIXES = List.of("sm.pageSize.", "sm.checkRun.teams.");

    private static final Pattern TAB_ID = Pattern.compile("^[a-z][a-z0-9-]{0,39}$");
    private static final Pattern LIST_KEY = Pattern.compile("^[a-z][a-z0-9-]{0,39}$");
    private static final Pattern PARAM_KEY = Pattern.compile("^[A-Za-z][A-Za-z0-9_]{0,39}$");
    private static final Pattern LOCAL_SUFFIX = Pattern.compile("^[A-Za-z0-9._:-]{1,80}$");
    private static final Pattern MONITOR_ID = Pattern.compile("^[0-9]{1,18}$");

    private static final DateTimeFormatter ISO =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'").withZone(ZoneOffset.UTC);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final UserPreferenceRepository repo;

    /** Birleştirme sonucu: güncel belge, değişen üst düzey anahtarlar, yazım anı. */
    public record Result(Map<String, Object> prefs, Set<String> changed, String updatedAt) { }

    /** Okunan belge: satır yoksa boş belge + {@code updatedAt = null}. */
    public record Snapshot(Map<String, Object> prefs, String updatedAt) { }

    /** localStorage anahtarı aynalanabilir mi (tam ad ya da önekli aile + güvenli sonek). */
    public static boolean isLocalKey(String key) {
        if (key == null || key.isEmpty()) return false;
        if (LOCAL_KEYS.contains(key)) return true;
        for (String p : LOCAL_PREFIXES) {
            if (key.startsWith(p) && LOCAL_SUFFIX.matcher(key.substring(p.length())).matches()) return true;
        }
        return false;
    }

    @Transactional(readOnly = true)
    public Snapshot get(long userId) {
        return repo.findById(userId)
                .map(r -> new Snapshot(parse(r.getPrefs()), r.getUpdatedAt()))
                .orElseGet(() -> new Snapshot(new LinkedHashMap<>(), null));
    }

    /**
     * Kısmi yamayı kullanıcının belgesine uygular ve kaydeder. Doğrulama hatası {@link IllegalArgumentException}
     * (GlobalExceptionHandler → 400) — belge DEĞİŞMEZ. Yalnız değişen anahtar varsa yazar.
     */
    @Transactional
    public Result merge(long userId, Map<String, Object> patch) {
        if (patch == null) throw new IllegalArgumentException(Msg.t("Tercih gövdesi boş.", "Preferences body is empty."));
        for (String k : patch.keySet()) {
            if (!TOP_KEYS.contains(k)) {
                throw new IllegalArgumentException(Msg.t("Bilinmeyen tercih anahtarı: " + k, "Unknown preference key: " + k));
            }
        }
        UserPreference row = repo.findById(userId).orElse(null);
        Map<String, Object> before = row == null ? new LinkedHashMap<>() : parse(row.getPrefs());
        Map<String, Object> next = new LinkedHashMap<>(before);

        if (patch.containsKey(FAVORITES)) putOrRemove(next, FAVORITES, normalizeFavorites(patch.get(FAVORITES)));
        if (patch.containsKey(LANDING_TAB)) putOrRemove(next, LANDING_TAB, normalizeLandingTab(patch.get(LANDING_TAB)));
        if (patch.containsKey(LANDING_TAB_PHONE)) putOrRemove(next, LANDING_TAB_PHONE, normalizeLandingTab(patch.get(LANDING_TAB_PHONE)));
        if (patch.containsKey(SAVED_VIEWS)) putOrRemove(next, SAVED_VIEWS, normalizeSavedViews(patch.get(SAVED_VIEWS)));
        if (patch.containsKey(LOCAL)) putOrRemove(next, LOCAL, mergeLocal(before.get(LOCAL), patch.get(LOCAL)));
        if (patch.containsKey(DASHBOARD)) putOrRemove(next, DASHBOARD, normalizeDashboard(patch.get(DASHBOARD), before.get(DASHBOARD)));

        // JSON metniyle karşılaştır: okunan belgede kimlik Integer, normalleşmişte Long — değer aynıyken "değişti" denmesin.
        Set<String> changed = new LinkedHashSet<>();
        for (String k : TOP_KEYS) if (!Objects.equals(writeValue(before.get(k)), writeValue(next.get(k)))) changed.add(k);

        String json = write(next);
        if (json.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) {
            // Kararlı kod (P-A, 2026-12-25): istemci bunu tanıyıp "pano kaydedilemedi — belge çok büyük" bildirimini gösterir
            // (ör. başka sekmenin eklediği saklı ek panolar geri eklenince sınır aşıldığında); belge DEĞİŞMEZ.
            throw new com.sitemonitor.config.GlobalExceptionHandler.CodedBadRequestException(PREFERENCES_TOO_LARGE, Msg.t(
                    "Tercih belgesi çok büyük (en çok " + (MAX_BYTES / 1024) + " KB); kaydedilmedi. Kullanmadığınız bir panoyu ya da kutuyu kaldırıp yeniden deneyin.",
                    "The preferences document is too large (max " + (MAX_BYTES / 1024) + " KB) and was not saved. Remove a dashboard or widget you don't use and try again."));
        }
        if (changed.isEmpty() && row != null) return new Result(next, changed, row.getUpdatedAt());

        if (row == null) {
            row = new UserPreference();
            row.setUserId(userId);
        }
        String now = ISO.format(Instant.now());
        row.setPrefs(json);
        row.setUpdatedAt(now);
        repo.save(row);
        return new Result(next, changed, now);
    }

    // ── Normalleştirme / doğrulama ───────────────────────────────────────────────────────────────

    private static void putOrRemove(Map<String, Object> doc, String key, Object value) {
        if (value == null) doc.remove(key); else doc.put(key, value);
    }

    /** {@code [{type, id, name?}]} → tekil, sınırlı liste; null = anahtarı sil. */
    static List<Map<String, Object>> normalizeFavorites(Object raw) {
        if (raw == null) return null;
        if (!(raw instanceof List<?> list)) throw bad("favorites bir dizi olmalı.", "favorites must be an array.");
        if (list.size() > MAX_FAVORITES) {
            throw bad("En çok " + MAX_FAVORITES + " favori izleme eklenebilir.", "At most " + MAX_FAVORITES + " favourite monitors are allowed.");
        }
        List<Map<String, Object>> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> m)) throw bad("Geçersiz favori kaydı.", "Invalid favourite entry.");
            String type = m.get("type") == null ? "" : String.valueOf(m.get("type"));
            if (!MONITOR_TYPES.contains(type)) throw bad("Geçersiz favori türü: " + type, "Invalid favourite type: " + type);
            long id = monitorId(m.get("id"));
            if (!seen.add(type + ":" + id)) continue;
            Map<String, Object> f = new LinkedHashMap<>();
            f.put("type", type);
            f.put("id", id);
            Object name = m.get("name");
            if (name != null && !String.valueOf(name).isBlank()) f.put("name", trunc(String.valueOf(name).trim(), MAX_FAVORITE_NAME));
            out.add(f);
        }
        return out;
    }

    private static long monitorId(Object raw) {
        String s = raw == null ? "" : String.valueOf(raw).trim();
        if (raw instanceof Number n && !(raw instanceof Double) && !(raw instanceof Float)) s = String.valueOf(n.longValue());
        if (!MONITOR_ID.matcher(s).matches()) throw bad("Geçersiz izleme kimliği.", "Invalid monitor id.");
        long id = Long.parseLong(s);
        if (id < 1) throw bad("Geçersiz izleme kimliği.", "Invalid monitor id.");
        return id;
    }

    /**
     * "Panom" yerleşimi (2026-10-11): {@code {v:1, widgets:[{id, type, size}]}} — en çok {@value #MAX_WIDGETS} kutu, kimlik
     * tekil ({@code [a-z0-9-]}), tür biçimi ({@code [a-z_]}; bilinmeyen tür istemcide gizlenir — yeni sürümde eklenen kutu
     * eski istemcide düşmesin diye burada katalog denetimi yok), boyut sm|md|lg. null = anahtarı sil (varsayılana dön).
     * Önceki belgesiz çağrı = {@link #normalizeDashboard(Object, Object)} saklı belge olmadan.
     */
    static Map<String, Object> normalizeDashboard(Object raw) {
        return normalizeDashboard(raw, null);
    }

    // ── P-A birden çok pano (2026-12-25) ──────────────────────────────────────────────────────────────────────────────

    /** Bir kişinin en çok pano sayısı (ilki "Panom" = belgenin kendisi + en çok 7 ek pano). Ön yüz dashboardsModel ile aynı. */
    public static final int MAX_DASHBOARDS = 8;
    /** Pano adı en çok bu kadar kod noktası. */
    public static final int MAX_DASHBOARD_NAME = 40;
    /** İlk panonun (belgenin kendisi) sabit kimliği — ek panolar bu kimliği alamaz. */
    public static final String MAIN_DASHBOARD_ID = "main";
    /** Takım panosu sekmelerinin kimlik öneki (istemcide {@code team-<id>}) — ek panolar bu önekle başlayamaz. */
    public static final String TEAM_DASHBOARD_PREFIX = "team-";
    /** Ek pano listesinin anahtarı (belgenin İÇİNDE — eski pod üst düzey bilinmeyen anahtarı her kayıtta silerdi). */
    public static final String DASHBOARDS_KEY = "dashboards";

    /**
     * Pano belgesi (P-A 2026-12-25): {@code {v:1, widgets, range?, refreshSec?, phoneWidgets?, name?, active?,
     * dashboards?:[{id, name, widgets, range?, refreshSec?, phoneWidgets?}]}}. İlk pano ("Panom") belgenin kendisidir —
     * eski istemci / eski pod onu bugünkü gibi okur ve yazar. Ek panolar BELGENİN İÇİNDE durur (üst düzey ayrı anahtar
     * değil): eski pod okurken bilinmeyen üst düzey anahtarı düşürür ve her kayıtta silerdi; iç alan ise yalnız eski pod
     * PANOYU kaydederse düşer (istemci bunu görür ve bir kez söyler).
     *
     * <p><b>Birleştirme kuralları:</b> yamada {@code dashboards} anahtarı YOKSA (eski istemci) saklı ek panolar, ad ve etkin
     * sekme korunur. Varsa yamanın listesi geçer; ama saklı belgede olup ne yamada ne de yamanın {@code known} listesinde
     * (istemcinin değişikliği hesapladığı belgede gördüğü kimlikler — saklanmaz) bulunan pano korunur ve sona eklenir: başka
     * sekmenin eklediği panoyu eski kopyadan yapılan kayıt sessizce silmesin. {@code null} yama ek pano varken ilk panoyu
     * varsayılana döndürür (widgets alanı yazılmaz), ek panolar kalır. Geçersiz ek pano (kimlik / ad / kutu kuralı) DÜŞER,
     * istek reddedilmez — saklı kopyası varsa (aynı kimlik) o kopya korunur; ilk panonun kutu kuralları bugünkü gibi 400 verir.
     */
    static Map<String, Object> normalizeDashboard(Object raw, Object stored) {
        Map<?, ?> st = stored instanceof Map<?, ?> sm ? sm : null;
        if (raw == null) {
            List<Map<String, Object>> keep = storedExtras(st);
            if (keep.isEmpty()) return null;
            Map<String, Object> doc = new LinkedHashMap<>();
            doc.put("v", 1);
            String name = st == null ? null : normalizeDashboardName(st.get("name"));
            if (name != null) doc.put("name", name);
            String active = st == null ? null : normalizeActiveDashboard(st.get("active"));
            if (active != null) doc.put("active", active);
            doc.put(DASHBOARDS_KEY, keep);
            return doc;
        }
        if (!(raw instanceof Map<?, ?> m)) throw bad("dashboard bir nesne olmalı.", "dashboard must be an object.");
        // İlk pano varsayılan düzende (widgets yok) ama ek pano listesi var: ilk panonun kutuları yazılmaz — istemci varsayılanı
        // çizer (null sıfırlamasıyla aynı anlam). Ek pano listesi YOKSA widgets bugünkü gibi zorunlu (400).
        boolean mainDefault = m.get("widgets") == null && m.get(DASHBOARDS_KEY) instanceof List<?>;
        Map<String, Object> doc = mainDefault ? new LinkedHashMap<>(Map.of("v", 1)) : normalizeLayoutBody(m);
        String name;
        List<Map<String, Object>> extras;
        if (m.get(DASHBOARDS_KEY) instanceof List<?> list) {
            name = normalizeDashboardName(m.get("name"));
            // Yamadaki GEÇERSİZ ek pano (ad / kutu kuralı) saklı kopyası varsa onunla korunur: kimliği istemcinin "known"
            // listesinde olduğundan aşağıdaki geri ekleme onu atlardı — pano sessizce silinirdi (inceleme 2026-12-25).
            Map<String, Map<String, Object>> storedById = new LinkedHashMap<>();
            for (Map<String, Object> s : storedExtras(st)) storedById.put(String.valueOf(s.get("id")), s);
            extras = normalizeExtraDashboards(list, storedById);
            Set<String> mentioned = new LinkedHashSet<>();
            for (Map<String, Object> e : extras) mentioned.add(String.valueOf(e.get("id")));
            if (m.get("known") instanceof List<?> kl) {
                int n = 0;
                for (Object k : kl) {
                    if (++n > 64) break;
                    if (k instanceof String ks && WIDGET_ID.matcher(ks).matches()) mentioned.add(ks);
                }
            }
            for (Map<String, Object> s : storedExtras(st)) {
                if (extras.size() >= MAX_DASHBOARDS - 1) break;
                if (!mentioned.contains(String.valueOf(s.get("id")))) extras.add(s);
            }
        } else {
            name = st == null ? null : normalizeDashboardName(st.get("name"));
            extras = storedExtras(st);
        }
        String active = m.containsKey("active") ? normalizeActiveDashboard(m.get("active"))
                : (st == null ? null : normalizeActiveDashboard(st.get("active")));
        // Varsayılan düzende ilk pano + hiç ek pano kalmadı: belge yok (null sıfırlamasıyla aynı; ad / etkin sekme anlamsız)
        if (mainDefault && extras.isEmpty()) return null;
        if (name != null) doc.put("name", name);
        if (active != null) doc.put("active", active);
        if (!extras.isEmpty()) doc.put(DASHBOARDS_KEY, extras);
        return doc;
    }

    /** Saklı belgenin ek panoları (bozuk girdi düşer — saklı belge eski bir sürümden kalma olabilir). */
    private static List<Map<String, Object>> storedExtras(Map<?, ?> stored) {
        if (stored == null || !(stored.get(DASHBOARDS_KEY) instanceof List<?> list)) return new ArrayList<>();
        return normalizeExtraDashboards(list);
    }

    /**
     * Ek pano listesi: her girdi {@code {id, name, widgets, …}}; kimlik {@code [a-z0-9-]{1,40}}, {@value #MAIN_DASHBOARD_ID}
     * değil, takım öneki değil, tekil; ad zorunlu; kutular ilk panonun kurallarıyla — kural dışı girdi DÜŞER (istek
     * reddedilmez). En çok {@code MAX_DASHBOARDS − 1} girdi.
     */
    static List<Map<String, Object>> normalizeExtraDashboards(List<?> list) {
        return normalizeExtraDashboards(list, Map.of());
    }

    /**
     * {@link #normalizeExtraDashboards(List)} + yedek: kimliği geçerli ama adı / gövdesi kural dışı girdi {@code fallback}'te
     * (saklı belge) aynı kimlikle varsa o saklı kopya aynı yerde kalır — geçersiz yama saklı panoyu silemez.
     */
    static List<Map<String, Object>> normalizeExtraDashboards(List<?> list, Map<String, Map<String, Object>> fallback) {
        List<Map<String, Object>> out = new ArrayList<>();
        Set<String> ids = new LinkedHashSet<>();
        int seen = 0;
        for (Object o : list) {
            if (out.size() >= MAX_DASHBOARDS - 1 || ++seen > 64) break;
            if (!(o instanceof Map<?, ?> e)) continue;
            String id = e.get("id") instanceof String s ? s : "";
            if (!WIDGET_ID.matcher(id).matches() || MAIN_DASHBOARD_ID.equals(id) || id.startsWith(TEAM_DASHBOARD_PREFIX)
                    || ids.contains(id)) continue;
            String name = normalizeDashboardName(e.get("name"));
            Map<String, Object> body = null;
            if (name != null) {
                try {
                    body = normalizeLayoutBody(e);
                } catch (IllegalArgumentException ex) {
                    body = null;
                }
            }
            if (body == null) {
                Map<String, Object> keep = fallback == null ? null : fallback.get(id);
                if (keep != null) {
                    ids.add(id);
                    out.add(new LinkedHashMap<>(keep));
                }
                continue;
            }
            ids.add(id);
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("id", id);
            entry.put("name", name);
            entry.putAll(body);
            out.add(entry);
        }
        return out;
    }

    /** Pano adı: 1–{@value #MAX_DASHBOARD_NAME} kod noktası, denetim / yön karakteri yok; kural dışı → null. */
    static String normalizeDashboardName(Object raw) {
        if (!(raw instanceof String s)) return null;
        String v = s.strip();
        if (v.isEmpty() || v.codePointCount(0, v.length()) > MAX_DASHBOARD_NAME) return null;
        for (int i = 0; i < v.length(); ) {
            int cp = v.codePointAt(i);
            if (forbiddenTitleChar(cp)) return null;
            i += Character.charCount(cp);
        }
        return v;
    }

    /** Etkin sekme kimliği (kendi pano ya da {@code team-<id>}); biçim dışı → null (yok sayılır, istek reddedilmez). */
    static String normalizeActiveDashboard(Object raw) {
        return raw instanceof String s && WIDGET_ID.matcher(s).matches() ? s : null;
    }

    /**
     * Takım panosu yerleşimi (P-A): ilk panonun kutu kuralları ({@link #normalizeLayoutBody}) — ad / etkin sekme / ek pano
     * alanları taşınmaz. Kural dışı kutu 400.
     */
    public static Map<String, Object> normalizeTeamLayout(Object raw) {
        if (!(raw instanceof Map<?, ?> m)) throw bad("Pano yerleşimi bir nesne olmalı.", "The dashboard layout must be an object.");
        return normalizeLayoutBody(m);
    }

    /** JSON metninin UTF-8 bayt uzunluğu (takım panosu sınırı). */
    public static int jsonBytes(Object value) {
        String json = writeValue(value);
        return json == null ? 0 : json.getBytes(StandardCharsets.UTF_8).length;
    }

    /** Map'i JSON metnine yazar (takım panosu saklama). */
    public static String toJson(Map<String, Object> value) { return write(value); }

    /** JSON metni → harita; bozuksa null. */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> fromJson(String json) {
        if (json == null || json.isBlank()) return null;
        try {
            Object o = JSON.readValue(json, Object.class);
            return o instanceof Map<?, ?> m ? (Map<String, Object>) m : null;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Tek pano gövdesi: kutular + pano düzeyi ayarlar (P-C) — ilk pano, ek panolar ve takım panosu aynı kuralla. Kutu kuralı
     * bozuksa 400 (IllegalArgumentException).
     */
    private static Map<String, Object> normalizeLayoutBody(Map<?, ?> m) {
        if (!(m.get("widgets") instanceof List<?> list)) throw bad("dashboard.widgets bir dizi olmalı.", "dashboard.widgets must be an array.");
        if (list.size() > MAX_WIDGETS) {
            throw bad("Panoya en çok " + MAX_WIDGETS + " kutu eklenebilir.", "At most " + MAX_WIDGETS + " widgets can be added to the dashboard.");
        }
        List<Map<String, Object>> widgets = new ArrayList<>();
        Set<String> ids = new LinkedHashSet<>();
        Set<String> kept = new LinkedHashSet<>();
        Set<String> singleSeen = new LinkedHashSet<>();
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> w)) throw bad("Pano kutusu bir nesne olmalı.", "A dashboard widget must be an object.");
            String id = String.valueOf(w.get("id"));
            String type = String.valueOf(w.get("type"));
            String size = String.valueOf(w.get("size"));
            if (!WIDGET_ID.matcher(id).matches() || !WIDGET_TYPE.matcher(type).matches() || !WIDGET_SIZES.contains(size)) {
                throw bad("Geçersiz pano kutusu.", "Invalid dashboard widget.");
            }
            if (!ids.add(id)) throw bad("Pano kutusu kimliği tekrarlanıyor.", "Duplicate dashboard widget id.");
            // P-B incelemesi (2026-12-25): not ve hızlı bağlantılar belgede BİRER tane — sonrakiler sessizce düşer (istemci
            // de ikinciyi eklemez; elle kurulmuş istek bayt tavanını kutu sayısıyla çarpamasın)
            if (SINGLE_INSTANCE_TYPES.contains(type) && !singleSeen.add(type)) continue;
            kept.add(id);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("id", id);
            out.put("type", type);
            out.put("size", size);
            if (w.get("style") instanceof String style && WIDGET_STYLES.contains(style)) out.put("style", style);
            Map<String, Object> scope = normalizeWidgetScope(w.get("scope"));
            if (scope != null) out.put("scope", scope);
            // P-C (2026-12-24): kişisel başlık + renkli panel eşikleri — geçersizse DÜŞÜRÜLÜR, istek reddedilmez (style kuralı)
            String title = normalizeWidgetTitle(w.get("title"));
            if (title != null) out.put("title", title);
            Map<String, Object> thresholds = normalizeWidgetThresholds(type, w.get("thresholds"));
            if (thresholds != null) out.put("thresholds", thresholds);
            // P-B (2026-12-24): kişisel not / hızlı bağlantılar — yalnız kendi türünde; geçersizse düşer, istek reddedilmez
            if (NOTE_TYPE.equals(type)) {
                String note = normalizeWidgetNote(w.get("note"));
                if (note != null) out.put("note", note);
            }
            if (QUICK_LINKS_TYPE.equals(type)) {
                List<Map<String, Object>> links = normalizeQuickLinks(w.get("links"));
                if (links != null) out.put("links", links);
            }
            widgets.add(out);
        }
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("v", 1);
        doc.put("widgets", widgets);
        // P-C: pano düzeyi ayarlar — geçersiz değer düşer (varsayılan geçerli olur), istek reddedilmez
        if (m.get("range") instanceof String range && DASHBOARD_RANGES.contains(range)) doc.put("range", range);
        Integer refresh = normalizeRefreshSec(m.get("refreshSec"));
        if (refresh != null) doc.put("refreshSec", refresh);
        List<String> phone = normalizePhoneWidgets(m.get("phoneWidgets"), kept);
        if (phone != null) doc.put("phoneWidgets", phone);
        return doc;
    }

    // ── P-B kişisel not + hızlı bağlantılar (2026-12-24) ────────────────────────────────────────────────────────────

    /** Not kutusunun türü; not metni yalnız bu türde saklanır. */
    public static final String NOTE_TYPE = "note";
    /** Hızlı bağlantılar kutusunun türü; bağlantı listesi yalnız bu türde saklanır. */
    public static final String QUICK_LINKS_TYPE = "quick_links";
    /** Belgede en çok BİR tane tutulan kutu türleri (sonrakiler düşer). */
    static final Set<String> SINGLE_INSTANCE_TYPES = Set.of(NOTE_TYPE, QUICK_LINKS_TYPE);
    /** Not en çok bu kadar karakter (kod noktası) — ön yüz personalModel.NOTE_MAX ile aynı. */
    public static final int MAX_NOTE_CHARS = 1000;
    /** Bir kutuda en çok bağlantı — ön yüz personalModel.LINKS_MAX ile aynı. */
    public static final int MAX_QUICK_LINKS = 12;
    /** Bağlantı adı en çok bu kadar karakter (kutu adı kuralı). */
    public static final int MAX_LINK_LABEL = 60;
    /** Dış adres en çok bu kadar karakter. */
    public static final int MAX_LINK_URL = 500;
    /** Uygulama içi bağlantıda en çok parametre ve parametre değeri uzunluğu. */
    public static final int MAX_LINK_PARAMS = 10;
    public static final int MAX_LINK_PARAM_VALUE = 200;

    /**
     * Not metni: düz metin, satır sonu (LF; CRLF / CR LF'e çevrilir) ve sekme serbest, başı / sonu kırpılır,
     * 1..{@value #MAX_NOTE_CHARS} kod noktası; başka kontrol karakteri, satır / paragraf ayırıcı, yön denetimi, BOM ve yarım
     * vekil yasak (kutu adı kuralı). Geçersiz → null (alan düşer, istek reddedilmez).
     */
    static String normalizeWidgetNote(Object raw) {
        if (!(raw instanceof String s)) return null;
        if (s.length() > MAX_NOTE_CHARS * 4) return null;
        String v = s.replace("\r\n", "\n").replace('\r', '\n').strip();
        if (v.isEmpty() || v.codePointCount(0, v.length()) > MAX_NOTE_CHARS) return null;
        for (int i = 0; i < v.length(); ) {
            int cp = v.codePointAt(i);
            if (cp != '\n' && cp != '\t' && forbiddenTitleChar(cp)) return null;
            i += Character.charCount(cp);
        }
        return v;
    }

    /**
     * Hızlı bağlantılar: en çok {@value #MAX_QUICK_LINKS} öğe, her biri {@code {label, tab, params?}} (uygulama içi sekme;
     * sekme biçimi {@code [a-z][a-z0-9-]}, geçerli sekme listesini ön yüz denetler) ya da {@code {label, url}} (yalnız http(s),
     * kullanıcı bilgisi yok, yazdırılabilir ASCII). Kural dışı öğe tek başına düşer; liste boş kalırsa alan düşer.
     */
    static List<Map<String, Object>> normalizeQuickLinks(Object raw) {
        if (!(raw instanceof List<?> list) || list.size() > MAX_QUICK_LINKS * 4) return null;
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object o : list) {
            if (out.size() >= MAX_QUICK_LINKS) break;
            Map<String, Object> link = normalizeQuickLink(o);
            if (link != null) out.add(link);
        }
        return out.isEmpty() ? null : out;
    }

    static Map<String, Object> normalizeQuickLink(Object raw) {
        if (!(raw instanceof Map<?, ?> m)) return null;
        String label = normalizeWidgetTitle(m.get("label"));
        if (label == null) return null;
        Object tab = m.get("tab");
        Object url = m.get("url");
        if ((tab == null) == (url == null)) return null;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("label", label);
        if (tab instanceof String t) {
            if (!TAB_ID.matcher(t).matches()) return null;
            Map<String, Object> params = normalizeLinkParams(m.get("params"));
            if (params == null) return null;
            out.put("tab", t);
            if (!params.isEmpty()) out.put("params", params);
            return out;
        }
        if (url instanceof String u) {
            String v = u.strip();
            if (!validLinkUrl(v)) return null;
            out.put("url", v);
            return out;
        }
        return null;
    }

    /** Uygulama içi bağlantı parametreleri; kural dışıysa null (bağlantı düşer), yoksa boş harita. */
    private static Map<String, Object> normalizeLinkParams(Object raw) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (raw == null) return out;
        if (!(raw instanceof Map<?, ?> m) || m.size() > MAX_LINK_PARAMS) return null;
        for (Map.Entry<?, ?> e : m.entrySet()) {
            String k = String.valueOf(e.getKey());
            if (!PARAM_KEY.matcher(k).matches() || "tab".equals(k)) return null;
            Object v = e.getValue();
            if (!(v instanceof String || v instanceof Number || v instanceof Boolean)) return null;
            String s = String.valueOf(v);
            if (s.isEmpty() || s.length() > MAX_LINK_PARAM_VALUE) return null;
            for (int i = 0; i < s.length(); ) {
                int cp = s.codePointAt(i);
                if (forbiddenTitleChar(cp)) return null;
                i += Character.charCount(cp);
            }
            out.put(k, s);
        }
        return out;
    }

    /**
     * Dış bağlantı adresi: {@code http://} ya da {@code https://} ile başlar (büyük / küçük harf serbest), en çok
     * {@value #MAX_LINK_URL} karakter, yalnız yazdırılabilir ASCII ({@code 0x21..0x7E}, boşluk ve {@code " < > \ `} yok),
     * yetki bölümü boş değil ve kullanıcı bilgisi ({@code @}) taşımaz, port varsa 1–5 rakam. Ön yüz personalModel aynı kural.
     */
    static boolean validLinkUrl(String v) {
        if (v == null || v.isEmpty() || v.length() > MAX_LINK_URL) return false;
        for (int i = 0; i < v.length(); i++) {
            char c = v.charAt(i);
            if (c < 0x21 || c > 0x7e || c == '"' || c == '<' || c == '>' || c == '\\' || c == '`') return false;
        }
        String lower = v.toLowerCase(java.util.Locale.ROOT);
        int start;
        if (lower.startsWith("https://")) start = 8;
        else if (lower.startsWith("http://")) start = 7;
        else return false;
        int end = v.length();
        for (int i = start; i < v.length(); i++) {
            char c = v.charAt(i);
            if (c == '/' || c == '?' || c == '#') { end = i; break; }
        }
        String authority = v.substring(start, end);
        if (authority.isEmpty() || authority.indexOf('@') >= 0) return false;
        String host = authority;
        if (authority.startsWith("[")) {
            int close = authority.indexOf(']');
            if (close < 2) return false;
            String rest = authority.substring(close + 1);
            if (!rest.isEmpty() && !rest.matches(":\\d{1,5}")) return false;
            return true;
        }
        int colon = authority.lastIndexOf(':');
        if (colon >= 0) {
            if (!authority.substring(colon + 1).matches("\\d{1,5}")) return false;
            host = authority.substring(0, colon);
        }
        return !host.isEmpty() && host.indexOf(':') < 0;
    }

    // ── P-C kişiselleştirme (2026-12-24) ─────────────────────────────────────────────────────────────────────────

    /** Kutu başlığı en çok bu kadar karakter (kod noktası) — ön yüz dashSettingsModel.TITLE_MAX ile aynı. */
    public static final int MAX_WIDGET_TITLE = 60;
    /**
     * Pano zaman aralığı: aralık kabul eden MEVCUT uçların değerleri (bugün yalnız alarm eğilimi {@code /me/alert-trend}).
     * Ön yüz dashSettingsModel.DASH_RANGES ile aynı.
     */
    public static final Set<String> DASHBOARD_RANGES = Set.of("24h", "7d");
    /** Yenileme aralığı (sn); varsayılan 60 (alan yoksa). Ön yüz dashSettingsModel.REFRESH_SECS ile aynı. */
    public static final List<Integer> REFRESH_SECONDS = List.of(30, 60, 120, 300);
    /** Sayaç eşiği üst sınırı; yaş eşiği (dakika) üst sınırı (7 gün). */
    public static final int MAX_COUNT_THRESHOLD = 100_000;
    public static final int MAX_AGE_THRESHOLD_MIN = 10_080;
    /**
     * Eşik taşıyabilen renkli panel türleri ve eşik türleri — ön yüz statDefs.js `th` alanıyla aynı (kapı testi okur).
     * count: {warn?, crit?} tam sayı 1..100000, en az biri, ikisi varsa warn ≤ crit (değer ≥ crit kırmızı, ≥ warn turuncu).
     * rate: {warn, crit} 0..100, en çok 2 ondalık, ikisi de gerekli, crit ≤ warn (≥ warn yeşil, ≥ crit turuncu, altı kırmızı).
     * age: {crit} dakika 1..10080 (≥ crit kırmızı, altı turuncu). Listede olmayan tür eşik taşımaz.
     */
    public static final Map<String, String> THRESHOLD_KINDS = Map.ofEntries(
            Map.entry("stat_alarms_critical", "count"),
            Map.entry("stat_noc_overdue", "count"),
            Map.entry("stat_alarm_oldest", "age"),
            Map.entry("stat_alarms_unacked", "count"),
            Map.entry("stat_monitors_down", "count"),
            Map.entry("stat_monitors_stale", "count"),
            Map.entry("stat_success_rate", "rate"),
            Map.entry("stat_teams_failing", "count"),
            Map.entry("stat_incidents_severe", "count"),
            Map.entry("stat_certs_expired", "count"),
            Map.entry("stat_certs_week", "count"),
            Map.entry("stat_certs_month", "count"),
            Map.entry("stat_cert_errors", "count"),
            Map.entry("stat_channel_reports_missing", "count"));

    /** Geçersiz sayı işareti (alan VAR ama kullanılamaz → tüm eşik düşer). */
    private static final Object INVALID = new Object();

    /**
     * Kutu başlığı: düz metin, kırpılır, 1..{@value #MAX_WIDGET_TITLE} kod noktası; kontrol karakteri, satır/paragraf ayırıcı,
     * yön (bidi) denetim karakteri, BOM ve yarım vekil yasak. Geçersiz → null (alan düşer).
     */
    static String normalizeWidgetTitle(Object raw) {
        if (!(raw instanceof String s)) return null;
        if (s.length() > MAX_WIDGET_TITLE * 4) return null;
        String v = s.strip();
        if (v.isEmpty() || v.codePointCount(0, v.length()) > MAX_WIDGET_TITLE) return null;
        for (int i = 0; i < v.length(); ) {
            int cp = v.codePointAt(i);
            if (forbiddenTitleChar(cp)) return null;
            i += Character.charCount(cp);
        }
        return v;
    }

    static boolean forbiddenTitleChar(int cp) {
        int type = Character.getType(cp);
        return type == Character.CONTROL || type == Character.LINE_SEPARATOR || type == Character.PARAGRAPH_SEPARATOR
                || type == Character.SURROGATE || cp == 0x200E || cp == 0x200F || (cp >= 0x202A && cp <= 0x202E)
                || (cp >= 0x2066 && cp <= 0x2069) || cp == 0xFEFF;
    }

    /** Renkli panel eşikleri (bkz. {@link #THRESHOLD_KINDS}); bilinmeyen anahtar düşer, kural dışı değer tüm eşiği düşürür. */
    static Map<String, Object> normalizeWidgetThresholds(String type, Object raw) {
        if (!(raw instanceof Map<?, ?> m)) return null;
        String kind = THRESHOLD_KINDS.get(type);
        if (kind == null) return null;
        Object warn, crit;
        switch (kind) {
            case "count" -> {
                warn = wholeIn(m.get("warn"), 1, MAX_COUNT_THRESHOLD);
                crit = wholeIn(m.get("crit"), 1, MAX_COUNT_THRESHOLD);
                if (warn == INVALID || crit == INVALID || (warn == null && crit == null)) return null;
                if (warn != null && crit != null && ((Number) warn).longValue() > ((Number) crit).longValue()) return null;
            }
            case "rate" -> {
                warn = percentIn(m.get("warn"));
                crit = percentIn(m.get("crit"));
                if (warn == null || crit == null || warn == INVALID || crit == INVALID) return null;
                if (((Number) crit).doubleValue() > ((Number) warn).doubleValue()) return null;
            }
            case "age" -> {
                warn = null;
                crit = wholeIn(m.get("crit"), 1, MAX_AGE_THRESHOLD_MIN);
                if (crit == null || crit == INVALID) return null;
            }
            default -> { return null; }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        if (warn != null) out.put("warn", warn);
        if (crit != null) out.put("crit", crit);
        return out;
    }

    /** null = alan yok; {@link #INVALID} = alan var ama tam sayı değil / aralık dışı; aksi Long. */
    private static Object wholeIn(Object v, long min, long max) {
        if (v == null) return null;
        if (!(v instanceof Number n)) return INVALID;
        double d = n.doubleValue();
        if (!Double.isFinite(d) || d != Math.rint(d) || d < min || d > max) return INVALID;
        return (long) d;
    }

    /** Yüzde eşiği 0..100, en çok 2 ondalık; tam sayı Long, ondalıklı Double döner. */
    private static Object percentIn(Object v) {
        if (v == null) return null;
        if (!(v instanceof Number n)) return INVALID;
        double d = n.doubleValue();
        if (!Double.isFinite(d) || d < 0 || d > 100) return INVALID;
        if (java.math.BigDecimal.valueOf(d).stripTrailingZeros().scale() > 2) return INVALID;
        return d == Math.rint(d) ? (Object) (long) d : (Object) d;
    }

    /** Yenileme aralığı: yalnız {@link #REFRESH_SECONDS} değerleri; aksi null (alan düşer, 60 sn geçerli). */
    static Integer normalizeRefreshSec(Object raw) {
        if (!(raw instanceof Number n)) return null;
        double d = n.doubleValue();
        if (!Double.isFinite(d) || d != Math.rint(d)) return null;
        int v = (int) d;
        return REFRESH_SECONDS.contains(v) ? v : null;
    }

    /**
     * Telefon düzeni: kutu kimlikleri dizisi (sıra = telefondaki sıra), {@code widgets}'ta olmayan kimlik süzülür (masaüstünden
     * kaldırılan kutu telefondan da düşer), yinelenen bir kez. Dizi değilse / biçimi bozuk öğe varsa / aşırı uzunsa alan
     * düşer (telefon masaüstü düzenini izler). Boş dizi geçerlidir (telefonda kutu gösterilmez).
     */
    static List<String> normalizePhoneWidgets(Object raw, Set<String> ids) {
        if (!(raw instanceof List<?> list)) return null;
        if (list.size() > MAX_WIDGETS * 2) return null;
        List<String> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (Object o : list) {
            if (!(o instanceof String id) || !WIDGET_ID.matcher(id).matches()) return null;
            if (ids.contains(id) && seen.add(id)) out.add(id);
        }
        return out;
    }

    /** Kutu kapsamında en çok takım (R3, 2026-12-10). */
    public static final int MAX_SCOPE_TEAMS = 10;
    /** Kutu kapsamında en çok izleme türü. */
    public static final int MAX_SCOPE_TYPES = 16;
    private static final java.util.regex.Pattern SCOPE_TYPE = java.util.regex.Pattern.compile("[a-z_]{1,20}");

    /**
     * Kutu başına kapsam (R3 öneri 9, 2026-12-10): {@code {team_ids: [≤ 10 pozitif tamsayı], types: [≤ 16 tür]}} — kutu
     * verisini bu takımlara / türlere DARALTIR (asla genişletmez; görünmeyen takım sunucu uçlarında düşer). Biçim bozuksa
     * 400; tür adı katalogda denetlenmez (yeni sürümün türü eski istemcide düşmesin — kutu türüyle aynı kural). İkisi de
     * boşsa kapsam yok (null). Sıra korunur, yinelenen değer bir kez.
     */
    static Map<String, Object> normalizeWidgetScope(Object raw) {
        if (raw == null) return null;
        if (!(raw instanceof Map<?, ?> m)) throw bad("Kutu kapsamı bir nesne olmalı.", "A widget scope must be an object.");
        List<Long> teams = new ArrayList<>();
        Object rt = m.get("team_ids");
        if (rt != null) {
            if (!(rt instanceof List<?> l)) throw bad("Kapsam takımları bir dizi olmalı.", "Scope teams must be an array.");
            for (Object o : l) {
                long id;
                if (o instanceof Number n && !(o instanceof Double) && !(o instanceof Float)) id = n.longValue();
                else if (o instanceof String str && str.matches("\\d{1,18}")) id = Long.parseLong(str);
                else throw bad("Geçersiz kapsam takımı.", "Invalid scope team.");
                if (id < 1) throw bad("Geçersiz kapsam takımı.", "Invalid scope team.");
                if (!teams.contains(id)) teams.add(id);
            }
            if (teams.size() > MAX_SCOPE_TEAMS) {
                throw bad("Bir kutunun kapsamında en çok " + MAX_SCOPE_TEAMS + " takım olabilir.",
                        "A widget scope can hold at most " + MAX_SCOPE_TEAMS + " teams.");
            }
        }
        List<String> types = new ArrayList<>();
        Object ry = m.get("types");
        if (ry != null) {
            if (!(ry instanceof List<?> l)) throw bad("Kapsam türleri bir dizi olmalı.", "Scope types must be an array.");
            for (Object o : l) {
                if (!(o instanceof String str) || !SCOPE_TYPE.matcher(str).matches()) throw bad("Geçersiz kapsam türü.", "Invalid scope type.");
                if (!types.contains(str)) types.add(str);
            }
            if (types.size() > MAX_SCOPE_TYPES) throw bad("Kapsamda çok fazla tür var.", "Too many types in the scope.");
        }
        if (teams.isEmpty() && types.isEmpty()) return null;
        Map<String, Object> out = new LinkedHashMap<>();
        if (!teams.isEmpty()) out.put("team_ids", teams);
        if (!types.isEmpty()) out.put("types", types);
        return out;
    }

    /** Sekme kimliği biçimi; boş/null = anahtarı sil. */
    static String normalizeLandingTab(Object raw) {
        if (raw == null) return null;
        if (!(raw instanceof String s)) throw bad("landingTab metin olmalı.", "landingTab must be a string.");
        String v = s.trim();
        if (v.isEmpty()) return null;
        if (!TAB_ID.matcher(v).matches()) throw bad("Geçersiz açılış sekmesi.", "Invalid landing tab.");
        return v;
    }

    /** {@code {liste: [{name, params}]}}; boş liste o anahtarı düşürür, null tüm görünümleri siler. */
    static Map<String, Object> normalizeSavedViews(Object raw) {
        if (raw == null) return null;
        if (!(raw instanceof Map<?, ?> lists)) throw bad("savedViews bir nesne olmalı.", "savedViews must be an object.");
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : lists.entrySet()) {
            String listKey = String.valueOf(e.getKey());
            if (!LIST_KEY.matcher(listKey).matches()) throw bad("Geçersiz liste anahtarı: " + listKey, "Invalid list key: " + listKey);
            if (e.getValue() == null) continue;
            if (!(e.getValue() instanceof List<?> views)) throw bad("Görünüm listesi bir dizi olmalı.", "A view list must be an array.");
            if (views.size() > MAX_VIEWS_PER_LIST) {
                throw bad("Bir listede en çok " + MAX_VIEWS_PER_LIST + " görünüm kaydedilebilir.",
                        "At most " + MAX_VIEWS_PER_LIST + " views can be saved per list.");
            }
            List<Map<String, Object>> norm = new ArrayList<>();
            Set<String> names = new LinkedHashSet<>();
            boolean hasDefault = false;
            for (Object v : views) {
                if (!(v instanceof Map<?, ?> view)) throw bad("Geçersiz görünüm kaydı.", "Invalid view entry.");
                String name = view.get("name") == null ? "" : String.valueOf(view.get("name")).trim();
                if (name.isEmpty()) throw bad("Görünüm adı boş olamaz.", "A view name cannot be empty.");
                if (name.length() > MAX_VIEW_NAME) {
                    throw bad("Görünüm adı en çok " + MAX_VIEW_NAME + " karakter olabilir.", "A view name can be at most " + MAX_VIEW_NAME + " characters.");
                }
                if (!names.add(name.toLowerCase(java.util.Locale.ROOT))) continue;
                Map<String, Object> view2 = new LinkedHashMap<>();
                view2.put("name", name);
                view2.put("params", normalizeParams(view.get("params")));
                // Varsayılan görünüm (D2): yalnız boolean true; listede birden çok işaretliyse İLKİ kalır.
                if (Boolean.TRUE.equals(view.get("default")) && !hasDefault) {
                    view2.put("default", true);
                    hasDefault = true;
                }
                norm.add(view2);
            }
            if (!norm.isEmpty()) out.put(listKey, norm);
        }
        if (out.size() > MAX_VIEW_LISTS) throw bad("Çok fazla görünüm listesi.", "Too many view lists.");
        return out.isEmpty() ? null : out;
    }

    private static Map<String, Object> normalizeParams(Object raw) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (raw == null) return out;
        if (!(raw instanceof Map<?, ?> m)) throw bad("Görünüm parametreleri bir nesne olmalı.", "View parameters must be an object.");
        if (m.size() > MAX_VIEW_PARAMS) throw bad("Görünümde çok fazla parametre var.", "Too many parameters in a view.");
        for (Map.Entry<?, ?> e : m.entrySet()) {
            String k = String.valueOf(e.getKey());
            if (!PARAM_KEY.matcher(k).matches()) throw bad("Geçersiz görünüm parametresi: " + k, "Invalid view parameter: " + k);
            Object v = e.getValue();
            if (v == null) continue;
            if (!(v instanceof String || v instanceof Number || v instanceof Boolean)) {
                throw bad("Görünüm parametresi metin olmalı: " + k, "A view parameter must be text: " + k);
            }
            String s = String.valueOf(v);
            if (s.length() > MAX_PARAM_VALUE) throw bad("Görünüm parametresi çok uzun: " + k, "View parameter is too long: " + k);
            if (!s.isEmpty()) out.put(k, s);
        }
        return out;
    }

    /** {@code local} GİRDİ BAZINDA birleşir: değer null = girdiyi sil; anahtar beyaz listede olmalı. */
    static Map<String, Object> mergeLocal(Object current, Object raw) {
        if (raw == null) return null;
        if (!(raw instanceof Map<?, ?> patch)) throw bad("local bir nesne olmalı.", "local must be an object.");
        Map<String, Object> out = new LinkedHashMap<>();
        if (current instanceof Map<?, ?> cur) cur.forEach((k, v) -> { if (v instanceof String s) out.put(String.valueOf(k), s); });
        for (Map.Entry<?, ?> e : patch.entrySet()) {
            String k = String.valueOf(e.getKey());
            if (!isLocalKey(k)) throw bad("Bilinmeyen tarayıcı tercihi: " + k, "Unknown browser preference: " + k);
            Object v = e.getValue();
            if (v == null) { out.remove(k); continue; }
            if (!(v instanceof String s)) throw bad("Tarayıcı tercihi metin olmalı: " + k, "A browser preference must be text: " + k);
            if (s.length() > MAX_LOCAL_VALUE) throw bad("Tarayıcı tercihi çok büyük: " + k, "Browser preference is too large: " + k);
            // Tema: yalnız bilinen kimlik saklanır; bilinmeyen değer yok sayılır (mevcut değer korunur, istek reddedilmez).
            if (THEME_LOCAL_KEY.equals(k) && !ThemeCatalog.isKnown(s)) continue;
            out.put(k, s);
        }
        return out;
    }

    // ── JSON ─────────────────────────────────────────────────────────────────────────────────────

    /** JSON → harita (bozuk/boş → boş belge; istemci "hiç tercih yok" sayar). */
    @SuppressWarnings("unchecked")
    static Map<String, Object> parse(String json) {
        if (json == null || json.isBlank()) return new LinkedHashMap<>();
        try {
            Object o = JSON.readValue(json, Object.class);
            if (!(o instanceof Map<?, ?> m)) return new LinkedHashMap<>();
            Map<String, Object> out = new LinkedHashMap<>();
            // Bilinmeyen (eski sürümden kalma) anahtarlar okunurken de düşer — belge yalnız beyaz listeyi taşır.
            ((Map<String, Object>) m).forEach((k, v) -> { if (TOP_KEYS.contains(k) && v != null) out.put(k, v); });
            return out;
        } catch (Exception e) {
            log.debug("user_preferences çözülemedi: {}", e.toString());
            return new LinkedHashMap<>();
        }
    }

    private static String write(Map<String, Object> doc) {
        try {
            return JSON.writeValueAsString(doc);
        } catch (Exception e) {
            throw new IllegalArgumentException(Msg.t("Tercihler yazılamadı.", "Preferences could not be written."));
        }
    }

    private static String writeValue(Object v) {
        if (v == null) return null;
        try {
            return JSON.writeValueAsString(v);
        } catch (Exception e) {
            return String.valueOf(v);
        }
    }

    private static String trunc(String s, int max) { return s.length() > max ? s.substring(0, max) : s; }

    private static IllegalArgumentException bad(String tr, String en) { return new IllegalArgumentException(Msg.t(tr, en)); }
}
