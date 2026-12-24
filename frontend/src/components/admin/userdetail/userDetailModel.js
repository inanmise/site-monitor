import { fold, groupResources, indexGrants, mergeCatalog, cellKey } from '../permissions/permissionModel.js'
import { relTime } from '../useractivity/uactModel.js'

/**
 * Kullanıcı ayrıntısı — saf veri modeli (2026-09-27 yeniden tasarım). Ağ yok, DOM yok; bileşenler yalnız okur.
 * Veri kaynakları DEĞİŞMEDİ: kullanıcı satırı (`/admin/users/search`), üyelik izi, eskalasyon kayıtları, yetki matrisi,
 * push açıklaması ve `USER` denetim geçmişi.
 */

/** "Uzun süredir girmemiş" eşiği (gün) — UserManager / AdminOverviewService.DORMANT_DAYS ile aynı. */
export const DORMANT_DAYS = 90

/** Görünen ad: display_name → ad + soyad → kullanıcı adı. */
export function fullNameOf(user) {
  const joined = [user?.first_name, user?.last_name].filter(Boolean).join(' ')
  return (user?.display_name || joined || user?.username || '').trim() || String(user?.id ?? '')
}

/** Sunucu zamanı (UTC, çoğu kez sonek yok) → ms; çözülemezse null. */
export function parseAt(iso) {
  if (!iso) return null
  const s = /[zZ]|[+-]\d\d:?\d\d$/.test(iso) ? iso : `${iso}Z`
  const ms = Date.parse(s)
  return Number.isFinite(ms) ? ms : null
}

/** Son giriş durumu: hiç girmemiş / uyuyan (90+ gün) / göreli süre. */
export function signInState(user, now = Date.now()) {
  if (!user?.last_login_at) return { never: true, dormant: false, rel: null }
  const at = parseAt(user.last_login_at)
  const dormant = at != null && now - at >= DORMANT_DAYS * 86_400_000
  return { never: false, dormant, rel: relTime(user.last_login_at, now) }
}

/**
 * LDAP alan kilidi anahtarı → alan etiketi (i18n anahtarı). Sıra KANONİK — backend `LdapFieldLocks.FIELDS` ile aynı;
 * `locked_field_keys` bu sırayla gelir ve ekranlar bu sırayla çizer.
 */
export const FIELD_LABEL_KEYS = {
  display_name: 'usr.formDisplay',
  email: 'usr.formEmail',
  employee_id: 'usr.formEmployeeId',
  first_name: 'usr.formFirstName',
  last_name: 'usr.formLastName',
  title: 'usr.colTitle',
  phone: 'usr.colPhone',
  department: 'usr.colDept',
  company_level: 'usr.formCompanyLevel',
  mudurluk: 'usr.colMudurluk',
  manager: 'usr.colManager',
}
export const LDAP_FIELD_KEYS = Object.keys(FIELD_LABEL_KEYS)

/** Kullanıcı satırındaki kilitli AD alanları — bilinmeyen anahtar atılır, kanonik sıra korunur. */
export function lockedFieldsOf(user) {
  const raw = Array.isArray(user?.locked_field_keys) ? user.locked_field_keys : []
  return LDAP_FIELD_KEYS.filter((k) => raw.includes(k))
}

/**
 * Etkin kilitler — satırın taşıdığı bayraklar, önem sırasıyla. `unlockKey`: UserManager'daki kilit açma
 * işleyicisinin anahtarı (perm → unlock, role → roleUnlock, org → orgRoleUnlock, team → teamUnlock).
 * Ardından LDAP alan kilitleri (2026-09-30): alan başına `{ key: 'field:<k>', field: k }` — kilit açma sunucu ucu
 * `POST /admin/users/{id}/field-unlock` (yalnız global yönetici).
 */
export function locksOf(user) {
  return [
    user?.permanent_lock && { key: 'perm', severe: true },
    user?.role_locked && { key: 'role', severe: false },
    user?.org_role_locked && { key: 'org', severe: false },
    user?.team_locked && { key: 'team', severe: false },
    ...lockedFieldsOf(user).map((k) => ({ key: `field:${k}`, field: k, severe: false })),
  ].filter(Boolean)
}

/** Kullanıcı satırındaki takım kimlikleri (birincil dâhil, tekil). */
export function teamIdsOf(user) {
  const ids = user?.team_ids ?? user?.teamIds ?? []
  const set = new Set(ids.map(Number))
  if (user?.team_id != null) set.add(Number(user.team_id))
  return Array.from(set)
}

/**
 * Etkin yetkiler — rolün (resource, action) çiftleri, yetki matrisinin kendi modeliyle (aynı birleştirme ve grup sırası).
 * ADMIN rolü kilitlidir: sunucu kuralı gereği her hücre açıktır (Yetki Yönetimi ekranıyla aynı okuma).
 * Dönen: `{ groups: [[grup, [{ resource_key, group, actions: [{ key, granted }] }]]], granted, total }`.
 */
export function effectivePermissions(matrix, role) {
  if (!matrix) return null
  const resources = mergeCatalog(matrix.catalog)
  const grants = indexGrants(matrix.grants)
  const locked = role === 'ADMIN'
  let granted = 0
  let total = 0
  const rows = resources.map((r) => {
    const actions = r.actions.map((a) => {
      const on = locked || grants.get(cellKey(role, r.resource_key, a)) === true
      total++
      if (on) granted++
      return { key: a, granted: on }
    })
    return { resource_key: r.resource_key, group: r.group, actions }
  })
  return { groups: groupResources(rows), granted, total, locked }
}

