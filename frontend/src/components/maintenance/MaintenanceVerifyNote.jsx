import { ShieldCheck } from 'lucide-react'
import { useT } from '../../i18n/index.jsx'
import { cn } from '@/lib/utils'
import { parseIso } from './maintenanceSchedule.js'
import { useScheduleText } from './maintenanceUi.jsx'

/** Sunucu durum kodları (MaintenanceEndVerifier.ST_*). Bilinmeyen kod "sonuç bilinmiyor" sayılır — ham kod basılmaz. */
export const VERIFY_STATES = ['WAITING', 'SENDING', 'SENT', 'PARTIAL', 'SKIPPED', 'FAILED', 'UNKNOWN']

const num = (v) => (typeof v === 'number' && Number.isFinite(v) ? v : null)

/**
 * Pencerenin son bakım sonu doğrulaması (İ2 §10) → görünüm modeli. Saf; test edilir.
 *  - `null`: pencerede seçenek kapalı (çizilmez).
 *  - `kind`: 'error' (sonuç okunamadı) | 'none' (henüz doğrulama yok) | 'waiting' | 'sending' | 'done' | 'skipped' |
 *    'failed' | 'unknown'.
 *  - `tone`: 'muted' | 'info' | 'success' | 'warning' — bilinmeyen / eksik sayı ASLA 'success' değildir.
 */
export function verifyNoteModel(w) {
  if (!w || w.verify_at_end !== true) return null
  if (w.last_verify_error === true) return { kind: 'error', tone: 'muted' }
  const v = w.last_verify
  if (!v || typeof v !== 'object') return { kind: 'none', tone: 'muted' }
  const state = VERIFY_STATES.includes(v.state) ? v.state : 'UNKNOWN'
  const c = v.counts && typeof v.counts === 'object' ? v.counts : null
  const counts = c ? {
    total: num(c.total), healthy: num(c.healthy), failing: num(c.failing), unchecked: num(c.unchecked), openAlarms: num(c.open_alarms),
    // inceleme 2026-12-03 (ORTA-8): durumu okunamayan ve duraklatılmış (kontrol edilmeyen) izlemeler ayrı sayılır
    unreadable: num(c.unreadable), paused: num(c.paused),
  } : null
  const base = { state, counts, occurrenceEnd: v.occurrence_end || null, summaryDueAt: v.summary_due_at || null, finishedAt: v.finished_at || null }
  if (state === 'WAITING') return { ...base, kind: 'waiting', tone: 'info' }
  if (state === 'SENDING') return { ...base, kind: 'sending', tone: 'info' }
  if (state === 'UNKNOWN') return { ...base, kind: 'unknown', tone: 'muted' }
  if (state === 'FAILED') return { ...base, kind: 'failed', tone: 'warning' }
  if (state === 'SKIPPED') return { ...base, kind: 'skipped', tone: 'muted' }
  // SENT / PARTIAL: sayılar okunabiliyorsa sorunlu > 0 uyarı, bekleyen > 0 nötr, hepsi sağlıklıysa başarı
  if (!counts || counts.total == null) return { ...base, kind: 'done', tone: 'muted' }
  // okunamayan izleme varken sonuç "temiz" sayılmaz (bilinmeyen ≠ sağlıklı)
  const tone = (counts.failing ?? 0) > 0 ? 'warning'
    : (counts.unchecked == null || counts.unchecked > 0 || counts.healthy == null || (counts.unreadable ?? 0) > 0) ? 'muted' : 'success'
  return { ...base, kind: 'done', tone }
}

const TONE = {
  muted: 'text-muted-foreground',
  info: 'text-sky-700 dark:text-sky-300',
  success: 'text-success',
  warning: 'text-amber-700 dark:text-amber-300',
}

/**
 * Bakım listesinde pencerenin "bitişte doğrulama" satırı (İ2 §10). Seçenek kapalı pencerede çizilmez. Okunamayan sonuç
 * "okunamadı" der, "doğrulama yok" demez; sayılar dil bağımsız gelir ve burada yazılır.
 * Test kancası: `data-slot="mw-verify"` + `data-kind` + `data-tone`.
 */
export default function MaintenanceVerifyNote({ w, className }) {
  const t = useT()
  const { dateTimeOf, timeOf } = useScheduleText()
  const m = verifyNoteModel(w)
  if (!m) return null
  const tz = w.timezone
  const at = (iso) => {
    const ms = parseIso(iso)
    return ms == null ? null : dateTimeOf(ms, tz)
  }
  let text
  switch (m.kind) {
    case 'error': text = t('mw.verify.readError'); break
    case 'none': text = t('mw.verify.none'); break
    case 'waiting': {
      const due = parseIso(m.summaryDueAt)
      text = due == null ? t('mw.verify.waitingNoTime') : t('mw.verify.waiting', timeOf(due, tz))
      break
    }
    case 'sending': text = t('mw.verify.sending'); break
    case 'failed': text = t('mw.verify.failed', at(m.occurrenceEnd) || '—'); break
    case 'skipped': text = t('mw.verify.skipped', at(m.occurrenceEnd) || '—'); break
    case 'unknown': text = t('mw.verify.unknown', at(m.occurrenceEnd) || '—'); break
    default: {
      const c = m.counts
      const when = at(m.occurrenceEnd) || '—'
      text = c && c.total != null
        ? t('mw.verify.done', when, c.healthy ?? '—', c.failing ?? '—', c.unchecked ?? '—')
        : t('mw.verify.doneNoCounts', when)
      if (c && (c.unreadable ?? 0) > 0) text += ' · ' + t('mw.verify.unreadableCount', c.unreadable)
      if (c && (c.paused ?? 0) > 0) text += ' · ' + t('mw.verify.pausedCount', c.paused)
    }
  }
  return (
    <span data-slot="mw-verify" data-kind={m.kind} data-tone={m.tone}
      className={cn('inline-flex min-w-0 items-start gap-1 text-[0.82em] leading-snug [overflow-wrap:anywhere]', TONE[m.tone], className)}>
      <ShieldCheck size={12} aria-hidden="true" className="mt-0.5 shrink-0" />
      <span>{text}</span>
    </span>
  )
}
