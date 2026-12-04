/*
 * Copyright (c) 2026 TypeFox GmbH and others.
 * SPDX-License-Identifier: EPL-2.0
 */
package org.eclipse.oct.protocol;

/**
 * The answer to inbound {@code document/getBuffer}: the content and version
 * of the client's buffer, reflecting every {@code document/applyEdit} the
 * client received before it. {@code null} if the document is not open under
 * the requested {@code openId}.
 */
public class DocumentBuffer {
	public String text;
	public int version;

	public DocumentBuffer() {
	}

	public DocumentBuffer(String text, int version) {
		this.text = text;
		this.version = version;
	}
}
