# Backlog

Known minor issues and characteristics that are not actively being worked on
— not bugs severe enough for an exec plan, not architectural enough for an
ADR. Pull an item out into its own exec plan in
[exec-plans/active/](exec-plans/active/) once someone actually starts on it.

- **Split view puts a second editor on one document, and only the first is
  tracked.** `EditorManager.registerEditor` refuses a second editor for a path
  it already tracks, and `partClosed` unregisters by path regardless of which
  instance closed — so closing one half of a split view releases the document
  while the other half is still open. Edits still synchronize correctly
  (both halves share one `IDocument`, so one `VersionedDocument` covers them),
  what is missing is peer annotations in the second pane. The seam for fixing
  this already exists: `DocumentRegistry` refcounts each path and only sends
  `document/close` at zero, so the change is mostly wiring `partOpened`/
  `partClosed` to it per editor instance rather than per path.
- **`EditorManager` decodes file bytes as UTF-8 regardless of the file's actual
  encoding.** Two sites: `fillFromDiskIfEmpty` (which seeds the buffer that
  then goes out as `document/open`) and `saveIfOpen` (which compares a peer's
  saved bytes against the buffer). A Latin-1 file therefore seeds mojibake into
  the shared document, and a save of one compares garbage against the buffer.
  Found while doing the exec plan's package F, left alone deliberately: the
  line-ending half of that was provably wrong, this half is not obviously
  fixable in isolation. `IFile.getCharset()` is available at both sites, but
  the two ends have to agree — the host sends raw bytes over `fileSystem/*`
  and the guest's `oct://` EFS resource has a charset of its own — so getting
  this right means pinning down what the *host* encoded with first, and a
  careless fix trades a line-ending corruption for a character one. Everything
  in between is already encoding-agnostic (the `document/*` protocol carries
  strings, not bytes), so this is confined to the two file-system edges.
- **`EditorManager` hardcodes the outgoing peer id as the literal string
  `"self"`** instead of the plugin's real peer id — `sendCurrentSelection` and
  the `SelectionSyncListener` it constructs both do this;
  `SelectionSyncListener` itself just forwards whatever `selfPeerId` it's
  given. Harmless today because
  `open-collaboration-service-process`'s `updateYjsObjectSelection` ignores
  the `peer` field on outgoing selections (it ties the selection to the
  sender's own Yjs awareness state instead) — but sloppy, and would become a
  real bug if that field is ever read on the wire. The plugin does not
  currently track its own real peer id anywhere; wiring one through would be
  a small follow-up to `CollaborationInstance.initPeers`.
- **A peer whose process dies is only reported as left after ~30s.** When a
  peer's process is killed abruptly (vs. a clean `room/closeSession`), its
  socket closes at once, but the server's `Channel` keeps the peer for a
  hardcoded 30s reconnect grace before it closes it and broadcasts
  `room/left` — so other peers' `peerLeft` arrives that much later. Closing
  Eclipse is not affected: `Activator.stop` sends `room/closeSession` first,
  which `HandshakeTest.guestDisconnectNotifiesHost` covers. The
  socket.io heartbeat (`OCT_PING_INTERVAL`/`OCT_PING_TIMEOUT`,
  [open-collaboration-tools#220](https://github.com/eclipse-oct/open-collaboration-tools/pull/220))
  only matters for a connection that drops without closing, e.g. lost network;
  shortening it does not shorten this. Making the grace configurable upstream
  would.
- **Older service processes get the saved auth token on the command line**,
  where any local user can read it with `ps`. From 0.4.1 on the binary also
  reads `OCT_AUTH_TOKEN` and says so in `--help` (`(env: OCT_AUTH_TOKEN)`);
  `ServiceProcess.startProcess` then uses the environment and falls back to
  `--auth-token=` only for binaries without that marker. Planned as a breaking
  change in service process 0.5.0: drop `--auth-token`, and have the binary
  reject it with a fixed message — a plain unknown-option error would echo the
  token to stderr, which `ServiceProcess` writes to the workspace log.
  oct-intellij still always passes `--auth-token` (and sends
  `--auth-token=null` when no token is stored).
