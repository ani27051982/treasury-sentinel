// Author: Animesh Kumar Dubey
import { useState } from "react";
import type { CasePage, CaseSummary } from "./api";
import { left, money, rail, time } from "./format";
import { useLive } from "./live";
import { Loaded, Panel, Score, Status } from "./parts";

export function CaseTable({ cases, empty }: { cases: CaseSummary[]; empty: string }) {
  if (cases.length === 0) return <p className="quiet">{empty}</p>;
  return (
    <div className="table-wrap">
      <table>
        <thead><tr><th scope="col">Case</th><th scope="col">Payment</th><th scope="col">Risk</th><th scope="col">Status</th><th scope="col">Time</th></tr></thead>
        <tbody>
          {cases.map((item) => (
            <tr key={item.id}>
              <td><a className="case-link" href={`#/cases/${item.id}`}>{item.number}</a><small>{item.reason ?? "No single reason"}</small></td>
              <td><b>{money(item.amount, item.currency)}</b><small>{rail(item.rail)} from {item.accountId}</small></td>
              <td><Score value={item.score} /></td>
              <td><Status of={item} />{item.maker && <small>Proposed by {item.maker}</small>}</td>
              <td>{item.status === "CLOSED" ? `Opened ${time(item.openedAt)}` : left(item.dueAt)}</td>
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  );
}

const VIEWS = [
  ["Waiting", "OPEN,PROPOSED,CONFIRMED,CHECKING"],
  ["Needs a proposal", "OPEN"],
  ["Needs a second person", "PROPOSED"],
  ["Closed", "CLOSED"],
] as const;

export function Cases({ view = 0 }: { view?: number }) {
  const [chosen, choose] = useState({ view, page: 0 });
  const list = useLive<CasePage>(`/cases?status=${VIEWS[chosen.view][1]}&page=${chosen.page}`, 5);
  return (
    <Panel kicker="PAYMENTS HELD FOR PEOPLE" title="Cases">
      <div className="tabs" role="group" aria-label="Which cases">
        {VIEWS.map(([name], index) => (
          <button key={name} type="button" aria-pressed={index === chosen.view} onClick={() => choose({ view: index, page: 0 })}>{name}</button>
        ))}
      </div>
      <Loaded from={list}>
        {(data) => {
          const last = Math.max(Math.ceil(data.total / data.size) - 1, 0);
          return (
            <>
              <CaseTable cases={data.cases} empty="There is no such case." />
              <div className="pager">
                <button type="button" disabled={chosen.page === 0} onClick={() => choose({ ...chosen, page: chosen.page - 1 })}>Back</button>
                <span>Page {data.page + 1} of {last + 1}, {data.total} cases</span>
                <button type="button" disabled={chosen.page >= last} onClick={() => choose({ ...chosen, page: chosen.page + 1 })}>Next</button>
              </div>
            </>
          );
        }}
      </Loaded>
    </Panel>
  );
}
