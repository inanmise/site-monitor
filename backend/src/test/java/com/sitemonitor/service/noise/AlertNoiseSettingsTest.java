package com.sitemonitor.service.noise;

import com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException;
import com.sitemonitor.service.AppSettingsCatalog;
import com.sitemonitor.service.AppSettingsService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** İ2 ayarları: varsayılan KAPALI, okuma sıkıştırır (bozuk değer hiçbir işi kırmaz), kayıt aralık dışını alan hatasıyla reddeder. */
class AlertNoiseSettingsTest {

    private static AppSettingsService settings(Map<String, Object> v) {
        AppSettingsService s = mock(AppSettingsService.class);
        when(s.getBoolean(anyString(), anyBoolean())).thenAnswer(i -> v.getOrDefault(i.getArgument(0), i.getArgument(1)));
        when(s.getInt(anyString(), anyInt())).thenAnswer(i -> v.getOrDefault(i.getArgument(0), i.getArgument(1)));
        when(s.getString(anyString(), anyString())).thenAnswer(i -> v.getOrDefault(i.getArgument(0), i.getArgument(1)));
        return s;
    }

    @Test
    @DisplayName("varsayılan: üç özellik de kapalı; null servis ve okuma hatası da kapalı")
    void defaultsOff() {
        AlertNoiseSettings.Config c = AlertNoiseSettings.read(settings(Map.of()));
        assertThat(c.flapEnabled()).isFalse();
        assertThat(c.raiseEnabled()).isFalse();
        assertThat(c.netEnabled()).isFalse();
        assertThat(AlertNoiseSettings.read(null)).isEqualTo(AlertNoiseSettings.Config.off());
        AppSettingsService broken = mock(AppSettingsService.class);
        when(broken.getBoolean(anyString(), anyBoolean())).thenThrow(new IllegalStateException("db"));
        assertThat(AlertNoiseSettings.read(broken)).isEqualTo(AlertNoiseSettings.Config.off());
    }

    @Test
    @DisplayName("okuma: aralık dışı değer varsayılana, 1–14 dk yükseltme KAPALI, bilinmeyen seviye HIGH")
    void readClamps() {
        AlertNoiseSettings.Config c = AlertNoiseSettings.read(settings(Map.of(
                AlertNoiseSettings.KEY_FLAP_ENABLED, true,
                AlertNoiseSettings.KEY_FLAP_MIN, 1,
                AlertNoiseSettings.KEY_FLAP_WINDOW_HOURS, 99,
                AlertNoiseSettings.KEY_FLAP_STABLE_MIN, -3,
                AlertNoiseSettings.KEY_RAISE_MINUTES, 5,
                AlertNoiseSettings.KEY_RAISE_LEVEL, "warning",
                AlertNoiseSettings.KEY_NET_GRACE, 1000)));
        assertThat(c.flapEnabled()).isTrue();
        assertThat(c.flapMinOpenings()).isEqualTo(AlertNoiseSettings.DEFAULT_FLAP_MIN);
        assertThat(c.flapWindowHours()).isEqualTo(AlertNoiseSettings.DEFAULT_FLAP_WINDOW);
        assertThat(c.flapStableMinutes()).isEqualTo(AlertNoiseSettings.DEFAULT_FLAP_STABLE);
        assertThat(c.raiseEnabled()).isFalse();
        assertThat(c.raiseLevel()).isEqualTo("HIGH");
        assertThat(c.netGraceMinutes()).isEqualTo(AlertNoiseSettings.DEFAULT_NET_GRACE);

        AlertNoiseSettings.Config on = AlertNoiseSettings.read(settings(Map.of(
                AlertNoiseSettings.KEY_RAISE_MINUTES, 60, AlertNoiseSettings.KEY_RAISE_LEVEL, "critical")));
        assertThat(on.raiseEnabled()).isTrue();
        assertThat(on.raiseMinutes()).isEqualTo(60);
        assertThat(on.raiseLevel()).isEqualTo("CRITICAL");
    }

    @Test
    @DisplayName("kayıt doğrulaması: aralık dışı alan hatası (alan = tam anahtar), 0 yükseltme kapalı, boş geçer")
    void validate() {
        assertThatThrownBy(() -> AlertNoiseSettings.validate(AlertNoiseSettings.KEY_FLAP_MIN, "2"))
                .isInstanceOf(FieldValidationException.class)
                .satisfies(e -> assertThat(((FieldValidationException) e).getFields()).containsKey(AlertNoiseSettings.KEY_FLAP_MIN));
        assertThatThrownBy(() -> AlertNoiseSettings.validate(AlertNoiseSettings.KEY_FLAP_WINDOW_HOURS, "25"))
                .isInstanceOf(FieldValidationException.class);
        assertThatThrownBy(() -> AlertNoiseSettings.validate(AlertNoiseSettings.KEY_FLAP_STABLE_MIN, "241"))
                .isInstanceOf(FieldValidationException.class);
        assertThatThrownBy(() -> AlertNoiseSettings.validate(AlertNoiseSettings.KEY_RAISE_MINUTES, "10"))
                .isInstanceOf(FieldValidationException.class);
        assertThatThrownBy(() -> AlertNoiseSettings.validate(AlertNoiseSettings.KEY_NET_GRACE, "4"))
                .isInstanceOf(FieldValidationException.class);
        assertThatCode(() -> AlertNoiseSettings.validate(AlertNoiseSettings.KEY_RAISE_MINUTES, "0")).doesNotThrowAnyException();
        assertThatCode(() -> AlertNoiseSettings.validate(AlertNoiseSettings.KEY_RAISE_MINUTES, "15")).doesNotThrowAnyException();
        assertThatCode(() -> AlertNoiseSettings.validate(AlertNoiseSettings.KEY_FLAP_MIN, "")).doesNotThrowAnyException();
        assertThatCode(() -> AlertNoiseSettings.validate("site.monitor.other", "x")).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("katalog: dokuz anahtar 'alert-noise' grubunda (ekran sırası = KEYS)")
    void catalog() {
        var group = AppSettingsCatalog.ALL.stream().filter(s -> AlertNoiseSettings.GROUP.equals(s.group()))
                .map(AppSettingsCatalog.Setting::key).toList();
        assertThat(group).containsExactlyElementsOf(AlertNoiseSettings.KEYS);
    }
}
