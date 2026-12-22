/*
 * Copyright (C) 2017 The Language Archive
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
package nl.mpi.tla.flat.deposit.action;

import java.io.File;
import java.net.URI;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;
import javax.xml.transform.TransformerConfigurationException;
import javax.xml.transform.TransformerException;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.stream.StreamResult;
import net.sf.saxon.s9api.QName;
import net.sf.saxon.s9api.SaxonApiException;
import net.sf.saxon.s9api.XdmAtomicValue;
import net.sf.saxon.s9api.XdmDestination;
import net.sf.saxon.s9api.XdmItem;
import net.sf.saxon.s9api.XdmNode;
import net.sf.saxon.s9api.XdmValue;
import net.sf.saxon.s9api.XsltTransformer;
import nl.mpi.tla.flat.deposit.Context;
import nl.mpi.tla.flat.deposit.DepositException;
import nl.mpi.tla.flat.deposit.sip.Collection;
import nl.mpi.tla.flat.deposit.util.Global;
import static nl.mpi.tla.flat.deposit.util.Global.NAMESPACES;
import nl.mpi.tla.util.Saxon;
import nl.mpi.tla.util.SaxonListener;
import org.apache.commons.io.FileUtils;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

/**
 *
 * @author menzowi
 * @author pavsri
 */
public class UpdateCollections extends FedoraAction {

    private static final org.slf4j.Logger logger = LoggerFactory.getLogger(UpdateCollections.class.getName());

    private File dir = null;
    private File first = null;

    private XsltTransformer upsert = null;

    @Override
    public boolean perform(Context context) throws DepositException {
        try {
            connect(context);

            XdmValue namespaces = context.getProperty("fedoraNamespace", "lat");

            // create the output dir
            dir = new File(getParameter("dir","./fox"));
            if (!dir.exists())
                 FileUtils.forceMkdir(dir);

            if (this.hasParameter("firstDir")) {
                first = new File(getParameter("firstDir"));
                if (!first.exists())
                     FileUtils.forceMkdir(first);
            } else
                first = dir;


            // prep the stylesheet
            upsert = Saxon.buildTransformer(UpdateCollections.class.getResource("/UpdateCollections/upsert-collection.xsl")).load();
            SaxonListener listener = new SaxonListener("UpdateCollections",MDC.get("sip"));
            setMessageHandler(upsert, listener);
            upsert.setErrorListener(listener);
            if (this.hasParameter("try-fix-pid"))
                logger.warn("Enabled 'trying to fix a broken PID in a collection', never do this in production!");
            pending.clear();

            URI sipFID = context.getSIP().getFID();
            String newSIP = context.getSIP().getPID().toString();
            String oldSIP = null;
            if (context.getSIP().isUpdate()) {
                URI old = this.lookupPID(context.getSIP().getFID(true));
                if (old == null)
                    throw new DepositException("The current PID of SIP["+sipFID+"] is unknown!");
                oldSIP = old.toString();
            }
            // loop over collections
            for (Collection col:context.getSIP().getCollections(false)) {
                logger.debug("isPartOf collection["+col.getURI()+"]["+(col.hasFID()?col.getFID():"")+"]");
                if (col.hasPID() && col.getPID().equals(context.getSIP().getPID()))
                    throw new DepositException("direct cycle for PID["+col.getPID()+"]");
                else if (col.getURI().equals(context.getSIP().getPID()))
                    throw new DepositException("direct cycle for PID["+col.getURI()+"]");
                else if (col.hasFID() && col.getFID().equals(context.getSIP().getFID()))
                    throw new DepositException("direct cycle for FID["+col.getFID()+"]");
                if (!col.hasFID()) {
                    logger.debug("Collection["+col.getURI()+"] skipped: unknown FID!");
                } else if (!inNamespaces(col, namespaces)) {
                    logger.debug("Collection["+col.getURI()+"] skipped: FID in an unknown namespace!");
                } else if (!hasCMDDatastream(col.getFID(true))) {
                    // A parent without CMD (an overarching container that
                    // only structures the archive) has no metadata record
                    // that refers to its members, so there is nothing to update.
                    logger.info("Collection["+col.getFID()+"] has no CMD, nothing to update");
                } else {
                    updateCollection(new ArrayDeque<>(), first, col, sipFID, oldSIP, newSIP, namespaces);
                }
            }
        } catch (Exception ex) {
            throw new DepositException(ex);
        }
        return true;
    }

    /** The updated, but not yet deposited, record of a collection. */
    private static final class Pending {
        XdmNode record;
        File file;
        String oldPID;
        String newPID;
        boolean minted;
    }

    // Keyed by clean FID. A collection can be reached via several of its members,
    // each time the update has to build upon the previous one, under the same new PID.
    private final Map<String,Pending> pending = new HashMap<>();

    private static boolean inNamespaces(Collection col, XdmValue namespaces) throws DepositException {
        for (XdmItem ns:namespaces)
            if (col.getFID().toString().startsWith(ns.getStringValue()+"_"))
                return true;
        return false;
    }

    private static String selfLink(XdmNode record) throws SaxonApiException {
        String self = Saxon.xpath2string(record, "normalize-space(/cmd:CMD/cmd:Header/cmd:MdSelfLink)",null,NAMESPACES);
        return self.matches("(hdl:|http(s)?://hdl\\.handle\\.net/).*") ? Global.asHandleURL(URI.create(self)).toString() : self;
    }

