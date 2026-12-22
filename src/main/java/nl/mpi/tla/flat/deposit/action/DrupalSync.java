/*
 * Copyright (C) 2015-2017 The Language Archive
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package nl.mpi.tla.flat.deposit.action;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpTimeoutException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.ListIterator;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.time.Duration;
import net.sf.saxon.s9api.XdmItem;
import net.sf.saxon.s9api.XdmNode;
import nl.mpi.tla.flat.deposit.Context;
import nl.mpi.tla.flat.deposit.DepositException;
import nl.mpi.tla.flat.deposit.sip.Collection;
import nl.mpi.tla.flat.deposit.sip.Resource;
import nl.mpi.tla.flat.deposit.sip.SIPInterface;
import nl.mpi.tla.flat.deposit.util.Global;
import nl.mpi.tla.util.Saxon;
import org.apache.commons.configuration.XMLConfiguration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Syncs the deposited SIP to Drupal: upserts an islandora_object node for the
 * SIP (linked to its parent collection nodes via field_member_of) and, for
 * each inserted/updated resource, a file entity (fedora:// flysystem URI) plus
 * a media entity attached to the node via field_media_of.
 *
 * Mementos and handles must exist by now, so this action runs after
 * FedoraVersioning, i.e. after the Fedora transaction has been committed.
 * All writes are upserts keyed on field_fid (nodes and media) and uri
 * (files), so the action is safe to re-run.
 *
 * @author menzowi
 * @author pavsri
 */
public class DrupalSync extends FedoraAction {

    private static final Logger logger = LoggerFactory.getLogger(DrupalSync.class.getName());

    protected static final ObjectMapper MAPPER = new ObjectMapper();

    protected HttpClient http;
    private Duration requestTimeout = Duration.ofSeconds(120);
    protected String server;
    protected String authorization;
    protected String authMode = "basic";
    protected String authUser;
    private static final long TOKEN_REFRESH_MARGIN_SECONDS = 120;
    private static final Map<AuthKey, CachedToken> TOKEN_CACHE = new ConcurrentHashMap<>();

    private record AuthKey(String server, String user) { }
    private record CachedToken(String value, long expiresAt) { }

    protected String nodeBundle = "islandora_object";
    protected String modelVocabulary = "islandora_models";
    protected String mediaUseVocabulary = "islandora_media_use";
    protected String sipModel = "Compound Object";
    protected String collectionModel = "Collection";
    protected final Set<String> collectionProfiles = new LinkedHashSet<>();

    // Taxonomy terms are deployment configuration. Reuse successful lookups
    // across ingest flows for the lifetime of this DoorKeeper process.
    private static final Map<TermKey,TermRef> TERM_CACHE = new ConcurrentHashMap<>();

    private record TermKey(String server, String vocabulary, String name) {
    }

    /**
     * One row of the mimetype mapping CSV. The columns follow the historic
     * format (mimetype;filetype;islandora_model;mediatype;media_use;
     * media_bundle_target_id;relation); filetype and media_bundle_target_id
     * are legacy columns and ignored.
     */
    public record MimeMapping(String model, String mediaBundle, String mediaUse, String sourceField) {
    }

    /**
     * A taxonomy term as needed by both APIs: REST references use the
     * internal tid, JSON:API relationships use the UUID.
     */
    public record TermRef(String tid, String uuid) {
    }

    /**
     * A Drupal node as needed by both APIs: REST references (field_media_of)
     * use the internal nid, JSON:API relationships and URLs use the UUID.
     */
    public record NodeRef(String nid, String uuid) {
    }

