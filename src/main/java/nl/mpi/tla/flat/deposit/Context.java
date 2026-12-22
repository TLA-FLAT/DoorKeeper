/*
 * Copyright (C) 2015-2017 The Language Archive
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package nl.mpi.tla.flat.deposit;

import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringReader;
import java.net.URI;

import nl.mpi.tla.flat.deposit.sip.SIPInterface;
import java.util.LinkedHashMap;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import javax.xml.transform.stream.StreamSource;
import net.sf.saxon.s9api.SaxonApiException;
import net.sf.saxon.s9api.XdmAtomicValue;
import net.sf.saxon.s9api.XdmEmptySequence;
import net.sf.saxon.s9api.XdmItem;
import net.sf.saxon.s9api.XdmNode;
import net.sf.saxon.s9api.XdmValue;
import nl.mpi.tla.flat.deposit.action.ActionInterface;
import nl.mpi.tla.flat.deposit.context.ImportPropertiesInterface;
import nl.mpi.tla.flat.deposit.util.Global;
import nl.mpi.tla.util.Saxon;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.Marker;
import org.supercsv.io.CsvListWriter;
import org.supercsv.io.ICsvListWriter;
import org.supercsv.prefs.CsvPreference;

import com.opencsv.CSVReader;
import com.opencsv.exceptions.CsvException;
import java.nio.file.Path;

/**
 *
 * @author menzowi
 * @author pavsri
 */
public class Context {

	private static final Logger logger = LoggerFactory.getLogger(Context.class.getName());

	protected Logger actionLogger = logger;
	protected Marker marker = null;

	protected Flow flow = null;

	protected Map<String, XdmValue> props = new LinkedHashMap<>();

	protected Map<URI, URI> pids = new LinkedHashMap<>();

	protected SIPInterface sip = null;

	protected Exception ex = null;

	protected PrintWriter rollbackLog = null;

	protected Map<String, Object> memory = new LinkedHashMap<>();
	protected List<Runnable> cleanupTasks = new ArrayList<>();
	/* A Fedora transaction is no longer reversible after its commit succeeds. */
	public enum CommitOutcome { NOT_ATTEMPTED, UNKNOWN, COMMITTED, ROLLED_BACK }
	private CommitOutcome commitOutcome = CommitOutcome.NOT_ATTEMPTED;

	// constructor

	public Context(Flow flow, XdmNode spec, Map<String, XdmValue> params) throws DepositException {
		this.flow = flow;
		props.putAll(params);
		loadNamespaces(spec);
		loadProperties(spec);
		getSave();
	}

	// Flow

	public Flow getFlow() {
		return flow;
	}

	// Namespaces
	private void loadNamespaces(XdmNode spec) throws DepositException {
		try {
			for (XdmItem ns : Saxon.xpath(spec, "/flow/config/namespace"))
				Global.NAMESPACES.put(Saxon.xpath2string(ns, "@prefix"), Saxon.xpath2string(ns, "@uri"));
		} catch (SaxonApiException e) {
			throw new DepositException(e);
		}
	}

	// Properties

	private void loadProperties(XdmNode spec) throws DepositException {
		try {
			importProperties(spec);
			loadParameters(props, Saxon.xpath(spec, "/flow/config/property", props), "property");
		} catch (SaxonApiException e) {
			throw new DepositException(e);
		}
	}

	private void importProperties(XdmNode spec) throws SaxonApiException, DepositException {
		for (XdmItem imp : Saxon.xpath(spec, "/flow/config/import", props)) {
			String prefix = Saxon.xpath2string(imp, "@prefix",props);
			String clazz = Saxon.xpath2string(imp, "@class",props);
			try {
				Class<? extends ImportPropertiesInterface> face = Class.forName(clazz).asSubclass(ImportPropertiesInterface.class);
				ImportPropertiesInterface importer = face.getDeclaredConstructor().newInstance();
				importer.importProperties(prefix, props);
			} catch (ReflectiveOperationException | ClassCastException e) {
				logger.error(" couldn't load property importer[" + clazz + "][" + prefix + "]! " + e.getMessage());
				throw new DepositException(e);
			}
		}
	}

	public Map<String, XdmValue> getProperties() {
		return props;
	}

	public boolean hasProperty(String name) {
		return props.containsKey(name);
	}