    /**
     * Refer to the new PID of a member in the record of a collection. When that results
     * in a new PID for the collection itself its parents are updated as well.
     *
     * @param path the members of this collection which are currently being updated
     */
    private void updateCollection(Deque<String> path, File target, Collection col, URI fidPart, String oldPart, String newPart, XdmValue namespaces) throws DepositException {
        try {
            String fid = col.getFID(true).toString();
            if (path.contains(fid))
                throw new DepositException("(in)direct cycle["+path+"] for FID["+fid+"]");

            Pending state = pending.get(fid);
            if (state == null) {
                state = new Pending();
                state.record = getCMDDataStream(col.getFID(true));
                if (state.record == null)
                    throw new DepositException("no CMD for FID["+fid+"]!");
                state.oldPID = (col.hasPID()?col.getPID().toString():selfLink(state.record));
                // <fid>.CMD.<asof>.xml
                state.file = new File(target, fid.replaceAll("[^a-zA-Z0-9\\-]", "_")+".CMD."+new Date().getTime()+".xml");
                pending.put(fid, state);
            }

            // (re)set all parameters, as the transformer is shared
            upsert.clearParameters();
            upsert.setParameter(new QName("fid"),new XdmAtomicValue(fidPart));
            if (oldPart != null)
                upsert.setParameter(new QName("old-pid"),new XdmAtomicValue(oldPart));
            upsert.setParameter(new QName("new-pid"),new XdmAtomicValue(newPart));
            upsert.setParameter(new QName("prefix"),new XdmAtomicValue(getParameter("prefix")));
            // a deposit gives a collection at most one new PID
            upsert.setParameter(new QName("new-pid-eval"),new XdmAtomicValue(state.minted?"false()":getParameter("new-pid-eval","true()")));
            if (this.hasParameter("try-fix-pid"))
                upsert.setParameter(new QName("try-fix-pid"),new XdmAtomicValue(this.getParameter("try-fix-pid").toLowerCase().contains("t")));
            upsert.setSource(state.record.asSource());
            XdmDestination destination = new XdmDestination();
            upsert.setDestination(destination);
            upsert.transform();
            state.record = destination.getXdmNode();
            state.newPID = selfLink(state.record);

            // write to the fox dir, replacing the result of a previous member
            TransformerFactory.newInstance().newTransformer().transform(state.record.asSource(),new StreamResult(state.file));
            logger.info("created CMD["+state.file.getAbsolutePath()+"]");

            URI pid = new URI(state.newPID);
            col.setPID(pid);
            if (!state.minted && !state.newPID.equals(state.oldPID)) {
                state.minted = true;
                // update the identifier in the DC
                updateDC(state.file.getParentFile(),col.getFID(true),pid);
                // update the parent collections
                path.push(fid);
                for (Collection par:col.getParentCollections())
                    if (inNamespaces(par, namespaces))
                        updateCollection(path, dir, par, col.getFID(), state.oldPID, state.newPID, namespaces);
                path.pop();
            }
        } catch(Exception e) {
            throw new DepositException("Unexpected error["+e.getMessage()+"] while querying Fedora Commons!",e);
        }
    }

    private XsltTransformer dc = null;

    private void updateDC(File fox, URI fid, URI pid) throws SaxonApiException, TransformerConfigurationException, TransformerException, DepositException {
        // since FC6 the DC (and optional OLAC) datastream is the canonical XML
        // record, e.g., to be served via OAI-PMH, so replace the handle directly
        // in the record and leave it in the fox dir as a datastream update for
        // FedoraInteract to apply (within the Fedora transaction), where it also
        // refreshes the object's RDF index
        updateIdentifier(fox, fid, pid, "DC", true);
        updateIdentifier(fox, fid, pid, "OLAC", false);
    }

    private void updateIdentifier(File fox, URI fid, URI pid, String dsid, boolean required) throws SaxonApiException, TransformerConfigurationException, TransformerException, DepositException {
        XdmNode old = getXMLDataStream(fid, dsid);
        if (old == null) {
            if (required)
                throw new DepositException("no "+dsid+" datastream for FID["+fid+"]!");
            logger.debug("FID["+fid+"] has no "+dsid+" datastream, skipped");
            return;
        }
        if (dc == null) {
            dc = Saxon.buildTransformer(UpdateCollections.class.getResource("/UpdateCollections/update-dc.xsl")).load();
            SaxonListener listener = new SaxonListener("UpdateCollections",MDC.get("sip"));
            setMessageHandler(dc, listener);
            dc.setErrorListener(listener);
        }
        dc.setSource(old.asSource());
        XdmDestination destination = new XdmDestination();
        dc.setDestination(destination);
        dc.setParameter(new QName("new-pid"),new XdmAtomicValue(pid.toString()));
        dc.transform();
        if (!Saxon.xpath2boolean(destination.getXdmNode(), "/null")) {
            // write to fox dir: <fid>.<dsid>.<asof>.xml
            File  out = new File(fox + "/"+fid.toString().replaceAll("[^a-zA-Z0-9\\-]", "_")+"."+dsid+"."+new Date().getTime()+".xml");
            TransformerFactory.newInstance().newTransformer().transform(destination.getXdmNode().asSource(),new StreamResult(out));
            logger.info("created "+dsid+"["+out.getAbsolutePath()+"]");
        } else
            logger.debug(dsid+" of FID["+fid+"] already refers to PID["+pid+"]");
    }

}
