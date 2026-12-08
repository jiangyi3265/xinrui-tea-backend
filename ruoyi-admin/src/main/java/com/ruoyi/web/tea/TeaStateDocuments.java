package com.ruoyi.web.tea;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;

/** Transaction-owned fragments. The root row lock serializes all fragment writes. */
final class TeaStateDocuments {
    static final String MARKER = "__tea_document_v1__";
    static final String SCHEMA = "CREATE TABLE IF NOT EXISTS tea_business_document (id CHAR(32) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,document_json JSON NOT NULL) ENGINE=InnoDB";

    static Object root(JdbcTemplate jdbc, ObjectMapper json, Object value) throws Exception {
        if (!(value instanceof Map)) throw new IllegalArgumentException("Invalid state root");
        Map<String,Object> result = new LinkedHashMap<>();
        for (Map.Entry<?,?> entry : ((Map<?,?>)value).entrySet()) result.put((String)entry.getKey(),at(jdbc,json,List.of(entry.getKey()),entry.getValue()));
        return result;
    }

    static Object at(JdbcTemplate jdbc, ObjectMapper json, List<?> path, Object value) throws Exception {
        if (path.size()==1 && !"sessions".equals(path.get(0))) {
            if (value instanceof Map) return save(jdbc,json,value);
            if (value instanceof List) {
                List<Object> result=new ArrayList<>();
                for (Object item : (List<?>)value) result.add(item instanceof Map || item instanceof List ? save(jdbc,json,item) : item);
                return result;
            }
        } else if (path.size()==2 && path.get(1) instanceof Integer && (value instanceof Map || value instanceof List)) return save(jdbc,json,value);
        return value;
    }

    private static Object save(JdbcTemplate jdbc, ObjectMapper json, Object value) throws Exception {
        String id=UUID.randomUUID().toString().replace("-","");
        jdbc.update("INSERT INTO tea_business_document(id,document_json) VALUES(?,CAST(? AS JSON))",id,json.writeValueAsString(value));
        return Map.of(MARKER,id);
    }

    static String inflate(JdbcTemplate jdbc, ObjectMapper json, String raw, boolean locking) throws Exception {
        if (!raw.contains(MARKER)) return raw;
        JsonNode root=json.readTree(raw);Set<String> ids=new LinkedHashSet<>();collect(root,ids);
        if(ids.isEmpty())return raw;
        Map<String,JsonNode> fragments=new HashMap<>();List<String> ordered=new ArrayList<>(ids);
        for(int start=0;start<ordered.size();start+=200){
            List<String> batch=ordered.subList(start,Math.min(start+200,ordered.size()));
            String sql="SELECT id,document_json FROM tea_business_document WHERE id IN ("+String.join(",",Collections.nCopies(batch.size(),"?"))+")"+(locking?" FOR UPDATE":"");
            for(Map<String,Object> row:jdbc.queryForList(sql,batch.toArray()))fragments.put((String)row.get("id"),json.readTree((String)row.get("document_json")));
        }
        if(fragments.size()!=ids.size())throw new IllegalStateException("Incomplete state documents");
        return json.writeValueAsString(expand(root,fragments));
    }
    private static void collect(JsonNode node,Set<String> ids){
        if(node.isObject()&&node.has(MARKER)){
            String id=node.path(MARKER).asText();
            if(node.size()!=1||!id.matches("[a-f0-9]{32}"))throw new IllegalStateException("Invalid document reference");
            ids.add(id);
        }else if(node.isContainerNode())for(JsonNode child:node)collect(child,ids);
    }
    private static JsonNode expand(JsonNode node,Map<String,JsonNode> fragments){
        if(node.isObject()){
            if(node.has(MARKER))return fragments.get(node.path(MARKER).asText());
            ObjectNode object=(ObjectNode)node;List<String> keys=new ArrayList<>();object.fieldNames().forEachRemaining(keys::add);
            for(String key:keys)object.set(key,expand(object.get(key),fragments));
        }else if(node.isArray()){
            ArrayNode array=(ArrayNode)node;for(int i=0;i<array.size();i++)array.set(i,expand(array.get(i),fragments));
        }
        return node;
    }

    static Map<String,List<Map<String,Object>>> route(JdbcTemplate jdbc,ObjectMapper json,List<?> changes) throws Exception {
        JsonNode root=null;
        Map<String,List<Map<String,Object>>> groups=new LinkedHashMap<>();
        for(Object item:changes){
            if(!(item instanceof Map))throw new IllegalStateException("Invalid patch");
            Map<?,?> source=(Map<?,?>)item;
            if(!(source.get("path") instanceof List))throw new IllegalStateException("Invalid patch path");
            List<?> path=(List<?>)source.get("path");
            // Session tokens are string keys stored inline by at(), including
            // in older unfragmented states. Adding a token never needs to read
            // the catalog or member references to discover a target document.
            boolean inlineSession = "set".equals(source.get("op")) && path.size()==2
                    && "sessions".equals(path.get(0)) && path.get(1) instanceof String;
            if(!inlineSession && root==null)
                root=json.readTree(jdbc.queryForObject("SELECT state_json FROM tea_business_state WHERE id=1 FOR UPDATE",String.class));
            JsonNode node=inlineSession?null:root;int offset=0;String target="";
            while(offset<path.size()){
                if(node!=null&&node.isObject()&&node.has(MARKER)){target=node.path(MARKER).asText();break;}
                Object part=path.get(offset++);
                node=node==null?null:part instanceof Integer?node.get((Integer)part):node.get(String.valueOf(part));
            }
            // Prepend edits the array itself; set/remove at that same path
            // replaces/removes its reference in the parent instead.
            if("prepend".equals(source.get("op"))&&node!=null&&node.isObject()&&node.has(MARKER))target=node.path(MARKER).asText();
            Map<String,Object> patch=new LinkedHashMap<>();source.forEach((k,v)->patch.put((String)k,v));
            if(!target.isEmpty()){
                if(!target.matches("[a-f0-9]{32}"))throw new IllegalStateException("Invalid target document");
                patch.put("path",new ArrayList<>(path.subList(offset,path.size())));
            } else if("set".equals(source.get("op"))&&source.containsKey("value"))patch.put("value",at(jdbc,json,path,source.get("value")));
            else if("prepend".equals(source.get("op"))&&path.size()==1&&source.get("value") instanceof List){
                List<Object> added=new ArrayList<>();
                for(Object value:(List<?>)source.get("value"))added.add(at(jdbc,json,List.of(path.get(0),0),value));
                patch.put("value",added);
            }
            groups.computeIfAbsent(target,k->new ArrayList<>()).add(patch);
        }
        return groups;
    }
}
