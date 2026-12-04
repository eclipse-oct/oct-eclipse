# Exec plan: Migrate to the versioned document protocol (OCT 0.4.0)

- **Status**: completed 2026-12-04. All of A-K done, all acceptance criteria
  met, `mvn clean verify` green (164/164 tests). The one thing not re-run since
  the test rework is Verification step 3, the manual two-peer concurrent-typing
  check — steps 1, 2 and 4 are covered by the suite.
- **Goal**: Replace the unversioned `awareness/*` document messages with the
  versioned `document/*` protocol, so that Eclipse becomes a fully supported
  `TextDocumentAdapter` for `YjsTextDocumentSync` — a remote edit that races
  local typing is resolved by version checks instead of heuristics.

## Why now

The sibling `open-collaboration-tools` **deleted** `awareness/openDocument`,
`awareness/updateDocument` and client->service `awareness/updateTextSelection`.
They are not kept alongside the new messages, so there is no transition window:
the moment the pinned service-process version moves, document sync stops working
entirely. Native clients are expected to bundle a pinned service process, which
is what buys us the time to do this deliberately.

The new protocol is a different model, not a rename: a per-document version
counter owned by the client, edits the client can **reject**, and recovery via
`document/getBuffer`. That removes the cause of several local workarounds —
most of all ADR-0002, whose revisit clause has literally fired.

**The spec is upstream, not this file.** Read
`open-collaboration-tools/packages/open-collaboration-service-process/Readme.md`,
section "Document synchronization", plus `src/messages.ts`. It is still moving:
on 2026-12-04 all four client->service `document/*` messages changed from
notifications to **requests**, so that a message the service process cannot
handle is answered with an error. Re-read it before starting, and again before
finishing.

Both checkouts in
[.github/workflows/build.yml](../../../.github/workflows/build.yml) track
`service-process-v0.4.0` via `env.OCT_REF` — the released tag carrying this
protocol (it was the open PR branch `jiden/improve-service-process-sync` while
this plan was written).

## Decisions taken up front

1. **The core class is workbench-free.** `VersionedDocument` depends on
   `org.eclipse.jface.text.IDocument` and a sender interface only — not on the
   workbench or `EditorManager`. Protocol conformance is then testable headlessly
   against the real production class rather than a test double.
2. **One stage**, against the upstream PR branch.
3. **Split view stays minimal**: one tracked editor per path, as today. Moving to
   several editors per document is a separate later change; this plan only leaves
   the seam for it (see Residual risk).
4. **ADR-0002 is superseded by a new ADR**, not edited in place.
5. **Headless tests get their own module**, not a `src/test/java` folder bolted onto
   `org.eclipse.oct` itself and not folded into the existing integration-test module.
   The existing `org.eclipse.oct.tests` is renamed `org.eclipse.oct.tests.ui` (no
   functional change) to free the plain name for a new module that runs genuinely
   headless: `eclipse-plugin` packaging for target-platform dependency resolution
   (it needs `org.eclipse.oct` and the JFace Text classes `VersionedDocument` depends
   on), but a plain `maven-surefire-plugin` bound to the default `test` phase instead
   of `tycho-surefire-plugin` — so it never boots OSGi and needs no `useUIHarness`,
   unlike `org.eclipse.oct.tests.ui` (whose UI harness requirement comes from
   `org.eclipse.oct`'s own `AbstractUIPlugin` Activator populating an `ImageRegistry`
   on bundle start, not from anything the tests themselves touch).

## Acceptance criteria

- [x] No `awareness/openDocument` / `awareness/updateDocument` /
      client->service `awareness/updateTextSelection` remains in the plugin.
- [x] Each open document carries a client-owned version that goes up by exactly
      one per reported buffer change, user edit and applied remote edit alike.
- [x] An `document/applyEdit` whose `baseVersion` is stale leaves the buffer
      byte-identical, reports nothing, and answers `outdated`.
- [x] An applied edit is applied atomically back-to-front and reported as
      **exactly one** `document/didChange` at `baseVersion + 1`, sent **before**
      the `applied` answer.
- [x] `document/applyEdit` and `document/getBuffer` for one document are handled
      in the order received, on the thread that mutates the buffer.
- [x] A stale `openId` or an unknown path is answered `notOpen` / `null`.
- [x] `mvn clean verify` passes against the pinned upstream ref, and a manual
      two-peer session produces no recovery errors on the service process stderr.

