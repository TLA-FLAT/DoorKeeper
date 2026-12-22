package nl.mpi.tla.flat.deposit.action;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.StringReader;
import java.net.URI;
import java.util.List;
import javax.xml.transform.stream.StreamSource;
import net.sf.saxon.s9api.XdmNode;
import nl.mpi.tla.flat.deposit.DepositException;
import nl.mpi.tla.util.Saxon;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import org.junit.Test;

public class DrupalSyncTest {

    private static class TestableDrupalSync extends DrupalSync {
        boolean collection(XdmNode cmd) throws Exception {
            collectionProfiles.add("clarin.eu:cr1:p_collection");
            return isCollectionProfile(cmdiProfile(cmd));
        }
    }

    private static class CachingDrupalSync extends DrupalSync {
        int lookups;

        CachingDrupalSync(String server) {
            this.server = server;
        }

        TermRef lookup(String vocabulary, String name) throws DepositException {
            return termId(vocabulary, name);
        }

        @Override
        protected JsonNode jsonapiOne(String resource, String query, String resourceType, String fields) {
            lookups++;
            if (query.contains("missing"))
                return null;
            if (query.contains("malformed"))
                return MAPPER.createObjectNode();
            return MAPPER.createObjectNode()
                    .put("id", "term-uuid")
                    .set("attributes", MAPPER.createObjectNode().put("drupal_internal__tid", "42"));
        }
    }

    private static XdmNode cmd(String profile) throws Exception {
        String xml = "<cmd:CMD xmlns:cmd='http://www.clarin.eu/cmd/'>"
                + "<cmd:Header><cmd:MdProfile>" + profile + "</cmd:MdProfile>"
                + "</cmd:Header><cmd:Components><cmd:MPI_Collection><cmd:Title>Title"
                + "</cmd:Title></cmd:MPI_Collection></cmd:Components></cmd:CMD>";
        return Saxon.buildDocument(new StreamSource(new StringReader(xml)));
    }

    @Test
    public void collectionProfileUsesCollectionModelClassification() throws Exception {
        TestableDrupalSync sync = new TestableDrupalSync();
        assertTrue(sync.collection(cmd("clarin.eu:cr1:p_collection")));
        assertFalse(sync.collection(cmd("clarin.eu:cr1:p_bundle")));
    }

    @Test
    public void sparseFieldsPreserveExistingQueryAndLimitResponseFields() {
        assertEquals(
                "http://drupal/jsonapi/node/islandora_object?filter[field_fid]=lat_1"
                + "&fields[node--islandora_object]=drupal_internal__nid",
                DrupalSync.sparseFields(
                        "http://drupal/jsonapi/node/islandora_object?filter[field_fid]=lat_1",
                        "node--islandora_object", "drupal_internal__nid"));
    }

    @Test
    public void batchNodeUsesCleanFidAndOrderedParentFids() {
        TestableDrupalSync sync = new TestableDrupalSync();
        JsonNode node = sync.batchNode(null,
                URI.create("https://hdl.handle.net/123/child"),
                URI.create("http://fcrepo:8080/fcrepo/rest/child#OBJ"),
                "Image", List.of("parent-a", "parent-b"), "picture.png");
        assertEquals("http://fcrepo:8080/fcrepo/rest/child", node.path("fid").asText());
        assertEquals("picture.png", node.path("title").asText());
        assertEquals("Image", node.path("model").asText());
        assertEquals("parent-a", node.path("parents").get(0).asText());
        assertEquals("parent-b", node.path("parents").get(1).asText());
    }

    @Test
    public void taxonomyTermsAreCachedAcrossIngestInstancesButNotServers() throws Exception {
        CachingDrupalSync first = new CachingDrupalSync("http://drupal-cache-test-a");
        CachingDrupalSync second = new CachingDrupalSync("http://drupal-cache-test-a");
        CachingDrupalSync otherServer = new CachingDrupalSync("http://drupal-cache-test-b");

        assertEquals("42", first.lookup("islandora_models", "cache-test-model").tid());
        assertEquals("term-uuid", second.lookup("islandora_models", "cache-test-model").uuid());
        assertEquals("42", otherServer.lookup("islandora_models", "cache-test-model").tid());
        assertEquals(1, first.lookups);
        assertEquals(0, second.lookups);
        assertEquals(1, otherServer.lookups);
    }

    @Test
    public void missingTaxonomyTermsAreNotCached() {
        CachingDrupalSync sync = new CachingDrupalSync("http://drupal-cache-test-missing");

        assertThrows(DepositException.class, () -> sync.lookup("islandora_models", "missing"));
        assertThrows(DepositException.class, () -> sync.lookup("islandora_models", "missing"));
        assertEquals(2, sync.lookups);
    }

