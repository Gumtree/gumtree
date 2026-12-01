package org.gumtree.service.db;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Read-only integrity checker for object database files (*.rdf) written by
 * {@link BaseRecordsFile} / {@link RecordsFile}.
 * <p>
 * File layout: a 16 byte header (int number of records, long data start
 * pointer), then the index with one 80 byte entry per record (64 byte key
 * slot holding a writeUTF string, then a 16 byte record header: long data
 * pointer, int data capacity, int data count), then the record data region.
 * Every byte of the data region should belong to exactly one record.
 * <p>
 * The checker parses the raw file itself, so it also works on files that
 * {@link RecordsFile} cannot open.
 */
public class RecordsFileChecker {

	public enum Severity {
		ERROR, WARNING, INFO
	}

	public static class Issue {
		private final Severity severity;
		private final String message;
		private final int index;
		private final String key;
		private final long offset;

		Issue(Severity severity, String message, int index, String key, long offset) {
			this.severity = severity;
			this.message = message;
			this.index = index;
			this.key = key;
			this.offset = offset;
		}

		public Severity getSeverity() {
			return severity;
		}

		public String getMessage() {
			return message;
		}

		/** Index position of the record concerned, or -1. */
		public int getIndex() {
			return index;
		}

		/** Key of the record concerned, or null. */
		public String getKey() {
			return key;
		}

		/** File offset the issue refers to, or -1. */
		public long getOffset() {
			return offset;
		}

		@Override
		public String toString() {
			return severity + (index >= 0 ? " [#" + index + (key != null ? " " + key : "") + "]" : "")
					+ (offset >= 0 ? " @" + offset : "") + ": " + message;
		}
	}

	public static class Report {
		private final File file;
		private long fileLength;
		private int numRecords;
		private long dataStartPtr;
		private boolean deep;
		private final List<Issue> issues = new ArrayList<Issue>();
		private final int[] counts = new int[Severity.values().length];
		private int suppressed;

		Report(File file) {
			this.file = file;
		}

		public File getFile() {
			return file;
		}

		public long getFileLength() {
			return fileLength;
		}

		public int getNumRecords() {
			return numRecords;
		}

		public long getDataStartPtr() {
			return dataStartPtr;
		}

		/** True if record contents were also checked. */
		public boolean isDeep() {
			return deep;
		}

		public List<Issue> getIssues() {
			return Collections.unmodifiableList(issues);
		}

		/**
		 * Number of issues of the given severity found, including any not
		 * listed because of the {@link RecordsFileChecker#MAX_ISSUES} limit.
		 */
		public int count(Severity severity) {
			return counts[severity.ordinal()];
		}

		public boolean hasProblems() {
			return count(Severity.ERROR) > 0 || count(Severity.WARNING) > 0;
		}

		void add(Severity severity, String message, int index, String key, long offset) {
			counts[severity.ordinal()]++;
			if (issues.size() < MAX_ISSUES) {
				issues.add(new Issue(severity, message, index, key, offset));
			} else {
				suppressed++;
			}
		}

		void finish() {
			if (suppressed > 0) {
				issues.add(new Issue(Severity.INFO, suppressed + " more issue(s) not listed; only the first "
						+ MAX_ISSUES + " are shown. They are usually caused by the problems above.", -1, null, -1));
			}
		}

		@Override
		public String toString() {
			StringBuilder sb = new StringBuilder();
			sb.append(file).append(": ").append(numRecords).append(" records, ")
					.append(fileLength).append(" bytes, data starts at ").append(dataStartPtr)
					.append(" - ").append(count(Severity.ERROR)).append(" error(s), ")
					.append(count(Severity.WARNING)).append(" warning(s)\n");
			for (Issue issue : issues) {
				sb.append("  ").append(issue).append('\n');
			}
			return sb.toString();
		}
	}

	/** Maximum number of issues listed in a report. */
	public static final int MAX_ISSUES = 200;

	private static final int HEADER_LENGTH = BaseRecordsFile.FILE_HEADERS_REGION_LENGTH;
	private static final int ENTRY_LENGTH = BaseRecordsFile.INDEX_ENTRY_LENGTH;
	private static final int KEY_LENGTH = BaseRecordsFile.MAX_KEY_LENGTH;

