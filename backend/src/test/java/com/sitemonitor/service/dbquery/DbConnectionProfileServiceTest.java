package com.sitemonitor.service.dbquery;

import com.sitemonitor.controller.DbQueryApiException;
import com.sitemonitor.model.DbConnectionProfile;
import com.sitemonitor.repository.DbConnectionProfileRepository;
import com.sitemonitor.repository.DbQueryMonitorRepository;
import com.sitemonitor.repository.TeamRepository;
import com.sitemonitor.service.SecretCipher;
import com.sitemonitor.service.SsrfGuard;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import javax.sql.DataSource;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

/**
 * Kayıtlı veritabanı bağlantısı servisi GERÇEK H2 + gerçek işlem üstünde (inceleme 2026-10-31):
 * <ul>
 *   <li><b>D4</b> — düzenleme okunduğu andaki varlığı kaydederken sağlık kolonlarını ve {@code password_enc}'i EZMEZ: araya giren
 *       bir izleme çalıştırmasının sağlık izi ({@code recordUseOk} / {@code recordTest}) ve anahtar döndürmenin yeniden
 *       şifrelediği parola korunur. Araya girme, servisin okumasından SONRA çağrılan {@code findByProfileId} sahtesinde aynı
 *       işlem içinde gerçek SQL ile yapılır (başka pod / iş parçacığı yazımının eşi).</li>
 *   <li><b>D3</b> — bağlantı başka takıma taşınınca kayıtlı parola yeniden istenir.</li>
 * </ul>
 * {@code NOT_SUPPORTED}: test işlemi servisin kendi işlemini ve kaydın gerçek yazımını gizlerdi.
 */
