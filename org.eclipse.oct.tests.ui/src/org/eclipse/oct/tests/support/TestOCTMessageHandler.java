/*
 * Copyright (c) 2026 TypeFox GmbH and others.
 * SPDX-License-Identifier: EPL-2.0
 */
package org.eclipse.oct.tests.support;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.eclipse.oct.internal.CollaborationInstance;
import org.eclipse.oct.internal.rpc.OCTMessageHandler;
import org.eclipse.oct.protocol.ApplyEditParams;
import org.eclipse.oct.protocol.ApplyEditResult;
import org.eclipse.oct.protocol.AuthMetadata;
import org.eclipse.oct.protocol.ClientTextSelection;
import org.eclipse.oct.protocol.DocumentBuffer;
import org.eclipse.oct.protocol.GetBufferParams;
import org.eclipse.oct.protocol.InitData;
import org.eclipse.oct.protocol.InternalError;
import org.eclipse.oct.protocol.Peer;
import org.eclipse.oct.protocol.User;
import org.eclipse.oct.util.EventEmitter;

/**
 * Test-only {@link OCTMessageHandler} that replaces the two UI-coupled hooks
 * ({@code authentication} and {@code joinSessionRequest}) with deterministic,
 * headless behavior:
 *
 * <ul>
 *   <li>{@link #authentication(String, AuthMetadata)} POSTs to
 *       {@code /api/login/simple/} with a fixed test username instead of
 *       delegating to {@code AuthenticationService} (which would open SWT
 *       dialogs).</li>
 *   <li>{@link #joinSessionRequest(User)} returns a preconfigured accept/reject
 *       decision instead of opening a {@code MessageDialog}.</li>
 * </ul>
 *
 * <p>All other inbound notifications ({@code init}, {@code peerInfo},
 * {@code peerJoined}, awareness updates, {@code sessionClosed}, …) are
 * inherited unchanged so tests exercise the real production dispatch paths.
 * Tests can observe reception via {@link #initFuture()} and
 * {@link #latestPeer()}.
 *
 * <p>Inbound {@code document/applyEdit} and {@code document/getBuffer} are
 * requests, not notifications, so recording them means recording the
 * <em>answer</em> too: either the inherited production path (a peer with a
 * real {@code CollaborationInstance} behind it) or, for a peer without one,
 * the {@link HeadlessDocuments} installed through {@link #setDocuments}.
 */
public class TestOCTMessageHandler extends OCTMessageHandler {

	private static final Logger LOG = Logger.getLogger(TestOCTMessageHandler.class.getName());

	private final String serverUrlNormalized;
	private final String username;
	private volatile Function<User, Boolean> joinPolicy = user -> true;
	private final CompletableFuture<InitData> initFuture = new CompletableFuture<>();
	private final AtomicReference<Peer> latestPeer = new AtomicReference<>();
	private final CompletableFuture<TextSelectionEvent> firstTextSelection = new CompletableFuture<>();
	private final CompletableFuture<String> firstEditorOpened = new CompletableFuture<>();
	private final CompletableFuture<Peer> firstPeerLeft = new CompletableFuture<>();

	/** Every inbound {@code document/applyEdit}, in arrival order. */
	private final List<ApplyEditParams> applyEdits = new CopyOnWriteArrayList<>();
	/**
	 * Every inbound {@code document/getBuffer}, in arrival order. The service
	 * process only sends these to recover from a client that broke a protocol
	 * rule or stopped answering, so an empty list is itself an assertion worth
	 * making: anything in here means this peer misbehaved.
	 */
	private final List<GetBufferParams> getBuffers = new CopyOnWriteArrayList<>();
	/** Every {@code error} notification the service process reported. */
	private final List<InternalError> errors = new CopyOnWriteArrayList<>();

	/**
	 * Answers inbound document requests for a peer with no workbench behind it;
	 * {@code null} for a peer that has a real {@code CollaborationInstance}
	 * (then the inherited production path answers instead).
	 */
	private volatile HeadlessDocuments documents;

	public TestOCTMessageHandler(String serverUrl, EventEmitter<CollaborationInstance> onSessionCreated,
			String username) {
		super(serverUrl, onSessionCreated);
		this.serverUrlNormalized = serverUrl.endsWith("/") ? serverUrl.substring(0, serverUrl.length() - 1) : serverUrl;
		this.username = username;
	}

	/** Set what {@link #joinSessionRequest} should return; default accepts. */
	public void setJoinPolicy(Function<User, Boolean> policy) {
		this.joinPolicy = policy;
	}

	/** Completes when the service process delivers the {@code init} notification. */
	public CompletableFuture<InitData> initFuture() {
		return initFuture;
	}

	/** Last peer info received (host peer id after handshake). */
	public Peer latestPeer() {
		return latestPeer.get();
	}

	/** Completes on the first {@code awareness/updateTextSelection} received. */
	public CompletableFuture<TextSelectionEvent> firstTextSelection() {
		return firstTextSelection;
	}

	/** Installs the stack that answers inbound document requests headlessly. */
	public void setDocuments(HeadlessDocuments documents) {
		this.documents = documents;
	}

	/** Every inbound {@code document/applyEdit} received so far, in arrival order. */
	public List<ApplyEditParams> applyEdits() {
		return applyEdits;
	}

