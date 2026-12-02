import { useEffect, useRef, useState } from 'react'
import { Check, Copy } from 'lucide-react'
import { useT } from '../../i18n/index.jsx'
import { copyText } from '../../utils/copyText.js'
import SegmentedControl from '../ui/SegmentedControl.jsx'
import { Button } from '@/components/shadcn/button'
import { cn } from '@/lib/utils'
import { buildExamples } from './heartbeatModel.js'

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
 * Kopyalanabilir kod bloğu. SARAR (`whitespace-pre-wrap break-all`) — telefonda yatay kaydırma yok, uzun adres / anahtar
 * satırı kırılır. Başlık satırı: etiket + kopyala düğmesi.
 */
export function CodeBlock({ code, title, copyLabel, slot = 'hbm-code', className }) {
  return (
    <div data-slot={slot} className={cn('flex min-w-0 flex-col gap-1.5', className)}>
      <div className="flex min-w-0 flex-wrap items-center justify-between gap-2">
        {title && <span className="min-w-0 text-xs font-semibold text-foreground [overflow-wrap:anywhere]">{title}</span>}
        <CopyTextButton value={code} label={copyLabel} slot={`${slot}-copy`} />
      </div>
      <pre className="m-0 rounded-md border bg-muted/50 p-3 font-mono text-[12px] leading-relaxed whitespace-pre-wrap break-all text-foreground dark:bg-muted/30">
        <code>{code}</code>
      </pre>
    </div>
  )
}

const VARIANTS = ['bash', 'wrapper', 'powershell', 'powershellFail', 'cron']

/**
 * Sinyal gönderme örnekleri (bash tek satır, sarmalayıcı betik, PowerShell 5.1, PowerShell hata dalı, crontab notu).
 *
 * <p>`keyValue` YALNIZ anahtarın bir kez gösterildiği pencerede verilir (örnek anahtarla doldurulur). Başka her yerde null →
 * örnekler ortam değişkenini (`$SM_HEARTBEAT_KEY`) kullanır; anahtar sayfada hiçbir zaman yazılmaz.
 * Test kancaları: `hbm-examples` (+ `data-variant`), kod `hbm-example-code`.
 */
export default function HeartbeatExamples({ pingUrl, keyValue = null, className }) {
  const t = useT()
  const [variant, setVariant] = useState('bash')
  const ex = buildExamples(pingUrl, keyValue)
  const options = VARIANTS.map((v) => ({ value: v, label: t(`hbm.ex.tab.${v}`) }))
  return (
    <div data-slot="hbm-examples" data-variant={variant} className={cn('flex min-w-0 flex-col gap-2', className)}>
      <SegmentedControl value={variant} onChange={setVariant} options={options} ariaLabel={t('hbm.ex.title')}
        className="flex w-full flex-wrap" itemClassName="flex-1 basis-28" />
      <p className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">{t(`hbm.ex.hint.${variant}`)}</p>
      <CodeBlock slot="hbm-example-code" code={ex[variant]} copyLabel={t('hbm.ex.copy')} />
      {!keyValue && <p className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">{t('hbm.ex.keyFromEnv')}</p>}
    </div>
  )
}
