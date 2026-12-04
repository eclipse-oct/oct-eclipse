/*
 * Copyright (c) 2026 TypeFox GmbH and others.
 * SPDX-License-Identifier: EPL-2.0
 */
package org.eclipse.oct.tests;

import static org.eclipse.oct.tests.support.TestSync.awaitDocumentContent;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
 * End-to-end regression test for the real {@code EditorManager} wiring.
 *
 * <p>{@link DocumentProtocolSmokeTest} and {@link HandshakeTest} drive the
 * document protocol without a workbench and never touch {@code EditorManager}
 * or {@code TrackedEditor} — so a regression there (an editor that is never
 * registered, or whose buffer changes are never reported) would go completely
 * unnoticed by them.
 *
 * <p>This class opens a real {@link ITextEditor} on the host's shared file,
 * backed by the real PDE UI harness workbench (see {@code useUIHarness=true}
 * in {@code pom.xml}), so {@code IPartListener2.partOpened},
 * {@code VersionedDocument.documentChanged} and the inbound
 * {@code document/applyEdit} dispatch through {@code UIThread} all run for
 * real — exactly like when a user opens a file in the actual plugin —
 * instead of being simulated via raw RPC calls.
 */
@TestInstance(Lifecycle.PER_CLASS)
class EditorManagerSyncTest {

	private static final String SEED_CONTENT = "HELLO WORLD!";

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
		hostProject = EclipseTestProjects.createProject("editor-sync-host");
		hostFile = EclipseTestProjects.writeFile(hostProject, "test.txt", SEED_CONTENT);
		octPath = OctPaths.fromHostResource(hostFile);

		host = new TestPeer(serverUrl, "host", TestPeer.Role.HOST);
		guest = new TestPeer(serverUrl, "guest", TestPeer.Role.GUEST);

		SessionData hostSession = host.createRoom(hostProject,
				new Workspace(hostProject.getName(), new String[] { hostProject.getName() }));
		guest.joinRoom(hostSession.roomId);
		guest.awaitInit(30, TimeUnit.SECONDS);

		// In the real plugin a guest gets its own EditorManager too (see
		// SessionService.sessionCreated(..., isHost=false)), and the document/open
		// its partOpened() sends is what makes the guest's service process start
		// pushing document/applyEdit to it. TestPeer deliberately wires no
		// guest-side EditorManager/CollaborationInstance (see its class doc), so
		// the guest runs the same production VersionedDocument stack over a plain
		// buffer instead — without this, nothing would ever reach the guest.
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
	@DisplayName("opening a real editor on the host seeds the shared document with its actual file content")
	void openingHostEditorSeedsSharedDocument() throws Exception {
		openHostEditor();

		// Both peers' Yjs replicas must converge on the real file content that
		// EditorManager.partOpened() read off disk and sent via document/open —
		// not an empty document (see the bug this guarded against: a document
		// provider that hadn't finished loading yet).
		awaitDocumentContent(guest, octPath, SEED_CONTENT);
		awaitDocumentContent(host, octPath, SEED_CONTENT);
	}

	@Test
	@DisplayName("typing into the host's real editor immediately after opening reaches the guest")
	void hostEditorEditsPropagateToGuest() throws Exception {
		openHostEditor();

		// Deliberately typed immediately, without waiting for anything to settle:
		// the version counter is what resolves this now, so an edit landing in
		// this window must simply be reported at the next version rather than be
		// dropped or reordered. (Before the versioned protocol this window was
		// guarded by a seed-confirmation gate, whose failure mode was to swallow
		// exactly this keystroke — see the superseded ADR-0002.)
		IDocument document = editHostDocument(5, 0, " NEW");

		// The guest's own buffer, moved by a real inbound document/applyEdit
		// through production VersionedDocument code — not a notification payload.
		guest.documents().awaitText(octPath, document.get());

		// Cross-check the service process's view of the shared document too.
		awaitDocumentContent(guest, octPath, document.get());
		assertTrue(guest.getBuffers().isEmpty(),
				"the guest needed buffer recovery, so the client broke a protocol rule");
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
	}

	private IDocument editHostDocument(int offset, int length, String text) throws Exception {
		AtomicReference<IDocument> ref = new AtomicReference<>();
		AtomicReference<Exception> failure = new AtomicReference<>();
		Display.getDefault().syncExec(() -> {
			try {
				IDocument document = openEditor.getDocumentProvider().getDocument(openEditor.getEditorInput());
				document.replace(offset, length, text);
				ref.set(document);
			} catch (Exception e) {
				failure.set(e);
			}
		});
		if (failure.get() != null) {
			throw failure.get();
		}
		return ref.get();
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
