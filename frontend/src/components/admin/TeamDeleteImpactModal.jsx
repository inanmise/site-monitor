import { useState, useEffect, useId } from 'react'
import { Trash2, ArrowRightLeft, CirclePause } from 'lucide-react'
import { api } from '../../api/client'
import { useT } from '../../i18n/index.jsx'
import { useToast } from '../ui/Toast.jsx'
import ModalShell from '../ui/ModalShell.jsx'
import SearchableSelect from '../ui/SearchableSelect.jsx'
import AlertBanner from '../ui/AlertBanner.jsx'
import { LoadingBlock } from '../ui/Progress.jsx'
import { Button } from '@/components/shadcn/button'
import { Card, CardTitle } from '@/components/shadcn/card'
import { Label } from '@/components/shadcn/label'
import { plural } from './forwards/alertForwardModel.js'

// ug_domains: UG olarak bağlı kayıtlar (2026-09-28). te_channels / te_templates / maintenance_windows (20.165.1, ADMIN-1):
// takımın BELGELERİ — kanal raporları, şablon kütüphanesi, süren / yaklaşan bakım pencereleri silmeyi ENGELLER, "Taşı" taşır
// (eskiden etki listesinde yoktu; silinen takımın kanal raporları saklama temizliğinde kalıcı siliniyordu). Eski sunucu
// göndermezse bölüm çizilmez (bugünkü davranış). dbq_connections / dbq_templates (2026-10-31, O2): veritabanı sorgu
// izlemesinin kayıtlı bağlantıları ve sorgu şablonları da takım belgesidir — silmeyi engeller, "Taşı" izlemelerle taşır.
const SECTIONS = ['domains', 'ug_domains', 'monitors', 'users', 'contacts', 'groups', 'te_channels', 'te_templates', 'maintenance_windows',
  'dbq_connections', 'dbq_templates']

/** Taşıma özeti (2026-10-22, FE-8): sunucunun saydığı HER taşınan şey, sıfırlar yazılmaz — yalnız kanalı / şablonu / bakım
 *  penceresi olan takımda "0 domain, 0 izleme, 0 kullanıcı" yanlış izlenimi kalkar. Bilinmeyen anahtar yok sayılır. */
// team_guides / team_guides_kept (İ3 inceleme #11, 2026-12-03): taşınan takım × aile çalışma kılavuzları; hedefte aynı
// türün kılavuzu olduğu için TAŞINMAYANLAR (hedefinki kalır — yazılmış metin ezilmez).
// alert_forwards / alert_forwards_removed / alert_forwards_paused (2026-11-05/06): taşınan alarm iletimleri; kaldırılanlar (bu
// takıma gelen ya da hedef takıma giden — hedefin kendisine iletim olamaz); kapsamı "tüm izlemeler" / "seçilen türler" olduğu
// için taşınınca DURAKLATILANLAR (hedef takımın bütün izlemelerini kapsardı — gözden geçirilip yeniden etkinleştirilir)
// team_dashboard / team_dashboard_kept (Kişisel Panom P-A, 2026-12-25): takım panosu (takım başına tek) taşındı ya da hedefte
// zaten olduğu için bu takımınki silindi (hedefinki kalır).
// pqc_exceptions / pqc_exceptions_owner_cleared (Kuantum K-D, 2026-12-31): taşınan kuantum istisnaları; sorumlusu hedef
// takımın üyesi olmadığı için sorumlusu temizlenenler (yeni sorumlu atanmalı).
const MOVED_KEYS = ['domains', 'ug_domains', 'monitors', 'users', 'contacts', 'groups', 'te_channels', 'te_templates', 'maintenance_windows',
  'dbq_connections', 'dbq_templates', 'alert_forwards', 'alert_forwards_paused', 'alert_forwards_removed', 'team_guides',
  'team_guides_kept', 'reminders', 'reminder_lists', 'pqc_watch', 'pqc_exceptions', 'pqc_exceptions_owner_cleared', 'team_dashboard',
  'team_dashboard_kept', 'open_alerts']
