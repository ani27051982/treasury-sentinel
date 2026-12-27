// Author: Animesh Kumar Dubey
import { useState } from "react";
import { has, post, type Action, type Advice, type CaseDetail, type Proposal } from "./api";
import { exact, left, money, percent, rail, time, words } from "./format";
import { useAction, useLive } from "./live";
import { Loaded, Panel, Refusal, Score, Status, waits } from "./parts";

const DOES = { RELEASE: "Release the payment", REJECT: "Send the payment back", ESCALATE: "Look closer before you decide" };

export function CaseView({ id }: { id: string }) {
  const live = useLive<CaseDetail>(`/cases/${encodeURIComponent(id)}`, 3);
  return (
    <>
      <a className="text-link back" href="#/cases">Back to all cases</a>
      <Loaded from={live}>
        {(item) => (
          <div className="content-grid">
            <div className="stack">
              <Facts item={item} />
              <Investigation item={item} reload={live.reload} />
            </div>
            <div className="stack">
              <Decision item={item} reload={live.reload} />
              <History item={item} />
            </div>
          </div>
        )}
      </Loaded>
    </>
  );
}

function Facts({ item }: { item: CaseDetail }) {
  const facts: [string, string][] = [
    ["From", item.accountId],
    ["To", `Account ${item.beneficiary} in ${new Intl.DisplayNames("en", { type: "region" }).of(item.beneficiaryCountry)}`],
    ["Rail", rail(item.rail)],
    ["In euros", exact(item.amountEur, "EUR")],
    ["Purpose", item.purpose ?? "None given"],
    ["Asked for", time(item.requestedAt)],
  ];
  const heaviest = Math.max(...item.reasons.map((reason) => reason.weight), 0.01);
  return (
    <Panel kicker={item.number} title={exact(item.amount, item.currency)} side={<Status of={item} />}>
      <dl className="facts">{facts.map(([name, value]) => <div key={name}><dt>{name}</dt><dd>{value}</dd></div>)}</dl>
      <h3>Why it was held <Score value={item.score} /></h3>
      <ul className="reasons">
        {item.reasons.map((reason) => (
          <li key={reason.code}>
            <span>{reason.text}</span>
            <i className="weight" aria-hidden="true"><i style={{ width: `${(Math.max(reason.weight, 0) / heaviest) * 100}%` }} /></i>
          </li>
        ))}
      </ul>
      <p className="quiet">{item.modelVersion ? `Scored by ${item.modelVersion}. A longer bar means that the reason weighed more.` : "No model scored it, so it was held to be safe."}</p>
    </Panel>
  );
}

function Investigation({ item, reload }: { item: CaseDetail; reload: () => Promise<void> }) {
  const { busy, error, run } = useAction();
  const again = has("risk-officer") && waits(item) && (
    <button type="button" className="plain" disabled={busy} onClick={() => run(async () => { await post(`/cases/${item.id}/investigations`); await reload(); })}>
      Investigate again
    </button>
  );
  return (
    <Panel kicker="ADVICE, NOT A DECISION" title="Investigation" side={again}>
      <Refusal text={error} />
      {item.recommendation ? <AdviceText advice={item.recommendation} at={item.recommendedAt!} /> : <p className="quiet">The evidence is being gathered. You can decide without it.</p>}
    </Panel>
  );
}

function AdviceText({ advice, at }: { advice: Advice; at: string }) {
  return (
    <>
      <p className="advice"><b>{DOES[advice.action]}</b> <span className="quiet">{percent(advice.confidence)} sure, {time(at)}</span></p>
      <p>{advice.summary}</p>
      <h3>Next steps</h3>
      <ol className="steps">{advice.nextSteps.map((step) => <li key={step}>{step}</li>)}</ol>
      {advice.liquidity && (
        <p className={advice.liquidity.belowMinimum ? "notice warn" : ""}>
          {advice.liquidity.belowMinimum
            ? `A release would take the company ${money(-advice.liquidity.lowestHeadroomEur)} below its minimum balance.`
            : `After a release, at least ${money(advice.liquidity.lowestHeadroomEur)} stay above the minimum balance.`}
        </p>
      )}
      <h3>How far the advice can be trusted</h3>
      <ul className="checks">
        {advice.checks.map((check) => (
          <li key={check.name} className={check.passed ? "yes" : "no"}><b>{check.passed ? "Yes" : "No"}, {check.name}.</b> {check.detail}</li>
        ))}
      </ul>
      {advice.similarCases.length > 0 && <Sources title="Similar cases that people decided" list={advice.similarCases} />}
      {advice.documents.length > 0 && <Sources title="Policies and playbooks" list={advice.documents} />}
    </>
  );
}

const Sources = ({ title, list }: { title: string; list: Advice["documents"] }) => (
  <>
    <h3>{title}</h3>
    {list.map((source) => (
      <details key={source.id}>
        <summary>{source.title}{source.outcome && `, ${source.outcome.toLowerCase()}`}</summary>
        <p>{source.text}</p>
      </details>
    ))}
  </>
);

