/*
 * Copyright (c) 2026 TypeFox GmbH and others.
 * SPDX-License-Identifier: EPL-2.0
 */
package org.eclipse.oct.protocol;

/**
 * The answer to inbound {@code document/applyEdit}.
 */
public class ApplyEditResult {
	public ApplyEditResultKind result;

	public ApplyEditResult() {
	}

	public ApplyEditResult(ApplyEditResultKind result) {
		this.result = result;
	}
}
