---
status: accepted
---

# ADR-0004: Client-owned document versions, with edits the client may reject

## Context

Up to OCT 0.3.x this plugin reported edits with `awareness/updateDocument` and
received them the same way: offsets with no notion of which buffer state they
addressed. Nothing in the protocol could tell a remote edit that raced local
typing from one that did not, so the plugin guarded the gap with heuristics —
the seed-confirmation gate of [ADR-0002](0002-seed-confirmation-gate-with-timeout-fallback.md),
an `isSeedEcho` check for a seed arriving as an insert-at-0 of the whole
buffer, and an offset clamp that silently truncated an edit that no longer fit.
Each of those is a guess about what the other side meant.

`service-process-v0.4.0` replaces those messages with a versioned protocol
(`document/open`, `document/didChange`, `document/didChangeSelection`,
`document/close` outbound; `document/applyEdit` and `document/getBuffer`
inbound). The client owns a version counter per document, every reported
change moves it by exactly one, and an inbound edit names the `baseVersion`
it was computed against. The service process keeps a mirror of the client's
buffer and recovers via `document/getBuffer` when it loses track. The spec
lives upstream in that project's service-process `Readme.md` ("Document
synchronization") and `src/messages.ts`, not here.

That changes what the plugin has to be right about: not "did the seed land
yet", but "does this edit still fit the buffer I hold".

## Options considered

1. **Keep a single version counter per editor**, owned by `TrackedEditor`.
   Natural fit for today's one-editor-per-path tracking, but wrong the moment
   a split view puts two editors on one `IDocument`: the two would each count
   their own version of the same buffer.
2. **Own the version per document**, in a class that holds the `IDocument` and
   nothing from the workbench, with a registry keyed by protocol path.
3. **Keep clamping out-of-range edits**, now with a version attached — i.e.
   treat `baseVersion` as advisory and apply whatever still fits.

## Decision

Option 2. `VersionedDocument` owns the counter for one document and depends
only on `org.eclipse.jface.text.IDocument` plus a `DocumentSender` interface —
never on the workbench or `EditorManager`. `DocumentRegistry` owns the
globally monotonic `openId` counter and maps protocol path to document.

Within that, four rules carry the weight:

- **Reject rather than clamp** (against option 3). An `applyEdit` whose
  `baseVersion` is stale, whose `openId` belongs to an earlier opening, or
  whose changes do not fit the buffer leaves the buffer byte-identical and
  answers `outdated`/`notOpen`. The service process then recovers with
  `document/getBuffer`, which is a defined protocol path; a clamped edit is
  silent corruption that no later message can detect.
- **Exactly one version bump per buffer change.** A user edit bumps it in
  `documentChanged`; a whole applied `applyEdit` batch bumps it once, reported
  as exactly one `document/didChange` at `baseVersion + 1`, sent *before* the
  `applied` answer. An `applying` flag keeps the document listener silent
  while the batch is applied, so the batch is reported from the request's own
  changes rather than from N listener callbacks.
- **Inbound requests are answered on the thread that mutates the buffer**, by
  hopping from the lsp4j reader thread through `UIThread.asyncExec` and
  completing the future there — never `syncExec` (deadlocks on the reader
  thread) and never `supplyAsync` (the common pool gives no ordering
  guarantee and is not the UI thread). This extends
  [ADR-0003](0003-ui-thread-dispatch.md); the precedent for settling a reply
  outside the dispatch is `OCTMessageHandler.joinSessionRequest`.
- **EOL is declared once at `document/open`** and buffers are never normalized
  on the way out, because the offsets both sides exchange are UTF-16 units of
  the client's own buffer.

`reopen()` takes a fresh `openId` but deliberately does **not** reset the
version, so a `didChange` still in flight cannot collide with the new opening.

## Consequences

- ADR-0002 is superseded: there is nothing left to gate. An edit typed into a
  just-opened file is reported at the next version and resolved by version
  check, so it is neither queued nor corrupted. `isSeedEcho`, the offset clamp
  and `DocumentSyncListener`'s pending queue are gone with it.
- `VersionedDocument`/`DocumentRegistry` being workbench-free is load-bearing,
  not incidental: it is what lets `org.eclipse.oct.tests` verify the
  conformance rules above headlessly, against the real production classes
  rather than a test double.
- The classes are **not** internally thread-safe, by design. Every caller must
  be on the one thread that mutates the buffer — the UI thread in production.
  That invariant is documented rather than locked for, which means a future
  caller that hops differently reintroduces a race no test will catch.
- A `document/getBuffer` arriving in a test or a session is a signal, not
  noise: the service process only sends it to recover a client it can no
  longer follow, so the integration suite asserts it never arrives.
- A service process older than `service-process-v0.4.0` does not know these
  messages and answers `document/open` with "missing target"; the client then
  detaches that document and stops reporting. This is the expected failure
  mode for a stale locally-built binary, and it is why the CI pin and the
  bundled executable have to move together.
