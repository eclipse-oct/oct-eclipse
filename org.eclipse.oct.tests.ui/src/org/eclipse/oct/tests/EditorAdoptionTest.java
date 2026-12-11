/*
 * Copyright (c) 2026 TypeFox GmbH and others.
 * SPDX-License-Identifier: EPL-2.0
 */
package org.eclipse.oct.tests;

import static org.eclipse.oct.tests.support.TestSync.awaitDocumentContent;
import static org.eclipse.oct.tests.support.TestSync.pumpAndSleep;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.eclipse.core.resources.IFile;
import org.eclipse.core.resources.IProject;
import org.eclipse.jface.text.IDocument;
import org.eclipse.jface.text.Position;
import org.eclipse.jface.text.source.Annotation;
import org.eclipse.jface.text.source.IAnnotationModel;
import org.eclipse.jface.text.source.ISourceViewer;
import org.eclipse.oct.editor.PeerAnnotation;
import org.eclipse.oct.protocol.ClientTextSelection;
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
import org.eclipse.ui.texteditor.AbstractTextEditor;
import org.eclipse.ui.texteditor.ITextEditor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestInstance.Lifecycle;

/**
 * Regression tests for the "host already had the file open before the session
 * started" case.
 *
 * <p>
 * {@link EditorManagerSyncTest} opens its editor <em>after</em> the session is
 * established, so it only ever exercises {@code IPartListener2.partOpened}.
 * That listener never fires for a tab that was already open, and
 * {@code partActivated} bails when no {@code EditorState} exists yet — so such
 * a file used to get no {@code VersionedDocument}, no
 * {@code SelectionSyncListener}, no peer annotation model, and no
 * {@code document/open} for the entire session. The visible
 * symptoms were: peer cursors never appeared, local typing was never
 * broadcast, incoming peer edits were dropped, and the file only ever
 * converged when somebody saved (which travels the unrelated
 * {@code fileSystem/writeFile} path).
 *
 * <p>
 * The ordering in {@link #establishSession()} is therefore load-bearing: the
 * editor is opened <em>before</em> {@code createRoom}, because
 * {@code TestPeer.createRoom} constructs the {@code EditorManager} only after
 * the room exists — mirroring production
 * {@code SessionService.sessionCreated}.
 */
@TestInstance(Lifecycle.PER_CLASS)
class EditorAdoptionTest {

	private static final String SEED_CONTENT = "HELLO WORLD!";
	private static final String UNOPENED_CONTENT = "NOT OPEN ON THE HOST";

	private String serverUrl;
	private TestPeer host;
	private TestPeer guest;
	private IProject hostProject;
	private IFile hostFile;
	private String octPath;
	private String unopenedOctPath;
	private ITextEditor openEditor;

	@BeforeAll
	void startServer() {
		serverUrl = OctTestServer.ensureStarted().serverUrl();
	}

