import { useId } from 'react'
import { House } from 'lucide-react'
import { useT } from '../../i18n/index.jsx'
import { useUserPrefs } from '../../hooks/useUserPrefs.js'
import { resolveLandingTab } from '../../hooks/userPrefsModel.js'
import { Card, CardContent, CardHeader, CardTitle } from '@/components/shadcn/card'
import { Label } from '@/components/shadcn/label'
import { NativeSelect, NativeSelectOption } from '@/components/shadcn/native-select'

/**
 * "Açılış sekmesi" (2026-10-02, öneri 23) — Etkinliklerim yan kartı (push tercihlerinin yanında, kullanıcının kişisel
 * ayarları). Seçenekler App'ten gelir: kullanıcının GERÇEKTEN açabildiği sekmeler (utils/landingTabs.js — App.jsx / Nav
 * görünürlük kurallarıyla aynı). Varsayılan "Pano (varsayılan)" = saklanan değer yok → bugünkü davranış.
 *
 * <p>Seçim kişisel tercih belgesine yazılır (iyimser; 1 sn toplu PUT). App yalnız adreste `?tab=` (ya da başka bir derin
 * bağlantı paramı) YOKKEN ve tercihler yüklendikten sonra uygular — bağlantıyla gelen sayfa her zaman kazanır. Tercihler
 * yüklenemediyse seçici kapalıdır (yazmak sunucudaki değeri bilmeden ezerdi).
 *
 * <p>Telefonda farklı açılış (D2 2026-12-03): ikinci seçici `landingTabPhone` — ekran 768 px'ten darken (telefon) önce o
 * uygulanır; "Yukarıdakiyle aynı" = saklanan değer yok. Aynı görünürlük ve "derin bağlantı kazanır" kuralı.
 *
 * Test kancaları: `data-slot="landing-tab"`, telefon seçicisi `data-slot="landing-tab-phone"`.
 */
export default function LandingTabCard({ options = [] }) {
  const t = useT()
  const prefs = useUserPrefs()
  const selectId = useId()
  const hintId = useId()
  const phoneId = useId()
  const phoneHintId = useId()
  const ids = options.map((o) => o.id)
  const value = resolveLandingTab(prefs.landingTab, ids) ?? ''
  const phoneValue = resolveLandingTab(prefs.landingTabPhone, ids) ?? ''
  return (
    <Card data-slot="landing-tab" className="min-w-0 gap-3 py-4 shadow-none">
      <CardHeader className="px-4">
        <CardTitle className="flex items-center gap-2 text-sm">
          <House aria-hidden="true" className="size-4 text-primary" />{t('landing.title')}
        </CardTitle>
      </CardHeader>
      <CardContent className="flex min-w-0 flex-col gap-1.5 px-4">
        <Label htmlFor={selectId} className="leading-snug">{t('landing.label')}</Label>
        <div className="min-w-0 [&>*]:w-full">
          <NativeSelect id={selectId} value={value} disabled={!prefs.ready} aria-describedby={hintId}
            onChange={(e) => prefs.setLandingTab(e.target.value || null)} className="w-full pointer-coarse:h-10">
            <NativeSelectOption value="">{t('landing.default')}</NativeSelectOption>
            {options.map((o) => <NativeSelectOption key={o.id} value={o.id}>{t(o.labelKey)}</NativeSelectOption>)}
          </NativeSelect>
        </div>
        <span id={hintId} className="text-xs leading-snug text-muted-foreground">
          {prefs.status === 'failed' ? t('landing.unavailable') : t('landing.hint')}
        </span>
        <Label htmlFor={phoneId} className="mt-2 leading-snug">{t('landing.phoneLabel')}</Label>
        <div className="min-w-0 [&>*]:w-full" data-slot="landing-tab-phone">
          <NativeSelect id={phoneId} value={phoneValue} disabled={!prefs.ready} aria-describedby={phoneHintId}
            onChange={(e) => prefs.setLandingTabPhone(e.target.value || null)} className="w-full pointer-coarse:h-10">
            <NativeSelectOption value="">{t('landing.phoneSame')}</NativeSelectOption>
            {options.map((o) => <NativeSelectOption key={o.id} value={o.id}>{t(o.labelKey)}</NativeSelectOption>)}
          </NativeSelect>
        </div>
        <span id={phoneHintId} className="text-xs leading-snug text-muted-foreground">{prefs.status === 'failed' ? t('landing.unavailable') : t('landing.phoneHint')}</span>
      </CardContent>
    </Card>
  )
}