    @Override
    public boolean perform(Context context) throws DepositException {
        try {
            connect(context);

            loadDrupalConfig();
            Map<String,MimeMapping> mimeMap = loadMimeMap();

            SIPInterface sip = context.getSIP();
            if (!sip.hasPID() || !sip.hasFID()) {
                logger.warn("SIP has no PID and/or FID; nothing to sync to Drupal");
                return true;
            }

            // Opt in only after the companion Drupal endpoint is deployed.
            // The original per-entity path remains available for rollback.
            if (Boolean.parseBoolean(getParameter("batchSync", "false")))
                return syncBatch(context, sip, mimeMap);
            if (context.hasInMemory(FedoraDetachResources.MEMORY_KEY)
                    && !((List<?>) context.getFromMemory(FedoraDetachResources.MEMORY_KEY)).isEmpty())
                throw new DepositException("Removed resources require the Drupal batch sync endpoint");

            // parent collection nodes have to exist before the SIP node can be a member of them
            List<NodeRef> parents = new ArrayList<>();
            for (Collection col : sip.getCollections(false)) {
                if (col.hasFID()) {
                    // The FID is enough to key the parent in Drupal (nodes are
                    // upserted on field_fid). A missing PID just means we skip
                    // refreshing field_handle on this pass — the parent's own
                    // ingest already set it.
                    URI parentPid = col.hasPID() ? col.getPID() : null;
                    parents.add(upsertNode(context, parentPid, col.getFID(true), collectionModel, new ArrayList<>(), null));
                } else {
                    logger.warn("Parent collection["+col+"] has no FID; SIP node won't be a member of it");
                }
            }

            String model = isCollectionSIP(sip) ? collectionModel : sipModel;
            NodeRef node = upsertNode(context, sip.getPID(), sip.getFID(true), model, parents, null);

            for (Resource res : sip.getResources()) {
                if (!(res.isInsert() || res.isUpdate()))
                    continue;
                if (!res.hasPID() || !res.hasFID()) {
                    logger.warn("Resource["+res+"] has no PID and/or FID; skipped");
                    continue;
                }
                // Each resource is its own archival object, so it gets its own
                // islandora_object node — titled with its filename, modelled
                // from its mimetype, and a member of the compound SIP node.
                // The media is attached to that child node, not the compound:
                // a compound node carries only the bundle-level CMD/DC/OLAC
                // metadata and never media of its own.
                String mime = (res.hasMime() ? res.getMime() : "application/octet-stream");
                MimeMapping mapping = lookupMapping(mimeMap, mime);
                String filename = (res.getFile() != null ? res.getFile().getName()
                        : res.getFID(true).toString().replaceAll(".*/",""));
                NodeRef child = upsertNode(context, res.getPID(), res.getFID(true),
                        mapping.model(), List.of(node), filename);
                syncResource(context, res, child, mimeMap);
            }
        } catch (DepositException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new DepositException("Syncing the deposit to Drupal failed!", ex);
        }
        return true;
    }

    /** Sends one ordered, idempotent sync request instead of per-entity HTTP calls. */
    protected boolean syncBatch(Context context, SIPInterface sip, Map<String,MimeMapping> mimeMap) throws Exception {
        ObjectNode document = MAPPER.createObjectNode();
        ArrayNode nodes = document.putArray("nodes");
        ArrayNode resources = document.putArray("resources");
        List<String> parentFids = new ArrayList<>();

        for (Collection col : sip.getCollections(false)) {
            if (!col.hasFID()) {
                logger.warn("Parent collection["+col+"] has no FID; SIP node won't be a member of it");
                continue;
            }
            URI parentPid = col.hasPID() ? col.getPID() : null;
            URI parentFid = col.getFID(true);
            nodes.add(batchNode(context, parentPid, parentFid, collectionModel, List.of(), null));
            parentFids.add(cleanFid(parentFid));
        }

        String sipFid = cleanFid(sip.getFID(true));
        nodes.add(batchNode(context, sip.getPID(), sip.getFID(true),
                isCollectionSIP(sip) ? collectionModel : sipModel, parentFids, null));

        for (Resource res : sip.getResources()) {
            if (!(res.isInsert() || res.isUpdate()))
                continue;
            if (!res.hasPID() || !res.hasFID()) {
                logger.warn("Resource["+res+"] has no PID and/or FID; skipped");
                continue;
            }
            String mime = res.hasMime() ? res.getMime() : "application/octet-stream";
            MimeMapping mapping = lookupMapping(mimeMap, mime);
            String fid = cleanFid(res.getFID(true));
            String fragment = res.getFID().getRawFragment();
            String dsid = fragment != null ? fragment.replaceAll("@.*", "") : "OBJ";
            String filename = res.getFile() != null ? res.getFile().getName() : fid.replaceAll(".*/", "");

            nodes.add(batchNode(context, res.getPID(), res.getFID(true),
                    mapping.model(), List.of(sipFid), filename));
            resources.add(MAPPER.createObjectNode()
                    .put("node_fid", fid)
                    .put("fid", fid)
                    .put("pid", pidToHdl(res.getPID()))
                    .put("media_fid", fid+"#"+dsid)
                    .put("file_uri", "fedora://"+fid+"/"+dsid)
                    .put("filename", filename)
                    .put("mime", mime)
                    .put("size", Files.size(res.getPath()))
                    .put("media_bundle", mapping.mediaBundle())
                    .put("media_use", mapping.mediaUse())
                    .put("source_field", mapping.sourceField()));
        }

        int detached = addDetachedResources(context, sipFid, document);
        JsonNode response = apiCall("POST", server+"/flat-doorkeeper-sync/batch", document);
        validateDetachmentResponse(response, detached);
        JsonNode events = response.path("events");
        if (!events.isArray())
            throw new DepositException("Drupal batch sync returned no rollback events array");
        for (JsonNode event : events) {
            String type = event.path("type").asText();
            String id = event.path("id").asText();
            String key = event.path("key").asText();
            if (id.isBlank() || key.isBlank())
                throw new DepositException("Drupal batch sync returned an invalid rollback event");
            switch (type) {
                case "node" -> context.registerRollbackEvent(this, "drupal node creation", "nid", id, "fid", key);
                case "file" -> context.registerRollbackEvent(this, "drupal file creation", "fid", id, "uri", key);
                case "media" -> context.registerRollbackEvent(this, "drupal media creation", "mid", id, "pid", key);
                default -> throw new DepositException("Drupal batch sync returned an unknown rollback event");
            }
        }
        logger.info("Drupal batch sync completed: nodes[{}] resources[{}] created[{}]",
                nodes.size(), resources.size(), events.size());
        return true;
    }

