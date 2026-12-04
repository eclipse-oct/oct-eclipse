/*
 * Copyright (c) 2026 TypeFox GmbH and others.
 * SPDX-License-Identifier: EPL-2.0
 */
package org.eclipse.oct.protocol;

/**
 * Payload of the inbound {@code error} notification: a service-process-side
 * failure that has no request to carry it, e.g. a rejected notification or a
 * recovery the service process gave up on.
 */
public class InternalError {
	public String message;
	public String stack;

	public InternalError() {
	}

	public InternalError(String message, String stack) {
		this.message = message;
		this.stack = stack;
	}
}
