package com.sitemonitor.service.heartbeat;

import com.sitemonitor.service.MonitoringOutageService;
import com.sitemonitor.service.dbquery.DbQuerySchedule;
import com.sitemonitor.service.dbquery.DbQuerySchedule.Spec;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Alarm metinleri: kodlu öğe hatası, cümleler, saat biçimi, süre, zamanlama metni — ve R7: hiçbir nabız cümlesi ağ / DNS
 * işareti taşımaz (filo kesinti bastırmasına giremez; kod öneki ayrıca CONFIG sınıfına zorlar).
 */
class HeartbeatAlarmTextTest {

    private static long ist(String s) {
        return LocalDateTime.parse(s).atZone(DbQuerySchedule.ZONE).toInstant().toEpochMilli();
    }

    @Test
    void permanentNames() {
        assertThat(HeartbeatAlarmText.ALERT_TYPES).containsExactly("HEARTBEAT_LATE", "HEARTBEAT_FAIL", "HEARTBEAT_OVERRUN");
        assertThat(HeartbeatAlarmText.CODES).containsExactly("HB_LATE", "HB_FAIL", "HB_OVERRUN");
        assertThat(HeartbeatAlarmText.codeOf("heartbeat_late")).isEqualTo("HB_LATE");
        assertThat(HeartbeatAlarmText.codeOf("HEARTBEAT_FAIL")).isEqualTo("HB_FAIL");
        assertThat(HeartbeatAlarmText.codeOf("HEARTBEAT_OVERRUN")).isEqualTo("HB_OVERRUN");
        assertThat(HeartbeatAlarmText.codeOf("PORT_DOWN")).isNull();
        assertThat(HeartbeatAlarmText.isHeartbeatType("HEARTBEAT_LATE")).isTrue();
        assertThat(HeartbeatAlarmText.isHeartbeatType("HTTP_DOWN")).isFalse();
        assertThat(HeartbeatAlarmText.CTX_KEYS).doesNotHaveDuplicates().contains("hb_message", "expected_at");
    }

    @Test
    void itemError_codedAndStrippable() {
        String e = HeartbeatAlarmText.itemError("HB_LATE", "Beklenen sinyal gelmedi");
        assertThat(e).isEqualTo("[HB_LATE] Beklenen sinyal gelmedi");
        assertThat(HeartbeatAlarmText.isHeartbeatError(e)).isTrue();
        assertThat(HeartbeatAlarmText.stripCode(e)).isEqualTo("Beklenen sinyal gelmedi");
        assertThat(HeartbeatAlarmText.stripCode("connection refused")).isEqualTo("connection refused");
        assertThat(HeartbeatAlarmText.isHeartbeatError("[DB_TIMEOUT] x")).isFalse();
        assertThat(HeartbeatAlarmText.itemError("HB_FAIL", null)).isEqualTo("[HB_FAIL] ");
    }

    @Test
    void clock_sameDayShowsTimeOnly() {
        long now = ist("2026-12-01T12:00:00");
        assertThat(HeartbeatAlarmText.clock(ist("2026-12-01T02:15:00"), now)).isEqualTo("02:15");
        assertThat(HeartbeatAlarmText.clock(ist("2026-11-30T23:00:00"), now)).isEqualTo("30.11.2026 23:00");
        assertThat(HeartbeatAlarmText.clock(null, now)).isEqualTo("—");
    }

    @Test
    void iso_isUtc() {
        assertThat(HeartbeatAlarmText.iso(ist("2026-12-01T03:00:00"))).isEqualTo("2026-12-01T00:00:00");
        assertThat(HeartbeatAlarmText.iso(null)).isNull();
    }

    @Test
    void duration_humanText() {
        assertThat(HeartbeatAlarmText.duration(-5)).isEqualTo("0 sn");
        assertThat(HeartbeatAlarmText.duration(59)).isEqualTo("59 sn");
        assertThat(HeartbeatAlarmText.duration(60)).isEqualTo("1 dk");
        assertThat(HeartbeatAlarmText.duration(3600)).isEqualTo("1 sa");
        assertThat(HeartbeatAlarmText.duration(5400)).isEqualTo("1 sa 30 dk");
        assertThat(HeartbeatAlarmText.duration(86_400)).isEqualTo("1 gün");
        assertThat(HeartbeatAlarmText.duration(90_000)).isEqualTo("1 gün 1 sa");
    }

    @Test
    void sentences() {
        long now = ist("2026-12-01T12:00:00");
        assertThat(HeartbeatAlarmText.lateSentence(ist("2026-12-01T02:00:00"), ist("2026-12-01T02:15:00"), 1, now))
                .isEqualTo("Beklenen sinyal gelmedi (beklenen 02:00, en geç 02:15)");
        assertThat(HeartbeatAlarmText.lateSentence(ist("2026-12-01T02:00:00"), ist("2026-12-01T02:15:00"), 4, now))
                .endsWith(" · 4 dönem kaçırıldı");
        assertThat(HeartbeatAlarmText.failSentence(2)).isEqualTo("İş başarısız bildirdi (çıkış kodu 2)");
        assertThat(HeartbeatAlarmText.failSentence(null)).isEqualTo("İş başarısız bildirdi");
        assertThat(HeartbeatAlarmText.overrunSentence(ist("2026-12-01T01:00:00"), 1800, now))
                .isEqualTo("Çalışma azami süreyi aştı (başlangıç 01:00, azami 30 dk)");
    }

    @Test
    void scheduleText() {
        assertThat(HeartbeatAlarmText.scheduleText(new Spec("INTERVAL", 3600, null, List.of(), List.of(), false, List.of())))
                .isEqualTo("Her 1 sa (İstanbul saati)");
        assertThat(HeartbeatAlarmText.scheduleText(new Spec("CRON", 86_400, "0 2 * * *",
                List.of(new DbQuerySchedule.Window(List.of(), "01:00", "05:00")), List.of(), true, List.of("2026-12-31"))))
                .isEqualTo("Cron 0 2 * * * · izinli pencere · tatillerde beklenmez · ek tarihler (İstanbul saati)");
        assertThat(HeartbeatAlarmText.scheduleText(null)).isEqualTo("—");
    }

    /** R7: cümleler ağ / DNS işareti taşımaz — kod öneki olmasa bile kesinti sınıfına düşmez. */
    @Test
    void noNetworkWords() throws Exception {
        List<String> marks = new ArrayList<>();
        marks.addAll(marks("NETWORK_ERROR_MARKS"));
        marks.addAll(marks("DNS_ERROR_MARKS"));
        assertThat(marks).isNotEmpty();
        long now = ist("2026-12-01T12:00:00");
        List<String> sentences = List.of(
                HeartbeatAlarmText.lateSentence(now - 3_600_000L, now - 3_000_000L, 7, now),
                HeartbeatAlarmText.failSentence(137),
                HeartbeatAlarmText.failSentence(null),
                HeartbeatAlarmText.overrunSentence(now - 7_200_000L, 3600, now));
        for (String s : sentences) {
            String low = s.toLowerCase(Locale.ROOT);
            for (String m : marks) assertThat(low).as("'%s' cümlesinde ağ işareti '%s'", s, m).doesNotContain(m);
        }
    }

    @SuppressWarnings("unchecked")
    private static List<String> marks(String field) throws Exception {
        Field f = MonitoringOutageService.class.getDeclaredField(field);
        f.setAccessible(true);
        return (List<String>) f.get(null);
    }
}
