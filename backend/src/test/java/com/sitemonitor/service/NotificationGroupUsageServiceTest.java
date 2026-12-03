package com.sitemonitor.service;

import com.sitemonitor.model.*;
import com.sitemonitor.repository.*;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.*;

/**
 * Grubun NEREDE kullanıldığı ve referansların TOPLU TAŞINMASI.
 *
 * <p>Bu servis silme kapısını besliyor: yanlış sayarsa ya kullanımdaki grup silinir (alarm
 * yönlendirmesi kullanıcı görmeden değişir) ya da kullanılmayan grup asla silinemez.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class NotificationGroupUsageServiceTest {

    private static final long GROUP = 7L;

    @Mock DnsMonitorRepository dnsRepo;
    @Mock DomainMonitorRepository domainRepo;
    @Mock HttpMonitorRepository httpRepo;
    @Mock KeywordMonitorRepository keywordRepo;
    @Mock PageMonitorRepository pageRepo;
    @Mock PageSpeedMonitorRepository pageSpeedRepo;
    @Mock PingMonitorRepository pingRepo;
    @Mock PortMonitorRepository portRepo;
    @Mock ScriptedMonitorRepository scriptedRepo;
    @Mock CertificateInventoryRepository inventoryRepo;

    @InjectMocks NotificationGroupUsageService service;

    private static PingMonitor ping(long id, String name) {
        PingMonitor m = new PingMonitor();
        m.setId(id); m.setName(name); m.setNotificationGroupId(GROUP);
        return m;
    }

    private static HttpMonitor http(long id, String name) {
        HttpMonitor m = new HttpMonitor();
        m.setId(id); m.setName(name); m.setNotificationGroupId(GROUP);
        return m;
    }

    private static CertificateInventory inv(long id, String domain) {
        CertificateInventory i = new CertificateInventory();
        i.setId(id); i.setDomain(domain); i.setNotificationGroupId(GROUP);
        return i;
    }

    @Test
    @DisplayName("2026-09-27: SİLİNMİŞ standalone Port/DNS izleme 'kullanım' sayılmaz — görünmeyen izleme grup silmeyi kilitlemez")
    void usage_ignoresDeletedPortAndDns() {
        com.sitemonitor.model.PortMonitor livePort = new com.sitemonitor.model.PortMonitor();
        livePort.setId(11L); livePort.setName("canlı"); livePort.setNotificationGroupId(GROUP);
        com.sitemonitor.model.PortMonitor deletedPort = new com.sitemonitor.model.PortMonitor();
        deletedPort.setId(12L); deletedPort.setName("silinmiş"); deletedPort.setNotificationGroupId(GROUP);
        deletedPort.setDeletedAt("2026-09-01T00:00:00");
        com.sitemonitor.model.DnsMonitor deletedDns = new com.sitemonitor.model.DnsMonitor();
        deletedDns.setId(13L); deletedDns.setName("silinmiş dns"); deletedDns.setNotificationGroupId(GROUP);
        deletedDns.setDeletedAt("2026-09-01T00:00:00");
        when(portRepo.findByNotificationGroupId(GROUP)).thenReturn(List.of(livePort, deletedPort));
        when(dnsRepo.findByNotificationGroupId(GROUP)).thenReturn(List.of(deletedDns));

        var u = service.usage(GROUP);

        assertThat(u.total()).isEqualTo(1);
        assertThat(u.byType()).containsOnlyKeys("port");
        assertThat(u.items()).extracting(NotificationGroupUsageService.Ref::id).containsExactly(11L);
    }

    @Test
    @DisplayName("Hiç referans yoksa kullanımda DEĞİL — grup silinebilir")
    void usage_none_isNotInUse() {
        var u = service.usage(GROUP);

        assertThat(u.inUse()).isFalse();
        assertThat(u.total()).isZero();
        assertThat(u.byType()).isEmpty();
    }

    @Test
    @DisplayName("Referanslar tür bazında sayılır; envanterde AD olarak domain gösterilir")
    void usage_countsByTypeAndNamesInventoryByDomain() {
        when(httpRepo.findByNotificationGroupId(GROUP)).thenReturn(List.of(http(1L, "Ödeme API")));
        when(pingRepo.findByNotificationGroupId(GROUP)).thenReturn(List.of(ping(2L, "GW"), ping(3L, "GW2")));
        when(inventoryRepo.findByNotificationGroupId(GROUP)).thenReturn(List.of(inv(4L, "a.example.com")));

        var u = service.usage(GROUP);

        assertThat(u.inUse()).isTrue();
        assertThat(u.total()).isEqualTo(4);
        assertThat(u.byType()).containsExactly(
                java.util.Map.entry("http", 1),
                java.util.Map.entry("ping", 2),
                java.util.Map.entry("inventory", 1));
        assertThat(u.items()).extracting("name")
                .containsExactly("Ödeme API", "GW", "GW2", "a.example.com");
    }

    @Test
    @DisplayName("Örnek listesi tavana takılır ama TOPLAM gerçeği söyler")
    void usage_capsItemsButNotTotal() {
        List<PingMonitor> many = new ArrayList<>();
        for (int i = 0; i < NotificationGroupUsageService.MAX_ITEMS + 20; i++) many.add(ping(i, "m" + i));
        when(pingRepo.findByNotificationGroupId(GROUP)).thenReturn(many);

        var u = service.usage(GROUP);

        // Ekrana 500 satır basmak ne okunur ne gerekli; sayaç yanıltmamalı.
        assertThat(u.items()).hasSize(NotificationGroupUsageService.MAX_ITEMS);
        assertThat(u.total()).isEqualTo(NotificationGroupUsageService.MAX_ITEMS + 20);
    }

    @Test
    @DisplayName("groupId null ise depoya HİÇ gidilmez")
    void usage_nullId_doesNotQuery() {
        var u = service.usage(null);

        assertThat(u.inUse()).isFalse();
        verifyNoInteractions(httpRepo, pingRepo, inventoryRepo);
    }

    @Test
    @DisplayName("Taşıma: TÜM türlerdeki referanslar hedefe yazılır ve sayılar döner")
    void reassign_movesEveryType() {
        when(httpRepo.findByNotificationGroupId(GROUP)).thenReturn(List.of(http(1L, "a")));
        when(pingRepo.findByNotificationGroupId(GROUP)).thenReturn(List.of(ping(2L, "b"), ping(3L, "c")));
        when(inventoryRepo.findByNotificationGroupId(GROUP)).thenReturn(List.of(inv(4L, "d.example.com")));

        var moved = service.reassign(GROUP, 99L);

        assertThat(moved).containsExactly(
                java.util.Map.entry("http", 1),
                java.util.Map.entry("ping", 2),
                java.util.Map.entry("inventory", 1));
        verify(httpRepo).saveAll(argThat(rows -> rows.iterator().next().getNotificationGroupId() == 99L));
        verify(pingRepo).saveAll(any());
        verify(inventoryRepo).saveAll(any());
    }

    @Test
    @DisplayName("Taşıma hedefi null: grup seçimi KALDIRILIR (takım varsayılanına düşer)")
    void reassign_toNull_clearsSelection() {
        when(pingRepo.findByNotificationGroupId(GROUP)).thenReturn(List.of(ping(2L, "b")));

        service.reassign(GROUP, null);

        verify(pingRepo).saveAll(argThat(rows -> rows.iterator().next().getNotificationGroupId() == null));
    }

    @Test
    @DisplayName("Referansı olmayan tür için depoya YAZMA yapılmaz (boş saveAll gürültüsü yok)")
    void reassign_skipsEmptyTypes() {
        when(pingRepo.findByNotificationGroupId(GROUP)).thenReturn(List.of(ping(2L, "b")));

        var moved = service.reassign(GROUP, 99L);

        assertThat(moved).containsOnlyKeys("ping");
        verify(httpRepo, never()).saveAll(any());
        verify(dnsRepo, never()).saveAll(any());
        verify(inventoryRepo, never()).saveAll(any());
    }

    @Test
    @DisplayName("usageCounts: tür başına GROUP BY sonuçları grup id'de TOPLANIR; haritada olmayan grup = kullanılmıyor (0)")
    void usageCounts_sumsAcrossTypes() {
        // Grup 5: 3 http; grup 7: 2 http + 1 port = 3; grup 9: 4 envanter. Stubsuz tür → Mockito boş liste döner.
        when(httpRepo.countByNotificationGroup()).thenReturn(List.<Object[]>of(new Object[]{5L, 3L}, new Object[]{7L, 2L}));
        when(portRepo.countByNotificationGroup()).thenReturn(List.<Object[]>of(new Object[]{7L, 1L}));
        when(inventoryRepo.countByNotificationGroup()).thenReturn(List.<Object[]>of(new Object[]{9L, 4L}));

        var counts = service.usageCounts();

        assertThat(counts).containsEntry(5L, 3).containsEntry(7L, 3).containsEntry(9L, 4);
        assertThat(counts).doesNotContainKey(1L);   // referansı olmayan grup haritada yok → kullanılmıyor
    }

    @Test
    @DisplayName("Nabız (12. tür, 2026-11-26): kullanım, sayım ve taşıma nabız izlemelerini de kapsar (alan enjeksiyonu; yokken tür atlanır)")
    void heartbeat_usageCountsAndReassign() {
        // Yapıcı enjeksiyonu kullanıldığı için isteğe bağlı alan @InjectMocks ile dolmaz — elle bağla.
        assertThat(service.usage(GROUP).byType()).doesNotContainKey("heartbeat");   // depo yok → tür atlanır
        HeartbeatMonitorRepository hbRepo = mock(HeartbeatMonitorRepository.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "heartbeatRepo", hbRepo);
        HeartbeatMonitor hb = new HeartbeatMonitor();
        hb.setId(21L); hb.setName("Gece yedeği"); hb.setNotificationGroupId(GROUP);
        when(hbRepo.findByNotificationGroupId(GROUP)).thenReturn(List.of(hb));
        when(hbRepo.countByNotificationGroup()).thenReturn(List.<Object[]>of(new Object[]{GROUP, 1L}));

        var u = service.usage(GROUP);
        assertThat(u.byType()).containsEntry("heartbeat", 1);
        assertThat(u.items()).extracting("type", "name").containsExactly(org.assertj.core.groups.Tuple.tuple("heartbeat", "Gece yedeği"));
        assertThat(service.usageCounts()).containsEntry(GROUP, 1);

        var moved = service.reassign(GROUP, 99L);
        assertThat(moved).containsEntry("heartbeat", 1);
        verify(hbRepo).saveAll(argThat(rows -> rows.iterator().next().getNotificationGroupId() == 99L));
    }
}
