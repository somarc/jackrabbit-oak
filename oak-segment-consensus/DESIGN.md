---
name: Oak Segment Consensus operator UI
description: Validator-local diagnostics for Oak Chain, set as a Swiss railway timetable.
colors:
  ink: "#141414"
  paper: "#ffffff"
  zebra: "#f4f4f4"
  rule: "#d6d6d6"
  muted: "#555555"
  faint: "#6b6b6b"
  ink-hover: "#333333"
  lamp-grey: "#9a9a9a"
  signal: "#d8232a"
  go: "#1b8046"
  amber: "#e8a33d"
  amber-ink: "#7a4a00"
  amber-wash: "#fdf1dd"
  critical: "#b3141b"
  critical-wash: "#fbe9ea"
  notice-wash: "#eef3fa"
  member-blue: "#1f5fae"
  member-ink: "#141414"
  member-violet: "#6b4fa3"
  member-teal: "#0f7a6e"
  member-umber: "#9a5b13"
typography:
  display:
    fontFamily: "\"Helvetica Neue\", Helvetica, Arial, sans-serif"
    fontSize: "34px"
    fontWeight: 700
    lineHeight: 1.1
    letterSpacing: "-0.01em"
  headline:
    fontFamily: "\"Helvetica Neue\", Helvetica, Arial, sans-serif"
    fontSize: "28px"
    fontWeight: 700
    lineHeight: 1.2
    letterSpacing: "-0.01em"
  metric:
    fontFamily: "\"Helvetica Neue\", Helvetica, Arial, sans-serif"
    fontSize: "22px"
    fontWeight: 700
    letterSpacing: "-0.01em"
    fontFeature: "\"tnum\""
  title:
    fontFamily: "\"Helvetica Neue\", Helvetica, Arial, sans-serif"
    fontSize: "16px"
    fontWeight: 700
    letterSpacing: "-0.005em"
  body:
    fontFamily: "\"Helvetica Neue\", Helvetica, Arial, sans-serif"
    fontSize: "14px"
    fontWeight: 400
    lineHeight: 1.45
    fontFeature: "\"tnum\""
  label:
    fontFamily: "\"Helvetica Neue\", Helvetica, Arial, sans-serif"
    fontSize: "12px"
    fontWeight: 700
  badge:
    fontFamily: "\"Helvetica Neue\", Helvetica, Arial, sans-serif"
    fontSize: "11px"
    fontWeight: 700
    letterSpacing: "0.08em"
  mono:
    fontFamily: "Menlo, \"SF Mono\", Consolas, monospace"
    fontSize: "12.5px"
    lineHeight: 1.5
rounded:
  none: "0px"
spacing:
  xs: "4px"
  sm: "8px"
  cell: "10px"
  md: "12px"
  lg: "18px"
  page-y: "24px"
  section: "28px"
  gutter: "32px"
components:
  header-bar:
    backgroundColor: "{colors.ink}"
    textColor: "{colors.paper}"
    height: "52px"
    padding: "0 32px"
  nav-link:
    textColor: "#bdbdbd"
    typography: "{typography.body}"
    padding: "0 16px"
  brand-mark:
    backgroundColor: "{colors.signal}"
    size: "26px"
    rounded: "{rounded.none}"
  button:
    backgroundColor: "{colors.paper}"
    textColor: "{colors.ink}"
    rounded: "{rounded.none}"
    padding: "6px 12px"
  button-hover:
    backgroundColor: "{colors.zebra}"
  button-pressed:
    backgroundColor: "{colors.ink}"
    textColor: "{colors.paper}"
  button-primary-hover:
    backgroundColor: "{colors.ink-hover}"
  segmented-button:
    padding: "4px 10px"
    rounded: "{rounded.none}"
  tab:
    textColor: "{colors.muted}"
    padding: "8px 18px"
  tab-selected:
    backgroundColor: "{colors.ink}"
    textColor: "{colors.paper}"
  table-head:
    backgroundColor: "{colors.ink}"
    textColor: "{colors.paper}"
    typography: "{typography.label}"
    padding: "7px 10px"
  table-cell:
    backgroundColor: "{colors.paper}"
    padding: "8px 10px"
  table-cell-zebra:
    backgroundColor: "{colors.zebra}"
  row-degraded:
    backgroundColor: "{colors.amber-wash}"
    textColor: "{colors.amber-ink}"
  row-critical:
    backgroundColor: "{colors.critical-wash}"
    textColor: "{colors.critical}"
  row-notice:
    backgroundColor: "{colors.notice-wash}"
  mode-badge-mock:
    backgroundColor: "{colors.amber}"
    textColor: "{colors.ink}"
    typography: "{typography.badge}"
    padding: "0 9px"
  field:
    backgroundColor: "{colors.paper}"
    textColor: "{colors.ink}"
    padding: "6px 10px"
    rounded: "{rounded.none}"
  error-state:
    backgroundColor: "{colors.critical-wash}"
    textColor: "{colors.ink}"
    padding: "12px 14px"
