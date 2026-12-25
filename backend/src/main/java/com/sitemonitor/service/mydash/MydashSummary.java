package com.sitemonitor.service.mydash;

import java.util.List;

/**
 * Sabah özeti e-postasının içeriği (P-D, 2026-12-25): kişinin seçtiği panonun kutularından türetilen BLOKLAR + seçtiği
 * kayıtlı görünümlerin bağlantıları. Her blok KİŞİNİN KENDİ izin / kapsamıyla doldurulur; bir blok panoda o türden kutu
 * yoksa {@code null}, izin yoksa {@link State#NO_ACCESS}, okunamadıysa {@link State#UNREADABLE} — okunamayan bir sayı
 * asla 0 yazılmaz.
 *
 * @param dashboardName     seçilen panonun adı (null = ana pano, adı verilmemiş)
 * @param dashboardFallback istenen pano yok / takım panosu → ana pano kullanıldı
 * @param otherBoxes        özette karşılığı olmayan kutu sayısı ("N kutu daha")
 * @param viewsMissing      seçilmiş ama artık bulunamayan görünüm sayısı
 */
public record MydashSummary(
        String dashboardName,
        boolean dashboardFallback,
        Block<AlertsData> alerts,
        Block<MonitorsData> monitors,
        Block<CertsData> certs,
        int otherBoxes,
        List<ViewLink> views,
        int viewsMissing) {

    /** Blok durumu; adları kalıcı (testler ve şablon okur). */
    public enum State { OK, NO_ACCESS, UNREADABLE }

    /** Bir blok: durum + (yalnız OK iken) veri. */
    public record Block<T>(State state, T data) {
        public static <T> Block<T> ok(T data) { return new Block<>(State.OK, data); }
        public static <T> Block<T> noAccess() { return new Block<>(State.NO_ACCESS, null); }
        public static <T> Block<T> unreadable() { return new Block<>(State.UNREADABLE, null); }
        public boolean isOk() { return state == State.OK && data != null; }
    }

    /** Açık alarmlar (kişinin alarm okuma kapsamı). */
    public record AlertsData(long total, long critical, long high, long warning, long unacked, List<AlertRow> top) { }

    /** En önemli açık alarmlardan biri (seviye, sonra en yeni). */
    public record AlertRow(String page, String domain, String level, String createdAt, boolean acknowledged) { }

    /**
     * İzleme sağlığı (son 24 saat). {@code successRate} null = ölçüm yok; {@code partial} = bazı türler / alarmlar
     * okunamadı (sayılar eksik olabilir — şablon "kısmi" der, yeşil göstermez).
     */
    public record MonitorsData(long active, long down, long stale, long unknown, Double successRate,
                               List<MonitorRow> problems, boolean partial) { }

    /** Sorunlu (çalışmıyor / gecikmiş) bir izleme. */
    public record MonitorRow(String type, String name, String status, String teamName) { }

    /** Sertifikalar (kişinin izleme görüş kapsamı). */
    public record CertsData(long total, long expired, long expiring7, long expiring30, long errors, List<CertRow> soonest) { }

    /** Bitişi en yakın sertifikalardan biri (≤ 30 gün). */
    public record CertRow(String domain, Integer daysRemaining, String teamName) { }

    /** Kayıtlı görünüm bağlantısı (sayı yok — bağlantıyı açınca liste kişinin yetkisiyle süzülür). */
    public record ViewLink(String list, String name, String url) { }
}
