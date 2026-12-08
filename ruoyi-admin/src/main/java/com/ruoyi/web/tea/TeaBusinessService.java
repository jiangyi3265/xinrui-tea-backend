package com.ruoyi.web.tea;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.util.RawValue;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import javax.annotation.PostConstruct;
import com.ruoyi.common.core.redis.RedisCache;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.web.client.RestTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * RuoYi owns authentication and the only persistent state. A private, stateless
 * compatibility engine preserves the recovered H5 contracts. A row lock covers
 * calculation, inventory, ledger and commit as one transaction.
 */
@Service
public class TeaBusinessService {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final RestTemplate engine;
    private final RedisCache redis;
    private final java.util.NavigableMap<Long, StateSnapshot> snapshots = new java.util.TreeMap<>();
    private final Object snapshotLoadLock = new Object();
    private final Object engineRefillLock = new Object();
    // Must match engine read-routes.mjs. Only these projections may bypass the
    // write lock; never infer safety from HTTP method or a client parameter.
    private static final java.util.Set<String> SNAPSHOT_READS = java.util.Set.of(
        "/index/getHomeBootstrap", "/index/getLoginPageInfo", "/goods/getHallBootstrap", "/goods/checkGrabEntry",
        "/goods/getLootList", "/loodgoods/getCategoryGoodsList", "/goods/getPurchaseNum",
        "/category/getCategoryGoodsList", "/goods/getCategory",
        "/index/close_consignment", "/index/getSubscribeSetting",
        "/index/getStoreInfo", "/index/getBannerList", "/index/getNavLists",
        "/notice/getNotice",
        "/index/getShareInfo", "/member/getNotice", "/certification/getIsRealName",
        "/certification/status", "/team/getTypesList", "/team/getIsCollageList",
        "/score/getScoreShopList", "/member/getMemberDetails", "/member/personProfit",
        "/team/dashboard", "/team/distribution"
    );

    // These exact H5 projections are public, ignore request parameters and
    // have no clock-dependent or member-specific fields. Each result belongs
    // to the precise SQL snapshot observed by the calling transaction.
    private static final java.util.Set<String> PUBLIC_CONTENT = java.util.Set.of(
        "/index/getHomeBootstrap", "/index/getLoginPageInfo", "/index/getShareInfo",
        "/index/getStoreInfo", "/index/getBannerList", "/index/getNavLists",
        "/goods/getCategory", "/notice/getNotice"
    );
    private static final TypeReference<Map<String,Object>> OBJECT_MAP = new TypeReference<Map<String,Object>>() {};
    private static final class PublicReply {
        byte[] encoded;
        boolean oversized;
    }

    private static final class StateSnapshot {
        final long revision;
        volatile String raw;
        final String key;
        final java.util.concurrent.ConcurrentMap<String, PublicReply> publicReplies;
        StateSnapshot(long revision, String raw) throws Exception {
            this.revision = revision;
            this.raw = raw;
            this.publicReplies = new java.util.concurrent.ConcurrentHashMap<>();
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(64);
            for (byte b : hash) hex.append(String.format("%02x", b & 0xff));
            this.key = hex.toString();
        }
        StateSnapshot(long revision, String key, StateSnapshot unchangedPublicContent) {
            this.revision = revision;
            this.key = key;
            this.publicReplies = unchangedPublicContent == null ? new java.util.concurrent.ConcurrentHashMap<>()
                    : unchangedPublicContent.publicReplies;
        }
    }
    @Value("${tea.engine-url:http://127.0.0.1:8091/execute}") private String engineUrl;
    @Value("${tea.engine-secret:}") private String engineSecret;
    @Value("${token.secret:}") private String jwtSecret;

    @PostConstruct
    public void validateSecrets() {
        if (engineSecret.length() < 32 || jwtSecret.length() < 32)
            throw new IllegalStateException("Configure independent TEA_ENGINE_SECRET and JWT_SECRET of at least 32 characters before startup");
        if (engineSecret.equals(jwtSecret))
            throw new IllegalStateException("Engine and administrator JWT must not share a secret");
    }

    public TeaBusinessService(JdbcTemplate jdbc, ObjectMapper json, RedisCache redis) {
        this.jdbc = jdbc;
        this.json = json;
        this.redis = redis;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(2000);
        factory.setReadTimeout(15000);
        engine = new RestTemplate(factory);
    }

