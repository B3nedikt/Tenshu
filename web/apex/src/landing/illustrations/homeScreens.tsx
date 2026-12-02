// The two "inhabited" devices M2 (ProblemArt) and M3 (AnswerArt) share, so the two pictures
// read as the same phone and the same computer before and after: a phone dressed as a launcher
// home screen and a desktop dressed as a macOS desktop, each with dimmed placeholder apps.
// Each illustration fills the open slots with its own apps — generic ones in M2, Drive and
// Control in M3 — and draws its own connectors from them.
//
// Boxes here are the single source of truth for placement and connector anchoring
// (docs/design/landing-illustrations.md). Frames are drawn inline (not the Phone/Monitor
// marks) so their larger size keeps a uniform stroke weight.
import { useId } from 'react'
import type { Box } from './marks/geometry'

export const PHONE = { x: 44, y: 112, w: 80, h: 144 }
export const DESKTOP = { x: 296, y: 122, w: 140, h: 104 }

// Launcher grid: four columns, two icon rows + a bottom dock. Column d faces the centre of the
// picture; its row-1 cell and its dock cell are the two app slots, and the cell between them
// (row 2, column d) stays open so a connector between the slots has room.
const COL = { a: 60, b: 76, c: 92, d: 108 }
const ROW1 = 168
const ROW2 = 190
const DOCK = 224
const TILE = 13
export const ICON = 15

const PHONE_TILES: readonly { readonly cx: number; readonly cy: number }[] = [
  { cx: COL.a, cy: ROW1 }, { cx: COL.b, cy: ROW1 }, { cx: COL.c, cy: ROW1 },
  { cx: COL.a, cy: ROW2 }, { cx: COL.b, cy: ROW2 }, { cx: COL.c, cy: ROW2 },
  { cx: COL.a, cy: DOCK }, { cx: COL.b, cy: DOCK }, { cx: COL.c, cy: DOCK },
]

/** The phone's two app slots: row 1 and the dock, both in the column facing the centre. */
export const PHONE_TOP: Box = { x: COL.d - ICON / 2, y: ROW1 - ICON / 2, w: ICON, h: ICON }
export const PHONE_DOCK: Box = { x: COL.d - ICON / 2, y: DOCK - ICON / 2, w: ICON, h: ICON }

// The desktop's foreground-app slot and its dock slot share a column, so a hop between them
// runs straight up.
const MAC_COL = 340
export const DESKTOP_TOP: Box = { x: MAC_COL - ICON / 2, y: 156 - ICON / 2, w: ICON, h: ICON }
export const DESKTOP_DOCK: Box = { x: MAC_COL - ICON / 2, y: 209 - ICON / 2, w: ICON, h: ICON }

const DOCK_D_TILES: readonly { readonly cx: number; readonly cy: number }[] = [
  { cx: 358, cy: 209 }, { cx: 376, cy: 209 }, { cx: 394, cy: 209 },
]

/** The phone as a launcher home screen, its two app slots left empty for the caller. */
export function PhoneHome() {
  return (
    <>
      <rect x={PHONE.x} y={PHONE.y} width={PHONE.w} height={PHONE.h} rx="16" />
      {/* Status bar — a few faint filled indicators top-right. */}
      <g fill="currentColor" stroke="none" opacity="0.4">
        <rect x="103" y="115" width="9" height="4.5" rx="1.5" />
        <circle cx="96" cy="117" r="1.4" />
        <circle cx="99.5" cy="117" r="1.4" />
      </g>
      {/* Blurred-out clock widget: day of week, big time, date — soft bars, not glyphs. */}
      <g fill="currentColor" stroke="none" opacity="0.3">
        <rect x="52" y="124" width="20" height="3.5" rx="1.75" />
        <rect x="52" y="131" width="34" height="7" rx="3.5" />
        <rect x="52" y="143" width="16" height="3" rx="1.5" />
      </g>
      {/* Dimmed placeholder apps; the dock is set apart by spacing alone. */}
      <g fill="currentColor" stroke="none" opacity="0.2">
        {PHONE_TILES.map(t => (
          <rect key={`${t.cx}-${t.cy}`} x={t.cx - TILE / 2} y={t.cy - TILE / 2} width={TILE} height={TILE} rx="3.5" />
        ))}
      </g>
      {/* Home-gesture indicator. */}
      <g opacity="0.4">
        <path d="M69 248H99" />
      </g>
    </>
  )
}

/** The desktop as a macOS desktop, its foreground and dock app slots left empty for the caller. */
export function DesktopHome() {
  return (
    <>
      <g>
        <rect x={DESKTOP.x} y={DESKTOP.y} width={DESKTOP.w} height={DESKTOP.h} rx="8" />
        <path d="M366 226V240" />
        <path d="M342 248H390" />
      </g>
      {/* Menu bar — Apple mark + menu items left, status + clock right — over a hairline. */}
      <g fill="currentColor" stroke="none" opacity="0.45">
        <circle cx="306" cy="126" r="2" />
        <rect x="314" y="124.5" width="9" height="2.5" rx="1.25" />
        <rect x="327" y="124.5" width="6" height="2.5" rx="1.25" />
        <circle cx="404" cy="126" r="1.4" />
        <circle cx="410" cy="126" r="1.4" />
        <rect x="415" y="124.5" width="14" height="3" rx="1.5" />
      </g>
      <path d="M296 131H436" opacity="0.2" />
      {/* Dock — a faint shelf holding dimmed placeholder apps beside the dock slot. */}
      <rect x="329" y="199" width="76" height="20" rx="7" fill="currentColor" stroke="none" opacity="0.12" />
      <g fill="currentColor" stroke="none" opacity="0.2">
        {DOCK_D_TILES.map(t => (
          <rect key={`d-${t.cx}`} x={t.cx - TILE / 2} y={t.cy - TILE / 2} width={TILE} height={TILE} rx="3" />
        ))}
      </g>
    </>
  )
}

/** A generic app at full strength in one slot: any app, not a Tenshu one (M2). */
export function GenericApp({ box }: { readonly box: Box }) {
  return <rect x={box.x} y={box.y} width={box.w} height={box.h} rx={box.w * 0.225} fill="currentColor" stroke="none" opacity="0.85" />
}

/** A real Tenshu app icon (public/icons/apps) filling a slot, clipped to the launcher squircle
 *  the site uses elsewhere (.hub-icon, 22.5% radius). Both theme copies are drawn; CSS shows the
 *  one for the active theme. */
export function AppIcon({ app, box }: { readonly app: 'drive' | 'control'; readonly box: Box }) {
  const clip = useId()
  const { x, y, w, h } = box
  return (
    <g stroke="none">
      <clipPath id={clip}>
        <rect x={x} y={y} width={w} height={h} rx={w * 0.225} />
      </clipPath>
      {(['light', 'dark'] as const).map(theme => (
        <image
          key={theme}
          className={`art-app-icon--${theme}`}
          href={`/icons/apps/${app}${theme === 'dark' ? '-dark' : ''}.webp`}
          x={x}
          y={y}
          width={w}
          height={h}
          clipPath={`url(#${clip})`}
        />
      ))}
    </g>
  )
}
