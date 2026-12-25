import { useEffect, useId, useMemo, useRef, useState } from 'react'
import { Copy, Download, FileUp, LayoutGrid, Link2, Pencil, Send, Upload } from 'lucide-react'
import { useT } from '../../i18n/index.jsx'
import ModalShell from '../ui/ModalShell.jsx'
import Field from '../ui/Field.jsx'
import AlertBanner from '../ui/AlertBanner.jsx'
import { Button } from '@/components/shadcn/button'
import { Input } from '@/components/shadcn/input'
import { Textarea } from '@/components/shadcn/textarea'
import { NativeSelect, NativeSelectOption } from '@/components/shadcn/native-select'
import { copyText } from '../../utils/copyText.js'
import { IMPORT_MAX_BYTES, MAX_DASHBOARDS, NAME_MAX, nameProblem, normalizeName, parseImport, shareUrl, shareValue } from './dashboardsModel.js'
import { personalContentOf } from './personalModel.js'

const nameLength = (s) => [...String(s ?? '').trim()].length

/** Ad hatası → çeviri anahtarı (alanın altında gösterilir). */
function nameError(t, raw) {
  const p = nameProblem(raw)
  return p ? t('mydash.boards.err.' + p, NAME_MAX) : null
}

/**
 * Pano adı penceresi (P-A): yeni pano, yeniden adlandırma ve çoğaltma. Ad kuralı sunucuyla aynı (1–40 kod noktası, denetim /
 * yön karakteri yok); hata alanın altında. `onSubmit(name)` false dönerse pencere açık kalır.
 */
export function BoardNameDialog({ title, initial = '', confirmText, onSubmit, onClose }) {
  const t = useT()
  const [name, setName] = useState(initial || '')
  const [tried, setTried] = useState(false)
  const err = nameError(t, name)
  const shownErr = tried || name ? err : null
  const submit = () => {
    setTried(true)
    if (err) return
    const res = onSubmit(normalizeName(name))
    if (res !== false) onClose()
  }
  return (
    <ModalShell open onClose={onClose} title={title} icon={Pencil} size="sm"
      footer={(
        <>
          <Button type="button" variant="outline" className="pointer-coarse:h-10" onClick={onClose}>{t('dlg.cancel')}</Button>
          <Button type="button" className="pointer-coarse:h-10" onClick={submit} data-slot="mydash-board-name-save">{confirmText}</Button>
        </>
      )}>
      <form className="flex min-w-0 flex-col gap-2" data-slot="mydash-board-name" onSubmit={(e) => { e.preventDefault(); submit() }} noValidate>
        <Field label={t('mydash.boards.nameLabel')} name="name" error={shownErr} required
          hint={t('mydash.boards.nameCount', nameLength(name), NAME_MAX)}>
          {({ id, describedBy, invalid }) => (
            <Input id={id} value={name} onChange={(e) => setName(e.target.value)} autoFocus autoComplete="off"
              aria-describedby={describedBy} aria-invalid={invalid} className="pointer-coarse:h-10" data-slot="mydash-board-name-input" />
          )}
        </Field>
      </form>
    </ModalShell>
  )
}

/**
 * İçe aktarma penceresi (P-A). İki giriş: dosya (≤ 64 KB, JSON) ya da yapıştırılan metin; paylaşım bağlantısından gelen pano
 * (`linkResult`) doğrudan önizlemeyle açılır ve eklemeden önce SORULUR. Önizleme: ad (değiştirilebilir), kutu sayısı, bu sürümde
 * çizilmeyen kutular ve kapsamdaki görünmeyen takımlar ("denetlenemedi" ≠ "yok"). Kural sunucuyla aynı (dashboardsModel.parseImport).
 * `onSubmit({name, body})` false dönerse pencere açık kalır (ör. pano tavanı / boyut sınırı — sebep sayfada).
 */
