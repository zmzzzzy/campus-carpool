import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 校园拼车 / 顺风车系统 —— 单文件服务端入口。
 * JDK 17 + SQLite（sqlite-jdbc），前端是 web/index.html。
 * 启动：java -cp app.jar Main [端口] [web目录]
 */
public class Main {

    static final Gson GSON = new GsonBuilder().serializeNulls().create();
    static final Map<String, Long> SESSIONS = new ConcurrentHashMap<>();
    // 演示用：手机号 -> "验证码:过期时间戳"。真接短信要换成短信服务商。
    static final Map<String, String> SMS_CODES = new ConcurrentHashMap<>();
    static Db db;

    public static void main(String[] args) throws Exception {
        // 服务器容器默认是 UTC，班次时间会差 8 小时，统一按北京时间算
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("Asia/Shanghai"));
        // 端口：命令行参数 > 环境变量 PORT > 8099；第一个参数不是数字时按 web 目录处理
        int port = Integer.parseInt(System.getenv().getOrDefault("PORT", "8099"));
        String webArg = "web";
        if (args.length > 0) {
            if (args[0].matches("\\d+")) {
                port = Integer.parseInt(args[0]);
                if (args.length > 1) webArg = args[1];
            } else {
                webArg = args[0];
            }
        }
        Path webDir = Paths.get(webArg);
        String dbFile = System.getenv().getOrDefault("CARPOOL_DB", "carpool.db");

        db = new Db(dbFile);
        db.init();
        db.seedDemo();
        db.seedDemoRides();

