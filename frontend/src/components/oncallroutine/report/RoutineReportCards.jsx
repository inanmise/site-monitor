import { useCallback, useEffect, useRef, useState } from 'react'
import { FileDown, FileCheck2, MailCheck, ShieldCheck } from 'lucide-react'
import { Badge } from '@/components/shadcn/badge'
import { Button } from '@/components/shadcn/button'
import { Card } from '@/components/shadcn/card'
import { Label } from '@/components/shadcn/label'
import { Skeleton } from '@/components/shadcn/skeleton'
import { Switch } from '@/components/shadcn/switch'
import { cn } from '@/lib/utils'
import { api } from '../../../api/client'
import { useLanguage, useT } from '../../../i18n/index.jsx'
import { useToast } from '../../ui/Toast.jsx'
import AlertBanner from '../../ui/AlertBanner.jsx'
import Field from '../../ui/Field.jsx'
import DateTimeField from '../../ui/DateTimeField.jsx'
import { isUnsureResult } from '../../../utils/unsureResult.js'
import { TONE_BADGE, serverText } from '../routineUi.jsx'
import { istanbulParts, thrownResult } from '../routineModel.js'
import { AUDIT_MAX_RANGE_DAYS, addDaysKey, isUnsupported, pctText, rangeProblems } from './reportModel.js'
import VerifyAuditDialog from './VerifyAuditDialog.jsx'

const CARD = 'flex flex-col gap-3 p-4'

function fmtStamp(iso, lang) {
  if (!iso) return '—'
  const d = new Date(iso)
  if (Number.isNaN(d.getTime())) return '—'
  return d.toLocaleString(lang === 'en' ? 'en-GB' : 'tr-TR', { timeZone: 'Europe/Istanbul', dateStyle: 'medium', timeStyle: 'short' })
}

/**
 * Takım ayarlarında Paket D kartları (2026-12-11): aylık uyum raporu anahtarı + son gönderim, denetim izi PDF'i (aralık +
 * son raporlar) ve "PDF doğrula". Her parça kendi ucunu okur; eski sunucu (404 / 405) "bu sürümde yok" der.
 *
 * @param {{teamId: number|string, today?: string|null}} props  `today` = sunucunun İstanbul günü (YYYY-MM-DD)
 */
export default function RoutineReportCards({ teamId, today = null }) {
  return (
    <div className="grid grid-cols-1 gap-4 lg:grid-cols-2" data-slot="or-report-cards">
      <MonthlyReportCard teamId={teamId} />
      <AuditReportCard teamId={teamId} today={today} />
    </div>
  )
}

