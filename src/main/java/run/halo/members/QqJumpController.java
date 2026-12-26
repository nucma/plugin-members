package run.halo.members;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;

import run.halo.members.utils.QqContactLinks;

/**
 * 成员手机端短链跳转（供桌面悬停二维码与手机分享链接使用）：
 * {@code GET /q/{qq}} → 302 到 ti.qq.com 官方中转页。
 * <p>
 * 二维码里只需编码 {@code https://nucma.cn/q/<QQ>}，模块矩阵从长链的 v9 降到 v3，
 * 码点更大更疏、远距离与弱光下更容易识别。内层协议与中转页行为完全不变。
 * QQ 号只接受 5–12 位纯数字，非法输入固定回落本站 /members（不做任意目标重定向）。
 */
@Controller
public class QqJumpController {

    @GetMapping("/q/{qq}")
    public ResponseEntity<Void> jump(@PathVariable("qq") String qq) {
        String target = QqContactLinks.mobileLaunchTarget(qq);
        String location = target.isEmpty() ? "/members" : target;
        return ResponseEntity.status(HttpStatus.FOUND)
            .header(HttpHeaders.LOCATION, location)
            .cacheControl(CacheControl.noCache())
            .build();
    }
}