export function ImportDialog({ linkResult = null, knownType, teamCheck, onSubmit, onClose, full = false }) {
  const t = useT()
  const fileRef = useRef(null)
  const textId = useId()
  const [text, setText] = useState('')
  const [result, setResult] = useState(linkResult)
  const [name, setName] = useState(linkResult?.ok ? linkResult.board.name : '')
  const [fileError, setFileError] = useState(null)
  const fromLink = !!linkResult

  const check = (raw) => {
    const r = parseImport(raw, knownType)
    setResult(r)
    if (r.ok) setName(r.board.name)
  }
  const onFile = (e) => {
    const f = e.target.files?.[0]
    e.target.value = ''
    setFileError(null)
    if (!f) return
    if (f.size > IMPORT_MAX_BYTES) { setResult({ ok: false, code: 'tooLarge' }); return }
    const reader = new FileReader()
    reader.onload = () => { const s = String(reader.result ?? ''); setText(s); check(s) }
    reader.onerror = () => setFileError(t('mydash.import.fileUnreadable'))
    reader.readAsText(f)
  }
  const nameErr = result?.ok ? nameError(t, name) : null
  const hidden = useMemo(() => {
    if (!result?.ok || !result.teamIds.length) return { count: 0, state: 'none' }
    if (teamCheck?.state !== 'ok') return { count: result.teamIds.length, state: teamCheck?.state === 'failed' ? 'failed' : 'loading' }
    const n = result.teamIds.filter((id) => !teamCheck.visible.has(Number(id))).length
    return { count: n, state: 'ok' }
  }, [result, teamCheck])
  const submit = () => {
    if (!result?.ok || nameErr || full) return
    const res = onSubmit({ name: normalizeName(name), body: result.board.body })
    if (res !== false) onClose()
  }
  const widgetCount = result?.ok ? (result.board.body.widgets || []).length : 0
  // Eklemeden önce panonun taşıdığı kişisel içerik görünür (inceleme 2026-12-25): hızlı bağlantıların etiketi + hedefi (dış
  // adresin konağı / Site Monitor sayfası) ve "not içeriyor" — paylaşılan bağlantı başka birinden gelir
  const personal = useMemo(() => (result?.ok ? personalContentOf(result.board.body) : { hasNote: false, links: [] }), [result])
  const tabName = (tab, known) => (known ? t(`meta.tab.${tab}.title`) : tab)
  return (
    <ModalShell open onClose={onClose} title={t(fromLink ? 'mydash.import.linkTitle' : 'mydash.import.title')} icon={Upload} size="md" scrollBody
      footer={(
        <>
          <Button type="button" variant="outline" className="pointer-coarse:h-10" onClick={onClose} data-slot="mydash-import-cancel">{t('dlg.cancel')}</Button>
          <Button type="button" className="pointer-coarse:h-10" onClick={submit} disabled={!result?.ok || !!nameErr || full}
            data-slot="mydash-import-add">
            {t('mydash.import.add')}
          </Button>
        </>
      )}>
      <div className="flex min-w-0 flex-col gap-3" data-slot="mydash-import" data-source={fromLink ? 'link' : 'file'}>
        {fromLink ? (
          <p className="m-0 text-sm [overflow-wrap:anywhere]">{t('mydash.import.linkIntro')}</p>
        ) : (
          <>
            <p className="m-0 text-sm text-muted-foreground [overflow-wrap:anywhere]">{t('mydash.import.intro')}</p>
            <div className="flex flex-wrap items-center gap-2">
              <Input ref={fileRef} type="file" accept=".json,application/json" hidden tabIndex={-1} aria-hidden="true"
                onChange={onFile} data-slot="mydash-import-file" />
              <Button type="button" variant="outline" className="pointer-coarse:h-10" onClick={() => fileRef.current?.click()}
                data-slot="mydash-import-pick">
                <FileUp aria-hidden="true" /> {t('mydash.import.pickFile')}
              </Button>
              <span className="text-xs text-muted-foreground">{t('mydash.import.sizeHint')}</span>
            </div>
            <div className="flex min-w-0 flex-col gap-1.5">
              <label htmlFor={textId} className="text-sm font-medium">{t('mydash.import.paste')}</label>
              <Textarea id={textId} value={text} rows={5} spellCheck={false} className="font-mono text-xs"
                onChange={(e) => { setText(e.target.value); setResult(null) }} data-slot="mydash-import-text" />
              <div>
                <Button type="button" variant="outline" size="sm" className="pointer-coarse:h-10" onClick={() => check(text)}
                  disabled={!text.trim()} data-slot="mydash-import-check">
                  {t('mydash.import.check')}
                </Button>
              </div>
            </div>
          </>
        )}
        {fileError && <AlertBanner tone="danger" className="mb-0">{fileError}</AlertBanner>}
        {result && !result.ok && (
          <div data-slot="mydash-import-invalid" data-code={result.code}>
            <AlertBanner tone="danger" className="mb-0">{t('mydash.import.invalid.' + result.code, IMPORT_MAX_BYTES / 1024)}</AlertBanner>
          </div>
        )}
        {result?.ok && (
          <div className="flex min-w-0 flex-col gap-2 rounded-lg border border-border bg-muted/40 p-3" data-slot="mydash-import-preview">
            <Field label={t('mydash.boards.nameLabel')} name="name" error={nameErr} required
              hint={t('mydash.boards.nameCount', nameLength(name), NAME_MAX)}>
              {({ id, describedBy, invalid }) => (
                <Input id={id} value={name} onChange={(e) => setName(e.target.value)} autoComplete="off"
                  aria-describedby={describedBy} aria-invalid={invalid} className="pointer-coarse:h-10" data-slot="mydash-import-name" />
              )}
            </Field>
            <p className="m-0 text-sm" data-slot="mydash-import-count">
              <LayoutGrid className="mr-1 inline size-4 align-text-bottom" aria-hidden="true" />{t('mydash.import.widgets', widgetCount)}
            </p>
            {result.unknownTypes > 0 && (
              <p className="m-0 text-sm text-muted-foreground [overflow-wrap:anywhere]" data-slot="mydash-import-unknown">
                {t('mydash.import.unknown', result.unknownTypes)}
              </p>
            )}
            {hidden.state === 'ok' && hidden.count > 0 && (
              <p className="m-0 text-sm text-amber-800 dark:text-amber-300 [overflow-wrap:anywhere]" data-slot="mydash-import-hidden-teams">
                {t('mydash.import.hiddenTeams', hidden.count)}
              </p>
            )}
            {(hidden.state === 'failed' || hidden.state === 'loading') && (
              <p className="m-0 text-sm text-muted-foreground [overflow-wrap:anywhere]" data-slot="mydash-import-teams-unknown">
                {t(hidden.state === 'failed' ? 'mydash.import.teamsUnchecked' : 'mydash.import.teamsChecking')}
              </p>
            )}
            {personal.links.length > 0 && (
              <div className="flex min-w-0 flex-col gap-1" data-slot="mydash-import-links">
                <p className="m-0 text-sm font-medium">
                  <Link2 className="mr-1 inline size-4 align-text-bottom" aria-hidden="true" />{t('mydash.import.links', personal.links.length)}
                </p>
                <ul className="m-0 flex min-w-0 list-none flex-col gap-1 p-0">
                  {personal.links.map((l, i) => (
                    <li key={i} className="min-w-0 text-sm [overflow-wrap:anywhere]" data-slot="mydash-import-link" data-kind={l.kind}>
                      <span className="font-medium">{l.label}</span>
                      <span className="text-muted-foreground">
                        {' — '}{l.kind === 'url' ? l.host : t('mydash.import.linkTab', tabName(l.tab, l.known))}
                      </span>
                    </li>
                  ))}
                </ul>
              </div>
            )}
            {personal.hasNote && (
              <p className="m-0 text-sm text-amber-800 dark:text-amber-300 [overflow-wrap:anywhere]" data-slot="mydash-import-note">
                {t('mydash.import.hasNote')}
              </p>
            )}
            <p className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">{t('mydash.import.asNew')}</p>
          </div>
        )}
        {full && (
          <div data-slot="mydash-import-full">
            <AlertBanner tone="warning" className="mb-0">{t('mydash.boards.full', MAX_DASHBOARDS)}</AlertBanner>
          </div>
        )}
      </div>
    </ModalShell>
  )
}

