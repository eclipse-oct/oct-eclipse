# Editor & File Sync Lifecycle

How Eclipse propagates editor and file-system changes to/from OCT peers, and
how saving works in both directions. Verified against the `open-collaboration-vscode`
and `open-collaboration-service-process` reference implementations in
`open-collaboration-tools`.

## Outgoing (Eclipse -> peers)

Every `document/*` message is a **request**, not a notification: the service
process answers one it cannot handle with an error, and `VersionedDocument`
treats a failed `document/open`/`didChange` as "this document is no longer
synced" and detaches it until the next `reopen` (the only signal the protocol
gives that the other side lost track of it).

| Trigger | Code path | RPC call | Kind |
|---|---|---|---|
| Live keystroke in an open editor | `VersionedDocument.documentChanged` (silent while `applying`, i.e. while an inbound edit is being applied) | `document/didChange` — the change as reported by the `DocumentEvent`, at `version + 1` | request |
| Caret/selection change | `SelectionSyncListener.selectionChanged` -> `VersionedDocument.sendSelection` | `document/didChangeSelection` — offsets *and* the version they address, read together | request |
| Editor opened, first time only — **including editors already open when the session starts** (`EditorManager`'s constructor sweeps `getEditorReferences()` via `adoptOpenEditors`, since `partOpened` only fires for editors opened afterwards) | `EditorManager.partOpened` / `adoptOpenEditors` -> `trackEditor` -> `DocumentRegistry.open` (once per path, refCounted) | `document/open` — full content at version 0, a fresh `openId`, and the buffer's EOL | request |
| Editor closed | `EditorManager.partClosed` -> `unregisterEditor` -> `DocumentRegistry.close` | `document/close`, sent only once the last reference to that path is released | request |
| Disk change (host only) — save, create, delete, rename | `WorkspaceChangeListener.resourceChanged` (only for hosted projects) | `fileSystem/change` broadcast | notification |
| Guest saves a file | `OctFileStore.openOutputStream().close()` (fired by Eclipse's normal save lifecycle on the linked `oct://` resource) | `fileSystem/writeFile` -> host | request |

## Line endings

Declared once, then never touched again. `document/open` carries the buffer's
own delimiter as `eol` (`VersionedDocument.eol()`, clamped by
`LineEndings.clamp` to the `\n` or `\r\n` the protocol can express — Eclipse's
third legal delimiter, a lone `\r`, is declared as `\n`). From there the
service process keeps a `\n`-normalized shadow of the shared document and
converts in both directions: it normalizes what we report and rewrites what it
sends us into the delimiter we declared.

So everything between the buffer and the wire is line-ending transparent, and
has to stay that way:

- offsets we report count a `\r\n` as the two UTF-16 units it is in our buffer;
- `text` goes out raw, and an inbound `applyEdit`'s text is applied verbatim;
- two peers on the same CRLF file legitimately hold *different* strings — the
  same lines, each under its own delimiter.

The one place that still has to reason about delimiters is `saveIfOpen`, which
compares bytes someone else wrote against the buffer we have open on them.
That comparison goes through `LineEndings.sameText`, i.e. it ignores
delimiters: the two sides have separate histories and can legitimately end up
with the same text under different ones, and "replace the buffer" is far too
blunt an answer to that — it rewrites every line of the file and reports the
conversion to every peer as a genuine edit. Normalizing the incoming bytes
first (which this did until the versioned protocol) made exactly that happen on
every save of a CRLF file. `org.eclipse.oct.tests`'
`LineEndingsTest`/`VersionedDocumentTest.CrlfBuffers` and
`org.eclipse.oct.tests.ui`' `CrlfSyncTest` pin this down.

## Inbound requests we must answer (peers -> Eclipse)

These are the two messages where an answer is part of the protocol, not just
an acknowledgement — the service process acts on what it gets back. Both are
dispatched from the lsp4j reader thread onto the UI thread
(`Display.asyncExec`, never `syncExec`), applied there, and the future is
completed from that same hop, so they are handled in the order received, on
the thread that mutates the buffer, with the resulting `document/didChange`
sent *before* the answer. See [ADR-0004](../../docs/adr/0004-client-owned-document-versions.md).

| Request | Handler | Answer |
|---|---|---|
| `document/applyEdit` | `OCTMessageHandler.applyEdit` -> `CollaborationInstance` -> `EditorManager` -> `DocumentRegistry` -> `VersionedDocument.applyEdit` | `applied` once the whole batch has been applied back-to-front and reported as exactly one `didChange` at `baseVersion + 1`; `outdated` if the buffer is at another version or the changes do not fit it (rejected, never clamped — the buffer is left byte-identical); `notOpen` for an unknown path, a stale `openId`, or a detached document. With no workbench/session, `notOpen` immediately rather than letting the service process wait out its edit timeout. |
| `document/getBuffer` | `OCTMessageHandler.getBuffer` -> … -> `VersionedDocument.getBuffer` | The buffer's text and current version, or `null` for an unknown path / stale `openId`. Only ever sent to recover a client the service process can no longer follow — receiving one at all means this client broke a protocol rule, which is why the integration suite asserts none arrive. |

## Incoming notifications (peers -> Eclipse)

| Notification | Handler | Effect |
|---|---|---|
| `init` (guest) | `OCTMessageHandler.init` -> `CollaborationInstance.initPeers` -> `autoFollowHost` | First point at which the host's peer id is known, which is what follow mode keys on. Arms `EditorManager.followPeer(host.id)` when the `autoFollowHost` preference is on (the default), so a guest starts out following the host; the actual navigation still waits for the next `awareness/updateTextSelection`, since that is what carries a position to jump to. Guest-side only — on a host the same `followGuestSelection` flag means the opposite thing ("a guest opening a file may steal my editor focus") and deliberately stays off. Armed at most once per session, so a re-delivered `init` cannot switch following back on after the user unchecked it in the Session view. |
| `awareness/updateTextSelection` | `EditorManager.updateTextSelection` | Renders peer cursor/selection annotations, plus per-peer follow-mode navigation if `followingPeerId` is set. Offsets arrive already translated into this client's buffer by the service process. Also sweeps the reporting peer's annotations out of every *other* open editor — a peer that switched files never gets an explicit empty update for the file it left (see the `peerLeft` row below), so the old file's `PeerAnnotation`s would otherwise linger forever. |
| `editorOpened` (host only) | `CollaborationInstance.editorOpened` -> `EditorManager.guestOpenedEditor` | Records which file the peer is in (for the Session view) and, **only** if "Follow guest selection" is on, opens/activates that editor. Nothing is seeded from here any more: the guest's own `document/open` makes the host's service process read the host's file itself (upstream `editor.onOpen` -> `seedFromOwnFile`), and this client syncs the path once it sends its own `document/open` for it. |
| `peerLeft` | `CollaborationInstance.peerLeft` -> `EditorManager.forgetPeer` | Removes the peer's entry from `peerDocumentPaths`, resets `followingPeerId`/`followGuestSelection` if the departed peer was the one being followed, releases its `PeerColors` slot, and sweeps its `PeerAnnotation`s from every open editor. Nothing over the wire ever tells a client a peer's selections dropped to zero (`checkSelectionUpdated` in `open-collaboration-service-process` only iterates *present* awareness states), so this cleanup has to be driven locally from `peerLeft` rather than from another awareness update. |
| `error` | `OCTMessageHandler.error` | Logs a service-process-side failure. Upstream sends this as a single object (`{message, stack?}`); the older two-positional-parameter signature never matched the wire shape, so these failures did not reach Eclipse at all before 0.4.0. |
| `fileSystem/change` (guest only — host ignores its own broadcast) | `CollaborationInstance.handleFileSystemChange` | Invalidates EFS caches. For `Update` on an open editor, `saveIfOpen` marks it clean and **skips** `refreshLocal` — a refresh would reload the now-clean editor from EFS, and that reload is a real buffer change this client would then have to report. Closed files still refresh so the explorer stays current, via `project.refreshLocal(DEPTH_INFINITE)` — a full-project rescan on every change, not just the changed path; functionally safe today but worth revisiting if file churn on large workspaces ever makes it expensive. |
| `fileSystem/writeFile` (host) | `FileSystemMessageHandler.writeFile` -> `EditorManager.saveIfOpen` | If host has it open: replaces content only if it actually differs and calls `editor.doSave()`. A `document.set(...)` that does change the text is a real buffer change and is reported like any other. Otherwise falls straight through to `WorkspaceFileSystemService.writeFile` (direct disk write). |
| `fileSystem/writeFile` (guest) | `FileSystemMessageHandler.writeFile` -> `EditorManager.saveIfOpen` | Host already persisted the file. Guest applies content if needed, then `saveDocument(..., overwrite=true)` with `OctFileStore.suppressWrite` so the editor goes clean without echoing `writeFile` back or hitting Eclipse's "file changed on the file system" dialog. File not open: cache invalidate + refresh only. |

## Will "save" work?

### Host presses Ctrl+S

Works. It's a pure local Eclipse save (no RPC for the write itself).
`WorkspaceChangeListener` sees the `CONTENT` delta and broadcasts `Update`,
then {@code propagateSaveToGuests} sends {@code fileSystem/writeFile} so
VS Code (and Eclipse) guests can {@code document.save()} / mark the editor
clean. {@code fs.onChange} alone only refreshes the explorer.

On an Eclipse guest the incoming writeFile must not call {@code editor.doSave()}
(overwrite=false): `refreshLocal` has usually already bumped the oct://
modification stamp, and Eclipse then asks whether to overwrite the file on
disk. Guest {@code saveIfOpen} uses {@code saveDocument(..., overwrite=true)}
and suppresses the EFS write so nothing is echoed back to the host.
A guest-originated save is not echoed back to the same guest (see
{@code CollaborationInstance.propagateSaveToGuests}).

### Guest presses Ctrl+S

Works. Eclipse's normal save lifecycle on the linked resource routes
through `OctFileStore`, sending `writeFile` to the host. Host applies it via
`saveIfOpen` (clearing host's own dirty flag if it has the file open) or a
direct disk write otherwise. The guest's own dirty flag clears through
Eclipse's ordinary local save mechanics, independent of the RPC round trip.
The host's resulting disk write also fires `WorkspaceChangeListener` ->
`Update` broadcast to *other* guests (and echoes back to the originating
guest too, but that's a no-op since content already matches).
