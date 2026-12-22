package nl.mpi.tla.flat.deposit.action;

import java.io.StringReader;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.util.*;
import java.util.concurrent.*;
import javax.xml.transform.stream.StreamSource;
import net.sf.saxon.s9api.XdmAtomicValue;
import net.sf.saxon.s9api.XdmNode;
import nl.mpi.tla.flat.deposit.Context;
import nl.mpi.tla.flat.deposit.DepositException;
import nl.mpi.tla.flat.deposit.sip.Collection;
import nl.mpi.tla.flat.deposit.sip.Resource;
import nl.mpi.tla.flat.deposit.sip.SIPInterface;
import nl.mpi.tla.flat.deposit.sip.cmdi.CMDCollection;
import nl.mpi.tla.util.Saxon;
import org.apache.commons.configuration.XMLConfiguration;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public class FedoraLockHierarchyTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();
    private XdmNode xml(String source) throws Exception {
        return Saxon.buildDocument(new StreamSource(new StringReader(source)));
    }
    private class Hierarchy extends FedoraLockHierarchy {
        volatile Map<String, List<String>> parents;
        Set<String> acquired;
        Set<String> withoutCmd = Set.of();
        Set<String> traversed = ConcurrentHashMap.newKeySet();
        int generation = 1;
        final CountDownLatch acquiring = new CountDownLatch(1);
        Hierarchy(Map<String, List<String>> parents) {
            this.parents = parents;
            fedoraConfig = new XMLConfiguration();
            fedoraConfig.addProperty("localBase", "http://fedora/rest");
            fedoraConfig.addProperty("localServer", "http://fedora/rest");
            setParameters(Map.of("lockDir", new XdmAtomicValue(temporary.getRoot() + "/locks")));
        }
        @Override public void connect(Context context) { }
        @Override public URI lookupPID(URI fid) { return URI.create("https://hdl.handle.net/123/" + fid + "-" + generation); }
        @Override public Date lookupAsOfDateTime(URI fid) { return new Date(1000L * generation); }
        @Override public XdmNode fcrepo(URI fid) throws DepositException {
            try {
                return xml("<rdf:RDF xmlns:rdf='http://www.w3.org/1999/02/22-rdf-syntax-ns#' "
                        + "xmlns:ldp='http://www.w3.org/ns/ldp#' "
                        + "xmlns:fedora='http://fedora.info/definitions/v4/repository#'>"
                        + "<rdf:Description rdf:about='http://fedora/rest/" + fid + "'>"
                        + "<fedora:lastModified>2026-10-28T00:00:0" + generation
                        + ".000Z</fedora:lastModified>"
                        + (withoutCmd.contains(fid.toString()) ? "" : "<ldp:contains rdf:resource='http://fedora/rest/" + fid + "/CMD'/>")
                        + "</rdf:Description></rdf:RDF>");
            } catch (Exception ex) { throw new DepositException(ex); }
        }
        @Override public XdmNode sparql(String query) throws DepositException {
            try {
                String fid = query.split("http://fedora/rest/")[1].split(">")[0];
                traversed.add(fid);
                StringBuilder results = new StringBuilder("<sparql xmlns='http://www.w3.org/2005/sparql-results#'><results>");
                for (String parent : parents.getOrDefault(fid, List.of()))
                    results.append("<result><binding name='fid'><uri>info:fedora/").append(parent)
                            .append("</uri></binding></result>");
                return xml(results.append("</results></sparql>").toString());
            } catch (Exception ex) { throw new DepositException(ex); }
        }
        @Override public XdmNode getXMLDataStream(URI fid, String stream) throws DepositException {
            try {
                return xml("<cmd:CMD xmlns:cmd='http://www.clarin.eu/cmd/' xmlns:lat='http://lat.mpi.nl/'>"
                        + "<cmd:Resources><cmd:ResourceProxyList><cmd:ResourceProxy id='old'>"
                        + "<cmd:ResourceType>Resource</cmd:ResourceType>"
                        + "<cmd:ResourceRef lat:flatURI='lat_omitted#OBJ'>https://hdl.handle.net/123/old</cmd:ResourceRef>"
                        + "</cmd:ResourceProxy></cmd:ResourceProxyList></cmd:Resources></cmd:CMD>");
            } catch (Exception ex) { throw new DepositException(ex); }
        }
        @Override protected void acquire(Context context, Set<String> keys) throws DepositException {
            acquired = new TreeSet<>(keys);
            acquiring.countDown();
            super.acquire(context, keys);
        }
    }
    private Context context(String fid, Collection direct, boolean update, Set<Resource> resources) throws Exception {
        Context context = new Context(null, xml("<flow/>"), Map.of(
                "dk-pidList", new XdmAtomicValue(temporary.getRoot() + "/pids.csv"),
                "activeFedoraNamespace", new XdmAtomicValue("lat"),
                "fedoraNamespace", new XdmAtomicValue("lat")));
        context.setSIP((SIPInterface) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{SIPInterface.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "hasFID" -> true;
                    case "getFID" -> URI.create(fid);
                    case "isUpdate" -> update;
                    case "setFIDasOfTimeDate" -> null;
                    case "hasCollections" -> true;
                    case "getCollections" -> {
                        Set<Collection> result = new LinkedHashSet<>(Set.of(direct));
                        if (args == null || (Boolean) args[0]) result.addAll(direct.getParentCollections(true));
                        yield result;
                    }
                    case "getResources" -> resources;
                    default -> throw new AssertionError(method.getName());
                }));
        return context;
    }
    private Collection collection(String fid) throws Exception {
        return new CMDCollection(URI.create("https://hdl.handle.net/123/" + fid), URI.create(fid), "lat", new XdmAtomicValue("lat"));
    }
    private ExecutorService executor() {
        return Executors.newCachedThreadPool(runnable -> { Thread thread = new Thread(runnable); thread.setDaemon(true); return thread; });
    }
    private Future<Boolean> run(ExecutorService executor, Hierarchy action, Context context) {
        return executor.submit(() -> { try { return action.perform(context); } finally { context.close(); } });
    }

    @Test public void locksFullAncestryAndResourcesIncludingOmittedFiles() throws Exception {
        Hierarchy action = new Hierarchy(Map.of("lat_child", List.of("lat_parent"), "lat_parent", List.of("lat_root")));
        Collection direct = collection("lat_child");
        Resource resource = new Resource() { @Override public void save(SIPInterface sip) { } };
        resource.setFID(URI.create("lat_retained#OBJ"));
        Context context = context("lat_bundle", direct, true, Set.of(resource));
        try {
            assertTrue(action.perform(context));
            assertEquals(Set.of("lat_bundle", "lat_child", "lat_parent", "lat_root", "lat_retained", "lat_omitted"), action.acquired);
            assertEquals("https://hdl.handle.net/123/lat_child-1", direct.getPID().toString());
        } finally { context.close(); }
    }

    @Test public void traversalAndLocksStopAtTheFirstParentWithoutCmdi() throws Exception {
        Hierarchy action = new Hierarchy(Map.of("lat_child", List.of("lat_top_collection"),
                "lat_top_collection", List.of("lat_repository"),
                "lat_repository", List.of("lat_overarching")));
        action.withoutCmd = Set.of("lat_repository");
        Context context = context("lat_bundle", collection("lat_child"), false, Set.of());
        try {
            assertTrue(action.perform(context));
            assertEquals(Set.of("lat_bundle", "lat_child", "lat_top_collection"), action.acquired);
            assertEquals(Set.of("lat_child", "lat_top_collection"), action.traversed);
        } finally { context.close(); }
    }

    @Test public void overlappingTreesWaitWhileIndependentTreesProceed() throws Exception {
        Hierarchy owner = new Hierarchy(Map.of("lat_a", List.of("lat_root"), "lat_root", List.of("lat_repository")));
        owner.withoutCmd = Set.of("lat_repository");
        Context first = context("lat_one", collection("lat_a"), false, Set.of());
        Hierarchy sibling = new Hierarchy(Map.of("lat_b", List.of("lat_root"), "lat_root", List.of("lat_repository")));
        sibling.withoutCmd = Set.of("lat_repository");
        Context second = context("lat_two", collection("lat_b"), false, Set.of());
        Hierarchy independent = new Hierarchy(Map.of("lat_c", List.of("lat_other_root"),
                "lat_other_root", List.of("lat_repository")));
        independent.withoutCmd = Set.of("lat_repository");
        Context third = context("lat_three", collection("lat_c"), false, Set.of());
        ExecutorService executor = executor();
        try {
            owner.perform(first);
            Future<Boolean> waiting = run(executor, sibling, second);
            assertTrue(sibling.acquiring.await(5, TimeUnit.SECONDS));
            try { waiting.get(250, TimeUnit.MILLISECONDS); fail("Shared ancestor was not locked"); }
            catch (TimeoutException expected) { }
            assertTrue(run(executor, independent, third).get(5, TimeUnit.SECONDS));
            assertFalse(owner.acquired.contains("lat_repository"));
            assertFalse(independent.acquired.contains("lat_repository"));
            sibling.generation = 2;
            first.close();
            assertTrue(waiting.get(5, TimeUnit.SECONDS));
            assertEquals("https://hdl.handle.net/123/lat_b-2", second.getSIP().getCollections(false).iterator().next().getPID().toString());
        } finally { first.close(); executor.shutdownNow(); }
    }

    @Test public void changedHierarchyFailsBeforeTransactionAndDiscardsCachedAncestors() throws Exception {
        Hierarchy owner = new Hierarchy(Map.of("lat_a", List.of("lat_root")));
        Context first = context("lat_one", collection("lat_a"), false, Set.of());
        Collection direct = collection("lat_b");
        Hierarchy sibling = new Hierarchy(Map.of("lat_b", List.of("lat_root")));
        Context second = context("lat_two", direct, false, Set.of());
        ExecutorService executor = executor();
        try {
            owner.perform(first);
            Future<Boolean> waiting = run(executor, sibling, second);
            assertTrue(sibling.acquiring.await(5, TimeUnit.SECONDS));
            sibling.parents = Map.of("lat_b", List.of("lat_new_root"));
            first.close();
            try { waiting.get(5, TimeUnit.SECONDS); fail("Expanded lock set was accepted"); }
            catch (ExecutionException expected) { assertTrue(expected.getCause().getMessage().contains("retry the ingest")); }
            assertFalse(second.hasInMemory("transLocation"));
            assertEquals(Set.of("lat_new_root"), direct.getParentCollections(true).stream()
                    .map(col -> { try { return col.getFID(true).toString(); } catch (Exception ex) { throw new RuntimeException(ex); } })
                    .collect(java.util.stream.Collectors.toSet()));
        } finally { first.close(); executor.shutdownNow(); }
    }

    @Test public void timestampConversionIsSafeAcrossIndependentIngests() throws Exception {
        ExecutorService executor = executor();
        try {
            List<Future<?>> readers = new ArrayList<>();
            for (int worker = 0; worker < 8; worker++) {
                final long offset = worker * 100000L;
                readers.add(executor.submit(() -> {
                    for (int item = 0; item < 1000; item++) {
                        Date expected = new Date(1793145600000L + offset + item);
                        try {
                            String formatted = nl.mpi.tla.flat.deposit.util.Global.asOfDateTime(expected);
                            assertEquals(expected, nl.mpi.tla.flat.deposit.util.Global.asOfDateTime(formatted));
                        } catch (java.text.ParseException ex) { throw new AssertionError(ex); }
                    }
                }));
            }
            for (Future<?> reader : readers) reader.get(5, TimeUnit.SECONDS);
        } finally { executor.shutdownNow(); }
    }

    @Test public void transactionAlreadyStartedIsRejected() throws Exception {
        Context context = context("lat_bundle", collection("lat_child"), false, Set.of());
        context.putInMemory("transLocation", URI.create("http://fedora/tx/1"));
        try {
            new Hierarchy(Map.of()).perform(context);
            fail("Locking after transaction start must fail");
        } catch (DepositException expected) { assertTrue(expected.getMessage().contains("before starting")); }
        finally { context.close(); }
    }

    @Test public void sharedAncestorsAreNotACycle() throws Exception {
        Map<String, List<String>> parents = Map.of("lat_child", List.of("lat_p", "lat_q"), "lat_p", List.of("lat_shared"),
                "lat_q", List.of("lat_shared"), "lat_shared", List.of("lat_top"));
        Hierarchy action = new Hierarchy(parents);
        Context context = context("lat_sip", collection("lat_child"), false, Set.of());
        try { assertTrue(action.perform(context)); } finally { context.close(); }
        assertTrue(action.acquired.contains("lat_top"));
    }

    @Test public void realCyclesAreRejected() throws Exception {
        Hierarchy action = new Hierarchy(Map.of("lat_child", List.of("lat_p"), "lat_p", List.of("lat_child")));
        Context context = context("lat_sip", collection("lat_child"), false, Set.of());
        try {
            DepositException ex = assertThrows(DepositException.class, () -> action.perform(context));
            assertTrue(ex.toString(), ex.toString().contains("cycle"));
        } finally { context.close(); }
    }
}
