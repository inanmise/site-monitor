import { useCallback, useEffect, useId, useRef, useState } from 'react'
import { Check, Copy } from 'lucide-react'
import { useLanguage, useT } from '../../i18n/index.jsx'
import { useIsMobile } from '../../hooks/use-mobile.js'
import { personalKey } from '../../utils/personalStorage.js'
import { copyText } from '../../utils/copyText.js'
import SegmentedControl from '../ui/SegmentedControl.jsx'
import { Button } from '@/components/shadcn/button'
import { Label } from '@/components/shadcn/label'
import { NativeSelect, NativeSelectOptGroup, NativeSelectOption } from '@/components/shadcn/native-select'
import { cn } from '@/lib/utils'
import {
  EXAMPLE_GROUPS, EXAMPLE_PREF_BASE, KEYLESS_EXAMPLES, buildExample, groupOfExample, normalizeExampleId,
} from './heartbeatExamplesModel.js'

/**
 * Etiketli "Kopyala" düğmesi — geri bildirim YERİNDE (2 sn "Kopyalandı"), tost YOK: kopyalanan metin (anahtar dahil) asla
 * bir tosta, günlüğe ya da depoya yazılmaz. Kopyalanamazsa sessiz: kullanıcı metni elle seçebilir (kod bloğu seçilebilir).
 */
export function CopyTextButton({ value, label, copiedLabel, slot, className, size = 'sm', variant = 'outline' }) {
  const t = useT()
  const [copied, setCopied] = useState(false)
  const timer = useRef(null)
  useEffect(() => () => clearTimeout(timer.current), [])
  async function onCopy() {
    if (!(await copyText(value))) return
    setCopied(true)
    clearTimeout(timer.current)
    timer.current = setTimeout(() => setCopied(false), 2000)
  }
  return (
    <Button type="button" size={size} variant={variant} data-slot={slot} data-copied={copied ? 'true' : undefined}
      className={cn('pointer-coarse:h-10', className)} onClick={onCopy}>
      {copied ? <Check aria-hidden="true" /> : <Copy aria-hidden="true" />}
      {copied ? (copiedLabel || t('hbm.copied')) : (label || t('hbm.copy'))}
    </Button>
  )
}

/**
 * Kopyalanabilir kod bloğu. SARAR (`whitespace-pre-wrap [overflow-wrap:anywhere]`) — telefonda yatay sayfa kaydırması yok, uzun
 * adres / anahtar satırı kırılır. Uzun örnek (systemd, Kubernetes) KENDİ içinde dikey kayar (`maxHeight`); kayan bölge klavyeyle
 * odaklanabilir (`tabIndex=0`, adı başlık). Başlık satırı: etiket + kopyala düğmesi (dokunmatikte 40 px).
 */
export function CodeBlock({ code, title, copyLabel, slot = 'hbm-code', className, scroll = false, ariaLabel }) {
  return (
    <div data-slot={slot} className={cn('flex min-w-0 flex-col gap-1.5', className)}>
      <div className="flex min-w-0 flex-wrap items-center justify-between gap-2">
        {title && <span className="min-w-0 text-xs font-semibold text-foreground [overflow-wrap:anywhere]">{title}</span>}
        <CopyTextButton value={code} label={copyLabel} slot={`${slot}-copy`} />
      </div>
      <pre tabIndex={scroll ? 0 : undefined} aria-label={scroll ? (ariaLabel || title || undefined) : undefined}
        data-scroll={scroll ? 'true' : undefined}
        className={cn('m-0 rounded-md border bg-muted/50 p-3 font-mono text-[12px] leading-relaxed whitespace-pre-wrap [overflow-wrap:anywhere] text-foreground dark:bg-muted/30',
          scroll && 'max-h-[26rem] overflow-y-auto focus-visible:ring-[3px] focus-visible:ring-ring/50 focus-visible:outline-none')}>
        <code>{code}</code>
      </pre>
    </div>
  )
}

/** Son seçilen örneği okur (kişisel depolama; okunamazsa varsayılan). */
function readExamplePref() {
  try { return normalizeExampleId(localStorage.getItem(personalKey(EXAMPLE_PREF_BASE))) } catch { return normalizeExampleId(null) }
}
function writeExamplePref(id) {
  try { localStorage.setItem(personalKey(EXAMPLE_PREF_BASE), id) } catch { /* depolama kapalı: yalnız bu pencerede hatırlanır */ }
}

