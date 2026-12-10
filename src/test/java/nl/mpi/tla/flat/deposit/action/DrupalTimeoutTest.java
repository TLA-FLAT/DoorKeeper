package nl.mpi.tla.flat.deposit.action;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.http.HttpTimeoutException;
import java.nio.file.Files;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import net.sf.saxon.s9api.XdmAtomicValue;
import nl.mpi.tla.flat.deposit.DepositException;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public class DrupalTimeoutTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    private DrupalSync configured(String server, String settings) throws Exception {
        var path = temp.newFile().toPath();
        Files.writeString(path, "<config><server>" + server + "</server><userName>test</userName>"
                + "<userPass>test</userPass>" + settings + "</config>");
        DrupalSync sync = new DrupalSync();
        sync.setParameters(Map.of("drupalConfig", new XdmAtomicValue(path.toString())));
        sync.loadDrupalConfig();
        sync.authMode = "basic";
        return sync;
    }

    @Test public void timeoutConfiguration() throws Exception {
        assertEquals(Duration.ofSeconds(10), configured("http://localhost", "").http.connectTimeout().get());
        for (String name : new String[]{"connectTimeoutSeconds", "requestTimeoutSeconds"})
            assertThrows(DepositException.class, () -> configured("http://localhost", "<" + name + ">0</" + name + ">"));
    }

    @Test(timeout = 8000) public void deadlineIncludesStalledBody() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch sent = new CountDownLatch(1);
        server.createContext("/", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(200, 2);
                exchange.getResponseBody().write('{');
                exchange.getResponseBody().flush();
                sent.countDown();
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            DrupalSync sync = configured(base, "<requestTimeoutSeconds>1</requestTimeoutSeconds>"
                    + "<connectTimeoutSeconds>3</connectTimeoutSeconds>");
            assertEquals(Duration.ofSeconds(3), sync.http.connectTimeout().get());
            var error = assertThrows(DepositException.class, () -> sync.apiCall("GET", base, null));
            assertEquals(0, sent.getCount());
            assertTrue(error.getCause() instanceof HttpTimeoutException);
        } finally {
            release.countDown();
            server.stop(0);
        }
    }
}
