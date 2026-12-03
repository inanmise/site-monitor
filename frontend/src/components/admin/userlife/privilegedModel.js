/**
 * Ayrıcalıklı erişim panosu (Y2 §11, 2026-12-03) — saf kurallar. Sunucu: `GET /api/admin/privileged-access`
 * (`PrivilegedAccessService.snapshot`). Bölüm kodları kalıcı ve sunucunun `SECTIONS` listesiyle aynı sırada
 * (`userLifecycleModel.test.js` Java listesini okur).
 */

export const PRIV_SECTIONS = Object.freeze([
  'global_admins', 'scoped_admins', 'audit', 'bootstrap', 'widened_roles', 'sql_playground', 'secret_reveal',
  'noc_operators', 'write_grants', 'local_accounts',
])

/** Kişi satırı olan bölümler (diğerleri: rol satırı / paylaşım satırı). */
export const PERSON_SECTIONS = Object.freeze(PRIV_SECTIONS.filter((s) => s !== 'widened_roles' && s !== 'write_grants'))

const fold = (s) => String(s ?? '').toLocaleLowerCase('tr')

/** Arama: kişi (ad / kullanıcı adı / e-posta / takım), rol satırı (rol / kaynak), paylaşım (takımlar / alıcı). */
export function rowMatches(section, row, q) {
  const needle = fold(q).trim()
  if (!needle) return true
  if (section === 'widened_roles') return [row.role, row.resource, row.action].some((v) => fold(v).includes(needle))
  if (section === 'write_grants') {
    return [row.owner_team_name, row.grantee_team_name, row.grantee_user_name, row.level].some((v) => fold(v).includes(needle))
  }
  const teams = Array.isArray(row.teams) ? row.teams.map((x) => x.team_name) : []
  return [row.display_name, row.username, row.email, ...teams].some((v) => fold(v).includes(needle))
}

/** Görünür bölümler: süzgeç (tek bölüm) + arama. Boş bölüm arama varken gizlenir. */
export function visibleSections(panel, { section = '', q = '' } = {}) {
  const secs = panel?.sections || {}
  return PRIV_SECTIONS
    .filter((s) => !section || s === section)
    .map((s) => ({ key: s, rows: (Array.isArray(secs[s]) ? secs[s] : []).filter((r) => rowMatches(s, r, q)) }))
    .filter((x) => !q || x.rows.length > 0)
}

/** Süresiz (bitiş tarihi olmayan) yazma paylaşımı sayısı. */
export function permanentGrantCount(panel) {
  const list = panel?.sections?.write_grants
  return Array.isArray(list) ? list.filter((g) => g?.permanent || !g?.expires_at).length : 0
}

/** Sunucunun bölgesiz UTC anı (yyyy-MM-ddTHH:mm:ss) → gg.aa.yyyy; yoksa ''. */
export function shortDay(iso) {
  if (!iso || typeof iso !== 'string' || iso.length < 10) return ''
  const d = iso.slice(0, 10)
  return /^\d{4}-\d{2}-\d{2}$/.test(d) ? `${d.slice(8, 10)}.${d.slice(5, 7)}.${d.slice(0, 4)}` : ''
}

/**
 * Excel satırları (başlık + veri). Sütunlar: bölüm, kullanıcı adı, ad, rol, kaynak, etkin, son giriş, ayrıntı.
 * Bilinmeyen değer boş hücre; bölüm adı çevrilmiş (`priv.sec.<code>`).
 */
export function privilegedSheetRows(panel, t) {
  const header = [t('priv.col.section'), t('priv.col.username'), t('priv.col.name'), t('priv.col.role'), t('priv.col.source'),
    t('priv.col.active'), t('priv.col.lastLogin'), t('priv.col.detail')]
  const out = [header]
  const secs = panel?.sections || {}
  for (const s of PRIV_SECTIONS) {
    const rows = Array.isArray(secs[s]) ? secs[s] : []
    for (const r of rows) {
      if (s === 'widened_roles') {
        out.push([t(`priv.sec.${s}`), '', '', r.role || '', '', '', '', `${r.resource || ''}.${r.action || ''} · ${t('priv.activeUsers', r.active_users ?? 0)}`])
      } else if (s === 'write_grants') {
        const who = r.grantee_user_name || r.grantee_team_name || ''
        const exp = r.expires_at ? shortDay(r.expires_at) : t('priv.noExpiry')
        out.push([t(`priv.sec.${s}`), '', who, '', '', '', '', `${r.owner_team_name || ''} · ${t(`access.level.${r.level}`)} · ${exp}`])
      } else {
        const teams = r.all_teams ? t('priv.allTeams') : (Array.isArray(r.teams) ? r.teams.map((x) => x.team_name || '').join('; ') : '')
        out.push([t(`priv.sec.${s}`), r.username || '', r.display_name || '', r.system_role || '',
          r.auth_source === 'LDAP' ? 'AD' : t('priv.local'), r.active === false ? t('priv.no') : t('priv.yes'),
          r.never_logged_in ? t('priv.neverLoggedIn') : shortDay(r.last_login_at), teams])
      }
    }
  }
  return out
}
