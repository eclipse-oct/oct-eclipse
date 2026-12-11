/*
 * Copyright (c) 2026 TypeFox GmbH and others.
 * SPDX-License-Identifier: EPL-2.0
 */
package org.eclipse.oct.internal.rpc;

import java.io.IOException;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.eclipse.core.runtime.FileLocator;
import org.eclipse.core.runtime.IPath;
import org.eclipse.core.runtime.Platform;
import org.eclipse.core.runtime.URIUtil;
import org.eclipse.lsp4j.jsonrpc.Launcher;
import org.eclipse.oct.internal.Activator;
import org.eclipse.oct.internal.auth.AuthenticationService;
import org.osgi.framework.Bundle;
import org.osgi.framework.FrameworkUtil;

/**
 * Manages the oct-service-process executable lifecycle and the JSON-RPC
 * launcher.
 */
public class ServiceProcess implements AutoCloseable {

	private static final Logger LOG = Logger.getLogger(ServiceProcess.class.getName());
	private static final String EXECUTABLE_BASE = "oct-bin/oct-service-process";
	/** An option name in a commander help line, e.g. {@code   -h, --help} or {@code   --client <client>}. */
	private static final Pattern HELP_OPTION = Pattern.compile("(?m)^\\s+(?:-\\w,\\s*)?--([\\w-]+)");
	/** An environment variable commander lists for an option; help wrapping may break the line after "env:". */
	private static final Pattern HELP_ENV = Pattern.compile("\\(env:\\s+(\\w+)\\)");
	private static final String AUTH_TOKEN_ENV = "OCT_AUTH_TOKEN";

	/** Shared by every session: on macOS the first start of a newly written binary takes ~1.5s. */
	private static Executable executable;

	private record Executable(Path path, Set<String> options, Set<String> envVars) {
	}

	private final String serverUrl;
	private final List<BaseMessageHandler> messageHandlers;
	private final Supplier<String> savedAuthTokenSupplier;

	private volatile Process currentProcess;
	private volatile Launcher<BaseMessageHandler.BaseRemoteInterface> jsonRpc;
	private volatile boolean closing;

	public ServiceProcess(String serverUrl, List<BaseMessageHandler> messageHandlers) {
		this(serverUrl, messageHandlers, () -> AuthenticationService.getInstance().getAuthToken(serverUrl));
	}

	/**
	 * @param savedAuthTokenSupplier supplies a previously saved auth token (or
	 *            {@code null}) for {@code serverUrl}, passed to the native
	 *            process via {@code OCT_AUTH_TOKEN} (or {@code --auth-token}
	 *            for binaries whose {@code --help} does not list it). The single-arg constructor
	 *            defaults to {@link AuthenticationService#getAuthToken}, which
	 *            touches Equinox secure storage and can trigger a master
	 *            password prompt on first access. Callers that don't need a
	 *            saved token — e.g. tests that always perform a fresh
	 *            simple-login — can pass {@code () -> null} to avoid touching
	 *            secure storage entirely.
	 */
	public ServiceProcess(String serverUrl, List<BaseMessageHandler> messageHandlers,
			Supplier<String> savedAuthTokenSupplier) {
		this.serverUrl = serverUrl;
		this.messageHandlers = messageHandlers;
		this.savedAuthTokenSupplier = savedAuthTokenSupplier;
		startProcess();
	}

	@SuppressWarnings("unchecked")
	public <T extends BaseMessageHandler.BaseRemoteInterface> T getOctService() {
		Launcher<BaseMessageHandler.BaseRemoteInterface> launcher = jsonRpc;
		if (launcher == null) {
			throw new IllegalStateException("ServiceProcess is not initialized");
		}
		return (T) launcher.getRemoteProxy();
	}

	private void startProcess() {
		Executable exe;
		try {
			exe = executable();
		} catch (IOException e) {
			LOG.log(Level.SEVERE, "Failed to extract OCT service executable", e);
			return;
		}

		try {
			String savedAuthToken = savedAuthTokenSupplier.get();
			// Unlike the environment, a command line is readable by every local user
			boolean tokenViaEnv = exe.envVars().contains(AUTH_TOKEN_ENV);

			List<String> command = new ArrayList<>();
			command.add(exe.path().toString());
			command.add("--server-address=" + serverUrl);
			if (savedAuthToken != null && !tokenViaEnv) {
				command.add("--auth-token=" + savedAuthToken);
			}
			addOptionIfSupported(command, exe, "client",
					"OCT_ECLIPSE@" + Activator.getInstance().getBundle().getVersion().toString());
			ProcessBuilder pb = new ProcessBuilder(command);
			pb.environment().remove(AUTH_TOKEN_ENV);
			if (savedAuthToken != null && tokenViaEnv) {
				pb.environment().put(AUTH_TOKEN_ENV, savedAuthToken);
			}
			pb.redirectErrorStream(false);
			Process started = pb.start();
			currentProcess = started;

			started.onExit().thenRun(() -> {
				currentProcess = null;
				if (closing) {
					return;
				}
				// Dying on its own is always a failure, and one that is otherwise
				// close to undiagnosable: the next JSON-RPC write reports it as a
				// bare "Stream closed" from the JDK's NullOutputStream (the dead
				// process's stdin pipe), naming neither the exit code nor anything
				// the process printed on its way out.
				LOG.log(Level.SEVERE, "OCT service process exited unexpectedly with code " + started.exitValue()
						+ describeStderr(started));
			});

			List<Class<?>> remoteInterfaces = new ArrayList<>();
			for (BaseMessageHandler h : messageHandlers) {
				remoteInterfaces.add(h.getRemoteInterface());
			}

			List<Object> localServices = new ArrayList<>(messageHandlers);

			@SuppressWarnings({ "unchecked", "rawtypes" })
			List<Class<? extends BaseMessageHandler.BaseRemoteInterface>> typedInterfaces = (List) remoteInterfaces;

			Launcher.Builder<BaseMessageHandler.BaseRemoteInterface> builder = new Launcher.Builder<BaseMessageHandler.BaseRemoteInterface>()
					.setLocalServices(localServices).setClassLoader(OCTService.class.getClassLoader())
					.setRemoteInterfaces(typedInterfaces).setInput(started.getInputStream())
					.setOutput(started.getOutputStream()).configureGson(BinaryDataAdapter::registerAll);

			jsonRpc = builder.create();
			jsonRpc.startListening();

		} catch (IOException e) {
			LOG.log(Level.SEVERE, "Failed to start OCT service process", e);
		}
	}