    protected static void validateDetachmentResponse(JsonNode response, int requested) throws DepositException {
        if (requested > 0 && response.path("detached").asInt(-1) != requested)
            throw new DepositException("Drupal did not acknowledge the removed resource memberships; deploy the updated flat_doorkeeper_sync module");
    }

    protected int addDetachedResources(Context context, String parent, ObjectNode document) throws DepositException {
        if (!context.hasInMemory(FedoraDetachResources.MEMORY_KEY)) return 0;
        Object stored = context.getFromMemory(FedoraDetachResources.MEMORY_KEY);
        if (!(stored instanceof List<?> removed)) throw new DepositException("Invalid resource detachment state");
        if (removed.isEmpty()) return 0;
        Object storedAccess = context.getFromMemory(FedoraDetachResources.ACCESS_MEMORY_KEY);
        if (!(storedAccess instanceof JsonNode selectedAccess)) throw new DepositException("Missing removed-file access choices");
        ArrayNode rows = document.putArray("detached_resources");
        for (Object entry : removed) {
            if (!(entry instanceof String fid)) throw new DepositException("Invalid removed resource identifier");
            JsonNode choice = selectedAccess.path(fid);
            if (!choice.isObject()) throw new DepositException("Missing access choice for a removed file");
            ObjectNode row = MAPPER.createObjectNode().put("fid", fid).put("parent_fid", parent);
            row.put("mode", choice.path("mode").asText());
            row.put("memento_timestamp", choice.path("memento_timestamp").asText());
            if (choice.has("read_policy")) row.set("read_policy", choice.path("read_policy"));
            rows.add(row);
        }
        return rows.size();
    }

    protected ObjectNode batchNode(Context context, URI pid, URI fid, String model,
            List<String> parents, String suppliedTitle) {
        String fidStr = cleanFid(fid);
        ObjectNode node = MAPPER.createObjectNode()
                .put("fid", fidStr)
                .put("title", resolveTitle(context, fid, fidStr, suppliedTitle))
                .put("model", model);
        if (pid != null)
            node.put("handle", Global.asHandleURL(pid).toString());
        node.set("parents", MAPPER.valueToTree(parents));
        return node;
    }

    private static String cleanFid(URI fid) {
        return fid.toString().replaceAll("#.*", "");
    }

