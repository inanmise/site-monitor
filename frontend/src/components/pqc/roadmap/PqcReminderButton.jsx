import { lazy, useCallback, useEffect, useRef, useState } from 'react'
import { BellPlus } from 'lucide-react'
import { Button } from '@/components/shadcn/button'
import { cn } from '@/lib/utils'
import { api } from '../../../api/client'
import { useT } from '../../../i18n/index.jsx'
import { usePermissions } from '../../../contexts/PermissionsProvider.jsx'
import { navigateTo } from '../../../utils/navigate.js'
import LazySection from '../../ui/LazySection.jsx'
import { useToast } from '../../ui/Toast.jsx'
import { isUnsupported } from '../bulk/pqcBulkModel.js'
import { reminderOwner, reminderPrefill, serverToday } from './pqcRoadmapModel.js'
import { invalidateReminderData, readReminderData } from './reminderDataCache.js'

const ReminderDialog = lazy(() => import('../../reminders/ReminderDialog.jsx'))

/** Etkin hedef yanıtından gün (YYYY-AA-GG); okunamadı / eski sunucu → null (çağıran Chrome kural gününe düşer). */
export function effectiveTarget(res) {
  const d = res?.success === true ? res?.data?.target_date : null
  return typeof d === 'string' && /^\d{4}-\d{2}-\d{2}$/.test(d) ? d : null
}

/** Hatırlatma listesini okuma sınırı (istek + gövde). */
export const REMINDER_READ_TIMEOUT_MS = 20_000

/**
 * Kuantum geçişi paket K-D madde 5 (2026-12-24): KRİTİK sertifikadan "Hatırlatma oluştur". Mevcut Hatırlatmalar oluşturma
 * penceresini önceden doldurarak açar (başlık "<alan> — P-256 CA geçişi", bitiş = etkin hedef gün (prop verilmezse `/api/pqc/target`) − 30 gün, sahip = kaydın takımı
 * yazılabilirse takım yoksa kişisel, bağlantı = sertifika penceresi); kayıt mevcut `/api/reminders` ile yapılır — yeni uç
 * yok. Yalnız `reminders.manage` düzenleme yetkisiyle çizilir. Pencere açılmadan önce hatırlatma verisi (takımlar, sınırlar)
 * okunur (≤ 20 sn); bu okuma tüm düğmelerce PAYLAŞILIR ve 60 sn saklanır ({@link readReminderData} — her tıklamada tam
 * liste yeniden okunmaz; kayıt / silme / değişiklikte silinir). Okunamazsa hata bildirimi, eski sunucu (404 / 405) "bu
 * sürümde yok". Bugün = `today` prop'u (özetin `timeline.today`), yoksa `/api/pqc/target` `today`, yoksa yerel İstanbul günü.
 *
 * <p>Test kancaları: `pqc-reminder-open` (+ `data-busy`).
 */
export default function PqcReminderButton({ domain, teamId = null, targetDate = null, today: today_ = null, compact = false, className = '' }) {
  const t = useT()
  const toast = useToast()
  const { canEdit } = usePermissions()
  const [busy, setBusy] = useState(false)
  const [dialog, setDialog] = useState(null)   // { data, initial }
  const abortRef = useRef(null)
  const timerRef = useRef(null)
  const aliveRef = useRef(true)

  useEffect(() => {
    aliveRef.current = true
    return () => {
      aliveRef.current = false
      abortRef.current?.abort()
      clearTimeout(timerRef.current)
    }
  }, [])

  const open = useCallback(async () => {
    if (busy || !domain) return
    setBusy(true)
    abortRef.current?.abort()
    const ctl = new AbortController()
    abortRef.current = ctl
    clearTimeout(timerRef.current)
    timerRef.current = setTimeout(() => ctl.abort(), REMINDER_READ_TIMEOUT_MS)
    // Hedef gün verilmediyse (sertifika penceresi) etkin hedef ayrıca okunur; okunamazsa Chrome kural günü kullanılır
    const targetRead = targetDate
      ? Promise.resolve(null)
      : api.pqc.target({ signal: ctl.signal }).catch(() => null)
    let read
    let targetRes = null
    try {
      [read, targetRes] = await Promise.all([
        readReminderData((signal) => api.reminders.list({ signal }), { timeoutMs: REMINDER_READ_TIMEOUT_MS }),
        targetRead,
      ])
    } catch {
      read = { res: { success: false, status: 0 }, timedOut: false }
    } finally {
      clearTimeout(timerRef.current)
      if (aliveRef.current) setBusy(false)
    }
    if (!aliveRef.current || abortRef.current !== ctl) return
    const res = read?.res
    if (read?.timedOut) {
      toast.error(t('pqc.rem.timeoutText'))
      return
    }
    if (isUnsupported(res)) { toast.info(t('pqc.rem.unsupported')); return }
    if (!res?.success || !res.data || typeof res.data !== 'object') {
      toast.error(res?.error || t('pqc.rem.readFailedText'))
      return
    }
    const data = res.data
    const owner = reminderOwner(teamId, data.teams, data.can_personal)
    if (!owner) { toast.error(t('pqc.rem.noOwnerText')); return }
    const today = serverToday(today_ ?? (targetRes?.success === true ? targetRes?.data?.today : null))
    const origin = typeof window !== 'undefined' && window.location ? window.location.origin : null
    const prefill = reminderPrefill({
      domain,
      title: t('pqc.rem.title', domain),
      notes: t('pqc.rem.notes', domain),
      targetDate: targetDate || effectiveTarget(targetRes),
      today,
      origin,
    })
    setDialog({ data, initial: { ...owner, prefill } })
  }, [busy, domain, teamId, targetDate, today_, t, toast])

  if (!domain || !canEdit('reminders.manage')) return null

  return (
    <>
      <Button type="button" variant="outline" size="sm" data-slot="pqc-reminder-open" data-busy={busy ? 'true' : 'false'}
        disabled={busy} onClick={open} aria-label={t('pqc.rem.openFor', domain)}
        className={cn('h-auto min-h-8 whitespace-normal pointer-coarse:min-h-10', className)}>
        <BellPlus aria-hidden="true" />{compact ? t('pqc.rem.openShort') : t('pqc.rem.open')}
      </Button>
      {dialog && (
        <LazySection sectionKey="pqc-reminder-dialog" label={t('pqc.rem.open')} fallback={null}>
          <ReminderDialog
            open
            initial={dialog.initial}
            data={dialog.data}
            onClose={() => setDialog(null)}
            onSaved={(saved) => {
              invalidateReminderData()
              // Pencere kendi "oluşturuldu" bildirimini verir; burada yalnız kayda gitme kısayolu (sonucu bilinmeyen
              // kayıtta `saved` null gelir — pencere kendi uyarısını gösterir, burada bir şey söylenmez)
              const id = saved?.id
              if (id == null) return
              toast.action(t('pqc.rem.saved', domain), {
                type: 'info', label: t('pqc.rem.view'), onAction: () => navigateTo('reminders', { rm_id: String(id) }),
              })
            }}
            onDeleted={() => { invalidateReminderData(); setDialog(null) }}
            onChanged={invalidateReminderData}
          />
        </LazySection>
      )}
    </>
  )
}