    // Security metadata is tiny. Skip unrelated voucher images instead of
    // materializing the entire state again just to inspect one top-level field.
    private JsonNode stateField(String raw, String field) throws Exception {
        try (JsonParser parser = json.getFactory().createParser(raw)) {
            if (parser.nextToken() != JsonToken.START_OBJECT) throw new IllegalStateException("Invalid state");
            while (parser.nextToken() != JsonToken.END_OBJECT) {
                String name = parser.getCurrentName();
                parser.nextToken();
                if (field.equals(name)) return json.readTree(parser);
                parser.skipChildren();
            }
        }
        return json.createObjectNode();
    }

    private static final class TransactionState {
        StateSnapshot pending;
        TeaLoginBatch batch;
        StateSnapshot locked;
        Map<String,LoginCounter> loginCounters;
    }

    private static final class LoginCounter {
        boolean resetOnCommit;
    }

    // Failed-password counters live in Redis and must survive an unrelated SQL
    // rollback. A counter reset, however, requires a committed successful login.
    // This connection-level lock spans the short interval between SQL commit and
    // resetting Redis. Other application instances use the same MySQL lock
    // before changing that phone's counter. Ordinary successful logins acquire none.
    private LoginCounter guardLoginCounter(TransactionState tx,String key) {
        if (tx.loginCounters==null) tx.loginCounters=new java.util.HashMap<>();
        LoginCounter present=tx.loginCounters.get(key);
        if (present!=null) return present;
        javax.sql.DataSource source=java.util.Objects.requireNonNull(jdbc.getDataSource());
        java.sql.Connection connection=org.springframework.jdbc.datasource.DataSourceUtils.getConnection(source);
        LoginCounter counter=new LoginCounter();
        try {
            if (!Integer.valueOf(1).equals(jdbc.queryForObject("SELECT GET_LOCK(?,3)",Integer.class,key)))
                throw new IllegalStateException("Login counter is busy");
            try {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override public void afterCommit() { if (counter.resetOnCommit) redis.deleteObject(key); }
                    @Override public void afterCompletion(int status) { releaseLoginCounter(connection,key); }
                });
            } catch (RuntimeException e) {
                releaseLoginCounter(connection,key);
                throw e;
            }
            tx.loginCounters.put(key,counter);
        } finally {
            org.springframework.jdbc.datasource.DataSourceUtils.releaseConnection(connection,source);
        }
        return counter;
    }

    private static void releaseLoginCounter(java.sql.Connection connection,String key) {
        try (java.sql.PreparedStatement st=connection.prepareStatement("SELECT RELEASE_LOCK(?)")) {
            st.setString(1,key);
            try (java.sql.ResultSet rs=st.executeQuery()) {
                if (rs.next() && rs.getInt(1)==1) return;
            }
        } catch (java.sql.SQLException failed) {
            // A borrowed MySQL connection must never return to the pool with an uncertain lock.
            try { connection.abort(Runnable::run); } catch (java.sql.SQLException abortFailed) { failed.addSuppressed(abortFailed); }
            throw new IllegalStateException("Could not release login counter lock",failed);
        }
    }

    private TransactionState transactionState() {
        if (!TransactionSynchronizationManager.isActualTransactionActive() || !TransactionSynchronizationManager.isSynchronizationActive())
            throw new IllegalStateException("State execution requires a transaction");
        TransactionState existing = (TransactionState) TransactionSynchronizationManager.getResource(this);
        if (existing != null) return existing;
        TransactionState context = new TransactionState();
        TransactionSynchronizationManager.bindResource(this, context);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void suspend() { TransactionSynchronizationManager.unbindResource(TeaBusinessService.this); }
            @Override public void resume() { TransactionSynchronizationManager.bindResource(TeaBusinessService.this, context); }
            @Override public void afterCommit() {
                if (context.pending != null) synchronized (snapshotLoadLock) {
                    snapshots.put(context.pending.revision, context.pending);
                    while (snapshots.size() > 3) snapshots.pollFirstEntry();
                }
            }
            @Override public void afterCompletion(int status) {
                if (TransactionSynchronizationManager.getResource(TeaBusinessService.this) == context)
                    TransactionSynchronizationManager.unbindResource(TeaBusinessService.this);
            }
        });
        return context;
    }

    private String loadRaw(long revision, boolean readOnly) throws Exception {
        // Locking reads must use the latest locked row, even if an earlier
        // projection in this transaction established an older MVCC snapshot.
        String stored = jdbc.queryForObject("SELECT state_json FROM tea_business_state WHERE id=1 AND revision=?" + (readOnly ? "" : " FOR UPDATE"), String.class, revision);
        return TeaStateBlobs.inflate(jdbc, json, TeaStateDocuments.inflate(jdbc,json,stored,!readOnly), !readOnly);
    }

    private static String publishedKey(long revision, String stamp) {
        String prefix = revision + ":";
        if (stamp == null || !stamp.startsWith(prefix)) return null;
        String key = stamp.substring(prefix.length());
        if (!key.matches("[a-f0-9]{64}")) throw new IllegalStateException("Invalid committed engine key");
        return key;
    }

    private StateSnapshot committedSnapshot(long revision, String stamp, boolean readOnly, TransactionState context) throws Exception {
        if (context.pending != null && context.pending.revision == revision) return context.pending;
        // The output key commits atomically with SQL state. A queued writer may
        // acquire the row before the previous JVM afterCommit callback runs;
        // reading this durable key avoids an unnecessary full-state reload.
        String committedKey = publishedKey(revision, stamp);
        // A cold cache must not make every browser request fetch and hash the
        // same multi-megabyte JSON. Keep each read in its caller's DB snapshot.
        synchronized (snapshotLoadLock) {
            StateSnapshot current = snapshots.get(revision);
            if (current == null) {
                current = committedKey==null ? new StateSnapshot(revision, loadRaw(revision, readOnly)) : new StateSnapshot(revision,committedKey,null);
                snapshots.put(revision, current);
                while (snapshots.size() > 3) snapshots.pollFirstEntry();
            }
            return current;
        }
    }

    private String snapshotRaw(StateSnapshot current, boolean readOnly) throws Exception {
        synchronized (current) {
            if (current.raw == null) current.raw = loadRaw(current.revision, readOnly);
            return current.raw;
        }
    }

    private Map<String, Object> callEngine(Map<String, Object> request, HttpHeaders headers) throws Exception {
        byte[] response = engine.postForObject(engineUrl, new HttpEntity<>(json.writeValueAsBytes(request), headers), byte[].class);
        return json.readValue(response, OBJECT_MAP);
    }

    private String attemptKey(String purpose, String subject) throws java.security.NoSuchAlgorithmException {
        byte[] hash = MessageDigest.getInstance("SHA-256").digest((engineSecret + ":" + purpose + ":" + subject).getBytes(StandardCharsets.UTF_8));
        return "tea:attempts:" + java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(hash);
    }

    private HttpHeaders engineHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Tea-Engine-Secret", engineSecret);
        return headers;
    }

    private Map<String,Object> throttleDenial(String key) {
        Number count = redis.getCacheObject(key);
        if (count == null || count.intValue() < 5) return null;
        long seconds = redis.getExpire(key);
        if (seconds == -2) return null;
        return Map.of("code", 0, "data", java.util.Collections.emptyMap(), "msg",
                "验证尝试过多，请在" + (seconds < 0 ? 600 : Math.max(1, seconds)) + "秒后重试");
    }

    // No transaction, JDBC connection, or write lock spans the password KDF.
    // A proof is opaque to Java and never appears in the HTTP member API.
    public String prepareLogin(Map<String,Object> params) throws Exception {
        if (throttleDenial(attemptKey("login", String.valueOf(params.get("phone")))) != null) return null;
        String key = jdbc.queryForObject("SELECT revision,engine_snapshot FROM tea_business_state WHERE id=1",
                (rs, index) -> publishedKey(rs.getLong(1), rs.getString(2)));
        if (key == null) return null;
        Map<String,Object> reply = callEngine(Map.of("route", "/member/accountLogin", "method", "POST",
                "stateProtocol", 4, "stateKey", key, "loginPhase", "prepare", "params", params), engineHeaders());
        if (Boolean.TRUE.equals(reply.get("stateRequired"))) return null;
        Object proof = reply.get("loginProof");
        if (!(proof instanceof String) || ((String)proof).isEmpty() || ((String)proof).length() > 1024)
            throw new IllegalStateException("Invalid engine login preparation");
        return (String)proof;
    }

    @Transactional(timeout = 25, rollbackFor = Exception.class, isolation = Isolation.REPEATABLE_READ)
    public Map<String, Object> execute(String route, Map<String, Object> params,
            String token, String method, Map<String, Object> actor) throws Exception {
        return dispatch(route, params, token, method, actor, null);
    }

    @Transactional(timeout = 25, rollbackFor = Exception.class, isolation = Isolation.REPEATABLE_READ)
    public Map<String,Object> commitLogin(Map<String,Object> params, String token, String proof) throws Exception {
        return dispatch("/member/accountLogin", params, token, "POST", null, proof);
    }

    @Transactional(timeout = 25, rollbackFor = Exception.class, isolation = Isolation.REPEATABLE_READ)
    public java.util.List<Map<String,Object>> commitLoginGroup(java.util.List<TeaLoginBatch.Credentials> requests) throws Exception {
        if (requests.isEmpty() || requests.size()>TeaLoginBatch.MAX) throw new IllegalArgumentException("Invalid login group");
        java.util.Set<String> keys=new java.util.HashSet<>();
        for (TeaLoginBatch.Credentials r:requests)
            if (!keys.add(attemptKey("login",String.valueOf(r.params.get("phone"))))) throw new TeaLoginBatch.IndividualTransactions();
        TransactionState transaction=transactionState();
        Map.Entry<Long,String> row=jdbc.queryForObject("SELECT revision,engine_snapshot FROM tea_business_state WHERE id=1 FOR UPDATE",
                (rs,index)->new java.util.AbstractMap.SimpleImmutableEntry<>(rs.getLong(1),rs.getString(2)));
        // Decide before consuming proofs, touching counters or issuing tokens.
        for (String key:keys) if (redis.getCacheObject(key)!=null) throw new TeaLoginBatch.IndividualTransactions();
        transaction.locked=committedSnapshot(row.getKey(),row.getValue(),false,transaction);
        transaction.batch=new TeaLoginBatch();
        try {
            java.util.List<Map<String,Object>> results=new java.util.ArrayList<>();
            for (TeaLoginBatch.Credentials r:requests) results.add(dispatch("/member/accountLogin",r.params,r.token,"POST",null,r.proof));
            transaction.batch.flush(jdbc);
            return results;
        } finally {
            transaction.batch=null;
            transaction.locked=null;
        }
    }

    private Map<String,Object> dispatch(String route, Map<String,Object> params, String token, String method,
            Map<String,Object> actor, String loginProof) throws Exception {
        if (engineSecret.length() < 32) throw new IllegalStateException("Tea engine secret is not configured");
        TransactionState transaction = transactionState();
        boolean readOnly = actor == null && ("GET".equals(method) || "POST".equals(method)) && SNAPSHOT_READS.contains(route);
        // Browse reads use one repeatable-read committed snapshot, so revision
        // and JSON cannot come from different commits. Purchases and all other
        // operations retain the atomic row lock through calculation and commit.
        StateSnapshot current;
        if (transaction.batch!=null && transaction.locked!=null) {
            current=transaction.pending!=null ? transaction.pending : transaction.locked;
        } else {
            Map.Entry<Long,String> row = jdbc.queryForObject("SELECT revision,engine_snapshot FROM tea_business_state WHERE id=1" + (readOnly ? "" : " FOR UPDATE"),
                    (rs, index) -> new java.util.AbstractMap.SimpleImmutableEntry<>(rs.getLong(1), rs.getString(2)));
            current=committedSnapshot(row.getKey(),row.getValue(),readOnly,transaction);
            if (transaction.batch!=null) transaction.locked=current;
        }
        if (readOnly && PUBLIC_CONTENT.contains(route)) {
            PublicReply cell = current.publicReplies.computeIfAbsent(route, ignored -> new PublicReply());
            synchronized (cell) {
                if (cell.encoded != null) return json.readValue(cell.encoded, OBJECT_MAP);
                if (!cell.oversized) {
                    Map<String,Object> result = executeAtSnapshot(current, transaction, route, java.util.Collections.emptyMap(), "", method, null, true, null);
                    if (Integer.valueOf(1).equals(result.get("code"))) {
                        byte[] bytes = json.writeValueAsBytes(result);
                        cell.oversized = bytes.length > 512 * 1024;
                        if (!cell.oversized) cell.encoded = bytes;
                    }
                    return result;
                }
            }
            return executeAtSnapshot(current, transaction, route, java.util.Collections.emptyMap(), "", method, null, true, null);
        }
        return executeAtSnapshot(current, transaction, route, params, token, method, actor, readOnly, loginProof);
    }

    private Map<String,Object> executeAtSnapshot(StateSnapshot current, TransactionState transaction, String route,
            Map<String,Object> params, String token, String method, Map<String,Object> actor, boolean readOnly, String loginProof) throws Exception {
        long revision = current.revision;
        boolean tradeReset = "/tea/content/reset-trades".equals(route) && "PUT".equals(method)
                && actor != null && "1".equals(String.valueOf(actor.get("userId")));
        if ("/tea/content/reset-trades".equals(route)) {
            params = new LinkedHashMap<>(params);
            // The client cannot assert that the mandatory database backup exists.
            params.put("backupPrepared", tradeReset);
        }
        String throttleKey = null;
        boolean login = "/member/accountLogin".equals(route) && "POST".equals(method);
        boolean passwordChange = "/member/editPwd".equals(route) && "POST".equals(method);
        LoginCounter loginCounter=null;
        boolean payment = "/member/verificationPayPassword".equals(route)
                || (params.containsKey("pay_password") && ("/pay/balancePay".equals(route) || "/pay/pointsPayment".equals(route) || "/member/toTransfer".equals(route)));
        if (actor == null && (login || payment || passwordChange)) {
            String subject = String.valueOf(params.get("phone"));
            if (!login) {
                String sessions = jdbc.queryForObject("SELECT COALESCE(JSON_EXTRACT(state_json,'$.sessions'),JSON_OBJECT()) FROM tea_business_state WHERE id=1 FOR UPDATE", String.class);
                subject = json.readTree(sessions).path(token == null ? "" : token).path("memberId").asText("unknown");
            }
            throttleKey = attemptKey(login ? "login" : passwordChange ? "password" : "pay", subject);
            Map<String,Object> denied=null;
            if (login) {
                if (transaction.batch==null && redis.getCacheObject(throttleKey)!=null) {
                    loginCounter=guardLoginCounter(transaction,throttleKey);
                    denied=throttleDenial(throttleKey);
                }
            } else denied=throttleDenial(throttleKey);
            if (denied != null) return denied;
        }
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("stateProtocol", 4);
        String nextStateKey = java.util.UUID.randomUUID().toString().replace("-", "") + java.util.UUID.randomUUID().toString().replace("-", "");
        request.put("nextStateKey", nextStateKey);
        request.put("readOnly", readOnly);
        request.put("stateKey", current.key);
        request.put("route", route);
        request.put("params", params);
        request.put("token", token == null ? "" : token);
        request.put("method", method);
        request.put("actor", actor);
        if (loginProof != null) request.put("loginProof", loginProof);
        HttpHeaders headers = engineHeaders();
        Map<String, Object> envelope = callEngine(request, headers);
        if (Boolean.TRUE.equals(envelope.get("stateRequired"))) {
            // A miss does not execute the operation. Recheck after the previous
            // refill finishes, then send at most one large snapshot at a time.
            synchronized (engineRefillLock) {
                envelope = callEngine(request, headers);
                if (Boolean.TRUE.equals(envelope.get("stateRequired"))) {
                    // The engine may restart or evict an uncommitted candidate.
                    // The ongoing SQL transaction must now represent that exact revision.
                    if (transaction.batch!=null) transaction.batch.flush(jdbc);
                    request.put("state", new RawValue(snapshotRaw(current, readOnly)));
                    envelope = callEngine(request, headers);
                }
            }
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> result = (Map<String, Object>) envelope.get("result");
        if (result == null || !Integer.valueOf(4).equals(envelope.get("stateProtocol"))
                || !(envelope.get("stateChanged") instanceof Boolean)
                || (Boolean.TRUE.equals(envelope.get("stateChanged")) && (!(envelope.get("patches") instanceof java.util.List) || !(envelope.get("newVoucherClaims") instanceof Map) || !nextStateKey.equals(envelope.get("nextStateKey")))))
            throw new IllegalStateException("Invalid engine response");
        if (readOnly) {
            if (Boolean.TRUE.equals(envelope.get("stateChanged"))) throw new IllegalStateException("Read projection returned a mutation");
            return result;
        }
        // Engine failures and business rejections must not commit partial state.
        boolean success = Integer.valueOf(actor == null ? 1 : 200).equals(result.get("code"));
        if (throttleKey != null) {
            if (success) {
                if (!login) redis.deleteObject(throttleKey);
                else if (loginCounter!=null) loginCounter.resetOnCommit=true;
            }
            else {
                // Attempts are security state, intentionally not rolled back
                // with a rejected business transaction. Row locking serializes
                // these counters across Java instances.
                if (login) guardLoginCounter(transaction,throttleKey);
                Number attempts = redis.getCacheObject(throttleKey);
                redis.setCacheObject(throttleKey, attempts == null ? 1 : attempts.intValue()+1, 10, TimeUnit.MINUTES);
            }
        }
        if (success && Boolean.TRUE.equals(envelope.get("stateChanged"))) {
            @SuppressWarnings("unchecked")
            Map<String,Object> claims = (Map<String,Object>) envelope.get("newVoucherClaims");
            String stamp = (revision + 1) + ":" + nextStateKey;
            if (transaction.batch!=null) {
                Object data=result.get("data");
                Map<?,?> session=claims.isEmpty()?TeaStatePatches.insertedSession(envelope.get("patches"),data):null;
                if (session!=null) {
                    transaction.batch.append(json,revision,stamp,session,(String)((Map<?,?>)data).get("token"),String.valueOf(envelope.get("subject")));
                    transaction.pending=new StateSnapshot(revision+1,nextStateKey,current);
                    result.remove("loginThrottlePhone");
                    return result;
                }
                transaction.batch.flush(jdbc);
            }
            if (tradeReset) {
                String before = snapshotRaw(current, false);
                String resetId = String.valueOf(params.get("request_id"));
                boolean newReset = true;
                for (JsonNode reset : stateField(before, "transactionResets")) {
                    if (resetId.equals(reset.path("id").asText())) newReset = false;
                }
                if (newReset) {
                    String digest = java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(before.getBytes(StandardCharsets.UTF_8)));
                    String vouchers = json.writeValueAsString(jdbc.queryForList("SELECT sha256,business_owner FROM tea_voucher_claim"));
                    // Backup, voucher reset and state replacement commit atomically; any failure rolls everything back.
                    jdbc.update("INSERT INTO tea_business_reset_backup(reset_id, revision, state_json, voucher_json, snapshot_sha256, created_by) VALUES(?,?,?,?,?,?)",
                            resetId, revision, before, vouchers, digest, String.valueOf(actor.get("userName")));
                    jdbc.update("DELETE FROM tea_voucher_claim");
                }
            }
            for (Map.Entry<String,Object> claim : claims.entrySet()) {
                jdbc.update("INSERT INTO tea_voucher_claim(sha256,business_owner) VALUES(?,?)", claim.getKey(), String.valueOf(claim.getValue()));
            }
            // No full-state response, Java object graph or giant SQL parameter:
            // update only changed fields while preserving the same atomic lock.
            boolean sessionOnly = login && actor == null && claims.isEmpty() && TeaStatePatches.insertLoginSession(
                    jdbc, json, revision, stamp, envelope.get("patches"), result.get("data"));
            if (!sessionOnly) TeaStatePatches.apply(jdbc, json, revision, envelope.get("patches"));
            jdbc.update("INSERT INTO tea_business_audit(revision, actor, route, method) SELECT revision, ?, ?, ? FROM tea_business_state WHERE id=1",
                    String.valueOf(envelope.get("subject")), route, method);
            if (!sessionOnly && jdbc.update("UPDATE tea_business_state SET engine_snapshot=? WHERE id=1 AND revision=?",stamp,revision+1)!=1)
                throw new IllegalStateException("State snapshot publication changed revision");
            // Private to this transaction until afterCommit. Multiple operations
            // in one transaction can reuse it; rollback publishes none of them.
            transaction.pending = new StateSnapshot(revision + 1, nextStateKey, sessionOnly ? current : null);
        }
        Object recoveredPhone = result.remove("loginThrottlePhone");
        if (success && actor != null && "PUT".equals(method) && route.matches("/tea/members/[0-9]+")
                && recoveredPhone instanceof String) {
            String key = attemptKey("login", (String) recoveredPhone);
            if (redis.getCacheObject(key)!=null) guardLoginCounter(transaction,key).resetOnCommit=true;
        }
        return result;
    }
}
