package run.halo.members.cache;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.stereotype.Component;

/**
 * 清理 Halo「页面静态缓存」插件的整站 HTML 缓存。
 *
 * <p>成员是通过本插件写入的，页面缓存插件只监听文章变更，不会感知成员新增/审批，
 * 访客就会一直看到缓存里的旧成员列表（强刷绕过缓存才看到新成员）。
 * 这里在成员数据变更后主动失效缓存。页面缓存插件的缓存名固定为 {@code page}，
 * 键是完整 URL，整站量很小，直接 invalidate 最稳妥。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PageCacheInvalidator {

    /** 页面静态缓存插件（plugin-page-cache）使用的 Cache 名称。 */
    private static final String CACHE_NAME = "page";

    private final ObjectProvider<CacheManager> cacheManagers;

    public void invalidate() {
        CacheManager manager = cacheManagers.getIfAvailable();
        if (manager == null) {
            return;
        }
        Cache cache = manager.getCache(CACHE_NAME);
        if (cache == null) {
            // 没装页面静态缓存插件，正常跳过
            return;
        }
        try {
            cache.invalidate();
            log.debug("已清除 Halo 页面静态缓存（cache={}）", CACHE_NAME);
        } catch (Exception e) {
            // 清缓存失败不能影响成员写入本身
            log.warn("清除页面静态缓存失败: {}", e.toString());
        }
    }
}
