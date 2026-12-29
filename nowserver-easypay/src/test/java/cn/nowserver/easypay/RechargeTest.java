package cn.nowserver.easypay;

import com.google.gson.*;
import com.xbaimiao.baipay.sdk.BaiPayClient;
import com.xbaimiao.baipay.sdk.model.*;
import okhttp3.*;
import okio.Buffer;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Logger;

import static cn.nowserver.easypay.Recharge.State;
import static org.junit.jupiter.api.Assertions.*;

/** 本地网关和独立内存库，不使用真实凭据、不出网。 */
class RechargeTest {
    private static final Gson GSON = new Gson();
    private static final String GATEWAY = "bp_" + "a".repeat(24);
    private static final String MERCHANT = "1790000000000-abc123";
    private static final String LINK = Recharge.ORIGIN + "/checkout/" + "X".repeat(43);
    private static final long NOW = System.currentTimeMillis();
    private final UUID player = UUID.randomUUID();
    private final JdbcDataSource db = new JdbcDataSource();
    private OrderStore store;

    @BeforeEach void setup() throws SQLException {
        db.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        sql("CREATE TABLE point_source(source_id CHAR(36) PRIMARY KEY,category VARCHAR(24),actor VARCHAR(64),"
                + "reason VARCHAR(200),request_id VARCHAR(96) UNIQUE,node_id VARCHAR(64),player_uuid CHAR(36))");
        sql("CREATE TABLE point_ledger(player_uuid CHAR(36),source_id CHAR(36),delta BIGINT)");
        store = new OrderStore(db, "app", "lobby");
        store.init();
    }

