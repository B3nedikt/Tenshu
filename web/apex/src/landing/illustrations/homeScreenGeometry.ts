// The geometry of the two home screens that homeScreens.tsx draws: the frames, the launcher and
// dock grids, and the app slots the illustrations anchor their connectors to. It lives apart from
// the components so fast refresh keeps working (react-refresh/only-export-components).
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
export const TILE = 13
const ICON = 15

export const PHONE_TILES: readonly { readonly cx: number; readonly cy: number }[] = [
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

export const DOCK_D_TILES: readonly { readonly cx: number; readonly cy: number }[] = [
  { cx: 358, cy: 209 }, { cx: 376, cy: 209 }, { cx: 394, cy: 209 },
]
