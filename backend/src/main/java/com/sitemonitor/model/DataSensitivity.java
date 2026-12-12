package com.sitemonitor.model;

import java.util.List;
import java.util.Locale;

/**
 * Envanter kaydının taşıdığı verinin hassasiyeti (2026-12-12, kuantum geçişi paket G3). Kodlar KALICI (veritabanı, CSV,
 * API); {@code null} = belirtilmemiş. "Şimdi topla, sonra çöz" (harvest-now-decrypt-later) riskinin bir girdisi: kuantum
 * sonrası anahtar değişimi olmayan bir uçtan bugün kaydedilen trafik yıllar sonra çözülebilir — verinin gizlilik ömrü
 * uzunsa (GİZLİ / ÇOK GİZLİ) öncelik yükselir. Yönlendirme DEĞİL, iş verisidir: paylaşımla (EDIT) yazan da değiştirebilir.
 */
public final class DataSensitivity {

    public static final String PUBLIC = "PUBLIC";
    public static final String INTERNAL = "INTERNAL";
    public static final String CONFIDENTIAL = "CONFIDENTIAL";
    public static final String SECRET = "SECRET";

    /** Düşükten yükseğe, sıra kalıcı (UI {@code pqc.sens.<KOD>}). */
    public static final List<String> VALUES = List.of(PUBLIC, INTERNAL, CONFIDENTIAL, SECRET);

    /** API / CSV alan adı. */
    public static final String FIELD = "data_sensitivity";

    private DataSensitivity() {}

    /** Yüksek hassasiyet: GİZLİ ya da ÇOK GİZLİ (HNDL riskinin hassasiyet koşulu). */
    public static boolean high(String code) {
        return CONFIDENTIAL.equals(code) || SECRET.equals(code);
    }

    /**
     * Ham değer → kod. Boş / null → {@code null} (belirtilmemiş). Kodun kendisi (harf duyarsız) ya da Türkçe / İngilizce
     * etiket kabul edilir (Genel / Public, İç / Internal, Gizli / Confidential, Çok gizli / Secret). Tanınmayan değer
     * {@link IllegalArgumentException}. Doğrusal, ≤ 64 karakter bakılır.
     */
    public static String normalize(String raw) {
        if (raw == null) return null;
        String t = raw.trim();
        if (t.isEmpty()) return null;
        if (t.length() > 64) throw new IllegalArgumentException("data_sensitivity");
        String k = fold(t);
        return switch (k) {
            case "public", "genel" -> PUBLIC;
            case "internal", "ic" -> INTERNAL;
            case "confidential", "gizli" -> CONFIDENTIAL;
            case "secret", "cokgizli" -> SECRET;
            default -> throw new IllegalArgumentException("data_sensitivity");
        };
    }

    /** Türkçe harfleri katlar, boşluk / alt çizgi / tire / nokta atar. */
    static String fold(String s) {
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case 'İ', 'I', 'ı', 'i' -> b.append('i');
                case 'Ç', 'ç' -> b.append('c');
                case 'Ğ', 'ğ' -> b.append('g');
                case 'Ö', 'ö' -> b.append('o');
                case 'Ş', 'ş' -> b.append('s');
                case 'Ü', 'ü' -> b.append('u');
                case ' ', '_', '-', '.', '\t' -> { }
                default -> b.append(Character.toLowerCase(c));
            }
        }
        return b.toString().toLowerCase(Locale.ROOT);
    }
}
