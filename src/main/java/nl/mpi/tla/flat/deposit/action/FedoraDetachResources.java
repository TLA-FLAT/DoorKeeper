package nl.mpi.tla.flat.deposit.action;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import net.sf.saxon.s9api.XdmItem;
import net.sf.saxon.s9api.XdmNode;
import nl.mpi.tla.flat.deposit.Context;
import nl.mpi.tla.flat.deposit.DepositException;
import nl.mpi.tla.flat.deposit.sip.Resource;
import nl.mpi.tla.flat.deposit.sip.SIPInterface;
import nl.mpi.tla.flat.deposit.util.Global;
import nl.mpi.tla.util.Saxon;

/** Detaches omitted file objects, preserving binaries, Handles and mementos. */
public class FedoraDetachResources extends FedoraAction {
    public static final String MEMORY_KEY = "flat.detached-resources";
    public static final String ACCESS_MEMORY_KEY = "flat.detached-resource-access";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String MEMBER = "info:fedora/fedora-system:def/relations-external#isConstituentOf";

    @Override
    public boolean perform(Context context) throws DepositException {
        SIPInterface sip = context.getSIP();
        if (!sip.isUpdate()) return true;
        try {
            connect(context);
            if (transURI(context) == null)
                throw new DepositException("Resource detachment requires an active Fedora transaction");
            String parent = objectFid(sip.getFID(true).toString());
            Set<String> retained = new LinkedHashSet<>();
            for (Resource resource : sip.getResources()) {
                if (!resource.isDelete() && resource.hasFID())
                    retained.add(objectFid(resource.getFID(true).toString()));
            }
            Path plan = Path.of(getParameter("plan", "./metadata/detached-resources.json"));
            List<String> removed;
            JsonNode selectedAccess = readAccess(Path.of(getParameter("access", "./metadata/removal-access.json")), parent);
            if (Files.exists(plan)) {
                removed = readPlan(plan, parent, retained);
                JsonNode savedAccess = JSON.readTree(plan.toFile()).path("access");
                for (String fid : removed) {
                    if (!savedAccess.path(fid).equals(selectedAccess.path(fid)))
                        throw new DepositException("The removed-file access choice changed after archive processing started");
                }
            } else {
                XdmNode previous = getXMLDataStream(URI.create(parent), "CMD");
                if (previous == null)
                    throw new DepositException("Cannot read the previous CMDI for resource detachment");
                Set<String> before = resourceFids(previous);
                before.removeAll(retained);
                removed = new ArrayList<>(before);
                validateAccess(removed, selectedAccess);
                ObjectNode document = JSON.createObjectNode().put("parent_fid", parent);
                document.set("access", selectedAccess);
                document.set("fids", JSON.valueToTree(removed));
                Files.createDirectories(plan.toAbsolutePath().getParent());
                // Persist intent before any Fedora write so a post-commit retry
                // can still detach the corresponding Drupal memberships.
                Path temporary = Files.createTempFile(plan.toAbsolutePath().getParent(), "detachment-", ".json");
                try {
                    Files.writeString(temporary, document.toString());
                    Files.move(temporary, plan, StandardCopyOption.ATOMIC_MOVE);
                } finally {
                    Files.deleteIfExists(temporary);
                }
            }
            validateAccess(removed, selectedAccess);
            for (String fid : removed) {
                if (fid.equals(parent)) throw new DepositException("Cannot detach a bundle from itself");
                XdmNode current = fcrepo(context, URI.create(fid));
                String patch = detachPatch(current, parent);
                if (patch != null) patchRdf(context, fid, patch);
            }
            context.putInMemory(MEMORY_KEY, removed);
            context.putInMemory(ACCESS_MEMORY_KEY, selectedAccess);
            return true;
        } catch (DepositException exception) {
            throw exception;
        } catch (Exception exception) {
            throw new DepositException("Detaching removed resources from the bundle failed", exception);
        }
    }

