package nl.mpi.tla.flat.deposit.action;

import java.io.StringReader;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import javax.xml.transform.stream.StreamSource;
import net.sf.saxon.s9api.XdmAtomicValue;
import nl.mpi.tla.flat.deposit.Context;
import nl.mpi.tla.flat.deposit.sip.Resource;
import nl.mpi.tla.flat.deposit.sip.cmdi.CMD;
import nl.mpi.tla.util.Saxon;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public class ResourceMappingCheckpointTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();
    private static final URI FID = URI.create("lat_12345_1ea7b488_7d1b_40d1_b7e3_8d83fb2211cf");
    private static final String PID = "https://hdl.handle.net/12345/1ea7b488-7d1b-40d1-b7e3-8d83fb2211cf";
    private CMD sip(String status) throws Exception {
        Path record = temporary.getRoot().toPath().resolve("record.cmdi");
        Files.writeString(record, "<cmd:CMD xmlns:cmd='http://www.clarin.eu/cmd/' xmlns:lat='http://lat.mpi.nl/'>"
                + "<cmd:Header><cmd:MdSelfLink>https://hdl.handle.net/12345/bundle</cmd:MdSelfLink>"
                + "<cmd:MdProfile>test</cmd:MdProfile></cmd:Header><cmd:Resources><cmd:ResourceProxyList>"
                + "<cmd:ResourceProxy id='d10002'><cmd:ResourceType mimetype='image/png'>Resource</cmd:ResourceType>"
                + "<cmd:ResourceRef lat:flatURI='" + FID + "' lat:status='" + status + "'>" + PID
                + "</cmd:ResourceRef></cmd:ResourceProxy></cmd:ResourceProxyList></cmd:Resources>"
                + "<cmd:Components><cmd:Bundle><cmd:Name>Bundle</cmd:Name></cmd:Bundle></cmd:Components></cmd:CMD>");
        CMD sip = reload(record);
        sip.update();
        sip.save(); // The init flow checkpoints before ResourceMapping.
        assertFalse(sip.isDirty());
        return sip;
    }
    private CMD reload(Path record) throws Exception {
        return new CMD(record.toFile(), "lat", new XdmAtomicValue("lat"));
    }
    private Resource first(CMD sip) { return sip.getResources().iterator().next(); }
    private Context context(CMD sip) throws Exception {
        Context context = new Context(null, Saxon.buildDocument(new StreamSource(new StringReader("<flow/>"))),
                Map.of("dk-pidList", new XdmAtomicValue(temporary.getRoot() + "/pids.csv")));
        context.setSIP(sip);
        return context;
    }
    private ResourceMapping mapping() {
        ResourceMapping mapping = new ResourceMapping() {
            @Override public void connect(Context context) { }
            @Override public URI lookupFID(URI pid) {
                assertEquals(PID, pid.toString());
                return FID;
            }
        };
        mapping.setParameters(Map.of("dir", new XdmAtomicValue(temporary.getRoot() + "/resources")));
        return mapping;
    }
    @Test public void retainedInsertBecomesNoopAndSurvivesValidationArchiveReload() throws Exception {
        CMD sip = sip("INSERT");
        Context context = context(sip);
        Resource retained = first(sip);
        assertTrue(retained.isInsert());
        assertFalse(retained.hasFile());
        assertTrue(mapping().perform(context));
        assertTrue(retained.isNoop());
        assertTrue("Status-only change must checkpoint", context.save());
        Resource reloaded = first(reload(sip.getBase().toPath()));
        assertTrue("Archive must reload NOOP instead of stale INSERT", reloaded.isNoop());
        assertEquals(FID, reloaded.getFID(true));
        assertEquals(PID, reloaded.getPID().toString());
        assertFalse(reloaded.hasFile());
    }
    @Test public void sameNoopClassificationDoesNotMakeAnotherCheckpoint() throws Exception {
        CMD sip = sip("NOOP");
        Context context = context(sip);
        assertTrue(mapping().perform(context));
        assertFalse(context.save());
    }
    @Test public void everyChangedResourceStatusIsSavedAndReloaded() throws Exception {
        for (Resource.Status status : Resource.Status.values()) {
            if (status == Resource.Status.INSERT) continue;
            CMD sip = sip("INSERT");
            first(sip).setStatus(status);
            assertTrue(sip.save());
            assertEquals(status, first(reload(sip.getBase().toPath())).getStatus());
        }
    }
}
