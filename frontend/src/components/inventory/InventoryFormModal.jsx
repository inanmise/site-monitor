import { useState, useEffect, useRef, useMemo, useId } from 'react'
import { Copy, FlaskConical, Trash2, RefreshCw, ShieldCheck, Globe, Users, Server, FolderOpen, ToggleRight, NotebookPen, FileUp, Lock } from 'lucide-react'
import { copyText } from '../../utils/copyText.js'   // değişiklik açıklaması kopyala (2026-09-22)
// Markdown editörü (~1 MB) form açılıp Notlar alanı çizilince yüklenir; Envanter sekmesi onu açılışta taşımaz (2026-10-09).
import LazyMdEditor from '../ui/mdEditor/LazyMdEditor.jsx'
import { api, formatDateOnly } from '../../api/client'
import { useDialog } from '../ui/Dialog.jsx'
import { useToast } from '../ui/Toast.jsx'
import { useT } from '../../i18n/index.jsx'
import { useTheme } from '../../i18n/theme.jsx'
import SearchableSelect from '../ui/SearchableSelect.jsx'
import TagInput from '../ui/TagInput.jsx'
import NotificationGroupSelect from '../ui/NotificationGroupSelect.jsx'
import NocNotifyField from '../noc/forms/NocNotifyField.jsx'
import { useNocSaveConfirm } from '../noc/forms/useNocSaveConfirm.jsx'
import { nocIdsFrom, nocGroupIdsBody } from '../noc/forms/nocFormModel.js'
import { INVENTORY_FLAGS, emptyFlags } from '../../utils/inventoryFlags.js'
import { DATA_SENSITIVITIES } from '../pqc/pqcPriorityModel.js'
import { CONTACT_FIELDS, looksLikeBrokenEmail } from '../../utils/inventoryContacts.js'
import { LoadingBlock } from '../ui/Progress.jsx'
import AlertBanner from '../ui/AlertBanner.jsx'
import DiagnosticsModal from '../admin/DiagnosticsModal.jsx'
import DomainConflictBanner from './DomainConflictBanner.jsx'
import { domainConflictOf } from './domainConflictModel.js'
import { markDeleted, unmarkDeleted } from '../../utils/recentlyDeleted.js'
import { announceInventoryRenamed } from '../../utils/inventoryEvent.js'
import { deleteConfirmMessage } from '../../utils/deleteInventory.js'
import { isManualCert, trackingKeyError } from '../manualcert/manualCertModel.js'
import { FP_RAW_MAX, expectedFingerprintPatch, fingerprintChanged, fingerprintProblem, ugTeamPatch } from './expectedFingerprint.js'
import TeamBadge from '../ui/TeamBadge.jsx'
import { focusFormError, serverFieldErrors } from '../../utils/formErrors.js'
import { usePermissions } from '../../contexts/PermissionsProvider.jsx'
import { INVENTORY_ROUTING_DEFAULTS, isGrantTeam, isRoutingLockedRow, withRoutingDefaults } from '../../hooks/useMonitorTeamPick.js'
import ModalShell from '../ui/ModalShell.jsx'
import {
  MonitorFormModal, FormGrid, FormField, CheckField, FormSection, FormHint, LabelSlot,
} from '../monitoring/MonitorForm.jsx'
import { Button } from '@/components/shadcn/button'
import { Input } from '@/components/shadcn/input'
import { Switch } from '@/components/shadcn/switch'
import { Field as ShadcnField, FieldLabel } from '@/components/shadcn/field'
import { cn } from '@/lib/utils'

/**
 * Envanter (sertifika) kayıt formu — InventoryManager'dan ÇIKARILDI ki dashboard kartındaki
 * "Düzenle"/"Kopyala" butonları da aynı formu açabilsin. Aynı klasördeki InventoryDetails.jsx
 * deseni izleniyor: saf bileşen + aynı dosyada kendi verisini çeken sarmalayıcı.
 *
 * Form state'inin TAMAMI burada; çağıran yalnız hangi modda açılacağını söyler ve kaydedilince
 * kendi listesini tazeler.
 */

const EMPTY = {
  domain: '', port: 443, owner: '', description: '', active: true,
  team_id: '', group_name: '', tags: '', notification_group_id: '', tier: null,
  noc_notify: false, noc_group_ids: [],   // 7/24 izleme ekibi (2026-09-27): varsayılan KAPALI; [] = varsayılan gruplar
  ...emptyFlags(),          // 13 operasyonel bayrak — tek kaynak: utils/inventoryFlags.js
  tls_mode: '',
  timeout_seconds: '',
  check_interval_hours: '',   // '' = genel zamanlama; 1/6/12/24/168 saat
  purchased_by: '',
  platform: '', platform_detail: '',   // sitenin koştuğu ortam (2026-09-22)
  svc_mgmt_contact: '', app_dev_contact: '', iis_admin_contact: '', waf_admin_contact: '',
  change_description: '',
  expected_fingerprint: '', expected_subject: '',
  data_sensitivity: '',   // veri hassasiyeti (kuantum paket G3, 2026-12-12); '' = belirtilmemiş
}

/**
 * Operasyonel bayrak satırı (eski Evet/Hayır düğme çifti `.yn-*`) — shadcn Field (yatay) + FieldLabel + Switch.
 * Açık = Evet; durum metni (Evet/Hayır) anahtarın yanında görünür kalır (dokunmatikte ipucu yok).
 */
function FlagSwitch({ label, checked, onChange }) {
  const t = useT()   // "Evet/Hayır" sabitti: İngilizce arayüzde her envanter boolean'ı Türkçe kalıyordu
  const id = useId()
  return (
    <ShadcnField orientation="horizontal" role={undefined} data-slot="inv-flag"
      className="min-h-10 justify-between gap-3 border-b border-dashed py-1.5 last:border-b-0">
      <FieldLabel htmlFor={id} className="font-normal">{label}</FieldLabel>
      <span className="flex shrink-0 items-center gap-2">
        <span className={cn('text-xs font-semibold', checked ? 'text-primary' : 'text-muted-foreground')} aria-hidden="true">
          {checked ? t('inv.yes') : t('inv.no')}
        </span>
        <Switch id={id} checked={checked} onCheckedChange={onChange} />
      </span>
    </ShadcnField>
  )
}

/** Araç çubuğu pano ikonu — MDEditor komutları lucide bileşeni değil düz SVG ister (WeeklyReportsPage deseni). */
const COPY_ICON = (
  <svg width="13" height="13" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
    <rect x="9" y="9" width="13" height="13" rx="2" /><path d="M5 15H4a2 2 0 0 1-2-2V4a2 2 0 0 1 2-2h9a2 2 0 0 1 2 2v1" />
  </svg>
)

/** Bölüm başlığı (eski `.form-section-header`) — ızgarada iki sütunu kaplayan, ikonlu, alt çizgili başlık. */
function SectionHeader({ label, icon: Icon }) {
  return (
    <h3 data-slot="inv-form-section" className="mt-2 flex items-center gap-2 border-b pb-1.5 text-[13px] font-bold tracking-[.04em] text-muted-foreground uppercase first:mt-0 sm:col-span-2">
      {Icon && <Icon aria-hidden="true" className="size-4 text-primary" />}{label}
    </h3>
  )
}

/** Alan adı biçimi — YUMUŞAK kontrol: yalnız açıkça yanlış olanı yakalar (boşluk, şema "https://", yol "/"). */
export function domainLooksInvalid(v) {
  const s = String(v ?? '').trim()
  return !!s && (/\s/.test(s) || s.includes('://') || s.includes('/'))
}

/** Sunucunun alan hatası gelen ve formda ALAN olarak çizilen anahtarlar (H paketi 2026-11-26) — diğerleri tost olarak kalır. */
const SERVER_FIELD_KEYS = new Set(['expected_fingerprint', 'data_sensitivity'])

/**
 * Alan-bazlı doğrulama: { domain?, team_id?, group_name?, tags?, expected_fingerprint? } — ilk hata alt çubuktaki özet
 * bantta da görünür. Beklenen parmak izi YALNIZ değiştiyse denetlenir (`storedFp` = kayıttaki değer): eski kaydın biçimi
 * bozuk değeri başka bir alanın düzenlenmesini engellemez (sunucu da değişmeyen değeri yeniden doğrulamaz).
 */
