package com.sitemonitor.model;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DataSensitivityTest {

    @Test
    void normalizeAcceptsCodesAndTurkishNames() {
        assertThat(DataSensitivity.normalize(null)).isNull();
        assertThat(DataSensitivity.normalize("  ")).isNull();
        assertThat(DataSensitivity.normalize("public")).isEqualTo("PUBLIC");
        assertThat(DataSensitivity.normalize("Genel")).isEqualTo("PUBLIC");
        assertThat(DataSensitivity.normalize("İç")).isEqualTo("INTERNAL");
        assertThat(DataSensitivity.normalize("INTERNAL")).isEqualTo("INTERNAL");
        assertThat(DataSensitivity.normalize("gizli")).isEqualTo("CONFIDENTIAL");
        assertThat(DataSensitivity.normalize("Çok gizli")).isEqualTo("SECRET");
        assertThat(DataSensitivity.normalize("COK_GIZLI")).isEqualTo("SECRET");
        assertThat(DataSensitivity.normalize("secret")).isEqualTo("SECRET");
    }

    @Test
    void unknownValuesAreRejected() {
        assertThatThrownBy(() -> DataSensitivity.normalize("çok çok gizli")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DataSensitivity.normalize("x".repeat(80))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void valuesOrderAndHigh() {
        assertThat(DataSensitivity.VALUES).containsExactly("PUBLIC", "INTERNAL", "CONFIDENTIAL", "SECRET");
        assertThat(DataSensitivity.high("CONFIDENTIAL")).isTrue();
        assertThat(DataSensitivity.high("SECRET")).isTrue();
        assertThat(DataSensitivity.high("INTERNAL")).isFalse();
        assertThat(DataSensitivity.high(null)).isFalse();
    }
}