	public XdmValue getProperty(String name, String def) {
		if (hasProperty(name))
			return props.get(name);
		return (new XdmAtomicValue(def));
	}

	public void setProperty(String name, XdmValue val) {
		props.put(name, val);
	}

	public synchronized void setCommitOutcome(CommitOutcome outcome) {
		// Record the barrier before the outcome: a commit isn't dispatched
		// unless later runs are guaranteed to leave its events alone.
		boolean guarded = commitOutcome == CommitOutcome.UNKNOWN || commitOutcome == CommitOutcome.COMMITTED;
		if (!guarded && (outcome == CommitOutcome.UNKNOWN || outcome == CommitOutcome.COMMITTED))
			writeRollbackBarrier("commit");
		else if (guarded && outcome == CommitOutcome.ROLLED_BACK)
			writeRollbackBarrier("commit-undone");
		commitOutcome = outcome;
	}

	public synchronized CommitOutcome getCommitOutcome() {
		return commitOutcome;
	}

	public void markCommitted() {
		setCommitOutcome(CommitOutcome.COMMITTED);
	}

	public boolean isCommitted() {
		return getCommitOutcome() == CommitOutcome.COMMITTED;
	}

	// SIP

	public boolean hasSIP() {
		return (this.sip != null);
	}

	public void setSIP(SIPInterface sip) throws DepositException {
		if (this.sip != null)
			throw new DepositException("SIP is already specified!");
		this.sip = sip;
	}

	public SIPInterface getSIP() throws DepositException {
		if (this.sip == null)
			throw new DepositException("SIP is not specified!");
		return this.sip;
	}

	// Save (the SIP)

	public boolean save() throws DepositException {
		saveEvent();
		return (this.hasSIP() ? this.sip.save() : false);
	}

	// PIDs

	public URI addPID(URI pid, URI red) {
		return pids.put(pid, red);
	}

	public void delPID(URI pid) {
		if (pids.containsKey(pid)) {
			pids.remove(pid);
		}
	}

	public boolean hasPID(URI pid) {
		return pids.containsKey(pid);
	}

	public URI getPID(URI pid) {
		return pids.get(pid);
	}

	public Map<URI, URI> getPIDs() {
		return pids;
	}

	// Memory

	public Object putInMemory(String key, Object val) {
		logger.debug("put memory key[" + key + "][" + val + "]");
		return memory.put(key, val);
	}

	public boolean hasInMemory(String key) {
		for (String k : memory.keySet())
			logger.debug("has memory key[" + k + "]");
		logger.debug("has memory key[" + key + "][" + memory.containsKey(key) + "]");
		return memory.containsKey(key);
	}

	public Object getFromMemory(String key) {
		logger.debug("get memory key[" + key + "][" + memory.get(key) + "]");
		return memory.get(key);
	}

	public Object remove(String key){
            logger.debug("remove memory key[" + key + "][" + memory.get(key) + "]");
            return memory.remove(key);
        }

	/** Register run-owned resources that must be released even when the flow fails. */
	public synchronized void registerCleanup(Runnable cleanup) {
		cleanupTasks.add(cleanup);
	}

	/** Release all run-owned resources. Safe to invoke more than once. */
	public void close() {
		List<Runnable> tasks;
		synchronized (this) {
			tasks = new ArrayList<>(cleanupTasks);
			cleanupTasks.clear();
		}
		Collections.reverse(tasks);
		for (Runnable cleanup : tasks) {
			try {
				cleanup.run();
			} catch (Exception ex) {
				logger.error("Couldn't release a workflow resource", ex);
			}
		}
		if (rollbackLog != null) {
			rollbackLog.flush();
			rollbackLog.close();
			rollbackLog = null;
		}
		org.slf4j.MDC.remove("sip");
	}

	// Exception

	public void setException(Exception ex) {
		this.ex = ex;
	}

	public boolean hasException() {
		return (this.ex != null);
	}

	// saving PIDs

	public Exception getException() {
		return this.ex;
	}

	public void saveEvent() {
		if (pids.isEmpty()) {
			logger.debug("No pids saved for this run- saveEvent()!");
			return;
		}
		String file = getPidFile();
		if (file == null)
			return;
		try (ICsvListWriter saveLog = new CsvListWriter(new FileWriter(file), CsvPreference.STANDARD_PREFERENCE)) {
			for (Map.Entry<URI, URI> entry : pids.entrySet()) {
				saveLog.write(entry.getKey().toString(), entry.getValue().toString());
				logger.debug("saved["+entry.getKey().toString()+","+entry.getValue().toString()+"]");
			}
		} catch (IOException ex) {
			logger.debug("Couldn't write pids to csv file[" + file + "]", ex);
		}
	}

