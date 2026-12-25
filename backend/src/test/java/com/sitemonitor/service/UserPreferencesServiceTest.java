package com.sitemonitor.service;

import com.sitemonitor.config.GlobalExceptionHandler;
import com.sitemonitor.model.UserPreference;
import com.sitemonitor.repository.UserPreferenceRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Kişisel tercihler (öneri 23): beyaz liste (bilinmeyen anahtar 400), birleştirme anlamı (üst düzey değiştirir,
 * {@code local} girdi bazında birleşir), sınırlar (favori 200, liste başına 50 görünüm, belge 64 KB) ve şema yaması.
 * Depo bellekte taklit edilir — kayıt/okuma sırası gerçek davranışla aynı (findById → save).
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class UserPreferencesServiceTest {

    @Mock UserPreferenceRepository repo;
    UserPreferencesService service;
    final Map<Long, UserPreference> db = new HashMap<>();

    @BeforeEach
    void setUp() {
        service = new UserPreferencesService(repo);
        when(repo.findById(anyLong())).thenAnswer(inv -> Optional.ofNullable(copy(db.get(inv.<Long>getArgument(0)))));
        when(repo.save(any(UserPreference.class))).thenAnswer(inv -> {
            UserPreference p = inv.getArgument(0);
            db.put(p.getUserId(), copy(p));
            return p;
        });
    }

    @AfterEach
    void reset() { RequestContextHolder.resetRequestAttributes(); }

    private static UserPreference copy(UserPreference p) {
        if (p == null) return null;
        UserPreference c = new UserPreference();
        c.setUserId(p.getUserId());
        c.setPrefs(p.getPrefs());
        c.setUpdatedAt(p.getUpdatedAt());
        return c;
    }

    private static Map<String, Object> fav(String type, Object id, String name) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", type);
        m.put("id", id);
        if (name != null) m.put("name", name);
        return m;
    }

    private static Map<String, Object> map(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    @Test
    @DisplayName("satır yoksa GET boş belge döner (updated_at null); ilk PUT satırı oluşturur")
    void emptyThenCreate() {
        var snap = service.get(7L);
        assertThat(snap.prefs()).isEmpty();
        assertThat(snap.updatedAt()).isNull();

        var r = service.merge(7L, map("landingTab", "monitoring"));
        assertThat(r.prefs()).containsEntry("landingTab", "monitoring");
        assertThat(r.changed()).containsExactly("landingTab");
        assertThat(r.updatedAt()).matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}Z");
        assertThat(service.get(7L).prefs()).containsEntry("landingTab", "monitoring");
        // Başka kullanıcının satırı etkilenmez
        assertThat(service.get(8L).prefs()).isEmpty();
    }

    @Test
    @DisplayName("2026-10-11 Panom: dashboard yerleşimi normalleşir (v:1, yalnız id/type/size); bozuk kutu, tekrar kimlik, üst sınır 400; null siler")
    void dashboardLayout() {
        var w = map("id", "w1", "type", "alerts_open", "size", "md", "extra", "x");
        var r = service.merge(3L, map("dashboard", map("widgets", List.of(w, map("id", "w2", "type", "oncall", "size", "sm")))));
        @SuppressWarnings("unchecked")
        Map<String, Object> d = (Map<String, Object>) r.prefs().get("dashboard");
        assertThat(d).containsEntry("v", 1);
        assertThat((List<?>) d.get("widgets")).hasSize(2);
        assertThat(d.get("widgets").toString()).doesNotContain("extra");
        assertThatThrownBy(() -> service.merge(3L, map("dashboard", map("widgets", List.of(map("id", "W 1", "type", "x", "size", "md"))))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.merge(3L, map("dashboard", map("widgets", List.of(map("id", "a", "type", "x", "size", "xl"))))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.merge(3L, map("dashboard", map("widgets", List.of(w, w)))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("tekrar");
        List<Object> many = new java.util.ArrayList<>();
        for (int i = 0; i < 25; i++) many.add(map("id", "w" + i, "type", "activity", "size", "sm"));
        assertThatThrownBy(() -> service.merge(3L, map("dashboard", map("widgets", many)))).isInstanceOf(IllegalArgumentException.class);
        var cleared = service.merge(3L, map("dashboard", null));
        assertThat(cleared.prefs()).doesNotContainKey("dashboard");
    }

    @Test
    @DisplayName("2026-10-13: kutu görünümü `style` — yalnız `stat` saklanır; bilinmeyen değer reddedilmez, düşürülür")
    void dashboardWidgetStyle() {
        var r = service.merge(3L, map("dashboard", map("widgets", List.of(
                map("id", "w1", "type", "alerts_open", "size", "md", "style", "stat"),
                map("id", "w2", "type", "oncall", "size", "sm", "style", "gauge"),
                map("id", "w3", "type", "activity", "size", "sm", "style", 7),
                map("id", "w4", "type", "storms", "size", "sm")))));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> widgets = (List<Map<String, Object>>) ((Map<String, Object>) r.prefs().get("dashboard")).get("widgets");
        assertThat(widgets).hasSize(4);
        assertThat(widgets.get(0)).containsEntry("style", "stat");
        assertThat(widgets.get(1)).doesNotContainKey("style");
        assertThat(widgets.get(2)).doesNotContainKey("style");
        assertThat(widgets.get(3)).doesNotContainKey("style");
    }

    @Test
    @DisplayName("R3 2026-12-10: kutu kapsamı `scope` — takım ≤ 10 / tür biçimi doğrulanır, boş kapsam düşer, aynı tür iki kez")
    void dashboardWidgetScope() {
        var r = service.merge(3L, map("dashboard", map("widgets", List.of(
                map("id", "w1", "type", "alerts_open", "size", "md", "scope", map("team_ids", List.of(5, "7", 5), "types", List.of("http", "ping"))),
                map("id", "w2", "type", "alerts_open", "size", "sm", "scope", map("team_ids", List.of(9))),
                map("id", "w3", "type", "oncall", "size", "sm", "scope", map("team_ids", List.of(), "types", List.of())),
                map("id", "w4", "type", "storms", "size", "sm")))));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> widgets = (List<Map<String, Object>>) ((Map<String, Object>) r.prefs().get("dashboard")).get("widgets");
        assertThat(widgets).hasSize(4);
        assertThat(widgets.get(0).get("scope")).isEqualTo(Map.of("team_ids", List.of(5L, 7L), "types", List.of("http", "ping")));
        assertThat(widgets.get(1).get("scope")).isEqualTo(Map.of("team_ids", List.of(9L)));
        assertThat(widgets.get(2)).doesNotContainKey("scope");
        assertThat(widgets.get(3)).doesNotContainKey("scope");
        List<Object> eleven = new java.util.ArrayList<>();
        for (int i = 1; i <= 11; i++) eleven.add(i);
        for (Object bad : List.of(map("team_ids", eleven), map("team_ids", List.of(0)), map("team_ids", List.of(1.5)),
                map("team_ids", "5"), map("types", List.of("HTTP")), map("types", List.of(3)), "x")) {
            assertThatThrownBy(() -> service.merge(3L, map("dashboard", map("widgets", List.of(
                    map("id", "w1", "type", "alerts_open", "size", "md", "scope", bad))))))
                    .as("scope %s", bad).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> savedDashboard(Map<String, Object> dashboard) {
        return (Map<String, Object>) service.merge(3L, map("dashboard", dashboard)).prefs().get("dashboard");
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> widgetsOf(Map<String, Object> d) { return (List<Map<String, Object>>) d.get("widgets"); }

    @Test
    @DisplayName("P-C 2026-12-24: kutu başlığı — kırpılır, 1–60 kod noktası, kontrol / bidi / BOM yasak; geçersiz düşer, 400 değil")
    void dashboardWidgetTitle() {
        String sixty = "ş".repeat(60);
        String emoji60 = "😀".repeat(60);
        var d = savedDashboard(map("widgets", List.of(
                map("id", "w1", "type", "alerts_open", "size", "md", "title", "  Gece vardiyası alarmları  "),
                map("id", "w2", "type", "oncall", "size", "sm", "title", sixty),
                map("id", "w3", "type", "storms", "size", "sm", "title", sixty + "x"),
                map("id", "w4", "type", "activity", "size", "sm", "title", "a\nb"),
                map("id", "w5", "type", "watchdog", "size", "sm", "title", "ab\u202Ecd"),
                map("id", "w6", "type", "data_quality", "size", "sm", "title", "   "),
                map("id", "w7", "type", "maintenance", "size", "sm", "title", 42),
                map("id", "w8", "type", "incidents_open", "size", "sm", "title", emoji60),
                map("id", "w9", "type", "status_services", "size", "sm", "title", "x\uFEFF"),
                map("id", "w10", "type", "service_grid", "size", "sm", "title", "\uD800 yarım"))));
        var w = widgetsOf(d);
        assertThat(w).hasSize(10);
        assertThat(w.get(0)).containsEntry("title", "Gece vardiyası alarmları");
        assertThat(w.get(1)).containsEntry("title", sixty);
        assertThat(w.get(7)).containsEntry("title", emoji60);   // 60 kod noktası = 120 char — sınır kod noktası
        for (int i : new int[]{2, 3, 4, 5, 6, 8, 9}) assertThat(w.get(i)).as("w%d", i + 1).doesNotContainKey("title");
        assertThat(UserPreferencesService.normalizeWidgetTitle("x".repeat(500))).isNull();
    }

    @Test
    @DisplayName("P-B 2026-12-24: not kutusu — satır sonu serbest, CRLF → LF, kırpılır, 1–1000 kod noktası; yalnız `note` türünde; geçersiz düşer, 400 değil")
    void dashboardWidgetNote() {
        String thousand = "ç".repeat(1000);
        var d = savedDashboard(map("widgets", List.of(
                map("id", "n1", "type", "note", "size", "md", "note", "  Vardiya:\r\n- yedek al\r\n\tsonra kontrol et  "),
                map("id", "n2", "type", "alerts_open", "size", "md", "note", "başka türde saklanmaz"),
                map("id", "n3", "type", "oncall", "size", "sm"))));
        var w = widgetsOf(d);
        assertThat(w.get(0)).containsEntry("note", "Vardiya:\n- yedek al\n\tsonra kontrol et");
        assertThat(w.get(1)).doesNotContainKey("note");
        assertThat(UserPreferencesService.normalizeWidgetNote(thousand)).isEqualTo(thousand);
        assertThat(UserPreferencesService.normalizeWidgetNote(thousand + "x")).isNull();
        assertThat(UserPreferencesService.normalizeWidgetNote("😀".repeat(1000))).hasSize(2000);   // sınır kod noktası
        assertThat(UserPreferencesService.normalizeWidgetNote("a\u0007b")).isNull();       // kontrol karakteri
        assertThat(UserPreferencesService.normalizeWidgetNote("a‮b")).isNull();       // yön denetimi
        assertThat(UserPreferencesService.normalizeWidgetNote("a b")).isNull();       // satır ayırıcı
        assertThat(UserPreferencesService.normalizeWidgetNote(" \n\t ")).isNull();
        assertThat(UserPreferencesService.normalizeWidgetNote(42)).isNull();
        assertThat(UserPreferencesService.normalizeWidgetNote("x".repeat(5000))).isNull();
    }

    @Test
    @DisplayName("P-B: hızlı bağlantılar — sekme + parametre ya da http(s) adres; kural dışı öğe tek başına düşer, en çok 12, yalnız `quick_links` türünde")
    void dashboardQuickLinks() {
        List<Object> links = new ArrayList<>();
        links.add(map("label", " Alarmlar ", "tab", "alerthistory", "params", map("view", "open", "level", "CRITICAL")));
        links.add(map("label", "Wiki", "url", " https://wiki.example.com/nobet?x=1#a "));
        links.add(map("label", "Kötü şema", "url", "javascript:alert(1)"));
        links.add(map("label", "Kimlik", "url", "https://user:pass@example.com/"));
        links.add(map("label", "İkisi", "tab", "dashboard", "url", "https://example.com/"));
        links.add(map("label", "Hiçbiri"));
        links.add(map("label", "  ", "tab", "dashboard"));
        links.add(map("label", "Büyük sekme", "tab", "Dashboard"));
        links.add(map("label", "tab param", "tab", "dashboard", "params", map("tab", "x")));
        links.add(map("label", "boş param", "tab", "dashboard", "params", map("q", "")));
        links.add(map("label", "Port", "url", "http://10.0.0.5:8443/a"));
        links.add("metin");
        var d = savedDashboard(map("widgets", List.of(
                map("id", "q1", "type", "quick_links", "size", "md", "links", links),
                map("id", "q2", "type", "note", "size", "sm", "links", List.of(map("label", "x", "tab", "dashboard"))))));
        var w = widgetsOf(d);
        @SuppressWarnings("unchecked")
        var saved = (List<Map<String, Object>>) w.get(0).get("links");
        assertThat(saved).hasSize(3);
        assertThat(saved.get(0)).isEqualTo(map("label", "Alarmlar", "tab", "alerthistory", "params", map("view", "open", "level", "CRITICAL")));
        assertThat(saved.get(1)).isEqualTo(map("label", "Wiki", "url", "https://wiki.example.com/nobet?x=1#a"));
        assertThat(saved.get(2)).containsEntry("url", "http://10.0.0.5:8443/a");
        assertThat(w.get(1)).doesNotContainKey("links");

        List<Object> many = new ArrayList<>();
        for (int i = 0; i < 20; i++) many.add(map("label", "L" + i, "tab", "dashboard"));
        @SuppressWarnings("unchecked")
        var capped = (List<Map<String, Object>>) widgetsOf(savedDashboard(map("widgets",
                List.of(map("id", "q", "type", "quick_links", "size", "sm", "links", many))))).get(0).get("links");
        assertThat(capped).hasSize(UserPreferencesService.MAX_QUICK_LINKS);
        assertThat(UserPreferencesService.normalizeQuickLinks(List.of(map("label", "x", "url", "ftp://a")))).isNull();
        assertThat(UserPreferencesService.normalizeQuickLinks("liste değil")).isNull();
    }

    @Test
    @DisplayName("P-B incelemesi (2026-12-25): belgede BİRER not ve hızlı bağlantılar kutusu — sonrakiler sessizce düşer, telefon listesinden de")
    void dashboardSingleNoteAndQuickLinks() {
        var d = savedDashboard(map("widgets", List.of(
                map("id", "n1", "type", "note", "size", "md", "note", "ilk"),
                map("id", "q1", "type", "quick_links", "size", "md", "links", List.of(map("label", "A", "tab", "dashboard"))),
                map("id", "n2", "type", "note", "size", "md", "note", "ikinci"),
                map("id", "a1", "type", "alerts_open", "size", "sm"),
                map("id", "q2", "type", "quick_links", "size", "sm", "links", List.of(map("label", "B", "tab", "dashboard"))),
                map("id", "n3", "type", "note", "size", "sm")),
                "phoneWidgets", List.of("n2", "a1", "n1", "q2")));
        var w = widgetsOf(d);
        assertThat(w).extracting(x -> x.get("id")).containsExactly("n1", "q1", "a1");
        assertThat(w.get(0)).containsEntry("note", "ilk");
        assertThat(d.get("phoneWidgets")).isEqualTo(List.of("a1", "n1"));
        // Kimlik tekrarı düşen kutuda da hata kalır
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> UserPreferencesService.normalizeDashboard(map("widgets", List.of(
                map("id", "n1", "type", "note", "size", "md"), map("id", "n1", "type", "note", "size", "md")))))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("P-B: dış adres kuralı — http(s), yazdırılabilir ASCII, kullanıcı bilgisi yok, boş olmayan konak, port 1–5 rakam, ≤ 500")
    void quickLinkUrlRule() {
        for (String ok : List.of("https://example.com", "HTTP://Example.com/x", "https://a.b/c?d=e&f=g#h", "http://[::1]:8080/",
                "https://wiki.example.com/%C3%A7ay", "https://h:65535/")) {
            assertThat(UserPreferencesService.validLinkUrl(ok)).as(ok).isTrue();
        }
        for (String bad : List.of("", "example.com", "https://", "https:///x", "https://a b.com", "https://ö.com",
                "https://a.com/\"x", "https://a.com/<x>", "https://u@a.com", "https://a.com:port/", "https://a.com:123456/",
                "https://[::1", "mailto:a@b.c", "javascript:x", "https://" + "a".repeat(495))) {
            assertThat(UserPreferencesService.validLinkUrl(bad)).as(bad).isFalse();
        }
    }

    @Test
    @DisplayName("P-C: renkli panel eşikleri — tür başına kural (sayaç / oran / yaş), sıra, aralık; bilinmeyen anahtar düşer, kural dışı tüm eşiği düşürür")
    void dashboardWidgetThresholds() {
        var d = savedDashboard(map("widgets", List.of(
                map("id", "a", "type", "stat_alarms_critical", "size", "sm", "thresholds", map("warn", 2, "crit", 5, "extra", 9)),
                map("id", "b", "type", "stat_monitors_stale", "size", "sm", "thresholds", map("warn", 3)),
                map("id", "c", "type", "stat_success_rate", "size", "sm", "thresholds", map("warn", 99.5, "crit", 97)),
                map("id", "d", "type", "stat_alarm_oldest", "size", "sm", "thresholds", map("crit", 45, "warn", 10)),
                map("id", "e", "type", "stat_service_outages", "size", "sm", "thresholds", map("warn", 1)),
                map("id", "f", "type", "alerts_open", "size", "sm", "thresholds", map("warn", 1)))));
        var w = widgetsOf(d);
        assertThat(w.get(0).get("thresholds")).isEqualTo(Map.of("warn", 2L, "crit", 5L));
        assertThat(w.get(1).get("thresholds")).isEqualTo(Map.of("warn", 3L));
        assertThat(w.get(2).get("thresholds")).isEqualTo(Map.of("warn", 99.5, "crit", 97L));
        assertThat(w.get(3).get("thresholds")).isEqualTo(Map.of("crit", 45L));   // yaşta warn yok sayılır
        assertThat(w.get(4)).doesNotContainKey("thresholds");   // hizmet kesintisi: sayısal eşik yok
        assertThat(w.get(5)).doesNotContainKey("thresholds");   // renkli panel olmayan kutu
        // Kural dışı: sıra ters, aralık dışı, ondalık sayaç, metin, oran tek sınır, 3 ondalık, yaş sınır dışı, boş
        List<Object[]> bad = List.of(
                new Object[]{"stat_alarms_critical", map("warn", 5, "crit", 2)},
                new Object[]{"stat_alarms_critical", map("warn", 0)},
                new Object[]{"stat_alarms_critical", map("warn", 100_001)},
                new Object[]{"stat_alarms_critical", map("warn", 1.5)},
                new Object[]{"stat_alarms_critical", map("warn", "3")},
                new Object[]{"stat_alarms_critical", map()},
                new Object[]{"stat_alarms_critical", map("crit", true)},
                new Object[]{"stat_success_rate", map("warn", 99)},
                new Object[]{"stat_success_rate", map("warn", 95, "crit", 99)},
                new Object[]{"stat_success_rate", map("warn", 99.123, "crit", 90)},
                new Object[]{"stat_success_rate", map("warn", 101, "crit", 90)},
                new Object[]{"stat_success_rate", map("warn", 99, "crit", -1)},
                new Object[]{"stat_alarm_oldest", map("crit", 0)},
                new Object[]{"stat_alarm_oldest", map("crit", 10_081)},
                new Object[]{"stat_alarm_oldest", map("warn", 10)},
                new Object[]{"stat_alarms_critical", "x"});
        for (Object[] c : bad) {
            var dd = savedDashboard(map("widgets", List.of(map("id", "x", "type", c[0], "size", "sm", "thresholds", c[1]))));
            assertThat(widgetsOf(dd).get(0)).as("%s %s", c[0], c[1]).doesNotContainKey("thresholds");
        }
        // Sınır değerleri geçerli
        var edge = savedDashboard(map("widgets", List.of(
                map("id", "p", "type", "stat_cert_errors", "size", "sm", "thresholds", map("warn", 100_000, "crit", 100_000)),
                map("id", "q", "type", "stat_success_rate", "size", "sm", "thresholds", map("warn", 100, "crit", 0)),
                map("id", "r", "type", "stat_alarm_oldest", "size", "sm", "thresholds", map("crit", 10_080)))));
        assertThat(widgetsOf(edge)).allSatisfy(x -> assertThat(x).containsKey("thresholds"));
    }

    @Test
    @DisplayName("P-C: pano aralığı, yenileme aralığı, telefon düzeni — geçerli saklanır, geçersiz düşer; telefon listesi widgets alt kümesi")
    void dashboardSettings() {
        List<Object> widgets = List.of(map("id", "w1", "type", "alerts_open", "size", "md"),
                map("id", "w2", "type", "oncall", "size", "sm"), map("id", "w3", "type", "storms", "size", "sm"));
        var d = savedDashboard(map("widgets", widgets, "range", "7d", "refreshSec", 120,
                "phoneWidgets", List.of("w3", "w1", "w3", "gone")));
        assertThat(d).containsEntry("range", "7d").containsEntry("refreshSec", 120);
        assertThat(d.get("phoneWidgets")).isEqualTo(List.of("w3", "w1"));
        // Boş telefon listesi geçerli (telefonda kutu yok)
        assertThat(savedDashboard(map("widgets", widgets, "phoneWidgets", List.of())).get("phoneWidgets")).isEqualTo(List.of());
        // Geçersizler düşer, belge yine kaydedilir
        for (Object[] c : List.of(new Object[]{"range", "30d"}, new Object[]{"range", 7}, new Object[]{"refreshSec", 45},
                new Object[]{"refreshSec", "60"}, new Object[]{"refreshSec", 60.5}, new Object[]{"phoneWidgets", "w1"},
                new Object[]{"phoneWidgets", List.of("w1", "W 2")}, new Object[]{"phoneWidgets", List.of("w1", 3)})) {
            var dd = savedDashboard(map("widgets", widgets, (String) c[0], c[1]));
            assertThat(dd).as("%s=%s", c[0], c[1]).doesNotContainKey((String) c[0]);
            assertThat(widgetsOf(dd)).hasSize(3);
        }
        List<Object> tooMany = new ArrayList<>();
        for (int i = 0; i < 49; i++) tooMany.add("w1");
        assertThat(savedDashboard(map("widgets", widgets, "phoneWidgets", tooMany))).doesNotContainKey("phoneWidgets");
        assertThat(savedDashboard(map("widgets", widgets, "refreshSec", 30))).containsEntry("refreshSec", 30);
        assertThat(savedDashboard(map("widgets", widgets, "refreshSec", 300.0))).containsEntry("refreshSec", 300);
    }

    @Test
    @DisplayName("P-C: tam dolu 24 kutu + 60 karakter başlık + eşik + telefon düzeni 64 KB sınırına sığar; widget sınırı aynı")
    void dashboardFullDocFitsCap() {
        List<Object> widgets = new ArrayList<>();
        List<Object> phone = new ArrayList<>();
        for (int i = 0; i < 24; i++) {
            widgets.add(map("id", "w" + i, "type", "stat_alarms_critical", "size", "sm", "style", "stat",
                    "title", "Ş".repeat(60), "thresholds", map("warn", 99_999, "crit", 100_000),
                    "scope", map("team_ids", List.of(1, 2, 3, 4, 5, 6, 7, 8, 9, 10), "types", List.of("http"))));
            phone.add("w" + (23 - i));
        }
        var d = savedDashboard(map("widgets", widgets, "range", "24h", "refreshSec", 30, "phoneWidgets", phone));
        assertThat(widgetsOf(d)).hasSize(24).allSatisfy(x -> assertThat(x).containsKeys("title", "thresholds", "scope"));
        assertThat((List<?>) d.get("phoneWidgets")).hasSize(24);
        List<Object> many = new ArrayList<>(widgets);
        many.add(map("id", "extra", "type", "activity", "size", "sm"));
        assertThatThrownBy(() -> service.merge(3L, map("dashboard", map("widgets", many)))).isInstanceOf(IllegalArgumentException.class);
    }

    // ── P-A birden çok pano (2026-12-25) ──────────────────────────────────────────────────────────────────────────

    private static Map<String, Object> board(String id, String name, Object... widgetTypes) {
        List<Object> ws = new ArrayList<>();
        for (int i = 0; i < widgetTypes.length; i++) ws.add(map("id", "x" + i, "type", widgetTypes[i], "size", "sm"));
        return map("id", id, "name", name, "widgets", ws);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> boardsOf(Map<String, Object> d) {
        return (List<Map<String, Object>>) d.get("dashboards");
    }

    @Test
    @DisplayName("P-A: ek panolar belgenin İÇİNDE saklanır; ad / etkin sekme / kimlik kuralları; geçersiz ek pano düşer, 400 değil")
    void multipleDashboardsNormalizer() {
        var main = List.<Object>of(map("id", "w1", "type", "alerts_open", "size", "md"));
        var d = savedDashboard(map("widgets", main, "name", "  Panom  ", "active", "ops",
                "dashboards", List.of(board("ops", "Operasyon", "storms"), board("main", "Ana kopya", "oncall"),
                        board("team-5", "Takım öneki", "oncall"), board("ops", "Tekrar", "oncall"),
                        board("BAD id", "Kötü kimlik", "oncall"), board("noname", "   ", "oncall"),
                        board("bidi", "Ad\u202E", "oncall"), board("toolong", "x".repeat(41), "oncall"),
                        map("id", "badw", "name", "Kötü kutu", "widgets", List.of(map("id", "W 1", "type", "x", "size", "md"))),
                        board("emoji", "😀".repeat(40), "activity"))));
        assertThat(d).containsEntry("name", "Panom").containsEntry("active", "ops");
        assertThat(widgetsOf(d)).hasSize(1);
        assertThat(boardsOf(d)).extracting(b -> b.get("id")).containsExactly("ops", "emoji");
        assertThat(boardsOf(d).get(0)).containsEntry("name", "Operasyon").containsEntry("v", 1);
        assertThat((List<?>) boardsOf(d).get(0).get("widgets")).hasSize(1);
        // known saklanmaz; geçersiz etkin sekme yok sayılır
        var d2 = savedDashboard(map("widgets", main, "active", "BAD ID", "known", List.of("ops", "emoji"), "dashboards", List.of()));
        assertThat(d2).doesNotContainKeys("active", "known", "dashboards");
        // İlk panonun kutu kuralı bugünkü gibi 400 verir
        assertThatThrownBy(() -> savedDashboard(map("widgets", List.of(map("id", "W 1", "type", "x", "size", "md")),
                "dashboards", List.of(board("ops", "Operasyon", "storms"))))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("P-A: en çok 8 pano (ilk + 7 ek) — fazlası düşer")
    void multipleDashboardsCap() {
        List<Object> many = new ArrayList<>();
        for (int i = 0; i < 10; i++) many.add(board("b" + i, "Pano " + i, "activity"));
        var d = savedDashboard(map("widgets", List.of(), "dashboards", many));
        assertThat(boardsOf(d)).hasSize(UserPreferencesService.MAX_DASHBOARDS - 1);
        assertThat(boardsOf(d)).extracting(b -> b.get("id")).containsExactly("b0", "b1", "b2", "b3", "b4", "b5", "b6");
    }

    @Test
    @DisplayName("P-A: eski istemci (dashboards anahtarı yok) ek panoları, adı ve etkin sekmeyi korur; null ilk panoyu sıfırlar, ek panolar kalır")
    void oldClientKeepsExtraDashboards() {
        var main = List.<Object>of(map("id", "w1", "type", "alerts_open", "size", "md"));
        savedDashboard(map("widgets", main, "name", "Panom", "active", "ops",
                "dashboards", List.of(board("ops", "Operasyon", "storms"))));
        // eski istemci yalnız ilk panoyu yazar
        var d = savedDashboard(map("widgets", List.of(map("id", "w9", "type", "oncall", "size", "sm"))));
        assertThat(widgetsOf(d)).extracting(w -> w.get("id")).containsExactly("w9");
        assertThat(d).containsEntry("name", "Panom").containsEntry("active", "ops");
        assertThat(boardsOf(d)).extracting(b -> b.get("id")).containsExactly("ops");
        // null = ilk panoyu varsayılana döndür, ek panolar kalır (widgets alanı yok)
        var r = service.merge(3L, map("dashboard", null));
        @SuppressWarnings("unchecked")
        Map<String, Object> afterReset = (Map<String, Object>) r.prefs().get("dashboard");
        assertThat(afterReset).doesNotContainKey("widgets").containsEntry("name", "Panom");
        assertThat(boardsOf(afterReset)).extracting(b -> b.get("id")).containsExactly("ops");
        // ek pano yokken null anahtarı siler (bugünkü davranış); bilinen pano (known) bilerek silinir
        savedDashboard(map("widgets", main, "dashboards", List.of(), "known", List.of("ops")));
        assertThat(service.merge(3L, map("dashboard", null)).prefs()).doesNotContainKey("dashboard");
    }

    @Test
    @DisplayName("P-A: eski kopyadan yapılan kayıt başka sekmenin eklediği panoyu silmez (known); bilerek silinen pano gider")
    void staleSaveNeverDropsDashboard() {
        var main = List.<Object>of(map("id", "w1", "type", "alerts_open", "size", "md"));
        // A sekmesi "ops" ekler
        savedDashboard(map("widgets", main, "dashboards", List.of(board("ops", "Operasyon", "storms")), "known", List.of()));
        // B sekmesi "ops"u hiç görmedi, "sec" ekliyor (known boş) → ops korunur, sona eklenir
        var d = savedDashboard(map("widgets", main, "dashboards", List.of(board("sec", "Güvenlik", "activity")), "known", List.of()));
        assertThat(boardsOf(d)).extracting(b -> b.get("id")).containsExactly("sec", "ops");
        // A sekmesi ops'u biliyor ve siliyor (known içinde) → gerçekten gider
        var d2 = savedDashboard(map("widgets", main, "dashboards", List.of(board("sec", "Güvenlik", "activity")),
                "known", List.of("sec", "ops")));
        assertThat(boardsOf(d2)).extracting(b -> b.get("id")).containsExactly("sec");
        // known biçim dışı kimlikleri yok sayar
        var d3 = savedDashboard(map("widgets", main, "dashboards", List.of(), "known", List.of("BAD ID", 7)));
        assertThat(boardsOf(d3)).extracting(b -> b.get("id")).containsExactly("sec");
    }

    @Test
    @DisplayName("P-A: ilk pano varsayılan düzende (widgets yok) + ek pano listesi kabul edilir; ek pano da kalmazsa belge silinir")
    void mainDefaultWithExtras() {
        var d = savedDashboard(map("name", "Panom", "dashboards", List.of(board("ops", "Operasyon", "storms")), "known", List.of()));
        assertThat(d).doesNotContainKey("widgets").containsEntry("name", "Panom");
        assertThat(boardsOf(d)).extracting(b -> b.get("id")).containsExactly("ops");
        // son ek pano bilerek silinir ve ilk pano varsayılanda → belge yok
        assertThat(service.merge(3L, map("dashboard", map("dashboards", List.of(), "known", List.of("ops")))).prefs())
                .doesNotContainKey("dashboard");
        // ek pano listesi olmadan widgets bugünkü gibi zorunlu
        assertThatThrownBy(() -> savedDashboard(map("name", "Panom"))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("P-A inceleme: yamadaki GEÇERSİZ ek pano (ad / kutu) saklı kopyasıyla korunur — known'da olsa da silinmez; saklıda yoksa düşer")
    void invalidPatchBoardKeepsStoredCopy() {
        var main = List.<Object>of(map("id", "w1", "type", "alerts_open", "size", "md"));
        savedDashboard(map("widgets", main, "dashboards", List.of(board("ops", "Operasyon", "storms"), board("sec", "Güvenlik", "activity")),
                "known", List.of()));
        // ops'un gövdesi bozuk, sec'in adı bozuk, yeni "neo" bozuk; istemci hepsini biliyor (known) → ops ve sec saklı kopyayla kalır
        var d = savedDashboard(map("widgets", main, "known", List.of("ops", "sec", "neo"), "dashboards", List.of(
                map("id", "ops", "name", "Operasyon 2", "widgets", List.of(map("id", "W 1", "type", "x", "size", "md"))),
                board("sec", "   ", "oncall"),
                map("id", "neo", "name", "Yeni", "widgets", "bozuk"))));
        assertThat(boardsOf(d)).extracting(b -> b.get("id")).containsExactly("ops", "sec");
        assertThat(boardsOf(d).get(0)).containsEntry("name", "Operasyon");
        assertThat(widgetsOf(boardsOf(d).get(0))).extracting(w -> w.get("type")).containsExactly("storms");
        assertThat(boardsOf(d).get(1)).containsEntry("name", "Güvenlik");
        // geçerli yama saklı kopyanın yerine geçer (yedek yalnız geçersiz girdide)
        var d2 = savedDashboard(map("widgets", main, "known", List.of("ops", "sec"), "dashboards", List.of(
                board("ops", "Operasyon 3", "oncall"), board("sec", "Güvenlik", "activity"))));
        assertThat(boardsOf(d2).get(0)).containsEntry("name", "Operasyon 3");
        // saf normalleştirici: yedeksiz çağrı bugünkü gibi düşürür
        assertThat(UserPreferencesService.normalizeExtraDashboards(List.of(board("ops", "   ", "oncall")))).isEmpty();
    }

    @Test
    @DisplayName("P-A inceleme: saklı ek panolar geri eklenince 64 KB aşılırsa kararlı kodlu 400 (PREFERENCES_TOO_LARGE); belge değişmez")
    void tooLargeAfterStoredReAddIsCoded() {
        List<Object> full = new ArrayList<>();
        full.add(map("id", "n0", "type", "note", "size", "md", "note", "ş".repeat(1000)));
        for (int i = 1; i < 24; i++) {
            full.add(map("id", "w" + i, "type", "stat_alarms_critical", "size", "sm", "style", "stat",
                    "title", "😀".repeat(60), "scope", map("team_ids", List.of(1, 2, 3, 4, 5, 6, 7, 8, 9, 10), "types", List.of("http"))));
        }
        List<Object> tabA = new ArrayList<>();
        for (int i = 0; i < 3; i++) tabA.add(map("id", "a" + i, "name", "A " + i, "widgets", full));
        savedDashboard(map("widgets", full, "dashboards", tabA, "known", List.of()));
        String before = db.get(3L).getPrefs();
        // B sekmesi A'nın panolarını hiç görmedi (known boş): kendi 3 panosu tek başına sığar ama saklılar geri eklenince sığmaz
        List<Object> tabB = new ArrayList<>();
        for (int i = 0; i < 3; i++) tabB.add(map("id", "b" + i, "name", "B " + i, "widgets", full));
        assertThat(UserPreferencesService.jsonBytes(map("dashboard", map("widgets", full, "dashboards", tabB))))
                .isLessThan(UserPreferencesService.MAX_BYTES);
        assertThatThrownBy(() -> savedDashboard(map("widgets", full, "dashboards", tabB, "known", List.of())))
                .isInstanceOf(GlobalExceptionHandler.CodedBadRequestException.class)
                .satisfies(e -> assertThat(((GlobalExceptionHandler.CodedBadRequestException) e).getCode())
                        .isEqualTo(UserPreferencesService.PREFERENCES_TOO_LARGE))
                .hasMessageContaining("64 KB");
        assertThat(db.get(3L).getPrefs()).isEqualTo(before);
    }

    @Test
    @DisplayName("P-A: 8 dolu pano 64 KB belge sınırını aşarsa 400; takım yerleşimi kuralı + JSON bayt ölçümü")
    void multipleDashboardsSizeAndTeamLayout() {
        List<Object> full = new ArrayList<>();
        full.add(map("id", "n0", "type", "note", "size", "md", "note", "ş".repeat(1000)));
        for (int i = 1; i < 24; i++) {
            full.add(map("id", "w" + i, "type", "stat_alarms_critical", "size", "sm", "style", "stat",
                    "title", "😀".repeat(60), "scope", map("team_ids", List.of(1, 2, 3, 4, 5, 6, 7, 8, 9, 10), "types", List.of("http"))));
        }
        assertThat(UserPreferencesService.jsonBytes(map("widgets", full)) * 8).isGreaterThan(UserPreferencesService.MAX_BYTES);
        List<Object> boards = new ArrayList<>();
        for (int i = 0; i < 7; i++) boards.add(map("id", "b" + i, "name", "Pano " + i, "widgets", full));
        assertThatThrownBy(() -> savedDashboard(map("widgets", full, "dashboards", boards)))
                .isInstanceOf(IllegalArgumentException.class);
        var team = UserPreferencesService.normalizeTeamLayout(map("widgets", List.of(map("id", "w1", "type", "oncall", "size", "sm")),
                "name", "x", "dashboards", List.of(board("ops", "Operasyon", "storms")), "range", "7d"));
        assertThat(team).doesNotContainKeys("name", "dashboards", "active").containsEntry("range", "7d");
        assertThatThrownBy(() -> UserPreferencesService.normalizeTeamLayout("x")).isInstanceOf(IllegalArgumentException.class);
        assertThat(UserPreferencesService.jsonBytes(map("a", "ş"))).isEqualTo("{\"a\":\"ş\"}".getBytes(StandardCharsets.UTF_8).length);
        assertThat(UserPreferencesService.jsonBytes(null)).isZero();
        assertThat(UserPreferencesService.fromJson("{bad")).isNull();
        assertThat(UserPreferencesService.fromJson(UserPreferencesService.toJson(map("v", 1)))).containsEntry("v", 1);
    }

    @Test
    @DisplayName("bilinmeyen üst düzey anahtar 400 (IAE) — belge yazılmaz")
    void unknownKeyRejected() {
        assertThatThrownBy(() -> service.merge(1L, map("theme", "dark")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("theme");
        assertThatThrownBy(() -> service.merge(1L, map("userId", 99)))
                .isInstanceOf(IllegalArgumentException.class);
        verify(repo, never()).save(any());
    }

    @Test
    @DisplayName("hata metni arayüz dilinde (X-Lang: en)")
    void messageFollowsUiLanguage() {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader("X-Lang", "en");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req));
        assertThatThrownBy(() -> service.merge(1L, map("bogus", 1)))
                .hasMessage("Unknown preference key: bogus");
    }

    @Test
    @DisplayName("üst düzey anahtar DEĞİŞTİRİLİR (birleşmez); null anahtarı siler; diğer anahtarlar korunur")
    void topLevelReplaceAndDelete() {
        service.merge(1L, map("favorites", List.of(fav("http", 1, "a"), fav("ping", 2, "b")), "landingTab", "http"));
        var r = service.merge(1L, map("favorites", List.of(fav("dns", 3, "c"))));
        assertThat((List<?>) r.prefs().get("favorites")).hasSize(1);
        assertThat(r.prefs()).containsEntry("landingTab", "http");

        var r2 = service.merge(1L, map("landingTab", null));
        assertThat(r2.prefs()).doesNotContainKey("landingTab").containsKey("favorites");
        var r3 = service.merge(1L, map("landingTab", ""));
        assertThat(r3.changed()).isEmpty();
    }

    @Test
    @DisplayName("favoriler: tür beyaz listesi, kimlik doğrulaması, tekilleşme, en çok 200")
    void favoritesValidation() {
        var r = service.merge(1L, map("favorites", List.of(fav("http", 5, " Ana sayfa "), fav("http", "5", "dup"), fav("domain", 6, null))));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> favs = (List<Map<String, Object>>) r.prefs().get("favorites");
        assertThat(favs).hasSize(2);
        assertThat(favs.get(0)).containsEntry("type", "http").containsEntry("id", 5L).containsEntry("name", "Ana sayfa");
        assertThat(favs.get(1)).doesNotContainKey("name");

        assertThatThrownBy(() -> service.merge(1L, map("favorites", List.of(fav("ssl", 1, null)))))
                .isInstanceOf(IllegalArgumentException.class);
        // Nabız izlemesi (12. tür, 2026-11-26) favori olabilir; tür listesi ön yüzle aynı on bir tür
        assertThat((List<?>) service.merge(1L, map("favorites", List.of(fav("heartbeat", 7, "Gece yedeği")))).prefs().get("favorites"))
                .hasSize(1);
        assertThat(UserPreferencesService.MONITOR_TYPES).hasSize(11).contains("heartbeat", "dbquery");
        assertThatThrownBy(() -> service.merge(1L, map("favorites", List.of(fav("http", "abc", null)))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.merge(1L, map("favorites", List.of(fav("http", 0, null)))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.merge(1L, map("favorites", "http:1")))
                .isInstanceOf(IllegalArgumentException.class);

        List<Object> many = new ArrayList<>();
        for (int i = 1; i <= UserPreferencesService.MAX_FAVORITES; i++) many.add(fav("ping", i, null));
        assertThat((List<?>) service.merge(1L, map("favorites", many)).prefs().get("favorites")).hasSize(200);
        many.add(fav("ping", 999, null));
        assertThatThrownBy(() -> service.merge(1L, map("favorites", many)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("200");
    }

    @Test
    @DisplayName("açılış sekmesi: biçim denetimi (küçük harf kimlik), boş = sil")
    void landingTabValidation() {
        assertThat(service.merge(1L, map("landingTab", "incident-history")).prefs()).containsEntry("landingTab", "incident-history");
        assertThatThrownBy(() -> service.merge(1L, map("landingTab", "<script>"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.merge(1L, map("landingTab", 5))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("D2: telefonda açılış sekmesi ayrı anahtar — landingTab ile aynı biçim kuralı, boş = sil, landingTab'a dokunmaz")
    void landingTabPhoneValidation() {
        service.merge(1L, map("landingTab", "monitoring"));
        var r = service.merge(1L, map("landingTabPhone", "alerthistory"));
        assertThat(r.prefs()).containsEntry("landingTabPhone", "alerthistory").containsEntry("landingTab", "monitoring");
        assertThat(r.changed()).containsExactly("landingTabPhone");
        assertThatThrownBy(() -> service.merge(1L, map("landingTabPhone", "Bad Tab"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.merge(1L, map("landingTabPhone", 3))).isInstanceOf(IllegalArgumentException.class);
        assertThat(service.merge(1L, map("landingTabPhone", "  ")).prefs()).doesNotContainKey("landingTabPhone").containsEntry("landingTab", "monitoring");
        assertThat(UserPreferencesService.parse("{\"landingTabPhone\":\"stats\"}")).containsEntry("landingTabPhone", "stats");
    }

    @Test
    @DisplayName("D2: varsayılan görünüm — yalnız boolean true, liste başına EN ÇOK BİR (ilki), başka değerler düşer")
    void savedViewDefaultFlag() {
        var a = map("name", "A", "params", map("q", "a"), "default", true);
        var b = map("name", "B", "params", map("q", "b"), "default", true);
        var c = map("name", "C", "params", map("q", "c"), "default", "true");
        var r = service.merge(1L, map("savedViews", map("http", List.of(a, b, c), "stats", List.of(map("name", "S", "params", map())))));
        @SuppressWarnings("unchecked")
        Map<String, Object> sv = (Map<String, Object>) r.prefs().get("savedViews");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> http = (List<Map<String, Object>>) sv.get("http");
        assertThat(http.get(0)).containsEntry("default", true);
        assertThat(http.get(1)).doesNotContainKey("default");
        assertThat(http.get(2)).doesNotContainKey("default");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> stats = (List<Map<String, Object>>) sv.get("stats");
        assertThat(stats.get(0)).doesNotContainKey("default");
    }

    @Test
    @DisplayName("D2: bildirim ve görünüm taşıma anahtarları aynalanır; gösterilen bildirim kümesi aynalanmaz")
    void d2LocalKeysMirrored() {
        var r = service.merge(1L, map("local", map("sm.notify.title", "1", "sm.notify.desktop", "{\"on\":true,\"minLevel\":\"CRITICAL\"}",
                "sm.views.migrated", "[\"all\"]")));
        @SuppressWarnings("unchecked")
        Map<String, Object> local = (Map<String, Object>) r.prefs().get("local");
        assertThat(local).containsKeys("sm.notify.title", "sm.notify.desktop", "sm.views.migrated");
        // Masaüstü bildirim tekilleştirme kümesi kişisel ve YALNIZ bu tarayıcıda — aynalanmaz
        assertThat(UserPreferencesService.isLocalKey("sm.notify.shown")).isFalse();
    }

    @Test
    @DisplayName("kayıtlı görünümler: liste başına en çok 50, ad zorunlu/≤60, parametre adı/değeri denetlenir; boş liste düşer")
    void savedViewsValidation() {
        var view = map("name", "Kritikler", "params", map("mo_status", "down", "mo_team", "3"));
        var r = service.merge(1L, map("savedViews", map("monitoring", List.of(view), "http", List.of())));
        @SuppressWarnings("unchecked")
        Map<String, Object> sv = (Map<String, Object>) r.prefs().get("savedViews");
        assertThat(sv).containsOnlyKeys("monitoring");

        List<Object> many = new ArrayList<>();
        for (int i = 0; i <= UserPreferencesService.MAX_VIEWS_PER_LIST; i++) many.add(map("name", "v" + i, "params", map()));
        assertThatThrownBy(() -> service.merge(1L, map("savedViews", map("http", many))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("50");
        assertThatThrownBy(() -> service.merge(1L, map("savedViews", map("http", List.of(map("name", " ", "params", map()))))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.merge(1L, map("savedViews", map("http", List.of(map("name", "x".repeat(61), "params", map()))))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.merge(1L, map("savedViews", map("http", List.of(map("name", "x", "params", map("a-b", "1")))))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.merge(1L, map("savedViews", map("Bad Key", List.of()))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.merge(1L, map("savedViews", map("http", List.of(map("name", "x", "params", map("q", "y".repeat(501))))))))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("local GİRDİ BAZINDA birleşir (null = sil); beyaz liste dışı anahtar 400; önekli aile kabul")
    void localMergesPerEntry() {
        service.merge(1L, map("local", map("sidebar-open", "false", "sm.pageSize.dashboard-certs", "25")));
        var r = service.merge(1L, map("local", map("sidebar-open", null, "today-panel-open", "true")));
        @SuppressWarnings("unchecked")
        Map<String, Object> local = (Map<String, Object>) r.prefs().get("local");
        assertThat(local).containsOnly(Map.entry("sm.pageSize.dashboard-certs", "25"), Map.entry("today-panel-open", "true"));
        assertThat(r.changed()).containsExactly("local");

        // 2026-10-05: tema ARTIK aynalanıyor (ürün kararı) — dil hâlâ dışarıda (beyaz liste dışı örnek olarak dil anahtarı)
        assertThatThrownBy(() -> service.merge(1L, map("local", map("site-monitor-lang", "en"))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("site-monitor-lang");
        assertThatThrownBy(() -> service.merge(1L, map("local", map("sm.pageSize.", "25"))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.merge(1L, map("local", map("sidebar-open", true))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(UserPreferencesService.isLocalKey("sm.checkRun.teams.http")).isTrue();
        assertThat(UserPreferencesService.isLocalKey("sm.palette.recent")).isFalse();
        assertThat(UserPreferencesService.isLocalKey("site-monitor-remembered-user")).isFalse();
    }

    @Test
    @DisplayName("tema seçimi (2026-10-05) aynalanır: bilinen kimlik saklanır (kapalı tema da), bilinmeyen değer SESSİZCE yok sayılır")
    void themeChoiceSyncedAndValidated() {
        assertThat(UserPreferencesService.isLocalKey(UserPreferencesService.THEME_LOCAL_KEY)).isTrue();
        var r = service.merge(1L, map("local", map("site-monitor-theme", "crucible", "sidebar-open", "false")));
        @SuppressWarnings("unchecked")
        Map<String, Object> local = (Map<String, Object>) r.prefs().get("local");
        assertThat(local).containsEntry("site-monitor-theme", "crucible");

        // Bilinmeyen değer: istek reddedilmez (aynı PUT'taki diğer tercihler düşmesin), mevcut tema korunur
        var r2 = service.merge(1L, map("local", map("site-monitor-theme", "sepia", "today-panel-open", "true")));
        @SuppressWarnings("unchecked")
        Map<String, Object> local2 = (Map<String, Object>) r2.prefs().get("local");
        assertThat(local2).containsEntry("site-monitor-theme", "crucible").containsEntry("today-panel-open", "true");

        // null = sil (cihazda seçim kaldırıldı)
        var r3 = service.merge(1L, map("local", map("site-monitor-theme", null)));
        @SuppressWarnings("unchecked")
        Map<String, Object> local3 = (Map<String, Object>) r3.prefs().get("local");
        assertThat(local3).doesNotContainKey("site-monitor-theme");
    }

    @Test
    @DisplayName("belge en çok 64 KB — aşımı 400 ve önceki belge korunur")
    void sizeCap() {
        service.merge(1L, map("landingTab", "http"));
        String big = "x".repeat(UserPreferencesService.MAX_LOCAL_VALUE);
        Map<String, Object> local = new LinkedHashMap<>();
        for (int i = 0; i < 5; i++) local.put("sm.pageSize.list" + i, big);
        assertThatThrownBy(() -> service.merge(1L, map("local", local)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("64");
        assertThat(service.get(1L).prefs()).containsOnlyKeys("landingTab");
        assertThatThrownBy(() -> service.merge(1L, map("local", map("sidebar-open", "y".repeat(UserPreferencesService.MAX_LOCAL_VALUE + 1)))))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("aynı değer yeniden yazılınca değişiklik yok sayılır (yazım yok)")
    void noChangeNoWrite() {
        service.merge(1L, map("favorites", List.of(fav("http", 1, "a"))));
        String stamp = db.get(1L).getUpdatedAt();
        var r = service.merge(1L, map("favorites", List.of(fav("http", 1, "a"))));
        assertThat(r.changed()).isEmpty();
        assertThat(r.updatedAt()).isEqualTo(stamp);
        verify(repo, org.mockito.Mockito.times(1)).save(any());
    }

    @Test
    @DisplayName("bozuk / bilinmeyen anahtarlı kayıt okunurken temizlenir")
    void parseDropsUnknownKeys() {
        assertThat(UserPreferencesService.parse("{\"landingTab\":\"http\",\"evil\":1}")).containsOnlyKeys("landingTab");
        assertThat(UserPreferencesService.parse("not json")).isEmpty();
        assertThat(UserPreferencesService.parse("[1,2]")).isEmpty();
    }

    @Test
    @DisplayName("şema yaması: user_preferences tablosu applySchemaPatches'te açıkça kurulur; öksüz temizlik kuralı kayıtlı")
    void schemaPatchAndRetentionPresent() throws Exception {
        String src = Files.readString(Path.of("src", "main", "java", "com", "sitemonitor", "service", "SchedulerService.java"),
                StandardCharsets.UTF_8);
        assertThat(src).contains("CREATE TABLE IF NOT EXISTS user_preferences(")
                .contains("user_id BIGINT PRIMARY KEY");
        assertThat(com.sitemonitor.service.retention.RetentionCatalog.byId("user-preferences-orphan"))
                .hasValueSatisfying(p -> assertThat(p.table()).isEqualTo("user_preferences"));
    }
}
