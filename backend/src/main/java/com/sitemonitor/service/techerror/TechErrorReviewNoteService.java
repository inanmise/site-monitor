package com.sitemonitor.service.techerror;

import com.sitemonitor.config.GlobalExceptionHandler.CodedConflictException;
import com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException;
import com.sitemonitor.model.TechErrorReport;
import com.sitemonitor.model.TechErrorReviewNote;
import com.sitemonitor.repository.TechErrorReportRepository;
import com.sitemonitor.repository.TechErrorReviewNoteRepository;
import com.sitemonitor.util.Msg;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * PO bölüm notları ve "Değişiklik iste" (2026-12-25, kanal teknik hata raporu UX paket B).
 *
 * <p>Yaşam döngüsü: onay isteği BEKLERKEN (PENDING, eskimemiş) onaylayıcı bölüme (isteğe bağlı bir alana) not düşer — not
 * TASLAKTIR (ekip görmez, onaylayıcılar görür). "Değişiklik iste" = mevcut ret yolu; ret kazanınca taslaklar gönderilir
 * ({@link #submitDrafts}) ve ekip editörde her bölümün başında görür, "Çözüldü" diye kapatır ({@link #resolve}). Onay
 * kazanırsa taslaklar silinir, önceki turların açık notları onayla birlikte kapanır ({@link #onApproved}).
 *
 * <p>Ekleme raporun satır kilidini İLK iş olarak alır ({@link TechErrorReportRepository#lockRow}) ve durumu kilitten SONRA
 * okur: ret / onay da aynı satırı güncellediğinden "taslak eklendi" ile "karar verildi" aynı anda iki kez olamaz — ret
 * önce işlenmişse ekleme 409 döner, ekleme önce işlenmişse ret onu gönderir.
 */
@Service
public class TechErrorReviewNoteService {

    /** Bir raporda aynı anda en çok taslak not. */
    public static final int MAX_DRAFTS = 50;
    /** Listede dönen en çok not (en yeniler). */
    public static final int MAX_LIST = 500;
    /** Not metni üst sınırı (karakter). */
    public static final int MAX_NOTE = 1000;
    /** Karar e-postasında listelenen en çok not. */
    public static final int MAX_MAIL_LINES = 50;

    private final TechErrorReviewNoteRepository notes;
    private final TechErrorReportRepository reports;
    private final TechErrorReportService service;

    public TechErrorReviewNoteService(TechErrorReviewNoteRepository notes, TechErrorReportRepository reports,
                                      TechErrorReportService service) {
        this.notes = notes;
        this.reports = reports;
        this.service = service;
    }

    /** Liste sonucu: notlar eskiden yeniye; {@code capped} = en yeni {@link #MAX_LIST} dışında daha eski not var. */
    public record Listing(List<TechErrorReviewNote> notes, boolean capped) {}

    /** E-postaya giden tek satır: bölüm başlığı, (varsa) alan etiketi, not metni. */
    public record MailLine(String section, String field, String note) {}

    public Listing list(Long reportId) {
        List<TechErrorReviewNote> rows = new ArrayList<>(notes.newestFirst(reportId, PageRequest.of(0, MAX_LIST + 1)));
        boolean capped = rows.size() > MAX_LIST;
        if (capped) rows = new ArrayList<>(rows.subList(0, MAX_LIST));
        Collections.reverse(rows);
        return new Listing(rows, capped);
    }

    public long draftCount(Long reportId) {
        return notes.countByReportIdAndSubmittedAtIsNull(reportId);
    }

    /**
     * Onaylayıcı bir bölüme taslak not ekler. Yetki (onaylayıcı mı, onay akışı var mı) çağıranda denetlenir; burada durum,
     * bölüm / alan ve metin kuralları. Satır kilidi önce alınır.
     */
    @Transactional
    public TechErrorReviewNote add(Long reportId, String sectionId, String fieldId, String rawNote, Long authorId,
                                   String authorName) {
        String note = rawNote == null ? "" : rawNote.strip();
        if (note.isEmpty()) {
            throw new FieldValidationException("note", Msg.t("Notu yazın: ekip bölümde neyi düzeltmesi gerektiğini görsün.",
                    "Write the note so the team sees what to fix in this section."));
        }
        if (note.length() > MAX_NOTE) {
            throw new FieldValidationException("note", Msg.t("Not en çok " + MAX_NOTE + " karakter olabilir.",
                    "The note can be at most " + MAX_NOTE + " characters."));
        }
        reports.lockRow(reportId);
        TechErrorReport r = service.report(reportId);
        if (!"PENDING".equals(r.getApprovalState())) {
            throw new CodedConflictException("APPROVAL_NOT_PENDING", Msg.t(
                    "Bu rapor için bekleyen bir onay isteği yok; not yalnız onay beklerken eklenebilir. Sayfayı yenileyin.",
                    "There is no pending approval request for this report; notes can only be added while approval is pending. Reload the page."));
        }
        if (isStale(r)) {
            throw new CodedConflictException("APPROVAL_STALE", Msg.t(
                    "Rapor onay isteğinden sonra değişti; bu istek için not eklenemez. Ekibin raporu yeniden onaya göndermesini bekleyin.",
                    "The report changed after the approval request, so notes can't be added to this request. Wait for the team to submit it again."));
        }
        TechErrorTemplate.Template t = TechErrorTemplate.fromStored(r.getTemplateJson());
        TechErrorTemplate.Section s = sectionId == null ? null : t.section(sectionId.strip());
        if (s == null) {
            throw new FieldValidationException("section_id", Msg.t("Bölüm bu raporun şablonunda yok. Sayfayı yenileyin.",
                    "The section is not in this report's template. Reload the page."));
        }
        String field = fieldId == null || fieldId.isBlank() ? null : fieldId.strip();
        if (field != null && targetLabel(t, s, field) == null) {
            throw new FieldValidationException("field_id", Msg.t("Alan bu bölümde yok. Sayfayı yenileyin.",
                    "The field is not in this section. Reload the page."));
        }
        if (notes.countByReportIdAndSubmittedAtIsNull(reportId) >= MAX_DRAFTS) {
            throw new CodedConflictException("REVIEW_NOTE_LIMIT", Msg.t(
                    "Bu raporda en çok " + MAX_DRAFTS + " gönderilmemiş not olabilir. Önce \"Değişiklik iste\" ile gönderin ya da bazılarını silin.",
                    "This report can hold at most " + MAX_DRAFTS + " unsent notes. Send them with \"Request changes\" first or delete some."));
        }
        TechErrorReviewNote n = new TechErrorReviewNote();
        n.setReportId(reportId);
        n.setSectionId(s.id());
        n.setFieldId(field);
        n.setNote(note);
        n.setAuthorId(authorId);
        n.setAuthorName(fit(authorName, 200));
        n.setCreatedAt(service.now());
        return notes.save(n);
    }

    /**
     * Onay isteği sahiplenmesi: kazanan, yeniden gönderim mi (aynı içerik için bekleyen istek — taslaklar korunur).
     */
    public record RequestClaim(boolean won, boolean resend) {}

    /**
     * Onay isteğini sahiplenir ve (yeniden gönderim değilse) önceki isteğin gönderilmemiş taslak notlarını siler — TEK işlemde,
     * rapor satır kilidi İLK iş alınarak (inceleme 2026-12-25). Taslak ekleme ({@link #add}) aynı kilidi önce aldığından:
     * sahiplenmeden önce yazılmış her taslak eski (eskimiş) isteğe aittir ve silinir; sahiplenme commit olduktan sonra eklenen
     * yeni turun taslağı dokunulmaz kalır. Sahiplenme kaybederse (409) hiçbir taslak silinmez. Yeniden gönderim (aynı içerik için
     * bekleyen istek, hatırlatma) aynı istektir — taslaklar korunur. {@code resend} kilitten SONRA okunan satırdan karar verilir.
     */
    @Transactional
    public RequestClaim claimRequest(Long reportId, long rev, Instant at, Long by, Instant resendBefore) {
        reports.lockRow(reportId);
        TechErrorReport r = service.report(reportId);
        boolean resend = "PENDING".equals(r.getApprovalState()) && r.getApprovalRev() != null && r.getApprovalRev() == rev;
        if (reports.requestApproval(reportId, rev, at, by, resendBefore) == 0) return new RequestClaim(false, resend);
        if (!resend) notes.deleteDrafts(reportId);
        return new RequestClaim(true, resend);
    }

    /**
     * Yazarın kendi taslağını siler; 0 satır = başkasının, gönderilmiş ya da yok. Rapor satır kilidi önce alınır — kararla
     * ({@link #submitDrafts}) aynı anda silinen taslak e-postada "gönderildi" diye listelenmesin.
     */
    @Transactional
    public boolean deleteOwnDraft(Long reportId, Long noteId, Long authorId) {
        if (authorId == null) return false;
        reports.lockRow(reportId);
        return notes.deleteOwnDraft(noteId, reportId, authorId) > 0;
    }

    /** Ekip gönderilmiş notu "Çözüldü" diye kapatır; {@code false} = zaten kapalı, taslak ya da yok. */
    public boolean resolve(Long reportId, Long noteId, Long byId, String byName) {
        return notes.resolveOne(noteId, reportId, service.now(), byId, fit(byName, 200)) > 0;
    }

    /** Raporun gönderilmemiş (taslak) notları, eklenme sırasında. */
    public List<TechErrorReviewNote> drafts(Long reportId) {
        return notes.drafts(reportId);
    }

    public TechErrorReviewNote find(Long reportId, Long noteId) {
        return notes.findById(noteId).filter(n -> reportId.equals(n.getReportId())).orElse(null);
    }

    /**
     * Ret kazandı: taslaklar gönderilir. Dönüş: e-posta satırları (bölüm başlığı / alan etiketi çözülmüş, şablon sırasında).
     * Rapor satır kilidi İLK iş alınır (inceleme 2026-12-25), sonra taslaklar okunur ve güncellenir — okuma ile güncelleme
     * arasında ekleme / silme olamaz (ikisi de aynı kilidi önce alır; durum artık REJECTED olduğundan ekleme 409 döner).
     */
    @Transactional
    public List<MailLine> submitDrafts(TechErrorReport r, String channelName, Instant at) {
        reports.lockRow(r.getId());
        List<TechErrorReviewNote> drafts = notes.drafts(r.getId());
        if (drafts.isEmpty()) return List.of();
        notes.submitDrafts(r.getId(), at);
        return mailLines(r, channelName, drafts);
    }

    /** Onay kazandı: taslaklar silinir, önceki turların açık notları kapanır (rapor satır kilidi altında, tek işlemde). */
    @Transactional
    public void onApproved(Long reportId, Long byId, String byName, Instant at) {
        reports.lockRow(reportId);
        notes.deleteDrafts(reportId);
        notes.resolveAllOpen(reportId, at, byId, fit(byName, 200));
    }

    public void deleteForReport(Long reportId) {
        notes.deleteAllForReport(reportId);
    }

    public void deleteForReports(Collection<Long> reportIds) {
        if (reportIds == null || reportIds.isEmpty()) return;
        notes.deleteAllForReports(reportIds);
    }

    /** Notları şablon bölüm sırasına göre e-posta satırlarına çevirir (en çok {@link #MAX_MAIL_LINES}). */
    static List<MailLine> mailLines(TechErrorReport r, String channelName, List<TechErrorReviewNote> rows) {
        TechErrorTemplate.Template t = TechErrorTemplate.fromStored(r.getTemplateJson());
        int year = r.getReportYear() == null ? 0 : r.getReportYear();
        int month = r.getReportMonth() == null ? 0 : r.getReportMonth();
        String channel = channelName == null ? "" : channelName;
        Map<String, Integer> order = new LinkedHashMap<>();
        for (int i = 0; i < t.sections().size(); i++) order.put(t.sections().get(i).id(), i);
        List<TechErrorReviewNote> sorted = new ArrayList<>(rows);
        sorted.sort((a, b) -> {
            int oa = order.getOrDefault(a.getSectionId(), Integer.MAX_VALUE);
            int ob = order.getOrDefault(b.getSectionId(), Integer.MAX_VALUE);
            if (oa != ob) return Integer.compare(oa, ob);
            return Long.compare(a.getId() == null ? 0 : a.getId(), b.getId() == null ? 0 : b.getId());
        });
        List<MailLine> out = new ArrayList<>();
        for (TechErrorReviewNote n : sorted) {
            if (out.size() >= MAX_MAIL_LINES) break;
            TechErrorTemplate.Section s = t.section(n.getSectionId());
            String section = s == null ? n.getSectionId() : TechErrorTemplate.resolve(nz(s.title()), channel, year, month, t.lang());
            String field = null;
            if (s != null && n.getFieldId() != null) {
                String label = targetLabel(t, s, n.getFieldId());
                if (label != null) field = TechErrorTemplate.resolve(label, channel, year, month, t.lang());
            }
            out.add(new MailLine(section, field, n.getNote()));
        }
        return out;
    }

    /**
     * Notun hedefinin (alan ya da görsel yuvası) ham etiketi; bölümde yoksa {@code null}. Etiketsiz hedef kimliğiyle döner —
     * "var" ile "yok" ayrılsın.
     */
    static String targetLabel(TechErrorTemplate.Template t, TechErrorTemplate.Section s, String targetId) {
        TechErrorTemplate.Field f = fieldOf(t, s, targetId);
        if (f != null) return f.label() == null || f.label().isBlank() ? f.id() : f.label();
        if ("images".equals(s.kind()) && s.slots() != null) {
            for (TechErrorTemplate.Slot slot : s.slots()) {
                if (slot.id().equals(targetId)) return slot.label() == null || slot.label().isBlank() ? slot.id() : slot.label();
            }
        }
        return null;
    }

    /** Bölümün alanı ya da bölüme gömülü (host) gösterge bölümlerinin alanı; yoksa {@code null}. */
    static TechErrorTemplate.Field fieldOf(TechErrorTemplate.Template t, TechErrorTemplate.Section s, String fieldId) {
        if (s.fields() != null) {
            for (TechErrorTemplate.Field f : s.fields()) if (f.id().equals(fieldId)) return f;
        }
        if ("summary".equals(s.kind())) {
            for (TechErrorTemplate.Section e : TechErrorTemplate.embeddedSections(t, s.id())) {
                for (TechErrorTemplate.Field f : e.fields()) if (f.id().equals(fieldId)) return f;
            }
        }
        return null;
    }

    public static boolean isStale(TechErrorReport r) {
        long content = r.getContentRev() == null ? 0L : r.getContentRev();
        return r.getApprovalRev() != null && content > r.getApprovalRev();
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    public static String fit(String s, int max) {
        if (s == null) return null;
        if (s.length() <= max) return s;
        int end = max;
        if (end > 0 && Character.isHighSurrogate(s.charAt(end - 1))) end--;
        return s.substring(0, end);
    }
}
