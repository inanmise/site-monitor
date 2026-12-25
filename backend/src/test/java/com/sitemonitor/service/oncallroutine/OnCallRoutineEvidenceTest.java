package com.sitemonitor.service.oncallroutine;

import com.sitemonitor.model.DbQueryCheck;
import com.sitemonitor.service.dbquery.DbQueryEvaluator;
import com.sitemonitor.service.noc.NocMonitorDirectory;
import com.sitemonitor.service.noc.NocType;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** Göreve bağlı izleme kanıtı ve tik anı sinyalleri (N-B, 2026-12-25) — saf kurallar. */
class OnCallRoutineEvidenceTest {

    private static NocMonitorDirectory.Row row(NocType type, String name, String target) {
        return new NocMonitorDirectory.Row(type, 42L, name, target, 7L, null, true, false, null, false);
    }

    @Test
    void statusDefaultsToUnknown() {
        assertThat(OnCallRoutineEvidence.status("UP")).isEqualTo("up");
        assertThat(OnCallRoutineEvidence.status(" warn ")).isEqualTo("warn");
        assertThat(OnCallRoutineEvidence.status("ok")).isEqualTo("unknown");
        assertThat(OnCallRoutineEvidence.status(null)).isEqualTo("unknown");
        assertThat(OnCallRoutineEvidence.status(1)).isEqualTo("unknown");
        assertThat(OnCallRoutineEvidence.STATUSES).containsExactly("up", "down", "warn", "unknown");
    }

    @Test
    void summaryIsMaskedOneLineAndBounded() {
        assertThat(OnCallRoutineEvidence.summary(null)).isNull();
        assertThat(OnCallRoutineEvidence.summary("   \n\t ")).isNull();
        assertThat(OnCallRoutineEvidence.summary("  bağlantı\n\nreddedildi\t(5432)  ")).isEqualTo("bağlantı reddedildi (5432)");
        String masked = OnCallRoutineEvidence.summary("GET https://x.example/api?token=abc123secret failed");
        assertThat(masked).doesNotContain("abc123secret");
        assertThat(OnCallRoutineEvidence.summary("Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.sgn1234567890"))
                .doesNotContain("eyJzdWIiOiIxIn0");
        String longText = "a".repeat(5000);
        String cut = OnCallRoutineEvidence.summary(longText);
        assertThat(cut).hasSize(OnCallRoutineEvidence.SUMMARY_MAX).endsWith("…");
        // vekil çifti bölünmez
        String emoji = "b".repeat(OnCallRoutineEvidence.SUMMARY_MAX - 2) + "😀😀😀";
        String e = OnCallRoutineEvidence.summary(emoji);
        assertThat(e.length()).isLessThanOrEqualTo(OnCallRoutineEvidence.SUMMARY_MAX);
        assertThat(Character.isHighSurrogate(e.charAt(e.length() - 2))).isFalse();
    }

    @Test
    void signalsSnapshotNeverTurnsUnknownIntoZero() {
        Map<String, Object> sigs = new HashMap<>();
        sigs.put("open_alerts", Map.of("value", 3));
        sigs.put("down_monitors", Map.of("value", 0, "partial", true));
        sigs.put("stale_monitors", new HashMap<>(Map.of("value", 5, "error", "unavailable")));
        sigs.put("open_incidents", Map.of("hidden", true));
        String json = OnCallRoutineEvidence.signalsSnapshot(
                List.of("open_alerts", "down_monitors", "stale_monitors", "open_incidents", "expiring_certs", "nope",
                        "open_alerts"), Map.of("signals", sigs));
        Map<String, Object> m = OnCallRoutineEvidence.read(json);
        assertThat(m).containsOnlyKeys("open_alerts", "down_monitors", "stale_monitors", "open_incidents", "expiring_certs");
        assertThat(m.get("open_alerts")).isEqualTo(Map.of("value", 3));
        assertThat(m.get("down_monitors")).isEqualTo(Map.of("value", 0, "partial", true));
        assertThat(m.get("stale_monitors")).isEqualTo(Map.of("unknown", true));
        assertThat(m.get("open_incidents")).isEqualTo(Map.of("hidden", true));
        assertThat(m.get("expiring_certs")).isEqualTo(Map.of("unknown", true));
        // sinyaller okunamadı → hepsi bilinmiyor
        Map<String, Object> none = OnCallRoutineEvidence.read(
                OnCallRoutineEvidence.signalsSnapshot(List.of("open_alerts"), null));
        assertThat(none.get("open_alerts")).isEqualTo(Map.of("unknown", true));
        // sinyalsiz görev → sütun boş
        assertThat(OnCallRoutineEvidence.signalsSnapshot(List.of(), Map.of())).isNull();
        assertThat(OnCallRoutineEvidence.signalsSnapshot(null, Map.of())).isNull();
        assertThat(OnCallRoutineEvidence.signalsSnapshot(List.of("nope"), Map.of())).isNull();
    }

