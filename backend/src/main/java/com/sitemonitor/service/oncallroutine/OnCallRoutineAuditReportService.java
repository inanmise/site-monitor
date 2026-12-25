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
import com.sitemonitor.service.report.OnCallRoutineReportPdfWriter.DayLine;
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
import java.util.function.BiPredicate;
import java.util.function.Predicate;

/**
 * Nöbet rutinleri DENETİM İZİ RAPORU ve PDF DOĞRULAMA (2026-12-11, paket D).
 *
 * <p>Rapor: tarih aralığı (≤ {@link OnCallRoutineReportCodes#AUDIT_MAX_RANGE_DAYS} gün) + takım — kim, ne zaman, hangi görevi
 * işaretledi, atlama nedenleri, notlar, ölçüm ve onay (adlarla), gün olayları (tamamlama / eksiklerle tamamlama, geç,
 * yeniden açma, sistem kapanışı, devralma, devir notu okundu, gün notu) ve sorunlar. Veri özeti (SHA-256) satırların kanonik metninden hesaplanır ve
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

    /** Satır sınırı (testler küçültür); üretimde {@link OnCallRoutineReportCodes#AUDIT_MAX_ROWS}. */
    int maxRows = OnCallRoutineReportCodes.AUDIT_MAX_ROWS;

    /**
     * Raporu üretir, kaydeder ve döndürür. Satır sayısı (görev işareti + gün olayı / notu + sorun) sınırın üstündeyse 409
     * {@code AUDIT_REPORT_TOO_LARGE}. SABİT 4 ifade: her okuma kalan bütçe + 1 ile sınırlıdır ({@code COUNT} yok; sınır
     * aşıldıysa ayrıca sayım yapılmaz — "en az N kayıt" denir).
     */
    public Built build(TeamCtx c, LocalDate from, LocalDate to, Actor actor) throws IOException {
        return build(c, from, to, actor, null);
    }

    /**
     * {@code allows} (N-B, 2026-12-25): raporu ALANIN izinleri — tik anı sayaçlarından göremediği gizlenir, izleme okuma izni
     * yoksa kanıtın izleme adı / özeti yazılmaz. {@code null} = saklandığı gibi (testler).
     */
    public Built build(TeamCtx c, LocalDate from, LocalDate to, Actor actor, BiPredicate<String, String> allows)
            throws IOException {
        validateRange(from, to, svc.today());
        String f = from.toString();
        String t = to.toString();
        int max = maxRows;
        List<TrailItem> items = reports.trailItems(c.teamId(), f, t, max + 1);
        int used = items.size();
        if (used > max) throw tooLarge(used, max);
        List<ProblemRow> problems = reports.trailProblems(c.teamId(), f, t, max - used + 1);
        used += problems.size();
        if (used > max) throw tooLarge(used, max);
        List<OnCallRoutineReportStore.TrailEvent> events = reports.trailEvents(c.teamId(), f, t, max - used + 1);
        used += events.size();
        if (used > max) throw tooLarge(used, max);
        List<OnCallRoutineReportStore.TrailDayNote> notes = reports.trailDayNotes(c.teamId(), f, t, max - used + 1);
        used += notes.size();
        if (used > max) throw tooLarge(used, max);

        Instant now = svc.now();
        String createdAt = MINUTE.format(now.atZone(TZ));
        String createdBy = actor == null || actor.name() == null ? "—" : actor.name();
        String uid = newUid(now);
        String rangeLabel = DAY.format(from) + " – " + DAY.format(to);

        List<TrailRow> rows = new ArrayList<>(items.size());
        for (TrailItem i : items) rows.add(trailRow(i, allows));
        List<ProblemLine> plines = new ArrayList<>(problems.size());
        for (ProblemRow p : problems) plines.add(problemLine(p));
        List<DayLine> days = dayLines(events, notes);

        String dataSha = sha256(canonical(uid, c.teamId(), c.teamName(), f, t, createdBy, createdAt, rows, plines, days)
                .getBytes(StandardCharsets.UTF_8));
        byte[] pdf = OnCallRoutineReportPdfWriter.auditTrail(new AuditData(uid, nz(c.teamName()), rangeLabel, createdBy, createdAt,
                dataSha, rows, plines, days));
        String fileSha = sha256(pdf);
        int total = rows.size() + plines.size() + days.size();
        reports.insertAudit(new AuditRow(null, uid, c.teamId(), c.teamName(), f, t, actor == null ? null : actor.id(), createdBy,
                OnCallRoutineStore.ts(now), dataSha, fileSha, (long) pdf.length, total));
        return new Built(uid, pdf, "nobet-rutini-denetim-izi-" + uid + ".pdf", dataSha, fileSha, rows.size(), plines.size());
    }

    private static CodedConflictException tooLarge(int atLeast, int max) {
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("rows", atLeast);
        extra.put("rows_at_least", true);
        extra.put("max_rows", max);
        return new CodedConflictException("AUDIT_REPORT_TOO_LARGE", Msg.t(
                "Aralıkta en az " + atLeast + " kayıt var; rapor en çok " + max + " kayıt alır. Aralığı daraltın.",
                "The range holds at least " + atLeast + " records; a report takes at most " + max + ". Narrow the range."), extra);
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
                PdfUid read = readUid(pdf);
                String uid = read.uid();
                if (uid == null) readNote = read.failure();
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

    /**
     * PDF başlığı okuma sonucu: kimlik ya da neden — {@code unreadable} (bozuk / başka PDF, başlıkta kimlik yok) ya da
     * {@code busy} (okuyucu dolu ya da {@link #PDF_READ_TIMEOUT_MS} içinde bitmedi — dosya değil SUNUCU meşgul; 2026-12-11
     * inceleme #17).
     */
    record PdfUid(String uid, String failure) { }

    /** Belge başlığından rapor kimliği (bozuk / başka PDF → null). Sınırlı: tek iş parçacığı, 10 sn. */
    String uidFromPdf(byte[] pdf) {
        return readUid(pdf).uid();
    }

    PdfUid readUid(byte[] pdf) {
        Future<String> f;
        try {
            f = pdfReader.submit(() -> {
                try (PDDocument doc = Loader.loadPDF(pdf, "", null, null, IOUtils.createMemoryOnlyStreamCache())) {
                    String title = doc.getDocumentInformation() == null ? null : doc.getDocumentInformation().getTitle();
                    return uidFromTitle(title);
                }
            });
        } catch (RejectedExecutionException e) {
            return new PdfUid(null, "busy");
        }
        try {
            String uid = f.get(PDF_READ_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            return new PdfUid(uid, uid == null ? "unreadable" : null);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            f.cancel(true);
            return new PdfUid(null, "busy");
        } catch (java.util.concurrent.TimeoutException e) {
            f.cancel(true);
            return new PdfUid(null, "busy");
        } catch (Exception e) {
            f.cancel(true);
            return new PdfUid(null, "unreadable");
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

    /**
     * Kanonik veri metni (sürümlü; alanlar U+001F, satırlar \n ile ayrılır). Özet bunun SHA-256'sı. "v2" (2026-12-11
     * inceleme #6): gün olayı satırları ("D") eklendi; görev satırının ayrıntısı ölçüm ve onayı da taşır.
     */
    static String canonical(String uid, Long teamId, String teamName, String from, String to, String createdBy,
                            String createdAt, List<TrailRow> rows, List<ProblemLine> problems, List<DayLine> days) {
        StringBuilder b = new StringBuilder();
        b.append(join("v2", uid, String.valueOf(teamId), teamName, from, to, createdBy, createdAt)).append('\n');
        for (DayLine d : days) {
            b.append(join("D", d.day(), d.event(), d.by(), d.at(), d.detail())).append('\n');
        }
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
        return trailRow(i, null);
    }

    static TrailRow trailRow(TrailItem i, BiPredicate<String, String> allows) {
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
        if (i.measureValue() != null && !i.measureValue().isBlank()) {
            if (!detail.isEmpty()) detail.append(" · ");
            detail.append("Ölçüm: ").append(i.measureValue().trim());
            if (Boolean.TRUE.equals(i.measureAlert())) detail.append(" (eşik dışı)");
        }
        if (i.approvedBy() != null && !i.approvedBy().isBlank()) {
            if (!detail.isEmpty()) detail.append(" · ");
            detail.append("Onaylayan: ").append(i.approvedBy()).append(", ").append(minute(i.approvedAt()));
        }
        String ev = evidenceText(i.evidenceJson(), allows);
        if (ev != null) {
            if (!detail.isEmpty()) detail.append(" · ");
            detail.append(ev);
        }
        String sig = signalsText(i.signalsJson(), allows);
        if (sig != null) {
            if (!detail.isEmpty()) detail.append(" · ");
            detail.append("Tik anında: ").append(sig);
        }
        return new TrailRow(day(i.day()), period, task, stateLabel(i.state()), nz(i.stateBy()), minute(i.stateAt()), detail.toString());
    }

    /** Gün olayları + gün notları → gün sırasıyla tek liste (aynı gün: olaylar kayıt sırasıyla, not en sonda). */
    static List<DayLine> dayLines(List<OnCallRoutineReportStore.TrailEvent> events,
                                  List<OnCallRoutineReportStore.TrailDayNote> notes) {
        List<String[]> keyed = new ArrayList<>();
        List<DayLine> lines = new ArrayList<>();
        int seq = 0;
        for (OnCallRoutineReportStore.TrailEvent e : events) {
            lines.add(eventLine(e));
            keyed.add(new String[] { nz(e.day()), "0", String.format(Locale.ROOT, "%09d", seq++) });
        }
        for (OnCallRoutineReportStore.TrailDayNote n : notes) {
            lines.add(new DayLine(day(n.day()), "Gün notu", nz(n.noteBy()), minute(n.noteAt()),
                    n.note() == null ? "" : "Not: " + n.note().trim()));
            keyed.add(new String[] { nz(n.day()), "1", String.format(Locale.ROOT, "%09d", seq++) });
        }
        Integer[] idx = new Integer[lines.size()];
        for (int k = 0; k < idx.length; k++) idx[k] = k;
        java.util.Arrays.sort(idx, (a, b) -> {
            int r = keyed.get(a)[0].compareTo(keyed.get(b)[0]);
            if (r != 0) return r;
            r = keyed.get(a)[1].compareTo(keyed.get(b)[1]);
            return r != 0 ? r : keyed.get(a)[2].compareTo(keyed.get(b)[2]);
        });
        List<DayLine> out = new ArrayList<>(lines.size());
        for (Integer k : idx) out.add(lines.get(k));
        return out;
    }

    /** Gün olayının görüntü satırı (ayrıntı JSON'u okunamazsa yalnız olay adı). */
    static DayLine eventLine(OnCallRoutineReportStore.TrailEvent e) {
        Map<String, Object> det = detail(e.detailJson());
        String kind = nz(e.kind());
        String event;
        StringBuilder more = new StringBuilder();
        switch (kind) {
            case OnCallRoutineCodes.EV_DAY_COMPLETE -> {
                boolean partial = "COMPLETED_PARTIAL".equals(str(det.get("status")));
                event = partial ? "Gün eksiklerle tamamlandı" : "Gün tamamlandı";
                if (Boolean.TRUE.equals(det.get("late"))) event += " (geç)";
                appendCount(more, "Zorunlu", det.get("required"));
                appendCount(more, "Yapılan", det.get("done"));
                appendCount(more, "Atlanan", det.get("skipped"));
                appendCount(more, "Tamamlarken nedenle atlanan", det.get("skipped_now"));
                appendCount(more, "Onay bekleyen", det.get("unapproved"));
                if (partial) {
                    if (!more.isEmpty()) more.append(" · ");
                    more.append("Eksik kalan görevlerin nedeni görev işaretlerinde \"Atlama nedeni\" olarak yer alır.");
                }
            }
            case OnCallRoutineCodes.EV_DAY_REOPEN -> {
                event = "Gün yeniden açıldı";
                String from = str(det.get("from"));
                if (from != null) more.append("Önceki durum: ").append(dayStatusLabel(from));
            }
            case OnCallRoutineCodes.EV_DAY_CLOSE -> {
                event = "Gün sistemce kapatıldı: " + dayStatusLabel(str(det.get("status")));
                appendCount(more, "Zorunlu", det.get("required"));
                appendCount(more, "Yapılan", det.get("done"));
                appendCount(more, "Kaçırılan", det.get("missed"));
                appendCount(more, "Onay bekleyen", det.get("unapproved"));
            }
            case OnCallRoutineCodes.EV_TAKEOVER -> {
                String scope = "WEEK".equals(str(det.get("scope"))) ? "Hafta" : "Gün";
                event = "Nöbet devralındı";
                more.append("Devralan: ").append(nz(str(det.get("assignee_name"))))
                        .append(" · ").append(scope).append(" ").append(day(str(det.get("key"))));
            }
            case OnCallRoutineCodes.EV_TAKEOVER_CLEAR -> {
                String scope = "WEEK".equals(str(det.get("scope"))) ? "Hafta" : "Gün";
                event = "Devralma kaldırıldı";
                more.append(scope).append(" ").append(day(str(det.get("key"))));
            }
            case OnCallRoutineCodes.EV_HANDOVER_ACK -> {
                event = "Devir notu okundu";
                String key = str(det.get("period_key"));
                if (key != null) more.append("Dönem: ").append(day(key));
            }
            default -> event = kind;
        }
        String by = OnCallRoutineCodes.EV_DAY_CLOSE.equals(kind) ? "Sistem" : nz(e.actorName());
        return new DayLine(day(e.day()), event, by, minute(e.at()), more.toString());
    }

    private static void appendCount(StringBuilder b, String label, Object v) {
        if (!(v instanceof Number n)) return;
        if (!b.isEmpty()) b.append(" · ");
        b.append(label).append(": ").append(n.longValue());
    }

    static String dayStatusLabel(String s) {
        return switch (nz(s)) {
            case "COMPLETED" -> "Tamamlandı";
            case "COMPLETED_PARTIAL" -> "Eksiklerle tamamlandı";
            case "INCOMPLETE" -> "Eksik kaldı";
            case "MISSED" -> "Kaçırıldı";
            case "OPEN" -> "Açık";
            default -> nz(s);
        };
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> detail(String json) {
        if (json == null || json.isBlank() || json.length() > 8000) return Map.of();
        try {
            Object o = OnCallRoutineWire.JSON.readValue(json, Map.class);
            return o instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
        } catch (RuntimeException ex) {
            return Map.of();
        }
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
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

    /** Kanıt satırı (N-B): "Kanıt: <izleme> — <durum>, <an> (kişi) — <özet>"; okuma izni yoksa yalnız durum + an. */
    static String evidenceText(String json, BiPredicate<String, String> allows) {
        Map<String, Object> ev = OnCallRoutineEvidence.read(json);
        if (ev.isEmpty()) return null;
        boolean may = OnCallRoutineEvidence.mayRead(ev.get("monitor_type"), allows);
        StringBuilder b = new StringBuilder(Boolean.TRUE.equals(ev.get("auto")) ? "Kanıt (otomatik): " : "Kanıt: ");
        if (may && ev.get("monitor_name") instanceof String n && !n.isBlank()) b.append(n.trim()).append(" — ");
        b.append(evidenceStatusLabel(ev.get("status")));
        Object at = ev.get("checked_at") != null ? ev.get("checked_at") : ev.get("at");
        b.append(", ").append(minute(at instanceof String s ? s : null));
        if (ev.get("by_name") instanceof String by && !by.isBlank()) b.append(" (").append(by.trim()).append(')');
        if (may && ev.get("summary") instanceof String sm && !sm.isBlank()) b.append(" — ").append(sm.trim());
        return b.toString();
    }

    static String evidenceStatusLabel(Object s) {
        return switch (OnCallRoutineEvidence.status(s)) {
            case "up" -> "sağlıklı";
            case "down" -> "sorunlu";
            case "warn" -> "uyarı";
            default -> "bilinmiyor";
        };
    }

    /** Tik anı sayaçları (N-B): "3 açık alarm, 0 düşük izleme, açık olay: bilinmiyor". */
    static String signalsText(String json, BiPredicate<String, String> allows) {
        List<Map<String, Object>> w = OnCallRoutineEvidence.signalsWire(json, allows);
        if (w == null) return null;
        List<String> parts = new ArrayList<>();
        for (Map<String, Object> s : w) {
            String label = SIGNAL_LABELS.getOrDefault(String.valueOf(s.get("key")), String.valueOf(s.get("key")));
            if (Boolean.TRUE.equals(s.get("hidden"))) parts.add(label + ": gizli");
            else if (s.get("value") instanceof Number n) {
                parts.add(label + ": " + n.longValue() + (Boolean.TRUE.equals(s.get("partial")) ? " (en az)" : ""));
            } else parts.add(label + ": bilinmiyor");
        }
        return parts.isEmpty() ? null : String.join(", ", parts);
    }

    static final Map<String, String> SIGNAL_LABELS = Map.of(
            "open_alerts", "açık alarm",
            "down_monitors", "sorunlu izleme",
            "stale_monitors", "gecikmiş izleme",
            "open_incidents", "açık olay",
            "open_postmortems", "açık postmortem",
            "overdue_actions", "geciken aksiyon",
            "expiring_certs", "biten sertifika");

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
