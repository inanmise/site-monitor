package com.sitemonitor.service.crypto;

import com.sitemonitor.service.AppSettingsService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Kurum iç hedef tarihi (paket K-D): katı kayıt kuralı, hoşgörülü okuma, etkin hedef. */
class PqcTargetTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 12, 24);

    @Test
    @DisplayName("kayıt doğrulaması: gerçek gün, bugünden en çok 1 yıl geri, Chrome kural gününden sonra değil; boş geçerli")
    void problemTable() {
        assertThat(PqcTarget.problem(null, TODAY)).isNull();
        assertThat(PqcTarget.problem("", TODAY)).isNull();
        assertThat(PqcTarget.problem("   ", TODAY)).isNull();
        assertThat(PqcTarget.problem("2027-01-31", TODAY)).isNull();
        assertThat(PqcTarget.problem(" 2027-01-31 ", TODAY)).as("baş / son boşluk").isNull();
        assertThat(PqcTarget.problem("2027-03-15", TODAY)).as("Chrome günü sınır").isNull();
        assertThat(PqcTarget.problem("2025-12-24", TODAY)).as("tam 365 gün geri").isNull();

        assertThat(PqcTarget.problem("2027-02-30", TODAY)).isEqualTo("format");
        assertThat(PqcTarget.problem("2027/01/31", TODAY)).isEqualTo("format");
        assertThat(PqcTarget.problem("27-01-31", TODAY)).isEqualTo("format");
        assertThat(PqcTarget.problem("2027-1-31", TODAY)).isEqualTo("format");
        assertThat(PqcTarget.problem("abc", TODAY)).isEqualTo("format");
        assertThat(PqcTarget.problem("2025-12-23", TODAY)).isEqualTo("too_old");
        assertThat(PqcTarget.problem("2027-03-16", TODAY)).isEqualTo("after_deadline");
    }

    @Test
    @DisplayName("hoşgörülü okuma: bozuk ya da Chrome gününden sonraki değer = ayar yok; etkin hedef = iç hedef ya da Chrome günü")
    void parseAndEffective() {
        assertThat(PqcTarget.parse("2027-01-31")).isEqualTo(LocalDate.of(2027, 1, 31));
        assertThat(PqcTarget.parse("2027-03-16")).isNull();
        assertThat(PqcTarget.parse("bozuk")).isNull();
        assertThat(PqcTarget.parse(null)).isNull();

        AppSettingsService s = mock(AppSettingsService.class);
        when(s.getString(anyString(), anyString())).thenReturn("2027-02-01");
        assertThat(PqcTarget.internal(s)).isEqualTo(LocalDate.of(2027, 2, 1));
        assertThat(PqcTarget.effective(s)).isEqualTo(LocalDate.of(2027, 2, 1));

        when(s.getString(anyString(), anyString())).thenReturn("");
        assertThat(PqcTarget.internal(s)).isNull();
        assertThat(PqcTarget.effective(s)).isEqualTo(PqcOverviewService.DEADLINE);

        when(s.getString(anyString(), anyString())).thenThrow(new IllegalStateException("db"));
        assertThat(PqcTarget.internal(s)).as("okunamayan ayar = yok").isNull();
        assertThat(PqcTarget.effective(s)).isEqualTo(PqcOverviewService.DEADLINE);
        assertThat(PqcTarget.effective(null)).isEqualTo(PqcOverviewService.DEADLINE);
    }
}
