/*
 * Copyright (c) 2026 TypeFox GmbH and others.
 * SPDX-License-Identifier: EPL-2.0
 */
package org.eclipse.oct.ui;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import org.eclipse.jface.action.IMenuManager;
import org.eclipse.jface.action.Separator;
import org.eclipse.jface.layout.GridDataFactory;
import org.eclipse.jface.layout.GridLayoutFactory;
import org.eclipse.jface.layout.TableColumnLayout;
import org.eclipse.jface.viewers.ArrayContentProvider;
import org.eclipse.jface.viewers.ColumnLabelProvider;
import org.eclipse.jface.viewers.ColumnViewerToolTipSupport;
import org.eclipse.jface.viewers.ColumnWeightData;
import org.eclipse.jface.viewers.TableViewer;
import org.eclipse.jface.viewers.TableViewerColumn;
import org.eclipse.oct.editor.EditorManager;
import org.eclipse.oct.internal.CollaborationInstance;
import org.eclipse.oct.internal.SessionService;
import org.eclipse.oct.protocol.Peer;
import org.eclipse.oct.util.OctPaths;
import org.eclipse.oct.util.UIThread;
import org.eclipse.swt.SWT;
import org.eclipse.swt.custom.ScrolledComposite;
import org.eclipse.swt.graphics.Color;
import org.eclipse.swt.graphics.Cursor;
import org.eclipse.swt.graphics.Font;
import org.eclipse.swt.graphics.FontData;
import org.eclipse.swt.graphics.GC;
import org.eclipse.swt.graphics.Image;
import org.eclipse.swt.graphics.ImageData;
import org.eclipse.swt.graphics.PaletteData;
import org.eclipse.swt.graphics.Point;
import org.eclipse.swt.graphics.RGB;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Label;
import org.eclipse.swt.widgets.ScrollBar;
import org.eclipse.swt.widgets.Table;
import org.eclipse.swt.widgets.TableItem;
import org.eclipse.ui.ISharedImages;
import org.eclipse.ui.PlatformUI;
import org.eclipse.ui.handlers.IHandlerService;
import org.eclipse.ui.menus.CommandContributionItem;
import org.eclipse.ui.menus.CommandContributionItemParameter;
import org.eclipse.ui.part.ViewPart;

/**
 * Session view: participants in a table with color, role, file, and follow
 * icons.
 */
public class SessionView extends ViewPart {

	public static final String ID = "org.eclipse.oct.sessionView";

	private static final int ICON_SIZE = 16;
	private static final int FILE_COLUMN = 2;
	private static final int BLOCK_COLUMN = 4;

	private Composite root;
	private Composite emptyPage;
	private Composite sessionPage;
	private Label roleLabel;
	private Label titleLabel;
	private Font roleFont;
	private TableViewer viewer;

	private Image checkboxCheckedImage;
	private Image checkboxUncheckedImage;
	private RGB checkboxColor;
	private Image fileImage;
	private Cursor handCursor;
	private final Map<RGB, Image> colorDots = new HashMap<>();

	private Runnable unsubscribeSessionCreated;
	private Runnable unsubscribeSessionClosed;
	private final List<Runnable> presenceUnsubs = new ArrayList<>();

	private record Participant(Peer peer, boolean self, boolean host, boolean canFollow, boolean canBlock) {
	}

	@Override
	public void createPartControl(Composite parent) {
		IMenuManager viewMenu = getViewSite().getActionBars().getMenuManager();
		viewMenu.add(new CommandContributionItem(new CommandContributionItemParameter(getSite(), null,
				"org.eclipse.oct.hostSession", CommandContributionItem.STYLE_PUSH)));
		viewMenu.add(new CommandContributionItem(new CommandContributionItemParameter(getSite(), null,
				"org.eclipse.oct.joinSession", CommandContributionItem.STYLE_PUSH)));

		viewMenu.add(new Separator());
		viewMenu.add(new CommandContributionItem(new CommandContributionItemParameter(getSite(), null,
				"org.eclipse.oct.closeSession", CommandContributionItem.STYLE_PUSH)));

		viewMenu.add(new Separator());
		viewMenu.add(new CommandContributionItem(new CommandContributionItemParameter(getSite(), null,
				"org.eclipse.oct.logout", CommandContributionItem.STYLE_PUSH)));

		fileImage = PlatformUI.getWorkbench().getSharedImages().getImage(ISharedImages.IMG_OBJ_FILE);
		handCursor = new Cursor(parent.getDisplay(), SWT.CURSOR_HAND);

		root = new Composite(parent, SWT.NONE);
		GridLayoutFactory.fillDefaults().applyTo(root);
		root.setBackgroundMode(SWT.INHERIT_DEFAULT);

		createEmptyPage(root);
		createSessionPage(root);

		SessionService svc = SessionService.getInstance();
		if (svc != null) {
			unsubscribeSessionCreated = svc.onSessionCreated.onEvent(instance -> {
				bindInstance(instance);
				refresh();
			});
			unsubscribeSessionClosed = svc.onSessionClosed.onEvent(__ -> refresh());
			svc.getAllInstances().values().forEach(this::bindInstance);
		}

		refresh();
	}

