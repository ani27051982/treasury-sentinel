// Author: Animesh Kumar Dubey
import { useState, type ReactNode } from "react";
import { post, type CasePage, type Liquidity, type ScenarioRequest, type ScenarioRun } from "./api";
import { Fan } from "./charts";
import { day, exact, money, time } from "./format";
import { useAction, useLive } from "./live";
import { Loaded, Panel, Refusal } from "./parts";

const EMPTY: ScenarioRequest = { name: "", fundings: [], delays: [], rateMoves: [], releases: [], outflowPercent: 0 };

/** A list of small rows that a person can add to and take from. */
function Rows<T>({ title, add, items, fresh, most = 10, change, children }: {
  title: string; add: string; items: T[]; fresh: T; most?: number; change: (items: T[]) => void; children: (item: T, set: (changes: Partial<T>) => void) => ReactNode;
}) {
  return (
    <fieldset>
      <legend>{title}</legend>
      {items.map((item, index) => (
        <div className="row" key={index}>
          {children(item, (changes) => change(items.map((other, i) => (i === index ? { ...other, ...changes } : other))))}
          <button type="button" className="plain" aria-label={`Remove ${title.toLowerCase()} ${index + 1}`} onClick={() => change(items.filter((_, i) => i !== index))}>Remove</button>
        </div>
      ))}
      <button type="button" className="plain" disabled={items.length >= most} onClick={() => change([...items, fresh])}>{add}</button>
    </fieldset>
  );
}

const Amount = ({ label, value, set, ...limits }: { label: string; value: number; set: (value: number) => void; min?: number; max?: number; step?: string }) => (
  <label>{label}<input type="number" required value={Number.isNaN(value) ? "" : value} onChange={(event) => set(event.target.valueAsNumber)} {...limits} /></label>
);

