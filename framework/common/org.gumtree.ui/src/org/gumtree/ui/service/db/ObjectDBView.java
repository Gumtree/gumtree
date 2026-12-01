package org.gumtree.ui.service.db;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.ObjectInputStream;
import java.io.ObjectStreamClass;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.eclipse.jface.action.Action;
import org.eclipse.jface.action.IToolBarManager;
import org.eclipse.jface.dialogs.MessageDialog;
import org.eclipse.swt.SWT;
import org.eclipse.swt.SWTError;
import org.eclipse.swt.browser.Browser;
import org.eclipse.swt.custom.BusyIndicator;
import org.eclipse.swt.custom.CTabFolder;
import org.eclipse.swt.custom.CTabItem;
import org.eclipse.swt.custom.SashForm;
import org.eclipse.swt.dnd.DND;
import org.eclipse.swt.dnd.DropTarget;
import org.eclipse.swt.dnd.DropTargetAdapter;
import org.eclipse.swt.dnd.DropTargetEvent;
import org.eclipse.swt.dnd.FileTransfer;
import org.eclipse.swt.dnd.Transfer;
import org.eclipse.swt.events.ModifyEvent;
import org.eclipse.swt.events.ModifyListener;
import org.eclipse.swt.events.SelectionAdapter;
import org.eclipse.swt.events.SelectionEvent;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Control;
import org.eclipse.swt.widgets.Event;
import org.eclipse.swt.widgets.FileDialog;
import org.eclipse.swt.widgets.Label;
import org.eclipse.swt.widgets.Listener;
import org.eclipse.swt.widgets.Table;
import org.eclipse.swt.widgets.TableColumn;
import org.eclipse.swt.widgets.TableItem;
import org.eclipse.swt.widgets.Text;
import org.eclipse.ui.ISharedImages;
import org.eclipse.ui.PlatformUI;
import org.eclipse.ui.part.ViewPart;
import org.gumtree.service.db.RecordReader;
import org.gumtree.service.db.RecordsFile;
import org.gumtree.service.db.RecordsFileChecker;
import org.gumtree.service.db.RecordsFileChecker.Issue;
import org.gumtree.service.db.RecordsFileChecker.Report;
import org.gumtree.service.db.RecordsFileChecker.Severity;
import org.gumtree.service.db.RecordsFileException;
import org.gumtree.service.db.RecordsFileRepair;
import org.gumtree.service.db.RecordsFileRepair.Item;
import org.gumtree.service.db.RecordsFileRepair.Plan;

/**
 * Read-only browser for Gumtree object database files (*.rdf) created by
 * {@link org.gumtree.service.db.ObjectDBService} / {@link RecordsFile}.
 * <p>
 * Each record is a key plus one Java-serialised object (usually a String, e.g.
 * HTML produced by LoggingDB / CatalogDB). The file is opened with access mode
 * "r" so it is never modified, and rows are loaded lazily through a virtual
 * table so large notebook databases open quickly.
 * <p>
 * Every opened file is checked with {@link RecordsFileChecker}; problems such
 * as unowned space in the data region, overlapping records or corrupt index
 * entries are listed in the Issues tab. "Check Integrity" additionally
 * verifies that every record's data can be deserialised.
 */
public class ObjectDBView extends ViewPart {

	public static final String ID = "org.gumtree.ui.objectDBView";

	private static final String PROP_DB_SAVEPATH = "gumtree.loggingDB.savePath";
	private static final int PREVIEW_LENGTH = 200;
	private static final int HEX_DUMP_LIMIT = 4096;

	private Text filterText;
	private Label statusLabel;
	private Table table;
	private Text detailText;
	private Browser browser;
	private CTabFolder detailFolder;
	private CTabItem textItem;
	private CTabItem htmlItem;
	private CTabItem issuesItem;
	private Table issuesTable;

	private RecordsFile db;
	private File dbFile;
	private int numRecords;
	/** Index positions (in file order) currently shown in the table. */
	private int[] visibleIndices = new int[0];
	/** Cache of loaded records, keyed by index position. */
	private final Map<Integer, Entry> cache = new HashMap<Integer, Entry>();
	private String lastFilterPath;
	private Report report;
	private String openError;

