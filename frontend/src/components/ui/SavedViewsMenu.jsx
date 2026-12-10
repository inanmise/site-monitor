import { useEffect, useRef, useState } from 'react'
import { Bookmark, BookmarkPlus, Check, Link2, Pencil, Star, Trash2 } from 'lucide-react'
import { useT } from '../../i18n/index.jsx'
import { useUserPrefs } from '../../hooks/useUserPrefs.js'
import {
  MAX_VIEWS_PER_LIST, pickParams, sameParams, isViewsMigrated, mergeLegacyViews, searchIsCleanFor, viewLink,
} from '../../hooks/userPrefsModel.js'
import { flushUrlQuerySync } from '../../hooks/useUrlQuerySync.js'
import { applyTabView } from '../../utils/navigate.js'
import { copyText } from '../../utils/copyText.js'
import { useDialog } from './Dialog.jsx'
import { useToast } from './Toast.jsx'
import { Badge } from '@/components/shadcn/badge'
import { Button } from '@/components/shadcn/button'
import { Spinner } from '@/components/shadcn/spinner'
import {
  DropdownMenu, DropdownMenuContent, DropdownMenuGroup, DropdownMenuItem, DropdownMenuLabel, DropdownMenuRadioGroup,
  DropdownMenuRadioItem, DropdownMenuSeparator, DropdownMenuSub, DropdownMenuSubContent, DropdownMenuSubTrigger, DropdownMenuTrigger,
} from '@/components/shadcn/dropdown-menu'
import { cn } from '@/lib/utils'

/**
 * "Görünümler" — liste başına KAYITLI GÖRÜNÜMLER (2026-10-02, öneri 23). Genel shadcn DropdownMenu: kayıtlı görünümler
 * (dokununca uygulanır; şu anki görünüm ✓) · "Bu görünümü kaydet…" (ad istemi `useDialog().showPrompt`) · Yeniden adlandır /
 * Sil alt menüleri (silme onaylı). Görünüm = o sekmenin O ANKİ sayfa-durumu URL parametreleri (`keys` tam adlar, `prefix`
 * önekli aile, `exclude` geçici durumlar — açık ayrıntı, pencere, sayfa numarası). Kaydetmeden önce bekleyen
 * debounce'lu URL yazımları boşaltılır (son yazılan arama da görünüme girsin).
 *
 * <p>Uygulama `applyTabView(tab, params)`: App sekmenin TÜM sayfa-durumu paramlarını silip görünümünkileri yazar ve sayfayı
 * yeniden bağlar — sayfalar durumlarını URL'den okuduğu için görünüm olduğu gibi yürürlüğe girer.
 *
 * <p>Saklama: kişisel tercih belgesi (`savedViews.<listKey>`, sunucuda; hooks/useUserPrefs). Tercihler yüklenmeden HİÇ
 * çizilmez — kayıtlı görünüm kullanmayan için araç çubuğundaki tek fark bu küçük düğmedir.
 *
 * <p><b>Varsayılan görünüm + bağlantı (D2, 2026-12-03):</b> "Varsayılan görünüm" alt menüsü bir görünümü listenin
 * varsayılanı yapar (`default: true`, liste başına bir). Adres-tabanlı listelerde (listKey = sekme) App onu sekmeye
 * menüden / açılıştan TEMİZ girişte (derin bağlantı yokken) bağlanmadan önce adrese yazar; durum-tabanlı listelerde
 * (`onApply` + `applyDefault`) bu bileşen bağlanırken adres o listenin parametrelerinden temizse BİR KEZ uygular. Derin
 * bağlantı / paylaşılan adres HER ZAMAN kazanır. "Bağlantıyı kopyala" şu anki ya da kayıtlı görünümün adresini panoya
 * koyar (yalnız sayfanın adresten okuduğu parametreler — `linkKeys` / `linkPrefix`; sütun seçimi gibi kişisel ayarlar
 * paylaşılmaz).
 *
 * <p><b>Eski kayıtlar (D2):</b> Tüm Sertifikalar ön ayarları, Envanter görünümleri ve Denetim Kaydı görünümleri artık bu
 * bileşende. `legacy()` eski localStorage kayıtlarını bu biçime çevirir; liste yeni yapıya taşınmadıysa menüde görünür,
 * İLK yazımda yeni yapıya kopyalanır (`adoptLegacyViews`, işaret `sm.views.migrated`). Eski anahtar SİLİNMEZ.
 * `quickViews` hazır görünümleri (Denetim Kaydı senaryoları) ayrı bir grup olarak çizer — etkin olana basmak temizler.
 *
 * <p>Telefonda `labelClassName` ile etiket gizlenip yalnız ikon (40 px) kalabilir; ad her zaman `aria-label`'dadır.
 * Test kancaları: `data-slot="saved-views-trigger"`, öğeler `data-slot="saved-view"` (+ `data-active`). Ürün turu hedefi
 * (öneri 24): tetikte `data-tour="saved-views"` (tur adımı İzleme Panosu sayfasındakini gösterir).
 */
