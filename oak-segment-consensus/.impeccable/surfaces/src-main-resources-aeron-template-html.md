---
version: 1
slug: "src-main-resources-aeron-template-html"
primary_target: "src/main/resources/aeron-template.html"
related_targets: ["src/main/resources/dashboard-template.html","src/main/resources/api-browser-template.html"]
---

## Scope
Aeron tab (`/aeron`, new), Dashboard (`/`) and API Browser (`/api-browser`) share one world. CRX/OC and Config keep their own bodies; the shared header (also on CRX/OC) adopts this world's bar.

## Mode
Operate. Audience: the builder (daily, dense) and colleagues in demos (self-explaining labels).

## Job
Aeron: answer "who leads, which term, where is commit, is any member behind, is Aeron itself healthy" in seconds, with every counter, the distinct error log and the loss report one level down. Dashboard: cluster posture and the way into each plane. API Browser: find a route, send it, read the response.

## Constraints
Offline (no web fonts or CDN; system Helvetica Neue stack), one template per page with inline CSS/JS, read-only, function and routes of Dashboard and API Browser unchanged.

## Direction contract
THESIS: The replication log is a railway line and the validators are trains on it; the UI reads like a Swiss timetable, refusing the category's dark neon tile dashboard.
OWN-WORLD: White ground, ink #141414 bars for table heads and the header, one signal red #d8232a for the active tab, the brand mark and the line's current term; member colours blue #1f5fae, ink, violet #6b4fa3; amber #e8a33d only for degraded, red text plus icon only for critical. Helvetica Neue with tabular figures, Menlo only for endpoints, channels and paths; square corners, 1px rules, zebra rows.
STORY: The visitor sees the line first: genesis to commit, terms as zones, every member at its log position, the signal at commit. Then the timetable tables (members, watch list), then tabs into Transport, Archive, All counters, Error log, Loss report. A demo audience reads the line without a glossary; the builder reads the tables.
FIRST VIEWPORT: Black 52px header with brand, tabs, mode badge. Title row "Aeron" with a ruled metadata strip and Auto/Refresh/JSON controls. Full-width log line (term zones from recording.log, ticks in bytes, member trains at their recorded positions, commit signal with its label), and hung directly under it the Timetable chart (graphical timetable, 1/5/15 min). Below the fold: Network graph beside the Members and Watch timetables, then the detail tabs. Revised after the user chose the timetable and network moves from the dashboards survey.
FORM: Railway timetable and network-line diagram (IMPECCABLE’S PICK, my rank 1 of 7); seed:f0020f3574e1e3f4.
FINISH: "unreviewed and undocumented is unfinished; this build ends with the finish review, the verdict, DESIGN.md, and every shipping raster carrying its provenance"