	/** Parsed index entry (also used by {@link RecordsFileRepair}). */
	static class Entry {
		int index;
		String key;
		long dataPointer;
		int capacity;
		int count;
		/** True if the header values are usable for the layout check. */
		boolean sane;
	}

	private RecordsFileChecker() {
	}

	/**
	 * Checks the structure of the file (header, index and data layout). This
	 * reads only the header and index, so it is fast.
	 */
	public static Report check(File file) throws IOException {
		return check(file, false);
	}

	/**
	 * Checks the file. If deep is true, every record's data is also read and
	 * deserialised, which reads the whole file.
	 */
	public static Report check(File file, boolean deep) throws IOException {
		Report report = new Report(file);
		report.deep = deep;
		RandomAccessFile raf = new RandomAccessFile(file, "r");
		try {
			checkFile(raf, report, deep);
		} finally {
			raf.close();
		}
		report.finish();
		return report;
	}

	private static void checkFile(RandomAccessFile raf, Report report, boolean deep) throws IOException {
		long length = raf.length();
		report.fileLength = length;
		if (length < HEADER_LENGTH) {
			report.add(Severity.ERROR, "File is too short to be an object database: " + length
					+ " bytes, the header alone needs " + HEADER_LENGTH + ".", -1, null, 0);
			return;
		}
		raf.seek(BaseRecordsFile.NUM_RECORDS_HEADER_LOCATION);
		int numRecords = raf.readInt();
		raf.seek(BaseRecordsFile.DATA_START_HEADER_LOCATION);
		long dataStart = raf.readLong();
		report.numRecords = numRecords;
		report.dataStartPtr = dataStart;

		if (numRecords < 0) {
			report.add(Severity.ERROR, "Header record count is negative (" + numRecords
					+ "); the header is corrupt.", -1, null, BaseRecordsFile.NUM_RECORDS_HEADER_LOCATION);
			return;
		}
		int readable = numRecords;
		long indexEnd = indexPositionToKeyFp(numRecords);
		if (indexEnd > length) {
			readable = (int) ((length - HEADER_LENGTH) / ENTRY_LENGTH);
			report.add(Severity.ERROR, "Header says " + numRecords + " records, which needs an index up to byte "
					+ indexEnd + ", but the file is only " + length + " bytes. Only the first " + readable
					+ " index entries can be checked.", -1, null, BaseRecordsFile.NUM_RECORDS_HEADER_LOCATION);
			indexEnd = indexPositionToKeyFp(readable);
		}
		boolean dataStartValid = true;
		if (dataStart < indexEnd) {
			dataStartValid = false;
			report.add(Severity.ERROR, "Data region starts at byte " + dataStart + ", inside the index, which ends at byte "
					+ indexEnd + ". Index entries and record data overwrite each other.",
					-1, null, BaseRecordsFile.DATA_START_HEADER_LOCATION);
		} else if (dataStart > length) {
			dataStartValid = false;
			report.add(Severity.ERROR, "Data start pointer (" + dataStart + ") is beyond the end of the file ("
					+ length + " bytes).", -1, null, BaseRecordsFile.DATA_START_HEADER_LOCATION);
		}

		List<Entry> entries = readIndex(raf, readable, report);
		checkEntries(entries, report, length, dataStartValid ? dataStart : indexEnd);
		if (dataStartValid) {
			checkLayout(entries, report, length, dataStart, numRecords);
		}
		if (deep) {
			checkData(raf, entries, report);
		}
		if (!report.hasProblems()) {
			report.add(Severity.INFO, "No problems found" + (deep ? "." : " in the file structure (record contents not checked)."),
					-1, null, -1);
		}
	}

