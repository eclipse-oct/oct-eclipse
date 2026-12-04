/*
 * Copyright (c) 2026 TypeFox GmbH and others.
 * SPDX-License-Identifier: EPL-2.0
 */
package org.eclipse.oct.tests.support;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import org.eclipse.jface.text.BadLocationException;
import org.eclipse.jface.text.Document;
import org.eclipse.jface.text.TextUtilities;
import org.eclipse.oct.editor.DocumentRegistry;
import org.eclipse.oct.editor.OCTDocumentSender;
import org.eclipse.oct.editor.VersionedDocument;
import org.eclipse.oct.internal.rpc.OCTService;
import org.eclipse.oct.protocol.ApplyEditParams;
import org.eclipse.oct.protocol.ApplyEditResult;
import org.eclipse.oct.protocol.ClientTextSelection;
import org.eclipse.oct.protocol.CloseTextDocumentParams;
import org.eclipse.oct.protocol.DidChangeTextDocumentParams;
import org.eclipse.oct.protocol.DidChangeTextSelectionParams;
import org.eclipse.oct.protocol.DocumentBuffer;
import org.eclipse.oct.protocol.GetBufferParams;
import org.eclipse.oct.protocol.OpenTextDocumentParams;
import org.eclipse.oct.util.LineEndings;

/**
 * The versioned document stack of a peer that has no workbench — built from
 * the production classes ({@link DocumentRegistry}, {@link VersionedDocument},
 * {@link OCTDocumentSender}) over plain {@link Document}s instead of editor
 * buffers.
 *
 * <p>
 * This is what lets a guest {@link TestPeer} take part in document sync at
 * all: {@code OCTMessageHandler.applyEdit}/{@code getBuffer} answer {@code
 * notOpen}/{@code null} without a {@code CollaborationInstance}, and
 * {@code TestPeer} deliberately wires none for guests. Installed into
 * {@link TestOCTMessageHandler}, this answers those inbound requests with the
 * same production logic a real editor would, so a test asserts against a
 * buffer that actually went through {@code VersionedDocument.applyEdit}
 * rather than against a notification payload.
 *
 * <p>
 * Everything runs on one dedicated thread, which is the headless stand-in for
 * production's UI thread: {@link VersionedDocument} is not internally
 * thread-safe and expects exactly this (see its class doc). A single-threaded
 * executor also preserves submission order the way {@code Display.asyncExec}
 * does, so inbound requests are handled in the order the reader thread
 * received them.
 */
public final class HeadlessDocuments implements AutoCloseable {

	private static final long DEFAULT_TIMEOUT_SECONDS = 15;
	private static final long POLL_INTERVAL_MS = 50;

	private final DocumentRegistry registry;
	private final RecordingSender sender;
	private final Map<String, Document> buffers = new ConcurrentHashMap<>();
	private final ExecutorService documentThread = Executors.newSingleThreadExecutor(runnable -> {
		Thread thread = new Thread(runnable, "oct-test-documents");
		thread.setDaemon(true);
		return thread;
	});

	public HeadlessDocuments(OCTService octService) {
		this.sender = new RecordingSender(new OCTDocumentSender(octService));
		this.registry = new DocumentRegistry(sender);
	}

	// ---- Driving the peer ----

	/**
	 * Starts versioned synchronization of {@code path} at {@code text}, the way
	 * {@code EditorManager.trackEditor} does when an editor opens. Returns once
	 * {@code document/open} has been sent — not once the content has converged,
	 * which is what {@link #awaitText} is for.
	 */
	public void open(String path, String text) {
		onDocumentThread(() -> {
			Document document = new Document(text);
			buffers.put(path, document);
			registry.open(path, document);
			return null;
		});
	}

	/** Edits the buffer like a keystroke would, so the change is reported as {@code document/didChange}. */
	public void edit(String path, int offset, int length, String text) {
		onDocumentThread(() -> {
			try {
				buffer(path).replace(offset, length, text);
			} catch (BadLocationException e) {
				throw new IllegalArgumentException(
						"Cannot replace " + length + " chars at " + offset + " of '" + path + "'", e);
			}
			return null;
		});
	}

	/** Reports {@code selections} against the buffer's current version. */
	public void sendSelection(String path, ClientTextSelection[] selections) {
		onDocumentThread(() -> {
			VersionedDocument document = registry.get(path);
			if (document == null) {
				throw new IllegalStateException("No document open for '" + path + "'");
			}
			document.sendSelection(selections);
			return null;
		});
	}

	public void close(String path) {
		onDocumentThread(() -> {
			registry.close(path);
			buffers.remove(path);
			return null;
		});
	}

	// ---- Observing the peer ----

	public String text(String path) {
		return onDocumentThread(() -> buffer(path).get());
	}

	public int version(String path) {
		return onDocumentThread(() -> {
			VersionedDocument document = registry.get(path);
			return document != null ? document.version() : -1;
		});
	}

