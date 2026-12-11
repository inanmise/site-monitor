package com.sitemonitor.service.oncallroutine;

import com.sitemonitor.config.GlobalExceptionHandler.CodedConflictException;
import com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException;
import com.sitemonitor.service.oncallroutine.OnCallRoutineReportStore.AuditRow;
import com.sitemonitor.service.oncallroutine.OnCallRoutineReportStore.TrailItem;
import com.sitemonitor.service.oncallroutine.OnCallRoutineService.Actor;
import com.sitemonitor.service.oncallroutine.OnCallRoutineService.TeamCtx;
import com.sitemonitor.service.oncallroutine.OnCallRoutineStore.ProblemRow;
import com.sitemonitor.service.report.OnCallRoutineReportPdfWriter;
import com.sitemonitor.service.report.OnCallRoutineReportPdfWriter.AuditData;
import com.sitemonitor.service.report.OnCallRoutineReportPdfWriter.ProblemLine;
import com.sitemonitor.service.report.OnCallRoutineReportPdfWriter.TrailRow;
import com.sitemonitor.util.Msg;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.io.IOUtils;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

/**
 * Nöbet rutinleri DENETİM İZİ RAPORU ve PDF DOĞRULAMA (2026-12-11, paket D).
 *
 * <p>Rapor: tarih aralığı (≤ {@link OnCallRoutineReportCodes#AUDIT_MAX_RANGE_DAYS} gün) + takım — kim, ne zaman, hangi görevi
 * işaretledi, atlama nedenleri, notlar (adlarla), sorunlar. Veri özeti (SHA-256) satırların kanonik metninden hesaplanır ve
 * PDF'e basılır; üretilen DOSYANIN özeti de kayıt tablosuna yazılır ({@code oncall_routine_audit_reports}).
 *
 * <p>Doğrulama: yüklenen dosyanın özeti kayıtta → {@code MATCH}; değilse belge başlığındaki rapor kimliği kayıtlı →
 * {@code CHANGED}; yapıştırılan özet dosya özetiyle eşleşir → {@code MATCH}, veri özetiyle → {@code DATA_MATCH}; hiçbiri →
 * {@code NOT_FOUND}. Bu bir kurumsal e-imza DEĞİLDİR.
 */
@Slf4j
@Service
public class OnCallRoutineAuditReportService {

    private static final ZoneId TZ = ZoneId.of("Europe/Istanbul");
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("dd.MM.yyyy");
    private static final DateTimeFormatter MINUTE = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm");
    private static final DateTimeFormatter UID_DAY = DateTimeFormatter.ofPattern("yyyyMMdd");
    /** PDF başlığını okuma süresi (doğrulama). */
    static final long PDF_READ_TIMEOUT_MS = 10_000L;

    private final OnCallRoutineService svc;
    private final OnCallRoutineReportStore reports;
    private final SecureRandom random = new SecureRandom();
    /** PDF okuma: tek iş parçacığı, kuyruk 2 — dolarsa "okunamadı" (sınırsız bekleme yok). */
    private final ThreadPoolExecutor pdfReader = new ThreadPoolExecutor(1, 1, 60, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(2), r -> {
                Thread t = new Thread(r, "oncall-routine-pdf-verify");
                t.setDaemon(true);
                return t;
            });

    public OnCallRoutineAuditReportService(OnCallRoutineService svc, OnCallRoutineReportStore reports) {
        this.svc = svc;
        this.reports = reports;
        pdfReader.allowCoreThreadTimeOut(true);
    }

    @PreDestroy
    void stop() {
        pdfReader.shutdownNow();
    }

    /** Üretilen rapor. */
    public record Built(String uid, byte[] pdf, String fileName, String dataSha256, String fileSha256, int items, int problems) { }

    /** Aralık doğrulaması (saf): bitiş bugünden sonra olamaz, başlangıç bitişten sonra olamaz, en çok 366 gün. */
    public static void validateRange(LocalDate from, LocalDate to, LocalDate today) {
        if (to.isAfter(today)) {
            throw new FieldValidationException("to", Msg.t("Bitiş tarihi bugünden sonra olamaz.", "The end date can't be after today."));
        }
        if (from.isAfter(to)) {
            throw new FieldValidationException("from", Msg.t("Başlangıç tarihi bitişten sonra olamaz.",
                    "The start date can't be after the end date."));
        }
        if (ChronoUnit.DAYS.between(from, to) + 1 > OnCallRoutineReportCodes.AUDIT_MAX_RANGE_DAYS) {
            throw new FieldValidationException("from", Msg.t(
                    "Aralık en çok " + OnCallRoutineReportCodes.AUDIT_MAX_RANGE_DAYS + " gün olabilir.",
                    "The range can be at most " + OnCallRoutineReportCodes.AUDIT_MAX_RANGE_DAYS + " days."));
        }
    }

