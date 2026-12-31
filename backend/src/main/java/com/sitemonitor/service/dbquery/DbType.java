package com.sitemonitor.service.dbquery;

import java.util.Locale;

/**
 * Desteklenen veritabanı türleri (2026-10-31). Adlar kalıcıdır ({@code db_connection_profiles.db_type}).
 * {@code MYSQL} (2026-12-24, V-B) = MySQL ve MariaDB; MariaDB Connector/J sürücüsüyle bağlanılır.
 */
public enum DbType {
    ORACLE(1521), MSSQL(1433), POSTGRESQL(5432), MYSQL(3306);

    private final int defaultPort;

    DbType(int defaultPort) { this.defaultPort = defaultPort; }

    public int defaultPort() { return defaultPort; }

    /** Büyük-küçük harf duyarsız; {@code MARIADB} = {@link #MYSQL}; bilinmeyen / boş → null. */
    public static DbType parse(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String u = raw.trim().toUpperCase(Locale.ROOT);
        if (u.equals("MARIADB")) return MYSQL;
        try {
            return valueOf(u);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