    @Test
    void signalsWireHidesWhatTheReaderMayNotSee() {
        String json = OnCallRoutineEvidence.signalsSnapshot(List.of("open_alerts", "down_monitors", "open_incidents"),
                Map.of("signals", Map.of("open_alerts", Map.of("value", 2), "down_monitors", Map.of("value", 1),
                        "open_incidents", Map.of("value", 4))));
        List<Map<String, Object>> all = OnCallRoutineEvidence.signalsWire(json, (r, a) -> true);
        assertThat(all).extracting(w -> w.get("key")).containsExactly("open_alerts", "down_monitors", "open_incidents");
        assertThat(all.get(0)).containsEntry("value", 2L);
        List<Map<String, Object>> noAlerts = OnCallRoutineEvidence.signalsWire(json, (r, a) -> !"alerts.read".equals(r));
        assertThat(noAlerts.get(0)).containsEntry("hidden", true).doesNotContainKey("value");
        assertThat(noAlerts.get(1)).containsEntry("value", 1L);
        assertThat(OnCallRoutineEvidence.signalsWire(null, null)).isNull();
        assertThat(OnCallRoutineEvidence.signalsWire("not json", null)).isNull();
    }

    @Test
    void wireKeepsOnlyKnownKeysAndHiddenViewHidesNames() {
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("monitor_type", "http");
        ev.put("monitor_id", 42);
        ev.put("monitor_name", "Ana site");
        ev.put("checked_at", "2026-11-26T06:31:00");
        ev.put("status", "down");
        ev.put("summary", "HTTP 503");
        ev.put("by_name", "Kişi A");
        ev.put("at", "2026-11-26T06:31:05");
        ev.put("secret", "should not leak");
        String json = OnCallRoutineEvidence.json(ev);
        Map<String, Object> w = OnCallRoutineEvidence.wire(json, true);
        assertThat(w).doesNotContainKey("secret").containsEntry("monitor_name", "Ana site")
                .containsEntry("checked_at", "2026-11-26T06:31:00Z").containsEntry("at", "2026-11-26T06:31:05Z");
        Map<String, Object> h = OnCallRoutineEvidence.wire(json, false);
        assertThat(h).containsOnlyKeys("status", "checked_at", "at", "hidden").containsEntry("status", "down");
        // dışa aktarım türün okuma iznine bakar
        assertThat(OnCallRoutineEvidence.exportView(json, (r, a) -> !"monitoring.read".equals(r))).containsEntry("hidden", true);
        assertThat(OnCallRoutineEvidence.exportView(json, (r, a) -> true)).containsEntry("monitor_name", "Ana site");
        ev.put("monitor_type", "ssl");
        assertThat(OnCallRoutineEvidence.exportView(OnCallRoutineEvidence.json(ev), (r, a) -> !"inventory.list".equals(r)))
                .containsEntry("hidden", true);
        assertThat(OnCallRoutineEvidence.wire(null, true)).isNull();
        assertThat(OnCallRoutineEvidence.json(Map.of())).isNull();
    }

