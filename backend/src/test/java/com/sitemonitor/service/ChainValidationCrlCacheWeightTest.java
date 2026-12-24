package com.sitemonitor.service;

import com.github.benmanes.caffeine.cache.Cache;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.cert.X509v2CRLBuilder;
import org.bouncycastle.cert.jcajce.JcaX509CRLConverter;
import org.bouncycastle.operator.ContentSigner;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigInteger;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.cert.X509CRL;
import java.util.Date;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CRL önbelleği BAYT bütçesiyle sınırlı (2026-12-24 güvenlik incelemesi): eskiden yalnız kayıt sayısı (200)
 * sınırlıydı ve tek liste 5 MB olabildiği için büyük listeler heap'i doldurabiliyordu.
 */
class ChainValidationCrlCacheWeightTest {

    private static KeyPair ca;

    @BeforeAll
    static void keys() throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(1024);
        ca = kpg.generateKeyPair();
    }

    private static ChainValidationService service(int maxSize, int maxMb) {
        ChainValidationService s = new ChainValidationService();
        ReflectionTestUtils.setField(s, "crlCacheMaxSize", maxSize);
        ReflectionTestUtils.setField(s, "crlCacheMaxMb", maxMb);
        ReflectionTestUtils.setField(s, "crlCacheTtlHours", 1);
        s.init();
        return s;
    }

    @SuppressWarnings("unchecked")
    private static Cache<String, X509CRL> cache(ChainValidationService s) {
        return (Cache<String, X509CRL>) ReflectionTestUtils.getField(s, "crlCache");
    }

    /** {@code entries} iptal kaydı taşıyan imzalı liste (büyük liste = çok kayıt). */
    private static X509CRL crl(int entries) throws Exception {
        X509v2CRLBuilder b = new X509v2CRLBuilder(new X500Name("CN=Weight CA"), new Date());
        b.setNextUpdate(new Date(System.currentTimeMillis() + 86_400_000L));
        Date when = new Date();
        for (int i = 0; i < entries; i++) {
            b.addCRLEntry(BigInteger.valueOf(1_000_000L + i), when,
                    org.bouncycastle.asn1.x509.CRLReason.keyCompromise);
        }
        ContentSigner signer = new JcaContentSignerBuilder("SHA256WithRSA").build(ca.getPrivate());
        return new JcaX509CRLConverter().getCRL(b.build(signer));
    }

    @Test
    @DisplayName("büyük listeler bayt bütçesini aşamaz: ağırlık = DER × katsayı, toplam ≤ bütçe")
    void largeCrlsStayWithinByteBudget() throws Exception {
        ChainValidationService s = service(200, 16);
        X509CRL big = crl(30_000);
        int der = big.getEncoded().length;
        long weightOne = (long) der * ChainValidationService.CRL_HEAP_FACTOR;
        assertThat(weightOne).as("test listesi bütçenin anlamlı bir payı olmalı").isGreaterThan(4L * 1024 * 1024);

        for (int i = 0; i < 40; i++) cache(s).put("http://crl" + i + ".example.com/x.crl", big);

        long[] stats = s.crlCacheStats();
        long budget = 16L * 1024 * 1024;
        assertThat(stats[1]).as("toplam ağırlık").isBetween(1L, budget);
        assertThat(stats[0]).as("kayıt sayısı bütçeye sığanla sınırlı").isLessThanOrEqualTo(budget / weightOne);
    }

    @Test
    @DisplayName("küçük listelerde kayıt sayısı sınırı (crl-max-size) korunur")
    void smallCrlsKeepEntryLimit() throws Exception {
        ChainValidationService s = service(50, 64);
        X509CRL tiny = crl(0);
        for (int i = 0; i < 300; i++) cache(s).put("http://tiny" + i + ".example.com/x.crl", tiny);
        long[] stats = s.crlCacheStats();
        assertThat(stats[0]).isBetween(1L, 50L);
        assertThat(stats[1]).isLessThanOrEqualTo(64L * 1024 * 1024);
    }

    @Test
    @DisplayName("crl-max-size 0 ya da bütçe 0 → hiçbir şey önbelleklenmez (eski 0 davranışı)")
    void zeroMeansNoCache() throws Exception {
        X509CRL tiny = crl(0);
        ChainValidationService noSize = service(0, 64);
        cache(noSize).put("http://a.example.com/x.crl", tiny);
        assertThat(noSize.crlCacheStats()[0]).isZero();

        ChainValidationService noBudget = service(200, 0);
        cache(noBudget).put("http://a.example.com/x.crl", tiny);
        assertThat(noBudget.crlCacheStats()[0]).isZero();
    }

    @Test
    @DisplayName("ağırlık kuralı: taban, katsayı, okunamayan kodlama en kötü durum, taşma yok")
    void weightRule() throws Exception {
        X509CRL tiny = crl(0);
        int der = tiny.getEncoded().length;
        assertThat(ChainValidationService.crlWeight(tiny, 1)).isEqualTo(der * ChainValidationService.CRL_HEAP_FACTOR);
        assertThat(ChainValidationService.crlWeight(tiny, 10_000_000)).isEqualTo(10_000_000);
        assertThat(ChainValidationService.crlWeight(null, 1))
                .isEqualTo(5 * 1024 * 1024 * ChainValidationService.CRL_HEAP_FACTOR);

        ChainValidationService huge = service(200, Integer.MAX_VALUE);
        assertThat(huge.crlCacheBudgetBytes())
                .isEqualTo(ChainValidationService.CRL_CACHE_MAX_MB_CAP * 1024L * 1024L);
    }
}
