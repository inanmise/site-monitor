package com.sitemonitor.service.adsync;

import com.sitemonitor.model.LdapFieldLocks;
import com.sitemonitor.service.LdapDirectoryService;
import com.sitemonitor.service.LdapDirectoryService.AccountPresence;
import com.sitemonitor.service.LdapDirectoryService.SyncEntry;
import com.sitemonitor.service.userlife.UserLifecycleQueries.SyncCandidate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Gece AD eşitlemesinin saf kuralları (Y2): karar tablosu. */
class AdAccountSyncRulesTest {

    static final Instant NOW = Instant.parse("2026-12-03T02:30:00Z");

    /** Unix ms → AD Integer8 (1601'den 100 ns). */
    static String fileTime(Instant at) {
        return String.valueOf((at.toEpochMilli() + 11_644_473_600_000L) * 10_000L);
    }

    static SyncEntry found(String uac, String expires) {
        return new SyncEntry(AccountPresence.FOUND, uac, expires, Map.of());
    }

    @Test
    void reasonOf_truthTable() {
        assertThat(AdAccountSyncRules.reasonOf(null, NOW)).isNull();
        assertThat(AdAccountSyncRules.reasonOf(new SyncEntry(AccountPresence.NOT_FOUND, null, null, Map.of()), NOW))
                .isEqualTo(AdAccountSyncRules.REASON_NOT_FOUND);
        assertThat(AdAccountSyncRules.reasonOf(found("514", "0"), NOW)).isEqualTo(AdAccountSyncRules.REASON_DISABLED);
        assertThat(AdAccountSyncRules.reasonOf(found("66050", null), NOW)).isEqualTo(AdAccountSyncRules.REASON_DISABLED);
        assertThat(AdAccountSyncRules.reasonOf(found("512", "0"), NOW)).isNull();
        assertThat(AdAccountSyncRules.reasonOf(found("512", String.valueOf(Long.MAX_VALUE)), NOW)).isNull();
        assertThat(AdAccountSyncRules.reasonOf(found("512", fileTime(NOW.minusSeconds(3600))), NOW))
                .isEqualTo(AdAccountSyncRules.REASON_EXPIRED);
        assertThat(AdAccountSyncRules.reasonOf(found("512", fileTime(NOW)), NOW)).isEqualTo(AdAccountSyncRules.REASON_EXPIRED);
        assertThat(AdAccountSyncRules.reasonOf(found("512", fileTime(NOW.plusSeconds(86_400))), NOW)).isNull();
        // Okunamayan değerler "etkin" sayılır — bilinmeyen hesap pasife alınmaz.
        assertThat(AdAccountSyncRules.reasonOf(found("abc", "xyz"), NOW)).isNull();
        assertThat(AdAccountSyncRules.reasonOf(found(null, null), NOW)).isNull();
        assertThat(AdAccountSyncRules.reasonOf(found("", "  "), NOW)).isNull();
    }

    @Test
    void adFileTime_roundTrip() {
        Instant at = Instant.parse("2020-05-01T10:00:00Z");
        assertThat(LdapDirectoryService.adFileTime(fileTime(at))).isEqualTo(at);
    }

    @ParameterizedTest(name = "affected={0} total={1} pct={2} min={3} → {4}")
    @CsvSource({
            "0, 100, 10, 5, false",
            "4, 10, 10, 5, false",       // en az eşiğinin altında
            "5, 100, 10, 5, false",      // %5 ≤ %10
            "10, 100, 10, 5, false",     // tam %10 aşmaz
            "11, 100, 10, 5, true",
            "5, 20, 10, 5, true",        // %25
            "5, 0, 10, 5, true",         // toplam bilinmiyor → güvenli taraf: dur
            "1, 1, 10, 1, true",
            "1, 1000, 10, 1, false",
            "3, 4, 100, 1, false",       // %100 eşiği hiçbir zaman aşılmaz
            "2000, 20000, 10, 5, false",
            "2001, 20000, 10, 5, true",
    })
    void thresholdExceeded(int affected, int total, int pct, int min, boolean expected) {
        assertThat(AdAccountSyncRules.thresholdExceeded(affected, total, pct, min)).isEqualTo(expected);
    }

    @Test
    void driftOf_lockedAndMissingFieldsAreNotDrift() {
        SyncCandidate u = new SyncCandidate(1, "N1", "Ayşe Yılmaz", "ayse@x.com", "5551112233", "Uzman", "BT", null, 3L);
        SyncEntry same = new SyncEntry(AccountPresence.FOUND, "512", "0",
                Map.of("displayName", " ayşe yılmaz ", "mail", "AYSE@x.com", "mobile", "5551112233", "title", "Uzman",
                        "department", "BT"));
        assertThat(AdAccountSyncRules.driftOf(u, same)).isEmpty();

        SyncEntry diff = new SyncEntry(AccountPresence.FOUND, "512", "0",
                Map.of("displayName", "Ayşe Kaya", "mail", "ayse.kaya@x.com", "title", "Müdür"));
        assertThat(AdAccountSyncRules.driftOf(u, diff))
                .containsExactly(LdapFieldLocks.DISPLAY_NAME, LdapFieldLocks.EMAIL, LdapFieldLocks.TITLE);

        SyncCandidate locked = new SyncCandidate(1, "N1", "Ayşe Yılmaz", "ayse@x.com", "5551112233", "Uzman", "BT",
                LdapFieldLocks.EMAIL, 3L);
        assertThat(AdAccountSyncRules.driftOf(locked, diff)).containsExactly(LdapFieldLocks.DISPLAY_NAME, LdapFieldLocks.TITLE);

        assertThat(AdAccountSyncRules.driftOf(u, new SyncEntry(AccountPresence.NOT_FOUND, null, null, Map.of()))).isEmpty();
        assertThat(AdAccountSyncRules.driftOf(u, null)).isEmpty();
        // Boş AD değeri ↔ dolu yerel = fark; boş ↔ boş = fark yok.
        SyncCandidate noPhone = new SyncCandidate(2, "N2", "X", null, null, null, null, null, null);
        assertThat(AdAccountSyncRules.driftOf(noPhone, new SyncEntry(AccountPresence.FOUND, "512", "0",
                Map.of("mobile", " ", "mail", "")))).isEmpty();
    }

    @Test
    void driftFieldsAreTheReportFields() {
        assertThat(AdAccountSyncRules.DRIFT_FIELDS.stream().map(f -> f[0]).toList())
                .isEqualTo(List.of(LdapFieldLocks.DISPLAY_NAME, LdapFieldLocks.EMAIL, LdapFieldLocks.PHONE,
                        LdapFieldLocks.TITLE, LdapFieldLocks.DEPARTMENT));
    }
}
