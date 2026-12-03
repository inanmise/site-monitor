package com.sitemonitor.service;

import com.sitemonitor.service.forward.AlertForwardService;
import com.sitemonitor.service.heartbeat.HeartbeatAlarmText;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * KAPI (R7, nabız izlemesi 12. tür, 2026-11-26): HEARTBEAT_LATE / HEARTBEAT_FAIL / HEARTBEAT_OVERRUN İŞ alarmıdır —
 * zamanlanmış iş gecikti / başarısız bildirdi / süresini aştı. Kesinti DEĞİLDİR: {@code DOWN_ALERT_TYPES}'a, fırtına
 * sayımına ve paydasına, gürültü analizinin "düşük" sınıfına GİRMEZ. "_FAIL ile biten yeni tür" refleksiyle bir kesinti
 * listesine eklenirse bu kapı adıyla kırılır. (MOS ağ sınıfı tarafı ayrı ajanın kapısıdır.)
 */
class HeartbeatNotAnOutageGateTest {

    private static final List<String> HB = List.of(
            EscalationService.TYPE_HEARTBEAT_LATE, EscalationService.TYPE_HEARTBEAT_FAIL, EscalationService.TYPE_HEARTBEAT_OVERRUN);

    @Test
    @DisplayName("Tür adları tek kaynakla aynı: EscalationService = HeartbeatAlarmText = MonitorTypeCatalog")
    void typeNamesAgree() {
        assertThat(EscalationService.HEARTBEAT_ALERT_TYPES).containsExactlyElementsOf(HeartbeatAlarmText.ALERT_TYPES);
        assertThat(HB).containsExactly(HeartbeatAlarmText.TYPE_LATE, HeartbeatAlarmText.TYPE_FAIL, HeartbeatAlarmText.TYPE_OVERRUN);
        assertThat(MonitorTypeCatalog.ORDER).contains("heartbeat");
        assertThat(MonitorTypeCatalog.ALERT_TYPES.get("heartbeat")).containsExactlyInAnyOrderElementsOf(HB);
        for (String t : HB) assertThat(EscalationService.isHeartbeat(t)).as(t).isTrue();
        assertThat(EscalationService.isHeartbeat("DBQUERY_FAIL")).isFalse();
        assertThat(EscalationService.isHeartbeat(null)).isFalse();
    }

    @Test
    @DisplayName("İzleme alarmıdır (MONITORING_ALERT_TYPES) ama KESİNTİ değildir (DOWN_ALERT_TYPES dışında)")
    void notInDownAlertTypes() {
        for (String t : HB) {
            assertThat(EscalationService.MONITORING_ALERT_TYPES).as(t).contains(t);
            assertThat(EscalationService.DOWN_ALERT_TYPES).as(t + " kesinti listesine eklenmiş (R7)").doesNotContain(t);
        }
    }

    @Test
    @DisplayName("Fırtına: payda SQL'i nabız tablosunu saymaz; gürültü analizinin 'düşük' sınıfında nabız yok")
    @SuppressWarnings("unchecked")
    void stormAndNoiseExempt() {
        assertThat(StormService.SQL_ACTIVE_BY_TEAM).doesNotContain("heartbeat_monitors");
        Set<String> downClass = (Set<String>) ReflectionTestUtils.getField(AlertNoiseService.class, "DOWN_CLASS");
        assertThat(downClass).isNotNull();
        for (String t : HB) assertThat(downClass).as(t + " gürültü 'düşük' sınıfına eklenmiş (R7)").doesNotContain(t);
        // Gürültü analizinin yavaşlık önerisi "_SLOW" sonekine bakar — nabız adları bu soneki taşımaz
        for (String t : HB) assertThat(t).doesNotEndWith("_SLOW");
    }

    @Test
    @DisplayName("Push: üç tür de 'degraded' şablonu (kesinti şablonu değil); RESOLVE her zamanki gibi 'resolve'")
    void pushTemplateIsDegraded() {
        for (String t : HB) {
            assertThat(UserPushService.templateKeyFor(t, "OPEN")).as(t).isEqualTo("degraded");
            assertThat(UserPushService.templateKeyFor(t, "RE_ALERT")).as(t).isEqualTo("degraded");
        }
        assertThat(UserPushService.templateKeyFor(EscalationService.TYPE_HEARTBEAT_FAIL, "RESOLVE"))
                .isEqualTo(UserPushService.templateKeyFor("HTTP_DOWN", "RESOLVE"));
    }

    @Test
    @DisplayName("Alarm iletisi 'kesinti değildir' der ve ağ sözcüğü taşımaz; bağlamsız yedek ileti de nabız cümlesi")
    void messageSaysNotAnOutage() {
        for (String t : HB) {
            String msg = EscalationService.heartbeatMessage("Gece yedeği", t, null);
            assertThat(msg).as(t).startsWith("YÜKSEK: Gece yedeği (zamanlanmış iş) — ").contains("kesinti değildir")
                    .doesNotContainIgnoringCase("timeout").doesNotContainIgnoringCase("connection")
                    .doesNotContain("zaman aşımı").doesNotContain("bağlantı").doesNotContain("[HB_");
        }
    }

    @Test
    @DisplayName("Alarm iletimi: her izleme türü anahtarının örnek alarm türü aynı anahtara geri döner (nabız dahil)")
    void forwardSampleTypeRoundTrips() {
        List<String> broken = new ArrayList<>();
        for (String key : MonitorTypeCatalog.ORDER) {
            String sample = EscalationService.sampleAlertTypeOf(key);
            String back = AlertForwardService.typeKeyOfAlert(sample);
            if (sample == null || !key.equals(back)) broken.add(key + " → " + sample + " → " + back);
        }
        assertThat(broken).as("iletim tür eşlemesi kırık").isEmpty();
        assertThat(EscalationService.sampleAlertTypeOf("heartbeat")).isEqualTo(EscalationService.TYPE_HEARTBEAT_LATE);
    }

    @Test
    @DisplayName("Yönlendirme bağımsız izleme gibi: takım yalnız olaydan (envanter UG takımı karışmaz)")
    void routesAsStandalone() {
        for (String t : HB) {
            // özel statik yardımcı — ReflectionTestUtils sınıf hedefiyle statik çağrı
            Boolean standalone = ReflectionTestUtils.invokeMethod(EscalationService.class, "isStandaloneMon", t);
            assertThat(standalone).as(t).isTrue();
        }
    }
}