    @Test
    public void malformedTaxonomyTermsAreNotCached() {
        CachingDrupalSync sync = new CachingDrupalSync("http://drupal-cache-test-malformed");

        assertThrows(DepositException.class, () -> sync.lookup("islandora_models", "malformed"));
        assertThrows(DepositException.class, () -> sync.lookup("islandora_models", "malformed"));
        assertEquals(2, sync.lookups);
    }
    @Test
    public void detachmentBatchCarriesStableFidsAndRejectsAnOldEndpoint() throws Exception {
        nl.mpi.tla.flat.deposit.Context context = new nl.mpi.tla.flat.deposit.Context(null,
                Saxon.buildDocument(new StreamSource(new StringReader("<flow/>"))),
                java.util.Map.of("dk-pidList", new net.sf.saxon.s9api.XdmAtomicValue("/nonexistent-test-pids.csv")));
        context.putInMemory(FedoraDetachResources.MEMORY_KEY, List.of("lat_removed"));
        context.putInMemory(FedoraDetachResources.ACCESS_MEMORY_KEY, DrupalSync.MAPPER.readTree(
                "{\"lat_removed\":{\"mode\":\"restrict\",\"memento_timestamp\":\"20261005000000\",\"read_policy\":{\"all\":{\"roles\":[\"none\"]}}}}"));
        TestableDrupalSync sync = new TestableDrupalSync();
        com.fasterxml.jackson.databind.node.ObjectNode batch = DrupalSync.MAPPER.createObjectNode();
        assertEquals(1, sync.addDetachedResources(context, "lat_bundle", batch));
        assertEquals("lat_removed", batch.path("detached_resources").get(0).path("fid").asText());
        assertEquals("lat_bundle", batch.path("detached_resources").get(0).path("parent_fid").asText());
        assertEquals("restrict", batch.path("detached_resources").get(0).path("mode").asText());
        assertEquals("20261005000000", batch.path("detached_resources").get(0).path("memento_timestamp").asText());
        assertTrue(batch.path("detached_resources").get(0).path("read_policy").path("all").isObject());
        assertThrows(DepositException.class, () -> DrupalSync.validateDetachmentResponse(DrupalSync.MAPPER.createObjectNode(), 1));
        assertThrows(DepositException.class, () -> DrupalSync.validateDetachmentResponse(DrupalSync.MAPPER.createObjectNode().put("detached", 0), 1));
        DrupalSync.validateDetachmentResponse(DrupalSync.MAPPER.createObjectNode().put("detached", 1), 1);
        DrupalSync.validateDetachmentResponse(DrupalSync.MAPPER.createObjectNode(), 0);
    }

    @Test
    public void parentWithoutHandleCanBeSynced() throws Exception {
        DrupalSync sync = new DrupalSync() {
            @Override protected TermRef termId(String vocabulary, String name) { return new TermRef("1", "term"); }
            @Override protected JsonNode jsonapiOne(String resource, String query, String type, String fields) {
                return MAPPER.createObjectNode().put("id", "node").set("attributes",
                        MAPPER.createObjectNode().put("drupal_internal__nid", "5"));
            }
            @Override protected JsonNode apiCall(String method, String url, com.fasterxml.jackson.databind.node.ObjectNode body) {
                return MAPPER.createObjectNode();
            }
        };
        assertEquals("5", sync.upsertNode(null, null, URI.create("lat_parent"), "Collection", List.of(), "Title").nid());
    }

    @Test
    public void accessPolicyIsNeverSkippedSilently() throws Exception {
        java.io.File policy = java.io.File.createTempFile("access-policy", ".json");
        try {
            DrupalPolicySync sync = new DrupalPolicySync();
            sync.setParameters(java.util.Map.of("policy", new net.sf.saxon.s9api.XdmAtomicValue(policy.toString())));
            DepositException ex = assertThrows(DepositException.class, () -> sync.perform(null));
            assertTrue(ex.getMessage(), ex.getMessage().contains("batchSync"));
        } finally {
            policy.delete();
        }
    }

    @Test
    public void mailReportsRejectionsAsFailures() {
        assertEquals("SUCCESS", Mail.outcome(true, false));
        assertEquals("FAILED", Mail.outcome(false, false));
        assertEquals("FAILED", Mail.outcome(null, false));
        assertEquals("FAILED", Mail.outcome(true, true));
    }
}
