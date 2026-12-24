package com.sitemonitor.service;

import com.sitemonitor.model.AuditLog;
import com.sitemonitor.repository.AuditLogRepository;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.lenient;

/**
 * Kullanıcı etkinliği testleri (2026-12-24 perf): zaman çizelgesi artık yalnız bu kişinin satırlarını
 * ({@code findLoginEventsForActorSince}) ve sayım sorgularını okur; login serisi satır yerine gruplanmış sayıları
 * ({@code countLoginOutcomesBy*Between}). Mevcut testlerin {@code findLoginEventsSince} / {@code findLoginEventsBetween}
 * fikstürleri aynen geçerli kalsın diye yeni sorguların cevapları o fikstürün o anki cevabından, gerçek sorgunun
 * kuralıyla türetilir (harf duyarsız aktör, en yeni önce + id, sınır; null IP sayılmaz; UTC saat / dakika anahtarı).
 */
public final class AuditLoginStubs {

    private AuditLoginStubs() { }

    public static void mirrorLoginWindow(AuditLogRepository repo) {
        lenient().when(repo.findLoginEventsForActorSince(any(), any(), any(), anyInt())).thenAnswer(i -> {
            List<AuditLog> mine = ofActor(repo.findLoginEventsSince(i.getArgument(0), i.getArgument(1)), i.getArgument(2));
            mine.sort(NEWEST_FIRST);
            int limit = i.getArgument(3);
            return new ArrayList<>(mine.subList(0, Math.min(limit, mine.size())));
        });
        lenient().when(repo.countLoginOutcomesForActorSince(any(), any(), any())).thenAnswer(i -> {
            Map<String, Long> byOutcome = new LinkedHashMap<>();
            for (AuditLog a : ofActor(repo.findLoginEventsSince(i.getArgument(0), i.getArgument(1)), i.getArgument(2))) {
                byOutcome.merge(String.valueOf(a.getOutcome()), 1L, Long::sum);
            }
            List<Object[]> out = new ArrayList<>();
            byOutcome.forEach((o, n) -> out.add(new Object[] { "null".equals(o) ? null : o, n }));
            return out;
        });
        lenient().when(repo.countDistinctIpsForActorSince(any(), any(), any())).thenAnswer(i ->
                ofActor(repo.findLoginEventsSince(i.getArgument(0), i.getArgument(1)), i.getArgument(2)).stream()
                        .map(AuditLog::getIpAddress).filter(Objects::nonNull).distinct().count());
        lenient().when(repo.countLoginOutcomesByHourBetween(any(), any(), any())).thenAnswer(i ->
                grouped(repo.findLoginEventsBetween(i.getArgument(0), i.getArgument(1), i.getArgument(2)), 13));
        lenient().when(repo.countLoginOutcomesByMinuteBetween(any(), any(), any())).thenAnswer(i ->
                grouped(repo.findLoginEventsBetween(i.getArgument(0), i.getArgument(1), i.getArgument(2)), 16));
    }

    /** {@code findLoginEventsForActorSince} sırası: en yeni önce, eşit zamanda büyük id önce. */
    public static final Comparator<AuditLog> NEWEST_FIRST = Comparator
            .comparing((AuditLog a) -> a.getEventTime() == null ? "" : a.getEventTime()).reversed()
            .thenComparing((AuditLog a) -> a.getId() == null ? Long.MIN_VALUE : a.getId(), Comparator.reverseOrder());

    private static List<AuditLog> ofActor(List<AuditLog> window, String actor) {
        List<AuditLog> out = new ArrayList<>();
        if (window == null || actor == null) return out;
        for (AuditLog a : window) {
            if (a.getActor() != null && a.getActor().toLowerCase(Locale.ROOT).equals(actor)) out.add(a);
        }
        return out;
    }

    /** {@code [SUBSTRING(eventTime, 1, len), outcome, count]} — gerçek sorgu gibi. */
    static List<Object[]> grouped(List<AuditLog> window, int len) {
        Map<List<Object>, Long> counts = new LinkedHashMap<>();
        if (window != null) {
            for (AuditLog a : window) {
                String t = a.getEventTime();
                if (t == null) continue;
                String key = t.length() > len ? t.substring(0, len) : t;
                List<Object> k = new ArrayList<>();
                k.add(key);
                k.add(a.getOutcome());
                counts.merge(k, 1L, Long::sum);
            }
        }
        List<Object[]> out = new ArrayList<>();
        counts.forEach((k, n) -> out.add(new Object[] { k.get(0), k.get(1), n }));
        return out;
    }
}