/** Alarm iletimi sayısı (2026-11-05): sunucu sayı ya da `{count}` gönderebilir; okunamayan / eksik → 0 (satır çizilmez). */
const fwdCount = (v) => {
  const n = Number(v != null && typeof v === 'object' ? v.count : v)
  return Number.isFinite(n) && n > 0 ? Math.floor(n) : 0
}

/**
 * Hatırlatma sayıları (2026-12-11): sunucu `{team|reminders|count, lists}` gönderir; sayı olmayan / eksik alan 0. Toplam 0 ise
 * satır çizilmez.
 */
export function reminderCounts(v) {
  const num = (x) => { const n = Number(x); return Number.isFinite(n) && n > 0 ? Math.floor(n) : 0 }
  const o = v != null && typeof v === 'object' ? v : {}
  const items = num(o.reminders ?? o.team ?? o.count ?? o.items)
  const lists = num(o.lists)
  return { items, lists, total: items + lists }
}

/** Etki önizlemesindeki kılavuz aileleri → çevrilmiş adlar (örnek listeden fazlası "+N"). */
function guideFamilies(section, t) {
  const items = Array.isArray(section?.items) ? section.items : []
  const names = items.map((f) => t(`tguide.family.${f}`))
  const more = fwdCount(section) - items.length
  return more > 0 ? `${names.join(', ')} +${more}` : names.join(', ')
}

export function movedSummary(data, t) {
  const m = data || {}
  const parts = MOVED_KEYS.filter((k) => Number(m[k]) > 0).map((k) => t(`team.mv.${k}`, Number(m[k])))
  return parts.length ? t('team.movedList', parts.join(', ')) : t('team.movedNothing')
}

/**
 * Takım silme ETKİ önizlemesi (2026-09-20): silmeden önce "bu takıma bağlı N domain, M izleme, K kullanıcı,
 * C kişi, G grup, A açık alarm" listesi + hedef takıma taşı. Bildirim grubundaki "409 → taşı" deseni.
 * Bağlı varlık varken düz silme sunucuda da engelli; burada engel görünür ve çözümü yanındadır.
 */
