// Author: Animesh Kumar Dubey
import type { ReactNode } from "react";
import type { CaseStatus, Outcome } from "./api";
import type { Live } from "./live";

export function Panel({ kicker, title, side, children }: { kicker: string; title: string; side?: ReactNode; children: ReactNode }) {
  return (
    <section className="panel" aria-label={title}>
      <div className="panel-heading">
        <div>
          <span className="eyebrow">{kicker}</span>
          <h2>{title}</h2>
        </div>
        {side}
      </div>
      {children}
    </section>
  );
}

/** Shows data as soon as there is some, and a note when the newest try did not work. */
export function Loaded<T>({ from, children }: { from: Live<T>; children: (data: T) => ReactNode }) {
  return (
    <>
      {from.error && (
        <div className="notice bad" role="alert">
          {from.error}
          {from.data && " What you see is the last answer."}
        </div>
      )}
      {from.data ? children(from.data) : !from.error && <p className="quiet" role="status">Loading</p>}
    </>
  );
}

export const Refusal = ({ text }: { text?: string }) => (text ? <div className="notice bad" role="alert">{text}</div> : null);

const LABELS: Record<CaseStatus | Outcome, [string, string]> = {
  OPEN: ["Needs a proposal", "review"],
  PROPOSED: ["Needs a second person", "second"],
  CONFIRMED: ["Command on its way", "moving"],
  CHECKING: ["Asking the rail", "moving"],
  CLOSED: ["Closed", "rejected"],
  RELEASED: ["Released", "approved"],
  REJECTED: ["Rejected", "rejected"],
  EXPIRED: ["Rejected, nobody decided in time", "rejected"],
  REFUSED: ["The rail refused", "rejected"],
};

/** Only a case without a decision can run out of time. */
export const waits = (item: { status: CaseStatus }) => item.status === "OPEN" || item.status === "PROPOSED";

export function Status({ of }: { of: { status: CaseStatus; outcome: Outcome | null } }) {
  const [text, look] = LABELS[of.outcome ?? of.status];
  return <span className={`status ${look}`}>{text}</span>;
}

export function Score({ value }: { value: number | null }) {
  if (value === null) return <span className="score none">No score</span>;
  const points = Math.round(value * 100);
  return <span className={`score ${points >= 70 ? "high" : points >= 40 ? "medium" : "low"}`} title="Risk score out of 100">{points}</span>;
}
