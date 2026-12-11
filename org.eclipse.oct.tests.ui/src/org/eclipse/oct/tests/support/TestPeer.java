/*
 * Copyright (c) 2026 TypeFox GmbH and others.
 * SPDX-License-Identifier: EPL-2.0
 */
package org.eclipse.oct.tests.support;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

import org.eclipse.core.resources.IProject;
import org.eclipse.oct.editor.EditorManager;
import org.eclipse.oct.internal.CollaborationInstance;
import org.eclipse.oct.internal.fs.WorkspaceFileSystemService;
import org.eclipse.oct.internal.rpc.BaseMessageHandler;
import org.eclipse.oct.internal.rpc.FileSystemMessageHandler;
import org.eclipse.oct.internal.rpc.FileSystemService;
import org.eclipse.oct.internal.rpc.OCTService;
import org.eclipse.oct.internal.rpc.ServiceProcess;
import org.eclipse.oct.protocol.ApplyEditParams;
import org.eclipse.oct.protocol.GetBufferParams;
import org.eclipse.oct.protocol.InitData;
import org.eclipse.oct.protocol.InternalError;
import org.eclipse.oct.protocol.Peer;
import org.eclipse.oct.protocol.SessionData;
import org.eclipse.oct.protocol.User;
import org.eclipse.oct.protocol.Workspace;
import org.eclipse.oct.util.EventEmitter;
import org.eclipse.swt.widgets.Display;
import org.eclipse.ui.IEditorPart;

/**
 * Wraps a real {@link ServiceProcess} (spawning the shipped native
 * {@code oct-service-process} executable) together with a
 * {@link TestOCTMessageHandler} and the production {@link FileSystemMessageHandler}
 * so tests can drive a peer end-to-end over the real OCT protocol.
 *
 * <p>For host peers a real {@link CollaborationInstance} is wired to a
 * {@link WorkspaceFileSystemService} and a real {@link EditorManager} (exactly
 * like production {@code SessionService.sessionCreated}) backed by a temporary
 * {@link IProject}, so that inbound {@code fileSystem/*} RPCs from the guest
 * are answered by the production path-conversion code against real files on
 * disk, and a real {@link IEditorPart} opened on the host's project exercises
 * the production {@code VersionedDocument} path. For guest peers we
 * deliberately skip constructing the CollaborationInstance to avoid triggering
 * the linked-folder / workbench code paths (see
 * {@code CollaborationInstance.initializeSharedFolders}), which are out of
 * scope for this suite — a guest takes part in document sync through
 * {@link #documents()} instead, which runs the same production classes over
 * plain buffers.
 */
public final class TestPeer implements AutoCloseable {

	public enum Role {
		HOST, GUEST
	}

	private final Role role;
	private final String username;
	private final String serverUrl;
	private final EventEmitter<CollaborationInstance> onSessionCreated = new EventEmitter<>();
	private final TestOCTMessageHandler octHandler;
	private final TestFileSystemMessageHandler fsHandler;
	private final ServiceProcess serviceProcess;
	private final BaseMessageHandler.BaseRemoteInterface remoteProxy;

	private IProject project;
	private WorkspaceFileSystemService workspaceFs;
	private CollaborationInstance instance;
	private EditorManager editorManager;
	private SessionData sessionData;
	private volatile HeadlessDocuments documents;

	public TestPeer(String serverUrl, String username, Role role) {
		this.role = role;
		this.username = username;
		this.serverUrl = serverUrl;
		this.octHandler = new TestOCTMessageHandler(serverUrl, onSessionCreated, username);
		this.fsHandler = new TestFileSystemMessageHandler(serverUrl, onSessionCreated);
		// Bypass AuthenticationService/Equinox secure storage: tests always perform
		// a fresh simple-login against the local server, so there is never a saved
		// token to look up, and secure storage can otherwise prompt for a master
		// password the first time it's touched.
		this.serviceProcess = new ServiceProcess(serverUrl, List.<BaseMessageHandler>of(fsHandler, octHandler),
				() -> null);
		this.remoteProxy = serviceProcess.getOctService();
	}

	// ---- Test configuration ----

	public String username() {
		return username;
	}

	public Role role() {
		return role;
	}

	public void setJoinPolicy(Function<User, Boolean> policy) {
		octHandler.setJoinPolicy(policy);
	}

	// ---- Handshake ----

	/**
	 * Create a room. The {@link IProject} supplied here becomes the host's
	 * shared workspace; its content is what {@link WorkspaceFileSystemService}
	 * reads from when the guest issues {@code fileSystem/*} RPCs.
	 */
	public SessionData createRoom(IProject hostProject, Workspace workspace) throws Exception {
		if (role != Role.HOST) {
			throw new IllegalStateException("createRoom() is only valid for HOST peers");
		}
		this.project = hostProject;
		this.workspaceFs = new WorkspaceFileSystemService(hostProject);
		this.sessionData = octService().createRoom(workspace).get(30, TimeUnit.SECONDS);
		wireCollaborationInstance();
		return sessionData;
	}

	public SessionData joinRoom(String roomId) throws Exception {
		if (role != Role.GUEST) {
			throw new IllegalStateException("joinRoom() is only valid for GUEST peers");
		}
		this.sessionData = octService().joinRoom(roomId).get(30, TimeUnit.SECONDS);
		return sessionData;
	}

	/** Block until the service process delivers the {@code init} notification. */
	public InitData awaitInit(long timeout, TimeUnit unit) throws Exception {
		return octHandler.initFuture().get(timeout, unit);
	}