	private void createEmptyPage(Composite parent) {
		ScrolledComposite scroller = new ScrolledComposite(parent, SWT.V_SCROLL);
		emptyPage = scroller;
		GridDataFactory.fillDefaults().grab(true, true).applyTo(scroller);
		scroller.setExpandHorizontal(true);
		scroller.setExpandVertical(true);

		Composite content = new Composite(scroller, SWT.NONE);
		GridLayoutFactory.fillDefaults().margins(16, 20).applyTo(content);
		scroller.setContent(content);

		scroller.setBackgroundMode(SWT.INHERIT_DEFAULT);
		content.setBackgroundMode(SWT.INHERIT_DEFAULT);

		EmptySessionPanel hero = new EmptySessionPanel(content, this::runCommand);
		GridDataFactory.fillDefaults().grab(true, true).align(SWT.FILL, SWT.CENTER).applyTo(hero);

		ScrollBar bar = scroller.getVerticalBar();
		if (bar != null) {
			bar.setIncrement(16);
		}
		// Recomputed per resize rather than set once, because the hint label
		// wraps: how tall the content needs to be depends on how wide it is.
		scroller.addListener(SWT.Resize, __ -> updateEmptyPageExtent(scroller, content));
		updateEmptyPageExtent(scroller, content);
	}

	private static void updateEmptyPageExtent(ScrolledComposite scroller, Composite content) {
		int width = scroller.getClientArea().width;
		if (width <= 0) {
			return;
		}
		scroller.setMinHeight(content.computeSize(width, SWT.DEFAULT).y);
		ScrollBar bar = scroller.getVerticalBar();
		if (bar != null) {
			bar.setPageIncrement(Math.max(bar.getIncrement(), scroller.getClientArea().height));
		}
	}

	private void runCommand(String commandId) {
		var handlers = getSite().getService(IHandlerService.class);
		if (handlers == null) {
			return;
		}
		try {
			handlers.executeCommand(commandId, null);
		} catch (Exception ignored) {
		}
	}

