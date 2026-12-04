/*
 * Copyright (c) 2026 TypeFox GmbH and others.
 * SPDX-License-Identifier: EPL-2.0
 */
package org.eclipse.oct.internal.rpc;

import java.util.concurrent.CompletableFuture;

import org.eclipse.lsp4j.jsonrpc.services.JsonRequest;
import org.eclipse.oct.protocol.CloseTextDocumentParams;
import org.eclipse.oct.protocol.DidChangeTextDocumentParams;
import org.eclipse.oct.protocol.DidChangeTextSelectionParams;
import org.eclipse.oct.protocol.FileContent;
import org.eclipse.oct.protocol.OpenTextDocumentParams;
import org.eclipse.oct.protocol.SessionData;
import org.eclipse.oct.protocol.Workspace;

/**
 * Remote interface for the OCT service process. Matches the protocol methods in
 * messages.ts (ToServiceMessages).
 */
public interface OCTService extends BaseMessageHandler.BaseRemoteInterface {

	@JsonRequest
	CompletableFuture<String> login();

	@JsonRequest(value = "room/joinRoom")
	CompletableFuture<SessionData> joinRoom(String roomId);

	@JsonRequest(value = "room/createRoom")
	CompletableFuture<SessionData> createRoom(Workspace workspace);

	@JsonRequest(value = "room/closeSession")
	CompletableFuture<Void> closeSession();

	@JsonRequest(value = "awareness/getDocumentContent")
	CompletableFuture<FileContent> getDocumentContent(String path);

	// The four document/* messages are requests rather than notifications, so
	// that a message the service process cannot handle is answered with an
	// error instead of being silently dropped — see "Document synchronization"
	// in open-collaboration-tools' service-process Readme. The client does not
	// need to wait for the answer before sending the next message.

	@JsonRequest(value = "document/open")
	CompletableFuture<Void> openTextDocument(OpenTextDocumentParams params);

	@JsonRequest(value = "document/close")
	CompletableFuture<Void> closeTextDocument(CloseTextDocumentParams params);

	@JsonRequest(value = "document/didChange")
	CompletableFuture<Void> didChangeTextDocument(DidChangeTextDocumentParams params);

	@JsonRequest(value = "document/didChangeSelection")
	CompletableFuture<Void> didChangeTextSelection(DidChangeTextSelectionParams params);
}
