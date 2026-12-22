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
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.ListIterator;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Semaphore;
import javax.xml.transform.Source;
import javax.xml.transform.stream.StreamSource;
import net.sf.saxon.s9api.SaxonApiException;
import net.sf.saxon.s9api.XdmItem;
import net.sf.saxon.s9api.XdmNode;
import net.sf.saxon.s9api.XdmValue;
import nl.mpi.tla.flat.deposit.action.ActionInterface;
import nl.mpi.tla.util.Saxon;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 *
 * @author menzowi
 */
public class Flow {

    protected Boolean status = null;

    protected String next = null;

    private static final Logger logger = LoggerFactory.getLogger(Flow.class.getName());

    protected XdmNode spec = null;

    protected Context context = null;

    protected List<Action> noActions = new LinkedList<>();

    protected List<Action> initActions = noActions;

    protected List<Action> mainActions = noActions;

    protected List<Action> exceptionActions = noActions;

    protected List<Action> finalActions = noActions;

    protected boolean rollback = false;

    protected String start = null;

    protected String stop = null;

    protected Map<String, Semaphore> semaphores = new HashMap<>();

    public Flow(File spec,Map<String,XdmValue> params) throws DepositException {
        this(new StreamSource(spec),params);
    }

    public Flow(Source spec,Map<String,XdmValue> params) throws DepositException {
        try {
            this.spec = Saxon.buildDocument(spec);
        } catch(SaxonApiException e) {
            throw new DepositException(e);
        }
        this.context = new Context(this,this.spec,params);
        loadFlow();
    }

    private void loadFlow() throws DepositException {
        try {
            initActions = loadFlow(Saxon.xpath(spec, "/flow/init/action"));
            mainActions = loadFlow(Saxon.xpath(spec, "/flow/main/action"));
            exceptionActions = loadFlow(Saxon.xpath(spec, "/flow/exception/action"));
            finalActions = loadFlow(Saxon.xpath(spec, "/flow/final/action"));
            rollback = Saxon.xpath2boolean(spec, "exists(/flow/rollback)");
        } catch (SaxonApiException ex) {
            throw new DepositException(ex);
        }
    }

    private List<Action> loadFlow(XdmValue actions) throws DepositException {
        List<Action> flow = new LinkedList<>();
        for (XdmItem action:actions) {
            try {
                String name = Saxon.xpath2string(action,"@name");
                String clazz = Saxon.xpath2string(action,"@class");
                if (Saxon.hasAttribute(action,"when")) {
                    if (!Saxon.xpath2boolean(action,Saxon.xpath2string(action,"@when"),context.getProperties())) {
                        continue;
                    }
                }
                try {
                    // use the regular class loader to load the action class
                    Class<? extends ActionInterface> face = Class.forName(clazz).asSubclass(ActionInterface.class);
                    // instantiate the class and add it to the workflow
                    ActionInterface actionImpl = face.getDeclaredConstructor().newInstance();
                    actionImpl.setName(name!=null?name:clazz);
                    flow.add(new Action(actionImpl,Saxon.xpath(action, "parameter")));
                    if (Saxon.hasAttribute(action,"sema")) {
                        semaphores.put(actionImpl.getName(),new Semaphore(Integer.parseInt(Saxon.xpath2string(action, "@sema"))));
                    }
                } catch (ReflectiveOperationException | ClassCastException e) {
                    Flow.logger.error(" couldn't load action["+name+"]["+clazz+"]! "+e.getMessage());
                    throw new DepositException(e);
                }
            } catch (SaxonApiException ex) {
                Flow.logger.error(" couldn't load actions! "+ex.getMessage());
                throw new DepositException(ex);
            }
        }
        return flow;
    }

    public void setStart(String start) {
        this.start = start;
    }

    public String getStart() {
        return this.start;
    }

    public void setStop(String stop) {
        this.stop = stop;
    }

    public String getStop() {
        return this.stop;
    }

    public boolean isRerun() {
        return this.start != null;
    }

    public Context getContext() {
        return this.context;
    }

    public Boolean getStatus() {
        return this.status;
    }

    public String getNext() {
        return this.next;
    }

    public boolean run() throws DepositException {
        return run(null,null);
    }

    public boolean run(String stop) throws DepositException {
        return run(null,stop);
    }

