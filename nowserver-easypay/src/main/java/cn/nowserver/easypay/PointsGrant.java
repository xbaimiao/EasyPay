package cn.nowserver.easypay;

import java.lang.reflect.Method;
import java.util.UUID;

/** 仅在主线程调用，读取失败、异常余额或超上限时均不调用 give。 */
final class PointsGrant {
    enum Result { ACCEPTED, OVERFLOW, UNCERTAIN }

    private final Object api;
    private final Method look;
    private final Method give;

    PointsGrant(Object api) throws NoSuchMethodException {
        this.api = api;
        look = api.getClass().getMethod("look", UUID.class);
        give = api.getClass().getMethod("give", UUID.class, UUID.class, int.class);
    }

    Result attempt(Recharge r) {
        try {
            Object value = look.invoke(api, r.player());
            if (!(value instanceof Integer balance) || balance < 0 || r.points() <= 0) return Result.UNCERTAIN;
            if ((long) balance + r.points() > Integer.MAX_VALUE) return Result.OVERFLOW;
            if (Boolean.TRUE.equals(give.invoke(api, r.player(), r.id(), r.points()))) return Result.ACCEPTED;
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            // 不根据异常推断是否入账，更不能再次尝试发放。
        }
        return Result.UNCERTAIN;
    }
}