    @Test
    void dbQueryEvidenceCarriesNoRowsValuesOrRuleActuals() {
        DbQueryCheck c = new DbQueryCheck();
        c.setId(900L);
        c.setMonitorId(42L);
        c.setCheckedAt("2026-11-26T06:31:00");
        c.setOk(true);
        c.setStatus("BREACH");
        c.setDurationMs(120);
        c.setRowCount(17);
        c.setRowCountCapped(true);
        c.setMetricValue(987654.321d);
        c.setRuleResultsJson(DbQueryEvaluator.toJson(List.of(
                new DbQueryEvaluator.RuleResult("r1", "Bakiye", "COLUMN_VALUE", "987654.321", "<= 10", "WARNING",
                        false, true, null, 987654.321d, null),
                new DbQueryEvaluator.RuleResult("r2", "Satır", "ROW_COUNT", "17", ">= 1", "WARNING",
                        true, true, null, 17d, null))));
        Map<String, Object> ev = OnCallRoutineMonitorEvidence.dbQueryEvidence(row(NocType.DBQUERY, "Bakiye", "Bakiye"), c);
        assertThat(OnCallRoutineEvidence.WIRE_KEYS).containsAll(ev.keySet());
        assertThat(ev).containsEntry("status", "warn").containsEntry("row_count", 17).containsEntry("row_count_capped", true)
                .containsEntry("duration_ms", 120L).containsEntry("rules_passed", 1).containsEntry("rules_total", 2)
                .containsEntry("check_id", 900L);
        String all = OnCallRoutineEvidence.json(ev);
        assertThat(all).doesNotContain("987654").doesNotContain("metric").doesNotContain("actual")
                .doesNotContain("Bakiye\":").doesNotContain("rows");
        // başarılı sorguda hata metni yok
        c.setStatus("OK");
        c.setErrorMessage("yazılmamalı");
        Map<String, Object> up = OnCallRoutineMonitorEvidence.dbQueryEvidence(row(NocType.DBQUERY, "Bakiye", "Bakiye"), c);
        assertThat(up).containsEntry("status", "up").doesNotContainKey("summary");
        // çalışmayan sorgu: motorun maskelediği hata metni özet olur, kural sonucu yoksa sayı da yok
        DbQueryCheck f = new DbQueryCheck();
        f.setMonitorId(42L);
        f.setCheckedAt("2026-11-26T06:32:00");
        f.setOk(false);
        f.setStatus("FAIL");
        f.setErrorMessage("Bağlantı reddedildi (db.example.com:5432)");
        Map<String, Object> down = OnCallRoutineMonitorEvidence.dbQueryEvidence(row(NocType.DBQUERY, "Bakiye", "Bakiye"), f);
        assertThat(down).containsEntry("status", "down").containsEntry("summary", "Bağlantı reddedildi (db.example.com:5432)")
                .doesNotContainKeys("rules_passed", "rules_total", "row_count", "check_id");
    }

    @Test
    void dbQueryStatusMapping() {
        assertThat(OnCallRoutineMonitorEvidence.dbQueryStatus("OK", true)).isEqualTo("up");
        assertThat(OnCallRoutineMonitorEvidence.dbQueryStatus("breach", true)).isEqualTo("warn");
        assertThat(OnCallRoutineMonitorEvidence.dbQueryStatus("FAIL", false)).isEqualTo("down");
        assertThat(OnCallRoutineMonitorEvidence.dbQueryStatus("UNKNOWN", true)).isEqualTo("unknown");
        assertThat(OnCallRoutineMonitorEvidence.dbQueryStatus(null, false)).isEqualTo("down");
        assertThat(OnCallRoutineMonitorEvidence.dbQueryStatus(null, null)).isEqualTo("unknown");
        assertThat(OnCallRoutineMonitorEvidence.dbQueryStatus("", true)).isEqualTo("unknown");
    }

    @Test
    void certificateMapping() {
        NocMonitorDirectory.Row r = row(NocType.SSL, "api.example.com", "api.example.com");
        assertThat(OnCallRoutineMonitorEvidence.certificate(r, Map.of("status", "valid", "days_remaining", 80)))
                .containsEntry("status", "up").containsEntry("days_left", 80).doesNotContainKey("summary");
        assertThat(OnCallRoutineMonitorEvidence.certificate(r, Map.of("status", "critical", "days_remaining", 3)))
                .containsEntry("status", "warn");
        assertThat(OnCallRoutineMonitorEvidence.certificate(r, Map.of("status", "valid", "days_remaining", -1)))
                .containsEntry("status", "down");
        assertThat(OnCallRoutineMonitorEvidence.certificate(r, Map.of("status", "error", "error", "Handshake failed")))
                .containsEntry("status", "down").containsEntry("summary", "Handshake failed");
        assertThat(OnCallRoutineMonitorEvidence.certificate(r, Map.of("status", "weird"))).containsEntry("status", "unknown");
        assertThat(OnCallRoutineMonitorEvidence.certificate(r, null)).containsEntry("status", "unknown");
    }

