package com.sitemonitor.controller;

import com.sitemonitor.controller.OnCallRoutineController.ProblemCtx;
import com.sitemonitor.controller.OnCallRoutineController.SlidingLimiter;
import com.sitemonitor.service.PermissionService;
import com.sitemonitor.service.oncallroutine.OnCallRoutineCodes;
import com.sitemonitor.service.oncallroutine.OnCallRoutineErrors;
import com.sitemonitor.service.oncallroutine.OnCallRoutineService;
import com.sitemonitor.service.oncallroutine.OnCallRoutineVisibility;
import com.sitemonitor.service.oncallroutine.OnCallRoutineService.Perms;
import com.sitemonitor.service.oncallroutine.OnCallRoutineService.TeamCtx;
import com.sitemonitor.service.oncallroutine.OnCallRoutineShareService;
import com.sitemonitor.service.oncallroutine.OnCallRoutineShareService.RateLimitedException;
import com.sitemonitor.service.oncallroutine.OnCallRoutineShareService.ShareRequest;
import com.sitemonitor.service.oncallroutine.OnCallRoutineStore.ProblemRow;
import com.sitemonitor.service.userref.UserPublicIds;
import com.sitemonitor.util.Msg;
import jakarta.servlet.http.HttpSession;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * Nöbet rutini "Kişiye bildir" uçları (2026-12-02, {@code /api/oncall-routines}) — ayrı denetleyici (rutin denetleyicisinin
 * kurucusu ve dilim testleri değişmesin). Kapsam kuralları {@link OnCallRoutineController}'ın yardımcılarından gelir (TEK
 * kaynak): bildirmek, yanıt yazmak, sorumlu atamak = takımda ÇALIŞMA yetkisi (genel yönetici, takım yöneticisi, üye — paylaşım
 * ve 7/24 asla); yanıtları okumak = rutini okuma; gelen kutusu / "Gördüm" = yalnız kişinin kendi satırları. Silinmiş rutine
 * yazılamaz (409 {@code ROUTINE_DELETED}).
 *
 * <p>DİKKAT (karar 2026-12-02): bu sınıf {@link OnCallRoutineController} bean'inin PAKET-İÇİ yardımcılarını
 * ({@code readable}, {@code perms}, {@code problemCtx}) doğrudan çağırır. Bugün iki denetleyicide de AOP vekili yok (projede
 * {@code @Aspect} yok, sınıfta {@code @Transactional} yok), çağrı gerçek nesneye gider. Rutin denetleyicisine bir vekil
 * eklenirse (CGLIB), paket-içi yöntemler vekili atlar ve vekilin alanları boş olur — o gün bu yardımcılar ayrı bir bileşene
 * (ör. {@code OnCallRoutineAccess}) taşınmalı.
 */
@RestController
@RequestMapping("/api/oncall-routines")
public class OnCallRoutineShareController {

    static final int SEARCHES_PER_MINUTE = 30;
    static final int MAX_SEEN_IDS = 500;
    /** Sorumlu atamada oturumdaki kişi ("Kendime ata"). */
    public static final String ME = "@me";

    private final OnCallRoutineController routines;
    private final OnCallRoutineShareService shares;
    private final OnCallRoutineService svc;
    private final PermissionService permissionService;

    @Autowired(required = false)
    private UserPublicIds userPublicIds;

    LongSupplier clock = System::currentTimeMillis;
    final SlidingLimiter searches = new SlidingLimiter(SEARCHES_PER_MINUTE, OnCallRoutineController.WINDOW_MS);

    public OnCallRoutineShareController(OnCallRoutineController routines, OnCallRoutineShareService shares,
                                        OnCallRoutineService svc, PermissionService permissionService) {
        this.routines = routines;
        this.shares = shares;
        this.svc = svc;
        this.permissionService = permissionService;
    }

    // ── Z1 — elle bildirim ───────────────────────────────────────────────────────────────────

