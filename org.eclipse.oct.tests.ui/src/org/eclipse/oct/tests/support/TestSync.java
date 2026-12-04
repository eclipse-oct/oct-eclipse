/*
 * Copyright (c) 2026 TypeFox GmbH and others.
 * SPDX-License-Identifier: EPL-2.0
 */
package org.eclipse.oct.tests.support;

import static org.junit.jupiter.api.Assertions.fail;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

import org.eclipse.oct.protocol.FileContent;
import org.eclipse.swt.widgets.Display;

/**
 * Polling helpers for waiting out the asynchronous convergence of a peer's
 * replica of a shared document.
 *
 * <p>
 * Every wait here pumps the SWT event loop, which is not optional under the
 * PDE UI harness: the test method itself runs on the UI thread, while a peer
 * with a real {@code EditorManager} applies its inbound
 * {@code document/applyEdit} through {@code UIThread.asyncExec}. A plain
 * {@code Thread.sleep} loop would hold the very thread that work is queued
 * on, so the peer could never answer and the service process would sit out
 * its edit timeout instead.
 */
public final class TestSync {

	private static final long DEFAULT_TIMEOUT_SECONDS = 15;
	private static final long POLL_INTERVAL_MS = 50;

	private TestSync() {
	}

	/**
	 * Polls {@code awareness/getDocumentContent} on {@code peer} until it
	 * reports {@code expected}, or fails after {@link #DEFAULT_TIMEOUT_SECONDS}.
	 * This is the <em>service process's</em> view of the shared document; for
	 * what a peer actually holds in its own buffer, see
	 * {@link HeadlessDocuments#awaitText} or the editor's document.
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
			pumpAndSleep(POLL_INTERVAL_MS);
		} while (System.nanoTime() < deadlineNanos);
		fail("Document replica for '" + path + "' never synced to '" + expected + "' (last seen: '" + last + "')");
	}

	/**
	 * Lets queued UI work run, then waits {@code millis}. Bounded rather than
	 * drain-until-empty: workbench redraws can keep {@code readAndDispatch()}
	 * returning true indefinitely, which would turn a poll into a spin.
	 */
	public static void pumpAndSleep(long millis) {
		pumpUiEvents();
		try {
			Thread.sleep(millis);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException("Interrupted while waiting for a peer to converge", e);
		}
	}

	/** Runs queued {@code Display.asyncExec} work, if this is the UI thread. */
	public static void pumpUiEvents() {
		Display display = Display.getCurrent();
		if (display == null || display.isDisposed()) {
			return;
		}
		for (int i = 0; i < 100 && display.readAndDispatch(); i++) {
			// drain
		}
	}
}
