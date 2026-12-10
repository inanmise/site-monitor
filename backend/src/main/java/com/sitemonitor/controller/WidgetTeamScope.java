package com.sitemonitor.controller;

import com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException;
import com.sitemonitor.service.UserPreferencesService;
import com.sitemonitor.util.Msg;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/**
 * Kişisel Panom kutu kapsamının sunucu tarafı (R3 öneri 9, 2026-12-10): {@code ?team=1,2} parametresi kutunun verisini
 * bu takımlara DARALTIR. Asla genişletmez: istenen takımlardan oturumun göremediği her biri sessizce düşer (yanıtta yalnız
 * SAYISI — {@code scope_dropped}); hiçbiri kalmazsa veri boş döner ve {@code scope_teams} boş listedir (istemci "bu
 * takımlara erişiminiz yok" der, asla yeşil "sorun yok" demez). Parametre yoksa uç bugünkü gibi davranır (bayt bayt).
 */
public final class WidgetTeamScope {

    private WidgetTeamScope() {}

    /** {@code team} parametresi → en çok {@link UserPreferencesService#MAX_SCOPE_TEAMS} takım; boş/null = kapsam yok (null). */
    public static List<Long> parse(String raw) {
        if (raw == null || raw.isBlank()) return null;
        if (raw.length() > 400) throw invalid();
        List<Long> out = new ArrayList<>();
        for (String part : raw.split(",")) {
            String p = part.trim();
            if (p.isEmpty()) continue;
            if (!p.matches("\\d{1,18}")) throw invalid();
            long id = Long.parseLong(p);
            if (id < 1) throw invalid();
            if (!out.contains(id)) out.add(id);
        }
        if (out.isEmpty()) return null;
        if (out.size() > UserPreferencesService.MAX_SCOPE_TEAMS) {
            throw new FieldValidationException("team", Msg.t(
                    "En çok " + UserPreferencesService.MAX_SCOPE_TEAMS + " takım seçilebilir.",
                    "At most " + UserPreferencesService.MAX_SCOPE_TEAMS + " teams can be selected."));
        }
        return out;
    }

    /** İstenen takımlardan görülebilenler (sıra korunur). */
    public static List<Long> visible(List<Long> requested, Predicate<Long> canView) {
        List<Long> out = new ArrayList<>();
        for (Long id : requested) if (canView.test(id)) out.add(id);
        return out;
    }

    /** Görüş takım listesi + "tümünü görür" bayrağı → takım görülebilir mi. */
    public static Predicate<Long> byList(boolean seesAll, Collection<Long> viewTeams) {
        return id -> seesAll || (viewTeams != null && viewTeams.contains(id));
    }

    /** Yanıta kapsam bilgisini ekler. */
    public static void annotate(Map<String, Object> out, List<Long> requested, List<Long> effective) {
        out.put("scope_teams", effective);
        out.put("scope_dropped", requested.size() - effective.size());
    }

    private static FieldValidationException invalid() {
        return new FieldValidationException("team", Msg.t("Geçersiz takım kapsamı.", "Invalid team scope."));
    }
}
