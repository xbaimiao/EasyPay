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
import static cn.nowserver.easypay.RechargeService.Role;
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
        final List<String> links = new ArrayList<>();
        final List<UUID> online = new ArrayList<>();
        Runnable beforeResponse = () -> {};
        boolean leftBeforeSend;
        int status = 401;
        JsonElement result;

        RechargeService service(OrderStore store) {
            return service(store, Role.HUB);
        }

        RechargeService service(OrderStore store, Role role) {
            var http = new OkHttpClient.Builder().addInterceptor(chain -> {
                var req = chain.request();
                assertEquals("POST", req.method());
                var buf = new Buffer();
                req.body().writeTo(buf);
                requests.add(JsonParser.parseString(buf.readUtf8()).getAsJsonObject());
                beforeResponse.run();
                if (requests.getLast().has("orderIds")) assertEquals("/api/v1/orders/batch", req.url().encodedPath());
                var envelope = new JsonObject();
                envelope.addProperty("code", status == 200 ? "OK" : "UNAUTHORIZED");
                envelope.add("data", result);
                return new Response.Builder().request(req).code(status).message("mock").protocol(Protocol.HTTP_1_1)
                        .body(ResponseBody.create(MediaType.get("application/json"), envelope.toString())).build();
            }).build();
            var sdk = new BaiPayClient(Recharge.ORIGIN, "app", "key", "test", http);
            return new RechargeService(store, sdk, this, Logger.getAnonymousLogger(), role, now::get);
        }

        public void message(UUID to, String text, String url) {
            messages.add(text);
            if (url != null) links.add(url);
        }
        public void grant(Recharge r) { grants.add(r.id()); }
        public List<UUID> online() { return online; }
        public void notice(UUID to, String text, long until, Runnable delivered) {
            assertTrue(online.contains(to));
            if (leftBeforeSend || now.get() >= until) return;
            messages.add(text);
            delivered.run();
        }
    }

    @Test void onlyKnownRolesCanStart() {
        assertThrows(IllegalArgumentException.class, () -> Role.parse(null));
        for (var invalid : List.of("", "  ", "PROXY", "HUB-1"))
            assertThrows(IllegalArgumentException.class, () -> Role.parse(invalid));
        for (Role role : Role.values()) assertEquals(role, Role.parse(role.name()));
    }

    @Test void hubBindsFirstAndPlayerRecoversSameLinkOnOtherNodes() throws SQLException {
        // 拦截家园发出的创建请求，在它返回前让主城使用原幂等键完成绑定。
        var hub = new Gateway();
        var background = hub.service(store);
        var home = new Gateway();
        var command = home.service(new OrderStore(db, "app", "home"), Role.HOME);
        command.run();
        home.status = hub.status = 200;
        home.beforeResponse = () -> {
            try {
                var creating = store.due(State.CREATING, NOW, 1).getFirst();
                home.result = hub.result = response(creating);
                background.run();
            } catch (SQLException e) {
                throw new AssertionError(e);
            }
        };
        assertTrue(command.submit(player, 1000, 100));
        command.run();
        assertEquals(List.of(LINK), home.links);
        assertEquals(hub.requests, home.requests);
        var order = store.due(State.PENDING, NOW, 1).getFirst();
        for (var role : List.of(Role.RESOURCE, Role.DUNGEON)) {
            var other = new Gateway();
            var service = other.service(new OrderStore(db, "app", role.name()), role);
            service.run();
            other.status = 200;
            other.result = response(order);
            assertTrue(service.submit(player, 2000, 200));
            service.run();
            assertTrue(other.requests.isEmpty());
            assertTrue(service.submit(player, 1000, 100));
            service.run();
            assertEquals(home.requests, other.requests);
            assertEquals(List.of(LINK), other.links);
            assertTrue(other.grants.isEmpty());
        }
        hub.result = GSON.toJsonTree(List.of(paid(order)));
        background.run();
        background.run();
        assertEquals(List.of(order.id()), hub.grants);
        sql("INSERT INTO point_ledger VALUES('" + player + "','" + order.id() + "',100)");
        home.now.addAndGet(3000);
        command.run();
        assertEquals(1, store.due(State.CLAIMED, Long.MAX_VALUE, 10).size());
        hub.now.addAndGet(3000);
        background.run();
        home.online.add(player);
        for (int i = 0; i < 3; i++) {
            home.now.addAndGet(3000);
            command.run();
            background.run();
        }
        assertEquals(1, home.messages.stream().filter(m -> m.contains("已到账 100 梦晶") && m.contains(MERCHANT)).count());
        assertEquals(1, home.requests.size());
        assertTrue(home.grants.isEmpty());
        assertEquals(List.of(order.id()), hub.grants);
        assertTrue(store.notices(List.of(player), Long.MAX_VALUE).isEmpty());
    }

    @Test void losingBindingRequiresMatchingNumbersAndPendingState() throws SQLException {
        var r = store.reserve(player, 1000, 100, NOW);
        var original = GSON.fromJson(response(r), CreatedOrder.class);
        assertTrue(store.bind(r, original, NOW));
        assertFalse(store.bind(r, original, NOW));
        assertTrue(store.matchesPending(r, original));
        for (var field : List.of("orderId", "merchantOrderNo")) {
            var changed = response(r);
            changed.addProperty(field, field.equals("orderId") ? "bp_" + "z".repeat(24) : "1790000000000-aaa111");
            assertFalse(store.matchesPending(r, GSON.fromJson(changed, CreatedOrder.class)));
        }
        assertFalse(new OrderStore(db, "other", "home").matchesPending(r, original));
        assertTrue(store.change(store.due(State.PENDING, NOW, 1).getFirst(), State.CLOSED, NOW, 0));
        assertFalse(store.matchesPending(r, original));
    }

    @Test void noticeFollowsPlayerAndDoesNotTriggerAuditOrRetry() throws SQLException {
        var r = pending();
        assertTrue(store.change(r, State.CLOSED, NOW, 0));
        store.reserve(UUID.randomUUID(), 1000, 100, NOW);
        var home = new Gateway();
        home.online.add(player);
        home.leftBeforeSend = true;
        home.service(store, Role.HOME).run();
        assertTrue(home.messages.isEmpty());
        var other = new Gateway();
        var service = other.service(new OrderStore(db, "app", "resource"), Role.RESOURCE);
        other.online.add(player);
        service.run();
        assertTrue(other.messages.isEmpty());
        other.now.addAndGet(30_000);
        other.online.clear();
        other.online.add(UUID.randomUUID());
        service.run();
        assertTrue(other.messages.isEmpty());
        other.online.add(player);
        for (int i = 0; i < 2; i++) {
            other.now.addAndGet(30_000);
            service.run();
        }
        assertEquals(1, other.messages.size());
        assertTrue(other.messages.getFirst().contains("关闭"));
        assertTrue(home.requests.isEmpty() && other.requests.isEmpty());
        assertTrue(home.grants.isEmpty() && other.grants.isEmpty());
    }

    @Test void reviewGoesOnlyToCurrentNodeAndDoesNotRepeatOnRecheck() throws SQLException {
        var r = pending();
        assertTrue(store.claim(r, GSON.fromJson(paid(r), Order.class), NOW));
        var hub = new Gateway();
        var background = hub.service(store);
        var node = new Gateway();
        node.online.add(player);
        var commands = node.service(new OrderStore(db, "app", "dungeon"), Role.DUNGEON);
        for (int i = 0; i < 3; i++) {
            hub.now.addAndGet(60_000);
            node.now.set(hub.now.get());
            background.run();
            commands.run();
        }
        assertEquals(1, node.messages.size());
        assertTrue(node.messages.getFirst().contains("复核"));
        assertTrue(hub.messages.isEmpty());
        assertTrue(hub.grants.isEmpty() && node.grants.isEmpty());
    }

    @Test void reviewDoesNotRepeatOrConsumeNewerResult() throws SQLException {
        var r = pending();
        assertTrue(store.claim(r, GSON.fromJson(paid(r), Order.class), NOW));
        assertTrue(store.overflow(r.id(), NOW));
        var notice = store.notices(List.of(player), NOW).getFirst();
        assertTrue(notice.overflow());
        assertTrue(store.lease(notice.order(), NOW, NOW + 30_000));
        assertFalse(store.lease(notice.order(), NOW, NOW + 30_000));
        assertEquals(State.REVIEW, store.reconcile(notice.order(), NOW + 60_000));
        assertTrue(store.notices(List.of(player), NOW).isEmpty());
        sql("INSERT INTO point_ledger VALUES('" + player + "','" + r.id() + "',100)");
        assertEquals(State.DELIVERED, store.reconcile(notice.order(), NOW + 120_000));
        store.acknowledge(notice.order(), NOW + 30_000);
        assertEquals(State.DELIVERED, store.notices(List.of(player), NOW + 120_000).getFirst().order().state());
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

    @Test void homeOutageExplainsHowToRecoverAfterHubRetry() throws SQLException {
        var home = new Gateway();
        var commands = home.service(new OrderStore(db, "app", "home"), Role.HOME);
        commands.run();
        assertTrue(commands.submit(player, 1000, 100));
        home.status = 503;
        commands.run();
        assertTrue(home.messages.getFirst().contains("稍后重新输入相同金额找回原链接"));
        var original = store.due(State.CREATING, NOW + 3000, 1).getFirst();
        var hub = new Gateway();
        hub.now.addAndGet(3000);
        hub.status = 200;
        hub.result = response(original);
        hub.service(store).run();
        assertTrue(home.links.isEmpty());
        home.now.addAndGet(5000);
        commands.run();
        home.status = 200;
        home.result = response(original);
        assertTrue(commands.submit(player, 1000, 100));
        commands.run();
        assertEquals(home.requests.getFirst(), hub.requests.getFirst());
        assertEquals(home.requests.getFirst(), home.requests.getLast());
        assertEquals(List.of(LINK), home.links);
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
        // 直接核对通知表，避免联表过滤掉失效记录而使测试误通过。
        try (var c = db.getConnection(); var s = c.createStatement();
             var rs = s.executeQuery("SELECT COUNT(*) FROM easypay_notice")) {
            assertTrue(rs.next());
            assertEquals(0, rs.getInt(1));
        }
        assertEquals(active.id(), store.reserve(player, 10, 1, NOW).id());
        assertTrue(store.auditBatch(gateway.now.get() + OrderStore.AUDIT_INTERVAL).isEmpty());
        assertTrue(gateway.messages.isEmpty());
        assertTrue(gateway.grants.isEmpty());
    }

    @Test void auditMismatchOnlyRevokesTheHistoricalNotice() throws SQLException {
        var closed = pending();
        assertTrue(store.change(closed, State.CLOSED, NOW, 0));
        var history = store.auditBatch(NOW).getFirst();
        var active = anotherOrder("bp_" + "b".repeat(24), "1790000000000-bbb111");
        assertTrue(store.change(active, State.MANUAL, 0, 0));
        assertTrue(store.finishAudit(history, State.CLOSED, NOW));
        assertEquals(2, store.notices(List.of(player), NOW).size());
        assertTrue(store.finishAudit(history, State.AUDIT_MISMATCH, NOW + OrderStore.AUDIT_INTERVAL));
        assertFalse(store.finishAudit(history, State.AUDIT_MISMATCH, NOW + OrderStore.AUDIT_INTERVAL));
        assertEquals(active.id(), store.reserve(player, 10, 1, NOW).id());
        try (var c = db.getConnection(); var s = c.createStatement();
             var rs = s.executeQuery("SELECT order_id FROM easypay_notice")) {
            assertTrue(rs.next());
            assertEquals(active.id().toString(), rs.getString(1));
            assertFalse(rs.next());
        }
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
            public List<UUID> online() { return List.of(); }
            public void notice(UUID to, String text, long until, Runnable delivered) { fail(); }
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
        for (int i = 0; i < 4; i++)
            new RechargeService(store, sdk, game, Logger.getAnonymousLogger(), Role.HUB, System::currentTimeMillis).run();
        assertEquals(List.of(LINK), links);
        assertEquals(1, grants.get());
    }
}
