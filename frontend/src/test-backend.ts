// Author: Animesh Kumar Dubey
import { vi } from "vitest";
import type { Advice, CaseDetail, CaseSummary, Liquidity, Model, ModelVersion, Overview, Proposal, ScenarioRun } from "./api";

/** The signed-in person; a test sets the roles. */
export const auth = {
  token: "token-1",
  tokenParsed: undefined as Record<string, unknown> | undefined,
  init: vi.fn(async () => true),
  updateToken: vi.fn(async () => true),
  logout: vi.fn(async () => undefined),
};

export class FakeKeycloak {
  get token() {
    return auth.token;
  }
  get tokenParsed() {
    return auth.tokenParsed;
  }
  init = auth.init;
  updateToken = auth.updateToken;
  logout = auth.logout;
}

export const signIn = (...roles: string[]) => {
  auth.tokenParsed = { preferred_username: "ravi", tenant: "aurora", realm_access: { roles: ["viewer", ...roles] } };
};

type Call = { method: string; path: string; query: URLSearchParams; headers: Record<string, string>; body: unknown };
type Answer = unknown | ((call: Call) => unknown);

export const refuse = (status: number, body?: unknown) => new Response(body === undefined ? "gone" : JSON.stringify(body), { status });

/** Replaces the network. Routes read "GET /cases". A list of answers is used up one by one, and its last one stays. */
export function backend(routes: Record<string, Answer[]>) {
  const calls: Call[] = [];
  vi.stubGlobal("fetch", async (url: string, init: RequestInit) => {
    const [path, query] = url.replace("/api/v1", "").split("?");
    const call = {
      method: init.method ?? "GET",
      path,
      query: new URLSearchParams(query),
      headers: init.headers as Record<string, string>,
      body: init.body ? JSON.parse(String(init.body)) : undefined,
    };
    calls.push(call);
    const answers = routes[`${call.method} ${path}`];
    if (!answers) return refuse(404, { detail: `No such route in this test: ${call.method} ${path}` });
    const next = answers.length > 1 ? answers.shift() : answers[0];
    const answer = typeof next === "function" ? await next(call) : next;
    if (answer instanceof Error) throw answer;
    return answer instanceof Response ? answer : new Response(JSON.stringify(answer), { status: 200 });
  });
  return { calls, of: (route: string) => calls.filter((call) => `${call.method} ${call.path}` === route) };
}

export const soon = (minutes: number) => new Date(Date.now() + minutes * 60_000).toISOString();

export const summary = (changes: Partial<CaseSummary> = {}): CaseSummary => ({
  id: "c-1",
  number: "PAY-20001",
  status: "OPEN",
  outcome: null,
  accountId: "operations-eur",
  rail: "SEPA_INSTANT",
  amount: 482_500,
  currency: "EUR",
  score: 0.92,
  reason: "This account never paid this beneficiary before",
  openedAt: "2026-12-09T12:00:00Z",
  dueAt: soon(125),
  maker: null,
  ...changes,
});
export const page = (cases: CaseSummary[], total = cases.length) => ({ cases, total, page: 0, size: 25 });

export const proposal = (changes: Partial<Proposal> = {}): Proposal => ({
  id: "p-1",
  action: "RELEASE",
  rationale: "Called the supplier back",
  maker: "ravi",
  yours: false,
  createdAt: "2026-12-09T12:10:00Z",
  status: "OPEN",
  checker: null,
  note: null,
  decidedAt: null,
  ...changes,
});

export const advice: Advice = {
  action: "REJECT",
  confidence: 0.84,
  summary: "The signs point to a payment that should not leave.",
  evidence: ["The model scores it 0.92"],
  nextSteps: ["Call the beneficiary back on a number from the contract"],
  documents: [{ id: "policy-1", title: "First payment to a new beneficiary", text: "Call back first.", outcome: null, similarity: 0.6 }],
  similarCases: [{ id: "case-1", title: "PAY-19999 by swift", text: "New account. Decision: fraud", outcome: "REJECTED", similarity: 0.5 }],
  liquidity: { lowestHeadroomEur: 1_250_000, lowestDay: "2026-12-12", belowMinimum: false },
  checks: [
    { name: "sure enough", passed: true, detail: "Confidence 0.84" },
    { name: "fresh", passed: false, detail: "The payment is older than a day" },
  ],
};

