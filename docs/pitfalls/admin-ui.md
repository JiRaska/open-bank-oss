# admin-ui: full write-ups

The root `CLAUDE.md` carries the short rule for each entry; this file carries the evidence, verbatim.
References such as "the next bullet" mean the root `CLAUDE.md`.

## UI-02

- **A bare `@` in an unquoted mermaid node label is a syntax error, and the error points at the
  wrong text.** Mermaid 11 lexes `@` as the node-metadata shorthand (`id@{...}`), so
  `outbox[Outbox<br/>Dispatcher<br/>@Scheduled every 5s]` fails to parse — while the caret in the
  message lands on unrelated earlier text on the same line (`Hibernate Reactive / Panache`, which
  is valid), sending you after the wrong token. Quote the label. Sibling: a literal `;` in a
  `sequenceDiagram` message or `Note` is a statement separator — write `#59;`. Both render as a red
  "Mermaid render failed" box in the Service Docs page, which nothing in CI loads: 40 of 248 blocks
  across 21 services were broken that way, found only when someone opened one. Now enforced by the
  `mermaid-parses` gate, which parses every block with admin-ui's own mermaid. **Mermaid 12.3
  accepts a bare `@` inside a bracketed label**, so the trap is version-bound. Keep quoting labels,
  but never use the bare-`@` form as a negative fixture: bumping the renderer made two such fixtures
  vacuous at once and turned `main` red on `mermaid-parses` UNFALSIFIED (#15330). Hold self-tests to
  forms the installed parser still rejects (`a@{ shape: nope }`, a literal `;`), and when you bump
  mermaid, run every mermaid self-test, not only the one that failed.
