package run.halo.members.cache;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.stereotype.Component;

import lombok.extern.slf4j.Slf4j;
import run.halo.members.endpoint.MemberEndpoint.MemberSubmitRequest;

/**
 * 待邮箱验证的成员申请暂存。
 *
 * <p>申请表改成两步：先提交一次拿到邮箱验证码，回填正确的 6 位数字后才真正入库。
 * 中间这份「已经过图形验证码与字段校验的申请」必须留在服务端：一是用户不必重复填写，
 * 二是第二步只回传一个随机令牌，避免把整份表单再暴露一轮、也让第二步无法绕过校验。</p>
 *
 * <p>全部状态在内存里，重启即失效——申请本身就是 5 分钟内要完成的动作，持久化没有收益，
 * 反而要处理磁盘上的过期数据。验证码的「原子校验 + 失败上限 + 过期」照抄下架流程那套，
 * 6 位数字只有一百万种组合，不设上限就会被穷举。</p>
 */
@Slf4j
@Component
public class PendingApplicationStore {

    static final int CODE_LENGTH = 6;

    /** 与邮件里「5 分钟内有效」一致：令牌和验证码同一个寿命，不会出现码还能用但申请表已丢。 */
    static final Duration TTL = Duration.ofMinutes(5);

    /** 单个验证码允许的最大失败次数，超过即作废，让用户重新走一遍。 */
    static final int MAX_ATTEMPTS = 5;

    private static final SecureRandom RANDOM = new SecureRandom();

    /** 待审申请容量上限：灌满内存会拖垮整个插件进程（HALO-073）。 */
    static final int MAX_PENDING = 2000;

    private final ConcurrentHashMap<String, Pending> store = new ConcurrentHashMap<>();
    /** 容量腾挪与写入必须原子化，否则并发 create 可超限或误淘汰他人刚写入的待审申请（HALO-223）。 */
    private final Object createLock = new Object();

    /**
     * 暂存一份已校验的申请。
     *
     * @return 申请令牌与本次验证码
     */
    public Issued create(MemberSubmitRequest request) {
        synchronized (createLock) {
            String token = UUID.randomUUID().toString().replace("-", "");
            String code = generateCode();
            makeRoom();
            store.put(token, new Pending(request, code, Instant.now()));
            return new Issued(token, code);
        }
    }

    /** 先清过期，再按创建时间淘汰最旧的，留出余量；不再整表清空。 */
    private void makeRoom() {
        if (store.size() < MAX_PENDING) {
            return;
        }
        store.entrySet().removeIf(entry -> entry.getValue().isExpired());
        if (store.size() < MAX_PENDING) {
            return;
        }
        store.entrySet().stream()
            .sorted(java.util.Comparator.comparing(e -> e.getValue().createdAt))
            // 只淘汰腾出本次一条所需的数量，不再一次清掉 32 条他人待审申请（HALO-223）
            .limit(1)
            .map(java.util.Map.Entry::getKey)
            .toList()
            .forEach(key -> {
                Pending value = store.get(key);
                if (value != null) {
                    store.remove(key, value);
                }
            });
    }

    /** 测试与调度用：当前暂存条数。 */
    int size() {
        return store.size();
    }

    /**
     * 取回暂存的申请，不消费验证码。重发验证码时用它拿到收件地址。
     */
    public Optional<MemberSubmitRequest> peek(String token) {
        if (token == null || token.isBlank()) {
            return Optional.empty();
        }
        Pending pending = store.get(token);
        if (pending == null) {
            return Optional.empty();
        }
        if (pending.isExpired()) {
            store.remove(token);
            return Optional.empty();
        }
        return Optional.of(pending.request());
    }

    /**
     * 校验验证码并消费整份申请。
     *
     * <p>校验与删除必须在同一次 {@code computeIfPresent} 里完成：先读后删的话，两个并发请求
     * 都能读到同一条记录、都返回成功，一份申请会被建两次。</p>
     *
     * @return 通过时返回申请内容；验证码错误、已过期或次数用尽都返回空
     */
    public Optional<MemberSubmitRequest> verifyAndConsume(String token, String code) {
        if (token == null || token.isBlank() || code == null) {
            return Optional.empty();
        }
        byte[] expected = code.trim().getBytes(StandardCharsets.UTF_8);
        MemberSubmitRequest[] matched = {null};
        store.computeIfPresent(token, (key, pending) -> {
            if (pending.isExpired()) {
                log.warn("成员申请验证码已过期");
                return null;
            }
            if (pending.getAttempts() >= MAX_ATTEMPTS) {
                log.warn("成员申请验证码失败次数已达上限，作废");
                return null;
            }
            // 常量时间比较，避免按字节提前返回泄漏验证码前缀
            if (MessageDigest.isEqual(
                pending.getCode().getBytes(StandardCharsets.UTF_8), expected)) {
                matched[0] = pending.request();
                return null;
            }
            int attempts = pending.incrementAttempts();
            if (attempts >= MAX_ATTEMPTS) {
                log.warn("成员申请验证码错误次数达到上限（{} 次），已作废", attempts);
                return null;
            }
            log.warn("成员申请验证码不匹配（第 {} 次）", attempts);
            return pending;
        });
        return Optional.ofNullable(matched[0]);
    }

    /**
     * 换一张验证码：令牌与申请都保留，只替换验证码并重置失败计数。
     *
     * @return 新验证码；令牌无效或已过期时为空
     */
    public Optional<String> reissueCode(String token) {
        if (token == null || token.isBlank()) {
            return Optional.empty();
        }
        String code = generateCode();
        String[] issued = {null};
        store.computeIfPresent(token, (key, pending) -> {
            if (pending.isExpired()) {
                return null;
            }
            pending.replaceCode(code);
            issued[0] = code;
            return pending;
        });
        return Optional.ofNullable(issued[0]);
    }

    public void remove(String token) {
        if (token != null && !token.isBlank()) {
            store.remove(token);
        }
    }

    public void cleanup() {
        store.entrySet().removeIf(entry -> entry.getValue().isExpired());
    }

    /** 插件停用时清空全部待审申请。 */
    public void clear() {
        store.clear();
    }

    private static String generateCode() {
        return String.format("%0" + CODE_LENGTH + "d", RANDOM.nextInt(1_000_000));
    }

    /** 一次暂存的产物：申请令牌与要发到邮箱的验证码。 */
    public record Issued(String token, String code) {
    }

    private static final class Pending {
        private final MemberSubmitRequest request;
        private final Instant createdAt;
        private String code;
        private int attempts;

        Pending(MemberSubmitRequest request, String code, Instant createdAt) {
            this.request = request;
            this.code = code;
            this.createdAt = createdAt;
        }

        MemberSubmitRequest request() {
            return request;
        }

        String getCode() {
            return code;
        }

        /**
         * 只在 {@code computeIfPresent} 的桶锁内调用，无需原子类型。
         */
        void replaceCode(String newCode) {
            this.code = newCode;
            this.attempts = 0;
        }

        int incrementAttempts() {
            return ++attempts;
        }

        int getAttempts() {
            return attempts;
        }

        boolean isExpired() {
            return Instant.now().isAfter(createdAt.plus(TTL));
        }
    }
}