function fieldErrors(form, t, manual = false, storedFp = '') {
  const e = {}
  if (manual) {
    // Manuel kayıt: anahtar bir host adı değil, takip adıdır — sunucudaki takip adı kuralı (2026-10-07: düzenlenebilir)
    const k = trackingKeyError(form.domain.trim())
    if (k) e.domain = t(k)
  } else if (!form.domain.trim()) e.domain = t('inv.domainRequired')
  else if (domainLooksInvalid(form.domain)) e.domain = t('inv.domainInvalid')
  if (!form.team_id) e.team_id = t('inv.teamRequired')
  // Grup + etiket zorunlu (2026-09-18): envanter kaydı da bir izleme — dokuz türle aynı kural.
  if (!form.group_name?.trim()) e.group_name = t('inv.groupRequired')
  if (!form.tags?.trim()) e.tags = t('inv.tagsRequired')
  if (!manual && fingerprintChanged(form.expected_fingerprint, storedFp) && fingerprintProblem(form.expected_fingerprint)) {
    e.expected_fingerprint = t('inv.fpInvalid')
  }
  return e
}

/** Kayıt → form state eşlemesi. Düzenle ve Kopyala AYNI eşlemeyi kullanır → alan kaçmaz. */
function formFrom(item) {
  return {
    ...EMPTY,
    ...item,
    team_id:            String(item.team_id ?? ''),
    notification_group_id: item.notification_group_id != null ? String(item.notification_group_id) : '',
    noc_notify:         !!item.noc_notify,
    noc_group_ids:      nocIdsFrom(item.noc_group_ids),
    external_vendor:    item.external_vendor  ?? false,
    action_required:    item.action_required  ?? false,
    openshift:          item.openshift        ?? false,
    ssl_pinning:        item.ssl_pinning      ?? false,
    internal_cert:      item.internal_cert    ?? false,
    jks_keystore:       item.jks_keystore     ?? false,
    server_update:      item.server_update    ?? false,
    netscaler:          item.netscaler        ?? false,
    waf_enabled:        item.waf_enabled      ?? false,
    in_use:             item.in_use           ?? false,
    ev_certificate:     item.ev_certificate   ?? false,
    transferred_to_sy:  item.transferred_to_sy ?? false,
    use_proxy:          item.use_proxy        ?? false,
    tls_mode:           item.tls_mode         ?? '',
    timeout_seconds:    item.timeout_seconds != null ? String(item.timeout_seconds) : '',
    check_interval_hours: item.check_interval_hours != null ? String(item.check_interval_hours) : '',
    purchased_by:       item.purchased_by     ?? '',
    platform:           item.platform         ?? '',
    platform_detail:    item.platform_detail  ?? '',
    change_description: item.change_description ?? '',
    expected_fingerprint: item.expected_fingerprint ?? '',
    expected_subject:   item.expected_subject ?? '',
    tier:               item.tier ?? null,
    data_sensitivity:   item.data_sensitivity ?? '',
  }
}

/** Modun başlangıç form durumu. */
function initialForm(mode, record) {
  if (mode === 'add' || !record) return EMPTY
  const base = formFrom(record)
  if (mode !== 'duplicate') return base
  // Kopyada taşınMAyan iki alan — expected_* : o domain'in BEKLENEN sertifika parmak izi/subject'i. Kopyaya
  // taşınırsa yeni domain sürekli DEPLOYMENT_INCOMPLETE alarmı üretir (ScriptedMonitorPage'in gizli env'leri
  // sıfırlamasıyla aynı mantık). Yenileme planı (renewal_planned_*) formda yok, dolayısıyla zaten taşınmaz.
  // change_description ARTIK KOPYALANIR (kullanıcı kararı 2026-09-22): aynı süreç/ekip notu kardeş
  // domainlerde ortaktır; kullanıcı gerekirse düzenler. Geri kalan HER alan formFrom ile birebir taşınır.
  return { ...base, expected_fingerprint: '', expected_subject: '' }
}

/**
 * @param {'add'|'edit'|'duplicate'} mode
 * @param {object|null} record            edit/duplicate kaynağı
 * @param {Array}  [teams]                verilmezse bileşen kendisi çeker (dashboard yolu)
 * @param {boolean} [canManage=true]      yönetici (admin / takım yöneticisi): tüm alanlar + takım değiştirme
 * @param {boolean} [canWrite=false]      ekleme yetkili kullanıcı (USER, inventory.crud): alanlar AÇIK, takım yalnız
 *                                        ekle/kopyala'da seçilir (düzenlemede sunucu mevcut takımı korur)
 * @param {boolean} [canMoveTeam=false]   DÜZENLEMEDE takım aktarımı. Sunucu kuralının aynası (AdminController
 *                                        updateInventory): takım yalnız rol ADMIN'de yazılır — global admin ya da
 *                                        kapsamlı müdür (yönetim kapsamı = görüş kapsamı, açabildiği her kayıt
 *                                        kapsamında); TEAM_ADMIN ve USER'da mevcut takıma SABİTLENİR. Varsayılan
 *                                        KAPALI: bilmeyen çağıran kutuyu açıp "Kaydedildi" yalanına yol açmasın.
 * @param {boolean} [canOpenSettings]    7/24 alanında "aktif grup yok" satırı Ayarlar → 7/24 bağlantısı versin mi —
 *                                        YALNIZ global yönetici (kapsamlı müdür 7/24 grubu yazamaz). Verilmezse bağlantı
 *                                        yok, "yöneticinize başvurun" (NocNotifyField).
 * @param {Function} onClose
 * @param {Function} onSaved              (savedResponse, domain, opts) => void — çağıran kapatır + tazeler. Mükerrer alan adı
 *                                        bandından aktarım / geri yükleme sonrası `opts = { open: true, record }`: çağıran
 *                                        (form kapandıktan sonra) taşınan / geri yüklenen kaydı açar (2026-09-28).
 * @param {Function} [onRefresh]          () => void — yalnız LİSTE TAZELEMESİ; form AÇIK kalır, yazılanlar korunur. "Çalıştır"
 *                                        bunu çağırır (A6 Y1, 2026-09-29): eskiden `onSaved` çağrılıyordu ve iki çağıran da onu
 *                                        "kaydedildi → kapat" diye yorumladığı için kaydedilmemiş düzenlemeler onaysız gidiyordu.
 */
