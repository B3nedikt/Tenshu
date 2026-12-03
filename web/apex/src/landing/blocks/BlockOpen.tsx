// "Open and extendable." — the developer story in one section: build a
// private app (the SDKs and the Tenshu IDL, web-about-tenshu-public.md
// §9a) and get it to people (the App Console and Tenshu Rei). It merges
// the former Developers and Publishing blocks, which told one story in
// two full-height walls of text. Each half is a point (PointList): its
// old heading is the title, a one-line summary for the skimming reader,
// the full text folded out, and the Vision page one link away.
//
// ⚠ None of it is shipped, so the section carries one "In planning"
// badge and the copy stays in the future tense. Move it to "In
// progress" only once there is something a developer can install.
import { useTranslation } from 'react-i18next'
import { Link } from 'react-router'
import { VISION_HREF } from '../marketingNav'
import { PointList } from './PointList'
import { StatusBadge } from './Placeholders'
import { Section } from './Section'

export function BlockOpen() {
  const { t } = useTranslation('landing')
  const point = (id: 'build' | 'publish') => ({
    id,
    title: t(`open.points.${id}.title`),
    summary: t(`open.points.${id}.summary`),
    body: (
      <>
        <p>{t(`open.points.${id}.body1`)}</p>
        <p>{t(`open.points.${id}.body2`)}</p>
      </>
    ),
  })
  return (
    <Section id="developers">
      <div className="mx-auto max-w-3xl">
        <StatusBadge status="planning" />
        <h2 className="mt-4 text-3xl font-semibold tracking-tight">{t('open.heading')}</h2>
        <p className="mt-4 text-lg text-text-2">{t('open.lede')}</p>
        <div className="mt-8">
          <PointList points={[point('build'), point('publish')]} />
        </div>
        <p className="mt-6 text-base">
          <Link to={VISION_HREF} className="font-medium text-text underline-offset-4 hover:underline">
            {t('open.visionLink')}
          </Link>
        </p>
      </div>
    </Section>
  )
}
