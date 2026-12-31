package run.halo.members.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;

import org.apache.commons.lang3.StringUtils;

import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ExtensionUtil;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.members.Member;

import static run.halo.app.extension.index.query.Queries.equal;

/**
 * 成员认领链接 token 服务
 * 负责生成、验证、存储和作废一次性认领 token
 *
 * @since 1.9.0
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class ClaimTokenService {

    /** 认领令牌存储位置；MCP 工具读取清单时复用同一常量，避免键名漂移。 */
    public static final String CLAIM_TOKEN_ANNOTATION = "member.plugin.halo.run/claim-token";

    /** 认领令牌过期时间（ISO-8601）。 */
    public static final String CLAIM_TOKEN_EXPIRES_ANNOTATION =
        "member.plugin.halo.run/claim-token-expires";
    private static final int TOKEN_BYTES = 32;
    private static final long DEFAULT_EXPIRY_HOURS = 168; // 7 days

    private final ReactiveExtensionClient client;
    private final SecureRandom secureRandom = new SecureRandom();

    /**
     * 为成员生成认领 token
     *
     * <p>成员注解 {@code member.plugin.halo.run/claim-token} 只保存令牌的 SHA-256 摘要，
     * 明文令牌仅在生成时返回一次（写入通知邮件或由管理员复制分发）；重新分发请调用本方法轮换。
     * 令牌 256 位随机（{@link SecureRandom}）、默认 7 天过期、可按成员作废。
     *
     * @param memberName 成员名称（metadata.name）
     * @param expiresAt 过期时间（可选，默认 7 天后）
     * @return 生成的 token 字符串
     */
    public Mono<String> generateToken(String memberName, Instant expiresAt) {
        return client.fetch(Member.class, memberName)
            .flatMap(member -> {
                String token = generateSecureToken();
                Instant expiry = expiresAt != null
                    ? expiresAt
                    : Instant.now().plusSeconds(DEFAULT_EXPIRY_HOURS * 3600);

                var annotations = member.getMetadata().getAnnotations();
                if (annotations == null) {
                    annotations = new java.util.HashMap<>();
                    member.getMetadata().setAnnotations(annotations);
                }
                annotations.put(CLAIM_TOKEN_ANNOTATION, hashOf(token));
                annotations.put(CLAIM_TOKEN_EXPIRES_ANNOTATION, expiry.toString());

                return client.update(member).thenReturn(token);
            });
    }

    /**
     * 验证 token 并返回对应的成员
     *
     * @param token 认领 token
     * @return 成员（如果 token 有效），否则 empty
     */
    public Mono<Member> validateToken(String token) {
        if (StringUtils.isBlank(token)) {
            return Mono.empty();
        }
        // 走 annotations.claimToken 索引（见 MemberPlugin 的 IndexSpecs 注册），
        // 只读命中那一条；原来是全表 list 再内存 filter，成员越多越慢。
        // 索引未就绪/查询异常时回退到内存过滤——认领链接不能因索引问题整体失效；
        // 但「查不到」不触发回退，避免无效令牌变成全表扫描的入口。
        var options = ListOptions.builder()
            .andQuery(equal("annotations.claimToken", hashOf(token)))
            .build();
        return client.listAll(Member.class, options, ExtensionUtil.defaultSort())
            .filter(member -> matchesToken(member, token))
            .next()
            .onErrorResume(error -> {
                log.warn("认领令牌索引查询失败，回退全表扫描: {}", error.toString());
                return client.listAll(Member.class, new ListOptions(), ExtensionUtil.defaultSort())
                    .filter(member -> matchesToken(member, token))
                    .next();
            });
    }

    private boolean matchesToken(Member member, String token) {
        var annotations = member.getMetadata().getAnnotations();
        if (annotations == null) {
            return false;
        }
        String storedHash = annotations.get(CLAIM_TOKEN_ANNOTATION);
        String expectedHash = hashOf(token);
        if (storedHash == null || !MessageDigest.isEqual(
            storedHash.getBytes(StandardCharsets.UTF_8),
            expectedHash.getBytes(StandardCharsets.UTF_8))) {
            return false;
        }
        // 检查过期时间
        String expiresStr = annotations.get(CLAIM_TOKEN_EXPIRES_ANNOTATION);
        if (expiresStr != null) {
            try {
                Instant expires = Instant.parse(expiresStr);
                if (Instant.now().isAfter(expires)) {
                    return false;
                }
            } catch (DateTimeParseException e) {
                return false;
            }
        }
        return true;
    }

    /**
     * 作废 token（认领成功后调用）
     *
     * @param memberName 成员名称
     * @return 更新后的成员
     */
    public Mono<Member> invalidateToken(String memberName) {
        return client.fetch(Member.class, memberName)
            .flatMap(member -> {
                var annotations = member.getMetadata().getAnnotations();
                if (annotations != null) {
                    annotations.remove(CLAIM_TOKEN_ANNOTATION);
                    annotations.remove(CLAIM_TOKEN_EXPIRES_ANNOTATION);
                }
                return client.update(member);
            });
    }

    /**
     * 令牌已改为哈希存储，无法反推出明文；需要新链接请调用 {@link #generateToken} 重发轮换。
     */
    public Mono<String> getExistingToken(String memberName) {
        return Mono.empty();
    }

    private static String hashOf(String token) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                .digest(token.getBytes(StandardCharsets.UTF_8));
            var sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(String.format("%02x", b & 0xff));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("无法计算认领令牌摘要", e);
        }
    }

    private String generateSecureToken() {
        byte[] bytes = new byte[TOKEN_BYTES];
        secureRandom.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
