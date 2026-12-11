/*
 * Copyright (c) 2026 TypeFox GmbH and others.
 * SPDX-License-Identifier: EPL-2.0
 */
package org.eclipse.oct.internal.fs;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.logging.Logger;

import org.eclipse.core.resources.IContainer;
import org.eclipse.core.resources.IFile;
import org.eclipse.core.resources.IFolder;
import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.IResource;
import org.eclipse.core.resources.IWorkspaceRunnable;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.IPath;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.NullProgressMonitor;
import org.eclipse.oct.protocol.FileContent;
import org.eclipse.oct.protocol.FileSystemStat;
import org.eclipse.oct.protocol.FileType;
import org.eclipse.oct.util.OctPaths;

/**
 * Host-side workspace file system service. Provides file operations over the
 * Eclipse workspace API.
 */
public class WorkspaceFileSystemService implements WorkspaceFileSystemServiceHolder {

	private static final Logger LOG = Logger.getLogger(WorkspaceFileSystemService.class.getName());

	private final IProject project;

	public WorkspaceFileSystemService(IProject project) {
		this.project = project;
	}

	public IProject getProject() {
		return project;
	}

	public FileSystemStat stat(String path) {
		IResource resource = findMember(path);
		if (resource == null || !resource.exists()) {
			LOG.fine("stat: no resource found for path '" + path + "' (project '" + project.getName()
					+ "', resolved relative path '" + toRelativePath(path) + "')");
			return null;
		}

		FileType type = getFileType(resource);
		// Epoch millis, not getModificationStamp(): that is a change counter, not a time
		long mtime = resource.getLocalTimeStamp();
		long ctime = creationTime(resource, mtime);
		long size = 0;
		if (resource instanceof IFile file) {
			try {
				size = file.getLocation().toFile().length();
			} catch (Exception ignored) {
			}
		}
		return new FileSystemStat(type, mtime, ctime, size, null);
	}

	private static long creationTime(IResource resource, long fallback) {
		IPath location = resource.getLocation();
		if (location == null) {
			return fallback;
		}
		try {
			return Files.readAttributes(location.toFile().toPath(), BasicFileAttributes.class).creationTime().toMillis();
		} catch (IOException e) {
			return fallback;
		}
	}

	public FileContent readFile(String path) {
		IResource resource = findMember(path);
		if (!(resource instanceof IFile file) || !file.exists()) {
			return null;
		}
		try {
			byte[] bytes = file.getContents().readAllBytes();
			return new FileContent(bytes);
		} catch (CoreException | IOException e) {
			LOG.warning("Failed to read file: " + path + " - " + e.getMessage());
			return null;
		}
	}

	public Map<String, FileType> readDir(String path) {
		IResource resource = findMember(path);
		if (!(resource instanceof IContainer container) || !container.exists()) {
			return Map.of();
		}
		Map<String, FileType> result = new HashMap<>();
		try {
			for (IResource child : container.members()) {
				if (IgnoreMatcher.isIgnored(child.getName())) {
					continue;
				}
				result.put(child.getName(), getFileType(child));
			}
		} catch (CoreException e) {
			LOG.warning("Failed to readDir: " + path + " - " + e.getMessage());
		}
		return result;
	}

	public CompletableFuture<Void> mkdir(String pathStr) {
		return runInWorkspace(monitor -> {
			IPath relPath = toRelativePath(pathStr);
			IFolder folder = project.getFolder(relPath);
			createFolderHierarchy(folder, monitor);
		});
	}

	public CompletableFuture<Void> writeFile(String pathStr, FileContent content) {
		return runInWorkspace(monitor -> {
			IPath relPath = toRelativePath(pathStr);
			IFile file = project.getFile(relPath);

			// Ensure parent folders exist
			if (!file.getParent().exists()) {
				if (file.getParent() instanceof IFolder parentFolder) {
					createFolderHierarchy(parentFolder, monitor);
				}
			}

			ByteArrayInputStream stream = new ByteArrayInputStream(
					content.content != null ? content.content : new byte[0]);
			if (!file.exists()) {
				file.create(stream, true, monitor);
			} else {
				file.setContents(stream, true, false, monitor);
			}
		});
	}

	public CompletableFuture<Void> delete(String pathStr) {
		return runInWorkspace(monitor -> {
			IResource resource = findMember(pathStr);
			if (resource != null && resource.exists()) {
				resource.delete(true, monitor);
			}
		});
	}

	public CompletableFuture<Void> rename(String oldPath, String newPath) {
		return runInWorkspace(monitor -> {
			IResource resource = findMember(oldPath);
			if (resource == null || !resource.exists()) {
				return;
			}
			IPath newRelPath = toRelativePath(newPath);
			IPath newFullPath = project.getFullPath().append(newRelPath);
			resource.move(newFullPath, true, monitor);
		});
	}

	/**
	 * Finds a resource relative to the project by path (which may include the
	 * project name as prefix).
	 */
	public IResource findMember(String path) {
		IPath relPath = toRelativePath(path);
		if (relPath.isEmpty()) {
			return project;
		}
		return project.findMember(relPath);
	}

	private IPath toRelativePath(String path) {
		return OctPaths.toHostProjectRelativePath(path, project.getName());
	}

	private void createFolderHierarchy(IFolder folder, IProgressMonitor monitor)
			throws CoreException {
		if (folder.exists()) {
			return;
		}
		if (folder.getParent() instanceof IFolder parentFolder && !parentFolder.exists()) {
			createFolderHierarchy(parentFolder, monitor);
		}
		folder.create(true, true, monitor);
	}

	private FileType getFileType(IResource resource) {
		if (resource.isLinked()) {
			return FileType.SymbolicLink;
		}
		return switch (resource.getType()) {
		case IResource.FILE -> FileType.File;
		case IResource.FOLDER, IResource.PROJECT -> FileType.Directory;
		default -> FileType.Unknown;
		};
	}

	private CompletableFuture<Void> runInWorkspace(IWorkspaceRunnable runnable) {
		CompletableFuture<Void> future = new CompletableFuture<>();
		CompletableFuture.runAsync(() -> {
			try {
				ResourcesPlugin.getWorkspace().run(runnable, new NullProgressMonitor());
				future.complete(null);
			} catch (CoreException e) {
				future.completeExceptionally(e);
			}
		});
		return future;
	}
}
