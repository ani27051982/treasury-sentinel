// Author: Animesh Kumar Dubey
import { useState } from "react";
import { has, post, type Model, type ModelVersion } from "./api";
import { count, time, words } from "./format";
import { useAction, useLive } from "./live";
import { Loaded, Panel, Refusal } from "./parts";

const METRICS: Record<string, string> = {
  averagePrecision: "Average precision, 1 is perfect",
  caught: "Bad payments it holds",
  wronglyHeld: "Good payments it holds",
  precisionOfHolds: "Holds that are right",
  brier: "Error of the probabilities",
  pinball: "Error of the forecast",
  insideTheBand: "Days inside the band, 0.8 is right",
  samples: "Tested on",
};
const LOOKS = { SERVING: "approved", CANDIDATE: "review", RETIRED: "none", REJECTED: "rejected" };
const NAMES = { SERVING: "In use", CANDIDATE: "Waits for approval", RETIRED: "Used before", REJECTED: "Rejected" };

export function Models() {
  const live = useLive<{ models: Model[] }>("/models", 10);
  return <Loaded from={live}>{(data) => <div className="stack">{data.models.map((model) => <ModelPanel key={model.name} model={model} reload={live.reload} />)}</div>}</Loaded>;
}

function ModelPanel({ model, reload }: { model: Model; reload: () => Promise<void> }) {
  const { busy, error, run } = useAction();
  const running = model.training?.status === "WAITING" || model.training?.status === "RUNNING";
  const train = has("risk-officer") && (
    <button type="button" className="plain" disabled={busy || running} onClick={() => run(async () => { await post(`/models/${model.name}/training-runs`); await reload(); })}>
      {running ? "Training" : "Train a new version"}
    </button>
  );
  return (
    <Panel kicker="A PERSON APPROVES EACH VERSION" title={words(model.name)} side={train}>
      <Refusal text={error} />
      {model.training?.status === "FAILED" && <div className="notice bad">The last training failed: {model.training.error}</div>}
      {model.training && <p className="quiet">Last training: {words(model.training.reason).toLowerCase()}, asked for by {model.training.requested_name} on {time(model.training.created_at)}, {model.training.status.toLowerCase()}.</p>}
      {model.health && <Health health={model.health} />}
      {model.versions.map((version) => <Version key={version.version} version={version} reload={reload} />)}
    </Panel>
  );
}

function Health({ health }: { health: NonNullable<Model["health"]> }) {
  const { samples, limit, features } = health.detail;
  const text = {
    HEALTHY: `The last ${count(samples)} payments look like the training data.`,
    DRIFT: `The last ${count(samples)} payments differ from the training data. A new training was asked for.`,
    TOO_FEW: `Only ${count(samples)} payments so far, too few to compare with the training data.`,
  }[health.status];
  return (
    <div className={`notice ${health.status === "DRIFT" ? "warn" : "good"}`}>
      {text} Checked {time(health.at)}.
      {Object.keys(features).length > 0 && (
        <details>
          <summary>Difference of each input, {limit} is the limit</summary>
          <ul className="drift">{Object.entries(features).map(([name, value]) => <li key={name}>{words(name)}: <b>{value}</b></li>)}</ul>
        </details>
      )}
    </div>
  );
}

function Version({ version, reload }: { version: ModelVersion; reload: () => Promise<void> }) {
  const [note, setNote] = useState("");
  const { busy, error, run } = useAction();
  const { metrics, simple } = version.report;
  const decidable = version.status === "CANDIDATE" || version.status === "RETIRED";
  const decide = (decision: "APPROVE" | "REJECT") =>
    run(async () => { await post(`/models/${version.name}/versions/${version.version}/decisions`, { decision, note: note.trim() }); setNote(""); await reload(); });
  return (
    <details className="version" open={version.status === "SERVING" || version.status === "CANDIDATE"}>
      <summary>Version {version.version} <span className={`status ${LOOKS[version.status]}`}>{NAMES[version.status]}</span></summary>
      <div className="table-wrap">
        <table>
          <thead><tr><th scope="col">On payments it never saw</th><th scope="col">This version</th><th scope="col">A simple model</th></tr></thead>
          <tbody>{Object.keys(metrics).map((name) => <tr key={name}><td>{METRICS[name] ?? words(name)}</td><td><b>{metrics[name]}</b></td><td>{simple[name]}</td></tr>)}</tbody>
        </table>
      </div>
      {version.problems.length > 0 && <div className="notice bad">It cannot be approved: {version.problems.join(". ")}</div>}
      <p className="quiet">
        Asked for by {version.requested_name} on {time(version.created_at)}.
        {version.decided_at && ` Decided by ${version.decided_name} on ${time(version.decided_at)}: ${version.note}`} Fingerprint {version.sha256.slice(0, 12)}.
      </p>
      {decidable && has("model-approver") && (
        <form onSubmit={(event) => event.preventDefault()}>
          <Refusal text={error} />
          <label>Why<textarea rows={2} maxLength={1000} value={note} onChange={(event) => setNote(event.target.value)} /></label>
          <div className="actions">
            <button type="button" disabled={busy || note.trim().length < 10 || version.problems.length > 0} onClick={() => decide("APPROVE")}>{version.status === "RETIRED" ? "Use it again" : "Approve"}</button>
            {version.status === "CANDIDATE" && <button type="button" className="plain" disabled={busy || note.trim().length < 10} onClick={() => decide("REJECT")}>Reject</button>}
          </div>
        </form>
      )}
    </details>
  );
}
