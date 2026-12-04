/*
 * Copyright (c) 2026 TypeFox GmbH and others.
 * SPDX-License-Identifier: EPL-2.0
 */
package org.eclipse.oct.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.eclipse.core.resources.IFile;
import org.eclipse.core.resources.IProject;
import org.eclipse.jface.text.Position;
import org.eclipse.jface.text.source.Annotation;
import org.eclipse.jface.text.source.IAnnotationModel;
import org.eclipse.jface.text.source.ISourceViewer;
import org.eclipse.oct.editor.PeerAnnotation;
import org.eclipse.oct.protocol.ClientTextSelection;
import org.eclipse.oct.protocol.InitData;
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
import org.eclipse.ui.texteditor.AbstractTextEditor;
import org.eclipse.ui.texteditor.ITextEditor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestInstance.Lifecycle;

/**
 * End-to-end tests of the OCT handshake: host {@code createRoom} / guest
 * {@code joinRoom} / host {@code joinSessionRequest} / guest {@code init}.
 *
 * <p>
 * Uses the real Node.js OCT server (via {@link OctTestServer}) and the real
 * native {@code oct-service-process} executable that the plugin ships, so the
 * exact same wire protocol described in
 * {@code open-collaboration-protocol/src/messages.ts} is exercised.
 */
@TestInstance(Lifecycle.PER_CLASS)
class HandshakeTest {

	private static String serverUrl;
	private final List<TestPeer> openPeers = new ArrayList<>();
	private final List<IProject> openProjects = new ArrayList<>();

	@BeforeAll
	static void startServer() {
		serverUrl = OctTestServer.ensureStarted().serverUrl();
	}

	@AfterEach
	void closePeers() {
		for (TestPeer p : openPeers) {
			try {
				p.close();
			} catch (Exception e) {
				/* log */ }
		}
		openPeers.clear();
		for (IProject project : openProjects) {
			EclipseTestProjects.deleteProject(project);
		}
		openProjects.clear();
	}

	// OctTestServer is closed via its own JVM shutdown hook.

	// ---------------------------------------------------------------

	@Test
	@DisplayName("host and guest complete the full handshake (create, join, joinSessionRequest, init)")
	void hostAndGuestCompleteFullHandshake() throws Exception {
		IProject hostProject = createProject("handshake-host");

		TestPeer host = newHost();
		TestPeer guest = newGuest();

		Workspace ws = new Workspace(hostProject.getName(), new String[] { "testFolder" });
		SessionData hostSession = host.createRoom(hostProject, ws);
		assertNotNull(hostSession, "host createRoom returned null SessionData");
		assertNotNull(hostSession.roomId, "roomId must be set on host session");
		assertNotNull(hostSession.workspace, "workspace echoed back on host session");
		assertEquals(ws.name, hostSession.workspace.name);
		assertEquals(ws.folders[0], hostSession.workspace.folders[0]);

		SessionData guestSession = guest.joinRoom(hostSession.roomId);
		assertNotNull(guestSession, "guest joinRoom returned null SessionData");
		assertEquals(hostSession.roomId, guestSession.roomId, "guest and host must agree on roomId");
		assertNotNull(guestSession.workspace, "workspace metadata is sent to guest");
		assertEquals(ws.name, guestSession.workspace.name, "workspace name is preserved");
		assertEquals(ws.folders[0], guestSession.workspace.folders[0], "shared root folder name is preserved");

		// Guest must receive an init notification with the host peer info and the
		// same workspace we advertised at createRoom time.
		InitData init = guest.awaitInit(30, TimeUnit.SECONDS);
		assertNotNull(init, "guest never received init");
		assertNotNull(init.protocol, "init.protocol must include the OCT protocol version");
		assertNotNull(init.host, "init.host must be set for the guest");
		assertNotNull(init.host.id, "init.host.id must be set");
		assertNotNull(init.workspace, "init.workspace must be set");
		assertEquals(ws.name, init.workspace.name);
		assertEquals(ws.folders[0], init.workspace.folders[0]);
	}

