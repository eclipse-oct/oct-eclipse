# Architecture

How `oct-eclipse` is put together: module layering, the process boundary to
the native OCT service, and the invariants that hold across both.

## Modules (Tycho reactor, see root `pom.xml`)

| Module | Packaging | Purpose |
|---|---|---|
| `org.eclipse.oct.target` | `eclipse-target-definition` | Pins the target platform (Eclipse 2026-03; third-party jars come from the same release repo, not Orbit). Every other module resolves against it. |
| `org.eclipse.oct` | `eclipse-plugin` | The plugin itself — all Java sources and third-party `lib/` jars. Carries no native executable. |
| `org.eclipse.oct.binary.*` | `eclipse-plugin` | One fragment of `org.eclipse.oct` per platform (`linux.x86_64`, `win32.x86_64`, `macosx.aarch64`), each carrying only that platform's `oct-bin/oct-service-process-<platform>`. Installed unpacked (`Eclipse-BundleShape: dir`, made executable by `META-INF/p2.inf`), so `ServiceProcess` runs the binary in place. |
| `org.eclipse.oct.tests` | `eclipse-plugin` | Headless JUnit conformance tests for classes kept deliberately workbench-free (e.g. `VersionedDocument`). A fragment of `org.eclipse.oct`, like `.tests.ui` below, for dependency resolution — but run via plain `maven-surefire-plugin` on the default `test` phase, never `tycho-surefire-plugin`: no OSGi boot, no workbench. |
| `org.eclipse.oct.tests.ui` | `eclipse-test-plugin` | JUnit integration tests, run as an Eclipse test fragment against `org.eclipse.oct`. Needs a workbench because `org.eclipse.oct`'s own `AbstractUIPlugin` Activator does, not because the tests themselves touch SWT. |
| `org.eclipse.oct.feature` | `eclipse-feature` | Packages `org.eclipse.oct` as an installable Eclipse feature. |
| `org.eclipse.oct.repository` | `eclipse-repository` | Produces the p2 update site from the feature. |

Build order follows this table top to bottom; `org.eclipse.oct.tests`,
`org.eclipse.oct.tests.ui` and `org.eclipse.oct.feature` all depend on
`org.eclipse.oct` being built (or, for a single-module run, `install`ed) first
— see the single-test commands in [AGENTS.md](../AGENTS.md).

## Package layout inside `org.eclipse.oct/src`

```
org/eclipse/oct/
  protocol/     POJOs mirroring the OCT wire protocol (Workspace, SessionData, Peer, FileContent, …)
  editor/       EditorManager, VersionedDocument, DocumentRegistry, SelectionSyncListener, PeerAnnotation, drawing strategies
  ui/           SessionView, StatusBarContribution, command handlers (org/eclipse/oct/ui/commands)
  prefs/        OCTSettings, OCTPreferencePage, OCTPreferenceInitializer
  util/         EventEmitter, OctPaths (path conversion between Eclipse and OCT protocol shapes), LineEndings, UIThread
  internal/
    rpc/        ServiceProcess (native process lifecycle), adapters, OCTService, FileSystemService, message handlers
    fs/         OctFileSystem (EFS guest side), WorkspaceFileSystemService (host side), WorkspaceChangeListener
    auth/       AuthenticationService, secure storage, login dialogs
```

`internal/` holds the three packages whose types must not be referenced from
outside the plugin (RPC transport, EFS implementation, auth). Everything else
is a public API surface other Eclipse plugins could in principle depend on —
keep that in mind before adding new top-level packages.

## The native process boundary

`org.eclipse.oct.internal.rpc.ServiceProcess` launches
`oct-bin/oct-service-process-<platform>`, which it resolves through the bundle
classloader — the file lives in whichever `org.eclipse.oct.binary.*` fragment
p2 installed, never in the host bundle. The lookup is strictly by platform
suffix: a native executable from the wrong platform starts and dies instantly,
so there is deliberately no unsuffixed fallback to hand one over. The binary is
built from the sibling `open-collaboration-tools` checkout's
`open-collaboration-service-process` package (see its own `AGENTS.md`), and the
plugin talks to it over stdio JSON-RPC (lsp4j). This is a deliberate reuse of
the TypeScript OCT client rather than a from-scratch Java reimplementation of
the protocol, encryption, and Yjs sync layers — see
[ADR-0001](adr/0001-native-service-process-bridge.md).

Being a Node single-executable bundle, it can only be produced on the platform
it targets. A local `mvn clean verify` therefore only ever fills the fragment
matching the machine it runs on; only CI's per-platform matrix (which hands all
three binaries to one Tycho run via `-Doct.binaries.dir`) produces an update
site serving every platform.

