package run.halo.members;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

class QqJumpControllerTest {

    private final QqJumpController controller = new QqJumpController();

    @Test
    @DisplayName("短链 /q/{qq} 302 到 ti.qq.com，内层协议参数解码后与真机验证版一致")
    void redirectsValidQqToOfficialLauncher() {
        ResponseEntity<Void> resp = controller.jump("2444900632");
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.FOUND);
        String location = resp.getHeaders().getLocation().toString();
        assertThat(location).startsWith("https://ti.qq.com/open_qq/index2.html?url=");
        String inner = URLDecoder.decode(location.substring(location.indexOf("?url=") + 5), StandardCharsets.UTF_8);
        assertThat(inner).isEqualTo("mqqapi://userprofile/friend_profile_card?src_type=web&version=1.0&uin=2444900632");
    }

    @Test
    @DisplayName("非法 QQ 号固定回落 /members，不做开放重定向")
    void fallsBackForInvalidQq() {
        for (String bad : new String[] {"abc", "123", "1234567890123", "..%2F..", ""}) {
            ResponseEntity<Void> resp = controller.jump(bad);
            assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.FOUND);
            assertThat(resp.getHeaders().getLocation().toString()).isEqualTo("/members");
        }
    }
}
