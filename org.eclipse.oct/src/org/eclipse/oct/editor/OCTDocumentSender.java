/*
 * Copyright (c) 2026 TypeFox GmbH and others.
 * SPDX-License-Identifier: EPL-2.0
 */
package org.eclipse.oct.editor;

import java.util.concurrent.CompletableFuture;

import org.eclipse.oct.internal.rpc.OCTService;
import org.eclipse.oct.protocol.CloseTextDocumentParams;
import org.eclipse.oct.protocol.DidChangeTextDocumentParams;
import org.eclipse.oct.protocol.DidChangeTextSelectionParams;
import org.eclipse.oct.protocol.OpenTextDocumentParams;

/**
 * Sends the {@code document/*} messages over the real {@link OCTService}
 * connection. A thin pass-through: {@link VersionedDocument} is the one place
 * that reacts to a failed send (it detaches and logs), so this adapter does
 * not also log.
 */
public class OCTDocumentSender implements VersionedDocument.DocumentSender {

	private final OCTService remoteService;

	public OCTDocumentSender(OCTService remoteService) {
		this.remoteService = remoteService;
	}

	@Override
	public CompletableFuture<Void> open(OpenTextDocumentParams params) {
		return remoteService.openTextDocument(params);
	}

	@Override
	public CompletableFuture<Void> close(CloseTextDocumentParams params) {
		return remoteService.closeTextDocument(params);
	}

	@Override
	public CompletableFuture<Void> didChange(DidChangeTextDocumentParams params) {
		return remoteService.didChangeTextDocument(params);
	}

	@Override
	public CompletableFuture<Void> didChangeSelection(DidChangeTextSelectionParams params) {
		return remoteService.didChangeTextSelection(params);
	}
}
