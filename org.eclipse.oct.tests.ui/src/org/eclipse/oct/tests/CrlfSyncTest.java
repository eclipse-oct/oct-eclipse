/*
 * Copyright (c) 2026 TypeFox GmbH and others.
 * SPDX-License-Identifier: EPL-2.0
 */
package org.eclipse.oct.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.eclipse.core.resources.IFile;
import org.eclipse.core.resources.IProject;
import org.eclipse.jface.text.IDocument;
import org.eclipse.oct.protocol.SessionData;
import org.eclipse.oct.protocol.Workspace;
import org.eclipse.oct.tests.support.EclipseTestProjects;
import org.eclipse.oct.tests.support.OctTestServer;
import org.eclipse.oct.tests.support.TestPeer;
import org.eclipse.oct.tests.support.TestSync;
import org.eclipse.oct.util.OctPaths;
import org.eclipse.swt.widgets.Display;
import org.eclipse.ui.IEditorPart;
import org.eclipse.ui.IWorkbenchPage;
import org.eclipse.ui.PlatformUI;
import org.eclipse.ui.ide.IDE;
import org.eclipse.ui.texteditor.ITextEditor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestInstance.Lifecycle;

/**
 * The exec plan's package F, verified against a real service process: a file
 * whose lines end in {@code \r\n} must still end in {@code \r\n} after it has
 * been through the sync and through a save another peer triggered.
 *
 * <p>The delimiter is declared once per peer at {@code document/open} and the
 * service process converts in both directions from there, so this is also the
 * only test in which the two peers legitimately hold <em>different</em> text
 * for the same document — same lines, each in its own delimiter. Nothing in
 * between may normalize: an edit's offsets count a {@code \r\n} as the two
 * UTF-16 units it is in our buffer, and replacing a buffer because its
 * delimiter looks unfamiliar rewrites every line of the file and reports that
 * to every peer as a genuine edit.
 */
@TestInstance(Lifecycle.PER_CLASS)
class CrlfSyncTest {

	private static final String CRLF_TEXT = "one\r\ntwo\r\nthree";

	private String serverUrl;
	private TestPeer host;
	private TestPeer guest;
	private IProject hostProject;
	private IFile hostFile;
	private String octPath;
	private ITextEditor openEditor;

	@BeforeAll
	void startServer() {
		serverUrl = OctTestServer.ensureStarted().serverUrl();
	}

	@BeforeEach
	void establishSession() throws Exception {
		hostProject = EclipseTestProjects.createProject("crlf-host");
		hostFile = EclipseTestProjects.writeFile(hostProject, "crlf.txt", CRLF_TEXT.getBytes(StandardCharsets.UTF_8));
		octPath = OctPaths.fromHostResource(hostFile);

		host = new TestPeer(serverUrl, "host", TestPeer.Role.HOST);
		guest = new TestPeer(serverUrl, "guest", TestPeer.Role.GUEST);

		SessionData hostSession = host.createRoom(hostProject,
				new Workspace(hostProject.getName(), new String[] { hostProject.getName() }));
		guest.joinRoom(hostSession.roomId);
		guest.awaitInit(30, TimeUnit.SECONDS);

		// Same as in EditorManagerSyncTest: the guest runs the production
		// VersionedDocument stack over a plain buffer, which is what makes the
		// service process start pushing document/applyEdit to it.
		guest.documents().open(octPath, "");
	}

	@AfterEach
	void closeSession() {
		closeOpenEditor();
		if (guest != null) {
			guest.close();
		}
		if (host != null) {
			host.close();
		}
		EclipseTestProjects.deleteProject(hostProject);
	}

