package cn.nowserver.easypay;

import com.xbaimiao.baipay.sdk.BaiPayClient;
import com.xbaimiao.baipay.sdk.BaiPayException;
import com.xbaimiao.baipay.sdk.model.Order;
import com.xbaimiao.baipay.sdk.model.OrderStatus;
import java.io.IOException;
import java.sql.SQLException;
import java.sql.SQLIntegrityConstraintViolationException;
import java.util.*;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.function.LongSupplier;
import java.util.logging.Logger;
import static cn.nowserver.easypay.Recharge.State;

/** 单个后台线程轮转创建、批量查单、查账。每轮限制创建数，避免网关变慢时堆积请求。 */
final class RechargeService implements Runnable {
    enum Role {
        HUB, HOME, RESOURCE, DUNGEON;

        // 必须显式提供集群角色，绝不默认启动主城任务。
        static Role parse(String value) {
            if (value == null) throw new IllegalArgumentException();
            return valueOf(value.trim().toUpperCase(Locale.ROOT));
        }
    }

    interface Game {
        void message(UUID player, String text, String checkout);
        void grant(Recharge recharge);
        List<UUID> online();
        void notice(UUID player, String text, long until, Runnable delivered);
    }

    private record Request(UUID player, int cents, int points, long time) {}
    private final Queue<Request> requests = new ArrayBlockingQueue<>(24);
    private final OrderStore store;
    private final BaiPayClient client;
    private final Game game;
    private final Logger log;
    private final LongSupplier clock;
    private final Role role;
    private boolean initialized;
    private volatile boolean ready;
    private long resumeAt;
    private long nextAudit;
    private long nextWarning;
    private long nextNotice;

    RechargeService(OrderStore store, BaiPayClient client, Game game, Logger log, Role role, LongSupplier clock) {
        this.store = store;
        this.client = client;
        this.game = game;
        this.log = log;
        this.clock = clock;
        this.role = Objects.requireNonNull(role);
    }

    boolean submit(UUID player, int cents, int points) {
        return ready && requests.offer(new Request(player, cents, points, clock.getAsLong()));
    }

    @Override public void run() {
        try {
            if (!initialized) {
                store.init();
                initialized = true;
                log.info("梦晶充值订单服务已就绪，节点角色 " + role + "。");
            }
            long now = clock.getAsLong();
            if (role == Role.HUB) {
                for (State state : List.of(State.CLAIMED, State.REVIEW)) {
                    for (Recharge r : store.due(state, now, 100)) {
                        State result = store.reconcile(r, now);
                        if (result != State.DELIVERED && result != state) alert(r);
                    }
                }
                poll(now);
            }
            // 故障期间继续查单和对账。恢复时先用原幂等键重试，避免新请求抢在探测前落库。
            if (clock.getAsLong() >= resumeAt) {
                var retrying = role == Role.HUB ? store.due(State.CREATING, clock.getAsLong(), 1) : List.<Recharge>of();
                if (!retrying.isEmpty()) create(retrying.getFirst(), false);
                else {
                    Request req = requests.poll();
                    if (req != null) handle(req);
                }
            }
            ready = clock.getAsLong() >= resumeAt;
            if (!ready) {
                Request req;
                while ((req = requests.poll()) != null)
                    game.message(req.player, "收银台暂时不可用，本次请求未受理，请稍后再试。", null);
            } else if (role == Role.HUB && clock.getAsLong() >= nextAudit) {
                // 普通待支付订单和建单优先，巡检最多每分钟一批。
                nextAudit = clock.getAsLong() + 60_000;
                audit(clock.getAsLong());
            }
            notifyOnline(clock.getAsLong());
        } catch (Exception e) {
            ready = false;
            // 不把网关响应体、SQL 参数、配置或异常文本写入日志。
            warn("订单任务暂时失败，稍后恢复", e);
        }
    }

    /** 只给本机在线玩家取件，所有节点共用相同的投递路径。 */
    private void notifyOnline(long now) throws SQLException {
        if (now < nextNotice) return;
        nextNotice = now + 3000;
        List<UUID> online = game.online();
        for (int i = 0; i < online.size(); i += 100) {
            for (var notice : store.notices(online.subList(i, Math.min(i + 100, online.size())), now)) {
                Recharge r = notice.order();
                String text = switch (r.state()) {
                    case DELIVERED -> "充值成功，已到账 " + r.points() + " 梦晶。";
                    case CLOSED -> "订单已过期、关闭或退款，本单未发放梦晶。";
                    case REVIEW, MANUAL -> notice.overflow() ? "充值将超过梦晶余额上限，暂未发放，请联系管理员复核。"
                            : "订单待复核，请联系管理员，勿重复支付。";
                    default -> throw new IllegalStateException();
                };
                long start = clock.getAsLong();
                long until = start + 30_000;
                if (!store.lease(r, start, until)) continue;
                game.notice(r.player(), withNumber(r, text), until, () -> {
                    try {
                        store.acknowledge(r, until);
                    } catch (SQLException e) {
                        warn("充值通知回执失败", e);
                    }
                });
            }
        }
    }

