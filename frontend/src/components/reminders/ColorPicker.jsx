import { useId } from 'react'
import { Check } from 'lucide-react'
import { Button } from '@/components/shadcn/button'
import { cn } from '@/lib/utils'
import { useT } from '../../i18n/index.jsx'
import { LIST_COLORS, colorVars } from './reminderModel.js'

/**
 * Liste rengi seçici (2026-12-11): sabit palet (`LIST_COLORS`), her renk 40 px dokunma hedefi, seçili renk onay simgeli ve
 * `aria-pressed`. Renk adları yazıyla da söylenir (renk körlüğü / ekran okuyucu). Tema renkleri: açıkta `light`, koyuda `dark`.
 */
export default function ColorPicker({ value, onChange, label, disabled = false }) {
  const t = useT()
  const labelId = useId()
  return (
    <div className="flex min-w-0 flex-col gap-1.5" data-slot="rm-color-picker">
      <span id={labelId} className="text-sm font-semibold">{label}</span>
      <div role="group" aria-labelledby={labelId} className="flex flex-wrap gap-1.5">
        {LIST_COLORS.map((c) => {
          const on = c.key === value
          return (
            <Button key={c.key} type="button" variant="outline" size="icon" disabled={disabled}
              aria-pressed={on} aria-label={t(`rm.color.${c.key}`)} title={t(`rm.color.${c.key}`)}
              data-slot="rm-color" data-color={c.key} style={colorVars(c.key)}
              onClick={() => onChange(c.key)}
              className={cn('size-10 rounded-full p-0 [--rm-c:var(--rm-cl)] dark:[--rm-c:var(--rm-cd)]',
                on && 'ring-2 ring-ring ring-offset-2 ring-offset-background')}>
              <span aria-hidden="true" className="flex size-6 items-center justify-center rounded-full bg-(--rm-c) text-background">
                {on && <Check className="size-4" strokeWidth={3} />}
              </span>
            </Button>
          )
        })}
      </div>
    </div>
  )
}
