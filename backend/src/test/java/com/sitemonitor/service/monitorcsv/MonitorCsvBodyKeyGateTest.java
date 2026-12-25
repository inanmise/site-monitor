package com.sitemonitor.service.monitorcsv;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * KAPI (2026-11-19): CSV sütunlarının gövde anahtarları izleme uçlarında GERÇEKTEN okunuyor mu. İçe aktarım satırı
 * MonitoringController'ın create / update metotlarına verir; denetleyicinin okumadığı bir anahtar sessizce yok sayılırdı ve
 * önizleme "güncellenecek" deyip hiçbir şey değişmezdi. Kaynak taranır: anahtar denetleyicide (ya da zamanlama anahtarlarında
 * {@code ScriptedSchedule}'de) tırnaklı metin olarak geçmeli. Türlerin sütun listesi de sabit sözleşmedir (başlık adları kalıcı).
 */
class MonitorCsvBodyKeyGateTest {

    private static String read(String rel) throws Exception {
        return Files.readString(Path.of("src", "main", "java", "com", "sitemonitor").resolve(rel), StandardCharsets.UTF_8);
    }

    @Test
    @DisplayName("her sütunun gövde anahtarı izleme uçlarında okunur")
    void everyBodyKeyIsReadByTheController() throws Exception {
        String controller = read("controller/MonitoringController.java");
        String schedule = read("service/ScriptedSchedule.java");
        String noc = read("service/noc/NocMonitorService.java");
        List<String> missing = new ArrayList<>();
        for (String type : MonitorCsvSpec.TYPES) {
            MonitorCsvSpec.TypeSpec spec = MonitorCsvSpec.of(type);
            assertThat(spec).as(type).isNotNull();
            for (MonitorCsvSpec.Column c : spec.columns()) {
                if (c.bodyKey() == null) continue;
                String lit = "\"" + c.bodyKey() + "\"";
                if (!controller.contains(lit) && !schedule.contains(lit) && !noc.contains(lit)) missing.add(type + "." + c.header() + " → " + c.bodyKey());
            }
        }
        assertThat(missing).as("denetleyicide okunmayan gövde anahtarları").isEmpty();
    }

    @Test
    @DisplayName("türler ve başlıklar: on bir tür, her birinde name + team ilk iki sütun, başlıklar snake_case ve tekil, sır sütunu yok")
    void headersContract() {
        assertThat(MonitorCsvSpec.TYPES).containsExactly("http", "keyword", "page", "pagespeed", "ping", "port", "dns", "domain",
                "scripted", "dbquery", "heartbeat");
        for (String type : MonitorCsvSpec.TYPES) {
            List<String> h = MonitorCsvSpec.of(type).headers();
            assertThat(h.subList(0, 2)).as(type).containsExactly("name", "team");
            assertThat(new HashSet<>(h)).as(type + " tekil").hasSize(h.size());
            for (MonitorCsvSpec.Column c : MonitorCsvSpec.of(type).columns()) {
                String x = c.header();
                assertThat(x).as(type).matches("[a-z][a-z0-9_]*");
                // Yalnız-bilgi sütunları (…_set) "kaynakta vardı" bayrağıdır; bilgi METNİ sütunları yalnız nabızın genel kimliği ve
                // sinyal adresi (gizli değil, ortamlar arası taşınmaz); yazılabilir sütunların hiçbiri sır taşımaz
                if (c.kind() == MonitorCsvSpec.Kind.INFO) {
                    assertThat(x).as(type + " bilgi sütunu").endsWith("_set");
                    assertThat(c.bodyKey()).isNull();
                } else if (c.kind() == MonitorCsvSpec.Kind.INFO_TEXT) {
                    assertThat(type).as("bilgi metni yalnız nabızda").isEqualTo("heartbeat");
                    assertThat(x).as(type + " bilgi metni").isIn(MonitorCsvSpec.H_PUBLIC_ID, MonitorCsvSpec.H_PING_URL);
                    assertThat(c.bodyKey()).isNull();
                    assertThat(c.info()).isTrue();
                } else {
                    assertThat(x).as(type + " sır sütunu").doesNotContain("pass").doesNotContain("secret")
                            .isNotEqualTo("custom_headers");
                }
            }
            Set<String> req = MonitorCsvSpec.of(type).createRequired();
            for (String r : req) assertThat(h).as(type + " zorunlu " + r).contains(r);
        }
    }

    @Test
    @DisplayName("nabız: anahtar / özet / ipucu / canlı durum hiçbir sütunda yok; teyit / kurtarma sütunu yok; ad tüm takımlarda tekil")
    void heartbeatColumnsCarryNoKey() {
        MonitorCsvSpec.TypeSpec spec = MonitorCsvSpec.of("heartbeat");
        assertThat(spec.nameUniqueGlobal()).isTrue();
        assertThat(spec.permission()).isEqualTo("monitoring.crud");
        assertThat(spec.headers()).contains("purpose", "schedule_mode", "interval_seconds", "cron_expression", "windows",
                "blackouts", "skip_holidays", "skip_dates", "grace_seconds", "max_runtime_seconds", "min_runtime_seconds", "allowed_sources",
                "alert_level", "notify_email", "notify_webhook", "notification_group", "noc_notify", "noc_groups",
                MonitorCsvSpec.H_KEY_SET, MonitorCsvSpec.H_PUBLIC_ID, MonitorCsvSpec.H_PING_URL);
        for (String h : spec.headers()) {
            assertThat(h).as("anahtar sütunu").doesNotContain("hash").doesNotContain("hint").isNotEqualTo("key");
            assertThat(h).as("canlı durum").doesNotStartWith("last_").isNotEqualTo("due_ms");
            assertThat(h).as("nabızda teyit / kurtarma yok").doesNotStartWith("confirm_").doesNotStartWith("recovery_");
        }
        assertThat(spec.column(MonitorCsvSpec.H_KEY_SET).kind()).isEqualTo(MonitorCsvSpec.Kind.INFO);
        assertThat(MonitorCsvSpec.pingPath("hb_abc")).isEqualTo("/api/public/heartbeat/hb_abc");
        assertThat(MonitorCsvSpec.pingPath(null)).isNull();
        assertThat(MonitorCsvSpec.pingPath(" ")).isNull();
    }
}