export function Scenarios() {
  const liquidity = useLive<Liquidity>("/liquidity", 60);
  const held = useLive<CasePage>("/cases?status=OPEN,PROPOSED", 60);
  const recent = useLive<ScenarioRun[]>("/scenarios", 60);
  const [request, setRequest] = useState(EMPTY);
  const [run, setRun] = useState<ScenarioRun>();
  const { busy, error, run: act } = useAction();
  const set = (changes: Partial<ScenarioRequest>) => setRequest((old) => ({ ...old, ...changes }));
  const shown = run ?? recent.data?.[0];
  return (
    <Loaded from={liquidity}>
      {(data) => {
        const currencies = data.currencies.map((c) => c.currency);
        // The euro cannot move against itself.
        const foreign = currencies.filter((c) => c !== "EUR");
        // A payment that was ticked and decided since can no longer be released, and its box is gone.
        const releases = request.releases.filter((id) => held.data?.cases.some((item) => item.id === id));
        const Currency = (value: string, choose: (currency: string) => void, from = currencies) => (
          <label>Currency<select value={value} onChange={(event) => choose(event.target.value)}>{from.map((c) => <option key={c}>{c}</option>)}</select></label>
        );
        const first = currencies[0] ?? "EUR";
        return (
          <div className="content-grid">
            <div className="stack">
              {shown ? <Result run={shown} minimum={data.minimumEur} /> : <Panel kicker="RESULT" title="Nothing tried yet"><p className="quiet">Describe a change and see what it does to the next seven days.</p></Panel>}
              <Panel kicker="LAST TEN" title="Earlier runs">
                <Loaded from={recent}>
                  {(runs) => runs.length === 0 ? <p className="quiet">None.</p> : (
                    <ul className="runs">
                      {runs.map((old) => (
                        <li key={old.id}><button type="button" className="plain" aria-pressed={old.id === shown?.id} onClick={() => setRun(old)}>{old.request.name}</button><span className="quiet">{old.requestedBy}, {time(old.at)}</span></li>
                      ))}
                    </ul>
                  )}
                </Loaded>
              </Panel>
            </div>
            <Panel kicker="NOTHING IS BOOKED" title="What if">
              <form onSubmit={(event) => { event.preventDefault(); void act(async () => { setRun(await post<ScenarioRun>("/scenarios", { ...request, releases, name: request.name.trim() })); await recent.reload(); }); }}>
                <Refusal text={error} />
                <label>Name<input required maxLength={80} value={request.name} onChange={(event) => set({ name: event.target.value })} placeholder="Weak dollar and a late customer" /></label>
                <Amount label="Outflows, percent more or less" value={request.outflowPercent} min={-50} max={200} set={(outflowPercent) => set({ outflowPercent })} />
                <Rows title="Money comes in" add="Add money" items={request.fundings} fresh={{ currency: first, amount: 500_000, day: 1 }} change={(fundings) => set({ fundings })}>
                  {(item, edit) => <>{Currency(item.currency, (currency) => edit({ currency }))}<Amount label="Amount" min={1} value={item.amount} set={(amount) => edit({ amount })} /><Amount label="On day" min={1} max={7} value={item.day} set={(on) => edit({ day: on })} /></>}
                </Rows>
                <Rows title="A payment leaves later" add="Add a delay" items={request.delays} fresh={{ currency: first, amount: 500_000, day: 1, by: 2 }} change={(delays) => set({ delays })}>
                  {(item, edit) => <>{Currency(item.currency, (currency) => edit({ currency }))}<Amount label="Amount" min={1} value={item.amount} set={(amount) => edit({ amount })} /><Amount label="Planned day" min={1} max={7} value={item.day} set={(on) => edit({ day: on })} /><Amount label="Days later" min={1} max={7} value={item.by} set={(by) => edit({ by })} /></>}
                </Rows>
                <Rows title="Exchange rates move" add="Add a move" items={request.rateMoves} fresh={{ currency: foreign[0], percent: -5 }} most={foreign.length && 10} change={(rateMoves) => set({ rateMoves })}>
                  {(item, edit) => <>{Currency(item.currency, (currency) => edit({ currency }), foreign)}<Amount label="Percent against the euro" min={-50} max={50} step="0.1" value={item.percent} set={(percent) => edit({ percent })} /></>}
                </Rows>
                <fieldset>
                  <legend>Held payments are released</legend>
                  {held.data?.cases.map((item) => (
                    <label key={item.id} className="choice">
                      <input type="checkbox" checked={request.releases.includes(item.id)} onChange={(event) => set({ releases: event.target.checked ? [...request.releases, item.id] : request.releases.filter((id) => id !== item.id) })} />
                      {item.number}, {exact(item.amount, item.currency)}
                    </label>
                  ))}
                  {!held.data?.cases.length && <p className="quiet">No payment is held.</p>}
                </fieldset>
                <button type="submit" disabled={busy}>Work it out</button>
              </form>
            </Panel>
          </div>
        );
      }}
    </Loaded>
  );
}

function Result({ run, minimum }: { run: ScenarioRun; minimum: number }) {
  const { result } = run;
  const change = result.lowestHeadroomEur - result.lowestHeadroomBaseEur;
  return (
    <Panel kicker="RESULT" title={run.request.name}>
      <p className={`notice ${result.daysBelowMinimum.length > 0 ? "warn" : "good"}`}>{result.advice}</p>
      <Fan days={result.base} changed={result.days} minimum={minimum} label={`Forecast with and without: ${run.request.name}`} />
      <dl className="facts">
        <div><dt>Lowest point above the minimum</dt><dd>{money(result.lowestHeadroomEur)} on {day(result.lowestDay)}</dd></div>
        <div><dt>Compared with the forecast</dt><dd>{change > 0 ? "+" : ""}{money(change)}</dd></div>
        <div><dt>From exchange rates</dt><dd>{money(result.revaluationEur)}</dd></div>
      </dl>
    </Panel>
  );
}