function MonthlyReportCard({ teamId }) {
  const t = useT()
  const { lang } = useLanguage()
  const toast = useToast()
  const [state, setState] = useState('loading')
  const [data, setData] = useState(null)
  const [saving, setSaving] = useState(false)
  const seq = useRef(0)

  const load = useCallback(async () => {
    const my = ++seq.current
    setState('loading')
    let res
    try { res = await api.oncallRoutines.reportSettings(teamId) } catch (e) { res = thrownResult(e) }
    if (my !== seq.current) return
    if (res?.success && res.data) { setData(res.data); setState('ok'); return }
    setState(isUnsupported(res) ? 'unsupported' : 'failed')
  }, [teamId])

  useEffect(() => { load(); return () => { seq.current += 1 } }, [load])

  const toggle = async (on) => {
    if (saving) return
    setSaving(true)
    try {
      const res = await api.oncallRoutines.saveReportSettings(teamId, { monthly_report: on })
      if (res?.success && res.data) {
        setData(res.data)
        if (res.data.changed) toast.success(t(on ? 'or.rep.monthly.savedOn' : 'or.rep.monthly.savedOff'))
      } else if (isUnsureResult(res)) {
        toast.info(t('or.rep.monthly.unsure'))
        load()
      } else {
        toast.error(serverText(res, t, 'or.rep.monthly.saveFailed'), { details: res })
      }
    } catch (e) {
      toast.error(serverText(thrownResult(e), t, 'or.rep.monthly.saveFailed'))
    } finally {
      setSaving(false)
    }
  }

  const last = data?.last
  const lastTone = !last ? 'muted' : last.status === 'SENT' ? 'success' : last.status === 'FAILED' ? 'danger'
    : last.status === 'UNKNOWN' ? 'warning' : 'muted'
  return (
    <Card className={CARD} data-slot="or-rep-monthly" data-state={state}>
      <div className="flex items-start gap-3">
        <MailCheck aria-hidden="true" className="mt-0.5 size-5 shrink-0 text-muted-foreground" />
        <div className="flex min-w-0 flex-col gap-1">
          <h3 className="font-semibold">{t('or.rep.monthly.title')}</h3>
          <p className="text-sm text-muted-foreground">{t('or.rep.monthly.desc')}</p>
        </div>
      </div>
      {state === 'loading' && <Skeleton className="h-16 w-full" />}
      {state === 'failed' && (
        <AlertBanner tone="danger" actions={<Button type="button" size="sm" variant="outline" onClick={load}
          className="pointer-coarse:h-10">{t('or.retry')}</Button>}>{t('or.rep.monthly.loadFailed')}</AlertBanner>
      )}
      {state === 'unsupported' && <p className="text-sm text-muted-foreground">{t('or.rep.unsupported')}</p>}
      {state === 'ok' && data && (
        <>
          <div className="flex items-center gap-3">
            <Switch id={`or-rep-monthly-${teamId}`} checked={!!data.monthly_report} onCheckedChange={(v) => toggle(v === true)}
              disabled={!data.can_edit || saving} data-slot="or-rep-monthly-switch" />
            <Label htmlFor={`or-rep-monthly-${teamId}`} className="font-normal [overflow-wrap:anywhere]">
              {t('or.rep.monthly.switch')}
            </Label>
          </div>
          {!data.can_edit && <p className="text-xs text-muted-foreground" data-slot="or-rep-monthly-readonly">{t('or.rep.monthly.readOnly')}</p>}
          <p className="text-sm text-muted-foreground">{t('or.rep.monthly.schedule')}</p>
          <p className="text-sm [overflow-wrap:anywhere]" data-slot="or-rep-monthly-recipients" data-source={data.recipient_source || 'unknown'}>
            {data.recipient_source
              ? t(`or.rep.monthly.recipients.${data.recipient_source}`, data.recipient_count ?? 0)
              : t('or.rep.monthly.recipients.unknown')}
          </p>
          <div className="flex flex-wrap items-center gap-2 text-sm" data-slot="or-rep-monthly-last"
            data-status={last?.status || (data.last_unavailable ? 'unknown' : 'none')}>
            <span className="text-muted-foreground">{t('or.rep.monthly.last')}</span>
            {data.last_unavailable ? <span>{t('or.rep.monthly.lastUnknown')}</span> : !last ? <span>{t('or.rep.monthly.never')}</span> : (
              <>
                <Badge variant="outline" className={cn('h-auto rounded-md whitespace-normal', TONE_BADGE[lastTone])}>
                  {t(`or.rep.monthly.status.${last.status}`)}
                </Badge>
                <span className="[overflow-wrap:anywhere]">
                  {last.month}{last.finished_at ? ` · ${fmtStamp(last.finished_at, lang)}` : ''}
                  {typeof last.on_time_pct === 'number' ? ` · ${t('or.rep.monthly.onTime', pctText(last.on_time_pct, lang))}` : ''}
                </span>
                {last.reason && <span className="text-muted-foreground [overflow-wrap:anywhere]">{t(`or.rep.monthly.reason.${last.reason}`)}</span>}
              </>
            )}
          </div>
          {data.updated_by_name && (
            <p className="text-xs text-muted-foreground [overflow-wrap:anywhere]">
              {t('or.rep.monthly.updated', data.updated_by_name, fmtStamp(data.updated_at, lang))}
            </p>
          )}
        </>
      )}
    </Card>
  )
}