---

# Design System: Oak Segment Consensus operator UI

Scope: `src/main/resources/operator-ui.css` (shared tokens and components), `shared-header.css` and `shared-header.html` (the header bar), `aeron-template.html`, `dashboard-template.html`, `api-browser-template.html`. Out of scope: `explorer-template.html` (CRX/OC, a CRXDE Lite homage) and `config-console-template.html` (Config, an Apache Felix Web Console homage). They keep their own looks; only the shared header bar sits on CRX/OC.

## Overview

**Creative North Star: "The Railway Timetable"**

The replication log is a railway line and the validators are trains on it. The pages read like a Swiss timetable: white paper, black ink bars over every table head and across the top, 1px rules, zebra rows, tabular figures, and one signal red. The world refuses the category's dark neon tile dashboard: no cards, glows, gradients, drop shadows or rounded corners anywhere in scope.

Every value on screen comes from a named API or Aeron counter, so the system is built for reading, not decoration. Density serves the builder; a plain-language lede under each section head and a caption under each drawing serve a demo audience. The Aeron page carries the three signature drawings (the log line, the graphical timetable, the network graph); Dashboard and API Browser speak the same table, strip and rule language without drawings.

Pages render offline: system Helvetica Neue and Menlo, all CSS and JS inline in one template per page (shared CSS is substituted in at `{{OPERATOR_UI_STYLES}}` and `{{SHARED_HEADER_STYLES}}`), icons as inline SVG paths, nothing from a web font or CDN.

**Key Characteristics:**
- White ground, ink bars, square corners, 1px rules, zebra rows.
- One signal red, held to the brand mark, the active header tab, the current term and a signal at stop.
- Member liveries, fixed per member id, reused in every drawing and swatch.
- Helvetica Neue with tabular figures for prose and numbers; Menlo only for endpoints, channels, paths, counter labels and axis figures.
- Live and read-only: every section opens with a heavy rule, a title and a plain-language lede.

## Colors

A monochrome timetable with one signal red, a green and amber lamp pair, and five member liveries.

