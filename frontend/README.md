<!-- Author: Animesh Kumar Dubey -->

# Console

React and TypeScript, served by nginx behind the API gateway. It shows only what the API answers and has no
data of its own. The start page, held payments with their evidence, approvals, liquidity, what-if runs, models,
reports and the audit trail are separate pages; the last two are for auditors.

Start the platform from the root of the repository and open <http://localhost:3000>. The users are in the
[main README](../README.md#run-it).

To work on the console itself, stop the gateway, publish the API and start Vite in its place, on the address
that Keycloak knows:

```bash
docker compose -f docker-compose.yml -f docker-compose.test.yml up --build --wait
docker compose stop gateway
cd frontend && npm ci && npm run dev
```

| Command | Does |
|---|---|
| `npm run coverage` | Tests with Vitest and Testing Library. Fails under 99% of lines or branches |
| `npm run build` | Checks the types and builds |
| `npm run e2e` | Four stories in Chromium against the running platform, with the WCAG 2.2 AA rules and the width of a phone. Run `npx playwright install chromium` once before |

The tokens stay in memory, so a reload signs in again through Keycloak's own session. Nothing is stored in the
browser. A content security policy allows only this address and Keycloak.
