import { useCallback } from 'react'
import { api } from '../../../api/client'
import { useT } from '../../../i18n/index.jsx'
import { useToast } from '../../ui/Toast.jsx'
import { useDialog } from '../../ui/Dialog.jsx'
import { isUnsureResult } from '../../../utils/unsureResult.js'
import { Badge } from '@/components/shadcn/badge'
import { cn } from '@/lib/utils'

/** Adres başına sonuç sınıfları (sunucu `RecipientTestMailService.CLASSES`, kalıcı). Ham SMTP metni HİÇ gösterilmez. */
export const TEST_RESULT_CLASSES = Object.freeze(['accepted', 'queued', 'rejected', 'inactive', 'disabled', 'invalid'])

const TONE = {
  accepted: 'border-success/50 text-success',
  queued: 'border-sky-500/50 text-sky-800 dark:text-sky-200',
  rejected: 'border-destructive/60 text-destructive',
  inactive: 'border-amber-500/50 text-amber-800 dark:text-amber-200',
  disabled: 'border-amber-500/50 text-amber-800 dark:text-amber-200',
  invalid: 'border-destructive/60 text-destructive',
}

/** Sunucunun bölgesiz UTC anı → yerel "gg.aa.yyyy ss:dd"; yoksa ''. */
export function stampTime(iso) {
  if (!iso || typeof iso !== 'string') return ''
  const ms = Date.parse(/[zZ]$/.test(iso) ? iso : `${iso}Z`)
  if (!Number.isFinite(ms)) return ''
  const d = new Date(ms)
  const p = (n) => String(n).padStart(2, '0')
  return `${p(d.getDate())}.${p(d.getMonth() + 1)}.${d.getFullYear()} ${p(d.getHours())}:${p(d.getMinutes())}`
}

/** Test sonucu gövdesi (onay penceresinde): adres adres sınıf + özet. */
export function TestResultBody({ data, t }) {
  const results = Array.isArray(data?.results) ? data.results : []
  return (
    <div data-slot="recipient-test-result" data-ok={data?.ok ? 'true' : 'false'} className="flex min-w-0 flex-col gap-2">
      <ul className="m-0 flex max-h-72 min-w-0 list-none flex-col gap-1 overflow-y-auto p-0">
        {results.map((r, i) => {
          const cls = TEST_RESULT_CLASSES.includes(r.result) ? r.result : 'rejected'
          return (
            <li key={`${r.address}-${i}`} data-slot="recipient-test-row" data-result={cls} className="flex min-w-0 flex-wrap items-center gap-1.5 text-sm">
              <span className="min-w-0 font-mono text-xs [overflow-wrap:anywhere]">{r.address}</span>
              <Badge variant="outline" className={cn('font-normal', TONE[cls])}>{t(`rtest.cls.${cls}`)}</Badge>
            </li>
          )
        })}
      </ul>
      {(data?.untested ?? 0) > 0 && <p className="m-0 text-xs text-muted-foreground">{t('rtest.untested', data.untested)}</p>}
      <p className="m-0 text-xs text-muted-foreground">{t('rtest.explain')}</p>
    </div>
  )
}

/**
 * Bildirim grubu / takım adresi test postası (Y2 §10, 2026-12-03). Onay → istek → adres adres sonuç penceresi.
 * Belirsiz sonuç (ağ / zaman aşımı) "gönderildi" DENMEZ: tekrar denemeden önce sonucu denetle uyarısı.
 * @returns {(target: { kind: 'group'|'team', id, name, count }) => Promise<object|null>}
 */
export function useRecipientTestMail() {
  const t = useT()
  const toast = useToast()
  const { showConfirm, showAlert } = useDialog()
  return useCallback(async ({ kind, id, name, count }) => {
    const ok = await showConfirm({
      title: t('rtest.title'),
      message: t(kind === 'team' ? 'rtest.confirmTeam' : 'rtest.confirmGroup', name || '', count ?? 0),
      confirmText: t('rtest.send'), cancelText: t('dlg.cancel'), variant: 'info',
    })
    if (!ok) return null
    let res
    try {
      res = kind === 'team' ? await api.admin.teamTestMail(id) : await api.notificationGroups.testMail(id)
    } catch {
      res = null
    }
    if (res?.success) {
      const d = res.data || {}
      await showAlert({
        title: t(d.ok ? 'rtest.doneOk' : 'rtest.doneProblem'),
        message: t('rtest.summary', d.counts?.accepted ?? 0, d.counts?.queued ?? 0,
          (d.counts?.rejected ?? 0) + (d.counts?.invalid ?? 0), (d.counts?.inactive ?? 0) + (d.counts?.disabled ?? 0)),
        body: <TestResultBody data={d} t={t} />,
        variant: d.ok ? 'info' : 'warning',
      })
      return d
    }
    if (isUnsureResult(res)) toast.error(t('rtest.unsure'))
    else toast.error(res?.error || t('rtest.failed'))
    return null
  }, [t, toast, showConfirm, showAlert])
}
