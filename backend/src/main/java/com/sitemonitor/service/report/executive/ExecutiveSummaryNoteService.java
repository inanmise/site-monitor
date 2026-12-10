package com.sitemonitor.service.report.executive;

import com.sitemonitor.config.GlobalExceptionHandler;
import com.sitemonitor.model.ExecutiveReportRow;
import com.sitemonitor.model.ExecutiveSummaryNote;
import com.sitemonitor.repository.ExecutiveSummaryNoteRepository;
import com.sitemonitor.repository.ExecutiveSummaryReportRepository;
import com.sitemonitor.repository.ExecutiveSummaryTeamReportRepository;
import com.sitemonitor.util.Msg;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.YearMonth;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Yönetici özetinin ay notu (R2, 2026-12-10). Kapsam (kurum geneli = {@code org}, takım = {@code team:<id>}) × ay başına
 * tek satır; kapsamı yapılandıran kişi yazar (kapı denetleyicide). Not boş bırakılırsa satır silinir. Ay gönderildiyse
 * (SENT / PARTIAL / gönderiliyor) not değiştirilemez — gönderilen postanın notuyla ekranın notu ayrışmasın; gözden geçirme
 * bekleyen ay (AWAITING_REVIEW) yazılabilir (gözden geçirmenin amacı budur).
 *
 * <p>Biçim: kanal teknik hata raporunun zengin metin alt kümesi (madde, numara, {@code **kalın**}); HTML yok. Not okunamazsa
 * gönderim notsuz sürer (WARN) — not isteğe bağlı bir eklentidir, raporu durdurmaz.
 */
@Slf4j
@Service
public class ExecutiveSummaryNoteService {

    public static final int MAX_CHARS = 2000;
    public static final String ORG_KEY = "org";
    public static final String LOCKED_CODE = "EXECUTIVE_NOTE_LOCKED";

    private final ExecutiveSummaryNoteRepository repo;
    private final ExecutiveSummaryReportRepository reportRepo;

    @Autowired(required = false)
    private ExecutiveSummaryTeamReportRepository teamReportRepo;

    public ExecutiveSummaryNoteService(ExecutiveSummaryNoteRepository repo, ExecutiveSummaryReportRepository reportRepo) {
        this.repo = repo;
        this.reportRepo = reportRepo;
    }

    void setTeamReportRepo(ExecutiveSummaryTeamReportRepository r) { this.teamReportRepo = r; }

    public static String scopeKey(Long teamId) {
        return teamId == null ? ORG_KEY : "team:" + teamId;
    }

    /** Ayın notu (gönderim ve ekran) — yoksa ya da okunamazsa null. */
    public ExecutiveSummary.Note noteFor(Long teamId, YearMonth m) {
        if (m == null) return null;
        try {
            ExecutiveSummaryNote n = repo.findByScopeKeyAndReportYearAndReportMonth(scopeKey(teamId), m.getYear(),
                    m.getMonthValue()).orElse(null);
            if (n == null || n.getBody() == null || n.getBody().isBlank()) return null;
            return new ExecutiveSummary.Note(n.getBody(), n.getUpdatedBy(), n.getUpdatedAt());
        } catch (RuntimeException e) {
            log.warn("Yönetici özeti ay notu okunamadı ({} / {}): {}", scopeKey(teamId), m, e.toString());
            return null;
        }
    }