function Decision({ item, reload }: { item: CaseDetail; reload: () => Promise<void> }) {
  const open = item.proposals.find((proposal) => proposal.status === "OPEN");
  const agreed = item.proposals.some((proposal) => proposal.status === "CONFIRMED");
  return (
    <Panel kicker="TWO PEOPLE" title="Decision" side={waits(item) && <span className="due">{left(item.dueAt)}</span>}>
      {item.status === "OPEN" && (has("risk-officer") ? <Propose item={item} reload={reload} /> : <p className="quiet">A risk officer has to propose what to do.</p>)}
      {open && <Answer key={open.id} item={item} proposal={open} reload={reload} />}
      {(item.status === "CONFIRMED" || item.status === "CHECKING") && <p>{agreed ? "Both people agreed." : "Nobody decided in time, so the payment is rejected."} The payment rail is being told, and asked again if it stays silent.</p>}
      {item.status === "CLOSED" && <p>This case is closed since {time(item.closedAt!)}.</p>}
      {waits(item) && <p className="quiet">Without a decision the payment is rejected when the time is over.</p>}
    </Panel>
  );
}

function Propose({ item, reload }: { item: CaseDetail; reload: () => Promise<void> }) {
  const [action, setAction] = useState<Action>();
  const [rationale, setRationale] = useState("");
  const { busy, error, run } = useAction();
  return (
    <form onSubmit={(event) => { event.preventDefault(); void run(async () => { await post(`/cases/${item.id}/proposals`, { action, rationale: rationale.trim() }); await reload(); }); }}>
      <Refusal text={error} />
      <fieldset>
        <legend>What do you propose?</legend>
        {(["RELEASE", "REJECT"] as const).map((choice) => (
          <label key={choice} className="choice"><input type="radio" name="action" checked={action === choice} onChange={() => setAction(choice)} /> {DOES[choice]}</label>
        ))}
      </fieldset>
      <label>Why<textarea value={rationale} maxLength={1000} rows={4} onChange={(event) => setRationale(event.target.value)} placeholder="What did you check, and with whom?" /></label>
      <button type="submit" disabled={busy || !action || rationale.trim().length < 10}>Propose</button>
      {item.needsSenior && <p className="quiet">A payment of this size needs a senior approver as the second person.</p>}
    </form>
  );
}

function Answer({ item, proposal, reload }: { item: CaseDetail; proposal: Proposal; reload: () => Promise<void> }) {
  const [note, setNote] = useState("");
  const { busy, error, run } = useAction();
  const answer = (choice: "CONFIRM" | "DECLINE") =>
    run(async () => {
      await post(`/cases/${item.id}/confirmations`, { proposalId: proposal.id, answer: choice, note: note.trim() || null });
      await reload();
    });
  const may = has("senior-approver") || (has("approver") && !item.needsSenior);
  return (
    <>
      <blockquote><b>{DOES[proposal.action]}</b><p>{proposal.rationale}</p><footer>{proposal.maker}, {time(proposal.createdAt)}</footer></blockquote>
      <Refusal text={error} />
      {proposal.yours ? (
        <p className="quiet">You proposed this, so another person has to confirm it.</p>
      ) : !may ? (
        <p className="quiet">{item.needsSenior ? "A senior approver" : "An approver"} has to confirm it.</p>
      ) : (
        <>
          <label>Note<textarea value={note} maxLength={1000} rows={2} onChange={(event) => setNote(event.target.value)} /></label>
          <div className="actions">
            <button type="button" disabled={busy} onClick={() => answer("CONFIRM")}>Confirm: {DOES[proposal.action].toLowerCase()}</button>
            <button type="button" className="plain" disabled={busy} onClick={() => answer("DECLINE")}>Decline the proposal</button>
          </div>
        </>
      )}
    </>
  );
}

function History({ item }: { item: CaseDetail }) {
  const lines = [
    { at: item.openedAt, text: "The payment was held", more: "" },
    ...item.proposals.map((p) => ({ at: p.createdAt, text: `${p.maker} proposed: ${DOES[p.action].toLowerCase()}`, more: p.rationale })),
    ...item.proposals.filter((p) => p.decidedAt).map((p) => ({
      at: p.decidedAt!,
      text: p.checker ? `${p.checker} ${p.status === "CONFIRMED" ? "confirmed" : "declined"} it` : "Nobody answered in time",
      more: p.note ?? "",
    })),
    ...item.commands.map((c) => ({
      at: c.updatedAt,
      text: `Command to the rail: ${words(c.status).toLowerCase()}`,
      more: [c.reference, c.detail, c.statusChecks > 0 && `asked ${c.statusChecks} times`].filter(Boolean).join(", "),
    })),
  ].sort((a, b) => a.at.localeCompare(b.at));
  return (
    <Panel kicker="WHAT HAPPENED" title="History">
      <ol className="timeline">
        {lines.map((line) => <li key={line.at + line.text}><time dateTime={line.at}>{time(line.at)}</time><b>{line.text}</b>{line.more && <p>{line.more}</p>}</li>)}
      </ol>
    </Panel>
  );
}