	private void createSessionPage(Composite parent) {
		sessionPage = new Composite(parent, SWT.NONE);
		GridDataFactory.fillDefaults().grab(true, true).applyTo(sessionPage);
		GridLayoutFactory.fillDefaults().margins(8, 8).spacing(0, 6).applyTo(sessionPage);

		Composite header = new Composite(sessionPage, SWT.NONE);
		GridDataFactory.fillDefaults().grab(true, false).applyTo(header);
		GridLayoutFactory.fillDefaults().numColumns(2).spacing(8, 0).applyTo(header);

		roleLabel = new Label(header, SWT.NONE);
		FontData[] fd = roleLabel.getFont().getFontData();
		for (FontData d : fd) {
			d.setStyle(SWT.BOLD);
		}
		roleFont = new Font(parent.getDisplay(), fd);
		roleLabel.setFont(roleFont);
		GridDataFactory.swtDefaults().align(SWT.LEFT, SWT.CENTER).applyTo(roleLabel);

		titleLabel = new Label(header, SWT.WRAP);
		titleLabel.setForeground(parent.getDisplay().getSystemColor(SWT.COLOR_WIDGET_DARK_SHADOW));
		GridDataFactory.fillDefaults().grab(true, false).align(SWT.FILL, SWT.CENTER).applyTo(titleLabel);

		Composite tableHost = new Composite(sessionPage, SWT.NONE);
		GridDataFactory.fillDefaults().grab(true, true).applyTo(tableHost);
		TableColumnLayout columns = new TableColumnLayout();
		tableHost.setLayout(columns);

		viewer = new TableViewer(tableHost, SWT.FULL_SELECTION | SWT.SINGLE | SWT.BORDER | SWT.V_SCROLL);
		Table table = viewer.getTable();
		table.setHeaderVisible(true);
		table.setLinesVisible(true);
		viewer.setContentProvider(ArrayContentProvider.getInstance());
		ColumnViewerToolTipSupport.enableFor(viewer);

		TableViewerColumn nameCol = new TableViewerColumn(viewer, SWT.NONE);
		nameCol.getColumn().setText("Participant");
		columns.setColumnData(nameCol.getColumn(), new ColumnWeightData(40, 120, true));
		nameCol.setLabelProvider(new ColumnLabelProvider() {
			@Override
			public String getText(Object element) {
				return peerName(((Participant) element).peer());
			}

			@Override
			public Image getImage(Object element) {
				Participant p = (Participant) element;
				CollaborationInstance inst = findActiveInstance(SessionService.getInstance());
				if (inst == null || p.peer().id == null) {
					return null;
				}
				return colorDot(inst.peerColors.getColor(p.peer().id));
			}
		});

		TableViewerColumn roleCol = new TableViewerColumn(viewer, SWT.NONE);
		roleCol.getColumn().setText("Role");
		columns.setColumnData(roleCol.getColumn(), new ColumnWeightData(18, 64, true));
		roleCol.setLabelProvider(new ColumnLabelProvider() {
			@Override
			public String getText(Object element) {
				Participant p = (Participant) element;
				if (p.self() && p.host()) {
					return "You · Host";
				}
				if (p.self()) {
					return "You";
				}
				if (p.host()) {
					return "Host";
				}
				return "Guest";
			}
		});

		TableViewerColumn fileCol = new TableViewerColumn(viewer, SWT.NONE);
		fileCol.getColumn().setText("File");
		columns.setColumnData(fileCol.getColumn(), new ColumnWeightData(32, 80, true));
		fileCol.setLabelProvider(new ColumnLabelProvider() {
			@Override
			public String getText(Object element) {
				String path = peerFilePath((Participant) element);
				return path == null ? "" : fileLabel(path);
			}

			@Override
			public Image getImage(Object element) {
				return peerFilePath((Participant) element) == null ? null : fileImage;
			}

			@Override
			public Color getForeground(Object element) {
				if (peerFilePath((Participant) element) == null) {
					return null;
				}
				return table.getDisplay().getSystemColor(SWT.COLOR_LINK_FOREGROUND);
			}

			@Override
			public String getToolTipText(Object element) {
				return peerFilePath((Participant) element);
			}
		});

		TableViewerColumn followCol = new TableViewerColumn(viewer, SWT.NONE);
		followCol.getColumn().setText("Follow");
		columns.setColumnData(followCol.getColumn(), new ColumnWeightData(10, 48, true));
		followCol.setLabelProvider(new ColumnLabelProvider() {
			@Override
			public String getText(Object element) {
				return "";
			}

			@Override
			public Image getImage(Object element) {
				Participant p = (Participant) element;
				if (!p.canFollow()) {
					return null;
				}
				// Only one row is ever checked: EditorManager tracks a single
				// followingPeerId, so following a new peer automatically
				// un-checks whichever row was checked before.
				return checkboxImage(isFollowing(p));
			}

			@Override
			public String getToolTipText(Object element) {
				Participant p = (Participant) element;
				if (!p.canFollow()) {
					return null;
				}
				return isFollowing(p) ? "Stop following " + peerName(p.peer()) : "Follow " + peerName(p.peer());
			}
		});

		TableViewerColumn blockCol = new TableViewerColumn(viewer, SWT.NONE);
		blockCol.getColumn().setText("Block");
		columns.setColumnData(blockCol.getColumn(), new ColumnWeightData(10, 48, true));
		blockCol.setLabelProvider(new ColumnLabelProvider() {
			@Override
			public String getText(Object element) {
				return "";
			}

			@Override
			public Image getImage(Object element) {
				Participant p = (Participant) element;
				return p.canBlock() ? checkboxImage(isBlocked(p)) : null;
			}

			@Override
			public String getToolTipText(Object element) {
				Participant p = (Participant) element;
				if (!p.canBlock()) {
					return null;
				}
				if (isBlocked(p)) {
					return "Unblock " + peerName(p.peer());
				}
				return "Block " + peerName(p.peer())
						+ " from browsing, opening, saving, creating, deleting and renaming files.\n"
						+ "They stay in the session and can still edit documents that are already shared.";
			}
		});

		table.addListener(SWT.MouseDown, e -> {
			TableItem item = table.getItem(new Point(e.x, e.y));
			if (item == null || !(item.getData() instanceof Participant p)) {
				return;
			}
			if (item.getBounds(FILE_COLUMN).contains(e.x, e.y)) {
				openWithEditor(p);
			} else if (p.canFollow() && item.getBounds(3).contains(e.x, e.y)) {
				toggleFollow(p);
			} else if (p.canBlock() && item.getBounds(BLOCK_COLUMN).contains(e.x, e.y)) {
				toggleBlock(p);
			}
		});
		table.addListener(SWT.MouseMove, e -> {
			TableItem item = table.getItem(new Point(e.x, e.y));
			boolean overFileLink = item != null && item.getData() instanceof Participant p
					&& peerFilePath(p) != null && item.getBounds(FILE_COLUMN).contains(e.x, e.y);
			table.setCursor(overFileLink ? handCursor : null);
		});
	}