export default function SavedViewsMenu(props) {
  const prefs = useUserPrefs()
  // Bileşen İLK çizildiğinde adres bu listenin durum parametrelerinden temiz miydi (durum-tabanlı varsayılan için; tercihler
  // sonra yüklense de karar ilk andaki adrese göre verilir — kullanıcının bu arada kurduğu süzgeç ezilmesin)
  const cleanAtMount = useRef(null)
  if (cleanAtMount.current == null) {
    cleanAtMount.current = typeof window !== 'undefined'
      && searchIsCleanFor(window.location.search, { keys: props.keys || [], prefix: props.prefix || null })
  }
  // Tercihler hazır değilken (yükleniyor / okunamadı) eski kayıtları ya da hazır görünümleri olan liste (Tüm Sertifikalar,
  // Envanter, Denetim Kaydı) menüyü SALT OKUNUR çizer — taşınmadan önce de var olan ön ayarlar kesintide kaybolmasın;
  // kaydet / varsayılan / yeniden adlandır / sil tercihler gelince açılır.
  const readOnly = !prefs.ready
  // Tercihler geç gelirse (yavaş ağ) kullanıcı bu arada süzgeç kurmuş olabilir: ilk çizimden sonra sayfada bir klavye /
  // fare / dokunma girişi olduysa durum-tabanlı varsayılan UYGULANMAZ (kurulan süzgeç ezilmez). Dinleyiciler yalnız
  // varsayılan bekleyen durum-tabanlı listede ve varsayılan kararı verilene dek takılı kalır.
  const interactedRef = useRef(false)
  const wantsDefault = !!(props.applyDefault && props.onApply && cleanAtMount.current)
  useEffect(() => {
    if (!wantsDefault || typeof document === 'undefined') return undefined
    const mark = () => { interactedRef.current = true }
    const opts = { capture: true, passive: true }
    document.addEventListener('pointerdown', mark, opts)
    document.addEventListener('keydown', mark, opts)
    return () => {
      document.removeEventListener('pointerdown', mark, opts)
      document.removeEventListener('keydown', mark, opts)
    }
  }, [wantsDefault])
  if (!props.listKey || (readOnly && !props.legacy && !props.quickViews)) return null
  return <SavedViewsMenuInner prefs={prefs} cleanAtMount={cleanAtMount.current} interactedRef={interactedRef} readOnly={readOnly} {...props} />
}

