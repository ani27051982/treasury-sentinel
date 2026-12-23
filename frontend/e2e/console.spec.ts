// Author: Animesh Kumar Dubey
// What people do in the console, in a real browser against the running platform. Every page is also
// checked against the WCAG rules and at the width of a phone, and the pictures of the README are taken.
import { readFileSync } from "node:fs";
import { expect, test, type APIRequestContext, type Page } from "@playwright/test";
import axe from "axe-core";

const REALM = JSON.parse(readFileSync(new URL("../../infra/keycloak/treasury-realm.json", import.meta.url), "utf8"));
const KEYCLOAK = "http://localhost:8083";
let problems: string[] = [];

test.beforeEach(({ page, baseURL }) => {
  problems = [];
  page.on("pageerror", (error) => problems.push(error.message));
  // The content security policy reports here too.
  page.on("console", (message) => message.type() === "error" && problems.push(message.text()));
  page.on("request", (request) => {
    const { origin, protocol } = new URL(request.url());
    if (protocol.startsWith("http") && ![baseURL, KEYCLOAK].includes(origin)) problems.push(`A request left for ${request.url()}`);
  });
});
test.afterEach(() => expect(problems).toEqual([]));

async function open(page: Page, person: string, path = "") {
  await page.goto(`/#/${path}`);
  await page.locator("#username").fill(person);
  await page.locator("#password").fill(REALM.users.find((user: { username: string }) => user.username === person).credentials[0].value);
  await page.locator("#kc-login").click();
  await expect(page.locator(".user-chip")).toContainText(person);
}

/** A payment that has to be held, sent by the company's own system. Returns the id of its case. */
async function heldPayment(request: APIRequestContext, amount: number): Promise<string> {
  const secret = REALM.clients.find((client: { clientId: string }) => client.clientId === "aurora-payments").secret;
  const token = await request.post(`${KEYCLOAK}/realms/treasury/protocol/openid-connect/token`, {
    form: { grant_type: "client_credentials", client_id: "aurora-payments", client_secret: secret },
  });
  const sent = await request.post("/api/v1/payment-events", {
    headers: { Authorization: `Bearer ${(await token.json()).access_token}`, "Idempotency-Key": `browser-${crypto.randomUUID()}` },
    data: {
      accountId: "DEMO-AUR-operations-eur", rail: "SEPA_INSTANT", amount, currency: "EUR", purpose: "Machine parts, second half",
      beneficiaryAccount: `DEMOTR${String(Math.floor(Math.random() * 1e12)).padStart(12, "0")}`, beneficiaryCountry: "TR",
      requestedAt: new Date().toISOString(),
    },
  });
  expect(sent.status()).toBe(202);
  return (await sent.json()).id;
}

/** Signing out ends at the sign-in page, which then belongs to the next person. */
async function signOut(page: Page) {
  await page.getByRole("button", { name: "Sign out" }).click();
  await expect(page.locator("#username")).toBeVisible();
}

/** The WCAG rules, no sideways scrolling on a phone, and a picture at both widths. */
async function look(page: Page, name: string) {
  await page.evaluate(() => document.fonts.ready);
  await page.evaluate(axe.source);
  const found = await page.evaluate(async () => {
    const { violations } = await (window as unknown as { axe: typeof axe }).axe.run(document, { runOnly: ["wcag2a", "wcag2aa", "wcag21a", "wcag21aa", "wcag22aa"] });
    return violations.map((rule) => `${rule.id}: ${rule.nodes.map((node) => node.target).join(" | ")}`);
  });
  expect.soft(found, name).toEqual([]);
  await page.screenshot({ path: `e2e/artifacts/pictures/${name}.png` });
  await page.setViewportSize({ width: 390, height: 800 });
  const sticksOut = await page.evaluate(() => {
    const visible = document.documentElement.clientWidth;
    if (document.documentElement.scrollWidth <= visible) return [];
    return [...document.querySelectorAll("body *")].filter((part) => part.getBoundingClientRect().right > visible)
      .map((part) => `${part.tagName} ${part.getAttribute("class") ?? ""} ${part.textContent?.slice(0, 30)}`).slice(-8);
  });
  expect.soft(sticksOut, `${name} fits a phone`).toEqual([]);
  await page.screenshot({ path: `e2e/artifacts/pictures/${name}-phone.png` });
  await page.setViewportSize({ width: 1360, height: 900 });
}