    /**
     * Create or update the islandora_object node for the object {@code fid}.
     *
     * Nodes are keyed on the Fedora object ID stored in field_fid: handles
     * are per-version (every update deposit mints a new one), so the FID is
     * the only identifier that keeps one node per archived object.
     *
     * Nodes are written through JSON:API: the core REST node POST route
     * (path /node) is shadowed by the frontpage view's route.
     */
    protected NodeRef upsertNode(Context context, URI pid, URI fid, String model, List<NodeRef> parents, String suppliedTitle) throws DepositException {
        String fidStr = fid.toString().replaceAll("#.*","");
        String title = resolveTitle(context, fid, fidStr, suppliedTitle);
        TermRef modelTerm = termId(modelVocabulary, model);

        // The Handle is stored on every node in field_handle in its canonical
        // dereferenceable URL form so the Drupal UI can render/link to it. It
        // is also refreshed on every update, since EPIC mints a fresh handle
        // per version.
        String handleUrl = (pid != null) ? Global.asHandleURL(pid).toString() : null;

        ObjectNode attributes = MAPPER.createObjectNode();
        attributes.put("title", title);
        if (handleUrl != null) {
            attributes.put("field_handle", handleUrl);
        }

        ObjectNode relationships = MAPPER.createObjectNode();
        relationships.set("field_model", MAPPER.createObjectNode()
                .set("data", MAPPER.createObjectNode()
                        .put("type", "taxonomy_term--"+modelVocabulary)
                        .put("id", modelTerm.uuid())));
        if (!parents.isEmpty()) {
            ArrayNode members = MAPPER.createArrayNode();
            for (NodeRef parent : parents)
                members.add(MAPPER.createObjectNode()
                        .put("type", "node--"+nodeBundle)
                        .put("id", parent.uuid()));
            relationships.set("field_member_of", MAPPER.createObjectNode().set("data", members));
        }

        ObjectNode data = MAPPER.createObjectNode();
        data.put("type", "node--"+nodeBundle);
        data.set("attributes", attributes);
        data.set("relationships", relationships);
        ObjectNode document = MAPPER.createObjectNode();
        document.set("data", data);

        String nodeType = "node--"+nodeBundle;
        JsonNode existing = jsonapiOne("node/"+nodeBundle, "filter[field_fid]="+encode(fidStr),
                nodeType, "drupal_internal__nid");
        if (existing != null) {
            String nid = existing.at("/attributes/drupal_internal__nid").asText();
            String uuid = existing.at("/id").asText();
            data.put("id", uuid);
            apiCall("PATCH", sparseFields(server+"/jsonapi/node/"+nodeBundle+"/"+uuid,
                    nodeType, "drupal_internal__nid"), document);
            logger.info("Updated Drupal node["+nid+"] for FID["+fidStr+"] PID["+pidToHdl(pid)+"]");
            return new NodeRef(nid, uuid);
        }

        attributes.put("field_fid", fidStr);
        JsonNode created = apiCall("POST", sparseFields(server+"/jsonapi/node/"+nodeBundle,
                nodeType, "drupal_internal__nid"), document);
        String nid = created.at("/data/attributes/drupal_internal__nid").asText();
        String uuid = created.at("/data/id").asText();
        context.registerRollbackEvent(this, "drupal node creation", "nid", nid, "fid", fidStr);
        logger.info("Created Drupal node["+nid+"] for FID["+fidStr+"] PID["+pidToHdl(pid)+"] title["+title+"]");
        return new NodeRef(nid, uuid);
    }

    /**
     * Upsert the file entity and media entity for one resource.
     */
    protected void syncResource(Context context, Resource res, NodeRef node, Map<String,MimeMapping> mimeMap) throws DepositException {
        try {
            String pidStr = pidToHdl(res.getPID());
            String mime = (res.hasMime() ? res.getMime() : "application/octet-stream");
            MimeMapping mapping = lookupMapping(mimeMap, mime);

            String fid = res.getFID(true).toString();
            String frag = res.getFID().getRawFragment();
            String dsid = (frag != null ? frag.replaceAll("@.*","") : "OBJ");
            String mediaFid = fid+"#"+dsid;
            String fileUri = "fedora://"+fid+"/"+dsid;
            String filename = (res.getFile() != null ? res.getFile().getName() : fid.replaceAll(".*/",""));

            // file entity, keyed on its flysystem URI; created temporary
            // (status can't be set: core forbids it and flips it to permanent
            // once the media below references the file)
            String fileId;
            JsonNode existingFile = jsonapiOne("file/file", "filter[uri.value]="+encode(fileUri),
                    "file--file", "drupal_internal__fid");
            if (existingFile != null) {
                fileId = existingFile.at("/attributes/drupal_internal__fid").asText();
                logger.debug("Found Drupal file["+fileId+"] for URI["+fileUri+"]");
            } else {
                ObjectNode file = MAPPER.createObjectNode();
                file.set("uri", values(fileUri));
                file.set("filename", values(filename));
                file.set("filemime", values(mime));
                // Drupal cannot always stat the fedora:// stream wrapper when
                // saving an externally stored file. The persisted resource is
                // local to DoorKeeper, so send its authoritative byte count.
                file.set("filesize", MAPPER.createArrayNode().add(
                        MAPPER.createObjectNode().put("value", Files.size(res.getPath()))));
                JsonNode created = apiCall("POST", server+"/entity/file?_format=json", file);
                fileId = created.at("/fid/0/value").asText();
                context.registerRollbackEvent(this, "drupal file creation", "fid", fileId, "uri", fileUri);
                logger.info("Created Drupal file["+fileId+"] for URI["+fileUri+"]");
            }

            // media entity, keyed on the node it belongs to and the file name
            ObjectNode media = MAPPER.createObjectNode();
            media.set("bundle", targets("target_id", mapping.mediaBundle()));
            media.set("name", values(filename));
            media.set("field_media_of", targets("target_id", node.nid()));
            media.set("field_media_use", targets("target_id", termId(mediaUseVocabulary, mapping.mediaUse()).tid()));
            media.set("field_fid", values(mediaFid));
            media.set(mapping.sourceField(), targets("target_id", fileId));

            JsonNode existingMedia = jsonapiOne("media/"+mapping.mediaBundle(),
                    "filter[field_fid]="+encode(mediaFid),
                    "media--"+mapping.mediaBundle(), "drupal_internal__mid");
            if (existingMedia != null) {
                String mid = existingMedia.at("/attributes/drupal_internal__mid").asText();
                apiCall("PATCH", server+"/media/"+mid+"?_format=json", media);
                logger.info("Updated Drupal media["+mid+"]["+mapping.mediaBundle()+"] for resource PID["+pidStr+"]");
            } else {
                JsonNode created = apiCall("POST", server+"/entity/media?_format=json", media);
                String mid = created.at("/mid/0/value").asText();
                context.registerRollbackEvent(this, "drupal media creation", "mid", mid, "pid", pidStr);
                logger.info("Created Drupal media["+mid+"]["+mapping.mediaBundle()+"] file["+fileId+"] node["+node.nid()+"] for resource PID["+pidStr+"]");
            }
        } catch (DepositException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new DepositException("Syncing resource["+res+"] to Drupal failed!", ex);
        }
    }