	private void bindInstance(CollaborationInstance instance) {
		presenceUnsubs.add(instance.onPeersChanged.onEvent(__ -> refresh()));
		if (instance.getEditorManager() != null) {
			presenceUnsubs.add(instance.getEditorManager().onPresenceChanged.onEvent(__ -> refresh()));
		}
	}

	private void refresh() {
		UIThread.asyncExec(() -> {
			if (root == null || root.isDisposed()) {
				return;
			}
			CollaborationInstance instance = findActiveInstance(SessionService.getInstance());
			boolean active = instance != null;
			emptyPage.setVisible(!active);
			((GridData) emptyPage.getLayoutData()).exclude = active;
			sessionPage.setVisible(active);
			((GridData) sessionPage.getLayoutData()).exclude = !active;

			if (active) {
				roleLabel.setText(instance.isHost ? "Hosting" : "Collaborating");
				titleLabel.setText(displayWorkspaceName(instance));
				String selectedId = selectedPeerId();
				viewer.setInput(participants(instance));
				restoreSelection(selectedId);
			} else {
				viewer.setInput(List.of());
			}
			root.layout(true, true);
		});
	}

	private static String displayWorkspaceName(CollaborationInstance instance) {
		String name = instance.sessionData.workspace != null ? instance.sessionData.workspace.name : null;
		if (name == null || name.isBlank()) {
			name = instance.project != null ? instance.project.getName() : "Collaboration";
		}
		return name.replaceFirst("-oct-\\d+$", "");
	}

	private List<Participant> participants(CollaborationInstance instance) {
		List<Participant> rows = new ArrayList<>();
		if (instance.identity != null) {
			rows.add(new Participant(instance.identity, true, instance.isHost, false, false));
		} else {
			Peer you = new Peer();
			you.name = "You";
			rows.add(new Participant(you, true, instance.isHost, false, false));
		}
		if (!instance.isHost && instance.host != null) {
			rows.add(new Participant(instance.host, false, true, true, false));
		}
		for (Peer guest : instance.guests) {
			if (instance.identity != null && guest.id.equals(instance.identity.id)) {
				continue;
			}
			rows.add(new Participant(guest, false, false, true, instance.isHost));
		}
		return rows;
	}

	private String selectedPeerId() {
		if (viewer == null || viewer.getTable().isDisposed()) {
			return null;
		}
		if (viewer.getStructuredSelection().getFirstElement() instanceof Participant p && p.peer().id != null) {
			return p.peer().id;
		}
		return null;
	}

	private void restoreSelection(String peerId) {
		if (peerId == null) {
			return;
		}
		@SuppressWarnings("unchecked")
		List<Participant> rows = (List<Participant>) viewer.getInput();
		if (rows == null) {
			return;
		}
		for (Participant p : rows) {
			if (peerId.equals(p.peer().id)) {
				viewer.getTable().setSelection(rows.indexOf(p));
				return;
			}
		}
	}