test("two people release a payment", async ({ page, browser, request }) => {
  const id = await heldPayment(request, 480_000);
  await open(page, "ravi", "cases");
  await expect(page.getByRole("heading", { name: "Payments that wait for people" })).toBeVisible();
  await look(page, "cases");
  await page.goto(`/#/cases/${id}`);
  await expect(page.getByText("Needs a proposal")).toBeVisible();
  await expect(page.getByRole("heading", { name: "Next steps" })).toBeVisible();
  await look(page, "case");
  const propose = page.getByRole("button", { name: "Propose" });
  await expect(propose).toBeDisabled();
  await page.getByLabel("Release the payment").check();
  await page.getByLabel("Why").fill("The supplier confirmed the new account by telephone.");
  await propose.click();
  await expect(page.getByText("You proposed this, so another person has to confirm it.")).toBeVisible();

  const other = await browser.newContext();
  const mona = await other.newPage();
  await open(mona, "mona", "approvals");
  await look(mona, "approvals");
  await mona.goto(`/#/cases/${id}`);
  await mona.getByLabel("Note").fill("I called them too.");
  await mona.getByRole("button", { name: "Confirm: release the payment" }).click();
  await expect(mona.getByText("This case is closed since")).toBeVisible();
  await expect(mona.getByText("mona confirmed it")).toBeVisible();
  await other.close();
  // Nobody has to reload: the first person sees it too.
  await expect(page.getByText("Released", { exact: true })).toBeVisible();
});

test("a large payment needs a senior approver", async ({ page, request }) => {
  const id = await heldPayment(request, 2_500_000);
  await open(page, "ravi", `cases/${id}`);
  await page.getByLabel("Send the payment back").check();
  await page.getByLabel("Why").fill("Nobody at the supplier knows this account.");
  await page.getByRole("button", { name: "Propose" }).click();
  await expect(page.getByText("You proposed this, so another person has to confirm it.")).toBeVisible();
  await signOut(page);
  await open(page, "mona", `cases/${id}`);
  await expect(page.getByText("A senior approver has to confirm it.")).toBeVisible();
  await signOut(page);
  await open(page, "sana", `cases/${id}`);
  await page.getByRole("button", { name: "Confirm: send the payment back" }).click();
  await expect(page.getByText("This case is closed since")).toBeVisible();
});

test("money, what-if runs and models", async ({ page }) => {
  await open(page, "ravi");
  await expect(page.getByText("AVAILABLE LIQUIDITY")).toBeVisible();
  await expect(page.getByRole("heading", { name: "Payments by hour" })).toBeVisible();
  await look(page, "overview");
  await page.getByRole("link", { name: "Liquidity" }).click();
  await expect(page.getByRole("heading", { name: "The next seven days" })).toBeVisible();
  await look(page, "liquidity");
  await page.getByRole("link", { name: "What if" }).click();
  await page.getByLabel("Name").fill("Weak dollar and a late customer");
  await page.getByLabel("Outflows, percent more or less").fill("15");
  await page.getByRole("button", { name: "Add a move" }).click();
  await page.getByRole("button", { name: "Work it out" }).click();
  await expect(page.getByRole("heading", { name: "Weak dollar and a late customer" })).toBeVisible();
  await look(page, "what-if");
  await page.getByRole("link", { name: "Models" }).click();
  await expect(page.getByText("In use").first()).toBeVisible();
  await look(page, "models");
});

test("an auditor reads everything and changes nothing", async ({ page }) => {
  await open(page, "iris", "audit");
  await page.getByRole("button", { name: "Check the chain" }).click();
  await expect(page.getByText(/All [\d,]+ entries are as they were written/)).toBeVisible();
  await look(page, "audit");
  const saving = page.waitForEvent("download");
  await page.getByRole("button", { name: "Download all" }).click();
  expect((await saving).suggestedFilename()).toBe("audit.ndjson");
  await page.getByRole("link", { name: "Reports" }).click();
  await expect(page.getByRole("heading", { name: "Held payments" })).toBeVisible();
  await expect(page.getByRole("table")).toBeVisible({ timeout: 60_000 });
  await look(page, "reports");
  await page.getByRole("link", { name: "Risk cases" }).click();
  await page.locator(".case-link").first().click();
  await expect(page.getByRole("heading", { name: "Decision" })).toBeVisible();
  await expect(page.getByRole("button", { name: "Propose" })).toHaveCount(0);
});
