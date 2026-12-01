package org.gumtree.service.db;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.RandomAccessFile;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.gumtree.service.db.RecordsFileChecker.Entry;
import org.gumtree.service.db.RecordsFileChecker.Report;

/**
 * Repairs an object database file (*.rdf) by rebuilding it from its readable
 * records.
 * <p>
 * Repair is done in two steps. {@link #plan(File)} reads the file and decides
 * for every index entry whether its record can be kept; nothing is written.
 * {@link #execute(Plan)} then writes the kept records, in their original
 * index order, to a new file next to the original, verifies the new file,
 * renames the original to a backup and moves the new file into its place. If
 * any step fails the original file is left unchanged.
 * <p>
 * Records that are dropped are ones that cannot be read anyway: an unreadable
 * key, an invalid data location or size, data that cannot be deserialised, or
 * an earlier entry with the same key as a later one (when such a file is
 * opened only the last entry for a key is used).
 * <p>
 * The file must not be in use while it is repaired. On Windows a file held
 * open by another program cannot be renamed, so the repair then fails safely.
 */
public class RecordsFileRepair {

	/** Decision for one index entry. */
	public static class Item {
		private final int index;
		private final String key;
		private final boolean keep;
		private final String reason;
		private final long dataPointer;
		private final int dataCount;

		Item(Entry entry, boolean keep, String reason) {
			this.index = entry.index;
			this.key = entry.key;
			this.keep = keep;
			this.reason = reason;
			this.dataPointer = entry.dataPointer;
			this.dataCount = entry.count;
		}

		/** Index position of the entry in the original file. */
		public int getIndex() {
			return index;
		}

		/** The record key, or null if it could not be read. */
		public String getKey() {
			return key;
		}

		public boolean isKept() {
			return keep;
		}

		/** Why the record is dropped, or null if it is kept. */
		public String getReason() {
			return reason;
		}

		@Override
		public String toString() {
			return "#" + index + " " + (key != null ? key : "<unreadable key>")
					+ (keep ? " kept" : " dropped: " + reason);
		}
	}

	/** The result of {@link RecordsFileRepair#plan(File)}. */
	public static class Plan {
		private final File file;
		private final long fileLength;
		private final long lastModified;
		private final Report report;
		private final List<Item> items = new ArrayList<Item>();
		private File backupFile;

		Plan(File file, Report report) {
			this.file = file;
			this.fileLength = file.length();
			this.lastModified = file.lastModified();
			this.report = report;
		}

		public File getFile() {
			return file;
		}

		/** The integrity report the plan was made from. */
		public Report getReport() {
			return report;
		}

		/** All index entries, in index order. */
		public List<Item> getItems() {
			return Collections.unmodifiableList(items);
		}

		public List<Item> getDroppedItems() {
			List<Item> dropped = new ArrayList<Item>();
			for (Item item : items) {
				if (!item.isKept()) {
					dropped.add(item);
				}
			}
			return dropped;
		}

		public int getKeptCount() {
			return items.size() - getDroppedItems().size();
		}

		/** The name the original file will be renamed to. */
		public File getBackupFile() {
			return backupFile;
		}

		/** True if the integrity check found errors or warnings. */
		public boolean isRepairNeeded() {
			return report.hasProblems();
		}

		@Override
		public String toString() {
			StringBuilder sb = new StringBuilder();
			sb.append("Repair plan for ").append(file).append(": keep ").append(getKeptCount()).append(" of ")
					.append(items.size()).append(" records, backup to ").append(backupFile.getName()).append('\n');
			for (Item item : getDroppedItems()) {
				sb.append("  ").append(item).append('\n');
			}
			return sb.toString();
		}
	}

	private static final int MIN_INDEX_SIZE = 1024;

	private RecordsFileRepair() {
	}

	/**
	 * Reads the file and decides which records can be kept. Nothing is
	 * written. Every record's data is deserialised to find corrupt records,
	 * so this reads the whole file.
	 */
	public static Plan plan(File file) throws IOException {
		Report report = RecordsFileChecker.check(file, false);
		Plan plan = new Plan(file, report);
		plan.backupFile = new File(file.getParentFile(), file.getName() + "."
				+ new SimpleDateFormat("yyyy-MM-dd'T'HH-mm-ss").format(new Date()) + ".bak");
		RandomAccessFile raf = new RandomAccessFile(file, "r");
		try {
			List<Entry> entries = RecordsFileChecker.parseEntries(raf);
			// When a file with duplicate keys is opened, the last entry for a
			// key wins, so earlier duplicates are dropped.
			Map<String, Integer> lastIndexOfKey = new HashMap<String, Integer>();
			for (Entry e : entries) {
				if (e.key != null) {
					lastIndexOfKey.put(e.key, e.index);
				}
			}
			for (Entry e : entries) {
				plan.items.add(decide(raf, e, lastIndexOfKey));
			}
		} finally {
			raf.close();
		}
		return plan;
	}

