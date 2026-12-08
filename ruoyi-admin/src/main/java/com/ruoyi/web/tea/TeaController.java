package com.ruoyi.web.tea;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ruoyi.common.annotation.Anonymous;
import com.ruoyi.common.utils.SecurityUtils;
import com.ruoyi.framework.web.service.PermissionService;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.*;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import javax.annotation.PreDestroy;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import javax.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.context.request.async.DeferredResult;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.multipart.MultipartHttpServletRequest;

@RestController
public class TeaController {
    private static final Logger log = LoggerFactory.getLogger(TeaController.class);
    private final TeaBusinessService business;
    private final PermissionService permission;
    private final ObjectMapper json;
    // Successful logins update the same transactional state row. Keep queued
    // requests outside Tomcat workers and the shared JDBC connection pool.
    private final ThreadPoolExecutor loginWorkers = new ThreadPoolExecutor(6, 6, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(256), work -> new Thread(work, "tea-member-login"));
    // Only the six active workers can enqueue a prepared login. A writer can
    // serve other ready workers in the same transaction without waiting to fill a group.
    private final ReentrantLock loginWriter=new ReentrantLock(true);
    private final ConcurrentLinkedQueue<LoginTicket> preparedLogins=new ConcurrentLinkedQueue<>();
    private static final class LoginTicket {
        final TeaLoginBatch.Credentials credentials;
        final DeferredResult<ResponseEntity<?>> response;
        final long started;
        final CompletableFuture<ResponseEntity<?>> result=new CompletableFuture<>();
        LoginTicket(TeaLoginBatch.Credentials credentials,DeferredResult<ResponseEntity<?>> response,long started) {
            this.credentials=credentials;
            this.response=response;
            this.started=started;
        }
        void complete(ResponseEntity<?> reply) {
            response.setResult(reply);
            result.complete(reply);
        }
    }
    private static final Set<String> MODULES = new HashSet<>(Arrays.asList(
        "dashboard","products","orders","auctions","members","notices","warehouse",
        "settlements","fees","recharges","withdrawals","reports","ledger","bids","content"));

    public TeaController(TeaBusinessService business, PermissionService permission, ObjectMapper json) {
        this.business = business; this.permission = permission; this.json = json;
    }

