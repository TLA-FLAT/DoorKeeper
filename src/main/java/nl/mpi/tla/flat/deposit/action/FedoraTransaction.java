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
package nl.mpi.tla.flat.deposit.action;

import org.fcrepo.client.*;
import java.nio.charset.StandardCharsets;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.client.methods.HttpRequestBase;
import org.apache.http.client.methods.HttpPut;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.client.methods.HttpDelete;
import nl.mpi.tla.flat.deposit.Context.CommitOutcome;
import java.io.File;
import java.net.URI;
import java.util.List;
import java.util.ListIterator;
import net.sf.saxon.s9api.XdmItem;
import nl.mpi.tla.flat.deposit.Context;
import nl.mpi.tla.flat.deposit.DepositException;
import nl.mpi.tla.util.Saxon;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.apache.commons.configuration.XMLConfiguration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import nl.mpi.tla.flat.deposit.action.fedoratransaction.util.FedoraTransactionThread;

/**
 * @author menzowi
 * @author pavsri
 */
public class FedoraTransaction extends FedoraAction {

	private static final Logger logger = LoggerFactory.getLogger(FedoraTransaction.class.getName());
        private static final String KEEP_ALIVE_TASK = "fedoraTransactionKeepAliveTask";
        private static final String KEEP_ALIVE_EXECUTOR = "fedoraTransactionKeepAliveExecutor";

	private static final int[] POLL_DELAYS_SECONDS = {2, 4, 8, 16, 30};

        int commitTimeoutMillis() {
            return 120000;
        }

        private FcrepoResponse request(HttpRequestBase request, int timeoutMs) throws FcrepoOperationFailedException {
            request.setConfig(RequestConfig.custom().setConnectTimeout(10000)
                    .setConnectionRequestTimeout(10000).setSocketTimeout(timeoutMs)
                    .setRedirectsEnabled(false).build());
            return fedoraClient.executeRequest(request.getURI(), request);
        }

