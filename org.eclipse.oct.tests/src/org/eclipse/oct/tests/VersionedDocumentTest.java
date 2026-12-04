/*
 * Copyright (c) 2026 TypeFox GmbH and others.
 * SPDX-License-Identifier: EPL-2.0
 */
package org.eclipse.oct.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.eclipse.jface.text.BadLocationException;
import org.eclipse.jface.text.Document;
import org.eclipse.oct.editor.VersionedDocument;
import org.eclipse.oct.protocol.ApplyEditParams;
import org.eclipse.oct.protocol.ApplyEditResult;
import org.eclipse.oct.protocol.ApplyEditResultKind;
import org.eclipse.oct.protocol.ClientTextSelection;
import org.eclipse.oct.protocol.DidChangeTextDocumentParams;
import org.eclipse.oct.protocol.DocumentBuffer;
import org.eclipse.oct.protocol.GetBufferParams;
import org.eclipse.oct.protocol.OpenTextDocumentParams;
import org.eclipse.oct.protocol.TextDocumentInsert;
import org.eclipse.oct.tests.support.RecordingDocumentSender;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * Conformance tests for {@link VersionedDocument} — the exec plan's package C
 * — against a plain {@link Document} and a {@link RecordingDocumentSender},
 * with no OSGi framework and no workbench.
 */
class VersionedDocumentTest {

	private static final String PATH = "a/b.txt";
	private static final int OPEN_ID = 1;

	private RecordingDocumentSender sender;
	private Document document;
	private VersionedDocument versionedDocument;

	@BeforeEach
	void setUp() {
		sender = new RecordingDocumentSender();
		document = new Document("hello world");
		versionedDocument = new VersionedDocument(PATH, document, sender, OPEN_ID);
	}

	@Nested
	@DisplayName("open")
	class Open {

		@Test
		@DisplayName("sends version 0 and the current buffer")
		void sendsVersionZeroAndCurrentBuffer() {
			versionedDocument.open();

			assertEquals(1, sender.opens.size());
			OpenTextDocumentParams params = sender.opens.get(0);
			assertEquals(PATH, params.path);
			assertEquals(OPEN_ID, params.openId);
			assertEquals(0, params.version);
			assertEquals("hello world", params.text);
		}

		@Test
		@DisplayName("attaches the listener, so a later edit is reported")
		void attachesListenerSoLaterEditsAreReported() throws BadLocationException {
			versionedDocument.open();

			document.replace(0, 0, "X");

			assertEquals(1, sender.didChanges.size());
		}
	}

	@Nested
	@DisplayName("a user edit (documentChanged)")
	class UserEdits {

		@BeforeEach
		void openFirst() {
			versionedDocument.open();
		}

		@Test
		@DisplayName("bumps the version by exactly one per change")
		void bumpsVersionByExactlyOnePerChange() throws BadLocationException {
			document.replace(0, 0, "X");
			assertEquals(1, versionedDocument.version());

			document.replace(0, 1, "YZ");
			assertEquals(2, versionedDocument.version());

			assertEquals(2, sender.didChanges.size());
		}

		@Test
		@DisplayName("reports the exact offsets and text, at the new version")
		void reportsTheExactOffsetsAndText() throws BadLocationException {
			document.replace(5, 1, "_"); // "hello world"[5] is the space

			DidChangeTextDocumentParams params = sender.didChanges.get(0);
			assertEquals(1, params.version);
			assertEquals(1, params.changes.length);
			assertEquals(5, params.changes[0].startOffset);
			assertEquals(6, params.changes[0].endOffset);
			assertEquals("_", params.changes[0].text);
		}
	}

	@Nested
	@DisplayName("document/applyEdit")
	class ApplyEdit {

		@BeforeEach
		void openFirst() {
			versionedDocument.open();
		}

		@Test
		@DisplayName("applies at the current version and answers applied")
		void appliesAtCurrentVersionAndAnswersApplied() {
			ApplyEditResult result = versionedDocument.applyEdit(new ApplyEditParams(PATH, OPEN_ID, 0,
					new TextDocumentInsert[] { new TextDocumentInsert(0, 5, "HELLO") }));

			assertEquals(ApplyEditResultKind.applied, result.result);
			assertEquals("HELLO world", document.get());
			assertEquals(1, versionedDocument.version());
		}

		@Test
		@DisplayName("sends exactly one didChange for the whole batch, before returning")
		void sendsExactlyOneDidChangeForTheWholeBatchBeforeReturning() {
			TextDocumentInsert[] changes = { new TextDocumentInsert(0, 5, "HELLO"),
					new TextDocumentInsert(6, 11, "WORLD") };

			ApplyEditResult result = versionedDocument
					.applyEdit(new ApplyEditParams(PATH, OPEN_ID, 0, changes));

			// "Before returning": applyEdit is synchronous, so this already proves
			// it — the didChange is recorded by the time this assertion runs.
			assertEquals(ApplyEditResultKind.applied, result.result);
			assertEquals(1, sender.didChanges.size());
			DidChangeTextDocumentParams sent = sender.didChanges.get(0);
			assertEquals(1, sent.version);
			assertEquals(2, sent.changes.length);
		}

