// Author: Animesh Kumar Dubey
import type { Liquidity } from "./api";
import { Fan } from "./charts";
import { day, money, time } from "./format";
import { useLive } from "./live";
import { Loaded, Panel } from "./parts";

export const lines = (data: Liquidity) => data.days.map((d) => ({ day: d.day, low: d.lowEur, middle: d.middleEur, high: d.highEur }));

export function Money() {
  const live = useLive<Liquidity>("/liquidity", 15);
  return (
    <Loaded from={live}>
      {(data) => (
        <>
          <section className="metrics three" aria-label="Liquidity">
            <article className="metric-card teal"><span className="metric-label">AVAILABLE NOW</span><strong>{money(data.availableEur)}</strong></article>
            <article className="metric-card blue"><span className="metric-label">MINIMUM BALANCE</span><strong>{money(data.minimumEur)}</strong></article>
            <article className={`metric-card ${data.headroomEur < 0 ? "amber" : "violet"}`}><span className="metric-label">ABOVE THE MINIMUM</span><strong>{money(data.headroomEur)}</strong></article>
          </section>
          <Panel kicker="ALL CURRENCIES IN EUROS" title="The next seven days" side={<a className="text-link" href="#/scenarios">Try a what-if</a>}>
            {data.currencies.some((c) => c.old) && <div className="notice warn" role="status">Part of this forecast is older than it should be. It is the last one that worked.</div>}
            {data.days.length > 0 ? <Fan days={lines(data)} minimum={data.minimumEur} label="Forecast of the balance for the next seven days" /> : <p className="quiet">A forecast needs 28 days of balances.</p>}
            {data.holidays.length > 0 && <p className="quiet">Bank holidays: {data.holidays.map((h) => `${h.name} (${day(h.day)})`).join(", ")}</p>}
          </Panel>
          <div className="content-grid even">
            <Panel kicker="CLOSING OR LIVE" title="Balances">
              <div className="table-wrap">
                <table>
                  <thead><tr><th scope="col">Account</th><th scope="col">Balance</th><th scope="col">Credit line</th><th scope="col">As of</th></tr></thead>
                  <tbody>{data.positions.map((p) => <tr key={p.accountId}><td>{p.accountId}</td><td><b>{money(p.balance, p.currency)}</b></td><td>{p.creditLimit ? money(p.creditLimit, p.currency) : "None"}</td><td>{time(p.asOf)}</td></tr>)}</tbody>
                </table>
              </div>
            </Panel>
            <Panel kicker="FORECASTS" title="By currency">
              <div className="table-wrap">
                <table>
                  <thead><tr><th scope="col">Currency</th><th scope="col">Available</th><th scope="col">In euros</th><th scope="col">Forecast</th></tr></thead>
                  <tbody>{data.currencies.map((c) => <tr key={c.currency}><td>{c.currency}</td><td><b>{money(c.available, c.currency)}</b></td><td>{money(c.availableEur)}</td><td>{c.forecast ? <>{c.forecast.modelVersion}<small>{time(c.madeAt!)}</small></> : "None yet"}</td></tr>)}</tbody>
                </table>
              </div>
            </Panel>
          </div>
        </>
      )}
    </Loaded>
  );
}