    private void handle(Request req) throws SQLException {
        long now = clock.getAsLong();
        if (now - req.time > 30_000) {
            game.message(req.player, "请求排队超时，请重新输入充值命令。", null);
            return;
        }
        try {
            Recharge r = store.reserve(req.player, req.cents, req.points, now);
            switch (r.state()) {
                case CREATING, PENDING -> {
                    if (r.cents() != req.cents) {
                        tell(r, "已有 " + Recharge.yuan(r.cents()) + " 元订单，请完成或等它到期后再下单。");
                    } else if (r.state() == State.CREATING && r.failures() > 0) {
                        tell(r, "原订单正在重试，请稍后重新输入相同金额找回原链接。");
                    } else {
                        // 仅按原始幂等请求找回链接，不把收银台令牌写到数据库。
                        create(r, true);
                    }
                }
                case CLAIMED -> tell(r, "已确认付款，正在核对梦晶到账流水。");
                default -> tell(r, "上笔订单待复核，请联系管理员，勿重复支付。");
            }
        } catch (SQLException e) {
            game.message(req.player, "订单暂时无法受理，请稍后重试。", null);
            throw e;
        }
    }

    private void create(Recharge r, boolean requested) throws SQLException {
        try {
            var created = client.createOrder(r.request());
            long now = clock.getAsLong();
            if (!r.accepts(created)) {
                if (r.state() == State.CREATING) manual(r);
                else tell(r, "暂时无法获取原订单链接，请稍后重试。");
                return;
            }
            // 主城自动恢复与玩家请求可能同时返回。后台未抢到绑定就退出，玩家请求则复查绑定。
            if (r.state() == State.CREATING && !store.bind(r, created, now) && !requested) return;
            if (created.getOrderStatus() == OrderStatus.PENDING && now < created.getExpiresAt()) {
                if (!store.matchesPending(r, created)) {
                    if (requested) tell(r, "订单状态已变更，暂时无法获取链接，请勿重复支付。");
                    return;
                }
                game.message(r.player(), "订单 " + created.getMerchantOrderNo()
                        + "，面值 " + Recharge.yuan(r.cents()) + " 元，可得 " + r.points()
                        + " 梦晶。请在收银台选择渠道，按页面实付金额付款，切勿转发链接。", created.getCheckoutUrl());
            } else {
                tell(r, "付款窗口已结束，正在确认订单状态，请勿重复支付。");
            }
        } catch (SQLIntegrityConstraintViolationException conflict) {
            // 网关编号若已被其他记录占用，绝不能下发这个链接，也不能一直阻塞后续建单。
            manual(r);
        } catch (IOException | RuntimeException e) {
            boolean temporary = temporary(e);
            if (temporary) pause(r.failures());
            warn("创建或找回订单失败", e);
            if (r.state() == State.PENDING) {
                tell(r, "找回链接失败，原订单仍在查单，请稍后重试。");
            } else if (!temporary) {
                manual(r);
            } else {
                retry(r);
                // 主城重试成功时玩家可能在其他节点，需由本人按原金额找回链接。
                if (r.failures() == 0) tell(r, "收银台暂时不可用，系统会自动重试。请稍后重新输入相同金额找回原链接。");
            }
        }
    }

    private Map<String, Order> query(List<Recharge> batch) throws IOException {
        // 单笔、批量和历史巡检统一使用 POST，按网关 ID 匹配，不能依赖返回顺序。
        var byId = new HashMap<String, Order>();
        var results = client.getOrders(batch.stream().map(Recharge::gatewayId).toList());
        for (Order order : results) {
            if (order == null || order.getOrderId() == null || byId.put(order.getOrderId(), order) != null)
                throw new IOException();
        }
        return byId;
    }