export default function TeamDeleteImpactModal({ team, teams = [], onClose, onDeleted }) {
  const t = useT()
  const toast = useToast()
  const [impact, setImpact] = useState(null)
  const [error, setError] = useState(null)
  const [target, setTarget] = useState('')
  const [busy, setBusy] = useState(false)
  const targetId = useId()

  useEffect(() => {
    let alive = true
    api.admin.teamImpact(team.id)
      .then(res => { if (!alive) return; if (res?.success) setImpact(res.data); else setError(res?.error || t('team.impactError')) })
      .catch(e => { if (alive) setError(e?.message || t('team.impactError')) })
    return () => { alive = false }
  }, [team.id])   // eslint-disable-line react-hooks/exhaustive-deps

  const others = teams.filter(x => x.id !== team.id)
  const empty = !!impact?.empty

  async function moveThenDelete(deleteAfter) {
    setBusy(true)
    try {
      if (!empty) {
        const mv = await api.admin.teamMove(team.id, Number(target))
        if (!mv?.success) { toast.error(mv?.error || t('team.moveError')); return }
        toast.success(movedSummary(mv.data, t))
      }
      if (deleteAfter) {
        const res = await api.admin.deleteTeam(team.id)
        if (!res?.success) { toast.error(res?.error || t('team.deleteError')); onDeleted?.(false); return }
        toast.success(t('team.deleted'))
      }
      onDeleted?.(true)
    } finally { setBusy(false) }
  }

  const footer = (
    <>
      <Button variant="secondary" onClick={onClose} disabled={busy}>{t('team.deleteCancel')}</Button>
      {impact && !empty && (
        <Button variant="secondary" onClick={() => moveThenDelete(false)} disabled={busy || !target} aria-busy={busy || undefined}>
          <ArrowRightLeft size={14} /> {t('team.moveOnly')}
        </Button>
      )}
      {impact && (
        <Button variant="destructive" onClick={() => moveThenDelete(true)} disabled={busy || (!empty && !target)} aria-busy={busy || undefined}>
          <Trash2 size={14} /> {empty ? t('team.deleteConfirm') : t('team.moveAndDelete')}
        </Button>
      )}
    </>
  )

  return (
    <ModalShell open onClose={onClose} title={t('team.impactTitle', team.name)} icon={Trash2} size="lg" busy={busy} footer={footer}>
      {error && <AlertBanner tone="danger" role="alert">{error}</AlertBanner>}
      {!impact && !error && <LoadingBlock label={t('team.impactLoading')} size={16} />}
      {impact && (
        <div className="flex flex-col gap-3" data-testid="team-impact">
          {empty ? (
            <AlertBanner tone="info">{t('team.impactEmpty')}</AlertBanner>
          ) : (
            <AlertBanner tone="warning">{t('team.impactWarn')}</AlertBanner>
          )}
          {Number(impact.open_alerts) > 0 && <p className="text-xs text-muted-foreground">{t('team.impactOpenAlertsMoved', impact.open_alerts)}</p>}
          {/* Yönetici özeti takım ayarı / gönderim geçmişi takımla SİLİNİR — engellemez, yalnız bilgi (20.165.1, ADMIN-1) */}
          {(impact.executive_summary?.settings || Number(impact.executive_summary?.reports) > 0) && (
            <p className="text-xs text-muted-foreground" data-slot="team-impact-exec">{t('team.impactExecDeleted')}</p>
          )}
          {/* Nöbet Rutinleri (2026-11-26) — silmeyi ENGELLEMEZ, yalnız bilgi: kontrol listesi takıma özeldir, "Taşı" taşımaz;
              takım silinirse şablon, günler, sorunlar ve geçmiş de silinir. Eski sunucu anahtarı göndermez → satır yok. */}
          {impact.oncall_routine?.configured === true && (
            <p className="text-xs text-muted-foreground [overflow-wrap:anywhere]" data-slot="team-impact-oncall-routine">
              {t('team.impactOncallRoutine')}
            </p>
          )}
          {/* Takım çalışma kılavuzları (İ3 inceleme #11) — silmeyi ENGELLEMEZ, yalnız bilgi: taşıma hedefe geçirir (hedefte aynı
              türünki varsa hedefinki kalır), takım silinirse silinir. Eski sunucu anahtarı göndermez → satır yok. */}
          {fwdCount(impact.team_guides) > 0 && (
            <p className="text-xs text-muted-foreground [overflow-wrap:anywhere]" data-slot="team-impact-guides">
              {t(empty ? 'team.impactGuidesDeleted' : 'team.impactGuidesMoved', fwdCount(impact.team_guides),
                guideFamilies(impact.team_guides, t))}
            </p>
          )}
          {/* Takım panosu (Kişisel Panom P-A, 2026-12-25) — silmeyi ENGELLEMEZ, yalnız bilgi: "Taşı" hedefe geçirir (hedefte zaten
              takım panosu varsa hedefinki kalır), takım silinirse silinir. Eski sunucu anahtarı göndermez → satır yok. */}
          {Number(impact.team_dashboard) > 0 && (
            <p className="text-xs text-muted-foreground [overflow-wrap:anywhere]" data-slot="team-impact-dashboard">
              {t(empty ? 'team.impactDashboardDeleted' : 'team.impactDashboardMoved')}
            </p>
          )}
          {/* Hatırlatmalar (2026-12-11) — silmeyi ENGELLEMEZ, yalnız bilgi: takımın hatırlatmaları ve listeleri "Taşı" ile hedef
              takıma geçer, takım silinirse silinir. Sayı alanı eski sunucuda yoktur → satır yok. */}
          {reminderCounts(impact.reminders).total > 0 && (
            <p className="text-xs text-muted-foreground [overflow-wrap:anywhere]" data-slot="team-impact-reminders">
              {t(empty ? 'team.impactRemindersDeleted' : 'team.impactRemindersMoved',
                reminderCounts(impact.reminders).items, reminderCounts(impact.reminders).lists)}
            </p>
          )}
          {/* Kuantum tedarikçi izleme listesi (2026-12-11, paket B) — silmeyi ENGELLEMEZ, yalnız bilgi: "Taşı" listeyi hedef
              takıma geçirir (aynı ana bilgisayar / sınır → 409, hiçbir şey taşınmaz), takım silinirse liste de silinir. */}
          {fwdCount(impact.pqc_watch) > 0 && (
            <p className="text-xs text-muted-foreground [overflow-wrap:anywhere]" data-slot="team-impact-pqc-watch">
              {t(empty ? 'team.impactPqcWatchDeleted' : 'team.impactPqcWatchMoved', fwdCount(impact.pqc_watch))}
            </p>
          )}
          {/* Alarm iletimi (2026-11-05) — silmeyi ENGELLEMEZ, yalnız bilgi: takımın kendi iletimleri "Taşı" ile hedef takıma
              geçer (takım yalnız silinirse silinir); bu takıma gelen iletimler taşımada da silmede de kaldırılır. */}
          {fwdCount(impact.alert_forwards?.owned) > 0 && (
            <p className="text-xs text-muted-foreground" data-slot="team-impact-fwd-owned">
              {plural(t, empty ? 'fwd.impact.ownedDeleted' : 'fwd.impact.ownedMoved', fwdCount(impact.alert_forwards.owned))}
            </p>
          )}
          {/* Taşınınca duraklatılacaklar (2026-11-06): ALL / TYPES kapsamı hedef takımın TÜM izlemelerini kapsardı — kapsam
              kendiliğinden genişlemesin diye sunucu onları kapalı taşır; yalnız taşıma varken (dolu takım) anlamlı */}
          {!empty && fwdCount(impact.alert_forwards?.paused_on_move) > 0 && (
            <p className="m-0 flex items-start gap-1.5 text-xs text-amber-700 dark:text-amber-300 [overflow-wrap:anywhere]"
              data-slot="team-impact-fwd-paused">
              <CirclePause aria-hidden="true" className="mt-0.5 size-3.5 shrink-0" />
              {plural(t, 'fwd.impact.pausedOnMove', fwdCount(impact.alert_forwards.paused_on_move))}
            </p>
          )}
          {fwdCount(impact.alert_forwards?.incoming) > 0 && (
            <p className="text-xs text-muted-foreground" data-slot="team-impact-fwd-incoming">
              {plural(t, 'fwd.impact.incoming', fwdCount(impact.alert_forwards.incoming))}
            </p>
          )}
          <div className="grid grid-cols-[repeat(auto-fit,minmax(min(220px,100%),1fr))] gap-2.5">
            {SECTIONS.map(k => {
              const s = impact[k] || { count: 0, items: [] }
              if (!s.count) return null
              return (
                <Card key={k} className="gap-1.5 px-2.5 py-2 shadow-none">
                  <CardTitle role="heading" aria-level={4} className="text-[0.88em]">{t(`team.impact.${k}`, s.count)}</CardTitle>
                  <ul className="max-h-40 list-disc overflow-y-auto pl-4 text-[0.84em]">
                    {(s.items || []).map(x => <li key={x}>{x}</li>)}
                    {s.count > (s.items || []).length && <li className="text-xs text-muted-foreground">{t('team.impactMore', s.count - s.items.length)}</li>}
                  </ul>
                </Card>
              )
            })}
          </div>
          {!empty && (
            <div className="flex max-w-[420px] flex-col gap-1.5">
              <Label htmlFor={targetId} className="text-xs font-normal text-muted-foreground">{t('team.moveTarget')}</Label>
              <SearchableSelect id={targetId} value={target} onChange={setTarget} placeholder={t('team.movePick')}
                searchThreshold={4}
                options={[{ value: '', label: t('team.movePick') }, ...others.map(x => ({ value: String(x.id), label: x.name }))]} />
              {others.length === 0 && <span className="text-xs text-muted-foreground">{t('team.moveNoTarget')}</span>}
            </div>
          )}
        </div>
      )}
    </ModalShell>
  )
}