export default function InventoryFormModal({ mode = 'add', record = null, teams: teamsProp,
                                             canManage = true, canWrite = false, canMoveTeam = false,
                                             canOpenSettings, onClose, onSaved, onRefresh, focus = null, manual: manualProp }) {
  const t = useT()
  // Manuel (dosyadan yüklenen) kayıt (2026-10-06): ağa özgü alanlar (port, vekil, TLS kipi, zaman aşımı, sıklık) ve
  // "Test et" YOK, takip adı değiştirilmez, kayıttan sonra canlı kontrol koşmaz (sertifika dosyadan; sunucu ağsız
  // değerlendirir). Değerleri gövdede KAYITTAKİ gibi gider. Ağ kaydında (varsayılan) form birebir aynı.
  const manual = manualProp ?? isManualCert(record)
  const { isDark } = useTheme()
  const toast = useToast()
  // Araç çubuğu "Panoya kopyala" komutu (2026-09-22): editörün API'sinden GÜNCEL metni alır (form state ile aynı);
  // boşken uyarır, "kopyalandı" yalanı söylemez.
  const copyCommand = useMemo(() => ({
    name: 'copy-all', keyCommand: 'copy-all',
    buttonProps: { 'aria-label': t('inv.copyChangeDesc'), title: t('inv.copyChangeDesc') },
    icon: COPY_ICON,
    execute: async (state) => {
      const text = state?.text ?? ''
      if (!text.trim()) { toast.info(t('inv.copyEmpty')); return }
      if (await copyText(text)) toast.success(t('inv.changeDescCopied')); else toast.error(t('inv.copyDescFailed'))
    },
  }), [t, toast])
  const { showConfirm } = useDialog()

  const [form, setForm]   = useState(() => initialForm(mode, record))
  const [teams, setTeams] = useState(() => teamsProp ?? [])
  // "Domain Ekle" her kullanıcı seviyesinde (2026-09-18 ürün kararı) ama seçiciler yalnız yöneticiye açıktı:
  // USER takım/grup/etiket seçemediği için kayıt açamıyordu (2026-09-25 kullanıcı bildirimi). Artık ekleme
  // yetkisi alanları açar; takım listesi zaten üyesi olduğu takımlar (çağıran geçer), sunucu üyeliği doğrular.
  const fieldsEnabled = canManage || canWrite
  // Düzenlemede takım değişikliği TEAM_ADMIN ve USER için sunucuda YOK SAYILIR (updateInventory mevcut takımı
  // yazar; seçilen takımın bildirim grubu düşer, grup adı eski takımın altında yaratılır) ama ekran "Kaydedildi"
  // diyordu → kutu yalnız sunucunun takımı gerçekten yazdığı rolde açık (R4, 2026-09-25).
  // Yalnız takım erişim paylaşımıyla düzenlenen kayıt (2026-10-12): takım, bildirim grubu ve 7/24 kaydın takımında kalır —
  // sunucu bunların değişmesini reddeder (AdminController.requireSameInventoryRouting / takım aktarımı). Hangi çağıran
  // açarsa açsın (envanter, pano kartı, yüklenen sertifikalar) form kendisi kilitler.
  // inceleme 5: `routing_locked` = kaydı yalnız paylaşımla YAZABİLEN (kendi kapsamıyla görse bile) — sunucu kuralıyla aynı.
  const sharedOnly = mode === 'edit' && isRoutingLockedRow(record)
  // Paylaşan takıma YENİ kayıt (ekle / kopyala): kademe, bildirim grubu ve 7/24 varsayılanda kalır (sunucu farkı 403 ile reddeder)
  // Kopyala (inceleme 6): pano kartından açılan formun takım listesi paylaşım işaretini taşımayabilir — kaynak satır yalnız
  // paylaşımla yazılıyorsa (`routing_locked` / `shared_access`) ve takımı değişmediyse yeni kayıt da kilitli
  const routingLocked = sharedOnly || (mode !== 'edit' && (isGrantTeam(form.team_id, teams)
    || (mode === 'duplicate' && isRoutingLockedRow(record) && String(form.team_id) === String(record?.team_id))))
  useEffect(() => {
    if (mode !== 'edit' && routingLocked) setForm(prev => withRoutingDefaults(prev, INVENTORY_ROUTING_DEFAULTS))
  }, [mode, routingLocked])
  const nocConfirm = useNocSaveConfirm()   // kayıtta 7/24 onayı (2026-11-15)
  const teamPickable = mode === 'edit' ? (canMoveTeam && fieldsEnabled && !sharedOnly) : fieldsEnabled
  const [teamGroups, setTeamGroups] = useState([])   // seçili takımın "cert" grupları (sızıntısız, server-scoped)
  const [teamTags, setTeamTags] = useState([])   // takımın kullanımdaki etiketleri → TagInput önerileri (2026-09-22)
  const [platforms, setPlatforms] = useState([])   // Ayarlar → Platformlar kataloğu (aktifler); düzenlenen kayıttaki pasif kod da listede kalır
  useEffect(() => {
    let alive = true
    api.admin.listPlatforms().then(r => { if (alive) setPlatforms(r?.success ? (r.data || []) : []) }).catch(() => { if (alive) setPlatforms([]) })
    return () => { alive = false }
  }, [])
  const [saving, setSaving] = useState(false)
  const [msg, setMsg] = useState(null)
  const [errors, setErrors] = useState({})   // alan-bazlı hatalar (satır içi; özet `msg` alt çubukta yüzer)
  // Mükerrer alan adı (2026-09-28): 409 DOMAIN_EXISTS → { message, existing } — alt çubukta eylemli uyarı bandı
  const [conflict, setConflict] = useState(null)
  const [showDiag, setShowDiag] = useState(false)
  const [running, setRunning]   = useState(false)
  // Kaydetmenin ardından koşan OTOMATİK ilk kontrol (elle "Çalıştır"dan ayrı bayrak: ikisi
  // farklı düğmeleri kilitliyor ve şeridin metni aynı olsa da tetikleyicisi farklı).
  const [firstRun, setFirstRun] = useState(false)
  const [testing, setTesting] = useState(false)
  const [testResult, setTestResult] = useState(null)   // {status, issuer, not_after, days_remaining, ...} | {error}
  const [deleting, setDeleting] = useState(false)
  const contactsRef = useRef(null)
  // Karttaki "Sorumlu kişi yok" çipinden gelince (2026-09-20) form Sorumlu Ekipler bölümünde açılır.
  useEffect(() => {
    if (focus !== 'contacts') return
    const id = setTimeout(() => { try { contactsRef.current?.scrollIntoView({ block: 'start', behavior: 'smooth' }); contactsRef.current?.classList.add('is-focus-target') } catch { /* jsdom */ } }, 50)
    return () => clearTimeout(id)
  }, [focus])

  const isDuplicate = mode === 'duplicate'
  // Silme yetkisi (2026-10-22, UIM-14): izin (inventory.crud) VE kaydın sunucu bayrağı `can_delete` (yönetim kapsamı ya da
  // DELETE paylaşımı — üyelik / EDIT paylaşımı yetmez; sunucu requireInventoryDeleter). Bayrak yoksa (eski sunucu) rol
  // kuralı `canManage`. Envanter tablosu / çekmecesiyle AYNI ifade.
  const canDelete = usePermissions().canEdit('inventory.crud')
    && (record?.can_delete === true || (record?.can_delete == null && canManage))
  // Tanilama BASKA bir kapidan gecer (diagnostics.run/execute); test sonucundaki eylem, yetkisi
  // olmayan kullaniciya 403 alacagi bir dugme gostermesin.
  const canDiagnose = usePermissions().canExecute('diagnostics.run')
  // Kayıtlı alan adı: "Çalıştır" bunu kullanır (formdaki HENÜZ KAYDEDİLMEMİŞ değeri değil).
  const savedDomain = mode === 'edit' ? (record?.domain || null) : null

  // Takım listesi: InventoryManager kendi listesini geçer (ekstra istek yok); dashboard geçmez.
  useEffect(() => {
    if (teamsProp) { setTeams(teamsProp); return }
    let alive = true
    api.admin.getTeams().then(res => { if (alive && res?.success) setTeams(res.data) }).catch(() => { /* liste boş kalır; sunucu üyeliği doğrular */ })
    return () => { alive = false }
  }, [teamsProp])

  // Tek takımı olan kullanıcıda yeni kayıt o takımla açılır — seçilecek başka bir şey yok.
  useEffect(() => {
    if (mode === 'edit' || teams.length !== 1) return
    setForm(prev => (prev.team_id ? prev : { ...prev, team_id: String(teams[0].id) }))
  }, [mode, teams])

  // Seçili takımın "cert" gruplarını sunucudan getir (başka takım sızmaz).
  useEffect(() => {
    if (!form.team_id) { setTeamGroups([]); setTeamTags([]); return }
    let alive = true
    api.monitoring.listGroups(form.team_id, 'cert').then(r => { if (alive && r?.success) setTeamGroups(r.data || []) }).catch(() => { if (alive) setTeamGroups([]) })
    api.monitoring.listTags(form.team_id).then(r => { if (alive) setTeamTags(r?.success ? (r.data || []) : []) }).catch(() => { if (alive) setTeamTags([]) })
    return () => { alive = false }
  }, [form.team_id])

  function f(field, val) {
    setForm(prev => ({ ...prev, [field]: val }))
    if (msg) setMsg(null)
    // Alan adı ya da takım değişince çakışma bilgisi bayatlar (başka kayıt / başka hedef ekip)
    if (conflict && (field === 'domain' || field === 'team_id')) setConflict(null)
    if (errors[field]) setErrors(prev => { const n = { ...prev }; delete n[field]; return n })
  }

  // UG takımının adı (salt okunur satır): kayıttaki ad, yoksa takım listesinden; ikisi de yoksa "adı okunamayan takım".
  const ugTeamName = record?.ug_team_id != null
    ? (record.ug_team_name || teams.find(x => String(x.id) === String(record.ug_team_id))?.name || null)
    : null

  // Mükerrer bandının "aktar" hedefi: formda seçili ekip (düzenlemede kaydın ekibi). Liste dışıysa kayıttaki ad.
  const targetTeam = useMemo(() => {
    if (!form.team_id) return null
    const tm = teams.find(x => String(x.id) === String(form.team_id))
    return { id: tm?.id ?? form.team_id, name: tm?.name ?? record?.team_name ?? String(form.team_id) }
  }, [form.team_id, teams, record])

  // Meşgul evresi TEK yerde, başlıkta anlatılır (düğme metinleri sabit kalır — bkz. alt bar notu).
  const busyLabel = saving ? t('inv.saving') : firstRun ? t('inv.saveRunning')
    : testing ? t('inv.testing') : running ? t('inv.running') : null

  // Beklenen parmak izinin karşılaştırma tabanı: düzenlemede kayıttaki değer, ekle / kopyala'da boş (kopya bu alanı taşımaz)
  const storedFp = mode === 'edit' ? (record?.expected_fingerprint ?? '') : ''

  /** Kaydet öncesi: alan hatalarını işaretler, ilk hatayı döner (yoksa null). */
  function validate() {
    const e = fieldErrors(form, t, manual, storedFp)
    setErrors(e)
    return Object.values(e)[0] ?? null
  }

  /**
   * Test et — YAZILAN değerlerle canlı el sıkışması. KAYDETMEZ, alarm ÜRETMEZ.
   *
   * <p><b>Eskiden ne yapıyordu.</b> Doğrudan {@code DiagnosticsModal}'ı açıyordu, yani
   * başlıktaki "Tanılama" ile BİREBİR aynı iş: iki etiketli tek eylem. Sertifikanın kendisi
   * (veren / bitiş / kalan gün) hiç test edilmiyordu — oysa dokuz izleme formunun sözleşmesi
   * "yazılan değerlerle gerçek kontrolü koştur, sonucu FORMDA göster". Kod yorumu bu
   * sözleşmeye atıf yapıyordu ama davranış onu tutmuyordu.
   *
   * <p>Test, KAYDEDİLECEK olan değerlerin aynısıyla koşar (port / TLS modu / proxy / zaman
   * aşımı) — yoksa testin doğruladığı şey kaydedilen şey olmaz. Bu yüzden envanterden okuyan
   * {@code check-preview} kullanılamadı: henüz kaydedilmemiş bir kayıtta formdaki 8443'ü
   * görmez, 443'ün sertifikasını gösterirdi.
   */
  async function runTest() {
    if (!form.domain.trim()) { setErrors(prev => ({ ...prev, domain: t('inv.domainRequired') })); setMsg(t('inv.domainRequired')); return }
    setMsg(null); setTesting(true); setTestResult(null)
    let res = null
    try {
      res = await api.testCertificate({
        domain: form.domain.trim(),
        port: parseInt(form.port) || 443,
        tlsMode: form.tls_mode || null,
        useProxy: !!form.use_proxy,
        timeoutSeconds: form.timeout_seconds && Number(form.timeout_seconds) > 0
          ? Number(form.timeout_seconds) : null,
      })
    } catch (e) {
      res = { success: false, error: e?.message || String(e) }
    }
    setTesting(false)
    setTestResult(res?.success ? res.data : { status: 'error', error: res?.error || t('inv.testError') })
  }

  /**
   * Çalıştır — KAYITLI kaydın alan adıyla gerçek bir kontrol koşturur (kalıcı yazılır,
   * alarm üretebilir). Bilinçli olarak formdaki değeri KULLANMAZ: kaydedilmemiş bir adresle
   * kalıcı kontrol yazmak, kullanıcının istemediği sessiz bir yazma işlemi olurdu.
   *
   * <p>Bitince yalnız {@code onRefresh} (liste tazele) çağrılır — {@code onSaved} DEĞİL: çağıranlar onu
   * "kaydedildi → formu kapat" diye yorumluyor ve kullanıcının "kaydetmeden önce kontrol edeyim" diye
   * bastığı düğme yazdığı her şeyi onaysız düşürüyordu (A6 Y1). Form açık kalır, alanlar korunur.
   */
  async function runNow() {
    if (!savedDomain) return
    setRunning(true); setMsg(null)
    try {
      const res = await api.refreshCertificateHealth(savedDomain)
      if (res?.success) { toast.success(t('inv.runDone', savedDomain)); onRefresh?.() }
      else toast.error(res?.error || t('inv.runError'))
    } catch (e) {
      toast.error(e?.message || t('inv.runError'))
    } finally {
      setRunning(false)
    }
  }

  /** Sil — DELETE /admin/inventory/{id}: KALICI (2026-10-07) — kayıt, kontrol geçmişi, notlar, yüklenen sürümler ve türev
   *  Port/DNS izlemeleri gider, açık alarmlar kapanır. Başarıda kayıt "yakın zamanda silindi" işaretlenir: açık listeler
   *  (Envanter, Genel Bakış, Tüm Sertifikalar) kartı ANINDA düşürür, arka plan tazelemesi onu geri getirmez. */
  async function del() {
    if (!record?.id) return
    const ok = await showConfirm({
      title: t('inv.deleteTitle'),
      message: deleteConfirmMessage(t, record.domain),
      confirmText: t('inv.deleteConfirm'),
      cancelText: t('inv.deleteCancel'),
      variant: 'danger',
    })
    if (!ok) return
    setDeleting(true)
    try {
      const res = await api.admin.deleteInventory(record.id)
      if (res?.success) {
        markDeleted('cert', record.domain)
        toast.success(t('inv.deleted', record.domain)); onSaved?.(); onClose?.()
      }
      else toast.error(res?.error || t('inv.deleteError'))
    } catch (e) {
      toast.error(e?.message || t('inv.deleteError'))
    } finally {
      setDeleting(false)
    }
  }

  async function save() {
    const err = validate()
    if (err) {
      // Mesaj Kaydet düğmesinin hemen üstünde YÜZER (gövdeyi itmez, başa kaydırmaz): gözün zaten
      // olduğu yerde belirir ve form bir piksel oynamaz.
      setMsg(err)
      return
    }

    // Domain rename uyarısı — geçmiş veri taşıma onay isteği. YALNIZ edit'te: kopyada kaynak
    // domain zaten dolu geliyor ve kullanıcının onu değiştirmesi BEKLENEN akış.
    if (mode === 'edit' && record?.domain && form.domain.trim() !== record.domain) {
      const confirmed = await showConfirm({
        title: manual ? t('mcert.rename.title') : t('inv.renameTitle'),
        message: manual ? t('mcert.rename.message', record.domain, form.domain.trim()) : t('inv.renameMessage', record.domain, form.domain.trim()),
        confirmText: manual ? t('mcert.rename.confirm') : t('inv.renameConfirm'),
        cancelText: t('inv.cancel'),
        variant: 'prompt',   // yeniden adlandırma silme değildir: kalem ikonu, birincil ton (çöp kutusu değil)
      })
      if (!confirmed) return
    }

    // Kayıtta 7/24 onayı (2026-11-15): 7/24 bildirimi kapalıysa sorulur; Vazgeç → form açık kalır.
    const noc = await nocConfirm.ask({ type: 'SSL', monitorId: mode === 'edit' ? record?.id : null,
      nocNotify: form.noc_notify, locked: routingLocked })
    if (!noc) return
    if (noc.asked && noc.nocNotify) setForm((prev) => ({ ...prev, noc_notify: true }))

    setSaving(true)
    try {
      setMsg(null)
      const payload = {
        domain:             form.domain.trim(),
        port:               parseInt(form.port) || 443,
        owner:              form.owner,
        description:        form.description,
        // Sorumlu Ekipler — bilgilendirme alanlari; alarm YONLENDIRMESINE girmez.
        svc_mgmt_contact:   form.svc_mgmt_contact?.trim() || null,
        app_dev_contact:    form.app_dev_contact?.trim() || null,
        iis_admin_contact:  form.iis_admin_contact?.trim() || null,
        waf_admin_contact:  form.waf_admin_contact?.trim() || null,
        active:             form.active,
        team_id:            form.team_id ? Number(form.team_id) : null,
        // Bos = takim varsayilani -> takim adresi (zincirin kalani).
        // Anahtar SNAKE_CASE olmak ZORUNDA: uc @RequestBody CertificateInventory ile baglaniyor ve
        // Jackson spring.jackson.property-naming-strategy=SNAKE_CASE altinda calisiyor. camelCase
        // gonderilen anahtar SESSIZCE yok sayilir (bilinmeyen alan) -> deger null baglanir ve
        // updateInventory onu mevcut kaydin UZERINE yazar. Monitor uclari farkli: onlar
        // @RequestBody Map alip anahtari duz okuyor, orada camelCase DOGRU.
        notification_group_id: form.notification_group_id ? Number(form.notification_group_id) : null,
        // 7/24 izleme ekibi (2026-09-27) — yine SNAKE_CASE (varlığa bağlanan gövde; dokuz izleme ucu camelCase alır).
        // Sunucu yalnız gövdede GELEN anahtarı yazar; burada ikisi de her zaman gönderilir. [] → null = varsayılan gruplar.
        noc_notify:         noc.nocNotify,
        noc_group_ids:      nocGroupIdsBody(form.noc_group_ids),
        group_name:         form.group_name?.trim() || null,
        tags:               form.tags?.trim() || null,   // formda alan yoktu → düzenleme etiketleri SİLİYORDU (2026-09-18)
        // UG takımı formda DEĞİŞMEZ (H paketi 2026-11-26, sertifika B6): düzenlemede saklı değer + `ug_team_id_unchanged`
        // gider (yeni sunucu yok sayar, sürüm geçişinde eski pod aynısını yazar — UG korunur). Eski form her kayıtta null
        // gönderiyordu → içe aktarmayla atanmış UG takımı sıradan bir düzenlemeyle sessizce düşüyordu. Oluşturmada yok.
        ...ugTeamPatch(record?.ug_team_id, { edit: mode === 'edit' }),
        external_vendor:    form.external_vendor,
        action_required:    form.action_required,
        openshift:          form.openshift,
        ssl_pinning:        form.ssl_pinning,
        internal_cert:      form.internal_cert,
        jks_keystore:       form.jks_keystore,
        server_update:      form.server_update,
        netscaler:          form.netscaler,
        waf_enabled:        form.waf_enabled,
        in_use:             form.in_use,
        ev_certificate:     form.ev_certificate,
        transferred_to_sy:  form.transferred_to_sy,
        use_proxy:          form.use_proxy,
        tls_mode:           form.tls_mode || null,
        // BOŞ = global ayar. 0/negatif GÖNDERİLMEZ: sunucu onu geçersiz sayıp global'e
        // düşüyor, ama burada da elemek "kaydettim ama olmadı" turunu engelliyor.
        timeout_seconds:    form.timeout_seconds && Number(form.timeout_seconds) > 0
                              ? Number(form.timeout_seconds) : null,
        // Kontrol sıklığı (2026-09-12): BOŞ = genel saatlik zamanlama; sunucu 1/6/12/24/168 dışını null sayar.
        check_interval_hours: form.check_interval_hours ? Number(form.check_interval_hours) : null,
        purchased_by:       form.purchased_by || null,
        platform:           form.platform || null,
        platform_detail:    form.platform_detail?.trim() || null,
        change_description: form.change_description || null,
        // Beklenen parmak izi (H paketi 2026-11-26, sertifika B2): DEĞİŞTİYSE boş → null temizler, dolu → normalize (büyük
        // harf, ayraçsız); düzenlemede DEĞİŞMEDİYSE saklı ham değer + `expected_fingerprint_unchanged` (sürüm geçişinde eski
        // pod anahtar yoksa siliyordu). Manuel kayıtta ağ alanı — hiç gitmez.
        ...(manual ? {} : expectedFingerprintPatch(form.expected_fingerprint, storedFp, { edit: mode === 'edit' })),
        expected_subject:    form.expected_subject || null,
        tier:               form.tier ? Number(form.tier) : null,
        // Veri hassasiyeti (G3): iş verisi — paylaşımla (EDIT) yazan da değiştirebilir; '' = belirtilmemiş (null)
        data_sensitivity:   form.data_sensitivity || null,
      }
      const res = mode === 'edit'
        ? await api.admin.updateInventory(record.id, payload)
        : await api.admin.addInventory(payload)
      setSaving(false)
      if (res?.success) {
        noc.done(res.data?.id)
        toast.success(t('inv.saved'))
        if ((res.alertsClosed ?? 0) > 0) {
          toast.success(t('inv.deactivatedAlerts', res.alertsClosed))
        }
        // ── Kaydetmenin ARDINDAN otomatik ilk kontrol ────────────────────────────────────
        // Yeni eklenen domain, zamanlayıcı sırası gelene kadar kartta "kontrol edilmedi" diye
        // duruyordu; kullanıcı kaydedip ayrıca ▶'ye basmak zorundaydı. Düzenlemede de gerekli:
        // port / TLS modu / proxy değişince saklanan son sonuç ARTIK O AYARIN sonucu değil.
        //
        // Elle "Çalıştır" ile AYNI uç (`refreshCertificateHealth`) — ikinci bir kontrol yolu
        // üretilmiyor. Beklenir (fire-and-forget değil): sonucu görmeden kapatmak, kartın bir
        // an "kontrol edilmedi" gösterip sonra sessizce değişmesi demekti.
        //
        // Kontrol düşerse KAYIT YİNE BAŞARILIDIR: ayrı bir bildirimle söylenir, form kapanır.
        // Aksi hâlde ağ hatası kullanıcıya "kaydedilmedi" gibi görünürdü.
        // Sunucunun kaydettiği ad (küçük harfe çevrilmiş); yanıtta yoksa formdaki.
        const savedNow = (typeof res.data?.domain === 'string' && res.data.domain.trim()) || form.domain.trim()
        // Az önce silinen bir ad yeniden eklendi / ada taşındı: "yakın zamanda silindi" işareti kalkar, kayıt hemen görünür.
        unmarkDeleted('cert', savedNow)
        // Ad değişti (2026-10-08): eski adı tutan yüzeyler (açık sertifika penceresi, Manuel Sertifikalar, Envanter) yeni
        // ada geçer — yoksa pencere eski adla Sağlık / Kontrol geçmişi isteyip 404 alıyordu. Kontrolü BEKLEMEDEN yayılır.
        if (mode === 'edit' && record?.domain) announceInventoryRenamed(record.domain, savedNow)
        // Manuel kayıt: canlı ilk kontrol yok (ağda adres yok) — kayıt bitti, form kapanır.
        if (manual) { onSaved?.(res, savedNow); return }
        setFirstRun(true)
        let chk = null
        try { chk = await api.refreshCertificateHealth(savedNow) } catch (e) { chk = { success: false, error: e?.message } }
        setFirstRun(false)
        if (!chk?.success) toast.error(t('inv.saveRunFailed', chk?.error || '—'))
        onSaved?.(res, savedNow)
      } else if (domainConflictOf(res)) {
        // Mükerrer alan adı (2026-09-28): ham bildirim yerine alt çubukta EYLEMLİ uyarı bandı — kaydın sahibi ekip
        // (rozet → üyeler), kaydı görüntüle, aktar / geri yükle / aktarım talebi. Alan kutusu kısa iletiyle işaretlenir.
        setErrors(prev => ({ ...prev, domain: t('inv.duplicateDomain') }))
        setMsg(null)
        setConflict(domainConflictOf(res))
      } else if (res?.status === 409) {
        // Mükerrer alan adı (2026-09-27): SATIR İÇİ — alan adı kutusunun altında + alt çubuğun üstündeki bantta.
        // Sunucunun iletisi daha bilgili ("silinmişse çöp kutusundan geri yükleyin") — varsa o gösterilir.
        const dup = res?.error || t('inv.duplicateDomain')
        setErrors(prev => ({ ...prev, domain: dup }))
        setMsg(dup)
      } else {
        // Formda alanı olan sunucu alan hatası (400 VALIDATION_FAILED + field — beklenen parmak izi) ALANIN ALTINDA; diğer
        // sunucu hataları → tek bildirim (toast). Modal AÇIK kalır.
        const fe = serverFieldErrors(res, (name) => (SERVER_FIELD_KEYS.has(name) ? name : null))
        if (fe) {
          setErrors(prev => ({ ...prev, ...fe }))
          setMsg(Object.values(fe)[0])
          focusFormError(fe)
        } else toast.error(res?.error || t('inv.saveError'))
      }
    } finally {
      setSaving(false)
    }
  }

  return (
    <>
      {/* Pencere: monitoring/MonitorForm'un MonitorFormModal'ı (ui/ModalShell → shadcn Dialog) — dokuz izleme formuyla
          AYNI sözleşme: başlık + alt çubuk sabit, yalnız gövde kayar, "devamı için kaydırın" ipucu, örtü tıklaması ve
          Escape KAPATMAZ (girilen veri kaybolmasın; kapatma İptal ve X). Meşgul evresi ("Kaydediliyor… / İlk kontrol
          koşuyor… N sn") BAŞLIKTA — alt çubuktaki düğme metinleri sabit, hiçbir düğme kaymaz (2026-09-19). */}
      <MonitorFormModal onClose={onClose} icon={ShieldCheck} width={860}
        title={mode === 'edit' ? t('inv.editTitle') : t('inv.addTitle')}
        duplicate={isDuplicate} busy={saving || firstRun} busyLabel={busyLabel}
        footer={<>
          {/* Mükerrer alan adı bandı — alt çubuğun ÜSTÜNDE, gözün olduğu yerde; uzun içerik kendi içinde kayar. */}
          {conflict && (
            <div data-slot="inv-form-conflict" className="max-h-[45dvh] w-full overflow-y-auto">
              <DomainConflictBanner conflict={conflict} targetTeam={targetTeam}
                onDismiss={() => setConflict(null)} onLeave={onClose}
                onResolved={(out) => { setConflict(null); onSaved?.({ success: true, data: out.record }, out.domain, { open: true, record: out.record }) }} />
            </div>
          )}
          {/* Doğrulama mesajı alt çubuğun ÜSTÜNDE yüzer (gövdeyi itmez, başa kaydırmaz) — gözün olduğu yerde. */}
          {msg && (
            <div data-slot="inv-form-float" className="w-full">
              <AlertBanner tone="danger" role="alert" className="mb-0" onDismiss={() => setMsg(null)} dismissLabel={t('app.close')}>{msg}</AlertBanner>
            </div>
          )}
          {/* Test sonucu — kontrol YAZILAN değerlerle koşar ve sonucu FORMDA gösterir (modal açmaz, kayıt bırakmaz).
              Başarısızlıkta "Tanılama" eylemi burada: "neden başarısız" sorusunun cevabı, form kapanmadan. */}
          {testResult && (
            <div data-slot="inv-form-test" className="max-h-[30dvh] w-full overflow-y-auto">
              <AlertBanner className="mb-0"
                tone={testResult.status === 'error' ? 'danger'
                  : testResult.status === 'warning' ? 'warning' : 'success'}
                title={testResult.status === 'error' ? t('inv.testFailed')
                  : testResult.status === 'warning' ? t('inv.testExpiring') : t('inv.testValid')}
                actions={testResult.status === 'error' && canDiagnose
                  ? <Button variant="secondary" size="sm" onClick={() => setShowDiag(true)}>
                      {t('inv.diagnose')}
                    </Button>
                  : null}>
                {testResult.status === 'error'
                  ? (testResult.error || t('inv.testError'))
                  : (
                    <>
                      {testResult.issuer && <>{t('inv.testIssuer')}: <b>{testResult.issuer}</b> · </>}
                      {t('inv.testExpiry')}: <b>{formatDateOnly(testResult.not_after)}</b>
                      {testResult.days_remaining != null && <> · {t('inv.testDaysLeft', testResult.days_remaining)}</>}
                    </>
                  )}
                {/* "Hangi portu, nasıl denedin" — testin kaydedilecek değerlerle koştuğunun kanıtı. */}
                <div className="mt-1 text-xs text-muted-foreground">
                  {t('inv.testRanWith', testResult.port ?? (Number(form.port) || 443),
                    testResult.via === 'proxy' ? t('inv.testViaProxy') : t('inv.testViaDirect'))}
                </div>
              </AlertBanner>
            </div>
          )}
          {/* Alt çubuk — dokuz izleme formunun KANONİK düzeni: [Test et (solda)] … [Çalıştır] [Sil] [İptal] [Kaydet].
              Düğme METİNLERİ SABİT: evre başlıktaki şeritte; düğme kilitli + aria-busy. */}
          <div data-slot="inv-form-actions" className="flex w-full flex-wrap items-center justify-end gap-2">
            {!manual && (
              <Button variant="secondary" className="mr-auto" onClick={runTest}
                disabled={testing || !form.domain.trim()} aria-busy={testing || undefined}>
                <FlaskConical size={14} />{t('inv.test')}
              </Button>
            )}
            {/* Çalıştır ve Sil YALNIZ kayıtlı kayıtta: yeni/kopya modunda henüz ortada bir kayıt yok. Manuel kayıtta
                "Yeniden değerlendir" (aynı uç; sunucu ağsız değerlendirir). */}
            {savedDomain && (
              <Button variant="secondary" className={manual ? 'mr-auto' : undefined} onClick={runNow} disabled={running} aria-busy={running || undefined}
                title={manual ? t('mcert.reevaluateTitle', savedDomain) : t('inv.runTitle', savedDomain)}>
                <RefreshCw size={14} />{manual ? t('mcert.reevaluate') : t('inv.run')}
              </Button>
            )}
            {savedDomain && canDelete && (
              <Button variant="destructive" onClick={del} disabled={deleting}>
                <Trash2 size={14} />{t('inv.delete')}
              </Button>
            )}
            <Button variant="secondary" onClick={onClose} disabled={saving || firstRun}>{t('inv.cancel')}</Button>
            <Button onClick={save} aria-busy={(saving || firstRun) || undefined}
              disabled={saving || firstRun || !form.domain.trim() || !form.team_id}>
              {t('inv.save')}
            </Button>
          </div>
        </>}>
        {isDuplicate && <AlertBanner tone="info" icon={Copy}>{t('inv.duplicateHint')}</AlertBanner>}
        {manual && (
          <div data-slot="inv-form-manual">
            <AlertBanner tone="info" icon={FileUp} title={t('mcert.form.title')}>{t('mcert.form.body')}</AlertBanner>
          </div>
        )}

        <FormGrid>
          {/* ── 1. Kimlik (2026-09-27 gruplama): aktif · alan adı · port · açıklama ── */}
          <SectionHeader icon={Globe} label={t('inv.sectionIdentity')} />

          <CheckField full checked={form.active} onCheckedChange={(v) => f('active', v)} label={t('inv.formActive')} />

          {manual ? (
            // Manuel kayıt: takip adı envanter anahtarıdır ve DÜZENLENEBİLİR (2026-10-07). Değişirse sunucu son durumu,
            // geçmiş değerlendirmeleri, alarmları ve notları yeni ada taşır; sürümler kayıt kimliğine bağlı olduğundan kalır.
            <FormField label={t('mcert.key.label')} hint={t('mcert.form.keyHint')} required error={errors.domain} full>
              {({ id, describedBy, invalid }) => (
                <Input id={id} aria-describedby={describedBy} aria-invalid={invalid} value={form.domain}
                  onChange={e => f('domain', e.target.value)} className="font-mono" autoComplete="off" spellCheck={false}
                  onBlur={() => { const k = trackingKeyError(form.domain.trim()); if (k) setErrors(prev => ({ ...prev, domain: t(k) })) }} />
              )}
            </FormField>
          ) : (
            <>
              <FormField label={t('inv.formDomain')} required error={errors.domain}>
                {({ id, describedBy, invalid }) => (
                  <Input id={id} aria-describedby={describedBy} aria-invalid={invalid} value={form.domain}
                    onChange={e => f('domain', e.target.value)} placeholder={t('inv.formDomainPh')} autoFocus={isDuplicate}
                    autoComplete="off" spellCheck={false}
                    onBlur={() => { if (domainLooksInvalid(form.domain)) setErrors(prev => ({ ...prev, domain: t('inv.domainInvalid') })) }} />
                )}
              </FormField>
              <FormField label={t('inv.formPort')}>
                {({ id }) => <Input id={id} type="number" inputMode="numeric" value={form.port} onChange={e => f('port', e.target.value)} />}
              </FormField>
            </>
          )}

          <FormField label={t('inv.formDesc')} full>
            {({ id }) => (
              <Input id={id} value={form.description ?? ''} maxLength={500} placeholder={t('inv.formDescPh')}
                onChange={e => f('description', e.target.value)} disabled={!fieldsEnabled} />
            )}
          </FormField>

          {/* ── 2. Sahiplik ve sorumlular: takım · satın alan · dört sorumlu ekip ── */}
          <div ref={contactsRef} className="sm:col-span-2" data-testid="contacts-anchor" />
          <SectionHeader icon={Users} label={t('inv.sectionOwnership')} />

          <FormField label={t('inv.formTeam')} required error={errors.team_id}>
            {({ id }) => (
              <SearchableSelect
                id={id}
                value={form.team_id}
                onChange={v => f('team_id', v)}
                placeholder={t('inv.selectTeam')}
                disabled={!teamPickable}
                searchThreshold={2}
                options={[
                  { value: '', label: t('inv.selectTeam') },
                  ...teams.map(team => ({ value: team.id, label: team.name })),
                  // Kayıtlı takım listede yoksa (paylaşımla düzenlenen kayıt) adıyla görünür — çıplak kimlik değil
                  ...(mode !== 'add' && record?.team_id != null && !teams.some(x => String(x.id) === String(record.team_id))
                    ? [{ value: record.team_id, label: record.team_name || String(record.team_id) }] : []),
                ]}
              />
            )}
          </FormField>

          {/* UG takımı (H paketi 2026-11-26, sertifika B6): bu form UG'yi DEĞİŞTİRMEZ ve göndermez (sunucu saklananı korur);
              varsa salt okunur satır olarak görünür ki kullanıcı ortak takımın varlığını bilsin. */}
          {mode === 'edit' && record?.ug_team_id != null && (
            <div data-slot="inv-form-ug" className="flex min-w-0 flex-col gap-1 text-sm sm:col-span-2">
              <span className="flex min-w-0 flex-wrap items-center gap-x-2 gap-y-1">
                <span className="font-semibold">{t('inv.formUgLine')}</span>
                {ugTeamName
                  ? <TeamBadge teamId={record.ug_team_id} teamName={ugTeamName} static wrap />
                  : <span data-slot="inv-form-ug-unnamed" className="text-muted-foreground">{t('inv.formUgUnnamed')}</span>}
              </span>
              <span className="text-xs text-muted-foreground [overflow-wrap:anywhere]">{t('inv.formUgReadonly')}</span>
            </div>
          )}

          <FormField label={t('inv.formPurchasedBy')}>
            {({ id }) => <Input id={id} value={form.purchased_by} onChange={e => f('purchased_by', e.target.value)} />}
          </FormField>

          <FormHint>{t('inv.contactsHint')}</FormHint>
          {CONTACT_FIELDS.map(({ key, labelKey }) => (
            <FormField key={key} label={t(labelKey)}
              hint={looksLikeBrokenEmail(form[key]) ? t('inv.contactsWarn') : undefined} hintTone="warn">
              {({ id, describedBy }) => (
                <Input id={id} aria-describedby={describedBy} value={form[key] ?? ''} maxLength={300}
                  placeholder={t('inv.contactsPh')} autoComplete="off"
                  onChange={e => f(key, e.target.value)} />
              )}
            </FormField>
          ))}

          {/* ── 3. Platform, kritiklik ve kontrol ── */}
          <SectionHeader icon={Server} label={t('inv.sectionPlatform')} />

          {/* Platform (2026-09-22, kullanıcı isteği): site nerede koşuyor — sertifikayı KİM/NEREYE kuracak sorusunun cevabı.
              Seçici + ayrıntı tek hücrede. Katalog Ayarlar → Platformlar; kayıttaki kod pasife alınmışsa yine seçili görünür. */}
          <FormField label={t('inv.formPlatform')} hint={t('inv.formPlatformHint')}>
            {({ id, describedBy }) => (
              <div className="flex min-w-0 flex-col gap-1.5">
                <SearchableSelect id={id} value={form.platform || ''} onChange={v => f('platform', v)} searchThreshold={6} disabled={!fieldsEnabled}
                  options={[{ value: '', label: t('inv.platformNone') },
                    ...platforms.map(p => ({ value: p.code, label: p.name, title: p.description || undefined, hint: p.description || undefined })),   // açıklama: satır altı + tooltip (kullanıcı isteği)
                    ...(form.platform && !platforms.some(p => p.code === form.platform) ? [{ value: form.platform, label: form.platform }] : [])]} />
                <Input className="h-8" value={form.platform_detail} onChange={e => f('platform_detail', e.target.value)} maxLength={160}
                  placeholder={t('inv.formPlatformDetailPh')} aria-label={t('inv.formPlatformDetail')} aria-describedby={describedBy} disabled={!fieldsEnabled} />
              </div>
            )}
          </FormField>

          <FormField label={t('inv.formTier')}>
            {({ id }) => (
              <SearchableSelect
                id={id}
                value={form.tier ?? ''}
                onChange={v => f('tier', v ? Number(v) : null)}
                disabled={routingLocked}
                options={[
                  { value: '', label: t('inv.tierNone') },
                  { value: '1', label: t('inv.tier1') },
                  { value: '2', label: t('inv.tier2') },
                  { value: '3', label: t('inv.tier3') },
                  { value: '4', label: t('inv.tier4') },
                ]}
              />
            )}
          </FormField>

          {/* Veri hassasiyeti (kuantum paket G3): HNDL önceliğinin girdisi; yönlendirme değil, paylaşım kilidinde açık */}
          <FormField label={t('inv.formDataSensitivity')} hint={t('inv.formDataSensitivityHint')} error={errors.data_sensitivity} name="data_sensitivity">
            {({ id }) => (
              <SearchableSelect
                id={id}
                value={form.data_sensitivity || ''}
                onChange={v => f('data_sensitivity', v || '')}
                disabled={!fieldsEnabled}
                options={[
                  { value: '', label: t('pqc.sens.none') },
                  ...DATA_SENSITIVITIES.map(code => ({ value: code, label: t(`pqc.sens.${code}`), hint: t(`pqc.sens.${code}.hint`) })),
                ]}
              />
            )}
          </FormField>

          {/* Ağa özgü alanlar (sıklık · TLS kipi · zaman aşımı · vekil) — manuel kayıtta yok (2026-10-06) */}
          {!manual && (<>
          <FormField label={t('inv.formInterval')} hint={t('inv.formIntervalHint')}>
            {({ id }) => (
              <SearchableSelect
                id={id}
                value={form.check_interval_hours}
                onChange={v => f('check_interval_hours', v)}
                options={[
                  { value: '',    label: t('inv.intervalInherit') },
                  { value: '1',   label: t('inv.interval1h') },
                  { value: '6',   label: t('inv.interval6h') },
                  { value: '12',  label: t('inv.interval12h') },
                  { value: '24',  label: t('inv.interval24h') },
                  { value: '168', label: t('inv.interval168h') },
                ]}
              />
            )}
          </FormField>

          <FormField label={t('inv.formTlsMode')}>
            {({ id }) => (
              <SearchableSelect
                id={id}
                value={form.tls_mode}
                onChange={v => f('tls_mode', v)}
                options={[
                  { value: '',        label: t('inv.tlsModeInherit') },
                  { value: 'browser', label: t('inv.tlsModeBrowser') },
                  { value: 'default', label: t('inv.tlsModeDefault') },
                ]}
              />
            )}
          </FormField>

          <FormField label={t('inv.formTimeout')} hint={t('inv.formTimeoutHint')}>
            {({ id, describedBy }) => (
              <Input id={id} aria-describedby={describedBy} type="number" min="1" max="60" inputMode="numeric"
                value={form.timeout_seconds}
                placeholder={t('inv.formTimeoutPlaceholder')}
                onChange={e => f('timeout_seconds', e.target.value)} />
            )}
          </FormField>

          {/* Vekil anahtarı (2026-09-22, kullanıcı isteği): sertifika kontrolünün yolunu belirleyen tercih AÇIK/KAPALI anahtarı
              (shadcn Switch). Bayrak listesi (INVENTORY_FLAGS) değişmez — dışa aktarım/e-posta/backend senkronu aynı kalır. */}
          <FormField label={t('inv.formUseProxy')} hint={t('inv.formUseProxyHint')}>
            {({ id, describedBy }) => (
              <div className="flex h-9 items-center gap-2.5">
                <Switch id={id} aria-describedby={describedBy} checked={!!form.use_proxy} onCheckedChange={(on) => f('use_proxy', on)} />
                <span data-slot="inv-proxy-state" className={cn('text-sm font-semibold', form.use_proxy ? 'text-primary' : 'text-muted-foreground')}>
                  {form.use_proxy ? t('mon.proxy.on') : t('mon.proxy.off')}
                </span>
              </div>
            )}
          </FormField>

          {/* Beklenen parmak izi (H paketi 2026-11-26, sertifika B2): görünür, düzenlenebilir, temizlenebilir. Yalnız değişince
              gönderilir; biçim (SHA-256, 64 onaltılık) yalnız değişen değerde denetlenir. Dağıtım tamamlanınca sunucu temizler. */}
          <FormField name="expected_fingerprint" full label={t('inv.formFP')} hint={t('inv.formFPHint')}
            error={errors.expected_fingerprint}>
            {({ id, describedBy, invalid }) => (
              <div className="flex min-w-0 items-start gap-2">
                <Input id={id} aria-describedby={describedBy} aria-invalid={invalid} value={form.expected_fingerprint ?? ''}
                  onChange={e => f('expected_fingerprint', e.target.value)} placeholder={t('inv.formFPPh')}
                  maxLength={FP_RAW_MAX} autoComplete="off" spellCheck={false} disabled={!fieldsEnabled}
                  data-slot="inv-form-fp" className="min-w-0 flex-1 font-mono text-xs"
                  onBlur={() => {
                    if (fingerprintChanged(form.expected_fingerprint, storedFp) && fingerprintProblem(form.expected_fingerprint)) {
                      setErrors(prev => ({ ...prev, expected_fingerprint: t('inv.fpInvalid') }))
                    }
                  }} />
                {!!String(form.expected_fingerprint ?? '').trim() && fieldsEnabled && (
                  <Button type="button" variant="outline" size="sm" data-slot="inv-form-fp-clear"
                    className="shrink-0 pointer-coarse:h-10" aria-label={t('inv.formFPClearAria')}
                    onClick={() => f('expected_fingerprint', '')}>
                    {t('inv.formFPClear')}
                  </Button>
                )}
              </div>
            )}
          </FormField>
          </>)}

          {/* ── 4. Gruplama ve bildirim: grup · bildirim grubu · etiketler (öneriler takımın mevcut değerlerinden) ── */}
          <SectionHeader icon={FolderOpen} label={t('inv.sectionGrouping')} />

          <FormField label={t('inv.formGroup')} required error={errors.group_name}>
            {({ id }) => (
              <SearchableSelect
                id={id}
                value={form.group_name}
                onChange={v => f('group_name', v)}
                placeholder={t('inv.noGroup')}
                disabled={!fieldsEnabled || !form.team_id}
                creatable
                onCreate={() => {}}
                searchThreshold={2}
                options={[
                  { value: '', label: t('inv.noGroup') },
                  ...teamGroups.map(g => ({ value: g.name, label: g.name })),
                ]}
              />
            )}
          </FormField>

          {/* NotificationGroupSelect kendi <label>'ını çizer — LabelSlot ona dikey alan düzenini verir. */}
          <LabelSlot>
            <NotificationGroupSelect
              teamId={form.team_id}
              value={form.notification_group_id}
              onChange={v => f('notification_group_id', v)}
              disabled={!fieldsEnabled || routingLocked}
            />
          </LabelSlot>
          {routingLocked && (
            <p data-slot="inv-routing-locked" className="flex items-start gap-1.5 text-xs text-muted-foreground sm:col-span-2">
              <Lock size={13} aria-hidden="true" className="mt-0.5 shrink-0" />
              <span className="min-w-0 [overflow-wrap:anywhere]">{t('access.routingLockedInv')}</span>
            </p>
          )}

          {/* 7/24 izleme ekibine bildir (2026-09-27) — dokuz izleme formuyla ORTAK alan (tür SSL). */}
          <NocNotifyField type="SSL" checked={form.noc_notify} groupIds={form.noc_group_ids} canOpenSettings={canOpenSettings}
            disabled={!fieldsEnabled || routingLocked}
            onChange={(patch) => {
              if ('nocNotify' in patch) f('noc_notify', patch.nocNotify)
              if ('nocGroupIds' in patch) f('noc_group_ids', patch.nocGroupIds)
            }} />

          {/* Etiketler — zorunlu (2026-09-18); öneriler takımın kullanımdaki etiketleri. */}
          <FormSection title={t('inv.formTags')} required hint={t('inv.tagsHint')}>
            <TagInput value={form.tags} onChange={v => f('tags', v)} disabled={!fieldsEnabled} placeholder={t('mon.tagsPlaceholder')} suggestions={teamTags} />
            {errors.tags && <p data-slot="field-error" className="m-0 text-xs text-destructive">{errors.tags}</p>}
          </FormSection>

          {/* ── 5. Operasyonel Bilgiler ── (eski Evet/Hayır düğme çifti → shadcn Switch; açık = Evet) */}
          <SectionHeader icon={ToggleRight} label={t('inv.sectionOps')} />
          <div data-slot="inv-flags-grid" className="grid grid-cols-1 gap-x-4 gap-y-1 sm:col-span-2 sm:grid-cols-2">
            {INVENTORY_FLAGS.filter(({ key }) => key !== 'use_proxy').map(({ key, labelKey }) => (   /* vekil: Platform bölümünde anahtar */
              <FlagSwitch key={key} label={t(labelKey)} checked={!!form[key]} onChange={v => f(key, v)} />
            ))}
          </div>

          {/* ── 6. Notlar ── Editör bilerek <label> ile SARILMAZ. MDEditor, görünen <pre> katmanının üstüne metni şeffaf,
              mutlak konumlu bir <textarea> koyar; bir <label> atası form alanı CSS'ini sızdırıp o overlay'e OPAK arka plan
              verince <pre> tamamen örtülüyor ve kutu BOŞ görünüyordu. Field, etiketi htmlFor ile ayrı kurar — bağ korunur.
              Kopyala, editörün KENDİ araç çubuğunda (kullanıcı seçimi 2026-09-22). */}
          <SectionHeader icon={NotebookPen} label={t('inv.drawerNotes')} />
          <FormField label={t('inv.formChangeDesc')} full>
            {({ id }) => (
              <div className="md-editor-box" data-color-mode={isDark ? 'dark' : 'light'}>
                {/* highlight: yazarken markdown kaynağı renkli (kütüphane varsayılanı highlightEnable=true, `common` girişi) */}
                <LazyMdEditor highlight
                  value={form.change_description}
                  onChange={(v) => f('change_description', v ?? '')}
                  preview="edit"
                  height={260}
                  visibleDragbar={false}
                  extraCommands={(mdCommands) => [copyCommand, mdCommands.divider, mdCommands.codeEdit, mdCommands.codePreview, mdCommands.fullscreen]}
                  textareaProps={{ id }}
                />
              </div>
            )}
          </FormField>
        </FormGrid>
        {nocConfirm.dialog}
      </MonitorFormModal>
      {/* Tanılama YAZILAN değerle koşar — kaydetmeden deneme. */}
      {showDiag && (
        <DiagnosticsModal domain={form.domain.trim()} port={Number(form.port) || 443}
          onClose={() => setShowDiag(false)} />
      )}
    </>
  )
}

