import type { Recap, RecapSegment, SegmentStyle } from '@/lib/wrapped';
import styles from '../admin.module.css';

const CLASS: Record<SegmentStyle, string> = {
  hl: styles.segHl as string,
  money: styles.segMoney as string,
  muted: styles.segMuted as string,
  strong: styles.segStrong as string,
};

function Segment({ segment }: { segment: RecapSegment }) {
  // The text is a React text child, so markup in a player or firm name shows as typed.
  return segment.s ? <span className={CLASS[segment.s]}>{segment.t}</span> : <>{segment.t}</>;
}

/** The recap's screens as cards, styled like Treasury's dialog: highlight blue, money green, muted grey, strong bold. */
export function RecapCards({ recap }: { recap: Recap }) {
  return (
    <div className={styles.recapGrid}>
      {recap.screens.map((screen, i) => (
        <section key={i} className={styles.recapCard} aria-labelledby={`recap-screen-${i}`}>
          <span className={styles.recapStep}>Screen {i + 1} of {recap.screens.length}</span>
          <h3 id={`recap-screen-${i}`}>{screen.title}</h3>
          {screen.lines.map((line, j) => (
            <p key={j}>{line.map((segment, k) => <Segment key={k} segment={segment} />)}</p>
          ))}
        </section>
      ))}
    </div>
  );
}