/**
 * Paylaşım penceresi (P-A): pano küçükse (base64url ≤ ~2 KB) kopyalanabilir bağlantı; büyükse "dosya olarak dışa aktarın"
 * (bağlantı adres çubuğuna sığmaz). Bağlantıyı açan kişiye eklemeden önce sorulur; kişi verisi taşınmaz.
 */
export function ShareDialog({ exported, onExport, onClose }) {
  const t = useT()
  const inputId = useId()
  const [copied, setCopied] = useState(null)
  const sv = useMemo(() => shareValue(exported), [exported])
  const url = sv.ok ? shareUrl(sv.value) : ''
  const copy = async () => {
    const ok = await copyText(url)
    setCopied(ok ? 'ok' : 'failed')
  }
  return (
    <ModalShell open onClose={onClose} title={t('mydash.share.title', exported?.name || '')} icon={Link2} size="md"
      footer={<Button type="button" variant="outline" className="pointer-coarse:h-10" onClick={onClose}>{t('mydash.close')}</Button>}>
      <div className="flex min-w-0 flex-col gap-3" data-slot="mydash-share" data-state={sv.ok ? 'ok' : 'tooLarge'}>
        {sv.ok ? (
          <>
            <p className="m-0 text-sm [overflow-wrap:anywhere]">{t('mydash.share.intro')}</p>
            <label htmlFor={inputId} className="text-sm font-medium">{t('mydash.share.link')}</label>
            <Input id={inputId} readOnly value={url} onFocus={(e) => e.target.select()} className="font-mono text-xs pointer-coarse:h-10"
              data-slot="mydash-share-url" />
            <div className="flex flex-wrap items-center gap-2">
              <Button type="button" className="pointer-coarse:h-10" onClick={copy} data-slot="mydash-share-copy">
                <Copy aria-hidden="true" /> {t('mydash.share.copy')}
              </Button>
              <span className="text-sm text-muted-foreground" role="status" aria-live="polite" data-slot="mydash-share-status">
                {copied === 'ok' ? t('mydash.share.copied') : copied === 'failed' ? t('mydash.share.copyFailed') : ''}
              </span>
            </div>
            <p className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">{t('mydash.share.note')}</p>
          </>
        ) : (
          <>
            <AlertBanner tone="info" className="mb-0">{t('mydash.share.tooLarge')}</AlertBanner>
            <div>
              <Button type="button" className="pointer-coarse:h-10" onClick={onExport} data-slot="mydash-share-export">
                <Download aria-hidden="true" /> {t('mydash.boards.export')}
              </Button>
            </div>
          </>
        )}
      </div>
    </ModalShell>
  )
}

