package nl.mpi.tla.flat.deposit.action;

import ch.qos.logback.classic.LoggerContext;
import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.xml.transform.stream.StreamSource;
import net.sf.saxon.s9api.XdmAtomicValue;
import nl.mpi.tla.flat.deposit.Context;
import nl.mpi.tla.util.Saxon;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import static org.junit.Assert.*;

public class WorkspaceLogSetupTest {
    private static final Logger DEVEL = LoggerFactory.getLogger("nl.mpi.tla.flat.deposit.Example");
    private static final Logger USER = LoggerFactory.getLogger("nl.mpi.tla.flat.deposit.user");

    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    private Path work(int deposit) { return temporary.getRoot().toPath().resolve("deposit" + deposit); }

    private Context open(int deposit) throws Exception {
        Files.createDirectories(work(deposit));
        Context context = new Context(null, Saxon.buildDocument(new StreamSource(new StringReader("<flow/>"))),
                Map.of("dk-pidList", new XdmAtomicValue(work(deposit).resolve("pids.csv").toString()),
                       "dk-rollbackLog", new XdmAtomicValue(work(deposit).resolve("rollback.log").toString())));
        WorkspaceLogSetup setup = new WorkspaceLogSetup();
        setup.setParameters(Map.of("dir", new XdmAtomicValue(work(deposit).resolve("logs").toString())));
        assertTrue(setup.perform(context));
        return context;
    }

    private String log(int deposit, String name) throws Exception {
        return Files.readString(work(deposit).resolve("logs").resolve(name));
    }

    private static long appenders() {
        long count = 0;
        for (ch.qos.logback.classic.Logger logger : ((LoggerContext) LoggerFactory.getILoggerFactory()).getLoggerList())
            for (var all = logger.iteratorForAppenders(); all.hasNext(); all.next())
                count++;
        return count;
    }

    @Test
    public void simultaneousDepositsKeepTheirOwnCompleteLogs() throws Exception {
        final int deposits = 6, lines = 50;
        long before = appenders();
        CyclicBarrier barrier = new CyclicBarrier(deposits);
        ExecutorService executor = Executors.newFixedThreadPool(deposits);
        try {
            List<Future<?>> runs = new ArrayList<>();
            for (int d = 0; d < deposits; d++) {
                final int deposit = d;
                runs.add(executor.submit(() -> {
                    barrier.await(30, TimeUnit.SECONDS);
                    Context context = open(deposit);
                    try {
                        barrier.await(30, TimeUnit.SECONDS);
                        // Later deposits write more, so they outlive the others.
                        for (int line = 0; line < lines * (deposit + 1); line++) {
                            DEVEL.debug("devel-{}-{};", deposit, line);
                            USER.info("user-{}-{};", deposit, line);
                        }
                    } finally {
                        context.close();
                    }
                    return null;
                }));
            }
            for (Future<?> run : runs)
                run.get(60, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
        }
        for (int d = 0; d < deposits; d++) {
            String devel = log(d, "devel.log"), user = log(d, "user-log-events.xml");
            for (int line = 0; line < lines * (d + 1); line++) {
                assertTrue("devel " + d + " lacks line " + line, devel.contains("devel-" + d + "-" + line + ";"));
                assertTrue("devel " + d + " lacks user line " + line, devel.contains("user-" + d + "-" + line + ";"));
                assertTrue("user " + d + " lacks line " + line, user.contains("user-" + d + "-" + line + ";"));
            }
            for (int other = 0; other < deposits; other++) {
                if (other == d) continue;
                assertFalse("devel " + d + " has lines of " + other, devel.contains("devel-" + other + "-") || devel.contains("user-" + other + "-"));
                assertFalse("user " + d + " has lines of " + other, user.contains("user-" + other + "-"));
            }
            assertFalse(user.contains("devel-"));
        }
        assertEquals("every log is closed", before, appenders());
    }

    @Test
    public void linesOutsideADepositAndDebugUserLinesAreLeftOut() throws Exception {
        Context context = open(0);
        try {
            USER.debug("user-debug;");
            DEVEL.debug("inside;");
            String sip = MDC.get("sip");
            MDC.remove("sip");
            DEVEL.debug("outside;");
            USER.info("outside;");
            MDC.put("sip", sip);
        } finally {
            context.close();
        }
        assertTrue(log(0, "devel.log").contains("inside;"));
        assertFalse(log(0, "devel.log").contains("outside;"));
        assertFalse(log(0, "user-log-events.xml").contains("outside;"));
        assertFalse(log(0, "user-log-events.xml").contains("user-debug;"));
        assertNull(MDC.get("sip"));
    }
}
