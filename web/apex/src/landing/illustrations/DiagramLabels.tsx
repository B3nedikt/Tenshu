// Names for the three elements of M2 and M3: the phone, the computer and the thing between them
// (a company's cloud, or the Tenshu relay). The illustrations themselves carry no text
// (docs/design/landing-illustrations.md), so the names are HTML laid over the canvas: translated,
// selectable, and sized by the page rather than scaled with the drawing.
//
// Positions are fractions of the shared 480 × 270 viewBox, taken from homeScreens.tsx: each
// device's name sits just above its frame, centred on it; the middle element's name sits above
// the picture, centred on the cloud / relay (x = 210).
import type { ReactNode } from 'react'

const PHONE_CX = 84 / 480
const PHONE_TOP = 112 / 270
const DESKTOP_CX = 366 / 480
const DESKTOP_TOP = 122 / 270
const MIDDLE_CX = 210 / 480

const pct = (f: number) => `${(f * 100).toFixed(2)}%`

const LABEL = 'pointer-events-none absolute -translate-x-1/2 -translate-y-full whitespace-nowrap pb-1.5 text-xs font-medium text-text-2 sm:text-sm'

export function DiagramLabels({
  phone,
  middle,
  computer,
  children,
}: {
  readonly phone: string
  readonly middle: string
  readonly computer: string
  readonly children: ReactNode
}) {
  return (
    <figure className="w-full">
      <div className="relative h-6 sm:h-7">
        <span aria-hidden className={`${LABEL} top-full`} style={{ left: pct(MIDDLE_CX) }}>
          {middle}
        </span>
      </div>
      <div className="relative">
        {children}
        <span aria-hidden className={LABEL} style={{ left: pct(PHONE_CX), top: pct(PHONE_TOP) }}>
          {phone}
        </span>
        <span aria-hidden className={LABEL} style={{ left: pct(DESKTOP_CX), top: pct(DESKTOP_TOP) }}>
          {computer}
        </span>
      </div>
    </figure>
  )
}
