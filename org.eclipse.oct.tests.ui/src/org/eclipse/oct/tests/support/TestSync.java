/*
 * Copyright (c) 2026 TypeFox GmbH and others.
 * SPDX-License-Identifier: EPL-2.0
 */
package org.eclipse.oct.tests.support;

import static org.junit.jupiter.api.Assertions.fail;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import org.eclipse.oct.protocol.FileContent;
import org.eclipse.oct.protocol.TextDocumentInsert;
import org.eclipse.oct.tests.support.TestOCTMessageHandler.DocumentUpdateEvent;

/**
 * Small polling helpers for waiting out the asynchronous seed-sync of a
 * peer's Yjs document replica — see {@code EditorManager
 * .confirmSeedThenEnableUpdates} and the extensive comment in
 * {@code AwarenessSmokeTest.documentUpdatesReachHost} for why this is needed:
 * {@code awareness/openDocument} is fire-and-forget, and a peer's own replica
 * only catches up once the seed round-trips through the OCT server. Sending
 * an offset-based edit before that lands races an empty/stale local Yjs
 * replica (Yjs silently clamps out-of-range offsets instead of rejecting
 * them), which is exactly what used to make these tests flaky.
 */
public final class TestSync {

	private static final long DEFAULT_TIMEOUT_SECONDS = 15;
	private static final long POLL_INTERVAL_MS = 50;

	private TestSync() {
	}

	/**
	 * Polls {@code awareness/getDocumentContent} on {@code peer} until it
	 * reports {@code expected}, or fails after {@link #DEFAULT_TIMEOUT_SECONDS}.
	 */
	public static void awaitDocumentContent(TestPeer peer, String path, String expected) throws Exception {
		long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(DEFAULT_TIMEOUT_SECONDS);
		String last = null;
		do {
			FileContent content = peer.octService().getDocumentContent(path).get(5, TimeUnit.SECONDS);
			last = (content != null && content.content != null)
					? new String(content.content, StandardCharsets.UTF_8)
					: null;
			if (expected.equals(last)) {
				return;
			}
			Thread.sleep(POLL_INTERVAL_MS);
		} while (System.nanoTime() < deadlineNanos);
		fail("Document replica for '" + path + "' never synced to '" + expected + "' (last seen: '" + last + "')");
	}

	/**
	 * Polls {@code peer.documentUpdates()} until one matches {@code predicate},
	 * or fails after {@link #DEFAULT_TIMEOUT_SECONDS}. Unlike {@code
	 * peer.firstDocumentUpdate()}, this looks across every update received so
	 * far, not just the first — a peer already watching a path (e.g. via an
	 * earlier openDocument/updateDocument call) can receive several updates
	 * (a content seed, then live edits) before the one under test.
	 */
	public static DocumentUpdateEvent awaitDocumentUpdate(TestPeer peer, Predicate<DocumentUpdateEvent> predicate)
			throws Exception {
		return pollForUpdate(peer, predicate,
				() -> "No awareness/updateDocument matching the given predicate arrived within "
						+ DEFAULT_TIMEOUT_SECONDS + "s (received " + peer.documentUpdates().size()
						+ " update(s) total)");
	}

	/**
	 * Polls {@code peer.documentUpdates()} for an update of {@code path} that turns
	 * {@code before} into {@code after} by an incremental edit, or fails after
	 * {@link #DEFAULT_TIMEOUT_SECONDS}.
	 *
	 * <p>
	 * Deliberately does not assert the literal offset of the edit. The service
	 * process does not forward the offsets a client reported: it recomputes every
	 * edit as the difference between the buffer it holds and the shared text
	 * ({@code diffText} in {@code open-collaboration-yjs}, which a change of the
	 * shared text is never replayed into). Where that difference is ambiguous the
	 * diff picks one of several equally correct edits — inserting {@code " NEW"} at
	 * offset 5 of {@code "HELLO WORLD!"} is reported as {@code "NEW "} at offset 6,
	 * because the common-prefix scan also matches the space. Pinning the offset
	 * pins that tie-break rather than anything this plugin does.
	 *
	 * <p>
	 * What the offset assertion was really after is kept: the edit must travel the
	 * delta path and produce the expected text, not arrive as a whole-document
	 * reconcile (which would converge the content while the delta path is broken).
	 */
	public static DocumentUpdateEvent awaitIncrementalUpdate(TestPeer peer, String path, String before, String after)
			throws Exception {
		return pollForUpdate(peer,
				event -> path.equals(event.path()) && event.updates() != null && event.updates().length > 0
						&& !isWholeDocumentReplace(event.updates(), before)
						&& after.equals(tryApplyInserts(before, event.updates())),
				() -> "No incremental awareness/updateDocument for '" + path + "' turning '" + before + "' into '"
						+ after + "' arrived within " + DEFAULT_TIMEOUT_SECONDS + "s. Received: "
						+ peer.documentUpdates().stream().map(TestSync::describe).collect(Collectors.joining("; ")));
	}

	/**
	 * Applies {@code updates} to {@code text} the way a client has to, or returns
	 * {@code null} if they do not address {@code text} consistently (out of bounds,
	 * or overlapping once sorted).
	 */
	public static String tryApplyInserts(String text, TextDocumentInsert[] updates) {
		TextDocumentInsert[] sorted = updates.clone();
		Arrays.sort(sorted, Comparator.comparingInt(update -> update.startOffset));
		StringBuilder result = new StringBuilder();
		int last = 0;
		for (TextDocumentInsert update : sorted) {
			int end = update.endOffset != null ? update.endOffset : update.startOffset;
			if (update.startOffset < last || end < update.startOffset || end > text.length()) {
				return null;
			}
			result.append(text, last, update.startOffset).append(update.text != null ? update.text : "");
			last = end;
		}
		return result.append(text.substring(last)).toString();
	}

	/**
	 * Whether {@code updates} replace {@code before} as a whole instead of editing
	 * it — what a reconcile of a diverged document sends.
	 */
	public static boolean isWholeDocumentReplace(TextDocumentInsert[] updates, String before) {
		if (updates.length != 1) {
			return false;
		}
		TextDocumentInsert only = updates[0];
		int end = only.endOffset != null ? only.endOffset : only.startOffset;
		return only.startOffset == 0 && end >= before.length();
	}

	private static DocumentUpdateEvent pollForUpdate(TestPeer peer, Predicate<DocumentUpdateEvent> predicate,
			Supplier<String> failureMessage) throws Exception {
		long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(DEFAULT_TIMEOUT_SECONDS);
		do {
			List<DocumentUpdateEvent> updates = peer.documentUpdates();
			for (DocumentUpdateEvent event : updates) {
				if (predicate.test(event)) {
					return event;
				}
			}
			Thread.sleep(POLL_INTERVAL_MS);
		} while (System.nanoTime() < deadlineNanos);
		fail(failureMessage.get());
		throw new AssertionError("unreachable");
	}

	private static String describe(DocumentUpdateEvent event) {
		TextDocumentInsert[] updates = event.updates() != null ? event.updates() : new TextDocumentInsert[0];
		return event.path() + " " + Arrays.stream(updates)
				.map(update -> "[" + update.startOffset + ","
						+ (update.endOffset != null ? update.endOffset : update.startOffset) + ")=\"" + update.text
						+ "\"")
				.collect(Collectors.joining(", ", "[", "]"));
	}
}
