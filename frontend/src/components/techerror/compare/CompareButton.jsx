import { lazy, memo, useCallback, useRef, useState } from 'react'
import { Columns2 } from 'lucide-react'
import { useT } from '../../../i18n/index.jsx'
import { Button } from '@/components/shadcn/button'
import LazySection from '../../ui/LazySection.jsx'
import { hasComparableFields } from './compareModel.js'

// Karşılaştırma paneli tembel parça: düzenleyici açılışında indirilmez, düğmeye ilk basışta gelir
const CompareSheet = lazy(() => import('./CompareSheet.jsx'))

/**
 * "Geçen ay | Bu ay" düğmesi (2026-12-25, B paketi). Memo: yalnız şablon / önceki rapor / dil değişince yeniden çizilir —
 * yazarken değil. Bu ayın değerleri açılış ANINDA `getValues()` ile alınır (taslak + canlı otomatik hesap); panel açıkken
 * düzenleyici etkileşimi kapalıdır (modal), anlık görüntü yeterli.
 */
function CompareButton({ template, data, getValues, resolve, uiLang, period, prevPeriod }) {
  const t = useT()
  const btnRef = useRef(null)
  const [open, setOpen] = useState(false)
  const [snapshot, setSnapshot] = useState(null)
  const [mounted, setMounted] = useState(false)
  const onOpen = useCallback(() => {
    setSnapshot(getValues?.() ?? null)
    setMounted(true)
    setOpen(true)
  }, [getValues])
  const onClose = useCallback(() => setOpen(false), [])
  if (!hasComparableFields(template)) return null
  return (
    <>
      <Button ref={btnRef} type="button" variant="ghost" size="sm" className="pointer-coarse:min-h-10"
        data-slot="te-compare-open" onClick={onOpen} aria-haspopup="dialog">
        <Columns2 aria-hidden="true" /> {t('te.cmp.open')}
      </Button>
      {mounted && (
        <LazySection sectionKey="te-compare" fallback={false}>
          <CompareSheet open={open} onClose={onClose} template={template} data={data} values={snapshot}
            resolve={resolve} uiLang={uiLang} period={period} prevPeriod={prevPeriod} returnFocusRef={btnRef} />
        </LazySection>
      )}
    </>
  )
}

export default memo(CompareButton)
