package run.halo.members.security;

import java.util.Arrays;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import lombok.extern.slf4j.Slf4j;
import run.halo.members.service.SettingConfigMember;

/**
 * 安全验证服务
 * 提供IP检查、User-Agent验证、内容安全检查等功能
 * 
 * @author Sky
 * @since 1.1.0
 */
@Slf4j
@Service
public class SecurityService {

    /**
     * 检查请求是否被允许
     * 
     * @param clientIP 客户端IP
     * @param userAgent User-Agent字符串
     * @return true如果请求被允许，false如果被阻止
     */
    public boolean isRequestAllowed(String clientIP, String userAgent) {
        return isRequestAllowed(clientIP, userAgent, new SettingConfigMember.BasicConfig());
    }

    /**
     * 按插件配置检查请求是否被允许。
     */
    public boolean isRequestAllowed(String clientIP, String userAgent,
        SettingConfigMember.BasicConfig config) {
        if (config == null || !config.isEnableSecurityBlocklist()) {
            return true;
        }

        // 检查IP黑名单
        if (isIPBlocked(clientIP, config.getBlockedIpList())) {
            log.warn("阻止来自黑名单IP的请求: {}", clientIP);
            return false;
        }

        // 检查User-Agent
        if (isUserAgentSuspicious(userAgent, config.getBlockedUserAgentKeywords(),
            config.isRejectMissingUserAgent())) {
            log.warn("阻止可疑User-Agent的请求: {} from IP: {}", userAgent, clientIP);
            return false;
        }

        return true;
    }

    /**
     * 检查IP是否在黑名单中
     * 
     * @param ip IP地址
     * @return true如果IP被阻止
     */
    public boolean isIPBlocked(String ip) {
        return isIPBlocked(ip, null);
    }

    public boolean isIPBlocked(String ip, String blockedIpList) {
        if (!StringUtils.hasText(ip)) {
            return false;
        }

        return parseList(blockedIpList).contains(ip.toLowerCase());
    }

    /**
     * 检查User-Agent是否可疑
     * 
     * @param userAgent User-Agent字符串
     * @return true如果User-Agent可疑
     */
    public boolean isUserAgentSuspicious(String userAgent) {
        return isUserAgentSuspicious(userAgent, null, false);
    }

    public boolean isUserAgentSuspicious(String userAgent, String blockedKeywords,
        boolean rejectMissingUserAgent) {
        if (!StringUtils.hasText(userAgent)) {
            return rejectMissingUserAgent;
        }

        Set<String> keywords = parseList(blockedKeywords);
        if (keywords.isEmpty()) {
            return false;
        }

        String lowerUserAgent = userAgent.toLowerCase();
        return keywords.stream()
            .anyMatch(lowerUserAgent::contains);
    }

    /**
     * 验证邮箱是否为临时邮箱
     *
     * <p>临时邮箱（disposable email）域名黑名单天然不可能穷尽，这里只在「已知知名域名」
     * 这一层做拦截，配合上游的验证码 + 限流构成纵深防御，而非唯一防线。判断对
     * 域名做小写归一，并对无 {@code @} 的畸形输入直接判非临时邮箱（而不是把整串
     * 当域名去比，造成语义错误）。</p>
     *
     * @param email 邮箱地址
     * @return true如果是临时邮箱
     */
    public boolean isTemporaryEmail(String email) {
        if (!StringUtils.hasText(email)) {
            return false;
        }
        String normalized = email.trim().toLowerCase(java.util.Locale.ROOT);
        int at = normalized.lastIndexOf('@');
        if (at < 0 || at == normalized.length() - 1) {
            // 没有 @ 或 @ 后面为空：不是合法邮箱，交给上游格式校验，这里不判临时
            return false;
        }
        String domain = normalized.substring(at + 1);
        // 去掉末尾的点（如 "domain.com." 的 FQDN 写法）
        while (domain.endsWith(".")) {
            domain = domain.substring(0, domain.length() - 1);
        }
        if (domain.isEmpty()) {
            return false;
        }
        // 精确匹配已登记的域名；别名域名（如 guerrillamail 的 sharklasers.com）已作为
        // 独立条目列入清单，无需子域后缀匹配——用 endsWith 会把 notmailinator.com 这类
        // 正常域名误判成临时邮箱。
        return TEMP_EMAIL_DOMAINS.contains(domain);
    }

    /** 常见临时邮箱域名（含部分别名子域）。黑名单不穷尽，仅作第一层拦截。 */
    private static final Set<String> TEMP_EMAIL_DOMAINS = new java.util.HashSet<>(
        java.util.List.of(
            "10minutemail.com", "10minutemail.net", "10minutesmail.com",
            "guerrillamail.com", "guerrillamail.net", "guerrillamail.org",
            "guerrillamailblock.com", "sharklasers.com", "grr.la", "pokemail.net", "spam4.me",
            "mailinator.com", "mailinator.net", "mailinator.org", "sogetthis.com",
            "tempmail.org", "temp-mail.org", "tempmail.net", "tempmail.de",
            "yopmail.com", "yopmail.fr", "yopmail.net", "cool.fr.nf", "jetable.fr.nf",
            "throwaway.email", "throwawaymail.com", "trashmail.com", "trash-mail.com",
            "getnada.com", "nada.email", "nada.ltd", "dropmail.me",
            "maildrop.cc", "mailnesia.com", "mytemp.email", "mohmal.com", "mohmal.in",
            "mail.tm", "temp-mail.io", "emailondeck.com",
            "mintemail.com", "dispostable.com", "spamgourmet.com", "mailcatch.com",
            "fakeinbox.com", "getairmail.com", "mail7.io", "mail1a.de", "mailbox.org.tf",
            "tempmailaddress.com", "tempemail.co", "mail.td", "emailtemp.org"
        ));
    