function SavedViewsMenuInner({
  prefs, listKey, tab = listKey, keys = [], prefix = null, exclude = [],
  size = 'sm', className, labelClassName, align = 'end',
  // Durum-tabanlı listeler (2026-11-12, Kullanıcılar dizini): `snapshot()` geçerli görünümü URL yerine bileşen
  // durumundan üretir; `onApply(params)` görünümü applyTabView (URL gezinmesi) yerine setter'larla uygular. İkisi de
  // yoksa davranış DEĞİŞMEZ (mevcut tüketiciler URL + applyTabView ile çalışır).
  snapshot = null, onApply = null,
  // D2: eski kayıtlar (taşınana dek okunur), hazır görünümler, bağlantı ayarları, durum-tabanlı varsayılanı bağlanırken uygula
  legacy = null, quickViews = null, linkExtra = null, linkKeys = null, linkPrefix = null, toLinkParams = null, applyDefault = false,
  cleanAtMount = false, readOnly = false, interactedRef = null,
}) {
  const t = useT()
  const toast = useToast()
  const { showPrompt, showConfirm } = useDialog()
  const [open, setOpen] = useState(false)
  const [current, setCurrent] = useState(null)
  const actedRef = useRef(false)
  // Eski kayıtlar önceki kullanıcınınsa (kişisel kayıt sahibi başka biri) hiç okunmaz — hesaba da taşınmaz
  const ownLegacy = prefs.legacyViewsAllowed !== false
  const migrated = !legacy || !ownLegacy || isViewsMigrated(listKey)
  // Tercihler sunucudan YÜKLENİYORKEN eski liste gösterilmez (2026-12-10): tercihler gelince liste değişip kullanıcının
  // kısa süre eski görünümleri görmesine yol açıyordu. Yerine "yükleniyor" satırı çizilir. Tercihler OKUNAMADIYSA (failed)
  // ya da sağlayıcı yoksa (idle) eski davranış: eski kayıtlar salt okunur görünür — kullanıcı görünümlerine erişebilsin.
  const loading = prefs.status === 'loading'
  const unreadable = prefs.status === 'failed'
  let legacyViews = []
  // Salt okunurken (tercihler yok) eski kayıt taşınmış olsa da okunur — eski anahtar hiç silinmez
  if (legacy && ownLegacy && !loading && (!migrated || readOnly)) { try { legacyViews = legacy() || [] } catch { legacyViews = [] } }
  const views = loading ? [] : readOnly ? legacyViews : migrated ? prefs.viewsFor(listKey) : mergeLegacyViews(prefs.viewsFor(listKey), legacyViews)
  const defaultName = views.find((v) => v.default === true)?.name ?? null

  // Durum-tabanlı varsayılan (D2): adres bileşen ilk çizildiğinde bu listenin durumundan temizse, bir kez uygulanır.
  const defaultAppliedRef = useRef(false)
  useEffect(() => {
    if (defaultAppliedRef.current || readOnly || !applyDefault || !onApply || !cleanAtMount) return
    defaultAppliedRef.current = true
    // Kullanıcı tercihler gelmeden sayfada işlem yaptıysa (süzgeç kurmuş olabilir) varsayılan uygulanmaz
    if (interactedRef?.current) return
    const dv = prefs.defaultViewFor(listKey)
    // Karar İLK çizimdeki adrese göre: sayfalar geri yüklenen yerel durumu (son sıralama vb.) adrese yazar — "şimdi de
    // temiz mi" sorusu bu yüzden güvenilmez; derin / paylaşılan bağlantı ilk anda zaten temiz değildir.
    if (dv) onApply(dv.params || {})
  }, [applyDefault, onApply, cleanAtMount, prefs, listKey, readOnly])

  /** Yazımdan önce eski kayıtlar yeni yapıya kopyalanır (bir kez); sonraki işlem birleşik listeyi görür. */
  const adopt = () => { if (!migrated && legacyViews.length) prefs.adoptLegacyViews(listKey, legacyViews) }

  const capture = () => {
    if (snapshot) return snapshot()
    flushUrlQuerySync()
    return pickParams(window.location.search, { keys, prefix, exclude })
  }
  const onOpenChange = (next) => {
    if (next) setCurrent(capture())
    setOpen(next)
  }

  function apply(v) {
    if (onApply) onApply(v.params || {})
    else applyTabView(tab, v.params || {})
  }

  async function copyLink(params) {
    let linkParams = params || {}
    if (toLinkParams) { try { linkParams = toLinkParams(linkParams) || {} } catch { linkParams = {} } }
    const url = viewLink(tab, linkParams, {
      origin: window.location.origin, path: window.location.pathname, extra: linkExtra,
      linkKeys: linkKeys ?? (onApply ? keys : null), linkPrefix: linkPrefix ?? (onApply ? prefix : null),
    })
    const ok = await copyText(url)
    if (ok) toast.success(t('views.linkCopied'))
    else toast.error(t('views.linkCopyFailed'))
  }

  function makeDefault(name) {
    adopt()
    const r = prefs.setDefaultView(listKey, name)
    if (r) toast.success(name ? t('views.defaultSet', name) : t('views.defaultCleared'))
  }

  async function save() {
    const params = capture()
    const name = await showPrompt({
      title: t('views.saveTitle'), message: t('views.saveMsg'), placeholder: t('views.namePh'),
      confirmText: t('views.saveBtn'), cancelText: t('app.cancel'),
    })
    const clean = String(name ?? '').trim()
    if (!clean) return
    adopt()
    const r = prefs.saveView(listKey, clean, params)
    if (r?.full) toast.error(t('views.full', MAX_VIEWS_PER_LIST))
  }

  async function rename(v) {
    const name = await showPrompt({
      title: t('views.renameTitle', v.name), defaultValue: v.name, placeholder: t('views.namePh'),
      confirmText: t('views.renameBtn'), cancelText: t('app.cancel'),
    })
    const clean = String(name ?? '').trim()
    if (!clean || clean === v.name) return
    adopt()
    const r = prefs.renameView(listKey, v.name, clean)
    if (r?.conflict) toast.error(t('views.conflict', clean))
  }

  async function remove(v) {
    const ok = await showConfirm({
      title: t('views.deleteTitle'), message: t('views.deleteMsg', v.name),
      confirmText: t('views.deleteBtn'), cancelText: t('app.cancel'),
    })
    if (ok) { adopt(); prefs.deleteView(listKey, v.name) }
  }

  const act = (fn) => () => { actedRef.current = true; fn() }
  const label = views.length ? t('views.buttonCount', views.length) : t('views.button')
  const ITEM = 'min-h-10 sm:pointer-fine:min-h-8'   // dokunmatikte (tablet dahil) 40 px
  // Görünüm adları KESİLMEZ (proje kuralı) — sararak tam görünür
  const NAME = 'min-w-0 whitespace-normal [overflow-wrap:anywhere]'
  const quick = Array.isArray(quickViews) ? quickViews : []

  return (
    <DropdownMenu open={open} onOpenChange={onOpenChange} modal={false}>
      <DropdownMenuTrigger asChild>
        <Button type="button" variant="outline" size={size} data-slot="saved-views-trigger" data-tour="saved-views" aria-label={label} title={label}
          className={cn('shrink-0 gap-1.5', className)}>
          <Bookmark aria-hidden="true" />
          <span className={labelClassName}>{t('views.button')}</span>
          {views.length > 0 && (
            <Badge variant="secondary" aria-hidden="true" className="h-5 min-w-5 rounded-full px-1.5 tabular-nums">{views.length}</Badge>
          )}
        </Button>
      </DropdownMenuTrigger>
      <DropdownMenuContent align={align} collisionPadding={8} data-slot="saved-views-menu"
        className="z-(--z-menu) w-72 max-w-[calc(100vw-1rem)]"
        onCloseAutoFocus={(e) => {
          // KebabMenu deseni: seçilen eylem bir pencere açtıysa odak oradadır — tetiğe geri çekme.
          const picked = actedRef.current
          actedRef.current = false
          const a = document.activeElement
          if (picked && a && a !== document.body) e.preventDefault()
        }}>
        {quick.length > 0 && (
          <>
            <DropdownMenuLabel className="text-xs font-semibold tracking-wide text-muted-foreground uppercase">{t('views.quickTitle')}</DropdownMenuLabel>
            <DropdownMenuGroup>
              {quick.map((q) => {
                const active = current != null && sameParams(current, q.params)
                return (
                  <DropdownMenuItem key={q.key} data-slot="saved-view-quick" data-active={active ? 'true' : undefined}
                    className={ITEM} onSelect={act(() => apply({ params: active ? {} : q.params }))}>
                    <Check aria-hidden="true" className={cn('text-primary', !active && 'invisible')} />
                    <span className={NAME}>{q.label}</span>
                    {active && <span className="sr-only">{t('views.current')}</span>}
                  </DropdownMenuItem>
                )
              })}
            </DropdownMenuGroup>
            <DropdownMenuSeparator />
          </>
        )}
        <DropdownMenuLabel className="text-xs font-semibold tracking-wide text-muted-foreground uppercase">{t('views.menuTitle')}</DropdownMenuLabel>
        {loading ? (
          <DropdownMenuItem disabled data-slot="saved-views-loading" className={cn(ITEM, 'text-muted-foreground')}>
            <Spinner aria-hidden="true" />{t('views.loading')}
          </DropdownMenuItem>
        ) : views.length === 0 ? (
          // Okunamayan tercihlerde "görünüm yok" denmez (bilinmeyen ≠ yok)
          <DropdownMenuItem disabled data-slot={unreadable ? 'saved-views-unreadable' : undefined}
            className={cn(ITEM, 'whitespace-normal text-muted-foreground')}>{t(unreadable ? 'views.unreadable' : 'views.empty')}</DropdownMenuItem>
        ) : (
          <DropdownMenuGroup>
            {views.map((v) => {
              const active = current != null && sameParams(current, v.params)
              return (
                <DropdownMenuItem key={v.name} data-slot="saved-view" data-active={active ? 'true' : undefined}
                  data-default={v.default === true ? 'true' : undefined}
                  className={ITEM} onSelect={act(() => apply(v))}>
                  <Check aria-hidden="true" className={cn('text-primary', !active && 'invisible')} />
                  <span className={NAME}>{v.name}</span>
                  {v.default === true && (
                    <Star aria-hidden="true" data-slot="saved-view-default-mark" className="ml-auto size-4 shrink-0 fill-current text-primary" />
                  )}
                  {v.default === true && <span className="sr-only">{t('views.defaultMarkSr')}</span>}
                  {active && <span className="sr-only">{t('views.current')}</span>}
                </DropdownMenuItem>
              )
            })}
          </DropdownMenuGroup>
        )}
        <DropdownMenuSeparator />
        {loading ? null : readOnly ? (
          <DropdownMenuLabel data-slot="saved-views-readonly" data-unreadable={unreadable ? 'true' : undefined}
            className="max-w-72 text-xs font-normal whitespace-normal text-muted-foreground">{t(unreadable ? 'views.unreadableNote' : 'views.readOnly')}</DropdownMenuLabel>
        ) : (
          <DropdownMenuItem className={ITEM} data-slot="saved-views-save" onSelect={act(save)}>
            <BookmarkPlus aria-hidden="true" />{t('views.save')}
          </DropdownMenuItem>
        )}
        <DropdownMenuSub>
          <DropdownMenuSubTrigger className={cn(ITEM, 'gap-2')} data-slot="saved-views-copy-link">
            <Link2 aria-hidden="true" className="size-4 text-muted-foreground" />{t('views.copyLink')}
          </DropdownMenuSubTrigger>
          <DropdownMenuSubContent className="z-(--z-menu) max-w-[calc(100vw-2rem)]">
            <DropdownMenuItem className={ITEM} data-slot="saved-view-link" data-link="current"
              onSelect={act(() => copyLink(current || capture()))}>
              <span className={NAME}>{t('views.copyCurrent')}</span>
            </DropdownMenuItem>
            {views.map((v) => (
              <DropdownMenuItem key={v.name} className={ITEM} data-slot="saved-view-link" onSelect={act(() => copyLink(v.params))}>
                <span className={NAME}>{v.name}</span>
              </DropdownMenuItem>
            ))}
          </DropdownMenuSubContent>
        </DropdownMenuSub>
        {views.length > 0 && !readOnly && (
          <>
            <DropdownMenuSub>
              <DropdownMenuSubTrigger className={cn(ITEM, 'gap-2')} data-slot="saved-views-default">
                <Star aria-hidden="true" className="size-4 text-muted-foreground" />{t('views.makeDefault')}
              </DropdownMenuSubTrigger>
              <DropdownMenuSubContent className="z-(--z-menu) max-w-[calc(100vw-2rem)]">
                <DropdownMenuLabel className="max-w-72 text-xs font-normal whitespace-normal text-muted-foreground">{t('views.defaultHint')}</DropdownMenuLabel>
                <DropdownMenuRadioGroup value={defaultName ?? ''}>
                  <DropdownMenuRadioItem value="" className={ITEM} data-slot="saved-view-default-option" data-name=""
                    onSelect={act(() => makeDefault(null))}>
                    <span className={NAME}>{t('views.noDefault')}</span>
                  </DropdownMenuRadioItem>
                  {views.map((v) => (
                    <DropdownMenuRadioItem key={v.name} value={v.name} className={ITEM} data-slot="saved-view-default-option" data-name={v.name}
                      onSelect={act(() => makeDefault(v.name))}>
                      <span className={NAME}>{v.name}</span>
                    </DropdownMenuRadioItem>
                  ))}
                </DropdownMenuRadioGroup>
              </DropdownMenuSubContent>
            </DropdownMenuSub>
            <DropdownMenuSub>
              <DropdownMenuSubTrigger className={cn(ITEM, 'gap-2')}><Pencil aria-hidden="true" className="size-4 text-muted-foreground" />{t('views.rename')}</DropdownMenuSubTrigger>
              <DropdownMenuSubContent className="z-(--z-menu) max-w-[calc(100vw-2rem)]">
                {views.map((v) => (
                  <DropdownMenuItem key={v.name} className={ITEM} onSelect={act(() => rename(v))}>
                    <span className={NAME}>{v.name}</span>
                  </DropdownMenuItem>
                ))}
              </DropdownMenuSubContent>
            </DropdownMenuSub>
            <DropdownMenuSub>
              <DropdownMenuSubTrigger className={cn(ITEM, 'gap-2')}><Trash2 aria-hidden="true" className="size-4 text-muted-foreground" />{t('views.delete')}</DropdownMenuSubTrigger>
              <DropdownMenuSubContent className="z-(--z-menu) max-w-[calc(100vw-2rem)]">
                {views.map((v) => (
                  <DropdownMenuItem key={v.name} variant="destructive" className={ITEM} onSelect={act(() => remove(v))}>
                    <span className={NAME}>{v.name}</span>
                  </DropdownMenuItem>
                ))}
              </DropdownMenuSubContent>
            </DropdownMenuSub>
          </>
        )}
      </DropdownMenuContent>
    </DropdownMenu>
  )
}
