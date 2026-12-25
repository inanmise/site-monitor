package com.sitemonitor.model;

import jakarta.persistence.*;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Kayıtlı veritabanı bağlantısı (2026-10-31) — TAKIM belgesidir: yalnız sahip takım görür ve kullanır (erişim paylaşımıyla
 * da açılmaz). İzleme düzenleyebilen takım üyesi ekler / düzenler / siler (kullanıcı kararı).
 *
 * <p>JDBC URL'i kullanıcıdan ALINMAZ; alanlardan kurulur (URL parametresi enjeksiyonu yok). Parola {@code SecretCipher}
 * ile şifreli saklanır, API'den asla dönmez (yalnız {@code password_set}). Sağlık alanlarını yalnız servis yazar
 * (hedefli koşullu UPDATE — bir varlık kaydı eş zamanlı bir düzenlemeyi ezmesin).
 *
 * <p><b>Varlık kaydı neyi YAZMAZ</b> (inceleme 2026-10-31, D4): sağlık kolonları ve {@code password_enc}
 * {@code updatable = false} — yalnız hedefli UPDATE'ler yazar ({@code recordTest} / {@code recordUseOk} /
 * {@code recordUseError} / {@code updatePasswordEnc}, anahtar döndürmenin koşullu yeniden şifrelemesi). Düzenleme
 * ({@code DbConnectionProfileService.update}) okunduğu andaki değerleri geri yazıp araya giren bir izleme çalıştırmasının
 * sağlık izini ya da yeni anahtarla şifrelenmiş parolayı (eski anahtarlı metinle) EZMİYOR. {@code @DynamicUpdate}: kalan
 * kolonlardan da yalnız değişenler yazılır.
 */
@Entity
@org.hibernate.annotations.DynamicUpdate
@Table(name = "db_connection_profiles",
       indexes = @Index(name = "idx_dbcp_team", columnList = "team_id"))
@Data
@NoArgsConstructor
public class DbConnectionProfile {