/**
 * Domain'den kaydı çözen sarmalayıcı — dashboard kartında envanter ID'si YOK (sertifikalar
 * domain-anahtarlı). Kayıt bulunamazsa (silinmiş / yetki kapsamı dışı) BOŞ FORM AÇILMAZ:
 * kullanıcı doldurup kaydeder ve mükerrer bir envanter kaydı doğardı.
 *
 * Yetki propları (R4, 2026-09-25): eskiden hiçbiri geçmiyordu, formun `canManage=true` varsayılanı yüzünden
 * pano yolunda HERKES için takım kutusu açıktı. Burada varsayılanlar KAPALI; `canWrite` verilmezse matristen
 * (inventory.crud/edit) okunur — sarmalayıcı PermissionsProvider'ın içinde çizilir, App gövdesi değil.
 */
export function InventoryFormModalForDomain({ domain, mode = 'edit', onClose, onSaved, onRefresh, focus = null,
                                              canManage = false, canWrite, canMoveTeam = false, canOpenSettings = false }) {
  const t = useT()
  const toast = useToast()
  const matrixCanWrite = usePermissions().canEdit('inventory.crud')
  const [record, setRecord] = useState(null)
  const [loading, setLoading] = useState(true)

  useEffect(() => {
    let alive = true
    setLoading(true)
    api.admin.getInventoryByDomain(domain)
      .then(res => {
        if (!alive) return
        if (res?.success && res.data) { setRecord(res.data); setLoading(false) }
        else { toast.error(t('inv.notFoundForDomain', domain)); onClose?.() }
      })
      .catch(() => { if (alive) { toast.error(t('inv.loadError')); onClose?.() } })
    return () => { alive = false }
  }, [domain])   // eslint-disable-line react-hooks/exhaustive-deps

  if (loading || !record) {
    return (
      <ModalShell open onClose={onClose} title={mode === 'edit' ? t('inv.editTitle') : t('inv.addTitle')} size="lg">
        <LoadingBlock label={t('modal.loading')} fullWidth />
      </ModalShell>
    )
  }
  return <InventoryFormModal mode={mode} record={record} onClose={onClose} onSaved={onSaved} onRefresh={onRefresh} focus={focus}
    canManage={canManage} canWrite={canWrite ?? matrixCanWrite} canMoveTeam={canMoveTeam} canOpenSettings={canOpenSettings} />
}