    /** Determine whether the SIP's CMDI profile is configured as a collection profile. */
    protected boolean isCollectionSIP(SIPInterface sip) {
        try {
            String profile = cmdiProfile(Saxon.wrapNode(sip.getRecord()));
            boolean collection = isCollectionProfile(profile);
            logger.debug("CMDI profile["+profile+"] model["+(collection ? collectionModel : sipModel)+"]");
            return collection;
        } catch (Exception ex) {
            logger.warn("Couldn't determine the SIP's CMDI profile; using model["+sipModel+"]", ex);
            return false;
        }
    }

    protected String cmdiProfile(XdmNode cmd) throws Exception {
        return Saxon.xpath2string(cmd,
                "normalize-space(/cmd:CMD/cmd:Header/cmd:MdProfile)", null, Global.NAMESPACES);
    }

    protected boolean isCollectionProfile(String profile) {
        return profile != null && collectionProfiles.contains(profile);
    }

    /** Prefer the DC title written by FedoraInteract in this deposit. */
    protected String resolveTitle(Context context, URI fid, String fallback, String suppliedTitle) {
        if (suppliedTitle != null && !suppliedTitle.isBlank())
            return suppliedTitle;
        Object cached = context.getFromMemory(titleMemoryKey(fid.toString()));
        if (cached instanceof String title && !title.isBlank())
            return title;
        return fetchTitle(fid, fallback);
    }

    /**
     * The object's DC title from Fedora (written by cmd2fox at ingest, the
     * source of truth for node titles across all CMDI profiles); falls back
     * to the FID's local name.
     */
    protected String fetchTitle(URI fid, String fallback) {
        URI cleanFid;
        try {
            cleanFid = new URI(fid.toString().replaceAll("#.*",""));
            XdmNode dc = getXMLDataStream(cleanFid, "DC");
            String title = dc == null ? null
                    : Saxon.xpath2string(dc, "normalize-space((//dc:title)[1])", null, Global.NAMESPACES);
            if (title != null && !title.isEmpty())
                return title;

            XdmNode info = fcrepo(cleanFid);
            title = Saxon.xpath2string(info, "normalize-space((//dc:title)[1])", null, Global.NAMESPACES);
            if (title != null && !title.isEmpty())
                return title;
        } catch (Exception ex) {
            logger.warn("Couldn't fetch a title for ["+fid+"]; falling back to the FID", ex);
        }
        return fallback.replaceAll(".*/","");
    }