	public String getPidFile() {
		String filename = null;
		logger.debug("XdmValue= " + this.getProperty("dk-pidList", "pids.csv"));
		if (this.getProperty("dk-pidList", "pids.csv") != null) {
			XdmValue pidFileProperty = this.getProperty("dk-pidList", "pids.csv");
			filename = Path.of(pidFileProperty.toString().startsWith(System.getProperty("file.separator"))?"":".",pidFileProperty.toString()).toString();
		} else {
			logger.debug("There is no pids saved! pids.csv is not present!");
		}
		return filename;
	}

	public void getSave() {
		String file = getPidFile();
		if (file != null) {
			File f = new File(file);
			if (!f.exists() || f.length() == 0) {
				logger.debug("pids.csv file does not exist in the path!");
				return;
			}
			try (CSVReader readLog = new CSVReader(new FileReader(file))) {
				Map<URI, URI> tempPids = new LinkedHashMap<>();
				List<String[]> readingData = readLog.readAll();
				for (String[] list : readingData) {
					tempPids.put(URI.create(list[0]), URI.create(list[1]));
				}
				pids = tempPids;
			} catch (IOException | CsvException ex) {
				logger.debug("Couldn't read save log file[" + this.getProperty("dk-pidList", "pids.csv").toString() + "]",ex);
			}
		} else
			logger.debug("No pids saved for this run!- getSave()");
	}

	// Rollback

	protected void initRollbackLog() {
		if (rollbackLog == null) {
			try {
				rollbackLog = new PrintWriter(
						new FileWriter(this.getProperty("dk-rollbackLog", "rollback.log").toString(), true), true);
			} catch (IOException ex) {
				logger.error("Couldn't create/open rollback log file["
						+ this.getProperty("dk-rollbackLog", "rollback.log").toString() + "]", ex);
				System.exit(1);
			}
		}
	}

	protected String escXML(String s) {
		return s.replaceAll("&", "&amp;").replaceAll("\"", "&quot;").replaceAll("'", "&apos;").replaceAll("<", "&lt;")
				.replaceAll(">", "&gt;");
	}

	public void registerRollbackEvent(ActionInterface action, String event, String... params) {
		initRollbackLog();
		if (params.length % 2 != 0) {
			logger.warn("uneven param list for action[" + action.getName() + "] event[" + event + "]!");
		}
		rollbackLog.format("<event action=\"%s\" type=\"%s\">", escXML(action.getName()), escXML(event));
		for (int p = 0; p < params.length; p++) {
			if ((p + 1) < params.length)
				rollbackLog.format("<param name=\"%s\" value=\"%s\"/>", escXML(params[p]), escXML(params[++p]));
			else
				rollbackLog.format("<param name=\"%s\"/>", escXML(params[p]));
		}
		rollbackLog.format("</event>");
		rollbackLog.flush();
	}

	/**
	 * Mark the events logged so far as settled. The rollback log outlives a run,
	 * so without a barrier a failing retry would also undo the work of an earlier
	 * run that has been committed, or that has been rolled back already.
	 */
	void writeRollbackBarrier(String type) {
		File log = new File(this.getProperty("dk-rollbackLog", "rollback.log").toString());
		if (rollbackLog == null && log.length() == 0)
			return; // no events, so nothing to protect
		initRollbackLog();
		rollbackLog.format("<barrier type=\"%s\"/>", escXML(type));
		if (rollbackLog.checkError())
			throw new IllegalStateException("Couldn't write to the rollback log file[" + log + "]");
	}

	/** Protect everything this run logged when its commit has, or may have, succeeded. */
	void sealRollbackLog() {
		CommitOutcome outcome = getCommitOutcome();
		if (outcome == CommitOutcome.COMMITTED || outcome == CommitOutcome.UNKNOWN)
			writeRollbackBarrier("commit");
	}