	/** Host peer id, learned from the {@code init} notification. */
	public String hostPeerId() {
		try {
			return awaitInit(30, TimeUnit.SECONDS).host.id;
		} catch (TimeoutException e) {
			throw new IllegalStateException("Never received init notification for peer '" + username + "'", e);
		} catch (Exception e) {
			throw new RuntimeException(e);
		}
	}

	// ---- Accessors ----

	public OCTService octService() {
		return (OCTService) remoteProxy;
	}

	public FileSystemService fileSystemService() {
		return (FileSystemService) remoteProxy;
	}

	public SessionData sessionData() {
		return sessionData;
	}

	public CollaborationInstance collaborationInstance() {
		return instance;
	}

	public Peer selfPeer() {
		return octHandler.latestPeer();
	}

	public CompletableFuture<TestOCTMessageHandler.TextSelectionEvent> firstTextSelection() {
		return octHandler.firstTextSelection();
	}

	/**
	 * This peer's versioned document stack, created on first use. For a guest
	 * this is the only way it takes part in document sync at all — see
	 * {@link HeadlessDocuments}.
	 *
	 * <p>
	 * A host may use it too, to drive the protocol without a workbench the way
	 * the raw {@code octService()} calls used to — but never for a path it also
	 * opens an editor on: that path would then be open twice, under two
	 * {@code openId}s, and whichever opened last makes the other one's inbound
	 * requests answer {@code notOpen}.
	 */
	public HeadlessDocuments documents() {
		HeadlessDocuments existing = documents;
		if (existing == null) {
			existing = new HeadlessDocuments(octService());
			documents = existing;
			octHandler.setDocuments(existing);
		}
		return existing;
	}

	/** Every inbound {@code document/applyEdit} received so far, in arrival order. */
	public List<ApplyEditParams> applyEdits() {
		return octHandler.applyEdits();
	}

	/**
	 * Every inbound {@code document/getBuffer} received so far — non-empty means
	 * the service process had to recover this peer's buffer, i.e. the client
	 * broke a protocol rule.
	 */
	public List<GetBufferParams> getBuffers() {
		return octHandler.getBuffers();
	}

	/** Every {@code error} the service process reported to this peer. */
	public List<InternalError> errors() {
		return octHandler.errors();
	}

	public CompletableFuture<String> firstEditorOpened() {
		return octHandler.firstEditorOpened();
	}

	public CompletableFuture<Peer> firstPeerLeft() {
		return octHandler.firstPeerLeft();
	}

	public CompletableFuture<TestFileSystemMessageHandler.WriteFileEvent> firstWriteFile() {
		return fsHandler.firstWriteFile();
	}

	public List<TestFileSystemMessageHandler.WriteFileEvent> writeFiles() {
		return fsHandler.writeFiles();
	}

	/** The real, production {@link EditorManager} wired for host peers (null for guests). */
	public EditorManager editorManager() {
		return editorManager;
	}

	// ---- Wiring ----

	private void wireCollaborationInstance() {
		this.instance = new CollaborationInstance(remoteProxy, project, sessionData, /* isHost */ true, serverUrl);
		this.instance.setWorkspaceFileSystem(workspaceFs);
		// Mirrors production SessionService.sessionCreated: a real EditorManager
		// backs every session so partOpened/DocumentSyncListener/seed-sync gating
		// (EditorManager.confirmSeedThenEnableUpdates) run for real, not just the
		// raw octService() RPCs exercised elsewhere in this suite.
		this.editorManager = new EditorManager(octService(), project, /* isHost */ true, instance.peerColors);
		this.editorManager.setPeerNameLookup(instance::peerDisplayName);
		this.instance.setEditorManager(editorManager);
		onSessionCreated.fire(instance);
		// EditorManager's constructor registers its IPartListener2 via
		// Display.asyncExec(...). Under the PDE "useUIHarness" test runner, JUnit
		// test methods run directly on the SWT UI thread (unlike in production,
		// where SessionService.sessionCreated runs on a background JSON-RPC
		// reader thread while the UI thread's event loop spins independently and
		// freely). Since we're already on that same thread here, the queued
		// asyncExec cannot run until *we* yield back to the event loop — which
		// would never happen before a test tries to open an editor. Pump the
		// queue once so the listener is registered before returning.
		Display display = Display.getDefault();
		if (display != null && display.getThread() == Thread.currentThread()) {
			// Bounded, not an unconditional drain-until-empty: some workbench
			// activity (redraws, etc.) can keep readAndDispatch() returning true
			// indefinitely, which would hang the test instead of just flushing
			// the one queued asyncExec we actually care about.
			for (int i = 0; i < 50 && display.readAndDispatch(); i++) {
				// drain
			}
		}
	}

	// ---- Lifecycle ----

	/** Leaves the session the way {@code SessionService.closeCurrentSession} does, e.g. when Eclipse closes. */
	public void leaveSession() throws Exception {
		octService().closeSession().get(5, TimeUnit.SECONDS);
		close();
	}

	@Override
	public void close() {
		// Before the transport goes: document/close still has somewhere to go.
		if (documents != null) {
			try {
				documents.close();
			} catch (Exception ignored) {
			}
			documents = null;
		}
		try {
			if (serviceProcess != null) {
				serviceProcess.close();
			}
		} catch (Exception ignored) {
		}
		if (instance != null) {
			try {
				instance.dispose(); // also disposes editorManager (part listener + per-editor state)
			} catch (Exception ignored) {
			}
			instance = null;
		}
		editorManager = null;
		// Project deletion is left to the test / EclipseTestProjects so callers can
		// inspect the workspace state after the peer is closed if needed.
		project = null;
	}
}
