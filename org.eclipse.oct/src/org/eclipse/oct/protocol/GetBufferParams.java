/*
 * Copyright (c) 2026 TypeFox GmbH and others.
 * SPDX-License-Identifier: EPL-2.0
 */
package org.eclipse.oct.protocol;

/**
 * Params of inbound {@code document/getBuffer}. Only used to recover from a
 * client that broke the protocol or stopped answering.
 */
public class GetBufferParams {
	public String path;
	public int openId;

	public GetBufferParams() {
	}

	public GetBufferParams(String path, int openId) {
		this.path = path;
		this.openId = openId;
	}
}