	@Test
	@DisplayName("host rejecting joinSessionRequest fails the guest's joinRoom future")
	void hostRejectingJoinFailsGuestJoin() throws Exception {
		IProject hostProject = createProject("handshake-reject-host");
		TestPeer host = newHost();
		AtomicBoolean policyCalled = new AtomicBoolean();
		host.setJoinPolicy(user -> {
			policyCalled.set(true);
			return false;
		});

		TestPeer guest = newGuest();

		SessionData hostSession = host.createRoom(hostProject,
				new Workspace(hostProject.getName(), new String[] { "testFolder" }));

		Exception ex = assertThrows(Exception.class, () -> guest.joinRoom(hostSession.roomId),
				"guest joinRoom must fail when the host rejects the join request");
		assertNotNull(ex, "join failure must propagate an exception");
		assertTrue(policyCalled.get(), "host's join policy must have been consulted");
		// And init must never arrive on a rejected join.
		assertThrows(TimeoutException.class, () -> guest.awaitInit(2, TimeUnit.SECONDS),
				"init must not arrive to a rejected guest");
	}

	@Test
	@DisplayName("second guest joining an existing room also completes the handshake")
	void secondGuestJoinsExistingRoom() throws Exception {
		IProject hostProject = createProject("handshake-multi-host");
		TestPeer host = newHost();
		TestPeer guestA = newGuest("guestA");
		TestPeer guestB = newGuest("guestB");

		Workspace ws = new Workspace(hostProject.getName(), new String[] { "testFolder" });
		SessionData hostSession = host.createRoom(hostProject, ws);

		SessionData sessionA = guestA.joinRoom(hostSession.roomId);
		InitData initA = guestA.awaitInit(30, TimeUnit.SECONDS);

		SessionData sessionB = guestB.joinRoom(hostSession.roomId);
		InitData initB = guestB.awaitInit(30, TimeUnit.SECONDS);

		assertEquals(hostSession.roomId, sessionA.roomId);
		assertEquals(hostSession.roomId, sessionB.roomId);
		assertEquals(initA.host.id, initB.host.id, "both guests must see the same host peer id");
		assertNotNull(initB.guests, "guests array should be populated for the second joiner");
	}

	@Test
	@DisplayName("joining a non-existent room fails")
	void joinNonExistentRoomFails() {
		TestPeer guest = newGuest();
		Exception ex = assertThrows(Exception.class, () -> guest.joinRoom("this-room-does-not-exist"),
				"joining a bogus room id must fail");
		assertNotNull(ex);
	}

	@Test
	@DisplayName("a guest disconnecting notifies the host via peerLeft")
	void guestDisconnectNotifiesHost() throws Exception {
		IProject hostProject = createProject("handshake-leave-host");
		IFile hostFile = EclipseTestProjects.writeFile(hostProject, "testFolder/a.txt", "line one\nline two\n");
		TestPeer host = newHost();
		TestPeer guest = newGuest();

		Workspace ws = new Workspace(hostProject.getName(), new String[] { "testFolder" });
		SessionData hostSession = host.createRoom(hostProject, ws);
		ITextEditor hostEditor = openHostEditor(hostFile);
		String octPath = OctPaths.fromHostResource(hostFile);

		guest.joinRoom(hostSession.roomId);
		guest.awaitInit(30, TimeUnit.SECONDS);
		// selfPeer() is populated by the peerInfo notification the server sends
		// right after a successful join — needed below to confirm *which* peer
		// left, since peerLeft only carries the departing peer's own info.
		String guestPeerId = awaitSelfPeerId(guest);

		// The guest selects in the host's open editor before disconnecting, so the
		// end-to-end cleanup below actually has an annotation to remove — this is
		// what closes the peer-disconnect-annotation-cleanup exec plan: a real
		// wire-delivered peerLeft must sweep the departed peer's PeerAnnotations,
		// not just its entry in EditorManager.peerDocumentPaths.
		//
		// Selections carry the version of the buffer their offsets address, and
		// the service process holds one back until its mirror of that buffer has
		// caught up — so the guest has to actually hold the document before it
		// can report a selection in it.
		guest.documents().open(octPath, "");
		guest.documents().awaitText(octPath, "line one\nline two\n");
		guest.documents().sendSelection(octPath,
				new ClientTextSelection[] { new ClientTextSelection("self", 2, 6, false) });
		host.firstTextSelection().get(15, TimeUnit.SECONDS);
		// Poll rather than pump once: the notification completing that future and
		// the EditorManager posting its render onto the UI thread are two steps on
		// the reader thread, so a single pump can run before the work is queued.
		List<PeerAnnotation> beforeLeave = awaitPeerAnnotations(hostEditor);
		assertFalse(beforeLeave.isEmpty(), "host must render the guest's selection before it disconnects");
		assertTrue(beforeLeave.stream().allMatch(a -> guestPeerId.equals(a.getPeerId())));

		// Simulate the guest disconnecting (e.g. closing Eclipse) by tearing down
		// its service process: the underlying socket.io connection drops, the
		// server's Peer.onDispose fires, and room-manager.leaveRoom() broadcasts
		// "room/left" (relayed to the native client as "peerLeft") to the rest of
		// the room — same effect as a graceful leave, just via a lost connection.
		//
		// Unlike a clean disconnect (explicit close frame), killing the process
		// gives socket.io no TCP-level signal to react to immediately — it only
		// notices via its ping/pong heartbeat once the peer stops responding,
		// which by default can take up to ~45s (pingInterval 25s + pingTimeout
		// 20s). Measured locally around ~30-35s, so the timeout below has margin
		// above that rather than the tighter bounds used elsewhere in this suite.
		guest.close();
		openPeers.remove(guest);

		var left = host.firstPeerLeft().get(60, TimeUnit.SECONDS);
		assertNotNull(left, "host must receive a peerLeft notification when its guest disconnects");
		assertEquals(guestPeerId, left.id, "peerLeft must identify the peer that actually disconnected");

		pumpUiEvents();
		List<PeerAnnotation> afterLeave = peerAnnotations(hostEditor);
		assertTrue(afterLeave.isEmpty(),
				"the departed guest's annotations must be swept from the host's editor, found: " + afterLeave);
	}

