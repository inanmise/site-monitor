package com.sitemonitor.config;

import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

import java.io.IOException;

/**
 * Herkese açık SSL / TLS / PQC denetleyici SAYFASI ({@code /check}, oturum istemez). SPA kabuğunu ({@code index.html})
 * 200 ile döner; ön yüz {@code main.jsx} bu yolu görüp oturum açmadan {@code PublicTlsCheckPage}'i çizer. Veri uç noktası
 * {@code /api/public/tls-check} ({@code PublicTlsCheckController}). Özellik kapalıyken
 * ({@code site.monitor.public-check.enabled=false}) yol tanınmaz: kabuk 404 ile döner, ön yüz markalı 404'ü çizer
 * (bilinmeyen her yolla aynı — {@link SpaNotFoundAdvice}).
 */
@Controller
public class PublicCheckPageController {

    public static final String PATH = "/check";

    private final SpaNotFoundAdvice shell;

    @Value("${site.monitor.public-check.enabled:true}")
    boolean enabled = true;

    public PublicCheckPageController(SpaNotFoundAdvice shell) {
        this.shell = shell;
    }

    @GetMapping({PATH, PATH + "/"})
    public void page(HttpServletResponse res) throws IOException {
        byte[] html = shell.indexHtml();
        if (html == null) {
            res.sendError(HttpServletResponse.SC_NOT_FOUND);
            return;
        }
        res.setStatus(enabled ? HttpServletResponse.SC_OK : HttpServletResponse.SC_NOT_FOUND);
        res.setHeader("Cache-Control", "no-cache, no-store, must-revalidate");
        res.setContentType("text/html;charset=UTF-8");
        res.setContentLength(html.length);
        res.getOutputStream().write(html);
    }
}