	/**
	 * Parses the index entries of an open file, as far as they fit in the
	 * file, and flags each entry whose location values are usable
	 * ({@link Entry#sane}). Problems are not reported.
	 */
	static List<Entry> parseEntries(RandomAccessFile raf) throws IOException {
		long length = raf.length();
		if (length < HEADER_LENGTH) {
			return new ArrayList<Entry>();
		}
		raf.seek(BaseRecordsFile.NUM_RECORDS_HEADER_LOCATION);
		int numRecords = raf.readInt();
		raf.seek(BaseRecordsFile.DATA_START_HEADER_LOCATION);
		long dataStart = raf.readLong();
		if (numRecords < 0) {
			return new ArrayList<Entry>();
		}
		long indexEnd = indexPositionToKeyFp(numRecords);
		boolean headerConsistent = indexEnd <= length && indexEnd <= dataStart && dataStart <= length;
		int readable = numRecords;
		if (indexEnd > length) {
			readable = (int) ((length - HEADER_LENGTH) / ENTRY_LENGTH);
		}
		Report scratch = new Report(null);
		List<Entry> entries = readIndex(raf, readable, scratch);
		if (!headerConsistent) {
			// The record count or the data start pointer is wrong. Deletes
			// keep the index compact, so the real entries are the ones before
			// the first empty (all zero) slot.
			for (int i = 0; i < entries.size(); i++) {
				Entry e = entries.get(i);
				if ("".equals(e.key) && e.dataPointer == 0 && e.capacity == 0 && e.count == 0) {
					entries = new ArrayList<Entry>(entries.subList(0, i));
					break;
				}
			}
		}
		// Record data must lie after the index entries that were parsed.
		checkEntries(entries, scratch, length, indexPositionToKeyFp(entries.size()));
		return entries;
	}

	private static long indexPositionToKeyFp(int pos) {
		return HEADER_LENGTH + ((long) ENTRY_LENGTH * pos);
	}

	private static List<Entry> readIndex(RandomAccessFile raf, int count, Report report) throws IOException {
		List<Entry> entries = new ArrayList<Entry>(count);
		if (count == 0) {
			return entries;
		}
		byte[] index = new byte[ENTRY_LENGTH * count];
		raf.seek(HEADER_LENGTH);
		raf.readFully(index);
		Map<String, Integer> keys = new HashMap<String, Integer>();
		for (int i = 0; i < count; i++) {
			int base = i * ENTRY_LENGTH;
			long entryFp = indexPositionToKeyFp(i);
			Entry entry = new Entry();
			entry.index = i;
			int keyLength = ((index[base] & 0xff) << 8) | (index[base + 1] & 0xff);
			if (keyLength > KEY_LENGTH - 2) {
				report.add(Severity.ERROR, "Key length " + keyLength + " exceeds the " + (KEY_LENGTH - 2)
						+ " bytes available in the key slot; the index entry is corrupt.", i, null, entryFp);
			} else {
				try {
					entry.key = new DataInputStream(new ByteArrayInputStream(index, base, KEY_LENGTH)).readUTF();
				} catch (IOException e) {
					report.add(Severity.ERROR, "Key cannot be decoded (" + e.getMessage() + "); the index entry is corrupt.",
							i, null, entryFp);
				}
			}
			DataInputStream header = new DataInputStream(new ByteArrayInputStream(index, base + KEY_LENGTH,
					ENTRY_LENGTH - KEY_LENGTH));
			entry.dataPointer = header.readLong();
			entry.capacity = header.readInt();
			entry.count = header.readInt();
			if (entry.key != null) {
				Integer previous = keys.put(entry.key, i);
				if (previous != null) {
					report.add(Severity.ERROR, "Duplicate key, also used by record #" + previous
							+ ". Only one of them is reachable when the file is opened.", i, entry.key, entryFp);
				}
			}
			entries.add(entry);
		}
		return entries;
	}

	private static void checkEntries(List<Entry> entries, Report report, long length, long dataStart) {
		for (Entry e : entries) {
			long headerFp = indexPositionToKeyFp(e.index) + KEY_LENGTH;
			boolean sane = true;
			if (e.capacity < 1) {
				report.add(Severity.ERROR, "Record capacity is " + e.capacity + "; it must be at least 1.",
						e.index, e.key, headerFp);
				sane = false;
			}
			if (e.count < 0 || e.count > e.capacity) {
				report.add(Severity.ERROR, "Record data count (" + e.count + ") is outside 0.." + e.capacity
						+ " (its capacity).", e.index, e.key, headerFp);
			} else if (e.count == 0) {
				report.add(Severity.ERROR, "Record has no data (data count is 0); reading it will fail.",
						e.index, e.key, headerFp);
			}
			if (e.dataPointer < dataStart) {
				report.add(Severity.ERROR, "Record data starts at byte " + e.dataPointer
						+ ", before the data region (byte " + dataStart + "), i.e. inside the header or index.",
						e.index, e.key, headerFp);
				sane = false;
			} else if (sane && e.dataPointer + e.capacity > length) {
				report.add(Severity.ERROR, "Record data ends at byte " + (e.dataPointer + e.capacity)
						+ ", beyond the end of the file (" + length + " bytes).", e.index, e.key, headerFp);
				sane = false;
			}
			e.sane = sane;
		}
	}