    @PreDestroy
    public void closeLoginWorkers() {
        loginWorkers.shutdown();
        try {
            if (!loginWorkers.awaitTermination(25, TimeUnit.SECONDS)) loginWorkers.shutdownNow();
        } catch (InterruptedException e) {
            loginWorkers.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    @RequestMapping(value="/admin/tea/**", method={RequestMethod.GET, RequestMethod.POST, RequestMethod.PUT, RequestMethod.DELETE})
    public ResponseEntity<?> admin(HttpServletRequest request) {
        String route = request.getRequestURI().substring(request.getContextPath().length() + "/admin".length());
        String[] parts = route.split("/");
        String module = parts.length > 2 ? parts[2] : "";
        if (!MODULES.contains(module)) return error(404, "管理接口不存在");
        String action = "GET".equals(request.getMethod()) ? "list" : "POST".equals(request.getMethod()) ? "add" : "DELETE".equals(request.getMethod()) ? "remove" : "edit";
        if (!permission.hasPermi("tea:" + module + ":" + action)) return error(403, "没有此业务操作权限");
        Map<String, Object> actor = new LinkedHashMap<>();
        actor.put("userId", SecurityUtils.getUserId());
        actor.put("userName", SecurityUtils.getUsername());
        return dispatch(request, route, actor);
    }

    // Anonymous only to RuoYi's administrator JWT filter. The private engine
    // independently validates the member token on every non-public operation.
    @Anonymous
    @RequestMapping(value="/app/**", method={RequestMethod.GET, RequestMethod.POST, RequestMethod.PUT, RequestMethod.DELETE})
    public ResponseEntity<?> member(HttpServletRequest request) {
        String route = request.getRequestURI().substring(request.getContextPath().length() + "/app".length());
        if (route.startsWith("/_")) return error(404, "接口不存在");
        if ("/upload/image".equals(route) || "/dg/uploadImage".equals(route)) return upload(request);
        return dispatch(request, route, null);
    }

    @Anonymous
    @PostMapping("/app/member/accountLogin")
    public DeferredResult<ResponseEntity<?>> memberLogin(HttpServletRequest request) {
        ResponseEntity<?> busy = ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).header("Retry-After", "2")
                .body(error(503, "登录请求较多，请稍后重试").getBody());
        DeferredResult<ResponseEntity<?>> response = new DeferredResult<>(30000L, busy);
        String route = request.getRequestURI().substring(request.getContextPath().length() + "/app".length());
        if (!"/member/accountLogin".equals(route)) {
            // Preserve the wildcard route's handling of noncanonical paths.
            response.setResult(dispatch(request, route, null));
            return response;
        }
        Map<String,Object> params;
        try { params = parameters(request); }
        catch (Exception e) {
            response.setResult(error(400, "请求参数格式错误"));
            return response;
        }
        // The login business route consumes only these two fields. In
        // particular, do not retain arbitrary extra upload/form data in the queue.
        params.keySet().retainAll(Arrays.asList("phone", "password"));
        String token = request.getHeader("token");
        long started = System.nanoTime();
        Runnable attempt = () -> {
            if (response.isSetOrExpired()) return;
            if (System.nanoTime() - started >= TimeUnit.SECONDS.toNanos(20)) {
                response.setResult(busy);
                return;
            }
            ResponseEntity<?> result = businessResponse(route, "POST", started, () -> {
                String proof = business.prepareLogin(params);
                return commitReady(new LoginTicket(new TeaLoginBatch.Credentials(params,token,proof),response,started),busy);
            });
            response.setResult(result);
        };
        response.onTimeout(() -> { loginWorkers.remove(attempt); response.setResult(busy); });
        response.onError(cause -> { loginWorkers.remove(attempt); response.setErrorResult(cause); });
        response.onCompletion(() -> loginWorkers.remove(attempt));
        try { loginWorkers.execute(attempt); }
        catch (RejectedExecutionException e) { response.setResult(busy); }
        return response;
    }

    private ResponseEntity<?> commitReady(LoginTicket mine,ResponseEntity<?> busy) throws Exception {
        preparedLogins.add(mine);
        while (!mine.result.isDone()) {
            loginWriter.lock();
            try {
                if (mine.result.isDone()) continue;
                List<LoginTicket> group=new ArrayList<>();
                List<TeaLoginBatch.Credentials> credentials=new ArrayList<>();
                LoginTicket ticket;
                while (group.size()<TeaLoginBatch.MAX && (ticket=preparedLogins.poll())!=null) {
                    if (ticket.response.isSetOrExpired() || System.nanoTime()-ticket.started>=TimeUnit.SECONDS.toNanos(20)) {
                        ticket.complete(busy);
                    } else {
                        group.add(ticket);
                        credentials.add(ticket.credentials);
                    }
                }
                if (group.isEmpty()) continue;
                try {
                    List<Map<String,Object>> results;
                    if (group.size()==1) {
                        TeaLoginBatch.Credentials c=credentials.get(0);
                        results=Collections.singletonList(business.commitLogin(c.params,c.token,c.proof));
                    } else {
                        results=business.commitLoginGroup(credentials);
                    }
                    // A proxied transactional method returns only after SQL commit.
                    if (results.size()!=group.size()) throw new IllegalStateException("Invalid login group result count");
                    for (int i=0;i<group.size();i++) group.get(i).complete(ResponseEntity.ok(results.get(i)));
                } catch (TeaLoginBatch.IndividualTransactions split) {
                    // No proof, throttle or session was consumed by the precheck.
                    for (LoginTicket t:group) {
                        if (t.response.isSetOrExpired() || System.nanoTime()-t.started>=TimeUnit.SECONDS.toNanos(20)) {
                            t.complete(busy);
                            continue;
                        }
                        TeaLoginBatch.Credentials c=t.credentials;
                        t.complete(businessResponse("/member/accountLogin","POST",t.started,
                                () -> ResponseEntity.ok(business.commitLogin(c.params,c.token,c.proof))));
                    }
                } catch (Exception e) {
                    logFailure("/member/accountLogin","POST",e);
                    for (LoginTicket t:group) t.complete(error(503,"业务服务暂不可用，操作未保存，请稍后重试"));
                }
            } finally {
                loginWriter.unlock();
            }
        }
        return mine.result.get();
    }

    private ResponseEntity<?> dispatch(HttpServletRequest request, String route, Map<String, Object> actor) {
        Map<String, Object> params;
        try { params = parameters(request); }
        catch (Exception e) { return error(400, "请求参数格式错误"); }
        return execute(route, params, request.getHeader("token"), request.getMethod(), actor, System.nanoTime());
    }

    private ResponseEntity<?> execute(String route, Map<String,Object> params, String token, String method,
            Map<String,Object> actor, long started) {
        return businessResponse(route, method, started, () -> ResponseEntity.ok(business.execute(route, params, token, method, actor)));
    }

    private ResponseEntity<?> businessResponse(String route, String method, long started, Callable<ResponseEntity<?>> operation) {
        try {
            return operation.call();
        } catch (Exception e) {
            // Do not disclose state, passwords or service credentials in errors.
            logFailure(route, method, e);
            return error(503, "业务服务暂不可用，操作未保存，请稍后重试");
        } finally {
            long elapsedMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            if (elapsedMs >= 2000) log.warn("Tea slow request route={} method={} elapsedMs={}", route, method, elapsedMs);
        }
    }

    private Map<String,Object> parameters(HttpServletRequest request) throws Exception {
        Map<String,Object> p = new LinkedHashMap<>();
        request.getParameterMap().forEach((key,value) -> { if (value.length > 0) p.put(key,value[0]); });
        if (request.getContentType() != null && request.getContentType().contains("application/json")) {
            if (request.getContentLengthLong() > 2 * 1024 * 1024) throw new IllegalArgumentException();
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192]; int count;
            InputStream input = request.getInputStream();
            while ((count = input.read(buffer)) != -1) {
                body.write(buffer, 0, count);
                if (body.size() > 2 * 1024 * 1024) throw new IllegalArgumentException();
            }
            byte[] bytes = body.toByteArray();
            if (bytes.length > 2 * 1024 * 1024) throw new IllegalArgumentException();
            if (bytes.length > 0) p.putAll(json.readValue(bytes, new TypeReference<Map<String,Object>>() {}));
        }
        return p;
    }