    protected JsonNode readAccess(Path file, String parent) throws Exception {
        if (!Files.exists(file)) return JSON.createObjectNode();
        JsonNode document = JSON.readTree(file.toFile());
        if (!parent.equals(document.path("parent_fid").asText()) || !document.path("resources").isObject())
            throw new DepositException("Invalid removed-file access manifest or bundle identity");
        return document.path("resources");
    }

    protected void validateAccess(List<String> removed, JsonNode selected) throws DepositException {
        for (String fid : removed) {
            JsonNode choice = selected.path(fid);
            String mode = choice.path("mode").asText();
            if (!(mode.equals("keep") || mode.equals("restrict"))
                    || !choice.path("memento_timestamp").asText().matches("[0-9]{14}")
                    || (mode.equals("restrict") && !choice.path("read_policy").path("all").isObject()))
                throw new DepositException("Missing or invalid access choice for removed resource [" + fid
                        + "]; prepare a new SIP after saving its access choice");
        }
    }

    protected Set<String> resourceFids(XdmNode cmdi) throws Exception {
        Set<String> result = new LinkedHashSet<>();
        for (XdmItem proxy : Saxon.xpathList(cmdi,
                "/cmd:CMD/cmd:Resources/cmd:ResourceProxyList/cmd:ResourceProxy[cmd:ResourceType='Resource']",
                null, Global.NAMESPACES)) {
            String flat = Saxon.xpath2string(proxy, "normalize-space(cmd:ResourceRef/@lat:flatURI)", null, Global.NAMESPACES);
            String reference = Saxon.xpath2string(proxy, "normalize-space(cmd:ResourceRef)", null, Global.NAMESPACES);
            String fid;
            if (!flat.isBlank()) {
                fid = objectFid(flat);
            } else if (reference.matches("^(hdl:|https?://hdl\\.handle\\.net/).*")) {
                URI resolved = lookupFID(URI.create(reference));
                if (resolved == null) throw new DepositException("Cannot resolve an archived resource Handle");
                fid = objectFid(resolved.toString());
            } else {
                fid = objectFid(reference);
            }
            result.add(fid);
        }
        return result;
    }

    protected static String objectFid(String value) throws DepositException {
        String fid = value.replaceFirst("[#@].*$", "");
        if (!fid.matches("[A-Za-z0-9_:-]+") || fid.length() > 1024)
            throw new DepositException("Invalid Fedora object identifier in resource detachment");
        return fid;
    }

    protected List<String> readPlan(Path plan, String parent, Set<String> retained) throws Exception {
        JsonNode document = JSON.readTree(plan.toFile());
        if (!parent.equals(document.path("parent_fid").asText()) || !document.path("fids").isArray())
            throw new DepositException("Resource detachment plan belongs to another bundle or is invalid");
        Set<String> removed = new LinkedHashSet<>();
        for (JsonNode entry : document.path("fids")) {
            if (!entry.isTextual()) throw new DepositException("Invalid resource detachment entry");
            String fid = objectFid(entry.asText());
            if (retained.contains(fid)) throw new DepositException("A resource planned for removal is still in the update");
            removed.add(fid);
        }
        return new ArrayList<>(removed);
    }

    protected String detachPatch(XdmNode current, String parent) throws Exception {
        Set<String> targets = new LinkedHashSet<>(List.of("info:fedora/" + parent,
                fedoraConfig.getString("localBase") + "/" + parent,
                fedoraConfig.getString("localServer") + "/" + parent));
        Set<String> matches = new LinkedHashSet<>();
        for (XdmItem value : Saxon.xpathList(current, "//relsext:isConstituentOf/@rdf:resource", null, Global.NAMESPACES)) {
            if (targets.contains(value.getStringValue())) matches.add(value.getStringValue());
        }
        if (matches.isEmpty()) return null;
        StringBuilder patch = new StringBuilder("DELETE DATA {\n");
        for (String value : matches)
            patch.append("<> <").append(MEMBER).append("> <").append(value).append("> .\n");
        return patch.append("}\n").toString();
    }
}
