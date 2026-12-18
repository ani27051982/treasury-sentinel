// Author: Animesh Kumar Dubey
import { useState } from "react";

type RiskCase = {
  id: string;
  rail: string;
  amount: string;
  score: number;
  status: "Review" | "Approved" | "Rejected";
  reason: string;
};

const initialCases: RiskCase[] = [
  { id: "PAY-20481", rail: "SEPA instant", amount: "€482,500", score: 92, status: "Review", reason: "Velocity spike · new beneficiary" },
  { id: "PAY-20476", rail: "SWIFT", amount: "$1,240,000", score: 81, status: "Review", reason: "Settlement window · balance pressure" },
  { id: "PAY-20463", rail: "Internal ledger", amount: "£87,200", score: 34, status: "Review", reason: "Unusual corridor · low confidence" },
];

export default function App() {
  const [cases, setCases] = useState(initialCases);
  const [notice, setNotice] = useState("");

  function decide(id: string, decision: "Approved" | "Rejected") {
    // The portfolio UI records a local demo choice; it never invokes a payment action.
    setCases((current) => current.map((item) => item.id === id ? { ...item, status: decision } : item));
    setNotice(`${id}: ${decision.toLowerCase()} in demo mode. No payment was sent.`);
  }

  return (
    <main className="shell">
      <aside className="sidebar">
        <a className="brand" href="#overview" aria-label="Treasury Sentinel home"><span className="brand-mark">TS</span><span>TREASURY<br />SENTINEL</span></a>
        <div className="nav-label">WORKSPACE</div>
        <a className="nav-item active" href="#overview">◫ <span>Overview</span></a>
        <a className="nav-item" href="#cases">⌁ <span>Risk cases</span></a>
        <a className="nav-item" href="#approvals">✓ <span>Approvals</span></a>
        <a className="nav-item" href="#models">⌘ <span>Models</span></a>
        <div className="sidebar-footer"><span className="live-dot" /> All systems operational<br /><small>Demo environment · synthetic data</small></div>
      </aside>

      <section className="main-content" id="overview">
        <header className="topbar"><div><div className="eyebrow">TREASURY OPERATIONS / OVERVIEW</div><h1>Liquidity &amp; payment intelligence</h1></div><div className="user-chip"><span className="avatar">RO</span><span>Risk Officer<br /><small>Approver · Demo</small></span><span className="chevron">⌄</span></div></header>
        <div className="banner"><div><span className="banner-kicker">HUMAN-CONTROLLED DECISIONS</span><h2>Models score. People decide.</h2><p>Every recommendation includes evidence. No payment moves without an authorized human approval.</p></div><span className="shield">✓</span></div>

        <section className="metrics" aria-label="Treasury metrics">
          <article className="metric-card"><span className="metric-label">AVAILABLE LIQUIDITY</span><strong>€24.8M</strong><span className="metric-foot positive">↗ 4.2% vs. prior window</span><div className="sparkline teal" /></article>
          <article className="metric-card"><span className="metric-label">PAYMENTS MONITORED</span><strong>18,420</strong><span className="metric-foot">Current settlement window</span><div className="sparkline blue" /></article>
          <article className="metric-card"><span className="metric-label">ELEVATED RISK</span><strong>12 <em>cases</em></strong><span className="metric-foot warning">3 require review now</span><div className="sparkline amber" /></article>
          <article className="metric-card"><span className="metric-label">PENDING APPROVALS</span><strong>{cases.filter((item) => item.status === "Review").length}</strong><span className="metric-foot">Maker/checker control active</span><div className="sparkline violet" /></article>
        </section>

        <section className="content-grid">
          <article className="panel cases-panel" id="cases">
            <div className="panel-heading"><div><span className="eyebrow">LIVE DECISION QUEUE</span><h2>Payment risk cases</h2></div><button className="quiet-button" type="button">View all cases <span>→</span></button></div>
            {notice && <div className="notice" role="status">{notice}</div>}
            <div className="table-wrap"><table><thead><tr><th>CASE</th><th>RAIL / AMOUNT</th><th>RISK</th><th>STATUS</th><th>HUMAN DECISION</th></tr></thead><tbody>
              {cases.map((item) => <tr key={item.id}><td><strong>{item.id}</strong><small>{item.reason}</small></td><td>{item.rail}<small>{item.amount}</small></td><td><span className={`score ${item.score >= 80 ? "high" : "medium"}`}>{item.score}</span></td><td><span className={`status ${item.status.toLowerCase()}`}>{item.status}</span></td><td>{item.status === "Review" ? <div className="actions"><button type="button" className="approve" onClick={() => decide(item.id, "Approved")} aria-label={`Approve ${item.id}`}>Approve</button><button type="button" className="reject" onClick={() => decide(item.id, "Rejected")} aria-label={`Reject ${item.id}`}>Reject</button></div> : <span className="decision-recorded">Recorded</span>}</td></tr>)}
            </tbody></table></div>
          </article>
          <article className="panel model-panel" id="models"><div className="panel-heading"><div><span className="eyebrow">MODEL GOVERNANCE</span><h2>Signal quality</h2></div><span className="healthy-tag">● HEALTHY</span></div><div className="model-score"><div className="score-ring"><span>94<small>%</small></span></div><div><strong>Forecast confidence</strong><p>Approved model · v2.4.1<br />Last evaluated 8 minutes ago</p></div></div><div className="model-row"><span>Feature freshness</span><strong>99.2%</strong></div><div className="model-row"><span>Drift status</span><strong className="positive">Within limits</strong></div><div className="model-row"><span>Model deployment</span><strong>Human gated</strong></div><a className="text-link" href="#approvals" id="approvals">Review model governance <span>→</span></a></article>
        </section>
        <footer className="footer-note"><span>● Synthetic portfolio environment</span><span>Recommendations only · No autonomous money movement</span></footer>
      </section>
    </main>
  );
}
