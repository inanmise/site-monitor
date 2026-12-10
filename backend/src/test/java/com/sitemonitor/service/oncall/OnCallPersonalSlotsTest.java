package com.sitemonitor.service.oncall;

import com.sitemonitor.model.OnCallOverride;
import com.sitemonitor.model.OnCallSchedule;
import com.sitemonitor.repository.AppUserRepository;
import com.sitemonitor.repository.OnCallOverrideRepository;
import com.sitemonitor.repository.OnCallScheduleRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * "Nöbetlerim" zaman çizelgesi (İ3 §12, 2026-12-03): yalnız kişinin KENDİ dilimleri, haftalık bildirimle aynı hesap, 7 günlük
 * hesap dilimlerinin sınırında bölünmeyen dilimler, sürmekte olan dilimin GERÇEK başlangıcı, başka takımdaki yer değiştirme,
 * kapalı çizelge ve Türkiye saati (sabit UTC+3).
 */
class OnCallPersonalSlotsTest {

    OnCallScheduleRepository schedules;
    OnCallOverrideRepository overrides;
    OnCallService svc;
    final List<OnCallSchedule> enabled = new ArrayList<>();
    final List<OnCallOverride> overrideRows = new ArrayList<>();

    /** Pazartesi 2026-12-07 09:00 İstanbul = 06:00Z. */
    static final Instant MON = Instant.parse("2026-12-07T06:00:00Z");

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        schedules = mock(OnCallScheduleRepository.class);
        overrides = mock(OnCallOverrideRepository.class);
        svc = new OnCallService(schedules, overrides, mock(AppUserRepository.class));
        when(schedules.findByEnabledTrue()).thenAnswer(i -> List.copyOf(enabled));
        when(overrides.findByUserIdAndEndsAtGreaterThan(anyLong(), anyString())).thenAnswer(i -> overrideRows.stream()
                .filter(o -> o.getUserId().equals(i.getArgument(0)) && o.getEndsAt().compareTo(i.getArgument(1)) > 0).toList());
        when(overrides.findByTeamIdInAndEndsAtGreaterThan(anyCollection(), anyString())).thenAnswer(i -> overrideRows.stream()
                .filter(o -> ((Collection<Long>) i.getArgument(0)).contains(o.getTeamId())
                        && o.getEndsAt().compareTo(i.getArgument(1)) > 0).toList());
    }

    private void schedule(long team, String rotation, String anchorLocal, String members) {
        OnCallSchedule s = new OnCallSchedule();
        s.setTeamId(team);
        s.setEnabled(true);
        s.setRotation(rotation);
        s.setAnchor(anchorLocal);
        s.setMemberIds(members);
        enabled.add(s);
    }

    private void override(long id, long team, long user, String startZ, String endZ) {
        OnCallOverride o = new OnCallOverride();
        o.setId(id);
        o.setTeamId(team);
        o.setUserId(user);
        o.setStartsAt(startZ);
        o.setEndsAt(endZ);
        overrideRows.add(o);
    }

    @Test
    @DisplayName("haftalık rotasyon: yalnız kişinin dilimleri; hafta, 7 günlük hesap diliminin sınırında BÖLÜNMEZ; saatler İstanbul 09:00")
    void ownSlotsMergedAcrossChunks() {
        schedule(1L, OnCallSchedule.WEEKLY, "2026-12-07T09:00", "10,11");
        // Pencere Cumartesi 00:00Z'de başlar: hesap dilimleri 12-05, 12-12, 12-19 … — 12-07 → 12-14 dilimi bir sınırı keser.
        Instant from = Instant.parse("2026-12-05T00:00:00Z");
        OnCallService.PersonalTimeline tl = svc.personalSlots(10L, from, from.plusSeconds(30L * 86400));
        assertThat(tl.truncated()).isFalse();
        assertThat(tl.slots()).extracting(OnCallService.PersonalSlot::start, OnCallService.PersonalSlot::end)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple(MON, MON.plusSeconds(7L * 86400)),
                        org.assertj.core.groups.Tuple.tuple(MON.plusSeconds(14L * 86400), MON.plusSeconds(21L * 86400)));
        assertThat(tl.slots()).allMatch(s -> s.teamId() == 1L && !s.override() && !s.inProgress());
        // Diğer üyenin (11) dilimi listede yok; 11 kendi dilimini görür.
        assertThat(svc.personalSlots(11L, from, from.plusSeconds(30L * 86400)).slots())
                .extracting(OnCallService.PersonalSlot::start).containsExactly(MON.plusSeconds(7L * 86400), MON.plusSeconds(21L * 86400));
    }

    @Test
    @DisplayName("sürmekte olan dilim: GERÇEK başlangıç (pencere başı değil) + in_progress")
    void runningSlotKeepsRealStart() {
        schedule(1L, OnCallSchedule.WEEKLY, "2026-12-07T09:00", "10,11");
        Instant from = Instant.parse("2026-12-10T00:00:00Z");
        List<OnCallService.PersonalSlot> slots = svc.personalSlots(10L, from, from.plusSeconds(12L * 86400)).slots();
        assertThat(slots).hasSize(2);
        assertThat(slots.get(0).start()).isEqualTo(MON);
        assertThat(slots.get(0).inProgress()).isTrue();
        assertThat(slots.get(1).inProgress()).isFalse();
    }

    @Test
    @DisplayName("başka takımdaki yer değiştirme: üyesi olmadığı ETKİN çizelgenin yer değiştirmesi listelenir; kapalı çizelgeninki listelenmez")
    void overrideInAnotherTeam() {
        schedule(1L, OnCallSchedule.WEEKLY, "2026-12-07T09:00", "10,11");
        schedule(2L, OnCallSchedule.DAILY, "2026-12-01T09:00", "20,21");
        override(7L, 2L, 10L, "2026-12-16T06:00:00", "2026-12-17T06:00:00");
        override(8L, 3L, 10L, "2026-12-18T06:00:00", "2026-12-19T06:00:00");   // takım 3'ün çizelgesi kapalı
        Instant from = Instant.parse("2026-12-14T07:00:00Z");   // 10'un haftası 06:00Z'de bitti
        List<OnCallService.PersonalSlot> slots = svc.personalSlots(10L, from, from.plusSeconds(6L * 86400)).slots();
        assertThat(slots).extracting(OnCallService.PersonalSlot::teamId, OnCallService.PersonalSlot::override,
                        OnCallService.PersonalSlot::start)
                .containsExactly(org.assertj.core.groups.Tuple.tuple(2L, true, Instant.parse("2026-12-16T06:00:00Z")));
    }

    @Test
    @DisplayName("kişinin kendi haftasında BAŞKASININ yer değiştirmesi: dilim ikiye bölünür, aradaki kısım listede yok")
    void someoneElseOverrideSplitsMySlot() {
        schedule(1L, OnCallSchedule.WEEKLY, "2026-12-07T09:00", "10,11");
        override(9L, 1L, 11L, "2026-12-09T06:00:00", "2026-12-10T06:00:00");
        Instant from = Instant.parse("2026-12-07T00:00:00Z");
        List<OnCallService.PersonalSlot> slots = svc.personalSlots(10L, from, from.plusSeconds(8L * 86400)).slots();
        assertThat(slots).extracting(OnCallService.PersonalSlot::start, OnCallService.PersonalSlot::end).containsExactly(
                org.assertj.core.groups.Tuple.tuple(MON, Instant.parse("2026-12-09T06:00:00Z")),
                org.assertj.core.groups.Tuple.tuple(Instant.parse("2026-12-10T06:00:00Z"), MON.plusSeconds(7L * 86400)));
    }

    @Test
    @DisplayName("çizelgesi / yer değiştirmesi olmayan kişi: boş liste, takım yer değiştirmeleri hiç okunmaz; geçersiz aralık boş")
    void nothingForStranger() {
        schedule(1L, OnCallSchedule.WEEKLY, "2026-12-07T09:00", "10,11");
        Instant from = Instant.parse("2026-12-05T00:00:00Z");
        assertThat(svc.personalSlots(77L, from, from.plusSeconds(86400)).slots()).isEmpty();
        // Sabit sorgu sayısı (İ3 bağımsız inceleme #4): etkin çizelgeler + o takımların yer değiştirmeleri, kişi sorgusu yok
        verify(schedules, times(1)).findByEnabledTrue();
        verify(overrides, times(1)).findByTeamIdInAndEndsAtGreaterThan(anyCollection(), anyString());
        verify(overrides, never()).findByUserIdAndEndsAtGreaterThan(anyLong(), anyString());
        assertThat(svc.personalSlots(10L, from, from).slots()).isEmpty();
        assertThat(svc.personalSlots(null, from, from.plusSeconds(10)).slots()).isEmpty();
    }

    @Test
    @DisplayName("pencere sonunda kesilen dilim: bitiş GERÇEK bitiş (pencere sonu değil) — takvim dosyasının DTEND'i doğru")
    void clippedEndIsRealEnd() {
        schedule(1L, OnCallSchedule.WEEKLY, "2026-12-07T09:00", "10,11");
        Instant from = MON.minusSeconds(86400);
        List<OnCallService.PersonalSlot> slots = svc.personalSlots(10L, from, MON.plusSeconds(3L * 86400)).slots();
        assertThat(slots).extracting(OnCallService.PersonalSlot::start, OnCallService.PersonalSlot::end)
                .containsExactly(org.assertj.core.groups.Tuple.tuple(MON, MON.plusSeconds(7L * 86400)));
    }

    @Test
    @DisplayName("başına BAŞKASININ yer değiştirmesi gelmiş dilim sürerken: gerçek başlangıç yer değiştirmenin bitişi; pencere kayınca DEĞİŞMEZ (UID kararlı)")
    void runningStartAfterOtherOverrideIsStable() {
        schedule(1L, OnCallSchedule.WEEKLY, "2026-12-07T09:00", "10,11");
        override(9L, 1L, 11L, "2026-12-07T06:00:00", "2026-12-09T06:00:00");   // pencereden ÖNCE bitti
        Instant realStart = Instant.parse("2026-12-09T06:00:00Z");
        for (Instant from : List.of(Instant.parse("2026-12-09T12:00:00Z"), Instant.parse("2026-12-11T00:00:00Z"))) {
            List<OnCallService.PersonalSlot> slots = svc.personalSlots(10L, from, from.plusSeconds(86400)).slots();
            assertThat(slots).hasSize(1);
            assertThat(slots.get(0).start()).as("pencere %s", from).isEqualTo(realStart);
            assertThat(slots.get(0).end()).isEqualTo(MON.plusSeconds(7L * 86400));
            assertThat(slots.get(0).inProgress()).isTrue();
        }
    }

    @Test
    @DisplayName("bağlam: bir kez okunur, çok kişi için sorgusuz; userAt yer değiştirmeyi önce sayar")
    void contextIsReadOnce() {
        schedule(1L, OnCallSchedule.WEEKLY, "2026-12-07T09:00", "10,11");
        override(5L, 1L, 11L, "2026-12-08T06:00:00", "2026-12-09T06:00:00");
        Instant from = Instant.parse("2026-12-05T00:00:00Z");
        OnCallService.PersonalContext ctx = svc.personalContext(from);
        for (long u = 10; u < 40; u++) svc.personalSlots(ctx, u, from, from.plusSeconds(10L * 86400));
        verify(schedules, times(1)).findByEnabledTrue();
        verify(overrides, times(1)).findByTeamIdInAndEndsAtGreaterThan(anyCollection(), anyString());
        assertThat(ctx.userAt(1L, Instant.parse("2026-12-08T12:00:00Z"))).isEqualTo(11L);
        assertThat(ctx.userAt(1L, Instant.parse("2026-12-10T12:00:00Z"))).isEqualTo(10L);
        assertThat(ctx.userAt(99L, Instant.parse("2026-12-10T12:00:00Z"))).isNull();
    }
}
