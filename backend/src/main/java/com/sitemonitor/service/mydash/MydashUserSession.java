package com.sitemonitor.service.mydash;

import jakarta.servlet.ServletContext;
import jakarta.servlet.http.HttpSession;

import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Sabah özeti için kişinin KENDİ oturumunun bellekteki kopyası (P-D, 2026-12-25). Girişteki öznitelikler (rol, takım
 * kapsamı, 7/24 operatörlüğü, takım erişim paylaşımı) {@link MydashSessionFactory} tarafından yazılır; özet uçların
 * kullandığı {@code SessionScope} / {@code PermissionService} yardımcılarıyla AYNI kapsamı okur — özet hiçbir yoldan
 * genişlemez. Oturum deposuna yazılmaz, HTTP isteğine bağlanmaz; değerler yalnız JDK türleri.
 */
final class MydashUserSession implements HttpSession {

    private final Map<String, Object> attrs = new LinkedHashMap<>();
    private final long created = System.currentTimeMillis();
    private final String id;

    MydashUserSession(Long userId) {
        this.id = "mydash-mail-" + userId + "-" + created;
    }

    @Override public long getCreationTime() { return created; }
    @Override public String getId() { return id; }
    @Override public long getLastAccessedTime() { return created; }
    @Override public ServletContext getServletContext() { return null; }
    @Override public void setMaxInactiveInterval(int interval) { }
    @Override public int getMaxInactiveInterval() { return 0; }
    @Override public Object getAttribute(String name) { return attrs.get(name); }
    @Override public Enumeration<String> getAttributeNames() { return Collections.enumeration(attrs.keySet()); }
    @Override public void setAttribute(String name, Object value) {
        if (name == null) return;
        if (value == null) attrs.remove(name); else attrs.put(name, value);
    }
    @Override public void removeAttribute(String name) { attrs.remove(name); }
    @Override public void invalidate() { attrs.clear(); }
    @Override public boolean isNew() { return false; }
}
