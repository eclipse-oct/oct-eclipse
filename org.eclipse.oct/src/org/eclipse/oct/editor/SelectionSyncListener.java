/*
 * Copyright (c) 2026 TypeFox GmbH and others.
 * SPDX-License-Identifier: EPL-2.0
 */
package org.eclipse.oct.editor;

import java.util.logging.Logger;

import org.eclipse.jface.text.ITextSelection;
import org.eclipse.jface.viewers.ISelectionChangedListener;
import org.eclipse.jface.viewers.SelectionChangedEvent;
import org.eclipse.oct.protocol.ClientTextSelection;

/**
 * Listens for caret / selection changes and reports them via
 * {@code document/didChangeSelection}.
 */
public class SelectionSyncListener implements ISelectionChangedListener {

	private static final Logger LOG = Logger.getLogger(SelectionSyncListener.class.getName());

	private final VersionedDocument versionedDocument;
	private final String selfPeerId;

	public SelectionSyncListener(VersionedDocument versionedDocument, String selfPeerId) {
		this.versionedDocument = versionedDocument;
		this.selfPeerId = selfPeerId;
	}

	@Override
	public void selectionChanged(SelectionChangedEvent event) {
		if (!(event.getSelection() instanceof ITextSelection sel)) {
			return;
		}

		int start = sel.getOffset();
		int end = sel.getOffset() + sel.getLength();
		boolean isReversed = false; // JFace selection doesn't expose direction; safe default

		ClientTextSelection selection = new ClientTextSelection(selfPeerId, start, end, isReversed);
		try {
			versionedDocument.sendSelection(new ClientTextSelection[] { selection });
		} catch (Exception e) {
			LOG.warning("Failed to send text selection for " + versionedDocument.path() + ": " + e.getMessage());
		}
	}
}