    /** Raporu üretir, kaydeder ve döndürür. Satır sayısı sınırın üstündeyse 409 {@code AUDIT_REPORT_TOO_LARGE}. */
    public Built build(TeamCtx c, LocalDate from, LocalDate to, Actor actor) throws IOException {
        validateRange(from, to, svc.today());
        String f = from.toString();
        String t = to.toString();
        int itemCount = reports.countTrailItems(c.teamId(), f, t);
        int problemCount = reports.countTrailProblems(c.teamId(), f, t);
        int max = OnCallRoutineReportCodes.AUDIT_MAX_ROWS;
        if (itemCount + problemCount > max) {
            Map<String, Object> extra = new LinkedHashMap<>();
            extra.put("rows", itemCount + problemCount);
            extra.put("max_rows", max);
            throw new CodedConflictException("AUDIT_REPORT_TOO_LARGE", Msg.t(
                    "Aralıkta " + (itemCount + problemCount) + " kayıt var; rapor en çok " + max + " kayıt alır. Aralığı daraltın.",
                    "The range holds " + (itemCount + problemCount) + " records; a report takes at most " + max
                            + ". Narrow the range."), extra);
        }
        List<TrailItem> items = reports.trailItems(c.teamId(), f, t, max);
        List<ProblemRow> problems = reports.trailProblems(c.teamId(), f, t, max);

        Instant now = svc.now();
        String createdAt = MINUTE.format(now.atZone(TZ));
        String createdBy = actor == null || actor.name() == null ? "—" : actor.name();
        String uid = newUid(now);
        String rangeLabel = DAY.format(from) + " – " + DAY.format(to);

        List<TrailRow> rows = new ArrayList<>(items.size());
        for (TrailItem i : items) rows.add(trailRow(i));
        List<ProblemLine> plines = new ArrayList<>(problems.size());
        for (ProblemRow p : problems) plines.add(problemLine(p));

        String dataSha = sha256(canonical(uid, c.teamId(), c.teamName(), f, t, createdBy, createdAt, rows, plines)
                .getBytes(StandardCharsets.UTF_8));
        byte[] pdf = OnCallRoutineReportPdfWriter.auditTrail(new AuditData(uid, nz(c.teamName()), rangeLabel, createdBy, createdAt,
                dataSha, rows, plines));
        String fileSha = sha256(pdf);
        reports.insertAudit(new AuditRow(null, uid, c.teamId(), c.teamName(), f, t, actor == null ? null : actor.id(), createdBy,
                OnCallRoutineStore.ts(now), dataSha, fileSha, (long) pdf.length, rows.size() + plines.size()));
        return new Built(uid, pdf, "nobet-rutini-denetim-izi-" + uid + ".pdf", dataSha, fileSha, rows.size(), plines.size());
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Doğrulama
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    /**
     * Dosya ya da özetle doğrulama. {@code canSeeTeam} kaydın takımını görebilen için ayrıntı döner; göremeyene yalnız
     * sonuç ({@code details_hidden: true}).
     */
    public Map<String, Object> verify(byte[] pdf, String digest, Predicate<Long> canSeeTeam) {
        String result;
        AuditRow row = null;
        String readNote = null;
        if (pdf != null) {
            row = reports.auditByFile(sha256(pdf));
            if (row != null) {
                result = OnCallRoutineReportCodes.VERIFY_MATCH;
            } else {
                String uid = uidFromPdf(pdf);
                if (uid == null) readNote = "unreadable";
                row = uid == null ? null : reports.auditByUid(uid);
                result = row != null ? OnCallRoutineReportCodes.VERIFY_CHANGED : OnCallRoutineReportCodes.VERIFY_NOT_FOUND;
            }
        } else {
            String d = normalizeDigest(digest);
            if (d == null) {
                throw new FieldValidationException("VERIFY_INPUT_INVALID", "digest", Msg.t(
                        "Özet 64 karakterlik onaltılık bir SHA-256 değeri olmalı (PDF'in ilk sayfasındaki \"Veri özeti\").",
                        "The digest must be a 64-character hexadecimal SHA-256 value (\"Data digest\" on the PDF's first page)."));
            }
            row = reports.auditByFile(d);
            if (row != null) {
                result = OnCallRoutineReportCodes.VERIFY_MATCH;
            } else {
                row = reports.auditByData(d);
                result = row != null ? OnCallRoutineReportCodes.VERIFY_DATA_MATCH : OnCallRoutineReportCodes.VERIFY_NOT_FOUND;
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("result", result);
        out.put("input", pdf != null ? "file" : "digest");
        if (readNote != null) out.put("pdf_read", readNote);
        if (row != null) {
            boolean visible = row.teamId() != null && canSeeTeam.test(row.teamId());
            out.put("details_hidden", !visible);
            if (visible) out.put("report", rowWire(row));
        }
        return out;
    }

    /** Kayıt satırı (ekran). */
    public static Map<String, Object> rowWire(AuditRow r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("uid", r.uid());
        m.put("team_id", r.teamId());
        m.put("team_name", r.teamName());
        m.put("from", r.fromDay());
        m.put("to", r.toDay());
        m.put("created_by_name", r.createdByName());
        m.put("created_at", OnCallRoutineWire.z(r.createdAt()));
        m.put("data_sha256", r.dataSha256());
        m.put("file_sha256", r.fileSha256());
        m.put("size_bytes", r.sizeBytes());
        m.put("rows", r.rowCount());
        return m;
    }

    public List<Map<String, Object>> recent(Long teamId, int limit) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (AuditRow r : reports.auditsOfTeam(teamId, limit)) out.add(rowWire(r));
        return out;
    }

    /** Belge başlığından rapor kimliği (bozuk / başka PDF → null). Sınırlı: tek iş parçacığı, 10 sn. */
    String uidFromPdf(byte[] pdf) {
        Future<String> f;
        try {
            f = pdfReader.submit(() -> {
                try (PDDocument doc = Loader.loadPDF(pdf, "", null, null, IOUtils.createMemoryOnlyStreamCache())) {
                    String title = doc.getDocumentInformation() == null ? null : doc.getDocumentInformation().getTitle();
                    return uidFromTitle(title);
                }
            });
        } catch (RejectedExecutionException e) {
            return null;
        }
        try {
            return f.get(PDF_READ_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            f.cancel(true);
            return null;
        } catch (Exception e) {
            f.cancel(true);
            return null;
        }
    }

    /** Başlıktan kimlik (saf, doğrusal): önek + "ORA-" ile başlayan, en çok 40 karakter [A-Z0-9-]. */
    static String uidFromTitle(String title) {
        if (title == null) return null;
        String p = OnCallRoutineReportPdfWriter.AUDIT_TITLE_PREFIX.trim();
        String v = title.trim();
        if (!v.startsWith(p)) return null;
        String rest = v.substring(p.length()).trim();
        if (!rest.startsWith(OnCallRoutineReportCodes.AUDIT_UID_PREFIX) || rest.length() > 40) return null;
        for (int i = 0; i < rest.length(); i++) {
            char ch = rest.charAt(i);
            if (!((ch >= 'A' && ch <= 'Z') || (ch >= '0' && ch <= '9') || ch == '-')) return null;
        }
        return rest;
    }

    /** 64 onaltılık (büyük/küçük harf, boşluk ve ':' atılır); değilse null. */
    static String normalizeDigest(String s) {
        if (s == null || s.length() > 200) return null;
        StringBuilder b = new StringBuilder(64);
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (Character.isWhitespace(ch) || ch == ':') continue;
            char lc = Character.toLowerCase(ch);
            if (!((lc >= '0' && lc <= '9') || (lc >= 'a' && lc <= 'f'))) return null;
            b.append(lc);
            if (b.length() > 64) return null;
        }
        return b.length() == 64 ? b.toString() : null;
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Kanonik metin + görüntü
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    /** Kanonik veri metni (sürümlü; alanlar U+001F, satırlar \n ile ayrılır). Özet bunun SHA-256'sı. */
    static String canonical(String uid, Long teamId, String teamName, String from, String to, String createdBy,
                            String createdAt, List<TrailRow> rows, List<ProblemLine> problems) {
        StringBuilder b = new StringBuilder();
        b.append(join("v1", uid, String.valueOf(teamId), teamName, from, to, createdBy, createdAt)).append('\n');
        for (TrailRow r : rows) {
            b.append(join("I", r.day(), r.period(), r.task(), r.state(), r.by(), r.at(), r.detail())).append('\n');
        }
        for (ProblemLine p : problems) {
            b.append(join("P", p.day(), p.task(), p.severity(), p.status(), p.opened(), p.resolved(), p.text())).append('\n');
        }
        return b.toString();
    }

    private static String join(String... parts) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) b.append('\u001f');
            b.append(parts[i] == null ? "" : parts[i].replace('\u001f', ' ').replace('\n', ' '));
        }
        return b.toString();
    }