    private ResponseEntity<?> upload(HttpServletRequest request) {
        try {
            Map<String,Object> auth = business.execute("/member/getMemberDetails",Collections.emptyMap(),request.getHeader("token"),"GET",null);
            if (!Integer.valueOf(1).equals(auth.get("code"))) return ResponseEntity.status(401).body(auth);
            if (!(request instanceof MultipartHttpServletRequest)) return error(400,"请选择图片");
            Iterator<MultipartFile> files = ((MultipartHttpServletRequest)request).getFileMap().values().iterator();
            if (!files.hasNext()) return error(400,"请选择图片");
            MultipartFile file = files.next();
            if (file.getSize() > 1024 * 1024 || file.isEmpty()) return error(400,"图片不能超过 1MB");
            byte[] bytes = file.getBytes();
            // Inspect dimensions before decoding pixels: a tiny compressed
            // payload must not allocate an unbounded BufferedImage.
            try (ImageInputStream input = ImageIO.createImageInputStream(new ByteArrayInputStream(bytes))) {
                Iterator<ImageReader> readers = ImageIO.getImageReaders(input);
                if (!readers.hasNext()) return error(400,"不支持的图片");
                ImageReader reader = readers.next();
                try {
                    reader.setInput(input,true,true);
                    int width=reader.getWidth(0), height=reader.getHeight(0);
                    if (width < 1 || height < 1 || width > 4096 || height > 4096 || (long)width * height > 8000000)
                        return error(400,"图片尺寸不能超过 4096 边长或 800 万像素");
                    if (reader.read(0) == null) return error(400,"不支持的图片");
                } finally { reader.dispose(); }
            }
            String mime = bytes.length > 8 && bytes[0] == (byte)137 && bytes[1] == 80 ? "image/png"
                : bytes.length > 3 && bytes[0] == (byte)255 && bytes[1] == (byte)216 ? "image/jpeg"
                : bytes.length > 6 && bytes[0] == 71 && bytes[1] == 73 ? "image/gif" : "";
            if (mime.isEmpty()) return error(400,"只支持 PNG、JPEG、GIF 图片");
            Map<String,Object> params = new HashMap<>();
            // Credentials/vouchers are never exposed via a public /profile URL.
            // The image is persisted with its owning business record on submit.
            params.put("image", "data:" + mime + ";base64," + Base64.getEncoder().encodeToString(bytes));
            return ResponseEntity.ok(business.execute("/_upload",params,request.getHeader("token"),"POST",null));
        } catch (Exception e) { logFailure("/upload/image", request.getMethod(), e); return error(503,"图片处理失败，未保存，请稍后重试"); }
    }

    private void logFailure(String route, String method, Exception error) {
        Throwable cause = error;
        while (cause.getCause() != null && cause.getCause() != cause) cause = cause.getCause();
        String sql = cause instanceof java.sql.SQLException
                ? ((java.sql.SQLException) cause).getSQLState() + ":" + ((java.sql.SQLException) cause).getErrorCode() : "-";
        // Exception messages and full SQL may contain member data. Log only
        // exception types, SQL codes and source locations for diagnosis.
        log.error("Tea failure route={} method={} type={} cause={} sql={} at={}", route, method,
                error.getClass().getSimpleName(), cause.getClass().getSimpleName(), sql,
                java.util.Arrays.toString(java.util.Arrays.copyOf(cause.getStackTrace(), Math.min(5, cause.getStackTrace().length))));
    }

    private ResponseEntity<?> error(int status, String message) {
        Map<String,Object> result = new LinkedHashMap<>();
        result.put("code", status); result.put("msg",message); result.put("data",Collections.emptyMap());
        return ResponseEntity.status(HttpStatus.valueOf(status)).body(result);
    }
}