		@Test
		@DisplayName("applies back to front, so an earlier offset is unaffected by a later shrink/grow")
		void appliesBackToFrontSoEarlierOffsetsStayValid() {
			// Applying (0,5) first would shift "world" left by 3, so (6,11) would
			// then address the wrong region unless applied back-to-front first.
			TextDocumentInsert[] changes = { new TextDocumentInsert(0, 5, "HI"),
					new TextDocumentInsert(6, 11, "EARTH") };

			versionedDocument.applyEdit(new ApplyEditParams(PATH, OPEN_ID, 0, changes));

			assertEquals("HI EARTH", document.get());
		}

		@Test
		@DisplayName("a stale baseVersion is rejected, leaving the buffer byte-identical")
		void staleBaseVersionIsRejectedWithoutMutation() throws BadLocationException {
			document.replace(0, 0, "X"); // a real user edit bumps the version to 1

			ApplyEditResult result = versionedDocument.applyEdit(new ApplyEditParams(PATH, OPEN_ID, 0,
					new TextDocumentInsert[] { new TextDocumentInsert(0, 1, "Y") }));

			assertEquals(ApplyEditResultKind.outdated, result.result);
			assertEquals("Xhello world", document.get());
			assertEquals(1, versionedDocument.version());
			// Only the user's own edit was ever reported — nothing for the rejection.
			assertEquals(1, sender.didChanges.size());
		}

		@Test
		@DisplayName("a stale openId is rejected as notOpen")
		void wrongOpenIdIsRejectedAsNotOpen() {
			ApplyEditResult result = versionedDocument.applyEdit(new ApplyEditParams(PATH, OPEN_ID + 1, 0,
					new TextDocumentInsert[] { new TextDocumentInsert(0, 1, "Y") }));

			assertEquals(ApplyEditResultKind.notOpen, result.result);
			assertEquals("hello world", document.get());
		}

		@Test
		@DisplayName("an out-of-bounds change is rejected, not clamped")
		void outOfBoundsChangeIsRejectedNotClamped() {
			ApplyEditResult result = versionedDocument.applyEdit(
					new ApplyEditParams(PATH, OPEN_ID, 0, new TextDocumentInsert[] { new TextDocumentInsert(0, 999, "Y") }));

			assertEquals(ApplyEditResultKind.outdated, result.result);
			assertEquals("hello world", document.get());
		}

		@Test
		@DisplayName("overlapping changes in one batch are rejected")
		void overlappingChangesAreRejected() {
			TextDocumentInsert[] changes = { new TextDocumentInsert(0, 6, "A"), new TextDocumentInsert(3, 8, "B") };

			ApplyEditResult result = versionedDocument.applyEdit(new ApplyEditParams(PATH, OPEN_ID, 0, changes));

			assertEquals(ApplyEditResultKind.outdated, result.result);
			assertEquals("hello world", document.get());
		}
	}

	@Nested
	@DisplayName("document/getBuffer")
	class GetBuffer {

		@BeforeEach
		void openFirst() {
			versionedDocument.open();
		}

		@Test
		@DisplayName("returns the current text and version")
		void returnsCurrentTextAndVersion() throws BadLocationException {
			document.replace(0, 0, "X");

			DocumentBuffer buffer = versionedDocument.getBuffer(new GetBufferParams(PATH, OPEN_ID));

			assertEquals("Xhello world", buffer.text);
			assertEquals(1, buffer.version);
		}

		@Test
		@DisplayName("returns null for a stale openId")
		void returnsNullForWrongOpenId() {
			assertNull(versionedDocument.getBuffer(new GetBufferParams(PATH, OPEN_ID + 1)));
		}
	}

	/**
	 * The exec plan's package F. Nothing between the buffer and the wire may
	 * normalize line endings: the delimiter is declared once at
	 * {@code document/open} and the service process converts in both directions
	 * from there, so a {@code \r\n} buffer must stay {@code \r\n} throughout —
	 * and its offsets must keep counting a {@code \r\n} as the two UTF-16 units
	 * it is.
	 */
	@Nested
	@DisplayName("a CRLF buffer")
	class CrlfBuffers {

		private static final String CRLF_TEXT = "one\r\ntwo\r\nthree";

		@BeforeEach
		void useCrlfDocument() {
			document = new Document(CRLF_TEXT);
			versionedDocument = new VersionedDocument(PATH, document, sender, OPEN_ID);
		}

		@Test
		@DisplayName("declares eol=\\r\\n at open and sends its text unnormalized")
		void declaresCrlfAndSendsTextRaw() {
			versionedDocument.open();

			OpenTextDocumentParams params = sender.opens.get(0);
			assertEquals("\r\n", params.eol);
			assertEquals(CRLF_TEXT, params.text);
		}

