package nl.mpi.tla.flat.deposit.action;

import java.io.StringReader;
import java.io.StringWriter;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.xml.transform.stream.StreamSource;
import net.sf.saxon.s9api.XdmAtomicValue;
import net.sf.saxon.s9api.XdmItem;
import net.sf.saxon.s9api.XdmNode;
import nl.mpi.tla.flat.deposit.Context;
import nl.mpi.tla.flat.deposit.DepositException;
import nl.mpi.tla.flat.deposit.util.Global;
import nl.mpi.tla.util.Saxon;
import org.apache.commons.configuration.XMLConfiguration;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.update.UpdateAction;
import org.junit.Test;
import static org.junit.Assert.*;

public class FedoraValueTest {
    private static final String DC = "http://purl.org/dc/elements/1.1/";

    private static XdmNode xml(String source) throws Exception {
        return Saxon.buildDocument(new StreamSource(new StringReader(source)));
    }

    private static Model update(Model model, String property, String value) throws Exception {
        StringWriter current = new StringWriter();
        model.write(current, "RDF/XML");
        Map<String, List<XdmItem>> updates = new LinkedHashMap<>();
        updates.put(DC + property, List.of(new XdmAtomicValue(value)));
        String patch = new FedoraInteract().buildPropertyPatch(xml(current.toString()), updates);
        UpdateAction.parseExecute(patch.replace("<>", "<http://fedora/rest/lat_1>"), model);
        return model;
    }

    @Test public void replacesTheCurrentValueWhateverItsRdfTerm() throws Exception {
        Model model = ModelFactory.createDefaultModel();
        var object = model.createResource("http://fedora/rest/lat_1");
        var identifier = model.createProperty(DC, "identifier");
        object.addProperty(identifier, "https://hdl.handle.net/123/literal")
                .addProperty(identifier, model.createResource("https://hdl.handle.net/123/uri"))
                .addProperty(identifier, "taal", "nl")
                .addProperty(identifier, model.createTypedLiteral(42))
                .addProperty(identifier, "it's a\nback\\slash");
        update(model, "identifier", "https://hdl.handle.net/123/new");
        assertEquals(1, model.size());
        assertEquals("https://hdl.handle.net/123/new", object.getProperty(identifier).getResource().getURI());
    }

    @Test public void storesTextLiterally() throws Exception {
        for (String text : List.of("first\nsecond", "C:\\data\\new", "it's", "tab\there",
                "https://example.org is our website", "http: see the manual")) {
            Model model = update(ModelFactory.createDefaultModel(), "description", text);
            assertEquals(text, model.listStatements().next().getString());
        }
    }

    private static class Lookup extends FedoraIsAIPUpdate {
        final String[] fids;
        Lookup(String... fids) {
            this.fids = fids;
            fedoraConfig = new XMLConfiguration();
            fedoraConfig.addProperty("localBase", "http://fedora/rest");
        }
        @Override public XdmNode sparql(String query) throws DepositException {
            StringBuilder results = new StringBuilder("<sparql xmlns='http://www.w3.org/2005/sparql-results#'><results>");
            for (String fid : fids)
                results.append("<result><binding name='fid'><uri>http://fedora/rest/").append(fid).append("</uri></binding></result>");
            try {
                return xml(results.append("</results></sparql>").toString());
            } catch (Exception ex) { throw new DepositException(ex); }
        }
    }

    @Test public void lookupAcceptsRepeatedButNotAmbiguousResults() throws Exception {
        URI pid = URI.create("hdl:123/x");
        assertNull(new Lookup().lookupFID(pid));
        assertEquals("lat_1", new Lookup("lat_1", "lat_1").lookupFID(pid).toString());
        assertThrows(DepositException.class, () -> new Lookup("lat_1", "lat_2").lookupFID(pid));
    }

    @Test public void readsFedoraTimestampsOfAnyPrecision() throws Exception {
        for (String[] pair : new String[][]{{"12Z", "12.000Z"}, {"12.9Z", "12.900Z"}, {"12.123Z", "12.123Z"}, {"12.923456Z", "12.923Z"}})
            assertEquals("2026-07-01T10:11:" + pair[1], Global.asOfDateTime(Global.asOfDateTime("2026-07-01T10:11:" + pair[0])));
    }

    @Test public void emptyPropertiesAreAllowed() throws Exception {
        Context context = new Context(null, xml("<flow><config><property name='none' xpath='()'/><property name='unset'/>"
                + "<property name='some' value='x'/></config></flow>"),
                Map.of("dk-pidList", new XdmAtomicValue("/nonexistent-test-pids.csv")));
        assertEquals(0, context.getProperty("none", "default").size());
        assertFalse(context.hasProperty("unset"));
        assertEquals("x", context.getProperty("some", "default").toString());
    }
}