    static TrailRow trailRow(TrailItem i) {
        String period = switch (nz(i.periodKind())) {
            case "WEEK" -> "Hafta " + day(i.periodKey());
            case "MONTH" -> "Ay " + nz(i.periodKey());
            default -> "Gün";
        };
        String task = i.section() == null || i.section().isBlank() ? nz(i.title()) : nz(i.title()) + " (" + i.section() + ")";
        StringBuilder detail = new StringBuilder();
        if (i.skipReason() != null && !i.skipReason().isBlank()) detail.append("Atlama nedeni: ").append(i.skipReason().trim());
        if (i.note() != null && !i.note().isBlank()) {
            if (!detail.isEmpty()) detail.append(" · ");
            detail.append("Not: ").append(i.note().trim());
            if (i.noteBy() != null) detail.append(" (").append(i.noteBy()).append(", ").append(minute(i.noteAt())).append(')');
        }
        return new TrailRow(day(i.day()), period, task, stateLabel(i.state()), nz(i.stateBy()), minute(i.stateAt()), detail.toString());
    }

    static ProblemLine problemLine(ProblemRow p) {
        String task = p.taskTitle() == null || p.taskTitle().isBlank() ? "Genel sorun" : p.taskTitle();
        String opened = nz(p.createdByName()) + (p.createdAt() == null ? "" : ", " + minute(p.createdAt()));
        String resolved = p.resolvedAt() == null ? "—" : nz(p.resolvedByName()) + ", " + minute(p.resolvedAt());
        StringBuilder text = new StringBuilder(nz(p.note()));
        if (p.resolutionNote() != null && !p.resolutionNote().isBlank()) {
            text.append(" · Çözüm: ").append(p.resolutionNote().trim());
        }
        return new ProblemLine(day(p.day()), task, severityLabel(p.severity()), "RESOLVED".equals(p.status()) ? "Çözüldü" : "Açık",
                opened, resolved, text.toString());
    }