	@Test
	@DisplayName("a CRLF file syncs both ways without either peer losing its own delimiter")
	void crlfSurvivesARoundTrip() throws Exception {
		openHostEditor();

		// The guest holds the same three lines, but under the delimiter it
		// declared for its own (empty, so platform-default) buffer.
		String guestEol = guest.documents().eol(octPath);
		String onGuest = String.join(guestEol, "one", "two", "three");
		guest.documents().awaitText(octPath, onGuest);
		assertEquals(CRLF_TEXT, hostText(), "the host's buffer must not have been renormalized");

		// A fourth line typed by the guest arrives converted to the host's
		// delimiter, and is applied exactly as received.
		guest.documents().edit(octPath, onGuest.length(), 0, guestEol + "four");

		awaitHostText(CRLF_TEXT + "\r\nfour");
		assertTrue(host.getBuffers().isEmpty(),
				"the host needed buffer recovery, so its reported offsets did not match its buffer");
	}

	@Test
	@DisplayName("a peer save of the content already in the buffer leaves a CRLF buffer untouched")
	void anIdenticalPeerSaveLeavesTheBufferAlone() throws Exception {
		openHostEditor();
		guest.documents().awaitText(octPath, String.join(guest.documents().eol(octPath), "one", "two", "three"));

		// Exactly what FileSystemMessageHandler.writeFile hands EditorManager
		// when a peer persists this file: the bytes that were written, which for
		// an unchanged file are byte-identical to what the buffer already holds.
		boolean handled = host.editorManager().saveIfOpen(octPath, CRLF_TEXT.getBytes(StandardCharsets.UTF_8));

		assertTrue(handled, "the open editor should have handled the save");
		assertEquals(CRLF_TEXT, hostText(),
				"an unchanged save must not touch the buffer — normalizing it first converted the whole file to LF");
	}

	@Test
	@DisplayName("a peer save that really changed the file is applied verbatim")
	void aChangedPeerSaveIsAppliedVerbatim() throws Exception {
		openHostEditor();
		guest.documents().awaitText(octPath, String.join(guest.documents().eol(octPath), "one", "two", "three"));

		String changed = "one\r\nTWO\r\nthree";
		host.editorManager().saveIfOpen(octPath, changed.getBytes(StandardCharsets.UTF_8));

		assertEquals(changed, hostText());
	}

	// ---------------------------------------------------------------

	private void openHostEditor() throws Exception {
		AtomicReference<IEditorPart> ref = new AtomicReference<>();
		AtomicReference<Exception> failure = new AtomicReference<>();
		Display.getDefault().syncExec(() -> {
			try {
				IWorkbenchPage page = PlatformUI.getWorkbench().getActiveWorkbenchWindow().getActivePage();
				ref.set(IDE.openEditor(page, hostFile, true));
			} catch (Exception e) {
				failure.set(e);
			}
		});
		if (failure.get() != null) {
			throw failure.get();
		}
		assertTrue(ref.get() instanceof ITextEditor, "expected a text editor to open on " + hostFile);
		openEditor = (ITextEditor) ref.get();
		assertEquals(CRLF_TEXT, hostText(), "Eclipse should have loaded the file with its \\r\\n intact");
	}

	private String hostText() {
		AtomicReference<String> ref = new AtomicReference<>();
		Display.getDefault().syncExec(() -> {
			IDocument document = openEditor.getDocumentProvider().getDocument(openEditor.getEditorInput());
			ref.set(document != null ? document.get() : null);
		});
		return ref.get();
	}

	private void awaitHostText(String expected) {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
		String last = null;
		do {
			last = hostText();
			if (expected.equals(last)) {
				return;
			}
			TestSync.pumpAndSleep(50);
		} while (System.nanoTime() < deadline);
		throw new AssertionError("The host's buffer never became '" + expected + "' (last seen: '" + last + "')");
	}

	private void closeOpenEditor() {
		if (openEditor == null) {
			return;
		}
		ITextEditor editor = openEditor;
		openEditor = null;
		try {
			Display.getDefault().syncExec(() -> editor.getSite().getPage().closeEditor(editor, false));
		} catch (Exception ignored) {
		}
	}
}