### Primary
- **Ink** (#141414): text, header bar, table-head bars, 3px section rules, selected tabs, pressed buttons, the log line's track.
- **Signal Red** (#d8232a): the brand-mark tile, the 4px underline on the active header tab, the current term's zone on the log line.

### Neutral
- **Paper** (#ffffff): ground of every page and chart.
- **Zebra** (#f4f4f4): even table rows, button and tab hover, trace and base-origin backgrounds.
- **Rule** (#d6d6d6): 1px row rules, ruled-strip dividers, unselected member and filter borders.
- **Muted** (#555555): ledes, explanations, axis labels, inactive tabs. **Faint** (#6b6b6b): counts, keyboard hints, JSON null.
- **Ink Hover** (#333333): hover on ink-filled buttons. **Lamp Grey** (#9a9a9a): unknown-posture lamp, idle status dot, scrollbar thumb.
- Chart greys (SVG only): alternate term zones #e6e6e6 / #d2d2d2, dotted time grid #b5b5b5 (dash 1 4), "no reading" band #eeeeee.

### State
- **Go** (#1b8046): the commit signal when every member is at it, the healthy posture lamp, "All clear".
- **Amber** (#e8a33d), **Amber Ink** (#7a4a00) on **Amber Wash** (#fdf1dd): degraded (commit signal with a member behind or missing, unreachable member rows, degraded watch rows, stale reading, warn posture).
- **Critical** (#b3141b) on **Critical Wash** (#fbe9ea): critical rows, invalid terms, error states; always red text plus an icon, never colour alone.
- **Notice Wash** (#eef3fa): informational watch rows.

### Member liveries
- **Member Blue** (#1f5fae), **Member Ink** (#141414), **Member Violet** (#6b4fa3), **Member Teal** (#0f7a6e), **Member Umber** (#9a5b13), as `--m0`…`--m4`, indexed by `memberId mod 5`. They colour trains, timetable traces, network tracks, departures and the numbered swatches (`.sw`). The API Browser reuses them for HTTP methods (POST blue, PUT violet) and JSON syntax (key blue, string teal, number violet, boolean umber).

### Named Rules
**The One Signal Rule.** Signal red marks where you are and what is current: the brand mark, the active header tab, the current term. Its only other use is a signal at stop: the no-quorum posture lamp, a failed response's status dot, the DELETE method (badge and selected method) and the MAINNET payment-mode badge. Hovers and focus rings are ink, never red. Danger in a reading is Critical (#b3141b), a different red that always travels with an icon and a wash.

**The Amber Means Degraded Rule.** Amber appears only when something is behind, missing, stale or warning; healthy is green, unknown is grey. Two cautions share it: the MOCK payment-mode badge (no real chain behind the writes) and a request in flight in the API Browser.

**The Livery Rule.** A member keeps one colour on every drawing and table on the page, so a demo audience can follow Node 1 from the line to the timetable to the network without a legend.

## Typography

**Sans:** "Helvetica Neue", Helvetica, Arial, sans-serif, everywhere, with `font-variant-numeric: tabular-nums` on the body so columns of positions align. **Mono:** Menlo, "SF Mono", Consolas, monospace, only for endpoints, channels, paths, counter labels, request and response bodies and chart axis figures. No web fonts.

### Hierarchy
- **Display** (700, 34px, 1.1, -0.01em; 28px under 720px): the page title (`Aeron`, the API Browser sidebar head).
- **Headline** (700, 28px, 1.2): the selected route in the API Browser.
- **Metric** (700, 22px; 18px under 720px): Dashboard consensus values; 18px posture label; 16px API Browser metric values.
- **Title** (700, 16px, -0.005em): section heads under the 3px rule, the brand name.
- **Body** (400, 14px, 1.45): prose and table cells; ledes capped at 62ch (about 80 Helvetica characters) and set with text-wrap: pretty. Buttons 600 13px; tabs 600 14px; nav links 500 14px; notes 13px.
- **Label** (700, 12px): table-head bars, metric keys, domain labels.
- **Badge** (700, 11px, 0.08em, uppercase): the payment-mode badge only.
- **Mono** (12.5px; 12px in traces; 11px on chart axes).

## Layout

- Page: max 1440px, centred, padding 24px 32px 56px (18px 16px 40px under 720px). The API Browser shell is a 380px sidebar plus fluid workspace with a 32px gap; the sidebar is sticky at 76px.
- Sections stack 28px apart; each opens with a 3px ink rule and 10px above its title. Inside tab panels the first head drops the rule.
- `.cols`: two equal columns, 32px gap (Aeron network beside Members and Watch).
- Header: sticky, 52px, ink.
- **1100px:** `.cols` and the API Browser shell go to one column; the sidebar unsticks and its catalog caps at 60vh.
- **720px:** the header becomes a two-row grid (brand and badge, then a horizontally scrolling nav) and stops sticking; page padding shrinks; explanation columns fold inline under their key; Dashboard metrics go to 2 columns, API Browser metrics to 2; the base origin hides in the request builder.
- Page-local steps: Dashboard metrics 7 → 4 columns at 1000px; header nav padding 16 → 11px at 920px.
- Wide tables sit in `.scroll-x` and scroll inside their column, never the page.

## Elevation & Depth

Flat. No drop shadows in scope; hierarchy comes from ink bars, rule weight (1px row rule, 1.5px control border, 2px station and frame strokes, 3px section and tab-strip rule) and the zebra/paper alternation. The only `box-shadow` values are inset rules: the active header tab (`inset 0 -4px #d8232a`) and the selected table row (`inset 0 -2px #141414`).

## Shapes

Square corners throughout (0 radius). Controls carry a 1.5px ink border; member chips and filters a 1.5px rule border. Swatches, trains, stations, the brand mark, status dots and departures are squares. The only circles are drawn ones: the commit signal lamp, the genesis and election stations on the log line, and the severity icons.

## Components

### Header bar
Ink bar, 52px, sticky. Brand: a 26px signal-red square holding the stacked-layers mark stroked white, then "Blockchain AEM" (700, 16px). Nav links #bdbdbd, white on hover; the active link is white with a 4px signal-red inset underline. Focus inside the bar is a 2px white outline at -6px. Right side: the payment-mode badge (MOCK amber with ink text, SEPOLIA member blue, MAINNET signal red) and sign-out. `shared-header.css` hardcodes its hex values because CRX/OC loads it without `operator-ui.css`.

### Ruled strip (`.facts`; also `.builder-notes`, `.response-meta`)
A wrapping row of metadata, each item opened by a 1px rule; a -13px margin plus `overflow: hidden` clips the rule that would start each wrapped line. Values 600 ink, labels muted. The stale item turns amber ink on amber wash.

### Timetable table (`.tt`)
Collapsed full-width table: ink head bar (700 12px white, 7px 10px), cells 8px 10px over a 1px rule, even rows zebra. `.r` right-aligns figures, `.key` is 600 nowrap, `.explain` muted (folds inline under the key at 720px in `.facts-table`). Selected rows get a 2px ink inset underline. Dashboard metrics and API Browser metric cells reuse the head-bar-over-value anatomy as a grid; the Dashboard drill-down list and the API Browser catalog reuse zebra rows over 1px rules.

### Severity row
`tr.sev-critical | sev-degraded | sev-notice` washes the whole row; the cell carries `.sev`, a 14px inline SVG icon (cross in circle, triangle, i in circle, tick in circle) plus words, coloured critical, amber ink or go.

### Buttons
`.btn`: 1.5px ink border, paper fill, 600 13px, 6px 12px; hover zebra; `aria-pressed="true"` and `.primary` fill ink with white text (primary hover #333333); disabled at 0.45 opacity. The API Browser Send button is an ink block closing the request builder; `.text-button` is an underlined text action.

### Segmented control (`.segmented`)
A row of `.btn` at 4px 10px and 12px text, each overlapping the previous by 1.5px so borders merge; the pressed segment is ink (Timetable window: 1, 5, 15 min).

### Tabs
A strip closed by a 3px ink rule. Tabs are 600 14px muted on paper, zebra on hover, ink-filled when selected, with a lighter count after the label. The panel opens 18px below. Aeron tabs are addressable by URL hash.

### Inputs
1.5px ink border, square, 14px sans (13px Menlo for paths and bodies). The API Browser request builder joins method select, base origin (zebra, Menlo), path and Send inside one bordered row.

### Signature: Replication log line (Aeron)
An SVG line drawn to scale in bytes: a 6px ink track; term zones above it (alternate greys, the current term signal red, labelled "Term n · leader Node n"); ticks and byte figures in Menlo below; open circle stations at genesis and each election. Each reachable member is a 26x24 train in its livery at its applied position; this validator's train is framed in white with a 2px ink border; trains that would overlap are pushed back 36px. The commit signal is a mast and lamp, green when every member is at it and amber otherwise, labelled "commit n". A caption states the reading in words ("all three members at the signal", "Node 2 is 1.2 KB behind"), and the SVG carries the same sentence as its accessible label.

### Signature: Timetable chart (Aeron)
A graphical timetable (Marey chart), 240px tall: log position across, time down with the newest reading at the top. Each member is a 2.5px trace in its livery (3.5px when selected; the others fade to 0.2); commit is a dashed ink trace; an election is a 1.5px ink rule across, labelled "election · term n"; a gap longer than three refresh intervals becomes a grey "no reading" band and breaks the traces. Dotted time grid with Menlo clock labels. Window 1, 5 or 15 min from the segmented control; the page keeps 15 min of history in memory only.

### Signature: Network graph with departures (Aeron)
Stations (118x52, 2px ink frame; the leader filled ink; this validator framed again) sit on a triangle for three members and on a circle otherwise. Tracks take the sender's livery: log stream 100 at 4px, consensus 108 at 1.75px, ingress 101 dashed (6 4). Departures are livery squares (6px on the log, 4px otherwise) that cross a track every 2.4s; their count follows the measured byte rate, `ceil(log2(1 + rate / 128))` capped at 10, so each extra departure means double the bytes. Selecting a member or link dims the rest to 0.18. A links table below repeats every track with sent, received, in flight and rate.

### States
- **Loading:** muted "Reading…" rows in each table; "Reading Aeron counters…" in the strip and panel.
- **Filling:** the timetable explains it draws from the second reading; rates appear after the third.
- **Stale:** a reading older than three refresh intervals turns the "Read n s ago" strip item amber with "· stale".
- **Degraded:** amber rows and lamp; a server-flagged degraded reading shows "Showing the last good reading: …".
- **Unreachable:** member rows go amber, stations read "· no answer", the train leaves the line, and the caption and network note say "Node n did not answer".
- **Error:** `.state.error`, a 1.5px critical border on critical wash with ink text; when a refresh fails over an earlier reading it names the reading still shown.
- **Empty:** one muted sentence that says why ("No snapshots taken yet: a restart replays the whole log.").
- **Dashboard posture:** one bordered notice with a lamp, `posture-ok | warn | bad | unknown`, rendered by the server.

### Motion
Colour and background transitions are 150ms ease-out; departures move on `requestAnimationFrame`. Under `prefers-reduced-motion: reduce` every transition is removed and departures hold their evenly spaced positions, so the rate still reads from their count; Pause freezes them the same way. Polling runs every 2s and stops while the tab is hidden.

## Do's and Don'ts

### Do:
- **Do** open every section with the 3px ink rule, a 16px title and a plain-language lede.
- **Do** use the ink head bar (#141414, 12px 700 white) and zebra rows (#f4f4f4) for every table of readings.
- **Do** colour members only by `memberId mod 5` through the five liveries, the same in every drawing.
- **Do** pair every critical or degraded colour with an icon and words, and every drawing with a caption sentence.
- **Do** keep all assets inline and the fonts on the Helvetica Neue and Menlo system stacks.
- **Do** honour `prefers-reduced-motion` by holding moving elements still while keeping their information.

### Don't:
- **Don't** use rounded corners, drop shadows, gradients, glows, cards or a dark ground.
- **Don't** spend signal red (#d8232a) beyond the brand mark, the active header tab, the current term and a signal at stop (no quorum, a failed response, DELETE, MAINNET); never on hover or focus.
- **Don't** use amber (#e8a33d) for anything that is not degraded, except the MOCK badge and a request in flight.
- **Don't** set prose in Menlo; mono is for endpoints, channels, paths, counters and axis figures.
- **Don't** load web fonts, CDN scripts or remote images.
- **Don't** restyle the CRX/OC or Config bodies from this system.
