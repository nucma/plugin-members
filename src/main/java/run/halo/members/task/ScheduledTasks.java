package run.halo.members.task;

import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;

import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import run.halo.members.cache.CacheService;
import run.halo.members.cache.PendingApplicationStore;
import run.halo.members.security.RateLimitService;
import run.halo.members.cache.VerificationCodeService;
import run.halo.members.service.SettingConfigMember;
import run.halo.members.utils.RequestUtils;

/**
 * 定时任务
 * 负责清理缓存、频率限制等维护工作
 * 
 * @author Sky
 * @since 2.0.0
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ScheduledTasks {
    
    private final CacheService cacheService;
    private final RateLimitService rateLimitService;
    private final VerificationCodeService verificationCodeService;
    private final PendingApplicationStore pendingApplicationStore;
    private final SettingConfigMember settingConfigMember;
    private final run.halo.members.MemberReconciler memberReconciler;
    private final run.halo.members.service.NotificationOutboxStore outboxStore;
    private final run.halo.app.extension.ExtensionClient extensionClient;
    private final run.halo.members.service.MemberBatchService memberBatchService;

    /**
     * 插件容器不保证宿主开启 @EnableScheduling（与 StudentCountService 同因），
     * 这里自带守护调度器，随插件生命周期启停。
     */
    private volatile ScheduledExecutorService scheduler;

    @PostConstruct
    public synchronized void start() {
        if (scheduler != null && !scheduler.isShutdown()) {
            return;
        }
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "plugin-members-scheduled-cleanup");
            thread.setDaemon(true);
            return thread;
        });
        safeRun(this::refreshTrustedProxies);
        scheduler.scheduleWithFixedDelay(() -> safeRun(this::cleanupExpiredCache),
            1, 300, TimeUnit.SECONDS);
        scheduler.scheduleWithFixedDelay(() -> safeRun(this::refreshTrustedProxies),
            300, 300, TimeUnit.SECONDS);
        scheduler.scheduleWithFixedDelay(() -> safeRun(this::cleanupRateLimitRecords),
            1, 600, TimeUnit.SECONDS);
        scheduler.scheduleWithFixedDelay(() -> safeRun(this::logSystemStats),
            1, 3600, TimeUnit.SECONDS);
    }

    @PreDestroy
    public synchronized void stop() {
        ScheduledExecutorService current = scheduler;
        scheduler = null;
        if (current != null) {
            current.shutdownNow();
        }
    }

    private static void safeRun(Runnable action) {
        try {
            action.run();
        } catch (Exception error) {
            log.warn("定时清理任务执行失败: {}", error.toString());
        }
    }
    
    /** 从后台配置同步可信代理 CIDR 与第三方 IP 归属地开关，配置变更无需重启即可生效（HALO-059/222/085）。 */
    public void refreshTrustedProxies() {
        try {
            var config = settingConfigMember.getBasicConfig().block(Duration.ofSeconds(5));
            if (config != null) {
                RequestUtils.setConfiguredTrustedProxies(
                    config.getTrustedProxyCidrs() == null ? "" : config.getTrustedProxyCidrs());
                run.halo.members.service.IpRegionLocator.setRemoteLookupFromSettings(
                    config.isIpRegionRemoteLookup());
                String officialCode = config.getOfficialApplyCode();
                if (officialCode != null && !officialCode.isBlank()
                    && !run.halo.members.service.OfficialApplyBypass.isSlowHash(officialCode)) {
                    // 只提示风险，绝不打印口令内容（HALO-048）
                    log.warn("[AUDIT][OFFICIAL-BYPASS] 官方直通口令不是 pbkdf2: 120000 轮带盐慢哈希，"
                        + "已拒绝生效，请通过后台「官方直通口令」重新生成摘要");
                }
            }
        } catch (Exception e) {
            log.warn("同步安全配置失败，保留上次生效值: {}", e.toString());
        }
    }

    /**
     * 每5分钟清理一次过期缓存
     */
    public void cleanupExpiredCache() {
        try {
            cacheService.cleanup();
            outboxStore.flush();
            memberReconciler.flushSubscriptionOutbox();
            log.debug("定时清理过期缓存完成");
        } catch (Exception e) {
            log.error("清理过期缓存失败", e);
        }
    }
    
    /**
     * 每10分钟清理一次过期的频率限制记录
     */
    public void cleanupRateLimitRecords() {
        try {
            rateLimitService.cleanup();
            verificationCodeService.cleanup();
            pendingApplicationStore.cleanup();
            if (memberBatchService instanceof run.halo.members.service.impl.MemberBatchServiceImpl impl) {
                impl.cleanupExpiredImportLocks()
                    .doOnError(error -> log.warn("清理过期导入锁失败: {}", error.toString()))
                    .subscribe();
            }
            log.debug("定时清理频率限制记录完成");
        } catch (Exception e) {
            log.error("清理频率限制记录失败", e);
        }
    }
    
    /**
     * 每小时输出系统统计信息
     */
    public void logSystemStats() {
        try {
            var cacheStats = cacheService.getStats();
            log.info("系统统计 - 缓存条目数: {}", cacheStats.getTotalEntries());
            // 存量脏数据清单：伪分组、重名分组、非法状态/显示名（HALO-079）
            var dirty = run.halo.members.validation.MemberDataValidator.dirtyDataReport(
                extensionClient);
            if (!dirty.isEmpty()) {
                // 条目已由 MemberDataValidator 单行化且限量，避免大站刷无界日志/伪造日志行（HALO-079/339）
                log.warn("[AUDIT][DIRTY-DATA] 发现至多 {} 条存量脏数据（分页限量巡检）：{}",
                    dirty.size(), String.join("；", dirty));
            }
        } catch (Exception e) {
            log.error("输出系统统计信息失败", e);
        }
    }
}
