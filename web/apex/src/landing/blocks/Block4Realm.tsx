// Block 4 — Your Realm. Copy: web-about-tenshu-public.md §6–§7.
// The realm is the core concept (your data, photos, devices, and what
// you own), it's E2EE across your devices, and devices come and go.
// The honest-about-the-limits material (formerly Block 5, its own
// section) is the last of the four points here: it only makes sense as
// part of the realm story, and as a full-width block it read as a
// disclaimer.
//
// Skimmable: the heading, the subhead and the paragraph that defines a
// realm are always visible; each point shows a title and a one-line
// summary and folds out to the full text (PointList). The trust beat
// the tone guide (§12) calls load-bearing stays one click away, with the
// threat-model link inside it.
//
// Visual: the "realm ring" (RealmArt) per §6, deliberately without the
// relay. Two-column grid like the hero: copy beside the ring on desktop,
// ring below the copy on mobile.
import { Trans, useTranslation } from 'react-i18next'
import { RealmArt } from '../illustrations/RealmArt'
import { PointList } from './PointList'
import { Section } from './Section'

export const THREAT_MODEL_HREF = 'https://github.com/B3nedikt/Tenshu/blob/master/docs/sync/threat-model.md'

export function Block4Realm() {
  const { t } = useTranslation('landing')
  const plain = (id: 'e2ee' | 'servers' | 'devices') => ({
    id,
    title: t(`block4.points.${id}.title`),
    summary: t(`block4.points.${id}.summary`),
    body: <p>{t(`block4.points.${id}.body`)}</p>,
  })
  return (
    <Section id="realm" tone="tinted">
      <div className="grid items-center gap-10 md:grid-cols-2">
        <div>
          {/* Two-level headline: "Your realm." reads as the named
              concept (the Tenshu term) and the smaller line below
              describes what the concept is. */}
          <h2 className="text-4xl font-semibold tracking-tight sm:text-5xl">
            {t('block4.heading')}
          </h2>
          <p className="mt-3 text-xl text-text-2 sm:text-2xl">
            {t('block4.subhead')}
          </p>
          <p className="mt-6 text-lg text-text-2">
            <Trans ns="landing" i18nKey="block4.body1" components={{ em: <em /> }} />
          </p>
          <div className="mt-8">
            <PointList
              points={[
                plain('e2ee'),
                plain('servers'),
                plain('devices'),
                {
                  id: 'limits',
                  title: t('block4.points.limits.title'),
                  summary: t('block4.points.limits.summary'),
                  body: (
                    <>
                      <p>
                        <Trans ns="landing" i18nKey="block4.points.limits.body1" components={{ em: <em /> }} />
                      </p>
                      <p>
                        <Trans
                          ns="landing"
                          i18nKey="block4.points.limits.body2"
                          components={{
                            threatModel: (
                              <a href={THREAT_MODEL_HREF} className="font-medium text-text underline-offset-4 hover:underline" />
                            ),
                          }}
                        />
                      </p>
                    </>
                  ),
                },
              ]}
            />
          </div>
        </div>
        <RealmArt />
      </div>
    </Section>
  )
}
