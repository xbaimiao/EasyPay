package cn.nowserver.easypay;

import com.xbaimiao.baipay.sdk.model.CreatedOrder;
import com.xbaimiao.baipay.sdk.model.Order;
import javax.sql.DataSource;
import java.sql.*;
import java.util.*;
import static cn.nowserver.easypay.Recharge.State;

/** 所有状态更新都带旧状态条件，停机恢复和多节点查询不会重复取得发放权。 */
final class OrderStore {
    static final long AUDIT_INTERVAL = 3_600_000L;
    private final DataSource db;
    private final String app;
    private final String node;

    OrderStore(DataSource db, String app, String node) {
        this.db = db;
        this.app = app;
        this.node = node;
    }

    void init() throws SQLException {
        try (var c = db.getConnection(); var s = c.createStatement()) {
            // 缺少原有审计表时拒绝受理，不自行创建替代账本。
            s.execute("SELECT source_id,category,actor,reason,request_id,node_id,player_uuid FROM point_source WHERE 1=0");
            s.execute("SELECT player_uuid,delta,source_id FROM point_ledger WHERE 1=0");
            s.execute("""
                    CREATE TABLE IF NOT EXISTS easypay_recharge (
                        id CHAR(36) PRIMARY KEY, app_id VARCHAR(100) NOT NULL,
                        player_uuid CHAR(36) NOT NULL, active_player CHAR(36) UNIQUE,
                        cents INT NOT NULL, points INT NOT NULL, state VARCHAR(16) NOT NULL,
                        gateway_id VARCHAR(64) UNIQUE, merchant_no VARCHAR(64) UNIQUE,
                        confirm_until BIGINT NOT NULL DEFAULT 0, paid_cents INT, channel VARCHAR(16),
                        created_ms BIGINT NOT NULL, claimed_ms BIGINT, updated_ms BIGINT NOT NULL,
                        next_ms BIGINT NOT NULL, failures INT NOT NULL DEFAULT 0,
                        INDEX easypay_due (app_id,state,next_ms)
                    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin
                    """);
        }
    }

