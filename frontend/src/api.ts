// Author: Animesh Kumar Dubey
import Keycloak from "keycloak-js";

declare global {
  interface Window {
    /** Written by /config.js, which the web server fills in at its start. */
    CONSOLE_SETTINGS: { oidcUrl: string; realm: string; clientId: string };
  }
}

const { oidcUrl, realm, clientId } = window.CONSOLE_SETTINGS;
export const keycloak = new Keycloak({ url: oidcUrl, realm, clientId });

export type Action = "RELEASE" | "REJECT";
export type CaseStatus = "OPEN" | "PROPOSED" | "CONFIRMED" | "CHECKING" | "CLOSED";
export type Outcome = "RELEASED" | "REJECTED" | "EXPIRED" | "REFUSED";
export type Hour = { hour: string; payments: number; held: number };
export type Overview = {
  at: string;
  availableEur: number;
  changePercent: number | null;
  payments: number;
  passed: number;
  held: number;
  waitForProposal: number;
  waitForSecondPerson: number;
  dueSoon: number;
  scoringAnswers: boolean;
  railAnswers: boolean;
  hours: Hour[];
};
export type CaseSummary = {
  id: string;
  number: string;
  status: CaseStatus;
  outcome: Outcome | null;
  accountId: string;
  rail: string;
  amount: number;
  currency: string;
  score: number | null;
  reason: string | null;
  openedAt: string;
  dueAt: string;
  maker: string | null;
};
export type CasePage = { cases: CaseSummary[]; total: number; page: number; size: number };
export type Proposal = {
  id: string;
  action: Action;
  rationale: string;
  maker: string;
  yours: boolean;
  createdAt: string;
  status: "OPEN" | "CONFIRMED" | "DECLINED" | "EXPIRED";
  checker: string | null;
  note: string | null;
  decidedAt: string | null;
};
export type Command = {
  id: string;
  action: Action;
  status: string;
  reference: string | null;
  detail: string | null;
  statusChecks: number;
  updatedAt: string;
};
export type Reason = { code: string; text: string; weight: number };
export type Source = { id: string; title: string; text: string; outcome: string | null; similarity: number };
export type Advice = {
  action: Action | "ESCALATE";
  confidence: number;
  summary: string;
  evidence: string[];
  nextSteps: string[];
  documents: Source[];
  similarCases: Source[];
  liquidity: { lowestHeadroomEur: number; lowestDay: string; belowMinimum: boolean } | null;
  checks: { name: string; passed: boolean; detail: string }[];
};
export type CaseDetail = Omit<CaseSummary, "reason" | "maker"> & {
  amountEur: number;
  beneficiary: string;
  beneficiaryCountry: string;
  purpose: string | null;
  requestedAt: string;
  closedAt: string | null;
  modelVersion: string | null;
  reasons: Reason[];
  recommendation: Advice | null;
  recommendedAt: string | null;
  needsSenior: boolean;
  proposals: Proposal[];
  commands: Command[];
};
export type Position = { accountId: string; currency: string; balance: number; creditLimit: number; asOf: string };
export type CurrencyView = {
  currency: string;
  available: number;
  availableEur: number;
  forecast: { modelVersion: string } | null;
  madeAt: string | null;
  old: boolean;
};
export type Liquidity = {
  availableEur: number;
  minimumEur: number;
  headroomEur: number;
  positions: Position[];
  currencies: CurrencyView[];
  days: { day: string; lowEur: number; middleEur: number; highEur: number }[];
  holidays: { calendar: string; day: string; name: string }[];
};
export type Line = { day: string; low: number; middle: number; high: number };
export type ScenarioRequest = {
  name: string;
  fundings: { currency: string; amount: number; day: number }[];
  delays: { currency: string; amount: number; day: number; by: number }[];
  rateMoves: { currency: string; percent: number }[];
  releases: string[];
  outflowPercent: number;
};
export type ScenarioRun = {
  id: string;
  requestedBy: string;
  at: string;
  request: ScenarioRequest;
  result: {
    base: Line[];
    days: Line[];
    lowestHeadroomBaseEur: number;
    lowestHeadroomEur: number;
    lowestDay: string;
    daysBelowMinimum: string[];
    revaluationEur: number;
    advice: string;
  };
};
export type ModelVersion = {
  name: string;
  version: number;
  status: "CANDIDATE" | "SERVING" | "RETIRED" | "REJECTED";
  sha256: string;
  report: { metrics: Record<string, number>; simple: Record<string, number> };
  problems: string[];
  requested_name: string;
  created_at: string;
  decided_name: string | null;
  decided_at: string | null;
  note: string | null;
};
export type Model = {
  name: string;
  versions: ModelVersion[];
  training: { reason: string; status: string; requested_name: string; created_at: string; error: string | null } | null;
  health: {
    at: string;
    status: "HEALTHY" | "DRIFT" | "TOO_FEW";
    detail: { samples: number; limit: number; features: Record<string, number> };
  } | null;
};
export type AuditEntry = {
  seq: number;
  at: string;
  actor: string;
  action: string;
  subject: string;
  details: string | Record<string, unknown>;
  hash: string;
};
export type AuditCheck = { intact: boolean; entries: number; brokenAt: number | null };
export type Archived = { fromSeq: number; toSeq: number; objectKey: string; sha256: string; archivedAt: string };
export type ReportRow = {
  day: string;
  rail: string;
  currency: string;
  held: number;
  released: number;
  rejected: number;
  expired: number;
  refused: number;
  stillOpen: number;
  amountEur: number;
  medianMinutesToDecide: number | null;
};

/** What the API said when it refused, in words for the person at the screen. */
export class ApiError extends Error {
  readonly status: number;

  constructor(status: number, detail?: string) {
    super(detail ?? (status === 429 ? "Too many requests. Wait a moment and try again." : `The service answered ${status}`));
    this.name = "ApiError";
    this.status = status;
  }
}

/** Realm roles from the signed-in person's token. They only decide what is shown; the API checks each call. */
export function has(...wanted: string[]): boolean {
  const roles: unknown = keycloak.tokenParsed?.realm_access?.roles;
  return Array.isArray(roles) && wanted.some((role) => roles.includes(role));
}

async function call(path: string, init: RequestInit = {}): Promise<Response> {
  await keycloak.updateToken(30);
  const response = await fetch(`/api/v1${path}`, {
    ...init,
    headers: { ...(init.headers as Record<string, string> | undefined), Authorization: `Bearer ${keycloak.token}` },
  });
  if (response.ok) return response;
  let detail: string | undefined;
  try {
    detail = (await response.json()).detail;
  } catch {
    // Not a problem description; the status alone has to do.
  }
  throw new ApiError(response.status, typeof detail === "string" ? detail : undefined);
}

export async function get<T>(path: string): Promise<T> {
  return (await call(path)).json();
}

export async function post<T>(path: string, body?: unknown): Promise<T> {
  const response = await call(path, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: body === undefined ? undefined : JSON.stringify(body),
  });
  const text = await response.text();
  return (text ? JSON.parse(text) : undefined) as T;
}

/** Files need the token too, so a plain link would not work. */
export async function download(path: string, name: string): Promise<void> {
  const link = document.createElement("a");
  link.href = URL.createObjectURL(await (await call(path)).blob());
  link.download = name;
  link.click();
  URL.revokeObjectURL(link.href);
}
