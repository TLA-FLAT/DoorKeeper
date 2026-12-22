package nl.mpi.tla.flat.deposit.action;

import java.io.File;
import java.io.StringReader;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import javax.xml.transform.stream.StreamSource;
import net.sf.saxon.s9api.XdmAtomicValue;
import net.sf.saxon.s9api.XdmNode;
import nl.mpi.tla.flat.deposit.Context;
import nl.mpi.tla.flat.deposit.DepositException;
import nl.mpi.tla.flat.deposit.sip.Collection;
import nl.mpi.tla.flat.deposit.sip.SIPInterface;
import nl.mpi.tla.flat.deposit.sip.cmdi.CMDCollection;
import nl.mpi.tla.util.Saxon;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public class UpdateCollectionsTest {
    private static final String HDL = "https://hdl.handle.net/123/";
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    private static XdmNode xml(String source) throws Exception {
        return Saxon.buildDocument(new StreamSource(new StringReader(source)));
    }

    private class Update extends UpdateCollections {
        final Map<String, List<String>> members;
        Update(Map<String, List<String>> members) {
            this.members = members;
            setParameters(Map.of("dir", new XdmAtomicValue(temp.getRoot() + "/fox"), "prefix", new XdmAtomicValue("123")));
        }
        @Override public void connect(Context context) { }
        @Override protected boolean hasCMDDatastream(URI fid) { return true; }
        @Override public XdmNode getCMDDataStream(URI fid) throws DepositException {
            StringBuilder proxies = new StringBuilder();
            for (String member : members.getOrDefault(fid.toString(), List.of()))
                proxies.append("<cmd:ResourceProxy id='").append(member).append("'><cmd:ResourceType>Metadata</cmd:ResourceType>")
                        .append("<cmd:ResourceRef lat:flatURI='").append(member).append("'>").append(HDL).append(member)
                        .append("</cmd:ResourceRef></cmd:ResourceProxy>");
            try {
                return xml("<cmd:CMD xmlns:cmd='http://www.clarin.eu/cmd/' xmlns:lat='http://lat.mpi.nl/'><cmd:Header>"
                        + "<cmd:MdSelfLink>" + HDL + fid + "</cmd:MdSelfLink></cmd:Header><cmd:Resources><cmd:ResourceProxyList>"
                        + proxies + "</cmd:ResourceProxyList></cmd:Resources></cmd:CMD>");
            } catch (Exception ex) { throw new DepositException(ex); }
        }
        @Override public XdmNode getXMLDataStream(URI fid, String dsid) throws DepositException {
            try {
                return xml("<dc xmlns:dc='http://purl.org/dc/elements/1.1/'><dc:identifier>" + HDL + fid + "</dc:identifier></dc>");
            } catch (Exception ex) { throw new DepositException(ex); }
        }
    }

    private static Collection collection(String fid, Collection... parents) throws Exception {
        Collection col = new CMDCollection(URI.create(HDL + fid), URI.create(fid), "lat", new XdmAtomicValue("lat"));
        for (Collection parent : parents) col.addParentCollection(parent);
        return col;
    }

    private void perform(Map<String, List<String>> members, Collection... direct) throws Exception {
        Context context = new Context(null, xml("<flow/>"), Map.of(
                "dk-pidList", new XdmAtomicValue(temp.getRoot() + "/pids.csv"), "fedoraNamespace", new XdmAtomicValue("lat")));
        context.setSIP((SIPInterface) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{SIPInterface.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getCollections" -> new LinkedHashSet<>(List.of(direct));
                    case "getFID" -> URI.create("lat_sip#CMD");
                    case "getPID" -> URI.create(HDL + "sip");
                    case "isUpdate" -> false;
                    default -> throw new AssertionError(method.getName());
                }));
        new Update(members).perform(context);
    }

    /** The one and only updated datastream of a collection. */
    private XdmNode updated(String fid, String dsid) throws Exception {
        File[] files = new File(temp.getRoot(), "fox").listFiles((dir, name) -> name.startsWith(fid + "." + dsid + "."));
        assertEquals(fid + " " + dsid, 1, files.length);
        return Saxon.buildDocument(new StreamSource(files[0]));
    }

    private String self(String fid) throws Exception {
        String self = Saxon.xpath2string(updated(fid, "CMD"), "string(//*:MdSelfLink)");
        assertNotEquals(HDL + fid, self);
        assertEquals(self, Saxon.xpath2string(updated(fid, "DC"), "string(//*:identifier)"));
        return self;
    }

    private String ref(String fid, String member) throws Exception {
        return Saxon.xpath2string(updated(fid, "CMD"), "string-join(//*:ResourceRef[replace(@*:flatURI,'#.*','')='" + member + "'],' ')");
    }

    @Test public void updatesBothParentsAndTheirSharedParent() throws Exception {
        Collection a = collection("lat_a", collection("lat_top"));
        Collection b = collection("lat_b", collection("lat_top"));
        perform(Map.of("lat_top", List.of("lat_a", "lat_b")), a, b);
        assertEquals(HDL + "sip", ref("lat_a", "lat_sip"));
        assertEquals(HDL + "sip", ref("lat_b", "lat_sip"));
        assertEquals(self("lat_a"), ref("lat_top", "lat_a"));
        assertEquals(self("lat_b"), ref("lat_top", "lat_b"));
        for (Collection col : List.of(a, b))
            assertEquals(self("lat_top"), col.getParentCollections().iterator().next().getPID().toString());
    }

    @Test public void mergesUpdatesOfACollectionThatIsBothParentAndGrandparent() throws Exception {
        for (boolean parentFirst : new boolean[]{true, false}) {
            org.apache.commons.io.FileUtils.deleteDirectory(new File(temp.getRoot(), "fox"));
            Collection a = collection("lat_a", collection("lat_top", collection("lat_root")));
            Collection top = collection("lat_top", collection("lat_root"));
            Map<String, List<String>> members = Map.of("lat_top", List.of("lat_a"), "lat_root", List.of("lat_top"));
            if (parentFirst) perform(members, a, top); else perform(members, top, a);
            assertEquals(self("lat_a"), ref("lat_top", "lat_a"));
            assertEquals(HDL + "sip", ref("lat_top", "lat_sip"));
            assertEquals(self("lat_top"), ref("lat_root", "lat_top"));
        }
    }

    @Test public void stillRejectsACycle() throws Exception {
        Collection a = collection("lat_a");
        Collection b = collection("lat_b", a);
        a.addParentCollection(b);
        DepositException ex = assertThrows(DepositException.class,
                () -> perform(Map.of("lat_a", List.of("lat_b"), "lat_b", List.of("lat_a")), a));
        assertTrue(ex.toString(), ex.toString().contains("cycle"));
    }

    @Test public void keepsACollectionThatAlreadyHasTheMember() throws Exception {
        perform(Map.of("lat_a", List.of("sip")), collection("lat_a", collection("lat_top")));
        XdmNode record = updated("lat_a", "CMD");
        assertEquals("1", Saxon.xpath2string(record, "string(count(//*:ResourceProxy))"));
        assertEquals(HDL + "lat_a", Saxon.xpath2string(record, "string(//*:MdSelfLink)"));
    }
}
