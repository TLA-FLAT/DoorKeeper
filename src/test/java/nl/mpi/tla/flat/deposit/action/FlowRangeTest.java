package nl.mpi.tla.flat.deposit.action;

import java.io.StringReader;
import java.util.Map;
import javax.xml.transform.stream.StreamSource;
import net.sf.saxon.s9api.XdmAtomicValue;
import nl.mpi.tla.flat.deposit.Context;
import nl.mpi.tla.flat.deposit.DepositException;
import nl.mpi.tla.flat.deposit.Flow;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public class FlowRangeTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    public static class Probe extends AbstractAction {
        @Override public boolean perform(Context context) {
            context.putInMemory(getName(), true);
            return true;
        }
    }

    private Flow flow() throws Exception {
        String action = "<action class='" + Probe.class.getName() + "' name='%s'/>";
        String xml = "<flow><init>" + action.formatted("init") + "</init><main>"
                + action.formatted("validate") + action.formatted("archive") + "</main><final>"
                + action.formatted("finish") + "</final></flow>";
        return new Flow(new StreamSource(new StringReader(xml)),
                Map.of("dk-pidList", new XdmAtomicValue(temp.newFile().toString())));
    }

    @Test public void invalidRangesFailBeforeAnyAction() throws Exception {
        for (String[] range : new String[][]{{"missing", null}, {null, "missing"}, {"archive", "validate"},
                {"init", null}, {null, "finish"}}) {
            Flow flow = flow();
            assertThrows(DepositException.class, () -> flow.run(range[0], range[1]));
            assertEquals(Boolean.FALSE, flow.getStatus());
            assertFalse(flow.getContext().hasInMemory("init"));
            assertFalse(flow.getContext().hasInMemory("finish"));
        }
    }

    @Test public void partialRunsIncludeBothBoundaries() throws Exception {
        Flow validation = flow();
        assertTrue(validation.run("validate"));
        assertTrue(validation.getContext().hasInMemory("validate"));
        assertFalse(validation.getContext().hasInMemory("archive"));
        Flow archive = flow();
        assertTrue(archive.run("archive", "archive"));
        assertFalse(archive.getContext().hasInMemory("validate"));
        assertTrue(archive.getContext().hasInMemory("archive"));
    }
}
