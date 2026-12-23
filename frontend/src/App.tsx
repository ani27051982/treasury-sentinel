// Author: Animesh Kumar Dubey
import { useEffect, useState, type ReactNode } from "react";
import { has, keycloak } from "./api";
import { Cases } from "./Cases";
import { CaseView } from "./CaseView";
import { words } from "./format";
import { Models } from "./Models";
import { Money } from "./Money";
import { Overview } from "./Overview";
import { Audit, Reports } from "./Records";
import { Scenarios } from "./Scenarios";

type Page = { path: string; name: string; sign: string; title: string; show: ReactNode; only?: string };

const PAGES: Page[] = [
  { path: "", name: "Overview", sign: "◫", title: "Liquidity and payment intelligence", show: <Overview /> },
  { path: "cases", name: "Risk cases", sign: "⌁", title: "Payments that wait for people", show: <Cases key="cases" /> },
  { path: "approvals", name: "Approvals", sign: "✓", title: "Proposals that need a second person", show: <Cases key="approvals" view={2} /> },
  { path: "liquidity", name: "Liquidity", sign: "≈", title: "Money today and in the next seven days", show: <Money /> },
  { path: "scenarios", name: "What if", sign: "⑂", title: "Try a change before it happens", show: <Scenarios /> },
  { path: "models", name: "Models", sign: "⌘", title: "Which models are in use, and who approved them", show: <Models /> },
  { path: "reports", name: "Reports", sign: "▤", title: "What was held, and what became of it", show: <Reports />, only: "auditor" },
  { path: "audit", name: "Audit trail", sign: "⛓", title: "Who did what, and when", show: <Audit />, only: "auditor" },
];
const PEOPLE = ["risk-officer", "approver", "senior-approver", "model-approver", "auditor"];

const place = () => window.location.hash.replace(/^#\/?/, "").split("/");

export function App() {
  const [[path, id], setPlace] = useState(place);
  useEffect(() => {
    const moved = () => {
      setPlace(place());
      window.scrollTo(0, 0);
    };
    window.addEventListener("hashchange", moved);
    return () => window.removeEventListener("hashchange", moved);
  }, []);

  const pages = PAGES.filter((page) => !page.only || has(page.only));
  const page = pages.find((candidate) => candidate.path === path) ?? pages[0];
  const who = String(keycloak.tokenParsed?.preferred_username ?? "Signed in");
  const company = words(String(keycloak.tokenParsed?.tenant ?? ""));
  return (
    <div className="shell">
      <nav className="sidebar" aria-label="Pages">
        <a className="brand" href="#/" aria-label="TS Treasury Sentinel, first page"><span className="brand-mark">TS</span><span>TREASURY<br />SENTINEL</span></a>
        <div className="nav-label">{company.toUpperCase()}</div>
        {pages.map((p) => (
          <a key={p.path} className={p === page ? "nav-item active" : "nav-item"} href={`#/${p.path}`} aria-current={p === page ? "page" : undefined} title={p.name}>
            <i aria-hidden="true">{p.sign}</i><span>{p.name}</span>
          </a>
        ))}
        <div className="sidebar-footer">Made-up companies and payments.<br />No real money moves.</div>
      </nav>
      <main className="main-content">
        <header className="topbar">
          <div><div className="eyebrow">TREASURY OPERATIONS</div><h1>{id ? "One payment, two people" : page.title}</h1></div>
          <div className="user-chip">
            <span className="avatar" aria-hidden="true">{who.slice(0, 2).toUpperCase()}</span>
            <span>{who}<small>{PEOPLE.filter((role) => has(role)).map(words).join(", ") || "Viewer"}</small></span>
            <button type="button" className="plain" onClick={() => void keycloak.logout()}>Sign out</button>
          </div>
        </header>
        {page.path === "cases" && id ? <CaseView key={id} id={id} /> : page.show}
      </main>
    </div>
  );
}
