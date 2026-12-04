/*
 * Copyright (c) 2026 TypeFox GmbH and others.
 * SPDX-License-Identifier: EPL-2.0
 */
package org.eclipse.oct.protocol;

/**
 * Params of {@code document/didChangeSelection}. {@link #version} is the
 * version of the buffer the offsets in {@link #selections} address; read both
 * together, at a moment when every change of the buffer has been reported.
 */
public class DidChangeTextSelectionParams {
	public String path;
	public int version;
	public ClientTextSelection[] selections;

	public DidChangeTextSelectionParams() {
	}

	public DidChangeTextSelectionParams(String path, int version, ClientTextSelection[] selections) {
		this.path = path;
		this.version = version;
		this.selections = selections;
	}
}
