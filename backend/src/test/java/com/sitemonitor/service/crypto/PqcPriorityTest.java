package com.sitemonitor.service.crypto;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Kuantum önceliği (paket G3) — TEK doğruluk tablosu. Ön yüz ikizi {@code pqcPriorityModel.js} bu tabloyu
 * ({@code frontend/src/test/pqcPriority.test.js}) okuyup aynı sonuçları üretmek ZORUNDA.
 * Sütunlar: seviye · nedenler ("|" ayraçlı, "-" yok) · hassasiyet ("-" belirtilmemiş) · katman ("-" yok) · puan ("-" yok) ·
 * bant ("-" yok) · hndl (true | false | "-" bilinmiyor).
 */
class PqcPriorityTest {

    static final String[][] TABLE = {
            {"CRITICAL", "CHROME_P256_CA", "PUBLIC", "1", "65", "P2", "false"},
            {"RISK", "NO_PQ_KEX", "SECRET", "1", "95", "P1", "true"},
            {"RISK", "NO_PQ_KEX", "-", "1", "55", "P2", "-"},
            {"RISK", "NO_TLS13|NO_PQ_KEX", "CONFIDENTIAL", "2", "80", "P1", "true"},
            {"PARTIAL", "LEAF_P256", "INTERNAL", "4", "15", "P4", "false"},
            {"READY", "-", "SECRET", "1", "-", "-", "false"},
            {"CRITICAL", "CHROME_P256_CA|NO_PQ_KEX", "SECRET", "1", "100", "P1", "true"},
            {"RISK", "NO_PQ_KEX", "PUBLIC", "-", "37", "P3", "false"},
            {"RISK", "NO_PQ_KEX", "INTERNAL", "3", "40", "P3", "false"},
            {"UNKNOWN", "NO_PQ_KEX", "SECRET", "1", "-", "-", "true"},
            {"CRITICAL", "CHROME_P256_CA", "-", "-", "67", "P2", "false"},
            {"CRITICAL", "CHROME_P256_CA", "BOGUS", "1", "75", "P1", "false"},
            {"RISK", "NO_TLS13", "SECRET", "9", "87", "P1", "true"},
            {"PARTIAL", "-", "-", "2", "30", "P3", "false"},
            {"NOT_APPLICABLE", "-", "-", "-", "-", "-", "false"},
            {"RISK", "NO_PQ_KEX", "CONFIDENTIAL", "4", "70", "P1", "true"},
    };

    static List<String> reasons(String cell) {
        return "-".equals(cell) ? List.of() : Arrays.asList(cell.split("[|]"));
    }

    @Test
    void truthTable() {
        for (String[] r : TABLE) {
            PqcPriority.Result res = PqcPriority.of(r[0], reasons(r[1]), "-".equals(r[2]) ? null : r[2],
                    "-".equals(r[3]) ? null : Integer.valueOf(r[3]));
            String row = String.join(",", r);
            assertThat(res.priority()).as(row).isEqualTo("-".equals(r[4]) ? null : Integer.valueOf(r[4]));
            assertThat(res.band()).as(row).isEqualTo("-".equals(r[5]) ? null : r[5]);
            assertThat(res.hndl()).as(row).isEqualTo("-".equals(r[6]) ? null : Boolean.valueOf(r[6]));
        }
    }

    @Test
    void hndlRiskOutranksAChainProblemWithPublicData() {
        int hndlRisk = PqcPriority.of("RISK", List.of("NO_PQ_KEX"), "SECRET", 1).priority();
        int critPublic = PqcPriority.of("CRITICAL", List.of("CHROME_P256_CA"), "PUBLIC", 1).priority();
        assertThat(hndlRisk).isGreaterThan(critPublic);
    }

    @Test
    void unknownSensitivityIsNeverLow() {
        int unknown = PqcPriority.of("RISK", List.of("NO_PQ_KEX"), null, 2).priority();
        assertThat(unknown).isGreaterThan(PqcPriority.of("RISK", List.of("NO_PQ_KEX"), "PUBLIC", 2).priority());
        assertThat(unknown).isGreaterThan(PqcPriority.of("RISK", List.of("NO_PQ_KEX"), "INTERNAL", 2).priority());
        assertThat(PqcPriority.of("RISK", List.of("NO_PQ_KEX"), null, 2).hndl()).isNull();
    }

    @Test
    void nullReasonsAndBands() {
        assertThat(PqcPriority.of("RISK", null, "SECRET", 1).exposed()).isFalse();
        assertThat(PqcPriority.band(70)).isEqualTo("P1");
        assertThat(PqcPriority.band(69)).isEqualTo("P2");
        assertThat(PqcPriority.band(29)).isEqualTo("P4");
    }
}