/** Arama + "yalnız verilenler" süzgeci; boş kalan gruplar düşer. */
export function filterPermissions(perms, { query = '', onlyGranted = true, t } = {}) {
  if (!perms) return []
  const q = fold(query)
  const out = []
  for (const [group, rows] of perms.groups) {
    const kept = rows.filter((r) => {
      if (onlyGranted && !r.actions.some((a) => a.granted)) return false
      if (!q) return true
      const hay = [r.resource_key, t?.(`perm.res.${r.resource_key}`), t?.(`perm.group.${group}`)]
      return hay.some((s) => fold(s).includes(q))
    })
    if (kept.length) out.push([group, kept])
  }
  return out
}

/** Denetim olay türü → rozet tonu (`ev-*`; Değişiklik Geçmişi ile aynı sınıflama). */
export function eventKind(action) {
  const a = String(action || '')
  if (a.endsWith('CREATE') || a.endsWith('MEMBER_ADD')) return 'ev-create'
  if (a.endsWith('DELETE') || a.endsWith('MEMBER_REMOVE') || a === 'ACCOUNT_LOCKED') return 'ev-delete'
  if (a.endsWith('UPDATE') || a.includes('UNLOCK') || a.includes('RESET') || a.includes('SYNC') || a.includes('PASSWORD')) return 'ev-edit'
  return 'ev-other'
}

function parseChanges(raw) {
  if (!raw) return null
  try { const o = JSON.parse(raw); return o && typeof o === 'object' && !Array.isArray(o) ? o : null } catch { return null }
}
function isDiffShape(obj) {
  const vals = Object.values(obj)
  return vals.length > 0 && vals.every((v) => v && typeof v === 'object' && !Array.isArray(v) && ('from' in v || 'to' in v))
}

/** Değer → metin (evet/hayır/boş dâhil). */
export function formatValue(t, v) {
  if (v === true) return t('ng.histYes')
  if (v === false) return t('ng.histNo')
  if (v === null || v === undefined || v === '') return t('ng.histEmptyValue')
  if (Array.isArray(v)) return v.join(', ')
  if (typeof v === 'object') return JSON.stringify(v)
  return String(v)
}

/** Alan adı → etiket (`hist.f.*`); bilinmeyen alan ham adıyla (kaybolmaz). */
export function fieldLabel(t, f) {
  const k = `hist.f.${f}`
  const s = t(k)
  return s === k ? f : s
}

/** Eylem etiketi (`hist.act.*`); yeni bir olay türü sessizce kaybolmasın diye ham adın okunur hâli. */
export function actionLabel(t, a) {
  const k = `hist.act.${a}`
  const s = t(k)
  return s === k ? String(a || '').toLowerCase().replace(/_/g, ' ') : s
}

/** Geçmiş satırı modeli: özet çipleri (en çok `limit`) + tam açılım verisi (fark ya da anlık görüntü). */
export function changeModel(row, t, limit = 4) {
  const parsed = parseChanges(row?.changes)
  const diff = parsed && isDiffShape(parsed) ? parsed : null
  const all = diff
    ? Object.entries(diff).map(([f, c]) => {
      const from = formatValue(t, c?.from)
      const to = formatValue(t, c?.to)
      return { key: f, label: fieldLabel(t, f), diff: true, from, to, full: `${fieldLabel(t, f)}: ${from} → ${to}` }
    })
    : parsed ? Object.keys(parsed).map((f) => ({ key: f, label: fieldLabel(t, f), diff: false, full: `${fieldLabel(t, f)}: ${formatValue(t, parsed[f])}` })) : []
  return { parsed, diff, all, chips: all.slice(0, limit), more: Math.max(0, all.length - limit) }
}

/**
 * "Etkin erişim" sekmesi çizilsin mi (2026-12-24 güvenlik): sunucu (`GET /api/admin/users/{id}/effective-access`)
 * global görücüye ya da `/impact` ile AYNI yazma kapısına izin verir — hedefin birincil takımını YÖNETEN
 * (`manage_team_ids`) ve hedef USER / TEAM_ADMIN. Bu paneli yönetici (`isAdmin`) açar; global yönetici her kullanıcıyı
 * görür, kapsamlı müdür yalnız yönettiği takımın USER / TEAM_ADMIN kişisini. Kapsam bilinmiyorsa (eski sunucu, görüntü
 * gelmedi) çizilmez — basılıp 403 yiyen sekme yok; asıl karar yine sunucunun.
 *
 * Global görüntüleyici (2026-12-24): sunucu kapsamsız AUDIT oturumuna da `users.list` görüntüleme izniyle açar; AUDIT
 * paneli `isAdmin` olmadan açar. Kapsam görüntüsünün `global_viewer` bayrağı TAM `true` ve `canListUsers` TAM `true`
 * olmalı — eski sunucu (bayrak yok) ya da izin görüntüsü gelmedi → çizilmez.
 */
export const EFFECTIVE_ACCESS_SCOPED_ROLES = ['USER', 'TEAM_ADMIN']
export function canSeeEffectiveAccess({ isAdmin, globalAdmin, scope, user, canListUsers = false }) {
  if (scope && scope.global_viewer === true && canListUsers === true) return true
  if (!isAdmin) return false
  if (globalAdmin) return true
  if (!user || !EFFECTIVE_ACCESS_SCOPED_ROLES.includes(user.system_role)) return false
  const ids = scope && Array.isArray(scope.manage_team_ids) ? scope.manage_team_ids : null
  if (!ids || user.team_id == null || user.team_id === '') return false
  return ids.some((x) => String(x) === String(user.team_id))
}