/**
 * Sinyal gönderme örnekleri — dört grup (Kabuk, Windows, Diller, Zamanlayıcı ve CI), 23 örnek
 * ({@link EXAMPLE_GROUPS}; kod {@link buildExample}, açıklamalar arayüz dilinde).
 *
 * <p>Seçici: geniş ekranda iki sarmalanan bölümlü düğme dizisi (grup + örnek), telefonda gruplu tek açılır liste. Son seçilen
 * örnek tarayıcı başına hatırlanır (`sm.notify.hbExample:<kullanıcı>` — kişisel depolama, çıkışta silinir).
 *
 * <p>`keyValue` YALNIZ kullanıcı açıkça istediğinde verilir (anahtarın gösterildiği pencere / "Örneklerde anahtarımı göster");
 * zamanlayıcı ve CI örnekleri ({@link KEYLESS_EXAMPLES}) anahtarı YİNE gizli bilgiden okur. Başka her yerde null →
 * örnekler ortam değişkenini (`$SM_HEARTBEAT_KEY`) kullanır; anahtar sayfada yazılmaz.
 * Test kancaları: `hbm-examples` (+ `data-variant`, `data-group`), seçici `hbm-ex-groups` / `hbm-ex-variants` / `hbm-ex-select`,
 * açıklama `hbm-ex-hint`, kod `hbm-example-code`, not `hbm-ex-key-note` (+ `data-kind` env|embedded|keyless).
 */
export default function HeartbeatExamples({ pingUrl, keyValue = null, className }) {
  const t = useT()
  const { lang } = useLanguage()
  const isMobile = useIsMobile()
  const selectId = useId()
  const [selected, setSelected] = useState(readExamplePref)
  const group = groupOfExample(selected)
  const pick = useCallback((id) => {
    const next = normalizeExampleId(id)
    setSelected(next)
    writeExamplePref(next)
  }, [])
  const keyless = KEYLESS_EXAMPLES.includes(selected)
  const code = buildExample(selected, { pingUrl, key: keyValue, lang })
  const noteKind = !keyValue ? 'env' : keyless ? 'keyless' : 'embedded'
  const groupOptions = EXAMPLE_GROUPS.map((g) => ({ value: g.id, label: t(`hbm.ex.group.${g.id}`) }))
  const variantOptions = (EXAMPLE_GROUPS.find((g) => g.id === group)?.examples || []).map((id) => ({ value: id, label: t(`hbm.ex.tab.${id}`) }))
  return (
    <div data-slot="hbm-examples" data-variant={selected} data-group={group} className={cn('flex min-w-0 flex-col gap-2', className)}>
      {isMobile ? (
        <div className="flex min-w-0 flex-col gap-1.5 [&>[data-slot=native-select-wrapper]]:w-full">
          <Label htmlFor={selectId} className="text-xs font-semibold text-muted-foreground">{t('hbm.ex.pick')}</Label>
          <NativeSelect id={selectId} data-slot="hbm-ex-select" value={selected} onChange={(e) => pick(e.target.value)} className="w-full">
            {EXAMPLE_GROUPS.map((g) => (
              <NativeSelectOptGroup key={g.id} label={t(`hbm.ex.group.${g.id}`)}>
                {g.examples.map((id) => <NativeSelectOption key={id} value={id}>{t(`hbm.ex.tab.${id}`)}</NativeSelectOption>)}
              </NativeSelectOptGroup>
            ))}
          </NativeSelect>
        </div>
      ) : (
        <div className="flex min-w-0 flex-col gap-1.5">
          <div data-slot="hbm-ex-groups">
            <SegmentedControl value={group} onChange={(g) => pick(EXAMPLE_GROUPS.find((x) => x.id === g)?.examples[0])}
              options={groupOptions} ariaLabel={t('hbm.ex.groupLabel')} className="flex w-full flex-wrap" itemClassName="flex-1 basis-28" />
          </div>
          <div data-slot="hbm-ex-variants">
            <SegmentedControl value={selected} onChange={pick} options={variantOptions} ariaLabel={t('hbm.ex.pick')}
              className="flex w-full flex-wrap bg-transparent p-0" itemClassName="flex-1 basis-28 border border-border" />
          </div>
        </div>
      )}
      <p data-slot="hbm-ex-hint" className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">{t(`hbm.ex.hint.${selected}`)}</p>
      <CodeBlock slot="hbm-example-code" code={code} copyLabel={t('hbm.ex.copy')} scroll ariaLabel={t(`hbm.ex.tab.${selected}`)} />
      <p data-slot="hbm-ex-key-note" data-kind={noteKind} className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">
        {noteKind === 'env' ? t('hbm.ex.keyFromEnv') : noteKind === 'keyless' ? t('hbm.ex.keylessNote') : t('hbm.ex.keyEmbedded')}
      </p>
    </div>
  )
}