    private void audit(long now) {
        try {
            var batch = store.auditBatch(now);
            if (batch.isEmpty()) return;
            var byId = query(batch);
            for (Recharge r : batch) {
                var remote = byId.get(r.gatewayId());
                State next = r.state();
                if (remote == null) {
                    warn("历史订单巡检缺项，下轮重查", "缺少对应订单号");
                } else if (r.verify(remote, now) == State.MANUAL) {
                    next = State.AUDIT_MISMATCH;
                } else if (r.state() == State.CLOSED && remote.getOrderStatus() == OrderStatus.PAID) {
                    next = State.LATE_PAID;
                } else if (r.state() == State.DELIVERED && remote.getOrderStatus() == OrderStatus.REFUNDED) {
                    next = State.REFUND_ALERT;
                }
                if (store.finishAudit(r, next, now) && next != r.state())
                    log.warning("历史充值订单需人工核对 " + r.id() + "（" + next + "），未自动调整梦晶。");
            }
        } catch (IOException | SQLException | RuntimeException e) {
            // 巡检失败不阻断正常业务，下个巡检周期再试。
            warn("历史订单巡检失败", e);
        }
    }

    private void poll(long now) throws SQLException {
        List<Recharge> batch = store.due(State.PENDING, now, 100);
        if (batch.isEmpty()) return;
        Map<String, Order> byId;
        try {
            byId = query(batch);
        } catch (IOException | RuntimeException e) {
            // 整批失败不能判定任一订单异常。保留待支付状态，即使跨过确认期也要取得明确结果。
            pause(batch.stream().mapToInt(Recharge::failures).max().orElse(0));
            warn("批量查单失败，将自动重试", e);
            for (Recharge r : batch) retry(r);
            return;
        }
        for (Recharge r : batch) {
            Order order = byId.get(r.gatewayId());
            if (order == null) {
                // 网关允许部分返回，缺失项不能用前几次全局失败的累计次数判为异常单。
                retry(r);
                if (r.failures() >= 5) warn("批量查单持续缺少订单，保留待查", "缺少对应订单号");
                continue;
            }
            long time = clock.getAsLong();
            switch (r.verify(order, time)) {
                case CLAIMED -> {
                    try {
                        if (store.claim(r, order, time)) game.grant(r);
                    } catch (SQLIntegrityConstraintViolationException conflict) {
                        // 审计来源已存在，隔离单笔订单继续处理同批其他支付。
                        manual(r);
                    }
                }
                case CLOSED -> store.change(r, State.CLOSED, time + OrderStore.AUDIT_INTERVAL, 0);
                case PENDING -> store.change(r, State.PENDING, time + 3000, 0);
                default -> manual(r);
            }
        }
    }

    private boolean temporary(Exception e) {
        if (!(e instanceof BaiPayException b)) return true;
        return switch (b.getStatus()) {
            case 401, 403, 408, 425, 429 -> true;
            default -> b.getStatus() >= 500 || "INVALID_RESPONSE".equals(b.getCode())
                    || "AMOUNT_POOL_EXHAUSTED".equals(b.getCode());
        };
    }

    private long delay(int failures) {
        return Math.min(60_000L, 3000L << Math.min(failures, 5));
    }

    private void pause(int failures) {
        ready = false;
        resumeAt = Math.max(resumeAt, clock.getAsLong() + delay(failures));
    }

    private void retry(Recharge r) throws SQLException {
        store.change(r, r.state(), clock.getAsLong() + delay(r.failures()), r.failures() + 1);
    }

    private void manual(Recharge r) throws SQLException {
        if (store.change(r, State.MANUAL, 0, r.failures())) alert(r);
    }

    void overflow(Recharge r) {
        if (role != Role.HUB) return;
        try {
            store.overflow(r.id(), clock.getAsLong());
        } catch (SQLException e) {
            // 即使此处数据库断开，持久化的 CLAIMED 仍会走常规复核流程。
            warn("余额超限订单暂未转入复核", e);
        }
    }

    private void alert(Recharge r) {
        log.warning("请核对 easypay_recharge 记录 " + r.id() + "，系统不会重复发放。");
    }

    private void tell(Recharge r, String text) {
        game.message(r.player(), withNumber(r, text), null);
    }

    private String withNumber(Recharge r, String text) {
        return text + (r.merchantNo() == null ? "" : " 订单号 " + r.merchantNo());
    }

    private void warn(String action, Exception e) {
        warn(action, e instanceof BaiPayException b ? "HTTP " + b.getStatus() : e.getClass().getSimpleName());
    }

    private void warn(String action, String detail) {
        long now = clock.getAsLong();
        if (now >= nextWarning) {
            log.warning(action + "（" + detail + "）。");
            nextWarning = now + 30_000;
        }
    }
}
