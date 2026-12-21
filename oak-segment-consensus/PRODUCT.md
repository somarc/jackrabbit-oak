# Product

<!-- impeccable:product-schema 1 -->

## Platform

web

## Users

- **The builder (primary).** Marc, developing and testing Oak Chain on a local three-validator
  cluster (`localhost:8090`, `8092`, `8094`). Many visits a day, between builds, restarts and
  convergence campaigns. Reads dense pages fast and wants every number traceable to its source.
- **Colleagues in a demo (secondary).** Engineers and stakeholders who know AEM or Oak but not
  Aeron, Raft or the validator. The pages must explain themselves while someone narrates.

## Product Purpose

The validator-local operator UI of `oak-segment-consensus`, the Oak Chain validator runtime. Each
validator serves it from its own HTTP port. It shows this validator's view of the cluster and
lets the builder inspect every route, without mutating anything. Success: the builder answers
"is the cluster healthy, who leads, what is Aeron doing, what does this route return" in
seconds, and a demo audience follows along without a glossary.

Surfaces:

- **Dashboard** (`/`): cluster posture (role, leader, term, members, reachable, quorum), the
  drill-down planes and the key validator-native endpoints.
- **Aeron** (`/aeron`, new): the Aeron cockpit. Cluster at a glance (member roles, election and
  consensus-module state, commit and log positions, snapshots, errors) with every Aeron counter,
  the distinct error log and the loss report one level down.
- **API Browser** (`/api-browser`): the live route catalog from `/v1/index`, grouped by domain,
  with a request builder and response viewer.
- **CRX/OC** (`/explorer`) and **Config** (`/console/configMgr`): out of scope. They are
  deliberate homages (CRXDE Lite and the Apache Felix Web Console) and keep their own looks.

## Positioning

One Apache Jackrabbit Oak repository replicated by ordering, not copying: Aeron Cluster (Raft)
orders every signed write, and each validator applies it to its own Oak Segment (TAR) store.
Validators are wallets; a write is `COMMITTED` only after a majority applied and flushed it. The
UI is the one place where Oak, Aeron and the chain meet in a single live view.

## Operating Context

- Served by the validator's embedded Jetty from one HTML template per page
  (`src/main/resources/*-template.html`) with server-side `{{TOKEN}}` substitution and inline
  CSS and JS; pages fetch JSON from the same validator.
- Token auth: browsers sign in once at `/login` and carry a session cookie.
- A shared header (`shared-header.html`, `shared-header.css`) carries the brand, the tabs and the
  payment-mode badge (MOCK, LOCAL CHAIN, SEPOLIA, MAINNET); CRX/OC uses it too.
- The local cluster runs in mock payment mode; Aeron 1.53 with an embedded media driver,
  archive and consensus module per validator.

## Capabilities and Constraints

- Read-only. Mutations go through signed API and CLI flows, never these pages.
- Must render offline: no web fonts, no CDN, no external assets.
- Function, routes and data contracts of Dashboard and API Browser stay as they are; this work is
  visual. The Aeron tab adds a read-only JSON route for its counters.
- Upstream browser UX belongs to governed `/ops/v1/*` surfaces via the edge worker; these pages
  are validator-local diagnostics.

## Brand Commitments

- Name: "Blockchain AEM" in the header, with the stacked-layers mark.
- The payment-mode badge stays visible on every page.

## Evidence on Hand

- Live three-node cluster: `/v1/aeron/cluster-state`, `/v1/ops/snapshots/*`, `/metrics`
  (Aeron system and stream counters), `/v1/index` (50 routes).
- `README.md` in this module: how the validator works and its maturity.
- No benchmarks or production claims exist; do not invent any.

## Product Principles

1. Runtime truth first: every value on screen comes from a named API or Aeron counter.
2. Dense for the builder, self-explaining for the demo: labels teach without slowing the expert.
3. Read-only and local: nothing on these pages changes the cluster.
4. Self-contained: one template per page, no network dependencies.