@DataJpaTest
@Import(DbConnectionProfileService.class)
@TestPropertySource(properties = "spring.jpa.hibernate.ddl-auto=create-drop")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class DbConnectionProfileServiceTest {

    @Autowired DbConnectionProfileService service;
    @Autowired DbConnectionProfileRepository repo;
    @Autowired DataSource dataSource;
    @MockitoBean DbQueryMonitorRepository monitorRepo;
    @MockitoBean TeamRepository teamRepo;
    @MockitoBean SecretCipher cipher;
    @MockitoBean SsrfGuard ssrf;

    JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(dataSource);
        repo.deleteAll();
        when(teamRepo.existsById(anyLong())).thenReturn(true);
        when(cipher.encrypt(anyString())).thenAnswer(i -> "enc:v1:YENI-" + i.getArgument(0));
    }

    @AfterEach
    void tearDown() {
        repo.deleteAll();
    }

    private static MockHttpSession admin() {
        MockHttpSession s = new MockHttpSession();
        s.setAttribute("authenticated", Boolean.TRUE);
        s.setAttribute("username", "admin");
        s.setAttribute("systemRole", "ADMIN");
        return s;
    }

    private DbConnectionProfile saved(long team, String password) {
        DbConnectionProfile p = new DbConnectionProfile();
        p.setTeamId(team); p.setName("Sipariş DB " + team); p.setDbType("POSTGRESQL");
        p.setHost("db-orders.internal"); p.setPort(5432); p.setDatabaseName("orders"); p.setUsername("ro_monitor");
        p.setSslMode("prefer"); p.setConnectTimeoutMs(10_000);
        p.setPasswordEnc(password);
        return repo.save(p);
    }

    private Map<String, Object> row(long id) {
        return jdbc.queryForMap("SELECT description, password_enc, last_ok_at, last_used_at, last_duration_ms, last_test_at, "
                + "last_test_ok, team_id FROM db_connection_profiles WHERE id = ?", id);
    }

    @Test
    @DisplayName("2026-11-15 kapı: bağlantı başarı yüzdesi hata varken ASLA 100 (2 000 koşumda 1 hata → 99,9)")
    void successPctNeverHundredWithFailure() {
        org.assertj.core.api.Assertions.assertThat(DbConnectionProfileService.successPct(2000, 1)).isEqualTo(99.9);
        org.assertj.core.api.Assertions.assertThat(DbConnectionProfileService.successPct(2000, 0)).isEqualTo(100.0);
        org.assertj.core.api.Assertions.assertThat(DbConnectionProfileService.successPct(10, 5)).isEqualTo(50.0);
    }

    @Test
    @DisplayName("D4: düzenleme sırasında araya giren sağlık yazımı ve yeniden şifreleme EZİLMEZ; yalnız değişen kolon (açıklama) yazılır")
    void concurrentHealthAndReencryptionSurviveEdit() {
        DbConnectionProfile p = saved(1L, "enc:v1:ESKI-ANAHTAR");
        long id = p.getId();
        // Servis kaydı okuduktan SONRA (aynı işlemde) başka pod'un yazımları: izleme çalıştırması + bağlantı denemesi + anahtar döndürme
        when(monitorRepo.findByProfileId(id)).thenAnswer(i -> {
            jdbc.update("UPDATE db_connection_profiles SET last_used_at = ?, last_ok_at = ?, last_duration_ms = ? WHERE id = ?",
                    "2026-10-31T10:00:00", "2026-10-31T10:00:00", 42, id);
            jdbc.update("UPDATE db_connection_profiles SET last_test_at = ?, last_test_ok = ? WHERE id = ?",
                    "2026-10-31T10:00:01", true, id);
            jdbc.update("UPDATE db_connection_profiles SET password_enc = ? WHERE id = ? AND password_enc = ?",
                    "enc:v1:YENI-ANAHTARLA-SIFRELI", id, "enc:v1:ESKI-ANAHTAR");
            return List.of();
        });
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("description", "Salt okunur izleme hesabı");
        service.update(id, body, admin(), "admin", "Yönetici");

        Map<String, Object> r = row(id);
        assertThat(r.get("DESCRIPTION")).isEqualTo("Salt okunur izleme hesabı");
        assertThat(r.get("PASSWORD_ENC")).as("yeniden şifrelenmiş parola eski metinle ezilmez").isEqualTo("enc:v1:YENI-ANAHTARLA-SIFRELI");
        assertThat(r.get("LAST_OK_AT")).as("izleme çalıştırmasının sağlık izi ezilmez").isEqualTo("2026-10-31T10:00:00");
        assertThat(r.get("LAST_USED_AT")).isEqualTo("2026-10-31T10:00:00");
        assertThat(((Number) r.get("LAST_DURATION_MS")).intValue()).isEqualTo(42);
        assertThat(r.get("LAST_TEST_AT")).isEqualTo("2026-10-31T10:00:01");
        assertThat(r.get("LAST_TEST_OK")).isEqualTo(Boolean.TRUE);
    }

    @Test
    void okUseThrottleRuleInSql() {
        // perf 2026-11-17 + inceleme: seyreltme kuralı SQL'de — 30 sn içinde ikinci başarı yazılmaz; araya (HERHANGİ bir pod'dan)
        // hata ya da bağlantı denemesi girdiyse sonraki başarı hemen yazılır (durum "failing"de takılı kalmaz); 30 sn sonra yine.
        DbConnectionProfile p = saved(1L, "enc:v1:X");
        Long id = p.getId();
        assertThat(repo.recordUseOkIfStale(id, "2026-11-17T10:00:00", 5, "2026-11-17T09:59:30")).isEqualTo(1);   // ilk
        assertThat(repo.recordUseOkIfStale(id, "2026-11-17T10:00:05", 6, "2026-11-17T09:59:35")).isZero();       // 5 sn sonra
        assertThat(row(id).get("LAST_OK_AT")).isEqualTo("2026-11-17T10:00:00");

        repo.recordUseError(id, "2026-11-17T10:00:06", 9, "connection refused");    // öteki pod'un elle denemesi düştü
        assertThat(DbConnectionProfileService.healthState(repo.findById(id).orElseThrow(), true)).isEqualTo("failing");
        assertThat(repo.recordUseOkIfStale(id, "2026-11-17T10:00:07", 7, "2026-11-17T09:59:37")).isEqualTo(1);   // hemen
        assertThat(DbConnectionProfileService.healthState(repo.findById(id).orElseThrow(), true)).isEqualTo("ok");

        repo.recordTest(id, "2026-11-17T10:00:08", false, 900, "reddedildi", null);   // başarısız deneme
        assertThat(repo.recordUseOkIfStale(id, "2026-11-17T10:00:09", 8, "2026-11-17T09:59:39")).isEqualTo(1);   // hemen
        assertThat(DbConnectionProfileService.healthState(repo.findById(id).orElseThrow(), true)).isEqualTo("ok");
        assertThat(repo.recordUseOkIfStale(id, "2026-11-17T10:00:10", 8, "2026-11-17T09:59:40")).isZero();       // yeniden seyrek

        assertThat(repo.recordUseOkIfStale(id, "2026-11-17T10:00:40", 4, "2026-11-17T10:00:10")).isEqualTo(1);   // 31 sn sonra
        assertThat(row(id).get("LAST_DURATION_MS")).isEqualTo(4);

        // ileri tarihli damga (saat kayması) beklemeye takılmaz
        jdbc.update("UPDATE db_connection_profiles SET last_ok_at = ? WHERE id = ?", "2026-11-17T11:00:00", id);
        assertThat(repo.recordUseOkIfStale(id, "2026-11-17T10:00:41", 3, "2026-11-17T10:00:11")).isEqualTo(1);
        assertThat(row(id).get("LAST_OK_AT")).isEqualTo("2026-11-17T10:00:41");
    }

    @Test
    @DisplayName("D4: bayat (ayrık) varlığın kaydı da sağlık kolonlarını / parolayı yazmaz (varlık eşlemesi: updatable = false)")
    void staleEntitySaveNeverWritesHealthOrPassword() {
        DbConnectionProfile p = saved(1L, "enc:v1:ESKI");
        DbConnectionProfile stale = repo.findById(p.getId()).orElseThrow();
        repo.recordUseOk(p.getId(), "2026-10-31T11:00:00", 7);
        repo.recordTest(p.getId(), "2026-10-31T11:00:02", false, 900, "Bağlantı reddedildi", null);
        jdbc.update("UPDATE db_connection_profiles SET password_enc = ? WHERE id = ?", "enc:v1:DONDURULMUS", p.getId());
        stale.setDescription("bayat kayıt");
        repo.save(stale);

        Map<String, Object> r = row(p.getId());
        assertThat(r.get("DESCRIPTION")).isEqualTo("bayat kayıt");
        assertThat(r.get("PASSWORD_ENC")).isEqualTo("enc:v1:DONDURULMUS");
        assertThat(r.get("LAST_OK_AT")).isEqualTo("2026-10-31T11:00:00");
        assertThat(r.get("LAST_TEST_AT")).isEqualTo("2026-10-31T11:00:02");
        assertThat(r.get("LAST_TEST_OK")).isEqualTo(Boolean.FALSE);
    }

    @Test
    @DisplayName("D4: parola GERÇEKTEN değişince hedefli yazımla kaydedilir; temizleme NULL yazar; boş parola mevcut değeri korur")
    void passwordChangeIsWrittenTargeted() {
        DbConnectionProfile p = saved(1L, "enc:v1:ESKI");
        long id = p.getId();
        when(monitorRepo.findByProfileId(id)).thenReturn(List.of());

        Map<String, Object> keep = new LinkedHashMap<>();
        keep.put("description", "değişti");
        keep.put("password", "");
        service.update(id, keep, admin(), "admin", "Yönetici");
        assertThat(row(id).get("PASSWORD_ENC")).isEqualTo("enc:v1:ESKI");

        Map<String, Object> change = new LinkedHashMap<>();
        change.put("password", "s3cret");
        DbConnectionProfileService.Updated u = service.update(id, change, admin(), "admin", "Yönetici");
        assertThat(row(id).get("PASSWORD_ENC")).isEqualTo("enc:v1:YENI-s3cret");
        assertThat(u.saved().getPasswordEnc()).as("yanıt password_set doğru olsun").isEqualTo("enc:v1:YENI-s3cret");

        Map<String, Object> clear = new LinkedHashMap<>();
        clear.put("password_clear", true);
        service.update(id, clear, admin(), "admin", "Yönetici");
        assertThat(row(id).get("PASSWORD_ENC")).isNull();
    }

    @Test
    @DisplayName("D3: kullanılmayan bağlantı başka takıma taşınırken kayıtlı parola yeniden istenir (400 password); yeni parolayla taşınır")
    void teamMoveRequiresPasswordAgain() {
        DbConnectionProfile p = saved(1L, "enc:v1:A-TAKIMININ-PAROLASI");
        long id = p.getId();
        when(monitorRepo.findByProfileId(id)).thenReturn(List.of());

        Map<String, Object> move = new LinkedHashMap<>();
        move.put("team_id", 2L);
        assertThatThrownBy(() -> service.update(id, move, admin(), "admin", "Yönetici"))
                .isInstanceOfSatisfying(DbQueryApiException.class, e -> {
                    assertThat(e.status()).isEqualTo(400);
                    assertThat(e.fields()).containsKey("password");
                    assertThat(e.getMessage()).contains("başka bir takıma taşınıyor");
                });
        assertThat(((Number) row(id).get("TEAM_ID")).longValue()).as("taşınmadı").isEqualTo(1L);

        move.put("password", "b-takimi");
        service.update(id, move, admin(), "admin", "Yönetici");
        Map<String, Object> r = row(id);
        assertThat(((Number) r.get("TEAM_ID")).longValue()).isEqualTo(2L);
        assertThat(r.get("PASSWORD_ENC")).isEqualTo("enc:v1:YENI-b-takimi");

        // Parolasız bağlantı taşınırken kural tetiklenmez; parola siliniyorsa da (kayıtlı parola gitmez)
        DbConnectionProfile free = saved(3L, null);
        when(monitorRepo.findByProfileId(free.getId())).thenReturn(List.of());
        Map<String, Object> m2 = new LinkedHashMap<>();
        m2.put("team_id", 4L);
        service.update(free.getId(), m2, admin(), "admin", "Yönetici");
        assertThat(((Number) row(free.getId()).get("TEAM_ID")).longValue()).isEqualTo(4L);

        DbConnectionProfile withPw = saved(5L, "enc:v1:X");
        when(monitorRepo.findByProfileId(eq(withPw.getId()))).thenReturn(List.of());
        Map<String, Object> m3 = new LinkedHashMap<>();
        m3.put("team_id", 6L);
        m3.put("password_clear", true);
        service.update(withPw.getId(), m3, admin(), "admin", "Yönetici");
        assertThat(row(withPw.getId()).get("PASSWORD_ENC")).isNull();
        assertThat(((Number) row(withPw.getId()).get("TEAM_ID")).longValue()).isEqualTo(6L);
    }

    // ── r177 ────────────────────────────────────────────────────────────────

    private Map<String, Object> createBody(String type, String name) {
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("team_id", 1);
        b.put("name", name);
        b.put("db_type", type);
        b.put("host", "db1.sirket.local");
        b.put("database_name", "ORCL".equals(name) ? "ORCLPDB1" : "app");
        b.put("username", "ro");
        b.put("password", "pw");
        return b;
    }

    @Test
    @DisplayName("r177: yeni PostgreSQL bağlantısı 'require' (şifresiz düşmez); Oracle TCPS portu 2484; TCPS yalnız Oracle'da; güvenlik uyarıları")
    void r177_createDefaultsAndSecurityWarnings() {
        DbConnectionProfile pg = service.create(createBody("POSTGRESQL", "PG yeni"), admin(), "admin", "Yönetici");
        assertThat(pg.getSslMode()).isEqualTo("require");
        assertThat(pg.getOracleTcps()).isNull();
        assertThat(DbConnectionProfileService.securityWarnings(pg)).containsExactly(DbConnectionProfileService.SEC_SSL_NOT_VERIFIED);

        Map<String, Object> ob = createBody("ORACLE", "ORCL");
        ob.put("oracle_tcps", true);
        DbConnectionProfile ora = service.create(ob, admin(), "admin", "Yönetici");
        assertThat(ora.getOracleTcps()).isTrue();
        assertThat(ora.getPort()).isEqualTo(2484);
        assertThat(DbConnectionProfileService.toApi(ora, "T", true, List.of(), List.of()).get("oracle_tcps")).isEqualTo(true);

        Map<String, Object> mb = createBody("MSSQL", "MS yeni");
        mb.put("oracle_tcps", true);   // MSSQL'de anlamsız — saklanmaz
        DbConnectionProfile ms = service.create(mb, admin(), "admin", "Yönetici");
        assertThat(ms.getOracleTcps()).isNull();
        assertThat(DbConnectionProfileService.toApi(ms, "T", true, List.of(), List.of()).get("oracle_tcps")).isNull();

        // var olan "prefer" kaydı korunur ama uyarılır; eski boş değer = prefer
        DbConnectionProfile old = saved(1L, "enc:v1:x");
        assertThat(old.getSslMode()).isEqualTo("prefer");
        assertThat(DbConnectionProfileService.securityWarnings(old)).containsExactly(DbConnectionProfileService.SEC_SSL_PREFER);
        old.setSslMode(null);
        assertThat(DbConnectionProfileService.securityWarnings(old)).containsExactly(DbConnectionProfileService.SEC_SSL_PREFER);
        old.setSslMode("disable");
        assertThat(DbConnectionProfileService.securityWarnings(old)).containsExactly(DbConnectionProfileService.SEC_SSL_DISABLED);
        old.setSslMode("verify-full");
        assertThat(DbConnectionProfileService.securityWarnings(old)).isEmpty();
        ms.setMssqlEncrypt(false);
        assertThat(DbConnectionProfileService.securityWarnings(ms)).containsExactly(DbConnectionProfileService.SEC_MSSQL_UNENCRYPTED);
        ms.setMssqlEncrypt(true);
        ms.setMssqlTrustServerCertificate(true);
        assertThat(DbConnectionProfileService.securityWarnings(ms)).containsExactly(DbConnectionProfileService.SEC_MSSQL_TRUST_SERVER_CERT);
        assertThat(DbConnectionProfileService.SECURITY_WARNING_CODES).hasSize(5);
    }

    @Test
    @DisplayName("r177: hesap yetki özeti sağlıkta; hesap / sunucu / parola değişince eski özet silinir, ad değişince kalır")
    void r177_privilegesSummaryFollowsTheAccount() {
        DbConnectionProfile p = saved(1L, "enc:v1:x");
        long id = p.getId();
        String json = DbAccountPrivileges.toJson(new DbAccountPrivileges.Result(true, false,
                List.of(new DbAccountPrivileges.Finding(DbAccountPrivileges.CAN_WRITE_TABLES, "orders"))), "2026-10-31T09:00:00");
        repo.recordPrivileges(id, json);
        DbConnectionProfile fresh = repo.findById(id).orElseThrow();
        @SuppressWarnings("unchecked")
        Map<String, Object> priv = (Map<String, Object>) DbConnectionProfileService.health(fresh, false).get("privileges");
        assertThat(priv).containsEntry("checked", true).containsEntry("read_only", false).containsEntry("checked_at", "2026-10-31T09:00:00");
        assertThat(String.valueOf(priv.get("findings"))).contains("CAN_WRITE_TABLES");

        Map<String, Object> rename = new LinkedHashMap<>();
        rename.put("name", "Yeni ad");
        service.update(id, rename, admin(), "admin", "Yönetici");
        assertThat(jdbc.queryForObject("SELECT last_privileges_json FROM db_connection_profiles WHERE id = ?", String.class, id))
                .isEqualTo(json);
        Map<String, Object> user = new LinkedHashMap<>();
        user.put("username", "baska_hesap");
        user.put("password", "yeni");
        service.update(id, user, admin(), "admin", "Yönetici");
        assertThat(jdbc.queryForObject("SELECT last_privileges_json FROM db_connection_profiles WHERE id = ?", String.class, id))
                .isNull();
        assertThat(DbConnectionProfileService.health(repo.findById(id).orElseThrow(), false).get("privileges")).isNull();
    }

    // ── V-A: okuma kopyası / HA alanları, günlük sınır, parola süresi + devre görünümü ─────────────────────────────

    private static void assertField(Runnable r, String field) {
        assertThatThrownBy(r::run).isInstanceOfSatisfying(DbQueryApiException.class, e -> {
            assertThat(e.status()).isEqualTo(400);
            assertThat(e.fields()).containsKey(field);
        });
    }

    @Test
    @DisplayName("V-A: ek sunucu / hedef sunucu türü / günlük sınır alan hatası; geçerli değerler biçimlenip saklanır, API'de türüne göre döner")
    void va_haFieldsValidatedAndStored() {
        Map<String, Object> bad = createBody("POSTGRESQL", "PG HA");
        bad.put("extra_hosts", "db2.sirket.local:5432, bozuk host!");
        assertField(() -> service.create(bad, admin(), "admin", "Yönetici"), "extra_hosts");
        Map<String, Object> dup = createBody("POSTGRESQL", "PG HA");
        dup.put("extra_hosts", "db1.sirket.local");   // ana sunucuyla aynı (varsayılan port)
        assertField(() -> service.create(dup, admin(), "admin", "Yönetici"), "extra_hosts");
        Map<String, Object> many = createBody("POSTGRESQL", "PG HA");
        many.put("extra_hosts", "a1.local,a2.local,a3.local,a4.local,a5.local");
        assertField(() -> service.create(many, admin(), "admin", "Yönetici"), "extra_hosts");
        Map<String, Object> tst = createBody("POSTGRESQL", "PG HA");
        tst.put("pg_target_server_type", "master");
        assertField(() -> service.create(tst, admin(), "admin", "Yönetici"), "pg_target_server_type");
        Map<String, Object> lim = createBody("POSTGRESQL", "PG HA");
        lim.put("max_runs_per_day", 0);
        assertField(() -> service.create(lim, admin(), "admin", "Yönetici"), "max_runs_per_day");
        Map<String, Object> blocked = createBody("POSTGRESQL", "PG HA");
        blocked.put("extra_hosts", "metadata.internal");
        org.mockito.Mockito.doThrow(new SsrfGuard.BlockedException("yasak")).when(ssrf).validate("metadata.internal");
        assertField(() -> service.create(blocked, admin(), "admin", "Yönetici"), "extra_hosts");

        Map<String, Object> good = createBody("POSTGRESQL", "PG HA");
        good.put("extra_hosts", " db2.sirket.local:5433 ,db3.sirket.local ");
        good.put("pg_target_server_type", "PREFERSECONDARY");
        good.put("max_runs_per_day", 200);
        DbConnectionProfile pg = service.create(good, admin(), "admin", "Yönetici");
        assertThat(pg.getExtraHosts()).isEqualTo("db2.sirket.local:5433,db3.sirket.local:5432");
        assertThat(pg.getPgTargetServerType()).isEqualTo("preferSecondary");
        assertThat(pg.getMaxRunsPerDay()).isEqualTo(200);
        Map<String, Object> api = DbConnectionProfileService.toApi(pg, "T", true, List.of(), List.of());
        assertThat(api.get("extra_hosts")).isEqualTo("db2.sirket.local:5433,db3.sirket.local:5432");
        assertThat(api.get("mssql_read_only_intent")).isNull();
        assertThat(api.get("max_runs_per_day")).isEqualTo(200);

        Map<String, Object> ms2 = createBody("MSSQL", "MS HA");
        ms2.put("extra_hosts", "db2.sirket.local");   // MSSQL'de ek sunucu yok (dinleyici adı kullanılır) — saklanmaz
        ms2.put("mssql_read_only_intent", false);
        ms2.put("mssql_multi_subnet_failover", true);
        DbConnectionProfile msp = service.create(ms2, admin(), "admin", "Yönetici");
        Map<String, Object> msApi = DbConnectionProfileService.toApi(msp, "T", true, List.of(), List.of());
        assertThat(msApi.get("mssql_read_only_intent")).isEqualTo(false);
        assertThat(msApi.get("mssql_multi_subnet_failover")).isEqualTo(true);
        assertThat(msApi.get("extra_hosts")).isNull();
        assertThat(msp.getExtraHosts()).isNull();
    }

    @Test
    @DisplayName("V-A: HA hedef alanı değişince kayıtlı parola yeniden istenir; günlük sınır değişimi istemez; parola değişince devre kapanır")
    void va_haTargetChangeRequiresPassword_limitDoesNot() {
        DbConnectionProfile p = saved(1L, "enc:v1:ESKI");
        long id = p.getId();
        when(monitorRepo.findByProfileId(id)).thenReturn(List.of());
        DbConnectionGuard guard = org.mockito.Mockito.mock(DbConnectionGuard.class);
        Object target = org.springframework.test.util.AopTestUtils.getTargetObject(service);
        org.springframework.test.util.ReflectionTestUtils.setField(target, "connGuard", guard);
        try {
            Map<String, Object> ha = new LinkedHashMap<>();
            ha.put("extra_hosts", "db-orders-2.internal");
            assertField(() -> service.update(id, ha, admin(), "admin", "Yönetici"), "password");
            Map<String, Object> tst = new LinkedHashMap<>();
            tst.put("pg_target_server_type", "secondary");
            assertField(() -> service.update(id, tst, admin(), "admin", "Yönetici"), "password");

            Map<String, Object> lim = new LinkedHashMap<>();
            lim.put("max_runs_per_day", 50);
            service.update(id, lim, admin(), "admin", "Yönetici");
            assertThat(repo.findById(id).orElseThrow().getMaxRunsPerDay()).isEqualTo(50);
            lim.put("max_runs_per_day", null);   // sınır kaldırılır
            service.update(id, lim, admin(), "admin", "Yönetici");
            assertThat(repo.findById(id).orElseThrow().getMaxRunsPerDay()).isNull();
            org.mockito.Mockito.verify(guard, org.mockito.Mockito.never()).onPasswordChanged(anyLong());

            ha.put("password", "yeni-parola");
            service.update(id, ha, admin(), "admin", "Yönetici");
            assertThat(repo.findById(id).orElseThrow().getExtraHosts()).isEqualTo("db-orders-2.internal:5432");
            org.mockito.Mockito.verify(guard).onPasswordChanged(id);
        } finally {
            org.springframework.test.util.ReflectionTestUtils.setField(target, "connGuard", null);
        }
    }

    @Test
    @DisplayName("V-A: sağlık görünümü — devre, parola süresi (bilinmiyor ≠ süresiz), bugünkü sayı (sınır yokken bilinmez, 0 değil)")
    void va_healthViews() {
        DbConnectionProfile p = saved(1L, "enc:v1:X");
        Map<String, Object> h = DbConnectionProfileService.health(p, true);
        @SuppressWarnings("unchecked") Map<String, Object> br = (Map<String, Object>) h.get("auth_breaker");
        assertThat(br.get("open")).isEqualTo(false);
        @SuppressWarnings("unchecked") Map<String, Object> pe = (Map<String, Object>) h.get("password_expiry");
        assertThat(pe.get("state")).isEqualTo(DbPasswordExpiry.UNKNOWN);
        @SuppressWarnings("unchecked") Map<String, Object> runs = (Map<String, Object>) h.get("runs");
        assertThat(runs.get("today")).as("sınır yokken sayaç yazılmaz → bilinmez").isNull();
        assertThat(runs.get("limit")).isNull();

        java.time.Instant now = java.time.Instant.parse("2026-12-24T09:00:00Z");
        p.setAuthBreakerOpenAt("2026-12-24T08:00:00");
        p.setAuthFailCount(3);
        p.setPasswordExpiryState(DbPasswordExpiry.EXPIRES);
        p.setPasswordExpiresAt("2026-12-27T09:00:00");
        p.setMaxRunsPerDay(10);
        p.setRunsDay("2026-12-24");
        p.setRunsToday(10);
        assertThat(DbConnectionProfileService.authBreaker(p).get("open")).isEqualTo(true);
        assertThat(DbConnectionProfileService.authBreaker(p).get("fail_count")).isEqualTo(3);
        Map<String, Object> exp = DbConnectionProfileService.passwordExpiry(p, now);
        assertThat(exp.get("state")).isEqualTo(DbPasswordExpiry.EXPIRES);
        assertThat(exp.get("days_left")).isEqualTo(3L);
        Map<String, Object> rv = DbConnectionProfileService.runsView(p, now);
        assertThat(rv.get("today")).isEqualTo(10);
        assertThat(rv.get("reached")).isEqualTo(true);
        p.setRunsDay("2026-12-23");   // dünün sayacı bugünü etkilemez
        assertThat(DbConnectionProfileService.runsView(p, now).get("today")).isEqualTo(0);
        assertThat(DbConnectionProfileService.runsView(p, now).get("reached")).isEqualTo(false);
        // inceleme 2026-12-24: sınır kaldırıldı, sayaç BUGÜNÜN olsa da bayat (artık yazılmıyor) → bilinmez, gösterilmez
        p.setRunsDay("2026-12-24");
        p.setRunsToday(7);
        p.setMaxRunsPerDay(null);
        assertThat(DbConnectionProfileService.runsView(p, now).get("today")).isNull();
        assertThat(DbConnectionProfileService.runsView(p, now).get("limit")).isNull();
        assertThat(DbConnectionProfileService.runsView(p, now).get("reached")).isEqualTo(false);
        p.setPasswordExpiryState(DbPasswordExpiry.EXPIRES);
        p.setPasswordExpiresAt("bozuk");
        assertThat(DbConnectionProfileService.passwordExpiry(p, now).get("state")).isEqualTo(DbPasswordExpiry.UNKNOWN);
        p.setPasswordExpiryState(DbPasswordExpiry.NEVER);
        assertThat(DbConnectionProfileService.passwordExpiry(p, now).get("state")).isEqualTo(DbPasswordExpiry.NEVER);
    }
}
