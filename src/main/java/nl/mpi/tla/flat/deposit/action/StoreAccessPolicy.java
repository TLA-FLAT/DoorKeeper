package nl.mpi.tla.flat.deposit.action;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.File;
import java.io.InputStream;
import java.nio.file.Files;
import nl.mpi.tla.flat.deposit.Context;
import nl.mpi.tla.flat.deposit.DepositException;
import nl.mpi.tla.flat.deposit.sip.SIPInterface;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Stores an optional flat_permissions policy document on the deposited SIP. */
public final class StoreAccessPolicy extends FedoraAction {

    private static final Logger logger = LoggerFactory.getLogger(StoreAccessPolicy.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Override
    public boolean perform(Context context) throws DepositException {
        File policy = new File(getParameter("policy", "./metadata/access-policy.json"));
        if (!policy.isFile()) {
            logger.info("No direct access policy supplied; the SIP will inherit from its collection");
            return true;
        }

        try {
            JsonNode document = MAPPER.readTree(policy);
            if (!document.isObject() || document.path("version").asInt() != 1
                    || !document.path("read").isObject()) {
                throw new DepositException("Invalid FLAT access policy document[" + policy + "]");
            }

            SIPInterface sip = context.getSIP();
            if (!sip.hasFID())
                throw new DepositException("The SIP has no Fedora identifier for its access policy");

            connect(context);
            String fid = sip.getFID(true).toString().replaceFirst("#.*$", "");
            try (InputStream body = Files.newInputStream(policy.toPath())) {
                putBinary(context, fid, "FLAT_ACCESS_POLICY", body,
                        "application/vnd.tla.access-policy+json");
            }
            logger.info("Stored direct FLAT access policy for SIP[{}]", fid);
            return true;
        } catch (DepositException exception) {
            throw exception;
        } catch (Exception exception) {
            throw new DepositException("Could not store the FLAT access policy", exception);
        }
    }
}