    @PostMapping("/teams/{teamId}/shares")
    public ResponseEntity<Map<String, Object>> share(@PathVariable Long teamId, @RequestBody Map<String, Object> body,
                                                     HttpSession session) {
        TeamCtx c = routines.readable(teamId, session);
        Perms p = routines.perms(session, c);
        OnCallRoutineController.requireWork(c, p);
        // Yorum ve atama ile tutarlı: şablonu olmayan (kurulmamış) rutine bildirim yazılmaz (409 NOT_CONFIGURED)
        OnCallRoutineController.requireConfigured(c);
        Object rawIds = body.get("user_ids");
        if (rawIds != null && !(rawIds instanceof List<?>)) {
            throw OnCallRoutineErrors.field("user_ids", "Kişiler bir liste olarak gönderilmeli.", "The people must be sent as a list.");
        }
        List<?> raw = rawIds == null ? List.of() : (List<?>) rawIds;
        if (raw.size() > OnCallRoutineCodes.MAX_SHARE_RECIPIENTS * 2) throw OnCallRoutineErrors.shareTooMany();
        List<Long> ids = new ArrayList<>();
        int unresolved = 0;
        for (Object r : raw) {
            Long id = r == null ? null : UserPublicIds.resolve(userPublicIds, r, session);
            if (id == null) unresolved++;
            else ids.add(id);
        }
        String source = body.get("source") instanceof String s ? s : null;
        Long problemId = OnCallRoutineController.longField(body.get("problem_id"), "problem_id");
        Long itemId = OnCallRoutineController.longField(body.get("item_id"), "item_id");
        String day = body.get("day") instanceof String s ? s : null;
        Object message = body.get("message");
        if (message != null && !(message instanceof String)) {
            throw OnCallRoutineErrors.field("message", "Mesaj metin olmalı.", "The message must be text.");
        }
        ShareRequest req = new ShareRequest(source, problemId, itemId, day, ids, unresolved, (String) message);
        try {
            return OnCallRoutineController.ok(shares.share(c, req, OnCallRoutineController.actor(session)));
        } catch (RateLimitedException e) {
            long retry = e.retryAfterSeconds();
            return OnCallRoutineController.tooMany("RATE_LIMITED", Msg.t(
                    "Bildirim sınırına ulaşıldı: kişi başına saatte en çok " + OnCallRoutineCodes.SHARES_PER_HOUR + " bildirim. "
                            + retry + " saniye sonra yeniden deneyin; bu deneme sayılmadı.",
                    "Notification limit reached: at most " + OnCallRoutineCodes.SHARES_PER_HOUR + " notifications per person per hour. "
                            + "Try again in " + retry + " seconds; this attempt wasn't counted."), retry);
        }
    }

    @GetMapping("/teams/{teamId}/share-options")
    public ResponseEntity<Map<String, Object>> options(@PathVariable Long teamId,
                                                       @RequestParam(value = "task_id", required = false) String taskId,
                                                       HttpSession session) {
        TeamCtx c = routines.readable(teamId, session);
        Perms p = routines.perms(session, c);
        OnCallRoutineController.requireWork(c, p);
        String task = taskId == null || taskId.isBlank() || taskId.length() > 64 ? null : taskId;
        return OnCallRoutineController.ok(shares.options(c, p.me(), task));
    }

    @GetMapping("/teams/{teamId}/share-search")
    public ResponseEntity<Map<String, Object>> search(@PathVariable Long teamId,
                                                      @RequestParam(value = "q", required = false) String q,
                                                      HttpSession session) {
        TeamCtx c = routines.readable(teamId, session);
        Perms p = routines.perms(session, c);
        OnCallRoutineController.requireWork(c, p);
        long now = clock.getAsLong();
        Long retry = searches.reserve(OnCallRoutineController.userKey(session), now);
        if (retry != null) {
            return OnCallRoutineController.tooMany("RATE_LIMITED", Msg.t(
                    "Kişi arama sınırına ulaşıldı: dakikada en çok " + SEARCHES_PER_MINUTE + " arama. " + retry
                            + " saniye sonra yeniden deneyin.",
                    "Person search limit reached: at most " + SEARCHES_PER_MINUTE + " searches per minute. Try again in " + retry
                            + " seconds."), retry);
        }
        return OnCallRoutineController.ok(shares.search(q, p.me()));
    }

    // ── Z3 — gelen kutusu + gördüm ───────────────────────────────────────────────────────────

