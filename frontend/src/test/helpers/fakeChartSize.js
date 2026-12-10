// jsdom yerleşim yapmaz: recharts'ın ResponsiveContainer'ı kabını 0×0 ölçer ve SVG'nin İÇİNİ hiç çizmez (eşik
// çizgisi, eksenler görünmez). YALNIZ `recharts-responsive-container` kabının ölçüsü verilir (dar sahte; başka hiçbir
// öğenin ölçüsü değişmez) — yerleşim iddiası DEĞİL, "şu işaret çizildi mi" iddiası için. Yerleşim Playwright'ta ölçülür.
//
// recharts 3.10 kabı getBoundingClientRect ile ölçüyordu; 3.11 içerik kutusunu clientWidth / clientHeight (ve kenarlık
// kutusu yolunda offsetWidth / offsetHeight) ile ölçer — sahte üçünü de verir. Kullanım (beforeAll / afterAll):
//   let restore; beforeAll(() => { restore = fakeChartSize(640, 300) }); afterAll(() => restore?.())
export function fakeChartSize(width, height) {
  const isChart = (el) => el?.classList?.contains('recharts-responsive-container')
  const proto = HTMLElement.prototype
  const origRect = proto.getBoundingClientRect
  proto.getBoundingClientRect = function () {
    if (isChart(this)) {
      return { x: 0, y: 0, top: 0, left: 0, width, height, right: width, bottom: height, toJSON() {} }
    }
    return origRect.call(this)
  }
  const props = { clientWidth: width, clientHeight: height, offsetWidth: width, offsetHeight: height }
  const saved = {}
  for (const [name, value] of Object.entries(props)) {
    // jsdom bu alanları Element / HTMLElement prototipinde tanımlar; özgün tanımlayıcıyı bulup geri koymak için sakla.
    let owner = proto
    while (owner && !Object.getOwnPropertyDescriptor(owner, name)) owner = Object.getPrototypeOf(owner)
    const desc = owner ? Object.getOwnPropertyDescriptor(owner, name) : undefined
    saved[name] = Object.getOwnPropertyDescriptor(proto, name)
    Object.defineProperty(proto, name, {
      configurable: true,
      get() {
        if (isChart(this)) return value
        return desc?.get ? desc.get.call(this) : 0
      },
    })
  }
  return () => {
    proto.getBoundingClientRect = origRect
    for (const name of Object.keys(props)) {
      if (saved[name]) Object.defineProperty(proto, name, saved[name])
      else delete proto[name]
    }
  }
}