    /** Ekran: not + kilit + sürüm. Okunamazsa {@code readable=false} (boş not sanılmaz). */
    public Map<String, Object> view(Long teamId, YearMonth m) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("month", m.toString());
        out.put("max_chars", MAX_CHARS);
        try {
            ExecutiveSummaryNote n = repo.findByScopeKeyAndReportYearAndReportMonth(scopeKey(teamId), m.getYear(),
                    m.getMonthValue()).orElse(null);
            out.put("readable", true);
            out.put("text", n == null ? "" : n.getBody());
            out.put("updated_by", n == null ? null : n.getUpdatedBy());
            out.put("updated_at", n == null ? null : n.getUpdatedAt());
            out.put("version", n == null ? 0L : n.getVersion() == null ? 0L : n.getVersion() + 1);
        } catch (RuntimeException e) {
            log.warn("Yönetici özeti ay notu okunamadı ({} / {}): {}", scopeKey(teamId), m, e.toString());
            out.put("readable", false);
        }
        out.put("locked", locked(teamId, m));
        return out;
    }

    /**
     * Notu yazar. {@code version} = ekranın okuduğu sürüm (0 = not yoktu); farklıysa 409 {@code CONCURRENT_MODIFICATION}.
     * Boş metin satırı siler. Dönen: değişti mi.
     */
    @Transactional
    public boolean save(Long teamId, YearMonth m, String text, Long version, String actor) {
        String body = text == null ? "" : text.replace("\r\n", "\n").replace('\r', '\n').strip();
        if (body.length() > MAX_CHARS) {
            throw new GlobalExceptionHandler.FieldValidationException("text", Msg.t(
                    "Not en fazla " + MAX_CHARS + " karakter olabilir (şu an " + body.length() + ").",
                    "The note can be at most " + MAX_CHARS + " characters (currently " + body.length() + ")."));
        }
        Boolean lock = locked(teamId, m);
        if (Boolean.TRUE.equals(lock)) {
            throw new GlobalExceptionHandler.CodedConflictException(LOCKED_CODE, Msg.t(
                    "Bu ayın özeti gönderildi; ay notu artık değiştirilemez.",
                    "This month's summary has been sent; the month note can no longer be changed."));
        }
        if (lock == null) {
            throw new IllegalStateException(Msg.t(
                    "Ayın gönderim durumu okunamadı; not kaydedilmedi. Birazdan yeniden deneyin.",
                    "The month's delivery state could not be read; the note was not saved. Try again shortly."));
        }
        ExecutiveSummaryNote n = repo.findByScopeKeyAndReportYearAndReportMonth(scopeKey(teamId), m.getYear(),
                m.getMonthValue()).orElse(null);
        long current = n == null ? 0L : (n.getVersion() == null ? 0L : n.getVersion() + 1);
        if (version != null && version != current) {
            throw new ObjectOptimisticLockingFailureException(ExecutiveSummaryNote.class, scopeKey(teamId));
        }
        if (body.isEmpty()) {
            if (n == null) return false;
            repo.delete(n);
            return true;
        }
        if (n != null && Objects.equals(n.getBody(), body)) return false;
        if (n == null) {
            n = new ExecutiveSummaryNote();
            n.setScopeKey(scopeKey(teamId));
            n.setTeamId(teamId);
            n.setReportYear(m.getYear());
            n.setReportMonth(m.getMonthValue());
        }
        n.setBody(body);
        n.setUpdatedBy(actor);
        n.setUpdatedAt(ExecutiveSummaryContext.UTC_ISO.format(Instant.now()));
        repo.saveAndFlush(n);
        return true;
    }

    /** Ay gönderildi mi (not kilidi). Okunamazsa null. */
    Boolean locked(Long teamId, YearMonth m) {
        try {
            ExecutiveReportRow row = teamId == null
                    ? reportRepo.findByReportYearAndReportMonth(m.getYear(), m.getMonthValue()).orElse(null)
                    : teamReportRepo == null ? null
                    : teamReportRepo.findByTeamIdAndReportYearAndReportMonth(teamId, m.getYear(), m.getMonthValue()).orElse(null);
            if (row == null) return false;
            String s = row.getStatus();
            return ExecutiveReportRow.SENT.equals(s) || ExecutiveReportRow.PARTIAL.equals(s)
                    || ExecutiveReportRow.SENDING.equals(s);
        } catch (RuntimeException e) {
            log.warn("Yönetici özeti ay kaydı okunamadı ({} / {}): {}", scopeKey(teamId), m, e.toString());
            return null;
        }
    }

    /** Seçilebilir pencereden ({@code cutoff}) eski notları siler; silinen satır sayısı (hata → 0, iz WARN). */
    public int pruneOlderThan(YearMonth cutoff) {
        try {
            return repo.deleteOlderThan(cutoff.getYear() * 12 + cutoff.getMonthValue());
        } catch (RuntimeException e) {
            log.warn("Yönetici özeti eski ay notları silinemedi: {}", e.toString());
            return 0;
        }
    }
}
