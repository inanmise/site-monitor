/**
 * Rozette ad ve uzun metin KESİLMEZ (CLAUDE.md "Names and long text are never clipped"; kapı
 * `test/badgeNoTruncate.test.js`: rozet içeriğinde `truncate` / `line-clamp-*` / `text-ellipsis` yok).
 *
 * shadcn Badge tabanı tek satırlık bir haptır: `whitespace-nowrap` + `overflow-hidden` + `rounded-full` + `shrink-0`.
 * İçteki `<span className="truncate">` uzun takım / alan adını, e-postayı, etiketi kırpıyordu. Sarılan rozet:
 * yükseklik serbest (`h-auto` — tek satırlık boy için çağıran `min-h-*` verir), kabın genişliğinde daralabilir,
 * taşmasız ve düz köşeli (çok satırlı metinde hap köşesi + overflow-hidden satır uçlarını keser — TeamBadge `wrap`
 * kuralı), ikonlar ezilmez.
 */
export const BADGE_WRAP = 'h-auto min-w-0 max-w-full shrink overflow-visible rounded-md whitespace-normal [&>svg]:shrink-0'

/** Rozetin içindeki metin parçası: daralabilir, gerekirse sözcük ortasından sarar (alan adı, e-posta, URL, kod). */
export const BADGE_TEXT = 'min-w-0 [overflow-wrap:anywhere]'