/**
 * Takım panosu yayımlama penceresi (P-A): yönetici etkin panosunu yönettiği bir takıma yayımlar. Takımda zaten pano varsa
 * onun yerini alır (sürüm denetimli — arada başkası değiştirdiyse 409: kim / ne zaman söylenir, liste yenilenir).
 * `onPublish({teamId, name, version})` → istek yanıtı; pencere sonucu kendi gösterir.
 */
export function PublishDialog({ boardName, body = null, manageable = [], onPublish, onClose, onDone, onStale }) {
  const t = useT()
  // Yayımlama gövdenin TAMAMINI kopyalar (inceleme 2026-12-25): not metni, hızlı bağlantılar, kutu adları ve kapsam takımları
  // takımın her üyesine görünür — pano not / bağlantı taşıyorsa ayrıca uyarılır
  const personal = useMemo(() => personalContentOf(body), [body])
  const hasPersonal = personal.hasNote || personal.links.length > 0
  const teamSelId = useId()
  const teams = useMemo(() => manageable.filter((m) => m && Number.isInteger(Number(m.team_id))), [manageable])
  const [teamId, setTeamId] = useState(() => (teams[0] ? String(teams[0].team_id) : ''))
  const [name, setName] = useState(boardName || '')
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState(null)
  const aliveRef = useRef(true)
  useEffect(() => { aliveRef.current = true; return () => { aliveRef.current = false } }, [])
  const team = teams.find((m) => String(m.team_id) === teamId) || null
  const nameErr = name ? nameError(t, name) : t('mydash.boards.err.empty', NAME_MAX)
  const submit = async () => {
    if (busy || !team || nameErr) return
    setBusy(true)
    setError(null)
    let res = null
    try {
      res = await onPublish({ teamId: Number(team.team_id), name: normalizeName(name), version: Number(team.version) || 0 })
    } catch {
      res = null
    } finally {
      if (aliveRef.current) setBusy(false)
    }
    if (!aliveRef.current) return
    if (res?.success) { onDone?.(res, team); onClose(); return }
    if (res?.code === 'CONCURRENT_MODIFICATION') {
      onStale?.()
      setError({ tone: 'warning', text: t('mydash.team.conflict', res.published_by_name || t('mydash.team.someone')), conflict: true })
      return
    }
    if (Number(res?.status) === 403) { setError({ tone: 'danger', text: t('mydash.team.noPermission') }); return }
    if (Number(res?.status) === 405 || (Number(res?.status) === 404 && res?.code !== 'TEAM_NOT_FOUND')) {
      setError({ tone: 'warning', text: t('mydash.team.unsupported') }); return
    }
    setError({ tone: 'danger', text: res?.error || t('mydash.team.publishFailed') })
  }
  return (
    <ModalShell open onClose={onClose} title={t('mydash.team.publishTitle')} icon={Send} size="md" busy={busy}
      footer={(
        <>
          <Button type="button" variant="outline" className="pointer-coarse:h-10" onClick={onClose} disabled={busy}>{t('dlg.cancel')}</Button>
          <Button type="button" className="pointer-coarse:h-10" onClick={submit} disabled={busy || !team || !!nameErr}
            aria-busy={busy || undefined} data-slot="mydash-publish-save">
            {t('mydash.team.publish')}
          </Button>
        </>
      )}>
      <form className="flex min-w-0 flex-col gap-3" data-slot="mydash-publish" onSubmit={(e) => { e.preventDefault(); submit() }} noValidate>
        <p className="m-0 text-sm [overflow-wrap:anywhere]">{t('mydash.team.publishIntro')}</p>
        <div className="flex min-w-0 flex-col gap-1.5">
          <label htmlFor={teamSelId} className="text-sm font-medium">{t('mydash.team.teamLabel')}</label>
          <NativeSelect id={teamSelId} value={teamId} onChange={(e) => { setTeamId(e.target.value); setError(null) }}
            data-slot="mydash-publish-team">
            {teams.map((m) => (
              <NativeSelectOption key={m.team_id} value={String(m.team_id)}>{m.team_name || t('mydash.wscope.teamUnnamed')}</NativeSelectOption>
            ))}
          </NativeSelect>
        </div>
        {team?.published && (
          <p className="m-0 text-sm text-amber-800 dark:text-amber-300 [overflow-wrap:anywhere]" data-slot="mydash-publish-replaces">
            {t('mydash.team.replaces', team.name || t('mydash.team.unnamedBoard'))}
          </p>
        )}
        <Field label={t('mydash.boards.nameLabel')} name="name" error={name ? nameErr : null} required
          hint={t('mydash.boards.nameCount', nameLength(name), NAME_MAX)}>
          {({ id, describedBy, invalid }) => (
            <Input id={id} value={name} onChange={(e) => setName(e.target.value)} autoComplete="off"
              aria-describedby={describedBy} aria-invalid={invalid} className="pointer-coarse:h-10" data-slot="mydash-publish-name" />
          )}
        </Field>
        <p className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">{t('mydash.team.publishNote')}</p>
        <p className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]" data-slot="mydash-publish-copies">
          {t('mydash.team.publishCopies')}
        </p>
        {hasPersonal && (
          <div data-slot="mydash-publish-personal">
            <AlertBanner tone="warning" className="mb-0">{t('mydash.team.publishPersonal')}</AlertBanner>
          </div>
        )}
        {error && (
          <div data-slot="mydash-publish-error" data-conflict={error.conflict ? 'true' : undefined}>
            <AlertBanner tone={error.tone} className="mb-0">{error.text}</AlertBanner>
          </div>
        )}
      </form>
    </ModalShell>
  )
}
