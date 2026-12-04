// M3 — Answer. "How it should be." The same rule on every device:
// your app (Drive) only ever talks to Control — the proxy app — on
// that device; Control is the only thing that reaches the network.
// Composition follows M2: the two devices sit in a lower row and the
// relay sits centred (by the device frames, not the apps) in a row
// above them.
//
// Both devices are the shared home screens (homeScreens.tsx): a phone
// launcher and a macOS desktop, every app a dimmed placeholder except
// Control and Drive, drawn with their real app icons so they read as
// the real apps among many. M2 draws the same two devices with generic
// apps talking straight to a cloud, so the pair reads as before/after.
//
// Every sync hop is drawn in the hero's line style (see Hop): a faint
// static base with an animated flow pulse on top, so all four lines
// match instead of mixing a solid stub with the gray connectors.
//
// Drive and Control are the one documented break from the one-colour
// rule: their real launcher icons (light + dark copies, switched by
// theme in index.css). The legend beside the picture (Block3Answer)
// repeats both icons with what each app does. Style rules in
// docs/design/landing-illustrations.md.
import { Canvas, Relay, type PortSpec } from './marks'
import { connectorPath, port } from './marks/geometry'
import { DESKTOP_DOCK, DESKTOP_TOP, PHONE_DOCK, PHONE_TOP } from './homeScreenGeometry'
import { AppIcon, DesktopHome, PhoneHome } from './homeScreens'

const RELAY = { x: 174, y: 12, w: 72, h: 108 }

// One sync hop, drawn in the hero's two-layer line style: a faint static
// base (the legible frame) plus a `.hero-flow` pulse that travels the
// same path (animated, reduced-motion-gated — see index.css). `gap` is
// the padding trimmed off both ends so the line clears the icons; the
// staggered `delay` keeps the pulses from firing in unison.
function Hop({
  from,
  to,
  gap = 12,
  delay = 0,
}: {
  readonly from: PortSpec
  readonly to: PortSpec
  readonly gap?: number
  readonly delay?: number
}) {
  const fp = port(from.box, from.side, from.index ?? 0, from.count ?? 1)
  const tp = port(to.box, to.side, to.index ?? 0, to.count ?? 1)
  const d = connectorPath(fp, from.side, tp, to.side, gap)
  return (
    <>
      <path d={d} opacity="0.4" />
      <path d={d} className="hero-flow" style={{ animationDelay: `${delay}s` }} />
    </>
  )
}

export function AnswerArt() {
  return (
    <Canvas label="On both your phone and your computer, Drive talks only to Control, the Tenshu app on that device. Control is the only app that reaches the Tenshu relay server, which only ever holds your data encrypted">
      <PhoneHome />
      {/* Control (the proxy) in row 1, Drive in the dock below it. */}
      <AppIcon app="control" box={PHONE_TOP} />
      <AppIcon app="drive" box={PHONE_DOCK} />

      {/* The relay — only ever holds the data locked. Centred between
          the two device frames and lifted into a row above them. */}
      <Relay x={RELAY.x} y={RELAY.y} />

      <DesktopHome />
      {/* Control as the foreground app, Drive in the dock below it. */}
      <AppIcon app="control" box={DESKTOP_TOP} />
      <AppIcon app="drive" box={DESKTOP_DOCK} />

      {/* Drive → Control on each device, then Control → relay (the relay's
          two connectors fan out on its bottom edge). Staggered pulses. */}
      <Hop from={{ box: PHONE_DOCK, side: 'top' }} to={{ box: PHONE_TOP, side: 'bottom' }} delay={0} />
      <Hop from={{ box: PHONE_TOP, side: 'right' }} to={{ box: RELAY, side: 'bottom', index: 0, count: 2 }} delay={-1.6} />
      <Hop from={{ box: DESKTOP_DOCK, side: 'top' }} to={{ box: DESKTOP_TOP, side: 'bottom' }} delay={-3.2} />
      <Hop from={{ box: DESKTOP_TOP, side: 'left' }} to={{ box: RELAY, side: 'bottom', index: 1, count: 2 }} delay={-4.8} />
    </Canvas>
  )
}
