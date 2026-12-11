import { useEffect, useRef, useState } from 'react'
import { FileCheck2, Upload } from 'lucide-react'
import { Button } from '@/components/shadcn/button'
import { Input } from '@/components/shadcn/input'
import { Textarea } from '@/components/shadcn/textarea'
import { api } from '../../../api/client'
import { useLanguage, useT } from '../../../i18n/index.jsx'
import ModalShell from '../../ui/ModalShell.jsx'
import { PHONE_FULLSCREEN } from '../../ui/modalClasses.js'
import AlertBanner from '../../ui/AlertBanner.jsx'
import Field from '../../ui/Field.jsx'
import SegmentedControl from '../../ui/SegmentedControl.jsx'
import { serverText } from '../routineUi.jsx'
import { thrownResult } from '../routineModel.js'
import { PDF_READ_NOTES, VERIFY_MAX_BYTES, normalizeDigest, verifyTone } from './reportModel.js'

const TONE_TO_BANNER = { success: 'success', danger: 'danger', warning: 'warning', info: 'info' }

/**
 * "PDF DOĞRULA" (Paket D, 2026-12-11): bir denetim izi PDF'inin Site Monitor'ün ürettiği hâliyle aynı olup olmadığını
 * sunucuya sorar — dosya yüklenir (tarayıcıda okunmaz, sunucu dosya özetini kayıtla karşılaştırır) ya da PDF'teki veri
 * özeti yapıştırılır. Sonuç: eşleşti / veri aynı (dosya yeniden üretilmiş) / DEĞİŞTİRİLMİŞ / bulunamadı. Bu bir kurumsal
 * e-imza DEĞİLDİR — ekran bunu açıkça söyler. Kaydın ayrıntısı (takım, aralık, üreten) yalnız takımı okuyabilene gösterilir.
 */