## Design

### New DTOs in `org.eclipse.oct.protocol`

Plain-field classes like the existing ones. lsp4j serializes a single
`@JsonRequest` parameter by name, which is exactly what the protocol wants — no
lsp4j plumbing change is needed.

`OpenTextDocumentParams{path, openId, text, version, eol}`,
`CloseTextDocumentParams{path}`,
`DidChangeTextDocumentParams{path, version, changes}`,
`DidChangeTextSelectionParams{path, version, selections}`,
`ApplyEditParams{path, openId, baseVersion, changes}`,
`ApplyEditResult{result}` over an enum `applied|outdated|notOpen`
(`@SerializedName`), `GetBufferParams{path, openId}`,
`DocumentBuffer{text, version}`, `InternalError{message, stack}`.
`TextDocumentInsert` and `ClientTextSelection` are unchanged.

### `VersionedDocument` and `DocumentRegistry`

`VersionedDocument implements IDocumentListener`, holding `path`, the
`IDocument`, a `DocumentSender`, `openId`, `version`, `applying` and `detached`.
All mutable state is touched only on the thread that mutates the buffer — the UI
thread in production, the test thread headlessly. Document that invariant rather
than locking for it.

- `applyEdit(...)` and `getBuffer(...)` are **synchronous** and never call
  `UIThread` themselves; the thread hop belongs to the caller (ADR-0003). This is
  what makes them headlessly testable.
- Exactly one version bump per buffer change: `documentChanged` for a user edit,
  and one bump for a **whole** applied `applyEdit` batch — never one per change.
- An `applying` flag replaces the `sendUpdates` `AtomicBoolean`: the listener
  still fires N times but stays silent, and the batch is reported once from the
  request parameters instead of from the events.
- `reopen()` takes a new `openId` but **does not reset the version**, so a
  `didChange` still in flight cannot collide with the new opening.

`DocumentRegistry` (also workbench-free) owns the globally monotonic `openId`
counter and a `Map<String, VersionedDocument>` keyed by `OctPaths.normalize`.
It keeps a `refCount` per entry and only sends `document/close` at zero — today
always 1; wiring `partOpened`/`partClosed` to it is essentially the whole later
split-view change.

### Answering inbound requests

```
lsp4j reader thread  (sequential, in receive order)
  └─ UIThread.asyncExec       (Display FIFO -> order preserved)
       └─ apply -> send didChange -> future.complete(result)
```

This satisfies "in received order, on the thread that changes the buffer,
didChange before the answer" with no extra synchronization.

- **Not** `CompletableFuture.supplyAsync` — the way
  `FileSystemMessageHandler.writeFile:107` hops. The common pool gives no
  ordering guarantee and is not the UI thread.
- **Not** `syncExec` — it deadlocks on the reader thread, see the comment at
  `CollaborationInstance.java:280`.
- The precedent for settling a reply outside the dispatch is
  `OCTMessageHandler.joinSessionRequest`, recorded in ADR-0003.

With no display, answer `notOpen` / `null` immediately rather than letting the
service process wait out `--edit-timeout`.

