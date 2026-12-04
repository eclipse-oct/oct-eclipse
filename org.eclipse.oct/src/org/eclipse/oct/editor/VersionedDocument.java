/*
 * Copyright (c) 2026 TypeFox GmbH and others.
 * SPDX-License-Identifier: EPL-2.0
 */
package org.eclipse.oct.editor;

import java.util.Arrays;
import java.util.Comparator;
import java.util.concurrent.CompletableFuture;
import java.util.logging.Logger;

import org.eclipse.jface.text.BadLocationException;
import org.eclipse.jface.text.DocumentEvent;
import org.eclipse.jface.text.DocumentRewriteSession;
import org.eclipse.jface.text.DocumentRewriteSessionType;
import org.eclipse.jface.text.IDocument;
import org.eclipse.jface.text.IDocumentExtension4;
import org.eclipse.jface.text.IDocumentListener;
import org.eclipse.jface.text.TextUtilities;
import org.eclipse.oct.protocol.ApplyEditParams;
import org.eclipse.oct.protocol.ApplyEditResult;
import org.eclipse.oct.protocol.ApplyEditResultKind;
import org.eclipse.oct.protocol.ClientTextSelection;
import org.eclipse.oct.protocol.CloseTextDocumentParams;
import org.eclipse.oct.protocol.DidChangeTextDocumentParams;
import org.eclipse.oct.protocol.DidChangeTextSelectionParams;
import org.eclipse.oct.protocol.DocumentBuffer;
import org.eclipse.oct.protocol.GetBufferParams;
import org.eclipse.oct.protocol.OpenTextDocumentParams;
import org.eclipse.oct.protocol.TextDocumentInsert;
import org.eclipse.oct.util.LineEndings;

/**
 * The client side of the versioned document protocol ("Document
 * synchronization" in open-collaboration-tools' service-process Readme) for
 * one document: a client-owned version counter that goes up by exactly one
 * per reported buffer change, an inbound {@code document/applyEdit} that is
 * rejected rather than clamped when it no longer fits, and
 * {@code document/getBuffer} recovery.
 *
 * <p>
 * Deliberately workbench-free — only {@link IDocument} and a
 * {@link DocumentSender} — so protocol conformance is testable headlessly
 * against a plain {@code org.eclipse.jface.text.Document}, without a
 * workbench or an {@code EditorManager} behind it.
 *
 * <p>
 * Not internally thread-safe: every method here must be called on the one
 * thread that mutates {@link #document} (the UI thread in production). That
 * is also what gives {@code applyEdit}/{@code getBuffer} their "in the order
 * received, on the thread that changes the buffer" guarantee for free — the
 * caller is responsible for the thread hop (see
 * {@code OCTMessageHandler.applyEdit}/{@code getBuffer}), not this class.
 */
public class VersionedDocument implements IDocumentListener {

	private static final Logger LOG = Logger.getLogger(VersionedDocument.class.getName());

	/**
	 * What {@link VersionedDocument} sends. A thin seam over {@link
	 * org.eclipse.oct.internal.rpc.OCTService} so this class never depends on
	 * lsp4j or the workbench, and so tests can observe/record outgoing traffic
	 * without a real service process.
	 */
	public interface DocumentSender {
		CompletableFuture<Void> open(OpenTextDocumentParams params);

		CompletableFuture<Void> close(CloseTextDocumentParams params);

		CompletableFuture<Void> didChange(DidChangeTextDocumentParams params);

		CompletableFuture<Void> didChangeSelection(DidChangeTextSelectionParams params);
	}

	private final String path;
	private final IDocument document;
	private final DocumentSender sender;

	private int openId;
	private int version;

	/** Set while applying an inbound edit, so {@link #documentChanged} stays silent for it. */
	private boolean applying;

	/**
	 * Set once a request this document depended on (its own {@code document/open}
	 * or {@code document/didChange}) completed exceptionally. A detached document
	 * stops sending and answers every inbound request {@code notOpen}/{@code null}
	 * until {@link #reopen(int)} resets it — the client protocol gives no other
	 * signal that the service process lost track of this document.
	 */
	private boolean detached;