    private void sql(String sql) throws SQLException {
        try (var c = db.getConnection(); var s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private JsonObject response(Recharge r) {
        var json = GSON.toJsonTree(r.request()).getAsJsonObject();
        json.addProperty("orderId", GATEWAY);
        json.addProperty("merchantOrderNo", MERCHANT);
        json.addProperty("checkoutUrl", LINK);
        json.addProperty("expiresAt", NOW + 10_000);
        json.addProperty("confirmationEndsAt", NOW + 40_000);
        json.addProperty("status", "PENDING");
        return json;
    }

    private Recharge pending() throws SQLException {
        Recharge r = store.reserve(player, 1000, 100, NOW);
        assertTrue(store.bind(r, GSON.fromJson(response(r), CreatedOrder.class), NOW));
        return store.due(State.PENDING, NOW, 1).getFirst();
    }

    private JsonObject paid(Recharge r) {
        JsonObject json = response(r);
        json.addProperty("status", "PAID");
        json.addProperty("payAmountCents", 999);
        json.addProperty("paidAt", NOW);
        json.addProperty("channel", "WECHAT");
        return json;
    }

    @Test void exactCentsAndBounds() {
        var rates = new Recharge.Rates(10, 10, 100000);
        assertEquals(1, rates.points(rates.parse("0.1")));
        assertEquals(11, rates.points(rates.parse("1.10")));
        assertEquals(10000, rates.points(rates.parse("1000")));
        for (String invalid : List.of("0", "0.01", "1.99", "1000.1", "1e2", "+1", "NaN", "-1", "1.005", "1.00a", " "))
            assertThrows(IllegalArgumentException.class, () -> rates.parse(invalid));
        assertThrows(IllegalArgumentException.class, () -> new Recharge.Rates(11, 10, 100000));
        assertThrows(IllegalArgumentException.class, () -> new Recharge.Rates(10, 10, 100001));
    }

    @Test void retryPreservesSnapshotAndHostedCheckout() throws SQLException {
        var original = store.reserve(player, 10, 1, NOW);
        var resumed = new OrderStore(db, "app", "lobby").reserve(player, 200, 20, NOW);
        assertEquals(original, resumed);
        assertEquals(original.id().toString(), resumed.request().getIdempotencyKey());
        assertNull(resumed.request().getChannel());
        var json = response(resumed);
        assertTrue(resumed.accepts(GSON.fromJson(json, CreatedOrder.class)));
        for (String bad : List.of(LINK.replace("https", "http"), LINK.replace(".com/", ".com.evil/"),
                LINK.replace(".com/", ".com@evil/"), LINK + "?url=x", LINK.replace(".com/", ".com:123/"))) {
            json.addProperty("checkoutUrl", bad);
            assertFalse(resumed.accepts(GSON.fromJson(json, CreatedOrder.class)));
        }
    }

    @Test void validateEveryPaymentFieldAndGrace() throws SQLException {
        var r = pending();
        var json = paid(r);
        assertEquals(State.CLAIMED, r.verify(GSON.fromJson(json, Order.class), NOW));
        for (String field : List.of("status", "orderId", "merchantOrderNo", "userId", "attach", "amountCents",
                "payAmountCents", "paidAt", "channel", "confirmationEndsAt")) {
            var bad = json.deepCopy();
            bad.remove(field);
            assertEquals(State.MANUAL, r.verify(GSON.fromJson(bad, Order.class), NOW), field);
        }
        for (int n : List.of(0, 1, 1001)) {
            json.addProperty("payAmountCents", n);
            assertEquals(State.MANUAL, r.verify(GSON.fromJson(json, Order.class), NOW));
        }
        json.addProperty("status", "EXPIRED");
        assertEquals(State.PENDING, r.verify(GSON.fromJson(json, Order.class), NOW + 20_000));
        assertEquals(State.CLOSED, r.verify(GSON.fromJson(json, Order.class), NOW + 40_000));
        assertEquals(State.CLAIMED, r.verify(GSON.fromJson(paid(r), Order.class), NOW + 60_000));
    }

    @Test void oneTransactionalWinnerAndDelayedLedger() throws Exception {
        var r = pending();
        var order = GSON.fromJson(paid(r), Order.class);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var barrier = new CyclicBarrier(2);
            Callable<Boolean> claim = () -> { barrier.await(); return store.claim(r, order, NOW); };
            var results = executor.invokeAll(List.of(claim, claim));
            assertNotEquals(results.get(0).get(), results.get(1).get());
        }
        try (var c = db.getConnection(); var s = c.createStatement();
             var rs = s.executeQuery("SELECT * FROM point_source")) {
            assertTrue(rs.next());
            assertEquals("RECHARGE", rs.getString("category"));
            assertEquals(r.id().toString(), rs.getString("source_id"));
            assertEquals(player.toString(), rs.getString("player_uuid"));
            assertFalse(rs.next());
        }
        var restarted = new OrderStore(db, "app", "other");
        assertFalse(restarted.claim(r, order, NOW));
        var claimed = restarted.due(State.CLAIMED, NOW + 5000, 1).getFirst();
        assertEquals(State.REVIEW, restarted.reconcile(claimed, NOW + 60_000));
        assertFalse(restarted.claim(r, order, NOW));
        var review = restarted.due(State.REVIEW, NOW + 120_000, 1).getFirst();
        sql("INSERT INTO point_ledger VALUES('" + player + "','" + r.id() + "',100)");
        assertEquals(State.DELIVERED, restarted.reconcile(review, NOW + 120_000));
        assertNotEquals(r.id(), store.reserve(player, 10, 1, NOW).id());
    }

    @Test void failedAuditInsertRollsBackClaim() throws SQLException {
        var r = pending();
        sql("INSERT INTO point_source(source_id) VALUES('" + r.id() + "')");
        assertThrows(SQLException.class, () -> store.claim(r, GSON.fromJson(paid(r), Order.class), NOW));
        assertEquals(r, store.due(State.PENDING, NOW, 1).getFirst());
    }

    @Test void ambiguousLedgerNeverReissues() throws SQLException {
        var r = pending();
        var order = GSON.fromJson(paid(r), Order.class);
        assertTrue(store.claim(r, order, NOW));
        var claimed = store.due(State.CLAIMED, NOW + 5000, 1).getFirst();
        sql("INSERT INTO point_ledger VALUES('" + player + "','" + r.id() + "',100),('"
                + UUID.randomUUID() + "','" + r.id() + "',99)");
        assertEquals(State.MANUAL, store.reconcile(claimed, NOW + 5000));
        assertFalse(store.claim(r, order, NOW));
    }

    /** 推进测试时钟覆盖多轮退避，不在测试期间真实等待或访问网络。 */
    private static final class Gateway implements RechargeService.Game {
        final AtomicLong now = new AtomicLong(NOW);
        final List<JsonObject> requests = new ArrayList<>();
        final List<UUID> grants = new ArrayList<>();
        final List<String> messages = new ArrayList<>();
        int status = 401;
        JsonElement result;

        RechargeService service(OrderStore store) {
            var http = new OkHttpClient.Builder().addInterceptor(chain -> {
                var req = chain.request();
                assertEquals("POST", req.method());
                var buf = new Buffer();
                req.body().writeTo(buf);
                requests.add(JsonParser.parseString(buf.readUtf8()).getAsJsonObject());
                if (requests.getLast().has("orderIds")) assertEquals("/api/v1/orders/batch", req.url().encodedPath());
                var envelope = new JsonObject();
                envelope.addProperty("code", status == 200 ? "OK" : "UNAUTHORIZED");
                envelope.add("data", result);
                return new Response.Builder().request(req).code(status).message("mock").protocol(Protocol.HTTP_1_1)
                        .body(ResponseBody.create(MediaType.get("application/json"), envelope.toString())).build();
            }).build();
            var sdk = new BaiPayClient(Recharge.ORIGIN, "app", "key", "test", http);
            return new RechargeService(store, sdk, this, Logger.getAnonymousLogger(), now::get);
        }

        public void message(UUID to, String text, String url) { messages.add(text); }
        public void grant(Recharge r) { grants.add(r.id()); }
    }

    @Test void batchOutagePreservesBothOrdersAndRecovers() throws SQLException {
        var first = pending();
        var second = store.reserve(UUID.randomUUID(), 1000, 100, NOW);
        var data = paid(second);
        data.addProperty("orderId", "bp_" + "b".repeat(24));
        data.addProperty("merchantOrderNo", "1790000000000-def456");
        assertTrue(store.bind(second, GSON.fromJson(data, CreatedOrder.class), NOW));
        var gateway = new Gateway();
        var service = gateway.service(store);
        int count = 0;
        for (int code : List.of(401, 403, 408, 429, 503, 401, 200)) {
            gateway.status = code;
            gateway.result = new JsonArray();
            service.run();
            service.run();
            assertEquals(++count, gateway.requests.size());
            assertEquals(2, gateway.requests.getLast().getAsJsonArray("orderIds").size());
            assertTrue(store.due(State.PENDING, gateway.now.get(), 10).isEmpty());
            assertEquals(2, store.due(State.PENDING, Long.MAX_VALUE, 10).size());
            assertTrue(gateway.grants.isEmpty());
            gateway.now.addAndGet(Math.min(60_000L, 3000L << (count - 1)));
        }
        gateway.result = GSON.toJsonTree(List.of(data, paid(first)));
        service.run();
        assertEquals(2, gateway.grants.size());
        assertEquals(Set.of(first.id(), second.id()), Set.copyOf(gateway.grants));
    }

    @Test void authorizationOutagePausesNewOrdersAndReusesOriginalKey() throws SQLException {
        var gateway = new Gateway();
        var service = gateway.service(store);
        service.run();
        assertTrue(service.submit(player, 1000, 100));
        assertTrue(service.submit(UUID.randomUUID(), 1000, 100));
        for (int code : List.of(401, 403, 408, 401, 403, 403, 401)) {
            gateway.status = code;
            service.run();
            assertFalse(service.submit(UUID.randomUUID(), 1000, 100));
            assertEquals(1, store.due(State.CREATING, Long.MAX_VALUE, 10).size());
            assertEquals(gateway.requests.getFirst(), gateway.requests.getLast());
            gateway.now.addAndGet(60_000);
        }
        var original = store.due(State.CREATING, Long.MAX_VALUE, 1).getFirst();
        assertEquals(7, original.failures());
        assertEquals(original.id().toString(), gateway.requests.getFirst().get("idempotencyKey").getAsString());
        gateway.status = 200;
        gateway.result = response(original);
        service.run();
        assertEquals(original.id(), store.due(State.PENDING, Long.MAX_VALUE, 1).getFirst().id());
        assertTrue(service.submit(UUID.randomUUID(), 1000, 100));
    }

    private Recharge anotherOrder(String id, String number) throws SQLException {
        var r = store.reserve(player, 1000, 100, NOW);
        var data = response(r);
        data.addProperty("orderId", id);
        data.addProperty("merchantOrderNo", number);
        assertTrue(store.bind(r, GSON.fromJson(data, CreatedOrder.class), NOW));
        return store.due(State.PENDING, NOW, 1).getFirst();
    }

    @Test void latePaymentAndRefundOnlyAlertWithoutBlockingNewOrder() throws SQLException {
        var closed = pending();
        assertTrue(store.change(closed, State.CLOSED, NOW + OrderStore.AUDIT_INTERVAL, 0));
        var delivered = anotherOrder("bp_" + "b".repeat(24), "1790000000000-bbb111");
        var refund = paid(delivered);
        refund.addProperty("orderId", delivered.gatewayId());
        refund.addProperty("merchantOrderNo", delivered.merchantNo());
        assertTrue(store.claim(delivered, GSON.fromJson(refund, Order.class), NOW));
        sql("INSERT INTO point_ledger VALUES('" + player + "','" + delivered.id() + "',100)");
        assertEquals(State.DELIVERED, store.reconcile(store.due(State.CLAIMED, NOW + 3000, 1).getFirst(), NOW + 3000));
        refund.addProperty("status", "REFUNDED");
        refund.addProperty("refundedAt", NOW + 90_000);
        var active = anotherOrder("bp_" + "c".repeat(24), "1790000000000-ccc111");
        var open = response(active);
        open.addProperty("orderId", active.gatewayId());
        open.addProperty("merchantOrderNo", active.merchantNo());

        var gateway = new Gateway();
        gateway.now.addAndGet(OrderStore.AUDIT_INTERVAL + 3000);
        gateway.status = 200;
        gateway.result = GSON.toJsonTree(List.of(refund, open, paid(closed)));
        gateway.service(store).run();
        assertEquals(2, gateway.requests.size());
        assertEquals(List.of(active.gatewayId()), GSON.fromJson(gateway.requests.getFirst().get("orderIds"), List.class));
        assertEquals(2, gateway.requests.getLast().getAsJsonArray("orderIds").size());
        assertEquals(closed.id(), store.due(State.LATE_PAID, Long.MAX_VALUE, 1).getFirst().id());
        assertEquals(delivered.id(), store.due(State.REFUND_ALERT, Long.MAX_VALUE, 1).getFirst().id());
        assertEquals(active.id(), store.reserve(player, 10, 1, NOW).id());
        assertTrue(store.auditBatch(gateway.now.get() + OrderStore.AUDIT_INTERVAL).isEmpty());
        assertTrue(gateway.messages.isEmpty());
        assertTrue(gateway.grants.isEmpty());
    }

    @Test void auditIsHourlyAndDoesNotExtendSevenDayWindow() throws SQLException {
        var closed = pending();
        assertTrue(store.change(closed, State.CLOSED, NOW + OrderStore.AUDIT_INTERVAL, 0));
        var gateway = new Gateway();
        var remote = response(closed);
        remote.addProperty("status", "EXPIRED");
        gateway.result = GSON.toJsonTree(List.of(remote));
        gateway.status = 200;
        var service = gateway.service(store);
        service.run();
        assertTrue(gateway.requests.isEmpty());
        gateway.now.addAndGet(OrderStore.AUDIT_INTERVAL);
        service.run();
        assertEquals(1, gateway.requests.size());
        gateway.now.addAndGet(60_000);
        service.run();
        assertEquals(1, gateway.requests.size());
        gateway.now.set(NOW + 6 * 24 * OrderStore.AUDIT_INTERVAL);
        service.run();
        assertEquals(2, gateway.requests.size());
        gateway.now.set(NOW + 8 * 24 * OrderStore.AUDIT_INTERVAL);
        service.run();
        assertEquals(2, gateway.requests.size());
        assertTrue(gateway.messages.isEmpty());
        assertTrue(gateway.grants.isEmpty());
    }

    /** 测试替身要求 look 先于 give，并记录调用次数。 */
    static final class Points {
        int balance, reads, writes;
        public int look(UUID player) { reads++; return balance; }
        public boolean give(UUID player, UUID source, int amount) {
            assertTrue(reads > writes);
            writes++;
            return true;
        }
    }

    @Test void overflowKeepsClaimForReviewWithoutGiving() throws Exception {
        var r = pending();
        var paid = GSON.fromJson(paid(r), Order.class);
        assertTrue(store.claim(r, paid, NOW));
        var api = new Points();
        var grant = new PointsGrant(api);
        api.balance = Integer.MAX_VALUE - r.points() + 1;
        assertEquals(PointsGrant.Result.OVERFLOW, grant.attempt(r));
        new Gateway().service(store).overflow(r);
        assertEquals(1, api.reads);
        assertEquals(0, api.writes);
        assertEquals(r.id(), store.due(State.REVIEW, NOW + 60_000, 1).getFirst().id());
        assertFalse(store.claim(r, paid, NOW));
    }

    @Test void exactLimitAllowsGivingButInvalidBalanceDoesNot() throws Exception {
        var r = pending();
        var api = new Points();
        var grant = new PointsGrant(api);
        api.balance = Integer.MAX_VALUE - r.points();
        assertEquals(PointsGrant.Result.ACCEPTED, grant.attempt(r));
        api.balance = -1;
        assertEquals(PointsGrant.Result.UNCERTAIN, grant.attempt(r));
        assertEquals(2, api.reads);
        assertEquals(1, api.writes);
    }

    @Test void sdkRoundTripAndCrashRecovery() throws SQLException {
        var r = store.reserve(player, 1000, 100, NOW - 1);
        var grants = new AtomicInteger();
        var links = new ArrayList<String>();
        var game = new RechargeService.Game() {
            public void message(UUID to, String text, String url) {
                assertEquals(player, to);
                if (url != null) links.add(url);
            }
            public void grant(Recharge current) {
                assertEquals(r.id(), current.id());
                grants.incrementAndGet();
            }
        };
        // 由真实 SDK 序列化并签名，只在传输边界截获请求。
        var http = new OkHttpClient.Builder().addInterceptor(chain -> {
            var req = chain.request();
            assertEquals("POST", req.method());
            assertNotNull(req.header("X-BaiPay-Signature"));
            var buf = new Buffer();
            req.body().writeTo(buf);
            var data = JsonParser.parseString(buf.readUtf8()).getAsJsonObject();
            var envelope = new JsonObject();
            envelope.addProperty("code", "OK");
            if (req.url().encodedPath().equals("/api/v1/orders")) {
                assertEquals(GSON.toJsonTree(r.request()), data);
                envelope.add("data", response(r));
            } else {
                assertEquals("/api/v1/orders/batch", req.url().encodedPath());
                assertEquals(GATEWAY, data.getAsJsonArray("orderIds").get(0).getAsString());
                envelope.add("data", GSON.toJsonTree(List.of(paid(r))));
            }
            return new Response.Builder().request(req).code(200).message("OK").protocol(Protocol.HTTP_1_1)
                    .body(ResponseBody.create(MediaType.get("application/json"), envelope.toString())).build();
        }).build();
        var sdk = new BaiPayClient(Recharge.ORIGIN, "app", "key", "test", http);
        for (int i = 0; i < 4; i++) new RechargeService(store, sdk, game, Logger.getAnonymousLogger()).run();
        assertEquals(List.of(LINK), links);
        assertEquals(1, grants.get());
    }
}
