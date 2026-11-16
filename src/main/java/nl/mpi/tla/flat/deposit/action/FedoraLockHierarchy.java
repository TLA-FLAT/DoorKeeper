package nl.mpi.tla.flat.deposit.action;

import java.net.URI;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import net.sf.saxon.s9api.XdmAtomicValue;
import net.sf.saxon.s9api.XdmNode;
import net.sf.saxon.s9api.XdmValue;
import nl.mpi.tla.flat.deposit.Context;
import nl.mpi.tla.flat.deposit.DepositException;
import nl.mpi.tla.flat.deposit.sip.Collection;
import nl.mpi.tla.flat.deposit.sip.Resource;
import nl.mpi.tla.flat.deposit.sip.SIPInterface;

/**
 * Lock the SIP, its CMDI-backed collection ancestry and existing resources before
 * starting a transaction. Hierarchy discovery stops at parents without CMDI;
 * overarching repository containers are neither traversed nor locked.
 * Independent collection trees can archive concurrently. Discovery
 * runs again under the locks: an expanded write set fails before any writes,
 * rather than acquiring more locks out of order or using stale repository state.
 * Context cleanup holds these locks through rollback and post-commit processing.
 */
public class FedoraLockHierarchy extends FedoraLoadCollectionHierarchy {
    @Override public boolean perform(Context context) throws DepositException {
        if (context.hasInMemory("transLocation"))
            throw new DepositException("Hierarchy locking must run before starting the Fedora transaction");
        refresh(context);
        Set<String> locked = lockKeys(context);
        acquire(context, locked);
        refresh(context);
        Set<String> current = lockKeys(context);
        if (!locked.containsAll(current)) {
            current.removeAll(locked);
            throw new DepositException("Repository hierarchy or resources changed while waiting for locks; "
                    + "retry the ingest. Additional objects: " + current);
        }
        return true;
    }

    protected void refresh(Context context) throws DepositException {
        super.perform(context);
        SIPInterface sip = context.getSIP();
        if (sip.isUpdate() && sip.hasFID())
            sip.setFIDasOfTimeDate(lookupAsOfDateTime(sip.getFID(true)));
    }

    @Override protected void completeFID(Collection col) throws DepositException {
        // The init/validation run may have cached an older collection Handle.
        if (col.hasFID()) {
            URI pid = lookupPID(col.getFID(true));
            if (pid == null) throw new DepositException("Cannot refresh collection PID: " + col.getFID(true));
            if (!col.hasPID() || !col.getPID().equals(pid)) col.setPID(pid);
        }
        super.completeFID(col);
    }

    protected Set<String> lockKeys(Context context) throws DepositException {
        SIPInterface sip = context.getSIP();
        Set<String> keys = new TreeSet<>();
        // New objects receive unique identifiers later and have no shared state.
        if (sip.hasFID()) keys.add(sip.getFID(true).toString());
        for (Collection col : sip.getCollections(true)) keys.add(col.getFID(true).toString());
        for (Resource resource : sip.getResources())
            if (resource.hasFID()) keys.add(resource.getFID(true).toString());
        // Omitted resources are written by detachment too. Include the previous
        // CMDI, then recheck it while holding the SIP lock in case it changed.
        if (sip.isUpdate() && sip.hasFID()) keys.addAll(previousResourceKeys(sip.getFID(true)));
        return keys;
    }

    protected Set<String> previousResourceKeys(URI fid) throws DepositException {
        try {
            XdmNode previous = getXMLDataStream(fid, "CMD");
            if (previous == null) throw new DepositException("Cannot read previous CMDI for resource locks");
            // Share the same stable-FID/legacy-Handle interpretation as detachment.
            FedoraDetachResources reader = new FedoraDetachResources() {
                @Override public URI lookupFID(URI pid) throws DepositException {
                    return FedoraLockHierarchy.this.lookupFID(pid);
                }
            };
            return reader.resourceFids(previous);
        } catch (DepositException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new DepositException("Cannot discover previous resource locks", ex);
        }
    }

    protected void acquire(Context context, Set<String> keys) throws DepositException {
        Locking locking = new Locking();
        locking.setParameters(Map.of("key", XdmValue.makeSequence(keys.stream().map(XdmAtomicValue::new).toList()),
                "lockDir", new XdmAtomicValue(getParameter("lockDir"))));
        locking.perform(context);
    }
}
