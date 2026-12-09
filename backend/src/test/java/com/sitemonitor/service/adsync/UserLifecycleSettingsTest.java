package com.sitemonitor.service.adsync;

import com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException;
import com.sitemonitor.service.AppSettingsCatalog;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.assertThatNoException;

/** Kişi yaşam döngüsü ayarlarının kayıt kuralları + katalog varsayılanları (Y2). */
class UserLifecycleSettingsTest {

    @Test
    void validate_cronAndRanges() {
        assertThatNoException().isThrownBy(() -> UserLifecycleSettings.validate(UserLifecycleSettings.KEY_CRON, "0 30 2 * * *"));
        assertThatNoException().isThrownBy(() -> UserLifecycleSettings.validate(UserLifecycleSettings.KEY_CRON, "  "));
        assertThatThrownBy(() -> UserLifecycleSettings.validate(UserLifecycleSettings.KEY_CRON, "30 2 * * *"))
                .isInstanceOf(FieldValidationException.class);
        assertThatThrownBy(() -> UserLifecycleSettings.validate(UserLifecycleSettings.KEY_CRON, "x".repeat(121)))
                .isInstanceOf(FieldValidationException.class);
        assertThatNoException().isThrownBy(() -> UserLifecycleSettings.validate(UserLifecycleSettings.KEY_MAX_PCT, "1"));
        assertThatNoException().isThrownBy(() -> UserLifecycleSettings.validate(UserLifecycleSettings.KEY_MAX_PCT, "100"));
        assertThatThrownBy(() -> UserLifecycleSettings.validate(UserLifecycleSettings.KEY_MAX_PCT, "0"))
                .isInstanceOf(FieldValidationException.class);
        assertThatThrownBy(() -> UserLifecycleSettings.validate(UserLifecycleSettings.KEY_MAX_PCT, "101"))
                .isInstanceOf(FieldValidationException.class);
        assertThatThrownBy(() -> UserLifecycleSettings.validate(UserLifecycleSettings.KEY_MAX_MIN, "beş"))
                .isInstanceOf(FieldValidationException.class);
        assertThatNoException().isThrownBy(() -> UserLifecycleSettings.validate(UserLifecycleSettings.KEY_MAX_MIN, "10000"));
        assertThatThrownBy(() -> UserLifecycleSettings.validate(UserLifecycleSettings.KEY_MAX_MIN, "10001"))
                .isInstanceOf(FieldValidationException.class);
    }

    @Test
    void clamp_outOfRangeIsDefault() {
        assertThat(UserLifecycleSettings.clamp(0, 1, 100, 10)).isEqualTo(10);
        assertThat(UserLifecycleSettings.clamp(101, 1, 100, 10)).isEqualTo(10);
        assertThat(UserLifecycleSettings.clamp(25, 1, 100, 10)).isEqualTo(25);
    }

    @Test
    void propertyDefaults_syncOnNoticeOff() throws Exception {
        java.util.Properties p = new java.util.Properties();
        try (var in = java.nio.file.Files.newInputStream(java.nio.file.Path.of("src/main/resources/application.properties"))) {
            p.load(in);
        }
        assertThat(p.getProperty(UserLifecycleSettings.KEY_ENABLED)).isEqualTo("${AD_SYNC_ENABLED:true}");
        assertThat(p.getProperty(UserLifecycleSettings.KEY_GRANT_NOTICE)).isEqualTo("${TEAM_ACCESS_EXPIRY_NOTICE:false}");
        assertThat(p.getProperty(UserLifecycleSettings.KEY_CRON)).isEqualTo("${AD_SYNC_CRON:" + UserLifecycleSettings.DEFAULT_CRON + "}");
        assertThat(UserLifecycleSettings.validCron(UserLifecycleSettings.DEFAULT_CRON)).isTrue();
        for (String key : UserLifecycleSettings.KEYS) assertThat(AppSettingsCatalog.byKey(key)).as(key).isNotNull();
    }
}
