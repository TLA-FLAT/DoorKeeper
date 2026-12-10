package nl.mpi.tla.flat.deposit.action;

import com.sun.net.httpserver.HttpServer;
import java.io.StringReader;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;
import javax.xml.transform.stream.StreamSource;
import net.sf.saxon.s9api.XdmAtomicValue;
import net.sf.saxon.s9api.XdmValue;
import nl.mpi.tla.flat.deposit.Context;
import nl.mpi.tla.flat.deposit.Flow;
import nl.mpi.tla.util.Saxon;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public class LockingTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    private static Context context(Path root) throws Exception {
        return new Context(null, Saxon.buildDocument(new StreamSource(new StringReader("<flow/>"))),
                Map.of("dk-pidList", new XdmAtomicValue(root.resolve("pids.csv").toString()),
                       "dk-rollbackLog", new XdmAtomicValue(root.resolve("rollback.log").toString())));
    }
    private static Locking locking(Path root, String mode, String... keys) {
        Locking action = new Locking();
        action.setParameters(Map.of("mode", new XdmAtomicValue(mode),
                "lockDir", new XdmAtomicValue(root.resolve("locks").toString()),
                "what", XdmValue.makeSequence(java.util.Arrays.stream(keys).map(XdmAtomicValue::new).toList())));
        return action;
    }
    private Path root() { return temporary.getRoot().toPath(); }

    private static Future<Boolean> contender(ExecutorService executor, Context context, Locking action,
                                              CountDownLatch waiting) {
        return executor.submit(() -> {
            waiting.countDown();
            try { return action.perform(context); }
            finally { context.close(); }
        });
    }
    private static void assertWaiting(Future<?> contender, CountDownLatch waiting) throws Exception {
        assertTrue(waiting.await(5, TimeUnit.SECONDS));
        try {
            contender.get(250, TimeUnit.MILLISECONDS);
            fail("Contending ingest entered the protected section");
        } catch (TimeoutException expected) { }
    }
    private void assertReleased(String key) throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            assertTrue(contender(executor, context(root()), locking(root(), "lock", key),
                    new CountDownLatch(1)).get(5, TimeUnit.SECONDS));
        } finally { executor.shutdownNow(); }
    }

    @Test public void registryReclaimsKeysAfterUnlockAndClose() throws Exception {
        int initial = Locking.registeredLockCount();
        Context owner = context(root());
        try {
            for (int i = 0; i < 100; i++) {
                Locking action = new Locking();
                action.setParameters(Map.of("key", new XdmAtomicValue("unique-" + i)));
                action.perform(owner);
                action.perform(owner);
            }
            assertEquals(initial + 100, Locking.registeredLockCount());
            locking(root(), "unlock").perform(owner);
            assertEquals(initial, Locking.registeredLockCount());
            locking(root(), "lock", "again").perform(owner);
        } finally { owner.close(); }
        assertEquals(initial, Locking.registeredLockCount());
    }

    @Test public void contendingOwnersNeverSplitTheSameJvmLock() throws Exception {
        int initial = Locking.registeredLockCount();
        ExecutorService pool = Executors.newFixedThreadPool(6);
        var inside = new java.util.concurrent.atomic.AtomicInteger();
        var tasks = new java.util.ArrayList<Future<?>>();
        try {
            for (int i = 0; i < 6; i++) tasks.add(pool.submit(() -> {
                Context owner = context(root());
                Locking acquire = new Locking();
                acquire.setParameters(Map.of("key", new XdmAtomicValue("shared")));
                Locking release = locking(root(), "unlock");
                try {
                    for (int j = 0; j < 200; j++) {
                        acquire.perform(owner);
                        try {
                            assertEquals(1, inside.incrementAndGet());
                            Thread.yield();
                        } finally {
                            inside.decrementAndGet();
                            release.perform(owner);
                        }
                    }
                } finally { owner.close(); }
                return null;
            }));
            for (Future<?> task : tasks) task.get(15, TimeUnit.SECONDS);
        } finally { pool.shutdownNow(); }
        assertEquals(initial, Locking.registeredLockCount());
    }

    @Test public void duplicateKeysAndRepeatedAcquisitionsReleaseCompletely() throws Exception {
        Context owner = context(root());
        try {
            locking(root(), "lock", "a", "a").perform(owner);
            locking(root(), "lock", "a", "b").perform(owner);
        } finally { owner.close(); }
        owner.close();
        assertReleased("a");
        assertReleased("b");
    }

    @Test public void explicitUnlockThenReacquireUsesTheRegisteredCleanup() throws Exception {
        Context owner = context(root());
        try {
            locking(root(), "lock", "a").perform(owner);
            locking(root(), "unlock").perform(owner);
            locking(root(), "lock", "b").perform(owner);
        } finally { owner.close(); }
        assertReleased("a");
        assertReleased("b");
    }

    @Test public void parentCollectionSelectorDoesNotIncludeAncestors() throws Exception {
        java.util.concurrent.atomic.AtomicBoolean recursive = new java.util.concurrent.atomic.AtomicBoolean(true);
        Context owner = context(root());
        owner.setSIP((nl.mpi.tla.flat.deposit.sip.SIPInterface) java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{nl.mpi.tla.flat.deposit.sip.SIPInterface.class},
                (proxy, method, args) -> {
                    assertEquals("getCollections", method.getName());
                    recursive.set((Boolean) args[0]);
                    return java.util.Set.of();
                }));
        try {
            locking(root(), "lock", "parent collections").perform(owner);
            assertFalse(recursive.get());
            locking(root(), "lock", "all collections").perform(owner);
            assertTrue(recursive.get());
        } finally { owner.close(); }
    }

    @Test public void separateJvmWaitsOnTheSharedFileUntilCleanup() throws Exception {
        Context owner = context(root());
        Process child = null;
        Path ready = root().resolve("ready");
        Path acquired = root().resolve("acquired");
        try {
            locking(root(), "lock", "archive").perform(owner);
            child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-cp", System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                    LockingTest.class.getName(), root().toString()).redirectErrorStream(true)
                    .redirectOutput(root().resolve("child.log").toFile()).start();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!Files.exists(ready) && child.isAlive() && System.nanoTime() < deadline)
                Thread.sleep(10);
            assertTrue("Child did not reach acquisition: " + Files.readString(root().resolve("child.log")), Files.exists(ready));
            assertFalse(child.waitFor(250, TimeUnit.MILLISECONDS));
            assertFalse(Files.exists(acquired));
            owner.close();
            assertTrue(child.waitFor(5, TimeUnit.SECONDS));
            assertEquals(Files.readString(root().resolve("child.log")), 0, child.exitValue());
            assertTrue(Files.exists(acquired));
            assertReleased("archive");
        } finally {
            owner.close();
            if (child != null) child.destroyForcibly();
        }
    }
    public static void main(String[] args) throws Exception {
        Path root = Path.of(args[0]);
        Context child = context(root);
        try {
            Files.writeString(root.resolve("ready"), "ready");
            locking(root, "lock", "archive").perform(child);
            Files.writeString(root.resolve("acquired"), "acquired");
        } finally { child.close(); }
    }

    @Test public void failedFlowStillReleasesTheInitLock() throws Exception {
        String lock = "<action class='" + Locking.class.getName() + "'>"
                + "<parameter name='what' value='archive'/><parameter name='lockDir' value='"
                + root().resolve("locks") + "'/></action>";
        String flow = "<flow><init>" + lock + "</init><main><action class='"
                + Fail.class.getName() + "'/></main><rollback/><final><action class='"
                + Fail.class.getName() + "'/></final></flow>";
        Flow failing = new Flow(new StreamSource(new StringReader(flow)),
                Map.of("dk-pidList", new XdmAtomicValue(root().resolve("pids.csv").toString()),
                       "dk-rollbackLog", new XdmAtomicValue(root().resolve("rollback.log").toString())));
        try { failing.run(); } catch (Exception expected) { }
        assertReleased("archive");
    }
    public static class Fail extends AbstractAction {
        @Override public boolean perform(Context context) throws nl.mpi.tla.flat.deposit.DepositException {
            throw new nl.mpi.tla.flat.deposit.DepositException("Intentional failure");
        }
    }

    @Test public void actualTransactionCommitKeepsLockThroughPostCommitWork() throws Exception {
        transaction(false);
    }
    @Test public void actualTransactionRollbackKeepsLockUntilCleanup() throws Exception {
        transaction(true);
    }
    private void transaction(boolean rollback) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/rest";
        java.util.concurrent.atomic.AtomicInteger commits = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger rollbacks = new java.util.concurrent.atomic.AtomicInteger();
        server.createContext("/rest/fcr:tx", exchange -> {
            boolean start = exchange.getRequestURI().getPath().equals("/rest/fcr:tx");
            if (start) exchange.getResponseHeaders().add("Location", base + "/fcr:tx/1");
            if (exchange.getRequestMethod().equals("PUT")) commits.incrementAndGet();
            if (exchange.getRequestMethod().equals("DELETE")) rollbacks.incrementAndGet();
            exchange.sendResponseHeaders(start ? 201 : 204, -1);
            exchange.close();
        });
        server.start();
        Path config = root().resolve("fedora.xml");
        Files.writeString(config, "<config><localServer>" + base + "</localServer></config>");
        Context owner = context(root());
        Context next = context(root());
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            FedoraTransaction start = transactionAction(config, "startTransaction");
            start.setParameters(Map.of("fedoraConfig", new XdmAtomicValue(config.toString()),
                    "lockHierarchy", new XdmAtomicValue("true")));
            assertTrue(start.perform(owner));
            CountDownLatch waiting = new CountDownLatch(1);
            Future<Boolean> contender = contender(executor, next, locking(root(), "lock", "archive"), waiting);
            assertWaiting(contender, waiting);
            if (rollback) {
                start.rollback(owner, List.of(Saxon.buildDocument(new StreamSource(new StringReader(
                        "<event type='TransLocation'/>"))).children().iterator().next()));
                assertEquals(1, rollbacks.get());
                assertFalse(owner.isCommitted());
            } else {
                assertTrue(transactionAction(config, "commitTransaction").perform(owner));
                assertEquals(1, commits.get());
                assertTrue(owner.isCommitted());
            }
            // Both post-commit processing and rollback finish before release.
            assertWaiting(contender, waiting);
            owner.close();
            assertTrue(contender.get(5, TimeUnit.SECONDS));
        } finally {
            owner.close();
            executor.shutdownNow();
            server.stop(0);
        }
    }
    private FedoraTransaction transactionAction(Path config, String name) {
        FedoraTransaction action = new FedoraTransaction() {
            @Override protected void lockHierarchy(Context context) throws nl.mpi.tla.flat.deposit.DepositException {
                assertFalse("Lock before opening the transaction", context.hasInMemory("transLocation"));
                locking(root(), "lock", "archive").perform(context);
            }
        };
        action.setName(name);
        action.setParameters(Map.of("fedoraConfig", new XdmAtomicValue(config.toString())));
        return action;
    }
}
