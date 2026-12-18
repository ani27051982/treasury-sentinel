// Author: Animesh Kumar Dubey
import { cleanup, fireEvent, render, screen } from "@testing-library/react";
import { afterEach, describe, expect, it } from "vitest";
import App from "./App";

afterEach(cleanup);

describe("Treasury Sentinel console", () => {
  it("shows the approval queue and its human-control boundary", () => {
    render(<App />);
    expect(screen.getByRole("heading", { name: /liquidity & payment intelligence/i })).toBeInTheDocument();
    expect(screen.getByText(/no payment moves without an authorized human approval/i)).toBeInTheDocument();
    expect(screen.getAllByRole("button", { name: /approve PAY/i })).toHaveLength(3);
  });

  it("records a demo decision without sending a payment", () => {
    render(<App />);
    fireEvent.click(screen.getByRole("button", { name: "Approve PAY-20481" }));
    expect(screen.getByRole("status")).toHaveTextContent(/no payment was sent/i);
    expect(screen.getByText("Approved")).toBeInTheDocument();
  });

  it("rejects a case, records it and lowers the pending approvals count", () => {
    render(<App />);
    const pending = () => screen.getByText("PENDING APPROVALS").parentElement?.querySelector("strong");
    expect(pending()).toHaveTextContent("3");

    fireEvent.click(screen.getByRole("button", { name: "Reject PAY-20476" }));

    expect(screen.getByRole("status")).toHaveTextContent("PAY-20476: rejected in demo mode. No payment was sent.");
    expect(screen.getByText("Rejected")).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Reject PAY-20476" })).not.toBeInTheDocument();
    expect(screen.getByText("Recorded")).toBeInTheDocument();
    expect(screen.getAllByRole("button", { name: /approve PAY/i })).toHaveLength(2);
    expect(pending()).toHaveTextContent("2");
  });
});