	private void toggleFollow(Participant p) {
		CollaborationInstance inst = findActiveInstance(SessionService.getInstance());
		if (inst == null || inst.getEditorManager() == null || !p.canFollow()) {
			return;
		}
		EditorManager em = inst.getEditorManager();
		if (p.peer().id != null && p.peer().id.equals(em.getFollowingPeerId())) {
			em.stopFollowing();
		} else {
			em.followPeer(p.peer().id);
		}
	}

	private boolean isFollowing(Participant p) {
		CollaborationInstance inst = findActiveInstance(SessionService.getInstance());
		return inst != null && inst.getEditorManager() != null && p.peer().id != null
				&& p.peer().id.equals(inst.getEditorManager().getFollowingPeerId());
	}

	private void toggleBlock(Participant p) {
		CollaborationInstance inst = findActiveInstance(SessionService.getInstance());
		if (inst == null || !p.canBlock()) {
			return;
		}
		inst.setBlocked(p.peer().id, !inst.isBlocked(p.peer().id));
	}

	private static boolean isBlocked(Participant p) {
		CollaborationInstance inst = findActiveInstance(SessionService.getInstance());
		return inst != null && inst.isBlocked(p.peer().id);
	}

	private void openWithEditor(Participant p) {
		CollaborationInstance inst = findActiveInstance(SessionService.getInstance());
		String path = peerFilePath(p);
		if (inst == null || inst.getEditorManager() == null || path == null) {
			return;
		}
		inst.getEditorManager().openWithEditor(path);
	}

	private static String peerFilePath(Participant p) {
		CollaborationInstance inst = findActiveInstance(SessionService.getInstance());
		if (inst == null || inst.getEditorManager() == null) {
			return null;
		}
		return inst.getEditorManager().getPeerDocumentPath(p.peer().id);
	}

	private static String peerName(Peer peer) {
		if (peer.name != null && !peer.name.isBlank()) {
			return peer.name;
		}
		return peer.id != null ? peer.id : "?";
	}

	private static String fileLabel(String protocolPath) {
		if (protocolPath == null || protocolPath.isBlank()) {
			return "";
		}
		String n = OctPaths.normalize(protocolPath);
		int slash = n.lastIndexOf('/');
		return slash >= 0 ? n.substring(slash + 1) : n;
	}

	private Image colorDot(RGB rgb) {
		return colorDots.computeIfAbsent(rgb,
				color -> maskedImage(root.getDisplay(), gc -> {
					Color fill = new Color(root.getDisplay(), color);
					gc.setBackground(fill);
					gc.fillOval(2, 2, 12, 12);
					fill.dispose();
				}));
	}

	/**
	 * Paints an icon with a real alpha channel, so the table paints its own
	 * cell background (including the selection highlight) behind it.
	 * <p>
	 * Neither of the obvious alternatives works: filling the icon with
	 * {@code Display.getSystemColor(SWT.COLOR_LIST_BACKGROUND)} leaves a light
	 * square in dark mode, because Eclipse themes the table via CSS and that
	 * system color still reports the platform default; and an
	 * {@code ImageData.transparentPixel} mask is ignored on macOS, which
	 * leaves the mask color itself visible.
	 * <p>
	 * The icon is therefore rendered twice, once over black and once over
	 * white. The per-pixel difference between the two renderings is exactly
	 * the share of background that shows through, which yields the alpha
	 * value; dividing the rendering over black by that alpha recovers the
	 * unblended icon color. Antialiased edges keep their partial coverage.
	 */
	private static Image maskedImage(Display display, Consumer<GC> painter) {
		ImageData overBlack = render(display, painter, 0);
		ImageData overWhite = render(display, painter, 255);
		ImageData icon = new ImageData(ICON_SIZE, ICON_SIZE, 24, new PaletteData(0xFF0000, 0xFF00, 0xFF));
		icon.alphaData = new byte[ICON_SIZE * ICON_SIZE];
		for (int y = 0; y < ICON_SIZE; y++) {
			for (int x = 0; x < ICON_SIZE; x++) {
				RGB black = overBlack.palette.getRGB(overBlack.getPixel(x, y));
				RGB white = overWhite.palette.getRGB(overWhite.getPixel(x, y));
				int alpha = Math.clamp(255 - (white.red - black.red), 0, 255);
				icon.alphaData[y * ICON_SIZE + x] = (byte) alpha;
				icon.setPixel(x, y, icon.palette.getPixel(unblend(black, alpha)));
			}
		}
		return new Image(display, icon);
	}

