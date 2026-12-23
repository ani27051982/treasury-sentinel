// Author: Animesh Kumar Dubey
import type { CasePage, Model, Overview as Data } from "./api";
import { Hours } from "./charts";
import { CaseTable } from "./Cases";
import { count, short, words } from "./format";
import { useLive } from "./live";
import { Loaded, Panel } from "./parts";

export function Overview() {
  const overview = useLive<Data>("/overview", 5);
  const queue = useLive<CasePage>("/cases?status=OPEN,PROPOSED", 5);
  const models = useLive<{ models: Model[] }>("/models", 30);
  return (
    <>
      <div className="banner">
        <div>
          <span className="banner-kicker">PEOPLE DECIDE</span>
          <h2>Models score. Two people decide.</h2>
          <p>A held payment moves only after one person proposed it and another one confirmed it.</p>
        </div>
        <span className="shield" aria-hidden="true">✓</span>
      </div>
      <Loaded from={overview}>
        {(data) => (
          <>
            {!data.scoringAnswers && (
              <div className="notice warn" role="alert">The risk model does not answer, so every payment is held for people. Nothing passes without a score.</div>
            )}
            {!data.railAnswers && (
              <div className="notice warn" role="alert">The payment rail does not answer. Decisions are kept and carried out once it does.</div>
            )}
            <section className="metrics" aria-label="Treasury numbers">
              <article className="metric-card teal">
                <span className="metric-label">AVAILABLE LIQUIDITY</span>
                <strong>{short(data.availableEur)}</strong>
                <span className="metric-foot">
                  {data.changePercent === null ? "No balance from yesterday yet" : `${data.changePercent > 0 ? "+" : ""}${data.changePercent}% since yesterday`}
                </span>
              </article>
              <article className="metric-card blue">
                <span className="metric-label">PAYMENTS, LAST 24 HOURS</span>
                <strong>{count(data.payments)}</strong>
                <span className="metric-foot">{count(data.passed)} passed, {count(data.held)} held</span>
              </article>
              <a className="metric-card amber" href="#/cases">
                <span className="metric-label">NEED A PROPOSAL</span>
                <strong>{count(data.waitForProposal)}</strong>
                <span className="metric-foot">{data.dueSoon ? `${count(data.dueSoon)} end within 4 hours` : "None ends within 4 hours"}</span>
              </a>
              <a className="metric-card violet" href="#/approvals">
                <span className="metric-label">NEED A SECOND PERSON</span>
                <strong>{count(data.waitForSecondPerson)}</strong>
                <span className="metric-foot">Never the one who proposed</span>
              </a>
            </section>
            <div className="content-grid">
              <Panel kicker="LAST 24 HOURS" title="Payments by hour"><Hours hours={data.hours} /></Panel>
              <Panel kicker="MODELS" title="What decides whether to ask you" side={<a className="text-link" href="#/models">All versions</a>}>
                <Loaded from={models}>{({ models: list }) => <>{list.map((model) => <ModelLine key={model.name} model={model} />)}</>}</Loaded>
              </Panel>
            </div>
          </>
        )}
      </Loaded>
      <Panel kicker="MOST URGENT FIRST" title="Payment risk cases" side={<a className="text-link" href="#/cases">All cases</a>}>
        <Loaded from={queue}>{(page) => <CaseTable cases={page.cases.slice(0, 6)} empty="No payment waits for a decision." />}</Loaded>
      </Panel>
    </>
  );
}

const HEALTH = { HEALTHY: "Like the training data", DRIFT: "Differs from the training data", TOO_FEW: "Too few payments to tell" };

function ModelLine({ model }: { model: Model }) {
  const serving = model.versions.find((version) => version.status === "SERVING");
  const waiting = model.versions.filter((version) => version.status === "CANDIDATE").length;
  return (
    <div className="model-row">
      <span>
        <b>{words(model.name)}</b>
        <small>{serving ? `Version ${serving.version} in use` : "No version in use"}{waiting > 0 && `, ${waiting} waiting for approval`}</small>
      </span>
      {model.health && <span className={`status ${model.health.status === "DRIFT" ? "review" : "approved"}`}>{HEALTH[model.health.status]}</span>}
    </div>
  );
}
