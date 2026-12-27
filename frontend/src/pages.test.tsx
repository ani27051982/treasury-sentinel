// Author: Animesh Kumar Dubey
import { act, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { beforeEach, expect, it, vi } from "vitest";
import { auth, backend, liquidity, model, overview, page, refuse, scenario, signIn, summary, version } from "./test-backend";

vi.mock("keycloak-js", async () => ({ default: (await import("./test-backend")).FakeKeycloak }));

import { App } from "./App";

const open = async (path: string, title: string) => {
  window.location.hash = `#/${path}`;
  render(<App />);
  await screen.findByRole("heading", { name: title });
};
beforeEach(() => signIn("risk-officer", "auditor"));

it("shows the numbers, the busiest cases and the models on the first page", async () => {
  const api = backend({
    "GET /overview": [overview],
    "GET /cases": [page([summary(), summary({ id: "c-2", number: "PAY-20002", status: "PROPOSED", maker: "mona", score: 0.5, reason: null })])],
    "GET /models": [{ models: [model({ versions: [version(), version({ version: 2, status: "CANDIDATE" })], health: { at: "2026-12-09T12:00:00Z", status: "DRIFT", detail: { samples: 400, limit: 0.25, features: {} } } }), model({ name: "liquidity", versions: [], health: { at: "2026-12-09T12:00:00Z", status: "HEALTHY", detail: { samples: 400, limit: 0.25, features: {} } } })] }],
  });
  await open("", "Liquidity and payment intelligence");
  const numbers = await screen.findByRole("region", { name: "Treasury numbers" });
  expect(numbers).toHaveTextContent("€24.8m");
  expect(numbers).toHaveTextContent("+4.2% since yesterday");
  expect(numbers).toHaveTextContent("18,408 passed, 12 held");
  expect(numbers).toHaveTextContent("2 end within 4 hours");
  expect(await screen.findByText("Version 1 in use, 1 waiting for approval")).toBeVisible();
  expect(screen.getByText("No version in use")).toBeVisible();
  expect(screen.getByText("Differs from the training data")).toBeVisible();
  const table = await screen.findByRole("link", { name: "PAY-20001" });
  expect(table).toHaveAttribute("href", "#/cases/c-1");
  expect(screen.getByText("Proposed by mona")).toBeVisible();
  expect(screen.getByText("No single reason")).toBeVisible();
  expect(screen.queryByRole("alert")).toBeNull();
  expect(api.of("GET /cases")[0].headers.Authorization).toBe("Bearer token-1");
});

it("says so when scoring or the rail is away, and when there is nothing to compare", async () => {
  vi.useFakeTimers({ shouldAdvanceTime: true });
  backend({
    "GET /overview": [{ ...overview, scoringAnswers: false, railAnswers: false, changePercent: null, dueSoon: 0 }, { ...overview, changePercent: -1.5 }],
    "GET /cases": [page([])],
    "GET /models": [{ models: [] }],
  });
  await open("", "Liquidity and payment intelligence");
  expect(await screen.findByText(/every payment is held for people/)).toBeVisible();
  expect(screen.getByText(/The payment rail does not answer/)).toBeVisible();
  expect(screen.getByText("No balance from yesterday yet")).toBeVisible();
  expect(screen.getByText("None ends within 4 hours")).toBeVisible();
  expect(await screen.findByText("No payment waits for a decision.")).toBeVisible();
  await act(() => vi.advanceTimersByTimeAsync(5000));
  expect(screen.getByText("-1.5% since yesterday")).toBeVisible();
});

it("reads the bars with the pointer and the keyboard", async () => {
  backend({ "GET /overview": [overview], "GET /cases": [page([])], "GET /models": [{ models: [] }] });
  await open("", "Liquidity and payment intelligence");
  const chart = await screen.findByRole("img", { name: /last 24 hours/ });
  chart.getBoundingClientRect = () => ({ left: 0, width: 720 }) as DOMRect;
  fireEvent.pointerMove(chart, { clientX: 720 });
  expect(screen.getByText("Held for people", { selector: ".tip span" })).toHaveTextContent("0 Held");
  fireEvent.pointerLeave(chart);
  expect(document.querySelector(".tip")).toBeNull();
  fireEvent.keyDown(chart, { key: "ArrowLeft" });
  fireEvent.keyDown(chart, { key: "ArrowLeft" });
  expect(document.querySelector(".tip")).toHaveTextContent("23 Passed");
  fireEvent.keyDown(chart, { key: "a" });
  fireEvent.blur(chart);
  expect(document.querySelector(".tip")).toBeNull();
  chart.getBoundingClientRect = () => ({ left: 0, width: 0 }) as DOMRect;
  fireEvent.pointerMove(chart, { clientX: 0 });
  expect(document.querySelector(".tip")).not.toBeNull();
});

it("filters and pages through the cases", async () => {
  const closed = summary({ id: "c-9", number: "PAY-1", status: "CLOSED", outcome: "EXPIRED", score: null });
  const api = backend({
    "GET /cases": [({ query }: { query: URLSearchParams }) => (query.get("status") === "CLOSED" ? { ...page([closed], 60), page: Number(query.get("page")) } : page([summary({ dueAt: "2026-01-01T00:00:00Z", score: 0.1 })]))],
  });
  await open("cases", "Payments that wait for people");
  expect(await screen.findByText("Time is over")).toBeVisible();
  expect(screen.getByRole("button", { name: "Next" })).toBeDisabled();
  await userEvent.click(screen.getByRole("button", { name: "Closed" }));
  expect(await screen.findByText("Page 1 of 3, 60 cases")).toBeVisible();
  expect(screen.getByText("Rejected, nobody decided in time")).toBeVisible();
  expect(screen.getByText("No score")).toBeVisible();
  await userEvent.click(screen.getByRole("button", { name: "Next" }));
  expect(await screen.findByText("Page 2 of 3, 60 cases")).toBeVisible();
  await userEvent.click(screen.getByRole("button", { name: "Back" }));
  expect(await screen.findByText("Page 1 of 3, 60 cases")).toBeVisible();
  expect(api.of("GET /cases").at(-1)!.query.get("page")).toBe("0");
});

it("moves between pages, starts approvals with what needs a second person, and signs out", async () => {
  const api = backend({ "GET /cases": [page([])], "GET /liquidity": [liquidity] });
  await open("cases", "Payments that wait for people");
  act(() => { window.location.hash = "#/approvals"; });
  await screen.findByRole("heading", { name: "Proposals that need a second person" });
  await screen.findByText("There is no such case.");
  expect(api.calls.at(-1)!.query.get("status")).toBe("PROPOSED");
  expect(screen.getByRole("link", { name: "Approvals" })).toHaveAttribute("aria-current", "page");
  expect(screen.getByText("Risk officer, Auditor")).toBeVisible();
  await userEvent.click(screen.getByRole("button", { name: "Sign out" }));
  expect(auth.logout).toHaveBeenCalled();
});

it("shows records only to auditors and falls back to the first page", async () => {
  signIn();
  backend({ "GET /overview": [overview], "GET /cases": [page([])], "GET /models": [{ models: [] }] });
  await open("audit", "Liquidity and payment intelligence");
  expect(screen.queryByRole("link", { name: "Reports" })).toBeNull();
  expect(screen.getByText("Viewer")).toBeVisible();
});

it("copes with a token without a name or roles", async () => {
  auth.tokenParsed = undefined;
  backend({ "GET /overview": [refuse(429)], "GET /cases": [refuse(500)], "GET /models": [refuse(403, { detail: 7 })] });
  await open("", "Liquidity and payment intelligence");
  expect(screen.getByText("Signed in")).toBeVisible();
  expect(await screen.findByText("Too many requests. Wait a moment and try again.")).toBeVisible();
  expect(await screen.findByText("The service answered 500")).toBeVisible();
});

it("keeps the last answer on the screen when the network goes away", async () => {
  vi.useFakeTimers({ shouldAdvanceTime: true });
  backend({ "GET /cases": [page([summary()]), new TypeError("Failed to fetch")] });
  await open("cases", "Payments that wait for people");
  await screen.findByRole("link", { name: "PAY-20001" });
  await act(() => vi.advanceTimersByTimeAsync(5000));
  expect(screen.getByRole("alert")).toHaveTextContent("Failed to fetch What you see is the last answer.");
  expect(screen.getByRole("link", { name: "PAY-20001" })).toBeVisible();
});

it("shows balances, the forecast and what is old in it", async () => {
  backend({ "GET /liquidity": [liquidity] });
  await open("liquidity", "Money today and in the next seven days");
  expect(await screen.findByText("€8,000,000", { selector: "strong" })).toBeVisible();
  expect(screen.getByText(/older than it should be/)).toBeVisible();
  expect(screen.getByText(/Christmas Day \(Fri,? 25 Dec\)/)).toBeVisible();
  expect(screen.getByText("None yet")).toBeVisible();
  expect(screen.getByText("€500,000")).toBeVisible();
  const chart = screen.getByRole("img", { name: /next seven days/ });
  fireEvent.keyDown(chart, { key: "ArrowRight" });
  expect(document.querySelector(".tip")).toHaveTextContent("€10,000,000 Expected");
  chart.getBoundingClientRect = () => ({ left: 0, width: 720 }) as DOMRect;
  fireEvent.pointerMove(chart, { clientX: 700 });
  expect(document.querySelector(".tip")).toHaveTextContent("€6,600,000 Low");
  expect(document.querySelectorAll(".numbers tbody tr")).toHaveLength(7);
});

it("explains a missing forecast and warns below the minimum", async () => {
  backend({ "GET /liquidity": [{ ...liquidity, headroomEur: -5, days: [], currencies: [], holidays: [] }] });
  await open("liquidity", "Money today and in the next seven days");
  expect(await screen.findByText("A forecast needs 28 days of balances.")).toBeVisible();
  expect(screen.queryByText(/Bank holidays/)).toBeNull();
});

it("tries a what-if with every kind of change", async () => {
  const fine = scenario({ lowestHeadroomEur: 5e6, daysBelowMinimum: [], advice: "Even the low line stays above the minimum on every day." }, "All of it");
  const api = backend({
    "GET /liquidity": [liquidity],
    "GET /cases": [page([summary(), summary({ id: "c-2", number: "PAY-20002" })])],
    "GET /scenarios": [[scenario()], [fine, scenario()]],
    "POST /scenarios": [refuse(503, { detail: "The risk service rests" }), fine],
  });
  await open("scenarios", "Try a change before it happens");
  await screen.findByRole("img", { name: "Forecast with and without: Weak dollar" });
  expect(screen.getByText(/^-€400,000 on Wed,? 16 Dec$/)).toBeVisible();
  const user = userEvent.setup();
  await user.type(screen.getByLabelText("Name"), " All of it ");
  await user.clear(screen.getByLabelText(/Outflows/));
  await user.type(screen.getByLabelText(/Outflows/), "20");
  await user.click(screen.getByRole("button", { name: "Add money" }));
  const money = screen.getByRole("group", { name: "Money comes in" });
  await user.selectOptions(within(money).getByLabelText("Currency"), "USD");
  fireEvent.change(within(money).getByLabelText("Amount"), { target: { value: "750000" } });
  fireEvent.change(within(money).getByLabelText("On day"), { target: { value: "3" } });
  await user.click(screen.getByRole("button", { name: "Add money" }));
  fireEvent.change(within(money).getAllByLabelText("Amount")[1], { target: { value: "9" } });
  await user.click(screen.getByRole("button", { name: "Remove money comes in 2" }));
  await user.click(screen.getByRole("button", { name: "Add a delay" }));
  const later = screen.getByRole("group", { name: "A payment leaves later" });
  await user.selectOptions(within(later).getByLabelText("Currency"), "USD");
  fireEvent.change(within(later).getByLabelText("Amount"), { target: { value: "10" } });
  fireEvent.change(within(later).getByLabelText("Planned day"), { target: { value: "2" } });
  fireEvent.change(within(later).getByLabelText("Days later"), { target: { value: "4" } });
  await user.click(screen.getByRole("button", { name: "Add a move" }));
  const rates = screen.getByRole("group", { name: "Exchange rates move" });
  expect(within(rates).queryByRole("option", { name: "EUR" })).toBeNull();
  await user.selectOptions(within(rates).getByLabelText("Currency"), "USD");
  fireEvent.change(within(rates).getByLabelText("Percent against the euro"), { target: { value: "-7.5" } });
  await user.click(screen.getByLabelText(/PAY-20001/));
  await user.click(screen.getByLabelText(/PAY-20002/));
  await user.click(screen.getByLabelText(/PAY-20001/));
  await user.click(screen.getByRole("button", { name: "Work it out" }));
  expect(await screen.findByText("The risk service rests")).toBeVisible();
  await user.click(screen.getByRole("button", { name: "Work it out" }));
  const chart = await screen.findByRole("img", { name: "Forecast with and without: All of it" });
  expect(screen.getByText("+€400,000")).toBeVisible();
  expect(api.of("POST /scenarios")[1].body).toEqual({
    name: "All of it", outflowPercent: 20, releases: ["c-2"],
    fundings: [{ currency: "USD", amount: 750_000, day: 3 }],
    delays: [{ currency: "USD", amount: 10, day: 2, by: 4 }],
    rateMoves: [{ currency: "USD", percent: -7.5 }],
  });
  fireEvent.keyDown(chart, { key: "ArrowRight" });
  expect(document.querySelector(".tip")).toHaveTextContent("With the changes");
  await user.click(await screen.findByRole("button", { name: "Weak dollar" }));
  expect(screen.getByRole("img", { name: "Forecast with and without: Weak dollar" })).toBeVisible();
});

it("starts with an empty what-if page", async () => {
  backend({ "GET /liquidity": [{ ...liquidity, currencies: [] }], "GET /cases": [page([])], "GET /scenarios": [[]] });
  await open("scenarios", "Try a change before it happens");
  expect(await screen.findByText("Nothing tried yet")).toBeVisible();
  expect(await screen.findByText("None.")).toBeVisible();
  expect(screen.getByText("No payment is held.")).toBeVisible();
  expect(screen.getByRole("button", { name: "Add a move" })).toBeDisabled();
  await userEvent.click(screen.getByRole("button", { name: "Add money" }));
  await userEvent.clear(screen.getByLabelText("Amount"));
  expect(screen.getByLabelText("Amount")).toHaveValue(null);
});

it("leaves out a payment that was decided after it was ticked", async () => {
  vi.useFakeTimers({ shouldAdvanceTime: true });
  const api = backend({
    "GET /liquidity": [liquidity],
    "GET /cases": [page([summary(), summary({ id: "c-2", number: "PAY-20002", amount: 120.35 })]), page([summary()])],
    "GET /scenarios": [[]],
    "POST /scenarios": [scenario()],
  });
  await open("scenarios", "Try a change before it happens");
  const user = userEvent.setup({ advanceTimers: vi.advanceTimersByTime });
  await user.type(await screen.findByLabelText("Name"), "Both");
  await user.click(await screen.findByLabelText("PAY-20001, €482,500"));
  await user.click(screen.getByLabelText("PAY-20002, €120.35"));
  await act(() => vi.advanceTimersByTimeAsync(60_000));
  expect(screen.queryByLabelText(/PAY-20002/)).toBeNull();
  await user.click(screen.getByRole("button", { name: "Work it out" }));
  await waitFor(() => expect(api.of("POST /scenarios")).toHaveLength(1));
  expect(api.of("POST /scenarios")[0].body).toMatchObject({ releases: ["c-1"] });
});

it("lets a risk officer ask for a training and a model approver decide", async () => {
  signIn("risk-officer", "model-approver");
  const candidate = version({ version: 3, status: "CANDIDATE", decided_at: null, decided_name: null, note: null });
  const weak = version({ version: 2, status: "CANDIDATE", decided_at: null, problems: ["It misses too much", "It is worse"] });
  const training = { reason: "DRIFT", status: "DONE", requested_name: "Monitoring", created_at: "2026-12-09T12:00:00Z", error: null };
  const health = { at: "2026-12-09T12:00:00Z", status: "DRIFT" as const, detail: { samples: 900, limit: 0.25, features: { amount_z: 0.4 } } };
  const api = backend({
    "GET /models": [{ models: [model({ versions: [candidate, weak, version()], training, health })] }, { models: [model({ training: { ...training, status: "RUNNING" }, health: { ...health, status: "TOO_FEW" } })] }, { models: [model({ training: { ...training, status: "FAILED", error: "ValueError: no luck" }, health: { ...health, status: "HEALTHY" } })] }],
    "POST /models/payment-risk/versions/3/decisions": [refuse(409, { detail: "You asked for this version yourself" }), {}],
    "POST /models/payment-risk/training-runs": [new Response("", { status: 202 })],
  });
  await open("models", "Which models are in use, and who approved them");
  expect(await screen.findByText(/differ from the training data. A new training/)).toBeVisible();
  expect(screen.getByText("It cannot be approved: It misses too much. It is worse")).toBeVisible();
  expect(screen.getAllByText("Average precision, 1 is perfect")).toHaveLength(3);
  const [first, second] = screen.getAllByLabelText("Why");
  const [approve, blocked] = screen.getAllByRole("button", { name: "Approve" });
  expect(approve).toBeDisabled();
  await userEvent.type(first, "Better on every measure");
  await userEvent.type(second, "Not good enough yet");
  expect(blocked).toBeDisabled();
  await userEvent.click(approve);
  expect(await screen.findByText("You asked for this version yourself")).toBeVisible();
  await userEvent.click(screen.getAllByRole("button", { name: "Reject" })[0]);
  expect(await screen.findByRole("button", { name: "Training" })).toBeDisabled();
  expect(api.of("POST /models/payment-risk/versions/3/decisions").map((c) => c.body)).toEqual([
    { decision: "APPROVE", note: "Better on every measure" }, { decision: "REJECT", note: "Better on every measure" },
  ]);
  expect(screen.getByText(/too few to compare/)).toBeVisible();
});

it("starts a training, shows a failed one and takes an old version back", async () => {
  signIn("risk-officer", "model-approver");
  const failed = { reason: "SCHEDULE", status: "FAILED", requested_name: "Monitoring", created_at: "2026-12-09T12:00:00Z", error: "ValueError: no luck" };
  const api = backend({
    "GET /models": [{ models: [model({ versions: [version({ version: 2 }), version({ status: "RETIRED" }), version({ version: 0, status: "REJECTED" })], training: failed, health: { at: "2026-12-09T12:00:00Z", status: "HEALTHY", detail: { samples: 900, limit: 0.25, features: {} } } })] }],
    "POST /models/payment-risk/versions/1/decisions": [{}],
    "POST /models/payment-risk/training-runs": [{}],
  });
  await open("models", "Which models are in use, and who approved them");
  expect(await screen.findByText("The last training failed: ValueError: no luck")).toBeVisible();
  expect(screen.getByText(/look like the training data/)).toBeVisible();
  await userEvent.click(screen.getByRole("button", { name: "Train a new version" }));
  await waitFor(() => expect(api.of("POST /models/payment-risk/training-runs")).toHaveLength(1));
  await userEvent.click(screen.getByText("Used before"));
  const why = screen.getByLabelText("Why");
  await userEvent.type(why, "The new one holds too much");
  fireEvent.submit(why.closest("form")!);
  expect(api.of("POST /models/payment-risk/versions/1/decisions")).toHaveLength(0);
  await userEvent.click(screen.getByRole("button", { name: "Use it again" }));
  await waitFor(() => expect(why).toHaveValue(""));
});

const entry = (seq: number, changes = {}) => ({ seq, at: "2026-12-09T12:00:00Z", actor: "ravi", action: "decision.proposed", subject: "PAY-20001", details: '{"action":"RELEASE","amount":5}', hash: "ab", ...changes });

it("reads, checks and takes away the audit trail", async () => {
  const saved = vi.fn();
  vi.stubGlobal("URL", Object.assign(URL, { createObjectURL: () => "blob:x", revokeObjectURL: vi.fn() }));
  vi.spyOn(HTMLAnchorElement.prototype, "click").mockImplementation(function (this: HTMLAnchorElement) { saved(this.download); });
  const api = backend({
    "GET /audit": [({ query }: { query: URLSearchParams }) => (query.get("subject") ? [] : query.get("before") ? [entry(1, { details: { note: "x" } })] : [entry(60), entry(11)])],
    "GET /audit/archive": [[{ fromSeq: 1, toSeq: 50, objectKey: "aurora/50.ndjson", sha256: "0123456789abcdef99", archivedAt: "2026-12-09T12:00:00Z" }]],
    "GET /audit/check": [{ intact: true, entries: 60, brokenAt: null }, { intact: false, entries: 60, brokenAt: 7 }, refuse(503)],
    "GET /audit/export": [new Response("{}")],
  });
  await open("audit", "Who did what, and when");
  expect(await screen.findAllByText("Action: RELEASE, Amount: 5")).toHaveLength(2);
  expect(await screen.findByText("aurora/50.ndjson")).toBeVisible();
  const check = screen.getByRole("button", { name: "Check the chain" });
  await userEvent.click(check);
  expect(await screen.findByText("All 60 entries are as they were written.")).toBeVisible();
  await userEvent.click(check);
  expect(await screen.findByText(/The chain breaks at entry 7/)).toBeVisible();
  await userEvent.click(check);
  expect(await screen.findByText("The service answered 503")).toBeVisible();
  await userEvent.click(screen.getByRole("button", { name: "Older" }));
  expect(await screen.findByText("Note: x")).toBeVisible();
  expect(api.of("GET /audit").at(-1)!.query.get("before")).toBe("11");
  expect(screen.getByRole("button", { name: "Older" })).toBeDisabled();
  await userEvent.click(screen.getByRole("button", { name: "Newest" }));
  await screen.findAllByText("Action: RELEASE, Amount: 5");
  await userEvent.click(screen.getByRole("button", { name: "Download all" }));
  await waitFor(() => expect(saved).toHaveBeenCalledWith("audit.ndjson"));
  fireEvent.change(screen.getByLabelText("Case or model"), { target: { value: " PAY-1 " } });
  expect(await screen.findByText("There is no entry.")).toBeVisible();
});

it("leads back from the end of the entries of one case", async () => {
  backend({
    "GET /audit": [({ query }: { query: URLSearchParams }) => (query.get("before") ? [] : [entry(60), entry(11)])],
    "GET /audit/archive": [[]],
  });
  await open("audit", "Who did what, and when");
  fireEvent.change(screen.getByLabelText("Case or model"), { target: { value: "PAY-20001" } });
  await screen.findAllByText("Action: RELEASE, Amount: 5");
  await userEvent.click(screen.getByRole("button", { name: "Older" }));
  expect(await screen.findByText("There is no entry.")).toBeVisible();
  expect(screen.getByRole("button", { name: "Older" })).toBeDisabled();
  await userEvent.click(screen.getByRole("button", { name: "Newest" }));
  expect(await screen.findAllByText("Action: RELEASE, Amount: 5")).toHaveLength(2);
});

it("shows an empty archive and the monthly report with its file", async () => {
  const saved = vi.fn();
  vi.stubGlobal("URL", Object.assign(URL, { createObjectURL: () => "blob:x", revokeObjectURL: vi.fn() }));
  vi.spyOn(HTMLAnchorElement.prototype, "click").mockImplementation(function (this: HTMLAnchorElement) { saved(this.download); });
  const row = { day: "2026-12-09", rail: "SWIFT", currency: "USD", held: 4, released: 1, rejected: 1, expired: 1, refused: 0, stillOpen: 1, amountEur: 400_000, medianMinutesToDecide: 30 };
  const api = backend({
    "GET /audit": [[entry(1)]],
    "GET /audit/archive": [[]],
    "GET /reports/held-payments": [{ rows: [row, { ...row, rail: "NEW_RAIL", medianMinutesToDecide: null }] }, { rows: [] }],
    "GET /reports/held-payments/file": [new Response("day")],
  });
  await open("audit", "Who did what, and when");
  expect(await screen.findByText("Nothing is archived yet.")).toBeVisible();
  act(() => { window.location.hash = "#/reports"; });
  expect(await screen.findByText(/8 payments worth €800,000 were held: 2 released, 2 rejected and 2 rejected because/)).toBeVisible();
  expect(screen.getByText("NEW_RAIL, USD")).toBeVisible();
  const month = screen.getByLabelText("Month");
  fireEvent.change(month, { target: { value: "2026-11" } });
  expect(await screen.findByText("No payment was held in this month.")).toBeVisible();
  await userEvent.click(screen.getByRole("button", { name: "Download as CSV" }));
  await waitFor(() => expect(saved).toHaveBeenCalledWith("held-payments-2026-11.csv"));
  const asked = api.calls.length;
  fireEvent.change(month, { target: { value: "" } });
  expect(screen.getByRole("button", { name: "Download as CSV" })).toBeDisabled();
  expect(api.calls).toHaveLength(asked);
});
