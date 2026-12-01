/**
 * 
 */
package org.gumtree.service.db;

import java.io.File;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.regex.Matcher;
import java.util.regex.Pattern;


/**
 * @author nxi
 *
 */
public class ObjectDBService {

	private static Map<String, ObjectDBService> dbMap;
	
	private final static String PROP_NOTEBOOK_SAVEPATH = "gumtree.loggingDB.savePath";

	/** Timestamp format used in archive file names created by newDBInstance(). */
	private final static String ARCHIVE_TIMESTAMP_FORMAT = "yyyy-MM-dd'T'HH-mm-ss";
	/** Matches the "_timestamp.rdf" suffix of an archive file name. */
	private final static Pattern ARCHIVE_SUFFIX_PATTERN = Pattern.compile(
			"_(\\d{4}-\\d{2}-\\d{2}T\\d{2}-\\d{2}-\\d{2})\\.rdf");

	
	static {
		dbMap = new HashMap<String, ObjectDBService>();
	}
	
	private String name;
	private String path;
	private RecordsFile db;
	
	public synchronized static ObjectDBService getDb(String dbName) {
		if (!dbName.toLowerCase().endsWith(".rdf")) {
			dbName += ".rdf";
		}
		if (!dbMap.containsKey(dbName)) {
			ObjectDBService service = new ObjectDBService(dbName);
			dbMap.put(dbName, service);
			return service;
		}
		return dbMap.get(dbName);
	}
	
	public synchronized static ObjectDBService getDb(String path, String dbName) {
		if (!dbName.toLowerCase().endsWith(".rdf")) {
			dbName += ".rdf";
		}
		String fullPath = path + "/" + dbName;
		if (!dbMap.containsKey(fullPath)) {
			ObjectDBService service = new ObjectDBService(path, dbName);
			dbMap.put(fullPath, service);
			return service;
		}
		return dbMap.get(fullPath);
	}
	
	/**
	 * 
	 */
	public ObjectDBService(String name) {
		this(System.getProperty(PROP_NOTEBOOK_SAVEPATH), name);
	}

	public ObjectDBService(String path, String name) {
		this.name = name;
		this.path = path;
		String dbPath = path + "/" + name;
		File file = new File(dbPath);
		if (!file.exists()) {
			try {
				File parent = file.getParentFile();
				if (!parent.exists()) {
					parent.mkdirs();
				}
				db = new RecordsFile(dbPath, 1024);
			} catch (IOException e) {
				e.printStackTrace();
			} catch (RecordsFileException e) {
				e.printStackTrace();
			}
		} else {
			try {
				db = new TextDb(dbPath, "rw");
			} catch (IOException e) {
				e.printStackTrace();
			} catch (RecordsFileException e) {
				e.printStackTrace();
			}
		}
	}

	public synchronized void appendEntry(String key, Object entry) throws IOException, RecordsFileException {
		RecordWriter rw = new RecordWriter(key);
		rw.writeObject(entry);
		db.insertRecord(rw);
	}
	
	public synchronized Object getEntry(String key) throws RecordsFileException, IOException, ClassNotFoundException {
		RecordReader reader = db.readRecord(key);
		return reader.readObject();
	}
	
	public synchronized Object getEntry(int index) throws RecordsFileException, IOException, ClassNotFoundException {
		RecordReader reader = db.readRecord(index);
		return reader.readObject();
	}
	
	public synchronized String indexToKey(int index) throws IOException{
		return db.readKeyFromIndex(index);
	}
	
	public synchronized List<Object> getEntries(int start, int length) throws RecordsFileException, 
	IOException, ClassNotFoundException {
		List<Object> list = new ArrayList<Object>();
		if (start < 0) {
			return list;
		} else if (start - length + 1 < 0) {
			length = start + 1;
		}
		int numRecords = db.getNumRecords();
		if (start >= numRecords) {
			length = length - (start + 1 - numRecords);
			start = numRecords - 1;
			if (start - length + 1 < 0) {
				length = start + 1;
			}
		}
		for (int i = start; i > start - length; i--) {
			RecordReader reader = db.readRecord(i);
			list.add(reader.readObject());
		}
		return list;
	}
	
	public synchronized LinkedHashMap<String, Object> getKeyEntryPairs(int start, int length) throws RecordsFileException, 
	IOException, ClassNotFoundException {
		LinkedHashMap<String, Object> map = new LinkedHashMap<String, Object>();
		if (start < 0) {
			return map;
		} else if (start - length + 1 < 0) {
			length = start + 1;
		}
		int numRecords = db.getNumRecords();
		if (start >= numRecords) {
			length = length - (start + 1 - numRecords);
			start = numRecords - 1;
			if (start - length + 1 < 0) {
				length = start + 1;
			}
		}
		for (int i = start; i > start - length; i--) {
			String key = indexToKey(i);
			RecordReader reader = db.readRecord(i);
			map.put(key, reader.readObject());
		}
		return map;
	}
	
	public synchronized List<Object> getEntries(int length) throws RecordsFileException, 
	IOException, ClassNotFoundException {
		int start = db.getNumRecords() - 1;
		return getEntries(start, length);
	}
	