    /**
     * Look up a taxonomy term by name (cached for the process lifetime).
     */
    protected TermRef termId(String vocabulary, String name) throws DepositException {
        TermKey key = new TermKey(server, vocabulary, name);
        TermRef term = TERM_CACHE.get(key);
        if (term != null)
            return term;

        // Serialize first lookups so concurrent deposits cannot fetch the same
        // term repeatedly. Missing terms and failed requests are never cached.
        synchronized (TERM_CACHE) {
            term = TERM_CACHE.get(key);
            if (term != null)
                return term;
            JsonNode result = jsonapiOne("taxonomy_term/"+vocabulary, "filter[name]="+encode(name),
                    "taxonomy_term--"+vocabulary, "drupal_internal__tid");
            if (result == null)
                throw new DepositException("Taxonomy term["+name+"] doesn't exist in vocabulary["+vocabulary+"]!");
            String tid = result.at("/attributes/drupal_internal__tid").asText();
            String uuid = result.at("/id").asText();
            if (tid.isBlank() || uuid.isBlank())
                throw new DepositException("Taxonomy term["+name+"] in vocabulary["+vocabulary+"] has no TID or UUID!");
            term = new TermRef(tid, uuid);
            TERM_CACHE.put(key, term);
        }
        return term;
    }

    /**
     * First match wins: exact mimetype, then type wildcard (e.g. image/*), then *.
     */
    protected MimeMapping lookupMapping(Map<String,MimeMapping> mimeMap, String mime) {
        MimeMapping mapping = mimeMap.get(mime);
        if (mapping == null)
            mapping = mimeMap.get(mime.replaceAll("/.*","/*"));
        if (mapping == null)
            mapping = mimeMap.get("*");
        if (mapping == null) {
            logger.warn("No mimetype mapping for ["+mime+"] and no * fallback; using the generic file media type");
            mapping = new MimeMapping("Binary", "file", "Original File", "field_media_file");
        }
        return mapping;
    }

