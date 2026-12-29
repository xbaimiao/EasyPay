# EasyPay 主城版

本目录单独构建，使用 JDK 21 和内置 Gradle Wrapper。首次构建通过环境变量 `BAI_MAVEN_USER`、`BAI_MAVEN_PASSWORD` 或用户 Gradle 属性 `BaiUser`、`BaiPassword` 读取私服凭据。该凭据仅供构建时获取 BaiPay SDK 2.0.0。

```powershell
.\gradlew.bat --max-workers=1 test shadowJar
```

将 `build/libs/EasyPay-nowserver.jar` 仅安装到主城，勿与另一份 EasyPay 同时启用。SDK、HTTP 客户端和 JDBC 组件随包提供，运行时需要 Paper、PlayerPoints 3.3.5、MySQL 中现有的点券审计表及触发器。插件启动时创建 InnoDB 表 `easypay_recharge`。节点需要提供 `MYSQL_HOST`、`MYSQL_USER`、`MYSQL_PASSWORD`、`MYSQL_DB`、`NODE_ID`，可选 `MYSQL_PORT` 默认为 3306。按模板填写 `plugins/EasyPay/config.yml` 后重启，缺少凭据时不会受理。

玩家可用 `/recharge 0.1`、`/充值 0.1` 或 `/chongzhi 0.1`。权限 `easypay.recharge` 默认开放，每人 5 秒限一次。重复输入同金额可找回未到期的收银台链接。实际可用渠道以托管页面为准。客户端断开后仍按原 UUID 处理，重新上线后可查梦晶余额。

## 订单与核对

- 先持久化面值、梦晶数、玩家和本地订单 UUID，再以同一 UUID 作为幂等键发起创建。链接只发给本人，不入库。单笔和多笔统一使用 SDK 的 POST 批量查单，每批最多 100 笔。无需入站回调或 GET 探针。
- 只对数据匹配的 PAID 订单申请发放。监听渠道允许实付比面值低至多 99 分且必须大于零，超出范围进入人工复核。过期订单等到网关确认期结束，超时、断网和重启后仍按数据库状态恢复。
- 批量查单遇到 401、403、408 等网关错误时保留 PENDING，按 3 至 60 秒退避并限频告警。创建时遇到鉴权故障暂缓受理新请求，原订单保留 CREATING，恢复时沿用同一幂等键。有持续鉴权告警时检查应用状态、凭据和节点时钟。
- 先提交 CLAIMED 和 RECHARGE 来源，再排入主线程。发放前调用 PlayerPoints 的 `look(UUID)`，若余额加应发数超过 2147483647 则跳过发放并转 REVIEW。以 `easypay_recharge.id = point_source.source_id = point_ledger.source_id` 核对唯一流水、玩家 UUID 和梦晶增量，匹配才进入 DELIVERED。
- 60 秒没有流水转 REVIEW，每分钟继续查账。身份、金额、网关编号、审计来源或流水冲突等异常转 MANUAL。两种状态均保留玩家占位，不重发。若提交后、调用前停机，可能尚未发放，须按商户订单号和来源 UUID 核实。禁止仅根据 API 返回值、时间或余额推断成功，也不要将订单重置为 PENDING。
- CLOSED 表示付款前关闭、确认期后过期，或发放前查到退款。更换应用前先核清存量订单。

## 历史订单巡检

优先处理正常待付款订单，再用同一 POST 批查接口巡检最近 7 天内转入 CLOSED 或 DELIVERED 的记录。每笔按 `next_ms` 间隔一小时，最多每分钟一批、每批 50 笔。积压或网关故障可能延迟巡检，正常巡检不会延长七天窗口。

关单后查到付款记为 LATE_PAID，发放后查到退款记为 REFUND_ALERT，回执字段不符记为 AUDIT_MISMATCH。三种状态均为独立的人工核对终态，仅写入订单表并记录后台告警。巡检不会通知玩家、占用当前订单、补发或扣回梦晶。管理员应按告警中的本地订单 UUID、商户订单号、网关回执及梦晶流水核实。