		@Test
		@DisplayName("reports a user edit at raw buffer offsets, counting \\r\\n as two")
		void reportsRawOffsets() throws BadLocationException {
			versionedDocument.open();

			document.replace(10, 0, "X"); // "one\r\ntwo\r\n" is 10 units, so this is before "three"

			TextDocumentInsert sent = sender.didChanges.get(0).changes[0];
			assertEquals(10, sent.startOffset);
			assertEquals("one\r\ntwo\r\nXthree", document.get());
		}

		@Test
		@DisplayName("applies an inbound \\r\\n verbatim instead of normalizing it")
		void appliesInboundCrlfVerbatim() {
			versionedDocument.open();

			// What the service process sends for a client that declared \r\n: it
			// converted the shared document's \n back to our delimiter already.
			ApplyEditResult result = versionedDocument.applyEdit(new ApplyEditParams(PATH, OPEN_ID, 0,
					new TextDocumentInsert[] { new TextDocumentInsert(15, 15, "\r\nfour") }));

			assertEquals(ApplyEditResultKind.applied, result.result);
			assertEquals("one\r\ntwo\r\nthree\r\nfour", document.get());
			// And is echoed back raw, so the mirror stays byte-identical to us.
			assertEquals("\r\nfour", sender.didChanges.get(0).changes[0].text);
		}

		@Test
		@DisplayName("answers getBuffer with the raw CRLF text")
		void getBufferReturnsRawText() {
			versionedDocument.open();

			DocumentBuffer buffer = versionedDocument.getBuffer(new GetBufferParams(PATH, OPEN_ID));

			assertEquals(CRLF_TEXT, buffer.text);
		}
	}

	@Nested
	@DisplayName("document/didChangeSelection")
	class Selection {

		@BeforeEach
		void openFirst() {
			versionedDocument.open();
		}

		@Test
		@DisplayName("sends the current version together with the selection")
		void sendsCurrentVersionWithTheSelection() throws BadLocationException {
			document.replace(0, 0, "X");

			versionedDocument.sendSelection(new ClientTextSelection[] { new ClientTextSelection("self", 1, 1, false) });

			assertEquals(1, sender.didChangeSelections.size());
			assertEquals(1, sender.didChangeSelections.get(0).version);
		}
	}

	@Nested
	@DisplayName("detach and reopen")
	class DetachAndReopen {

		@Test
		@DisplayName("a failed document/open detaches the document")
		void aFailedOpenDetachesTheDocument() {
			sender.failNextOpen();

			versionedDocument.open();

			assertTrue(versionedDocument.isDetached());
		}

		@Test
		@DisplayName("a detached document stops reporting local edits and selections")
		void detachedDocumentIgnoresLocalEditsAndSelections() throws BadLocationException {
			sender.failNextOpen();
			versionedDocument.open();
			sender.didChanges.clear();

			document.replace(0, 0, "X");
			versionedDocument.sendSelection(new ClientTextSelection[0]);

			assertTrue(sender.didChanges.isEmpty());
			assertTrue(sender.didChangeSelections.isEmpty());
		}

		@Test
		@DisplayName("a detached document answers notOpen / null to inbound requests")
		void detachedDocumentAnswersNotOpenAndNullToInboundRequests() {
			sender.failNextOpen();
			versionedDocument.open();

			ApplyEditResult result = versionedDocument
					.applyEdit(new ApplyEditParams(PATH, OPEN_ID, 0, new TextDocumentInsert[0]));

			assertEquals(ApplyEditResultKind.notOpen, result.result);
			assertNull(versionedDocument.getBuffer(new GetBufferParams(PATH, OPEN_ID)));
		}

		@Test
		@DisplayName("reopen resumes under a new openId, without resetting the version")
		void reopenResumesUnderANewOpenIdWithoutResettingVersion() throws BadLocationException {
			versionedDocument.open();
			document.replace(0, 0, "X"); // version -> 1, reported fine

			sender.failNextDidChange();
			document.replace(0, 0, "Y"); // version -> 2, but its own didChange fails -> detaches
			assertTrue(versionedDocument.isDetached());

			versionedDocument.reopen(OPEN_ID + 1);

			assertFalse(versionedDocument.isDetached());
			assertEquals(OPEN_ID + 1, versionedDocument.openId());
			assertEquals(2, versionedDocument.version());
			OpenTextDocumentParams reopenParams = sender.opens.get(sender.opens.size() - 1);
			assertEquals(2, reopenParams.version);

			// A request still addressed to the old opening must not be honored.
			ApplyEditResult stale = versionedDocument
					.applyEdit(new ApplyEditParams(PATH, OPEN_ID, 2, new TextDocumentInsert[0]));
			assertEquals(ApplyEditResultKind.notOpen, stale.result);
		}
	}

	@Nested
	@DisplayName("close")
	class Close {

		@Test
		@DisplayName("removes the listener and sends document/close")
		void removesTheListenerAndSendsClose() throws BadLocationException {
			versionedDocument.open();

			versionedDocument.close();

			assertEquals(1, sender.closes.size());
			document.replace(0, 0, "X"); // must not be reported anymore
			assertTrue(sender.didChanges.isEmpty());
		}
	}
}
