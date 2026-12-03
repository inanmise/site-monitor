import { Badge } from '@/components/shadcn/badge'
import { cn } from '@/lib/utils'
import { TONE_CLASS } from './ToneBadge.jsx'

/**
 * Webhook türleri ve teslim durumu (İ3 §3, 2026-12-03) — eskalasyon kişisi formu, bildirim grubu formu, alarm penceresinin
 * bildirim kartları ve kişi listesinin "son teslimat" sütunu AYNI sözlüğü kullanır.
 *
 * <ul>
 *   <li>{@link WEBHOOK_TYPES} = sunucu {@code WebhookService.TYPES} (aynı sıra; kapı testi Java kaynağını okur).</li>
 *   <li>{@link looksLikeWorkflowsUrl} = sunucu {@code WebhookService.looksLikeWorkflowsUrl} (Power Automate host'ları).</li>
 *   <li>{@link webhookStatusKind}: {@code SENT} → sent, {@code ACCEPTED…} (202 — Teams Workflows isteği kuyruğa aldı ama
 *       kanala teslim doğrulanamadı) → accepted (bilgi tonu, ASLA yeşil), {@code FAILED…} → failed, {@code SKIPPED…} → skipped.</li>
 * </ul>
 */
export const WEBHOOK_TYPES = ['TEAMS', 'TEAMS_WORKFLOW', 'SLACK']

export const WEBHOOK_TYPE_LABEL_KEYS = {
  TEAMS: 'webhook.type.TEAMS',
  TEAMS_WORKFLOW: 'webhook.type.TEAMS_WORKFLOW',
  SLACK: 'webhook.type.SLACK',
}

/** Seçici seçenekleri — `t` ile çevrilmiş. */
export function webhookTypeOptions(t) {
  return WEBHOOK_TYPES.map((value) => ({ value, label: t(WEBHOOK_TYPE_LABEL_KEYS[value]) }))
}

/** Türün ekran etiketi; bilinmeyen / boş tür eski davranışla Teams sayılır (sunucu da öyle gönderir). */
export function webhookTypeLabel(t, type) {
  const key = WEBHOOK_TYPE_LABEL_KEYS[String(type || '').toUpperCase()] || WEBHOOK_TYPE_LABEL_KEYS.TEAMS
  return t(key)
}

const WORKFLOW_HOST_SUFFIXES = ['.logic.azure.com', '.powerplatform.com', '.powerautomate.com']

/** Adres bir Teams Workflows (Power Automate) adresine benziyor mu — sunucudaki kuralın ikizi. */
export function looksLikeWorkflowsUrl(url) {
  const s = String(url ?? '').trim()
  if (!s || s.length > 4000) return false
  let host
  try { host = new URL(s).hostname } catch { return false }
  const h = String(host || '').toLowerCase()
  return WORKFLOW_HOST_SUFFIXES.some((suffix) => h.endsWith(suffix))
}

/** Teslim durumu sınıfı (null = durum yok / bilinmiyor). */
export function webhookStatusKind(status) {
  const s = String(status ?? '').trim()
  if (!s) return null
  if (s === 'SENT' || s.startsWith('SENT')) return 'sent'
  if (s.startsWith('ACCEPTED')) return 'accepted'
  if (s.startsWith('FAILED')) return 'failed'
  if (s.startsWith('SKIPPED')) return 'skipped'
  return null
}

/** Durum sınıfı → sözlük anahtarı (anahtar adında "failed" yok — hata iletisi kapısı onu ileti sanardı; bu bir rozet etiketi). */
export const STATUS_KEYS = {
  sent: 'webhook.status.sent',
  accepted: 'webhook.status.accepted',
  failed: 'webhook.status.undelivered',
  skipped: 'webhook.status.skipped',
}

const KIND_TONE = { sent: 'success', accepted: 'info', failed: 'danger', skipped: 'muted' }

/**
 * Webhook teslim rozeti — metin çevrilir (ham sunucu durumu yalnız `title`). `ACCEPTED` "Kabul edildi — teslim doğrulanamadı"
 * der (yeşil değildir). Bilinmeyen durum ham metinle, nötr tonla.
 */
export function WebhookStatusBadge({ status, t, className, ...rest }) {
  const kind = webhookStatusKind(status)
  const text = kind ? t(STATUS_KEYS[kind]) : String(status ?? '—')
  return (
    <Badge variant="outline" data-slot="webhook-status" data-kind={kind || 'other'} title={status || ''}
      className={cn('h-auto rounded-md font-semibold whitespace-normal', TONE_CLASS[KIND_TONE[kind]] || TONE_CLASS.neutral, className)}
      {...rest}>
      {text}
    </Badge>
  )
}
