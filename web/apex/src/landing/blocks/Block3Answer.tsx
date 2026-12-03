// Block 3 — Tenshu's Answer. Contrast illustration to Block 2: the same
// phone and computer, but Drive talks only to Control on each device,
// and Control is the one app that reaches the relay (which only ever
// sees encrypted data). Headline echoes the bridge label from Block 2
// ("How it should be"). Bridges down to Block 4 via a bare chevron.
//
// Full-screen page (same shape as Block 2 and the hero): illustration
// on top, headline + copy centred, chevron pinned to the bottom. The
// picture's elements are named over it (DiagramLabels), and a legend
// says what the two app icons are, with the same icons: beside the
// picture from laptop width (lg), under it on smaller screens.
import { useTranslation } from 'react-i18next'
import { AnswerArt } from '../illustrations/AnswerArt'
import { DiagramLabels } from '../illustrations/DiagramLabels'
import { NextSectionLink, Section } from './Section'

const LEGEND = ['control', 'drive'] as const

function LegendIcon({ app }: { readonly app: (typeof LEGEND)[number] }) {
  return (
    <span className="block size-10 shrink-0 overflow-hidden rounded-[22.5%]">
      <img className="art-app-icon--light size-full" src={`/icons/apps/${app}.webp`} alt="" />
      <img className="art-app-icon--dark size-full" src={`/icons/apps/${app}-dark.webp`} alt="" />
    </span>
  )
}

export function Block3Answer() {
  const { t } = useTranslation('landing')
  return (
    <Section id="answer" screen>
      <div className="flex flex-1 flex-col items-center justify-center text-center">
        <div className="grid w-full max-w-2xl items-center gap-8 md:max-w-3xl lg:max-w-5xl lg:grid-cols-[minmax(0,1fr)_17rem] lg:gap-12">
          <DiagramLabels phone={t('block3.labels.phone')} middle={t('block3.labels.relay')} computer={t('block3.labels.computer')}>
            <AnswerArt />
          </DiagramLabels>
          <ul className="mx-auto grid max-w-md gap-5 text-left sm:grid-cols-2 lg:max-w-none lg:grid-cols-1">
            {LEGEND.map(app => (
              <li key={app} className="flex items-start gap-3">
                <LegendIcon app={app} />
                <div>
                  <p className="font-semibold">{t(`block3.legend.${app}.name`)}</p>
                  <p className="mt-0.5 text-sm text-text-2">{t(`block3.legend.${app}.body`)}</p>
                </div>
              </li>
            ))}
          </ul>
        </div>
        <h2 className="mt-10 text-3xl font-semibold tracking-tight sm:text-4xl">
          {t('block3.heading')}
        </h2>
        <p className="mx-auto mt-6 max-w-4xl text-lg text-text-2">
          {t('block3.body1')}
        </p>
        <p className="mx-auto mt-6 max-w-4xl text-lg text-text-2">
          {t('block3.body2')}
        </p>
      </div>
      <div className="flex justify-center pt-10">
        <NextSectionLink to="#realm" ariaLabel={t('block3.bridgeAriaLabel')} />
      </div>
    </Section>
  )
}
