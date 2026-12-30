import { memo, useContext } from 'react'
import { CheckCheck, MessageSquarePlus, MessageSquareWarning, Trash2 } from 'lucide-react'
import { useT } from '../../../i18n/index.jsx'
import { Alert, AlertDescription, AlertTitle } from '@/components/shadcn/alert'
import { Badge } from '@/components/shadcn/badge'
import { Button } from '@/components/shadcn/button'
import { agoText, zonedMs } from '../../../utils/relativeTime.js'
import { fmtDateTime } from '../TechErrorParts.jsx'
import { BADGE_WRAP, BADGE_TEXT } from '../../ui/badgeWrap.js'
import { FieldAuthorsContext, ReviewNotesContext } from './reviewContext.js'
import FieldAuthorLine from './FieldAuthorLine.jsx'
import { noteFieldLabel } from './reviewModel.js'

const NO_NOTES = Object.freeze({ open: Object.freeze([]), drafts: Object.freeze([]) })

function When({ iso, uiLang }) {
  const t = useT()
  const ms = zonedMs(iso)
  if (!Number.isFinite(ms)) return null
  return <time dateTime={iso} title={fmtDateTime(iso, uiLang)} className="whitespace-nowrap">{agoText(ms, t)}</time>
}

/**
 * Tek PO notu (B): kim · ne zaman · (alan) · metin; açık notta "Çözüldü olarak işaretle" (yalnız içeriği yazabilene ve
 * onay kilidi yokken), taslakta "Taslak — gönderilmedi" rozeti + kendi taslağını silme. Renkli sol şerit yok.
 */
function ReviewNoteItem({ note, draft, ctx }) {
  const t = useT()
  const field = noteFieldLabel(ctx.template, note, ctx.resolve)
  const busy = ctx.busyId === note.id
  const canResolve = !draft && ctx.canResolve && !ctx.readOnly
  const canDelete = draft && note.own
  return (
    <Alert variant={draft ? 'default' : 'warning'} role="status" className="mb-0" data-slot="te-review-note"
      data-note={note.id} data-state={draft ? 'draft' : 'open'}>
      <MessageSquareWarning aria-hidden="true" />
      <AlertTitle className="line-clamp-none flex flex-wrap items-center gap-x-2 gap-y-1 font-semibold">
        <span className="[overflow-wrap:anywhere]">{note.author_name || t('te.rev.poUnknown')}</span>
        <span className="text-xs font-normal opacity-80"><When iso={draft ? note.created_at : note.submitted_at} uiLang={ctx.uiLang} /></span>
        {draft && (
          <Badge variant="outline" className={BADGE_WRAP} data-slot="te-review-draft-badge">
            <span className={BADGE_TEXT}>{t('te.rev.draftBadge')}</span>
          </Badge>
        )}
      </AlertTitle>
      <AlertDescription className="flex flex-col gap-2 [overflow-wrap:anywhere]">
        {field && <span className="text-xs font-semibold" data-slot="te-review-note-field">{t('te.rev.fieldLine', field)}</span>}
        <p className="m-0 whitespace-pre-wrap" data-slot="te-review-note-text">{note.note}</p>
        {(canResolve || canDelete) && (
          <div className="flex flex-wrap gap-2">
            {canResolve && (
              <Button type="button" size="sm" variant="outline" className="bg-background pointer-coarse:min-h-10"
                data-slot="te-review-resolve" disabled={busy} onClick={() => ctx.onResolve(note.id)}>
                <CheckCheck aria-hidden="true" /> {t('te.rev.resolve')}
              </Button>
            )}
            {canDelete && (
              <Button type="button" size="sm" variant="ghost" className="pointer-coarse:min-h-10" data-slot="te-review-delete"
                disabled={busy} onClick={() => ctx.onRemove(note.id)}>
                <Trash2 aria-hidden="true" /> {t('te.rev.deleteDraft')}
              </Button>
            )}
          </div>
        )}
      </AlertDescription>
    </Alert>
  )
}

/**
 * Bölüm kartının içeriğinin BAŞINDA (B): bölüm düzeyinde "son değiştiren" satırı (metin / özet / tablo / görsel bölümleri)
 * + bölüme düşülmüş açık PO notları + onaylayıcının taslakları + "Bu bölüme not ekle". Sağlayıcı yoksa (şablon
 * düzenleyicisi) hiçbir şey çizmez. Bağlamdan okur: yazarken bölüm kartı yeniden çizilse de bu yaprak notlar
 * değişmedikçe aynı kalır.
 */
function SectionReviewSlot({ sectionId }) {
  const t = useT()
  const authors = useContext(FieldAuthorsContext)
  const ctx = useContext(ReviewNotesContext)
  const authorKeys = authors?.sectionKeys?.get(sectionId) || null
  const notes = ctx?.bySection?.get(sectionId) || NO_NOTES
  // Yalnız şablonun bölümleri: kanal notları kartı gibi rapor bölümü olmayan kartlara not düğmesi çizilmez
  const showAdd = !!ctx?.canAdd && (ctx.template?.sections || []).some((s) => s?.id === sectionId)
  if (!authorKeys?.length && !notes.open.length && !notes.drafts.length && !showAdd) return null
  const hasNotes = notes.open.length > 0 || notes.drafts.length > 0
  return (
    <div className="mb-3 flex flex-col gap-2" data-slot="te-section-review" data-section={sectionId}>
      {authorKeys?.length ? <FieldAuthorLine list={authorKeys} /> : null}
      {hasNotes && (
        <div className="flex flex-col gap-2" data-slot="te-review-notes" aria-label={t('te.rev.notesAria')}>
          {notes.open.map((n) => <ReviewNoteItem key={n.id} note={n} draft={false} ctx={ctx} />)}
          {notes.drafts.map((n) => <ReviewNoteItem key={n.id} note={n} draft ctx={ctx} />)}
        </div>
      )}
      {showAdd && (
        <div>
          <Button type="button" size="sm" variant="outline" className="pointer-coarse:min-h-10" data-slot="te-review-add-section"
            onClick={() => ctx.onAdd(sectionId)}>
            <MessageSquarePlus aria-hidden="true" /> {t('te.rev.addToSection')}
          </Button>
        </div>
      )}
    </div>
  )
}

export default memo(SectionReviewSlot)

/** Kapalı bölüm başlığında açık not sayısı (B): bölüm kapalıyken de PO'nun değişiklik istediği görünsün. */
export const SectionReviewBadge = memo(function SectionReviewBadge({ sectionId }) {
  const t = useT()
  const ctx = useContext(ReviewNotesContext)
  const n = ctx?.bySection?.get(sectionId)?.open?.length || 0
  if (!n) return null
  return (
    <Badge variant="outline" className={`${BADGE_WRAP} border-amber-300 text-amber-800 dark:border-yellow-700 dark:text-amber-200`}
      data-slot="te-section-review-badge" data-count={n}>
      <span className={BADGE_TEXT}>{n === 1 ? t('te.rev.badge.one') : t('te.rev.badge', n)}</span>
    </Badge>
  )
})
