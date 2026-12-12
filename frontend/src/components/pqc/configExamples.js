/**
 * Kuantum geçişi — sunucu yapılandırma örnekleri kataloğu (2026-12-12, paket F1). SAF VERİ, dış istek yok.
 *
 * <p>DOĞRULUK KURALI: yalnız emin olunan komut ve sürüm şartı yazılır. Üreticiye / sürüme bağlı olan (Windows Schannel'in
 * ML-KEM desteği, F5 BIG-IP ve NetScaler'ın donanım yazılımı sürümleri) için KOMUT UYDURULMAZ: `code: null` +
 * `vendorCheck: true` → ekranda "üreticinin güncel belgelerine bakın" notu. Açıklamalar i18n'de
 * (`pqc.fix.cfg.<sunucu>.<bölüm>`); kod dile göre değişmez (yer tutucular `<...>` biçiminde, İngilizce).
 *
 * <p>Bölümler: `pq` = TLS 1.3 + hibrit grup X25519MLKEM768 (X25519 yedeğiyle), `chain` = tam zinciri sunmak.
 * Doğrulama komutları her sunucu için ortaktır ({@link verifyCommands}).
 */

/** Sunucu sırası kalıcı (ekrandaki seçici sırası). */
export const CONFIG_SERVER_IDS = ['nginx', 'apache', 'iis', 'f5', 'netscaler']

/** Bölüm sırası. */
export const CONFIG_PARTS = ['pq', 'chain']

/** Hibrit grup adı (IANA "X25519MLKEM768"). */
export const HYBRID_GROUP = 'X25519MLKEM768'

export const CONFIG_SERVERS = [
  {
    id: 'nginx',
    name: 'nginx',
    parts: {
      pq: {
        code: [
          'ssl_protocols TLSv1.2 TLSv1.3;',
          'ssl_ecdh_curve X25519MLKEM768:X25519:prime256v1;',
        ].join('\n'),
        vendorCheck: false,
      },
      chain: {
        code: [
          'cat server.crt intermediate.crt > fullchain.pem',
          '',
          'ssl_certificate     /etc/nginx/tls/fullchain.pem;',
          'ssl_certificate_key /etc/nginx/tls/privkey.pem;',
        ].join('\n'),
        vendorCheck: false,
      },
    },
  },
  {
    id: 'apache',
    name: 'Apache httpd',
    parts: {
      pq: {
        code: [
          'SSLProtocol -all +TLSv1.2 +TLSv1.3',
          'SSLOpenSSLConfCmd Groups X25519MLKEM768:X25519:prime256v1',
        ].join('\n'),
        vendorCheck: false,
      },
      chain: {
        code: [
          'SSLCertificateFile    /etc/pki/tls/certs/fullchain.pem',
          'SSLCertificateKeyFile /etc/pki/tls/private/privkey.pem',
        ].join('\n'),
        vendorCheck: false,
      },
    },
  },
  {
    id: 'iis',
    name: 'Microsoft IIS',
    parts: {
      // Schannel'in hibrit ML-KEM desteği Windows sürümüne / güncellemesine bağlı — komut verilmez.
      pq: { code: null, vendorCheck: true },
      chain: {
        code: 'Import-Certificate -FilePath .\\intermediate.cer -CertStoreLocation Cert:\\LocalMachine\\CA',
        vendorCheck: false,
      },
    },
  },
  {
    id: 'f5',
    name: 'F5 BIG-IP',
    parts: {
      pq: { code: null, vendorCheck: true },
      chain: {
        code: 'tmsh modify ltm profile client-ssl <profile> cert-key-chain replace-all-with { default { cert <cert> key <key> chain <chain-bundle> } }',
        vendorCheck: true,
      },
    },
  },
  {
    id: 'netscaler',
    name: 'Citrix NetScaler',
    parts: {
      pq: { code: 'set ssl profile <profile> -tls13 ENABLED', vendorCheck: true },
      chain: {
        code: [
          'add ssl certKey <intermediate> -cert <intermediate.pem>',
          'link ssl certKey <server-certkey> <intermediate>',
        ].join('\n'),
        vendorCheck: false,
      },
    },
  },
]

/** Kimliğe göre sunucu (bilinmeyen → ilk). */
export function serverById(id) {
  return CONFIG_SERVERS.find((s) => s.id === id) || CONFIG_SERVERS[0]
}

/**
 * Doğrulama komutları — `host` ve `port` çağıranda doğrulanmış olmalı (pqcFixModel.hostForCommand). `pq` komutu test
 * eden makinede OpenSSL 3.5+ ister (`openssl version`); sunucu grubu sunmuyorsa el sıkışma başarısız olur.
 */
export function verifyCommands(host, port) {
  const p = Number.isInteger(port) && port > 0 && port <= 65535 ? port : 443
  const target = `${host}:${p}`
  return {
    pq: `openssl s_client -connect ${target} -servername ${host} -tls1_3 -groups ${HYBRID_GROUP} </dev/null`,
    chain: `openssl s_client -connect ${target} -servername ${host} -showcerts </dev/null`,
  }
}