export default function VerifyAuditDialog({ open, onClose }) {
  const t = useT()
  const { lang } = useLanguage()
  const [mode, setMode] = useState('file')
  const [file, setFile] = useState(null)
  const [digest, setDigest] = useState('')
  const [fieldErr, setFieldErr] = useState(null)
  const [busy, setBusy] = useState(false)
  const [result, setResult] = useState(null)
  const [err, setErr] = useState(null)
  const fileRef = useRef(null)
  const alive = useRef(true)

  useEffect(() => {
    alive.current = true
    return () => { alive.current = false }
  }, [])
  useEffect(() => {
    if (!open) return
    setMode('file'); setFile(null); setDigest(''); setFieldErr(null); setResult(null); setErr(null)
  }, [open])

  const pick = (f) => {
    setResult(null); setErr(null)
    if (!f) { setFile(null); return }
    if (f.size > VERIFY_MAX_BYTES) { setFile(null); setFieldErr(t('or.verify.err.tooLarge', Math.round(VERIFY_MAX_BYTES / 1048576))); return }
    setFieldErr(null)
    setFile(f)
  }

  const run = async () => {
    if (busy) return
    setResult(null); setErr(null)
    let call
    if (mode === 'file') {
      if (!file) { setFieldErr(t('or.verify.err.noFile')); return }
      call = () => api.oncallRoutines.verifyAuditFile(file)
    } else {
      const d = normalizeDigest(digest)
      if (!d) { setFieldErr(t('or.verify.err.digest')); return }
      call = () => api.oncallRoutines.verifyAuditDigest(d)
    }
    setFieldErr(null)
    setBusy(true)
    let res
    try {
      res = await call()
    } catch (e) {
      res = thrownResult(e)
    } finally {
      if (alive.current) setBusy(false)
    }
    if (!alive.current) return
    if (res?.success && res.data) setResult(res.data)
    else if (res?.status === 400 && res?.field) setFieldErr(serverText(res, t, 'or.verify.failed'))
    else setErr(res)
  }

  const tone = result ? verifyTone(result.result) : null
  const report = result?.report
  return (
    <ModalShell open={open} onClose={onClose} title={t('or.verify.title')} icon={FileCheck2} size="md" scrollBody busy={busy}
      className={PHONE_FULLSCREEN}
      footer={(
        <>
          <Button type="button" variant="outline" onClick={onClose} className="pointer-coarse:h-10">{t('or.close')}</Button>
          <Button type="button" onClick={run} disabled={busy} data-slot="or-verify-run" className="pointer-coarse:h-10">
            {busy ? t('or.verify.running') : t('or.verify.run')}
          </Button>
        </>
      )}>
      <div className="flex flex-col gap-3" data-slot="or-verify">
        <AlertBanner tone="info" role="note">{t('or.verify.notESignature')}</AlertBanner>
        <SegmentedControl value={mode} onChange={(v) => { setMode(v); setFieldErr(null); setResult(null); setErr(null) }}
          ariaLabel={t('or.verify.mode')}
          options={[{ value: 'file', label: t('or.verify.mode.file') }, { value: 'digest', label: t('or.verify.mode.digest') }]} />
        {mode === 'file' ? (
          <Field label={t('or.verify.fileLabel')} hint={t('or.verify.fileHint', Math.round(VERIFY_MAX_BYTES / 1048576))}
            error={fieldErr} className="mb-0">
            {({ id, describedBy }) => (
              <div className="flex flex-col gap-2 sm:flex-row sm:items-center">
                <Input ref={fileRef} id={id} type="file" accept="application/pdf,.pdf" aria-describedby={describedBy}
                  className="sr-only" data-slot="or-verify-file" onChange={(e) => pick(e.target.files?.[0] || null)} />
                <Button type="button" variant="outline" onClick={() => fileRef.current?.click()} className="pointer-coarse:h-10">
                  <Upload aria-hidden="true" />{t('or.verify.choose')}
                </Button>
                <span className="min-w-0 text-sm [overflow-wrap:anywhere]" data-slot="or-verify-file-name">
                  {file ? file.name : t('or.verify.noFile')}
                </span>
              </div>
            )}
          </Field>
        ) : (
          <Field label={t('or.verify.digestLabel')} hint={t('or.verify.digestHint')} error={fieldErr} className="mb-0">
            {({ id, describedBy, invalid }) => (
              <Textarea id={id} aria-describedby={describedBy} aria-invalid={invalid || undefined} rows={3} value={digest}
                onChange={(e) => setDigest(e.target.value)} data-slot="or-verify-digest" className="font-mono text-sm" spellCheck={false} />
            )}
          </Field>
        )}
        {err && (
          <AlertBanner tone="danger" role="alert">{serverText(err, t, 'or.verify.failed')}</AlertBanner>
        )}
        {result && (
          <div data-slot="or-verify-result" data-result={result.result} data-tone={tone}>
            <AlertBanner tone={TONE_TO_BANNER[tone]} role="status" title={t(`or.verify.result.${result.result}`)}>
              <span className="[overflow-wrap:anywhere]">{t(`or.verify.result.${result.result}.body`)}</span>
            </AlertBanner>
            {PDF_READ_NOTES.includes(result.pdf_read) && (
              <p className="mt-2 text-sm text-muted-foreground [overflow-wrap:anywhere]" data-slot="or-verify-pdf-read"
                data-read={result.pdf_read}>
                {t(`or.verify.pdfRead.${result.pdf_read}`)}
              </p>
            )}
            {result.details_hidden && <p className="text-sm text-muted-foreground">{t('or.verify.detailsHidden')}</p>}
            {report && (
              <dl className="mt-2 grid grid-cols-[auto_1fr] gap-x-3 gap-y-1 text-sm" data-slot="or-verify-report">
                <dt className="text-muted-foreground">{t('or.verify.uid')}</dt><dd className="[overflow-wrap:anywhere]">{report.uid}</dd>
                <dt className="text-muted-foreground">{t('or.verify.team')}</dt><dd className="[overflow-wrap:anywhere]">{report.team_name || '—'}</dd>
                <dt className="text-muted-foreground">{t('or.verify.range')}</dt><dd>{report.from} – {report.to}</dd>
                <dt className="text-muted-foreground">{t('or.verify.createdBy')}</dt><dd className="[overflow-wrap:anywhere]">{report.created_by_name || '—'}</dd>
                <dt className="text-muted-foreground">{t('or.verify.createdAt')}</dt>
                <dd>{report.created_at ? new Date(report.created_at).toLocaleString(lang === 'en' ? 'en-GB' : 'tr-TR',
                  { timeZone: 'Europe/Istanbul', dateStyle: 'medium', timeStyle: 'short' }) : '—'}</dd>
                <dt className="text-muted-foreground">{t('or.verify.dataDigest')}</dt>
                <dd className="font-mono text-xs [overflow-wrap:anywhere]">{report.data_sha256}</dd>
              </dl>
            )}
          </div>
        )}
      </div>
    </ModalShell>
  )
}
