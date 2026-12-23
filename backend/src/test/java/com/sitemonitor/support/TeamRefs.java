package com.sitemonitor.support;

import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;

/**
 * Takım etkisini ölçen H2 testleri için: yeni açılan bir takımın id'sine bağlı YABANCI satırları siler.
 *
 * <p>Neden: aynı Spring test bağlamını paylaşan bazı testler (işlem dışında, {@code NOT_SUPPORTED}) satırlarını kalıcı
 * yazar ve sabit bir takım id'si kullanır (ör. {@code setTeamId(1L)}). Takım kimliği sırası küçük sayılardan
 * başladığından, sonra koşan bir testin "boş" diye açtığı takım o id'yi alabilir; takım etkisi önizlemesi o zaman
 * takımı boş saymaz (2026-12-23, PR #293 CI: {@code TeamAdminHeartbeatTest}). Hangi testin önce koştuğu çatallar
 * arasında değişebildiği için bu bir sıra bağımlılığıdır, uygulama hatası değil.</p>
 *
 * <p>Silme, çağıran testin KENDİ işlemi içinde koşar ({@code @DataJpaTest} varsayılanı): test sonunda geri alınır,
 * paylaşılan bağlamdaki diğer testlerin satırlarına dokunmaz. Kolonlar katalogdan okunur ({@code TEAM_ID},
 * {@code UG_TEAM_ID}, {@code OWNER_TEAM_ID}); yeni bir tablo eklenince ayrıca güncellemek gerekmez.</p>
 */
public final class TeamRefs {

    private static final String COLUMNS_SQL = "SELECT c.TABLE_NAME, c.COLUMN_NAME FROM INFORMATION_SCHEMA.COLUMNS c "
            + "JOIN INFORMATION_SCHEMA.TABLES t ON t.TABLE_SCHEMA = c.TABLE_SCHEMA AND t.TABLE_NAME = c.TABLE_NAME "
            + "WHERE c.TABLE_SCHEMA = CURRENT_SCHEMA AND t.TABLE_TYPE = 'BASE TABLE' "
            + "AND c.COLUMN_NAME IN ('TEAM_ID', 'UG_TEAM_ID', 'OWNER_TEAM_ID') AND c.TABLE_NAME <> 'TEAMS'";

    private TeamRefs() { }

    /** Verilen takım id'lerine bağlı satırları (takım satırının kendisi hariç) siler; dönen değer silinen satır sayısı. */
    public static int clear(JdbcTemplate jdbc, Long... teamIds) {
        if (teamIds == null || teamIds.length == 0) return 0;
        List<Map<String, Object>> cols = jdbc.queryForList(COLUMNS_SQL);
        int deleted = 0;
        for (Map<String, Object> c : cols) {
            String table = String.valueOf(c.get("TABLE_NAME"));
            String column = String.valueOf(c.get("COLUMN_NAME"));
            for (Long id : teamIds) {
                if (id == null) continue;
                try {
                    deleted += jdbc.update("DELETE FROM \"" + table + "\" WHERE \"" + column + "\" = ?", id);
                } catch (DataAccessException ignored) {
                    // tür uyuşmazlığı vb. — o tablo bu testin ölçtüğü etkiye girmez
                }
            }
        }
        return deleted;
    }
}
