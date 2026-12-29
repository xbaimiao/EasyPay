package cn.nowserver.easypay;

import com.mysql.cj.jdbc.MysqlDataSource;
import com.xbaimiao.baipay.sdk.BaiPayClient;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import okhttp3.OkHttpClient;
import org.bukkit.Bukkit;
import org.bukkit.command.*;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import java.io.File;
import java.util.*;
import java.util.concurrent.*;

/** 各游戏节点的命令入口。只有主城会初始化并调用 PlayerPoints 接口。 */
public final class EasyPay extends JavaPlugin implements RechargeService.Game {
    private final Map<UUID, Long> cooldowns = new HashMap<>();
    private Recharge.Rates rates;
    private PointsGrant points;
    private RechargeService service;
    private ScheduledExecutorService worker;
    private HikariDataSource db;
    private OkHttpClient http;
    private volatile boolean running;
    private volatile List<UUID> online = List.of();

    @Override public void onEnable() {
        try {
            var role = RechargeService.Role.parse(System.getenv("NODE_ROLE"));
            saveDefaultConfig();
            // 显式加载配置，避免 YAML 解析错误时把含密钥的原行输出到日志。
            var cfg = new YamlConfiguration();
            cfg.load(new File(getDataFolder(), "config.yml"));
            String base = required(cfg.getString("baipay.base-url"));
            if (!base.equals(Recharge.ORIGIN) && !base.equals(Recharge.ORIGIN + "/")) throw new IllegalArgumentException();
            String app = required(cfg.getString("baipay.app-id"));
            String key = required(cfg.getString("baipay.key-id"));
            String secret = required(cfg.getString("baipay.api-secret"));
            if (app.length() > 100) throw new IllegalArgumentException();
            rates = new Recharge.Rates(number(cfg, "points-per-yuan"), number(cfg, "min-cents"), number(cfg, "max-cents"));
            if (role == RechargeService.Role.HUB) {
                var plugin = Objects.requireNonNull(Bukkit.getPluginManager().getPlugin("PlayerPoints"));
                points = new PointsGrant(plugin.getClass().getMethod("getAPI").invoke(plugin));
            }
            String node = required(System.getenv("NODE_ID"));
            if (node.length() > 64) throw new IllegalArgumentException();
            db = database();
            http = new OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
                    .callTimeout(12, TimeUnit.SECONDS).connectTimeout(4, TimeUnit.SECONDS).build();
            var client = new BaiPayClient(base, app, key, secret, http);
            service = new RechargeService(new OrderStore(db, app, node), client, this, getLogger(), role, System::currentTimeMillis);
            worker = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("EasyPay-IO").factory());
            running = true;
            // 只在主线程访问在线玩家，异步查询只持有不可变的 UUID 快照。
            Bukkit.getScheduler().runTaskTimer(this, () ->
                    online = Bukkit.getOnlinePlayers().stream().map(Player::getUniqueId).toList(), 1L, 60L);
            worker.scheduleWithFixedDelay(service, 0, 1, TimeUnit.SECONDS);
        } catch (Exception | LinkageError e) {
            getLogger().severe("充值服务初始化失败，请检查应用配置、NODE_ROLE、节点环境及 PlayerPoints 版本（"
                    + e.getClass().getSimpleName() + "）。");
            Bukkit.getPluginManager().disablePlugin(this);
        }
    }

    private static int number(YamlConfiguration cfg, String key) {
        if (!(cfg.get("recharge." + key) instanceof Integer value)) throw new IllegalArgumentException();
        return value;
    }

    private static String required(String value) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException();
        return value;
    }

    private static HikariDataSource database() {
        var mysql = new MysqlDataSource();
        String host = required(System.getenv("MYSQL_HOST"));
        String name = required(System.getenv("MYSQL_DB"));
        int port = Integer.parseInt(System.getenv().getOrDefault("MYSQL_PORT", "3306"));
        if (port < 1 || port > 65535) throw new IllegalArgumentException();
        mysql.setURL("jdbc:mysql://" + host + ":" + port + "/" + name
                + "?characterEncoding=utf8&serverTimezone=UTC&allowPublicKeyRetrieval=true&connectTimeout=4000&socketTimeout=8000");
        mysql.setUser(required(System.getenv("MYSQL_USER")));
        mysql.setPassword(required(System.getenv("MYSQL_PASSWORD")));
        var pool = new HikariConfig();
        pool.setDataSource(mysql);
        pool.setMaximumPoolSize(2);
        pool.setMinimumIdle(1);
        pool.setConnectionTimeout(5000);
        pool.setInitializationFailTimeout(-1);
        pool.setPoolName("EasyPay");
        return new HikariDataSource(pool);
    }

    @Override public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player player) || !player.isOnline() || !player.hasPermission("easypay.recharge")) {
            sender.sendMessage("只有获准的在线玩家可以为本人充值。");
            return true;
        }
        int cents;
        try {
            if (args.length != 1) throw new IllegalArgumentException();
            cents = rates.parse(args[0]);
        } catch (IllegalArgumentException e) {
            player.sendMessage("用法 /recharge <金额>，单笔 " + Recharge.yuan(rates.min()) + " 至 "
                    + Recharge.yuan(rates.max()) + " 元，按 0.1 元递增。每元 " + rates.perYuan() + " 梦晶。");
            return true;
        }
        long now = System.nanoTime();
        UUID id = player.getUniqueId();
        cooldowns.values().removeIf(deadline -> now - deadline >= 0);
        if (cooldowns.containsKey(id)) {
            player.sendMessage("操作太快，请等 5 秒再试。");
        } else if (running && service.submit(id, cents, rates.points(cents))) {
            cooldowns.put(id, now + TimeUnit.SECONDS.toNanos(5));
            player.sendMessage("正在查询或创建本人的梦晶订单，请稍候。");
        } else {
            player.sendMessage("充值服务繁忙，请稍后再试。");
        }
        return true;
    }

    @Override public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        return List.of();
    }

    @Override public void message(UUID player, String text, String checkout) {
        if (!running) return;
        Bukkit.getScheduler().runTask(this, () -> {
            Player online = Bukkit.getPlayer(player);
            if (online == null || !online.isOnline()) return;
            online.sendMessage(Component.text(text, NamedTextColor.GOLD));
            if (checkout != null) {
                online.sendMessage(Component.text("【点击打开 BaiPay 收银台】", NamedTextColor.AQUA)
                        .decorate(TextDecoration.UNDERLINED).clickEvent(ClickEvent.openUrl(checkout)));
            }
        });
    }

    @Override public List<UUID> online() {
        return online;
    }

    @Override public void notice(UUID player, String text, long until, Runnable delivered) {
        if (!running) return;
        Bukkit.getScheduler().runTask(this, () -> {
            var recipient = Bukkit.getPlayer(player);
            // 快照之后可能已换服。未投递的通知留给新节点再次领取。
            if (recipient == null || !recipient.isOnline() || System.currentTimeMillis() >= until) return;
            recipient.sendMessage(Component.text(text, NamedTextColor.GOLD));
            worker.execute(delivered);
        });
    }

    @Override public void grant(Recharge r) {
        if (!running || points == null) return;
        Bukkit.getScheduler().runTask(this, () -> {
            // 原生 UUID 接口支持离线玩家。返回值和异常均不能证明是否入账，只等账本。
            switch (points.attempt(r)) {
                case ACCEPTED -> { /* 仍需等待唯一流水确认。 */ }
                case OVERFLOW -> {
                    getLogger().warning("梦晶余额将超过上限，未调用发放，订单待复核 " + r.id());
                    worker.execute(() -> service.overflow(r));
                }
                case UNCERTAIN -> getLogger().warning("PlayerPoints 调用结果未确认，等待核对 " + r.id());
            }
        });
    }

    @Override public void onDisable() {
        running = false;
        if (worker != null) worker.shutdownNow();
        if (http != null) {
            http.dispatcher().cancelAll();
            http.connectionPool().evictAll();
            http.dispatcher().executorService().shutdown();
        }
        if (db != null) db.close();
    }
}
