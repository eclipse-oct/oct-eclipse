/*
 * Copyright (c) 2026 TypeFox GmbH and others.
 * SPDX-License-Identifier: EPL-2.0
 */
package org.eclipse.oct.protocol;

/**
 * Params of inbound {@code document/applyEdit}. All changes address the
 * buffer at {@link #baseVersion} as it was before any of them, sorted and not
 * overlapping. Applied only if the buffer's current version equals
 * {@link #baseVersion}, and only for the {@link #openId} of the document's
 * current opening.
 */
public class ApplyEditParams {
	public String path;
	public int openId;
	public int baseVersion;
	public TextDocumentInsert[] changes;

	public ApplyEditParams() {
	}

	public ApplyEditParams(String path, int openId, int baseVersion, TextDocumentInsert[] changes) {
		this.path = path;
		this.openId = openId;
		this.baseVersion = baseVersion;
		this.changes = changes;
	}
}
