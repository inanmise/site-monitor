package com.sitemonitor.service.noise;

import jakarta.servlet.ServletContext;
import jakarta.servlet.http.HttpSession;

import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Arka plan işinin TEKİL güncelleme ucunu çağırmak için yapay oturum (İ2 §7, süreli duraklatmanın otomatik devamı). Rol global
 * yönetici ({@code ADMIN}, görüş kapsamı yok) — uç; yetki, değişiklik geçmişi, {@code MONITOR_UPDATE} denetimi ve tür kancalarını
 * (nabız yeniden kurulumu, sorgu planı, k6 anomali nedeni …) kullanıcı devam ettirmiş gibi BİREBİR işletir; aktör
 * {@value #ACTOR}. Yalnız {@link MonitorPausePlanService} kullanır; HTTP isteğine hiçbir yoldan bağlanmaz, oturum deposuna
 * yazılmaz. Değerler yalnız JDK türleri.
 *
 * <p><b>Yetki (inceleme 2026-12-03, ŞÜPHELİ-4):</b> otomatik devam bir İÇ sistem yoludur — yetki matrisinde ADMIN satırının
 * {@code monitoring.crud/edit} izni kapatılsa bile devam etmelidir (plan kuran kullanıcı o anda yetkiliydi). Bu yüzden
 * {@link com.sitemonitor.service.PermissionService#allows} bu oturuma {@link #GRANTS} listesindeki izinleri matristen
 * BAĞIMSIZ verir; başka hiçbir izin verilmez (yalnız devam ucunun kapısı). Yapıcı paket-özeldir: oturumu yalnız bu paket
 * kurar, kullanıcı isteği taklit edemez. Değişiklik geçmişi ve denetim kaydı yine yazılır.
 */
public final class SystemHttpSession implements HttpSession {

    static final String ACTOR = "SiteMonitor";
    /** Matristen bağımsız verilen izinler — yalnız tekil güncelleme uçlarının kapısı. */
    public static final Set<String> GRANTS = Set.of("monitoring.crud:edit", "monitoring.scripted:edit");

    private final Map<String, Object> attrs = new LinkedHashMap<>();
    private final long created = System.currentTimeMillis();

    SystemHttpSession(String displayName) {
        attrs.put("systemRole", "ADMIN");
        attrs.put("username", ACTOR);
        attrs.put("displayName", displayName == null ? ACTOR : displayName);
    }

    @Override public long getCreationTime() { return created; }
    @Override public String getId() { return "system-" + created; }
    @Override public long getLastAccessedTime() { return created; }
    @Override public ServletContext getServletContext() { return null; }
    @Override public void setMaxInactiveInterval(int interval) { }
    @Override public int getMaxInactiveInterval() { return 0; }
    @Override public Object getAttribute(String name) { return attrs.get(name); }
    @Override public Enumeration<String> getAttributeNames() { return Collections.enumeration(attrs.keySet()); }
    @Override public void setAttribute(String name, Object value) { /* yapay oturum: yazım yok sayılır */ }
    @Override public void removeAttribute(String name) { /* yapay oturum */ }
    @Override public void invalidate() { /* yapay oturum */ }
    @Override public boolean isNew() { return false; }

    /** Bu iç oturuma matristen bağımsız verilen izin mi? Yalnız {@link #GRANTS}. */
    public boolean grants(String resourceKey, String action) {
        return resourceKey != null && action != null && GRANTS.contains(resourceKey + ":" + action);
    }
}