	private static Item decide(RandomAccessFile raf, Entry e, Map<String, Integer> lastIndexOfKey)
			throws IOException {
		if (e.key == null) {
			return new Item(e, false, "the key cannot be read");
		}
		Integer last = lastIndexOfKey.get(e.key);
		if (last != null && last.intValue() != e.index) {
			return new Item(e, false, "duplicate key; record #" + last + " with the same key is kept");
		}
		if (!e.sane) {
			return new Item(e, false, "the data location is invalid");
		}
		if (e.count <= 0 || e.count > e.capacity) {
			return new Item(e, false, "the data size is invalid");
		}
		byte[] data = readData(raf, e.dataPointer, e.count);
		ObjectInputStream in = null;
		try {
			in = new ObjectInputStream(new ByteArrayInputStream(data));
			in.readObject();
		} catch (ClassNotFoundException ex) {
			// Valid serialised data of a class not available here: keep it.
		} catch (Exception ex) {
			return new Item(e, false, "the data is corrupt (" + ex + ")");
		} finally {
			if (in != null) {
				try {
					in.close();
				} catch (IOException ignore) {
					// ignore
				}
			}
		}
		return new Item(e, true, null);
	}

	private static byte[] readData(RandomAccessFile raf, long pointer, int count) throws IOException {
		byte[] data = new byte[count];
		raf.seek(pointer);
		raf.readFully(data);
		return data;
	}

	/**
	 * Carries out a plan: rebuilds the file from the kept records, verifies
	 * it, renames the original to {@link Plan#getBackupFile()} and moves the
	 * rebuilt file into its place.
	 *
	 * @return the backup of the original file
	 * @throws IOException if the repair fails; the original file is then
	 *             unchanged unless the message says otherwise
	 */
	public static File execute(Plan plan) throws IOException {
		File file = plan.getFile();
		if (file.length() != plan.fileLength || file.lastModified() != plan.lastModified) {
			throw new IOException("The file has changed since the repair was planned; check it again first.");
		}
		File backup = plan.getBackupFile();
		if (backup.exists()) {
			throw new IOException("Backup file " + backup.getName() + " already exists.");
		}
		File temp = new File(file.getParentFile(), file.getName() + ".repair-tmp");
		if (temp.exists() && !temp.delete()) {
			throw new IOException("Cannot delete old temporary file " + temp.getPath());
		}
		List<Item> kept = new ArrayList<Item>();
		for (Item item : plan.getItems()) {
			if (item.isKept()) {
				kept.add(item);
			}
		}
		try {
			writeRepairedFile(file, temp, kept);
			verifyRepairedFile(file, temp, kept);
		} catch (IOException e) {
			temp.delete();
			throw e;
		} catch (RecordsFileException e) {
			temp.delete();
			throw new IOException("Failed to write the repaired file: " + e.getMessage(), e);
		}
		if (!file.renameTo(backup)) {
			temp.delete();
			throw new IOException("Cannot rename " + file.getName() + " to " + backup.getName()
					+ ". The file may be in use by a running Gumtree application; close it and try again."
					+ " The original file is unchanged.");
		}
		if (!temp.renameTo(file)) {
			if (backup.renameTo(file)) {
				temp.delete();
				throw new IOException("Cannot move the repaired file into place. The original file is unchanged.");
			}
			throw new IOException("Cannot move the repaired file into place, and cannot restore the original. "
					+ "The original is " + backup.getPath() + " and the repaired file is " + temp.getPath() + ".");
		}
		return backup;
	}

	private static void writeRepairedFile(File source, File target, List<Item> kept)
			throws IOException, RecordsFileException {
		RandomAccessFile in = new RandomAccessFile(source, "r");
		RecordsFile out = null;
		try {
			out = new RecordsFile(target.getPath(), Math.max(MIN_INDEX_SIZE, kept.size() + MIN_INDEX_SIZE));
			for (Item item : kept) {
				RecordWriter writer = new RecordWriter(item.getKey());
				writer.getOutputStream().write(readData(in, item.dataPointer, item.dataCount));
				out.insertRecord(writer);
			}
		} finally {
			in.close();
			if (out != null) {
				out.close();
			}
		}
	}

	private static void verifyRepairedFile(File source, File target, List<Item> kept)
			throws IOException, RecordsFileException {
		Report report = RecordsFileChecker.check(target, false);
		if (report.hasProblems() || report.getNumRecords() != kept.size()) {
			throw new IOException("The repaired file failed verification; the original file is unchanged.\n" + report);
		}
		RandomAccessFile in = new RandomAccessFile(source, "r");
		RecordsFile out = new RecordsFile(target.getPath(), "r");
		try {
			for (int i = 0; i < kept.size(); i++) {
				Item item = kept.get(i);
				RecordReader reader = out.readRecord(i);
				if (!item.getKey().equals(reader.getKey())
						|| !Arrays.equals(readData(in, item.dataPointer, item.dataCount), reader.getData())) {
					throw new IOException("The repaired file failed verification at record " + i + " ("
							+ item.getKey() + "); the original file is unchanged.");
				}
			}
		} finally {
			in.close();
			out.close();
		}
	}

	/**
	 * Command line use: prints the repair plan for each file argument, and
	 * carries it out if -execute is given.
	 */
	public static void main(String[] args) throws IOException {
		boolean execute = false;
		for (String arg : args) {
			if ("-execute".equals(arg)) {
				execute = true;
			}
		}
		for (String arg : args) {
			if ("-execute".equals(arg)) {
				continue;
			}
			Plan plan = plan(new File(arg));
			System.out.print(plan);
			if (execute) {
				File backup = execute(plan);
				System.out.println("  repaired; original saved as " + backup.getName());
			}
		}
	}
}
