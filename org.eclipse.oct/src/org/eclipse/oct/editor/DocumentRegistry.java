/*
 * Copyright (c) 2026 TypeFox GmbH and others.
 * SPDX-License-Identifier: EPL-2.0
 */
package org.eclipse.oct.editor;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import org.eclipse.jface.text.IDocument;
import org.eclipse.oct.protocol.ApplyEditParams;
import org.eclipse.oct.protocol.ApplyEditResult;
import org.eclipse.oct.protocol.ApplyEditResultKind;
import org.eclipse.oct.protocol.DocumentBuffer;
import org.eclipse.oct.protocol.GetBufferParams;
import org.eclipse.oct.util.OctPaths;

/**
 * Owns every {@link VersionedDocument} of one session: the {@code openId}
 * counter (one per registry, shared by every document it opens) and the
 * dispatch of inbound {@code document/applyEdit}/{@code document/getBuffer}
 * to the right one. Workbench-free, like {@link VersionedDocument} itself.
 *
 * <p>
 * Keeps a reference count per path rather than a bare map entry. Today it
 * never exceeds 1 — {@link EditorManager#registerEditor} refuses a second
 * tracked editor for the same path — but that is the seam a later change
 * allowing several editors on one document hangs off: incrementing on each
 * additional editor and only sending {@code document/close} at zero.
 */
public class DocumentRegistry {

	private static class Entry {
		VersionedDocument document;
		int refCount;
	}

	private final Map<String, Entry> entries = new ConcurrentHashMap<>();
	private final AtomicInteger nextOpenId = new AtomicInteger();
	private final VersionedDocument.DocumentSender sender;

	public DocumentRegistry(VersionedDocument.DocumentSender sender) {
		this.sender = sender;
	}

	/**
	 * Opens {@code document} for {@code path}, or attaches another reference to
	 * it if already open, returning the existing {@link VersionedDocument}
	 * rather than creating a second one for the same path.
	 */
	public VersionedDocument open(String path, IDocument document) {
		Entry entry = entries.computeIfAbsent(OctPaths.normalize(path), key -> new Entry());
		if (entry.document == null) {
			entry.document = new VersionedDocument(path, document, sender, nextOpenId.incrementAndGet());
			entry.document.open();
		}
		entry.refCount++;
		return entry.document;
	}

	/** Releases one reference; sends {@code document/close} only once none remain. */
	public void close(String path) {
		String key = OctPaths.normalize(path);
		Entry entry = entries.get(key);
		if (entry == null) {
			return;
		}
		entry.refCount--;
		if (entry.refCount <= 0) {
			entry.document.close();
			entries.remove(key);
		}
	}

	public VersionedDocument get(String path) {
		Entry entry = entries.get(OctPaths.normalize(path));
		return entry != null ? entry.document : null;
	}

	/** Resumes a detached document under a freshly minted {@code openId}. */
	public void reopen(String path) {
		VersionedDocument document = get(path);
		if (document != null) {
			document.reopen(nextOpenId.incrementAndGet());
		}
	}

	public ApplyEditResult applyEdit(ApplyEditParams params) {
		VersionedDocument document = get(params.path);
		if (document == null) {
			return new ApplyEditResult(ApplyEditResultKind.notOpen);
		}
		return document.applyEdit(params);
	}

	public DocumentBuffer getBuffer(GetBufferParams params) {
		VersionedDocument document = get(params.path);
		return document != null ? document.getBuffer(params) : null;
	}

	/** Closes every open document, e.g. when the session ends. */
	public void closeAll() {
		entries.values().forEach(entry -> entry.document.close());
		entries.clear();
	}
}
