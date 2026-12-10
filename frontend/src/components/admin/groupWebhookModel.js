import { WEBHOOK_TYPES, looksLikeWorkflowsUrl } from './webhookTypes.jsx'

/**
 * Bildirim grubunun Teams / Slack kanalı (İ3 §9, 2026-12-03) — formun saf kuralları.
 *
 * <ul>
 *   <li>Adres GİZLİDİR: sunucu onu hiç döndürmez (yalnız `has_webhook`, `webhook_type`, `webhook_host`). Form adres alanını
 *       boş açar; kayıtlı kanal "Kayıtlı: Teams Workflows · prod-1…" diye gösterilir, değiştirmek için yeni adres yazılır.</li>
 *   <li>Gövdeye YALNIZ değişen kanal alanları girer: yeni adres → `webhook_url` (+ tür seçildiyse `webhook_type`); kaldır →
 *       `webhook_url: ''`; adres yazmadan yalnız tür (kanal kayıtlıyken) → `webhook_type`. Hiçbiri yoksa kanal anahtarı yok —
 *       eski sunucu da bugünkü gibi davranır.</li>
 *   <li>İstemci doğrulaması sunucunun kuralı: `https://` + ana makine, boşluk / görünmez karakter yok, ≤ {@link MAX_WEBHOOK_URL}.</li>
 * </ul>
 */
export const MAX_WEBHOOK_URL = 2000

/** Form başlangıcı: kanal alanları (adres hiçbir zaman önceden doldurulmaz). */
export function webhookFormOf(group) {
  return {
    webhook_url: '',
    // '' = adresten çıkar (sunucu da aynı kuralı uygular); kayıtlı kanalın türü seçili gelir
    webhook_type: group?.has_webhook ? String(group.webhook_type || 'TEAMS') : '',
    webhook_clear: false,
    // Tür bu formda elle seçildi mi (seçildiyse yeni adres türü değiştirmez); gövdeye girmez
    webhook_type_touched: false,
  }
}

/** Yazılan adresin istemci denetimi; sorun yoksa null, varsa i18n anahtarı. */
export function webhookUrlProblem(url) {
  const s = String(url ?? '')
  const trimmed = s.trim()
  if (!trimmed) return null
  if (trimmed.length > MAX_WEBHOOK_URL) return 'ng.webhook.errLong'
  for (let i = 0; i < trimmed.length; i++) {
    const c = trimmed.charCodeAt(i)
    if (c <= 0x20 || c === 0x7f) return 'ng.webhook.errSpace'
  }
  let u
  try { u = new URL(trimmed) } catch { return 'ng.webhook.errUrl' }
  if (u.protocol !== 'https:' || !u.hostname || u.username || u.password) return 'ng.webhook.errUrl'
  return null
}

function hostOf(url) {
  try { return new URL(String(url ?? '').trim()).hostname.toLowerCase() } catch { return '' }
}

/** `slack.com` ya da alt alanı — sunucu `NotificationGroupService.isSlackHost` ikizi ("notslack.com" Slack değildir). */
export function isSlackHost(host) {
  const h = String(host || '').toLowerCase()
  return h === 'slack.com' || h.endsWith('.slack.com')
}

/** Bilinen Microsoft Teams / Workflows ana makinesi — sunucu `isTeamsHost` ikizi. */
export function isTeamsHost(host) {
  const h = String(host || '').toLowerCase()
  if (!h) return false
  return h.endsWith('.webhook.office.com') || h === 'outlook.office.com' || h.endsWith('.outlook.office.com')
    || looksLikeWorkflowsUrl(`https://${h}/`)
}

/** Adresten çıkarılacak tür (sunucu `validateWebhook` ikizi). */
export function inferWebhookType(url) {
  const s = String(url ?? '').trim()
  if (!s) return ''
  if (looksLikeWorkflowsUrl(s)) return 'TEAMS_WORKFLOW'
  if (isSlackHost(hostOf(s))) return 'SLACK'
  return 'TEAMS'
}

/**
 * Yalnız BİLİNEN bir ana makineden çıkan tür (Slack / Teams / Workflows); bilinmeyen ana makinede '' — Slack uyumlu
 * Mattermost / Rocket.Chat adresinde kayıtlı SLACK türü Teams'e çevrilmesin (İ3 bağımsız inceleme #3, temkinli varsayılan).
 */