	private static void checkLayout(List<Entry> entries, Report report, long length, long dataStart,
			int numRecords) {
		List<Entry> sorted = new ArrayList<Entry>();
		for (Entry e : entries) {
			if (e.sane) {
				sorted.add(e);
			}
		}
		Collections.sort(sorted, new Comparator<Entry>() {
			public int compare(Entry a, Entry b) {
				return a.dataPointer < b.dataPointer ? -1 : (a.dataPointer > b.dataPointer ? 1 : 0);
			}
		});
		long cursor = dataStart;
		Entry previous = null;
		int freeSlots = (int) Math.max(0, (dataStart - HEADER_LENGTH) / ENTRY_LENGTH - numRecords);
		for (Entry e : sorted) {
			if (e.dataPointer > cursor) {
				long gap = e.dataPointer - cursor;
				if (previous == null) {
					report.add(Severity.ERROR, gap + " bytes at the start of the data region (bytes " + cursor + "-"
							+ (e.dataPointer - 1) + ") are not owned by any record. When the index grows into them, "
							+ "older org.gumtree.core versions fail with a NullPointerException in "
							+ "BaseRecordsFile.insureIndexSpace and no record can be added. "
							+ (freeSlots == 0 ? "The index is full, so the next new record will trigger this."
									: "The index has " + freeSlots + " free slot(s) left before this happens."),
							e.index, e.key, cursor);
				} else {
					report.add(Severity.WARNING, gap + " bytes (bytes " + cursor + "-" + (e.dataPointer - 1)
							+ ") between record #" + previous.index + " and this record are not owned by any record. "
							+ "The space is wasted, and older org.gumtree.core versions fail with a "
							+ "NullPointerException if the index grows into it.", e.index, e.key, cursor);
				}
			} else if (e.dataPointer < cursor && previous != null) {
				report.add(Severity.ERROR, "Record data (bytes " + e.dataPointer + "-"
						+ (e.dataPointer + e.capacity - 1) + ") overlaps record #" + previous.index
						+ (previous.key != null ? " (" + previous.key + ")" : "")
						+ ". Writing either record corrupts the other.", e.index, e.key, e.dataPointer);
			}
			if (e.dataPointer + e.capacity > cursor) {
				cursor = e.dataPointer + e.capacity;
				previous = e;
			}
		}
		if (cursor < length) {
			report.add(Severity.WARNING, (length - cursor) + " bytes at the end of the file (bytes " + cursor + "-"
					+ (length - 1) + ") are not owned by any record and are wasted.", -1, null, cursor);
		}
	}

	private static void checkData(RandomAccessFile raf, List<Entry> entries, Report report) throws IOException {
		for (Entry e : entries) {
			if (!e.sane || e.count <= 0 || e.count > e.capacity) {
				continue;
			}
			byte[] data = new byte[e.count];
			raf.seek(e.dataPointer);
			raf.readFully(data);
			ObjectInputStream in = null;
			try {
				in = new ObjectInputStream(new ByteArrayInputStream(data));
				in.readObject();
			} catch (ClassNotFoundException ex) {
				report.add(Severity.INFO, "Record holds an object of class " + ex.getMessage()
						+ ", which is not available here; its data could not be verified.", e.index, e.key, e.dataPointer);
			} catch (Exception ex) {
				report.add(Severity.ERROR, "Record data cannot be deserialised (" + ex + "); the data is corrupt.",
						e.index, e.key, e.dataPointer);
			} finally {
				if (in != null) {
					try {
						in.close();
					} catch (IOException ignore) {
						// ignore
					}
				}
			}
		}
	}

	/**
	 * Command line use: prints the report for each file argument. Pass
	 * -deep to also check record contents.
	 */
	public static void main(String[] args) throws IOException {
		boolean deep = false;
		for (String arg : args) {
			if ("-deep".equals(arg)) {
				deep = true;
			}
		}
		for (String arg : args) {
			if (!"-deep".equals(arg)) {
				System.out.print(check(new File(arg), deep));
			}
		}
	}
}
