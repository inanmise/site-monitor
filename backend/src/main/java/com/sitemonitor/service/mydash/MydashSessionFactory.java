package com.sitemonitor.service.mydash;

import com.sitemonitor.controller.SessionScope;
import com.sitemonitor.model.AppUser;
import com.sitemonitor.model.Team;
import com.sitemonitor.service.UserService;
import com.sitemonitor.service.access.TeamAccessGrantService;
import com.sitemonitor.service.noc.NocOperatorService;
import jakarta.servlet.http.HttpSession;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * Kişinin giriş oturumundaki kapsam özniteliklerini bellekteki bir oturuma yazar (P-D, 2026-12-25) — sabah özeti
 * uçlarla AYNI yardımcılardan geçsin diye. {@code AuthController.populateSession} ile aynı kurallar: rol, takım kapsamı
 * ({@code viewTeamIds} / {@code manageTeamIds} yalnız kısıtlıysa, {@code memberTeamIds} her zaman), 7/24 operatörlüğü
 * ve takım erişim paylaşımı. Paylaşım okunamazsa oturum paylaşımsız kalır (dar taraf).
 */
@Slf4j
@Component
public class MydashSessionFactory {

    private final UserService userService;

    @Autowired(required = false)
    private NocOperatorService nocOperators;

    @Autowired(required = false)
    private TeamAccessGrantService teamGrants;

    public MydashSessionFactory(UserService userService) {
        this.userService = userService;
    }

    void setNocOperators(NocOperatorService s) { this.nocOperators = s; }
    void setTeamGrants(TeamAccessGrantService s) { this.teamGrants = s; }

    /** Kişinin kapsamını taşıyan yeni bellek oturumu. */
    public HttpSession forUser(AppUser u) {
        MydashUserSession s = new MydashUserSession(u.getId());
        s.setAttribute("authenticated", Boolean.TRUE);
        s.setAttribute("username", u.getUsername());
        s.setAttribute("displayName", displayName(u));
        s.setAttribute("userId", u.getId());
        s.setAttribute("systemRole", u.getSystemRole());
        s.setAttribute("teamId", u.getTeamId());
        String teamName = u.getTeamId() == null ? null
                : userService.findTeamById(u.getTeamId()).map(Team::getName).orElse(null);
        s.setAttribute("teamName", teamName);
        List<Long> view = userService.computeViewTeamIds(u);
        if (view != null) s.setAttribute("viewTeamIds", new ArrayList<>(view));
        List<Long> manage = userService.computeManageTeamIds(u);
        if (manage != null) s.setAttribute("manageTeamIds", new ArrayList<>(manage));
        List<Long> member = userService.computeMemberTeamIds(u);
        s.setAttribute("memberTeamIds", new ArrayList<>(member == null ? List.<Long>of() : member));
        if (nocOperators != null) {
            try {
                List<Long> teams = nocOperators.operatorTeamsOf(u.getId());
                if (teams != null && !teams.isEmpty()) {
                    s.setAttribute(SessionScope.ATTR_NOC_OPERATOR, Boolean.TRUE);
                    s.setAttribute(SessionScope.ATTR_NOC_TEAM_IDS, new ArrayList<>(teams));
                }
            } catch (RuntimeException e) {
                log.debug("Sabah özeti: 7/24 operatörlüğü okunamadı (user={}): {}", u.getId(), e.getClass().getSimpleName());
            }
        }
        if (teamGrants != null) {
            try { teamGrants.sync(s); } catch (RuntimeException e) {
                log.debug("Sabah özeti: erişim paylaşımı okunamadı (user={}): {}", u.getId(), e.getClass().getSimpleName());
            }
        }
        return s;
    }

    static String displayName(AppUser u) {
        if (u.getDisplayName() != null && !u.getDisplayName().isBlank()) return u.getDisplayName();
        String full = ((u.getFirstName() != null ? u.getFirstName() : "") + " "
                + (u.getLastName() != null ? u.getLastName() : "")).trim();
        return !full.isEmpty() ? full : u.getUsername();
    }
}
