/**
 * Açılış sayfası önerisi (D3 paketi, 2026-12-03, öneri 9) — saf kurallar.
 *
 * <p>Sertifikası olmayan ama izlemesi olan takımın kullanıcısı her girişte boş "Sertifika Panosu"na düşmesin: TEK SEFERLİK
 * bir kart "İzleme Panosu'nu / Kişisel Panom'u açılış sayfası yap" önerir. Kart yalnız İKİ GERÇEK de BİLİNİYORSA çıkar
 * (bilinmeyen ≠ yok): takımların sertifika sayısı KESİN 0 (aktif ve pasif liste okundu — başlangıç listesinin `card`
 * kuralıyla aynı üçlü değer) ve izleme sayısı okunmuş ve > 0. Kullanıcı bir açılış sekmesi seçmişse (ne olursa olsun),
 * tercihler hazır değilse ya da öneriyi daha önce yanıtladıysa çıkmaz.
 *
 * <p>Ret / kabul kalıcıdır ve sunucudadır: tur durumunun `checklist` haritasında {@link LANDING_SUGGEST_KEY} (başka
 * tarayıcıdan girince de geçerli; başlangıç listesi ilerlemesi bu anahtarı saymaz — `checklistProgress` yalnız listedeki
 * maddeleri sayar). Açılış sekmesi kullanıcı onaylamadan DEĞİŞMEZ.
 */
export const LANDING_SUGGEST_KEY = 'landing-suggest'

/** Önerilebilecek açılış sekmeleri, sırasıyla (yalnız kullanıcının açabildikleri gösterilir). */
export const LANDING_SUGGEST_TABS = Object.freeze(['monitoring', 'mydash'])

/** Öneri daha önce yanıtlandı mı (kabul ya da ret)? */
export function suggestionAnswered(tourState) {
  return tourState?.checklist?.[LANDING_SUGGEST_KEY] === true
}

/**
 * İzleme sayısını sormaya değer mi (ağ çağrısı yapılmadan önceki kapılar)? `hasCertificates`: true | false | null.
 */
export function shouldCheckMonitors({ hasCertificates, prefsReady, landingTab, tourState, options = [] }) {
  if (hasCertificates !== false) return false
  if (!prefsReady) return false
  if (landingTab) return false
  if (suggestionAnswered(tourState)) return false
  return availableChoices(options).length > 0
}

/** Kullanıcının açabildiği öneri sekmeleri (`options` = açılış seçici listesindeki kimlikler). */
export function availableChoices(options = []) {
  const set = new Set(options || [])
  return LANDING_SUGGEST_TABS.filter((id) => set.has(id))
}

/**
 * Kart gösterilsin mi? `monitorCount`: sayı (okundu) ya da null (okunmadı / okunamadı — bilinmeyen, kart yok).
 */
export function shouldShowSuggestion(args) {
  if (!shouldCheckMonitors(args)) return false
  const n = args.monitorCount
  return typeof n === 'number' && Number.isFinite(n) && n > 0
}

/**
 * İzleme Panosu yanıtından toplam izleme sayısı; okunamıyorsa null. Bir türün listesi okunamadıysa (`types[].unavailable`)
 * 0 "yok" değil "bilinmiyor"dur (null) — > 0 ise okunan kısım zaten izleme olduğunu kanıtlar.
 */
export function monitorTotalOf(res) {
  if (!res?.success || !res.data?.totals) return null
  const n = Number(res.data.totals.total)
  if (!Number.isFinite(n) || n < 0) return null
  if (n === 0 && (res.data.types || []).some((t) => t?.unavailable)) return null
  return n
}