	public VersionedDocument(String path, IDocument document, DocumentSender sender, int openId) {
		this.path = path;
		this.document = document;
		this.sender = sender;
		this.openId = openId;
	}

	/**
	 * Starts the versioned synchronization of {@link #document} at version 0.
	 * Sent immediately, then the listener is attached — nothing can happen to
	 * {@link #document} between the two on the single thread this class requires.
	 * The client does not wait for the answer before anything else: the stdio
	 * stream is ordered, so a {@code document/didChange} sent right after still
	 * reaches the service process after this {@code document/open}.
	 */
	public CompletableFuture<Void> open() {
		this.version = 0;
		String text = document.get();
		CompletableFuture<Void> result = sender
				.open(new OpenTextDocumentParams(path, openId, text, version, eol()));
		document.addDocumentListener(this);
		watchForDetach(result, "document/open");
		return result;
	}

	/**
	 * Resumes synchronization under a fresh {@code openId} after this document
	 * was {@link #detached}, e.g. once the user switches back to its editor.
	 * The version is <em>not</em> reset: a {@code document/didChange} from
	 * before the detach may still be on its way, and reusing an old version
	 * would let it collide with one reported under the new opening.
	 */
	public CompletableFuture<Void> reopen(int newOpenId) {
		this.openId = newOpenId;
		this.detached = false;
		CompletableFuture<Void> result = sender
				.open(new OpenTextDocumentParams(path, openId, document.get(), version, eol()));
		watchForDetach(result, "document/open (reopen)");
		return result;
	}

	/** Stops the synchronization of this document. */
	public CompletableFuture<Void> close() {
		document.removeDocumentListener(this);
		return sender.close(new CloseTextDocumentParams(path));
	}

	// ---- IDocumentListener: the user's (or applied edit's) own changes ----

	@Override
	public void documentAboutToBeChanged(DocumentEvent event) {
		// nothing needed
	}

	@Override
	public void documentChanged(DocumentEvent event) {
		if (applying || detached) {
			// applying: this is applyEdit's own back-to-front replace(), reported
			// once below instead of once per change. detached: nothing to report to.
			return;
		}
		version++;
		TextDocumentInsert insert = new TextDocumentInsert(event.getOffset(), event.getOffset() + event.getLength(),
				event.getText() != null ? event.getText() : "");
		CompletableFuture<Void> result = sender
				.didChange(new DidChangeTextDocumentParams(path, version, new TextDocumentInsert[] { insert }));
		watchForDetach(result, "document/didChange");
	}

	/** Reads the offsets and the current version together, as the protocol requires. */
	public void sendSelection(ClientTextSelection[] selections) {
		if (detached) {
			return;
		}
		CompletableFuture<Void> result = sender
				.didChangeSelection(new DidChangeTextSelectionParams(path, version, selections));
		watchForDetach(result, "document/didChangeSelection");
	}

	// ---- Inbound requests the client must answer ----

