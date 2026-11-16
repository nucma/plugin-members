package run.halo.members.utils;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import org.apache.commons.lang3.StringUtils;

/**
 * 成员头像：统一取 QQ 官方头像。
 *
 * <p>0.0.36 起不再支持成员自定义上传头像，公开表单里没有上传入口，服务端也不再接受
 * 任何 data URL —— 头像只有一个来源：由成员的 QQ 号拼出 {@code qlogo.cn} 地址。
 * 因此这里只保留拼地址这一件事，原先的解码/缩放/白名单校验一并删除，
 * 也不再随插件分发 WebP 解码器。
 *
 * <p>后台仍可直接编辑成员资料里的 {@code spec.avatar}（任意 URL），
 * 属于管理员行为，不经过本类。
 */
public final class AvatarUtils {

    private static final String QLOGO_TEMPLATE = "https://q1.qlogo.cn/g?b=qq&nk=%s&s=640";

    private AvatarUtils() {
    }

    /**
     * 按 QQ 号拼出 QQ 官方头像地址。
     *
     * @param qq 成员 QQ 号；空白时返回 {@code null}（没有头像可拼，交给前端回退字形）
     */
    public static String defaultQqAvatar(String qq) {
        String value = StringUtils.trimToEmpty(qq);
        if (value.isEmpty()) {
            return null;
        }
        return QLOGO_TEMPLATE.formatted(URLEncoder.encode(value, StandardCharsets.UTF_8));
    }
}
