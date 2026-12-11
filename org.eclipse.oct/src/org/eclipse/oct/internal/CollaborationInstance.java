/*
 * Copyright (c) 2026 TypeFox GmbH and others.
 * SPDX-License-Identifier: EPL-2.0
 */
package org.eclipse.oct.internal;

import java.net.URI;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Logger;

import org.eclipse.core.resources.IFolder;
import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.IResource;
import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.IStatus;
import org.eclipse.core.runtime.Path;
import org.eclipse.core.runtime.Status;
import org.eclipse.core.runtime.jobs.Job;
import org.eclipse.oct.editor.EditorManager;
import org.eclipse.oct.internal.fs.OctFileSystem;
import org.eclipse.oct.internal.fs.WorkspaceFileSystemServiceHolder;
import org.eclipse.oct.internal.rpc.BaseMessageHandler;
import org.eclipse.oct.internal.rpc.FileSystemService;
import org.eclipse.oct.prefs.OCTSettings;
import org.eclipse.oct.protocol.ApplyEditParams;
import org.eclipse.oct.protocol.ApplyEditResult;
import org.eclipse.oct.protocol.ApplyEditResultKind;
import org.eclipse.oct.protocol.ClientTextSelection;
import org.eclipse.oct.protocol.DocumentBuffer;
import org.eclipse.oct.protocol.FileChange;
import org.eclipse.oct.protocol.FileChangeEvent;
import org.eclipse.oct.protocol.FileChangeEventType;
import org.eclipse.oct.protocol.FileContent;
import org.eclipse.oct.protocol.GetBufferParams;
import org.eclipse.oct.protocol.InitData;
import org.eclipse.oct.protocol.Peer;
import org.eclipse.oct.protocol.SessionData;
import org.eclipse.oct.ui.PeerColors;
import org.eclipse.oct.util.EventEmitter;
import org.eclipse.oct.util.OctPaths;
import org.eclipse.oct.util.UIThread;

/**
 * Per-session state holder.
 */
public class CollaborationInstance {

	private static final Logger LOG = Logger.getLogger(CollaborationInstance.class.getName());

	public final BaseMessageHandler.BaseRemoteInterface remoteInterface;
	public final IProject project;
	public final SessionData sessionData;
	public final boolean isHost;

	/**
	 * The server URL this session actually connected to — resolved from the
	 * room token for a guest (which may differ from that guest's own default
	 * server preference), or the preference used to host for a host. Use this,
	 * not {@code OCTSettings.getDefaultServerURL()}, whenever displaying or
	 * sharing this session's URL.
	 */
	public final String serverUrl;

	// CopyOnWriteArrayList: peerJoined/peerLeft/initPeers mutate this from the
	// JSON-RPC reader thread while SessionView.participants iterates it on the
	// UI thread. A plain ArrayList risked a ConcurrentModificationException.
	public final List<Peer> guests = new CopyOnWriteArrayList<>();
	public Peer host;
	public Peer identity;

	/** Guards the one-shot auto-follow arming in {@link #autoFollowHost()}. */
	private final AtomicBoolean autoFollowConsidered = new AtomicBoolean(false);

	public final PeerColors peerColors = new PeerColors();
	public final EventEmitter<Void> onPeersChanged = new EventEmitter<>();

	private WorkspaceFileSystemServiceHolder workspaceFileSystemHolder;

	/**
	 * Peer id of an in-flight inbound {@code fileSystem/writeFile}, keyed by
	 * protocol path. Used so a guest save is not echoed back to that same guest
	 * as another writeFile (VS Code would {@code document.save()} again).
	 */
	private final Map<String, String> inboundWriteOrigins = new ConcurrentHashMap<>();
	private final Map<String, long[]> lastPropagatedSave = new ConcurrentHashMap<>();

	/**
	 * Name and email of the guests whose {@code fileSystem/*} requests the host
	 * refuses. Not the peer id: the server hands out a new one when a guest
	 * rejoins with its old room token, and that needs no approval by the host.
	 */
	private final Set<String> blockedIdentities = ConcurrentHashMap.newKeySet();

