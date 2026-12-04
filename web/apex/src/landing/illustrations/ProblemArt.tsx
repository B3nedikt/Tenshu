// M2 — Problem. "How big tech works today." The same phone and computer as
// M3 (homeScreens.tsx), but here an ordinary app on each device talks
// straight to a company's cloud, where your photos and documents sit
// readable. Flows are dashed and open — nothing protects them. The
// readable File/Image in the cloud is the deliberate contrast with
// AnswerArt, where the relay only ever holds data locked.
//
// The apps are generic on purpose: a solid tile, not a Tenshu icon, so
// the picture says "any app today", never "Tenshu's apps". Block2Problem
// names the three elements under and over the picture.
//
// Subtle motion (CSS, reduced-motion-gated — see index.css `.hero-flow`):
// a faint pulse travels each leak line, phone→cloud (uploading) and
// cloud→computer (the far side pulling data down).
//
// Style rules: docs/design/landing-illustrations.md.
import { Canvas, Cloud, Connector, File, Image } from './marks'
import { connectorPath, port, type Box } from './marks/geometry'
import { DESKTOP_DOCK, DESKTOP_TOP, PHONE_DOCK, PHONE_TOP } from './homeScreenGeometry'
import { DesktopHome, GenericApp, PhoneHome } from './homeScreens'

// The cloud sits where M3's relay sits: centred between the device frames,
// lifted into a row above them. Its bounding box is bigger than the drawn
// blob; LINE_GAP covers the difference.
const CLOUD = { x: 127, y: 16, w: 92 * 1.8, h: 54 * 1.8 }

const PHONE_TO_CLOUD = connectorPath(port(PHONE_TOP, 'right'), 'right', port(CLOUD, 'bottom', 0, 2), 'bottom')
const CLOUD_TO_DESKTOP = connectorPath(port(CLOUD, 'bottom', 1, 2), 'bottom', port(DESKTOP_TOP, 'left'), 'left')

/** The slot this picture does not use, filled like every other placeholder app. */
function DimApp({ box }: { readonly box: Box }) {
  return <rect x={box.x + 1} y={box.y + 1} width={box.w - 2} height={box.h - 2} rx="3.5" fill="currentColor" stroke="none" opacity="0.2" />
}

export function ProblemArt() {
  return (
    <Canvas label="An app on your phone and an app on your computer both send your photos and documents to a company's cloud, where they sit readable">
      <PhoneHome />
      <GenericApp box={PHONE_TOP} />
      <DimApp box={PHONE_DOCK} />

      <Cloud x={CLOUD.x} y={CLOUD.y} scale={1.8} />
      <g opacity="0.85">
        <Image x={165} y={68} scale={0.6} />
        <File x={227} y={62} scale={0.6} />
      </g>

      <DesktopHome />
      <GenericApp box={DESKTOP_TOP} />
      <DimApp box={DESKTOP_DOCK} />

      {/* Open, unprotected flows (dashed): each app straight into the cloud,
          fanned on the cloud's bottom edge so they don't overlap. */}
      <Connector from={{ box: PHONE_TOP, side: 'right' }} to={{ box: CLOUD, side: 'bottom', index: 0, count: 2 }} exposed />
      <Connector from={{ box: DESKTOP_TOP, side: 'left' }} to={{ box: CLOUD, side: 'bottom', index: 1, count: 2 }} exposed />

      <path className="hero-flow" d={PHONE_TO_CLOUD} />
      <path className="hero-flow" d={CLOUD_TO_DESKTOP} style={{ animationDelay: '-3.25s' }} />
    </Canvas>
  )
}
