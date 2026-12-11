package com.sitemonitor.controller;

import com.sitemonitor.config.GlobalExceptionHandler.CodedForbiddenException;
import com.sitemonitor.service.oncallroutine.OnCallRoutineReportCodes;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpSession;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Nöbet rutini yönetici panosunun kapsam matrisi (Paket D, 2026-12-11): global yönetici ve AUDIT hepsini (null), kapsamlı
 * yönetici kendi görünüm takımlarını görür; TEAM_ADMIN, USER ve 7/24 operatörü (rolü değişmez) 403 alır. Erişim paylaşımı
 * ve 7/24 hiçbir zaman genişletmez.
 */
class OnCallRoutineReportControllerScopeTest {

    static MockHttpSession session(String role, List<Long> view) {
        MockHttpSession s = new MockHttpSession();
        s.setAttribute("systemRole", role);
        if (view != null) s.setAttribute("viewTeamIds", view);
        return s;
    }

    @Test
    @DisplayName("global yönetici ve AUDIT → tüm takımlar (null)")
    void globalViewers() {
        assertThat(OnCallRoutineReportController.managerTeams(session("ADMIN", null))).isNull();
        assertThat(OnCallRoutineReportController.managerTeams(session("AUDIT", null))).isNull();
    }

    @Test
    @DisplayName("kapsamlı yönetici → yalnız kendi görünüm takımları; paylaşım / 7/24 eklenmez")
    void scopedAdmin() {
        MockHttpSession s = session("ADMIN", List.of(3L, 5L));
        s.setAttribute("grantViewTeamIds", List.of(9L));
        s.setAttribute("nocOperator", Boolean.TRUE);
        assertThat(OnCallRoutineReportController.managerTeams(s)).isEqualTo(Set.of(3L, 5L));
    }

    @Test
    @DisplayName("TEAM_ADMIN, USER, 7/24 operatörü → 403 ROUTINE_MANAGER_FORBIDDEN")
    void othersForbidden() {
        for (String role : List.of("TEAM_ADMIN", "USER")) {
            MockHttpSession s = session(role, List.of(3L));
            s.setAttribute("nocOperator", Boolean.TRUE);
            assertThatThrownBy(() -> OnCallRoutineReportController.managerTeams(s))
                    .isInstanceOf(CodedForbiddenException.class)
                    .satisfies(e -> assertThat(((CodedForbiddenException) e).getCode()).isEqualTo("ROUTINE_MANAGER_FORBIDDEN"));
        }
        assertThat(OnCallRoutineReportCodes.ERROR_CODES).contains("ROUTINE_MANAGER_FORBIDDEN");
    }
}