	public CollaborationInstance(BaseMessageHandler.BaseRemoteInterface remoteInterface, IProject project,
			SessionData sessionData, boolean isHost, String serverUrl) {
		this.remoteInterface = remoteInterface;
		this.project = project;
		this.sessionData = sessionData;
		this.isHost = isHost;
		this.serverUrl = serverUrl;
		LOG.info("Initialized collaboration instance for project: " + project.getName());
	}

	public void setWorkspaceFileSystem(WorkspaceFileSystemServiceHolder wfs) {
		this.workspaceFileSystemHolder = wfs;
	}

	public WorkspaceFileSystemServiceHolder getWorkspaceFileSystem() {
		return workspaceFileSystemHolder;
	}

	public void setIdentity(Peer peer) {
		this.identity = peer;
		onPeersChanged.fire(null);
	}

	public void initPeers(InitData initData) {
		if (initData.guests != null) {
			for (Peer g : initData.guests) {
				guests.add(g);
			}
		}
		host = initData.host;
		if (!isHost) {
			initializeSharedFolders();
			autoFollowHost();
		}
		onPeersChanged.fire(null);
	}

	/**
	 * Arms follow-the-host for a guest, if the user left that preference on.
	 * {@code init} is the first point where the host's peer id is known, which
	 * is what follow mode keys on.
	 *
	 * <p>
	 * Guests only. On a host the very same {@code EditorManager} flag means
	 * the opposite thing — "let a guest opening a file steal my editor focus"
	 * (see {@link EditorManager#guestOpenedEditor}) — and that stays off.
	 *
	 * <p>
	 * Armed at most once per session, so a re-delivered {@code init} cannot
	 * silently switch following back on after the user unchecked it in the
	 * Session view.
	 */
	private void autoFollowHost() {
		if (host == null || host.id == null || editorManager == null) {
			return;
		}
		if (!autoFollowConsidered.compareAndSet(false, true)) {
			return;
		}
		if (OCTSettings.getInstance().isAutoFollowHost()) {
			editorManager.followPeer(host.id);
		}
	}

	public void peerJoined(Peer peer) {
		guests.add(peer);
		onPeersChanged.fire(null);
	}

	public void peerLeft(Peer peer) {
		guests.removeIf(g -> g.id.equals(peer.id));
		peerColors.release(peer.id);
		if (editorManager != null) {
			editorManager.forgetPeer(peer.id);
		}
		onPeersChanged.fire(null);
	}

	public boolean isBlocked(String peerId) {
		Peer guest = findGuest(peerId);
		return guest != null && blockedIdentities.contains(identityKey(guest));
	}

	/**
	 * Host only. A blocked guest can no longer browse, read, save, create,
	 * delete or rename files of the host. It stays in the session: the OCT
	 * protocol has no way to remove a peer, so edits to documents that are
	 * already shared still flow in both directions. The block applies to every
	 * guest with the same name and email, including later rejoins.
	 */
	public void setBlocked(String peerId, boolean blocked) {
		Peer guest = findGuest(peerId);
		if (!isHost || guest == null) {
			return;
		}
		String key = identityKey(guest);
		boolean changed = blocked ? blockedIdentities.add(key) : blockedIdentities.remove(key);
		if (changed) {
			onPeersChanged.fire(null);
		}
	}

	private Peer findGuest(String peerId) {
		if (peerId == null) {
			return null;
		}
		for (Peer guest : guests) {
			if (peerId.equals(guest.id)) {
				return guest;
			}
		}
		return null;
	}

	private static String identityKey(Peer peer) {
		return (peer.name != null ? peer.name : "") + '\u0000' + (peer.email != null ? peer.email : "");
	}