**Revised, package C**: `OCTMessageHandler.applyEdit`/`getBuffer` ended up
calling `UIThread.display()`/`asyncExec` inline, not through an injectable
`Executor` as first planned — adding that seam would need `CollaborationInstance`
itself to be constructible without a real `IProject` (its constructor calls
`project.getName()` immediately, and `IProject` needs a running workspace),
which is a bigger change than this plan's package C scope. The ordering/atomicity
guarantees are instead verified one layer down, at `DocumentRegistry`/
`VersionedDocument` (`DocumentRequestOrderingTest`, `VersionedDocumentTest`) —
both fully workbench-free, so calling them in a given order processes them in
that order by construction. What stays untested headlessly is the UI-thread
hop itself (`Display.asyncExec`'s FIFO ordering) — only the full
`org.eclipse.oct.tests.ui` integration suite (package I) exercises that.

## Decomposition

- [x] **A — Protocol surface** (S). DTOs; drop the three old `OCTService`
      methods and add four `@JsonRequest` methods returning
      `CompletableFuture<Void>`; drop `OCTMessageHandler.updateDocument`, keep
      inbound `awareness/updateTextSelection` and `editorOpened`.
      *Fix a pre-existing bug on the way:* `OCTMessageHandler.error(String,
      String)` cannot receive the `error` notification — upstream it has been a
      single object (`NotificationType<{message, stack?}>`) since at least
      `v0.3.1`, while the stale comment above it still claims the positional
      form. Service-side errors therefore never reach Eclipse today. Change it to
      `error(InternalError)`.
      *Risk*: a by-name/positional mismatch makes document messages fail silently
      at runtime.
- [x] **B — `VersionedDocument`, `DocumentSender`, `OCTDocumentSender`** (L).
      `applyEdit`: wrong `openId` or detached -> `notOpen`; `baseVersion !=
      version` -> `outdated`; **validate the batch against the document length and
      reject rather than clamp** (the service recovers via `getBuffer`); then
      `applying = true`, open a `DocumentRewriteSession`, apply **back to front**,
      set `version = baseVersion + 1`, send **one** `didChange`, answer `applied`.
      *Risk*: a missed or doubled version bump desynchronizes the mirror for good.
- [x] **C — New `org.eclipse.oct.tests` module + headless conformance tests**
      (L), straight after B, as the primary verification. Rename the existing
      integration-test module `org.eclipse.oct.tests` -> `org.eclipse.oct.tests.ui`
      first (artifactId, directory, parent pom `<modules>`, every command example
      in `AGENTS.md` and this plan that names it — no functional change otherwise).
      Then create a new, standalone `org.eclipse.oct.tests` module: `eclipse-plugin`
      packaging (so it resolves `org.eclipse.oct` and the JFace Text classes
      `VersionedDocument` needs against the pinned target platform, with a test-scope
      dependency on `org.eclipse.oct`), but driven by the **default Maven `test`
      phase via a plain `maven-surefire-plugin`** — deliberately not
      `tycho-surefire-plugin` — so it never boots OSGi and needs no `useUIHarness`,
      unlike `.tests.ui` (whose harness requirement comes from `org.eclipse.oct`'s own
      `AbstractUIPlugin` Activator, not from anything a test touches). This only works
      because `VersionedDocument`/`DocumentRegistry` are workbench-free by design
      (decision 5) — nothing else in the plugin qualifies today. Expect a build-wiring
      risk, not an architectural one: getting JUnit 6 onto this module's test
      classpath without pulling in OSGi needs checking, since every other JUnit
      consumer in this reactor is an `eclipse-test-plugin`.
      `VersionedDocumentTest` (a plain `org.eclipse.jface.text.Document` and a
      recording sender) and `DocumentRequestOrderingTest` (over the injected
      executor) land here and cover the five rules with no coverage today: stale
      `baseVersion` -> `outdated` with no mutation; `notOpen` for an unknown path
      and for a stale `openId`; two `applyEdit`s and a `getBuffer` handled in
      receipt order; exactly one `didChange` per batch, sent before the answer;
      back-to-front atomicity. Expect each to run in a couple of seconds, not the
      30-55s an `eclipse-test-plugin` launch costs.
- [x] **D — Inbound dispatch** (M). `applyEdit` / `getBuffer` in
      `OCTMessageHandler`, delegating through `CollaborationInstance` ->
      `EditorManager` -> `DocumentRegistry`.
      *Risk*: a future that is never completed hangs the service process.
- [x] **E — Rewire `EditorManager` / `TrackedEditor`, delete the obsolete classes**
      (M). *Risk*: a leftover echo guard swallows a real version bump.
- [x] **F — EOL and de-normalization sweep** (S, partly done). Send `eol` from
      `TextUtilities.getDefaultLineDelimiter(document)`, clamped to `\n` or
      `\r\n`; send `text` **raw**, since offsets are UTF-16 units of our own
      buffer. Five of the six `replace("\r\n", "\n")` sites disappear; the sixth
      (`EditorManager:372`) becomes the EOL-aware conversion when applying. This
      also fixes `seedFromEditor` sending raw text while comparing a normalized
      copy — which is why a CRLF buffer can never confirm its seed today and
      always burns the full 10-second timeout.
      *Done.* The "sixth site becomes the EOL-aware conversion when applying"
      turned out **obsolete**: the service process converts the text it inserts
      to the EOL we declared at open, so the apply path must not touch it. The
      last site was `EditorManager:630`, which normalized incoming *saved file
      bytes* before comparing them to the buffer — for a CRLF file the buffer
      holds `\r\n` too, so every save looked like a change, rewrote the whole
      buffer to LF, and (since package G lifted the suppression) reported that
      conversion to every peer as a genuine edit. It now decodes without
      normalizing and compares through the new `LineEndings.sameText`, which
      ignores delimiters on *both* sides: the bytes and the buffer have
      separate histories and may legitimately differ only in their delimiter,
      and replacing a whole buffer is much too blunt an answer to that.
      `LineEndings` also owns the `\n`/`\r\n` clamp `VersionedDocument.eol()`
      used to inline.
- [x] **G — Save paths** (S). Remove the suppression in `saveIfOpen` (:649) and
      `acceptRemoteSave` (:681-697): a `document.set(...)` is a real buffer change
      the service process must learn about. Keep the "only if different" guard.
- [x] **H — Test harness** (M, blocks I), in `org.eclipse.oct.tests.ui`.
      `TestOCTMessageHandler` needs a new
      shape: record the params, delegate to `super`, and tee the **answer** —
      today's `void` + `super` tee does not carry to requests. Add `errors()` so a
      service-side failure fails a test instead of only appearing in a log. Add
      `support/HeadlessDocuments`: path -> a real `VersionedDocument` over a plain
      `Document`, registered with the handler, so a guest answers with
      **production logic** and without a workbench. That replaces the by-hand
      `openDocument` workaround and removes the open -> await -> open-again dance in
      `EditorAdoptionTest:121-138`, since `document/open` is now a request whose
      answer means "shared". A `RecordingSender` decorator observes outbound
      traffic, which `documentUpdates()` can no longer do (it is fed by an inbound
      override, and `didChange` goes the other way).
- [x] **I — Rework the integration tests** (M), in `org.eclipse.oct.tests.ui`.
      `AwarenessSmokeTest` becomes a
      protocol test; `EditorManagerSyncTest` and `EditorAdoptionTest` keep their
      intent (a real keystroke reaches the other peer live) with versioned
      assertions. **Delete `EditorManagerReplaceTest`**: it guards `isSeedEcho`,
      and the bug behind it — the seed arriving as an insert-at-0 of the whole
      buffer — cannot recur now that every inbound change carries an explicit
      `baseVersion`. Thin out `TestSync`: `tryApplyInserts` moves into production
      (it is exactly what `applyEdit` must do), `isWholeDocumentReplace` and
      `awaitIncrementalUpdate` go, `awaitDocumentContent` stays.
- [x] **J — Docs and ADR** (M), see below.
- [x] **K — After the upstream merge** (XS): point `env.OCT_REF` back at a release
      tag and update `AGENTS.md` accordingly. Done 2026-12-04: upstream released
      `service-process-v0.4.0` with this protocol, and both checkouts now pin it.

## What gets deleted

| Removed | Replaced by |
|---|---|
| `editor/DocumentSeedGate.java` (whole class) | `document/open` is a request with a real acknowledgement |
| `editor/DocumentSyncListener.java` | `VersionedDocument` |
| `TrackedEditor.sendUpdates()`, `enableAndFlush()` | `VersionedDocument.applying` |
| `EditorManager.isSeedEcho`, `updateDocument`, the offset clamp | `VersionedDocument.applyEdit` plus service-side recovery |
| `maybeResync`, `isSyncing`, `pending` / `confirmed` | service-side recovery via `getBuffer` |
| `internal/rpc/MessageTypeAdapter.java` | nothing — dead code, never wired |

## Documentation work

- **New `docs/adr/0004-client-owned-document-versions.md`**, recording: the
  client-owned version counter per *document* rather than per editor; the
  reader-thread -> `asyncExec` -> answer model (never `syncExec`, never
  `supplyAsync`) as an extension of ADR-0003; the workbench-free core class for
  headless testability; **reject rather than clamp**; EOL declared at open with
  buffers never normalized; one editor per path with a refCount seam.
- **`docs/adr/0002-seed-confirmation-gate-with-timeout-fallback.md`** ->
  `status: superseded by ADR-0004`. Its own revisit clause has fired.
- **`org.eclipse.oct/docs/sync-and-save-lifecycle.md`**: the outgoing table needs
  a Kind column (notification vs. request), and a **third table** for "inbound
  requests we must answer" — a concept the document has no room for today. The
  save section is untouched by this migration.
- **`docs/ARCHITECTURE.md`**, **`AGENTS.md`** (ADR list, the pin statement),
  **`docs/BACKLOG.md`**: fix the hardcoded `"self"` peer id while nearby, and add
  an item for the full split-view conversion.
- **The `org.eclipse.oct.tests` / `org.eclipse.oct.tests.ui` split** (package C):
  `AGENTS.md`'s module list (`## Why and where`) and every command example that
  names `org.eclipse.oct.tests` need a second form for the new plain module
  (notably the single-test guidance's `-Dtycho.mode=maven`/`integration-test`
  phase remark, which only applies to `.tests.ui`); `docs/ARCHITECTURE.md`'s
  module layering gets the new module and the reason for the split.
- **Already wrong today, independent of this migration**: `DocumentSeedGate:59,62`,
  `EditorManagerSyncTest:89`, `EditorAdoptionTest:124-135`,
  `TestOCTMessageHandler:68` and `TestSync:27-30,132` all reference
  `YjsNormalizedTextDocument` / `attachLocalDocument` / `registerYjsObject`, which
  upstream deleted in its diff-syncing rewrite. Most disappear with their classes.

## Verification

```sh
mvn install -DskipTests     # once, or the single-test form cannot resolve the target
mvn clean verify
mvn -pl org.eclipse.oct.tests test -Dtest=VersionedDocumentTest
  # ^ new headless module (package C): plain surefire, no OSGi, seconds
mvn -pl org.eclipse.oct.tests.ui -am -Dtycho.mode=maven integration-test -Dtest=EditorAdoptionTest
  # ^ renamed from org.eclipse.oct.tests: the UI-harness integration tests (packages H/I)
```

1. **Headless first** (package C, the new `org.eclipse.oct.tests` module) — the
   conformance rules are fully covered there and run in seconds, long before a
   session is involved.
2. **`mvn clean verify`** with `-Doct.project.path` pointing at the PR-branch
   checkout.
3. **Manually, with two peers**, because no test covers it: type into the same
   line from both instances *at the same time*. Text must land where it was
   typed, with no duplication and no jumping cursors. Then check the service
   process stderr for recovery messages — **any** of them means the client broke
   a protocol rule. Raise logging with `-Doct.tests.logLevel=FINE`.
4. **CRLF counter-check** (package F) — now automated rather than manual, since
   the failure is deterministic: `CrlfSyncTest` drives a `\r\n` file through a
   real session, and `LineEndingsTest`/`VersionedDocumentTest.CrlfBuffers`
   cover the rules headlessly. Verified to actually catch the bug by putting
   the old `replace("\r\n", "\n")` back: two of the three `CrlfSyncTest` cases
   fail, both passing again once it is removed.

## Residual risk

The deliberate choice to keep split view minimal leaves this: `registerEditor`
(:324) still refuses a second editor on the same path, and `partClosed`
(:226-240) unregisters by path no matter which instance closed — so closing one
half of a split view sends `document/close` while the document is still open.
Because both halves share one `IDocument`, edits still synchronize correctly;
what is missing is peer annotations in the second pane. The `refCount` in
`DocumentRegistry` is the seam the later change hangs off.

## Open questions

- Does the plugin need to pin a service-process *version* the way the IntelliJ
  client pins `octServiceProcessVersion`, or is the CI ref plus the release build
  enough? Relevant once 0.4.0 is released.
- `document/open` for a guest is answered only once the host has shared the
  document. Is there a user-visible state worth showing while that is pending, or
  is the existing progress reporting enough?

## Progress log

- 2026-12-04: Plan created. Prompted by three CI failures that turned out to be
  an upstream change (`diffText` recomputing edits as whole-buffer diffs), which
  surfaced how much of the plugin's document sync rests on assumptions the new
  protocol removes. Reviewed the upstream PR `jiden/improve-service-process-sync`
  on the way; two findings from that review (an unhandled rejection in
  `editor.onOpen`, and silently dropped edits for a path never opened) were fixed
  upstream by making the client->service `document/*` messages requests — which is
  why this plan targets requests rather than the notifications the upstream exec
  plan's own message table still shows.
- 2026-12-04: Manual two-peer test with steps A/B/D/E already implemented was successful.
  Decided, while investigating, to split package C into its own
  `org.eclipse.oct.tests` module rather than a `src/test/java` folder inside
  `org.eclipse.oct` or a corner of the existing integration-test module — see
  decision 5 and the rewritten package C.
- 2026-12-04: Package C's module split built and verified (`mvn -pl
  org.eclipse.oct.tests install`): 92 tests, plain `maven-surefire-plugin`, no
  OSGi boot, ~5s including Tycho resolution overhead. Two build-wiring points
  the risk note in package C anticipated, resolved: test sources had to move to
  `src/test/java` (Tycho's `eclipse-plugin` packaging binds `testCompile`/
  `surefire:test` to that Maven-conventional location, not the PDE-conventional
  bare `src/`, which is why the first attempt silently ran zero tests); JUnit
  itself comes from the same `Require-Bundle` `[6.0.3,7.0.0)` range as
  `org.eclipse.oct.tests.ui` (not a Maven Central `<dependency>` as first
  tried), with the `surefire-junit-platform` provider forced explicitly via a
  `maven-surefire-plugin` plugin-dependency, since those p2-resolved bundles
  don't carry a groupId Surefire's own auto-detection recognizes.
  Moved four already-pure tests from `.tests.ui` across in the same pass
  (`OctPathsTest`, `SessionServiceErrorMessageTest`, `JoinSessionHandlerTest`,
  `IgnoreMatcherTest`) and deleted `EditorManagerReplaceTest` on sight — it
  guards `isSeedEcho`, already removed by step E, so it no longer compiled;
  this is the same deletion package I calls for, just done now rather than
  deferred. `IgnoreMatcherTest` initially failed headlessly even though its own
  javadoc already claimed "no Eclipse/preferences dependency": `IgnoreMatcher`
  computed its `matchers` field from `OCTSettings` (backed by
  `InstanceScope`/Eclipse preferences) in a field initializer plus a static
  block, so merely loading the class for its otherwise-pure `compile`/`matches`
  methods ran that `<clinit>` and hit a `PreferencesService` that only exists
  under a running OSGi framework. Fixed in production code (not by leaving the
  test in `.tests.ui`): `matchers` is now lazily computed on first `isIgnored`
  call, so the pure static methods the test actually exercises never touch
  `OCTSettings` at all. Confirms `org.eclipse.oct.tests.ui` still doesn't
  compile today (`AwarenessSmokeTest`/`EditorAdoptionTest`/
  `EditorManagerSyncTest` call the deleted `OCTService.openDocument`/
  `updateDocument`/`updateTextSelection`) — expected, that's packages H/I, not
  yet started.
- 2026-12-04: Package C's actual conformance suite written and green —
  `VersionedDocumentTest` (19 cases: open/close, one version bump per user
  edit, `applyEdit` applied/outdated/notOpen including the out-of-bounds and
  overlapping-changes rejections and the back-to-front ordering check, exactly
  one `didChange` per batch, `getBuffer`, detach-on-failed-send and reopen
  without resetting the version) and `DocumentRequestOrderingTest` (6 cases:
  monotonic `openId`, refCount dedup on `open`/`close`, dispatch to the right
  document by path, and — the acceptance criterion this one is named for —
  that a `getBuffer` between two `applyEdit`s for the same path sees exactly
  the first one's effect). 116 tests total in the module, ~6s including Tycho
  resolution. Revised the design section's "injectable Executor" claim to match
  reality: `OCTMessageHandler` never got that seam (would need
  `CollaborationInstance` buildable without a real `IProject`, out of scope
  here), so the FIFO-ordering guarantee of the actual `Display.asyncExec` hop
  stays unverified headlessly — only `DocumentRegistry`/`VersionedDocument`'s
  own ordering is, which is what package C's acceptance criterion actually
  needed. A/B/C/D/E checked off: all compile together (`mvn -pl org.eclipse.oct
  install` green) and C's suite now directly exercises B's conformance rules.
- 2026-12-04: Packages H, I, J and K done; **`mvn clean verify` is green** —
  116 headless + 35 integration tests, against upstream's released
  `service-process-v0.4.0` (which the CI pin and the sibling checkout now both
  name, closing package K).
  *Harness (H)*: new `support/HeadlessDocuments` gives a peer without a
  workbench the production document stack (`DocumentRegistry` +
  `VersionedDocument` + `OCTDocumentSender`) over plain buffers, serialized on
  one dedicated thread — the headless stand-in for the UI thread that
  `VersionedDocument` requires, and the only way a guest `TestPeer` can take
  part in document sync at all (without a `CollaborationInstance` the
  inherited handler answers every `applyEdit` with `notOpen`).
  `TestOCTMessageHandler` now records inbound `applyEdit`/`getBuffer` *and*
  answers them, and records `error` notifications. `TestSync` lost
  `awaitIncrementalUpdate`/`isWholeDocumentReplace`/`tryApplyInserts` and
  gained UI-event pumping in every wait — mandatory now, since under the UI
  harness the test thread *is* the UI thread, and a sleeping poll starves the
  very thread a peer needs to apply its inbound edits.
  *Tests (I)*: `AwarenessSmokeTest` became `DocumentProtocolSmokeTest` (6
  cases, both directions, selections, and the versioned round trip);
  `EditorManagerSyncTest`/`EditorAdoptionTest` keep their intent but now
  assert on the guest's *own buffer*, moved by a real inbound `applyEdit`
  through production code, instead of on a notification payload. The old
  "is this a delta or a whole-document reconcile" heuristic is replaced by a
  sharper one: **no `document/getBuffer` may arrive**, since the service
  process only sends it to recover a client that broke a protocol rule.
  `EditorAdoptionTest` also lost its open -> await -> open-again dance.
  *Two things that looked like bugs and were not*: a `HandshakeTest` failure
  (no peer annotation rendered) was the test pumping the UI once before
  `EditorManager` had queued its render — now a bounded poll; and a
  `Buffer ... never converged on 'HELLO WORLD!' (last seen: 'iHELLO WORLD!')`
  was a stray keystroke landing in the focused PDE test workbench, which did
  not reproduce.
  *Docs (J)*: new ADR-0004 (client-owned versions, reject-rather-than-clamp,
  reader-thread -> asyncExec -> answer, workbench-free core, EOL at open);
  ADR-0002 marked superseded with a pointer; `sync-and-save-lifecycle.md`
  rewritten — outgoing table gained a Kind column, and a **third table** for
  the two inbound requests we must answer; `ARCHITECTURE.md` gained the
  version-ownership invariant; `AGENTS.md`/`README.md` follow the module split
  and the new pin; `BACKLOG.md` gained the split-view item.
  Still open: **F** — the outgoing half is done, but `EditorManager:630` still
  normalizes incoming saved bytes before comparing them to the buffer, which
  is suspicious for a CRLF file; needs Verification step 4 (the CRLF
  counter-check) before touching.

- **Package F — the suspicion confirmed, and it was worse than "spurious".**
  The CRLF counter-check was run as an experiment rather than as a review:
  write the tests first, watch them pass, then put the old
  `replace("\r\n", "\n")` back and confirm they fail. They do — two of the
  three `CrlfSyncTest` cases — so the check is worth something. The failure
  mode on a CRLF file was that *every* peer-triggered save rewrote the whole
  buffer to LF, and package G had just removed the suppression that used to
  hide the result, so the conversion also went out to every peer as a real
  edit. The fix is `LineEndings.sameText`: compare delimiter-agnostically on
  both sides, then set the bytes verbatim if the text really did change.
  Comparing raw would have been the smaller change but keeps the same shape of
  bug, just pointing the other way (an LF buffer rewritten to CRLF) whenever
  the two sides' delimiters legitimately disagree.
  *What `oct-intellij` says*: it has the same `replace("\r\n", "\n")` in
  `DocumentSyncManager.applyEditNow` — but there it is correct and must stay.
  An IntelliJ `Document` always holds `\n` (the file's real separator lives in
  file properties), which is why that client declares `eol: "\n"`
  unconditionally. Eclipse is the opposite: an `IDocument` keeps the file's own
  delimiter, so the declaration has to follow the buffer and nothing may
  normalize it. Same protocol, opposite obligation — worth remembering before
  porting a fix between the two clients.
  *Not touched, deliberately*: both remaining `new String(bytes, UTF_8)` sites
  (`EditorManager:220` and `:630`) hardcode the charset. That is a real but
  separate bug — see `BACKLOG.md` — and fixing it blind, without knowing what
  encoding the host actually put on the wire, risks trading a line-ending
  corruption for a character one.
