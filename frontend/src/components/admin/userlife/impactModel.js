/**
 * Ayrılma / pasife alma etkisi (Y2 §5, 2026-12-03) — saf kurallar. Sunucu: `GET /api/admin/users/{id}/impact`
 * (`UserImpactService.toWire`) ve toplu önizleme satırlarındaki `impact {critical, warning, info, codes}`.
 *
 * Kurallar: önem `critical` = kişi o alıcı / görevde TEK kalan ("tek kişi", kırmızı); `warning` = başkaları da var ama kişinin
 * yeri boşalır; `info` = bilgi. Okunamayan bölüm (`unreadable`) varken sonuç "kısmi"dir — asla "etki yok" (yeşil) denmez.
 * Kategori ve bölüm kodları sunucuyla aynı (kalıcı; `userLifecycleModel.test.js` Java listesini okur).
 */

export const IMPACT_CATEGORIES = Object.freeze([
  'TEAM_LEADER', 'TEAM_MANAGER', 'ESCALATION_CONTACT', 'ONCALL_MEMBER', 'ONCALL_OVERRIDE', 'NOC_CALL_LIST',
  'NOTIFICATION_GROUP', 'TEAM_ADDRESS', 'EXEC_SUMMARY', 'PO_APPROVER', 'INCIDENT_ACTIONS', 'ALERT_FORWARD',
  'GRANT_RECEIVED', 'GRANT_GIVEN', 'ROUTINE_ASSIGNMENT',
])

export const IMPACT_SECTIONS = Object.freeze([
  'teams', 'escalation', 'oncall', 'noc', 'groups', 'exec_summary', 'po_approver', 'incident_actions',
  'alert_forwards', 'grants', 'routine',
])

const SEV_RANK = { critical: 0, warning: 1, info: 2 }

/** Sayılardan özet tonu: `danger` (tek kişi var) · `warning` · `info` · `clear` (etki yok, TAM okundu) · `partial`. */
export function impactTone(counts, unreadable) {
  const c = counts || {}
  if ((c.critical ?? 0) > 0) return 'danger'
  if ((c.warning ?? 0) > 0) return 'warning'
  if (Array.isArray(unreadable) && unreadable.length > 0) return 'partial'
  if ((c.info ?? 0) > 0 || (c.hidden ?? 0) > 0) return 'info'
  return 'clear'
}

/** Kalemleri önem → kategori sırasına dizer (aynı kategoride takım adı). */
export function sortImpactItems(items) {
  const order = new Map(IMPACT_CATEGORIES.map((c, i) => [c, i]))
  return [...(Array.isArray(items) ? items : [])].sort((a, b) =>
    (SEV_RANK[a?.severity] ?? 3) - (SEV_RANK[b?.severity] ?? 3)
    || (order.get(a?.category) ?? 99) - (order.get(b?.category) ?? 99)
    || String(a?.team_name || '').localeCompare(String(b?.team_name || ''), 'tr'))
}

/** Sunucunun `YYYY-MM-DDTHH:mm:ss` (UTC, bölgesiz) anını gg.aa.yyyy'ye çevirir; okunamazsa ham değer. */
export function dayOf(iso) {
  if (!iso || typeof iso !== 'string' || iso.length < 10) return iso || ''
  const d = iso.slice(0, 10)
  return /^\d{4}-\d{2}-\d{2}$/.test(d) ? `${d.slice(8, 10)}.${d.slice(5, 7)}.${d.slice(0, 4)}` : iso
}

const LEVEL_KEYS = { WARNING: 'uimp.level.WARNING', HIGH: 'uimp.level.HIGH', CRITICAL: 'uimp.level.CRITICAL' }
const GRANT_LEVEL_KEYS = { VIEW: 'access.level.VIEW', EXECUTE: 'access.level.EXECUTE', EDIT: 'access.level.EDIT', DELETE: 'access.level.DELETE' }

/**
 * Bir kalemin TEK satırlık açıklaması + ek notları (rozetler). `t` i18n işlevi. Bilinmeyen kategori → genel metin
 * (ham kod asla gösterilmez).
 */
