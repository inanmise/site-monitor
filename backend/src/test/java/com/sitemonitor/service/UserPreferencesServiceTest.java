package com.sitemonitor.service;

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