function AuditReportCard({ teamId, today }) {
  const t = useT()
  const { lang } = useLanguage()
  const toast = useToast()
  // Gün anahtarı İstanbul günüdür (UTC değil): 21:00–24:00 UTC arasında UTC tarihi bir gün geride kalır
  const end = today || istanbulParts(Date.now()).date
  const [from, setFrom] = useState(addDaysKey(end, -29))
  const [to, setTo] = useState(end)
  const [busy, setBusy] = useState(false)
  const [lastBuilt, setLastBuilt] = useState(null)
  const [list, setList] = useState({ state: 'loading', items: [] })
  const [verifyOpen, setVerifyOpen] = useState(false)
  const seq = useRef(0)

  const loadList = useCallback(async () => {
    const my = ++seq.current
    let res
    try { res = await api.oncallRoutines.auditReports(teamId) } catch (e) { res = thrownResult(e) }
    if (my !== seq.current) return
    if (res?.success && res.data) setList({ state: 'ok', items: Array.isArray(res.data.items) ? res.data.items : [] })
    else setList({ state: isUnsupported(res) ? 'unsupported' : 'failed', items: [] })
  }, [teamId])

  useEffect(() => { loadList(); return () => { seq.current += 1 } }, [loadList])

  const problems = rangeProblems(from, to, end)
  const invalid = Object.keys(problems).length > 0

  const build = async () => {
    if (busy || invalid) return
    setBusy(true)
    try {
      const res = await api.oncallRoutines.downloadAuditTrail(teamId, { from, to })
      if (res?.success) {
        setLastBuilt({ uid: res.uid, dataSha256: res.dataSha256 })
        toast.success(t('or.audit.downloaded'))
        loadList()
      } else if (res?.code === 'DOWNLOAD_FAILED') {
        toast.error(t('or.audit.downloadFailed'))
        loadList()
      } else {
        toast.error(serverText(res, t, 'or.audit.failed'), { details: res })
      }
    } catch (e) {
      toast.error(serverText(thrownResult(e), t, 'or.audit.failed'))
    } finally {
      setBusy(false)
    }
  }

  return (
    <Card className={CARD} data-slot="or-rep-audit">
      <div className="flex items-start gap-3">
        <ShieldCheck aria-hidden="true" className="mt-0.5 size-5 shrink-0 text-muted-foreground" />
        <div className="flex min-w-0 flex-col gap-1">
          <h3 className="font-semibold">{t('or.audit.title')}</h3>
          <p className="text-sm text-muted-foreground">{t('or.audit.desc')}</p>
        </div>
      </div>
      <p className="text-xs text-muted-foreground" data-slot="or-audit-not-esign">{t('or.audit.notESignature')}</p>
      <div className="grid gap-x-3 sm:grid-cols-2">
        <div data-slot="or-audit-from" className="min-w-0">
          <Field label={t('or.audit.from')} error={problems.from ? t(problems.from, AUDIT_MAX_RANGE_DAYS) : null} className="mb-0">
            {({ id, describedBy, invalid: inv }) => (
              <DateTimeField dateOnly id={id} describedBy={describedBy} invalid={inv} disabled={busy}
                value={from || ''} max={to && to <= end ? to : end} onChange={(v) => setFrom(v || null)} />
            )}
          </Field>
        </div>
        <div data-slot="or-audit-to" className="min-w-0">
          <Field label={t('or.audit.to')} error={problems.to ? t(problems.to) : null} className="mb-0">
            {({ id, describedBy, invalid: inv }) => (
              <DateTimeField dateOnly id={id} describedBy={describedBy} invalid={inv} disabled={busy}
                value={to || ''} min={from || undefined} max={end} onChange={(v) => setTo(v || null)} />
            )}
          </Field>
        </div>
      </div>
      <div className="flex flex-col gap-2 sm:flex-row sm:flex-wrap">
        <Button type="button" onClick={build} disabled={busy || invalid} data-slot="or-audit-build" className="pointer-coarse:h-10">
          <FileDown aria-hidden="true" />{busy ? t('or.audit.building') : t('or.audit.build')}
        </Button>
        <Button type="button" variant="outline" onClick={() => setVerifyOpen(true)} data-slot="or-audit-verify-open"
          className="pointer-coarse:h-10">
          <FileCheck2 aria-hidden="true" />{t('or.verify.open')}
        </Button>
      </div>
      {lastBuilt?.uid && (
        <div className="rounded-md border bg-muted/40 p-2 text-xs" data-slot="or-audit-last-built">
          <p className="[overflow-wrap:anywhere]">{t('or.audit.builtUid', lastBuilt.uid)}</p>
          {lastBuilt.dataSha256 && <p className="font-mono [overflow-wrap:anywhere]">{t('or.audit.builtDigest', lastBuilt.dataSha256)}</p>}
        </div>
      )}
      <div data-slot="or-audit-recent" data-state={list.state} className="flex flex-col gap-2">
        <h4 className="text-sm font-medium">{t('or.audit.recent')}</h4>
        {list.state === 'loading' && <Skeleton className="h-10 w-full" />}
        {list.state === 'failed' && <p className="text-sm text-destructive">{t('or.audit.recentFailed')}</p>}
        {list.state === 'unsupported' && <p className="text-sm text-muted-foreground">{t('or.rep.unsupported')}</p>}
        {list.state === 'ok' && list.items.length === 0 && <p className="text-sm text-muted-foreground">{t('or.audit.recentNone')}</p>}
        {list.state === 'ok' && list.items.length > 0 && (
          <ul className="flex flex-col gap-2">
            {list.items.map((r) => (
              <li key={r.uid} data-slot="or-audit-item" className="flex min-w-0 flex-col gap-0.5 rounded-md border p-2 text-sm">
                <span className="font-medium [overflow-wrap:anywhere]">{r.uid}</span>
                <span className="text-muted-foreground [overflow-wrap:anywhere]">
                  {t('or.audit.itemRange', r.from, r.to)} · {t('or.audit.itemRows', r.rows ?? 0)}
                </span>
                <span className="text-xs text-muted-foreground [overflow-wrap:anywhere]">
                  {t('or.audit.itemBy', r.created_by_name || '—', fmtStamp(r.created_at, lang))}
                </span>
              </li>
            ))}
          </ul>
        )}
      </div>
      <VerifyAuditDialog open={verifyOpen} onClose={() => setVerifyOpen(false)} />
    </Card>
  )
}

