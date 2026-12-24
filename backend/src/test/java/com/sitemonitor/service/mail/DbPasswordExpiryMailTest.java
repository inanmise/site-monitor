package com.sitemonitor.service.mail;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** V-A — veritabanı hesabı parola süresi e-postası: konu, gün metni, İstanbul günü, hedef, derin bağlantı; parola / kullanıcı YOK. */
class DbPasswordExpiryMailTest {

    private static final DbPasswordExpiryMail.Info INFO = new DbPasswordExpiryMail.Info("Sipariş veritabanı (salt okunur)",
            "POSTGRESQL", "db-orders.internal", 5432, "orders", "2026-12-27T21:30:00", 3);

    @Test
    @DisplayName("konu ve gün metni: N gün sonra / bugün / doldu; '[Site Monitor]' önekli")
    void subjects() {
        assertThat(DbPasswordExpiryMail.subject("Sipariş DB", 14))
                .isEqualTo("[Site Monitor] Veritabanı hesabının parolası 14 gün sonra doluyor: Sipariş DB");
        assertThat(DbPasswordExpiryMail.subject("Sipariş DB", 0)).contains("bugün doluyor");
        assertThat(DbPasswordExpiryMail.subject("Sipariş DB", -2)).contains("doldu");
        assertThat(DbPasswordExpiryMail.subject(null, 1)).endsWith(": —");
    }

    @Test
    @DisplayName("gövde: bağlantı, tür, sunucu, İstanbul günü (UTC 21:30 → ertesi gün), bağlantı; HTML ve metin aynı bilgiyi taşır")
    void body() {
        MailDoc.Mail m = DbPasswordExpiryMail.build("Ödeme Altyapısı (Uzun Bölüm Adı / Birim)", INFO, "https://sm.example.com/");
        assertThat(m.html()).contains("Sipariş veritabanı (salt okunur)").contains("PostgreSQL")
                .contains("db-orders.internal:5432 / orders").contains("28.12.2026").contains("3 gün")
                .contains("https://sm.example.com/?tab=dbquery");
        assertThat(m.text()).contains("Sipariş veritabanı (salt okunur)").contains("28.12.2026").contains("3 gün")
                .contains("Bağlantıyı dene");
        // DBA'ya giden betik / gizli bilgi yok: kullanıcı adı, parola alanı postada geçmez
        assertThat(m.html()).doesNotContain("password").doesNotContain("ro_monitor");
        assertThat(DbPasswordExpiryMail.day("bozuk")).isEqualTo("bozuk");
        assertThat(DbPasswordExpiryMail.day(null)).isEqualTo("—");
        assertThat(DbPasswordExpiryMail.typeLabel("MSSQL")).isEqualTo("Microsoft SQL Server");
    }
}
