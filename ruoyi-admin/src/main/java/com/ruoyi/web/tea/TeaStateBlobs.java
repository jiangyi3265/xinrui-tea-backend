package com.ruoyi.web.tea;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.TextNode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;

/** Immutable private images kept outside the frequently rewritten transaction document. */
final class TeaStateBlobs {
    static final String MARKER = "__tea_inline_image_v1__";

    static String digest(String text) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
    }

    static Object pack(JdbcTemplate jdbc, Object value) throws Exception {
        Map<String,String> images = new LinkedHashMap<>();
        Object packed = packValue(value, images);
        if (!images.isEmpty()) {
            List<Object[]> rows = new ArrayList<>();
            images.forEach((key, image) -> rows.add(new Object[]{key, image}));
            // Same transaction as the state patch: failed orders leave neither
            // new image records nor dangling references. Existing images stay immutable.
            jdbc.batchUpdate("INSERT IGNORE INTO tea_business_blob(sha256,data_url) VALUES(?,?)", rows);
        }
        return packed;
    }

    private static Object packValue(Object value, Map<String,String> images) throws Exception {
        if (value instanceof String) {
            String text = (String) value;
            if (text.length() >= 1024 && text.startsWith("data:image/") && text.indexOf(";base64,") > 0) {
                String key = digest(text);
                images.putIfAbsent(key, text);
                return Map.of(MARKER, key);
            }
        } else if (value instanceof Map) {
            Map<?,?> source = (Map<?,?>) value;
            // References can only be made by this storage layer, never by a client.
            if (source.containsKey(MARKER) || source.containsKey(TeaStateDocuments.MARKER)) throw new IllegalArgumentException("Reserved storage reference");
            Map<String,Object> copy = new LinkedHashMap<>();
            for (Map.Entry<?,?> entry : source.entrySet()) copy.put((String) entry.getKey(), packValue(entry.getValue(), images));
            return copy;
        } else if (value instanceof List) {
            List<Object> copy = new ArrayList<>();
            for (Object item : (List<?>) value) copy.add(packValue(item, images));
            return copy;
        }
        return value;
    }

    static String inflate(JdbcTemplate jdbc, ObjectMapper json, String raw) throws Exception {
        return inflate(jdbc,json,raw,false);
    }

    static String inflate(JdbcTemplate jdbc, ObjectMapper json, String raw, boolean locking) throws Exception {
        if (!raw.contains(MARKER)) return raw; // Existing databases remain readable.
        JsonNode root = json.readTree(raw);
        Set<String> keys = new LinkedHashSet<>();
        collect(root, keys);
        if (keys.isEmpty()) return raw;
        Map<String,String> images = new HashMap<>();
        List<String> ordered = new ArrayList<>(keys);
        for (int start=0; start<ordered.size(); start+=100) {
            List<String> batch = ordered.subList(start, Math.min(start+100,ordered.size()));
            String placeholders = String.join(",", Collections.nCopies(batch.size(), "?"));
            for (Map<String,Object> row : jdbc.queryForList("SELECT sha256,data_url FROM tea_business_blob WHERE sha256 IN ("+placeholders+")"+(locking?" FOR UPDATE":""), batch.toArray())) {
                String key = (String) row.get("sha256"), text = (String) row.get("data_url");
                if (!digest(text).equals(key)) throw new IllegalStateException("Image snapshot checksum mismatch");
                images.put(key, text);
            }
        }
        if (images.size() != keys.size()) throw new IllegalStateException("Image snapshot is incomplete");
        return json.writeValueAsString(expand(root, images));
    }

    private static void collect(JsonNode node, Set<String> keys) {
        if (node.isObject() && node.has(MARKER)) {
            String key = node.path(MARKER).asText();
            if (node.size()!=1 || !key.matches("[a-f0-9]{64}")) throw new IllegalStateException("Invalid stored image reference");
            keys.add(key);
        } else if (node.isContainerNode()) for (JsonNode child : node) collect(child, keys);
    }

    private static JsonNode expand(JsonNode node, Map<String,String> images) {
        if (node.isObject()) {
            if (node.has(MARKER)) return TextNode.valueOf(images.get(node.path(MARKER).asText()));
            ObjectNode object = (ObjectNode) node;
            List<String> fields = new ArrayList<>(); object.fieldNames().forEachRemaining(fields::add);
            for (String field : fields) object.set(field, expand(object.get(field), images));
        } else if (node.isArray()) {
            ArrayNode array = (ArrayNode) node;
            for (int i=0;i<array.size();i++) array.set(i, expand(array.get(i), images));
        }
        return node;
    }
}
