package com.sitemonitor.service;

import com.sitemonitor.model.MonitorGuide;
import com.sitemonitor.model.TeamGuide;
import com.sitemonitor.repository.MonitorGuideRepository;
import com.sitemonitor.repository.TeamGuideRepository;
import com.sitemonitor.service.mail.RunbookNote;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Bildirim gönderiminde izlemenin REHBER bloğunu ("Rehber &amp; Notlar" sekmesi, {@code monitor_guide}) bulur
 * (2026-10-01). Gönderim başına TEK sorgu ({@code (monitor_type, target)} tekil indeksi); alıcı başına sorgu yoktur —
 * çağıran ({@code EscalationService}) sonucu o gönderimin bütün e-posta ve webhook alıcılarında yeniden kullanır.
 *
 * <p><b>Alarm → rehber anahtarı</b> ({@link #keyFor}) — {@code MonitorTargetTeams} / ekranın gönderdiği hedefle
 * birebir: HTTP/KEYWORD/PAGE/PAGESPEED = url, PING = host, DNS/DOMAIN = alan adı, SCRIPTED = izleme adı (alarmın
 * {@code domain} alanı bu değerleri taşır, {@code MonitorRefResolver} ile aynı anahtarlama); PORT = "host:port"
 * (alarmın domain'i host'tur, port bağlamdan). Sertifika ailesi (ACCESSIBILITY dahil) rehber taşımaz — sorgu atılmaz.
 *
 * <p>Hiçbir hata bildirimi etkilemez: sorgu düşerse not eklenmez (bildirim bugünkü hâliyle gider).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RunbookNoteService {

    /** Rehber anahtarı: {@code monitor_guide.monitor_type} (büyük harf) + {@code target}. */
    public record GuideKey(String type, String target) { }

    private final MonitorGuideRepository guideRepo;

    /**
     * Takım × aile kılavuzu (İ3 §13, 2026-12-03). Yoksa (el yapımı testler) yalnız izleme rehberi — bugünkü davranış.
     */
    private TeamGuideRepository teamGuideRepo;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setTeamGuideRepo(TeamGuideRepository teamGuideRepo) { this.teamGuideRepo = teamGuideRepo; }

    /** Alarm türü + hedef (+ port için bağlam) → rehber anahtarı; rehber desteklemeyen türde ya da eksik veride null. */
    public static GuideKey keyFor(String alertType, String domain, Map<String, Object> ctx) {
        if (alertType == null || domain == null || domain.isBlank()) return null;
        String type = switch (MonitorRefResolver.family(alertType)) {
            case "http"      -> "HTTP";
            case "keyword"   -> "KEYWORD";
            case "ping"      -> "PING";
            case "dns"       -> "DNS";
            case "domain"    -> "DOMAIN";
            case "page"      -> "PAGE";
            case "pagespeed" -> "PAGESPEED";
            case "dbquery"   -> "DBQUERY";     // hedef = izleme adı (alarm anahtarı, SCRIPTED gibi)
            case "heartbeat" -> "HEARTBEAT";   // nabız (12. tür): hedef = izleme adı (alarm anahtarı)
            case "scripted"  -> "SCRIPTED";
            case "port"      -> "PORT";
            default          -> null;   // cert ailesi: rehber yüzeyi yok
        };
        if (type == null) return null;
        String target = domain.trim();
        if ("PORT".equals(type)) {
            Object p = ctx == null ? null : ctx.get("port");
            String port = p == null ? "" : String.valueOf(p).trim();
            if (port.isEmpty() || !port.chars().allMatch(Character::isDigit)) return null;
            target = target + ":" + port;
        }
        if (target.isEmpty() || target.length() > 500) return null;
        return new GuideKey(type, target);
    }

    /**
     * Alarmın hedefinin rehberi — DÜZ METİN (markdown'dan arındırılmış, henüz kırpılmamış). Rehber yoksa, boşsa,
     * tür desteklemiyorsa ya da okuma başarısızsa null. Tek sorgu; istisna yaymaz.
     */
    public String plainGuide(String alertType, String domain, Map<String, Object> ctx) {
        return monitorGuide(alertType, domain, ctx);
    }

    /**
     * Bildirim notu — öncelik: izlemenin kendi rehberi &gt; sahip takımın (SY, sonra UG) o aileye ait kılavuzu &gt; yok
     * (İ3 §13, 2026-12-03). Takım kılavuzu yoksa (ya da depo yoksa) çıktı {@link #plainGuide(String, String, Map)} ile
     * BİREBİR aynıdır. Sertifika ailesi (erişilebilirlik dahil) izleme rehberi taşımaz; yalnız takım kılavuzu alabilir.
     * Takımsız alarmda takım kılavuzu yoktur. En çok iki sorgu (izleme rehberi bulunursa bir); istisna yaymaz.
     */
    public String plainGuide(String alertType, String domain, Map<String, Object> ctx, Long syTeamId, Long ugTeamId) {
        Note n = guideNote(alertType, domain, ctx, syTeamId, ugTeamId);
        return n == null ? null : n.text();
    }

    /** Bildirim notu + kaynağı (izleme rehberi mi, takım kılavuzu mu) — e-posta alt başlığı / ipucu kaynağa göre değişir. */
    public record Note(String text, boolean fromTeam) { }

    /** {@link #plainGuide(String, String, Map, Long, Long)} ile aynı öncelik; kaynak bilgisiyle. Not yoksa null. */
    public Note guideNote(String alertType, String domain, Map<String, Object> ctx, Long syTeamId, Long ugTeamId) {
        String own = monitorGuide(alertType, domain, ctx);
        if (own != null) return new Note(own, false);
        String team = teamGuide(alertType, syTeamId, ugTeamId);
        return team == null ? null : new Note(team, true);
    }

    /** Sahip takımların o aileye ait kılavuzu (düz metin) — SY önce; yoksa / boşsa / okunamazsa null. */
    public String teamGuide(String alertType, Long syTeamId, Long ugTeamId) {
        if (teamGuideRepo == null || alertType == null || alertType.isBlank()) return null;
        String family = MonitorRefResolver.family(alertType);
        if (!TeamGuides.known(family)) return null;
        List<Long> teams = new ArrayList<>(2);
        if (syTeamId != null) teams.add(syTeamId);
        if (ugTeamId != null && !ugTeamId.equals(syTeamId)) teams.add(ugTeamId);
        if (teams.isEmpty()) return null;
        try {
            List<TeamGuide> rows = teamGuideRepo.findByTeamIdInAndFamily(teams, family);
            for (Long team : teams) {
                for (TeamGuide g : rows) {
                    if (!team.equals(g.getTeamId())) continue;
                    String text = g.getGuide() == null ? null : RunbookNote.toPlainText(g.getGuide());
                    if (text != null && !text.isBlank()) return text;
                }
            }
            return null;
        } catch (Exception e) {
            log.warn("Takım kılavuzu okunamadı ({} takım {}) — bildirim takım kılavuzsuz gider: {}", family, teams, e.toString());
            return null;
        }
    }

    private String monitorGuide(String alertType, String domain, Map<String, Object> ctx) {
        GuideKey key = keyFor(alertType, domain, ctx);
        if (key == null) return null;
        try {
            String text = guideRepo.findByMonitorTypeAndTarget(key.type(), key.target())
                    .map(MonitorGuide::getGuide)
                    .map(RunbookNote::toPlainText)
                    .orElse(null);
            return text == null || text.isBlank() ? null : text;
        } catch (Exception e) {
            log.warn("Rehber notu okunamadı ({} {}) — bildirim notsuz gider: {}", key.type(), SecretMask.logUrl(key.target()), e.toString());
            return null;
        }
    }
}