	/** Re-resolved if the file is gone, e.g. the OSGi cache copy of a jar-shaped fragment was cleaned. */
	private static synchronized Executable executable() throws IOException {
		if (executable == null || !Files.isExecutable(executable.path())) {
			Path path = locateExecutable();
			String help = readHelp(path);
			executable = new Executable(path, matches(HELP_OPTION, help), matches(HELP_ENV, help));
		}
		return executable;
	}

	/**
	 * The binary in its {@code org.eclipse.oct.binary.*} fragment, run in place:
	 * the fragments install unpacked ({@code Eclipse-BundleShape: dir}).
	 */
	private static Path locateExecutable() throws IOException {
		String os = Platform.getOS();
		String arch = Platform.getOSArch();

		String suffix = "";
		String platformKey;
		if (Platform.OS_WIN32.equals(os)) {
			suffix = ".exe";
			platformKey = "win32";
		} else if (Platform.OS_MACOSX.equals(os)) {
			platformKey = Platform.ARCH_AARCH64.equals(arch) ? "darwin-arm64" : "darwin-x64";
		} else {
			platformKey = Platform.ARCH_AARCH64.equals(arch) ? "linux-arm64" : "linux-x64";
		}

		String resourcePath = EXECUTABLE_BASE + "-" + platformKey + suffix;
		// Deliberately no fallback to an unsuffixed name: the binary is a native
		// executable, so a build that only produced one platform's binary would
		// otherwise be handed to every other platform, where it starts and dies
		// instantly instead of saying what is wrong.
		Bundle bundle = FrameworkUtil.getBundle(ServiceProcess.class);
		URL entry = bundle != null ? FileLocator.find(bundle, IPath.fromPortableString(resourcePath)) : null;
		if (entry == null) {
			throw new IOException("No oct-service-process binary for " + os + "/" + arch
					+ " in this installation (expected " + resourcePath
					+ ", which ships in the org.eclipse.oct.binary.* fragment for this platform)");
		}

		// A jar-shaped fragment (e.g. in a test runtime) is unpacked into the OSGi cache once
		Path path;
		try {
			path = URIUtil.toFile(URIUtil.toURI(FileLocator.toFileURL(entry))).toPath();
		} catch (URISyntaxException e) {
			throw new IOException("Cannot resolve the oct-service-process binary at " + entry, e);
		}
		// p2 sets the bit at install time (META-INF/p2.inf); a cache copy or a dev checkout may lack it
		if (!Files.isExecutable(path) && !path.toFile().setExecutable(true)) {
			throw new IOException(path + " is not executable and cannot be made so");
		}
		return path;
	}

	/** Older service processes exit on an unknown option, so optional ones are only passed when listed. */
	private static void addOptionIfSupported(List<String> command, Executable exe, String option, String value) {
		if (exe.options().contains(option)) {
			command.add("--" + option + "=" + value);
		}
	}

	private static Set<String> matches(Pattern pattern, String help) {
		Set<String> found = new HashSet<>();
		Matcher matcher = pattern.matcher(help);
		while (matcher.find()) {
			found.add(matcher.group(1));
		}
		return found;
	}

	/** Empty if the help cannot be read, which leaves out every optional argument. */
	private static String readHelp(Path executable) {
		Process help = null;
		try {
			help = new ProcessBuilder(executable.toString(), "--help").redirectErrorStream(true).start();
			if (!help.waitFor(5, TimeUnit.SECONDS)) {
				LOG.warning("oct-service-process --help did not finish, starting it without optional arguments");
				return "";
			}
			return new String(help.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
		} catch (IOException e) {
			LOG.log(Level.WARNING, "Could not read the options of oct-service-process", e);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		} finally {
			if (help != null && help.isAlive()) {
				help.destroyForcibly();
			}
		}
		return "";
	}

	/** Best effort: the process reaper may already have closed the drained stream. */
	private static String describeStderr(Process process) {
		try {
			String stderr = new String(process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
			return stderr.isBlank() ? " (no stderr output)" : ":\n" + stderr;
		} catch (IOException e) {
			return " (stderr unavailable: " + e.getMessage() + ")";
		}
	}

	@Override
	public void close() {
		closing = true;
		Process process = currentProcess;
		try {
			if (process != null) {
				process.destroy();
				process.waitFor(2, TimeUnit.SECONDS);
				if (process.isAlive()) {
					process.destroyForcibly();
				}
				currentProcess = null;
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
		jsonRpc = null;
	}
}