	/** Display name for a peer id (cursor name tag / session view). */
	public String peerDisplayName(String peerId) {
		if (peerId == null) {
			return "";
		}
		if (identity != null && peerId.equals(identity.id) && identity.name != null) {
			return identity.name;
		}
		if (host != null && peerId.equals(host.id) && host.name != null) {
			return host.name;
		}
		for (Peer guest : guests) {
			if (peerId.equals(guest.id) && guest.name != null && !guest.name.isBlank()) {
				return guest.name;
			}
		}
		return peerId;
	}

	public void updateTextSelection(String url, ClientTextSelection[] selections) {
		// Delegate to EditorManager (wired at session start)
		if (editorManager != null) {
			editorManager.updateTextSelection(url, selections);
		}
	}

	/** See {@code OCTMessageHandler.applyEdit}; must run on the UI thread. */
	public ApplyEditResult applyEdit(ApplyEditParams params) {
		if (editorManager == null) {
			return new ApplyEditResult(ApplyEditResultKind.notOpen);
		}
		return editorManager.applyEdit(params);
	}

	/** See {@code OCTMessageHandler.getBuffer}; must run on the UI thread. */
	public DocumentBuffer getBuffer(GetBufferParams params) {
		return editorManager != null ? editorManager.getBuffer(params) : null;
	}

	public void editorOpened(String documentPath, String peerId) {
		if (editorManager != null) {
			editorManager.recordPeerDocument(peerId, documentPath);
			if (isHost) {
				editorManager.guestOpenedEditor(documentPath);
			}
		}
	}

	public void beginInboundWrite(String path, String origin) {
		if (path != null && origin != null && !origin.isBlank() && !"broadcast".equals(origin)) {
			inboundWriteOrigins.put(OctPaths.normalize(path), origin);
		}
	}

	public void endInboundWrite(String path) {
		if (path != null) {
			inboundWriteOrigins.remove(OctPaths.normalize(path));
		}
	}

	/**
	 * Host save (or a guest save that landed on disk) must also
	 * {@code fileSystem/writeFile} each other guest. VS Code only calls
	 * {@code document.save()} on {@code fs.onWriteFile} — {@code fs.onChange}
	 * only refreshes the explorer, so a host Ctrl+S otherwise leaves the guest
	 * editor dirty.
	 */
	public void propagateSaveToGuests(String protocolPath, byte[] content) {
		if (!isHost || content == null || guests.isEmpty() || !(remoteInterface instanceof FileSystemService fs)) {
			return;
		}
		String path = OctPaths.normalize(protocolPath);
		if (path.isEmpty()) {
			return;
		}
		long now = System.currentTimeMillis();
		int hash = Arrays.hashCode(content);
		long[] prev = lastPropagatedSave.get(path);
		if (prev != null && prev[0] == hash && now - prev[1] < 750) {
			return;
		}
		lastPropagatedSave.put(path, new long[] { hash, now });

		String exclude = inboundWriteOrigins.get(path);
		FileContent payload = new FileContent(content);
		for (Peer guest : guests) {
			if (guest == null || guest.id == null || guest.id.equals(exclude) || isBlocked(guest.id)) {
				continue;
			}
			try {
				fs.writeFile(path, payload, guest.id);
			} catch (Exception e) {
				LOG.warning("Failed to propagate save of '" + path + "' to " + guest.id + ": " + e.getMessage());
			}
		}
	}

	/**
	 * Host persisted {@code protocolPath}. Mark an open guest editor clean.
	 * Do not {@code refreshLocal} an open editor — Eclipse would reload from
	 * EFS and report the reload as a whole-buffer change instead of relying on
	 * {@code saveIfOpen}'s own only-if-different content check. Runs off the
	 * JSON-RPC reader.
	 */
	public void acceptHostSave(String protocolPath, byte[] content) {
		if (isHost || protocolPath == null) {
			return;
		}
		invalidateGuestCache(protocolPath);
		UIThread.syncExec(() -> {
			boolean open = editorManager != null && editorManager.saveIfOpen(protocolPath, content);
			if (!open) {
				refreshGuestPath(protocolPath);
			}
		});
	}

