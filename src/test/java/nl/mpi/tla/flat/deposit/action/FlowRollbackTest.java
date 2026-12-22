package nl.mpi.tla.flat.deposit.action;

import java.io.File;
import java.io.IOException;
import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import javax.xml.transform.stream.StreamSource;
import net.sf.saxon.s9api.XdmAtomicValue;
import net.sf.saxon.s9api.XdmItem;
import nl.mpi.tla.flat.deposit.Context;
import nl.mpi.tla.flat.deposit.Context.CommitOutcome;
import nl.mpi.tla.flat.deposit.DepositException;
import nl.mpi.tla.flat.deposit.Flow;
import nl.mpi.tla.flat.deposit.sip.cmdi.CMD;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

/** The rollback log outlives a run, but settled events mustn't be undone by a later run. */
public class FlowRollbackTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    private Path workspace;
    private Path store;

    /** Moves a file like Persist does, and inherits its rollback. */
    public static class Move extends Persist {
        @Override public boolean perform(Context context) throws DepositException {
            Path src = Path.of(getParameter("src"));
            Path dst = Path.of(getParameter("dst"));
            context.registerRollbackEvent(this, "mv", "src", src.toString(), "dst", dst.toString());
            try {
                Files.move(src, dst);
            } catch (IOException ex) {
                throw new DepositException(ex);
            }
            return true;
        }
    }

    public static class Commit extends AbstractAction {
        @Override public boolean perform(Context context) throws DepositException {
            context.setCommitOutcome(CommitOutcome.UNKNOWN);
            context.setCommitOutcome(CommitOutcome.valueOf(getParameter("outcome")));
            return true;
        }
    }

    /** Logs an event and fails, like a partially completed Drupal sync. */
    public static class Fail extends AbstractAction {
        static int undone;
        @Override public boolean perform(Context context) throws DepositException {
            context.registerRollbackEvent(this, "creation");
            throw new DepositException("failed on purpose");
        }
        @Override public void rollback(Context context, List<XdmItem> events) {
            undone += events.size();
        }
    }

    @Before public void setUp() throws Exception {
        workspace = temp.getRoot().toPath().resolve("workspace.txt");
        store = temp.getRoot().toPath().resolve("store.txt");
        Files.writeString(workspace, "data");
        Fail.undone = 0;
    }

    private boolean run(CommitOutcome outcome, String start) throws Exception {
        String xml = "<flow><rollback/><main>"
                + "<action name='persist' class='" + Move.class.getName() + "'><parameter name='src' value='" + workspace
                + "'/><parameter name='dst' value='" + store + "'/></action>"
                + "<action name='commit' class='" + Commit.class.getName() + "'><parameter name='outcome' value='" + outcome + "'/></action>"
                + "<action name='drupal' class='" + Fail.class.getName() + "'/></main></flow>";
        return new Flow(new StreamSource(new StringReader(xml)), Map.of(
                "dk-pidList", new XdmAtomicValue(temp.getRoot() + "/pids.csv"),
                "dk-rollbackLog", new XdmAtomicValue(temp.getRoot() + "/rollback.log"))).run(start, null);
    }

    @Test public void failingRetryKeepsWhatAnEarlierRunCommitted() throws Exception {
        for (CommitOutcome outcome : List.of(CommitOutcome.COMMITTED, CommitOutcome.UNKNOWN)) {
            Files.deleteIfExists(store);
            Files.writeString(workspace, "data");
            Fail.undone = 0;
            assertFalse(run(outcome, null));
            assertTrue(Files.exists(store));
            assertFalse(run(outcome, "drupal"));
            assertTrue(Files.exists(store));
            assertFalse(Files.exists(workspace));
            assertEquals("only the event of the retry itself", 1, Fail.undone);
        }
    }

    @Test public void uncommittedWorkIsStillUndoneButOnlyOnce() throws Exception {
        assertFalse(run(CommitOutcome.ROLLED_BACK, null));
        assertTrue(Files.exists(workspace));
        assertFalse(Files.exists(store));

        // meanwhile another deposit stores its file under the same name
        Files.move(workspace, store);
        assertFalse(run(CommitOutcome.ROLLED_BACK, "drupal"));
        assertTrue(Files.exists(store));
    }

    @Test public void uncommittedWorkOfAnEarlierPartialRunIsUndone() throws Exception {
        String xml = "<flow><rollback/><main><action name='persist' class='" + Move.class.getName()
                + "'><parameter name='src' value='" + workspace + "'/><parameter name='dst' value='" + store
                + "'/></action><action name='drupal' class='" + Fail.class.getName() + "'/></main></flow>";
        Map<String, net.sf.saxon.s9api.XdmValue> params = Map.of(
                "dk-pidList", new XdmAtomicValue(temp.getRoot() + "/pids.csv"),
                "dk-rollbackLog", new XdmAtomicValue(temp.getRoot() + "/rollback.log"));
        assertTrue(new Flow(new StreamSource(new StringReader(xml)), params).run(null, "persist"));
        assertTrue(Files.exists(store));
        assertFalse(new Flow(new StreamSource(new StringReader(xml)), params).run("drupal", null));
        assertTrue(Files.exists(workspace));
    }

    @Test public void retryFindsTheResourcesRestoredByPersist() throws Exception {
        File record = temp.newFile("record.cmdi");
        Files.writeString(record.toPath(), "<cmd:CMD xmlns:cmd='http://www.clarin.eu/cmd/' xmlns:lat='http://lat.mpi.nl/'>"
                + "<cmd:Header><cmd:MdProfile>p</cmd:MdProfile></cmd:Header><cmd:Resources><cmd:ResourceProxyList>"
                + "<cmd:ResourceProxy id='r1'><cmd:ResourceType>Resource</cmd:ResourceType>"
                + "<cmd:ResourceRef lat:localURI='workspace.txt'/></cmd:ResourceProxy>"
                + "</cmd:ResourceProxyList></cmd:Resources></cmd:CMD>");
        File policy = temp.newFile("policy.xml");
        Files.writeString(policy.toPath(), "<persistence-policies><default-persistence-policy target='all'/></persistence-policies>");
        String xml = "<flow><config><property name='fedoraNamespace' value='lat'/><property name='activeFedoraNamespace' value='lat'/></config>"
                + "<rollback/><init><action name='load' class='" + SIPLoad.class.getName() + "'><parameter name='sip' value='" + record
                + "'/></action></init><main><action name='persist' class='" + Persist.class.getName()
                + "'><parameter name='resourcesDir' value='" + temp.getRoot() + "/persistent'/><parameter name='policyFile' value='" + policy
                + "'/><parameter name='xpathDatasetName' value=\"'x'\"/></action><action name='fail' class='" + Fail.class.getName()
                + "'/></main></flow>";
        assertFalse(new Flow(new StreamSource(new StringReader(xml)), Map.of(
                "dk-pidList", new XdmAtomicValue(temp.getRoot() + "/pids.csv"),
                "dk-rollbackLog", new XdmAtomicValue(temp.getRoot() + "/rollback.log"))).run());
        assertTrue(Files.exists(workspace));
        assertTrue(new CMD(record, "lat", new XdmAtomicValue("lat")).getResources().iterator().next().hasFile());
    }
}
