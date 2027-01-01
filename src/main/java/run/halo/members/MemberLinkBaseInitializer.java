package run.halo.members;

import jakarta.annotation.PostConstruct;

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

    @PostConstruct
    void init() {
        QqContactLinks.useSiteBase(externalLinkProcessor.processLink("/q/"));
    }
}
