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

/** Adresten çıkarılacak tür (sunucu `validateWebhook` ikizi). */
export function inferWebhookType(url) {
  const s = String(url ?? '').trim()
  if (!s) return ''
  if (looksLikeWorkflowsUrl(s)) return 'TEAMS_WORKFLOW'
  try {
    if (new URL(s).hostname.toLowerCase().endsWith('slack.com')) return 'SLACK'
  } catch { /* geçersiz adres — tür yok */ }
  return 'TEAMS'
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
