import { useId } from 'react'
import { Check, Languages, Palette } from 'lucide-react'
import { useT, useLanguage } from '../../i18n/index.jsx'
import { useTheme } from '../../i18n/theme.jsx'
import ThemeSwatch from '../theme/ThemeSwatch.jsx'
import { themeName, schemeLabel } from '../theme/themeLabels.js'
import SegmentedControl from '../ui/SegmentedControl.jsx'
import { Spinner } from '../ui/Progress.jsx'
import { Card, CardContent, CardHeader, CardTitle } from '@/components/shadcn/card'
import { ToggleGroup, ToggleGroupItem } from '@/components/shadcn/toggle-group'

/** Dil adları kendi dillerinde yazılır (çevrilmez) — kullanıcı menüsüyle aynı. */
const LANGS = [{ value: 'tr', label: 'Türkçe' }, { value: 'en', label: 'English' }]

/**
 * Görünüm (D2, 2026-12-03 — "Tercihlerim" bölümü): tema ve arayüz dili. Kullanıcı menüsündeki seçicilerin aynısı — aynı
 * bağlamları (useTheme / useLanguage) yazar, yani seçim anında uygulanır ve menüyle her zaman aynıdır. Yalnız yöneticinin
 * AÇIK bıraktığı temalar listelenir; tema adı kesilmez (sarar). Tema hesabınıza yansıtılır (kişisel tercih aynası), dil
 * bu tarayıcıda kalır (bilinçli — kart bunu söyler).
 *
 * Test kancası: `data-slot="prefs-appearance"`, seçenekler `data-slot="prefs-theme-option"`.
 */
export default function AppearanceCard() {
  const t = useT()
  const { theme, themes, setTheme } = useTheme()
  const { lang, toggle: toggleLang, pending: langPending } = useLanguage()
  const themeLabelId = useId()
  const langLabelId = useId()
  const setLang = (v) => { if (v && v !== lang) toggleLang() }

  return (
    <Card data-slot="prefs-appearance" className="@container/prefs min-w-0 gap-3 py-4 shadow-none">
      <CardHeader className="px-4">
        <CardTitle className="flex items-center gap-2 text-sm">
          <Palette aria-hidden="true" className="size-4 text-primary" />
          {t('prefs.appearance')}
        </CardTitle>
      </CardHeader>
      <CardContent className="flex min-w-0 flex-col gap-4 px-4">
        <div className="flex min-w-0 flex-col gap-2">
          <span id={themeLabelId} className="text-sm font-medium leading-snug">{t('nav.theme')}</span>
          <ToggleGroup type="single" variant="outline" spacing={2} value={theme} aria-labelledby={themeLabelId}
            onValueChange={(v) => v && setTheme(v)} className="grid w-full grid-cols-1 gap-1.5 @xs/prefs:grid-cols-2">
            {themes.map((th) => (
              <ToggleGroupItem key={th.id} value={th.id} data-slot="prefs-theme-option" data-theme-id={th.id}
                className="h-auto min-h-11 w-full justify-start gap-2 px-2 py-1.5 whitespace-normal data-[state=on]:border-primary">
                <ThemeSwatch id={th.id} className="size-5" />
                <span className="flex min-w-0 flex-1 flex-col text-left leading-tight">
                  <span className="[overflow-wrap:anywhere]">{themeName(t, th.id)}</span>{' '}
                  <span className="text-xs text-muted-foreground [overflow-wrap:anywhere]">{schemeLabel(t, th.scheme)}</span>
                </span>
                {th.id === theme && <Check aria-hidden="true" className="size-4 shrink-0 text-primary" />}
              </ToggleGroupItem>
            ))}
          </ToggleGroup>
          <span className="text-xs leading-snug text-muted-foreground">{t('prefs.themeHint')}</span>
        </div>
        <div className="flex min-w-0 flex-col gap-2" data-slot="prefs-language">
          <span id={langLabelId} className="flex items-center gap-2 text-sm font-medium leading-snug">
            <Languages aria-hidden="true" className="size-4 text-muted-foreground" />
            {t('nav.language')}
            {langPending && <Spinner size={14} label={t('nav.langLoading')} />}
          </span>
          <SegmentedControl ariaLabel={t('nav.language')} value={lang} onChange={setLang} options={LANGS} className="self-start" />
          <span className="text-xs leading-snug text-muted-foreground">{t('prefs.langHint')}</span>
        </div>
      </CardContent>
    </Card>
  )
}
