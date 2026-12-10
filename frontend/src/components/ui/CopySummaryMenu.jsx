import { ChevronDown, ClipboardCopy, FileText, Hash } from 'lucide-react'
import { useT } from '../../i18n/index.jsx'
import { useToast } from './Toast.jsx'
import { copyText } from '../../utils/copyText.js'
import { Button } from '@/components/shadcn/button'
import {
  DropdownMenu, DropdownMenuContent, DropdownMenuItem, DropdownMenuTrigger,
} from '@/components/shadcn/dropdown-menu'
import { cn } from '@/lib/utils'

/**
 * "Özeti kopyala" (2026-12-03, D1): düz metin ya da Markdown. `build()` → `{ text, markdown }` (utils/shareSummary) yalnız
 * seçim anında çağrılır — açık pencerenin güncel verisiyle. Kopyalama kademeleri `copyText`'te; geri bildirim toast.
 * `variant="icon"` satır içi (7/24 konsolu) — erişilebilir ad satırı ayırt eder (`rowLabel`), dokunmatikte 40 px.
 * Tıklama yayılmaz (tıklanabilir satır / kart içinde açılabilir).
 */
export default function CopySummaryMenu({ build, variant = 'button', rowLabel = null, className }) {
  const t = useT()
  const toast = useToast()
  const label = t('sum.copy')
  const name = rowLabel ? t('a11y.rowAction', rowLabel, label) : label

  async function copy(format) {
    let built = null
    try { built = build?.() } catch { built = null }
    const value = built ? (format === 'md' ? built.markdown : built.text) : ''
    if (value && await copyText(value)) toast.success(format === 'md' ? t('sum.copiedMd') : t('sum.copied'))
    else toast.error(t('sum.copyFailed'))
  }

  return (
    <DropdownMenu modal={false}>
      <DropdownMenuTrigger asChild>
        {variant === 'icon' ? (
          <Button type="button" variant="ghost" size="icon-sm" data-slot="copy-summary" title={label} aria-label={name}
            className={cn('text-muted-foreground pointer-coarse:size-10', className)} onClick={(e) => e.stopPropagation()}>
            <ClipboardCopy aria-hidden="true" />
          </Button>
        ) : (
          <Button type="button" variant="outline" size="sm" data-slot="copy-summary" aria-label={name}
            className={cn('h-9 gap-1.5 pointer-coarse:h-10', className)} onClick={(e) => e.stopPropagation()}>
            <ClipboardCopy aria-hidden="true" />{label}<ChevronDown aria-hidden="true" className="size-3.5 opacity-70" />
          </Button>
        )}
      </DropdownMenuTrigger>
      <DropdownMenuContent align="end" collisionPadding={8} className="z-(--z-menu)" onClick={(e) => e.stopPropagation()}>
        <DropdownMenuItem data-format="text" className="pointer-coarse:min-h-10"
          onSelect={() => { copy('text') }}>
          <FileText aria-hidden="true" />{t('sum.asText')}
        </DropdownMenuItem>
        <DropdownMenuItem data-format="md" className="pointer-coarse:min-h-10"
          onSelect={() => { copy('md') }}>
          <Hash aria-hidden="true" />{t('sum.asMarkdown')}
        </DropdownMenuItem>
      </DropdownMenuContent>
    </DropdownMenu>
  )
}