    protected Map<String,MimeMapping> loadMimeMap() throws DepositException {
        String path = getParameter("mimeMapping", getParameter("path", null));
        if (path == null || path.isEmpty())
            throw new DepositException("No mimetype mapping has been specified! Use the mimeMapping parameter.");
        Map<String,MimeMapping> map = new HashMap<>();
        try (BufferedReader br = new BufferedReader(new FileReader(new File(path)))) {
            String line;
            while ((line = br.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#"))
                    continue;
                String[] parts = line.split(";", -1);
                if (parts.length < 7) {
                    logger.warn("Skipping malformed mimetype mapping line["+line+"]");
                    continue;
                }
                String mime = parts[0].trim();
                if (map.containsKey(mime)) {
                    logger.warn("Duplicate mimetype mapping for ["+mime+"]; keeping the first one");
                    continue;
                }
                map.put(mime, new MimeMapping(parts[2].trim(), parts[3].trim(), parts[4].trim(), parts[6].trim()));
            }
        } catch (IOException ex) {
            throw new DepositException("Couldn't read the mimetype mapping["+path+"]!", ex);
        }
        if (map.isEmpty())
            throw new DepositException("The mimetype mapping["+path+"] is empty!");
        return map;
    }

    protected XMLConfiguration loadDrupalConfig() throws DepositException {
        try {
            String drupal = this.getParameter("drupalConfig");
            if (drupal == null)
                throw new DepositException("No Drupal configuration has been specified! Use the drupalConfig parameter.");
            File config = new File(drupal);
            if (!config.isFile() || !config.canRead())
                throw new DepositException("The Drupal configuration["+drupal+"] can't be read!");

            XMLConfiguration xConfig = new XMLConfiguration(config);
            server = xConfig.getString("server");
            if (server == null || server.isEmpty())
                throw new DepositException("The Drupal configuration["+drupal+"] doesn't specify a server!");
            server = server.replaceAll("/+$","");

            String user = xConfig.getString("userName");
            String pass = readSecret(xConfig, "userPass", "userPassFile");
            if (user == null || user.isEmpty() || pass == null || pass.isEmpty())
                throw new DepositException("The Drupal configuration["+drupal+"] doesn't specify userName/userPass!");
            authorization = "Basic " + Base64.getEncoder().encodeToString((user+":"+pass).getBytes(StandardCharsets.UTF_8));
            authUser = user;
            String configuredMode = System.getenv("DOORKEEPER_DRUPAL_AUTH_MODE");
            authMode = (configuredMode == null || configuredMode.isBlank()
                    ? xConfig.getString("authMode", "basic") : configuredMode).trim().toLowerCase(java.util.Locale.ROOT);
            if (!authMode.equals("basic") && !authMode.equals("jwt"))
                throw new DepositException("Unsupported Drupal authMode["+authMode+"] (expected basic or jwt)");

            int connectSeconds = xConfig.getInt("connectTimeoutSeconds", 10);
            int requestSeconds = xConfig.getInt("requestTimeoutSeconds", 120);
            if (connectSeconds <= 0 || requestSeconds <= 0)
                throw new DepositException("Drupal connectTimeoutSeconds and requestTimeoutSeconds must be positive");
            requestTimeout = Duration.ofSeconds(requestSeconds);
            HttpClient.Builder builder = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                    .connectTimeout(Duration.ofSeconds(connectSeconds));
            if (xConfig.getBoolean("trustAll", false))
                throw new DepositException("Drupal trustAll is no longer supported; use internal HTTP or a trusted TLS certificate");
            http = builder.build();

            nodeBundle = xConfig.getString("nodeBundle", nodeBundle);
            modelVocabulary = xConfig.getString("modelVocabulary", modelVocabulary);
            mediaUseVocabulary = xConfig.getString("mediaUseVocabulary", mediaUseVocabulary);
            sipModel = xConfig.getString("sipModel", sipModel);
            collectionModel = xConfig.getString("collectionModel", collectionModel);
            collectionProfiles.clear();
            for (Object configured : xConfig.getList("collectionProfile")) {
                for (String profile : configured.toString().split(",")) {
                    if (!profile.isBlank())
                        collectionProfiles.add(profile.trim());
                }
            }
            return xConfig;
        } catch (DepositException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new DepositException("Loading the Drupal configuration failed!", ex);
        }
    }

    /**
     * JSON:API collection GET returning the first matching resource, or null.
     */
    protected JsonNode jsonapiOne(String resource, String query, String resourceType, String fields) throws DepositException {
        String url = sparseFields(server+"/jsonapi/"+resource+"?"+query+"&page[limit]=2",
                resourceType, fields);
        JsonNode result = apiCall("GET", url, null);
        JsonNode data = result.get("data");
        if (data == null || !data.isArray() || data.isEmpty())
            return null;
        if (data.size() > 1)
            logger.warn("Multiple Drupal ["+resource+"] matches for ["+query+"]; using the first one");
        return data.get(0);
    }

    /**
     * Limit JSON:API response normalization to the identifiers DrupalSync
     * actually consumes. Islandora objects have many fields and relationships;
     * serializing their complete representation can dominate ingest time even
     * though JSON:API always includes the resource UUID separately.
     */
    protected static String sparseFields(String url, String resourceType, String fields) {
        return url + (url.contains("?") ? "&" : "?")
                + "fields["+resourceType+"]="+encode(fields);
    }

    protected JsonNode apiCall(String method, String url, ObjectNode body) throws DepositException {
        try {
            String payload = body == null ? null : MAPPER.writeValueAsString(body);
            String bearer = authMode.equals("jwt") ? token().value() : null;
            HttpResponse<String> response = sendDrupal(method, url, payload, bearer);
            if (bearer != null && response.statusCode() == 401) {
                // A revoked or unexpectedly expired token gets one fresh attempt.
                TOKEN_CACHE.remove(new AuthKey(server, authUser), new CachedToken(bearer, tokenExpiry(bearer)));
                response = sendDrupal(method, url, payload, token().value());
            }
            if (response.statusCode() < 200 || response.statusCode() >= 300)
                throw new DepositException("Unexpected status["+response.statusCode()+"] from Drupal "+method+"["+url+"]: "
                        + excerpt(response.body()));
            return (response.body()==null || response.body().isEmpty() ? MAPPER.createObjectNode() : MAPPER.readTree(response.body()));
        } catch (DepositException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new DepositException("Drupal "+method+"["+url+"] failed!", ex);
        }
    }

    private HttpResponse<String> sendDrupal(String method, String url, String payload, String bearer) throws IOException, InterruptedException {
        HttpRequest.Builder req = HttpRequest.newBuilder().uri(URI.create(url)).timeout(requestTimeout)
                .header("Authorization", bearer == null ? authorization : "Bearer " + bearer);
        if (payload != null)
            req.header("Content-Type", url.contains("/jsonapi/") ? "application/vnd.api+json" : "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofString(payload));
        else
            req.method(method, HttpRequest.BodyPublishers.noBody());
        return sendWithDeadline(req.build());
    }

    // Bound the entire body read, including servers that stall after sending headers.
    private HttpResponse<String> sendWithDeadline(HttpRequest request) throws IOException, InterruptedException {
        var pending = http.sendAsync(request, HttpResponse.BodyHandlers.ofString());
        try {
            return pending.get(request.timeout().orElseThrow().toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException ex) {
            pending.cancel(true);
            throw new HttpTimeoutException("Drupal response timed out for " + request.uri());
        } catch (InterruptedException ex) {
            pending.cancel(true);
            Thread.currentThread().interrupt();
            throw ex;
        } catch (ExecutionException ex) {
            if (ex.getCause() instanceof IOException io) throw io;
            throw new IOException("Drupal request failed", ex.getCause());
        }
    }

    private CachedToken token() throws Exception {
        AuthKey key = new AuthKey(server, authUser);
        CachedToken cached = TOKEN_CACHE.get(key);
        long now = java.time.Instant.now().getEpochSecond();
        if (cached != null && cached.expiresAt() > now + TOKEN_REFRESH_MARGIN_SECONDS)
            return cached;
        synchronized (TOKEN_CACHE) {
            cached = TOKEN_CACHE.get(key);
            now = java.time.Instant.now().getEpochSecond();
            if (cached != null && cached.expiresAt() > now + TOKEN_REFRESH_MARGIN_SECONDS)
                return cached;
            HttpRequest request = HttpRequest.newBuilder().uri(URI.create(server + "/jwt/token"))
                    .timeout(Duration.ofSeconds(15)).header("Authorization", authorization).GET().build();
            HttpResponse<String> response = sendWithDeadline(request);
            if (response.statusCode() < 200 || response.statusCode() >= 300)
                throw new DepositException("Drupal JWT issuance returned HTTP " + response.statusCode());
            String value = MAPPER.readTree(response.body()).path("token").asText();
            long expiresAt = tokenExpiry(value);
            if (expiresAt <= now + TOKEN_REFRESH_MARGIN_SECONDS)
                throw new DepositException("Drupal issued a JWT without a usable exp claim");
            cached = new CachedToken(value, expiresAt);
            TOKEN_CACHE.put(key, cached);
            return cached;
        }
    }

    private static long tokenExpiry(String jwt) throws IOException {
        String[] parts = jwt.split("\\.");
        if (parts.length < 2)
            throw new IOException("Drupal JWT has no payload");
        byte[] payload = Base64.getUrlDecoder().decode(parts[1]);
        JsonNode exp = MAPPER.readTree(payload).path("exp");
        if (!exp.canConvertToLong())
            throw new IOException("Drupal JWT has no numeric exp claim");
        return exp.asLong();
    }

    @Override
    public void rollback(Context context, List<XdmItem> events) {
        if (events.isEmpty())
            return;
        try {
            loadDrupalConfig();
        } catch (DepositException ex) {
            logger.error("rollback action["+this.getName()+"] couldn't load the Drupal configuration!", ex);
            return;
        }
        // reverse order: media before files before nodes
        for (ListIterator<XdmItem> iter = events.listIterator(events.size()); iter.hasPrevious();) {
            XdmItem event = iter.previous();
            try {
                String tpe = Saxon.xpath2string(event, "@type");
                String path = null;
                if (tpe.equals("drupal media creation"))
                    path = "/media/"+Saxon.xpath2string(event, "param[@name='mid']/@value");
                else if (tpe.equals("drupal file creation"))
                    path = "/entity/file/"+Saxon.xpath2string(event, "param[@name='fid']/@value");
                else if (tpe.equals("drupal node creation"))
                    path = "/node/"+Saxon.xpath2string(event, "param[@name='nid']/@value");
                else {
                    logger.error("rollback action["+this.getName()+"] unknown event["+tpe+"]!");
                    continue;
                }
                apiCall("DELETE", server+path+"?_format=json", null);
                logger.debug("rollback action["+this.getName()+"] event["+tpe+"] deleted ["+path+"]");
            } catch (Exception ex) {
                logger.error("rollback action["+this.getName()+"] event["+event+"] failed!", ex);
            }
        }
    }

    /**
     * Normalize a PID to the hdl:prefix/uuid form (informational; no longer
     * stored on Drupal — nodes are keyed on field_fid instead).
     */
    protected static String pidToHdl(URI pid) {
        if (pid == null)
            return "NONE";
        return pid.toString().replaceAll("^http(s?)://hdl.handle.net/","hdl:");
    }

    protected static ArrayNode values(String value) {
        return MAPPER.createArrayNode().add(MAPPER.createObjectNode().put("value", value));
    }

    protected static ArrayNode targets(String key, String id) {
        return MAPPER.createArrayNode().add(MAPPER.createObjectNode().put(key, id));
    }

    protected static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    protected static String excerpt(String body) {
        if (body == null)
            return "";
        return (body.length() > 500 ? body.substring(0, 500)+"..." : body);
    }
}