        private void commit(Context context, URI uri) throws DepositException {
            // From dispatch until positive confirmation, filesystem rollback is unsafe.
            context.setCommitOutcome(CommitOutcome.UNKNOWN);
            Exception failure;
            try (FcrepoResponse response = request(new HttpPut(uri), commitTimeoutMillis())) {
                if (response.getStatusCode() == 204) {
                    context.markCommitted();
                    return;
                }
                failure = new DepositException("Fedora commit returned HTTP " + response.getStatusCode());
            } catch (Exception ex) {
                if (context.isCommitted()) {
                    logger.warn("Failed to close confirmed commit response for {}", uri, ex);
                    return;
                }
                failure = ex;
            }
            logger.warn("Checking uncertain Fedora commit for {}", uri, failure);
            try {
                for (int i = 0; i < POLL_DELAYS_SECONDS.length; i++) {
                    waitBeforePoll(POLL_DELAYS_SECONDS[i]);
                    boolean open;
                    try (FcrepoResponse response = request(new HttpGet(uri), 10000)) {
                        open = response.getStatusCode() == 204;
                        if (response.getStatusCode() == 410) {
                            context.setCommitOutcome(closedOutcome(uri, response));
                            break;
                        }
                        if (response.getStatusCode() == 404) break;
                    } catch (Exception ex) {
                        logger.warn("Failed to check transaction {}", uri, ex);
                        continue;
                    }
                    // Only the last poll can authorize a DELETE, never a stale open status.
                    if (open && i == POLL_DELAYS_SECONDS.length - 1) {
                        try (FcrepoResponse response = request(new HttpDelete(uri), 10000)) {
                            if (response.getStatusCode() == 204)
                                context.setCommitOutcome(CommitOutcome.ROLLED_BACK);
                            else if (response.getStatusCode() == 410)
                                context.setCommitOutcome(closedOutcome(uri, response));
                        } catch (Exception ex) {
                            logger.warn("Failed to confirm rollback for {}", uri, ex);
                        }
                    }
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                failure.addSuppressed(ex);
            }
            if (context.isCommitted()) {
                logger.info("Confirmed Fedora commit after polling {}", uri);
                return;
            }
            if (context.getCommitOutcome() == CommitOutcome.ROLLED_BACK)
                throw new DepositException("Fedora confirmed rollback of " + uri, failure);
            throw new DepositException("Unresolved Fedora commit for " + uri
                    + ". Preserve files and reconcile before retrying.", failure);
        }

        void waitBeforePoll(int seconds) throws InterruptedException {
            TimeUnit.SECONDS.sleep(seconds);
        }

        // Fedora 6.5.1 returns plain text. Expiry, missing bodies and unfamiliar
        // messages cannot establish the outcome of an earlier commit.
        private CommitOutcome closedOutcome(URI uri, FcrepoResponse response) throws java.io.IOException {
            if (response.getBody() == null) return CommitOutcome.UNKNOWN;
            String message = new String(response.getBody().readNBytes(4096), StandardCharsets.UTF_8).trim();
            String prefix = "Transaction with transactionId: " + uri.getPath().substring(uri.getPath().lastIndexOf('/') + 1);
            if (message.equals(prefix + " has already been committed.")) return CommitOutcome.COMMITTED;
            if (message.equals(prefix + " has already been rolled back.")) return CommitOutcome.ROLLED_BACK;
            return CommitOutcome.UNKNOWN;
        }

        @Override
	public boolean perform(Context context) throws DepositException {

            connect(context);

            try {
                fedoraConfig = new XMLConfiguration(new File(getParameter("fedoraConfig")));
            } catch(Exception e) {
                throw new DepositException("Connecting to Fedora Commons failed!",e);
            }
            try {
                String actionName = this.getName();

                if ("startTransaction".equals(actionName)) {
                    // Keep this at the transaction entry point: archive requests
                    // resume at startTransaction after a separate validation run.
                    if (Boolean.parseBoolean(getParameter("lockHierarchy", "false")))
                        lockHierarchy(context);
                    ScheduledExecutorService scheduler = null;
                    try {
                        URI startUri = URI.create(fedoraConfig.getString("localServer")+"/fcr:tx");
                        logger.debug("StartUri--"+startUri);
                        TransactionalFcrepoClient transClient = fedoraClient.startTransactionClient(startUri);
                        URI transLocation = transClient.getTransactionURI();
                        context.putInMemory("transLocation",transLocation);
                        logger.debug("Transaction Location from context memory: "+context.getFromMemory("transLocation"));
                        context.registerRollbackEvent(this,"TransLocation","putInMemory",transLocation.toString());

                        //keeping the transaction alive by threading
                        scheduler = Executors.newSingleThreadScheduledExecutor();
                        ScheduledFuture<?> thread = scheduler.scheduleAtFixedRate(
                                new FedoraTransactionThread(transLocation.toString(),fedoraClient),
                                0,            // initial delay
                                1,            // period
                                TimeUnit.MINUTES
                        );
                        context.putInMemory(KEEP_ALIVE_TASK, thread);
                        context.putInMemory(KEEP_ALIVE_EXECUTOR, scheduler);
                        context.registerCleanup(() -> stopKeepAlive(context));
                        logger.debug("Thread has been started succussfully! :"+thread);
                    }
                    catch (Exception e) {
                        if (scheduler != null)
                            scheduler.shutdownNow();
                        throw new DepositException("Start Transaction Error: ", e);
                    }
                }

                if ("commitTransaction".equals(actionName)) {
                    String contextUri = context.getFromMemory("transLocation").toString();
                    logger.debug("Commit-- ContextUri--->"+contextUri);
                    URI commitUri = URI.create(contextUri);
                    try {
                        commit(context, commitUri);
                    } finally {
                        stopKeepAlive(context);
                    }
                }
            } catch (Exception e) {
                    throw new DepositException("The actual deposit in Fedora failed!", e);
            }
            return true;
	}

        @Override
        public void rollback(Context context,List<XdmItem> events) {
            if (context.getCommitOutcome() != CommitOutcome.NOT_ATTEMPTED) return;
            for (ListIterator<XdmItem> iter = events.listIterator(events.size());iter.hasPrevious();) {
                XdmItem event = iter.previous();
                try {
                        String tpe = Saxon.xpath2string(event, "@type");
                        if(tpe.equals("TransLocation")){
                            String contextUri = context.getFromMemory("transLocation").toString();
                            logger.debug("rollback-- ContextUri--->"+contextUri);
                            URI rollbackUri = URI.create(contextUri);
                            try (FcrepoResponse response = new DeleteBuilder(rollbackUri, fedoraClient).perform()) {
                                logger.debug("Transaction rollback status: {}", response.getStatusCode());
                                switch (response.getStatusCode()) {
                                    case 404 -> logger.error("Rollback Transaction statuscode:"+response.getStatusCode()+"-> Not Found: if the transaction doesn't exist");
                                    case 410 -> logger.error("Rollback Transaction statuscode:"+response.getStatusCode()+"-> Gone: if the transaction has already been committed or rolled back");
                                    default -> {
                                        logger.debug("Successfully rolled the trasaction back!");
                                    }
                                }
                            }
                            catch (Exception e) {
                                throw new DepositException("Rollback Transaction Error: ", e);
                            } finally {
                                stopKeepAlive(context);
                            }
                        }
                    }
                    catch (Exception ex) {
                            stopKeepAlive(context);
                            logger.error("rollback action[" + this.getName() + "] event[" + event + "] failed!", ex);
                    }
            }
        }

        protected void lockHierarchy(Context context) throws DepositException {
            FedoraLockHierarchy locking = new FedoraLockHierarchy();
            locking.setParameters(params);
            locking.perform(context);
        }

        private void stopKeepAlive(Context context) {
            if (context.hasInMemory(KEEP_ALIVE_TASK)) {
                ScheduledFuture<?> task = (ScheduledFuture<?>) context.remove(KEEP_ALIVE_TASK);
                task.cancel(true);
            }
            if (context.hasInMemory(KEEP_ALIVE_EXECUTOR)) {
                ScheduledExecutorService scheduler = (ScheduledExecutorService) context.remove(KEEP_ALIVE_EXECUTOR);
                scheduler.shutdownNow();
            }
        }
}
