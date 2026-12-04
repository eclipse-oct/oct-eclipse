/*
 * Copyright (c) 2026 TypeFox GmbH and others.
 * SPDX-License-Identifier: EPL-2.0
 */
package org.eclipse.oct.protocol;

/**
 * Params of {@code document/close}. Stops the synchronization of a document;
 * its pending edit, if any, is abandoned.
 */
public class CloseTextDocumentParams {
	public String path;

	public CloseTextDocumentParams() {
	}

	public CloseTextDocumentParams(String path) {
		this.path = path;
	}
}
