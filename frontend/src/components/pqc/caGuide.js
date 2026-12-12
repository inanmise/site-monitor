/**
 * Kuantum geçişi — CA geçiş rehberi kataloğu (2026-12-12, paket F1). SAF VERİ, dış istek yok.
 *
 * <p>DOĞRULUK KURALI: CA başına yalnız GENEL ve doğrulanabilir yönlendirme — ürün adı, adres, tarih, fiyat ya da "şu ara
 * sertifika P-256" gibi sürüme bağlı iddia YAZILMAZ. Eşleşme yalnız hangi yönlendirme türünün (`kind`) gösterileceğini
 * seçer; metinler i18n'de (`pqc.fix.ca.kind.<tür>`). Görünen ad (`name`) CA kuruluşunun adıdır.
 *
 * <p>Türler: `acme` (otomatik sertifika; ara sertifika genellikle anahtar türüne göre seçilir), `commercial` (hesap
 * yöneticisi / bayi üzerinden yeniden düzenleme), `cloud` (sertifika bir bulut hizmetinde yönetiliyor), `generic` (tanınmayan
 * CA). Eşleştirme: zincirdeki CA adlarının (O / CN) Türkçe katlanmış hâlinde jetonlardan biri geçiyor mu.
 */
import { foldSearchText } from '../../utils/monitorFilters.js'

export const CA_KINDS = ['acme', 'commercial', 'cloud', 'generic']

/** Sıra önemli: ilk eşleşen kazanır (daha özel jetonlar önce). Jetonlar katlanmış (küçük harf, aksansız) yazılır. */
export const CA_CATALOG = [
  { id: 'letsencrypt', name: "Let's Encrypt", kind: 'acme', tokens: ["let's encrypt", 'lets encrypt', 'isrg'] },
  { id: 'gts', name: 'Google Trust Services', kind: 'acme', tokens: ['google trust services'] },
  { id: 'zerossl', name: 'ZeroSSL', kind: 'acme', tokens: ['zerossl'] },
  { id: 'amazon', name: 'Amazon', kind: 'cloud', tokens: ['amazon'] },
  { id: 'cloudflare', name: 'Cloudflare', kind: 'cloud', tokens: ['cloudflare'] },
  { id: 'microsoft', name: 'Microsoft', kind: 'cloud', tokens: ['microsoft'] },
  { id: 'digicert', name: 'DigiCert', kind: 'commercial', tokens: ['digicert', 'geotrust', 'rapidssl', 'thawte'] },
  { id: 'sectigo', name: 'Sectigo', kind: 'commercial', tokens: ['sectigo', 'comodo', 'usertrust'] },
  { id: 'globalsign', name: 'GlobalSign', kind: 'commercial', tokens: ['globalsign'] },
  { id: 'entrust', name: 'Entrust', kind: 'commercial', tokens: ['entrust'] },
  { id: 'certum', name: 'Certum', kind: 'commercial', tokens: ['certum'] },
  { id: 'harica', name: 'HARICA', kind: 'commercial', tokens: ['harica'] },
  { id: 'buypass', name: 'Buypass', kind: 'commercial', tokens: ['buypass'] },
  { id: 'etugra', name: 'E-Tuğra', kind: 'commercial', tokens: ['e-tugra', 'etugra'] },
  { id: 'turktrust', name: 'TURKTRUST', kind: 'commercial', tokens: ['turktrust'] },
  { id: 'kamusm', name: 'Kamu SM', kind: 'commercial', tokens: ['kamu sm', 'tubitak'] },
]

/**
 * Ad parçalarından (pqcFixModel.caNameParts) katalog girdisi. Eşleşme yoksa `{ id: 'generic', kind: 'generic' }`.
 * Ad parçası yoksa `matched: false, known: false` — ekranda "ad yok" notu.
 */
export function matchCa(nameParts) {
  const parts = Array.isArray(nameParts) ? nameParts.filter((s) => typeof s === 'string' && s.trim()) : []
  if (parts.length === 0) return { id: 'generic', name: null, kind: 'generic', matched: false, known: false }
  const folded = parts.map((p) => foldSearchText(p))
  for (const entry of CA_CATALOG) {
    if (entry.tokens.some((tok) => folded.some((f) => f.includes(tok)))) {
      return { id: entry.id, name: entry.name, kind: entry.kind, matched: true, known: true }
    }
  }
  return { id: 'generic', name: parts[0], kind: 'generic', matched: false, known: true }
}