	private static ImageData render(Display display, Consumer<GC> painter, int gray) {
		Image img = new Image(display, ICON_SIZE, ICON_SIZE);
		GC gc = new GC(img);
		Color background = new Color(display, gray, gray, gray);
		try {
			gc.setBackground(background);
			gc.fillRectangle(0, 0, ICON_SIZE, ICON_SIZE);
			gc.setAntialias(SWT.ON);
			painter.accept(gc);
		} finally {
			gc.dispose();
			background.dispose();
		}
		ImageData data = img.getImageData();
		img.dispose();
		return data;
	}

	/** Recovers the icon's own color from its blend over a black background. */
	private static RGB unblend(RGB overBlack, int alpha) {
		if (alpha == 0) {
			return new RGB(0, 0, 0);
		}
		return new RGB(Math.clamp(overBlack.red * 255 / alpha, 0, 255),
				Math.clamp(overBlack.green * 255 / alpha, 0, 255),
				Math.clamp(overBlack.blue * 255 / alpha, 0, 255));
	}

	private static CollaborationInstance findActiveInstance(SessionService svc) {
		if (svc == null) {
			return null;
		}
		return svc.getAllInstances().values().stream().findFirst().orElse(null);
	}

	/**
	 * Builds the checkbox icons lazily and rebuilds them whenever the table's
	 * foreground changes. The table's own foreground follows Eclipse's CSS
	 * theme, while {@code Display.getSystemColor(SWT.COLOR_WIDGET_FOREGROUND)}
	 * keeps reporting the platform default and would draw a dark checkbox on
	 * a dark row. The color is only known once the table has been created and
	 * styled, hence the lazy build.
	 */
	private Image checkboxImage(boolean checked) {
		Color foreground = viewer.getTable().getForeground();
		if (!foreground.getRGB().equals(checkboxColor)) {
			disposeCheckboxImages();
			checkboxColor = foreground.getRGB();
			Display display = viewer.getTable().getDisplay();
			checkboxCheckedImage = createCheckboxImage(display, foreground, true);
			checkboxUncheckedImage = createCheckboxImage(display, foreground, false);
		}
		return checked ? checkboxCheckedImage : checkboxUncheckedImage;
	}

	private static Image createCheckboxImage(Display display, Color foreground, boolean checked) {
		return maskedImage(display, gc -> {
			gc.setForeground(foreground);
			gc.setLineWidth(1);
			gc.drawRectangle(3, 3, 9, 9);
			if (checked) {
				gc.setLineWidth(2);
				gc.drawLine(4, 8, 6, 10);
				gc.drawLine(6, 10, 11, 4);
			}
		});
	}

	private void disposeCheckboxImages() {
		if (checkboxCheckedImage != null && !checkboxCheckedImage.isDisposed()) {
			checkboxCheckedImage.dispose();
		}
		if (checkboxUncheckedImage != null && !checkboxUncheckedImage.isDisposed()) {
			checkboxUncheckedImage.dispose();
		}
	}

	@Override
	public void setFocus() {
		if (sessionPage != null && sessionPage.isVisible() && viewer != null) {
			viewer.getTable().setFocus();
		} else {
			root.setFocus();
		}
	}

	@Override
	public void dispose() {
		if (unsubscribeSessionCreated != null) {
			unsubscribeSessionCreated.run();
		}
		if (unsubscribeSessionClosed != null) {
			unsubscribeSessionClosed.run();
		}
		for (Runnable u : presenceUnsubs) {
			u.run();
		}
		presenceUnsubs.clear();
		super.dispose();
		if (roleFont != null && !roleFont.isDisposed()) {
			roleFont.dispose();
		}
		disposeCheckboxImages();
		for (Image dot : colorDots.values()) {
			if (!dot.isDisposed()) {
				dot.dispose();
			}
		}
		colorDots.clear();
		if (handCursor != null && !handCursor.isDisposed()) {
			handCursor.dispose();
		}
	}
}