	@BeforeEach
	void establishSession() throws Exception {
		hostProject = EclipseTestProjects.createProject("editor-adoption-host");
		hostFile = EclipseTestProjects.writeFile(hostProject, "test.txt", SEED_CONTENT);
		octPath = OctPaths.fromHostResource(hostFile);
		unopenedOctPath = OctPaths
				.fromHostResource(EclipseTestProjects.writeFile(hostProject, "unopened.txt", UNOPENED_CONTENT));

		// The whole point of this suite: the editor exists before any OCT session
		// (and therefore before any EditorManager) does.
		openHostEditor();

		host = new TestPeer(serverUrl, "host", TestPeer.Role.HOST);
		guest = new TestPeer(serverUrl, "guest", TestPeer.Role.GUEST);

		SessionData hostSession = host.createRoom(hostProject,
				new Workspace(hostProject.getName(), new String[] { hostProject.getName() }));
		guest.joinRoom(hostSession.roomId);
		guest.awaitInit(30, TimeUnit.SECONDS);

		// Same as EditorManagerSyncTest: TestPeer wires no guest-side
		// EditorManager, so the guest runs the production VersionedDocument stack
		// over plain buffers instead — without it nothing reaches the guest.
		//
		// Both paths open empty and converge from the host. Under the old
		// protocol octPath needed an open -> await -> open-again dance here,
		// because declaring content against a replica that had not caught up yet
		// marked the document diverged for the rest of the session. A version
		// counter replaces that guesswork: the guest declares version 0 of an
		// empty buffer, and the host's content arrives as a normal applyEdit.
		guest.documents().open(unopenedOctPath, "");
		guest.documents().open(octPath, "");
		guest.documents().awaitText(octPath, SEED_CONTENT);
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
	@DisplayName("an editor already open when the session starts is adopted and seeds the shared document")
	void editorOpenedBeforeSessionIsAdopted() throws Exception {
		// Nothing opens an editor during the session here — if adoptOpenEditors()
		// did not sweep the already-open tab, no openDocument is ever sent for this
		// path and the replicas stay empty.
		awaitDocumentContent(host, octPath, SEED_CONTENT);
		awaitDocumentContent(guest, octPath, SEED_CONTENT);
	}

	@Test
	@DisplayName("typing in an adopted editor reaches the guest live")
	void adoptedEditorEditsPropagateToGuest() throws Exception {
		IDocument document = editHostDocument(5, 0, " NEW");

		// Before the adoption fix this timed out: the already-open tab got no
		// listener at all, so the keystroke was never sent and the guest only
		// ever saw this content if the host saved the file.
		guest.documents().awaitText(octPath, document.get());

		awaitDocumentContent(guest, octPath, document.get());
		assertTrue(guest.getBuffers().isEmpty(),
				"the guest needed buffer recovery, so the client broke a protocol rule");
	}

	/**
	 * Pins the follow-off contract of {@code guestOpenedEditor}: seed the path,
	 * but do not open a tab in the host's workbench.
	 *
	 * <p>
	 * Note on what this can and cannot prove: upstream {@code editor.onOpen} also
	 * seeds an unshared path from the host's disk via {@code readOwnFile}, so the
	 * <em>content</em> assertion alone would pass even with no Eclipse-side seed
	 * at all. The regression this really guards is the tab assertion plus the fact
	 * that {@code guestOpenedEditor} no longer marks a path in {@code seededPaths}
	 * without pushing anything — that half is covered by
	 * {@link #editorOpenedBeforeSessionIsAdopted()}, which would break if a
	 * bogus {@code seededPaths} entry suppressed the real seed.
	 */
	@Test
	@DisplayName("with follow off, a guest opening a file the host has no editor for seeds it but opens no tab")
	void guestOpenedPathIsSeededWithoutOpeningAnEditor() throws Exception {
		assertFalse(host.editorManager().isFollowGuestSelection(),
				"this test covers the follow-off path, which must still seed");

		host.editorManager().guestOpenedEditor(unopenedOctPath);
		pumpUiEvents();

		awaitDocumentContent(guest, unopenedOctPath, UNOPENED_CONTENT);
		assertFalse(isEditorOpen(unopenedOctPath),
				"follow is off, so the guest's open must not add a tab to the host's workbench");
	}

	@Test
	@DisplayName("peer selections render even when follow is off")
	void guestSelectionRendersWhenFollowIsOff() throws Exception {
		assertFalse(host.editorManager().isFollowGuestSelection(), "precondition: follow must be off");

		host.editorManager().updateTextSelection(octPath,
				new ClientTextSelection[] { new ClientTextSelection("peer-1", 2, 6, false) });
		pumpUiEvents();

		List<PeerAnnotation> annotations = peerAnnotations(openEditor);
		assertTrue(annotations.stream().anyMatch(a -> PeerAnnotation.TYPE_CURSOR.equals(a.getType())),
				"a peer cursor annotation must be rendered with follow off, found: " + annotations);
		assertTrue(annotations.stream().anyMatch(a -> PeerAnnotation.TYPE_SELECTION.equals(a.getType())),
				"a peer selection annotation must be rendered with follow off, found: " + annotations);
		assertTrue(annotations.stream().allMatch(a -> "peer-1".equals(a.getPeerId())),
				"annotations must be attributed to the reporting peer");
	}

	@Test
	@DisplayName("the host opening a file a guest already has open gets a clean editor")
	void hostOpeningAGuestOpenedFileStaysClean() throws Exception {
		guest.documents().awaitText(unopenedOctPath, UNOPENED_CONTENT);

		ITextEditor editor = openHostEditorFromSessionView(unopenedOctPath);
		try {
			// Long enough for an applyEdit the sync might send to land
			pumpAndSleep(2000);
			assertEquals(UNOPENED_CONTENT, documentText(editor),
					"the shared text equals the file on disk, so the host's buffer must not change");
			assertFalse(isDirty(editor), "the host's editor must not be dirty: nothing differs from the file on disk");
		} finally {
			closeEditor(editor);
		}
	}

	@Test
	@DisplayName("the host opening a file a guest has unsaved edits in gets those edits, as a dirty editor")
	void hostOpeningAGuestEditedFileShowsTheUnsavedEdits() throws Exception {
		guest.documents().awaitText(unopenedOctPath, UNOPENED_CONTENT);
		guest.documents().edit(unopenedOctPath, 0, 0, "GUEST ");
		awaitDocumentContent(host, unopenedOctPath, "GUEST " + UNOPENED_CONTENT);

		ITextEditor editor = openHostEditorFromSessionView(unopenedOctPath);
		try {
			long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
			while (!("GUEST " + UNOPENED_CONTENT).equals(documentText(editor)) && System.nanoTime() < deadline) {
				pumpAndSleep(50);
			}
			assertEquals("GUEST " + UNOPENED_CONTENT, documentText(editor),
					"the shared text is authoritative, so the guest's unsaved edit must reach the host's buffer");
			assertTrue(isDirty(editor), "the host's buffer differs from the file on disk, so the editor must be dirty");
		} finally {
			closeEditor(editor);
		}
	}

	// ---------------------------------------------------------------

	/** What clicking a peer's file in the Session view does. */
	private ITextEditor openHostEditorFromSessionView(String protocolPath) {
		host.editorManager().openWithEditor(protocolPath);
		pumpUiEvents();
		AtomicReference<ITextEditor> found = new AtomicReference<>();
		Display.getDefault().syncExec(() -> {
			IWorkbenchPage page = PlatformUI.getWorkbench().getActiveWorkbenchWindow().getActivePage();
			for (var ref : page.getEditorReferences()) {
				IEditorPart part = ref.getEditor(false);
				IFile file = part != null ? part.getEditorInput().getAdapter(IFile.class) : null;
				if (part instanceof ITextEditor textEditor && file != null
						&& OctPaths.referToSameDocument(OctPaths.fromHostResource(file), protocolPath)) {
					found.set(textEditor);
					return;
				}
			}
		});
		assertNotNull(found.get(), "openWithEditor must open a text editor on " + protocolPath);
		return found.get();
	}

	private static String documentText(ITextEditor editor) {
		AtomicReference<String> text = new AtomicReference<>();
		Display.getDefault()
				.syncExec(() -> text.set(editor.getDocumentProvider().getDocument(editor.getEditorInput()).get()));
		return text.get();
	}

	private static boolean isDirty(ITextEditor editor) {
		AtomicReference<Boolean> dirty = new AtomicReference<>();
		Display.getDefault().syncExec(() -> dirty.set(editor.isDirty()));
		return dirty.get();
	}

	private static void closeEditor(ITextEditor editor) {
		try {
			Display.getDefault().syncExec(() -> editor.getSite().getPage().closeEditor(editor, false));
		} catch (Exception ignored) {
		}
	}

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

	private boolean isEditorOpen(String protocolPath) {
		AtomicReference<Boolean> found = new AtomicReference<>(Boolean.FALSE);
		Display.getDefault().syncExec(() -> {
			IWorkbenchPage page = PlatformUI.getWorkbench().getActiveWorkbenchWindow().getActivePage();
			for (var ref : page.getEditorReferences()) {
				IEditorPart part = ref.getEditor(false);
				if (part == null) {
					continue;
				}
				IFile file = part.getEditorInput().getAdapter(IFile.class);
				if (file != null && OctPaths.referToSameDocument(OctPaths.fromHostResource(file), protocolPath)) {
					found.set(Boolean.TRUE);
					return;
				}
			}
		});
		return found.get();
	}

	/**
	 * Collects the OCT peer annotations attached to {@code editor}.
	 * {@code EditorManager} keeps them in its own {@code AnnotationModel},
	 * attached to the viewer's model as a sub-model — the parent's iterator
	 * includes attached models, so this sees them without needing the private
	 * attachment key.
	 */
	private static List<PeerAnnotation> peerAnnotations(ITextEditor editor) {
		List<PeerAnnotation> result = new ArrayList<>();
		Display.getDefault().syncExec(() -> {
			ISourceViewer viewer = sourceViewer(editor);
			if (viewer == null) {
				return;
			}
			IAnnotationModel model = viewer.getAnnotationModel();
			if (model == null) {
				return;
			}
			model.getAnnotationIterator().forEachRemaining(annotation -> {
				if (annotation instanceof PeerAnnotation peer) {
					Position position = model.getPosition((Annotation) peer);
					assertNotNull(position, "a rendered peer annotation must have a position");
					result.add(peer);
				}
			});
		});
		return result;
	}

	/** Same reflection fallback {@code EditorManager.getSourceViewer} uses. */
	private static ISourceViewer sourceViewer(ITextEditor editor) {
		if (!(editor instanceof AbstractTextEditor)) {
			return null;
		}
		try {
			Method method = AbstractTextEditor.class.getDeclaredMethod("getSourceViewer");
			method.setAccessible(true);
			return (ISourceViewer) method.invoke(editor);
		} catch (Exception e) {
			return null;
		}
	}

	/**
	 * {@code EditorManager} posts its annotation/seed work with
	 * {@code Display.asyncExec}. Under the PDE UI harness the test method itself
	 * runs on the SWT thread, so that work cannot run until we yield back to the
	 * event loop. Bounded rather than drain-until-empty: workbench redraws can
	 * keep {@code readAndDispatch()} returning true indefinitely.
	 */
	private static void pumpUiEvents() {
		Display display = Display.getDefault();
		if (display == null || display.getThread() != Thread.currentThread()) {
			return;
		}
		for (int i = 0; i < 100 && display.readAndDispatch(); i++) {
			// drain
		}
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
