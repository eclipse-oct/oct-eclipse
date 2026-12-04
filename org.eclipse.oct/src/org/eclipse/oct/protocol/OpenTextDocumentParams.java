/*
 * Copyright (c) 2026 TypeFox GmbH and others.
 * SPDX-License-Identifier: EPL-2.0
 */
package org.eclipse.oct.protocol;

/**
 * Params of {@code document/open}. Starts the versioned synchronization of a
 * document; opening a path that is already open replaces it, as if it was
 * closed first.
 */
public class OpenTextDocumentParams {
	public String path;
	public int openId;
	public String text;
	public int version;
	public String eol;

	public OpenTextDocumentParams() {
	}

	public OpenTextDocumentParams(String path, int openId, String text, int version, String eol) {
		this.path = path;
		this.openId = openId;
		this.text = text;
		this.version = version;
		this.eol = eol;
	}
}
