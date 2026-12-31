import { useCallback, useDeferredValue, useEffect, useMemo, useRef, useState } from 'react'
import {
  ArrowLeft, CalendarSync, ChevronLeft, ChevronRight, CircleAlert, Download, Eye, History, LayoutTemplate, Lock, LockOpen, MailWarning, RefreshCw,
  Save, Send, Trash2, Undo2, ShieldCheck } from 'lucide-react'
import { api } from '../../api/client'
import { useUnsavedWork } from '../../utils/unsavedWork.js'
import { navigateTo } from '../../utils/navigate.js'
import { usePermissions } from '../../contexts/PermissionsProvider.jsx'
import IncidentImportDialog from './incidents/IncidentImportDialog.jsx'
import { IncidentOpContext } from './incidents/IncidentLinkParts.jsx'
import {
  failureMessage, hasStaleLink, importFailure, incidentParams, linkKey, linksIndex, reportFrozen,
} from './incidents/incidentImportModel.js'
import { useT, useLanguage } from '../../i18n/index.jsx'
import { useToast } from '../ui/Toast.jsx'
import { useDialog } from '../ui/Dialog.jsx'
import AlertBanner from '../ui/AlertBanner.jsx'
import StatusBlock from '../ui/StatusBlock.jsx'
import TeamBadge from '../ui/TeamBadge.jsx'
import KebabMenu from '../ui/KebabMenu.jsx'
import { Button } from '@/components/shadcn/button'
import { Badge } from '@/components/shadcn/badge'
import { Skeleton } from '@/components/shadcn/skeleton'
import { ImagesBlock } from './ReportImages.jsx'
import { useImagesSync } from './capture/useImagesSync.js'
import { useFileDropGuard } from './capture/useFileDropGuard.js'
import { KIND_REPORT, postImagesChanged } from './capture/imageSync.js'
import { TrendBlock } from './ReportTrend.jsx'
import ReportHistorySheet from './ReportHistory.jsx'
import {
  ExpandAllButton, SectionOpenContext, TOPIC_OPEN_OPTS, TopicOpenContext, sectionOpenKey, useSectionOpenState, useSectionOpenValue,
} from './SectionCollapse.jsx'
import { MetricsBlock, PendingInputContext, SummaryBlock, TableBlock, TextBlock } from './ReportSections.jsx'
import { IssuesBlock } from './ReportIssues.jsx'
import { StatusBadge, fmtDateTime, periodLabel, CopyTextButton } from './TechErrorParts.jsx'
import ApprovalCard from './ApprovalCard.jsx'
// Karşılaştırma ve gözden geçirme (B, 2026-12-25): geçen ay | bu ay, son değiştiren, PO bölüm notları, canlı önizleme
import CompareButton from './compare/CompareButton.jsx'
import { ReportReviewProvider, ReportReviewTools } from './review/ReportReview.jsx'
import PreviewLayout from './preview/PreviewLayout.jsx'
import MailPreviewDialog from './MailPreviewDialog.jsx'
import SendDialog from './SendDialog.jsx'
import {
  SEND_POLL_MAX_MS, SEND_POLL_MS, pollBaselineAfterQueued, pollBaselineForQueuedRefusal, sendFailureKind, sendPollStep,
  unsureSendOutcome, withSendStatus,
} from './sendModel.js'
import { bumpMailPreviewContent, mailPreviewContentRev } from './mailPreviewFetch.js'
import RecipientsSummary from './RecipientsSummary.jsx'
// Hazırlık rehberi (2026-11-20, B paketi): eksik / uyarı özeti, panel, onay özetleri; şablon onayında silineceklerin adları
import { NextStepHint, ReadinessChip, ReadinessSheet, readinessConfirmText, readinessConfirmTitle } from './ReadinessParts.jsx'
import {
  approvalLockFingerprint, approvalLockState, isBlankReport, readinessCounts, readinessKey, readinessTarget, reportReadiness,
} from './readinessModel.js'
import TemplateLossList, { hasLossLists } from './TemplateLossList.jsx'
// Hızlı ilerleme (2026-12-25, A paketi): doluluk çubuğu, sıradaki boş alana git (Alt+N), alan arama
import { FieldSearch, NextEmptyButton, ReportProgress, useNextEmpty } from './progress/ReportProgressParts.jsx'
import { emptyNavItems, isNextEmptyShortcut, progressView, reportProgress, searchEntries } from './progress/progressModel.js'
// Kanal notları kartı (2026-11-20): hafif kabuk — görüntüleyici (react-markdown) kart İLK açıldığında tembel yüklenir
import ChannelNotesCard from './notes/ChannelNotesCard.jsx'
// Aylık tekrarı azaltma (2026-11-20, C paketi): geçen aydan getir, sıralı doldurma, geçen ayın görseli, toplu bırakma
import CarryOverDialog from './CarryOverDialog.jsx'
import { applyCarryOver, carrySource, carryTopicIds } from './carryOverModel.js'
import { ImageFillProvider } from './ImageFill.jsx'
import { PREV_READ_TIMEOUT_MS, createPrevReportLoader } from './prevReportLoader.js'
import {
  allFields, applyCalc, calcResultsWithSum, canonicalValues, dropIssueCaptions, embeddedSections, errorCountsBySection, hostOf,
  normalizeValues, parseIssueSlot, reportErrorSection, reportErrorTopic, fieldExempt, issueDisplayTitle, issueImageAlive, issueOptions, issueSumResult,
  isSectionOpen, issueLegacy, issueValidation, monthName, outageAnswerConflict, resolvePlaceholders,
  resolveTextPlaceholders, revertInvalidValues, savedTopicOpenIds, stableJson, topicOpenId, topicSectionOf, trendRefs,
} from './techErrorModel.js'
import { storageOwner } from '../../utils/personalStorage.js'
import { errorInfoOf } from '../../utils/errorMessages.js'
import { useElementHeight } from '../../hooks/useElementHeight.js'
import { useStickyBottomBar } from '../../hooks/useStickyBottomBar.js'
import { useVisibleInterval } from '../../hooks/useVisibleInterval.js'
import { cn } from '@/lib/utils'
import { useLatestCallback } from '../../hooks/useLatestCallback.js'
import { hasOpenOverlay, isTypingTarget } from '../../utils/keyboardShortcuts.js'
import { TE_EDITOR_CONTEXT, registerShortcutContext } from '../../utils/shortcutContexts.js'
import { isSaveShortcut, sectionToggleStep } from './editorKeys.js'

// Kişisel kayıt: çıkışta ve kullanıcı değişince silinir (utils/personalStorage PERSONAL_PREFIXES)
export const BACKUP_PREFIX = 'sm.te.draft.'

function readBackup(id) {
  try {
    const raw = localStorage.getItem(BACKUP_PREFIX + id)
    if (!raw) return null
    const v = JSON.parse(raw)
    return v && typeof v === 'object' && v.values ? v : null
  } catch {
    return null
  }
}

function writeBackup(id, payload) {
  try { localStorage.setItem(BACKUP_PREFIX + id, JSON.stringify(payload)) } catch { /* depolama yok / dolu */ }
}

function dropBackup(id) {
  try { localStorage.removeItem(BACKUP_PREFIX + id) } catch { /* depolama yok */ }
}

const hasAny = (o) => Object.values(o).some(Boolean)
/** Kısaltma üssü (2026-10-18): üs varsa yazılır, yoksa anahtar silinir (değişmediyse aynı nesne — sahte değişiklik yok). */
const withUnit = (units, key, exp) => {
  const cur = units?.[key] ?? null
  const next = exp ?? null
  if (cur === next) return units
  const out = { ...(units || {}) }
  if (next == null) delete out[key]
  else out[key] = next
  return out
}
const NO_ISSUES = Object.freeze([])
const NO_SIDS = Object.freeze([])
/** Yazarken anında çizilen bölüm sayısı: son düzenlenen ve ondan önceki (odak bölüm değiştirince eskisi bayat görünmesin). */
const HOT_SECTIONS = 2
/** Anomali denetimindeki alanın görünen adı (durum satırı): anahtar → i18n; Kesinti ID şablonun etiketi. */
const ISSUE_FIELD_LABEL = Object.freeze({ date: 'te.iss.date', start: 'te.iss.start', end: 'te.iss.end' })
/** Olay kaydından alma / güncelleme önce kaydı kaydeder; kaydedilemezse NEDENİ (konu görseli yüklemesinin engelleriyle aynı). */
/** İçe almada seçimi değiştirmeyi gerektiren retler: pencere seçim adımına döner (bölüm dolu, olay yok / başka takım, sınır). */
const IMPORT_BACK_KINDS = new Set(['full', 'incident_gone', 'other_team', 'too_large', 'selection', 'section'])

const INC_BLOCK_KEYS = Object.freeze({
  conflict: 'te.inc.block.conflict',
  held: 'te.inc.block.held',
  invalid: 'te.inc.block.invalid',
  network: 'te.inc.block.network',
  server: 'te.inc.block.server',
})
const NO_LINKS_SRC = Object.freeze({})
// Tek açık bölüm (2026-12-25, kullanıcı isteği): rapor düzenleyicisinde aynı anda yalnız BİR bölüm açık; birini açmak
// ötekini kapatır. Kanal notları kartı ayrı kayıtta, anomali konuları kendi kuralında (bölüm başına tek açık konu)
const SECTION_OPEN_OPTS = Object.freeze({ single: () => 'sections' })

/**
 * Çakışma durumu (2026-11-20, A5): `false` yok; `true` var ama kim / ne zaman bilinmiyor; nesne `{ by, at }` — rapor arada
 * başkası (ya da başka sekme) tarafından kaydedildi, son kaydedenin adı ve zamanı biliniyor. Doğruluk değeri her yerde
 * aynı ("çakışma var").
 */
export function conflictOf(report) {
  const by = typeof report?.updated_by_name === 'string' && report.updated_by_name.trim() ? report.updated_by_name : null
  const at = typeof report?.updated_at === 'string' && report.updated_at ? report.updated_at : null
  return by || at ? { by, at } : true
}

/** Kayıt çakışmasından (409) sonraki kısa yeniden okumanın süre sınırı — kayıt düğmesini uzun süre meşgul tutmasın. */
export const CONFLICT_READ_TIMEOUT_MS = 15_000
/** Yanıtı alınamamış (ağ / zaman aşımı / 5xx) en son kayıt gövdeleri — 409'da "sunucudaki bizim önceki kaydımız mı?" sorusu için. */
const UNCONFIRMED_MAX = 5

/** Raporun gönderim izi (son deneme / son gönderim / sayaç) — "o okumadan beri gönderim oldu mu?" karşılaştırması için. */
const sendMarkOf = (r) => ({ attempt: r?.last_attempt_at ?? null, sent: r?.last_sent_at ?? null, count: r?.send_count ?? null,
  state: r?.send_state ?? null })
const sameSendMark = (mark, r) => {
  if (!mark || !r) return false
  const now = sendMarkOf(r)
  return now.attempt === mark.attempt && now.sent === mark.sent && now.count === mark.count && now.state === mark.state
}

/** Otomatik kayıt aralığı (2026-10-16, kullanıcı kararı: "30 saniyede bir"). */
export const AUTOSAVE_MS = 30_000
/** Otomatik kayıt isteğinin zaman aşımı: asılı bir istek geri / kaydet / PDF'i sonsuza dek bekletmesin. */
export const AUTOSAVE_TIMEOUT_MS = 30_000
/** Ağ / sunucu hatasından sonra bekleme: 30 sn'den başlar, her hatada iki katı, en çok 5 dk. */
export const AUTOSAVE_BACKOFF_MAX_MS = 5 * 60_000

function clockTime(ms, lang) {
  return new Intl.DateTimeFormat(lang === 'en' ? 'en-GB' : 'tr-TR', {
    hour: '2-digit', minute: '2-digit', timeZone: 'Europe/Istanbul',
  }).format(new Date(ms))
}

/** JSON metni → nesne; okunamazsa boş nesne. */
function parseJsonOr(json) {
  try { return JSON.parse(json || '{}') || {} } catch { return {} }
}

/**
 * Görsel alan anomali bölümlerinin kayıtlı konu kimlikleri (`{bölüm: [kimlik…]}` JSON'u) — Görsel paneli konu görsellerini
 * bunlardan listeler; değişince panel yeniden okur.
 */
function imageTopicIds(values, tpl) {
  const out = {}
  for (const s of tpl?.sections || []) {
    if (s.kind !== 'issues' || !issueOptions(s, tpl?.lang).allowImages) continue
    out[s.id] = (values?.issues?.[s.id] || []).map((i) => i?.id ?? null)
  }
  return JSON.stringify(out)
}

/** Bölüm başına konu sayısı (içe alma penceresi bölümde kalan yeri bununla hesaplar). */
function issueCountsBySection(values) {
  const out = {}
  for (const [sid, list] of Object.entries(values?.issues || {})) out[sid] = Array.isArray(list) ? list.length : 0
  return out
}

/** İçe alma penceresinin bölüm seçenekleri: anomali bölümleri, başlık çözülmüş, soruları (`opts` + `legacy`) ile. */
function sectionsOfIssues(tpl, resolve) {
  return (tpl?.sections || []).filter((s) => s?.kind === 'issues' && typeof s.id === 'string').map((s) => {
    const opts = issueOptions(s, tpl?.lang)
    return { id: s.id, title: resolve(s.title || ''), opts: { ...opts, legacy: issueLegacy(opts) } }
  })
}

/** Bağlı (olay kaydından gelen) konulardan biri iki değer kümesi arasında değişti mi? Silinen konu da değişikliktir. */
function linkedTopicChanged(index, before, after) {
  for (const l of index?.list || []) {
    const a = (before?.issues?.[l.sectionId] || []).find((i) => i?.id === l.issueId)
    const b = (after?.issues?.[l.sectionId] || []).find((i) => i?.id === l.issueId)
    if (stableJson(a ?? null) !== stableJson(b ?? null)) return true
  }
  return false
}

/**
 * AYLIK RAPOR DÜZENLEYİCİSİ. Bölümler raporun KOPYALANMIŞ şablonundan çizilir (şablon sonradan değişse de bu rapor
 * değişmez; taslakta "şablonun son hâlini uygula" isteyerek alır). Değer kaydı sürüm denetimlidir (409 → uyarı +
 * "en son hâli yükle"); yazarken taslak tarayıcıda yedeklenir; kaydedilmemiş değişiklikle ayrılmak onay ister.
 * PDF ve gönderim KAYITLI içeriği kullanır — kaydedilmemiş değişiklik varsa önce kaydetmeyi önerir.
 *
 * <p>2. inceleme turu: kaydedilmemiş taslak varken kayıt arada başkasınca değiştiyse taban İLERLETİLMEZ (çakışma
 * uyarısı; sonraki kayıt 409 alır, başkasının değişikliği ezilmez); dil değişimi taslağı yeniden yüklemez; aynı
 * değerle yeniden yükleme girişleri yeniden kurmaz (odak / yarım yazım kaybolmaz); yedek zamanlayıcısı vazgeç / kayıtta
 * iptal edilir, taslak temizlenince bu sayfanın yazdığı yedek silinir, sayfadan çıkarken son saniye de yedeklenir.
 *
 * <p>İnceleme 2026-10-13: kayıt sürerken yazılan değişiklik korunur (yanıt yalnız gönderilen taslağın yerini alır),
 * sürüm bir ref'te tutulur (kaydı izleyen "şablonu uygula" eski sürümle 409 almaz), sunucunun alan hataları alan
 * düzenlenince kalkar ve kaydı kilitlemez, yeniden yükleme hatası görünür, sayfaya bırakılan dosya tarayıcıyı
 * rapordan uzaklaştırmaz.
 *
 * <p>2026-10-16 (kullanıcı kararları): bölümler KATLANIR (kapalı başlar, açılanlar bu rapor için tarayıcıda hatırlanır,
 * hatası olan bölüm kendiliğinden açılır) ve rapor değişiklik varken 30 sn'de bir — sekme gizlenirken de — OTOMATİK
 * kaydedilir. Geçersiz alan otomatik kaydı durdurmaz: diğer alanlar kaydedilir, geçersiz alan kayıtlı (eski) değerinde
 * kalır. Otomatik kayıt sessizdir (bildirim yok; durum alt çubukta), çakışmada durur (uyarı), aynı içeriği reddeden bir
 * doğrulama hatasını içerik değişene kadar yinelemez. Elle kayıt, PDF, gönderim, şablon uygulama ve ayrılma süren bir
 * kaydı bekler (iki kayıt aynı sürümle yarışmaz). Sunucu aynı kişinin 15 dk içindeki otomatik kayıtlarını geçmişte tek
 * satırda birleştirir.
 */
/**
 * Onay isteği kaydedildi ama hiçbir PO'ya e-posta gitmedi: `mail_problem` kodu → cümle (UIA-E3, 2026-10-22). Eskiden ham kod
 * ya da "—" basılıyordu; NO_APPROVER_EMAIL'de "gönderilemedi" de yanıltıcıydı (hiç denenmedi — çözüm PO'ların AD e-postası).
 */
export function requestNoMailText(problem, t) {
  if (problem === 'NO_APPROVER_EMAIL') return t('te.appr.noMail.NO_APPROVER_EMAIL')
  if (problem === 'PDF_BUSY') return t('te.appr.noMail.PDF_BUSY')
  if (problem === 'MAIL_FAILED') return t('te.appr.noMail.MAIL_FAILED')
  return t('te.appr.noMail.other')
}

