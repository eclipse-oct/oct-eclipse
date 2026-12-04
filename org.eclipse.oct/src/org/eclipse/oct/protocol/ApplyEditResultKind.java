/*
 * Copyright (c) 2026 TypeFox GmbH and others.
 * SPDX-License-Identifier: EPL-2.0
 */
package org.eclipse.oct.protocol;

/**
 * The outcome of an inbound {@code document/applyEdit}. Constant names are
 * lowercase, matching the wire's string literals verbatim ({@code "applied"},
 * {@code "outdated"}, {@code "notOpen"}) — Gson's default enum handling
 * serializes via {@link Enum#name()}, so this needs no custom adapter.
 */
public enum ApplyEditResultKind {
	applied, outdated, notOpen
}
