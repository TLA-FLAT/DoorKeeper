package nl.mpi.tla.flat.deposit.action;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.File;
import java.net.URI;
import java.util.List;
import nl.mpi.tla.flat.deposit.Context;
import nl.mpi.tla.flat.deposit.DepositException;

/** Adds the SIP's optional direct read policy to the Drupal batch payload. */
public final class DrupalPolicySync extends DrupalSync {

    @Override
    public boolean perform(Context context) throws DepositException {
        // Only the batch endpoint accepts a policy. Skipping it silently could
        // expose a deposit that its depositor restricted.
        if (!Boolean.parseBoolean(getParameter("batchSync", "false"))
                && new File(getParameter("policy", "./metadata/access-policy.json")).isFile())
            throw new DepositException("The SIP has an access policy, which requires the Drupal batch sync endpoint; set batchSync to true");
        return super.perform(context);
    }

    @Override
    protected ObjectNode batchNode(Context context, URI pid, URI fid, String model,
            List<String> parents, String suppliedTitle) {
        ObjectNode node = super.batchNode(context, pid, fid, model, parents, suppliedTitle);
        try {
            String rowFid = fid.toString().replaceFirst("#.*$", "");
            String sipFid = context.getSIP().getFID(true).toString().replaceFirst("#.*$", "");
            if (!rowFid.equals(sipFid))
                return node;

            File policy = new File(getParameter("policy", "./metadata/access-policy.json"));
            if (!policy.isFile())
                return node;

            JsonNode document = MAPPER.readTree(policy);
            JsonNode read = document.path("read");
            if (!read.isObject())
                throw new IllegalArgumentException("Access policy has no read policy object");
            node.set("read_policy", read);
            return node;
        } catch (Exception exception) {
            throw new IllegalStateException("Could not add the SIP access policy to the Drupal sync", exception);
        }
    }
}
