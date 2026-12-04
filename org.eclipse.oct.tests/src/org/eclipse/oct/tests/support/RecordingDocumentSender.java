/*
 * Copyright (c) 2026 TypeFox GmbH and others.
 * SPDX-License-Identifier: EPL-2.0
 */
package org.eclipse.oct.tests.support;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;

import org.eclipse.oct.editor.VersionedDocument.DocumentSender;
import org.eclipse.oct.protocol.CloseTextDocumentParams;
import org.eclipse.oct.protocol.DidChangeTextDocumentParams;
import org.eclipse.oct.protocol.DidChangeTextSelectionParams;
import org.eclipse.oct.protocol.OpenTextDocumentParams;

/**
 * Records every {@code document/*} message a {@link
 * org.eclipse.oct.editor.VersionedDocument} sends, in order, so headless
 * tests can assert on it directly instead of needing a real service process.
 * {@link #failNextOpen()} / {@link #failNextDidChange()} arm the next call to
 * answer exceptionally once, to exercise detach without a real transport
 * failure.
 */
public class RecordingDocumentSender implements DocumentSender {

	public final List<OpenTextDocumentParams> opens = new CopyOnWriteArrayList<>();
	public final List<CloseTextDocumentParams> closes = new CopyOnWriteArrayList<>();
	public final List<DidChangeTextDocumentParams> didChanges = new CopyOnWriteArrayList<>();
	public final List<DidChangeTextSelectionParams> didChangeSelections = new CopyOnWriteArrayList<>();

	private volatile boolean failNextOpen;
	private volatile boolean failNextDidChange;

	public void failNextOpen() {
		failNextOpen = true;
	}

	public void failNextDidChange() {
		failNextDidChange = true;
	}

	@Override
	public CompletableFuture<Void> open(OpenTextDocumentParams params) {
		opens.add(params);
		if (failNextOpen) {
			failNextOpen = false;
			return failed();
		}
		return CompletableFuture.completedFuture(null);
	}

	@Override
	public CompletableFuture<Void> close(CloseTextDocumentParams params) {
		closes.add(params);
		return CompletableFuture.completedFuture(null);
	}

	@Override
	public CompletableFuture<Void> didChange(DidChangeTextDocumentParams params) {
		didChanges.add(params);
		if (failNextDidChange) {
			failNextDidChange = false;
			return failed();
		}
		return CompletableFuture.completedFuture(null);
	}

	@Override
	public CompletableFuture<Void> didChangeSelection(DidChangeTextSelectionParams params) {
		didChangeSelections.add(params);
		return CompletableFuture.completedFuture(null);
	}

	private static CompletableFuture<Void> failed() {
		CompletableFuture<Void> result = new CompletableFuture<>();
		result.completeExceptionally(new RuntimeException("simulated transport failure"));
		return result;
	}
}