export const detail = (changes: Partial<CaseDetail> = {}): CaseDetail => ({
  ...summary(),
  amountEur: 482_500,
  beneficiary: "•••• 0503",
  beneficiaryCountry: "TR",
  purpose: "Invoice 7",
  requestedAt: "2026-12-09T11:59:00Z",
  closedAt: null,
  modelVersion: "payment-risk:1",
  reasons: [{ code: "NEW_BENEFICIARY", text: "This account never paid this beneficiary before", weight: 2 }],
  recommendation: advice,
  recommendedAt: "2026-12-09T12:01:00Z",
  needsSenior: false,
  proposals: [],
  commands: [],
  ...changes,
});

export const overview: Overview = {
  at: "2026-12-09T12:00:00Z",
  availableEur: 24_800_000,
  changePercent: 4.2,
  payments: 18_420,
  passed: 18_408,
  held: 12,
  waitForProposal: 3,
  waitForSecondPerson: 1,
  dueSoon: 2,
  scoringAnswers: true,
  railAnswers: true,
  hours: Array.from({ length: 24 }, (_, i) => ({
    hour: new Date(Date.UTC(2026, 11, 8, 13 + i)).toISOString(),
    payments: i === 5 ? 0 : i === 6 ? 2 : i + 1,
    held: i === 6 ? 2 : i % 7 === 0 ? 1 : 0,
  })),
};

const forecast = Array.from({ length: 7 }, (_, i) => ({ day: `2026-12-${10 + i}`, lowEur: 9e6 - i * 4e5, middleEur: 1e7, highEur: 1.1e7 }));
export const liquidity: Liquidity = {
  availableEur: 1e7,
  minimumEur: 2e6,
  headroomEur: 8e6,
  positions: [
    { accountId: "operations-eur", currency: "EUR", balance: 6e6, creditLimit: 5e5, asOf: "2026-12-09T12:00:00Z" },
    { accountId: "trade-usd", currency: "USD", balance: 3e6, creditLimit: 0, asOf: "2026-12-09T12:00:00Z" },
  ],
  currencies: [
    { currency: "EUR", available: 6.5e6, availableEur: 6.5e6, forecast: { modelVersion: "liquidity:1" }, madeAt: "2026-12-09T11:30:00Z", old: false },
    { currency: "USD", available: 3e6, availableEur: 2.7e6, forecast: null, madeAt: null, old: true },
  ],
  days: forecast,
  holidays: [{ calendar: "TARGET", day: "2026-12-25", name: "Christmas Day" }],
};

export const scenario = (changes: Partial<ScenarioRun["result"]> = {}, name = "Weak dollar"): ScenarioRun => ({
  id: `run-${name}`,
  requestedBy: "ravi",
  at: "2026-12-09T12:00:00Z",
  request: { name, fundings: [], delays: [], rateMoves: [], releases: [], outflowPercent: 0 },
  result: {
    base: forecast.map((d) => ({ day: d.day, low: d.lowEur, middle: d.middleEur, high: d.highEur })),
    days: forecast.map((d) => ({ day: d.day, low: d.lowEur - 5e6, middle: d.middleEur - 5e6, high: d.highEur - 5e6 })),
    lowestHeadroomBaseEur: 4.6e6,
    lowestHeadroomEur: -4e5,
    lowestDay: "2026-12-16",
    daysBelowMinimum: ["2026-12-16"],
    revaluationEur: -135_000,
    advice: "The balance could fall below the minimum from day 7 on.",
    ...changes,
  },
});

export const version = (changes: Partial<ModelVersion> = {}): ModelVersion => ({
  name: "payment-risk",
  version: 1,
  status: "SERVING",
  sha256: "abcdef0123456789",
  report: { metrics: { averagePrecision: 0.93, newMeasure: 1 }, simple: { averagePrecision: 0.92, newMeasure: 2 } },
  problems: [],
  requested_name: "Build",
  created_at: "2026-12-01T00:00:00Z",
  decided_name: "Release",
  decided_at: "2026-12-01T00:00:00Z",
  note: "Came with the release",
  ...changes,
});
export const model = (changes: Partial<Model> = {}): Model => ({ name: "payment-risk", versions: [version()], training: null, health: null, ...changes });