    /**
     * 验证学校名称是否合法
     * 
     * @param schoolName 学校名称
     * @return true如果学校名称合法
     */
    public boolean isValidSchoolName(String schoolName) {
        if (!StringUtils.hasText(schoolName)) {
            return false;
        }
        
        // 检查长度
        if (schoolName.length() < 2 || schoolName.length() > 100) {
            return false;
        }
        
        // 检查是否包含合法字符（中文、英文、数字、常见符号）
        Pattern validSchoolPattern = Pattern.compile("^[\\u4e00-\\u9fa5a-zA-Z0-9\\s\\-_()（）]+$");
        return validSchoolPattern.matcher(schoolName).matches();
    }

    /**
     * 验证账号名称（昵称）是否合法。
     *
     * <p>与成员自助提交的 {@code DISPLAY_NAME_PATTERN} 保持一致：中英文、数字、空格与
     * {@code -_}。认领路径此前只查「非空 + 长度」，会放行控制符与表情等非法字符。</p>
     *
     * @param displayName 账号名称
     * @return true如果合法
     */
    public boolean isValidDisplayName(String displayName) {
        return isValidDisplayName(displayName, 50);
    }

    /**
     * 带长度上限的账号名称校验（新建/自助提交 50，认领改名 100）。
     *
     * @param displayName 账号名称
     * @param maxLength 允许的最大字符数
     * @return true如果合法
     */
    public boolean isValidDisplayName(String displayName, int maxLength) {
        if (!StringUtils.hasText(displayName)) {
            return false;
        }
        // 长度与自助提交同口径：2-maxLength 字符（此前只查字符集，长度无上限）
        if (displayName.length() < 2 || displayName.length() > maxLength) {
            return false;
        }
        Pattern pattern = Pattern.compile("^[\\u4e00-\\u9fa5a-zA-Z0-9\\s\\-_]+$");
        return pattern.matcher(displayName).matches();
    }

    /**
     * 验证成员分组名是否合法：非空、1-50 字符、不含控制字符。
     *
     * <p>MCP 直写与自助提交共用此口径，防止控制符/超长字符串经由
     * {@code groupName} 直达公示页与工作证。</p>
     *
     * @param groupName 分组名
     * @return true如果合法
     */
    public boolean isValidGroupName(String groupName) {
        if (!StringUtils.hasText(groupName)) {
            return false;
        }
        if (groupName.length() > 50) {
            return false;
        }
        return !groupName.matches(".*\\p{Cntrl}.*");
    }

    /**
     * 验证成员工作证背景图地址是否合法：允许空（表示清除）；
     * 非空时必须是 http(s) 链接、不超过 500 字符且不含控制字符。
     *
     * @param background 背景图地址
     * @return true如果合法
     */
    public boolean isValidBackground(String background) {
        if (background == null || background.isBlank()) {
            return true;
        }
        if (background.length() > 500 || background.matches(".*\\p{Cntrl}.*")) {
            return false;
        }
        return background.startsWith("http://") || background.startsWith("https://");
    }

    /** 邮箱格式口径：自助提交校验器、SafeEmail 注解与 MCP 工具共用，防止三处正则漂移。 */
    public static final Pattern EMAIL_PATTERN =
        Pattern.compile("^[A-Za-z0-9+_.-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$");

    /** QQ 号口径：5-12 位数字。 */
    public static final Pattern QQ_PATTERN = Pattern.compile("^\\d{5,12}$");

    /**
     * 验证邮箱格式是否合法。
     *
     * <p>只查格式，不查临时邮箱黑名单——是否允许临时邮箱由调用方按场景叠加
     * {@link #isTemporaryEmail(String)}（自助提交与 MCP 不允许，SafeEmail 注解可配）。</p>
     *
     * @param email 邮箱
     * @return true如果格式合法
     */
    public boolean isValidEmail(String email) {
        if (!StringUtils.hasText(email)) {
            return false;
        }
        return EMAIL_PATTERN.matcher(email).matches();
    }

    /**
     * 验证 QQ 号是否合法：5-12 位数字。
     *
     * @param qq QQ号
     * @return true如果合法
     */
    public boolean isValidQq(String qq) {
        if (!StringUtils.hasText(qq)) {
            return false;
        }
        return QQ_PATTERN.matcher(qq).matches();
    }

    private Set<String> parseList(String value) {
        if (!StringUtils.hasText(value)) {
            return Set.of();
        }
        return Arrays.stream(value.split("[,\\r\\n]+"))
            .map(String::trim)
            .filter(StringUtils::hasText)
            .map(String::toLowerCase)
            .collect(Collectors.toUnmodifiableSet());
    }
}
