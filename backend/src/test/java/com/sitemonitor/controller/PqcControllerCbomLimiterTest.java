package com.sitemonitor.controller;

import com.sitemonitor.service.PermissionService;
import com.sitemonitor.service.crypto.PqcOverviewService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * 2026-12-24 prod kapısı: CBOM dakikalık sınır haritası dolunca bütünüyle temizlenmez — yalnız süresi geçmiş girdiler atılır,
 * hâlâ doluysa yeni kişi 429 (meşgul) alır; canlı sayaçlar (sınıra takılmış kişi dahil) sıfırlanmaz.
 */
@DisplayName("PqcController — CBOM dakikalık sınır haritası")
class PqcControllerCbomLimiterTest {

    private static PqcController controller() {
        return new PqcController(mock(PqcOverviewService.class), mock(PermissionService.class));
    }

    @Test
    @DisplayName("harita doluyken yeni kişi meşgul; sınırdaki kişinin sayacı silinmez")
    void fullMapNeverResetsLiveCounters() {
        PqcController c = controller();
        long t0 = 1_000_000L;
        for (int i = 0; i < PqcController.CBOM_PER_MINUTE; i++) assertThat(c.reserveCbom("u:a", t0)).isNull();
        assertThat(c.reserveCbom("u:a", t0)).isNotNull().satisfies(r -> assertThat(r.busy()).isFalse());
        for (int i = 1; i < PqcController.CBOM_LIMITER_MAX_KEYS; i++) assertThat(c.reserveCbom("u:k" + i, t0)).isNull();
        assertThat(c.cbomLimiterKeys()).isEqualTo(PqcController.CBOM_LIMITER_MAX_KEYS);

        // Yeni kişiler: harita canlı girdilerle dolu → meşgul (sayaçlar temizlenmez)
        for (int i = 0; i < 5; i++) {
            PqcController.CbomRefusal r = c.reserveCbom("u:new" + i, t0 + 1_000L);
            assertThat(r).isNotNull();
            assertThat(r.busy()).isTrue();
            assertThat(r.retrySeconds()).isBetween(1L, 60L);
        }
        assertThat(c.cbomLimiterKeys()).isEqualTo(PqcController.CBOM_LIMITER_MAX_KEYS);
        // Sınırdaki kişi hâlâ sınırda (eski kod haritayı temizleyip dakikasını açıyordu)
        PqcController.CbomRefusal a = c.reserveCbom("u:a", t0 + 2_000L);
        assertThat(a).isNotNull();
        assertThat(a.busy()).isFalse();
        // Var olan kişi yeni hakkını alabilir (harita dolu olsa da)
        assertThat(c.reserveCbom("u:k1", t0 + 2_000L)).isNull();
    }

    @Test
    @DisplayName("süresi geçmiş girdiler budanır; yeni kişi alınır, eski pencereler kendiliğinden açılır")
    void expiredEntriesArePrunedOnly() {
        PqcController c = controller();
        long t0 = 5_000_000L;
        for (int i = 0; i < PqcController.CBOM_LIMITER_MAX_KEYS; i++) assertThat(c.reserveCbom("u:k" + i, t0)).isNull();
        // Biri pencere sonunda tekrar istek atmış: o kişinin girdisi canlı kalır
        assertThat(c.reserveCbom("u:k0", t0 + 59_000L)).isNull();

        assertThat(c.reserveCbom("u:new", t0 + 61_000L)).isNull();
        assertThat(c.cbomLimiterKeys()).isEqualTo(2);     // canlı u:k0 + yeni kişi
        assertThat(c.reserveCbom("u:k0", t0 + 61_000L)).isNull();
    }
}