	/**
	 * Every inbound {@code document/getBuffer} received so far. Non-empty means
	 * the service process had to recover this peer's buffer — i.e. the client
	 * broke a protocol rule.
	 */
	public List<GetBufferParams> getBuffers() {
		return getBuffers;
	}

	/** Every {@code error} the service process reported, in arrival order. */
	public List<InternalError> errors() {
		return errors;
	}

	/** Completes on the first {@code editorOpened} received. */
	public CompletableFuture<String> firstEditorOpened() {
		return firstEditorOpened;
	}

	/** Completes on the first {@code peerLeft} received. */
	public CompletableFuture<Peer> firstPeerLeft() {
		return firstPeerLeft;
	}

	// ---- Overridden hooks ----

	@Override
	public void authentication(String token, AuthMetadata metadata) {
		try {
			performSimpleLogin(token);
		} catch (IOException e) {
			LOG.log(Level.SEVERE, "Simple login failed for user " + username, e);
			throw new RuntimeException("Simple login failed", e);
		}
	}

	@Override
	public CompletableFuture<Boolean> joinSessionRequest(User user) {
		boolean accept = joinPolicy.apply(user);
		LOG.info("joinSessionRequest from '" + (user != null ? user.name : "?") + "' -> " + accept);
		return CompletableFuture.completedFuture(accept);
	}

	@Override
	public void init(InitData initData) {
		initFuture.complete(initData);
		super.init(initData);
	}

	@Override
	public void peerInfo(Peer peer) {
		latestPeer.set(peer);
		super.peerInfo(peer);
	}

	@Override
	public void peerLeft(Peer peer) {
		firstPeerLeft.complete(peer);
		super.peerLeft(peer);
	}

	@Override
	public void updateTextSelection(String url, ClientTextSelection[] selections) {
		firstTextSelection.complete(new TextSelectionEvent(url, selections));
		super.updateTextSelection(url, selections);
	}

	@Override
	public void editorOpened(String documentPath, String peerId) {
		firstEditorOpened.complete(documentPath);
		super.editorOpened(documentPath, peerId);
	}

	@Override
	public void error(InternalError error) {
		errors.add(error);
		super.error(error);
	}

	/**
	 * Records the request, then answers it — tee'ing the <em>answer</em> rather
	 * than only the parameters, because the service process acts on what it gets
	 * back here: a wrong {@code notOpen} silently stops that document syncing
	 * for the rest of the session.
	 */
	@Override
	public CompletableFuture<ApplyEditResult> applyEdit(ApplyEditParams params) {
		applyEdits.add(params);
		HeadlessDocuments headless = documents;
		return headless != null ? headless.applyEdit(params) : super.applyEdit(params);
	}

	/** See {@link #applyEdit}. */
	@Override
	public CompletableFuture<DocumentBuffer> getBuffer(GetBufferParams params) {
		getBuffers.add(params);
		HeadlessDocuments headless = documents;
		return headless != null ? headless.getBuffer(params) : super.getBuffer(params);
	}

	// ---- Event records ----

	public record TextSelectionEvent(String path, ClientTextSelection[] selections) {
	}

	// ---- HTTP helper ----

	private void performSimpleLogin(String pollToken) throws IOException {
		String body = "{\"token\":" + jsonString(pollToken) + ",\"user\":" + jsonString(username) + "}";
		byte[] bodyBytes = body.getBytes(StandardCharsets.UTF_8);
		URI uri = URI.create(serverUrlNormalized + "/api/login/simple/");
		HttpURLConnection conn = (HttpURLConnection) uri.toURL().openConnection();
		try {
			conn.setDoOutput(true);
			conn.setRequestMethod("POST");
			conn.setConnectTimeout(5_000);
			conn.setReadTimeout(10_000);
			conn.setRequestProperty("Content-Type", "application/json");
			conn.setRequestProperty("Content-Length", Integer.toString(bodyBytes.length));
			try (OutputStream out = conn.getOutputStream()) {
				out.write(bodyBytes);
			}
			int status = conn.getResponseCode();
			if (status / 100 != 2) {
				String errBody = readAll(conn.getErrorStream());
				throw new IOException("Simple login HTTP " + status + ": " + errBody);
			}
			// Drain the input to allow connection reuse.
			readAll(conn.getInputStream());
		} finally {
			conn.disconnect();
		}
	}

	private static String readAll(InputStream in) throws IOException {
		if (in == null) {
			return "";
		}
		try (in) {
			return new String(in.readAllBytes(), StandardCharsets.UTF_8);
		}
	}

	private static String jsonString(String raw) {
		StringBuilder sb = new StringBuilder("\"");
		for (int i = 0; i < raw.length(); i++) {
			char c = raw.charAt(i);
			switch (c) {
			case '"' -> sb.append("\\\"");
			case '\\' -> sb.append("\\\\");
			case '\n' -> sb.append("\\n");
			case '\r' -> sb.append("\\r");
			case '\t' -> sb.append("\\t");
			default -> {
				if (c < 0x20) {
					sb.append(String.format("\\u%04x", (int) c));
				} else {
					sb.append(c);
				}
			}
			}
		}
		sb.append("\"");
		return sb.toString();
	}
}
