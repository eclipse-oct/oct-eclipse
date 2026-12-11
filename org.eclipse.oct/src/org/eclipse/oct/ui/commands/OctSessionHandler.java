/*
 * Copyright (c) 2026 TypeFox GmbH and others.
 * SPDX-License-Identifier: EPL-2.0
 */
package org.eclipse.oct.ui.commands;

import java.util.ArrayList;
import java.util.List;

import org.eclipse.core.commands.AbstractHandler;
import org.eclipse.oct.internal.SessionService;
import org.eclipse.oct.util.UIThread;
import org.eclipse.ui.PlatformUI;
import org.eclipse.ui.services.IEvaluationService;

/**
 * Re-evaluates command enablement when a session starts or ends so toolbar
 * icons (Host / Join / Close / …) update immediately.
 */
public abstract class OctSessionHandler extends AbstractHandler {

	private final List<Runnable> unsubs = new ArrayList<>();
	private boolean hooked;

	protected OctSessionHandler() {
		hook();
	}

	protected static boolean hasOpenSession() {
		SessionService svc = SessionService.getInstance();
		return svc != null && !svc.getAllInstances().isEmpty();
	}

	@Override
	public final boolean isEnabled() {
		hook();
		return computeEnabled();
	}

	protected abstract boolean computeEnabled();

	private void hook() {
		if (hooked) {
			return;
		}
		SessionService svc = SessionService.getInstance();
		if (svc == null) {
			return;
		}
		hooked = true;
		unsubs.add(svc.onSessionCreated.onEvent(__ -> onSessionStateChanged()));
		unsubs.add(svc.onSessionClosed.onEvent(__ -> onSessionStateChanged()));
		// No sweep for the initial value: this runs from isEnabled(), i.e. from
		// inside the very query a sweep would re-trigger.
		UIThread.asyncExec(() -> setBaseEnabled(computeEnabled()));
	}

	private void onSessionStateChanged() {
		UIThread.asyncExec(() -> {
			setBaseEnabled(computeEnabled());
			requestEnablementSweep();
		});
	}

	private static void requestEnablementSweep() {
		if (!PlatformUI.isWorkbenchRunning()) {
			return;
		}
		IEvaluationService evaluation = PlatformUI.getWorkbench().getService(IEvaluationService.class);
		if (evaluation != null) {
			evaluation.requestEvaluation("org.eclipse.oct.sessionActive");
		}
	}

	@Override
	public void dispose() {
		for (Runnable u : unsubs) {
			u.run();
		}
		unsubs.clear();
		super.dispose();
	}
}