    static String stateLabel(String s) {
        return switch (nz(s)) {
            case "DONE" -> "Yapıldı";
            case "SKIPPED" -> "Atlandı";
            case "MISSED" -> "Kaçırıldı";
            case "PENDING" -> "Bekliyor";
            default -> nz(s);
        };
    }

    static String severityLabel(String s) {
        return switch (nz(s)) {
            case "HIGH" -> "Yüksek";
            case "MEDIUM" -> "Orta";
            case "LOW" -> "Düşük";
            default -> nz(s);
        };
    }

    /** UTC "yyyy-MM-ddTHH:mm:ss" → İstanbul "dd.MM.yyyy HH:mm"; okunamazsa olduğu gibi. */
    static String minute(String utc) {
        if (utc == null || utc.isBlank()) return "—";
        try {
            String v = utc.endsWith("Z") ? utc.substring(0, utc.length() - 1) : utc;
            if (v.length() > 19) v = v.substring(0, 19);
            return MINUTE.format(LocalDateTime.parse(v).atOffset(ZoneOffset.UTC).atZoneSameInstant(TZ));
        } catch (RuntimeException e) {
            return utc;
        }
    }

    static String day(String iso) {
        if (iso == null || iso.isBlank()) return "—";
        try {
            return DAY.format(LocalDate.parse(iso.length() > 10 ? iso.substring(0, 10) : iso));
        } catch (RuntimeException e) {
            return iso;
        }
    }

    private String newUid(Instant now) {
        byte[] b = new byte[4];
        random.nextBytes(b);
        return OnCallRoutineReportCodes.AUDIT_UID_PREFIX + UID_DAY.format(now.atZone(TZ)) + "-"
                + HexFormat.of().withUpperCase().formatHex(b);
    }

    public static String sha256(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    static String lower(String s) {
        return s == null ? null : s.toLowerCase(Locale.ROOT);
    }
}
