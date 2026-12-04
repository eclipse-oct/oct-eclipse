/*
 * Copyright (c) 2026 TypeFox GmbH and others.
 * SPDX-License-Identifier: EPL-2.0
 */
package org.eclipse.oct.protocol;

/**
 * Params of {@code document/didChange}. Reports a change of the client's
 * buffer, made by the user or by an applied {@code document/applyEdit}. Must
 * be sent as soon as the buffer changed, before any later message about the
 * document. {@link #version} is the version of the buffer <em>after</em> the
 * change; {@link #changes} all address the buffer as it was before any of
 * them, are sorted, and do not overlap.
 */
public class DidChangeTextDocumentParams {
	public String path;
	public int version;
	public TextDocumentInsert[] changes;

	public DidChangeTextDocumentParams() {
	}

	public DidChangeTextDocumentParams(String path, int version, TextDocumentInsert[] changes) {
		this.path = path;
		this.version = version;
		this.changes = changes;
	}
}