	public synchronized LinkedHashMap<String, Object> getKeyEntryPairs(int length) throws RecordsFileException, 
	IOException, ClassNotFoundException {
		int start = db.getNumRecords() - 1;
		return getKeyEntryPairs(start, length);
	}
	
	public synchronized int keyToIndex(String key) throws IOException {
		int index = 0;
		if (key == null || key.trim().length() == 0) {
			return -1;
		}
		String cKey;
		int numRecords = db.getNumRecords();
		while (index < numRecords) {
			cKey = db.readKeyFromIndex(index);
			if (key.equals(cKey)) {
				return index;
			}
			index++;
		}
		return -1;
	}
	
	public synchronized void removeEntry(String key) throws RecordsFileException, IOException {
		db.deleteRecord(key);
	}

	public void close() {
		// Remove this instance from the cache whichever key it was registered
		// under: getDb(name) uses the file name, getDb(path, name) uses the
		// full path. Synchronize on the class to match the static getDb().
		synchronized (ObjectDBService.class) {
			Iterator<Entry<String, ObjectDBService>> it = dbMap.entrySet().iterator();
			while (it.hasNext()) {
				if (it.next().getValue() == this) {
					it.remove();
				}
			}
		}
		synchronized (this) {
			if (db == null) {
				return;
			}
			try {
				db.close();
			} catch (IOException e) {
				e.printStackTrace();
			} catch (RecordsFileException e) {
				e.printStackTrace();
			} finally {
				db = null;
			}
		}
	}
	
	/**
	 * Archives the current database file by renaming it to
	 * <code>&lt;name&gt;_yyyy-MM-dd'T'HH-mm-ss.rdf</code> in the same folder,
	 * then starts a new empty database under the original file name. This
	 * instance stays registered in the cache and keeps working on the new
	 * file.
	 * <p>
	 * If the archive rename fails, the existing file is reopened (so this
	 * instance remains usable) and an IOException is thrown.
	 */
	public synchronized void newDBInstance() throws IOException, RecordsFileException {
		String dbPath = path + "/" + name;
		File oldFile = new File(dbPath);
		// Close only the underlying file; do not call close(), which would
		// also remove this (still in use) instance from the cache.
		if (db != null) {
			RecordsFile oldDb = db;
			db = null;
			oldDb.close();
		}
		if (oldFile.exists()) {
			String baseName = name.toLowerCase().endsWith(".rdf")
					? name.substring(0, name.length() - ".rdf".length()) : name;
			SimpleDateFormat dateFormat = new SimpleDateFormat(ARCHIVE_TIMESTAMP_FORMAT);
			File archiveFile = new File(oldFile.getParentFile(),
					baseName + "_" + dateFormat.format(new Date()) + ".rdf");
			if (!oldFile.renameTo(archiveFile)) {
				db = new TextDb(dbPath, "rw");
				throw new IOException("Failed to archive object database " + dbPath
						+ " to " + archiveFile.getPath());
			}
		}
		db = new RecordsFile(dbPath, 1024);
	}

	/**
	 * Lists the archive files that newDBInstance() created for the database
	 * <code>name</code> in folder <code>path</code>, newest first. The returned
	 * values are file names (with the .rdf extension) inside <code>path</code>.
	 */
	public static List<String> listArchives(String path, String name) {
		List<String> archives = new ArrayList<String>();
		if (path == null || name == null) {
			return archives;
		}
		String baseName = name.toLowerCase().endsWith(".rdf")
				? name.substring(0, name.length() - ".rdf".length()) : name;
		String[] files = new File(path).list();
		if (files == null) {
			return archives;
		}
		for (String file : files) {
			if (file.startsWith(baseName)
					&& ARCHIVE_SUFFIX_PATTERN.matcher(file.substring(baseName.length())).matches()) {
				archives.add(file);
			}
		}
		// The timestamp suffix sorts chronologically; newest first.
		Collections.sort(archives, Collections.reverseOrder());
		return archives;
	}

	/**
	 * Returns the time an archive file was created, parsed from its name, or
	 * null if the name is not an archive file name.
	 */
	public static Date getArchiveTime(String archiveName) {
		int idx = archiveName == null ? -1 : archiveName.lastIndexOf('_');
		if (idx < 0) {
			return null;
		}
		Matcher matcher = ARCHIVE_SUFFIX_PATTERN.matcher(archiveName.substring(idx));
		if (!matcher.matches()) {
			return null;
		}
		try {
			return new SimpleDateFormat(ARCHIVE_TIMESTAMP_FORMAT).parse(matcher.group(1));
		} catch (java.text.ParseException e) {
			return null;
		}
	}

	public synchronized int getNumRecords() {
		return db.getNumRecords();
	}

	public synchronized boolean keyExists(String key) {
		return db.recordExists(key);
	}

	public synchronized void updateEntry(String key, Object entry) throws IOException, RecordsFileException {
		RecordWriter rw = new RecordWriter(key);
		rw.writeObject(entry);
		db.updateRecord(rw);
	}

	public synchronized Enumeration<String> keys(){
		return db.enumerateKeys();
	}
}
