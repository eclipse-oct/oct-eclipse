/*
 * Copyright (c) 2026 TypeFox GmbH and others.
 * SPDX-License-Identifier: EPL-2.0
 */
package org.eclipse.oct.tests;

import static org.eclipse.oct.tests.support.TestSync.awaitDocumentContent;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.TimeUnit;

import org.eclipse.core.resources.IProject;
import org.eclipse.oct.protocol.ApplyEditParams;
import org.eclipse.oct.protocol.ClientTextSelection;
import org.eclipse.oct.protocol.SessionData;
import org.eclipse.oct.protocol.Workspace;
import org.eclipse.oct.tests.support.EclipseTestProjects;
import org.eclipse.oct.tests.support.OctTestServer;
import org.eclipse.oct.tests.support.TestOCTMessageHandler;
import org.eclipse.oct.tests.support.TestPeer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestInstance.Lifecycle;

/**
 * Smoke test for the versioned document protocol over the real transport:
 * both peers run the production {@code VersionedDocument} stack (headlessly,
 * see {@code TestPeer.documents()}) against a real service process and OCT
 * server, so {@code document/open}, {@code document/didChange},
 * {@code document/applyEdit} and {@code awareness/updateTextSelection} are
 * exercised end to end rather than as single-process unit tests
 * ({@code VersionedDocumentTest} in {@code org.eclipse.oct.tests} covers the
 * conformance rules themselves).
 *
 * <p>
 * Every test here also asserts what must <em>not</em> happen: no
 * {@code document/getBuffer} and no {@code error}. The service process only
 * sends {@code getBuffer} to recover a client whose buffer it can no longer
 * follow, so one arriving means this plugin broke a protocol rule — the kind
 * of failure that otherwise still converges the content and hides itself.
 */
@TestInstance(Lifecycle.PER_CLASS)
class DocumentProtocolSmokeTest {

	private static final String SEED_CONTENT = "HELLO WORLD!";

	private String serverUrl;
	private TestPeer host;
	private TestPeer guest;
	private IProject hostProject;
	private String path;

	@BeforeAll
	void startServer() {
		serverUrl = OctTestServer.ensureStarted().serverUrl();
	}

	@BeforeEach
	void establishSession() throws Exception {
		hostProject = EclipseTestProjects.createProject("document-protocol-host");
		EclipseTestProjects.writeFile(hostProject, "test.txt", SEED_CONTENT);
		path = hostProject.getName() + "/test.txt";

		host = new TestPeer(serverUrl, "host", TestPeer.Role.HOST);
		guest = new TestPeer(serverUrl, "guest", TestPeer.Role.GUEST);

		SessionData hostSession = host.createRoom(hostProject,
				new Workspace(hostProject.getName(), new String[] { hostProject.getName() }));
		guest.joinRoom(hostSession.roomId);
		guest.awaitInit(30, TimeUnit.SECONDS);
	}

	@AfterEach
	void closeSession() {
		if (guest != null) {
			guest.close();
		}
		if (host != null) {
			host.close();
		}
		EclipseTestProjects.deleteProject(hostProject);
	}

	@Test
	@DisplayName("a guest opening a path the host never opened receives the host's file content")
	void guestOpenConvergesOnTheHostsFileContent() throws Exception {
		// Nothing opens this path on the host: the guest's document/open is what
		// makes the host's service process seed the shared text from its own file
		// (upstream editor.onOpen -> seedFromOwnFile).
		guest.documents().open(path, "");

		guest.documents().awaitText(path, SEED_CONTENT);
		assertNoRecovery();
	}

	@Test
	@DisplayName("an edit in the guest's buffer reaches the host")
	void guestEditsReachTheHost() throws Exception {
		guest.documents().open(path, "");
		guest.documents().awaitText(path, SEED_CONTENT);
		host.documents().open(path, SEED_CONTENT);

		guest.documents().edit(path, 5, 0, " NEW");

		host.documents().awaitText(path, "HELLO NEW WORLD!");
		assertNoRecovery();
	}