	/**
	 * The line ending this peer declared for {@code path} at
	 * {@code document/open} — which, for a buffer created from {@code ""}, is
	 * whatever the platform running the test uses. A test that asserts on text
	 * this peer received has to build its expectation with this rather than
	 * hardcode one: the service process converts every edit it sends into the
	 * receiver's own delimiter, so two peers of a CRLF file legitimately hold
	 * the same lines under different ones.
	 */
	public String eol(String path) {
		return onDocumentThread(() -> LineEndings.clamp(TextUtilities.getDefaultLineDelimiter(buffer(path))));
	}

	/**
	 * Whether this peer's own {@code document/open} or {@code document/didChange}
	 * was answered with an error — which is how a protocol-level mismatch (a
	 * service process that does not know these messages, say) shows up here.
	 */
	public boolean isDetached(String path) {
		return onDocumentThread(() -> {
			VersionedDocument document = registry.get(path);
			return document != null && document.isDetached();
		});
	}

	/** Every {@code document/didChange} this peer sent, in order. */
	public List<DidChangeTextDocumentParams> didChanges() {
		return sender.didChanges;
	}

	/**
	 * Polls the buffer until it holds {@code expected}, or fails. The buffer
	 * only moves through a real inbound {@code document/applyEdit}, so this
	 * waits on the production apply path rather than on a notification.
	 */
	public void awaitText(String path, String expected) throws Exception {
		long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(DEFAULT_TIMEOUT_SECONDS);
		String last = null;
		do {
			last = buffers.containsKey(path) ? text(path) : null;
			if (expected.equals(last)) {
				return;
			}
			TestSync.pumpAndSleep(POLL_INTERVAL_MS);
		} while (System.nanoTime() < deadlineNanos);
		throw new AssertionError("Buffer for '" + path + "' never converged on '" + expected + "' (last seen: '" + last
				+ "', detached: " + isDetached(path) + ")");
	}

	// ---- Inbound requests, answered with production logic ----

	public CompletableFuture<ApplyEditResult> applyEdit(ApplyEditParams params) {
		CompletableFuture<ApplyEditResult> answer = new CompletableFuture<>();
		documentThread.execute(() -> {
			try {
				answer.complete(registry.applyEdit(params));
			} catch (RuntimeException e) {
				answer.completeExceptionally(e);
			}
		});
		return answer;
	}

	public CompletableFuture<DocumentBuffer> getBuffer(GetBufferParams params) {
		CompletableFuture<DocumentBuffer> answer = new CompletableFuture<>();
		documentThread.execute(() -> {
			try {
				answer.complete(registry.getBuffer(params));
			} catch (RuntimeException e) {
				answer.completeExceptionally(e);
			}
		});
		return answer;
	}

	@Override
	public void close() {
		try {
			onDocumentThread(() -> {
				registry.closeAll();
				return null;
			});
		} catch (RuntimeException ignored) {
			// The service process may already be gone; nothing left to tell it.
		}
		documentThread.shutdownNow();
	}

	// ---- internals ----

	private Document buffer(String path) {
		Document document = buffers.get(path);
		if (document == null) {
			throw new IllegalStateException("No document open for '" + path + "'");
		}
		return document;
	}

	/**
	 * Runs {@code work} on the one thread that owns these buffers and waits for
	 * it, pumping the SWT event loop meanwhile: under the PDE UI harness the
	 * calling thread <em>is</em> the UI thread, and the peer on the other side
	 * of this session needs it to apply its own inbound edits.
	 */
	private <T> T onDocumentThread(Supplier<T> work) {
		CompletableFuture<T> result = new CompletableFuture<>();
		documentThread.execute(() -> {
			try {
				result.complete(work.get());
			} catch (RuntimeException e) {
				result.completeExceptionally(e);
			}
		});
		while (true) {
			if (result.isDone()) {
				return result.join();
			}
			TestSync.pumpAndSleep(1);
		}
	}

	/**
	 * Tees what the peer sends, which {@link TestOCTMessageHandler} cannot do:
	 * it only sees inbound traffic, and {@code document/didChange} goes the
	 * other way.
	 */
	private static final class RecordingSender implements VersionedDocument.DocumentSender {

		private final VersionedDocument.DocumentSender delegate;
		private final List<DidChangeTextDocumentParams> didChanges = new CopyOnWriteArrayList<>();

		RecordingSender(VersionedDocument.DocumentSender delegate) {
			this.delegate = delegate;
		}

		@Override
		public CompletableFuture<Void> open(OpenTextDocumentParams params) {
			return delegate.open(params);
		}

		@Override
		public CompletableFuture<Void> close(CloseTextDocumentParams params) {
			return delegate.close(params);
		}

		@Override
		public CompletableFuture<Void> didChange(DidChangeTextDocumentParams params) {
			didChanges.add(params);
			return delegate.didChange(params);
		}

		@Override
		public CompletableFuture<Void> didChangeSelection(DidChangeTextSelectionParams params) {
			return delegate.didChangeSelection(params);
		}
	}
}
