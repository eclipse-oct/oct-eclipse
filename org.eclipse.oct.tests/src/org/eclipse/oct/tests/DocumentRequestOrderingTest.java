/*
 * Copyright (c) 2026 TypeFox GmbH and others.
 * SPDX-License-Identifier: EPL-2.0
 */
package org.eclipse.oct.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.eclipse.jface.text.Document;
import org.eclipse.oct.editor.DocumentRegistry;
import org.eclipse.oct.editor.VersionedDocument;
import org.eclipse.oct.protocol.ApplyEditParams;
import org.eclipse.oct.protocol.ApplyEditResult;
import org.eclipse.oct.protocol.ApplyEditResultKind;
import org.eclipse.oct.protocol.DocumentBuffer;
import org.eclipse.oct.protocol.GetBufferParams;
import org.eclipse.oct.protocol.TextDocumentInsert;
import org.eclipse.oct.tests.support.RecordingDocumentSender;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * Conformance tests for {@link DocumentRegistry} — the rest of the exec
 * plan's package C. Covers the {@code openId} counter, the refCount seam, and
 * — the acceptance criterion this is named for — that {@code
 * document/applyEdit} and {@code document/getBuffer} for one document are
 * handled in the order the registry receives them.
 *
 * <p>
 * There is no concurrency here on purpose: {@link DocumentRegistry} and
 * {@link VersionedDocument} do no dispatching of their own, so calling them in
 * a given order processes them in that order by construction. What this locks
 * in is the production call sequence itself — {@code
 * OCTMessageHandler.applyEdit}/{@code getBuffer} hop onto the UI thread via
 * {@code Display.asyncExec}, whose FIFO ordering is what this suite cannot
 * exercise headlessly (there is no {@code Display} here); only the full
 * {@code org.eclipse.oct.tests.ui} integration suite does.
 */
class DocumentRequestOrderingTest {

	private RecordingDocumentSender sender;
	private DocumentRegistry registry;

	@BeforeEach
	void setUp() {
		sender = new RecordingDocumentSender();
		registry = new DocumentRegistry(sender);
	}

	@Nested
	@DisplayName("openId and refCount")
	class OpenIdAssignment {

		@Test
		@DisplayName("each opened document gets a distinct, monotonically increasing openId")
		void eachOpenDocumentGetsADistinctMonotonicOpenId() {
			VersionedDocument a = registry.open("a.txt", new Document(""));
			VersionedDocument b = registry.open("b.txt", new Document(""));

			assertNotEquals(a.openId(), b.openId());
			assertTrue(b.openId() > a.openId());
		}

		@Test
		@DisplayName("opening the same path twice returns the same document and sends document/open once")
		void openingTheSamePathTwiceReturnsTheSameDocumentAndSendsOpenOnce() {
			Document document = new Document("hi");

			VersionedDocument first = registry.open("a.txt", document);
			VersionedDocument second = registry.open("a.txt", document);

			assertSame(first, second);
			assertEquals(1, sender.opens.size());
		}

		@Test
		@DisplayName("document/close is sent only once every reference is released")
		void closeOnlySendsDocumentCloseOnceEveryReferenceIsReleased() {
			Document document = new Document("hi");
			registry.open("a.txt", document);
			registry.open("a.txt", document);

			registry.close("a.txt");
			assertTrue(sender.closes.isEmpty());

			registry.close("a.txt");
			assertEquals(1, sender.closes.size());
		}
	}

	@Nested
	@DisplayName("dispatch")
	class Dispatch {

		@Test
		@DisplayName("an unknown path answers notOpen / null without touching any document")
		void unknownPathAnswersNotOpenAndNullWithoutTouchingAnyDocument() {
			ApplyEditResult result = registry
					.applyEdit(new ApplyEditParams("missing.txt", 1, 0, new TextDocumentInsert[0]));

			assertEquals(ApplyEditResultKind.notOpen, result.result);
			assertNull(registry.getBuffer(new GetBufferParams("missing.txt", 1)));
		}

		@Test
		@DisplayName("requests for one document are applied in the order the registry receives them")
		void requestsForOneDocumentAreAppliedInTheOrderTheRegistryReceivesThem() {
			Document document = new Document("hello world");
			VersionedDocument opened = registry.open("a.txt", document);
			int openId = opened.openId();

			ApplyEditResult first = registry.applyEdit(new ApplyEditParams("a.txt", openId, 0,
					new TextDocumentInsert[] { new TextDocumentInsert(0, 5, "HI") }));
			assertEquals(ApplyEditResultKind.applied, first.result);

			// Read back between the two edits: must see exactly the first edit's
			// effect, proving the second was not applied ahead of this read.
			DocumentBuffer afterFirst = registry.getBuffer(new GetBufferParams("a.txt", openId));
			assertEquals("HI world", afterFirst.text);
			assertEquals(1, afterFirst.version);

			ApplyEditResult second = registry.applyEdit(new ApplyEditParams("a.txt", openId, 1,
					new TextDocumentInsert[] { new TextDocumentInsert(0, 2, "HELLO") }));
			assertEquals(ApplyEditResultKind.applied, second.result);

			assertEquals("HELLO world", document.get());
		}
	}

	@Nested
	@DisplayName("reopen")
	class Reopen {

		@Test
		@DisplayName("reopen mints a fresh openId, so a request still addressed to the old one is rejected")
		void reopenMintsAFreshOpenIdSoAStaleInFlightRequestIsRejected() {
			Document document = new Document("hi");
			VersionedDocument opened = registry.open("a.txt", document);
			int staleOpenId = opened.openId();

			registry.reopen("a.txt");

			ApplyEditResult stale = registry
					.applyEdit(new ApplyEditParams("a.txt", staleOpenId, 0, new TextDocumentInsert[0]));
			assertEquals(ApplyEditResultKind.notOpen, stale.result);
		}
	}
}
