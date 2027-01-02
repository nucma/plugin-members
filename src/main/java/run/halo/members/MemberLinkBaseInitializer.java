package run.halo.members;

import jakarta.annotation.PostConstruct;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import run.halo.app.infra.ExternalLinkProcessor;
import run.halo.members.utils.QqContactLinks;

/**
 * 启动时把 QQ 兜底短链前缀换成当前站点的外部访问地址，
 * 避免部署到其它域名时二维码仍指向 nucma.cn。
 */
@Component
public class MemberLinkBaseInitializer {

    private final ExternalLinkProcessor externalLinkProcessor;

    public MemberLinkBaseInitializer(ExternalLinkProcessor externalLinkProcessor) {
        this.externalLinkProcessor = externalLinkProcessor;
    }

    private static final Logger log = LoggerFactory.getLogger(MemberLinkBaseInitializer.class);

    @PostConstruct
    void init() {
        String initial = externalLinkProcessor.processLink("/q/");
        QqContactLinks.useSiteBase(initial);
        warnIfRelative(initial);
        // 动态提供者：站点外部地址变了也按最新配置生成短链，不再只在启动时取一次（HALO-197）
        QqContactLinks.setSiteBaseSupplier(() -> {
            String base = externalLinkProcessor.processLink("/q/");
            warnIfRelative(base);
            return base;
        });
    }

    private static final java.util.concurrent.atomic.AtomicBoolean warned =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    private static volatile boolean siteBaseRelative = true;

    /** 当前站点外部访问地址是否缺失（相对 /q/ 无法生成可扫码短链）。 */
    public static boolean isSiteBaseRelative() {
        return siteBaseRelative;
    }

    /**
     * 未配置站点外部访问地址时短链只能是相对 /q/，二维码不可扫，后台日志显式告警（HALO-197）。
     * 恢复绝对地址后重置闩锁，使「失效 → 恢复 → 再失效」每次都能告警。
     */
    static void warnIfRelative(String base) {
        siteBaseRelative = base == null || base.startsWith("/");
        if (siteBaseRelative) {
            if (warned.compareAndSet(false, true)) {
                log.warn("[AUDIT][EXTERNAL-URL] 未配置站点外部访问地址（或不是 http(s) 绝对地址），"
                    + "QQ 兜底短链不会生成，二维码将无法扫码；请在 Halo 后台「系统 → 常规 → 站点外部访问地址」"
                    + "配置绝对地址后重试");
            }
        } else {
            warned.set(false);
            log.debug("[AUDIT][EXTERNAL-URL] 站点外部访问地址已恢复，短链前缀告警闩锁已重置");
        }
    }
}
