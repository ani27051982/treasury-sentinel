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
});