	@Test
	@DisplayName("an edit in the host's buffer reaches the guest (reverse direction)")
	void hostEditsReachTheGuest() throws Exception {
		host.documents().open(path, SEED_CONTENT);
		guest.documents().open(path, "");
		guest.documents().awaitText(path, SEED_CONTENT);

		host.documents().edit(path, 0, 0, ">> ");

		guest.documents().awaitText(path, ">> " + SEED_CONTENT);
		assertNoRecovery();
	}

	@Test
	@DisplayName("an applied edit is reported back as exactly one didChange at the next version")
	void appliedEditIsReportedBackOnce() throws Exception {
		host.documents().open(path, SEED_CONTENT);
		guest.documents().open(path, "");
		guest.documents().awaitText(path, SEED_CONTENT);

		int didChangesBefore = guest.documents().didChanges().size();
		int versionBefore = guest.documents().version(path);

		host.documents().edit(path, 0, 0, ">> ");
		guest.documents().awaitText(path, ">> " + SEED_CONTENT);

		assertEquals(didChangesBefore + 1, guest.documents().didChanges().size(),
				"an applied edit must be reported as exactly one document/didChange");
		assertEquals(versionBefore + 1, guest.documents().version(path),
				"...at exactly one version above the one it was applied at");
		ApplyEditParams applied = guest.applyEdits().get(guest.applyEdits().size() - 1);
		assertEquals(versionBefore, applied.baseVersion, "the edit addressed the version the guest held");
		assertNoRecovery();
	}

	@Test
	@DisplayName("selection updates from the guest are received by the host")
	void selectionUpdatesReachHost() throws Exception {
		host.documents().open(path, SEED_CONTENT);
		guest.documents().open(path, "");
		// The offsets of a selection are read together with the version they
		// address, so report it only once the buffer has settled — a selection
		// against an older version is held back by the service process until the
		// mirror catches up, and dropped if it never does.
		guest.documents().awaitText(path, SEED_CONTENT);

		guest.documents().sendSelection(path, new ClientTextSelection[] { new ClientTextSelection("self", 0, 5, false) });

		TestOCTMessageHandler.TextSelectionEvent received = host.firstTextSelection().get(15, TimeUnit.SECONDS);
		assertNotNull(received, "host must receive the guest's text selection");
		assertEquals(path, received.path(), "path is echoed verbatim (no conversion at this layer)");
		assertNotNull(received.selections());
		assertTrue(received.selections().length >= 1, "at least one selection was expected");
		assertNoRecovery();
	}

	@Test
	@DisplayName("the service process's own view of the document matches what the peers hold")
	void sharedDocumentMatchesThePeerBuffers() throws Exception {
		host.documents().open(path, SEED_CONTENT);
		guest.documents().open(path, "");
		guest.documents().awaitText(path, SEED_CONTENT);

		guest.documents().edit(path, 5, 0, " NEW");
		host.documents().awaitText(path, "HELLO NEW WORLD!");

		awaitDocumentContent(host, path, "HELLO NEW WORLD!");
		awaitDocumentContent(guest, path, "HELLO NEW WORLD!");
		assertNoRecovery();
	}

	// ---------------------------------------------------------------

	/**
	 * Neither peer was asked for its buffer and neither was told about an
	 * internal failure — i.e. the content converged because the protocol was
	 * followed, not because the service process recovered from a mismatch.
	 */
	private void assertNoRecovery() {
		assertTrue(guest.getBuffers().isEmpty(), "guest needed buffer recovery: " + guest.getBuffers().size()
				+ " document/getBuffer request(s) — the client broke a protocol rule");
		assertTrue(host.getBuffers().isEmpty(), "host needed buffer recovery: " + host.getBuffers().size()
				+ " document/getBuffer request(s) — the client broke a protocol rule");
		assertTrue(guest.errors().isEmpty(), "service process reported an error to the guest: " + describe(guest));
		assertTrue(host.errors().isEmpty(), "service process reported an error to the host: " + describe(host));
		assertFalse(guest.documents().isDetached(path), "the guest's document detached, see the log for the failed send");
	}

	private static String describe(TestPeer peer) {
		return peer.errors().stream().map(error -> error.message).toList().toString();
	}
}