	public void handleFileSystemChange(FileChangeEvent event) {
		if (isHost) {
			return;
		}
		// Must not saveIfOpen on the JSON-RPC reader thread: the UI save may
		// stat the oct:// store and would deadlock the same connection.
		UIThread.asyncExec(() -> {
			boolean needProjectRefresh = false;
			for (FileChange change : event.changes) {
				invalidateGuestCache(change.path);
				if (change.type == FileChangeEventType.Update && editorManager != null
						&& editorManager.saveIfOpen(change.path, null)) {
					continue;
				}
				if (!refreshGuestPath(change.path)) {
					needProjectRefresh = true;
				}
			}
			if (needProjectRefresh) {
				try {
					project.refreshLocal(IResource.DEPTH_INFINITE, null);
				} catch (CoreException e) {
					LOG.warning("Failed to refresh project: " + e.getMessage());
				}
			}
		});
	}

	private void invalidateGuestCache(String protocolPath) {
		OctFileSystem efs = OctFileSystem.getInstance();
		if (efs == null || protocolPath == null) {
			return;
		}
		try {
			efs.invalidate(OctPaths.toOctUri(sessionData.roomId, protocolPath));
		} catch (Exception ignored) {
		}
	}

	private boolean refreshGuestPath(String protocolPath) {
		if (protocolPath == null) {
			return false;
		}
		IResource resource = project.findMember(new Path(OctPaths.normalize(protocolPath)));
		if (resource == null || !resource.exists()) {
			return false;
		}
		try {
			resource.refreshLocal(IResource.DEPTH_ZERO, null);
			return true;
		} catch (CoreException e) {
			LOG.warning("Failed to refresh '" + protocolPath + "': " + e.getMessage());
			return false;
		}
	}

	private void initializeSharedFolders() {
		String sessionId = sessionData.roomId;
		if (sessionData.workspace == null || sessionData.workspace.folders == null) {
			return;
		}

		// Run off the JSON-RPC reader thread: creating the links triggers
		// synchronous readDir/stat round trips to the host over the same service
		// process connection, which would deadlock the reader thread.
		Job job = new Job("Initializing OCT shared folders") {
			@Override
			protected IStatus run(IProgressMonitor monitor) {
				for (String root : sessionData.workspace.folders) {
					try {
						// Create a linked folder pointing at oct://<sessionId>/<root>
						URI octUri = OctPaths.toOctUri(sessionId, root);
						IFolder folder = project.getFolder(root);
						if (!folder.exists()) {
							folder.createLink(octUri, IResource.REPLACE | IResource.ALLOW_MISSING_LOCAL, monitor);
						}
						// Populate the linked folder's children from the host. Without an
						// initial refresh the workspace model stays empty and nothing is
						// shown in the Project Explorer until a file change arrives.
						folder.refreshLocal(IResource.DEPTH_INFINITE, monitor);
					} catch (Exception e) {
						LOG.warning("Failed to create linked folder for root '" + root + "': " + e.getMessage());
					}
				}
				LOG.info("Initialized " + sessionData.workspace.folders.length + " shared folder(s) for session: "
						+ sessionId);
				return Status.OK_STATUS;
			}
		};
		job.schedule();
	}

	// EditorManager reference set after construction to avoid circular deps
	private EditorManager editorManager;

	public void setEditorManager(EditorManager em) {
		this.editorManager = em;
	}

	public EditorManager getEditorManager() {
		return editorManager;
	}

	public void dispose() {
		LOG.info("Disposing collaboration instance for project: " + project.getName());
		if (editorManager != null) {
			// Tear down the workbench part listener and all per-editor document/
			// selection listeners. Otherwise they outlive the session and keep
			// sending to the (now destroyed) service process, causing
			// "Stream closed" errors.
			editorManager.dispose();
			editorManager = null;
		}
	}
}