	/**
	 * Applies an edit the service process asks for. Changes are validated
	 * against the buffer's current bounds and rejected (never clamped) if they
	 * do not fit — an out-of-bounds or overlapping batch answers {@code
	 * outdated} with the buffer untouched, and the service process recovers via
	 * {@code document/getBuffer}.
	 */
	public ApplyEditResult applyEdit(ApplyEditParams params) {
		if (detached || params.openId != openId) {
			// Also covers a request meant for an earlier opening of this same
			// path: applying it would corrupt the document under its new opening.
			return new ApplyEditResult(ApplyEditResultKind.notOpen);
		}
		if (params.baseVersion != version) {
			return new ApplyEditResult(ApplyEditResultKind.outdated);
		}
		TextDocumentInsert[] changes = params.changes != null ? params.changes : new TextDocumentInsert[0];
		if (!fitsBuffer(changes)) {
			return new ApplyEditResult(ApplyEditResultKind.outdated);
		}

		applying = true;
		DocumentRewriteSession session = null;
		try {
			if (document instanceof IDocumentExtension4 ext4) {
				session = ext4.startRewriteSession(DocumentRewriteSessionType.UNRESTRICTED);
			}
			applyBackToFront(changes);
		} catch (BadLocationException e) {
			// fitsBuffer validated these same bounds against the document just
			// above and nothing else can have mutated it on this single thread —
			// this is a safety net, not an expected path.
			LOG.severe("Unexpected bad location applying a validated edit to " + path + ": " + e.getMessage());
		} finally {
			if (session != null && document instanceof IDocumentExtension4 ext4) {
				ext4.stopRewriteSession(session);
			}
			applying = false;
		}

		version = params.baseVersion + 1;
		// Exactly one didChange for the whole batch, carrying the changes as
		// applied, sent before this method returns — the caller answers
		// `applied` only once this call has returned.
		CompletableFuture<Void> result = sender.didChange(new DidChangeTextDocumentParams(path, version, changes));
		watchForDetach(result, "document/didChange");
		return new ApplyEditResult(ApplyEditResultKind.applied);
	}

	/**
	 * Answers {@code document/getBuffer}. Never throws: a broken client is
	 * exactly what this request recovers from, so it must not itself fail.
	 */
	public DocumentBuffer getBuffer(GetBufferParams params) {
		if (detached || params.openId != openId) {
			return null;
		}
		return new DocumentBuffer(document.get(), version);
	}

	public String path() {
		return path;
	}

	public int version() {
		return version;
	}

	public int openId() {
		return openId;
	}

	public boolean isDetached() {
		return detached;
	}

	// ---- internals ----

	/** All of `changes` address `document` as it is now: sorted, non-overlapping, in bounds. */
	private boolean fitsBuffer(TextDocumentInsert[] changes) {
		int length = document.getLength();
		TextDocumentInsert[] sorted = sortedByStart(changes);
		int last = 0;
		for (TextDocumentInsert change : sorted) {
			int start = change.startOffset;
			int end = change.endOffset != null ? change.endOffset : start;
			if (start < last || end < start || end > length) {
				return false;
			}
			last = end;
		}
		return true;
	}

	/** Back to front, so each change still addresses the buffer as {@code fitsBuffer} validated it. */
	private void applyBackToFront(TextDocumentInsert[] changes) throws BadLocationException {
		TextDocumentInsert[] sorted = sortedByStart(changes);
		for (int i = sorted.length - 1; i >= 0; i--) {
			TextDocumentInsert change = sorted[i];
			int start = change.startOffset;
			int end = change.endOffset != null ? change.endOffset : start;
			document.replace(start, end - start, change.text != null ? change.text : "");
		}
	}

	private static TextDocumentInsert[] sortedByStart(TextDocumentInsert[] changes) {
		TextDocumentInsert[] sorted = changes.clone();
		Arrays.sort(sorted, Comparator.comparingInt(c -> c.startOffset));
		return sorted;
	}

	/** The line ending to declare at {@code document/open}; `\n` if undeterminable. */
	private String eol() {
		try {
			return LineEndings.clamp(TextUtilities.getDefaultLineDelimiter(document));
		} catch (Exception e) {
			return LineEndings.LF;
		}
	}

	/**
	 * A failed {@code document/open} or {@code document/didChange} is the only
	 * signal the client protocol gives that the service process rejected or
	 * lost track of this document (e.g. a reused {@code openId}, or recovery
	 * giving up after repeated failed {@code getBuffer} retries) — stop sending
	 * until {@link #reopen(int)}.
	 */
	private void watchForDetach(CompletableFuture<Void> result, String what) {
		result.exceptionally(e -> {
			detached = true;
			LOG.warning("Failed " + what + " for " + path + ", detaching until reopened: " + e.getMessage());
			return null;
		});
	}
}
