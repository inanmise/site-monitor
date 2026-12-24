package com.sitemonitor.repository;

import jakarta.persistence.QueryHint;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.jpa.repository.QueryHints;

import java.lang.reflect.Method;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 2026-12-24 prod kapısı: nabız süpürmesinin (lider) okumaları sorgu zaman aşımı taşır — kilit beklemesi / yavaş tarama
 * süpürme iş parçacığını sınırsız tutmaz.
 */
@DisplayName("Nabız süpürme sorguları — jakarta.persistence.query.timeout")
class HeartbeatSweepQueryTimeoutTest {

    @Test
    @DisplayName("lastPingAt, existingDedupeKeys ve anchorOf sınırlı zaman aşımı taşır")
    void sweepQueriesCarryTimeout() {
        assertTimeout(HeartbeatEventRepository.class, "lastPingAt");
        assertTimeout(HeartbeatEventRepository.class, "existingDedupeKeys");
        assertTimeout(HeartbeatMonitorRepository.class, "anchorOf");
    }

    private static void assertTimeout(Class<?> repo, String name) {
        Method found = null;
        for (Method m : repo.getMethods()) if (m.getName().equals(name)) found = m;
        assertThat(found).as("%s#%s", repo.getSimpleName(), name).isNotNull();
        QueryHints hints = found.getAnnotation(QueryHints.class);
        assertThat(hints).as("%s#%s zaman aşımı", repo.getSimpleName(), name).isNotNull();
        QueryHint[] values = hints.value();
        assertThat(Arrays.stream(values).anyMatch(h -> "jakarta.persistence.query.timeout".equals(h.name())
                && Integer.parseInt(h.value()) > 0 && Integer.parseInt(h.value()) <= 15_000))
                .as("%s#%s", repo.getSimpleName(), name).isTrue();
    }
}