        HttpServer server = HttpServer.create(new InetSocketAddress(port), 0);
        server.createContext("/api/", new Api());
        server.createContext("/", new Static(webDir));
        server.setExecutor(java.util.concurrent.Executors.newFixedThreadPool(8));
        server.start();
        System.out.println("校园拼车已启动： http://127.0.0.1:" + port);
        System.out.println("[配置] NTFY_TOPIC=" + System.getenv().getOrDefault("NTFY_TOPIC", "(未设置)"));
    }

    // ---------------- 工具 ----------------

    static class J {
        static String str(Object o) { return o == null ? "" : o.toString().trim(); }
        static long num(Object o) { return o instanceof Number ? ((Number) o).longValue() : Long.parseLong(str(o)); }
        static double dbl(Object o) { return o instanceof Number ? ((Number) o).doubleValue() : Double.parseDouble(str(o)); }
    }

    static String sha256(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    static String mask(String email) {
        int at = email.indexOf('@');
        if (at <= 1) return email;
        return email.charAt(0) + "***" + email.substring(at);
    }

    static String token() { return UUID.randomUUID().toString().replace("-", ""); }

    static Map<String, Object> ok(Object data) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", true);
        m.put("data", data);
        return m;
    }

    static Map<String, Object> err(String msg) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", false);
        m.put("error", msg);
        return m;
    }

    static void send(HttpExchange ex, int code, Object body) throws IOException {
        byte[] bytes = GSON.toJson(body).getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.sendResponseHeaders(code, bytes.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(bytes); }
    }

    static Map<String, Object> body(HttpExchange ex) throws IOException {
        try (InputStream in = ex.getRequestBody()) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            String s = bo.toString(StandardCharsets.UTF_8);
            if (s.isBlank()) return new HashMap<>();
            return GSON.fromJson(s, Map.class);
        }
    }

    static Map<String, String> query(HttpExchange ex) {
        Map<String, String> q = new HashMap<>();
        String raw = ex.getRequestURI().getRawQuery();
        if (raw == null) return q;
        for (String pair : raw.split("&")) {
            int i = pair.indexOf('=');
            if (i < 0) continue;
            q.put(URLDecoder.decode(pair.substring(0, i), StandardCharsets.UTF_8),
                    URLDecoder.decode(pair.substring(i + 1), StandardCharsets.UTF_8));
        }
        return q;
    }

    static Long auth(HttpExchange ex) {
        String h = ex.getRequestHeaders().getFirst("Authorization");
        if (h == null) return null;
        if (h.startsWith("Bearer ")) h = h.substring(7);
        return SESSIONS.get(h.trim());
    }

    // ---------------- 静态文件 ----------------

    static class Static implements HttpHandler {
        final Path root;
        Static(Path root) { this.root = root; }

        public void handle(HttpExchange ex) throws IOException {
            String path = ex.getRequestURI().getPath();
            if (path.equals("/")) path = "/index.html";
            Path f = root.resolve(path.substring(1)).normalize();
            if (!f.startsWith(root) || !Files.isRegularFile(f)) {
                byte[] notFound = "页面不存在".getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(404, notFound.length);
                try (OutputStream os = ex.getResponseBody()) { os.write(notFound); }
                return;
            }
            String name = f.getFileName().toString();
            String type = name.endsWith(".css") ? "text/css; charset=utf-8"
                    : name.endsWith(".js") ? "application/javascript; charset=utf-8"
                    : name.endsWith(".png") ? "image/png"
                    : "text/html; charset=utf-8";
            byte[] bytes = Files.readAllBytes(f);
            ex.getResponseHeaders().set("Content-Type", type);
            ex.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(bytes); }
        }
    }

    // ---------------- API ----------------

    static class Api implements HttpHandler {
        public void handle(HttpExchange ex) throws IOException {
            String method = ex.getRequestMethod();
            String path = ex.getRequestURI().getPath();
            try {
                route(ex, method, path);
            } catch (IllegalArgumentException e) {
                send(ex, 400, err(e.getMessage()));
            } catch (Exception e) {
                e.printStackTrace();
                send(ex, 500, err("服务器出错了：" + e.getClass().getSimpleName()));
            } finally {
                ex.close();
            }
        }

        void route(HttpExchange ex, String method, String path) throws Exception {
            if (path.equals("/api/sms/code") && method.equals("POST")) { sendCode(ex); return; }
            if (path.equals("/api/register") && method.equals("POST")) { register(ex); return; }
            if (path.equals("/api/login") && method.equals("POST")) { login(ex); return; }
            if (path.equals("/api/logout") && method.equals("POST")) { logout(ex); return; }
            if (path.equals("/api/me") && method.equals("GET")) { me(ex); return; }
            if (path.equals("/api/stats") && method.equals("GET")) { stats(ex); return; }
            if (path.equals("/api/rides") && method.equals("GET")) { listRides(ex); return; }
            if (path.equals("/api/rides") && method.equals("POST")) { createRide(ex); return; }
            if (path.equals("/api/rides/mine") && method.equals("GET")) { myRides(ex); return; }

            if (path.matches("/api/rides/\\d+") && method.equals("GET")) {
                long id = Long.parseLong(path.substring("/api/rides/".length()));
                rideDetail(ex, id);
                return;
            }
            if (path.matches("/api/rides/\\d+/apply") && method.equals("POST")) {
                long id = Long.parseLong(path.split("/")[3]);
                apply(ex, id);
                return;
            }
            if (path.matches("/api/rides/\\d+/cancel") && method.equals("POST")) {
                long id = Long.parseLong(path.split("/")[3]);
                cancelRide(ex, id);
                return;
            }
            if (path.matches("/api/applications/\\d+/decide") && method.equals("POST")) {
                long id = Long.parseLong(path.split("/")[3]);
                decide(ex, id);
                return;
            }
            if (path.matches("/api/applications/\\d+/cancel") && method.equals("POST")) {
                long id = Long.parseLong(path.split("/")[3]);
                cancelApplication(ex, id);
                return;
            }
            if (path.matches("/api/applications/\\d+/pay") && method.equals("POST")) {
                long id = Long.parseLong(path.split("/")[3]);
                pay(ex, id);
                return;
            }
            if (path.equals("/api/applications/mine") && method.equals("GET")) { myApplications(ex); return; }
            if (path.equals("/api/applications/received") && method.equals("GET")) { received(ex); return; }
            send(ex, 404, err("接口不存在"));
        }

        // 发验证码
        // 没有接短信服务商（要企业资质 + 签名模板审核），所以这里生成真随机码、
        // 真过期、真一次性，只是把"短信内容"通过接口回给前端显示，叫模拟短信。
        void sendCode(HttpExchange ex) throws Exception {
            Map<String, Object> b = body(ex);
            String phone = J.str(b.get("phone"));
            if (!phone.matches("1\\d{10}")) throw new IllegalArgumentException("手机号要 11 位");
            if (db.userByPhone(phone) != null) throw new IllegalArgumentException("这个手机号已经注册了");

            long now = System.currentTimeMillis();
            String old = SMS_CODES.get(phone);
            if (old != null) {
                String[] o = old.split(":");
                long sentAt = Long.parseLong(o[3]);
                if (now - sentAt < 60_000) {
                    long wait = (60_000 - (now - sentAt)) / 1000 + 1;
                    throw new IllegalArgumentException(wait + " 秒后才能重新获取");
                }
            }

            java.security.SecureRandom rnd = new java.security.SecureRandom();
            String code = String.format("%06d", rnd.nextInt(1000000));
            SMS_CODES.put(phone, code + ":" + (now + 5 * 60 * 1000) + ":" + 0 + ":" + now);

            String smtpUser = System.getenv("SMTP_USER");
            String smtpPass = System.getenv("SMTP_PASS");
            String email = J.str(b.get("email"));
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("sent", true);
            out.put("ttl", 300);

            String ntfyTopic = System.getenv("NTFY_TOPIC");
            if (ntfyTopic != null && !ntfyTopic.isBlank()) {
                String server = System.getenv().getOrDefault("NTFY_SERVER", "https://ntfy.sh");
                String text = "【校园拼车】验证码 " + code + "，5 分钟内有效";
                try {
                    java.net.http.HttpClient client = java.net.http.HttpClient.newBuilder()
                            .connectTimeout(java.time.Duration.ofSeconds(8)).build();
                    java.net.http.HttpRequest req = java.net.http.HttpRequest.newBuilder()
                            .uri(java.net.URI.create(server + "/" + ntfyTopic))
                            .header("Title", "Campus Carpool code")
                            .header("Tags", "whale")
                            .header("Priority", "high")
                            .timeout(java.time.Duration.ofSeconds(8))
                            .POST(java.net.http.HttpRequest.BodyPublishers.ofString(text, java.nio.charset.StandardCharsets.UTF_8))
                            .build();
                    java.net.http.HttpResponse<String> resp = client.send(req, java.net.http.HttpResponse.BodyHandlers.ofString());
                    if (resp.statusCode() / 100 != 2) throw new RuntimeException("推送返回 " + resp.statusCode());
                } catch (Exception e) {
                    SMS_CODES.remove(phone);
                    throw new IllegalArgumentException("推送失败：" + e.getMessage());
                }
                System.out.println("[推送] " + phone + " 验证码 " + code + " -> ntfy/" + ntfyTopic);
                out.put("channel", "push");
                out.put("topic", ntfyTopic);
                out.put("code", code);   // 演示环境：页面直接显示，同时推送

                send(ex, 200, ok(out));
                return;
            }

            if (smtpUser != null && !smtpUser.isBlank() && smtpPass != null && !smtpPass.isBlank()) {
                if (!email.matches("[^@\\s]+@[^@\\s]+\\.[^@\\s]+")) throw new IllegalArgumentException("填一个能收信的邮箱");
                String host = System.getenv().getOrDefault("SMTP_HOST", "smtp.qq.com");
                int port = Integer.parseInt(System.getenv().getOrDefault("SMTP_PORT", "465"));
                try {
                    new Mail(host, port, smtpUser, smtpPass).send(email,
                            "校园拼车验证码",
                            "【校园拼车】您的验证码是 " + code + "，5 分钟内有效。\n如果不是你本人操作，忽略这封邮件即可。");
                } catch (Exception e) {
                    SMS_CODES.remove(phone);
                    throw new IllegalArgumentException("邮件发送失败：" + e.getMessage());
                }
                System.out.println("[邮件] " + phone + " -> " + email + " 验证码 " + code);
                out.put("channel", "email");
                out.put("email", mask(email));
                out.put("code", code);
                send(ex, 200, ok(out));
                return;
            }

            System.out.println("[短信·模拟] " + phone + " 验证码 " + code + "（5 分钟有效）");
            out.put("channel", "mock");
            out.put("code", code);
            out.put("smsText", "【校园拼车】验证码 " + code + "，5 分钟内有效。请勿告诉他人。");
            send(ex, 200, ok(out));
            return;
        }

        // 注册
        void register(HttpExchange ex) throws Exception {
            Map<String, Object> b = body(ex);
            String phone = J.str(b.get("phone"));
            String name = J.str(b.get("name"));
            String pwd = J.str(b.get("password"));
            if (!phone.matches("1\\d{10}")) throw new IllegalArgumentException("手机号要 11 位");
            if (name.length() < 1 || name.length() > 16) throw new IllegalArgumentException("名字 1-16 个字");
            if (pwd.length() < 6) throw new IllegalArgumentException("密码至少 6 位");
            if (db.userByPhone(phone) != null) throw new IllegalArgumentException("这个手机号已经注册了");
            String record = SMS_CODES.get(phone);
            if (record == null) throw new IllegalArgumentException("先获取验证码");
            String[] parts = record.split(":");
            String expect = parts[0];
            long expireAt = Long.parseLong(parts[1]);
            int tries = Integer.parseInt(parts[2]);
            long sentAt = Long.parseLong(parts[3]);
            if (System.currentTimeMillis() > expireAt) {
                SMS_CODES.remove(phone);
                throw new IllegalArgumentException("验证码过期了，重新获取");
            }
            if (tries >= 5) {
                SMS_CODES.remove(phone);
                throw new IllegalArgumentException("错误次数太多，重新获取验证码");
            }
            if (!expect.equals(J.str(b.get("code")))) {
                SMS_CODES.put(phone, expect + ":" + expireAt + ":" + (tries + 1) + ":" + sentAt);
                throw new IllegalArgumentException("验证码不对，还可以试 " + (4 - tries) + " 次");
            }
            SMS_CODES.remove(phone);   // 一次性，用过即失效

            String salt = UUID.randomUUID().toString().substring(0, 8);
            long id = db.createUser(phone, name, salt, sha256(salt + pwd));
            String t = token();
            SESSIONS.put(t, id);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("token", t);
            out.put("user", db.user(id));
            send(ex, 200, ok(out));
        }

        void login(HttpExchange ex) throws Exception {
            Map<String, Object> b = body(ex);
            String phone = J.str(b.get("phone"));
            String pwd = J.str(b.get("password"));
            Map<String, Object> u = db.userByPhone(phone);
            if (u == null) throw new IllegalArgumentException("手机号或密码不对");
            String salt = (String) u.get("salt");
            if (!sha256(salt + pwd).equals(u.get("pwd"))) throw new IllegalArgumentException("手机号或密码不对");
            String t = token();
            SESSIONS.put(t, ((Number) u.get("id")).longValue());
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("token", t);
            out.put("user", db.user(((Number) u.get("id")).longValue()));
            send(ex, 200, ok(out));
        }

        void logout(HttpExchange ex) throws Exception {
            String h = ex.getRequestHeaders().getFirst("Authorization");
            if (h != null) SESSIONS.remove(h.replace("Bearer ", "").trim());
            send(ex, 200, ok(true));
        }

        void me(HttpExchange ex) throws Exception {
            Long uid = auth(ex);
            if (uid == null) throw new IllegalArgumentException("请先登录");
            send(ex, 200, ok(db.user(uid)));
        }

        void stats(HttpExchange ex) throws Exception {
            Map<String, Object> s = new LinkedHashMap<>();
            s.put("todayRides", db.countTodayRides());
            s.put("openRides", db.countOpenRides());
            s.put("users", db.countUsers());
            send(ex, 200, ok(s));
        }

        void listRides(HttpExchange ex) throws Exception {
            Map<String, String> q = query(ex);
            List<Map<String, Object>> list = db.searchRides(q.getOrDefault("from", ""),
                    q.getOrDefault("to", ""), q.getOrDefault("date", ""));
            send(ex, 200, ok(list));
        }

        void createRide(HttpExchange ex) throws Exception {
            Long uid = auth(ex);
            if (uid == null) throw new IllegalArgumentException("请先登录");
            Map<String, Object> b = body(ex);
            String from = J.str(b.get("from"));
            String to = J.str(b.get("to"));
            String time = J.str(b.get("time"));
            int seats = (int) J.num(b.getOrDefault("seats", 3));
            double fare = J.dbl(b.getOrDefault("fare", 0));
            String note = J.str(b.get("note"));

            if (from.isEmpty() || to.isEmpty()) throw new IllegalArgumentException("出发地和目的地都要填");
            if (from.equals(to)) throw new IllegalArgumentException("出发地和目的地一样，不用拼车吧");
            if (!time.matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}")) throw new IllegalArgumentException("时间格式不对");
            if (seats < 1 || seats > 6) throw new IllegalArgumentException("空位 1-6 个");
            if (fare < 0 || fare > 999) throw new IllegalArgumentException("费用填 0-999");

            long id = db.createRide(uid, from, to, time, seats, fare, note);
            send(ex, 200, ok(db.ride(id)));
        }

        void myRides(HttpExchange ex) throws Exception {
            Long uid = auth(ex);
            if (uid == null) throw new IllegalArgumentException("请先登录");
            send(ex, 200, ok(db.ridesByDriver(uid)));
        }

        void rideDetail(HttpExchange ex, long id) throws Exception {
            Map<String, Object> r = db.ride(id);
            if (r == null) throw new IllegalArgumentException("没有这趟车");
            Long uid = auth(ex);
            boolean owner = uid != null && ((Number) r.get("driverId")).longValue() == uid;
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ride", r);
            // 申请人名单只给车主看
            out.put("applications", owner ? db.applicationsOfRide(id) : java.util.List.of());
            out.put("isMine", owner);
            send(ex, 200, ok(out));
        }

        void apply(HttpExchange ex, long rideId) throws Exception {
            Long uid = auth(ex);
            if (uid == null) throw new IllegalArgumentException("请先登录");
            Map<String, Object> r = db.ride(rideId);
            if (r == null) throw new IllegalArgumentException("没有这趟车");
            if (((Number) r.get("driverId")).longValue() == uid) throw new IllegalArgumentException("自己的车不用申请");
            if (!"open".equals(r.get("status"))) throw new IllegalArgumentException("这趟车已经满了或取消了");
            Map<String, Object> exist = db.application(rideId, uid);
            if (exist != null && !"cancelled".equals(exist.get("status")) && !"rejected".equals(exist.get("status")))
                throw new IllegalArgumentException("你已经申请过了");
            db.apply(rideId, uid);
            send(ex, 200, ok(true));
        }

        void decide(HttpExchange ex, long appId) throws Exception {
            Long uid = auth(ex);
            if (uid == null) throw new IllegalArgumentException("请先登录");
            Map<String, Object> a = db.applicationById(appId);
            if (a == null) throw new IllegalArgumentException("没有这条申请");
            Map<String, Object> r = db.ride(((Number) a.get("rideId")).longValue());
            if (((Number) r.get("driverId")).longValue() != uid) throw new IllegalArgumentException("这趟车不是你的");
            if (!"pending".equals(a.get("status"))) throw new IllegalArgumentException("这条申请已经处理过了");

            Map<String, Object> b = body(ex);
            boolean accept = Boolean.TRUE.equals(b.get("accept"));
            if (accept) {
                if (((Number) r.get("seatsLeft")).intValue() <= 0) throw new IllegalArgumentException("座位已经满了");
                db.setApplication(appId, "accepted");
                db.takeSeat(((Number) r.get("id")).longValue());
            } else {
                db.setApplication(appId, "rejected");
            }
            send(ex, 200, ok(db.ride(((Number) r.get("id")).longValue())));
        }

        void cancelRide(HttpExchange ex, long rideId) throws Exception {
            Long uid = auth(ex);
            if (uid == null) throw new IllegalArgumentException("请先登录");
            Map<String, Object> r = db.ride(rideId);
            if (r == null) throw new IllegalArgumentException("没有这趟车");
            if (((Number) r.get("driverId")).longValue() != uid) throw new IllegalArgumentException("这趟车不是你的");
            db.cancelRide(rideId);
            send(ex, 200, ok(true));
        }

        // 模拟支付：没接真实支付渠道，只落一条订单记录
        void pay(HttpExchange ex, long appId) throws Exception {
            Long uid = auth(ex);
            if (uid == null) throw new IllegalArgumentException("请先登录");
            Map<String, Object> a = db.applicationById(appId);
            if (a == null) throw new IllegalArgumentException("没有这条申请");
            if (((Number) a.get("passengerId")).longValue() != uid) throw new IllegalArgumentException("这不是你的申请");
            if (!"accepted".equals(a.get("status"))) throw new IllegalArgumentException("车主同意了才能付");
            if (db.payment(appId) != null) throw new IllegalArgumentException("已经付过了");
            Map<String, Object> ride = db.ride(((Number) a.get("rideId")).longValue());
            Map<String, Object> b = body(ex);
            String method = J.str(b.get("method"));
            if (!method.matches("wechat|alipay|balance")) throw new IllegalArgumentException("选个支付方式");
            db.addPayment(appId, ((Number) ride.get("fare")).doubleValue(), method);
            send(ex, 200, ok(db.payment(appId)));
        }

        void myApplications(HttpExchange ex) throws Exception {
            Long uid = auth(ex);
            if (uid == null) throw new IllegalArgumentException("请先登录");
            send(ex, 200, ok(db.applicationsByPassenger(uid)));
        }

        void received(HttpExchange ex) throws Exception {
            Long uid = auth(ex);
            if (uid == null) throw new IllegalArgumentException("请先登录");
            send(ex, 200, ok(db.receivedByDriver(uid)));
        }

        void cancelApplication(HttpExchange ex, long appId) throws Exception {
            Long uid = auth(ex);
            if (uid == null) throw new IllegalArgumentException("请先登录");
            Map<String, Object> a = db.applicationById(appId);
            if (a == null) throw new IllegalArgumentException("没有这条申请");
            if (((Number) a.get("passengerId")).longValue() != uid) throw new IllegalArgumentException("这不是你的申请");
            if ("cancelled".equals(a.get("status"))) throw new IllegalArgumentException("已经取消过了");
            boolean wasAccepted = "accepted".equals(a.get("status"));
            db.setApplication(appId, "cancelled");
            if (wasAccepted) db.freeSeat(((Number) a.get("rideId")).longValue());
            send(ex, 200, ok(true));
        }
    }

    // ---------------- 数据层 ----------------

    static class Db {
        final String file;
        java.sql.Connection conn;

        Db(String file) { this.file = file; }

        synchronized void init() throws Exception {
            conn = java.sql.DriverManager.getConnection("jdbc:sqlite:" + file);
            try (java.sql.Statement st = conn.createStatement()) {
                st.executeUpdate("PRAGMA journal_mode=WAL");
                st.executeUpdate("CREATE TABLE IF NOT EXISTS users(" +
                        "id INTEGER PRIMARY KEY AUTOINCREMENT, phone TEXT UNIQUE NOT NULL, name TEXT NOT NULL," +
                        "salt TEXT NOT NULL, pwd TEXT NOT NULL, created_at TEXT NOT NULL)");
                st.executeUpdate("CREATE TABLE IF NOT EXISTS rides(" +
                        "id INTEGER PRIMARY KEY AUTOINCREMENT, driver_id INTEGER NOT NULL," +
                        "from_place TEXT NOT NULL, to_place TEXT NOT NULL, depart_time TEXT NOT NULL," +
                        "seats INTEGER NOT NULL, seats_left INTEGER NOT NULL, fare REAL NOT NULL DEFAULT 0," +
                        "note TEXT, status TEXT NOT NULL DEFAULT 'open', created_at TEXT NOT NULL)");
                st.executeUpdate("CREATE TABLE IF NOT EXISTS payments(" +
                        "id INTEGER PRIMARY KEY AUTOINCREMENT, application_id INTEGER UNIQUE NOT NULL," +
                        "amount REAL NOT NULL, method TEXT NOT NULL, status TEXT NOT NULL DEFAULT 'paid'," +
                        "created_at TEXT NOT NULL)");
                st.executeUpdate("CREATE TABLE IF NOT EXISTS applications(" +
                        "id INTEGER PRIMARY KEY AUTOINCREMENT, ride_id INTEGER NOT NULL, passenger_id INTEGER NOT NULL," +
                        "status TEXT NOT NULL DEFAULT 'pending', created_at TEXT NOT NULL," +
                        "UNIQUE(ride_id, passenger_id))");
                // 老库补一列，标记是否为演示数据（演示车每次启动重播，时间永远是新的）
                try { st.executeUpdate("ALTER TABLE rides ADD COLUMN demo INTEGER NOT NULL DEFAULT 0"); }
                catch (Exception ignore) { /* 已经有了 */ }
            }
        }

        static String now() { return java.time.LocalDateTime.now().toString().substring(0, 19); }

        /**
         * 空库时写两个演示账号和两条示例行程。
         * 注意：Railway 免费实例的磁盘不持久，重新部署会重建空库，
         * 所以每次部署完都会重新播种，演示账号永远能登。
         */
        synchronized void seedDemo() throws Exception {
            ensureDemoUsers();
            seedDemoRides();
        }

        /** 演示账号：缺了就补，名字对不上就改，老库也能用。密码都是 123456 */
        static final String[][] DEMO_PEOPLE = {
                {"13800000001", "刘家乐"},
                {"13800000002", "曹鑫"},
                {"13800000003", "黄宇轩"},
                {"13800000004", "蔡丛恒"},
                {"13800000005", "查宗奕"},
                {"13800000006", "张鑫博"},
                {"13800000007", "郭铁翔"},
                {"13800000008", "刘德朝"},
                {"13800000009", "姜云"},
                {"13800000010", "赖鸿盛"},
        };

        synchronized void ensureDemoUsers() throws Exception {
            String salt = "demoseed";
            String pwd = sha256(salt + "123456");
        for (String[] p : DEMO_PEOPLE) {
                Map<String, Object> u = userByPhone(p[0]);
        if (u == null) {
                    createUser(p[0], p[1], salt, pwd);
                } else if (!p[1].equals(u.get("name"))) {
                    try (java.sql.PreparedStatement ps = conn.prepareStatement("UPDATE users SET name=? WHERE phone=?")) {
                        ps.setString(1, p[1]); ps.setString(2, p[0]);
                        ps.executeUpdate();
                    }
                }
            }
        }

        /**
         * 演示车的时间是全按「今天 +1/+2/+3 天」算的，过几天就全过期，找车列表会空。
         * 所以每次启动都把演示车删掉重播一遍，时间始终是新的；
         * 用户自己发的车（demo=0）不动。
         */
        synchronized void seedDemoRides() throws Exception {
            long[] ids = new long[DEMO_PEOPLE.length];
        for (int i = 0; i < DEMO_PEOPLE.length; i++) {
                Map<String, Object> u = userByPhone(DEMO_PEOPLE[i][0]);
                if (u == null) return; // 没有演示账号就不播
                ids[i] = (Long) u.get("id");
            }
            try (java.sql.Statement st = conn.createStatement()) {
                st.executeUpdate("DELETE FROM payments WHERE application_id IN (SELECT id FROM applications WHERE ride_id IN (SELECT id FROM rides WHERE demo=1))");
                st.executeUpdate("DELETE FROM applications WHERE ride_id IN (SELECT id FROM rides WHERE demo=1)");
                st.executeUpdate("DELETE FROM rides WHERE demo=1");
            }

            // 行程：出发地、目的地、第几天、几点、空位、费用、备注
            Object[][] rides = {
                    {0, "新余学院南门", "新余北站", 0, 19, 3, 15.0, "后备箱能放两个箱子"},
                    {1, "新余学院东门", "仙女湖景区", 0, 21, 4, 20.0, "走景区大道，一小时"},
                    {2, "新余学院北门", "新余站", 1, 7, 2, 10.0, "赶早班车，别迟到"},
                    {3, "抱石公园", "新余北站", 1, 14, 3, 12.0, "市区出发，顺路带一个"},
                    {4, "仙女湖景区", "新余学院", 1, 19, 3, 20.0, "玩完一起回学校"},
                    {5, "新余市人民医院", "新余学院", 0, 18, 2, 0.0, "免费，顺路"},
                    {6, "江西工程学院", "新余北站", 2, 9, 4, 15.0, "两个学校一起走也行"},
                    {7, "新余学院", "步步高广场", 2, 20, 3, 8.0, "看完电影回来"},
                    {8, "孔目江湿地公园", "新余学院", 1, 17, 2, 10.0, "傍晚散步完回校"},
                    {9, "分宜县城", "新余学院", 3, 10, 2, 25.0, "走高速，一小时到"},
            };
        for (Object[] r : rides) {
                int driver = (int) r[0];
                // 按「第几天 + 几点」排，已经过了就顺延一天，保证列表里始终有车
                java.time.LocalDateTime t = java.time.LocalDate.now()
                        .plusDays((int) r[3]).atTime((int) r[4], 0);
                if (!t.isAfter(java.time.LocalDateTime.now())) t = t.plusDays(1);
                createRide(ids[driver], (String) r[1], (String) r[2],
                        t.toString().substring(0, 16), (int) r[5], (double) r[6], (String) r[7], true);
            }
        }

        synchronized long createUser(String phone, String name, String salt, String pwd) throws Exception {
            try (java.sql.PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO users(phone,name,salt,pwd,created_at) VALUES(?,?,?,?,?)",
                    java.sql.Statement.RETURN_GENERATED_KEYS)) {
                ps.setString(1, phone); ps.setString(2, name); ps.setString(3, salt);
                ps.setString(4, pwd); ps.setString(5, now());
                ps.executeUpdate();
                try (java.sql.ResultSet rs = ps.getGeneratedKeys()) { rs.next(); return rs.getLong(1); }
            }
        }

        synchronized Map<String, Object> userByPhone(String phone) throws Exception {
            try (java.sql.PreparedStatement ps = conn.prepareStatement("SELECT * FROM users WHERE phone=?")) {
                ps.setString(1, phone);
                try (java.sql.ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? Map.of("id", rs.getLong("id"), "phone", rs.getString("phone"),
                            "name", rs.getString("name"), "salt", rs.getString("salt"), "pwd", rs.getString("pwd")) : null;
                }
            }
        }

        synchronized Map<String, Object> user(long id) throws Exception {
            try (java.sql.PreparedStatement ps = conn.prepareStatement("SELECT id,phone,name,created_at FROM users WHERE id=?")) {
                ps.setLong(1, id);
                try (java.sql.ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) return null;
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getLong("id"));
                    m.put("phone", rs.getString("phone"));
                    m.put("name", rs.getString("name"));
                    m.put("createdAt", rs.getString("created_at"));
                    return m;
                }
            }
        }

        synchronized long createRide(long driver, String from, String to, String time, int seats, double fare, String note) throws Exception {
            return createRide(driver, from, to, time, seats, fare, note, false);
        }

        synchronized long createRide(long driver, String from, String to, String time, int seats, double fare, String note, boolean demo) throws Exception {
            try (java.sql.PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO rides(driver_id,from_place,to_place,depart_time,seats,seats_left,fare,note,created_at,demo)" +
                            " VALUES(?,?,?,?,?,?,?,?,?,?)", java.sql.Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, driver); ps.setString(2, from); ps.setString(3, to); ps.setString(4, time);
                ps.setInt(5, seats); ps.setInt(6, seats); ps.setDouble(7, fare); ps.setString(8, note);
                ps.setString(9, now()); ps.setInt(10, demo ? 1 : 0);
                ps.executeUpdate();
                try (java.sql.ResultSet rs = ps.getGeneratedKeys()) { rs.next(); return rs.getLong(1); }
            }
        }

        static Map<String, Object> mapRide(java.sql.ResultSet rs) throws Exception {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getLong("id"));
            m.put("driverId", rs.getLong("driver_id"));
            m.put("driverName", rs.getString("driver_name"));
            m.put("from", rs.getString("from_place"));
            m.put("to", rs.getString("to_place"));
            m.put("time", rs.getString("depart_time"));
            m.put("seats", rs.getInt("seats"));
            m.put("seatsLeft", rs.getInt("seats_left"));
            m.put("fare", rs.getDouble("fare"));
            m.put("note", rs.getString("note"));
            m.put("status", rs.getString("status"));
            m.put("createdAt", rs.getString("created_at"));
            return m;
        }

        synchronized Map<String, Object> ride(long id) throws Exception {
            String sql = "SELECT r.*, u.name AS driver_name FROM rides r JOIN users u ON u.id=r.driver_id WHERE r.id=?";
            try (java.sql.PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setLong(1, id);
                try (java.sql.ResultSet rs = ps.executeQuery()) { return rs.next() ? mapRide(rs) : null; }
            }
        }

        synchronized List<Map<String, Object>> searchRides(String from, String to, String date) throws Exception {
            StringBuilder sql = new StringBuilder(
                    "SELECT r.*, u.name AS driver_name FROM rides r JOIN users u ON u.id=r.driver_id" +
                            " WHERE r.status='open' AND r.depart_time >= ?");
            List<Object> args = new ArrayList<>();
            args.add(java.time.LocalDateTime.now().toString().substring(0, 16));
            if (!from.isBlank()) { sql.append(" AND r.from_place LIKE ?"); args.add("%" + from + "%"); }
            if (!to.isBlank()) { sql.append(" AND r.to_place LIKE ?"); args.add("%" + to + "%"); }
            if (!date.isBlank()) { sql.append(" AND r.depart_time LIKE ?"); args.add(date + "%"); }
            sql.append(" ORDER BY r.depart_time ASC LIMIT 100");
            try (java.sql.PreparedStatement ps = conn.prepareStatement(sql.toString())) {
                for (int i = 0; i < args.size(); i++) ps.setObject(i + 1, args.get(i));
                try (java.sql.ResultSet rs = ps.executeQuery()) {
                    List<Map<String, Object>> out = new ArrayList<>();
                    while (rs.next()) out.add(mapRide(rs));
                    return out;
                }
            }
        }

        synchronized List<Map<String, Object>> ridesByDriver(long driver) throws Exception {
            String sql = "SELECT r.*, u.name AS driver_name FROM rides r JOIN users u ON u.id=r.driver_id" +
                    " WHERE r.driver_id=? ORDER BY r.depart_time DESC";
            try (java.sql.PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setLong(1, driver);
                try (java.sql.ResultSet rs = ps.executeQuery()) {
                    List<Map<String, Object>> out = new ArrayList<>();
                    while (rs.next()) out.add(mapRide(rs));
                    // 每趟车带上收到的申请数
        for (Map<String, Object> r : out) {
                        r.put("pendingCount", countPending(((Number) r.get("id")).longValue()));
                    }
                    return out;
                }
            }
        }

        synchronized void addPayment(long appId, double amount, String method) throws Exception {
            try (java.sql.PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO payments(application_id, amount, method, status, created_at) VALUES(?,?,?,'paid',?)")) {
                ps.setLong(1, appId); ps.setDouble(2, amount); ps.setString(3, method); ps.setString(4, now());
                ps.executeUpdate();
            }
        }

        synchronized Map<String, Object> payment(long appId) throws Exception {
            try (java.sql.PreparedStatement ps = conn.prepareStatement(
                    "SELECT * FROM payments WHERE application_id=?")) {
                ps.setLong(1, appId);
                try (java.sql.ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) return null;
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getLong("id"));
                    m.put("appId", rs.getLong("application_id"));
                    m.put("amount", rs.getDouble("amount"));
                    m.put("method", rs.getString("method"));
                    m.put("status", rs.getString("status"));
                    m.put("createdAt", rs.getString("created_at"));
                    return m;
                }
            }
        }

        synchronized int countPending(long rideId) throws Exception {
            try (java.sql.PreparedStatement ps = conn.prepareStatement(
                    "SELECT COUNT(*) FROM applications WHERE ride_id=? AND status='pending'")) {
                ps.setLong(1, rideId);
                try (java.sql.ResultSet rs = ps.executeQuery()) { return rs.next() ? rs.getInt(1) : 0; }
            }
        }

        synchronized void apply(long rideId, long passenger) throws Exception {
            String sql = "INSERT INTO applications(ride_id,passenger_id,status,created_at) VALUES(?,?,'pending',?)" +
                    " ON CONFLICT(ride_id,passenger_id) DO UPDATE SET status='pending', created_at=excluded.created_at";
            try (java.sql.PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setLong(1, rideId); ps.setLong(2, passenger); ps.setString(3, now());
                ps.executeUpdate();
            }
        }

        synchronized Map<String, Object> application(long rideId, long passenger) throws Exception {
            String sql = "SELECT a.*, u.name AS passenger_name FROM applications a JOIN users u ON u.id=a.passenger_id" +
                    " WHERE a.ride_id=? AND a.passenger_id=?";
            try (java.sql.PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setLong(1, rideId); ps.setLong(2, passenger);
                try (java.sql.ResultSet rs = ps.executeQuery()) { return rs.next() ? mapApp(rs) : null; }
            }
        }

        synchronized Map<String, Object> applicationById(long id) throws Exception {
            String sql = "SELECT a.*, u.name AS passenger_name FROM applications a JOIN users u ON u.id=a.passenger_id" +
                    " WHERE a.id=?";
            try (java.sql.PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setLong(1, id);
                try (java.sql.ResultSet rs = ps.executeQuery()) { return rs.next() ? mapApp(rs) : null; }
            }
        }

        static Map<String, Object> mapApp(java.sql.ResultSet rs) throws Exception {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getLong("id"));
            m.put("rideId", rs.getLong("ride_id"));
            m.put("passengerId", rs.getLong("passenger_id"));
            m.put("passengerName", rs.getString("passenger_name"));
            m.put("status", rs.getString("status"));
            m.put("createdAt", rs.getString("created_at"));
            return m;
        }

        synchronized List<Map<String, Object>> applicationsOfRide(long rideId) throws Exception {
            String sql = "SELECT a.*, u.name AS passenger_name FROM applications a JOIN users u ON u.id=a.passenger_id" +
                    " WHERE a.ride_id=? ORDER BY a.created_at ASC";
            try (java.sql.PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setLong(1, rideId);
                try (java.sql.ResultSet rs = ps.executeQuery()) {
                    List<Map<String, Object>> out = new ArrayList<>();
                    while (rs.next()) out.add(mapApp(rs));
                    return out;
                }
            }
        }

        synchronized List<Map<String, Object>> receivedByDriver(long driver) throws Exception {
            String sql = "SELECT a.*, u.name AS passenger_name, r.from_place, r.to_place, r.depart_time" +
                    " FROM applications a JOIN users u ON u.id=a.passenger_id JOIN rides r ON r.id=a.ride_id" +
                    " WHERE r.driver_id=? ORDER BY a.created_at DESC";
            try (java.sql.PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setLong(1, driver);
                try (java.sql.ResultSet rs = ps.executeQuery()) {
                    List<Map<String, Object>> out = new ArrayList<>();
                    while (rs.next()) {
                        Map<String, Object> m = mapApp(rs);
                        m.put("from", rs.getString("from_place"));
                        m.put("to", rs.getString("to_place"));
                        m.put("time", rs.getString("depart_time"));
                        out.add(m);
                    }
                    return out;
                }
            }
        }

        synchronized List<Map<String, Object>> applicationsByPassenger(long passenger) throws Exception {
            String sql = "SELECT a.*, u.name AS passenger_name, r.from_place, r.to_place, r.depart_time, r.status AS ride_status," +
                    " r.fare, r.driver_id, d.name AS driver_name" +
                    " FROM applications a JOIN users u ON u.id=a.passenger_id" +
                    " JOIN rides r ON r.id=a.ride_id JOIN users d ON d.id=r.driver_id" +
                    " WHERE a.passenger_id=? ORDER BY a.created_at DESC";
            try (java.sql.PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setLong(1, passenger);
                try (java.sql.ResultSet rs = ps.executeQuery()) {
                    List<Map<String, Object>> out = new ArrayList<>();
                    while (rs.next()) {
                        Map<String, Object> m = mapApp(rs);
                        m.put("from", rs.getString("from_place"));
                        m.put("to", rs.getString("to_place"));
                        m.put("time", rs.getString("depart_time"));
                        m.put("fare", rs.getDouble("fare"));
                        m.put("driverName", rs.getString("driver_name"));
                        m.put("rideStatus", rs.getString("ride_status"));
                        Map<String, Object> pay = payment(((Number) m.get("id")).longValue());
                        m.put("paid", pay != null);
                        if (pay != null) { m.put("payMethod", pay.get("method")); m.put("payAmount", pay.get("amount")); }
                        out.add(m);
                    }
                    return out;
                }
            }
        }

        synchronized void setApplication(long id, String status) throws Exception {
            try (java.sql.PreparedStatement ps = conn.prepareStatement("UPDATE applications SET status=? WHERE id=?")) {
                ps.setString(1, status); ps.setLong(2, id); ps.executeUpdate();
            }
        }

        synchronized void takeSeat(long rideId) throws Exception {
            try (java.sql.PreparedStatement ps = conn.prepareStatement(
                    "UPDATE rides SET seats_left=seats_left-1, status=CASE WHEN seats_left-1<=0 THEN 'full' ELSE status END" +
                            " WHERE id=? AND seats_left>0")) {
                ps.setLong(1, rideId); ps.executeUpdate();
            }
        }

        synchronized void freeSeat(long rideId) throws Exception {
            try (java.sql.PreparedStatement ps = conn.prepareStatement(
                    "UPDATE rides SET seats_left=MIN(seats, seats_left+1), status=CASE WHEN status='full' THEN 'open' ELSE status END" +
                            " WHERE id=?")) {
                ps.setLong(1, rideId); ps.executeUpdate();
            }
        }

        synchronized void cancelRide(long rideId) throws Exception {
            try (java.sql.PreparedStatement ps = conn.prepareStatement("UPDATE rides SET status='cancelled' WHERE id=?")) {
                ps.setLong(1, rideId); ps.executeUpdate();
            }
            try (java.sql.PreparedStatement ps = conn.prepareStatement(
                    "UPDATE applications SET status='rejected' WHERE ride_id=? AND status='pending'")) {
                ps.setLong(1, rideId); ps.executeUpdate();
            }
        }

        synchronized int countTodayRides() throws Exception {
            String today = java.time.LocalDate.now().toString();
            try (java.sql.PreparedStatement ps = conn.prepareStatement(
                    "SELECT COUNT(*) FROM rides WHERE status='open' AND depart_time LIKE ?")) {
                ps.setString(1, today + "%");
                try (java.sql.ResultSet rs = ps.executeQuery()) { return rs.next() ? rs.getInt(1) : 0; }
            }
        }

        synchronized int countOpenRides() throws Exception {
            try (java.sql.PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM rides WHERE status='open'")) {
                try (java.sql.ResultSet rs = ps.executeQuery()) { return rs.next() ? rs.getInt(1) : 0; }
            }
        }

        synchronized int countUsers() throws Exception {
            try (java.sql.PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM users")) {
                try (java.sql.ResultSet rs = ps.executeQuery()) { return rs.next() ? rs.getInt(1) : 0; }
            }
        }
    }
}
