package cn.nowserver.easypay;

import com.xbaimiao.baipay.sdk.model.*;
import java.math.BigDecimal;
import java.util.UUID;

/** 订单号由网关分配；本地 UUID 同时作为幂等键和唯一梦晶来源。 */
record Recharge(UUID id, UUID player, int cents, int points, State state, String gatewayId,
                String merchantNo, long confirmUntil, int failures, long claimedAt) {
    enum State {
        CREATING, PENDING, CLAIMED, REVIEW, MANUAL, DELIVERED, CLOSED,
        LATE_PAID, REFUND_ALERT, AUDIT_MISMATCH
    }

    static final String ORIGIN = "https://pay.xbaimiao.com";

    record Rates(int perYuan, int min, int max) {
        Rates {
            if (perYuan < 10 || perYuan > 2_147_480 || perYuan % 10 != 0 ||
                    min < 10 || min > max || max > 100_000 || min % 10 != 0 || max % 10 != 0)
                throw new IllegalArgumentException();
        }

        int parse(String input) {
            // 只接受普通十进制，允许 1.10 之类的等值写法，不做四舍五入。
            if (!input.matches("[0-9]{1,4}(\\.[0-9]0?)?")) throw new IllegalArgumentException();
            int cents = new BigDecimal(input).movePointRight(2).intValueExact();
            if (cents < min || cents > max) throw new IllegalArgumentException();
            return cents;
        }

        int points(int cents) {
            return Math.toIntExact((long) cents * perYuan / 100);
        }
    }

    static String yuan(int cents) {
        return BigDecimal.valueOf(cents, 2).stripTrailingZeros().toPlainString();
    }

    private String attach() {
        return "nowserver:" + id + ":" + points;
    }

    CreateOrderRequest request() {
        return new CreateOrderRequest(cents, "梦晶充值 " + points + " 梦晶", null,
                player.toString(), attach(), null, null, id.toString());
    }

    boolean accepts(CreatedOrder data) {
        return data != null && data.getAmountCents() == cents && data.getOrderStatus() != null
                && data.getOrderId() != null && data.getOrderId().matches("bp_[A-Za-z0-9_-]{24}")
                && data.getMerchantOrderNo() != null && data.getMerchantOrderNo().matches("[0-9]{13}-[a-zA-Z0-9]{6}")
                && data.getCheckoutUrl() != null
                && data.getCheckoutUrl().matches("https://pay\\.xbaimiao\\.com/checkout/[A-Za-z0-9_-]{43}")
                && data.getExpiresAt() > 0 && data.getConfirmationEndsAt() >= data.getExpiresAt()
                && (gatewayId == null || (gatewayId.equals(data.getOrderId()) && merchantNo.equals(data.getMerchantOrderNo())));
    }

    /** 只从签名查单结果得出发放资格。超时、网络失败和过期宽限期内均不能当作支付失败。 */
    State verify(Order order, long now) {
        if (!gatewayId.equals(order.getOrderId()) || !merchantNo.equals(order.getMerchantOrderNo())
                || cents != order.getAmountCents() || !player.toString().equals(order.getUserId())
                || !attach().equals(order.getAttach()) || order.getOrderStatus() == null
                || order.getExpiresAt() <= 0 || order.getConfirmationEndsAt() < order.getExpiresAt())
            return State.MANUAL;
        return switch (order.getOrderStatus()) {
            case CLOSED, REFUNDED -> State.CLOSED;
            case EXPIRED -> now >= Math.max(confirmUntil, order.getConfirmationEndsAt()) ? State.CLOSED : State.PENDING;
            case PENDING -> State.PENDING;
            case PAID -> {
                // 监听收款可向下调整，最多接受 99 分优惠；发放数量始终按原面值快照。
                Long paid = order.getPayAmountCents();
                PaymentChannel channel = order.getPaymentChannel();
                yield paid != null && paid > 0 && paid <= cents && cents - paid <= 99
                        && (channel == PaymentChannel.ALIPAY || channel == PaymentChannel.WECHAT)
                        && order.getPaidAt() != null && order.getPaidAt() > 0 && order.getRefundedAt() == null
                        ? State.CLAIMED : State.MANUAL;
            }
        };
    }
}
