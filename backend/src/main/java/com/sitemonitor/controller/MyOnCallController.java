package com.sitemonitor.controller;

import com.sitemonitor.config.GlobalExceptionHandler;
import com.sitemonitor.model.OnCallReminderPref;
import com.sitemonitor.model.Team;
import com.sitemonitor.repository.OnCallReminderPrefRepository;
import com.sitemonitor.repository.TeamRepository;
import com.sitemonitor.service.AuditService;
import com.sitemonitor.service.oncall.OnCallService;
import com.sitemonitor.service.oncall.OnCallStartReminderService;
import com.sitemonitor.util.Msg;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * "Nöbetlerim" — kişinin KENDİ nöbet dilimleri + kişisel başlangıç hatırlatması tercihi (İ3 §12, 2026-12-03).
 *
 * <p>Yalnız oturum sahibinin kendi dilimleri döner (başka kişinin nöbeti, telefon, e-posta, kullanıcı kimliği YOK); takım adı
 * yalnız kişinin çizelgesinde / yer değiştirmesinde yer aldığı takımlar için. Hesap haftalık nöbet bildirimiyle aynı
 * ({@link OnCallService#personalSlots}). Hatırlatma varsayılan KAPALI; tercih yalnız gönderilen alanlarla değişir.
 */
@RestController
@RequestMapping("/api/me/oncall")
@RequiredArgsConstructor
public class MyOnCallController {

    private static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'").withZone(ZoneOffset.UTC);
    static final int DEFAULT_DAYS = 60;

    private final OnCallService onCall;
    private final OnCallReminderPrefRepository prefs;
    private final TeamRepository teams;
    private final AuditService auditService;

    @GetMapping
    public ResponseEntity<Map<String, Object>> mine(@RequestParam(required = false) String days, HttpSession session) {
        Long userId = requireUser(session);
        int d = parseDays(days);
        Instant now = Instant.now();
        OnCallService.PersonalTimeline tl = onCall.personalSlots(userId, now, now.plus(Duration.ofDays(d)));
        Set<Long> teamIds = new LinkedHashSet<>();
        for (OnCallService.PersonalSlot s : tl.slots()) teamIds.add(s.teamId());
        Map<Long, String> names = new HashMap<>();
        if (!teamIds.isEmpty()) for (Team t : teams.findAllById(teamIds)) names.put(t.getId(), t.getName());
        List<Map<String, Object>> rows = new ArrayList<>();
        for (OnCallService.PersonalSlot s : tl.slots()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("team_id", s.teamId());
            m.put("team_name", names.get(s.teamId()));
            m.put("starts_at", ISO.format(s.start()));
            m.put("ends_at", ISO.format(s.end()));
            m.put("override", s.override());
            m.put("in_progress", s.inProgress());
            rows.add(m);
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("days", d);
        data.put("from", ISO.format(now));
        data.put("slots", rows);
        data.put("truncated", tl.truncated());
        data.put("reminder", reminderDto(prefs.findById(userId).orElse(null)));
        data.put("reminder_minutes", OnCallStartReminderService.MINUTES);
        return ResponseEntity.ok(Map.of("success", true, "data", data));
    }

    @PutMapping("/reminder")
    public ResponseEntity<Map<String, Object>> saveReminder(@RequestBody Map<String, Object> body, HttpSession session,
                                                            HttpServletRequest request) {
        Long userId = requireUser(session);
        if (body == null) body = Map.of();
        OnCallReminderPref p = prefs.findById(userId).orElse(null);
        OnCallReminderPref next = new OnCallReminderPref();
        next.setUserId(userId);
        next.setEnabled(p != null && Boolean.TRUE.equals(p.getEnabled()));
        next.setMinutesBefore(p == null ? 60 : p.getMinutesBefore());
        next.setPush(p == null || Boolean.TRUE.equals(p.getPush()));
        next.setMail(p != null && Boolean.TRUE.equals(p.getMail()));
        if (body.containsKey("enabled")) next.setEnabled(bool(body.get("enabled"), "enabled"));
        if (body.containsKey("push")) next.setPush(bool(body.get("push"), "push"));
        if (body.containsKey("mail")) next.setMail(bool(body.get("mail"), "mail"));
        if (body.containsKey("minutes_before")) {
            Object raw = body.get("minutes_before");
            Integer m = raw instanceof Number n && n.doubleValue() == Math.floor(n.doubleValue()) ? n.intValue() : null;
            if (m == null || !OnCallStartReminderService.MINUTES.contains(m)) {
                throw new GlobalExceptionHandler.FieldValidationException("minutes_before", Msg.t(
                        "Hatırlatma zamanı listedeki değerlerden biri olmalı: " + OnCallStartReminderService.MINUTES + " dakika",
                        "The reminder time must be one of the listed values: " + OnCallStartReminderService.MINUTES + " minutes"));
            }
            next.setMinutesBefore(m);
        }
        if (Boolean.TRUE.equals(next.getEnabled()) && !Boolean.TRUE.equals(next.getPush()) && !Boolean.TRUE.equals(next.getMail())) {
            throw new GlobalExceptionHandler.FieldValidationException("channels", Msg.t(
                    "Hatırlatmayı açmak için en az bir kanal seçin (push ya da e-posta)",
                    "Choose at least one channel (push or e-mail) to turn the reminder on"));
        }
        boolean changed = p == null
                ? Boolean.TRUE.equals(next.getEnabled()) || !next.getMinutesBefore().equals(60)
                        || !Boolean.TRUE.equals(next.getPush()) || Boolean.TRUE.equals(next.getMail())
                : !(next.getEnabled().equals(p.getEnabled()) && next.getMinutesBefore().equals(p.getMinutesBefore())
                        && next.getPush().equals(p.getPush()) && next.getMail().equals(p.getMail()));
        if (!changed) return ResponseEntity.ok(Map.of("success", true, "changed", false, "data", reminderDto(p)));
        next.setUpdatedAt(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC).format(Instant.now()));
        OnCallReminderPref saved = prefs.save(next);
        auditService.recordAction("USER_ONCALL_REMINDER_SAVE", session, request, "USER", String.valueOf(userId),
                "{\"enabled\":" + saved.getEnabled() + ",\"minutes_before\":" + saved.getMinutesBefore()
                        + ",\"push\":" + saved.getPush() + ",\"mail\":" + saved.getMail() + "}");
        return ResponseEntity.ok(Map.of("success", true, "changed", true, "data", reminderDto(saved)));
    }

    private static Map<String, Object> reminderDto(OnCallReminderPref p) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("enabled", p != null && Boolean.TRUE.equals(p.getEnabled()));
        m.put("minutes_before", p == null || p.getMinutesBefore() == null ? 60 : p.getMinutesBefore());
        m.put("push", p == null || Boolean.TRUE.equals(p.getPush()));
        m.put("mail", p != null && Boolean.TRUE.equals(p.getMail()));
        return m;
    }

    private static boolean bool(Object raw, String field) {
        if (raw instanceof Boolean b) return b;
        throw new GlobalExceptionHandler.FieldValidationException(field, Msg.t(
                "Bu alan açık / kapalı (true / false) olmalı", "This field must be on / off (true / false)"));
    }

    private static int parseDays(String raw) {
        if (raw == null || raw.isBlank()) return DEFAULT_DAYS;
        try {
            int d = Integer.parseInt(raw.trim());
            if (d >= 1 && d <= OnCallService.PERSONAL_MAX_DAYS) return d;
        } catch (NumberFormatException ignored) { /* aşağıda alan hatası */ }
        throw new GlobalExceptionHandler.FieldValidationException("days", Msg.t(
                "Gün sayısı 1 ile " + OnCallService.PERSONAL_MAX_DAYS + " arasında bir tam sayı olmalı",
                "The number of days must be a whole number between 1 and " + OnCallService.PERSONAL_MAX_DAYS));
    }

    private static Long requireUser(HttpSession session) {
        if (session.getAttribute("username") == null) throw new SecurityException("Authentication required");
        Object id = session.getAttribute("userId");
        if (id instanceof Number n) return n.longValue();
        if (id != null) {
            try { return Long.parseLong(id.toString()); } catch (NumberFormatException ignored) { /* aşağıda */ }
        }
        throw new SecurityException(Msg.t("Oturum kullanıcısı belirlenemedi; yeniden giriş yapın",
                "The session user could not be determined; sign in again"));
    }
}
