// Author: Animesh Kumar Dubey
import { act, render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { beforeEach, expect, it, vi } from "vitest";
import { advice, backend, detail, proposal, refuse, signIn, soon } from "./test-backend";

vi.mock("keycloak-js", async () => ({ default: (await import("./test-backend")).FakeKeycloak }));

import { App } from "./App";

const show = async () => {
  window.location.hash = "#/cases/c-1";
  render(<App />);
  await screen.findByRole("heading", { name: "Decision" });
};
beforeEach(() => signIn("risk-officer"));

it("lets a risk officer propose with a reason", async () => {
  const api = backend({
    "GET /cases/c-1": [detail({ needsSenior: true }), detail({ status: "PROPOSED", needsSenior: true, proposals: [proposal({ yours: true })] })],
    "POST /cases/c-1/proposals": [refuse(409, { detail: "This case is already decided" }), {}],
  });
  await show();
  expect(screen.getByRole("heading", { name: "One payment, two people" })).toBeVisible();
  expect(screen.getByText("Account •••• 0503 in Türkiye")).toBeVisible();
  expect(screen.getByText("Send the payment back", { selector: "b" })).toBeVisible();
  expect(screen.getByText(/84% sure/)).toBeVisible();
  expect(screen.getByText(/at least €1,250,000 stay above/)).toBeVisible();
  expect(screen.getByText("No, fresh.")).toBeVisible();
  expect(screen.getByText("PAY-19999 by swift, rejected")).toBeVisible();
  expect(screen.getByText(/needs a senior approver as the second person/)).toBeVisible();
  const send = screen.getByRole("button", { name: "Propose" });
  await userEvent.click(screen.getByLabelText("Release the payment"));
  await userEvent.type(screen.getByLabelText("Why"), "Too short ");
  expect(send).toBeDisabled();
  await userEvent.type(screen.getByLabelText("Why"), "no longer");
  await userEvent.click(send);
  expect(await screen.findByText("This case is already decided")).toBeVisible();
  await userEvent.click(send);
  expect(await screen.findByText("You proposed this, so another person has to confirm it.")).toBeVisible();
  expect(api.of("POST /cases/c-1/proposals")[1].body).toEqual({ action: "RELEASE", rationale: "Too short no longer" });
  expect(screen.queryByRole("button", { name: /Confirm/ })).toBeNull();
});

it("asks for another investigation", async () => {
  const api = backend({
    "GET /cases/c-1": [detail({ recommendation: null, recommendedAt: null, purpose: null, modelVersion: null, score: null, reasons: [] })],
    "POST /cases/c-1/investigations": [new Response("", { status: 202 })],
  });
  await show();
  expect(screen.getByText(/The evidence is being gathered/)).toBeVisible();
  expect(screen.getByText("None given")).toBeVisible();
  expect(screen.getByText(/No model scored it/)).toBeVisible();
  await userEvent.click(screen.getByRole("button", { name: "Investigate again" }));
  await waitFor(() => expect(api.of("POST /cases/c-1/investigations")).toHaveLength(1));
});

it("lets a second person confirm with a note", async () => {
  signIn("approver");
  const closed = detail({
    status: "CLOSED", outcome: "RELEASED", closedAt: "2026-12-09T12:30:00Z",
    proposals: [proposal({ id: "p-0", action: "REJECT", status: "DECLINED", checker: "mona", note: "Ask again", decidedAt: "2026-12-09T12:05:00Z", createdAt: "2026-12-09T12:04:00Z" }), proposal({ status: "CONFIRMED", checker: "mona", decidedAt: "2026-12-09T12:20:00Z" })],
    commands: [{ id: "x", action: "RELEASE", status: "DONE", reference: "RAIL-1", detail: null, statusChecks: 2, updatedAt: "2026-12-09T12:29:00Z" }, { id: "y", action: "RELEASE", status: "SENDING", reference: null, detail: null, statusChecks: 0, updatedAt: "2026-12-09T12:21:00Z" }],
  });
  const api = backend({
    "GET /cases/c-1": [detail({ status: "PROPOSED", proposals: [proposal()] }), detail({ status: "CONFIRMED", proposals: [proposal({ status: "CONFIRMED", checker: "mona", decidedAt: "2026-12-09T12:20:00Z" })] }), closed],
    "POST /cases/c-1/confirmations": [{}],
  });
  await show();
  expect(screen.queryByRole("button", { name: "Investigate again" })).toBeNull();
  await userEvent.type(screen.getByLabelText("Note"), "Looks right");
  await userEvent.click(screen.getByRole("button", { name: "Confirm: release the payment" }));
  expect(await screen.findByText(/Both people agreed/)).toBeVisible();
  expect(screen.queryByText(/ left$/)).toBeNull();
  expect(screen.queryByText(/rejected when the time is over/)).toBeNull();
  expect(api.of("POST /cases/c-1/confirmations")[0].body).toEqual({ proposalId: "p-1", answer: "CONFIRM", note: "Looks right" });
  expect(await screen.findByText(/This case is closed since/, {}, { timeout: 5000 })).toBeVisible();
  const history = screen.getByRole("region", { name: "History" });
  const lines = [...history.querySelectorAll("li b")].map((b) => b.textContent);
  expect(lines).toEqual(["The payment was held", "ravi proposed: send the payment back", "mona declined it", "ravi proposed: release the payment", "mona confirmed it", "Command to the rail: sending", "Command to the rail: done"]);
  expect(history).toHaveTextContent("RAIL-1, asked 2 times");
});

it("lets a second person decline, and leaves large payments to a senior", async () => {
  signIn("approver");
  const api = backend({
    "GET /cases/c-1": [detail({ status: "PROPOSED", proposals: [proposal()] }), detail({ status: "PROPOSED", needsSenior: true, proposals: [proposal({ id: "p-2" })] })],
    "POST /cases/c-1/confirmations": [{}],
  });
  await show();
  await userEvent.click(screen.getByRole("button", { name: "Decline the proposal" }));
  expect(await screen.findByText("A senior approver has to confirm it.")).toBeVisible();
  expect(api.of("POST /cases/c-1/confirmations")[0].body).toEqual({ proposalId: "p-1", answer: "DECLINE", note: null });
});

it("tells a viewer who has to act, and warns about the minimum balance", async () => {
  vi.useFakeTimers({ shouldAdvanceTime: true });
  signIn();
  const short = { ...advice, action: "ESCALATE" as const, documents: [], similarCases: [], liquidity: { lowestHeadroomEur: -300_000, lowestDay: "2026-12-12", belowMinimum: true } };
  backend({
    "GET /cases/c-1": [detail({ recommendation: short, dueAt: soon(30) }), detail({ status: "PROPOSED", recommendation: { ...advice, liquidity: null }, proposals: [proposal(), proposal({ id: "p-0", status: "EXPIRED", decidedAt: "2026-12-09T12:05:00Z" })] })],
  });
  await show();
  expect(screen.getByText("A risk officer has to propose what to do.")).toBeVisible();
  expect(screen.getByText(/€300,000 below its minimum/)).toBeVisible();
  expect(screen.getByText("30 min left")).toBeVisible();
  await act(() => vi.advanceTimersByTimeAsync(3000));
  expect(await screen.findByText("An approver has to confirm it.")).toBeVisible();
  expect(screen.getByText("Nobody answered in time")).toBeVisible();
});

it("says when there is no such case and forgets an answer for a page that was left", async () => {
  let late: (value: unknown) => void = () => undefined;
  backend({ "GET /cases/c-1": [() => new Promise((done) => { late = done; })], "GET /cases/c-2": [refuse(404, { detail: "There is no such case" })] });
  window.location.hash = "#/cases/c-1";
  const { rerender } = render(<App />);
  expect(screen.getByRole("status")).toHaveTextContent("Loading");
  act(() => { window.location.hash = "#/cases/c-2"; });
  expect(await screen.findByText("There is no such case")).toBeVisible();
  await act(async () => late(detail()));
  rerender(<App />);
  expect(screen.getByText("There is no such case")).toBeVisible();
});

it("shows the exact amount, and does not say that people agreed when their time ran out", async () => {
  signIn("approver");
  const late = proposal({ status: "EXPIRED", decidedAt: "2026-12-10T12:00:00Z", note: "Nobody answered in time" });
  backend({ "GET /cases/c-1": [detail({ status: "CHECKING", amount: 1_099_999.55, currency: "USD", amountEur: 999_999.6, proposals: [late] })] });
  await show();
  expect(screen.getByRole("heading", { name: "US$1,099,999.55" })).toBeVisible();
  expect(screen.getByText("€999,999.60")).toBeVisible();
  expect(screen.getByText(/Nobody decided in time, so the payment is rejected. The payment rail is being told/)).toBeVisible();
  expect(screen.queryByText(/Both people agreed/)).toBeNull();
});
