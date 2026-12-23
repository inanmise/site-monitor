package com.sitemonitor.service;

import com.sitemonitor.dto.CertListQuery;
import com.sitemonitor.dto.CertificateDto;
import com.sitemonitor.model.CertificateInventory;
import com.sitemonitor.model.LatestCheck;
import com.sitemonitor.model.TlsProfile;
import com.sitemonitor.repository.AlertThresholdRepository;
import com.sitemonitor.repository.CertificateCheckRepository;
import com.sitemonitor.repository.CertificateInventoryRepository;
import com.sitemonitor.repository.LatestCheckRepository;
import com.sitemonitor.repository.TeamRepository;
import com.sitemonitor.repository.TlsGradeChangeRepository;
import com.sitemonitor.repository.TlsGradeStatusRepository;
import com.sitemonitor.repository.TlsProfileRepository;
import com.sitemonitor.service.tlsgrade.TlsGradeService;
import com.sitemonitor.service.tlsgrade.TlsVersionsView;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * TLS notunun liste yolu (2026-10-10): {@code getAllLatest} notu TEK toplu profil okumasıyla yazar (satır başına sorgu
 * yok), Tüm Sertifikalar tablosu not süzgeci / facet / sıralama sunar, notsuz satırda alanlar yanıta hiç girmez.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class CertificateServiceTlsGradeTest {

    @Mock CertificateCheckRepository checkRepo;
    @Mock LatestCheckRepository latestRepo;
    @Mock CertificateCheckerService checkerService;
    @Mock MaintenanceService maintenanceService;
    @Mock CertificateInventoryRepository inventoryRepo;
    @Mock TeamRepository teamRepo;
    @Mock AlertThresholdRepository alertThresholdRepo;
    @Mock ActivityLogService activityLog;
    @Mock TlsProfileRepository profileRepo;
    @Mock TlsGradeStatusRepository statusRepo;
    @Mock TlsGradeChangeRepository changeRepo;

    private CertificateService service;
    private final List<CertificateInventory> inventory = new ArrayList<>();
    private final List<LatestCheck> latest = new ArrayList<>();
    private final List<TlsProfile> profiles = new ArrayList<>();

    @BeforeEach
    void setUp() {
        service = new CertificateService(checkRepo, latestRepo, checkerService, maintenanceService,
                inventoryRepo, new ObjectMapper(), teamRepo, alertThresholdRepo, activityLog);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "self", service);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "tlsGradeService",
                new TlsGradeService(profileRepo, statusRepo, changeRepo));
        when(checkerService.deserializeSan(any())).thenAnswer(i -> {
            String json = i.getArgument(0);
            return json == null ? Collections.emptyList() : List.of(json.replaceAll("[\\[\\]\"]", ""));
        });
        when(alertThresholdRepo.findFirstByActiveTrue()).thenReturn(Optional.empty());
        when(inventoryRepo.findByActiveTrueOrderByDomainAsc()).thenAnswer(i -> inventory);
        when(latestRepo.findByDomainIn(anyCollection())).thenAnswer(i -> latest);
        when(teamRepo.findAllById(any())).thenReturn(List.of());
        when(profileRepo.findByDomainIn(anyCollection())).thenAnswer(i -> profiles);
        when(statusRepo.findAllById(any())).thenReturn(List.of());

        add("aplus.example.com", p -> { }, false);
        add("tls10.example.com", p -> p.setTls10(TlsProfile.YES), false);
        add("expired.example.com", p -> { }, false);
        latest.get(2).setDaysRemaining(-1);
        add("pending.example.com", null, false);
        add("upload-key", p -> { }, true);
    }

    private void add(String domain, java.util.function.Consumer<TlsProfile> profile, boolean manual) {
        CertificateInventory inv = new CertificateInventory();
        inv.setId((long) (inventory.size() + 1));
        inv.setDomain(domain);
        inv.setActive(true);
        inv.setTeamId(1L);
        if (manual) inv.setCertSource(CertificateInventory.SOURCE_MANUAL);
        inventory.add(inv);
        LatestCheck c = new LatestCheck();
        c.setDomain(domain);
        c.setStatus("valid");
        c.setDaysRemaining(100);
        c.setSan("[\"" + domain + "\"]");
        c.setTrustStatus("TRUSTED");
        c.setChainStatus("VALID");
        c.setRevocationStatus("VALID");
        c.setPublicKeyAlgorithm("EC");
        c.setPublicKeySize(256);
        c.setSignatureAlgorithm("SHA256withECDSA");
        c.setTlsVersion("TLSv1.2");
        c.setCipherSuite("TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256");
        c.setHstsStatus("ENABLED");
        c.setHstsPolicy("{\"max_age\":31536000}");
        c.setCheckedAt("2026-10-10T08:00:00");
        latest.add(c);
        if (profile != null) {
            TlsProfile p = new TlsProfile();
            p.setDomain(domain);
            p.setStatus(TlsProfile.STATUS_OK);
            p.setTls13(TlsProfile.YES);
            p.setTls12(TlsProfile.YES);
            p.setTls11(TlsProfile.NO);
            p.setTls10(TlsProfile.NO);
            p.setOcspStapling(TlsProfile.YES);
            p.setWeakCipher(TlsProfile.NO);
            profile.accept(p);
            profiles.add(p);
        }
    }

    private static String grade(List<CertificateDto> rows, String domain) {
        return rows.stream().filter(r -> r.getDomain().equals(domain)).findFirst().orElseThrow().getTlsGrade();
    }

    @Test
    @DisplayName("getAllLatest notu yazar; profil TEK toplu sorguyla okunur; elle yüklenen satır notsuz")
    void listRowsCarryGrade() {
        List<CertificateDto> rows = service.getAllLatest();
        assertThat(grade(rows, "aplus.example.com")).isEqualTo("A+");
        assertThat(grade(rows, "tls10.example.com")).isEqualTo("B");
        assertThat(grade(rows, "expired.example.com")).isEqualTo("F");
        assertThat(grade(rows, "pending.example.com")).isEqualTo("A");
        assertThat(grade(rows, "upload-key")).isNull();
        CertificateDto tls10 = rows.stream().filter(r -> r.getDomain().equals("tls10.example.com")).findFirst().orElseThrow();
        assertThat(tls10.getTlsGradeReasons()).containsExactly("TLS10_ENABLED");
        verify(profileRepo, times(1)).findByDomainIn(anyCollection());
        verify(statusRepo, times(1)).findAllById(any());
    }

    @Test
    @DisplayName("Not süzgeci + facet (kendi boyutu hariç) + 'none'; sıralama artan = sorunlu önce")
    @SuppressWarnings("unchecked")
    void filterFacetSort() {
        Map<String, Object> res = service.getPaginated(new CertListQuery(1, 50, "domain", "asc", "", "", "", "", "", false,
                null, "", "", "", "B"), null);
        List<CertificateDto> data = (List<CertificateDto>) res.get("data");
        assertThat(data).extracting(CertificateDto::getDomain).containsExactly("tls10.example.com");
        Map<String, Integer> grades = (Map<String, Integer>) ((Map<String, Object>) res.get("facets")).get("grades");
        assertThat(grades).containsEntry("A+", 1).containsEntry("A", 1).containsEntry("B", 1).containsEntry("F", 1)
                .containsEntry("none", 1).containsEntry("C", 0);

        Map<String, Object> none = service.getPaginated(new CertListQuery(1, 50, "domain", "asc", "", "", "", "", "", false,
                null, "", "", "", "none"), null);
        assertThat((List<CertificateDto>) none.get("data")).extracting(CertificateDto::getDomain).containsExactly("upload-key");

        Map<String, Object> bogus = service.getPaginated(new CertListQuery(1, 50, "domain", "asc", "", "", "", "", "", false,
                null, "", "", "", "Z"), null);
        assertThat((List<CertificateDto>) bogus.get("data")).as("tanınmayan değer = süzgeç yok").hasSize(5);

        Map<String, Object> sorted = service.getPaginated(new CertListQuery(1, 50, "tls_grade", "asc", "", "", "", "", "", false,
                null, "", "", "", ""), null);
        assertThat((List<CertificateDto>) sorted.get("data")).extracting(CertificateDto::getDomain)
                .containsExactly("expired.example.com", "tls10.example.com", "pending.example.com", "aplus.example.com", "upload-key");
    }

    @Test
    @DisplayName("Notsuz satırda TLS alanları JSON'a hiç girmez (yanıt bugünküyle aynı)")
    void absentFieldsNotSerialized() throws Exception {
        CertificateDto row = service.getAllLatest().stream().filter(r -> r.getDomain().equals("upload-key")).findFirst().orElseThrow();
        String json = new ObjectMapper().writeValueAsString(row);
        assertThat(json).doesNotContain("tls_grade");
        CertificateDto graded = service.getAllLatest().stream().filter(r -> r.getDomain().equals("aplus.example.com")).findFirst().orElseThrow();
        String gj = new ObjectMapper().writeValueAsString(graded);
        assertThat(gj).contains("\"tls_grade\":\"A+\"").doesNotContain("tls_grade_reasons").doesNotContain("tls_grade_drop");
    }

    @Test
    @DisplayName("CSV: tls_grade sütunu; varsayılan sütun sırası değişmedi (yeni sütunlar sonda)")
    void csvColumn() {
        String csv = service.exportCsv(new CertListQuery(1, 50, "domain", "asc", "", "", "", "", "", false, null, "", "", "", "B"),
                null, List.of("domain", "tls_grade", "tls_grade_reasons"));
        assertThat(csv).contains("tls10.example.com,B,TLS10_ENABLED");
        String all = service.exportCsv(new CertListQuery(1, 50, "domain", "asc", "", "", "", "", "", false, null, "", "", "", ""),
                null, List.of());
        String header = all.lines().findFirst().orElseThrow();
        assertThat(header).startsWith("domain,issuer,subject")
                .endsWith("error,tls_grade,tls_grade_reasons,pqc_level,pqc_reasons,tls10,tls11,tls12,tls13,tls_negotiated");
    }
    private LatestCheck lc(String domain) {
        return latest.stream().filter(c -> c.getDomain().equals(domain)).findFirst().orElseThrow();
    }

    @Test
    @DisplayName("Kuantum (paket C): satır seviyesi + nedenleri; virgüllü süzgeç, facet (sıfırlar dahil, kendi boyutu hariç), sıralama, CSV")
    @SuppressWarnings("unchecked")
    void pqcLevelFilterFacetSortCsv() {
        // aplus: zincir Chrome'a bağlı P-256 CA → CRITICAL
        lc("aplus.example.com").setChromeP256Ca("AFFECTED");
        lc("aplus.example.com").setPqKeyExchange("SUPPORTED");
        lc("aplus.example.com").setTls13Supported(true);
        // tls10: TLS 1.3 yok → RISK
        lc("tls10.example.com").setChromeP256Ca("OK");
        lc("tls10.example.com").setTls13Supported(false);
        // expired: hazır, yaprak RSA → READY
        lc("expired.example.com").setChromeP256Ca("OK");
        lc("expired.example.com").setPqKeyExchange("SUPPORTED");
        lc("expired.example.com").setTls13Supported(true);
        lc("expired.example.com").setPublicKeyAlgorithm("RSA");
        lc("expired.example.com").setPublicKeySize(2048);
        // pending: ölçülmedi → UNKNOWN (asla hazır sayılmaz)
        // upload-key: yüklenen sertifika, özel PKI → NOT_APPLICABLE
        lc("upload-key").setVia("upload");
        lc("upload-key").setChromeP256Ca("PRIVATE");

        List<CertificateDto> rows = service.getAllLatest();
        java.util.function.Function<String, CertificateDto> row = d -> rows.stream().filter(r -> r.getDomain().equals(d)).findFirst().orElseThrow();
        assertThat(row.apply("aplus.example.com").getPqcLevel()).isEqualTo("CRITICAL");
        assertThat(row.apply("aplus.example.com").getPqcReasons()).containsExactly("CHROME_P256_CA", "LEAF_P256");
        assertThat(row.apply("tls10.example.com").getPqcLevel()).isEqualTo("RISK");
        assertThat(row.apply("expired.example.com").getPqcLevel()).isEqualTo("READY");
        assertThat(row.apply("expired.example.com").getPqcReasons()).as("nedensiz satırda alan yok").isNull();
        assertThat(row.apply("pending.example.com").getPqcLevel()).isEqualTo("UNKNOWN");
        assertThat(row.apply("upload-key").getPqcLevel()).isEqualTo("NOT_APPLICABLE");

        Map<String, Object> res = service.getPaginated(new CertListQuery(1, 50, "domain", "asc", "", "", "", "", "", false,
                null, "", "", "", "", "critical, risk ,bogus"), null);
        assertThat((List<CertificateDto>) res.get("data")).extracting(CertificateDto::getDomain)
                .containsExactly("aplus.example.com", "tls10.example.com");
        Map<String, Integer> pqc = (Map<String, Integer>) ((Map<String, Object>) res.get("facets")).get("pqc");
        assertThat(pqc.keySet()).containsExactly("CRITICAL", "RISK", "PARTIAL", "READY", "UNKNOWN", "NOT_APPLICABLE");
        assertThat(pqc).containsEntry("CRITICAL", 1).containsEntry("RISK", 1).containsEntry("PARTIAL", 0)
                .containsEntry("READY", 1).containsEntry("UNKNOWN", 1).containsEntry("NOT_APPLICABLE", 1);

        Map<String, Object> bogus = service.getPaginated(new CertListQuery(1, 50, "domain", "asc", "", "", "", "", "", false,
                null, "", "", "", "", "bogus"), null);
        assertThat((List<CertificateDto>) bogus.get("data")).as("tanınmayan değer = süzgeç yok").hasSize(5);

        Map<String, Object> sorted = service.getPaginated(new CertListQuery(1, 50, "pqc", "asc", "", "", "", "", "", false,
                null, "", "", "", "", ""), null);
        assertThat((List<CertificateDto>) sorted.get("data")).extracting(CertificateDto::getDomain)
                .containsExactly("aplus.example.com", "tls10.example.com", "expired.example.com", "pending.example.com", "upload-key");

        String csv = service.exportCsv(new CertListQuery(1, 50, "domain", "asc", "", "", "", "", "", false, null, "", "", "", "",
                "CRITICAL"), null, List.of("domain", "pqc_level", "pqc_reasons"));
        assertThat(csv).contains("aplus.example.com,CRITICAL,CHROME_P256_CA|LEAF_P256").doesNotContain("tls10.example.com");
    }

    private static CertificateDto byDomain(List<CertificateDto> rows, String domain) {
        return rows.stream().filter(r -> r.getDomain().equals(domain)).findFirst().orElseThrow();
    }

    private static CertListQuery tlsQuery(String sortBy, String filterTls) {
        return new CertListQuery(1, 50, sortBy, "asc", "", "", "", "", "", false, null, "", "", "", "", "", filterTls);
    }

    @Test
    @DisplayName("Desteklenen TLS sürümleri: profil satıra yazılır (tek toplu okuma); profilsiz = PENDING; elle yüklenen satırda alan yok")
    void listRowsCarryTlsVersions() {
        List<CertificateDto> rows = service.getAllLatest();
        CertificateDto aplus = byDomain(rows, "aplus.example.com");
        assertThat(aplus.getTlsVersions()).containsEntry("1.0", "off").containsEntry("1.1", "off").containsEntry("1.2", "on")
                .containsEntry("1.3", "on").containsEntry("status", "OK").containsEntry("ocsp", "on").containsEntry("weak_cipher", "off");
        assertThat(aplus.getTlsNegotiated()).isEqualTo("1.2");
        assertThat(aplus.getTlsVersions()).as("şifre takımı liste satırında değil (pencere ayrıntısında)")
                .doesNotContainKey(TlsVersionsView.CONFLICT);
        assertThat(aplus.getTlsVersionsUnreadable()).isNull();
        assertThat(byDomain(rows, "tls10.example.com").getTlsVersions()).containsEntry("1.0", "on");
        assertThat(byDomain(rows, "pending.example.com").getTlsVersions()).containsExactly(Map.entry("status", "PENDING"));
        assertThat(byDomain(rows, "pending.example.com").getTlsNegotiated()).isEqualTo("1.2");
        CertificateDto manual = byDomain(rows, "upload-key");
        assertThat(manual.getTlsVersions()).isNull();
        assertThat(manual.getTlsNegotiated()).isNull();
        assertThat(manual.getTlsVersionsUnreadable()).isNull();
        verify(profileRepo, times(1)).findByDomainIn(anyCollection());
    }

    @Test
    @DisplayName("Son kontrolü başarısız (notsuz) satır da sürümleri taşır; profil okuması hata verirse alan yazılmaz (henüz ölçülmedi DENMEZ)")
    void tlsVersionsWhenUngradedOrReadFails() {
        lc("expired.example.com").setStatus("error");
        lc("expired.example.com").setTlsVersion(null);
        lc("expired.example.com").setCipherSuite(null);
        List<CertificateDto> rows = service.getAllLatest();
        CertificateDto err = byDomain(rows, "expired.example.com");
        assertThat(err.getTlsVersions()).containsEntry("1.3", "on");
        assertThat(err.getTlsNegotiated()).isNull();

        when(profileRepo.findByDomainIn(anyCollection())).thenThrow(new RuntimeException("tablo yok"));
        List<CertificateDto> failed = service.getAllLatest();
        assertThat(byDomain(failed, "aplus.example.com").getTlsVersions()).isNull();
        assertThat(byDomain(failed, "pending.example.com").getTlsVersions()).isNull();
        assertThat(byDomain(failed, "aplus.example.com").getTlsNegotiated()).as("anlaşılan sürüm profilden bağımsız").isEqualTo("1.2");
        assertThat(byDomain(failed, "aplus.example.com").getTlsGrade()).as("not yine hesaplanır").isNotNull();
        assertThat(byDomain(failed, "aplus.example.com").getTlsVersionsUnreadable()).as("arayüz 'okunamadı' der").isTrue();
        assertThat(byDomain(failed, "pending.example.com").getTlsVersionsUnreadable()).isTrue();
        assertThat(byDomain(failed, "upload-key").getTlsVersionsUnreadable()).as("elle yüklenen satıra uygulanmaz").isNull();
    }

    @Test
    @DisplayName("Profil okunamazsa: 'bilinmiyor' süzgecine / facet'ine girmez, ayrı 'tls_unreadable' sayılır")
    @SuppressWarnings("unchecked")
    void unreadableIsNotUnknown() {
        when(profileRepo.findByDomainIn(anyCollection())).thenThrow(new RuntimeException("tablo yok"));
        Map<String, Object> res = service.getPaginated(tlsQuery("domain", "unknown"), null);
        assertThat((List<CertificateDto>) res.get("data")).as("okunamayan satır 'ölçülmedi' sayılmaz").isEmpty();
        Map<String, Object> facets = (Map<String, Object>) res.get("facets");
        Map<String, Integer> facet = (Map<String, Integer>) facets.get("tls_versions");
        assertThat(facet).containsEntry("unknown", 0).containsEntry("legacy_on", 0);
        assertThat(facets).containsEntry("tls_unreadable", 4);
    }

    @Test
    @DisplayName("Profil 'kapalı' der ama son bağlantı o sürümü kullandı: bilinmiyor + çelişki; hiçbir süzgeç onu iyi saymaz")
    @SuppressWarnings("unchecked")
    void profileConflictsWithLastConnection() {
        profiles.stream().filter(p -> p.getDomain().equals("aplus.example.com")).findFirst().orElseThrow()
                .setTls12(TlsProfile.NO);
        CertificateDto aplus = byDomain(service.getAllLatest(), "aplus.example.com");
        assertThat(aplus.getTlsVersions()).containsEntry("1.2", "unknown").containsEntry(TlsVersionsView.CONFLICT, List.of("1.2"));
        Map<String, Object> only13 = service.getPaginated(tlsQuery("domain", "tls13_only"), null);
        assertThat((List<CertificateDto>) only13.get("data")).as("çelişen satır 'yalnız 1.3' sayılmaz").isEmpty();
    }

    @Test
    @DisplayName("TLS sürümü süzgeci + facet (kendi boyutu hariç, sıfırlar dahil) + sıralama + CSV (sona eklenen sütunlar)")
    @SuppressWarnings("unchecked")
    void tlsVersionsFilterFacetSortCsv() {
        Map<String, Object> legacy = service.getPaginated(tlsQuery("domain", "legacy_on"), null);
        assertThat((List<CertificateDto>) legacy.get("data")).extracting(CertificateDto::getDomain).containsExactly("tls10.example.com");
        Map<String, Integer> facet = (Map<String, Integer>) ((Map<String, Object>) legacy.get("facets")).get("tls_versions");
        assertThat(facet.keySet()).containsExactly("legacy_on", "no_tls13", "tls13_only", "unknown");
        assertThat(facet).containsEntry("legacy_on", 1).containsEntry("no_tls13", 0).containsEntry("tls13_only", 0)
                .containsEntry("unknown", 1);
        assertThat((Map<String, Object>) legacy.get("facets")).containsEntry("tls_unreadable", 0);

        Map<String, Object> unknown = service.getPaginated(tlsQuery("domain", "unknown"), null);
        assertThat((List<CertificateDto>) unknown.get("data")).extracting(CertificateDto::getDomain)
                .as("elle yüklenen satır 'bilinmiyor' sayılmaz").containsExactly("pending.example.com");

        Map<String, Object> bogus = service.getPaginated(tlsQuery("domain", "bogus"), null);
        assertThat((List<CertificateDto>) bogus.get("data")).as("tanınmayan değer = süzgeç yok").hasSize(5);

        // Başka süzgeç (TLS notu B) facet'i daraltır; TLS sürümü boyutu kendisi hariç sayılır
        Map<String, Object> gradeB = service.getPaginated(new CertListQuery(1, 50, "domain", "asc", "", "", "", "", "", false,
                null, "", "", "", "B", "", "unknown"), null);
        assertThat((List<CertificateDto>) gradeB.get("data")).isEmpty();
        Map<String, Integer> gradeFacet = (Map<String, Integer>) ((Map<String, Object>) gradeB.get("facets")).get("tls_versions");
        assertThat(gradeFacet).containsEntry("legacy_on", 1).containsEntry("unknown", 0);

        Map<String, Object> sorted = service.getPaginated(tlsQuery("tls_versions", ""), null);
        assertThat((List<CertificateDto>) sorted.get("data")).extracting(CertificateDto::getDomain)
                .containsExactly("tls10.example.com", "aplus.example.com", "expired.example.com", "pending.example.com", "upload-key");

        String csv = service.exportCsv(tlsQuery("domain", ""), null,
                List.of("domain", "tls10", "tls11", "tls12", "tls13", "tls_negotiated"));
        assertThat(csv).contains("tls10.example.com,on,off,on,on,1.2")
                .contains("pending.example.com,unknown,unknown,unknown,unknown,1.2")
                .contains("upload-key,,,,,");
        String filtered = service.exportCsv(tlsQuery("domain", "legacy_on"), null, List.of("domain"));
        assertThat(filtered.lines().toList()).containsExactly("domain", "tls10.example.com");
    }

    @Test
    @DisplayName("JSON: profilsiz satırda status=PENDING; elle yüklenen satırda tls_versions / tls_negotiated hiç yok")
    void tlsVersionsJson() throws Exception {
        List<CertificateDto> rows = service.getAllLatest();
        String pending = new ObjectMapper().writeValueAsString(byDomain(rows, "pending.example.com"));
        assertThat(pending).contains("\"tls_versions\":{\"status\":\"PENDING\"}").contains("\"tls_negotiated\":\"1.2\"");
        String manual = new ObjectMapper().writeValueAsString(byDomain(rows, "upload-key"));
        assertThat(manual).doesNotContain("tls_versions").doesNotContain("tls_negotiated");
        assertThat(pending).as("şifre takımı liste yükünde yok").doesNotContain("tls_negotiated_cipher")
                .doesNotContain("tls_versions_unreadable");
    }
}
