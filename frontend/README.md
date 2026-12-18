<!-- Author: Animesh Kumar Dubey -->

# Treasury Sentinel Frontend

React + TypeScript operations console for liquidity forecasts, payment-risk cases, model health, and maker/checker review. The current frontend uses clearly labeled synthetic/demo data. Approve and reject controls update demo state only; they do not move money or call payment rails.

## Requirements

- Node.js 20.19+ or 22.12+ (Node.js 22 LTS recommended)
- npm 10+
- Backend services are optional for the demo UI; configure API URLs only when running the integrated stack.

## Install and run locally

```bash
cd frontend
npm install
npm run dev
```

Open the local URL printed by Vite, usually `http://localhost:5173`.

To build and preview the production bundle:

```bash
npm run build
npm run preview
```

Run the component tests:

```bash
npm test
```

Run them with line coverage (fails below 90%):

```bash
npm run coverage
```

## Connect to the local platform

From the repository root, start the Java API, Python service, PostgreSQL, Redis, and Keycloak with Docker Compose:

```bash
docker compose up --build
```

In a second terminal, run the frontend with `cd frontend && npm install && npm run dev`. The app remains safe to explore without backend connectivity. API integration and OIDC login are wired as the service endpoints are implemented; never place client secrets in frontend environment variables.

## Tests and build

Vitest and React Testing Library cover the visible approval workflow and enforce that demo decisions do not trigger a payment. GitHub Actions runs the frontend tests with a 90% line coverage gate and the production build on pushes and pull requests.