Consequence: a protocol-shape change in `open-collaboration-tools` requires
rebuilding the native executable and re-staging it into the binary fragment
(`mvn clean verify` does this automatically; see AGENTS.md). The plugin's own
Java POJOs in `protocol/` must be kept in sync with the TypeScript types by
hand — there is no shared schema.

## Session roles: host vs. guest

- **Host**: owns the on-disk workspace. `WorkspaceFileSystemService` reads/writes
  real files directly. `WorkspaceChangeListener` watches the Eclipse resource
  delta and broadcasts `fileSystem/change`.
- **Guest**: sees the shared workspace through `OctFileSystem`, an Eclipse EFS
  (`org.eclipse.core.filesystem`) implementation backed entirely by RPC calls
  to the host (`OctFileStore` — stat/readDir/read/write/mkdir/delete/move).
  Nothing is written to a guest's local disk outside the linked `oct://` project.

Editor and selection sync (`editor/`) work identically for both roles — see
[sync-and-save-lifecycle.md](../org.eclipse.oct/docs/sync-and-save-lifecycle.md)
for the full message-level trigger/handler table and the save-path edge cases.

## Invariants

- **The server never sees plaintext.** This plugin is a client of the OCT
  end-to-end-encrypted relay (see `open-collaboration-tools`'s ADR-0001); do
  not add code here that would defeat that (e.g. logging decrypted payloads to
  a location the server can read).
- **`internal/` stays internal.** Only `ServiceProcess`/`OCTService` (rpc),
  `OctFileSystem`/`WorkspaceFileSystemService` (fs), and `AuthenticationService`
  (auth) implement the actual transport, filesystem, and credential mechanics;
  `editor/`, `ui/`, `prefs/` depend on them but not vice versa.
- **The UI thread is reached only through `UIThread`.** The JSON-RPC reader
  thread, the service process's exit callback, and `Job` workers all share
  state with SWT. Dispatch goes through `org.eclipse.oct.util.UIThread` —
  never `Display.getDefault()`, which *creates* a display on the calling
  thread — and state shared across those threads is `volatile` or a concurrent
  collection. A review-time convention, not a mechanically enforced one — see
  [ADR-0003](adr/0003-ui-thread-dispatch.md).
- **A document's version is owned by this client, and an edit that no longer
  fits is rejected, not clamped.** `VersionedDocument` moves the counter by
  exactly one per reported buffer change and answers an inbound
  `document/applyEdit` with `outdated`/`notOpen` rather than applying whatever
  still fits; the service process then recovers through `document/getBuffer`.
  It and `DocumentRegistry` depend on `IDocument` and a sender interface only
  — deliberately workbench-free, which is what makes the conformance rules
  testable headlessly — and are not internally thread-safe: every caller must
  already be on the thread that mutates the buffer. See
  [ADR-0004](adr/0004-client-owned-document-versions.md).
- **Line endings are declared once and never touched again.** `document/open`
  carries the buffer's own delimiter as `eol`; the service process normalizes
  what we report and converts what it sends back, so everything in between
  stays delimiter-transparent — offsets count a `\r\n` as two UTF-16 units,
  text goes out and comes in raw, and two peers on the same CRLF file
  legitimately hold different strings. The only code allowed to reason about
  delimiters is `util/LineEndings`, used where a file's bytes are compared
  against a buffer. Normalizing anywhere else silently rewrites a CRLF file to
  LF and reports that to every peer as a real edit — see
  [sync-and-save-lifecycle.md](../org.eclipse.oct/docs/sync-and-save-lifecycle.md).
- **`lib/` and the fragments' `oct-bin/` are build outputs, not source.** Both
  are regenerated by the Tycho build (`lib/` from the `pom.xml`-declared
  msgpack dependencies, `oct-bin/` from the sibling checkout or from
  `-Doct.binaries.dir`). Never hand-edit either.

## Pointers

- [`../AGENTS.md`](../AGENTS.md) — verified commands, conventions, definition of done.
- [`adr/`](adr/) — architectural decisions; do not contradict an accepted one.
- [`exec-plans/active/`](exec-plans/active/) — in-progress multi-session work.
- [`../org.eclipse.oct/docs/sync-and-save-lifecycle.md`](../org.eclipse.oct/docs/sync-and-save-lifecycle.md) — editor/file sync message flow, save-path behavior.
- [`BACKLOG.md`](BACKLOG.md) — known minor issues not actively being worked on.
- `../README.md` — human-facing build/install instructions (PDE import, running from Eclipse).
