/*
 * Copyright (c) 2026 TypeFox GmbH and others.
 * SPDX-License-Identifier: EPL-2.0
 */
package org.eclipse.oct.tests;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.eclipse.core.resources.IFile;
import org.eclipse.core.resources.IProject;
import org.eclipse.oct.internal.CollaborationInstance;
import org.eclipse.oct.protocol.FileContent;
import org.eclipse.oct.protocol.SessionData;
import org.eclipse.oct.protocol.Workspace;
import org.eclipse.oct.tests.support.EclipseTestProjects;
import org.eclipse.oct.tests.support.OctTestServer;
import org.eclipse.oct.tests.support.TestPeer;
import org.eclipse.oct.util.OctPaths;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestInstance.Lifecycle;

/**
 * A guest the host blocked gets every {@code fileSystem/*} request refused, see
 * {@code CollaborationInstance.setBlocked}.
 */
@TestInstance(Lifecycle.PER_CLASS)
class BlockPeerTest {

	private static final String CONTENT = "host content";

	private String serverUrl;
	private TestPeer host;
	private TestPeer guest;
	private IProject hostProject;
	private IFile hostFile;
	private String octPath;
	private String hostId;
	private String guestId;

	@BeforeAll
	void startServer() {
		serverUrl = OctTestServer.ensureStarted().serverUrl();
	}

	@BeforeEach
	void establishSession() throws Exception {
		hostProject = EclipseTestProjects.createProject("block-host");
		hostFile = EclipseTestProjects.writeFile(hostProject, "test.txt", CONTENT);
		octPath = OctPaths.fromHostResource(hostFile);

		host = new TestPeer(serverUrl, "host", TestPeer.Role.HOST);
		guest = new TestPeer(serverUrl, "guest", TestPeer.Role.GUEST);

		SessionData hostSession = host.createRoom(hostProject,
				new Workspace(hostProject.getName(), new String[] { hostProject.getName() }));
		guest.joinRoom(hostSession.roomId);
		guest.awaitInit(30, TimeUnit.SECONDS);
		hostId = guest.hostPeerId();
		guestId = awaitGuestOnHost(host.collaborationInstance());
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
	@DisplayName("a blocked guest can neither read nor write the host's files, and can again once unblocked")
	void blockedGuestIsRefusedFileAccess() throws Exception {
		assertArrayEquals(CONTENT.getBytes(StandardCharsets.UTF_8), readFile().content,
				"an unblocked guest must be able to read the host's file");

		host.collaborationInstance().setBlocked(guestId, true);

		assertThrows(ExecutionException.class, this::readFile, "a blocked guest's readFile must be refused");
		assertThrows(ExecutionException.class,
				() -> guest.fileSystemService().readDir(hostProject.getName(), hostId).get(15, TimeUnit.SECONDS),
				"a blocked guest's readDir must be refused");
		assertThrows(ExecutionException.class,
				() -> guest.fileSystemService()
						.writeFile(octPath, new FileContent("overwritten".getBytes(StandardCharsets.UTF_8)), hostId)
						.get(15, TimeUnit.SECONDS),
				"a blocked guest's writeFile must be refused");
		assertEquals(CONTENT, new String(hostFile.getContents().readAllBytes(), StandardCharsets.UTF_8),
				"a blocked guest's writeFile must not reach the host's file");

		host.collaborationInstance().setBlocked(guestId, false);

		assertArrayEquals(CONTENT.getBytes(StandardCharsets.UTF_8), readFile().content,
				"an unblocked guest must be able to read the host's file again");
	}

	@Test
	@DisplayName("a blocked guest that rejoins under a new peer id is still blocked")
	void blockSurvivesRejoin() throws Exception {
		CollaborationInstance instance = host.collaborationInstance();
		instance.setBlocked(guestId, true);

		guest.leaveSession();
		host.firstPeerLeft().get(15, TimeUnit.SECONDS);
		awaitNoGuestOnHost(instance);

		guest = new TestPeer(serverUrl, "guest", TestPeer.Role.GUEST);
		guest.joinRoom(host.sessionData().roomId);
		guest.awaitInit(30, TimeUnit.SECONDS);
		String rejoinedId = awaitGuestOnHost(instance);

		assertNotEquals(guestId, rejoinedId, "the server must hand the rejoined guest a new peer id");
		assertTrue(instance.isBlocked(rejoinedId), "the block must carry over to the rejoined guest");
		assertThrows(ExecutionException.class, this::readFile, "the rejoined guest's readFile must be refused");
	}

	private FileContent readFile() throws Exception {
		return guest.fileSystemService().readFile(octPath, hostId).get(15, TimeUnit.SECONDS);
	}

	private static void awaitNoGuestOnHost(CollaborationInstance instance) throws Exception {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
		while (!instance.guests.isEmpty()) {
			if (System.nanoTime() > deadline) {
				throw new TimeoutException("Host never dropped the leaving guest");
			}
			Thread.sleep(50);
		}
	}

	private static String awaitGuestOnHost(CollaborationInstance instance) throws Exception {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
		while (instance.guests.isEmpty()) {
			if (System.nanoTime() > deadline) {
				throw new TimeoutException("Host never recorded a joined guest (peerJoined missing)");
			}
			Thread.sleep(50);
		}
		return instance.guests.get(0).id;
	}
}