    private void validateRange() throws DepositException {
        boolean started = start == null;
        for (Action action : mainActions) {
            if (!started && start.equals(action.getName())) started = true;
            if (started && stop != null && stop.equals(action.getName())) return;
        }
        if (!started) throw new DepositException("Unknown main workflow start action [" + start + "]");
        if (stop != null) throw new DepositException("Unknown or unreachable main workflow stop action ["
                + stop + "] for start [" + start + "]");
    }

    public boolean run(String start,String stop) throws DepositException {
        if (start != null)
            this.start = start;
        if (stop != null)
            this.stop = stop;
        // Invalid CLI ranges must not trigger init, final actions or rollback of a prior run.
        try {
            validateRange();
        } catch (DepositException ex) {
            status = Boolean.FALSE;
            context.setException(ex);
            context.close();
            throw ex;
        }
        DepositException t = null;
        try {
            if (initFlow()) {
                status = Boolean.valueOf(mainFlow(this.start,this.stop));
            } else {
                status = Boolean.FALSE;
            }
            if (!status.booleanValue())
                rollbackIfPossible();
        } catch (Exception e) {
            status = Boolean.FALSE;
            try {
                context.setException(e);
                exceptionFlow(e);
            } catch(DepositException x) {
                t = x;
                Flow.logger.error(" exception during the exception handling flow! "+x.getMessage(),x);
            }
            try {
                rollbackIfPossible();
            } catch(Exception x) {
                Flow.logger.error(" exception during the rollback! "+x.getMessage(),x);
            }
        } finally {
            try {
                finalFlow();
            } catch(DepositException x) {
                t = x;
                Flow.logger.error(" exception during the final flow! "+x.getMessage());
            } finally {
                try {
                    // Post-commit events, e.g. Drupal entities, mustn't be undone by a later run either.
                    context.sealRollbackLog();
                } catch (RuntimeException x) {
                    Flow.logger.error(" couldn't seal the rollback log! "+x.getMessage(),x);
                } finally {
                    context.close();
                }
            }
        }
        if (t != null) {
            context.setException(t);
            throw t;
        }
        return status.booleanValue();
    }

    /**
     * A successful Fedora transaction commit is the durability boundary.  In
     * particular, Drupal or memento processing can still fail after it; undoing
     * filesystem persistence then would leave Fedora external-content URLs
     * dangling.  Those failures must be retried/reconciled instead.
     */
    private void rollbackIfPossible() {
        if (!rollback)
            return;
        if (context.getCommitOutcome() == Context.CommitOutcome.UNKNOWN) {
            Flow.logger.error("Fedora commit unresolved for {}. Preserving files and skipping rollback.",
                    context.getFromMemory("transLocation"));
            return;
        }
        if (context.isCommitted()) {
            Flow.logger.error("workflow failed after the Fedora transaction was committed; skipping rollback");
            return;
        }
        rollback();
        context.writeRollbackBarrier("rollback");
        try {
            // actions may have restored the SIP, e.g. the location of its resources
            context.save();
        } catch (DepositException ex) {
            Flow.logger.error("couldn't save the SIP after the rollback!",ex);
        }
    }

    private boolean initFlow() throws DepositException {
        Flow.logger.debug("BEGIN  init flow");
        boolean next = true;
        for (Action action:initActions) {
            Flow.logger.debug("ACTION init flow["+action.getName()+"]");
            next = action.perform(context);
            context.save();
            if (!next) {
                Flow.logger.debug("ACTION init BREAK");
                break;
            }
        }
        Flow.logger.debug(" END   init flow["+next+"]");
        return next;
    }

    private boolean mainFlow(String start,String stop) throws DepositException {
        Flow.logger.debug("BEGIN  main flow start["+start+"] stop["+stop+"]");
        boolean cont = true;
        boolean run  = (start==null);
        if (next != null && !Objects.equals(next, start))
            Flow.logger.warn("main flow start["+start+"] doesn't match stop/break["+next+"] from previous run");
        for (Action action:mainActions) {
            this.next = action.getName();
            if (!run && start!=null && action.getName().equals(start))
                run = true;
            if (run) {
                Flow.logger.debug("ACTION main flow["+action.getName()+"]");
                cont = action.perform(context);
                context.save();
                if (!cont) {
                    Flow.logger.debug("ACTION main BREAK");
                    break;
                }
                if (stop!=null && action.getName().equals(stop)) {
                    Flow.logger.debug("ACTION main STOP");
                    break;
                }
            } else
                Flow.logger.debug("ACTION main flow["+action.getName()+"] skipped!");
                this.next = null;
            }
            Flow.logger.debug(" END   main flow["+cont+"]");
            return cont;

    }

