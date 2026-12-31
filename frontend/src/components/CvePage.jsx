import { useCallback, useEffect, useState } from 'react'
import { Bug, Plus, Trash2 } from 'lucide-react'
import { api } from '../api/client'
import { useT } from '../i18n/index.jsx'
import { dateLocale } from '../i18n/dateLocale.js'
import { useVisibleInterval } from '../hooks/useVisibleInterval.js'
import { useToast } from './ui/Toast.jsx'
import { useDialog } from './ui/Dialog.jsx'
import PageHeader from './ui/PageHeader.jsx'
import StatusBlock from './ui/StatusBlock.jsx'
import AlertBanner from './ui/AlertBanner.jsx'
import { LoadingBlock } from './ui/Progress.jsx'
import { Badge } from '@/components/shadcn/badge'
import { Button } from '@/components/shadcn/button'
import { Card, CardContent } from '@/components/shadcn/card'
import { Input } from '@/components/shadcn/input'

const EMPTY = { name: '', cpe: '', recipients: '' }
const fmt = (v) => (v ? new Date(v).toLocaleString(dateLocale()) : '—')

export default function CvePage() {
  const t = useT()
  const toast = useToast()
  const { showConfirm } = useDialog()
  const [data, setData] = useState(null)
  const [failed, setFailed] = useState(false)
  const [form, setForm] = useState(EMPTY)
  const [busy, setBusy] = useState(false)

  const load = useCallback(async () => {
    try {
      const res = await api.cve.overview()
      if (res?.success) { setData(res); setFailed(false) } else setFailed(true)
    } catch { setFailed(true) }
  }, [])
  useEffect(() => { load() }, [load])
  useVisibleInterval(load, 60000)

  async function add() {
    setBusy(true)
    try {
      const res = await api.cve.addProduct(form)
      if (res?.success) { setForm(EMPTY); await load() } else toast.error(res?.message || t('cve.saveFailed'))
    } catch { toast.error(t('cve.saveFailed')) } finally { setBusy(false) }
  }

  async function remove(p) {
    if (!(await showConfirm({ title: p.name, message: t('cve.deleteConfirm', { name: p.name }) }))) return
    try {
      const res = await api.cve.deleteProduct(p.id)
      if (!res?.success) toast.error(t('cve.saveFailed'))
      await load()
    } catch { toast.error(t('cve.saveFailed')) }
  }

  const field = (key) => (
    <Input value={form[key]} aria-label={t(`cve.${key}`)} placeholder={t(`cve.${key}`)}
      onChange={(e) => setForm((f) => ({ ...f, [key]: e.target.value }))} />
  )

  return (
    <div className="min-w-0">
      <PageHeader icon={Bug} title={t('nav.cve')} description={t('cve.description')}
        meta={data && <span className="text-sm text-muted-foreground">{t('cve.syncedUntil', { time: fmt(data.synced_until) })}</span>} />

      {failed && <AlertBanner tone="danger" title={t('cve.loadFailed')} />}
      {data?.sync_failed && <AlertBanner tone="warning" title={t('cve.syncFailed')} />}
      {!data && !failed && <LoadingBlock />}

      {data && (
        <div className="flex flex-col gap-4">
          {data.can_manage && (
            <div className="grid gap-2 md:grid-cols-[1fr_1fr_2fr_auto]">
              {field('name')}{field('cpe')}{field('recipients')}
              <Button onClick={add} disabled={busy || form.name.trim().length < 3}><Plus />{t('cve.add')}</Button>
            </div>
          )}
          <div className="flex flex-wrap gap-2">
            {data.products.map((p) => (
              <Badge key={p.id} variant="outline" className="h-auto whitespace-normal">
                {p.name}
                {data.can_manage && (
                  <Button variant="ghost" size="icon-xs" aria-label={t('cve.delete', { name: p.name })} onClick={() => remove(p)}>
                    <Trash2 />
                  </Button>
                )}
              </Badge>
            ))}
          </div>

          {data.alerts.length === 0 && (
            <StatusBlock title={t(data.products.length ? 'cve.empty' : 'cve.noProducts')} />
          )}
          {data.alerts.map((a) => (
            <Card key={a.id}>
              <CardContent className="flex flex-col gap-2">
                <div className="flex flex-wrap items-center gap-2">
                  <a className="font-semibold underline" target="_blank" rel="noreferrer"
                    href={`https://nvd.nist.gov/vuln/detail/${encodeURIComponent(a.cve_id)}`}>{a.cve_id}</a>
                  <Badge variant={a.score >= 9 ? 'destructive' : 'secondary'}>CVSS {a.score.toFixed(1)}</Badge>
                  <Badge variant="outline">{a.product}</Badge>
                  <span className="text-sm text-muted-foreground">{fmt(a.published_at)}</span>
                  <span className="text-sm text-muted-foreground">{t(`cve.mail.${a.email_status}`)}</span>
                </div>
                <p className="text-sm [overflow-wrap:anywhere]">{a.description}</p>
              </CardContent>
            </Card>
          ))}
        </div>
      )}
    </div>
  )
}