	/** The events of an action that haven't been settled by a commit or an earlier rollback. */
	List<XdmItem> getPendingRollbackEvents(XdmNode log, String action) throws SaxonApiException {
		return Saxon.xpathList(log, "/rollback/event[@action=$action][not(following-sibling::barrier["
				+ "@type='rollback' or (@type='commit' and not(following-sibling::barrier[1]/@type='commit-undone'))])]",
				Map.of("action", new XdmAtomicValue(action)));
	}

	public XdmNode getRollbackLog() {
		try {
			initRollbackLog();
			rollbackLog.flush();
			rollbackLog.close();
			rollbackLog = null; // force reopening if needed
			String xml = "<?xml version=\"1.0\" ?>\n" + "<!DOCTYPE rollback [<!ENTITY data SYSTEM \"rollback.log\">]>\n"
					+ "<rollback>&data;</rollback>";
			xml = xml.replaceAll("rollback.log", this.getProperty("dk-rollbackLog", "rollback.log").toString());
			return Saxon.buildDocument(new StreamSource(new StringReader(xml)));
		} catch (SaxonApiException ex) {
			logger.error("Couldn't read rollback log file["
					+ this.getProperty("dk-rollbackLog", "rollback.log").toString() + "]", ex);
			System.exit(1);
		}
		return null;
	}

	// Utilities: general method to load properties or parameters

	public Map<String, XdmValue> loadParameters(Map<String, XdmValue> map, XdmValue params, String type)
			throws SaxonApiException, DepositException {
		for (XdmItem param : params) {
			String name = Saxon.xpath2string(param, "@name");
			if (Saxon.hasAttribute(param, "when")) {
				if (!Saxon.xpath2boolean(param, Saxon.xpath2string(param, "@when"), props)) {
					continue;
				}
			}
			if (Saxon.xpath2boolean(param, "../" + type + "[@name='" + name + "']/@uniq='true'")) {
				if (map.containsKey(name)) {
					logger.error(type + "[" + name + "] should be unique!");
					throw new DepositException(type + "[" + name + "] should be unique!");
				}
			}
			if (Saxon.hasAttribute(param, "value")) {
				String avt = Saxon.avt(Saxon.xpath2string(param, "@value"), param, props, Global.NAMESPACES);
				XdmValue val = new XdmAtomicValue(avt);
				if (map.containsKey(name))
					map.put(name, map.get(name).append(val));
				else
					map.put(name, val);
			} else if (Saxon.hasAttribute(param, "xpath")) {
				try {
					XdmValue val = Saxon.xpath(param, Saxon.xpath2string(param, "@xpath"), props, Global.NAMESPACES);
					if (map.containsKey(name))
						map.put(name, map.get(name).append(val));
					else
						map.put(name, val);
				} catch (SaxonApiException e) {
					logger.error(type + "[" + name + "] xpath[" + Saxon.xpath2string(param, "@xpath")
							+ "] couldn't be evaluated! " + e.getMessage());
					throw new DepositException(e);
				}
			}
			if (!map.containsKey(name))
				continue; // neither a value nor an xpath
			int i = 1;
			for (XdmItem val : map.get(name))
				logger.debug(type + "[" + name + "][" + (i++) + "/" + map.get(name).size() + "]["
						+ val.getStringValue() + "]");
		}
		boolean closure = true;
		int c = 0;
		do {
			c++;
			closure = true;
			for (String name : map.keySet()) {
				XdmValue vals = map.get(name);
				XdmValue nvals = null;
				for (XdmItem val : vals) {
					String avt = Saxon.avt(val.toString(), val, props, Global.NAMESPACES, false);
					if (!val.toString().equals(avt))
						closure = false;
					if (nvals == null)
						nvals = new XdmAtomicValue(avt);
					else
						nvals = nvals.append(new XdmAtomicValue(avt));
				}
				map.put(name, nvals == null ? XdmEmptySequence.getInstance() : nvals);
				logger.debug("closure[" + c + "] " + type + "[" + name + "][" + map.get(name) + "]");
			}
		} while (!closure);
		for (String name : map.keySet()) {
			XdmValue vals = map.get(name);
			XdmValue nvals = null;
			for (XdmItem val : vals) {
				String v = val.toString().replaceAll("\\{\\{", "{").replaceAll("\\}\\}", "}");
				if (nvals == null)
					nvals = new XdmAtomicValue(v);
				else
					nvals = nvals.append(new XdmAtomicValue(v));
			}
			map.put(name, nvals == null ? XdmEmptySequence.getInstance() : nvals);
		}
		return map;
	}

}