export function impactItemText(item, t) {
  const team = item?.team_name || null
  const teamPart = team ? t('uimp.inTeam', team) : ''
  const notes = []
  let text
  switch (item?.category) {
    case 'TEAM_LEADER':
      text = t('uimp.cat.TEAM_LEADER', team || t('uimp.unknownTeam'))
      if (item.team_active === false) notes.push(t('uimp.note.teamPassive'))
      break
    case 'TEAM_MANAGER':
      text = t('uimp.cat.TEAM_MANAGER', team || t('uimp.unknownTeam'))
      if (item.team_active === false) notes.push(t('uimp.note.teamPassive'))
      break
    case 'ESCALATION_CONTACT': {
      text = t('uimp.cat.ESCALATION_CONTACT', t(LEVEL_KEYS[item.level] || 'uimp.level.unknown')) + teamPart
      const sole = Array.isArray(item.sole_levels) ? item.sole_levels : []
      if (sole.length > 0) notes.push(t('uimp.note.soleLevels', sole.map((l) => t(LEVEL_KEYS[l] || 'uimp.level.unknown')).join(', ')))
      if (item.contact_active === false) notes.push(t('uimp.note.contactPassive'))
      break
    }
    case 'ONCALL_MEMBER':
      text = t('uimp.cat.ONCALL_MEMBER') + teamPart
      if (item.on_call_now) notes.push(t('uimp.note.onCallNow'))
      if (item.sole_member) notes.push(t('uimp.note.soleOnCall'))
      if (item.enabled === false) notes.push(t('uimp.note.scheduleOff'))
      break
    case 'ONCALL_OVERRIDE':
      text = t('uimp.cat.ONCALL_OVERRIDE', dayOf(item.starts_at), dayOf(item.ends_at)) + teamPart
      if (item.active_now) notes.push(t('uimp.note.onCallNow'))
      break
    case 'NOC_CALL_LIST':
      text = t('uimp.cat.NOC_CALL_LIST', item.position ?? '?') + teamPart
      if (item.sole) notes.push(t('uimp.note.soleCallList'))
      break
    case 'NOTIFICATION_GROUP':
      text = t('uimp.cat.NOTIFICATION_GROUP', item.group_name || '—') + teamPart
      if (item.is_default) notes.push(t('uimp.note.defaultGroup'))
      if (item.sole) notes.push(t('uimp.note.soleAddress'))
      break
    case 'TEAM_ADDRESS':
      text = t('uimp.cat.TEAM_ADDRESS', team || t('uimp.unknownTeam'))
      if (item.sole) notes.push(t('uimp.note.soleAddress'))
      break
    case 'EXEC_SUMMARY':
      text = t(item.via === 'manager' ? 'uimp.cat.EXEC_SUMMARY.manager' : 'uimp.cat.EXEC_SUMMARY') + teamPart
      if (item.enabled === false) notes.push(t('uimp.note.deliveryOff'))
      break
    case 'PO_APPROVER':
      text = t('uimp.cat.PO_APPROVER', item.channels ?? 0) + teamPart
      if (item.last_approver) notes.push(t('uimp.note.lastApprover'))
      break
    case 'INCIDENT_ACTIONS':
      text = t('uimp.cat.INCIDENT_ACTIONS', item.open ?? 0)
      if ((item.overdue ?? 0) > 0) notes.push(t('uimp.note.overdue', item.overdue))
      break
    case 'ALERT_FORWARD':
      text = t('uimp.cat.ALERT_FORWARD', item.recipient_team_name || t('uimp.unknownTeam')) + teamPart
      if (item.sole) notes.push(t('uimp.note.soleForward'))
      if (item.live === false) notes.push(t('uimp.note.forwardOff'))
      break
    case 'GRANT_RECEIVED':
      text = t('uimp.cat.GRANT_RECEIVED', team || t('uimp.unknownTeam'), t(GRANT_LEVEL_KEYS[item.level] || 'uimp.level.unknown'))
      if (!item.expires_at) notes.push(t('uimp.note.noExpiry'))
      break
    case 'GRANT_GIVEN':
      text = t('uimp.cat.GRANT_GIVEN', team || t('uimp.unknownTeam'),
        item.grantee_type === 'USER' ? t('uimp.grantee.user') : (item.grantee_team_name || t('uimp.unknownTeam')),
        t(GRANT_LEVEL_KEYS[item.level] || 'uimp.level.unknown'))
      break
    case 'ROUTINE_ASSIGNMENT':
      text = t('uimp.cat.ROUTINE_ASSIGNMENT', item.scope_key || '') + teamPart
      break
    default:
      text = t('uimp.cat.other') + teamPart
  }
  return { text, notes }
}

/** Toplu önizleme satırının `codes` listesi (`<CAT>` ya da `<CAT>:critical`) → kısa etiketler. */
export function summaryCodeLabels(codes, t) {
  return (Array.isArray(codes) ? codes : []).map((c) => {
    const [cat, sev] = String(c).split(':')
    const known = IMPACT_CATEGORIES.includes(cat)
    return { code: c, critical: sev === 'critical', label: known ? t(`uimp.short.${cat}`) : t('uimp.cat.other') }
  })
}