	private Action refreshAction;
	private Action closeAction;
	private Action checkAction;
	private Action repairAction;

	/** One decoded record. */
	private static class Entry {
		int index;
		String key;
		int size;
		String type;
		String text;
		boolean html;
	}

	@Override
	public void createPartControl(Composite parent) {
		Composite root = new Composite(parent, SWT.NONE);
		GridLayout layout = new GridLayout(3, false);
		layout.marginWidth = 2;
		layout.marginHeight = 2;
		root.setLayout(layout);

		Label filterLabel = new Label(root, SWT.NONE);
		filterLabel.setText("Filter:");
		filterText = new Text(root, SWT.BORDER | SWT.SEARCH | SWT.ICON_CANCEL);
		filterText.setMessage("key contains... (press Enter to also search values)");
		filterText.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
		filterText.addModifyListener(new ModifyListener() {
			public void modifyText(ModifyEvent e) {
				applyFilter(false);
			}
		});
		filterText.addSelectionListener(new SelectionAdapter() {
			@Override
			public void widgetDefaultSelected(SelectionEvent e) {
				applyFilter(true);
			}
		});
		statusLabel = new Label(root, SWT.NONE);
		statusLabel.setLayoutData(new GridData(SWT.END, SWT.CENTER, false, false));

		SashForm sash = new SashForm(root, SWT.VERTICAL);
		sash.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true, 3, 1));

		createTable(sash);
		createDetailArea(sash);
		sash.setWeights(new int[] { 55, 45 });

		createActions();
		addDropSupport(table);
		updateStatus();
	}

	private void createTable(Composite parent) {
		table = new Table(parent, SWT.VIRTUAL | SWT.BORDER | SWT.FULL_SELECTION | SWT.SINGLE);
		table.setHeaderVisible(true);
		table.setLinesVisible(true);
		String[] titles = { "#", "Key", "Type", "Size", "Preview" };
		int[] widths = { 50, 220, 120, 70, 500 };
		for (int i = 0; i < titles.length; i++) {
			TableColumn column = new TableColumn(table, i == 3 ? SWT.RIGHT : SWT.LEFT);
			column.setText(titles[i]);
			column.setWidth(widths[i]);
		}
		table.addListener(SWT.SetData, new Listener() {
			public void handleEvent(Event event) {
				TableItem item = (TableItem) event.item;
				int row = table.indexOf(item);
				if (row < 0 || row >= visibleIndices.length) {
					return;
				}
				Entry entry = getEntry(visibleIndices[row]);
				item.setText(new String[] { String.valueOf(entry.index), entry.key,
						entry.type, String.valueOf(entry.size), preview(entry.text) });
			}
		});
		table.addSelectionListener(new SelectionAdapter() {
			@Override
			public void widgetSelected(SelectionEvent e) {
				showSelected();
			}
		});
	}

	private void createDetailArea(Composite parent) {
		detailFolder = new CTabFolder(parent, SWT.BORDER | SWT.BOTTOM);
		textItem = new CTabItem(detailFolder, SWT.NONE);
		textItem.setText("Text");
		detailText = new Text(detailFolder, SWT.MULTI | SWT.READ_ONLY | SWT.V_SCROLL | SWT.H_SCROLL);
		textItem.setControl(detailText);
		try {
			browser = new Browser(detailFolder, SWT.NONE);
			htmlItem = new CTabItem(detailFolder, SWT.NONE);
			htmlItem.setText("HTML");
			htmlItem.setControl(browser);
		} catch (SWTError e) {
			// No browser available on this platform - text view only.
			browser = null;
			htmlItem = null;
		}
		createIssuesTab();
		detailFolder.setSelection(textItem);
	}

	private void createIssuesTab() {
		issuesItem = new CTabItem(detailFolder, SWT.NONE);
		issuesItem.setText("Issues");
		issuesTable = new Table(detailFolder, SWT.FULL_SELECTION | SWT.SINGLE);
		issuesTable.setHeaderVisible(true);
		issuesTable.setLinesVisible(true);
		String[] titles = { "Severity", "Record", "Key", "Offset", "Message" };
		int[] widths = { 90, 60, 220, 80, 700 };
		for (int i = 0; i < titles.length; i++) {
			TableColumn column = new TableColumn(issuesTable, i == 1 || i == 3 ? SWT.RIGHT : SWT.LEFT);
			column.setText(titles[i]);
			column.setWidth(widths[i]);
		}
		issuesTable.addSelectionListener(new SelectionAdapter() {
			@Override
			public void widgetSelected(SelectionEvent e) {
				TableItem[] selection = issuesTable.getSelection();
				if (selection.length > 0 && selection[0].getData() instanceof Issue) {
					selectRecord(((Issue) selection[0].getData()).getIndex());
				}
			}
		});
		issuesItem.setControl(issuesTable);
	}

	private void createActions() {
		ISharedImages images = PlatformUI.getWorkbench().getSharedImages();
		Action openAction = new Action("Open Database...") {
			@Override
			public void run() {
				openWithDialog();
			}
		};
		openAction.setToolTipText("Open an object database (*.rdf) file");
		openAction.setImageDescriptor(images.getImageDescriptor(ISharedImages.IMG_OBJ_FOLDER));

		refreshAction = new Action("Refresh") {
			@Override
			public void run() {
				if (dbFile != null) {
					openDatabase(dbFile);
				}
			}
		};
		refreshAction.setToolTipText("Reload the database from disk");
		refreshAction.setImageDescriptor(images.getImageDescriptor(ISharedImages.IMG_TOOL_REDO));

		checkAction = new Action("Check Integrity") {
			@Override
			public void run() {
				runCheck(true);
				detailFolder.setSelection(issuesItem);
			}
		};
		checkAction.setToolTipText("Check the file structure and that every record can be read");
		checkAction.setImageDescriptor(images.getImageDescriptor(ISharedImages.IMG_OBJS_WARN_TSK));

		repairAction = new Action("Repair...") {
			@Override
			public void run() {
				runRepair();
			}
		};
		repairAction.setToolTipText("Rebuild the file from its readable records (the original is kept as a backup)");
		repairAction.setImageDescriptor(images.getImageDescriptor(ISharedImages.IMG_ETOOL_CLEAR));

		closeAction = new Action("Close Database") {
			@Override
			public void run() {
				closeDatabase();
				refreshTable();
			}
		};
		closeAction.setToolTipText("Close the current database");
		closeAction.setImageDescriptor(images.getImageDescriptor(ISharedImages.IMG_ELCL_REMOVE));

		IToolBarManager toolBar = getViewSite().getActionBars().getToolBarManager();
		toolBar.add(openAction);
		toolBar.add(refreshAction);
		toolBar.add(checkAction);
		toolBar.add(repairAction);
		toolBar.add(closeAction);
		updateActions();
	}

	private void addDropSupport(Table control) {
		DropTarget target = new DropTarget(control, DND.DROP_COPY | DND.DROP_DEFAULT);
		target.setTransfer(new Transfer[] { FileTransfer.getInstance() });
		target.addDropListener(new DropTargetAdapter() {
			@Override
			public void dragEnter(DropTargetEvent event) {
				event.detail = DND.DROP_COPY;
			}

			@Override
			public void drop(DropTargetEvent event) {
				if (event.data instanceof String[] && ((String[]) event.data).length > 0) {
					openDatabase(new File(((String[]) event.data)[0]));
				}
			}
		});
	}

	private void openWithDialog() {
		FileDialog dialog = new FileDialog(getSite().getShell(), SWT.OPEN);
		dialog.setText("Open Object Database");
		dialog.setFilterExtensions(new String[] { "*.rdf", "*.*" });
		dialog.setFilterNames(new String[] { "Object Database (*.rdf)", "All Files (*.*)" });
		if (lastFilterPath != null) {
			dialog.setFilterPath(lastFilterPath);
		} else if (dbFile != null) {
			dialog.setFilterPath(dbFile.getParent());
		} else if (System.getProperty(PROP_DB_SAVEPATH) != null) {
			dialog.setFilterPath(System.getProperty(PROP_DB_SAVEPATH));
		}
		String path = dialog.open();
		if (path != null) {
			lastFilterPath = dialog.getFilterPath();
			openDatabase(new File(path));
		}
	}

	/**
	 * Opens the given database file (read-only), checks its structure and
	 * shows its records. If the file cannot be opened, the check results are
	 * still shown in the Issues tab.
	 */
	public void openDatabase(File file) {
		closeDatabase();
		dbFile = file;
		setPartName("Object DB - " + file.getName());
		setTitleToolTip(file.getAbsolutePath());
		runCheck(false);
		try {
			db = new RecordsFile(file.getAbsolutePath(), "r");
			numRecords = db.getNumRecords();
		} catch (Exception e) {
			if (db != null) {
				try {
					db.close();
				} catch (Exception ignore) {
					// ignore
				}
			}
			db = null;
			numRecords = 0;
			openError = "The file could not be opened: " + e;
		}
		applyFilter(false);
		if (openError != null || (report != null && report.hasProblems())) {
			detailFolder.setSelection(issuesItem);
		}
	}

	/**
	 * Runs the integrity check on the current file and shows the result. A
	 * deep check also deserialises every record.
	 */
	private void runCheck(final boolean deep) {
		if (dbFile == null) {
			return;
		}
		final File file = dbFile;
		BusyIndicator.showWhile(getSite().getShell().getDisplay(), new Runnable() {
			public void run() {
				try {
					report = RecordsFileChecker.check(file, deep);
				} catch (IOException e) {
					report = null;
					openError = "The file could not be checked: " + e;
				}
			}
		});
		updateIssues();
		updateStatus();
		updateActions();
	}

	/** Maximum number of dropped records listed in the repair confirmation. */
	private static final int MAX_LISTED_DROPS = 15;

	/**
	 * Plans a repair of the current file, asks for confirmation and carries
	 * it out. The view's own handle on the file is released during the repair
	 * and the repaired file is reopened afterwards.
	 */
	private void runRepair() {
		if (dbFile == null) {
			return;
		}
		final File file = dbFile;
		final Plan[] plan = new Plan[1];
		final Exception[] error = new Exception[1];
		BusyIndicator.showWhile(getSite().getShell().getDisplay(), new Runnable() {
			public void run() {
				try {
					plan[0] = RecordsFileRepair.plan(file);
				} catch (Exception e) {
					error[0] = e;
				}
			}
		});
		if (error[0] != null) {
			MessageDialog.openError(getSite().getShell(), "Repair Object Database",
					"The file could not be read for repair:\n" + error[0].getMessage());
			return;
		}
		List<Item> dropped = plan[0].getDroppedItems();
		int total = plan[0].getItems().size();
		int kept = plan[0].getKeptCount();
		StringBuilder message = new StringBuilder();
		if (total > 0 && kept == 0) {
			message.append("WARNING: no record can be recovered from this file.\n\n");
		}
		message.append("Rebuild ").append(file.getName()).append(" from its readable records?\n\n");
		message.append(kept).append(" of ").append(total).append(" records will be kept, in their original order.");
		if (!dropped.isEmpty()) {
			message.append("\n\nThese records cannot be read and will be dropped:");
			for (int i = 0; i < dropped.size() && i < MAX_LISTED_DROPS; i++) {
				Item item = dropped.get(i);
				message.append("\n  #").append(item.getIndex()).append(' ')
						.append(item.getKey() != null ? item.getKey() : "<unreadable key>")
						.append(" - ").append(item.getReason());
			}
			if (dropped.size() > MAX_LISTED_DROPS) {
				message.append("\n  ... and ").append(dropped.size() - MAX_LISTED_DROPS).append(" more");
			}
		}
		message.append("\n\nThe original file will be kept as ").append(plan[0].getBackupFile().getName())
				.append(" in the same folder.");
		message.append("\n\nClose any Gumtree application that uses this file first. If the file is in use, "
				+ "the repair stops and the file is left unchanged.");
		MessageDialog confirm = new MessageDialog(getSite().getShell(), "Repair Object Database", null,
				message.toString(), dropped.isEmpty() ? MessageDialog.QUESTION : MessageDialog.WARNING,
				new String[] { "Repair", "Cancel" }, 1);
		if (confirm.open() != 0) {
			return;
		}
		// Release this view's handle, otherwise the file cannot be renamed.
		closeDatabase();
		final File[] backup = new File[1];
		BusyIndicator.showWhile(getSite().getShell().getDisplay(), new Runnable() {
			public void run() {
				try {
					backup[0] = RecordsFileRepair.execute(plan[0]);
				} catch (Exception e) {
					error[0] = e;
				}
			}
		});
		openDatabase(file);
		if (error[0] != null) {
			MessageDialog.openError(getSite().getShell(), "Repair Object Database",
					"The repair failed:\n" + error[0].getMessage());
		} else {
			MessageDialog.openInformation(getSite().getShell(), "Repair Object Database",
					file.getName() + " has been repaired: " + kept + " of " + total
							+ " records kept.\n\nThe original file was saved as " + backup[0].getName() + ".");
		}
	}

	private void updateIssues() {
		issuesTable.removeAll();
		ISharedImages images = PlatformUI.getWorkbench().getSharedImages();
		if (openError != null) {
			TableItem item = new TableItem(issuesTable, SWT.NONE);
			item.setImage(images.getImage(ISharedImages.IMG_OBJS_ERROR_TSK));
			item.setText(new String[] { "Error", "", "", "", openError });
		}
		int errors = 0;
		int warnings = 0;
		if (report != null) {
			for (Issue issue : report.getIssues()) {
				TableItem item = new TableItem(issuesTable, SWT.NONE);
				item.setData(issue);
				item.setImage(images.getImage(severityImage(issue.getSeverity())));
				item.setText(new String[] { severityLabel(issue.getSeverity()),
						issue.getIndex() >= 0 ? String.valueOf(issue.getIndex()) : "",
						issue.getKey() != null ? issue.getKey() : "",
						issue.getOffset() >= 0 ? String.valueOf(issue.getOffset()) : "",
						issue.getMessage() });
			}
			errors = report.count(Severity.ERROR);
			warnings = report.count(Severity.WARNING);
		}
		if (openError != null) {
			errors++;
		}
		String title = "Issues";
		if (errors > 0 || warnings > 0) {
			title += " (" + (errors + warnings) + ")";
			issuesItem.setImage(images.getImage(errors > 0 ? ISharedImages.IMG_OBJS_ERROR_TSK
					: ISharedImages.IMG_OBJS_WARN_TSK));
		} else {
			issuesItem.setImage(null);
		}
		issuesItem.setText(title);
	}

	private static String severityImage(Severity severity) {
		switch (severity) {
		case ERROR:
			return ISharedImages.IMG_OBJS_ERROR_TSK;
		case WARNING:
			return ISharedImages.IMG_OBJS_WARN_TSK;
		default:
			return ISharedImages.IMG_OBJS_INFO_TSK;
		}
	}

	private static String severityLabel(Severity severity) {
		switch (severity) {
		case ERROR:
			return "Error";
		case WARNING:
			return "Warning";
		default:
			return "Info";
		}
	}

	/** Selects the record with the given index position in the record table. */
	private void selectRecord(int index) {
		if (index < 0 || db == null || index >= numRecords) {
			return;
		}
		int row = findRow(index);
		if (row < 0 && filterText.getText().length() > 0) {
			// Not visible under the current filter: clear it.
			filterText.setText("");
			row = findRow(index);
		}
		if (row >= 0) {
			table.setSelection(row);
			table.showSelection();
			Entry entry = getEntry(index);
			showEntryText(entry);
		}
	}

	private int findRow(int index) {
		for (int row = 0; row < visibleIndices.length; row++) {
			if (visibleIndices[row] == index) {
				return row;
			}
		}
		return -1;
	}

	private void closeDatabase() {
		if (db != null) {
			try {
				db.close();
			} catch (IOException e) {
				// ignore on close
			} catch (RecordsFileException e) {
				// ignore on close
			}
		}
		db = null;
		dbFile = null;
		numRecords = 0;
		report = null;
		openError = null;
		cache.clear();
		visibleIndices = new int[0];
		if (table != null && !table.isDisposed()) {
			setPartName("Object DB");
			setTitleToolTip(null);
			showEntry(null);
			updateIssues();
		}
	}

	/**
	 * Filters records by key; if deep is true the decoded values are searched
	 * as well (requires loading every record).
	 */
	private void applyFilter(boolean deep) {
		String filter = filterText.getText().trim().toLowerCase();
		List<Integer> rows = new ArrayList<Integer>();
		for (int i = 0; i < numRecords; i++) {
			if (filter.length() == 0) {
				rows.add(i);
				continue;
			}
			String key = readKey(i);
			if (key.toLowerCase().indexOf(filter) >= 0) {
				rows.add(i);
			} else if (deep) {
				Entry entry = getEntry(i);
				if (entry.text != null && entry.text.toLowerCase().indexOf(filter) >= 0) {
					rows.add(i);
				}
			}
		}
		visibleIndices = new int[rows.size()];
		for (int i = 0; i < visibleIndices.length; i++) {
			visibleIndices[i] = rows.get(i);
		}
		refreshTable();
	}

	private void refreshTable() {
		table.clearAll();
		table.setItemCount(visibleIndices.length);
		showEntry(null);
		updateStatus();
		updateActions();
	}

	private void updateStatus() {
		String text;
		if (dbFile == null) {
			text = "No database open (use toolbar or drop a *.rdf file)";
		} else if (db == null) {
			text = "Cannot open database";
		} else if (visibleIndices.length == numRecords) {
			text = numRecords + " records";
		} else {
			text = visibleIndices.length + " of " + numRecords + " records";
		}
		int errors = report != null ? report.count(Severity.ERROR) : 0;
		int warnings = report != null ? report.count(Severity.WARNING) : 0;
		if (openError != null) {
			errors++;
		}
		if (errors > 0 || warnings > 0) {
			text += " - " + errors + (errors == 1 ? " error, " : " errors, ")
					+ warnings + (warnings == 1 ? " warning" : " warnings");
		}
		statusLabel.setText(text);
		statusLabel.setForeground(errors > 0 ? statusLabel.getDisplay().getSystemColor(SWT.COLOR_RED)
				: null);
		statusLabel.getParent().layout(new Control[] { statusLabel });
	}

	private void updateActions() {
		if (refreshAction != null) {
			refreshAction.setEnabled(dbFile != null);
			checkAction.setEnabled(dbFile != null);
			repairAction.setEnabled(dbFile != null
					&& (openError != null || (report != null && report.hasProblems())));
			closeAction.setEnabled(dbFile != null);
		}
	}

	private String readKey(int index) {
		Entry cached = cache.get(index);
		if (cached != null) {
			return cached.key;
		}
		try {
			return db.readKeyFromIndex(index);
		} catch (IOException e) {
			return "";
		}
	}

	private Entry getEntry(int index) {
		Entry entry = cache.get(index);
		if (entry != null) {
			return entry;
		}
		entry = new Entry();
		entry.index = index;
		entry.key = readKey(index);
		try {
			RecordReader reader = db.readRecord(index);
			byte[] data = reader.getData();
			entry.size = data.length;
			decode(entry, data);
		} catch (Exception e) {
			entry.type = "<error>";
			entry.text = "Failed to read record: " + e;
		}
		cache.put(index, entry);
		return entry;
	}

	private void decode(Entry entry, byte[] data) {
		ObjectInputStream in = null;
		try {
			in = new BundleAwareObjectInputStream(new ByteArrayInputStream(data));
			Object value = in.readObject();
			entry.type = value == null ? "null" : value.getClass().getSimpleName();
			entry.text = toDisplayString(value);
			entry.html = value instanceof String && looksLikeHtml((String) value);
		} catch (Exception e) {
			entry.type = "<raw>";
			entry.text = "Unable to deserialise (" + e + ")\n\n" + hexDump(data);
		} finally {
			if (in != null) {
				try {
					in.close();
				} catch (IOException e) {
					// ignore
				}
			}
		}
	}

	private static String toDisplayString(Object value) {
		if (value == null) {
			return "null";
		}
		if (value instanceof Object[]) {
			return java.util.Arrays.deepToString((Object[]) value);
		}
		if (value instanceof Date) {
			return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS").format((Date) value);
		}
		return String.valueOf(value);
	}

	private static boolean looksLikeHtml(String text) {
		String t = text.trim();
		return t.startsWith("<") && t.indexOf('>') > 0;
	}

	private static String preview(String text) {
		if (text == null) {
			return "";
		}
		String single = text.replaceAll("\\s+", " ").trim();
		if (single.length() > PREVIEW_LENGTH) {
			single = single.substring(0, PREVIEW_LENGTH) + "...";
		}
		return single;
	}

	private static String hexDump(byte[] data) {
		StringBuilder sb = new StringBuilder();
		int length = Math.min(data.length, HEX_DUMP_LIMIT);
		for (int offset = 0; offset < length; offset += 16) {
			sb.append(String.format("%08x  ", offset));
			StringBuilder ascii = new StringBuilder();
			for (int i = 0; i < 16; i++) {
				if (offset + i < length) {
					int b = data[offset + i] & 0xff;
					sb.append(String.format("%02x ", b));
					ascii.append(b >= 32 && b < 127 ? (char) b : '.');
				} else {
					sb.append("   ");
				}
			}
			sb.append(' ').append(ascii).append('\n');
		}
		if (data.length > length) {
			sb.append("... (").append(data.length - length).append(" more bytes)\n");
		}
		return sb.toString();
	}

	private void showSelected() {
		int row = table.getSelectionIndex();
		if (row < 0 || row >= visibleIndices.length) {
			showEntry(null);
			return;
		}
		showEntry(getEntry(visibleIndices[row]));
	}

	private void showEntry(Entry entry) {
		showEntryText(entry);
		if (entry != null && htmlItem != null) {
			detailFolder.setSelection(entry.html ? htmlItem : textItem);
		}
	}

	/** Fills the Text and HTML tabs without changing the selected tab. */
	private void showEntryText(Entry entry) {
		if (detailText == null || detailText.isDisposed()) {
			return;
		}
		if (entry == null) {
			detailText.setText("");
			if (browser != null) {
				browser.setText("<html><body></body></html>");
			}
			return;
		}
		detailText.setText("Key:   " + entry.key + "\nType:  " + entry.type + "\nSize:  "
				+ entry.size + " bytes\n\n" + entry.text);
		if (browser != null) {
			if (entry.html) {
				browser.setText("<html><head><meta charset=\"UTF-8\"></head><body>"
						+ entry.text + "</body></html>");
			} else {
				browser.setText("<html><body><pre>" + escapeHtml(entry.text) + "</pre></body></html>");
			}
		}
	}

	private static String escapeHtml(String text) {
		return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
	}

	@Override
	public void setFocus() {
		table.setFocus();
	}

	@Override
	public void dispose() {
		closeDatabase();
		super.dispose();
	}

	/**
	 * ObjectInputStream that falls back to the thread context class loader and
	 * this bundle's class loader, so values whose classes live in other bundles
	 * can still be resolved where visible.
	 */
	private static class BundleAwareObjectInputStream extends ObjectInputStream {

		BundleAwareObjectInputStream(InputStream in) throws IOException {
			super(in);
		}

		@Override
		protected Class<?> resolveClass(ObjectStreamClass desc) throws IOException,
				ClassNotFoundException {
			try {
				return super.resolveClass(desc);
			} catch (ClassNotFoundException e) {
				ClassLoader loader = Thread.currentThread().getContextClassLoader();
				if (loader != null) {
					try {
						return Class.forName(desc.getName(), false, loader);
					} catch (ClassNotFoundException ignore) {
						// try next
					}
				}
				return Class.forName(desc.getName(), false,
						ObjectDBView.class.getClassLoader());
			}
		}
	}
}
