/*
 * Copyright (c) 2026 TypeFox GmbH and others.
 * SPDX-License-Identifier: EPL-2.0
 */
package org.eclipse.oct.util;

/**
 * Line-ending helpers for the two places that have to reason about them at all.
 *
 * <p>Everything in between is deliberately line-ending transparent. An Eclipse
 * {@link org.eclipse.jface.text.IDocument} keeps whatever delimiter the file
 * uses, and {@code document/open} declares it once as {@code eol}; from there
 * on the service process normalizes what we report and converts what it sends
 * back, so the buffer, the offsets we report, and the text we receive all stay
 * in that one delimiter. No other code may normalize a buffer or a payload —
 * doing so silently rewrites a CRLF file to LF (see {@code docs/adr/
 * 0004-client-owned-document-versions.md}).
 */
public final class LineEndings {

	/** The only two delimiters the OCT document protocol can be told about. */
	public static final String LF = "\n";
	public static final String CRLF = "\r\n";

	private LineEndings() {
	}

	/**
	 * {@link #CRLF} if that is {@code delimiter}, {@link #LF} for anything else
	 * — including {@code null} and Eclipse's third legal delimiter {@code \r},
	 * neither of which the protocol has a representation for.
	 */
	public static String clamp(String delimiter) {
		return CRLF.equals(delimiter) ? CRLF : LF;
	}

	/**
	 * Whether {@code a} and {@code b} hold the same text, disregarding which
	 * delimiter ends their lines.
	 *
	 * <p>Used to decide whether a file someone else just saved differs from the
	 * buffer we have open on it. Comparing the two raw is not enough: both
	 * sides of that comparison have their own history (one came off a disk, the
	 * other through the sync), so they can legitimately end up with the same
	 * text under different delimiters — and "replace the buffer" is much too
	 * blunt an answer to that, since it rewrites every line of the file and
	 * reports the result to every peer as a real edit.
	 */
	public static boolean sameText(String a, String b) {
		if (a == null || b == null) {
			return a == b;
		}
		// The overwhelmingly common case, and the only one that costs nothing.
		return a.equals(b) || normalize(a).equals(normalize(b));
	}

	/**
	 * {@code text} with every {@code \r\n} and every lone {@code \r} turned
	 * into a single {@code \n}. Strictly a comparison aid — never feed the
	 * result back into a buffer or onto the wire.
	 */
	public static String normalize(String text) {
		if (text == null || text.indexOf('\r') < 0) {
			return text;
		}
		return text.replace(CRLF, LF).replace('\r', '\n');
	}
}
