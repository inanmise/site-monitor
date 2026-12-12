/**
 * Nöbet rutini KALICI silme (2026-12-12) — saf kurallar.
 *
 * Kalıcı silme yalnız önce silinmiş (yumuşak) rutinde sunulur ve takımın adını yazarak onaylanır. Ad kuralı sunucudakinin
 * (`OnCallRoutineService.purgeNameMatches`) birebir eşidir: iki taraf baş / son boşluktan arındırılır ve Türkçe harf
 * katlamasıyla (`utils/keywordFold.js` = `KeywordFold.java`: İ / I / ı / i → i, büyük / küçük harf duyarsız) karşılaştırılır;
 * boş ad hiçbir zaman eşleşmez. Aksan katlaması YOK ("Odeme" ≠ "Ödeme").
 */
import { fold } from '../../utils/keywordFold.js'

/** Yazılan ad takımın adıyla eşleşiyor mu (sunucu kuralı). */
export function purgeNameMatches(typed, teamName) {
  if (typeof typed !== 'string' || typeof teamName !== 'string') return false
  const a = fold(typed.trim())
  const b = fold(teamName.trim())
  return a.length > 0 && a === b
}

/** Kalıcı silmenin kaldırdığı şeyler (onay penceresindeki liste; i18n anahtar sonekleri, sıra sabit). */
export const PURGE_ITEMS = Object.freeze(['template', 'days', 'problems', 'handovers', 'settings'])
