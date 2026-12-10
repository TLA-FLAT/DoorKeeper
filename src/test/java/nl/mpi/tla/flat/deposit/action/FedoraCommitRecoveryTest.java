package nl.mpi.tla.flat.deposit.action;

import com.sun.net.httpserver.HttpServer;
import java.io.StringReader;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import javax.xml.transform.stream.StreamSource;
import net.sf.saxon.s9api.XdmAtomicValue;
import net.sf.saxon.s9api.XdmItem;
import nl.mpi.tla.flat.deposit.Context;
import nl.mpi.tla.flat.deposit.Context.CommitOutcome;
import nl.mpi.tla.flat.deposit.Flow;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public class FedoraCommitRecoveryTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    public static class FastCommit extends FedoraTransaction {
        @Override void waitBeforePoll(int seconds) { }
    }

    public static class TimeoutCommit extends FastCommit {
        @Override int commitTimeoutMillis() { return 100; }
    }

    public static class Probe extends AbstractAction {
        @Override public boolean perform(Context context) {
            context.putInMemory("continued", true);
            return true;
        }
        @Override public void rollback(Context context, List<XdmItem> events) {
            context.putInMemory("undone", true);
        }
    }

    private void check(CommitOutcome expected, String methods, String... replies) throws Exception {
        check(FastCommit.class, expected, methods, replies);
    }

    private void check(Class<? extends FastCommit> action, CommitOutcome expected, String methods,
                       String... replies) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/rest";
        List<String> calls = new CopyOnWriteArrayList<>();
        server.createContext("/rest/fcr:tx/1", exchange -> {
            try (exchange) {
                calls.add(exchange.getRequestMethod());
                if (calls.size() == 1) {
                    if (action == TimeoutCommit.class) {
                        try { Thread.sleep(300); }
                        catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
                        exchange.sendResponseHeaders(204, -1);
                    }
                    return; // otherwise drop the commit response
                }
                String reply = replies[Math.min(calls.size() - 2, replies.length - 1)];
                if (reply.matches("[0-9]{3}")) {
                    exchange.sendResponseHeaders(Integer.parseInt(reply), -1);
                } else {
                    byte[] body = ("Transaction with transactionId: 1 " + reply).getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(410, body.length);
                    exchange.getResponseBody().write(body);
                }
            }
        });
        server.start();
        try {
            Path root = temp.newFolder().toPath();
            Path config = root.resolve("fedora.xml");
            Files.writeString(config, "<config><localServer>" + base + "</localServer></config>");
            String xml = "<flow><main><action name='commitTransaction' class='" + action.getName()
                    + "'><parameter name='fedoraConfig' value='" + config + "'/></action>"
                    + "<action name='probe' class='" + Probe.class.getName() + "'/></main><rollback/></flow>";
            Flow flow = new Flow(new StreamSource(new StringReader(xml)), Map.of(
                    "dk-pidList", new XdmAtomicValue(root.resolve("pids.csv").toString()),
                    "dk-rollbackLog", new XdmAtomicValue(root.resolve("rollback.log").toString())));
            Context context = flow.getContext();
            context.putInMemory("transLocation", base + "/fcr:tx/1");
            boolean success = flow.run();
            assertEquals(methods, String.join(" ", calls));
            assertEquals(expected, context.getCommitOutcome());
            assertEquals(expected == CommitOutcome.COMMITTED, success);
            assertEquals(success, context.hasInMemory("continued"));
            assertEquals(expected == CommitOutcome.ROLLED_BACK, context.hasInMemory("undone"));
        } finally {
            server.stop(0);
        }
    }

    @Test public void socketTimeoutChecksStatusWithoutResendingCommit() throws Exception {
        check(TimeoutCommit.class, CommitOutcome.COMMITTED, "PUT GET", "has already been committed.");
    }

    @Test public void lateCommitContinuesWorkflow() throws Exception {
        check(CommitOutcome.COMMITTED, "PUT GET GET GET", "503", "204", "has already been committed.");
    }

    @Test public void confirmedRollbackAllowsCompensation() throws Exception {
        check(CommitOutcome.ROLLED_BACK, "PUT GET", "has already been rolled back.");
    }

    @Test public void unresolvedPreservesFiles() throws Exception {
        for (String reply : List.of("404", "expired at noon!", "unknown"))
            check(CommitOutcome.UNKNOWN, "PUT GET", reply);
        check(CommitOutcome.UNKNOWN, "PUT GET GET GET GET GET", "204", "503");
    }

    @Test public void onlyCancelIfStillOpenAndCheckDeleteResult() throws Exception {
        String calls = "PUT GET GET GET GET GET DELETE";
        check(CommitOutcome.ROLLED_BACK, calls, "204");
        check(CommitOutcome.UNKNOWN, calls, "204", "204", "204", "204", "204", "500");
        check(CommitOutcome.COMMITTED, calls, "204", "204", "204", "204", "204", "has already been committed.");
    }
}