    private static int update(Connection c, String sql, Object... params) throws SQLException {
        try (var s = c.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) s.setObject(i + 1, params[i]);
            return s.executeUpdate();
        }
    }

    private static Recharge row(ResultSet rs) throws SQLException {
        return new Recharge(UUID.fromString(rs.getString("id")), UUID.fromString(rs.getString("player_uuid")),
                rs.getInt("cents"), rs.getInt("points"), State.valueOf(rs.getString("state")),
                rs.getString("gateway_id"), rs.getString("merchant_no"), rs.getLong("confirm_until"),
                rs.getInt("failures"), rs.getLong("claimed_ms"));
    }

    /** 唯一的活跃玩家列在终态清空。同一玩家重复输入只找回已有订单。 */
    Recharge reserve(UUID player, int cents, int points, long now) throws SQLException {
        try (var c = db.getConnection()) {
            try {
                update(c, """
                        INSERT INTO easypay_recharge
                        (id,app_id,player_uuid,active_player,cents,points,state,created_ms,updated_ms,next_ms)
                        VALUES (?,?,?,?,?,?,'CREATING',?,?,?)
                        """, UUID.randomUUID().toString(), app, player.toString(), player.toString(), cents, points, now, now, now);
            } catch (SQLIntegrityConstraintViolationException existing) {
                // 仅允许继续读取当前应用、当前玩家的活跃记录。
            }
            try (var s = c.prepareStatement("SELECT * FROM easypay_recharge WHERE active_player=? AND app_id=?")) {
                s.setString(1, player.toString());
                s.setString(2, app);
                try (var rs = s.executeQuery()) {
                    if (!rs.next()) throw new SQLException("当前应用无可用订单");
                    return row(rs);
                }
            }
        }
    }

    List<Recharge> due(State state, long now, int limit) throws SQLException {
        try (var c = db.getConnection(); var s = c.prepareStatement("""
                SELECT * FROM easypay_recharge WHERE app_id=? AND state=? AND next_ms<=?
                ORDER BY next_ms,id LIMIT ?
                """)) {
            s.setString(1, app);
            s.setString(2, state.name());
            s.setLong(3, now);
            s.setInt(4, limit);
            try (var rs = s.executeQuery()) {
                var result = new ArrayList<Recharge>();
                while (rs.next()) result.add(row(rs));
                return result;
            }
        }
    }

    /** 巡检只读最近七天关单或发放完成的订单。正常巡检不能刷新七天起算时间。 */
    List<Recharge> auditBatch(long now) throws SQLException {
        try (var c = db.getConnection(); var s = c.prepareStatement("""
                SELECT * FROM easypay_recharge WHERE app_id=? AND state IN ('CLOSED','DELIVERED')
                AND active_player IS NULL AND updated_ms>=? AND next_ms<=?
                ORDER BY next_ms,id LIMIT 50
                """)) {
            s.setString(1, app);
            s.setLong(2, now - 7 * 24 * AUDIT_INTERVAL);
            s.setLong(3, now);
            try (var rs = s.executeQuery()) {
                var result = new ArrayList<Recharge>();
                while (rs.next()) result.add(row(rs));
                return result;
            }
        }
    }

    /** 隔离历史订单的告警路径，永不重建玩家占位或重新进入发放流程。 */
    boolean finishAudit(Recharge r, State next, long now) throws SQLException {
        if (r.state() != State.CLOSED && r.state() != State.DELIVERED) throw new IllegalArgumentException();
        try (var c = db.getConnection()) {
            if (next == r.state()) {
                return update(c, """
                        UPDATE easypay_recharge SET next_ms=?
                        WHERE id=? AND state=? AND active_player IS NULL AND next_ms<=?
                        """, now + AUDIT_INTERVAL, r.id().toString(), r.state().name(), now) == 1;
            }
            if (next != State.LATE_PAID && next != State.REFUND_ALERT && next != State.AUDIT_MISMATCH)
                throw new IllegalArgumentException();
            return update(c, """
                    UPDATE easypay_recharge SET state=?,updated_ms=?,next_ms=0
                    WHERE id=? AND state=? AND active_player IS NULL
                    """, next.name(), now, r.id().toString(), r.state().name()) == 1;
        }
    }

    boolean bind(Recharge r, CreatedOrder created, long now) throws SQLException {
        try (var c = db.getConnection()) {
            return update(c, """
                    UPDATE easypay_recharge SET gateway_id=?,merchant_no=?,confirm_until=?,state='PENDING',
                    updated_ms=?,next_ms=?,failures=0 WHERE id=? AND state='CREATING'
                    """, created.getOrderId(), created.getMerchantOrderNo(), created.getConfirmationEndsAt(),
                    now, now, r.id().toString()) == 1;
        }
    }

    boolean change(Recharge r, State next, long due, int failures) throws SQLException {
        // 未知结果保留占位，防止玩家在未核实前再次付款。
        String active = next == State.CLOSED || next == State.DELIVERED ? null : r.player().toString();
        try (var c = db.getConnection()) {
            return update(c, """
                    UPDATE easypay_recharge SET state=?,active_player=?,updated_ms=?,next_ms=?,failures=?
                    WHERE id=? AND state=?
                    """, next.name(), active, System.currentTimeMillis(), due, failures, r.id().toString(), r.state().name()) == 1;
        }
    }

    /** 只有成功提交来源和抢占状态的调用者能排入一次主线程 give。提交结果不明时也绝不补发。 */
    boolean claim(Recharge r, Order paid, long now) throws SQLException {
        if (r.state() != State.PENDING || r.verify(paid, now) != State.CLAIMED) return false;
        try (var c = db.getConnection()) {
            c.setAutoCommit(false);
            try {
                int rows = update(c, """
                        UPDATE easypay_recharge SET state='CLAIMED',claimed_ms=?,updated_ms=?,next_ms=?,
                        paid_cents=?,channel=?,failures=0 WHERE id=? AND state='PENDING'
                        AND player_uuid=? AND gateway_id=? AND merchant_no=? AND cents=? AND points=?
                        """, now, now, now + 2000, paid.getPayAmountCents(), paid.getPaymentChannel().name(),
                        r.id().toString(), r.player().toString(), r.gatewayId(), r.merchantNo(), r.cents(), r.points());
                if (rows == 0) {
                    c.rollback();
                    return false;
                }
                update(c, """
                        INSERT INTO point_source(source_id,category,actor,reason,request_id,node_id,player_uuid)
                        VALUES (?,'RECHARGE','EasyPay',?,?,?,?)
                        """, r.id().toString(), "梦晶充值 " + r.merchantNo(), "baipay:" + r.gatewayId(),
                        node, r.player().toString());
                c.commit();
                return true;
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            }
        }
    }

    /** 主线程余额检查未通过，只转复核，不能释放已抢占的来源。 */
    boolean overflow(UUID id, long now) throws SQLException {
        try (var c = db.getConnection()) {
            return update(c, """
                    UPDATE easypay_recharge SET state='REVIEW',updated_ms=?,next_ms=?
                    WHERE id=? AND state='CLAIMED'
                    """, now, now + 60_000, id.toString()) == 1;
        }
    }

    /** 同一来源只能对应一条精准匹配的正向流水。复核只读流水，不调用发放接口。 */
    State reconcile(Recharge r, long now) throws SQLException {
        if (r.state() != State.CLAIMED && r.state() != State.REVIEW) throw new IllegalArgumentException();
        State next;
        try (var c = db.getConnection(); var s = c.prepareStatement(
                "SELECT player_uuid,delta FROM point_ledger WHERE source_id=? LIMIT 2")) {
            s.setString(1, r.id().toString());
            try (var rs = s.executeQuery()) {
                if (rs.next()) {
                    next = r.player().toString().equals(rs.getString(1)) && rs.getLong(2) == r.points() && !rs.next()
                            ? State.DELIVERED : State.MANUAL;
                } else {
                    next = now - r.claimedAt() >= 60_000 || r.state() == State.REVIEW ? State.REVIEW : State.CLAIMED;
                }
            }
        }
        long delay = switch (next) {
            case DELIVERED -> AUDIT_INTERVAL;
            case REVIEW -> 60_000;
            default -> 3000;
        };
        return change(r, next, now + delay, 0) ? next : r.state();
    }
}
