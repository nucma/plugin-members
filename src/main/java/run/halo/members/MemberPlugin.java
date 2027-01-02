package run.halo.members;

import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;

import run.halo.app.extension.Scheme;
import run.halo.app.extension.SchemeManager;
import run.halo.app.extension.index.IndexSpecs;
import run.halo.app.plugin.BasePlugin;
import run.halo.app.plugin.PluginContext;
import run.halo.members.cache.CacheService;
import run.halo.members.cache.VerificationCodeService;
import run.halo.members.security.RateLimitService;
import run.halo.members.security.captcha.MemberCaptchaStore;

/**
 * 成员管理插件主类
 * @since 1.0.0
 */
@Component
public class MemberPlugin extends BasePlugin {

    private final SchemeManager schemeManager;
    private final CacheService cacheService;
    private final VerificationCodeService verificationCodeService;
    private final RateLimitService rateLimitService;
    private final MemberCaptchaStore captchaStore;
    private final run.halo.members.task.ScheduledTasks scheduledTasks;
    private final run.halo.members.cache.PendingApplicationStore pendingApplicationStore;

    public MemberPlugin(PluginContext pluginContext, SchemeManager schemeManager,
        CacheService cacheService, VerificationCodeService verificationCodeService,
        RateLimitService rateLimitService, MemberCaptchaStore captchaStore,
        run.halo.members.task.ScheduledTasks scheduledTasks,
        run.halo.members.cache.PendingApplicationStore pendingApplicationStore) {
        super(pluginContext);
        this.schemeManager = schemeManager;
        this.cacheService = cacheService;
        this.verificationCodeService = verificationCodeService;
        this.rateLimitService = rateLimitService;
        this.captchaStore = captchaStore;
        this.scheduledTasks = scheduledTasks;
        this.pendingApplicationStore = pendingApplicationStore;
    }

    @Override
    public void start() {
        // 注册 Member、MemberGroup 和自助提交定时任务扩展
        //
        // 除状态外，QQ / 邮箱 / 分组 / 学校也要建索引：匿名提交的重复检测原来靠
        // listAll 全表读进内存再 filter，成员越多越慢，且每个请求都重复一遍。
        // 索引值统一做 trim（邮箱再转小写），这样查询侧不必依赖写入时的原始大小写。
        schemeManager.register(Member.class, indexSpecs -> {
            indexSpecs.add(IndexSpecs.<Member, String>single("spec.status", String.class)
                .indexFunc(member -> member.getSpec() == null
                    ? null : member.getSpec().getStatus()));
            indexSpecs.add(IndexSpecs.<Member, String>single("spec.qq", String.class)
                .indexFunc(member -> member.getSpec() == null
                    ? null : StringUtils.trimToNull(member.getSpec().getQq())));
            indexSpecs.add(IndexSpecs.<Member, String>single("spec.email", String.class)
                .indexFunc(member -> member.getSpec() == null
                    ? null : StringUtils.trimToNull(
                        StringUtils.lowerCase(member.getSpec().getEmail()))));
            indexSpecs.add(IndexSpecs.<Member, String>single("spec.groupName", String.class)
                .indexFunc(member -> member.getSpec() == null
                    ? null : StringUtils.trimToNull(member.getSpec().getGroupName())));
            indexSpecs.add(IndexSpecs.<Member, String>single("spec.school", String.class)
                .indexFunc(member -> member.getSpec() == null
                    ? null : StringUtils.trimToNull(member.getSpec().getSchool())));
            // 认领令牌也要建索引：认领链接是匿名入口，validateToken 原来每次都全表扫成员。
            // 令牌是 256 位随机串，索引条目数与成员数一一对应，不会膨胀。
            indexSpecs.add(IndexSpecs.<Member, String>single("annotations.claimToken", String.class)
                .indexFunc(member -> {
                    var annotations = member.getMetadata().getAnnotations();
                    if (annotations == null) {
                        return null;
                    }
                    return StringUtils.trimToNull(annotations.get(
                        run.halo.members.service.ClaimTokenService.CLAIM_TOKEN_ANNOTATION));
                }));
        });
        schemeManager.register(MemberGroup.class);
        schemeManager.register(CronMemberSubmit.class);
        // 插件重新启用时重开异步登记闸并恢复定时清理（PostConstruct 只在首次加载执行）
        AsyncTaskRegistry.reopen();
        run.halo.members.service.MemberDirectMailService.restartExecutor();
        if (scheduledTasks != null) {
            scheduledTasks.start();
        }
    }

    @Override
    public void stop() {
        // 统一生命周期清理：停用后不再保留缓存、验证码与限流窗口，
        // 避免残留状态继续影响后续发信/校验或占用内存
        try {
            schemeManager.unregister(Scheme.buildFromType(Member.class));
            schemeManager.unregister(Scheme.buildFromType(MemberGroup.class));
            schemeManager.unregister(Scheme.buildFromType(CronMemberSubmit.class));
        } finally {
            if (scheduledTasks != null) {
                try {
                    scheduledTasks.stop();
                } catch (RuntimeException error) {
                    // 清理失败不阻断停用流程
                }
            }
            try {
                cacheService.cleanup();
            } catch (RuntimeException error) {
                // 清理失败不阻断停用流程
            }
            try {
                AsyncTaskRegistry.cancelAll();
                verificationCodeService.clear();
            } catch (RuntimeException error) {
                // 同上
            }
            try {
                rateLimitService.cleanup();
            } catch (RuntimeException error) {
                // 同上
            }
            try {
                captchaStore.clear();
            } catch (RuntimeException error) {
                // 同上
            }
            try {
                pendingApplicationStore.clear();
            } catch (RuntimeException error) {
                // 同上
            }
            try {
                run.halo.members.service.MemberDirectMailService.shutdownExecutor();
            } catch (RuntimeException error) {
                // 同上
            }
        }
    }
}
