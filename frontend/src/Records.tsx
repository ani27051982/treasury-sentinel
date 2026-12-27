// Author: Animesh Kumar Dubey
import { useState } from "react";
import { download, get, type Archived, type AuditCheck, type AuditEntry, type ReportRow } from "./api";
import { count, day, money, rail, time, words } from "./format";
import { useAction, useLive } from "./live";
import { Loaded, Panel, Refusal } from "./parts";

const details = (entry: AuditEntry) => {
  const values = typeof entry.details === "string" ? (JSON.parse(entry.details) as Record<string, unknown>) : entry.details;
  return Object.entries(values).map(([name, value]) => `${words(name)}: ${typeof value === "string" ? value : JSON.stringify(value)}`).join(", ");
};

export function Audit() {
  const [before, setBefore] = useState<number>();
  const [subject, setSubject] = useState("");
  const [checked, setChecked] = useState<AuditCheck>();
  const query = new URLSearchParams({ ...(subject && { subject }), ...(before !== undefined && { before: String(before) }) });
  const live = useLive<AuditEntry[]>(`/audit?${query}`, 15);
  const archive = useLive<Archived[]>("/audit/archive", 60);
  const { busy, error, run } = useAction();
  return (
    <div className="stack">
      <Panel
        kicker="NOBODY CAN CHANGE IT"
        title="Audit trail"
        side={
          <div className="actions">
            <button type="button" className="plain" disabled={busy} onClick={() => run(async () => setChecked(await get("/audit/check")))}>Check the chain</button>
            <button type="button" className="plain" disabled={busy} onClick={() => run(() => download("/audit/export", "audit.ndjson"))}>Download all</button>
          </div>
        }
      >
        <Refusal text={error} />
        {checked && (
          <div className={`notice ${checked.intact ? "good" : "bad"}`} role="status">
            {checked.intact ? `All ${count(checked.entries)} entries are as they were written.` : `The chain breaks at entry ${checked.brokenAt}. Somebody changed or removed something.`}
          </div>
        )}
        <label className="search">Case or model<input value={subject} placeholder="PAY-20001" onChange={(event) => { setSubject(event.target.value.trim()); setBefore(undefined); }} /></label>
        <Loaded from={live}>
          {(entries) => (
            <>
              {entries.length === 0 ? <p className="quiet">There is no entry.</p> : <div className="table-wrap">
                <table>
                  <thead><tr><th scope="col">No.</th><th scope="col">When</th><th scope="col">Who</th><th scope="col">What</th><th scope="col">Details</th></tr></thead>
                  <tbody>{entries.map((entry) => <tr key={entry.seq}><td title={entry.hash}>{entry.seq}</td><td>{time(entry.at)}</td><td>{entry.actor}</td><td><b>{words(entry.action)}</b><small>{entry.subject}</small></td><td className="long">{details(entry)}</td></tr>)}</tbody>
                </table>
              </div>}
              <div className="pager">
                <button type="button" disabled={before === undefined} onClick={() => setBefore(undefined)}>Newest</button>
                <button type="button" disabled={(entries.at(-1)?.seq ?? 1) === 1} onClick={() => setBefore(entries.at(-1)!.seq)}>Older</button>
              </div>
            </>
          )}
        </Loaded>
      </Panel>
      <Panel kicker="LOCKED FILES" title="Archive">
        <Loaded from={archive}>
          {(files) => files.length === 0 ? <p className="quiet">Nothing is archived yet.</p> : (
            <div className="table-wrap">
              <table>
                <thead><tr><th scope="col">Entries</th><th scope="col">File</th><th scope="col">Fingerprint</th><th scope="col">When</th></tr></thead>
                <tbody>{files.map((file) => <tr key={file.toSeq}><td>{file.fromSeq} to {file.toSeq}</td><td>{file.objectKey}</td><td>{file.sha256.slice(0, 16)}</td><td>{time(file.archivedAt)}</td></tr>)}</tbody>
              </table>
            </div>
          )}
        </Loaded>
      </Panel>
    </div>
  );
}

export function Reports() {
  const [month, setMonth] = useState(new Date().toISOString().slice(0, 7));
  const live = useLive<{ rows: ReportRow[] }>(month ? `/reports/held-payments?month=${month}` : null, 60);
  const { busy, error, run } = useAction();
  const sum = (rows: ReportRow[], name: "held" | "released" | "rejected" | "expired" | "amountEur") => rows.reduce((total, row) => total + row[name], 0);
  return (
    <Panel
      kicker="FROM THE ANALYTICS STORE"
      title="Held payments"
      side={<button type="button" className="plain" disabled={busy || !month} onClick={() => run(() => download(`/reports/held-payments/file?month=${month}`, `held-payments-${month}.csv`))}>Download as CSV</button>}
    >
      <Refusal text={error} />
      <label className="search">Month<input type="month" value={month} onChange={(event) => setMonth(event.target.value)} /></label>
      {month && (
        <Loaded from={live}>
          {({ rows }) => rows.length === 0 ? <p className="quiet">No payment was held in this month.</p> : (
            <>
              <p>{count(sum(rows, "held"))} payments worth {money(sum(rows, "amountEur"))} were held: {count(sum(rows, "released"))} released, {count(sum(rows, "rejected"))} rejected and {count(sum(rows, "expired"))} rejected because nobody decided in time.</p>
              <div className="table-wrap">
                <table>
                  <thead><tr>{["Day", "Rail", "Held", "Released", "Rejected", "Out of time", "Refused by the rail", "Still open", "Worth", "Minutes to decide"].map((name) => <th key={name} scope="col">{name}</th>)}</tr></thead>
                  <tbody>
                    {rows.map((row) => (
                      <tr key={row.day + row.rail + row.currency}>
                        <td>{day(row.day)}</td><td>{rail(row.rail)}, {row.currency}</td><td>{row.held}</td><td>{row.released}</td><td>{row.rejected}</td><td>{row.expired}</td><td>{row.refused}</td><td>{row.stillOpen}</td><td>{money(row.amountEur)}</td><td>{row.medianMinutesToDecide ?? "Open"}</td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            </>
          )}
        </Loaded>
      )}
    </Panel>
  );
}
