package nl.mpi.tla.flat.deposit.action;

import java.io.StringReader;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.xml.transform.stream.StreamSource;
import net.sf.saxon.s9api.XdmAtomicValue;
import net.sf.saxon.s9api.XdmNode;
import nl.mpi.tla.flat.deposit.Context;
import nl.mpi.tla.flat.deposit.DepositException;
import nl.mpi.tla.flat.deposit.sip.Resource;
import nl.mpi.tla.flat.deposit.sip.SIPInterface;
import nl.mpi.tla.util.Saxon;
import org.apache.commons.configuration.XMLConfiguration;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public class FedoraDetachResourcesTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();
    private static XdmNode xml(String value) throws Exception {
        return Saxon.buildDocument(new StreamSource(new StringReader(value)));
    }
    private static String cmd(String old) {
        return "<cmd:CMD xmlns:cmd='http://www.clarin.eu/cmd/' xmlns:lat='http://lat.mpi.nl/'>"
                + "<cmd:Resources><cmd:ResourceProxyList>"
                + "<cmd:ResourceProxy id='d10001'><cmd:ResourceType>Resource</cmd:ResourceType>"
                + "<cmd:ResourceRef lat:flatURI='" + old + "#OBJ'>https://hdl.handle.net/123/old</cmd:ResourceRef></cmd:ResourceProxy>"
                + "<cmd:ResourceProxy id='d10002'><cmd:ResourceType>Resource</cmd:ResourceType>"
                + "<cmd:ResourceRef lat:flatURI='lat_retained#OBJ@2026-10-05T00:00:00Z'>retained</cmd:ResourceRef></cmd:ResourceProxy>"
                + "<cmd:ResourceProxy id='landing'><cmd:ResourceType>LandingPage</cmd:ResourceType>"
                + "<cmd:ResourceRef>https://example.com/bundle</cmd:ResourceRef></cmd:ResourceProxy>"
                + "</cmd:ResourceProxyList></cmd:Resources></cmd:CMD>";
    }
    private static class Detacher extends FedoraDetachResources {
        XdmNode previous;
        boolean update = true;
        int previousReads;
        List<String> patches = new ArrayList<>();
        Detacher() throws Exception {
            fedoraConfig = new XMLConfiguration();
            fedoraConfig.addProperty("localBase", "http://fcrepo/rest");
            fedoraConfig.addProperty("localServer", "http://fcrepo/rest");
            previous = xml(cmd("lat_removed"));
        }
        @Override public void connect(Context context) { }
        @Override protected URI transURI(Context context) { return URI.create("http://fcrepo/tx"); }
        @Override public XdmNode getXMLDataStream(URI fid, String stream) {
            previousReads++;
            return previous;
        }
        @Override protected XdmNode fcrepo(Context context, URI fid) throws DepositException {
            try { return xml("<rdf:RDF xmlns:rdf='http://www.w3.org/1999/02/22-rdf-syntax-ns#' "
                    + "xmlns:r='info:fedora/fedora-system:def/relations-external#'>"
                    + "<rdf:Description><r:isConstituentOf rdf:resource='info:fedora/lat_bundle'/>"
                    + "<r:isConstituentOf rdf:resource='info:fedora/lat_other_bundle'/></rdf:Description></rdf:RDF>");
            } catch (Exception e) { throw new DepositException(e); }
        }
        @Override protected void patchRdf(Context context, String fid, String patch) { patches.add(fid + " " + patch); }
    }
    private Context context(boolean update, Set<Resource> resources) throws Exception {
        SIPInterface sip = (SIPInterface) Proxy.newProxyInstance(SIPInterface.class.getClassLoader(),
                new Class<?>[]{SIPInterface.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "isUpdate" -> update;
                    case "getFID" -> URI.create("lat_bundle");
                    case "getResources" -> resources;
                    default -> throw new AssertionError("Unexpected SIP method " + method.getName());
                });
        Context context = new Context(null, xml("<flow/>"),
                Map.of("dk-pidList", new XdmAtomicValue("/nonexistent-test-pids.csv")));
        context.setSIP(sip);
        return context;
    }
    private Resource resource(String fid) throws Exception {
        String identity = fid == null ? "new-file" : fid.replaceFirst("[#@].*$", "");
        Resource resource = new Resource() {
            { this.uri = URI.create("file:/" + identity); }
            @Override public void save(SIPInterface sip) { }
        };
        if (fid != null) resource.setFID(URI.create(fid));
        return resource;
    }
    private Path configure(Detacher action, String name, String mode) throws Exception {
        Path plan = temporary.getRoot().toPath().resolve(name + ".json");
        Path access = temporary.getRoot().toPath().resolve(name + "-access.json");
        String policy = mode.equals("restrict") ? ",\"read_policy\":{\"all\":{\"roles\":[\"none\"]}}" : "";
        Files.writeString(access, "{\"parent_fid\":\"lat_bundle\",\"resources\":{\"lat_removed\":{\"mode\":\""
                + mode + "\",\"memento_timestamp\":\"20261005000000\"" + policy + "}}}");
        action.setParameters(Map.of("plan", new XdmAtomicValue(plan.toString()), "access", new XdmAtomicValue(access.toString())));
        return plan;
    }
    @Test public void omittedFidIsDetachedEvenWhenProxyIdIsReusedByNewFile() throws Exception {
        Detacher action = new Detacher();
        Path plan = configure(action, "plan", "keep");
        Context context = context(true, Set.of(resource("lat_retained#OBJ"), resource(null)));
        assertTrue(action.perform(context));
        assertEquals(List.of("lat_removed"), context.getFromMemory(FedoraDetachResources.MEMORY_KEY));
        assertEquals(1, action.patches.size());
        assertTrue(action.patches.get(0).contains("<info:fedora/lat_bundle>"));
        assertFalse(action.patches.get(0).contains("lat_other_bundle"));
        assertFalse(action.patches.get(0).contains("lat_retained"));
        assertTrue(Files.isRegularFile(plan));
        // The committed CMDI no longer lists the old file. A retry must retain
        // the original removal intent for the post-commit Drupal sync.
        action.previous = xml(cmd("lat_new"));
        assertTrue(action.perform(context(true, Set.of(resource("lat_retained"), resource("lat_new")))));
        assertEquals(1, action.previousReads);
        assertEquals(2, action.patches.size());
    }
    @Test public void unchangedUpdateWritesNoPatches() throws Exception {
        Detacher action = new Detacher();
        configure(action, "noop", "keep");
        assertTrue(action.perform(context(true, Set.of(resource("lat_retained"), resource("lat_removed")))));
        assertTrue(action.patches.isEmpty());
    }
    @Test public void newBundleDoesNotReadOrDetachAnything() throws Exception {
        Detacher action = new Detacher();
        assertTrue(action.perform(context(false, Set.of())));
        assertEquals(0, action.previousReads);
        assertTrue(action.patches.isEmpty());
    }
    @Test public void planRejectsWrongBundleAndRetainedResource() throws Exception {
        Detacher action = new Detacher();
        Path plan = temporary.getRoot().toPath().resolve("invalid.json");
        Files.writeString(plan, "{\"parent_fid\":\"other\",\"fids\":[\"lat_removed\"]}");
        assertThrows(DepositException.class, () -> action.readPlan(plan, "lat_bundle", Set.of()));
        Files.writeString(plan, "{\"parent_fid\":\"lat_bundle\",\"fids\":[\"lat_retained\"]}");
        assertThrows(DepositException.class, () -> action.readPlan(plan, "lat_bundle", Set.of("lat_retained")));
    }
    @Test public void existingDetachmentIsANoOpAndUrlMembershipMatches() throws Exception {
        Detacher action = new Detacher();
        assertNull(action.detachPatch(xml("<rdf:RDF xmlns:rdf='http://www.w3.org/1999/02/22-rdf-syntax-ns#'/>"), "lat_bundle"));
        String rdf = "<rdf:RDF xmlns:rdf='http://www.w3.org/1999/02/22-rdf-syntax-ns#' "
                + "xmlns:r='info:fedora/fedora-system:def/relations-external#'><rdf:Description>"
                + "<r:isConstituentOf rdf:resource='http://fcrepo/rest/lat_bundle'/></rdf:Description></rdf:RDF>";
        assertTrue(action.detachPatch(xml(rdf), "lat_bundle").contains("<http://fcrepo/rest/lat_bundle>"));
    }
    @Test public void restrictedChoiceIsCarriedToDrupalWithoutDeletingTheObject() throws Exception {
        Detacher action = new Detacher();
        configure(action, "restrict", "restrict");
        Context context = context(true, Set.of(resource("lat_retained")));
        assertTrue(action.perform(context));
        com.fasterxml.jackson.databind.JsonNode choices = (com.fasterxml.jackson.databind.JsonNode)
                context.getFromMemory(FedoraDetachResources.ACCESS_MEMORY_KEY);
        assertEquals("restrict", choices.path("lat_removed").path("mode").asText());
        assertTrue(choices.path("lat_removed").path("read_policy").path("all").isObject());
        assertEquals(1, action.patches.size());
    }
    @Test public void missingOrChangedAccessChoiceFailsBeforeFedoraWrites() throws Exception {
        Detacher action = new Detacher();
        action.setParameters(Map.of("plan", new XdmAtomicValue(temporary.getRoot() + "/missing.json"),
                "access", new XdmAtomicValue(temporary.getRoot() + "/missing-access.json")));
        assertThrows(DepositException.class, () -> action.perform(context(true, Set.of(resource("lat_retained")))));
        assertTrue(action.patches.isEmpty());
        configure(action, "changed", "keep");
        assertTrue(action.perform(context(true, Set.of(resource("lat_retained")))));
        configure(action, "changed", "restrict");
        assertThrows(DepositException.class, () -> action.perform(context(true, Set.of(resource("lat_retained")))));
        assertEquals(1, action.patches.size());
    }

}
