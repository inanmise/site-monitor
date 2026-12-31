import { useEffect } from 'react'
import { usePermissions } from '../contexts/PermissionsProvider.jsx'

/**
 * App gövdesi PermissionsProvider'ın DIŞINDA çizilir; bir kaynağın görüntüleme izni (ör. `year_review.read`) açılış
 * sekmesi kararına bu boş bileşenden gelir (ChannelReportsScopeProbe deseni). Değer true / false / null (izin anlık
 * görüntüsü okunmadı — bilinmiyor); yalnız DEĞİŞİNCE bildirilir (ilkel, yeniden çizim yok).
 */
export default function PermissionViewProbe({ resource, onChange }) {
  const { canView, loaded } = usePermissions()
  const value = loaded ? canView(resource) : null
  useEffect(() => { onChange?.(value) }, [value, onChange])
  return null
}