	/** Waits for the host to render at least one peer annotation, pumping the UI meanwhile. */
	private static List<PeerAnnotation> awaitPeerAnnotations(ITextEditor editor) {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
		List<PeerAnnotation> annotations = List.of();
		while (System.nanoTime() < deadline) {
			annotations = peerAnnotations(editor);
			if (!annotations.isEmpty()) {
				return annotations;
			}
			TestSync.pumpAndSleep(50);
		}
		return annotations;
	}

	private static String awaitSelfPeerId(TestPeer peer) throws Exception {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
		while (peer.selfPeer() == null || peer.selfPeer().id == null) {
			if (System.nanoTime() > deadline) {
				throw new TimeoutException("Never received peerInfo for '" + peer.username() + "'");
			}
			Thread.sleep(50);
		}
		return peer.selfPeer().id;
	}

	// ---------------------------------------------------------------

	private TestPeer newHost() {
		TestPeer peer = new TestPeer(serverUrl, "host", TestPeer.Role.HOST);
		openPeers.add(peer);
		return peer;
	}

	private TestPeer newGuest() {
		return newGuest("guest");
	}

	private TestPeer newGuest(String username) {
		TestPeer peer = new TestPeer(serverUrl, username, TestPeer.Role.GUEST);
		openPeers.add(peer);
		return peer;
	}

	private IProject createProject(String name) throws Exception {
		IProject p = EclipseTestProjects.createProject(name);
		openProjects.add(p);
		return p;
	}

	/** Mirrors {@code EditorAdoptionTest.openHostEditor}. */
	private static ITextEditor openHostEditor(IFile file) throws Exception {
		AtomicReference<IEditorPart> ref = new AtomicReference<>();
		AtomicReference<Exception> failure = new AtomicReference<>();
		Display.getDefault().syncExec(() -> {
			try {
				IWorkbenchPage page = PlatformUI.getWorkbench().getActiveWorkbenchWindow().getActivePage();
				ref.set(IDE.openEditor(page, file, true));
			} catch (Exception e) {
				failure.set(e);
			}
		});
		if (failure.get() != null) {
			throw failure.get();
		}
		assertTrue(ref.get() instanceof ITextEditor, "expected a text editor to open on " + file);
		return (ITextEditor) ref.get();
	}

	/** Mirrors {@code EditorAdoptionTest.peerAnnotations}. */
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
					if (position != null) {
						result.add(peer);
					}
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
	 * {@code EditorManager} posts its annotation work with {@code Display.asyncExec}
	 * — pump the queue so it runs before asserting on annotation state.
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
}
