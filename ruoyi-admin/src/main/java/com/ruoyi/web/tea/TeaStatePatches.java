package com.ruoyi.web.tea;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;

/** Applies engine changes under TeaBusinessService's existing transaction lock. */
final class TeaStatePatches {
    // A freshly issued login token lives inline in every supported state
    // format. Fold this specific append and its snapshot stamp into one write.
    // Legacy member initialization and all other mutations use apply() below.
    static boolean insertLoginSession(JdbcTemplate jdbc, ObjectMapper json, long revision, String stamp,
            Object changes, Object loginData) throws Exception {
        Map<?,?> session = insertedSession(changes,loginData);
        if (session==null) return false;
        Object token=((Map<?,?>)loginData).get("token");
        String path="$.sessions."+json.writeValueAsString(token);
        int updated=jdbc.update("UPDATE tea_business_state SET state_json=JSON_INSERT(state_json,?,CAST(? AS JSON)),"
                + "revision=revision+1,engine_snapshot=?,updated_at=CURRENT_TIMESTAMP "
                + "WHERE id=1 AND revision=? AND JSON_CONTAINS_PATH(state_json,'one',?)=0",
                path,json.writeValueAsString(session),stamp,revision,path);
        if (updated!=1) throw new IllegalStateException("Login session insertion changed revision or token exists");
        return true;
    }

    static Map<?,?> insertedSession(Object changes,Object loginData) {
        if (!(changes instanceof List) || ((List<?>)changes).size()!=1 || !(loginData instanceof Map)) return null;
        Object item=((List<?>)changes).get(0);
        Object token=((Map<?,?>)loginData).get("token");
        if (!(item instanceof Map) || !(token instanceof String) || !((String)token).matches("[a-f0-9]{64}")) return null;
        Map<?,?> patch=(Map<?,?>)item;
        if (!"set".equals(patch.get("op")) || !List.of("sessions",token).equals(patch.get("path"))
                || !(patch.get("value") instanceof Map)) return null;
        Map<?,?> session=(Map<?,?>)patch.get("value");
        if (session.size()!=2 || !(session.get("memberId") instanceof Number) || !(session.get("expires") instanceof Number))
            return null;
        return session;
    }

    static void apply(JdbcTemplate jdbc, ObjectMapper json, long revision, Object changes) throws Exception {
        if (!(changes instanceof List) || ((List<?>) changes).isEmpty()) throw new IllegalStateException("Missing state patches");
        changes = TeaStateBlobs.pack(jdbc, changes);
        Map<String,List<Map<String,Object>>> groups=TeaStateDocuments.route(jdbc,json,(List<?>)changes);
        for(Map.Entry<String,List<Map<String,Object>>> group:groups.entrySet())
            if(!group.getKey().isEmpty())applyGroup(jdbc,json,revision,group.getValue(),group.getKey());
        applyGroup(jdbc,json,revision,groups.getOrDefault("",List.of()),"");
    }

    private static void applyGroup(JdbcTemplate jdbc,ObjectMapper json,long revision,List<?> changes,String document) throws Exception {
        StringBuilder sets = new StringBuilder(), inserts = new StringBuilder(), removes = new StringBuilder();
        List<Object> setArgs = new ArrayList<>(), insertArgs = new ArrayList<>(), removeArgs = new ArrayList<>();
        for (Object item : (List<?>) changes) {
            if (!(item instanceof Map)) throw new IllegalStateException("Invalid patch");
            Map<?, ?> patch = (Map<?, ?>) item;
            Object segments = patch.get("path");
            if (!(segments instanceof List) || (((List<?>) segments).isEmpty() && (document.isEmpty() || !"prepend".equals(patch.get("op"))))) throw new IllegalStateException("Invalid patch path");
            StringBuilder path = new StringBuilder("$");
            for (Object segment : (List<?>) segments) {
                if (segment instanceof String) path.append('.').append(json.writeValueAsString(segment));
                else if (segment instanceof Integer && ((Integer) segment) >= 0) path.append('[').append(segment).append(']');
                else throw new IllegalStateException("Invalid path segment");
            }
            if ("set".equals(patch.get("op")) && patch.containsKey("value")) {
                sets.append(",?,CAST(? AS JSON)"); setArgs.add(path.toString()); setArgs.add(json.writeValueAsString(patch.get("value")));
            } else if ("prepend".equals(patch.get("op")) && patch.get("value") instanceof List && !((List<?>) patch.get("value")).isEmpty()) {
                List<?> values = (List<?>) patch.get("value");
                for (int i = values.size() - 1; i >= 0; i--) {
                    inserts.append(",?,CAST(? AS JSON)"); insertArgs.add(path.toString() + "[0]"); insertArgs.add(json.writeValueAsString(values.get(i)));
                }
            } else if ("remove".equals(patch.get("op"))) {
                removes.append(",?"); removeArgs.add(path.toString());
            } else throw new IllegalStateException("Invalid patch operation");
        }
        String column=document.isEmpty()?"state_json":"document_json";
        String expression = sets.length() == 0 ? column : "JSON_SET("+column + sets + ")";
        if (inserts.length() > 0) expression = "JSON_ARRAY_INSERT(" + expression + inserts + ")";
        if (removes.length() > 0) expression = "JSON_REMOVE(" + expression + removes + ")";
        setArgs.addAll(insertArgs); setArgs.addAll(removeArgs); setArgs.add(document.isEmpty()?revision:document);
        int updated = jdbc.update(document.isEmpty()?"UPDATE tea_business_state SET state_json=" + expression
                + ",revision=revision+1,updated_at=CURRENT_TIMESTAMP WHERE id=1 AND revision=?":"UPDATE tea_business_document SET document_json="+expression+" WHERE id=?", setArgs.toArray());
        if (updated != 1) throw new IllegalStateException("State revision changed");
    }
}
