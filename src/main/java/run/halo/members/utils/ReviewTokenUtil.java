package run.halo.members.utils;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import org.apache.commons.lang3.StringUtils;

/**
 * 免登录审核 token 工具。
 *
 * <p>格式：{成员资源名}.{32 字节随机 base64url}。前缀成员名让审核页能 O(1) 取到记录，
 * 不必拿摘要全表比对；库里只存 SHA-256 摘要——注解对后台和其它插件可读，
 * 存明文等于把免登录审核权限摊开。明文只存在于那封邮件。
 */
public final class ReviewTokenUtil {

    private static final SecureRandom RANDOM = new SecureRandom();

    private ReviewTokenUtil() {
    }

    public static String newToken(String memberName) {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return memberName + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    public static String sha256(String token) {
        try {
            byte[] out = MessageDigest.getInstance("SHA-256")
                .digest(StringUtils.defaultString(token).getBytes(StandardCharsets.UTF_8));
            var hex = new StringBuilder(out.length * 2);
            for (byte b : out) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16))
                    .append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (Exception error) {
            throw new IllegalStateException("SHA-256 unavailable", error);
        }
    }

    /** 从 token 前缀取成员资源名；格式不对返回空串。 */
    public static String memberName(String token) {
        String t = StringUtils.defaultString(token).trim();
        int dot = t.indexOf('.');
        return dot > 0 ? t.substring(0, dot) : "";
    }
}