export default function ReportEditor({ reportId, onBack, onOpenTemplate, onOpenNotes = null, onOpenReport, focusTitleRef, backLabel = null }) {
  const t = useT()
  const { lang: uiLang } = useLanguage()
  const toast = useToast()
  const { showConfirm } = useDialog()
  const [state, setState] = useState({ loading: true, error: null, status: null })
  const [data, setData] = useState(null)
  const [draft, setDraft] = useState(null)
  const [base, setBase] = useState({ json: null, version: null })
  const [gen, setGen] = useState(0)                       // taslak bütünüyle değişince girişler yeniden kurulur
  const [images, setImages] = useState([])
  // Son düzenlenen bölümler (yazarken anında çizilir; ötekiler ertelenmiş taslakla — aşağıda viewDraft)
  const [hotSids, setHotSids] = useState(NO_SIDS)
  const blockOfFieldRef = useRef(new Map())
  const markHot = useCallback((sid) => {
    if (sid) setHotSids((h) => (h[0] === sid ? h : [sid, ...h.filter((x) => x !== sid)].slice(0, HOT_SECTIONS)))
  }, [])
  const [clientErrors, setClientErrors] = useState({})    // istemcinin alan denetimi (kaydı kilitler)
  const [serverErrors, setServerErrors] = useState({})    // sunucunun alan hataları (gösterilir; alan düzenlenince kalkar)
  const [conflict, setConflict] = useState(false)
  const [backup, setBackup] = useState(null)
  const [busy, setBusy] = useState(null)   // 'save' | 'pdf' | 'send' | 'refresh' | 'delete'
  const [autoSaving, setAutoSaving] = useState(false)
  const [autoInfo, setAutoInfo] = useState(null)        // son otomatik kayıt: { at, ok }
  const autoBlocked = useRef(null)                      // doğrulamayla reddedilen içerik — değişene kadar yinelenmez
  const autoBackoff = useRef({ until: 0, n: 0 })        // ağ / sunucu hatasından sonra bekleme
  // Sunucunun kabul ettiği son otomatik gönderim ({sent, base}): taban buyken taslak bunu veriyorsa KAYITLIDIR. Otomatik
  // kayıt yanıtı taslağın yerine geçmez (yazarken sondaki boşluk / "- " silinip imleç kaymasın — inceleme 2026-10-16);
  // sunucunun kırptığı boşluk "kaydedilmemiş" sayılmaz, aynı içerik yeniden gönderilmez
  const accepted = useRef(null)
  // ESKİ sürümlü yedek geri yüklendiyse otomatik kayıt DURUR (inceleme 2026-10-16, 2. tur): yoksa 30 sn içinde o eski taslak
  // başkasının yeni kaydının üstüne yazılırdı. Elle Kaydet, Vazgeç ya da tam yükleme kaldırır
  const [autoHold, setAutoHold] = useState(false)
  const leaving = useRef(false)                         // ayrılma sürüyor (çift tıklama iki kez sormasın / gitmesin)
  const [pending, setPendingMap] = useState({})         // yarım yazılmış sayı alanları (taslağa girmemiş)
  // Anomali konusunun boş ZORUNLU alanı (Kesinti ID, saat aralığının eksik ucu) kayıt / PDF / gönderim denemesinden sonra
  // alanın altında gösterilir (2026-10-18); geçersiz değer (bitiş başlangıçtan önce, ay dışı tarih) hemen
  const [showRequired, setShowRequired] = useState(false)
  const savePromise = useRef(null)                      // süren kayıt (elle ya da otomatik): sıradaki onu bekler
  // Yanıtı alınamayan kayıt gövdeleri (A5, 2026-11-20): ağ hatası / zaman aşımı / 5xx'te istek sunucuda yine de işlenmiş
  // olabilir — sonraki kayıt 409 alırsa sunucudaki içerik bunlardan biriyse çakışma BİZİMDİR (taban benimsenip bir kez
  // yeniden denenir), başkasının değişikliği değil
  const unconfirmedSends = useRef([])
  // Son kaydın neden OLMADIĞI (inceleme 2026-10-18): konu görselinden önceki kayıt başarısızsa yuva nedene göre konuşur —
  // 'invalid' | 'conflict' | 'network' | 'server'; başarıda null
  const lastSaveFailure = useRef(null)
  // Olay kaydından konu (2026-11-20): açık içe alma penceresinin bölümü, süren bağ işlemi (`<bölüm>:<konu>`), açılıştaki tek
  // eşitleme (yükleme başına bir kez — döngü yok), içe alınan ilk konuya odak
  const perms = usePermissions()
  const canViewIncidents = perms.canView('incidents.view')
  const [importFor, setImportFor] = useState(null)
  // Süren bağ işlemi `{ key, kind }` (kind: 'refresh' | 'unpin' | 'unlink') — yalnız o konunun kartı "sürüyor" der
  const [linkOp, setLinkOp] = useState(null)
  const [syncingLinks, setSyncingLinks] = useState(false)
  const syncingRef = useRef(false)
  const catchUpDone = useRef(false)
  const linksSeq = useRef(0)
  const [focusAfter, setFocusAfter] = useState(null)
  // Onay kilidi (B3): açılan kilidin parmak izi (durum | istek zamanı | karar zamanı) — yalnız bu düzenleyicide, tam
  // yeniden yüklemede sıfırlanır
  const [unlockedFp, setUnlockedFp] = useState(null)
  // Hazırlık rehberi (B1): panel ve "Git" hedefi ({ selector, tries }) — bölüm / konu açılıp çizilene dek kısa denemeler
  const [readyOpen, setReadyOpen] = useState(false)
  const [goTarget, setGoTarget] = useState(null)
  const readyChipRef = useRef(null)
  const [historyOpen, setHistoryOpen] = useState(false)
  const [mailPreviewOpen, setMailPreviewOpen] = useState(false)   // e-posta önizlemesi (10. sürüm)
  const [sendDialog, setSendDialog] = useState(null)              // gönderim penceresi (R18 / C13): { error } | null
  // Sonucu bilinmeyen gönderim (inceleme 2026-10-18, 3. tur): { before, msg, details } — rapor yeniden okunup durum
  // bilinene kadar "Gönder" kilitli; pencere kapatılıp yeniden açılırsa kilit VE yazılan ek Bilgi taşınır (4. tur: bant "ek
  // Bilgi korundu" diyordu ama alan boş açılıyor, rapor ek adreslersiz gidiyordu) ve durum yeniden denetlenir
  const unsureSend = useRef(null)
  // Önceki gönderim posta kuyruğunda (409 SEND_QUEUED; inceleme REP-2, 2026-10-23): { pollId } — o kuyruğun yoklaması
  // sürerken pencere "sonuç bekleniyor" bandıyla açılır ve "Gönder" KİLİTLİ (kuyruk teslim edilince ikinci tıklama ikinci
  // kopya yollardı); yoklama sonuçlanınca (ya da süre dolunca) kalkar
  const queuedWait = useRef(null)
  // Gönderim "gitmemiş" çözüldü (belirsiz gönderim ya da yoklama): { details, mark } — bir sonraki açılış "gitmemiş" bandını
  // ve ek Bilgi'yi getirir (yeni deneme siler)
  const resumeSend = useRef(null)
  // Yeniden açılışa taşınan ek Bilgi (5. tur): belirsiz / gitmemiş sonuçtan sonra İLK açılış o denemenin adresleriyle açılır,
  // sonra alanın her değişikliği buraya yazılır — sonraki açılış kullanıcının SON yazdığını getirir (eskiden her açılışta
  // hatadan önceki adresler geri geliyordu); alan boşaltılınca boş, gönderim kesinleşince silinir
  const ccCarry = useRef('')
  const sendDialogRef = useRef(null)
  sendDialogRef.current = sendDialog
  // Süren / kuyruktaki gönderimin yoklaması (4. tur): { id, until, baseline, own, extraCc } — `SEND_POLL_MS`'de bir gönderim
  // alanları yeniden okunur; karar `sendPollStep` ile gönderimden ÖNCEKİ satıra (ya da bu denemenin kuyruğuna) göre (5. tur)
  const [sendPoll, setSendPoll] = useState(null)
  const sendPollRef = useRef(null)
  const pollSeq = useRef(0)
  const pollIds = useRef(0)
  // Düzenleyicinin raporun durumunu KENDİSİ değiştirdiği anlar (kayıt yanıtı, görsel yükleme / silme — 5. tur): yoklama
  // yanıtı istekten sonra gelen yerel bir "changed"ın üstüne "sent" yazmasın
  const statusGen = useRef(0)
  // E-posta önizlemesinin görsel revizyonu (5. tur): görsel değişikliği sürümü değiştirmez — önizleme eski isteğe katılmasın
  const [previewRev, setPreviewRev] = useState(() => mailPreviewContentRev(reportId))
  // A4 (2026-10-17): yapışkan eylem çubuğunun GERÇEK yüksekliği → kabın alt boşluğu (sabit pb-24 üç satıra sarılan
  // çubukta son bölüm kartını örtüyordu); ölçüm yokken (jsdom / ilk boyama) pb-24 taban kalır
  const [actionsRef, actionsHeight] = useElementHeight()
  const actionsBarRef = useStickyBottomBar(actionsRef)
  const historyBtnRef = useRef(null)
  const titleRef = useRef(null)
  const seq = useRef(0)
  const loadInFlight = useRef(false)
  const inFlightKeepDraft = useRef(true)
  const draftRef = useRef(draft)
  draftRef.current = draft
  const baseRef = useRef(base)
  // Kanonik karşılaştırma şablonu bilir: "Hayır" cevabıyla muaf alanların (gizli) değeri sayılmaz / gönderilmez
  const canonTpl = useRef(null)
  const canonJson = useCallback((v) => stableJson(canonicalValues(v, canonTpl.current)), [])
  // Dil değişimi taslağı yeniden yüklemesin: yükleyici t'ye bağlı değil (yalnız hata metni için okunur)
  const tRef = useRef(t)
  tRef.current = t
  const backupTimer = useRef(null)
  const wroteBackup = useRef(false)
  const skipFlush = useRef(false)

  const applyBase = useCallback((b) => { baseRef.current = b; setBase(b) }, [])
  /** Bu kanonik içerik sunucuda kayıtlı mı (taban ya da tabanı değişmemiş son kabul edilen otomatik gönderim)? */
  const isSavedJson = useCallback((json) => json === baseRef.current.json
    || (accepted.current != null && accepted.current.base === baseRef.current.json && accepted.current.sent === json), [])
  /** Süren kaydı bekler (hata yutulur — kaydın kendisi raporlar). Otomatik kaydın zaman aşımı beklemeyi sınırlar. */
  const settleSave = useCallback(async () => {
    const p = savePromise.current
    if (p) { try { await p } catch { /* kayıt kendi hatasını gösterir */ } }
  }, [])

  /** Sunucudan okunan raporu uygular. `keepDraft`: kaydedilmemiş taslak korunur (gönderim sonrası / yeniden dene). */
  const applyLoaded = useCallback((resData, keepDraft) => {
    // Taban, hangi şablonla kanonikleştirildiyse onunla karşılaştırılır: "temiz miydi?" ESKİ şablonla, yeni hâl YENİ
    // şablonla (yeni şablonun eklediği bir bağ temiz taslağı sahte çakışmaya düşürmesin)
    const prevTpl = canonTpl.current
    const nextTpl = resData.template || prevTpl
    const canonWith = (v, tpl) => stableJson(canonicalValues(v, tpl))
    const values = normalizeValues(resData.values)
    const json = canonWith(values, nextTpl)
    const cur = draftRef.current
    const wasClean = cur == null || isSavedJson(canonWith(cur, prevTpl))
    const versionMoved = baseRef.current.version != null && resData.report.version !== baseRef.current.version
    // Bu yanıtın bağları, ondan ÖNCE başlamış yalnız-bağ okumasından yenidir: geç gelen o okuma bunları ezmesin
    linksSeq.current++
    setData(resData)
    setImages(resData.images || [])
    if (keepDraft && !wasClean && versionMoved && json === canonWith(cur, nextTpl)) {
      // Sunucu tam olarak bu taslağı tutuyor (ör. kayıt yanıtı ağda kayboldu): çakışma değil — taban benimsenir
      canonTpl.current = nextTpl
      applyBase({ json, version: resData.report.version })
      setConflict(false)
      return
    }
    if (keepDraft && !wasClean && versionMoved) {
      // Elde kaydedilmemiş değişiklik var VE kayıt arada başkası tarafından değişti: taban İLERLETİLMEZ — sonraki
      // kayıt 409 alır, başkasının değişikliği sessizce ezilmez; kullanıcıya çakışma söylenir (kim / ne zaman — A5)
      setConflict(conflictOf(resData.report))
      return
    }
    canonTpl.current = nextTpl
    applyBase({ json, version: resData.report.version })
    if (!keepDraft || (wasClean && canonWith(cur, nextTpl) !== json)) {
      setDraft(values)
      setGen((g) => g + 1)
      setClientErrors({})
      setServerErrors({})
    }
    if (!keepDraft) {
      setAutoHold(false)
      setUnlockedFp(null)              // onay kilidi tam yeniden yüklemede yeniden uygulanır (B3)
      const b = readBackup(reportId)
      const same = b && canonWith(normalizeValues(b.values), nextTpl) === json
      setBackup(b && !same ? b : null)
      if (same) dropBackup(reportId)
    }
    // Kaydedilmemiş taslak korunurken eldeki çakışma uyarısı kaldırılmaz
    if (!keepDraft || wasClean) setConflict(false)
  }, [reportId, applyBase, isSavedJson])

  const load = useCallback(async ({ keepDraft = false } = {}) => {
    // Süren otomatik kayıt önce biter: kayıttan ÖNCE okunmuş bir yanıt tabanı geri sarmasın (sahte çakışma)
    await settleSave()
    const my = ++seq.current
    loadInFlight.current = true
    inFlightKeepDraft.current = keepDraft
    setState((s) => ({ ...s, loading: true }))
    try {
      const res = await api.techErrors.report(reportId)
      if (my !== seq.current) return null
      if (res?.success && res.data?.report) {
        applyLoaded(res.data, keepDraft)
        setState({ loading: false, error: null, status: null })
        // Okunan rapor çağırana döner (sonucu bilinmeyen gönderimin denetimi); geç kalan / hatalı okuma null
        return res.data
      }
      setState({ loading: false, error: res?.error || tRef.current('te.loadError'), status: res?.status ?? null })
    } catch (e) {
      if (my !== seq.current) return null
      setState({ loading: false, error: e?.message || tRef.current('te.loadError'), status: 0 })
    } finally {
      if (my === seq.current) loadInFlight.current = false
    }
    return null
  }, [reportId, applyLoaded, settleSave])
  useEffect(() => { load() }, [load])
  // Ay geçişiyle açıldıysa odak yeni raporun başlığına (tıklanan düğme yeniden kurulumda kaybolur — inceleme 2026-10-14)
  const hasData = !!data && !!draft
  useEffect(() => {
    if (!hasData || !focusTitleRef?.current) return
    focusTitleRef.current = false
    titleRef.current?.focus()
  }, [hasData, focusTitleRef])

  const dirty = draft != null && base.json != null && !isSavedJson(canonJson(draft))
  // Düzenleme YETKİSİ (sunucunun kararı). `readOnly` buna ek olarak ONAY KİLİDİNİ de kapsar (2026-11-20, B3): onay bekleyen
  // ya da onaylanmış (eskimemiş) rapor kilitli açılır — PO'nun incelediği sürüm sessizce değişmesin. Eylemler (gönder,
  // onaya gönder, yöneticilere gönder, şablonu aç) YETKİYE (`noEdit`) bakar; düzenleme, otomatik kayıt, görsel alma, olay
  // kaydından alma `readOnly`'ye. Kilit bu düzenleyicide "Düzenlemeyi aç" ile (onayla) açılır; tam yeniden yüklemede ya da
  // onay durumu değişince (yeni istek, karar — parmak izi değişir) YERİNDE yeniden kilitlenir: taslak korunur, kaydetmek
  // için kilit yeniden açılır (inceleme 2026-11-20 — açık kalsaydı sıradaki otomatik kayıt yeni isteği sessizce eskitirdi)
  const noEdit = !data?.can_edit
  const lockState = approvalLockState(data)
  const lockFp = approvalLockFingerprint(data)
  const approvalLocked = lockFp != null && unlockedFp !== lockFp
  const relocked = approvalLocked && unlockedFp != null
  const unlockedFpRef = useRef(unlockedFp)
  unlockedFpRef.current = unlockedFp
  const readOnly = noEdit || approvalLocked
  const readOnlyRef = useRef(readOnly)
  readOnlyRef.current = readOnly
  // Gönderim / onay isteği takımın kendi kapsamı: paylaşımla düzenleyen (9. sürüm) `can_send:false` alır; eski sunucuda can_edit
  const canSend = data?.can_send != null ? !!data.can_send : !noEdit
  // Anomali konularının istemci denetimi (2026-10-18; sunucu kuralının aynası — techErrorModel.issueProblems): kaydı kilitler,
  // otomatik kayıt bu alanları kayıtlı değerinde gönderir
  // Ay adı ARAYÜZ dilinde (inceleme 2026-10-18: İngilizce arayüzde Türkçe ay adı çıkıyordu)
  const issueChecks = useMemo(() => issueValidation(data?.template, draft?.issues,
    data?.report ? { year: data.report.year, month: data.report.month } : null, uiLang), [data?.template, draft?.issues, data?.report, uiLang])
  const issueChecksRef = useRef(issueChecks)
  issueChecksRef.current = issueChecks
  const hasClientErrors = hasAny(clientErrors) || Object.keys(issueChecks).length > 0
  const clientErrorsRef = useRef(clientErrors)
  clientErrorsRef.current = clientErrors
  const hasPending = hasAny(pending)
  const pendingRef = useRef(pending)
  pendingRef.current = pending
  // Yarım yazılmış sayı da kaydedilmemiş sayılır (ayrılırken sorulur, sekme kapanırken uyarılır)
  const unsaved = dirty || hasPending
  const setFieldPending = useCallback((key, p) => setPendingMap((m) => {
    if (!!m[key] === !!p) return m
    const out = { ...m }
    if (p) out[key] = true
    else delete out[key]
    return out
  }), [])
  const issueErrorTexts = useMemo(() => {
    const out = {}
    for (const [k, v] of Object.entries(issueChecks)) out[k] = t(v.key, ...(v.params || []))
    return out
  }, [issueChecks, t])
  const shownIssueErrors = useMemo(() => {
    if (showRequired) return issueErrorTexts
    const out = {}
    for (const [k, v] of Object.entries(issueChecks)) if (!v.required) out[k] = issueErrorTexts[k]
    return out
  }, [issueChecks, issueErrorTexts, showRequired])
  const fieldErrors = useMemo(() => ({ ...serverErrors, ...shownIssueErrors, ...clientErrors }),
    [serverErrors, shownIssueErrors, clientErrors])
  // Bölüm rozeti ("N alan düzeltilmeli") HENÜZ GÖSTERİLMEYEN boş zorunlu anomali alanlarını da sayar (inceleme 2026-10-18:
  // otomatik kayıt onları sessizce kayıtlı değerinde gönderiyordu, kapalı bölüm "temiz" görünüyordu)
  const countedErrors = useMemo(() => ({ ...serverErrors, ...issueErrorTexts, ...clientErrors }),
    [serverErrors, issueErrorTexts, clientErrors])
  /** Kaydı durduran istemci sorunu var mı (alan hatası ya da anomali denetimi)? */
  const blockingNow = () => hasAny(clientErrorsRef.current) || Object.keys(issueChecksRef.current).length > 0

  // Yazarken yerel yedek (1 sn sonra) — sekme kapanır / ağ düşerse emek kaybolmasın. Taslak yeniden temizlenince bu
  // sayfanın yazdığı yedek silinir (sonraki ziyarette boşuna "geri yükle" önerilmesin).
  useEffect(() => {
    if (readOnly) return undefined
    if (!dirty) {
      if (wroteBackup.current) { dropBackup(reportId); wroteBackup.current = false }
      return undefined
    }
    const h = setTimeout(() => {
      writeBackup(reportId, { version: base.version, values: draft, at: Date.now() })
      wroteBackup.current = true
    }, 1000)
    backupTimer.current = h
    return () => clearTimeout(h)
  }, [draft, dirty, readOnly, reportId, base.version])

  // Sayfadan çıkarken (uygulamada başka sekme, geri) son saniyenin düzenlemesi de yedeklenir
  const flushBackup = useRef(null)
  flushBackup.current = () => {
    // Çıkış (logout) kişisel kayıtları sildikten sonra yeniden yazılmaz: sahip işareti yoksa oturum kapanmıştır
    if (skipFlush.current || readOnly || !dirty || !draft || !storageOwner()) return
    writeBackup(reportId, { version: base.version, values: draft, at: Date.now() })
  }
  useEffect(() => () => flushBackup.current?.(), [])

  useUnsavedWork(unsaved)   // başka pencereden "raporu aç" isteği taslağı sessizce bırakmasın
  useEffect(() => {
    if (!unsaved) return undefined
    const h = (e) => { e.preventDefault(); e.returnValue = '' }
    window.addEventListener('beforeunload', h)
    return () => window.removeEventListener('beforeunload', h)
  }, [unsaved])

  // Grafik yuvasının DIŞINA bırakılan dosya tarayıcıyı görsele götürmesin (kaydedilmemiş taslak kaybolurdu). Onay kilidinde
  // de (B3): yuvalar bırakmayı kabul etmez, sayfa dosyaya gitmesin
  useFileDropGuard(!noEdit)

  const tpl = data?.template
  const report = data?.report
  const channel = data?.channel
  // Olay kaydı bağları (2026-11-20): dizin yalnız bağ alanları değişince yeniden kurulur (kayıt yanıtı `data`yı yenilese de).
  // Alan hiç yoksa (eski pod) 'absent' — hiçbir şey iddia edilmez; okunamadıysa 'error' — bağlı konular "bilinmiyor"
  const dataLoaded = data != null
  const linksPresent = dataLoaded && Object.prototype.hasOwnProperty.call(data, 'incident_links')
  const linksRaw = data?.incident_links
  const linksError = data?.incident_links_error === true
  const linkIndex = useMemo(() => linksIndex(!dataLoaded ? null
    : (linksPresent || linksError ? { incident_links: linksRaw, incident_links_error: linksError } : NO_LINKS_SRC)),
  [dataLoaded, linksPresent, linksRaw, linksError])
  const linkIndexRef = useRef(linkIndex)
  linkIndexRef.current = linkIndex
  syncingRef.current = syncingLinks
  // "Olay kaydından al": yazabilen + olay kayıtlarını okuyabilen kullanıcı; eski pod (bağ alanı hiç yok) düğmeyi göstermez
  const canImport = !readOnly && canViewIncidents && linkIndex.known !== 'absent'
  // Bir işlem (kayıt, PDF, gönderim, bağ işlemi) ya da açılış eşitlemesi sürerken olay kaydı eylemleri KAPALI (görünür) —
  // bağlam olarak: kart memo'su bozulmaz, yalnız çubuk / işaret / içe alma düğmesi yeniden çizilir
  const incidentLocked = busy != null || syncingLinks
  const incidentOpCtx = useMemo(() => ({ locked: incidentLocked }), [incidentLocked])
  // Bu penceredeki görsel değişikliği sayacı: eşitleme okuması bu pencerenin daha yeni yüklemesini ezmesin
  const imagesGen = useRef(0)
  const imagesRef = useRef(images)
  imagesRef.current = images
  // Görsel bölümlerinin geri çağrısı SABİT: ImagesBlock memo'su yazarken yeniden çizimi atlasın
  const onImagesChange = useCallback((fn) => {
    imagesGen.current++
    setImages(fn)
    statusGen.current++
    setPreviewRev(bumpMailPreviewContent(reportId))
    setData((d) => (d ? { ...d, report: { ...d.report, status: d.report.status === 'sent' ? 'changed' : d.report.status } } : d))
  }, [reportId])
  // Görsel paneli (2026-10-18): öteki penceredeki yükleme / silme yalnız görsel listesini yeniden okur (taslağa dokunmaz).
  // İnceleme 2026-10-18: liste değişmediyse hiçbir şey uygulanmaz; değiştiyse durum SUNUCUNUN yanıtından gelir (gönderilmiş
  // raporda panel açılınca her pencere dönüşü "gönderimden sonra değişti" demiyor). Değişen liste e-posta önizlemesinin de
  // içeriğidir (önizleme eski isteğe katılmaz) ve durumu bu pencere yazar (gönderim yoklamasının eski yanıtı ezmesin)
  const applySyncedImages = useCallback((list, status) => {
    // Panelde SİLİNEN konu görselinin açıklaması taslaktan düşer (son inceleme 2026-10-18: boş yuvanın açıklaması taslakta ve
    // kayıtta kalıyordu — bu pencerenin kendi silmesi bunu `onRemoved` ile zaten yapar). Açıklama kayıtlıysa bu bir
    // değişikliktir ve öteki düzenlemeler gibi kaydedilir; yalnız taslakta olan açıklama taslağı kayıtlı hâline yaklaştırır
    // (sahte "kaydedilmemiş değişiklik" yok — dropIssueCaptions değişmeyen taslağı aynen döner)
    // Salt okunur görünümde taslak değişmez (açıklama görselle birlikte zaten görünmez; sahte "kaydedilmemiş" olmasın)
    const now = new Set((list || []).map((i) => i?.slot_id))
    const gone = (imagesRef.current || []).map((i) => (now.has(i?.slot_id) ? null : parseIssueSlot(i?.slot_id))).filter(Boolean)
    if (gone.length && !readOnlyRef.current) {
      setDraft((d) => dropIssueCaptions(d, gone))
      setClientErrors((e) => {
        const keys = gone.map((p) => `issue:${p.sectionId}:${p.issueId}:caption${p.n}`).filter((k) => k in e)
        if (!keys.length) return e
        const out = { ...e }
        for (const k of keys) delete out[k]
        return out
      })
    }
    setImages(list)
    setPreviewRev(bumpMailPreviewContent(reportId))
    if (status) {
      statusGen.current++
      setData((d) => (d ? { ...d, report: { ...d.report, status } } : d))
    }
  }, [reportId])
  useImagesSync(reportId, { getImages: () => imagesRef.current, apply: applySyncedImages, localGen: imagesGen })
  const resolve = useCallback((p) => resolvePlaceholders(p, channel?.name, report?.year, report?.month, tpl?.lang),
    [channel?.name, report?.year, report?.month, tpl?.lang])
  const resolveText = useCallback((p) => resolveTextPlaceholders(p, channel?.name, report?.year, report?.month, tpl?.lang),
    [channel?.name, report?.year, report?.month, tpl?.lang])

  /** Sunucu hatalarından verilen öneklerle eşleşenleri kaldırır (+ belge geneli `values`). */
  const clearServer = (match) => setServerErrors((e) => {
    const keys = Object.keys(e).filter((k) => k === 'values' || match(k))
    if (!keys.length) return e
    const out = { ...e }
    for (const k of keys) delete out[k]
    return out
  })
  // Konu adedinin kısaltma üssü SABİT geri çağrı (anomali kartları memo — her tuşta yeniden kurulmasın)
  const setUnit = useCallback((key, exp) => {
    // Anahtar: alan kimliği, issues.<bölüm>.<konu>.<alan> ya da tables.<bölüm>.<satır>.<kolon>
    const parts = String(key).split('.')
    markHot(parts[0] === 'issues' || parts[0] === 'tables' ? parts[1] : blockOfFieldRef.current.get(key))
    setDraft((d) => {
      const units = withUnit(d.units, key, exp)
      return units === d.units ? d : { ...d, units }
    })
  }, [markHot])
  const setField = (id, v, exp = null) => {
    markHot(blockOfFieldRef.current.get(id))
    setDraft((d) => {
      const units = withUnit(d.units, id, v == null ? null : exp)
      // Değer değişince birim sorusu onayı düşer (2026-12-25): onay "bu ay|geçen ay" metnine bağlıdır, yeni değer yeniden sorulur
      const dropOk = d.scale_ok?.[id] != null && d.fields?.[id] !== v
      let scaleOk = d.scale_ok
      if (dropOk) { scaleOk = { ...d.scale_ok }; delete scaleOk[id] }
      return { ...d, fields: { ...d.fields, [id]: v }, ...(units === d.units ? {} : { units }), ...(dropOk ? { scale_ok: scaleOk } : {}) }
    })
    clearServer((k) => k === `values.${id}`)
    if (v === false) {
      // Muaf olan (gizlenen) alanın hatası görünmeden kaydı kilitlemesin
      for (const dep of allFields(data?.template).filter((f) => f.skip_if_no === id)) {
        setFieldError(`values.${dep.id}`, null)
        clearServer((k) => k === `values.${dep.id}`)
      }
    }
  }
  /**
   * Birim sorusu onayı (2026-12-25): "Evet, doğru" → alan kimliği → "<bu ay>|<geçen ay>" (scaleOkValue); null = onayı geri al.
   * SABİT geri çağrı (alan kartları memo). Salt okunur / onay sürecinde kilitli raporda hiçbir şey yazılmaz.
   */
  const setScaleOk = useCallback((id, value) => {
    if (readOnlyRef.current) return
    markHot(blockOfFieldRef.current.get(id))
    setDraft((d) => {
      const cur = d.scale_ok?.[id] ?? null
      if ((value ?? null) === cur) return d
      const scaleOk = { ...(d.scale_ok || {}) }
      if (value == null) delete scaleOk[id]
      else scaleOk[id] = value
      return { ...d, scale_ok: scaleOk }
    })
  }, [markHot])
  /** Raporun o aya özel hedefi (2026-10-17, 4b): boş = şablon hedefi (anahtar silinir, kayda gitmez). */
  const setTarget = (id, v) => {
    markHot(blockOfFieldRef.current.get(id))
    setDraft((d) => {
      const targets = { ...(d.targets || {}) }
      if (v == null || v === '') delete targets[id]
      else targets[id] = v
      return { ...d, targets }
    })
    clearServer((k) => k === `targets.${id}`)
  }
  // Konu güncellemesi SABİT ve işlevsel (inceleme 2026-10-18): kartlar memo — geri çağrı her tuşta yeniden kurulmasın, güncelleme
  // en son taslak üzerinde yapılsın (kapanıştaki eski liste başka kartın değişikliğini ezmesin)
  const updateIssues = useCallback((sid, fn) => {
    markHot(sid)
    setDraft((d) => ({ ...d, issues: { ...d.issues, [sid]: fn(d.issues?.[sid] || []) } }))
    setServerErrors((e) => {
      const keys = Object.keys(e).filter((k) => k === 'values' || k.startsWith(`issues.${sid}.`))
      if (!keys.length) return e
      const out = { ...e }
      for (const k of keys) delete out[k]
      return out
    })
  }, [markHot])
  const setText = (sid, v) => {
    markHot(sid)
    setDraft((d) => ({ ...d, texts: { ...d.texts, [sid]: v } }))
    clearServer((k) => k === `text.${sid}`)
  }
  /** Elle düzenlenmiş özeti kaldırır (anahtar silinir — "boş metin" bölümü basmamak demektir, "yok" ise otomatik). */
  const clearText = (sid) => {
    markHot(sid)
    setDraft((d) => {
      if (!(sid in (d.texts || {}))) return d
      const texts = { ...d.texts }
      delete texts[sid]
      return { ...d, texts }
    })
    clearServer((k) => k === `text.${sid}`)
  }
  const setCell = (sid, rid, cid, v, exp = null) => {
    markHot(sid)
    setDraft((d) => {
      const tables = { ...(d.tables || {}) }
      const rows = { ...(tables[sid] || {}) }
      rows[rid] = { ...(rows[rid] || {}), [cid]: v }
      tables[sid] = rows
      const units = withUnit(d.units, `tables.${sid}.${rid}.${cid}`, v == null ? null : exp)
      return { ...d, tables, ...(units === d.units ? {} : { units }) }
    })
    clearServer((k) => k === `tables.${sid}.${rid}.${cid}`)
  }
  const setFieldError = useCallback((key, msg) => setClientErrors((e) => {
    if ((e[key] || null) === (msg || null)) return e
    const out = { ...e }
    if (msg) out[key] = msg
    else delete out[key]
    return out
  }), [])

  /**
   * Kaydeder; başarıyla (ya da değişiklik yoksa) true döner. Süren bir kayıt varsa önce onu bekler (aynı sürümle iki
   * istek gitmez). `auto`: otomatik kayıt — sessiz, geçersiz alanlar kayıtlı değerinde gönderilir.
   */
  function save(opts = {}) {
    const run = (async () => {
      await settleSave()
      return doSave(opts)
    })()
    savePromise.current = run
    const clear = () => { if (savePromise.current === run) savePromise.current = null }
    run.then(clear, clear)
    return run
  }

  /** Yanıtı alınamayan kayıt gövdesi (bkz. `unconfirmedSends`). */
  function noteUnconfirmed(json) {
    const list = unconfirmedSends.current.filter((j) => j !== json)
    list.push(json)
    unconfirmedSends.current = list.slice(-UNCONFIRMED_MAX)
  }

  /**
   * Kayıt 409 (CONCURRENT_MODIFICATION) aldı — A5 (2026-11-20). Rapor kısa süre sınırıyla yeniden okunur; taslağa ve tabana
   * DOKUNULMAZ, yalnız karar verilir:
   *   - `adopt`: sunucu tam olarak bu gönderimi tutuyor (önceki kaydın yanıtı kayboldu) → sessizce benimsenir, çakışma yok;
   *   - `retry`: sunucu bu sekmenin yanıtı alınamamış ÖNCEKİ bir gönderimini tutuyor → o taban benimsenip kayıt BİR KEZ
   *     yeniden denenir (başkasının değişikliği değil);
   *   - `conflict`: başka içerik — kim / ne zaman bilinirse banner söyler; okunamazsa bilinmeyen çakışma.
   */
  async function resolveConflict(sentJson) {
    let res
    try {
      res = await api.techErrors.report(reportId, { timeoutMs: CONFLICT_READ_TIMEOUT_MS })
    } catch {
      return { kind: 'conflict', info: true }
    }
    const rep = res?.success ? res.data?.report : null
    if (!rep || rep.version == null) return { kind: 'conflict', info: true }
    const tpl = res.data.template || canonTpl.current
    const serverJson = stableJson(canonicalValues(normalizeValues(res.data.values), tpl))
    // Şablon değiştiyse (başkası "şablonu uygula" dedi) karşılaştırma anlamsız: çakışma
    const sameTpl = !res.data.template || stableJson(res.data.template) === stableJson(canonTpl.current)
    if (sameTpl && serverJson === sentJson) return { kind: 'adopt', report: rep, json: serverJson, data: res.data }
    if (sameTpl && unconfirmedSends.current.includes(serverJson)) return { kind: 'retry', report: rep, json: serverJson, data: res.data }
    return { kind: 'conflict', info: conflictOf(rep), report: rep }
  }

  /**
   * Kayıt başarısının TEK defter işi (inceleme 2026-11-20): kayıt yanıtı ve 409 sonrası sessiz benimseme (A5) aynı yoldan
   * geçer — taban + sürüm, taslak (yalnız gönderilen hâli duruyorsa), yedek, autoHold / zorunlu alan gösterimi / sunucu
   * hataları, silinen konunun görselleri, Görsel paneli duyurusu, olay kaydı bağları, otomatik kayıt durumu, bildirim.
   * `status`: sunucunun bildirdiği rapor durumu (benimsemede); yoksa "gönderilmişse ve içerik değiştiyse changed".
   */
  function acceptSaved({ values, version, updatedAt, updatedBy, status, changed, incidentLinks, sentJson, auto, quiet }) {
    const baseJson = canonJson(values)
    const prevBase = parseJsonOr(baseRef.current.json)
    const prevTopics = imageTopicIds(prevBase, canonTpl.current)
    applyBase({ json: baseJson, version })
    // Görsel paneli konu görsellerini KAYITLI konulardan listeler (2026-10-18): kayıt görsel alan bir bölümün konu listesini
    // değiştirdiyse (eklenen konu; silinen konu — sunucu görsellerini de bu kayıtta sildi) açık panel yeniden okusun
    if (imageTopicIds(values, canonTpl.current) !== prevTopics) postImagesChanged(reportId, KIND_REPORT)
    accepted.current = auto ? { sent: sentJson, base: baseJson } : null
    // Kayıt sürerken yazılan değişiklik korunur: yanıt yalnız GÖNDERİLEN taslağın yerini alır. Otomatik kayıt taslağa
    // HİÇ dokunmaz (kullanıcı yazıyor olabilir); yedek yine silinir — içerik sunucuda
    const untouched = canonJson(draftRef.current) === sentJson
    if (untouched && !auto) {
      // Otomatik kayıt "bulunan taslak" uyarısını kaldırmaz (2. tur): kullanıcı ona henüz cevap vermemiş olabilir —
      // eski taslağın son kopyası o uyarıdadır
      setDraft(values)
      dropBackup(reportId)
      setBackup(null)
    }
    if (!auto) setAutoHold(false)
    if (!auto) setShowRequired(false)
    // Silinen konunun görselini sunucu bu kayıtta sildi (2026-10-18): yerel liste de aynı kuralla süzülür
    setImages((list) => {
      const next = list.filter((i) => issueImageAlive(i.slot_id, canonTpl.current, values))
      return next.length === list.length ? list : next
    })
    setServerErrors({})
    setState((s) => (s.loading ? { ...s, loading: false } : s))
    // Durumu YALNIZ içeriği değiştiren kayıt "changed" yapar — ancak o zaman yoklamaya "yerel değişiklik var" denir
    // (20.157.0 incelemesi: hiçbir şey değiştirmeyen kayıt da sayacı artırıyor, yoklama sonraki "sent"i yazmıyor, bayat
    // "değişti" rozeti kalıyordu)
    if (changed) statusGen.current++
    setData((d) => (d ? { ...d, report: { ...d.report, version, updated_at: updatedAt ?? d.report.updated_at,
      updated_by_name: updatedBy ?? d.report.updated_by_name,
      status: status ?? (d.report.status === 'sent' && changed ? 'changed' : d.report.status) } } : d))
    // Olay kaydı bağları (2026-11-20): sunucu her kayıtta elle değiştirilen alanları "iğneler" ve silinen konunun bağını
    // siler. Yanıt bağları taşıyorsa doğrudan; taşımıyorsa ve bağlı bir konu değiştiyse yalnız bağlar yeniden okunur
    // (taslağa / tabana dokunulmaz) — "elle değiştirildi" işareti bir sonraki yüklemeyi beklemesin
    if (Array.isArray(incidentLinks)) {
      linksSeq.current++
      setData((d) => (d ? { ...d, incident_links: incidentLinks, incident_links_error: false } : d))
    } else if (linkedTopicChanged(linkIndexRef.current, prevBase, values)) {
      refreshLinksOnly()
    }
    autoBlocked.current = null
    autoBackoff.current = { until: 0, n: 0 }
    lastSaveFailure.current = null
    unconfirmedSends.current = []           // sunucu artık bu kaydı tutuyor: önceki belirsiz gönderimler eskidi
    setAutoInfo(auto ? { at: Date.now(), ok: true } : null)
    if (!quiet && !auto) toast.success(t('te.saved'))
  }

  async function doSave({ quiet = false, auto = false, retried = false, resend = null } = {}) {
    if (!draftRef.current || readOnly) return false
    let sent
    let sentJson
    if (resend) {
      // A5 yeniden deneme (inceleme 2026-11-20): taslak YENİDEN okunmaz — ilk denemede gönderilen gövde aynen gider (arada
      // geri yüklenen eski bir yedek ya da yazılan metin bu denemeye girmez)
      sent = resend.sent
      sentJson = resend.sentJson
    } else {
      const invalidKeys = Object.keys(clientErrorsRef.current).filter((k) => clientErrorsRef.current[k])
      for (const k of Object.keys(issueChecksRef.current)) if (!invalidKeys.includes(k)) invalidKeys.push(k)
      // Elle kayıtta yarım yazılmış sayı / saat de kaydı durdurur (inceleme 2026-11-20): Ctrl/⌘+S alanı bırakmadan
      // kaydedebilir, alan hatasını ise ancak bırakılınca söyler — eski değer sessizce kaydedilip "kaydedildi" denmesin
      if (!auto && (invalidKeys.length || hasAny(pendingRef.current))) {
        lastSaveFailure.current = 'invalid'
        revealErrors()
        toast.error(t('te.fixFieldErrors'))
        return false
      }
      // Otomatik kayıtta yarım yazılmış sayı da geçersiz gibi kayıtlı değerinde gider
      if (auto) for (const k of Object.keys(pendingRef.current)) if (!invalidKeys.includes(k)) invalidKeys.push(k)
      // Otomatik kayıtta geçersiz alan sunucudaki (eski) değerinde kalır; diğer alanlar kaydedilir
      const source = auto && invalidKeys.length
        ? revertInvalidValues(draftRef.current, baseRef.current.json ? JSON.parse(baseRef.current.json) : null, invalidKeys)
        : draftRef.current
      sent = canonicalValues(source, canonTpl.current)
      sentJson = stableJson(sent)
    }
    if (isSavedJson(sentJson)) {
      lastSaveFailure.current = null
      // Süren otomatik kaydı bekleyen elle kayıt da geri bildirim alır (Kaydet'e basıldı, iş zaten yapılmıştı)
      if (!auto && !quiet) toast.success(t('te.saved'))
      return true
    }
    if (auto && sentJson === autoBlocked.current) return false
    // Uçuştaki bir yükleme (ör. gönderim sonrası) bu kaydın sürümünü eskisiyle ezmesin: düşürülür ve kayıttan SONRA
    // yeniden yapılır (gönderim durumu / "yeniden gönder" düğmesi eski kalmasın)
    const droppedLoad = loadInFlight.current
    const droppedKeepDraft = inFlightKeepDraft.current
    seq.current++
    loadInFlight.current = false
    if (auto) setAutoSaving(true)
    else setBusy('save')
    try {
      const res = await api.techErrors.saveReport(reportId, sent, baseRef.current.version,
        ...(auto ? [{ auto: true, timeoutMs: AUTOSAVE_TIMEOUT_MS }] : []))
      if (res?.success && res.data) {
        acceptSaved({ values: normalizeValues(res.data.values), version: res.data.version, updatedAt: res.data.updated_at,
          updatedBy: res.data.updated_by_name, changed: !!res.data.changed, incidentLinks: res.data.incident_links,
          sentJson, auto, quiet })
        return true
      }
      const failStatus = errorInfoOf(res)?.status
      lastSaveFailure.current = res?.code === 'CONCURRENT_MODIFICATION' ? 'conflict'
        : res?.code === 'VALIDATION_FAILED' && res?.field ? 'invalid'
          : failStatus === 0 || res?.code === 'NETWORK_ERROR' || res?.code === 'OFFLINE' ? 'network' : 'server'
      // Yanıtı belirsiz hata (ağ, zaman aşımı, ağ geçidi / 5xx): istek sunucuda işlenmiş olabilir — sonraki 409 için hatırlanır
      if (lastSaveFailure.current === 'network' || (failStatus != null && failStatus >= 500)) noteUnconfirmed(sentJson)
      if (res?.code === 'CONCURRENT_MODIFICATION') {
        const r = await resolveConflict(sentJson)
        if (r.kind === 'adopt') {
          // Sunucudaki içerik tam olarak bu gönderim (yanıtı kaybolmuş): başarıyla AYNI defter işi — çakışma uyarısı çıkmaz
          unconfirmedSends.current = unconfirmedSends.current.filter((j) => j !== r.json)
          setConflict(false)
          acceptSaved({ values: normalizeValues(r.data?.values), version: r.report.version, updatedAt: r.report.updated_at,
            updatedBy: r.report.updated_by_name, status: r.report.status, changed: true,
            incidentLinks: r.data?.incident_links, sentJson, auto, quiet })
          return true
        }
        // Sunucuda bu sekmenin yanıtı alınamamış ÖNCEKİ bir gönderimi var: taban benimsenir, AYNI gövde BİR KEZ yeniden
        // gönderilir — eski sürümlü yedek geri yüklendiyse (autoHold) ya da çakışma uyarısı açıksa ASLA (inceleme 2026-11-20)
        if (r.kind === 'retry' && !retried && !autoHoldRef.current && !conflictRef.current) {
          unconfirmedSends.current = unconfirmedSends.current.filter((j) => j !== r.json)
          applyBase({ json: r.json, version: r.report.version })
          accepted.current = null
          statusGen.current++
          setData((d) => (d ? { ...d, report: { ...d.report, version: r.report.version, updated_at: r.report.updated_at ?? d.report.updated_at,
            updated_by_name: r.report.updated_by_name ?? d.report.updated_by_name, status: r.report.status ?? d.report.status } } : d))
          return await doSave({ quiet, auto, retried: true, resend: { sent, sentJson } })
        }
        // Uyarı görünür; otomatik kayıt çakışma çözülene kadar durur. Yeniden okunan rapor varsa kim / ne zaman söylenir —
        // yeniden denemenin kendisi 409 aldıysa da (inceleme 2026-11-20)
        setConflict(r.info || (r.report ? conflictOf(r.report) : true))
      } else if (res?.code === 'VALIDATION_FAILED' && res?.field) {
        setServerErrors((e) => ({ ...e, [res.field]: res.error }))
        if (auto) { autoBlocked.current = sentJson; setAutoInfo({ at: Date.now(), ok: false, blocked: true }) }
        else {
          // Elle kayıt: sunucunun işaretlediği alanın bölümü (ve konusu) açılır — tek açık kural, açık bölümün yerine geçer
          const sid = reportErrorSection(res.field, tpl)
          if (sid) openMany([sid])
          const tk = reportErrorTopic(res.field, draftRef.current?.issues)
          if (tk) openTopicsMany([tk])
          toast.error(res.error)
        }
      } else if (auto) {
        // İstemci kaynaklı ret (4xx) aynı içerikle yinelenmez; sunucu / ağ hatası / zaman aşımı artan aralıkla denenir
        const status = errorInfoOf(res)?.status
        if (status >= 400 && status < 500) {
          autoBlocked.current = sentJson
          // Alan hatası değil (403 / 404 / 413 …): sunucunun söylediği gösterilir — "işaretli alan" yoktur
          setAutoInfo({ at: Date.now(), ok: false, blocked: true, message: res?.error || null })
        } else {
          backOff()
          setAutoInfo({ at: Date.now(), ok: false })
        }
      } else {
        toast.error(res?.error || t('te.saveError'), { details: res?.errorInfo })
      }
      return false
    } catch (e) {
      lastSaveFailure.current = 'network'
      noteUnconfirmed(sentJson)
      if (auto) { backOff(); setAutoInfo({ at: Date.now(), ok: false }) }
      else toast.error(e?.message || t('te.saveError'))
      return false
    } finally {
      if (auto) setAutoSaving(false)
      else setBusy(null)
      // Düşürülen yükleme AYNI kiple yeniden: "En son hâli yükle" tam yüklemeydi (taslak yerine sunucu + yedek önerisi)
      if (droppedLoad) load({ keepDraft: droppedKeepDraft })
    }
  }

  /** PDF / gönderim / şablon uygulama öncesi: geçersiz alan varsa durur; kaydedilmemiş değişiklik varsa kaydetmeyi önerir. */
  /** Ağ / sunucu hatasından sonra bir sonraki otomatik denemeyi öteler (30 sn → 60 → … ≤ 5 dk). */
  function backOff() {
    const n = autoBackoff.current.n + 1
    autoBackoff.current = { n, until: Date.now() + Math.min(AUTOSAVE_MS * 2 ** (n - 1), AUTOSAVE_BACKOFF_MAX_MS) }
  }

  async function ensureSaved() {
    if (noEdit) return true
    // Onay kilidi (B3): kilitliyken kayıt yapılmaz — kayıtlı içerik kullanılır; taslakta kaydedilmemiş değişiklik varsa
    // (kilit yerinde yeniden uygulandı) sessizce atlanmaz: söylenir, işlem durur (inceleme 2026-11-20)
    if (approvalLocked) {
      if (isSavedJson(canonJson(draftRef.current))) return true
      toast.error(t('te.lock.unsavedLocked'))
      return false
    }
    await settleSave()
    if (blockingNow()) { revealErrors(); toast.error(t('te.fixFieldErrors')); return false }
    if (isSavedJson(canonJson(draftRef.current))) return true
    const ok = await showConfirm({ title: t('te.saveFirstTitle'), message: t('te.saveFirstBody'), variant: 'warning',
      confirmText: t('te.saveAndContinue'), cancelText: t('te.cancel') })
    if (!ok) return false
    return save({ quiet: true })
  }

  async function downloadPdf() {
    if (!(await ensureSaved())) return
    setBusy('pdf')
    try {
      const res = await api.techErrors.downloadPdf(reportId)
      // DOWNLOAD_FAILED (inceleme 2026-10-18, 3. tur): PDF geldi ama tarayıcı indirmeyi başlatmadı — sessiz "başarı" yok
      if (!res?.success) toast.error(res?.code === 'DOWNLOAD_FAILED' ? t('te.pdfDownloadFailed') : (res?.error || t('te.pdfError')),
        { details: res?.errorInfo })
    } catch (e) {
      toast.error(e?.message || t('te.pdfError'))
    } finally {
      setBusy(null)
    }
  }

  // PO onayı (2026-10-17, S6): yönetici alıcısı tanımlı kanalda gönderim onaya bağlı — "Onaya gönder" / "Yöneticilere gönder"
  const approvalDetail = data?.approval_detail || null
  const approvalRequired = !!approvalDetail?.required

  async function requestApproval() {
    if (!(await ensureSaved())) return
    const names = (approvalDetail?.approvers || []).map((a) => a?.name).filter(Boolean)
    // Hazırlık özeti (B1): eksik / uyarı varsa onayda söylenir — engellemez ("yine de onaya gönderebilirsiniz")
    const ready = readinessConfirmText(readinessRef.current, t, 'approval')
    const ok = await showConfirm({
      title: t('te.appr.requestTitle'),
      message: t('te.appr.requestBody', names.length, names.join(', ') || '—', approvalDetail?.executive_count || 0)
        + (ready ? `\n\n${ready}` : ''),
      variant: 'info', confirmText: t('te.appr.requestConfirm'), cancelText: t('te.cancel'),
    })
    if (!ok) return
    setBusy('approval')
    try {
      const res = await api.techErrors.requestApproval(reportId)
      if (res?.success && res.data) {
        if ((res.data.mailed || 0) > 0) toast.success(t('te.appr.requested', res.data.mailed))
        else toast.info(requestNoMailText(res.data.mail_problem, t), 8000)
      } else {
        toast.error(res?.error || t('te.appr.requestError'), { details: res?.errorInfo })
      }
    } catch (e) {
      toast.error(e?.message || t('te.appr.requestError'))
    } finally {
      setBusy(null)
      load({ keepDraft: true })
    }
  }

  /**
   * Gönderim: önce kayıt (ensureSaved), sonra gönderim penceresi (R18 / C13 — eski onay sorusunun metni + isteğe bağlı ek
   * Bilgi (CC) alanı). Onay penceresi açık kalırken istek gider; sunucu ek Bilgi'yi reddederse (alan `extra_cc`) hata alanın
   * altında, pencere açık. Yeniden denenebilir hatada (429 PDF sırası / kişi başı sınır — `sendFailureKind`) pencere de AÇIK
   * kalır, hata pencerenin içinde, yazılan ek Bilgi korunur (inceleme 2026-10-18: pencere kapanıyor, bir sonraki "Gönder" ek
   * adresleri olmadan — geri alınamaz — gidebiliyordu); rapor arkada yenilenir. Başarıda ve kesin hatada pencere kapanır,
   * bildirim gösterilir.
   *
   * Sonucu BİLİNMEYEN hatada (ağ hatası, 409 `SEND_IN_PROGRESS`, 503 / 504 — inceleme 2026-10-18, 3. tur) gönderim gitmiş ya
   * da sürüyor olabilir: pencere açık, "Gönder" (ve Ctrl+Enter) rapor YENİDEN OKUNUP durum bilinene kadar KİLİTLİ
   * (`checkUnsureSend`, okuma beklenir). Gitmiş / sürüyor / kuyrukta → pencere kapanır, durum bildirilir; açıkça gitmemiş →
   * "Gönder" yeniden açılır, ek Bilgi korunur; okunamadı → kilit kalır, "Durumu yeniden denetle". Eskiden kilit yoktu: ilk
   * istek sunucuda tamamlandıysa ikinci tıklama raporu yöneticilere İKİNCİ kez yolluyordu (`claimSend` gönderilmiş raporun
   * yeniden gönderimine izin verir).
   */
  async function send() {
    if (!(await ensureSaved())) return
    if (queuedWaiting()) {
      // Önceki kuyruğun sonucu hâlâ bekleniyor (REP-2): pencere aynı kilitli bantla, taşınan ek Bilgi'yle açılır
      setSendDialog({ error: null, failure: queuedFailure(), initialCc: ccCarry.current })
      return
    }
    if (unsureSend.current) {
      // Çözülmemiş belirsiz gönderim: pencere kilitli açılır, taşınan ek Bilgi'yle (bant "korundu" der) ve durum yeniden
      // denetlenir (taze, kilitsiz, boş pencere değil)
      const u = unsureSend.current
      setSendDialog({ error: null, failure: unsureFailure(u, 'checking'), initialCc: ccCarry.current })
      checkUnsureSend()
      return
    }
    const r = resumeSend.current
    resumeSend.current = null
    // Gönderim "gitmemiş" çözülmüştü: "gitmemiş" bandı + taşınan ek Bilgi (ilk açılışta o denemenin adresleri, sonra
    // kullanıcının son yazdığı) — yalnız o okumadan beri raporda gönderim olmadıysa. Eldeki satır bayat olabilir (20.157.0
    // incelemesi: başka sekme / kişi arada göndermişse bant "yeniden gönderebilirsiniz" deyip ikinci gönderime çağırıyordu):
    // önce rapor YENİDEN okunur, bant yalnız TAZE satır hâlâ yeni gönderim göstermiyorsa çıkar
    if (r) {
      const fresh = await readSendStatus()
      if (fresh && sameSendMark(r.mark, fresh)) {
        resumeSend.current = r
        setSendDialog({ error: null, failure: notSentFailure(r.details), initialCc: ccCarry.current })
        return
      }
      if (!fresh) {
        // Okunamadı: "gitmemiş" denmez (bilinmiyor) — pencere bantsız açılır ama taşınan ek Bilgi ALANDA (bu dalda boş açılış
        // ek adresleri sessizce düşürür, gönderim geri alınamaz); sonraki açılış yeniden denetler
        resumeSend.current = r
        setSendDialog({ error: null, failure: null, initialCc: ccCarry.current })
        return
      }
    }
    ccCarry.current = ''
    setSendDialog({ error: null, failure: null })
  }

  /**
   * Gönderim alanlarının taze okuması ("gitmemiş" bandından önce — 20.157.0 incelemesi): raporu okur, yalnız gönderim
   * alanlarını işler (yoklamayla aynı: taslak / sürüm değişmez; istekten sonra yerelde "changed" olduysa "sent" yazılmaz;
   * okuma sürerken tam yükleme başladıysa satıra yazılmaz). Okuma sürerken `busy` 'sendcheck'. Okunamazsa `null`.
   */
  async function readSendStatus() {
    setBusy('sendcheck')
    const loadSeq = seq.current
    const statusMark = statusGen.current
    let fresh = null
    try {
      const res = await api.techErrors.report(reportId)
      fresh = res?.success ? res.data?.report || null : null
    } catch {
      fresh = null
    } finally {
      setBusy(null)
    }
    if (fresh && loadSeq === seq.current) {
      const keepChanged = statusGen.current !== statusMark
      setData((d) => (d ? { ...d, report: withSendStatus(d.report, fresh, { keepChanged }) } : d))
    }
    return fresh
  }

  /** "Gitmemiş" bandı: metin taşınan ek Bilgi'ye göre (boşsa "korundu" demez). */
  function notSentFailure(details) {
    return { kind: 'retry', title: t('te.send.checkedNotSentTitle'),
      message: ccCarry.current.trim() ? t('te.send.checkedNotSent') : t('te.send.checkedNotSentNoCc'), details: details ?? null }
  }

  /** Pencere içi yeniden denenebilir hata bandı: başlık, metin (+ "ek Bilgi korundu"), künye. */
  function sendFailure(kind, res, fallback) {
    const msg = res?.message || res?.error || fallback
    return { kind, title: t('te.send.retryTitle'), message: `${msg} ${t('te.send.retryKept')}`,
      details: res?.errorInfo ?? errorInfoOf(res) }
  }

  /**
   * Önceki gönderim posta kuyruğunda (409 `SEND_QUEUED`; inceleme REP-2): bilgi bandı "ilk gönderim posta sunucusunun
   * sonucunu bekliyor — sonuç burada görünecek"; "yeniden basın" DENMEZ, "Gönder" kilitli (`SendDialog` `kind: 'queued'`).
   */
  function queuedFailure() {
    return { kind: 'queued', title: t('te.send.queuedTitle'), message: t('te.send.queuedWait'), details: null }
  }

  /** Önceki kuyruğun sonucu hâlâ bekleniyor mu (bekleme kaydı + AYNI yoklama sürüyor). */
  function queuedWaiting() {
    const w = queuedWait.current
    const p = sendPollRef.current
    return !!(w && p && p.id === w.pollId)
  }

  /**
   * Bekleyen kuyruğun yoklaması BİTTİ (REP-2): pencere hâlâ bekleme bandını gösteriyorsa `next` ile değiştirilir (`null` =
   * pencere kapanır, `undefined` = bant kalkar, kilit açılır); bekleme kaydı silinir.
   */
  function endQueuedWait(pollId, next) {
    if (!queuedWait.current || queuedWait.current.pollId !== pollId) return
    queuedWait.current = null
    setSendDialog((d) => {
      if (!d || d.failure?.kind !== 'queued') return d
      if (next === null) return null
      return { ...d, failure: next === undefined ? null : next }
    })
  }

  /** Sonucu bilinmeyen gönderimin bandı: `check` 'checking' (rapor okunuyor) | 'unknown' (okunamadı) — ikisinde de kilitli. */
  function unsureFailure(u, check) {
    const tail = check === 'unknown' ? t('te.send.unsureCheckFailed') : t('te.send.unsureBody')
    return { kind: 'unsure', check, title: t('te.send.unsureTitle'), message: `${u.msg} ${tail}`, details: u.details }
  }

  /**
   * Sonucu bilinmeyen gönderimden sonra raporu YENİDEN OKUR (beklenir) ve durumu pencereye taşır. Okuma sürerken `busy`
   * 'sendcheck': düzenleyicinin gönder / gezinme düğmeleri ve otomatik kayıt bekler; pencere kapatılabilir (sonuç yine
   * bildirilir; çözülmezse yeniden açılışta kilit taşınır).
   */
  async function checkUnsureSend() {
    const u = unsureSend.current
    if (!u) return
    setBusy('sendcheck')
    setSendDialog((d) => (d ? { ...d, failure: unsureFailure(u, 'checking') } : d))
    let after = null
    try {
      const loaded = await load({ keepDraft: true })
      after = loaded?.report || null
    } catch {
      after = null
    } finally {
      setBusy(null)
    }
    if (unsureSend.current !== u) return
    const outcome = unsureSendOutcome(u.before, after)
    if (outcome === 'unknown') {
      setSendDialog((d) => (d ? { ...d, failure: unsureFailure(u, 'unknown') } : d))
      return
    }
    unsureSend.current = null
    if (outcome === 'notSent') {
      // Yeniden açılış da bu bandı ve taşınan ek Bilgi'yi getirir (pencere şimdi kapalıysa bildirim söyler)
      resumeSend.current = { details: u.details, mark: sendMarkOf(after) }
      if (!sendDialogRef.current) {
        toast.info(ccCarry.current.trim() ? t('te.send.checkedNotSentClosed') : t('te.send.checkedNotSentClosedNoCc'), 12000)
      }
      setSendDialog((d) => (d ? { ...d, failure: notSentFailure(u.details) } : d))
      return
    }
    // Yoklama bu denemenin yazılan ek Bilgi'sini taşır ("gitmedi" çıkarsa ilk açılış onunla); pencere taze açılır
    const extraCc = ccCarry.current
    ccCarry.current = ''
    setSendDialog(null)
    if (outcome === 'sent') toast.success(t('te.send.checkedSent'))
    else if (outcome === 'queued') toast.info(t('te.sendQueued'))
    else toast.info(t('te.send.checkedSending'))
    // Sürüyor / kuyrukta: sonuç gelene kadar gönderim durumu yoklanır ("Gönder" kendiliğinden açılır, sonuç bildirilir).
    // Taban gönderimden ÖNCEKİ satır; kuyruktaysa bu denemenin kuyruğunu gösteren okuma (5. tur)
    if (outcome !== 'sent') {
      startSendPoll(outcome === 'queued' ? pollBaselineAfterQueued(u.before, after) : { baseline: u.before, own: false }, extraCc)
    }
  }

  function setPoll(p) {
    sendPollRef.current = p
    setSendPoll(p)
  }

  /**
   * Gönderim durumunu yoklamaya başlar (en çok `SEND_POLL_MAX_MS`; yeni deneme ya da kesin sonuç durdurur). `base` =
   * `{ baseline, own }` (`sendPollStep`), `extraCc` = bu denemenin ek Bilgi'si. Yoklamanın kimliğini döner.
   */
  function startSendPoll(base, extraCc = '') {
    pollSeq.current++
    const id = ++pollIds.current
    setPoll({ id, until: Date.now() + SEND_POLL_MAX_MS, baseline: base?.baseline ?? null, own: !!base?.own, extraCc: extraCc || '' })
    return id
  }

  function stopSendPoll() {
    pollSeq.current++
    setPoll(null)
  }

  /**
   * Yoklama turu (inceleme 2026-10-18, 4. tur): raporu okur ve YALNIZ gönderim alanlarını işler (`withSendStatus` — taslak,
   * taban sürümü, şablon değişmez). Sıra korumalı: yoklama durdurulduysa / yeniden başladıysa ya da tur sürerken tam yükleme
   * ya da kayıt BAŞLADIYSA (daha taze veri) yanıt düşer; istekten sonra kayıt yanıtı / görsel değişikliği durumu yerelde
   * "changed" yaptıysa yanıttaki "sent" onun üstüne yazılmaz (5. tur). Karar `sendPollStep` ile gönderimden ÖNCEKİ satıra
   * (ya da bu denemenin kuyruğuna) göre: bırakılan talep (PDF sırası dolu, onay eskidi) "gitmedi" sayılır — "Gönder" açılır,
   * sonraki açılış yazılan ek Bilgi'yle. Kesin sonuçta durur ve bildirir; süre dolunca "sonuç gelmedi" der. Hiç reddetmez
   * (yoklama kancası reddi yüzeye çıkarırdı).
   */
  async function pollSendStatus() {
    const p = sendPollRef.current
    if (!p) return
    if (Date.now() > p.until) {
      stopSendPoll()
      toast.info(t('te.send.pollUnknown', Math.round(SEND_POLL_MAX_MS / 60000)), 12000)
      // Bekleyen kuyruk 10 dk'da sonuçlanmadı (REP-2): kilit kalkar — sunucu kuyruk hâlâ sürüyorsa yeni gönderimi yine reddeder
      endQueuedWait(p.id, { kind: 'retry', title: t('te.send.queuedTitle'),
        message: t('te.send.queuedTimeout', Math.round(SEND_POLL_MAX_MS / 60000)), details: null })
      return
    }
    const my = ++pollSeq.current
    const loadSeq = seq.current
    const statusMark = statusGen.current
    let res = null
    try { res = await api.techErrors.report(reportId) } catch { res = null }
    const cur = sendPollRef.current
    if (my !== pollSeq.current || loadSeq !== seq.current || !cur || cur.id !== p.id) return
    const fresh = res?.success ? res.data?.report : null
    const step = sendPollStep(cur, fresh)
    if (!step.outcome) return                         // okunamadı: bir sonraki turda yeniden
    const keepChanged = statusGen.current !== statusMark
    setData((d) => (d ? { ...d, report: withSendStatus(d.report, fresh, { keepChanged }) } : d))
    if (step.outcome === 'pending') {
      if (step.poll !== cur) setPoll(step.poll)       // bu denemenin kuyruğu görüldü: sonraki turlar onun sonucuna bakar
      return
    }
    stopSendPoll()
    if (step.outcome === 'sent') {
      ccCarry.current = ''
      resumeSend.current = null
      toast.success(t('te.send.pollSent'))
      endQueuedWait(cur.id, null)                      // bekleyen kuyruk teslim edildi: ikinci gönderim yok, pencere kapanır
    } else if (step.outcome === 'notSent') {
      // Gitmedi: "Gönder" açık; sonraki açılış "gitmemiş" bandı + bu denemenin ek Bilgi'siyle (pencere açıksa kullanıcının
      // yazdığına dokunulmaz)
      if (!sendDialogRef.current) ccCarry.current = cur.extraCc || ''
      resumeSend.current = { details: null, mark: sendMarkOf(fresh) }
      queuedWait.current = null
      setSendDialog((d) => (d ? { ...d, failure: notSentFailure(null) } : d))
      toast.error(cur.extraCc ? t('te.send.pollNotSentCc') : t('te.send.pollNotSent'), 12000)
    } else if (step.outcome === 'superseded') {
      toast.info(t('te.send.pollSuperseded'), 12000)
      endQueuedWait(cur.id, null)
    } else {
      toast.info(t('te.send.pollUnknown', Math.round(SEND_POLL_MAX_MS / 60000)), 12000)
      endQueuedWait(cur.id, { kind: 'retry', title: t('te.send.queuedTitle'),
        message: t('te.send.queuedTimeout', Math.round(SEND_POLL_MAX_MS / 60000)), details: null })
    }
  }
  useVisibleInterval(pollSendStatus, sendPoll ? SEND_POLL_MS : null, false)
  // Ayrılınca uçuştaki yoklama yanıtı düşer
  useEffect(() => () => { pollSeq.current++ }, [])

  async function confirmSend(extraCc) {
    if (busy != null || unsureSend.current || queuedWaiting()) return
    // Gönderimden ÖNCEKİ rapor satırı: sonucu bilinmeyen hatada yeniden okunanla karşılaştırılır
    const before = data?.report || null
    setBusy('send')
    setSendDialog((d) => (d ? { ...d, failure: null } : d))
    // Yeni deneme: önceki "gitmemiş" bandı ve süren yoklama biter (bu denemenin sonucu kendi yolundan)
    resumeSend.current = null
    stopSendPoll()
    let keepOpen = false
    let refresh = true
    let unsure = null
    let queued = false
    let queuedRefusal = false
    let refreshing = null
    const markUnsure = (r) => {
      keepOpen = true
      refresh = false
      // Ek Bilgi taşınır: pencere kapatılıp yeniden açılırsa alan bu adreslerle (sonra kullanıcının son yazdığıyla) açılır
      ccCarry.current = extraCc || ''
      unsure = { before, msg: r?.message || r?.error || t('te.sendError'), details: errorInfoOf(r) }
      unsureSend.current = unsure
      setSendDialog({ error: null, failure: unsureFailure(unsure, 'checking'), initialCc: ccCarry.current })
    }
    try {
      // Ek Bilgi yoksa gövdesiz (eski çağrı aynen); varsa yalnız `extra_cc`
      const res = extraCc ? await api.techErrors.send(reportId, { extra_cc: extraCc }) : await api.techErrors.send(reportId)
      const kind = sendFailureKind(res)
      if (res?.success && res.data) {
        const cc = (res.data.cc || []).join(', ')
        const to = (res.data.to || []).join(', ')
        ccCarry.current = ''
        // Kuyruk: posta servisinin sonucu gelene kadar durum yoklanır (bildirim "kendiliğinden Gönderildi olur" der)
        if (res.data.state === 'QUEUED') { toast.info(t('te.sendQueued')); queued = true }
        // Kime boş (inceleme 2026-10-18, 2. tur: yöneticilerin hepsi pasif, posta yalnız Bilgi'ye gitti) → boş liste yazılmaz
        else if (!to && cc) toast.success(t('te.sendDoneCcOnly', cc))
        else if (!to) toast.success(t('te.sendDonePlain'))
        else if (extraCc && cc) toast.success(t('te.sendDoneCc', to, cc))
        else toast.success(t('te.sendDone', to))
        // Dönüşümlü dağıtım (inceleme 2026-10-18): ek Bilgi'yi bilmeyen eski bir pod gövdeyi yok sayıp gönderir ve yanıtta
        // `cc` olmaz — ek adreslere posta gitmemiş olabilir; sessiz "gönderildi" yerine kullanıcıya söylenir
        if (extraCc && !Array.isArray(res.data.cc)) toast.info(t('te.sendCcNotConfirmed'), 12000)
      } else if (res?.field === 'extra_cc') {
        keepOpen = true
        refresh = false
        setSendDialog({ error: res.error || t('te.send.ccRejected'), failure: null })
      } else if (kind === 'unsure') {
        markUnsure(res)
      } else if (kind === 'queued') {
        // Önceki gönderim posta kuyruğunda (REP-2): bu gönderim gitmedi; o kuyruğun sonucu beklenir, "Gönder" kilitli
        keepOpen = true
        queuedRefusal = true
        ccCarry.current = extraCc || ''
        setSendDialog({ error: null, failure: queuedFailure(), initialCc: ccCarry.current })
      } else if (kind) {
        keepOpen = true
        setSendDialog({ error: null, failure: sendFailure(kind, res, t('te.sendError')) })
      } else {
        toast.error(res?.error || t('te.sendError'), { details: res?.errorInfo })
      }
    } catch (e) {
      const kind = sendFailureKind(e)
      if (kind === 'unsure') markUnsure(e)
      else if (kind === 'queued') {
        keepOpen = true
        queuedRefusal = true
        ccCarry.current = extraCc || ''
        setSendDialog({ error: null, failure: queuedFailure(), initialCc: ccCarry.current })
      } else if (kind) {
        keepOpen = true
        setSendDialog({ error: null, failure: sendFailure(kind, e, t('te.sendError')) })
      } else toast.error(e?.message || t('te.sendError'))
    } finally {
      setBusy(null)
      if (!keepOpen) setSendDialog(null)
      // Pencere açık kalsa da rapor arkada yenilenir (gönderim başka sekmede sürüyor)
      if (refresh) refreshing = load({ keepDraft: true })
    }
    if (queuedRefusal) {
      // Önceki kuyruğun sonucu (REP-2): yoklama o kuyruğu izler — reddin ardından okunan satır kuyruktaysa taban o satır
      // (kuyruğun KENDİ sonucu), yoksa tıklamadan önceki satır
      const id = startSendPoll(pollBaselineForQueuedRefusal(before, null), extraCc)
      queuedWait.current = { pollId: id }
      const loaded = refreshing ? await refreshing : null
      const cur = sendPollRef.current
      if (cur && cur.id === id) setPoll({ ...cur, ...pollBaselineForQueuedRefusal(before, loaded?.report) })
    }
    if (queued) {
      // Kuyruğa alındı: yoklama gönderimden önceki satırla başlar; yanıttan hemen sonraki okuma bu denemenin kuyruğunu
      // gösteriyorsa taban o satır olur (5. tur — sonuç o kuyruğun kendi sonucu; eski satıra göre karar bayat olabilirdi)
      const id = startSendPoll({ baseline: before, own: false }, extraCc)
      const loaded = refreshing ? await refreshing : null
      const cur = sendPollRef.current
      if (cur && cur.id === id && !cur.own) {
        const next = pollBaselineAfterQueued(before, loaded?.report)
        if (next.own) setPoll({ ...cur, ...next })
      }
    }
    // Belirsiz sonuç: rapor yeniden okunur ve BEKLENİR — durum bilinene kadar "Gönder" kilitli
    if (unsure) await checkUnsureSend()
  }

  async function applyTemplate() {
    if (!(await ensureSaved())) return
    setBusy('refresh')
    try {
      // Kayıttan SONRAKİ önizleme ve sürüm: kaybolacak sayılar kaydedilen değerlere göre değişmiş olabilir
      let fresh
      try {
        fresh = await api.techErrors.report(reportId)
      } catch (e) {
        toast.error(e?.message || t('te.loadError'))
        return
      }
      if (!fresh?.success || !fresh.data?.report) {
        toast.error(fresh?.error || t('te.loadError'), { details: fresh?.errorInfo })
        return
      }
      const clean = isSavedJson(canonJson(draftRef.current))
      if (fresh.data.report.version !== baseRef.current.version && !clean) { setConflict(conflictOf(fresh.data.report)); return }
      // Temiz taslak: başkasının kaydı sorun değil — taze hâl alınır (sahte çakışma uyarısı yok)
      applyLoaded(fresh.data, true)
      // Taze okuma raporu onay sürecinde gösteriyorsa (bu düzenleyicide o parmak izi için açılmadıysa) uygulanmaz (B3)
      const freshFp = approvalLockFingerprint(fresh.data)
      if (freshFp != null && freshFp !== unlockedFpRef.current) { toast.info(t('te.lock.blockedAction')); return }
      const upd = fresh.data.template_update
      if (!upd?.differs) {
        toast.info(t('te.applyTemplateNone'))
        return
      }
      const loss = upd.lost_values || upd.lost_images
      // Girilmiş oranların yerini adetlerden hesaplanan değer alacaksa ayrıca söylenir (2026-10-16)
      const recalc = upd.recalculated > 0 ? ` ${t('te.applyTemplateRecalc', upd.recalculated)}` : ''
      // Yeni şablon "konuyu rapora alma" diyorsa müşteri etkisi olmayan (0 müşteriden çıkarılan dahil) konular PDF / e-postadan
      // düşer — sessiz kalmasın (inceleme 2026-10-18)
      const hidden = upd.hidden_topics > 0 ? ` ${t('te.applyTemplateHidden', upd.hidden_topics)}` : ''
      // Silinecek alanların / görsellerin ADLARI (2026-11-20, B4): sunucu listeleri gönderdiyse sayının altında kaydırılabilir
      // liste; eski sunucu göndermez → yalnız sayılar (bugünkü metin)
      const ok = await showConfirm({
        title: t('te.applyTemplateTitle'),
        message: (loss ? t('te.applyTemplateLoss', upd.lost_values || 0, upd.lost_images || 0) : t('te.applyTemplateBody')) + recalc + hidden,
        body: loss && hasLossLists(upd) ? <TemplateLossList upd={upd} /> : undefined,
        variant: loss ? 'danger' : 'warning',
        confirmText: t('te.applyTemplateConfirm'), cancelText: t('te.cancel'),
      })
      if (!ok) return
      // Onay sırasında yazılan değişiklik şablon uygulamasıyla kaybolmasın
      if (!isSavedJson(canonJson(draftRef.current))) { toast.error(t('te.fixUnsavedFirst')); return }
      const res = await api.techErrors.refreshTemplate(reportId, baseRef.current.version)
      if (res?.success) { toast.success(t('te.applyTemplateDone')); dropBackup(reportId); postImagesChanged(reportId, KIND_REPORT); await load() }
      else if (res?.code === 'CONCURRENT_MODIFICATION') {
        // Onay penceresi açıkken başkası kaydetti (A5 kuralı, inceleme 2026-12-25): kim / ne zaman bilinirse banner söyler —
        // rapor kısa süre sınırıyla yeniden okunur; taslağa ve tabana dokunulmaz, okunamazsa bilinmeyen çakışma
        let who = true
        try {
          const cur = await api.techErrors.report(reportId, { timeoutMs: CONFLICT_READ_TIMEOUT_MS })
          if (cur?.success && cur.data?.report) who = conflictOf(cur.data.report)
        } catch { /* bilinmeyen çakışma */ }
        setConflict(who)
      } else toast.error(res?.error || t('te.saveError'), { details: res?.errorInfo })
    } catch (e) {
      toast.error(e?.message || t('te.saveError'))
    } finally {
      setBusy(null)
    }
  }

  async function remove() {
    const ok = await showConfirm({
      title: t('te.deleteReportTitle'),
      message: t('te.deleteReportBody', periodLabel(report, t), channel?.name || ''),
      variant: 'danger', confirmText: t('te.deleteReportConfirm'), cancelText: t('te.cancel'),
    })
    if (!ok) return
    setBusy('delete')
    try {
      const res = await api.techErrors.deleteReport(reportId)
      if (res?.success) {
        skipFlush.current = true
        clearTimeout(backupTimer.current)
        dropBackup(reportId)
        postImagesChanged(reportId, KIND_REPORT)
        toast.success(t('te.reportDeleted'))
        onBack(channel?.id)
      } else {
        toast.error(res?.error || t('te.deleteError'), { details: res?.errorInfo })
        if (res?.code === 'REPORT_SENT_OR_SENDING') load({ keepDraft: true })
      }
    } catch (e) {
      toast.error(e?.message || t('te.deleteError'))
    } finally {
      setBusy(null)
    }
  }

  async function leave(next) {
    if (leaving.current) return
    leaving.current = true
    try {
      await leaveNow(next)
    } finally {
      leaving.current = false
    }
  }

  async function leaveNow(next) {
    // Süren (otomatik) kayıt önce biter; sonra GÜNCEL taslağa bakılır
    await settleSave()
    const notSaved = draftRef.current != null && !isSavedJson(canonJson(draftRef.current))
    // Alanda yazılı ama geçersiz ya da yarım (taslağa girmemiş) metin de kaybolmadan sorulur (inceleme 2026-10-14)
    if ((notSaved || hasAny(clientErrorsRef.current) || hasAny(pendingRef.current)) && !readOnly) {
      const ok = await showConfirm({ title: t('te.leaveTitle'), message: t('te.leaveBody'), variant: 'warning',
        confirmText: t('te.leaveConfirm'), cancelText: t('te.stay') })
      if (!ok) return
    }
    next()
  }

  function replaceDraft(values) {
    setDraft(values)
    setGen((g) => g + 1)
    setClientErrors({})
    setServerErrors({})
    setPendingMap({})
    setShowRequired(false)
  }

  const sections = useMemo(() => tpl?.sections || [], [tpl])
  // Anomali kartlarının dönemi SABİT nesne (kart memo'su her çizimde yeni nesneyle bozulmasın)
  const reportYear = report?.year
  const reportMonth = report?.month
  const issuePeriod = useMemo(() => (reportYear ? { year: reportYear, month: reportMonth, monthName: monthName(reportMonth, uiLang) } : null),
    [reportYear, reportMonth, uiLang])
  // Kaydı durduran anomali alanlarının ADLARI (durum satırı, inceleme 2026-10-18): "Kesinti ID (Kart Limiti: Hata Artışı)" —
  // boş zorunlu alan henüz alanın altında gösterilmese de otomatik kaydın onu kaydetmediği söylenir
  const draftIssues = draft?.issues
  const issueProblemNames = useMemo(() => {
    const out = []
    for (const k of Object.keys(issueChecks)) {
      const [, sid, iid, f] = k.split(':')
      const sec = (tpl?.sections || []).find((x) => x.id === sid)
      const list = draftIssues?.[sid] || []
      const idx = list.findIndex((i) => i?.id === iid)
      if (!sec || idx < 0) continue
      const name = f === 'outage_id' ? resolve(issueOptions(sec, tpl?.lang).outageIdLabel) : t(ISSUE_FIELD_LABEL[f] || 'te.iss.date')
      out.push(`${name} (${issueDisplayTitle(list[idx], sec.item_title) || t('te.iss.topicN', idx + 1)})`)
    }
    return out
  }, [issueChecks, tpl, draftIssues, resolve, t])
  const problemList = issueProblemNames.length > 3
    ? `${issueProblemNames.slice(0, 3).join(', ')} +${issueProblemNames.length - 3}` : issueProblemNames.join(', ')
  // Adı listede OLMAYAN başka hatalı / yarım alan da var mı (inceleme 2026-10-18): liste yalnız anomali denetimini adlandırır;
  // bir gösterge alanı da hatalıyken "diğer alanlar kaydedilir" eksik kalıyordu — durum satırı onları da söyler
  const otherInvalid = useMemo(() => {
    const named = new Set(Object.keys(issueChecks))
    const isOther = (m) => Object.entries(m || {}).some(([k, v]) => v && !named.has(k))
    return isOther(clientErrors) || isOther(pending)
  }, [issueChecks, clientErrors, pending])
  // Rapor toplamı ve yükleme ipucu yalnız ilk görsel bölümünde (varsayılan şablonda beş görsel bölümü var)
  const firstImagesId = sections.find((s) => s.kind === 'images')?.id
  // Kesinti cevabı konularla çelişiyor mu (2026-10-18): "Dönemde kesinti oldu mu?" Hayır + kesinti kaynaklı konu → alanın yanında
  // ve özet kartında bilgi bandı (kayıt engellenmez; rapor ikisini de yazıldığı gibi basar)
  // Yazma maliyeti (2026-11-17 performans): her tuş taslağı değiştirir. Yalnız DÜZENLENEN bölüm (ve bir öncekisi) güncel
  // taslakla anında çizilir; öteki bölümler ERTELENMİŞ taslakla (useDeferredValue) — React o çizimi böler, uzun görev
  // üretmez (canlı e2e: 390 px'te 10 tuşta 8 uzun görev vardı). Bölüm bileşenleri memo'lu; ertelenmiş değerler bu çizimde
  // değişmediği için anında çizimde atlanırlar. Denetimli metin girişleri düzenlenen bölümde olduğu için yazı geri sarılmaz.
  // Yeni yükleme (gen) ya da ilk çizim: ertelenmiş değer eski raporun / boş taslağın olabilir — o zaman güncel taslak
  const draftOfGen = useMemo(() => ({ draft, gen }), [draft, gen])
  const deferredOfGen = useDeferredValue(draftOfGen)
  const viewDraft = deferredOfGen.gen === gen && deferredOfGen.draft != null ? deferredOfGen.draft : draft
  const outageConflict = outageAnswerConflict(tpl, draft)
  const viewOutageConflict = useMemo(() => outageAnswerConflict(tpl, viewDraft), [tpl, viewDraft])
  // Ekrandan görsel alma: paylaşımın kendiliğinden kapandığını söyleyen TEK bildirim ilk görsel bölümünde; rapor yalnız anomali
  // konusu görseli taşıyorsa ilk görsel alan konu bölümünde (yoksa hiç söylenmezdi)
  const firstIssueImagesId = firstImagesId ? null
    : sections.find((s) => s.kind === 'issues' && issueOptions(s, tpl?.lang).allowImages)?.id
  // Otomatik oranlar (2026-10-16): taslağın adetlerinden CANLI hesap — yalnız gösterim (alan çıktısı, özet önizlemesi,
  // trendin bu ayı); taslağa yazılmaz, kaydedilen değeri sunucu hesaplar
  const prevFields = data?.previous?.fields || null
  // Raporun o aya özel hedefleri (4b) hedef karşılaştırmasını etkiler
  const draftTargets = draft?.targets
  // Anomali konularından toplam (2026-12-25): kesinti kaynaklı konuların teknik hata adetleri "kesinti kaynaklı teknik hata
  // adedi"ne canlı yazılır. Sonuç değerce kararlı tutulur — konu başlığı / açıklaması yazılırken hesap nesnesi değişmez
  const issueSumSig = useMemo(() => JSON.stringify(issueSumResult(tpl, draft?.issues)), [tpl, draft?.issues])
  const issueSum = useMemo(() => JSON.parse(issueSumSig), [issueSumSig])
  const calc = useMemo(() => calcResultsWithSum(tpl, draft?.fields, prevFields, draftTargets, issueSum),
    [tpl, draft?.fields, prevFields, draftTargets, issueSum])
  const shownFields = useMemo(() => applyCalc(tpl, draft?.fields, prevFields, calc, draftTargets),
    [tpl, draft?.fields, prevFields, calc, draftTargets])
  const shownValues = useMemo(() => (draft && shownFields !== draft.fields ? { ...draft, fields: shownFields } : draft),
    [draft, shownFields])
  const viewTargets = viewDraft?.targets
  const viewIssueSumSig = useMemo(() => JSON.stringify(issueSumResult(tpl, viewDraft?.issues)), [tpl, viewDraft?.issues])
  const viewIssueSum = useMemo(() => JSON.parse(viewIssueSumSig), [viewIssueSumSig])
  const viewCalc = useMemo(() => calcResultsWithSum(tpl, viewDraft?.fields, prevFields, viewTargets, viewIssueSum),
    [tpl, viewDraft?.fields, prevFields, viewTargets, viewIssueSum])
  const viewShownFields = useMemo(() => applyCalc(tpl, viewDraft?.fields, prevFields, viewCalc, viewTargets),
    [tpl, viewDraft?.fields, prevFields, viewCalc, viewTargets])
  const viewShownValues = useMemo(() => (viewDraft && viewShownFields !== viewDraft.fields ? { ...viewDraft, fields: viewShownFields } : viewDraft),
    [viewDraft, viewShownFields])
  // Bölüm memo'su için SABİT props: şablon alan listesi, gömülü bölümler, alan → çizilen bölüm eşlemesi
  const tplFields = useMemo(() => allFields(tpl), [tpl])
  const embeddedBySid = useMemo(() => {
    const m = new Map()
    for (const s of tpl?.sections || []) if (s.kind === 'summary') m.set(s.id, embeddedSections(tpl, s.id))
    return m
  }, [tpl])
  // Gömülü gösterge bölümünün alanları sunucu kartında (özet) çizilir: alan → çizen bölüm
  const blockOfField = useMemo(() => {
    const m = new Map()
    for (const s of tpl?.sections || []) {
      if (s.kind !== 'metrics') continue
      const block = hostOf(tpl, s)?.id || s.id
      for (const f of s.fields || []) m.set(f.id, block)
    }
    return m
  }, [tpl])
  blockOfFieldRef.current = blockOfField
  const fieldOnChange = useLatestCallback(setField)
  const targetOnChange = useLatestCallback(setTarget)
  const textOnChange = useLatestCallback(setText)
  const textOnClear = useLatestCallback(clearText)
  const cellOnChange = useLatestCallback(setCell)
  // B paketi: karşılaştırma açılış anında taslağı (canlı hesapla) okur; gözden geçirme işlemi raporu taslağı koruyarak yeniler
  const getCompareValues = useLatestCallback(() => shownValues)
  const reviewOnChanged = useLatestCallback(() => load({ keepDraft: true }))
  // Kanal notları kartının "Not yaz / Notu düzenle" bağlantısı: ayrılma kapısından geçer (kaydedilmemiş iş sorulur); kimliği
  // sabit — kart yazarken yeniden çizilmez
  const openChannelNotes = useLatestCallback(() => leave(() => onOpenNotes?.(data?.channel?.id)))

  // Katlanır bölümler (2026-10-16): açılanlar bu rapor için hatırlanır; hatalı alan sayısı yalnız hata KÜMESİ değişince
  // yeni Map olur (her tuşta değil — görsel bölümleri yazarken yeniden çizilmesin)
  // Hiçbir şey çizmeyen bölüm (grafiğe dökülecek alanı olmayan trend) "tümü açık" hesabına girmez
  const draftFields = draft?.fields
  // Özet kartına gömülü bölüm (2026-10-17) kendi kartı olmadığı için listede yok — özetin kartıyla açılır / kapanır
  const sectionIds = useMemo(() => sections
    .filter((s) => !hostOf(tpl, s))
    .filter((s) => s.kind !== 'trend'
      || trendRefs(tpl, s).some((r) => r.status === 'ok' && !fieldExempt(r.field, draftFields)))
    .map((s) => s.id), [sections, tpl, draftFields])
  const openState = useSectionOpenState(sectionOpenKey('r', reportId), sectionIds, SECTION_OPEN_OPTS)
  // Birden çok bölüm açılmak istendiğinde (hatalar, geçen aydan getir) tek açık kuralı LİSTEDEKİ İLKİNİ açar — liste
  // ekran sırasına dizilir ki ilk hatalı / ilk etkilenen bölüm açılsın
  const sectionIdsRef = useRef(sectionIds)
  sectionIdsRef.current = sectionIds
  const openStateRef = useRef(openState.state)
  openStateRef.current = openState.state
  const inSectionOrder = useCallback((list) => {
    const order = new Map(sectionIdsRef.current.map((id, i) => [id, i]))
    return [...list].sort((a, b) => (order.get(a) ?? Infinity) - (order.get(b) ?? Infinity))
  }, [])
  // Açık bölüm (tek açık kural — gösterimdeki durum) ve "Tümünü kapat": odak az önce açık olan bölümün başlık düğmesine
  // gider (düğme bu çizimde kalkar — odak gövdeye düşmesin)
  const openSectionId = sectionIds.find((id) => isSectionOpen(openState.state, id)) ?? null
  const { setAll: setAllSections } = openState
  const closeAllSections = useCallback(() => {
    const open = sectionIdsRef.current.find((id) => isSectionOpen(openStateRef.current, id))
    const card = open
      ? [...(globalThis.document?.querySelectorAll?.('[data-section][data-open]') || [])].find((el) => el.getAttribute('data-section') === open)
      : null
    card?.querySelector?.('[data-slot="te-section-toggle"]')?.focus?.()
    setAllSections(false)
  }, [setAllSections])
  const countsKey = useMemo(() => [...errorCountsBySection(countedErrors, (k) => reportErrorSection(k, tpl))]
    .map(([id, n]) => `${id}:${n}`).join('|'), [countedErrors, tpl])
  const invalidCounts = useMemo(() => new Map(countsKey ? countsKey.split('|').map((p) => {
    const i = p.lastIndexOf(':')
    return [p.slice(0, i), Number(p.slice(i + 1))]
  }) : []), [countsKey])
  // Hazırlık rehberi (2026-11-20, B1): boş rakamlar, boş görsel yuvaları, konuların boş zorunlu cevapları, özete girmeyen
  // cümleler, birim / toplam soruları (B2), kesinti çelişkisi, alıcı / onay önkoşulları. Her çizimde hesaplanır (ucuz);
  // bölüm rozetlerinin Map'i yalnız SAYILAR değişince yenilenir (bölüm bileşenleri memo — her tuşta yeniden çizilmesin)
  const approverCount = Array.isArray(approvalDetail?.approvers) && approvalDetail.approvers.length > 0
    ? approvalDetail.approvers.length
    : (approvalDetail?.approver_count ?? (Array.isArray(approvalDetail?.approvers) ? 0 : null))
  // Alıcı denetimi yalnız gönderebilen için (paylaşımla düzenleyen gönderemez — takım adresi onun işi değil)
  const recipientsReady = canSend && !noEdit
    ? { approvalRequired, approverCount, teamEmailCount: data?.team_email_count, teamEmailSet: data?.team_email_set }
    : null
  const readiness = useMemo(() => (data && draft ? reportReadiness({
    template: tpl, values: draft, fields: shownFields, calc, previousFields: prevFields, images,
    issueChecks, recipients: recipientsReady,
  }) : null),
  // eslint-disable-next-line react-hooks/exhaustive-deps -- alıcı nesnesi her çizimde yeni; içeriği (ilkel değerler) izlenir
  [data, draft, tpl, shownFields, calc, prevFields, images, issueChecks,
    recipientsReady?.approvalRequired, recipientsReady?.approverCount, recipientsReady?.teamEmailCount, recipientsReady?.teamEmailSet])
  const readinessRef = useRef(readiness)
  readinessRef.current = readiness
  // Doluluk (A paketi): dolu / toplam — görsel listesi okunamadıysa bilinmez (yüzde yok, asla yeşil değil)
  const progress = useMemo(() => (data && draft ? reportProgress({ template: tpl, values: draft, calc, images }) : null),
    [data, draft, tpl, calc, images])
  const pView = progressView(progress, readiness)
  const navCount = useMemo(() => emptyNavItems(readiness).length, [readiness])
  const readyKey = readinessKey(readiness?.bySection, readiness?.checkBySection)
  const readyCounts = useMemo(() => readinessCounts(readyKey), [readyKey])
  // Başlık bandının numarası (2026-12-25): kartların ekrandaki sırası — gömülü bölüm ve hiçbir şey çizmeyen trend listede
  // yok, numarası da yok. Yalnız bölüm listesi değişince yeni Map (her tuşta değil)
  const sectionNoKey = JSON.stringify(sectionIds)
  const sectionNumbers = useMemo(() => new Map(JSON.parse(sectionNoKey).map((id, i) => [id, i + 1])), [sectionNoKey])
  const sectionCtx = useSectionOpenValue(openState, invalidCounts, readyCounts, sectionNumbers)
  // Hata YENİ gelen bölüm kendiliğinden açılır (sunucunun alan hatası, kapalı bölümdeki bağlı alan). Tek açık kural:
  // yalnız HİÇBİR bölüm açık değilken ekran sırasındaki ilk yeni hatalı bölüm açılır; bir bölüm açıkken (kullanıcı orada
  // yazıyor ya da okuyor — otomatik kaydın alan hatası da gelebilir) o bölüm elinden alınmaz, yeni hata kapalı başlıkta
  // "geçersiz" rozetiyle görünür. Kaydet / PDF / gönder reddinde `revealErrors` açık bölümü yine değiştirir (kullanıcı istedi)
  const errSections = useRef(new Set())
  const { openMany } = openState
  useEffect(() => {
    const now = new Set(invalidCounts.keys())
    const fresh = [...now].filter((id) => !errSections.current.has(id))
    errSections.current = now
    if (!fresh.length) return
    if (sectionIdsRef.current.some((id) => isSectionOpen(openStateRef.current, id))) return
    openMany(inSectionOrder(fresh))
  }, [invalidCounts, openMany, inSectionOrder])

  // Katlanır anomali konuları (2026-10-18, kullanıcı isteği): bölümlerinkiyle aynı yapı, AYRI kayıt (`sm.te.open.ri.<rapor>`,
  // kimlik `<bölüm>:<konu>`) — bölüm "Tümünü aç"ı konulara dokunmaz. Var olan konular kapalı başlar; yeni konu açık gelir
  // (ReportIssues). Kimlik listesi yalnız konu kümesi değişince yeni dizi ("hepsi açık"tan kapatmada geri kalanlar)
  const topicKeysJoined = useMemo(() => {
    const out = []
    for (const s of sections) if (s.kind === 'issues') for (const i of draftIssues?.[s.id] || []) if (i?.id) out.push(topicOpenId(s.id, i.id))
    return out.join('|')
  }, [sections, draftIssues])
  const topicKeys = useMemo(() => (topicKeysJoined ? topicKeysJoined.split('|') : []), [topicKeysJoined])
  // KAYITLI raporun konuları (inceleme 2026-10-19): arınma taslak ∪ kayıtlı rapor kümesine karşı yapılır — daha az konulu bir
  // yedek taslak gösterilirken yapılan yazım kayıtlı konuların açık kaydını silmez (Vazgeç'ten sonra kapalı görünüyorlardı)
  const savedTopicKeys = useMemo(() => savedTopicOpenIds(base.json, sections), [base.json, sections])
  const topicOpenOpts = useMemo(() => ({ ...TOPIC_OPEN_OPTS, keep: savedTopicKeys }), [savedTopicKeys])
  // Raporda artık olmayan konular her yazımda düşer, tavan = bir raporun en çok konusu (inceleme 2026-10-19 — TOPIC_OPEN_OPTS)
  const topicOpen = useSectionOpenState(sectionOpenKey('ri', reportId), topicKeys, topicOpenOpts)
  // Konu başına hatalı alan sayısı + hatalı anahtarlar: yalnız hata KÜMESİ değişince yeni nesne (her tuşta değil — kart memo'su)
  const topicErrKey = useMemo(() => Object.entries(countedErrors)
    .filter(([, v]) => v).map(([k]) => [k, reportErrorTopic(k, draftIssues)]).filter(([, tk]) => tk)
    .map(([k, tk]) => `${tk}\u0001${k}`).sort().join('\u0002'), [countedErrors, draftIssues])
  const topicErrors = useMemo(() => {
    const counts = new Map()
    const keys = new Map()
    for (const p of topicErrKey ? topicErrKey.split('\u0002') : []) {
      const [tk, k] = p.split('\u0001')
      counts.set(tk, (counts.get(tk) || 0) + 1)
      keys.set(k, tk)
    }
    return { counts, keys }
  }, [topicErrKey])
  const topicCtx = useSectionOpenValue(topicOpen, topicErrors.counts)
  // Tek açık konu (2026-12-25): bir bölümde birden çok konu açılmak istendiğinde (hatalı konular) EKRAN sırasındaki ilki açılır
  const topicKeysRef = useRef(topicKeys)
  topicKeysRef.current = topicKeys
  const inScreenOrder = useCallback((list) => {
    const at = new Map(topicKeysRef.current.map((k, i) => [k, i]))
    return [...list].sort((a, b) => (at.get(a) ?? Infinity) - (at.get(b) ?? Infinity))
  }, [])
  // Hata kümesine YENİ anahtar eklenen konu kendiliğinden açılır (sunucunun alan hatası, kaydın reddettiği alan) — kullanıcının
  // kapattığı, hatası zaten görünen konu her çizimde yeniden açılmaz. Tek açık kuralı: bölümün öteki konusu kapanır; ancak
  // kullanıcı o anda aynı bölümün BAŞKA (açık) konusunda yazıyorsa o bölümde hiçbir şey açılmaz (yazdığı konu elinden
  // alınmasın) — hatalı konu kapalı başlığında kırmızı rozetle görünür
  const errTopicKeys = useRef(new Set())
  const openTopicsMany = topicOpen.openMany
  useEffect(() => {
    const fresh = new Set()
    for (const [k, tk] of topicErrors.keys) if (!errTopicKeys.current.has(k)) fresh.add(tk)
    errTopicKeys.current = new Set(topicErrors.keys.keys())
    if (!fresh.size) return
    const active = globalThis.document?.activeElement
    const typingIn = active?.closest?.('[data-slot="te-issue"]')
    const typingSid = typingIn?.closest?.('[data-slot="te-issues"]')?.getAttribute('data-section')
    const typingTk = typingIn && typingSid ? topicOpenId(typingSid, typingIn.getAttribute('data-issue')) : null
    const list = inScreenOrder(fresh).filter((tk) => !typingTk || tk === typingTk || topicSectionOf(tk) !== typingSid)
    if (list.length) openTopicsMany(list)
  }, [topicErrors, openTopicsMany, inScreenOrder])
  /**
   * Kaydı / PDF'i durduran hatalı alanların bölümlerini ve KONULARINI açar (kullanıcı kapatmış olabilir); zorunlu anomali
   * alanları da görünür.
   */
  function revealErrors() {
    setShowRequired(true)
    const ids = new Set(invalidCounts.keys())
    const topicIds = new Set(topicErrors.counts.keys())
    for (const k of Object.keys(issueChecksRef.current)) {
      const sid = reportErrorSection(k, tpl)
      if (sid) ids.add(sid)
      const tk = reportErrorTopic(k, draftRef.current?.issues)
      if (tk) topicIds.add(tk)
    }
    // Tek açık bölüm: ekran sırasındaki ilk hatalı bölüm açılır, ötekiler kapalı başlıkta "geçersiz" rozetiyle kalır
    if (ids.size) openMany(inSectionOrder(ids))
    // Tek açık konu: her bölümün EKRAN sırasındaki ilk hatalı konusu açılır; öteki hatalı konular kapalı başlıkta kırmızı rozetle
    if (topicIds.size) openTopicsMany(inScreenOrder(topicIds))
  }

  // Konu görseli yüklemeden önce (2026-10-18): konu sunucuda kayıtlı değilse rapor kaydedilir — kaydedilmemiş konunun görseli
  // sunucuda sahipsiz kalırdı (sunucu da reddeder). Geri çağrı SABİT (kartlar yazarken yeniden kurulmasın). Sonuç `{ ok, reason }`
  // (inceleme 2026-10-18): ESKİ sürümlü yedek geri yüklendiyse (autoHold) kayıt YAPILMAZ — sessizce başkasının daha yeni kaydını
  // ezerdi ve autoHold'u kaldırırdı ('held'); çakışma varsa da yapılmaz ('conflict'); geçersiz alan 'invalid'; kayıt başarısızsa
  // sunucunun / ağın nedeni
  const conflictRef = useRef(conflict)
  conflictRef.current = conflict
  const autoHoldRef = useRef(autoHold)
  autoHoldRef.current = autoHold
  const beforeIssueUploadRef = useRef(null)
  beforeIssueUploadRef.current = async (sid, iid) => {
    if (readOnly) return { ok: false, reason: 'server' }
    await settleSave()
    const inBase = () => {
      try { return (JSON.parse(baseRef.current.json || '{}').issues?.[sid] || []).some((i) => i?.id === iid) } catch { return false }
    }
    if (inBase()) return { ok: true }
    if (conflictRef.current) return { ok: false, reason: 'conflict' }
    if (autoHoldRef.current) return { ok: false, reason: 'held' }
    if (blockingNow()) { revealErrors(); return { ok: false, reason: 'invalid' } }
    const ok = await save({ quiet: true })
    if (ok && inBase()) return { ok: true }
    return { ok: false, reason: lastSaveFailure.current || 'server' }
  }
  const beforeIssueUpload = useCallback(async (sid, iid) => (await beforeIssueUploadRef.current?.(sid, iid)) ?? { ok: false, reason: 'server' }, [])

  // ── Olay kaydından konu (2026-11-20, CANLI bağ) ─────────────────────────────────────────────────────────────────────────
  // Sunucuya yazan her bağ işlemi (içe alma, güncelleme, iğne kaldırma) önce kaydedilmemiş taslağı kaydeder — konu görseli
  // yüklemesinin engelleriyle aynı: çakışma, eski sürümlü yedek, geçersiz / yarım alan; kayıt başarısızsa nedeni. Yanıt (rapor
  // ayrıntısının şekli) bir YENİDEN YÜKLEME gibi uygulanır (taban + taslak + görseller + bağlar).
  const prepareWriteRef = useRef(null)
  prepareWriteRef.current = async () => {
    if (readOnly) return { ok: false, reason: 'server' }
    await settleSave()
    if (conflictRef.current) return { ok: false, reason: 'conflict' }
    if (isSavedJson(canonJson(draftRef.current)) && !hasAny(pendingRef.current) && !blockingNow()) return { ok: true }
    if (autoHoldRef.current) return { ok: false, reason: 'held' }
    if (blockingNow() || hasAny(pendingRef.current)) { revealErrors(); return { ok: false, reason: 'invalid' } }
    // Kayıttan ÖNCEKİ taslak: `draftRef` çizimde güncellenir — kayıt sunucunun düzelttiği metni (sondaki boşluk) yazdıysa
    // ham taslak tabana eşit değildir ama kaydedilmiştir (inceleme 2026-11-20: eskiden "Rapor kaydedilemedi" deniyordu)
    const before = canonJson(draftRef.current)
    const ok = await save({ quiet: true })
    if (ok) {
      const now = canonJson(draftRef.current)
      if (isSavedJson(now)) return { ok: true }
      if (now === before) {
        // Gönderilen taslak bu; sunucu düzeltip kaydetti — otomatik kayıttaki gibi "kabul edildi" işaretlenir ki yanıtın
        // uygulanması taslağı temiz saysın
        accepted.current = { sent: before, base: baseRef.current.json }
        return { ok: true }
      }
    }
    return { ok: false, reason: lastSaveFailure.current || 'server' }
  }
  const blockToast = (reason) => toast.error(t(INC_BLOCK_KEYS[reason] || INC_BLOCK_KEYS.server))

  /** Sunucunun döndürdüğü rapor ayrıntısını yeniden yükleme gibi uygular (taslak temizdi — önce kaydedildi). */
  function applyServerDetail(resData) {
    seq.current++
    loadInFlight.current = false
    statusGen.current++
    // Önce uygulanır, SONRA kabul işareti silinir (inceleme 2026-11-20): otomatik kayıttan sonra sunucu sondaki boşluğu
    // kırptıysa taslak yalnız `accepted` sayesinde temizdir — önce silinseydi yanıt çakışma sayılıp UYGULANMAZDI (konular
    // görünmez, otomatik kayıt dururdu) ama başarı iletisi çıkardı. Bağ okumasının sırası applyLoaded'da ilerletilir.
    applyLoaded(resData, true)
    accepted.current = null
    autoBlocked.current = null
    setState((s) => (s.loading || s.error ? { loading: false, error: null, status: null } : s))
    setPreviewRev(bumpMailPreviewContent(reportId))
    postImagesChanged(reportId, KIND_REPORT)
  }

  /** Kayıttan sonra yalnız bağları yeniden okur (iğneler kayıtta sunucuda belirlenir); taslağa / tabana dokunmaz. */
  async function refreshLinksOnly() {
    const my = ++linksSeq.current
    let res
    try {
      res = await api.techErrors.report(reportId)
    } catch {
      res = null
    }
    if (my !== linksSeq.current || !res?.success || !res.data) return
    if (!Object.prototype.hasOwnProperty.call(res.data, 'incident_links') && res.data.incident_links_error !== true) return
    setData((d) => (d ? { ...d, incident_links: res.data.incident_links ?? null, incident_links_error: res.data.incident_links_error === true } : d))
  }

  // ── Aylık tekrarı azaltma (2026-11-20, C paketi) ────────────────────────────────────────────────────────────────────
  // Geçen ayın raporu: tam önceki ay (`previous`), yoksa en yakın önceki (`neighbors.prev`). "Geçen aydan getir" (C1) ve
  // yuvaların "Geçen ay" görünümü (C3) AYNI, tembel, süre sınırlı okumayı paylaşır (bu düzenleyici yaşadıkça; başarısızı bırakılır)
  const carryInfo = carrySource(data)
  const { state: carryState, id: carryId, year: carryYear, month: carryMonth, exact: carryExact } = carryInfo
  const prevImages = useMemo(() => (carryState === 'ok' && carryId != null
    ? { ...createPrevReportLoader(carryId, (id) => api.techErrors.report(id, { timeoutMs: PREV_READ_TIMEOUT_MS })),
      year: carryYear, month: carryMonth, exact: carryExact }
    : null), [carryState, carryId, carryYear, carryMonth, carryExact])
  const [carryOpen, setCarryOpen] = useState(false)
  // Açık pencere, rapor salt okunur olunca (onay kilidi yeniden uygulandı) ya da kaynak kaybolunca kapanır — kilit kalkınca
  // sormadan yeniden belirmesin (inceleme 2026-11-20). Çizim sırasında ayarlanır (etkide değil — React 19 kuralı)
  if (carryOpen && (readOnly || !prevImages)) setCarryOpen(false)
  const carryPeriod = periodLabel({ year: carryYear, month: carryMonth }, t) || t('te.prev.unknownPeriod')
  const getDraft = useCallback(() => draftRef.current, [])
  // Neden kapalı: salt okunur / onay kilidi (düğme hiç çizilmez), önceki rapor yok / bilinmiyor, çakışma ya da bekletilen yedek
  // gösterilirken (yedeğin üzerine sessizce yazılmasın), bir işlem sürerken
  const carryBlock = carryState === 'unknown' ? 'unknown' : carryState === 'none' ? 'none'
    : conflict ? 'conflict' : (backup || autoHold) ? 'held' : busy != null ? 'busy' : null
  const openSection = useCallback((sid) => { if (sid) openMany([sid]) }, [openMany])
  /** Pencerenin seçtiklerini TASLAĞA yazar (boşluk yeniden denetlenir); etkilenen bölümler ve yeni konular açılır. */
  const applyCarry = useLatestCallback((picks, plan) => {
    const cur = draftRef.current
    if (!cur || readOnlyRef.current) { setCarryOpen(false); return }
    // Yeni konu kimlikleri taslağa yazmadan ÖNCE bir kez (işlevsel güncelleme iki kez çağrılsa da aynı kimlikler)
    const ids = carryTopicIds(cur, plan, picks.topics)
    const opts = { template: tpl, ids, year: report?.year, month: report?.month, channelName: channel?.name }
    const pre = applyCarryOver(cur, plan, picks, opts)
    if (pre.values !== cur) {
      const sids = new Set()
      for (const x of plan.texts) if (picks.texts.has(x.id)) sids.add(x.id)
      for (const x of plan.fields) if (picks.fields.has(x.id)) { const b = blockOfFieldRef.current.get(x.id); if (b) sids.add(b) }
      for (const a of pre.added) sids.add(a.sectionId)
      // Etkilenen bölümler anında güncel taslakla çizilsin (ötekiler ertelenmiş taslakla — yazma maliyeti kuralı)
      for (const sid of sids) markHot(sid)
      setDraft((d) => applyCarryOver(d, plan, picks, opts).values)
      // Tek açık bölüm: yeni konu eklendiyse odağın gideceği bölüm, yoksa ekran sırasındaki ilk etkilenen bölüm açılır
      const order = inSectionOrder(sids)
      const first = pre.added.length ? pre.added[0].sectionId : order[0]
      openMany([first, ...order.filter((sid) => sid !== first)])
      if (pre.added.length) {
        openTopicsMany(pre.added.map((a) => topicOpenId(a.sectionId, a.issueId)))
        setFocusAfter({ sid: pre.added[0].sectionId, iid: pre.added[0].issueId, tries: 0 })
      }
    }
    setCarryOpen(false)
    const c = pre.counts
    const filled = c.texts + c.fields
    if (!filled && !c.topics) {
      toast.info(t(c.stale ? 'te.carry.doneStale' : 'te.carry.doneNothing'), 8000)
      return
    }
    const parts = [t('te.carry.done', carryPeriod, t(filled === 1 ? 'te.carry.doneTexts.one' : 'te.carry.doneTexts', filled),
      t(c.topics === 1 ? 'te.carry.doneTopics.one' : 'te.carry.doneTopics', c.topics))]
    if (c.notFit) parts.push(t(c.notFit === 1 ? 'te.carry.doneNotFit.one' : 'te.carry.doneNotFit', c.notFit))
    if (c.stale) parts.push(t(c.stale === 1 ? 'te.carry.doneStaleSome.one' : 'te.carry.doneStaleSome', c.stale))
    toast.success(parts.join(' '), 10000)
  })

  const issueSectionsForImport = useMemo(() => sectionsOfIssues(tpl, resolve), [tpl, resolve])
  const openImport = useLatestCallback(async (sid) => {
    // Düğme işlem sürerken zaten kapalı (IncidentOpContext); bu, eşzamanlı ikinci tıklamaya karşı ek kilit
    if (busy != null || importFor != null || syncingRef.current) return
    const prep = await prepareWriteRef.current()
    if (!prep.ok) { blockToast(prep.reason); return }
    setImportFor(sid)
  })

  /**
   * Olay arada bu rapora başka yerde alındı (409 INCIDENT_ALREADY_IMPORTED): raporun sürümü ilerledi — taslak temizdi (önce
   * kaydedildi), en son hâl okunur; pencere açık kalır ve bağ listesi (bu raporda olanlar) güncellenir.
   */
  const reloadAfterImportRace = useLatestCallback(() => { load({ keepDraft: true }) })

  /** İçe alma (pencerenin onayı): önce kayıt, sonra yazma; sonuç pencereye `{ ok, closed?, kind?, message?, incidentId? }`. */
  async function runImport(body) {
    const prep = await prepareWriteRef.current()
    if (!prep.ok) return { ok: false, kind: 'blocked', message: t(INC_BLOCK_KEYS[prep.reason] || INC_BLOCK_KEYS.server) }
    setBusy('incident')
    let res
    try {
      res = await api.techErrors.importIncidents(reportId, { version: baseRef.current.version, ...body })
    } catch {
      res = null
    } finally {
      setBusy(null)
    }
    if (res?.success && res.data?.report) {
      applyServerDetail(res.data)
      const sid = body.section_id
      const imported = Array.isArray(res.data.imported) ? res.data.imported : []
      const ids = imported.map((x) => x?.issue_id).filter((x) => typeof x === 'string' && x)
      const notes = imported.reduce((a, x) => a + (Array.isArray(x?.notes) ? x.notes.length : 0), 0)
      if (ids.length) {
        openMany([sid])
        openTopicsMany(ids.map((iid) => topicOpenId(sid, iid)))
        setFocusAfter({ sid, iid: ids[0], tries: 0 })
      }
      const n = ids.length || body.incident_ids.length
      toast.success(`${t(n === 1 ? 'te.inc.done.one' : 'te.inc.done', n)}${notes ? ` ${t('te.inc.doneNotes')}` : ''}`)
      setImportFor(null)
      return { ok: true }
    }
    const f = importFailure(res)
    if (f.kind === 'conflict' || f.kind === 'unsure') {
      // Taslak temizdi: en son hâl yüklenir (içe alma sunucuda tamamlandıysa yeni konular görünür) — körlemesine yeniden denenmez
      setImportFor(null)
      if (f.kind === 'conflict') toast.error(t('te.inc.err.conflict'))
      else toast.info(t('te.inc.importUnsure'), 10000)
      load({ keepDraft: true })
      return { ok: false, closed: true }
    }
    // Her sunucu kodu kendi cümlesiyle (ham kod yok); türün cümlesi yoksa sunucunun (dilli) metni, o da yoksa genel metin
    const msg = failureMessage(f)
    const message = msg ? t(msg.key, ...msg.params) : (res?.error || t('te.inc.importFailed'))
    return { ok: false, kind: f.kind, incidentId: f.incidentId ?? null, message, back: IMPORT_BACK_KINDS.has(f.kind),
      retryAfter: f.retryAfter ?? null }
  }

  /** Bağı güncelle (`unpin` = [] — yalnız eşitle; [grup] — o alanı olaydaki değere döndür; 'all' — hepsini). */
  async function refreshLink(sid, iid, unpin) {
    const key = linkKey(sid, iid)
    const lk = linkIndexRef.current.byTopic.get(key)
    if (!lk || busy != null || syncingRef.current) return
    if (lk.state === 'frozen_stale' || reportFrozen(report)) {
      // Dondurulmuş rapor kendiliğinden değişmez; elle güncelleme raporu "değişti" yapar / onayı eskitir — sorulur
      const ok = await showConfirm({ title: t('te.inc.updateFrozenTitle'), message: t('te.inc.updateFrozenBody'), variant: 'warning',
        confirmText: t('te.inc.updateFrozenConfirm'), cancelText: t('te.cancel') })
      if (!ok) return
    }
    const prep = await prepareWriteRef.current()
    if (!prep.ok) { blockToast(prep.reason); return }
    setLinkOp({ key, kind: Array.isArray(unpin) && unpin.length === 0 ? 'refresh' : 'unpin' })
    setBusy('incident')
    let res
    try {
      res = await api.techErrors.refreshIncidentLink(reportId, sid, iid, { version: baseRef.current.version, unpin })
    } catch {
      res = null
    } finally {
      setLinkOp(null)
      setBusy(null)
    }
    if (res?.success && res.data?.report) {
      applyServerDetail(res.data)
      toast.success(t(unpin === 'all' || (Array.isArray(unpin) && unpin.length) ? 'te.inc.unpinned' : 'te.inc.updated'))
      return
    }
    const f = importFailure(res)
    if (f.kind === 'conflict') { toast.error(t('te.inc.err.conflict')); load({ keepDraft: true }); return }
    if (f.kind === 'unsure') { toast.info(t('te.inc.updateUnsure'), 10000); load({ keepDraft: true }); return }
    // Bağ ya da olay artık yok (404 kodlu): bağlar yeniden okunur — çubuk gerçek durumu ("silindi" / "erişim yok") gösterir
    if (f.kind === 'link_gone') { toast.error(t('te.inc.err.linkGone')); refreshLinksOnly(); return }
    if (f.kind === 'incident_gone') { toast.error(t('te.inc.err.incidentGoneRefresh')); refreshLinksOnly(); return }
    const msg = failureMessage(f)
    toast.error(msg ? t(msg.key, ...msg.params) : (res?.error || t('te.inc.updateFailed')), { details: res?.errorInfo })
  }

  /** Bağı kopar: konu sıradan konu olarak kalır (içerik değişmez → kayıt gerekmez). */
  async function unlinkTopic(sid, iid) {
    const key = linkKey(sid, iid)
    const lk = linkIndexRef.current.byTopic.get(key)
    if (!lk || busy != null || syncingRef.current) return
    const name = lk.title || (lk.incidentId != null ? `#${lk.incidentId}` : '')
    const ok = await showConfirm({ title: t('te.inc.unlinkTitle'), message: t('te.inc.unlinkBody', name), variant: 'warning',
      confirmText: t('te.inc.unlinkConfirm'), cancelText: t('te.cancel') })
    if (!ok) return
    // İçe alma / güncelleme ile ASLA paralel değil: düzenleyicinin işlem kilidi alınır, her durumda bırakılır
    setLinkOp({ key, kind: 'unlink' })
    setBusy('incident')
    let res
    try {
      res = await api.techErrors.unlinkIncident(reportId, sid, iid)
    } catch {
      res = null
    } finally {
      setLinkOp(null)
      setBusy(null)
    }
    if (res?.success) {
      linksSeq.current++
      const next = res.data?.incident_links
      setData((d) => (d ? { ...d, incident_links: Array.isArray(next) ? next
        : (Array.isArray(d.incident_links) ? d.incident_links.filter((x) => !(x?.section_id === sid && x?.issue_id === iid)) : d.incident_links) } : d))
      toast.success(t('te.inc.unlinked'))
      return
    }
    const f = importFailure(res)
    if (f.kind === 'unsure') { toast.info(t('te.inc.unlinkUnsure'), 10000); refreshLinksOnly(); return }
    // Bağ zaten yok (başka pencerede koparılmış / konu silinmiş): bağlar yeniden okunur
    if (f.kind === 'link_gone') { toast.info(t('te.inc.err.linkGone')); refreshLinksOnly(); return }
    const msg = failureMessage(f)
    toast.error(msg ? t(msg.key, ...msg.params) : (res?.error || t('te.inc.unlinkFailed')), { details: res?.errorInfo })
  }

  // Kartların tek, SABİT geri çağrısı (kart memo'su bozulmasın)
  const onIncidentLink = useLatestCallback((action, sid, iid, arg) => {
    const lk = linkIndexRef.current.byTopic.get(linkKey(sid, iid))
    if (action === 'open') {
      if (lk?.incidentId != null) leave(() => navigateTo('incident-history', incidentParams(lk.incidentId)))
      return
    }
    if (action === 'unlink') { unlinkTopic(sid, iid); return }
    if (action === 'refresh') { refreshLink(sid, iid, []); return }
    if (action === 'unpin' && typeof arg === 'string') { refreshLink(sid, iid, [arg]); return }
    if (action === 'unpinAll') refreshLink(sid, iid, 'all')
  })

  // Açılışta bayat bağ varsa TEK eşitleme (yükleme başına bir kez; döngü yok). Yanıt yalnız taslak hâlâ temizse uygulanır;
  // değilse çip "olay değişti" + "Güncelle" kalır (kullanıcının sonraki kaydı 409 / çakışma uyarısı alır)
  useEffect(() => {
    if (catchUpDone.current || !hasData || readOnly || !hasStaleLink(linkIndex)) return
    if (dirty || conflict || autoHold || busy != null || state.loading) return
    catchUpDone.current = true
    const loadSeq = seq.current
    setSyncingLinks(true)
    syncingRef.current = true
    ;(async () => {
      let res
      try {
        res = await api.techErrors.syncIncidentLinks(reportId)
      } catch {
        res = null
      } finally {
        syncingRef.current = false
        setSyncingLinks(false)
      }
      if (!res?.success || !res.data?.report || loadSeq !== seq.current) return
      await settleSave()
      // Arada yükleme / yazma oldu: bu yanıt eski — atılır
      if (loadSeq !== seq.current) return
      if (!isSavedJson(canonJson(draftRef.current))) {
        // Kullanıcı bu arada yazdı: sunucu ZATEN yazdı (sürüm ilerledi). Yanıt taslağın yerine geçmez ama çakışma HEMEN
        // söylenir (taslak korunur) — eskiden sonraki otomatik kayıt yanıltıcı bir 409 alıyordu (inceleme 2026-11-20)
        applyLoaded(res.data, true)
        return
      }
      if (hasAny(pendingRef.current)) {
        // Taslak temiz ama yarım yazılmış giriş var: yanıt uygulanırsa giriş yeniden kurulur ve yazılan kaybolurdu —
        // yalnız çakışma söylenir ("En son hâli yükle" taslağı yedekler)
        setConflict(true)
        return
      }
      applyServerDetail(res.data)
    })()
  // eslint-disable-next-line react-hooks/exhaustive-deps -- yalnız koşullar değişince denenir; çağrı bir kez (catchUpDone)
  }, [hasData, readOnly, linkIndex, dirty, conflict, autoHold, busy, state.loading])

  // İçe alınan ilk konunun "Konu" alanına odak: konu açılıp çizilene dek kısa denemeler (en çok 5 × 50 ms)
  useEffect(() => {
    if (!focusAfter) return undefined
    const el = globalThis.document?.getElementById(`te-iss-${focusAfter.sid}-${focusAfter.iid}-topic`)
    if (el && !el.closest('[hidden]')) {
      setFocusAfter(null)
      el.focus?.({ preventScroll: false })
      try { el.scrollIntoView?.({ block: 'center' }) } catch { /* jsdom */ }
      return undefined
    }
    if (focusAfter.tries >= 5) { setFocusAfter(null); return undefined }
    const h = setTimeout(() => setFocusAfter((f) => (f ? { ...f, tries: f.tries + 1 } : f)), 50)
    return () => clearTimeout(h)
  }, [focusAfter, gen])

  // Hazırlık panelinin "Git"i (B1): panel kapanır (odak çipe DÖNMEZ — alana gidilir), bölüm (ve konu) açılır, hedef çizilince
  // odaklanılır: en çok 10 × 50 ms; bulunamazsa yalnız kaydırılır. Zorunlu konu cevabı gösterilir (alanın altında hata)
  const readyGoing = useRef(false)
  const goToReady = useLatestCallback((item) => {
    const target = readinessTarget(item)
    if (!target) return
    readyGoing.current = readyOpen
    setReadyOpen(false)
    if (target.sectionId) openMany([target.sectionId])
    if (target.topic) openTopicsMany([topicOpenId(target.topic[0], target.topic[1])])
    if (item.kind === 'topic') setShowRequired(true)
    setGoTarget({ selector: target.selector, tries: 0, fromSheet: readyOpen })
  })
  // Sıradaki boş alan (A paketi): hazırlık modelinin boş maddelerinde sırayla gezer, sonda başa döner — "Git" ile aynı yol
  const goNextEmpty = useNextEmpty({ readinessRef, onGo: goToReady })
  // Alan arama (A paketi): bölüm / alan / görsel yuvası / konu — yalnız ekranda kartı olan bölümler; seçilen hedefe "Git" yolu
  const getSearchEntries = useLatestCallback(() => {
    const shown = new Set(sectionIds)
    return searchEntries(tpl, draft, {
      resolve,
      topicTitle: (s, i, n) => resolve(issueDisplayTitle(i, s.item_title)) || t('te.iss.topicN', n + 1),
    }).filter((e) => shown.has(e.target.sectionId))
  })
  const goToSearchTarget = useLatestCallback((target) => {
    if (!target) return
    if (target.sectionId) openMany([target.sectionId])
    if (target.topic) openTopicsMany([topicOpenId(target.topic[0], target.topic[1])])
    setGoTarget({ selector: target.selector, tries: 0, fromSheet: false })
  })
  useEffect(() => {
    if (!goTarget) return undefined
    const el = globalThis.document?.querySelector(goTarget.selector)
    const visible = el && !el.closest('[hidden]')
    if (visible || goTarget.tries >= 10) {
      setGoTarget(null)
      // Odaklanacak bir şey yoksa (alıcı kalemi, kilitli / salt okunur görünümde kapalı giriş) odak gövdeye düşmesin: çipe döner
      const backToChip = () => { if (goTarget.fromSheet) { try { readyChipRef.current?.focus?.() } catch { /* yok */ } } }
      if (!el) { backToChip(); return undefined }
      try {
        const reduce = window.matchMedia?.('(prefers-reduced-motion: reduce)')?.matches
        el.scrollIntoView?.({ block: 'center', behavior: reduce ? 'auto' : 'smooth' })
      } catch { /* jsdom */ }
      // Odak: kendisi odaklanabilir kap (görsel yuvası) → içindeki ilk etkin giriş → programla odaklanabilir kap (uyarı satırı)
      // (seçici listesi belge sırasındaki İLK eşleşmeyi döndürür — etiketin kopyala düğmesi girişten önce gelir: önce girişler)
      // (hedefin KENDİSİ giriş / düğme olabilir — alan aramasının konu girişi, bölüm başlığı düğmesi)
      const focusable = (el.matches?.('[tabindex]:not([tabindex="-1"]), input:not([type="hidden"]):not(:disabled), textarea:not(:disabled), button:not(:disabled), [role="radio"]:not(:disabled)') ? el
        : el.querySelector('input:not([type="hidden"]):not(:disabled), textarea:not(:disabled):not(.hidden), [role="radio"]:not(:disabled)'))
        || (el.hasAttribute?.('tabindex') ? el : null)
        || [...el.querySelectorAll('button:not(:disabled)')].find((b) => !b.closest('[data-slot="te-copy"]'))
      try { focusable?.focus?.({ preventScroll: true }) } catch { /* odaklanamaz */ }
      if (!focusable || document.activeElement !== focusable) backToChip()
      return undefined
    }
    const h = setTimeout(() => setGoTarget((g) => (g ? { ...g, tries: g.tries + 1 } : g)), 50)
    return () => clearTimeout(h)
  }, [goTarget])

  // Onay kilidini açma (B3): ne olacağını söyleyen onaydan sonra — kilit açılınca düzenleme ve otomatik kayıt bu
  // düzenleyicide normal çalışır; ilk kayıt onayı ESKİTİR (sunucu)
  const lockFpRef = useRef(lockFp)
  lockFpRef.current = lockFp
  async function unlockEditing() {
    const ok = await showConfirm({
      title: t('te.lock.unlockTitle'),
      message: t(lockState === 'pending' ? 'te.lock.unlockBodyPending' : 'te.lock.unlockBodyApproved'),
      variant: 'warning', confirmText: t('te.lock.unlockConfirm'), cancelText: t('te.cancel'),
    })
    if (!ok || !lockFpRef.current) return
    setUnlockedFp(lockFpRef.current)
  }

  // Otomatik kayıt: 30 sn'de bir ve sekme gizlenirken; değişiklik yoksa, salt okunurda, çakışmada, başka bir işlem ya da
  // kayıt / yükleme sürerken atlanır
  const autoRef = useRef(null)
  autoRef.current = () => {
    // Olay bağlarının açılış eşitlemesi sürerken de beklenir: eşitleme sürümü ilerletir, araya giren otomatik kayıt 409 alırdı
    if (readOnly || conflict || autoHold || busy != null || savePromise.current || loadInFlight.current || syncingRef.current || !dirty) return
    if (Date.now() < autoBackoff.current.until) return
    save({ quiet: true, auto: true })
  }
  useEffect(() => {
    if (readOnly) return undefined
    const h = setInterval(() => autoRef.current?.(), AUTOSAVE_MS)
    const onVisibility = () => { if (document.visibilityState === 'hidden') autoRef.current?.() }
    document.addEventListener('visibilitychange', onVisibility)
    return () => {
      clearInterval(h)
      document.removeEventListener('visibilitychange', onVisibility)
    }
  }, [readOnly])

  // Klavye kısayolları (2026-11-20, A4) — yalnız bu düzenleyici kuruluyken; `?` listesinde de görünür (shortcutContexts):
  //   Ctrl/⌘+S  Kaydet düğmesiyle AYNI yol ve engeller (salt okunur / değişiklik yok / işlem sürüyor → hiçbir şey); tarayıcının
  //             "sayfayı kaydet" penceresi açılmaz. Düğmeye basmak gibi odaktaki alan önce BIRAKILIR (inceleme 2026-11-20):
  //             yarım yazılmış sayı / saat ancak bırakılınca hata olur — karar, bırakmanın güncellemeleri işlendikten
  //             sonra verilir, odak alana geri döner
  //   Alt+↓/↑  bir sonraki / önceki bölümün başlık düğmesine odak (hiçbir bölümü açmaz) — yazı alanı DIŞINDA
  // Açık pencere / menü varken, IME bileşimi sürerken etkisiz.
  const kbdRef = useRef(null)
  kbdRef.current = {
    readOnly, dirty, busy, save, locked: approvalLocked && !noEdit,
    lockedNotice: () => toast.info(t('te.lock.blockedAction')),
    blocked: () => hasAny(pendingRef.current) || hasAny(clientErrorsRef.current),
    reveal: () => { revealErrors(); toast.error(t('te.fixFieldErrors')) },
    nextEmpty: readOnly ? null : goNextEmpty,
  }
  const rootRef = useRef(null)
  useEffect(() => registerShortcutContext(TE_EDITOR_CONTEXT), [])
  useEffect(() => {
    const onKey = (e) => {
      if (e.defaultPrevented || e.isComposing || e.keyCode === 229) return
      const k = kbdRef.current
      if (!k) return
      const key = typeof e.key === 'string' ? e.key : ''
      if (isSaveShortcut(e)) {
        if (hasOpenOverlay(document)) return
        // Onay kilidi (B3): tarayıcının "sayfayı kaydet"i açılmasın — ne olduğu söylenir (inceleme 2026-11-20)
        if (k.locked) { e.preventDefault(); k.lockedNotice(); return }
        if (k.readOnly) return
        e.preventDefault()
        const ae = document.activeElement
        const inEditor = !!ae && ae !== document.body && !!rootRef.current?.contains(ae)
        if (inEditor && typeof ae.blur === 'function') ae.blur()
        setTimeout(() => {
          const k2 = kbdRef.current
          if (!k2 || k2.readOnly || !rootRef.current) return
          if (k2.dirty) { if (k2.busy == null) k2.save() }
          else if (k2.blocked()) k2.reveal()        // yalnız yarım / geçersiz yazım: kaydedilecek bir şey yok ama söylenir
          if (inEditor && ae.isConnected && typeof ae.focus === 'function') ae.focus({ preventScroll: true })
        }, 0)
        return
      }
      // Alt+N: sıradaki boş alana git (A paketi) — yazı alanı DIŞINDA
      if (isNextEmptyShortcut(e)) {
        if (hasOpenOverlay(document) || isTypingTarget(e.target) || isTypingTarget(document.activeElement)) return
        e.preventDefault()
        k.nextEmpty?.()
        return
      }
      if (e.altKey && !e.ctrlKey && !e.metaKey && !e.shiftKey && (key === 'ArrowDown' || key === 'ArrowUp')) {
        if (hasOpenOverlay(document) || isTypingTarget(e.target) || isTypingTarget(document.activeElement)) return
        const target = sectionToggleStep(rootRef.current, document.activeElement, key === 'ArrowDown' ? 1 : -1)
        if (!target) return
        e.preventDefault()
        target.focus()
      }
    }
    window.addEventListener('keydown', onKey)
    return () => window.removeEventListener('keydown', onKey)
  }, [])

  const back = (
    <Button type="button" variant="ghost" size="sm" data-slot="te-back"
      className="h-auto min-h-8 w-fit max-w-full justify-start whitespace-normal py-1.5 text-left pointer-coarse:min-h-10"
      onClick={() => leave(() => onBack(channel?.id))}>
      <ArrowLeft aria-hidden="true" />
      <span className="[overflow-wrap:anywhere]">{backLabel || (channel?.name ? t('te.backToChannel', channel.name) : t('te.backToChannels'))}</span>
    </Button>
  )

  if (state.loading && !data) {
    return (
      <div className="flex flex-col gap-4" role="status" aria-live="polite">
        <span className="sr-only">{t('te.loading')}</span>
        <Skeleton className="h-28 w-full rounded-xl motion-reduce:animate-none" />
        <Skeleton className="h-72 w-full rounded-xl motion-reduce:animate-none" />
      </div>
    )
  }
  if (state.error && !data) {
    const gone = state.status === 404 || state.status === 403
    return (
      <div className="flex flex-col gap-4">
        <Button type="button" variant="ghost" size="sm" className="w-fit pointer-coarse:min-h-10" onClick={() => onBack(null)}>
          <ArrowLeft aria-hidden="true" /> {backLabel || t('te.backToChannels')}
        </Button>
        <StatusBlock tone={gone ? 'neutral' : 'danger'} icon={CircleAlert} title={gone ? t('te.reportGoneTitle') : t('te.loadErrorTitle')}
          description={state.error}
          actions={gone ? null : <Button type="button" variant="outline" onClick={() => load()}>{t('te.retry')}</Button>} />
      </div>
    )
  }
  if (!data || !draft) return null

  const upd = data.template_update
  // Şablon sürümleri (D19): yalnız pozitif tam sayı gösterilir (null / 0 / bozuk → çizilmez)
  const posInt = (v) => (Number.isInteger(Number(v)) && Number(v) > 0 && v !== null && v !== '' ? Number(v) : null)
  const reportTplVersion = posInt(report.template_version)
  const channelTplVersion = posInt(channel?.template_version)
  return (
    <div ref={rootRef} className={cn('flex flex-col gap-4', actionsHeight > 0 ? '' : 'pb-24')}
      style={actionsHeight > 0 ? { paddingBottom: actionsHeight + 16 } : undefined} data-slot="te-report" data-report={reportId}>
      {back}
      <header className="flex flex-col gap-2">
        <div data-slot="te-copy-row" className="text-xl font-bold leading-tight [overflow-wrap:anywhere] sm:text-2xl">
          <h2 ref={titleRef} tabIndex={-1} className="inline text-xl font-bold leading-tight outline-none sm:text-2xl"
            data-slot="te-report-title">
            {resolve(tpl.title)}
          </h2>
          <CopyTextButton text={resolve(tpl.title)} />
        </div>
        {/* Ay geçişi + değişiklik geçmişi (2026-10-14, Faz B): aynı kanalın önceki / sonraki EN YAKIN raporu; geçiş
            kaydedilmemiş değişiklikte onay ister (leave) */}
        <div className="flex flex-wrap items-center justify-between gap-2" data-slot="te-report-nav">
          {onOpenReport && (data.neighbors?.prev || data.neighbors?.next) ? (
            <nav aria-label={t('te.nav.label')} className="flex flex-wrap items-center gap-2">
              {data.neighbors?.prev && (
                <Button type="button" variant="outline" size="sm" data-slot="te-nav-prev" disabled={busy != null}
                  className="h-auto min-h-8 whitespace-normal py-1.5 pointer-coarse:min-h-10"
                  aria-label={t('te.nav.prevAria', periodLabel(data.neighbors.prev, t))}
                  onClick={() => leave(() => onOpenReport(data.neighbors.prev.id, channel?.id))}>
                  <ChevronLeft aria-hidden="true" /> {periodLabel(data.neighbors.prev, t)}
                </Button>
              )}
              {data.neighbors?.next && (
                <Button type="button" variant="outline" size="sm" data-slot="te-nav-next" disabled={busy != null}
                  className="h-auto min-h-8 whitespace-normal py-1.5 pointer-coarse:min-h-10"
                  aria-label={t('te.nav.nextAria', periodLabel(data.neighbors.next, t))}
                  onClick={() => leave(() => onOpenReport(data.neighbors.next.id, channel?.id))}>
                  {periodLabel(data.neighbors.next, t)} <ChevronRight aria-hidden="true" />
                </Button>
              )}
            </nav>
          ) : <span />}
          <div className="flex flex-wrap items-center gap-2">
            {/* Hazırlık çipi (B1): "Görsel 12/15 · 2 boş alan · 1 uyarı" — tıklanınca panel */}
            {readiness && <ReadinessChip ref={readyChipRef} readiness={readiness} onOpen={() => setReadyOpen(true)} />}
            {readiness && !readOnly && <NextEmptyButton count={navCount} onNext={goNextEmpty} />}
            {sectionIds.length > 0 && <FieldSearch getEntries={getSearchEntries} onPick={goToSearchTarget} />}
            {/* Tek açık bölüm: "Tümünü aç" yok — yalnız açık bir bölüm varken "Tümünü kapat" görünür */}
            {openSectionId != null && (
              <ExpandAllButton allOpen onToggle={closeAllSections} />
            )}
            {/* Geçen aydan getir (C1): yalnız düzenleyebilene; kapalıysa nedeni yanında (işlem sürerken yalnız kapalı) */}
            {!readOnly && (
              <span className="inline-flex max-w-full flex-wrap items-center gap-2" data-slot="te-carry-wrap">
                <Button type="button" variant="outline" size="sm" className="pointer-coarse:min-h-10" data-slot="te-carry-open"
                  disabled={carryBlock != null} aria-describedby={carryBlock && carryBlock !== 'busy' ? 'te-carry-reason' : undefined}
                  onClick={() => setCarryOpen(true)}>
                  <CalendarSync aria-hidden="true" /> {carryExact === false ? t('te.carry.openOther') : t('te.carry.open')}
                </Button>
                {carryBlock && carryBlock !== 'busy' && (
                  <span id="te-carry-reason" className="text-xs text-muted-foreground [overflow-wrap:anywhere]" data-slot="te-carry-reason"
                    data-reason={carryBlock}>{t(`te.carry.block.${carryBlock}`)}</span>
                )}
              </span>
            )}
            <CompareButton template={tpl} data={data} getValues={getCompareValues} resolve={resolve} uiLang={uiLang}
              period={periodLabel(report, t)} prevPeriod={data.previous ? periodLabel(data.previous, t) : null} />
            <Button ref={historyBtnRef} type="button" variant="ghost" size="sm" className="pointer-coarse:min-h-10" data-slot="te-history-open"
              onClick={() => setHistoryOpen(true)}>
              <History aria-hidden="true" /> {t('te.hist.open')}
            </Button>
          </div>
        </div>
        {data && draft && <ReportProgress state={pView.state} percent={pView.percent} filled={pView.filled} total={pView.total} />}
        <div className="flex flex-wrap items-center gap-2 text-sm text-muted-foreground">
          <StatusBadge status={report.status} sendState={report.last_send_status} />
          {/* Yalnız paylaşımla görülen raporda rozet tıklanmaz: üye penceresi sahip takımın kişilerini gösterirdi */}
          <TeamBadge teamId={channel?.team_id} teamName={channel?.team_name} wrap
            static={!!(data?.shared_access || channel?.shared_access)} />
          {/* Raporun kopyaladığı kanal şablonu sürümü (D19); bilinmiyorsa çip yok ("v0" / "vnull" yazılmaz) */}
          {reportTplVersion != null && (
            <Badge variant="outline" className="rounded-md overflow-visible" data-slot="te-report-tpl-version" data-version={reportTplVersion}>
              {t('te.tplVersionChip', reportTplVersion)}
            </Badge>
          )}
          {report.created_at && (
            <span className="[overflow-wrap:anywhere]" data-slot="te-created">· {t('te.createdLine', fmtDateTime(report.created_at, uiLang), report.created_by_name || '—')}</span>
          )}
          <span>· {t('te.lastSaved', fmtDateTime(report.updated_at, uiLang), report.updated_by_name || '—')}</span>
          {report.last_sent_at && (
            <span className="[overflow-wrap:anywhere]">· {t('te.lastSent', fmtDateTime(report.last_sent_at, uiLang), report.last_sent_to || '—')}</span>
          )}
        </div>
        {/* Alıcı özeti (R13 / B6): takım adresi sayısı, onay akışında yönetici alıcı sayısı + onay durumu — yalnız sayılar */}
        <RecipientsSummary teamEmailCount={data.team_email_count} teamEmailDropped={data.team_email_dropped} approvalDetail={approvalDetail}
          approval={report.approval} />
      </header>

      <ReportReviewProvider reportId={reportId} version={report.version ?? null} approval={report.approval} detail={approvalDetail}
        template={tpl} resolve={resolve} uiLang={uiLang} readOnly={readOnly} onChanged={reviewOnChanged} openSection={openSection}>
      <ApprovalCard reportId={reportId} detail={approvalDetail} approval={report.approval} uiLang={uiLang} busy={busy}
        onBusy={setBusy} onRequest={requestApproval} onChanged={() => load({ keepDraft: true })}
        sentAt={report.last_sent_at} sentTo={report.last_sent_to} reportStatus={report.status} />
      <ReportReviewTools />

      {state.error && (
        <AlertBanner tone="danger" title={t('te.reloadFailed')}
          actions={<Button type="button" size="sm" variant="outline" onClick={() => load({ keepDraft: true })}>{t('te.retry')}</Button>}>
          {state.error}
        </AlertBanner>
      )}
      {noEdit && <AlertBanner tone="info" title={t('te.readOnlyTitle')}>{t('te.readOnlyBody')}</AlertBanner>}
      {/* Onay kilidi (B3): PO'nun incelediği / onayladığı sürüm sessizce değişmesin — açmak onay ister */}
      {approvalLocked && (
        <div data-slot="te-approval-lock" data-state={lockState} data-relocked={relocked ? 'true' : undefined}>
          <AlertBanner tone="info" icon={Lock} title={t(lockState === 'pending' ? 'te.lock.titlePending' : 'te.lock.titleApproved')}
            actions={(
              <Button type="button" size="sm" variant="outline" className="pointer-coarse:min-h-10" data-slot="te-lock-unlock"
                disabled={busy != null} onClick={unlockEditing}>
                <LockOpen aria-hidden="true" /> {t('te.lock.unlock')}
              </Button>
            )}>
            {relocked && (
              <span className="block font-medium" data-slot="te-lock-relocked">
                {t(dirty ? 'te.lock.relockedDraft' : 'te.lock.relocked')}{' '}
              </span>
            )}
            {t(lockState === 'pending' ? 'te.lock.bodyPending' : 'te.lock.bodyApproved')}
          </AlertBanner>
        </div>
      )}
      {/* Yeni (boş) rapor (B1): nereden başlanacağı */}
      {!readOnly && readiness && isBlankReport(draft, images) && (
        <NextStepHint readiness={readiness} template={tpl} resolve={resolve} onGo={goToReady} />
      )}
      {conflict && (
        <div data-slot="te-conflict" data-known={typeof conflict === 'object' ? 'true' : 'false'}>
          <AlertBanner tone="warning" title={t('te.conflictTitle')}
            actions={(
              <div className="flex flex-wrap gap-2">
                <Button type="button" size="sm" variant="outline" className="pointer-coarse:min-h-10" data-slot="te-conflict-load" onClick={() => {
                  // Değişiklik kaybolmasın: en son hâli yüklemeden önce taslak yedeğe yazılır; yükleme sonrası "geri yükle"
                  // önerilir. Bu yedek bilerek bırakılır: taslak temizlenince silinmesin
                  clearTimeout(backupTimer.current)
                  writeBackup(reportId, { version: base.version, values: draft, at: Date.now() })
                  wroteBackup.current = false
                  load()
                }}>{t('te.loadLatest')}</Button>
                {/* Kim neyi değiştirdi (A5): değişiklik geçmişi — taslağa dokunmaz */}
                <Button type="button" size="sm" variant="ghost" className="pointer-coarse:min-h-10" data-slot="te-conflict-history"
                  onClick={() => setHistoryOpen(true)}>
                  <History aria-hidden="true" /> {t('te.conflictHistory')}
                </Button>
              </div>
            )}>
            {typeof conflict === 'object' && (conflict.by || conflict.at) && (
              <span className="block [overflow-wrap:anywhere]" data-slot="te-conflict-who">
                {t('te.conflictWho', conflict.by || t('te.conflictSomeone'), conflict.at ? fmtDateTime(conflict.at, uiLang) : '—')}
              </span>
            )}
            {t('te.conflictBody')}
          </AlertBanner>
        </div>
      )}
      {backup && !readOnly && (
        <AlertBanner tone="info" icon={History} title={t('te.backupTitle')}
          actions={(
            <div className="flex flex-wrap gap-2">
              <Button type="button" size="sm" onClick={() => {
                // Eski sürümün yedeği: otomatik kayıt durur, karşılaştırıp Kaydet ile kullanıcı karar verir
                if (backup.version !== base.version) setAutoHold(true)
                replaceDraft(normalizeValues(backup.values))
                setBackup(null)
              }}>{t('te.backupRestore')}</Button>
              <Button type="button" size="sm" variant="outline" onClick={() => { dropBackup(reportId); setBackup(null) }}>{t('te.backupDiscard')}</Button>
            </div>
          )}>
          {backup.version === base.version ? t('te.backupBody') : t('te.backupBodyStale')}
        </AlertBanner>
      )}
      {/* Onay akışlı kanalda rapor YÖNETİCİLERE gider, takım adresi yalnız CC (UIA-E4): "gönderilemez" uyarısı yanlıştı */}
      {!noEdit && canSend && !approvalRequired && data.team_email_set === false && (
        <AlertBanner tone="warning" icon={MailWarning} title={t('te.noTeamEmailTitle')}>{t('te.noTeamEmailBody')}</AlertBanner>
      )}
      {report.status === 'changed' && !noEdit && canSend && (
        <AlertBanner tone="info" title={t('te.changedTitle')}>{t('te.changedBody')}</AlertBanner>
      )}
      {upd?.differs && !readOnly && (
        <AlertBanner tone="info" icon={LayoutTemplate} title={t('te.templateChangedTitle')}
          actions={(
            <div className="flex flex-wrap items-center gap-2">
              {/* Kanal şablonu daha yeni sürümdeyse sürüm numarası (D19) — raporunki bilinmiyorsa da kanalınki söylenir */}
              {channelTplVersion != null && (reportTplVersion == null || channelTplVersion > reportTplVersion) && (
                <Badge variant="outline" className="rounded-md overflow-visible" data-slot="te-channel-tpl-version" data-version={channelTplVersion}>
                  {t('te.tplChannelVersion', channelTplVersion)}
                </Badge>
              )}
              <Button type="button" size="sm" variant="outline" disabled={busy != null} onClick={applyTemplate}>{t('te.applyTemplate')}</Button>
            </div>
          )}>
          {t('te.templateChangedBody')}
        </AlertBanner>
      )}

      {/* Kanal notları (2026-11-20): "bu kanalın verisini nereden / nasıl alırım" — salt okunur, kapalı başlar; yalnız rapor
          yanıtında `channel_notes.readable` doğruysa çizilir. Prop'lar kararlı (memo): yazarken kart yeniden çizilmez */}
      <ChannelNotesCard reportId={reportId} channelId={channel?.id} meta={data.channel_notes}
        canEdit={!!channel?.can_edit_notes && typeof onOpenNotes === 'function'} onEdit={openChannelNotes} />

      <SectionOpenContext.Provider value={sectionCtx}>
      <TopicOpenContext.Provider value={topicCtx}>
      <PendingInputContext.Provider value={setFieldPending}>
      <IncidentOpContext.Provider value={incidentOpCtx}>
      {/* Görsel yuvalarını doldurma (C2 sıralı doldur, C3 geçen ayın görseli, C4 toplu bırakma): değerler kararlı — yazarken
          görsel bölümleri yeniden çizilmez */}
      <ImageFillProvider sections={sections} images={images} readOnly={readOnly} onOpenSection={openSection} resolve={resolve}
        prev={prevImages}>
      {/* Bölüm kartları arası boşluk (2026-12-25, başlık bandı): sayfanın genel aralığından büyük — kartlar gözle ayrışsın */}
      <PreviewLayout values={shownValues} template={tpl} previous={data.previous} images={images} channelName={channel?.name}
        year={report?.year} month={report?.month} resolve={resolve} resolveText={resolveText} title={resolve(tpl.title)}>
      <div className="flex flex-col gap-6" data-slot="te-sections">
      {sections.map((s) => {
        const key = `${s.id}:${gen}`
        // Özet kartına gömülü bölüm o kartın içinde çizilir (aşağıda SummaryBlock)
        if (hostOf(tpl, s)) return null
        // Düzenlenen bölüm güncel taslakla, ötekiler ertelenmiş taslakla (yukarıda viewDraft)
        const hot = hotSids.includes(s.id)
        const vals = hot ? draft : viewDraft
        if (s.kind === 'metrics') {
          return <MetricsBlock key={key} section={s} values={vals} resolve={resolve} uiLang={uiLang} previous={data.previous}
            readOnly={readOnly} errors={fieldErrors} onField={fieldOnChange} onFieldError={setFieldError} templateFields={tplFields}
            calc={hot ? calc : viewCalc} onTarget={targetOnChange} outageConflict={hot ? outageConflict : viewOutageConflict}
            onScaleOk={setScaleOk} />
        }
        if (s.kind === 'issues') {
          return <IssuesBlock key={key} section={s} template={tpl} list={vals.issues?.[s.id] || NO_ISSUES} units={vals.units}
            shownFields={hot ? shownFields : viewShownFields} resolve={resolve} uiLang={uiLang} readOnly={readOnly} errors={fieldErrors}
            onIssuesUpdate={updateIssues} onFieldError={setFieldError} onUnit={setUnit} reportId={reportId} images={images}
            onImagesChange={onImagesChange} period={issuePeriod}
            beforeIssueUpload={beforeIssueUpload} captureNotice={s.id === firstIssueImagesId}
            // Olay kaydından konu (2026-11-20): bölümün bağları + içe alma; geri çağrılar sabit, değerler ilkel
            links={linkIndex.bySection.get(s.id) || null} linksKnown={linkIndex.known} canImport={canImport} onImport={openImport}
            onIncidentLink={onIncidentLink} linkBusyKey={linkOp?.key ?? null} linkBusyKind={linkOp?.kind ?? null} syncingLinks={syncingLinks}
            canOpenIncident={canViewIncidents} />
        }
        if (s.kind === 'summary') {
          return <SummaryBlock key={key} section={s} template={tpl} values={hot ? shownValues : viewShownValues} channelName={channel?.name} year={report?.year}
            month={report?.month} resolve={resolve} readOnly={readOnly} errors={fieldErrors} onText={textOnChange} onClearText={textOnClear}
            embedded={embeddedBySid.get(s.id) || NO_ISSUES} fieldValues={vals} uiLang={uiLang} previous={data.previous}
            onField={fieldOnChange} onFieldError={setFieldError} templateFields={tplFields} calc={hot ? calc : viewCalc} onTarget={targetOnChange}
            outageConflict={hot ? outageConflict : viewOutageConflict} onScaleOk={setScaleOk} />
        }
        if (s.kind === 'table') {
          return <TableBlock key={key} section={s} values={vals} resolve={resolve} uiLang={uiLang} tplLang={tpl?.lang} readOnly={readOnly}
            errors={fieldErrors} onCell={cellOnChange} onFieldError={setFieldError} />
        }
        if (s.kind === 'trend') {
          return <TrendBlock key={key} section={s} template={tpl} trend={data.trend} draftFields={viewShownFields} resolve={resolve}
            tplLang={tpl?.lang} />
        }
        if (s.kind === 'images') {
          return <ImagesBlock key={s.id} section={s} reportId={reportId} images={images} resolve={resolve} uiLang={uiLang}
            showTotals={s.id === firstImagesId} readOnly={readOnly} onImagesChange={onImagesChange} />
        }
        return <TextBlock key={key} section={s} values={vals} resolve={resolve} resolveText={resolveText} readOnly={readOnly}
          errors={fieldErrors} onText={textOnChange} />
      })}
      </div>
      </PreviewLayout>
      </ImageFillProvider>
      </IncidentOpContext.Provider>
      </PendingInputContext.Provider>
      </TopicOpenContext.Provider>
      </SectionOpenContext.Provider>
      </ReportReviewProvider>

      {mailPreviewOpen && (
        <MailPreviewDialog reportId={reportId} reportVersion={report.version ?? null} contentRev={previewRev} open
          onClose={() => setMailPreviewOpen(false)} uiLang={uiLang}
          onSend={!noEdit && canSend && busy == null && report.status !== 'sending'
            && (approvalRequired ? !!approvalDetail?.can_send_executive : data.team_email_set !== false) ? send : null}
          sendLabel={approvalRequired ? t('te.appr.sendExec') : (report.last_sent_at ? t('te.resend') : t('te.send'))}
          // Onay eylemleri (A2): eylem çubuğu / onay kartıyla AYNI kural ve işleyici; akışsız kanalda yok
          // (meşgulken düğmeler devre dışı — pencere sökülmez: karar sürerken `busy` 'approval' olur)
          onRequestApproval={!noEdit && approvalRequired && approvalDetail?.can_request ? requestApproval : null}
          requestLabel={approvalDetail?.resend ? t('te.appr.resend') : t('te.appr.request')}
          canDecide={approvalRequired && !!approvalDetail?.can_decide}
          actionsDisabled={busy != null}
          execCount={Number(approvalDetail?.executive_count) || 0}
          onDecided={() => load({ keepDraft: true })} onBusy={setBusy} />
      )}
      {/* Geçen aydan getir (C1): her açılışta yeni durum; okuma yuvaların "Geçen ay" görünümüyle paylaşılır */}
      {carryOpen && prevImages && !readOnly && (
        <CarryOverDialog loader={prevImages} source={{ year: carryYear, month: carryMonth, exact: carryExact }} template={tpl}
          getValues={getDraft} year={report?.year} month={report?.month} channelName={channel?.name} resolve={resolve}
          onApply={applyCarry} onClose={() => setCarryOpen(false)} />
      )}
      {/* Olay kaydından konu al (2026-11-20): her açılışta yeni durum (pencere kapanınca sökülür) */}
      {importFor != null && (
        <IncidentImportDialog open reportId={reportId} sections={issueSectionsForImport} initialSectionId={importFor}
          counts={issueCountsBySection(draft)} importedIds={linkIndex.incidentIds}
          period={report ? { year: report.year, month: report.month } : null}
          onClose={() => setImportFor(null)} onImport={runImport} onReportStale={reloadAfterImportRace}
          channelId={channel?.id ?? null} channelName={channel?.name || ''} />
      )}
      {/* Gönderim penceresi (R18 / C13): eski onay sorusunun metni + bu gönderime ek Bilgi (CC); yalnız gönderebilen açar */}
      <SendDialog open={sendDialog != null} busy={busy === 'send'} serverError={sendDialog?.error || null}
        failure={sendDialog?.failure || null} onRecheck={busy == null ? checkUnsureSend : null}
        initialCc={sendDialog?.initialCc || ''}
        title={approvalRequired ? t('te.appr.sendExec') : t('te.sendTitle')}
        message={approvalRequired
          ? t('te.appr.sendExecBody', resolve(tpl?.title), (approvalDetail?.executive_emails || []).join(', ') || '—')
          : t('te.sendBody', channel?.team_name || '—', resolve(tpl?.title))}
        onConfirm={confirmSend} onCancel={() => { if (busy !== 'send') setSendDialog(null) }}
        // Hazırlık özeti (B1): eksik varsa pencerede söylenir — gönderimi engellemez
        readinessText={sendDialog ? readinessConfirmText(readiness, t, 'send') : null}
        readinessTitle={sendDialog ? readinessConfirmTitle(readiness, t) : null}
        onEdit={(v) => {
          if (typeof v === 'string') ccCarry.current = v
          if (sendDialog?.error) setSendDialog((d) => (d ? { ...d, error: null } : d))
        }} />
      <ReportHistorySheet reportId={reportId} open={historyOpen} onClose={() => setHistoryOpen(false)} uiLang={uiLang}
        returnFocusRef={historyBtnRef} />
      <ReadinessSheet open={readyOpen} onClose={() => setReadyOpen(false)} readiness={readiness} template={tpl} resolve={resolve}
        values={draft} previous={data.previous} uiLang={uiLang} onGo={goToReady} returnFocusRef={readyChipRef}
        suppressReturnRef={readyGoing} />

      <div ref={actionsBarRef}
        className="sticky bottom-0 z-10 -mx-1 flex flex-wrap items-center justify-between gap-2 rounded-t-xl border-t bg-background/95 px-1 py-3 pb-[max(0.75rem,env(safe-area-inset-bottom))] backdrop-blur"
        data-slot="te-report-actions">
        <p className="text-sm text-muted-foreground [overflow-wrap:anywhere]" aria-live="polite" data-slot="te-save-status"
          data-auto={autoInfo ? (autoInfo.ok ? 'ok' : 'failed') : undefined}>
          {readOnly ? (approvalLocked ? t(dirty ? 'te.lock.shortDirty' : 'te.lock.short') : t('te.readOnlyShort')) : autoSaving ? t('te.autoSaving') : (
            <>
              <span>{unsaved ? t('te.unsaved') : t('te.allSaved')}</span>
              {/* Otomatik kayıt notu ayrı parça: durum metni aynı kalır, not onu açıklar; vaat edilmeyen kayıt yazılmaz */}
              {unsaved ? (
                <span data-slot="te-save-auto"> · {conflict ? t('te.autoPausedConflict')
                  : autoHold ? t('te.autoHeldRestore')
                    : autoInfo?.ok === false && autoInfo.blocked && autoInfo.message ? t('te.autoBlockedReason', autoInfo.message)
                  : autoInfo?.ok === false && autoInfo.blocked ? t('te.autoBlocked')
                    : autoInfo?.ok === false ? t('te.autoFailed', clockTime(autoInfo.at, uiLang))
                      : issueProblemNames.length ? t(otherInvalid ? 'te.unsavedInvalidListMore' : 'te.unsavedInvalidList', problemList)
                        : hasClientErrors || hasPending ? t('te.unsavedInvalid') : t('te.unsavedAuto')}</span>
              ) : autoInfo?.ok ? (
                <span data-slot="te-save-auto"> · {t('te.autoSaved', clockTime(autoInfo.at, uiLang))}</span>
              ) : null}
            </>
          )}
        </p>
        <div className="flex flex-wrap items-center gap-2">
          {/* İkincil işlemler menüde: telefonda çubuk tek-iki satırda kalsın, içerik örtülmesin (2026-10-13 e2e) */}
          <KebabMenu variant="labeled" label={t('te.moreActions')} rowLabel={resolve(tpl.title)} items={[
            { label: t('te.openTemplate'), icon: <LayoutTemplate aria-hidden="true" />, onClick: () => leave(() => onOpenTemplate(channel?.id)), hidden: noEdit },
            { label: t('te.discard'), icon: <Undo2 aria-hidden="true" />, hidden: readOnly || !dirty || busy != null || autoSaving,
              onClick: () => { clearTimeout(backupTimer.current); replaceDraft(normalizeValues(JSON.parse(base.json))); dropBackup(reportId); setAutoHold(false) } },
            { label: t('te.delete'), icon: <Trash2 aria-hidden="true" />, danger: true, hidden: !data.can_delete || busy != null, onClick: remove },
          ]} />
          <Button type="button" variant="outline" className="pointer-coarse:min-h-10" disabled={busy != null} onClick={downloadPdf}
            data-slot="te-pdf">
            {busy === 'pdf' ? <RefreshCw aria-hidden="true" className="animate-spin motion-reduce:animate-none" /> : <Download aria-hidden="true" />}
            {t('te.downloadPdf')}
          </Button>
          <Button type="button" variant="outline" className="pointer-coarse:min-h-10" disabled={busy != null} data-slot="te-mail-preview-btn"
            onClick={async () => { if (!(await ensureSaved())) return; setMailPreviewOpen(true) }}>
            <Eye aria-hidden="true" /> {t('te.mail.preview')}
          </Button>
          {!noEdit && canSend && !approvalRequired && (
            <Button type="button" variant="outline" className="pointer-coarse:min-h-10" data-slot="te-send"
              disabled={busy != null || data.team_email_set === false || report.status === 'sending'} onClick={send}>
              {busy === 'send' ? <RefreshCw aria-hidden="true" className="animate-spin motion-reduce:animate-none" /> : <Send aria-hidden="true" />}
              {report.last_sent_at ? t('te.resend') : t('te.send')}
            </Button>
          )}
          {/* Onay akışlı kanal (S6): onaylı rapor yöneticilere; onaysız / değişmiş rapor onaya */}
          {!noEdit && approvalRequired && approvalDetail?.can_send_executive && (
            <Button type="button" variant="outline" className="pointer-coarse:min-h-10" data-slot="te-send-exec"
              disabled={busy != null || report.status === 'sending'} onClick={send}>
              {busy === 'send' ? <RefreshCw aria-hidden="true" className="animate-spin motion-reduce:animate-none" /> : <Send aria-hidden="true" />}
              {t('te.appr.sendExec')}
            </Button>
          )}
          {!noEdit && approvalRequired && approvalDetail?.can_request && (
            <Button type="button" variant="outline" className="pointer-coarse:min-h-10" data-slot="te-approval-request-bar"
              disabled={busy != null} onClick={requestApproval}>
              {busy === 'approval' ? <RefreshCw aria-hidden="true" className="animate-spin motion-reduce:animate-none" /> : <ShieldCheck aria-hidden="true" />}
              {approvalDetail?.resend ? t('te.appr.resend') : t('te.appr.request')}
            </Button>
          )}
          {!readOnly && (
            <Button type="button" className="pointer-coarse:min-h-10" disabled={!dirty || busy != null} onClick={() => save()} data-slot="te-save">
              <Save aria-hidden="true" /> {busy === 'save' ? t('te.saving') : t('te.save')}
            </Button>
          )}
        </div>
      </div>
    </div>
  )
}