    public static final String ORACLE = "ORACLE", MSSQL = "MSSQL", POSTGRESQL = "POSTGRESQL", MYSQL = "MYSQL";
    public static final String ORACLE_SERVICE = "SERVICE", ORACLE_SID = "SID";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "team_id", nullable = false)
    private Long teamId;

    /** Takımda tekil ad (büyük-küçük harf duyarsız, ≤ 120). */
    @Column(nullable = false, length = 120)
    private String name;

    /** {@link #ORACLE} | {@link #MSSQL} | {@link #POSTGRESQL} | {@link #MYSQL} (MySQL ve MariaDB). */
    @Column(name = "db_type", nullable = false, length = 12)
    private String dbType;

    @Column(nullable = false)
    private String host;

    @Column(nullable = false)
    private Integer port;

    /** PostgreSQL / MSSQL / MySQL veritabanı adı (MySQL'de isteğe bağlı) ya da Oracle servis adı / SID. */
    @Column(name = "database_name", length = 128)
    private String databaseName;

    /** Yalnız Oracle: {@link #ORACLE_SERVICE} (varsayılan) | {@link #ORACLE_SID}. */
    @Column(name = "oracle_mode", length = 8)
    private String oracleMode;

    /** Yalnız MSSQL: adlandırılmış örnek (isteğe bağlı). */
    @Column(name = "mssql_instance", length = 64)
    private String mssqlInstance;

    @Column(nullable = false, length = 128)
    private String username;

    @Column(name = "password_enc", columnDefinition = "TEXT", updatable = false)
    @com.fasterxml.jackson.annotation.JsonIgnore
    private String passwordEnc;

    /** Yalnız PostgreSQL: disable | prefer (varsayılan) | require | verify-full. */
    @Column(name = "ssl_mode", length = 16)
    private String sslMode;

    /** Yalnız MSSQL: bağlantıyı şifrele (varsayılan true). */
    @Column(name = "mssql_encrypt")
    private Boolean mssqlEncrypt;

    /** Yalnız MSSQL: sunucu sertifikasını doğrulamadan güven (varsayılan false). */
    @Column(name = "mssql_trust_server_certificate")
    private Boolean mssqlTrustServerCertificate;

    /**
     * Yalnız Oracle: TLS (TCPS) ile bağlan (r177) — varsayılan port 2484, sunucu sertifikası kurum CA paketi + JVM cacerts ile
     * ve sunucu ADIYLA doğrulanır. null = kapalı (eski kayıt).
     */
    @Column(name = "oracle_tcps")
    private Boolean oracleTcps;

    /**
     * Yedek / ek sunucular (2026-12-24, V-A): PostgreSQL ve Oracle (yalnız SERVICE kipi) için virgülle ayrılmış
     * {@code host:port} listesi, en çok 4. Her ad SsrfGuard'dan geçer ve bağlantı doğrulanan IP'ye kilitlenir.
     */
    @Column(name = "extra_hosts", length = 600)
    private String extraHosts;

    /** Yalnız PostgreSQL: any (varsayılan) | primary | preferSecondary | secondary. */
    @Column(name = "pg_target_server_type", length = 20)
    private String pgTargetServerType;

    /** Yalnız MSSQL: {@code applicationIntent=ReadOnly} gönder. null = açık (bugünkü davranış). */
    @Column(name = "mssql_read_only_intent")
    private Boolean mssqlReadOnlyIntent;

    /** Yalnız MSSQL: çok alt ağlı devretme — doğrulanan adreslerden ulaşılanı seç ({@code multiSubnetFailover=true}). */
    @Column(name = "mssql_multi_subnet_failover")
    private Boolean mssqlMultiSubnetFailover;

    /** Günlük bağlantı sınırı (İstanbul günü, tüm çalıştırma türleri); null = sınırsız. */
    @Column(name = "max_runs_per_day")
    private Integer maxRunsPerDay;

    /** Bağlanma zaman aşımı (ms, 1000–30000; varsayılan 10000). */
    @Column(name = "connect_timeout_ms")
    private Integer connectTimeoutMs = 10000;

    @Column(length = 500)
    private String description;

    // ── Sağlık (yalnız servis yazar) ─────────────────────────────────────────

    @Column(name = "last_test_at", length = 30, updatable = false)
    private String lastTestAt;

    @Column(name = "last_test_ok", updatable = false)
    private Boolean lastTestOk;

    @Column(name = "last_test_ms", updatable = false)
    private Integer lastTestMs;

    /** Maskeli (≤ 500). */
    @Column(name = "last_test_error", length = 500, updatable = false)
    private String lastTestError;

    /** Son başarılı denemede sunucunun bildirdiği ürün / sürüm (DatabaseMetaData, ≤ 200). */
    @Column(name = "server_version", length = 200, updatable = false)
    private String serverVersion;

    /** İzlemelerin bu bağlantıyı son kullandığı an (başarılı ya da değil). */
    @Column(name = "last_used_at", length = 30, updatable = false)
    private String lastUsedAt;

    @Column(name = "last_ok_at", length = 30, updatable = false)
    private String lastOkAt;

    @Column(name = "last_error_at", length = 30, updatable = false)
    private String lastErrorAt;

    /** Maskeli (≤ 500). */
    @Column(name = "last_error", length = 500, updatable = false)
    private String lastError;

    @Column(name = "last_duration_ms", updatable = false)
    private Integer lastDurationMs;

    /**
     * Son başarılı bağlantı denemesinin hesap yetkisi özeti (r177): {@code {checked, read_only, findings, checked_at}} — katalog
     * bilgisi, veri / parola yok. Yalnız hedefli UPDATE ({@code recordPrivileges}) yazar.
     */
    @Column(name = "last_privileges_json", columnDefinition = "TEXT", updatable = false)
    private String lastPrivilegesJson;

    // ── Parola reddi devre kesicisi, parola son kullanma, günlük sayaç (V-A; yalnız hedefli UPDATE yazar) ─────────

    /** Art arda DB_AUTH ile biten bağlantı sayısı (devre kapalıyken sayılır). */
    @Column(name = "auth_fail_count", updatable = false)
    private Integer authFailCount;

    /** Devre kesicinin açıldığı an (null = kapalı). */
    @Column(name = "auth_breaker_open_at", length = 30, updatable = false)
    private String authBreakerOpenAt;

    /** Yarı açık tek deneme hakkını alan çalıştırmanın anı (iki pod aynı anda denemesin). */
    @Column(name = "auth_breaker_probe_at", length = 30, updatable = false)
    private String authBreakerProbeAt;

    /** EXPIRES | NEVER | UNKNOWN (null = hiç okunmadı). */
    @Column(name = "password_expiry_state", length = 12, updatable = false)
    private String passwordExpiryState;

    /** Hesap parolasının bitiş anı (UTC ISO, yalnız EXPIRES). */
    @Column(name = "password_expires_at", length = 30, updatable = false)
    private String passwordExpiresAt;

    @Column(name = "password_expiry_checked_at", length = 30, updatable = false)
    private String passwordExpiryCheckedAt;

    /** Günlük sayacın İstanbul günü (yyyy-MM-dd). */
    @Column(name = "runs_day", length = 10, updatable = false)
    private String runsDay;

    @Column(name = "runs_today", updatable = false)
    private Integer runsToday;

    /** Parola son kullanma bildirimi talebi: hangi bitiş anı, hangi eşik (14 / 3 / 1), durum, talep anı. */
    @Column(name = "pw_notice_expires_at", length = 30, updatable = false)
    private String pwNoticeExpiresAt;

    @Column(name = "pw_notice_threshold", updatable = false)
    private Integer pwNoticeThreshold;

    /** SENDING | SENT | PARTIAL | SKIPPED | FAILED | UNKNOWN. */
    @Column(name = "pw_notice_state", length = 12, updatable = false)
    private String pwNoticeState;

    @Column(name = "pw_notice_at", length = 30, updatable = false)
    private String pwNoticeAt;

    @Column(name = "created_at", length = 30)
    private String createdAt;

    @Column(name = "created_by", length = 100)
    private String createdBy;

    @Column(name = "created_by_name")
    private String createdByName;

    @Column(name = "updated_at", length = 30)
    private String updatedAt;

    @Column(name = "updated_by", length = 100)
    private String updatedBy;

    @Column(name = "updated_by_name")
    private String updatedByName;
}
