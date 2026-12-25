package com.sitemonitor.service.oncallroutine;

import com.sitemonitor.config.GlobalExceptionHandler.CodedConflictException;
import com.sitemonitor.config.GlobalExceptionHandler.CodedForbiddenException;
import com.sitemonitor.config.GlobalExceptionHandler.CodedNotFoundException;
import com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException;
import com.sitemonitor.util.Msg;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Nöbet rutinleri kodlu hataları (2026-11-26) — TEK yer; her ileti {@link Msg#t} ile istek dilinde (ne · neden · ne yapmalı).
 * Ek gövde alanları ({@code current}, {@code pending}, {@code current_version} …) kodlu çakışmanın ek alanlarıyla taşınır.
 */
public final class OnCallRoutineErrors {

    private OnCallRoutineErrors() {}

    public static CodedNotFoundException teamNotFound() {
        return new CodedNotFoundException("TEAM_NOT_FOUND", Msg.t(
                "Takım bulunamadı ya da bu takımın nöbet rutinini görme yetkiniz yok. Takım seçimini kontrol edin.",
                "The team wasn't found or you can't see this team's on-call routine. Check the team you picked."));
    }

    public static CodedForbiddenException moduleHidden() {
        return new CodedForbiddenException("ROUTINE_MODULE_HIDDEN", Msg.t(
                "Nöbet rutinleri bu takım için açık değil. Açılması için bir global yöneticiye başvurun (Ayarlar → Nöbet rutinleri).",
                "On-call routines aren't turned on for this team. Ask a global administrator to turn them on (Settings → On-call routines)."));
    }

    public static CodedConflictException notConfigured() {
        return new CodedConflictException("ROUTINE_NOT_CONFIGURED", Msg.t(
                "Bu takımın nöbet rutini henüz tanımlanmadı. Önce Şablon bölümünde en az bir etkin görev ekleyip kaydedin.",
                "This team's on-call routine isn't set up yet. First add at least one active task on the Template view and save."));
    }

    public static CodedConflictException paused() {
        return new CodedConflictException("ROUTINE_PAUSED", Msg.t(
                "Takımın nöbet rutini duraklatılmış; bu gün için işaretleme yapılamaz. Rutini Ayarlar bölümünden yeniden etkinleştirin.",
                "The team's on-call routine is paused; this day can't be ticked. Turn the routine back on from the Settings view."));
    }

    /** Rutin silinmiş (2026-12-02): şablon, ayar ve gün yazmaları kapalı; takım yöneticisi geri getirebilir. */
    public static CodedConflictException routineDeleted() {
        return new CodedConflictException("ROUTINE_DELETED", Msg.t(
                "Takımın nöbet rutini silindi; değişiklik yapılamaz. Geçmiş kayıtlar görünür. Takım yöneticisi rutini geri getirebilir.",
                "The team's on-call routine was deleted; nothing can be changed. Past records stay visible. A team manager can restore it."));
    }

    /** Gün rutinin silinmiş olduğu döneme düşüyor (geri getirildikten sonra da kapalı kalır). */
    public static CodedConflictException deletedDay() {
        return new CodedConflictException("ROUTINE_DELETED", Msg.t(
                "Rutin bu gün silinmiş durumdaydı; bu güne işaretleme yapılamaz. Bugünü ya da rutinin etkin olduğu bir günü açın.",
                "The routine was deleted on this day, so this day can't be ticked. Open today or a day when the routine was active."));
    }

    public static CodedConflictException notDeleted() {
        return new CodedConflictException("ROUTINE_NOT_DELETED", Msg.t(
                "Takımın nöbet rutini silinmiş değil; sıfırdan başlamak için önce rutini silin ya da şablonu düzenleyin.",
                "The team's on-call routine isn't deleted. To start fresh, delete the routine first or edit the template."));
    }

    /** Kalıcı silme (2026-12-12) yalnız önce silinmiş (yumuşak) rutinde. */
    public static CodedConflictException notDeletedForPurge() {
        return new CodedConflictException("ROUTINE_NOT_DELETED", Msg.t(
                "Takımın nöbet rutini silinmiş değil; kalıcı silmek için önce rutini Ayarlar bölümünden silin.",
                "The team's on-call routine isn't deleted. To delete it permanently, first delete it from the Settings view."));
    }

    /** Kalıcı silme onayı: yazılan takım adı takımın adıyla eşleşmiyor. */
    public static FieldValidationException purgeNameMismatch() {
        return new FieldValidationException("confirm_name", Msg.t(
                "Yazdığınız ad takımın adıyla eşleşmiyor. Kalıcı silmeyi onaylamak için takımın adını tam olarak yazın.",
                "The name you typed doesn't match the team's name. Type the team's name exactly to confirm the permanent deletion."));
    }

    public static CodedNotFoundException taskNotFound() {
        return new CodedNotFoundException("TASK_NOT_FOUND", Msg.t(
                "Görev şablonda yok ya da etkin değil. Sayfayı yenileyip güncel listeden işaretleyin.",
                "The task isn't in the template or isn't active. Reload the page and tick it from the current list."));
    }

    public static FieldValidationException periodMismatch() {
        return new FieldValidationException("PERIOD_MISMATCH", "period_key", Msg.t(
                "Görevin dönemi bu güne uymuyor (gün / hafta / ay değişmiş olabilir). Sayfayı yenileyip yeniden deneyin.",
                "The task's period doesn't match this day (the day, week or month may have changed). Reload the page and try again."));
    }

    public static CodedConflictException itemChanged(Map<String, Object> current) {
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("current", current);
        return new CodedConflictException("ITEM_CHANGED", Msg.t(
                "Görev bu arada başka biri tarafından değiştirildi. Güncel durum gösteriliyor; gerekirse yeniden işaretleyin.",
                "Someone else changed the task meanwhile. The current state is shown; tick it again if needed."), extra);
    }

    public static CodedConflictException noteChanged(Map<String, Object> current) {
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("current", current);
        return new CodedConflictException("NOTE_CHANGED", Msg.t(
                "Not bu arada başka biri tarafından değiştirildi. Onların notunu görüp kendi notunuzu yeniden kaydedin ya da onlarınkini alın.",
                "Someone else changed the note meanwhile. Look at their note, then save yours again or keep theirs."), extra);
    }

    public static CodedConflictException dayCompleted(Map<String, Object> day) {
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("day", day);
        return new CodedConflictException("DAY_COMPLETED", Msg.t(
                "Gün tamamlandı; günlük görevler değiştirilemez. Değiştirmek için günü yeniden açın.",
                "The day is completed; its daily tasks can't be changed. Reopen the day to change them."), extra);
    }

    public static CodedConflictException dayNotReady(Object pending) {
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("pending", pending);
        return new CodedConflictException("DAY_NOT_READY", Msg.t(
                "Günün zorunlu görevlerinden bazıları bekliyor. Önce işaretleyin ya da kalanları bir nedenle atlayın.",
                "Some required tasks of the day are still open. Tick them first or skip the rest with a reason."), extra);
    }

    public static CodedConflictException dayLocked() {
        return new CodedConflictException("DAY_LOCKED", Msg.t(
                "Bu gün düzenleme penceresinin dışında (en çok " + OnCallRoutineCodes.EDIT_WINDOW_DAYS + " gün öncesi değiştirilebilir). Geçmiş yalnız okunabilir.",
                "This day is outside the edit window (at most " + OnCallRoutineCodes.EDIT_WINDOW_DAYS + " days back can be changed). History is read-only."));
    }

    public static FieldValidationException dayInFuture() {
        return new FieldValidationException("DAY_IN_FUTURE", "date", Msg.t(
                "Gelecekteki bir gün işaretlenemez. Bugünü ya da geçmiş bir günü seçin.",
                "A future day can't be ticked. Pick today or a past day."));
    }

    public static CodedConflictException notWorkday() {
        return new CodedConflictException("NOT_WORKDAY", Msg.t(
                "Bu gün takımın iş günü değil (hafta sonu ya da resmî tatil); rutin yok. Bir iş günü seçin.",
                "This day isn't a workday for the team (weekend or public holiday); there is no routine. Pick a workday."));
    }

    public static CodedConflictException concurrent(Map<String, Object> extra) {
        return new CodedConflictException("CONCURRENT_MODIFICATION", Msg.t(
                "Bu kayıt bu arada başka biri tarafından değiştirildi. Son hâlini yükleyip değişikliğinizi yeniden yapın.",
                "Someone else changed this record meanwhile. Load the latest version and make your change again."), extra);
    }

    public static CodedNotFoundException versionNotFound() {
        return new CodedNotFoundException("VERSION_NOT_FOUND", Msg.t(
                "Şablonun bu sürümü bulunamadı (en eski sürümler silinmiş olabilir). Listeden başka bir sürüm seçin.",
                "This template version wasn't found (the oldest versions may have been removed). Pick another version from the list."));
    }

    public static CodedNotFoundException problemNotFound() {
        return new CodedNotFoundException("PROBLEM_NOT_FOUND", Msg.t(
                "Sorun kaydı bulunamadı ya da silinmiş. Sayfayı yenileyin.",
                "The problem record wasn't found or was deleted. Reload the page."));
    }

    public static CodedConflictException imageLimit() {
        return new CodedConflictException("PROBLEM_IMAGE_LIMIT", Msg.t(
                "Görsel sınırına ulaşıldı: bir soruna en çok " + OnCallRoutineCodes.MAX_IMAGES_PER_PROBLEM + " görsel, takım başına toplam 200 MB eklenebilir. Bir görseli silip yeniden deneyin.",
                "Image limit reached: at most " + OnCallRoutineCodes.MAX_IMAGES_PER_PROBLEM + " images per problem and 200 MB per team. Delete an image and try again."));
    }

    public static CodedNotFoundException imageNotFound() {
        return new CodedNotFoundException("IMAGE_NOT_FOUND", Msg.t(
                "Görsel bulunamadı ya da görme yetkiniz yok. Sayfayı yenileyin.",
                "The image wasn't found or you can't see it. Reload the page."));
    }

    public static CodedNotFoundException incidentNotFound() {
        return new CodedNotFoundException("INCIDENT_NOT_FOUND", Msg.t(
                "Olay kaydı bulunamadı ya da görme yetkiniz yok. Olay numarasını kontrol edin.",
                "The incident record wasn't found or you can't see it. Check the incident number."));
    }

    public static CodedConflictException handoverNotDue() {
        return new CodedConflictException("HANDOVER_NOT_DUE", Msg.t(
                "Bu nöbet dönemi henüz bitmedi; devir dönem bittikten sonra onaylanabilir.",
                "This on-call period hasn't ended yet; the handover can be acknowledged after the period ends."));
    }

    public static CodedForbiddenException assignNotAllowed() {
        return new CodedForbiddenException("ASSIGN_NOT_ALLOWED", Msg.t(
                "Rutini başkasına atama yetkiniz yok: takımın nöbet çizelgesi varken başkasını yalnız takım yöneticisi atayabilir. Kendiniz devralabilirsiniz.",
                "You can't assign the routine to someone else: while the team has an on-call schedule only a team manager can. You can take it over yourself."));
    }

    /** Vardiya şablonda yok (N-C, 2026-12-24): şablon değişmiş ya da kimlik bozuk. */
    public static CodedNotFoundException shiftNotFound() {
        return new CodedNotFoundException("SHIFT_NOT_FOUND", Msg.t(
                "Vardiya şablonda yok; şablon bu arada değişmiş olabilir. Sayfayı yenileyip güncel vardiyayı seçin.",
                "The shift isn't in the template; the template may have changed meanwhile. Reload the page and pick a current shift."));
    }

    /** Vardiya devir notunu yalnız o vardiyanın sorumlusu ya da takım yöneticisi yazar. */
    public static CodedForbiddenException shiftNoteNotAllowed() {
        return new CodedForbiddenException("SHIFT_NOTE_NOT_ALLOWED", Msg.t(
                "Vardiya devir notunu yalnız o vardiyanın sorumlusu ya da takım yöneticisi yazabilir.",
                "Only the shift's responsible person or a team manager can write the shift handover note."));
    }

    public static FieldValidationException assigneeNotMember() {
        return new FieldValidationException("ASSIGNEE_NOT_MEMBER", "user_id", Msg.t(
                "Seçilen kişi bu takımın etkin bir üyesi değil. Listeden takım üyesi birini seçin.",
                "The chosen person isn't an active member of this team. Pick a team member from the list."));
    }

    public static FieldValidationException exportTooLarge() {
        return new FieldValidationException("EXPORT_TOO_LARGE", "from", Msg.t(
                "Seçilen aralık en çok " + OnCallRoutineCodes.EXPORT_MAX_ROWS + " görev satırı dışa aktarılabilir; daha kısa bir aralık seçin.",
                "The chosen range can export at most " + OnCallRoutineCodes.EXPORT_MAX_ROWS + " task rows; pick a shorter range."));
    }

    /** "Kişiye bildir" (2026-12-02): bildirilecek sorun / not bulunamadı ya da artık yok. */
    public static CodedNotFoundException shareSourceNotFound() {
        return new CodedNotFoundException("SHARE_SOURCE_NOT_FOUND", Msg.t(
                "Bildirilecek kayıt bulunamadı: sorun silinmiş ya da not boşaltılmış olabilir. Sayfayı yenileyip yeniden deneyin.",
                "The record to share wasn't found: the problem may have been deleted or the note cleared. Reload the page and try again."));
    }

    public static FieldValidationException shareNoRecipient() {
        return new FieldValidationException("SHARE_NO_RECIPIENT", "user_ids", Msg.t(
                "En az bir kişi seçin (en çok " + OnCallRoutineCodes.MAX_SHARE_RECIPIENTS + " kişi).",
                "Choose at least one person (at most " + OnCallRoutineCodes.MAX_SHARE_RECIPIENTS + " people)."));
    }

    public static FieldValidationException shareTooMany() {
        return new FieldValidationException("user_ids", Msg.t(
                "Tek seferde en çok " + OnCallRoutineCodes.MAX_SHARE_RECIPIENTS + " kişiye bildirilebilir. Seçimi azaltın.",
                "You can notify at most " + OnCallRoutineCodes.MAX_SHARE_RECIPIENTS + " people at a time. Choose fewer people."));
    }

    public static CodedNotFoundException commentNotFound() {
        return new CodedNotFoundException("COMMENT_NOT_FOUND", Msg.t(
                "Yanıt bulunamadı; silinmiş olabilir. Sayfayı yenileyin.",
                "The reply wasn't found; it may have been deleted. Reload the page."));
    }

    public static CodedForbiddenException messageTemplatesManagerOnly() {
        return new CodedForbiddenException("MESSAGE_TEMPLATES_MANAGER_ONLY", Msg.t(
                "Hazır mesaj kalıplarını yalnız takım yöneticisi ya da genel yönetici değiştirebilir. Diğer ayarlar kaydedilebilir.",
                "Only a team manager or a global administrator can change the message templates. Other settings can be saved."));
    }

    public static FieldValidationException field(String field, String tr, String en) {
        return new FieldValidationException(field, Msg.t(tr, en));
    }

    public static SecurityException forbidden(String tr, String en) {
        return new SecurityException(Msg.t(tr, en));
    }

    // ── Paket A (2026-12-11): ölçüm, kanıt, doğrulama, dört göz ─────────────────────────────────

    public static FieldValidationException measureRequired() {
        return new FieldValidationException("measure_value", Msg.t(
                "Bu görev için ölçüm değeri zorunlu. Değeri girip yeniden işaretleyin.",
                "This task needs a measured value. Enter the value and tick it again."));
    }

    /** "Yapıldı" için kanıt yok. {@code evidence}: note | image | note_or_image. */
    public static CodedConflictException evidenceRequired(String evidence) {
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("evidence", evidence);
        String[] t = switch (evidence) {
            case "note" -> new String[] {
                    "Bu görev kanıt olarak not istiyor. Görev notunu yazıp kaydedin, sonra yapıldı olarak işaretleyin.",
                    "This task needs a note as evidence. Write and save the task note, then tick it done."};
            case "image" -> new String[] {
                    "Bu görev kanıt olarak görsel istiyor. Görevin altına bir görsel ekleyin, sonra yapıldı olarak işaretleyin.",
                    "This task needs an image as evidence. Add an image under the task, then tick it done."};
            default -> new String[] {
                    "Bu görev kanıt istiyor: bir not ya da görsel ekleyin, sonra yapıldı olarak işaretleyin.",
                    "This task needs evidence: add a note or an image, then tick it done."};
        };
        return new CodedConflictException("EVIDENCE_REQUIRED", Msg.t(t[0], t[1]), extra);
    }

    public static CodedConflictException verifyNotMet(Long value) {
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("value", value);
        return new CodedConflictException("VERIFY_NOT_MET", Msg.t(
                "Sistem koşulu şu an sağlanmıyor (değer: " + value + "); doğrulanmış olarak işaretlenemez. Durumu kontrol edip "
                        + "normal yapıldı olarak işaretleyebilir ya da sorun açabilirsiniz.",
                "The system condition isn't met right now (value: " + value + "), so it can't be ticked as verified. "
                        + "Check the situation; you can tick it done normally or open a problem."), extra);
    }

    public static CodedConflictException verifyUnavailable() {
        return new CodedConflictException("VERIFY_UNAVAILABLE", Msg.t(
                "Sistem doğrulaması şu an yapılamıyor (sinyal okunamadı ya da göremiyorsunuz). Görevi normal yapıldı olarak "
                        + "işaretleyin.",
                "The system check can't be done right now (the signal couldn't be read or you can't see it). Tick the task "
                        + "done normally."));
    }

    public static CodedConflictException approvalSamePerson() {
        return new CodedConflictException("APPROVAL_SAME_PERSON", Msg.t(
                "Dört göz kuralı: işaretleyen kişi kendi işini onaylayamaz (başka hesabıyla da). Takımdan başka biri onaylamalı.",
                "Four-eyes rule: the person who ticked the task can't approve it (not with another account either). "
                        + "Someone else in the team has to approve it."));
    }

    public static CodedForbiddenException approvalNotAllowed() {
        return new CodedForbiddenException("APPROVAL_NOT_ALLOWED", Msg.t(
                "Bu görevi yalnız takım üyeleri ya da takım yöneticisi onaylayabilir; onayı yalnız onaylayan kişi ya da "
                        + "takım yöneticisi geri alabilir.",
                "Only team members or a team manager can approve this task; only the approver or a team manager can "
                        + "withdraw the approval."));
    }

    public static CodedConflictException approvalNotNeeded() {
        return new CodedConflictException("APPROVAL_NOT_NEEDED", Msg.t(
                "Bu görev onay beklemiyor (dört göz kuralı yok ya da görev yapıldı olarak işaretli değil). Sayfayı yenileyin.",
                "This task isn't waiting for approval (no four-eyes rule, or it isn't ticked done). Reload the page."));
    }

    public static CodedNotFoundException stepNotFound() {
        return new CodedNotFoundException("STEP_NOT_FOUND", Msg.t(
                "Adım şablonda yok (şablon değişmiş olabilir). Sayfayı yenileyin.",
                "The step isn't in the template (the template may have changed). Reload the page."));
    }

    public static CodedConflictException itemImageLimit() {
        return new CodedConflictException("ITEM_IMAGE_LIMIT", Msg.t(
                "Bir göreve en çok " + OnCallRoutineCodes.MAX_ITEM_IMAGES + " kanıt görseli eklenebilir. Eklemek için önce "
                        + "birini silin.",
                "A task can have at most " + OnCallRoutineCodes.MAX_ITEM_IMAGES + " evidence images. Delete one first."));
    }

    /** Görevin şablonda bağlı izlemesi yok ya da izleme artık bulunamıyor (2026-12-25, N-B). */
    public static CodedNotFoundException taskMonitorMissing() {
        return new CodedNotFoundException("TASK_MONITOR_MISSING", Msg.t(
                "Bu göreve bağlı bir izleme yok ya da izleme silinmiş. Şablonda göreve izleme seçin, sonra yeniden deneyin.",
                "This task has no linked monitor or the monitor was deleted. Pick a monitor for the task in the template, then try again."));
    }

    /** İzlemenin "Şimdi kontrol et" yetkisi yok (izleme yetkisi + takım kapsamı; paylaşım ve 7/24 yetmez). */
    public static CodedForbiddenException monitorCheckNotAllowed() {
        return new CodedForbiddenException("MONITOR_CHECK_NOT_ALLOWED", Msg.t(
                "Bu izlemeyi şimdi kontrol etme yetkiniz yok. İzlemenin takımında kontrol yetkisi olan birine başvurun.",
                "You can't run a check on this monitor. Ask someone who can check monitors in that monitor's team."));
    }
}
