/*
 * Copyright (c) 2026 TypeFox GmbH and others.
 * SPDX-License-Identifier: EPL-2.0
 */
package org.eclipse.oct.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.eclipse.oct.util.LineEndings;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * The exec plan's package F. {@link LineEndings#sameText} is what decides
 * whether a file a peer just saved really differs from the buffer we have open
 * on it — get it wrong and every save of a CRLF file rewrites that whole buffer
 * to LF and reports the conversion to every peer as a genuine edit.
 */
class LineEndingsTest {

	@Nested
	@DisplayName("clamp")
	class Clamp {

		@Test
		@DisplayName("passes \\r\\n through and maps everything else to \\n")
		void passesCrlfThroughAndMapsTheRestToLf() {
			assertEquals("\r\n", LineEndings.clamp("\r\n"));
			assertEquals("\n", LineEndings.clamp("\n"));
			// Eclipse's third legal delimiter; the protocol cannot express it.
			assertEquals("\n", LineEndings.clamp("\r"));
			assertEquals("\n", LineEndings.clamp(null));
		}
	}

	@Nested
	@DisplayName("sameText")
	class SameText {

		@Test
		@DisplayName("sees the same lines under different delimiters as unchanged")
		void sameLinesUnderDifferentDelimitersAreUnchanged() {
			assertTrue(LineEndings.sameText("a\r\nb", "a\nb"));
			assertTrue(LineEndings.sameText("a\rb", "a\nb"));
			assertTrue(LineEndings.sameText("a\r\nb\nc", "a\nb\r\nc"));
		}

		@Test
		@DisplayName("still sees a real difference in the text itself")
		void realDifferencesAreStillSeen() {
			assertFalse(LineEndings.sameText("a\r\nb", "a\r\nB"));
			assertFalse(LineEndings.sameText("a\r\nb", "a\r\nb\r\nc"));
			// A \r\n that became two blank-separated lines is a real change, not
			// a delimiter swap — normalizing must not collapse it into one.
			assertFalse(LineEndings.sameText("a\r\nb", "a\n\nb"));
		}

		@Test
		@DisplayName("handles null like equals does")
		void handlesNull() {
			assertTrue(LineEndings.sameText(null, null));
			assertFalse(LineEndings.sameText(null, ""));
			assertFalse(LineEndings.sameText("", null));
		}
	}

	@Nested
	@DisplayName("normalize")
	class Normalize {

		@Test
		@DisplayName("turns every delimiter into a single \\n")
		void turnsEveryDelimiterIntoOneLf() {
			assertEquals("a\nb\nc", LineEndings.normalize("a\r\nb\rc"));
		}

		@Test
		@DisplayName("returns a \\r-free string unchanged, without copying it")
		void returnsCarriageReturnFreeTextUnchanged() {
			String text = "a\nb";
			assertSame(text, LineEndings.normalize(text));
		}
	}
}
