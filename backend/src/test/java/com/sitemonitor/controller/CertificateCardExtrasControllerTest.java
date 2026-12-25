package com.sitemonitor.controller;

import com.sitemonitor.config.GlobalExceptionHandler;
import com.sitemonitor.repository.CertificateInventoryRepository;
import com.sitemonitor.service.CertificateCardExtrasService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * {@code GET /api/certificates/shared} ve {@code /card-extras} kapsam kuralı (2026-12-25, test boşluğu incelemesi — iki
 * uçta hiç test yoktu). Kural {@code /api/certificates} ile aynı: global görüntüleyici ve 7/24 operatörü tüm envanteri
 * görür ({@code scope = null}); diğerleri görüş takımları + erişim paylaşımlarının (birincil VEYA UG) alan adlarını.
 * Kapsam dışı bir alan adının paylaşılan sertifika penceresi 403 döner ve servis hiç çağrılmaz.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class CertificateCardExtrasControllerTest {

    @Mock CertificateCardExtrasService extras;
    @Mock CertificateInventoryRepository inventoryRepo;

    private MockMvc mvc;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        mvc = MockMvcBuilders.standaloneSetup(new CertificateCardExtrasController(extras, inventoryRepo))
                .setControllerAdvice(new GlobalExceptionHandler(mock(ObjectProvider.class)))
                .build();
        when(extras.sharedDetail(any(), any())).thenReturn(Map.of("fingerprint", "AA"));
        when(extras.forDomains(any())).thenReturn(Map.of());
        when(inventoryRepo.findDomainsForTeams(anyCollection())).thenAnswer(inv -> {
            List<String> out = new ArrayList<>();
            for (Object t : (java.util.Collection<?>) inv.getArgument(0)) {
                if (Long.valueOf(5L).equals(t)) out.add("mine.example.com");
                if (Long.valueOf(9L).equals(t)) out.add("shared.example.com");
            }
            return out;
        });
    }

    private static MockHttpSession user(List<Long> viewTeams) {
        MockHttpSession s = new MockHttpSession();
        s.setAttribute("systemRole", "USER");
        s.setAttribute("username", "kisi");
        s.setAttribute("viewTeamIds", viewTeams);
        return s;
    }

    @Test
    @DisplayName("kapsamlı kullanıcı kendi takımının alanını açar — servis yalnız kapsamla çağrılır")
    void scopedUserOwnDomain() throws Exception {
        mvc.perform(get("/api/certificates/shared").param("domain", "mine.example.com").session(user(List.of(5L))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.fingerprint").value("AA"));
        verify(extras).sharedDetail(eq("mine.example.com"), eq(Set.of("mine.example.com")));
    }

    @Test
    @DisplayName("başka takımın alanı → 403, servis çağrılmaz (eşlerin adları sızmaz)")
    void otherTeamsDomainForbidden() throws Exception {
        mvc.perform(get("/api/certificates/shared").param("domain", "other.example.com").session(user(List.of(5L))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.success").value(false));
        verify(extras, never()).sharedDetail(any(), any());
    }

    @Test
    @DisplayName("görüş takımı olmayan oturum hiçbir alanı göremez (boş kapsam, IN () üretilmez)")
    void noTeamsSeesNothing() throws Exception {
        mvc.perform(get("/api/certificates/shared").param("domain", "mine.example.com").session(user(List.of())))
                .andExpect(status().isForbidden());
        verify(inventoryRepo, never()).findDomainsForTeams(anyCollection());
        mvc.perform(get("/api/certificates/card-extras").session(user(List.of())))
                .andExpect(status().isOk());
        verify(extras).forDomains(eq(Set.of()));
    }

    @Test
    @DisplayName("erişim paylaşımı (VIEW) paylaşan takımın alanını açar")
    void grantOpensSharedTeamsDomain() throws Exception {
        MockHttpSession s = user(List.of(5L));
        s.setAttribute(SessionScope.ATTR_GRANT_VIEW, new ArrayList<>(List.of(9L)));
        mvc.perform(get("/api/certificates/shared").param("domain", "shared.example.com").session(s))
                .andExpect(status().isOk());
        verify(extras).sharedDetail(eq("shared.example.com"), eq(Set.of("mine.example.com", "shared.example.com")));
    }

    @Test
    @DisplayName("global görüntüleyici ve 7/24 operatörü kapsam kısıtı olmadan okur (scope = null)")
    void globalViewerAndNocOperatorUnscoped() throws Exception {
        MockHttpSession audit = new MockHttpSession();
        audit.setAttribute("systemRole", "AUDIT");
        mvc.perform(get("/api/certificates/shared").param("domain", "any.example.com").session(audit))
                .andExpect(status().isOk());
        MockHttpSession noc = user(List.of(5L));
        noc.setAttribute(SessionScope.ATTR_NOC_OPERATOR, true);
        mvc.perform(get("/api/certificates/card-extras").session(noc))
                .andExpect(status().isOk());
        verify(extras).sharedDetail(eq("any.example.com"), isNull());
        verify(extras).forDomains(isNull());
        verify(inventoryRepo, never()).findDomainsForTeams(anyCollection());
    }

    @Test
    @DisplayName("card-extras kapsamlı kullanıcıda görüş takımlarının alanlarıyla daraltılır")
    void cardExtrasScoped() throws Exception {
        mvc.perform(get("/api/certificates/card-extras").session(user(List.of(5L))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));
        verify(extras).forDomains(eq(Set.of("mine.example.com")));
    }
}