    @GetMapping("/inbox")
    public ResponseEntity<Map<String, Object>> inbox(@RequestParam(value = "status", required = false) String status,
                                                     HttpSession session) {
        permissionService.require(session, OnCallRoutineController.R_READ, "view");
        Long me = OnCallRoutineController.userId(session);
        Map<String, Object> data = shares.inbox(me, "unseen".equals(status));
        if (data.get("items") instanceof List<?> items) {
            for (Object o : items) {
                if (o instanceof Map<?, ?> m && m.get("team_id") instanceof Long teamId) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> mm = (Map<String, Object>) m;
                    mm.put("can_open", canOpen(session, permissionService, teamId));
                }
            }
        }
        return OnCallRoutineController.ok(data);
    }

    /**
     * Gelen kutusu satırı açılabilir mi — rutin OKUMA kapısının ({@code readable}) aynısı: okuma izni + kendi kapsam (paylaşım /
     * 7/24 yok) + MODÜL GÖRÜNÜRLÜĞÜ ({@link OnCallRoutineVisibility}; yalnız kurum geneli görüntüleyici gizli takımı da okur —
     * okuma kapısı onu da geçirir). Satır açılamıyorsa istemci "Aç" bağlantısı çizmez. Görünürlük {@code canRead}'in
     * içindedir (readable kapısıyla aynı kural, tek kaynak) — burada ikinci kez denetlenmez.
     */
    static boolean canOpen(HttpSession session, PermissionService ps, Long teamId) {
        return OnCallRoutineController.canRead(session, ps, teamId);
    }

    @PostMapping("/shares/seen")
    public ResponseEntity<Map<String, Object>> seen(@RequestBody Map<String, Object> body, HttpSession session) {
        permissionService.require(session, OnCallRoutineController.R_READ, "view");
        Long me = OnCallRoutineController.userId(session);
        List<Long> ids = new ArrayList<>();
        if (body.get("ids") instanceof List<?> raw) {
            if (raw.size() > MAX_SEEN_IDS) {
                throw OnCallRoutineErrors.field("ids", "Tek seferde en çok " + MAX_SEEN_IDS + " bildirim işaretlenebilir.",
                        "At most " + MAX_SEEN_IDS + " notifications can be marked at a time.");
            }
            for (Object o : raw) ids.add(OnCallRoutineController.longField(o, "ids"));
        }
        Long problemId = OnCallRoutineController.longField(body.get("problem_id"), "problem_id");
        if (ids.isEmpty() && problemId == null) {
            throw OnCallRoutineErrors.field("ids", "İşaretlenecek bildirim seçilmedi.", "No notification was chosen to mark.");
        }
        int n = shares.markSeen(me, ids, problemId);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("seen", n);
        data.put("unseen", me == null ? 0 : shares.countUnseen(me));
        return OnCallRoutineController.ok(data);
    }

    // ── Z5 — yanıtlar ────────────────────────────────────────────────────────────────────────

    @GetMapping("/problems/{id}/comments")
    public ResponseEntity<Map<String, Object>> comments(@PathVariable Long id, HttpSession session) {
        ProblemCtx pc = routines.problemCtx(id, session, false);
        Map<String, Object> data = shares.comments(pc.pr(), pc.p().me());
        data.put("can_write", pc.p().canWork());
        return OnCallRoutineController.ok(data);
    }

    @PostMapping("/problems/{id}/comments")
    public ResponseEntity<Map<String, Object>> addComment(@PathVariable Long id, @RequestBody Map<String, Object> body,
                                                          HttpSession session) {
        ProblemCtx pc = routines.problemCtx(id, session, true);
        Map<String, Object> comment = shares.addComment(pc.pr(), body.get("body"), OnCallRoutineController.actor(session), pc.c(),
                pc.p().me());
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("comment", comment);
        return OnCallRoutineController.ok(data);
    }

    @DeleteMapping("/problems/{id}/comments/{commentId}")
    public ResponseEntity<Map<String, Object>> deleteComment(@PathVariable Long id, @PathVariable Long commentId,
                                                             HttpSession session) {
        ProblemCtx pc = routines.problemCtx(id, session, true);
        shares.deleteComment(pc.pr(), commentId, OnCallRoutineController.actor(session), pc.c());
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("deleted", true);
        return OnCallRoutineController.ok(data);
    }

    // ── Z4 — sorumlu ─────────────────────────────────────────────────────────────────────────

    @PutMapping("/problems/{id}/assignee")
    public ResponseEntity<Map<String, Object>> assign(@PathVariable Long id, @RequestBody Map<String, Object> body,
                                                      HttpSession session) {
        ProblemCtx pc = routines.problemCtx(id, session, true);
        int version = OnCallRoutineController.intField(body.get("version"), "version", true);
        Long assignee = null;
        if (ME.equals(body.get("user_id"))) {
            // "Kendime ata": üye listesini okumadan oturumdaki kişi (sunucu yine takım üyeliğini denetler)
            assignee = OnCallRoutineController.userId(session);
            if (assignee == null) throw OnCallRoutineErrors.assigneeNotMember();
        } else if (body.get("user_id") != null) {
            assignee = UserPublicIds.resolve(userPublicIds, body.get("user_id"), session);
            if (assignee == null) throw OnCallRoutineErrors.assigneeNotMember();
        }
        ProblemRow updated = shares.assign(pc.pr(), version, assignee, OnCallRoutineController.actor(session), pc.c(), pc.p());
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("problem", svc.problemWire(pc.c(), pc.p(), updated));
        return OnCallRoutineController.ok(data);
    }
}