    private boolean exceptionFlow(Exception e) throws DepositException {
        Flow.logger.debug("BEGIN  exception flow");
        boolean next = true;
        Flow.logger.error(" exception during the init or main flow! "+e.getMessage(),e);
        String reference = org.slf4j.MDC.get("sip");
        if (context.getCommitOutcome() == Context.CommitOutcome.UNKNOWN)
            UserLog.systemError("Archive status is uncertain. Contact support before retrying"
                    + (reference != null ? " and mention reference " + reference : "") + ".");
        else UserLog.systemError("The deposit could not be completed because of a system error. "
                + "Please try again. If the problem continues, contact support"
                + (reference != null ? " and mention reference " + reference : "") + ".");
        for (Action action:exceptionActions) {
            Flow.logger.debug("ACTION exception flow["+action.getName()+"]");
            next = action.perform(context);
            context.save();
            if (!next) {
                Flow.logger.debug("ACTION exception BREAK");
                break;
            }
        }
        Flow.logger.debug(" END   exception flow["+next+"]");
        return next;
    }

    private void rollback() {
        XdmNode log = context.getRollbackLog();
        for (int a=mainActions.size();a>0;a--) {
            Action action = mainActions.get((a - 1));
            try {
                action.rollback(context,context.getPendingRollbackEvents(log,action.getName()));
            } catch (SaxonApiException ex) {
                Flow.logger.error("error during rollback action["+action.getName()+"]",ex);
            }
        }
    }

    private boolean finalFlow() throws DepositException {
        Flow.logger.debug("BEGIN  final flow");
        boolean next = true;
        for (Action action:finalActions) {
            Flow.logger.debug("ACTION final flow["+action.getName()+"]");
            next = action.perform(context);
            context.save();
            if (!next) {
                Flow.logger.debug("ACTION final BREAK");
                break;
            }
        }
        Flow.logger.debug(" END   final flow["+next+"]");
        return next;
    }

    class Action {

        private ActionInterface action = null;
        private XdmValue params = null;

        public Action(ActionInterface action,XdmValue params) {
            this.action = action;
            this.params = params;
        }

        public String getName() {
            if (this.action==null)
                return null;
            return this.action.getName();
        }

        public boolean perform(Context context) throws DepositException {
            if (this.action==null)
                throw new DepositException("Action is unknown!");
            if (this.params==null)
                throw new DepositException("Action["+this.action.getName()+"] parameters are unknown!");
            try {
                this.action.setParameters(context.loadParameters(new LinkedHashMap<String,XdmValue>(),this.params,"parameter"));
            } catch (SaxonApiException e) {
                throw new DepositException("JIT loading and expanding parameters for action["+this.action.getName()+"] failed!",e);
            }
            try {
                if (semaphores.containsKey(this.getName()))
                    semaphores.get(this.getName()).acquireUninterruptibly();
                return this.action.perform(context);
            } finally {
                if (semaphores.containsKey(this.getName()))
                    semaphores.get(this.getName()).release();
            }
        }

        public void rollback(Context context,List<XdmItem> events) {
            Flow.logger.debug("rollback action["+this.action.getName()+"]["+this.action.getClass().getName()+"]");
            for (ListIterator<XdmItem> iter = events.listIterator(events.size());iter.hasPrevious();) {
                try {
                    XdmItem x = iter.previous();
                    Flow.logger.debug("- rollback event["+Saxon.xpath2string(x,"@type")+"]");
                    for (XdmItem p:Saxon.xpath(x, "./param"))
                        Flow.logger.debug("- - param["+Saxon.xpath2string(p, "@name")+"="+Saxon.xpath2string(p, "@value")+"]");
                } catch (SaxonApiException ex) {
                }
            }
            this.action.rollback(context, events);
        }
    }
}