export function knownHostType(url) {
  const s = String(url ?? '').trim()
  if (!s) return ''
  if (looksLikeWorkflowsUrl(s)) return 'TEAMS_WORKFLOW'
  const h = hostOf(s)
  if (isSlackHost(h)) return 'SLACK'
  if (isTeamsHost(h)) return 'TEAMS'
  return ''
}

/**
 * Adres yazılırken tür önerisi (İ3 bağımsız inceleme #3): kullanıcı türü bu formda elle seçmediyse ve yeni adres bilinen bir
 * ana makineye gidiyorsa tür ona çekilir — kayıtlı Teams kanalına Slack adresi yazılınca Adaptive Card gitmesin. Döner: forma
 * uygulanacak yama.
 */
export function urlChangePatch(form, url) {
  const patch = { webhook_url: url }
  // Elle seçilmiş tür korunur; '' (adresten çıkar) zaten adresi izler — sunucu da aynı kuralla çıkarır
  if (form?.webhook_type_touched || !form?.webhook_type) return patch
  const known = knownHostType(url)
  if (known && known !== form.webhook_type) patch.webhook_type = known
  return patch
}

/**
 * Tür ile ana makine KESİN çelişiyor mu — sunucu `requireTypeFitsHost` ikizi (aynı 400 alanı `webhook_type`). Döner: i18n
 * anahtarı ya da null. Tür seçilmemişse ('' = adresten çıkar) çelişki yok; kaldırılan kanalda yok.
 */
export function webhookTypeConflict(form, group) {
  if (form?.webhook_clear) return null
  const type = String(form?.webhook_type || '')
  if (!type) return null
  const url = String(form?.webhook_url ?? '').trim()
  // Kayıtlı kanalın değişmeyen türü yeniden denetlenmez (eski bir kayıt ilgisiz bir düzenlemeyi kilitlemesin; sunucu da
  // türü yalnız gönderildiğinde denetler)
  if (!url && type === String(group?.webhook_type || 'TEAMS')) return null
  const host = url ? hostOf(url) : (group?.has_webhook ? String(group.webhook_host || '').toLowerCase() : '')
  if (!host) return null
  if (isSlackHost(host) && type !== 'SLACK') return 'ng.webhook.errTypeSlack'
  if (isTeamsHost(host) && type === 'SLACK') return 'ng.webhook.errTypeTeams'
  return null
}

/** Kaydı durduran istemci sorunu (adres ya da tür / ana makine çelişkisi); yoksa null. */
export function webhookFormProblem(form, group) {
  return webhookUrlProblem(form?.webhook_url) || webhookTypeConflict(form, group)
}

/**
 * Kayda giren kanal alanları (yalnız değişenler).
 * @param {{webhook_url:string, webhook_type:string, webhook_clear:boolean}} form
 * @param {object|null} group düzenlenen grup (yeni grupta null)
 */
export function webhookPayload(form, group) {
  const had = !!group?.has_webhook
  const url = String(form?.webhook_url ?? '').trim()
  const type = WEBHOOK_TYPES.includes(form?.webhook_type) ? form.webhook_type : ''
  if (had && form?.webhook_clear) return { webhook_url: '' }
  if (url) return type ? { webhook_url: url, webhook_type: type } : { webhook_url: url }
  if (had && type && type !== String(group.webhook_type || 'TEAMS')) return { webhook_type: type }
  return {}
}

/** Kayıtlı kanalın Workflows adresi olduğu hâlde tür Workflows değilse uyarı (adres ekranda yok: ana makineden). */
export function workflowTypeMismatch(form, group) {
  const url = String(form?.webhook_url ?? '').trim()
  const type = form?.webhook_type || ''
  if (url) return looksLikeWorkflowsUrl(url) && type !== '' && type !== 'TEAMS_WORKFLOW'
  const host = String(group?.webhook_host || '')
  return !!group?.has_webhook && !form?.webhook_clear && looksLikeWorkflowsUrl(`https://${host}/`) && type !== 'TEAMS_WORKFLOW'
}