    @Test
    void alarmKeyFollowsTheDirectoryRule() {
        assertThat(OnCallRoutineMonitorEvidence.alarmKey(row(NocType.PORT, "DB", "Db.Example.com:5432"))).isEqualTo("db.example.com");
        assertThat(OnCallRoutineMonitorEvidence.alarmKey(row(NocType.DNS, "Alan", "example.com (A)"))).isEqualTo("example.com");
        assertThat(OnCallRoutineMonitorEvidence.alarmKey(row(NocType.SCRIPTED, "Giriş Akışı", "https://x"))).isEqualTo("giriş akışı");
        assertThat(OnCallRoutineMonitorEvidence.alarmKey(row(NocType.HTTP, "Site", "https://Example.com/"))).isEqualTo("https://example.com/");
    }

    @Test
    void unreadableCheckTimeIsNeverThisChecksEvidence() {
        java.time.Instant notBefore = java.time.Instant.parse("2026-11-26T06:30:00Z");
        OnCallRoutineMonitorEvidence ev = new OnCallRoutineMonitorEvidence();
        ev.live = org.mockito.Mockito.mock(com.sitemonitor.service.AlertLiveContextService.class);
        NocMonitorDirectory.Row http = row(NocType.HTTP, "Site", "https://x.example/");
        for (String at : new String[] {null, "", "dün öğleden sonra"}) {
            Map<String, Object> last = new HashMap<>();
            last.put("last_check_at", at);
            last.put("status", "up");
            org.mockito.Mockito.when(ev.live.lastCheck("http", 42L)).thenReturn(last);
            OnCallRoutineMonitorEvidence.Read r = ev.afterTrigger(http, notBefore);
            assertThat(r.evidence()).as("zaman %s", at).isNull();
            assertThat(r.pending()).isEqualTo("no_result");
        }
        // taze, okunabilir satır kanıt olur
        org.mockito.Mockito.when(ev.live.lastCheck("http", 42L))
                .thenReturn(new HashMap<>(Map.of("last_check_at", "2026-11-26T06:30:02", "status", "up")));
        assertThat(ev.afterTrigger(http, notBefore).evidence()).containsEntry("status", "up");

        // veritabanı sorgusu: kontrol zamanı okunamayan son satır da bu kontrolün sonucu sayılmaz
        ev.dbQueryChecks = org.mockito.Mockito.mock(com.sitemonitor.repository.DbQueryCheckRepository.class);
        DbQueryCheck c = new DbQueryCheck();
        c.setStatus("OK");
        c.setOk(true);
        c.setCheckedAt(null);
        org.mockito.Mockito.when(ev.dbQueryChecks.findTopByMonitorIdOrderByCheckedAtDesc(42L)).thenReturn(java.util.Optional.of(c));
        OnCallRoutineMonitorEvidence.Read d = ev.afterTrigger(row(NocType.DBQUERY, "Sorgu", "q"), notBefore);
        assertThat(d.evidence()).isNull();
        assertThat(d.pending()).isEqualTo("no_result");
    }

    @Test
    void timeHelpers() {
        java.time.Instant t = java.time.Instant.parse("2026-11-26T06:30:00Z");
        assertThat(OnCallRoutineMonitorEvidence.olderThan("2026-11-26T06:29:00", t)).isTrue();
        assertThat(OnCallRoutineMonitorEvidence.olderThan("2026-11-26T06:29:58", t)).isFalse();
        assertThat(OnCallRoutineMonitorEvidence.olderThan("2026-11-26T09:31:00+03:00", t)).isFalse();
        assertThat(OnCallRoutineMonitorEvidence.within("2026-11-26T06:30:00", t, t.plusSeconds(60))).isTrue();
        assertThat(OnCallRoutineMonitorEvidence.within("2026-11-26T06:31:00", t, t.plusSeconds(60))).isFalse();
        assertThat(OnCallRoutineMonitorEvidence.within(null, t, t.plusSeconds(60))).isFalse();
        assertThat(OnCallRoutineMonitorEvidence.freshSince("2026-11-26T06:29:58", t)).isTrue();
        assertThat(OnCallRoutineMonitorEvidence.freshSince(null, t)).isFalse();
        assertThat(OnCallRoutineMonitorEvidence.freshSince("bozuk", t)).isFalse();
        assertThat(Set.copyOf(OnCallRoutineEvidence.WIRE_KEYS)).hasSize(OnCallRoutineEvidence.WIRE_KEYS.size());
    }
}
