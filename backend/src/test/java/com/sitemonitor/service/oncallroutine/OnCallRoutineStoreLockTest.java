package com.sitemonitor.service.oncallroutine;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.concurrent.atomic.AtomicInteger;

import static com.sitemonitor.service.oncallroutine.OnCallRoutineTestRig.MON_0900;
import static com.sitemonitor.service.oncallroutine.OnCallRoutineTestRig.TEAM;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Nöbet rutini deposunun kilit kuralları (inceleme 2026-12-24): PostgreSQL'de her {@code FOR UPDATE} ifadesinden önce
 * {@code lock_timeout} konur ve ifadeden sonra önceki değere geri yüklenir (aşılınca 55P03 → 503 LOCK_CONFLICT, sonsuz bekleme
 * yok; işlemin kalanı etkilenmez), H2 / işlemsiz çağrıda hiçbir şey; dar takım kilidi yalnız {@code deleted_at} okur; ifadeler
 * kendi 15 sn sorgu sınırıyla ve kilit hatalarını tanıyan çeviriciyle koşar.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = "spring.jpa.hibernate.ddl-auto=create-drop")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class OnCallRoutineStoreLockTest {

    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager txm;

    OnCallRoutineTestRig rig;
    TransactionTemplate tx;

    /** Kilit sınırının kaç kez konup geri yüklendiğini sayar (H2'de gerçek ifade koşmaz). */
    static final class CountingStore extends OnCallRoutineStore {
        final AtomicInteger applied = new AtomicInteger();
        final AtomicInteger restored = new AtomicInteger();
        final java.util.List<String> restoredValues = new java.util.ArrayList<>();

        CountingStore(JdbcTemplate jdbc) {
            super(jdbc);
        }

        @Override
        String applyLockTimeout() {
            return "prev-" + applied.incrementAndGet();
        }

        @Override
        void restoreLockTimeout(String prev) {
            restored.incrementAndGet();
            restoredValues.add(prev);
        }
    }

    @BeforeEach
    void setUp() {
        rig = new OnCallRoutineTestRig(jdbc, txm);
        rig.clean();
        rig.at(MON_0900);
        rig.saveTemplate(OnCallRoutineTestRig.template());
        tx = new TransactionTemplate(txm);
    }

    @AfterEach
    void tearDown() {
        rig.clean();
    }

    @Test
    @DisplayName("PostgreSQL: her kilit ifadesinden önce sınır konur, sonra o ifadenin okuduğu önceki değer geri yüklenir")
    void lockTimeoutAroundEveryLock() {
        CountingStore s = new CountingStore(jdbc);
        s.postgresForTest(true);
        tx.executeWithoutResult(st -> {
            s.lockTeamState(TEAM);
            s.lockTeam(TEAM);
            s.lockTeamState(TEAM);
        });
        assertThat(s.applied).hasValue(3);
        assertThat(s.restored).hasValue(3);
        assertThat(s.restoredValues).containsExactly("prev-1", "prev-2", "prev-3");
        tx.executeWithoutResult(st -> s.lockItemsById(java.util.List.of()));   // boş liste: ifade yok, sınır yok
        assertThat(s.applied).hasValue(3);
        s.lockTeamState(TEAM);   // işlem dışında: sınır konmaz (set_config(…, true) işlem dışında anlamsız)
        assertThat(s.applied).hasValue(3);
        assertThat(s.restored).hasValue(3);
    }

    @Test
    @DisplayName("PostgreSQL: REQUIRES_NEW iç işlem ve dış işlemin afterCommit'inde açılan işlem de kendi kilit sınırını koyup geri yükler")
    void innerTransactionGetsItsOwnLockTimeout() {
        CountingStore s = new CountingStore(jdbc);
        s.postgresForTest(true);
        TransactionTemplate inner = new TransactionTemplate(txm);
        inner.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tx.executeWithoutResult(st -> {
            s.lockTeamState(TEAM);                                        // dış işlem: 1
            inner.executeWithoutResult(i -> s.lockTeamState(424242L));    // iç işlem kendi bağlantısında: 2
            s.lockTeamState(TEAM);                                        // dış işlemde her kilit yeniden: 3
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    inner.executeWithoutResult(i -> s.lockTeamState(424242L));   // onay sonrası yeni işlem: 4
                }
            });
        });
        assertThat(s.applied).hasValue(4);
        assertThat(s.restored).hasValue(4);
    }

    @Test
    @DisplayName("PostgreSQL değil (H2, türü üst veriden okunur): kilit sınırı hiç konmaz")
    void noLockTimeoutOffPostgres() {
        CountingStore s = new CountingStore(jdbc);
        tx.executeWithoutResult(st -> s.lockTeamState(TEAM));
        assertThat(s.applied).hasValue(0);
        assertThat(s.restored).hasValue(0);
    }

    @Test
    @DisplayName("dar takım kilidi: yalnız silinme durumu; satır yoksa null; deponun sorgu sınırı 15 sn")
    void narrowTeamLock() {
        OnCallRoutineStore s = new OnCallRoutineStore(jdbc);
        OnCallRoutineStore.TeamLock live = tx.execute(st -> s.lockTeamState(TEAM));
        assertThat(live).isNotNull();
        assertThat(live.deleted()).isFalse();
        jdbc.update("UPDATE oncall_routine_teams SET deleted_at = '2026-11-24T10:00:00' WHERE team_id = ?", TEAM);
        OnCallRoutineStore.TeamLock gone = tx.execute(st -> s.lockTeamState(TEAM));
        assertThat(gone.deleted()).isTrue();
        OnCallRoutineStore.TeamLock missing = tx.execute(st -> s.lockTeamState(424242L));
        assertThat(missing).isNull();
        assertThat(s.jdbcForTest().getQueryTimeout()).isEqualTo(OnCallRoutineStore.QUERY_TIMEOUT_SECONDS);
        assertThat(jdbc.getQueryTimeout()).isNotEqualTo(OnCallRoutineStore.QUERY_TIMEOUT_SECONDS);
        // kilit hatalarını tanıyan çevirici deponun KENDİ şablonunda; paylaşılan şablona dokunulmaz
        assertThat(s.jdbcForTest().getExceptionTranslator()).isInstanceOf(OnCallRoutineLockTranslator.class);
        assertThat(jdbc.getExceptionTranslator()).isNotInstanceOf(OnCallRoutineLockTranslator.class);
        assertThat(new OnCallRoutineShareStore(jdbc).jdbcForTest().getExceptionTranslator())
                .isInstanceOf(OnCallRoutineLockTranslator.class);
    }
}
